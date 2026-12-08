/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

plugins {
    alias(libs.plugins.android.library)
}

/**
 * Packages `libmock_lok.so` so instrumented tests can exercise the real JNI
 * bridge and the Kotlin engine without the 187 MB LibreOffice payload.
 *
 * The library is built from `native/mock-lok`, the same source the host JVM
 * tests use, against the vendored upstream headers.
 */
android {
    namespace = "com.office2pdf.nativemock"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        val abis = (providers.gradleProperty("office2pdf.payloadAbis").orNull ?: "arm64-v8a")
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        ndk { abiFilters += abis }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                )
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            pickFirsts += "**/libc++_shared.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
