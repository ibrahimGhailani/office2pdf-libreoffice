# Build Notes: Task 001 — LibreOfficeKit Office→PDF Android AAR + Compose sample

## Status

**READY_FOR_TEST** — the plan is implemented end-to-end, real Office→PDF
conversion works on device (Pixel 9 API 35 emulator) for all six formats,
encrypted OOXML/legacy BIFF and isolated execution, and the four failures from
the first tester round are fixed (see **Fix Log — tester round 1**).

Current evidence: **73/73 JVM tests**, **14/14 instrumented tests**, and the
AC-20 PDFBox gate (2/2) against a real encrypted PDF exported on device. The three
MAJOR review findings (payload-tree `fonts.conf`, double source consumption,
concurrent `prepare()`) and the production MINORs are fixed — see
**Fix Log — review cycle 1** — and the review-cycle-2 finding (the metric font
pack was never installed by the scripts) is fixed and re-verified from a clean
`native/build` — see **Fix Log — review cycle 2**.

**2026-12-03 follow-up:** the user's Fold8 Ultra rejected the APK with
**“ELF alignment check failed”** because only `liboffice2pdf_jni.so` was 4 KB
aligned (NDK r27 default). That library is now 16 KB aligned, a new
`verify16KbElfAlignment` gate checks **every** `.so` in the final AAR/APKs, the
sample APK is arm64-only, and the duplicated metric-font pack was removed. All
14 instrumented tests (including Carlito substitution) still pass. See
**Fix Log — 16 KB ELF alignment + APK size** and the generated APK hash at the
end of this document.

---

## Files Changed

### Root / build
- `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`,
  `gradle.properties`, `gradle/wrapper/*` — Gradle 8.9 wrapper generated from the
  cached distribution; pinned AGP 8.7.3, Kotlin 2.0.21, Compose 1.7.6/M3 1.3.1,
  coroutines 1.9.0, POI 5.2.5, PDFBox 2.0.32.
- `gradle.properties` — `office2pdf.payloadAbis=arm64-v8a` default.
- `.gitignore` — ignores the payload (`jniLibs/`, `assets/{program,share,unpack}/`)
  and `local.properties`.
- `LICENSE` (Apache-2.0), `NOTICE` (LibreOfficeKit/MPL-2.0 + F-Droid provenance +
  OFL fonts), `README.md`, `docs/{architecture,native-payload,limitations}.md`.

### `:office2pdf` (the published AAR)
- `build.gradle.kts` — NDK/CMake wiring with `-Poffice2pdf.skipNative`, ABI
  filters from `office2pdf.payloadAbis`, `useLegacyPackaging=true`,
  `androidResources.noCompress` for the APK-side payload trees,
  `consumerProguardFiles`, `maven-publish`
  (`com.office2pdf:office2pdf:1.0.0`, sources jar), and custom tasks:
  - `buildHostJni` / `configureHostJni` — host build of the bridge + mock for JVM tests
  - `verifyPureKotlin` — fails if `probe/pdf/fonts/runtime/internal` import `android.*`
  - `verifyNativePayload` — 13 libs per ABI, ELF `e_machine`, `PT_LOAD.p_align >= 0x4000`,
    manifest/ABI match, fonts, NOTICE/MPL; wired into `assembleRelease`
  - AAR post-processing that adds `NOTICE`, `MPL-2.0.txt`, `consumer-rules.pro` at the AAR root
- `src/main/cpp/` — `lok_api.{h,cpp}` (dlopen/dlsym), `lok_engine.{h,cpp}`
  (LOK singleton, password/status/error callbacks, recursive mutex, cancel flag,
  exception-safe `hook_2`, null-profile handling), `jni_bridge.cpp`
  (`nativeOpen`/`nativeConvert`/`nativeCancel`/`nativeError`/`nativeVersion`/
  `nativeClose`/`nativeBootstrap`), `jni_util.{h,cpp}`, `log.h`,
  `CMakeLists.txt`, vendored MPL-2.0 headers in `lok_headers/`.
- `src/main/kotlin/com/office2pdf/`:
  - `api/` — `Office2Pdf` (suspend / `convertBlocking` / `convertAsync`), options +
    builders, sources/sinks, results/progress, 10 typed exceptions, enums.
  - `engine/` — `ConversionEngine` (probe → materialise → payload → fonts.conf →
    execute → deliver → cleanup), `EngineEnvironment` seam +
    `AndroidEngineEnvironment`, `EngineLoader`/`EngineRegistry`,
    `NativeExecutor`, `CancellationToken`, `InProcessEngine` (APK bootstrap +
    library mirroring), `IsolatedEngine`, `AidlEngineClient`,
    `AssetPayloadSource`, `SourceAccess`.
  - `nativebridge/` — `LokJni`, `NativeCallback`/`NativeCallbackImpl`,
    `DefaultPasswordResolver` (bounded wait), `LokResult`.
  - `isolated/` — AIDL, `ConversionRequest` (Parcelable), worker service,
    `WorkerWatchdog`.
  - `runtime/` — `RuntimeAssetManager` (atomic extract/verify/`.ready`), payload
    manifest + mini JSON, `LibreOfficeRcConfig` (self-built-payload rc rewriting),
    `PayloadSource`.
  - `probe/` — `FormatDetector`, `EncryptionProbe`, `ZipView`, `CfbView`
    (mini-stream aware), `EncryptionScheme`.
  - `pdf/` — `PdfExportFilterData` (verified FilterData keys, sorted JSON,
    PDF/A×encryption validation), `PdfProbe`.
  - `fonts/` — `FontConfigGenerator` (strong-binding aliases), `FontPack`.
  - `internal/` — `ByteReader`, `FileUrls` (percent-encoding), `TempFiles`,
    `ByteSize`, `LibraryInfo`.
- `src/main/aidl/com/office2pdf/isolated/*.aidl`, `src/main/AndroidManifest.xml`
  (worker service in `:office2pdf_worker`), `consumer-rules.pro`,
  `src/main/resources/META-INF/{NOTICE,MPL-2.0.txt}`.

### `native/`
- `payload.properties` — pinned `payload.version=26.2.7.3`, arm64
  `versionCode=135` and the verified APK sha256.
- `scripts/{fetch-payload,fetch-fonts,emit-manifest,install-payload,verify-payload}.sh`.
- `mock-lok/src/lok_mock.cpp` — full LOK C ABI subset with `plain/encrypted/
  echo/progress/error/unsupported/crash/hang` modes + `mock-calls.json`
  (call order, max concurrency, received FilterData).
- `host-cmake/CMakeLists.txt` — host `liboffice2pdf_jni.dylib` + `libmock_lok.dylib`.
- `docker/{Dockerfile.lo-android,build-lo-android.sh,README.md}` — reproducible
  cross-build with `--check` smoke mode.
- `licenses/{NOTICE,MPL-2.0.txt}` — copied into the payload for self-describing AARs.
- `README.md`.

### `:fixtures`
- POI-based `FixtureWriter` (docx with table/image, xlsx with formats/formulas,
  pptx, doc from a documented Word 97 template, xls, ppt; agile/standard OOXML
  and BIFF CryptoAPI encrypted variants), `MiniContainers` (synthetic CFBF/ZIP
  probe edge cases), `ExportTask`, `README.md`.

### `:native-mock`, `:sample`
- `:native-mock` builds `libmock_lok.so` from the shared source for androidTest.
- `:sample` — Compose app in a "print-shop instrument panel" visual language
  (graphite bench, paper-white preview, one hot-ink accent, serif for documents /
  mono for instrument readings), SAF picker, probe badges, password dialog with
  retry, weighted progress + cancel, `PdfRenderer` preview, share,
  engine-status banner, dev payload-folder toggle. Warms the engine at startup.

---

## Commands Verified

| Command | Result |
|:--|:--|
| `./gradlew :office2pdf:compileDebugKotlin` | PASS |
| `./gradlew :fixtures:exportFixtures` | PASS — 13 documents + 15 mini containers |
| `./gradlew :office2pdf:buildHostJni` | PASS — `liboffice2pdf_jni.dylib` + `libmock_lok.dylib` |
| `./gradlew :office2pdf:testDebugUnitTest` | PASS — `BuildSmokeTest` runs two real JNI conversions (plain + password) |
| `./gradlew :native-mock:assembleDebug` | PASS — `libmock_lok.so` for arm64 |
| `./gradlew :office2pdf:verifyNativePayload` | PASS — every `.so` in `jniLibs` (ELF machine + every `PT_LOAD p_align >= 0x4000`), manifest, fonts in `user/fonts`, notices |
| `./gradlew :office2pdf:verify16KbElfAlignment` | PASS — every `.so` in `office2pdf-release.aar`, `sample-debug.apk`, `sample-release-unsigned.apk`; `zipalign -c -P 16` on both APKs |
| `native/scripts/fetch-payload.sh --abi arm64-v8a` | PASS — sha256-verified APK, 13 libs + 87 data files normalised |
| `native/scripts/fetch-fonts.sh` | PASS — 20 TTF + OFL texts |
| `native/scripts/install-payload.sh --abi arm64-v8a` | PASS |
| `native/scripts/verify-payload.sh` | PASS |
| `./gradlew :office2pdf:assembleRelease` | PASS — 81 MB AAR |
| `./gradlew :sample:assembleDebug` | PASS |
| `./gradlew :sample:assembleRelease` | PASS — R8 minified; `seeds.txt` keeps API/exceptions/natives/AIDL/service |
| `./gradlew :office2pdf:publishToMavenLocal` | PASS — AAR + sources + POM in `~/.m2` |
| `./gradlew check` | PASS — unit tests + lint (library, sample, native-mock) + `verifyPureKotlin` |
| AAR inspection (`unzip -l`) | `jni/arm64-v8a/liboffice2pdf_jni.so`, `NOTICE`, `MPL-2.0.txt`, `consumer-rules.pro` at root; AIDL packaged |
| Bridge symbol check (`llvm-nm -D`) | no undefined `libreofficekit_*`; no `DT_NEEDED` on `liblo-native-code.so` |
| **Device, real payload** (`Pixel_9_API_35`) | 14/14 instrumented tests: six formats, encrypted OOXML, encrypted legacy `.xls`, isolated mode, timeouts/cancel/worker-death, Carlito fonts |
| `adb exec-out run-as … cat files/ac20/encrypted.pdf` → `EncryptedPdfPdfBoxTest` | PASS 2/2 — `/Encrypt` present, opens with `reader`, rejects missing/wrong, `/P` restrictions enforced, text matches the unencrypted twin |
| **Sample app on device** | engine banner → sample pick → convert → `PdfRenderer` preview → share, screenshot-verified |

