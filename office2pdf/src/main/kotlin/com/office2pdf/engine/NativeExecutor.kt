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

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Single-threaded executor that serializes every native LibreOfficeKit call.
 *
 * LibreOfficeKit is a process-global, non-reentrant singleton: concurrent
 * conversions must queue here rather than race inside the engine. Also used to
 * keep the blocking password callback off the caller's dispatcher.
 */
internal class NativeExecutor(
    name: String = "office2pdf-native",
) : AutoCloseable {
    private val threadFactory = ThreadFactory { runnable ->
        Thread(runnable, name).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor(threadFactory)

    fun <T> submit(task: Callable<T>): Future<T> = executor.submit(task)

    fun <T> submit(block: () -> T): Future<T> = executor.submit(Callable { block() })

    /** Waits for queued work to finish; used by tests and `warmUp`. */
    fun awaitIdle(timeoutMillis: Long = 5_000L) {
        val future = submit { true }
        runCatching { future.get(timeoutMillis, TimeUnit.MILLISECONDS) }
    }

    override fun close() {
        executor.shutdownNow()
    }
}

/** Cooperative cancellation shared between the API surface and the engine. */
internal class CancellationToken {
    @Volatile
    var isCancelled: Boolean = false
        private set

    @Volatile
    var onCancel: (() -> Unit)? = null

    fun cancel() {
        if (isCancelled) return
        isCancelled = true
        val hook = onCancel
        onCancel = null
        hook?.invoke()
    }

    fun throwIfCancelled() {
        if (isCancelled) {
            throw com.office2pdf.api.ConversionCancelledException()
        }
    }
}
