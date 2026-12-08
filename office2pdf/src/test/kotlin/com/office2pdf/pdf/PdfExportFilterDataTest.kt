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

import com.office2pdf.api.InvalidPdfExportOptionsException
import com.office2pdf.api.PdfExportOptions
import com.office2pdf.api.PdfPermissions
import com.office2pdf.api.PdfPrintPermission
import com.office2pdf.api.PdfVersion
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * AC-5 / AC-6: the string handed to `saveAs(url, "pdf", …)` must be the
 * LibreOfficeKit JSON *FilterOptions* contract, i.e. a top-level object whose
 * values are `{"type":…,"value":…}`. A `{"FilterData":{…}}` wrapper or bare
 * scalars are silently ignored by LibreOfficeKit (verified against payload
 * 26.2.7.3: the exported PDF is then not encrypted and permissions are default).
 *
 * `RestrictPermissions` is mandatory for `Printing` / `Changes` /
 * `EnableCopyingOfContent` / `EnableTextAccessForAccessibilityTools` to apply.
 */
class PdfExportFilterDataTest {

    private fun bool(value: Boolean) =
        "{\"type\":\"boolean\",\"value\":\"${if (value) "true" else "false"}\"}"

    private fun string(value: String) = "{\"type\":\"string\",\"value\":\"$value\"}"

    private fun long(value: Int) = "{\"type\":\"long\",\"value\":\"$value\"}"

    @Test
    fun `rich options serialise to the LibreOfficeKit FilterOptions contract`() {
        val options = PdfExportOptions.builder()
            .setUserPassword("open")
            .setOwnerPassword("owner")
            .setPermissions(PdfPermissions.READ_ONLY)
            .setPdfVersion(PdfVersion.PDF_1_7)
            .setPageRange("1-3,7")
            .setJpegQuality(80)
            .setMaxImageResolutionDpi(300)
            .setTaggedPdf(true)
            .setPdfUa(true)
            .setExportBookmarks(false)
            .setExportFormFields(false)
            .setEmbedStandardFonts(true)
            .setIsAddStream(true)
            .build()

        val expected = "{" +
            "\"Changes\":${long(0)}," +
            "\"DocumentOpenPassword\":${string("open")}," +
            "\"EmbedStandardFonts\":${bool(true)}," +
            "\"EnableCopyingOfContent\":${bool(false)}," +
            "\"EnableTextAccessForAccessibilityTools\":${bool(true)}," +
            "\"EncryptFile\":${bool(true)}," +
            "\"ExportBookmarks\":${bool(false)}," +
            "\"ExportFormFields\":${bool(false)}," +
            "\"IsAddStream\":${bool(true)}," +
            "\"MaxImageResolution\":${long(300)}," +
            "\"PDFUACompliance\":${bool(true)}," +
            "\"PageRange\":${string("1-3,7")}," +
            "\"PermissionPassword\":${string("owner")}," +
            "\"Printing\":${long(2)}," +
            "\"Quality\":${long(80)}," +
            "\"ReduceImageResolution\":${bool(true)}," +
            "\"RestrictPermissions\":${bool(true)}," +
            "\"SelectPdfVersion\":${long(17)}," +
            "\"UseTaggedPDF\":${bool(true)}" +
            "}"

        assertEquals(expected, PdfExportFilterData.build(options))
    }

    @Test
    fun `password-only encryption uses typed values and no RestrictPermissions`() {
        val options = PdfExportOptions.builder().setUserPassword("secret").build()
        val json = PdfExportFilterData.build(options)

        assertEquals(true, json.contains("\"EncryptFile\":${bool(true)}"))
        assertEquals(true, json.contains("\"DocumentOpenPassword\":${string("secret")}"))
        // No owner password was given: the user password doubles as the permission password.
        assertEquals(true, json.contains("\"PermissionPassword\":${string("secret")}"))
        assertEquals(
            "permissions are not restricted, so RestrictPermissions must not be sent",
            false,
            json.contains("\"RestrictPermissions\""),
        )
    }

    @Test
    fun `an otherwise empty option set serialises to an empty object`() {
        // embedStandardFonts is on by default (advisory key); switch it off to prove the empty case.
        val options = PdfExportOptions.builder().setEmbedStandardFonts(false).build()
        assertEquals("{}", PdfExportFilterData.build(options))
    }

