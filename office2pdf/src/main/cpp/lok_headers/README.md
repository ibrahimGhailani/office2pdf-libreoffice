# Vendored LibreOfficeKit headers

These four headers are copied **byte-for-byte** from upstream LibreOffice. They
are the C ABI our JNI bridge compiles against; the payload is resolved at runtime
with `dlopen`/`dlsym`, so nothing links against LibreOffice itself.

| File | Lines | SHA-256 |
|:--|--:|:--|
| `LibreOfficeKit.h` | 582 | `27def65f5772e74066547556374c9ab204eaa934d29215f074b54a0d8a0b9759` |
| `LibreOfficeKitEnums.h` | 1294 | `036e9a46f0163579b7770cfe014442dd8ba424b782eb740bb67f4ecc0d872791` |
| `LibreOfficeKitInit.h` | 429 | `8c31a6d734081d7e55ce9b7de25bf65474b6e348c1f378331c68cde6c90067a2` |
| `LibreOfficeKitTypes.h` | 43 | `62534a5f692c327b0be1b6c0331ca160347e815f6f702cf3faf6a5cea44d6464` |

## Provenance

- Upstream repository: <https://git.libreoffice.org/core> (mirror:
  <https://github.com/LibreOffice/core>)
- Fetched from `include/LibreOfficeKit/` on `master` on **2026-12-03**, matching
  the pinned payload version `26.2.7.3`
  (`native/payload.properties` → `payload.version`).
- Refresh with:

  ```bash
  for f in LibreOfficeKit.h LibreOfficeKitEnums.h LibreOfficeKitInit.h LibreOfficeKitTypes.h; do
    curl -fsSL "https://raw.githubusercontent.com/LibreOffice/core/master/include/LibreOfficeKit/$f" -o "$f"
  done
  shasum -a 256 *.h   # update this table
  ```

  Re-run the host and NDK builds afterwards: the mock and the bridge are compiled
  against these headers, so a struct change is a compile error rather than a
  runtime surprise.

## Licence

The headers are part of LibreOffice and are licensed under the **Mozilla Public
License, v. 2.0** (see `../../../resources/META-INF/MPL-2.0.txt` and the `NOTICE`
at the project root). Each file carries its own MPL-2.0 header. They are
redistributed unmodified; any changes to them must be published under the MPL.

## Notes

- `LOK_USE_UNSTABLE_API` is defined for every translation unit that includes these
  headers (bridge, mock, host build). It exposes `LOK_CALLBACK_*`/`LOK_FEATURE_*`
  and the extended document class members; the stable members used by the bridge
  keep their offsets, so this is safe for the real payload as well.
- We deliberately do **not** vendor `LibreOfficeKitInit.h`'s `lok_init*` helpers as
  a link dependency; the file is kept for reference/compatibility only.
