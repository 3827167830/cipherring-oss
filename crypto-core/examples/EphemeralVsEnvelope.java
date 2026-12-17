import ring.cipher.crypto.CryptoEngine;
import java.util.Arrays;

/**
 * 会话密钥 vs 长期密钥：离线信封到底该用哪个。
 *
 * 这个示例证明的不是"我们的代码能跑"，而是"另一种写法会丢消息"。
 * 它复现的是实现 PFS 时真实踩到的那个坑：
 *
 *   信封用会话密钥封 -> 接收方重启 -> 临时私钥没了 -> 消息永久解不开
 *
 * 三个场景逐步推进：先证明会话密钥确实更好（历史解不开），
 * 再证明它不能用于延迟投递，最后给出可行的组合方案。
 */
public class EphemeralVsEnvelope {
    static int pass = 0, fail = 0;
    static void ck(String n, boolean ok) {
        if (ok) { pass++; System.out.println("  PASS " + n); }
        else { fail++; System.out.println("  FAIL " + n); }
    }

    /** 模拟一次完整会话：双方换临时公钥，各自派生会话密钥。 */
    static class Session {
        byte[] keyA, keyB;
        String authA, authB;
        boolean authOk;
    }

    static Session handshake(byte[][] idA, String fpA, byte[][] idB, String fpB) {
        Session s = new Session();
        String ctxS = fpA.compareTo(fpB) < 0 ? fpA + "|" + fpB : fpB + "|" + fpA;
        byte[] ctx = ctxS.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        byte[][] ephA = CryptoEngine.newEphemeral();
        byte[][] ephB = CryptoEngine.newEphemeral();
        byte[] ssA = CryptoEngine.staticShared(idA[1], idB[0]);
        byte[] ssB = CryptoEngine.staticShared(idB[1], idA[0]);

        s.authA = CryptoEngine.ephAuth(ssA, fpA, ephA[0]);
        s.authB = CryptoEngine.ephAuth(ssB, fpB, ephB[0]);
        s.authOk = CryptoEngine.verifyEphAuth(ssA, fpB, ephB[0], s.authB)
                && CryptoEngine.verifyEphAuth(ssB, fpA, ephA[0], s.authA);

        s.keyA = CryptoEngine.deriveSessionKeyPfs(ephA[1], ephB[0], ctx);
        s.keyB = CryptoEngine.deriveSessionKeyPfs(ephB[1], ephA[0], ctx);
        return s;
    }

    static boolean decryptFails(byte[] key, byte[] sealed, byte[] aad) {
        try {
            CryptoEngine.decrypt(key, sealed, aad);
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        byte[][] idA = CryptoEngine.generateKeyPair();
        byte[][] idB = CryptoEngine.generateKeyPair();
        String fpA = CryptoEngine.fingerprint(idA[0]);
        String fpB = CryptoEngine.fingerprint(idB[0]);
        String ctxS = fpA.compareTo(fpB) < 0 ? fpA + "|" + fpB : fpB + "|" + fpA;
        byte[] ctx = ctxS.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] msg = "今晚八点，老地方".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // ---------- 1. 会话密钥：两端一致，且确实比静态密钥强 ----------
        System.out.println("=== 1. 会话密钥本身是对的 ===");
        Session s = handshake(idA, fpA, idB, fpB);
        ck("双方临时公钥认证通过", s.authOk);
        ck("会话密钥两端一致", Arrays.equals(s.keyA, s.keyB));
        byte[] sealed = CryptoEngine.encrypt(s.keyA, msg, ctx);
        ck("B 用会话密钥能解开 A 的密文", Arrays.equals(msg, CryptoEngine.decrypt(s.keyB, sealed, ctx)));

        byte[] staticKey = CryptoEngine.deriveSessionKey(idA[1], idB[0], ctx);
        ck("会话密钥不等于长期密钥（PFS 真的生效）", !Arrays.equals(staticKey, s.keyA));
        ck("拿长期密钥解不开会话密钥封的密文", decryptFails(staticKey, sealed, ctx));

        // ---------- 2. 关键：接收方重启，临时私钥丢了 ----------
        System.out.println();
        System.out.println("=== 2. 接收方重启后，会话密钥封的信封解不开了 ===");
        // 重启 = 进程里那把临时私钥没了。新会话会派生一把全新的密钥，
        // 与发件时那把毫无关系 —— 这正是前向保密的代价，也是它的价值。
        Session afterRestart = handshake(idA, fpA, idB, fpB);
        ck("重启后派生出的是一把新密钥", !Arrays.equals(afterRestart.keyB, s.keyB));
        ck("新密钥解不开重启前收到的密文", decryptFails(afterRestart.keyB, sealed, ctx));
        ck("旧密文就此永久不可解（这就是丢消息）", decryptFails(staticKey, sealed, ctx));

        // ---------- 3. 长期密钥：能跨重启，但牺牲了前向保密 ----------
        System.out.println();
        System.out.println("=== 3. 换长期密钥封，重启后能解开 ===");
        byte[] envSealed = CryptoEngine.encrypt(staticKey, msg, ctx);
        ck("重启后仍能解开长期密钥封的信封",
                Arrays.equals(msg, CryptoEngine.decrypt(
                        CryptoEngine.deriveSessionKey(idB[1], idA[0], ctx), envSealed, ctx)));

        // 代价：长期私钥泄露，这些信封就全完了
        byte[] leaked = CryptoEngine.deriveSessionKey(idB[1], idA[0], ctx);
        ck("长期私钥泄露即可解开历史信封（已知代价）",
                Arrays.equals(msg, CryptoEngine.decrypt(leaked, envSealed, ctx)));

        // ---------- 4. 组合方案：实时用会话密钥，信封用长期密钥 ----------
        System.out.println();
        System.out.println("=== 4. 正确做法：两条路分开 ===");
        ck("实时通道用会话密钥（享受 PFS）", Arrays.equals(msg, CryptoEngine.decrypt(s.keyB, sealed, ctx)));
        ck("离线信封用长期密钥（能跨重启）", Arrays.equals(msg,
                CryptoEngine.decrypt(CryptoEngine.deriveSessionKey(idB[1], idA[0], ctx), envSealed, ctx)));
        ck("两种密文互不相同", !Arrays.equals(sealed, envSealed));
        ck("拿错密钥交叉解密都失败",
                decryptFails(s.keyB, envSealed, ctx) && decryptFails(staticKey, sealed, ctx));

        // ---------- 5. 降级：中间人拦掉 eph ----------
        System.out.println();
        System.out.println("=== 5. 拦掉临时公钥交换就退回静态密钥 ===");
        byte[] downgraded = CryptoEngine.deriveSessionKey(idA[1], idB[0], ctx);
        ck("没有 eph 时双方仍能通信（退回 v1）", Arrays.equals(downgraded, staticKey));
        byte[] downgradedSealed = CryptoEngine.encrypt(downgraded, msg, ctx);
        ck("此时长期私钥泄露可解这段对话",
                Arrays.equals(msg, CryptoEngine.decrypt(staticKey, downgradedSealed, ctx)));
        System.out.println("  —— 所以客户端必须把「当前是不是 PFS」显示给用户，");
        System.out.println("     协议层拦不住这种降级，只能让用户知道自己处在哪种模式。");

        System.out.println();
        System.out.println("结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
