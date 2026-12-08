/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.gradle.api.tasks.bundling.ZipEntryCompression
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    id("kotlin-parcelize")
    `maven-publish`
}

val libraryVersion = "1.0.0"

val payloadAbis: List<String> = (providers.gradleProperty("office2pdf.payloadAbis").orNull
    ?: "arm64-v8a")
    .split(',')
    .map { it.trim() }
    .filter { it.isNotEmpty() }

val skipNative: Boolean =
    providers.gradleProperty("office2pdf.skipNative").orNull?.toBoolean() ?: false
val allowThinAar: Boolean =
    providers.gradleProperty("office2pdf.allowThinAar").orNull?.toBoolean() ?: false

/**
 * Legacy NSS/NSPR/SQLite libraries required whenever `liblo-native-code.so`
 * lists `libnss3.so` in `DT_NEEDED` (upstream F-Droid and Phase 1 NSS builds).
 */
val legacyNssPayloadLibs = listOf(
    "libnspr4.so",
    "libnss3.so",
    "libnssckbi.so",
    "libnssdbm3.so",
    "libnssutil3.so",
    "libplc4.so",
    "libplds4.so",
    "libsmime3.so",
    "libsoftokn3.so",
    "libfreebl3.so",
    "libssl3.so",
    "libsqlite3.so",
)

/**
 * Standard Android system / NDK-provided libraries excluded from `jniLibs`
 * presence enforcement when `liblo-native-code.so` is built without NSS.
 */
val androidSystemLibs = setOf(
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libz.so",
    "libandroid.so",
    "libjnigraphics.so",
    "libOpenSLES.so",
    "libEGL.so",
    "libGLESv2.so",
    "libstdc++.so",
    "libc++_shared.so",
)

/* ------------------------------------------------------------------------- */
/* Payload packaging: solid Brotli-11 STORED zip for the unpack tree          */
/* ------------------------------------------------------------------------- */

/**
 * Locates a `brotli` executable on the host for solid Brotli-11 compression of
 * `assets/unpack.pak`. Returns null when unavailable so contributor builds can
 * fall back to a plain DEFLATED zip (auto-detected by `AssetPayloadSource`).
 */
fun findBrotliExecutable(): File? {
    val candidates = buildList {
        System.getenv("BROTLI")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
        add(File("/opt/homebrew/bin/brotli"))
        add(File("/usr/local/bin/brotli"))
        add(File("/usr/bin/brotli"))
        System.getenv("PATH")
            ?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }
            ?.forEach { dir -> add(File(dir, "brotli")) }
    }
    return candidates.firstOrNull { it.isFile && it.canExecute() }
}

/**
 * Everything under `assets/unpack` (`program/` rdb files, `etc/`, `user/` fonts,
 * `licenses/`) is extracted into app storage at runtime. Packing the tree as a
 * deterministic STORED zip (`packUnpackPayloadRaw`, excluding the duplicate
 * `manifest.json` already shipped as `assets/unpack-manifest.json`) and
 * compressing the whole container with Brotli-11 (`packUnpackPayload`) exploits
 * cross-file redundancy across TTFs and RDBs while `RuntimeAssetManager` keeps
 * verifying each file (size + sha256) against the manifest.
 *
 * The raw tree is *not* packaged: `androidResources.ignoreAssetsPattern`
 * drops the `unpack` directory from the AAR/APK, and `packUnpackPayload` +
 * `copyUnpackManifest` are the only producers of what ships instead.
 */
val unpackSourceDir: File = file("src/main/assets/unpack")
val packedUnpackRawDir = layout.buildDirectory.dir("generated/packedUnpackRaw")
val packedUnpackDir = layout.buildDirectory.dir("generated/packedUnpack")

val packUnpackPayloadRaw = tasks.register<Zip>("packUnpackPayloadRaw") {
    group = "build"
    description = "Packs assets/unpack into a deterministic STORED zip for Brotli-11 compression."
    onlyIf { unpackSourceDir.isDirectory }
    from(unpackSourceDir) {
        // Shipped separately as assets/unpack-manifest.json; RuntimeAssetManager
        // writes manifest.json itself after extracting manifest.files.
        exclude("manifest.json")
    }
    archiveFileName = "unpack.zip"
    destinationDirectory = packedUnpackRawDir
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    entryCompression = ZipEntryCompression.STORED
}

val packUnpackPayload = tasks.register("packUnpackPayload") {
    group = "build"
    description = "Compresses unpack.zip with Brotli-11 into assets/unpack.pak (DEFLATED zip fallback if brotli is absent)."
    dependsOn(packUnpackPayloadRaw)
    val rawZipProvider = packUnpackPayloadRaw.flatMap { it.archiveFile }
    val outPakProvider = packedUnpackDir.map { it.file("unpack.pak") }
    onlyIf { unpackSourceDir.isDirectory }
    inputs.files(rawZipProvider)
    inputs.property("brotliAvailable", providers.provider { findBrotliExecutable() != null })
    outputs.file(outPakProvider)
    doLast {
        val rawZip = rawZipProvider.get().asFile
        val outPak = outPakProvider.get().asFile
        outPak.parentFile.mkdirs()
        val brotli = findBrotliExecutable()
        if (brotli != null) {
            val process = ProcessBuilder(
                brotli.absolutePath, "-q", "11", "-f", "-o", outPak.absolutePath, rawZip.absolutePath,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw GradleException(
                    "brotli failed (exit $exitCode) compressing ${rawZip.name}:\n$output",
                )
            }
            logger.lifecycle(
                "packUnpackPayload: ${rawZip.length()} B STORED zip -> ${outPak.length()} B Brotli-11 (${brotli.absolutePath})",
            )
        } else {
            logger.warn(
                "brotli CLI not found (checked BROTLI env, /opt/homebrew/bin, /usr/local/bin, /usr/bin, PATH); " +
                    "falling back to DEFLATED zip for assets/unpack.pak.",
            )
            ZipFile(rawZip).use { sourceZip ->
                ZipOutputStream(outPak.outputStream().buffered()).use { zipOut ->
                    zipOut.setLevel(Deflater.BEST_COMPRESSION)
                    sourceZip.entries().asSequence().forEach { entry ->
                        zipOut.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                        if (!entry.isDirectory) {
                            sourceZip.getInputStream(entry).use { it.copyTo(zipOut) }
                        }
                        zipOut.closeEntry()
                    }
                }
            }
        }
    }
}

