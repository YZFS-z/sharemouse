package com.sharemouse.pad;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import com.sharemouse.pad.HostAccessibilityService.A11ySink;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 被控端注入层：把网页手柄的 {axes, buttons} 翻译成本机输入。
 *
 * 两种注入方式（自动选，也可在控制面板里手动切）：
 *   root      常驻 su shell 执行 input tap / swipe / keyevent / text（最稳）
 *   无障碍    AccessibilityService.dispatchGesture 合成多指手势（免 root，
 *             Android 7+ 可用；按住靠周期刷新手势维持，属实验性）
 *
 * 四种映射模式：
 *   OFF    只接收不注入（调坐标时先看状态，不会误触游戏）
 *   TOUCH  手柄按钮 → 屏幕坐标点击，摇杆 → 虚拟摇杆滑动；适配所有触屏游戏
 *   KEY    手柄按钮 → KEYCODE_BUTTON_* / DPAD_*；适配「认手柄按键」的游戏。
 *          摇杆在两种模式下都走 TOUCH 的连续真触屏注入（keyevent 是离散的，
 *          拿它做摇杆必然一顿一顿，见 MODE_KEY 分支）。
 *   PAD    通过 /dev/uhid 注册内核级蓝牙 HID 游戏手柄，按钮和摇杆全部走
 *          KEYCODE_BUTTON_* / AXIS_*（deviceId != 0，等价于插了实体手柄）。
 *          需要 root + 内核 CONFIG_UHID；支持多人各占一个手柄。
 *
 * 坐标用屏幕百分比 [0,1]，换分辨率不用重调；players 里可按手柄编号
 * 覆盖整套坐标，多台手机各按各的区域，互不打架。
 */
public class HostInjector {

    public static final int MODE_OFF = 0;
    public static final int MODE_TOUCH = 1;
    public static final int MODE_KEY = 2;
    public static final int MODE_PAD = 3;

    private static final String PREF = "smhost";
    private static final String K_MAP = "mapping";
    private static final String K_MODE = "mode";
    private static final String K_INVX = "invX";
    private static final String K_INVY = "invY";

    /** 默认坐标：左下摇杆 + 右侧 ABXY + 上方肩键，横屏手游的常见布局。 */
    public static final String DEFAULT_MAPPING = "{"
            + "\"joystick\":[0.14,0.70,0.055],"
            + "\"joystick2\":[0.86,0.70,0.055],"
            + "\"buttons\":{"
            + "\"a\":[0.88,0.66],\"b\":[0.93,0.78],\"x\":[0.82,0.78],\"y\":[0.88,0.54],"
            + "\"l1\":[0.08,0.16],\"l2\":[0.08,0.28],\"r1\":[0.92,0.16],\"r2\":[0.92,0.28],"
            + "\"start\":[0.56,0.10],\"select\":[0.44,0.10],\"home\":[0.50,0.06],"
            + "\"up\":[0.09,0.50],\"down\":[0.09,0.80],\"left\":[0.045,0.65],\"right\":[0.135,0.65]"
            + "}}";

    public static final String[] BUTTONS = {
            "a", "b", "x", "y", "up", "down", "left", "right",
            "l1", "l2", "r1", "r2", "start", "select", "home"
    };

    /** 注入后端：hold 是完整状态快照，reset 是掉线 / 关闭时归位。 */
    public interface Sink {
        boolean ready();
        String name();
        /** 手柄模式：taps 是当前按下的所有按钮坐标 [x,y]（像素）；lj/rj: [cx,cy,x1,y1]。 */
        void hold(List<float[]> taps, float[] lj, float[] rj);
        /** 触控板模式：单点点击（durationMs>0 为长按，充当右键）。坐标像素。 */
        void tap(float x, float y, long durationMs);
        /** 触控板模式：从 (x0,y0) 到 (x1,y1) 的滑动（拖拽 / 滚动）。坐标像素。 */
        void drag(float x0, float y0, float x1, float y1);
        void key(int code);
        void text(String text);
        void reset();
    }

    private static class Peer {
        Set<String> down = new HashSet<String>();
        float lx, ly, rx, ry;
    }

