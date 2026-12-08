/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#include <cstdlib>
#include <dlfcn.h>
#include <jni.h>

#include <memory>
#include <optional>
#include <string>
#include <vector>

#include "jni_util.h"
#include "log.h"
#include "lok_engine.h"

using office2pdf::AttachGuard;
using office2pdf::CallbackSink;
using office2pdf::LokEngine;
using office2pdf::LokResult;
using office2pdf::ScopedLocalRef;
using office2pdf::fromJavaString;
using office2pdf::toJavaString;

namespace {

JavaVM* gVm = nullptr;

/**
 * Bridges LibreOfficeKit callbacks into the Kotlin NativeCallback object.
 *
 * All Java calls happen on an attached thread and never let a pending Java
 * exception escape into the C callback frame (that would abort the process).
 */
class JavaCallbackSink final : public CallbackSink {
  public:
    JavaCallbackSink(JNIEnv* env, jobject callback) {
        if (env == nullptr || callback == nullptr) return;
        callback_ = env->NewGlobalRef(callback);
        if (callback_ == nullptr) return;
        jclass cls = env->GetObjectClass(callback_);
        if (cls == nullptr) return;
        passwordMethod_ = env->GetMethodID(cls, "onPasswordRequired",
                                           "(Ljava/lang/String;I)Ljava/lang/String;");
        statusStartMethod_ = env->GetMethodID(cls, "onStatusStart", "(Ljava/lang/String;)V");
        statusProgressMethod_ = env->GetMethodID(cls, "onStatusProgress", "(I)V");
        statusFinishMethod_ = env->GetMethodID(cls, "onStatusFinish", "()V");
        errorMethod_ = env->GetMethodID(cls, "onError", "(Ljava/lang/String;)V");
        env->DeleteLocalRef(cls);
        valid_ = passwordMethod_ != nullptr && statusStartMethod_ != nullptr &&
                 statusProgressMethod_ != nullptr && statusFinishMethod_ != nullptr &&
                 errorMethod_ != nullptr;
        if (!valid_) {
            O2P_LOG_ERROR("NativeCallback is missing required methods");
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }

    ~JavaCallbackSink() override {
        if (callback_ == nullptr || gVm == nullptr) return;
        AttachGuard guard(gVm);
        if (guard.valid()) guard.env()->DeleteGlobalRef(callback_);
        callback_ = nullptr;
    }

    bool valid() const { return valid_; }

    std::optional<std::string> onPasswordRequired(const std::string& url, int attempt) override {
        AttachGuard guard(gVm);
        if (!guard.valid() || callback_ == nullptr || passwordMethod_ == nullptr) {
            return std::nullopt;
        }
        JNIEnv* env = guard.env();
        jstring jUrl = toJavaString(env, url);
        ScopedLocalRef urlRef(env, jUrl);
        ScopedLocalRef result(env, env->CallObjectMethod(callback_, passwordMethod_, jUrl,
                                                        static_cast<jint>(attempt)));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            O2P_LOG_ERROR("onPasswordRequired threw; aborting document load");
            return std::nullopt;
        }
        if (!result) return std::nullopt;
        return fromJavaString(env, reinterpret_cast<jstring>(result.get()));
    }

