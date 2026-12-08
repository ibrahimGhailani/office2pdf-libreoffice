/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.sample.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.office2pdf.api.ConversionResult
import com.office2pdf.api.EngineState
import com.office2pdf.api.EngineStatus
import com.office2pdf.api.OfficeFormat
import com.office2pdf.sample.HomeState
import com.office2pdf.sample.PickedDocument
import com.office2pdf.sample.SamplePhase

/**
 * One workbench screen: engine plate at the top, the document well in the
 * middle, and the action/progress block underneath. Sections are separated by
 * hairlines rather than boxed into identical cards.
 */
@Composable
fun HomeScreen(
    state: HomeState,
    onPickDocument: () -> Unit,
    onPickSample: (String) -> Unit,
    onConvert: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
    onPreview: () -> Unit,
    onShare: () -> Unit,
    onRetryEngine: () -> Unit,
    onDismissError: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Header()

        HorizontalDivider(color = Bench.hairline)

        EnginePlate(
            status = state.engine,
            loading = state.engineLoading,
            onRetry = onRetryEngine,
        )

        HorizontalDivider(color = Bench.hairline)

        SectionLabel("document")
        Spacer(Modifier.height(12.dp))
        DocumentWell(
            document = state.document,
            busy = state.phase == SamplePhase.PROBING || state.phase == SamplePhase.CONVERTING,
            onPick = onPickDocument,
        )

        if (state.document == null && state.phase != SamplePhase.CONVERTING) {
            Spacer(Modifier.height(14.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "or open a sample",
                    style = MaterialTheme.typography.labelSmall,
                    color = Bench.muted,
                )
                listOf("plain.docx", "plain.xlsx", "plain.pptx").forEach { sample ->
                    TextButton(onClick = { onPickSample(sample) }) {
                        Text(
                            sample.substringAfter('.'),
                            style = MaterialTheme.typography.labelMedium,
                            color = Bench.hotInkSoft,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        when (state.phase) {
            SamplePhase.CONVERTING -> ProgressPanel(
                percent = state.progress,
                phaseLabel = state.progressPhase?.label ?: "Working",
                onCancel = onCancel,
            )

            SamplePhase.DONE -> ResultPanel(
                result = state.result,
                onPreview = onPreview,
                onShare = onShare,
                onConvertAnother = onReset,
            )

            SamplePhase.ERROR -> ErrorPanel(
                title = state.errorTitle ?: "Couldn't convert",
                detail = state.errorDetail,
                onDismiss = onDismissError,
            )

            else -> ConvertAction(
                enabled = state.canConvert,
                hint = hintFor(state),
                onConvert = onConvert,
            )
        }

        if (state.runtimeDir != null) {
            Spacer(Modifier.height(20.dp))
            Text(
                "payload folder: ${state.runtimeDir.absolutePath}",
                style = MaterialTheme.typography.labelSmall,
                color = Bench.muted,
            )
        }
    }
}

@Composable
private fun Header() {
    Column(modifier = Modifier.padding(top = 12.dp, bottom = 20.dp)) {
        Text(
            "office2pdf",
            style = MaterialTheme.typography.displaySmall,
            color = Bench.bone,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Word, Excel and PowerPoint to PDF. On this device, no upload.",
            style = MaterialTheme.typography.bodyMedium,
            color = Bench.muted,
        )
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Bench.muted,
    )
}

@Composable
private fun EnginePlate(
    status: EngineStatus?,
    loading: Boolean,
    onRetry: () -> Unit,
) {
    Column(modifier = Modifier.padding(vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusLamp(ready = status?.state == EngineState.READY)
            Spacer(Modifier.width(10.dp))
            Text(
                engineWord(status, loading),
                style = MaterialTheme.typography.titleMedium,
                color = Bench.bone,
            )
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    status?.abi ?: "—",
                    style = MaterialTheme.typography.labelMedium,
                    color = Bench.bone,
                )
                Text(
                    status?.loVersion?.let { "LibreOffice $it" } ?: "LibreOffice —",
                    style = MaterialTheme.typography.labelSmall,
                    color = Bench.muted,
                )
            }
        }

        if (status != null && status.state != EngineState.READY) {
            Spacer(Modifier.height(10.dp))
            Text(
                status.details,
                style = MaterialTheme.typography.bodyMedium,
                color = Bench.hotInkSoft,
            )
            TextButton(onClick = onRetry, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                Text("Check again", style = MaterialTheme.typography.labelLarge, color = Bench.hotInk)
            }
        }
    }
}

@Composable
private fun StatusLamp(ready: Boolean) {
    if (ready) {
        Box(
            Modifier
                .size(9.dp)
                .background(Bench.hotInk, CircleShape),
        )
    } else {
        Box(
            Modifier
                .size(9.dp)
                .drawBehind {
                    drawCircle(
                        color = Bench.hotInk,
                        radius = size.minDimension / 2f - 1.dp.toPx(),
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                },
        )
    }
}

private fun engineWord(status: EngineStatus?, loading: Boolean): String = when {
    status == null -> if (loading) "checking engine" else "engine unknown"
    status.state == EngineState.READY -> "engine ready"
    status.state == EngineState.NEEDS_EXTRACTION -> "payload not unpacked"
    status.state == EngineState.PAYLOAD_MISSING -> "payload missing"
    status.state == EngineState.ABI_UNSUPPORTED -> "abi not packaged"
    else -> "engine error"
}

@Composable
private fun DocumentWell(
    document: PickedDocument?,
    busy: Boolean,
    onPick: () -> Unit,
) {
    if (document == null) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
                .drawBehind {
                    drawRect(
                        color = Bench.hairline,
                        style = Stroke(
                            width = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 7f)),
                        ),
                    )
                }
                .clickable(enabled = !busy, onClick = onPick),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (busy) "Reading document…" else "Choose a document",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Bench.bone,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "docx, xlsx, pptx, doc, xls, ppt, odt, rtf",
                    style = MaterialTheme.typography.labelSmall,
                    color = Bench.muted,
                    textAlign = TextAlign.Center,
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Bench.panel, RoundedCornerShape(3.dp))
            .clickable(enabled = !busy, onClick = onPick)
            .padding(16.dp),
    ) {
        Text(
            document.name,
            style = MaterialTheme.typography.headlineSmall,
            color = Bench.bone,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Reading("format", formatLabel(document.format))
            Reading("size", formatBytes(document.sizeBytes))
            Reading("password", if (document.encrypted) "required" else "none")
        }
        if (!busy) {
            Spacer(Modifier.height(10.dp))
            Text(
                "Tap to choose a different file",
                style = MaterialTheme.typography.labelSmall,
                color = Bench.muted,
            )
        }
    }
}

