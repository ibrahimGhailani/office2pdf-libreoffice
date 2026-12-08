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
    alias(libs.plugins.kotlin.jvm)
}

/**
 * Generates the test documents used by both the JVM suite and the instrumented
 * tests. Apache POI can emit plain and password-protected OOXML/legacy binaries
 * independently of office2pdf, which makes it a trustworthy offline oracle.
 *
 * Nothing here is ever shipped: fixtures are written into build directories.
 */
dependencies {
    implementation(libs.poi)
    implementation(libs.poi.ooxml)
    implementation(libs.poi.scratchpad)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}

kotlin {
    jvmToolchain(17)
}

val fixturesDir = rootProject.layout.buildDirectory.dir("fixtures")

val exportFixtures by tasks.registering(JavaExec::class) {
    group = "build"
    description = "Writes plain and encrypted fixtures into build/fixtures."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.office2pdf.fixtures.ExportTaskKt")
    args(fixturesDir.get().asFile.absolutePath)
    outputs.dir(fixturesDir)
}
