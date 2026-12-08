/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.fixtures

import org.apache.poi.poifs.filesystem.POIFSFileSystem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Hand-built containers for probe edge cases that POI cannot author:
 * truncated archives, CFBF with only one half of the encrypted-OOXML wrapper,
 * a FILEPASS record without a valid workbook, a FIB with `fEncrypted` set, and
 * a PowerPoint `CryptSession10Container`.
 *
 * POI's [POIFSFileSystem] writes a *valid* OLE2 container, which is what makes
 * these deterministic and small.
 */
object MiniContainers {

    fun all(): Map<String, ByteArray> = linkedMapOf(
        "mini/wrong-magic.docx" to ByteArray(64) { 0x41 },
        "mini/zero-byte.docx" to ByteArray(0),
        "mini/truncated-zip.docx" to "PK\u0003\u0004garbage".toByteArray(Charsets.ISO_8859_1),
        "mini/zip-without-office-parts.docx" to zipLikeBytes(),
        "mini/encryption-info-only.doc" to cfb(
            "EncryptionInfo" to encryptionInfo(4, 4),
        ),
        "mini/encrypted-package-only.doc" to cfb(
            "EncryptedPackage" to ByteArray(64) { 0x5A },
        ),
        "mini/encrypted-ooxml-wrapper.docx" to cfb(
            "EncryptionInfo" to encryptionInfo(4, 4),
            "EncryptedPackage" to ByteArray(64) { 0x5A },
        ),
        "mini/standard-encryption-wrapper.docx" to cfb(
            "EncryptionInfo" to encryptionInfo(3, 2),
            "EncryptedPackage" to ByteArray(64) { 0x5A },
        ),
        "mini/word-fib-encrypted.doc" to cfb(
            "WordDocument" to wordFib(encrypted = true, nFib = 0x00C1),
        ),
        "mini/word-fib-encrypted-cryptoapi.doc" to cfb(
            "WordDocument" to wordFib(encrypted = true, nFib = 0x0112),
        ),
        "mini/word-fib-plain.doc" to cfb(
            "WordDocument" to wordFib(encrypted = false, nFib = 0x00C1),
        ),
        "mini/filepass-xor.xls" to cfb(
            "Workbook" to workbookWithFilePass(encryptionType = 0),
        ),
        "mini/filepass-rc4.xls" to cfb(
            "Workbook" to workbookWithFilePass(encryptionType = 1),
        ),
        "mini/ppt-crypt-session.ppt" to cfb(
            "PowerPoint Document" to pptCryptSession(),
        ),
        "mini/cfb-truncated.doc" to cfb("WordDocument" to wordFib(true, 0x00C1)).copyOf(400),
    )

    fun cfb(vararg streams: Pair<String, ByteArray>): ByteArray {
        val filesystem = POIFSFileSystem()
        streams.forEach { (name, bytes) ->
            filesystem.createDocument(ByteArrayInputStream(bytes), name)
        }
        return ByteArrayOutputStream().also { filesystem.writeFilesystem(it) }.toByteArray()
    }

    fun encryptionInfo(major: Int, minor: Int): ByteArray = ByteArray(8).also { bytes ->
        bytes[0] = (major and 0xFF).toByte()
        bytes[2] = (minor and 0xFF).toByte()
    }

    /** Minimal FIB: wIdent, nFib, flags (bit 0x0100 = fEncrypted). */
    fun wordFib(encrypted: Boolean, nFib: Int): ByteArray = ByteArray(512).also { fib ->
        fib[0] = 0xEC.toByte()
        fib[1] = 0xA5.toByte()
        fib[2] = (nFib and 0xFF).toByte()
        fib[3] = ((nFib shr 8) and 0xFF).toByte()
        val flags = if (encrypted) 0x0100 else 0x0000
        fib[0x0A] = (flags and 0xFF).toByte()
        fib[0x0B] = ((flags shr 8) and 0xFF).toByte()
    }

    /** BOF + optional FILEPASS record. */
    fun workbookWithFilePass(encryptionType: Int): ByteArray {
        val output = ByteArrayOutputStream()
        // BOF (BIFF8), 16-byte payload.
        output.write(byteArrayOf(0x09, 0x08, 0x10, 0x00))
        output.write(ByteArray(16))
        // FILEPASS
        output.write(byteArrayOf(0x2F, 0x00, 0x06, 0x00))
        output.write(byteArrayOf((encryptionType and 0xFF).toByte(), 0x00))
        output.write(byteArrayOf(0x01, 0x00, 0x01, 0x00))
        return output.toByteArray()
    }

    fun pptCryptSession(): ByteArray = ByteArray(8).also { bytes ->
        bytes[0] = 0x0F // recVer = container
        bytes[2] = 0x14
        bytes[3] = 0x2F.toByte() // CryptSession10Container (0x2F14)
        // recLen = 0
    }

    /** A ZIP with a local header but no usable central directory. */
    private fun zipLikeBytes(): ByteArray = ByteArray(120).also { bytes ->
        bytes[0] = 0x50
        bytes[1] = 0x4B
        bytes[2] = 0x03
        bytes[3] = 0x04
    }
}
