#!/usr/bin/env python3
"""
Trim ICU common data archive (icudtXXl.dat) via host-built icupkg.

Removes locale display tables (zone/, unit/, lang/, curr/, region/, translit/,
rbnf/), unused collations, legacy mainframe/EBCDIC charset converters, and
non-selected locale resource bundles while keeping core Unicode properties,
break iterator state machines, and Windows/Office codepage converters.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Iterable, List, Set, Tuple

DEFAULT_LOCALES = "en de fr es pt it ru ar tr zh ja ko"

# Core root resource bundles required by ICU runtime & LibreOffice regardless
# of locale selection.
ALWAYS_KEEP_ROOT_RES: Set[str] = {
    "root.res",
    "pool.res",
    "res_index.res",
    "supplementalData.res",
    "numberingSystems.res",
    "plurals.res",
    "pluralRanges.res",
    "dayPeriods.res",
    "likelySubtags.res",
    "metadata.res",
    "icuver.res",
    "icustd.res",
    "keyTypeData.res",
    "langInfo.res",
    "currencyNumericCodes.res",
    "genderList.res",
    "grammaticalFeatures.res",
    "zoneinfo64.res",
    "windowsZones.res",
}

# Core root extensions needed for Unicode normalization, confusables, IDNA,
# stringprep, alias mapping, and layout.
ALWAYS_KEEP_ROOT_EXTS: Tuple[str, ...] = (".icu", ".nrm", ".spp", ".cfu", ".brk")

# Base Windows/Office/ISO/Mac codepage converter patterns (matched against
# normalized *.cnv filename). UTF/ASCII/ISO-8859-1 are algorithmic in icuuc.
BASE_CNV_PATTERNS: Tuple[re.Pattern, ...] = tuple(
    re.compile(p)
    for p in (
        r"^ibm-125[0-8](_|\.)",
        r"^ibm-534[6-9](_|\.)",
        r"^ibm-535[0-4](_|\.)",
        r"^ibm-(437|813|850|852|866|878|91[2-68]|92[0-3])(_|\.)",
        r"^iso-8859_",
        r"^macos-",
        r"^windows-874-",
    )
)

CJK_CNV_PATTERNS = {
    "zh": tuple(
        re.compile(p)
        for p in (
            r"^gb18030-",
            r"^windows-936-",
            r"^windows-950-",
            r"^ibm-950_",
            r"^ibm-1373_",
            r"^ibm-1386_",
        )
    ),
    "ja": tuple(
        re.compile(p)
        for p in (
            r"^ibm-943_",
            r"^euc-jp-",
            r"^jisx-212\.cnv$",
        )
    ),
    "ko": tuple(
        re.compile(p)
        for p in (
            r"^ibm-949_",
            r"^ibm-1363_",
            r"^windows-949-",
        )
    ),
}

DROP_PREFIXES: Tuple[str, ...] = (
    "zone/",
    "unit/",
    "lang/",
    "curr/",
    "region/",
    "translit/",
    "rbnf/",
)

ICU_PREFIX_RE = re.compile(r"^icudt\d+[lb]/")


def parse_locale_prefixes(locales_str: str) -> Set[str]:
    """Return normalized language prefixes (always including 'en')."""
    prefixes: Set[str] = {"en"}
    for raw in locales_str.replace(",", " ").split():
        tok = raw.strip()
        if not tok or tok.upper() == "ALL":
            continue
        prefixes.add(tok)
        lang = tok.split("_")[0].split("-")[0]
        if lang:
            prefixes.add(lang)
    return prefixes


def matches_locale_res(filename: str, locale_prefixes: Set[str]) -> bool:
    """True if <name>.res matches an allowlisted locale prefix (e.g. en*.res)."""
    if not filename.endswith(".res"):
        return False
    stem = filename[:-4]
    for pref in locale_prefixes:
        if stem == pref or stem.startswith(pref + "_"):
            return True
    return False


def should_keep_entry(
    raw_entry: str,
    locale_prefixes: Set[str],
    keep_cjk_brkitr: bool,
) -> bool:
    """Decide whether a single icudt TOC entry must be kept."""
    norm = ICU_PREFIX_RE.sub("", raw_entry.strip())
    if not norm:
        return True

    if norm.startswith(DROP_PREFIXES):
        return False

    if norm.startswith("brkitr/"):
        sub = norm[len("brkitr/") :]
        if sub.endswith(".brk") or sub.endswith(".dict"):
            # brkitr/root.res hard-references the *.dict files (icupkg rejects
            # removing them unless root.res is rebuilt from source).
            return True
        if sub in ("root.res", "res_index.res"):
            return True
        if matches_locale_res(sub, locale_prefixes):
            return True
        return False

    if norm.startswith("coll/"):
        sub = norm[len("coll/") :]
        if sub in ("root.res", "ucadata.icu", "res_index.res"):
            return True
        if matches_locale_res(sub, {"en"}):
            return True
        return False

    # Any other subdirectory not explicitly allowlisted is dropped.
    if "/" in norm:
        return False

    # Root-level entries:
    if norm.endswith(ALWAYS_KEEP_ROOT_EXTS):
        return True

    if norm.endswith(".res"):
        if norm in ALWAYS_KEEP_ROOT_RES:
            return True
        return matches_locale_res(norm, locale_prefixes)

    if norm.endswith(".cnv"):
        for pat in BASE_CNV_PATTERNS:
            if pat.search(norm):
                return True
        for lang, pats in CJK_CNV_PATTERNS.items():
            if lang in locale_prefixes:
                for pat in pats:
                    if pat.search(norm):
                        return True
        return False

    return False


def partition_entries(
    entries: Iterable[str],
    locale_prefixes: Set[str],
    keep_cjk_brkitr: bool,
) -> Tuple[List[str], List[str]]:
    """Split entries into (keep, remove) lists preserving original entry names."""
    keep: List[str] = []
    remove: List[str] = []
    for raw in entries:
        entry = raw.strip()
        if not entry:
            continue
        if should_keep_entry(entry, locale_prefixes, keep_cjk_brkitr):
            keep.append(entry)
        else:
            remove.append(entry)
    return keep, remove


def run_icupkg_list(icupkg: str, dat_path: str) -> List[str]:
    proc = subprocess.run(
        [icupkg, "-l", dat_path],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return [line.strip() for line in proc.stdout.splitlines() if line.strip()]


MISSING_DEP_RE = re.compile(r"depends on missing item (\S+)")


def run_icupkg_remove(icupkg: str, dat_path: str, remove_list: List[str]) -> List[str]:
    """
    Remove items from `dat_path` via `icupkg -r`.

    If `icupkg` reports dependency violations ("Item X depends on missing item Y"),
    restore `dat_path` from a backup, pull those transitive dependencies out of
    `remove_list`, and retry automatically so the archive stays 100% consistent.
    Returns the final list of items actually removed.
    """
    current_remove = list(remove_list)
    backup_fd, backup_path = tempfile.mkstemp(prefix="icu-dat-bak-", suffix=".dat")
    os.close(backup_fd)
    shutil.copy2(dat_path, backup_path)

    try:
        for attempt in range(1, 6):
            if not current_remove:
                return []
            with tempfile.NamedTemporaryFile(
                mode="w", prefix="icu-remove-", suffix=".txt", delete=False, encoding="utf-8"
            ) as tmp:
                tmp_path = tmp.name
                for item in current_remove:
                    tmp.write(item + "\n")
            try:
                proc = subprocess.run(
                    [icupkg, "-r", tmp_path, dat_path],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
            finally:
                try:
                    os.unlink(tmp_path)
                except OSError:
                    pass

            if proc.returncode == 0:
                return current_remove

            combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
            missing = set(MISSING_DEP_RE.findall(combined))
            if not missing:
                sys.stderr.write(combined)
                raise subprocess.CalledProcessError(
                    proc.returncode, [icupkg, "-r", tmp_path, dat_path], proc.stdout, proc.stderr
                )

            missing_norm = {ICU_PREFIX_RE.sub("", m) for m in missing}
            next_remove = [
                item
                for item in current_remove
                if item not in missing and ICU_PREFIX_RE.sub("", item) not in missing_norm
            ]
            if len(next_remove) == len(current_remove):
                sys.stderr.write(combined)
                raise subprocess.CalledProcessError(
                    proc.returncode, [icupkg, "-r", tmp_path, dat_path], proc.stdout, proc.stderr
                )

            print(
                f"[filter-icu-data] attempt {attempt}: retaining {len(current_remove) - len(next_remove)} "
                f"transitive ICU deps: {sorted(missing_norm)}",
                flush=True,
            )
            shutil.copy2(backup_path, dat_path)
            current_remove = next_remove

        raise RuntimeError("Exceeded max icupkg dependency-closure retries")
    finally:
        try:
            os.unlink(backup_path)
        except OSError:
            pass


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Filter icudtXXl.dat using host-built icupkg."
    )
    parser.add_argument(
        "--icupkg",
        help="Path to host-built icupkg binary (required unless --dry-run-toc is set).",
    )
    parser.add_argument(
        "--dat",
        help="Path to source/data/in/icudtXXl.dat (required unless --dry-run-toc is set).",
    )
    parser.add_argument(
        "--locales",
        default=DEFAULT_LOCALES,
        help=f'Space-separated locale prefixes to retain (default: "{DEFAULT_LOCALES}").',
    )
    parser.add_argument(
        "--keep-cjk-brkitr",
        action="store_true",
        help="Retain brkitr/cjdict.dict and brkitr/thaidict.dict (~2.1 MB raw).",
    )
    parser.add_argument(
        "--dry-run-toc",
        metavar="TOC_FILE",
        help="Simulate filtering against a pre-extracted icupkg/CmnD TOC file without modifying any .dat.",
    )
    args = parser.parse_args()

    locale_prefixes = parse_locale_prefixes(args.locales)

    if args.dry_run_toc:
        with open(args.dry_run_toc, "r", encoding="utf-8") as fh:
            entries = [line.strip() for line in fh if line.strip()]
        keep, remove = partition_entries(entries, locale_prefixes, args.keep_cjk_brkitr)
        print(
            f"[filter-icu-data dry-run] total={len(entries)} keep={len(keep)} "
            f"remove={len(remove)} locales={sorted(locale_prefixes)} "
            f"keep_cjk_brkitr={args.keep_cjk_brkitr}"
        )
        return 0

    if not args.icupkg or not args.dat:
        parser.error("--icupkg and --dat are required unless --dry-run-toc is used")

    if not os.path.isfile(args.dat):
        print(f"ERROR: ICU .dat file not found: {args.dat}", file=sys.stderr)
        return 1

    before_bytes = os.path.getsize(args.dat)
    entries = run_icupkg_list(args.icupkg, args.dat)
    keep, remove = partition_entries(entries, locale_prefixes, args.keep_cjk_brkitr)

    actually_removed: List[str] = []
    if remove:
        actually_removed = run_icupkg_remove(args.icupkg, args.dat, remove)
    final_keep = len(entries) - len(actually_removed)

    after_bytes = os.path.getsize(args.dat)
    before_mb = before_bytes / (1024 * 1024)
    after_mb = after_bytes / (1024 * 1024)
    saved_mb = (before_bytes - after_bytes) / (1024 * 1024)
    print(
        f"[filter-icu-data] items: {len(entries)} -> {final_keep} "
        f"(removed {len(actually_removed)}); size: {before_mb:.2f} MiB -> {after_mb:.2f} MiB "
        f"(saved {saved_mb:.2f} MiB)",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
