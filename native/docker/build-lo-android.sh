#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Cross-builds a minimal headless LibreOfficeKit for Android inside Docker or
# natively on an x86_64 Ubuntu VM / GitHub Actions runner, then stages:
#
#   <out>/<abi>/lib/*.so
#   <out>/<abi>/{program,share,etc,user}/
#   <out>/<abi>/manifest.json
#
# Examples:
#   build-lo-android.sh --profile phase2 --crypto openssl --lto on
#   build-lo-android.sh --src /tmp/lo-src --out /tmp/lo-out --tar-out lo-arm64.tar.xz
#   build-lo-android.sh --check

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PATCH_SCRIPT="$SCRIPT_DIR/patch-lo-minimal.py"
FILTER_SCRIPT="$SCRIPT_DIR/filter-icu-data.py"

DISTRO="LibreOfficeAndroidAarch64"
ABI=""
SRC_DIR="/src"
OUT_DIR="/out"
TAR_OUT=""
PROFILE="phase1"
CRYPTO="openssl"
LTO="on"
LOCALES="en de fr es pt it ru ar tr zh ja ko"
KEEP_CJK_BRKITR=0
JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)"
TAG="libreoffice-26.2.7.3"
CHECK_ONLY=0
PATCH_ONLY=0
USE_CCACHE="auto"

usage() {
    cat <<'USAGE'
Usage: build-lo-android.sh [options]

  --distro NAME        LibreOffice distro config (default: LibreOfficeAndroidAarch64)
  --abi NAME           Output ABI directory (default derived from --distro: arm64-v8a)
  --src DIR            LibreOffice checkout directory (default: /src)
  --out DIR            Output payload directory (default: /out)
  --tar-out FILE       Optional .tar.xz archive path of <out>/<abi>
  --profile MODE       phase1 | phase2 (default: phase2)
  --crypto MODE        nss | openssl (default: openssl)
  --lto MODE           on | off (default: on; uses ThinLTO -flto=thin -Oz)
  --locales "..."      Space-separated ICU/LO locales (default: "en de fr es pt it ru ar tr zh ja ko")
  --keep-cjk-brkitr    Keep cjdict.dict and thaidict.dict in ICU data (~2.1 MB raw)
  --jobs N             make -j parallelism (default: nproc)
  --tag TAG            Git tag to clone when --src is empty (default: libreoffice-26.2.7.3)
  --ccache             Enable ccache (default: auto if CCACHE_DIR is writable)
  --no-ccache          Disable ccache
  --patch-only         Apply patch-lo-minimal.py to --src and exit
  --check              Fast smoke check (autogen.sh --help & tool presence)
USAGE
}

while [ $# -gt 0 ]; do
    case "$1" in
        --distro) DISTRO="$2"; shift 2 ;;
        --abi) ABI="$2"; shift 2 ;;
        --src) SRC_DIR="$2"; shift 2 ;;
        --out) OUT_DIR="$2"; shift 2 ;;
        --tar-out) TAR_OUT="$2"; shift 2 ;;
        --profile) PROFILE="$2"; shift 2 ;;
        --crypto) CRYPTO="$2"; shift 2 ;;
        --lto) LTO="$2"; shift 2 ;;
        --locales) LOCALES="$2"; shift 2 ;;
        --keep-cjk-brkitr) KEEP_CJK_BRKITR=1; shift ;;
        --jobs) JOBS="$2"; shift 2 ;;
        --tag) TAG="$2"; shift 2 ;;
        --ccache) USE_CCACHE="on"; shift ;;
        --no-ccache) USE_CCACHE="off"; shift ;;
        --patch-only) PATCH_ONLY=1; shift ;;
        --check) CHECK_ONLY=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
    esac
done

case "$DISTRO" in
    LibreOfficeAndroidAarch64) ABI="${ABI:-arm64-v8a}" ;;
    LibreOfficeAndroidX86_64)  ABI="${ABI:-x86_64}" ;;
    LibreOfficeAndroid)        ABI="${ABI:-armeabi-v7a}" ;;
    *) echo "unknown distro: $DISTRO" >&2; exit 2 ;;
esac

case "$PROFILE" in
    phase1|phase2) ;;
    *) echo "invalid --profile: $PROFILE (expected phase1 or phase2)" >&2; exit 2 ;;
esac

