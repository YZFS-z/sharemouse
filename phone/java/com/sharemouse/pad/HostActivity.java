package com.sharemouse.pad;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/**
 * 被控模式控制面板：一个全屏 WebView，加载本机内置服务提供的 host.html。
 * 页面上是扫码二维码、连接码、在线手柄、注入方式开关和坐标映射编辑器。
 *
 * 用 WebView 而不是原生控件有两个好处：二维码直接用 MobiPad 那套
 * qrcode.js 在 JS 里画（APK 不用塞图像库），而且控制面板的 API 和
 * 控制端页面走同一个 HTTP 服务，代码量最省。
 */
public class HostActivity extends Activity {

    private WebView web;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("被控模式");
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#080B14"));
        web.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.addJavascriptInterface(new JsBridge(), "SMHost");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                // 只允许本机控制面板，别让页面跳到外网
                return !(url.startsWith("http://127.0.0.1:")
                        || url.startsWith("http://localhost:"));
            }
        });
        setContentView(web);

        HostEngine engine = HostEngine.get(this);
        engine.start();
        startHostService();
        web.loadUrl("http://127.0.0.1:" + HostServer.DEFAULT_PORT + "/host.html");
    }

    private void startHostService() {
        try {
            Intent i = new Intent(this, HostService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) { }
    }

    @Override protected void onResume() {
        super.onResume();
        // 用户刚从「设置 → 无障碍」回来，重新挑一次注入后端
        HostEngine.get(this).refreshBackend();
        if (web != null) web.reload();
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    private final class JsBridge {
        @JavascriptInterface public void stop() {
            runOnUiThread(new Runnable() {
                public void run() {
                    stopService(new Intent(HostActivity.this, HostService.class));
                    HostEngine.get(HostActivity.this).stop();
                    finish();
                }
            });
        }

        @JavascriptInterface public void back() {
            runOnUiThread(new Runnable() {
                public void run() { finish(); }
            });
        }

        @JavascriptInterface public void refresh() {
            HostEngine.get(HostActivity.this).refreshBackend();
        }

        @JavascriptInterface public void toast(final String s) {
            runOnUiThread(new Runnable() {
                public void run() { Toast.makeText(HostActivity.this, s, Toast.LENGTH_SHORT).show(); }
            });
        }
    }
}
