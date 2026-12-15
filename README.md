# CipherRing 开放组件

端到端加密语音通话 App「密语圈」的**协议与核心算法**开源部分。

## 这是什么

一个自建的 E2EE 语音/对讲 App，包含：

- **crypto-core** — X25519 + AES-256-GCM 加密引擎（纯 Java，无 Android 依赖）
- **signaling-server** — 轻量信令服务（Java 单文件，~50KB）
- **envelope-server** — 离线消息信封中转（Python，零知识密文队列）

## 没有开源的部分

完整的 Android 客户端（UI、消息路由、通话状态机）**不开源**。

原因：
1. UI 代码量大且与业务深度耦合，剥离成本高
2. 商业价值主要在客户端体验
3. 核心协议已完全公开，任何人可自行实现客户端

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
- **消息加密**：AES-256-GCM，静态 ECDH 派生会话密钥
- **离线投递**：信封服务只存密文，元数据 `to` 用 HMAC 匿名化

## 已知限制

- **无前向保密**：静态 ECDH，长期私钥泄露则历史消息可解
- 信封服务元数据仍有流量分析面（条数/大小/时间窗）
- 仅支持 Android（iOS 未实现）

## License

**Proprietary Source License v1.0** — 源码可见，**非开源**。

- ✅ 可以看、可以学
- ❌ 不可以改、不可以部署、不可以提供服务
- 服务运营权归作者独有，第三方需书面授权

完整条款见 [LICENSE](LICENSE)。
