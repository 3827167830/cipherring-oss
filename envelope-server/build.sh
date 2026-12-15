#!/usr/bin/env bash
# envelope-server 自测（自带临时 HOME 与随机端口，不碰任何现有实例）
set -euo pipefail
cd "$(dirname "$0")"

if ! command -v python3 >/dev/null 2>&1; then
  echo "需要 python3"; exit 1
fi

echo "语法检查"
python3 -m py_compile src/envelope_server.py && echo "  OK"

echo "自测"
exec python3 tests/self_test.py
