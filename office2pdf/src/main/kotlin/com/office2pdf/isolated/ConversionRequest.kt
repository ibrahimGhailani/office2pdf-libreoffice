/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.isolated

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * Everything the `:office2pdf_worker` process needs to run one conversion.
 *
 * Input/output cross the process boundary as [ParcelFileDescriptor]s so the
 * worker reads from and writes into its own scratch space instead of assuming
 * a shared filesystem path.
 */
@Parcelize
data class ConversionRequest(
    val jobId: String,
    val input: ParcelFileDescriptor,
    val output: ParcelFileDescriptor,
    /** Payload directory, already extracted and verified by the host process. */
    val installPath: String,
    /** LibreOfficeKit soname (normally `lo-native-code`; `mock_lok` in tests). */
    val libraryName: String,
    val extraFontDirs: Array<String>,
    val loadOptions: String,
    val filterDataJson: String,
    val timeoutMs: Long,
    val passwordWaitMs: Int,
    val maxPasswordAttempts: Int,
    val maxInputBytes: Long,
) : Parcelable
