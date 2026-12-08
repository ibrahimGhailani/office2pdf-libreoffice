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

import java.io.File

/** A PDF the library produced. */
data class ConversionResult(
    /** Number of pages in the generated PDF (0 when the page tree could not be inspected). */
    val pageCount: Int,
    /** Size of the generated PDF in bytes. */
    val bytesWritten: Long,
    /** Format detected from the document bytes. */
    val format: OfficeFormat,
    /** Wall-clock duration of the conversion. */
    val elapsedMillis: Long,
    /** True when the input document was password protected. */
    val wasEncrypted: Boolean,
    /** Raw LibreOfficeKit version JSON (`{"ProductName":…,"ProductVersion":…}`), if available. */
    val engineVersion: String = "",
)

/** Result of [Office2Pdf.engineStatus]. */
data class EngineStatus(
    val state: EngineState,
    /** Primary ABI of the device (`Build.SUPPORTED_ABIS[0]`). */
    val abi: String,
    /** LibreOffice `ProductVersion`, when the engine is loaded. */
    val loVersion: String? = null,
    /** Directory the payload is (or will be) extracted to. */
    val payloadDir: File? = null,
    /** Files or directories that are missing, when [state] is not `READY`. */
    val missing: List<String> = emptyList(),
    /** True when the isolated `:office2pdf_worker` process can be used. */
    val isolatedSupported: Boolean = false,
    /** Human-readable explanation, including the fix command when the payload is absent. */
    val details: String = "",
)

/** Progress callback invoked from a background thread. */
fun interface ProgressListener {
    fun onProgress(update: ProgressUpdate)
}

/** One progress sample; [percent] is monotonic within a conversion and reaches 100. */
data class ProgressUpdate(
    val phase: ConversionPhase,
    /** 0..100 across the whole conversion. */
    val percent: Int,
    val message: String? = null,
)

/** Handle returned by [Office2Pdf.convertAsync]. */
fun interface Cancellable {
    fun cancel()
}

/** Async result callback used by [Office2Pdf.convertAsync]. */
interface ConversionCallback {
    fun onSuccess(result: ConversionResult)

    fun onError(error: Office2PdfException)

    /** Optional: invoked with progress updates. */
    fun onProgress(update: ProgressUpdate) = Unit
}

/** Supplies a password interactively (e.g. from a dialog) during a conversion. */
fun interface PasswordProvider {
    /**
     * Called on a background dispatcher with a 1-based [attempt] counter.
     * Return `null` to abort the conversion (surfaced as `PasswordRequiredException`).
     */
    suspend fun provide(attempt: Int): String?
}
