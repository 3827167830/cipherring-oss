import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;

/**
 * 密语圈 CipherRing - 信令服务器(基础版:创建/加入房间 + 邀请码)
 *
 * 职责边界(对应安全模型):
 *  - 只转发 WebRTC 建连信息(offer/answer/ICE candidate)。
 *  - 不承载音频流(音频 P2P 直连,不经此服务器)。
 *  - 不存历史、不存音频、不存身份数据(仅内存 rooms,重启即清)。
 *  - 元数据可见:能看到谁在线/谁发起/公钥指纹,看不到通话内容。
 *
 * 房间模型(基础版):
 *  - create: 创建者生成房间,服务器分配 room + inviteCode,创建者=owner。
 *  - join:   需提供正确 room + inviteCode,校验通过才准入,否则拒绝。
 *  - 准入门槛:邀请码(猜不到)。白名单+密钥轮换属完整版,本版不做。
 *
 * 协议(每行一个 JSON):
 *   C->S {"type":"create","from":"A","pubfp":"..."}
 *   S->C {"type":"created","room":"R","inviteCode":"XXXXXX"}
 *   C->S {"type":"join","room":"R","inviteCode":"XXXXXX","from":"B","pubfp":"..."}
 *   S->C {"type":"joined","room":"R","peers":["A",...]}        (给加入者)
 *   S->C {"type":"peer-joined","from":"B","pubfp":"..."}        (给房间内其他人)
 *   S->C {"type":"error","message":"..."}                       (校验失败)
 *   C->S {"type":"signal","to":"B","data":{...}}
 *   S->C {"type":"signal","from":"A","data":{...}}
 *
 * 纯 Java(仅 JDK),无第三方依赖。端口默认 9877。
 */
public class SignalingServer {

    static final int PORT = 9877;
    private static final SecureRandom RNG = new SecureRandom();
    // 邀请码字符集:去掉易混淆的 0/O、1/I/L
    private static final char[] CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789".toCharArray();

    static class Room {
        final String id;
        final String inviteCode;
        final String owner;
        volatile boolean locked = false;   // 锁房后新成员一律拒绝(防邀请码泄露)
        /** 固定房号(客户端指定的 roomId):成员全走光也不能删,否则"长久房间"失效。 */
        final boolean persistent;
        volatile long lastActiveMs = System.currentTimeMillis();
        final ConcurrentMap<String, PrintWriter> peers = new ConcurrentHashMap<>();
        // peerId -> 公钥指纹。joined 消息要把房内已有成员的指纹一并发给新加入者,
        // 否则成员只拿到房主 ID、拿不到指纹,客户端"未携带公钥指纹"直接拒绝建通话。
        final ConcurrentMap<String, String> peerFps = new ConcurrentHashMap<>();
        // peerId -> X25519 公钥(hex)。只有指纹无法做 ECDH,必须传公钥本体;
        // 指纹仍用于人工核对安全码,公钥用于派生会话密钥。
        final ConcurrentMap<String, String> peerKeys = new ConcurrentHashMap<>();
        Room(String id, String inviteCode, String owner, boolean persistent) {
            this.id = id; this.inviteCode = inviteCode; this.owner = owner;
            this.persistent = persistent;
        }
    }

    // roomId -> Room
    static final ConcurrentMap<String, Room> rooms = new ConcurrentHashMap<>();

    /** 一个已上线连接的身份信息。全局索引的目的:私聊不能只在房间内转发,
     *  否则两人不在同一房间时 signal 直接丢失("暂无可用对端")。 */
    static class Peer {
        final PrintWriter out;
        /** 二进制帧写端:与 out 共用同一个 socket 输出流。
         *  行式 JSON 承载不了 PCM 音频,PTT 降级通道走这里。 */
        final java.io.OutputStream raw;
        final String pubfp;
        final String pubkey;
        final Socket sock;          // 顶替旧连接时要能把它关掉,否则旧连接永久占位
        volatile String roomId;
        volatile long lastSeenMs = System.currentTimeMillis();
        /**
         * 身份令牌:peerId 第一次登记时由服务端生成并回给客户端,之后 create/join/ping
         * 都要带上。它是"顶替保护"的唯一可靠判据 —— 光看旧 socket 是否活跃没用,
         * App 重启时旧 socket 在服务端往往还是 ESTABLISHED(客户端已经没有了)。
         */
        volatile String token = "";
        /**
         * 二进制帧限速窗口。PTT 正常速率是 2 帧/秒(500ms 一片)，给 40 帧/秒足够宽松。
         *
         * <p>没有这个上限时，任何一个已登记的连接都能以网络带宽为限狂发 64KB 帧，
         * 服务端要逐帧解析载荷头再转发 —— 一台家用手机(4GB 内存)扛不住这种中转，
         * 表现是所有人一起掉线。这里按连接算，不按 IP，避免误伤同一 NAT 后的多个用户。
         */
        static final int BIN_RATE_PER_SEC = 40;
        long binWinStartMs = 0;
        int binWinCount = 0;

        /** 只由该连接的读线程调用，无需加锁。 */
        boolean allowBinary() {
            long now = System.currentTimeMillis();
            if (now - binWinStartMs >= 1000L) {
                binWinStartMs = now;
                binWinCount = 0;
            }
            return ++binWinCount <= BIN_RATE_PER_SEC;
        }
        Peer(PrintWriter out, java.io.OutputStream raw, String pubfp, String pubkey, Socket sock) {
            this.out = out;
            this.raw = raw;
            this.pubfp = pubfp == null ? "" : pubfp;
            this.pubkey = pubkey == null ? "" : pubkey;
            this.sock = sock;
        }

