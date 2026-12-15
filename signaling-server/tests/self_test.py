#!/usr/bin/env python3
"""signaling-server 端到端自测：真起服务 + 两个 TCP 客户端走完整协议。

覆盖：创建房间、加入房间、成员广播、信令转发、邀请码错误、重复房号、身份顶替。
用法: python3 tests/self_test.py [port]    (需服务已在 port 上运行)
"""
import json
import socket
import sys
import time

HOST = "127.0.0.1"
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 9877
TIMEOUT = 5.0

passed = 0
failed = 0


class Client:
    def __init__(self, name):
        self.name = name
        self.sock = socket.create_connection((HOST, PORT), timeout=TIMEOUT)
        self.buf = b""

    def send(self, obj):
        line = json.dumps(obj, ensure_ascii=False) + "\n"
        self.sock.sendall(line.encode())

    def recv(self, want_type=None, timeout=TIMEOUT):
        """按行读，直到拿到 want_type 的消息；超时返回 None。"""
        deadline = time.time() + timeout
        while time.time() < deadline:
            self.sock.settimeout(max(0.1, deadline - time.time()))
            try:
                chunk = self.sock.recv(65536)
            except socket.timeout:
                break
            if not chunk:
                break
            self.buf += chunk
            while b"\n" in self.buf:
                line, self.buf = self.buf.split(b"\n", 1)
                line = line.strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line.decode())
                except Exception:
                    continue
                if want_type is None or msg.get("type") == want_type:
                    return msg
        return None

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


def check(name, ok, extra=""):
    global passed, failed
    if ok:
        passed += 1
        print("  PASS  " + name)
    else:
        failed += 1
        print("  FAIL  " + name + (("  <- " + extra) if extra else ""))


def main():
    a = Client("A")
    b = Client("B")
    c = Client("C")

    # 1 创建房间
    a.send({"type": "create", "from": "selfA", "pubfp": "fpA", "pubkey": "pkA"})
    created = a.recv("created")
    check("创建房间返回 created", created is not None, str(created))
    if not created:
        sys.exit(1)
    room = created.get("room")
    code = created.get("inviteCode")
    check("房间号非空", bool(room))
    check("邀请码 6 位", isinstance(code, str) and len(code) == 6, str(code))

    # 2 邀请码错误必须被拒
    b.send({"type": "join", "room": room, "inviteCode": "000000", "from": "selfB", "pubfp": "fpB"})
    err = b.recv("error")
    check("错误邀请码被拒", err is not None and "邀请码" in err.get("message", ""), str(err))

    # 3 正确加入
    b.send({"type": "join", "room": room, "inviteCode": code, "from": "selfB", "pubfp": "fpB", "pubkey": "pkB"})
    joined = b.recv("joined")
    check("加入房间返回 joined", joined is not None, str(joined))
    peers = (joined or {}).get("peers") or []
    check("成员列表含房主", "selfA" in peers, str(peers))

    # 4 房主收到 peer-joined
    pj = a.recv("peer-joined")
    check("房主收到 peer-joined", pj is not None and pj.get("from") == "selfB", str(pj))

    # 5 信令转发：A -> B
    payload = {"sdp": "v=0 o=- 1 1 IN IP4 0.0.0.0", "mode": "chat"}
    a.send({"type": "signal", "to": "selfB", "data": payload})
    sig = b.recv("signal")
    check("信令转发到目标", sig is not None and sig.get("from") == "selfA", str(sig))
    check("信令载荷完整", (sig or {}).get("data") == payload, str((sig or {}).get("data")))

    # 6 反向信令：B -> A
    b.send({"type": "signal", "to": "selfA", "data": {"answer": "ok"}})
    sig2 = a.recv("signal")
    check("反向信令转发", sig2 is not None and sig2.get("from") == "selfB", str(sig2))

    # 7 重复创建同一固定房号必须拒绝（不能顶掉原房）
    c.send({"type": "create", "from": "selfC", "pubfp": "fpC", "roomId": room})
    err2 = c.recv("error")
    check("重复房号被拒", err2 is not None, str(err2))

    # 8 身份顶替：另一个连接用已有 peerId 建新房必须被拒
    d = Client("D")
    d.send({"type": "create", "from": "selfA", "pubfp": "fake", "roomId": "ROOM_TAKEOVER"})
    err3 = d.recv("error")
    check("同身份顶替被拒", err3 is not None and "在线" in err3.get("message", ""), str(err3))
    d.close()

    # 9 加入不存在的房间
    c.send({"type": "join", "room": "NOSUCHROOM", "inviteCode": "123456", "from": "selfC"})
    err4 = c.recv("error")
    check("不存在房间被拒", err4 is not None and "不存在" in err4.get("message", ""), str(err4))

    a.close()
    b.close()
    c.close()

    print()
    print("结果: %d 通过, %d 失败" % (passed, failed))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
