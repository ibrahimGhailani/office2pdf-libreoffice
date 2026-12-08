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

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionTimeoutException
import com.office2pdf.engine.AndroidEngineEnvironment
import com.office2pdf.engine.BackendJob
import com.office2pdf.engine.InProcessEngine
import com.office2pdf.engine.LibreOfficeLibrary
import com.office2pdf.internal.FileUrls
import com.office2pdf.nativebridge.LokResult
import com.office2pdf.nativebridge.PasswordResolver
import com.office2pdf.pdf.PdfProbe
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Entry point for `ExecutionMode.ISOLATED`: runs LibreOfficeKit in
 * `android:process=":office2pdf_worker"` so a native crash, OOM or a hang can
 * never take down the host application.
 */
class ConversionWorkerService : Service() {

    private lateinit var environment: AndroidEngineEnvironment

    private val jobs = ConcurrentHashMap<String, WorkerJob>()

    @Volatile
    private var engine: InProcessEngine? = null

    private val binder = object : IOfficeConversion.Stub() {
        override fun convert(request: ConversionRequest, callback: IPdfConversionCallback?) {
            if (callback == null) return
            runJob(request, callback)
        }

        override fun providePassword(jobId: String?, password: String?) {
            jobs[jobId]?.deliverPassword(password)
        }

        override fun cancel(jobId: String?) {
            // Killing the worker is the only reliable way to stop native code.
            jobs[jobId]?.cancel()
            jobs.remove(jobId)
            Process.killProcess(Process.myPid())
        }

        override fun ping() = Unit
    }

    override fun onCreate() {
        super.onCreate()
        environment = AndroidEngineEnvironment(this)
        // A previous worker may have been SIGKILLed by the watchdog mid-job, so its
        // scratch directory never hit the `finally` cleanup. Sweep on startup.
        sweepStaleJobs()
    }

    private fun sweepStaleJobs() {
        val root = File(environment.cacheDir, "office2pdf-worker")
        root.listFiles().orEmpty().forEach { stale ->
            com.office2pdf.runtime.RuntimeAssetManager.deleteRecursively(stale)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        engine?.close()
        engine = null
        super.onDestroy()
    }

    private fun runJob(request: ConversionRequest, callback: IPdfConversionCallback) {
        val job = WorkerJob(request, callback)
        jobs[request.jobId] = job
        job.watchdog.start()
        WORKER.execute {
            try {
                val outcome = job.execute()
                job.watchdog.cancel()
                if (outcome.code == LokResult.OK) {
                    callback.onSuccess(request.jobId, outcome.pageCount, outcome.bytesWritten)
                } else {
                    callback.onFailure(request.jobId, outcome.code.code, outcome.message)
                }
            } catch (cancelled: ConversionCancelledException) {
                job.watchdog.cancel()
                callback.onFailure(request.jobId, LokResult.CANCELLED.code, cancelled.message.orEmpty())
            } catch (timeout: ConversionTimeoutException) {
                Process.killProcess(Process.myPid())
            } catch (error: Throwable) {
                job.watchdog.cancel()
                callback.onFailure(
                    request.jobId,
                    LokResult.OTHER.code,
                    error.message ?: error.javaClass.name,
                )
            } finally {
                jobs.remove(request.jobId)
            }
        }
    }

    private inner class WorkerJob(
        private val request: ConversionRequest,
        private val callback: IPdfConversionCallback,
    ) {
        val watchdog = WorkerWatchdog(request.timeoutMs)

        private val pendingPassword = AtomicReference<CompletableFuture<String?>?>(null)

        fun deliverPassword(password: String?) {
            pendingPassword.getAndSet(null)?.complete(password)
        }

        fun cancel() {
            watchdog.cancel()
            deliverPassword(null)
        }

        fun execute(): WorkerOutcome {
            val jobDir = File(environment.cacheDir, "office2pdf-worker/${request.jobId}")
            com.office2pdf.runtime.RuntimeAssetManager.deleteRecursively(jobDir)
            jobDir.mkdirs()
            val inputFile = File(jobDir, "input.bin")
            val outputFile = File(jobDir, "output.pdf")
            try {
                copyIn(request.input, inputFile, request.maxInputBytes)
                if (inputFile.length() > request.maxInputBytes) {
                    return WorkerOutcome(
                        LokResult.OTHER,
                        "Input is above maxInputBytes=${request.maxInputBytes}",
                    )
                }

                val engine = obtainEngine()
                engine.open(request.extraFontDirs.map(::File))

                val resolver = object : PasswordResolver {
                    override fun resolve(url: String, attempt: Int): String? {
                        val future = CompletableFuture<String?>()
                        pendingPassword.set(future)
                        callback.onPasswordRequired(request.jobId, url, attempt)
                        return try {
                            future.get(request.passwordWaitMs.toLong(), TimeUnit.MILLISECONDS)
                        } catch (_: Exception) {
                            null
                        } finally {
                            pendingPassword.compareAndSet(future, null)
                        }
                    }
                }

                val outcome = engine.convert(
                    BackendJob(
                        jobId = request.jobId,
                        inputUrl = FileUrls.fileUrl(inputFile),
                        outputUrl = FileUrls.fileUrl(outputFile),
                        loadOptions = request.loadOptions,
                        filterDataJson = request.filterDataJson,
                        passwordResolver = resolver,
                        onNativeProgress = { text, percent ->
                            callback.onProgress(
                                request.jobId,
                                if (text.contains("export", ignoreCase = true)) "EXPORTING" else "LOADING",
                                percent,
                            )
                        },
                        passwordWaitMs = request.passwordWaitMs,
                        maxPasswordAttempts = request.maxPasswordAttempts,
                        timeoutMillis = request.timeoutMs,
                    ),
                )
                if (outcome.code != LokResult.OK) {
                    return WorkerOutcome(outcome.code, outcome.nativeError)
                }
                val info = PdfProbe.inspect(outputFile)
                copyOut(outputFile, request.output)
                return WorkerOutcome(LokResult.OK, "", info.pageCount, outputFile.length())
            } finally {
                if (!inputFile.delete()) inputFile.deleteOnExit()
                outputFile.delete()
                jobDir.delete()
            }
        }

        private fun obtainEngine(): InProcessEngine {
            engine?.let { return it }
            synchronized(this@ConversionWorkerService) {
                engine?.let { return it }
                val created = InProcessEngine(
                    environment = environment,
                    payloadDir = File(request.installPath),
                    library = LibreOfficeLibrary(request.libraryName),
                )
                engine = created
                return created
            }
        }
    }

    private fun copyIn(source: ParcelFileDescriptor, destination: File, maxBytes: Long) {
        ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        throw IllegalArgumentException("Input exceeds maxInputBytes=$maxBytes")
                    }
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    private fun copyOut(source: File, destination: ParcelFileDescriptor) {
        ParcelFileDescriptor.AutoCloseOutputStream(destination).use { output ->
            source.inputStream().use { input -> input.copyTo(output) }
            output.flush()
        }
    }

    private data class WorkerOutcome(
        val code: LokResult,
        val message: String,
        val pageCount: Int = 0,
        val bytesWritten: Long = 0,
    )

    private companion object {
        val WORKER = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "office2pdf-worker").apply { isDaemon = true }
        }
    }
}
