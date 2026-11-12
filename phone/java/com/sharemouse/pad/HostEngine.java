package com.sharemouse.pad;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;

/**
 * 被控模式的全局单例：把 HostServer（网络）+ HostInjector（注入）串起来。
 * 由 HostService（前台服务）持有，Activity 退到后台、切到游戏也不会停。
 */
public final class HostEngine implements HostServer.Bridge, HostServer.Assets,
        HostServer.Logger {

    private static final String TAG = "SMHost";
    private static final String PREF = "smhost";
    private static final String K_TOKEN = "token";

    private static HostEngine I;

    private final Context ctx;
    private final AssetManager am;
    private final HostInjector injector;
    private final String token;
    private HostServer server;

    public static synchronized HostEngine get(Context c) {
        if (I == null) I = new HostEngine(c.getApplicationContext());
        return I;
    }

    private HostEngine(Context c) {
        this.ctx = c;
        this.am = c.getAssets();
        SharedPreferences p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String t = p.getString(K_TOKEN, "");
        if (t.length() == 0) {
            t = HostServer.randomToken();
            p.edit().putString(K_TOKEN, t).commit();
        }
        this.token = t;
        this.injector = new HostInjector(c);
    }

    public HostInjector injector() { return injector; }

    public synchronized boolean running() {
        return server != null && server.isRunning();
    }

    public String joinUrl() {
        return "http://" + HostServer.lanIP() + ":"
                + HostServer.DEFAULT_PORT + "/?t=" + token;
    }

    public synchronized void start() {
        if (running()) return;
        if (server == null) {
            server = new HostServer(this, this, this,
                    HostServer.DEFAULT_PORT, token);
        }
        try {
            server.start();
            injector.probe();
        } catch (IOException e) {
            Log.e(TAG, "start failed", e);
            server = null;
        }
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
        injector.setMode(HostInjector.MODE_OFF);
    }

    /** 用户从系统无障碍设置回来后调一次，重新挑注入后端。 */
    public void refreshBackend() { injector.refreshBackend(); }

    // ---------------------------------------------------- HostServer.Assets

    @Override public InputStream open(String path) throws IOException {
        // 静态资源在 APK 的 assets/host/ 下（与电脑端 webpad_web 同一套文件）
        return am.open("host/" + path);
    }

    // ---------------------------------------------------- HostServer.Logger

    @Override public void log(String msg) { Log.i(TAG, msg); }

    // ---------------------------------------------------- HostServer.Bridge

    @Override public void onJoin(int index, String addr) {
        injector.onJoin(index);
    }

    @Override public void onLeave(int index) {
        injector.onLeave(index);
    }

    @Override public void onInput(int index, JSONObject state) {
        injector.onInput(index, state);
    }

    @Override public void onNative(int index, JSONObject msg) {
        injector.onNative(msg);
    }

    @Override public JSONObject info() {
        JSONArray peers = server != null
                ? server.peers() : new JSONArray();
        return injector.state(token, HostServer.DEFAULT_PORT, peers);
    }

    @Override public JSONObject control(JSONObject cmd) {
        String act = cmd.optString("act", "");
        if ("open-accessibility".equals(act)) {
            HostAccessibilityService.openSettings(ctx);
            JSONObject r = new JSONObject();
            try { r.put("ok", true); } catch (Exception ignored) { }
            return r;
        }
        if ("share".equals(act)) {
            try {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, joinUrl());
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(Intent.createChooser(i, "把扫码网址发给朋友"));
            } catch (Exception ignored) { }
            JSONObject r = new JSONObject();
            try { r.put("ok", true); } catch (Exception ignored) { }
            return r;
        }
        return injector.control(cmd);
    }
}
