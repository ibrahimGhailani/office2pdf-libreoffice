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
import com.office2pdf.pdf.PdfProbe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * AC-3 / AC-5 / AC-8: full conversions through the real JNI bridge against
 * `libmock_lok`, including call order, FilterData echo, error text and progress.
 */
class HostJniMockLokTest {

    private lateinit var jobDir: File
    private var handle: Long = 0L

    @Before
    fun setUp() {
        jobDir = Files.createTempDirectory("office2pdf-jni").toFile()
        LokJni.nativeClose(0L) // drop any engine a previous spec left open
    }

    @After
    fun tearDown() {
        if (handle != 0L) LokJni.nativeClose(handle)
        handle = 0L
    }

    private fun open(callback: NativeCallback): Long {
        handle = HostJniSupport.open(jobDir, callback)
        assertTrue("nativeOpen returned 0", handle != 0L)
        return handle
    }

    private fun convert(
        name: String,
        filterData: String = "{}",
        maxAttempts: Int = 3,
    ): Pair<Int, File> {
        val input = File(jobDir, name).apply { writeText("mock decides by file name") }
        val output = File(jobDir, "out-${name}.pdf")
        val code = LokJni.nativeConvert(
            handle,
            FileUrls.fileUrl(input),
            FileUrls.fileUrl(output),
            "",
            filterData,
            2_000,
            maxAttempts,
        )
        return code to output
    }

    @Test
    fun `plain conversion produces a PDF and the exact LOK call order`() {
        val callback = RecordingCallback()
        open(callback)

        val (code, output) = convert("plain.docx")
        assertEquals(0, code)
        assertTrue(output.isFile)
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
            HostJniSupport.calls(output).takeLast(6),
        )
        assertTrue(LokJni.nativeVersion(handle).contains("MockLibreOfficeKit"))

        LokJni.nativeClose(handle)
        handle = 0L
        assertEquals("", LokJni.nativeVersion(0L))
        // After close the singleton engine is gone, so a conversion must fail with ENGINE_NOT_LOADED.
        val input = File(jobDir, "plain-again.docx").apply { writeText("x") }
        assertEquals(
            LokResult.ENGINE_NOT_LOADED.code,
            LokJni.nativeConvert(
                handle,
                FileUrls.fileUrl(input),
                FileUrls.fileUrl(File(jobDir, "after-close.pdf")),
                "",
                "{}",
                2_000,
                3,
            ),
        )
    }

    @Test
    fun `FilterData is echoed verbatim to the export filter`() {
        open(RecordingCallback())
        val filter = "{\"EncryptFile\":{\"type\":\"boolean\",\"value\":\"true\"}," +
            "\"DocumentOpenPassword\":{\"type\":\"string\",\"value\":\"reader\"}}"

        val (code, output) = convert("echo.docx", filter)
        assertEquals(0, code)

        val text = output.readText(Charsets.ISO_8859_1)
        assertTrue("filter data not forwarded: $filter", text.contains("% office2pdf-mock-filterdata $filter"))
        assertTrue(HostJniSupport.callLog(output).contains("\"filterData\""))
        assertEquals("echo", Regex("\"mode\":\"([^\"]+)\"").find(HostJniSupport.callLog(output))?.groupValues?.get(1))
    }

    @Test
    fun `load failure keeps the native error text and maps to CORRUPTED_DOCUMENT`() {
        open(RecordingCallback())
        val (code, _) = convert("error.docx")

        assertEquals(LokResult.CORRUPTED_DOCUMENT.code, code)
        assertTrue(LokJni.nativeError(handle).contains("could not be loaded"))
    }

    @Test
    fun `unsupported input maps to UNSUPPORTED_FORMAT`() {
        open(RecordingCallback())
        val (code, _) = convert("unsupported.docx")

        assertEquals(LokResult.UNSUPPORTED_FORMAT.code, code)
        assertTrue(LokJni.nativeError(handle).contains("no filter"))
    }

    @Test
    fun `status indicator callbacks are delivered for load and export`() {
        val callback = RecordingCallback()
        open(callback)

        val (code, _) = convert("progress.docx")
        assertEquals(0, code)

        assertEquals(0, callback.percents.first())
        assertEquals(100, callback.percents.max())
        assertEquals(2, callback.events.count { it.startsWith("start:") })
        assertEquals(2, callback.events.count { it == "finish" })
    }

    @Test
    fun `correct password unlocks an encrypted document`() {
        val callback = RecordingCallback(password = "secret")
        open(callback)

        val (code, output) = convert("encrypted.docx")
        assertEquals(0, code)
        assertTrue(output.isFile)
        assertEquals(listOf<String?>("secret"), callback.passwords)
        assertTrue(callback.events.contains("password:1"))
    }

    @Test
    fun `wrong password is retried maxPasswordAttempts times then reports INVALID_PASSWORD`() {
        val callback = RecordingCallback(password = "wrong")
        open(callback)

        val (code, _) = convert("encrypted.docx", maxAttempts = 3)

        assertEquals(LokResult.INVALID_PASSWORD.code, code)
        assertEquals(listOf<String?>("wrong", "wrong", "wrong"), callback.passwords)
        assertTrue(LokJni.nativeError(handle).contains("password", ignoreCase = true))
    }

    @Test
    fun `aborting the password prompt reports PASSWORD_REQUIRED`() {
        val callback = RecordingCallback(password = null)
        open(callback)

        val (code, _) = convert("encrypted.docx")

        assertEquals(LokResult.PASSWORD_REQUIRED.code, code)
        assertEquals(listOf<String?>(null), callback.passwords)
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadNativeLibraries() = HostJniSupport.ensureLoaded()
    }
}
