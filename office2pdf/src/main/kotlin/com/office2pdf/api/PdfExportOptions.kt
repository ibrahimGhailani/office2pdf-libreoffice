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

/** PDF/A flavor; the integer values are LibreOffice's `SelectPdfVersion`. */
enum class PdfVersion(val selectPdfVersion: Int) {
    DEFAULT(0),
    PDF_A_1B(1),
    PDF_A_2B(2),
    PDF_A_3B(3),
    PDF_A_4(4),
    PDF_1_5(15),
    PDF_1_6(16),
    PDF_1_7(17),
    PDF_2_0(20),
    ;

    val isPdfA: Boolean
        get() = this == PDF_A_1B || this == PDF_A_2B || this == PDF_A_3B || this == PDF_A_4
}

/** Printing permission, mapped to LibreOffice's `Printing` ladder (0/1/2). */
enum class PdfPrintPermission(val loValue: Int) {
    NONE(0),
    LOW(1),
    HIGH(2),
}

/**
 * Permission set for an encrypted PDF.
 *
 * LibreOffice models modification as a single `Changes` ladder. The individual
 * booleans below are folded into that ladder by [com.office2pdf.pdf.PdfExportFilterData].
 */
data class PdfPermissions(
    val print: PdfPrintPermission = PdfPrintPermission.HIGH,
    val copyContent: Boolean = true,
    /** Allow editing the document content (implies form filling and annotations). */
    val modifyContent: Boolean = true,
    /** Allow annotating and filling in form fields. */
    val modifyAnnotations: Boolean = true,
    /** Allow form filling even when content editing is forbidden. */
    val fillForms: Boolean = true,
    /** Allow screen readers / accessibility tools to extract text. */
    val extractForAccessibility: Boolean = true,
) {
    internal val restrictsAnything: Boolean
        get() = print != PdfPrintPermission.HIGH || !copyContent || !modifyContent ||
            !modifyAnnotations || !fillForms || !extractForAccessibility

    companion object {
        @JvmField
        val ALL_ALLOWED = PdfPermissions()

        @JvmField
        val READ_ONLY = PdfPermissions(
            print = PdfPrintPermission.HIGH,
            copyContent = false,
            modifyContent = false,
            modifyAnnotations = false,
            fillForms = false,
            extractForAccessibility = true,
        )
    }
}

/**
 * Options for the PDF export filter, mapped 1:1 onto the FilterData keys that
 * LibreOffice's `pdfexport.cxx` understands.
 */
class PdfExportOptions private constructor(
    val userPassword: String?,
    val ownerPassword: String?,
    val permissions: PdfPermissions,
    val pdfVersion: PdfVersion,
    val pageRange: String?,
    val jpegQuality: Int?,
    val maxImageResolutionDpi: Int?,
    val reduceImageResolution: Boolean,
    val useLosslessCompression: Boolean?,
    val taggedPdf: Boolean,
    val pdfUa: Boolean,
    val embedStandardFonts: Boolean,
    val exportBookmarks: Boolean,
    val exportFormFields: Boolean,
    val addStream: Boolean,
) {
    /** True when the output PDF itself is encrypted. */
    val encryptsOutput: Boolean
        get() = !userPassword.isNullOrEmpty() || !ownerPassword.isNullOrEmpty() || permissions.restrictsAnything

    class Builder {
        private var userPassword: String? = null
        private var ownerPassword: String? = null
        private var permissions: PdfPermissions = PdfPermissions.ALL_ALLOWED
        private var pdfVersion: PdfVersion = PdfVersion.DEFAULT
        private var pageRange: String? = null
        private var jpegQuality: Int? = null
        private var maxImageResolutionDpi: Int? = null
        private var reduceImageResolution = false
        private var useLosslessCompression: Boolean? = null
        private var taggedPdf = false
        private var pdfUa = false
        private var embedStandardFonts = true
        private var exportBookmarks = true
        private var exportFormFields = true
        private var addStream = false

        fun setUserPassword(password: String?): Builder = apply { userPassword = password }

        fun setOwnerPassword(password: String?): Builder = apply { ownerPassword = password }

        fun setPermissions(permissions: PdfPermissions): Builder = apply { this.permissions = permissions }

        fun setPdfVersion(version: PdfVersion): Builder = apply { pdfVersion = version }

        /** LibreOffice page range syntax, e.g. `"1-3,7"`. */
        fun setPageRange(pageRange: String?): Builder = apply { this.pageRange = pageRange }

        /** JPEG quality 1..100 (only meaningful for lossy image compression). */
        fun setJpegQuality(quality: Int?): Builder = apply { jpegQuality = quality }

        /** Downsample images above this DPI; also enables `ReduceImageResolution`. */
        fun setMaxImageResolutionDpi(dpi: Int?): Builder = apply {
            maxImageResolutionDpi = dpi
            if (dpi != null) reduceImageResolution = true
        }

        fun setReduceImageResolution(reduce: Boolean): Builder = apply { reduceImageResolution = reduce }

        fun setUseLosslessCompression(lossless: Boolean?): Builder = apply { useLosslessCompression = lossless }

        fun setTaggedPdf(tagged: Boolean): Builder = apply { taggedPdf = tagged }

        fun setPdfUa(enabled: Boolean): Builder = apply { pdfUa = enabled }

        /**
         * Advisory: maps to `EmbedStandardFonts`. LibreOffice ignores unknown
         * FilterData keys, so this is a no-op on builds without the option.
         */
        fun setEmbedStandardFonts(enabled: Boolean): Builder = apply { embedStandardFonts = enabled }

        fun setExportBookmarks(enabled: Boolean): Builder = apply { exportBookmarks = enabled }

        fun setExportFormFields(enabled: Boolean): Builder = apply { exportFormFields = enabled }

        fun setIsAddStream(enabled: Boolean): Builder = apply { addStream = enabled }

        fun build(): PdfExportOptions = PdfExportOptions(
            userPassword = userPassword?.takeIf { it.isNotEmpty() },
            ownerPassword = ownerPassword?.takeIf { it.isNotEmpty() },
            permissions = permissions,
            pdfVersion = pdfVersion,
            pageRange = pageRange?.takeIf { it.isNotBlank() },
            jpegQuality = jpegQuality,
            maxImageResolutionDpi = maxImageResolutionDpi,
            reduceImageResolution = reduceImageResolution,
            useLosslessCompression = useLosslessCompression,
            taggedPdf = taggedPdf,
            pdfUa = pdfUa,
            embedStandardFonts = embedStandardFonts,
            exportBookmarks = exportBookmarks,
            exportFormFields = exportFormFields,
            addStream = addStream,
        )
    }

    companion object {
        @JvmStatic
        fun builder(): Builder = Builder()

        @JvmStatic
        fun defaults(): PdfExportOptions = Builder().build()
    }
}
