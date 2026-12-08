# Architecture

## Layers

```
┌──────────────────────────────────────────────────────────────────────────────┐
│ L5  Public SDK (Kotlin + Java-friendly)              com.office2pdf.api      │
│     Office2Pdf (suspend / convertBlocking / convertAsync), ConversionOptions, │
│     PdfExportOptions, OfficeSource/OfficeSink, ProgressListener, exceptions   │
├──────────────────────────────────────────────────────────────────────────────┤
│ L4  Orchestration (Android)                          com.office2pdf.engine   │
│     ConversionEngine ─┬─ InProcessEngine → NativeExecutor (one daemon thread) │
│                       └─ IsolatedEngine  → AIDL → :office2pdf_worker         │
│     EngineRegistry, EngineLoader, RuntimeAssetManager, FontConfigGenerator,   │
│     SourceAccess, PdfExportFilterData                                         │
├──────────────────────────────────────────────────────────────────────────────┤
│ L3  JNI bridge (C++17, liboffice2pdf_jni.so)                                  │
│     lok_api (dlopen/dlsym) → lok_engine (LOK singleton, callbacks, convert)   │
│     vendored MPL-2.0 headers; no link-time dependency on the payload          │
├──────────────────────────────────────────────────────────────────────────────┤
│ L2  Native payload (third-party, packaged as jniLibs)                         │
│     liblo-native-code.so + NSS/SQLite/libc++ libraries                        │
│     runtime data assets: program/ share/ etc/ user/ (extracted at runtime)    │
├──────────────────────────────────────────────────────────────────────────────┤
│ L1  Pure Kotlin foundation (zero android.* imports)                           │
│     probe (ZIP central directory + mini OLE2 CFBF), PDF FilterData serializer,│
│     fonts.conf generator, payload manifest/integrity, PDF probe, file URLs,   │
│     temp files, error model                                                   │
└──────────────────────────────────────────────────────────────────────────────┘
```

Dependency direction is strictly downward. `verifyPureKotlin` fails the build if
`com.office2pdf.{probe,pdf,fonts,runtime,internal}` ever imports `android.*`, so
the whole foundation is testable on a plain JVM.

## Conversion pipeline

```
OfficeSource ──probe──► OfficeFormat + EncryptionStatus      (pure Kotlin, no engine)
     │
     ├─► maxInputBytes check
     ├─► materialise to cacheDir/office2pdf/jobs/<uuid>/input.<ext>
     ├─► resolve payload (assets → noBackupFilesDir/<version>-<hash8>/ or runtimeDir)
     ├─► generate fonts.conf (payload user/fonts + /system/fonts + extraFontDirs)
     ├─► open engine (System.loadLibrary("lo-native-code") → System.loadLibrary("office2pdf_jni"))
     ├─► saveAs(file://…input, "pdf", {"EncryptFile":{"type":"boolean","value":"true"},…})
     ├─► verify %PDF- header, probe page count
     └─► deliver to sink (only after success) → delete job dir
```

Progress is weighted and monotonic: `PREPARING 0–10`, `LOADING 10–60`,
`EXPORTING 60–95`, `FINISHING 95–100`. The LOADING/EXPORTING split comes from
LibreOfficeKit's own status-indicator callbacks (`STATUS_INDICATOR_START`,
`_SET_VALUE`, `_FINISH`) rather than invented phases.

## Thread model

- `NativeExecutor` owns **one** daemon thread per process. LibreOfficeKit is a
  process-global singleton, so every `nativeConvert` runs there; queued jobs keep
  their own callback object, installed inside the worker task.
- The password callback fires on the loading thread while
  `documentLoadWithOptions` is still on the stack. It blocks on a bounded
  `CompletableFuture` (`passwordWaitMs`), so a provider that never answers
  produces `PasswordRequiredException` instead of deadlocking.
- `cancel()` is lock-free (an atomic flag + `LokEngine::cancel()`), because the
  converting thread may be blocked inside the engine.
