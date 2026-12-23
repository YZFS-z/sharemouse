package com.sharemouse.pad;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 内核级虚拟游戏手柄后端。
 *
 * 通过 root 启动 assets/native/sm_uhid{64,32}，它打开 /dev/uhid 用 UHID_CREATE2
 * 注册一个 bus=BUS_BLUETOOTH 的 HID Game Pad。内核 hid-core 会生成
 * /dev/input/eventN，Android EventHub 把它当成「外接蓝牙手柄」：
 *   Classes: KEYBOARD | GAMEPAD | JOYSTICK | EXTERNAL
 *   Sources: SOURCE_GAMEPAD | SOURCE_JOYSTICK，deviceId 非 0
 * 游戏拿到的是标准 KEYCODE_BUTTON_* / AXIS_*，不是合成 KeyEvent，也不是触摸。
 *
 * 每个控制端会话（peer index）对应一个独立 helper / 独立 HID 设备，
 * Android 会分配 ControllerNumber 1..N，多人游戏互不串键。
 *
 * helper 生命周期绑定 /dev/uhid 的 fd，所以必须常驻：Java 侧只在状态变化时
 * 写一行文本命令，helper 自己以 ~60Hz 重发当前 HID 报告维持摇杆。
 */
public class UhidPad {

    private static final String HELPER = "/data/local/tmp/sm_uhid";

    private final Context ctx;
    private final Map<Integer, Helper> helpers = new HashMap<Integer, Helper>();
    private volatile boolean prepared;
    private volatile String status = "未启用";

    public UhidPad(Context ctx) { this.ctx = ctx; }

    /** helper 的 assets 路径：按设备主 ABI 选 64 / 32 位版本。 */
    private static String assetName() {
        boolean is64 = Build.SUPPORTED_64_BIT_ABIS != null
                && Build.SUPPORTED_64_BIT_ABIS.length > 0;
        return is64 ? "native/sm_uhid64" : "native/sm_uhid32";
    }