    /** 触控板（键鼠）模式的光标状态：屏幕百分比坐标，与分辨率无关。 */
    private static final class MouseState {
        float x = 0.5f, y = 0.5f;     // 当前光标位置
        float sx = 0.5f, sy = 0.5f;   // 左键按下时的拖拽起点
        float lx = 0.5f, ly = 0.5f;   // 上次已下发的坐标（节流用）
        boolean left, right;
        boolean moved;                // 本次按下后是否发生过移动
    }

    /** 触摸板 dx/dy（像素）换算成屏幕百分比的除数：约 600px 滑过整屏。 */
    private static final float MOVE_DIV = 600f;

    private final Context ctx;
    private final int W, H;
    private final Map<Integer, Peer> peers = new HashMap<Integer, Peer>();
    private final MouseState mouse = new MouseState();
    private final RootSink root;
    private final A11ySink a11y;
    private final UhidPad uhid;
    private volatile Sink sink;
    private volatile int mode;
    private volatile JSONObject mapping;
    private volatile boolean invX, invY;
    private volatile long injected;
    private volatile long buttonDowns;    // 按钮按下沿计数（诊断「按几次才响应」）
    private volatile String rootMsg = "未检测";

    public HostInjector(Context ctx) {
        this.ctx = ctx;
        int w = 2400, h = 1080;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getMetrics(dm);
            w = Math.max(dm.widthPixels, dm.heightPixels);
            h = Math.min(dm.widthPixels, dm.heightPixels);
        } catch (Throwable ignored) { }
        this.W = w;
        this.H = h;

        SharedPreferences p = prefs();
        mode = p.getInt(K_MODE, MODE_TOUCH);
        try { mapping = new JSONObject(p.getString(K_MAP, DEFAULT_MAPPING)); }
        catch (Exception e) {
            try { mapping = new JSONObject(DEFAULT_MAPPING); }
            catch (Exception ignored) { mapping = new JSONObject(); }
        }
        root = new RootSink(W, H, new RootSink.Counter() {
            public void onInject() { injected++; }
            public void onState(String s) { rootMsg = s; }
        });
        invX = p.getBoolean(K_INVX, false);
        invY = p.getBoolean(K_INVY, false);
        root.setInvert(invX, invY);
        // 64 位内核的 struct input_event 是 24 字节，32 位是 16 字节
        try {
            root.setEventSize(android.os.Build.SUPPORTED_64_BIT_ABIS.length > 0 ? 24 : 16);
        } catch (Throwable ignored) { }
        a11y = new A11ySink(W, H, new RootSink.Counter() {
            public void onInject() { injected++; }
            public void onState(String s) { }
        });
        uhid = new UhidPad(ctx);
        sink = null;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ 后端探测

    /** 后台跑：root 探测可能弹 Magisk 授权，不能卡主线程。 */
    public void probe() {
        new Thread(new Runnable() {
            public void run() {
                root.probe();
                if (root.ready()) {
                    sink = root;
                } else if (a11y.ready()) {
                    sink = a11y;
                }
                // 内核虚拟手柄也依赖 root；探测放同一线程，避免同时弹两次授权。
                uhid.prepare();
            }
        }, "SMHost-root").start();
    }

    /** 无障碍开关状态变了（用户从系统设置回来）时重算。 */
    public void refreshBackend() {
        if (root.ready()) sink = root;
        else if (a11y.ready()) sink = a11y;
        else sink = null;
    }

    public String backendName() {
        if (mode == MODE_PAD) return "内核 UHID · 实体手柄(" + uhid.count() + ")";
        Sink s = sink;
        return s == null ? "未就绪" : s.name();
    }

    public boolean rootReady() { return root.ready(); }

    // ------------------------------------------------------------ 会话事件

    public synchronized void onJoin(int index) {
        peers.put(index, new Peer());
    }

    public synchronized void onLeave(int index) {
        peers.remove(index);
        uhid.remove(index);
        rebuild();
        if (peers.isEmpty() && sink != null) sink.reset();
    }

