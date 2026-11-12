import com.sharemouse.pad.RootSink;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 桌面 JVM 自测：验证真触屏 sendevent 注入生成的事件序列。
 *
 * 关键点（盖世游戏等手游里 ABXY 按键不识别的根因）：
 *   - 按下必须带 EV_KEY BTN_TOUCH(330)=1 与 BTN_TOOL_FINGER(325)=1，
 *     否则 Android InputReader 不生成 ACTION_DOWN，一次性点击游戏收不到。
 *   - 首次按下要带 ABS_MT_TOUCH_MAJOR(48) 非 0，别让 getSize() 为 0。
 *   - 抬起必须带 TRACKING_ID(57)=-1，且最后一个手指抬起时 BTN_TOUCH=0。
 *   - BTN_TOUCH 只在状态翻转时写，持续按住期间不能反复 0/1 抖动。
 *
 * 运行（Git Bash / Windows，classpath 分隔符用 ;）：
 *   javac -encoding UTF-8 -d ../build/jvmtest \
 *     stub/com/sharemouse/pad/HostInjector.java \
 *     ../java/com/sharemouse/pad/RootSink.java RootSinkEventTest.java
 *   java -cp ../build/jvmtest RootSinkEventTest
 */
public class RootSinkEventTest {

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

    /** 造一个「root 已就绪 + 已探测到 fts 真触屏」的 RootSink，输出接到字节流。 */
    static RootSink makeSink(ByteArrayOutputStream out) throws Exception {
        RootSink.Counter c = new RootSink.Counter() {
            public void onInject() { }
            public void onState(String s) { }
        };
        RootSink s = new RootSink(2400, 1080, c);   // 横屏：长边 x / 短边 y
        set(s, "ready", Boolean.TRUE);
        set(s, "hasTouchDev", Boolean.TRUE);
        set(s, "touchDev", "/dev/input/event4");
        set(s, "devMinX", 0); set(s, "devMaxX", 10799);
        set(s, "devMinY", 0); set(s, "devMaxY", 23999);
        set(s, "suIn", out);
        // 本测试检查的是「沿事件序列」本身，走文本 sendevent 便于逐条断言；
        // 真机上 execBatch 会把同一批事件编码成一帧二进制写入（另见心跳测试）。
        set(s, "binaryEdges", Boolean.FALSE);
        s.setMinPressMsForTest(0);   // 同步落地抬起沿，便于逐条断言
        return s;
    }

    static List<float[]> taps(float x, float y) {
        List<float[]> l = new ArrayList<float[]>();
        l.add(new float[]{x, y});
        return l;
    }

    static boolean has(String cmds, int type, int code, int value) {
        return cmds.contains("sendevent /dev/input/event4 " + type + " " + code + " " + value + "\n");
    }

    public static void main(String[] args) throws Exception {
        final String DEV = "/dev/input/event4";

        // ---- 1. 按下单个按钮：应该产生完整的 ACTION_DOWN 事件组 ----
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        RootSink s1 = makeSink(out1);
        s1.hold(taps(2000f, 700f), null, null);
        String c1 = out1.toString("UTF-8");
        System.out.println("[按下按钮生成的 sendevent 序列]\n" + c1);
        check("按下：写 BTN_TOUCH=1", has(c1, 1, 330, 1), c1);
        check("按下：写 BTN_TOOL_FINGER=1", has(c1, 1, 325, 1), c1);
        check("按下：写 ABS_MT_TOUCH_MAJOR 非 0", c1.contains(" " + DEV + " 3 48 120\n"), c1);
        check("按下：写 ABS_MT_TRACKING_ID 正 id", c1.contains(" " + DEV + " 3 57 1\n"), c1);
        check("按下：写 POSITION_X", c1.contains(" " + DEV + " 3 53 "), c1);
        check("按下：写 POSITION_Y", c1.contains(" " + DEV + " 3 54 "), c1);
        check("按下：以 SYN_REPORT 收尾", c1.contains(" " + DEV + " 0 0 0\n"), c1);
        check("按下：坐标交换轴正确（py→设备X）",
                c1.contains(" " + DEV + " 3 53 7006\n") || c1.contains(" " + DEV + " 3 53 7007\n"), c1);
        check("按下：坐标交换轴正确（px→设备Y）", c1.contains(" " + DEV + " 3 54 20008\n"), c1);

        // ---- 2. 持续按住（重复同一帧）：BTN_TOUCH 不能反复翻转 ----
        out1.reset();
        s1.hold(taps(2000f, 700f), null, null);
        String c2 = out1.toString("UTF-8");
        check("按住期间不再重复写 BTN_TOUCH", !c2.contains(" 1 330 "), c2);
        check("按住期间静止不下发多余坐标", !c2.contains(" 3 53 "), c2);

        // ---- 3. 松开：TRACKING_ID=-1 且 BTN_TOUCH=0 ----
        out1.reset();
        s1.hold(Collections.<float[]>emptyList(), null, null);
        String c3 = out1.toString("UTF-8");
        System.out.println("[松开按钮生成的 sendevent 序列]\n" + c3);
        check("松开：写 TRACKING_ID=-1", has(c3, 3, 57, -1), c3);
        check("松开：写 BTN_TOUCH=0", has(c3, 1, 330, 0), c3);
        check("松开：写 BTN_TOOL_FINGER=0", has(c3, 1, 325, 0), c3);

        // ---- 4. 摇杆 + 按钮并存：按下沿只在第一次写，全部抬起才归零 ----
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        RootSink s2 = makeSink(out2);
        float[] lj = new float[]{336f, 756f, 400f, 700f};   // 左摇杆偏移
        s2.hold(taps(2000f, 700f), lj, null);
        String d1 = out2.toString("UTF-8");
        check("摇杆+按钮：一次 BTN_TOUCH=1",
                count(d1, " 1 330 1\n") == 1, d1);
        check("摇杆+按钮：slot0 用于摇杆", d1.contains(" 3 47 0\n"), d1);
        check("摇杆+按钮：按钮从 slot2 起", d1.contains(" 3 47 2\n"), d1);
        out2.reset();
        s2.hold(Collections.<float[]>emptyList(), null, null);
        String d2 = out2.toString("UTF-8");
        check("全部抬起：BTN_TOUCH=0", has(d2, 1, 330, 0), d2);

        // ---- 5. tap() 点击也是完整的一按一抬 ----
        ByteArrayOutputStream out3 = new ByteArrayOutputStream();
        RootSink s3 = makeSink(out3);
        s3.tap(1200f, 540f, 0);
        Thread.sleep(140);
        String e = out3.toString("UTF-8");
        check("tap：按下带 BTN_TOUCH=1", has(e, 1, 330, 1), e);
        check("tap：抬起带 BTN_TOUCH=0", has(e, 1, 330, 0), e);
        check("tap：抬起带 TRACKING_ID=-1", has(e, 3, 57, -1), e);

        // ---- 6. reset() 归位所有触点 ----
        ByteArrayOutputStream out4 = new ByteArrayOutputStream();
        RootSink s4 = makeSink(out4);
        s4.hold(taps(2000f, 700f), lj, null);
        out4.reset();
        s4.reset();
        String f = out4.toString("UTF-8");
        check("reset：BTN_TOUCH=0", has(f, 1, 330, 0), f);
        check("reset：所有 down 的 slot 都 TRACKING_ID=-1", count(f, " 3 57 -1\n") >= 2, f);

        System.out.println("\n结果：" + pass + " 通过 / " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    static int count(String s, String needle) {
        int n = 0, i = 0;
        while ((i = s.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }
}
