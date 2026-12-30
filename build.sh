#!/bin/bash
# 上滑 构建脚本
# 流程：aapt2 编译/链接资源 → ecj 编译 Java → d8 生成 classes.dex → 打包 → zipalign → apksigner 签名
# 依赖：Android SDK（build-tools 含 aapt2/d8/zipalign/apksigner，platforms/android-34）、JDK、Eclipse ECJ 编译器 jar
# 可通过环境变量覆盖：ANDROID_HOME、ECJ_JAR、OUT_DIR、JAVA_BIN
set -e
export PATH="${JAVA_BIN:-/tmp/tools/jre/bin}:$PATH"

cd "$(dirname "$0")"
ROOT=$(pwd)

SDK="${ANDROID_HOME:-/tmp/tools/sdk}"
BT="$SDK/build-tools/android-14"
AJ="$SDK/platforms/android-34/android.jar"
ECJ_JAR="${ECJ_JAR:-/tmp/dl/ecj.jar}"
OUT="${OUT_DIR:-/tmp/build}"

rm -rf "$OUT/gen" "$OUT/classes" "$OUT/dex"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

# 1. 资源
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml -o "$OUT/base.apk" \
    --java "$OUT/gen" "$OUT/res.zip" --min-sdk-version 24 --target-sdk-version 34 --auto-add-overlay

# 2. Java
java -jar "$ECJ_JAR" -8 -nowarn -bootclasspath "$AJ" -d "$OUT/classes" \
    $(find src "$OUT/gen" -name '*.java')

# 3. dex
"$BT/d8" --release --min-api 24 --lib "$AJ" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -j "$OUT/unsigned.apk" classes.dex)

# 4. 对齐与签名（仅生成调试签名，发布请换成自己的 keystore）
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
[ -f "$OUT/debug.keystore" ] || keytool -genkeypair -keystore "$OUT/debug.keystore" -storepass android -keypass android \
    -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000
"$BT/apksigner" sign --ks "$OUT/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$OUT/上滑.apk" "$OUT/aligned.apk"

rm -rf "$OUT/gen"
ls -la "$OUT/上滑.apk"
