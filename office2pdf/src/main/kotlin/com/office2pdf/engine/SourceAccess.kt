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

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.office2pdf.api.OfficeSource
import com.office2pdf.internal.ByteArrayByteReader
import com.office2pdf.internal.ByteReader
import com.office2pdf.internal.FileByteReader
import java.io.File
import java.io.InputStream

/** Turns any [OfficeSource] into either a random-access reader or a real file. */
internal object SourceAccess {

    /**
     * Opens a [ByteReader] for the format/encryption probe.
     *
     * Stream and URI sources are first copied to a temporary file (the probe
     * needs random access to the ZIP central directory / CFBF directory).
     * The caller owns the reader and any temporary file it creates.
     */
    fun openReader(source: OfficeSource, tempDir: File, maxBytes: Long): ProbedReader = when (source) {
        is OfficeSource.FileSource -> ProbedReader(FileByteReader(source.file), null, displayName(source))
        is OfficeSource.ByteArraySource -> {
            if (source.bytes.size > maxBytes) {
                throw com.office2pdf.api.ConversionException(
                    "Input is ${source.bytes.size} bytes, above the configured maxInputBytes=$maxBytes",
                )
            }
            ProbedReader(ByteArrayByteReader(source.bytes), null, "memory")
        }
        is OfficeSource.StreamSource -> {
            val file = materializeStream(source, tempDir, maxBytes)
            ProbedReader(FileByteReader(file), file, source.nameHint ?: file.name)
        }
        is OfficeSource.UriSource -> {
            val file = materializeUri(source, tempDir, maxBytes)
            ProbedReader(FileByteReader(file), file, source.nameHint ?: file.name)
        }
    }

    /**
     * Copies the source into [jobDir] as `input.<ext>` (or reuses the original
     * file when the source already is one).
     */
    fun materialize(source: OfficeSource, jobDir: File, maxBytes: Long, extension: String = "bin"): File {
        jobDir.mkdirs()
        return when (source) {
            is OfficeSource.FileSource -> {
                if (source.file.length() > maxBytes) throw sizeError(source.file.length(), maxBytes)
                source.file
            }
            is OfficeSource.ByteArraySource -> {
                if (source.bytes.size > maxBytes) throw sizeError(source.bytes.size.toLong(), maxBytes)
                File(jobDir, "input.$extension").apply { writeBytes(source.bytes) }
            }
            is OfficeSource.StreamSource -> {
                val destination = File(jobDir, "input.$extension")
                copyBounded(source.opener(), destination, maxBytes)
            }
            is OfficeSource.UriSource -> {
                val destination = File(jobDir, "input.$extension")
                val resolver = source.context.contentResolver
                copyBounded(resolver.openInputStream(source.uri) ?: error("Cannot open ${source.uri}"), destination, maxBytes)
            }
        }
    }

    fun displayName(source: OfficeSource): String = when (source) {
        is OfficeSource.FileSource -> source.file.name
        is OfficeSource.ByteArraySource -> "byte array"
        is OfficeSource.StreamSource -> source.nameHint ?: "stream"
        is OfficeSource.UriSource -> source.nameHint ?: source.uri.lastPathSegment ?: "uri"
    }

    fun sizeOf(source: OfficeSource, resolver: ContentResolver? = null): Long = when (source) {
        is OfficeSource.FileSource -> source.file.length()
        is OfficeSource.ByteArraySource -> source.bytes.size.toLong()
        is OfficeSource.StreamSource -> source.sizeHint
        is OfficeSource.UriSource -> querySize(source)
    }

    private fun querySize(source: OfficeSource.UriSource): Long {
        val resolver = source.context.contentResolver
        return try {
            resolver.query(source.uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun materializeStream(source: OfficeSource.StreamSource, tempDir: File, maxBytes: Long): File {
        tempDir.mkdirs()
        val destination = File.createTempFile("office2pdf-probe", ".tmp", tempDir)
        copyBounded(source.opener(), destination, maxBytes)
        destination.deleteOnExit()
        return destination
    }

    private fun materializeUri(source: OfficeSource.UriSource, tempDir: File, maxBytes: Long): File {
        tempDir.mkdirs()
        val destination = File.createTempFile("office2pdf-probe", ".tmp", tempDir)
        val input = source.context.contentResolver.openInputStream(source.uri)
            ?: throw IllegalArgumentException("Cannot open ${source.uri}")
        copyBounded(input, destination, maxBytes)
        destination.deleteOnExit()
        return destination
    }

    private fun copyBounded(input: InputStream, destination: File, maxBytes: Long): File {
        input.use { stream ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        destination.delete()
                        throw sizeError(total, maxBytes)
                    }
                    output.write(buffer, 0, read)
                }
            }
        }
        return destination
    }

    private fun sizeError(size: Long, maxBytes: Long) = com.office2pdf.api.ConversionException(
        "Input is $size bytes, above the configured maxInputBytes=$maxBytes",
    )

    class ProbedReader(
        val reader: ByteReader,
        val temporaryFile: File?,
        val displayName: String,
    ) : AutoCloseable {
        override fun close() {
            reader.close()
            temporaryFile?.delete()
        }
    }
}

/** Convenience for callers that only need a `Uri` name. */
internal fun Uri.displayName(resolver: ContentResolver): String? = try {
    resolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
} catch (_: Exception) {
    null
}
