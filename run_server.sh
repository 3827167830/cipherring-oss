#!/bin/sh
# CipherRing 服务端一键启动：信令 + 离线信封。
#
#   ./run_server.sh                    # 默认 9879 信令 / 8091 信封,数据放 ~/srvctl
#   ./run_server.sh --sig-port 9000    # 换信令端口
#   ./run_server.sh --no-tls           # 明文物令(仅内网调试,客户端会拒绝连)
#   CR_DATA_DIR=/var/lib/cipherring ./run_server.sh
#
# 首次运行会生成自签 TLS 证书并打印它的 SHA-256 指纹。
# 客户端靠证书固定识别服务端,必须把这个指纹填进
#   app/src/ring/cipher/app/SignalingClient.java 的 TLS_PIN(去掉冒号,转小写)
# 否则客户端会拒绝连接 —— 这是有意的,防止中间人。
#
# Ctrl-C 两个服务一起退出。没有 systemd、没有 docker,一台旧手机或 1 核 VPS 就够。

set -e

SIG_PORT=9879
ENV_PORT=8091
DATA_DIR="${CR_DATA_DIR:-$HOME/srvctl}"
TLS_PASS="${CR_TLS_PASS:-cipher123}"
USE_TLS=1
HERE=$(cd "$(dirname "$0")" && pwd)

while [ $# -gt 0 ]; do
    case "$1" in
        --sig-port) SIG_PORT="$2"; shift 2 ;;
        --env-port) ENV_PORT="$2"; shift 2 ;;
        --data-dir) DATA_DIR="$2"; shift 2 ;;
        --no-tls)   USE_TLS=0; shift ;;
        -h|--help)  sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（--help 看用法）" >&2; exit 2 ;;
    esac
done

need() { command -v "$1" >/dev/null 2>&1 || { echo "缺 $1,先装上再来" >&2; exit 1; }; }
need java
need python3

mkdir -p "$DATA_DIR"

# ---------- 1. 信令服务 ----------
SIG_OUT="$HERE/signaling-server/build/classes"
if [ ! -f "$SIG_OUT/SignalingServer.class" ]; then
    echo "[1/4] 编译信令服务..."
    mkdir -p "$SIG_OUT"
    javac -encoding UTF-8 -d "$SIG_OUT" "$HERE"/signaling-server/src/*.java
else
    echo "[1/4] 信令服务已编译,跳过"
fi

# ---------- 2. TLS 证书 ----------
KS="$DATA_DIR/sig.p12"
if [ "$USE_TLS" = "1" ]; then
    if [ -f "$KS" ]; then
        echo "[2/4] TLS 证书已存在"
    else
        echo "[2/4] 生成自签 TLS 证书..."
        need keytool
        keytool -genkeypair -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA \
            -alias cipher -dname "CN=cipherring" -validity 3650 \
            -keystore "$KS" -storetype PKCS12 \
            -storepass "$TLS_PASS" -keypass "$TLS_PASS" >/dev/null 2>&1
        chmod 600 "$KS"
    fi
    PIN=$(keytool -list -v -keystore "$KS" -storepass "$TLS_PASS" 2>/dev/null \
          | grep -i "SHA256:" | head -1 \
          | sed 's/.*SHA256: *//' | tr -d ' \t\r' | tr 'A-F' 'a-f' | tr -d ':')
else
    echo "[2/4] 跳过 TLS（--no-tls,仅限内网调试）"
    PIN=""
fi

# ---------- 3. 信封 PSK ----------
PSK_FILE="$DATA_DIR/env.txt"
if [ ! -s "$PSK_FILE" ]; then
    echo "[3/4] 生成信封共享密钥..."
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -hex 24 > "$PSK_FILE"
    else
        python3 -c 'import secrets;print(secrets.token_hex(24))' > "$PSK_FILE"
    fi
    chmod 600 "$PSK_FILE"
else
    echo "[3/4] 信封密钥已存在"
fi

# ---------- 4. 启动 ----------
cleanup() {
    [ -n "$ENV_PID" ] && kill "$ENV_PID" 2>/dev/null || true
    echo
    echo "已停止。"
}
trap cleanup EXIT INT TERM

echo "[4/4] 启动信封服务 (端口 $ENV_PORT)..."
CR_ENV_PORT="$ENV_PORT" CR_DATA_DIR="$DATA_DIR" CR_PSK_FILE="$PSK_FILE" \
    python3 "$HERE/envelope-server/src/envelope_server.py" \
    > "$DATA_DIR/envelope.log" 2>&1 &
ENV_PID=$!

i=0
while [ $i -lt 40 ]; do
    if python3 -c "import socket;socket.create_connection(('127.0.0.1',$ENV_PORT),1).close()" 2>/dev/null; then
        break
    fi
    i=$((i + 1))
    sleep 0.25
done
if [ $i -ge 40 ]; then
    echo "信封服务没起来,看 $DATA_DIR/envelope.log" >&2
    exit 1
fi

IP=$(hostname -I 2>/dev/null | awk '{print $1}')
[ -n "$IP" ] || IP=$(python3 -c "import socket;s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM);s.connect(('8.8.8.8',80));print(s.getsockname()[0])" 2>/dev/null || echo "127.0.0.1")

cat <<EOF

  服务已就绪
  ────────────────────────────────────────────
  信令服务    $IP:$SIG_PORT     （TCP,行式 JSON）
  信封服务    $IP:$ENV_PORT     （HTTP,零知识队列）
  信封密钥    $PSK_FILE
              客户端要填同一个,内容自己 cat 出来抄
  数据目录    $DATA_DIR
  ────────────────────────────────────────────
EOF

if [ -n "$PIN" ]; then
cat <<EOF
  TLS 证书指纹（客户端 TLS_PIN 填这个）
    $PIN
  换证书后指纹会变,客户端必须同步改,否则连不上。

EOF
else
cat <<EOF
  !!! 明文物令已开启 —— 客户端会拒绝连接（防止静默降级）!!!
  仅限本机调试。正常部署请去掉 --no-tls。

EOF
fi

cat <<EOF
  两个客户端填上面两个地址,任一方点「创建房间」拿到邀请码,
  另一方输入邀请码即可加入。Ctrl-C 停服。

EOF

exec java -Dcipher.tls.keystore="$KS" -Dcipher.tls.pass="$TLS_PASS" \
     -cp "$SIG_OUT" SignalingServer "$SIG_PORT"
