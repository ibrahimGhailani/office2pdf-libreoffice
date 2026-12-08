/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** AC-12: extraction, `.ready` last, reuse, version/hash invalidation, corruption, runtimeDir. */
class RuntimeAssetManagerTest {

    private class FakeSource(
        val files: Map<String, ByteArray>,
        val manifest: PayloadManifest,
    ) : PayloadSource {
        var opens = 0
            private set
        var failOnOpen: String? = null

        override val displayName: String get() = "fake"

        override fun listFiles(): List<String> = files.keys.sorted()

        override fun open(path: String): InputStream {
            opens++
            if (path == failOnOpen) throw IllegalStateException("simulated interrupted extraction")
            return ByteArrayInputStream(files.getValue(path))
        }

        override fun readManifest(): PayloadManifest = manifest
    }

    private fun entry(path: String, content: ByteArray): PayloadEntry =
        PayloadEntry(path, content.size.toLong(), sha256(content))

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun fixture(): Pair<FakeSource, PayloadManifest> {
        val files = linkedMapOf(
            "program/sofficerc" to "program".toByteArray(),
            "share/registry/main.xcd" to "<xcd/>".toByteArray(),
            "etc/fonts/fonts.conf" to "<fontconfig/>".toByteArray(),
        )
        val manifest = PayloadManifest(
            version = "26.2.7.3",
            abi = "arm64-v8a",
            files = files.map { (path, content) -> entry(path, content) },
        )
        return FakeSource(files, manifest) to manifest
    }

    private fun manager(base: File, version: String = "1.0.0", hash: String = "abcdef0123456789") =
        RuntimeAssetManager(base, version, hash)

    @Test
    fun `first prepare extracts, verifies and writes the ready marker last`() {
        val (source, manifest) = fixture()
        val base = Files.createTempDirectory("asset-manager").toFile()
        val progress = mutableListOf<Int>()
        val assetManager = manager(base)

        val target = assetManager.prepare(source, manifest) { progress += it }

        assertEquals(assetManager.targetDir, target)
        assertTrue(File(target, RuntimeAssetManager.MARKER_READY).isFile)
        assertTrue(File(target, RuntimeAssetManager.MANIFEST_NAME).isFile)
        manifest.files.forEach { entry ->
            assertEquals(entry.path, entry.size, File(target, entry.path).length())
        }
        assertEquals(100, progress.last())
        assertTrue(assetManager.isReady(target))
        assertTrue(assetManager.verify(target, manifest))
    }

    @Test
    fun `a second prepare reuses the extracted tree without touching the source`() {
        val (source, manifest) = fixture()
        val base = Files.createTempDirectory("asset-manager").toFile()
        val assetManager = manager(base)

        assetManager.prepare(source, manifest)
        val opensAfterFirst = source.opens
        val markerModified = File(assetManager.targetDir, RuntimeAssetManager.MARKER_READY).lastModified()

        assetManager.prepare(source, manifest)

        assertEquals(opensAfterFirst, source.opens)
        assertEquals(markerModified, File(assetManager.targetDir, RuntimeAssetManager.MARKER_READY).lastModified())
    }

    /**
     * The APK ships the extract-on-demand tree as one DEFLATED archive
     * (`assets/unpack.pak`), so `prepare()` streams it once instead of opening
     * every file separately. This source forbids `open()` to prove the bulk path
     * runs, and extraction still verifies each entry against the manifest.
     */
    @Test
    fun `a streaming source is extracted in a single pass without per-file opens`() {
        val (source, manifest) = fixture()
        val streaming = object : PayloadSource by source {
            override fun streamEntries(onEntry: (String, InputStream) -> Unit): Boolean {
                manifest.files.forEach {
                    onEntry(it.path, ByteArrayInputStream(source.files.getValue(it.path)))
                }
                return true
            }

            override fun open(path: String): InputStream =
                throw AssertionError("open($path) must not be used for a streaming source")
        }
        val base = Files.createTempDirectory("asset-manager").toFile()
        val assetManager = manager(base)
        val progress = mutableListOf<Int>()

        val target = assetManager.prepare(streaming, manifest) { progress += it }

        manifest.files.forEach { entry ->
            assertEquals(entry.path, String(File(target, entry.path).readBytes()), String(source.files.getValue(entry.path)))
        }
        assertTrue(assetManager.verify(target, manifest))
        assertTrue(assetManager.isReady(target))
        assertEquals(100, progress.last())
        assertTrue("progress must be monotonic: $progress", progress.zipWithNext().all { it.second >= it.first })
    }

