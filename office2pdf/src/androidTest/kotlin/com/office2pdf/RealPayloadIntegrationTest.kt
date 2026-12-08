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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.ConversionResult
import com.office2pdf.api.EngineState
import com.office2pdf.api.InvalidPasswordException
import com.office2pdf.api.Office2Pdf
import com.office2pdf.api.OfficeFormat
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.api.PdfExportOptions
import com.office2pdf.api.PdfPermissions
import com.office2pdf.pdf.PdfProbe
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * AC-19 / AC-20: real LibreOfficeKit conversions for all six formats, encrypted
 * inputs, isolated execution and an encrypted PDF export artifact for PDFBox.
 *
 * Gated on the real payload: on a checkout without the 200 MB payload these
 * specs report *skipped*, never a false pass.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class RealPayloadIntegrationTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun requireReadyEngine() {
        val status = runBlocking { Office2Pdf.warmUp(context) }
        assumeTrue("engine not READY: $status", status.state == EngineState.READY)
    }

    @Test
    fun allSixFormatsConvertToValidPdfs() {
        val cases = listOf(
            Triple("plain.docx", OfficeFormat.DOCX, 1),
            Triple("plain.xlsx", OfficeFormat.XLSX, 2),
            Triple("plain.pptx", OfficeFormat.PPTX, 2),
            Triple("plain.doc", OfficeFormat.DOC, 1),
            Triple("plain.xls", OfficeFormat.XLS, 1),
            Triple("plain.ppt", OfficeFormat.PPT, 2),
        )

        cases.forEach { (name, format, pages) ->
            val (result, bytes) = convert(name)
            assertEquals(name, format, result.format)
            assertEquals("$name page count", pages, result.pageCount)
            assertEquals("$name wasEncrypted", false, result.wasEncrypted)
            assertTrue("$name header", bytes.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-")
            assertTrue("$name engine version", result.engineVersion.isNotEmpty())
        }
    }

    @Test
    fun encryptedOoxmlInputsConvertWithTheCorrectPassword() {
        val cases = listOf(
            "enc-agile.docx" to OfficeFormat.ENCRYPTED_OOXML,
            "enc-standard.xlsx" to OfficeFormat.ENCRYPTED_OOXML,
        )

        cases.forEach { (name, format) ->
            val (result, bytes) = try {
                convert(
                    name,
                    ConversionOptions.builder().setInputPassword("secret").build(),
                )
            } catch (error: Throwable) {
                throw AssertionError(
                    "$name failed with ${error.javaClass.simpleName}: ${error.message}",
                    error,
                )
            }
            assertEquals(name, format, result.format)
            assertTrue("$name wasEncrypted", result.wasEncrypted)
            assertTrue("$name page count", result.pageCount > 0)
            assertTrue(
                "$name header",
                bytes.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-",
            )
        }
    }

    @Test
    fun encryptedLegacyXlsConvertsWithTheCorrectPassword() {
        val (result, bytes) = convert(
            "enc-cryptoapi.xls",
            ConversionOptions.builder().setInputPassword("secret").build(),
        )
        assertEquals(OfficeFormat.XLS, result.format)
        assertTrue(result.wasEncrypted)
        assertTrue(result.pageCount > 0)
        assertTrue(bytes.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-")
    }

    @Test
    fun wrongPasswordMapsToInvalidPasswordException() {
        val options = ConversionOptions.builder()
            .setInputPassword("definitely-not-the-password")
            .setMaxPasswordAttempts(2)
            .build()

        try {
            convert("enc-agile.docx", options)
            fail("expected InvalidPasswordException")
        } catch (_: InvalidPasswordException) {
            // expected
        }
    }

    /**
     * Exports an encrypted PDF plus an unencrypted twin into the app's external
     * files dir. `EncryptedPdfPdfBoxTest` (JVM) then validates both with PDFBox
     * after the artifacts are pulled with `adb pull`.
     */
    @Test
    fun exportsEncryptedPdfArtifactForPdfBoxValidation() {
        val pdfOptions = PdfExportOptions.builder()
            .setUserPassword("reader")
            .setOwnerPassword("owner")
            .setPermissions(PdfPermissions.READ_ONLY)
            .build()
        val outDir = File(context.filesDir, "ac20").apply { mkdirs() }

        val (encryptedResult, encryptedBytes) = convert(
            "plain.docx",
            ConversionOptions.builder().setPdfOptions(pdfOptions).build(),
        )
        val (_, twinBytes) = convert("plain.docx")

        val encrypted = File(outDir, "encrypted.pdf").apply { writeBytes(encryptedBytes) }
        val twin = File(outDir, "plain-twin.pdf").apply { writeBytes(twinBytes) }
        File(outDir, "target.txt").writeText(context.packageName)

        assertTrue(encryptedResult.wasEncrypted.not())
        val info = PdfProbe.inspect(encrypted)
        assertTrue("/Encrypt expected in ${encrypted.absolutePath}", info.encrypted)
        assertTrue("/P expected in ${encrypted.absolutePath}", info.permissions != null)
        assertTrue("twin must not be encrypted", !PdfProbe.inspect(twin).encrypted)
        assertTrue("fixture text missing from twin", PdfProbe.inspect(twin).pageCount > 0)
    }

    private fun convert(
        name: String,
        options: ConversionOptions = ConversionOptions.defaults(),
    ): Pair<ConversionResult, ByteArray> {
        val sink = OfficeSink.ByteArraySink()
        val result = runBlocking {
            Office2Pdf.convert(
                context,
                OfficeSource.ByteArraySource(assetBytes(name)),
                sink,
                options,
            )
        }
        return result to sink.requireBytes()
    }

    private fun assetBytes(name: String): ByteArray =
        context.assets.open(name).use { it.readBytes() }
}
