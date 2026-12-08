/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.fixtures

import java.io.File

/**
 * `./gradlew :fixtures:exportFixtures` entry point.
 *
 * Usage: `ExportTask <outputDir> [--copy <dir>]...`
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("usage: ExportTask <outputDir> [--copy <dir>]...")
        kotlin.system.exitProcess(2)
    }
    val outputDir = File(args[0])
    val copies = args.toList().windowed(2).filter { it[0] == "--copy" }.map { File(it[1]) }

    val documents = FixtureWriter.writeAll(outputDir)
    val mini = MiniContainers.all()

    mini.forEach { (name, bytes) ->
        val file = File(outputDir, name)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    copies.forEach { copy ->
        copy.mkdirs()
        documents.forEach { (name, file) -> file.copyTo(File(copy, name), overwrite = true) }
        mini.forEach { (name, bytes) ->
            val target = File(copy, name)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
    }

    println(
        "office2pdf fixtures: ${documents.size} documents + ${mini.size} mini containers -> " +
            outputDir.absolutePath,
    )
}
