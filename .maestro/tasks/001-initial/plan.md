# Plan: LibreOfficeKit-Powered Office-to-PDF Android AAR (`:office2pdf`) + Compose Sample (Task 001, revised)

**Project Root:** `projects/office2pdf-android` (greenfield: only `.git/` + `.maestro/` exist)
**Task Dir:** `projects/office2pdf-android/.maestro/tasks/001-initial`
**Supersedes:** the earlier pure-Kotlin renderer plan (docx/xlsx/pptx/doc/xls/ppt parsers, layout engine, hand-written PDF writer, in-Kotlin decryption). **All of that is deleted from scope.** Conversion fidelity is delegated to LibreOfficeKit; the only document-format code we own is a *fast header probe* (format + encryption) that never boots the engine.

---

## 1. Summary & Approach

### 1.1 Runtime architecture

```
┌──────────────────────────────────────────────────────────────────────────────┐
│ L5  Public SDK (Kotlin + Java-friendly)  com.office2pdf.api                    │
│     Office2Pdf (suspend / convertBlocking / convertAsync), ConversionOptions,  │
│     PdfExportOptions, OfficeSource/Sink, ProgressListener, typed exceptions    │
├──────────────────────────────────────────────────────────────────────────────┤
│ L4  Orchestration (Kotlin, Android)      com.office2pdf.engine                 │
│     ConversionEngine ─┬─ InProcessEngine  → NativeExecutor (1 daemon thread)    │
│                       └─ IsolatedEngine   → AIDL → :office2pdf_worker Service   │
│     EngineLoader, RuntimeAssetManager, FontConfigGenerator, PdfExportFilterData │
├──────────────────────────────────────────────────────────────────────────────┤
│ L3  JNI bridge (C++17, our .so)          liboffice2pdf_jni.so                  │
│     lok_api (dlopen/dlsym) → lok_engine (LOK singleton, callbacks, convert)     │
│     Vendored MPL-2.0 headers only; **no link-time dependency on the payload**   │
├──────────────────────────────────────────────────────────────────────────────┤
│ L2  Native payload (third-party, packaged as jniLibs)                          │
│     liblo-native-code.so + libc++_shared/libnss*/libsqlite3  (LibreOfficeKit)   │
│     runtime data assets: program/ share/ etc/ user/  (extracted, not jniLibs)   │
├──────────────────────────────────────────────────────────────────────────────┤
│ L1  Pure Kotlin foundation (no android.*)                                      │
│     probe (ZIP central dir + mini OLE2 CFBF), pdf FilterData serializer,        │
│     fonts.conf generator, payload manifest/integrity, error model               │
└──────────────────────────────────────────────────────────────────────────────┘
```

Dependency direction is strictly downward. L1 has **zero** `android.*` imports (enforced by a Gradle guard, §3 P0.5) so it is unit-testable on the JVM.

### 1.2 Key architectural decisions

| # | Decision | Rationale (verified) |
|:--|:---|:---|
| **D1** | **LibreOffice `.so` files ship as `jniLibs`, never extracted to app storage.** Only *data* assets (`program/`, `share/`, `etc/`, `user/`) go to `assets/` and get extracted at runtime. | Android 10+ blocks `dlopen` of files under the app data dir (W^X). Verified payload layout is `lib/arm64-v8a/{liblo-native-code.so,libc++_shared.so,libnspr4,libnss3,libnssckbi,libnssdbm3,libnssutil3,libplc4,libplds4,libsmime3,libsoftokn3,libfreebl3,libssl3,libsqlite3}.so` → all 14 must land in `ApplicationInfo.nativeLibraryDir`. |
| **D2** | Payload is loaded **before** the bridge: `System.loadLibrary("lo-native-code")`, then the bridge resolves the entry point via `dlsym(RTLD_DEFAULT, "libreofficekit_hook_2")` with `dlopen(name, RTLD_NOW\|RTLD_NOLOAD)` fallback and `"libreofficekit_hook"` fallback. Library name/path is **injectable** (`LibreOfficeLibrary(loadName, explicitPath)`). | Works for both `extractNativeLibs=true` (dev) and `false` (modern AGP), avoids guessing `nativeLibraryDir` suffixes (`…!/lib/arm64-v8a`). Injectability is what lets tests swap in `libmock-lok`. |
| **D3** | Bridge is built with **`c++_shared`** and exchanges **only plain C structs / `const char*`** across the ABI. The payload's own `libc++_shared.so` is *not* copied from upstream (the NDK's copy is used, `pickFirst` as safety). | Payload already links `libc++_shared`; two different copies in one process are safe only if no C++ objects cross, which is guaranteed here. |
| **D4** | **Dual build of the same bridge sources:** (a) NDK/CMake → `liboffice2pdf_jni.so` for Android; (b) host CMake (`$SDK/cmake/3.22.1/bin/cmake` + `/usr/bin/clang++` + JDK 17 `include/`) → `liboffice2pdf_jni.dylib` for **JVM unit tests**. | Brief requires deterministic JNI testing without the 100 MB payload *and* without NDK-gated CI. Host build gives real JNI marshalling coverage in `testDebugUnitTest`. |
| **D5** | **`libmock-lok`** implements the full LOK C ABI we use (klass structs with correct `nSize`/offsets, `libreofficekit_hook_2`, password callback, status-indicator progress, FilterData echo, `getError`, error/crash/hang modes). Built from one source for host and Android; Android copy is packaged **only** into `androidTest` via a separate `:native-mock` module. | Deterministic end-to-end coverage of JNI + C++ bridge + Kotlin engine with no LibreOffice build. Compiled against the *same vendored `LibreOfficeKit.h`*, so struct drift is caught at compile time, not runtime. |
| **D6** | **Password flow follows the LOK contract literally:** `documentLoadWithOptions()` **blocks** until `setOptionalFeatures(LOK_FEATURE_DOCUMENT_PASSWORD)` is set and the client answers `LOK_CALLBACK_DOCUMENT_PASSWORD` with `setDocumentPassword(url, pwd)` — called **from inside the callback, on the loading thread**. Retries up to `maxPasswordAttempts` (default 3). | Verified in `LibreOfficeKitEnums.h`: “Loading the document is blocked until the password is provided via lok::Office::setDocumentPassword()”. Enum values verified: `DOCUMENT_PASSWORD=20`, `_TO_MODIFY=21`, `ERROR=22`, `DOCUMENT_PASSWORD_RESET=66`, `FEATURE_DOCUMENT_PASSWORD=1<<0`. Consequence: bridge uses `std::recursive_mutex` and a re-entrancy-safe password path. |
| **D7** | **Real progress from the LOK status indicator**, not fake phases: `LOK_CALLBACK_STATUS_INDICATOR_START=9`, `_SET_VALUE=10` (0–100), `_FINISH=11`, plus our own phase weights for warm-up/export. | Verified enum + doc: load-time indicator callbacks arrive on the **singleton** `LibreOfficeKit` callback (registered before load), not the document callback. |
| **D8** | **Two execution modes.** `IN_PROCESS` (default, fast) = serialized native executor on one daemon thread. `ISOLATED` = bound `Service` in `android:process=":office2pdf_worker"`, AIDL + `ParcelFileDescriptor`, hard timeout/cancel by killing the worker process from inside the worker (`Process.killProcess(Process.myPid())`) and surfacing binder death to the host. `AUTO` = `ISOLATED` when the app set `ConversionOptions.preferIsolation` or the payload failed a health check. | In-process LOK calls cannot be interrupted (C ABI has no cancel); a hung/crashing 187 MB native engine would take down the host app. Isolation is the only honest way to honour “timeout/cancel must terminate hung conversions”. |
| **D9** | **Input/output are always materialized to real files** (`file://` URLs) because LOK only loads files. `ByteArray`/`InputStream`/`Uri` → temp file in `cacheDir/office2pdf/jobs/<uuid>/`; `OutputStream`/`ByteArraySink` ← temp then copy. Paths are percent-encoded when building the URL. | LOK has no stream API; `ContentResolver` PFDs cannot be passed as `fd://`. Temp-file indirection also makes `maxInputBytes` enforcement trivial. |
| **D10** | **Data payload extraction is version-stamped and manifest-verified** (`noBackupFilesDir/office2pdf/<libVersion>/` + `.ready` marker written last, atomic `renameTo`). `runtimeDir` (Play Feature Delivery / app-managed) is a first-class alternative source validated by the same manifest. | Brief FR-8. `noBackupFilesDir` keeps ~18 MB out of cloud backup. |
| **D11** | **No Robolectric, no `androidx.test` on the JVM suite.** All Android-framework touchpoints sit behind our own seams (`EngineEnvironment`, `PayloadSource`, `NativeLibraryResolver`). | Keeps the JVM suite fast and hermetic; instrumented tests cover the real framework paths. |
| **D12** | **Size is a first-class constraint.** Measured from the real artifact: `liblo-native-code.so` = **187.0 MB** uncompressed (67.5 MB deflated); all libs = 195.2 MB; data assets ≈ 17.9 MB. Therefore: **one ABI per artifact by default** (`arm64-v8a`), `.so` files are *never committed* (fetched by `native/`), and release builds fail unless `verifyNativePayload` passes (`-Poffice2pdf.allowThinAar=true` opts out). | Prevents a 600 MB AAR and prevents silently shipping a functionally dead library. |
| **D13** | **Typed `PdfExportOptions` → LOK `FilterData` JSON** using keys verified in `filter/source/pdf/pdfexport.cxx`: `EncryptFile`, `DocumentOpenPassword`, `PermissionPassword`, `Printing`, `Changes`, `EnableCopyingOfContent`, `EnableTextAccessForAccessibilityTools`, `UseTaggedPDF`, `SelectPdfVersion`, `PDFUACompliance`, `ReduceImageResolution`, `MaxImageResolution`, `Quality`, `UseLosslessCompression`, `PageRange`, `IsAddStream`, `ExportFormFields`, `ExportBookmarks`, `ExportNotes`. Format string is `"pdf"` (LOK maps it to `writer_pdf_Export` / `calc_pdf_Export` / `impress_pdf_Export` / `draw_pdf_Export` per document type). | Verified against upstream source, not guessed. |
| **D14** | **Test documents come from POI (test-only, already in the local Gradle cache), exported to build dirs** — never committed as opaque blobs, never on the Android runtime classpath. | POI 5.2.5 is cached; it can emit plain + password-protected OOXML and legacy binaries independently of our code, which is the strongest offline oracle available. |

