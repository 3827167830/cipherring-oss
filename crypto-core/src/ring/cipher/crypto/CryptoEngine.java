package ring.cipher.crypto;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.bouncycastle.crypto.agreement.X25519Agreement;
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator;
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;

/**
 * 密语圈 CipherRing - 加密引擎
 *
 * 安全模型(实测结论,勿再写成有 PFS):
 *  - 身份密钥(long-term): X25519 静态密钥对,用于身份认证与指纹展示。
 *  - 会话密钥(session): 静态 ECDH(身份私钥 × 对端身份公钥)+ HMAC-SHA256 KDF。
 *    !! 不具备前向保密。原注释曾声称"每通会话用临时 X25519 协商,提供 PFS",
 *    与实现不符: 全仓库不存在任何临时(ephemeral)密钥对,协商输入是长期身份
 *    密钥。后果: 身份私钥一旦泄露,该身份的全部历史会话密文都可解。
 *    引入真 PFS 需要消息级 ratchet + 会话密钥持久化,属协议重构,
 *    不能靠改这一处解决 —— 见 hasForwardSecrecy() 返回 false。
 *  - 对称加密: AES-256-GCM (AEAD),自带认证防篡改,AAD 绑定上下文。
 *  - 指纹: 身份公钥 SHA-256 指纹(截断 128 bit),双方线下比对防中间人(MITM)。
 *
 * X25519 实现说明:直接调用 BouncyCastle 轻量 API(X25519KeyPairGenerator /
 * X25519Agreement),不经过 JCA Provider。原因:安卓默认 Provider 在 Android 13
 * 及以下不暴露 X25519(真机实测 "No AlgorithmParameterSpec classes are
 * supported");而 BC 的 JCA 接口("XDH","BC")在部分安卓环境也未注册(真机实测
 * "no such algorithm: XDH for provider BC")。轻量 API 绕过 Provider 机制,稳定可用。
 * 密钥以 32 字节原始数组表示,不使用 java.security.Key 接口。
 */
public final class CryptoEngine {

    private static final String KDF_INFO = "CipherRing-v1-session";
    /** v2: 临时密钥派生的域分离标签。与 v1 不同,保证两种模式的密钥绝不相等。 */
    private static final String KDF_INFO_PFS = "CipherRing-v2-pfs-session";
    /** 认证临时公钥的域分离标签。 */
    private static final String EPH_AUTH_INFO = "CipherRing-v2-eph-auth";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_LEN = 12;
    private static final int AES_KEY_LEN = 32; // 256-bit
    private static final int X25519_LEN = 32;

    /**
     * 进程级共享 SecureRandom。每次 encrypt 都 new SecureRandom() 会重新播种
     * (/dev/urandom 读一次),高频聊天时是纯浪费;SecureRandom 本身线程安全。
     */
    private static final SecureRandom RNG = new SecureRandom();

    /**
     * 当前协议是否具备前向保密。
     *
     * v2 起为 true: 会话密钥改由**每次会话新生成的临时 X25519 密钥对**派生
     * (deriveSessionKeyPfs),长期身份私钥只用于认证临时公钥(ephAuth),
     * 不参与会话密钥计算。临时私钥用完即销毁,因此长期私钥泄露
     * 只能伪造**未来**会话,解不开任何历史密文。
     *
     * 保留 v1 静态派生(deriveSessionKey)仅用于解开升级前已落盘的旧密文,
     * 新写入的消息一律走 v2。
     */
    public static boolean hasForwardSecrecy() {
        return true;
    }


    // ---------- DTLS 证书指纹绑定 ----------

