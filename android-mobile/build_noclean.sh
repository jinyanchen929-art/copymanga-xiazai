#!/usr/bin/env bash
# 非破坏性构建：不删除任何目录，每次使用新的输出目录
set -e

PROJ="/c/Users/19852/WorkBuddy/2026-07-01-13-04-33/android-mobile"
SDK="/c/android-sdk"
BT="$SDK/build-tools/34.0.0"
PLATFORM="C:/android-sdk/platforms/android-34/android.jar"
JAVA_BIN="/c/Program Files/Microsoft/jdk-17.0.21.103-hotspot/bin"
export JAVA_HOME="C:\\Program Files\\Microsoft\\jdk-17.0.21.103-hotspot"
export PATH="$JAVA_BIN:$PATH"

cd "$PROJ"
OUT="out_$(date +%H%M%S)"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "==> 1/5 aapt2 compile  (out=$OUT)"
"$BT/aapt2.exe" compile --dir res -o "$OUT/res.zip"

echo "==> 2/5 aapt2 link"
"$BT/aapt2.exe" link -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java "$OUT/gen" \
  --min-sdk-version 21 --target-sdk-version 34 \
  --version-code 14 --version-name 2.3 \
  -o "$OUT/app-unsigned.apk" "$OUT/res.zip"

echo "==> 3/5 javac"
find src "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
JAVAC_LOG="$OUT/javac.log"
set +e
"$JAVA_BIN/javac.exe" -J-Xmx384m -J-Xss512k -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$PLATFORM" -classpath "$PLATFORM" \
  -d "$OUT/classes" @"$OUT/sources.txt" > "$JAVAC_LOG" 2>&1
JRC=$?
set -e
tail -30 "$JAVAC_LOG" | grep -viE "^note:|bootstrap class path|^$" || true
if [ $JRC -ne 0 ]; then
  echo "!! javac 编译失败(JRC=$JRC)，终止打包（避免产出缺类的坏 APK）"
  exit 1
fi
echo "    class 文件: $(find "$OUT/classes" -name '*.class' | wc -l)"

echo "==> 4/5 d8"
find "$OUT/classes" -name "*.class" > "$OUT/classes.txt"
"$BT/d8.bat" --min-api 21 --lib "$PLATFORM" --output "$OUT/dex" @"$OUT/classes.txt" 2>&1 | grep -viE "^warning|^$" || true
ls -la "$OUT/dex"

echo "==> 5/5 打包 + 对齐 + 签名"
cp "$OUT/app-unsigned.apk" "$OUT/app-with-dex.apk"
(cd "$OUT/dex" && "$JAVA_BIN/jar.exe" uf "../app-with-dex.apk" classes.dex)
"$BT/zipalign.exe" -f -p 4 "$OUT/app-with-dex.apk" "$OUT/app-aligned.apk"

KS="keystore.jks"
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass pass:copymanga --key-pass pass:copymanga \
  --out CopyMangaMobile_2.3.apk "$OUT/app-aligned.apk"

# 校验：manifest 硬编码的版本号必须与构建参数一致（aapt2 --version-name 不会覆盖 manifest）
MF_VER=$("$BT/aapt2.exe" dump badging CopyMangaMobile_2.3.apk 2>/dev/null | grep -o "versionName='[^']*'" | head -1 | cut -d"'" -f2)
if [ "$MF_VER" != "2.3" ]; then
  echo "!! 版本号不一致：APK 内为 '$MF_VER'，期望 '2.3'"
  echo "   请同步修改 AndroidManifest.xml 的 android:versionName"
  exit 1
fi

echo "==> 完成"
ls -la CopyMangaMobile_2.3.apk
