# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Host (macOS/Linux) build of the very same bridge sources plus the mock
# LibreOfficeKit library. Used by `testDebugUnitTest` so real JNI marshalling is
# covered without the Android NDK and without the 187 MB LibreOffice payload.

cmake_minimum_required(VERSION 3.22.1)

project(office2pdf_host_jni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT DEFINED JAVA_HOME)
    message(FATAL_ERROR "JAVA_HOME must point at a JDK 17 home directory")
endif()

set(OFFICE2PDF_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../.." CACHE PATH "Project root")
set(LOK_HEADERS_DIR "${OFFICE2PDF_ROOT}/office2pdf/src/main/cpp/lok_headers" CACHE PATH "")
set(BRIDGE_DIR "${OFFICE2PDF_ROOT}/office2pdf/src/main/cpp" CACHE PATH "")
set(MOCK_DIR "${OFFICE2PDF_ROOT}/native/mock-lok/src" CACHE PATH "")

set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")

add_library(office2pdf_jni SHARED
    "${BRIDGE_DIR}/jni_bridge.cpp"
    "${BRIDGE_DIR}/jni_util.cpp"
    "${BRIDGE_DIR}/lok_api.cpp"
    "${BRIDGE_DIR}/lok_engine.cpp"
)

target_include_directories(office2pdf_jni PRIVATE
    "${BRIDGE_DIR}"
    "${LOK_HEADERS_DIR}"
    "${JAVA_HOME}/include"
)

if(APPLE)
    target_include_directories(office2pdf_jni PRIVATE "${JAVA_HOME}/include/darwin")
    target_link_libraries(office2pdf_jni "-framework CoreFoundation" dl)
else()
    target_include_directories(office2pdf_jni PRIVATE "${JAVA_HOME}/include/linux")
    target_link_libraries(office2pdf_jni dl)
endif()

target_compile_definitions(office2pdf_jni PRIVATE LOK_USE_UNSTABLE_API=1)
target_compile_options(office2pdf_jni PRIVATE -Wall -Wextra -Werror)

add_library(mock_lok SHARED "${MOCK_DIR}/lok_mock.cpp")
target_include_directories(mock_lok PRIVATE "${LOK_HEADERS_DIR}")
target_compile_definitions(mock_lok PRIVATE LOK_USE_UNSTABLE_API=1)
target_compile_options(mock_lok PRIVATE -Wall -Wextra -Werror)

if(APPLE)
    set_target_properties(office2pdf_jni mock_lok PROPERTIES
        INSTALL_RPATH "@loader_path"
        BUILD_WITH_INSTALL_RPATH TRUE
        MACOSX_RPATH TRUE
    )
endif()
