package selftest;

import ring.cipher.crypto.CryptoEngine;
import java.util.Arrays;

/**
 * CryptoEngine 自测：不依赖 JUnit，直接 java -cp 跑。
 * 覆盖：密钥对、双端 ECDH 一致性、加解密回环、AAD 绑定、密文防篡改、指纹稳定性。
 */
public final class CryptoSelfTest {

    private static int pass = 0, fail = 0;

    public static void main(String[] args) {
        testKeyPairShape();
        testEcdhAgreement();
        testRoundTrip();
        testAadBinding();
        testTamperDetected();
        testFingerprintStable();
        testForwardSecrecyClaim();
        testPfsAgreement();
        testPfsDiffersFromStatic();
        testEphAuth();
        testEphAuthRejectsForgery();
        testPfsForwardSecrecyProperty();

        System.out.println();
        System.out.println("结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // 密钥对是 32 字节私钥 + 32 字节公钥（X25519 原始格式）
    private static void testKeyPairShape() {
        // 注意返回顺序是 {pub, priv}，不是 {priv, pub}
        byte[][] kp = CryptoEngine.generateKeyPair();
        check("密钥对返回两组", kp.length == 2);
        check("公钥 32 字节(下标0)", kp[0].length == 32);
        check("私钥 32 字节(下标1)", kp[1].length == 32);
        check("公私钥不同", !Arrays.equals(kp[0], kp[1]));
    }

    // 双端各自用 (自己的私钥, 对方的公钥) 派生，必须得到同一把会话密钥
    private static void testEcdhAgreement() {
        byte[][] a = CryptoEngine.generateKeyPair();
        byte[][] b = CryptoEngine.generateKeyPair();
        byte[] ctx = "cipherring/selftest".getBytes();

        byte[] kA = CryptoEngine.deriveSessionKey(a[1], b[0], ctx);
        byte[] kB = CryptoEngine.deriveSessionKey(b[1], a[0], ctx);

        check("ECDH 双端一致", Arrays.equals(kA, kB));
        check("会话密钥 32 字节", kA.length == 32);

        // 上下文不同必须派生出不同的密钥（防止跨会话复用）
        byte[] kOther = CryptoEngine.deriveSessionKey(a[1], b[0], "other".getBytes());
        check("不同 context 得到不同密钥", !Arrays.equals(kA, kOther));
    }

    private static void testRoundTrip() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;

        byte[] plain = "你好，密语圈".getBytes();
        byte[] aad = "aad".getBytes();

        byte[] sealed = CryptoEngine.encrypt(key, plain, aad);
        check("密文长度 = 明文 + 开销", sealed.length > plain.length);
        check("密文不含明文", indexOf(sealed, plain) < 0);

        byte[] back = CryptoEngine.decrypt(key, sealed, aad);
        check("解密还原明文", Arrays.equals(back, plain));

        // 空明文也要能来回
        byte[] empty = CryptoEngine.encrypt(key, new byte[0], aad);
        check("空明文可解密", CryptoEngine.decrypt(key, empty, aad).length == 0);
    }

    // AAD 参与认证：换 AAD 必须解不开
    private static void testAadBinding() {
        byte[] key = new byte[32];
        byte[] sealed = CryptoEngine.encrypt(key, "x".getBytes(), "ctx-1".getBytes());
        boolean ok;
        try {
            CryptoEngine.decrypt(key, sealed, "ctx-2".getBytes());
            ok = false;
        } catch (RuntimeException e) {
            ok = true;
        }
        check("AAD 不匹配则解密失败", ok);
    }

    // 改任意一个字节必须被 GCM tag 拦住
    private static void testTamperDetected() {
        byte[] key = new byte[32];
        byte[] sealed = CryptoEngine.encrypt(key, "payload".getBytes(), new byte[0]);
        boolean allRejected = true;
        for (int i = 0; i < sealed.length; i++) {
            byte[] t = sealed.clone();
            t[i] ^= 0x01;
            try {
                CryptoEngine.decrypt(key, t, new byte[0]);
                allRejected = false;
                break;
            } catch (RuntimeException ignored) {
            }
        }
        check("逐字节篡改全部被拒", allRejected);

        // 必须用与加密时不同的密钥：全零密钥本身合法，换成它才对
        byte[] otherKey = new byte[32];
        Arrays.fill(otherKey, (byte) 0x7f);
        boolean wrongKeyRejected;
        try {
            CryptoEngine.decrypt(otherKey, sealed, new byte[0]);
            wrongKeyRejected = false;
        } catch (RuntimeException e) {
            wrongKeyRejected = true;
        }
        check("错误密钥被拒", wrongKeyRejected);
    }

    private static void testFingerprintStable() {
        byte[][] kp = CryptoEngine.generateKeyPair();
        String f1 = CryptoEngine.fingerprint(kp[0]);
        String f2 = CryptoEngine.fingerprint(kp[0]);
        check("指纹稳定", f1.equals(f2));
        check("指纹非空且为 hex", f1.matches("[0-9a-fA-F]+"));

        byte[][] kp2 = CryptoEngine.generateKeyPair();
        check("不同公钥不同指纹", !f1.equals(CryptoEngine.fingerprint(kp2[0])));

        // 同一私钥重建密钥对，公钥与指纹应一致
        byte[][] rebuilt = CryptoEngine.keyPairFromPrivate(kp[1]);
        check("私钥可重建密钥对", Arrays.equals(rebuilt[0], kp[0]));
        check("重建后指纹不变", f1.equals(CryptoEngine.fingerprint(rebuilt[0])));
        // 私钥长度非法必须返回 null，不能静默生成新密钥
        check("非法私钥返回 null", CryptoEngine.keyPairFromPrivate(new byte[8]) == null);
    }

    // 该实现是静态 ECDH，必须如实报告不具备前向保密
    private static void testForwardSecrecyClaim() {
        check("v2 声明具备前向保密", CryptoEngine.hasForwardSecrecy());
    }

    // v2: 双方各出一把临时密钥,协商结果必须一致
    private static void testPfsAgreement() {
        byte[][] aLong = CryptoEngine.generateKeyPair();
        byte[][] bLong = CryptoEngine.generateKeyPair();
        byte[][] aEph = CryptoEngine.newEphemeral();
        byte[][] bEph = CryptoEngine.newEphemeral();
        byte[] ctx = "fpA|fpB".getBytes();

        byte[] kA = CryptoEngine.deriveSessionKeyPfs(aEph[1], bEph[0], ctx);
        byte[] kB = CryptoEngine.deriveSessionKeyPfs(bEph[1], aEph[0], ctx);
        check("临时 ECDH 双端一致", Arrays.equals(kA, kB));
        check("PFS 会话密钥 32 字节", kA.length == 32);
        check("临时公钥不同于长期公钥", !Arrays.equals(aEph[0], aLong[0]));

        byte[] kOther = CryptoEngine.deriveSessionKeyPfs(aEph[1], bEph[0], "other".getBytes());
        check("不同 context 得到不同 PFS 密钥", !Arrays.equals(kA, kOther));
    }

    // v2 与 v1 必须永不相同(域分离生效)
    private static void testPfsDiffersFromStatic() {
        byte[][] aLong = CryptoEngine.generateKeyPair();
        byte[][] bLong = CryptoEngine.generateKeyPair();
        byte[] ctx = "ctx".getBytes();

        byte[] legacy = CryptoEngine.deriveSessionKey(aLong[1], bLong[0], ctx);
        // 把长期密钥当临时密钥用,若 KDF 标签没隔离就会算出同一把
        byte[] v2 = CryptoEngine.deriveSessionKeyPfs(aLong[1], bLong[0], ctx);
        check("v1/v2 密钥不相等(域分离)", !Arrays.equals(legacy, v2));
    }

    // 临时公钥认证:双方算出相同 auth,自己验得过,对方也验得过
    private static void testEphAuth() {
        byte[][] aLong = CryptoEngine.generateKeyPair();
        byte[][] bLong = CryptoEngine.generateKeyPair();
        byte[][] aEph = CryptoEngine.newEphemeral();
        String fpA = CryptoEngine.fingerprint(aLong[0]);
        String fpB = CryptoEngine.fingerprint(bLong[0]);

        byte[] ssA = CryptoEngine.staticShared(aLong[1], bLong[0]);
        byte[] ssB = CryptoEngine.staticShared(bLong[1], aLong[0]);
        check("静态共享密钥双端一致", Arrays.equals(ssA, ssB));

        String auth = CryptoEngine.ephAuth(ssA, fpA, aEph[0]);
        check("auth 非空", auth != null && auth.length() == 64);
        check("己方 auth 可被对端验证", CryptoEngine.verifyEphAuth(ssB, fpA, aEph[0], auth));
    }

    // 伪造:换公钥、换指纹、换共享密钥、篡改 auth 都必须被拒
    private static void testEphAuthRejectsForgery() {
        byte[][] aLong = CryptoEngine.generateKeyPair();
        byte[][] bLong = CryptoEngine.generateKeyPair();
        byte[][] aEph = CryptoEngine.newEphemeral();
        byte[][] fakeEph = CryptoEngine.newEphemeral();
        byte[][] evilLong = CryptoEngine.generateKeyPair();

        String fpA = CryptoEngine.fingerprint(aLong[0]);
        byte[] ssB = CryptoEngine.staticShared(bLong[1], aLong[0]);
        String auth = CryptoEngine.ephAuth(CryptoEngine.staticShared(aLong[1], bLong[0]), fpA, aEph[0]);

        check("替换临时公钥被拒", !CryptoEngine.verifyEphAuth(ssB, fpA, fakeEph[0], auth));
        check("替换指纹被拒", !CryptoEngine.verifyEphAuth(ssB, CryptoEngine.fingerprint(evilLong[0]), aEph[0], auth));
        byte[] evilSs = CryptoEngine.staticShared(evilLong[1], bLong[0]);
        check("第三方共享密钥验证失败", !CryptoEngine.verifyEphAuth(evilSs, fpA, aEph[0], auth));

        String bad = (auth.charAt(0) == 'a' ? "b" : "a") + auth.substring(1);
        check("篡改 auth 首字节被拒", !CryptoEngine.verifyEphAuth(ssB, fpA, aEph[0], bad));
        check("空 auth 被拒", !CryptoEngine.verifyEphAuth(ssB, fpA, aEph[0], ""));
    }

    // PFS 语义:长期私钥泄露后,攻击者能重算旧静态密钥,但算不出旧临时密钥
    private static void testPfsForwardSecrecyProperty() {
        byte[][] aLong = CryptoEngine.generateKeyPair();
        byte[][] bLong = CryptoEngine.generateKeyPair();
        byte[][] aEph = CryptoEngine.newEphemeral();
        byte[][] bEph = CryptoEngine.newEphemeral();
        byte[] ctx = "ctx".getBytes();

        byte[] sessionKey = CryptoEngine.deriveSessionKeyPfs(aEph[1], bEph[0], ctx);

        // 攻击者拿到双方长期私钥(最坏情况),用长期密钥派生的任何组合
        byte[] recovered = CryptoEngine.deriveSessionKey(aLong[1], bLong[0], ctx);
        byte[] recoveredSwap = CryptoEngine.deriveSessionKey(bLong[1], aLong[0], ctx);
        byte[] guessedAsEph = CryptoEngine.deriveSessionKeyPfs(aLong[1], bLong[0], ctx);

        check("长期私钥泄露解不开 PFS 会话密钥",
              !Arrays.equals(sessionKey, recovered)
              && !Arrays.equals(sessionKey, recoveredSwap)
              && !Arrays.equals(sessionKey, guessedAsEph));
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  PASS  " + name);
        } else {
            fail++;
            System.out.println("  FAIL  " + name);
        }
    }
}
