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
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Minimal read-only view of a ZIP central directory.
 *
 * Only what the format probe needs: entry names, sizes and the ability to read
 * one small entry (`[Content_Types].xml`, ODF `mimetype`). No document payload
 * is ever inflated.
 */
class ZipView private constructor(
    private val reader: ByteReader,
    val entries: List<Entry>,
) {
    data class Entry(
        val name: String,
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val flags: Int,
    )

    fun hasEntry(name: String): Boolean = entries.any { it.name == name }

    fun entry(name: String): Entry? = entries.firstOrNull { it.name == name }

    /** Reads at most [maxBytes] of a STORED or DEFLATED entry. */
    fun readEntry(name: String, maxBytes: Int): ByteArray? {
        val entry = entry(name) ?: return null
        if (entry.uncompressedSize > maxBytes) return null
        val local = reader.readAt(entry.localHeaderOffset, 30)
        if (local.size < 30 || LittleEndian.u32(local, 0) != EOCD_LOCAL_MAGIC) return null
        val nameLength = LittleEndian.u16(local, 26)
        val extraLength = LittleEndian.u16(local, 28)
        if (nameLength < 0 || extraLength < 0) return null
        val dataOffset = entry.localHeaderOffset + 30 + nameLength + extraLength
        val raw = reader.readAt(dataOffset, maxBytes.coerceAtLeast(1))
        return when (entry.method) {
            METHOD_STORED -> raw
            METHOD_DEFLATED -> inflate(raw, maxBytes)
            else -> null
        }
    }

    private fun inflate(raw: ByteArray, maxBytes: Int): ByteArray? {
        if (raw.isEmpty()) return null
        val inflater = Inflater(true)
        return try {
            inflater.setInput(raw)
            val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
            val buffer = ByteArray(8 * 1024)
            while (!inflater.finished()) {
                val produced = inflater.inflate(buffer)
                if (produced == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                output.write(buffer, 0, produced)
                if (output.size() > maxBytes) return null
            }
            output.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val EOCD_MAGIC = 0x06054b50L
        private const val EOCD_LOCAL_MAGIC = 0x04034b50L
        private const val CENTRAL_MAGIC = 0x02014b50L
        private const val METHOD_STORED = 0
        private const val METHOD_DEFLATED = 8
        private const val MAX_ENTRIES = 10_000
        private const val MAX_CENTRAL_DIRECTORY_BYTES = 8 * 1024 * 1024

        /** Returns `null` when the bytes are not a well-formed ZIP archive. */
        fun open(reader: ByteReader): ZipView? {
            if (reader.size < 22) return null
            val tailLength = minOf(reader.size, 65_557L).toInt()
            val tail = reader.readAt(reader.size - tailLength, tailLength)
            if (tail.isEmpty()) return null

            var eocdOffset = -1
            for (i in tail.size - 22 downTo 0) {
                if (LittleEndian.u32(tail, i) != EOCD_MAGIC) continue
                val commentLength = LittleEndian.u16(tail, i + 20)
                if (i + 22 + commentLength == tail.size) {
                    eocdOffset = i
                    break
                }
            }
            if (eocdOffset < 0) return null

            val totalEntries = LittleEndian.u16(tail, eocdOffset + 10)
            val directorySize = LittleEndian.u32(tail, eocdOffset + 12)
            val directoryOffset = LittleEndian.u32(tail, eocdOffset + 16)
            if (totalEntries <= 0 || totalEntries > MAX_ENTRIES) return null
            if (directorySize <= 0 || directorySize > MAX_CENTRAL_DIRECTORY_BYTES) return null
            if (directoryOffset < 0 || directoryOffset + directorySize > reader.size) return null

            val directory = reader.readAt(directoryOffset, directorySize.toInt())
            if (directory.size < directorySize) return null

            val entries = ArrayList<Entry>(totalEntries)
            var cursor = 0
            repeat(totalEntries) {
                if (cursor + 46 > directory.size) return@repeat
                if (LittleEndian.u32(directory, cursor) != CENTRAL_MAGIC) return@repeat
                val flags = LittleEndian.u16(directory, cursor + 8)
                val method = LittleEndian.u16(directory, cursor + 10)
                val compressedSize = LittleEndian.u32(directory, cursor + 20)
                val uncompressedSize = LittleEndian.u32(directory, cursor + 24)
                val nameLength = LittleEndian.u16(directory, cursor + 28)
                val extraLength = LittleEndian.u16(directory, cursor + 30)
                val commentLength = LittleEndian.u16(directory, cursor + 32)
                val localOffset = LittleEndian.u32(directory, cursor + 42)
                if (nameLength < 0 || extraLength < 0 || commentLength < 0) return@repeat

                val nameStart = cursor + 46
                val nameEnd = nameStart + nameLength
                if (nameEnd > directory.size) return@repeat
                val charset = if (flags and 0x0800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
                val name = String(directory, nameStart, nameLength, charset)

                entries += Entry(
                    name = name,
                    method = method,
                    compressedSize = compressedSize,
                    uncompressedSize = uncompressedSize,
                    localHeaderOffset = localOffset,
                    flags = flags,
                )
                cursor = nameEnd + extraLength + commentLength
            }
            if (entries.isEmpty()) return null
            return ZipView(reader, entries)
        }
    }
}
