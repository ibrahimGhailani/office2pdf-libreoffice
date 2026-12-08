/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.internal

/** Version stamp of the wrapper; also the payload directory version component. */
object LibraryInfo {
    const val VERSION: String = "1.0.0"
    const val GROUP: String = "com.office2pdf"
    const val ARTIFACT: String = "office2pdf"
    const val COORDINATES: String = "$GROUP:$ARTIFACT:$VERSION"
    const val LICENSE: String = "Apache-2.0"

    /**
     * Asset root of the payload files extracted at runtime.
     *
     * `program/` and `share/` are NOT here: LibreOffice's Android component
     * manager hard-codes `file:///assets/program/unorc`, so those two trees ship
     * at the APK asset root and are read directly from the APK.
     */
    const val PAYLOAD_ASSET_ROOT: String = "unpack"
}
