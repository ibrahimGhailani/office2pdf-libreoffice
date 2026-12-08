#!/usr/bin/env python3
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Repacks an APK's DEFLATED entries with a stronger deflate implementation
# without touching any entry's *contents*: STORED entries (the LibreOffice
# assets that must stay uncompressed) and the `.so` packaging policy
# (`extractNativeLibs=true` => compressed libraries) are preserved exactly.
#
# The Android build compresses with zlib level 6. libdeflate -12 and zopfli
# produce ~4% smaller streams on the LibreOffice payload, which is the whole
# point of this tool. It writes an *unsigned* APK; run zipalign + apksigner
# afterwards (that order: signing must be last so the signature covers the
# aligned file):
#
#   tools/repack-apk.py --input sample-release.apk --output repacked.apk \
#       --compressor libdeflate
#   "$SDK/build-tools/35.0.0/zipalign" -f -P 16 4 repacked.apk aligned.apk
#   "$SDK/build-tools/35.0.0/apksigner" sign --ks ~/.android/debug.keystore \
#       --ks-pass pass:android --ks-key-alias androiddebugkey \
#       --key-pass pass:android --out sample-release.apk aligned.apk
#
# Compression is deterministic (zopfli/libdeflate are), so the same input and
# compressor always produce the same APK bytes.

import argparse
import os
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib

LOCAL_HEADER = struct.Struct("<IHHHHHIIIHH")
CENTRAL_HEADER = struct.Struct("<IHHHHHHIIIHHHHHII")
EOCD = struct.Struct("<IHHHHIIH")


def gzip_body(blob: bytes) -> bytes:
    """Strips the gzip wrapper (RFC 1952) from libdeflate-gzip's output."""
    if blob[:2] != b"\x1f\x8b":
        raise SystemExit("libdeflate-gzip did not produce a gzip stream")
    flags = blob[3]
    pos = 10
    if flags & 0x04:  # FEXTRA
        (xlen,) = struct.unpack_from("<H", blob, pos)
        pos += 2 + xlen
    if flags & 0x08:  # FNAME
        pos = blob.index(b"\0", pos) + 1
    if flags & 0x10:  # FCOMMENT
        pos = blob.index(b"\0", pos) + 1
    if flags & 0x02:  # FHCRC
        pos += 2
    return blob[pos:-8]


