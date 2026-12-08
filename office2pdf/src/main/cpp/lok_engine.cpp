/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#include "lok_engine.h"

#include <cstdlib>
#include <fcntl.h>
#include <unistd.h>
#include <initializer_list>
#include <cstring>
#include <new>
#include <stdexcept>

#include "LibreOfficeKitEnums.h"
#include "log.h"

namespace office2pdf {
namespace {

constexpr unsigned long long kRequiredFeatures =
    LOK_FEATURE_DOCUMENT_PASSWORD | LOK_FEATURE_DOCUMENT_PASSWORD_TO_MODIFY;

/** LOK reports the progress as "N" (0-100) in the callback payload. */
int parsePercent(const char* payload) {
    if (payload == nullptr) return -1;
    char* end = nullptr;
    long value = std::strtol(payload, &end, 10);
    if (end == payload) return -1;
    if (value < 0) value = 0;
    if (value > 100) value = 100;
    return static_cast<int>(value);
}

bool containsAny(const std::string& haystack, std::initializer_list<const char*> needles) {
    for (const char* needle : needles) {
        if (haystack.find(needle) != std::string::npos) return true;
    }
    return false;
}

}  // namespace

LokEngine& LokEngine::instance() {
    static LokEngine engine;
    return engine;
}

bool LokEngine::open(const std::string& library, const std::string& installPath,
                     const std::string& userProfileUrl, const std::vector<std::string>& env,
                     CallbackSink* sink, std::string* err) {
    std::lock_guard<std::recursive_mutex> lock(mu_);

    if (kit_ != nullptr) {
        std::lock_guard<std::recursive_mutex> cbLock(cbMu_);
        sink_ = sink;
        return true;
    }

    {
        std::lock_guard<std::recursive_mutex> cbLock(cbMu_);
        sink_ = sink;
    }

    for (const std::string& entry : env) {
        const size_t eq = entry.find('=');
        if (eq == std::string::npos || eq == 0) continue;
        const std::string key = entry.substr(0, eq);
        const std::string value = entry.substr(eq + 1);
        if (setenv(key.c_str(), value.c_str(), 1) != 0) {
            O2P_LOG_ERROR("setenv(%s) failed", key.c_str());
        }
    }

    std::string apiError;
    if (!api_.load(library, &apiError)) {
        lastError_ = apiError;
        if (err != nullptr) *err = apiError;
        return false;
    }

    // LibreOffice reports deployment/configuration failures by throwing a
    // com::sun::star::uno::DeploymentException, which reaches us as a C++
    // exception. Catching it here turns a process abort into a diagnosable
    // EngineNotInstalledException instead of taking the host app down.
    LibreOfficeKit* kit = nullptr;
    // An empty profile URL means "let the payload decide": LibreOffice then keeps
    // the BRAND_BASE_DIR from program/fundamentalrc (file:///assets on Android)
    // and uses bootstraprc's UserInstallation. Passing a profile URL makes LO
    // overwrite BRAND_BASE_DIR with "<install>/..", which breaks the APK asset
    // configuration layers.
    const char* profileUrl = userProfileUrl.empty() ? nullptr : userProfileUrl.c_str();
    try {
        if (api_.hook2 != nullptr) {
            kit = api_.hook2(installPath.c_str(), profileUrl);
        } else if (api_.hook1 != nullptr) {
            kit = api_.hook1(installPath.c_str());
        }
    } catch (const std::exception& e) {
        lastError_ = std::string("LibreOfficeKit initialisation failed: ") + e.what();
        if (err != nullptr) *err = lastError_;
        api_.unload();
        return false;
    } catch (...) {
        lastError_ = "LibreOfficeKit initialisation failed with an unknown exception";
        if (err != nullptr) *err = lastError_;
        api_.unload();
        return false;
    }

    if (kit == nullptr) {
        lastError_ = "libreofficekit_hook returned null (installPath='" + installPath +
                     "', userProfile='" + userProfileUrl + "')";
        if (err != nullptr) *err = lastError_;
        api_.unload();
        return false;
    }

    kit_ = kit;

    if (kit_->pClass->registerCallback != nullptr) {
        kit_->pClass->registerCallback(kit_, &LokEngine::callbackTrampoline, this);
    }
    if (kit_->pClass->setOptionalFeatures != nullptr) {
        kit_->pClass->setOptionalFeatures(kit_, kRequiredFeatures);
    }

    O2P_LOG_INFO("LibreOfficeKit opened: %s", version().c_str());
    return true;
}

LokResult LokEngine::convert(const std::string& inputUrl, const std::string& outputUrl,
                             const std::string& loadOptions, const std::string& filterDataJson,
                             int passwordWaitMs, int maxPasswordAttempts, std::string* err) {
    (void)passwordWaitMs;  // enforced by the Kotlin password provider
    std::lock_guard<std::recursive_mutex> lock(mu_);

    auto fail = [&](LokResult code, const std::string& message) -> LokResult {
        lastError_ = message;
        if (err != nullptr) *err = message;
        return code;
    };

    if (kit_ == nullptr) {
        return fail(LokResult::ENGINE_NOT_LOADED, "LibreOfficeKit engine is not open");
    }

    cancelled_.store(false);
    {
        std::lock_guard<std::recursive_mutex> cbLock(cbMu_);
        attempt_ = 0;
        passwordAborted_ = false;
        passwordSupplied_ = false;
        passwordRejected_ = false;
    }
    maxAttempts_ = maxPasswordAttempts > 0 ? maxPasswordAttempts : 1;
    currentUrl_ = inputUrl;
    lastError_.clear();

    if (cancelled_.load()) {
        return fail(LokResult::CANCELLED, "cancelled before load");
    }

    LibreOfficeKitDocument* document = nullptr;
    try {
        document = kit_->pClass->documentLoadWithOptions(
            kit_, inputUrl.c_str(), loadOptions.empty() ? nullptr : loadOptions.c_str());
    } catch (const std::bad_alloc&) {
        return fail(LokResult::OUT_OF_MEMORY, "out of memory while loading document");
    } catch (const std::length_error&) {
        return fail(LokResult::OUT_OF_MEMORY, "out of memory (length_error) while loading document");
    } catch (const std::exception& e) {
        return fail(LokResult::OTHER, std::string("exception while loading document: ") + e.what());
    }

    if (cancelled_.load()) {
        if (document != nullptr) document->pClass->destroy(document);
        return fail(LokResult::CANCELLED, "cancelled while loading document");
    }

    if (document == nullptr) {
        std::string nativeMessage = takeError();
        const bool supplied = passwordSupplied_;
        const bool rejected = passwordRejected_;
        const bool aborted = passwordAborted_;
        O2P_LOG_INFO("documentLoad failed (supplied=%d rejected=%d aborted=%d): %s",
                     supplied ? 1 : 0, rejected ? 1 : 0, aborted ? 1 : 0,
                     nativeMessage.c_str());
        // Only LibreOffice asking again after a supplied password proves the
        // password was wrong. Any other failure after a password was supplied
        // (e.g. a genuinely corrupt workbook) is classified on its own merits.
        if (rejected) {
            if (nativeMessage.empty() ||
                nativeMessage.find("type detection aborted") != std::string::npos ||
                nativeMessage.find("empty reference") != std::string::npos) {
                nativeMessage = "the password was rejected by LibreOfficeKit";
            }
            return fail(LokResult::INVALID_PASSWORD, nativeMessage);
        }
        if (aborted) {
            return fail(LokResult::PASSWORD_REQUIRED,
                        nativeMessage.empty() ? "a password is required to open this document"
                                              : nativeMessage);
        }
        return fail(classifyLoadError(nativeMessage),
                    nativeMessage.empty() ? "document load failed without an error message"
                                          : nativeMessage);
    }

    int saved = 0;
    try {
        saved = document->pClass->saveAs(document, outputUrl.c_str(), "pdf",
                                         filterDataJson.empty() ? nullptr : filterDataJson.c_str());
    } catch (const std::bad_alloc&) {
        document->pClass->destroy(document);
        return fail(LokResult::OUT_OF_MEMORY, "out of memory while exporting PDF");
    } catch (const std::exception& e) {
        document->pClass->destroy(document);
        return fail(LokResult::OTHER, std::string("exception while exporting PDF: ") + e.what());
    }

    document->pClass->destroy(document);

    if (cancelled_.load()) {
        return fail(LokResult::CANCELLED, "cancelled while exporting PDF");
    }

    if (saved == 0) {
        const std::string nativeMessage = takeError();
        return fail(LokResult::OTHER, nativeMessage.empty()
                                          ? "PDF export failed without an error message"
                                          : nativeMessage);
    }

    return LokResult::OK;
}

void LokEngine::cancel() {
    // Deliberately lock-free: cancel() is called from another thread while
    // convert() holds the engine mutex (possibly blocked inside LO).
    cancelled_.store(true);
}

std::string LokEngine::version() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (kit_ == nullptr || kit_->pClass->getVersionInfo == nullptr) return std::string();
    char* info = kit_->pClass->getVersionInfo(kit_);
    if (info == nullptr) return std::string();
    std::string result(info);
    if (kit_->pClass->freeError != nullptr) kit_->pClass->freeError(info);
    return result;
}