case "$CRYPTO" in
    nss|openssl) ;;
    *) echo "invalid --crypto: $CRYPTO (expected nss or openssl)" >&2; exit 2 ;;
esac

case "$LTO" in
    on|off) ;;
    *) echo "invalid --lto: $LTO (expected on or off)" >&2; exit 2 ;;
esac

[ -x "$PATCH_SCRIPT" ] || [ -f "$PATCH_SCRIPT" ] || { echo "missing $PATCH_SCRIPT" >&2; exit 1; }
[ -x "$FILTER_SCRIPT" ] || [ -f "$FILTER_SCRIPT" ] || { echo "missing $FILTER_SCRIPT" >&2; exit 1; }

if [ "$PATCH_ONLY" -eq 0 ]; then
    command -v autoconf >/dev/null || { echo "autoconf missing" >&2; exit 1; }
    command -v python3 >/dev/null  || { echo "python3 missing" >&2; exit 1; }
    [ -n "${ANDROID_NDK_HOME:-}" ] || { echo "ANDROID_NDK_HOME is not set" >&2; exit 1; }
    [ -n "${ANDROID_SDK_ROOT:-}" ] || { echo "ANDROID_SDK_ROOT is not set" >&2; exit 1; }
fi

if [ ! -f "$SRC_DIR/autogen.sh" ]; then
    echo "==> cloning LibreOffice $TAG into $SRC_DIR"
    mkdir -p "$SRC_DIR"
    if ! git clone --depth 1 --branch "$TAG" https://git.libreoffice.org/core "$SRC_DIR"; then
        echo "warn: git.libreoffice.org failed, retrying GitHub mirror..." >&2
        rm -rf "${SRC_DIR:?}"/* "${SRC_DIR:?}"/.[!.]* 2>/dev/null || true
        git clone --depth 1 --branch "$TAG" https://github.com/LibreOffice/core.git "$SRC_DIR"
    fi
fi

cd "$SRC_DIR"

if [ "$CHECK_ONLY" -eq 1 ]; then
    echo "==> smoke check (autogen.sh --help & scripts)"
    ./autogen.sh --help > /dev/null
    grep -q "with-distro" configure.ac
    grep -q "enable-cipher-openssl-backend" configure.ac
    python3 "$PATCH_SCRIPT" --help > /dev/null
    python3 "$FILTER_SCRIPT" --help > /dev/null
    echo "ok: image/host can configure and patch LibreOffice ($TAG)"
    exit 0
fi

echo "==> patching LibreOffice ($PROFILE, crypto=$CRYPTO, lto=$LTO)"
PATCH_ARGS=(
    --src "$SRC_DIR"
    --profile "$PROFILE"
    --crypto "$CRYPTO"
    --lto "$LTO"
    --locales "$LOCALES"
    --filter-script "$FILTER_SCRIPT"
)
if [ "$KEEP_CJK_BRKITR" -eq 1 ]; then
    PATCH_ARGS+=(--keep-cjk-brkitr)
fi
python3 "$PATCH_SCRIPT" "${PATCH_ARGS[@]}"

if [ "$PATCH_ONLY" -eq 1 ]; then
    echo "==> --patch-only complete"
    exit 0
fi

AUTOGEN_ARGS=(
    --with-distro="$DISTRO"
    --with-android-ndk="$ANDROID_NDK_HOME"
    --with-android-sdk="$ANDROID_SDK_ROOT"
    --with-android-api-level=24
    --enable-release-build
    --disable-dbgutil
    --disable-debug
    --disable-symbols
    --disable-split-debug
    --without-java
    --without-help
    --without-myspell-dicts
    --without-doxygen
    --without-galleries
    --without-templates
    --with-theme=no
    --with-locales="$LOCALES"
    --disable-skia
    --disable-pdfimport
    --disable-pdfium
    --disable-poppler
    --disable-scripting
    --disable-scripting-beanshell
    --disable-scripting-javascript
    --disable-database-connectivity
    --disable-firebird-sdbc
    --disable-postgresql-sdbc
    --disable-mariadb-sdbc
    --disable-coinmp
    --disable-avmedia
    --disable-extensions
    --disable-extension-integration
    --disable-extension-update
    --disable-online-update
    --disable-opencl
    --disable-zxing
    --disable-ldap
    --disable-gpgmepp
    --disable-report-builder
    --disable-sdremote
    --disable-sdremote-bluetooth
    --disable-cups
    --disable-dbus
    --disable-dconf
    --disable-gio
    --disable-randr
)

if [ "$LTO" = "on" ]; then
    AUTOGEN_ARGS+=(--enable-lto)
fi

if [ "$CRYPTO" = "openssl" ]; then
    # Use OpenSSL 3 for comphelper::Crypto (OOXML AES/SHA decryption) while
    # keeping LibreOffice's built-in pure-C rtl_cipher (ARCFOUR/RC4 & Blowfish).
    # Do NOT pass --enable-cipher-openssl-backend: OpenSSL 3 moves RC4 into the
    # unloaded legacy provider, breaking legacy .xls BIFF8 and PDF encryption.
    AUTOGEN_ARGS+=(
        --disable-nss
        --enable-openssl
        --with-tls=openssl
    )
fi

if [ "$USE_CCACHE" = "auto" ]; then
    if command -v ccache >/dev/null 2>&1 && [ -n "${CCACHE_DIR:-}" ] && [ -w "${CCACHE_DIR}" ]; then
        USE_CCACHE="on"
    else
        USE_CCACHE="off"
    fi
fi
if [ "$USE_CCACHE" = "on" ]; then
    AUTOGEN_ARGS+=(--enable-ccache)
else
    AUTOGEN_ARGS+=(--disable-ccache)
fi

echo "==> autogen ($DISTRO, crypto=$CRYPTO, lto=$LTO, ccache=$USE_CCACHE)"
./autogen.sh "${AUTOGEN_ARGS[@]}"

echo "==> make -j$JOBS"
make -j"$JOBS"

# --- Stage payload matching office2pdf install-payload.sh layout ---
read_mk_var() {
    local key="$1"
    grep -E "^(export[[:space:]]+)?${key}[[:space:]]*(:=|=)" "$SRC_DIR/config_host.mk" \
        | head -1 | sed -E 's/^[^=]*:?=[[:space:]]*//' | tr -d '\r'
}

