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

import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionTimeoutException
import com.office2pdf.api.EngineNotInstalledException
import com.office2pdf.fonts.FontConfigGenerator
import com.office2pdf.internal.FileUrls
import com.office2pdf.runtime.LibreOfficeRcConfig
import com.office2pdf.nativebridge.LokJni
import com.office2pdf.nativebridge.LokResult
import com.office2pdf.nativebridge.NativeCallback
import com.office2pdf.nativebridge.NativeCallbackImpl
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * In-process backend: every LibreOfficeKit call goes through one dedicated
 * thread, which is the only way to use a non-reentrant, process-global engine
 * safely. A native crash here takes the host process down — that is what
 * [IsolatedEngine] exists for.
 */
internal class InProcessEngine(
    private val environment: EngineEnvironment,
    private val payloadDir: File,
    private val library: LibreOfficeLibrary = LibreOfficeLibrary.payload(),
    private val loader: EngineLoader = EngineLoader(library),
) : ConversionBackend {

    private val executor = NativeExecutor()

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var versionText: String = ""

    @Volatile
    private var activeCallback: NativeCallbackImpl? = null

    @Volatile
    private var fontSignature: String = ""

    @Volatile
    private var bootstrapped: Boolean = false

    override val engineVersion: String get() = versionText

    private val dispatcher = object : NativeCallback {
        override fun onPasswordRequired(url: String, attempt: Int): String? =
            activeCallback?.onPasswordRequired(url, attempt)

        override fun onStatusStart(text: String) {
            activeCallback?.onStatusStart(text)
        }

        override fun onStatusProgress(percent: Int) {
            activeCallback?.onStatusProgress(percent)
        }

        override fun onStatusFinish() {
            activeCallback?.onStatusFinish()
        }

        override fun onError(json: String) {
            activeCallback?.onError(json)
        }
    }

    fun isOpen(): Boolean = handle != 0L

    /** Opens the engine (idempotent). Extra font directories force a reopen. */
    fun open(extraFontDirs: List<File>) {
        val signature = extraFontDirs.joinToString("|") { it.absolutePath }
        synchronized(this) {
            // The generated config must live OUTSIDE the manifest-verified payload
            // files: writing it to <payload>/etc/fonts/fonts.conf made
            // RuntimeAssetManager.prepare() fail its size/sha256 check and
            // re-extract the whole ~18 MB tree on the next conversion. It is
            // rewritten on every open() so a changed extraFontDirs list (or a
            // reused handle) can never leave a stale alias set behind.
            // FONTCONFIG_FILE is set by LokEngine::open() *after* nativeBootstrap,
            // so this path wins over the bootstrap's own <dataDir>/etc/fonts
            // default.
            val fontConfig = File(payloadDir, "fonts.conf")
            writeFontConfig(fontConfig, extraFontDirs)

            if (handle != 0L && signature == fontSignature) return
            if (handle != 0L) closeInternal()
            fontSignature = signature

            loader.ensureLoaded(environment)

            // LibreOffice's bootstrap resolves LO_LIB_DIR/$APP_DATA_DIR/lib for the
            // module loader. With the APK-asset model the libraries live in
            // nativeLibraryDir, so mirror them (symlinks, no copies).
            mirrorLibraries(payloadDir, environment.nativeLibraryDir)

            val profileDir = File(environment.noBackupFilesDir, "office2pdf/profile")
            profileDir.mkdirs()
            environment.cacheDir.mkdirs()
            File(payloadDir, "cache").mkdirs()

            // LibreOfficeKit's hook expects the *program* directory: it derives
            // BRAND_BASE_DIR as "<that url>/.." and looks for program/ + share/
            // next to it. Passing the install root makes LO resolve the wrong
            // base dir and abort with a DeploymentException.
            val programDir = File(payloadDir, "program")
            if (!programDir.isDirectory) {
                throw EngineNotInstalledException(
                    "The payload at ${payloadDir.absolutePath} has no program/ directory. " +
                        "Run native/scripts/install-payload.sh.",
                )
            }

            val apkPath = environment.apkPath
            val assets = environment.assetManager
            if (apkPath != null && assets != null) {
                // Android payload model: LibreOffice reads program/ and share/
                // straight out of the APK assets (it hard-codes
                // file:///assets/program/unorc), so the APK must be mapped and
                // APP_DATA_DIR pointed at our extracted directory first.
                if (!bootstrapped) {
                    val ready = LokJni.nativeBootstrap(
                        library.loadName,
                        payloadDir.absolutePath,
                        environment.cacheDir.absolutePath,
                        apkPath,
                        assets,
                    )
                    if (!ready) {
                        throw EngineNotInstalledException(
                            "LibreOfficeKit could not map the APK assets. Ensure " +
                                "assets/program and assets/share are packaged and not " +
                                "compressed (androidResources { noCompress += ... }).",
                        )
                    }
                    bootstrapped = true
                }
            } else {
                // Host/JVM or a self-built payload whose rc files carry absolute
                // paths: rewrite them for this installation.
                val libraryDirUrl = environment.nativeLibraryDir
                    ?.let { FileUrls.fileDirUrl(File(it)) }
                    ?: FileUrls.fileDirUrl(File(payloadDir, "lib"))
                LibreOfficeRcConfig.patchAll(
                    programDir = programDir,
                    baseDirUrl = FileUrls.fileUrl(payloadDir),
                    baseDirPath = payloadDir.absolutePath,
                    libraryDirUrl = libraryDirUrl,
                    profileDirUrl = FileUrls.fileDirUrl(profileDir),
                )
            }

            val env = arrayOf(
                "SAL_USE_VCLPLUGIN=svp",
                "FONTCONFIG_FILE=${fontConfig.absolutePath}",
                "FONTCONFIG_PATH=${File(payloadDir, "etc/fonts").absolutePath}",
                "HOME=${profileDir.absolutePath}",
                "TMPDIR=${environment.cacheDir.absolutePath}",
            )

            // With the APK-asset bootstrap, LibreOffice must keep the
            // BRAND_BASE_DIR=file:///assets value from program/fundamentalrc, so
            // the profile URL is deliberately empty (upstream
            // LibreOfficeKit.initializeNative does the same: it calls the 1-arg
            // libreofficekit_hook). LibreOffice then uses bootstraprc's
            // UserInstallation=file://$APP_DATA_DIR.
            val profileUrl = if (apkPath != null && assets != null) {
                ""
            } else {
                FileUrls.fileDirUrl(profileDir)
            }
            val newHandle = LokJni.nativeOpen(
                library.loadName,
                programDir.absolutePath,
                profileUrl,
                env,
                dispatcher,
            )
            if (newHandle == 0L) {
                val detail = runCatching { LokJni.nativeError(0L) }.getOrDefault("")
                throw EngineNotInstalledException(
                    "LibreOfficeKit failed to initialise from ${payloadDir.absolutePath}" +
                        if (detail.isNotEmpty()) ": $detail" else "",
                )
            }
            handle = newHandle
            versionText = runCatching { LokJni.nativeVersion(handle) }.getOrDefault("")
        }
    }

    override fun convert(job: BackendJob): BackendOutcome {
        if (handle == 0L) {
            throw EngineNotInstalledException("The engine was not opened before convert()")
        }
        val callback = NativeCallbackImpl(
            passwordResolver = job.passwordResolver,
            onProgress = job.onNativeProgress,
            onNativeError = { },
        )
        try {
            // The callback is installed on the executor thread so queued jobs can
            // never observe each other's password resolver or progress sink.
            val future = executor.submit {
                activeCallback = callback
                try {
                    LokJni.nativeConvert(
                        handle,
                        job.inputUrl,
                        job.outputUrl,
                        job.loadOptions,
                        job.filterDataJson,
                        job.passwordWaitMs,
                        job.maxPasswordAttempts,
                    )
                } finally {
                    activeCallback = null
                }
            }
            val code = try {
                future.get(job.timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                future.cancel(true)
                runCatching { LokJni.nativeCancel(handle) }
                throw ConversionTimeoutException(
                    "The conversion exceeded ${job.timeoutMillis} ms inside the host process. " +
                        "LibreOfficeKit cannot be interrupted in-process; use ExecutionMode.ISOLATED " +
                        "for hard timeouts.",
                    job.timeoutMillis,
                )
            } catch (error: ExecutionException) {
                val cause = error.cause ?: error
                if (cause is ConversionCancelledException) throw cause
                throw com.office2pdf.api.ConversionException(
                    "Native conversion failed: ${cause.message}",
                    cause = cause,
                )
            }
            val nativeError = if (code == 0) "" else runCatching { LokJni.nativeError(handle) }.getOrDefault("")
            return BackendOutcome(LokResult.fromCode(code), nativeError)
        } finally {
            activeCallback = null
        }
    }

    private fun writeFontConfig(fontConfig: File, extraFontDirs: List<File>) {
        fontConfig.writeText(
            FontConfigGenerator.generate(
                payloadFontsDir = null,
                payloadUserFontsDir = File(payloadDir, "user/fonts"),
                extraFontDirs = extraFontDirs,
                systemFontDirs = environment.systemFontDirs(),
                cacheDir = File(payloadDir, "fc-cache"),
            ),
        )
    }

    private fun mirrorLibraries(payloadDir: File, nativeLibraryDir: String?) {
        val libDir = File(payloadDir, "lib")
        if (!libDir.isDirectory) libDir.mkdirs()
        val source = nativeLibraryDir?.let(::File) ?: return
        val libraries = source.listFiles { file -> file.isFile && file.name.endsWith(".so") }.orEmpty()
        libraries.forEach { library ->
            val link = File(libDir, library.name)
            if (link.exists()) return@forEach
            runCatching { android.system.Os.symlink(library.absolutePath, link.absolutePath) }
        }
    }

    /** Signals the engine to stop at the next phase boundary (best effort in-process). */
    fun cancel() {
        val current = handle
        if (current != 0L) runCatching { LokJni.nativeCancel(current) }
    }

    private fun closeInternal() {
        val current = handle
        handle = 0L
        activeCallback = null
        if (current != 0L) runCatching { LokJni.nativeClose(current) }
    }

    override fun close() {
        synchronized(this) { closeInternal() }
        executor.close()
    }
}
