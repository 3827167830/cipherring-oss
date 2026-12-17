#!/bin/sh
# 两个可运行示例：
#   HandshakeFlow        一次完整的前向保密握手（14 项断言）
#   EphemeralVsEnvelope  会话密钥 vs 长期密钥，信封该用哪个（16 项断言）
set -e
cd "$(dirname "$0")/.."
BC=build/bcprov-jdk18on-1.78.jar
[ -f "$BC" ] || ./build.sh > /dev/null
mkdir -p build/examples
javac -encoding UTF-8 -cp "build/classes:$BC" -d build/examples \
    examples/HandshakeFlow.java examples/EphemeralVsEnvelope.java
echo "########## 1/2 前向保密握手 ##########"
java -cp "build/examples:build/classes:$BC" HandshakeFlow
echo
echo "########## 2/2 信封为什么不能用会话密钥 ##########"
java -cp "build/examples:build/classes:$BC" EphemeralVsEnvelope
