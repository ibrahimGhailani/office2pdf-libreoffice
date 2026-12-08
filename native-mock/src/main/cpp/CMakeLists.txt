# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Builds libmock_lok.so from the shared mock source used by the host JVM tests.

cmake_minimum_required(VERSION 3.22.1)

project(mock_lok CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(OFFICE2PDF_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." CACHE PATH "")
set(LOK_HEADERS_DIR "${OFFICE2PDF_ROOT}/office2pdf/src/main/cpp/lok_headers" CACHE PATH "")

add_library(mock_lok SHARED "${OFFICE2PDF_ROOT}/native/mock-lok/src/lok_mock.cpp")

target_include_directories(mock_lok PRIVATE "${LOK_HEADERS_DIR}")
target_compile_definitions(mock_lok PRIVATE LOK_USE_UNSTABLE_API=1)
target_compile_options(mock_lok PRIVATE -Wall -Wextra -Werror)

set_target_properties(mock_lok PROPERTIES
    OUTPUT_NAME mock_lok
    ANDROID_STL c++_shared
)

# NDK r27 still emits 4 KB-aligned LOAD segments by default. The mock ships in
# the instrumented-test APK, so it must pass the same 16 KB page-size
# compatibility check as production libraries (see the bridge CMakeLists).
if(ANDROID)
    target_link_options(mock_lok PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
    )
endif()
