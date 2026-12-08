# office2pdf-libreoffice

On-device Android Archive (`.aar`) library wrapping LibreOfficeKit (C++17 JNI bridge) to convert `.docx`/`.doc`/`.xlsx`/`.xls`/`.pptx`/`.ppt` (including encrypted files) to PDF completely offline.

## Stack & Modules
- Kotlin 2.0.21 + C++17 JNI (CMake 3.22.1, NDK `27.0.12077973`), Android `minSdk 24` / `targetSdk 35`, Gradle 8.9, AGP 8.7.3, JDK 17 (`/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home`).
- `:office2pdf` (published AAR), `:sample` (Compose demo), `:app-lite` (framework Views/XML small APK), `:fixtures` (POI corpus), `:native-mock` (`libmock_lok.so`), `native/` (payload scripts & CMake).

## Commands
```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home

./gradlew :office2pdf:assembleRelease :sample:assembleDebug      # AAR + demo
./gradlew :sample:assembleRelease :app-lite:assembleRelease      # R8-minified apps
./gradlew check                                                  # unit tests + lint + verifyPureKotlin + 16 KB ELF gate
./gradlew :office2pdf:buildHostJni && ./gradlew :office2pdf:testDebugUnitTest
./gradlew :office2pdf:verifyNativePayload                        # payload/ELF/16KB/fonts
./gradlew :office2pdf:connectedDebugAndroidTest                  # emulator Pixel_9_API_35
```
- Fast Kotlin-only build: `-Poffice2pdf.skipNative=true -Poffice2pdf.allowThinAar=true`.

## Key Contracts
- No link-time dependency on LibreOfficeKit (`dlopen`/`dlsym`); all native work serialized on `NativeExecutor`; 16 KB ELF page alignment required on every `.so`.
- `assets/program` and `assets/share` live at the APK asset root (DEFLATED; LibreOffice 26.2 reads them via `AAssetManager_open`); solid Brotli-11 `assets/unpack.pak` stays STORED (`noCompress += listOf("pak")`) and carries `program/{udkapi,offapi,oovbaapi}.rdb`, `program/sofficerc`, `etc/`, `user/fonts/`, and `licenses/`; `share/config/soffice.cfg` (including `*/ui`) is NOT prunable.
- See `.maestro/project.md` and `docs/native-payload.md` for full payload and JNI contracts.
