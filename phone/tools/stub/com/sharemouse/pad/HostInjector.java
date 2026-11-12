package com.sharemouse.pad;

import java.util.List;

/**
 * 仅桌面 JVM 自测用：替代依赖 android.* 的真 HostInjector。
 * 只保留 RootSink 编译所需的 Sink 契约，不参与 APK 打包。
 */
public class HostInjector {
    public interface Sink {
        boolean ready();
        String name();
        void hold(List<float[]> taps, float[] lj, float[] rj);
        void tap(float x, float y, long durationMs);
        void drag(float x0, float y0, float x1, float y1);
        void key(int code);
        void text(String text);
        void reset();
    }
}
