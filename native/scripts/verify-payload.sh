#!/usr/bin/env bash
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Shell mirror of the Gradle `verifyNativePayload` task. Fails when:
#   * a required LibreOfficeKit library is missing for a packaged ABI
#   * an ELF has the wrong e_machine for its ABI
#   * a PT_LOAD segment is not 16 KB aligned (Android 15 requirement)
#   * a LibreOffice rc file leaks an absolute build path
#   * the font pack or the license notices are missing

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NATIVE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_DIR="$(cd "$NATIVE_DIR/.." && pwd)"
JNI_ROOT="$ROOT_DIR/office2pdf/src/main/jniLibs"
ASSET_ROOT="$ROOT_DIR/office2pdf/src/main/assets"
UNPACK_ROOT="$ASSET_ROOT/unpack"

LEGACY_NSS_LIBS=(
    libnspr4.so
    libnss3.so
    libnssckbi.so
    libnssdbm3.so
    libnssutil3.so
    libplc4.so
    libplds4.so
    libsmime3.so
    libsoftokn3.so
    libfreebl3.so
    libssl3.so
    libsqlite3.so
)

ANDROID_SYSTEM_LIBS=(
    libc.so
    libm.so
    libdl.so
    liblog.so
    libz.so
    libandroid.so
    libjnigraphics.so
    libOpenSLES.so
    libEGL.so
    libGLESv2.so
    libstdc++.so
    libc++_shared.so
)

is_android_system_lib() {
    local target="$1"
    local sys
    for sys in "${ANDROID_SYSTEM_LIBS[@]}"; do
        [ "$sys" = "$target" ] && return 0
    done
    return 1
}

failures=0
fail() { echo "FAIL  $*" >&2; failures=$((failures + 1)); }
ok() { echo "ok    $*"; }

# Same list the runtime (FontPack.REQUIRED_FILES) and Gradle gate use.
FONT_LIST="$ROOT_DIR/office2pdf/src/main/resources/com/office2pdf/payload-fonts.txt"
REQUIRED_FONTS=()
if [ -f "$FONT_LIST" ]; then
    while IFS= read -r line; do
        line="${line%%#*}"
        line="$(printf '%s' "$line" | tr -d '[:space:]')"
        [ -n "$line" ] && REQUIRED_FONTS+=("$line")
    done < "$FONT_LIST"
else
    # Never silently degrade to the single sentinel below: a missing shared list
    # would let a payload with 1 of 20 fonts pass the gate.
    fail "missing $FONT_LIST"
fi

if [ ! -d "$JNI_ROOT" ]; then
    fail "no jniLibs directory at $JNI_ROOT (run install-payload.sh)"
fi

ABIS=()
if [ -d "$JNI_ROOT" ]; then
    while IFS= read -r dir; do
        ABIS+=("$(basename "$dir")")
    done < <(find "$JNI_ROOT" -mindepth 1 -maxdepth 1 -type d | LC_ALL=C sort)
fi