    @Test
    fun `a streaming source that skips a manifest entry fails instead of half extracting`() {
        val (source, manifest) = fixture()
        val incomplete = object : PayloadSource by source {
            override fun streamEntries(onEntry: (String, InputStream) -> Unit): Boolean {
                manifest.files.dropLast(1).forEach {
                    onEntry(it.path, ByteArrayInputStream(source.files.getValue(it.path)))
                }
                return true
            }
        }
        val base = Files.createTempDirectory("asset-manager").toFile()
        val assetManager = manager(base)

        try {
            assetManager.prepare(incomplete, manifest)
            fail("expected a payload missing a manifest entry to be rejected")
        } catch (error: IllegalStateException) {
            assertTrue(
                "error must name the missing file: ${error.message}",
                error.message.orEmpty().contains("etc/fonts/fonts.conf"),
            )
        }

        assertFalse(assetManager.targetDir.exists())
        assertTrue(base.listFiles().orEmpty().none { it.name.contains(".tmp-") })
    }

    /**
     * MAJOR review #1: the generated font config lives at `<payload>/fonts.conf`,
     * outside the manifest. Writing it after `prepare()` must not break
     * verification or trigger a re-extraction on the next `prepare()`.
     */    @Test
    fun `the generated fonts conf outside the manifest does not invalidate reuse`() {
        val (source, manifest) = fixture()
        val base = Files.createTempDirectory("asset-manager").toFile()
        val assetManager = manager(base)
        val target = assetManager.prepare(source, manifest)
        val opensAfterFirst = source.opens

        val generated = File(target, "fonts.conf")
        generated.writeText("<fontconfig>generated aliases</fontconfig>")

        assetManager.prepare(source, manifest)

        assertEquals("a file outside the manifest must not force re-extraction", opensAfterFirst, source.opens)
        assertEquals("<fontconfig>generated aliases</fontconfig>", generated.readText())
    }

    /**
     * MAJOR review #3: a cold start produces several engines at once; `prepare()`
     * must serialise so exactly one extraction happens and every caller observes
     * the same verified tree.
     *
     * Each thread gets its own [RuntimeAssetManager] over the same base directory,
     * because that is the real shape: `ConversionEngine.managerFor()` creates one
     * manager per conversion. A per-instance `synchronized(this)` would let all
     * eight extract in parallel, so this only passes with the process-wide
     * per-`baseDir` lock.
     */
    @Test
    fun `eight concurrent cold prepares extract once and all observe the verified tree`() {
        val (source, manifest) = fixture()
        val base = Files.createTempDirectory("asset-manager").toFile()
        val count = 8
        val managers = Array(count) { manager(base) }
        val ready = CountDownLatch(count)
        val start = CountDownLatch(1)
        val done = CountDownLatch(count)
        val results = arrayOfNulls<File>(count)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())

        repeat(count) { index ->
            Thread({
                ready.countDown()
                try {
                    start.await()
                    results[index] = managers[index].prepare(source, manifest)
                } catch (error: Throwable) {
                    failures += error
                } finally {
                    done.countDown()
                }
            }, "prepare-$index").start()
        }

        assertTrue("threads did not start", ready.await(10, TimeUnit.SECONDS))
        start.countDown()
        assertTrue("concurrent prepares did not finish", done.await(60, TimeUnit.SECONDS))

