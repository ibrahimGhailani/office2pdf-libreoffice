# office2pdf-libreoffice

## Overview
An on-device Android Archive (`.aar`) library wrapping **LibreOfficeKit** (native C++ engine, MPL-2.0) to convert Microsoft Office documents — Word (`.docx`, `.doc`), Excel (`.xlsx`, `.xls`), and PowerPoint (`.pptx`, `.ppt`), including password-protected/encrypted files — into pixel-accurate, desktop-grade PDF documents completely offline, replacing commercial SDKs such as PDFTron (Apryse).

## Tech Stack
- **Language:** Kotlin 2.0.21 (Java-friendly API) + C++17 JNI bridge (CMake 3.22.1 / Android NDK 27.0.12077973)
- **Conversion Engine:** LibreOfficeKit (`liblo-native-code.so` + runtime asset/registry data + Fontconfig + bundled Office-metric fonts)
- **Platform:** Android (`minSdk 24`, `compileSdk`/`targetSdk 35`, Gradle 8.9, AGP 8.7.3, JDK 17)
- **Licensing:** wrapper Apache-2.0; LibreOfficeKit payload MPL-2.0 (+ LGPLv3 parts); fonts OFL-1.1
- **Modules:**
  - `:office2pdf` — the published AAR (API, engine, JNI bridge, AIDL isolated worker, probe, fonts, runtime payload manager, PDF options)
  - `:sample` — Jetpack Compose demo app (SAF picker, password dialog, progress/cancel, `PdfRenderer` preview, share)
  - `:app-lite` — the small distribution app (v1.1.0, versionCode 2): Views/XML only, no Compose/Material/AppCompat. `MainActivity` does SAF picker, password retry, progress/cancel and the conversion summary; `PdfViewerActivity` is a framework-only reader (`PdfRenderer` + `ListView`: continuous scrolling, pinch/pan/double-tap zoom, 3-page `LruCache`, page indicator, share, open-with). 75.64 MB release APK, 72.31 MB after the optional repack
  - `:fixtures` — POI-based test corpus generator (never ships)
  - `:native-mock` — `libmock_lok.so` for instrumented tests
  - `native/` — payload acquisition/normalisation/verification, mock LOK, host CMake, Docker cross-build

## Architecture Notes
Layered, strictly downward dependencies:

```
L5 com.office2pdf.api      Office2Pdf, ConversionOptions, PdfExportOptions, sources/sinks, exceptions
L4 com.office2pdf.engine   ConversionEngine → InProcessEngine | IsolatedEngine (AIDL :office2pdf_worker)
L3 liboffice2pdf_jni.so    lok_api (dlopen/dlsym) + lok_engine (LOK singleton, callbacks) + JNI marshalling
L2 payload (jniLibs)       liblo-native-code.so + 12 NSS/SQLite libs; data in assets
L1 pure Kotlin             probe, pdf FilterData, fonts.conf, payload manifest/extraction, pdf probe
```

Key decisions and contracts:

- **No link-time dependency on the payload.** `liboffice2pdf_jni.so` resolves
  `libreofficekit_hook_2` (fallback `libreofficekit_hook`) via `dlopen`/`dlsym`,
  first with `RTLD_NOLOAD` (normal Android case). Verified: zero undefined
  `libreofficekit_*` symbols in the AAR bridge.
- **Password flow follows LOK literally.** `documentLoadWithOptions` blocks while
  the bridge answers `LOK_CALLBACK_DOCUMENT_PASSWORD` with
  `setDocumentPassword(url, pwd)`; `nullptr` aborts. The engine mutex is
  `std::recursive_mutex` because that answer re-enters on the loading thread.
  Kotlin bounds the provider with `passwordWaitMs` and caps retries at
  `maxPasswordAttempts` (default 3) → `PasswordRequiredException` /
  `InvalidPasswordException`.
- **All native work is serialized** on one daemon thread per process
  (`NativeExecutor`); `cancel()` is lock-free.
