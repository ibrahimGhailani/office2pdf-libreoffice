#!/usr/bin/env python3
#
# Copyright 2026 office2pdf contributors
# Licensed under the Apache License, Version 2.0.
#
# Optimizes the installed LibreOffice Android payload in place (never modifies
# native/build/payload):
#   --optimize-xml <share_dir>   Strips <info> schema docs, UI-only
#                                <oor:component-data> nodes, XML comments, and
#                                insignificant indentation from .xcd/.xml files.
#   --subset-fonts <fonts_dir>   Applies moderate Unicode/feature subsetting to
#                                the 16 large required Office-metric TTF faces
#                                (Carlito + Liberation Sans/Serif/Mono) while
#                                preserving Caladea, opens___.ttf, font names,
#                                hinting, and exact Latin/ASCII glyph metrics.

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

OOR_NS = "http://openoffice.org/2001/registry"
XS_NS = "http://www.w3.org/2001/XMLSchema"
XSI_NS = "http://www.w3.org/2001/XMLSchema-instance"
INSTALL_NS = "http://openoffice.org/2004/installation"
DESC_NS = "http://openoffice.org/extensions/description/2006"

KNOWN_XCD_NAMESPACES = {
    "oor": OOR_NS,
    "xs": XS_NS,
    "xsi": XSI_NS,
    "install": INSTALL_NS,
    "d": DESC_NS,
}

UI_ONLY_COMPONENT_DATA = frozenset({
    "Accelerators",
    "ToolbarMode",
    "WriterCommands",
    "WriterWindowState",
    "WriterWebWindowState",
    "WriterGlobalWindowState",
    "WriterFormWindowState",
    "WriterReportWindowState",
    "CalcCommands",
    "CalcWindowState",
    "Effects",
    "PresenterScreen",
    "ImpressWindowState",
    "PresentationMinimizer",
    "DrawWindowState",
    "MathCommands",
    "MathWindowState",
})

SUBSET_FONTS = (
    "Carlito-Regular.ttf",
    "Carlito-Bold.ttf",
    "Carlito-Italic.ttf",
    "Carlito-BoldItalic.ttf",
    "LiberationSans-Regular.ttf",
    "LiberationSans-Bold.ttf",
    "LiberationSans-Italic.ttf",
    "LiberationSans-BoldItalic.ttf",
    "LiberationSerif-Regular.ttf",
    "LiberationSerif-Bold.ttf",
    "LiberationSerif-Italic.ttf",
    "LiberationSerif-BoldItalic.ttf",
    "LiberationMono-Regular.ttf",
    "LiberationMono-Bold.ttf",
    "LiberationMono-Italic.ttf",
    "LiberationMono-BoldItalic.ttf",
)

# Moderate profile: Basic Latin + Latin-1 + Latin Ext-A + Spacing Modifiers +
# Modern Greek + Cyrillic/Supplement + Punctuation/Math/Symbols/Box/Dingbats +
# Latin ligatures + BOM/Replacement.
SUBSET_UNICODES = (
    "U+0000-017F,"
    "U+02B0-02FF,"
    "U+0370-03FF,"
    "U+0400-052F,"
    "U+2000-2BFF,"
    "U+FB00-FB06,"
    "U+FEFF,U+FFFD"
)

SUBSET_LAYOUT_FEATURES = "kern,liga,clig,ccmp,mark,mkmk,locl"

VALID_TTF_MAGICS = (b"\x00\x01\x00\x00", b"OTTO", b"true")

FONTTOOLS_VENV = Path.home() / ".cache" / "office2pdf-fonttools"

ROOT_TAG_RE = re.compile(rb"(<(?:[A-Za-z_][A-Za-z0-9_.:-]*)\b[^>]*?)(/?>)")
XMLNS_DECL_RE = re.compile(rb'xmlns(?::([A-Za-z_][A-Za-z0-9_.-]*))?\s*=')


def local_name(tag: str) -> str:
    if "}" in tag:
        return tag.rsplit("}", 1)[1]
    return tag


def collect_namespaces(path: Path) -> list[tuple[str, str]]:
    """Collect (prefix, uri) pairs declared in the XML document in order."""
    seen: dict[str, str] = {}
    ordered: list[tuple[str, str]] = []
    for _, (prefix, uri) in ET.iterparse(path, events=("start-ns",)):
        # Normalize upstream ns0 -> oor when it aliases the OOR registry NS.
        if uri == OOR_NS and prefix == "ns0":
            prefix = "oor"
        if prefix not in seen:
            seen[prefix] = uri
            ordered.append((prefix, uri))
    return ordered