- The `LokEngine` mutex is `std::recursive_mutex` for exactly one reason: the
  password answer (`setDocumentPassword`) re-enters the engine from inside a
  callback on the same thread.

## JNI contract

```kotlin
nativeOpen(library, installPath, userProfileUrl, env[], callback): Long   // 0 = failure
nativeConvert(handle, inputUrl, outputUrl, loadOptions, filterDataJson,
              passwordWaitMs, maxPasswordAttempts): Int                 // LokResult
nativeCancel(handle)
nativeError(handle): String
nativeVersion(handle): String
nativeClose(handle)
```

`LokResult`: `0 OK · 1 password required · 2 invalid password · 3 unsupported ·
4 corrupted · 5 cancelled · 6 engine not loaded · 7 timeout · 9 OOM · 99 other`.

### Why `dlopen` and not linking

The payload is a 187 MB third-party `.so`. Linking against it would make the
bridge unbuildable without the payload and would pin an ABI at compile time.
Instead `LokApi` resolves `libreofficekit_hook_2` (falling back to
`libreofficekit_hook`) at runtime:

1. `RTLD_NOLOAD` — the normal Android case, where the app already called
   `System.loadLibrary("lo-native-code")` so all 13 payload libraries are in
   `nativeLibraryDir`.
2. `dlopen(..., RTLD_NOW | RTLD_LOCAL)` — host tests and path-based injection.

Because only plain C structs and `const char*` cross the boundary, the bridge can
link `c++_shared` (needed by the payload) without two C++ runtimes disagreeing
about object layout.

### Callbacks

`LOK_CALLBACK_DOCUMENT_PASSWORD` (20) / `_TO_MODIFY` (21) are answered with
`setDocumentPassword(url, password)`; passing `nullptr` aborts the load, which is
how the "user cancelled the password dialog" path terminates without hanging.
`LOK_CALLBACK_STATUS_INDICATOR_*` (9/10/11) drive progress and
`LOK_CALLBACK_ERROR` (22) is preserved verbatim in the exception message.

## Password flow

```
convert() ──► documentLoadWithOptions (blocks)
                   │
                   └─ LOK callback DOCUMENT_PASSWORD(url)
                          │ attempt = ++attempt_
                          ├─ attempt 1 → inputPassword (if set)
                          ├─ else → passwordProvider(attempt) with passwordWaitMs bound
                          ├─ password → setDocumentPassword(url, password)
                          └─ null      → setDocumentPassword(url, nullptr) → abort
```

Rejections come back as another callback (up to `maxPasswordAttempts`), mapping
to `InvalidPasswordException`; an abort maps to `PasswordRequiredException`.

## Isolation

`ISOLATED` binds `ConversionWorkerService` in `android:process=":office2pdf_worker"`.
The job crosses the boundary as a `ConversionRequest` (Parcelable) with
`ParcelFileDescriptor`s, and the worker:

1. copies the input into its own cache dir (enforcing `maxInputBytes`),
2. runs the same `InProcessEngine`,
3. streams the PDF back through the output PFD,
4. kills itself if the watchdog fires (`Process.killProcess(Process.myPid())`).

The host observes binder death and maps it to `ConversionTimeoutException`
(timeout) or `ConversionCancelledException` (cancel), so the host app never dies
with the engine.

## Payload extraction

```
noBackupFilesDir/office2pdf/<libraryVersion>-<payloadHash8>/
├── program/  etc/  user/                      (from assets/unpack.pak; user/fonts holds the fonts)
├── manifest.json                              (paths, sizes, sha256)
└── .ready                                     (written last, after verification)
```

