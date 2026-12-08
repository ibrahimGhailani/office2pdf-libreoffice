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

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Extracts, verifies and caches the LibreOfficeKit runtime *data* assets that
 * ship as `assets/unpack.pak` (a DEFLATED archive built from the payload's
 * `unpack/` tree at build time): `program/` (the `.rdb` files and `sofficerc`),
 * `etc/` (the upstream Fontconfig template), `user/` (the upstream fonts,
 * including all 20 required metric families) and `licenses/`.
 *
 * `program/` and `share/` are **not** handled here: LibreOffice's Android
 * bootstrap reads them directly from the APK, so they never reach app storage.
 * `<payload>/fonts.conf` is likewise not extracted — `InProcessEngine.open()`
 * generates it at the payload root, deliberately outside the verified set so
 * verification never sees a modified file.
 *
 * The `.so` libraries never pass through here either: Android 10+ cannot
 * `dlopen` from app storage, so they ship as `jniLibs` and are loaded from
 * `ApplicationInfo.nativeLibraryDir`.
 *
 * Layout:
 * ```
 * <base>/<version>-<hash8>/
 *   program/ etc/ user/ fonts/ licenses/
 *   manifest.json
 *   .ready            <- written last, after the whole tree verified
 *   fonts.conf        <- generated at runtime, NOT part of the manifest
 * ```
 * Extraction happens into a sibling `.tmp-<uuid>` directory which is renamed
 * into place, so a crash or cancellation can never leave a half-extracted
 * payload that looks ready. `prepare()` is serialised per base directory, and
 * stale `.tmp-*` trees are only removed once they are old enough to be orphaned.
 */
