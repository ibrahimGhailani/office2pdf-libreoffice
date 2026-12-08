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

/**
 * Read-only view of a Compound File Binary Format (OLE2) container.
 *
 * Implements just enough of MS-CFB to list the directory and read the first few
 * kilobytes of a stream: header validation, DIFAT/FAT walk, directory chain,
 * mini-FAT for streams below the 4096-byte cutoff, and cycle detection with
 * hard caps so a hostile file cannot make the probe spin or allocate.
 *
 * Used for `.doc`/`.xls`/`.ppt` detection and for the encryption signals
 * (`EncryptionInfo`, `EncryptedPackage`, Word FIB flags, BIFF FILEPASS,
 * PowerPoint `CryptSession10Container`).
 */
class CfbView private constructor(
    private val reader: ByteReader,
    private val sectorSize: Int,
    private val miniSectorSize: Int,
    private val miniStreamCutoff: Int,
    private val fat: IntArray,
    private val miniFat: IntArray,
    private val miniStream: ByteArray?,
    val entries: List<DirEntry>,
) {
    data class DirEntry(
        val name: String,
        val type: Int,
        val startSector: Int,
        val size: Long,
    ) {
        val isStream: Boolean get() = type == TYPE_STREAM
        val isStorage: Boolean get() = type == TYPE_STORAGE
        val isRoot: Boolean get() = type == TYPE_ROOT
    }

    fun hasStream(name: String): Boolean = entries.any { it.isStream && it.name == name }

    fun entry(name: String): DirEntry? = entries.firstOrNull { it.name == name }

    fun streamSize(name: String): Long = entry(name)?.takeIf { it.isStream }?.size ?: -1L

    /** Reads at most [maxBytes] from the start of a stream. */
    fun readStream(name: String, maxBytes: Int): ByteArray? {
        val entry = entry(name)?.takeIf { it.isStream } ?: return null
        val available = minOf(entry.size, maxBytes.toLong()).toInt()
        if (available <= 0) return ByteArray(0)
        return if (entry.size < miniStreamCutoff) {
            readMiniStream(entry.startSector, available)
        } else {
            readFatChain(entry.startSector, available)
        }
    }

    private fun readFatChain(startSector: Int, count: Int): ByteArray? {
        val output = ByteArray(count)
        var written = 0
        var sector = startSector
        var hops = 0
        while (written < count && sector >= 0) {
            if (hops++ > MAX_CHAIN) return null
            if (sector >= fat.size) return null
            val offset = sectorOffset(sector)
            val chunk = reader.readAt(offset, minOf(sectorSize, count - written))
            if (chunk.isEmpty()) return null
            System.arraycopy(chunk, 0, output, written, chunk.size)
            written += chunk.size
            val next = fat[sector]
            sector = if (next == FREE_SECTOR || next == END_OF_CHAIN) -1 else next
            if (next == FREE_SECTOR) return null
        }
        return if (written == count) output else output.copyOf(written)
    }

    private fun readMiniStream(startMiniSector: Int, count: Int): ByteArray? {
        val stream = miniStream ?: return null
        val output = ByteArray(count)
        var written = 0
        var sector = startMiniSector
        var hops = 0
        while (written < count && sector >= 0) {
            if (hops++ > MAX_CHAIN) return null
            if (sector >= miniFat.size) return null
            val offset = sector * miniSectorSize
            if (offset + miniSectorSize > stream.size) return null
            val chunkSize = minOf(miniSectorSize, count - written)
            System.arraycopy(stream, offset, output, written, chunkSize)
            written += chunkSize
            val next = miniFat[sector]
            sector = if (next == FREE_SECTOR || next == END_OF_CHAIN) -1 else next
        }
        return if (written == count) output else output.copyOf(written)
    }

    private fun sectorOffset(sector: Int): Long = (sector.toLong() + 1L) * sectorSize

    companion object {
        private const val TYPE_STORAGE = 1
        private const val TYPE_STREAM = 2
        private const val TYPE_ROOT = 5
        private const val FREE_SECTOR = -1
        private const val END_OF_CHAIN = -2
        private const val FAT_SECTOR = -3
        private const val MAX_CHAIN = 1 shl 16
        private const val MAX_DIR_ENTRIES = 10_000
        private const val MAX_FAT_SECTORS = 8_192
        private const val MAX_MINI_STREAM_BYTES = 8 * 1024 * 1024

        private val MAGIC = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
        )

        /** Returns `null` when the bytes are not a well-formed OLE2/CFBF container. */
        fun open(reader: ByteReader): CfbView? {
            if (reader.size < 512) return null
            val header = reader.readAt(0, 512)
            if (header.size < 512) return null
            for (i in MAGIC.indices) {
                if (header[i] != MAGIC[i]) return null
            }

            val sectorShift = LittleEndian.u16(header, 30)
            val miniSectorShift = LittleEndian.u16(header, 32)
            if (sectorShift != 9 && sectorShift != 12) return null
            if (miniSectorShift < 4 || miniSectorShift > 12) return null
            val sectorSize = 1 shl sectorShift
            val miniSectorSize = 1 shl miniSectorShift
            if (reader.size < sectorSize) return null

            val numberOfFatSectors = LittleEndian.u32(header, 44).toInt()
            val firstDirectorySector = LittleEndian.i32(header, 48)
            val miniStreamCutoff = LittleEndian.u32(header, 56).toInt()
            val firstMiniFatSector = LittleEndian.i32(header, 60)
            val numberOfMiniFatSectors = LittleEndian.u32(header, 64).toInt()
            val firstDifatSector = LittleEndian.i32(header, 68)
            val numberOfDifatSectors = LittleEndian.u32(header, 72).toInt()

            if (numberOfFatSectors < 0 || numberOfFatSectors > MAX_FAT_SECTORS) return null

            val fatSectorIds = ArrayList<Int>()
            for (i in 0 until 109) {
                val id = LittleEndian.i32(header, 76 + i * 4)
                if (id >= 0) fatSectorIds += id
            }

            var difatSector = firstDifatSector
            var difatHops = 0
            val entriesPerDifatSector = sectorSize / 4 - 1
            while (difatSector >= 0 && difatHops <= MAX_FAT_SECTORS) {
                difatHops++
                val offset = (difatSector.toLong() + 1L) * sectorSize
                val bytes = reader.readAt(offset, sectorSize)
                if (bytes.size < sectorSize) return null
                for (i in 0 until entriesPerDifatSector) {
                    val id = LittleEndian.i32(bytes, i * 4)
                    if (id >= 0) fatSectorIds += id
                }
                difatSector = LittleEndian.i32(bytes, entriesPerDifatSector * 4)
            }
            if (fatSectorIds.isEmpty()) return null
            if (numberOfDifatSectors > MAX_FAT_SECTORS) return null

            val fatEntries = ArrayList<Int>()
            for (sectorId in fatSectorIds) {
                if (fatEntries.size > MAX_FAT_SECTORS * (sectorSize / 4)) return null
                val bytes = reader.readAt((sectorId.toLong() + 1L) * sectorSize, sectorSize)
                if (bytes.size < sectorSize) return null
                for (i in 0 until sectorSize / 4) {
                    fatEntries += LittleEndian.i32(bytes, i * 4)
                }
            }
            val fat = fatEntries.toIntArray()

            // Directory chain.
            val directoryBytes = readChain(reader, fat, firstDirectorySector, sectorSize, MAX_DIR_ENTRIES * 128)
                ?: return null
            val entries = parseDirectory(directoryBytes)
            if (entries.isEmpty()) return null

            val miniFat = if (firstMiniFatSector >= 0 && numberOfMiniFatSectors > 0) {
                val bytes = readChain(
                    reader,
                    fat,
                    firstMiniFatSector,
                    sectorSize,
                    numberOfMiniFatSectors * sectorSize,
                ) ?: ByteArray(0)
                IntArray(bytes.size / 4) { LittleEndian.i32(bytes, it * 4) }
            } else {
                IntArray(0)
            }

            val root = entries.firstOrNull { it.isRoot }
            val miniStream = if (root != null && root.startSector >= 0 && root.size > 0) {
                readChain(reader, fat, root.startSector, sectorSize, minOf(root.size, MAX_MINI_STREAM_BYTES.toLong()).toInt())
            } else {
                null
            }

            return CfbView(
                reader = reader,
                sectorSize = sectorSize,
                miniSectorSize = miniSectorSize,
                miniStreamCutoff = if (miniStreamCutoff in 1..(1 shl 20)) miniStreamCutoff else 4096,
                fat = fat,
                miniFat = miniFat,
                miniStream = miniStream,
                entries = entries,
            )
        }

        private fun readChain(
            reader: ByteReader,
            fat: IntArray,
            startSector: Int,
            sectorSize: Int,
            maxBytes: Int,
        ): ByteArray? {
            if (startSector < 0 || maxBytes <= 0) return null
            val output = ByteArray(maxBytes)
            var written = 0
            var sector = startSector
            var hops = 0
            while (written < maxBytes && sector >= 0) {
                if (hops++ > MAX_CHAIN) return null
                if (sector >= fat.size) return null
                val bytes = reader.readAt((sector.toLong() + 1L) * sectorSize, sectorSize)
                if (bytes.isEmpty()) return null
                val chunk = minOf(bytes.size, maxBytes - written)
                System.arraycopy(bytes, 0, output, written, chunk)
                written += chunk
                val next = fat[sector]
                sector = if (next == FREE_SECTOR || next == END_OF_CHAIN) -1 else next
            }
            return if (written == 0) null else if (written == maxBytes) output else output.copyOf(written)
        }

        private fun parseDirectory(bytes: ByteArray): List<DirEntry> {
            val entries = ArrayList<DirEntry>()
            val count = bytes.size / 128
            for (i in 0 until count) {
                val base = i * 128
                val type = bytes[base + 66].toInt() and 0xFF
                if (type != TYPE_STORAGE && type != TYPE_STREAM && type != TYPE_ROOT) continue
                if (entries.size >= MAX_DIR_ENTRIES) break
                val nameLength = LittleEndian.u16(bytes, base + 64)
                if (nameLength < 2 || nameLength > 64) continue
                val name = decodeUtf16(bytes, base, nameLength - 2)
                val startSector = LittleEndian.i32(bytes, base + 116)
                val sizeLow = LittleEndian.u32(bytes, base + 120)
                val sizeHigh = LittleEndian.u32(bytes, base + 124)
                val size = if (sizeHigh > 0) (sizeHigh shl 32) or sizeLow else sizeLow
                entries += DirEntry(name, type, startSector, size)
            }
            return entries
        }

        private fun decodeUtf16(bytes: ByteArray, offset: Int, byteLength: Int): String {
            val builder = StringBuilder(byteLength / 2)
            var i = 0
            while (i + 1 < byteLength && i + 1 < 64) {
                val low = bytes[offset + i].toInt() and 0xFF
                val high = bytes[offset + i + 1].toInt() and 0xFF
                if (low == 0 && high == 0) break
                builder.append(((high shl 8) or low).toChar())
                i += 2
            }
            return builder.toString()
        }
    }
}
