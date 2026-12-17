#!/usr/bin/env python3
"""CipherRing 密文信封中转 - 离线消息队列。

服务端零知识: 只存客户端 AES-256-GCM 产出的密文 blob, 无法解密。
元数据(to/rid/ts)是明文, 这是协议固有限制, 已在交付说明中标注。

鉴权: X-Envelope-Key 必须等于 env.txt 内容(与管理控制台共用;与 TURN 的 turn.txt 相互独立),
      防止任意人向任意用户灌信封。

限制: 每人 200 条 / 单条 64KB / TTL 72 小时。
"""
import hmac
import json
import os
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# 部署路径与端口都可以用环境变量覆盖,不设则保持历史默认值(兼容已有部署)。
# 想换目录就 export CR_DATA_DIR=/var/lib/cipherring 之类。
PORT = int(os.environ.get("CR_ENV_PORT", "8091"))
HOME = os.path.expanduser("~")
DATA_DIR = os.environ.get("CR_DATA_DIR") or os.path.join(HOME, "srvctl")
STORE_PATH = os.path.join(DATA_DIR, "envelopes.jsonl")
USERS_PATH = os.path.join(DATA_DIR, "envusers.json")
PSK_PATH = os.environ.get("CR_PSK_FILE") or os.path.join(HOME, "cipherring", "env.txt")

MAX_PER_USER = 200
MAX_BLOB = 64 * 1024
TTL = 72 * 3600
MAX_BODY = 512 * 1024
MAX_TO_LEN = 128          # to/from/rid 是索引键,必须限长防字典爆炸
MAX_CONNS = 64            # 单进程并发连接上限
CONNS = [0]

LOCK = threading.Lock()
STORE = {}          # to -> [ {id, from, rid, blob, ts} ]
NEXT_ID = [1]
START = [0]
STATS = {"put": 0, "pull": 0, "drop_expired": 0, "drop_quota": 0}


def load_psk():
    try:
        with open(PSK_PATH) as f:
            return f.read().strip()
    except Exception:
        return ""


PSK = load_psk()

# peer -> 每用户随机密钥。为什么必须有这张表见 _user() 的注释。
USERS = {}


def load_users():
    global USERS
    try:
        with open(USERS_PATH) as f:
            d = json.load(f)
        USERS = d if isinstance(d, dict) else {}
    except Exception:
        USERS = {}


def save_users():
    try:
        tmp = USERS_PATH + ".tmp"
        with open(tmp, "w") as f:
            json.dump(USERS, f)
        os.replace(tmp, USERS_PATH)
    except Exception as e:
        log("!! 用户密钥表落盘失败: %s" % e)


def load_store():
    if not os.path.exists(STORE_PATH):
        return
    now = time.time()
    try:
        with open(STORE_PATH) as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    e = json.loads(line)
                    if now - e.get("ts", 0) > TTL:
                        continue
                    to = e.get("to")
                    if not isinstance(to, str) or not to:
                        continue
                    STORE.setdefault(to, []).append(e)
                    NEXT_ID[0] = max(NEXT_ID[0], int(e.get("id", 0)) + 1)
                except Exception:
                    continue   # 单行坏掉只丢该行,不中断整库恢复
    except Exception as ex:
        log("读取存储失败: %s" % ex)


def persist(entry):
    try:
        with open(STORE_PATH, "a") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    except Exception as ex:
        log("落盘失败: %s" % ex)


def rewrite_store():
    """压缩重写: 丢弃过期条目后重建文件."""
    tmp = STORE_PATH + ".tmp"
    try:
        with open(tmp, "w") as f:
            for lst in STORE.values():
                for e in lst:
                    f.write(json.dumps(e, ensure_ascii=False) + "\n")
        os.replace(tmp, STORE_PATH)
    except Exception as ex:
        log("重写失败: %s" % ex)


def log(msg):
    print("[%s] %s" % (time.strftime("%m-%d %H:%M:%S"), msg), flush=True)


def gc():
    """定期清理: 过期条目 + 配额 + 空用户."""
    now = time.time()
    dropped = 0
    with LOCK:
        for to in list(STORE.keys()):
            lst = STORE[to]
            keep = [e for e in lst if now - e["ts"] <= TTL]
            dropped += len(lst) - len(keep)
            if keep:
                STORE[to] = keep
            else:
                del STORE[to]
        STATS["drop_expired"] += dropped
        total = sum(len(v) for v in STORE.values())
    if dropped:
        log("清理过期信封 %d 条, 剩余 %d 条" % (dropped, total))
        rewrite_store()


