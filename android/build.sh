#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="$PWD/toolchain/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$PWD/toolchain/sdk/build-tools/36.0.0"
ANDROID_JAR="$PWD/toolchain/sdk/platforms/android-36/android.jar"
OUT="$PWD/build"
rm -rf "$OUT"
mkdir -p "$OUT/res" "$OUT/classes" "$OUT/dex"

echo "== aapt2 compile =="
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
echo "== aapt2 link (minSdk 26, targetSdk 36) =="
"$BT/aapt2" link -o "$OUT/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 36 \
  "$OUT/res.zip"

echo "== javac =="
find src -name '*.java' > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 11 \
  -classpath "$ANDROID_JAR:$PWD/libs/zxing-core-qr-3.5.3.jar" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== d8 =="
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class') \
  "$PWD/libs/zxing-core-qr-3.5.3.jar"

cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex && cd ../..

echo "== zipalign + sign =="
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
# shellcheck disable=SC1091
source "$PWD/keystore.env"
"$BT/apksigner" sign --ks "$PWD/sevenfvault.keystore" \
  --ks-key-alias sevenfvault --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$PWD/SevenfVault.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$PWD/SevenfVault.apk" | head -5
ls -lh "$PWD/SevenfVault.apk"
sha256sum "$PWD/SevenfVault.apk"