def strip_insignificant_whitespace(elem: ET.Element, *, preserve_leaf_tags: frozenset[str]) -> None:
    """Remove indentation-only text/tail while preserving significant value text."""
    lname = local_name(elem.tag)
    has_children = len(elem) > 0

    if has_children:
        # Container elements (including <value><it>...</it></value>) only hold
        # formatting whitespace directly between child tags.
        if elem.text is not None and elem.text.strip() == "":
            elem.text = None
        child_tags = {local_name(c.tag) for c in elem}
        preserve_child_tails = lname in preserve_leaf_tags and not child_tags.issubset({"it"})
        for child in elem:
            strip_insignificant_whitespace(child, preserve_leaf_tags=preserve_leaf_tags)
            if not preserve_child_tails and child.tail is not None and child.tail.strip() == "":
                child.tail = None
    else:
        if lname not in preserve_leaf_tags:
            if elem.text is not None and elem.text.strip() == "":
                elem.text = None


def prune_xcd_tree(root: ET.Element) -> tuple[int, int]:
    """Remove <info> nodes and UI-only <oor:component-data> nodes."""
    removed_info = 0
    removed_cd = 0

    def walk(parent: ET.Element) -> None:
        nonlocal removed_info, removed_cd
        for child in list(parent):
            lname = local_name(child.tag)
            if lname == "info":
                parent.remove(child)
                removed_info += 1
                continue
            if child.tag == f"{{{OOR_NS}}}component-data":
                cd_name = child.get(f"{{{OOR_NS}}}name")
                if cd_name in UI_ONLY_COMPONENT_DATA:
                    parent.remove(child)
                    removed_cd += 1
                    continue
            walk(child)

    walk(root)
    return removed_info, removed_cd


def inject_missing_xmlns(xml_bytes: bytes, declared_ns: list[tuple[str, str]]) -> bytes:
    """Restore original root xmlns declarations omitted by ElementTree.

    ElementTree only serializes namespaces referenced in element or attribute
    names, dropping prefixes like xmlns:xs or xmlns:xsi that LibreOffice's
    configmgr resolves from QName attribute values (e.g. oor:type="xs:string").
    """
    if not declared_ns:
        return xml_bytes

    # Skip the XML declaration (<?xml ...?>) so ROOT_TAG_RE hits the root element.
    start_pos = 0
    if xml_bytes.startswith(b"<?xml"):
        decl_end = xml_bytes.find(b"?>")
        if decl_end != -1:
            start_pos = decl_end + 2

    match = ROOT_TAG_RE.search(xml_bytes, start_pos)
    if not match:
        return xml_bytes

    open_tag = match.group(1)
    closing = match.group(2)
    existing_prefixes = {
        (m.group(1).decode("ascii") if m.group(1) is not None else "")
        for m in XMLNS_DECL_RE.finditer(open_tag)
    }

    extras: list[bytes] = []
    for prefix, uri in declared_ns:
        if not prefix or prefix in existing_prefixes:
            continue
        # Keep every prefix originally declared on XCD/XML files that is either
        # referenced in attribute values (prefix:) or part of the core XCD set.
        if prefix in ("oor", "xs", "xsi", "install") or f"{prefix}:".encode("utf-8") in xml_bytes:
            extras.append(f' xmlns:{prefix}="{uri}"'.encode("utf-8"))
            existing_prefixes.add(prefix)

    if not extras:
        return xml_bytes

    return (
        xml_bytes[: match.start(1)]
        + open_tag
        + b"".join(extras)
        + closing
        + xml_bytes[match.end(2) :]
    )


def optimize_single_xml(path: Path, *, is_xcd: bool) -> tuple[int, int, int, int]:
    before = path.stat().st_size
    declared_ns = collect_namespaces(path)

    # Register namespaces before serializing so ElementTree emits canonical
    # prefixes instead of ns0/ns1.
    if is_xcd:
        for prefix, uri in KNOWN_XCD_NAMESPACES.items():
            ET.register_namespace(prefix, uri)
    for prefix, uri in declared_ns:
        if is_xcd and uri == OOR_NS and prefix != "oor":
            continue
        ET.register_namespace(prefix, uri)

    tree = ET.parse(path)
    root = tree.getroot()

    removed_info = 0
    removed_cd = 0
    if is_xcd:
        removed_info, removed_cd = prune_xcd_tree(root)

    preserve_leaf = frozenset({"value", "it"}) if is_xcd else frozenset()
    strip_insignificant_whitespace(root, preserve_leaf_tags=preserve_leaf)

    out_bytes = ET.tostring(root, encoding="utf-8", xml_declaration=True)
    out_bytes = inject_missing_xmlns(out_bytes, declared_ns)

    # Verify the optimized output is well-formed XML before writing it back.
    ET.fromstring(out_bytes)

    tmp_path = path.with_name(f".{path.name}.opt.tmp")
    tmp_path.write_bytes(out_bytes)
    os.replace(tmp_path, path)

    after = len(out_bytes)
    return before, after, removed_info, removed_cd


