package com.sharemouse.pad;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 到电脑的那一条连接。
 *
 * 线上格式和电脑之间那套完全一致：**换行分隔的 JSON**（电脑端
 * sharemouse/protocol.py 里的 Connection）。对方只认 UTF-8 的一行 JSON，所以这里每条指令都写成一行并立刻 flush —— 局域网里
 * 攒缓冲区换来的那点吞吐远没有延迟重要。
 *
 * 收发各占一个线程：读线程拿到 hello/deny/pong 后切回主线程回调 UI，
 * 写线程负责把 UI 攒下来的指令顺序发出去（触屏每秒能产生上百个事件，
 * 直接在 UI 线程里 write 会被偶发的网络抖动拖住）。
 */
public class PadClient {

    public interface Listener {
        void onStatus(String state, String detail);
        void onReady(String machine, int width, int height);
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONNECT_TIMEOUT_MS = 4000;

    private final Listener listener;
    private final Handler main;
    private final BlockingQueue<String> outbox = new ArrayBlockingQueue<String>(512);

    private Socket socket;
    private BufferedWriter writer;
    private Thread writeThread;
    private Thread readThread;
    private volatile boolean connected;

    public PadClient(Listener listener) {
        this.listener = listener;
        this.main = new Handler(Looper.getMainLooper());
    }

    public boolean isConnected() {
        return connected;
    }

    public void connect(final String host, final int port, final String pin) {
        disconnect();
        new Thread(new Runnable() {
            @Override
            public void run() {
                report("连接中", host + ":" + port);
                Socket s = null;
                try {
                    s = new Socket();
                    s.connect(new java.net.InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(0);
                } catch (Exception e) {
                    report("未连接", "连不上 " + host + ":" + port + "（" + e.getMessage() + "）");
                    closeQuietly(s);
                    return;
                }
                socket = s;
                try {
                    writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), UTF8));
                } catch (Exception e) {
                    report("未连接", e.getMessage());
                    closeQuietly(s);
                    socket = null;
                    return;
                }
                connected = true;

                JSONObject hello = new JSONObject();
                try {
                    hello.put("t", "hello");
                } catch (Exception ignored) {
                }
                if (pin != null && pin.length() > 0) {
                    JSONObject auth = new JSONObject();
                    try {
                        auth.put("t", "auth");
                        auth.put("pin", pin);
                    } catch (Exception ignored) {
                    }
                    offer(auth.toString());
                }
                offer(hello.toString());

                final Socket established = s;
                writeThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        pump();
                    }
                }, "Pad-write");
                readThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        readLoop(established);
                    }
                }, "Pad-read");
                writeThread.start();
                readThread.start();
                report("已连接", host + ":" + port);
            }
        }, "Pad-connect").start();
    }

    public void disconnect() {
        connected = false;
        Socket s = socket;
        socket = null;
        if (s != null) {
            closeQuietly(s);
        }
        if (writeThread != null) {
            writeThread.interrupt();
            writeThread = null;
        }
        outbox.clear();
    }

    /** 发一条指令。没连上就悄悄丢掉 —— 触屏事件太密，弹提示只会刷屏。 */
    public void send(JSONObject obj) {
        if (!connected) {
            return;
        }
        offer(obj.toString());
    }

    private void offer(String line) {
        try {
            outbox.put(line);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void pump() {
        try {
            while (connected && writer != null) {
                String line;
                try {
                    line = outbox.take();
                } catch (InterruptedException e) {
                    return;
                }
                writer.write(line);
                writer.write('\n');
                writer.flush();
            }
        } catch (Exception e) {
            // 写坏了说明连接已不可用，下面的 readLoop 也会一起退出。
        }
    }

    private void readLoop(Socket s) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF8));
            String line;
            while (connected && (line = reader.readLine()) != null) {
                try {
                    JSONObject obj = new JSONObject(line);
                    String t = obj.optString("t", "");
                    if ("ready".equals(t)) {
                        final String machine = obj.optString("machine", "");
                        int w = 0;
                        int h = 0;
                        if (obj.has("screen")) {
                            Object raw = obj.get("screen");
                            if (raw instanceof org.json.JSONArray) {
                                org.json.JSONArray arr = (org.json.JSONArray) raw;
                                if (arr.length() >= 2) {
                                    w = arr.optInt(0, 0);
                                    h = arr.optInt(1, 0);
                                }
                            }
                        }
                        final int fw = w;
                        final int fh = h;
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                listener.onReady(machine, fw, fh);
                            }
                        });
                    } else if ("deny".equals(t)) {
                        report("被拒绝", "PIN 不对，或对方要求先验证");
                        disconnect();
                    }
                } catch (Exception ignored) {
                    // 一行解析不出来就跳过，不用为它断连接
                }
            }
        } catch (Exception e) {
            // 掉线
        } finally {
            closeQuietly(reader);
        }
        boolean wasConnected = connected;
        connected = false;
        if (wasConnected) {
            report("已断开", "连接结束");
        }
    }

    private void report(final String state, final String detail) {
        main.post(new Runnable() {
            @Override
            public void run() {
                listener.onStatus(state, detail);
            }
        });
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }
}
