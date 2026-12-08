# Native payload pipeline

The wrapper is small; the engine is not. This document explains what the payload
is, how it is acquired, normalised, verified and packaged, and how to swap in
your own build.

## What the payload contains

LibreOfficeKit's Android distribution is a shared library plus a runtime data
tree:

| Path | Contents | Packaging |
|:--|:--|:--|
| `lib/<abi>/liblo-native-code.so` | the engine (196.1 MB raw / 70.8 MB zlib-6 / 67.6 MB libdeflate-12 for arm64) | **jniLibs** |
| `lib/<abi>/lib{nss*,nspr*,sqlite3,ssl3,freebl3,softokn3,smime3,plc4,plds4}*.so` | NSS/SQLite dependencies | **jniLibs** |
| `program/` | `bootstraprc`, `services.rdb`, `sofficerc`, `unorc`, `fundamentalrc`, `versionrc` | assets (**DEFLATED**) |
| `share/` | registry, filter and config data (XML/XCD optimized) | assets (**DEFLATED**) |
| `etc/fonts/fonts.conf` | upstream Fontconfig template | `assets/unpack.pak` (Brotli-11, **STORED**) |
| `user/fonts/` | upstream Carlito, Caladea, Liberation (16 large faces subsetted) + OpenSymbol | `assets/unpack.pak` (Brotli-11, **STORED**) |

`program/` and `share/` sit at the APK asset root and are packaged **DEFLATED**
(LibreOffice 26.2 reads them through Android's `AAssetManager_open`, matching
upstream F-Droid APKs). Everything extracted into app storage at runtime
(`program/{udkapi,offapi,oovbaapi}.rdb`, `program/sofficerc`, `etc/`, `user/`,
`licenses/`) is packed as a deterministic STORED zip (`:office2pdf:packUnpackPayloadRaw`)
and solid-compressed with Brotli-11 into `assets/unpack.pak` (`:office2pdf:packUnpackPayload`,
with a DEFLATED-zip fallback when the `brotli` CLI is absent). Only `.pak` is
listed in `androidResources.noCompress` so the Brotli stream is stored verbatim
without double-compression overhead. `RuntimeAssetManager` + `AssetPayloadSource`
auto-detect Brotli vs plain zip, stream the archive once, and still verify every
entry (size + sha256) against `assets/unpack-manifest.json`.

`native/scripts/install-payload.sh` and `native/scripts/optimize-payload.py` also
prune and optimize payload content that headless conversion never reads. Each
item is device-verified; keep these lists conservative and never drop
`share/registry` core files, `share/filter`, `program/sofficerc` in `unpack/`,
or the NSS/SSL libraries:

| Step / List | Content | Why it is safe |
|:--|:--|:--|
| `UI_ONLY_ASSETS` | `share/config/images_colibre.zip` (~2.9 MB), sample LDAP/unused `.xcd` registries (`base`, `pdfimport`, `xsltfilter`, `ogltrans`, `oo-*ldap*.sample`), Impress `effects.xml`/`transitions*.xml` | nothing draws icons, runs Impress transitions, or loads Base/PDF-import headless |
| `NON_REQUIRED_FONTS` | 8 Gentium Basic/Book Basic + 4 Liberation Sans Narrow faces | not in `payload-fonts.txt`, no `fonts.conf` alias; OpenSymbol (`opens___.ttf`) + the 20 required faces are kept |
| `UNREFERENCED_APK_RDBS` | APK-side `udkapi.rdb`, `offapi.rdb`, `oovbaapi.rdb` (~1.1 MB) | `unorc`'s `UNO_TYPES` points at the extracted copies and `UNO_SERVICES` at `services.rdb` |
| `optimize-payload.py --optimize-xml` | strips `<info>` schema docs, 34 UI-only `<oor:component-data>` nodes, comments, and insignificant whitespace from `share/` `.xcd`/`.xml` (`2.18 MB -> 1.03 MB`, `-52.8%`) | headless configmgr does not read docs or toolbar/window-state UI data |
| `optimize-payload.py --subset-fonts` | moderate Unicode/OpenType subsetting on the 16 large Carlito + Liberation faces (`7.13 MB -> 3.07 MB`, `-57.0%`); Caladea + `opens___.ttf` untouched | preserves Latin/Greek/Cyrillic/symbols, hinting, font names, and exact Latin `hmtx`/`hhea`/`unitsPerEm` metrics |

`share/config/soffice.cfg` — including `modules/swriter/ui`, `modules/simpress/ui`,
`svt/ui`, `empty`, and `simpress/{styles,layoutlist,objectlist}.xml` — is **not**
prunable: removing the `.ui` files (~6 KB total deflated) makes document load
fail with `loadComponentFromURL returned an empty reference` (the failure is in
document load, not engine startup). Likewise, `assets/unpack/program/sofficerc`
(147 B) must remain in `unpack.pak` so `libreofficekit_hook($APP_DATA_DIR/program)`
finds `URE_BOOTSTRAP=file:///assets/program/fundamentalrc`.

