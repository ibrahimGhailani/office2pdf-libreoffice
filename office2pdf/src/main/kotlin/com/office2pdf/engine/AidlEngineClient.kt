/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionException
import com.office2pdf.api.ConversionTimeoutException
import com.office2pdf.isolated.ConversionRequest
import com.office2pdf.isolated.ConversionWorkerService
import com.office2pdf.isolated.IOfficeConversion
import com.office2pdf.isolated.IPdfConversionCallback
import com.office2pdf.nativebridge.LokResult
import com.office2pdf.nativebridge.PasswordResolver
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Binds `:office2pdf_worker`, ships the job over AIDL and translates the worker's
 * callbacks back into a [BackendOutcome].
 *
 * Binder death is the contract for "the native engine died or was killed":
 * a cancelled job maps to `ConversionCancelledException`, an elapsed timeout to
 * `ConversionTimeoutException`, anything else to a `ConversionException`.
 */
internal class AidlEngineClient(private val context: Context) {

    private var service: IOfficeConversion? = null
    private var connection: ServiceConnection? = null

    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    private var currentJobId: String? = null

    fun convert(
        request: ConversionRequest,
        passwordResolver: PasswordResolver,
        timeoutMs: Long,
        onNativeProgress: (String, Int) -> Unit,
    ): BackendOutcome {
        val remote = bind(BIND_TIMEOUT_MS)
        currentJobId = request.jobId
        val result = CompletableFuture<BackendOutcome>()
        val died = AtomicBoolean(false)

        val deathRecipient = IBinder.DeathRecipient {
            died.set(true)
            result.complete(BackendOutcome(LokResult.OTHER, "worker process died"))
        }
        runCatching { remote.asBinder().linkToDeath(deathRecipient, 0) }

        val callback = object : IPdfConversionCallback.Stub() {
            override fun onPasswordRequired(jobId: String?, url: String?, attempt: Int) {
                PASSWORD_EXECUTOR.execute {
                    val password = runCatching { passwordResolver.resolve(url.orEmpty(), attempt) }
                        .getOrNull()
                    runCatching { service?.providePassword(jobId.orEmpty(), password) }
                }
            }

            override fun onProgress(jobId: String?, phase: String?, percent: Int) {
                onNativeProgress(phase.orEmpty(), percent)
            }

            override fun onSuccess(jobId: String?, pageCount: Int, bytesWritten: Long) {
                result.complete(BackendOutcome(LokResult.OK))
            }

            override fun onFailure(jobId: String?, code: Int, message: String?) {
                result.complete(BackendOutcome(LokResult.fromCode(code), message.orEmpty()))
            }
        }

        try {
            remote.convert(request, callback)
            val outcome = try {
                result.get(timeoutMs + BACKSTOP_MARGIN_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                runCatching { remote.cancel(request.jobId) }
                throw ConversionTimeoutException(
                    "The isolated conversion exceeded $timeoutMs ms.",
                    timeoutMs,
                )
            }

            if (died.get()) {
                if (cancelRequested.get()) throw ConversionCancelledException()
                throw ConversionTimeoutException(
                    "The worker process died during the conversion, most likely because it " +
                        "exceeded the $timeoutMs ms watchdog.",
                    timeoutMs,
                )
            }
            if (cancelRequested.get() && outcome.code != LokResult.OK) {
                throw ConversionCancelledException()
            }
            return outcome
        } finally {
            currentJobId = null
            runCatching { remote.asBinder().unlinkToDeath(deathRecipient, 0) }
            unbind()
        }
    }

    fun cancelCurrent() {
        cancelRequested.set(true)
        val jobId = currentJobId ?: return
        PASSWORD_EXECUTOR.execute { runCatching { service?.cancel(jobId) } }
    }

    private fun bind(timeoutMs: Long): IOfficeConversion {
        service?.let { return it }
        val latch = CountDownLatch(1)
        val intent = Intent(context, ConversionWorkerService::class.java)
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = IOfficeConversion.Stub.asInterface(binder)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        connection = serviceConnection
        val bound = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            throw ConversionException(
                "Cannot bind :office2pdf_worker. The worker service is missing from the manifest.",
            )
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            unbind()
            throw ConversionException("Timed out binding the office2pdf worker process")
        }
        return service ?: error("worker service binder missing")
    }

    private fun unbind() {
        val current = connection ?: return
        connection = null
        runCatching { context.unbindService(current) }
        service = null
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 10_000L
        const val BACKSTOP_MARGIN_MS = 5_000L
        val PASSWORD_EXECUTOR = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "office2pdf-password").apply { isDaemon = true }
        }
    }
}
