#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Copies a normalised payload into the Gradle module:
#
#   build/payload/<abi>/lib/*.so        -> office2pdf/src/main/jniLibs/<abi>/
#   build/payload/<abi>/{program,share}  -> office2pdf/src/main/assets/{program,share}/
#   build/payload/<abi>/{etc,user}      -> office2pdf/src/main/assets/unpack/
#   build/payload/fonts/OFL-*.txt       -> office2pdf/src/main/assets/unpack/licenses/
#
# `src/main/assets/unpack/` is a *source* tree: Gradle packs it into the
# solid Brotli-11 `assets/unpack.pak` (+ `assets/unpack-manifest.json`) at
# build time and never packages the raw directory, so those files stay out of
# the APK verbatim. `program/` and `share/` are packaged DEFLATED at the APK
# asset root (LibreOffice 26.2 reads them via `AAssetManager_open`).
#
# Both destinations are gitignored: the payload is ~200 MB per ABI and must be
# fetched, never committed.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NATIVE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_DIR="$(cd "$NATIVE_DIR/.." && pwd)"
PAYLOAD_ROOT="$NATIVE_DIR/build/payload"
JNI_ROOT="$ROOT_DIR/office2pdf/src/main/jniLibs"
ASSET_ROOT="$ROOT_DIR/office2pdf/src/main/assets"
UNPACK_ROOT="$ASSET_ROOT/unpack"
LICENSE_ROOT="$ROOT_DIR/native/licenses"

ABIS=()
CLEAN=0

# Assets that exist only for LibreOffice's GUI or unused modules and are pruned
# from the packaged APK assets (see the loop below). Keep this list
# device-verified: `share/config/soffice.cfg` (including `modules/swriter/ui`,
# `modules/simpress/ui`, `svt/ui`, `empty`, and
# `simpress/{styles,layoutlist,objectlist}.xml`) is NOT prunable — removing the
# `.ui` files makes document load fail with
# `loadComponentFromURL returned an empty reference` even in headless mode
# (all 9 `.ui` files are only ~6 KB deflated).
UI_ONLY_ASSETS=(
    # Colibre icon theme (~2.9 MB).
    "share/config/images_colibre.zip"
    # Sample LDAP configs and unused module/filter registries.
    "share/registry/oo-ldap.xcd.sample"
    "share/registry/oo-ad-ldap.xcd.sample"
    "share/registry/base.xcd"
    "share/registry/pdfimport.xcd"
    "share/registry/xsltfilter.xcd"
    "share/registry/ogltrans.xcd"
    # Impress animations/transitions (unused for static PDF export).
    "share/config/soffice.cfg/simpress/effects.xml"
    "share/config/soffice.cfg/simpress/transitions.xml"
    "share/config/soffice.cfg/simpress/transitions-ogl.xml"
)

# Font faces that ship in the upstream payload but are not in
# `office2pdf/src/main/resources/com/office2pdf/payload-fonts.txt` (the 20
# Office-metric faces the engine and build gates require): the eight Gentium
# example faces and the four Liberation Sans Narrow faces. Keep OpenSymbol
# (`opens___.ttf`, bullets and symbols) alongside the 20 required faces.
NON_REQUIRED_FONTS=(
    "GenBasR.ttf" "GenBasI.ttf" "GenBasB.ttf" "GenBasBI.ttf"
    "GenBkBasR.ttf" "GenBkBasI.ttf" "GenBkBasB.ttf" "GenBkBasBI.ttf"
    "LiberationSansNarrow-Regular.ttf" "LiberationSansNarrow-Bold.ttf"
    "LiberationSansNarrow-Italic.ttf" "LiberationSansNarrow-BoldItalic.ttf"
)

# APK-side type registries that nothing references. `assets/program/unorc` is:
#   UNO_TYPES   = $APP_DATA_DIR/program/{udkapi,offapi,oovbaapi}.rdb   (unpack)
#   UNO_SERVICES= /assets/program/services.rdb
#                 /assets/program/services/services.rdb
# so these three copies under assets/program are dead weight (~1.1 MB stored).
# services.rdb, services/services.rdb, the *rc files and sofficerc stay.
UNREFERENCED_APK_RDBS=(
    "program/udkapi.rdb"
    "program/offapi.rdb"
    "program/oovbaapi.rdb"
)