    /**
     * 后台调用：把 helper 从 APK assets 释放到 app 私有目录，再由 root 拷进
     * /data/local/tmp（app 私有目录在 Android 10+ 被 noexec，不能直接执行）。
     */
    public synchronized boolean prepare() {
        try {
            File dst = new File(ctx.getFilesDir(), "sm_uhid");
            InputStream in = ctx.getAssets().open(assetName());
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally { out.close(); }
            } finally { in.close(); }

            // 上次进程被强杀会留下孤儿 sm_uhid 一直执行着 HELPER 二进制，
            // Linux 禁止覆盖正在执行的 ELF（cp 报 Text file busy），
            // 所以先清掉残留进程与旧文件，再部署新版本。
            String cmd = "killall sm_uhid 2>/dev/null; rm -f " + HELPER
                    + " && cp " + dst.getAbsolutePath() + " " + HELPER
                    + " && chmod 755 " + HELPER
                    + " && [ -e /dev/uhid ] && echo SMUHID_READY\nexit\n";
            Process p = Runtime.getRuntime().exec("su");
            OutputStream os = p.getOutputStream();
            try { os.write(cmd.getBytes("US-ASCII")); os.flush(); }
            catch (IOException ignored) { }
            // Magisk 首次授权弹窗可能要十几秒（与 RootSink.probe 对齐等 20s），
            // 4 秒太短会把「还在等授权」误判成「内核 UHID 不可用」。
            final StringBuilder errSb = new StringBuilder();
            Thread errT = new Thread(new Runnable() {
                public void run() {
                    try {
                        byte[] b = new byte[512];
                        int n;
                        while ((n = p.getErrorStream().read(b)) > 0) {
                            if (errSb.length() < 512) errSb.append(new String(b, 0, n, "US-ASCII"));
                        }
                    } catch (Exception ignored) { }
                }
            }, "SMUHID-prep-err");
            errT.setDaemon(true);
            errT.start();
            String out = drainSync(p.getInputStream(), 20000);
            int code = p.waitFor();
            prepared = out.contains("SMUHID_READY");
            status = prepared ? "内核 UHID 就绪（待连接）"
                    : "不可用：需要 root 且内核提供 /dev/uhid"
                      + (errSb.length() > 0 ? "（" + errSb.toString().trim() + "）" : "");
        } catch (Throwable e) {
            prepared = false;
            status = "不可用：" + e.getClass().getSimpleName();
        }
        return prepared;
    }

    public boolean available() { return prepared; }
    public String status() { return status; }
    public synchronized int count() { return helpers.size(); }

    /** 按会话编号下发一帧 HID 状态；该手柄不存在时按需创建。 */
    public synchronized void update(int id, String command) {
        if (!prepared) return;
        Helper h = helpers.get(id);
        if (h == null || !h.alive()) {
            if (h != null) h.close();
            try {
                h = start(id);
                helpers.put(id, h);
                status = "实体手柄已连接（" + helpers.size() + " 个）";
            } catch (Exception e) {
                status = "启动失败：" + e.getClass().getSimpleName();
                return;
            }
        }
        if (!h.send(command)) {
            h.close();
            helpers.remove(id);
        }
    }

    /** 某个控制端断开：销毁对应手柄，避免游戏里留一个「幽灵手柄」。 */
    public synchronized void remove(int id) {
        Helper h = helpers.remove(id);
        if (h != null) h.close();
    }

    /** 切离 MODE_PAD / 服务停止：所有手柄归位并销毁。 */
    public synchronized void closeAll() {
        for (Helper h : helpers.values()) h.close();
        helpers.clear();
        if (prepared) status = "内核 UHID 就绪（待连接）";
    }

    private Helper start(int id) throws IOException {
        final Process p = Runtime.getRuntime().exec("su");
        OutputStream stdin = p.getOutputStream();
        // exec 让 su shell 直接被 helper 替换，helper 独占这个 stdin 管道。
        stdin.write(("exec " + HELPER + " --id " + id + "\n").getBytes("US-ASCII"));
        stdin.flush();
        drainAsync(p.getInputStream());
        final Helper h = new Helper(p, stdin);
        Thread err = new Thread(new Runnable() {
            public void run() {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getErrorStream()));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.contains("failed") || line.contains("SMUHID open"))
                            status = "UHID 错误：" + line;
                    }
                } catch (IOException ignored) { }
            }
        }, "SMUHID-err-" + id);
        err.setDaemon(true);
        err.start();
        return h;
    }

    private static final class Helper {
        private final Process proc;
        private final OutputStream stdin;
        private volatile boolean dead;

        Helper(Process p, OutputStream in) { proc = p; stdin = in; }

        boolean alive() { return !dead; }

        synchronized boolean send(String s) {
            if (dead) return false;
            try {
                stdin.write(s.getBytes("US-ASCII"));
                stdin.flush();
                return true;
            } catch (IOException e) {
                dead = true;
                return false;
            }
        }

        synchronized void close() {
            if (dead) { proc.destroy(); return; }
            dead = true;
            try {
                stdin.write("Q\n".getBytes("US-ASCII"));
                stdin.flush();
            } catch (IOException ignored) { }
            try { Thread.sleep(120); } catch (InterruptedException ignored) { }
            proc.destroy();
        }
    }

    private static String drainSync(final InputStream in, long timeoutMs) {
        final StringBuilder sb = new StringBuilder();
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    byte[] b = new byte[1024];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        synchronized (sb) { sb.append(new String(b, 0, n, "US-ASCII")); }
                    }
                } catch (IOException ignored) { }
            }
        }, "SMUHID-prep-out");
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (t.isAlive() && System.currentTimeMillis() < deadline) {
            synchronized (sb) {
                if (sb.toString().contains("SMUHID_READY")) break;
            }
            try { Thread.sleep(50); } catch (InterruptedException ignored) { }
        }
        return sb.toString();
    }

    private static void drainAsync(final InputStream in) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    byte[] b = new byte[1024];
                    while (in.read(b) > 0) { }
                } catch (IOException ignored) { }
            }
        }, "SMUHID-drain");
        t.setDaemon(true);
        t.start();
    }
}