def optimize_xml_dir(share_dir: Path) -> None:
    if not share_dir.is_dir():
        raise SystemExit(f"share directory not found: {share_dir}")

    xcd_files = sorted(share_dir.rglob("*.xcd"))
    soffice_cfg = share_dir / "config" / "soffice.cfg"
    cfg_xml_files = sorted(soffice_cfg.rglob("*.xml")) if soffice_cfg.is_dir() else []

    total_before = 0
    total_after = 0
    total_info = 0
    total_cd = 0

    for path in xcd_files:
        b, a, r_info, r_cd = optimize_single_xml(path, is_xcd=True)
        total_before += b
        total_after += a
        total_info += r_info
        total_cd += r_cd

    for path in cfg_xml_files:
        b, a, _, _ = optimize_single_xml(path, is_xcd=False)
        total_before += b
        total_after += a

    saved = total_before - total_after
    pct = (saved / total_before * 100.0) if total_before else 0.0
    print(
        f"  optimized XML/XCD ({len(xcd_files)} .xcd, {len(cfg_xml_files)} .xml): "
        f"{total_before:,} -> {total_after:,} bytes "
        f"(-{saved:,} bytes / -{pct:.1f}%; stripped {total_info} <info>, {total_cd} UI component-data)"
    )


def _python_has_fonttools(python_bin: str) -> bool:
    try:
        subprocess.run(
            [python_bin, "-c", "import fontTools.subset, fontTools.ttLib"],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        return True
    except (OSError, subprocess.CalledProcessError):
        return False


def resolve_fonttools() -> tuple[list[str], str | None] | None:
    """Return (pyftsubset_cmd, verify_python_bin) or None if unavailable."""
    # 1. Explicit pyftsubset on PATH
    pyft = shutil.which("pyftsubset")
    if pyft:
        verify_py = sys.executable if _python_has_fonttools(sys.executable) else None
        if verify_py is None:
            candidate = Path(pyft).resolve().parent / "python3"
            if candidate.is_file() and _python_has_fonttools(str(candidate)):
                verify_py = str(candidate)
        return [pyft], verify_py

    # 2. Current Python interpreter has fontTools
    if _python_has_fonttools(sys.executable):
        return [sys.executable, "-m", "fontTools.subset"], sys.executable

    # 3. Cached isolated venv at ~/.cache/office2pdf-fonttools
    venv_pyft = FONTTOOLS_VENV / "bin" / "pyftsubset"
    venv_py = FONTTOOLS_VENV / "bin" / "python3"
    if venv_pyft.is_file() and venv_py.is_file():
        return [str(venv_pyft)], str(venv_py)

    # 4. uvx on PATH
    uvx = shutil.which("uvx")
    if uvx:
        return [uvx, "--from", "fonttools", "pyftsubset"], None

    # 5. Bootstrap isolated venv at ~/.cache/office2pdf-fonttools
    try:
        FONTTOOLS_VENV.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([sys.executable, "-m", "venv", str(FONTTOOLS_VENV)], check=True)
        subprocess.run(
            [str(FONTTOOLS_VENV / "bin" / "pip"), "install", "--quiet", "fonttools"],
            check=True,
        )
        if venv_pyft.is_file() and venv_py.is_file():
            return [str(venv_pyft)], str(venv_py)
    except (OSError, subprocess.CalledProcessError):
        pass

    return None


VERIFY_FONT_SCRIPT = r"""
import sys
from fontTools.ttLib import TTFont

orig_path, sub_path = sys.argv[1], sys.argv[2]
f_orig = TTFont(orig_path)
f_sub = TTFont(sub_path)

if f_orig["head"].unitsPerEm != f_sub["head"].unitsPerEm:
    raise SystemExit(
        f"unitsPerEm mismatch: {f_orig['head'].unitsPerEm} != {f_sub['head'].unitsPerEm}"
    )

for attr in ("ascent", "descent", "lineGap"):
    ov = getattr(f_orig["hhea"], attr)
    sv = getattr(f_sub["hhea"], attr)
    if ov != sv:
        raise SystemExit(f"hhea.{attr} mismatch: {ov} != {sv}")

for nid in (1, 2, 4, 6):
    on = f_orig["name"].getDebugName(nid)
    sn = f_sub["name"].getDebugName(nid)
    if on != sn:
        raise SystemExit(f"nameID {nid} mismatch: {on!r} != {sn!r}")

cmap_o = f_orig.getBestCmap() or {}
cmap_s = f_sub.getBestCmap() or {}
for cp in range(0x0020, 0x0180):
    if cp in cmap_o:
        if cp not in cmap_s:
            raise SystemExit(f"missing Latin codepoint U+{cp:04X}")
        mo = f_orig["hmtx"][cmap_o[cp]]
        ms = f_sub["hmtx"][cmap_s[cp]]
        if mo != ms:
            raise SystemExit(f"hmtx mismatch for U+{cp:04X}: {mo} != {ms}")
"""


def verify_subset_font(orig_path: Path, sub_path: Path, verify_py: str | None) -> None:
    if not sub_path.is_file() or sub_path.stat().st_size == 0:
        raise RuntimeError(f"subset font is empty or missing: {sub_path}")

    magic = sub_path.read_bytes()[:4]
    if magic not in VALID_TTF_MAGICS:
        raise RuntimeError(f"subset font {sub_path.name} has invalid header: {magic!r}")

    if verify_py is not None:
        proc = subprocess.run(
            [verify_py, "-c", VERIFY_FONT_SCRIPT, str(orig_path), str(sub_path)],
            capture_output=True,
            text=True,
        )
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout).strip()
            raise RuntimeError(f"metric/name verification failed for {orig_path.name}: {detail}")


