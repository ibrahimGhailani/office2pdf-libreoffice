# Minimal Headless LibreOfficeKit Android Cross-Build

Produces an `arm64-v8a` (16 KB ELF aligned) minimal headless LibreOfficeKit
payload targeting a **35–45 MB total APK** (well below 50 MB), with reproducible
upstream provenance from `libreoffice-26.2.7.3`.

## Files

| File | Purpose |
|---|---|
| `Dockerfile.lo-android` | `linux/amd64` Ubuntu 24.04 image with Android NDK `27.0.12077973` and lean host build tools |
| `patch-lo-minimal.py` | Idempotent upstream patches (`-Oz`, `-g0`, ThinLTO, `lld` + `--icf=all` + `--pack-dyn-relocs=android` + 16 KB `p_align`, `version.map`, ICU filtering hook, `phase1`/`phase2` `native-code.py` pruning) |
| `filter-icu-data.py` | Trims `icudtXXl.dat` via host-built `icupkg -r` (removes ~28 MB raw / ~11 MB compressed of unused locale display, collation, and mainframe charset tables) |
| `build-lo-android.sh` | End-to-end build, asset staging, ELF/symbol gate, and optional `.tar.xz` packaging (runs inside Docker or natively on an x86_64 Ubuntu host) |

## Resource Requirements

- **Architecture:** `x86_64` Linux host required (Google Android NDK r27 ships `linux-x86_64` prebuilts; do **not** run full builds under QEMU on Apple Silicon).
- **Disk:** **~35–50 GB** peak free disk space (shallow clone + tarballs + `-g0` build tree).
- **RAM:** **16–32 GB RAM** recommended (`lld` ThinLTO link peaks around ~8–14 GB; pass `--lto off` if building on an 8 GB host).
- **Time:** **~30–90 minutes** on a 16–32 vCPU `x86_64` Linux VM or large GitHub Actions runner.

## Build Profiles (`phase1` vs `phase2`)

| Profile | Command Flags | Target `liblo-native-code.so` + `.so`s | Projected APK | Notes |
|---|---|---|---|---|
| **Phase 1** (Conservative) | `--profile phase1 --crypto nss --lto off` | Keep 12 NSS/NSPR/SQLite libs, upstream `-g core -g writer -g calc -g draw` (drops `-j` & `-g edit`), `-Oz`, `--icf=all`, `--pack-dyn-relocs=android`, ICU filter | ~46.5–50.5 MB | Zero `native-code.py` constructor pruning; validates baseline fastest |
| **Phase 2** (Full Minimal, Default) | `--profile phase2 --crypto openssl --lto on` | Custom `headless_msoffice` constructor group, static OpenSSL (`--disable-nss --with-tls=openssl --enable-cipher-openssl-backend`, drops all 12 NSS/NSPR/SQLite `.so`s), ThinLTO (`-flto=thin -Oz`), `--with-locales` | **~35–45 MB** | Preserves `.docx/.doc/.xlsx/.xls/.pptx/.ppt`, encrypted OOXML/OLE2, charts, OMML equations, and PDF export |

## Option A: Docker Build (`linux/amd64` Host)

### Smoke Check

```bash
docker build --platform=linux/amd64 \
  -f native/docker/Dockerfile.lo-android \
  -t office2pdf/lo-android:26.2 \
  native/docker

docker run --rm --platform=linux/amd64 \
  -v "$PWD/.lo-src:/src" \
  office2pdf/lo-android:26.2 --check
```

### Full Phase 2 Build (Default)

```bash
mkdir -p "$PWD/native/build/payload" "$PWD/.lo-src"
docker run --rm --platform=linux/amd64 \
  -v "$PWD/native/build/payload:/out" \
  -v "$PWD/.lo-src:/src" \
  office2pdf/lo-android:26.2 \
  --profile phase2 --crypto openssl --lto on \
  --tar-out /out/lo-android-arm64-phase2.tar.xz
```

### Phase 1 Validation Build

```bash
docker run --rm --platform=linux/amd64 \
  -v "$PWD/native/build/payload:/out" \
  -v "$PWD/.lo-src:/src" \
  office2pdf/lo-android:26.2 \
  --profile phase1 --crypto nss --lto off \
  --tar-out /out/lo-android-arm64-phase1.tar.xz
```

## Option B: Native Ephemeral x86_64 Ubuntu 24.04 VM or GitHub Actions Runner

`build-lo-android.sh` runs directly outside Docker on any `x86_64` Ubuntu 24.04
runner/VM as long as `ANDROID_SDK_ROOT` and `ANDROID_NDK_HOME` (NDK `27.0.12077973`)
are set and the host packages from `Dockerfile.lo-android` are installed:

```bash
export ANDROID_SDK_ROOT=/opt/android-sdk
export ANDROID_NDK_HOME="$ANDROID_SDK_ROOT/ndk/27.0.12077973"
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64

./native/docker/build-lo-android.sh \
  --src /work/lo-src \
  --out /work/lo-out \
  --tar-out /work/lo-android-arm64-phase2.tar.xz \
  --profile phase2 \
  --crypto openssl \
  --lto on \
  --jobs "$(nproc)"
```

On GitHub Actions, either run the container step using `Dockerfile.lo-android`
or invoke `./native/docker/build-lo-android.sh` directly on an `ubuntu-24.04`
(16+ vCPU) runner, uploading `--tar-out` as a workflow artifact.

## Installing & Verifying the Resulting Payload

Extract/copy the output `<out>/arm64-v8a/` directory into
`native/build/payload/arm64-v8a/` and run:

```bash
native/scripts/install-payload.sh --abi arm64-v8a --clean
native/scripts/verify-payload.sh
./gradlew :office2pdf:verifyNativePayload :app-lite:assembleRelease
```
