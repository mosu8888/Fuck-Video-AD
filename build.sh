#!/bin/bash
set -e
export PATH=/tmp/tools/jre/bin:$PATH
cd /tmp/app
BT=/tmp/tools/sdk/build-tools/android-14
AJ=/tmp/tools/sdk/platforms/android-34/android.jar
rm -rf /tmp/build/gen /tmp/build/classes /tmp/build/dex
mkdir -p /tmp/build/gen /tmp/build/classes /tmp/build/dex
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
