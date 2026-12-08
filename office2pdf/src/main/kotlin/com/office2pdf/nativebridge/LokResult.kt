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

/** Native result codes shared with `LokResult` in `lok_engine.h`. */
enum class LokResult(val code: Int) {
    OK(0),
    PASSWORD_REQUIRED(1),
    INVALID_PASSWORD(2),
    UNSUPPORTED_FORMAT(3),
    CORRUPTED_DOCUMENT(4),
    CANCELLED(5),
    ENGINE_NOT_LOADED(6),
    TIMEOUT(7),
    OUT_OF_MEMORY(9),
    OTHER(99),
    ;

    companion object {
        @JvmStatic
        fun fromCode(code: Int): LokResult = entries.firstOrNull { it.code == code } ?: OTHER
    }
}
