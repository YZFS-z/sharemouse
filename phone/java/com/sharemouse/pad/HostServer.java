package com.sharemouse.pad;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 被控端内置的 HTTP + WebSocket 服务 —— 手机控制手机。
 *
 * 被控手机装上 APK、点「被控模式」，这里就在 24805 上同时提供两样东西：
 *   1. 控制端页面（webpad_web 那套全屏手柄 / 触控板 PWA），另一台手机
 *      浏览器扫码打开即可，**不用装任何 App**；
 *   2. 被控端控制面板 host.html（只允许 127.0.0.1 访问），WebView 里画
 *      二维码、显示在线手柄、切换注入方式、编辑坐标映射。
 *
 * 协议与电脑端 webpad.py 完全一致（join/token → joined → input / ping），
 * 所以控制端前端一行都不用改：谁提供页面，就连谁的 WebSocket。joined 里
 * 多带一个 target:"phone"，前端据此把「电脑在线」文案换成「手机在线」。
 *
 * 刻意不 import 任何 android.* —— 这样本文件能原样在桌面 JVM 上跑，
 * phone/tools/desktop_test.py 用真 HTTP / 真 WebSocket 验证协议。
 * 资源读取、注入动作、状态查询全部走下面的接口，由 HostEngine 实现。
 */
public final class HostServer {

    public static final int DEFAULT_PORT = 24805;
    public static final int MAX_PADS = 4;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String[] COLORS = {
            "#4DA3FF", "#FF7A59", "#57D38C", "#C58AFF"
    };

    /** 静态资源：path 是相对 host/ 目录的路径，例如 "controller.html"。 */
    public interface Assets {
        InputStream open(String path) throws IOException;
    }

    /** 注入层与控制面板状态的挂钩，Android 侧由 HostEngine 实现。 */
    public interface Bridge {
        void onJoin(int index, String addr);
        void onLeave(int index);
        void onInput(int index, JSONObject state);
        /** 触控板 / 键盘视图发来的 ShareMouse 原生指令（{"t": ...}）。 */
        void onNative(int index, JSONObject msg);
        /** GET /api/info 的完整状态。 */
        JSONObject info();
        /** POST /api/control 的一条命令，返回结果（至少带 ok）。 */
        JSONObject control(JSONObject cmd);
    }

    public interface Logger {
        void log(String msg);
    }

    private final int port;
    private final String token;
    private final Assets assets;
    private final Bridge bridge;
    private final Logger logger;
    private final Map<Integer, Conn> clients = new ConcurrentHashMap<Integer, Conn>();
    private final Object lock = new Object();

    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running;

    public HostServer(Assets assets, Bridge bridge, Logger logger) {
        this(assets, bridge, logger, DEFAULT_PORT, null);
    }

    public HostServer(Assets assets, Bridge bridge, Logger logger,
                      int port, String token) {
        this.assets = assets;
        this.bridge = bridge;
        this.logger = logger != null ? logger : new Logger() {
            public void log(String s) { }
        };
        this.port = port > 0 ? port : DEFAULT_PORT;
        this.token = (token != null && token.length() > 0)
                ? token.toUpperCase(Locale.US) : randomToken();
    }

    public String token() { return token; }
    public int port() { return port; }
    public boolean isRunning() { return running; }

    public String joinUrl() { return "http://" + lanIP() + ":" + port + "/?t=" + token; }