> The AAR does **not** ship a second metric-font pack. The upstream payload
> already contains the 20 Carlito/Caladea/Liberation files the runtime requires;
> duplicating them under `assets/unpack/fonts/` only added ~15 MB to every APK.
> `native/scripts/fetch-fonts.sh` is now only needed for the OFL licence texts.

Shared libraries must live in `ApplicationInfo.nativeLibraryDir`: Android 10+
refuses to `dlopen` an executable file from the app data directory (W^X), so
extracting `.so` files at runtime is not an option. Data assets are extracted on
first use instead.

## Option A — extract the F-Droid prebuilt (default, verified)

```bash
native/scripts/fetch-payload.sh --abi arm64-v8a
```

The script reads `native/payload.properties` (versionCode + APK sha256 per ABI),
downloads the pinned APK into `native/.cache/`, verifies the checksum, extracts
only the relevant entries and normalises them into
`native/build/payload/<abi>/{lib,program,share,etc,user}`. The upstream
`libc++_shared.so` is dropped: our bridge and the payload both use the NDK's
copy, and only plain C structs cross the boundary.

Reset the pins for a new LibreOffice release:

```bash
curl -s https://f-droid.org/api/v1/packages/org.documentfoundation.libreoffice
native/scripts/fetch-payload.sh --discover     # prints ABI → versionCode
shasum -a 256 ~/Downloads/org.documentfoundation.libreoffice_<vc>.apk
```

## Option B — build from source in Docker (reproducible provenance)

```bash
native/docker/build-lo-android.sh --distro LibreOfficeAndroidAarch64
```

See `native/docker/README.md`. Expect ~200 GB of disk and 1–3 hours for a clean
build; the artifacts land in `native/build/payload/<abi>/` in the same layout, so
everything downstream is identical.

## Option C — bring your own payload

Any LibreOffice Android build that produces `liblo-native-code.so` plus the
`program/`/`share/` data tree works, as long as:

1. the `.so` files land in `office2pdf/src/main/jniLibs/<abi>/`,
2. `program/` and `share/` land at the APK asset root
   (`office2pdf/src/main/assets/{program,share}/`) and are read directly from the
   APK by LibreOffice's asset backend,
3. everything extracted at runtime (`program/*.rdb`, `etc/`, `user/`)
   lands in `office2pdf/src/main/assets/unpack/` and is listed — with path, size
   and sha256 — in `assets/unpack/manifest.json`. Gradle packs that directory
   into `assets/unpack.pak` (+ `assets/unpack-manifest.json`) for the APK; the
   raw tree itself is never packaged.

`native/scripts/emit-manifest.sh <dir> <abi> <version>` writes the manifest in
the expected shape.

## Install into the module

```bash
native/scripts/fetch-fonts.sh
native/scripts/install-payload.sh --abi arm64-v8a
```

`install-payload.sh` copies libraries to `jniLibs/` and data to `assets/`, and
copies `native/licenses/{NOTICE,MPL-2.0.txt}` into the payload so the AAR is
self-describing. Both destinations are gitignored.

## Verification

Three independent gates:

| Gate | Command | Checks |
|:--|:--|:--|
| shell | `native/scripts/verify-payload.sh` | every shipped `.so` per ABI (ELF `e_machine`, **every** `PT_LOAD p_align >= 0x4000`), manifest, fonts in `user/fonts`, notices, rc path leaks |
| Gradle payload | `./gradlew :office2pdf:verifyNativePayload` | same, plus manifest ABI must be in `office2pdf.payloadAbis` |
| Gradle artifact | `./gradlew :office2pdf:verify16KbElfAlignment` | every `.so` inside the final AAR and the sample APKs, plus `zipalign -c -P 16` on the APKs |
| runtime | `Office2Pdf.engineStatus(context)` | payload present, extracted (`NEEDS_EXTRACTION`), engine initialised, missing-file list |

`assembleRelease` depends on `verifyNativePayload`; `-Poffice2pdf.allowThinAar=true`
opts out when you intentionally build a payload-less AAR (library consumers that
inject the payload themselves). `check` depends on `verify16KbElfAlignment`
(unless a thin/skip-native build was requested).

### 16 KB page size

Android 15 devices can run with 16 KB pages, and some devices/setups only boot
with them. Every `PT_LOAD` segment of **every** shipped `.so` must have
`p_align >= 0x4000`, otherwise installation (or the compatibility check the
user hits first) reports **“ELF alignment check failed”**.

Three layers enforce it:

