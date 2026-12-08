# Limits and fidelity notes

Everything below is measured or observed, not marketing. Read it before shipping.

## Fidelity

Conversion fidelity is **LibreOffice's** fidelity. That is the point — it is the
same layout engine as desktop LibreOffice — but it is not Microsoft Office:

- Font *metrics* are matched (Carlito/Caladea/Liberation), so line breaks and
  pagination usually match. Glyph shapes differ slightly.
- Rare WMF/EMF objects, some SmartArt, exotic chart types and unusual text
  effects may render differently or be dropped.
- Documents that depend on fonts you do not ship will fall back to Android's
  Noto family. Supply them with `ConversionOptions.extraFontDirs`.
- Headers/footers, tables, sections, RTL and CJK text are covered by the payload's
  bundled fonts (`user/fonts`) plus `/system/fonts`.

Recommended acceptance test: convert a representative corpus and compare page
counts plus rendered pages against your desktop reference output.

## Cancellation and timeouts

| Mode | Cancel | Timeout |
|:--|:--|:--|
| `IN_PROCESS` | cooperative: checked at phase boundaries; a call already inside `saveAs` cannot be interrupted | fails fast for queued jobs, cannot abort the running one |
| `ISOLATED` | kills the worker process; surfaces `ConversionCancelledException` quickly | watchdog kills the worker; `ConversionTimeoutException` |

LibreOfficeKit's C ABI has no cancel entry point. Any library that claims to
interrupt an in-process conversion is either lying or running in another process.
Use `ExecutionMode.ISOLATED` for untrusted documents.

## Encryption

- OOXML **agile** and **standard** encryption (AES) are the well-tested paths.
- Legacy BIFF **128-bit RC4 CryptoAPI** (`.xls`) and the 1997 40-bit RC4 scheme
  (POI's `binaryRC4`) are exercised by the fixture corpus and open with the
  correct password.
- **40-bit CryptoAPI BIFF8 cannot be opened by LibreOffice at all.** Its decrypter
  always derives a 128-bit RC4 key from `SHA1(salt + password)`
  (`MSCodec_CryptoAPI::InitCipher` hard-codes `ENCRYPT_KEY_SIZE_AES_128`), while a
  40-bit file expects the first 5 bytes of that hash. LibreOffice therefore
  re-prompts and eventually fails, whatever the password. POI's record encryption
  defaults to 40-bit, so its output must be written with a 128-bit header (as the
  fixture generator does) or with `EncryptionMode.binaryRC4`.
- XOR-obfuscated BIFF and CryptoAPI binary `.ppt`/`.doc` depend on the payload
  build; the probe recognises them and the fixture generator covers them with
  synthetic containers (POI has no writer for those variants).
- **Encrypted PDF output** requires an owner password whenever permissions are
  restricted. PDF/A plus encryption is rejected with
  `InvalidPdfExportOptionsException` because LibreOffice silently disables
  encryption for PDF/A.

## `embedStandardFonts`

`setEmbedStandardFonts(true)` maps to the `EmbedStandardFonts` filter option.
This key is **not** present in current LibreOffice `pdfexport.cxx`; LibreOffice
ignores unknown keys, so the option is advisory. What LibreOffice does embed by
default is what you get. Verify by inspecting `/BaseFont` names in the output.

Filter options are sent in LibreOfficeKit's typed form
(`{"Key":{"type":"boolean","value":"true"},…}`) and are only applied when
`RestrictPermissions` is true — both are handled by `PdfExportFilterData`.

## Size and memory

- One ABI per artifact: ~81 MB AAR / ~215 MB installed for arm64.
- LibreOffice keeps the whole document model in memory. Large spreadsheets can
  need several hundred MB of heap; `largeHeap` and an isolated process both help.
- `maxInputBytes` (default 128 MiB) rejects oversized inputs before any native
  work.
- 32-bit ARM with a 187 MB engine is supported by the pipeline but not
  recommended; document it as arm64-first.

## First-run latency

First conversion pays for: payload extraction (~25 MB of assets), 187 MB `.so`
load, engine init, Fontconfig cache build. Call `Office2Pdf.warmUp(context)` at
app start and keep the engine warm. `engineStatus()` reports
`NEEDS_EXTRACTION` until that has happened.

## Concurrency

Conversions are serialized by design (LibreOfficeKit is a single global engine).
Eight concurrent `convert()` calls queue and all succeed; they do not run in
parallel. If you need parallel throughput you need multiple processes, which is
exactly what `ISOLATED` provides — one conversion at a time per worker.

## Threading

- `convertBlocking` must never run on the main thread.
- `detect()` / `isEncrypted()` perform file I/O for `Uri`/`InputStream` sources;
  they never load the engine but they do copy the source to probe it.
- `engineStatus()` may initialise the engine when the payload is already
  extracted; call it off the main thread.

## Real-engine status

End-to-end conversion with the pinned F-Droid payload is verified on a Pixel 9
API 35 emulator (all six formats, encrypted OOXML, isolated mode). The engine
initialises with a **null** user profile URL: passing one makes LibreOffice
override `BRAND_BASE_DIR`, which breaks the APK asset configuration layers. See
`docs/native-payload.md`.

Because initialisation failures inside LibreOffice surface as native aborts,
`ExecutionMode.ISOLATED` remains the right default for untrusted documents.

## Platform

- `minSdk 24`. The payload is built against API 24 or lower.
- 16 KB page-size devices require `PT_LOAD.p_align >= 0x4000`; the pinned
  payload passes (verified by both gates).
- No permissions are declared. `content://` access is delegated entirely to the
  caller's URI permissions.

## Legal

- The wrapper is Apache-2.0; the payload is MPL-2.0 (+ LGPLv3 for dynamically
  linked parts) and must be attributed. `NOTICE` and `MPL-2.0.txt` ship in the
  AAR.
- The default payload is a third-party F-Droid build, pinned by versionCode and
  sha256 but not byte-reproducible by us. For release provenance, build the
  payload with `native/docker` and archive the build inputs.
- Metric fonts are OFL-1.1 and are redistributable with the licence texts that
  ship in `licenses/OFL-*.txt`.
