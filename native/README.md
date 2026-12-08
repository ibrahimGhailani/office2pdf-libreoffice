# `native/` — LibreOfficeKit payload pipeline

The engine is not committed (187 MB per ABI). This directory contains everything
needed to obtain, build, normalise, install and verify it.

```
native/
├── payload.properties        pinned APK versionCodes + sha256 per ABI
├── licenses/                 NOTICE + MPL-2.0 copied into the payload
├── scripts/
│   ├── fetch-payload.sh      download + verify + extract + normalise
│   ├── fetch-fonts.sh        OFL licence texts (payload ships the TTFs)
│   ├── emit-manifest.sh      manifest.json (path, size, sha256)
│   ├── install-payload.sh    copy into jniLibs/ + assets/
│   └── verify-payload.sh     ELF, 16 KB alignment, fonts, notices, rc leaks
├── mock-lok/                 libmock_lok: the LOK C ABI without LibreOffice
├── host-cmake/               host build of the JNI bridge for JVM tests
└── docker/                   reproducible Android cross-build
```

## Three ways to get a payload

### 1. Extract the pinned F-Droid build (fast, default)

```bash
native/scripts/fetch-payload.sh --abi arm64-v8a
native/scripts/fetch-fonts.sh
native/scripts/install-payload.sh --abi arm64-v8a
native/scripts/verify-payload.sh
```

What `fetch-payload.sh` does:

1. reads `native/payload.properties` (`abi.<abi>.versionCode`, `abi.<abi>.sha256`),
2. downloads `https://f-droid.org/repo/org.documentfoundation.libreoffice_<vc>.apk`
   into `native/.cache/` (resumable, `curl -C -`),
3. verifies the sha256 (prints and warns when the pin is empty),
4. `unzip`s only `lib/<abi>/*.so` and `assets/{program,share,unpack/*}`,
5. normalises:
   `assets/program` + `assets/unpack/program` → `program/`,
   `assets/share` → `share/`, `assets/unpack/etc` → `etc/`,
   `assets/unpack/user` → `user/`,
6. drops the upstream `libc++_shared.so` (the NDK's copy is used),
7. writes `manifest.json`.

> Provenance: this is a third-party build of LibreOffice. It is fine for
> development and for a v1 that ships the NOTICE, but the release recommendation
> is a self-built payload (option 3).

### 2. Inspect the published APKs

```bash
native/scripts/fetch-payload.sh --discover
# versionCode=132 abis: armeabi-v7a
# versionCode=133 abis: arm64-v8a
# …
```

Use the output to fill `abi.<abi>.versionCode`/`sha256` for additional ABIs.

### 3. Build from source in Docker (reproducible)

```bash
native/docker/build-lo-android.sh --distro LibreOfficeAndroidAarch64
```

See `docker/README.md` for prerequisites, disk/time expectations and how the
artifacts land in `native/build/payload/<abi>/`.

### 4. Bring your own

Any `liblo-native-code.so` + data tree works. Run `emit-manifest.sh`, then
`install-payload.sh`. See `docs/native-payload.md`.

## Script reference

| Script | Arguments | Output |
|:--|:--|:--|
| `fetch-payload.sh` | `--abi a,b` `--force` `--discover` | `native/build/payload/<abi>/` |
| `fetch-fonts.sh` | `--force` | `native/build/payload/fonts/` (OFL texts ship; the TTFs themselves are already in the payload's `user/fonts`) |
| `emit-manifest.sh` | `<dir> [abi] [version]` | `<dir>/manifest.json` |
| `install-payload.sh` | `--abi a,b` `--clean` | `office2pdf/src/main/jniLibs`, `office2pdf/src/main/assets/{program,share,unpack}` |
| `verify-payload.sh` | — | exit code + report |

`jniLibs/` and `assets/{program,share,unpack}/` are gitignored.

## `mock-lok`

`mock-lok/src/lok_mock.cpp` implements the subset of the LibreOfficeKit C ABI the
bridge uses, against the *same* vendored headers as the bridge:

| Input file name contains | Behaviour |
|:--|:--|
| `plain` | writes a 2-page PDF |
| `encrypted` | requires password `secret`, 3 attempts |
| `echo` | writes the received FilterData JSON into the PDF and `mock-calls.json` |
| `progress` | emits STATUS_INDICATOR START / 0…100 / FINISH |
| `error` | sets an error and returns no document |
| `unsupported` | sets a "no filter" error |
| `crash` | `std::abort()` (isolated-process tests) |
| `hang` | blocks forever (isolated-process tests) |

Every run writes `mock-calls.json` next to the output with the call order,
`maxConcurrency`, the received filter data and the last error. The same source
builds for the host (`native/host-cmake`) and for Android (`:native-mock`).

## `host-cmake`

Builds `liboffice2pdf_jni.dylib`/`.so` and `libmock_lok` for `testDebugUnitTest`,
so JNI marshalling, the password protocol, progress and error propagation are
covered on a laptop without the NDK or the 187 MB payload:

```bash
./gradlew :office2pdf:buildHostJni
```
