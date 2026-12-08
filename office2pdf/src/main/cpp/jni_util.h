/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#ifndef OFFICE2PDF_JNI_UTIL_H
#define OFFICE2PDF_JNI_UTIL_H

#include <jni.h>

#include <string>

namespace office2pdf {

/** RAII wrapper around a local reference created by this frame (never adopts a borrowed ref). */
class ScopedLocalRef {
  public:
    ScopedLocalRef(JNIEnv* env, jobject ref) : env_(env), ref_(ref) {}
    ~ScopedLocalRef() {
        if (ref_ != nullptr && env_ != nullptr) env_->DeleteLocalRef(ref_);
    }
    ScopedLocalRef(const ScopedLocalRef&) = delete;
    ScopedLocalRef& operator=(const ScopedLocalRef&) = delete;

    jobject get() const { return ref_; }
    explicit operator bool() const { return ref_ != nullptr; }

  private:
    JNIEnv* env_;
    jobject ref_;
};

/** Converts a Java string to UTF-8; returns an empty string for null. */
std::string fromJavaString(JNIEnv* env, jstring value);

/** Creates a Java string from UTF-8; returns null for empty input when nullForEmpty is set. */
jstring toJavaString(JNIEnv* env, const std::string& value, bool nullForEmpty = false);

/**
 * Attaches the current native thread to the JVM if needed.
 *
 * LibreOfficeKit invokes callbacks on either the calling thread (password,
 * progress) or its own worker threads; both must be attached before entering
 * Java. Detaching is skipped for threads that were already attached.
 */
class AttachGuard {
  public:
    explicit AttachGuard(JavaVM* vm);
    ~AttachGuard();

    AttachGuard(const AttachGuard&) = delete;
    AttachGuard& operator=(const AttachGuard&) = delete;

    JNIEnv* env() const { return env_; }
    bool valid() const { return env_ != nullptr; }

  private:
    JavaVM* vm_;
    JNIEnv* env_ = nullptr;
    bool attached_ = false;
};

}  // namespace office2pdf

#endif  // OFFICE2PDF_JNI_UTIL_H