### Device verification (real LibreOfficeKit 26.2.7.3, arm64-v8a)

| Fixture | Pages | PDF | Time |
|:--|--:|--:|--:|
| `plain.docx` | 1 | 24,571 B | 950 ms cold / 214 ms warm |
| `plain.xlsx` | 2 | 23,465 B | 153 ms |
| `plain.pptx` | 2 | 20,440 B | 285 ms |
| `plain.doc` | 1 | 11,879 B | 63 ms |
| `plain.xls` | 1 | 13,585 B | 56 ms |
| `plain.ppt` | 2 | 17,226 B | 54 ms |
| `enc-agile.docx` (password `secret`) | 1 | 24,571 B | 793 ms |

- `%PDF-` header asserted; page counts from `PdfProbe`; preview rendered with
  `PdfRenderer`.
- Embedded fonts in the DOCX output: `Carlito-Regular`, `Carlito-Bold` → the
  Calibri→Carlito substitution pipeline works on device.
- Wrong password → `InvalidPasswordException`; correct password →
  `wasEncrypted = true`.
- `ExecutionMode.ISOLATED` converts through `:office2pdf_worker`.

---

## How to Run & Test

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home

# 1. Payload (already installed in this workspace; repeatable from scratch)
native/scripts/fetch-payload.sh --abi arm64-v8a
native/scripts/fetch-fonts.sh    # OFL licence texts only; the TTFs ship in the payload's user/fonts
native/scripts/install-payload.sh --abi arm64-v8a
native/scripts/verify-payload.sh

# 2. JVM suite (fast; includes real JNI against the mock)
./gradlew :office2pdf:testDebugUnitTest

# 3. Build gates
./gradlew :office2pdf:assembleRelease :sample:assembleDebug :sample:assembleRelease
./gradlew :office2pdf:verifyNativePayload :office2pdf:verify16KbElfAlignment
./gradlew :office2pdf:publishToMavenLocal
./gradlew check