- **Two execution modes**: `IN_PROCESS` (default) and `ISOLATED` (bound service in
  `:office2pdf_worker`, hard timeout via watchdog `killProcess`, binder death →
  `ConversionTimeoutException`/`ConversionCancelledException`).
- **Progress is real**, derived from LOK status-indicator callbacks (9/10/11)
  mapped onto weighted phases (`PREPARING 0–10`, `LOADING 10–60`,
  `EXPORTING 60–95`, `FINISHING 95–100`), monotonic.
- **Payload model** (Android-specific): LibreOffice hard-codes
  `file:///assets/program/unorc`, so `assets/program` + `assets/share` ship at the
  APK asset root **DEFLATED** (LibreOffice 26.2 reads them via `AAssetManager_open`,
  matching upstream F-Droid APKs), while the extracted tree
  (`program/{udkapi,offapi,oovbaapi}.rdb`, `program/sofficerc`, `etc/`, `user/`,
  `licenses/`) is packed at build time into a deterministic STORED zip
  (`:office2pdf:packUnpackPayloadRaw`) and solid-compressed with Brotli-11 into
  `assets/unpack.pak` (stored verbatim in the APK via `noCompress += listOf("pak")`,
  with a copy of the manifest as `assets/unpack-manifest.json`, and automatic
  DEFLATED-zip fallback when `brotli` is absent) by `:office2pdf:packUnpackPayload`,
  then streamed/verified into `noBackupFilesDir/office2pdf/<version>-<hash8>` on
  first use via `org.brotli.dec.BrotliInputStream`. The raw
  `src/main/assets/unpack/` tree is a build/test input only: modules set
  `androidResources.ignoreAssetsPattern = "unpack"` so it is never packaged.
  `native/scripts/install-payload.sh` + `native/scripts/optimize-payload.py`
  prune and optimize payload content headless conversion never reads: the Colibre
  icon theme (~2.9 MB), sample LDAP/unused `.xcd` registries (`base`, `pdfimport`,
  `xsltfilter`, `ogltrans`, `oo-*ldap*.sample`), Impress animation/transition XMLs,
  12 non-required fonts (8 Gentium + 4 Liberation Sans Narrow), APK-side duplicate
  `udkapi/offapi/oovbaapi.rdb` (~1.1 MB; `unorc`'s `UNO_TYPES` points at the
  extracted copies), XML `<info>` docs + 34 UI-only `<oor:component-data>` nodes
  (-52.8%), and moderate Unicode/feature subsetting on the 16 large Carlito +
  Liberation fonts (-57.0% raw). `share/config/soffice.cfg` (including
  `modules/swriter/ui`, `modules/simpress/ui`, and `svt/ui`, ~6 KB total deflated)
  is NOT prunable (document load fails with `loadComponentFromURL returned an
  empty reference`), and `assets/unpack/program/sofficerc` (147 B) must stay in
  `unpack.pak` so `libreofficekit_hook` locates `fundamentalrc`. The engine calls
  the payload's `libreofficekit_initialize` (`LokJni.nativeBootstrap`) to initialize
  the APK asset bridge and set `APP_DATA_DIR`. `node_modules`-free, no JSON dependency.
- **Measured artifact sizes** (arm64-v8a, payload v26.2.7.3): `:app-lite` release
  75,639,168 B / 75.64 MB (72,308,295 B / 72.31 MB after the optional
  `tools/repack-apk.py` `libdeflate -12` repack), `:sample` release 76,595,273 B
  / 76.60 MB, AAR 75,688,878 B / 75.69 MB.
  `liblo-native-code.so` is 196.07 MB raw / 70.78 MB at zlib level 6 / 67.62 MB
  with libdeflate -12 (debug packaging uses level 1 → ≈ 76.7 MB, so always
  measure release). `assets/unpack.pak` is 1.59 MB STORED (Brotli-11);
  `assets/share/*` + `assets/program/*` are 0.18 MB DEFLATED. `llvm-strip` is a
  no-op on the payload (already stripped). Always compare a *fresh* APK:
  repackaging into an existing output file can leave a multi-MB gap before
  `AndroidManifest.xml` that inflates `stat -f%z`.
