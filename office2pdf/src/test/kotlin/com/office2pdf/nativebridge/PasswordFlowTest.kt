/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.nativebridge

import com.office2pdf.internal.FileUrls
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

/** AC-4: correct password, retries after a rejected one, abort and a bounded provider wait. */
class PasswordFlowTest {

    private lateinit var jobDir: File
    private var handle: Long = 0L

    @Before
    fun setUp() {
        jobDir = Files.createTempDirectory("office2pdf-password").toFile()
        LokJni.nativeClose(0L)
    }

    private fun convertEncrypted(callback: NativeCallback, maxAttempts: Int = 3): Int {
        handle = HostJniSupport.open(jobDir, callback)
        assertTrue(handle != 0L)
        val input = File(jobDir, "encrypted.docx").apply { writeText("x") }
        return LokJni.nativeConvert(
            handle,
            FileUrls.fileUrl(input),
            FileUrls.fileUrl(File(jobDir, "out.pdf")),
            "",
            "{}",
            2_000,
            maxAttempts,
        ).also { LokJni.nativeClose(handle) }
    }

    @Test
    fun `a rejected first password is retried with the next answer`() {
        val callback = RecordingCallback().apply {
            passwordForAttempt = { attempt -> if (attempt == 1) "wrong" else "secret" }
        }

        assertEquals(0, convertEncrypted(callback))
        assertEquals(listOf<String?>("wrong", "secret"), callback.passwords)
    }

    @Test
    fun `a provider that never answers aborts after maxAttempts`() {
        val callback = RecordingCallback().apply { passwordForAttempt = { "wrong" } }

        val code = convertEncrypted(callback, maxAttempts = 2)
        assertEquals("code=$code passwords=${callback.passwords}", LokResult.INVALID_PASSWORD.code, code)
        assertEquals("code=$code passwords=${callback.passwords}", 2, callback.passwords.size)
    }

    @Test
    fun `a null answer aborts the load without a native retry loop`() {
        val callback = RecordingCallback().apply { passwordForAttempt = { null } }

        assertEquals(LokResult.PASSWORD_REQUIRED.code, convertEncrypted(callback))
        assertEquals(listOf<String?>(null), callback.passwords)
    }

    @Test
    fun `a blocked password provider is bounded and never deadlocks`() {
        val resolver = DefaultPasswordResolver(
            inputPassword = null,
            provider = { delay(5_000); "late" },
            waitMillis = 100,
            launch = { block -> thread(isDaemon = true) { runBlocking { block() } } },
        )

        val started = System.nanoTime()
        val answer = resolver.resolve("file:///encrypted.docx", 1)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(null, answer)
        assertTrue("bounded wait took $elapsedMs ms", elapsedMs < 1_500)
        Unit
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadNativeLibraries() = HostJniSupport.ensureLoaded()
    }
}
