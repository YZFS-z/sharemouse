package com.sharemouse.pad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

import java.util.HashSet;

/**
 * 手柄 —— 把手机变成电脑的手柄（设置面板的「布局」里切到手柄模式）。
 *
 * 布局（横竖屏都有一套参数，onSizeChanged 时重算）：
 *
 *   顶部一条   LB  LT        RB  RT          （肩键 / 扳机）
 *   左侧       左摇杆（大）  十字键            （竖屏时上下排，横屏左右排）
 *   右侧       ABXY 菱形    右摇杆（小，鼠标视角）
 *   底部       Back   Start   Home
 *
 * 按钮名和电脑端 pad.py 的 GAMEPAD_MAP 一一对应：
 *   a b x y lb rb lt rt back start home du dd dl dr
 *
 * 触摸规则（多指，每根手指按在哪个控件就归哪个控件管）：
 *   - 摇杆：DOWN 落在底座圆（命中区放宽 1.3 倍）里 → 该手指跟手推球，
 *     实时发轴值；抬手回中并发 (0,0)。推多深走多远（死区 0.08，
 *     电脑端还有一道 0.2 的兜底死区）。
 *   - 十字键：DOWN 定瓣，MOVE 滑到别瓣＝松开旧的按新的，UP 松开。
 *   - 普通按钮（ABXY/肩键/底部）：DOWN 按下（高亮），抬手才松 ——
 *     手指滑出键面不算松，和实体按键一样"按住不放"。
 *
 * 掉线 / 切布局时外部调 releaseAll()，把所有按住的键发一遍抬起，
 * 不会出现"按键卡住"。
 *
 * 视觉：深色蓝紫霓虹风，与网页版手柄（webpad_web）观感一致。
 */
public class GamepadView extends View {

    public interface Sink {
        /** 摇杆轴值：stick 0=左 1=右，x/y 取值 -1~1（已去死区）。 */
        void onAxis(int stick, float x, float y);

        /** 手柄按钮按下 / 抬起，button 见类注释。 */
        void onGamepad(String button, boolean down);
    }

    private static final float DEAD = 0.08f;      // 手机端小死区（防漂移）

    // 十字键四瓣 → 按钮名（索引 0..3 = 上下右左）
    // 顺序必须和 dpadDir 的返回值对齐：0=上 1=右 2=下 3=左。
    private static final String[] DPAD_NAMES = {"du", "dr", "dd", "dl"};

    private Sink sink;

    // ---- 控件几何（layoutControls 里算）
    private final float[] stickCX = new float[2];
    private final float[] stickCY = new float[2];
    private final float[] stickR = new float[2];
    private final float[] ballX = new float[2];
    private final float[] ballY = new float[2];
    private float dpadCX, dpadCY, dpadR;
    // 十字键四瓣：和 ABXY 一样的圆钮，菱形排布（上右下左）
    private final float[] dpadPX = new float[4];
    private final float[] dpadPY = new float[4];
    private float dpadPR;
    private final RectF[] dpadRects = new RectF[4];
    private float abCX, abCY, abR;
    private final RectF lbRect = new RectF(), ltRect = new RectF();
    private final RectF rbRect = new RectF(), rtRect = new RectF();
    private final RectF backRect = new RectF(), startRect = new RectF(), homeRect = new RectF();
    private final RectF aRect = new RectF(), bRect = new RectF(), xRect = new RectF(), yRect = new RectF();

    // ---- 触摸状态
    private final SparseArray<Integer> zoneOf = new SparseArray<Integer>();
    private final SparseArray<Integer> dpadOf = new SparseArray<Integer>();
    private final HashSet<String> downBtns = new HashSet<String>();

    // 每个按钮一个 rect + 名字 + 高亮色（画 + 命中共用一张表）
    private static final int Z_STICK_L = 0, Z_STICK_R = 1, Z_DPAD = 2;
    private static final int Z_LB = 3, Z_LT = 4, Z_RB = 5, Z_RT = 6;
    private static final int Z_A = 7, Z_B = 8, Z_X = 9, Z_Y = 10;
    private static final int Z_BACK = 11, Z_START = 12, Z_HOME = 13;

