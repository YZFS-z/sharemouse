package com.sharemouse.pad;

import android.content.Context;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

/**
 * 触摸区 —— 一块没有绘制内容的自定义 View，专门用来处理手势。
 *
 * 手势约定（尽量贴近笔记本触摸板的手感）：
 *
 *   单指滑动          移动光标（相对位移）
 *   轻点（又短又稳）   左键单击
 *   长按（坚持不动）   右键单击
 *   双指上下滑        滚轮
 *   「按住拖动」模式下  单指＝左键按住不放
 *
 * 底部还有一排鼠标按键（左 / 中 / 右 / 拖动 / 速度），画在触摸区上，
 * 点按键、划光标都在同一块地方完成。
 *
 * 两个容易踩的坑：
 *  - 位移必须在**report.raw 坐标相邻两帧**之间算，不能拿初始点减当前点，
 *    否则滑动累计会被重复计算，光标越滑越快。
 *  - 多次 MOVE 之间即使某个手指离开了也会收到 ACTION_MOVE，必须自己维护
 *    "现在到底是第几个手指在下"，否则会在单指 / 双指之间来回跳。
 */
public class PadView extends View implements MouseStrip.Host {

    public interface Sink {
        void move(int dx, int dy);
        void button(int b, boolean down);
        void wheel(int delta, boolean horizontal);
    }

    private static final long TAP_MAX_MS = 220;
    private static final float TAP_SLOP = 14f;
    private static final long LONG_PRESS_MS = 420;
    private static final float WHEEL_STEP_PX = 26f;   // 手指滑这么多算一格
    private static final int WHEEL_TICK = 120;        // Windows 一格的标准增量

