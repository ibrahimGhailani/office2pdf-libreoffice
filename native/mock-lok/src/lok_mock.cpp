/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * A deterministic in-process implementation of the subset of the LibreOfficeKit
 * C ABI used by liboffice2pdf_jni.so. It lets JNI marshalling, the password
 * callback protocol, progress reporting and error propagation be verified on a
 * laptop and on an emulator without shipping a 187 MB LibreOffice payload.
 *
 * Mode selection is driven by the *input* file name:
 *   plain.*        -> writes a 2-page PDF
 *   encrypted.*    -> requires the password "secret" (3 attempts)
 *   echo.*         -> writes the received FilterData JSON into the PDF + mock-calls.json
 *   progress.*     -> emits STATUS_INDICATOR START / SET_VALUE 0..100 / FINISH
 *   error.*        -> sets an error and returns no document
 *   unsupported.*  -> sets a "no filter" error and returns no document
 *   crash.*        -> std::abort()
 *   hang.*         -> blocks forever (isolated-process tests only)
 */

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "LibreOfficeKit.h"
#include "LibreOfficeKitEnums.h"

namespace {

constexpr const char* kMockVersion =
    "{\"ProductName\":\"MockLibreOfficeKit\",\"ProductVersion\":\"1.0-mock\"}";

struct MockState {
    std::recursive_mutex mu;
    LibreOfficeKitCallback callback = nullptr;
    void* callbackData = nullptr;
    std::vector<std::string> calls;
    std::string lastError;
    std::string filterData;
    std::string outputPath;
    std::string mode = "plain";
    int concurrency = 0;
    int maxConcurrency = 0;
    unsigned long long features = 0;
    bool passwordSet = false;
    bool passwordAborted = false;
    std::string password;
    bool opened = false;

    void record(const char* call) { calls.push_back(call); }
};

MockState gState;

struct MockDocument {
    LibreOfficeKitDocument base;
    LibreOfficeKitDocumentClass klass;
    int pages = 2;
    std::string mode;
    std::string filterData;
    std::string outputPath;
};

struct MockKit {
    LibreOfficeKit base;
    LibreOfficeKitClass klass;
};

MockKit gKit;

/* ------------------------------------------------------------------ helpers */

std::string percentDecode(const std::string& input) {
    std::string out;
    out.reserve(input.size());
    for (size_t i = 0; i < input.size(); ++i) {
        if (input[i] == '%' && i + 2 < input.size()) {
            const char hex[3] = {input[i + 1], input[i + 2], '\0'};
            char* end = nullptr;
            const long value = std::strtol(hex, &end, 16);
            if (end == hex + 2) {
                out.push_back(static_cast<char>(value));
                i += 2;
                continue;
            }
        }
        out.push_back(input[i]);
    }
    return out;
}

std::string urlToPath(const std::string& url) {
    std::string path = url;
    const std::string prefix = "file://";
    if (path.rfind(prefix, 0) == 0) path = path.substr(prefix.size());
    return percentDecode(path);
}

std::string detectMode(const std::string& path) {
    static const char* kModes[] = {"encrypted", "echo", "progress", "unsupported",
                                   "error",     "crash", "hang", "plain"};
    for (const char* mode : kModes) {
        if (path.find(mode) != std::string::npos) return mode;
    }
    return "plain";
}

std::string jsonEscape(const std::string& value) {
    std::string out;
    out.reserve(value.size() + 8);
    for (char ch : value) {
        switch (ch) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(ch) < 0x20) {
                    char buffer[8];
                    std::snprintf(buffer, sizeof(buffer), "\\u%04x", ch & 0xFF);
                    out += buffer;
                } else {
                    out.push_back(ch);
                }
        }
    }
    return out;
}

bool writeFile(const std::string& path, const std::string& content) {
    if (path.empty()) return false;
    FILE* file = std::fopen(path.c_str(), "wb");
    if (file == nullptr) return false;
    const size_t written = std::fwrite(content.data(), 1, content.size(), file);
    std::fclose(file);
    return written == content.size();
}

std::string pdfBytes(int pages, const std::string& filterData) {
    std::string pdf = "%PDF-1.7\n";
    pdf += "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n";
    pdf += "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n";
    pdf += "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] >>\nendobj\n";
    // Extra page objects so PdfProbe counts a realistic page number.
    for (int i = 1; i < pages; ++i) {
        const int objectNumber = 3 + i;
        pdf += std::to_string(objectNumber) + " 0 obj\n<< /Type /Page /Parent 2 0 R " +
               "/MediaBox [0 0 595 842] >>\nendobj\n";
    }
    if (!filterData.empty()) {
        pdf += "% office2pdf-mock-filterdata " + filterData + "\n";
    }
    pdf += "trailer\n<< /Size 4 /Root 1 0 R >>\n%%EOF\n";
    return pdf;
}

