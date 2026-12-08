# `:fixtures` — test corpus generator

Generates the Office documents used by the unit and instrumented tests. Nothing
is committed to the repository except a tiny Word 97 template (see below);
everything else is written into `build/fixtures/` on demand.

```bash
./gradlew :fixtures:exportFixtures
# -> build/fixtures/*.docx|.xlsx|.pptx|.doc|.xls|.ppt (+ encrypted variants)
# -> build/fixtures/mini/*  (hand-built probe edge cases)
```

## Why POI

Apache POI is an independent implementation, so it is a trustworthy oracle for
format and encryption detection: our probe must agree with POI without sharing
any code.

## Encrypted variants

| Fixture | Produced by |
|:--|:--|
| `enc-agile.{docx,xlsx,pptx}` | `EncryptionInfo(EncryptionMode.agile)` + `Encryptor`, password `secret` |
| `enc-standard.{docx,xlsx,pptx}` | `EncryptionInfo(EncryptionMode.standard)`, password `secret` |
| `enc-cryptoapi.xls` | BIFF8 RC4 **CryptoAPI** (`vMajor=4, vMinor=2`) with a **128-bit** key, password `secret` |

### Why the 128-bit key matters

POI's record encryption defaults to a 40-bit RC4 key, but LibreOffice's
`MSCodec_CryptoAPI::InitCipher` always derives a 128-bit key from
`SHA1(salt + password)` and ignores `EncryptionHeader.keyBits` — so a 40-bit
CryptoAPI file can never open in LibreOffice, whatever the password. The fixture
sets `EncryptionHeader.keySize = 128` (valid for Excel too). POI's own javadoc
suggests `EncryptionMode.binaryRC4` for LibreOffice; we keep CryptoAPI so the
probe keeps reporting `EXCEL_CRYPTOAPI`.

POI cannot *write* 40-bit RC4 BIFF, XOR-obfuscated BIFF, encrypted binary
`.doc`, or encrypted binary `.ppt`. Those cases are represented by synthetic
containers in `MiniContainers.kt` (`filepass-xor.xls`, `filepass-rc4.xls`,
`word-fib-encrypted.doc`, `ppt-crypt-session.ppt`) for probe coverage, and by
LibreOffice's own decryption in the real-payload integration test.

## `resources/legacy/word97-template.doc`

POI has no API to author a `.doc` from scratch. This 19 KB Word 97 document was
generated once with macOS:

```bash
printf 'Office2PDF legacy fixture\n' > /tmp/fx.txt
textutil -convert doc -output word97-template.doc /tmp/fx.txt
```

It is used as the base document for `plain.doc` and `enc-rc4.doc`.