/** The manifest must stay readable without inflating the payload (engineStatus). */
val copyUnpackManifest = tasks.register<Copy>("copyUnpackManifest") {
    group = "build"
    description = "Copies assets/unpack/manifest.json to assets/unpack-manifest.json."
    val source = File(unpackSourceDir, "manifest.json")
    onlyIf { source.isFile }
    from(source)
    rename { "unpack-manifest.json" }
    into(packedUnpackDir)
}

android {
    namespace = "com.office2pdf"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += payloadAbis
        }
        if (!skipNative) {
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DANDROID_STL=c++_shared",
                        // NDK r27 still defaults to a 4 KB max page size (r28
                        // flipped the default). Ask the toolchain for 16 KB
                        // LOAD alignment in addition to the explicit linker
                        // flags in src/main/cpp/CMakeLists.txt.
                        "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    )
                    cppFlags += "-std=c++17"
                }
            }
        }
    }

    if (!skipNative) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // LibreOffice 26.2 reads `assets/program/` and `assets/share/` via
        // `AAssetManager_open`, which supports DEFLATED APK entries (matching
        // upstream F-Droid APKs). Keep only `assets/unpack.pak` STORED because
        // it is already solid Brotli-11 compressed, avoiding double-compression
        // overhead.
        noCompress += listOf("pak")
        // The extract-on-demand tree ships as `assets/unpack.pak`
        // (packUnpackPayload); the raw `assets/unpack/` directory on disk is a
        // build/test input only and must never be packaged. Only the exact
        // directory name is filtered, so `unpack.pak` and
        // `unpack-manifest.json` are unaffected.
        ignoreAssetsPattern = "unpack"
    }

    packaging {
        jniLibs {
            // The payload links libc++_shared; the NDK provides it for our bridge.
            pickFirsts += "**/libc++_shared.so"
            // LibreOffice resolves modules from <dataDir>/lib, so the .so files
            // must be extracted. Alignment is checked on the *ELF* level by
            // `verify16KbElfAlignment` (zipalign -P 16 only covers uncompressed
            // entries and therefore cannot see extracted libraries).
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            all {
                it.systemProperty("office2pdf.hostJniDir", layout.buildDirectory.dir("host-jni/lib").get().asFile.absolutePath)
                it.systemProperty("office2pdf.projectRoot", rootProject.projectDir.absolutePath)
                it.systemProperty(
                    "office2pdf.payloadDir",
                    file("src/main/assets/unpack").absolutePath,
                )
                it.systemProperty(
                    "office2pdf.fixturesDir",
                    rootProject.layout.buildDirectory.dir("fixtures").get().asFile.absolutePath,
                )
                it.maxHeapSize = "2g"
            }
        }
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }

    sourceSets["androidTest"].assets.srcDir(rootProject.layout.buildDirectory.dir("fixtures"))

    sourceSets["main"].apply {
        // Licenses land in classes.jar/META-INF and are also injected at AAR root.
        resources.srcDir("src/main/resources")
        // `assets/unpack.pak` + `assets/unpack-manifest.json` replace the raw
        // `assets/unpack/` tree (which ignoreAssetsPattern drops).
        assets.srcDir(packedUnpackDir)
    }
}

// Everything that packages or models assets reads the generated pack, so the
// producer must run first (the directory provider carries no task dependency).
tasks.matching {
    it.name.contains("assets", ignoreCase = true) || it.name.contains("lint", ignoreCase = true)
}.configureEach {
    dependsOn(packUnpackPayload, copyUnpackManifest)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.brotli.dec)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.pdfbox)
    testImplementation(project(":fixtures"))

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(project(":native-mock"))
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.office2pdf"
            artifactId = "office2pdf"
            version = libraryVersion
            afterEvaluate {
                from(components["release"])
            }
            pom {
                name.set("office2pdf")
                description.set(
                    "On-device Office-to-PDF conversion for Android powered by LibreOfficeKit.",
                )
                url.set("https://github.com/office2pdf/office2pdf-android")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("office2pdf")
                        name.set("office2pdf contributors")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/office2pdf/office2pdf-android.git")
                    developerConnection.set("scm:git:ssh://git@github.com/office2pdf/office2pdf-android.git")
                    url.set("https://github.com/office2pdf/office2pdf-android")
                }
            }
        }
    }
}

/* ------------------------------------------------------------------------- */
/* Toolchain helpers                                                          */
/* ------------------------------------------------------------------------- */

