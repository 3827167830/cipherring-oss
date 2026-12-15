# crypto-core

CipherRing 的加密引擎。纯 Java，只依赖 BouncyCastle。

## 依赖

```xml
<dependency>
  <groupId>org.bouncycastle</groupId>
  <artifactId>bcprov-jdk18on</artifactId>
  <version>1.78</version>
</dependency>
```

## 构建与自测

```bash
cd crypto-core
./build.sh          # 下载 BouncyCastle → javac → 跑 21 项自测
./build.sh clean    # 清理
```

自测覆盖：密钥对形状、双端 ECDH 一致性、加解密回环、AAD 绑定、
逐字节篡改检测、错误密钥拒绝、指纹稳定性、私钥重建、无 PFS 的如实声明。

## 核心 API

```java
// 生成长期身份密钥对。注意返回顺序是 {pub, priv}，各 32 字节
byte[][] kp = CryptoEngine.generateKeyPair();
byte[] myPub  = kp[0];
byte[] myPriv = kp[1];

// 由长期私钥重建密钥对（重启后身份与指纹不变）；非法入参返回 null
byte[][] again = CryptoEngine.keyPairFromPrivate(myPriv);

// 静态 ECDH 派生会话密钥：本方私钥 + 对方公钥，双端结果相同
byte[] sessionKey = CryptoEngine.deriveSessionKey(myPriv, peerPub, context);

// AES-256-GCM 加密（输出 = 12字节nonce + 密文 + 16字节tag）
byte[] cipher = CryptoEngine.encrypt(sessionKey, plaintext, aad);

// 解密：AAD 不匹配或密文被改都会抛 RuntimeException
byte[] plain = CryptoEngine.decrypt(sessionKey, cipher, aad);

// 身份指纹：SHA-256(pub) 前 16 字节，32 位小写 hex，可直接进行式协议
String fp = CryptoEngine.fingerprint(myPub);
```

### 易错点

- `generateKeyPair()` / `keyPairFromPrivate()` 返回 **`{公钥, 私钥}`**，不是 `{私钥, 公钥}`，
  也不是 JCE 的 `KeyPair` 对象。顺序写反不会编译报错，只会让 ECDH 协商出两把不同的密钥。
- `decrypt` 对长度不足的输入单独报错，不与认证失败混为一谈。

## 设计要点

- **X25519** 用于 ECDH（BouncyCastle 实现，避开 JCE 的算法可用性问题）
- **HMAC-SHA256** 做 KDF，从 ECDH 共享秘密派生 AES 密钥
- **AES-256-GCM** 提供认证加密，AAD 绑定上下文防重放
- 每次加密使用**随机 nonce**，不复用

## 安全提醒

- 这是**静态 ECDH**，不具备前向保密。长期私钥泄露 = 历史消息可解
- 输出缓冲区必须是局部变量，不要用静态共享数组（曾导致偶发解密失败）
