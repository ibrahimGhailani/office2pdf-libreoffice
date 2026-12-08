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

/** Everything that controls a single conversion. Immutable; build with [ConversionOptions.Builder]. */
class ConversionOptions private constructor(
    /** Password supplied up front (headless use). Used for the first attempt. */
    val inputPassword: String?,
    /** Interactive password source; consulted after [inputPassword] fails. */
    val passwordProvider: PasswordProvider?,
    val executionMode: ExecutionMode,
    /** Wall-clock budget for the whole conversion. */
    val conversionTimeoutMs: Long,
    /** Budget for one password prompt answered by [passwordProvider]. */
    val passwordWaitMs: Int,
    /** How many passwords LibreOfficeKit may try before the load is aborted. */
    val maxPasswordAttempts: Int,
    val pdf: PdfExportOptions,
    /** Extra directories scanned for fonts (corporate/proprietary fonts). */
    val extraFontDirs: List<File>,
    /** Pre-extracted payload directory (Play Feature Delivery, app-managed assets). */
    val runtimeDir: File?,
    /** BCP-47 locale passed to LibreOfficeKit as a load option. */
    val locale: String?,
    /** Reject inputs larger than this before any native work. */
    val maxInputBytes: Long,
    /** Keep the job directory after the conversion (debugging). */
    val keepTemporaryFiles: Boolean,
    /** Prefer the isolated worker even when [executionMode] is [ExecutionMode.AUTO]. */
    val preferIsolation: Boolean,
) {
    class Builder {
        private var inputPassword: String? = null
        private var passwordProvider: PasswordProvider? = null
        private var executionMode: ExecutionMode = ExecutionMode.IN_PROCESS
        private var conversionTimeoutMs: Long = DEFAULT_TIMEOUT_MS
        private var passwordWaitMs: Int = 30_000
        private var maxPasswordAttempts: Int = 3
        private var pdf: PdfExportOptions = PdfExportOptions.defaults()
        private var extraFontDirs: MutableList<File> = mutableListOf()
        private var runtimeDir: File? = null
        private var locale: String? = null
        private var maxInputBytes: Long = DEFAULT_MAX_INPUT_BYTES
        private var keepTemporaryFiles = false
        private var preferIsolation = false

        fun setInputPassword(password: String?): Builder = apply { inputPassword = password }

        fun setPasswordProvider(provider: PasswordProvider?): Builder = apply { passwordProvider = provider }

        fun setExecutionMode(mode: ExecutionMode): Builder = apply { executionMode = mode }

        fun setConversionTimeoutMs(timeoutMs: Long): Builder = apply {
            require(timeoutMs > 0) { "conversionTimeoutMs must be > 0" }
            conversionTimeoutMs = timeoutMs
        }

        fun setPasswordWaitMs(waitMs: Int): Builder = apply {
            require(waitMs > 0) { "passwordWaitMs must be > 0" }
            passwordWaitMs = waitMs
        }

        fun setMaxPasswordAttempts(attempts: Int): Builder = apply {
            require(attempts > 0) { "maxPasswordAttempts must be > 0" }
            maxPasswordAttempts = attempts
        }

        fun setPdfOptions(options: PdfExportOptions): Builder = apply { pdf = options }

        fun setExtraFontDirs(dirs: List<File>): Builder = apply { extraFontDirs = dirs.toMutableList() }

        fun addExtraFontDir(dir: File): Builder = apply { extraFontDirs.add(dir) }

        fun setRuntimeDir(dir: File?): Builder = apply { runtimeDir = dir }

        fun setLocale(locale: String?): Builder = apply { this.locale = locale }

        fun setMaxInputBytes(maxBytes: Long): Builder = apply { maxInputBytes = maxBytes }

        fun setKeepTemporaryFiles(keep: Boolean): Builder = apply { keepTemporaryFiles = keep }

        fun setPreferIsolation(prefer: Boolean): Builder = apply { preferIsolation = prefer }

        fun build(): ConversionOptions = ConversionOptions(
            inputPassword = inputPassword?.takeIf { it.isNotEmpty() },
            passwordProvider = passwordProvider,
            executionMode = executionMode,
            conversionTimeoutMs = conversionTimeoutMs,
            passwordWaitMs = passwordWaitMs,
            maxPasswordAttempts = maxPasswordAttempts,
            pdf = pdf,
            extraFontDirs = extraFontDirs.toList(),
            runtimeDir = runtimeDir,
            locale = locale,
            maxInputBytes = maxInputBytes,
            keepTemporaryFiles = keepTemporaryFiles,
            preferIsolation = preferIsolation,
        )
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 120_000L
        const val DEFAULT_MAX_INPUT_BYTES: Long = 128L * 1024L * 1024L

        @JvmStatic
        fun builder(): Builder = Builder()

        @JvmStatic
        fun defaults(): ConversionOptions = Builder().build()
    }
}