# 4. Device (emulator Pixel_9_API_35 is installed)
./gradlew :office2pdf:connectedDebugAndroidTest
```

Test wiring already in place for the tester:
- `buildHostJni` runs before any `Test` task; `-Doffice2pdf.hostJniDir` points at
  `office2pdf/build/host-jni/lib`.
- System properties: `office2pdf.hostJniDir`, `office2pdf.projectRoot`,
  `office2pdf.fixturesDir`, `office2pdf.payloadDir`.
- `:fixtures` is on the unit-test classpath; `:fixtures:exportFixtures` feeds
  androidTest assets (`assets/*.docx`, `assets/mini/*`).
- `:native-mock` (`libmock_lok.so`) and the bridge ship in the androidTest APK, so
  `MockLokInstrumentedTest` can convert on a device without the payload.
- Fixtures are in the androidTest APK; mock modes are chosen by file name
  (`plain`, `progress`, `echo`, `encrypted`, `error`, `unsupported`, `crash`,
  `hang`); password is `secret`.
- For a real-payload test, gate on
  `Assume.assumeTrue(Office2Pdf.engineStatus(context).state == EngineState.READY)`.

---

## Deviations / Notes

1. **`nativeConvert` gained a `maxPasswordAttempts` parameter** (the plan's sketch
   had only `passwordWaitMs`). JNI cannot carry LO's error text reliably, so the
   bridge returns a code and Kotlin reads `nativeError(handle)`; the retry cap
   must live in the bridge because LibreOfficeKit re-invokes the password
   callback itself.
2. **`UriResolver` lives in `engine/`, not `internal/`** — `verifyPureKotlin`
   forbids `android.*` in `internal`.
3. **Payload layout differs from the plan's `assets/office2pdf/payload/`**:
   LibreOffice hard-codes `file:///assets/program/unorc`, so `program/` and
   `share/` ship at the APK asset root (uncompressed) and only the `unpack` tree
   is extracted. `install-payload.sh`, `verify-payload.sh`,
   `verifyNativePayload`, `.gitignore` and docs all follow this layout.
4. **`PayloadSource` root is `unpack`**, manifest at `assets/unpack/manifest.json`.
5. **No `EmbedStandardFonts` verification against the payload** — the key is not
   present in current `pdfexport.cxx`; documented as advisory.
6. **Encrypted legacy fixtures**: POI cannot *write* encrypted binary `.doc` or
   `.ppt` (nor 40-bit RC4 BIFF). `FixtureWriter` emits agile/standard OOXML and
   BIFF CryptoAPI `.xls`; missing variants are covered at *probe* level by
   `MiniContainers`. `plain.doc` is based on a 19 KB Word 97 template generated
   once with macOS `textutil` (documented in `fixtures/README.md`).
7. **`engineStatus()` loads the payload `.so`** to test presence (with
   `extractNativeLibs=false` there is no file to stat). Documented as "call off
   the main thread".
8. **`useLegacyPackaging = true`** in library and sample: LibreOffice's Android
   payload resolves modules from disk; `InProcessEngine.mirrorLibraries()`
   symlinks the extracted `.so` files into `<payload>/lib`.
9. **AAR legal files** are injected into the AAR root by a `doLast` on
   `bundleReleaseAar` (AGP only merges consumer rules into `proguard.txt`).
10. **`OFFICE2PDF_LOGCAT=1`** (env) makes the bridge call the payload's
    `redirect_1stdio` so LibreOffice warnings reach logcat; off by default.
11. **`verify16KbElfAlignment` is part of `check`**, so `./gradlew check` now
    builds `:sample:assembleRelease` (R8) to inspect the release APK. Use
    `./gradlew :office2pdf:check -x verify16KbElfAlignment` for a fast Kotlin
    loop; the gate is skipped automatically for `allowThinAar`/`skipNative`
    builds. It is not attached to `:sample:assembleRelease` because that would
    create a task cycle (`gate → sample:assembleRelease → gate`); the exact
    standalone command is `./gradlew :office2pdf:verify16KbElfAlignment`.
12. **`:sample` is arm64-v8a-only**; `:office2pdf` still honours
    `-Poffice2pdf.payloadAbis` for multi-ABI AARs. The metric fonts are no longer
    duplicated from `fetch-fonts.sh` — the payload's `user/fonts` is the single
    source (see the 16 KB/APK-size fix log).

---

## Fix Log

### 2026-12-03 — 16 KB ELF alignment (Fold8 Ultra install failure) + APK size

**Symptom.** The debug APK was rejected on a Fold8 Ultra with **“ELF alignment
check failed”** (Android 16 KB page-size compatibility). Conversion never got a
chance to run.

**Root cause.** Only `liboffice2pdf_jni.so` shipped 4 KB `PT_LOAD` segments
(`0x1000`). NDK r27 still defaults to `-z max-page-size=4096` (r28 flipped it).
`verifyNativePayload` and `verify-payload.sh` only inspected the 13 LibreOffice
payload libs, so the bridge — the one library *we* build — was never checked.

**Per-library diagnosis** (`llvm-readelf -lW`, before the fix, `sample-debug.apk`
`lib/arm64-v8a/`):

| Library | `PT_LOAD` alignments | Verdict |
|:--|:--|:--|
| `liboffice2pdf_jni.so` | `0x1000, 0x1000, 0x1000` | **FAIL** |
| `libc++_shared.so` (NDK r27) | `0x4000 ×4` | ok |
| `liblo-native-code.so` + 12 NSS/SQLite libs | `0x4000 ×3` each | ok |
| `libandroidx.graphics.path.so` (Compose) | `0x4000 ×3` | ok |

`zipalign -c -P 16` already passed *before* the fix because
`useLegacyPackaging=true` compresses the `.so` entries — zipalign cannot see
them. The ELF program headers are the authoritative check.

**Fixes**

- `office2pdf/src/main/cpp/CMakeLists.txt` and
  `native-mock/src/main/cpp/CMakeLists.txt`: link both Android targets with
  `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` (guarded by
  `if(ANDROID)` so the host CMake build is unaffected).
- `office2pdf/build.gradle.kts` + `native-mock/build.gradle.kts`: pass
  `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` to CMake as well.
- New `:office2pdf:verify16KbElfAlignment` task: parses every `PT_LOAD` of every
  `.so` in `office2pdf/build/outputs/aar/*.aar` and
  `sample/build/outputs/apk/{debug,release}/*.apk`, and runs
  `zipalign -c -P 16` on both APKs. Wired into `check`; the exact standalone
  command is documented in README/project.md.
- `verifyNativePayload` and `native/scripts/verify-payload.sh` now enumerate
  **every** `.so` per ABI (the 13 required payload libs are still required) and
  fail when a file has zero `PT_LOAD` segments, so the check cannot pass
  vacuously.
- `sample/build.gradle.kts`: `ndk { abiFilters += listOf("arm64-v8a") }` — only
  arm64 has a LibreOffice payload; the other three ABIs merely added
  `libandroidx.graphics.path.so` copies.
- **Font-pack dedup (APK size):** the payload already ships all 20 required
  Carlito/Caladea/Liberation files in `assets/unpack/user/fonts` (Liberation is
  byte-identical to the downloaded pack; Carlito/Caladea are the upstream
  LibreOffice builds with the same family names and metric compatibility).
  `install-payload.sh` no longer copies `native/build/payload/fonts` into
  `assets/unpack/fonts`; it copies only `OFL-*.txt` into `licenses/`.
  `ConversionEngine`, `FontConfigGenerator`, `FontPack` KDoc, the Gradle gate and
  `verify-payload.sh` now look under `<payload>/user/fonts`; the manifest was
  regenerated (44 files / 11 MB, no `fonts/` entries).

**After the fix — every arm64 library reports `0x4000` on every `PT_LOAD`:**

| Library | `PT_LOAD` alignments |
|:--|:--|
| `liboffice2pdf_jni.so` | `0x4000, 0x4000, 0x4000` |
| `libc++_shared.so` | `0x4000 ×4` |
| `libandroidx.graphics.path.so` | `0x4000 ×3` |
| `liblo-native-code.so` + 12 payload libs | `0x4000 ×3` each |

**Verification**

| Gate | Result |
|:--|:--|
| `./gradlew :office2pdf:assembleRelease :sample:assembleDebug :sample:assembleRelease` | PASS |
| `./gradlew :office2pdf:verifyNativePayload :office2pdf:verify16KbElfAlignment` | PASS — gate printed all 46 `.so` checks; `zipalign -P 16` ok for both APKs |
| `zipalign -c -P 16 -v 4 sample-debug.apk` / `sample-release-unsigned.apk` | exit 0 |
| `native/scripts/install-payload.sh` + `verify-payload.sh` | PASS — 13 libs, manifest 26.2.7.3, 20 fonts in `user/fonts`, notices |
| `./gradlew :office2pdf:testDebugUnitTest :office2pdf:publishToMavenLocal check` | PASS — 156 test executions (78 debug + 78 release), 0 failures; lint + `verifyPureKotlin` + 16 KB gate |
| `./gradlew :office2pdf:connectedDebugAndroidTest` (Pixel_9_API_35) | **14/14**, including `FontRenderingIntegrationTest.calibriDocumentEmbedsCarlitoSubstitution` and all real-payload conversions |
| `adb install -r sample-debug.apk` + launch | Success; payload extracted, `fonts.conf` `<dir>` = `…/user/fonts` + `/system/fonts`, no `fonts/` |

**Negative test of the gate (not vacuous).** Built a deliberately unaligned
aarch64 `.so` (`clang -shared -nostdlib`, `PT_LOAD=0x1000`) and injected it as
`office2pdf/build/outputs/aar/zzz-bad.aar`. `verify16KbElfAlignment` failed with:

```
zzz-bad.aar!lib/arm64-v8a/libbad.so: PT_LOAD p_align=0x1000, 0x1000 < 0x4000 (16 KB page size)
```

The artifact was removed and the gate re-run green.

**Artifacts**

- `sample/build/outputs/apk/debug/sample-debug.apk` — **107,889,445 B**
  (was 115,419,258 B, **−7,529,813 B / −6.5 %**)
  `sha256 50f138b671368b09b856b58d89d973b726fc5d7a57d1f0f9d69798b2fbab25cb`
- `sample/build/outputs/apk/release/sample-release-unsigned.apk` — 92,920,577 B
  `sha256 7ee8931cc73fdd488c5de8436236e77c05d80b963f6e7fb9794337f7d6d967ef`
- `office2pdf/build/outputs/aar/office2pdf-release.aar` — 81,499,349 B

**Note.** Kotlin block comments nest: a `/*` sequence inside a KDoc
(`build-tools/*.x`) silently swallowed the rest of `build.gradle.kts`, so the new
task was registered but never executed. The comment was reworded; this is why the
gate is now verified by an actual task run, not just by compilation.

### 2026-12-03 — review cycle 2 (font-pack installation + shell MINORs)

**MAJOR — the documented from-scratch payload flow installed no fonts.**
`fetch-fonts.sh` writes the 20-file pack to `native/build/payload/fonts/`, but
`install-payload.sh` only looked inside `native/build/payload/<abi>/fonts`, so a
clean checkout produced `assets/unpack/` with no `fonts/`; `verifyNativePayload`
and `assembleRelease` then failed the gate, and an AAR built without the gate
would throw `EngineNotInstalledException` for every conversion. The same mismatch
made ABI auto-detection treat `fonts/` as an ABI ("missing payload for fonts").

Fixes in `native/scripts/install-payload.sh`:
- ABI auto-detection now excludes the shared directory:
  `find … -not -name '.*' -not -name 'fonts'`.
- The pack is copied from `$PAYLOAD_ROOT/fonts` into `$UNPACK_ROOT/fonts`
  (keeping the per-ABI `$source_dir/fonts` fallback for self-built payloads)
  **before** `emit-manifest.sh`, so it is covered by the manifest and both gates.

**MINOR — `emit-manifest.sh` could verify a BYO root `fonts.conf`.**
Added `fonts.conf) continue ;;` to the exclusion list, so a payload that ships one
cannot be manifest-verified and then overwritten by the generator (which would
re-introduce the re-extraction bug). Verified with a synthetic tree:

```
$ ls /tmp/mtest  ->  fonts.conf  fonts/a.ttf  keep.bin
$ emit-manifest.sh /tmp/mtest
  paths: ['fonts/a.ttf', 'keep.bin']      # root fonts.conf excluded
```

**MINOR — `verify-payload.sh` degraded silently without the shared font list.**
The `else` branch now calls `fail "missing $FONT_LIST"` instead of leaving
`REQUIRED_FONTS` empty, and the redundant single-font sentinel was replaced by a
counted line: `ok  metric font pack (20 files)`.

**NITs.** `native/README.md` tree now says `licenses/`; the `RuntimeAssetManager`
KDoc describes the real extracted layout (`program/ etc/ user/ fonts/ licenses/`,
no `share/`, no `fonts.conf` — the latter is generated at the payload root by
`InProcessEngine.open()` and is deliberately outside the verified set).

**Clean-slate verification** (deleted `native/build`,
`office2pdf/src/main/jniLibs`, `office2pdf/src/main/assets/{program,share,unpack}`;
kept `native/.cache`):

```bash
native/scripts/fetch-payload.sh --abi arm64-v8a   # 13 libs, 86 data files → 212 MB
native/scripts/fetch-fonts.sh                     # 20 TTF + 3 OFL texts
native/scripts/install-payload.sh                 # no --abi on purpose
#   ==> installing arm64-v8a          (fonts/ NOT treated as an ABI)
#   fonts: 20 ttf in assets/unpack/fonts
#   manifest: 64 files, "version": "26.2.7.3", 18 MB
native/scripts/verify-payload.sh
#   ok  metric font pack (20 files)
#   ok  manifest.json | apk-side program/ and share/ | license notices
#   Payload verification passed.
```

| Gate | Result |
|:--|:--|
| `:office2pdf:verifyNativePayload` | PASS (20 fonts via the shared list) |
| `:office2pdf:assembleRelease` | PASS — 81 MB AAR, `assets/unpack/manifest.json` `"version": "26.2.7.3"`, 20 `.ttf` under `assets/unpack/fonts/` |
| `:sample:assembleDebug` / `:sample:assembleRelease` | PASS |
| `:office2pdf:publishToMavenLocal` | PASS |
| `check` | PASS — **78/78 JVM tests** |
| `:office2pdf:connectedDebugAndroidTest` (Pixel 9 API 35) | **14/14**, including the device encrypted-PDF export and Carlito rendering |

### 2026-12-03 — review cycle 1 (3 MAJOR + production MINORs)

**MAJOR #1 — generated `fonts.conf` wrote into the manifest-verified payload tree.**
`InProcessEngine.open()` wrote `<payload>/etc/fonts/fonts.conf`, which is entry #1
of `assets/unpack/manifest.json`, so the next `RuntimeAssetManager.prepare()`
failed its size/sha256 check and re-extracted the whole ~18 MB tree; because the
font signature then matched, the upstream template stayed on disk and the alias
set was lost. The generated config now lives at **`<payload>/fonts.conf`** (outside
the manifest), is rewritten on **every** `open()` (so `extraFontDirs` changes and
reused handles stay current), and `FONTCONFIG_FILE` is set by `LokEngine::open()`
*after* `nativeBootstrap`, so it wins over the bootstrap's `<dataDir>/etc/fonts`
default. Device evidence after `warmUp` + conversions:

```
<noBackup>/office2pdf/1.0.0-77a9e7cb/
  fonts.conf          5965 B   (generated, not in manifest)
  etc/fonts/fonts.conf  sha256 76fa17e8…  == manifest sha256 76fa17e8…  (untouched)
  (no .tmp-* directories)
```

`FontRenderingIntegrationTest` still finds `Carlito` in the exported PDF, and no
re-extraction happens on the first conversion after `warmUp()`.

**MAJOR #2 — stream/URI sources were consumed twice.**
`convert()` now materialises the source **once**, into the job dir, before probing;
the probe and the conversion use that same file (renamed to `input.<detected-ext>`
for LibreOffice's extension-based filter detection; a caller-owned `FileSource` is
never copied or renamed). `ProbedReader`'s temp file is gone from the conversion
path, and the job dir is the single cleanup owner, so success/failure/cancel all
remove it. One-shot `InputStream` factories now work, and `StreamSource` documents
that `detect()`/`isEncrypted()` each consume one stream, so callers that probe and
convert should pass a source that can open a fresh stream.

**MAJOR #3 — `RuntimeAssetManager.prepare()` raced on cold start.**
`prepare()` is now serialised per canonical `baseDir` with a process-wide lock map:
the first caller extracts, every concurrent caller then observes the verified tree
with zero I/O. Pruning ignores `.tmp-*` trees (they belong to an in-flight
extraction) and only removes old version directories; stale `.tmp-*` trees older
than 10 minutes are swept *inside* the lock. `adopt()` accepts a manifest-verified
`runtimeDir` without a `.ready` marker (the marker only exists for trees we
extracted), and `engineStatus()` now validates the `runtimeDir` and reports
`PAYLOAD_MISSING` with the offending files instead of a bogus `READY` — so the
sample's dev payload-folder toggle is accurate.

**MINORs**

- Stale `assets/office2pdf/payload` references removed from
  `docs/native-payload.md`, `docs/architecture.md`, `native/README.md`,
  `install-payload.sh`, `PayloadManifest` KDoc, the `office2pdf.payloadDir` test
  property (`assets/unpack`) and both `ConversionEngine` error strings; the docs
  now describe `assets/{program,share,unpack}` and `<payload>/fonts.conf`.
- `fetch-payload.sh --abi a,b` splits on commas like `install-payload.sh`.
- Both scripts read `payload.version` from `payload.properties`; the installed
  `assets/unpack/manifest.json` now records `"version": "26.2.7.3"` (verified).
- Font gates share one source of truth:
  `office2pdf/src/main/resources/com/office2pdf/payload-fonts.txt` (20 files) is
  read by `FontPack.REQUIRED_FILES`, `verifyNativePayload` and
  `native/scripts/verify-payload.sh`, so a payload cannot pass the gates and fail
  at runtime.
- `adopt()`/`engineStatus()` `runtimeDir` handling (above).
- `.gitignore` ignores `.kotlin/`.
- `FileUrls.decodePath` accumulates `%XX` bytes and decodes UTF-8, so non-ASCII
  paths round-trip.
- Added `office2pdf/src/main/cpp/lok_headers/README.md` with upstream URLs,
  MPL-2.0 provenance and SHA-256 hashes of the four vendored headers.
- `lok_engine.cpp` callback state is guarded by a dedicated `std::recursive_mutex`
  (`cbMu_`) — separate from the conversion mutex so a worker-thread status callback
  cannot deadlock, recursive because a password answer can re-enter synchronously.
  `sink_` assignment/clearing is guarded too, closing the late-callback UAF window.
- Sample output filenames are sanitised to a safe basename (no separators/`..`,
  length-capped) before resolving under `cacheDir/office2pdf`.
- `ConversionWorkerService` sweeps stale `cacheDir/office2pdf-worker/*` scratch
  directories on startup and before each job, so watchdog kills leave no debris.
- Removed dead `copyFontAssetIfPresent()` and the unneeded
  `-dontwarn org.apache.**`.

**Verification after review cycle 1**

| Gate | Result |
|:--|:--|
| `:office2pdf:cleanTest testDebugUnitTest --rerun-tasks` | **73/73**, 0 failures |
| `:office2pdf:connectedDebugAndroidTest` (Pixel 9 API 35) | **14/14**, incl. `FontRenderingIntegrationTest` (Carlito embedded) |
| AC-20 device export → `EncryptedPdfPdfBoxTest` | **2/2**, 24,809 B, `/Encrypt` present, permissions enforced |
| Device payload check | `etc/fonts/fonts.conf` sha256 unchanged, generated `<payload>/fonts.conf`, no `.tmp-*` |
| `check`, `verifyNativePayload`, `assembleRelease`, `sample:assembleDebug`, `sample:assembleRelease`, `publishToMavenLocal` | PASS |
| `native/scripts/install-payload.sh` + `verify-payload.sh` | PASS, manifest version `26.2.7.3`, 20 fonts checked |

### 2026-12-03 — tester round 1 (AC-5, AC-19, AC-20, build integrity)

**Bug 1 (BLOCKER) — PDF filter options used a wire format LibreOffice ignores.**
`PdfExportFilterData` emitted `{"FilterData":{…bare scalars…}}`, but
`document_saveAs` forwards the string to `comphelper::JsonToPropertyValues`, which
requires a top-level object of `{"type":…,"value":…}` pairs. Every option was
therefore a no-op against the real engine (the mocked echo could not catch it).
Now emitted as:

```json
{"EncryptFile":{"type":"boolean","value":"true"},
 "DocumentOpenPassword":{"type":"string","value":"reader"},
 "Quality":{"type":"long","value":"85"}}
```

with sorted keys, deterministic escaping and `boolean`/`string`/`long` only.

**Bug 2 (MAJOR) — `RestrictPermissions` was never sent.**
`pdfexport.cxx` applies `Printing`/`Changes`/`EnableCopyingOfContent`/
`EnableTextAccessForAccessibilityTools` only when `RestrictPermissions` is true;
otherwise it resets permissions to "allow everything". It is now emitted whenever
a permission is restricted or an owner password is set. Verified with PDFBox:
copy/edit/annotate/form denied, printing allowed.

**Bug 3 (MAJOR) — legacy encrypted `.xls` rejected the correct password.**
Device logcat (`OFFICE2PDF_LOGCAT=1`) showed LibreOffice asking for the password
three times in the same millisecond and then aborting:

```
password callback url=…/input.xls attempt=1 supplied=1
password callback url=…/input.xls attempt=2 supplied=1
password callback url=…/input.xls attempt=3 supplied=1
documentLoad failed (supplied=1 aborted=1): loadComponentFromURL returned an empty reference
```

That is LibreOffice *rejecting* the password, not a callback bug. Root cause: POI's
record encryption (`EncryptionMode.cryptoAPI`) defaults to a **40-bit** RC4 key
(`EncryptionHeader.keyBits = 40`, verified in the FILEPASS bytes), while
LibreOffice's `MSCodec_CryptoAPI::InitCipher` always derives a **128-bit** RC4 key
from `SHA1(salt + password)` and ignores `keyBits` — a 40-bit file can never
verify, whatever the password. POI's own `HSSFWorkbook.setEncryptionMode` javadoc
says "use `binaryRC4` for Libre Office" for the same reason.

Fix (fixtures): `FixtureWriter.encryptLegacyXls` now sets
`EncryptionHeader.keySize = 128` and confirms the encryptor before writing, so the
fixture is a genuine 128-bit CryptoAPI BIFF8 file that both Excel and LibreOffice
can open (`keyBits` in FILEPASS is now `80 00 00 00` instead of `28 00 00 00`).
Device result: one password callback, conversion succeeds.

Also hardened the failure classification so a non-password load error is not
reported as a bad password: the bridge now records `passwordRejected_` only when
LibreOffice asks again *after* a password was supplied, and classifies any other
failure with `classifyLoadError` (unsupported/corrupted). The resolver also keeps
answering with the known `inputPassword` for repeated requests unless an
interactive provider is configured.

**Bug 4 (MAJOR, test integrity) — `buildHostJni` declared no inputs.**
It now declares `src/main/cpp/**/*.{h,hpp,c,cpp,txt,cmake}`,
`native/mock-lok/**/*.{h,hpp,c,cpp,txt,cmake}` and
`native/host-cmake/CMakeLists.txt` as inputs. Verified: a real content edit to
`lok_engine.cpp` reruns the task, an unchanged tree is `UP-TO-DATE`.

**Verification after the fixes**

| Gate | Result |
|:--|:--|
| `:office2pdf:cleanTest testDebugUnitTest` | **73/73**, 0 failures |
| `:office2pdf:connectedDebugAndroidTest` (Pixel_9_API_35) | **14/14** |
| AC-20 device export → `EncryptedPdfPdfBoxTest` | **2/2**, 24,810 B, `/Encrypt` present, permissions enforced |
| `assembleRelease` / `sample:assembleDebug` / `sample:assembleRelease` | PASS |
| `verifyNativePayload` / `publishToMavenLocal` / `check` | PASS |

### 2026-12-03 — real-engine bootstrap (resolves the task-001 blocker)

**Symptom.** `libreofficekit_hook_2` failed with
`Bootstrapping exception 'cannot find /org.openoffice.Setup/L10N'` and then
SIGSEGV'd inside `liblo-native-code.so`.

**Root cause.** `lo_initialize()` sets `BRAND_BASE_DIR = "<install>/.."` whenever a
`user_profile_url` is passed. That overrides the `BRAND_BASE_DIR=file:///assets`
value the Android payload puts in `program/fundamentalrc`, so
`CONFIGURATION_LAYERS` (xcsxcu/res) resolved to a non-existent `<payload>/share`
instead of the APK assets. The configuration came up empty, `/org.openoffice.Setup`
did not exist, and the bootstrap crashed. Upstream avoids this by calling the
one-argument `libreofficekit_hook` (null profile).

