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

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end reader check on a real PDF: every page is listed, the viewport can
 * scroll to the last page, and a double-tap injected through the input system
 * (rather than the view's own test harness) zooms the page in and back out.
 *
 * `adb shell input` cannot deliver two taps inside `GestureDetector`'s 300 ms
 * double-tap window, so the pair is injected with
 * [android.app.Instrumentation.sendPointerSync], which talks to the real window.
 */
@RunWith(AndroidJUnit4::class)
class PdfViewerActivityTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun allPagesAreListedScrollsToTheLastPageAndDoubleTapZooms() {
        val pdf = writeTwoPagePdf()
        ActivityScenario.launch<PdfViewerActivity>(
            PdfViewerActivity.intentFor(context, pdf),
        ).use { scenario ->
            val list = scenario.await(10_000) {
                scenario.findView<ListView>(R.id.page_list)?.takeIf { it.adapter?.count == 2 }
            }
            assertTrue("viewer should list both pages", list != null)

            val rendered = scenario.await(10_000) {
                scenario.firstChild<ListView, ZoomableImageView>(R.id.page_list)
                    ?.takeIf { it.bitmapWidth > 0 && it.width > 0 && it.height > 0 }
            }
            assertTrue("first page should render", rendered != null)
            val page = rendered!!
            assertEquals("page 1", 0, page.pageIndex)

            val location = IntArray(2)
            scenario.onActivity { _ -> page.getLocationOnScreen(location) }
            val x = location[0] + page.width / 2f
            val y = location[1] + page.height / 2f

            doubleTap(x, y)
            val zoomed = scenario.await(3_000) {
                scenario.zoomOf(page).takeIf { it > 1.5f }
            }
            assertTrue("double-tap should zoom in", zoomed != null)

            doubleTap(x, y)
            val reset = scenario.await(3_000) {
                scenario.zoomOf(page).takeIf { it <= 1.05f }
            }
            assertTrue("double-tap again should fit the page, got ${scenario.zoomOf(page)}", reset != null)

            scenario.onActivity { activity ->
                activity.findViewById<ListView>(R.id.page_list).smoothScrollToPosition(1)
            }
            val indicator = scenario.await(10_000) {
                scenario.findView<TextView>(R.id.page_indicator)?.takeIf { it.text == "2 / 2" }
            }
            assertTrue("scrolling to the last page should report 2 / 2", indicator != null)
        }
    }

    private inline fun <reified V : View> ActivityScenario<PdfViewerActivity>.findView(id: Int): V? {
        var result: V? = null
        onActivity { activity -> result = activity.findViewById<View>(id) as? V }
        return result
    }

    private inline fun <reified P : View, reified V : View> ActivityScenario<PdfViewerActivity>.firstChild(
        parentId: Int,
    ): V? {
        var result: V? = null
        onActivity { activity ->
            val parent = activity.findViewById<View>(parentId)
            result = if (parent is ListView) parent.getChildAt(0) as? V else null
        }
        return result
    }

    private fun ActivityScenario<PdfViewerActivity>.zoomOf(view: ZoomableImageView): Float {
        var zoom = 0f
        onActivity { zoom = view.zoomLevel }
        return zoom
    }

    /** Polls an activity getter on the main thread until it returns non-null. */
    private fun <T : Any> ActivityScenario<PdfViewerActivity>.await(
        timeoutMs: Long,
        block: ActivityScenario<PdfViewerActivity>.() -> T?,
    ): T? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            block(this)?.let { return it }
            SystemClock.sleep(50)
        }
        return null
    }

    private fun doubleTap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        listOf(
            MotionEvent.ACTION_DOWN to down,
            MotionEvent.ACTION_UP to down + 40,
            MotionEvent.ACTION_DOWN to down + 120,
            MotionEvent.ACTION_UP to down + 160,
        ).forEach { (action, time) ->
            val event = MotionEvent.obtain(down, time, action, x, y, 0)
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
    }

    private fun writeTwoPagePdf(): File {
        val dir = File(context.cacheDir, "office2pdf").apply { mkdirs() }
        val file = File(dir, "viewer-test.pdf")
        val document = PdfDocument()
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 48f
        }
        repeat(2) { index ->
            val page = document.startPage(
                PdfDocument.PageInfo.Builder(595, 842, index + 1).create(),
            )
            page.canvas.drawText("Viewer test page ${index + 1}", 40f, 120f, paint)
            document.finishPage(page)
        }
        FileOutputStream(file).use(document::writeTo)
        document.close()
        return file
    }
}