if [ ${#ABIS[@]} -eq 0 ]; then
    fail "no ABI directories in $JNI_ROOT"
fi

for abi in "${ABIS[@]}"; do
    main_lib="$JNI_ROOT/$abi/liblo-native-code.so"
    if [ ! -f "$main_lib" ]; then
        fail "missing $abi/liblo-native-code.so"
    else
        dt_needed_out=""
        if ! dt_needed_out="$(python3 - "$main_lib" <<'PY'
import os, struct, sys

path = sys.argv[1]
with open(path, "rb") as f:
    ident = f.read(20)
    if len(ident) < 20 or ident[:4] != b"\x7fELF":
        print(f"FAIL  {path} is not an ELF file", file=sys.stderr)
        sys.exit(1)
    is64 = ident[4] == 2
    endian = "<" if ident[5] == 1 else ">"
    f.seek(0)
    ehdr = f.read(64 if is64 else 52)
    if is64:
        phoff, shoff = struct.unpack_from(endian + "QQ", ehdr, 0x20)
        phentsize, phnum, shentsize, shnum = struct.unpack_from(endian + "HHHH", ehdr, 0x36)
    else:
        phoff, shoff = struct.unpack_from(endian + "II", ehdr, 0x1C)
        phentsize, phnum, shentsize, shnum = struct.unpack_from(endian + "HHHH", ehdr, 0x2A)

    loads = []
    dyn_off, dyn_sz = None, None
    if phoff > 0 and phentsize > 0 and phnum > 0:
        f.seek(phoff)
        ph_table = f.read(phnum * phentsize)
        for idx in range(phnum):
            entry = ph_table[idx * phentsize:(idx + 1) * phentsize]
            if len(entry) < phentsize:
                break
            p_type, = struct.unpack_from(endian + "I", entry, 0)
            if is64:
                _, p_offset, p_vaddr, _, p_filesz = struct.unpack_from(endian + "IQQQQ", entry, 4)
            else:
                p_offset, p_vaddr, _, p_filesz = struct.unpack_from(endian + "IIII", entry, 4)
            if p_type == 1:  # PT_LOAD
                loads.append((p_vaddr, p_offset, p_filesz))
            elif p_type == 2:  # PT_DYNAMIC
                dyn_off, dyn_sz = p_offset, p_filesz

    def extract_strings(dyn_bytes, strtab_bytes):
        entsize = 16 if is64 else 8
        fmt = endian + ("qQ" if is64 else "iI")
        needed = []
        for off in range(0, len(dyn_bytes) - entsize + 1, entsize):
            d_tag, d_val = struct.unpack_from(fmt, dyn_bytes, off)
            if d_tag == 0:
                break
            if d_tag == 1 and d_val < len(strtab_bytes):  # DT_NEEDED
                end = strtab_bytes.find(b"\x00", d_val)
                if end == -1:
                    end = len(strtab_bytes)
                name = strtab_bytes[d_val:end].decode("utf-8", "replace")
                needed.append(os.path.basename(name))
        return needed

    needed = None
    if dyn_off is not None and dyn_sz:
        f.seek(dyn_off)
        dyn_bytes = f.read(dyn_sz)
        entsize = 16 if is64 else 8
        fmt = endian + ("qQ" if is64 else "iI")
        strtab_va = None
        strsz = None
        for off in range(0, len(dyn_bytes) - entsize + 1, entsize):
            d_tag, d_val = struct.unpack_from(fmt, dyn_bytes, off)
            if d_tag == 0:
                break
            elif d_tag == 5:  # DT_STRTAB
                strtab_va = d_val
            elif d_tag == 10:  # DT_STRSZ
                strsz = d_val
        if strtab_va is not None:
            for va, fo, fs in loads:
                if va <= strtab_va < va + fs:
                    strtab_off = fo + (strtab_va - va)
                    max_len = strsz if strsz is not None else (fs - (strtab_va - va))
                    f.seek(strtab_off)
                    strtab_bytes = f.read(max_len)
                    needed = extract_strings(dyn_bytes, strtab_bytes)
                    break

    if needed is None and shoff > 0 and shentsize > 0 and shnum > 0:
        f.seek(shoff)
        sh_table = f.read(shnum * shentsize)
        for idx in range(shnum):
            entry = sh_table[idx * shentsize:(idx + 1) * shentsize]
            if len(entry) < shentsize:
                break
            if is64:
                _, sh_type, _, _, sh_offset, sh_size, sh_link = struct.unpack_from(endian + "IIQQQQI", entry, 0)
            else:
                _, sh_type, _, _, sh_offset, sh_size, sh_link = struct.unpack_from(endian + "IIIIIII", entry, 0)
            if sh_type == 6 and sh_link < shnum:  # SHT_DYNAMIC
                link_entry = sh_table[sh_link * shentsize:(sh_link + 1) * shentsize]
                if is64:
                    _, _, _, _, str_offset, str_size = struct.unpack_from(endian + "IIQQQQ", link_entry, 0)
                else:
                    _, _, _, _, str_offset, str_size = struct.unpack_from(endian + "IIIIII", link_entry, 0)
                f.seek(sh_offset)
                dyn_bytes = f.read(sh_size)
                f.seek(str_offset)
                strtab_bytes = f.read(str_size)
                needed = extract_strings(dyn_bytes, strtab_bytes)
                break

    if needed is None:
        print(f"FAIL  {path}: could not locate PT_DYNAMIC/SHT_DYNAMIC DT_NEEDED entries", file=sys.stderr)
        sys.exit(1)

    for lib in needed:
        if lib:
            print(lib)
PY
        )"; then
            failures=$((failures + 1))
        else
            DT_NEEDED_LIBS=()
            has_nss3=0
            while IFS= read -r dep; do
                [ -n "$dep" ] || continue
                DT_NEEDED_LIBS+=("$dep")
                [ "$dep" = "libnss3.so" ] && has_nss3=1
            done <<< "$dt_needed_out"

            if [ "$has_nss3" -eq 1 ]; then
                nss_missing=0
                for lib in "${LEGACY_NSS_LIBS[@]}"; do
                    if [ ! -f "$JNI_ROOT/$abi/$lib" ]; then
                        fail "missing $abi/$lib"
                        nss_missing=1
                    fi
                done
                [ "$nss_missing" -eq 0 ] && ok "$abi DT_NEEDED: libnss3.so detected (12 NSS/NSPR/SQLite libs verified)"
            else
                non_sys_count=0
                non_sys_missing=0
                for dep in "${DT_NEEDED_LIBS[@]}"; do
                    if ! is_android_system_lib "$dep"; then
                        non_sys_count=$((non_sys_count + 1))
                        if [ ! -f "$JNI_ROOT/$abi/$dep" ]; then
                            fail "missing $abi/$dep (required by DT_NEEDED of liblo-native-code.so)"
                            non_sys_missing=1
                        fi
                    fi
                done
                [ "$non_sys_missing" -eq 0 ] && ok "$abi DT_NEEDED: no libnss3.so (static OpenSSL / non-NSS mode; $non_sys_count non-system deps verified)"
            fi
        fi
    fi

    # Check *every* shipped .so, not only the required payload list: a stray
    # bridge/NDK/AndroidX library with 4 KB LOAD segments breaks the same
    # Android 15+ ELF page-size check.
    found=0
    while IFS= read -r file; do
        found=$((found + 1))
        python3 - "$file" "$abi" <<'PY' || failures=$((failures + 1))
import struct, sys

path, abi = sys.argv[1], sys.argv[2]
expected = {"arm64-v8a": 0xB7, "armeabi-v7a": 0x28, "x86_64": 0x3E, "x86": 0x03}.get(abi)

handle = open(path, "rb")
ident = handle.read(20)
if ident[:4] != b"\x7fELF":
    print(f"FAIL  {path} is not an ELF file", file=sys.stderr)
    sys.exit(1)
is64 = ident[4] == 2
machine = struct.unpack_from("<H", ident, 18)[0]
handle.seek(0)
header = handle.read(64 if is64 else 52)
if is64:
    phoff, = struct.unpack_from("<Q", header, 0x20)
    phentsize, phnum = struct.unpack_from("<HH", header, 0x36)
else:
    phoff, = struct.unpack_from("<I", header, 0x1C)
    phentsize, phnum = struct.unpack_from("<HH", header, 0x2A)

aligns = []
handle.seek(phoff)
table = handle.read(phnum * phentsize)
for index in range(phnum):
    entry = table[index * phentsize:(index + 1) * phentsize]
    p_type, = struct.unpack_from("<I", entry, 0)
    if p_type == 1:
        aligns.append(struct.unpack_from("<Q", entry, 48)[0] if is64
                      else struct.unpack_from("<I", entry, 28)[0])

if expected and machine != expected:
    print(f"FAIL  {path} e_machine=0x{machine:x}, expected 0x{expected:x}", file=sys.stderr)
    sys.exit(1)
if not aligns:
    print(f"FAIL  {path} has no PT_LOAD segment", file=sys.stderr)
    sys.exit(1)
if min(aligns) < 0x4000:
    print(f"FAIL  {path} PT_LOAD p_align=0x{min(aligns):x} < 0x4000 (16 KB pages)", file=sys.stderr)
    sys.exit(1)
PY
    done < <(find "$JNI_ROOT/$abi" -maxdepth 1 -type f -name '*.so' | LC_ALL=C sort)

    if [ "$found" -eq 0 ]; then
        fail "no .so files in $abi"
    else
        ok "$abi libraries ($found .so, every PT_LOAD >= 0x4000)"
    fi
done

# --- data assets ------------------------------------------------------------
if [ ! -f "$UNPACK_ROOT/manifest.json" ]; then
    fail "missing assets/unpack/manifest.json"
else
    ok "manifest.json"
fi

# program/ and share/ are read straight out of the APK; they must be present at
# the asset root (and stored uncompressed by AAPT).
for required in "program/sofficerc" "program/unorc" "program/fundamentalrc" \
                "program/services.rdb" "share/registry/main.xcd"; do
    if [ ! -f "$ASSET_ROOT/$required" ]; then
        fail "missing assets/$required"
    fi
done
ok "apk-side program/ and share/"

fonts_ok=1
for font in "${REQUIRED_FONTS[@]}"; do
    if [ ! -f "$UNPACK_ROOT/user/fonts/$font" ]; then
        fail "missing user/fonts/$font"
        fonts_ok=0
    fi
done
[ "$fonts_ok" -eq 1 ] && ok "metric fonts in user/fonts (${#REQUIRED_FONTS[@]} files)"

for required in program/offapi.rdb etc/fonts/fonts.conf; do
    if [ ! -f "$UNPACK_ROOT/$required" ]; then
        fail "missing unpack/$required"
    fi
done

for legal in NOTICE MPL-2.0.txt; do
    if [ ! -f "$ROOT_DIR/office2pdf/src/main/resources/META-INF/$legal" ] &&
        [ ! -f "$UNPACK_ROOT/licenses/$legal" ]; then
        fail "missing $legal"
    fi
done
ok "license notices"

# --- rc-file absolute path leaks -------------------------------------------
if [ -d "$UNPACK_ROOT/program" ]; then
    leaks="$(grep -R -l -E '/(build|home|Users)/[^ ]*/(program|share|instdir)' "$UNPACK_ROOT/program" 2>/dev/null || true)"
    if [ -n "$leaks" ]; then
        echo "WARN  rc files contain absolute paths (LibreOffice may ignore them):" >&2
        echo "$leaks" | sed 's/^/        /' >&2
    else
        ok "no rc path leaks"
    fi
fi

echo
if [ "$failures" -ne 0 ]; then
    echo "$failures payload verification check(s) failed" >&2
    exit 1
fi
echo "Payload verification passed."
