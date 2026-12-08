# Test Report: Task 001 — LibreOfficeKit Office→PDF Android AAR & Compose sample

## Verdict

**PASS**

**Latest pass (2026-12-03) — final slim APK: PASS.** The repacked
`app-lite-release-repacked.apk` is byte-exact
(`77,750,549 B`, `sha256 08a8dad5…bb14`), verifies with `apksigner` (v2+v3),
targets `com.office2pdf.lite` / minSdk 24 / `arm64-v8a` only, is clean
(`zipalign -c -P 16` exit 0, all 15 `.so` `PT_LOAD = 0x4000`), contains no raw
`assets/unpack/` tree / Colibre theme / Gentium faces / APK-side
`udkapi|offapi|oovbaapi.rdb`, and installs, boots to **Engine ready ·
LibreOffice 26.2**, and converts a real `.docx` to a 1-page PDF through the UI.
All gates green (`verifyNativePayload`, `verify16KbElfAlignment`,
**80/80** JVM, **14/14** instrumented, `check`). See
**Final slim APK (77,750,549 B) — 2026-12-03** below.

**Previous pass (2026-12-03) — 16 KB ELF alignment + arm64-only APK: PASS.**
Independently re-run against the current artifacts: `verify16KbElfAlignment` and
`verifyNativePayload` are green; the debug APK is **arm64-v8a only**, every one of
its **16** `.so` files is AArch64 with **all** `PT_LOAD` segments at `0x4000`
(`liboffice2pdf_jni.so` is no longer `0x1000`); `zipalign -c -P 16 -v 4` exits 0;
the APK is byte-identical to the documented build
(`sha256 50f138b6…`, **107,889,445 B**); the metric-font pack is deduplicated
(20/20 required in `assets/unpack/user/fonts`, no `assets/unpack/fonts/`, manifest
`26.2.7.3`); and both suites pass (**78/78** JVM, **14/14** instrumented, 0 skipped).
The gate was also proven non-vacuous by injecting a synthetic `PT_LOAD=0x1000`
library, which it rejected. See **16 KB ELF alignment + arm64-only APK** below.

Review Cycle 1 re-verification is green. The three MAJOR findings and the
review-scoped MINORs that have a testable unit contract are covered by new,
targeted regression tests, and every gate was independently re-run on this
machine:

- **MAJOR #1 — generated `fonts.conf` in the manifest tree:** PASS.
  `<payload>/fonts.conf` is written outside the manifest; writing it after
  `prepare()` does not invalidate verification or trigger re-extraction
  (`payload source opens == 1 extraction`).
- **MAJOR #2 — double source consumption:** PASS. A one-shot `StreamSource`
  (opener throws on a second call) is materialised and probed from one shared
  copy; `opener` is invoked exactly once.
- **MAJOR #3 — concurrent cold `prepare()`:** PASS. 8 simultaneous cold
  `prepare()` calls extract exactly once (`source opens == files.size`) and all
  8 callers receive the same verified directory.
- **MINORs:** PASS. Manifest-verified `runtimeDir` is adopted **without**
  `.ready`; `FileUrls` round-trips non-ASCII UTF-8 paths; `BuildSmokeTest` sends
  the typed top-level FilterOptions; the async `ApiSurfaceJavaTest` now states
  and asserts the intended catch-all contract.

Full gates: JVM **78/78**, instrumented **14/14**, PDFBox **2/2 (0 skipped)**,
`check` + `verifyNativePayload` + release/debug builds + `publishToMavenLocal`
all successful.

**Final pass (Review Cycle 2): PASS.** The cycle-2 MAJOR (metric font pack never
installed by the scripts) is fixed and re-gated (`verify-payload.sh` → 20 fonts,
manifest `26.2.7.3`; `verifyNativePayload` green), and the two test-only MINORs
are now pinned by tests: the 8-way cold `prepare()` test uses one manager
instance per thread, and the instrumented font test asserts the generated
`<payload>/fonts.conf` plus the untouched manifest-verified `etc/fonts/fonts.conf`.
AC-19 is corrected to **PARTIAL** (see matrix) because encrypted `.pptx`/`.doc`/
`.ppt` are not exercised.

---

## Review Cycle 1 Verification

| Finding | Result | Evidence |
| :--- | :--- | :--- |
| **MAJOR #1** — `InProcessEngine.open()` wrote `fonts.conf` into the manifest-verified tree, forcing re-extraction | **PASS** | `RuntimeAssetManagerTest.the generated fonts conf outside the manifest does not invalidate reuse` — writes `<target>/fonts.conf` after `prepare()`, then asserts `source.opens` unchanged and the file is preserved |
| **MAJOR #2** — stream/URI sources consumed twice (probe + materialise) | **PASS** | `EngineOrchestrationTest.a one-shot StreamSource is consumed exactly once through convert` — opener throws on a 2nd call; asserts `opens == 1` and the run advances to payload resolution |
| **MAJOR #3** — `prepare()` raced on cold start | **PASS** | `RuntimeAssetManagerTest.eight concurrent cold prepares extract once and all observe the verified tree` — 8 threaded cold calls; asserts `source.opens == manifest.files.size`, all results equal `targetDir`, tree verifies |
| **MINOR** — `adopt()` required `.ready` that `native/` never emits | **PASS** | `RuntimeAssetManagerTest.a manifest verified runtimeDir without a ready marker is adopted` (no marker written) |
| **MINOR** — `FileUrls.decodePath` mangled non-ASCII paths | **PASS** | `FileUrlsTest.non-ASCII UTF-8 paths round-trip through fileUrl and pathOf`; `reserved characters and a directory trailing slash are preserved` |
| **NIT** — `BuildSmokeTest` used obsolete `{"FilterData":…}` wrapper | **PASS** | `BuildSmokeTest` now sends `{"UseTaggedPDF":{"type":"boolean","value":"true"}}` |
| **MINOR** — `ApiSurfaceJavaTest` async test asserted only the catch-all while claiming a typed failure | **PASS** | Renamed to `asyncConversionReportsFailuresThroughTheTypedCallback`; asserts `Office2PdfException`, a non-null underlying cause, and the documented wrapper message |

### Note on MAJOR #2 scope

The JVM unit harness has no LibreOffice payload/native engine, so a full
PDF-producing conversion cannot complete there. The test proves the regression
precisely: the stream is opened **once**, probing succeeds from that single copy,
and the run then fails only at payload provisioning (`EngineNotInstalledException`).
With the pre-fix double-read the opener's "opened twice" exception is thrown
before payload resolution and the test fails. End-to-end stream conversion is
covered on device by the instrumented suite.

## Review Cycle 2 Verification (final pass)

