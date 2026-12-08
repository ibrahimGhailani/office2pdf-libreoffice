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

import com.office2pdf.internal.FileUrls
import org.junit.Assert.assertNotNull
import java.io.File
import java.nio.file.Files

/**
 * Loads the host builds of `liboffice2pdf_jni.dylib` + `libmock_lok.dylib` and
 * provides small helpers around the raw JNI surface.
 */
internal object HostJniSupport {

    private val loadLock = Any()
    private var loaded = false

    val suffix: String
        get() = if ((System.getProperty("os.name") ?: "").lowercase().contains("mac")) "dylib" else "so"

    val dir: File
        get() = File(
            System.getProperty("office2pdf.hostJniDir")
                ?: error("office2pdf.hostJniDir system property is not set"),
        )

    fun ensureLoaded() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            val mock = File(dir, "libmock_lok.$suffix")
            val bridge = File(dir, "liboffice2pdf_jni.$suffix")
            assertNotNull("mock library missing at $mock", mock.takeIf { it.isFile })
            assertNotNull("bridge library missing at $bridge", bridge.takeIf { it.isFile })
            System.load(mock.absolutePath)
            System.load(bridge.absolutePath)
            loaded = true
        }
    }

    fun jobDir(prefix: String = "office2pdf-jni"): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    fun installDir(jobDir: File): File = File(jobDir, "install").apply { mkdirs() }

    fun open(
        jobDir: File,
        callback: NativeCallback,
        library: String = "mock_lok",
    ): Long = LokJni.nativeOpen(
        library,
        installDir(jobDir).absolutePath,
        FileUrls.fileUrl(File(jobDir, "profile")),
        arrayOf("SAL_USE_VCLPLUGIN=svp"),
        callback,
    )

    /** `mock-calls.json` sits next to the produced PDF. */
    fun callLog(output: File): String =
        File(output.parentFile, "mock-calls.json").readText()

    fun calls(output: File): List<String> {
        val body = Regex("\"calls\":\\[(.*?)]").find(callLog(output))?.groupValues?.get(1).orEmpty()
        if (body.isBlank()) return emptyList()
        return body.split(",").map { it.trim().removeSurrounding("\"") }
    }

    fun maxConcurrency(output: File): Int =
        Regex("\"maxConcurrency\":(\\d+)").find(callLog(output))?.groupValues?.get(1)?.toInt() ?: -1
}

/** Collects every callback the bridge delivers, on the native thread. */
internal class RecordingCallback(var password: String? = null) : NativeCallback {
    /** Optional dynamic answer; wins over [password] when set. */
    var passwordForAttempt: ((Int) -> String?)? = null

    val events = java.util.Collections.synchronizedList(mutableListOf<String>())
    val passwords = java.util.Collections.synchronizedList(mutableListOf<String?>())
    val percents = java.util.Collections.synchronizedList(mutableListOf<Int>())
    val errors = java.util.Collections.synchronizedList(mutableListOf<String>())

    override fun onPasswordRequired(url: String, attempt: Int): String? {
        val answer = passwordForAttempt?.invoke(attempt) ?: password
        events += "password:$attempt"
        passwords += answer
        return answer
    }

    override fun onStatusStart(text: String) {
        events += "start:$text"
    }

    override fun onStatusProgress(percent: Int) {
        percents += percent
    }

    override fun onStatusFinish() {
        events += "finish"
    }

    override fun onError(json: String) {
        errors += json
    }
}
