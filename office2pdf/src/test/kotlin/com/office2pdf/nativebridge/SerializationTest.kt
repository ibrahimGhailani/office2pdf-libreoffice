/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.nativebridge

import com.office2pdf.internal.FileUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** AC-14: eight concurrent conversions never overlap inside LibreOfficeKit. */
class SerializationTest {

    private lateinit var jobDir: File

    @Before
    fun setUp() {
        jobDir = Files.createTempDirectory("office2pdf-serial").toFile()
        LokJni.nativeClose(0L)
    }

    @Test
    fun `eight concurrent conversions serialize and all succeed`() {
        val handle = HostJniSupport.open(jobDir, RecordingCallback())
        assertTrue(handle != 0L)
        try {
            val count = 8
            val ready = CountDownLatch(count)
            val start = CountDownLatch(1)
            val done = CountDownLatch(count)
            val codes = IntArray(count)
            val outputs = Array(count) { index -> File(jobDir, "out-$index.pdf") }

            repeat(count) { index ->
                Thread({
                    ready.countDown()
                    start.await()
                    val input = File(jobDir, "plain-$index.docx").apply { writeText("x") }
                    codes[index] = LokJni.nativeConvert(
                        handle,
                        FileUrls.fileUrl(input),
                        FileUrls.fileUrl(outputs[index]),
                        "",
                        "{}",
                        2_000,
                        3,
                    )
                    done.countDown()
                }, "concurrent-$index").start()
            }

            assertTrue("threads did not start", ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            assertTrue("conversions did not finish", done.await(60, TimeUnit.SECONDS))

            codes.forEachIndexed { index, code ->
                assertEquals("conversion $index failed", 0, code)
                assertTrue("output $index missing", outputs[index].isFile)
            }
            assertEquals(
                "native conversions overlapped",
                1,
                HostJniSupport.maxConcurrency(outputs.first()),
            )
        } finally {
            LokJni.nativeClose(handle)
        }
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadNativeLibraries() = HostJniSupport.ensureLoaded()
    }
}
