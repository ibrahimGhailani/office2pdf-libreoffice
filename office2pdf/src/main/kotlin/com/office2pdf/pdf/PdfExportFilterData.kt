/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.pdf

import com.office2pdf.api.InvalidPdfExportOptionsException
import com.office2pdf.api.PdfExportOptions
import com.office2pdf.api.PdfPermissions
import com.office2pdf.api.PdfVersion

/**
 * Serialises [PdfExportOptions] into the filter-options JSON LibreOfficeKit
 * consumes.
 *
 * The string is forwarded by `document_saveAs` as the `FilterOptions` property and
 * parsed by `comphelper::JsonToPropertyValues`, which expects a **top-level**
 * object whose values are `{"type":…,"value":…}` pairs:
 *
 * ```json
 * {"EncryptFile":{"type":"boolean","value":"true"},
 *  "DocumentOpenPassword":{"type":"string","value":"reader"},
 *  "Quality":{"type":"long","value":"85"}}
 * ```
 *
 * A `{"FilterData":…}` wrapper (or bare `true`/`85` scalars) is silently dropped
 * by LibreOffice, which is why the wrapper was removed: every option would
 * otherwise be a no-op against the real engine.
 *
 * Keys are emitted in a stable (alphabetical) order so the output is
 * byte-reproducible, which also makes the native boundary testable with an exact
 * string comparison. The key names come from `filter/source/pdf/pdfexport.cxx`.
 */
object PdfExportFilterData {
    private val PAGE_RANGE = Regex("^[0-9,\\-\\s]+$")

    /** Validates the option graph; throws [InvalidPdfExportOptionsException]. */
    fun validate(options: PdfExportOptions) {
        options.pageRange?.let {
            if (!PAGE_RANGE.matches(it) || it.none(Char::isDigit)) {
                throw InvalidPdfExportOptionsException(
                    "pageRange must contain only digits, '-', ',' and spaces (got \"$it\")",
                )
            }
        }
        options.jpegQuality?.let {
            if (it !in 1..100) {
                throw InvalidPdfExportOptionsException("jpegQuality must be in 1..100 (got $it)")
            }
        }
        options.maxImageResolutionDpi?.let {
            if (it !in 1..2400) {
                throw InvalidPdfExportOptionsException(
                    "maxImageResolutionDpi must be in 1..2400 (got $it)",
                )
            }
        }
        if (options.pdfVersion.isPdfA) {
            if (!options.userPassword.isNullOrEmpty() || !options.ownerPassword.isNullOrEmpty() ||
                options.permissions.restrictsAnything
            ) {
                throw InvalidPdfExportOptionsException(
                    "PDF/A (${options.pdfVersion}) cannot be combined with encryption or " +
                        "permission restrictions: LibreOffice silently disables encryption.",
                )
            }
        }
        if (options.permissions.restrictsAnything && options.ownerPassword.isNullOrEmpty()) {
            throw InvalidPdfExportOptionsException(
                "An ownerPassword is required when PDF permissions are restricted.",
            )
        }
    }

    /** The complete `saveAs` filter-options argument; `{}` when nothing is configured. */
    fun build(options: PdfExportOptions): String {
        validate(options)
        // Sorted by key so the JSON is deterministic.
        val entries = sortedMapOf<String, String>()
        val pdfA = options.pdfVersion.isPdfA

        if (options.encryptsOutput) {
            // Only emit an open password when one was actually set: an owner-only
            // export must open without a password prompt.
            options.userPassword?.let { entries["DocumentOpenPassword"] = string(it) }
            entries["EnableCopyingOfContent"] = boolean(options.permissions.copyContent)
            entries["EnableTextAccessForAccessibilityTools"] =
                boolean(options.permissions.extractForAccessibility)
            entries["EncryptFile"] = boolean(true)
            entries["PermissionPassword"] =
                string(options.ownerPassword ?: options.userPassword.orEmpty())
            entries["Printing"] = long(options.permissions.print.loValue)
            entries["Changes"] = long(changesLadder(options.permissions))
            // pdfexport.cxx only applies Printing/Changes/EnableCopyingOfContent/
            // EnableTextAccessForAccessibilityTools when this flag is set;
            // otherwise it resets every permission to "allowed".
            if (options.permissions.restrictsAnything || !options.ownerPassword.isNullOrEmpty()) {
                entries["RestrictPermissions"] = boolean(true)
            }
        }

        if (options.pdfVersion != PdfVersion.DEFAULT) {
            entries["SelectPdfVersion"] = long(options.pdfVersion.selectPdfVersion)
        }
        if (options.taggedPdf || pdfA) {
            entries["UseTaggedPDF"] = boolean(true)
        }
        if (options.pdfUa) {
            entries["PDFUACompliance"] = boolean(true)
        }
        options.pageRange?.let { entries["PageRange"] = string(it) }
        options.jpegQuality?.let { entries["Quality"] = long(it) }
        options.maxImageResolutionDpi?.let {
            entries["MaxImageResolution"] = long(it)
            entries["ReduceImageResolution"] = boolean(true)
        }
        if (options.maxImageResolutionDpi == null && options.reduceImageResolution) {
            entries["ReduceImageResolution"] = boolean(true)
        }
        options.useLosslessCompression?.let { entries["UseLosslessCompression"] = boolean(it) }
        if (options.embedStandardFonts) entries["EmbedStandardFonts"] = boolean(true)
        if (!options.exportBookmarks) entries["ExportBookmarks"] = boolean(false)
        if (!options.exportFormFields) entries["ExportFormFields"] = boolean(false)
        if (options.addStream) entries["IsAddStream"] = boolean(true)

        if (entries.isEmpty()) return "{}"

        return entries.entries.joinToString(separator = ",", prefix = "{", postfix = "}") {
            "\"${it.key}\":${it.value}"
        }
    }

    /**
     * LibreOffice's `Changes` ladder: 0 = none, 1 = insert/delete pages,
     * 2 = fill in forms, 3 = comment/annotate, 4 = any change.
     */
    fun changesLadder(permissions: PdfPermissions): Int = when {
        permissions.modifyContent -> 4
        permissions.modifyAnnotations -> 3
        permissions.fillForms -> 2
        else -> 0
    }

    private fun boolean(value: Boolean): String =
        "{\"type\":\"boolean\",\"value\":\"${if (value) "true" else "false"}\"}"

    private fun long(value: Int): String = "{\"type\":\"long\",\"value\":\"$value\"}"

    private fun string(value: String): String =
        "{\"type\":\"string\",\"value\":\"${escape(value)}\"}"

    private fun escape(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch < ' ') {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
    }
}
