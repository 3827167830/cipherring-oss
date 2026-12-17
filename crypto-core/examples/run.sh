#!/bin/sh
# 端到端握手示例：跑通临时密钥交换 -> 验签 -> 派生会话密钥 -> 加解密 -> 前向保密验证
set -e
cd "$(dirname "$0")/.."
BC=build/bcprov-jdk18on-1.78.jar
[ -f "$BC" ] || ./build.sh > /dev/null
mkdir -p build/examples
javac -encoding UTF-8 -cp "build/classes:$BC" -d build/examples examples/HandshakeFlow.java
java -cp "build/examples:build/classes:$BC" HandshakeFlow