@Composable
private fun Reading(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Bench.muted)
        Text(value, style = MaterialTheme.typography.labelMedium, color = Bench.bone)
    }
}

@Composable
private fun ConvertAction(enabled: Boolean, hint: String?, onConvert: () -> Unit) {
    Column {
        Button(
            onClick = onConvert,
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(3.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Bench.hotInk,
                contentColor = Bench.graphite,
                disabledContainerColor = Bench.hairline,
                disabledContentColor = Bench.muted,
            ),
        ) {
            Text("Convert to PDF", style = MaterialTheme.typography.labelLarge)
        }
        if (hint != null) {
            Spacer(Modifier.height(10.dp))
            Text(hint, style = MaterialTheme.typography.bodyMedium, color = Bench.muted)
        }
    }
}

private fun hintFor(state: HomeState): String? = when {
    state.engine?.state != EngineState.READY ->
        "The LibreOfficeKit payload has to be in the APK before anything can convert."
    state.document == null -> null
    else -> null
}

@Composable
private fun ProgressPanel(percent: Int, phaseLabel: String, onCancel: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                phaseLabel.lowercase(),
                style = MaterialTheme.typography.labelMedium,
                color = Bench.bone,
            )
            Spacer(Modifier.weight(1f))
            Text(
                "$percent%",
                style = MaterialTheme.typography.labelMedium,
                color = Bench.hotInk,
            )
        }
        Spacer(Modifier.height(10.dp))
        LinearProgressIndicator(
            progress = { percent / 100f },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp),
            color = Bench.hotInk,
            trackColor = Bench.hairline,
            drawStopIndicator = {},
            gapSize = 0.dp,
        )
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onCancel, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
            Text("Cancel", style = MaterialTheme.typography.labelLarge, color = Bench.muted)
        }
    }
}

@Composable
private fun ResultPanel(
    result: ConversionResult?,
    onPreview: () -> Unit,
    onShare: () -> Unit,
    onConvertAnother: () -> Unit,
) {
    Column {
        Text("pdf ready", style = MaterialTheme.typography.labelSmall, color = Bench.muted)
        Spacer(Modifier.height(10.dp))
        if (result != null) {
            Reading("pages", result.pageCount.toString())
            Spacer(Modifier.height(8.dp))
            Reading("size", formatBytes(result.bytesWritten))
            Spacer(Modifier.height(8.dp))
            Reading("took", formatDuration(result.elapsedMillis))
            Spacer(Modifier.height(16.dp))
        }
        Button(
            onClick = onPreview,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(3.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Bench.hotInk,
                contentColor = Bench.graphite,
            ),
        ) {
            Text("Preview pages", style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onShare,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(3.dp),
            border = BorderStroke(1.dp, Bench.hairline),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Bench.bone),
        ) {
            Text("Share PDF", style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(6.dp))
        TextButton(onClick = onConvertAnother) {
            Text("Convert another", style = MaterialTheme.typography.labelLarge, color = Bench.muted)
        }
    }
}

@Composable
private fun ErrorPanel(title: String, detail: String?, onDismiss: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(9.dp)
                    .background(Bench.hotInk, CircleShape),
            )
            Spacer(Modifier.width(10.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, color = Bench.bone)
        }
        if (!detail.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = Bench.muted)
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onDismiss, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
            Text("Start over", style = MaterialTheme.typography.labelLarge, color = Bench.hotInk)
        }
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "unknown"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

internal fun formatDuration(millis: Long): String =
    if (millis < 1000) "$millis ms" else "%.1f s".format(millis / 1000.0)

internal fun formatLabel(format: OfficeFormat): String = when (format) {
    OfficeFormat.DOCX -> "docx"
    OfficeFormat.DOC -> "doc"
    OfficeFormat.XLSX -> "xlsx"
    OfficeFormat.XLS -> "xls"
    OfficeFormat.PPTX -> "pptx"
    OfficeFormat.PPT -> "ppt"
    OfficeFormat.ODT -> "odt"
    OfficeFormat.ODS -> "ods"
    OfficeFormat.ODP -> "odp"
    OfficeFormat.RTF -> "rtf"
    OfficeFormat.ENCRYPTED_OOXML -> "encrypted ooxml"
    OfficeFormat.UNKNOWN -> "unknown"
}

/** Decorative rule that reads as a press registration mark. */
@Composable
fun RegistrationTick() {
    Box(
        Modifier
            .width(18.dp)
            .height(1.dp)
            .background(Bench.hotInk),
    )
}

@Composable
fun VerticalRule() {
    Box(
        Modifier
            .width(1.dp)
            .height(28.dp)
            .drawBehind { drawLine(Bench.hairline, Offset(0.5f, 0f), Offset(0.5f, size.height)) },
    )
}
