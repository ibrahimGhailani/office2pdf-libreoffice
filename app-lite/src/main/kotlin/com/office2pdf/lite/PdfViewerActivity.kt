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
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import kotlin.math.min

/**
 * In-app PDF reader: continuous vertical scroll over every page, pinch/pan and
 * double-tap zoom, page indicator, share and "open with" hand-off.
 *
 * Rendering is delegated to [PdfPageRenderer] (one background thread, 3-page
 * bitmap cache, `PdfRenderer`); zooming is handled per page by
 * [ZoomableImageView]. Both are framework-only — no PDFium, no Compose.
 */
class PdfViewerActivity : Activity() {

    private lateinit var listView: ListView
    private lateinit var indicator: TextView
    private lateinit var errorView: TextView
    private lateinit var shareButton: Button
    private lateinit var openWithButton: Button

    private var renderer: PdfPageRenderer? = null
    private var pdfFile: File? = null
    private var pageCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_viewer)
        // targetSdk 35 draws edge-to-edge: keep the toolbar out of the status bar
        // (and the last page above the navigation bar).
        applySystemBarInsets(findViewById(R.id.root))

        listView = findViewById(R.id.page_list)
        indicator = findViewById(R.id.page_indicator)
        errorView = findViewById(R.id.viewer_error)
        shareButton = findViewById(R.id.viewer_share)
        openWithButton = findViewById(R.id.viewer_open_with)

        listView.divider = null
        listView.dividerHeight = (8 * resources.displayMetrics.density).toInt()
        listView.cacheColorHint = android.graphics.Color.TRANSPARENT
        listView.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, scrollState: Int) = Unit

            override fun onScroll(
                view: AbsListView,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int,
            ) {
                updateIndicatorForViewportCenter()
            }
        })

        shareButton.setOnClickListener { sharePdf() }
        openWithButton.setOnClickListener { openWithExternalApp() }

        val pdf = resolvePdf(intent)
        if (pdf == null) {
            showError(getString(R.string.viewer_missing))
            return
        }
        pdfFile = pdf
        loadPdf(pdf)
    }

    override fun onDestroy() {
        renderer?.close()
        renderer = null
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

    // ------------------------------------------------------------- loading

    private fun loadPdf(file: File) {
        indicator.setText(R.string.viewer_loading)
        setActionsEnabled(false)
        val pageRenderer = PdfPageRenderer(file)
        renderer = pageRenderer
        pageRenderer.open(
            onReady = { count ->
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    pageCount = count
                    listView.adapter = PageAdapter(pageRenderer.pageSizes, count)
                    errorView.visibility = View.GONE
                    listView.visibility = View.VISIBLE
                    setActionsEnabled(true)
                    listView.post { updateIndicatorForViewportCenter() }
                }
            },
            onError = { error ->
                runOnUiThread {
                    Log.w(TAG, "could not open PDF", error)
                    showError(
                        getString(
                            R.string.viewer_unreadable,
                            error.message ?: error.javaClass.simpleName,
                        ),
                    )
                }
            },
        )
    }

    private fun showError(message: String) {
        indicator.setText(R.string.viewer_title)
        errorView.text = message
        errorView.visibility = View.VISIBLE
        listView.visibility = View.GONE
        setActionsEnabled(false)
    }

    // ------------------------------------------------------------- adapter

    private inner class PageAdapter(
        private val pageSizes: List<IntArray>,
        private val total: Int,
    ) : BaseAdapter() {

        override fun getCount(): Int = total

        override fun getItem(position: Int): Any = position

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val page = convertView as? ZoomableImageView
                ?: ZoomableImageView(this@PdfViewerActivity).apply {
                    setBackgroundColor(0xFF331F1B.toInt())
                }
            val width = when {
                parent.width > 0 -> parent.width
                listView.width > 0 -> listView.width
                else -> resources.displayMetrics.widthPixels
            }
            val size = pageSizes.getOrNull(position)
            val height = if (size != null && size[0] > 0) {
                (width.toFloat() * size[1] / size[0]).toInt().coerceAtLeast(1)
            } else {
                width * 3 / 2
            }
            if (page.layoutParams?.height != height || page.layoutParams?.width != width) {
                page.layoutParams = AbsListView.LayoutParams(width, height)
            }

            // Bind before rendering so a stale async result is discarded.
            page.contentDescription = getString(
                R.string.viewer_page_description,
                position + 1,
                total,
            )
            page.setPageBitmap(position, null)
            page.onZoomSettled = { zoom -> maybeRerender(position, page, zoom) }
            renderPage(position, page, width)
            return page
        }
    }

    private fun renderPage(page: Int, view: ZoomableImageView, width: Int) {
        val pageRenderer = renderer ?: return
        pageRenderer.render(
            page = page,
            targetWidth = width,
            onResult = { bitmap ->
                runOnUiThread {
                    if (!isFinishing && view.pageIndex == page) {
                        view.replaceBitmap(page, bitmap)
                    }
                }
            },
            onError = { error ->
                runOnUiThread {
                    Log.w(TAG, "page $page failed to render", error)
                    if (view.pageIndex == page) {
                        showError(getString(R.string.viewer_page_failed, page + 1))
                    }
                }
            },
        )
    }

    /**
     * Zoom trade-off: re-render only when the gesture settles (not on every
     * pinch frame), at `screenWidth × zoom` capped to 2048 px / ~4.5 MP. A 2×
     * zoom of a phone-width page is therefore sharp; beyond ~2× the cached
     * bitmap is matrix-scaled, which keeps the heap flat and scrolling smooth.
     */
    private fun maybeRerender(page: Int, view: ZoomableImageView, zoom: Float) {
        if (zoom < 1.4f) return
        val pageRenderer = renderer ?: return
        val baseWidth = if (listView.width > 0) listView.width else resources.displayMetrics.widthPixels
        val wanted = min(MAX_RENDER_WIDTH, (baseWidth * zoom).toInt())
        if (view.bitmapWidth >= wanted * 0.8f) return
        pageRenderer.render(
            page = page,
            targetWidth = wanted,
            onResult = { bitmap ->
                runOnUiThread {
                    if (!isFinishing && view.pageIndex == page) view.replaceBitmap(page, bitmap)
                }
            },
            onError = { error -> Log.w(TAG, "page $page hi-res render failed", error) },
        )
    }

    // ------------------------------------------------------------- actions

    /**
     * Reports the page covering the middle of the viewport rather than the
     * first visible one: with short pages (or two pages on a tall screen) both
     * can be partly visible, and the reader is looking at the one under the
     * center.
     */
    private fun updateIndicatorForViewportCenter() {
        if (pageCount <= 0 || listView.childCount == 0) return
        // When every page fits on screen there is no scrolling and the reader
        // starts at page 1, so the first visible page is the honest answer.
        if (!listView.canScrollVertically(1) && !listView.canScrollVertically(-1)) {
            updateIndicator(listView.firstVisiblePosition)
            return
        }
        val center = listView.height / 2
        for (index in 0 until listView.childCount) {
            val child = listView.getChildAt(index)
            if (child.top <= center && child.bottom > center) {
                updateIndicator(listView.firstVisiblePosition + index)
                return
            }
        }
        updateIndicator(listView.firstVisiblePosition)
    }

    private fun updateIndicator(index: Int) {
        if (pageCount <= 0) return
        indicator.text = getString(
            R.string.viewer_page_indicator,
            (index + 1).coerceIn(1, pageCount),
            pageCount,
        )
    }

    private fun setActionsEnabled(enabled: Boolean) {
        shareButton.isEnabled = enabled
        openWithButton.isEnabled = enabled
    }

    private fun sharePdf() {
        val file = pdfFile?.takeIf { it.isFile } ?: return
        val uri = uriFor(file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share_chooser)))
    }

    private fun openWithExternalApp() {
        val file = pdfFile?.takeIf { it.isFile } ?: return
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriFor(file), "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(view)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.viewer_no_pdf_app, Toast.LENGTH_LONG).show()
        }
    }

    private fun uriFor(file: File): Uri =
        FileProvider.getUriForFile(this, "$packageName.fileprovider", file)

    /** Only PDFs inside our own output directory are accepted. */
    private fun resolvePdf(intent: Intent?): File? {
        val raw = intent?.getStringExtra(EXTRA_PDF_PATH) ?: return null
        val file = File(raw)
        if (!file.isFile) return null
        val allowed = File(cacheDir, "office2pdf").canonicalFile
        val canonical = file.canonicalFile
        return canonical.takeIf { it.path.startsWith(allowed.path + File.separator) }
    }

    companion object {
        const val EXTRA_PDF_PATH = "com.office2pdf.lite.extra.PDF_PATH"
        private const val TAG = "office2pdf-lite"
        private const val MAX_RENDER_WIDTH = 2048

        fun intentFor(context: android.content.Context, pdf: File): Intent =
            Intent(context, PdfViewerActivity::class.java)
                .putExtra(EXTRA_PDF_PATH, pdf.absolutePath)
    }
}
