/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.sample

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.office2pdf.api.Cancellable
import com.office2pdf.api.ConversionCallback
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.ConversionPhase
import com.office2pdf.api.ConversionResult
import com.office2pdf.api.EngineState
import com.office2pdf.api.EngineStatus
import com.office2pdf.api.Office2Pdf
import com.office2pdf.api.OfficeFormat
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.api.Office2PdfException
import com.office2pdf.api.PasswordProvider
import com.office2pdf.api.PdfExportOptions
import com.office2pdf.api.ProgressListener
import com.office2pdf.api.ProgressUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class SamplePhase { IDLE, PROBING, READY, CONVERTING, DONE, ERROR }

data class PickedDocument(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val format: OfficeFormat,
    val encrypted: Boolean,
)

data class PasswordPrompt(
    val attempt: Int,
    val wrongPassword: Boolean,
)

data class HomeState(
    val engine: EngineStatus? = null,
    val engineLoading: Boolean = true,
    val document: PickedDocument? = null,
    val phase: SamplePhase = SamplePhase.IDLE,
    val progress: Int = 0,
    val progressPhase: ConversionPhase? = null,
    val passwordPrompt: PasswordPrompt? = null,
    val result: ConversionResult? = null,
    val outputFile: File? = null,
    val errorTitle: String? = null,
    val errorDetail: String? = null,
    val runtimeDir: File? = null,
) {
    val canConvert: Boolean
        get() = document != null && phase != SamplePhase.CONVERTING &&
            engine?.state == EngineState.READY
}

class ConvertViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(HomeState())
    val state: StateFlow<HomeState> = _state.asStateFlow()

    private var cancellable: Cancellable? = null
    private var passwordSlot: CompletableDeferred<String?>? = null

    init {
        refreshEngine()
    }

    /**
     * Extracts the payload on first run and keeps the engine warm, which is what
     * a real app should do at startup. `warmUp` is idempotent and already
     * background-safe; the extra dispatcher hop keeps the very first call off the
     * main thread while the 187 MB library is mapped.
     */
    fun refreshEngine() {
        _state.update { it.copy(engineLoading = true) }
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) {
                runCatching { Office2Pdf.warmUp(getApplication()) }.getOrNull()
            }
            _state.update { it.copy(engine = status, engineLoading = false) }
        }
    }

    fun onDocumentPicked(uri: Uri) {
        val context = getApplication<Application>()
        _state.update {
            it.copy(
                phase = SamplePhase.PROBING,
                document = null,
                result = null,
                outputFile = null,
                errorTitle = null,
                errorDetail = null,
            )
        }
        viewModelScope.launch {
            val picked = withContext(Dispatchers.IO) { probe(context, uri) }
            _state.update {
                if (picked == null) {
                    it.copy(
                        phase = SamplePhase.ERROR,
                        errorTitle = "That file can't be read",
                        errorDetail = "The document picker returned a file this app cannot open.",
                    )
                } else {
                    it.copy(phase = SamplePhase.READY, document = picked)
                }
            }
        }
    }

    fun useBundledSample(assetName: String) {
        val context = getApplication<Application>()
        _state.update {
            it.copy(
                phase = SamplePhase.PROBING,
                document = null,
                result = null,
                outputFile = null,
                errorTitle = null,
                errorDetail = null,
            )
        }
        viewModelScope.launch {
            val picked = withContext(Dispatchers.IO) {
                val file = File(context.cacheDir, "samples/$assetName")
                file.parentFile?.mkdirs()
                context.assets.open("samples/$assetName").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                probe(context, Uri.fromFile(file), displayName = assetName)
            }
            _state.update {
                if (picked == null) {
                    it.copy(
                        phase = SamplePhase.ERROR,
                        errorTitle = "Sample unavailable",
                        errorDetail = "The bundled samples were not packaged in this build.",
                    )
                } else {
                    it.copy(phase = SamplePhase.READY, document = picked)
                }
            }
        }
    }

    fun convert() {
        val document = _state.value.document ?: return
        if (_state.value.phase == SamplePhase.CONVERTING) return

        val context = getApplication<Application>()
        val runtimeDir = _state.value.runtimeDir
        val outputFile = File(context.cacheDir, "office2pdf")
            .apply { mkdirs() }
            .resolve(safeBaseName(document.name) + ".pdf")

        val options = ConversionOptions.builder()
            .setPdfOptions(
                PdfExportOptions.builder()
                    .setTaggedPdf(true)
                    .setExportBookmarks(true)
                    .build(),
            )
            .setConversionTimeoutMs(120_000)
            .setPasswordProvider(passwordProvider())
            .apply { if (runtimeDir != null) setRuntimeDir(runtimeDir) }
            .build()

        _state.update {
            it.copy(
                phase = SamplePhase.CONVERTING,
                progress = 0,
                progressPhase = ConversionPhase.PREPARING,
                result = null,
                outputFile = null,
                errorTitle = null,
                errorDetail = null,
            )
        }

        val progress = ProgressListener { update -> applyProgress(update) }
        val callback = object : ConversionCallback {
            override fun onSuccess(result: ConversionResult) {
                _state.update {
                    it.copy(
                        phase = SamplePhase.DONE,
                        progress = 100,
                        result = result,
                        outputFile = outputFile,
                    )
                }
                cancellable = null
            }

            override fun onError(error: Office2PdfException) {
                _state.update {
                    it.copy(
                        phase = SamplePhase.ERROR,
                        errorTitle = errorTitleFor(error),
                        errorDetail = error.message,
                    )
                }
                cancellable = null
            }

            override fun onProgress(update: ProgressUpdate) = applyProgress(update)
        }

        cancellable = Office2Pdf.convertAsync(
            context,
            OfficeSource.UriSource(context, document.uri, document.name),
            OfficeSink.FileSink(outputFile),
            options,
            progress,
            callback,
        )
    }

    fun cancel() {
        cancellable?.cancel()
        cancellable = null
        passwordSlot?.complete(null)
        passwordSlot = null
        _state.update {
            it.copy(phase = SamplePhase.ERROR, errorTitle = "Conversion cancelled", errorDetail = null)
        }
    }

    fun submitPassword(password: String?) {
        _state.update { it.copy(passwordPrompt = null) }
        passwordSlot?.complete(password)
        passwordSlot = null
        if (password == null) {
            cancellable?.cancel()
        }
    }

    fun clearError() {
        _state.update {
            it.copy(
                phase = if (it.document != null) SamplePhase.READY else SamplePhase.IDLE,
                errorTitle = null,
                errorDetail = null,
            )
        }
    }

    fun reset() {
        cancellable?.cancel()
        cancellable = null
        _state.update {
            HomeState(
                engine = it.engine,
                engineLoading = false,
                runtimeDir = it.runtimeDir,
            )
        }
    }

    /** Directory the sample app looks for a manually pushed payload. */
    fun developmentPayloadPath(): File =
        File(getApplication<Application>().getExternalFilesDir(null) ?: getApplication<Application>().filesDir, "payload")

    fun toggleDevelopmentPayload() {
        val candidate = developmentPayloadPath()
        if (_state.value.runtimeDir != null) {
            _state.update { it.copy(runtimeDir = null) }
            refreshEngine()
            return
        }
        val looksLikePayload = File(candidate, "manifest.json").isFile &&
            File(candidate, "program/sofficerc").isFile
        if (!looksLikePayload) {
            _state.update {
                it.copy(
                    errorTitle = "No payload folder yet",
                    errorDetail = "Push the payload to ${candidate.absolutePath} with adb, " +
                        "then tap again.",
                )
            }
            return
        }
        _state.update { it.copy(runtimeDir = candidate) }
        refreshEngine()
    }

    /**
     * A document provider controls `DISPLAY_NAME`, so never feed it straight into
     * `File.resolve`: strip path separators, `..`, control characters and cap the
     * length so the PDF always lands directly inside `cacheDir/office2pdf`.
     */
    private fun safeBaseName(displayName: String): String {
        val base = displayName.substringAfterLast('/').substringAfterLast('\\')
        val stem = base.substringBeforeLast('.')
        val cleaned = stem
            .replace(Regex("[^A-Za-z0-9 ._-]"), "_")
            .trim()
            .trim('.')
        return cleaned.ifBlank { "document" }.take(80)
    }

    private fun applyProgress(update: ProgressUpdate) {
        _state.update {
            it.copy(
                phase = if (it.phase == SamplePhase.CONVERTING) SamplePhase.CONVERTING else it.phase,
                progress = update.percent,
                progressPhase = update.phase,
            )
        }
    }

    private fun passwordProvider(): PasswordProvider = PasswordProvider { attempt ->
        val slot = CompletableDeferred<String?>()
        passwordSlot = slot
        _state.update {
            it.copy(
                passwordPrompt = PasswordPrompt(attempt = attempt, wrongPassword = attempt > 1),
            )
        }
        slot.await()
    }

    private fun probe(
        context: Application,
        uri: Uri,
        displayName: String? = null,
    ): PickedDocument? = runCatching {
        val source = OfficeSource.UriSource(context, uri, displayName)
        val format = Office2Pdf.detect(source)
        if (format == OfficeFormat.UNKNOWN) return@runCatching null
        val encryption = Office2Pdf.isEncrypted(source)
        val (name, size) = describe(context, uri)
        PickedDocument(
            uri = uri,
            name = displayName ?: name,
            sizeBytes = size,
            format = format,
            encrypted = encryption.isEncrypted,
        )
    }.getOrNull()

    private fun describe(context: Application, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "document"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        if (size == 0L && uri.scheme == "file") {
            size = uri.path?.let { File(it).length() } ?: 0L
        }
        return name to size
    }

    private fun errorTitleFor(error: Office2PdfException): String = when (error) {
        is com.office2pdf.api.PasswordRequiredException -> "Password needed"
        is com.office2pdf.api.InvalidPasswordException -> "Password rejected"
        is com.office2pdf.api.EngineNotInstalledException -> "Engine not available"
        is com.office2pdf.api.UnsupportedFormatException -> "Unsupported document"
        is com.office2pdf.api.CorruptedDocumentException -> "Document is damaged"
        is com.office2pdf.api.ConversionTimeoutException -> "Conversion timed out"
        is com.office2pdf.api.ConversionCancelledException -> "Conversion cancelled"
        else -> "Couldn't convert"
    }
}
