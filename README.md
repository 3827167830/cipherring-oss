# CipherRing 开放组件

> **An end-to-end encrypted messenger that runs its own server on a second-hand Android phone.**
>
> 一台旧安卓手机就是你的私密通信服务器：信令、TURN 中继、离线信封队列、看板，
> 全部跑在一台 8GB 的闲置机子上。不需要 VPS，不需要域名，不需要云账号。

[English](#english) · [中文](#这是什么)

---

## English

### What this is

The open protocol layer and crypto core of **CipherRing** — a small E2E encrypted
chat and voice app whose entire backend is one idle Android phone.

| | |
|---|---|
| **Encryption** | X25519 + AES-256-GCM (AEAD), pure Java |
| **Forward secrecy** | Per-session ephemeral X25519, ephemeral public keys authenticated by the long-term key — a leaked identity key cannot decrypt past messages |
| **Offline messages** | Zero-knowledge envelope queue: the server stores ciphertext it cannot open |
| **Voice** | WebRTC DTLS-SRTP, plus a push-to-talk mode |
| **Identity** | TOFU; fingerprints compared out of band |
| **Backend** | Java signaling + Python envelope + Go TURN, all on one phone |

### Why bother

Signal works. But it asks you to trust someone else's servers, and to hand over a phone number.

CipherRing asks you to trust one phone — the one already in your drawer — and nothing else.
Your friends install the APK, scan a room code, and talk. The server sees ciphertext,
timing, and nothing more.

### Try it

```bash
git clone https://github.com/3827167830/cipherring-oss
cd cipherring-oss
./run_all_tests.sh
```

74 assertions across crypto, signaling and envelope. No network access needed
except the BouncyCastle jar download.

Want to watch the crypto work instead of trusting a test report?

```bash
cd crypto-core && sh examples/run.sh
```

Two runnable examples, 30 assertions, no emulator or phone required. The second
one demonstrates why offline envelopes cannot use the session key — the bug this
codebase actually shipped once.

### Run your own server

```bash
./run_server.sh
```

First run compiles the signaling server, generates a self-signed cert and an
envelope PSK, then starts both. Ctrl-C stops both.

It prints your cert's SHA-256 fingerprint. **Paste it into the client before you
build** — the client pins the certificate, so the author's default will not match
your server:

```java
// app/src/ring/cipher/app/SignalingClient.java
static final String TLS_PIN = "<your fingerprint, no colons, lowercase>";
```

A mismatch means no connection at all: the client refuses to fall back to
plaintext, because a silent downgrade would defeat everything below it.

Options `--sig-port` / `--env-port` / `--data-dir` / `--no-tls` (debug only),
env `CR_DATA_DIR` / `CR_TLS_PASS` / `CR_MGMT_BIND`. Both services together sit
around 200 MB, so a second-hand phone is enough.

### Status, honestly

Not audited. No iOS client. PFS is per-session, not per-message.
Envelope traffic still leaks counts and sizes. Read `PROTOCOL.md` §9 before you trust it
with anything that matters.

---

### 一句话

端到端加密语音通话 App「密语圈」的**协议与核心算法**开源部分。

## 这是什么

一个自建的 E2EE 语音/对讲 App，包含：

- **crypto-core** — X25519 临时密钥 + AES-256-GCM 加密引擎，**具备前向保密**（纯 Java，无 Android 依赖）
- **signaling-server** — 轻量信令服务（Java 单文件，~50KB）
- **envelope-server** — 离线消息信封中转（Python，零知识密文队列）

## 目录结构

```
crypto-core/          X25519 + AES-256-GCM 引擎（Java，仅依赖 BouncyCastle）
  src/                实现
  selftest/           35 项自测（纯 main，无 JUnit）
signaling-server/     信令服务（Java 单文件，仅 JDK）
  tests/              13 项端到端自测（真起服务 + 真 TCP 客户端）
envelope-server/      离线信封中转（Python 标准库）
  tests/              26 项自测（临时 HOME + 随机端口，不碰现有实例）
run_all_tests.sh      一键跑完三个模块
```

## 构建与自测

需要 JDK 17+ 与 Python 3.8+，无 Maven / Gradle 依赖。

```bash
./run_all_tests.sh                      # 全部：74 项
cd crypto-core && ./build.sh            # 单模块
cd signaling-server && ./build.sh       # 会自动起服务再关掉
cd envelope-server && ./build.sh
```

推送后 GitHub Actions（`.github/workflows/build.yml`）会在 Ubuntu 上重跑同一套用例。

### 跑起来看

```bash
cd crypto-core && sh examples/run.sh
```

两个示例，共 30 项断言，不需要模拟器也不需要装 App。

**一、完整握手（14 项）**

1. 双方各生成一把一次性 X25519，用长期共享密钥给对方的临时公钥签 HMAC
2. 验签 —— 第三方伪造的临时公钥在这里被拒
3. 双方用一次性密钥派生出同一把会话密钥（长期私钥完全不参与）
4. A 加密、B 解密
5. v1 密钥解不开 v2 密文（所以"双试兼容"不会误判）
6. 模拟双方长期私钥全部泄露，三种方式都还原不出会话密钥

**二、信封为什么不能用会话密钥（16 项）**

这个示例证明的不是"代码能跑"，而是"另一种写法会丢消息"。
它复现了实现前向保密时真实踩到的坑：信封用会话密钥封，
接收方重启后临时私钥没了，那条消息就永久解不开。

1. 会话密钥确实更强 —— 长期私钥泄露也解不开它
2. 但它不能用于延迟投递 —— 重启后新密钥解不开旧密文，旧密文就此永久不可解
3. 换长期密钥封能跨重启，代价是牺牲了前向保密
4. 正确做法：实时通道用会话密钥，离线信封用长期密钥，两种密文交叉解密都失败
5. 拦掉临时公钥交换就退回 v1 —— 协议层拦不住这种降级，
   所以客户端必须把"当前是不是前向保密会话"显示给用户

## 部署一个自己的服务端

```bash
./run_server.sh
```

第一次跑会做三件事：编译信令服务、生成自签 TLS 证书、生成信封共享密钥。
然后前台起信令、后台起信封，Ctrl-C 一起停。

输出长这样：

```
  信令服务    192.168.1.7:9879     （TCP,行式 JSON）
  信封服务    192.168.1.7:8091     （HTTP,零知识队列）
  信封密钥    /root/srvctl/env.txt
  TLS 证书指纹（客户端 TLS_PIN 填这个）
    36762affb68578d25855e7a963b151b83e2ad32500a143a5d1295a214f66fa0c
```

### 装客户端前必须改一个常量

客户端用**证书固定**认服务端，默认 pin 的是作者的证书，你的新证书指纹不一样，
所以必须把自己的指纹填进去：

```java
// app/src/ring/cipher/app/SignalingClient.java
static final String TLS_PIN = "36762affb68578d25855e7a963b151b83e2ad32500a143a5d1295a214f66fa0c";
```

去掉冒号、转小写，然后重新编译。**不填就连不上** —— 客户端 TLS 握手失败会
拒绝以明文连接，这是故意的，防止中间人把加密悄悄降级成明文。

两个客户端还要填同一个信封密钥（就是输出里那个文件的内容）。

### 参数

| 参数 | 默认 | 说明 |
|---|---|---|
| `--sig-port` | 9879 | 信令端口 |
| `--env-port` | 8091 | 信封端口 |
| `--data-dir` | `~/srvctl` | 证书、密钥、日志放哪 |
| `--no-tls` | 关 | 强制明文，**仅本机调试**，客户端会拒绝连 |

环境变量：`CR_DATA_DIR`、`CR_TLS_PASS`（证书口令）、`CR_MGMT_BIND`（管理口绑定地址，默认 `127.0.0.1`）。

### 管理口为什么绑回环

管理口（9878）能改服务端配置。默认只听 `127.0.0.1`，要远程管理得显式
`CR_MGMT_BIND=0.0.0.0`，并且自己清楚暴露面。认证走 PSK 挑战应答，
密钥在 `$DATA_DIR/psk.txt`，**不会打进日志**。

### 资源占用

信令是纯 JDK 的 relay，不存消息；信封是 Python 标准库写的，队列落 JSONL。
一台 8 核 8G 的旧手机（麒麟 985）跑这两个服务加 TURN，常驻 200 MB 出头。

### 旧手机扛得住吗

```bash
cd crypto-core && sh examples/run.sh
```

第三个示例就是测这个。在一台 Redmi K40（骁龙 870）的 proot 环境实测，
JIT 预热后：

| 操作 | 耗时 |
|---|---|
| 完整握手（两把临时密钥 + 两次验签 + 派生） | 0.30 ms |
| 一条 33 字节消息，加密 + 解密 | 0.0087 ms |
| 4096 字节加密 | 0.013 ms |

换算下来单核一秒能处理十一万条消息。

**密码学不是瓶颈。** WebRTC 音频一帧 20 ms，加密开销比它小三个数量级。
吃掉时间的永远是网络往返、音频编解码，和那台旧手机的 CPU 调度。

这是 ARM 实机数据不是估算，但没有在麒麟 985 上单独跑过，
别把那台的数字当成这个。

## 没有开源的部分

完整的 Android 客户端（UI、消息路由、通话状态机）**不开源**。

原因：
1. UI 代码量大且与业务深度耦合，剥离成本高
2. 商业价值主要在客户端体验
3. 核心协议已完全公开，任何人可自行实现客户端

## 协议规范

完整字节级规范见 **[PROTOCOL.md](PROTOCOL.md)**：身份与指纹、会话密钥派生公式、
行式 JSON 转义铁律、应用层帧格式、PTT 帧、离线信封流程、错误码与安全边界。
照它即可独立实现客户端。

## 协议概览

```
客户端 A ──┐
           ├── signaling-server (WebSocket) ──┐
客户端 B ──┘                                   │
                                               │
            envelope-server (HTTP) ────────────┤
                                               │
            WebRTC (STUN/TURN) ────────────────┘
```

- **身份即公钥**：用户 ID 由其 X25519 公钥指纹派生
- **TOFU**：首次见面信任，之后固定
- **消息加密**：AES-256-GCM。每次会话一把临时 X25519 密钥，会话密钥 = 临时 ECDH + HMAC-SHA256 KDF
- **前向保密**：长期私钥泄露解不开历史密文，只能伪造未来会话（详见 PROTOCOL.md §2）
- **离线投递**：信封服务只存密文，元数据 `to` 用 HMAC 匿名化
- **每用户密钥**：`/enroll` 下发独立密钥，`/pull` `/ack` 只允许操作自己的队列

### 信令协议（行式 JSON，每行一条）

```
C->S {"type":"create","from":"A","pubfp":"...","pubkey":"...","roomId":"可选固定房号"}
S->C {"type":"created","room":"R","inviteCode":"XXXXXX","token":"..."}
C->S {"type":"join","room":"R","inviteCode":"XXXXXX","from":"B","pubfp":"..."}
S->C {"type":"joined","room":"R","peers":["A"]}
S->C {"type":"peer-joined","from":"B","pubfp":"..."}
C->S {"type":"signal","to":"B","data":{...}}
S->C {"type":"signal","from":"A","data":{...}}
S->C {"type":"error","message":"..."}
```

已实现的防护：邀请码错误限速、固定房号不可重复创建、同身份不可顶替在线连接、房间锁定。

### 信封接口

```
GET  /health                          共享密钥或身份密钥
POST /enroll  {"peer":"<哈希后的自身ID>"}   → {"key":"<64位hex>"}，幂等
POST /put     {"to","from","rid","blob"}   from 必须与身份一致
GET  /pull?to=<自身ID>                  只能拉自己的队列，否则 403
POST /ack     {"to","ids":[...]}         只能 ack 自己的
```

配额：每用户 200 条、单 blob 64KB、TTL 72 小时、请求体 512KB。

## 已知限制

- 信封服务元数据仍有流量分析面（条数/大小/时间窗）
- 仅支持 Android（iOS 未实现）
- 未做消息级 ratchet（PFS 在会话粒度，不是每条消息一把）
- 未做第三方安全审计

## License

**AGPL-3.0** — 真开源。

- ✅ 可以看、可以改、可以自建、可以商用
- ⚠️ 如果你把它改好并**部署成对外服务**，你必须同样以 AGPL-3.0 开源你的修改
- ⚠️ 自用（家里、公司内部、自己几个朋友之间）不受开源义务约束

选 AGPL 而不是 MIT 的原因：这个项目最有价值的用法就是"自己搭一个"，但不想让人拿去做闭源产品卖钱。

完整条款见 [LICENSE](LICENSE)。

## 为什么做这个

Signal 很好，但它要你相信它的服务器，而且你得用别人的手机号。
SimpleX 很好，但它太怪，朋友不会装。

CipherRing 的目标很窄：**一台旧手机，一个 IP，几个朋友，说话没人听得见**。

服务器可以是任何一台闲置安卓机。8GB 内存足够跑信令、TURN、离线信封、看板全部七个服务。
没有域名也能用，没有公网 IP 就用 Tailscale。

端到端加密、前向保密、零知识离线投递——这些不是宣传词，是 `PROTOCOL.md` 里逐字节写清楚的，
`run_all_tests.sh` 里 74 项断言跑得出来的东西。
