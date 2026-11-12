package com.sharemouse.pad;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * root 注入后端：常驻 su shell。
 *
 * 两种注入策略，自动选：
 *   1) 真触屏(ABS_MT)：探测到真实触摸设备节点（/dev/input/eventN）后，把每个触点
 *      用多点协议写成「真手指」事件。事件带设备自己的 deviceId + SOURCE_TOUCHSCREEN，
 *      游戏引擎当成真实触摸（input 命令是合成事件 deviceId=0，游戏会直接丢弃）。
 *   2) input 命令(兜底)：探测不到真触屏设备时退回旧逻辑，保证普通界面仍可用。
 *
 * 连贯性关键（本轮修复）：
 *   真实触屏硬件即使手指不动，也会以 60~120Hz 持续上报 ABS_MT_POSITION + SYN_REPORT，
 *   游戏的虚拟摇杆靠这股连续 ACTION_MOVE 流维持方向。旧实现「坐标不变就不下发」，
 *   事件流完全由控制端网络帧驱动（静止时 100ms 一帧保活 ≈10Hz），游戏在两次事件
 *   之间收不到 MOVE，就会把摇杆当成松手 → 人物走走停停。
 *   现在改为：按下/抬起沿才走 sendevent 文本命令（低频），按住期间由本地心跳线程
 *   按 ~60Hz 持续重发完整坐标帧；网络帧只更新目标坐标，与网络延迟/抖动解耦。
 *
 *   另外逐条 sendevent 实测约 22ms/条（每条都要 fork+open+close），一帧
 *   SLOT+X+Y+SYN 要 88ms ≈11Hz，根本跑不动心跳。所以心跳帧改用
 *   「printf 二进制 struct input_event | dd bs=24」一次写入整帧（实测 17ms/帧 ≈58Hz），
 *   printf 是 shell 内建、dd 只 fork 一次，且 bs 强制按事件大小对齐写入。
 *
 *   心跳每帧末尾带一个 echo ACK，收到回显才发下一帧（背压）。固定 16ms 盲目
 *   写 stdin 时，只要游戏把 CPU 占满、dd 偶尔慢于 16ms，命令就会在管道里越排
 *   越多，输入延迟持续累积 —— 手感反而比低频时更「迟钝」。有了 ACK，帧率会
 *   自动贴合设备当时能跑的速度，最坏也只是降帧，不会积累延迟。
 */
public class RootSink implements HostInjector.Sink {

    public interface Counter {
        void onInject();
        void onState(String s);
    }

    private final int W, H;
    private final Counter counter;
    private final Set<String> lastTaps = new HashSet<String>();
    private volatile boolean ready;
    private volatile String msg = "未检测";
    private volatile float[] lastStick;
    private long lastStickAt;
    private Process su;
    private OutputStream suIn;
    // 按键专用 shell：与 60Hz 触摸心跳隔离，ABXY 不会被心跳命令流排队拖慢。
    private Process keySu;
    private OutputStream keyIn;
    /** 沿事件也走二进制整帧；桌面 JVM 回归可关掉以检查文本事件序列。 */
    private volatile boolean binaryEdges = true;

    // ---- 真触屏注入（游戏兼容）----
    private volatile String touchDev;
    private volatile int devMinX = 0, devMaxX = 0, devMinY = 0, devMaxY = 0;
    private volatile boolean hasTouchDev = false;
    // 横屏下面板坐标 = 短边(X) / 长边(Y)，与屏幕显示是「交换轴」关系；
    // 个别机型某一轴方向相反，可用这两个开关校准（默认不反转）。
    private volatile boolean invX = false, invY = false;

    // 多点槽位状态：每个手指占一个 slot，持续按住、心跳重发 → 连贯
    private static final int MAX_SLOT = 10; // 设备 max slot = 9
    private final boolean[] curDown = new boolean[MAX_SLOT];
    private final int[] curX = new int[MAX_SLOT];
    private final int[] curY = new int[MAX_SLOT];
    private final Map<String, Integer> tapSlots = new HashMap<String, Integer>();
    private int trackSeq = 1;
    private final Object tl = new Object();

    // 按钮最短按压：控制端虽然做了 90ms，但网络抖动 / 浏览器后台节流 / 用户
    // 极快连点仍可能让被控端在 20ms 内收到 DOWN+UP，游戏一帧都采样不到。
    // 这里在被控端本地兜底，保证 ACTION_DOWN 至少存活 MIN_PRESS_MS。
    private static final int MIN_PRESS_MS = 48;
    private int minPressMs = MIN_PRESS_MS;
    private final long[] btnDownAt = new long[MAX_SLOT];
    private final int[] btnGen = new int[MAX_SLOT];
    private final boolean[] pendingUp = new boolean[MAX_SLOT];
    /** 桌面 JVM 回归里关掉延迟，保持沿事件序列可逐条断言。 */
    public void setMinPressMsForTest(int ms) { minPressMs = ms; }