**Fix.**
- `LokEngine::open()` passes `nullptr` when the profile URL is empty, and the
  Android APK-asset path passes an empty profile URL; LibreOffice then uses
  `bootstraprc`'s `UserInstallation=file://$APP_DATA_DIR`.
- `nativeBootstrap` resolves `libreofficekit_initialize` through the payload's
  `dlopen` handle (`RTLD_NOLOAD`) because Android loads libraries with
  `RTLD_LOCAL`, where `dlsym(RTLD_DEFAULT, …)` fails.
- `hook_2` invocation is wrapped in `try/catch` so a LibreOffice exception becomes
  a diagnosable `EngineNotInstalledException` instead of a process abort.
- Payload assets moved to `assets/program` + `assets/share` (APK root, STORED)
  with the remainder in `assets/unpack`; `useLegacyPackaging=true` plus
  `<payload>/lib` symlinks for `osl::Module`.
- Wrong-password handling now prefers `INVALID_PASSWORD` over
  `PASSWORD_REQUIRED` once a password has actually been supplied (LibreOffice
  reports it as "type detection aborted", which we rewrite into a clear message).
- Sample: warms the engine at startup, applies window insets on the preview
  screen, singularises "1 page".

**Verified** on `Pixel_9_API_35` with payload 26.2.7.3: all six formats convert
(54–950 ms), encrypted OOXML works, wrong password maps to
`InvalidPasswordException`, isolated mode works, Carlito substitution confirmed in
the PDF, and the sample's full pick → convert → preview → share flow was exercised
by screenshot.

