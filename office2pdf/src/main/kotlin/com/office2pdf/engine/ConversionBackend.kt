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

import com.office2pdf.nativebridge.LokResult
import com.office2pdf.nativebridge.PasswordResolver

/** One conversion handed to a backend. */
internal data class BackendJob(
    val jobId: String,
    val inputUrl: String,
    val outputUrl: String,
    val loadOptions: String,
    val filterDataJson: String,
    val passwordResolver: PasswordResolver,
    val onNativeProgress: (text: String, percent: Int) -> Unit,
    val passwordWaitMs: Int,
    val maxPasswordAttempts: Int,
    val timeoutMillis: Long,
)

/** Outcome of a backend conversion; the Kotlin layer maps [code] to exceptions. */
internal data class BackendOutcome(
    val code: LokResult,
    val nativeError: String = "",
)

/** A place a conversion can run: the host process or `:office2pdf_worker`. */
internal interface ConversionBackend : AutoCloseable {
    /** Raw LibreOfficeKit version JSON, or empty when unknown. */
    val engineVersion: String

    fun convert(job: BackendJob): BackendOutcome
}
