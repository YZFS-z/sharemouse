package com.sharemouse.pad;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 手机控制手机 —— 原生控制端的高稳定 WebSocket 客户端。
 *
 * 连的是被控手机里 HostServer（端口 24805）的 /ws，协议与网页控制端
 * （webpad_web/js/controller.js + common.js 的 WSClient）**完全一致**：
 *
 *   WS 握手 → {"type":"join","role":"controller","token":"XXXXXX"}
 *          ← {"type":"joined","index":N,...,"target":"phone"}
 *          → {"type":"input","state":{"axes":{lx,ly,rx,ry},"buttons":{..}}}
 *          → {"t":"mm"/"m"/"w"/"vk"/"text",...}   触控板 / 键盘原生指令
 *          → {"type":"ping","t":<毫秒>}  ← {"type":"pong","t":<毫秒>}
 *
 * 为什么要原生客户端而不是继续用浏览器扫码 —— 连接稳定性。网页 WSClient
 * 的 onclose 才重连，而 TCP 的"静默断连"（WiFi 休眠、切 4G、被控端被系统
 * 杀掉、路由器 NAT 超时）根本不会触发 onclose，表现为"看着连着但没反应"。
 * 这里用四层机制把这类假连接彻底治掉：
 *
 *   1. 心跳：PING_INTERVAL 发一次 ping，服务端回 pong，顺带算 RTT；
 *   2. 假死检测：DEAD_TIMEOUT 内没收到**任何**帧（含 pong）就判定连接已死，
 *      主动关掉 socket 走重连，不再干等 TCP 超时；
 *   3. 指数退避重连：失败间隔 0.5s→1s→2s→…→8s 封顶，连上一次立刻清零，
 *      避免被控端还没起来时疯狂重试；
 *   4. 鉴权重放：每条新连接（包括重连）都重新发 join+token——服务端每条
 *      socket 都是全新 session，不重发就永远停在未加入状态、指令被丢。
 *
 * 另外两条属于"不卡、不留后遗症"：
 *   - 写线程 + 有界队列：UI 每帧发手柄状态（40Hz）也不会阻塞，队列满就丢最旧；
 *   - 每次连接失效都会 onDead() 通知上层把所有按住的键/摇杆归零，避免"卡键"。
 *
 * 刻意不 import 任何 android.*：本文件原样在桌面 JVM 上跑 PhoneClientTest，
 * 用真的 HostServer 做端到端验证（握手/心跳/假死/重连/鉴权）。UI 线程切换
 * 由调用方（ControlActivity）用 runOnUiThread 负责。
 */
public final class PhoneClient {

    public interface Listener {
        /** state: disconnected / connecting / online / reconnecting / error */
        void onStatus(String state, String detail);
        /** 握手成功、拿到手柄位。target 通常是 "phone"。 */
        void onJoined(int index, String target);
        /** 收到 pong，rtt 为往返毫秒。 */
        void onPong(int rtt);
        /** 连接失效（掉线 / 假死 / 被拒）：上层应把所有输入归零。 */
        void onDead();
        void onLog(String msg);
    }

    /** 时序参数集中在这里，测试时注入短值加速（生产用 DEFAULT_CONFIG）。 */
    public static final class Config {
        public int connectTimeoutMs = 4000;
        public int readTickMs = 500;        // 读循环 soTimeout，兼作心跳检查粒度
        public int pingIntervalMs = 2000;   // 多久发一次 ping
        public int deadTimeoutMs = 8000;    // 多久没收到任何帧判假死
        public int backoffBaseMs = 500;     // 首次重连等待
        public int backoffMaxMs = 8000;     // 重连等待上限
        public int outboxCapacity = 1024;
    }

    public static final class Target {
        public final String host;
        public final int port;
        public final String token;
        public final String name;
        public Target(String host, int port, String token, String name) {
            this.host = host;
            this.port = port;
            this.token = token == null ? "" : token;
            this.name = name == null ? "ShareMouse" : name;
        }
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    private static final SecureRandom RND = new SecureRandom();

    private final Listener listener;
    private final Config cfg;
    private final BlockingQueue<byte[]> outbox;

    private volatile boolean want;          // 用户是否希望保持连接
    private volatile boolean joined;
    private volatile Target target;
    private volatile Socket socket;
    private volatile Thread mainThread;
    private volatile Thread writeThread;
    private volatile int failCount;
    private volatile long lastRecvNs;
    private volatile long lastPingNs;

    public PhoneClient(Listener listener) {
        this(listener, new Config());
    }

    public PhoneClient(Listener listener, Config cfg) {
        this.listener = listener;
        this.cfg = cfg;
        this.outbox = new ArrayBlockingQueue<byte[]>(cfg.outboxCapacity);
    }

