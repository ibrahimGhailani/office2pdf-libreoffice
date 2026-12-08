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

import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionException
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.ConversionPhase
import com.office2pdf.api.ConversionResult
import com.office2pdf.api.CorruptedDocumentException
import com.office2pdf.api.EngineNotInstalledException
import com.office2pdf.api.EngineState
import com.office2pdf.api.EngineStatus
import com.office2pdf.api.InvalidPasswordException
import com.office2pdf.api.InvalidPdfExportOptionsException
import com.office2pdf.api.Office2PdfException
import com.office2pdf.api.OfficeFormat
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.api.PasswordRequiredException
import com.office2pdf.api.ProgressListener
import com.office2pdf.api.ProgressUpdate
import com.office2pdf.api.UnsupportedFormatException
import com.office2pdf.fonts.FontPack
import com.office2pdf.internal.ByteSize
import com.office2pdf.internal.FileByteReader
import com.office2pdf.internal.FileUrls
import com.office2pdf.internal.TempFiles
import com.office2pdf.nativebridge.DefaultPasswordResolver
import com.office2pdf.nativebridge.LokResult
import com.office2pdf.nativebridge.PasswordResolver
import com.office2pdf.pdf.PdfExportFilterData
import com.office2pdf.pdf.PdfProbe
import com.office2pdf.probe.EncryptionProbe
import com.office2pdf.probe.EncryptionStatus
import com.office2pdf.probe.FormatDetector
import com.office2pdf.runtime.PayloadManifest
import com.office2pdf.runtime.RuntimeAssetManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * End-to-end orchestration: probe -> materialise -> payload -> fonts.conf ->
 * execute (in-process or isolated) -> deliver -> clean up.
 */