1. **Our bridge and mock** link with
   `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`
   (`office2pdf/src/main/cpp/CMakeLists.txt`, `native-mock/src/main/cpp/CMakeLists.txt`)
   and pass `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`. NDK r27's default is
   still 4 KB; do not remove these flags when upgrading to r28 either.
2. **The payload** (F-Droid, NDK r27-built) already reports `0x4000` on all
   payload libraries; a self-built payload must use NDK r27+ with the same flags.
3. **`verify16KbElfAlignment`** parses the program headers of every `.so` in the
   final AAR and in `sample-debug.apk`/`sample-release*.apk`, and runs
   `zipalign -c -P 16` on the APKs. `zipalign` alone is not sufficient here:
   with `useLegacyPackaging = true` the libraries are compressed and therefore
   invisible to zipalign — the ELF headers are the real gate.

`libc++_shared.so` comes from NDK r27 and already has `0x4000` alignments, as
does the Compose transitive `libandroidx.graphics.path.so`; the gate proves both
on every build rather than assuming it.

## Two payload models (and which one the F-Droid artifact needs)

LibreOffice's Android build is not a portable "copy these files anywhere" SDK.
`cppuhelper` hard-codes `file:///assets/program/unorc` on Android, so the engine
resolves its component configuration through the **APK asset backend**:

```
assets/program/*.rc, services.rdb, services/   read directly from the APK (DEFLATED)
assets/share/registry, config, filter          read directly from the APK (DEFLATED)
assets/unpack.pak                              STORED solid Brotli-11 stream of STORED zip {program/{udkapi,offapi,oovbaapi}.rdb, program/sofficerc, etc, user, licenses}
assets/unpack-manifest.json                    sha256 manifest for unpack.pak
```

The host app must initialize the Android asset bridge (`libreofficekit_initialize(dataDir,
cacheDir, apkFile, assetManager)`), which sets `APP_DATA_DIR`, parses the APK
central directory for directory listings, and hooks `AAssetManager_open` for file
reads. The libraries must be extracted (`useLegacyPackaging = true`) and mirrored
into `<dataDir>/lib` for `osl::Module`.

This is what `office2pdf` implements:

1. `native/scripts/install-payload.sh` puts `program/` + `share/` at the asset
   root and everything else in the `assets/unpack/` source tree, runs
   `optimize-payload.py` (XML/XCD + font subsetting), and emits `manifest.json`.
   Gradle packs `assets/unpack/` into the solid Brotli-11 `assets/unpack.pak`.
2. `androidResources { noCompress += listOf("pak") }` keeps only `unpack.pak`
   STORED (avoiding double-compression of Brotli-11); `program/` and `share/`
   stay DEFLATED (verified on device with LibreOffice 26.2's `AAssetManager_open`).
3. `InProcessEngine` calls `LokJni.nativeBootstrap(...)`, which resolves
   `libreofficekit_initialize` through the payload's `dlopen` handle (RTLD_LOCAL
   hides it from `RTLD_DEFAULT`) and maps the APK.
4. `mirrorLibraries()` symlinks the extracted `.so` files into `<dataDir>/lib`.

A payload built for embedding **by a different app** (e.g. with
`native/docker`, where `program/*.rc` are rewritten with absolute paths) does not
need the asset backend; `LibreOfficeRcConfig` handles that model by rewriting
`$APP_DATA_DIR` / `file:///assets` in place.

### Initialisation contract (learned the hard way)

Two details make or break the engine, and both are easy to get subtly wrong:

1. **The profile URL must be `NULL` in APK-asset mode.** `lo_initialize()` does:

   ```cpp
   if (pUserProfileUrl) {
       rtl::Bootstrap::set("UserInstallation", url);
       rtl::Bootstrap::set("BRAND_BASE_DIR", aAppURL + "/..");
   }
   ```

   Passing a profile URL overwrites `BRAND_BASE_DIR`, which
   `program/fundamentalrc` sets to `file:///assets` for the APK asset backend.
   `CONFIGURATION_LAYERS` then resolves to `<install>/../share/registry`, which
   does not exist, so the configuration is empty and LibreOffice aborts with
   `Bootstrapping exception 'cannot find /org.openoffice.Setup/L10N'` followed by
   a SIGSEGV. Upstream's `LibreOfficeKit.initializeNative` calls the **1-argument**
   `libreofficekit_hook` for exactly this reason. `LokEngine::open()` therefore
   passes `nullptr` when the profile URL is empty, and the Android path passes an
   empty profile; LibreOffice then uses `bootstraprc`'s
   `UserInstallation=file://$APP_DATA_DIR`.
2. **`libreofficekit_initialize` must be resolved through the payload's `dlopen`
   handle.** Android loads app libraries with `RTLD_LOCAL`, so
   `dlsym(RTLD_DEFAULT, …)` cannot see them; `nativeBootstrap` re-opens
   `liblo-native-code.so` with `RTLD_NOLOAD` and looks the symbol up there.

