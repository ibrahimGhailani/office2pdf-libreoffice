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

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.office2pdf.sample.ui.Bench
import com.office2pdf.sample.ui.HomeScreen
import com.office2pdf.sample.ui.Office2PdfTheme
import com.office2pdf.sample.ui.PasswordDialog
import com.office2pdf.sample.ui.PdfPreviewScreen
import java.io.File

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Office2PdfTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Bench.graphite) {
                    Office2PdfApp()
                }
            }
        }
    }
}

private val DOCUMENT_TYPES = arrayOf(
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
)

@Composable
private fun Office2PdfApp(viewModel: ConvertViewModel = viewModel()) {
    val state by viewModel.state.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var previewFile by remember { mutableStateOf<File?>(null) }

    val pickDocument = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.onDocumentPicked(uri)
    }

    BackHandler(enabled = previewFile != null) { previewFile = null }

    val currentPreview = previewFile
    if (currentPreview != null) {
        PdfPreviewScreen(
            file = currentPreview,
            onBack = { previewFile = null },
            onShare = { ShareHelper.sharePdf(context, currentPreview) },
        )
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Bench.graphite)
                .verticalScroll(rememberScrollState())
                .padding(WindowInsets.safeDrawing.asPaddingValues())
                .padding(horizontal = 20.dp),
        ) {
            HomeScreen(
                state = state,
                onPickDocument = { pickDocument.launch(DOCUMENT_TYPES) },
                onPickSample = viewModel::useBundledSample,
                onConvert = viewModel::convert,
                onCancel = viewModel::cancel,
                onReset = viewModel::reset,
                onPreview = { state.outputFile?.let { previewFile = it } },
                onShare = { state.outputFile?.let { ShareHelper.sharePdf(context, it) } },
                onRetryEngine = viewModel::refreshEngine,
                onDismissError = viewModel::clearError,
            )
            DevFooter(
                onTogglePayload = viewModel::toggleDevelopmentPayload,
                hasRuntimeDir = state.runtimeDir != null,
                devPath = viewModel.developmentPayloadPath(),
            )
        }
    }

    state.passwordPrompt?.let { prompt ->
        PasswordDialog(prompt = prompt, onSubmit = viewModel::submitPassword)
    }
}

/**
 * Developer affordance: point the engine at a payload folder outside the APK
 * (`Android/data/<pkg>/files/payload`) so experimenting with a new payload does
 * not require rebuilding a 200 MB APK. Populate it with:
 *
 * ```
 * adb push native/build/payload/arm64-v8a \
 *   /sdcard/Android/data/com.office2pdf.sample/files/payload
 * ```
 */
@Composable
private fun DevFooter(
    onTogglePayload: () -> Unit,
    hasRuntimeDir: Boolean,
    devPath: File,
) {
    Column(modifier = Modifier.padding(top = 24.dp, bottom = 32.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TextButton(onClick = onTogglePayload) {
                Text(
                    if (hasRuntimeDir) "Use packaged payload" else "Use dev payload folder",
                    style = MaterialTheme.typography.labelSmall,
                    color = Bench.muted,
                )
            }
        }
        Text(
            devPath.absolutePath,
            style = MaterialTheme.typography.labelSmall,
            color = Bench.muted,
        )
    }
}