    @Test
    fun `PDF-A cannot be combined with encryption or permission restrictions`() {
        val pdfAWithPassword = PdfExportOptions.builder()
            .setPdfVersion(PdfVersion.PDF_A_2B)
            .setUserPassword("secret")
            .build()
        assertInvalid { PdfExportFilterData.build(pdfAWithPassword) }

        val pdfAWithPermissions = PdfExportOptions.builder()
            .setPdfVersion(PdfVersion.PDF_A_1B)
            .setPermissions(PdfPermissions.READ_ONLY)
            .setOwnerPassword("owner")
            .build()
        assertInvalid { PdfExportFilterData.build(pdfAWithPermissions) }
    }

    @Test
    fun `PDF-A forces tagged PDF and the typed SelectPdfVersion value`() {
        val options = PdfExportOptions.builder()
            .setPdfVersion(PdfVersion.PDF_A_3B)
            .setEmbedStandardFonts(false)
            .build()
        assertEquals(
            "{\"SelectPdfVersion\":${long(3)},\"UseTaggedPDF\":${bool(true)}}",
            PdfExportFilterData.build(options),
        )
    }

    @Test
    fun `SelectPdfVersion integers match LibreOffice`() {
        val expected = mapOf(
            PdfVersion.DEFAULT to 0,
            PdfVersion.PDF_A_1B to 1,
            PdfVersion.PDF_A_2B to 2,
            PdfVersion.PDF_A_3B to 3,
            PdfVersion.PDF_A_4 to 4,
            PdfVersion.PDF_1_5 to 15,
            PdfVersion.PDF_1_6 to 16,
            PdfVersion.PDF_1_7 to 17,
            PdfVersion.PDF_2_0 to 20,
        )
        expected.forEach { (version, value) ->
            assertEquals(version.name, value, version.selectPdfVersion)
        }
    }

    @Test
    fun `page range syntax is validated and emitted as a typed string`() {
        listOf("1-3,7", "1 - 3, 7", "4").forEach { range ->
            assertEquals(
                true,
                PdfExportFilterData.build(
                    PdfExportOptions.builder().setPageRange(range).build(),
                ).contains("\"PageRange\":${string(range)}"),
            )
        }
        listOf("1-3; DROP", "pages 1-3", "-", "abc", "1-3x").forEach { range ->
            assertInvalid {
                PdfExportFilterData.build(PdfExportOptions.builder().setPageRange(range).build())
            }
        }
    }

    @Test
    fun `quality, DPI and permission contradictions are rejected`() {
        assertInvalid {
            PdfExportFilterData.build(PdfExportOptions.builder().setJpegQuality(0).build())
        }
        assertInvalid {
            PdfExportFilterData.build(PdfExportOptions.builder().setJpegQuality(101).build())
        }
        assertInvalid {
            PdfExportFilterData.build(PdfExportOptions.builder().setMaxImageResolutionDpi(0).build())
        }
        // Restricting permissions requires an explicit owner password.
        assertInvalid {
            PdfExportFilterData.build(
                PdfExportOptions.builder().setPermissions(PdfPermissions.READ_ONLY).build(),
            )
        }
    }

    @Test
    fun `printing and changes ladders follow LibreOffice`() {
        assertEquals(0, PdfPrintPermission.NONE.loValue)
        assertEquals(1, PdfPrintPermission.LOW.loValue)
        assertEquals(2, PdfPrintPermission.HIGH.loValue)

        assertEquals(0, PdfExportFilterData.changesLadder(PdfPermissions.READ_ONLY))
        assertEquals(
            2,
            PdfExportFilterData.changesLadder(
                PdfPermissions(modifyContent = false, modifyAnnotations = false, fillForms = true),
            ),
        )
        assertEquals(
            3,
            PdfExportFilterData.changesLadder(
                PdfPermissions(modifyContent = false, modifyAnnotations = true, fillForms = false),
            ),
        )
        assertEquals(4, PdfExportFilterData.changesLadder(PdfPermissions.ALL_ALLOWED))
    }

    private fun assertInvalid(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected InvalidPdfExportOptionsException")
        } catch (_: InvalidPdfExportOptionsException) {
            // expected
        }
    }
}
