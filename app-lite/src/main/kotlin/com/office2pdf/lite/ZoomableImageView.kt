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

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * One PDF page: fills the view's width at zoom 1 and supports pinch, pan and
 * double-tap (1× ↔ 2×), clamped to 1–5×.
 *
 * The item view is sized by the list adapter to the page's aspect ratio, so the
 * bitmap always matches the view at zoom 1 and the maths stays exact. When the
 * list is at zoom 1 the view leaves vertical drags to the parent (`ListView`) so
 * scrolling keeps working; while zoomed it claims the gesture and pans.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val matrix = Matrix()

    private var bitmap: Bitmap? = null
    private var zoom = 1f
    private var translateX = 0f
    private var translateY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    /** Invoked when a gesture settles, so the owner can re-render at 2×/3×. */
    var onZoomSettled: ((Float) -> Unit)? = null

    var pageIndex: Int = -1

    /** Width of the bitmap currently displayed (0 while empty). */
    val bitmapWidth: Int get() = bitmap?.width ?: 0

    /** Drawn content size in view pixels; used by the zoom gesture tests. */
    internal fun zoomedContentSize(): Pair<Float, Float> {
        val page = bitmap ?: return 0f to 0f
        if (width == 0) return 0f to 0f
        val scale = width / page.width.toFloat() * zoom
        return page.width * scale to page.height * scale
    }

    val zoomLevel: Float get() = zoom

    var maxZoom: Float = 5f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        },
    )

    private val tapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                performClick()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                zoomTo(if (zoom > 1.05f) 1f else DOUBLE_TAP_ZOOM, e.x, e.y)
                onZoomSettled?.invoke(zoom)
                return true
            }
        },
    )

    /** Binds a page bitmap at zoom 1. */
    fun setPageBitmap(page: Int, pageBitmap: Bitmap?) {
        pageIndex = page
        bitmap = pageBitmap
        zoom = 1f
        translateX = 0f
        translateY = 0f
        rebuildMatrix()
        invalidate()
    }

    /**
     * Swaps in the sharper bitmap produced after a zoom settled without
     * resetting the current zoom/pan.
     */
    fun replaceBitmap(page: Int, pageBitmap: Bitmap) {
        if (pageIndex != page) return
        bitmap = pageBitmap
        rebuildMatrix()
        invalidate()
    }

    fun clearBitmap() {
        bitmap = null
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildMatrix()
    }

    override fun onDraw(canvas: Canvas) {
        val page = bitmap ?: return
        if (page.isRecycled) return
        canvas.drawBitmap(page, matrix, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        tapDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                if (zoom > 1f) parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // A pinch must not be stolen by the list's vertical scroll.
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && zoom > 1f && !scaleDetector.isInProgress) {
                    translateX += event.x - lastTouchX
                    translateY += event.y - lastTouchY
                    clampTranslation()
                    rebuildMatrix()
                    invalidate()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                lastTouchX = event.x
                lastTouchY = event.y
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                onZoomSettled?.invoke(zoom)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** Zooms to an absolute factor, keeping [focusX], [focusY] stationary. */
    private fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        val clamped = target.coerceIn(1f, maxZoom)
        if (clamped == zoom) return
        val ratio = clamped / zoom
        translateX = focusX - (focusX - translateX) * ratio
        translateY = focusY - (focusY - translateY) * ratio
        zoom = clamped
        clampTranslation()
        rebuildMatrix()
        invalidate()
    }

    private fun clampTranslation() {
        val width = width.toFloat()
        val height = height.toFloat()
        val contentWidth = width * zoom
        val contentHeight = height * zoom
        translateX = if (contentWidth <= width) {
            (width - contentWidth) / 2f
        } else {
            translateX.coerceIn(width - contentWidth, 0f)
        }
        translateY = if (contentHeight <= height) {
            (height - contentHeight) / 2f
        } else {
            translateY.coerceIn(height - contentHeight, 0f)
        }
    }

    private fun rebuildMatrix() {
        val page = bitmap ?: return
        if (width == 0 || height == 0 || page.width == 0) return
        val scale = width / page.width.toFloat() * zoom
        matrix.setScale(scale, scale)
        matrix.postTranslate(translateX, translateY)
    }

    private companion object {
        const val DOUBLE_TAP_ZOOM = 2f
    }
}
