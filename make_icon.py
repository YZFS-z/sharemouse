# -*- coding: utf-8 -*-
"""
离线生成 ShareMouse 图标 -> assets/sharemouse.ico

打包时不需要装 PIL：本脚本只在「要改图标样子」的时候手动跑一次，
产出的 .ico 已经签入仓库。重跑：

    .venv\\Scripts\\python.exe make_icon.py

画的是一个俯视的鼠标：胶囊形机身 + 左右键分缝 + 蓝色滚轮，
加了竖直渐变和左上一道高光，缩小到 16x16 也还能看出是个鼠标。
"""

import os

from PIL import Image, ImageChops, ImageDraw, ImageFilter

OUT_PATH = os.path.join("assets", "sharemouse.ico")
SIZES = [(256, 256), (128, 128), (64, 64), (48, 48), (32, 32), (16, 16)]
SS = 4  # 超采样倍数，最后再缩回去，边缘不至于毛糙

OUTLINE = (36, 48, 66, 255)        # 机身描边：深蓝灰，比纯黑柔和
BODY_TOP = (255, 255, 255, 255)    # 渐变起点
BODY_BOT = (196, 206, 219, 255)    # 渐变终点
SEAM = (120, 132, 148, 255)        # 左右键的那条缝
WHEEL_TOP = (66, 150, 250, 255)    # 滚轮蓝
WHEEL_BOT = (20, 96, 200, 255)

# 机身几何（相对画布边长，0~1）：一枚竖放的胶囊
HW = 0.235            # 半宽
TOP = 0.075
BOTTOM = 0.925


def _geometry(px, expand=0.0):
    """机身就是一枚圆角矩形（radius=半宽，上下自然收成半圆）。"""
    e = expand * px
    box = ((0.5 - HW) * px - e, TOP * px - e,
           (0.5 + HW) * px + e, BOTTOM * px + e)
    radius = max(1.0, HW * px + e)
    return box, radius


def _paint_shapes(draw, px, expand, fill):
    box, radius = _geometry(px, expand)
    draw.rounded_rectangle(box, radius=radius, fill=fill)


def _mask_field(px, erosion=0):
    """
    把机身形状画成一张 L 通道的 mask。

    erosion>0 时先把 mask 腐蚀一圈，用来把"零件"（中缝、滚轮）限制在
    机身内部，免得小尺寸下溢出到轮廓外面去。
    """
    m = Image.new("L", (px, px), 0)
    _paint_shapes(ImageDraw.Draw(m), px, 0.0, 255)
    if erosion:
        # MinFilter 只接受奇数且 >= 3
        erosion = max(3, int(erosion) | 1)
        m = m.filter(ImageFilter.MinFilter(erosion))
    return m


def _vgrad(top, bottom, h):
    """竖直线性渐变，返回宽 1 的小图，后面按需拉伸。"""
    g = Image.new("RGBA", (1, max(2, h)))
    px = g.load()
    for i in range(h):
        t = i / max(1, h - 1)
        c = tuple(int(top[k] + (bottom[k] - top[k]) * t) for k in range(3))
        px[0, i] = c + (255,)
    return g