    // ---- 画笔
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);   // 按下辉光（临时设色）
    private final Paint ringP = new Paint(Paint.ANTI_ALIAS_FLAG);   // 摇杆外圈 halo

    // ---- 渐变画笔（layoutControls 时按几何构建，之后复用）
    private Paint bgL, bgR;                       // 背景蓝紫双辉光
    private final Paint[] sBase = new Paint[2];   // 摇杆底座径向渐变
    private final Paint[] knobP = new Paint[2];    // 摇杆球径向渐变（中心 0,0）
    private final float[] knobBr = new float[2];
    private Paint barP, barOnP;                    // 肩键/扳机 线性渐变
    private final Paint[] abxyP = new Paint[4];    // ABXY 径向渐变球
    private final int[] abxyGlow = {Theme.A, Theme.B, Theme.X, Theme.Y};
    private Paint dpadP;                           // 十字键渐变（中心 0,0）
    private Paint botP;                           // 底部键渐变（中心 0,0）

    private static final int COL_BG = Theme.BG;
    private static final int COL_EDGE = Theme.LINE;
    private static final int COL_TEXT = Theme.TEXT;
    private static final int COL_BALL_E = Theme.BALL_E;

    public GamepadView(Context context) {
        super(context);
        setBackgroundColor(COL_BG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(dp(1.5f));
        text.setColor(COL_TEXT);
        text.setTextSize(dp(13));
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        tick.setStyle(Paint.Style.STROKE);
        tick.setStrokeWidth(dp(1));
        tick.setColor(0x238FB8E1);
        glowP.setStyle(Paint.Style.FILL);
        ringP.setStyle(Paint.Style.FILL);
        ringP.setColor(0x80141E37);   // rgba(20,30,55,.5)
        for (int i = 0; i < 4; i++) {
            dpadRects[i] = new RectF();
        }
    }

    public void setSink(Sink sink) {
        this.sink = sink;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** 外部收键：切布局 / 掉线时把所有按住的按钮抬起、摇杆回中。 */
    public void releaseAll() {
        for (String name : new HashSet<String>(downBtns)) {
            if (sink != null) {
                sink.onGamepad(name, false);
            }
        }
        downBtns.clear();
        zoneOf.clear();
        dpadOf.clear();
        for (int i = 0; i < 2; i++) {
            ballX[i] = stickCX[i];
            ballY[i] = stickCY[i];
        }
        invalidate();
    }

    // ---------------------------------------------------------------- 布局

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutControls(w, h);
        buildShaders(w, h);
    }

    private void layoutControls(int w, int h) {
        boolean land = w > h;
        float minWH = Math.min(w, h);

        // ---- 肩键 / 扳机：顶部左右各两条
        float barH = Math.max(dp(40), h * 0.11f);
        float barW = Math.max(dp(64), w * 0.16f);
        float m = dp(8);
        float y0 = m;
        lbRect.set(m, y0, m + barW, y0 + barH);
        ltRect.set(lbRect.right + dp(4), y0, lbRect.right + dp(4) + barW * 0.82f, y0 + barH);
        rbRect.set(w - m - barW, y0, w - m, y0 + barH);
        rtRect.set(rbRect.left - dp(4) - barW * 0.82f, y0, rbRect.left - dp(4), y0 + barH);

        // ---- 底部：Back / Start / Home
        float botR = Math.max(dp(20), minWH * 0.055f);
        float botCY = h - Math.max(dp(26), h * 0.075f);
        float botDX = Math.max(dp(64), w * 0.19f);
        backRect.set(w / 2f - botDX - botR, botCY - botR,
                w / 2f - botDX + botR, botCY + botR);
        startRect.set(w / 2f - botR, botCY - botR, w / 2f + botR, botCY + botR);
        homeRect.set(w / 2f + botDX - botR, botCY - botR,
                w / 2f + botDX + botR, botCY + botR);

        // ---- 左摇杆 / 十字键 / 右摇杆 / ABXY
        float r = Math.max(dp(46), minWH * (land ? 0.185f : 0.15f));
        stickR[0] = r;
        stickR[1] = r * 0.72f;
        dpadR = r * 0.62f;
        abR = Math.max(dp(24), minWH * (land ? 0.082f : 0.072f));

        if (land) {
            // 横屏：左摇杆 / 十字键在左，右摇杆 / ABXY 在右，四者同高对称排开
            float midY = h * 0.62f;
            stickCX[0] = w * 0.15f;
            stickCY[0] = midY;
            dpadCX = w * 0.34f;
            dpadCY = midY;
            stickCX[1] = w * 0.66f;
            stickCY[1] = midY;
            abCX = w * 0.85f;
            abCY = midY;
        } else {
            // 竖屏：左摇杆在上、十字键在下；ABXY 在上、右摇杆在下
            stickCX[0] = w * 0.24f;
            stickCY[0] = h * 0.44f;
            dpadCX = w * 0.24f;
            dpadCY = h * 0.72f;
            stickCX[1] = w * 0.74f;
            stickCY[1] = h * 0.72f;
            abCX = w * 0.74f;
            abCY = h * 0.42f;
        }
        for (int i = 0; i < 2; i++) {
            ballX[i] = stickCX[i];
            ballY[i] = stickCY[i];
        }

        // ABXY 菱形：Y 上 X 左 B 右 A 下（Xbox 布局）
        float off = abR * 2.05f;
        putCircle(yRect, abCX, abCY - off, abR);
        putCircle(xRect, abCX - off, abCY, abR);
        putCircle(bRect, abCX + off, abCY, abR);
        putCircle(aRect, abCX, abCY + off, abR);

        // 十字键四瓣：同一套圆钮样式，菱形排布（上 右 下 左）
        dpadPR = dpadR * 0.42f;
        float doff = dpadR * 0.95f;
        dpadPX[0] = dpadCX;
        dpadPY[0] = dpadCY - doff;
        dpadPX[1] = dpadCX + doff;
        dpadPY[1] = dpadCY;
        dpadPX[2] = dpadCX;
        dpadPY[2] = dpadCY + doff;
        dpadPX[3] = dpadCX - doff;
        dpadPY[3] = dpadCY;
        for (int dir = 0; dir < 4; dir++) {
            putCircle(dpadRects[dir], dpadPX[dir], dpadPY[dir], dpadPR);
        }
    }

    /** 按几何构建所有渐变画笔（尺寸变化时在 layoutControls 之后调用）。 */
    private void buildShaders(int w, int h) {
        float maxd = Math.max(w, h);
        bgL = new Paint();
        bgL.setShader(new RadialGradient(w * 0.2f, h * 1.12f, maxd * 0.7f,
                0x245B8CFF, 0x005B8CFF, Shader.TileMode.CLAMP));
        bgR = new Paint();
        bgR.setShader(new RadialGradient(w * 0.82f, -h * 0.1f, maxd * 0.7f,
                0x247C5CFF, 0x007C5CFF, Shader.TileMode.CLAMP));

        for (int i = 0; i < 2; i++) {
            float r = stickR[i];
            sBase[i] = new Paint();
            sBase[i].setShader(new RadialGradient(stickCX[i], stickCY[i] - r * 0.1f, r * 1.05f,
                    0xFF1A2745, 0xFF0B1224, Shader.TileMode.CLAMP));
            float br = r * 0.42f;
            knobBr[i] = br;
            knobP[i] = new Paint();
            knobP[i].setShader(new RadialGradient(-br * 0.16f, -br * 0.32f, br * 1.08f,
                    0xFF6F8FD8, 0xFF1A2745, Shader.TileMode.CLAMP));
        }

        float y0 = lbRect.top, barH = lbRect.height();
        barP = new Paint();
        barP.setShader(new LinearGradient(0, y0, 0, y0 + barH,
                0xFF1B2743, 0xFF111A30, Shader.TileMode.CLAMP));
        barOnP = new Paint();
        barOnP.setShader(new LinearGradient(0, y0, 0, y0 + barH,
                0xFF3A63C0, 0xFF294A99, Shader.TileMode.CLAMP));

        int[] abLight = {0xFFFF6B81, 0xFFFFC04D, 0xFF5B9CFF, 0xFF38C98D};
        int[] abDark = {0xFFD33854, 0xFFD78A1E, 0xFF2F63C8, 0xFF178F65};
        RectF[] abRects = {aRect, bRect, xRect, yRect};
        for (int k = 0; k < 4; k++) {
            RectF rr = abRects[k];
            float cx = rr.centerX(), cy = rr.centerY(), rad = rr.width() / 2f;
            abxyP[k] = new Paint();
            abxyP[k].setShader(new RadialGradient(cx, cy - rad * 0.3f, rad * 1.15f,
                    abLight[k], abDark[k], Shader.TileMode.CLAMP));
        }

        dpadP = new Paint();
        dpadP.setShader(new RadialGradient(0, 0, dpadPR * 1.1f,
                0xFF22304F, 0xFF16213C, Shader.TileMode.CLAMP));
        botP = new Paint();
        botP.setShader(new RadialGradient(0, 0, backRect.width() / 2f * 1.1f,
                0xFF22304F, 0xFF16213C, Shader.TileMode.CLAMP));
    }

    private static void putCircle(RectF r, float cx, float cy, float rad) {
        r.set(cx - rad, cy - rad, cx + rad, cy + rad);
    }

    // ---------------------------------------------------------------- 绘制

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        canvas.drawColor(COL_BG);
        if (bgL != null) {
            canvas.drawRect(0, 0, w, h, bgL);
            canvas.drawRect(0, 0, w, h, bgR);
        }
        // 肩键 / 扳机
        drawBar(canvas, lbRect, "LB", Z_LB);
        drawBar(canvas, ltRect, "LT", Z_LT);
        drawBar(canvas, rbRect, "RB", Z_RB);
        drawBar(canvas, rtRect, "RT", Z_RT);
        // 底部三键
        drawRoundBtn(canvas, backRect, "◀", "back", Z_BACK, botP, Theme.ACCENT);
        drawRoundBtn(canvas, startRect, "≡", "start", Z_START, botP, Theme.ACCENT);
        drawRoundBtn(canvas, homeRect, "⊞", "home", Z_HOME, botP, Theme.ACCENT);
        // ABXY
        drawAbxy(canvas, aRect, "A", "a", Z_A, 0);
        drawAbxy(canvas, bRect, "B", "b", Z_B, 1);
        drawAbxy(canvas, xRect, "X", "x", Z_X, 2);
        drawAbxy(canvas, yRect, "Y", "y", Z_Y, 3);
        // 摇杆
        drawStick(canvas, 0);
        drawStick(canvas, 1);
        // 十字键
        drawDpad(canvas);
    }

    private void drawBar(Canvas c, RectF r, String label, int zone) {
        boolean on = isDown(zone, label);
        c.drawRoundRect(r, dp(8), dp(8), on ? barOnP : barP);
        stroke.setColor(COL_EDGE);
        c.drawRoundRect(r, dp(8), dp(8), stroke);
        drawCenter(c, label, r.centerX(), r.centerY(), on ? 0xFFFFFFFF : COL_TEXT);
    }

    private void drawRoundBtn(Canvas c, RectF r, String label, String name,
                              int zone, Paint fillPaint, int glowColor) {
        boolean on = isDown(zone, name);
        float cx = r.centerX(), cy = r.centerY(), rad = r.width() / 2f;
        if (on) {
            glowP.setColor((glowColor & 0x00FFFFFF) | 0x55000000);
            c.drawCircle(cx, cy, rad * 1.16f, glowP);
        }
        c.save();
        c.translate(cx, cy);
        c.drawCircle(0, 0, rad, fillPaint);
        c.restore();
        stroke.setColor(COL_EDGE);
        c.drawCircle(cx, cy, rad, stroke);
        drawCenter(c, label, cx, cy, on ? 0xFFFFFFFF : COL_TEXT);
    }

    private void drawAbxy(Canvas c, RectF r, String label, String name, int zone, int idx) {
        boolean on = isDown(zone, name);
        float cx = r.centerX(), cy = r.centerY(), rad = r.width() / 2f;
        if (on) {
            glowP.setColor((abxyGlow[idx] & 0x00FFFFFF) | 0x55000000);
            c.drawCircle(cx, cy, rad * 1.18f, glowP);
        }
        c.drawCircle(cx, cy, rad, abxyP[idx]);
        stroke.setColor(0x40FFFFFF);   // 轻微白边
        c.drawCircle(cx, cy, rad, stroke);
        drawCenter(c, label, cx, cy, on ? 0xFFFFFFFF : COL_TEXT);
    }

    private void drawStick(Canvas c, int i) {
        float cx = stickCX[i], cy = stickCY[i], r = stickR[i];
        // 外圈 halo
        c.drawCircle(cx, cy, r + dp(7), ringP);
        // 底座渐变
        if (sBase[i] != null) {
            c.drawCircle(cx, cy, r, sBase[i]);
        }
        stroke.setColor(COL_EDGE);
        c.drawCircle(cx, cy, r, stroke);
        // 十字刻度
        c.drawLine(cx - r * 0.55f, cy, cx + r * 0.55f, cy, tick);
        c.drawLine(cx, cy - r * 0.55f, cx, cy + r * 0.55f, tick);
        // 球（推到底时描边变亮 + 辉光）
        float br = knobBr[i];
        float bx = ballX[i], by = ballY[i];
        boolean pushed = Math.abs(bx - cx) + Math.abs(by - cy) > r * 0.15f;
        if (pushed) {
            glowP.setColor(0x335B8CFF);
            c.drawCircle(bx, by, br * 1.5f, glowP);
        }
        c.save();
        c.translate(bx, by);
        if (knobP[i] != null) {
            c.drawCircle(0, 0, br, knobP[i]);
        }
        c.restore();
        stroke.setColor(pushed ? 0xFFAFC6DD : COL_BALL_E);
        c.drawCircle(bx, by, br, stroke);
    }

    // 十字键四瓣的专属色（上 右 下 左）—— 和 ABXY 一样圆钮 + 彩色按下
    private static final int[] DPAD_COLORS = {Theme.ACCENT, Theme.A, Theme.Y, Theme.B};
    private static final String[] DPAD_GLYPHS = {"▲", "▶", "▼", "◀"};

    private void drawDpad(Canvas c) {
        for (int dir = 0; dir < 4; dir++) {
            boolean on = false;
            for (int i = 0; i < dpadOf.size(); i++) {
                if (dpadOf.valueAt(i) == dir) {
                    on = true;
                    break;
                }
            }
            float cx = dpadRects[dir].centerX(), cy = dpadRects[dir].centerY();
            float rad = dpadRects[dir].width() / 2f;
            if (on) {
                glowP.setColor((DPAD_COLORS[dir] & 0x00FFFFFF) | 0x55000000);
                c.drawCircle(cx, cy, rad * 1.16f, glowP);
            }
            c.save();
            c.translate(cx, cy);
            c.drawCircle(0, 0, rad, dpadP);
            c.restore();
            stroke.setColor(COL_EDGE);
            c.drawCircle(cx, cy, rad, stroke);
            drawCenter(c, DPAD_GLYPHS[dir], cx, cy, on ? 0xFFFFFFFF : COL_TEXT);
        }
    }

    private void drawCenter(Canvas c, String s, float cx, float cy, int color) {
        text.setColor(color);
        Paint.FontMetrics fm = text.getFontMetrics();
        c.drawText(s, cx, cy - (fm.ascent + fm.descent) / 2f, text);
    }

    private boolean isDown(int zone, String name) {
        for (int i = 0; i < zoneOf.size(); i++) {
            if (zoneOf.valueAt(i) == zone) {
                return true;
            }
        }
        return downBtns.contains(name);
    }

    // ---------------------------------------------------------------- 触摸

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int idx = event.getActionIndex();
                int pid = event.getPointerId(idx);
                int zone = hitZone(event.getX(idx), event.getY(idx));
                if (zone == Z_STICK_L || zone == Z_STICK_R) {
                    zoneOf.put(pid, zone);
                    dragStick(pid, zone, event.getX(idx), event.getY(idx));
                } else if (zone == Z_DPAD) {
                    int dir = dpadDir(event.getX(idx), event.getY(idx));
                    if (dir >= 0) {
                        zoneOf.put(pid, zone);
                        dpadOf.put(pid, dir);
                        press(DPAD_NAMES[dir], true);
                    }
                } else if (zone >= 0) {
                    zoneOf.put(pid, zone);
                    press(zoneName(zone), true);
                }
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int pid = event.getPointerId(i);
                    int zone = zoneOf.get(pid, -1);
                    if (zone == Z_STICK_L || zone == Z_STICK_R) {
                        dragStick(pid, zone, event.getX(i), event.getY(i));
                    } else if (zone == Z_DPAD) {
                        int dir = dpadDir(event.getX(i), event.getY(i));
                        int old = dpadOf.get(pid, -1);
                        if (dir != old) {
                            if (old >= 0) {
                                press(DPAD_NAMES[old], false);
                            }
                            if (dir >= 0) {
                                press(DPAD_NAMES[dir], true);
                            }
                            dpadOf.put(pid, dir);
                        }
                    }
                    // 普通按钮：按住不松，滑动不管
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int idx = event.getActionIndex();
                releaseFinger(event.getPointerId(idx));
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                return true;

            default:
                return true;
        }
    }

    private void releaseFinger(int pid) {
        int zone = zoneOf.get(pid, -1);
        if (zone == Z_STICK_L || zone == Z_STICK_R) {
            int i = zone - Z_STICK_L;
            ballX[i] = stickCX[i];
            ballY[i] = stickCY[i];
            if (sink != null) {
                sink.onAxis(i, 0f, 0f);
            }
        } else if (zone == Z_DPAD) {
            int dir = dpadOf.get(pid, -1);
            if (dir >= 0) {
                press(DPAD_NAMES[dir], false);
            }
            dpadOf.delete(pid);
        } else if (zone >= 0) {
            press(zoneName(zone), false);
        }
        zoneOf.delete(pid);
        invalidate();
    }

    /** 摇杆跟手：球限制在底座半径内，归一化后发轴值（去死区）。 */
    private void dragStick(int pid, int zone, float x, float y) {
        int i = zone - Z_STICK_L;
        float cx = stickCX[i], cy = stickCY[i], r = stickR[i];
        float dx = x - cx, dy = y - cy;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len > r) {
            dx *= r / len;
            dy *= r / len;
        }
        ballX[i] = cx + dx;
        ballY[i] = cy + dy;
        float nx = dx / r, ny = dy / r;
        if (Math.abs(nx) < DEAD) {
            nx = 0f;
        }
        if (Math.abs(ny) < DEAD) {
            ny = 0f;
        }
        if (sink != null) {
            sink.onAxis(i, nx, ny);
        }
        invalidate();
    }

    private void press(String name, boolean down) {
        if (down) {
            if (!downBtns.add(name)) {
                return;                      // 已经按着，幂等
            }
        } else {
            if (!downBtns.remove(name)) {
                return;
            }
        }
        if (sink != null) {
            sink.onGamepad(name, down);
        }
    }

    /** 命中等效：摇杆命中区放宽到 1.3 倍半径（手指粗、屏幕小）。 */
    private int hitZone(float x, float y) {
        if (lbRect.contains(x, y)) {
            return Z_LB;
        }
        if (ltRect.contains(x, y)) {
            return Z_LT;
        }
        if (rbRect.contains(x, y)) {
            return Z_RB;
        }
        if (rtRect.contains(x, y)) {
            return Z_RT;
        }
        if (near(x, y, backRect.centerX(), backRect.centerY(),
                backRect.width() / 2f)) {
            return Z_BACK;
        }
        if (near(x, y, startRect.centerX(), startRect.centerY(),
                startRect.width() / 2f)) {
            return Z_START;
        }
        if (near(x, y, homeRect.centerX(), homeRect.centerY(),
                homeRect.width() / 2f)) {
            return Z_HOME;
        }
        if (near(x, y, aRect.centerX(), aRect.centerY(), aRect.width() / 2f)) {
            return Z_A;
        }
        if (near(x, y, bRect.centerX(), bRect.centerY(), bRect.width() / 2f)) {
            return Z_B;
        }
        if (near(x, y, xRect.centerX(), xRect.centerY(), xRect.width() / 2f)) {
            return Z_X;
        }
        if (near(x, y, yRect.centerX(), yRect.centerY(), yRect.width() / 2f)) {
            return Z_Y;
        }
        if (near(x, y, stickCX[0], stickCY[0], stickR[0] * 1.3f)) {
            return Z_STICK_L;
        }
        if (near(x, y, stickCX[1], stickCY[1], stickR[1] * 1.3f)) {
            return Z_STICK_R;
        }
        if (dpadDir(x, y) >= 0) {
            return Z_DPAD;
        }
        return -1;
    }

    /** 十字键瓣判定：0=上 1=右 2=下 3=左，圆钮之间自然形成死区。 */
    private int dpadDir(float x, float y) {
        for (int dir = 0; dir < 4; dir++) {
            if (near(x, y, dpadPX[dir], dpadPY[dir], dpadPR)) {
                return dir;
            }
        }
        return -1;
    }

    private static boolean near(float x, float y, float cx, float cy, float r) {
        float dx = x - cx, dy = y - cy;
        return dx * dx + dy * dy <= r * r;
    }

    private static String zoneName(int zone) {
        switch (zone) {
            case Z_A:
                return "a";
            case Z_B:
                return "b";
            case Z_X:
                return "x";
            case Z_Y:
                return "y";
            case Z_LB:
                return "lb";
            case Z_RB:
                return "rb";
            case Z_LT:
                return "lt";
            case Z_RT:
                return "rt";
            case Z_BACK:
                return "back";
            case Z_START:
                return "start";
            case Z_HOME:
                return "home";
            default:
                return "";
        }
    }
}
