# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Android build of liboffice2pdf_jni.so.
#
# The bridge never links against the LibreOfficeKit payload: the entry points
# are resolved with dlopen/dlsym at runtime so the AAR stays tiny and the same
# sources build for the host JVM tests (see native/host-cmake).

cmake_minimum_required(VERSION 3.22.1)

project(office2pdf_jni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(LOK_HEADERS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/lok_headers" CACHE PATH "Vendored LibreOfficeKit headers")

add_library(office2pdf_jni SHARED
    jni_bridge.cpp
    jni_util.cpp
    lok_api.cpp
    lok_engine.cpp
)

target_include_directories(office2pdf_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${LOK_HEADERS_DIR}"
)

# The vendored headers expose LOK_CALLBACK_* / LOK_FEATURE_* only behind
# LOK_USE_UNSTABLE_API. It is enabled for every translation unit that includes
# them (bridge + mock) so the struct layouts stay identical.
target_compile_definitions(office2pdf_jni PRIVATE LOK_USE_UNSTABLE_API=1)

target_compile_options(office2pdf_jni PRIVATE
    -fvisibility=hidden
    -Wall
    -Wextra
    -Werror
)

set_target_properties(office2pdf_jni PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
    OUTPUT_NAME office2pdf_jni
)

# Android 15+ can run processes with 16 KB pages (and some 16 KB-only devices
# reject anything else). Every PT_LOAD segment of every shipped shared object
# must be aligned to 0x4000, otherwise the platform reports
# "ELF alignment check failed" and refuses to install/run the APK.
#
# The NDK r27 default is still 4 KB (`-z max-page-size=4096`), unlike r28. Set
# both linker page-size flags explicitly. `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES`
# (passed from build.gradle.kts) contributes the same flags through the NDK
# toolchain; repeating them is harmless and keeps a bare CMake invocation
# correct too.
if(ANDROID)
    target_link_options(office2pdf_jni PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
    )
endif()

# libc++_shared is required because the LibreOfficeKit payload links against it
# and C++ objects never cross the boundary (plain structs / const char* only).
set_target_properties(office2pdf_jni PROPERTIES ANDROID_STL c++_shared)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(office2pdf_jni
    ${log-lib}
    ${android-lib}
    dl
)
