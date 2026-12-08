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
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Gesture coverage for the viewer's page view. `adb shell input` can only inject
 * one pointer, so the pinch is synthesised here at the dispatchTouchEvent level;
 * the same code path runs in the installed APK.
 */
@RunWith(AndroidJUnit4::class)
class ZoomableImageViewTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Monotonic event clock: real touch streams never go backwards. */
    private var clock = 0L

    /** GestureDetector needs a Looper, so views are built and driven on main. */
    private fun onMain(block: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun pageView(): ZoomableImageView {
        val view = ZoomableImageView(context)
        val bitmap = Bitmap.createBitmap(1000, 1414, Bitmap.Config.ARGB_8888)
        view.setPageBitmap(0, bitmap)
        val width = View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(1414, View.MeasureSpec.EXACTLY)
        view.measure(width, height)
        view.layout(0, 0, 1000, 1414)
        return view
    }

    private fun event(action: Int, time: Long, points: List<Pair<Float, Float>>): MotionEvent {
        val properties = points.mapIndexed { index, _ ->
            MotionEvent.PointerProperties().apply {
                id = index
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }.toTypedArray()
        val coordinates = points.map { (x, y) ->
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
            }
        }.toTypedArray()
        return MotionEvent.obtain(
            0L, time, action, points.size, properties, coordinates, 0, 0, 1f, 1f, 0, 0, 0, 0,
        )
    }

    /** Two fingers spreading from 200 px to [endSpan] px apart, in 8 steps. */
    private fun pinch(view: ZoomableImageView, startSpan: Float, endSpan: Float) {
        val centerY = 700f
        val centerX = 500f
        fun dispatch(action: Int, points: List<Pair<Float, Float>>) {
            view.dispatchTouchEvent(event(action, clock, points))
            clock += 16
        }
        dispatch(MotionEvent.ACTION_DOWN, listOf(centerX - startSpan / 2 to centerY))
        dispatch(
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(centerX - startSpan / 2 to centerY, centerX + startSpan / 2 to centerY),
        )
        val steps = 8
        for (step in 1..steps) {
            val span = startSpan + (endSpan - startSpan) * step / steps
            dispatch(
                MotionEvent.ACTION_MOVE,
                listOf(centerX - span / 2 to centerY, centerX + span / 2 to centerY),
            )
        }
        dispatch(
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(centerX - endSpan / 2 to centerY, centerX + endSpan / 2 to centerY),
        )
        dispatch(MotionEvent.ACTION_UP, listOf(centerX - endSpan / 2 to centerY))
    }

    private fun doubleTap(view: ZoomableImageView) {
        repeat(2) {
            view.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, clock, listOf(500f to 700f)))
            clock += 40
            view.dispatchTouchEvent(event(MotionEvent.ACTION_UP, clock, listOf(500f to 700f)))
            clock += 60
        }
        // Leave a gap so the next two-tap sequence is a new double-tap.
        clock += 400
    }

    @Test
    fun pinchOutZoomsInAndClampsAtFiveX() = onMain {
        val view = pageView()
        assertEquals(1f, view.zoomLevel)
        pinch(view, startSpan = 200f, endSpan = 2200f)
        assertTrue("pinch must zoom in, got ${view.zoomLevel}", view.zoomLevel > 1.5f)
        assertTrue("zoom must stay clamped, got ${view.zoomLevel}", view.zoomLevel <= 5f)
    }

    @Test
    fun pinchInNeverGoesBelowFit() = onMain {
        val view = pageView()
        pinch(view, startSpan = 200f, endSpan = 2200f)
        assertTrue("expected a zoomed page, got ${view.zoomLevel}", view.zoomLevel > 1f)
        repeat(4) { pinch(view, startSpan = 2200f, endSpan = 120f) }
        assertEquals("fit is the lower bound", 1f, view.zoomLevel, 0.001f)
    }

    @Test
    fun doubleTapTogglesBetweenFitAndTwoX() = onMain {
        val view = pageView()
        doubleTap(view)
        assertEquals(2f, view.zoomLevel, 0.01f)
        doubleTap(view)
        assertEquals(1f, view.zoomLevel, 0.01f)
    }

    @Test
    fun doubleTapZoomKeepsThePageCoveringTheViewport() = onMain {
        val view = pageView()
        doubleTap(view)
        // A zoomed page must still be drawn over the whole item (no gaps).
        val drawn = view.zoomedContentSize()
        assertTrue(drawn.first >= 1000f - 0.5f)
        assertTrue(drawn.second >= 1414f - 0.5f)
    }
}