    void onStatusStart(const std::string& text) override {
        AttachGuard guard(gVm);
        if (!guard.valid() || callback_ == nullptr || statusStartMethod_ == nullptr) return;
        JNIEnv* env = guard.env();
        ScopedLocalRef jText(env, toJavaString(env, text));
        env->CallVoidMethod(callback_, statusStartMethod_, jText.get());
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    void onStatusProgress(int percent) override {
        AttachGuard guard(gVm);
        if (!guard.valid() || callback_ == nullptr || statusProgressMethod_ == nullptr) return;
        guard.env()->CallVoidMethod(callback_, statusProgressMethod_, static_cast<jint>(percent));
        if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
    }

    void onStatusFinish() override {
        AttachGuard guard(gVm);
        if (!guard.valid() || callback_ == nullptr || statusFinishMethod_ == nullptr) return;
        guard.env()->CallVoidMethod(callback_, statusFinishMethod_);
        if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
    }

    void onError(const std::string& json) override {
        AttachGuard guard(gVm);
        if (!guard.valid() || callback_ == nullptr || errorMethod_ == nullptr) return;
        JNIEnv* env = guard.env();
        ScopedLocalRef jJson(env, toJavaString(env, json));
        env->CallVoidMethod(callback_, errorMethod_, jJson.get());
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

  private:
    jobject callback_ = nullptr;
    jmethodID passwordMethod_ = nullptr;
    jmethodID statusStartMethod_ = nullptr;
    jmethodID statusProgressMethod_ = nullptr;
    jmethodID statusFinishMethod_ = nullptr;
    jmethodID errorMethod_ = nullptr;
    bool valid_ = false;
};

std::unique_ptr<JavaCallbackSink> gSink;

std::vector<std::string> readStringArray(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> values;
    if (array == nullptr) return values;
    const jsize length = env->GetArrayLength(array);
    values.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; ++i) {
        ScopedLocalRef element(env, env->GetObjectArrayElement(array, i));
        if (!element) continue;
        values.push_back(fromJavaString(env, reinterpret_cast<jstring>(element.get())));
    }
    return values;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void* reserved) {
    (void)vm;
    (void)reserved;
    gSink.reset();
    gVm = nullptr;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeOpen(JNIEnv* env, jobject thiz, jstring library,
                                                   jstring installPath, jstring userProfilePath,
                                                   jobjectArray environment, jobject callback) {
    (void)thiz;
    if (env == nullptr) return 0;
    if (gVm == nullptr) {
        JavaVM* vm = nullptr;
        if (env->GetJavaVM(&vm) == JNI_OK) gVm = vm;
    }

    gSink = std::make_unique<JavaCallbackSink>(env, callback);
    if (!gSink->valid()) {
        gSink.reset();
        return 0;
    }

    const std::string libraryName = fromJavaString(env, library);
    const std::string install = fromJavaString(env, installPath);
    const std::string profile = fromJavaString(env, userProfilePath);
    const std::vector<std::string> vars = readStringArray(env, environment);

    std::string error;
    const bool opened = LokEngine::instance().open(libraryName, install, profile, vars,
                                                   gSink.get(), &error);
    if (!opened) {
        O2P_LOG_ERROR("nativeOpen failed: %s", error.c_str());
        gSink.reset();
        return 0;
    }
    return 1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeConvert(JNIEnv* env, jobject thiz, jlong handle,
                                                      jstring inputUrl, jstring outputUrl,
                                                      jstring loadOptions, jstring filterDataJson,
                                                      jint passwordWaitMs,
                                                      jint maxPasswordAttempts) {
    (void)thiz;
    if (handle == 0) return static_cast<jint>(LokResult::ENGINE_NOT_LOADED);

    const std::string input = fromJavaString(env, inputUrl);
    const std::string output = fromJavaString(env, outputUrl);
    const std::string options = fromJavaString(env, loadOptions);
    const std::string filterData = fromJavaString(env, filterDataJson);

    std::string error;
    const LokResult result = LokEngine::instance().convert(
        input, output, options, filterData, static_cast<int>(passwordWaitMs),
        static_cast<int>(maxPasswordAttempts), &error);

    if (!error.empty() && result == LokResult::OK) {
        return static_cast<jint>(LokResult::OTHER);
    }
    return static_cast<jint>(result);
}

/**
 * Runs LibreOffice's Android bootstrap (sal/android/libreofficekit-jni.c) so the
 * engine can read its runtime data straight out of the APK assets.
 *
 * The Android build hard-codes `file:///assets/program/unorc`, so `program/` and
 * `share/` MUST be resolvable from the APK; `libreofficekit_initialize` maps the
 * APK, builds the asset index and sets APP_DATA_DIR to `dataDir`.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeBootstrap(JNIEnv* env, jobject thiz,
                                                        jstring libraryName, jstring dataDir,
                                                        jstring cacheDir, jstring apkPath,
                                                        jobject assetManager) {
    (void)thiz;
    using BootstrapFn = jboolean (*)(JNIEnv*, jstring, jstring, jstring, jobject);

    // Android loads app libraries with RTLD_LOCAL, so RTLD_DEFAULT cannot see
    // them: resolve through the handle of the already-loaded payload instead.
    const std::string name = fromJavaString(env, libraryName);
    void* handle = dlopen(("lib" + name + ".so").c_str(), RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
    if (handle == nullptr) {
        handle = dlopen(name.c_str(), RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
    }
    void* symbol = handle != nullptr ? dlsym(handle, "libreofficekit_initialize") : nullptr;
    if (symbol == nullptr) {
        symbol = dlsym(RTLD_DEFAULT, "libreofficekit_initialize");
    }
    if (symbol == nullptr) {
        O2P_LOG_ERROR("libreofficekit_initialize is not exported by the payload");
        return JNI_FALSE;
    }
    auto bootstrap = reinterpret_cast<BootstrapFn>(symbol);

    // Optional: mirror upstream's redirectStdio(true) so LibreOffice's stderr and
    // SAL_LOG output land in logcat (tags "stdout"/"stderr") instead of /dev/null.
    if (std::getenv("OFFICE2PDF_LOGCAT") != nullptr) {
        using RedirectFn = void (*)(JNIEnv*, jobject, jboolean);
        auto* redirect = reinterpret_cast<RedirectFn>(
            dlsym(handle, "Java_org_libreoffice_android_Bootstrap_redirect_1stdio"));
        if (redirect == nullptr) {
            redirect = reinterpret_cast<RedirectFn>(
                dlsym(RTLD_DEFAULT, "Java_org_libreoffice_android_Bootstrap_redirect_1stdio"));
        }
        if (redirect != nullptr) {
            redirect(env, nullptr, JNI_TRUE);
        }
    }

    const jboolean result = bootstrap(env, dataDir, cacheDir, apkPath, assetManager);
    if (!result) {
        O2P_LOG_ERROR("libreofficekit_initialize failed");
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeCancel(JNIEnv* env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    (void)handle;
    LokEngine::instance().cancel();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeError(JNIEnv* env, jobject thiz, jlong handle) {
    (void)thiz;
    (void)handle;
    return toJavaString(env, LokEngine::instance().lastError());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeVersion(JNIEnv* env, jobject thiz, jlong handle) {
    (void)thiz;
    if (handle == 0) return toJavaString(env, "");
    return toJavaString(env, LokEngine::instance().version());
}

extern "C" JNIEXPORT void JNICALL
Java_com_office2pdf_nativebridge_LokJni_nativeClose(JNIEnv* env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    if (handle == 0) return;
    LokEngine::instance().close();
    gSink.reset();
}