        assertTrue("concurrent prepare failed: $failures", failures.isEmpty())
        // One extraction opens every payload file once; a second extraction doubles it.
        assertEquals("payload was extracted more than once", manifest.files.size, source.opens)
        val target = managers[0].targetDir
        results.forEach { assertEquals(target, it) }
        managers.forEach {
            assertTrue(it.isReady(it.targetDir))
            assertTrue(it.verify(it.targetDir, manifest))
        }
    }


    @Test
    fun `a version or payload hash bump extracts into a new directory and prunes the old one`() {
        val (source, manifest) = fixture()
        val base = Files.createTempDirectory("asset-manager").toFile()
        val first = manager(base, version = "1.0.0", hash = "aaaaaaaa")
        first.prepare(source, manifest)
        val firstDir = first.targetDir

        val bumped = manager(base, version = "1.1.0", hash = "bbbbbbbb")
        val secondDir = bumped.prepare(source, manifest)

        assertFalse(firstDir == secondDir)
        assertTrue(File(secondDir, RuntimeAssetManager.MARKER_READY).isFile)
        assertFalse("stale version directory should be pruned", firstDir.exists())
    }

    @Test
    fun `a corrupted extracted file fails verification and is re-extracted`() {
        val (source, manifest) = fixture()
        val base = Files.createTempDirectory("asset-manager").toFile()
        val assetManager = manager(base)
        assetManager.prepare(source, manifest)

        val victim = File(assetManager.targetDir, "program/sofficerc")
        victim.writeText("tampered")
        assertFalse(assetManager.verify(assetManager.targetDir, manifest))

        val opensBefore = source.opens
        assetManager.prepare(source, manifest)

        assertEquals(opensBefore + manifest.files.size, source.opens)
        assertEquals("program", victim.readText())
    }

    @Test
    fun `an interrupted extraction leaves neither a ready marker nor a temp directory`() {
        val (source, manifest) = fixture()
        source.failOnOpen = "etc/fonts/fonts.conf"
        val base = Files.createTempDirectory("asset-manager").toFile()
        val assetManager = manager(base)

        try {
            assetManager.prepare(source, manifest)
            fail("expected the interrupted extraction to throw")
        } catch (_: IllegalStateException) {
            // expected
        }

        assertFalse(assetManager.isReady(assetManager.targetDir))
        assertFalse(assetManager.targetDir.exists())
        assertTrue(
            "temp directories must be cleaned up",
            base.listFiles().orEmpty().none { it.name.contains(".tmp-") },
        )
    }

    @Test
    fun `a manifest verified runtimeDir without a ready marker is adopted`() {
        val (_, manifest) = fixture()
        val runtimeDir = Files.createTempDirectory("runtime-dir").toFile()
        manifest.files.forEach { entry ->
            File(runtimeDir, entry.path).apply { parentFile?.mkdirs() }
                .writeBytes(sourceBytesFor(entry.path))
        }
        // Deliberately no `.ready`: native/build/payload/<abi> (the directory the
        // sample pushes via adb) never contains a marker. MAJOR/MINOR review #5.

        val assetManager = manager(Files.createTempDirectory("asset-manager").toFile())
        assertTrue(assetManager.isValidRuntimeDir(runtimeDir, manifest))
        assertEquals(runtimeDir, assetManager.adopt(runtimeDir, manifest))

        File(runtimeDir, "program/sofficerc").delete()
        try {
            assetManager.adopt(runtimeDir, manifest)
            fail("expected an incomplete runtimeDir to be rejected")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    private fun sourceBytesFor(path: String): ByteArray = when (path) {
        "program/sofficerc" -> "program".toByteArray()
        "share/registry/main.xcd" -> "<xcd/>".toByteArray()
        "etc/fonts/fonts.conf" -> "<fontconfig/>".toByteArray()
        else -> ByteArray(0)
    }
}
