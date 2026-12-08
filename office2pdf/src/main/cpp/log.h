/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

#ifndef OFFICE2PDF_LOG_H
#define OFFICE2PDF_LOG_H

#ifdef __ANDROID__
#include <android/log.h>
#define O2P_LOG_ERROR(...) __android_log_print(ANDROID_LOG_ERROR, "office2pdf", __VA_ARGS__)
#define O2P_LOG_INFO(...) __android_log_print(ANDROID_LOG_INFO, "office2pdf", __VA_ARGS__)
#else
#include <cstdio>
#define O2P_LOG_ERROR(...)            \
    do {                              \
        fprintf(stderr, "[office2pdf] "); \
        fprintf(stderr, __VA_ARGS__); \
        fprintf(stderr, "\n");        \
    } while (0)
#define O2P_LOG_INFO(...) O2P_LOG_ERROR(__VA_ARGS__)
#endif

#endif  // OFFICE2PDF_LOG_H