    /** 6 位大写十六进制连接码，扫码 URL 里带着它；持久化由上层负责。 */
    public static String randomToken() {
        byte[] b = new byte[3];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.US, "%02X", x & 0xff));
        return s.toString();
    }

    /** 局域网 IPv4：优先常见的 192.168 / 10. / 172.16~31 私网段。 */
    public static String lanIP() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ns = NetworkInterface.getNetworkInterfaces();
            while (ns != null && ns.hasMoreElements()) {
                NetworkInterface n = ns.nextElement();
                if (!n.isUp() || n.isLoopback() || n.isVirtual()) continue;
                Enumeration<InetAddress> as = n.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null) continue;
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")) return ip;
                    if (ip.startsWith("172.")) {
                        try {
                            int second = Integer.parseInt(ip.split("\\.")[1]);
                            if (second >= 16 && second <= 31) return ip;
                        } catch (Exception ignored) { }
                    }
                    if (fallback == null) fallback = ip;
                }
            }
        } catch (SocketException ignored) { }
        return fallback != null ? fallback : "127.0.0.1";
    }

    // ------------------------------------------------------------ 生命周期

    public synchronized void start() throws IOException {
        if (running) return;
        server = new ServerSocket(port, 32, InetAddress.getByName("0.0.0.0"));
        running = true;
        acceptThread = new Thread(new Runnable() {
            public void run() { acceptLoop(); }
        }, "HostServer-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        logger.log("被控服务已启动：" + joinUrl());
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        server = null;
        for (Conn c : clients.values()) c.close();
        clients.clear();
        acceptThread = null;
        logger.log("被控服务已停止");
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                Thread t = new Thread(new Conn(s), "HostServer-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) logger.log("接受连接出错：" + e);
                break;
            }
        }
    }

    /** 分配最小空手柄位；满了返回 0。 */
    private int claim(Conn c) {
        synchronized (lock) {
            for (int i = 1; i <= MAX_PADS; i++) {
                if (!clients.containsKey(i)) {
                    c.index = i;
                    clients.put(i, c);
                    return i;
                }
            }
        }
        return 0;
    }

    private void release(Conn c) {
        if (c.index == 0) return;
        synchronized (lock) {
            if (clients.get(c.index) == c) clients.remove(c.index);
        }
        bridge.onLeave(c.index);
        c.index = 0;
    }

    // ------------------------------------------------------------ 单条连接

    private final class Conn implements Runnable {
        final Socket sock;
        final String addr;
        InputStream in;
        OutputStream out;
        volatile boolean open = true;
        int index;

        Conn(Socket s) {
            this.sock = s;
            InetAddress a = s.getInetAddress();
            this.addr = a != null ? a.getHostAddress() : "?";
        }

        public void run() {
            try {
                in = new BufferedInputStream(sock.getInputStream());
                out = new BufferedOutputStream(sock.getOutputStream());
                String line = readLine();
                if (line == null) return;
                java.util.Map<String, String> hdr = new java.util.HashMap<String, String>();
                String h;
                while ((h = readLine()) != null && h.length() > 0) {
                    int p = h.indexOf(':');
                    if (p > 0) {
                        hdr.put(h.substring(0, p).trim().toLowerCase(Locale.US),
                                h.substring(p + 1).trim());
                    }
                }
                String[] parts = line.split(" ");
                if (parts.length < 2) return;
                String method = parts[0];
                String rawPath = parts[1];
                String upgrade = hdr.get("upgrade");
                if (upgrade != null
                        && upgrade.toLowerCase(Locale.US).contains("websocket")
                        && rawPath.startsWith("/ws")) {
                    handshake(hdr.get("sec-websocket-key"));
                    wsLoop();
                    return;
                }
                int q = rawPath.indexOf('?');
                String path = q >= 0 ? rawPath.substring(0, q) : rawPath;
                try { path = URLDecoder.decode(path, "UTF-8"); }
                catch (Exception ignored) { }
                handleHttp(method, path, readBody(hdr));
            } catch (Exception ignored) {
            } finally {
                open = false;
                release(this);
                try { sock.close(); } catch (IOException ignored) { }
            }
        }

        private String readBody(Map<String, String> hdr) throws IOException {
            int len = 0;
            try { len = Integer.parseInt(hdr.get("content-length")); }
            catch (Exception ignored) { }
            if (len <= 0 || len > 256 * 1024) return "";
            byte[] b = new byte[len];
            readFully(b, len);
            return new String(b, "UTF-8");
        }

        private void handleHttp(String method, String path, String body) throws IOException {
            // 控制面板 / API 只允许本机 WebView：局域网里别人不能改注入开关、
            // 也不能读到连接码（控制端页面本身不受限，靠 URL 里的 token）。
            boolean localOnly = path.startsWith("/api/")
                    || path.equals("/host.html") || path.equals("/host")
                    || path.startsWith("/js/host");
            if (localOnly && !isLoopback()) {
                writeBytes(403, "text/plain; charset=utf-8",
                        "Forbidden".getBytes("UTF-8"));
                return;
            }
            if (path.startsWith("/api/")) {
                JSONObject r;
                if (path.equals("/api/info")) {
                    r = bridge.info();
                } else if (path.equals("/api/control") && "POST".equals(method)) {
                    try {
                        r = bridge.control(new JSONObject(body.length() > 0 ? body : "{}"));
                    } catch (Exception e) {
                        r = new JSONObject();
                        try { r.put("ok", false).put("error", "bad json"); }
                        catch (Exception ignored) { }
                    }
                } else {
                    r = new JSONObject();
                    try { r.put("ok", false).put("error", "not found"); }
                    catch (Exception ignored) { }
                }
                writeBytes(200, "application/json; charset=utf-8",
                        r.toString().getBytes("UTF-8"));
                return;
            }
            serveStatic(path);
        }

        private boolean isLoopback() {
            InetAddress a = sock.getInetAddress();
            return a != null && (a.isLoopbackAddress() || "127.0.0.1".equals(a.getHostAddress()));
        }

        private void serveStatic(String path) throws IOException {
            String p = path;
            if (p.equals("/") || p.equals("/host") || p.equals("/host.html")) {
                p = p.equals("/") ? "controller.html" : "host.html";
            }
            p = p.startsWith("/") ? p.substring(1) : p;
            if (p.contains("..") || p.contains("\\") || p.startsWith(".")) {
                writeBytes(404, "text/plain; charset=utf-8",
                        "Not Found".getBytes("UTF-8"));
                return;
            }
            InputStream is = null;
            try {
                is = assets.open(p);
            } catch (IOException e) {
                if (!p.equals("controller.html")) {
                    try { is = assets.open("controller.html"); p = "controller.html"; }
                    catch (IOException ignored) { }
                }
            }
            if (is == null) {
                writeBytes(404, "text/plain; charset=utf-8",
                        "Not Found".getBytes("UTF-8"));
                return;
            }
            byte[] data = readAll(is);
            try { is.close(); } catch (IOException ignored) { }
            writeBytes(200, mime(p), data);
        }

        // ---- WebSocket

        private void handshake(String key) throws Exception {
            if (key == null) key = "";
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest((key + WS_GUID).getBytes("UTF-8"));
            String head = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + b64(digest) + "\r\n\r\n";
            out.write(head.getBytes("ISO-8859-1"));
            out.flush();
        }

        private void wsLoop() throws Exception {
            ByteArrayOutputStream frag = new ByteArrayOutputStream();
            int fragOp = 0;
            while (open && running) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    int hi = in.read(), lo = in.read();
                    if (hi < 0 || lo < 0) break;
                    len = ((hi & 0xff) << 8) | (lo & 0xff);
                } else if (len == 127) {
                    long v = 0;
                    for (int i = 0; i < 8; i++) {
                        int c = in.read();
                        if (c < 0) return;
                        v = (v << 8) | (c & 0xff);
                    }
                    len = v;
                }
                if (len < 0 || len > 2_000_000) break;
                byte[] mask = new byte[4];
                if (masked) readFully(mask, 4);
                byte[] data = new byte[(int) len];
                readFully(data, (int) len);
                if (masked) {
                    for (int i = 0; i < data.length; i++) {
                        data[i] = (byte) (data[i] ^ mask[i & 3]);
                    }
                }
                if (op == 0x8) break;                       // close
                if (op == 0x9) { sendFrame(0xA, data); continue; }  // ping → pong
                if (op == 0xA) continue;
                if (op == 0x1 || op == 0x0) {
                    if (op == 0x1) fragOp = 0x1;
                    frag.write(data);
                    if (fin) {
                        if (fragOp == 0x1) {
                            onText(new String(frag.toByteArray(), "UTF-8"));
                        }
                        frag.reset();
                        fragOp = 0;
                    }
                }
            }
        }

        private void onText(String text) {
            JSONObject msg;
            try { msg = new JSONObject(text); }
            catch (Exception e) { return; }

            // 触控板 / 键盘视图的原生指令：{"t": ...} 且不带 type。
            // MobiPad 的 ping 也带 t（时间戳），所以必须同时排除 type。
            if (!msg.has("type") && msg.has("t")) {
                if (index != 0) bridge.onNative(index, msg);
                return;
            }
            String type = msg.optString("type", "");
            if ("join".equals(type)) {
                if (index != 0) return;
                if (!token.equalsIgnoreCase(msg.optString("token", ""))) {
                    send(error("连接码不对或已失效，请重新扫被控手机上的二维码"));
                    open = false;
                    return;
                }
                int got = claim(this);
                if (got == 0) {
                    send(error("手柄位已满（最多 " + MAX_PADS + " 台）"));
                    open = false;
                    return;
                }
                bridge.onJoin(got, addr);
                JSONObject j = new JSONObject();
                try {
                    j.put("type", "joined").put("index", got)
                            .put("room", "SM").put("name", "手柄 " + got)
                            .put("color", COLORS[(got - 1) % COLORS.length])
                            .put("hostOnline", true).put("target", "phone");
                } catch (Exception ignored) { }
                send(j);
                logger.log("网页手柄已连接：" + addr + "（" + got + " 号）");
                return;
            }
            if (index == 0) return;
            if ("ping".equals(type)) {
                JSONObject p = new JSONObject();
                try { p.put("type", "pong").put("t", msg.optLong("t", 0L)); }
                catch (Exception ignored) { }
                send(p);
            } else if ("input".equals(type)) {
                bridge.onInput(index, msg.optJSONObject("state"));
            } else if ("rename".equals(type)) {
                JSONObject r = new JSONObject();
                try { r.put("type", "renamed").put("name", msg.optString("name", "")); }
                catch (Exception ignored) { }
                send(r);
            }
        }

        private JSONObject error(String message) {
            JSONObject o = new JSONObject();
            try { o.put("type", "error").put("message", message); }
            catch (Exception ignored) { }
            return o;
        }

        synchronized void send(JSONObject o) {
            if (!open) return;
            try { sendFrame(0x1, o.toString().getBytes("UTF-8")); }
            catch (IOException e) { open = false; }
        }

        private synchronized void sendFrame(int op, byte[] data) throws IOException {
            if (!open) return;
            out.write(0x80 | op);
            int n = data.length;
            if (n < 126) {
                out.write(n);
            } else if (n < 65536) {
                out.write(126);
                out.write((n >> 8) & 0xff);
                out.write(n & 0xff);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) (((long) n >> (8 * i)) & 0xff));
                }
            }
            if (n > 0) out.write(data);
            out.flush();
        }

        void close() {
            open = false;
            try { sock.close(); } catch (IOException ignored) { }
        }

        private void readFully(byte[] b, int n) throws IOException {
            int off = 0;
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r < 0) throw new EOFException();
                off += r;
            }
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c = -1;
            while ((c = in.read()) >= 0) {
                if (c == '\n') break;
                if (c != '\r') b.write(c);
                if (b.size() > 8192) break;
            }
            if (c < 0 && b.size() == 0) return null;
            return new String(b.toByteArray(), "ISO-8859-1");
        }

        private void writeBytes(int code, String type, byte[] body) throws IOException {
            String status = code == 200 ? "OK" : (code == 404 ? "Not Found" : "Forbidden");
            String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                    + "Content-Type: " + type + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes("ISO-8859-1"));
            out.write(body);
            out.flush();
        }
    }

    // ------------------------------------------------------------ 小工具

    private static String mime(String p) {
        String s = p.toLowerCase(Locale.US);
        if (s.endsWith(".html")) return "text/html; charset=utf-8";
        if (s.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (s.endsWith(".css")) return "text/css; charset=utf-8";
        if (s.endsWith(".json") || s.endsWith(".webmanifest")) {
            return "application/json; charset=utf-8";
        }
        if (s.endsWith(".png")) return "image/png";
        if (s.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) o.write(buf, 0, n);
        return o.toByteArray();
    }

    /** 不依赖 android.util.Base64 / java.util.Base64（后者 API 26 才有）。 */
    private static String b64(byte[] src) {
        final String tab = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < src.length; i += 3) {
            int v = (src[i] & 0xff) << 16;
            if (i + 1 < src.length) v |= (src[i + 1] & 0xff) << 8;
            if (i + 2 < src.length) v |= (src[i + 2] & 0xff);
            s.append(tab.charAt((v >> 18) & 63)).append(tab.charAt((v >> 12) & 63));
            s.append(i + 1 < src.length ? tab.charAt((v >> 6) & 63) : '=');
            s.append(i + 2 < src.length ? tab.charAt(v & 63) : '=');
        }
        return s.toString();
    }

    /** 给控制面板用的在线列表（也在 /api/info 里由 HostEngine 调）。 */
    public JSONArray peers() {
        JSONArray a = new JSONArray();
        synchronized (lock) {
            for (int i = 1; i <= MAX_PADS; i++) {
                Conn c = clients.get(i);
                if (c == null) continue;
                try {
                    a.put(new JSONObject().put("i", i).put("addr", c.addr));
                } catch (Exception ignored) { }
            }
        }
        return a;
    }
}