        /**
         * 发一个二进制帧:[0x00][u32 len][payload]。
         *
         * <p>为什么必须先 flush:文本走 PrintWriter(OutputStreamWriter 内部有字符缓冲),
         * 二进制直接写底层 OutputStream。不 flush 就会先冒出音频字节、后冒出半条 JSON,
         * 客户端按行解析直接把整条 SDP 读坏。锁 out 是因为 PrintWriter.printf 内部
         * 同步的是它自己,拿同一个对象才能互斥,保证"一整帧"不会被 JSON 插进来。
         */
        void sendRaw(byte[] payload) {
            if (payload == null || payload.length == 0) return;
            synchronized (out) {
                try {
                    out.flush();
                    raw.write(0x00);
                    raw.write((payload.length >>> 24) & 0xff);
                    raw.write((payload.length >>> 16) & 0xff);
                    raw.write((payload.length >>> 8) & 0xff);
                    raw.write(payload.length & 0xff);
                    raw.write(payload);
                    raw.flush();
                } catch (java.io.IOException e) {
                    // 对端已断:交给巡检清理,这里不抛,否则会把整条读循环带崩
                    log("[raw] 写入失败 " + (e.getMessage() == null ? "" : e.getMessage()));
                }
            }
        }
    }
    // peerId -> Peer(全局,与房间无关)
    static final ConcurrentMap<String, Peer> online = new ConcurrentHashMap<>();
    // 公钥指纹 -> peerId(供 lookup 反查,支持前缀匹配)
    static final ConcurrentMap<String, String> fpIndex = new ConcurrentHashMap<>();

    /** 单行上限:防止超长 JSON 撑爆内存(客户端最长是 SDP,几 KB 量级)。 */
    private static final int MAX_LINE = 256 * 1024;

    /** 单个二进制帧上限:500ms 的 16kHz 单声道 PCM16 是 16000 字节,64KB 足够且能挡住滥用。 */
    private static final int MAX_BIN = 64 * 1024;

    // 加入失败限速: 邀请码只有 6 位, 不限制就能被穷举, 也会把 server.log 刷爆
    private static final int  JOIN_FAIL_MAX = 15;
    private static final long JOIN_FAIL_WINDOW_MS = 5 * 60 * 1000L;
    private static final long JOIN_BLOCK_MS = 5 * 60 * 1000L;
    private static final ConcurrentMap<String, long[]> joinFails = new ConcurrentHashMap<>();

    // 日志自己管文件并轮转: shell 的 >> 重定向没法切, 长期跑会把手机剩余空间吃光
    private static final long LOG_MAX_BYTES =
            Long.getLong("cipher.log.max", 8_000_000L);
    private static final java.text.SimpleDateFormat TSF = mkTsf();

