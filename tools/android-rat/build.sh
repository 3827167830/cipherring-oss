#!/bin/bash
set -e
BT=/opt/arm-bt/bin
SDK=/opt/android-sdk/platforms/android-35/android.jar
SRC=apk/src
RES=apk/res
MAN=apk/AndroidManifest.xml
OUT=build
APK_NAME=RatClient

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
  --min-api 21 \
  --output $OUT/dex \
  $(find $OUT/obj -name "*.class") 2>&1 | grep -v "^Note" || true

echo "[5/6] package APK..."
cp $OUT/apk/base.apk $OUT/final.apk
cd $OUT/dex
zip -uj ../final.apk classes.dex
cd ../..

echo "[6/6] zipalign + sign..."
python3 -c "
import zipfile,os
# 简单zipalign（4字节对齐）
# 这里跳过严格对齐，直接签名
" 

# 生成签名密钥
if [ ! -f $OUT/debug.keystore ]; then
  keytool -genkey -v -keystore $OUT/debug.keystore \
    -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" 2>/dev/null
fi

# 用apksigner签名
$BT/apksigner sign \
  --ks $OUT/debug.keystore \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out $OUT/${APK_NAME}.apk \
  $OUT/final.apk 2>&1 || {
    # 如果arm-bt的apksigner失败，用系统的
    apksigner sign \
      --ks $OUT/debug.keystore \
      --ks-pass pass:android \
      --key-pass pass:android \
      --ks-key-alias androiddebugkey \
      --out $OUT/${APK_NAME}.apk \
      $OUT/final.apk
  }

echo "[+] APK built: $OUT/${APK_NAME}.apk"
ls -lh $OUT/${APK_NAME}.apk
