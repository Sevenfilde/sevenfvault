# Vendored ZXing (QR only)

`zxing-core-qr-3.5.3.jar` is a subset of the official ZXing core
3.5.3 release from Maven Central
(`com.google.zxing:core:3.5.3`, full jar 594 KB, SHA-1
`ca1349214a356cd7958651b2d5a0e1f3811a9c4b`, verified against the
published `.sha1` on 2026-12-16).

Only the classes QR decoding/encoding needs are kept (top-level
`com.google.zxing`, `common/**`, `qrcode/**`, minus
`MultiFormatReader/Writer`): 91 classes, 152 KB jar. The full jar
would add every barcode format (Aztec/DataMatrix/PDF417/1D) that
SevenfVault never scans. Vendoring the jar keeps `build.sh` fully
offline; no Gradle/Maven is involved.

ZXing is licensed under the Apache License 2.0; see `LICENSE-zxing.txt`.
Source: https://github.com/zxing/zxing