class RuntimeAssetManager(
    private val baseDir: File,
    private val libraryVersion: String,
    private val payloadHash: String,
    private val hashVerifier: Boolean = true,
) {
    val targetDir: File
        get() = File(baseDir, "$libraryVersion-${payloadHash.take(8)}")

    fun isReady(dir: File = targetDir): Boolean = File(dir, MARKER_READY).isFile

    /**
     * Ensures [targetDir] holds a verified payload, extracting from [source] on
     * first use, on version/hash change, or when a file fails verification.
     *
     * Serialised per [baseDir]: several conversions can start at once on a cold
     * install (each creates its own [com.office2pdf.engine.ConversionEngine]), and
     * parallel extractions would race on the temp directory, the rename and the
     * pruning step. The lock is process-wide, so the first caller extracts and
     * the rest observe the finished, verified tree without any I/O.
     */
    fun prepare(
        source: PayloadSource,
        manifest: PayloadManifest,
        onProgress: (Int) -> Unit = {},
    ): File = synchronized(lockFor(baseDir)) {
        val target = targetDir
        if (isReady(target) && verify(target, manifest)) {
            onProgress(100)
            return target
        }

        baseDir.mkdirs()
        // Stale temp trees can only come from a process that died mid-extraction
        // (we hold the lock, so none is active now).
        removeStaleTempDirs()

        val temp = File(baseDir, target.name + ".tmp-" + UUID.randomUUID())
        deleteRecursively(temp)
        temp.mkdirs()

        try {
            extract(source, manifest, temp, onProgress)
            // The manifest itself is re-serialised so the extracted tree is self-describing.
            File(temp, MANIFEST_NAME).writeText(manifest.toJson())
            writeMarker(temp, manifest)
            onProgress(100)
        } catch (error: Throwable) {
            deleteRecursively(temp)
            throw error
        }

        // Atomic swap.
        if (target.exists()) deleteRecursively(target)
        if (!temp.renameTo(target)) {
            copyDirectory(temp, target)
            deleteRecursively(temp)
        }
        pruneOldVersionsLocked()
        return target
    }

    /**
     * Validates (and adopts) a payload directory managed outside the library,
     * e.g. served by Play Feature Delivery or copied by the host app.
     *
     * A manifest-verified directory is accepted without a `.ready` marker: the
     * marker only exists for trees this class extracted, and a `runtimeDir`
     * (e.g. `native/build/payload/<abi>` pushed with adb) never has one.
     */
    fun adopt(runtimeDir: File, manifest: PayloadManifest): File {
        require(runtimeDir.isDirectory) { "runtimeDir does not exist: $runtimeDir" }
        val problems = verifyProblems(runtimeDir, manifest, requireReadyMarker = false)
        if (problems.isNotEmpty()) {
            throw IllegalStateException(
                "runtimeDir is incomplete: " + problems.take(5).joinToString(", "),
            )
        }
        return runtimeDir
    }

    /** True when [runtimeDir] is a usable external payload (no `.ready` needed). */
    fun isValidRuntimeDir(runtimeDir: File, manifest: PayloadManifest): Boolean =
        verifyProblems(runtimeDir, manifest, requireReadyMarker = false).isEmpty()

    fun verify(dir: File, manifest: PayloadManifest): Boolean =
        verifyProblems(dir, manifest).isEmpty()

    fun verifyProblems(
        dir: File,
        manifest: PayloadManifest,
        requireReadyMarker: Boolean = true,
    ): List<String> {
        val problems = ArrayList<String>()
        if (!dir.isDirectory) {
            problems += "missing directory ${dir.path}"
            return problems
        }
        manifest.files.forEach { entry ->
            val file = File(dir, entry.path)
            if (!file.isFile) {
                problems += "missing ${entry.path}"
                return@forEach
            }
            if (entry.size > 0 && file.length() != entry.size) {
                problems += "size mismatch ${entry.path}"
                return@forEach
            }
            if (hashVerifier && entry.sha256.isNotEmpty() &&
                !entry.sha256.equals(sha256(file), ignoreCase = true)
            ) {
                problems += "checksum mismatch ${entry.path}"
            }
        }
        if (requireReadyMarker && !isReady(dir)) {
            problems += "missing $MARKER_READY"
        }
        return problems
    }

    /**
     * Directories of older library versions. Active `.tmp-*` extraction trees are
     * never reported (they belong to an in-flight `prepare()`).
     */
    fun oldVersionDirs(): List<File> =
        baseDir.listFiles().orEmpty().filter {
            it.isDirectory && it.name != targetDir.name && !it.name.contains(".tmp-")
        }

    fun pruneOldVersions() = synchronized(lockFor(baseDir)) { pruneOldVersionsLocked() }

    private fun pruneOldVersionsLocked() {
        oldVersionDirs().forEach { deleteRecursively(it) }
    }

    /** Removes `.tmp-*` trees left behind by a crashed extraction (lock held). */
    private fun removeStaleTempDirs() {
        baseDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.contains(".tmp-") }
            .forEach { stale ->
                if (System.currentTimeMillis() - stale.lastModified() > STALE_TEMP_MILLIS) {
                    deleteRecursively(stale)
                }
            }
    }

    /**
     * Copies every manifest entry into [temp], verifying size and (optionally)
     * sha256 while streaming.
     *
     * Sources that can stream a packed container (the APK ships the tree as one
     * DEFLATED `assets/unpack.pak`) do so in a single pass; otherwise each entry
     * is opened individually. Both paths run the identical per-file verification
     * and report the same monotonic progress.
     */
    private fun extract(
        source: PayloadSource,
        manifest: PayloadManifest,
        temp: File,
        onProgress: (Int) -> Unit,
    ) {
        var done = 0L
        val total = manifest.totalBytes.coerceAtLeast(1L)
        val byPath = manifest.files.associateBy { it.path }
        val extracted = HashSet<String>(manifest.files.size)

        fun copyEntry(path: String, input: java.io.InputStream) {
            val entry = byPath[path] ?: return
            if (!extracted.add(path)) return
            val destination = File(temp, entry.path)
            destination.parentFile?.mkdirs()
            copyVerified(input, destination, entry)
            done += entry.size
            onProgress(((done * 100) / total).toInt().coerceIn(0, 99))
        }

        if (!source.streamEntries { path, input -> copyEntry(path, input) }) {
            manifest.files.forEach { entry -> copyEntry(entry.path, source.open(entry.path)) }
        }

        val missing = manifest.files.filter { it.path !in extracted }
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "payload source ${source.displayName} is missing " +
                    missing.take(5).joinToString(", ") { it.path } +
                    if (missing.size > 5) " (+${missing.size - 5} more)" else "",
            )
        }
    }

    private fun writeMarker(dir: File, manifest: PayloadManifest) {
        File(dir, MARKER_READY).writeText(
            "version=${manifest.version}\nabi=${manifest.abi}\n" +
                "files=${manifest.files.size}\n",
        )
    }

    private fun copyVerified(input: java.io.InputStream, destination: File, entry: PayloadEntry) {
        input.use { stream ->
            FileOutputStream(destination).use { output ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var written = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    written += read
                }
                output.flush()
                if (entry.size > 0 && written != entry.size) {
                    throw IllegalStateException(
                        "payload ${entry.path}: expected ${entry.size} bytes, got $written",
                    )
                }
                if (hashVerifier && entry.sha256.isNotEmpty()) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!entry.sha256.equals(actual, ignoreCase = true)) {
                        throw IllegalStateException("payload ${entry.path}: checksum mismatch")
                    }
                }
            }
        }
    }

    companion object {
        const val MARKER_READY = ".ready"
        const val MANIFEST_NAME = "manifest.json"

        /** A temp tree older than this cannot belong to a live extraction. */
        private const val STALE_TEMP_MILLIS = 10 * 60 * 1000L

        /** One lock per payload base directory, shared by every manager instance. */
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private fun lockFor(baseDir: File): Any {
            val key = runCatching { baseDir.canonicalPath }.getOrDefault(baseDir.absolutePath)
            return locks.computeIfAbsent(key) { Any() }
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun deleteRecursively(file: File) {
            if (!file.exists()) return
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursively(it) }
            }
            file.delete()
        }

        fun copyDirectory(source: File, destination: File) {
            destination.mkdirs()
            source.listFiles().orEmpty().forEach { child ->
                val target = File(destination, child.name)
                if (child.isDirectory) copyDirectory(child, target) else child.copyTo(target, true)
            }
        }
    }
}
