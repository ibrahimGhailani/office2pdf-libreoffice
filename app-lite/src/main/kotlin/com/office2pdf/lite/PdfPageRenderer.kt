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

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.sqrt

/**
 * Renders PDF pages with the platform [PdfRenderer] on one background thread
 * (it is not thread-safe) and keeps the last few pages in a small
 * [LruCache].
 *
 * Memory policy: pages are rendered at `min(screenWidth × zoom, 2048 px)` wide
 * and then shrunk again if the bitmap would exceed [maxPixels] (~4.5 MP ≈ 18 MB
 * ARGB_8888), so a portrait A4 page at screen width is ~7 MB and an evicted page
 * is recycled. That is why the cache holds three pages: enough to scroll back a
 * screen without re-rendering, cheap enough to ignore on a low-memory device.
 */
internal class PdfPageRenderer(
    private val pdfFile: File,
    private val maxPixels: Int = 4_500_000,
    private val cacheSize: Int = 3,
) : Closeable {

    private val thread = HandlerThread("pdf-page-renderer").apply { start() }
    private val handler = Handler(thread.looper)

    private val cache = object : LruCache<Int, Bitmap>(cacheSize) {
        override fun entryRemoved(evicted: Boolean, key: Int, oldValue: Bitmap, newValue: Bitmap?) {
            // Replacement of the same page keeps the old bitmap only until the
            // caller swaps it into its view; everything else is safe to free.
            if (oldValue !== newValue && !oldValue.isRecycled) {
                runCatching { oldValue.recycle() }
            }
        }
    }

    private var descriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    /** PDF points per page, in the order they are drawn. */
    var pageSizes: List<IntArray> = emptyList()
        private set

    var pageCount: Int = 0
        private set

    /**
     * Opens the document and reads the page geometry. [onReady] and [onError]
     * are invoked on the render thread, so callers must post back to the UI.
     */
    fun open(onReady: (Int) -> Unit, onError: (Throwable) -> Unit) {
        handler.post {
            try {
                val fd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
                descriptor = fd
                val pdf = PdfRenderer(fd)
                renderer = pdf
                if (pdf.pageCount <= 0) throw IOException("the PDF has no pages")
                pageCount = pdf.pageCount
                pageSizes = (0 until pdf.pageCount).map { index ->
                    val page = pdf.openPage(index)
                    try {
                        intArrayOf(page.width, page.height)
                    } finally {
                        page.close()
                    }
                }
                onReady(pdf.pageCount)
            } catch (error: Throwable) {
                onError(error)
            }
        }
    }

    /**
     * Renders [page] at [targetWidth] (clamped by [maxPixels]) or returns the
     * cached bitmap when it is already sharp enough. Callbacks run on the
     * render thread.
     */
    fun render(
        page: Int,
        targetWidth: Int,
        onResult: (Bitmap) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        handler.post {
            val cached = cache.get(page)
            if (cached != null && !cached.isRecycled && cached.width >= targetWidth) {
                onResult(cached)
                return@post
            }
            val pdf = renderer
            if (pdf == null) {
                onError(IllegalStateException("the PDF renderer is closed"))
                return@post
            }
            try {
                val pdfPage = pdf.openPage(page)
                try {
                    val aspect = pdfPage.height.toFloat() / pdfPage.width
                    var width = targetWidth.coerceIn(1, MAX_DIMENSION)
                    var height = (width * aspect).toInt().coerceAtLeast(1)
                    val pixels = width.toLong() * height
                    if (pixels > maxPixels) {
                        val shrink = sqrt(maxPixels.toDouble() / pixels).toFloat()
                        width = (width * shrink).toInt().coerceAtLeast(1)
                        height = (height * shrink).toInt().coerceAtLeast(1)
                    }
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    pdfPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    cache.put(page, bitmap)
                    onResult(bitmap)
                } finally {
                    pdfPage.close()
                }
            } catch (error: Throwable) {
                onError(error)
            }
        }
    }

    override fun close() {
        handler.post {
            runCatching { renderer?.close() }
            runCatching { descriptor?.close() }
            renderer = null
            descriptor = null
            cache.evictAll()
            thread.quitSafely()
        }
    }

    private companion object {
        /** Keeps a 5× zoom of a phone-width page from exploding the heap. */
        const val MAX_DIMENSION = 2048
    }
}
