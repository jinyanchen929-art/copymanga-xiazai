#!/usr/bin/env bash
# 手动构建 APK（无需 Gradle）：aapt2 → javac → d8 → zipalign → apksigner
set -e

PROJ="/c/Users/19852/WorkBuddy/2026-07-01-13-04-33/android-mobile"
SDK="/c/android-sdk"
BT="$SDK/build-tools/34.0.0"
PLATFORM="C:/android-sdk/platforms/android-34/android.jar"
JAVA_BIN="/c/Program Files/Microsoft/jdk-17.0.21.103-hotspot/bin"
export JAVA_HOME="C:\\Program Files\\Microsoft\\jdk-17.0.21.103-hotspot"
export PATH="$JAVA_BIN:$PATH"

cd "$PROJ"
rm -rf build
mkdir -p build/classes build/dex build/gen

echo "==> 1/5 aapt2 compile --dir res"
"$BT/aapt2.exe" compile --dir res -o build/res.zip
echo "    res.zip: $(stat -c%s build/res.zip 2>/dev/null || echo '?') bytes"

echo "==> 2/5 aapt2 link"
"$BT/aapt2.exe" link -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 21 --target-sdk-version 34 \
  --version-code 2 --version-name 1.1 \
  -o build/app-unsigned.apk build/res.zip
echo "    R.java: $(find build/gen -name R.java | wc -l)"

echo "==> 3/5 javac"
find src build/gen -name "*.java" > build/sources.txt
"$JAVA_BIN/javac.exe" -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$PLATFORM" -classpath "$PLATFORM" \
  -d build/classes @build/sources.txt 2>&1 | grep -viE "^note:|bootstrap class path" || true
echo "    class 文件: $(find build/classes -name '*.class' | wc -l)"

echo "==> 4/5 d8"
find build/classes -name "*.class" > build/classes.txt
"$BT/d8.bat" --min-api 21 --lib "$PLATFORM" --output build/dex @"build/classes.txt" 2>&1 | grep -viE "^warning|^$" || true
ls -la build/dex

echo "==> 5/5 打包 + 对齐 + 签名"
cp build/app-unsigned.apk build/app-with-dex.apk
(cd build/dex && "$JAVA_BIN/jar.exe" uf ../app-with-dex.apk classes.dex)
"$BT/zipalign.exe" -f -p 4 build/app-with-dex.apk build/app-aligned.apk

KS="keystore.jks"
if [ ! -f "$KS" ]; then
  "$JAVA_BIN/keytool.exe" -genkeypair -v -keystore "$KS" -alias copymanga \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass copymanga -keypass copymanga \
    -dname "CN=CopyManga Mobile, OU=Dev, O=Personal, L=CN, ST=CN, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass pass:copymanga --key-pass pass:copymanga \
  --out CopyMangaMobile_1.0.apk build/app-aligned.apk

echo "==> 完成"
ls -la CopyMangaMobile_1.0.apk
