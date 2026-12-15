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

## 核心 API

```java
// 生成长期身份密钥对
KeyPair kp = CryptoEngine.generateKeyPair();

// 静态 ECDH 派生会话密钥
byte[] sessionKey = CryptoEngine.deriveSessionKey(myPriv, peerPub, context);

// AES-256-GCM 加密（输出 = 12字节nonce + 密文 + 16字节tag）
byte[] cipher = CryptoEngine.encrypt(sessionKey, plaintext, aad);

// 解密
byte[] plain = CryptoEngine.decrypt(sessionKey, cipher, aad);
```

## 设计要点

- **X25519** 用于 ECDH（BouncyCastle 实现，避开 JCE 的算法可用性问题）
- **HMAC-SHA256** 做 KDF，从 ECDH 共享秘密派生 AES 密钥
- **AES-256-GCM** 提供认证加密，AAD 绑定上下文防重放
- 每次加密使用**随机 nonce**，不复用

## 安全提醒

- 这是**静态 ECDH**，不具备前向保密。长期私钥泄露 = 历史消息可解
- 输出缓冲区必须是局部变量，不要用静态共享数组（曾导致偶发解密失败）
