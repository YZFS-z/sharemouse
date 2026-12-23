package com.sharemouse.pad;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * 原生控制端 —— 用本机去控制另一台装了 ShareMouse 的手机（被控模式）。
 *
 * 和"扫码用浏览器控制"是同一条链路、同一套协议（连被控手机 24805 的 /ws），
 * 但用原生 PhoneClient 替代网页 WSClient，换来四项稳定性：心跳保活、假死检测、
 * 指数退避重连、鉴权重放。视图（触控板/键盘/手柄）与被控端 App 里那套完全共用。
 *
 * 连接信息只需两个东西：被控手机的 IP（端口固定 24805）和二维码上的连接码。
 * 也支持直接把整个扫码网址粘进 IP 框，自动解析出 IP/端口/连接码。
 */
public class ControlActivity extends Activity implements PadView.Sink, KeyboardView.Sink,
        GamepadView.Sink, PhoneClient.Listener {

    private static final int REQ_SCAN = 3902;          // 扫码连接回传
    private static final int MODE_SPLIT = 0;
    private static final int MODE_KEYBOARD = 1;
    private static final int MODE_PAD = 2;
    private static final int MODE_OVERLAY = 3;
    private static final int MODE_GAMEPAD = 4;
    private static final String[] MODE_LABELS = {"分栏", "全键盘", "全触板", "叠加", "手柄"};
    private static final String[] MODE_DESC = {
            "竖屏：上触摸板、下键盘；横屏：左键盘、右触摸板",
            "键盘占满屏幕，专心打字",
            "触摸板占满屏幕，专心点按",
            "键盘铺满：在键盘上滑动＝移动光标，轻点＝打字，双指＝滚轮",
            "整屏手柄：双摇杆＋ABXY＋肩键扳机，实时注入到被控手机",
    };

    // 手柄按钮名（与 GamepadView / 被控端 HostInjector.keyCode 一致）
    private static final String[] GP_KEYS = {
            "a", "b", "x", "y", "up", "down", "left", "right",
            "l1", "l2", "r1", "r2", "start", "select", "home"
    };
    private static final float[] GP_AXES = new float[4];   // lx ly rx ry
    private final java.util.HashMap<String, Integer> gpButtons =
            new java.util.HashMap<String, Integer>();

    private static final int MIN_HOLD_MS = 90;             // 与网页端一致，防连按被吞
    private final java.util.HashMap<String, Long> downAt =
            new java.util.HashMap<String, Long>();
    private final java.util.HashMap<String, Runnable> upTimers =
            new java.util.HashMap<String, Runnable>();
    private final Handler main = new Handler(Looper.getMainLooper());

    private PhoneClient client;
    private PadView pad;
    private KeyboardView keyboard;
    private GamepadView gamepad;
    private FrameLayout content;
    private View settings;
    private TextView statusText, logText, modeDesc;
    private EditText hostEdit, tokenEdit;
    private Button connectBtn;
    private Button[] modeBtns;
    private int mode = MODE_GAMEPAD;

    private SharedPreferences prefs;
    private BroadcastReceiver netReceiver;
    private boolean receiverOn;
    private volatile boolean joined;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("control", MODE_PRIVATE);
        mode = prefs.getInt("mode", MODE_GAMEPAD);
        client = new PhoneClient(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#080B14"));
        root.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        content = new FrameLayout(this);
        content.setBackgroundColor(Color.parseColor("#080B14"));
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pad = new PadView(this); pad.setSink(this);
        keyboard = new KeyboardView(this); keyboard.setSink(this);
        gamepad = new GamepadView(this); gamepad.setSink(this);

        // 顶栏：状态 + 设置
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xE0080B14);
        bar.setPadding(dp(12), dp(8), dp(8), dp(8));
        statusText = new TextView(this);
        statusText.setText("未连接");
        statusText.setTextColor(Theme.WARN);
        statusText.setTextSize(13);
        statusText.setSingleLine(true);
        bar.addView(statusText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView gear = new TextView(this);
        gear.setText("⚙ 连接");
        gear.setTextColor(Theme.ACCENT);
        gear.setTextSize(14);
        gear.setPadding(dp(12), dp(4), dp(4), dp(4));
        gear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openSettings(); }
        });
        bar.addView(gear);
        root.addView(bar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        settings = buildSettingsPanel();
        settings.setVisibility(View.GONE);
        root.addView(settings, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        content.post(new Runnable() {
            public void run() { rebuildContent(); }
        });

        // 上次连接信息：有就自动连（被控端连上后直接可用）
        String lastHost = prefs.getString("target", "");
        if (lastHost.length() > 0) {
            hostEdit.setText(lastHost);
            tokenEdit.setText(prefs.getString("token", ""));
            connectTo(lastHost, prefs.getString("token", ""));
        }
    }

    private View buildSettingsPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xF4080B14);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(14), dp(14), dp(24));
        scroll.addView(box);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout connCard = makeCard("连接被控手机");
        TextView hint = new TextView(this);
        hint.setText("点「扫码连接」直接扫被控手机上的二维码；或手动填 IP + 连接码"
                + "（二维码 t= 后面的 6 位）。端口固定 24805。");
        hint.setTextColor(Theme.MUTED);
        hint.setTextSize(12);
        hint.setPadding(dp(2), dp(2), dp(2), dp(8));
        connCard.addView(hint);

        TextView scanBtn = new TextView(this);
        scanBtn.setText("▣ 扫码连接（打开相机扫二维码）");
        scanBtn.setTextColor(Theme.ACCENT);
        scanBtn.setTextSize(14);
        scanBtn.setGravity(Gravity.CENTER);
        scanBtn.setBackground(editBg());
        scanBtn.setPadding(dp(10), dp(12), dp(10), dp(12));
        scanBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivityForResult(new Intent(ControlActivity.this, ScanActivity.class), REQ_SCAN);
                } catch (Throwable e) {
                    Toast.makeText(ControlActivity.this, "打不开扫码：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            }
        });
        connCard.addView(scanBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView or = new TextView(this);
        or.setText("— 或手动输入 —");
        or.setTextColor(Theme.DIM);
        or.setTextSize(11);
        or.setGravity(Gravity.CENTER);
        or.setPadding(0, dp(8), 0, dp(4));
        connCard.addView(or, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hostEdit = styledEdit(prefs.getString("target", ""), "IP 或完整扫码网址", "http://192.168.1.5:24805/?t=XXXXXX");
        hostEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        tokenEdit = styledEdit(prefs.getString("token", ""), "连接码(6位)", 110);
        connCard.addView(hostEdit);
        connCard.addView(tokenEdit);
        connectBtn = primaryButton("连接");
        connectBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleConnect(); }
        });
        connCard.addView(connectBtn);
        box.addView(connCard);

        LinearLayout modeCard = makeCard("布局（点顶部状态可收起本面板）");
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(segContainerBg());
        row.setPadding(dp(3), dp(3), dp(3), dp(3));
        modeBtns = new Button[MODE_LABELS.length];
        for (int i = 0; i < MODE_LABELS.length; i++) {
            final int which = i;
            Button b = new Button(this);
            b.setText(MODE_LABELS[i]);
            b.setTextSize(12);
            b.setAllCaps(false);
            b.setTextColor(Theme.MUTED);
            b.setBackground(null);
            b.setPadding(dp(2), dp(8), dp(2), dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b.setLayoutParams(lp);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { setMode(which); }
            });
            modeBtns[i] = b;
            row.addView(b);
        }
        modeCard.addView(row);
        modeDesc = new TextView(this);
        modeDesc.setTextColor(Theme.MUTED);
        modeDesc.setTextSize(12);
        modeDesc.setPadding(dp(2), dp(8), dp(2), dp(2));
        modeCard.addView(modeDesc);
        box.addView(modeCard);

        LinearLayout about = makeCard(null);
        logText = new TextView(this);
        logText.setTextColor(Theme.DIM);
        logText.setTextSize(12);
        logText.setText("连接稳定：2 秒一次心跳、8 秒无响应判假死自动重连、"
                + "断线指数退避重试、重连后自动重新鉴权。切后台会松开所有按键。");
        about.addView(logText);
        box.addView(about);

        TextView done = new TextView(this);
        done.setText("✕ 完成");
        done.setTextColor(Theme.ACCENT);
        done.setTextSize(15);
        done.setGravity(Gravity.CENTER);
        done.setPadding(dp(10), dp(12), dp(10), dp(20));
        done.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { settings.setVisibility(View.GONE); }
        });
        panel.addView(done, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        return panel;
    }

    private void openSettings() {
        refreshSettingsState();
        settings.setVisibility(View.VISIBLE);
    }

    private void refreshSettingsState() {
        if (modeBtns != null) {
            for (int i = 0; i < modeBtns.length; i++) {
                boolean sel = i == mode;
                modeBtns[i].setBackground(sel ? segSelBg() : null);
                modeBtns[i].setTextColor(sel ? Color.WHITE : Theme.MUTED);
            }
        }
        if (modeDesc != null) modeDesc.setText(MODE_DESC[mode]);
    }

    private void setMode(int m) {
        if (m == mode) return;
        mode = m;
        prefs.edit().putInt("mode", m).apply();
        rebuildContent();
    }

    private void rebuildContent() {
        detach(pad); detach(keyboard); detach(gamepad);
        content.removeAllViews();
        boolean land = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        FrameLayout.LayoutParams full = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        // 顶栏高度留白
        full.setMargins(0, dp(52), 0, 0);
        keyboard.setTouchpadMode(mode == MODE_OVERLAY);
        if (mode == MODE_GAMEPAD) {
            gamepad.releaseAll();
            content.addView(gamepad, full);
        } else if (mode == MODE_PAD) {
            content.addView(pad, full);
        } else if (mode == MODE_KEYBOARD || mode == MODE_OVERLAY) {
            content.addView(keyboard, full);
        } else {
            LinearLayout box = new LinearLayout(this);
            if (land) {
                box.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(keyboard, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
                box.addView(pad, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            } else {
                box.setOrientation(LinearLayout.VERTICAL);
                box.addView(pad, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                box.addView(keyboard, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.1f));
            }
            content.addView(box, full);
        }
        refreshSettingsState();
    }

    private static void detach(View v) {
        ViewParent p = v.getParent();
        if (p instanceof ViewGroup) ((ViewGroup) p).removeView(v);
    }

    // ------------------------------------------------------------ 连接

    private void toggleConnect() {
        if (client.isWant()) {
            client.disconnect();
            connectBtn.setText("连接");
            return;
        }
        String raw = hostEdit.getText().toString().trim();
        String token = tokenEdit.getText().toString().trim().toUpperCase();
        if (token.length() == 0 && raw.contains("t=")) {
            PhoneClient.Target parsed = PhoneClient.parseJoinUrl(raw);
            if (parsed != null && parsed.token.length() > 0) token = parsed.token;
        }
        if (raw.length() == 0) {
            Toast.makeText(this, "先填被控手机的 IP 或扫码网址", Toast.LENGTH_SHORT).show();
            return;
        }
        connectTo(raw, token);
    }

    private void connectTo(String raw, String token) {
        PhoneClient.Target t;
        if (raw.contains("://") || raw.contains("?t=") || raw.contains("/?t")) {
            t = PhoneClient.parseJoinUrl(raw);
        } else {
            // 纯 IP[:端口]
            String host = raw;
            int port = 24805;
            int c = raw.lastIndexOf(':');
            if (c > 0) {
                try { port = Integer.parseInt(raw.substring(c + 1).trim()); host = raw.substring(0, c); }
                catch (NumberFormatException ignored) { }
            }
            t = new PhoneClient.Target(host, port, token, "ShareMouse");
        }
        if (t == null) {
            Toast.makeText(this, "网址格式不对", Toast.LENGTH_SHORT).show();
            return;
        }
        prefs.edit().putString("target", raw).putString("token", token).apply();
        connectBtn.setText("断开");
        client.connect(t);
    }

    // ------------------------------------------------------------ 指令

    @Override public void move(int dx, int dy) {
        JSONObject o = new JSONObject();
        try { o.put("t", "mm").put("dx", dx).put("dy", dy); } catch (Exception ignored) { }
        client.send(o);
    }
    @Override public void button(int b, boolean down) {
        JSONObject o = new JSONObject();
        try { o.put("t", "m").put("b", b).put("d", down); } catch (Exception ignored) { }
        client.send(o);
    }
    @Override public void wheel(int delta, boolean horizontal) {
        if (delta == 0) return;
        JSONObject o = new JSONObject();
        try { o.put("t", "w").put("d", delta); if (horizontal) o.put("h", true); }
        catch (Exception ignored) { }
        client.send(o);
    }
    @Override public void onText(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') { tapVk(KeyboardView.VK_RETURN); continue; }
            JSONObject o = new JSONObject();
            try { o.put("t", "text").put("v", String.valueOf(s.charAt(i))); }
            catch (Exception ignored) { }
            client.send(o);
        }
    }
    @Override public void onVkTap(int vk) { tapVk(vk); }
    @Override public void onCombo(int[] mods, int key) {
        if (mods == null || mods.length == 0) { tapVk(key); return; }
        for (int mod : mods) sendVk(mod, false);
        tapVk(key);
        for (int i = mods.length - 1; i >= 0; i--) sendVk(mods[i], true);
    }
    @Override public void onMods(boolean ctrl, boolean alt, boolean shift) { }
    @Override public void onMove(int dx, int dy) { move(dx, dy); }
    @Override public void onMouse(int b, boolean down) { button(b, down); }
    @Override public void onWheel(int d, boolean h) { wheel(d, h); }

    private void tapVk(int vk) { sendVk(vk, false); sendVk(vk, true); }
    private void sendVk(int vk, boolean up) {
        JSONObject o = new JSONObject();
        try { o.put("t", "vk").put("v", vk).put("u", up); } catch (Exception ignored) { }
        client.send(o);
    }

    // ---- 手柄：边沿即时发 + 最短按压 + 状态保活（对齐网页 controller.js）

    @Override public void onAxis(int stick, float x, float y) {
        GP_AXES[stick * 2] = x;
        GP_AXES[stick * 2 + 1] = y;
        sendInputNow();
    }

    @Override public void onGamepad(String button, boolean down) {
        if (down) {
            Runnable pending = upTimers.remove(button);
            if (pending != null) main.removeCallbacks(pending);
            if (Integer.valueOf(1).equals(gpButtons.get(button))) return;
            gpButtons.put(button, 1);
            downAt.put(button, System.currentTimeMillis());
            sendInputNow();
        } else {
            if (!Integer.valueOf(1).equals(gpButtons.get(button))) return;
            long held = System.currentTimeMillis() - (downAt.get(button) != null ? downAt.get(button) : 0);
            long wait = Math.max(0, MIN_HOLD_MS - held);
            Runnable r = new Runnable() {
                public void run() {
                    upTimers.remove(button);
                    gpButtons.put(button, 0);
                    sendInputNow();
                }
            };
            upTimers.put(button, r);
            main.postDelayed(r, wait);
        }
    }

    private void sendInputNow() {
        if (!joined) return;
        JSONObject axes = new JSONObject();
        JSONObject buttons = new JSONObject();
        try {
            axes.put("lx", (double) GP_AXES[0]).put("ly", (double) GP_AXES[1])
                    .put("rx", (double) GP_AXES[2]).put("ry", (double) GP_AXES[3]);
            for (String k : GP_KEYS) buttons.put(k, Integer.valueOf(1).equals(gpButtons.get(k)) ? 1 : 0);
            JSONObject state = new JSONObject();
            state.put("axes", axes).put("buttons", buttons);
            client.sendInput(state);
        } catch (Exception ignored) { }
    }

    /** 手柄状态 40Hz 保活：静止时也持续推轴值，游戏里推摇杆才连贯。 */
    private final Runnable keepAlive = new Runnable() {
        public void run() {
            if (joined && mode == MODE_GAMEPAD) sendInputNow();
            main.postDelayed(this, 25);
        }
    };

    /** 把所有按住的键/摇杆归零（掉线、切后台、切布局）。 */
    private void releaseAll() {
        for (String k : new java.util.ArrayList<String>(upTimers.keySet())) {
            main.removeCallbacks(upTimers.get(k));
        }
        upTimers.clear();
        downAt.clear();
        for (int i = 0; i < GP_KEYS.length; i++) gpButtons.put(GP_KEYS[i], 0);
        for (int i = 0; i < GP_AXES.length; i++) GP_AXES[i] = 0f;
        sendInputNow();
        if (gamepad != null) gamepad.releaseAll();
    }

    // ------------------------------------------------------------ 回调

    @Override public void onStatus(final String state, String detail) {
        final String text;
        if ("online".equals(state)) {
            text = "● " + detail;
        } else if ("connecting".equals(state)) {
            text = "连接中 · " + detail;
        } else if ("reconnecting".equals(state)) {
            text = "重连中 · " + detail;
        } else if ("error".equals(state)) {
            text = "✕ " + detail;
        } else {
            text = "○ 未连接 · " + detail;
        }
        main.post(new Runnable() {
            public void run() {
                statusText.setText(text);
                statusText.setTextColor("online".equals(state) ? Theme.ACCENT : Theme.WARN);
                if (connectBtn != null) connectBtn.setText(client.isWant() ? "断开" : "连接");
            }
        });
    }

    @Override public void onJoined(int index, String target) {
        joined = true;
        main.removeCallbacks(keepAlive);
        main.post(keepAlive);
        if (logText != null) {
            logText.setText("已连到被控手机 · " + index + " 号手柄。摇杆/按键实时注入。");
        }
    }

    @Override public void onPong(int rtt) {
        final int r = rtt;
        main.post(new Runnable() {
            public void run() {
                if (joined) statusText.setText("● 已连接 · 延迟 " + r + "ms");
            }
        });
    }

    @Override public void onDead() {
        joined = false;
        main.removeCallbacks(keepAlive);
        releaseAll();
    }

    @Override public void onLog(String msg) { }

    // ------------------------------------------------------------ 网络恢复 / 生命周期

    private void registerNet() {
        if (receiverOn) return;
        netReceiver = new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) {
                // 网络从无到有：踢一下让客户端立刻重连，而不是等退避
                if (client != null && client.isWant() && !client.isConnected()) client.kick();
            }
        };
        IntentFilter f = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
        try { registerReceiver(netReceiver, f); receiverOn = true; } catch (Throwable ignored) { }
    }

    private void unregisterNet() {
        if (!receiverOn) return;
        try { unregisterReceiver(netReceiver); } catch (Throwable ignored) { }
        receiverOn = false;
    }

    @Override protected void onResume() {
        super.onResume();
        registerNet();
        if (client.isWant() && !client.isConnected()) client.kick();
    }

    @Override protected void onPause() {
        releaseAll();                      // 切后台松开所有键，别留卡键
        super.onPause();
    }

    @Override protected void onDestroy() {
        unregisterNet();
        main.removeCallbacks(keepAlive);
        client.disconnect();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        rebuildContent();
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_SCAN || result != RESULT_OK || data == null) return;
        String url = data.getStringExtra(ScanActivity.EXTRA_URL);
        if (url == null || url.length() == 0) return;
        PhoneClient.Target t = PhoneClient.parseJoinUrl(url);
        if (t == null) {
            Toast.makeText(this, "二维码内容不是连接网址", Toast.LENGTH_SHORT).show();
            return;
        }
        // 回填输入框，然后走同一条连接逻辑（解析/保存/连接）
        hostEdit.setText(url);
        tokenEdit.setText(t.token);
        settings.setVisibility(View.GONE);
        connectTo(url, t.token);
        Toast.makeText(this, "扫到 " + t.host + "，正在连接…", Toast.LENGTH_SHORT).show();
    }

    @Override public void onBackPressed() {
        if (settings.getVisibility() == View.VISIBLE) settings.setVisibility(View.GONE);
        else super.onBackPressed();
    }

    // ------------------------------------------------------------ 小工具

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable cardBg() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(Theme.PANEL);
        d.setStroke(dp(1), Theme.LINE);
        d.setCornerRadius(dp(16));
        return d;
    }

    private LinearLayout makeCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(14), dp(12), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        card.setLayoutParams(lp);
        if (title != null) {
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextColor(Theme.ACCENT);
            t.setTextSize(13);
            t.setPadding(dp(2), dp(2), dp(2), dp(6));
            card.addView(t);
        }
        return card;
    }

    private GradientDrawable editBg() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(Theme.BG_2);
        d.setStroke(dp(1), Theme.LINE);
        d.setCornerRadius(dp(8));
        return d;
    }

    private GradientDrawable segContainerBg() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(Theme.BG_2);
        d.setStroke(dp(1), Theme.LINE);
        d.setCornerRadius(dp(10));
        return d;
    }

    private GradientDrawable segSelBg() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(Theme.ACCENT);
        d.setCornerRadius(dp(8));
        return d;
    }

    private EditText styledEdit(String value, String hint, int widthDp) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(Theme.DIM);
        e.setTextSize(14);
        e.setBackground(editBg());
        e.setPadding(dp(10), dp(8), dp(10), dp(8));
        e.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private EditText styledEdit(String value, String hint, String wideHint) {
        EditText e = styledEdit(value, hint, 200);
        e.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setBackground(cardBg());
        b.setTextColor(Color.WHITE);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }
}