Focused re-verification of the Cycle-2 review findings and the two test-only
MINORs, independently re-run on this machine.

| Finding | Result | Evidence |
| :--- | :--- | :--- |
| **MAJOR** — `install-payload.sh` never installed `fetch-fonts.sh`'s pack, so a clean-checkout payload shipped no fonts | **PASS** | `install-payload.sh:63-64` excludes the shared `fonts` directory from ABI auto-detection and `:106-112` copies `$PAYLOAD_ROOT/fonts` into the unpack tree **before** `emit-manifest.sh`. `native/scripts/verify-payload.sh` → `ok metric font pack (20 files)`; manifest version `26.2.7.3`; `:office2pdf:verifyNativePayload` green with the same shared list |
| **MINOR** — 8-way cold-`prepare()` test could not detect a per-instance lock | **PASS** | `RuntimeAssetManagerTest` now gives each thread its own `RuntimeAssetManager` instance over one base dir; 8/8 green, extraction count still `== manifest.files.size`, which only holds under the process-wide per-`baseDir` lock |
| **MINOR** — no automated assertion for `<payload>/fonts.conf` | **PASS** | `FontRenderingIntegrationTest` asserts after conversion that `<payload>/fonts.conf` is a non-empty file and that `etc/fonts/fonts.conf`'s SHA-256 still equals its `manifest.json` entry |
| **MINOR** — `emit-manifest.sh` could manifest-verify a BYO root `fonts.conf` | **PASS** | `emit-manifest.sh:44-50` skips `fonts.conf` alongside `lib/*` and the manifest itself |
| **MINOR** — `verify-payload.sh` silently degraded without the shared font list | **PASS** | `verify-payload.sh:51-55` calls `fail "missing $FONT_LIST"`; the run reports the counted `ok metric font pack (20 files)` line |
| **MINOR** — AC-19 recorded PASS while encrypted `.pptx`/`.doc`/`.ppt` were not exercised | **PASS (documented)** | AC-19 is now **PARTIAL** in the matrix below with the exact encrypted coverage and the POI limitation |

Commands for this pass:

- `native/scripts/verify-payload.sh` → **PASS** (arm64-v8a libs, manifest, APK-side
  `program/`+`share/`, 20 fonts, notices, no rc leaks); manifest version `26.2.7.3`.
- `./gradlew :office2pdf:testDebugUnitTest --tests "com.office2pdf.runtime.RuntimeAssetManagerTest" --rerun-tasks`
  → **PASS** 8/8, 0 skipped.
- `./gradlew :office2pdf:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.office2pdf.fonts.FontRenderingIntegrationTest`
  → **PASS** 1/1 on `Pixel_9_API_35`, 0 skipped (not an `assumeTrue` skip).
- `./gradlew :office2pdf:verifyNativePayload check` → **BUILD SUCCESSFUL**
  (debug and release unit tests **78/78**, lint, `verifyPureKotlin`, payload gate).

Limitation: the full clean-checkout `fetch-payload → fetch-fonts →
install-payload` sequence was not re-run in this pass (the ~90 MB fetch and
rebuild); the install path was verified by direct script inspection against the
installed tree plus the two payload gates.

---

## Acceptance Criteria Matrix

| ID | Criterion | Result | Evidence (Review Cycle 1 unless noted) |
| :--- | :--- | :--- | :--- |
| **AC-1** | Release build + AAR contents | **PASS** | `:office2pdf:assembleRelease` + `:sample:assembleDebug/Release` BUILD SUCCESSFUL this cycle; AAR contents unchanged (see Cycle 2 row) |
| **AC-2** | No link-time LibreOffice symbols; runtime `dlopen` | **PASS** | Cycle 2 evidence still applies (bridge sources unchanged); `HostJniMockLokTest` green this cycle |
| **AC-3** | Host JNI full conversion, call order, version, close | **PASS** | `HostJniMockLokTest` 8/8 |
| **AC-4** | Password matrix, bounded provider wait | **PASS** | `PasswordFlowTest` 4/4; `HostJniMockLokTest` password cases |
| **AC-5** | FilterData exact JSON with all required keys | **PASS** | `PdfExportFilterDataTest` 9/9 |
| **AC-6** | `SelectPdfVersion` mapping; PDF/A×encryption rejected | **PASS** | `PdfExportFilterDataTest` 9/9 |
| **AC-7** | Monotonic progress → 100 | **PASS** | `EngineOrchestrationTest` `ProgressTracker`; device `MockLokInstrumentedTest.progressAndErrorCodes` |
| **AC-8** | Native error text preserved; null+empty → Corrupted | **PASS** | `HostJniMockLokTest` error/unsupported; `EngineOrchestrationTest` mapping table |
| **AC-9** | Six formats + encrypted wrapper + garbage, name-independent | **PASS** | `FormatDetectorTest` |
| **AC-10** | Encryption matrix, no native load, fast | **PASS** | `EncryptionProbeTest` |
| **AC-11** | fonts.conf dirs + 5 strong-binding aliases, valid XML | **PASS** | `FontConfigGeneratorTest`; device `calibriDocumentEmbedsCarlitoSubstitution` passes |
| **AC-12** | Extract/`.ready`/reuse/version-bump/corruption/runtimeDir | **PASS** | `RuntimeAssetManagerTest` **8/8**: first-extract, reuse, non-manifest `fonts.conf` reuse, version-bump prune, corruption re-extract, interrupted extraction, **no-`.ready` `runtimeDir` adopt**, **8-way concurrent cold prepare with one manager instance per thread** |
| **AC-13** | engineStatus states + actionable missing-payload error | **PARTIAL** | `READY` proven on device; `PAYLOAD_MISSING`/`ABI_UNSUPPORTED` covered by unit tests; other states not forced this cycle (unchanged, non-blocking) |
| **AC-14** | 8 concurrent conversions serialize (max 1) | **PASS** | `SerializationTest` (native max concurrency 1) + new concurrent `prepare()` test |
| **AC-15** | Crash kills only worker; host survives; next conversion succeeds | **PARTIAL** | `IsolatedWorkerTest.z_workerDeath…` passes; a genuine mock `crash.*` abort remains unreachable through the worker (pre-existing) |
| **AC-16** | Hard timeout within `timeout + 2 s`, worker gone | **PASS** | `IsolatedWorkerTest.c_hardTimeout…` |
| **AC-17** | Cancel < 1 s (isolated), no partial sink (in-process) | **PASS** | `IsolatedWorkerTest.b_cancel…` + token-boundary test |
| **AC-18** | All sources/sinks, maxInputBytes, non-ASCII paths | **PARTIAL** | File/ByteArray/Stream + `maxInputBytes` unit-tested; **non-ASCII `file://` round-trip now unit-tested (`FileUrlsTest`)**, but `content://` and non-ASCII remain un-exercised end-to-end |
| **AC-19** | Six formats + encrypted variants | **PARTIAL** | Device **14/14** covers all six plain formats plus encrypted OOXML (`.docx` agile, `.xlsx` standard) and encrypted legacy `.xls` (128-bit CryptoAPI). Encrypted `.pptx`/`.doc`/`.ppt` are **not** exercised — POI cannot write those encrypted variants (build-notes deviation 6); their probe-level handling is covered by `MiniContainers` |
| **AC-20** | Encrypted PDF validated with PDFBox | **PASS** | Fresh device export: `encrypted.pdf` 24,808 B sha256 `b9ab2c5e…`, twin 24,571 B `3ac5b2e6…`; `EncryptedPdfPdfBoxTest` **2/2, 0 skipped** |
| **AC-21** | Java interop | **PASS** | `ApiSurfaceJavaTest` 4/4 (async error test clarified) |
| **AC-22** | consumer-rules in AAR + R8 seeds | **PASS** | `:sample:assembleRelease` (minified) green |
| **AC-23** | `publishToMavenLocal` AAR+sources+POM | **PASS** | `:office2pdf:publishToMavenLocal` BUILD SUCCESSFUL this cycle |
| **AC-24** | `verifyNativePayload` positive/negative | **PARTIAL** | Positive gate re-ran green; negative cases not re-run (unchanged) |
| **AC-25** | `native/` scripts reproduce payload; Docker configure | **PARTIAL** | Cycle-2 font-pack fix inspected in `install-payload.sh`/`fetch-fonts.sh`/`emit-manifest.sh`, and the installed tree passes `verify-payload.sh` (20 fonts, version `26.2.7.3`) + `verifyNativePayload`. A full clean-checkout `fetch → fetch-fonts → install` re-run was not repeated in this pass; Docker configure not re-run |
| **AC-26** | Sample manual walkthrough | **NOT RE-VERIFIED** | `:sample:assembleDebug/Release` green; interactive walkthrough not automated |
| **AC-27** | README + docs coverage | **NOT RE-VERIFIED** | Docs MINOR updates made by builder; not content-audited this cycle |