def draw_mouse(size, ss=SS):
    s = int(size * ss)
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # --- 1. 描边：把形状整体向外扩一圈，先铺深色
    _paint_shapes(d, s, 0.018, OUTLINE)

    # --- 2. 机身：蒙版 + 竖直渐变
    body_mask = _mask_field(s)
    grad = _vgrad(BODY_TOP, BODY_BOT, s).resize((s, s), Image.NEAREST)
    img.paste(grad, (0, 0), body_mask)

    # --- 3. 左上高光（限制在机身内，柔和一点）
    inset = _mask_field(s, erosion=int(0.05 * s))
    hl_shape = Image.new("L", (s, s), 0)
    ImageDraw.Draw(hl_shape).ellipse(
        (0.26 * s, 0.10 * s, 0.60 * s, 0.42 * s), fill=255)
    hl_alpha = ImageChops.multiply(hl_shape, inset.point(lambda v: v * 70 // 255))
    hl = Image.new("RGBA", (s, s), (255, 255, 255, 255))
    hl.putalpha(hl_alpha)
    img = Image.alpha_composite(img, hl)

    d = ImageDraw.Draw(img)
    # --- 4. 左右键的分缝：一条竖线到中部，再一条横线贯穿
    w = max(1, int(0.016 * s))
    seam_y = 0.40 * s
    x0, x1 = (0.5 - HW) * s, (0.5 + HW) * s
    d.line((0.5 * s, 0.13 * s, 0.5 * s, seam_y), fill=SEAM, width=w)
    d.line((x0 + w, seam_y, x1 - w, seam_y), fill=SEAM, width=w)

    # --- 5. 滚轮：形状 = 圆角矩形 ∩ 机身内部
    box = (0.452 * s, 0.14 * s, 0.548 * s, 0.32 * s)
    wheel_shape = Image.new("L", (s, s), 0)
    ImageDraw.Draw(wheel_shape).rounded_rectangle(
        box, radius=int(0.040 * s), fill=255)
    wheel_mask = ImageChops.multiply(wheel_shape, inset)
    wheel_body = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    wheel_body.paste(
        _vgrad(WHEEL_TOP, WHEEL_BOT, s).resize((s, s), Image.NEAREST),
        (0, 0), wheel_mask)
    img = Image.alpha_composite(img, wheel_body)
    # 滚轮描边：先整幅画上，再用机身蒙版裁回内部
    ringed = img.copy()
    ImageDraw.Draw(ringed).rounded_rectangle(
        box, radius=int(0.040 * s), outline=(12, 62, 140, 220),
        width=max(1, int(0.009 * s)))
    img = Image.composite(ringed, img, inset)

    return img.resize((size, size), Image.LANCZOS)


# ------------------------------------------------------------ 安卓端图标

ANDROID_RES = os.path.join("phone", "res")
ANDROID_BG_TOP = (248, 250, 253, 255)
ANDROID_BG_BOT = (205, 222, 248, 255)

# 传统图标密度 -> 边长
LEGACY_DENSITY = {"mdpi": 48, "hdpi": 72, "xhdpi": 96,
                  "xxhdpi": 144, "xxxhdpi": 192}
ADAPTIVE_PX = 432          # 108dp @ density 4
ADAPTIVE_CONTENT = 0.62    # 前景层里鼠标占的比例（留够安全区，别被裁掉）


def _shape_mask(size, radius_frac=0.0, circular=False):
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    if circular:
        d.ellipse((0, 0, size - 1, size - 1), fill=255)
    else:
        d.rounded_rectangle((0, 0, size - 1, size - 1),
                            radius=int(size * radius_frac), fill=255)
    return m


def android_legacy(size, circular=False):
    """
    老安卓（<8.0）用的桌面图标：淡蓝渐变底 + 居中的鼠标。

    各厂商的桌面会把 icon 裁成方/圆/圆角，所以内容要往中间收
    （这里鼠标占 78%，机身宽度只到画布的 37%）。
    """
    s = size * SS
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    mask = _shape_mask(s, 0.22 if not circular else 0.0, circular)
    img.paste(_vgrad(ANDROID_BG_TOP, ANDROID_BG_BOT, s).resize(
        (s, s), Image.NEAREST), (0, 0), mask)

    inner = int(s * 0.78)
    mouse = draw_mouse(inner, ss=1)   # 外层已经超采样过，别再乘一次
    off = (s - inner) // 2
    layer = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    layer.paste(mouse, (off, off), mouse)
    img = Image.alpha_composite(img, layer)
    return img.resize((size, size), Image.LANCZOS)


def android_foreground(size=ADAPTIVE_PX):
    """
    自适应图标的前景层：透明底 + 居中鼠标。

    Android 8+ 把它和 background 叠在一起，再由桌面裁成各自想要的形状；
    内容要留在中心 66% 的圆内，否则会被圆角/圆形 mask 削掉边。
    """
    s = size * SS
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    inner = int(s * ADAPTIVE_CONTENT)
    mouse = draw_mouse(inner, ss=1)
    off = (s - inner) // 2
    img.paste(mouse, (off, off), mouse)
    return img.resize((size, size), Image.LANCZOS)


ADAPTIVE_ICON_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon
    xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
"""

BACKGROUND_XML = """<?xml version="1.0" encoding="utf-8"?>
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="rectangle">
    <solid android:color="#EDF3FC" />
    <corners android:radius="16dp" />
</shape>
"""


def write_text(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def gen_android():
    for density, size in LEGACY_DENSITY.items():
        for kind, circular in (("ic_launcher", False),
                               ("ic_launcher_round", True)):
            out = os.path.join(ANDROID_RES, "mipmap-" + density,
                               kind + ".png")
            os.makedirs(os.path.dirname(out), exist_ok=True)
            android_legacy(size, circular).save(out)

    fg_dir = os.path.join(ANDROID_RES, "drawable-nodpi")
    os.makedirs(fg_dir, exist_ok=True)
    android_foreground().save(
        os.path.join(fg_dir, "ic_launcher_foreground.png"))

    write_text(os.path.join(ANDROID_RES, "drawable",
                            "ic_launcher_background.xml"), BACKGROUND_XML)
    for name in ("ic_launcher", "ic_launcher_round"):
        write_text(os.path.join(ANDROID_RES, "mipmap-anydpi-v26",
                                name + ".xml"), ADAPTIVE_ICON_XML)
    print("wrote android icons -> %s (legacy %s + adaptive %dpx)"
          % (ANDROID_RES, ",".join(LEGACY_DENSITY), ADAPTIVE_PX))


def main():
    os.makedirs("assets", exist_ok=True)
    base = draw_mouse(256)
    base.save(OUT_PATH, sizes=SIZES)
    size_kb = os.path.getsize(OUT_PATH) / 1024.0
    print("wrote %s (%.1f KB, sizes=%s)"
          % (OUT_PATH, size_kb, ",".join(str(s[0]) for s in SIZES)))
    gen_android()


if __name__ == "__main__":
    main()
