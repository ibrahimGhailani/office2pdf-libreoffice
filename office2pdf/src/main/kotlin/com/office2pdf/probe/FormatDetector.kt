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

import com.office2pdf.api.OfficeFormat
import com.office2pdf.internal.ByteReader

/**
 * Fast, dependency-free format classification from the document container only.
 *
 * Never consults the file name or extension, never inflates document parts and
 * never touches the native engine, so `Office2Pdf.detect()` is safe to call on
 * the main thread for a badge in the UI.
 */
object FormatDetector {
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val ZIP_EMPTY_MAGIC = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
    private val CFBF_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
    )
    private val RTF_MAGIC = "{\\rtf".toByteArray(Charsets.US_ASCII)

    fun detect(reader: ByteReader): OfficeFormat {
        val head = reader.readAt(0, 16)
        if (head.size < 4) return OfficeFormat.UNKNOWN

        if (head.startsWith(RTF_MAGIC)) return OfficeFormat.RTF

        if (head.startsWith(ZIP_MAGIC) || head.startsWith(ZIP_EMPTY_MAGIC)) {
            return detectZip(reader)
        }
        if (head.startsWith(CFBF_MAGIC)) {
            return detectCfb(reader)
        }
        return OfficeFormat.UNKNOWN
    }

    private fun detectZip(reader: ByteReader): OfficeFormat {
        val zip = ZipView.open(reader) ?: return OfficeFormat.UNKNOWN
        if (zip.hasEntry("word/document.xml")) return OfficeFormat.DOCX
        if (zip.hasEntry("xl/workbook.xml")) return OfficeFormat.XLSX
        if (zip.hasEntry("ppt/presentation.xml")) return OfficeFormat.PPTX
        if (zip.hasEntry("content.xml")) {
            val mime = zip.readEntry("mimetype", 256)?.toString(Charsets.US_ASCII).orEmpty()
            return when {
                mime.contains("opendocument.text") -> OfficeFormat.ODT
                mime.contains("opendocument.spreadsheet") -> OfficeFormat.ODS
                mime.contains("opendocument.presentation") -> OfficeFormat.ODP
                else -> OfficeFormat.UNKNOWN
            }
        }
        val contentTypes = zip.readEntry("[Content_Types].xml", 64 * 1024)
            ?.toString(Charsets.UTF_8)
            .orEmpty()
        return when {
            contentTypes.contains("wordprocessingml") -> OfficeFormat.DOCX
            contentTypes.contains("spreadsheetml") -> OfficeFormat.XLSX
            contentTypes.contains("presentationml") -> OfficeFormat.PPTX
            else -> OfficeFormat.UNKNOWN
        }
    }

    private fun detectCfb(reader: ByteReader): OfficeFormat {
        val cfb = CfbView.open(reader) ?: return OfficeFormat.UNKNOWN
        // ECMA-376 encrypted OOXML: the payload is an OLE2 wrapper.
        if (cfb.hasStream("EncryptionInfo") && cfb.hasStream("EncryptedPackage")) {
            return OfficeFormat.ENCRYPTED_OOXML
        }
        if (cfb.hasStream("WordDocument")) return OfficeFormat.DOC
        if (cfb.hasStream("Workbook") || cfb.hasStream("Book")) return OfficeFormat.XLS
        if (cfb.hasStream("PowerPoint Document")) return OfficeFormat.PPT
        return OfficeFormat.UNKNOWN
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }
}
