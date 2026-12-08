#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Imports a custom-built minimal LibreOfficeKit Android payload archive
# (produced by GitHub Actions `build-minimal-payload.yml` or a local/cloud
# `build-lo-android.sh` run) into native/build/payload/<abi>, installs it into
# office2pdf/src/main/{jniLibs,assets}, and verifies the installed payload.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NATIVE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_DIR="$(cd "$NATIVE_DIR/.." && pwd)"
PAYLOAD_ROOT="$NATIVE_DIR/build/payload"

ARCHIVE=""
ABI="arm64-v8a"
SKIP_INSTALL=0
FORCE=0

usage() {
    cat <<'USAGE'
Usage: import-minimal-payload.sh --archive <path> [options]

  --archive PATH   Path to lo-android-minimal-<abi>-*.tar.xz (or .tar.*)
  --abi ABI        Target ABI directory (default: arm64-v8a)
  --skip-install   Stage into native/build/payload/<abi> only; skip
                   install-payload.sh and verify-payload.sh
  --force          Replace existing native/build/payload/<abi> without backup
  -h, --help       Show this help text
USAGE
}

while [ $# -gt 0 ]; do
    case "$1" in
        --archive) ARCHIVE="$2"; shift 2 ;;
        --archive=*) ARCHIVE="${1#*=}"; shift ;;
        --abi) ABI="$2"; shift 2 ;;
        --abi=*) ABI="${1#*=}"; shift ;;
        --skip-install) SKIP_INSTALL=1; shift ;;
        --force) FORCE=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
    esac
done

if [ -z "$ARCHIVE" ]; then
    echo "error: --archive is required" >&2
    usage >&2
    exit 2
fi

if [ ! -f "$ARCHIVE" ]; then
    echo "error: archive not found: $ARCHIVE" >&2
    exit 1
fi

STAGING_DIR="$(mktemp -d "${TMPDIR:-/tmp}/office2pdf-import.XXXXXX")"
trap 'rm -rf "$STAGING_DIR"' EXIT

echo "==> extracting $ARCHIVE"
tar -xf "$ARCHIVE" -C "$STAGING_DIR"

# Detect payload root inside the extracted archive:
#   1. flat root: <staging>/lib/liblo-native-code.so
#   2. ABI dir:   <staging>/<abi>/lib/liblo-native-code.so
#   3. wrapper:   <staging>/<name>/lib/liblo-native-code.so
PAYLOAD_SRC=""
if [ -f "$STAGING_DIR/lib/liblo-native-code.so" ]; then
    PAYLOAD_SRC="$STAGING_DIR"
elif [ -f "$STAGING_DIR/$ABI/lib/liblo-native-code.so" ]; then
    PAYLOAD_SRC="$STAGING_DIR/$ABI"
else
    found_lib="$(find "$STAGING_DIR" -maxdepth 3 -type f -name 'liblo-native-code.so' | head -n 1 || true)"
    if [ -n "$found_lib" ]; then
        PAYLOAD_SRC="$(dirname "$(dirname "$found_lib")")"
    fi
fi

if [ -z "$PAYLOAD_SRC" ] || [ ! -f "$PAYLOAD_SRC/lib/liblo-native-code.so" ]; then
    echo "error: archive does not contain lib/liblo-native-code.so" >&2
    exit 1
fi

for required_dir in program share etc; do
    if [ ! -d "$PAYLOAD_SRC/$required_dir" ]; then
        echo "error: archive payload is missing $required_dir/ (in $PAYLOAD_SRC)" >&2
        exit 1
    fi
done

TARGET_DIR="$PAYLOAD_ROOT/$ABI"

# Preserve or provision user/fonts so Office metric fonts never break if the
# custom LibreOffice build omitted user/fonts/.
has_ttfs() {
    local dir="$1"
    [ -d "$dir" ] && [ -n "$(find "$dir" -maxdepth 1 -type f -name '*.ttf' | head -n 1)" ]
}

if ! has_ttfs "$PAYLOAD_SRC/user/fonts"; then
    if has_ttfs "$TARGET_DIR/user/fonts"; then
        echo "note: archive does not bundle user/fonts/; copying existing upstream fonts from $TARGET_DIR/user/fonts"
        mkdir -p "$PAYLOAD_SRC/user/fonts"
        cp -R "$TARGET_DIR/user/fonts/." "$PAYLOAD_SRC/user/fonts/"
    else
        echo "note: archive does not bundle user/fonts/ and no existing $TARGET_DIR/user/fonts found; provisioning via fetch-fonts.sh"
        "$SCRIPT_DIR/fetch-fonts.sh"
        mkdir -p "$PAYLOAD_SRC/user/fonts"
        cp "$PAYLOAD_ROOT"/fonts/*.ttf "$PAYLOAD_SRC/user/fonts/"
    fi
fi

if ! has_ttfs "$PAYLOAD_SRC/user/fonts"; then
    echo "error: payload still has no TTF fonts in user/fonts/" >&2
    exit 1
fi

mkdir -p "$PAYLOAD_ROOT"
if [ -e "$TARGET_DIR" ]; then
    if [ "$FORCE" -eq 1 ]; then
        echo "==> removing existing $TARGET_DIR (--force)"
        rm -rf "$TARGET_DIR"
    else
        BACKUP_DIR="${TARGET_DIR}.bak-$(date +%Y%m%d-%H%M%S)"
        echo "==> backing up existing $TARGET_DIR -> $BACKUP_DIR"
        mv "$TARGET_DIR" "$BACKUP_DIR"
    fi
fi

echo "==> staging payload into $TARGET_DIR"
mkdir -p "$TARGET_DIR"
cp -R "$PAYLOAD_SRC/." "$TARGET_DIR/"

# Ensure OFL font license texts are available for install-payload.sh.
if [ ! -d "$PAYLOAD_ROOT/fonts" ] || \
   [ -z "$(find "$PAYLOAD_ROOT/fonts" -maxdepth 1 -type f -name 'OFL-*.txt' | head -n 1)" ]; then
    echo "==> font licenses missing in $PAYLOAD_ROOT/fonts; running fetch-fonts.sh"
    "$SCRIPT_DIR/fetch-fonts.sh"
fi

echo "  imported .so count: $(find "$TARGET_DIR/lib" -maxdepth 1 -type f -name '*.so' | wc -l | tr -d ' ')"
echo "  liblo-native-code.so: $(du -h "$TARGET_DIR/lib/liblo-native-code.so" | cut -f1)"

if [ "$SKIP_INSTALL" -eq 1 ]; then
    echo
    echo "Staged into $TARGET_DIR (--skip-install). Next:"
    echo "  native/scripts/install-payload.sh --abi $ABI --clean"
    echo "  native/scripts/verify-payload.sh"
    exit 0
fi

echo "==> installing payload for $ABI"
"$SCRIPT_DIR/install-payload.sh" --abi "$ABI" --clean

echo "==> verifying installed payload"
"$SCRIPT_DIR/verify-payload.sh"

cat <<'EOF'

Minimal payload imported and verified. Next commands:
  ./gradlew :app-lite:assembleRelease
  tools/repack-apk.py --input app-lite/build/outputs/apk/release/app-lite-release.apk \
      --output app-lite-release-repacked.apk --compressor libdeflate
  ./gradlew :office2pdf:connectedDebugAndroidTest
EOF
