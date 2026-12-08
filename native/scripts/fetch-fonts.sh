#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Downloads the OFL licence texts for the metric-compatible Office fonts.
#
# The fonts themselves (Carlito, Caladea, Liberation) already ship with the
# upstream LibreOffice payload under `user/fonts`, so install-payload.sh no
# longer copies this pack into the APK (it used to duplicate ~15 MB). This
# script is kept to fetch/verify the licence texts and as a source of the fonts
# for a BYO payload that lacks them.
#
# Output: native/build/payload/fonts/*.ttf + OFL license texts.
# These fonts are what makes pagination match desktop Office; without them the
# bundled Android fonts would re-flow every document.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NATIVE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="$NATIVE_DIR/build/payload/fonts"
CACHE_DIR="$NATIVE_DIR/.cache/fonts"
FORCE=0

[ "${1:-}" = "--force" ] && FORCE=1

mkdir -p "$OUT_DIR" "$CACHE_DIR"

fetch() {
    local url="$1"
    local destination="$2"
    if [ -f "$destination" ] && [ "$FORCE" -eq 0 ]; then
        return 0
    fi
    echo "  fetch $(basename "$destination")"
    curl -fL --retry 3 --retry-delay 2 -o "$destination" "$url"
}

GOOGLE_FONTS="https://raw.githubusercontent.com/google/fonts/main/ofl"

for weight in Regular Bold Italic BoldItalic; do
    fetch "$GOOGLE_FONTS/carlito/Carlito-$weight.ttf" "$OUT_DIR/Carlito-$weight.ttf"
done
fetch "$GOOGLE_FONTS/carlito/OFL.txt" "$OUT_DIR/OFL-Carlito.txt"

for weight in Regular Bold Italic BoldItalic; do
    fetch "$GOOGLE_FONTS/caladea/Caladea-$weight.ttf" "$OUT_DIR/Caladea-$weight.ttf"
done
fetch "$GOOGLE_FONTS/caladea/OFL.txt" "$OUT_DIR/OFL-Caladea.txt"

LIBERATION_URL="https://github.com/liberationfonts/liberation-fonts/files/7261482/liberation-fonts-ttf-2.1.5.tar.gz"
LIBERATION_ARCHIVE="$CACHE_DIR/liberation-fonts-ttf-2.1.5.tar.gz"
fetch "$LIBERATION_URL" "$LIBERATION_ARCHIVE"

if [ ! -f "$OUT_DIR/LiberationSans-Regular.ttf" ] || [ "$FORCE" -eq 1 ]; then
    echo "  extract liberation-fonts 2.1.5"
    rm -rf "$CACHE_DIR/liberation"
    mkdir -p "$CACHE_DIR/liberation"
    tar -xzf "$LIBERATION_ARCHIVE" -C "$CACHE_DIR/liberation" --strip-components=1
    cp "$CACHE_DIR"/liberation/*.ttf "$OUT_DIR"/
fi
fetch "https://raw.githubusercontent.com/liberationfonts/liberation-fonts/main/LICENSE" \
    "$OUT_DIR/OFL-Liberation.txt" || true

echo
echo "Font pack ready: $OUT_DIR"
ls -1 "$OUT_DIR" | sed 's/^/  /'
echo
echo "Next: native/scripts/install-payload.sh"
