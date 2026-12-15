#!/usr/bin/env bash
# crypto-core 构建与自测（无 Maven/Gradle 依赖）
# 用法: ./build.sh            编译 + 跑自测
#       ./build.sh clean      只清理
set -euo pipefail
cd "$(dirname "$0")"

OUT=build
BC_VER=1.78
BC_JAR="$OUT/bcprov-jdk18on-$BC_VER.jar"
BC_URL="https://repo1.maven.org/maven2/org/bouncycastle/bcprov-jdk18on/$BC_VER/bcprov-jdk18on-$BC_VER.jar"

if [ "${1:-}" = "clean" ]; then rm -rf "$OUT"; echo "已清理"; exit 0; fi

mkdir -p "$OUT"

if [ ! -f "$BC_JAR" ]; then
  echo "[1/3] 下载 BouncyCastle $BC_VER"
  # 国内镜像优先，失败回退官方
  for u in \
    "https://maven.aliyun.com/repository/public/org/bouncycastle/bcprov-jdk18on/$BC_VER/bcprov-jdk18on-$BC_VER.jar" \
    "$BC_URL"; do
    if curl -fsSL --max-time 120 "$u" -o "$BC_JAR"; then echo "  来源: $u"; break; fi
  done
  [ -s "$BC_JAR" ] || { echo "下载失败，请手动放置 $BC_JAR"; exit 1; }
else
  echo "[1/3] 已有 BouncyCastle"
fi

echo "[2/3] 编译"
javac --release 11 -encoding UTF-8 -cp "$BC_JAR" -d "$OUT/classes" \
  src/ring/cipher/crypto/*.java selftest/*.java

echo "[3/3] 自测"
java -cp "$OUT/classes:$BC_JAR" selftest.CryptoSelfTest
