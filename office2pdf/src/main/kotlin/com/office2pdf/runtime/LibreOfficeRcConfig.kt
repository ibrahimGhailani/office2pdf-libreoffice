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

/**
 * Rewrites LibreOffice's Android bootstrap files (`program/{sofficerc,
 * fundamentalrc, bootstraprc, unorc}`) for this installation.
 *
 * The upstream Android payload ships those files as **templates** for the
 * LibreOffice Viewer app: they contain `$APP_DATA_DIR` placeholders and hard-code
 * `file:///assets`, a path that only exists inside an APK. Feeding them to
 * `libreofficekit_hook_2` unchanged makes the component manager fail with a
 * `DeploymentException` (the process aborts), so they must be rewritten with the
 * real, absolute payload path before the engine is initialised.
 *
 * Rewriting is idempotent: the same input always produces the same output, so it
 * is safe to run on every engine open (and after an app update).
 */
object LibreOfficeRcConfig {

    /**
     * @param programDir      extracted `program/` directory (mutated in place)
     * @param baseDirUrl      `file://…` URL of the payload root (no trailing slash)
     * @param baseDirPath     filesystem path of the payload root
     * @param libraryDirUrl   `file://…/` URL of the directory holding the `.so` files
     * @param profileDirUrl   `file://…/` URL of the LibreOffice user profile
     * @return the files that were rewritten
     */
    fun patchAll(
        programDir: File,
        baseDirUrl: String,
        baseDirPath: String,
        libraryDirUrl: String,
        profileDirUrl: String,
    ): List<File> {
        if (!programDir.isDirectory) return emptyList()
        val patched = ArrayList<File>()
        programDir.listFiles { file -> file.isFile && file.name.endsWith("rc") }
            .orEmpty()
            .sortedBy { it.name }
            .forEach { file ->
                val original = file.readText()
                var rewritten = replace(original, baseDirUrl, baseDirPath, libraryDirUrl)
                if (file.name == "bootstraprc") {
                    rewritten = rewritten.replace(
                        Regex("(?m)^UserInstallation=.*$"),
                        "UserInstallation=$profileDirUrl",
                    )
                }
                if (file.name == "sofficerc") {
                    // HOME and the socket dir must be writable; the payload dir is
                    // read-mostly, the profile dir is not.
                    val home = profileDirUrl.removePrefix("file://")
                    rewritten = rewritten.replace(
                        Regex("(?m)^HOME=.*$"),
                        "HOME=$home",
                    ).replace(
                        Regex("(?m)^OSL_SOCKET_PATH=.*$"),
                        "OSL_SOCKET_PATH=$home",
                    )
                }
                if (rewritten != original) {
                    file.writeText(rewritten)
                }
                patched += file
            }
        return patched
    }

    /** Pure text transformation, exposed for tests. */
    fun replace(
        text: String,
        baseDirUrl: String,
        baseDirPath: String,
        libraryDirUrl: String,
    ): String {
        val libUrl = if (libraryDirUrl.endsWith("/")) libraryDirUrl else "$libraryDirUrl/"
        return text
            // Order matters: the most specific patterns first.
            .replace("file://\$APP_DATA_DIR/lib/", libUrl)
            .replace("file://\$APP_DATA_DIR", baseDirUrl)
            .replace("\$APP_DATA_DIR", baseDirPath)
            .replace("file:///assets", baseDirUrl)
    }
}
