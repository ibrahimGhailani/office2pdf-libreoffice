#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Downloads the pinned LibreOffice Android APK, verifies its sha256 and
# normalises the LibreOfficeKit payload into:
#
#   native/build/payload/<abi>/{lib,program,share,etc,user}
#
# The payload is NEVER committed (see .gitignore). Only what LibreOfficeKit
# needs at runtime is extracted; the upstream libc++_shared.so is dropped because
# the NDK ships the copy our bridge links against.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NATIVE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_DIR="$(cd "$NATIVE_DIR/.." && pwd)"
PROPERTIES="$NATIVE_DIR/payload.properties"
CACHE_DIR="$NATIVE_DIR/.cache"
OUTPUT_DIR="$NATIVE_DIR/build/payload"

FORCE=0
DISCOVER=0
ABIS=()

usage() {
    cat <<'USAGE'
Usage: fetch-payload.sh [--abi <abi>[,<abi>]] [--force] [--discover]

  --abi       Comma-separated ABI list (default: every pinned ABI).
  --force     Re-extract even when the payload already exists.
  --discover  Print the ABI -> versionCode mapping of every published APK and exit.

Outputs native/build/payload/<abi>/{lib,program,share,etc,user}.
USAGE
}

while [ $# -gt 0 ]; do
    case "$1" in
        --abi) IFS=',' read -r -a parsed <<< "$2"; ABIS+=("${parsed[@]}"); shift 2 ;;
        --abi=*) IFS=',' read -r -a parsed <<< "${1#*=}"; ABIS+=("${parsed[@]}"); shift ;;
        --force) FORCE=1; shift ;;
        --discover) DISCOVER=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
    esac
done

trim() { printf '%s' "$1" | tr -d '[:space:]'; }

prop() {
    local key="$1"
    grep -E "^${key}=" "$PROPERTIES" | head -1 | cut -d= -f2- || true
}

require_tool() {
    command -v "$1" >/dev/null 2>&1 || { echo "missing required tool: $1" >&2; exit 1; }
}

require_tool curl
require_tool unzip
require_tool shasum

download_apk() {
    local version_code="$1"
    local url="${APK_URL_TEMPLATE//%s/$version_code}"
    local destination="$CACHE_DIR/org.documentfoundation.libreoffice_${version_code}.apk"

    mkdir -p "$CACHE_DIR"
    if [ -f "$destination" ] && [ "$FORCE" -eq 0 ]; then
        echo "  cached  $(basename "$destination")" >&2
    else
        echo "  fetch   $url" >&2
        curl -fL --retry 3 --retry-delay 2 -C - -o "$destination" "$url"
    fi
    printf '%s' "$destination"
}

verify_sha256() {
    local file="$1"
    local expected="$2"
    if [ -z "$expected" ]; then
        local actual
        actual="$(shasum -a 256 "$file" | awk '{print $1}')"
        echo "  pin     sha256=$actual  ($(basename "$file"))"
        echo "          ^ record this in native/payload.properties" >&2
        return 0
    fi
    local actual
    actual="$(shasum -a 256 "$file" | awk '{print $1}')"
    if [ "$actual" != "$expected" ]; then
        echo "sha256 mismatch for $(basename "$file"):" >&2
        echo "  expected $expected" >&2
        echo "  actual   $actual" >&2
        exit 1
    fi
    echo "  sha256  ok"
}

discover() {
    echo "Published LibreOffice APKs (inspect lib/ to map ABIs):"
    for version_code in 132 133 134 135; do
        local apk
        apk="$(download_apk "$version_code")" || continue
        local abis
        abis="$(unzip -Z1 "$apk" 'lib/*/*.so' 2>/dev/null | cut -d/ -f2 | sort -u | tr '\n' ' ')"
        echo "  versionCode=$version_code abis: ${abis:-unknown}"
    done
}

extract_payload() {
    local abi="$1"
    local version_code="$2"
    local apk="$3"
    local target="$OUTPUT_DIR/$abi"
    local staging="$OUTPUT_DIR/.staging-$abi"

    echo "==> $abi (versionCode=$version_code)"
    rm -rf "$staging"
    mkdir -p "$staging"

    unzip -q -o "$apk" \
        "lib/$abi/*.so" \
        "assets/program/*" \
        "assets/share/*" \
        "assets/unpack/program/*" \
        "assets/unpack/etc/*" \
        "assets/unpack/user/*" \
        -d "$staging"

    if [ ! -d "$staging/lib/$abi" ]; then
        echo "APK $version_code does not contain lib/$abi (wrong ABI mapping?)" >&2
        rm -rf "$staging"
        exit 1
    fi

    rm -rf "$target"
    mkdir -p "$target/lib"
    cp -R "$staging/lib/$abi/." "$target/lib/"
    rm -f "$target/lib/libc++_shared.so"

    [ -d "$staging/assets/program" ] && cp -R "$staging/assets/program/." "$target/program/"
    [ -d "$staging/assets/share" ] && cp -R "$staging/assets/share/." "$target/share/"
    [ -d "$staging/assets/unpack/program" ] && cp -R "$staging/assets/unpack/program/." "$target/program/"
    [ -d "$staging/assets/unpack/etc" ] && cp -R "$staging/assets/unpack/etc/." "$target/etc/"
    [ -d "$staging/assets/unpack/user" ] && cp -R "$staging/assets/unpack/user/." "$target/user/"

    rm -rf "$staging"

    local lib_count
    lib_count="$(find "$target/lib" -name '*.so' | wc -l | tr -d ' ')"
    echo "  libs    $lib_count"
    echo "  data    $(du -sh "$target" 2>/dev/null | cut -f1)"

    "$SCRIPT_DIR/emit-manifest.sh" "$target" "$abi" "${payload_version:-unknown}"
}

discover_and_exit() {
    APK_URL_TEMPLATE="$(prop apk.url.template)"
    discover
    exit 0
}

if [ "$DISCOVER" -eq 1 ]; then
    discover_and_exit
fi

APK_URL_TEMPLATE="$(prop apk.url.template)"
payload_version="$(prop payload.version)"
payload_version="${payload_version:-unknown}"

if [ "$APK_URL_TEMPLATE" = "" ]; then
    echo "apk.url.template missing from $PROPERTIES" >&2
    exit 1
fi

if [ ${#ABIS[@]} -eq 0 ]; then
    while IFS= read -r line; do
        abi="${line#abi.}"
        abi="${abi%%.versionCode*}"
        ABIS+=("$abi")
    done < <(grep -E '^abi\.[^.]+\.versionCode=.+' "$PROPERTIES")
fi

mkdir -p "$OUTPUT_DIR"

for abi in "${ABIS[@]}"; do
    version_code="$(prop "abi.${abi}.versionCode")"
    expected_sha="$(trim "$(prop "abi.${abi}.sha256")")"
    if [ -z "$version_code" ]; then
        echo "No pinned APK for ABI '$abi'. Add abi.${abi}.versionCode to $PROPERTIES" >&2
        exit 1
    fi
    if [ -d "$OUTPUT_DIR/$abi/lib" ] && [ "$FORCE" -eq 0 ]; then
        echo "==> $abi already extracted (use --force to refresh)"
        continue
    fi
    apk="$(download_apk "$version_code")"
    verify_sha256 "$apk" "$expected_sha"
    extract_payload "$abi" "$version_code" "$apk"
done

echo
echo "Payload ready in $OUTPUT_DIR"
echo "Next:"
echo "  native/scripts/fetch-fonts.sh"
echo "  native/scripts/install-payload.sh --abi ${ABIS[*]}"
