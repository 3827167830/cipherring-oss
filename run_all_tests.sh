#!/usr/bin/env bash
# 一键验证三个模块：crypto-core(21) / signaling-server(13) / envelope-server(26)
# 用法: ./run_all_tests.sh
set -uo pipefail
cd "$(dirname "$0")"

TOTAL_FAIL=0

run() {
  local name="$1" dir="$2"
  echo
  echo "========== $name =========="
  if [ ! -x "$dir/build.sh" ]; then chmod +x "$dir/build.sh" 2>/dev/null || true; fi
  if ( cd "$dir" && bash ./build.sh ); then
    echo "---- $name: 通过"
  else
    echo "---- $name: 失败"
    TOTAL_FAIL=$((TOTAL_FAIL + 1))
  fi
}

run "crypto-core"      crypto-core
run "signaling-server" signaling-server
run "envelope-server"  envelope-server

echo
if [ "$TOTAL_FAIL" -eq 0 ]; then
  echo "全部模块通过"
  exit 0
else
  echo "$TOTAL_FAIL 个模块失败"
  exit 1
fi
