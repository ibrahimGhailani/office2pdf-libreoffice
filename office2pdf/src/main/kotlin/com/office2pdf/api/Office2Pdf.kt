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
import com.office2pdf.engine.AndroidEngineEnvironment
import com.office2pdf.engine.CancellationToken
import com.office2pdf.engine.ConversionEngine
import com.office2pdf.engine.SourceAccess
import com.office2pdf.probe.EncryptionProbe
import com.office2pdf.probe.EncryptionStatus
import com.office2pdf.probe.FormatDetector
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors

/**
 * Entry point of the library.
 *
 * Kotlin callers use [convert]; Java callers use [convertBlocking] or
 * [convertAsync]. All conversion work happens on a dedicated background thread —
 * never call [convertBlocking] from the main thread.
 */
object Office2Pdf {

    /** Fast format classification from the header only; never boots the engine. */
    @JvmStatic
    fun detect(source: OfficeSource): OfficeFormat = openReader(source).use {
        FormatDetector.detect(it.reader)
    }

    /** Convenience overload for in-memory bytes. */
    @JvmStatic
    fun detect(bytes: ByteArray): OfficeFormat =
        FormatDetector.detect(com.office2pdf.internal.ByteArrayByteReader(bytes))

    /** Fast encryption probe; never boots the engine. */
    @JvmStatic
    fun isEncrypted(source: OfficeSource): EncryptionStatus = openReader(source).use {
        EncryptionProbe.probe(it.reader)
    }

    /** Convenience overload for in-memory bytes. */
    @JvmStatic
    fun isEncrypted(bytes: ByteArray): EncryptionStatus =
        EncryptionProbe.probe(com.office2pdf.internal.ByteArrayByteReader(bytes))

    /**
     * Engine diagnostics. May initialise LibreOfficeKit when the payload is
     * already extracted, so prefer calling it from a background dispatcher.
     */
    @JvmStatic
    fun engineStatus(context: Context): EngineStatus =
        engine(context, ConversionOptions.defaults()).engineStatus()

    /** Engine diagnostics for a custom configuration (e.g. an external `runtimeDir`). */
    @JvmStatic
    fun engineStatus(context: Context, options: ConversionOptions): EngineStatus =
        engine(context, options).engineStatus()

    /** Extracts the payload (once) and initialises LibreOfficeKit. */
    suspend fun warmUp(context: Context): EngineStatus =
        engine(context, ConversionOptions.defaults()).warmUp()

    /** Extracts the payload (once) and initialises LibreOfficeKit. */
    suspend fun warmUp(context: Context, options: ConversionOptions): EngineStatus =
        engine(context, options).warmUp()

    /**
     * Converts a Word/Excel/PowerPoint document to PDF.
     *
     * Safe to call from any coroutine dispatcher; the blocking LibreOfficeKit
     * work happens on the library's own dedicated thread.
     */
    @JvmOverloads
    suspend fun convert(
        context: Context,
        source: OfficeSource,
        sink: OfficeSink,
        options: ConversionOptions = ConversionOptions.defaults(),
        progress: ProgressListener? = null,
    ): ConversionResult = convert(context, source, sink, options, progress, CancellationToken())

    /** Blocking variant for Java or non-coroutine callers. Never call on the main thread. */
    @JvmStatic
    @JvmOverloads
    fun convertBlocking(
        context: Context,
        source: OfficeSource,
        sink: OfficeSink,
        options: ConversionOptions = ConversionOptions.defaults(),
        progress: ProgressListener? = null,
    ): ConversionResult = runBlocking {
        convert(context, source, sink, options, progress, CancellationToken())
    }

    /**
     * Async variant returning a handle whose [Cancellable.cancel] aborts the job.
     *
     * In-process cancellation is cooperative (LibreOfficeKit cannot be
     * interrupted); use [ExecutionMode.ISOLATED] for hard cancellation.
     */
    @JvmStatic
    fun convertAsync(
        context: Context,
        source: OfficeSource,
        sink: OfficeSink,
        callback: ConversionCallback,
    ): Cancellable = convertAsync(context, source, sink, ConversionOptions.defaults(), null, callback)

    @JvmStatic
    fun convertAsync(
        context: Context,
        source: OfficeSource,
        sink: OfficeSink,
        options: ConversionOptions,
        callback: ConversionCallback,
    ): Cancellable = convertAsync(context, source, sink, options, null, callback)

    @JvmStatic
    fun convertAsync(
        context: Context,
        source: OfficeSource,
        sink: OfficeSink,
        options: ConversionOptions,
        progress: ProgressListener?,
        callback: ConversionCallback,
    ): Cancellable {
        val token = CancellationToken()
        val listener = ProgressListener { update ->
            progress?.onProgress(update)
            callback.onProgress(update)
        }
        ASYNC_EXECUTOR.execute {
            try {
                val result = runBlocking {
                    convert(context, source, sink, options, listener, token)
                }
                callback.onSuccess(result)
            } catch (error: Office2PdfException) {
                callback.onError(error)
            } catch (error: Throwable) {
                callback.onError(
                    ConversionException(
                        "Unexpected failure: ${error.message}",
                        cause = error,
                    ),
                )
            }
        }
        return Cancellable { token.cancel() }
    }

    /** Closes the cached engine. Mostly useful for tests and long-lived processes. */
    @JvmStatic
    fun shutdown() {
        com.office2pdf.engine.EngineRegistry.closeAll()
    }

    internal suspend fun convert(
        context: Context,
        source: OfficeSource,
        sink: OfficeSink,
        options: ConversionOptions,
        progress: ProgressListener?,
        token: CancellationToken,
    ): ConversionResult {
        val environment = AndroidEngineEnvironment(context)
        return ConversionEngine(environment, options).convert(source, sink, progress, token)
    }

    private fun engine(context: Context, options: ConversionOptions): ConversionEngine =
        ConversionEngine(AndroidEngineEnvironment(context), options)

    private fun openReader(source: OfficeSource): SourceAccess.ProbedReader {
        val tempDir = File(System.getProperty("java.io.tmpdir") ?: ".", "office2pdf-probe")
        return SourceAccess.openReader(
            source,
            tempDir = tempDir,
            maxBytes = ConversionOptions.DEFAULT_MAX_INPUT_BYTES,
        )
    }

    private val ASYNC_EXECUTOR = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "office2pdf-async").apply { isDaemon = true }
    }
}
