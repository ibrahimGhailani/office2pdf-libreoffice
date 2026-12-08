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

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * AC-20: validates a *real* encrypted PDF exported on device by LibreOfficeKit.
 *
 * The artifact pair (`encrypted.pdf` + `plain-twin.pdf`) is written by
 * `RealPayloadIntegrationTest` into the app's external files dir and then pulled
 * with `adb pull`. When the artifact is absent (the device gate is gated on the
 * 200 MB payload being provisioned) this spec is skipped, never faked.
 */
class EncryptedPdfPdfBoxTest {

    private fun artifactDir(): File {
        System.getenv("OFFICE2PDF_AC20_DIR")?.let { return File(it) }
        val projectRoot = System.getProperty("office2pdf.projectRoot") ?: "."
        return File(projectRoot, "build/ac20")
    }

    private fun artifacts(): Pair<File, File> {
        val dir = artifactDir()
        val encrypted = File(dir, "encrypted.pdf")
        val twin = File(dir, "plain-twin.pdf")
        assumeTrue(
            "AC-20 artifacts not present in $dir (run the device gate, then adb pull)",
            encrypted.isFile && twin.isFile,
        )
        return encrypted to twin
    }

    @Test
    fun `encrypted output opens with the user password and rejects a wrong or missing one`() {
        val (encrypted, _) = artifacts()

        try {
            PDDocument.load(encrypted)
            throw AssertionError("encrypted PDF opened without a password")
        } catch (_: InvalidPasswordException) {
            // expected
        }

        try {
            PDDocument.load(encrypted, "definitely-wrong")
            throw AssertionError("encrypted PDF opened with a wrong password")
        } catch (_: InvalidPasswordException) {
            // expected
        }

        PDDocument.load(encrypted, "reader").use { document ->
            assertTrue(document.isEncrypted)
            val permission = document.currentAccessPermission
            assertTrue("printing should be allowed", permission.canPrint())
            assertFalse("copying was restricted", permission.canExtractContent())
            assertFalse("content editing was restricted", permission.canModify())
            assertFalse("annotations were restricted", permission.canModifyAnnotations())
            assertFalse("form filling was restricted", permission.canFillInForm())
        }
    }

    @Test
    fun `permissions bits and content match the unencrypted twin`() {
        val (encrypted, twin) = artifacts()

        val probe = PdfProbe.inspect(encrypted)
        assertTrue("/Encrypt must be present", probe.encrypted)
        assertTrue("/P must be present", probe.permissions != null)

        val encryptedText = PDDocument.load(encrypted, "reader").use {
            PDFTextStripper().apply { startPage = 1; endPage = it.numberOfPages }.getText(it)
        }
        val twinText = PDDocument.load(twin).use {
            PDFTextStripper().apply { startPage = 1; endPage = it.numberOfPages }.getText(it)
        }

        assertTrue("encrypted output has no extractable text", encryptedText.isNotBlank())
        assertEquals(normalise(twinText), normalise(encryptedText))
    }

    private fun normalise(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()
}
