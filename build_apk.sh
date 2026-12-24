#!/usr/bin/env bash
set -euo pipefail

ANDROID_SDK="${ANDROID_SDK:-/opt/android-sdk}"
BUILD_TOOLS="${BUILD_TOOLS:-$ANDROID_SDK/build-tools/35.0.0}"
PLATFORM="${PLATFORM:-$ANDROID_SDK/platforms/android-35/android.jar}"
OUT_APK="${1:-ForensicRecorder-debug.apk}"

if [ ! -f debug.keystore ]; then
  keytool -genkey -v -keystore debug.keystore -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

rm -rf build
mkdir -p build/gen build/obj build/dex

"$BUILD_TOOLS/aapt2" link \
  -o build/base.apk \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java build/gen \
  --auto-add-overlay

javac -source 11 -target 11 \
  -classpath "$PLATFORM" \
  -d build/obj \
  src/com/forensic/recorder/*.java \
  build/gen/com/forensic/recorder/R.java

"$BUILD_TOOLS/d8" --lib "$PLATFORM" --min-api 28 \
  --output build/dex $(find build/obj -name "*.class")

cp build/base.apk build/unaligned.apk
(cd build/dex && zip -q -u ../unaligned.apk classes.dex)

"$BUILD_TOOLS/zipalign" -f -p 4 build/unaligned.apk build/aligned.apk

"$BUILD_TOOLS/apksigner" sign \
  --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias androiddebugkey \
  --out "$OUT_APK" build/aligned.apk

"$BUILD_TOOLS/apksigner" verify "$OUT_APK"
echo "Built and signed: $OUT_APK"
