package com.sharemouse.pad;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * 触摸板 / 键盘底部那一排鼠标按键：
 *
 *     左      中      右      ……      拖动    速度
 *
 * 左 / 中 / 右是"按住"语义：手指按下＝鼠标键按下，松手＝抬起，
 * 快速点一下自然就是单击，按住不放就能拖着东西走（拖窗口、拖选区）。
 * 拖动是开关（点亮后单指滑动时左键一直按住），速度四档循环。
 *
 * 画在控件最底部一条半透明带子上，命中检测放在手势之前 ——
 * 落在带子里的触摸不算触摸板手势，不会一边移动光标一边触发按键。
 */
class MouseStrip {

    static final int NONE = -1;
    static final int LEFT = 0;
    static final int RIGHT = 1;
    static final int MID = 2;
    static final int DRAG = 3;
    static final int SPEED = 4;

    interface Host {
        void mouseDown(int b);

        void mouseUp(int b);

        void toggleDrag();

        void cycleSpeed();

        boolean dragOn();

        int speedIndex();
    }

    private final RectF rLeft = new RectF();
    private final RectF rMid = new RectF();
    private final RectF rRight = new RectF();
    private final RectF rDrag = new RectF();
    private final RectF rSpeed = new RectF();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float density = 3f;
    private int stripH = 0;
    private int pressed = NONE;

    void setDensity(float d) {
        this.density = d;
    }

    int height() {
        return stripH;
    }

    void setPressed(int b) {
        this.pressed = b;
    }

    /** 按当前尺寸重排五个按键的位置。 */
    void layout(int w, int h) {
        stripH = (int) (46 * density);
        float m = 6 * density;
        float bw = 52 * density;
        float bh = stripH - 2 * m;
        float top = h - stripH + m;
        float x = m;
        rLeft.set(x, top, x + bw, top + bh);
        x += bw + m;
        rMid.set(x, top, x + bw, top + bh);
        x += bw + m;
        rRight.set(x, top, x + bw, top + bh);
        rSpeed.set(w - m - bw, top, w - m, top + bh);
        rDrag.set(rSpeed.left - m - bw, top, rSpeed.left - m, top + bh);
    }

    /** 命中哪个按键，没中就 NONE。 */
    int hit(float x, float y) {
        if (rLeft.contains(x, y)) {
            return LEFT;
        }
        if (rMid.contains(x, y)) {
            return MID;
        }
        if (rRight.contains(x, y)) {
            return RIGHT;
        }
        if (rDrag.contains(x, y)) {
            return DRAG;
        }
        if (rSpeed.contains(x, y)) {
            return SPEED;
        }
        return NONE;
    }

    void draw(Canvas c, int w, int h, Host host) {
        // 半透明底带，和上面的触摸区有个隐约的分界
        paint.setColor(0x55080B14);
        c.drawRect(0, h - stripH, w, h, paint);
        button(c, rLeft, "左", pressed == LEFT);
        button(c, rMid, "中", pressed == MID);
        button(c, rRight, "右", pressed == RIGHT);
        button(c, rDrag, "拖动", pressed == DRAG || host.dragOn());
        button(c, rSpeed, "速" + (host.speedIndex() + 1), pressed == SPEED);
    }

    private void button(Canvas c, RectF r, String label, boolean active) {
        float rad = 8 * density;
        paint.setColor(active ? 0xCC5B8CFF : 0x9918223D);
        c.drawRoundRect(r, rad, rad, paint);
        paint.setColor(0x33FFFFFF);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1f);
        c.drawRoundRect(r, rad, rad, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(active ? Color.WHITE : Theme.TEXT);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setFakeBoldText(true);
        paint.setTextSize(Math.min(r.height() * 0.42f, 13 * density));
        Paint.FontMetrics fm = paint.getFontMetrics();
        float ty = r.centerY() - (fm.ascent + fm.descent) / 2f;
        c.drawText(label, r.centerX(), ty, paint);
    }
}
