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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.office2pdf.internal.FileUrls
import com.office2pdf.pdf.PdfProbe
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * P3 / AC-2: the NDK-built bridge (`liboffice2pdf_jni.so`) drives the mock
 * LibreOfficeKit (`libmock_lok.so`) on a real device — no 200 MB payload needed.
 */
@RunWith(AndroidJUnit4::class)
class MockLokInstrumentedTest {

    private lateinit var jobDir: File
    private var handle: Long = 0L

    @Before
    fun setUp() {
        jobDir = File(context().cacheDir, "mock-jni-${System.nanoTime()}").apply { mkdirs() }
        resetEngine()
    }

    @After
    fun tearDown() {
        LokJni.nativeClose(1L)
        handle = 0L
    }

    /**
     * LibreOfficeKit is a process-global singleton, so a real engine opened by
     * another spec in the same instrumentation process would silently answer
     * these conversions. Drop it (via the registry and the raw handle) before
     * loading the mock.
     */
    private fun resetEngine() {
        runCatching { com.office2pdf.api.Office2Pdf.shutdown() }
        LokJni.nativeClose(1L)
        handle = 0L
    }

    @Test
    fun plainConversionThroughNdkBridge() {
        val callback = DeviceCallback()
        handle = open(callback)
        val (code, output) = convert("plain.docx")

        assertEquals(0, code)
        val info = PdfProbe.inspect(output)
        assertTrue(info.isPdf)
        assertEquals(2, info.pageCount)
        assertEquals(
            listOf(
                "hook_2",
                "registerCallback",
                "setOptionalFeatures",
                "documentLoadWithOptions",
                "saveAs",
                "destroy",
            ),
            calls(output).takeLast(6),
        )
        assertTrue(LokJni.nativeVersion(handle).contains("MockLibreOfficeKit"))
    }

    @Test
    fun filterDataIsForwardedVerbatim() {
        handle = open(DeviceCallback())
        val filter = "{\"EncryptFile\":{\"type\":\"boolean\",\"value\":\"true\"}," +
            "\"DocumentOpenPassword\":{\"type\":\"string\",\"value\":\"reader\"}}"

        val (code, output) = convert("echo.docx", filter)

        assertEquals(0, code)
        assertTrue(
            output.readText(Charsets.ISO_8859_1)
                .contains("% office2pdf-mock-filterdata $filter"),
        )
    }

    @Test
    fun passwordMatrixAcrossTheBridge() {
        val correct = DeviceCallback(password = "secret")
        handle = open(correct)
        assertEquals(0, convert("encrypted.docx").first)
        assertEquals(listOf<String?>("secret"), correct.passwords)
        LokJni.nativeClose(handle)
        handle = 0L

        val wrong = DeviceCallback(password = "wrong")
        handle = open(wrong)
        assertEquals(LokResult.INVALID_PASSWORD.code, convert("encrypted.docx", maxAttempts = 3).first)
        assertEquals(3, wrong.passwords.size)
        assertTrue(LokJni.nativeError(handle).contains("password", ignoreCase = true))
    }

    @Test
    fun progressAndErrorCodes() {
        val callback = DeviceCallback()
        handle = open(callback)
        assertEquals(0, convert("progress.docx").first)
        assertEquals(0, callback.percents.first())
        assertEquals(100, callback.percents.max())
        assertEquals(2, callback.events.count { it == "finish" })

        assertEquals(LokResult.CORRUPTED_DOCUMENT.code, convert("error.docx").first)
        assertTrue(LokJni.nativeError(handle).contains("could not be loaded"))
        assertEquals(LokResult.UNSUPPORTED_FORMAT.code, convert("unsupported.docx").first)
    }

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun open(callback: NativeCallback): Long {
        val opened = LokJni.nativeOpen(
            "mock_lok",
            File(jobDir, "install").apply { mkdirs() }.absolutePath,
            FileUrls.fileUrl(File(jobDir, "profile")),
            arrayOf("SAL_USE_VCLPLUGIN=svp"),
            callback,
        )
        assertTrue("nativeOpen returned 0", opened != 0L)
        return opened
    }

    private fun convert(name: String, filter: String = "{}", maxAttempts: Int = 3): Pair<Int, File> {
        val input = File(jobDir, name).apply { writeText("mock decides by file name") }
        val output = File(jobDir, "out-$name.pdf")
        val code = LokJni.nativeConvert(
            handle,
            FileUrls.fileUrl(input),
            FileUrls.fileUrl(output),
            "",
            filter,
            2_000,
            maxAttempts,
        )
        return code to output
    }

    private fun calls(output: File): List<String> {
        val log = File(output.parentFile, "mock-calls.json").readText()
        val body = Regex("\"calls\":\\[(.*?)]").find(log)?.groupValues?.get(1).orEmpty()
        return if (body.isBlank()) emptyList() else body.split(",").map { it.trim().removeSurrounding("\"") }
    }

    private class DeviceCallback(var password: String? = null) : NativeCallback {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val passwords = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val percents = java.util.Collections.synchronizedList(mutableListOf<Int>())

        override fun onPasswordRequired(url: String, attempt: Int): String? {
            events += "password:$attempt"
            passwords += password
            return password
        }

        override fun onStatusStart(text: String) {
            events += "start:$text"
        }

        override fun onStatusProgress(percent: Int) {
            percents += percent
        }

        override fun onStatusFinish() {
            events += "finish"
        }

        override fun onError(json: String) = Unit
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadLibraries() {
            System.loadLibrary("mock_lok")
            System.loadLibrary("office2pdf_jni")
        }

        @JvmStatic
        @AfterClass
        fun unloadEngine() {
            runCatching { com.office2pdf.api.Office2Pdf.shutdown() }
            LokJni.nativeClose(1L)
        }
    }
}
