/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.nativebridge

/**
 * Callbacks LibreOfficeKit invokes while loading/exporting.
 *
 * Every method is called on a native thread (the bridge attaches it to the JVM)
 * and must return promptly. `onPasswordRequired` is called on the thread that is
 * inside `documentLoadWithOptions`, which LibreOfficeKit blocks until the
 * password is answered or aborted (`null`).
 */
interface NativeCallback {
    /** @return the password, or `null` to abort the load. */
    fun onPasswordRequired(url: String, attempt: Int): String?

    fun onStatusStart(text: String)

    /** 0..100 as reported by LOK's status indicator. */
    fun onStatusProgress(percent: Int)

    fun onStatusFinish()

    /** Raw `LOK_CALLBACK_ERROR` JSON payload. */
    fun onError(json: String)
}

/** JNI declarations; all of these are kept by `consumer-rules.pro`. */
internal object LokJni {
    /**
     * Runs LibreOffice's Android asset bootstrap. Must be called after the
     * payload `.so` is loaded and before [nativeOpen].
     */
    external fun nativeBootstrap(
        library: String,
        dataDir: String,
        cacheDir: String,
        apkPath: String,
        assets: android.content.res.AssetManager,
    ): Boolean

    /** 0 = failure. The handle is opaque to Kotlin. */
    external fun nativeOpen(
        library: String,
        installPath: String,
        userProfilePath: String,
        environment: Array<String>,
        callback: NativeCallback,
    ): Long

    /** Returns a [LokResult] code. Call [nativeError] for the native message. */
    external fun nativeConvert(
        handle: Long,
        inputUrl: String,
        outputUrl: String,
        loadOptions: String,
        filterDataJson: String,
        passwordWaitMs: Int,
        maxPasswordAttempts: Int,
    ): Int

    external fun nativeCancel(handle: Long)

    external fun nativeError(handle: Long): String

    external fun nativeVersion(handle: Long): String

    external fun nativeClose(handle: Long)
}