- **Fonts** come from the payload's `assets/unpack/user/fonts` (upstream Carlito,
  Caladea, Liberation — all 20 required families/styles). No second metric-font
  pack is shipped; `fetch-fonts.sh` only supplies the OFL licence texts.
- **16 KB page size:** all our native targets link with
  `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` (NDK r27 still
  defaults to 4 KB). `verify16KbElfAlignment` parses every `PT_LOAD` of every
  `.so` in the final AAR and sample APKs and runs `zipalign -c -P 16`; it is part
  of `check`. Both apps are arm64-v8a-only (the only ABI with a payload).
- **Android initialisation contract (verified on device):** the APK asset bridge
  must be initialised by the payload's `libreofficekit_initialize`,
  `assets/program` + `assets/share` live at the asset root (DEFLATED, read via
  `AAssetManager_open`), `assets/unpack.pak` stays STORED (solid Brotli-11) and
  must include `program/sofficerc`, `useLegacyPackaging` must be on with
  `<dataDir>/lib` mirrored, and the hook must be called with a **null**
  user-profile URL (otherwise LibreOffice overrides `BRAND_BASE_DIR` and the
  configuration layers resolve outside the APK). See `docs/native-payload.md`.
  Real conversions for all six formats, encrypted OOXML/XLS, isolated mode,
  subsetted Carlito substitution, and R8-minified release `app-lite` startup are
  verified on a Pixel 9 API 35 emulator.

## Build & Test Commands

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home

# Payload provisioning (once; ~90 MB download, never committed)
native/scripts/fetch-payload.sh --abi arm64-v8a
native/scripts/fetch-fonts.sh
native/scripts/install-payload.sh --abi arm64-v8a
native/scripts/verify-payload.sh

# Build gates
./gradlew :office2pdf:assembleRelease :sample:assembleDebug      # AAR + demo
./gradlew :sample:assembleRelease :app-lite:assembleRelease      # R8-minified apps
# Smallest APK (optional post-build step; needs libdeflate):
#   python3 tools/repack-apk.py --input app-lite/build/outputs/apk/release/app-lite-release.apk \
#       --output /tmp/repacked.apk --compressor libdeflate
#   zipalign -f -P 16 4 /tmp/repacked.apk /tmp/aligned.apk && apksigner sign ... /tmp/aligned.apk
./gradlew :office2pdf:verifyNativePayload                        # payload/ELF/16KB/fonts
./gradlew :office2pdf:verify16KbElfAlignment                     # every .so in AAR + sample/app-lite APKs
./gradlew :office2pdf:publishToMavenLocal                        # com.office2pdf:office2pdf:1.0.0
./gradlew check                                                  # unit tests + lint + verifyPureKotlin + 16 KB gate

# JVM tests (host JNI build of the same bridge + libmock_lok, no NDK needed)
./gradlew :office2pdf:buildHostJni
./gradlew :office2pdf:testDebugUnitTest

# Fixtures
./gradlew :fixtures:exportFixtures                               # -> build/fixtures

# Device gates (emulator Pixel_9_API_35)
./gradlew :office2pdf:connectedDebugAndroidTest

# Kotlin-only loop (no NDK, no payload)
./gradlew :office2pdf:assembleDebug -Poffice2pdf.skipNative=true -Poffice2pdf.allowThinAar=true
```

Useful flags: `-Poffice2pdf.payloadAbis=arm64-v8a,armeabi-v7a,x86_64`,
`-Poffice2pdf.allowThinAar=true` (skip the payload gate),
`-Poffice2pdf.skipNative=true` (no C++ build).

Local toolchain in use: JDK 17 at
`/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home`, Android SDK at
`~/Library/Android/sdk` (via `local.properties`), NDK `27.0.12077973`, CMake
`3.22.1`.
