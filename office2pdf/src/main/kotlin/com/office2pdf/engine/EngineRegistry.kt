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

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide cache of [InProcessEngine]s keyed by payload directory.
 *
 * LibreOfficeKit is a process-global singleton, so exactly one engine instance
 * (and therefore one native handle) may exist per payload directory. Reusing it
 * across conversions is also what makes `warmUp()` meaningful.
 */
internal object EngineRegistry {
    private val engines = ConcurrentHashMap<String, InProcessEngine>()

    fun obtain(
        environment: EngineEnvironment,
        payloadDir: File,
        library: LibreOfficeLibrary = LibreOfficeLibrary.payload(),
    ): InProcessEngine {
        val key = payloadDir.absolutePath + "|" + library.loadName
        return engines.computeIfAbsent(key) {
            InProcessEngine(environment, payloadDir, library)
        }
    }

    fun peek(environment: EngineEnvironment, payloadDir: File): InProcessEngine? =
        engines[payloadDir.absolutePath + "|" + LibreOfficeLibrary.PAYLOAD_SONAME]

    fun closeAll() {
        engines.values.forEach { runCatching { it.close() } }
        engines.clear()
    }
}
