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
import java.io.InputStream

/** One file inside the LibreOfficeKit payload. */
data class PayloadEntry(
    val path: String,
    val size: Long,
    val sha256: String,
)

/**
 * Integrity manifest of the extracted payload.
 *
 * Produced by `native/scripts/emit-manifest.sh` and packaged next to the
 * DEFLATED archive as `assets/unpack-manifest.json` (the tree LibreOffice's
 * app-data directory is populated from; `program/` and `share/` are read
 * directly from the APK and are not part of this manifest).
 */
data class PayloadManifest(
    val version: String,
    val abi: String,
    val files: List<PayloadEntry>,
    val generatedAt: String? = null,
) {
    val totalBytes: Long get() = files.sumOf { it.size }

    fun entry(path: String): PayloadEntry? = files.firstOrNull { it.path == path }

    fun toJson(): String {
        val builder = StringBuilder(files.size * 96 + 256)
        builder.append("{\n")
        builder.append("  \"version\": \"").append(jsonEscape(version)).append("\",\n")
        builder.append("  \"abi\": \"").append(jsonEscape(abi)).append("\",\n")
        if (generatedAt != null) {
            builder.append("  \"generatedAt\": \"").append(jsonEscape(generatedAt)).append("\",\n")
        }
        builder.append("  \"files\": [\n")
        files.forEachIndexed { index, entry ->
            builder.append("    {\"path\": \"").append(jsonEscape(entry.path))
                .append("\", \"size\": ").append(entry.size)
                .append(", \"sha256\": \"").append(jsonEscape(entry.sha256)).append("\"}")
            if (index != files.lastIndex) builder.append(',')
            builder.append('\n')
        }
        builder.append("  ]\n}\n")
        return builder.toString()
    }

    companion object {
        fun parse(json: String): PayloadManifest {
            val root = MiniJson.obj(MiniJson.parse(json))
            val entries = MiniJson.list(root, "files").map { raw ->
                val entry = MiniJson.obj(raw)
                PayloadEntry(
                    path = MiniJson.str(entry, "path").orEmpty(),
                    size = MiniJson.long(entry, "size") ?: 0L,
                    sha256 = MiniJson.str(entry, "sha256").orEmpty(),
                )
            }.filter { it.path.isNotEmpty() }
            return PayloadManifest(
                version = MiniJson.str(root, "version").orEmpty(),
                abi = MiniJson.str(root, "abi").orEmpty(),
                files = entries,
                generatedAt = MiniJson.str(root, "generatedAt"),
            )
        }

        fun load(file: File): PayloadManifest = parse(file.readText())

        private fun jsonEscape(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}

/** Abstraction over "somewhere the payload files can be read from". */
interface PayloadSource {
    val displayName: String

    /** Relative paths of every payload file (never including the manifest itself). */
    fun listFiles(): List<String>

    fun open(path: String): InputStream

    fun readManifest(): PayloadManifest?

    /**
     * Streams every payload file in one pass, in container order.
     *
     * The APK ships the extracted tree as one DEFLATED archive (`unpack.pak`),
     * because everything under `assets/unpack` is copied to app storage at
     * runtime and therefore does not have to be STORED (only `assets/program`
     * and `assets/share` do, since LibreOffice mmaps those out of the APK).
     * Streaming the archive once avoids re-inflating it from the start for every
     * file. Sources that cannot do this return `false`; the caller then falls
     * back to [listFiles]/[open] with identical verification.
     */
    fun streamEntries(onEntry: (path: String, input: InputStream) -> Unit): Boolean = false
}
