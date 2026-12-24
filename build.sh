#!/bin/bash
# SayaGyi — manual APK build (no Gradle).
# aapt2 -> javac -> d8 -> zip (dex + native libs) -> zipalign -> apksigner
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
APP="$ROOT/app"
OUT="$ROOT/build"
JAVA="${JAVA_HOME:-$HOME/.mhtjdk/jdk-17.0.21.1+2/Contents/Home}"
BT="${BUILD_TOOLS:-$HOME/Library/Android/sdk/build-tools/36.0.0}"
AJ="${ANDROID_JAR:-$HOME/Library/Android/sdk/platforms/android-36/android.jar}"
VERSION_NAME="1.3.0"
VERSION_CODE="3"
KS="$ROOT/sayagyi.keystore"
PASS="sayagyi2026"

export JAVA_HOME="$JAVA"
export PATH="$JAVA/bin:$PATH"

echo "▸ clean"
rm -rf "$OUT/res.zip" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/base.apk" "$OUT/unsigned.apk" "$OUT/aligned.apk" "$OUT/lib"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/lib"

echo "▸ 1/8 aapt2 compile"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"

MANIFEST="$APP/AndroidManifest.xml"
if [ "${DEBUGGABLE:-0}" = "1" ]; then
  MANIFEST="$OUT/AndroidManifest.debug.xml"
  sed 's/<application/<application android:debuggable="true"/' "$APP/AndroidManifest.xml" > "$MANIFEST"
fi

echo "▸ 2/8 aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$AJ" \
  --manifest "$MANIFEST" \
  -A "$APP/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 29 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  "$OUT/res.zip"

ORT_JAR="$ROOT/libs/ort-classes.jar"

echo "▸ 3/8 javac"
( cd "$APP/src" && find . -name '*.java' -print0 \
  | xargs -0 "$JAVA/bin/javac" --release 11 -nowarn -encoding UTF-8 \
      -classpath "$AJ:$ORT_JAR" -d "$OUT/classes" \
      "$OUT/gen/app/sayagyi/voice/R.java" )

echo "▸ 4/8 d8"
cp "$ORT_JAR" "$OUT/ort.jar"
( cd "$OUT/classes" && find . -name '*.class' -print0 \
  | xargs -0 "$BT/d8" --release --min-api 29 --lib "$AJ" --output "$OUT/dex" "$OUT/ort.jar" )

echo "▸ 5/8 add classes.dex"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes.dex )

echo "▸ 6/8 native libs"
mkdir -p "$OUT/lib/arm64-v8a"
cp "$APP"/jniLibs/arm64-v8a/*.so "$OUT/lib/arm64-v8a/"
( cd "$OUT" && zip -q -X -r "$OUT/unsigned.apk" lib )

echo "▸ 7/8 zipalign"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "▸ 8/8 sign"
if [ ! -f "$KS" ]; then
  "$JAVA/bin/keytool" -genkeypair -v \
    -keystore "$KS" -alias sayagyi -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$PASS" -keypass "$PASS" \
    -dname "CN=SayaGyi, O=SayaGyi, L=Yangon, C=MM" >/dev/null 2>&1
fi
APK="$ROOT/SayaGyi-${VERSION_NAME}${DEBUGGABLE:+-test}.apk"
"$BT/apksigner" sign \
  --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --min-sdk-version 29 \
  --out "$APK" "$OUT/aligned.apk"

echo "▸ verify"
"$BT/apksigner" verify --print-certs "$APK" | head -6
ls -lh "$APK"
echo "✔ done — $APK"