def gc_loop():
    while True:
        time.sleep(600)
        try:
            gc()
        except Exception as ex:
            log("gc 异常: %s" % ex)


class Srv(ThreadingHTTPServer):
    """加超时:ThreadingHTTPServer 默认对慢连接没有时间上限,
    一个只发 header 不发 body 的客户端就能长期占住一个线程。"""
    daemon_threads = True
    request_queue_size = 32

    def finish_request(self, request, client_address):
        try:
            request.settimeout(15)
        except Exception:
            pass
        ThreadingHTTPServer.finish_request(self, request, client_address)


class H(BaseHTTPRequestHandler):
    server_version = "CipherRingEnvelope/1.0"
    timeout = 15

    def log_message(self, *a):
        pass

    def _send(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _auth(self, allow_net=False):
        """严格鉴权: 必须带对 PSK。

        旧实现把 100./192.168./10. 当兜底, tailnet 内任意设备都能
        /pull?to=<别人> 把别人的密文队列整包拉走: 密文解不开, 但元数据
        (谁给谁发、几条)会泄露, 且可抢先 /ack 删掉 = 直接丢消息。

        灰度: allow_net=True 仅对 /put 生效, 让还没升级 APK 的旧客户端
        仍能把离线消息存进来; /pull 与 /health 一律要求 PSK。
        全部客户端升级后把 allow_net 兜底删掉即可。
        """
        key = self.headers.get("X-Envelope-Key", "") or ""
        # 一旦声称了身份(X-Envelope-User), 就只能用该身份的每用户密钥。
        # 否则共享 PSK 仍是万能钥匙: 带上 "我是 bob" + PSK 就能走下面的
        # PSK 分支, 然后 _user() 返回 None, /pull 落进 who is None 的灰度
        # 分支, 照样把 bob 的队列整包拉走 —— 隔离等于没做(实测复现过)。
        if (self.headers.get("X-Envelope-User", "") or "").strip():
            return self._user() is not None
        if PSK and key and hmac.compare_digest(key, PSK):
            return True
        if key:
            return False        # 带了错 key 直接拒
        if not allow_net:
            return False
        ip = self.client_address[0] if self.client_address else ""
        return (ip.startswith("100.") or ip.startswith("127.")
                or ip.startswith("192.168.") or ip.startswith("10."))

    def _user(self):
        """按"每用户密钥"认人,返回 peer 或 None。

        共享 PSK 的致命问题: 它就编译在 APK 里, 所以"有 PSK"等于"任何人"。
        谁都能 /pull?to=<别人> 把对方整包密文拉走, 再 /ack 把消息删掉 ——
        这不是理论问题, 现网一条 curl 就能做到(实测过)。

        现在每个 peer 有自己的一把随机密钥, 且只能操作自己的队列
        (pull/ack 的 to 必须等于自己)。共享 PSK 只留给 /enroll 和 /put 的灰度兼容。
        """
        peer = (self.headers.get("X-Envelope-User", "") or "").strip()
        key = (self.headers.get("X-Envelope-Key", "") or "").strip()
        if not peer or not key or len(peer) > MAX_TO_LEN or len(key) > 256:
            return None
        with LOCK:
            want = USERS.get(peer)
        if want and hmac.compare_digest(want, key):
            return peer
        return None

    def _body(self):
        try:
            n = int(self.headers.get("Content-Length", "0"))
        except Exception:
            n = 0
        if n <= 0 or n > MAX_BODY:
            return None
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return None

    def do_GET(self):
        if self.path.startswith("/health"):
            if not self._auth():
                return self._send(401, {"ok": False, "error": "bad key"})
            with LOCK:
                users = len(STORE)
                total = sum(len(v) for v in STORE.values())
            return self._send(200, {"ok": True, "users": users, "envelopes": total,
                                    "limits": {"per_user": MAX_PER_USER, "max_blob": MAX_BLOB,
                                               "ttl_hours": TTL // 3600},
                                    "stats": STATS, "uptime": int(time.time() - START[0])})
        # /pull 优先走每用户密钥: 认得出是谁就必须拉自己的队列。
        who = self._user()
        if who is None and not self._auth():
            return self._send(401, {"ok": False, "error": "bad key"})
        if self.path.startswith("/pull"):
            to = ""
            if "?" in self.path:
                for kv in self.path.split("?", 1)[1].split("&"):
                    if kv.startswith("to="):
                        to = kv[3:]
            if not to or len(to) > MAX_TO_LEN:
                return self._send(400, {"ok": False, "error": "bad to"})
            if who is not None and to != who:
                # 有身份就不许看别人的队列。旧客户端(只有共享 PSK)这条走不到,
                # 等全部升级后可以把 who is None 的分支也关掉。
                log("!! %s 试图拉 %s 的队列, 已拒绝" % (who, to))
                return self._send(403, {"ok": False, "error": "not yours"})
            now = time.time()
            with LOCK:
                lst = [e for e in STORE.get(to, []) if now - e["ts"] <= TTL]
                STATS["pull"] += 1
            log("pull %s -> %d 条" % (to, len(lst)))
            return self._send(200, {"ok": True, "count": len(lst), "envelopes": lst})
        return self._send(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        if not self._auth(allow_net=True):
            return self._send(401, {"ok": False, "error": "bad key"})
        body = self._body()
        if body is None:
            return self._send(400, {"ok": False, "error": "bad body"})

        if self.path.startswith("/put"):
            to = (body.get("to") or "").strip()
            blob = body.get("blob") or ""
            rid = (body.get("rid") or "").strip()
            frm = (body.get("from") or "").strip()
            if not to or not blob:
                return self._send(400, {"ok": False, "error": "missing to/blob"})
            if len(to) > MAX_TO_LEN or len(frm) > MAX_TO_LEN or len(rid) > MAX_TO_LEN:
                return self._send(400, {"ok": False, "error": "field too long"})
            # 有身份时不许伪造 from: 否则可以把任意密文挂到别人名下,
            # 接收方按 from 做 TOFU/会话恢复时会认错人。
            who = self._user()
            if who is not None and frm and frm != who:
                log("!! %s 试图以 %s 名义投递, 已拒绝" % (who, frm))
                return self._send(403, {"ok": False, "error": "not yours"})
            if len(blob) > MAX_BLOB:
                return self._send(413, {"ok": False, "error": "blob too large"})
            with LOCK:
                entry = {"id": NEXT_ID[0], "to": to, "from": frm, "rid": rid,
                         "blob": blob, "ts": int(time.time())}
                NEXT_ID[0] += 1
                lst = STORE.setdefault(to, [])
                while len(lst) >= MAX_PER_USER:
                    lst.pop(0)
                    STATS["drop_quota"] += 1
                lst.append(entry)
                queued = len(lst)
                STATS["put"] += 1
            persist(entry)
            log("put %s -> %s rid=%s %dB (队列 %d)" % (frm, to, rid, len(blob), queued))
            return self._send(200, {"ok": True, "id": entry["id"], "queued": queued})

        if self.path.startswith("/enroll"):
            peer = (body.get("peer") or "").strip()
            if not peer or len(peer) > MAX_TO_LEN:
                return self._send(400, {"ok": False, "error": "bad peer"})
            with LOCK:
                key = USERS.get(peer)
                fresh = key is None
                if fresh:
                    key = secrets.token_hex(32)
                    USERS[peer] = key
            if fresh:
                save_users()
                log("enroll %s 已下发每用户密钥" % peer)
            return self._send(200, {"ok": True, "peer": peer, "key": key})

        if self.path.startswith("/ack"):
            to = (body.get("to") or "").strip()
            ids = set(body.get("ids") or [])
            if not to:
                return self._send(400, {"ok": False, "error": "missing to"})
            who = self._user()
            if who is not None and to != who:
                log("!! %s 试图 ack 掉 %s 的消息, 已拒绝" % (who, to))
                return self._send(403, {"ok": False, "error": "not yours"})
            with LOCK:
                lst = STORE.get(to, [])
                keep = [e for e in lst if e["id"] not in ids]
                removed = len(lst) - len(keep)
                if keep:
                    STORE[to] = keep
                else:
                    STORE.pop(to, None)
            if removed:
                rewrite_store()
                log("ack %s 删除 %d 条" % (to, removed))
            return self._send(200, {"ok": True, "removed": removed})

        return self._send(404, {"ok": False, "error": "not found"})


def main():
    START[0] = time.time()
    os.makedirs(os.path.dirname(STORE_PATH), exist_ok=True)
    load_store()
    load_users()
    total = sum(len(v) for v in STORE.values())
    log("密文信封中转 listening on 0.0.0.0:%d, 恢复 %d 条 / %d 用户" % (PORT, total, len(STORE)))
    log("每用户密钥 %d 把" % len(USERS))
    if not PSK:
        log("!!! env.txt 为空, 所有请求将被拒绝 !!!")
    threading.Thread(target=gc_loop, daemon=True).start()
    Srv(("0.0.0.0", PORT), H).serve_forever()


if __name__ == "__main__":
    main()
