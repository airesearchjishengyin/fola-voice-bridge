#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if [ -z "${JAVA_HOME:-}" ]; then
  FOUND_JAVA="$(find "$PWD/toolchain" -type d -path '*/Contents/Home' 2>/dev/null | head -1 || true)"
  if [ -n "$FOUND_JAVA" ]; then
    export JAVA_HOME="$FOUND_JAVA"
  fi
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$PWD/toolchain/sdk}}"
BT="$SDK/build-tools/35.0.0"
ANDROID="$SDK/platforms/android-35/android.jar"

if [ ! -f "$ANDROID" ] || [ ! -x "$BT/aapt2" ]; then
  echo "Error: Android SDK 35 (platforms/android-35 & build-tools/35.0.0) not found." >&2
  echo "Please set ANDROID_HOME or place SDK under android-app/toolchain/sdk." >&2
  exit 1
fi

mkdir -p libs build/classes build/dex
if [ ! -f libs/okhttp.jar ]; then
  echo "Downloading okhttp 3.14.9..."
  curl -fL "https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/3.14.9/okhttp-3.14.9.jar" -o libs/okhttp.jar
fi
if [ ! -f libs/okio.jar ]; then
  echo "Downloading okio 1.17.2..."
  curl -fL "https://repo1.maven.org/maven2/com/squareup/okio/okio/1.17.2/okio-1.17.2.jar" -o libs/okio.jar
fi

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$ANDROID" --manifest AndroidManifest.xml build/res.zip --java build/generated
javac -source 8 -target 8 -encoding UTF-8 -cp "$ANDROID:libs/okhttp.jar:libs/okio.jar" -d build/classes $(find src build/generated -name '*.java')
jar cf build/classes.jar -C build/classes .
"$BT/d8" --lib "$ANDROID" --min-api 26 --output build/dex build/classes.jar libs/okhttp.jar libs/okio.jar
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes*.dex)
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f signing.jks ]; then
  keytool -genkeypair -keystore signing.jks -storepass android -keypass android -alias fola -dname 'CN=Fola Local' -keyalg RSA -keysize 2048 -validity 10000
  chmod 600 signing.jks
fi
"$BT/apksigner" sign --ks signing.jks --ks-key-alias fola --ks-pass pass:android --out build/fola-voice.apk build/aligned.apk
"$BT/apksigner" verify build/fola-voice.apk
echo "Built: $PWD/build/fola-voice.apk"
