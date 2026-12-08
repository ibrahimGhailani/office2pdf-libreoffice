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

import java.io.File

/** Facts extracted from a generated PDF without a PDF library. */
data class PdfInfo(
    val isPdf: Boolean,
    val version: String?,
    val pageCount: Int,
    val encrypted: Boolean,
    /** Raw `/P` value from the encryption dictionary, if present. */
    val permissions: Int?,
    /** `/BaseFont` names found in the document (used by font-pipeline tests). */
    val baseFonts: List<String>,
)

/**
 * Minimal PDF inspector used for `ConversionResult.pageCount`, for validating
 * encrypted output and for asserting the font substitution pipeline actually
 * embedded the metric-compatible fonts.
 *
 * It is intentionally heuristic: it scans for uncompressed object dictionaries,
 * which is what LibreOffice's PDF writer emits for the page tree and fonts.
 */
object PdfProbe {
    private val PAGE = Regex("/Type\\s*/Page(?![A-Za-z])")
    private val BASE_FONT = Regex("/BaseFont\\s*/([#A-Za-z0-9+\\-.]+)")
    private val ENCRYPT = Regex("/Encrypt\\s*(\\d+\\s+\\d+\\s+R|<<)")
    private val PERMISSIONS = Regex("/P\\s+(-?\\d+)")

    fun inspect(bytes: ByteArray): PdfInfo {
        val text = String(bytes, Charsets.ISO_8859_1)
        val isPdf = text.startsWith("%PDF-")
        val version = if (isPdf) {
            text.substring(5, minOf(text.length, 8)).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return PdfInfo(
            isPdf = isPdf,
            version = version,
            pageCount = if (isPdf) PAGE.findAll(text).count() else 0,
            encrypted = isPdf && ENCRYPT.containsMatchIn(text),
            permissions = PERMISSIONS.find(text)?.groupValues?.get(1)?.toIntOrNull(),
            baseFonts = BASE_FONT.findAll(text)
                .map { it.groupValues[1] }
                .distinct()
                .toList(),
        )
    }

    fun inspect(file: File, maxBytes: Int = 64 * 1024 * 1024): PdfInfo {
        if (!file.isFile) return PdfInfo(false, null, 0, false, null, emptyList())
        val length = minOf(file.length(), maxBytes.toLong()).toInt()
        val bytes = ByteArray(length)
        file.inputStream().use { input ->
            var read = 0
            while (read < length) {
                val count = input.read(bytes, read, length - read)
                if (count <= 0) break
                read += count
            }
        }
        return inspect(bytes)
    }
}