fun androidSdkDir(): File {
    val localProperties = rootProject.file("local.properties")
    if (localProperties.isFile) {
        val properties = Properties()
        localProperties.inputStream().use { properties.load(it) }
        properties.getProperty("sdk.dir")?.let { return File(it) }
    }
    System.getenv("ANDROID_HOME")?.let { return File(it) }
    System.getenv("ANDROID_SDK_ROOT")?.let { return File(it) }
    return File(System.getProperty("user.home"), "Library/Android/sdk")
}

/**
 * The 20 Office-metric fonts, shared with `FontPack.REQUIRED_FILES` and
 * `native/scripts/verify-payload.sh` so all three gates agree.
 */
val requiredFontFiles: List<String> =
    rootProject.file("office2pdf/src/main/resources/com/office2pdf/payload-fonts.txt")
        .readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }

val hostCmake: File = File(androidSdkDir(), "cmake/3.22.1/bin/cmake")
val javaHome: String = System.getenv("JAVA_HOME") ?: System.getProperty("java.home")
val hostJniDir: File = layout.buildDirectory.dir("host-jni").get().asFile

/* ------------------------------------------------------------------------- */
/* Host JNI build (JVM tests)                                                 */
/* ------------------------------------------------------------------------- */

val configureHostJni = tasks.register<Exec>("configureHostJni") {
    group = "verification"
    description = "Configures the host build of liboffice2pdf_jni + libmock_lok for JVM tests."
    workingDir = rootProject.projectDir
    inputs.files(
        rootProject.file("native/host-cmake/CMakeLists.txt"),
        fileTree(rootProject.file("office2pdf/src/main/cpp")) { include("**/*.h", "**/*.hpp", "**/*.cpp") },
        fileTree(rootProject.file("native/mock-lok/src")) { include("**/*.cpp") },
    )
    outputs.file(File(hostJniDir, "CMakeCache.txt"))
    commandLine(
        hostCmake.absolutePath,
        "-S", rootProject.file("native/host-cmake").absolutePath,
        "-B", hostJniDir.absolutePath,
        "-DCMAKE_CXX_COMPILER=/usr/bin/clang++",
        "-DJAVA_HOME=$javaHome",
        "-DCMAKE_BUILD_TYPE=Release",
    )
    onlyIf { hostCmake.isFile }
}

val buildHostJni = tasks.register<Exec>("buildHostJni") {
    group = "verification"
    description = "Builds the host JNI bridge and mock LibreOfficeKit used by testDebugUnitTest."
    dependsOn(configureHostJni)
    workingDir = rootProject.projectDir
    val dylibSuffix = if (System.getProperty("os.name").lowercase().contains("mac")) "dylib" else "so"

    // Declare the C++ sources as inputs: without them Gradle keeps this Exec task
    // UP-TO-DATE after an edit and the JVM suite silently runs against a stale
    // bridge (which can hide or invent failures).
    inputs.files(
        fileTree(file("src/main/cpp")) {
            include("**/*.h", "**/*.hpp", "**/*.c", "**/*.cpp", "**/*.txt", "**/*.cmake")
        },
        fileTree(rootProject.file("native/mock-lok")) {
            include("**/*.h", "**/*.hpp", "**/*.c", "**/*.cpp", "**/*.txt", "**/*.cmake")
        },
        rootProject.file("native/host-cmake/CMakeLists.txt"),
    )
    outputs.file(File(hostJniDir, "lib/liboffice2pdf_jni.$dylibSuffix"))
    outputs.file(File(hostJniDir, "lib/libmock_lok.$dylibSuffix"))
    commandLine(hostCmake.absolutePath, "--build", hostJniDir.absolutePath)
    onlyIf { hostCmake.isFile }
}

tasks.withType<Test>().configureEach {
    if (hostCmake.isFile) dependsOn(buildHostJni)
}

/* ------------------------------------------------------------------------- */
/* Guards                                                                     */
/* ------------------------------------------------------------------------- */

val verifyPureKotlin = tasks.register("verifyPureKotlin") {
    group = "verification"
    description = "Fails when the probe/pdf/fonts/runtime/internal packages import android.*."
    val root = file("src/main/kotlin/com/office2pdf")
    val purePackages = listOf("probe", "pdf", "fonts", "runtime", "internal")
    inputs.dir(root)
    doLast {
        val violations = mutableListOf<String>()
        purePackages.forEach { pkg ->
            val dir = File(root, pkg)
            if (!dir.isDirectory) return@forEach
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { source ->
                source.readLines().forEachIndexed { index, line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("import android.") ||
                        (trimmed.contains("android.") && !trimmed.startsWith("*") && !trimmed.startsWith("//"))
                    ) {
                        violations += "${source.relativeTo(root)}:${index + 1}: $trimmed"
                    }
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Pure-Kotlin layer must not depend on Android:\n" + violations.joinToString("\n"),
            )
        }
    }
}

/** ELF identity plus the alignment of every `PT_LOAD` program header. */
data class ElfInfo(
    val is64Bit: Boolean,
    val machine: Int,
    /** `p_align` of every `PT_LOAD` segment, in program-header order. */
    val loadAligns: List<Long>,
) {
    /** Smallest `PT_LOAD` alignment, or 0 when the file has no loadable segment. */
    val minLoadAlign: Long get() = loadAligns.filter { it > 0 }.minOrNull() ?: 0L
}