    // ---- 高频触摸心跳 ----
    /** 真触屏报告率 60~120Hz，这里按 ~60Hz 重发；回退模式自动降频。 */
    private static final int FRAME_MS = 16;
    private static final int FRAME_MS_FALLBACK = 90;
    /** 64 位内核 struct input_event = timeval(16)+type(2)+code(2)+value(4) = 24B；32 位为 16B。 */
    private volatile int eventSize = 24;
    private volatile boolean binMode = true;
    private volatile boolean hbRunning;
    private Thread hbThread;
    private int jitter;

    // 背压：每帧写完等 shell 回显 ACK 才发下一帧。游戏 CPU 满载让 dd 变慢时
    // 帧率自动下降，绝不让命令在 su shell 的 stdin 里无限排队（那样输入延迟
    // 会随时间线性累积，表现就是「越玩越不跟手」）。超时兜底防 ACK 丢失卡死。
    private static final String HB_ACK = "SMHOST_HB_ACK_9527";
    private static final int ACK_TIMEOUT_MS = 200;
    private volatile boolean hbAckPending;
    private volatile long hbSentAt;

    // 标准多点触摸必须带 EV_KEY BTN_TOUCH：InputReader 靠它判定「手指按下」
    // 并生成 ACTION_DOWN。只写 ABS_MT_TRACKING_ID/POSITION 时，壳能收到 MOVE，
    // 但游戏里的一次性点击（ABXY 等）没有 ACTION_DOWN，就完全不识别。
    // 本机 fts 声明支持 0x14a(330 BTN_TOUCH) / 0x145(325 BTN_TOOL_FINGER)，
    // 以及 0x30(48 ABS_MT_TOUCH_MAJOR, 0..10800)。
    private static final int EV_KEY = 1;
    private static final int BTN_TOUCH = 330;
    private static final int BTN_TOOL_FINGER = 325;
    private static final int ABS_MT_TOUCH_MAJOR = 48;
    private static final int TOUCH_MAJOR = 120;   // 非零接触面积，别让 getSize() 为 0
    private boolean btnTouchDown = false;

    public RootSink(int w, int h, Counter counter) {
        this.W = w;
        this.H = h;
        this.counter = counter;
    }

    @Override public boolean ready() { return ready && suIn != null; }
    @Override public String name() {
        return hasTouchDev ? "root · 真触屏注入(60Hz心跳)" : "root · input 命令";
    }

    public String message() { return msg; }
    public boolean touchMode() { return hasTouchDev; }
    public String touchDevName() { return hasTouchDev ? touchDev : ""; }
    public void setInvert(boolean ix, boolean iy) { invX = ix; invY = iy; }
    /** 32 位内核的 struct input_event 是 16 字节（timeval 用 32 位 long）。 */
    public void setEventSize(int bytes) { eventSize = (bytes == 16) ? 16 : 24; }
    public int eventSize() { return eventSize; }
    public boolean binaryMode() { return binMode; }
    public void setBinaryEdges(boolean on) { binaryEdges = on; }

