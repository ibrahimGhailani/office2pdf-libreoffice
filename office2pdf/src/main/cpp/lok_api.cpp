/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#include "lok_api.h"

#include <dlfcn.h>

#include <vector>

namespace office2pdf {
namespace {

constexpr const char* kHook2 = "libreofficekit_hook_2";
constexpr const char* kHook1 = "libreofficekit_hook";

std::string dlMessage() {
    const char* msg = dlerror();
    return msg != nullptr ? std::string(msg) : std::string("unknown dlopen error");
}

}  // namespace

bool LokApi::load(const std::string& nameOrPath, std::string* err) {
    unload();

    if (nameOrPath.empty()) {
        if (err != nullptr) *err = "empty library name";
        return false;
    }

    // Candidate names: as provided, and — on Android — the plain soname so that a
    // library preloaded by System.loadLibrary() is found by name as well.
    std::vector<std::string> candidates;
    candidates.push_back(nameOrPath);
    if (nameOrPath.find('/') == std::string::npos && nameOrPath.find("lib") != 0) {
        candidates.push_back("lib" + nameOrPath + ".so");
        candidates.push_back("lib" + nameOrPath + ".dylib");
    }

    std::vector<std::string> messages;

    // 1) The common Android path: the payload .so is already loaded by the app.
    for (const std::string& candidate : candidates) {
        void* h = dlopen(candidate.c_str(), RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
        if (h != nullptr) {
            handle = h;
            break;
        }
        messages.push_back("RTLD_NOLOAD " + candidate + ": " + dlMessage());
    }

    // 2) Cold path (host JVM tests, or a path-based library).
    if (handle == nullptr) {
        for (const std::string& candidate : candidates) {
            void* h = dlopen(candidate.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (h != nullptr) {
                handle = h;
                break;
            }
            messages.push_back("dlopen " + candidate + ": " + dlMessage());
        }
    }

    if (handle == nullptr) {
        if (err != nullptr) {
            std::string joined;
            for (size_t i = 0; i < messages.size(); ++i) {
                if (i != 0) joined += "; ";
                joined += messages[i];
            }
            *err = "cannot load LibreOfficeKit library '" + nameOrPath + "': " + joined;
        }
        return false;
    }

    hook2 = reinterpret_cast<LibreOfficeKit* (*)(const char*, const char*)>(
        dlsym(handle, kHook2));
    if (hook2 == nullptr) {
        hook1 = reinterpret_cast<LibreOfficeKit* (*)(const char*)>(dlsym(handle, kHook1));
    }

    if (hook2 == nullptr && hook1 == nullptr) {
        if (err != nullptr) {
            *err = "library '" + nameOrPath +
                   "' does not export libreofficekit_hook_2 or libreofficekit_hook";
        }
        unload();
        return false;
    }
    return true;
}

void LokApi::unload() {
    if (handle != nullptr) {
        dlclose(handle);
    }
    handle = nullptr;
    hook2 = nullptr;
    hook1 = nullptr;
}

}  // namespace office2pdf
