# office2pdf — Android

On-device Office → PDF conversion for Android, powered by **LibreOfficeKit**.
Word, Excel and PowerPoint documents (including password-protected ones) are
converted with the same layout engine as desktop LibreOffice: styling, fonts,
tables, headers, charts, slides and RTL/CJK text keep their desktop pagination.
No server, no upload, no per-document licence fee.

```
minSdk 24 · compileSdk 35 · Kotlin 2.0 · AGP 8.7 · NDK 27 · Apache-2.0 wrapper, MPL-2.0 engine
```

---

## Current status (task 001)

| Area | State |
|:--|:--|
| Public API, options, typed errors, progress | complete |
| Pure-Kotlin probe (`detect` / `isEncrypted`), FilterData, `fonts.conf`, payload manifest/extraction | complete |
| JNI bridge + `libmock_lok` (host CMake **and** Android NDK) | complete, verified end-to-end on the JVM |
| In-process + isolated worker, AIDL, watchdog, timeouts | complete |
| AAR packaging, R8/consumer rules, `publishToMavenLocal`, sample app | complete, verified |
| `:app-lite` distribution app (Views, no Compose) | complete, verified; built-in all-pages PDF reader (zoom/pan, share, open-with); 81.09 MB release APK, 77.77 MB after the optional deflate repack |
| Payload pipeline (fetch/install/verify, Docker recipe) | complete, verified |
| 16 KB page-size compatibility (every `.so`, AAR + APKs) | enforced by `verify16KbElfAlignment` + link flags; arm64-only apps |
| **Real LibreOfficeKit conversion on device** | verified on Pixel 9 API 35: docx/xlsx/pptx/doc/xls/ppt, encrypted OOXML, isolated worker, Carlito font substitution |

The prebuilt F-Droid LibreOffice Viewer payload resolves its runtime data through
`file:///assets/...`, so `assets/program` and `assets/share` ship at the APK asset
root (uncompressed), everything else is extracted into `APP_DATA_DIR`, and the
engine is initialised with a **null** user profile URL — passing one makes
LibreOffice override `BRAND_BASE_DIR` and the configuration layers come up empty.
The full contract is documented in `docs/native-payload.md`; it is worth reading
before changing the payload or the packaging options.

---

## Why it exists

Commercial SDKs (PDFTron/Apryse and friends) produce excellent Office→PDF
fidelity but are priced per app/seat. Office conversion is a solved problem in
the open-source world — LibreOffice has done it for decades — but the Android
distribution of LibreOfficeKit is undocumented and hard to package. This library
is that packaging: a clean Kotlin/Java SDK, a JNI bridge with no link-time
dependency on the 187 MB engine, a reproducible payload pipeline, an isolated
worker process for crash safety, and the font pipeline that keeps pagination
identical.

## Install

### Maven

```kotlin
dependencies {
    implementation("com.office2pdf:office2pdf:1.0.0")
}
```

