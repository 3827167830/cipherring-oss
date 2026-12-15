# envelope-server

零知识离线消息信封中转。Python 单文件，零依赖。

## 运行

```bash
PORT=8091 PSK=your-shared-secret python3 envelope_server.py
```

## 设计

服务端**不解密**任何消息，只存客户端已加密的 blob。

```
POST /put    {to, rid, blob, ts}   # 投递
GET  /pull?to=<hash>               # 拉取
POST /ack    {to, ids}             # 确认删除
```

## 元数据匿名化

`to` 字段是 `HMAC-SHA256(META_SECRET, peerId)[:16]`，服务端不知道真实身份。

**注意**：META_SECRET 硬编码在客户端，理论上可被逆向伪造。真正零知识需要 sealed sender。

## 限额

| 项 | 值 |
|---|---|
| 每用户队列 | 200 条 |
| 单 blob | 64 KB |
| TTL | 72 小时 |
| 请求体 | 512 KB |

## 鉴权

- 共享 PSK（灰度兼容旧客户端）
- 每用户密钥（`/enroll` 下发，声称身份时必须用）

## 限制

- **明文 HTTP**：密文已 E2EE，但传输层未 TLS
- 元数据（条数/大小/时间窗）仍可被流量分析