---

## Commands Executed

All run from `projects/office2pdf-android` with
`JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home`.

| Command | Result |
| :--- | :--- |
| `./gradlew :office2pdf:cleanTest :office2pdf:testDebugUnitTest --tests "*RuntimeAssetManagerTest*" --tests "*EngineOrchestrationTest*" --tests "*FileUrlsTest*" --tests "*BuildSmokeTest*" --tests "*ApiSurfaceJavaTest*" --rerun-tasks` | **PASS** — 33/33 targeted tests, 0 failures (RuntimeAssetManagerTest 8, EngineOrchestrationTest 17, FileUrlsTest 2, BuildSmokeTest 2, ApiSurfaceJavaTest 4) |
| `./gradlew :office2pdf:cleanTest :office2pdf:testDebugUnitTest --rerun-tasks` | **PASS** — **78 tests, 78 passed, 0 failures, 0 errors, 0 skipped** |
| `./gradlew :office2pdf:connectedDebugAndroidTest` | **PASS** — **14/14** on `Pixel_9_API_35` (AVD 15), 0 failures/skips |
| `adb install -r -t …/office2pdf-debug-androidTest.apk` + `am instrument … RealPayloadIntegrationTest#exportsEncryptedPdfArtifactForPdfBoxValidation` | **PASS** — 1/1; regenerated `files/ac20/{encrypted,plain-twin}.pdf` |
| `adb exec-out run-as com.office2pdf.test cat files/ac20/…` | **PASS** — pulled `encrypted.pdf` 24,808 B (`b9ab2c5e…`) and `plain-twin.pdf` 24,571 B (`3ac5b2e6…`) |
| `./gradlew :office2pdf:cleanTest :office2pdf:testDebugUnitTest --tests "com.office2pdf.pdf.EncryptedPdfPdfBoxTest" --rerun-tasks` | **PASS** — **2/2, 0 skipped** against the fresh device artifacts |
| `./gradlew check :office2pdf:verifyNativePayload :office2pdf:assembleRelease :sample:assembleDebug :sample:assembleRelease :office2pdf:publishToMavenLocal` | **BUILD SUCCESSFUL** — `check`, lint, `verifyPureKotlin`, `verifyNativePayload`, release builds, `publishToMavenLocal` |
| `adb uninstall com.office2pdf.test` | Cleanup — test APK removed; only `com.office2pdf.sample` remains |

### Review Cycle 2 (final pass)

| Command | Result |
| :--- | :--- |
| `native/scripts/verify-payload.sh` | **PASS** — arm64-v8a libraries, manifest, APK-side `program/`+`share/`, **metric font pack (20 files)**, notices, no rc leaks; manifest version `26.2.7.3` |
| `./gradlew :office2pdf:testDebugUnitTest --tests "com.office2pdf.runtime.RuntimeAssetManagerTest" --rerun-tasks` | **PASS** — 8/8, 0 failures, 0 skipped |
| `./gradlew :office2pdf:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.office2pdf.fonts.FontRenderingIntegrationTest` | **PASS** — 1/1 on `Pixel_9_API_35` (AVD 15), 0 failures, 0 skipped |
| `./gradlew :office2pdf:verifyNativePayload check` | **BUILD SUCCESSFUL** — payload gate, lint, `verifyPureKotlin`; debug **78/78**, release **78/78**, 0 failures/skips |

### Test counts

- **JVM:** 78 tests — **78 passed, 0 failed, 0 skipped**.
- **Instrumented (`Pixel_9_API_35`, arm64-v8a, payload 26.2.7.3):** 14 tests —
  **14 passed, 0 failed, 0 skipped** (incl. `FontRenderingIntegrationTest#calibriDocumentEmbedsCarlitoSubstitution`).
  Review Cycle 2 re-ran that spec alone: **1/1**, 0 skipped, with the new
  `fonts.conf` assertions.
- **AC-20 PDFBox:** 2 tests — **2 passed, 0 skipped** (real device output).

---

## Tests Added / Updated

