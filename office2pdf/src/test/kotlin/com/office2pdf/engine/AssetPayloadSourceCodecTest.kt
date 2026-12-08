/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Verifies [openUnpackZipStream] auto-detects and decodes both plain ZIP
 * archives (`PK\x03\x04` / `PK\x05\x06`) and solid Brotli-11 compressed STORED
 * ZIP streams, and tears down the underlying stream cleanly on close or error.
 */
class AssetPayloadSourceCodecTest {

    private val expectedEntries: Map<String, ByteArray> = linkedMapOf(
        "etc/fonts/fonts.conf" to "<fontconfig><dir>user/fonts</dir></fontconfig>\n".toByteArray(Charsets.UTF_8),
        "licenses/NOTICE" to "office2pdf notice line\n".repeat(64).toByteArray(Charsets.UTF_8),
        "program/empty.dat" to ByteArray(0),
        "program/offapi.rdb" to ByteArray(256 * 4) { (it and 0xFF).toByte() },
    )

    private class CloseTrackingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    @Test
    fun `reads plain DEFLATED zip identically and closes underlying stream`() {
        val raw = CloseTrackingInputStream(ByteArrayInputStream(buildZip(expectedEntries, stored = false)))
        val actual = readAllEntries(openUnpackZipStream(raw))

        assertEntriesEqual(expectedEntries, actual)
        assertTrue("underlying stream must be closed", raw.closed)
    }

    @Test
    fun `reads plain STORED zip identically and closes underlying stream`() {
        val raw = CloseTrackingInputStream(ByteArrayInputStream(buildZip(expectedEntries, stored = true)))
        val actual = readAllEntries(openUnpackZipStream(raw))

        assertEntriesEqual(expectedEntries, actual)
        assertTrue("underlying stream must be closed", raw.closed)
    }

    @Test
    fun `reads empty zip cleanly without invoking brotli`() {
        val raw = CloseTrackingInputStream(ByteArrayInputStream(buildZip(emptyMap(), stored = false)))
        val actual = readAllEntries(openUnpackZipStream(raw))

        assertTrue(actual.isEmpty())
        assertTrue("underlying stream must be closed", raw.closed)
    }

    @Test
    fun `reads Brotli-11 compressed STORED zip identically and closes underlying stream`() {
        val brotliBytes = Base64.getDecoder().decode(BROTLI_STORED_ZIP_BASE64)
        // Sanity-check the fixture is genuinely Brotli, not a plain ZIP.
        assertTrue(
            "fixture must not start with ZIP magic",
            !(brotliBytes[0] == 0x50.toByte() && brotliBytes[1] == 0x4B.toByte()),
        )

        val raw = CloseTrackingInputStream(ByteArrayInputStream(brotliBytes))
        val actual = readAllEntries(openUnpackZipStream(raw))

        assertEntriesEqual(expectedEntries, actual)
        assertTrue("underlying stream must be closed", raw.closed)
    }

    @Test
    fun `corrupt non-zip stream fails with IOException and closes underlying stream`() {
        val corrupt = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xFD.toByte(), 0xFC.toByte(), 0x00)
        val raw = CloseTrackingInputStream(ByteArrayInputStream(corrupt))
        try {
            openUnpackZipStream(raw).use { zip ->
                while (zip.nextEntry != null) {
                    zip.readBytes()
                }
            }
            fail("expected IOException for corrupt Brotli stream")
        } catch (_: IOException) {
            // expected
        }
        assertTrue("underlying stream must be closed on error", raw.closed)
    }

    private fun readAllEntries(zip: ZipInputStream): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        zip.use { stream ->
            var entry = stream.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    result[entry.name] = stream.readBytes()
                }
                stream.closeEntry()
                entry = stream.nextEntry
            }
        }
        return result
    }

    private fun assertEntriesEqual(expected: Map<String, ByteArray>, actual: Map<String, ByteArray>) {
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (path, bytes) ->
            assertArrayEquals("content mismatch for $path", bytes, actual[path])
        }
    }

    private fun buildZip(entries: Map<String, ByteArray>, stored: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                val entry = ZipEntry(name).apply {
                    time = 0L
                    if (stored) {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    }
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    companion object {
        /**
         * Deterministic STORED zip of [expectedEntries] compressed with
         * `brotli -q 11` (3009 B -> 479 B), embedded so the test runs offline
         * without requiring a host `brotli` binary.
         */
        private const val BROTLI_STORED_ZIP_BASE64 =
            "H8ALICwKbGPSuPDFilL+lb3M0msZZ9oM2sXcnoNkEopKiBxdQxKthCJqQ2WoDHKB" +
                "gXmOKUAtLkXWtvVl+hB2YnBef8lEdgrzITw37KRGYOxcRRf16vsAU3j06W9ybcKy" +
                "HPcADjCcr2+NTV3GgWPElnUyh9lsPjOqtXm5rpBUMgJF2JAUHPiVBKICHRS76pSZ" +
                "5eq7ZY6iyYLsFDWdhV9mkE/BXMxdck+1artsAzCGBNOoyhfVG5EGltvUbP7oYNND" +
                "hcs7sgcf+uS/sbgtPXwPVWSAdc0KrFfr3iRk6SETakkaENRmC0y8uF0ZGUpzSqg8" +
                "tYWqLVntm9e/owvjErwglFiUajqZKlvUPLJ6zt331VEslTbW+RAh5VJbH3Ptc93P" +
                "+/3AhDCxsSTN8qKs6qbt+mGc5mXd9uO8bs/r+wPBUDgSjcUTyVQ6k83lC8VSuVKt" +
                "1RvNVhvpdHv9wXA0nkxn88VytUY3293+cDydL9fb/fF8vbHPVzdMy3Zczw/CKE7S" +
                "LC8q1Vq90Wy1O91efzAcjSfT2XyxXK03292+PBxP58v1dn88X+/P9/d3QcpBuMjG" +
                "K1a7PgngQL/aByFLUsSIVaDa/ckUhzjTC8KzjWwI3osEqBZ1CYAh1Sj+gRwlDg8="
    }
}
