#!/usr/bin/env bash
# Build the Android APK with aapt2/javac/d8/zipalign/apksigner (no Gradle).
# Requires: JDK 17+, Android SDK with build-tools + a platform (android.jar).
# Env: JAVA_HOME, ANDROID_HOME (or ANDROID_SDK_ROOT), MAILNODE_KEYSTORE.
# The debug keystore lives OUTSIDE the repo (~/.mailnode-debug.keystore).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION="1.1"
OUT="${1:-$ROOT/dist/mailnode-v$VERSION.apk}"

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"; KEYTOOL="$JAVA_HOME/bin/keytool"
  export PATH="$JAVA_HOME/bin:$PATH"
else
  JAVAC="$(command -v javac)"; KEYTOOL="$(command -v keytool)"
fi
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
PLATFORM="$(ls -d "$SDK"/platforms/android-*/ 2>/dev/null | sort -V | tail -1)"
if [ -z "${BT:-}" ] || [ -z "${PLATFORM:-}" ]; then
  echo "Android SDK not found under $SDK (need build-tools + platforms)" >&2
  exit 1
fi
ANDROID_JAR="${PLATFORM}android.jar"
echo "build-tools: $BT"
echo "platform:    $PLATFORM"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/classes" "$WORK/dex" "$WORK/res-compiled" "$WORK/gen" "$(dirname "$OUT")"

"${BT}aapt2" compile --dir "$ROOT/android/app/src/main/res" -o "$WORK/res-compiled/res.zip"
"${BT}aapt2" link \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/android/app/src/main/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 2 \
  --version-name "$VERSION" \
  -o "$WORK/base.apk" \
  "$WORK/res-compiled/res.zip"

find "$ROOT/core" "$ROOT/android" -name '*.java' > "$WORK/sources.txt"
find "$WORK/gen" -name '*.java' >> "$WORK/sources.txt" || true
"$JAVAC" -source 8 -target 8 -encoding UTF-8 \
  -cp "$ANDROID_JAR" \
  -d "$WORK/classes" @"$WORK/sources.txt" 2>/dev/null \
  || "$JAVAC" -encoding UTF-8 -cp "$ANDROID_JAR" -d "$WORK/classes" @"$WORK/sources.txt"

(cd "$WORK/classes" && zip -q -r "$WORK/app-classes.jar" .)
"${BT}d8" --lib "$ANDROID_JAR" --min-api 26 --output "$WORK/dex" "$WORK/app-classes.jar"

cp "$WORK/base.apk" "$WORK/unsigned.apk"
(cd "$WORK/dex" && zip -q "$WORK/unsigned.apk" classes*.dex)
"${BT}zipalign" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

KEYSTORE="${MAILNODE_KEYSTORE:-$HOME/.mailnode-debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
  echo "created debug keystore at $KEYSTORE (outside repo)"
fi
"${BT}apksigner" sign --ks "$KEYSTORE" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" "$WORK/aligned.apk"
"${BT}apksigner" verify --verbose "$OUT" | head -5
"${BT}aapt2" dump badging "$OUT" | head -5
ls -lh "$OUT"
echo "APK_OK $OUT"
