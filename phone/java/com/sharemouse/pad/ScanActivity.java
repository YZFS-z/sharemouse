package com.sharemouse.pad;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 扫码连接 —— 扫被控手机「被控模式」里显示的二维码，自动带回 join URL。
 *
 * 解码核心见 {@link QrDecoder}（ZXing core，纯 Java）。本类只负责相机预览与取帧：
 *  - 经典 Camera API（minSdk 24，零 support 依赖）
 *  - 中央扫描框 + 半透明遮罩 + 扫描线动画
 *  - 每 3 帧解一次、只解中央裁剪区（省 CPU）
 *  - 成功震动、闪一下绿色，setResult 回传 URL 给 ControlActivity
 */
public class ScanActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {

    public static final String EXTRA_URL = "url";
    private static final int REQ_CAMERA = 3701;

    private SurfaceView preview;
    private Camera camera;
    private final QrDecoder decoder = new QrDecoder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean decoding = false;   // 防止解码重入
    private volatile boolean gotIt = false;      // 已扫到，停止后续帧
    private int frameCount = 0;
    private boolean torchOn = false;

    private ScanOverlay overlay;
    private TextView tip;
    private TextView torchBtn;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Theme.BG);

        preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay = new ScanOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(16), dp(28), dp(16), 0);
        TextView title = new TextView(this);
        title.setText("扫码连接被控手机");
        title.setTextColor(Theme.TEXT);
        title.setTextSize(18);
        title.setGravity(Gravity.CENTER);
        top.addView(title);
        tip = new TextView(this);
        tip.setText("把框对准被控手机「被控模式」的二维码");
        tip.setTextColor(Theme.MUTED);
        tip.setTextSize(13);
        tip.setGravity(Gravity.CENTER);
        tip.setPadding(0, dp(6), 0, 0);
        top.addView(tip);
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        torchBtn = new TextView(this);
        torchBtn.setText("闪光灯：关");
        torchBtn.setTextColor(Theme.MUTED);
        torchBtn.setTextSize(14);
        torchBtn.setGravity(Gravity.CENTER);
        torchBtn.setBackground(roundBg(Theme.PANEL));
        torchBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        torchBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleTorch(); }
        });
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tlp.bottomMargin = dp(40);
        root.addView(torchBtn, tlp);

        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextColor(Theme.MUTED);
        close.setTextSize(22);
        close.setPadding(dp(12), dp(8), dp(12), dp(8));
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        root.addView(close, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.RIGHT));

        setContentView(root);
        if (hasCamera()) {
            if (hasPermission()) openCamera();
            else requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } else {
            tip.setText("该设备没有相机，请在连接页手动输入 IP 和连接码");
        }
    }

    private boolean hasCamera() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                || Camera.getNumberOfCameras() > 0;
    }

    private boolean hasPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        if (req == REQ_CAMERA) {
            if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) openCamera();
            else {
                tip.setText("需要相机权限才能扫码，请在系统设置里开启");
                Toast.makeText(this, "未获得相机权限", Toast.LENGTH_SHORT).show();
            }
        }
    }

    // ------------------------------------------------------------ 相机

    private void openCamera() {
        try {
            camera = Camera.open(0);
            Camera.Parameters p = camera.getParameters();
            // 选一个接近预览视图比例的预览尺寸
            Camera.Size best = pickSize(p.getSupportedPreviewSizes());
            if (best != null) p.setPreviewSize(best.width, best.height);
            p.setPreviewFormat(android.graphics.ImageFormat.NV21);
            if (p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(p);
            camera.setDisplayOrientation(90);          // 竖屏预览
            camera.setPreviewCallback(this);
            SurfaceHolder h = preview.getHolder();
            if (h.getSurface() != null) {
                camera.setPreviewDisplay(h);
                camera.startPreview();
            }
        } catch (Throwable e) {
            tip.setText("相机打开失败：" + e.getMessage());
            camera = null;
        }
    }

    private Camera.Size pickSize(java.util.List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            // 偏好 16:9 附近、且宽不超过 1600（省 CPU、够解码）
            double ratio = (double) s.width / s.height;
            long score = (long) (Math.abs(ratio - 16.0 / 9) * 10000) + Math.max(0, s.width - 1600);
            if (score < bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    public void surfaceCreated(SurfaceHolder holder) {
        if (camera != null) {
            try { camera.setPreviewDisplay(holder); camera.startPreview(); }
            catch (Throwable ignored) { }
        }
    }

    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        if (camera == null) return;
        camera.stopPreview();
        try { camera.setPreviewDisplay(holder); camera.startPreview(); }
        catch (Throwable ignored) { }
    }

    public void surfaceDestroyed(SurfaceHolder holder) { }

    @Override public void onPreviewFrame(byte[] data, Camera cam) {
        if (gotIt || decoding || data == null) return;
        if (++frameCount % 3 != 0) return;             // 每 3 帧解一次
        Camera.Size size = cam.getParameters().getPreviewSize();
        if (size == null) return;
        final int w = size.width, h = size.height;
        decoding = true;
        try {
            // 只解中央正方形裁剪区（与屏幕上的扫描框对应，减少边缘干扰）
            int side = Math.min(w, h) * 3 / 4;
            int left = (w - side) / 2, top = (h - side) / 2;
            String url = decoder.decodeYuv(data, w, h, left, top, side, side);
            if (url != null && (url.contains("24805") || url.contains("?t="))) {
                gotIt = true;
                onScanned(url);
            }
        } finally {
            decoding = false;
        }
    }

    private void onScanned(final String url) {
        main.post(new Runnable() {
            public void run() {
                buzz();
                overlay.flashOk();
                tip.setText("已识别：" + url);
                tip.setTextColor(Theme.OK);
                Intent r = new Intent();
                r.putExtra(EXTRA_URL, url);
                setResult(RESULT_OK, r);
                main.postDelayed(new Runnable() {
                    public void run() { finish(); }
                }, 320);
            }
        });
    }

    private void buzz() {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(120);
        } catch (Throwable ignored) { }
    }

    private void toggleTorch() {
        if (camera == null) { Toast.makeText(this, "相机未就绪", Toast.LENGTH_SHORT).show(); return; }
        try {
            Camera.Parameters p = camera.getParameters();
            torchOn = !torchOn;
            p.setFlashMode(torchOn ? Camera.Parameters.FLASH_MODE_TORCH : Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(p);
            torchBtn.setText(torchOn ? "闪光灯：开" : "闪光灯：关");
            torchBtn.setTextColor(torchOn ? Theme.OK : Theme.MUTED);
        } catch (Throwable e) {
            Toast.makeText(this, "闪光灯不可用", Toast.LENGTH_SHORT).show();
            torchOn = false;
        }
        torchBtn.setText(torchOn ? "闪光灯：开" : "闪光灯：关");
    }

    @Override protected void onPause() {
        if (camera != null) {
            camera.setPreviewCallback(null);
            camera.stopPreview();
            camera.release();
            camera = null;
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (camera != null) {
            camera.setPreviewCallback(null);
            camera.release();
            camera = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ 小工具

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private android.graphics.drawable.Drawable roundBg(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(dp(20));
        d.setStroke(dp(1), Theme.LINE);
        return d;
    }

    /** 中央扫描框 + 四角 + 上下扫动的扫描线。 */
    private static class ScanOverlay extends View {
        private final Paint shade = new Paint();
        private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Handler h = new Handler(Looper.getMainLooper());
        private final float density;
        private long start = System.currentTimeMillis();
        private long okAt = 0;
        private final Runnable tick = new Runnable() {
            public void run() {
                invalidate();
                h.postDelayed(this, 33);   // ~30fps 扫描线
            }
        };

        ScanOverlay(Activity a) {
            super(a);
            density = a.getResources().getDisplayMetrics().density;
            corner.setColor(Theme.ACCENT);
            corner.setStrokeWidth(3 * density);
            corner.setStyle(Paint.Style.STROKE);
            corner.setStrokeCap(Paint.Cap.ROUND);
            line.setColor(Theme.ACCENT);
            line.setStrokeWidth(2 * density);
            hint.setColor(Theme.MUTED);
            hint.setTextSize(13 * density);
            hint.setTextAlign(Paint.Align.CENTER);
        }

        private int dp(int v) { return (int) (v * density + 0.5f); }

        void flashOk() { okAt = System.currentTimeMillis(); }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            h.post(tick);
        }

        @Override protected void onDetachedFromWindow() {
            h.removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            int w = getWidth(), hgt = getHeight();
            int size = Math.min(Math.min(w, hgt) * 72 / 100, dp(320));
            int l = (w - size) / 2, t = (hgt - size) / 2;
            int r = l + size, b = t + size;

            // 框外半透明遮罩（四块），框内保持透明
            shade.setColor(0x99040810);
            c.drawRect(0, 0, w, t, shade);
            c.drawRect(0, b, w, hgt, shade);
            c.drawRect(0, t, l, b, shade);
            c.drawRect(r, t, w, b, shade);

            // 四个角的 L 形描边
            int arm = dp(28);
            c.drawLine(l, t, l + arm, t, corner);
            c.drawLine(l, t, l, t + arm, corner);
            c.drawLine(r, t, r - arm, t, corner);
            c.drawLine(r, t, r, t + arm, corner);
            c.drawLine(l, b, l + arm, b, corner);
            c.drawLine(l, b, l, b - arm, corner);
            c.drawLine(r, b, r - arm, b, corner);
            c.drawLine(r, b, r, b - arm, corner);

            long now = System.currentTimeMillis();
            if (okAt > 0 && now - okAt < 500) {
                // 扫到：框内闪绿
                Paint flash = new Paint();
                flash.setColor(0x443DDC97);
                c.drawRect(l, t, r, b, flash);
            } else {
                // 扫描线：在框内上下往返
                long phase = (now - start) % 2000;
                float prog = phase < 1000 ? phase / 1000f : (2000 - phase) / 1000f;
                float y = t + prog * size;
                Paint g = new Paint(line);
                android.graphics.LinearGradient lg = new android.graphics.LinearGradient(
                        l, y - dp(16), l, y + dp(4),
                        new int[]{0x005B8CFF, 0xCC5B8CFF}, null,
                        android.graphics.Shader.TileMode.CLAMP);
                g.setShader(lg);
                c.drawRect(l, y - dp(16), r, y + dp(4), g);
                g.setShader(null);
            }

            c.drawText("将二维码放入框内", w / 2f, b + dp(28), hint);
        }
    }
}
