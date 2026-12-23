package com.sharemouse.pad;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * 二维码解码核心 —— 扫码连接被控手机用。
 *
 * 只依赖 ZXing core（纯 Java，不依赖 android.*），因此可以脱离 Android 在 JVM 上单测：
 * 把被控端 qrcode.js 生成的真实二维码像素喂进来，验证能解出同一段 join URL。
 *
 * 被控端二维码内容形如：http://192.168.1.5:24805/?t=ABC123
 * 解出文本后交给 {@link PhoneClient#parseJoinUrl(String)} 解析出 IP/端口/连接码。
 *
 * 两个解码入口：
 *  - {@link #decodeArgb(int[], int, int)} —— 测试用（ARGB_8888 像素）
 *  - {@link #decodeYuv(byte[], int, int)} —— 相机 NV21 预览帧（Y 在前）
 */
public final class QrDecoder {

    private final MultiFormatReader reader;

    public QrDecoder() {
        reader = new MultiFormatReader();
        // 只解 QR：更快、更准，避免把别的码型误当成连接串。
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        reader.setHints(hints);
    }

    /** 从 ARGB_8888 像素解码（自动化测试入口）。返回文本，失败返回 null。 */
    public String decodeArgb(int[] pixels, int width, int height) {
        if (pixels == null || width <= 0 || height <= 0) return null;
        return decode(new RGBLuminanceSource(width, height, pixels));
    }

    /**
     * 从相机 NV21 帧解码。NV21 布局 = width*height 个 Y 字节在前，随后是交错 VU。
     * PlanarYUVLuminanceSource 只取前面的 Y 平面，正好匹配。
     */
    public String decodeYuv(byte[] yuv, int width, int height) {
        if (yuv == null || width <= 0 || height <= 0) return null;
        if (yuv.length < width * height) return null;
        return decode(new PlanarYUVLuminanceSource(
                yuv, width, height, 0, 0, width, height, false));
    }

    /** 从 NV21 帧的指定裁剪区解码（给扫描框用，减少边缘干扰、更快）。 */
    public String decodeYuv(byte[] yuv, int width, int height,
                            int left, int top, int cropW, int cropH) {
        if (yuv == null || width <= 0 || height <= 0) return null;
        if (yuv.length < width * height) return null;
        left = Math.max(0, Math.min(left, width - 1));
        top = Math.max(0, Math.min(top, height - 1));
        cropW = Math.max(1, Math.min(cropW, width - left));
        cropH = Math.max(1, Math.min(cropH, height - top));
        return decode(new PlanarYUVLuminanceSource(
                yuv, width, height, left, top, cropW, cropH, false));
    }

    private String decode(LuminanceSource src) {
        try {
            Result r = reader.decode(new BinaryBitmap(new HybridBinarizer(src)));
            return r == null ? null : r.getText();
        } catch (Exception ignored) {
            // NotFoundException / FormatException / ChecksumException 等都视为「没扫到」。
            return null;
        }
    }

    /**
     * 把 0/1 模块矩阵渲染成 ARGB 像素（测试辅助）。
     * 每模块放大 scale 倍，四周留 quiet 个模块的白边（QR 解码必需的静区）。
     */
    public static int[] render(boolean[][] modules, int scale, int quiet) {
        int n = modules.length;
        int w = (n + quiet * 2) * scale;
        int[] px = new int[w * w];
        java.util.Arrays.fill(px, 0xFFFFFFFF);   // 白
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                if (!modules[r][c]) continue;
                for (int dy = 0; dy < scale; dy++) {
                    int y = (r + quiet) * scale + dy;
                    int row = y * w;
                    for (int dx = 0; dx < scale; dx++) {
                        px[row + (c + quiet) * scale + dx] = 0xFF000000;   // 黑
                    }
                }
            }
        }
        return px;
    }

    /** 把整个向量（N×N 的 0/1 文本块）解析成矩阵。 */
    public static boolean[][] parseMatrix(String[] rows, int n) {
        boolean[][] m = new boolean[n][n];
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                m[r][c] = r < rows.length && c < rows[r].length() && rows[r].charAt(c) == '1';
            }
        }
        return m;
    }
}
