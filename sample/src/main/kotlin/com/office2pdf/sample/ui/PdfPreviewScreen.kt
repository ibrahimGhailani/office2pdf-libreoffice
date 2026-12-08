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

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Renders the generated PDF with `PdfRenderer` on a dark bench: the pages are
 * the only white surface in the app, which is exactly the point — you are
 * looking at the artifact.
 */
@Composable
fun PdfPreviewScreen(
    file: File,
    onBack: () -> Unit,
    onShare: () -> Unit,
) {
    val pagesState = remember(file.absolutePath) { mutableStateOf<PreviewPages>(PreviewPages.Loading) }
    LaunchedEffect(file.absolutePath) {
        pagesState.value = withContext(Dispatchers.IO) { renderPages(file) }
    }
    val pages by pagesState

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(WindowInsets.safeDrawing.asPaddingValues()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) {
                Text("Back", style = MaterialTheme.typography.labelLarge, color = Bench.muted)
            }
            Spacer(Modifier.weight(1f))
            val count = when (val current = pages) {
                is PreviewPages.Ready -> current.bitmaps.size
                else -> 0
            }
            Text(
                when {
                    count == 0 -> "rendering"
                    count == 1 -> "1 page"
                    else -> "$count pages"
                },
                style = MaterialTheme.typography.labelMedium,
                color = Bench.bone,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Bench.graphite),
            contentAlignment = Alignment.Center,
        ) {
            when (val current = pages) {
                PreviewPages.Loading -> CircularProgressIndicator(color = Bench.hotInk)
                is PreviewPages.Failed -> Text(
                    current.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Bench.hotInkSoft,
                    modifier = Modifier.padding(24.dp),
                )
                is PreviewPages.Ready -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    itemsIndexed(current.bitmaps) { index, bitmap ->
                        Column {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "Page ${index + 1}",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Bench.paper),
                                contentScale = ContentScale.FillWidth,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "page ${index + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Bench.muted,
                            )
                        }
                    }
                }
            }
        }

        Button(
            onClick = onShare,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .height(52.dp),
            shape = RoundedCornerShape(3.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Bench.hotInk,
                contentColor = Bench.graphite,
            ),
        ) {
            Text("Share PDF", style = MaterialTheme.typography.labelLarge)
        }
    }
}

private sealed interface PreviewPages {
    data object Loading : PreviewPages
    data class Ready(val bitmaps: List<Bitmap>) : PreviewPages
    data class Failed(val message: String) : PreviewPages
}

private const val MAX_PREVIEW_PAGES = 20

private fun renderPages(file: File): PreviewPages {
    if (!file.isFile) return PreviewPages.Failed("The PDF is no longer on disk.")
    return try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                val count = minOf(renderer.pageCount, MAX_PREVIEW_PAGES)
                val bitmaps = ArrayList<Bitmap>(count)
                for (index in 0 until count) {
                    renderer.openPage(index).use { page ->
                        val scale = 1.4f
                        val bitmap = Bitmap.createBitmap(
                            (page.width * scale).toInt().coerceAtLeast(1),
                            (page.height * scale).toInt().coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888,
                        )
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmaps += bitmap
                    }
                }
                PreviewPages.Ready(bitmaps)
            }
        }
    } catch (error: Throwable) {
        PreviewPages.Failed("Couldn't render the PDF: ${error.message}")
    }
}