Other Android-specific requirements, all verified:

| Requirement | Why | Where |
|:--|:--|:--|
| `assets/program` + `assets/share` at the APK asset root (DEFLATED) | hard-coded `file:///assets/program/unorc`; LibreOffice 26.2 reads via `AAssetManager_open` | `install-payload.sh` |
| `assets/unpack.pak` STORED (Brotli-11) | avoids double-compression overhead on the solid Brotli-11 archive | `androidResources.noCompress += listOf("pak")` |
| `assets/unpack/program/sofficerc` extracted | `libreofficekit_hook($APP_DATA_DIR/program)` reads `sofficerc` to locate `fundamentalrc` | `install-payload.sh`, `verifyNativePayload` |
| `useLegacyPackaging = true` + `<dataDir>/lib` symlinks | `osl::Module` resolves `LO_LIB_DIR`/`URE_INTERNAL_LIB_DIR` from disk | `mirrorLibraries()` |
| `FONTCONFIG_FILE` at `<dataDir>/etc/fonts/fonts.conf` | the bootstrap adopts it if present | `libreofficekit_initialize` |
| `FONTCONFIG_FILE` overridden to `<dataDir>/fonts.conf` | generated config lives **outside** the manifest-verified tree, so verification never re-extracts | `InProcessEngine.open()` (after the bootstrap, so it wins) |
| `libreofficekit_initialize` before the hook | sets `APP_DATA_DIR`, maps the APK, builds the asset index | `LokJni.nativeBootstrap` |

### Verification (Pixel 9 API 35, payload 26.2.7.3)

| Fixture | Pages | PDF | Time |
|:--|--:|--:|--:|
| `plain.docx` | 1 | 24,571 B | 950 ms cold / 214 ms warm |
| `plain.xlsx` | 2 | 23,465 B | 153 ms |
| `plain.pptx` | 2 | 20,440 B | 285 ms |
| `plain.doc` | 1 | 11,879 B | 63 ms |
| `plain.xls` | 1 | 13,585 B | 56 ms |
| `plain.ppt` | 2 | 17,226 B | 54 ms |
| `enc-agile.docx` (password `secret`) | 1 | 24,571 B | 793 ms |

- Embedded fonts in the DOCX output: `Carlito-Regular`, `Carlito-Bold` — the
  Calibri→Carlito substitution pipeline works on device.
- Wrong password → `InvalidPasswordException`; correct password →
  `wasEncrypted = true`.
- `ExecutionMode.ISOLATED` completes a conversion through
  `:office2pdf_worker`.
- Sample app: sample → convert → `PdfRenderer` preview → share, verified by
  screenshot.

## Runtime layout on device

```
noBackupFilesDir/office2pdf/<libraryVersion>-<payloadHash8>/
├── program/  share/  etc/  user/      (from assets; user/fonts holds the fonts)
├── manifest.json     (verified payload files)
├── fonts.conf        (generated, NOT in the manifest: <dir> list + aliases)
├── fc-cache/
└── .ready            (written last)
```

`noBackupFilesDir` keeps the ~4.5 MB of extracted data assets out of cloud backup. A version
or payload-hash change extracts into a new directory and prunes the old one.

## Environment

```
SAL_USE_VCLPLUGIN=svp                      headless VCL backend
FONTCONFIG_FILE=<payload>/fonts.conf       generated config (aliases + dirs)
FONTCONFIG_PATH=<payload>/etc/fonts        upstream templates
HOME=<noBackupFilesDir>/office2pdf/profile LibreOffice user profile
TMPDIR=<cacheDir>                          engine scratch space
```

## Sizes (arm64-v8a, payload 26.2.7.3, measured)

| Item | Size |
|:--|--:|
| `liblo-native-code.so` | 196.07 MB raw, 70.78 MB zlib-6, 67.62 MB libdeflate-12 |
| Other 14 `.so` (`12 NSS/SQLite` + `liboffice2pdf_jni.so` + `libc++_shared.so`) | 8.57 MB raw, 2.67 MB libdeflate-12 |
| `assets/unpack.pak` (solid Brotli-11, STORED) | 1.59 MB (4.65 MB raw STORED zip) |
| `assets/share/*` + `assets/program/*` (DEFLATED) | 0.18 MB (3.16 MB raw) |
| `office2pdf-release.aar` | 75.69 MB (75,688,878 B) |
| `sample-release.apk` (R8-minified) | 76.60 MB (76,595,273 B) |
| `app-lite-release.apk` (R8-minified) | 75.64 MB (75,639,168 B) |
| `app-lite-release-repacked.apk` (`libdeflate -12` + `zipalign -P 16`) | 72.31 MB (72,308,295 B) |

This is why one ABI ships per artifact and why the payload is never committed.