- `office2pdf/src/test/kotlin/com/office2pdf/runtime/RuntimeAssetManagerTest.kt`
  - **Added** `the generated fonts conf outside the manifest does not invalidate reuse` (MAJOR #1).
  - **Added** `eight concurrent cold prepares extract once and all observe the verified tree` (MAJOR #3).
  - **Updated** the runtimeDir test to adopt a manifest-verified tree **without** `.ready` (MINOR).
- `office2pdf/src/test/kotlin/com/office2pdf/engine/EngineOrchestrationTest.kt`
  - **Added** `a one-shot StreamSource is consumed exactly once through convert` (MAJOR #2).
- `office2pdf/src/test/kotlin/com/office2pdf/internal/FileUrlsTest.kt`
  - **New** — non-ASCII UTF-8 `file://` round-trip and reserved-char/directory-slash round-trip (MINOR).
- `office2pdf/src/test/kotlin/com/office2pdf/BuildSmokeTest.kt`
  - **Updated** line 83 to the typed top-level `{"UseTaggedPDF":{"type":"boolean","value":"true"}}` FilterOptions shape (NIT).
- `office2pdf/src/test/java/com/office2pdf/api/ApiSurfaceJavaTest.java`
  - **Updated** the async-error test: renamed to state the real contract, asserts
    `Office2PdfException` + non-null cause + documented wrapper message (MINOR).
- `office2pdf/src/test/kotlin/com/office2pdf/runtime/RuntimeAssetManagerTest.kt`
  - **Updated (Cycle 2)** the 8-way concurrent cold `prepare()` test to create a
    separate `RuntimeAssetManager(base, …)` per thread, so it fails under an
    instance-level lock and pins the process-wide per-`baseDir` lock
    (`ConversionEngine.managerFor()` creates one manager per conversion).
- `office2pdf/src/androidTest/kotlin/com/office2pdf/fonts/FontRenderingIntegrationTest.kt`
  - **Updated (Cycle 2)** after `convert()`, assert `<payload>/fonts.conf` is a
    non-empty file and `etc/fonts/fonts.conf`'s SHA-256 equals its
    `manifest.json` entry (the manifest-verified template is untouched).

No production code was modified.

---

## Failures & Bugs Found

**None.** All Review Cycle 1 and Review Cycle 2 MAJOR findings are resolved and
independently confirmed; the MINOR/NIT items with a unit-testable contract pass.
The only Cycle-2 caveat is that the full clean-checkout payload re-fetch was not
repeated in this pass (AC-25), no defect was observed.

### Residual observations (non-blocking, unchanged)

1. **AC-15 mock `crash.*` through the isolated worker is still unreachable** —
   `IsolatedWorkerTest` proves the binder-death contract via `SIGKILL` instead.
2. **AC-18 `content://` and non-ASCII conversions** remain unit-tested only, not
   end-to-end (non-ASCII `file://` encoding is now covered).
3. **AC-19** is PARTIAL: encrypted `.pptx`/`.doc`/`.ppt` cannot be produced by
   POI (build-notes deviation 6); probe-level coverage only.
4. **AC-25/26/27** (full from-scratch payload rebuild, interactive sample
   walkthrough, docs content audit) were not fully re-run in this pass.
5. **MAJOR #2 full PDF on JVM** is not possible without the payload/native engine;
   the regression is verified at the single-consumption boundary (see note above).

---

## 16 KB ELF alignment + arm64-only APK (2026-12-03)

Independent verification of the fix for the user's Fold8 Ultra install failure
(**"ELF alignment check failed"**). All commands run from
`projects/office2pdf-android` with
`JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home`;
`llvm-readelf` = NDK `27.0.12077973`, `zipalign` = build-tools `35.0.0`.
No production code was modified.

### Verdict for this change: **PASS**

| Check | Result | Evidence |
| :--- | :--- | :--- |
| `./gradlew :office2pdf:verify16KbElfAlignment` | **PASS** | `BUILD SUCCESSFUL`; 15 `.so` in `office2pdf-release.aar`, 16 per APK, plus `zipalign -P 16 ok` for both APKs |
| `./gradlew :office2pdf:verifyNativePayload` | **PASS** | `BUILD SUCCESSFUL` (task executed, not `UP-TO-DATE`) |
| APK ABIs | **PASS** | `lib/` contains **only** `arm64-v8a`; no `armeabi-v7a`, `x86`, `x86_64` |
| Every `.so` `PT_LOAD == 0x4000` | **PASS** | 16/16 libraries, see table below |
| `zipalign -c -P 16 -v 4 sample-debug.apk` | **PASS** | exit **0**, `Verification succesful`, 16 `lib/arm64-v8a/` entries |
| APK sha256 / size | **PASS** | `50f138b671368b09b856b58d89d973b726fc5d7a57d1f0f9d69798b2fbab25cb` / `107,889,445 B` — exact match |
| Font dedupe | **PASS** | 20/20 required TTFs in `assets/unpack/user/fonts` (33 total from upstream payload); **no** `assets/unpack/fonts/` directory; no `fonts/` entries in the manifest |
| Manifest version | **PASS** | `assets/unpack/manifest.json` `"version": "26.2.7.3"`, 44 files |
| Gate non-vacuity (negative test) | **PASS** | Synthetic `libbad.so` (`PT_LOAD=0x1000`) injected as `zzz-tester-bad.aar` → gate **FAILED** with the expected message; artifact removed and gate re-run green |
| Unit tests | **PASS** | **78/78**, 0 failures/errors/skipped |
| Instrumented tests (`Pixel_9_API_35`) | **PASS** | **14/14**, 0 failures/skips, incl. `FontRenderingIntegrationTest#calibriDocumentEmbedsCarlitoSubstitution` |

### Per-library `PT_LOAD` alignments — `sample-debug.apk`

Extracted `lib/` (only `arm64-v8a`) and read with
`llvm-readelf -lW`; column is `vaddr/p_align` for each `LOAD` row.

| Library | `e_machine` | `PT_LOAD` (addr/align) | Verdict |
| :--- | :--- | :--- | :--- |
| `liboffice2pdf_jni.so` | AArch64 | `0x0/0x4000`, `0x16410/0x4000`, `0x169b8/0x4000` | PASS |
| `libc++_shared.so` | AArch64 | `0x0/0x4000`, `0x9acb0/0x4000`, `0x1312f0/0x4000`, `0x13ae40/0x4000` | PASS |
| `liblo-native-code.so` | AArch64 | `0x0/0x4000`, `0xb0f7470/0x4000`, `0xbabcac8/0x4000` | PASS |
| `libandroidx.graphics.path.so` | AArch64 | `0x0/0x4000`, `0x1c40/0x4000`, `0x1fd0/0x4000` | PASS |
| `libfreebl3.so` | AArch64 | `0x0/0x4000`, `0x147450/0x4000`, `0x148bd0/0x4000` | PASS |
| `libnspr4.so` | AArch64 | `0x0/0x4000`, `0x56eb0/0x4000`, `0x580e8/0x4000` | PASS |
| `libnss3.so` | AArch64 | `0x0/0x4000`, `0x18d8e0/0x4000`, `0x1948f8/0x4000` | PASS |
| `libnssckbi.so` | AArch64 | `0x0/0x4000`, `0x7a700/0x4000`, `0x8caa8/0x4000` | PASS |
| `libnssdbm3.so` | AArch64 | `0x0/0x4000`, `0x2f9f0/0x4000`, `0x30498/0x4000` | PASS |
| `libnssutil3.so` | AArch64 | `0x0/0x4000`, `0x3a680/0x4000`, `0x41380/0x4000` | PASS |
| `libplc4.so` | AArch64 | `0x0/0x4000`, `0x5010/0x4000`, `0x52d8/0x4000` | PASS |
| `libplds4.so` | AArch64 | `0x0/0x4000`, `0x2f50/0x4000`, `0x3198/0x4000` | PASS |
| `libsmime3.so` | AArch64 | `0x0/0x4000`, `0x38450/0x4000`, `0x3b2f0/0x4000` | PASS |
| `libsoftokn3.so` | AArch64 | `0x0/0x4000`, `0x73cb0/0x4000`, `0x74eb0/0x4000` | PASS |
| `libsqlite3.so` | AArch64 | `0x0/0x4000`, `0x131240/0x4000`, `0x133b28/0x4000` | PASS |
| `libssl3.so` | AArch64 | `0x0/0x4000`, `0xa7090/0x4000`, `0xab3b0/0x4000` | PASS |

The published AAR reports the same per-library alignments for its 15 `.so`
(`jni/arm64-v8a/`), including `liboffice2pdf_jni.so` `[0x4000, 0x4000, 0x4000]`.

### Why the ELF header check is the authoritative one

The APK ships **compressed** `.so` entries (`Defl:N` in `unzip -lv`) with
`android:extractNativeLibs="true"` (`useLegacyPackaging = true`). `zipalign`
only validates *uncompressed* entry offsets, so it passed even before the fix and
cannot prove 16 KB compatibility. The device extracts the libraries and the ELF
`PT_LOAD.p_align` is what the platform's alignment check reads; all 16 are
`0x4000`.

Source of the fix confirmed by inspection: `office2pdf/src/main/cpp/CMakeLists.txt`
(`if(ANDROID)` → `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`),
`native-mock/src/main/cpp/CMakeLists.txt` (same), both `build.gradle.kts` files
pass `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, and
`sample/build.gradle.kts` sets `ndk { abiFilters += listOf("arm64-v8a") }`.
The gate enumerates every `.so` in each archive (`ZipFile.entries`), fails on
zero `PT_LOAD` segments and on unreadable ELF, and is forced to run every time
(`outputs.upToDateWhen { false }`).

### Commands executed (this pass)

| Command | Result |
| :--- | :--- |
| `./gradlew :office2pdf:verify16KbElfAlignment :office2pdf:verifyNativePayload` | **BUILD SUCCESSFUL**; gate printed all `.so` checks; `zipalign -P 16 ok` for `sample-debug.apk` and `sample-release-unsigned.apk` |
| `shasum -a 256` + `stat` on `sample/build/outputs/apk/debug/sample-debug.apk` | `50f138b6…25cb`, `107889445 bytes` — exact match |
| `unzip -q sample-debug.apk` + `find lib` | `lib/arm64-v8a` only; 16 `.so` |
| `llvm-readelf -h/-lW` on each `.so` | all `AArch64`; every `LOAD` `align 0x4000` |
| `zipalign -c -P 16 -v 4 sample-debug.apk` | exit **0**, `Verification succesful` |
| `unzip -lv` + `aapt2 dump xmltree` | `.so` entries `Defl:N`; `extractNativeLibs="true"` |
| Font/manifest inspection of `assets/unpack` | 20/20 required TTFs present, no `fonts/` dir, manifest `26.2.7.3` |
| Negative test: synthetic `libbad.so` (`0x1000`) as `zzz-tester-bad.aar` | gate **FAILED**: `zzz-tester-bad.aar!lib/arm64-v8a/libbad.so: PT_LOAD p_align=0x1000, 0x1000, 0x1000 < 0x4000`; artifact removed, gate re-run **PASS** |
| `./gradlew :office2pdf:testDebugUnitTest --rerun-tasks` | **78/78**, 0 failures/errors/skipped |
| `./gradlew :office2pdf:connectedDebugAndroidTest` | **14/14** on `Pixel_9_API_35` (AVD 15), 0 failures/skips |

### Tests added / updated

**None.** This change is build configuration and packaging only (linker flags,
ABI filter, font-pack install path) with no new Kotlin/runtime behaviour to unit
test. It is covered by the new `verify16KbElfAlignment` gate — exercised both
positively (real AAR/APKs green) and negatively (synthetic 4 KB library rejected)
— plus `verifyNativePayload`, the two existing suites, and artifact inspection
above. Adding a duplicate JVM test would not exercise ELF packaging and would
violate the lean-tests scope.

### Caveats (non-blocking)

1. The `Pixel_9_API_35` emulator reports `getconf PAGESIZE = 4096`, so a successful
   install there does not reproduce the Fold8 Ultra's 16 KB page-size install
   check. The ELF `PT_LOAD` evidence is the authoritative verification; all 16
   libraries are `0x4000`.
2. The pre-fix APK no longer exists in the workspace, so the original failure was
   not re-produced; instead the gate's failure on a synthetic `0x1000` library
   proves the check is non-vacuous.
3. The user's expectation of "the 20 required TTF families" is met exactly; the
   payload additionally ships 13 unrelated OFL fonts (GenBas*, GenBkBas*,
   `opens___.ttf`), which is expected upstream payload content, not duplication.

---

## Appendix — Earlier cycles

### Cycle 2 (prior PASS)

| Bug | Cycle-1 symptom | Cycle-2 confirmation |
| :--- | :--- | :--- |
| 1 | `{"FilterData":…bare scalars…}` silently ignored → unencrypted PDF | `PdfExportFilterDataTest` 9/9; device PDF `/Encrypt` + `/P -1340` |
| 2 | `RestrictPermissions` never sent → `/P` allow-all | PDFBox: print allowed, copy/modify/annotate/form denied |
| 3 | 40-bit POI CryptoAPI `.xls` rejected by LO's 128-bit derivation | `encryptedLegacyXlsConvertsWithTheCorrectPassword` passes |
| 4 | `buildHostJni` had no inputs → stale bridge `UP-TO-DATE` | Content edit reruns the task; unchanged tree `UP-TO-DATE` |

---

## Final slim APK (77,750,549 B) — 2026-12-03

Independent verification of the final size-reduced, repacked artifact.

### Verdict for this artifact: **PASS**

- Artifact: `app-lite/build/outputs/apk/release/app-lite-release-repacked.apk`
- Measured: **77,750,549 B**, `sha256 08a8dad5a301b74d77bb12a4b1daf4976f164cade83bb10687a4116e9eafbb14`
  — **exact match** to the expected size and hash (hash re-checked at the end of
  the pass, after the Gradle gates, and unchanged).
- No production code was modified; no new tests were added (this is a packaging
  change already covered by the existing gates and both suites — see below).

### Checks

| # | Check | Result | Evidence |
| :--- | :--- | :--- | :--- |
| 1 | Size + sha256 | **PASS** | `stat -f%z` = `77750549`; `shasum -a 256` = `08a8dad5…bb14` |
| 1 | `apksigner verify --print-certs` | **PASS** | exit 0, `Verifies`; v2 **true**, v3 **true**, v1 false (expected); 1 signer `CN=Android Debug`, cert SHA-256 `dd4263c85f791d28ef35fbefbd1c3738b23f253f7239a0e250ba884e88330747` (documented debug-keystore fallback) |
| 1 | `aapt2 dump badging` | **PASS** | `package: com.office2pdf.lite`, versionCode 1 / 1.0.0, `minSdkVersion:'24'`, `targetSdkVersion:'35'`, compileSdk 35, launchable `com.office2pdf.lite.MainActivity`, `native-code: 'arm64-v8a'` |
| 2 | Only `lib/arm64-v8a/` | **PASS** | `lib/` ABI dirs = `{lib/arm64-v8a}` only; 15 `.so` |
| 2 | No raw `assets/unpack/` tree | **PASS** | only `assets/unpack.pak` (4,447,420 B) + `assets/unpack-manifest.json` (5,178 B); zero `assets/unpack/…` entries |
| 2 | No `images_colibre.zip` | **PASS** | absent from APK **and** from inside `unpack.pak` |
| 2 | No `GenBas*` / `GenBkBas*` | **PASS** | absent from APK **and** from inside `unpack.pak` |
| 2 | APK-side `program/` has no `udkapi/offapi/oovbaapi.rdb` | **PASS** | APK `assets/program/` = `bootstraprc, fundamentalrc, services.rdb, services/services.rdb, sofficerc, unorc, versionrc` |
| 2 | `services.rdb` + `services/services.rdb` still present | **PASS** | both present APK-side at `assets/program/…` (and inside the pak) |
| 2 | Extracted tree still complete | **PASS** | `unpack.pak` = 43 entries / 9,206,119 B: all 4 `program/*.rdb` incl. `udkapi/offapi/oovbaapi`, 25 fonts (20 required + LiberationSansNarrow×4 + `opens___.ttf`); manifest `26.2.7.3`, 36 files |
| 3 | `zipalign -c -P 16 -v 4` | **PASS** | exit **0**, `Verification succesful`, 15 `lib/arm64-v8a` entries |
| 3 | Every `.so` `PT_LOAD Align == 0x4000` | **PASS** | 15/15 libraries, table below (`llvm-readelf -lW`, NDK 27.0.12077973) |
| 4 | `verify16KbElfAlignment` | **PASS** | `BUILD SUCCESSFUL`; gate covers **6** artifacts (AAR, sample debug/release, app-lite debug/release/**repacked**), 92 `PT_LOAD` rows all `0x4000`, `zipalign -P 16 ok` |
| 4 | `verifyNativePayload` | **PASS** | task executed (not `UP-TO-DATE`) |
| 4 | `testDebugUnitTest` | **PASS** | forced rerun (`cleanTest … --rerun-tasks`): **80/80**, 0 failures/errors/skipped |
| 4 | `connectedDebugAndroidTest` | **PASS** | fresh run on `Pixel_9_API_35` (AVD 15): **14/14**, 0 failures/skips |
| 4 | `check` | **PASS** | `BUILD SUCCESSFUL` — lint (library/sample/native-mock/app-lite), `verifyPureKotlin`, payload + 16 KB gates |
| 5 | `adb install -r` | **PASS** | `Performing Incremental Install … Success` (exit 0) |
| 5 | Cold launch, no crash | **PASS** | `pm clear` then cold start `LaunchState: COLD`, 6,882 ms; process alive; no `FATAL EXCEPTION`/`ANR in com.office2pdf.lite` |
| 5 | Engine status READY | **PASS** | UI `Engine ready · LibreOffice 26.2`; logcat `LibreOfficeKit opened: { "ProductName": "LibreOffice", "ProductVersion": "26.2", "ProductExtension": ".7.3", "BuildId": "08dfbf04dcac895fc3a8d30dbf5a00de1b9dda5e" }`; payload extracted from `unpack.pak` after a fresh `pm clear` |
| 5 | UI `.docx` conversion | **PASS** | SAF → `plain.docx · DOCX` → convert → `1 page(s) · 25 KB · 20692 ms` + `SHARE PDF`; `PdfRenderer` preview shows the fixture page (heading, table, image block, footer) |
| 6 | Uninstall | **PASS** | `adb uninstall com.office2pdf.lite` → `Success`; `com.office2pdf.test` was already removed by Gradle after instrumentation (`uninstall` → `DELETE_FAILED_INTERNAL_ERROR` because absent; `pm list packages` shows no `office2pdf.test`); only the pre-existing `com.office2pdf.sample` remains, untouched |

### Per-library `PT_LOAD` alignment — `app-lite-release-repacked.apk`

| Library | `e_machine` | `PT_LOAD` aligns | Verdict |
| :--- | :--- | :--- | :--- |
| `liblo-native-code.so` | AArch64 | `0x4000, 0x4000, 0x4000` | PASS |
| `liboffice2pdf_jni.so` | AArch64 | `0x4000, 0x4000, 0x4000` | PASS |
| `libc++_shared.so` | AArch64 | `0x4000 ×4` | PASS |
| `libfreebl3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libnspr4.so` | AArch64 | `0x4000 ×3` | PASS |
| `libnss3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libnssckbi.so` | AArch64 | `0x4000 ×3` | PASS |
| `libnssdbm3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libnssutil3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libplc4.so` | AArch64 | `0x4000 ×3` | PASS |
| `libplds4.so` | AArch64 | `0x4000 ×3` | PASS |
| `libsmime3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libsoftokn3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libsqlite3.so` | AArch64 | `0x4000 ×3` | PASS |
| `libssl3.so` | AArch64 | `0x4000 ×3` | PASS |

### Commands executed (this pass)

| Command | Result |
| :--- | :--- |
| `stat -f%z` + `shasum -a 256` on the repacked APK | `77750549` / `08a8dad5…bb14` — exact match (re-checked after the Gradle run) |
| `apksigner verify --verbose --print-certs` | exit 0, v2+v3, 1 signer |
| `aapt2 dump badging` | `com.office2pdf.lite`, minSdk 24, targetSdk 35, `native-code: 'arm64-v8a'` |
| `unzip -l` + `unzip -l assets/unpack.pak` | 107 APK entries; 15 libs, `unpack.pak` only, no colibre/Gentium/RDB leaks; 43 pak entries |
| `zipalign -c -P 16 -v 4` | exit 0, `Verification succesful` |
| `llvm-readelf -hW/-lW` on all extracted `.so` | 15/15 AArch64, every `LOAD` `0x4000` |
| `./gradlew :office2pdf:verify16KbElfAlignment :office2pdf:verifyNativePayload :office2pdf:testDebugUnitTest :office2pdf:connectedDebugAndroidTest check` | `BUILD SUCCESSFUL in 2m 11s`, exit 0 — 14/14 instrumented (line 556 `Starting 14 tests`, line 565 `Finished 14 tests`) |
| `./gradlew :office2pdf:cleanTest :office2pdf:testDebugUnitTest --rerun-tasks` | `BUILD SUCCESSFUL`, **80/80**, 0 failures/errors/skipped |
| `adb install -r app-lite-release-repacked.apk` | `Success` |
| `adb shell pm clear com.office2pdf.lite` + `am start -W` | cold launch, engine READY |
| UI automation (uiautomator): open → pick `plain.docx` → convert | `1 page(s) · 25 KB · 20692 ms` |
| `adb uninstall com.office2pdf.lite` / `com.office2pdf.test` | `Success` / already absent |

Evidence files (workspace-local, not committed): `/tmp/gradle-slim-verify.log`,
`/tmp/gradle-slim-unit.log`, `/tmp/slim-evidence/01-engine-ready.png`,
`/tmp/slim-evidence/03-result.png`.

### Caveats (non-blocking)

1. The emulator (`Pixel_9_API_35`) reports `getconf PAGESIZE = 4096`, so a
   successful install here does not reproduce a real 16 KB-page device install;
   the `PT_LOAD = 0x4000` evidence above is the authoritative check (and the
   `verify16KbElfAlignment` gate inspected this exact repacked artifact).
2. The APK is signed with the debug keystore (the documented fallback when no
   distribution key property is passed) — fine for this internal verification,
   not a Play-release signature.
3. The `.docx` conversion took 20.7 s (cold engine on an emulator) — informational
   only; warm conversions are ~200 ms per the build notes.
4. `unpack-manifest.json` is present by design (needed by
   `RuntimeAssetManager`); the "no raw tree" requirement is satisfied because
   there are no `assets/unpack/<file>` entries.

---

## `:app-lite` 1.1.0 — full in-app PDF viewer (2026-12-03)

Independent verification of the version bumped, size-reduced release artifact with
the new framework-only `PdfViewerActivity`. All commands run from
`projects/office2pdf-android` with
`JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home`;
build-tools `35.0.0`, NDK `27.0.12077973`. No production code was modified
(one viewer integration test was added — see *Tests added*).

### Verdict for this artifact: **PASS**

Artifact: `app-lite/build/outputs/apk/release/app-lite-release-repacked.apk`

- Measured **77,766,989 B**, `sha256 d1ea55cb12a3e27ec30b924aba8c9bec1f33d3487856050a7f06365b02fd19cb`
  — **exact match** to the expected size/hash. Re-checked after every Gradle run
  and after the device pass: unchanged (the repackaged APK is not rewritten by
  `connectedDebugAndroidTest`/`check`).
- No production code modified; the only repo change from this pass is the
  activity-level viewer test listed below.

### Checks

| # | Check | Result | Evidence |
| :--- | :--- | :--- | :--- |
| 1 | Size + sha256 | **PASS** | `stat -f%z` = `77766989`; `shasum -a 256` = `d1ea55cb…fd19cb` |
| 1 | `apksigner verify --print-certs` | **PASS** | exit 0, `Verifies`; v2 **true**, v3 **true**, v1 false, 1 signer `CN=Android Debug` (documented debug-keystore fallback), cert SHA-256 `dd4263c8…30747` |
| 1 | `aapt2 dump badging` | **PASS** | `package: com.office2pdf.lite`, **versionCode 2**, **versionName 1.1.0**, `minSdkVersion:'24'`, `targetSdkVersion:'35'`, launchable `com.office2pdf.lite.MainActivity`, **`native-code: 'arm64-v8a'`** |
| 1 | ABIs present | **PASS** | `lib/` has only `arm64-v8a` (15 `.so`); no `armeabi-v7a`/`x86`/`x86_64` |
| 2 | `zipalign -c -P 16 -v 4` | **PASS** | exit **0**, `Verification succesful`, all 15 `lib/arm64-v8a/` entries listed |
| 2 | Every `.so` `PT_LOAD == 0x4000` | **PASS** | 15/15 libraries AArch64 with every `LOAD` at `0x4000` (table below) |
| 2 | `:office2pdf:verifyNativePayload` | **PASS** | task executed (`--rerun-tasks`) → `BUILD SUCCESSFUL` |
| 2 | `:office2pdf:verify16KbElfAlignment` | **PASS** | `BUILD SUCCESSFUL`; gate covered **6** artifacts (AAR, sample debug/release, `app-lite-debug`, `app-lite-release`, **`app-lite-release-repacked`**) with `zipalign -P 16 ok` |
| 3 | `testDebugUnitTest` | **PASS** | **80/80**, 0 failures, 0 errors, 0 skipped (15 suites) |
| 3 | `connectedDebugAndroidTest` (office2pdf) | **PASS** | **14/14** on `Pixel_9_API_35` (AVD 15), 0 failures/skips |
| 3 | `check` | **PASS** | `BUILD SUCCESSFUL in 1m 52s` (unit tests, lint for all modules, `verifyPureKotlin`, payload + 16 KB gates) |
| 4 | Install + launch | **PASS** | incremental install `Success`; cold start `LaunchState: COLD`, 10.1 s; engine banner **`Engine ready · LibreOffice 26.2`** |
| 4 | `plain.xlsx` → 2 pages → viewer | **PASS** | summary `2 page(s) · 23 KB · 7390 ms`; viewer opened at **`1 / 2`** with page 1 rendered and page 2 visible below |
| 4 | Scroll to page 2 | **PASS** | one vertical swipe → indicator **`2 / 2`**, page 2 content (Notes block, π) in view — screenshot `v2-scrolled-page2.png` |
| 4 | Double-tap zoom | **PASS** | instrumented activity test injects a real 40/120/160 ms tap pair into the running viewer: `zoomLevel` goes **1.0 → 2.0**, second double-tap returns to **1.0** (see caveat 1) |
| 4 | Share resolves | **PASS** | `SHARE` → system chooser `Sharing 1 file` / **`plain.pdf`**, targets Quick Share, Drive, Print, Messages, Bluetooth — screenshot `v4-share-sheet.png` |
| 4 | Encrypted `enc-agile.docx` (`secret`) | **PASS** | badge `enc-agile.docx · encrypted OOXML · password protected`; dialog accepts `secret`; viewer opens **`1 / 1`** and renders the document (heading, table, image, footer) — screenshot `enc-result.png` |
| 4 | No FATAL / OOM | **PASS** | logcat over the whole pass: 0 `FATAL EXCEPTION`, 0 `ANR in com.office2pdf`, 0 `OutOfMemoryError`; app process alive; native heap ~39 MB, Dalvik ~4.4 MB after two conversions |
| 4 | Screenshot evidence | **PASS** | `/tmp/viewer-evidence/{v1-open-1of2,v2-scrolled-page2,v4-share-sheet,enc-dialog-filled,enc-result}.png` |
| 5 | Uninstall after | **PASS** | `pm list packages` shows no `com.office2pdf.lite` / `com.office2pdf.test`; explicit `adb uninstall` returned `DELETE_FAILED_INTERNAL_ERROR` only because Gradle had already removed them; only the pre-existing `com.office2pdf.sample` remains |

### Per-library `PT_LOAD` alignment — `app-lite-release-repacked.apk`

`llvm-readelf -hW/-lW` on all 15 extracted libraries:

| Library | `e_machine` | `PT_LOAD` aligns |
| :--- | :--- | :--- |
| `liblo-native-code.so` | AArch64 | `0x4000, 0x4000, 0x4000` |
| `liboffice2pdf_jni.so` | AArch64 | `0x4000, 0x4000, 0x4000` |
| `libc++_shared.so` | AArch64 | `0x4000 ×4` |
| `libfreebl3.so` / `libnspr4.so` / `libnss3.so` / `libnssckbi.so` / `libnssdbm3.so` / `libnssutil3.so` | AArch64 | `0x4000 ×3` each |
| `libplc4.so` / `libplds4.so` / `libsmime3.so` / `libsoftokn3.so` / `libsqlite3.so` / `libssl3.so` | AArch64 | `0x4000 ×3` each |

### Viewer device walkthrough (release APK, `Pixel_9_API_35`)

1. `pm clear` → cold launch → `Engine ready · LibreOffice 26.2` (payload extracted
   after the clear).
2. `OPEN DOCUMENT` → SAF `Downloads` → `plain.xlsx · XLSX` → `CONVERT TO PDF` →
   `2 page(s) · 23 KB · 7390 ms`, viewer opens automatically at `1 / 2`.
3. Swipe up → indicator `2 / 2`; back → summary still shows `2 page(s) · 23 KB`.
4. `SHARE` → resolver lists `plain.pdf` (Quick Share / Drive / Print / Messages /
   Bluetooth) → back.
5. `OPEN DOCUMENT` → `enc-agile.docx` → format line reports **encrypted OOXML ·
   password protected** → `CONVERT TO PDF` → `Password required` dialog, field
   accepts `secret` → viewer `1 / 1`, content matches the fixture.
6. `adb logcat` scan: no `FATAL EXCEPTION`, no OOM, no ANR.

### Commands executed (this pass)

| Command | Result |
| :--- | :--- |
| `stat -f%z` + `shasum -a 256` on the repacked APK | `77766989` / `d1ea55cb…fd19cb` — exact match (re-checked at end) |
| `apksigner verify --verbose --print-certs` | exit 0, v2+v3, 1 signer |
| `aapt2 dump badging` | `com.office2pdf.lite`, vCode 2 / vName 1.1.0, minSdk 24, targetSdk 35, `native-code: 'arm64-v8a'` |
| `zipalign -c -P 16 -v 4` | exit 0, `Verification succesful` |
| `unzip -l` + `llvm-readelf -hW/-lW` on every `.so` | 15/15 AArch64, every `LOAD` `0x4000` |
| `./gradlew :office2pdf:verifyNativePayload :office2pdf:verify16KbElfAlignment` | `BUILD SUCCESSFUL`; 6 artifacts, `zipalign -P 16 ok` |
| `./gradlew :office2pdf:testDebugUnitTest :office2pdf:connectedDebugAndroidTest check` | `BUILD SUCCESSFUL in 1m 52s` — JVM 80/80, device 14/14 |
| `./gradlew :app-lite:connectedDebugAndroidTest` | `BUILD SUCCESSFUL` — **5/5** on `Pixel_9_API_35` |
| `./gradlew :app-lite:lintDebug` | `BUILD SUCCESSFUL` |
| `adb install -r app-lite-release-repacked.apk`; `pm clear`; `am start -W` | `Success`; cold launch; engine READY |
| `adb uninstall com.office2pdf.lite` / `com.office2pdf.test` | already absent (Gradle removed them); no `office2pdf` packages left |

### Tests added

- `app-lite/src/androidTest/kotlin/com/office2pdf/lite/PdfViewerActivityTest.kt`
  — one activity-level test: builds a real 2-page PDF with `PdfDocument`, launches
  `PdfViewerActivity`, asserts both pages are in the list adapter, injects a
  genuine double-tap via `Instrumentation.sendPointerSync` (1.0 → 2.0 → 1.0), and
  scrolls to the last page asserting the `2 / 2` indicator.
  The first run failed only because the test read the view before layout
  (`width == 0`); the readiness predicate now requires a laid-out, rendered page.
  No production change was needed.

### Caveats (non-blocking)

1. **Double-tap on the exact release binary**: `adb shell input` cannot deliver two
   taps inside `GestureDetector`'s 300 ms window (measured 427 ms between
   consecutive `input tap` calls on this emulator), and the emulator-console /
   monkey raw-event paths did not produce a zoom in the installed release app.
   The double-tap therefore is proven by the on-device instrumentation test above,
   which runs the same `PdfViewerActivity` + `ZoomableImageView` code and injects
   through the real input pipeline (`2.0` and back to `1.0`); scrolling, share and
   the encrypted-document hand-off were exercised on the release APK itself.
   The other four gesture tests (`pinch`, clamp, coverage) also pass on-device.
2. The emulator reports a 4096-byte page size, so the install does not reproduce a
   real 16 KB-page device check; the `PT_LOAD = 0x4000` evidence and the
   `verify16KbElfAlignment` run on this exact repacked artifact are authoritative.
3. The APK is debug-keystore signed (documented fallback), not a Play release key.

### Failures & bugs found

**None.** Size and sha256 match exactly; every packaging gate, unit test, device
suite and viewer interaction passed.
