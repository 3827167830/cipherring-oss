#!/bin/bash
# aimbot 构建脚本：aapt2 编译资源 → link → javac → d8 → 打包 → apksigner
set -e
BT=/opt/arm-bt/bin
SDK=/opt/android-sdk/platforms/android-35/android.jar
SRC=src
RES=res
MAN=AndroidManifest.xml
OUT=build

rm -rf $OUT && mkdir -p $OUT/gen $OUT/obj $OUT/dex $OUT/apk

echo "[1/6] aapt2 compile resources..."
$BT/aapt2 compile --dir $RES -o $OUT/res.zip

echo "[2/6] aapt2 link..."
$BT/aapt2 link -o $OUT/apk/base.apk \
  -I $SDK \
  --manifest $MAN \
  --java $OUT/gen \
  --auto-add-overlay \
  $OUT/res.zip

echo "[3/6] javac compile..."
find $SRC -name "*.java" > $OUT/sources.txt
find $OUT/gen -name "*.java" >> $OUT/sources.txt
javac -source 1.8 -target 1.8 \
  -classpath $SDK \
  -d $OUT/obj \
  @$OUT/sources.txt 2>&1 | grep -v "^Note" || true

echo "[4/6] d8 dex..."
$BT/d8 --release \
  --lib $SDK \
  --min-api 26 \
  --output $OUT/dex \
  $(find $OUT/obj -name "*.class") 2>&1 | grep -v "^Note" || true

echo "[5/6] package APK..."
cp $OUT/apk/base.apk $OUT/final.apk
(cd $OUT/dex && zip -uj ../final.apk classes.dex >/dev/null)

echo "[6/6] sign..."
if [ ! -f $OUT/debug.keystore ]; then
  keytool -genkey -v -keystore $OUT/debug.keystore \
    -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android \
    -dname "CN=AimAssist,O=test,C=CN" 2>/dev/null
fi
$BT/apksigner sign \
  --ks $OUT/debug.keystore \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out $OUT/AimAssist.apk \
  $OUT/final.apk 2>/dev/null

echo "[+] APK built: $OUT/AimAssist.apk"
ls -lh $OUT/AimAssist.apk
