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

import com.office2pdf.internal.ByteReader
import com.office2pdf.internal.LittleEndian

/** Result of a pure header encryption probe. */
sealed class EncryptionStatus {
    /** The document is not encrypted. */
    data object None : EncryptionStatus()

    /** A password is required; [scheme] names the protection actually found. */
    data class Required(val scheme: EncryptionScheme) : EncryptionStatus()

    val isEncrypted: Boolean get() = this is Required
}

/**
 * Pure header probe for password protection.
 *
 * Works entirely on the container metadata — no document part is decrypted and
 * the native engine is never loaded — so it is fast enough (< 50 ms for a 5 MB
 * document) to run before deciding whether to show a password prompt.
 */
object EncryptionProbe {
    private const val FIB_FLAG_ENCRYPTED = 0x0100
    private const val BIFF_FILEPASS = 0x002F
    private const val BIFF_EOF = 0x000A
    private const val PPT_CRYPT_SESSION_CONTAINER = 0x2F14

    fun probe(reader: ByteReader): EncryptionStatus {
        val head = reader.readAt(0, 8)
        if (head.size < 8) return EncryptionStatus.None

        // Plain ZIP-based OOXML is never encrypted; encrypted OOXML is an OLE2 wrapper.
        if (head.isZipMagic()) return EncryptionStatus.None

        if (!head.isCfbMagic()) return EncryptionStatus.None
        val cfb = CfbView.open(reader) ?: return EncryptionStatus.None

        if (cfb.hasStream("EncryptionInfo") && cfb.hasStream("EncryptedPackage")) {
            return EncryptionStatus.Required(schemeFromEncryptionInfo(cfb))
        }

        probeWord(cfb)?.let { return EncryptionStatus.Required(it) }
        probeExcel(cfb)?.let { return EncryptionStatus.Required(it) }
        probePowerPoint(cfb)?.let { return EncryptionStatus.Required(it) }

        return EncryptionStatus.None
    }

    private fun probeWord(cfb: CfbView): EncryptionScheme? {
        val fib = cfb.readStream("WordDocument", 512) ?: return null
        if (fib.size < 12) return null
        val flags = LittleEndian.u16(fib, 0x0A)
        if (flags < 0 || flags and FIB_FLAG_ENCRYPTED == 0) return null
        val nFib = LittleEndian.u16(fib, 0x02)
        return if (nFib >= 0x0112) EncryptionScheme.WORD_CRYPTOAPI else EncryptionScheme.WORD_RC4
    }

    private fun probeExcel(cfb: CfbView): EncryptionScheme? {
        val workbook = cfb.readStream("Workbook", 64 * 1024)
            ?: cfb.readStream("Book", 64 * 1024)
            ?: return null
        var cursor = 0
        var records = 0
        while (cursor + 4 <= workbook.size && records < 128) {
            records++
            val id = LittleEndian.u16(workbook, cursor)
            val length = LittleEndian.u16(workbook, cursor + 2)
            if (id < 0 || length < 0) return null
            if (id == BIFF_FILEPASS) {
                val typeOffset = cursor + 4
                if (typeOffset + 2 > workbook.size) return EncryptionScheme.UNKNOWN
                val encryptionType = LittleEndian.u16(workbook, typeOffset)
                if (encryptionType == 0) return EncryptionScheme.EXCEL_XOR
                // CryptoAPI variants embed the standard EncryptionVersionInfo next.
                val major = LittleEndian.u16(workbook, typeOffset + 2)
                val minor = LittleEndian.u16(workbook, typeOffset + 4)
                if (major == 4 && (minor == 2 || minor == 4)) return EncryptionScheme.EXCEL_CRYPTOAPI
                return EncryptionScheme.EXCEL_RC4
            }
            if (id == BIFF_EOF) return null
            cursor += 4 + length
        }
        return null
    }

    private fun probePowerPoint(cfb: CfbView): EncryptionScheme? {
        val stream = cfb.readStream("PowerPoint Document", 256 * 1024) ?: return null
        var cursor = 0
        var records = 0
        while (cursor + 8 <= stream.size && records < 4096) {
            records++
            val options = LittleEndian.u16(stream, cursor)
            val recordType = LittleEndian.u16(stream, cursor + 2)
            val length = LittleEndian.i32(stream, cursor + 4)
            if (recordType < 0 || length < 0) return null
            val recVer = options and 0x000F
            if (recordType == PPT_CRYPT_SESSION_CONTAINER) return EncryptionScheme.PPT_CRYPTOAPI
            // Container records (recVer == 0xF) hold children in place; others carry a payload.
            cursor += if (recVer == 0x0F) 8 else 8 + length
        }
        return null
    }

    private fun schemeFromEncryptionInfo(cfb: CfbView): EncryptionScheme {
        val info = cfb.readStream("EncryptionInfo", 64) ?: return EncryptionScheme.UNKNOWN
        if (info.size < 4) return EncryptionScheme.UNKNOWN
        val major = LittleEndian.u16(info, 0)
        val minor = LittleEndian.u16(info, 2)
        return when {
            major == 4 && minor == 4 -> EncryptionScheme.AGILE
            major == 3 && minor == 2 -> EncryptionScheme.STANDARD
            major == 4 && minor == 2 -> EncryptionScheme.STANDARD
            major == 2 && minor == 2 -> EncryptionScheme.STANDARD
            else -> EncryptionScheme.UNKNOWN
        }
    }

    private fun ByteArray.isZipMagic(): Boolean =
        size >= 4 && this[0] == 0x50.toByte() && this[1] == 0x4B.toByte()

    private fun ByteArray.isCfbMagic(): Boolean {
        if (size < 8) return false
        val magic = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
        )
        for (i in magic.indices) if (this[i] != magic[i]) return false
        return true
    }
}
