/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.probe

/** Encryption protection used by an office document. */
enum class EncryptionScheme {
    /** OOXML ECMA-376 Agile encryption (AES + SHA, `EncryptionInfo` 4.4). */
    AGILE,

    /** OOXML ECMA-376 Standard encryption (`EncryptionInfo` 3.2 / 4.2). */
    STANDARD,

    /** Word 97 binary RC4 (FIB `fEncrypted`). */
    WORD_RC4,

    /** Word 2007+ binary CryptoAPI/AES (FIB `fEncrypted`, nFib >= 0x0112). */
    WORD_CRYPTOAPI,

    /** BIFF8 XOR obfuscation (`FILEPASS` with `wEncryptionType = 0`). */
    EXCEL_XOR,

    /** BIFF8 RC4 (`FILEPASS` with `wEncryptionType = 1`). */
    EXCEL_RC4,

    /** BIFF12 CryptoAPI (`FILEPASS` / `EncryptionInfo`). */
    EXCEL_CRYPTOAPI,

    /** PowerPoint `CryptSession10Container` (CryptoAPI). */
    PPT_CRYPTOAPI,

    /** Encrypted, but the exact scheme could not be determined from the header. */
    UNKNOWN,
}