INSTDIR="$(read_mk_var INSTDIR)"
WORKDIR="$(read_mk_var WORKDIR)"
LIBO_ETC_FOLDER="$(read_mk_var LIBO_ETC_FOLDER)"
LIBO_URE_MISC_FOLDER="$(read_mk_var LIBO_URE_MISC_FOLDER)"
LIBO_SHARE_RESOURCE_FOLDER="$(read_mk_var LIBO_SHARE_RESOURCE_FOLDER)"
LIBO_VERSION_MAJOR="$(read_mk_var LIBO_VERSION_MAJOR)"
LIBO_VERSION_MINOR="$(read_mk_var LIBO_VERSION_MINOR)"
GIT_COMMIT="$(git -C "$SRC_DIR" log -1 --format=%H 2>/dev/null || echo "$TAG")"

INSTDIR="${INSTDIR:-$SRC_DIR/instdir}"
WORKDIR="${WORKDIR:-$SRC_DIR/workdir}"
LIBO_ETC_FOLDER="${LIBO_ETC_FOLDER:-program}"
LIBO_URE_MISC_FOLDER="${LIBO_URE_MISC_FOLDER:-program}"
LIBO_SHARE_RESOURCE_FOLDER="${LIBO_SHARE_RESOURCE_FOLDER:-program/resource}"
LIBO_VERSION_MAJOR="${LIBO_VERSION_MAJOR:-26}"
LIBO_VERSION_MINOR="${LIBO_VERSION_MINOR:-2}"

TARGET="$OUT_DIR/$ABI"
echo "==> staging payload into $TARGET"
rm -rf "$TARGET"
mkdir -p "$TARGET/lib" "$TARGET/program" "$TARGET/share" "$TARGET/etc/fonts" "$TARGET/user/fonts"