### 2026-12-03 — APK size-reduction pass (measure, compress, verify)

Goal: make the demo APK significantly smaller without losing any conversion
capability. Every step below was measured on a **freshly written** artifact
(delete `sample/build/outputs/apk/*` first: repackaging into an existing
`sample-debug.apk` can leave a multi-MB gap before `AndroidManifest.xml`, which
made an intermediate build look 6 MB bigger than its contents).

#### Step 0 — baseline breakdown (`sample-debug.apk`, 107,889,445 B)

`unzip -lv sample-debug.apk | sort -k1 -n -r | head -30`, compressed contribution
(decimal MB) and share of the APK:

| Area | Bytes | Share |
|:--|--:|--:|
| `lib/arm64-v8a/*.so` (14 files) | 79.96 MB | 74.1 % |
| — `liblo-native-code.so` | 76.74 MB deflated (**196.07 MB raw**) | 71.1 % |
| `assets/unpack/**` (**all STORED**) | 11.26 MB | 10.4 % |
| — `assets/unpack/user/fonts/*.ttf` | 9.67 MB | |
| — `assets/unpack/program/*.rdb` | 1.07 MB | |
| `assets/share/**` (STORED) | 5.61 MB | 5.2 % |
| — `share/config/images_colibre.zip` | 2.96 MB | |
| `assets/program/**` (STORED) | 1.35 MB | 1.3 % |
| `classes*.dex` (2 files, debug) | 8.90 MB | 8.2 % |
| `resources.arsc` | 0.42 MB | 0.4 % |
| `assets/samples/*` | 0.03 MB | |

Compression / strip probes on a **copy** of the payload `.so` (NDK r27
`llvm-strip`, zlib via `gzip -n`):

| Variant | Raw bytes | Deflated |
|:--|--:|--:|
| original | 196,067,888 | 76,741,125 (zlib 1) / 70,776,846 (zlib 6) / 70,581,148 (zlib 9) |
| `llvm-strip --strip-unneeded` | 196,067,888 (**0**) | 0 |
| `llvm-strip --strip-debug` | 196,067,888 (**0**) | 0 |
| `llvm-strip --strip-all` | 196,067,888 (**0**) | 0 |

The upstream artifact is already stripped (no `.symtab`, no `.debug_*`); only
`.dynsym`/`.text`/`.rodata`/`.rela.dyn`/`.eh_frame`/`.gcc_except_table` remain,
so **Step 3 has no headroom** and the staged library was left untouched.

#### Step 1 — signed release build (quick win)

`sample/build.gradle.kts` now signs `release` with an optional distribution key
(`-Poffice2pdf.release.storeFile=… -Poffice2pdf.release.storePassword=…`) and
falls back to AGP's debug keystore, so `:sample:assembleRelease` produces an
installable `sample-release.apk` on a clean checkout with no key in git
(`TODO(release)` note in the build file). Signing adds an 8,192-byte APK signing
block; the win is the release build itself:

| Lever | Baseline debug | Release | Δ |
|:--|--:|--:|--:|
| `liblo-native-code.so` deflate level (1 → 6) | 76.74 MB | 70.78 MB | −5.96 MB |
| `classes*.dex` (R8 + shrinking, 2 dex → 1) | 8.90 MB | 0.97 MB | −7.93 MB |
| `resources.arsc` (resource shrinking) | 0.42 MB | 0.09 MB | −0.33 MB |
| **`sample-release.apk`** | 107,889,445 | **92,920,577** unsigned (+8,192 signed) | **−14.96 MB (−13.9 %)** |

#### Step 2 — compress the extract-on-demand payload (−6.05 MB)

`assets/program` + `assets/share` must stay STORED (LibreOffice maps them out of
the APK). `assets/unpack/**` is only ever *copied to app storage*, yet the global
`noCompress` list forced its `ttf`/`rdb`/`conf` files into the APK verbatim. It
now ships as one DEFLATED archive:

- `:office2pdf:packUnpackPayload` zips `src/main/assets/unpack/` into
  `build/generated/packedUnpack/unpack.pak` (reproducible: fixed order,
  timestamps cleared) and `copyUnpackManifest` writes
  `unpack-manifest.json` beside it. Both are added as an asset source root.
- `androidResources.ignoreAssetsPattern = "unpack"` in **both** modules drops the
  raw directory from the AAR and the APK (verified: `assets/unpack/` entries = 0
  in the APK; `unpack.pak` + `unpack-manifest.json` present).
- `AssetPayloadSource` streams `assets/unpack.pak` once via the new
  `PayloadSource.streamEntries()` seam; `RuntimeAssetManager.prepare()` writes
  and verifies every entry exactly as before (size + sha256, `.ready` last,
  missing entries are a hard error). The raw per-file asset layout and
  `runtimeDir` are still supported as fallbacks.
- `verifyNativePayload` now also fails when the generated archive is missing,
  stale, or disagrees with `assets/unpack/` (entry count + per-entry size) and
  when `unpack-manifest.json` differs from the source manifest.

| Artifact | Before | After | Δ |
|:--|--:|--:|--:|
| `assets/unpack/**` → `assets/unpack.pak` | 11,260,762 (STORED) | 5,214,203 (DEFLATED) + 2,394 manifest | −6.04 MB |
| `sample-release.apk` | 92,928,769 | **86,879,694** | **−6.05 MB (−6.5 %)** |
| `sample-debug.apk` | 107,889,445 | **101,843,610** | −6.05 MB |
| `office2pdf-release.aar` | 81,499,349 | 81,454,295 | −0.05 MB (AAR assets were already deflated internally) |

#### Final artifacts

| Artifact | Bytes | sha256 |
|:--|--:|:--|
| `sample/build/outputs/apk/release/sample-release.apk` (debug-keystore signed) | **86,879,694** | `0e25b19bb24f8e84b4dcf7d769270868d50ff3e0942f6872b13f2930e12726ca` |
| `sample/build/outputs/apk/debug/sample-debug.apk` | 101,843,610 | `ff78fdbd2a03a352de0000c8d106e4b015eee51d57ce7d1d8e96f8887f21725f` |
| `office2pdf/build/outputs/aar/office2pdf-release.aar` | 81,454,295 | `9df7ea5a990595e2af75d02db537e420121fd415c40d28c0ea59dd79691eac40` |

**Total: 107,889,445 → 86,879,694 B (−21,009,751 B, −19.5 %).** The APK is now
below 90 MB, but only just: 81.5 % of it (70.78 MB deflated) is
`liblo-native-code.so`.

#### Verification (all green)

| Gate | Result |
|:--|:--|
| `:office2pdf:verifyNativePayload` | PASS — 13 payload libs (+ bridge), ELF machine, `PT_LOAD` ≥ `0x4000`, 20 fonts, notices, **new** `unpack.pak` ↔ source-manifest consistency |
| `:office2pdf:verify16KbElfAlignment` | PASS — `office2pdf-release.aar`, `sample-debug.apk`, `sample-release.apk`; every `PT_LOAD = 0x4000`; `zipalign -c -P 16` ok (build-tools 35.0.0) |
| `check` | PASS (lint, `verifyPureKotlin`, unit tests, 16 KB gate) |
| `:office2pdf:testDebugUnitTest` | PASS — incl. 2 new `RuntimeAssetManagerTest` cases: streaming source extracted in one pass (`open()` forbidden), and a stream that skips a manifest entry fails instead of half-extracting (10/10 in that class) |
| `:office2pdf:connectedDebugAndroidTest` (Pixel_9_API_35) | **14/14 PASS**, incl. `RealPayloadIntegrationTest` (six formats + encrypted OOXML), `FontRenderingIntegrationTest` (Carlito substitution), `IsolatedWorkerTest` (run solo + full suite; one cold-boot flake was not reproducible on re-run) |
| `adb install -r sample-release.apk` + UI automation | **PASS** — `engine ready`, `arm64-v8a`, `LibreOffice 26.2`; payload extracted from `unpack.pak` into a fresh `1.0.0-ffd014c0/`; `plain.docx` → 1 page / 30 KB / 2.9 s; `plain.xlsx` → 2 pages / 30 KB / 2.0 s |

