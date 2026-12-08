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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * AC-18: `file://` URLs round-trip including non-ASCII (UTF-8) paths.
 *
 * MINOR review: `decodePath` used to append each `%XX` byte as a `Char`, so
 * only ASCII survived. These paths are the ones LOK's URL parser must accept.
 */
class FileUrlsTest {

    @Test
    fun `non-ASCII UTF-8 paths round-trip through fileUrl and pathOf`() {
        val dir = Files.createTempDirectory("file-urls").toFile()
        val file = File(dir, "café-日本語.docx")
        val path = file.absolutePath

        val url = FileUrls.fileUrl(file)

        assertFalse("raw non-ASCII must be percent-encoded: $url", url.any { it.code > 0x7F })
        assertTrue(url.startsWith("file:///"))
        assertEquals(path, FileUrls.pathOf(url))
        assertEquals(path, FileUrls.decodePath(FileUrls.encodePath(path)))
    }

    @Test
    fun `reserved characters and a directory trailing slash are preserved`() {
        val path = "/tmp/My Report – Q3 100%.docx"

        assertEquals(path, FileUrls.decodePath(FileUrls.encodePath(path)))
        assertEquals(path, FileUrls.pathOf(FileUrls.fileUrl(File(path))))

        val dirUrl = FileUrls.fileDirUrl(File("/tmp/My Dir"))
        assertTrue(dirUrl.endsWith("/"))
        assertEquals("/tmp/My Dir/", FileUrls.pathOf(dirUrl))
    }
}