std::string LokEngine::lastError() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return lastError_;
}

void LokEngine::close() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    cancelled_.store(true);
    if (kit_ != nullptr) {
        if (kit_->pClass != nullptr && kit_->pClass->destroy != nullptr) {
            kit_->pClass->destroy(kit_);
        }
        kit_ = nullptr;
    }
    api_.unload();
    {
        std::lock_guard<std::recursive_mutex> cbLock(cbMu_);
        sink_ = nullptr;
    }
    currentUrl_.clear();
}

void LokEngine::callbackTrampoline(int type, const char* payload, void* data) {
    if (data == nullptr) return;
    static_cast<LokEngine*>(data)->handleCallback(type, payload);
}

void LokEngine::handleCallback(int type, const char* payload) {
    // Callbacks arrive on the loading thread (password/status) today, but nothing
    // forces LibreOffice to keep doing that. Serialise them against each other and
    // against close(), so a late callback can never touch a freed sink.
    std::lock_guard<std::recursive_mutex> cbLock(cbMu_);
    switch (type) {
        case LOK_CALLBACK_STATUS_INDICATOR_START:
            if (sink_ != nullptr) sink_->onStatusStart(payload != nullptr ? std::string(payload) : std::string());
            break;
        case LOK_CALLBACK_STATUS_INDICATOR_SET_VALUE: {
            const int percent = parsePercent(payload);
            if (percent >= 0 && sink_ != nullptr) sink_->onStatusProgress(percent);
            break;
        }
        case LOK_CALLBACK_STATUS_INDICATOR_FINISH:
            if (sink_ != nullptr) sink_->onStatusFinish();
            break;
        case LOK_CALLBACK_ERROR:
            if (sink_ != nullptr) sink_->onError(payload != nullptr ? std::string(payload) : std::string());
            break;
        case LOK_CALLBACK_DOCUMENT_PASSWORD:
        case LOK_CALLBACK_DOCUMENT_PASSWORD_TO_MODIFY: {
            // Fires on the loading thread; LOK is blocked inside the load call
            // until we answer with setDocumentPassword().
            const std::string url = payload != nullptr ? std::string(payload) : currentUrl_;
            if (kit_ == nullptr || kit_->pClass->setDocumentPassword == nullptr) return;

            if (passwordAborted_) {
                kit_->pClass->setDocumentPassword(kit_, url.c_str(), nullptr);
                return;
            }

            ++attempt_;
            // A request that arrives after we already supplied a password means
            // LibreOffice rejected it; that is the only reliable "bad password"
            // signal it gives us (the load error itself is generic).
            if (passwordSupplied_) passwordRejected_ = true;
            std::optional<std::string> password;
            if (sink_ != nullptr && attempt_ <= maxAttempts_) {
                password = sink_->onPasswordRequired(url, attempt_);
            }
            O2P_LOG_INFO("password callback url=%s attempt=%d supplied=%d",
                         url.c_str(), attempt_, password.has_value() ? 1 : 0);

            if (!password.has_value()) {
                passwordAborted_ = true;
                kit_->pClass->setDocumentPassword(kit_, url.c_str(), nullptr);
                return;
            }

            passwordSupplied_ = true;
            kit_->pClass->setDocumentPassword(kit_, url.c_str(), password->c_str());
            break;
        }
        default:
            break;
    }
}

std::string LokEngine::takeError() {
    if (kit_ == nullptr || kit_->pClass->getError == nullptr) return std::string();
    char* message = kit_->pClass->getError(kit_);
    if (message == nullptr) return std::string();
    std::string result(message);
    if (kit_->pClass->freeError != nullptr) kit_->pClass->freeError(message);
    return result;
}

LokResult LokEngine::classifyLoadError(const std::string& message) {
    if (containsAny(message, {"no filter", "No filter", "not supported", "unsupported",
                              "Unsupported", "filter not found", "unknown filter",
                              "Unknown image format", "cannot be loaded", "unknown document"})) {
        return LokResult::UNSUPPORTED_FORMAT;
    }
    return LokResult::CORRUPTED_DOCUMENT;
}

}  // namespace office2pdf