fun readUInt(bytes: ByteArray, offset: Int, width: Int): Long {
    var value = 0L
    for (i in 0 until width) {
        value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
    }
    return value
}

private data class ElfHeader(
    val is64: Boolean,
    val machine: Int,
    val phoff: Long,
    val shoff: Long,
    val phentsize: Int,
    val phnum: Int,
    val shentsize: Int,
    val shnum: Int,
)

private fun parseElfHeader(bytes: ByteArray): ElfHeader? {
    if (bytes.size < 52) return null
    if (bytes[0] != 0x7F.toByte() || bytes[1] != 'E'.code.toByte() ||
        bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte()
    ) {
        return null
    }
    val is64 = bytes[4].toInt() == 2
    if (is64 && bytes.size < 64) return null
    return ElfHeader(
        is64 = is64,
        machine = readUInt(bytes, 18, 2).toInt(),
        phoff = if (is64) readUInt(bytes, 0x20, 8) else readUInt(bytes, 0x1C, 4),
        shoff = if (is64) readUInt(bytes, 0x28, 8) else readUInt(bytes, 0x20, 4),
        phentsize = readUInt(bytes, if (is64) 0x36 else 0x2A, 2).toInt(),
        phnum = readUInt(bytes, if (is64) 0x38 else 0x2C, 2).toInt(),
        shentsize = readUInt(bytes, if (is64) 0x3A else 0x2E, 2).toInt(),
        shnum = readUInt(bytes, if (is64) 0x3C else 0x30, 2).toInt(),
    )
}

private fun parseElfProgramHeaders(bytes: ByteArray, header: ElfHeader): ElfInfo {
    val alignments = mutableListOf<Long>()
    if (header.phentsize > 0 && header.phnum > 0) {
        for (index in 0 until header.phnum) {
            val offset = header.phoff + index.toLong() * header.phentsize
            if (offset < 0 || offset + header.phentsize > bytes.size) break
            val at = offset.toInt()
            if (readUInt(bytes, at, 4) != 1L) continue // PT_LOAD
            alignments += if (header.is64) readUInt(bytes, at + 48, 8)
            else readUInt(bytes, at + 28, 4)
        }
    }
    return ElfInfo(header.is64, header.machine, alignments)
}

/** Bytes needed to cover the whole program-header table (headers live near the start). */
private fun programHeaderBytes(header: ElfHeader): Int {
    if (header.phentsize <= 0 || header.phnum <= 0) return 64
    val end = header.phoff + header.phnum.toLong() * header.phentsize
    if (end < 0 || end > 1L shl 20) {
        throw GradleException("implausible ELF program-header table ($end bytes)")
    }
    return maxOf(64, end.toInt())
}

private fun InputStream.readAtMost(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var read = 0
    while (read < limit) {
        val count = read(buffer, read, limit - read)
        if (count < 0) break
        read += count
    }
    return buffer.copyOf(read)
}

/** Reads `e_machine` and every `PT_LOAD.p_align` without loading the whole file. */
fun readElf(file: File): ElfInfo? {
    if (!file.isFile || file.length() < 52) return null
    RandomAccessFile(file, "r").use { raf ->
        val head = ByteArray(64)
        val headSize = minOf(head.size.toLong(), file.length()).toInt()
        raf.readFully(head, 0, headSize)
        val header = parseElfHeader(head) ?: return null
        val bytes = ByteArray(programHeaderBytes(header))
        raf.seek(0)
        val size = minOf(bytes.size.toLong(), file.length()).toInt()
        raf.readFully(bytes, 0, size)
        return parseElfProgramHeaders(bytes.copyOf(size), header)
    }
}

/** Same as [readElf], for a `.so` entry inside an AAR/APK zip. */
fun readElf(zip: ZipFile, entry: ZipEntry): ElfInfo? {
    val head = zip.getInputStream(entry).use { it.readAtMost(64) }
    val header = parseElfHeader(head) ?: return null
    val bytes = zip.getInputStream(entry).use { it.readAtMost(programHeaderBytes(header)) }
    if (bytes.size < programHeaderBytes(header)) return null
    return parseElfProgramHeaders(bytes, header)
}

private fun extractDtNeededStrings(
    dynBytes: ByteArray,
    strtabBytes: ByteArray,
    is64: Boolean,
): List<String> {
    val entSize = if (is64) 16 else 8
    val needed = mutableListOf<String>()
    var off = 0
    while (off + entSize <= dynBytes.size) {
        val tag = if (is64) readUInt(dynBytes, off, 8) else readUInt(dynBytes, off, 4)
        val value = if (is64) readUInt(dynBytes, off + 8, 8) else readUInt(dynBytes, off + 4, 4)
        if (tag == 0L) break // DT_NULL
        if (tag == 1L && value >= 0L && value < strtabBytes.size) { // DT_NEEDED
            val start = value.toInt()
            var end = start
            while (end < strtabBytes.size && strtabBytes[end] != 0.toByte()) end++
            val name = String(strtabBytes, start, end - start, Charsets.UTF_8)
                .substringAfterLast('/')
            if (name.isNotEmpty()) needed += name
        }
        off += entSize
    }
    return needed
}

/**
 * Reads `DT_NEEDED` library basenames from an ELF shared object via `PT_DYNAMIC`
 * (+ `DT_STRTAB` mapped through `PT_LOAD`) with `SHT_DYNAMIC` section fallback,
 * using `RandomAccessFile` without loading the whole binary into memory.
 */
