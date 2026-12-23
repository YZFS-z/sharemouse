import com.sharemouse.pad.HostServer;
import com.sharemouse.pad.PhoneClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 桌面 JVM 端到端测试：真 HostServer + 真 PhoneClient。
 * 验证原生控制端最关键的"连接稳定"逻辑：握手鉴权、心跳 pong、原生指令透传、
 * 假死检测自动重连、鉴权重放、退避、URL 解析、WS 帧编解码。
 *
 * 运行：
 *   javac -cp json.jar -d /tmp/pct HostServer.java PhoneClient.java PhoneClientTest.java
 *   java  -cp json.jar:/tmp/pct PhoneClientTest
 */
public class PhoneClientTest {

    static int pass = 0, fail = 0;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }

    static final class FakeAssets implements HostServer.Assets {
        public InputStream open(String p) {
            return new ByteArrayInputStream("html".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    static final class Rec implements HostServer.Bridge {
        final List<JSONObject> natives = new CopyOnWriteArrayList<JSONObject>();
        final List<JSONObject> inputs = new CopyOnWriteArrayList<JSONObject>();
        final CopyOnWriteArrayList<Integer> joins = new CopyOnWriteArrayList<Integer>();
        final CopyOnWriteArrayList<Integer> leaves = new CopyOnWriteArrayList<Integer>();
        public void onJoin(int i, String a) { joins.add(i); }
        public void onLeave(int i) { leaves.add(i); }
        public void onInput(int i, JSONObject s) { inputs.add(s); }
        public void onNative(int i, JSONObject m) { natives.add(m); }
        public JSONObject info() { return new JSONObject(); }
        public JSONObject control(JSONObject c) { return new JSONObject(); }
    }

    static final class Ev {
        volatile String state;
        volatile String detail;
        volatile int joinedIndex;
        volatile String joinedTarget;
        volatile int pongs;
        volatile int deads;
        final CountDownLatch joinedLatch = new CountDownLatch(1);
        final CountDownLatch pongLatch = new CountDownLatch(1);
        final CountDownLatch deadLatch = new CountDownLatch(1);
    }

    static final class L implements PhoneClient.Listener {
        final Ev e = new Ev();
        public void onStatus(String s, String d) { e.state = s; e.detail = d; }
        public void onJoined(int i, String t) {
            e.joinedIndex = i; e.joinedTarget = t; e.joinedLatch.countDown();
        }
        public void onPong(int r) { e.pongs++; e.pongLatch.countDown(); }
        public void onDead() { e.deads++; e.deadLatch.countDown(); }
        public void onLog(String s) { }
    }

    static PhoneClient.Config fastCfg() {
        PhoneClient.Config c = new PhoneClient.Config();
        c.connectTimeoutMs = 1500;
        c.readTickMs = 100;
        c.pingIntervalMs = 300;
        c.deadTimeoutMs = 1500;
        c.backoffBaseMs = 120;
        c.backoffMaxMs = 400;
        return c;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== PhoneClientTest ==");

        // ---- A. 纯函数：退避
        check("退避 fail0=base", PhoneClient.backoffDelay(0, 500, 8000) == 500);
        check("退避递增", PhoneClient.backoffDelay(1, 500, 8000) > 500);
        check("退避封顶", PhoneClient.backoffDelay(50, 500, 8000) == 8000);

        // ---- B. URL 解析
        PhoneClient.Target t = PhoneClient.parseJoinUrl("http://192.168.1.5:24805/?t=ABC123");
        check("URL host", t != null && "192.168.1.5".equals(t.host));
        check("URL port", t != null && t.port == 24805);
        check("URL token", t != null && "ABC123".equals(t.token));
        PhoneClient.Target t2 = PhoneClient.parseJoinUrl("10.0.0.8/?t=a1b2c3");
        check("URL 缺省端口 24805", t2 != null && t2.port == 24805 && "A1B2C3".equals(t2.token));
        check("URL 非法返回 null", PhoneClient.parseJoinUrl("not a url !!!") == null);

        // ---- C. WS 帧编解码（客户端掩码帧 → 还原文本）
        byte[] enc = PhoneClient.encodeClientText("{\"type\":\"join\"}");
        check("掩码帧 MASK 位", (enc[1] & 0x80) != 0);
        // 手工解掩码还原
        int len = enc[1] & 0x7f;
        byte[] mask = {enc[2], enc[3], enc[4], enc[5]};
        byte[] payload = new byte[len];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (enc[6 + i] ^ mask[i & 3]);
        check("掩码帧文本还原", "{\"type\":\"join\"}".equals(new String(payload, "UTF-8")));
        byte[] srvFrame = new byte[]{(byte)0x81, 2, 'o', 'k'};
        check("服务端帧文本", "ok".equals(PhoneClient.frameText(srvFrame)));
        check("pong 帧返回 null", PhoneClient.frameText(new byte[]{(byte)0x8A, 0}) == null);

        // ---- D. 端到端：握手 + 鉴权 + joined
        Rec rec = new Rec();
        HostServer srv = new HostServer(new FakeAssets(), rec, null, 24846, "TEST01");
        srv.start();
        Thread.sleep(200);
        L l = new L();
        PhoneClient pc = new PhoneClient(l, fastCfg());
        pc.connect(new PhoneClient.Target("127.0.0.1", 24846, "TEST01", "T"));
        boolean joined = l.e.joinedLatch.await(4, TimeUnit.SECONDS);
        check("端到端握手鉴权 joined", joined && l.e.joinedIndex == 1);
        check("target=phone", "phone".equals(l.e.joinedTarget));
        check("状态 online", "online".equals(l.e.state));

        // ---- E. 心跳 pong
        boolean pong = l.e.pongLatch.await(3, TimeUnit.SECONDS);
        check("心跳收到 pong", pong && l.e.pongs > 0);

        // ---- F. 原生指令透传（mm/m/vk/text）
        JSONObject mm = new JSONObject(); mm.put("t", "mm").put("dx", 3).put("dy", -2);
        pc.send(mm);
        Thread.sleep(200);
        check("mm 透传到 onNative", !rec.natives.isEmpty() && "mm".equals(rec.natives.get(0).optString("t")));

        // ---- G. 手柄 input 透传
        JSONObject axes = new JSONObject(); axes.put("lx", 0.5).put("ly", 0);
        JSONObject buttons = new JSONObject(); buttons.put("a", 1);
        JSONObject state = new JSONObject(); state.put("axes", axes).put("buttons", buttons);
        pc.sendInput(state);
        Thread.sleep(200);
        boolean gotInput = false;
        for (JSONObject in : rec.inputs) {
            if (in.optJSONObject("axes") != null && in.optJSONObject("axes").optDouble("lx", 0) == 0.5) gotInput = true;
        }
        check("手柄 input 透传", gotInput);

        // ---- H. 假死检测：掐断服务端 socket，客户端应在 deadTimeout 后重连并重新 joined
        int joinsBefore = rec.joins.size();
        srv.stop();                                   // 断开 → 触发重连尝试
        Thread.sleep(150);
        srv = new HostServer(new FakeAssets(), rec, null, 24846, "TEST01");
        srv.start();                                  // 服务端回来
        // 重连后应重新 join + joined（新 Ev 计数）
        boolean rejoined = false;
        long deadline = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < deadline) {
            if (rec.joins.size() >= joinsBefore + 1) { rejoined = true; break; }
            Thread.sleep(100);
        }
        check("掉线自动重连 + 鉴权重放", rejoined);
        check("重连产生 dead 通知", l.e.deads > 0);

        pc.disconnect();
        srv.stop();
        System.out.println("\n结果：PASS " + pass + " / FAIL " + fail);
        if (fail > 0) System.exit(1);
    }
}
