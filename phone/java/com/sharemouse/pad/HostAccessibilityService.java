package com.sharemouse.pad;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.List;

/**
 * 免 root 注入后端：用系统无障碍服务的 dispatchGesture 合成多指手势。
 *
 * 用户在「设置 → 无障碍 → ShareMouse Pad」里打开开关后，本服务被系统绑定，
 * 就可以向任意 App（包括游戏）注入触摸。手柄的每个按钮／摇杆各占一个
 * Stroke，同一个 GestureDescription 里发出去就是真正的多指同时按。
 *
 * 限制：Android 的手势是「一段有时长的动作」，没有「一直按住」的原语，
 * 所以这里每 90ms 重发一次当前快照来维持按住。绝大多数触屏游戏能接受，
 * 但对按下时机极敏感的游戏会有轻微抖动；有 root 时优先用 RootSink。
 */
public class HostAccessibilityService extends AccessibilityService {

    private static volatile HostAccessibilityService instance;
    public static boolean isActive() { return instance != null; }

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override public void onInterrupt() { }

    /** 供控制面板判断 / 拉起系统设置用。 */
    public static void openSettings(android.content.Context ctx) {
        try {
            android.content.Intent i = new android.content.Intent(
                    android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- Sink

    public static class A11ySink implements HostInjector.Sink {
        private final RootSink.Counter counter;
        private volatile List<float[]> taps = new ArrayList<float[]>();
        private volatile float[] lj, rj;
        private volatile boolean alive;
        private Thread ticker;

        public A11ySink(int w, int h, RootSink.Counter counter) {
            this.counter = counter;
        }

        @Override public boolean ready() { return isActive(); }
        @Override public String name() { return "无障碍 · 多指手势（免 root）"; }

        @Override public synchronized void hold(List<float[]> points,
                                                 float[] left, float[] right) {
            taps = new ArrayList<float[]>(points);
            lj = left;
            rj = right;
            if (!alive && ready()) startTicker();
            dispatch();
        }

        @Override public void key(int code) {
            HostAccessibilityService s = instance;
            if (s == null) return;
            if (code == 3) s.performGlobalAction(GLOBAL_ACTION_HOME);
            else if (code == 4) s.performGlobalAction(GLOBAL_ACTION_BACK);
            else if (code == 187) s.performGlobalAction(GLOBAL_ACTION_RECENTS);
            counter.onInject();
        }

        /** 无障碍没有向任意输入框写文本的通用办法，交给控制面板提示。 */
        @Override public void tap(float x, float y, long durationMs) {
            HostAccessibilityService s = instance;
            if (s == null) return;
            Path path = new Path();
            path.moveTo(x, y);
            path.lineTo(x + 0.5f, y + 0.5f);
            try {
                s.dispatchGesture(new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(
                                path, 0, durationMs > 0 ? durationMs : 60, false))
                        .build(), null, null);
                counter.onInject();
            } catch (Throwable ignored) { }
        }

        @Override public void drag(float x0, float y0, float x1, float y1) {
            HostAccessibilityService s = instance;
            if (s == null) return;
            Path path = new Path();
            path.moveTo(x0, y0);
            path.lineTo(x1, y1);
            try {
                s.dispatchGesture(new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(
                                path, 0, 70, false))
                        .build(), null, null);
                counter.onInject();
            } catch (Throwable ignored) { }
        }

        @Override public void text(String s) { }

        @Override public synchronized void reset() {
            taps = new ArrayList<float[]>();
            lj = null;
            rj = null;
            alive = false;
            if (ticker != null) ticker.interrupt();
            ticker = null;
        }

        private void startTicker() {
            alive = true;
            ticker = new Thread(new Runnable() {
                public void run() {
                    while (alive) {
                        try { Thread.sleep(90); } catch (InterruptedException e) { break; }
                        if (!alive) break;
                        dispatch();
                    }
                }
            }, "SMHost-a11y");
            ticker.setDaemon(true);
            ticker.start();
        }

        private void dispatch() {
            HostAccessibilityService s = instance;
            if (s == null) return;
            List<float[]> now = taps;
            float[] l = lj, r = rj;
            int count = now.size() + (l != null ? 1 : 0) + (r != null ? 1 : 0);
            if (count == 0) return;            // 全松开：不新手势，触点自然抬起
            try {
                GestureDescription.Builder b = new GestureDescription.Builder();
                for (float[] p : now) {
                    Path path = new Path();
                    path.moveTo(p[0], p[1]);
                    path.lineTo(p[0] + 0.5f, p[1] + 0.5f);
                    b.addStroke(new GestureDescription.StrokeDescription(path, 0, 90, false));
                }
                for (float[] st : new float[][]{l, r}) {
                    if (st == null) continue;
                    Path path = new Path();
                    // 把手指「按」在偏移点（零长＝持续按住），每 90ms 由 ticker
                    // 重发一次，避免从基准点来回拖动导致虚拟摇杆回中抖动
                    path.moveTo(st[2], st[3]);
                    path.lineTo(st[2], st[3]);
                    b.addStroke(new GestureDescription.StrokeDescription(path, 0, 90, false));
                }
                s.dispatchGesture(b.build(), null, null);
                counter.onInject();
            } catch (Throwable ignored) {
                // 手势被系统拒绝（超过最大触点数 / 服务未连接）就跳过这一帧
            }
        }
    }
}
