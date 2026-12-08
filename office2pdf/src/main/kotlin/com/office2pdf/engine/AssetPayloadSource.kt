/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.engine

import android.content.res.AssetManager
import com.office2pdf.runtime.PayloadManifest
import com.office2pdf.runtime.PayloadSource
import com.office2pdf.runtime.RuntimeAssetManager
import java.io.BufferedInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import org.brotli.dec.BrotliInputStream

/**
 * Reads the packaged LibreOfficeKit payload from the APK assets.
 *
 * `program/` and `share/` are read directly out of the APK by LibreOffice 26.2
 * via `AAssetManager_open` (which transparently handles DEFLATED APK entries).
 * The extract-on-demand tree (`program/` rdb files, `etc/`, `user/`, `licenses/`)
 * is copied to app storage on first run, so it ships as a single solid
 * Brotli-11 compressed STORED zip at `assets/unpack.pak` (stored verbatim in
 * the APK to avoid double compression). Plain-zip `assets/unpack.pak` (fallback
 * builds) and raw `assets/unpack/…` trees (legacy payloads and `runtimeDir`
 * hosts) are both auto-detected and supported transparently.
 *
 * The manifest stays beside the archive as `assets/unpack-manifest.json` so
 * [com.office2pdf.engine.ConversionEngine] can size up the payload without
 * decompressing the archive.
 */
class AssetPayloadSource(
    private val assets: AssetManager,
    private val root: String = "unpack",
) : PayloadSource {

    /** `unpack` -> `unpack.pak` (packed tree) and `unpack-manifest.json`. */
    private val archiveAsset: String = "$root.pak"
    private val archiveManifestAsset: String = "$root-manifest.json"

    override val displayName: String get() = "APK assets:$archiveAsset"

    override fun listFiles(): List<String> {
        val names = ArrayList<String>()
        val archive = openArchive()
        if (archive == null) {
            walk(root, "", names, depth = 0)
            return names.sorted()
        }
        archive.use { raw ->
            openUnpackZipStream(raw).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) names += entry.name
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        return names.sorted()
    }

    /**
     * Streams every archive entry in one pass. Used by
     * [com.office2pdf.runtime.RuntimeAssetManager.prepare]: decompressing the
     * single solid `unpack.pak` sequentially beats re-opening it once per file.
     */
    override fun streamEntries(onEntry: (path: String, input: InputStream) -> Unit): Boolean {
        val archive = openArchive() ?: return false
        archive.use { raw ->
            openUnpackZipStream(raw).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        // The callback closes its stream when it is done; the proxy
                        // keeps the shared stream open for the next entry.
                        onEntry(entry.name, NonClosingInputStream(zip))
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        return true
    }

    override fun open(path: String): InputStream {
        val archive = openArchive() ?: return assets.open("$root/$path")
        val zip = openUnpackZipStream(archive)
        try {
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name == path) {
                    // Closing the returned stream tears down the archive handle.
                    return EntryInputStream(zip)
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        } catch (error: Throwable) {
            runCatching { zip.close() }
            throw error
        }
        runCatching { zip.close() }
        throw FileNotFoundException("$archiveAsset has no entry $path")
    }

    override fun readManifest(): PayloadManifest? = try {
        val stream = try {
            assets.open(archiveManifestAsset)
        } catch (_: IOException) {
            assets.open("$root/${RuntimeAssetManager.MANIFEST_NAME}")
        }
        stream.use { PayloadManifest.parse(it.readBytes().toString(Charsets.UTF_8)) }
    } catch (_: Exception) {
        null
    }

    /** Null when the packed archive is not packaged (legacy raw tree, thin AAR). */
    private fun openArchive(): InputStream? = try {
        assets.open(archiveAsset)
    } catch (_: IOException) {
        null
    }

    /** Legacy layout: one asset file per payload file under `assets/unpack/`. */
    private fun walk(assetPath: String, relative: String, out: MutableList<String>, depth: Int) {
        if (depth > 32) return
        val children = try {
            assets.list(assetPath) ?: return
        } catch (_: Exception) {
            return
        }
        children.forEach { child ->
            val childPath = if (relative.isEmpty()) child else "$relative/$child"
            val childAsset = "$assetPath/$child"
            val nested = try {
                assets.list(childAsset)
            } catch (_: Exception) {
                null
            }
            if (nested != null && nested.isNotEmpty()) {
                walk(childAsset, childPath, out, depth + 1)
            } else {
                out += childPath
            }
        }
    }

    /** Inflates the current archive entry; closing it closes the archive too. */
    private class EntryInputStream(private val zip: ZipInputStream) : InputStream() {
        override fun read(): Int = zip.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            zip.read(buffer, offset, length)

        override fun available(): Int = 1

        override fun close() = zip.close()
    }

    /** Shared inflater view; the caller's `use {}` must not close the archive. */
    private class NonClosingInputStream(private val target: InputStream) : InputStream() {
        override fun read(): Int = target.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            target.read(buffer, offset, length)

        override fun available(): Int = target.available()

        override fun close() = Unit
    }
}

/**
 * Opens an `unpack.pak` stream as a [ZipInputStream], auto-detecting whether
 * [raw] is a plain ZIP archive (`PK\x03\x04` local file header or `PK\x05\x06`
 * empty archive) or a Brotli-compressed ZIP stream.
 *
 * Closing the returned [ZipInputStream] closes the underlying [BrotliInputStream]
 * (when used) and [raw]. If initializing the Brotli decoder fails, [raw] is
 * closed before the exception propagates.
 */
internal fun openUnpackZipStream(raw: InputStream): ZipInputStream {
    val buffered = BufferedInputStream(raw, 8 * 1024)
    buffered.mark(4)
    val header = ByteArray(4)
    var read = 0
    while (read < 4) {
        val count = buffered.read(header, read, 4 - read)
        if (count < 0) break
        read += count
    }
    buffered.reset()

    val isZip = read == 4 &&
        header[0] == 0x50.toByte() &&
        header[1] == 0x4B.toByte() &&
        (
            (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                (header[2] == 0x05.toByte() && header[3] == 0x06.toByte())
            )
    if (isZip) {
        return ZipInputStream(buffered)
    }

    return try {
        val brotli = BrotliInputStream(buffered)
        ZipInputStream(BufferedInputStream(brotli, 64 * 1024))
    } catch (error: Throwable) {
        runCatching { buffered.close() }
        throw error
    }
}