    /** 后台调用：su 授权弹窗可能要等十几秒，绝不能卡 UI 线程。 */
    public synchronized void probe() {
        closeShell();
        hbAckPending = false;
        hbSentAt = 0;
        ready = false;
        msg = "正在请求 root 授权…";
        counter.onState(msg);
        Process p = null;
        try {
            p = Runtime.getRuntime().exec("su");
            final Process fp = p;
            final OutputStream os = p.getOutputStream();
            final InputStream is = p.getInputStream();
            final BufferedReader reader =
                    new BufferedReader(new InputStreamReader(is, "UTF-8"));
            final StringBuilder first = new StringBuilder();
            Thread drain = new Thread(new Runnable() {
                public void run() {
                    try {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            // dd 不可用时二进制帧会失败，自动退回文本 sendevent 心跳
                            if (line.contains("SMHOST_BIN_FAIL_9527")) binMode = false;
                            if (line.contains(HB_ACK)) hbAckPending = false;
                            synchronized (first) {
                                if (first.length() < 512) first.append(line).append('\n');
                            }
                        }
                    } catch (Exception ignored) { }
                }
            }, "SMHost-su-drain");
            drain.setDaemon(true);
            drain.start();
            os.write("echo SMHOST_ROOT_OK_9527\n".getBytes("UTF-8"));
            os.flush();
            long deadline = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < deadline) {
                synchronized (first) {
                    if (first.toString().contains("SMHOST_ROOT_OK_9527")) break;
                }
                Thread.sleep(120);
            }
            synchronized (first) {
                if (!first.toString().contains("SMHOST_ROOT_OK_9527")) {
                    msg = "未获得 root（请在 su / Magisk 弹窗中允许）";
                    counter.onState(msg);
                    try { fp.destroy(); } catch (Throwable ignored) { }
                    return;
                }
            }
            su = fp;
            suIn = os;
            ready = true;
            openKeyShell();
            msg = "root 已就绪";
            counter.onState(msg);
            // root 到手后探测真触屏设备；失败不影响旧逻辑兜底
            detectTouchDevice();
            if (hasTouchDev) {
                startHeartbeat();
                msg = "root 已就绪（真触屏 " + touchDev + "）";
                counter.onState(msg);
            }
        } catch (Exception e) {
            msg = "root 不可用：" + e.getClass().getSimpleName();
            counter.onState(msg);
            if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
        }
    }

    /** 按键专用常驻 su shell：ABXY 不必排在 60Hz 心跳命令后面等执行。 */
    private void openKeyShell() {
        try {
            Process p = Runtime.getRuntime().exec("su");
            final InputStream is = p.getInputStream();
            Thread d = new Thread(new Runnable() {
                public void run() {
                    try { while (is.read() >= 0) { } } catch (Exception ignored) { }
                }
            }, "SMHost-key-drain");
            d.setDaemon(true);
            d.start();
            OutputStream os = p.getOutputStream();
            os.write("echo SMHOST_KEY_OK_9527\n".getBytes("UTF-8"));
            os.flush();
            keySu = p;
            keyIn = os;
        } catch (Exception e) {
            keySu = null;
            keyIn = null;
        }
    }

    /** 解析 getevent -p，找到带 ABS_MT_POSITION_X(0035) 的真实触摸屏节点。 */
    private void detectTouchDevice() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "getevent -p"});
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            String node = null;
            boolean cand = false;
            int mx0 = 0, mx1 = 0, my0 = 0, my1 = 0;
            boolean hx = false, hy = false;
            Pattern dev = Pattern.compile("add device \\d+: (\\S+)");
            Pattern mm = Pattern.compile("min (-?\\d+), max (-?\\d+)");
            while ((line = r.readLine()) != null) {
                Matcher m = dev.matcher(line);
                if (m.find()) {
                    if (cand && hx && hy) {
                        touchDev = node; devMinX = mx0; devMaxX = mx1;
                        devMinY = my0; devMaxY = my1; hasTouchDev = true;
                        break;
                    }
                    node = m.group(1);
                    cand = true; hx = false; hy = false;
                    continue;
                }
                if (line.contains("0035")) {
                    Matcher mm2 = mm.matcher(line);
                    if (mm2.find()) { mx0 = Integer.parseInt(mm2.group(1));
                        mx1 = Integer.parseInt(mm2.group(2)); hx = true; }
                } else if (line.contains("0036")) {
                    Matcher mm2 = mm.matcher(line);
                    if (mm2.find()) { my0 = Integer.parseInt(mm2.group(1));
                        my1 = Integer.parseInt(mm2.group(2)); hy = true; }
                }
            }
            r.close();
            try { p.waitFor(); } catch (Exception ignored) { }
            // 触屏是列表里最后一个设备时，没有下一个 add device 触发收尾，这里补一次
            if (cand && hx && hy && !hasTouchDev) {
                touchDev = node; devMinX = mx0; devMaxX = mx1;
                devMinY = my0; devMaxY = my1; hasTouchDev = true;
            }
        } catch (Exception e) {
            hasTouchDev = false;
        }
    }

    // -------------------------------------------------- 坐标：屏幕像素 → 设备
    // HostInjector 的像素空间固定为 长边=x(0..W-1) / 短边=y(0..H-1)；
    // 设备面板坐标固定为 短边=X(0..devMaxX) / 长边=Y(0..devMaxY)。两者交换轴。
    private int[] toDev(float px, float py) {
        float sxv = invX ? (H - 1 - py) : py;
        float syv = invY ? (W - 1 - px) : px;
        int dx, dy;
        if (hasTouchDev) {
            dx = Math.round((sxv / (H - 1)) * (devMaxX - devMinX) + devMinX);
            dy = Math.round((syv / (W - 1)) * (devMaxY - devMinY) + devMinY);
        } else {
            dx = Math.round(px); dy = Math.round(py);
        }
        return new int[]{dx, dy};
    }

    // -------------------------------------------------- 文本事件（按下/抬起沿）
    private void ae(StringBuilder b, int t, int c, int v) {
        b.append("sendevent ").append(touchDev).append(' ').append(t)
                .append(' ').append(c).append(' ').append(v).append('\n');
    }

    /** 每批次 SYN_REPORT 前同步 BTN_TOUCH：有任一触点按下→1，全部抬起→0。 */
    private void syncBtnTouch(StringBuilder b) {
        boolean anyDown = false;
        for (int s = 0; s < MAX_SLOT; s++) if (curDown[s]) { anyDown = true; break; }
        if (anyDown != btnTouchDown) {
            ae(b, EV_KEY, BTN_TOUCH, anyDown ? 1 : 0);
            ae(b, EV_KEY, BTN_TOOL_FINGER, anyDown ? 1 : 0);
            btnTouchDown = anyDown;
        }
    }

    private void applyUp(StringBuilder b, int slot) {
        if (curDown[slot]) {
            ae(b, 3, 47, slot);
            ae(b, 3, 57, -1);
            curDown[slot] = false;
        }
    }

    /** 一次性点击 / 拖拽用：写下按下帧并占住 slot。 */
    private void applyDown(StringBuilder b, int slot, float px, float py) {
        int[] d = toDev(px, py);
        if (!curDown[slot] || curX[slot] != d[0] || curY[slot] != d[1]) {
            ae(b, 3, 47, slot);                       // ABS_MT_SLOT
            if (!curDown[slot]) {
                ae(b, 3, 57, trackSeq++);             // ABS_MT_TRACKING_ID
                ae(b, 3, ABS_MT_TOUCH_MAJOR, TOUCH_MAJOR);
            }
            ae(b, 3, 53, d[0]);                       // ABS_MT_POSITION_X
            ae(b, 3, 54, d[1]);                       // ABS_MT_POSITION_Y
            curDown[slot] = true; curX[slot] = d[0]; curY[slot] = d[1];
        }
    }

    private int allocSlot() {
        for (int s = 2; s < MAX_SLOT; s++) if (!curDown[s]) return s;
        return -1;
    }

    /** hold 内一次性分配多个按钮槽位：used 防止同批次重复选中同一个 slot。 */
    private int allocSlot(boolean[] used) {
        for (int s = 2; s < MAX_SLOT; s++) if (!used[s] && !curDown[s]) return s;
        return -1;
    }

    /** 所有文本批次统一走这里：先同步 BTN_TOUCH，再发 SYN_REPORT。 */
    private void appendSyn(StringBuilder b) {
        syncBtnTouch(b);
        b.append("sendevent ").append(touchDev).append(" 0 0 0\n"); // SYN_REPORT
    }

    private void execBatch(StringBuilder b) {
        if (!ready() || suIn == null || b.length() == 0) return;
        String cmd = b.toString();
        // 旧实现逐条 sendevent：每条都要 fork+open+close，一整批按下沿实测
        // ~45ms，游戏还没采样到 ACTION_DOWN，抬起沿就排到了，按钮就像丢按。
        // 现在把同一批事件编码成一整帧写进去（~10ms），且与心跳同构，
        // 不会在文本/二进制两种写者之间交错。
        if (hasTouchDev && binMode && binaryEdges) {
            int[][] ev = parseSendEvents(b);
            if (ev != null) {
                long now = System.currentTimeMillis();
                cmd = frameCommand(now / 1000, (now % 1000) * 1000, ev, false);
            }
        }
        try {
            suIn.write(cmd.getBytes("UTF-8"));
            suIn.flush();
            counter.onInject();
        } catch (Exception e) {
            ready = false;
            msg = "root shell 已断开，请重新检测";
            counter.onState(msg);
            closeShell();
        }
    }

    // -------------------------------------------------- 二进制帧（心跳专用）
    private static void appendLE(StringBuilder s, long v, int bytes) {
        for (int i = 0; i < bytes; i++) {
            int b = (int) ((v >>> (8 * i)) & 0xff);
            s.append('\\').append((char) ('0' + ((b >> 6) & 7)))
                    .append((char) ('0' + ((b >> 3) & 7)))
                    .append((char) ('0' + (b & 7)));
        }
    }

    /** 一条 struct input_event，编码成 shell printf 的 \NNN 转义（纯 ASCII，安全过管道）。 */
    private void appendEvent(StringBuilder s, long sec, long usec,
                             int type, int code, int value) {
        int tw = (eventSize == 16) ? 4 : 8;   // timeval 的 long 宽度
        appendLE(s, sec, tw);
        appendLE(s, usec, tw);
        appendLE(s, type & 0xffff, 2);
        appendLE(s, code & 0xffff, 2);
        appendLE(s, value & 0xffffffffL, 4);
    }

    /**
     * 一整帧一次 printf | dd 写入；失败时回显标记让 drain 线程关掉二进制模式。
     * ack=true 用于心跳（背压）；沿事件用 false，避免清掉心跳的在途标志。
     */
    private String frameCommand(long sec, long usec, int[][] ev, boolean ack) {
        StringBuilder esc = new StringBuilder();
        for (int[] e : ev) appendEvent(esc, sec, usec, e[0], e[1], e[2]);
        String cmd = "printf '" + esc + "' | dd of=" + touchDev + " bs=" + eventSize
                + " count=" + ev.length + " 2>/dev/null || echo SMHOST_BIN_FAIL_9527;";
        return ack ? cmd + " echo " + HB_ACK + "\n" : cmd + "\n";
    }

    /** 把一批文本 sendevent 命令还原成事件表：沿事件构造逻辑保持不变，只换落盘方式。 */
    private int[][] parseSendEvents(StringBuilder b) {
        String[] lines = b.toString().split("\n");
        int[][] ev = new int[lines.length][];
        int n = 0;
        for (String line : lines) {
            String[] p = line.trim().split("\\s+");
            if (p.length < 5 || !"sendevent".equals(p[0])) continue;
            try {
                ev[n++] = new int[]{Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                        Integer.parseInt(p[4])};
            } catch (NumberFormatException e) { return null; }
        }
        return n == 0 ? null : java.util.Arrays.copyOf(ev, n);
    }

    /**
     * 生成本帧事件表（供心跳与单元测试共用）：只重发摇杆槽位 0/1 的
     * SLOT+X+Y，末尾 SYN_REPORT。
     *
     * 按钮槽位 2..9 绝不能进心跳：真手指按住不动时驱动也持续上报坐标，
     * 但那是「摇杆需要靠 ACTION_MOVE 流维持方向」才必须模拟的。按钮一旦
     * 被每帧重发（还带 ±1 抖动），InputReader 就会在按钮按下期间不断生成
     * ACTION_MOVE，游戏 / 云游戏壳把这次「按下后手指在微动」判定成拖拽、
     * 取消 pressed，或干脆忽略这次点击 —— 真机 dumpsys input 的 RecentQueue
     * 实测 DOWN 之后夹着 4~5 个 MOVE 才到 UP，这正是「按好几次才反应一次」。
     * 按钮只需要干净的 ACTION_DOWN ... ACTION_UP，保持槽位按下即可。
     */
    int[][] heartbeatEvents() {
        int n = 0;
        for (int s = 0; s < 2; s++) if (curDown[s]) n++;
        if (n == 0) return null;          // 只按按钮时心跳完全静默
        // 真手指的坐标本来就有 1~2 个设备单位的噪声；交替 ±1 也避免系统把
        // 「坐标完全相同的帧」当成重复事件过滤掉。
        jitter ^= 1;
        int[][] ev = new int[n * 3 + 1][];
        int k = 0;
        for (int s = 0; s < 2; s++) {
            if (!curDown[s]) continue;
            ev[k++] = new int[]{3, 47, s};
            ev[k++] = new int[]{3, 53, curX[s] + jitter};
            ev[k++] = new int[]{3, 54, curY[s] + (1 - jitter)};
        }
        ev[k] = new int[]{0, 0, 0};
        return ev;
    }

    /** 供单元测试检查命令文本，不实际写 shell。 */
    public String heartbeatCommandForTest(long nowMs) {
        int[][] ev = heartbeatEvents();
        if (ev == null) return "";
        return frameCommand(nowMs / 1000, (nowMs % 1000) * 1000, ev, true);
    }

    private void heartbeat() {
        synchronized (tl) {
            if (!ready() || suIn == null || touchDev == null) return;
            int[][] ev = heartbeatEvents();
            if (ev == null) return;                 // 全松开：不发事件，别制造假触摸
            long now = System.currentTimeMillis();
            if (hbAckPending) {
                // 上一帧还没落地：本轮直接跳过，而不是再往管道里塞一条命令
                if (now - hbSentAt < ACK_TIMEOUT_MS) return;
                hbAckPending = false;               // 超时兜底：ACK 丢了也别永久停摆
            }
            String cmd;
            if (binMode) {
                cmd = frameCommand(now / 1000, (now % 1000) * 1000, ev, true);
            } else {
                // 回退：设备不支持 printf|dd 时用文本 sendevent，频率自动降到 ~10Hz
                StringBuilder b = new StringBuilder();
                for (int[] e : ev) ae(b, e[0], e[1], e[2]);
                b.append("echo ").append(HB_ACK).append('\n');
                cmd = b.toString();
            }
            try {
                suIn.write(cmd.getBytes("UTF-8"));
                suIn.flush();
                hbAckPending = true;
                hbSentAt = now;
                counter.onInject();
            } catch (Exception e) {
                ready = false;
                msg = "root shell 已断开，请重新检测";
                counter.onState(msg);
                closeShell();
            }
        }
    }

    private void startHeartbeat() {
        stopHeartbeat();
        hbRunning = true;
        hbThread = new Thread(new Runnable() {
            public void run() {
                while (hbRunning) {
                    try { Thread.sleep(binMode ? FRAME_MS : FRAME_MS_FALLBACK); }
                    catch (InterruptedException e) { break; }
                    if (!hbRunning) break;
                    heartbeat();
                }
            }
        }, "SMHost-touch-hb");
        hbThread.setDaemon(true);
        hbThread.start();
    }

    private void stopHeartbeat() {
        hbRunning = false;
        Thread t = hbThread;
        hbThread = null;
        if (t != null) t.interrupt();
    }

    // -------------------------------------------------- Sink 实现
    @Override public synchronized void hold(List<float[]> taps, float[] lj, float[] rj) {
        if (!ready()) return;
        if (!hasTouchDev) { legacyHold(taps, lj, rj); return; }
        synchronized (tl) {
            // 1) 合成目标触点表：slot 0/1 给左右摇杆，2..9 给按钮
            boolean[] want = new boolean[MAX_SLOT];
            int[] wx = new int[MAX_SLOT], wy = new int[MAX_SLOT];
            if (lj != null) {
                int[] d = toDev(lj[2], lj[3]);
                want[0] = true; wx[0] = d[0]; wy[0] = d[1];
            }
            if (rj != null) {
                int[] d = toDev(rj[2], rj[3]);
                want[1] = true; wx[1] = d[0]; wy[1] = d[1];
            }
            Set<String> now = new HashSet<String>();
            for (float[] p : taps) {
                String key = Math.round(p[0]) + "," + Math.round(p[1]);
                now.add(key);
                Integer slot = tapSlots.get(key);
                if (slot == null) {
                    slot = allocSlot(want);
                    if (slot < 0) continue;
                    tapSlots.put(key, slot);
                }
                want[slot] = true;                 // 先占住，防止同批次重复分配
                int[] d = toDev(p[0], p[1]);
                wx[slot] = d[0]; wy[slot] = d[1];
            }
            // 2) 只在「按下 / 抬起沿」发事件（低频）；摇杆坐标变化只更新状态，
            //    由本地心跳按 60Hz 带出去。按钮槽位不进心跳，保持干净的点击。
            //    抬起与按下必须分属两帧、各自 SYN_REPORT：同一帧里先写
            //    TRACKING_ID=-1 再写新 id，InputReader 可能只保留最终状态，
            //    连按的第二下就被吞了。
            long nowMs = System.currentTimeMillis();
            StringBuilder downs = new StringBuilder();
            StringBuilder ups = new StringBuilder();
            for (int s = 0; s < MAX_SLOT; s++) {
                // 上一次点击的抬起还压在最短按压定时器里、这次又按下了：
                // 立刻把旧抬起落地，再造全新的 ACTION_DOWN，别把两次点击
                // 合并成一次长按。
                if (want[s] && curDown[s] && pendingUp[s]) {
                    ae(ups, 3, 47, s);
                    ae(ups, 3, 57, -1);
                    curDown[s] = false;
                    btnGen[s]++;
                    pendingUp[s] = false;
                }
                if (want[s] && !curDown[s]) {
                    ae(downs, 3, 47, s);
                    ae(downs, 3, 57, trackSeq++);
                    ae(downs, 3, ABS_MT_TOUCH_MAJOR, TOUCH_MAJOR);
                    ae(downs, 3, 53, wx[s]);
                    ae(downs, 3, 54, wy[s]);
                    curDown[s] = true;
                    if (s >= 2) { btnDownAt[s] = nowMs; btnGen[s]++; }
                } else if (!want[s] && curDown[s]) {
                    long held = nowMs - btnDownAt[s];
                    if (s >= 2 && minPressMs > 0 && held < minPressMs) {
                        if (!pendingUp[s]) scheduleBtnUp(s, btnGen[s], minPressMs - held);
                        continue;               // 保持按下，稍后由本地定时器落地抬起
                    }
                    ae(ups, 3, 47, s);
                    ae(ups, 3, 57, -1);
                    curDown[s] = false;
                    if (s >= 2) btnGen[s]++;    // 让在途的延迟抬起失效
                }
                if (want[s]) { curX[s] = wx[s]; curY[s] = wy[s]; }
            }
            if (ups.length() > 0) { appendSyn(ups); execBatch(ups); }
            if (downs.length() > 0) { appendSyn(downs); execBatch(downs); }

            // 3) 抬起还压在最短按压定时器里的槽位必须保留坐标映射：同坐标连按
            //    才能复用同一 slot，进而「先落地旧抬起、再造新 ACTION_DOWN」。
            //    否则第二次按下会被 allocSlot 分到另一个槽位，变成两根手指。
            Iterator<Map.Entry<String, Integer>> it = tapSlots.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Integer> e = it.next();
                int slot = e.getValue();
                if (!now.contains(e.getKey()) && slot >= 0 && slot < MAX_SLOT
                        && !pendingUp[slot]) it.remove();
            }
        }
    }

    /**
     * 按钮抬起沿的本地最短按压定时器。用 gen 版本号保证：延迟期间若该槽位
     * 又被按下、或已被 reset 清掉，这次抬起就不再落地（避免误抬新手指）。
     */
    private void scheduleBtnUp(final int slot, final int gen, final long delayMs) {
        pendingUp[slot] = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(Math.max(1, delayMs)); } catch (Exception ignored) { }
                synchronized (tl) {
                    if (!pendingUp[slot] || btnGen[slot] != gen || !curDown[slot]) return;
                    pendingUp[slot] = false;
                    StringBuilder u = new StringBuilder();
                    ae(u, 3, 47, slot);
                    ae(u, 3, 57, -1);
                    curDown[slot] = false;
                    btnGen[slot]++;
                    Iterator<Map.Entry<String, Integer>> ti = tapSlots.entrySet().iterator();
                    while (ti.hasNext()) if (ti.next().getValue() == slot) ti.remove();
                    appendSyn(u);
                    execBatch(u);
                }
            }
        }, "SMHost-btn-press-" + slot);
        t.setDaemon(true);
        t.start();
    }

    @Override public synchronized void key(int code) {
        if (code <= 0) return;
        // 主 su shell 被 60Hz 心跳占满时，input keyevent 要排在几十条心跳
        // 命令后面（实测峰值 167ms），游戏里点 ABXY 就像丢按。走独立 shell。
        if (keyIn != null) {
            try {
                keyIn.write(("input keyevent " + code + "\n").getBytes("UTF-8"));
                keyIn.flush();
                counter.onInject();
                return;
            } catch (Exception e) {
                keyIn = null;
            }
        }
        exec("input keyevent " + code);       // 兜底回主 shell
    }

    @Override public synchronized void tap(float x, float y, long durationMs) {
        if (!ready()) return;
        if (!hasTouchDev) { legacyTap(x, y, durationMs); return; }
        synchronized (tl) {
            int slot = allocSlot();
            if (slot < 0) { legacyTap(x, y, durationMs); return; }
            StringBuilder b = new StringBuilder();
            applyDown(b, slot, x, y);
            appendSyn(b);
            execBatch(b);
            final int fs = slot;
            final long d = durationMs > 0 ? durationMs : 50;
            new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(d); } catch (Exception ignored) { }
                    synchronized (tl) {
                        StringBuilder u = new StringBuilder();
                        applyUp(u, fs);
                        appendSyn(u);
                        execBatch(u);
                    }
                }
            }).start();
        }
    }

    @Override public synchronized void drag(float x0, float y0, float x1, float y1) {
        if (!ready()) return;
        if (!hasTouchDev) { legacyDrag(x0, y0, x1, y1); return; }
        synchronized (tl) {
            int slot = allocSlot();
            if (slot < 0) { legacyDrag(x0, y0, x1, y1); return; }
            StringBuilder b = new StringBuilder();
            applyDown(b, slot, x0, y0);
            appendSyn(b);
            execBatch(b);
            try { Thread.sleep(16); } catch (Exception ignored) { }
            StringBuilder b2 = new StringBuilder();
            applyDown(b2, slot, x1, y1);
            appendSyn(b2);
            execBatch(b2);
            try { Thread.sleep(16); } catch (Exception ignored) { }
            StringBuilder b3 = new StringBuilder();
            applyUp(b3, slot);
            appendSyn(b3);
            execBatch(b3);
        }
    }

    @Override public synchronized void reset() {
        if (hasTouchDev && ready()) {
            synchronized (tl) {
                StringBuilder b = new StringBuilder();
                for (int s = 0; s < MAX_SLOT; s++) {
                    pendingUp[s] = false;
                    btnGen[s]++;                 // 作废所有在途的最短按压定时器
                    if (curDown[s]) { ae(b, 3, 47, s); ae(b, 3, 57, -1); curDown[s] = false; }
                }
                tapSlots.clear();
                if (b.length() > 0) {
                    appendSyn(b);
                    execBatch(b);
                }
            }
        } else {
            if (lastStick != null && ready()) legacyResetStick();
            lastStick = null;
            lastTaps.clear();
        }
    }

    @Override public synchronized void text(String s) {
        if (!ready()) return;
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == ' ') b.append("%s");
            else if (c >= 32 && c < 127 && c != '"' && c != '\\'
                    && c != '$' && c != '`' && c != ';' && c != '&' && c != '|') {
                b.append(c);
            }
        }
        if (b.length() > 0) exec("input text \"" + b + "\"");
    }

    private void exec(String cmd) {
        if (!ready() || suIn == null) return;
        try {
            suIn.write((cmd + "\n").getBytes("UTF-8"));
            suIn.flush();
            counter.onInject();
        } catch (Exception e) {
            ready = false;
            msg = "root shell 已断开，请重新检测";
            counter.onState(msg);
            closeShell();
        }
    }

    private synchronized void closeShell() {
        stopHeartbeat();
        synchronized (tl) {                 // 与心跳写入互斥，避免写到半关闭的流
            OutputStream old = suIn;
            suIn = null;
            if (old != null) try { old.close(); } catch (Exception ignored) { }
            if (su != null) try { su.destroy(); } catch (Throwable ignored) { }
            su = null;
            OutputStream ko = keyIn;
            keyIn = null;
            if (ko != null) try { ko.close(); } catch (Exception ignored) { }
            if (keySu != null) try { keySu.destroy(); } catch (Throwable ignored) { }
            keySu = null;
        }
    }

    // -------------------------------------------------- 兜底：旧 input 逻辑
    private void legacyHold(List<float[]> taps, float[] lj, float[] rj) {
        Set<String> now = new HashSet<String>();
        for (float[] p : taps) {
            String k = Math.round(p[0]) + "," + Math.round(p[1]);
            now.add(k);
            if (!lastTaps.contains(k)) exec("input tap " + Math.round(p[0]) + " " + Math.round(p[1]));
        }
        lastTaps.clear();
        lastTaps.addAll(now);

        long t = System.currentTimeMillis();
        if (t - lastStickAt < 95) return;
        float[] target = lj != null ? lj : rj;
        if (target != null) {
            if (lastStick == null) {
                exec("input swipe " + xy(target[0], target[1]) + " "
                        + xy(target[2], target[3]) + " 200");
            } else {
                exec("input swipe " + xy(target[2], target[3]) + " "
                        + xy(target[2], target[3]) + " 200");
            }
            lastStick = target;
            lastStickAt = t;
        } else if (lastStick != null) {
            exec("input swipe " + xy(lastStick[2], lastStick[3]) + " "
                    + xy(lastStick[0], lastStick[1]) + " 30");
            lastStick = null;
            lastStickAt = t;
        }
    }

    private void legacyTap(float x, float y, long durationMs) {
        if (durationMs > 0) exec("input swipe " + xy(x, y) + " " + xy(x, y) + " " + durationMs);
        else exec("input tap " + xy(x, y));
    }

    private void legacyDrag(float x0, float y0, float x1, float y1) {
        exec("input swipe " + xy(x0, y0) + " " + xy(x1, y1) + " 30");
    }

    private void legacyResetStick() {
        exec("input swipe " + xy(lastStick[2], lastStick[3]) + " "
                + xy(lastStick[0], lastStick[1]) + " 30");
    }

    private static String xy(float x, float y) {
        return Math.round(x) + " " + Math.round(y);
    }
}