    /** Termux 里通常没有 TZ, JVM 会退成 UTC, 日志时间会差 8 小时。 */
    private static java.text.SimpleDateFormat mkTsf() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm:ss");
        try {
            String tz = System.getenv("TZ");
            f.setTimeZone(TimeZone.getTimeZone(
                    (tz != null && !tz.isEmpty()) ? tz : "Asia/Shanghai"));
        } catch (Throwable ignored) {
        }
        return f;
    }
    /** 同时在线连接上限:以前每连接一个裸线程,无上限,容易被拖死。 */
    private static final int MAX_CONNS = 400;
    /** 房间数上限:persistent 房永不回收,没有配额时单连接就能无限 create 把内存吃光。 */
    private static final int MAX_ROOMS = 200;
    /** 读超时:死连接(半开 TCP)不会自己退出,没有 SO_TIMEOUT 就永久占线程。 */
    private static final int SOCK_TIMEOUT_MS = 90_000;
    /**
     * 真实连接计数。P0:以前只用 online.size() 判过载 —— 那是"已登记身份"的数量,
     * 连上但不登记身份(既不 create 也不 join、也不 ping)的连接完全不计数、也不会被
     * reaper 清理,开几千条空连接就能把线程池和内存打满。
     */
    static final java.util.concurrent.atomic.AtomicInteger CONNS =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 空闲多久视为死连接(手机切网/Tailscale 掉线时 TCP 半开,不主动清理会永久占位)。 */
    // 旧客户端不发心跳,阈值设太短会把静坐在聊天页的用户误断;真掉线靠写失败检测兜底
    private static final long IDLE_TIMEOUT_MS = 30 * 60 * 1000L;
    /** 临时房空置多久回收;固定房号房不回收。 */
    private static final long TEMP_ROOM_TTL_MS = 30 * 60 * 1000L;

    static final ExecutorService POOL = new java.util.concurrent.ThreadPoolExecutor(
            8, 200, 60L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(MAX_CONNS + 16),
            threadFactoryOf(), new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    static ThreadFactory threadFactoryOf() {
        return new ThreadFactory() {
        private final java.util.concurrent.atomic.AtomicInteger n =
                new java.util.concurrent.atomic.AtomicInteger();
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "sig-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
    }

    // ---------- 运行日志(供管理终端 log 命令读取) ----------
    private static final int LOG_RING_MAX = 500;
    private static final Deque<String> LOG_RING = new ArrayDeque<>();
    static final long START_MS = System.currentTimeMillis();

    /** 统一日志出口:打印到 stdout + 存入环形缓冲。注意:只记元数据,不记通话内容。 */
    private static PrintWriter LOGW;
    private static long logBytes;

    /**
     * 限长读行:逐字节读到 \n,超过 max 立即抛 IOException 断开连接。
     * 不能再用 BufferedReader.readLine() —— 它读到换行为止,对端不发换行就能把堆撑爆。
     */
    private static String readLineLimited(java.io.InputStream in, int max) throws java.io.IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(256);
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c == '\r') continue;
            if (buf.size() >= max) {
                throw new java.io.IOException("行过长(> " + max + " 字节),已断开");
            }
            buf.write(c);
        }
        if (!any) return null;
        return buf.toString("UTF-8");
    }

    /** 一帧读出来的东西:要么是一行 JSON,要么是一段二进制。 */
    static final class Frame {
        final boolean bin;
        final byte[] data;
        Frame(boolean bin, byte[] data) { this.bin = bin; this.data = data; }
    }

    /**
     * 读一帧。首字节 0x00 判为二进制帧,格式 [0x00][u32 len][payload];其余按文本行读到 \n。
     *
     * <p>不能只用 readLineLimited:它是按 \n 切的,PCM 里随机出现的 0x0A 会被当成行尾,
     * 一条音频被切成几十段垃圾 JSON。所以先读 1 个字节做类型判别,再决定用哪种读法。
     */
    static Frame readFrame(java.io.InputStream in, int maxLine, int maxBin) throws java.io.IOException {
        int first = in.read();
        if (first == -1) return null;
        if (first == 0x00) {
            byte[] lb = new byte[4];
            int got = 0;
            while (got < 4) {
                int r = in.read(lb, got, 4 - got);
                if (r == -1) return null;
                got += r;
            }
            long len = ((long) (lb[0] & 0xff) << 24) | ((long) (lb[1] & 0xff) << 16)
                    | ((long) (lb[2] & 0xff) << 8) | (lb[3] & 0xff);
            if (len <= 0 || len > maxBin) throw new java.io.IOException("二进制帧长度非法: " + len);
            byte[] buf = new byte[(int) len];
            int off = 0;
            while (off < len) {
                int r = in.read(buf, off, (int) len - off);
                if (r == -1) return null;
                off += r;
            }
            return new Frame(true, buf);
        }
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(256);
        buf.write(first);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c == '\r') continue;
            if (buf.size() >= maxLine) throw new java.io.IOException("行过长(> " + maxLine + " 字节),已断开");
            buf.write(c);
        }
        return new Frame(false, buf.toByteArray());
    }

    /**
     * 转发一个 PTT 音频片。
     *
     * <p>载荷由客户端定义:[0]='P'(0x50) [1]=目标长度 [2..2+n)=目标 [..]=时间戳/序号/PCM。
     * 服务端不解析也不重排音频内容,只按目标做一次查找转发 —— 保持"服务端看不到明文"
     * 这条底线;音频在客户端就已用会话密钥加密,服务端拿到的只是一串不透明字节。
     *
     * <p>只支持点对点(p: 前缀):群聊 PTT 需要知道群成员名单,而服务端不存群表,
     * 盲转发等于把音频广播给房间里的所有人。
     */
    static void relayBinary(byte[] payload, String from, Peer self) {
        // 限速优先于一切：先砍超速的连接，再去解析载荷，省掉无谓的解析开销。
        if (self != null && !self.allowBinary()) return;
        if (payload == null || payload.length < 3) return;
        if ((payload[0] & 0xff) != 0x50) return;          // 非 PTT 帧,直接丢
        int tlen = payload[1] & 0xff;
        if (tlen <= 0 || payload.length < 2 + tlen) return;
        String wire = new String(payload, 2, tlen, StandardCharsets.UTF_8);
        if (!wire.startsWith("p:")) return;
        String to = wire.substring(2);
        if (to.isEmpty() || to.equals(from)) return;
        Peer target = online.get(to);
        if (target == null) return;                       // 对端不在线:PTT 不排队,过时即废
        target.sendRaw(payload);
    }

    /** 日志单行上限:500 条 x 512 字符 ≈ 256KB,而 500 x 256KB 曾是 128MB 堆上限。 */
    private static final int LOG_LINE_MAX = 512;

    static synchronized void log(String s) {
        if (s == null) return;
        if (s.length() > LOG_LINE_MAX) s = s.substring(0, LOG_LINE_MAX) + "…(" + s.length() + "B 已截断)";
        System.out.println(s);
        LOG_RING.addLast(s);
        while (LOG_RING.size() > LOG_RING_MAX) LOG_RING.removeFirst();
        writeLogFile(s);
    }

    /** 追加到 server.log, 超限切成 server.log.1(只留一份)。 */
    private static void writeLogFile(String s) {
        try {
            File f = new File("server.log");
            if (LOGW == null) {
                logBytes = f.length();
                LOGW = new PrintWriter(new FileWriter(f, true), true);
            }
            if (logBytes > LOG_MAX_BYTES) {
                try { LOGW.close(); } catch (Throwable ignored) {}
                LOGW = null;
                File old = new File("server.log.1");
                if (old.exists() && !old.delete()) return;
                if (!f.renameTo(old)) {
                    // 切不动就继续写原文件, 宁可日志大一点也不丢
                    LOGW = new PrintWriter(new FileWriter(f, true), true);
                } else {
                    LOGW = new PrintWriter(new FileWriter(f, true), true);
                    logBytes = 0;
                }
            }
            String line = "[" + TSF.format(new Date()) + "] " + s;
            LOGW.println(line);
            logBytes += line.length() + 1;
        } catch (Throwable ignored) {
        }
    }

    /** 最近 n 行日志(管理终端用)。 */
    static synchronized List<String> recentLog(int n) {
        int size = LOG_RING.size();
        int skip = Math.max(0, size - n);
        List<String> out = new ArrayList<>(Math.min(n, size));
        int i = 0;
        for (String l : LOG_RING) {
            if (i++ >= skip) out.add(l);
        }
        return out;
    }

    /** 服务已运行秒数。 */
    static long uptimeSeconds() {
        return (System.currentTimeMillis() - START_MS) / 1000;
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;
        log("[CipherRing signaling] listening on 0.0.0.0:" + port);
        log("[CipherRing signaling] create/join + inviteCode, relay-only, no storage.");
        // 启动管理终端(独立端口 9878,HMAC 挑战应答认证)
        ManagementServer.start();
        // 空闲连接与空置房间的巡检(手机切网/掉线时 TCP 半开,不清理会永久占位)
        startReaper();
        // 信令改走 TLS。证书用 --tls 参数指定 PKCS12 文件(默认 tls/sig.p12),
        // 口令来自环境变量 CIPHER_TLS_PASS(默认 cipher123)。
        // 客户端固定该证书的 SHA-256 指纹,自签也能防中间人。
        String ksPath = System.getProperty("cipher.tls.keystore", "tls/sig.p12");
        String ksPass = System.getProperty("cipher.tls.pass", "cipher123");
        javax.net.ssl.SSLServerSocket ss = null;
        java.io.File ksFile = new java.io.File(ksPath);
        if (ksFile.exists()) {
            try {
                java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
                try (java.io.FileInputStream fis = new java.io.FileInputStream(ksFile)) {
                    ks.load(fis, ksPass.toCharArray());
                }
                javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory
                        .getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(ks, ksPass.toCharArray());
                javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
                ctx.init(kmf.getKeyManagers(), null, null);
                ss = (javax.net.ssl.SSLServerSocket) ctx.getServerSocketFactory()
                        .createServerSocket(port);
                log("[CipherRing signaling] TLS enabled, keystore=" + ksPath);
            } catch (Exception e) {
                log("[CipherRing signaling] TLS init failed: " + e);
                ss = null;
            }
        } else {
            log("[CipherRing signaling] keystore not found: " + ksPath);
        }
        if (ss != null) {
            try (ServerSocket listener = ss) {
                while (true) {
                    Socket s = listener.accept();
                    int live = CONNS.incrementAndGet();
                    if (live > MAX_CONNS) {
                        log("[reject] too many connections (live=" + live + ")");
                        CONNS.decrementAndGet();
                        try { s.close(); } catch (IOException ignored) {}
                        continue;
                    }
                    try { s.setSoTimeout(SOCK_TIMEOUT_MS); } catch (Throwable ignored) {}
                    try { POOL.execute(() -> handle(s)); }
                    catch (Throwable rej) {   // 池满:不能让异常把 accept 循环带死
                        CONNS.decrementAndGet();
                        log("[reject] pool full: " + rej);
                        try { s.close(); } catch (IOException ignored) {}
                    }
                }
            }
        } else {
            // 没有证书时退回明文,避免服务整体不可用(日志会明确告警)
            log("[CipherRing signaling] !!! FALLBACK TO PLAINTEXT (no TLS) !!!");
            try (ServerSocket listener = new ServerSocket(port)) {
                while (true) {
                    Socket s = listener.accept();
                    int live = CONNS.incrementAndGet();
                    if (live > MAX_CONNS) {
                        log("[reject] too many connections (live=" + live + ")");
                        CONNS.decrementAndGet();
                        try { s.close(); } catch (IOException ignored) {}
                        continue;
                    }
                    try { s.setSoTimeout(SOCK_TIMEOUT_MS); } catch (Throwable ignored) {}
                    try { POOL.execute(() -> handle(s)); }
                    catch (Throwable rej) {   // 池满:不能让异常把 accept 循环带死
                        CONNS.decrementAndGet();
                        log("[reject] pool full: " + rej);
                        try { s.close(); } catch (IOException ignored) {}
                    }
                }
            }
        }
    }

    static void handle(Socket sock) {
        String roomId = null, peerId = null;
        try {
            try {
                sock.setKeepAlive(true);
                sock.setTcpNoDelay(true);
            } catch (Throwable ignored) {}

            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            java.io.OutputStream rawOut = sock.getOutputStream();
            PrintWriter out = new PrintWriter(
                    new OutputStreamWriter(rawOut, StandardCharsets.UTF_8), true);

            String line;
            // P0:以前用 in.readLine(),MAX_LINE 的检查在"整行读完"之后 —— 攻击者只要
            // 不发换行一直写,堆内存就无限增长到 OOM(单连接即可打穿进程)。改成限长读行。
            // 二进制帧(首字节 0x00)走旁路,不参与 JSON 解析。
            // 客户端在弱网下会把语音降级成 PTT 音频片,那些字节塞不进行式 JSON。
            Frame fr;
            while ((fr = readFrame(sock.getInputStream(), MAX_LINE, MAX_BIN)) != null) {
                if (fr.bin) {
                    if (peerId != null) {
                        Peer cur0 = online.get(peerId);
                        if (cur0 != null) cur0.lastSeenMs = System.currentTimeMillis();
                    }
                    relayBinary(fr.data, peerId, peerId == null ? null : online.get(peerId));
                    continue;
                }
                line = new String(fr.data, StandardCharsets.UTF_8).trim();
                if (line.isEmpty()) continue;
                if (peerId != null) {
                    Peer cur = online.get(peerId);
                    if (cur != null) cur.lastSeenMs = System.currentTimeMillis();
                }
                log("[recv] " + line);
                Map<String, String> m = parseFlatJson(line);
                String type = m.get("type");
                if (type == null) continue;

                if ("create".equals(type)) {
                    peerId = m.get("from");
                    String pubfp = m.getOrDefault("pubfp", "");
                    if (peerId == null) continue;
                    // 长久房间:客户端可传自定义固定房号;不传才随机(临时房)
                    String wanted = m.get("roomId");
                    boolean fixed = wanted != null && !wanted.isEmpty()
                            && wanted.matches("[A-Za-z0-9_-]{3,32}");
                    if (rooms.size() >= MAX_ROOMS) {
                        out.printf("{\"type\":\"error\",\"message\":\"服务器房间数已满,稍后再试\"}%n");
                        continue;
                    }
                    String room = fixed ? wanted : randomId(8);
                    if (rooms.containsKey(room)) {
                        // 固定房号已存在:拒绝重复创建(避免顶掉原房)
                        // 注意:客户端只认 message 字段,以前写成 msg -> 提示显示 null
                        out.printf("{\"type\":\"error\",\"message\":\"房间号已存在,换一个或直接加入\"}%n");
                        continue;
                    }
                    String code = randomCode(6);
                    Room r = new Room(room, code, peerId, fixed);
                    rooms.put(room, r);
                    r.peers.put(peerId, out);
                    r.peerFps.put(peerId, pubfp);
                    r.peerKeys.put(peerId, m.getOrDefault("pubkey", ""));
                    roomId = room;
                    Peer me = new Peer(out, rawOut, pubfp, m.getOrDefault("pubkey", ""), sock);
                    me.token = m.getOrDefault("token", "");
                    me.roomId = room;
                    if (!register(peerId, me)) {
                        out.printf("{\"type\":\"error\",\"message\":\"该身份已在别处在线,拒绝顶替\"}%n");
                        continue;
                    }
                    out.printf("{\"type\":\"created\",\"room\":\"%s\",\"inviteCode\":\"%s\",\"token\":\"%s\"}%n",
                            room, code, me.token);
                    log("[members] room=" + room + " " + r.peers.keySet());
                    log("[create] room=" + room + " owner=" + peerId
                            + " code=" + code);

                } else if ("join".equals(type)) {
                    String room = m.get("room");
                    String code = m.getOrDefault("inviteCode", "");
                    peerId = m.get("from");
                    String pubfp = m.getOrDefault("pubfp", "");
                    if (room == null || peerId == null) continue;

                    String ip = ipOf(sock);
                    long[] fc = joinFails.computeIfAbsent(ip, k -> new long[3]);
                    synchronized (fc) {
                        if (fc[2] > System.currentTimeMillis()) {
                            out.printf("{\"type\":\"error\",\"message\":\"尝试过于频繁,请 5 分钟后再试\"}%n");
                            log("[join-block] ip=" + ip + " (rate limited)");
                            continue;
                        }
                    }
                    Room r = rooms.get(room);
                    if (r == null) {
                        countJoinFail(ip);
                        out.printf("{\"type\":\"error\",\"message\":\"房间不存在\"}%n");
                        continue;
                    }
                    if (!r.inviteCode.equals(code)) {
                        countJoinFail(ip);
                        out.printf("{\"type\":\"error\",\"message\":\"邀请码无效\"}%n");
                        log("[join-reject] room=" + room + " peer=" + peerId
                                + " (bad code)");
                        continue;
                    }
                    // 锁房:房主锁定后新成员一律拒绝(防邀请码泄露被乱进)
                    if (r.locked) {
                        out.printf("{\"type\":\"error\",\"message\":\"房间已锁定,无法加入\"}%n");
                        log("[join-reject] room=" + room + " peer=" + peerId
                                + " (locked)");
                        continue;
                    }
                    // 准入成功
                    r.peers.put(peerId, out);
                    r.peerFps.put(peerId, pubfp);
                    r.peerKeys.put(peerId, m.getOrDefault("pubkey", ""));
                    roomId = room;
                    Peer me = new Peer(out, rawOut, pubfp, m.getOrDefault("pubkey", ""), sock);
                    me.token = m.getOrDefault("token", "");
                    me.roomId = room;
                    if (!register(peerId, me)) {
                        out.printf("{\"type\":\"error\",\"message\":\"该身份已在别处在线,拒绝顶替\"}%n");
                        continue;
                    }
                    // 给加入者:当前已在房间内的其他成员(带各自公钥指纹)
                    // 关键修复:此前 peers 只含 ID、不含 pubfp,导致成员拿到房主 ID
                    // 却拿不到房主指纹,客户端 peerFps 为空 -> "未携带公钥指纹,拒绝建通话",
                    // 握手在安全码核对前就断了。现改为 [ID,指纹] 交替数组,客户端按对还原。
                    List<String> others = new ArrayList<>();
                    for (String p : r.peers.keySet()) {
                        if (!p.equals(peerId)) {
                            others.add(p);
                            others.add(r.peerFps.getOrDefault(p, ""));
                            others.add(r.peerKeys.getOrDefault(p, ""));
                        }
                    }
                    out.printf("{\"type\":\"joined\",\"room\":\"%s\",\"peers\":[%s],\"token\":\"%s\"}%n",
                            room, joinQuoted(others), me.token);
                    // 通知房间内其他人
                    for (Map.Entry<String, PrintWriter> e : r.peers.entrySet()) {
                        if (!e.getKey().equals(peerId)) {
                            e.getValue().printf(
                                    "{\"type\":\"peer-joined\",\"from\":\"%s\",\"pubfp\":\"%s\",\"pubkey\":\"%s\"}%n",
                                    esc(peerId), esc(pubfp), esc(m.getOrDefault("pubkey", "")));
                        }
                    }
                    log("[join] room=" + room + " peer=" + peerId
                            + " (online=" + r.peers.size() + ")");

                } else if ("signal".equals(type)) {
                    String to = m.get("to");
                    String data = m.getOrDefault("data", "{}");
                    if (to == null) continue;
                    if (peerId == null) {
                        // 未登记身份就发信令:以前这里直接 continue,offer/answer 被
                        // 静默丢弃,两端互相干等,日志里也看不出来。改为明确回错。
                        log("[drop] signal 未登记身份,已丢弃 -> " + to);
                        out.printf("{\"type\":\"error\",\"message\":\"尚未登记身份,请重连后再发\"}%n");
                        continue;
                    }
                    // 全局转发:不再要求双方在同一房间(私聊本来就不该依赖语音房间)
                    Peer target = online.get(to);
                    if (target != null) {
                        target.out.printf("{\"type\":\"signal\",\"from\":\"%s\",\"data\":%s}%n",
                                esc(peerId), data);
                        // PrintWriter 吞异常:对端已断时 checkError() 才为 true,
                        // 不查就会一直往死连接写,对端看着"在线"其实收不到。
                        if (target.out.checkError()) {
                            dropDead(to, target);
                        }
                    } else {
                        // 明确告知对端不在线,别让客户端空等
                        out.printf("{\"type\":\"signal-fail\",\"to\":\"%s\",\"reason\":\"对方不在线\"}%n",
                                esc(to));
                    }

                } else if ("lookup".equals(type)) {
                    // 按公钥指纹(或前缀)查对端公钥,用于不依赖房间的私聊建链
                    String fp = m.getOrDefault("pubfp", "");
                    String id = m.get("peer");
                    String found = null;
                    if (id != null && !id.isEmpty()) {
                        Peer p = online.get(id);
                        if (p != null && !p.pubkey.isEmpty()) found = id;
                    }
                    // 前缀太短会命中任意用户(信息泄露),至少 8 位
                    if (found == null && fp.length() >= 8) {
                        if (fpIndex.containsKey(fp)) {
                            found = fpIndex.get(fp);
                        } else {
                            for (Map.Entry<String, String> e : fpIndex.entrySet()) {
                                if (e.getKey().startsWith(fp)) { found = e.getValue(); break; }
                            }
                        }
                    }
                    if (found != null) {
                        Peer p = online.get(found);
                        out.printf("{\"type\":\"pubkey\",\"peer\":\"%s\",\"pubfp\":\"%s\",\"pubkey\":\"%s\"}%n",
                                esc(found), esc(p.pubfp), esc(p.pubkey));
                    } else {
                        out.printf("{\"type\":\"pubkey\",\"peer\":\"\",\"pubfp\":\"\",\"pubkey\":\"\"}%n");
                    }
                    log("[lookup] fp=" + fp + " id=" + id + " -> " + found);
                } else if ("lock".equals(type)) {
                    // 房主锁房/开锁:锁定后新成员一律拒绝
                    if (roomId == null) continue;
                    Room r = rooms.get(roomId);
                    if (r == null || !peerId.equals(r.owner)) continue; // 只有房主能锁
                    boolean lock = "true".equals(m.getOrDefault("locked", "true"));
                    r.locked = lock;
                    out.printf("{\"type\":\"lock-state\",\"locked\":%s}%n", lock);
                    log("[lock] room=" + roomId + " locked=" + lock);

                } else if ("kick".equals(type)) {
                    // 房主踢人:把目标成员移出房间并通知全群(触发密钥重协商)
                    if (roomId == null) continue;
                    Room r = rooms.get(roomId);
                    if (r == null || !peerId.equals(r.owner)) continue; // 只有房主能踢
                    String target = m.get("target");
                    if (target == null || target.equals(peerId)) continue;
                    // P0:以前不判 tp==null 就 online.remove(target) —— 房主只要建一个自己的房,
                    // 就能"踢"掉任意在线用户(跨房 DoS),而且对方房间里的身份也被抹掉。
                    // 改成一次拿旧值:目标不在本房间就直接忽略。
                    PrintWriter tp = r.peers.remove(target);
                    if (tp == null) {
                        log("[kick-miss] room=" + roomId + " target=" + target + " 不在本房间,忽略");
                        continue;
                    }
                    tp.printf("{\"type\":\"kicked\"}%n"); // 通知被踢者
                    // 踢人必须同时摘在线表:否则被踢者照样能私聊、也能继续 lookup 到公钥
                    Peer kicked = online.remove(target);
                    if (kicked != null && !kicked.pubfp.isEmpty()) fpIndex.remove(kicked.pubfp, target);
                    r.peerFps.remove(target);
                    r.peerKeys.remove(target);
                    // 通知其余成员:某人被踢(触发重协商,防退群监听)
                    for (Map.Entry<String, PrintWriter> e : r.peers.entrySet()) {
                        if (!e.getKey().equals(peerId)) {
                            e.getValue().printf("{\"type\":\"peer-left\",\"from\":\"%s\",\"kicked\":true}%n",
                                    esc(target));
                        }
                    }
                    log("[kick] room=" + roomId + " target=" + target);

                } else if ("leave".equals(type)) {
                    // 只退房间,不断连接:以前 break 直接把 TCP 断了,
                    // 客户端"挂断后再发消息"就没通道了(只能干等重连)。
                    if (roomId != null && peerId != null) {
                        Room r = rooms.get(roomId);
                        if (r != null) leaveRoom(r, peerId, false);
                    }
                    if (peerId != null) {
                        Peer p = online.get(peerId);
                        if (p != null) p.roomId = null;
                    }
                    roomId = null;
                    out.printf("{\"type\":\"left\"}%n");
                } else if ("ping".equals(type)) {
                    // 心跳:客户端定时发,服务端回 pong;同时刷新活跃时间。
                    // 关键修复:客户端重连后通常只发 ping(不重新 create/join),
                    // 若 ping 时不在线表里重新绑定当前 socket,转发会一直打到
                    // 已死的旧连接上,对端 offer/answer 全部石沉大海。
                    String pid = m.getOrDefault("from", "");
                    if (!pid.isEmpty()) {
                        Peer cur = online.get(pid);
                        if (cur == null || cur.sock != sock) {
                            // 旧客户端心跳不带 pubfp/pubkey,新连接也不能把已有公钥冲成空值
                            String pf = m.getOrDefault("pubfp", "");
                            String pk = m.getOrDefault("pubkey", "");
                            if (cur != null) {
                                if (pf.isEmpty()) pf = cur.pubfp;
                                if (pk.isEmpty()) pk = cur.pubkey;
                            }
                            Peer me = new Peer(out, rawOut, pf, pk, sock);
                            me.token = m.getOrDefault("token", "");
                            if (!register(pid, me)) {
                                out.printf("{\"type\":\"error\",\"message\":\"该身份已在别处在线,拒绝顶替\"}%n");
                                out.printf("{\"type\":\"pong\"}%n");
                                continue;
                            }
                            peerId = pid;
                            log("[rebind] " + pid + " -> 新连接");
                        } else {
                            cur.lastSeenMs = System.currentTimeMillis();
                        }
                    } else {
                        Peer p = peerId == null ? null : online.get(peerId);
                        if (p != null) p.lastSeenMs = System.currentTimeMillis();
                    }
                    Peer pp = peerId == null ? null : online.get(peerId);
                    out.printf("{\"type\":\"pong\",\"token\":\"%s\"}%n",
                            pp == null ? "" : pp.token);
                }
            }
        } catch (Exception e) {
            // 连接断开等,忽略
        } finally {
            // 关键:同名重连时 online 里可能已经是"新连接",这里不能无脑删。
            // 以前 online.remove(pid) 不看身份,旧连接一断就把新连接从在线表摘掉,
            // 于是"刚连上就显示对方离线"。
            Peer self = peerId == null ? null : online.get(peerId);
            if (peerId != null) {
                if (self != null && self.sock == sock) {
                    online.remove(peerId, self);
                    if (!self.pubfp.isEmpty()) fpIndex.remove(self.pubfp, peerId);
                }
            }
            // 只有"当前连接"才做房间清理:同名重连时 online 里已是新连接,
            // 旧连接这时退场若照样 leaveRoom,会把刚接手的新连接从房间里踢出去。
            boolean isCurrent = (self == null) || (self.sock == sock);
            if (roomId != null && peerId != null && isCurrent) {
                Room r = rooms.get(roomId);
                if (r != null) {
                    leaveRoom(r, peerId, true);
                }
                log("[leave] room=" + roomId + " peer=" + peerId
                        + " t=" + System.currentTimeMillis() % 100000
                        + " port=" + sock.getPort());
            } else if (peerId != null) {
                log("[fin-skip] peer=" + peerId + " t=" + System.currentTimeMillis() % 100000
                        + " port=" + sock.getPort() + " (旧连接退场,不动房间)");
            }
            try { sock.close(); } catch (IOException ignored) {}
            CONNS.decrementAndGet();
        }
    }

    /** 登记在线身份。同名重连时顶替旧连接:旧 PrintWriter 关掉、旧 socket 关掉,
     *  否则旧连接永久占位,新连接反而收不到消息(表现为"对方在线但发不到")。 */
    /** 生成身份令牌(不可预测)。 */
    static String newToken() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** 按公钥算身份指纹:与客户端 CryptoEngine 一致 —— SHA-256(pubkey)[0:16] 的小写 hex(32 字符)。 */
    static String fpOf(String pubkeyHex) {
        try {
            byte[] pk = hexToBytes(pubkeyHex);
            byte[] dg = java.security.MessageDigest.getInstance("SHA-256").digest(pk);
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", dg[i]));
            return sb.toString();
        } catch (Throwable t) { return ""; }
    }

    static byte[] hexToBytes(String h) {
        int n = h.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    /** 顶替保护窗口:旧连接在这个时间内还有数据,就认为它还活着,拒绝被顶替。 */
    private static final long STEAL_GUARD_MS = 90_000L;

    /**
     * 登记在线身份。返回 false 表示被拒(同名身份的旧连接仍活跃)。
     *
     * P0 修复:以前无条件 online.put(peerId, me) 并关掉旧 socket。但 from 是客户端
     * 自己填的,任何人发 {"type":"create","from":"<任意在线peerId>"} 就能踢掉对方
     * 并顶替其身份,截获其全部 signal(SDP、公钥)。现在只有旧连接"确实已死"才允许顶替。
     */
    static boolean register(String peerId, Peer me) {
        Peer old = online.get(peerId);
        if (old != null && old != me && old.sock != me.sock) {
            long idle = System.currentTimeMillis() - old.lastSeenMs;
            boolean alive = old.sock.isConnected() && !old.sock.isClosed()
                    && idle < STEAL_GUARD_MS;
            // 令牌对得上 = 真是本人重连(App 重启/换网),允许顶替;
            // 令牌对不上且旧连接还活着 = 别人在冒用这个身份,拒绝。
            boolean tokOk = !old.token.isEmpty() && old.token.equals(me.token);
            if (alive && !tokOk) {
                log("[steal-reject] peer=" + peerId + " 旧连接仍活跃(" + idle + "ms 前有数据)"
                        + "且令牌不匹配,拒绝顶替");
                return false;
            }
            if (!tokOk) log("[replace] peer=" + peerId + " 令牌为空(旧客户端),按判活顶替");
            try { old.out.flush(); } catch (Throwable ignored) {}
            try { old.sock.close(); } catch (Throwable ignored) {}
            log("[replace] peer=" + peerId + " (旧连接已判死,关闭)");
        }
        online.put(peerId, me);
        // 关键:ping rebind 会用"同一 socket"新建一个 Peer 对象登记,
        // 随后 create/join 再 register 时 old 与 me 对象不同但 socket 相同,
        // 若照旧 close(old.sock) 等于把自己的连接关掉(现象:建房间瞬间掉线、房间空)。
        // P0:以前直接 fpIndex.put(宣称的 pubfp) —— 指纹索引可被投毒,lookup 会返回攻击者公钥,
        // "公钥即身份"就废了。现在由服务端自己按公钥算指纹,不符就拒绝入索引。
        if (me.token.isEmpty()) {
            me.token = newToken();
            log("[token] peer=" + peerId + " 已生成身份令牌");
        }
        if (!me.pubfp.isEmpty() && !me.pubkey.isEmpty()) {
            String real = fpOf(me.pubkey);
            if (real.isEmpty() || !real.equalsIgnoreCase(me.pubfp)) {
                log("[fp-reject] peer=" + peerId + " 指纹与公钥不符(宣称 " + me.pubfp + " 实算 " + real + ")");
            } else {
                fpIndex.put(me.pubfp, peerId);
            }
        }
        return true;
    }

    /** 连接已死:从在线表和指纹索引里摘掉,并按房间广播离开。 */
    static String ipOf(Socket s) {
        try { return s.getInetAddress().getHostAddress(); } catch (Throwable t) { return "?"; }
    }

    static void countJoinFail(String ip) {
        long now = System.currentTimeMillis();
        long[] fc = joinFails.computeIfAbsent(ip, k -> new long[3]);
        synchronized (fc) {
            if (fc[1] == 0 || now - fc[1] > JOIN_FAIL_WINDOW_MS) { fc[0] = 0; fc[1] = now; }
            fc[0]++;
            if (fc[0] >= JOIN_FAIL_MAX) {
                fc[2] = now + JOIN_BLOCK_MS;
                fc[0] = 0;
                log("[join-block] ip=" + ip + " blocked " + (JOIN_BLOCK_MS / 1000) + "s");
            }
        }
    }

    static void dropDead(String peerId, Peer p) {
        if (p == null) return;
        online.remove(peerId, p);
        if (!p.pubfp.isEmpty()) fpIndex.remove(p.pubfp, peerId);
        if (p.roomId != null) {
            Room r = rooms.get(p.roomId);
            if (r != null) leaveRoom(r, peerId, false);
        }
        try { p.sock.close(); } catch (Throwable ignored) {}
        log("[dead] peer=" + peerId + " (写失败,已清理)");
    }

    /** 离开房间。notify=true 时向剩余成员广播 peer-left。
     *  固定房号的房间即使空了也保留(否则"长久房间"一挂断就消失,再进提示房间不存在)。 */
    static void leaveRoom(Room r, String peerId, boolean notify) {
        r.peers.remove(peerId);
        r.peerFps.remove(peerId);
        r.peerKeys.remove(peerId);
        r.lastActiveMs = System.currentTimeMillis();
        if (notify) {
            int sent = 0;
            for (Map.Entry<String, PrintWriter> e : r.peers.entrySet()) {
                if (!e.getKey().equals(peerId)) {
                    e.getValue().printf("{\"type\":\"peer-left\",\"from\":\"%s\"}%n", esc(peerId));
                    e.getValue().flush();
                    if (e.getValue().checkError()) {
                        log("[notify] 写 " + e.getKey() + " 失败");
                    } else sent++;
                }
            }
            log("[notify] peer-left " + peerId + " -> " + sent + " 人, 房间剩余 " + r.peers.size());
        }
        // 房间空了不再立刻删。以前立刻删,导致"房主刚建好房间,自己重连一次房间就消失",
        // 客户端表现是「错误: 房间不存在」。交给 reaper 按 TEMP_ROOM_TTL_MS 统一回收。
        if (r.peers.isEmpty() && !r.persistent) {
            log("[empty] room=" + r.id + " 已空,保留 " + (TEMP_ROOM_TTL_MS / 60000) + " 分钟");
        }
    }

    /** 巡检:清空闲死连接 + 回收长期空置的临时房。 */
    static void startReaper() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(60_000L);
                    long now = System.currentTimeMillis();
                    for (Map.Entry<String, Peer> e : online.entrySet()) {
                        if (now - e.getValue().lastSeenMs > IDLE_TIMEOUT_MS) {
                            dropDead(e.getKey(), e.getValue());
                        }
                    }
                    for (Room r : rooms.values()) {
                        if (!r.persistent && r.peers.isEmpty()
                                && now - r.lastActiveMs > TEMP_ROOM_TTL_MS) {
                            rooms.remove(r.id, r);
                            log("[reap] room=" + r.id + " (空置回收)");
                        }
                    }
                    // 限速表清理: 窗口过期且未在封禁中的条目丢掉, 防止被刷爆内存
                    for (Map.Entry<String, long[]> e : joinFails.entrySet()) {
                        long[] fc = e.getValue();
                        boolean stale;
                        synchronized (fc) {
                            stale = fc[2] <= now && (fc[1] == 0
                                    || now - fc[1] > JOIN_FAIL_WINDOW_MS * 4);
                        }
                        if (stale) joinFails.remove(e.getKey(), fc);
                    }
                } catch (InterruptedException ie) {
                    return;
                } catch (Throwable ignored) {
                }
            }
        }, "reaper");
        t.setDaemon(true);
        t.start();
    }

    static String randomId(int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append(CODE_CHARS[RNG.nextInt(CODE_CHARS.length)]);
        return sb.toString();
    }

    static String randomCode(int len) { return randomId(len); }

    static String joinQuoted(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(esc(list.get(i))).append('"');
        }
        return sb.toString();
    }

    // 极简扁平 JSON 解析
    static Map<String, String> parseFlatJson(String line) {
        Map<String, String> map = new HashMap<>();
        int i = 0, n = line.length();
        while (i < n) {
            int kStart = line.indexOf('"', i);
            if (kStart < 0) break;
            int kEnd = line.indexOf('"', kStart + 1);
            if (kEnd < 0) break;
            String key = line.substring(kStart + 1, kEnd);
            int colon = line.indexOf(':', kEnd);
            if (colon < 0) break;
            int vStart = colon + 1;
            while (vStart < n && line.charAt(vStart) == ' ') vStart++;
            if (vStart >= n) break;
            if (line.charAt(vStart) == '"') {
                int vEnd = line.indexOf('"', vStart + 1);
                if (vEnd < 0) break;
                map.put(key, line.substring(vStart + 1, vEnd));
                i = vEnd + 1;
            } else {
                int vEnd = vStart;
                if (line.charAt(vStart) == '{' || line.charAt(vStart) == '[') {
                    char open = line.charAt(vStart);
                    char close = open == '{' ? '}' : ']';
                    int depth = 0;
                    boolean inStr = false;
                    for (; vEnd < n; vEnd++) {
                        char c = line.charAt(vEnd);
                        if (c == '"' && (vEnd == 0 || line.charAt(vEnd - 1) != '\\')) inStr = !inStr;
                        if (!inStr) {
                            if (c == open) depth++;
                            else if (c == close) { depth--; if (depth == 0) { vEnd++; break; } }
                        }
                    }
                } else {
                    while (vEnd < n && line.charAt(vEnd) != ',' && line.charAt(vEnd) != '}') vEnd++;
                }
                map.put(key, line.substring(vStart, vEnd));
                i = vEnd;
            }
            while (i < n && (line.charAt(i) == ',' || line.charAt(i) == ' ')) i++;
        }
        return map;
    }

    static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}