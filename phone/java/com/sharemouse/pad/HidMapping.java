package com.sharemouse.pad;

import java.util.Set;

/**
 * 网页手柄状态 → HID Gamepad 输入的纯逻辑层（不依赖 Android，可在 JVM 里单测）。
 *
 * 目标键位表是 /system/usr/keylayout/Generic.kl：
 *   key 304 BUTTON_A / 305 BUTTON_B / 307 BUTTON_X / 308 BUTTON_Y
 *   key 310 BUTTON_L1 / 311 BUTTON_R1 / 312 BUTTON_L2 / 313 BUTTON_R2
 *   key 314 BUTTON_SELECT / 315 BUTTON_START / 316 BUTTON_MODE
 *   key 317 BUTTON_THUMBL / 318 BUTTON_THUMBR
 * HID 的 button usage 1..16 依次对应 Linux 键码 0x130..0x13f，因此
 * bit = keycode - 0x130。（0x132 / 0x135 是 BTN_C / BTN_Z，没有标准手柄键。）
 *
 * 轴：X/Y 左摇杆，Z/RZ 右摇杆，RX/RY 扳机，HAT0X/HAT0Y 十字键。
 * 输出是 sm_uhid helper 的一行 stdin 命令：
 *   S <lx> <ly> <rx> <ry> <lt> <rt> <buttonMask> <hat>
 */
public final class HidMapping {

    private HidMapping() { }

    public static final int BTN_A       = 1 << 0;   // 0x130 BUTTON_A
    public static final int BTN_B       = 1 << 1;   // 0x131 BUTTON_B
    public static final int BTN_X       = 1 << 3;   // 0x133 BUTTON_X
    public static final int BTN_Y       = 1 << 4;   // 0x134 BUTTON_Y
    public static final int BTN_L1      = 1 << 6;   // 0x136 BUTTON_L1
    public static final int BTN_R1      = 1 << 7;   // 0x137 BUTTON_R1
    public static final int BTN_L2      = 1 << 8;   // 0x138 BUTTON_L2
    public static final int BTN_R2      = 1 << 9;   // 0x139 BUTTON_R2
    public static final int BTN_SELECT  = 1 << 10;  // 0x13a BUTTON_SELECT
    public static final int BTN_START   = 1 << 11;  // 0x13b BUTTON_START
    public static final int BTN_MODE    = 1 << 12;  // 0x13c BUTTON_MODE
    public static final int BTN_THUMBL  = 1 << 13;  // 0x13d BUTTON_THUMBL
    public static final int BTN_THUMBR  = 1 << 14;  // 0x13e BUTTON_THUMBR

    /** 网页按钮名 → HID button bit。未知键（例如自定义键）忽略，不影响其它按钮。 */
    public static int buttonMask(Set<String> down) {
        if (down == null || down.isEmpty()) return 0;
        int m = 0;
        if (down.contains("a")) m |= BTN_A;
        if (down.contains("b")) m |= BTN_B;
        if (down.contains("x")) m |= BTN_X;
        if (down.contains("y")) m |= BTN_Y;
        if (down.contains("l1")) m |= BTN_L1;
        if (down.contains("r1")) m |= BTN_R1;
        if (down.contains("l2")) m |= BTN_L2;
        if (down.contains("r2")) m |= BTN_R2;
        if (down.contains("select")) m |= BTN_SELECT;
        if (down.contains("start")) m |= BTN_START;
        if (down.contains("home")) m |= BTN_MODE;
        return m;
    }

    /** HID hat switch：0=回中(null)，1=上，2=右上，3=右，4=右下，5=下，6=左下，7=左，8=左上。 */
    public static int hat(Set<String> down) {
        if (down == null || down.isEmpty()) return 0;
        boolean u = down.contains("up");
        boolean r = down.contains("right");
        boolean d = down.contains("down");
        boolean l = down.contains("left");
        if (u && r) return 2;
        if (r && d) return 4;
        if (d && l) return 6;
        if (l && u) return 8;
        if (u) return 1;
        if (r) return 3;
        if (d) return 5;
        if (l) return 7;
        return 0;
    }

    /** -1..1 → helper 用的 -32768..32767。 */
    public static int axis(float v) {
        if (v < -1f) v = -1f;
        if (v > 1f) v = 1f;
        return (int) Math.round(v * 32767.0);
    }

    /** 扳机是按钮（网页没有模拟量），按下给满、松开归零。 */
    public static int trigger(Set<String> down, String key) {
        return (down != null && down.contains(key)) ? 255 : 0;
    }

    /** 生成 helper 的一行 stdin 命令，末尾必须带换行。 */
    public static String command(float lx, float ly, float rx, float ry, Set<String> down) {
        return "S " + axis(lx) + " " + axis(ly) + " " + axis(rx) + " " + axis(ry)
                + " " + trigger(down, "l2") + " " + trigger(down, "r2")
                + " " + buttonMask(down) + " " + hat(down) + "\n";
    }
}