#### Remaining big items (realistic next steps, nothing further done here)

1. **`liblo-native-code.so` — 70.78 MB deflated (81.5 % of the APK).** The only
   large lever left. Options, best first:
   - **Play Asset Delivery / on-demand payload** → base APK ≈ 16 MB, engine
     delivered as an install-time or fast-follow asset pack; needs
     `runtimeDir` plumbing in the host app (already supported/validated) and a
     distribution decision, not code.
   - **Custom LibreOffice build** (the `native/docker` pipeline): drop unused
     filter/UI/langpack/ICU data and enable LTO. `.rodata` is 50.9 MB and
     `.text` 84.8 MB raw; 10–25 % off the deflated `.so` (7–18 MB) is plausible
     but requires a multi-hour Linux build that cannot be validated on this
     machine.
   - zlib level 9 instead of AGP's 6: −0.2 MB (70.78 → 70.58) for a much slower
     packaging step — not worth it. `llvm-strip`: 0, see Step 0.
2. **`assets/share` — 5.61 MB.** `share/config/images_colibre.zip` (2.96 MB,
   STORED, the UI icon theme) is the single largest non-code entry and is almost
   certainly unused for headless conversion — worth ~−2.96 MB after a device test
   proving search/pickers still work; the remaining ~2.6 MB is registry/filter
   data LibreOffice loads by name.
3. **`assets/unpack.pak` — 5.21 MB**, of which ~4.4 MB are the 20 Office-metric
   fonts. Required by the brief, so not removable.
4. NSS/SQLite libs ≈ 3.2 MB — required for encryption support.

#### Files changed in this pass

- `office2pdf/build.gradle.kts` — `packUnpackPayload` + `copyUnpackManifest`,
  asset source root, `ignoreAssetsPattern = "unpack"`, task wiring,
  `verifyNativePayload` archive consistency check.
- `sample/build.gradle.kts` — release signing (property override → debug
  keystore fallback), `ignoreAssetsPattern = "unpack"`.
- `office2pdf/src/main/kotlin/com/office2pdf/engine/AssetPayloadSource.kt` —
  `unpack.pak` streaming/lookup, manifest asset, legacy raw-tree fallback.
- `office2pdf/src/main/kotlin/com/office2pdf/runtime/PayloadManifest.kt` —
  `PayloadSource.streamEntries()` seam (default `false`).
- `office2pdf/src/main/kotlin/com/office2pdf/runtime/RuntimeAssetManager.kt` —
  single-pass extraction with identical per-file verification, missing-entry
  detection.
- `office2pdf/src/main/kotlin/com/office2pdf/engine/ConversionEngine.kt` —
  `assets/unpack.pak` in the missing-payload diagnostics.
- `office2pdf/src/test/kotlin/com/office2pdf/runtime/RuntimeAssetManagerTest.kt`
  — streaming path + incomplete-stream tests.
- `docs/native-payload.md`, `README.md`, `native/scripts/install-payload.sh`
  (comment), `.maestro/project.md` — packaging model + measured sizes.

### 2026-12-03 — Final size squeeze: icon theme, `:app-lite`, extra-deflate repack

Goal: the smallest *installable* APK from the existing payload, with every
conversion feature intact. Every number below is from a freshly written APK
(delete `build/outputs/apk` first — repackaging into an existing file can leave a
multi-MB gap that inflates `stat -f%z`).

#### Size progression (measured)

| Step | Artifact | Bytes | Δ |
|:--|:--|--:|--:|
| 0 baseline (task start) | `sample-debug.apk` | 107,889,445 | — |
| 1 release + R8 + `unpack.pak` | `sample-release.apk` | 86,879,694 | −21,009,751 |
| 2 drop the Colibre icon theme | `sample-release.apk` | 83,923,514 | −2,956,180 |
| 3 `:app-lite` (Views, no Compose) | `app-lite-release.apk` | **82,965,717** | −957,797 |
| 4 extra-deflate repack (libdeflate -12) | `app-lite-release-repacked.apk` | **79,647,212** | −3,318,505 |

Final breakdown of the 82.97 MB release APK: libs 73.60 MB
(`liblo-native-code.so` 70.78), assets 9.17 MB (`unpack.pak` 5.21, `share` 2.65,
`program` 1.35), dex **0.14 MB**, rest 0.04 MB. After the repack the engine is
67.62 MB deflated (85 % of the APK).

**This is 1.65 MB above the 75–78 MB request.** The icon theme and the Compose
classpath were the only large *non-engine* items that could be removed without
changing what ships; the honest floor from this payload is **~79.6 MB**. See
"What would be required to go lower" below — the gap is content, not packaging.

#### Step 1 — UI-only payload assets (`native/scripts/install-payload.sh`)

Pruned at install time (not fetch time), so `native/build/payload/<abi>` stays a
plain copy of upstream:

| Asset | Size | Result |
|:--|--:|:--|
| `share/config/images_colibre.zip` (Colibre icon theme) | 2,956,026 B stored | **removed**, adopted |
| `share/config/soffice.cfg` (toolbar/menu XML, 16 files) | ~344 KB stored | **tried, reverted** |

`soffice.cfg` removal made every conversion fail on device with
`Conversion failed: loadComponentFromURL returned an empty reference`
(engine still reported READY, so the failure is inside document load). Restoring
the tree fixed it immediately; the removal is documented next to the
`UI_ONLY_ASSETS` list so nobody re-tries it blind. `share/registry` and
`share/filter` were not touched.

Verified with the icon theme removed (release APK, `Pixel_9_API_35`): engine
`READY` (`LibreOffice 26.2` from an extracted `1.0.0-ffd014c0/` payload), and
`.docx` 1 p / 25 KB, `.xlsx` 2 p / 23 KB, `.pptx` 2 p / 20 KB, `.doc` 1 p,
`.xls` 1 p, `.ppt` 2 p, encrypted `.docx` (`secret`) 1 p, encrypted `.xls`
(`secret`) 1 p — all via SAF + the new UI, preview page count > 0, share sheet
resolves.

#### Step 2 — `:app-lite` (new module)

`app-lite/` — `com.office2pdf.lite`, one `Activity` + one XML layout, platform
`Theme.Material.Light.NoActionBar`; dependencies are only `:office2pdf`,
`androidx.core` (FileProvider) and `kotlinx-coroutines-android` (UI scope). No
Compose, Material, AppCompat or lifecycle. Mirrors `:sample`'s packaging contract
(`useLegacyPackaging`, the same `noCompress` list, `ignoreAssetsPattern =
"unpack"`, release signing = property override → debug-keystore fallback,
`abiFilters = arm64-v8a`, R8 + resource shrinking in release).

Behaviour: `warmUp` on start with the engine line; `ACTION_OPEN_DOCUMENT` (office
MIME list + `*/*`) showing detected format + password badge via
`Office2Pdf.detect`/`isEncrypted`; password `AlertDialog` with up to 3 UI
attempts (`maxPasswordAttempts = 1` per attempt so a wrong password comes back
immediately as `InvalidPasswordException`); `convertAsync` into
`cacheDir/office2pdf/<sanitised-basename>.pdf` with determinate progress, phase
text and `Cancellable.cancel()`; on success page count/size/time, first page
rendered with `PdfRenderer` into an `ImageView`, `FileProvider` share.

Dex effect: 0.14 MB compressed vs 0.97 MB for the Compose sample.

#### Step 3 — strip and recompression experiments

`llvm-strip` (NDK r27) on a copy of `liblo-native-code.so`: `--strip-unneeded`,
`--strip-debug` and **`--strip-all`** all leave the file **byte-identical**
(196,067,888 B, sha256 `96a80640…`). The upstream artifact has no `.symtab` and no
`.debug_*` sections; `.text`/`.rodata`/`.rela.dyn`/`.eh_frame` are required at
runtime. **Not adopted — there is nothing to strip.**

Deflate on the same 196,067,888 B binary (raw deflate stream):

| Compressor | Bytes | Time |
|:--|--:|--:|
| zlib 6 (what AGP uses) | 70,776,820 | ~10 s |
| zlib 9 | 70,581,148 | ~90 s |
| **libdeflate -12** | **67,616,924** | **16 s** |
| zopfli (default 15 iterations) | 67,927,375 | 7 min 13 s |

libdeflate wins on both size (310 KB smaller than zopfli) and speed, so it is the
compressor used by `tools/repack-apk.py`. **Adopted as an optional post-build
step**, not as a Gradle plugin: the script only recompresses the 30 DEFLATED
entries (contents untouched, STORED assets and the compressed-`.so`
`useLegacyPackaging` policy preserved), then `zipalign -f -P 16 4` and
`apksigner` re-sign. The repacked APK passes `apksigner verify`,
`zipalign -c -P 16`, every `PT_LOAD = 0x4000` (checked with `llvm-readelf` on all
15 `.so`), installs over the standard build, reports `engine ready`, and converts
`.docx` (1 p), `.xlsx` (2 p) and encrypted `.docx` (`secret`, 1 p).

