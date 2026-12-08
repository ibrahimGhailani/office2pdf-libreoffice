# Code Review: Task 001 — LibreOfficeKit Office→PDF Android AAR & Compose Sample

**Review Cycle 3 (final sign-off)** — re-audit of the working tree against
`brief.md`, `plan.md`, `build-notes.md` (Fix Log — review cycles 1 & 2) and
`test-report.md`, focused on the single remaining Cycle-2 MAJOR
(`native/scripts/install-payload.sh`) and the five Cycle-2 MINORs.

## Verdict
APPROVED

## Summary

The Cycle-2 MAJOR is genuinely resolved: `install-payload.sh` now copies the
ABI-independent font pack from `native/build/payload/fonts` into
`assets/unpack/fonts` **before** `emit-manifest.sh`, and the ABI auto-detection
no longer mistakes `fonts/` for an ABI. The installed tree corroborates it
(`assets/unpack/manifest.json` records version `26.2.7.3` and lists all 20
`.ttf` files plus the three OFL texts, with no root `fonts.conf` entry), so the
clean-checkout flow the scripts document now produces a payload that both
`verify-payload.sh` and `verifyNativePayload` accept. All five Cycle-2 MINORs are
fixed with matching, correctly-shaped evidence, including the two test fixes
that now actually pin their contracts. No BLOCKER or MAJOR remains; only
non-blocking polish is listed.

## Findings

### BLOCKER
- *(None)*

### MAJOR
- *(None)*

### MINOR

- **[native/scripts/install-payload.sh:106-112] The shell install path still has no automated guard, and it is exactly the class of bug both suites missed.**
  The font-pack wiring that broke a clean-checkout AAR lives entirely in shell,
  so neither the JVM suite nor the instrumented suite can detect its regression;
  today the only tripwire is `verifyNativePayload` (`office2pdf/build.gradle.kts:428-431`),
  which only fires when the tree was actually rebuilt from scratch, and the
  `test-report.md:89-92` note confirms the full `fetch → fetch-fonts → install`
  sequence was not re-run in the final pass (the fix is verified by
  `build-notes.md:268-283` plus inspection). A future refactor of
  `fetch-fonts.sh`'s output root or of the copy block would silently re-break the
  documented flow again. Suggest one cheap check, e.g. a scripted smoke target
  that runs the four commands against a temp `PAYLOAD_ROOT` and asserts a
  non-empty `assets/unpack/fonts`, wired into CI alongside `check`. Non-blocking:
  the shipped behavior is correct.

### NIT

- **[native/scripts/install-payload.sh:8-10] The header comment still describes the pre-fix mapping.**
  It lists `build/payload/<abi>/{etc,user,fonts} -> assets/unpack/`, but the font
  pack now comes from the ABI-independent `build/payload/fonts` (`:109-111`) and
  `<abi>/fonts` is only the self-built fallback (`:99-104`). One extra comment
  line would stop the next reader from "fixing" the flow back into the bug.
- **[office2pdf/src/main/kotlin/com/office2pdf/engine/InProcessEngine.kt:113] `File(payloadDir, "cache").mkdirs()` is vestigial** (carried over): the generator's cache dir is `File(payloadDir, "fc-cache")` (`:265`), which is never pre-created.
- **[office2pdf/src/main/kotlin/com/office2pdf/engine/EngineRegistry.kt:37] `peek(environment, …)` still ignores `environment`** (carried over): drop the parameter.
- **[office2pdf/src/main/kotlin/com/office2pdf/engine/IsolatedEngine.kt:35] `engineVersion` is still empty in ISOLATED mode** (carried over), so `ConversionResult.engineVersion` is blank for isolated conversions; document the field or return the worker's version over AIDL.

## Test & Plan Verification