void writeCallLogLocked() {
    std::string json = "{\"calls\":[";
    for (size_t i = 0; i < gState.calls.size(); ++i) {
        if (i != 0) json += ",";
        json += "\"" + jsonEscape(gState.calls[i]) + "\"";
    }
    json += "],\"maxConcurrency\":" + std::to_string(gState.maxConcurrency);
    json += ",\"mode\":\"" + jsonEscape(gState.mode) + "\"";
    json += ",\"features\":" + std::to_string(gState.features);
    json += ",\"filterData\":\"" + jsonEscape(gState.filterData) + "\"";
    json += ",\"lastError\":\"" + jsonEscape(gState.lastError) + "\"}";

    std::string directory = gState.outputPath;
    const size_t slash = directory.find_last_of('/');
    if (slash != std::string::npos) {
        directory = directory.substr(0, slash + 1);
        writeFile(directory + "mock-calls.json", json);
    }
}

char* duplicateString(const std::string& value) {
    char* copy = static_cast<char*>(std::malloc(value.size() + 1));
    if (copy == nullptr) return nullptr;
    std::memcpy(copy, value.c_str(), value.size() + 1);
    return copy;
}

/* --------------------------------------------------------- class definition */

LibreOfficeKitDocument* mockDocumentLoadWithOptions(LibreOfficeKit* kit, const char* url,
                                                    const char* options);
LibreOfficeKitDocument* mockDocumentLoad(LibreOfficeKit* kit, const char* url);
char* mockGetError(LibreOfficeKit* kit);
void mockFreeError(char* value);
void mockRegisterCallback(LibreOfficeKit* kit, LibreOfficeKitCallback callback, void* data);
void mockSetOptionalFeatures(LibreOfficeKit* kit, unsigned long long features);
void mockSetDocumentPassword(LibreOfficeKit* kit, const char* url, const char* password);
char* mockGetVersionInfo(LibreOfficeKit* kit);
void mockKitDestroy(LibreOfficeKit* kit);

void mockDocumentDestroy(LibreOfficeKitDocument* document);
int mockDocumentSaveAs(LibreOfficeKitDocument* document, const char* url, const char* format,
                       const char* filterOptions);
int mockDocumentGetType(LibreOfficeKitDocument* document);

void initKit() {
    std::memset(&gKit, 0, sizeof(gKit));
    gKit.base.pClass = &gKit.klass;

    LibreOfficeKitClass& k = gKit.klass;
    std::memset(&k, 0, sizeof(k));
    k.nSize = sizeof(LibreOfficeKitClass);
    k.destroy = mockKitDestroy;
    k.documentLoad = mockDocumentLoad;
    k.getError = mockGetError;
    k.documentLoadWithOptions = mockDocumentLoadWithOptions;
    k.freeError = mockFreeError;
    k.registerCallback = mockRegisterCallback;
    k.getFilterTypes = nullptr;
    k.setOptionalFeatures = mockSetOptionalFeatures;
    k.setDocumentPassword = mockSetDocumentPassword;
    k.getVersionInfo = mockGetVersionInfo;
}

void initDocument(MockDocument* document) {
    document->base.pClass = &document->klass;
    LibreOfficeKitDocumentClass& k = document->klass;
    k.nSize = sizeof(LibreOfficeKitDocumentClass);
    k.destroy = mockDocumentDestroy;
    k.saveAs = mockDocumentSaveAs;
    k.getDocumentType = mockDocumentGetType;
}

/* ------------------------------------------------------------- kit methods */

void mockKitDestroy(LibreOfficeKit* kit) {
    (void)kit;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    gState.record("destroy:kit");
}

char* mockGetError(LibreOfficeKit* kit) {
    (void)kit;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    return duplicateString(gState.lastError);
}

void mockFreeError(char* value) {
    std::free(value);
}

void mockRegisterCallback(LibreOfficeKit* kit, LibreOfficeKitCallback callback, void* data) {
    (void)kit;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    gState.callback = callback;
    gState.callbackData = data;
    gState.record("registerCallback");
}

void mockSetOptionalFeatures(LibreOfficeKit* kit, unsigned long long features) {
    (void)kit;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    gState.features = features;
    gState.record("setOptionalFeatures");
}

void mockSetDocumentPassword(LibreOfficeKit* kit, const char* url, const char* password) {
    (void)kit;
    (void)url;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    gState.passwordSet = true;
    if (password == nullptr) {
        gState.passwordAborted = true;
        gState.password.clear();
    } else {
        gState.passwordAborted = false;
        gState.password = password;
    }
    gState.record("setDocumentPassword");
}

char* mockGetVersionInfo(LibreOfficeKit* kit) {
    (void)kit;
    return duplicateString(kMockVersion);
}

/* -------------------------------------------------------- document loading */