    public boolean isConnected() {
        return joined;
    }

    public boolean isWant() {
        return want;
    }

    /** 从被控手机二维码网址里解析 host / port / token。失败返回 null。 */
    public static Target parseJoinUrl(String url) {
        if (url == null) return null;
        String s = url.trim();
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            // 允许直接粘贴 "192.168.1.5:24805/?t=ABC123"
            s = "http://" + s;
        }
        try {
            java.net.URI u = new java.net.URI(s);
            String host = u.getHost();
            if (host == null || host.length() == 0) return null;
            int port = u.getPort() > 0 ? u.getPort() : 24805;
            String token = "";
            String q = u.getQuery();               // t=ABC123
            if (q != null) {
                for (String kv : q.split("&")) {
                    int p = kv.indexOf('=');
                    if (p > 0 && kv.substring(0, p).equalsIgnoreCase("t")) {
                        token = java.net.URLDecoder.decode(
                                kv.substring(p + 1), "UTF-8").toUpperCase(Locale.US);
                    }
                }
            }
            return new Target(host, port, token, "ShareMouse");
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ 生命周期

    public void connect(Target t) {
        disconnect();
        this.target = t;
        this.want = true;
        this.failCount = 0;
        report("connecting", t.host + ":" + t.port);
        mainThread = new Thread(new Runnable() {
            public void run() { mainLoop(); }
        }, "PhoneClient-main");
        mainThread.setDaemon(true);
        mainThread.start();
        startWriter();
    }

    public void disconnect() {
        want = false;
        joined = false;
        Socket s = socket;
        socket = null;
        closeQuietly(s);
        Thread wt = writeThread;
        writeThread = null;
        if (wt != null) wt.interrupt();
        outbox.clear();
        Thread mt = mainThread;
        mainThread = null;
        if (mt != null && mt != Thread.currentThread()) mt.interrupt();
    }

    /**
     * 网络恢复 / App 回前台时调用：把退避清零，让主循环立刻重连，
     * 而不是干等当前那次退避（可能长达 8 秒）。
     */
    public void kick() {
        if (!want || joined) return;
        failCount = 0;
        Socket s = socket;
        if (s != null) closeQuietly(s);
    }

    private void mainLoop() {
        while (want) {
            Socket s = null;
            boolean fatal = false;
            try {
                Target t = target;
                report(failCount > 0 ? "reconnecting" : "connecting",
                        t.host + ":" + t.port);
                s = new Socket();
                s.connect(new InetSocketAddress(t.host, t.port), cfg.connectTimeoutMs);
                s.setTcpNoDelay(true);
                s.setSoTimeout(cfg.readTickMs);
                socket = s;
                handshake(s);

                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                // 新连接必须重新鉴权（服务端每条 socket 是全新 session）。
                sendJoin(t);
                lastRecvNs = System.nanoTime();
                lastPingNs = lastRecvNs;
                int idx = readLoop(s, in, t);
                // readLoop 正常返回只可能是服务端主动关 / fatal
                fatal = idx < 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable e) {
                if (want) report("disconnected", msg(e));
            } finally {
                joined = false;
                closeQuietly(s);
                if (socket == s) socket = null;
                if (want) notifyDead();          // 归零上层输入
            }
            if (!want) return;
            if (fatal) {
                report("error", "连接码不对或手柄位已满，已停止重连");
                want = false;
                return;
            }
            int delay = backoffDelay(failCount++);
            report("reconnecting", "第 " + failCount + " 次重连，" + delay + "ms 后");
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 指数退避：base, base*f, base*f^2 … 封顶。纯函数，便于单测。 */
    static int backoffDelay(int failCount) {
        Config c = new Config();
        return backoffDelay(failCount, c.backoffBaseMs, c.backoffMaxMs);
    }

    public static int backoffDelay(int failCount, int base, int max) {
        if (failCount <= 0) return base;
        long v = base;
        for (int i = 0; i < failCount; i++) {
            v = (long) (v * 1.7);
            if (v >= max) return max;
        }
        return (int) Math.max(base, Math.min(max, v));
    }

    private void startWriter() {
        // 常驻写泵：从 outbox 取帧交给 volatile currentOut（握手后注入本次连接的流）。
        // 手柄状态每帧 40Hz 也只入队，不阻塞 UI 线程。
        writeThread = new Thread(new Runnable() {
            public void run() {
                try {
                    while (want) {
                        byte[] frame = outbox.take();
                        OutputStream o = currentOut;
                        if (o == null) continue;
                        synchronized (writeLock) {
                            o.write(frame);
                            o.flush();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) {
                    // 写坏说明连接已废，读循环会兜底重连
                }
            }
        }, "PhoneClient-write");
        writeThread.setDaemon(true);
        writeThread.start();
    }

    private final Object writeLock = new Object();
    private volatile OutputStream currentOut;

    private void handshake(Socket s) throws IOException {
        byte[] key = new byte[16];
        RND.nextBytes(key);
        String b64key = b64(key);
        String req = "GET /ws HTTP/1.1\r\n"
                + "Host: " + target.host + ":" + target.port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + b64key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Origin: http://" + target.host + ":" + target.port + "\r\n"
                + "\r\n";
        OutputStream out = s.getOutputStream();
        out.write(req.getBytes("ISO-8859-1"));
        out.flush();
        // 读 HTTP 响应头直到 \r\n\r\n
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        int[] prev = {-1, -1, -1, -1};
        while (true) {
            int c = s.getInputStream().read();
            if (c < 0) throw new IOException("握手时连接关闭");
            hb.write(c);
            prev[0] = prev[1]; prev[1] = prev[2]; prev[2] = prev[3]; prev[3] = c;
            if (prev[0] == '\r' && prev[1] == '\n' && prev[2] == '\r' && prev[3] == '\n') break;
            if (hb.size() > 8192) throw new IOException("握手响应过大");
        }
        String head = new String(hb.toByteArray(), "ISO-8859-1");
        if (!head.startsWith("HTTP/1.1 101") && !head.startsWith("HTTP/1.0 101")) {
            throw new IOException("握手被拒绝：" + head.split("\r\n")[0]);
        }
        currentOut = new BufferedOutputStream(s.getOutputStream());
    }

    private void sendJoin(Target t) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "join").put("role", "controller")
                    .put("token", t.token).put("name", t.name);
        } catch (Exception ignored) { }
        sendText(o.toString());
    }

    /**
     * 读循环：soTimeout 驱动心跳与假死检测，收到任何帧都刷新 lastRecvNs。
     * 返回 -1 表示服务端发了致命错误（token 错 / 满员），应停止重连。
     */
    private int readLoop(Socket s, InputStream in, Target t)
            throws IOException, InterruptedException {
        joined = false;
        while (want) {
            long now = System.nanoTime();
            long sinceRecv = (now - lastRecvNs) / 1000000L;
            long sincePing = (now - lastPingNs) / 1000000L;

            if (joined && sincePing >= cfg.pingIntervalMs) {
                JSONObject p = new JSONObject();
                try { p.put("type", "ping").put("t", System.currentTimeMillis()); }
                catch (Exception ignored) { }
                sendText(p.toString());
                lastPingNs = now;
            }
            if (joined && sinceRecv >= cfg.deadTimeoutMs) {
                throw new IOException("心跳超时（" + sinceRecv + "ms 无响应）");
            }

            byte[] frame;
            try {
                frame = readFrame(in);
            } catch (SocketTimeoutException te) {
                continue;                 // 没数据不是掉线，下一轮再查心跳
            }
            if (frame == null) break;      // EOF
            lastRecvNs = System.nanoTime();

            String text = frameText(frame);
            if (text == null) continue;    // ping/pong/close 等非文本帧
            handleMessage(text);
            if (!joined && "error".equals(optType(text))) return -1;
        }
        return 0;
    }

    private void handleMessage(String text) {
        String type = optType(text);
        JSONObject o = null;
        try { o = new JSONObject(text); } catch (Exception e) { return; }
        if ("joined".equals(type)) {
            boolean first = !joined;
            joined = true;
            failCount = 0;
            int index = o.optInt("index", 0);
            String target = o.optString("target", "");
            report("online", "已连接 · " + index + " 号手柄" + (first ? "" : "（重连恢复）"));
            listener.onJoined(index, target);
        } else if ("pong".equals(type)) {
            long t = o.optLong("t", 0);
            int rtt = t > 0 ? (int) Math.max(0, System.currentTimeMillis() - t) : 0;
            listener.onPong(rtt);
        } else if ("error".equals(type)) {
            report("error", o.optString("message", "连接被拒绝"));
        } else if ("kicked".equals(type)) {
            report("error", o.optString("message", "已被移出"));
        }
    }

    private static String optType(String text) {
        try { return new JSONObject(text).optString("type", ""); }
        catch (Exception e) { return ""; }
    }

    // ------------------------------------------------------------ 发送接口

    /** 发一个原生指令对象（mm/m/w/vk/text 等）。未连接时静默丢弃。 */
    public void send(JSONObject obj) {
        if (obj == null) return;
        sendText(obj.toString());
    }

    /** 发手柄状态：{"type":"input","state":{"axes":..,"buttons":..}}。 */
    public void sendInput(JSONObject state) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "input").put("state", state)
                    .put("ts", System.currentTimeMillis());
        } catch (Exception ignored) { }
        sendText(o.toString());
    }