fun readElfDtNeeded(file: File): List<String>? {
    if (!file.isFile || file.length() < 52) return null
    val fileLen = file.length()
    RandomAccessFile(file, "r").use { raf ->
        val head = ByteArray(64)
        raf.readFully(head, 0, minOf(head.size.toLong(), fileLen).toInt())
        val header = parseElfHeader(head) ?: return null

        val loads = mutableListOf<Triple<Long, Long, Long>>() // vaddr, offset, filesz
        var dynOff = -1L
        var dynSz = 0L
        if (header.phoff > 0 && header.phentsize > 0 && header.phnum > 0) {
            val phBytesLen = header.phnum.toLong() * header.phentsize
            if (phBytesLen in 1..(1L shl 20) && header.phoff + phBytesLen <= fileLen) {
                val phBytes = ByteArray(phBytesLen.toInt())
                raf.seek(header.phoff)
                raf.readFully(phBytes)
                for (index in 0 until header.phnum) {
                    val at = index * header.phentsize
                    val pType = readUInt(phBytes, at, 4)
                    val pOffset = if (header.is64) readUInt(phBytes, at + 8, 8) else readUInt(phBytes, at + 4, 4)
                    val pVaddr = if (header.is64) readUInt(phBytes, at + 16, 8) else readUInt(phBytes, at + 8, 4)
                    val pFilesz = if (header.is64) readUInt(phBytes, at + 32, 8) else readUInt(phBytes, at + 16, 4)
                    when (pType) {
                        1L -> loads += Triple(pVaddr, pOffset, pFilesz) // PT_LOAD
                        2L -> { // PT_DYNAMIC
                            dynOff = pOffset
                            dynSz = pFilesz
                        }
                    }
                }
            }
        }

        if (dynOff >= 0 && dynSz in 1..(16L shl 20) && dynOff + dynSz <= fileLen) {
            val dynBytes = ByteArray(dynSz.toInt())
            raf.seek(dynOff)
            raf.readFully(dynBytes)
            val entSize = if (header.is64) 16 else 8
            var strtabVa: Long? = null
            var strsz: Long? = null
            var off = 0
            while (off + entSize <= dynBytes.size) {
                val tag = if (header.is64) readUInt(dynBytes, off, 8) else readUInt(dynBytes, off, 4)
                val value = if (header.is64) readUInt(dynBytes, off + 8, 8) else readUInt(dynBytes, off + 4, 4)
                if (tag == 0L) break
                if (tag == 5L) strtabVa = value // DT_STRTAB
                if (tag == 10L) strsz = value // DT_STRSZ
                off += entSize
            }
            if (strtabVa != null) {
                for ((va, fo, fs) in loads) {
                    if (strtabVa >= va && strtabVa < va + fs) {
                        val strtabOff = fo + (strtabVa - va)
                        val maxLen = strsz ?: (fs - (strtabVa - va))
                        val toRead = minOf(maxLen, minOf(fileLen - strtabOff, 16L shl 20))
                        if (strtabOff >= 0 && toRead > 0) {
                            val strtabBytes = ByteArray(toRead.toInt())
                            raf.seek(strtabOff)
                            raf.readFully(strtabBytes)
                            return extractDtNeededStrings(dynBytes, strtabBytes, header.is64)
                        }
                    }
                }
            }
        }

        if (header.shoff > 0 && header.shentsize > 0 && header.shnum > 0) {
            val shBytesLen = header.shnum.toLong() * header.shentsize
            if (shBytesLen in 1..(1L shl 20) && header.shoff + shBytesLen <= fileLen) {
                val shBytes = ByteArray(shBytesLen.toInt())
                raf.seek(header.shoff)
                raf.readFully(shBytes)
                for (index in 0 until header.shnum) {
                    val at = index * header.shentsize
                    val shType = readUInt(shBytes, at + 4, 4)
                    if (shType != 6L) continue // SHT_DYNAMIC
                    val shOffset = if (header.is64) readUInt(shBytes, at + 24, 8) else readUInt(shBytes, at + 16, 4)
                    val shSize = if (header.is64) readUInt(shBytes, at + 32, 8) else readUInt(shBytes, at + 20, 4)
                    val shLink = if (header.is64) readUInt(shBytes, at + 40, 4).toInt() else readUInt(shBytes, at + 24, 4).toInt()
                    if (shLink in 0 until header.shnum &&
                        shSize in 1..(16L shl 20) &&
                        shOffset + shSize <= fileLen
                    ) {
                        val linkAt = shLink * header.shentsize
                        val strOffset = if (header.is64) readUInt(shBytes, linkAt + 24, 8) else readUInt(shBytes, linkAt + 16, 4)
                        val strSize = if (header.is64) readUInt(shBytes, linkAt + 32, 8) else readUInt(shBytes, linkAt + 20, 4)
                        if (strSize in 1..(16L shl 20) && strOffset + strSize <= fileLen) {
                            val dynBytes = ByteArray(shSize.toInt())
                            val strtabBytes = ByteArray(strSize.toInt())
                            raf.seek(shOffset)
                            raf.readFully(dynBytes)
                            raf.seek(strOffset)
                            raf.readFully(strtabBytes)
                            return extractDtNeededStrings(dynBytes, strtabBytes, header.is64)
                        }
                    }
                }
            }
        }
    }
    return null
}

