/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.fonts

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.EngineState
import com.office2pdf.api.Office2Pdf
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.pdf.PdfProbe
import com.office2pdf.runtime.PayloadManifest
import com.office2pdf.runtime.RuntimeAssetManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * AC-11 (end-to-end): a Calibri document exported on device must embed the
 * metric-compatible Carlito faces, proving the generated fonts.conf is actually
 * used by LibreOfficeKit's fontconfig.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class FontRenderingIntegrationTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun requireReadyEngine() {
        val status = runBlocking { Office2Pdf.warmUp(context) }
        assumeTrue("engine not READY: $status", status.state == EngineState.READY)
    }

    @Test
    fun calibriDocumentEmbedsCarlitoSubstitution() {
        val bytes = runBlocking {
            val sink = OfficeSink.ByteArraySink()
            Office2Pdf.convert(
                context,
                OfficeSource.ByteArraySource(asset("plain.docx")),
                sink,
                ConversionOptions.defaults(),
            )
            sink.requireBytes()
        }

        val fonts = PdfProbe.inspect(bytes).baseFonts
        assertTrue("no embedded fonts found", fonts.isNotEmpty())
        assertTrue(
            "expected Carlito substitution, got $fonts",
            fonts.any { it.contains("Carlito", ignoreCase = true) },
        )

        // MAJOR review #1: the generated font config must live at the payload root,
        // and the manifest-verified upstream template must stay byte-identical.
        val payloadDir = requireNotNull(Office2Pdf.engineStatus(context).payloadDir) {
            "engine status reported no payload directory"
        }
        val generated = File(payloadDir, "fonts.conf")
        assertTrue("generated $generated is missing or empty", generated.isFile && generated.length() > 0)

        val templateEntry = requireNotNull(
            PayloadManifest.load(File(payloadDir, RuntimeAssetManager.MANIFEST_NAME))
                .entry("etc/fonts/fonts.conf"),
        ) { "manifest has no etc/fonts/fonts.conf entry" }
        val template = File(payloadDir, templateEntry.path)
        assertEquals(
            "the generated fonts.conf must not overwrite the manifest-verified template",
            templateEntry.sha256,
            RuntimeAssetManager.sha256(template),
        )
    }

    private fun asset(name: String): ByteArray = context.assets.open(name).use { it.readBytes() }
}
