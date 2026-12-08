/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.api

/** Base type for every error surfaced by the library. */
open class Office2PdfException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** The document is encrypted and no password (or password provider) was supplied. */
class PasswordRequiredException(
    message: String = "The document is password protected.",
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The supplied password was rejected after [maxAttempts] attempts. */
class InvalidPasswordException(
    message: String = "The password is incorrect.",
    val maxAttempts: Int = 0,
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The bytes are not a document format LibreOfficeKit can import. */
class UnsupportedFormatException(
    message: String,
    val format: OfficeFormat = OfficeFormat.UNKNOWN,
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The document is truncated, malformed or otherwise unreadable. */
class CorruptedDocumentException(
    message: String,
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The conversion was cancelled by the caller. */
class ConversionCancelledException(
    message: String = "The conversion was cancelled.",
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The conversion exceeded [ConversionOptions.conversionTimeoutMs]. */
class ConversionTimeoutException(
    message: String,
    val timeoutMillis: Long = 0L,
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The LibreOfficeKit payload or JNI bridge is not available for this device. */
class EngineNotInstalledException(
    message: String,
    val missing: List<String> = emptyList(),
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** The requested PDF export options are contradictory or malformed. */
class InvalidPdfExportOptionsException(
    message: String,
    cause: Throwable? = null,
) : Office2PdfException(message, cause)

/** Any other conversion failure, including native engine errors. */
class ConversionException(
    message: String,
    val nativeCode: Int? = null,
    cause: Throwable? = null,
) : Office2PdfException(message, cause)
