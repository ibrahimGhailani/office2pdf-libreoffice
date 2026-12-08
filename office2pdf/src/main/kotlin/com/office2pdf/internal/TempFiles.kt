/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.internal

import com.office2pdf.runtime.RuntimeAssetManager
import java.io.File
import java.util.UUID

/** Job-scoped temporary directories. */
object TempFiles {
    fun newJobId(): String = UUID.randomUUID().toString()

    fun createJobDir(cacheDir: File, jobId: String = newJobId()): File {
        val dir = File(File(cacheDir, "office2pdf/jobs"), jobId)
        dir.mkdirs()
        return dir
    }

    fun deleteRecursively(file: File) = RuntimeAssetManager.deleteRecursively(file)
}

/** Human-readable byte sizes for status/diagnostics messages. */
object ByteSize {
    fun format(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KiB".format(bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> "%.1f MiB".format(bytes / (1024.0 * 1024.0))
        else -> "%.2f GiB".format(bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
