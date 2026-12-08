/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.isolated

import android.app.ActivityManager
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.office2pdf.api.ConversionCallback
import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.ConversionResult
import com.office2pdf.api.ConversionTimeoutException
import com.office2pdf.api.EngineState
import com.office2pdf.api.ExecutionMode
import com.office2pdf.api.Office2Pdf
import com.office2pdf.api.Office2PdfException
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.api.PasswordProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * AC-15 / AC-16 / AC-17 (isolated half): hard timeout, cancellation and worker
 * death leave the host process alive and the worker process gone.
 *
 * The worker is kept deterministically busy by an encrypted fixture whose
 * password provider never answers — a real conversation across the AIDL
 * boundary, not a timing race.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class IsolatedWorkerTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun requireReadyEngine() {
        val status = runBlocking { Office2Pdf.warmUp(context) }
        assumeTrue("engine not READY: $status", status.state == EngineState.READY)
    }

    @Test
    fun a_isolatedConversionSucceeds() {
        val result = convertBlocking("plain.docx", options())
        assertTrue(result.pageCount > 0)
    }

    @Test
    fun c_hardTimeoutSurfacesConversionTimeoutExceptionAndKillsTheWorker() {
        val started = System.nanoTime()
        try {
            convertBlocking("enc-agile.docx", options(timeoutMs = 1_500))
            fail("expected ConversionTimeoutException")
        } catch (_: ConversionTimeoutException) {
            // expected
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("timeout surfaced after $elapsedMs ms", elapsedMs < 10_000)
        assertTrue("worker process still alive", awaitWorkerGone())
    }

    @Test
    fun b_cancelSurfacesConversionCancelledExceptionQuickly() {
        val latch = CountDownLatch(1)
        val passwordRequested = CountDownLatch(1)
        val failure = AtomicReference<Office2PdfException>()
        val sink = OfficeSink.ByteArraySink()

        val handle = Office2Pdf.convertAsync(
            context,
            OfficeSource.ByteArraySource(asset("enc-agile.docx")),
            sink,
            options(passwordRequested = passwordRequested),
            object : ConversionCallback {
                override fun onSuccess(result: ConversionResult) = latch.countDown()
                override fun onError(error: Office2PdfException) {
                    failure.set(error)
                    latch.countDown()
                }
            },
        )

        // Wait until the worker is inside the load and has asked for the password.
        assertTrue(
            "worker never requested the password",
            passwordRequested.await(15, TimeUnit.SECONDS),
        )
        val started = System.nanoTime()
        handle.cancel()

        assertTrue("cancellation never reported", latch.await(5, TimeUnit.SECONDS))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("cancellation took $elapsedMs ms", elapsedMs < 3_000)
        assertTrue("expected ConversionCancelledException, got ${failure.get()}", failure.get() is ConversionCancelledException)
        assertTrue("worker process still alive", awaitWorkerGone())
    }

    /**
     * Simulates the native crash of AC-15 by killing `:office2pdf_worker` while it
     * is inside a conversion. The host must map binder death to a typed failure,
     * stay alive and convert again afterwards.
     */
    @Test
    fun z_workerDeathIsContainedAndTheNextConversionSucceeds() {
        val latch = CountDownLatch(1)
        val passwordRequested = CountDownLatch(1)
        val failure = AtomicReference<Office2PdfException>()

        Office2Pdf.convertAsync(
            context,
            OfficeSource.ByteArraySource(asset("enc-agile.docx")),
            OfficeSink.ByteArraySink(),
            options(passwordRequested = passwordRequested),
            object : ConversionCallback {
                override fun onSuccess(result: ConversionResult) = latch.countDown()
                override fun onError(error: Office2PdfException) {
                    failure.set(error)
                    latch.countDown()
                }
            },
        )

        assertTrue(
            "worker never requested the password",
            passwordRequested.await(15, TimeUnit.SECONDS),
        )
        val pid = workerPid()
        assertTrue("worker process not listed", pid != null)
        Process.sendSignal(pid!!, Process.SIGNAL_KILL)

        assertTrue("host never observed worker death", latch.await(10, TimeUnit.SECONDS))
        assertTrue(
            "expected ConversionTimeoutException after worker death, got ${failure.get()}",
            failure.get() is ConversionTimeoutException,
        )

        // The host is still running; a fresh conversion must succeed.
        val result = convertBlocking("plain.docx", options())
        assertTrue("conversion after worker death failed", result.pageCount > 0)
    }

    private fun options(
        timeoutMs: Long = 120_000,
        passwordRequested: CountDownLatch? = null,
    ): ConversionOptions =
        ConversionOptions.builder()
            .setExecutionMode(ExecutionMode.ISOLATED)
            .setConversionTimeoutMs(timeoutMs)
            .setPasswordWaitMs(30_000)
            .setPasswordProvider(
                PasswordProvider {
                    passwordRequested?.countDown()
                    delay(30_000)
                    "secret"
                },
            )
            .build()

    private fun convertBlocking(name: String, options: ConversionOptions): ConversionResult =
        runBlocking {
            Office2Pdf.convert(
                context,
                OfficeSource.ByteArraySource(asset(name)),
                OfficeSink.ByteArraySink(),
                options,
            )
        }

    private fun asset(name: String): ByteArray = context.assets.open(name).use { it.readBytes() }

    private fun workerPid(): Int? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        return manager.runningAppProcesses
            ?.firstOrNull { it.processName.endsWith(":office2pdf_worker") }
            ?.pid
    }

    private fun awaitWorkerGone(): Boolean {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (workerPid() == null) return true
            Thread.sleep(50)
        }
        return workerPid() == null
    }
}
