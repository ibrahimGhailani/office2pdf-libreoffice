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

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import com.office2pdf.fonts.FontConfigGenerator
import com.office2pdf.internal.LibraryInfo
import com.office2pdf.runtime.PayloadSource
import java.io.File

/** [EngineEnvironment] backed by an Android [Context]. */
class AndroidEngineEnvironment(
    context: Context,
    override val libraryVersion: String = LibraryInfo.VERSION,
) : EngineEnvironment {

    private val app: Context = context.applicationContext ?: context

    override val appContext: Context get() = app

    override val filesDir: File get() = app.filesDir

    /** Payload lives here so the ~18 MB of data assets stay out of cloud backup. */
    override val noBackupFilesDir: File get() = app.noBackupFilesDir

    override val cacheDir: File get() = app.cacheDir
    override val tempDir: File get() = File(app.cacheDir, "office2pdf")

    override val nativeLibraryDir: String?
        get() = app.applicationInfo?.nativeLibraryDir

    override val deviceAbi: String
        get() = Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown"

    override val supportedAbis: List<String>
        get() = Build.SUPPORTED_ABIS?.toList().orEmpty()

    override val isolatedSupported: Boolean get() = true

    override val apkPath: String? get() = app.packageResourcePath

    override val assetManager: android.content.res.AssetManager get() = app.assets

    override fun payloadSource(): PayloadSource = AssetPayloadSource(app.assets)

    override fun systemFontDirs(): List<String> = FontConfigGenerator.DEFAULT_SYSTEM_FONT_DIRS

    /** True when the APK stores native libraries compressed (modern default). */
    fun usesCompressedNativeLibs(): Boolean {
        val info: ApplicationInfo = app.applicationInfo ?: return false
        return info.flags and ApplicationInfo.FLAG_EXTRACT_NATIVE_LIBS == 0
    }
}