private val MIN_LOAD_ALIGN = 0x4000L

fun machineFor(abi: String): Int = when (abi) {
    "arm64-v8a" -> 0xB7
    "armeabi-v7a" -> 0x28
    "x86_64" -> 0x3E
    "x86" -> 0x03
    else -> -1
}

val verifyNativePayload = tasks.register("verifyNativePayload") {
    group = "verification"
    description = "Verifies the packaged LibreOfficeKit payload: ABIs, ELF headers, fonts, notices."
    dependsOn(packUnpackPayloadRaw, packUnpackPayload, copyUnpackManifest)
    val jniRoot = file("src/main/jniLibs")
    val assetRoot = file("src/main/assets")
    val unpackRoot = File(assetRoot, "unpack")
    doLast {
        val problems = mutableListOf<String>()
        if (payloadAbis.isEmpty()) problems += "office2pdf.payloadAbis is empty"

        for (abi in payloadAbis) {
            val libDir = File(jniRoot, abi)
            val mainLib = File(libDir, "liblo-native-code.so")
            if (!mainLib.isFile) {
                problems += "missing lib/$abi/liblo-native-code.so"
            } else {
                val dtNeeded = readElfDtNeeded(mainLib)
                if (dtNeeded == null) {
                    problems += "$abi/liblo-native-code.so: failed to read ELF DT_NEEDED entries"
                } else if ("libnss3.so" in dtNeeded) {
                    logger.lifecycle(
                        "verifyNativePayload: $abi liblo-native-code.so DT_NEEDED includes libnss3.so " +
                            "(enforcing 12 NSS/NSPR/SQLite libs)",
                    )
                    for (lib in legacyNssPayloadLibs) {
                        if (!File(libDir, lib).isFile) problems += "missing lib/$abi/$lib"
                    }
                } else {
                    val nonSystemDeps = dtNeeded.filter { it !in androidSystemLibs }.distinct()
                    logger.lifecycle(
                        "verifyNativePayload: $abi liblo-native-code.so DT_NEEDED has no libnss3.so " +
                            "(non-NSS/static-OpenSSL mode; checking ${nonSystemDeps.size} non-system deps)",
                    )
                    for (dep in nonSystemDeps) {
                        if (!File(libDir, dep).isFile) {
                            problems += "missing lib/$abi/$dep (required by DT_NEEDED of liblo-native-code.so)"
                        }
                    }
                }
            }
            // Verify *every* shipped .so, not only the required payload list: an
            // extra library (our bridge, an NDK or AndroidX transitive) must be
            // 16 KB aligned too, or Android rejects the APK on a 16 KB device.
            val shipped = libDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".so") }
                ?.sortedBy { it.name }
                .orEmpty()
            if (shipped.isEmpty()) problems += "no .so files in lib/$abi"
            for (file in shipped) {
                val elf = readElf(file)
                if (elf == null) {
                    problems += "$abi/${file.name} is not an ELF shared object"
                    continue
                }
                val expected = machineFor(abi)
                if (expected > 0 && elf.machine != expected) {
                    problems += "$abi/${file.name} has e_machine=0x${elf.machine.toString(16)}, expected 0x${expected.toString(16)}"
                }
                when {
                    elf.loadAligns.isEmpty() ->
                        problems += "$abi/${file.name} has no PT_LOAD segment"
                    elf.minLoadAlign < MIN_LOAD_ALIGN ->
                        problems += "$abi/${file.name} PT_LOAD p_align=0x${elf.minLoadAlign.toString(16)} < 0x4000 (16 KB page size)"
                }
            }
        }

        val manifest = File(unpackRoot, "manifest.json")
        if (!manifest.isFile) {
            problems += "missing assets/unpack/manifest.json"
        } else {
            val text = manifest.readText()
            val abi = Regex("\"abi\"\\s*:\\s*\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            if (abi != null && abi !in payloadAbis) {
                problems += "manifest ABI '$abi' is not in office2pdf.payloadAbis=$payloadAbis"
            }

            // The runtime tree ships as a solid Brotli-11 compressed STORED zip
            // (packUnpackPayloadRaw -> packUnpackPayload), with manifest.json
            // shipped separately as unpack-manifest.json. A stale or corrupt
            // pack is invisible to the source-tree checks above but makes
            // first-run extraction fail on the device.
            val packedRaw = File(packedUnpackRawDir.get().asFile, "unpack.zip")
            val packed = File(packedUnpackDir.get().asFile, "unpack.pak")
            val packedManifest = File(packedUnpackDir.get().asFile, "unpack-manifest.json")
            val sourceFiles = unpackRoot.walkTopDown()
                .filter { it.isFile && it != manifest }
                .toList()
            if (!packedRaw.isFile) {
                problems += "missing generated packedUnpackRaw/unpack.zip (run :office2pdf:packUnpackPayloadRaw)"
            } else {
                ZipFile(packedRaw).use { zip ->
                    val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
                    if (entries.size != sourceFiles.size) {
                        problems += "generated unpack.zip has ${entries.size} entries, " +
                            "assets/unpack (excluding manifest.json) has ${sourceFiles.size} files"
                    }
                    entries.forEach { entry ->
                        val source = File(unpackRoot, entry.name)
                        if (!source.isFile) {
                            problems += "generated unpack.zip has stale entry ${entry.name}"
                        } else if (source.length() != entry.size) {
                            problems += "generated unpack.zip entry ${entry.name} is " +
                                "${entry.size} B, source is ${source.length()} B"
                        }
                    }
                }
            }
            if (!packed.isFile || packed.length() == 0L) {
                problems += "missing or empty generated packedUnpack/unpack.pak (run :office2pdf:packUnpackPayload)"
            } else if (!packedManifest.isFile || packedManifest.readText() != text) {
                problems += "generated packedUnpack/unpack-manifest.json is missing or stale"
            } else {
                val head = packed.inputStream().use { it.readAtMost(4) }
                val isPlainZip = head.size == 4 &&
                    head[0] == 0x50.toByte() &&
                    head[1] == 0x4B.toByte() &&
                    head[2] == 0x03.toByte() &&
                    head[3] == 0x04.toByte()
                if (isPlainZip) {
                    ZipFile(packed).use { zip ->
                        val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
                        if (entries.size != sourceFiles.size) {
                            problems += "generated unpack.pak (fallback zip) has ${entries.size} entries, " +
                                "assets/unpack (excluding manifest.json) has ${sourceFiles.size} files"
                        }
                    }
                } else {
                    val brotli = findBrotliExecutable()
                    if (brotli != null) {
                        val process = ProcessBuilder(
                            brotli.absolutePath, "-t", packed.absolutePath,
                        ).redirectErrorStream(true).start()
                        val output = process.inputStream.bufferedReader().use { it.readText() }
                        if (process.waitFor() != 0) {
                            problems += "generated unpack.pak failed brotli -t verification: ${output.trim()}"
                        }
                    }
                }
            }
        }

        val fontDir = File(unpackRoot, "user/fonts")
        requiredFontFiles.forEach {
            if (!File(fontDir, it).isFile) problems += "missing assets/unpack/user/fonts/$it"
        }

        // APK-side trees, read directly by LibreOffice's asset backend.
        listOf(
            "program/sofficerc",
            "program/unorc",
            "program/fundamentalrc",
            "program/services.rdb",
            "share/registry/main.xcd",
        ).forEach { relative ->
            if (!File(assetRoot, relative).isFile) problems += "missing assets/$relative"
        }
        // Extracted at runtime into APP_DATA_DIR.
        listOf("program/offapi.rdb", "program/sofficerc", "etc/fonts/fonts.conf").forEach { relative ->
            if (!File(unpackRoot, relative).isFile) problems += "missing assets/unpack/$relative"
        }

        listOf("NOTICE", "MPL-2.0.txt").forEach { legal ->
            val inResources = file("src/main/resources/META-INF/$legal").isFile
            val inAssets = File(unpackRoot, "licenses/$legal").isFile
            if (!inResources && !inAssets) problems += "missing $legal (META-INF or payload/licenses)"
        }

        if (problems.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("LibreOfficeKit payload verification failed:")
                    problems.take(40).forEach { appendLine("  - $it") }
                    appendLine()
                    appendLine("Provision it with:")
                    appendLine("  native/scripts/fetch-payload.sh")
                    appendLine("  native/scripts/fetch-fonts.sh")
                    appendLine("  native/scripts/install-payload.sh --abi ${payloadAbis.joinToString(",")}")
                    appendLine("Or pass -Poffice2pdf.allowThinAar=true to build a payload-less AAR.")
                },
            )
        }
    }
}

