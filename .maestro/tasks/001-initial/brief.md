# Task 001: LibreOfficeKit-Powered Office-to-PDF Android AAR Library & Sample App

## 1. Goal & Background
Build an on-device, zero-server-dependency Android library (packaged as an `.aar`) that replaces PDFTron (Apryse) specifically for **exact-fidelity Office-to-PDF conversion**. Host Android applications must be able to drop in the `.aar` (or Maven dependency) and convert Word, Excel, and PowerPoint files—including password-protected/encrypted documents—into PDFs that match Microsoft Office's exact visual appearance (styling, fonts, line breaks, images, floating layouts, complex tables, charts, formulas, headers/footers, slides, RTL/CJK) completely offline.

To achieve true desktop-grade visual fidelity without paying enterprise PDFTron licensing fees, the library wraps **LibreOfficeKit** (MPL-2.0, commercial-friendly) via a clean C/C++ JNI bridge, bundled Office-metric-compatible fonts, fast pure-Kotlin format/encryption pre-probing, process/thread safety, and an ergonomic Kotlin + Java Android SDK API.

## 2. Functional Requirements

### 2.1 Supported Input Formats & Fast Pre-Detection
1. **All Microsoft Office formats:** Modern OOXML (`.docx`, `.xlsx`, `.pptx`) and legacy binary OLE2 (`.doc`, `.xls`, `.ppt`), plus any other Office variants supported by LibreOfficeKit (e.g., `.rtf`, `.odt`, `.ods`, `.odp` optionally detectable).
2. **Fast pre-probe (`detect` & `isEncrypted`):** Provide fast, pure-Kotlin magic-byte and container inspection (OOXML ZIP + OLE2 CFBF `EncryptionInfo` / FIB / `FILEPASS` / `CryptSession10Container`) so callers can detect document format and whether a password is required **without initializing the heavyweight native LibreOfficeKit engine**.
3. **Input & Output sources:** Support converting from `File`, `InputStream`, `ByteArray`, and Android `Uri` (via `ContentResolver`), writing output to `File`, `OutputStream`, or `ByteArray`.

### 2.2 Encryption & Password Support
4. **Encrypted Office input:** Support password-protected `.docx`, `.xlsx`, `.pptx` (OOXML Agile & Standard encryption) and `.doc`, `.xls`, `.ppt` (legacy RC4, RC4 CryptoAPI, XOR) via LibreOfficeKit's `LOK_FEATURE_DOCUMENT_PASSWORD` / `LOK_CALLBACK_DOCUMENT_PASSWORD` / `setDocumentPassword` callback flow.
5. **Typed error handling:** Surface clean, structured exceptions for `PasswordRequiredException`, `InvalidPasswordException`, `UnsupportedFormatException`, `CorruptedDocumentException`, `ConversionCancelledException`, `EngineNotInstalledException` (if native LibreOfficeKit payload/ABI is missing), and `ConversionException`.
6. **Optional encrypted PDF output & PDF export options:** Expose LibreOfficeKit's native PDF export `FilterData` options cleanly in `ConversionOptions`, including:
   - Optional output PDF password protection (user open password, owner permission password, print/copy/modify restrictions)
   - Page range selection, PDF/A compliance option, JPEG image quality / max image DPI, tagged PDF, embed standard fonts.

### 2.3 Exact Visual Fidelity & Font Pipeline
7. **Metric-compatible Office fonts & Fontconfig:**
   - Bundle/wire open-source metric-compatible Office fonts (**Carlito** → Calibri, **Caladea** → Cambria, **Liberation Sans** → Arial, **Liberation Serif** → Times New Roman, **Liberation Mono** → Courier New) alongside Android `/system/fonts` via a generated `fonts.conf` substitution config so Word/Excel/PowerPoint pagination, line breaks, and tables match desktop Office accurately.
   - Support caller-supplied custom `.ttf`/`.otf` font directories via `ConversionOptions.extraFontDirs` so apps can supply proprietary/corporate fonts at runtime.
8. **Runtime asset extraction & caching:**
   - Automatically extract LibreOfficeKit runtime assets (`program/`, `share/`, `etc/`, `fonts/`, `fonts.conf`) from AAR assets (or an external/Play-Feature-Delivery directory via `ConversionOptions.runtimeDir`) into app `noBackupFilesDir`/`filesDir` once per library version with integrity verification and atomic marker files.

### 2.4 Native Engine Bridge, Safety & Packaging
9. **C/C++ JNI Bridge (`liboffice2pdf_jni.so`):**
   - Clean JNI wrapper using `dlopen`/`dlsym("libreofficekit_hook_2")` against LibreOfficeKit's C ABI (`LibreOfficeKit.h` / `LibreOfficeKitEnums.h`) so our JNI bridge compiles cleanly with Android NDK/CMake without requiring compile-time linking against a pre-existing 100MB `.so`.
   - Handles `lok_init`, `documentLoadWithOptions`, password callback synchronously/safely, `saveAs(..., "pdf", filterOptions)`, progress callback bridging, document destruction, and native error message capture (`getError`).
10. **Thread safety, cancellation, timeout & crash isolation:**
    - Serialize all LibreOfficeKit calls safely (LibreOfficeKit is single-instance/non-reentrant per process).
    - Support **out-of-process isolated execution** via an optional dedicated Android `:office2pdf_worker` service process (configurable: in-process vs isolated-process) so a native crash or OOM on a malformed document cannot crash the host app, and hard timeouts/cancellation can reliably terminate hung conversions.
