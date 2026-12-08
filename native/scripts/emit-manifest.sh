#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Writes manifest.json for an extracted payload directory:
#   { "version": …, "abi": …, "files": [{ "path", "size", "sha256" }, …] }
#
# The manifest is what RuntimeAssetManager verifies on device, so it must list
# every file that is packaged in the AAR assets — data files only; the .so
# libraries live in jniLibs and are never extracted.

set -euo pipefail

if [ $# -lt 1 ]; then
    echo "usage: emit-manifest.sh <payload-dir> [abi] [version]" >&2
    exit 2
fi

PAYLOAD_DIR="$1"
ABI="${2:-unknown}"
VERSION="${3:-unknown}"

if [ ! -d "$PAYLOAD_DIR" ]; then
    echo "not a directory: $PAYLOAD_DIR" >&2
    exit 1
fi

MANIFEST="$PAYLOAD_DIR/manifest.json"
# Written outside the payload directory so the file listing never sees it.
TMP="$(mktemp "${TMPDIR:-/tmp}/office2pdf-manifest.XXXXXX")"
trap 'rm -f "$TMP"' EXIT

{
    printf '{\n'
    printf '  "version": "%s",\n' "$VERSION"
    printf '  "abi": "%s",\n' "$ABI"
    printf '  "files": [\n'

    first=1
    while IFS= read -r file; do
        relative="${file#"$PAYLOAD_DIR"/}"
        # The libraries are packaged as jniLibs and the manifest itself is metadata.
        case "$relative" in
            lib/*) continue ;;
            manifest.json|manifest.json.tmp) continue ;;
            # Written by the engine at runtime (outside the verified set); a BYO
            # payload may ship one, but it must never be manifest-verified.
            fonts.conf) continue ;;
        esac
        size="$(stat -f%z "$file" 2>/dev/null || stat -c%s "$file")"
        digest="$(shasum -a 256 "$file" | awk '{print $1}')"
        if [ "$first" -eq 0 ]; then
            printf ',\n'
        fi
        first=0
        printf '    {"path": "%s", "size": %s, "sha256": "%s"}' "$relative" "$size" "$digest"
    done < <(find "$PAYLOAD_DIR" -type f | LC_ALL=C sort)

    printf '\n  ]\n}\n'
} > "$TMP"

mv "$TMP" "$MANIFEST"

count="$(grep -c '"path"' "$MANIFEST" || true)"
total="$(du -sh "$PAYLOAD_DIR" | cut -f1)"
echo "manifest: $MANIFEST ($count files, $total)"
