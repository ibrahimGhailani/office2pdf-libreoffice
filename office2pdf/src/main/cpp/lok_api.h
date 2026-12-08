/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#ifndef OFFICE2PDF_LOK_API_H
#define OFFICE2PDF_LOK_API_H

#include <string>

#include "LibreOfficeKit.h"

namespace office2pdf {

/**
 * Resolves the LibreOfficeKit entry points at runtime with dlopen/dlsym.
 *
 * The bridge deliberately has **no link-time dependency** on liblo-native-code.so:
 * the payload is packaged as a jniLib (loaded by the app before the bridge) and
 * resolved here, which keeps liboffice2pdf_jni.so tiny and testable against a
 * mock library with a different name.
 */
struct LokApi {
    void* handle = nullptr;
    LibreOfficeKit* (*hook2)(const char*, const char*) = nullptr;
    LibreOfficeKit* (*hook1)(const char*) = nullptr;

    /**
     * Resolves `libreofficekit_hook_2` (falling back to `libreofficekit_hook`).
     *
     * @param nameOrPath library base name ("lo-native-code", "mock_lok") or a
     *                   full path. A library already present in the process is
     *                   reused via RTLD_NOLOAD, which is the normal Android case
     *                   because the app called System.loadLibrary() first.
     */
    bool load(const std::string& nameOrPath, std::string* err);

    void unload();

    bool loaded() const { return handle != nullptr && (hook2 != nullptr || hook1 != nullptr); }
};

}  // namespace office2pdf

#endif  // OFFICE2PDF_LOK_API_H
