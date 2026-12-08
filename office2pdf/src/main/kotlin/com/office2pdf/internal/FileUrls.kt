/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.internal

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Converts filesystem paths to the `file://` URLs LibreOfficeKit expects.
 *
 * Percent-encoding matters: a document at `/data/…/My Report – Q3.docx` must
 * round-trip through LOK's URL parser, and a broken URL surfaces as a generic
 * "document could not be loaded" error.
 */
object FileUrls {
    private const val UNRESERVED = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~"

    fun fileUrl(file: File): String = "file://" + encodePath(file.absolutePath)

    /** Directory URL with the trailing slash LibreOffice's profile handling expects. */
    fun fileDirUrl(directory: File): String {
        val encoded = encodePath(directory.absolutePath)
        return "file://" + if (encoded.endsWith("/")) encoded else "$encoded/"
    }

    fun encodePath(path: String): String {
        val builder = StringBuilder(path.length + 16)
        for (byte in path.toByteArray(StandardCharsets.UTF_8)) {
            val char = (byte.toInt() and 0xFF).toChar()
            if (char == '/' || UNRESERVED.indexOf(char) >= 0) {
                builder.append(char)
            } else {
                builder.append('%')
                    .append(HEX[(byte.toInt() shr 4) and 0x0F])
                    .append(HEX[byte.toInt() and 0x0F])
            }
        }
        return builder.toString()
    }

    fun decodePath(encoded: String): String {
        // Accumulate raw bytes and decode once: `%XX` sequences are UTF-8 bytes,
        // so appending them as Chars would corrupt any non-ASCII path.
        val bytes = java.io.ByteArrayOutputStream(encoded.length)
        var index = 0
        while (index < encoded.length) {
            val ch = encoded[index]
            if (ch == '%' && index + 2 < encoded.length) {
                val value = encoded.substring(index + 1, index + 3).toIntOrNull(16)
                if (value != null) {
                    bytes.write(value)
                    index += 3
                    continue
                }
            }
            bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
            index++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** Strips `file://` and decodes percent escapes. */
    fun pathOf(url: String): String =
        decodePath(url.removePrefix("file://"))

    private val HEX = "0123456789ABCDEF".toCharArray()
}