# 1. Native shared libraries
JNILIBS_SRC="$SRC_DIR/android/jniLibs/$ABI"
if [ -f "$JNILIBS_SRC/liblo-native-code.so" ]; then
    cp -f "$JNILIBS_SRC"/*.so "$TARGET/lib/"
else
    found_lo="$(find "$SRC_DIR" -name 'liblo-native-code.so' | head -1 || true)"
    [ -n "$found_lo" ] || { echo "ERROR: liblo-native-code.so not built" >&2; exit 1; }
    cp -f "$(dirname "$found_lo")"/*.so "$TARGET/lib/"
fi

# 2. Program files & type registries (matching android/source/build.gradle.kts)
for rel in "services.rdb" "services/services.rdb"; do
    if [ -f "$INSTDIR/program/$rel" ]; then
        mkdir -p "$TARGET/program/$(dirname "$rel")"
        cp -f "$INSTDIR/program/$rel" "$TARGET/program/$rel"
    fi
done

if [ -f "$INSTDIR/$LIBO_URE_MISC_FOLDER/types.rdb" ]; then
    cp -f "$INSTDIR/$LIBO_URE_MISC_FOLDER/types.rdb" "$TARGET/program/udkapi.rdb"
fi
for rdb in offapi.rdb oovbaapi.rdb; do
    if [ -f "$INSTDIR/$LIBO_ETC_FOLDER/types/$rdb" ]; then
        cp -f "$INSTDIR/$LIBO_ETC_FOLDER/types/$rdb" "$TARGET/program/$rdb"
    fi
done

cat > "$TARGET/program/sofficerc" <<'EOF'
[Bootstrap]
Logo=1
NativeProgress=1
URE_BOOTSTRAP=file:///assets/program/fundamentalrc
HOME=$APP_DATA_DIR/cache
OSL_SOCKET_PATH=$APP_DATA_DIR/cache
EOF

cat > "$TARGET/program/fundamentalrc" <<'EOF'
[Bootstrap]
LO_LIB_DIR=file://$APP_DATA_DIR/lib/
BRAND_BASE_DIR=file:///assets
BRAND_SHARE_SUBDIR=share
CONFIGURATION_LAYERS=xcsxcu:${BRAND_BASE_DIR}/share/registry res:${BRAND_BASE_DIR}/share/registry
URE_BIN_DIR=file:///assets/ure/bin/dir/nothing-here/we-can/exec-anyway
EOF

cat > "$TARGET/program/bootstraprc" <<EOF
[Bootstrap]
InstallMode=<installmode>
ProductKey=LibreOffice ${LIBO_VERSION_MAJOR}.${LIBO_VERSION_MINOR}
UserInstallation=file://\$APP_DATA_DIR
EOF

cat > "$TARGET/program/unorc" <<'EOF'
[Bootstrap]
URE_INTERNAL_LIB_DIR=file://$APP_DATA_DIR/lib/
UNO_TYPES=file://$APP_DATA_DIR/program/udkapi.rdb file://$APP_DATA_DIR/program/offapi.rdb file://$APP_DATA_DIR/program/oovbaapi.rdb
UNO_SERVICES=file:///assets/program/services.rdb file:///assets/program/services/services.rdb
EOF

cat > "$TARGET/program/versionrc" <<EOF
[Version]
AllLanguages=en-US
buildid=${GIT_COMMIT}
ReferenceOOoMajorMinor=4.1
EOF

# 3. Share tree (registry, filter, soffice.cfg, breakiterator)
if [ -d "$INSTDIR/share/registry" ]; then
    mkdir -p "$TARGET/share/registry/res"
    cp -R "$INSTDIR/share/registry/." "$TARGET/share/registry/"
    if [ -x "$SRC_DIR/android/mobile-config.py" ] || [ -f "$SRC_DIR/android/mobile-config.py" ]; then
        if [ -f "$INSTDIR/share/registry/main.xcd" ]; then
            python3 "$SRC_DIR/android/mobile-config.py" \
                "$INSTDIR/share/registry/main.xcd" \
                "$TARGET/share/registry/main.xcd"
        fi
        if [ -f "$INSTDIR/share/registry/res/registry_en-US.xcd" ]; then
            python3 "$SRC_DIR/android/mobile-config.py" \
                "$INSTDIR/share/registry/res/registry_en-US.xcd" \
                "$TARGET/share/registry/res/registry_en-US.xcd"
        fi
    fi
fi

if [ -d "$INSTDIR/share/filter" ]; then
    mkdir -p "$TARGET/share/filter"
    cp -R "$INSTDIR/share/filter/." "$TARGET/share/filter/"
fi

if [ -d "$INSTDIR/share/config/soffice.cfg" ]; then
    mkdir -p "$TARGET/share/config/soffice.cfg"
    # Mirror android/source/build.gradle.kts copyAssets subset (skip ~1,500 desktop .ui files)
    (
        cd "$INSTDIR/share/config/soffice.cfg"
        find . -type f \( \
            -path '*/simpress/*.xml' \
            -o -name 'annotation.ui' \
            -o -name 'hfmenubutton.ui' \
            -o -name 'inforeadonlydialog.ui' \
            -o -name 'pbmenubutton.ui' \
            -o -name 'scrollbars.ui' \
            -o -name 'tabbuttons.ui' \
            -o -name 'tabbuttonsmirrored.ui' \
            -o -name 'tabviewbar.ui' \
        \) -print0 | while IFS= read -r -d '' rel; do
            rel="${rel#./}"
            mkdir -p "$TARGET/share/config/soffice.cfg/$(dirname "$rel")"
            cp -f "$rel" "$TARGET/share/config/soffice.cfg/$rel"
        done
    )
    : > "$TARGET/share/config/soffice.cfg/empty"
fi

if [ -d "$WORKDIR/CustomTarget/i18npool/breakiterator" ]; then
    find "$WORKDIR/CustomTarget/i18npool/breakiterator" -maxdepth 1 -name '*.data' \
        -exec cp -f {} "$TARGET/share/" \;
fi

# 4. etc/fonts/fonts.conf & metric fonts in user/fonts/
if [ -f "$SRC_DIR/android/source/fonts.conf" ]; then
    sed 's/@@APPLICATION_ID@@/org.documentfoundation.libreoffice/g' \
        "$SRC_DIR/android/source/fonts.conf" > "$TARGET/etc/fonts/fonts.conf"
fi

if [ -d "$INSTDIR/share/fonts/truetype" ]; then
    find "$INSTDIR/share/fonts/truetype" -maxdepth 1 -type f \
        \( -name 'Liberation*.ttf' -o -name 'Caladea-*.ttf' -o -name 'Carlito-*.ttf' -o -name 'opens___.ttf' \) \
        -exec cp -f {} "$TARGET/user/fonts/" \;
fi

# 5. Manifest
EMIT_SCRIPT="$SCRIPT_DIR/../scripts/emit-manifest.sh"
if [ -x "$EMIT_SCRIPT" ]; then
    "$EMIT_SCRIPT" "$TARGET" "$ABI" "$TAG"
else
    python3 - "$TARGET" "$ABI" "$TAG" <<'PY'
import hashlib, json, os, sys
from pathlib import Path

root = Path(sys.argv[1])
abi, version = sys.argv[2], sys.argv[3]
files = []
for p in sorted(root.rglob("*")):
    if not p.is_file():
        continue
    rel = p.relative_to(root).as_posix()
    if rel.startswith("lib/") or rel in ("manifest.json", "manifest.json.tmp") or os.path.basename(rel) == "fonts.conf":
        continue
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    files.append({"path": rel, "size": p.stat().st_size, "sha256": h.hexdigest()})

with (root / "manifest.json").open("w", encoding="utf-8") as f:
    json.dump({"version": version, "abi": abi, "files": files}, f, indent=2)
    f.write("\n")
print(f"manifest: {root / 'manifest.json'} ({len(files)} files)")
PY
fi

# --- Post-build ELF & symbol gate ---
echo "==> post-build verification gate"
LO_SO="$TARGET/lib/liblo-native-code.so"
[ -f "$LO_SO" ] || { echo "FAIL: missing $LO_SO" >&2; exit 1; }

python3 - "$TARGET/lib" "$ABI" <<'PY'
import glob, os, struct, sys

lib_dir, abi = sys.argv[1], sys.argv[2]
expected = {"arm64-v8a": 0xB7, "armeabi-v7a": 0x28, "x86_64": 0x3E, "x86": 0x03}.get(abi)
sos = sorted(glob.glob(os.path.join(lib_dir, "*.so")))
assert sos, f"No .so files in {lib_dir}"

for path in sos:
    with open(path, "rb") as f:
        ident = f.read(20)
        assert ident[:4] == b"\x7fELF", f"Not ELF: {path}"
        is64 = ident[4] == 2
        machine = struct.unpack_from("<H", ident, 18)[0]
        if expected and machine != expected:
            raise AssertionError(f"{path}: e_machine=0x{machine:x}, expected 0x{expected:x}")
        f.seek(0)
        hdr = f.read(64 if is64 else 52)
        phoff = struct.unpack_from("<Q" if is64 else "<I", hdr, 0x20 if is64 else 0x1C)[0]
        phentsize, phnum = struct.unpack_from("<HH", hdr, 0x36 if is64 else 0x2A)
        f.seek(phoff)
        tbl = f.read(phnum * phentsize)
        aligns = []
        for i in range(phnum):
            ent = tbl[i * phentsize:(i + 1) * phentsize]
            if struct.unpack_from("<I", ent, 0)[0] == 1:
                aligns.append(struct.unpack_from("<Q" if is64 else "<I", ent, 48 if is64 else 28)[0])
        assert aligns and min(aligns) >= 0x4000, f"{path}: PT_LOAD p_align=0x{min(aligns):x} < 0x4000"
    print(f"ok    {os.path.basename(path)} (PT_LOAD >= 0x4000)")
PY

READELF_BIN="$(command -v llvm-readelf || true)"
if [ -z "$READELF_BIN" ]; then
    READELF_BIN="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-readelf 2>/dev/null | head -1 || true)"
fi
if [ -n "$READELF_BIN" ]; then
    DYNSYMS_FILE="$(mktemp)"
    DYNSEC_FILE="$(mktemp)"
    "$READELF_BIN" --dyn-syms "$LO_SO" > "$DYNSYMS_FILE"
    "$READELF_BIN" -d "$LO_SO" > "$DYNSEC_FILE"
    for sym in JNI_OnLoad libreofficekit_initialize libreofficekit_hook_2; do
        if ! grep -qw "$sym" "$DYNSYMS_FILE"; then
            rm -f "$DYNSYMS_FILE" "$DYNSEC_FILE"
            echo "FAIL: missing exported symbol $sym in $LO_SO" >&2
            exit 1
        fi
    done
    echo "ok    exported symbols: JNI_OnLoad, libreofficekit_initialize, libreofficekit_hook_2"

    if [ "$CRYPTO" = "openssl" ]; then
        if grep -E 'NEEDED.*lib(nss|nspr|sqlite3)' "$DYNSEC_FILE"; then
            rm -f "$DYNSYMS_FILE" "$DYNSEC_FILE"
            echo "FAIL: unexpected NSS/NSPR/SQLite DT_NEEDED in openssl mode" >&2
            exit 1
        fi
        echo "ok    DT_NEEDED: zero NSS/NSPR/SQLite dependencies"
    fi
    rm -f "$DYNSYMS_FILE" "$DYNSEC_FILE"
else
    echo "warn: llvm-readelf not found; skipped dynamic symbol & DT_NEEDED checks" >&2
fi

# Size report (raw & compressed)
compress_bytes() {
    if command -v libdeflate-gzip >/dev/null 2>&1; then
        libdeflate-gzip -12 -c "$1" | wc -c
    else
        gzip -9 -c "$1" | wc -c
    fi
}

total_raw=0
total_comp=0
echo "==> native library sizes ($ABI):"
for so in "$TARGET/lib"/*.so; do
    raw="$(wc -c < "$so")"
    comp="$(compress_bytes "$so")"
    total_raw=$((total_raw + raw))
    total_comp=$((total_comp + comp))
    awk -v name="$(basename "$so")" -v r="$raw" -v c="$comp" \
        'BEGIN { printf "  %-28s raw=%6.2f MiB  comp=%6.2f MiB\n", name, r/1048576, c/1048576 }'
done
awk -v r="$total_raw" -v c="$total_comp" \
    'BEGIN { printf "  %-28s raw=%6.2f MiB  comp=%6.2f MiB\n", "TOTAL(.so)", r/1048576, c/1048576 }'

if [ -n "$TAR_OUT" ]; then
    mkdir -p "$(dirname "$TAR_OUT")"
    echo "==> packing $TAR_OUT"
    tar -C "$OUT_DIR" -cJf "$TAR_OUT" "$ABI"
    echo "Archive written to $TAR_OUT ($(du -h "$TAR_OUT" | cut -f1))"
fi

echo
echo "Payload written to $TARGET"
echo "Next: copy to native/build/payload/$ABI and run native/scripts/install-payload.sh --abi $ABI"
