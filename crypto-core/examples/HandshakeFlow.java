import ring.cipher.crypto.CryptoEngine;
import java.util.Arrays;

/** 模拟 MainActivity 的双端 eph 握手流程，验证客户端逻辑在 API 层面成立。 */
public class HandshakeFlow {
    static int pass = 0, fail = 0;
    static void ck(String n, boolean ok) {
        if (ok) { pass++; System.out.println("  PASS " + n); }
        else { fail++; System.out.println("  FAIL " + n); }
    }

    public static void main(String[] a) throws Exception {
        // 双方长期身份密钥（模拟 TOFU 交换后的状态）
        byte[][] A = CryptoEngine.generateKeyPair();
        byte[][] B = CryptoEngine.generateKeyPair();
        String fpA = CryptoEngine.fingerprint(A[0]);
        String fpB = CryptoEngine.fingerprint(B[0]);

        // ctx：双方指纹字典序，与 MainActivity.ctxBytes 一致
        String ctxS = fpA.compareTo(fpB) < 0 ? fpA + "|" + fpB : fpB + "|" + fpA;
        byte[] ctxA = ctxS.getBytes("UTF-8");

        System.out.println("=== 1. 双端各自生成临时密钥 + 认证码 ===");
        byte[][] ephA = CryptoEngine.newEphemeral();
        byte[][] ephB = CryptoEngine.newEphemeral();
        byte[] ssA = CryptoEngine.staticShared(A[1], B[0]);
        byte[] ssB = CryptoEngine.staticShared(B[1], A[0]);
        ck("长期共享密钥两端一致", Arrays.equals(ssA, ssB));
        String authA = CryptoEngine.ephAuth(ssA, fpA, ephA[0]);
        String authB = CryptoEngine.ephAuth(ssB, fpB, ephB[0]);
        ck("authA 64 hex", authA.length() == 64);
        ck("authB 64 hex", authB.length() == 64);
        ck("两端 auth 不同(绑定了各自指纹)", !authA.equals(authB));

        System.out.println("=== 2. 对端验签(handleEphSignal 的等价逻辑) ===");
        // B 收到 A 的 eph：用 ssB + fpA 验
        ck("B 接受 A 的临时公钥", CryptoEngine.verifyEphAuth(ssB, fpA, ephA[0], authA));
        ck("A 接受 B 的临时公钥", CryptoEngine.verifyEphAuth(ssA, fpB, ephB[0], authB));
        // 攻击者没有长期私钥，只能用别的共享密钥伪造
        byte[][] C = CryptoEngine.generateKeyPair();
        byte[] ssC = CryptoEngine.staticShared(C[1], A[0]);
        String forged = CryptoEngine.ephAuth(ssC, fpA, ephB[0]);
        ck("第三方伪造的临时公钥被拒", !CryptoEngine.verifyEphAuth(ssA, fpA, ephB[0], forged));
        ck("换掉临时公钥后原 auth 失效", !CryptoEngine.verifyEphAuth(ssB, fpA, ephA[0], authB));

        System.out.println("=== 3. 双方派生同一把 v2 会话密钥 ===");
        byte[] kA = CryptoEngine.deriveSessionKeyPfs(ephA[1], ephB[0], ctxA);
        byte[] kB = CryptoEngine.deriveSessionKeyPfs(ephB[1], ephA[0], ctxA);
        ck("v2 密钥两端一致", Arrays.equals(kA, kB));
        ck("v2 密钥 32 字节", kA.length == 32);

        System.out.println("=== 4. 端到端加解密 ===");
        byte[] msg = "今晚八点，老地方".getBytes("UTF-8");
        byte[] sealed = CryptoEngine.encrypt(kA, msg, ctxA);
        byte[] back = CryptoEngine.decrypt(kB, sealed, ctxA);
        ck("B 能解开 A 发的消息", Arrays.equals(back, msg));

        System.out.println("=== 5. 与 v1 密钥互不干扰(openFrame 双试的依据) ===");
        byte[] k1 = CryptoEngine.deriveSessionKey(A[1], B[0], ctxA);
        ck("v1 与 v2 密钥不同", !Arrays.equals(k1, kA));
        boolean v1Fails = false;
        try { CryptoEngine.decrypt(k1, sealed, ctxA); } catch (Exception e) { v1Fails = true; }
        ck("v2 密文用 v1 密钥解不开(双试不会误判)", v1Fails);

        System.out.println("=== 6. 前向保密: 长期私钥全泄露也解不开历史 ===");
        // 攻击者拿到 A 和 B 的长期私钥 + 全部密文，但没有临时私钥
        byte[] leak1 = CryptoEngine.deriveSessionKey(A[1], B[0], ctxA);
        byte[] leak2 = CryptoEngine.deriveSessionKey(B[1], A[0], ctxA);
        byte[] leak3 = CryptoEngine.deriveSessionKeyPfs(A[1], B[0], ctxA); // 错用长期私钥当临时
        boolean allFail = true;
        for (byte[] lk : new byte[][]{leak1, leak2, leak3}) {
            if (Arrays.equals(lk, kA)) { allFail = false; break; }
            try { CryptoEngine.decrypt(lk, sealed, ctxA); allFail = false; break; }
            catch (Exception ignored) {}
        }
        ck("泄露长期密钥后仍无法解密历史消息", allFail);

        System.out.println();
        System.out.println("结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
