# signaling-server

CipherRing 的信令服务端。Java 单文件，无外部依赖。

## 编译

```bash
javac -d out src/*.java
```

## 运行

```bash
java -cp out SignalingServer 9879
```

## 协议

行式 JSON over TCP，每条消息以 `\n` 结尾。

**铁律**：字符串必须转义 `\r`、`\n`、`\`，否则整条被拆行丢弃。

### 消息类型

| type | 方向 | 用途 |
|---|---|---|
| `hello` | C→S | 注册 peer ID |
| `pubkey` | C→S | 广播公钥 |
| `signal` | C→S | WebRTC offer/answer/ICE |
| `chat-text` | C↔S | 加密聊天消息 |
| `chat-invite` | C↔S | 发起会话 |
| `kick` | S→C | 强制下线 |
| `ping`/`pong` | C↔S | 保活 |

### 管理接口

`ManagementServer` 监听 9878，提供在线列表、踢人、统计。

## 限制

- **无 ACK 机制**：消息发出即认为成功，网络抖动会丢
- **无速率限制**：二进制帧可被刷满 CPU（已在新版修复，未开源）
- 单机内存态，重启丢在线列表
