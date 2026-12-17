#!/bin/sh
# 三个可运行示例：
#   HandshakeFlow        一次完整的前向保密握手（14 项断言）
#   EphemeralVsEnvelope  会话密钥 vs 长期密钥，信封该用哪个（16 项断言）
#   Bench                加解密吞吐，回答"旧手机扛不扛得住"
set -e
cd "$(dirname "$0")/.."
BC=build/bcprov-jdk18on-1.78.jar
[ -f "$BC" ] || ./build.sh > /dev/null
mkdir -p build/examples

echo "########## 1/3 前向保密握手 ##########"
javac -encoding UTF-8 -cp "build/classes:$BC" -d build/examples examples/HandshakeFlow.java
java -cp "build/examples:build/classes:$BC" HandshakeFlow

echo
echo "########## 2/3 信封为什么不能用会话密钥 ##########"
javac -encoding UTF-8 -cp "build/classes:$BC" -d build/examples examples/EphemeralVsEnvelope.java
java -cp "build/examples:build/classes:$BC" EphemeralVsEnvelope

echo
echo "########## 3/3 旧手机扛不扛得住 ##########"
javac -encoding UTF-8 -cp "build/classes:$BC" -d build/examples examples/Bench.java
java -cp "build/examples:build/classes:$BC" Bench
