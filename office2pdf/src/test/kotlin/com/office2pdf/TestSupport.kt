/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf

import com.office2pdf.fixtures.FixtureWriter
import com.office2pdf.fixtures.MiniContainers
import java.io.File
import java.nio.file.Files

/**
 * Deterministic, generated test corpus shared by the JVM specs.
 *
 * Documents are authored by Apache POI (a completely independent
 * implementation) so they are a trustworthy oracle for the byte-level probes.
 * Nothing here is committed; everything lands in the system temp directory.
 */
object TestSupport {
    private const val PASSWORD = FixtureWriter.PASSWORD

    val fixtures: Map<String, File> by lazy {
        System.setProperty("java.awt.headless", "true")
        val dir = Files.createTempDirectory("office2pdf-fixtures").toFile()
        dir.deleteOnExit()
        FixtureWriter.writeAll(dir)
    }

    val mini: Map<String, ByteArray> by lazy { MiniContainers.all() }

    fun bytes(name: String): ByteArray = fixtures.getValue(name).readBytes()

    fun file(name: String): File = fixtures.getValue(name)

    fun miniBytes(name: String): ByteArray = mini.getValue(name)

    fun tempDir(prefix: String = "office2pdf-test"): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    fun password(): String = PASSWORD
}
