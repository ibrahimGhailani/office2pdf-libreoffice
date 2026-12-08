/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PdfProbe is the page-count / encryption / font oracle used by the engine and tests. */
class PdfProbeTest {

    @Test
    fun `inspects header, page count, permissions and base fonts`() {
        val pdf = """
            %PDF-1.7
            1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj
            2 0 obj << /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >> endobj
            3 0 obj << /Type /Page /Parent 2 0 R >> endobj
            4 0 obj << /Type /Page /Parent 2 0 R >> endobj
            5 0 obj << /Filter /Standard /P -3904 >> endobj
            6 0 obj << /BaseFont /Carlito-Regular >> endobj
            7 0 obj << /BaseFont /LiberationSerif >> endobj
            trailer << /Encrypt 5 0 R >>
            %%EOF
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)

        val info = PdfProbe.inspect(pdf)
        assertTrue(info.isPdf)
        assertEquals("1.7", info.version)
        assertEquals(2, info.pageCount)
        assertTrue(info.encrypted)
        assertEquals(-3904, info.permissions)
        assertEquals(listOf("Carlito-Regular", "LiberationSerif"), info.baseFonts)
    }

    @Test
    fun `non-PDF input reports nothing`() {
        val info = PdfProbe.inspect("not a pdf at all".toByteArray())
        assertFalse(info.isPdf)
        assertNull(info.version)
        assertEquals(0, info.pageCount)
        assertFalse(info.encrypted)
        assertTrue(info.baseFonts.isEmpty())
    }

    @Test
    fun `missing files are handled gracefully`() {
        val info = PdfProbe.inspect(java.io.File("/definitely/not/here.pdf"))
        assertFalse(info.isPdf)
    }
}
