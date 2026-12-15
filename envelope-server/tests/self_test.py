#!/usr/bin/env python3
"""envelope-server 自测：在独立 HOME + 随机端口上真起实例，跑零知识队列与身份隔离用例。

不依赖 pytest，直接 python3 tests/self_test.py。
覆盖：鉴权、enroll 幂等、投递/拉取、越权拉取、错钥、共享 PSK 冒充、伪造 from、ack、字段长度。
"""
import hashlib
import hmac
import json
import os
import random
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "src", "envelope_server.py")

# 客户端侧的收件人哈希规则（与 Android 端一致：HMAC-SHA256 取前 16 字节 → 32 位 hex）
META_SECRET = "selftest-meta-secret"

passed = 0
failed = 0


def hash_id(ident):
    return hmac.new(META_SECRET.encode(), ident.encode(), hashlib.sha256).hexdigest()[:32]


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def req(port, method, path, body=None, headers=None):
    url = "http://127.0.0.1:%d%s" % (port, path)
    data = json.dumps(body).encode() if body is not None else None
    r = urllib.request.Request(url, data=data, method=method)
    r.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        r.add_header(k, v)
    try:
        with urllib.request.urlopen(r, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except Exception:
            return e.code, {}
    except Exception as e:
        return 0, {"error": str(e)}


def check(name, ok, extra=""):
    global passed, failed
    if ok:
        passed += 1
        print("  PASS  " + name)
    else:
        failed += 1
        print("  FAIL  " + name + (("  <- " + extra) if extra else ""))


def main():
    tmp = tempfile.mkdtemp(prefix="envtest-")
    home = os.path.join(tmp, "home")
    os.makedirs(os.path.join(home, "srvctl"))
    os.makedirs(os.path.join(home, "cipherring"))

    psk = "selftest-" + "".join(random.choice("0123456789abcdef") for _ in range(48))
    with open(os.path.join(home, "cipherring", "env.txt"), "w") as f:
        f.write(psk)

    port = free_port()
    server = os.path.join(tmp, "envelope_server.py")
    with open(SRC) as f:
        code = f.read()
    code = code.replace("PORT = 8091", "PORT = %d" % port, 1)
    with open(server, "w") as f:
        f.write(code)

    env = dict(os.environ, HOME=home, PYTHONUNBUFFERED="1")
    log = open(os.path.join(tmp, "server.log"), "wb")
    proc = subprocess.Popen([sys.executable, server], env=env, stdout=log, stderr=log)

    try:
        ready = False
        for _ in range(40):
            if req(port, "GET", "/health", headers={"X-Envelope-Key": psk})[0] == 200:
                ready = True
                break
            time.sleep(0.25)
        check("服务启动并就绪", ready)
        if not ready:
            log.close()
            print(open(os.path.join(tmp, "server.log")).read()[-1500:])
            sys.exit(1)

        A, B = hash_id("alice"), hash_id("bob")
        BLOB = "Q0lQSEVSVEVYVA=="  # 模拟 AES-GCM 密文的 base64

        # 鉴权
        s, _ = req(port, "GET", "/health")
        check("health 无密钥 → 401", s == 401, str(s))
        s, b = req(port, "GET", "/health", headers={"X-Envelope-Key": "wrong"})
        check("health 错密钥 → 401", s == 401, str(s))
        s, b = req(port, "GET", "/health", headers={"X-Envelope-Key": psk})
        check("health 正确 PSK → 200", s == 200 and b.get("ok") is True, str(b))

        # enroll
        s, b = req(port, "POST", "/enroll", {"peer": A}, {"X-Envelope-Key": psk})
        ka = b.get("key", "")
        check("enroll alice 下发密钥", s == 200 and len(ka) == 64, str(b)[:120])
        s, b = req(port, "POST", "/enroll", {"peer": B}, {"X-Envelope-Key": psk})
        kb = b.get("key", "")
        check("enroll bob 下发密钥", s == 200 and len(kb) == 64, str(b)[:120])
        check("两用户密钥不同", ka and kb and ka != kb)
        s, b = req(port, "POST", "/enroll", {"peer": A}, {"X-Envelope-Key": psk})
        check("enroll 幂等不换钥", b.get("key") == ka, "key changed")

        # 投递：alice 用自己的密钥，收件人是 bob 的哈希
        s, b = req(port, "POST", "/put",
                   {"to": B, "from": A, "rid": "rid-1", "blob": BLOB},
                   {"X-Envelope-User": A, "X-Envelope-Key": ka})
        check("alice 投递到 bob", s == 200 and b.get("queued") == 1, str(b))
        eid = b.get("id")

        # 越权拉取
        s, b = req(port, "GET", "/pull?to=" + B, headers={"X-Envelope-User": A, "X-Envelope-Key": ka})
        check("alice 拉 bob 队列 → 403", s == 403 and b.get("error") == "not yours", str(b))
        s, b = req(port, "GET", "/pull?to=" + B, headers={"X-Envelope-User": A, "X-Envelope-Key": kb})
        check("错钥认不出身份 → 401", s == 401 and b.get("error") == "bad key", str(b))
        s, b = req(port, "GET", "/pull?to=" + B, headers={"X-Envelope-User": B, "X-Envelope-Key": psk})
        check("共享 PSK 冒充 bob → 401（万能钥匙失效）", s == 401, str(b))

        # 正常拉取
        s, b = req(port, "GET", "/pull?to=" + B, headers={"X-Envelope-User": B, "X-Envelope-Key": kb})
        check("bob 拉自己队列 → 200 count=1", s == 200 and b.get("count") == 1, str(b))
        envs = b.get("envelopes") or []
        check("信封 from 为 alice 的哈希", envs and envs[0].get("from") == A, str(envs[:1]))
        check("信封 blob 原样返回", bool(envs) and envs[0].get("blob") == BLOB, str(envs[:1]))
        check("信封 id 与投递一致", envs and envs[0].get("id") == eid, str(eid))

        # 伪造 from
        s, b = req(port, "POST", "/put",
                   {"to": A, "from": B, "rid": "rid-x", "blob": "Zm9yZ2U="},
                   {"X-Envelope-User": A, "X-Envelope-Key": ka})
        check("伪造 from → 403", s == 403 and b.get("error") == "not yours", str(b))

        # ack 越权与正常
        s, b = req(port, "POST", "/ack", {"to": B, "ids": [eid]},
                   {"X-Envelope-User": A, "X-Envelope-Key": ka})
        check("ack 他人队列 → 403", s == 403, str(b))
        s, b = req(port, "POST", "/ack", {"to": B, "ids": [eid]},
                   {"X-Envelope-User": B, "X-Envelope-Key": kb})
        check("ack 自己队列 → removed=1", s == 200 and b.get("removed") == 1, str(b))
        s, b = req(port, "GET", "/pull?to=" + B, headers={"X-Envelope-User": B, "X-Envelope-Key": kb})
        check("ack 后队列清空", s == 200 and b.get("count") == 0, str(b))

        # 字段校验
        s, b = req(port, "POST", "/put", {"to": "x" * 200, "blob": "eA=="},
                   {"X-Envelope-Key": psk})
        check("to 超长 → 400", s == 400, str(b))
        s, b = req(port, "POST", "/put", {"blob": "eA=="}, {"X-Envelope-Key": psk})
        check("缺 to → 400", s == 400, str(b))
        # 不带密钥会先被鉴权拦（401），鉴权优先于参数校验是预期行为
        s, b = req(port, "GET", "/pull?to=")
        check("pull 无密钥先被鉴权拦 → 401", s == 401, str(b))
        s, b = req(port, "GET", "/pull?to=", headers={"X-Envelope-Key": psk})
        check("pull 缺 to（已鉴权）→ 400", s == 400, str(b))
        s, b = req(port, "GET", "/nosuch", headers={"X-Envelope-Key": psk})
        check("未知路径 → 404", s == 404, str(b))

        # 配额：超过 MAX_PER_USER 时丢最旧（用 PSK 走灰度分支批量投）
        limit = 200
        for i in range(limit + 2):
            req(port, "POST", "/put", {"to": "spam", "blob": "eA==", "rid": "r%d" % i},
                {"X-Envelope-Key": psk})
        s, b = req(port, "GET", "/pull?to=spam", headers={"X-Envelope-Key": psk})
        check("每用户配额 %d 条封顶" % limit, s == 200 and b.get("count") == limit, str(b.get("count")))

    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        log.close()
        shutil.rmtree(tmp, ignore_errors=True)

    print()
    print("结果: %d 通过, %d 失败" % (passed, failed))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
