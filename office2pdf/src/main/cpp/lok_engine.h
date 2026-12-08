/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#ifndef OFFICE2PDF_LOK_ENGINE_H
#define OFFICE2PDF_LOK_ENGINE_H

#include <atomic>
#include <mutex>
#include <optional>
#include <string>
#include <vector>

#include "lok_api.h"

namespace office2pdf {

/** Result codes shared with the Kotlin layer (kept in sync with LokResult.kt). */
enum class LokResult : int {
    OK = 0,
    PASSWORD_REQUIRED = 1,
    INVALID_PASSWORD = 2,
    UNSUPPORTED_FORMAT = 3,
    CORRUPTED_DOCUMENT = 4,
    CANCELLED = 5,
    ENGINE_NOT_LOADED = 6,
    TIMEOUT = 7,
    OUT_OF_MEMORY = 9,
    OTHER = 99,
};

/** Bridge-side callback contract; implemented on the JNI side (and by tests). */
class CallbackSink {
  public:
    virtual ~CallbackSink() = default;

    /** Return std::nullopt to abort the load (the bridge calls setDocumentPassword(url, nullptr)). */
    virtual std::optional<std::string> onPasswordRequired(const std::string& url, int attempt) = 0;
    virtual void onStatusStart(const std::string& text) = 0;
    virtual void onStatusProgress(int percent) = 0;
    virtual void onStatusFinish() = 0;
    virtual void onError(const std::string& json) = 0;
};

/**
 * Process-global LibreOfficeKit singleton.
 *
 * LibreOfficeKit is single-instance and non-reentrant; every call is serialized
 * through one recursive mutex. The mutex is recursive because the document
 * password callback fires on the loading thread while the load call is still on
 * the stack, and the client answers it with setDocumentPassword() before the
 * load call returns.
 */
class LokEngine {
  public:
    static LokEngine& instance();

    bool open(const std::string& library, const std::string& installPath,
              const std::string& userProfileUrl, const std::vector<std::string>& env,
              CallbackSink* sink, std::string* err);

    LokResult convert(const std::string& inputUrl, const std::string& outputUrl,
                      const std::string& loadOptions, const std::string& filterDataJson,
                      int passwordWaitMs, int maxPasswordAttempts, std::string* err);

    void cancel();

    std::string version();

    std::string lastError();

    void close();

    bool isOpen() const { return kit_ != nullptr; }

  private:
    LokEngine() = default;
    ~LokEngine() = default;
    LokEngine(const LokEngine&) = delete;
    LokEngine& operator=(const LokEngine&) = delete;

    static void callbackTrampoline(int type, const char* payload, void* data);
    void handleCallback(int type, const char* payload);

    static LokResult classifyLoadError(const std::string& message);

    std::string takeError();

    std::recursive_mutex mu_;
    /**
     * Guards callback state (`sink_`, attempt counters). Separate from `mu_` so a
     * status callback delivered on a LibreOffice worker thread can never deadlock
     * against a conversion that is blocked inside the engine. Recursive because
     * answering a password request can synchronously produce another callback.
     */
    std::recursive_mutex cbMu_;
    LokApi api_;
    LibreOfficeKit* kit_ = nullptr;
    CallbackSink* sink_ = nullptr;
    std::atomic<bool> cancelled_{false};
    int attempt_ = 0;
    int maxAttempts_ = 3;
    bool passwordAborted_ = false;
    bool passwordSupplied_ = false;
    bool passwordRejected_ = false;
    std::string currentUrl_;
    std::string lastError_;
};

}  // namespace office2pdf

#endif  // OFFICE2PDF_LOK_ENGINE_H
