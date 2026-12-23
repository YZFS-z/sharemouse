package com.sharemouse.pad;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * ShareMouse Pad —— 把手机变成同一网段里那台 Windows 的触控板 + 键盘。
 *
 * 界面是纯代码搭的（没有 layout XML）：这个项目用命令行工具手动打包，
 * 少一层资源就少一处能出错的地方，改起来也直观。
 *
 * 主屏幕上只有两样东西：中间一大块触摸区（键盘 / 触摸板，随布局模式变），
 * 以及一个⚙设置图标（颜色表示连接状态：灰＝没连，蓝＝连上了，橙＝连接中；
 * 按住可拖动到屏幕任意位置，位置按比例记住，横竖屏切换后跟着恢复）。
 * 连接、布局模式、速度、拖动这些设置全在⚙点出来的独立面板里，主界面不
 * 给它们留地方。
 *
 * 布局模式（设置面板里切换，记住上次的选择）：
 *
 *   分栏   竖屏：上面触摸板、下面键盘；横屏：左边键盘、右边触摸板
 *   全键盘 键盘占满整个内容区（纯键盘，滑动不移动光标）
 *   全触板 触摸板占满整个内容区
 *   叠加   键盘铺满，触控板模式打开：在键盘上直接滑动＝移动光标，
 *          轻点键位＝打字，双指＝滚轮，底部一排鼠标按键
 *   手柄   整屏变成电脑手柄：双摇杆 + ABXY + 十字键 + 肩键扳机，
 *          左摇杆＝WASD，右摇杆＝鼠标视角，按钮映射见电脑端 GAMEPAD_MAP
 *
 * 触摸区（触摸板和叠加模式下的键盘）底部都有一排鼠标按键：
 * 左 / 中 / 右（按住＝按下，松手＝抬起）+ 拖动开关 + 速度四档。
 */
