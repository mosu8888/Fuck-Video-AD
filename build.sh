#!/bin/bash
# v17.3: 出包前强制对齐仓库源码，杜绝「/tmp/app 是旧快照」编出新旧混包。
# SRC 指向本次要编译的仓库工作副本（repo clone / 解包目录）；不设就用 /tmp/app。
set -e
export PATH=/tmp/tools/jre/bin:$PATH

SRC="${FVA_SRC:-/tmp/app}"
if [ -n "$FVA_SYNC_FROM" ]; then
  # 可选：先把最新仓库同步到 SRC（需要 git 或已解包的源码目录）
  echo "[build] sync $FVA_SYNC_FROM -> $SRC"
  rm -rf "$SRC/.stale" && mkdir -p "$SRC/.stale"
  cp -a "$FVA_SYNC_FROM"/. "$SRC"/
fi
cd "$SRC"
BT=/tmp/tools/sdk/build-tools/android-14
AJ=/tmp/tools/sdk/platforms/android-34/android.jar
rm -rf /tmp/build/gen /tmp/build/classes /tmp/build/dex
mkdir -p /tmp/build/gen /tmp/build/classes /tmp/build/dex
# ---- 出包前自检：打印真实版本号与 PLATFORMS，避免再出现旧源码混包 ----
MAN_VER=$(grep -oE 'android:versionName="[^"]+"' AndroidManifest.xml | head -1 | sed 's/.*="//;s/"//')
MAN_CODE=$(grep -oE 'android:versionCode="[^"]+"' AndroidManifest.xml | head -1 | sed 's/.*="//;s/"//')
echo "[build] versionName=$MAN_VER versionCode=$MAN_CODE"
PLAT_LINE=$(grep -n 'new String\[\]{"dy"' src/com/sanhe/sv/ui/MainActivity.java | head -1)
echo "[build] PLATFORMS: $PLAT_LINE"
case "$PLAT_LINE" in
  *'"tx"'*) ;;
  *) echo "[build] ABORT: MainActivity 的 PLATFORMS 里没有 tx（这是旧快照，源的清单不是这份）"; exit 1 ;;
esac
# ---------------------------------------------------------------------

$BT/aapt2 compile --dir res -o /tmp/build/res.zip
$BT/aapt2 link -I $AJ --manifest AndroidManifest.xml -o /tmp/build/base.apk --java /tmp/build/gen /tmp/build/res.zip --min-sdk-version 24 --target-sdk-version 34 --auto-add-overlay
java -jar /tmp/dl/ecj.jar -8 -encoding UTF-8 -nowarn -bootclasspath $AJ -d /tmp/build/classes $(find src /tmp/build/gen -name '*.java')
$BT/d8 --release --min-api 24 --lib $AJ --output /tmp/build/dex $(find /tmp/build/classes -name '*.class')
cp /tmp/build/base.apk /tmp/build/unsigned.apk
(cd /tmp/build/dex && zip -q -j /tmp/build/unsigned.apk classes.dex)
$BT/zipalign -f -p 4 /tmp/build/unsigned.apk /tmp/build/aligned.apk
[ -f /tmp/build/debug.keystore ] || keytool -genkeypair -keystore /tmp/build/debug.keystore -storepass android -keypass android -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000
$BT/apksigner sign --ks /tmp/build/debug.keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out /tmp/build/final.apk /tmp/build/aligned.apk
rm -rf /tmp/build/gen
ls -la /tmp/build/final.apk