`test-report.md` records **PASS** (final pass): 78/78 JVM tests, 14/14
instrumented on `Pixel_9_API_35`, `RuntimeAssetManagerTest` 8/8, the targeted
`FontRenderingIntegrationTest` 1/1 unskipped, and green `verifyNativePayload` /
`check` / release builds / `publishToMavenLocal`. Re-audited by direct source
inspection:

| Item | Status | Evidence |
|:--|:--|:--|
| **MAJOR** — metric font pack never installed by the scripts | **Resolved** | `install-payload.sh:63-64` excludes `fonts` from ABI auto-detection (no more "missing payload for fonts"); `:106-112` copies `$PAYLOAD_ROOT/fonts` into `$UNPACK_ROOT/fonts` before `:119` `emit-manifest.sh`, keeping the per-ABI fallback at `:99-104`; `fetch-fonts.sh:20` still writes to `native/build/payload/fonts`. Installed tree matches: `assets/unpack/fonts/` holds all 20 `.ttf` + 3 OFL texts, `assets/unpack/manifest.json:2` version `26.2.7.3`, `:6-28` list them, and no `"path": "fonts.conf"` entry exists (grep) |
| MINOR — 8-way cold-`prepare()` test could not detect an instance-level lock | **Resolved** | `RuntimeAssetManagerTest.kt:145-183` builds `Array(count) { manager(base) }` so each thread owns a manager over one base dir; `:176` asserts `source.opens == manifest.files.size`, which only holds under the process-wide per-`baseDir` lock (`RuntimeAssetManager.kt:244-250`) |
| MINOR — no automated assertion for `<payload>/fonts.conf` | **Resolved** | `FontRenderingIntegrationTest.kt:70-87` asserts a non-empty `<payload>/fonts.conf` after `convert()` and that `etc/fonts/fonts.conf`'s SHA-256 still equals its `manifest.json` entry; production write site is `InProcessEngine.kt:96-97` |
| MINOR — `emit-manifest.sh` could manifest-verify a BYO root `fonts.conf` | **Resolved** | `emit-manifest.sh:44-50`, `fonts.conf) continue ;;` after the `lib/*` and `manifest.json` exclusions |
| MINOR — `verify-payload.sh` silently degraded without the shared list | **Resolved** | `verify-payload.sh:51-55` calls `fail "missing $FONT_LIST"`; `:139-145` reports the counted `ok metric font pack (20 files)` line and the single-file sentinel is gone |
| MINOR — AC-19 recorded PASS without encrypted `.pptx`/`.doc`/`.ppt` | **Resolved** | `test-report.md:118` is now **PARTIAL** with the exact encrypted coverage and the POI limitation |
| Cycle-2 NITs — `RuntimeAssetManager` KDoc, `native/README.md:9` `licenses/` | **Resolved** | `RuntimeAssetManager.kt:18-45` describes `program/ etc/ user/ fonts/ licenses/`, no `share/`, and `fonts.conf` generated at the runtime root; `native/README.md:9` reads `licenses/`, `:80` documents `fetch-fonts.sh → native/build/payload/fonts/` |

Acceptance criteria: AC-1..AC-12 and AC-14/16/17/20/21/22/23 are PASS with
unchanged evidence. AC-13/15/18/24 remain **PARTIAL** (pre-existing, documented,
non-blocking) and AC-19 is now correctly **PARTIAL**. AC-25 is satisfied: the
script logic is bridged and internally consistent (`fetch-fonts.sh:20` output
root = `install-payload.sh:109-111` input root, copy ordered before
`emit-manifest.sh:119`), matching the clean-slate run in `build-notes.md:268-283`;
Docker `configure` was not re-run, which is outside this task's delivery gate.
AC-26/27 (interactive walkthrough, docs content audit) remain not re-verified and
non-blocking.

Audit limitation: this sandbox denied shell/git execution (`git status`,
`git diff` and the script/gradle gates could not be re-run), and the project has
no `.git/index`, so no diff exists to inspect. Findings were derived from direct
source reads plus the recorded evidence. No project file was modified; only this
`review.md` was written.