// androidTest assets and lint model generation both read build/fixtures.
tasks.matching {
    it.name.contains("androidTest", ignoreCase = true) &&
        (it.name.contains("assets", ignoreCase = true) ||
            it.name.contains("lint", ignoreCase = true))
}.configureEach {
    dependsOn(":fixtures:exportFixtures")
}

/* ------------------------------------------------------------------------- */
/* 16 KB ELF alignment gate (final AAR + APKs)                               */
/* ------------------------------------------------------------------------- */

/** Highest zipalign found under the SDK build-tools directory, or null. */
fun findZipalign(): File? {
    fun versionKey(name: String): Int =
        name.split('.').mapNotNull { it.toIntOrNull() }.fold(0) { acc, part -> acc * 1000 + part }
    return File(androidSdkDir(), "build-tools")
        .listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { dir -> File(dir, "zipalign").takeIf { it.isFile } }
        ?.maxByOrNull { versionKey(it.parentFile.name) }
}

/**
 * Verifies every `.so` inside a final AAR/APK. `zipalign -P 16` only covers
 * *uncompressed* entries, so with `useLegacyPackaging = true` it cannot see the
 * extracted libraries: the ELF program headers are the authoritative check.
 */
fun checkArchiveFor16Kb(archive: File, problems: MutableList<String>, zipalign: File?) {
    val kind = archive.extension.lowercase()
    if (kind != "aar" && kind != "apk") return
    ZipFile(archive).use { zip ->
        val entries = zip.entries().asSequence()
            .filter { !it.isDirectory && it.name.endsWith(".so") }
            .sortedBy { it.name }
            .toList()
        if (entries.isEmpty()) {
            problems += "${archive.name}: contains no .so files"
            return
        }
        for (entry in entries) {
            val elf = readElf(zip, entry)
            if (elf == null) {
                problems += "${archive.name}!${entry.name}: not a readable ELF shared object"
                continue
            }
            if (elf.loadAligns.isEmpty()) {
                problems += "${archive.name}!${entry.name}: no PT_LOAD segment"
                continue
            }
            logger.lifecycle(
                "  16 KB check  ${archive.name}!${entry.name}  " +
                    "PT_LOAD=[${elf.loadAligns.joinToString(", ") { "0x" + it.toString(16) }}]",
            )
            val tooSmall = elf.loadAligns.filter { it < MIN_LOAD_ALIGN }
            if (tooSmall.isNotEmpty()) {
                problems += "${archive.name}!${entry.name}: PT_LOAD p_align=" +
                    tooSmall.joinToString(", ") { "0x" + it.toString(16) } +
                    " < 0x4000 (16 KB page size)"
            }
        }
    }
    if (kind == "apk") {
        if (zipalign == null) {
            problems += "${archive.name}: zipalign not found under ${androidSdkDir()}/build-tools/*"
            return
        }
        val process = ProcessBuilder(
            zipalign.absolutePath, "-c", "-P", "16", "-v", "4", archive.absolutePath,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.waitFor() != 0) {
            problems += "${archive.name}: zipalign -c -P 16 failed:\n" +
                output.lines().takeLast(20).joinToString("\n") { "      $it" }
        } else {
            logger.lifecycle("  zipalign -P 16 ok  ${archive.name}")
        }
    }
}