    private static final float[] SENS = {1.0f, 1.6f, 2.4f, 3.4f};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            longPressed = true;
            sink.button(1, true);
            sink.button(1, false);
        }
    };

    private Sink sink;
    private float sensitivity = 1.6f;
    private boolean dragMode = false;
    private int sensIndex = 1;

    // 底部鼠标按键带（左/中/右/拖动/速度）
    private final MouseStrip strip = new MouseStrip();
    private int stripPressed = MouseStrip.NONE;

    private boolean tracking = false;
    private int pointerId = -1;
    private float lastX, lastY;
    private float downX, downY;
    private long downTime;
    private long totalMovement;
    private boolean longPressed = false;
    private boolean sentButtonDown = false;

    private boolean scrolling = false;
    private float scrollBaseX, scrollBaseY;
    private float scrollAccumY, scrollAccumX;

    public PadView(Context context) {
        super(context);
        setFocusable(true);
        setBackgroundColor(Theme.BG);
        strip.setDensity(getResources().getDisplayMetrics().density);
    }

    public void setSink(Sink sink) {
        this.sink = sink;
    }

    public void setSensitivity(float s) {
        this.sensitivity = s;
    }

    public void setDragMode(boolean on) {
        this.dragMode = on;
        if (!on && sentButtonDown) {
            sink.button(0, false);
            sentButtonDown = false;
        }
    }

    // ---- MouseStrip.Host：底部那一排鼠标按键

    @Override
    public void mouseDown(int b) {
        if (sink != null) {
            sink.button(b, true);
        }
    }

    @Override
    public void mouseUp(int b) {
        if (sink != null) {
            sink.button(b, false);
        }
    }

    @Override
    public void toggleDrag() {
        dragMode = !dragMode;
        if (!dragMode && sentButtonDown) {
            if (sink != null) {
                sink.button(0, false);
            }
            sentButtonDown = false;
        }
    }

    @Override
    public void cycleSpeed() {
        sensIndex = (sensIndex + 1) % SENS.length;
        sensitivity = SENS[sensIndex];
    }

    @Override
    public boolean dragOn() {
        return dragMode;
    }

    @Override
    public int speedIndex() {
        return sensIndex;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        strip.layout(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        strip.draw(canvas, getWidth(), getHeight(), this);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // 先看是不是落在底部鼠标按键上：落在带子里就只当按键，
                // 不启动触摸板手势，免得一动光标按键也跟着亮。
                int b = strip.hit(event.getX(), event.getY());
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
                startSingle(event, 0);
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.getPointerCount() == 2 && tracking && !scrolling) {
                    // 第二个手指落下 —— 取消正在进行的单指手势，转入滚轮模式
                    cancelTapWindow();
                    scrolling = true;
                    scrollBaseX = event.getX(0) + event.getX(1);
                    scrollBaseY = event.getY(0) + event.getY(1);
                    scrollBaseX /= 2f;
                    scrollBaseY /= 2f;
                    scrollAccumX = 0f;
                    scrollAccumY = 0f;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (stripPressed != MouseStrip.NONE) {
                    return true;      // 按住按键中，不当手势
                }
                if (scrolling && event.getPointerCount() >= 2) {
                    handleScroll(event);
                    return true;
                }
                if (tracking) {
                    int index = event.findPointerIndex(pointerId);
                    if (index < 0) {
                        return true;
                    }
                    float x = event.getX(index);
                    float y = event.getY(index);
                    float dx = x - lastX;
                    float dy = y - lastY;
                    lastX = x;
                    lastY = y;
                    totalMovement += Math.round(Math.abs(dx) + Math.abs(dy));

                    if (dragMode && !sentButtonDown) {
                        sink.button(0, true);
                        sentButtonDown = true;
                    }
                    int sx = Math.round(dx * sensitivity);
                    int sy = Math.round(dy * sensitivity);
                    if (sx != 0 || sy != 0) {
                        sink.move(sx, sy);
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
                if (stripPressed != MouseStrip.NONE) {
                    releaseStrip(event.getX(), event.getY());
                    return true;
                }
                if (tracking) {
                    boolean wasTap = !longPressed
                            && (System.currentTimeMillis() - downTime) <= TAP_MAX_MS
                            && totalMovement <= TAP_SLOP;
                    cancelTapWindow();
                    if (dragMode && sentButtonDown) {
                        sink.button(0, false);
                        sentButtonDown = false;
                    } else if (wasTap) {
                        sink.button(0, true);
                        sink.button(0, false);
                    }
                    endAll();
                } else if (scrolling) {
                    endAll();
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                // 多指里的一个抬起来：剩下的那个手指不再接着算位移，
                // 免得坐标基准突然跳一大段。
                if (stripPressed != MouseStrip.NONE) {
                    releaseStrip(-1f, -1f);   // 被打断：直接抬起，不算点击
                }
                endAll();
                return true;

            case MotionEvent.ACTION_CANCEL:
                cancelTapWindow();
                if (stripPressed != MouseStrip.NONE) {
                    releaseStrip(-1f, -1f);
                }
                if (sentButtonDown) {
                    sink.button(0, false);
                    sentButtonDown = false;
                }
                endAll();
                return true;

            default:
                return true;
        }
    }

    /**
     * 鼠标按键松手。x/y 是抬起时的坐标，传负数表示"被别的事件打断"，
     * 那种情况下开关类按键不触发，避免误切。
     */
    private void releaseStrip(float x, float y) {
        int b = stripPressed;
        stripPressed = MouseStrip.NONE;
        strip.setPressed(MouseStrip.NONE);
        invalidate();
        if (b == MouseStrip.LEFT || b == MouseStrip.MID || b == MouseStrip.RIGHT) {
            // 无论滑到哪都抬起 —— 宁可多点一次，不能把鼠标键卡在按住状态
            mouseUp(b);
        } else if (x >= 0 && strip.hit(x, y) == b) {
            if (b == MouseStrip.DRAG) {
                toggleDrag();
            } else if (b == MouseStrip.SPEED) {
                cycleSpeed();
            }
        }
    }

    private void startSingle(MotionEvent event, int index) {
        pointerId = event.getPointerId(index);
        lastX = event.getX(index);
        lastY = event.getY(index);
        downX = lastX;
        downY = lastY;
        downTime = System.currentTimeMillis();
        totalMovement = 0;
        longPressed = false;
        tracking = true;
        scrolling = false;
        handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
    }

    private void handleScroll(MotionEvent event) {
        float cx = (event.getX(0) + event.getX(1)) / 2f;
        float cy = (event.getY(0) + event.getY(1)) / 2f;
        scrollAccumY += cy - scrollBaseY;
        scrollAccumX += cx - scrollBaseX;
        scrollBaseX = cx;
        scrollBaseY = cy;

        while (Math.abs(scrollAccumY) >= WHEEL_STEP_PX) {
            int ticks = (int) (scrollAccumY / WHEEL_STEP_PX);
            scrollAccumY -= ticks * WHEEL_STEP_PX;
            sink.wheel(-ticks * WHEEL_TICK, false);
        }
        while (Math.abs(scrollAccumX) >= WHEEL_STEP_PX) {
            int ticks = (int) (scrollAccumX / WHEEL_STEP_PX);
            scrollAccumX -= ticks * WHEEL_STEP_PX;
            sink.wheel(ticks * WHEEL_TICK, true);
        }
    }

    private void cancelTapWindow() {
        handler.removeCallbacks(longPressRunnable);
    }

    private void endAll() {
        tracking = false;
        scrolling = false;
        pointerId = -1;
        longPressed = false;
        totalMovement = 0;
    }
}