### 1.3 Verified local toolchain (read-only inspection, this machine)

| Item | Finding | Consequence |
|:---|:---|:---|
| JDK | `/Library/Java/JavaVirtualMachines/openjdk-17.jdk` → `17.0.21.1+0` (Homebrew, `aarch64`); JDK 11 also present; `include/jni.h` + `include/darwin/jni_md.h` present | Use JDK 17. Export `JAVA_HOME` in docs; **never** hard-code the path in `gradle.properties`. Host JNI build is unblocked. |
| Android SDK | `$HOME/Library/Android/sdk`: `platforms/` **31–36**, `build-tools/` 30.0.3 / 33.0.1 / 34.0.0 / **35.0.0**, `cmdline-tools/latest`, `platform-tools`, `emulator` | `compileSdk`/`targetSdk` 35, default build-tools 35.0.0, `minSdk 24`. Needs `local.properties` (`sdk.dir=…`, gitignored). |
| **NDK** | **NOT installed** — no `$SDK/ndk`, no `ndk-bundle`, no entry in `$SDK/.knownPackages` | **Blocking prerequisite for the Android bridge.** Google's `repository2-3.xml` confirms `ndk;27.0.12077973` (r27, `android-ndk-r27-darwin.zip`) and `ndk;26.1.10909125` (r26b) exist → `sdkmanager --install "ndk;27.0.12077973"`. Until installed, build with `-Poffice2pdf.skipNative=true` (JVM path only). |
| SDK CMake | `$SDK/cmake/3.22.1/bin/{cmake,ninja,ctest,cpack}` (AGP's expected version) | Use this as the **host** CMake too — no Homebrew `cmake`/`ninja` exists on this machine. |
| Host C++ | `/usr/bin/clang++` (Xcode CLT), `/usr/bin/make`, `/usr/bin/zip`, `/usr/bin/unzip`, `/usr/bin/curl`, `/usr/bin/shasum`, `/usr/bin/ditto` | Host dylib build + all `native/` scripts runnable today. |
| Docker | `Docker.app` installed; `/usr/local/bin/docker` present | `native/docker/` LibreOffice cross-build is executable locally. |
| Gradle | cached distributions: **8.9**, 8.13, 9.0-milestone-1; **no `gradle-wrapper.jar`** anywhere | Pin **8.9**, generate the wrapper with the cached 8.9 binary (§3 P0.2). 8.13 is the documented fallback. |
| AGP / Kotlin | `com.android.tools.build:gradle:8.7.3`, `kotlin-gradle-plugin:2.0.21`, `compose-compiler-gradle-plugin:2.0.21`, stdlib 2.0.21 | Pin exactly. KGP 2.0.21 officially tests ≤ Gradle 8.8 → expect a benign “untested Gradle version” warning on 8.9. |
| AndroidX in cache | core/core-ktx 1.15.0, activity-compose 1.9.3, lifecycle 2.8.x, compose ui/foundation 1.7.6, material3 1.3.1, `androidx.test` core/monitor/rules/runner 1.6.1 | Sample app uses Compose + Material3 only (no AppCompat in cache). |
| Test libs | junit 4.13.2, kotlinx-coroutines-core 1.9.0, **POI 5.2.5** cached; **PDFBox not cached** | POI works offline for fixtures; PDFBox resolves from Maven Central on first run (network verified). |
| Emulator | `emulator/` installed; AVDs `Pixel_9_API_35`, `Pixel_3a_API_33_arm64-v8a`; system images `android-35/google_apis_playstore/arm64-v8a`, `android-33/google_apis/arm64-v8a` | Device gate is runnable locally, and the ABI matches the arm64 payload. |
| Network | `dl.google.com`, F-Droid, `raw.githubusercontent.com`, Maven Central reachable | Everything below was fetched successfully. |

### 1.4 Verified external artifacts (real sources, no placeholders)

| Artifact | Verified fact |
|:---|:---|
| **LibreOffice Android payload (prebuilt)** | F-Droid `org.documentfoundation.libreoffice` (“LibreOffice Viewer”). API: `https://f-droid.org/api/v1/packages/org.documentfoundation.libreoffice` → latest `26.2.7.3`, versionCode 135. APKs `…/repo/org.documentfoundation.libreoffice_{132,133,134,135}.apk` all HTTP 200 (sizes 90.5 / 94.6 / 79.6 / 87.5 MB) = the four ABI splits. **Zip central directory of vc135 inspected:** `lib/arm64-v8a/liblo-native-code.so` 187.0 MB (67.5 MB deflated, deflate method 8), 13 sibling `.so`s (incl. `libc++_shared.so`), `assets/program/{bootstraprc,fundamentalrc,unorc,versionrc,services.rdb,services/}`, `assets/share/{registry,config,filter}/…`, `assets/unpack/program/{offapi,oovbaapi,udkapi}.rdb + sofficerc`, `assets/unpack/etc/fonts/fonts.conf`, `assets/unpack/user/fonts/Liberation*.ttf` (58 entries under `user/`). |
| **LibreOfficeKit C ABI (headers)** | `raw.githubusercontent.com/LibreOffice/core/master/include/LibreOfficeKit/{LibreOfficeKit.h,LibreOfficeKitEnums.h,LibreOfficeKitTypes.h,LibreOfficeKitInit.h}` (MPL-2.0). Confirmed signatures: `LibreOfficeKit* libreofficekit_hook_2(const char* install_path, const char* user_profile_path)` (Android/iOS/Emscripten branch), `lok_init_2(install_path, user_profile_url)`, `pClass->{destroy, documentLoad, documentLoadWithOptions(pThis,pURL,pOptions), registerCallback(pThis,pCallback,pData), getError, freeError, setOptionalFeatures, setDocumentPassword(pThis,pURL,pPassword), getVersionInfo}`, `pDoc->{destroy, saveAs(pThis,pUrl,pFormat,pFilterOptions), getParts, getDocumentType, ...}`. Load options are a **comma-separated `Key=Value` string** (`extractParameter(aOptions, "Language")` in `desktop/source/lib/init.cxx`), *not* JSON. |
| **LibreOffice → PDF filter** | `"pdf"` format string maps to `writer_pdf_Export` (Writer), `calc_pdf_Export` (Calc), `impress_pdf_Export` (Impress), `draw_pdf_Export` (Draw) — `init.cxx:306–361`. `SelectPdfVersion`: `0`=default, `1..4`=PDF/A-1/2/3/4 (PDF/A forces tagged PDF and **disables encryption**), `15/16/17`=PDF 1.5/1.6/1.7, `20`=PDF 2.0. |
| **Source build path** | `distro-configs/LibreOfficeAndroidAarch64.conf` (`--host=aarch64-linux-android`), `LibreOfficeAndroidX86_64.conf`, `LibreOfficeAndroid.conf` (`arm-linux-androideabi`) all HTTP 200. `android/README.md` documents `liblo-native-code.so` bundling + `README.cross` for cross-build. |
| **Metric fonts** | Carlito: `raw.githubusercontent.com/google/fonts/main/ofl/carlito/{Carlito-Regular,Italic,Bold,BoldItalic}.ttf` (613/601/666/790 KB) + `OFL.txt`. Caladea: `…/ofl/caladea/{Caladea-Regular,Italic,Bold,BoldItalic}.ttf` (80/82/83/81 KB) + `OFL.txt`. Liberation: release 2.1.5, `liberation-fonts-ttf-2.1.5.tar.gz` (2.39 MB, `application/gzip`) — GitHub release has **no assets array**, the archive lives at `…/liberation-fonts/files/7261482/…` (verified 200). |

### 1.5 Key contracts

**Public API (`com.office2pdf.api`), Kotlin-first + Java-friendly**

```kotlin
object Office2Pdf {
    @JvmStatic fun detect(source: OfficeSource): OfficeFormat                  // pure header probe, no native
    @JvmStatic fun isEncrypted(source: OfficeSource): EncryptionStatus          // pure header probe, no native
    @JvmStatic fun engineStatus(context: Context): EngineStatus
    @JvmStatic suspend fun warmUp(context: Context): EngineStatus               // extract payload + init LOK once
    @JvmStatic suspend fun convert(
        context: Context, source: OfficeSource, sink: OfficeSink,
        options: ConversionOptions = ConversionOptions(),
        progress: ProgressListener? = null,
    ): ConversionResult
    @JvmStatic fun convertBlocking(/* same */): ConversionResult                // documented: never on Main
    @JvmStatic @JvmOverloads fun convertAsync(
        /* same */, callback: ConversionCallback): Cancellable
}

sealed interface OfficeSource { FileSource(File) ; ByteArraySource(ByteArray) ; StreamSource(() -> InputStream, sizeHint) ; UriSource(Context, Uri) }
sealed interface OfficeSink   { FileSink(File) ; StreamSink(() -> OutputStream) ; ByteArraySink }

class ConversionOptions private constructor(b: Builder) { /* + @JvmOverloads Builder */
    val inputPassword: String?
    val passwordProvider: PasswordProvider?          // suspend (attempt: Int) -> String?  — interactive retry
    val executionMode: ExecutionMode                 // IN_PROCESS | ISOLATED | AUTO
    val conversionTimeoutMs: Long                    // default 120_000
    val pdf: PdfExportOptions
    val extraFontDirs: List<File>
    val runtimeDir: File?                            // Play Feature Delivery / pre-extracted payload
    val locale: String?                              // BCP-47, passed as load option
    val maxInputBytes: Long                          // default 128 MiB
    val keepTemporaryFiles: Boolean
}

class PdfExportOptions private constructor(b: Builder) {
    val userPassword: String?; val ownerPassword: String?
    val permissions: PdfPermissions                  // print: NONE|LOW|HIGH, copyContent, modifyContent,
                                                     // modifyAnnotations, fillForms, extractForAccessibility
    val pdfVersion: PdfVersion                       // DEFAULT | PDF_1_5/1_6/1_7/2_0 | PDF_A_1B/2B/3B/4
    val pageRange: String?                           // "1-3,7"
    val jpegQuality: Int?                            // 1..100
    val maxImageResolutionDpi: Int?                  // e.g. 300  (+ reduceImageResolution: Boolean)
    val useLosslessCompression: Boolean?
    val taggedPdf: Boolean; val pdfUa: Boolean
    val embedStandardFonts: Boolean                  // see R7
    val exportBookmarks: Boolean; val exportFormFields: Boolean
}

data class ConversionResult(val pageCount: Int, val bytesWritten: Long, val format: OfficeFormat,
                            val elapsedMillis: Long, val wasEncrypted: Boolean, val engineVersion: String)

data class EngineStatus(val state: EngineState, val abi: String, val loVersion: String?,
                        val payloadDir: File?, val missing: List<String>,
                        val isolatedSupported: Boolean, val details: String)
enum class EngineState { READY, NEEDS_EXTRACTION, PAYLOAD_MISSING, ABI_UNSUPPORTED, ENGINE_ERROR }

// exceptions: PasswordRequiredException, InvalidPasswordException, UnsupportedFormatException,
// CorruptedDocumentException, ConversionCancelledException, ConversionTimeoutException,
// EngineNotInstalledException, InvalidPdfExportOptionsException, ConversionException  (all : Office2PdfException)
```

**JNI surface (`com.office2pdf.nativebridge.LokJni`)** — every method is `@Keep`-preserved by `consumer-rules.pro`.

```kotlin
internal object LokJni {
    external fun nativeOpen(library: String, installPath: String, userProfilePath: String,
                            env: Array<String>, cb: NativeCallback): Long          // 0 = failure
    external fun nativeConvert(h: Long, inputUrl: String, outputUrl: String,
                               loadOptions: String, filterDataJson: String,
                               passwordWaitMs: Int): Int                            // LokResult code
    external fun nativeCancel(h: Long)
    external fun nativeError(h: Long): String
    external fun nativeVersion(h: Long): String
    external fun nativeClose(h: Long)
}

interface NativeCallback {                  // invoked on LOK threads (bridge attaches them)
    fun onPasswordRequired(url: String, attempt: Int): String?   // null = abort
    fun onStatusStart(text: String)
    fun onStatusProgress(percent: Int)                            // 0..100
    fun onStatusFinish()
    fun onError(json: String)                                     // LOK_CALLBACK_ERROR payload
}
```

**C++ internals (exact responsibilities)**

```cpp
// lok_api.h/.cpp — dlopen/dlsym only, no LibreOffice symbols at link time
struct LokApi {
    void* handle = nullptr;
    LibreOfficeKit* (*hook2)(const char*, const char*) = nullptr;
    LibreOfficeKit* (*hook1)(const char*) = nullptr;
    bool load(const std::string& nameOrPath, std::string* err);   // RTLD_NOLOAD → RTLD_NOW|RTLD_LOCAL
    void unload();
};

// lok_engine.h/.cpp — process-global LOK singleton (LOK is not re-entrant)
class LokEngine {
  public:
    static LokEngine& instance();
    bool open(const std::string& lib, const std::string& installPath, const std::string& userProfile,
              const std::vector<std::string>& env, CallbackSink* sink, std::string* err);
    int  convert(const std::string& in, const std::string& out,
                 const std::string& loadOptions, const std::string& filterDataJson,
                 int passwordWaitMs, std::string* err);
    void cancel();                        // sets atomic flag checked at phase boundaries
    std::string version();
    void close();
  private:
    std::recursive_mutex mu_;             // callbacks re-enter setDocumentPassword on the loading thread
    LibreOfficeKit* kit_ = nullptr; CallbackSink* sink_ = nullptr;
    std::atomic<bool> cancelled_{false}; std::string currentUrl_; int attempt_ = 0;
};
```

| `LokResult` | meaning | Kotlin mapping |
|:--|:---|:---|
| 0 | OK | `ConversionResult` |
| 1 | password required (provider returned null) | `PasswordRequiredException` |
| 2 | password rejected after N attempts | `InvalidPasswordException` |
| 3 | load failed, unsupported/no filter | `UnsupportedFormatException` |
| 4 | load failed, corrupt/empty/exception | `CorruptedDocumentException` |
| 5 | cancelled | `ConversionCancelledException` |
| 6 | engine not loaded / payload missing / ABI | `EngineNotInstalledException` |
| 7 | timeout (isolated watchdog) | `ConversionTimeoutException` |
| 9 | out of memory (`std::bad_alloc`/`std::length_error`) | `ConversionException` (hint: isolate + retry) |
| 99 | other | `ConversionException` (`nativeError()` text included) |

**Isolated worker AIDL** (`office2pdf/src/main/aidl/com/office2pdf/isolated/`)

```aidl
interface IOfficeConversion {
    void convert(in ConversionRequest request, in IPdfConversionCallback cb);
    void providePassword(String jobId, in String password);   // null = abort
    void cancel(String jobId);
    void ping();
}
oneway interface IPdfConversionCallback {
    void onPasswordRequired(String jobId, String url, int attempt);
    void onProgress(String jobId, String phase, int percent);
    void onSuccess(String jobId, int pageCount, long bytesWritten);
    void onFailure(String jobId, int code, String message);
}
```
`ConversionRequest : Parcelable` = `{ jobId, inPfd, outPfd, loadOptions, filterDataJson, locale, timeoutMs, maxInputBytes }`.

**FilterData mapping (authoritative table for `PdfExportFilterData.kt`)**

| `PdfExportOptions` | JSON key | Type | Notes |
|:--|:--|:--|:--|
| any password/permission set | `EncryptFile` | bool | must be `true` for any of the next four to apply |
| `userPassword` | `DocumentOpenPassword` | string | empty → omit |
| `ownerPassword` | `PermissionPassword` | string | required when permissions restrict |
| `permissions.print` | `Printing` | int | NONE=0, LOW=1, HIGH=2 |
| `permissions.modify*` | `Changes` | int | 0=none … 4=any (map annotation/form/modify flags to LO's ladder) |
| `permissions.copyContent` | `EnableCopyingOfContent` | bool | **not** `EnableCopying` |
| `permissions.extractForAccessibility` | `EnableTextAccessForAccessibilityTools` | bool | |
| `pdfVersion` | `SelectPdfVersion` | int | DEFAULT=0, A-1b=1, A-2b=2, A-3b=3, A-4=4, 1.5=15, 1.6=16, 1.7=17, 2.0=20 |
| `taggedPdf` / `pdfUa` | `UseTaggedPDF` / `PDFUACompliance` | bool | PDF/A forces tagged; PDF/A+encryption rejected in Kotlin |
| `maxImageResolutionDpi` | `MaxImageResolution` + `ReduceImageResolution` | int + bool | both emitted |
| `jpegQuality` | `Quality` | int | 1..100 |
| `useLosslessCompression` | `UseLosslessCompression` | bool | |
| `pageRange` | `PageRange` | string | validated `^[0-9,\-\s]+$` |
| `exportBookmarks` / `exportFormFields` | `ExportBookmarks` / `ExportFormFields` | bool | |
| `embedStandardFonts` | `EmbedStandardFonts` | bool | **unverified key** — see R7 / OQ-8 |

Wire format: `saveAs(outUrl, "pdf", "{\"FilterData\":{…}}")`.

**`FormatDetector` / `EncryptionProbe` (L1, no native, no Android)**

| Container | Detection | Encryption signal |
|:--|:--|:--|
| ZIP (`50 4B 03 04`) | central-directory entry names: `word/document.xml`→DOCX, `xl/workbook.xml`→XLSX, `ppt/presentation.xml`→PPTX; `[Content_Types].xml` fallback | none (plain OOXML is never encrypted) |
| OLE2/CFBF (`D0 CF 11 E0 A1 B1 1A E1`) | directory entry names: `WordDocument`→DOC, `Workbook`/`Book`→XLS, `PowerPoint Document`→PPT | `EncryptionInfo`+`EncryptedPackage` ⇒ *encrypted OOXML* (scheme from `EncryptionInfo` vMajor/vMinor: 4.4 agile, 3.2/4.2 standard); `WordDocument` FIB flags bit `0x0100` (`fEncrypted`) ⇒ RC4/CryptoAPI; `Workbook` stream contains FILEPASS record `0x002F` ⇒ XOR/RC4/CryptoAPI; `PowerPoint Document` contains `CryptSession10Container` `0x2F14` ⇒ CryptoAPI |
| anything else | — | `UnsupportedFormatException` on convert; `OfficeFormat.UNKNOWN` from `detect` |

Implementation is header-only reading: CFBF header (512-byte sector, FAT/DIFAT walk limited to directory + first 4 KB of the target stream), ZIP EOCD + central directory. No inflate of document parts.

**Runtime layout produced on device**

```
noBackupFilesDir/office2pdf/<libVersion>/          # .ready written last, plus manifest.json
├── program/   bootstraprc fundamentalrc unorc versionrc services.rdb services/ *.rdb sofficerc
├── share/     registry/ config/ filter/ …
├── etc/       fonts/fonts.conf           (upstream template; replaced by generated fonts.conf)
├── user/      fonts/*.ttf  (upstream Liberation etc.)
├── fonts/     Carlito-*.ttf Caladea-*.ttf Liberation*.ttf   (our font pack)
└── fonts.conf (generated, absolute paths + alias rules)
```
Bridge receives `installPath=<that dir>`, `userProfilePath=file:///data/…/office2pdf/profile/`, and env `SAL_USE_VCLPLUGIN=svp`, `FONTCONFIG_FILE=<dir>/fonts.conf`, `FONTCONFIG_PATH=<dir>/etc/fonts`, `HOME=<profile>`, `TMPDIR=<cache>`.

---

## 2. File Change Plan

All paths relative to Project Root. **No source file exists yet** — everything below is created.

### 2.1 Root

| File | Purpose |
|:---|:---|
| `settings.gradle.kts` | includes `:office2pdf`, `:native-mock`, `:fixtures`, `:sample` |
| `build.gradle.kts` | plugins `apply false`; shared publishing config |
| `gradle/libs.versions.toml` | pinned: agp 8.7.3, kotlin 2.0.21, coroutines 1.9.0, compose 1.7.6 / material3 1.3.1, activity-compose 1.9.3, junit 4.13.2, poi 5.2.5, pdfbox 2.0.32, ndk 27.0.12077973, cmake 3.22.1 |
| `gradle/wrapper/gradle-wrapper.properties` (+ jar, `gradlew`, `gradlew.bat`) | Gradle 8.9 (generated, §3 P0.2) |
| `gradle.properties` | `org.gradle.jvmargs=-Xmx4g`, `android.useAndroidX=true`, `android.nonTransitiveRClass=true`, `kotlin.code.style=official` |
| `local.properties` (gitignored) | `sdk.dir=…` |
| `.gitignore` | `.gradle/ build/ local.properties .idea/ *.iml .DS_Store` **+ `office2pdf/src/main/jniLibs/` + `office2pdf/src/main/assets/office2pdf/payload/`** (never commit the 200 MB payload) |
| `LICENSE` | Apache-2.0 (wrapper) |
| `NOTICE` | attribution: LibreOfficeKit (MPL-2.0), bundled payload provenance + source offer, Carlito/Caladea/Liberation (OFL-1.1) |
| `README.md` | integration (Kotlin/Java), payload provisioning, ABI splits, R8, limits |
| `docs/architecture.md`, `docs/native-payload.md`, `docs/limitations.md` | layer diagram; acquisition/build/Docker; fidelity & size boundaries |

### 2.2 `native/` (no Gradle module)

| File | Purpose |
|:---|:---|
| `native/README.md` | three ways to obtain the payload (upstream APK extract, self-build Docker, BYO) + verification |
| `native/payload.properties` | pinned per-ABI `versionCode`, APK `sha256`, payload `manifestHash` — the single source of truth the script consumes |
| `native/scripts/fetch-payload.sh` | curl (resumable) → sha256 verify → `unzip` only `lib/<abi>/*.so` + `assets/program|share|unpack/*` → normalize to `build/payload/<abi>/{lib,program,share,etc,user}`; skips upstream `libc++_shared.so` |
| `native/scripts/install-payload.sh` | copy normalized payload into `office2pdf/src/main/jniLibs/<abi>/` and `office2pdf/src/main/assets/office2pdf/payload/` (idempotent, `--abi`, `--clean`) |
| `native/scripts/fetch-fonts.sh` | Carlito+Caladea from `google/fonts` raw (4 weights each), Liberation from the pinned 2.1.5 tarball → `payload/fonts/`; verifies sizes/OFL texts |
| `native/scripts/emit-manifest.sh` | writes `payload/manifest.json` (relative path, size, sha256 per file + payload version) |
| `native/scripts/verify-payload.sh` | shell mirror of `verifyNativePayload`: ELF magic/machine, 16 KB `p_align` of `PT_LOAD`, presence of all 14 libs, rc-file path leak scan (`grep -R` for build prefixes), NOTICE files |
| `native/mock-lok/CMakeLists.txt`, `src/lok_mock.cpp`, `include/lok_mock_modes.h` | the mock C ABI library (modes: `plain`, `encrypted`, `echo`, `progress`, `error`, `crash`, `hang`) |
| `native/host-cmake/CMakeLists.txt` | host build of `liboffice2pdf_jni` + `libmock_lok` for JVM tests (JDK 17 includes, `-std=c++17`, `install_name @rpath`) |
| `native/docker/Dockerfile.lo-android` | Ubuntu 22.04 + JDK 17 + Android SDK/NDK 27 + LO build deps, `ENTRYPOINT` the build script |
| `native/docker/build-lo-android.sh` | `./autogen.sh --with-distro=LibreOfficeAndroid{Aarch64,X86_64,ARM} … && make` then collect `liblo-native-code.so` + assets |
| `native/docker/README.md` | prerequisites, disk (~200 GB), time (~1–3 h), how artifacts land in `build/payload/` |

### 2.3 `:office2pdf` — build & packaging

| File | Purpose |
|:---|:---|
| `office2pdf/build.gradle.kts` | `com.android.library` + kotlin + `aidl=true` + `externalNativeBuild.cmake` (`-Poffice2pdf.skipNative=true` disables), `ndkVersion`, `abiFilters` from `office2pdf.payloadAbis` (default `arm64-v8a`), `packaging.jniLibs.pickFirsts += "**/libc++_shared.so"`, `consumerProguardFiles`, `singleVariant("release"){withSourcesJar()}`, `maven-publish`, tasks `verifyNativePayload`, `verifyPureKotlin`, `buildHostJni`, `veto`-style `check` wiring |
| `office2pdf/consumer-rules.pro` | keep public API + exceptions, `-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }`, `com.office2pdf.nativebridge.**`, `com.office2pdf.isolated.**` (AIDL stub + `Stub`/`CREATOR`), service class, Kotlin metadata/`Signature`/`Exceptions`/`InnerClasses` |
| `office2pdf/src/main/AndroidManifest.xml` | no permissions; `<service android:name=".isolated.ConversionWorkerService" android:process=":office2pdf_worker" android:exported="false"/>` |

### 2.4 `:office2pdf` — C++ (`src/main/cpp`)

| File | Purpose |
|:---|:---|
| `CMakeLists.txt` | `add_library(office2pdf_jni SHARED jni_bridge.cpp lok_api.cpp lok_engine.cpp)`; `c++_shared`, `-std=c++17 -fvisibility=hidden -Wall -Wextra -Werror`, links `dl`+`log` on Android; `LOK_HEADERS_DIR` prop |
| `lok_headers/LibreOfficeKit.h`, `LibreOfficeKitEnums.h`, `LibreOfficeKitTypes.h`, `LibreOfficeKitInit.h` | vendored, byte-identical upstream MPL-2.0 headers (provenance + hash in `lok_headers/README.md`) |
| `lok_api.h` / `lok_api.cpp` | `dlopen`/`dlsym` resolution of `libreofficekit_hook_2` → `libreofficekit_hook` fallback, error strings, `RTLD_NOLOAD` fast path |
| `lok_engine.h` / `lok_engine.cpp` | LOK singleton lifecycle, `setOptionalFeatures(DOCUMENT_PASSWORD\|_TO_MODIFY)`, `registerCallback` before load, callback trampoline (password/status/error), `documentLoadWithOptions` + `setDocumentPassword`, `saveAs("pdf", filterData)`, `getError/freeError`, teardown, recursive mutex, cancel flag |
| `jni_bridge.cpp` | JNI marshalling, `setenv` from `env[]`, `JavaVM*` + global ref, thread attach/detach, `std::exception` → result codes, `jstring`/`file://` URL encoding |
| `jni_util.h` | RAII `JString`, `AttachGuard`, string conversions |

### 2.5 `:office2pdf` — Kotlin (`src/main/kotlin/com/office2pdf`)

| File | Purpose |
|:---|:---|
| `api/Office2Pdf.kt` | facade: suspend/blocking/async, warmUp, engineStatus, detect, isEncrypted |
| `api/ConversionOptions.kt`, `PdfExportOptions.kt` | options + `@JvmOverloads` builders + `validate()` |
| `api/Source.kt`, `api/Sink.kt`, `api/Results.kt`, `api/Progress.kt`, `api/Exceptions.kt`, `api/Enums.kt` | public value types (as §1.5) |
| `engine/ConversionEngine.kt` | end-to-end orchestration: probe → materialize → payload prepare → fonts.conf → execute (in-proc/isolated) → copy out → cleanup; phase progress weights; typed error mapping |
| `engine/EngineEnvironment.kt` | seam over `Context` (`filesDir`, `noBackupFilesDir`, `cacheDir`, `nativeLibraryDir`, `assets`) so JVM tests inject fakes |
| `engine/EngineLoader.kt` | `System.loadLibrary` order (payload then bridge), ABI check, `EngineNotInstalledException` |
| `engine/NativeExecutor.kt` | single daemon thread + serialized submission, `Future` timeout, cancel flag |
| `engine/InProcessEngine.kt` / `engine/IsolatedEngine.kt` | the two backends behind `EngineBackend` |
| `engine/AidlEngineClient.kt` | bind/unbind, `linkToDeath`, password round-trip, progress bridge, cancel |
| `nativebridge/LokJni.kt`, `NativeCallbackImpl.kt`, `LokResult.kt` | JNI declarations + callback implementation + code mapping |
| `isolated/ConversionWorkerService.kt`, `isolated/ConversionRequest.kt`, `isolated/WorkerWatchdog.kt` | worker process entry point, job registry, timeout/cancel kill |
| `runtime/RuntimeAssetManager.kt`, `PayloadSource.kt`, `PayloadManifest.kt` | extraction, integrity, version invalidation, `runtimeDir` support |
| `fonts/FontConfigGenerator.kt`, `FontPack.kt` | `fonts.conf` generation (aliases + `<dir>`s + cachedir), font presence checks |
| `pdf/PdfExportFilterData.kt` | typed options → verified FilterData JSON (string building, no JSON lib) |
| `pdf/PdfProbe.kt` | minimal PDF inspect: `%PDF-` header, `/Encrypt` presence, `/P` value, page count via `/Type /Page` scan (used by tests + `ConversionResult.pageCount`) |
| `probe/FormatDetector.kt`, `EncryptionProbe.kt`, `CfbView.kt`, `ZipView.kt`, `EncryptionScheme.kt` | pure header probe (L1) |
| `internal/FileUrls.kt`, `TempFiles.kt`, `UriResolver.kt`, `ByteSize.kt` | URL encoding, job temp dirs, `ContentResolver` copy, size formatting |

### 2.6 `:native-mock` (Android library, not published — androidTest only)

| File | Purpose |
|:---|:---|
| `native-mock/build.gradle.kts` | `com.android.library`, CMake target `mock_lok` from `native/mock-lok/src/lok_mock.cpp`, vendored headers, `abiFilters` matching payload, `packaging` to survive into androidTest APK |
| `native-mock/src/main/AndroidManifest.xml` | empty |

### 2.7 `:fixtures` (pure JVM, not published)

| File | Purpose |
|:---|:---|
| `fixtures/build.gradle.kts` | `kotlin("jvm")` 17; `implementation(poi, poi-ooxml)`; task `exportFixtures` → `build/fixtures/` (plain + encrypted `.docx/.xlsx/.pptx/.doc/.xls/.ppt`) |
| `fixtures/src/main/kotlin/.../FixtureWriter.kt` | POI-based writer: docx (3 headings, table, image), xlsx (2 sheets, formats), pptx (2 slides), doc/xls/ppt; encrypted variants via `Biff8EncryptionKey` / OOXML `Encryptor` (agile AES + standard) |
| `fixtures/src/main/kotlin/.../MiniContainers.kt` | hand-built tiny CFBF/ZIP blobs for *probe* edge cases (wrong magic, truncated, `EncryptionInfo` only, FILEPASS-only, zero-byte) |
| `fixtures/src/main/kotlin/.../ExportTask.kt` | copies fixtures into `office2pdf/build/generated/fixtures` (androidTest assets) and `sample/src/main/assets/samples` |

### 2.8 `:sample` (Compose app, `com.office2pdf.sample`)

| File | Purpose |
|:---|:---|
| `sample/build.gradle.kts` | `com.android.application` + compose plugin; `implementation(project(":office2pdf"))`; `minifyEnabled` release profile for the R8 gate |
| `sample/src/main/AndroidManifest.xml`, `res/xml/file_paths.xml` | activity + `FileProvider` (`cache-path`), `ACTION_OPEN_DOCUMENT` MIME list |
| `sample/src/main/kotlin/.../MainActivity.kt` | Compose host, SAF picker, settings sheet |
| `sample/src/main/kotlin/.../ConvertViewModel.kt` | state machine `Idle→Probing→PasswordRequired→Preparing→Converting→Done/Error`, cancel, password retry count |
| `sample/src/main/kotlin/.../ui/HomeScreen.kt` | engine status banner (`EngineStatus` + setup hint), document card, bundled samples |
| `sample/src/main/kotlin/.../ui/PasswordDialog.kt` | password entry + "wrong password" retry |
| `sample/src/main/kotlin/.../ui/ProgressPanel.kt` | phase label, determinate bar (LOK indicator), cancel |
| `sample/src/main/kotlin/.../ui/PdfPreviewScreen.kt` | `PdfRenderer` pages in `LazyColumn`, page counter, share FAB |
| `sample/src/main/kotlin/.../ShareHelper.kt`, `EngineStatusProbe.kt`, `PreviewPayloadPicker.kt` | `FileProvider` share; engine diagnostics; “use payload folder from storage” dev toggle (avoids rebuilding a 200 MB APK) |
| `sample/src/main/res/values/{strings,themes}.xml` | labels, Material3 theme |

### 2.9 Tests

| File | Purpose |
|:---|:---|
| `office2pdf/src/test/kotlin/.../{FormatDetectorTest,EncryptionProbeTest}.kt` | all six formats + encrypted wrappers + junk/truncated |
| `.../PdfExportFilterDataTest.kt` | key/value mapping incl. PDF/A+encryption rejection, page-range validation |
| `.../FontConfigGeneratorTest.kt` | alias rules, dirs, escape/absolute paths, extraFontDirs |
| `.../RuntimeAssetManagerTest.kt` | extract/verify/reuse/version-bump/corrupt/atomic-marker |
| `.../EngineOrchestrationTest.kt` | phase weights, error mapping, temp cleanup, `maxInputBytes` |
| `.../ApiSurfaceJavaTest.java` | Java compile+run of builder/blocking/async/detect/engineStatus |
| `.../HostJniMockLokTest.kt` | **real JNI** against host-built `libmock_lok` |
| `.../SerializationTest.kt` | 8 concurrent conversions ⇒ mock records max concurrency 1 |
| `.../PasswordFlowTest.kt` | success / wrong×3 / abort / provider timeout |
| `office2pdf/src/androidTest/kotlin/.../{MockLokInstrumentedTest,IsolatedWorkerTest,RealPayloadIntegrationTest,FontRenderingIntegrationTest}.kt` | device gates (details §5) |

---

## 3. Implementation Steps

Phases are ordered so a **real, runnable slice exists at P4** (mock-backed conversion on an emulator) and every phase has a hard exit criterion.

### P0 — Scaffold, wrapper, toolchain (exit: `:office2pdf:assembleRelease` + `:sample:assembleDebug` green with `-Poffice2pdf.skipNative=true`)

1. Create `settings.gradle.kts` (`:office2pdf`, `:native-mock`, `:fixtures`, `:sample`), root `build.gradle.kts`, `gradle/libs.versions.toml`, `gradle.properties`, `.gitignore`, `local.properties`.
2. Generate the wrapper from the cached distribution (no wrapper jar exists in the repo):
   ```bash
   export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home
   "$HOME/.gradle/wrapper/dists/gradle-8.9-bin/"*/gradle-8.9/bin/gradle \
     wrapper --gradle-version 8.9 --distribution-type bin
   ```
3. Module skeletons: empty `:office2pdf` manifest + one placeholder Kotlin file, empty `:native-mock`/`:fixtures`, `:sample` “Hello” Compose activity.
4. **Install NDK** (blocking prerequisite, one-time, ~1 GB download):
   ```bash
   "$HOME/Library/Android/sdk/cmdline-tools/latest/bin/sdkmanager" --install "ndk;27.0.12077973"
   ```
   Record it in `README.md`; keep `-Poffice2pdf.skipNative=true` working so the JVM suite is runnable without NDK.
5. Gradle guards: `verifyPureKotlin` (fails if any file under `com/office2pdf/{probe,pdf,fonts,runtime,internal}` imports `android.`), and `verifyNativePayload` (§P4). Wire both into `check`.
6. `./gradlew :office2pdf:assembleRelease :sample:assembleDebug -Poffice2pdf.skipNative=true` must pass. If KGP rejects 8.9, switch `distributionUrl` to 8.13 (cached) and document.

### P1 — Pure-Kotlin foundation (exit: probe + serializer + fonts + asset-manager tests green)

1. `ZipView` (EOCD + central directory, name lookup only) and `CfbView` (header sanity, FAT/DIFAT walk, directory tree, `hasStream(name)`, first-N-bytes of a stream; hard caps: 4096 sectors, 10 000 dir entries, cycle detection).
2. `FormatDetector` + `EncryptionProbe` per §1.5 table; extension- and name-independent; `EncryptionScheme` enum (`AGILE, STANDARD, WORD_RC4, WORD_CRYPTOAPI, EXCEL_XOR, EXCEL_RC4, EXCEL_CRYPTOAPI, PPT_CRYPTOAPI, UNKNOWN`).
3. `PdfExportFilterData` — ordered, deterministic JSON (keys sorted, strings JSON-escaped manually; no dependency), `validate()` before serialization.
4. `FontConfigGenerator` — emits the `<dir>` list (payload `fonts/`, `user/fonts/`, `/system/fonts`, each `extraFontDirs`), `<cachedir>`, and **strong-binding** alias rules:
   ```xml
   <match target="pattern"><test name="family" compare="eq"><string>Calibri</string></test>
     <edit name="family" mode="assign" binding="strong"><string>Carlito</string></edit></match>
   ```
   for Calibri→Carlito, Cambria→Caladea, Arial→Liberation Sans, Times New Roman→Liberation Serif, Courier New→Liberation Mono (+ `Liberation Sans Narrow`, `Segoe UI`→Noto/Roboto fallback, CJK/RTL fallbacks).
5. `PayloadManifest` + `RuntimeAssetManager` (extract → tmp dir → verify sizes+sha256 → `.ready` → `renameTo`; `runtimeDir` validation path; version stamp = `libVersion/payloadHash`).
6. Run `verifyPureKotlin`.

### P2 — JNI bridge + mock (exit: `HostJniMockLokTest` green on the JVM, no NDK needed)

1. Vendor the four headers into `src/main/cpp/lok_headers/` (byte-identical, hash recorded).
2. `lok_api` (dlopen/dlsym + fallback), `lok_engine` (singleton, callbacks, password, saveAs, errors, recursive mutex, cancel flag), `jni_bridge` (attach/global ref/env/URL encoding/exception mapping).
3. `native/mock-lok/src/lok_mock.cpp`: fills both klass structs **in declaration order** with `nSize = sizeof(struct)`; behaviour by input filename token — `plain` (writes a 2-page minimal PDF), `encrypted` (emits `DOCUMENT_PASSWORD`, validates `"secret"`, re-emits on mismatch, fails after 3), `echo` (writes the received FilterData JSON into the PDF comment), `progress` (START/SET_VALUE 0→100/FINISH), `error` (sets error, returns null), `crash` (`std::abort()`), `hang` (`sleep` loop). Also records a machine-readable `mock-calls.json` (call order, max concurrency, received options) next to the output.
4. `native/host-cmake/CMakeLists.txt`; Gradle `buildHostJni` task:
   ```bash
   "$HOME/Library/Android/sdk/cmake/3.22.1/bin/cmake" -S native/host-cmake -B office2pdf/build/host-jni \
     -DCMAKE_CXX_COMPILER=/usr/bin/clang++ -DJAVA_HOME="$JAVA_HOME" -DCMAKE_BUILD_TYPE=Release
   ```
   `testDebugUnitTest` depends on it; tests read `-Doffice2pdf.hostJniDir=…`.
5. `HostJniMockLokTest`: open → convert → assert PDF bytes, call order, FilterData echo, password success/wrong/abort, error text, version, close; `SerializationTest` and `PasswordFlowTest` on top.

### P3 — Android bridge + mock on device (exit: emulator instrumented mock test green; AAR contains `liboffice2pdf_jni.so`)

1. Wire `externalNativeBuild` (CMake 3.22.1, `ndkVersion 27.0.12077973`, `abiFilters` from `office2pdf.payloadAbis`), `-Werror` clean, symbol visibility `office2pdf_jni` only exported JNI names.
2. `:native-mock` produces `libmock_lok.so` for the same ABIs; `office2pdf` `androidTestImplementation(project(":native-mock"))`.
3. `MockLokInstrumentedTest`: `System.loadLibrary("mock_lok")` + inject `LibreOfficeLibrary("mock_lok")`, run a conversion against `cacheDir` files, assert PDF + `mock-calls.json`.
4. Verify with `unzip -l office2pdf-release.aar` that `jni/<abi>/liboffice2pdf_jni.so` exists and that `liboffice2pdf_jni.so` has **no** `DT_NEEDED` on `liblo-native-code.so`.

### P4 — Native payload pipeline (exit: `fetch-payload.sh` + `install-payload.sh` reproduce the payload; `verifyNativePayload` green; `RealPayloadIntegrationTest` green on the emulator)

1. `native/payload.properties` — pin `versionCode=135` (arm64-v8a) plus the other three after mapping ABI→versionCode by inspecting `lib/` in each APK; pin APK `sha256`.
2. `fetch-payload.sh`: resumable `curl`, sha256 gate, selective `unzip`, **normalize** (`assets/program`+`assets/unpack/program`→`program/`, `assets/share`→`share/`, `assets/unpack/etc`→`etc/`, `assets/unpack/user`→`user/`), drop upstream `libc++_shared.so`, then `emit-manifest.sh`.
3. `verify-payload.sh`: required 14 libs, ELF `e_machine` per ABI (0xB7 AArch64, 0x28 ARM, 0x3E x86-64), `PT_LOAD.p_align >= 0x4000`, and **rc-file path-leak scan** (`grep -R` for `/build/`, `/home/`) — patch `program/*rc` if absolute paths were baked in.
4. Gradle `verifyNativePayload` (Kotlin task, also parses ELF headers) gating `assembleRelease` unless `-Poffice2pdf.allowThinAar=true`.
5. `RealPayloadIntegrationTest` (gated by `Assume.assumeTrue(payloadInstalled)`): convert each fixture, assert `%PDF-`, page counts via `PdfProbe`, and `wasEncrypted`.

### P5 — Kotlin engine (exit: in-process conversions work end-to-end with the real payload; engineStatus accurate)

1. `EngineLoader` (load order, ABI/`PayloadAbi` checks, `EngineNotInstalledException` with an actionable message pointing at `native/scripts/install-payload.sh`).
2. `ConversionEngine` pipeline + progress weighting (`prepare 0–10`, `load 10–60` (LOK indicator mapped), `export 60–95`, `finish 95–100`), temp-dir lifecycle, `maxInputBytes`.
3. `NativeExecutor` + password plumbing (`inputPassword` first, then `passwordProvider(attempt)`, then abort), `warmUp` (open engine + a no-op 1-page document? — no: `warmUp` = payload prepare + `nativeOpen` only), `engineStatus`.
4. Typed mapping of `LokResult` + `nativeError()` text; `PdfProbe`-based page count.

### P6 — Isolation (exit: crash/timeout/cancel tests green; host app survives)

1. AIDL + `ConversionWorkerService` (`:office2pdf_worker`, `exported=false`, per-job registry, `WorkerWatchdog` enforcing `timeoutMs` and cancel by `Process.killProcess(Process.myPid())`).
2. `AidlEngineClient`: bind, `linkToDeath` → `ConversionException("worker died")`, PFD plumbing, password round-trip (`providePassword`), progress relay.
3. Tests (`IsolatedWorkerTest`): `crash` doc returns failure without killing the test process and the next conversion succeeds; `hang` doc → `ConversionTimeoutException` within `timeout + 2 s`; cancel → `ConversionCancelledException` < 1 s.

### P7 — Public API polish & packaging (exit: `publishToMavenLocal`, R8-clean minified build, `consumer-rules.pro` verified)

1. Final API shape, KDoc, `@JvmStatic/@JvmOverloads`, `ApiSurfaceJavaTest.java`.
2. `consumer-rules.pro`; `:sample` release with `minifyEnabled true`; assert `build/outputs/mapping/release/seeds.txt` keeps API/native/AIDL/service classes.
3. `maven-publish` (`com.office2pdf:office2pdf:1.0.0`, POM Apache-2.0, sources jar); AAR contains `NOTICE`, `MPL-2.0.txt`, `consumer-rules.pro`.
4. README/docs: Kotlin & Java usage, password/PDF options, payload provisioning, ABI splits, Play Feature Delivery for the *data* assets, R8, size expectations.

### P8 — Sample app (exit: full manual walkthrough on `Pixel_9_API_35`)

SAF picker → probe badge → password dialog w/ retry → progress/cancel → `PdfRenderer` preview → share; engine-status banner with the exact provisioning command when payload is missing; dev “attach payload folder” toggle.

### P9 — Docker cross-build recipe (exit: `docker build` succeeds and `configure` stage completes; full build documented as long-running)

`Dockerfile.lo-android` + `build-lo-android.sh` per §2.2; CI-able smoke = build image + `./autogen.sh … --help`/`configure --dry-run` equivalent, full `make` documented (1–3 h, ~200 GB).

### P10 — Final verification sweep

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home
./gradlew :office2pdf:testDebugUnitTest                     # JVM suite incl. host-JNI mock
./gradlew :fixtures:exportFixtures                          # regenerate fixtures
./gradlew :office2pdf:assembleRelease :sample:assembleRelease :sample:assembleDebug
./gradlew :office2pdf:verifyNativePayload :office2pdf:publishToMavenLocal
./gradlew check                                             # + verifyPureKotlin
./gradlew :office2pdf:connectedDebugAndroidTest             # emulator gate (mock + real payload)
```

---

## 4. Acceptance Criteria

| ID | Criterion (verifiable) | Source |
|:--|:---|:---|
| **AC-1** | `./gradlew :office2pdf:assembleRelease :sample:assembleDebug` succeeds on JDK 17 / Gradle 8.9 / AGP 8.7.3 / `compileSdk 35` / NDK 27.0.12077973; the produced `office2pdf-release.aar` contains `jni/<abi>/liboffice2pdf_jni.so`, `consumer-rules.pro`, `NOTICE`, `MPL-2.0.txt`. | DoD-1, FR-9, FR-13 |
| **AC-2** | `liboffice2pdf_jni.so` links **no** LibreOffice symbol: `readelf -d`/`nm` show no `DT_NEEDED` on `liblo-native-code.so` and no undefined `libreofficekit_*`; the bridge resolves `libreofficekit_hook_2` at runtime via `dlopen`/`dlsym` (proved by the mock test, which supplies a differently-named library). | FR-9 |
| **AC-3** | Host JVM test (`HostJniMockLokTest`) performs a full conversion through the real JNI bridge + `libmock_lok` and asserts: PDF bytes produced, exact call order (`registerCallback → setOptionalFeatures → documentLoadWithOptions → saveAs → destroy`), `getVersionInfo` string, clean `nativeClose`. | DoD-4 |
| **AC-4** | Password matrix: correct password succeeds; wrong password retried `maxPasswordAttempts` times then `InvalidPasswordException`; provider returning `null` → `PasswordRequiredException`; provider that blocks longer than `passwordWaitMs` → `PasswordRequiredException` with no deadlock (test completes < 2 s of the wait). | FR-4, FR-5 |
| **AC-5** | `PdfExportOptions` → `saveAs` FilterData is byte-identical to the expected JSON (mock `echo` mode records it): includes `EncryptFile`, `DocumentOpenPassword`, `PermissionPassword`, `Printing`, `Changes`, `EnableCopyingOfContent`, `EnableTextAccessForAccessibilityTools`, `UseTaggedPDF`, `SelectPdfVersion`, `Quality`, `MaxImageResolution`, `ReduceImageResolution`, `PageRange`, `IsAddStream`, `ExportBookmarks`. | FR-6 |
| **AC-6** | `SelectPdfVersion` integer mapping matches LO exactly (0/1/2/3/4/15/16/17/20); requesting PDF/A together with any password/permission throws `InvalidPdfExportOptionsException` (LO silently disables encryption). | FR-6 |
| **AC-7** | Progress: LOK status-indicator callbacks produce a monotonic 0→100 sequence plus phase labels; a conversion never reports a lower percent than a previous event; final event is 100. | FR-6, FR-12 |
| **AC-8** | `LOK_CALLBACK_ERROR` JSON and `getError()` text are both preserved in the thrown exception message; a `null` document with empty error maps to `CorruptedDocumentException`, not a generic failure. | FR-5 |
| **AC-9** | `detect()` classifies all six formats and the encrypted-OLE2 wrapper from bytes alone (no file name/extension, no native load); garbage/truncated input → `OfficeFormat.UNKNOWN` and `UnsupportedFormatException` on convert. | FR-1, FR-2 |
| **AC-10** | `isEncrypted()` returns `NONE` / `REQUIRED(scheme)` for every plain/encrypted fixture pair, distinguishing agile vs standard vs Word RC4/CryptoAPI vs Excel XOR/RC4/CryptoAPI vs PPT CryptoAPI; it performs **no** native call (asserted with a loader spy) and completes in < 50 ms for a 5 MB document. | FR-2 |
| **AC-11** | `fonts.conf` contains `<dir>` entries for payload fonts, caller `extraFontDirs`, and `/system/fonts`; contains strong-binding aliases Calibri→Carlito, Cambria→Caladea, Arial→Liberation Sans, Times New Roman→Liberation Serif, Courier New→Liberation Mono; is valid XML and passes `fc-validate`-equivalent structural checks. | FR-7 |
| **AC-12** | Asset extraction: first `warmUp` extracts + writes `.ready` last; second call does not re-extract (mtime/IO spy); a bumped `libVersion` or payload hash re-extracts into a new dir; a corrupted file fails verification and triggers re-extraction; a pre-populated `runtimeDir` is used without extraction. | FR-8 |
| **AC-13** | `engineStatus()` returns `READY` / `NEEDS_EXTRACTION` / `PAYLOAD_MISSING` / `ABI_UNSUPPORTED` correctly (tested by hiding `liblo-native-code.so` and by faking an unsupported ABI), and `convert` throws `EngineNotInstalledException` whose message names the missing file and the fix. | FR-5, FR-13 |
| **AC-14** | All LOK calls are serialized: 8 concurrent `convert` calls never overlap in native code (mock records max concurrency 1) and all 8 succeed. | FR-10 |
| **AC-15** | Isolated mode: a `crash` document kills only `:office2pdf_worker`; the host test process survives and the next conversion succeeds. | FR-10 |
| **AC-16** | Isolated mode: a `hang` document surfaces `ConversionTimeoutException` within `timeout + 2 s` and the worker process is gone (`pid` no longer alive). | FR-10 |
| **AC-17** | Cancel: isolated cancel surfaces `ConversionCancelledException` in < 1 s and kills the worker; in-process cancel throws at the next phase boundary and never leaves a partial output file in the sink (sink is only written after success). | FR-10 |
| **AC-18** | All `OfficeSource`s (File, ByteArray, Stream, `content://` Uri) and all sinks (File, `OutputStream`, ByteArray) round-trip; `maxInputBytes` violation throws before any native call; non-ASCII/spaced paths convert successfully (URL encoding). | FR-3 |
| **AC-19** | Real-payload integration (gated on payload presence): `.docx`, `.xlsx`, `.pptx`, `.doc`, `.xls`, `.ppt` + encrypted variants each produce a PDF starting with `%PDF-` whose page count matches the document; encrypted inputs report `wasEncrypted = true`. | DoD-3, FR-4 |
| **AC-20** | Encrypted PDF output validated with PDFBox (test-only): opens with the user password, fails without it, `/P` bits match the requested permissions, `/Encrypt` present, and content matches the unencrypted twin export. | FR-6 |
| **AC-21** | API is Java-usable: `ApiSurfaceJavaTest.java` compiles and runs against the library (builder options, `convertBlocking`, `convertAsync`, `Cancellable.cancel`, `detect`, `engineStatus`, typed `catch`). | FR-12, DoD-2 |
| **AC-22** | `consumer-rules.pro` is packaged in the AAR; a `minifyEnabled true` `:sample:assembleRelease` keeps `Office2Pdf`, exceptions, `native <methods>`, AIDL stubs and the worker service (verified in `seeds.txt`/`mapping.txt`). | FR-13 |
| **AC-23** | `publishToMavenLocal` publishes `com.office2pdf:office2pdf:1.0.0` (AAR + sources jar, POM Apache-2.0) and a consumer build using the Maven coordinate compiles. | FR-13 |
| **AC-24** | `verifyNativePayload` fails when the payload/ABI is missing and passes when present (libs, ELF machine, 16 KB `p_align`, manifest, fonts, NOTICE); it also rejects an ABI that is not in `office2pdf.payloadAbis`. | FR-11 |
| **AC-25** | `native/scripts/fetch-payload.sh` + `install-payload.sh` reproduce a working payload from the pinned upstream APK (sha256-gated, idempotent, `--abi` scoped), and `native/docker` builds an image whose `configure` stage completes. | FR-11, DoD-5 |
| **AC-26** | `:sample` performs: SAF picker → format/encryption badge → password dialog with retry → progress + cancel → `PdfRenderer` preview → share; engine-status banner shows the provisioning command when the payload is absent. | FR-14 |
| **AC-27** | `README.md` + `docs/` cover Kotlin & Java integration, payload provisioning (APK extract / Docker build / BYO), ABI splits & Play delivery, R8 rules, licensing/attribution, and explicit size numbers. | DoD-6 |

---

## 5. Test Strategy

Tests stay proportional: one focused class per contract, no permutation tables beyond the enumerated format/cipher matrix (which is requirement-driven), no redundant re-testing of upstream behaviour.

### 5.1 Fixtures (`:fixtures`, build-time, never committed)

| Fixture | Purpose |
|:---|:---|
| `plain.{docx,xlsx,pptx,doc,xls,ppt}` | minimal real documents for probe + real-payload integration |
| `enc-agile.{docx,xlsx,pptx}`, `enc-standard.{docx,xlsx,pptx}` | OOXML agile (AES-128/SHA-1) and standard encryption |
| `enc-rc4.doc`, `enc-cryptoapi.{doc,xls,ppt}`, `enc-xor.xls` | legacy encryption (POI `Biff8EncryptionKey`; commit a pre-built blob only for a variant POI cannot write, documented in `fixtures/README.md`) |
| `MiniContainers` (in-code blobs) | magic-only CFBF, truncated ZIP/EOCD, `EncryptionInfo`-only CFBF, FILEPASS-only BIFF, zero-byte |

### 5.2 JVM unit tests (`office2pdf/src/test`)

| Class | High-signal assertions |
|:---|:---|
| `FormatDetectorTest` | 6 formats + encrypted wrapper + junk/truncated; ignores extension/name |
| `EncryptionProbeTest` | plain vs encrypted pairs; scheme naming; no-clone/limit-safety on adversarial CFBF (cycle, huge FAT) |
| `PdfExportFilterDataTest` | exact key set/values; PDF/A+encryption rejection; page-range validation; empty options → `{}` only |
| `FontConfigGeneratorTest` | 5 alias rules present as strong bindings; dirs + cachedir; XML escaping; extraFontDirs order |
| `RuntimeAssetManagerTest` | extract/verify/reuse/version-bump/corrupt/`runtimeDir`/interrupted extraction leaves no `.ready` |
| `EngineOrchestrationTest` | phase weights monotonic; temp cleanup on success/failure/cancel; `maxInputBytes`; error→exception mapping table |
| `HostJniMockLokTest` | real JNI: open/convert/close, call order, echo of FilterData, version, error text |
| `SerializationTest` | 8 threads → native concurrency 1, all succeed |
| `PasswordFlowTest` | correct/wrong×3/abort/provider-timeout |
| `ApiSurfaceJavaTest.java` | Java interop: builder, blocking, async+cancel, exceptions |
| `PdfProbeTest` | `%PDF-`, `/Encrypt`, page count on synthetic + mock outputs |

### 5.3 Instrumented (`office2pdf/src/androidTest`, emulator `Pixel_9_API_35`)

| Class | Assertions |
|:---|:---|
| `MockLokInstrumentedTest` | NDK bridge + mock `.so`: conversion, password, progress, error codes |
| `IsolatedWorkerTest` | crash isolation, hard timeout, fast cancel, password round-trip across processes |
| `RealPayloadIntegrationTest` (`@LargeTest`, `Assume.assumeTrue(engineStatus == READY)`) | 12 fixture conversions, page counts, `wasEncrypted`, elapsed budget (< 20 s/doc debug, informational) |
| `FontRenderingIntegrationTest` (gated) | converts a Calibri/Arial/Times doc; extracted PDF font names contain `Carlito`/`LiberationSans`/`LiberationSerif` (via `PdfProbe` `/BaseFont` scan) — proves the alias pipeline works on device |

### 5.4 Commands

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home

# Fast loop (no NDK, no payload)
./gradlew :office2pdf:testDebugUnitTest --tests "com.office2pdf.probe.*" \
                                     --tests "com.office2pdf.pdf.*" \
                                     --tests "com.office2pdf.fonts.*" \
                                     --tests "com.office2pdf.runtime.*"

# JNI coverage (host dylib; no NDK)
./gradlew :office2pdf:testDebugUnitTest --tests "com.office2pdf.nativebridge.*"

# Build gates
./gradlew :office2pdf:assembleRelease :sample:assembleDebug :office2pdf:verifyNativePayload
./gradlew :office2pdf:publishToMavenLocal
./gradlew check

# Device gates
./gradlew :office2pdf:connectedDebugAndroidTest
./gradlew :office2pdf:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=...RealPayloadIntegrationTest
```
A **full** JVM sweep is warranted once per phase because the engine/error/progress contracts are shared by all formats; during iteration, targeted `--tests` runs are expected. Instrumented tests run only when the native/payload layer changed.

---

## 6. Risks & Open Questions

### 6.1 Technical risks

| # | Risk | Sev | Mitigation |
|:--|:---|:--|:---|
| **R1** | **Payload size is brutal and verified**: 187 MB `.so` (67.5 MB deflated), 195 MB libs, +18 MB data assets per ABI. A 3-ABI AAR would be ~600 MB. | High | One ABI per artifact (`arm64-v8a` default), `.so` never committed, `verifyNativePayload` gate, Play ABI splits/Feature Delivery guidance, explicit numbers in README, `allowThinAar` for library-only consumers. Product must accept ~215 MB installed footprint (OQ-2). |
| **R2** | **Payload provenance/licensing**: the F-Droid artifact is a third-party build of LibreOffice (MPL-2.0 core + LGPLv3 parts + OFL fonts). Redistribution needs NOTICE + source availability, and the build is not byte-reproducible by us. | High | Ship `NOTICE` + `MPL-2.0.txt` + source-offer URL (TDF git + F-Droid build metadata + exact versionCode); document that the *release* recommendation is a self-built payload via `native/docker` for provenance; `verify-payload.sh` asserts NOTICE presence. |
| **R3** | **Asset path assumptions**: LO's `program/*rc` files may embed absolute build paths; `install_path` layout must match what the payload expects after we normalize `assets/program` + `assets/unpack/program`. | High | `verify-payload.sh` greps for `/build/`-style prefixes and the integration test proves `documentLoadWithOptions` succeeds on a real doc; fallback = rewrite `rc` files during staging (documented patch step). |
| **R4** | **16 KB page size** (Android 15 requirement, and some API 35 images): upstream payload may be 4 KB-aligned. | High | Explicit `p_align >= 0x4000` check in both verify scripts; if it fails, either require a self-built r27 payload or document arm64-only-on-4 KB-devices limitation. |
| **R5** | **In-process hang cannot be interrupted.** A blocking `saveAs` on a pathological document freezes the engine thread forever. | High | `ISOLATED` mode with watchdog kill; `AUTO` may pick isolated when the app opts in; documented explicitly; `conversionTimeoutMs` in-process = fail-fast for subsequent jobs + engine marked poisoned and re-opened. |
| **R6** | **Lost-update/`libc++` duplication** or `jniLibs` merge conflicts (`libc++_shared.so` from payload vs NDK). | Med | Staging script drops upstream `libc++_shared.so`; `pickFirsts` safety net; `verifyNativePayload` asserts exactly one copy per ABI. |
| **R7** | **`embedStandardFonts` FilterData key could not be confirmed** in `filter/source/pdf/pdfexport.cxx` (master, 7-6, 24-2, 25-2): the other 19 keys are verified. | Med | Builder verifies against the bundled payload (`strings liblo-native-code.so \| grep -i EmbedStandardFonts`); if absent, the option is documented as advisory (LO ignores unknown FilterData keys) and the integration test asserts embedded fonts by inspecting `/BaseFont` names. See OQ-8. |
| **R8** | **Mock drift**: mock struct layout could diverge from the real engine (e.g. `nSize` handling) and give false confidence. | Med | Mock compiled against the *vendored upstream headers*; `nSize` set to `sizeof`; real-payload integration test is the counter-check that runs whenever payload is present. |
| **R9** | **POI cannot emit every encrypted variant** (e.g. PPT CryptoAPI, OOXML agile write). | Med | Verify in P1 spike; any missing variant is committed as a small pre-built fixture generated once by a documented script (`fixtures/README.md`), and the real-payload test still exercises LO's own decryption. |
| **R10** | **Fidelity gaps are now LO's gaps, not ours**: missing CJK/RTL fonts, WMF/EMF, exotic chart types; LO also differs from MS Office in some pagination edge cases. | Med | Bundle metric fonts + Android `/system/fonts` (Noto CJK) in `fonts.conf`; `extraFontDirs` for corporate fonts; documented fidelity statement in `docs/limitations.md`; a `golden/` page-count sanity set per fixture. |
| **R11** | **First-run latency**: engine init + 18 MB extraction + 187 MB `.so` load can take seconds. | Med | `warmUp()` API, extraction off the main thread, `.so` load done once, `console`-style progress; README guidance to call `warmUp` at app start. |
| **R12** | **R8 stripping** JNI natives, AIDL stubs, service, or exception classes. | Med | `consumer-rules.pro` + minified `:sample:assembleRelease` gate with `seeds.txt` assertions (AC-22). |
| **R13** | **Password deadlock**: `documentLoadWithOptions` blocks the calling thread; if that is the main thread or a coroutine dispatcher point that needs the same thread pool, the app freezes. | High | All native work on the dedicated executor; `convertBlocking` documented as never-main; password provider resolved off the UI; `passwordWaitMs` bound; strict mode check (`ThreadPolicy`) in debug builds. |
| **R14** | **NDK absent today** blocks AC-1/AC-2/AC-24 until `sdkmanager` install succeeds (network + ~1 GB). | Low | Verified package exists; `-Poffice2pdf.skipNative=true` keeps P0–P2 productive; install step is explicit in P0.4. |
| **R15** | **Engine memory/OOM** on low-RAM devices (LO keeps a full document model). | Med | `maxInputBytes`, isolated process (reclaimable), `bad_alloc → ConversionException(hint=isolate)`, `trimMemory` best-effort, README guidance. |
| **R16** | **Gradle/Kotlin version friction** (KGP 2.0.21 vs Gradle 8.9). | Low | Warning tolerated; 8.13 cached fallback; do not upgrade Kotlin without checking the cache. |

### 6.2 Open questions / assumptions (for Orchestrator)

1. **Which ABIs ship in v1?** Plan defaults to `arm64-v8a` only (`office2pdf.payloadAbis`), with `armeabi-v7a`/`x86_64` supported by the same pipeline on demand. Confirm whether the deliverable must contain all three (≈600 MB AAR) or arm64 default is acceptable.
2. **Size acceptance**: single-ABI AAR ≈ 80 MB download / APK adds ~215 MB installed. Is that acceptable for the target product, or is Play Feature Delivery (data assets as an asset pack + per-ABI bundle split) a hard requirement for v1?
3. **Payload provenance for release**: is bundling the F-Droid LibreOffice Viewer payload acceptable for v1 (fast, verified, but a third-party build), with `native/docker` self-build as the later/optional path — or must release artifacts use a self-built payload (which gates release on a 1–3 h build)?
4. **Default execution mode**: `IN_PROCESS` (fast, ~no IPC) vs `ISOLATED` (safe). Plan defaults to `IN_PROCESS` with `ISOLATED` opt-in; confirm the safety/speed tradeoff.
5. **Foreground-service requirements**: isolated conversions can exceed 30 s. Should the worker be a bound service only (caller keeps a visible activity, as in the sample), or must the library also support a foreground-service path with its own notification?
6. **Package/coordinates**: assuming `com.office2pdf` namespace, `com.office2pdf:office2pdf:1.0.0`, Apache-2.0. Confirm before P7 publishing.
7. **Interactive password prompt**: the plan exposes a `suspend` `PasswordProvider` (interactive) *and* `inputPassword` (headless). Confirm the library may invoke a callback that prompts the user mid-conversion (as opposed to requiring the password up front).
8. **`embedStandardFonts`**: brief FR-6 lists “embed standard fonts”. The FilterData key could not be verified upstream. Acceptable outcome: option exists, mapped to `EmbedStandardFonts`, honoured if the bundled payload supports it, otherwise treated as advisory (LO ignores unknown keys) and documented? Or drop it from the public API and document LO's default embedding behaviour?
9. **`armeabi-v7a` reality check**: 32-bit ARM with a 187 MB engine is memory-hostile; plan recommends documenting it as “supported but not recommended”. Confirm.
10. **Legacy formats** (`.doc/.xls/.ppt`) are converted by LO; confirm v1 does not additionally require `.rtf/.odt/.ods/.odp` to be *detected* by `FormatDetector` (they will still convert if the caller passes them; only `detect()` would return `UNKNOWN`).
