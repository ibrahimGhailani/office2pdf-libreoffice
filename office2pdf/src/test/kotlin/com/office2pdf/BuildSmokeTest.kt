/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf

import com.office2pdf.internal.FileUrls
import com.office2pdf.nativebridge.LokJni
import com.office2pdf.nativebridge.NativeCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Build-level smoke test: loads the host builds of `liboffice2pdf_jni.dylib` and
 * `libmock_lok.dylib` and drives one real JNI conversion.
 *
 * This is intentionally small — it exists to prove the dual (Android + host)
 * build of the bridge is wired and that JNI marshalling works without the
 * 187 MB LibreOffice payload. The behavioural matrix lives in the dedicated
 * test classes.
 */
class BuildSmokeTest {

    private class RecordingCallback : NativeCallback {
        val events = mutableListOf<String>()
        var password: String? = null

        override fun onPasswordRequired(url: String, attempt: Int): String? {
            events += "password:$attempt"
            return password
        }

        override fun onStatusStart(text: String) {
            events += "start:$text"
        }

        override fun onStatusProgress(percent: Int) {
            events += "progress:$percent"
        }

        override fun onStatusFinish() {
            events += "finish"
        }

        override fun onError(json: String) {
            events += "error:$json"
        }
    }

    @Test
    fun `converts plain document through the real JNI bridge`() {
        val jobDir = java.nio.file.Files.createTempDirectory("office2pdf-smoke").toFile()
        val input = File(jobDir, "progress.docx").apply { writeText("not really a docx: the mock decides") }
        val output = File(jobDir, "plain.pdf")
        val callback = RecordingCallback()

        val handle = LokJni.nativeOpen(
            "mock_lok",
            installDirectory().absolutePath,
            FileUrls.fileUrl(File(jobDir, "profile")),
            arrayOf("SAL_USE_VCLPLUGIN=svp"),
            callback,
        )
        assertTrue("nativeOpen returned 0: ${LokJni.nativeError(0L)}", handle != 0L)

        try {
            val code = LokJni.nativeConvert(
                handle,
                FileUrls.fileUrl(input),
                FileUrls.fileUrl(output),
                "",
                "{\"UseTaggedPDF\":{\"type\":\"boolean\",\"value\":\"true\"}}",
                2_000,
                3,
            )
            assertEquals(0, code)
            assertTrue(output.isFile)
            assertTrue(output.readBytes().take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-")
            assertTrue(
                "expected LOK status-indicator callbacks, got ${callback.events}",
                callback.events.any { it.startsWith("progress:") },
            )
            assertTrue(LokJni.nativeVersion(handle).contains("MockLibreOfficeKit"))
        } finally {
            LokJni.nativeClose(handle)
        }
    }

    @Test
    fun `passes the password to the mock engine`() {
        val jobDir = java.nio.file.Files.createTempDirectory("office2pdf-smoke-enc").toFile()
        val input = File(jobDir, "encrypted.docx").apply { writeText("locked") }
        val output = File(jobDir, "encrypted.pdf")
        val callback = RecordingCallback().apply { password = "secret" }

        val handle = LokJni.nativeOpen(
            "mock_lok",
            installDirectory().absolutePath,
            FileUrls.fileUrl(File(jobDir, "profile")),
            emptyArray(),
            callback,
        )
        assumeTrue("nativeOpen failed", handle != 0L)
        try {
            val code = LokJni.nativeConvert(
                handle,
                FileUrls.fileUrl(input),
                FileUrls.fileUrl(output),
                "",
                "{}",
                2_000,
                3,
            )
            assertEquals(0, code)
            assertTrue(output.isFile)
            assertTrue(callback.events.any { it.startsWith("password:") })
        } finally {
            LokJni.nativeClose(handle)
        }
    }

    companion object {
        private lateinit var hostJniDir: File

        @JvmStatic
        @BeforeClass
        fun loadNativeLibraries() {
            hostJniDir = File(
                System.getProperty("office2pdf.hostJniDir")
                    ?: error("office2pdf.hostJniDir system property is not set"),
            )
            val suffix = if ((System.getProperty("os.name") ?: "").lowercase().contains("mac")) {
                "dylib"
            } else {
                "so"
            }
            val mock = File(hostJniDir, "libmock_lok.$suffix")
            val bridge = File(hostJniDir, "liboffice2pdf_jni.$suffix")
            assertNotNull("mock library missing at $mock", mock.takeIf { it.isFile })
            assertNotNull("bridge library missing at $bridge", bridge.takeIf { it.isFile })
            System.load(mock.absolutePath)
            System.load(bridge.absolutePath)
        }

        private fun installDirectory(): File =
            File(jobDir(), "install").apply { mkdirs() }

        private fun jobDir(): File = File(System.getProperty("java.io.tmpdir"), "office2pdf-smoke-install")
    }
}
