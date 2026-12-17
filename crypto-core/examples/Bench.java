import ring.cipher.crypto.CryptoEngine;
import java.nio.charset.StandardCharsets;

/**
 * 加解密吞吐基准。
 *
 * 目的很具体：回答"旧手机能不能扛得住"。
 * 跑这个的机器是 2019 年的麒麟 985（8GB），
 * 也就是 README 里说的那台当服务器的手机。
 *
 * 注意这是 JIT 冷启动后的稳态数字，不是峰值。第一次调用会慢很多。
 */
public class Bench {
    public static void main(String[] args) throws Exception {
        byte[][] idA = CryptoEngine.generateKeyPair();
        byte[][] idB = CryptoEngine.generateKeyPair();
        String fpA = CryptoEngine.fingerprint(idA[0]);
        String fpB = CryptoEngine.fingerprint(idB[0]);
        String ctxS = fpA.compareTo(fpB) < 0 ? fpA + "|" + fpB : fpB + "|" + fpA;
        byte[] ctx = ctxS.getBytes(StandardCharsets.UTF_8);

        // 一次握手，拿到会话密钥（握手本身只做一次，不计入吞吐）
        byte[][] ephA = CryptoEngine.newEphemeral();
        byte[][] ephB = CryptoEngine.newEphemeral();
        byte[] ssA = CryptoEngine.staticShared(idA[1], idB[0]);
        byte[] ssB = CryptoEngine.staticShared(idB[1], idA[0]);
        String authA = CryptoEngine.ephAuth(ssA, fpA, ephA[0]);
        String authB = CryptoEngine.ephAuth(ssB, fpB, ephB[0]);
        if (!CryptoEngine.verifyEphAuth(ssA, fpB, ephB[0], authB)
                || !CryptoEngine.verifyEphAuth(ssB, fpA, ephA[0], authA)) {
            System.out.println("握手失败，基准中止");
            System.exit(1);
        }
        byte[] key = CryptoEngine.deriveSessionKeyPfs(ephA[1], ephB[0], ctx);

        System.out.println("=== 握手（一次性） ===");
        int hn = 2000;
        long t0 = System.nanoTime();
        for (int i = 0; i < hn; i++) {
            byte[][] eA = CryptoEngine.newEphemeral();
            byte[][] eB = CryptoEngine.newEphemeral();
            String aA = CryptoEngine.ephAuth(ssA, fpA, eA[0]);
            String aB = CryptoEngine.ephAuth(ssB, fpB, eB[0]);
            CryptoEngine.verifyEphAuth(ssA, fpB, eB[0], aB);
            CryptoEngine.verifyEphAuth(ssB, fpA, eA[0], aA);
            CryptoEngine.deriveSessionKeyPfs(eA[1], eB[0], ctx);
        }
        double hMs = (System.nanoTime() - t0) / 1e6 / hn;
        System.out.printf("完整握手（两把临时密钥+两次验签+派生）: %.3f ms/次%n", hMs);

        System.out.println();
        System.out.println("=== 加解密吞吐 ===");
        int[] sizes = {64, 256, 1024, 4096};
        String[] labels = {"一条短消息", "一条长消息", "一段对话", "一个文件块"};
        System.out.printf("%-10s %8s %12s %12s%n", "负载", "字节", "加密", "解密");
        for (int i = 0; i < sizes.length; i++) {
            int n = sizes[i];
            byte[] plain = new byte[n];
            for (int k = 0; k < n; k++) plain[k] = (byte) (k & 0x7f);

            int iters = n <= 256 ? 20000 : (n <= 1024 ? 10000 : 3000);
            // 预热
            for (int k = 0; k < 500; k++) CryptoEngine.decrypt(key, CryptoEngine.encrypt(key, plain, ctx), ctx);

            long e0 = System.nanoTime();
            byte[] sealed = null;
            for (int k = 0; k < iters; k++) sealed = CryptoEngine.encrypt(key, plain, ctx);
            double eMs = (System.nanoTime() - e0) / 1e6 / iters;

            long d0 = System.nanoTime();
            for (int k = 0; k < iters; k++) CryptoEngine.decrypt(key, sealed, ctx);
            double dMs = (System.nanoTime() - d0) / 1e6 / iters;

            System.out.printf("%-10s %8d %9.4f ms %9.4f ms%n", labels[i], n, eMs, dMs);
        }

        System.out.println();
        System.out.println("=== 换算成人能理解的话 ===");
        byte[] msg = "在吗，晚上一起打两把？".getBytes(StandardCharsets.UTF_8);
        int n = 20000;
        for (int k = 0; k < 500; k++) CryptoEngine.decrypt(key, CryptoEngine.encrypt(key, msg, ctx), ctx);
        long s0 = System.nanoTime();
        for (int k = 0; k < n; k++) CryptoEngine.decrypt(key, CryptoEngine.encrypt(key, msg, ctx), ctx);
        double perMsg = (System.nanoTime() - s0) / 1e6 / n;
        System.out.printf("一条 %d 字节的消息，加密+解密共 %.4f ms%n", msg.length, perMsg);
        System.out.printf("一秒钟能处理 %.0f 条（单核，JIT 已预热）%n", 1000 / perMsg);
        System.out.println();
        System.out.println("对比：WebRTC 音频一帧 20 ms。加密开销在这个量级以下，");
        System.out.println("      所以瓶颈从来不在密码学，而在网络和那台旧手机的 CPU 调度。");
    }
}
