import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/**
 * CipherRing 信令服务器管理终端。
 *
 * 设计要点:
 *  1. 独立端口(9878),与信令端口 9877 分离,不污染信令通道。
 *  2. 认证 = HMAC-SHA256 挑战应答(不是明文口令):
 *     服务端发 16 字节随机 challenge -> 客户端回 AUTH <hmac(PSK, challenge)>。
 *     挑战每连接随机,重放旧响应无效;比较用常量时间,防时序侧信道。
 *  3. PSK 落盘 ~/cipherring/psk.txt(600),首次启动自动生成 32 字节随机。
 *     信令服务器本身仍是"纯转发、不存内容",管理终端只操作房间元数据。
 *  4. 命令:status / rooms / kick <room> <peer> / log <n> / help / quit
 *
 * 局限(明确标注):管理通道是明文 TCP + HMAC 认证,不是 TLS。
 * 局域网内可接受;跨公网暴露必须套 SSH 隧道或加 TLS 层。
 */
public class ManagementServer {

    public static final int MGMT_PORT = 9878;
    private static volatile byte[] PSK;

    public static void start() {
        loadOrCreatePsk();
        Thread t = new Thread(() -> {
            // 默认只绑回环:管理口能改服务端配置,没有任何理由让公网看见它。
            // 真要远程管理,显式设 CR_MGMT_BIND=0.0.0.0,自己承担暴露面。
            String bind = System.getenv("CR_MGMT_BIND");
            if (bind == null || bind.trim().isEmpty()) bind = "127.0.0.1";
            try (ServerSocket ss = new ServerSocket(MGMT_PORT, 50,
                    java.net.InetAddress.getByName(bind))) {
                SignalingServer.log("[mgmt] console listening on " + bind + ":" + MGMT_PORT);
                while (true) {
                    Socket s = ss.accept();
                    new Thread(() -> handle(s), "mgmt-conn").start();
                }
            } catch (Exception e) {
                SignalingServer.log("[mgmt] fatal: " + e);
            }
        }, "mgmt");
        t.setDaemon(true);
        t.start();
    }

    // ---------- PSK 管理 ----------

    private static void loadOrCreatePsk() {
        try {
            File f = pskFile();
            if (f.exists()) {
                String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (s.length() >= 64) {
                    PSK = hexToBytes(s);
                    return;
                }
            }
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            PSK = k;
            f.getParentFile().mkdirs();
            java.nio.file.Files.write(f.toPath(), hex(k).getBytes(StandardCharsets.UTF_8));
            try {
                f.setReadable(false, false);
                f.setReadable(true, true);
                f.setWritable(false, false);
                f.setWritable(true, true);
            } catch (Throwable ignored) {}
            SignalingServer.log("[mgmt] generated new PSK -> " + f.getAbsolutePath());
            // 密钥不打进日志:日志会被轮转、被上传、被贴进 issue。
            // 要用就自己去 cat 上面那个文件。
        } catch (Exception e) {
            // 兜底:内存 PSK,进程重启即变
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            PSK = k;
            SignalingServer.log("[mgmt] PSK fallback(in-memory), 进程重启即失效");
        }
    }

    private static File pskFile() {
        String home = System.getProperty("user.home", ".");
        return new File(new File(home, "cipherring"), "psk.txt");
    }

    // ---------- 连接处理 ----------

    private static void handle(Socket sock) {
        try (Socket s = sock;
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(
                     new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true)) {

            s.setSoTimeout(30_000);
            byte[] challenge = new byte[16];
            new SecureRandom().nextBytes(challenge);
            out.println("CHALLENGE " + hex(challenge));

            String resp = in.readLine();
            if (resp == null) return;
            String[] p = resp.trim().split("\\s+");
            if (p.length != 2 || !"AUTH".equals(p[0])) {
                out.println("ERR usage: AUTH <hmac-hex>");
                return;
            }
            String expect = hmacHex(challenge);
            if (!constantTimeEquals(expect, p[1].toLowerCase())) {
                SignalingServer.log("[mgmt] auth failed from " + s.getRemoteSocketAddress());
                out.println("ERR auth failed");
                return;
            }
            out.println("OK CipherRing management console | type help");

            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] c = line.split("\\s+");
                switch (c[0]) {
                    case "help":
                        out.println("commands: status | rooms | kick <room> <peer> | log <n> | help | quit");
                        break;

                    case "status": {
                        long peers = 0;
                        for (SignalingServer.Room r : SignalingServer.rooms.values()) peers += r.peers.size();
                        out.println("rooms=" + SignalingServer.rooms.size() + " peers=" + peers
                                + " uptime=" + SignalingServer.uptimeSeconds() + "s"
                                + " mgmt_port=" + MGMT_PORT);
                        break;
                    }

                    case "rooms": {
                        if (SignalingServer.rooms.isEmpty()) {
                            out.println("(no rooms)");
                        } else {
                            for (SignalingServer.Room r : SignalingServer.rooms.values()) {
                                out.println("room=" + r.id + " owner=" + r.owner
                                        + " peers=" + r.peers.keySet()
                                        + " locked=" + r.locked);
                            }
                        }
                        break;
                    }

                    case "kick": {
                        if (c.length < 3) { out.println("ERR usage: kick <room> <peer>"); break; }
                        SignalingServer.Room r = SignalingServer.rooms.get(c[1]);
                        if (r == null) { out.println("ERR room not found"); break; }
                        PrintWriter target = r.peers.get(c[2]);
                        if (target == null) { out.println("ERR peer not in room"); break; }
                        target.printf("{\"type\":\"kicked\"}%n");
                        target.flush();
                        r.peers.remove(c[2]);
                        r.peerFps.remove(c[2]);
                        SignalingServer.log("[mgmt-kick] room=" + r.id + " peer=" + c[2]);
                        out.println("OK kicked " + c[2] + " from " + r.id);
                        break;
                    }

                    case "log": {
                        int n = 20;
                        if (c.length >= 2) {
                            try { n = Math.max(1, Math.min(200, Integer.parseInt(c[1]))); }
                            catch (NumberFormatException ignored) {}
                        }
                        for (String l : SignalingServer.recentLog(n)) out.println(l);
                        break;
                    }

                    case "quit":
                        out.println("bye");
                        return;

                    default:
                        out.println("ERR unknown command: " + c[0] + " (try help)");
                }
            }
        } catch (Exception e) {
            // 以前这里是 catch (Exception ignored) {},管理台命令失败时完全没线索。
            // 保留连接层不抛,但必须留下可诊断的日志。
            System.out.println("[mgmt] 会话异常结束: " + e);
        }
    }

    // ---------- 工具 ----------

    private static String hmacHex(byte[] msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(PSK, "HmacSHA256"));
            return hex(mac.doFinal(msg));
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static byte[] hexToBytes(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    /** 供外部(如脚本)计算 AUTH 响应:java -cp jar MgmtAuth <challenge-hex> */
    public static void main(String[] args) {
        loadOrCreatePsk();
        if (args.length == 1 && "psk".equals(args[0])) {
            System.out.println(hex(PSK));
        } else if (args.length == 1) {
            System.out.println(hmacHex(hexToBytes(args[0])));
        } else {
            System.out.println("usage: psk | <challenge-hex>");
        }
    }
}
