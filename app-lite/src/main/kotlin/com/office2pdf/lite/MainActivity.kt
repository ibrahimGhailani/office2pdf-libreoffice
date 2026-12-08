/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.lite

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.office2pdf.api.ConversionCallback
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.ConversionResult
import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionException
import com.office2pdf.api.EngineState
import com.office2pdf.api.InvalidPasswordException
import com.office2pdf.api.Office2Pdf
import com.office2pdf.api.Office2PdfException
import com.office2pdf.api.OfficeFormat
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.api.PasswordRequiredException
import com.office2pdf.api.ProgressListener
import com.office2pdf.api.ProgressUpdate
import com.office2pdf.api.Cancellable
import com.office2pdf.probe.EncryptionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The lite app's home screen: engine status, SAF picker, password retry,
 * progress/cancel and the conversion summary. A successful conversion opens
 * [PdfViewerActivity] (all pages, zoom, share, open-with). No Compose, no
 * AppCompat/Material — the UI is platform-themed XML so the APK carries
 * ~0.2 MB of dex instead of ~1 MB.
 *
 * The conversion itself is entirely the library's job:
 * `Office2Pdf.convertAsync` runs on its own thread and reports progress; the
 * activity only maps state onto views.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var engineStatusView: TextView
    private lateinit var documentInfoView: TextView
    private lateinit var openButton: Button
    private lateinit var convertButton: Button
    private lateinit var phaseView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var cancelButton: Button
    private lateinit var resultView: TextView
    private lateinit var readButton: Button
    private lateinit var shareButton: Button

    private var selectedUri: Uri? = null
    private var selectedName: String? = null
    private var selectedEncrypted = false
    private var passwordAttempts = 0
    private var cancellable: Cancellable? = null
    private var pdfFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // targetSdk 35 draws edge-to-edge: keep the header below the status bar.
        applySystemBarInsets(findViewById(R.id.root))

        engineStatusView = findViewById(R.id.engine_status)
        documentInfoView = findViewById(R.id.document_info)
        openButton = findViewById(R.id.open_button)
        convertButton = findViewById(R.id.convert_button)
        phaseView = findViewById(R.id.phase_text)
        progressBar = findViewById(R.id.progress_bar)
        cancelButton = findViewById(R.id.cancel_button)
        resultView = findViewById(R.id.result_text)
        readButton = findViewById(R.id.read_button)
        shareButton = findViewById(R.id.share_button)

        openButton.setOnClickListener { pickDocument() }
        convertButton.setOnClickListener { selectedUri?.let { startConversion(it) } }
        cancelButton.setOnClickListener { cancelConversion() }
        readButton.setOnClickListener { openViewer() }
        shareButton.setOnClickListener { sharePdf() }

        refreshEngine()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun applySystemBarInsets(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    // ---------------------------------------------------------------- engine

    private fun refreshEngine() {
        engineStatusView.setText(R.string.engine_checking)
        openButton.isEnabled = false
        scope.launch {
            // warmUp() extracts the payload once and opens LibreOfficeKit; it
            // switches to Dispatchers.IO itself and never throws.
            val status = Office2Pdf.warmUp(this@MainActivity)
            val ready = status.state == EngineState.READY
            engineStatusView.text = if (ready) {
                getString(R.string.engine_ready, status.loVersion ?: "?")
            } else {
                getString(R.string.engine_not_ready, status.details.ifBlank { status.state.name })
            }
            openButton.isEnabled = ready
        }
    }

    // ---------------------------------------------------------------- picker

    private fun pickDocument() {
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, OFFICE_MIME_TYPES)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            REQUEST_OPEN_DOCUMENT,
        )
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_OPEN_DOCUMENT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        inspectDocument(uri)
    }

    private fun inspectDocument(uri: Uri) {
        scope.launch {
            setBusy(true)
            val name = queryDisplayName(uri)
            val probe = withContext(Dispatchers.IO) {
                // Both probes are header-only and never load the engine.
                runCatching {
                    val source = OfficeSource.UriSource(this@MainActivity, uri, name)
                    Office2Pdf.detect(source) to Office2Pdf.isEncrypted(source)
                }
            }
            setBusy(false)
            probe.onFailure {
                selectedUri = null
                convertButton.isEnabled = false
                documentInfoView.text = getString(R.string.failed, it.message ?: "unreadable document")
                return@launch
            }
            val (format, encryption) = probe.getOrThrow()

            selectedUri = uri
            selectedName = name
            selectedEncrypted = encryption.isEncrypted
            passwordAttempts = 0
            documentInfoView.text = buildString {
                append(name ?: getString(R.string.document_none))
                append(" · ")
                append(format.label())
                if (encryption is EncryptionStatus.Required) {
                    append(getString(R.string.encrypted_badge))
                }
            }
            convertButton.isEnabled = true
            resetResult()
        }
    }

    // ------------------------------------------------------------ conversion

    private fun startConversion(uri: Uri) {
        if (selectedEncrypted && passwordAttempts == 0) {
            promptPassword(attempt = 1) { startConversion(uri, it) }
            return
        }
        startConversion(uri, password = null)
    }

    private fun startConversion(uri: Uri, password: String?) {
        val outputDir = File(cacheDir, "office2pdf").apply { mkdirs() }
        val output = File(outputDir, safeBaseName(selectedName) + ".pdf")
        output.delete()
        pdfFile = null
        resetResult()

        val options = ConversionOptions.builder()
            .setInputPassword(password)
            // One LibreOfficeKit attempt per dialog submission: a wrong password
            // surfaces immediately as InvalidPasswordException so the dialog can
            // ask again (3 UI attempts total) instead of silently retrying three
            // times with the same value.
            .setMaxPasswordAttempts(1)
            .setConversionTimeoutMs(180_000)
            .build()
        val progress = ProgressListener { update -> runOnUiThread { renderProgress(update) } }

        setBusy(true)
        cancelButton.visibility = View.VISIBLE
        phaseView.visibility = View.VISIBLE
        progressBar.visibility = View.VISIBLE

        cancellable = Office2Pdf.convertAsync(
            this,
            OfficeSource.UriSource(this, uri, selectedName),
            OfficeSink.FileSink(output),
            options,
            progress,
            object : ConversionCallback {
                override fun onSuccess(result: ConversionResult) = runOnUiThread {
                    finishSuccess(result, output)
                }

                override fun onError(error: Office2PdfException) = runOnUiThread {
                    finishError(uri, error)
                }
            },
        )
    }

    private fun finishSuccess(result: ConversionResult, output: File) {
        cancellable = null
        pdfFile = output
        setBusy(false)
        cancelButton.visibility = View.GONE
        progressBar.visibility = View.GONE
        phaseView.visibility = View.GONE
        resultView.text = getString(
            R.string.result_summary,
            result.pageCount,
            formatBytes(result.bytesWritten),
            result.elapsedMillis,
        )
        resultView.visibility = View.VISIBLE
        readButton.visibility = View.VISIBLE
        shareButton.visibility = View.VISIBLE
        openViewer()
    }

    private fun finishError(uri: Uri, error: Office2PdfException) {
        cancellable = null
        setBusy(false)
        cancelButton.visibility = View.GONE
        progressBar.visibility = View.GONE

        if (error is InvalidPasswordException || error is PasswordRequiredException) {
            passwordAttempts++
            if (passwordAttempts < MAX_PASSWORD_ATTEMPTS) {
                phaseView.visibility = View.GONE
                promptPassword(passwordAttempts + 1) { startConversion(uri, it) }
                return
            }
        }
        if (error is ConversionCancelledException) {
            phaseView.setText(R.string.cancelled)
            return
        }
        phaseView.visibility = View.GONE
        resultView.text = getString(R.string.failed, error.message ?: error.javaClass.simpleName)
        resultView.visibility = View.VISIBLE
        if (error is ConversionException) Log.w(TAG, "conversion failed", error)
    }

    private fun cancelConversion() {
        cancellable?.cancel()
        cancellable = null
        phaseView.setText(R.string.cancelled)
        cancelButton.visibility = View.GONE
        progressBar.visibility = View.GONE
    }

    private fun renderProgress(update: ProgressUpdate) {
        phaseView.visibility = View.VISIBLE
        progressBar.visibility = View.VISIBLE
        phaseView.text = "${update.phase.label}… ${update.percent}%"
        progressBar.progress = update.percent
    }

    // -------------------------------------------------------------- password

    private fun promptPassword(attempt: Int, onSubmit: (String) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.password_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.password_title)
            .apply {
                if (attempt > 1) {
                    setMessage(getString(R.string.password_wrong, attempt, MAX_PASSWORD_ATTEMPTS))
                }
            }
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onSubmit(input.text?.toString().orEmpty())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- result

    /** Opens the in-app reader (all pages, zoom, share, open-with). */
    private fun openViewer() {
        val file = pdfFile?.takeIf { it.isFile } ?: return
        startActivity(PdfViewerActivity.intentFor(this, file))
    }

    private fun sharePdf() {
        val file = pdfFile?.takeIf { it.isFile } ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share_chooser)))
    }

    private fun resetResult() {
        resultView.visibility = View.GONE
        readButton.visibility = View.GONE
        shareButton.visibility = View.GONE
        phaseView.visibility = View.GONE
        progressBar.visibility = View.GONE
        cancelButton.visibility = View.GONE
    }

    private fun setBusy(busy: Boolean) {
        openButton.isEnabled = !busy
        convertButton.isEnabled = !busy && selectedUri != null
    }

    // --------------------------------------------------------------- helpers

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull() ?: uri.lastPathSegment

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    /** Basename only, restricted to a safe file-name alphabet. */
    private fun safeBaseName(name: String?): String {
        val base = (name ?: "document")
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val stem = base.substringBeforeLast('.', base)
        val cleaned = stem.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_', '-')
        return cleaned.ifEmpty { "document" }.take(64)
    }

    private fun OfficeFormat.label(): String = when (this) {
        OfficeFormat.ENCRYPTED_OOXML -> "encrypted OOXML"
        else -> name
    }

    private companion object {
        const val TAG = "office2pdf-lite"
        const val REQUEST_OPEN_DOCUMENT = 1001
        const val MAX_PASSWORD_ATTEMPTS = 3

        val OFFICE_MIME_TYPES = arrayOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/msword",
            "application/vnd.ms-excel",
            "application/vnd.ms-powerpoint",
            "application/vnd.oasis.opendocument.text",
            "application/vnd.oasis.opendocument.spreadsheet",
            "application/vnd.oasis.opendocument.presentation",
            "application/rtf",
            "text/rtf",
            "application/octet-stream",
            "*/*",
        )
    }
}
