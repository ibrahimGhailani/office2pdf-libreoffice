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

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Random-access byte source used by the header probes.
 *
 * Deliberately tiny and Android-free so the whole probe pipeline runs in plain
 * JVM unit tests and never allocates more than the requested window.
 */
interface ByteReader : Closeable {
    val size: Long

    /** Reads up to [count] bytes at [offset]; fewer bytes are returned near EOF. */
    fun readAt(offset: Long, count: Int): ByteArray
}

class ByteArrayByteReader(private val bytes: ByteArray) : ByteReader {
    override val size: Long get() = bytes.size.toLong()

    override fun readAt(offset: Long, count: Int): ByteArray {
        if (offset < 0 || count <= 0 || offset >= bytes.size) return ByteArray(0)
        val start = offset.toInt()
        val end = minOf(bytes.size, start + count)
        return bytes.copyOfRange(start, end)
    }

    override fun close() = Unit
}

class FileByteReader(private val file: File) : ByteReader {
    private val raf = RandomAccessFile(file, "r")

    override val size: Long get() = raf.length()

    override fun readAt(offset: Long, count: Int): ByteArray {
        if (offset < 0 || count <= 0) return ByteArray(0)
        val length = raf.length()
        if (offset >= length) return ByteArray(0)
        val wanted = minOf(count.toLong(), length - offset).toInt()
        if (wanted <= 0) return ByteArray(0)
        val buffer = ByteArray(wanted)
        raf.seek(offset)
        raf.readFully(buffer)
        return buffer
    }

    override fun close() {
        runCatching { raf.close() }
    }
}

/** Little-endian helpers shared by the ZIP and CFBF readers. */
internal object LittleEndian {
    fun u16(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return -1
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    fun u32(bytes: ByteArray, offset: Int): Long {
        if (offset + 4 > bytes.size) return -1L
        return ((bytes[offset].toLong() and 0xFF)) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    fun i32(bytes: ByteArray, offset: Int): Int = u32(bytes, offset).toInt()

    fun u64(bytes: ByteArray, offset: Int): Long {
        if (offset + 8 > bytes.size) return -1L
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