The published AAR ships **one ABI per artifact** (`arm64-v8a` by default):
≈ 78 MB download, ≈ 215 MB installed. See
[Size, ABIs and Play delivery](#size-abis-and-play-delivery).

### AAR

Build it yourself and drop it into `app/libs/`:

```bash
./gradlew :office2pdf:assembleRelease
# office2pdf/build/outputs/aar/office2pdf-release.aar
```

### Lite app (`:app-lite`)

The smallest distribution app: Views/XML only, no Compose/Material, the Compose
`:sample` stays for development. After a conversion it opens an in-app reader:
continuous scrolling over every page, pinch/pan + double-tap zoom, page
indicator, Share and *Open with* — all with the platform `PdfRenderer`, no
PDFium or extra SDK.

```bash
./gradlew :app-lite:assembleRelease
adb install -r app-lite/build/outputs/apk/release/app-lite-release.apk   # 81,086,682 B
# optional extra-deflate repack → 77,766,989 B (see "Size, ABIs and Play delivery")
```

### Payload required

The AAR is a *wrapper*: the LibreOfficeKit payload (`liblo-native-code.so` plus
~18 MB of runtime data) is not in git and is not fetched by Gradle. Provision it
once before building a distributable artifact:

```bash
native/scripts/fetch-payload.sh --abi arm64-v8a   # ~90 MB APK → verified payload
native/scripts/fetch-fonts.sh                     # OFL licence texts (fonts ship in the payload)
native/scripts/install-payload.sh --abi arm64-v8a # into jniLibs/ + assets/
native/scripts/verify-payload.sh
```

Full details, including the reproducible Docker cross-build, are in
[`native/README.md`](native/README.md) and [`docs/native-payload.md`](docs/native-payload.md).

## Quick start (Kotlin)

```kotlin
val options = ConversionOptions.builder()
    .setPdfOptions(
        PdfExportOptions.builder()
            .setTaggedPdf(true)
            .setExportBookmarks(true)
            .build()
    )
    .build()

val result = Office2Pdf.convert(
    context,
    OfficeSource.FileSource(File("/sdcard/Documents/Q3 report.docx")),
    OfficeSink.FileSink(File(cacheDir, "Q3 report.pdf")),
    options,
) { update -> progressBar.progress = update.percent }

Log.i("office2pdf", "${result.pageCount} pages in ${result.elapsedMillis} ms")
```

Warm the engine once at app start so the first document is fast:

```kotlin
lifecycleScope.launch { Office2Pdf.warmUp(context) }
```

Show the picker state before converting, without booting the engine:

```kotlin
val format = Office2Pdf.detect(OfficeSource.UriSource(context, uri))   // DOCX, XLSX, …
val encrypted = Office2Pdf.isEncrypted(OfficeSource.UriSource(context, uri)).isEncrypted
```

### Password-protected documents

```kotlin
val options = ConversionOptions.builder()
    .setInputPassword("hunter2")             // headless / known password
    .setPasswordProvider { attempt ->        // or ask the user, retry loop included
        showPasswordDialog(attempt)          // returns String?; null aborts
    }
    .build()
```

`PasswordRequiredException` is thrown when no password is available,
`InvalidPasswordException` after `maxPasswordAttempts` (default 3) rejections.
The probe (`isEncrypted`) tells you *before* the engine starts whether a prompt
is needed.

### Java

```java
Office2Pdf.convertAsync(context, source, sink, options, new ConversionCallback() {
    @Override public void onSuccess(ConversionResult result) { /* … */ }
    @Override public void onError(Office2PdfException error) { /* typed */ }
});
```

Blocking variants (`convertBlocking`) are available for non-coroutine code and
must never be called from the main thread.

## Execution modes

| Mode | What it is | When to use |
|:--|:--|:--|
| `IN_PROCESS` (default) | Serialized on one dedicated thread inside your app | Fastest, lowest memory, fine for trusted documents |
| `ISOLATED` | Bound `:office2pdf_worker` process | Untrusted uploads, hard timeouts, crash/OOM isolation |
| `AUTO` | `ISOLATED` when `preferIsolation` is set | Opt-in safety |

LibreOfficeKit is a process-global, non-reentrant C library: every call is
serialized, and in-process cancellation is *cooperative* (checked at phase
boundaries) because there is no interrupt API. In `ISOLATED` mode a hung
conversion is killed by the worker's watchdog and surfaces as
`ConversionTimeoutException`; a native crash kills only the worker.

## PDF options

`PdfExportOptions` maps directly onto LibreOffice's `FilterData` keys:

| Feature | Option | Notes |
|:--|:--|:--|
| Output encryption | `setUserPassword` / `setOwnerPassword` / `setPermissions` | requires an owner password when permissions are restricted |
| PDF/A | `setPdfVersion(PdfVersion.PDF_A_2B)` | incompatible with encryption (validated) |
| PDF 1.5–2.0 | `setPdfVersion(PdfVersion.PDF_1_7)` | `SelectPdfVersion` values 15/16/17/20 |
| Page range | `setPageRange("1-3,7")` | validated |
| Image quality | `setJpegQuality(80)` | 1…100 |
| Downsampling | `setMaxImageResolutionDpi(300)` | emits `MaxImageResolution` + `ReduceImageResolution` |
| Tagged / PDF/UA | `setTaggedPdf(true)` / `setPdfUa(true)` | PDF/A forces tagged output |
| Bookmarks / forms | `setExportBookmarks`, `setExportFormFields` | |
| Standard fonts | `setEmbedStandardFonts` | **advisory**: LibreOffice ignores unknown keys; see `docs/limitations.md` |

## Fonts

Pagination fidelity depends on metrics, not glyph design. The payload ships
**Carlito** (Calibri), **Caladea** (Cambria) and **Liberation**
(Arial / Times New Roman / Courier New) under `user/fonts` — all 20 required
families/styles — and the library generates a `fonts.conf` with strong-binding
alias rules plus `/system/fonts`, so Android's Noto families cover CJK/RTL.
Supply corporate or proprietary fonts at runtime:

```kotlin
ConversionOptions.builder().addExtraFontDir(File(filesDir, "corporate-fonts"))
```

Changing `extraFontDirs` re-opens the engine so Fontconfig sees the new paths.

## Size, ABIs and Play delivery

| Component | Size |
|:--|--:|
| `liblo-native-code.so` (arm64) | 196 MB uncompressed / ~68 MB deflated |
| Other LibreOffice shared libraries (NSS/SQLite/SSL, required for encryption) | ~2.8 MB deflated |
| Runtime data assets (`program/`, `share/` STORED; `etc/`, `user/` inside the DEFLATED `assets/unpack.pak`) | ~7.3 MB in the artifact (≈ 13 MB installed) |
| **AAR with one ABI** | **~79 MB download** |
| **`app-lite` release APK** (R8, Views UI + PDF reader) | **81,086,682 B** |
| **`app-lite` release APK, extra-deflate repack** (`tools/repack-apk.py`) | **77,766,989 B** |
| `sample` release APK (Compose demo, with bundled sample documents) | 82,027,615 B |

Size work, in the order it was adopted (measurements on `Pixel_9_API_35`, all
with the full payload and all six formats + encrypted documents converting):

1. **Release build + signing** instead of a debug APK: −14.9 MB (zlib level 6 vs
   level 1 on the engine, R8 dex, resource shrinking).
2. **`assets/unpack.pak`**: the extract-on-demand tree ships as one DEFLATED
   archive instead of ~11 MB of STORED TTFs/RDBs (`program/` and `share/` must
   stay STORED because LibreOffice maps them out of the APK): −6.0 MB.
3. **Drop the Colibre icon theme** (`share/config/images_colibre.zip`, ~2.9 MB)
   in `install-payload.sh`: −3.0 MB. `share/config/soffice.cfg` is *not*
   removable — without it document load fails with `loadComponentFromURL
   returned an empty reference`.
4. **`:app-lite`** (Views, no Compose/Material/AppCompat): −0.95 MB of dex.
5. **Drop the 8 non-required Gentium faces** (`NON_REQUIRED_FONTS` in
   `install-payload.sh`): −0.8 MB. Not in the 20-font requirement, no
   `fonts.conf` alias; OpenSymbol and Liberation Sans Narrow stay.
6. **Drop the three unreferenced APK-side type registries**
   (`UNREFERENCED_APK_RDBS`): −1.1 MB. `unorc` points `UNO_TYPES` at the
   extracted `program/*.rdb` and `UNO_SERVICES` at `services.rdb`, so the
   APK-side copies were dead weight.
7. **Extra-deflate repack** with `tools/repack-apk.py` (libdeflate -12 /
   zopfli): −3.3 MB, mostly on `liblo-native-code.so` (70.8 → 67.6 MB). Optional
   post-build step; the script only recompresses DEFLATED entries and preserves
   every STORED asset and the `.so` packaging policy.

`llvm-strip` on the payload `.so` is a no-op: the upstream artifact has no
`.symtab`/`.debug_*` (`--strip-unneeded`, `--strip-debug` and `--strip-all` all
produce a byte-identical file).

**Floor.** 77.77 MB (repacked) / 81.09 MB (standard) is the smallest APK we can
build from this payload: 87 % of it is `liblo-native-code.so`. Everything that
could be removed without changing what ships (icon theme, unused Gentium faces,
unreferenced duplicate registries) is gone; going lower requires Play Asset
Delivery/`runtimeDir` (base APK ≈ 13 MB + on-demand 67.6 MB engine) or a custom
LibreOffice build (`.rodata` 51 MB, `.text` 85 MB raw — needs Linux/Docker).

Because a 3-ABI AAR would be ~600 MB, the default is `arm64-v8a` only. Build
other ABIs explicitly:

```bash
./gradlew :office2pdf:assembleRelease \
  -Poffice2pdf.payloadAbis=arm64-v8a,armeabi-v7a,x86_64
```

The `:sample` app is hard-wired to `arm64-v8a` (only that ABI has a LibreOffice
payload), so the demo APK does not carry `libandroidx.graphics.path.so` copies
for ABIs that can never convert.

### 16 KB page size

Android 15+ can run with 16 KB pages. The library, the mock and the NDK/Compose
transitive `.so` files are all built/linked with 16 KB `PT_LOAD` alignment; the
`verify16KbElfAlignment` gate inspects **every** `.so` in the final AAR and in
the sample APKs and runs `zipalign -c -P 16`. See `docs/native-payload.md`.

Recommended distribution: one ABI per artifact via App Bundle splits, and the
~25 MB of *data* assets through Play Feature Delivery (`runtimeDir` accepts a
pre-extracted payload directory and validates it against the same manifest).

## R8 / ProGuard

`consumer-rules.pro` ships inside the AAR and keeps the public API, exceptions,
JNI natives, AIDL stubs and the worker service. The sample app is minified in
release to prove it.

## Limits

Honest boundaries — read [`docs/limitations.md`](docs/limitations.md) before
shipping:

- Fidelity is LibreOffice's fidelity. Rare WMF/EMF objects, some SmartArt and
  exotic chart types do not round-trip.
- In-process cancellation is cooperative; hard timeouts need `ISOLATED`.
- 32-bit ARM with a 187 MB engine is supported by the pipeline but not
  recommended.
- Encrypted binary `.doc`/`.ppt` decryption depends on the payload build; OOXML
  agile/standard and BIFF CryptoAPI are the well-tested paths.

## Licensing

- Wrapper SDK: **Apache-2.0** (`LICENSE`).
- LibreOfficeKit payload: **MPL-2.0** (weak copyleft, safe for proprietary apps)
  plus LGPLv3 for dynamically linked libraries. `NOTICE` and `MPL-2.0.txt` ship
  at the AAR root.
- Fonts: **OFL-1.1** (Carlito, Caladea, Liberation).

The default payload is extracted from the F-Droid build of
`org.documentfoundation.libreoffice` (pinned versionCode + sha256 in
`native/payload.properties`). See `NOTICE` for the source offer; use
`native/docker` for a self-built payload when reproducible provenance is
required.

## Development

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home

./gradlew :office2pdf:testDebugUnitTest   # JVM suite (incl. real JNI against the mock LOK)
./gradlew :fixtures:exportFixtures        # regenerate the document corpus
./gradlew :office2pdf:assembleRelease :sample:assembleDebug :app-lite:assembleRelease
./gradlew :office2pdf:verifyNativePayload :office2pdf:publishToMavenLocal
./gradlew :office2pdf:verify16KbElfAlignment  # every .so in the final AAR + sample/app-lite APKs
./gradlew check                           # unit tests + lint + verifyPureKotlin + 16 KB gate
./gradlew :office2pdf:connectedDebugAndroidTest   # needs an emulator/device
```

Smallest shippable APK (after `:app-lite:assembleRelease`):

```bash
python3 tools/repack-apk.py --input app-lite/build/outputs/apk/release/app-lite-release.apk \
    --output /tmp/app-lite-unsigned.apk --compressor libdeflate
"$SDK/build-tools/35.0.0/zipalign" -f -P 16 4 /tmp/app-lite-unsigned.apk /tmp/app-lite-aligned.apk
"$SDK/build-tools/35.0.0/apksigner" sign --ks ~/.android/debug.keystore \
    --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
    --out app-lite/build/outputs/apk/release/app-lite-release-repacked.apk /tmp/app-lite-aligned.apk
```

Build without the NDK or the payload when you only touch Kotlin:

```bash
./gradlew :office2pdf:assembleDebug -Poffice2pdf.skipNative=true -Poffice2pdf.allowThinAar=true
```

Repository layout:

```
office2pdf/   the published library (:office2pdf) — API, engine, JNI, AIDL
native/       payload acquisition, Docker cross-build, mock LibreOfficeKit
fixtures/     POI-based test corpus generator
native-mock/  libmock_lok.so for instrumented tests
sample/       Jetpack Compose demo app (development)
app-lite/     minimal Views distribution app (:app-lite, ~83 MB release APK)
tools/        repack-apk.py — extra-deflate APK repack (optional, for size)
docs/         architecture, payload, limitations
```