val verify16KbElfAlignment = tasks.register("verify16KbElfAlignment") {
    group = "verification"
    description = "Fails when any .so in the final AAR or sample/app-lite APKs has a PT_LOAD segment below 16 KB alignment."
    dependsOn(
        "assembleRelease",
        ":sample:assembleDebug",
        ":sample:assembleRelease",
        ":app-lite:assembleDebug",
        ":app-lite:assembleRelease",
    )
    onlyIf { !allowThinAar && !skipNative }
    outputs.upToDateWhen { false }
    doLast {
        val aarDir = layout.buildDirectory.dir("outputs/aar").get().asFile
        val apkDirs = listOf(
            rootProject.file("sample/build/outputs/apk/debug"),
            rootProject.file("sample/build/outputs/apk/release"),
            rootProject.file("app-lite/build/outputs/apk/debug"),
            rootProject.file("app-lite/build/outputs/apk/release"),
        )
        val archives = buildList {
            aarDir.listFiles()
                ?.filter { it.isFile && it.extension == "aar" }
                ?.sortedBy { it.name }
                ?.let { addAll(it) }
            apkDirs.forEach { dir ->
                dir.listFiles()
                    ?.filter { it.isFile && it.extension == "apk" }
                    ?.sortedBy { it.name }
                    ?.let { addAll(it) }
            }
        }
        if (archives.isEmpty()) {
            throw GradleException(
                "verify16KbElfAlignment found no AAR/APK artifacts. " +
                    "Run :office2pdf:assembleRelease and :sample/:app-lite:assembleDebug/Release first.",
            )
        }
        val problems = mutableListOf<String>()
        val zipalign = findZipalign()
        archives.forEach { checkArchiveFor16Kb(it, problems, zipalign) }
        if (problems.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("16 KB page-size (ELF alignment) verification failed:")
                    problems.forEach { appendLine("  - $it") }
                    appendLine()
                    appendLine("Every shipped .so must have all PT_LOAD segments aligned to 0x4000.")
                    appendLine("Fix the producing CMake target (link with")
                    appendLine("  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)")
                    appendLine("or the dependency that ships the offending library.")
                },
            )
        }
        logger.lifecycle(
            "16 KB ELF alignment verified: ${archives.joinToString(", ") { it.name }} (" +
                "${archives.size} artifact(s), zipalign=${zipalign?.parentFile?.name ?: "n/a"})",
        )
    }
}

tasks.named("check").configure {
    dependsOn(verifyPureKotlin)
    if (!allowThinAar && !skipNative) dependsOn(verify16KbElfAlignment)
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    if (!allowThinAar && !skipNative) dependsOn(verifyNativePayload)
}

/* ------------------------------------------------------------------------- */
/* AAR legal files                                                            */
/* ------------------------------------------------------------------------- */

fun injectAarLegalFiles(aar: File) {
    if (!aar.isFile) return
    val extras = listOf(
        "NOTICE" to file("src/main/resources/META-INF/NOTICE"),
        "MPL-2.0.txt" to file("src/main/resources/META-INF/MPL-2.0.txt"),
        "consumer-rules.pro" to file("consumer-rules.pro"),
    ).mapNotNull { (name, source) -> if (source.isFile) name to source.readBytes() else null }
    if (extras.isEmpty()) return

    val temporary = File(aar.parentFile, aar.name + ".tmp")
    ZipFile(aar).use { zip ->
        ZipOutputStream(temporary.outputStream()).use { output ->
            zip.entries().asSequence().forEach { entry ->
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                output.putNextEntry(ZipEntry(entry.name).apply {
                    time = entry.time
                    if (entry.method == ZipEntry.STORED) {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    }
                })
                output.write(bytes)
                output.closeEntry()
            }
            extras.forEach { (name, bytes) ->
                output.putNextEntry(ZipEntry(name))
                output.write(bytes)
                output.closeEntry()
            }
        }
    }
    temporary.copyTo(aar, overwrite = true)
    temporary.delete()
}

tasks.matching { it.name == "bundleReleaseAar" }.configureEach {
    doLast {
        val aar = layout.buildDirectory.dir("outputs/aar").get().asFile
            .listFiles()
            ?.firstOrNull { it.name == "office2pdf-release.aar" }
        aar?.let { injectAarLegalFiles(it) }
    }
}