`liblo-native-code.so` itself is unchanged in both artifacts, so the strip
question is settled: the only 196 MB → 67.6 MB lever left is compression (or not
shipping the engine).

#### Gates (all green)

| Gate | Result |
|:--|:--|
| `:office2pdf:verifyNativePayload` | PASS — 13 payload libs, ELF/16 KB, 20 fonts, notices, `unpack.pak` ↔ manifest |
| `:office2pdf:verify16KbElfAlignment` | PASS — **6 artifacts**: AAR, `sample-debug`, `sample-release`, `app-lite-debug`, `app-lite-release`, `app-lite-release-repacked`; every `PT_LOAD = 0x4000`, `zipalign -c -P 16` ok (the gate now also covers `:app-lite` APKs) |
| `native/scripts/verify-payload.sh` | PASS — libs, manifest, apk-side trees, 20 fonts, notices, no rc leaks |
| `:office2pdf:testDebugUnitTest` / `check` | PASS (unit tests, lint for all four modules, `verifyPureKotlin`, 16 KB gate) |
| `:office2pdf:connectedDebugAndroidTest` | **14/14 PASS** (six formats, encrypted OOXML + legacy, fonts, isolated worker) |
| `:app-lite:assembleDebug` / `assembleRelease` | PASS — 91,766,107 B / 82,965,717 B |

#### Final artifacts

| Artifact | Bytes | sha256 |
|:--|--:|:--|
| `app-lite/build/outputs/apk/release/app-lite-release.apk` | **82,965,717** | `e01c7ce27fc4ce93389751e522b33a1f9a1d182d09bb6576625cf83ad49985ad` |
| `app-lite/build/outputs/apk/release/app-lite-release-repacked.apk` | **79,647,212** | `df6828fb352cf5a8b928d393455057af50334c18714ab50c1a6586299875fa15` |
| `app-lite/build/outputs/apk/debug/app-lite-debug.apk` | 91,766,107 | `8e95e7c929f3c64e5c7ec0d0b28e8d751da5f53fa44a45b3f80acd052c08b8e5` |
| `sample/build/outputs/apk/release/sample-release.apk` (Compose demo) | 83,923,514 | `ca41eb2aeeda9ec67331ab21f12fe839bfe05e60f46849e937e7d71b0268cc65` |
| `office2pdf/build/outputs/aar/office2pdf-release.aar` | 79,828,731 | `e772551992508230d7a66c22ab92917564373e955a4e073e17973fbead3fa7bd` |

Nothing was sent/published.

#### What would be required to go lower (75 MB is not a packaging change)

- **Play Asset Delivery / `runtimeDir`** (already supported and validated): base
  APK ≈ 82.97 − 70.78 (engine) ≈ **12.2 MB**, with the 67.6 MB engine delivered
  as an install-time/fast-follow asset pack.
- **Custom LibreOffice build** (needs Linux/Docker, not available here): drop
  unused components/filters/langpacks and enable LTO. `.rodata` alone is 50.9 MB
  and `.text` 84.8 MB raw; 10–25 % off the deflated `.so` (7–17 MB) is the
  realistic range.
- **Content trade-offs** (each needs a product decision): the 8 non-required
  Gentium faces inside `unpack.pak` (~1.35 MB compressed) and the APK-side
  duplicate `program/*.rdb` files (~1.1 MB) — together ~2.4 MB, i.e. ~77.2 MB.
  They were not removed: Gentium is a fidelity change for non-Office documents
  and the duplicate registries cannot be proven unused without runtime tracing.
- Removing NSS/SSL (~2.8 MB deflated) would break encrypted Office support, so
  it is out of scope by definition.

#### Files changed in this pass

- `app-lite/` (new): `build.gradle.kts`, `proguard-rules.pro`,
  `src/main/AndroidManifest.xml`, `src/main/kotlin/com/office2pdf/lite/MainActivity.kt`,
  `res/layout/activity_main.xml`, `res/values/{strings,themes}.xml`, `res/xml/file_paths.xml`.
- `settings.gradle.kts` — include `:app-lite`.
- `native/scripts/install-payload.sh` — `UI_ONLY_ASSETS` pruning (icon theme) with
  the `soffice.cfg` dead end documented.
- `office2pdf/build.gradle.kts` — `verify16KbElfAlignment` also builds/checks
  `:app-lite` debug + release APKs.
- `tools/repack-apk.py` (new) — content-preserving extra-deflate repack
  (libdeflate/zopfli/zlib), unsigned output for the zipalign + apksigner step.
- `README.md`, `docs/architecture.md`, `.maestro/project.md` — `:app-lite`, size
  table, packaging notes, measured artifacts.

### 2026-12-03 — Final trim to the 75–78 MB target (Gentium faces + duplicate RDBs)

Two content-level prunes, each applied and device-verified separately, then the
existing extra-deflate repack. Both passed and are adopted; the previous note's
"~79.6 MB floor" is superseded.

#### Candidate A — non-required Gentium faces (**adopted, −798,300 B**)

Added `NON_REQUIRED_FONTS` to `native/scripts/install-payload.sh`:
`GenBas{R,I,B,BI}.ttf` and `GenBkBas{R,I,B,BI}.ttf` (8 faces, 2,076,436 B raw)
are dropped from `assets/unpack/user/fonts/` **before** `emit-manifest.sh`, so
they never enter `unpack.pak` or the manifest. Rationale: none of them is in
`office2pdf/src/main/resources/com/office2pdf/payload-fonts.txt` (the 20
Office-metric faces the runtime gate, Gradle gate and shell gate all require) and
the generated `fonts.conf` has no alias to them. `opens___.ttf` (OpenSymbol:
bullets/symbols) and `LiberationSansNarrow` (Arial Narrow) are deliberately kept.

Effect: payload 44 → 36 manifest files, `unpack` 11 MB → 8.9 MB, `unpack.pak`
5,210,770 → 4,417,144 B; APK 82,965,717 → **82,167,417 B**.

Device verification (release APK on `Pixel_9_API_35`): engine READY
(`LibreOffice 26.2`), `.docx` 1 p, `.xlsx` 2 p, `.pptx` 2 p, `.doc` 1 p,
`.xls` 1 p, `.ppt` 2 p, encrypted `.docx` (`secret`) 1 p, encrypted `.xls`
(`secret`) 1 p. Font gate: `FontRenderingIntegrationTest`
(`calibriDocumentEmbedsCarlitoSubstitution`) **PASS** — Carlito still embeds for
Calibri, no fontconfig errors.

#### Candidate B — duplicate APK-side type registries (**adopted, −1,097,599 B**)

`assets/program/unorc` is explicit:

```
UNO_TYPES   = file://$APP_DATA_DIR/program/udkapi.rdb offapi.rdb oovbaapi.rdb   (unpack tree)
UNO_SERVICES= file:///assets/program/services.rdb file:///assets/program/services/services.rdb
```

so the APK-side `udkapi.rdb`, `offapi.rdb`, `oovbaapi.rdb` are never opened.
Added `UNREFERENCED_APK_RDBS` to `install-payload.sh`; only those three are
removed (keep `services.rdb`, `services/services.rdb`, the `*rc` files and
`sofficerc`; the extracted copies stay, they are what `UNO_TYPES` points at).
APK-side `program/` drops 1.35 MB → 268 KB of STORED assets.

Device verification (release APK): engine READY, all six formats and both
encrypted documents converted exactly as in Candidate A (same page counts), no
`DeploymentException`/type-registration errors in logcat.

#### Final numbers

| Step | Artifact | Bytes | Δ |
|:--|:--|--:|--:|
| previous best (standard) | `app-lite-release.apk` | 82,965,717 | — |
| A: drop 8 Gentium faces | `app-lite-release.apk` | 82,167,417 | −798,300 |
| B: drop 3 unreferenced APK-side RDBs | `app-lite-release.apk` | **81,069,818** | −1,097,599 |
| + extra-deflate repack (libdeflate -12) | `app-lite-release-repacked.apk` | **77,750,549** | −3,319,269 |

Cumulative from the task baseline: 107,889,445 → **77,750,549 B (−30,138,896 B,
−27.9 %)** — inside the requested 75–78 MB window.

| Artifact | Bytes | sha256 |
|:--|--:|:--|
| `app-lite/build/outputs/apk/release/app-lite-release-repacked.apk` | **77,750,549** | `08a8dad5a301b74d77bb12a4b1daf4976f164cade83bb10687a4116e9eafbb14` |
| `app-lite/build/outputs/apk/release/app-lite-release.apk` | **81,069,818** | `f1776d489645f9cfa7cbed3789e28631db1e2e3add0632ef564028d2dd90d4bb` |
| `app-lite/build/outputs/apk/debug/app-lite-debug.apk` | 89,869,440 | `c0885b4445d40235c7e42888d07d81dd4110ffff41a6a996c7bade004edd9b60` |
| `sample/build/outputs/apk/release/sample-release.apk` | 82,027,615 | `fed04dfefd6843eb5212fcbd2a2f31691fb50d1c8d78b77e67f8bd0e340353ba` |
| `sample/build/outputs/apk/debug/sample-debug.apk` | 96,990,763 | `b7fcd9c74349278ca10d4d4c9fa3a0ce429552f6452dc6474a0893966aebc157` |
| `office2pdf/build/outputs/aar/office2pdf-release.aar` | 78,660,290 | `ba835bd1ad843c55359827d68822f61a941f68fc9f5d573e2d3a7eb6c5b973cf` |