def deflate(compressor: str, name: str, data: bytes) -> bytes:
    if compressor == "zlib":
        engine = zlib.compressobj(9, zlib.DEFLATED, -15)
        return engine.compress(data) + engine.flush()
    if compressor == "libdeflate":
        result = subprocess.run(
            ["libdeflate-gzip", "-12", "-c"],
            input=data,
            stdout=subprocess.PIPE,
            check=True,
        )
        return gzip_body(result.stdout)
    if compressor == "zopfli":
        with tempfile.NamedTemporaryFile(delete=False) as handle:
            handle.write(data)
            path = handle.name
        try:
            result = subprocess.run(
                ["zopfli", "--deflate", "-c", path],
                stdout=subprocess.PIPE,
                check=True,
                stderr=subprocess.DEVNULL,
            )
        finally:
            os.unlink(path)
        return result.stdout
    raise SystemExit(f"unknown compressor: {compressor}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, help="source APK")
    parser.add_argument("--output", required=True, help="unsigned repacked APK")
    parser.add_argument(
        "--compressor",
        default="libdeflate",
        choices=("libdeflate", "zopfli", "zlib"),
    )
    parser.add_argument(
        "--skip",
        default="",
        help="comma separated entry names to copy verbatim (kept as-is)",
    )
    args = parser.parse_args()

    skip = {name for name in args.skip.split(",") if name}
    before = os.path.getsize(args.input)
    replaced = []
    kept = []

    with zipfile.ZipFile(args.input) as source:
        entries = source.infolist()
        output = open(args.output, "wb")
        try:
            central = []
            for entry in entries:
                data = source.read(entry)
                crc = zlib.crc32(data) & 0xFFFFFFFF
                method = entry.compress_type
                payload = data

                if method == zipfile.ZIP_DEFLATED and entry.filename not in skip:
                    payload = deflate(args.compressor, entry.filename, data)
                    # Never regress: a deflate stream that is not smaller than
                    # the source is copied instead (keeps the APK monotonic).
                    if len(payload) >= entry.compress_size:
                        payload = None
                    else:
                        replaced.append((entry.filename, entry.compress_size, len(payload)))
                if payload is None:
                    method = zipfile.ZIP_STORED if entry.compress_type == zipfile.ZIP_STORED else None

                if method is None:
                    # Could not beat the original DEFLATED stream: copy the raw
                    # compressed bytes instead of re-compressing them.
                    payload = data
                    compressed = _raw_deflate(source, entry)
                    method = zipfile.ZIP_DEFLATED
                    crc = entry.CRC
                elif method == zipfile.ZIP_STORED:
                    compressed = data
                else:
                    compressed = payload

                name = entry.filename.encode("utf-8")
                flags = 0x800 if entry.flag_bits & 0x800 else 0
                if any(byte > 0x7F for byte in name):
                    flags |= 0x800
                offset = output.tell()
                output.write(
                    LOCAL_HEADER.pack(
                        0x04034B50,
                        20,
                        flags,
                        method,
                        _dos_time(entry.date_time),
                        _dos_date(entry.date_time),
                        crc,
                        len(compressed),
                        len(data),
                        len(name),
                        0,
                    )
                )
                output.write(name)
                output.write(compressed)
                central.append(
                    (
                        entry,
                        method,
                        flags,
                        crc,
                        len(compressed),
                        len(data),
                        name,
                        offset,
                    )
                )

            cd_offset = output.tell()
            for entry, method, flags, crc, csize, usize, name, offset in central:
                made_by = (3 << 8) | 20 if entry.create_system == 3 else 20
                output.write(
                    CENTRAL_HEADER.pack(
                        0x02014B50,
                        made_by,
                        20,
                        flags,
                        method,
                        _dos_time(entry.date_time),
                        _dos_date(entry.date_time),
                        crc,
                        csize,
                        usize,
                        len(name),
                        0,
                        0,
                        0,
                        0,
                        entry.external_attr,
                        offset,
                    )
                )
                output.write(name)
            cd_size = output.tell() - cd_offset
            output.write(EOCD.pack(0x06054B50, 0, 0, len(central), len(central), cd_size, cd_offset, 0))
        finally:
            output.close()

    after = os.path.getsize(args.output)
    saved = sum(old - new for _, old, new in replaced)
    print(f"entries: {len(replaced)} recompressed, {len(kept)} untouched")
    print(f"compressed bytes saved: {saved:,} ({saved / 1e6:.2f} MB)")
    print(f"APK: {before:,} -> {after:,} B  ({(after - before) / 1e6:+.2f} MB)")
    return 0


def _raw_deflate(source: zipfile.ZipFile, entry: zipfile.ZipInfo) -> bytes:
    """Reads the already-compressed bytes of a DEFLATED entry back out."""
    handle = source.fp
    handle.seek(entry.header_offset)
    header = handle.read(LOCAL_HEADER.size)
    _, _, _, _, _, _, _, _, _, name_len, extra_len = LOCAL_HEADER.unpack(header)
    handle.seek(entry.header_offset + LOCAL_HEADER.size + name_len + extra_len)
    return handle.read(entry.compress_size)


def _dos_time(date_time):
    hour, minute, second = date_time[3], date_time[4], date_time[5] // 2
    return (hour << 11) | (minute << 5) | second


def _dos_date(date_time):
    year, month, day = date_time[0], date_time[1], date_time[2]
    return ((max(year, 1980) - 1980) << 9) | (month << 5) | day


if __name__ == "__main__":
    sys.exit(main())
