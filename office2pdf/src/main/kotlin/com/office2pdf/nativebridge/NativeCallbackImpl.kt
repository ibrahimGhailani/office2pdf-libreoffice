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

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Forwards native callbacks to the engine and resolves passwords synchronously.
 *
 * The native password callback must return a value on the loading thread, so the
 * (possibly interactive) [com.office2pdf.api.PasswordProvider] is invoked from a
 * coroutine scope and this class blocks with a bounded wait. That bound is what
 * guarantees AC-4 (a provider that never answers produces
 * `PasswordRequiredException` instead of a deadlock).
 */
internal class NativeCallbackImpl(
    private val passwordResolver: PasswordResolver,
    private val onProgress: (phase: String, percent: Int) -> Unit,
    private val onNativeError: (String) -> Unit,
) : NativeCallback {

    @Volatile
    var lastErrorJson: String? = null
        private set

    @Volatile
    var lastStatusText: String? = null
        private set

    override fun onPasswordRequired(url: String, attempt: Int): String? =
        passwordResolver.resolve(url, attempt)

    override fun onStatusStart(text: String) {
        lastStatusText = text
        onProgress(text, 0)
    }

    override fun onStatusProgress(percent: Int) {
        onProgress(lastStatusText ?: "Loading", percent)
    }

    override fun onStatusFinish() {
        onProgress(lastStatusText ?: "Loading", 100)
    }

    override fun onError(json: String) {
        lastErrorJson = json
        onNativeError(json)
    }
}

/** Synchronously resolves a password for the native callback. */
internal interface PasswordResolver {
    /** @return the password, or `null` to abort. */
    fun resolve(url: String, attempt: Int): String?
}

/**
 * Applies `inputPassword` first, then the interactive provider, with a bounded
 * wait so a stuck provider cannot wedge the LibreOfficeKit loading thread.
 */
internal class DefaultPasswordResolver(
    private val inputPassword: String?,
    private val provider: (suspend (attempt: Int) -> String?)?,
    private val waitMillis: Int,
    private val launch: (suspend () -> Unit) -> Unit,
) : PasswordResolver {

    override fun resolve(url: String, attempt: Int): String? {
        // A known password is *the* document password, and LibreOfficeKit can ask
        // for it more than once during a single load (BIFF8 encrypted workbooks
        // request it once for filter detection and again for the import). Offer it
        // again on every request; the attempt cap still bounds a wrong password.
        if (!inputPassword.isNullOrEmpty() && (attempt == 1 || provider == null)) {
            return inputPassword
        }
        val provider = provider ?: return null

        val future = CompletableFuture<String?>()
        launch {
            try {
                future.complete(provider(attempt))
            } catch (error: Throwable) {
                future.completeExceptionally(error)
            }
        }
        return try {
            future.get(waitMillis.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