# Ship the real payload version in manifest.json (diagnostics + provenance).
PROPERTIES="$NATIVE_DIR/payload.properties"
payload_version=""
if [ -f "$PROPERTIES" ]; then
    payload_version="$(grep -E '^payload\.version=' "$PROPERTIES" | head -1 | cut -d= -f2- | tr -d '[:space:]')"
fi
payload_version="${payload_version:-unknown}"

usage() {
    cat <<'USAGE'
Usage: install-payload.sh [--abi <abi>[,<abi>]] [--clean]

  --abi     ABI list to install (default: every directory in native/build/payload).
  --clean   Remove an existing payload before copying.
USAGE
}

while [ $# -gt 0 ]; do
    case "$1" in
        --abi) IFS=',' read -r -a parsed <<< "$2"; ABIS+=("${parsed[@]}"); shift 2 ;;
        --abi=*) IFS=',' read -r -a parsed <<< "${1#*=}"; ABIS+=("${parsed[@]}"); shift ;;
        --clean) CLEAN=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
    esac
done

if [ ${#ABIS[@]} -eq 0 ]; then
    if [ ! -d "$PAYLOAD_ROOT" ]; then
        echo "No payload at $PAYLOAD_ROOT. Run native/scripts/fetch-payload.sh first." >&2
        exit 1
    fi
    while IFS= read -r dir; do
        ABIS+=("$(basename "$dir")")
    done < <(find "$PAYLOAD_ROOT" -mindepth 1 -maxdepth 1 -type d \
        -not -name '.*' -not -name 'fonts')
fi

if [ ${#ABIS[@]} -eq 0 ]; then
    echo "Nothing to install." >&2
    exit 1
fi

if [ "$CLEAN" -eq 1 ]; then
    rm -rf "$JNI_ROOT" "$ASSET_ROOT/program" "$ASSET_ROOT/share" "$UNPACK_ROOT"
fi

for abi in "${ABIS[@]}"; do
    source_dir="$PAYLOAD_ROOT/$abi"
    if [ ! -d "$source_dir/lib" ]; then
        echo "missing payload for $abi ($source_dir). Run fetch-payload.sh --abi $abi." >&2
        exit 1
    fi

    echo "==> installing $abi"
    mkdir -p "$JNI_ROOT/$abi"
    cp -R "$source_dir/lib/." "$JNI_ROOT/$abi/"

    # LibreOffice's Android component manager hard-codes
    # file:///assets/program/unorc, so program/ and share/ MUST live at the APK
    # asset root and must not be compressed by AAPT.
    mkdir -p "$ASSET_ROOT/program" "$ASSET_ROOT/share"
    cp -R "$source_dir/program/." "$ASSET_ROOT/program/"
    cp -R "$source_dir/share/." "$ASSET_ROOT/share/"

    # UI-only assets that headless PDF conversion never reads. They are dropped
    # at install time (not fetch time) so the normalized payload stays a plain
    # copy of upstream and the exclusion is easy to audit/revert. Verified on
    # Pixel_9_API_35 before being listed here: engine READY, all six formats,
    # encrypted .docx/.xls and PDF export still work.
    #   share/config/images_colibre.zip  the Colibre icon theme (~2.9 MB)
    for ui_asset in "${UI_ONLY_ASSETS[@]}"; do
        if [ -e "$ASSET_ROOT/$ui_asset" ]; then
            rm -rf "$ASSET_ROOT/$ui_asset"
            echo "  pruned UI-only asset: $ui_asset"
        fi
    done

    # Dead APK-side copies of the type registries (see UNREFERENCED_APK_RDBS).
    # The extracted tree keeps them: that is what unorc's UNO_TYPES points at.
    for rdb in "${UNREFERENCED_APK_RDBS[@]}"; do
        if [ -f "$ASSET_ROOT/$rdb" ]; then
            rm -f "$ASSET_ROOT/$rdb"
            echo "  pruned unreferenced apk-side rdb: $rdb"
        fi
    done

    # Everything else is extracted at runtime into APP_DATA_DIR (our payload dir).
    # `assets/program/unorc` points UNO_TYPES at udkapi/offapi/oovbaapi.rdb under
    # $APP_DATA_DIR/program (UNO_SERVICES lives in /assets/program), and
    # `libreofficekit_hook($APP_DATA_DIR/program)` reads `sofficerc` from disk
    # to bootstrap `URE_BOOTSTRAP=file:///assets/program/fundamentalrc` (matching
    # upstream F-Droid's `assets/unpack/program/`).
    rm -rf "$UNPACK_ROOT"
    mkdir -p "$UNPACK_ROOT/program"
    for prog_file in udkapi.rdb offapi.rdb oovbaapi.rdb sofficerc; do
        if [ -f "$source_dir/program/$prog_file" ]; then
            cp "$source_dir/program/$prog_file" "$UNPACK_ROOT/program/"
        fi
    done
    for directory in etc user fonts; do
        if [ -d "$source_dir/$directory" ]; then
            mkdir -p "$UNPACK_ROOT/$directory"
            cp -R "$source_dir/$directory/." "$UNPACK_ROOT/$directory/"
        fi
    done

    # Drop the unreferenced Gentium faces (see NON_REQUIRED_FONTS). Runs before
    # emit-manifest.sh so they never enter the manifest or unpack.pak.
    for font in "${NON_REQUIRED_FONTS[@]}"; do
        if [ -f "$UNPACK_ROOT/user/fonts/$font" ]; then
            rm -f "$UNPACK_ROOT/user/fonts/$font"
            echo "  pruned non-required font: $font"
        fi
    done

    # The metric-compatible TTFs are already shipped by the upstream payload in
    # <abi>/user/fonts (Carlito, Caladea, Liberation Sans/Serif/Mono — all 20
    # required families and styles). Do NOT duplicate fetch-fonts.sh's pack in
    # assets/unpack/fonts: that added ~15 MB to every APK for no new fonts.
    # Only carry the separate pack's OFL texts so the licences still ship.
    if [ -d "$PAYLOAD_ROOT/fonts" ]; then
        mkdir -p "$UNPACK_ROOT/licenses"
        find "$PAYLOAD_ROOT/fonts" -maxdepth 1 -name 'OFL-*.txt' \
            -exec cp {} "$UNPACK_ROOT/licenses/" \;
    fi

    if [ ! -d "$UNPACK_ROOT/user/fonts" ]; then
        echo "payload for $abi has no user/fonts (the upstream LibreOffice payload ships it)" >&2
        exit 1
    fi

    if [ -d "$LICENSE_ROOT" ]; then
        mkdir -p "$UNPACK_ROOT/licenses"
        cp -R "$LICENSE_ROOT/." "$UNPACK_ROOT/licenses/"
    fi

    # Optimize share/ XML/XCD files and moderately subset the 16 large required
    # fonts BEFORE emit-manifest.sh so manifest.json records exact post-subset
    # sizes and SHA-256 hashes.
    "$SCRIPT_DIR/optimize-payload.py" --optimize-xml "$ASSET_ROOT/share"
    "$SCRIPT_DIR/optimize-payload.py" --subset-fonts "$UNPACK_ROOT/user/fonts"

    "$SCRIPT_DIR/emit-manifest.sh" "$UNPACK_ROOT" "$abi" "${payload_version:-unknown}"

    echo "  jniLibs: $(find "$JNI_ROOT/$abi" -name '*.so' | wc -l | tr -d ' ') .so"
    echo "  apk assets (program/share): $(du -sh "$ASSET_ROOT/program" "$ASSET_ROOT/share" 2>/dev/null | awk '{print $1}' | paste -sd+ - | bc 2>/dev/null || echo '?')"
    echo "  unpacked assets: $(du -sh "$UNPACK_ROOT" 2>/dev/null | cut -f1)"
done

cat <<EOF

Installed into:
  $JNI_ROOT                          (jniLibs)
  $ASSET_ROOT/program, share         (read directly from the APK)
  $UNPACK_ROOT                       (extracted at runtime)

Verify with:
  native/scripts/verify-payload.sh
  ./gradlew :office2pdf:verifyNativePayload
EOF
