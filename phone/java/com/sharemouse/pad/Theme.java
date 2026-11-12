package com.sharemouse.pad;

/**
 * 跨端统一设计令牌（Design Tokens）。
 * 基线：网页端「深色蓝紫霓虹」风。手机 App 所有界面统一引用本类，禁止各自硬编码品牌色。
 * 与 DESIGN_TOKENS.md 保持一致。
 */
public final class Theme {
    // ---- 背景层级 ----
    public static final int BG       = 0xFF080B14;   // 页面/窗口最底
    public static final int BG_2     = 0xFF0D1324;   // 次级背景（输入框/凹陷）
    public static final int PANEL    = 0xFF121A30;   // 卡片/浮层
    public static final int PANEL_2  = 0xFF18223D;   // 卡片内分区/悬浮态
    public static final int LINE     = 0xFF243155;   // 边框/分割线

    // ---- 文本 ----
    public static final int TEXT     = 0xFFEAF0FF;
    public static final int MUTED    = 0xFF8B9AC0;
    public static final int DIM      = 0xFF5D6C92;

    // ---- 品牌主色 ----
    public static final int ACCENT   = 0xFF5B8CFF;   // 主色 亮蓝
    public static final int ACCENT_2 = 0xFF7C5CFF;   // 辅助色 紫

    // ---- 状态色 ----
    public static final int OK       = 0xFF3DDC97;
    public static final int WARN     = 0xFFFFD166;
    public static final int BAD      = 0xFFFF5470;

    // ---- 连接状态 ----
    public static final int OFF      = DIM;
    public static final int ON       = ACCENT;
    public static final int ING      = WARN;

    // ---- 普通按键按下（中性灰蓝，非品牌色，保留）----
    public static final int PRESS    = 0xFF3D5468;

    // ---- 手柄 ABXY（统一为网页同款）----
    public static final int A        = 0xFFFF6B81;   // 红
    public static final int B        = 0xFFFFC04D;   // 黄
    public static final int X        = 0xFF5B9CFF;   // 蓝
    public static final int Y        = 0xFF38C98D;   // 绿

    // ---- 摇杆球（非品牌色，保留视觉）----
    public static final int BALL     = 0xFF46617E;
    public static final int BALL_E   = 0xFF7B97B3;

    // ---- 多手柄玩家区分色（功能性，保持不变）----
    public static final int[] PLAYER = {0xFF4DA3FF, 0xFFFF7A59, 0xFF57D38C, 0xFFC58AFF};

    private Theme() {}
}