public class MainActivity extends Activity implements PadView.Sink, KeyboardView.Sink,
        GamepadView.Sink, PadClient.Listener {

    // ---- 布局模式
    private static final int MODE_SPLIT = 0;
    private static final int MODE_KEYBOARD = 1;
    private static final int MODE_PAD = 2;
    private static final int MODE_OVERLAY = 3;
    private static final int MODE_GAMEPAD = 4;

    private static final String[] MODE_DESC = {
            "竖屏：上面触摸板、下面键盘；横屏：左边键盘、右边触摸板",
            "键盘占满屏幕，专心打字",
            "触摸板占满屏幕，专心点按",
            "键盘铺满：在键盘上直接滑动＝移动光标，轻点＝打字，双指＝滚轮",
            "整屏变电脑手柄：左摇杆＝WASD，右摇杆＝鼠标视角，ABXY＋肩键＋十字键",
    };

    // 齿轮图标底色＝连接状态
    private static final int COL_OFF = Theme.DIM;
    private static final int COL_ON = Theme.ACCENT;
    private static final int COL_ING = Theme.WARN;

    private PadClient client;
    private PadView pad;
    private KeyboardView keyboard;
    private GamepadView gamepad;
    private FrameLayout content;
    private View settings;
    private TextView gear;

    // 设置面板里的控件
    private EditText hostEdit, portEdit, pinEdit;
    private Button connectBtn, dragBtn, sensBtn;
    private TextView statusText, modeDesc, logText;
    private Button[] modeBtns;

    private int mode = MODE_SPLIT;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("pad", MODE_PRIVATE);
        mode = prefs.getInt("mode", MODE_SPLIT);
        client = new PadClient(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#080B14"));
        root.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        // ---- 内容区：占满整屏，随布局模式换控件
        content = new FrameLayout(this);
        content.setBackgroundColor(Color.parseColor("#080B14"));
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pad = new PadView(this);
        pad.setSink(this);
        keyboard = new KeyboardView(this);
        keyboard.setSink(this);
        gamepad = new GamepadView(this);
        gamepad.setSink(this);

        // ---- 右上角唯一的常驻控件：设置图标（可拖动到任意位置）
        gear = new TextView(this);
        gear.setText("⚙");
        gear.setTextColor(Color.WHITE);
        gear.setTextSize(18);
        gear.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(COL_OFF);
        gear.setBackground(circle);
        int gsz = dp(38);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(gsz, gsz,
                Gravity.TOP | Gravity.RIGHT);
        glp.setMargins(dp(10), dp(10), dp(10), dp(10));
        gear.setLayoutParams(glp);
        gear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSettings();
            }
        });
        gear.setOnTouchListener(new View.OnTouchListener() {
            private float startX, startY;
            private int baseLeft, baseTop;
            private boolean dragging;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                ViewParent parent = gear.getParent();
                if (!(parent instanceof ViewGroup)) {
                    return false;
                }
                ViewGroup rootView = (ViewGroup) parent;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = e.getRawX();
                        startY = e.getRawY();
                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                                gear.getLayoutParams();
                        // 默认态（从没拖过）是 gravity RIGHT|TOP 定位，
                        // leftMargin 是 0。直接拿它当拖动基准的话，一超过
                        // 阈值就会把 gravity 改成 LEFT|TOP、leftMargin=0+dx
                        // —— gear 先瞬移到左上角再跟手。所以在 DOWN 时就
                        // 按当前 gravity 把真实位置换算成绝对坐标。
                        if ((lp.gravity & Gravity.HORIZONTAL_GRAVITY_MASK)
                                == Gravity.RIGHT) {
                            ViewParent p0 = gear.getParent();
                            if (p0 instanceof ViewGroup) {
                                int pw = ((ViewGroup) p0).getWidth();
                                if (pw > 0) {
                                    int realL = Math.max(0, pw - gear.getWidth()
                                            - lp.rightMargin);
                                    lp.gravity = Gravity.LEFT | Gravity.TOP;
                                    lp.rightMargin = 0;
                                    lp.leftMargin = realL;
                                    gear.setLayoutParams(lp);
                                }
                            }
                        }
                        baseLeft = lp.leftMargin;
                        baseTop = lp.topMargin;
                        dragging = false;
                        gear.animate().scaleX(1.12f).scaleY(1.12f)
                                .setDuration(90).start();
                        return false;   // 先不当拖动，保留点击的可能

                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - startX;
                        float dy = e.getRawY() - startY;
                        if (!dragging
                                && Math.abs(dx) + Math.abs(dy) > dp(14)) {
                            dragging = true;
                        }
                        if (dragging) {
                            FrameLayout.LayoutParams lp2 =
                                    (FrameLayout.LayoutParams) gear.getLayoutParams();
                            int maxL = Math.max(0,
                                    rootView.getWidth() - gear.getWidth());
                            int maxT = Math.max(0,
                                    rootView.getHeight() - gear.getHeight());
                            lp2.gravity = Gravity.LEFT | Gravity.TOP;
                            lp2.rightMargin = 0;
                            lp2.bottomMargin = 0;
                            lp2.leftMargin = clampInt(
                                    baseLeft + Math.round(dx), 0, maxL);
                            lp2.topMargin = clampInt(
                                    baseTop + Math.round(dy), 0, maxT);
                            gear.setLayoutParams(lp2);
                            return true;
                        }
                        return false;
                    }

                    case MotionEvent.ACTION_UP:
                        gear.animate().scaleX(1f).scaleY(1f)
                                .setDuration(90).start();
                        if (dragging) {
                            saveGearPos();
                            return true;    // 拖动过 → 不算点击
                        }
                        return false;       // 没拖动 → 交给 click

                    case MotionEvent.ACTION_CANCEL:
                        gear.animate().scaleX(1f).scaleY(1f)
                                .setDuration(90).start();
                        return dragging;

                    default:
                        return false;
                }
            }
        });
        root.addView(gear);

        // ---- 设置面板：默认藏着，点⚙才出来
        settings = buildSettingsPanel();
        settings.setVisibility(View.GONE);
        root.addView(settings, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 内容区要等第一帧量出宽高再搭，post 出去
        content.post(new Runnable() {
            @Override
            public void run() {
                rebuildContent();
                restoreGearPosWhenLaidOut();
            }
        });
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 横竖屏切换：按新方向重排内容区（连接状态不受影响）
        rebuildContent();
        restoreGearPosWhenLaidOut();
    }

    // ------------------------------------------------------------ 设置图标拖动

    /** ⚙ 的位置按比例（0~1）存，横竖屏切换后按新尺寸恢复。 */
    private void saveGearPos() {
        ViewParent parent = gear.getParent();
        if (!(parent instanceof ViewGroup)) {
            return;
        }
        ViewGroup rootView = (ViewGroup) parent;
        int w = rootView.getWidth() - gear.getWidth();
        int h = rootView.getHeight() - gear.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                gear.getLayoutParams();
        prefs.edit()
                .putFloat("gearRX", clamp01(lp.leftMargin / (float) w))
                .putFloat("gearRY", clamp01(lp.topMargin / (float) h))
                .apply();
    }

    /**
     * 等下一帧全局布局完成后再恢复 ⚙ 位置。
     *
     * 为什么不能直接调 restoreGearPos：onConfigurationChanged 触发时 View 树
     * 还没按新方向重新布局，root.getWidth()/getHeight() 拿到的还是**旧方向**
     * 的尺寸。按旧尺寸算 gear 的 margin 并 clamp 到旧边界，gear 会被放到新
     * 屏幕外；切回另一方向时用的又是当时的旧尺寸，位置可能永远回不来
     * （用户看到的就是"横屏后⚙消失，恢复竖屏也不回来"）。
     * OnGlobalLayoutListener 在布局完成后触发，这时拿到的就是新尺寸。
     */
    private void restoreGearPosWhenLaidOut() {
        gear.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        gear.getViewTreeObserver()
                                .removeOnGlobalLayoutListener(this);
                        restoreGearPos();
                    }
                });
    }

    private void restoreGearPos() {
        float rx = prefs.getFloat("gearRX", -1f);
        float ry = prefs.getFloat("gearRY", -1f);
        if (rx < 0f || ry < 0f) {
            return;      // 从没拖过：保持默认的右上角
        }
        ViewParent parent = gear.getParent();
        if (!(parent instanceof ViewGroup)) {
            return;
        }
        ViewGroup rootView = (ViewGroup) parent;
        int w = rootView.getWidth() - gear.getWidth();
        int h = rootView.getHeight() - gear.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                gear.getLayoutParams();
        lp.gravity = Gravity.LEFT | Gravity.TOP;
        lp.rightMargin = 0;
        lp.bottomMargin = 0;
        lp.leftMargin = clampInt(Math.round(rx * w), 0, w);
        lp.topMargin = clampInt(Math.round(ry * h), 0, h);
        gear.setLayoutParams(lp);
    }

    /** 一键把 ⚙ 送回默认的右上角（清掉记住的位置）。 */
    private void resetGearPos() {
        prefs.edit().remove("gearRX").remove("gearRY").apply();
        ViewParent parent = gear.getParent();
        if (!(parent instanceof ViewGroup)) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                gear.getLayoutParams();
        int gsz = dp(38);
        lp.gravity = Gravity.TOP | Gravity.RIGHT;
        lp.width = gsz;
        lp.height = gsz;
        lp.setMargins(dp(10), dp(10), dp(10), dp(10));
        gear.setLayoutParams(lp);
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ------------------------------------------------------------ 设置面板

    private View buildSettingsPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xF0080B14);

        // 顶栏：标题 + 完成
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(12), dp(10), dp(4));
        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextColor(Color.WHITE);
        title.setTextSize(18);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView done = new TextView(this);
        done.setText("✕ 完成");
        done.setTextColor(Theme.ACCENT);
        done.setTextSize(15);
        done.setPadding(dp(10), dp(6), dp(6), dp(6));
        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                settings.setVisibility(View.GONE);
            }
        });
        header.addView(done);
        panel.addView(header);

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(4), dp(14), dp(20));
        scroll.addView(box);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- 连接
        {
            LinearLayout card = makeCard("连接");
            statusText = new TextView(this);
            statusText.setText("未连接");
            statusText.setTextColor(Theme.ACCENT);
            statusText.setTextSize(13);
            statusText.setPadding(dp(2), dp(2), dp(2), dp(4));
            card.addView(statusText);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            hostEdit = styledEdit(prefs.getString("host", ""), "电脑 IP", 118);
            portEdit = styledEdit(prefs.getString("port", "24803"), "端口", 62);
            pinEdit = styledEdit(prefs.getString("pin", ""), "PIN", 70);
            row.addView(hostEdit);
            row.addView(portEdit);
            row.addView(pinEdit);
            connectBtn = primaryButton("连接");
            connectBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleConnect();
                }
            });
            row.addView(connectBtn);
            card.addView(row);
            box.addView(card);
        }

        // ---- 布局（分段控件）
        {
            LinearLayout card = makeCard("布局");
            LinearLayout modeRow = new LinearLayout(this);
            modeRow.setOrientation(LinearLayout.HORIZONTAL);
            modeRow.setBackground(segContainerBg());
            modeRow.setPadding(dp(3), dp(3), dp(3), dp(3));
            String[] labels = {"分栏", "全键盘", "全触板", "叠加", "手柄"};
            modeBtns = new Button[labels.length];
            for (int i = 0; i < labels.length; i++) {
                final int which = i;
                Button b = new Button(this);
                b.setText(labels[i]);
                b.setTextSize(12);
                b.setAllCaps(false);
                b.setTextColor(Theme.MUTED);
                b.setBackground(null);
                b.setPadding(dp(4), dp(8), dp(4), dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(dp(2), 0, dp(2), 0);
                b.setLayoutParams(lp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        setMode(which);
                    }
                });
                modeBtns[i] = b;
                modeRow.addView(b);
            }
            card.addView(modeRow);
            modeDesc = new TextView(this);
            modeDesc.setTextColor(Theme.MUTED);
            modeDesc.setTextSize(12);
            modeDesc.setPadding(dp(2), dp(8), dp(2), dp(4));
            card.addView(modeDesc);
            box.addView(card);
        }

        // ---- 触摸板（和触摸区底部那一排按键是同一份状态）
        {
            LinearLayout card = makeCard("触摸板");
            LinearLayout padRow = new LinearLayout(this);
            padRow.setOrientation(LinearLayout.HORIZONTAL);
            dragBtn = smallButton("按住拖动");
            dragBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleDrag();
                }
            });
            sensBtn = smallButton("速度 2");
            sensBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    cycleSpeed();
                }
            });
            padRow.addView(dragBtn);
            padRow.addView(sensBtn);
            card.addView(padRow);
            box.addView(card);
        }

        // ---- ⚙ 位置：误拖走后一键回右上角（拖动判定阈值 14dp，
        // 正常情况下轻点不会触发拖动；真拖走了就用这个找回）
        {
            LinearLayout card = makeCard("设置图标");
            LinearLayout gearRow = new LinearLayout(this);
            gearRow.setOrientation(LinearLayout.HORIZONTAL);
            Button resetGearBtn = smallButton("⚙ 回右上角");
            resetGearBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    resetGearPos();
                }
            });
            gearRow.addView(resetGearBtn);
            TextView gearHint = new TextView(this);
            gearHint.setText("  按住 ⚙ 可拖到任意位置；位置按屏幕比例记住");
            gearHint.setTextColor(Theme.MUTED);
            gearHint.setTextSize(12);
            gearRow.addView(gearHint);
            card.addView(gearRow);
            box.addView(card);
        }

        // ---- 主控模式：用这台手机去控制另一台手机（原生客户端）
        {
            LinearLayout card = makeCard("手机控制手机（主控模式）");
            Button ctlBtn = primaryButton("去控制另一台手机（原生客户端）");
            ctlBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    settings.setVisibility(View.GONE);
                    try {
                        startActivity(new Intent(MainActivity.this, ControlActivity.class));
                    } catch (Exception e) {
                        logText.setText("打开主控模式失败：" + e);
                    }
                }
            });
            card.addView(ctlBtn);
            TextView ctlHint = new TextView(this);
            ctlHint.setText("在被控手机的「被控模式」里看二维码，填它的 IP 和连接码即可；"
                    + "原生连接带心跳保活 + 断线自动重连，比浏览器扫码更稳。");
            ctlHint.setTextColor(Theme.MUTED);
            ctlHint.setTextSize(12);
            ctlHint.setPadding(dp(2), dp(4), dp(2), dp(2));
            card.addView(ctlHint);
            box.addView(card);
        }

        // ---- 被控模式：反过来让别的手机（浏览器扫码）控制这台手机
        {
            LinearLayout card = makeCard("手机控制手机（被控模式）");
            Button hostBtn = primaryButton("打开被控模式 / 显示扫码二维码");
            hostBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    settings.setVisibility(View.GONE);
                    try {
                        startActivity(new Intent(MainActivity.this, HostActivity.class));
                    } catch (Exception e) {
                        logText.setText("打开被控模式失败：" + e);
                    }
                }
            });
            card.addView(hostBtn);
            TextView hostHint = new TextView(this);
            hostHint.setText("本机装这一个 App 即可；控制端手机用相机扫码、浏览器里开全屏手柄，"
                    + "不用装任何东西。已 root 优先用 input 命令，没 root 就开无障碍注入。");
            hostHint.setTextColor(Theme.MUTED);
            hostHint.setTextSize(12);
            hostHint.setPadding(dp(2), dp(4), dp(2), dp(2));
            card.addView(hostHint);
            box.addView(card);
        }

        // ---- 说明
        {
            LinearLayout card = makeCard(null);
            logText = new TextView(this);
            logText.setTextColor(Theme.DIM);
            logText.setTextSize(12);
            logText.setPadding(dp(2), dp(2), dp(2), dp(4));
            logText.setText(defaultHint());
            card.addView(logText);
            box.addView(card);
        }

        return panel;
    }

    private String defaultHint() {
        return "触摸区：单指滑动移动光标，轻点左键，长按右键，双指滚轮；"
                + "底部一排是鼠标按键（左/中/右按住即按下）。"
                + "组合按动：一根手指按住 ⇧/Ctrl/Alt/⊞，另一根按字母就是组合键"
                + "（Ctrl+C、Ctrl+Shift+Esc）；单击 Ctrl/Alt 也可粘滞。"
                + "手柄模式：左摇杆＝WASD，右摇杆＝鼠标视角，A/B/X/Y＋肩键＋"
                + "十字键直接玩电脑游戏（映射可在电脑端 pad.py 的 GAMEPAD_MAP 改）。"
                + "右上角 ⚙ 可以拖到任意位置。";
    }

    private TextView section(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Theme.ACCENT);
        t.setTextSize(13);
        t.setPadding(dp(2), dp(10), dp(2), dp(2));
        return t;
    }

    private void openSettings() {
        refreshSettingsState();
        settings.setVisibility(View.VISIBLE);
    }

    /** 把面板上的开关/文字同步成触摸区的真实状态。 */
    private void refreshSettingsState() {
        if (modeBtns != null) {
            for (int i = 0; i < modeBtns.length; i++) {
                boolean sel = (i == mode);
                modeBtns[i].setBackground(sel ? segSelBg() : null);
                modeBtns[i].setTextColor(sel ? Color.WHITE : Theme.MUTED);
            }
        }
        if (modeDesc != null) {
            modeDesc.setText(MODE_DESC[mode]);
        }
        boolean dragOn = (mode == MODE_OVERLAY) ? keyboard.dragOn() : pad.dragOn();
        int si = (mode == MODE_OVERLAY) ? keyboard.speedIndex() : pad.speedIndex();
        if (dragBtn != null) {
            dragBtn.setSelected(dragOn);
            dragBtn.setText(dragOn ? "拖动中" : "按住拖动");
        }
        if (sensBtn != null) {
            sensBtn.setText("速度 " + (si + 1));
        }
    }

    private void toggleDrag() {
        if (mode == MODE_OVERLAY) {
            keyboard.toggleDrag();
        } else {
            pad.toggleDrag();
        }
        refreshSettingsState();
    }

    private void cycleSpeed() {
        if (mode == MODE_OVERLAY) {
            keyboard.cycleSpeed();
        } else {
            pad.cycleSpeed();
        }
        refreshSettingsState();
    }

    // ------------------------------------------------------------ 内容区

    /** 按当前模式和屏幕方向重新搭内容区。 */
    private void rebuildContent() {
        detach(pad);
        detach(keyboard);
        detach(gamepad);
        content.removeAllViews();

        boolean land = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        FrameLayout.LayoutParams full = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

        // 叠加模式：键盘铺满 + 触控板模式（在键盘上直接滑动）
        keyboard.setTouchpadMode(mode == MODE_OVERLAY);

        if (mode == MODE_GAMEPAD) {
            // 离开手柄先把按住的键全松开，别留下"按键卡住"
            gamepad.releaseAll();
            content.addView(gamepad, full);
        } else if (mode == MODE_PAD) {
            content.addView(pad, full);
        } else if (mode == MODE_KEYBOARD || mode == MODE_OVERLAY) {
            content.addView(keyboard, full);
        } else {
            LinearLayout box = new LinearLayout(this);
            if (land) {
                // 横屏：左边键盘、右边触摸板
                box.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(keyboard, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
                box.addView(pad, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            } else {
                // 竖屏：上面触摸板、下面键盘
                box.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams padLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
                padLp.setMargins(dp(6), dp(6), dp(6), dp(2));
                pad.setLayoutParams(padLp);
                LinearLayout.LayoutParams kbLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.1f);
                kbLp.setMargins(dp(4), dp(2), dp(4), dp(6));
                keyboard.setLayoutParams(kbLp);
                box.addView(pad);
                box.addView(keyboard);
            }
            content.addView(box, full);
        }
        refreshSettingsState();
    }

    private void setMode(int m) {
        if (m == mode) {
            return;
        }
        mode = m;
        prefs.edit().putInt("mode", m).apply();
        rebuildContent();
    }

    private static void detach(View v) {
        ViewParent parent = v.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(v);
        }
    }

    // ------------------------------------------------------------ 连线

    private void toggleConnect() {
        if (client.isConnected()) {
            client.disconnect();
            statusText.setText("未连接");
            connectBtn.setText("连接");
            setGearState(COL_OFF);
            return;
        }
        String host = hostEdit.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(portEdit.getText().toString().trim());
        } catch (NumberFormatException e) {
            port = 24803;
        }
        if (host.length() == 0) {
            statusText.setText("先填电脑的 IP");
            return;
        }
        String pin = pinEdit.getText().toString().trim();
        SharedPreferences.Editor ed = prefs.edit();
        ed.putString("host", host);
        ed.putString("port", String.valueOf(port));
        ed.putString("pin", pin);
        ed.apply();
        setGearState(COL_ING);
        client.connect(host, port, pin);
        connectBtn.setText("断开");
    }

    private void setGearState(final int color) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                GradientDrawable circle = new GradientDrawable();
                circle.setShape(GradientDrawable.OVAL);
                circle.setColor(color);
                gear.setBackground(circle);
            }
        });
    }

    // ------------------------------------------------------------ 指令

    @Override
    public void move(int dx, int dy) {
        JSONObject o = new JSONObject();
        try {
            o.put("t", "mm");
            o.put("dx", dx);
            o.put("dy", dy);
        } catch (Exception ignored) {
        }
        client.send(o);
    }

    @Override
    public void button(int b, boolean down) {
        JSONObject o = new JSONObject();
        try {
            o.put("t", "m");
            o.put("b", b);
            o.put("d", down);
        } catch (Exception ignored) {
        }
        client.send(o);
    }

    @Override
    public void wheel(int delta, boolean horizontal) {
        if (delta == 0) {
            return;
        }
        JSONObject o = new JSONObject();
        try {
            o.put("t", "w");
            o.put("d", delta);
            if (horizontal) {
                o.put("h", true);
            }
        } catch (Exception ignored) {
        }
        client.send(o);
    }

    // ---- 键盘回调（KeyboardView.Sink）

    @Override
    public void onText(String s) {
        sendText(s);
    }

    @Override
    public void onVkTap(int vk) {
        tapVk(vk);
    }

    @Override
    public void onCombo(int[] mods, int vk) {
        combo(mods, vk);
    }

    @Override
    public void onMods(boolean ctrl, boolean alt, boolean shift) {
        if (logText == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (ctrl) {
            sb.append("Ctrl ");
        }
        if (alt) {
            sb.append("Alt ");
        }
        if (shift) {
            sb.append("Shift ");
        }
        if (sb.length() == 0) {
            logText.setText(defaultHint());
        } else {
            logText.setText(sb.toString().trim()
                    + " 已生效：接着按字母键就是组合键（直接按住不放再按字母也行）");
        }
    }

    // 触控板模式（键盘上直接滑动）的三个回调，复用同一套发送逻辑
    @Override
    public void onMove(int dx, int dy) {
        move(dx, dy);
    }

    @Override
    public void onMouse(int b, boolean down) {
        button(b, down);
    }

    @Override
    public void onWheel(int delta, boolean horizontal) {
        wheel(delta, horizontal);
    }

    // ---- 手柄回调（GamepadView.Sink）

    @Override
    public void onAxis(int stick, float x, float y) {
        JSONObject o = new JSONObject();
        try {
            o.put("t", "ax");
            o.put("i", stick);
            o.put("x", (double) x);
            o.put("y", (double) y);
        } catch (Exception ignored) {
        }
        client.send(o);
    }

    @Override
    public void onGamepad(String button, boolean down) {
        JSONObject o = new JSONObject();
        try {
            o.put("t", "gp");
            o.put("b", button);
            o.put("d", down);
        } catch (Exception ignored) {
        }
        client.send(o);
    }

    private void tapVk(int vk) {
        sendVk(vk, false);
        sendVk(vk, true);
    }

    private void sendVk(int vk, boolean up) {
        JSONObject o = new JSONObject();
        try {
            o.put("t", "vk");
            o.put("v", vk);
            o.put("u", up);
        } catch (Exception ignored) {
        }
        client.send(o);
    }

    private void sendText(String s) {
        // 键盘只会送单字符，这里仍然逐字发，和输入框那条路保持一致
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                tapVk(KeyboardView.VK_RETURN);
                continue;
            }
            JSONObject o = new JSONObject();
            try {
                o.put("t", "text");
                o.put("v", String.valueOf(s.charAt(i)));
            } catch (Exception ignored) {
            }
            client.send(o);
        }
    }

    /** 发一个带修饰键的组合键：修饰键按下 → 主键按下抬起 → 修饰键抬起。 */
    /** 发一个带修饰键的组合键：修饰键依次按下 → 主键按下抬起 → 反序抬起。 */
    private void combo(int[] mods, int key) {
        if (mods == null || mods.length == 0) {
            tapVk(key);
            return;
        }
        for (int i = 0; i < mods.length; i++) {
            sendVk(mods[i], false);
        }
        tapVk(key);
        for (int i = mods.length - 1; i >= 0; i--) {
            sendVk(mods[i], true);
        }
    }

    // ------------------------------------------------------------ 回调

    @Override
    public void onStatus(String state, String detail) {
        if (state.contains("已连接")) {
            setGearState(COL_ON);
        } else if (state.contains("连接中")) {
            setGearState(COL_ING);
        } else {
            setGearState(COL_OFF);
            // 断开 / 连接失败：手柄按住的键全部抬起，电脑端掉线时也会
            // 自己收一次，这里本地先收，避免面板显示还按着的状态
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (gamepad != null) {
                        gamepad.releaseAll();
                    }
                }
            });
        }
        final String text = state + "（" + detail + "）";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (statusText != null) {
                    statusText.setText(text);
                }
                if (connectBtn != null) {
                    connectBtn.setText(client.isConnected() ? "断开" : "连接");
                }
            }
        });
    }

    @Override
    public void onReady(String machine, int width, int height) {
        if (logText != null) {
            logText.setText("已连到 " + machine + "，屏幕 " + width + "×" + height
                    + "：滑动移动光标，轻点左键，长按右键，双指滚轮；"
                    + "主键盘是完整实体布局，按住 ⇧/Ctrl 再按字母就是组合键");
        }
    }

    // ------------------------------------------------------------ 小工具

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ------------------------------------------------------------ 霓虹样式辅助

    private GradientDrawable cardBg() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(Theme.PANEL);
        d.setStroke(dp(1), Theme.LINE);
        d.setCornerRadius(dp(18));
        return d;
    }

    /** 一张圆角卡片（panel 底 + line 边），可选标题头部。 */
    private LinearLayout makeCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(14), dp(12), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(0), dp(0), dp(0), dp(12));
        card.setLayoutParams(lp);
        if (title != null) {
            card.addView(section(title));
        }
        return card;
    }

    private GradientDrawable buttonBg(boolean primary) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(primary ? Theme.ACCENT : Theme.PANEL_2);
        d.setStroke(dp(1), Theme.LINE);
        d.setCornerRadius(dp(9));
        return d;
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(widthDp),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        e.setLayoutParams(lp);
        return e;
    }

    private Button smallButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setMinWidth(dp(54));
        b.setPadding(dp(10), dp(7), dp(10), dp(7));
        b.setBackground(buttonBg(false));
        b.setTextColor(Theme.TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setMinWidth(dp(54));
        b.setPadding(dp(10), dp(7), dp(10), dp(7));
        b.setBackground(buttonBg(true));
        b.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }
}