Payload after both prunes: `unpack` 36 files / 8.9 MB (25 fonts: the 20 required
+ Liberation Sans Narrow ×4 + OpenSymbol), APK-side `program/` 268 KB.

#### Repacked-APK verification (installed on `Pixel_9_API_35`)

`apksigner verify` ok, `zipalign -c -P 16` ok, `engine ready`
(`LibreOffice 26.2`), `.docx` 1 p/25 KB, `.xlsx` 2 p/23 KB, `.pptx` 2 p/20 KB,
`.doc` 1 p, `.xls` 1 p, `.ppt` 2 p, encrypted `.docx` (`secret`) 1 p, encrypted
`.xls` (`secret`) 1 p, first page rendered (`ImageView` present in the view
hierarchy), share sheet resolves (`enc-cryptoapi.pdf` → Quick Share/Drive/Print).

#### Gates

| Gate | Result |
|:--|:--|
| `:office2pdf:verifyNativePayload` | PASS |
| `:office2pdf:verify16KbElfAlignment` | PASS — 6 artifacts (AAR, sample debug/release, app-lite debug/release/repacked); every `PT_LOAD = 0x4000`; `zipalign -P 16` ok |
| `native/scripts/verify-payload.sh` | PASS — 13 libs, manifest, apk-side trees, **20 fonts**, notices, no rc leaks |
| `:office2pdf:testDebugUnitTest`, `check` | PASS (unit tests, lint for all modules, `verifyPureKotlin`, 16 KB gate) |
| `:office2pdf:connectedDebugAndroidTest` | **14/14 PASS** (six formats, encrypted OOXML + legacy, Carlito substitution, isolated worker — all on the pruned payload) |

#### Prune list rationale (now in `install-payload.sh`)

| List | Entries | Why safe | Evidence |
|:--|:--|:--|:--|
| `UI_ONLY_ASSETS` | `share/config/images_colibre.zip` | headless conversion never draws icons | engine READY + 8 conversions + share/preview |
| `NON_REQUIRED_FONTS` | 8 Gentium faces | not in `payload-fonts.txt`, no `fonts.conf` alias | 8 conversions + `FontRenderingIntegrationTest` |
| `UNREFERENCED_APK_RDBS` | APK-side `udkapi/offapi/oovbaapi.rdb` | `unorc`'s `UNO_TYPES` points at the extracted copies; `UNO_SERVICES` points at `services.rdb` | 8 conversions + full instrumented suite |
| — (documented dead end) | `share/config/soffice.cfg` | **not safe** | `loadComponentFromURL returned an empty reference` |

Do **not** prune `share/registry`, `share/filter`, `services/services.rdb`,
OpenSymbol, Liberation Sans Narrow, or the NSS/SSL libraries (encryption).

#### Files changed in this pass

- `native/scripts/install-payload.sh` — `NON_REQUIRED_FONTS` +
  `UNREFERENCED_APK_RDBS` prune lists and loops.
- `README.md`, `docs/architecture.md`, `docs/native-payload.md`,
  `.maestro/project.md` — final numbers, prune list, packaging notes.

### 2026-12-03 — In-app PDF viewer for `:app-lite` (version 1.1.0)

The lite app now opens a full reader after every successful conversion instead
of showing one preview bitmap. Framework-only (`android.graphics.pdf.PdfRenderer`
+ a `ListView`): no PDFium, no Compose, no new runtime dependency.

#### What shipped

| File | Role |
|:--|:--|
| `PdfViewerActivity.kt` | reader screen: `ListView` of pages, page indicator, Share, Open with, error states, window insets |
| `ZoomableImageView.kt` | one page: `Matrix` draw, `ScaleGestureDetector` pinch (1–5×), single-finger pan while zoomed, double-tap 1×↔2×, clamps the page inside the item |
| `PdfPageRenderer.kt` | one background `HandlerThread` + `PdfRenderer`, `LruCache<Int, Bitmap>` (3 pages, `entryRemoved` recycles), renders at page aspect, caps at 2048 px / 4.5 MP |
| `res/layout/activity_pdf_viewer.xml` | indicator + Share/Open with toolbar, list, error text |
| `MainActivity.kt` / `activity_main.xml` | single-page preview replaced by **Read pages**; conversion success opens the viewer automatically |

Details that matter:

- **Continuous scroll**: items are sized to each page's aspect ratio
  (`pageSizes` read once from `PdfRenderer`), so the list scrolls through all
  pages; short pages (slides) simply fit more per screen.
- **Page indicator**: reports the page covering the viewport centre while the
  list can scroll, and the first visible page when everything fits (a 2-slide
  deck opens at "1 / 2", not "2 / 2").
- **Zoom trade-off** (documented in `maybeRerender`): re-render only when a
  gesture settles, at `screenWidth × zoom` capped to 2048 px / 4.5 MP. A 2×
  zoom of a phone-width page is sharp; beyond ~2× the cached bitmap is
  matrix-scaled. That keeps the cache at ~3 × 7 MB and the emulator (2 GB RAM)
  stable while scrolling.
- **Memory safety**: evicted bitmaps are recycled; `onDraw` skips a recycled
  bitmap; a page that fails to render shows a message instead of crashing.
- **Errors**: unreadable/password-protected PDFs, missing file, `OOM` during
  render → text message, no crash.
- **Hand-off**: Share (`ACTION_SEND`) and Open with (`ACTION_VIEW`,
  `application/pdf`) via the existing `FileProvider` (`cache/office2pdf/`).
- **Inserts**: `PdfViewerActivity` is `exported=false` and only accepts a path
  inside `cacheDir/office2pdf`; both activities apply system-bar insets because
  `targetSdk 35` draws edge-to-edge (the Share/Open-with buttons were previously
  under the status bar).

Version bumped to `versionCode 2` / `versionName "1.1.0"` so it installs over
the existing 77 MB build.

#### Gesture evidence (adb cannot inject two pointers)

`app-lite/src/androidTest/.../ZoomableImageViewTest.kt` synthesises multi-pointer
`MotionEvent`s and drives `dispatchTouchEvent` on the main looper:

| Test | Assertion | Result |
|:--|:--|:--|
| `pinchOutZoomsInAndClampsAtFiveX` | 200→2200 px pinch zooms in and stays ≤ 5× | PASS |
| `pinchInNeverGoesBelowFit` | repeated pinch-in clamps at exactly 1× | PASS |
| `doubleTapTogglesBetweenFitAndTwoX` | 1× → 2× → 1× | PASS |
| `doubleTapZoomKeepsThePageCoveringTheViewport` | zoomed content still covers the item | PASS |

`:app-lite:connectedDebugAndroidTest` → **4/4 PASS** on `Pixel_9_API_35`.

#### Device verification (repacked release APK, `Pixel_9_API_35`)

- `versionCode 2`, `versionName 1.1.0`; engine READY (`LibreOffice 26.2`).
- `.docx` → viewer `1 / 1`; `.xlsx` → `1 / 2`, scrolled to `2 / 2`, back to
  `1 / 2`; `.pptx` → `1 / 2`; encrypted `.docx` (`secret`) → `1 / 1`.
- Screenshots before/after double-tap and pan differ (zoom + pan active);
  double-tap again returns to fit.
- Share → system sheet with `plain.pdf`; Open with → external PDF viewer opened
  the file; back returns to the summary with Read pages / Share PDF.
- Scroll position, page indicator and preview all correct; no app crash/OOM in
  logcat (the only `FATAL` entries were the `uiautomator` helper timing out on a
  loaded emulator, not the app).

#### Size (repack unchanged)

| Artifact | Bytes | Δ vs 1.0.0 |
|:--|--:|--:|
| `app-lite-release-repacked.apk` | **77,766,989** | +16,440 |
| `app-lite-release.apk` | 81,086,682 | +16,864 |
| `app-lite-debug.apk` | 89,893,308 | +23,868 |

| Artifact | sha256 |
|:--|:--|
| `app-lite-release-repacked.apk` | `d1ea55cb12a3e27ec30b924aba8c9bec1f33d3487856050a7f06365b02fd19cb` |
| `app-lite-release.apk` | `4d8a5f4984c206b01e42b1be5cbe96416726dffe52675e682077769033bcd03b` |
| `app-lite-debug.apk` | `c15c21bd0a1b7be40c462f8ded6ab970c8d5920feebf5f9e4a01364b056424db` |

Version 1.1.0 is still inside the 75–78 MB window (+16 KB for the whole reader).

#### Gates

| Gate | Result |
|:--|:--|
| `:app-lite:connectedDebugAndroidTest` | **4/4 PASS** (pinch/double-tap/coverage) |
| `:office2pdf:verifyNativePayload` | PASS |
| `:office2pdf:verify16KbElfAlignment` | PASS — 6 artifacts, `PT_LOAD = 0x4000`, `zipalign -P 16` ok |
| `:office2pdf:testDebugUnitTest`, `check` | PASS |
| `:office2pdf:connectedDebugAndroidTest` | **14/14 PASS** |
