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

import com.office2pdf.api.EngineNotInstalledException
import com.office2pdf.internal.LibraryInfo
import java.io.File

/**
 * Identity of the native library that provides the LibreOfficeKit C ABI.
 *
 * Injectable so tests can swap in `libmock_lok` (a differently named library),
 * which also proves the bridge resolves `libreofficekit_hook_2` at runtime via
 * `dlopen`/`dlsym` and has no link-time dependency on the payload.
 */
data class LibreOfficeLibrary(
    val loadName: String,
    val explicitPath: String? = null,
) {
    companion object {
        const val PAYLOAD_SONAME: String = "lo-native-code"
        const val BRIDGE_SONAME: String = "office2pdf_jni"

        @JvmStatic
        fun payload(): LibreOfficeLibrary = LibreOfficeLibrary(PAYLOAD_SONAME)

        @JvmStatic
        fun mock(): LibreOfficeLibrary = LibreOfficeLibrary("mock_lok")
    }
}

/** Loads the payload `.so` and then the JNI bridge `.so`, exactly once. */
internal class EngineLoader(
    private val library: LibreOfficeLibrary = LibreOfficeLibrary.payload(),
    private val loadPayload: Boolean = true,
    private val loadBridge: Boolean = true,
) {
    @Volatile
    private var payloadLoaded = false

    @Volatile
    private var bridgeLoaded = false

    @Volatile
    private var loadError: Throwable? = null

    fun ensureLoaded(environment: EngineEnvironment) {
        if (payloadLoaded && (bridgeLoaded || !loadBridge)) return
        loadError?.let { throw it }
        synchronized(this) {
            if (payloadLoaded && (bridgeLoaded || !loadBridge)) return
            try {
                if (loadPayload && !payloadLoaded) {
                    loadNative(library, environment)
                    payloadLoaded = true
                }
                if (loadBridge && !bridgeLoaded) {
                    loadLibrary(LibreOfficeLibrary.BRIDGE_SONAME)
                    bridgeLoaded = true
                }
            } catch (error: Throwable) {
                val wrapped = wrap(error, environment)
                loadError = wrapped
                throw wrapped
            }
        }
    }

    /**
     * True when the payload library can actually be loaded for this ABI.
     *
     * Deliberately *not* a file-existence check: with `extractNativeLibs=false`
     * (the modern AGP default) the libraries are memory-mapped straight out of
     * the APK and there is no `liblo-native-code.so` on disk in
     * `ApplicationInfo.nativeLibraryDir`. Attempting the load is the only
     * reliable presence test, and it is a no-op after the first success.
     */
    fun payloadPresent(environment: EngineEnvironment): Boolean = try {
        ensureLoaded(environment)
        true
    } catch (_: Throwable) {
        false
    }

    private fun loadNative(library: LibreOfficeLibrary, environment: EngineEnvironment) {
        val explicit = library.explicitPath
        if (explicit != null) {
            System.load(File(explicit).absolutePath)
            return
        }
        val dir = environment.nativeLibraryDir
        if (dir != null) {
            val candidate = File(dir, "lib${library.loadName}.so")
            if (candidate.isFile) {
                System.load(candidate.absolutePath)
                return
            }
        }
        loadLibrary(library.loadName)
    }

    private fun loadLibrary(name: String) {
        System.loadLibrary(name)
    }

    private fun wrap(error: Throwable, environment: EngineEnvironment): EngineNotInstalledException {
        val nativeDir = environment.nativeLibraryDir
        val missing = buildList {
            if (nativeDir == null) {
                add("nativeLibraryDir")
            } else {
                add("lib${library.loadName}.so")
            }
        }
        val message = buildString {
            append("LibreOfficeKit payload is not available for ")
            append(environment.deviceAbi)
            append(". Missing: ")
            append(missing.joinToString(", "))
            append(" in ")
            append(nativeDir ?: "<unknown nativeLibraryDir>")
            append(". Install it with ")
            append("`native/scripts/fetch-payload.sh && native/scripts/install-payload.sh --abi ")
            append(environment.deviceAbi)
            append("` and rebuild, or ship it through Play Feature Delivery. ")
            append("Library version ")
            append(LibraryInfo.VERSION)
            append(". Underlying error: ")
            append(error.message)
        }
        return EngineNotInstalledException(message, missing, error)
    }
}
