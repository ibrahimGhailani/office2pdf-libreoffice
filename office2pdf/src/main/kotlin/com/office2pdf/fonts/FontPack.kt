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

import java.io.File

/** Identity of the open-source Office-metric font pack bundled with the payload. */
object FontPack {
    const val CARLITO = "Carlito"
    const val CALADEA = "Caladea"
    const val LIBERATION_SANS = "Liberation Sans"
    const val LIBERATION_SERIF = "Liberation Serif"
    const val LIBERATION_MONO = "Liberation Mono"

    /**
     * Files required in `<payload>/user/fonts`.
     *
     * The upstream LibreOffice payload already ships all 20 Carlito / Caladea /
     * Liberation families and styles, so the AAR does not duplicate a separate
     * metric-font pack. Loaded from `resources/com/office2pdf/payload-fonts.txt`,
     * the same file the Gradle and shell payload gates read, so a payload can
     * never pass a build gate and then fail at runtime.
     */
    @JvmField
    val REQUIRED_FILES: List<String> = loadRequiredFiles()

    private fun loadRequiredFiles(): List<String> {
        val stream = FontPack::class.java.getResourceAsStream("/com/office2pdf/payload-fonts.txt")
            ?: error("payload-fonts.txt is missing from the library resources")
        return stream.bufferedReader().useLines { lines ->
            lines.map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
        }
    }

    /** Returns the required files missing from [fontDir] (`<payload>/user/fonts`). */
    fun missingFiles(fontDir: File): List<String> =
        REQUIRED_FILES.filterNot { File(fontDir, it).isFile }

    fun isComplete(fontDir: File): Boolean = missingFiles(fontDir).isEmpty()
}
