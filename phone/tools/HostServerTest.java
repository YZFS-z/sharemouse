import com.sharemouse.pad.HostServer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 桌面 JVM 协议自测：不依赖任何 android.*，用真 HTTP / 真 WebSocket 验证
 * HostServer 的路由与 token 逻辑（这部分最容易写错，又没法在安卓真机外跑
 * 注入层）。注入层的数学（kk 移动 / 拖拽）靠编译 + 代码审查保证，UI 层
 * 在真机上验证。
 *
 * 运行：
 *   javac -cp json.jar -d /tmp/hst HostServer.java HostServerTest.java
 *   java  -cp json.jar:/tmp/hst HostServerTest
 */
public class HostServerTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  ok  " + name); }
        else { fail++; System.out.println("  FAIL " + name + (detail != null ? "  -- " + detail : "")); }
    }

    /** 记录所有回调，供断言。 */
    static final class Recorder implements HostServer.Bridge {
        final List<String> joins = new ArrayList<String>();
        final List<String> leaves = new ArrayList<String>();
        final List<JSONObject> inputs = new ArrayList<JSONObject>();
        final List<JSONObject> natives = new ArrayList<JSONObject>();

        public void onJoin(int i, String a) { joins.add(i + "@" + a); }
        public void onLeave(int i) { leaves.add(String.valueOf(i)); }
        public void onInput(int i, JSONObject s) { inputs.add(s); }
        public void onNative(int i, JSONObject m) { natives.add(m); }
        public JSONObject info() {
            try { return new JSONObject().put("ok", true); }
            catch (Exception e) { return new JSONObject(); }
        }
        public JSONObject control(JSONObject c) {
            try { return new JSONObject().put("ok", true); }
            catch (Exception e) { return new JSONObject(); }
        }
    }

    static final class FakeAssets implements HostServer.Assets {
        public InputStream open(String path) {
            String body = "<!doctype html><title>host</title>";
            return new java.io.ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    // ---------------------------------------------------------------- WS 客户端

    static final class Ws {
        final Socket sock;
        final InputStream in;
        final OutputStream out;
        Ws(String host, int port) throws Exception {
            sock = new Socket(host, port);
            sock.setSoTimeout(5000);
            in = new BufferedInputStream(sock.getInputStream());
            out = new BufferedOutputStream(sock.getOutputStream());
        }
        void handshake() throws Exception {
            String key = "dGhlIHNhbXBsZSBub25jZQ==";
            out.write(("GET /ws HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes("UTF-8"));
            out.flush();
            // 读到完整的 \r\n\r\n 结束握手响应
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            byte[] buf = new byte[1];
            boolean done = false;
            while (!done && h.size() < 4096) {
                int n = in.read(buf, 0, 1);
                if (n < 0) break;
                h.write(buf, 0, n);
                String s = h.toString("ISO-8859-1");
                if (s.contains("\r\n\r\n")) done = true;
            }
            String head = h.toString("ISO-8859-1");
            if (!head.startsWith("HTTP/1.1 101")) {
                throw new RuntimeException("handshake failed: " + head.split("\r\n")[0]);
            }
        }
        void send(JSONObject o) throws Exception {
            byte[] p = o.toString().getBytes("UTF-8");
            byte[] mask = { (byte) 0x12, (byte) 0x34, (byte) 0x56, (byte) 0x78 };
            out.write(0x81);
            int n = p.length;
            if (n < 126) out.write(0x80 | n);
            else if (n < 65536) { out.write(0x80 | 126); out.write((n >> 8) & 0xff); out.write(n & 0xff); }
            else { out.write(0x80 | 127); for (int i = 7; i >= 0; i--) out.write((int) ((((long) n) >> (8 * i)) & 0xff)); }
            out.write(mask);
            for (int i = 0; i < n; i++) out.write(p[i] ^ mask[i & 3]);
            out.flush();
        }
        /** 读取一帧文本（服务器来的不加掩码）。返回 null 表示连接已关闭 / 超时。 */
        String recv() {
            try {
                int b0 = in.read();
                if (b0 < 0) return null;
            int b1 = in.read();
            if (b1 < 0) return null;
            long len = b1 & 0x7f;
            if (len == 126) { len = ((in.read() & 0xff) << 8) | (in.read() & 0xff); }
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xff); }
            byte[] data = new byte[(int) len];
            int off = 0;
            while (off < len) { int r = in.read(data, off, (int) len - off); if (r < 0) return null; off += r; }
            return new String(data, "UTF-8");
            } catch (java.net.SocketTimeoutException e) {
                return null;
            } catch (Exception e) {
                return null;
            }
        }
        void close() { try { sock.close(); } catch (Exception ignored) { } }
    }

    public static void main(String[] args) throws Exception {
        Recorder rec = new Recorder();
        HostServer srv = new HostServer(new FakeAssets(), rec, null, 24845, "TEST01");
        srv.start();
        Thread.sleep(300);

        // 1. 正确 token 加入
        Ws c1 = new Ws("127.0.0.1", 24845);
        c1.handshake();
        c1.send(new JSONObject().put("type", "join").put("token", "TEST01").put("role", "controller"));
        JSONObject j1 = new JSONObject(c1.recv());
        check("join 返回 joined", j1.optString("type").equals("joined"), j1.toString());
        check("joined 带 target=phone", "phone".equals(j1.optString("target")), j1.toString());
        check("分配 1 号位", j1.optInt("index") == 1, j1.toString());
        check("join 回调记到 1 号", !rec.joins.isEmpty() && rec.joins.get(0).startsWith("1@"), rec.joins.toString());

        // 2. 手柄输入 → onInput
        c1.send(new JSONObject().put("type", "input").put("state",
                new JSONObject().put("axes", new JSONObject().put("lx", 0.5))
                        .put("buttons", new JSONObject().put("a", 1))));
        Thread.sleep(150);
        check("input 路由到 onInput", rec.inputs.size() == 1 && rec.inputs.get(0).optJSONObject("buttons") != null,
                rec.inputs.toString());

        // 3. 触控板原生消息 {"t":"mm"}（无 type）→ onNative
        c1.send(new JSONObject().put("t", "mm").put("dx", 10).put("dy", 5));
        Thread.sleep(120);
        check("mm 路由到 onNative", rec.natives.size() == 1
                && "mm".equals(rec.natives.get(0).optString("t")), rec.natives.toString());

        // 4. ping → pong
        c1.send(new JSONObject().put("type", "ping").put("t", 123L));
        JSONObject pong = new JSONObject(c1.recv());
        check("ping 收到 pong", "pong".equals(pong.optString("type")) && pong.optLong("t") == 123L, pong.toString());

        // 5. 错误 token → error + 关闭
        Ws bad = new Ws("127.0.0.1", 24845);
        bad.handshake();
        bad.send(new JSONObject().put("type", "join").put("token", "WRONG").put("role", "controller"));
        String err = bad.recv();
        boolean gotErr = err != null && "error".equals(new JSONObject(err).optString("type"));
        bad.close();
        check("错 token 被拒（error）", gotErr, String.valueOf(err));

        // 6. 满员（最多 4 台）
        Ws[] extras = new Ws[4];
        int okCount = 1; // c1 已占 1 号
        for (int i = 0; i < 4; i++) {
            Ws w = new Ws("127.0.0.1", 24845);
            w.handshake();
            w.send(new JSONObject().put("type", "join").put("token", "TEST01").put("role", "controller"));
            JSONObject r = new JSONObject(w.recv());
            if ("joined".equals(r.optString("type"))) okCount++;
            else if ("error".equals(r.optString("type"))) { w.close(); break; }
            extras[i] = w;
        }
        check("满员：4 之后被拒", okCount == 4, "okCount=" + okCount);
        for (Ws w : extras) if (w != null) w.close();

        // 7. c1 断开 → onLeave
        c1.close();
        Thread.sleep(200);
        check("断开触发 onLeave", rec.leaves.contains("1"), rec.leaves.toString());

        srv.stop();
        System.out.println("\nHostServerTest: " + pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
