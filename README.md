# CipherRing 开放组件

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
  selftest/           21 项自测（纯 main，无 JUnit）
signaling-server/     信令服务（Java 单文件，仅 JDK）
  tests/              13 项端到端自测（真起服务 + 真 TCP 客户端）
envelope-server/      离线信封中转（Python 标准库）
  tests/              26 项自测（临时 HOME + 随机端口，不碰现有实例）
run_all_tests.sh      一键跑完三个模块
```

## 构建与自测

需要 JDK 17+ 与 Python 3.8+，无 Maven / Gradle 依赖。

```bash
./run_all_tests.sh                      # 全部：60 项
cd crypto-core && ./build.sh            # 单模块
cd signaling-server && ./build.sh       # 会自动起服务再关掉
cd envelope-server && ./build.sh
```

推送后 GitHub Actions（`.github/workflows/build.yml`）会在 Ubuntu 上重跑同一套用例。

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

**Proprietary Source License v1.0** — 源码可见，**非开源**。

- ✅ 可以看、可以学
- ❌ 不可以改、不可以部署、不可以提供服务
- 服务运营权归作者独有，第三方需书面授权

完整条款见 [LICENSE](LICENSE)。
