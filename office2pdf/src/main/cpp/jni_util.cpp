/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#include "jni_util.h"

namespace office2pdf {

std::string fromJavaString(JNIEnv* env, jstring value) {
    if (value == nullptr) return std::string();
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        env->ExceptionClear();
        return std::string();
    }
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

jstring toJavaString(JNIEnv* env, const std::string& value, bool nullForEmpty) {
    if (value.empty() && nullForEmpty) return nullptr;
    return env->NewStringUTF(value.c_str());
}

AttachGuard::AttachGuard(JavaVM* vm) : vm_(vm) {
    if (vm_ == nullptr) return;
    const jint status = vm_->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
    if (status == JNI_OK) {
        attached_ = false;
        return;
    }
    if (status == JNI_EDETACHED) {
#if defined(__ANDROID__)
        const jint attached = vm_->AttachCurrentThread(&env_, nullptr);
#else
        const jint attached = vm_->AttachCurrentThread(reinterpret_cast<void**>(&env_), nullptr);
#endif
        if (attached == JNI_OK) {
            attached_ = true;
        } else {
            env_ = nullptr;
        }
    } else {
        env_ = nullptr;
    }
}

AttachGuard::~AttachGuard() {
    if (attached_ && vm_ != nullptr) {
        vm_->DetachCurrentThread();
    }
}

}  // namespace office2pdf
