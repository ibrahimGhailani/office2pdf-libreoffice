/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.probe

import com.office2pdf.TestSupport
import com.office2pdf.api.Office2Pdf
import com.office2pdf.api.OfficeFormat
import com.office2pdf.api.OfficeSource
import com.office2pdf.internal.ByteArrayByteReader
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** AC-9: classify the six Office formats (plus encrypted OOXML) from bytes only. */
class FormatDetectorTest {

    private fun detect(bytes: ByteArray) = FormatDetector.detect(ByteArrayByteReader(bytes))

    @Test
    fun `classifies all six formats from their container bytes`() {
        val expected = linkedMapOf(
            "plain.docx" to OfficeFormat.DOCX,
            "plain.xlsx" to OfficeFormat.XLSX,
            "plain.pptx" to OfficeFormat.PPTX,
            "plain.doc" to OfficeFormat.DOC,
            "plain.xls" to OfficeFormat.XLS,
            "plain.ppt" to OfficeFormat.PPT,
        )
        expected.forEach { (name, format) ->
            assertEquals(name, format, detect(TestSupport.bytes(name)))
        }
    }

    @Test
    fun `classifies the encrypted OOXML wrapper`() {
        assertEquals(OfficeFormat.ENCRYPTED_OOXML, detect(TestSupport.bytes("enc-agile.docx")))
        assertEquals(OfficeFormat.ENCRYPTED_OOXML, detect(TestSupport.bytes("enc-standard.xlsx")))
    }

    @Test
    fun `detection ignores the file name and extension`() {
        val temp = TestSupport.tempDir()
        val renamedXlsx = File(temp, "totally-wrong.bin").apply {
            writeBytes(TestSupport.bytes("plain.xlsx"))
        }
        val renamedPptx = File(temp, "no-extension").apply {
            writeBytes(TestSupport.bytes("plain.pptx"))
        }

        assertEquals(OfficeFormat.XLSX, Office2Pdf.detect(OfficeSource.FileSource(renamedXlsx)))
        assertEquals(OfficeFormat.PPTX, Office2Pdf.detect(OfficeSource.FileSource(renamedPptx)))
        assertEquals(
            OfficeFormat.DOCX,
            Office2Pdf.detect(OfficeSource.ByteArraySource(TestSupport.bytes("plain.docx"))),
        )
    }

    @Test
    fun `garbage and truncated input are unknown`() {
        assertEquals(OfficeFormat.UNKNOWN, detect(TestSupport.miniBytes("mini/wrong-magic.docx")))
        assertEquals(OfficeFormat.UNKNOWN, detect(TestSupport.miniBytes("mini/zero-byte.docx")))
        assertEquals(OfficeFormat.UNKNOWN, detect(TestSupport.miniBytes("mini/truncated-zip.docx")))
        assertEquals(
            OfficeFormat.UNKNOWN,
            detect(TestSupport.miniBytes("mini/zip-without-office-parts.docx")),
        )
    }

    @Test
    fun `adversarial CFBF header is rejected instead of hanging`() {
        // Valid magic, zeroed header: sectorShift == 0 is not 9/12, so the view must bail out.
        val bogus = ByteArray(1024).also {
            byteArrayOf(
                0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
                0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
            ).copyInto(it)
        }
        assertEquals(OfficeFormat.UNKNOWN, detect(bogus))
    }

    @Test
    fun `rtf is recognised by its signature`() {
        assertEquals(
            OfficeFormat.RTF,
            detect("{\\rtf1\\ansi hello}".toByteArray(Charsets.US_ASCII)),
        )
    }
}
