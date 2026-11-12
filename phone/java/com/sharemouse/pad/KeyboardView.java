package com.sharemouse.pad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 全键盘 —— app 自己的键盘，不调用手机输入法。
 *
 * 主键盘就是一张**实体键盘**（US ANSI，5 行），键位和家里那套一模一样：
 *
 *   第 1 行   ` 1 2 3 4 5 6 7 8 9 0 - = ⌫
 *   第 2 行   q w e r t y u i o p [ ] \
 *   第 3 行   a s d f g h j k l ; ' ⏎
 *   第 4 行   ⇧ z x c v b n m , . /
 *   第 5 行   Ctrl ⊞ Alt ␣（空格） 符 功能
 *
 * Shift 按下去时，键面上显示的就是这台机器上的上层符号（! @ # ……），
 * 和实体键盘看 Shift legends 是一个习惯。
 *
 * 修饰键有两种用法（和实体键盘一个思路）：
 *
 *   组合按动   一根手指按住 ⇧ / Ctrl / Alt / ⊞ 不放，另一根手指按字母，
 *               发出去的就是真组合（Ctrl+C、Ctrl+Shift+Esc、⇧+方向键选字）。
 *               修饰键抬手才松开，中间可以连按好几个组合。
 *   粘滞单击   快速点一下 Ctrl / Alt（键体变蓝）＝按住不放，再按字母，
 *               组合发完自动抬起，适合单手操作。⇧ 快速点按仍然是
 *               单次大写 / 大写锁定 / 取消 三态循环。
 *
 * 另外两个页面：
 *   符号页   实体键盘上没有的扩展符号（© ® £ € ¥ × ÷ √ ∞ ……）
 *   功能页   F1–F12、Ctrl / Alt / Shift 粘滞键、Esc / Tab、Ins / Home /
 *             PgUp / Del / End / PgDn 导航块、方向键、复制粘贴一类组合键
 *
 * 还有一种"触控板模式"（叠加布局用）：键盘铺满屏幕，手指在键盘上直接
 * 滑动就是移动光标 —— 轻点键位照常打字，双指滚轮，底部多一排鼠标按键。
 * 打字和划光标用同一个手势区分：按住不动抬起＝按键；起手点与当前的
 * **直线距离**超过 slop ＝移动光标（这次按键自动取消）—— 用径向距离
 * 而不是累计路径长，手指在键面上来回抖动不会误判成滑动。从键缝 / 空白
 * 处起手没有按键歧义，直接即滑即应。这个模式下组合按动也有效：一指
 * 按住修饰键、一指按字母即是组合（双指不再当滚轮）。
 *
 * 退格和方向键支持按住连发（按 0.4 秒后每 70ms 重复一次），删长串字符
 * 不用一下一下点。
 */
public class KeyboardView extends View implements MouseStrip.Host {

    // ---- Windows 虚拟键码（和电脑端 win32.inject_vk 一一对应）
    public static final int VK_BACK = 0x08;
    public static final int VK_TAB = 0x09;
    public static final int VK_RETURN = 0x0D;
    public static final int VK_SHIFT = 0x10;
    public static final int VK_CONTROL = 0x11;
    public static final int VK_MENU = 0x12;       // Alt
    public static final int VK_ESCAPE = 0x1B;
    public static final int VK_SPACE = 0x20;
    public static final int VK_PRIOR = 0x21;      // PageUp
    public static final int VK_NEXT = 0x22;       // PageDown
    public static final int VK_END = 0x23;
    public static final int VK_HOME = 0x24;
    public static final int VK_LEFT = 0x25;
    public static final int VK_UP = 0x26;
    public static final int VK_RIGHT = 0x27;
    public static final int VK_DOWN = 0x28;
    public static final int VK_INSERT = 0x2D;
    public static final int VK_DELETE = 0x2E;
    public static final int VK_LWIN = 0x5B;
    public static final int VK_F1 = 0x70;

    public interface Sink {
        /** 输入一个（或一串）字符。 */
        void onText(String s);

        /** 单击一个虚拟键。 */
        void onVkTap(int vk);

        /**
         * 组合键：一组修饰键**依次按下** → 主键按下抬起 → 修饰键**反序抬起**。
         * mods 为空数组时等价于单击主键。
         */
        void onCombo(int[] mods, int vk);

        /** 生效中的修饰键状态变化（给上层做提示用）。 */
        void onMods(boolean ctrl, boolean alt, boolean shift);

        // ---- 触控板模式（叠加在键盘上直接滑动）用

        /** 相对移动光标。 */
        void onMove(int dx, int dy);

        /** 鼠标键按下 / 抬起。 */
        void onMouse(int b, boolean down);

        /** 滚轮。 */
        void onWheel(int delta, boolean horizontal);
    }

    // ---- 键型
    private static final int T_CHAR = 0;    // 文本字符
    private static final int T_VK = 1;      // 单击虚拟键
    private static final int T_COMBO = 2;   // 组合键
    private static final int T_SHIFT = 3;   // Shift
    private static final int T_BACK = 4;    // 退格（可连发）
    private static final int T_PAGE = 5;    // 切页
    private static final int T_MOD = 6;     // 粘滞修饰键

    private static final int PAGE_MAIN = 0;      // 主键盘：完整实体布局
    private static final int PAGE_SYMBOLS = 1;   // 扩展符号
    private static final int PAGE_FUNC = 2;      // 功能键 / 导航 / 组合键

    private static final int SHIFT_OFF = 0;
    private static final int SHIFT_ONCE = 1;
    private static final int SHIFT_CAPS = 2;

    // 触控板模式（叠加模式下键盘即触摸区）的手势参数
    private static final float GEST_SLOP_DP = 6f;        // 起手在键上：径向超过这么多才算滑动
    private static final float COMBO_CANCEL_DP = 16f;    // 组合中第一指滑这么远＝放弃修饰键
    private static final float WHEEL_STEP_PX = 26f;  // 双指滑这么多算一格
    private static final int WHEEL_TICK = 120;
    private static final float[] SENS = {1.0f, 1.6f, 2.4f, 3.4f};

    static final class Key {
        int type;
        String label;          // 实际发出去的内容（T_CHAR 时）
        String shiftLabel;     // Shift 按下时的内容，可为空
        String show;           // 显示的文字，默认等于 label
        float weight = 1f;
        int vk, mod, comboKey, page;
        boolean repeat;
        boolean used;          // 修饰键按住期间是否参与过组合（决定抬手时是否走单击语义）
        RectF rect = new RectF();

        Key(int type, String label) {
            this.type = type;
            this.label = label;
            this.show = label;
        }

        Key weight(float w) {
            this.weight = w;
            return this;
        }

        Key shift(String s) {
            this.shiftLabel = s;
            return this;
        }

        Key show(String s) {
            this.show = s;
            return this;
        }

        Key vk(int v) {
            this.vk = v;
            return this;
        }

        Key combo(int m, int k) {
            this.mod = m;
            this.comboKey = k;
            return this;
        }

        Key page(int p) {
            this.page = p;
            return this;
        }

        Key repeat(boolean r) {
            this.repeat = r;
            return this;
        }
    }

    // ---------------------------------------------------------------- 颜色

    private static final int COL_BG = Theme.BG;
    private static final int COL_KEY = Theme.PANEL_2;
    private static final int COL_SPECIAL = Theme.PANEL;
    private static final int COL_PRESS = Theme.PRESS;
    private static final int COL_ACTIVE = Theme.ACCENT;  // 修饰键已生效
    private static final int COL_TEXT = Theme.TEXT;
    private static final int COL_DIM = Theme.MUTED;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Sink sink;
    private final List<List<Key>> pages = new ArrayList<List<Key>>();
    // 每页的行边界（每行几个键），和 pages 一一对应，建页时一起写好，
    // 布局引擎直接拿来用 —— 免得行数写错导致整页键位错位。
    private final List<int[]> pageRows = new ArrayList<int[]>();
    private int page = PAGE_MAIN;

    // 触控板模式：叠加模式下键盘本身就是触摸区
    private boolean touchpadMode = false;
    private final MouseStrip strip = new MouseStrip();
    private int stripPressed = MouseStrip.NONE;
    private int sensIndex = 1;
    private float sensitivity = SENS[1];
    private boolean kbdDrag = false;

    // 触控板模式下的手势状态
    private int gestId = -1;               // 第一根手指的 pointerId
    private boolean gestActive = false;    // 有一根手指按在键盘区（还没抬起来）
    private boolean gesturing = false;      // 已转入"滑动=移动光标"
    private boolean gestDragSent = false;   // 拖动模式下左键是否已按下
    private float gestStartX, gestStartY;   // 起手点（径向距离从这里量）
    private float gestLastX, gestLastY;     // 上一帧坐标（位移只按相邻两帧算）
    private float gestRad;                  // 起手点到当前的直线距离
    private boolean gestResync = false;     // 组合/滚轮结束后的第一帧：只重置基准
    private boolean scrolling = false;
    private float scrollBaseX, scrollBaseY, scrollAccX, scrollAccY;
    // 上面两个 dp 阈值换算成像素（不同密度下物理手感一致）
    private float gestSlopPx;
    private float comboCancelPx;

    // 组合按动：多指同时按键。pointerId → 该手指按住的键
    private final SparseArray<Key> keyByPointer = new SparseArray<Key>();
    private Key repeatKey = null;
    private int repeatId = -1;
    // 手指"按住"的修饰键（与粘滞单击是两套并存的状态）
    private boolean heldShift, heldCtrl, heldAlt, heldWin;
    // 触控板模式下的组合状态（第一指按修饰键、第二指按字母）
    private boolean comboActive = false;
    private Key comboKey = null;
    private int comboId = -1;

    private int shiftMode = SHIFT_OFF;
    private boolean ctrlOn = false, altOn = false;

    private final Runnable repeatTick = new Runnable() {
        @Override
        public void run() {
            if (repeatKey == null) {
                return;
            }
            // 手指已经不在那个键上就停（滑走 / 抬起都会清掉）
            if (touchpadMode) {
                if (pressed != repeatKey) {
                    return;
                }
            } else if (keyByPointer.get(repeatId) != repeatKey) {
                return;
            }
            fireKey(repeatKey);
            handler.postDelayed(this, 70);
        }
    };

    private Key pressed = null;

    public KeyboardView(Context context) {
        super(context);
        setFocusable(true);
        setBackgroundColor(COL_BG);
        float density = getResources().getDisplayMetrics().density;
        gestSlopPx = GEST_SLOP_DP * density;
        comboCancelPx = COMBO_CANCEL_DP * density;
        strip.setDensity(density);
        buildPages();
    }

    public void setSink(Sink sink) {
        this.sink = sink;
    }

    /**
     * 触控板模式开关。叠加模式下打开：键盘铺满屏幕，手指在键盘上
     * 直接滑动就能移动光标（轻点仍然打字，双指滚轮），底部多一排
     * 鼠标按键。关闭时恢复成纯键盘。
     */
    public void setTouchpadMode(boolean on) {
        if (touchpadMode == on) {
            return;
        }
        touchpadMode = on;
        // 状态归位，别把上一次没做完的手势 / 组合带到新模式里
        cancelGesture();
        stripPressed = MouseStrip.NONE;
        strip.setPressed(MouseStrip.NONE);
        layoutKeys(getWidth(), getHeight());
        strip.layout(getWidth(), getHeight());
        invalidate();
    }

    // ---- MouseStrip.Host：底部那一排鼠标按键

    @Override
    public void mouseDown(int b) {
        if (sink != null) {
            sink.onMouse(b, true);
        }
    }

    @Override
    public void mouseUp(int b) {
        if (sink != null) {
            sink.onMouse(b, false);
        }
    }

    @Override
    public void toggleDrag() {
        kbdDrag = !kbdDrag;
    }

    @Override
    public void cycleSpeed() {
        sensIndex = (sensIndex + 1) % SENS.length;
        sensitivity = SENS[sensIndex];
    }

    @Override
    public boolean dragOn() {
        return kbdDrag;
    }

    @Override
    public int speedIndex() {
        return sensIndex;
    }

    // ---------------------------------------------------------------- 修饰键

    /** 这个键是不是修饰键（⇧ / Ctrl / Alt / ⊞）。 */
    private static boolean isModifier(Key k) {
        return k.type == T_SHIFT || k.type == T_MOD
                || (k.type == T_VK && k.vk == VK_LWIN);
    }

    private static int modVkOf(Key k) {
        if (k.type == T_SHIFT) {
            return VK_SHIFT;
        }
        return k.vk;       // T_MOD（Ctrl/Alt）和 Win 键
    }

    private void setHeld(Key k, boolean on) {
        switch (modVkOf(k)) {
            case VK_SHIFT:
                heldShift = on;
                break;
            case VK_CONTROL:
                heldCtrl = on;
                break;
            case VK_MENU:
                heldAlt = on;
                break;
            case VK_LWIN:
                heldWin = on;
                break;
            default:
                break;
        }
    }

    /**
     * 当前生效的修饰键：手指按住的 ＋ 粘滞点亮的，去重后按
     * Ctrl → Alt → Shift → Win 排（发送时按这个顺序按下、反序抬起）。
     */
    private int[] effectiveMods() {
        List<Integer> ms = new ArrayList<Integer>(4);
        if (heldCtrl || ctrlOn) {
            ms.add(VK_CONTROL);
        }
        if (heldAlt || altOn) {
            ms.add(VK_MENU);
        }
        if (heldShift || shiftMode != SHIFT_OFF) {
            ms.add(VK_SHIFT);
        }
        if (heldWin) {
            ms.add(VK_LWIN);
        }
        int[] out = new int[ms.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = ms.get(i);
        }
        return out;
    }

    /**
     * 组合发出去之后，把按住中的修饰键标记为"用过了" —— 抬手时不再
     * 触发单击语义（不会误切成粘滞 / 大写锁定）。
     */
    private void markModsUsed() {
        if (touchpadMode) {
            if (pressed != null && isModifier(pressed)) {
                pressed.used = true;
            }
        } else {
            for (int i = 0; i < keyByPointer.size(); i++) {
                Key k = keyByPointer.valueAt(i);
                if (k != null && isModifier(k)) {
                    k.used = true;
                }
            }
        }
    }

    /** 粘滞修饰键发完组合就自动松（和以前单击 Ctrl 的行为一致）。 */
    private void clearStickyMods() {
        ctrlOn = false;
        altOn = false;
        shiftMode = SHIFT_OFF;
        notifyMods();
    }

    /** 修饰键的单击语义：Ctrl/Alt 粘滞切换，Shift 三态，Win 直接 tap。 */
    private void modClick(Key k) {
        switch (k.type) {
            case T_SHIFT:
                shiftMode = (shiftMode + 1) % 3;
                break;
            case T_MOD:
                if (k.vk == VK_CONTROL) {
                    ctrlOn = !ctrlOn;
                } else if (k.vk == VK_MENU) {
                    altOn = !altOn;
                }
                break;
            default:
                if (k.vk == VK_LWIN && sink != null) {
                    sink.onVkTap(VK_LWIN);      // 单击 Win＝开始菜单
                }
                break;
        }
    }

    private void notifyMods() {
        if (sink != null) {
            sink.onMods(heldCtrl || ctrlOn, heldAlt || altOn,
                    heldShift || shiftMode != SHIFT_OFF);
        }
    }

    // ---------------------------------------------------------------- 页面定义

    private static Key charKey(String label) {
        return new Key(T_CHAR, label);
    }

    private void buildPages() {
        // ============================================================
        // 主键盘：一张完整的实体键盘（US ANSI，5 行）
        // ============================================================
        List<Key> main = new ArrayList<Key>();

        // 第 1 行（数字行）：` 1 2 3 4 5 6 7 8 9 0 - = ⌫
        main.add(charKey("`").shift("~"));
        String digits = "1234567890";
        String dshift = "!@#$%^&*()";
        for (int i = 0; i < digits.length(); i++) {
            main.add(charKey(String.valueOf(digits.charAt(i)))
                    .shift(String.valueOf(dshift.charAt(i))));
        }
        main.add(charKey("-").shift("_"));
        main.add(charKey("=").shift("+"));
        main.add(new Key(T_BACK, "⌫").weight(1.5f).vk(VK_BACK).repeat(true));

        // 第 2 行（QWERTY 行）：q w e r t y u i o p [ ] \
        String r2 = "qwertyuiop";
        for (int i = 0; i < r2.length(); i++) {
            String s = String.valueOf(r2.charAt(i));
            main.add(charKey(s).shift(s.toUpperCase()));
        }
        main.add(charKey("[").shift("{"));
        main.add(charKey("]").shift("}"));
        main.add(charKey("\\").shift("|"));

        // 第 3 行（主行）：a s d f g h j k l ; ' ⏎
        String r3 = "asdfghjkl";
        for (int i = 0; i < r3.length(); i++) {
            String s = String.valueOf(r3.charAt(i));
            main.add(charKey(s).shift(s.toUpperCase()));
        }
        main.add(charKey(";").shift(":"));
        main.add(charKey("'").shift("\""));
        main.add(new Key(T_VK, "⏎").weight(2f).vk(VK_RETURN));

        // 第 4 行（Z 行）：⇧ z x c v b n m , . /
        main.add(new Key(T_SHIFT, "⇧").weight(1.5f));
        String r4 = "zxcvbnm";
        for (int i = 0; i < r4.length(); i++) {
            String s = String.valueOf(r4.charAt(i));
            main.add(charKey(s).shift(s.toUpperCase()));
        }
        main.add(charKey(",").shift("<"));
        main.add(charKey(".").shift(">"));
        main.add(charKey("/").shift("?"));

        // 第 5 行（底行）：Ctrl ⊞ Alt ␣ 符 功能
        main.add(new Key(T_MOD, "Ctrl").weight(1.4f).vk(VK_CONTROL));
        main.add(new Key(T_VK, "⊞").weight(1.2f).vk(VK_LWIN));
        main.add(new Key(T_MOD, "Alt").weight(1.4f).vk(VK_MENU));
        main.add(charKey(" ").show("␣").weight(4.5f));
        main.add(new Key(T_PAGE, "符").weight(1.3f).page(PAGE_SYMBOLS));
        main.add(new Key(T_PAGE, "功能").weight(1.3f).page(PAGE_FUNC));
        pages.add(main);
        pageRows.add(new int[]{14, 13, 12, 11, 6});

        // ============================================================
        // 符号页：实体键盘上没有的扩展符号（Shift 打不出来的那些）
        // ============================================================
        List<Key> sym = new ArrayList<Key>();
        String[] symRows = {
                "©®™£€¥¢§¶°±×÷",
                "≠≈≤≥•…†‡µ½¼⅓⅔",
                "√∞πΣΩ■□▲▼○●★☆",
        };
        for (int r = 0; r < symRows.length; r++) {
            for (int i = 0; i < symRows[r].length(); i++) {
                sym.add(charKey(String.valueOf(symRows[r].charAt(i))));
            }
        }
        sym.add(new Key(T_PAGE, "ABC").weight(1.5f).page(PAGE_MAIN));
        sym.add(new Key(T_PAGE, "功能").weight(1.5f).page(PAGE_FUNC));
        sym.add(charKey(" ").show("␣").weight(4f));
        sym.add(new Key(T_VK, "⏎").weight(2f).vk(VK_RETURN));
        pages.add(sym);
        pageRows.add(new int[]{13, 13, 13, 4});

        // ============================================================
        // 功能页：F1–F12、修饰键、导航块、方向键、常用组合键
        // ============================================================
        List<Key> func = new ArrayList<Key>();
        // 第一行：F1–F12（实体键盘最上面那一排）
        for (int i = 1; i <= 12; i++) {
            func.add(new Key(T_VK, "F" + i).vk(VK_F1 + i - 1));
        }
        // 第二行：粘滞修饰键 + Esc / Tab
        func.add(new Key(T_MOD, "Ctrl").weight(1.4f).vk(VK_CONTROL));
        func.add(new Key(T_MOD, "Alt").weight(1.4f).vk(VK_MENU));
        func.add(new Key(T_SHIFT, "⇧").weight(1.4f));
        func.add(new Key(T_VK, "Esc").vk(VK_ESCAPE));
        func.add(new Key(T_VK, "Tab").vk(VK_TAB));
        // 第三行：6 键导航块（Ins Home PgUp / Del End PgDn）
        func.add(new Key(T_VK, "Ins").vk(VK_INSERT));
        func.add(new Key(T_VK, "Home").vk(VK_HOME));
        func.add(new Key(T_VK, "PgUp").vk(VK_PRIOR));
        func.add(new Key(T_VK, "Del").vk(VK_DELETE));
        func.add(new Key(T_VK, "End").vk(VK_END));
        func.add(new Key(T_VK, "PgDn").vk(VK_NEXT));
        // 第四行：常用组合键
        func.add(new Key(T_COMBO, "复制").combo(VK_CONTROL, 'C'));
        func.add(new Key(T_COMBO, "粘贴").combo(VK_CONTROL, 'V'));
        func.add(new Key(T_COMBO, "剪切").combo(VK_CONTROL, 'X'));
        func.add(new Key(T_COMBO, "撤销").combo(VK_CONTROL, 'Z'));
        func.add(new Key(T_COMBO, "切换").combo(VK_MENU, VK_TAB).weight(1.4f));
        func.add(new Key(T_COMBO, "桌面").combo(VK_LWIN, 'D').weight(1.4f));
        func.add(new Key(T_COMBO, "关闭").combo(VK_CONTROL, 'W').weight(1.4f));
        // 第五行：回主键盘 + 方向键
        func.add(new Key(T_PAGE, "ABC").weight(2f).page(PAGE_MAIN));
        func.add(new Key(T_VK, "←").vk(VK_LEFT).repeat(true));
        func.add(new Key(T_VK, "↑").vk(VK_UP).repeat(true));
        func.add(new Key(T_VK, "↓").vk(VK_DOWN).repeat(true));
        func.add(new Key(T_VK, "→").vk(VK_RIGHT).repeat(true));
        pages.add(func);
        pageRows.add(new int[]{12, 5, 6, 7, 5});
    }

    // ---------------------------------------------------------------- 布局

    private List<Key> curKeys() {
        return pages.get(page);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        strip.layout(w, h);
        layoutKeys(w, h);
    }

    private void layoutKeys(int w, int h) {
        List<Key> keys = curKeys();
        int pad = dp(4);
        float availW = w - pad * 2;
        // 触控板模式下底部要给鼠标按键带留位置
        float availH = h - pad * 2 - (touchpadMode ? strip.height() : 0);

        // 每页的行数不一样（主键盘 5 行、符号页 4 行、功能页 5 行），
        // 行高按当页行数均分。
        int[] rowSizes = rowSizes();
        float rowH = availH / rowSizes.length;

        // 找出最宽的一行（权重和最大），所有行共用一个键宽基准，
        // 权重少行就居中，和电脑键盘短行居中的观感一致。
        float maxSum = 1f;
        int p = 0;
        for (int r = 0; r < rowSizes.length; r++) {
            float s = 0f;
            for (int i = 0; i < rowSizes[r]; i++) {
                s += keys.get(p + i).weight;
            }
            maxSum = Math.max(maxSum, s);
            p += rowSizes[r];
        }

        float keyW = availW / maxSum;
        p = 0;
        for (int r = 0; r < rowSizes.length; r++) {
            float rowSum = 0f;
            for (int i = 0; i < rowSizes[r]; i++) {
                rowSum += keys.get(p + i).weight;
            }
            float rowWidth = keyW * rowSum;
            float x = pad + (availW - rowWidth) / 2f;
            float y = pad + r * rowH;
            for (int i = 0; i < rowSizes[r]; i++) {
                Key k = keys.get(p + i);
                float kw = keyW * k.weight;
                k.rect.set(x, y, x + kw, y + rowH);
                x += kw;
            }
            p += rowSizes[r];
        }
    }

    private int[] rowSizes() {
        return pageRows.get(page);
    }

    // ---------------------------------------------------------------- 触摸

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (touchpadMode) {
            return onTouchPadMode(event);
        }
        // ---- 纯键盘模式：多指各自独立，滑出键面=取消，抬起=触发。
        //      修饰键按住不放 + 另一指按字母 ＝ 组合按动。
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                Key k = hit(event.getX(idx), event.getY(idx));
                if (k == null) {
                    return true;      // 落在键缝里：不当按键，也不挡别的手指
                }
                if (keyByPointer.indexOfValue(k) >= 0) {
                    return true;      // 同一个键已经被另一根手指按住
                }
                k.used = false;
                keyByPointer.put(id, k);
                if (isModifier(k)) {
                    setHeld(k, true);
                    notifyMods();
                } else if (k.repeat) {
                    repeatKey = k;
                    repeatId = id;
                    handler.postDelayed(repeatTick, 400);
                }
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                // 每根手指各自核对：滑出自己那个键面就取消（和实体键盘一样）
                for (int p = 0; p < event.getPointerCount(); p++) {
                    int id = event.getPointerId(p);
                    Key k = keyByPointer.get(id);
                    if (k == null) {
                        continue;
                    }
                    int idx = event.findPointerIndex(id);
                    if (idx < 0) {
                        continue;
                    }
                    if (!k.rect.contains(event.getX(idx), event.getY(idx))) {
                        dropKey(id, false);
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                Key k = keyByPointer.get(id);
                if (k == null) {
                    return true;
                }
                keyByPointer.remove(id);
                if (k == repeatKey) {
                    handler.removeCallbacks(repeatTick);
                    repeatKey = null;
                    repeatId = -1;
                }
                if (isModifier(k)) {
                    setHeld(k, false);
                    if (!k.used) {
                        modClick(k);       // 没参与过组合 → 单击语义
                    }
                    notifyMods();
                } else {
                    fireKey(k);            // 带着此刻生效的修饰键一起发
                }
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                cancelGesture();
                return true;

            default:
                return true;
        }
    }

    /** 取消某根手指按着的键（滑出键面 / 被打断），不触发动作。 */
    private void dropKey(int id, boolean fire) {
        Key k = keyByPointer.get(id);
        if (k == null) {
            return;
        }
        keyByPointer.remove(id);
        if (k == repeatKey) {
            handler.removeCallbacks(repeatTick);
            repeatKey = null;
            repeatId = -1;
        }
        if (isModifier(k)) {
            setHeld(k, false);
        }
        if (fire) {
            fireKey(k);
        }
        invalidate();
    }

    /**
     * 触控板模式（叠加模式）：键盘本身就是触摸区。
     *
     *   单指按住不动、快速抬起    ＝ 按下这个键（正常打字）
     *   单指滑动超过 slop         ＝ 移动光标（这次不算按键）
     *   一指按住修饰键 + 一指按键 ＝ 组合按动（Ctrl+C 这样打出来）
     *   双指上下滑               ＝ 滚轮
     *   底部鼠标按键带            ＝ 左 / 中 / 右 / 拖动 / 速度
     *
     * 关键点是"先当按键、越界改判"：落指时先记下命中哪个键，一旦手指
     * 滑过程序设定的 slop 就取消这个键、转成光标移动，抬手时不再触发 ——
     * 打字和划光标两种意图用同一个手势区分开，不用切模式。
     */
    private boolean onTouchPadMode(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float x = event.getX();
                float y = event.getY();
                int b = strip.hit(x, y);
                if (b != MouseStrip.NONE) {
                    stripPressed = b;
                    strip.setPressed(b);
                    invalidate();
                    if (b == MouseStrip.LEFT || b == MouseStrip.MID
                            || b == MouseStrip.RIGHT) {
                        mouseDown(b);
                    }
                    return true;
                }
                gestId = event.getPointerId(0);
                pressed = hit(x, y);
                gestActive = true;
                gesturing = false;
                gestDragSent = false;
                gestResync = false;
                gestStartX = x;
                gestStartY = y;
                gestLastX = x;
                gestLastY = y;
                gestRad = 0f;
                if (pressed == null) {
                    // 起手在键缝 / 空白处：这里没有"这是按键还是滑动"的歧义，
                    // 直接进入滑动，即滑即应（但轻点一下不出指令，避免误触）
                    gesturing = true;
                    invalidate();
                    return true;
                }
                pressed.used = false;
                if (isModifier(pressed)) {
                    setHeld(pressed, true);
                    notifyMods();
                } else if (pressed.repeat) {
                    // 退格 / 方向键按住连发：一旦滑动越界或进入组合，
                    // 连发会被撤掉，所以几种意图不会互相打扰
                    repeatKey = pressed;
                    repeatId = gestId;
                    handler.postDelayed(repeatTick, 400);
                }
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                // 第二根手指落下：第一指按着修饰键 → 组合按动；
                // 否则照旧转入滚轮。
                if (event.getPointerCount() == 2 && !comboActive && !scrolling) {
                    if (pressed != null && isModifier(pressed)) {
                        // 第一指按着修饰键：这一指落在普通键上就是"组合按动"；
                        // 落在修饰键 / 切页键 / 键缝里都忽略，不当滚轮
                        // （握持键盘时误滚比忽略更烦人）
                        Key k2 = hit(event.getX(1), event.getY(1));
                        if (k2 != null && !isModifier(k2)
                                && k2.type != T_PAGE) {
                            comboActive = true;
                            comboKey = k2;
                            comboId = event.getPointerId(1);
                            // 第一指不再当手势用（不移动光标、不连发）
                            handler.removeCallbacks(repeatTick);
                            repeatKey = null;
                            gesturing = false;
                            invalidate();
                        }
                        return true;
                    }
                    releaseFingerKey(false);
                    if (gestDragSent) {
                        mouseUp(MouseStrip.LEFT);
                        gestDragSent = false;
                    }
                    gesturing = false;
                    scrolling = true;
                    scrollBaseX = (event.getX(0) + event.getX(1)) / 2f;
                    scrollBaseY = (event.getY(0) + event.getY(1)) / 2f;
                    scrollAccX = 0f;
                    scrollAccY = 0f;
                    invalidate();
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (stripPressed != MouseStrip.NONE) {
                    return true;      // 按住鼠标按键中
                }
                if (comboActive) {
                    // 组合中：第二指滑出键面就取消这次组合
                    int idx = event.findPointerIndex(comboId);
                    if (idx < 0 || comboKey == null
                            || !comboKey.rect.contains(event.getX(idx),
                            event.getY(idx))) {
                        cancelCombo();
                        invalidate();
                        return true;
                    }
                    // 第一指划太远：当用户是"握住键盘时顺手带了一下"，
                    // 放弃修饰键、转回滑动，别把手指卡在组合里
                    int gi = event.findPointerIndex(gestId);
                    if (gi >= 0) {
                        float fx = event.getX(gi);
                        float fy = event.getY(gi);
                        if (dist(fx, fy, gestStartX, gestStartY)
                                > comboCancelPx) {
                            cancelCombo();
                            // 松掉这个被放弃的修饰键（否则抬手后它还亮着）
                            handler.removeCallbacks(repeatTick);
                            repeatKey = null;
                            if (pressed != null && isModifier(pressed)) {
                                setHeld(pressed, false);
                            }
                            pressed = null;
                            notifyMods();
                            gestResync = false;
                            gestLastX = fx;
                            gestLastY = fy;
                            gesturing = true;
                            if (kbdDrag && !gestDragSent) {
                                mouseDown(MouseStrip.LEFT);
                                gestDragSent = true;
                            }
                            invalidate();
                        }
                    }
                    return true;
                }
                if (scrolling) {
                    if (event.getPointerCount() >= 2) {
                        handleKbdScroll(event);
                    }
                    return true;
                }
                if (!gestActive) {
                    return true;
                }
                // 位移要按**自己那根手指**的相邻两帧算，不能默认 pointer 0，
                // 否则双指 scenario 下基准会跳
                int gi = event.findPointerIndex(gestId);
                if (gi < 0) {
                    return true;
                }
                float mx = event.getX(gi);
                float my = event.getY(gi);
                if (gestResync) {
                    // 组合 / 滚轮刚结束：这一帧只把基准挪到当前位置，
                    // 不然下一次 dx 会拿很久以前的坐标来算，光标瞬移一大段
                    gestLastX = mx;
                    gestLastY = my;
                    gestResync = false;
                    return true;
                }
                if (!gesturing) {
                    // 起手在键上：用**起手点到当前的直线距离**判越界，
                    // 不用累计路径长 —— 手指在键面上来回抖动（打字时的
                    // 正常现象）径向距离始终很小，不会误判成滑动
                    gestRad = dist(mx, my, gestStartX, gestStartY);
                    if (gestRad <= gestSlopPx) {
                        return true;      // 还在 slop 内：不动光标，保持按键态
                    }
                    gesturing = true;
                    releaseFingerKey(false);
                    if (kbdDrag && !gestDragSent) {
                        mouseDown(MouseStrip.LEFT);
                        gestDragSent = true;
                    }
                    // 滑动从"刚越过 slop 的这一点"起算：slop 内攒的
                    // 几像素不算位移，不然光标会先往前突一小步
                    gestLastX = mx;
                    gestLastY = my;
                }
                float dx = mx - gestLastX;
                float dy = my - gestLastY;
                gestLastX = mx;
                gestLastY = my;
                int sx = Math.round(dx * sensitivity);
                int sy = Math.round(dy * sensitivity);
                if ((sx != 0 || sy != 0) && sink != null) {
                    sink.onMove(sx, sy);
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                int upId = event.getPointerId(event.getActionIndex());
                if (stripPressed != MouseStrip.NONE) {
                    releaseStrip(event.getX(), event.getY());
                    return true;
                }
                if (comboActive && upId == comboId) {
                    // 组合的另一半抬起来：发组合
                    fireKey(comboKey);
                    comboActive = false;
                    comboKey = null;
                    comboId = -1;
                    gestResync = true;     // 第一指接着滑时先重置基准
                    return true;
                }
                if (comboActive && upId == gestId) {
                    // 修饰键那根手指先抬起来：组合作废，松修饰键
                    comboActive = false;
                    comboKey = null;
                    comboId = -1;
                    releaseFingerKey(false);
                    return true;
                }
                if (scrolling) {
                    scrolling = false;
                    invalidate();
                    return true;
                }
                gestActive = false;
                if (gesturing) {
                    if (gestDragSent) {
                        mouseUp(MouseStrip.LEFT);
                        gestDragSent = false;
                    }
                    gesturing = false;
                } else {
                    releaseFingerKey(true);
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                int upId = event.getPointerId(event.getActionIndex());
                if (stripPressed != MouseStrip.NONE) {
                    releaseStrip(-1f, -1f);
                }
                if (comboActive) {
                    if (upId == comboId) {
                        fireKey(comboKey);
                        comboActive = false;
                        comboKey = null;
                        comboId = -1;
                        gestResync = true; // 第一指接着滑时先重置基准
                        return true;
                    }
                    if (upId == gestId) {
                        comboActive = false;
                        comboKey = null;
                        comboId = -1;
                        releaseFingerKey(false);
                        return true;
                    }
                }
                if (scrolling) {
                    scrolling = false;
                }
                cancelGesture();
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                if (stripPressed != MouseStrip.NONE) {
                    releaseStrip(-1f, -1f);
                }
                cancelGesture();
                return true;

            default:
                return true;
        }
    }

    /** 触控板模式下的双指滚轮。 */
    private void handleKbdScroll(MotionEvent event) {
        float cx = (event.getX(0) + event.getX(1)) / 2f;
        float cy = (event.getY(0) + event.getY(1)) / 2f;
        scrollAccY += cy - scrollBaseY;
        scrollAccX += cx - scrollBaseX;
        scrollBaseX = cx;
        scrollBaseY = cy;
        if (sink == null) {
            return;
        }
        while (Math.abs(scrollAccY) >= WHEEL_STEP_PX) {
            int ticks = (int) (scrollAccY / WHEEL_STEP_PX);
            scrollAccY -= ticks * WHEEL_STEP_PX;
            sink.onWheel(-ticks * WHEEL_TICK, false);
        }
        while (Math.abs(scrollAccX) >= WHEEL_STEP_PX) {
            int ticks = (int) (scrollAccX / WHEEL_STEP_PX);
            scrollAccX -= ticks * WHEEL_STEP_PX;
            sink.onWheel(ticks * WHEEL_TICK, true);
        }
    }

    /**
     * 取消正在进行 / 尚未完成的组合：修饰键标记为"用过了"（抬手时不
     * 触发单击语义），并让第一指恢复滑动时先重置坐标基准。
     */
    private void cancelCombo() {
        comboActive = false;
        comboKey = null;
        comboId = -1;
        if (pressed != null) {
            pressed.used = true;
        }
        gestResync = true;
    }

    private static float dist(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /**
     * 触控板模式下某一根手指抬起来：fire=true 时触发它那个键
     * （修饰键走单击语义），false 表示划走 / 取消。
     */
    private void releaseFingerKey(boolean fire) {
        handler.removeCallbacks(repeatTick);
        repeatKey = null;
        Key k = pressed;
        pressed = null;
        gestActive = false;
        gestRad = 0f;
        gestResync = false;
        if (k != null) {
            if (isModifier(k)) {
                setHeld(k, false);
                if (fire && !k.used) {
                    modClick(k);
                }
                notifyMods();
            } else if (fire) {
                fireKey(k);
            }
            invalidate();
        }
    }

    /**
     * 全部收位：所有手指按着的键、按住 / 粘滞的修饰键、手势、连发、
     * 组合，一律取消，不触发任何动作。
     */
    private void cancelGesture() {
        handler.removeCallbacks(repeatTick);
        repeatKey = null;
        repeatId = -1;
        for (int i = 0; i < keyByPointer.size(); i++) {
            Key k = keyByPointer.valueAt(i);
            if (k != null && isModifier(k)) {
                setHeld(k, false);
            }
        }
        keyByPointer.clear();
        if (pressed != null && isModifier(pressed)) {
            setHeld(pressed, false);
        }
        pressed = null;
        gestActive = false;
        gesturing = false;
        gestRad = 0f;
        gestResync = false;
        scrolling = false;
        comboActive = false;
        comboKey = null;
        comboId = -1;
        if (gestDragSent) {
            mouseUp(MouseStrip.LEFT);
            gestDragSent = false;
        }
        notifyMods();
        invalidate();
    }

    /** 鼠标按键松手。负坐标表示被别的事件打断，开关类按键不触发。 */
    private void releaseStrip(float x, float y) {
        int b = stripPressed;
        stripPressed = MouseStrip.NONE;
        strip.setPressed(MouseStrip.NONE);
        invalidate();
        if (b == MouseStrip.LEFT || b == MouseStrip.MID || b == MouseStrip.RIGHT) {
            mouseUp(b);
        } else if (x >= 0 && strip.hit(x, y) == b) {
            if (b == MouseStrip.DRAG) {
                toggleDrag();
            } else if (b == MouseStrip.SPEED) {
                cycleSpeed();
            }
        }
    }

    private Key hit(float x, float y) {
        List<Key> keys = curKeys();
        for (int i = 0; i < keys.size(); i++) {
            if (keys.get(i).rect.contains(x, y)) {
                return keys.get(i);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 动作

    /**
     * 触发一个普通键。此刻按住 / 粘滞的修饰键都会一起组成组合键发出去：
     *
     *   Ctrl（按住）+ c        →  Ctrl+c
     *   Ctrl+Shift（按住）+ Esc →  Ctrl+Shift+Esc
     *   Shift（按住）+ a       →  直接发文本 "A"（上档字符走 Unicode 注入，
     *                              ! @ # 这类没有独立键码的符号也能正确处理）
     *   Ctrl+Shift（按住）+ 1  →  Ctrl+Shift+1（主键用未上档的 '1' 键码）
     *
     * 组合发完粘滞修饰键自动松；按住的不松（等手指抬起自然松）。
     */
    private void fireKey(Key k) {
        int[] mods = effectiveMods();
        switch (k.type) {
            case T_CHAR: {
                boolean shifted = false;
                boolean fnMod = false;
                for (int i = 0; i < mods.length; i++) {
                    if (mods[i] == VK_SHIFT) {
                        shifted = true;
                    } else {
                        fnMod = true;       // Ctrl / Alt / Win
                    }
                }
                String s = k.label;
                if (shifted && k.shiftLabel != null
                        && k.shiftLabel.length() > 0) {
                    s = k.shiftLabel;
                }
                if (fnMod) {
                    // 有 Ctrl/Alt/Win：走虚拟键组合，主键用未上档的键码
                    sink.onCombo(mods, vkOf(k.label));
                    markModsUsed();
                    clearStickyMods();
                } else if (shifted) {
                    // 只有 Shift：上档字符直接走文本注入
                    sink.onText(s);
                    markModsUsed();
                    if (shiftMode == SHIFT_ONCE) {
                        shiftMode = SHIFT_OFF;
                        notifyMods();
                    }
                } else if (sink != null) {
                    sink.onText(s);
                }
                break;
            }

            case T_VK:
            case T_BACK: {
                if (mods.length > 0) {
                    sink.onCombo(mods, k.vk);
                    markModsUsed();
                    clearStickyMods();
                } else if (sink != null) {
                    sink.onVkTap(k.vk);
                }
                break;
            }

            case T_COMBO:
                sink.onCombo(new int[]{k.mod}, k.comboKey);
                break;

            case T_PAGE:
                page = k.page;
                layoutKeys(getWidth(), getHeight());
                break;

            default:
                break;      // 修饰键在抬手逻辑里处理，不走这里
        }
        invalidate();
    }

    private static int vkOf(String s) {
        if (s == null || s.length() == 0) {
            return 0;
        }
        return Character.toUpperCase(s.charAt(0));
    }

    // ---------------------------------------------------------------- 绘制

    /** 这个键当前有没有被手指按着（含组合中的第二指）。 */
    private boolean isDown(Key k) {
        if (touchpadMode) {
            return k == pressed || k == comboKey;
        }
        for (int i = 0; i < keyByPointer.size(); i++) {
            if (keyByPointer.valueAt(i) == k) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        List<Key> keys = curKeys();
        for (int i = 0; i < keys.size(); i++) {
            Key k = keys.get(i);
            boolean down = isDown(k);

            boolean modOn = (k.type == T_MOD
                    && ((k.vk == VK_CONTROL && (ctrlOn || heldCtrl))
                    || (k.vk == VK_MENU && (altOn || heldAlt))))
                    || (k.type == T_SHIFT
                    && (shiftMode != SHIFT_OFF || heldShift))
                    || (k.type == T_VK && k.vk == VK_LWIN && heldWin);

            int bg;
            if (down) {
                bg = COL_PRESS;
            } else if (modOn) {
                bg = COL_ACTIVE;
            } else if (k.type == T_CHAR) {
                bg = COL_KEY;
            } else {
                bg = COL_SPECIAL;
            }
            paint.setColor(bg);
            float r = dp(6);
            canvas.drawRoundRect(k.rect, r, r, paint);

            // 文字（Shift 生效时键面显示上层符号）
            String text = k.show;
            if (k.type == T_CHAR && k.shiftLabel != null
                    && k.shiftLabel.length() > 0
                    && (shiftMode != SHIFT_OFF || heldShift)) {
                text = k.shiftLabel;
            }
            int color = (modOn && !down) || (k.type == T_SHIFT
                    && (shiftMode != SHIFT_OFF || heldShift))
                    ? Color.WHITE
                    : (k.type == T_CHAR ? COL_TEXT : COL_DIM);
            drawFit(canvas, text, k.rect, color);
        }
        // 触控板模式下，底部再画一排鼠标按键（叠在键盘上）
        if (touchpadMode) {
            strip.draw(canvas, getWidth(), getHeight(), this);
        }
    }

    private void drawFit(Canvas canvas, String text, RectF rect, int color) {
        if (text == null || text.length() == 0) {
            return;
        }
        paint.setColor(color);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setFakeBoldText(true);
        float size = Math.max(dp(12), rect.height() * 0.40f);
        paint.setTextSize(size);
        float maxW = rect.width() - dp(6);
        while (paint.measureText(text) > maxW && paint.getTextSize() > dp(9)) {
            paint.setTextSize(paint.getTextSize() - 1f);
        }
        Paint.FontMetrics fm = paint.getFontMetrics();
        float ty = rect.centerY() - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(text, rect.centerX(), ty, paint);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