    private void sendText(String text) {
        if (!want) return;
        try {
            outbox.offer(encodeClientText(text));
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------ WebSocket 帧

    /** 客户端→服务端文本帧（必须掩码）。公开给单测。 */
    public static byte[] encodeClientText(String text) {
        byte[] payload = text.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x81);                                   // FIN + text
        int n = payload.length;
        if (n < 126) {
            o.write(0x80 | n);                           // MASK 位 = 1
        } else if (n < 65536) {
            o.write(0x80 | 126);
            o.write((n >> 8) & 0xff);
            o.write(n & 0xff);
        } else {
            o.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) o.write((int) (((long) n >> (8 * i)) & 0xff));
        }
        byte[] mask = new byte[4];
        RND.nextBytes(mask);
        for (int i = 0; i < 4; i++) o.write(mask[i] & 0xff);
        for (int i = 0; i < n; i++) o.write((payload[i] ^ mask[i & 3]) & 0xff);
        return o.toByteArray();
    }

    /** 从流读一帧，返回原始帧字节（含头）；EOF 返回 null。 */
    private static byte[] readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(b0);
        int b1 = in.read();
        if (b1 < 0) throw new IOException("帧头不完整");
        o.write(b1);
        long len = b1 & 0x7F;
        if (len == 126) {
            int hi = in.read(), lo = in.read();
            if (hi < 0 || lo < 0) throw new IOException("扩展长度不完整");
            o.write(hi); o.write(lo);
            len = ((hi & 0xff) << 8) | (lo & 0xff);
        } else if (len == 127) {
            long v = 0;
            for (int i = 0; i < 8; i++) {
                int c = in.read();
                if (c < 0) throw new IOException("扩展长度不完整");
                o.write(c);
                v = (v << 8) | (c & 0xff);
            }
            len = v;
        }
        if (len < 0 || len > 2_000_000) throw new IOException("帧过大");
        boolean masked = (b1 & 0x80) != 0;
        if (masked) {
            for (int i = 0; i < 4; i++) {
                int c = in.read();
                if (c < 0) throw new IOException("掩码不完整");
                o.write(c);
            }
        }
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < len) {
            int r = in.read(data, off, (int) len - off);
            if (r < 0) throw new IOException("负载不完整");
            o.write(data, off, r);
            off += r;
        }
        return o.toByteArray();
    }

    /**
     * 从服务端帧里取文本负载。服务端发帧不掩码；返回 null 表示 ping/pong/close。
     * 公开给单测。
     */
    public static String frameText(byte[] frame) {
        if (frame == null || frame.length < 2) return null;
        int op = frame[0] & 0x0F;
        if (op == 0x8 || op == 0x9 || op == 0xA) return null;
        int b1 = frame[1] & 0xff;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        int pos = 2;
        if (len == 126) {
            len = ((frame[pos] & 0xff) << 8) | (frame[pos + 1] & 0xff);
            pos += 2;
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | (frame[pos + i] & 0xff);
            pos += 8;
        }
        byte[] mask = null;
        if (masked) {
            mask = new byte[]{frame[pos], frame[pos + 1], frame[pos + 2], frame[pos + 3]};
            pos += 4;
        }
        byte[] data = Arrays.copyOfRange(frame, pos, pos + (int) len);
        if (mask != null) {
            for (int i = 0; i < data.length; i++) data[i] = (byte) (data[i] ^ mask[i & 3]);
        }
        return new String(data, java.nio.charset.Charset.forName("UTF-8"));
    }

    // ------------------------------------------------------------ 小工具

    private void report(String state, String detail) {
        if (listener != null) listener.onStatus(state, detail);
    }

    private void notifyDead() {
        if (listener != null) {
            try { listener.onDead(); } catch (Throwable ignored) { }
        }
    }

    private static String msg(Throwable e) {
        String m = e.getMessage();
        return (m == null || m.length() == 0) ? e.getClass().getSimpleName() : m;
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) { }
    }

    /** 与 HostServer.b64 相同的手写 base64（不依赖 android.util.Base64 / java.util.Base64）。 */
    private static String b64(byte[] src) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < src.length; i += 3) {
            int v = (src[i] & 0xff) << 16;
            if (i + 1 < src.length) v |= (src[i + 1] & 0xff) << 8;
            if (i + 2 < src.length) v |= (src[i + 2] & 0xff);
            s.append(B64.charAt((v >> 18) & 63)).append(B64.charAt((v >> 12) & 63));
            s.append(i + 1 < src.length ? B64.charAt((v >> 6) & 63) : '=');
            s.append(i + 2 < src.length ? B64.charAt(v & 63) : '=');
        }
        return s.toString();
    }
}