internal class ConversionEngine(
    private val environment: EngineEnvironment,
    private val options: ConversionOptions,
) {
    private val loader = EngineLoader()

    private val passwordScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Engine health, without initialising anything unless the payload is extracted. */
    fun engineStatus(): EngineStatus {
        val abi = environment.deviceAbi
        val isolatedSupported = environment.isolatedSupported && environment.appContext != null
        val manifest = runCatching { environment.payloadSource().readManifest() }.getOrNull()

        if (manifest == null && options.runtimeDir == null) {
            return missingStatus(abi, isolatedSupported, "payload manifest is not packaged in the APK")
        }

        // Loading the library is the only reliable presence check: with
        // extractNativeLibs=false the .so files are memory-mapped from the APK
        // and do not exist as files in nativeLibraryDir.
        val loadFailure = runCatching { loader.ensureLoaded(environment) }.exceptionOrNull()
        if (loadFailure != null) {
            val abiMismatch = manifest != null && manifest.abi.isNotEmpty() &&
                environment.supportedAbis.none { it == manifest.abi }
            return missingStatus(
                abi = abi,
                isolatedSupported = isolatedSupported,
                details = if (abiMismatch) {
                    "The APK ships a ${manifest!!.abi} payload but this device is $abi."
                } else {
                    "LibreOfficeKit could not be loaded: ${loadFailure.message}"
                },
            ).copy(state = if (abiMismatch) EngineState.ABI_UNSUPPORTED else EngineState.PAYLOAD_MISSING)
        }

        val runtimeDir = options.runtimeDir
        val manager = manifest?.let { managerFor(it) }
        val target = runtimeDir ?: manager?.targetDir
        if (target == null) {
            return missingStatus(abi, isolatedSupported, "payload manifest is unreadable")
        }
        if (runtimeDir != null && manager != null && !manager.isValidRuntimeDir(runtimeDir, manifest!!)) {
            // The sample's dev payload-folder toggle relies on this: report the
            // broken directory instead of claiming READY and failing every convert.
            return EngineStatus(
                state = EngineState.PAYLOAD_MISSING,
                abi = abi,
                payloadDir = runtimeDir,
                isolatedSupported = isolatedSupported,
                missing = manager.verifyProblems(runtimeDir, manifest, requireReadyMarker = false)
                    .take(5),
                details = "The runtimeDir at ${runtimeDir.absolutePath} does not match the " +
                    "packaged payload manifest. Re-push the extracted payload directory.",
            )
        }
        if (runtimeDir == null && manifest != null && !manager!!.isReady(target)) {
            return EngineStatus(
                state = EngineState.NEEDS_EXTRACTION,
                abi = abi,
                payloadDir = target,
                isolatedSupported = isolatedSupported,
                details = "The LibreOfficeKit payload will be extracted on first use " +
                    "(${ByteSize.format(manifest.totalBytes)}).",
            )
        }

        return try {
            val engine = EngineRegistry.obtain(environment, target, LibreOfficeLibrary.payload())
            engine.open(options.extraFontDirs)
            EngineStatus(
                state = EngineState.READY,
                abi = abi,
                loVersion = productVersion(engine.engineVersion),
                payloadDir = target,
                isolatedSupported = isolatedSupported,
                details = "LibreOfficeKit is ready (${engine.engineVersion}).",
            )
        } catch (error: Throwable) {
            EngineStatus(
                state = EngineState.ENGINE_ERROR,
                abi = abi,
                payloadDir = target,
                isolatedSupported = isolatedSupported,
                details = error.message ?: error.javaClass.simpleName,
            )
        }
    }

    suspend fun warmUp(): EngineStatus = withContext(Dispatchers.IO) {
        val status = engineStatus()
        if (status.state == EngineState.NEEDS_EXTRACTION) {
            try {
                val manifest = requireManifest()
                managerFor(manifest).prepare(environment.payloadSource(), manifest)
                engineStatus()
            } catch (error: Throwable) {
                status.copy(
                    state = EngineState.ENGINE_ERROR,
                    details = "Payload extraction failed: ${error.message}",
                )
            }
        } else {
            status
        }
    }

    suspend fun convert(
        source: OfficeSource,
        sink: OfficeSink,
        progress: ProgressListener? = null,
        token: CancellationToken = CancellationToken(),
    ): ConversionResult = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        val tracker = ProgressTracker(progress)
        var jobDir: File? = null
        try {
            PdfExportFilterData.validate(options.pdf)
            tracker.emit(ConversionPhase.PREPARING, 0)
            token.throwIfCancelled()

            // Materialise exactly once: stream and URI sources are single-use in
            // practice (a one-shot InputStream cannot be re-opened), so probing
            // and converting must share one file. FileSource keeps the caller's
            // file; everything else is copied into the job dir, which also makes
            // cleanup unconditional.
            jobDir = TempFiles.createJobDir(environment.cacheDir)
            val materialized = SourceAccess.materialize(
                source = source,
                jobDir = jobDir,
                maxBytes = options.maxInputBytes,
            )
            token.throwIfCancelled()

            val format: OfficeFormat
            val encryption: EncryptionStatus
            FileByteReader(materialized).use { reader ->
                format = FormatDetector.detect(reader)
                encryption = EncryptionProbe.probe(reader)
            }

            if (format == OfficeFormat.UNKNOWN) {
                throw UnsupportedFormatException(
                    "The bytes are not a supported Office document (Word, Excel, PowerPoint, " +
                        "OpenDocument or RTF).",
                )
            }

            val passwordConfigured = !options.inputPassword.isNullOrEmpty() ||
                options.passwordProvider != null
            if (encryption.isEncrypted && !passwordConfigured) {
                throw PasswordRequiredException(
                    "The document is protected with ${(encryption as EncryptionStatus.Required).scheme} " +
                        "encryption. Set ConversionOptions.inputPassword or passwordProvider.",
                )
            }

            tracker.emit(ConversionPhase.PREPARING, 20)
            token.throwIfCancelled()

            val payloadDir = resolvePayload(tracker)
            val metricFontsDir = File(payloadDir, "user/fonts")
            if (!FontPack.isComplete(metricFontsDir)) {
                throw EngineNotInstalledException(
                    "The Office-metric fonts are missing from $metricFontsDir. " +
                        "The upstream payload ships them; re-run " +
                        "native/scripts/install-payload.sh.",
                    FontPack.missingFiles(metricFontsDir),
                )
            }

            // LibreOffice's filter detection is extension-based, so give the
            // materialised copy the detected extension (never rename a
            // caller-owned file).
            val inputFile = if (materialized.parentFile == jobDir) {
                val renamed = File(jobDir, "input.${format.name.lowercase()}")
                if (materialized != renamed) {
                    if (!materialized.renameTo(renamed)) {
                        materialized.copyTo(renamed, overwrite = true)
                        materialized.delete()
                    }
                }
                renamed
            } else {
                materialized
            }
            token.throwIfCancelled()
            tracker.emit(ConversionPhase.PREPARING, 100)

            val outputFile = File(jobDir, "output.pdf")
            val loadOptions = buildLoadOptions()
            val filterData = PdfExportFilterData.build(options.pdf)
            val jobId = jobDir.name

            val passwordResolver = DefaultPasswordResolver(
                inputPassword = options.inputPassword,
                provider = options.passwordProvider?.let { provider -> { attempt -> provider.provide(attempt) } },
                waitMillis = options.passwordWaitMs,
                launch = { block -> passwordScope.launch { block() } },
            )

            val backendJob = BackendJob(
                jobId = jobId,
                inputUrl = FileUrls.fileUrl(inputFile),
                outputUrl = FileUrls.fileUrl(outputFile),
                loadOptions = loadOptions,
                filterDataJson = filterData,
                passwordResolver = passwordResolver,
                onNativeProgress = { text, percent -> tracker.emitNative(text, percent) },
                passwordWaitMs = options.passwordWaitMs,
                maxPasswordAttempts = options.maxPasswordAttempts,
                timeoutMillis = options.conversionTimeoutMs,
            )

            val outcome = execute(backendJob, payloadDir, token, tracker)
            token.throwIfCancelled()
            if (outcome.code != LokResult.OK) {
                throw mapFailure(outcome)
            }

            if (!outputFile.isFile || outputFile.length() == 0L) {
                throw ConversionException(
                    "LibreOfficeKit reported success but produced no PDF at ${outputFile.name}",
                )
            }
            val header = ByteArray(5).also { buffer ->
                outputFile.inputStream().use { it.read(buffer) }
            }
            if (String(header, Charsets.US_ASCII) != "%PDF-") {
                throw CorruptedDocumentException(
                    "The exported file is not a PDF (unexpected header).",
                )
            }

            tracker.emit(ConversionPhase.FINISHING, 30)
            deliver(outputFile, sink)
            tracker.emit(ConversionPhase.FINISHING, 100)

            val info = PdfProbe.inspect(outputFile)
            val engineVersion = EngineRegistry.peek(environment, payloadDir)?.engineVersion.orEmpty()
            ConversionResult(
                pageCount = info.pageCount,
                bytesWritten = outputFile.length(),
                format = format,
                elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L,
                wasEncrypted = encryption.isEncrypted,
                engineVersion = engineVersion,
            )
        } finally {
            if (!options.keepTemporaryFiles) {
                jobDir?.let { TempFiles.deleteRecursively(it) }
            }
        }
    }

    private fun execute(
        job: BackendJob,
        payloadDir: File,
        token: CancellationToken,
        tracker: ProgressTracker,
    ): BackendOutcome {
        val appContext = environment.appContext
        val isolated = when (options.executionMode) {
            com.office2pdf.api.ExecutionMode.IN_PROCESS -> false
            com.office2pdf.api.ExecutionMode.ISOLATED -> true
            com.office2pdf.api.ExecutionMode.AUTO -> options.preferIsolation &&
                environment.isolatedSupported && appContext != null
        }

        if (isolated && appContext != null) {
            val engine = IsolatedEngine(
                context = appContext,
                payloadDir = payloadDir,
                libraryName = LibreOfficeLibrary.PAYLOAD_SONAME,
                extraFontDirs = options.extraFontDirs,
            )
            token.onCancel = { engine.cancel() }
            return try {
                engine.convert(job)
            } finally {
                token.onCancel = null
                engine.close()
            }
        }

        val engine = EngineRegistry.obtain(environment, payloadDir, LibreOfficeLibrary.payload())
        engine.open(options.extraFontDirs)
        token.onCancel = { engine.cancel() }
        return try {
            engine.convert(job)
        } finally {
            token.onCancel = null
        }
    }

    private fun resolvePayload(tracker: ProgressTracker? = null): File {
        val manifest = requireManifest()
        val manager = managerFor(manifest)
        options.runtimeDir?.let { runtimeDir ->
            return try {
                manager.adopt(runtimeDir, manifest)
            } catch (error: Throwable) {
                throw EngineNotInstalledException(
                    "The runtimeDir at ${runtimeDir.absolutePath} is not a valid payload: " +
                        "${error.message}",
                    cause = error,
                )
            }
        }
        return manager.prepare(environment.payloadSource(), manifest) { percent ->
            tracker?.emit(ConversionPhase.PREPARING, 20 + (percent * 30 / 100))
        }
    }

    private fun requireManifest(): PayloadManifest =
        environment.payloadSource().readManifest()
            ?: throw EngineNotInstalledException(
                "The LibreOfficeKit payload is not packaged in this APK. Run " +
                    "`native/scripts/fetch-payload.sh && native/scripts/install-payload.sh " +
                    "--abi ${environment.deviceAbi}` and rebuild.",
                listOf("assets/unpack.pak"),
            )

    private fun managerFor(manifest: PayloadManifest): RuntimeAssetManager =
        RuntimeAssetManager(
            baseDir = File(environment.noBackupFilesDir, "office2pdf"),
            libraryVersion = environment.libraryVersion,
            payloadHash = fingerprint(manifest),
        )

    private fun buildLoadOptions(): String {
        val parts = ArrayList<String>(2)
        options.locale?.let { parts += "Language=$it" }
        return parts.joinToString(",")
    }

    private fun deliver(output: File, sink: OfficeSink) {
        when (sink) {
            is OfficeSink.FileSink -> {
                sink.file.parentFile?.mkdirs()
                val temp = File(sink.file.parentFile, sink.file.name + ".part")
                output.copyTo(temp, overwrite = true)
                if (!temp.renameTo(sink.file)) {
                    temp.copyTo(sink.file, overwrite = true)
                    temp.delete()
                }
            }
            is OfficeSink.StreamSink -> {
                output.inputStream().use { input ->
                    sink.opener().use { out -> input.copyTo(out) }
                }
            }
            is OfficeSink.ByteArraySink -> sink.set(output.readBytes())
        }
    }

    private fun mapFailure(outcome: BackendOutcome): Office2PdfException {
        val message = outcome.nativeError.ifBlank { "LibreOfficeKit failed with code ${outcome.code.code}" }
        return when (outcome.code) {
            LokResult.PASSWORD_REQUIRED -> PasswordRequiredException(message)
            LokResult.INVALID_PASSWORD -> InvalidPasswordException(
                message,
                options.maxPasswordAttempts,
            )
            LokResult.UNSUPPORTED_FORMAT -> UnsupportedFormatException(message)
            LokResult.CORRUPTED_DOCUMENT -> CorruptedDocumentException(message)
            LokResult.CANCELLED -> ConversionCancelledException(message)
            LokResult.ENGINE_NOT_LOADED -> EngineNotInstalledException(message)
            LokResult.TIMEOUT -> com.office2pdf.api.ConversionTimeoutException(
                message,
                options.conversionTimeoutMs,
            )
            LokResult.OUT_OF_MEMORY -> ConversionException(
                "$message Hint: memory pressure; retry with ExecutionMode.ISOLATED.",
                outcome.code.code,
            )
            LokResult.OTHER, LokResult.OK -> ConversionException(message, outcome.code.code)
        }
    }

    private fun missingStatus(
        abi: String,
        isolatedSupported: Boolean,
        details: String,
    ): EngineStatus = EngineStatus(
        state = EngineState.PAYLOAD_MISSING,
        abi = abi,
        isolatedSupported = isolatedSupported,
        missing = listOf("lib${LibreOfficeLibrary.PAYLOAD_SONAME}.so", "assets/unpack.pak"),
        details = "$details Provision it with `native/scripts/fetch-payload.sh && " +
            "native/scripts/install-payload.sh --abi $abi`, then rebuild the app.",
    )

    private fun productVersion(versionJson: String): String? {
        if (versionJson.isBlank()) return null
        return Regex("\"ProductVersion\"\\s*:\\s*\"([^\"]+)\"").find(versionJson)?.groupValues?.get(1)
    }

    private fun fingerprint(manifest: PayloadManifest): String {
        val digest = MessageDigest.getInstance("SHA-256")
        manifest.files.sortedBy { it.path }.forEach { entry ->
            digest.update(entry.path.toByteArray())
            digest.update(entry.size.toString().toByteArray())
            digest.update(entry.sha256.toByteArray())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Monotonic progress across weighted conversion phases. */
internal class ProgressTracker(private val listener: ProgressListener?) {
    private val lock = Any()
    private var last = -1

    fun emit(phase: ConversionPhase, percentInPhase: Int) {
        val (start, end) = when (phase) {
            ConversionPhase.PREPARING -> 0 to 10
            ConversionPhase.LOADING -> 10 to 60
            ConversionPhase.EXPORTING -> 60 to 95
            ConversionPhase.FINISHING -> 95 to 100
        }
        val clamped = percentInPhase.coerceIn(0, 100)
        val absolute = start + ((end - start) * clamped) / 100
        synchronized(lock) {
            if (absolute <= last) return
            last = absolute
            listener?.onProgress(ProgressUpdate(phase, absolute, phase.label))
        }
    }

    fun emitNative(text: String, percent: Int) {
        val phase = if (text.contains("export", ignoreCase = true)) {
            ConversionPhase.EXPORTING
        } else {
            ConversionPhase.LOADING
        }
        emit(phase, percent)
    }
}