    /** state 是 MobiPad 的 {axes:{lx,ly,rx,ry}, buttons:{name:0/1}}。 */
    public synchronized void onInput(int index, JSONObject state) {
        if (state == null) return;
        Peer p = peers.get(index);
        if (p == null) { p = new Peer(); peers.put(index, p); }
        Set<String> now = new HashSet<String>();
        JSONObject b = state.optJSONObject("buttons");
        if (b != null) {
            Iterator<String> it = b.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (b.optInt(k, 0) != 0) now.add(k);
            }
        }
        for (String k : now) if (!p.down.contains(k)) buttonDowns++;
        // KEY 模式：只关心按下沿，抬手不注入（Android keyevent 本身就是一次按键）
        if (mode == MODE_KEY && sink != null) {
            for (String k : now) {
                if (!p.down.contains(k)) {
                    int code = keyCode(k);
                    if (code > 0) sink.key(code);
                }
            }
        }
        p.down = now;
        JSONObject a = state.optJSONObject("axes");
        if (a != null) {
            p.lx = clamp((float) a.optDouble("lx", 0), -1, 1);
            p.ly = clamp((float) a.optDouble("ly", 0), -1, 1);
            p.rx = clamp((float) a.optDouble("rx", 0), -1, 1);
            p.ry = clamp((float) a.optDouble("ry", 0), -1, 1);
        }
        if (mode == MODE_PAD) {
            // 内核级 HID 手柄：按钮 + 摇杆 + 十字键一起下发给该会话的手柄设备。
            // 完全不碰触摸注入 —— 游戏收到的是 KEYCODE_BUTTON_* / AXIS_*，
            // 与插了蓝牙实体手柄没有区别，也不再有合成事件被过滤的问题。
            uhid.update(index, HidMapping.command(p.lx, p.ly, p.rx, p.ry, p.down));
            injected++;
            return;
        }
        if (mode == MODE_KEY) {
            // 按钮已走 keyevent（认手柄按键的游戏要的就是这个），但摇杆必须继续
            // 走触摸坐标：keyevent 天生是「一次完整的 down+up」，再怎么提频也只是
            // 离散方向键，人物必然一顿一顿，而且 RootSink 的 60Hz 心跳会完全静默。
            // sticksOnly=true：只注入摇杆触点，不把按钮再点一遍。
            rebuild(true);
            return;
        }
        rebuild(false);
    }

    /**
     * 触控板 / 键盘视图发来的 ShareMouse 原生指令 —— 键鼠模式。
     * 与手柄模式互不冲突：控制端前端切到「触控板」就发这些，切回「手柄」
     * 就发 type:input，被控端按消息类型自动走对应通道。
     *
     * 被控端是手机没有真鼠标，所以把鼠标语义翻译成触摸：
     *   移动(mm)  → 维护一个屏幕百分比光标，按 MOVE_DIV 缩放
     *   左键按下  → 记录拖拽起点；松开若没动过就是「点击」
     *   左键拖动  → 持续 swipe 从起点到当前光标（节流下发）
     *   右键      → 长按（长按＝右键菜单 / 打开）
     *   滚轮(w)   → 一次短促纵向滑动（向上滑＝内容向下滚）
     *   键盘(vk)  → 按下沿转 keyevent；文本(text) → input text
     */
    public synchronized void onNative(JSONObject msg) {
        if (sink == null || msg == null) return;
        if (mode == MODE_OFF) return;          // 关注入：只接收不动作
        String t = msg.optString("t", "");
        MouseState m = mouse;
        switch (t) {
            case "text": {
                String v = msg.optString("v", "");
                if (v.length() > 0) { sink.text(v); injected++; }
                return;
            }
            case "vk": {
                if (msg.optBoolean("u", false)) return;   // 只在按下沿注入一次
                int code = nativeKey(msg.optInt("v", 0));
                if (code > 0) { sink.key(code); injected++; buttonDowns++; }
                return;
            }
            case "mm": {                       // 相对位移（像素）
                float dx = (float) msg.optDouble("dx", 0);
                float dy = (float) msg.optDouble("dy", 0);
                if (dx == 0f && dy == 0f) return;
                m.x = clamp(m.x + dx / MOVE_DIV, 0, 1);
                m.y = clamp(m.y + dy / MOVE_DIV, 0, 1);
                if (m.left) { m.moved = true; emitDrag(); }
                return;
            }
            case "p": {                        // 绝对坐标（屏幕百分比）
                m.x = clamp((float) msg.optDouble("x", m.x), 0, 1);
                m.y = clamp((float) msg.optDouble("y", m.y), 0, 1);
                if (m.left) { m.moved = true; emitDrag(); }
                return;
            }
            case "m": {                        // 鼠标按键：b(0左/1右/2中) d(下/上)
                int b = msg.optInt("b", 0);
                boolean d = msg.optBoolean("d", false);
                if (b == 1) {                 // 右键 → 长按
                    if (d) { sink.tap(m.x * W, m.y * H, 500); injected++; }
                    return;
                }
                if (b == 0) {
                    if (d) {
                        m.left = true; m.moved = false;
                        m.sx = m.x; m.sy = m.y; m.lx = m.x; m.ly = m.y;
                    } else {
                        m.left = false;
                        if (!m.moved) { sink.tap(m.x * W, m.y * H, 0); injected++; }
                    }
                }
                return;
            }
            case "w": {                        // 滚轮：d>0 下滚，向上滑触发
                int d = msg.optInt("d", 0);
                if (d == 0) return;
                float cx = m.x * W, cy = m.y * H;
                float step = (d > 0 ? 1 : -1) * 0.16f * H;
                sink.drag(cx, cy, cx, cy - step);
                injected++;
                return;
            }
            default:
                return;
        }
    }

    /** 拖拽：位移超过阈值再下发，避免每个像素都起一次 input。 */
    private void emitDrag() {
        if (Math.abs(mouse.x - mouse.lx) < 0.004f
                && Math.abs(mouse.y - mouse.ly) < 0.004f) return;
        sink.drag(mouse.sx * W, mouse.sy * H, mouse.x * W, mouse.y * H);
        mouse.lx = mouse.x;
        mouse.ly = mouse.y;
        injected++;
    }

    // ------------------------------------------------------------ 状态 → 注入

    /** 掉线 / 切换时按完整状态重建。 */
    private void rebuild() { rebuild(false); }

    /**
     * 把所有手柄的状态合成一张「当前触点表」，交给后端。
     * sticksOnly=true 时只注入摇杆（MODE_KEY 的按钮已由 keyevent 处理，不能重复点）。
     */
    private void rebuild(boolean sticksOnly) {
        Sink s = sink;
        if (s == null || mode == MODE_OFF || mode == MODE_PAD) return;
        List<float[]> taps = new ArrayList<float[]>();
        float[] lj = null, rj = null;
        for (Map.Entry<Integer, Peer> e : peers.entrySet()) {
            int idx = e.getKey();
            Peer p = e.getValue();
            JSONObject map = mappingFor(idx);
            if (!sticksOnly) {
                for (String k : p.down) {
                    JSONArray pos = buttonPos(map, k);
                    if (pos != null) {
                        taps.add(new float[]{px(pos.optDouble(0, 0), W),
                                px(pos.optDouble(1, 0), H)});
                    }
                }
            }
            float[] l = stickFor(map, "joystick", p.lx, p.ly);
            float[] r = stickFor(map, "joystick2", p.rx, p.ry);
            if (l != null) lj = l;
            if (r != null) rj = r;
        }
        s.hold(taps, lj, rj);
    }

    private JSONObject mappingFor(int index) {
        JSONObject players = mapping.optJSONObject("players");
        if (players != null) {
            JSONObject own = players.optJSONObject(String.valueOf(index));
            if (own != null) return own;
        }
        return mapping;
    }

    private static JSONArray buttonPos(JSONObject map, String key) {
        JSONObject b = map.optJSONObject("buttons");
        return b == null ? null : b.optJSONArray(key);
    }

    private float[] stickFor(JSONObject map, String field, float dx, float dy) {
        if (Math.abs(dx) < 0.12f && Math.abs(dy) < 0.12f) return null;
        JSONArray j = map.optJSONArray(field);
        if (j == null) return null;
        double cx = j.optDouble(0, 0.14), cy = j.optDouble(1, 0.70);
        double r = j.optDouble(2, 0.055);
        double x0 = cx * W, y0 = cy * H;
        return new float[]{(float) x0, (float) y0,
                (float) ((cx + dx * r) * W), (float) ((cy + dy * r) * H)};
    }

    private static int px(double p, int dim) {
        int v = (int) Math.round(p * dim);
        return v < 0 ? 0 : (v > dim ? dim : v);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** Android KeyEvent 常量：KEY 模式 + 键盘视图里的几个系统键。 */
    public static int keyCode(String k) {
        if ("a".equals(k)) return 96;
        if ("b".equals(k)) return 97;
        if ("x".equals(k)) return 99;
        if ("y".equals(k)) return 100;
        if ("up".equals(k)) return 19;
        if ("down".equals(k)) return 20;
        if ("left".equals(k)) return 21;
        if ("right".equals(k)) return 22;
        if ("l1".equals(k)) return 102;
        if ("l2".equals(k)) return 104;
        if ("r1".equals(k)) return 103;
        if ("r2".equals(k)) return 105;
        if ("start".equals(k)) return 108;
        if ("select".equals(k)) return 109;
        if ("home".equals(k)) return 3;
        return -1;
    }

    /**
     * Windows VK → Android KeyEvent。旧版只认 12 个码，网页键盘上的
     * Win / Ctrl / Shift / Alt 以及字母数字键全部返回 -1（按了完全不注入）。
     * 补全整张常用表，键盘映射不至于「按好几次都没反应」。
     */
    private static int nativeKey(int vk) {
        if (vk == 13) return 66;    // Enter
        if (vk == 8) return 67;     // Backspace → DEL
        if (vk == 27) return 4;     // Esc → BACK
        if (vk == 9) return 61;     // Tab
        if (vk == 32) return 62;    // Space
        if (vk == 37) return 21;    // DPAD_LEFT
        if (vk == 38) return 19;    // DPAD_UP
        if (vk == 39) return 22;    // DPAD_RIGHT
        if (vk == 40) return 20;    // DPAD_DOWN
        if (vk == 36) return 122;   // Home → MOVE_HOME
        if (vk == 35) return 123;   // End → MOVE_END
        if (vk == 46) return 112;   // Delete → FORWARD_DEL
        if (vk == 33) return 92;    // PageUp
        if (vk == 34) return 93;    // PageDown
        if (vk == 45) return 124;   // Insert
        if (vk == 20) return 115;   // CapsLock
        if (vk == 16) return 59;    // Shift → SHIFT_LEFT
        if (vk == 17) return 113;   // Ctrl  → CTRL_LEFT
        if (vk == 18) return 57;    // Alt   → ALT_LEFT
        if (vk == 91) return 117;   // Win   → META_LEFT
        if (vk == 92) return 118;   // Right Win → META_RIGHT
        if (vk == 93) return 82;    // Menu  → MENU
        if (vk >= 112 && vk <= 123) return 131 + (vk - 112);   // F1..F12
        if (vk >= 48 && vk <= 57) return 7 + (vk - 48);        // 0..9
        if (vk >= 65 && vk <= 90) return 29 + (vk - 65);       // A..Z
        if (vk >= 96 && vk <= 105) return 7 + (vk - 96);       // 小键盘 0..9
        if (vk == 186) return 74;   // ;  → SEMICOLON
        if (vk == 187) return 70;   // =  → EQUALS
        if (vk == 188) return 55;   // ,  → COMMA
        if (vk == 189) return 69;   // -  → MINUS
        if (vk == 190) return 56;   // .  → PERIOD
        if (vk == 191) return 76;   // /  → SLASH
        if (vk == 192) return 68;   // `  → GRAVE
        if (vk == 219) return 71;   // [  → LEFT_BRACKET
        if (vk == 220) return 73;   // \  → BACKSLASH
        if (vk == 221) return 72;   // ]  → RIGHT_BRACKET
        if (vk == 222) return 75;   // '  → APOSTROPHE
        return -1;
    }

    // ------------------------------------------------------------ 控制面板 API

    public int mode() { return mode; }
    public int screenW() { return W; }
    public int screenH() { return H; }
    public long injected() { return injected; }
    public String rootMsg() { return rootMsg; }
    public JSONObject mapping() { return mapping; }

    public synchronized void setMode(int m) {
        int next = (m == MODE_TOUCH || m == MODE_KEY || m == MODE_PAD) ? m : MODE_OFF;
        if (next != MODE_PAD) uhid.closeAll();   // 切离时销毁内核手柄
        mode = next;
        prefs().edit().putInt(K_MODE, mode).commit();
        if (sink != null) sink.reset();          // 清掉可能残留的真触屏触点
        if (mode == MODE_PAD && !uhid.available()) {
            new Thread(new Runnable() {
                public void run() { uhid.prepare(); }
            }, "SMHost-uhid").start();
        }
    }

    /** 服务停止 / 进程退出：确保内核里的虚拟手柄不会残留。 */
    public synchronized void close() {
        uhid.closeAll();
        if (sink != null) sink.reset();
    }

    public synchronized boolean setMapping(String json) {
        try {
            JSONObject o = new JSONObject(json);
            if (!o.has("buttons") || !o.has("joystick")) return false;
            mapping = o;
            prefs().edit().putString(K_MAP, o.toString()).commit();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized void resetMapping() {
        try { mapping = new JSONObject(DEFAULT_MAPPING); }
        catch (Exception ignored) { }
        prefs().edit().remove(K_MAP).commit();
    }

    /** 真触屏注入时某一轴方向相反，用于校准（个别机型需要）。 */
    public synchronized void setTouchInvert(boolean ix, boolean iy) {
        invX = ix; invY = iy;
        prefs().edit().putBoolean(K_INVX, ix).putBoolean(K_INVY, iy).commit();
        root.setInvert(ix, iy);
    }

    /** /api/control 的动作分发。 */
    public synchronized JSONObject control(JSONObject cmd) {
        JSONObject r = new JSONObject();
        String act = cmd.optString("act", "");
        boolean ok = true;
        if ("mode".equals(act)) {
            setMode(cmd.optInt("value", MODE_OFF));
        } else if ("mapping".equals(act)) {
            ok = setMapping(cmd.optJSONObject("value") != null
                    ? cmd.optJSONObject("value").toString()
                    : cmd.optString("value", ""));
        } else if ("reset-mapping".equals(act)) {
            resetMapping();
        } else if ("recheck-root".equals(act)) {
            probe();
        } else if ("refresh".equals(act)) {
            refreshBackend();
        } else if ("reset".equals(act)) {
            for (Peer p : peers.values()) p.down.clear();
            if (sink != null) sink.reset();
        } else if ("touch-cal".equals(act)) {
            setTouchInvert(cmd.optBoolean("invX", false), cmd.optBoolean("invY", false));
        } else {
            ok = false;
        }
        try { r.put("ok", ok); } catch (Exception ignored) { }
        return r;
    }

    public JSONObject state(String token, int port, JSONArray peers) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true)
                    .put("ip", HostServer.lanIP())
                    .put("port", port)
                    .put("token", token)
                    .put("url", "http://" + HostServer.lanIP() + ":" + port + "/?t=" + token)
                    .put("pads", peers)
                    .put("mode", mode)
                    .put("backend", backendName())
                    .put("root", root.ready())
                    .put("rootMsg", rootMsg)
                    .put("a11y", a11y.ready())
                    .put("injected", injected)
                    .put("buttonDowns", buttonDowns)
                    .put("mapping", mapping)
                    .put("screen", new JSONArray().put(W).put(H))
                    .put("touchDev", root.touchMode() ? root.touchDevName() : "")
                    .put("invX", invX)
                    .put("invY", invY)
                    .put("uhid", uhid.status())
                    .put("uhidReady", uhid.available())
                    .put("uhidPads", uhid.count())
                    .put("buttons", new JSONArray(java.util.Arrays.asList(BUTTONS)));
        } catch (Exception ignored) { }
        return o;
    }
}
