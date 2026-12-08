/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

/*
 * The small distribution app: a plain XML/Views UI with no Compose, Material or
 * AppCompat on the classpath, so its dex contributes ~0.2 MB compressed instead
 * of the Compose sample's ~1 MB. `:sample` stays the development/demo app.
 */
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.office2pdf.lite"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.office2pdf.lite"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 2
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Only arm64-v8a has a LibreOfficeKit payload.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        // Same fallback as :sample — an installable release with no key in git.
        // Pass -Poffice2pdf.release.storeFile/-Poffice2pdf.release.storePassword
        // (and optionally keyAlias/keyPassword) for a real distribution key.
        val storePath = providers.gradleProperty("office2pdf.release.storeFile").orNull
        if (!storePath.isNullOrBlank()) {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = providers.gradleProperty("office2pdf.release.storePassword").orNull
                keyAlias = providers.gradleProperty("office2pdf.release.keyAlias").orNull
                    ?: "office2pdf"
                keyPassword = providers.gradleProperty("office2pdf.release.keyPassword").orNull
                    ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo {
                include = false
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // TODO(release): a Play-uploadable build must use a real upload key.
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        // LibreOffice 26.2 reads `program/` and `share/` via AAssetManager_open
        // (which supports DEFLATED APK entries). Keep only `assets/unpack.pak`
        // STORED because it is already solid Brotli-11 compressed.
        noCompress += listOf("pak")
        // The extract-on-demand tree ships from the library as the single
        // Brotli-compressed `assets/unpack.pak`; the raw directory is a build input only.
        ignoreAssetsPattern = "unpack"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            // LibreOffice resolves its modules from <dataDir>/lib, so the
            // libraries must be extracted (and then mirrored by the engine).
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                // Already shipped inside assets/unpack.pak under licenses/MPL-2.0.txt;
                // the published :office2pdf AAR still retains META-INF/MPL-2.0.txt.
                "META-INF/MPL-2.0.txt",
                "kotlin/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }

    lint {
        // The lite app has no baseline; keep release-blocking checks on.
        abortOnError = true
    }
}

dependencies {
    implementation(project(":office2pdf"))
    // FileProvider (share sheet) + the coroutines Main dispatcher for the UI
    // scope. Nothing else: no Compose, no Material, no AppCompat, no lifecycle.
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // Test-only: a deterministic two-finger pinch that adb cannot inject.
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
