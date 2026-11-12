import com.sharemouse.pad.RootSink;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 桌面 JVM 自测：验证「本地 60Hz 触摸心跳」的二进制帧格式与状态机。
 *
 * 背景：真触屏硬件即使手指不动也以 60~120Hz 持续上报 ABS_MT_POSITION + SYN_REPORT，
 * 游戏虚拟摇杆靠这股连续 ACTION_MOVE 流维持方向。旧实现稳态不发事件，游戏在两次
 * 网络帧之间收不到 MOVE 就当摇杆松手 → 人物一卡一卡。逐条 sendevent 实测 22ms/条，
 * 一帧 SLOT+X+Y+SYN 要 88ms(≈11Hz) 也跑不动心跳，故改用 printf 二进制 | dd bs=24
 * 一次写入整帧（实测 17ms/帧 ≈58Hz）。
 *
 * 运行：
 *   javac -encoding UTF-8 -d ../build/jvmtest \
 *     stub/com/sharemouse/pad/HostInjector.java \
 *     ../java/com/sharemouse/pad/RootSink.java RootSinkHeartbeatTest.java
 *   java -cp ../build/jvmtest RootSinkHeartbeatTest
 */
public class RootSinkHeartbeatTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + (detail != null ? "  -- " + detail : "")); }
    }

    static void set(Object o, String field, Object v) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, v);
    }

    static RootSink makeSink(ByteArrayOutputStream out) throws Exception {
        RootSink.Counter c = new RootSink.Counter() {
            public void onInject() { }
            public void onState(String s) { }
        };
        RootSink s = new RootSink(2400, 1080, c);
        set(s, "ready", Boolean.TRUE);
        set(s, "hasTouchDev", Boolean.TRUE);
        set(s, "touchDev", "/dev/input/event4");
        set(s, "devMinX", 0); set(s, "devMaxX", 10799);
        set(s, "devMinY", 0); set(s, "devMaxY", 23999);
        set(s, "suIn", out);
        // 沿事件序列的文本断言走旧文本路径；二进制沿帧另有专门用例。
        set(s, "binaryEdges", Boolean.FALSE);
        // 关闭被控端「最短按压延迟抬起」，让沿事件同步落地便于逐条断言；
        // 延迟行为另有专门用例。
        s.setMinPressMsForTest(0);
        return s;
    }

    static List<float[]> taps(float... xy) {
        List<float[]> l = new ArrayList<float[]>();
        for (int i = 0; i + 1 < xy.length; i += 2) l.add(new float[]{xy[i], xy[i + 1]});
        return l;
    }

    /** 从 printf '\NNN...' 中提取字节流。 */
    static byte[] decode(String cmd) {
        int a = cmd.indexOf("printf '");
        int b = cmd.indexOf("' | dd", a);
        if (a < 0 || b < 0) return new byte[0];
        String esc = cmd.substring(a + 8, b);
        byte[] out = new byte[esc.length() / 4];
        for (int i = 0; i < out.length; i++) {
            String g = esc.substring(i * 4, i * 4 + 4);
            if (g.charAt(0) != '\\') throw new IllegalStateException("bad escape: " + g);
            out[i] = (byte) Integer.parseInt(g.substring(1), 8);
        }
        return out;
    }

    static long le(byte[] b, int off, int n) {
        long v = 0;
        for (int i = 0; i < n; i++) v |= ((long) (b[off + i] & 0xff)) << (8 * i);
        return v;
    }

    /** 一条事件：{sec, usec, type, code, value} */
    static long[] event(byte[] b, int size, int idx) {
        int o = idx * size;
        int tw = (size == 16) ? 4 : 8;
        return new long[]{
                le(b, o, tw), le(b, o + tw, tw),
                le(b, o + 2 * tw, 2), le(b, o + 2 * tw + 2, 2),
                le(b, o + 2 * tw + 4, 4),
        };
    }

    public static void main(String[] args) throws Exception {
        long NOW = 1794413057654L;   // 固定的当前时间，便于断言

        // ---- 1. 按下左摇杆 → 只有「沿」产生文本命令 ----
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RootSink s = makeSink(out);
        float[] lj = new float[]{336f, 756f, 400f, 700f};
        s.hold(Collections.<float[]>emptyList(), lj, null);
        String down = out.toString("UTF-8");
        check("按下沿：写 sendevent 完整按下帧", down.contains("sendevent /dev/input/event4 3 57 "), down);
        check("按下沿：写 BTN_TOUCH=1", down.contains(" 1 330 1\n"), down);
        check("按下沿：只占 slot0", down.contains(" 3 47 0\n"), down);

        // ---- 2. 摇杆坐标变化：稳态不写文本命令（交给本地心跳）----
        out.reset();
        float[] lj2 = new float[]{336f, 756f, 200f, 700f};   // 推得更左
        s.hold(Collections.<float[]>emptyList(), lj2, null);
        String steady = out.toString("UTF-8");
        check("稳态坐标变化不写 sendevent（避免 22ms/条 积压）", steady.isEmpty(),
                "实际输出：" + steady);
        check("稳态不重复翻转 BTN_TOUCH", !steady.contains(" 1 330 "), steady);

        // ---- 3. 心跳帧：命令形态 + 24 字节结构 ----
        String cmd = s.heartbeatCommandForTest(NOW);
        check("心跳用 printf|dd 二进制写入", cmd.startsWith("printf '") &&
                cmd.contains("| dd of=/dev/input/event4 bs=24 count=4"), cmd);
        check("二进制失败有回退标记", cmd.contains("|| echo SMHOST_BIN_FAIL_9527"), cmd);
        check("心跳帧带 ACK 背压标记", cmd.contains("; echo SMHOST_HB_ACK_9527"), cmd);
        byte[] raw = decode(cmd);
        check("帧字节数 = 4 事件 x 24B", raw.length == 96, "len=" + raw.length);

        long[] e0 = event(raw, 24, 0), e1 = event(raw, 24, 1);
        long[] e2 = event(raw, 24, 2), e3 = event(raw, 24, 3);
        check("事件0 = ABS_MT_SLOT 0", e0[2] == 3 && e0[3] == 47 && e0[4] == 0, "e0=" + e0[2] + "/" + e0[3] + "/" + e0[4]);
        check("事件1 = POSITION_X", e1[2] == 3 && e1[3] == 53, "e1=" + e1[2] + "/" + e1[3]);
        check("事件2 = POSITION_Y", e2[2] == 3 && e2[3] == 54, "e2=" + e2[2] + "/" + e2[3]);
        check("事件3 = SYN_REPORT", e3[2] == 0 && e3[3] == 0 && e3[4] == 0, "e3=" + e3[2] + "/" + e3[3]);
        check("时间戳是当前秒（不是 1970）", e0[0] == NOW / 1000, "sec=" + e0[0]);
        check("微秒部分正确", e0[1] == (NOW % 1000) * 1000, "usec=" + e0[1]);
        check("同帧内所有事件时间一致", e1[0] == e0[0] && e2[0] == e0[0] && e3[0] == e0[0], "");

        // ---- 4. 坐标真的跟着网络帧更新（横屏交换轴：屏幕 x → 设备 Y）----
        int y1 = (int) e2[4];                 // 推到 200 时的设备 Y
        s.hold(Collections.<float[]>emptyList(), lj, null);   // 推回 400
        String cmd2 = s.heartbeatCommandForTest(NOW + 16);
        byte[] raw2a = decode(cmd2);
        int x2 = (int) event(raw2a, 24, 1)[4];
        int y2 = (int) event(raw2a, 24, 2)[4];
        check("摇杆移动在心跳帧里体现（位置会变）", y1 != y2, "y1=" + y1 + " y2=" + y2);

        // ---- 5. 连续两帧都在，且带 ±1 噪声（避免被当成重复事件丢弃）----
        String cmd3 = s.heartbeatCommandForTest(NOW + 32);
        int x3 = (int) event(decode(cmd3), 24, 1)[4];
        check("连续心跳帧持续产出", !cmd3.isEmpty(), "");
        check("坐标带 1 单位手指噪声", Math.abs(x3 - x2) == 1, "x2=" + x2 + " x3=" + x3);

        // ---- 6. 心跳只重发摇杆：左右摇杆 + 两个按钮，帧里仍只有 2 个 slot ----
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        RootSink s2 = makeSink(out2);
        s2.hold(taps(2000f, 700f, 2100f, 800f), lj, new float[]{2064f, 756f, 2100f, 800f});
        String multi = s2.heartbeatCommandForTest(NOW);
        check("含 2 个按钮时心跳仍只有 2 摇杆 = 7 事件",
                multi.contains("bs=24 count=7"), multi);
        byte[] raw2 = decode(multi);
        check("心跳帧字节数 = 7 x 24", raw2.length == 168, "len=" + raw2.length);
        long[] last = event(raw2, 24, 6);
        check("多触点帧以 SYN_REPORT 收尾", last[2] == 0 && last[3] == 0, "");
        boolean onlySticks = true;
        for (int i = 0; i < 7; i++) {
            long[] e = event(raw2, 24, i);
            if (e[2] == 3 && e[3] == 47 && e[4] >= 2) onlySticks = false;
        }
        check("心跳帧不含按钮槽位（按钮期间不产生 ACTION_MOVE）", onlySticks, multi);

        // 只按按钮、不推摇杆时，心跳必须完全静默
        ByteArrayOutputStream outBtn = new ByteArrayOutputStream();
        RootSink sBtn = makeSink(outBtn);
        sBtn.hold(taps(2000f, 700f), null, null);
        check("只按按钮时心跳静默（点击不夹 MOVE）",
                sBtn.heartbeatCommandForTest(NOW).isEmpty(), "");

        // ---- 7. 全部松开后心跳静默（不制造假触摸）----
        out2.reset();
        s2.hold(Collections.<float[]>emptyList(), null, null);
        String up = out2.toString("UTF-8");
        check("松开沿写 TRACKING_ID=-1", up.contains(" 3 57 -1\n"), up);
        check("松开沿写 BTN_TOUCH=0", up.contains(" 1 330 0\n"), up);
        check("全松开后心跳静默", s2.heartbeatCommandForTest(NOW).isEmpty(), "");

        // ---- 8. 32 位内核：16 字节结构 ----
        s2.setEventSize(16);
        s2.hold(Collections.<float[]>emptyList(), lj, null);
        String cmd16 = s2.heartbeatCommandForTest(NOW);
        check("32 位内核 bs=16", cmd16.contains("bs=16 count=4"), cmd16);
        byte[] raw16 = decode(cmd16);
        check("32 位帧字节数 = 4 x 16", raw16.length == 64, "len=" + raw16.length);
        long[] v16 = event(raw16, 16, 1);
        check("32 位结构 type/code 正确", v16[2] == 3 && v16[3] == 53, "");

        // ---- 9. ACK 背压：上一帧没落地就别再往 su shell 排队 ----
        java.lang.reflect.Method hb = RootSink.class.getDeclaredMethod("heartbeat");
        hb.setAccessible(true);
        out.reset();
        set(s, "hbAckPending", Boolean.TRUE);
        set(s, "hbSentAt", Long.valueOf(System.currentTimeMillis()));
        hb.invoke(s);
        check("ACK 未到时跳过本轮心跳（不排队）", out.size() == 0, "size=" + out.size());

        out.reset();
        set(s, "hbAckPending", Boolean.FALSE);
        hb.invoke(s);
        check("ACK 到达后恢复发帧", out.size() > 0, "size=" + out.size());

        out.reset();
        set(s, "hbAckPending", Boolean.TRUE);
        set(s, "hbSentAt", Long.valueOf(System.currentTimeMillis() - 1000));
        hb.invoke(s);
        check("ACK 丢失超时后自动恢复（不永久停摆）", out.size() > 0, "size=" + out.size());

        // ---- 10. 真机路径：按钮/摇杆沿事件也是一整帧二进制写入 ----
        ByteArrayOutputStream out4 = new ByteArrayOutputStream();
        RootSink s4 = makeSink(out4);
        set(s4, "binaryEdges", Boolean.TRUE);
        s4.hold(Collections.<float[]>emptyList(), lj, null);
        String edgeCmd = out4.toString("UTF-8");
        check("沿事件用 printf|dd 整帧写入（不再逐条 sendevent）",
                edgeCmd.startsWith("printf '") && edgeCmd.contains("| dd of=/dev/input/event4 bs=24"),
                edgeCmd);
        check("沿帧不带心跳 ACK（不干扰背压）",
                !edgeCmd.contains("SMHOST_HB_ACK_9527"), edgeCmd);
        byte[] edgeRaw = decode(edgeCmd);
        check("沿帧是整数条 24B 事件", edgeRaw.length > 0 && edgeRaw.length % 24 == 0,
                "len=" + edgeRaw.length);
        int cnt = edgeRaw.length / 24;
        long[] firstE = event(edgeRaw, 24, 0);
        long[] lastE = event(edgeRaw, 24, cnt - 1);
        check("沿帧首事件 = ABS_MT_SLOT 0", firstE[2] == 3 && firstE[3] == 47, "");
        check("沿帧末事件 = SYN_REPORT", lastE[2] == 0 && lastE[3] == 0, "");
        boolean hasTrack = false, hasBtnTouch = false;
        for (int i = 0; i < cnt; i++) {
            long[] e = event(edgeRaw, 24, i);
            if (e[2] == 3 && e[3] == 57 && e[4] > 0) hasTrack = true;
            if (e[2] == 1 && e[3] == 330 && e[4] == 1) hasBtnTouch = true;
        }
        check("沿帧含 TRACKING_ID（游戏才认 ACTION_DOWN）", hasTrack, "");
        check("沿帧含 BTN_TOUCH=1", hasBtnTouch, "");

        // ---- 11. 被控端本地最短按压：控制端时序再快也保证一次完整点击 ----
        ByteArrayOutputStream out5 = new ByteArrayOutputStream();
        RootSink s5 = makeSink(out5);
        s5.setMinPressMsForTest(60);
        s5.hold(taps(2000f, 700f), null, null);
        out5.reset();
        s5.hold(Collections.<float[]>emptyList(), null, null);   // 立刻抬起
        String tooSoon = out5.toString("UTF-8");
        check("过早抬起被本地延迟（不立刻写 TRACKING_ID=-1）",
                !tooSoon.contains(" 3 57 -1\n"), tooSoon);
        Thread.sleep(120);
        String lateUp = out5.toString("UTF-8");
        check("最短按压到点后本地落地抬起", lateUp.contains(" 3 57 -1\n"), lateUp);
        check("延迟抬起帧补上 BTN_TOUCH=0", lateUp.contains(" 1 330 0\n"), lateUp);

        // ---- 12. 连按：旧抬起与新按下分属两帧，不被合并成一次长按 ----
        ByteArrayOutputStream out6 = new ByteArrayOutputStream();
        RootSink s6 = makeSink(out6);
        s6.setMinPressMsForTest(60);
        s6.hold(taps(2000f, 700f), null, null);
        out6.reset();
        s6.hold(Collections.<float[]>emptyList(), null, null);   // 过早抬起 → 延迟
        s6.hold(taps(2000f, 700f), null, null);                  // 立刻再按
        String dbl = out6.toString("UTF-8");
        check("连按：先落地旧抬起", dbl.contains(" 3 57 -1\n"), dbl);
        check("连按：再造全新 ACTION_DOWN（新 TRACKING_ID）",
                dbl.contains(" 3 57 2\n"), dbl);
        int synCount = dbl.split("sendevent /dev/input/event4 0 0 0\n", -1).length - 1;
        check("连按：抬起与按下各自 SYN_REPORT（2 帧）", synCount == 2,
                "syn=" + synCount + " cmd=" + dbl);
        Thread.sleep(120);
        String after = out6.toString("UTF-8");
        check("连按：在途定时器不会误抬新手指",
                after.split(" 3 57 -1\n", -1).length - 1 == 1, after);

        System.out.println("\n结果：" + pass + " 通过 / " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
