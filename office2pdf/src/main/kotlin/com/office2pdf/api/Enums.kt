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

/** Document formats the fast header probe can classify without booting LibreOfficeKit. */
enum class OfficeFormat {
    DOCX,
    DOC,
    XLSX,
    XLS,
    PPTX,
    PPT,
    ODT,
    ODS,
    ODP,
    RTF,

    /**
     * OOXML wrapped in an OLE2/CFBF container by ECMA-376 encryption
     * (`EncryptionInfo` + `EncryptedPackage`). The inner format is only known
     * after decryption, which LibreOfficeKit performs.
     */
    ENCRYPTED_OOXML,
    UNKNOWN,
    ;

    /** True for the modern ZIP-based OOXML formats. */
    val isOoxml: Boolean
        get() = this == DOCX || this == XLSX || this == PPTX

    /** True for the legacy OLE2/CFBF binary formats. */
    val isLegacyBinary: Boolean
        get() = this == DOC || this == XLS || this == PPT

    val isOpenDocument: Boolean
        get() = this == ODT || this == ODS || this == ODP

    /** True when the bytes are an OOXML document wrapped by ECMA-376 encryption. */
    val isEncryptedWrapper: Boolean
        get() = this == ENCRYPTED_OOXML
}

/** Where the conversion runs. */
enum class ExecutionMode {
    /** Serialized on a dedicated thread inside the host process. Fastest. */
    IN_PROCESS,

    /** Inside the bound `:office2pdf_worker` process. Survives native crashes and can be killed on timeout. */
    ISOLATED,

    /** `ISOLATED` when the caller opted in or the payload failed a health check, otherwise `IN_PROCESS`. */
    AUTO,
}

/** High-level engine health. */
enum class EngineState {
    /** Payload extracted and the native engine loaded successfully. */
    READY,

    /** Payload is packaged in the APK but has not been extracted yet. */
    NEEDS_EXTRACTION,

    /** No LibreOfficeKit payload for this ABI (or assets are missing). */
    PAYLOAD_MISSING,

    /** The device/APK ABI combination has no bundled payload. */
    ABI_UNSUPPORTED,

    /** Payload present but the native engine failed to initialise. */
    ENGINE_ERROR,
}

/** Conversion phase reported through [ProgressListener]. */
enum class ConversionPhase(val label: String) {
    PREPARING("Preparing document"),
    LOADING("Loading document"),
    EXPORTING("Writing PDF"),
    FINISHING("Finishing"),
}