11. **Native LibreOfficeKit Binary Pipeline (`native/`):**
    - Provide a complete, well-documented, reproducible workflow to populate `liblo-native-code.so` + runtime assets (`arm64-v8a`, `armeabi-v7a`, `x86_64`) into the AAR (both via extracting official prebuilt The Document Foundation / LibreOffice Android artifacts if available, AND via a reproducible Linux/Docker Android NDK cross-compile Dockerfile & script), plus a Gradle flag/task to verify native payload presence & ABI packaging for release AAR builds.
    - Include proper MPL-2.0 / Apache-2.0 `NOTICE` & license attribution files inside the AAR.

### 2.5 Public SDK API, AAR Packaging & Sample App
12. **Clean, ergonomic Android SDK API (`:office2pdf`):**
    - Kotlin-first `suspend` API (`Office2Pdf.convert(...)`), plus Java-friendly blocking (`convertBlocking`) and async callback (`convertAsync`) overloads (`@JvmStatic`, `@JvmOverloads`, Builder for `ConversionOptions`).
    - Explicit warm-up / pre-init hook (`Office2Pdf.warmUp(context)`) and engine diagnostics (`Office2Pdf.engineStatus(context)`).
    - Safe to invoke from any background thread; zero UI/Activity/WebView dependency.
13. **AAR distribution readiness:**
    - Produces a clean release `.aar` with `consumer-rules.pro` (preserving public API, exceptions, JNI native methods, and isolated worker service classes under R8/ProGuard).
    - Configured with `maven-publish` (`publishToMavenLocal`) and documented ABI-split / Play Feature Delivery guidance to minimize end-user APK download size.
14. **Sample Android App (`:sample`):**
    - Clean Jetpack Compose app depending on `:office2pdf`.
    - Shows native engine status (ready vs missing LibreOfficeKit payload with clear setup hint), allows picking any Office document via Storage Access Framework (`OpenDocument`), auto-detects format & encryption, prompts for password (with retry on wrong password), displays progress & cancel, and previews/shares the generated PDF using Android `PdfRenderer` + `FileProvider`.

## 3. Non-Goals / Out of Scope (v1)
- Interactive document editing, PDF annotation, form filling, or digital signatures (Office-to-PDF conversion only).
- Compiling LibreOffice's full 10M-line C++ source tree inside Gradle during routine macOS app builds (handled by the dedicated `native/` fetch/Docker pipeline instead).
- Cloud/server conversion backends.

## 4. Technical Constraints & Preferences
- **Android Compatibility:** `minSdk = 24`, `compileSdk`/`targetSdk = 35`, JDK 17, Kotlin 2.0.x, AGP 8.7.x.
- **Licensing:** Wrapper SDK is Apache-2.0; LibreOfficeKit core is MPL-2.0 (weak copyleft — safe for proprietary closed-source Android apps with license/NOTICE inclusion). Metric fonts use OFL-1.1 / Apache-2.0 (Carlito, Caladea, Liberation). No GPL/AGPL dependencies.
- **Testability without requiring a 2-hour C++ cross-compile to run CI:**
  - Pure-Kotlin format detector, encryption probe, FilterData JSON serializer, `fonts.conf` generator, asset extractor, and API/concurrency/timeout/state-machine logic must be thoroughly unit-tested on JVM.
  - The C++ JNI bridge (`liboffice2pdf_jni.so`) must compile cleanly with Android NDK/CMake and be tested end-to-end against a lightweight **mock/stub C++ LibreOfficeKit shared library** (implementing `libreofficekit_hook_2` + password callback + PDF export) in tests so JNI marshalling, password callbacks, error propagation, and cancellation are verified deterministically even when the real 100MB `liblo-native-code.so` is not yet bundled — AND provide an integration test suite that runs real end-to-end Word/Excel/PowerPoint conversions whenever the real LibreOfficeKit native payload is present!

## 5. Definition of Done
- Multi-module Gradle Android project builds cleanly (`:office2pdf:assembleRelease` produces `.aar` including compiled `liboffice2pdf_jni.so` if NDK is present or verified CMake build, `:sample:assembleDebug` compiles cleanly).
- Pure JVM unit tests pass for:
  - Format detection & encryption probing across `.docx`, `.xlsx`, `.pptx`, `.doc`, `.xls`, `.ppt` (plain & encrypted variants)
  - PDF `FilterData` JSON generation (including output PDF encryption options & permissions)
  - `fonts.conf` generation & font substitution rules (Calibri→Carlito, Cambria→Caladea, Arial→Liberation Sans, Times New Roman→Liberation Serif, Courier New→Liberation Mono)
  - Asset extraction, version invalidation, and runtime directory validation
  - Engine serialization, timeout, cancellation, password callback protocol, and Java API interoperability (`ApiSurfaceJavaTest.java`)
- JNI bridge compiles cleanly via CMake/NDK and is verified (plus mock-LOK native harness / instrumented test structure for real LibreOfficeKit conversion on device/emulator).
- `native/` pipeline provides working, verified scripts & Dockerfile for obtaining/building LibreOfficeKit Android binaries (`liblo-native-code.so` + assets) and bundling metric fonts, with clear step-by-step instructions.
- `consumer-rules.pro`, `maven-publish`, MPL-2.0/Apache-2.0 `NOTICE` files, and comprehensive `README.md` (Kotlin & Java integration, native binary provisioning, ABI splitting, R8 rules) are complete and verified.