    /** 用会话密钥对任意数据做 HMAC-SHA256。用于把 WebRTC 的 DTLS 证书指纹绑定到身份密钥上。 */
    public static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 字节转小写十六进制。 */
    public static String toHex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return sb.toString();
    }

    /**
     * 从 SDP 里取出 DTLS 证书指纹(a=fingerprint:sha-256 XX:XX:...),返回去掉冒号的小写 hex。
     * 这是 WebRTC 用于绑定 DTLS 握手证书的字段;把它用会话密钥 HMAC 后随信令发出,
     * 接收方校验 MAC,即可确认"对端用的 DTLS 证书确实属于已通过安全码核对的身份",
     * 中间人替换 DTLS 证书也无法通过校验。
     */
    public static String dtlsFingerprint(String sdp) {
        if (sdp == null) return null;
        for (String line : sdp.split("\r?\n")) {
            String t = line.trim();
            if (!t.startsWith("a=fingerprint:")) continue;
            int i = t.indexOf(' ');
            if (i < 0) continue;
            String alg = t.substring("a=fingerprint:".length(), i).trim().toLowerCase();
            // 只认 sha-256:sha-1 存在实际碰撞构造,且指纹长度短,不适合做证书绑定。
            // 旧实现注释写"兼容 sha-256 与 sha-1 两种",等于允许对端降级到弱算法。
            if (!"sha-256".equals(alg)) continue;
            String hex = t.substring(i + 1).replace(":", "").trim().toLowerCase();
            // sha-256 指纹必须正好 64 个 hex 字符(32 字节)。旧实现只匹配 [0-9a-f]+,
            // 一个 "a" 也能通过,后续 HMAC 绑定的实际强度随之塌掉。
            if (hex.length() == 64 && hex.matches("[0-9a-f]{64}")) return hex;
        }
        return null;
    }

    /** 计算 DTLS 指纹的绑定 MAC: HMAC(会话密钥, "dtls|" + 指纹)。 */
    public static String dtlsMac(byte[] sessionKey, String dtlsFp) {
        if (sessionKey == null || dtlsFp == null) return "";
        return toHex(hmac(sessionKey, ("dtls|" + dtlsFp).getBytes()));
    }

    private CryptoEngine() {}

    // ---------- 身份 / 临时密钥(X25519,原始字节) ----------

    /** 生成一对 X25519 密钥。返回 {pub, priv},各 32 字节。 */
    public static byte[][] generateKeyPair() {
        X25519KeyPairGenerator gen = new X25519KeyPairGenerator();
        gen.init(new X25519KeyGenerationParameters(new SecureRandom()));
        org.bouncycastle.crypto.AsymmetricCipherKeyPair kp = gen.generateKeyPair();
        byte[] priv = ((X25519PrivateKeyParameters) kp.getPrivate()).getEncoded();
        byte[] pub = ((X25519PublicKeyParameters) kp.getPublic()).getEncoded();
        return new byte[][]{pub, priv};
    }

    /**
     * 由长期私钥重建密钥对(X25519 公钥可由私钥确定推出)。
     * 用于身份落盘后重启恢复: 保证 myFp / ECDH 会话密钥跨重启不变。
     * @return {pub, priv}; 入参非法返回 null
     */
    public static byte[][] keyPairFromPrivate(byte[] priv) {
        if (priv == null || priv.length != 32) return null;
        X25519PrivateKeyParameters p = new X25519PrivateKeyParameters(priv, 0);
        X25519PublicKeyParameters q = p.generatePublicKey();
        return new byte[][]{q.getEncoded(), p.getEncoded()};
    }

    /** 身份公钥指纹: SHA-256(pub) 前16字节,纯单行小写十六进制(无空格/换行,适合行式协议传输)。 */
    public static String fingerprint(byte[] pub) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(pub);
            byte[] p16 = Arrays.copyOf(hash, 16);
            StringBuilder sb = new StringBuilder();
            for (byte b : p16) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ---------- 会话密钥(PFS: 双方临时 X25519 协商) ----------

    /**
     * 由本方身份私钥 + 对方公钥 协商出会话密钥(AES-256), 双方得到相同结果。
     * 含 KDF(HMAC-SHA256 + 上下文)。注意: 这里用的是长期身份密钥做静态 ECDH,
     * 没有每次会话重新协商的临时密钥, 因此不具备真正的前向保密。
     * 输出缓冲区必须是局部变量 —— 曾用静态共享 byte[], 并发派生时会互相覆盖导致
     * 偶发"聊天解密失败"。
     */
    public static byte[] deriveSessionKey(byte[] myPriv, byte[] peerPub, byte[] context) {
        X25519Agreement agree = new X25519Agreement();
        agree.init(new X25519PrivateKeyParameters(myPriv, 0));
        byte[] shared = new byte[X25519_LEN];
        agree.calculateAgreement(new X25519PublicKeyParameters(peerPub, 0), shared, 0);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(shared, "HmacSHA256"));
            mac.update(context);
            mac.update(KDF_INFO.getBytes());
            return Arrays.copyOf(mac.doFinal(), AES_KEY_LEN);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ---------- v2: 前向保密(PFS) ----------

    /**
     * 长期密钥的静态 ECDH 原始结果(32 字节),双方算出来相同。
     * 用途只有一个:认证本次会话的临时公钥。**不参与会话密钥派生**。
     * 这也是为什么长期私钥泄露不会危及历史会话 —— 它解不出临时私钥。
     */
    public static byte[] staticShared(byte[] myLongPriv, byte[] peerLongPub) {
        X25519Agreement agree = new X25519Agreement();
        agree.init(new X25519PrivateKeyParameters(myLongPriv, 0));
        byte[] shared = new byte[X25519_LEN];
        agree.calculateAgreement(new X25519PublicKeyParameters(peerLongPub, 0), shared, 0);
        return shared;
    }

    /**
     * 为本方临时公钥生成认证码。
     *
     * auth = HMAC-SHA256(staticShared,
     *                    EPH_AUTH_INFO || "|" || myFp || "|" || hex(ephPub))
     *
     * 对端用同样的 staticShared 与己方指纹重算,一致即证明这把临时公钥确实
     * 属于已通过安全码核对的身份。中间人没有长期私钥就算不出 staticShared,
     * 换不了临时公钥。
     */
    public static String ephAuth(byte[] staticShared, String myFp, byte[] ephPub) {
        if (staticShared == null || myFp == null || ephPub == null) return "";
        byte[] msg = (EPH_AUTH_INFO + "|" + myFp + "|" + toHex(ephPub)).getBytes();
        return toHex(hmac(staticShared, msg));
    }

    /** 校验对端临时公钥的认证码。常量时间比较,避免按字节提前返回泄露时序。 */
    public static boolean verifyEphAuth(byte[] staticShared, String peerFp, byte[] peerEphPub, String authHex) {
        if (staticShared == null || peerFp == null || peerEphPub == null || authHex == null) return false;
        String expect = ephAuth(staticShared, peerFp, peerEphPub);
        if (expect.isEmpty() || expect.length() != authHex.length()) return false;
        int diff = 0;
        for (int i = 0; i < expect.length(); i++) diff |= expect.charAt(i) ^ authHex.charAt(i);
        return diff == 0;
    }

    /**
     * v2 会话密钥:双方临时 X25519 协商 + HMAC-SHA256 KDF。
     *
     *   shared = X25519(myEphPriv, peerEphPub)
     *   key    = HMAC-SHA256(shared, context || "CipherRing-v2-pfs-session")[0..32]
     *
     * 与 v1 的区别只在 shared 的来源: v1 用长期私钥, v2 用一次性临时私钥。
     * 临时私钥在会话结束后由调用方丢弃,故本函数返回的密钥无法被事后重算。
     */
    public static byte[] deriveSessionKeyPfs(byte[] myEphPriv, byte[] peerEphPub, byte[] context) {
        if (myEphPriv == null || myEphPriv.length != X25519_LEN) {
            throw new IllegalArgumentException("临时私钥必须 32 字节");
        }
        if (peerEphPub == null || peerEphPub.length != X25519_LEN) {
            throw new IllegalArgumentException("对端临时公钥必须 32 字节");
        }
        X25519Agreement agree = new X25519Agreement();
        agree.init(new X25519PrivateKeyParameters(myEphPriv, 0));
        byte[] shared = new byte[X25519_LEN];
        agree.calculateAgreement(new X25519PublicKeyParameters(peerEphPub, 0), shared, 0);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(shared, "HmacSHA256"));
            if (context != null) mac.update(context);
            mac.update(KDF_INFO_PFS.getBytes());
            return Arrays.copyOf(mac.doFinal(), AES_KEY_LEN);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 生成一把一次性临时密钥对 {pub, priv}。会话结束必须丢弃 priv。 */
    public static byte[][] newEphemeral() {
        return generateKeyPair();
    }

    // ---------- AEAD 对称加密(AES-256-GCM) ----------

    /** 加密: 返回 iv(12) || ciphertext+tag。AAD 绑定上下文防重放/篡改。 */
    public static byte[] encrypt(byte[] key, byte[] plaintext, byte[] aad) {
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            RNG.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null) c.updateAAD(aad);
            byte[] ct = c.doFinal(plaintext);
            return ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 解密: 输入 iv(12) || ciphertext+tag。认证失败抛 AEADBadTagException。 */
    public static byte[] decrypt(byte[] key, byte[] sealed, byte[] aad) {
        // 长度先判:sealed 短于 IV 时 ByteBuffer.get(iv) 抛 BufferUnderflowException,
        // 被下面 catch 转成 RuntimeException,报错信息跟"认证失败"混在一起没法区分。
        if (sealed == null || sealed.length < GCM_IV_LEN + 16) {
            throw new RuntimeException("密文长度非法(至少 " + (GCM_IV_LEN + 16) + " 字节)");
        }
        try {
            ByteBuffer buf = ByteBuffer.wrap(sealed);
            byte[] iv = new byte[GCM_IV_LEN];
            buf.get(iv);
            byte[] ct = new byte[buf.remaining()];
            buf.get(ct);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null) c.updateAAD(aad);
            return c.doFinal(ct);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ---------- 工具 ----------

    private static String toHexGroups(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            sb.append(String.format("%02x", bytes[i]));
            if ((i + 1) % 2 == 0 && i + 1 < bytes.length) sb.append(' ');
            if ((i + 1) % 8 == 0 && i + 1 < bytes.length) sb.append('\n');
        }
        return sb.toString();
    }
}