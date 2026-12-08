/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.isolated

import android.os.Process

/**
 * Hard timeout for a worker conversion.
 *
 * The only reliable way to stop a LibreOfficeKit call that is stuck inside
 * `saveAs` is to kill the process that owns it, so the watchdog terminates
 * `:office2pdf_worker` (never the host app). The host observes binder death and
 * maps it to `ConversionTimeoutException`.
 */
internal class WorkerWatchdog(private val timeoutMs: Long) {
    @Volatile
    private var armed = true

    private val thread = Thread({
        try {
            Thread.sleep(timeoutMs)
        } catch (_: InterruptedException) {
            return@Thread
        }
        if (armed) {
            Process.killProcess(Process.myPid())
        }
    }, "office2pdf-watchdog").apply { isDaemon = true }

    fun start() {
        thread.start()
    }

    fun cancel() {
        armed = false
        thread.interrupt()
    }
}
