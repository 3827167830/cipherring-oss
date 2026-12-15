#!/usr/bin/env bash
# signaling-server 构建与端到端自测（纯 JDK，无外部依赖）
# 用法: ./build.sh          编译 + 起服务 + 跑自测
#       ./build.sh clean    只清理
set -euo pipefail
cd "$(dirname "$0")"

OUT=build
PORT=${TEST_PORT:-19879}

if [ "${1:-}" = "clean" ]; then rm -rf "$OUT"; echo "已清理"; exit 0; fi

mkdir -p "$OUT/classes"

echo "[1/3] 编译"
javac --release 11 -encoding UTF-8 -d "$OUT/classes" src/*.java

echo "[2/3] 启动服务 (port $PORT)"
java -cp "$OUT/classes" SignalingServer "$PORT" > "$OUT/server.log" 2>&1 &
SERVER_PID=$!
cleanup() {
  if kill -0 "$SERVER_PID" 2>/dev/null; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

# 等端口可连（最多 15 秒）
ready=0
for _ in $(seq 1 30); do
  if python3 - "$PORT" <<'PY' 2>/dev/null
import socket, sys
s = socket.socket()
s.settimeout(0.5)
try:
    s.connect(("127.0.0.1", int(sys.argv[1])))
    sys.exit(0)
except Exception:
    sys.exit(1)
finally:
    s.close()
PY
  then ready=1; break; fi
  sleep 0.5
done

if [ "$ready" -ne 1 ]; then
  echo "服务未能在 15 秒内就绪，日志尾部："
  tail -20 "$OUT/server.log"
  exit 1
fi
echo "  服务已就绪"

echo "[3/3] 端到端自测"
python3 tests/self_test.py "$PORT"
rc=$?

echo
echo "服务日志尾部："
tail -8 "$OUT/server.log" || true
exit $rc