def subset_fonts_dir(fonts_dir: Path, *, allow_missing_fonttools: bool) -> None:
    if not fonts_dir.is_dir():
        raise SystemExit(f"fonts directory not found: {fonts_dir}")

    resolved = resolve_fonttools()
    if resolved is None:
        msg = (
            "fonttools/pyftsubset not found and could not be bootstrapped into "
            f"{FONTTOOLS_VENV}"
        )
        if allow_missing_fonttools:
            print(f"  WARNING: {msg}; skipping font subsetting", file=sys.stderr)
            return
        raise SystemExit(f"ERROR: {msg}")

    pyftsubset_cmd, verify_py = resolved

    total_before = 0
    total_after = 0
    family_totals: dict[str, list[int]] = {}

    for font_name in SUBSET_FONTS:
        font_path = fonts_dir / font_name
        if not font_path.is_file():
            raise SystemExit(f"expected required font not found: {font_path}")

        before = font_path.stat().st_size
        fd, tmp_name = tempfile.mkstemp(prefix=f".{font_name}.", suffix=".tmp", dir=fonts_dir)
        os.close(fd)
        tmp_path = Path(tmp_name)
        try:
            cmd = [
                *pyftsubset_cmd,
                str(font_path),
                f"--unicodes={SUBSET_UNICODES}",
                f"--layout-features={SUBSET_LAYOUT_FEATURES}",
                "--name-IDs=*",
                "--notdef-glyph",
                "--notdef-outline",
                "--recommended-glyphs",
                f"--output-file={tmp_path}",
            ]
            proc = subprocess.run(cmd, capture_output=True, text=True)
            if proc.returncode != 0:
                raise RuntimeError(
                    f"pyftsubset failed for {font_name} (exit {proc.returncode}): "
                    f"{(proc.stderr or proc.stdout).strip()}"
                )
            verify_subset_font(font_path, tmp_path, verify_py)
            after = tmp_path.stat().st_size
            os.replace(tmp_path, font_path)
        except Exception:
            if tmp_path.exists():
                tmp_path.unlink()
            raise

        total_before += before
        total_after += after
        family = font_name.split("-", 1)[0]
        entry = family_totals.setdefault(family, [0, 0])
        entry[0] += before
        entry[1] += after

    saved = total_before - total_after
    pct = (saved / total_before * 100.0) if total_before else 0.0
    print(
        f"  subsetted {len(SUBSET_FONTS)} fonts: "
        f"{total_before:,} -> {total_after:,} bytes (-{saved:,} bytes / -{pct:.1f}%)"
    )
    for family, (fb, fa) in sorted(family_totals.items()):
        print(f"    {family}: {fb:,} -> {fa:,} bytes (-{fb - fa:,} bytes)")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Optimize installed LibreOffice Android payload XML and fonts."
    )
    parser.add_argument(
        "--optimize-xml",
        type=Path,
        metavar="SHARE_DIR",
        help="Optimize .xcd and config/soffice.cfg/*.xml files under SHARE_DIR in place.",
    )
    parser.add_argument(
        "--subset-fonts",
        type=Path,
        metavar="FONTS_DIR",
        help="Moderately subset the 16 large required TTF fonts under FONTS_DIR in place.",
    )
    parser.add_argument(
        "--allow-missing-fonttools",
        action="store_true",
        help="Warn and skip --subset-fonts instead of failing when fonttools is unavailable.",
    )

    args = parser.parse_args(argv)
    if args.optimize_xml is None and args.subset_fonts is None:
        parser.error("specify at least one of --optimize-xml or --subset-fonts")

    if args.optimize_xml is not None:
        optimize_xml_dir(args.optimize_xml)
    if args.subset_fonts is not None:
        subset_fonts_dir(
            args.subset_fonts,
            allow_missing_fonttools=args.allow_missing_fonttools,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
