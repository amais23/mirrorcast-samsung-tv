#!/bin/bash
# Pure Android SDK command-line build (no Gradle / Android Studio required).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"

OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/res_flat"

echo "▸ Compile resources (aapt2)"
"$BT/aapt2" compile --dir "$ROOT/res" -o "$OUT/res_flat/res.zip"

echo "▸ Link manifest + resources (aapt2)"
"$BT/aapt2" link \
    -o "$OUT/unsigned.apk" \
    -I "$PLATFORM" \
    --manifest "$ROOT/AndroidManifest.xml" \
    --java "$OUT/gen" \
    "$OUT/res_flat/res.zip"

echo "▸ Compile Java sources (javac)"
javac -source 11 -target 11 \
    -classpath "$PLATFORM" \
    -d "$OUT/classes" \
    $(find "$ROOT/src" "$OUT/gen" -name "*.java")

echo "▸ Dex bytecode (d8)"
"$BT/d8" \
    --lib "$PLATFORM" \
    --min-api 29 \
    --output "$OUT/dex" \
    $(find "$OUT/classes" -name "*.class")

echo "▸ Add classes.dex to APK"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)

echo "▸ Zipalign"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "▸ Sign APK (debug keystore)"
KS="$ROOT/debug.keystore"
if [[ ! -f "$KS" ]]; then
    keytool -genkeypair -v -keystore "$KS" -storepass android -alias androiddebugkey \
        -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=MirrorCast,O=Personal,C=TW" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --out "$ROOT/MirrorCast-S24.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$ROOT/MirrorCast-S24.apk"

echo
echo "✓ APK ready: $ROOT/MirrorCast-S24.apk ($(du -h "$ROOT/MirrorCast-S24.apk" | cut -f1))"