The extract-on-demand tree is packaged as **one DEFLATED `assets/unpack.pak`**
(built by `:office2pdf:packUnpackPayload`, streamed once by
`AssetPayloadSource.streamEntries()`), because `program/` and `share/` are the
only asset trees LibreOffice maps out of the APK and therefore the only ones that
must stay STORED. The manifest rides beside it as `assets/unpack-manifest.json`,
so `engineStatus()` never inflates the payload. Every entry is still verified
(size + sha256) on extraction; a missing entry is a hard error, not a partial
payload. The raw `src/main/assets/unpack/` directory is a build/test input only
(`androidResources.ignoreAssetsPattern = "unpack"`).

Extraction goes into `<target>.tmp-<uuid>` and is renamed into place, so an
interrupted extraction can never look ready. `runtimeDir` (Play Feature Delivery)
is validated with the same manifest and used in place.

Environment passed to LibreOfficeKit:

```
SAL_USE_VCLPLUGIN=svp
FONTCONFIG_FILE=<payload>/fonts.conf   (generated; outside the verified manifest)
FONTCONFIG_PATH=<payload>/etc/fonts
HOME=<noBackupFilesDir>/office2pdf/profile
TMPDIR=<cacheDir>
```

## App modules and the APK size budget

| Module | UI | Release APK |
|:--|:--|--:|
| `:sample` | Jetpack Compose + Material3, bundled samples | 82,027,615 B |
| `:app-lite` | Views/XML screens + built-in PDF reader, platform theme only | 81,086,682 B |
| `:app-lite` + `tools/repack-apk.py` | unchanged | 77,766,989 B |

`:app-lite` deliberately ships no Compose/Material/AppCompat/lifecycle. It has
two screens: `MainActivity` (`Office2Pdf.engineStatus`/`warmUp` on startup, SAF
`ACTION_OPEN_DOCUMENT`, password `AlertDialog` with up to 3 retries, determinate
progress + cancel via `convertAsync`, summary + `FileProvider` share) and
`PdfViewerActivity` — a framework-only reader (`PdfRenderer` + `ListView`) with
continuous page scrolling, pinch/pan/double-tap zoom (`ZoomableImageView`), a
3-page `LruCache` on one render thread (`PdfPageRenderer`), page indicator,
share and *open with*. Its dex is ~0.25 MB compressed instead of ~1 MB.

Size is dominated by the engine: `liblo-native-code.so` is 196 MB raw and
~67.6 MB deflated (85 % of the APK). Packaging levers actually adopted, all
re-verified on device with all six formats plus encrypted `.docx`/`.xls`:

1. release + R8 instead of debug (−14.9 MB),
2. `assets/unpack.pak` (−6.0 MB),
3. no Colibre icon theme (−3.0 MB); `share/config/soffice.cfg` stays — removing
   it breaks document load (`loadComponentFromURL returned an empty reference`),
4. Views-only `:app-lite` (−0.95 MB),
5. no unused Gentium faces (−0.8 MB) and no unreferenced APK-side type
   registries (−1.1 MB), both via `install-payload.sh` prune lists,
6. optional extra-deflate repack with libdeflate -12 (−3.3 MB; zopfli is ~4×
   slower and slightly worse on this binary).

`llvm-strip` cannot help: the payload `.so` is already stripped and has no
`.symtab`/`.debug_*` sections. The realistic floor from this payload is
77.75 MB (repacked); anything lower requires Play Asset Delivery/`runtimeDir`
or a custom LibreOffice build, not packaging flags.

## Testing strategy

| Layer | How it is tested |
|:--|:--|
| L1 pure Kotlin | Plain JVM tests, POI-generated fixtures, no Android |
| L3 JNI bridge | Host CMake build of the *same* sources + `libmock_lok.dylib` implementing the LOK C ABI |
| L4 engine | `EngineEnvironment` seam + fake payload sources |
| Device | `libmock_lok.so` via `:native-mock`, plus real-payload integration gated on `engineStatus == READY` |

The mock is compiled against the same vendored headers, so struct drift is a
compile error rather than a runtime surprise. It also proves the "no link-time
dependency" claim: the bridge loads a library with a completely different name.
