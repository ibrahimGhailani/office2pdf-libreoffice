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

import android.content.Context
import android.os.ParcelFileDescriptor
import com.office2pdf.api.ConversionException
import com.office2pdf.internal.FileUrls
import com.office2pdf.isolated.ConversionRequest
import com.office2pdf.nativebridge.LokResult
import java.io.File
import java.util.UUID

/**
 * Isolated backend: the conversion runs in `:office2pdf_worker`, so a native
 * crash, OOM, hang or timeout kills only that process.
 */
internal class IsolatedEngine(
    private val context: Context,
    private val payloadDir: File,
    private val libraryName: String,
    private val extraFontDirs: List<File>,
) : ConversionBackend {

    private val client = AidlEngineClient(context)

    override val engineVersion: String = ""

    override fun convert(job: BackendJob): BackendOutcome {
        val inputFile = File(FileUrls.pathOf(job.inputUrl))
        val outputFile = File(FileUrls.pathOf(job.outputUrl))
        if (!inputFile.isFile) {
            throw ConversionException("Isolated conversion input is missing: ${inputFile.path}")
        }
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val inputPfd = ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val outputPfd = try {
            ParcelFileDescriptor.open(
                outputFile,
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )
        } catch (error: Throwable) {
            inputPfd.close()
            throw error
        }

        val request = ConversionRequest(
            jobId = job.jobId.ifBlank { UUID.randomUUID().toString() },
            input = inputPfd,
            output = outputPfd,
            installPath = payloadDir.absolutePath,
            libraryName = libraryName,
            extraFontDirs = extraFontDirs.map { it.absolutePath }.toTypedArray(),
            loadOptions = job.loadOptions,
            filterDataJson = job.filterDataJson,
            timeoutMs = job.timeoutMillis,
            passwordWaitMs = job.passwordWaitMs,
            maxPasswordAttempts = job.maxPasswordAttempts,
            maxInputBytes = inputFile.length().coerceAtLeast(1L),
        )

        return try {
            client.convert(
                request = request,
                passwordResolver = job.passwordResolver,
                timeoutMs = job.timeoutMillis,
                onNativeProgress = job.onNativeProgress,
            )
        } finally {
            runCatching { inputPfd.close() }
            runCatching { outputPfd.close() }
        }
    }

    fun cancel() = client.cancelCurrent()

    override fun close() = Unit

    companion object {
        /** The worker AIDL stub is only usable from an app process. */
        @JvmStatic
        fun isSupported(): Boolean = true

        internal fun lokResult(code: Int): LokResult = LokResult.fromCode(code)
    }
}
