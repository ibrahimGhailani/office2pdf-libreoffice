/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.api

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream

/**
 * Source document.
 *
 * Every flavor is materialised into a real file before LibreOfficeKit sees it,
 * because the engine only loads `file://` URLs. `ByteArray`/`InputStream`/`Uri`
 * sources are copied to `cacheDir/office2pdf/jobs/<id>/input.<ext>` and removed
 * after the conversion unless [ConversionOptions.keepTemporaryFiles] is set.
 */
sealed interface OfficeSource {
    /** A readable file on disk. */
    data class FileSource(val file: File) : OfficeSource

    /** In-memory document bytes. */
    class ByteArraySource(val bytes: ByteArray) : OfficeSource

    /**
     * A stream supplied by the caller. [sizeHint] is used for `maxInputBytes`
     * pre-checks and for progress estimates; pass `-1` when unknown.
     *
     * [opener] is invoked **once per operation**: `convert` reads the stream into
     * the job directory and converts that copy, so a one-shot stream is fine. If
     * you also call `detect`/`isEncrypted` on the same source, `opener` must
     * return a fresh stream for each call.
     */
    class StreamSource(
        val opener: () -> InputStream,
        val sizeHint: Long = -1L,
        val nameHint: String? = null,
    ) : OfficeSource

    /** A `content://` / `file://` URI resolved through the app's ContentResolver. */
    class UriSource(
        val context: Context,
        val uri: Uri,
        val nameHint: String? = null,
    ) : OfficeSource
}

/** Destination for the generated PDF. */
sealed interface OfficeSink {
    /** Writes the PDF to [file] (only after a successful conversion). */
    data class FileSink(val file: File) : OfficeSink

    /**
     * Opens the output stream lazily; it is invoked **only after** a successful
     * conversion so a failed or cancelled run never leaves a partial file.
     */
    class StreamSink(val opener: () -> java.io.OutputStream) : OfficeSink

    /** Collects the PDF in memory. */
    class ByteArraySink : OfficeSink {
        @Volatile
        private var payload: ByteArray? = null

        internal fun set(bytes: ByteArray) {
            payload = bytes
        }

        /** The generated PDF, or `null` if the conversion did not succeed. */
        fun bytes(): ByteArray? = payload

        fun requireBytes(): ByteArray =
            payload ?: throw IllegalStateException("The conversion produced no output")
    }
}
