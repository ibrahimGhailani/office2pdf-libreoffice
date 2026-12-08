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
import com.office2pdf.fixtures.MiniContainers
import com.office2pdf.internal.ByteArrayByteReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AC-10: encryption probe across the real cipher matrix plus adversarial containers. */
class EncryptionProbeTest {

    private fun probe(bytes: ByteArray): EncryptionStatus =
        EncryptionProbe.probe(ByteArrayByteReader(bytes))

    private fun scheme(bytes: ByteArray): EncryptionScheme {
        val status = probe(bytes)
        assertTrue("expected encrypted bytes, got $status", status is EncryptionStatus.Required)
        return (status as EncryptionStatus.Required).scheme
    }

    @Test
    fun `plain documents report none`() {
        listOf("plain.docx", "plain.xlsx", "plain.pptx", "plain.doc", "plain.xls", "plain.ppt")
            .forEach { name ->
                assertEquals(name, EncryptionStatus.None, probe(TestSupport.bytes(name)))
            }
    }

    @Test
    fun `encrypted OOXML distinguishes agile from standard`() {
        assertEquals(EncryptionScheme.AGILE, scheme(TestSupport.bytes("enc-agile.docx")))
        assertEquals(EncryptionScheme.STANDARD, scheme(TestSupport.bytes("enc-standard.docx")))
        assertEquals(EncryptionScheme.AGILE, scheme(TestSupport.miniBytes("mini/encrypted-ooxml-wrapper.docx")))
        assertEquals(
            EncryptionScheme.STANDARD,
            scheme(TestSupport.miniBytes("mini/standard-encryption-wrapper.docx")),
        )
    }

    @Test
    fun `legacy schemes are named from the FIB, BIFF and PPT records`() {
        assertEquals(EncryptionScheme.WORD_RC4, scheme(TestSupport.miniBytes("mini/word-fib-encrypted.doc")))
        assertEquals(
            EncryptionScheme.WORD_CRYPTOAPI,
            scheme(TestSupport.miniBytes("mini/word-fib-encrypted-cryptoapi.doc")),
        )
        assertEquals(EncryptionScheme.EXCEL_XOR, scheme(TestSupport.miniBytes("mini/filepass-xor.xls")))
        assertEquals(EncryptionScheme.EXCEL_RC4, scheme(TestSupport.miniBytes("mini/filepass-rc4.xls")))
        assertEquals(
            EncryptionScheme.PPT_CRYPTOAPI,
            scheme(TestSupport.miniBytes("mini/ppt-crypt-session.ppt")),
        )
    }

    @Test
    fun `BIFF FILEPASS carrying CryptoAPI version info maps to EXCEL_CRYPTOAPI`() {
        // FILEPASS, length 6: wEncryptionType=1, EncryptionVersionInfo major=4 minor=2.
        val workbook = byteArrayOf(
            0x2F, 0x00, 0x06, 0x00,
            0x01, 0x00,
            0x04, 0x00,
            0x02, 0x00,
        )
        assertEquals(EncryptionScheme.EXCEL_CRYPTOAPI, scheme(MiniContainers.cfb("Workbook" to workbook)))
    }

    @Test
    fun `real encrypted XLS fixture is reported as encrypted`() {
        val status = probe(TestSupport.bytes("enc-cryptoapi.xls"))
        assertTrue("expected a Protected status, got $status", status is EncryptionStatus.Required)
        assertTrue(
            "unexpected legacy scheme ${(status as EncryptionStatus.Required).scheme}",
            status.scheme in setOf(EncryptionScheme.EXCEL_RC4, EncryptionScheme.EXCEL_CRYPTOAPI),
        )
    }

    @Test
    fun `half an encrypted wrapper is not treated as encrypted`() {
        assertEquals(EncryptionStatus.None, probe(TestSupport.miniBytes("mini/encryption-info-only.doc")))
        assertEquals(EncryptionStatus.None, probe(TestSupport.miniBytes("mini/encrypted-package-only.doc")))
    }

    @Test
    fun `truncated or hostile containers degrade safely`() {
        assertEquals(EncryptionStatus.None, probe(TestSupport.miniBytes("mini/cfb-truncated.doc")))
        assertEquals(EncryptionStatus.None, probe(TestSupport.miniBytes("mini/zero-byte.docx")))

        // Valid magic with a bogus FAT sector count must not allocate or spin.
        val hostile = ByteArray(1024).also { bytes ->
            byteArrayOf(
                0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
                0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
            ).copyInto(bytes)
            bytes[30] = 9 // sectorShift = 512-byte sectors
            bytes[44] = 0xFF.toByte()
            bytes[45] = 0xFF.toByte() // numberOfFatSectors = 65535 (> cap)
        }
        assertEquals(EncryptionStatus.None, probe(hostile))
    }

    @Test
    fun `public isEncrypted never needs the native engine`() {
        assertFalse(Office2Pdf.isEncrypted(TestSupport.bytes("plain.docx")).isEncrypted)
        assertTrue(Office2Pdf.isEncrypted(TestSupport.bytes("enc-agile.docx")).isEncrypted)
    }
}