namespace {

LibreOfficeKitDocument* loadLocked(const std::string& url) {
    gState.record("documentLoadWithOptions");
    gState.concurrency += 1;
    if (gState.concurrency > gState.maxConcurrency) {
        gState.maxConcurrency = gState.concurrency;
    }

    const std::string path = urlToPath(url);
    const std::string mode = detectMode(path);
    gState.mode = mode;

    if (mode == "crash") {
        gState.concurrency -= 1;
        std::abort();
    }
    if (mode == "hang") {
        for (;;) {
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
        }
    }
    if (mode == "error") {
        gState.lastError = "Error: source file could not be loaded";
        gState.concurrency -= 1;
        return nullptr;
    }
    if (mode == "unsupported") {
        gState.lastError = "no filter found for the given URL";
        gState.concurrency -= 1;
        return nullptr;
    }
    if (mode == "encrypted") {
        bool unlocked = false;
        for (int attempt = 1; attempt <= 3; ++attempt) {
            gState.passwordSet = false;
            gState.passwordAborted = false;
            gState.password.clear();
            if (gState.callback != nullptr) {
                gState.callback(LOK_CALLBACK_DOCUMENT_PASSWORD, url.c_str(), gState.callbackData);
            }
            if (gState.passwordAborted || !gState.passwordSet) {
                gState.lastError = "A password is required to open this document.";
                gState.concurrency -= 1;
                return nullptr;
            }
            if (gState.password == "secret") {
                unlocked = true;
                break;
            }
            gState.lastError = "The password is incorrect.";
        }
        if (!unlocked) {
            gState.concurrency -= 1;
            return nullptr;
        }
    }

    MockDocument* document = new MockDocument();
    initDocument(document);
    document->mode = mode;
    document->outputPath = path;
    document->pages = 2;

    if (mode == "progress" && gState.callback != nullptr) {
        gState.callback(LOK_CALLBACK_STATUS_INDICATOR_START, "Loading", gState.callbackData);
        for (int percent = 0; percent <= 100; percent += 20) {
            const std::string payload = std::to_string(percent);
            gState.callback(LOK_CALLBACK_STATUS_INDICATOR_SET_VALUE, payload.c_str(),
                            gState.callbackData);
        }
        gState.callback(LOK_CALLBACK_STATUS_INDICATOR_FINISH, "", gState.callbackData);
    }

    return &document->base;
}

}  // namespace

LibreOfficeKitDocument* mockDocumentLoadWithOptions(LibreOfficeKit* kit, const char* url,
                                                    const char* options) {
    (void)kit;
    (void)options;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    return loadLocked(url != nullptr ? std::string(url) : std::string());
}

LibreOfficeKitDocument* mockDocumentLoad(LibreOfficeKit* kit, const char* url) {
    return mockDocumentLoadWithOptions(kit, url, nullptr);
}

/* ------------------------------------------------------- document methods */

void mockDocumentDestroy(LibreOfficeKitDocument* document) {
    if (document == nullptr) return;
    MockDocument* mock = reinterpret_cast<MockDocument*>(document);
    {
        std::lock_guard<std::recursive_mutex> lock(gState.mu);
        if (gState.concurrency > 0) gState.concurrency -= 1;
        gState.record("destroy");
        writeCallLogLocked();
    }
    delete mock;
}

int mockDocumentGetType(LibreOfficeKitDocument* document) {
    (void)document;
    return 0;
}

int mockDocumentSaveAs(LibreOfficeKitDocument* document, const char* url, const char* format,
                       const char* filterOptions) {
    if (document == nullptr || url == nullptr || format == nullptr) return 0;
    MockDocument* mock = reinterpret_cast<MockDocument*>(document);
    const std::string outputPath = urlToPath(url);

    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    gState.record("saveAs");
    gState.outputPath = outputPath;
    gState.filterData = filterOptions != nullptr ? std::string(filterOptions) : std::string();
    mock->filterData = gState.filterData;

    if (mock->mode == "progress" && gState.callback != nullptr) {
        gState.callback(LOK_CALLBACK_STATUS_INDICATOR_START, "Exporting", gState.callbackData);
        for (int percent = 0; percent <= 100; percent += 10) {
            const std::string payload = std::to_string(percent);
            gState.callback(LOK_CALLBACK_STATUS_INDICATOR_SET_VALUE, payload.c_str(),
                            gState.callbackData);
        }
        gState.callback(LOK_CALLBACK_STATUS_INDICATOR_FINISH, "", gState.callbackData);
    }

    const std::string payload = pdfBytes(mock->pages, mock->filterData);
    const bool written = writeFile(outputPath, payload);
    if (!written) {
        gState.lastError = "Error: could not write the PDF export";
        return 0;
    }
    return 1;
}

}  // namespace

extern "C" {

LibreOfficeKit* libreofficekit_hook_2(const char* installPath, const char* userProfileUrl) {
    (void)installPath;
    (void)userProfileUrl;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    if (!gState.opened) {
        initKit();
        gState.opened = true;
    }
    gState.record("hook_2");
    return &gKit.base;
}

LibreOfficeKit* libreofficekit_hook(const char* installPath) {
    (void)installPath;
    std::lock_guard<std::recursive_mutex> lock(gState.mu);
    if (!gState.opened) {
        initKit();
        gState.opened = true;
    }
    gState.record("hook");
    return &gKit.base;
}

}  // extern "C"
