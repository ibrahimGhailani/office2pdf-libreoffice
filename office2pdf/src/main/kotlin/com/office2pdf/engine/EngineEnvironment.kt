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

import com.office2pdf.runtime.PayloadSource
import java.io.File

/**
 * The Android-framework touchpoints the engine needs, behind a seam so the whole
 * orchestration layer can be unit-tested on the JVM without Robolectric.
 */
interface EngineEnvironment {
    val filesDir: File

    /** Payload extraction target; excluded from cloud backup. */
    val noBackupFilesDir: File

    val cacheDir: File

    /** `ApplicationInfo.nativeLibraryDir`, or null when unavailable. */
    val nativeLibraryDir: String?

    /** Primary ABI (`Build.SUPPORTED_ABIS[0]`). */
    val deviceAbi: String

    val supportedAbis: List<String>

    /** Version of the library, used to version-stamp the extracted payload. */
    val libraryVersion: String

    /** True when a separate `:office2pdf_worker` process can be bound. */
    val isolatedSupported: Boolean

    /** Payload packaged in the APK's assets. */
    fun payloadSource(): PayloadSource

    /** Font directories provided by the platform (Android: `/system/fonts`). */
    fun systemFontDirs(): List<String>

    /** Temporary directory for stream/URI materialisation. */
    val tempDir: File

    /**
     * Android context used to bind the isolated worker, or null in JVM tests.
     * Only the isolated backend touches this; everything else stays framework-free.
     */
    val appContext: android.content.Context?

    /**
     * Path of the installed APK, or null off-device. LibreOffice's Android
     * bootstrap maps this file to resolve `file:///assets/...` (its component
     * manager hard-codes `/assets/program/unorc`).
     */
    val apkPath: String?

    /** AssetManager used by that bootstrap. */
    val assetManager: android.content.res.AssetManager?
}
