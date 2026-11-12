"""冻结环境下的冒烟测试：验证 exe 里键鼠共享全部模块与网络链路可用。

源码跑：  .venv\\Scripts\\python.exe frozen_smoke.py
打包跑：  dist_smoke\\frozen_smoke\\frozen_smoke.exe

应用流转、剪贴板共享、文件传送均已移除，本测试只覆盖：
键鼠共享 / 手机控制 / 局域网发现。
"""
import json
import os
import socket
import subprocess
import sys
import threading as _threading
import time

BASE_DIR = os.path.dirname(sys.executable) if getattr(
    sys, "frozen", False) else os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, BASE_DIR)

ok = fail = 0


def check(name, cond, extra=""):
    global ok, fail
    if cond:
        ok += 1
        print("[PASS]", name, extra)
    else:
        fail += 1
        print("[FAIL]", name, extra)


print("=" * 56)
print("ShareMouse frozen smoke test")
print("frozen =", getattr(sys, "frozen", False))
print("=" * 56)

# ---- 1. 键鼠共享全部模块在冻结环境能否 import ----
try:
    from sharemouse import (win32, keys, protocol, discovery, server,  # noqa
                            client, bidir, pad, hook, adbctrl)
    check("share modules import", True)
except Exception as e:
    check("share modules import", False, repr(e))
    raise SystemExit(1)

# ---- 1b. 手机控制模块（只构造、不监听，免得真去动鼠标）----
try:
    from sharemouse.pad import DEFAULT_PAD_PORT, PadServer, MAX_PADS

    check("pad default port", DEFAULT_PAD_PORT == 24803, str(DEFAULT_PAD_PORT))
    check("pad max handhelds", MAX_PADS == 4, str(MAX_PADS))
    srv = PadServer(port=24899, on_log=lambda *_a: None)
    check("pad server construct", srv.running is False and srv.peers == [],
          repr(srv.peers))
except Exception as e:
    check("pad module", False, repr(e))

# ---- 1c. adb 控制模块（不连真机，只验证可导入、能找到 adb.exe）----
try:
    from sharemouse.adbctrl import KEYS, find_adb, Adb
    p = find_adb()
    # adb 不在这台机器上不算失败——功能本来就是可选的
    check("adb executable", True, p or "adb 未安装（功能停用）")
    check("adb key table", len(KEYS) >= 5, "%d keys" % len(KEYS))
    a = Adb(p)
    check("adb construct", bool(a.adb), a.adb)
except Exception as e:
    check("adb module", False, repr(e))

# ---- 1d. 网页手柄（webpad.py + segno + 静态页，exe 里都得在）----
try:
    from sharemouse import webpad

    check("webpad import", True)
    check("webpad default port", webpad.DEFAULT_WEBPAD_PORT == 24804,
          str(webpad.DEFAULT_WEBPAD_PORT))

    class _FakePad:
        peers = []

    w = webpad.WebPadServer(_FakePad(), port=24990, token="SMOKE",
                            on_log=lambda *_a: None)
    page = w.static_path("/controller.html")
    check("网页前端已打包", page is not None and os.path.isfile(page),
          str(page))
    check("触控板样式已打包",
          w.static_path("/css/touch.css") is not None)
    check("目录穿越被挡", w.static_path("/../config.json") is None)
    check("二维码矩阵（segno 在包里）",
          len(w.qr_matrix("http://127.0.0.1:24990/?t=SMOKE")) >= 21)
    check("扫码网址带连接码",
          "t=SMOKE" in w.join_url("127.0.0.1"), w.join_url("127.0.0.1"))
    # 真起一次 HTTP 服务：确认 exe 里网页能被服务出来，不只是文件在
    import http.client as _hc

    class _TinyPad:
        peers = []

    w2 = webpad.WebPadServer(_TinyPad(), port=24991, token="SMOKE",
                             on_log=lambda *_a: None)
    try:
        w2.start()
        c = _hc.HTTPConnection("127.0.0.1", 24991, timeout=3)
        c.request("GET", "/?t=SMOKE")
        r = c.getresponse()
        body = r.read()
        c.close()
        check("网页服务返回手柄页",
              r.status == 200 and b'id="viewPad"' in body,
              str(r.status))
    finally:
        w2.stop()
except Exception as e:
    check("webpad module", False, repr(e))

# ---- 1e. 虚拟 Xbox 360 手柄后端（vgamepad）----
# 驱动没装是可选降级，不算失败；但 exe 里必须打包进 vgamepad，
# 否则用户永远走不了虚拟手柄，那种情况要 FAIL 提醒打包漏了。
try:
    from sharemouse.pad import vigem_x360_or_none, GamepadMapper

    check("vigem factory import", True)
    try:
        import vgamepad as vg

        check("vgamepad bundled", True,
              "frozen=%s" % bool(getattr(sys, "frozen", False)))
        try:
            from vgamepad import XUSB_BUTTON
            check("x360 button enum", len(list(XUSB_BUTTON)) >= 10,
                  "%d buttons" % len(list(XUSB_BUTTON)))
            vpad = vg.VX360Gamepad()
            vpad.reset()
            vpad.update()
            check("x360 pad construct", True, "ViGEmBus 驱动在位")
            # 真按一下再复位：确认 DLL 调用链通，而不只是对象建起来
            vpad.press_button(XUSB_BUTTON.XUSB_GAMEPAD_A)
            vpad.update()
            vpad.release_button(XUSB_BUTTON.XUSB_GAMEPAD_A)
            vpad.update()
            check("x360 button roundtrip", True)
        except Exception as e:
            check("x360 ViGEmBus driver", True,
                  "驱动未装（降级键盘映射）: %r" % e)
        # 工厂函数：驱动在位返回实例，不在位返回 None，两条路都要通
        got = vigem_x360_or_none(on_log=lambda *_a: None)
        check("vigem factory call", got is None or hasattr(got, "button"),
              type(got).__name__ if got is not None else "None(降级)")
    except ImportError as e:
        check("vgamepad bundled", bool(getattr(sys, "frozen", False)),
              repr(e) if getattr(sys, "frozen", False)
              else "源码环境未装 vgamepad（跳过）")
except Exception as e:
    check("vigem module", False, repr(e))

# ---- 2. win32 基础能力 ----
try:
    x, y = win32.get_cursor_pos()
    check("win32 cursor", isinstance(x, int), "cursor=(%d,%d)" % (x, y))
    vs = win32.get_virtual_screen()
    check("win32 virtual screen", len(vs) == 4 and vs[2] > 0, str(vs))
    check("win32 monitors", win32.get_monitor_count() >= 1,
          "%d monitors" % win32.get_monitor_count())
except Exception as e:
    check("win32 basics", False, repr(e))

try:
    from sharemouse.keys import hotkey_is_valid
    check("hotkey parse",
          hotkey_is_valid("ctrl+alt+s") and not hotkey_is_valid("ctrl"))
except Exception as e:
    check("hotkey parse", False, repr(e))

# ---- 3. 局域网发现（信标 + 端口扫描）----
try:
    from sharemouse import discovery

    subs = discovery.local_subnets()
    check("local_subnets", len(subs) > 0,
          " / ".join(s["cidr"] for s in subs))

    b = discovery.Beacon(24897, "kvm", {"side": "left", "screen": [1366, 768]})
    b.start()
    time.sleep(0.3)
    got = discovery.udp_discover([24897], timeout=1.5)
    b.stop()
    check("udp beacon discover", len(got) >= 1,
          " | ".join(discovery.describe(g) for g in got))
    if got:
        check("beacon identity", got[0]["services"][0]["kind"] == "kvm",
              got[0]["services"][0].get("info", ""))
except Exception as e:
    check("lan discovery", False, repr(e))

try:
    import socket as _sk
    from sharemouse.protocol import encode as _encode

    loopback = {"ip": "127.0.0.1", "mask": "255.255.255.0", "prefix": 24,
                "network": "127.0.0.0", "broadcast": "127.0.0.255",
                "cidr": "127.0.0.0/24", "size": 256}
    lst = _sk.socket(_sk.AF_INET, _sk.SOCK_STREAM)
    lst.setsockopt(_sk.SOL_SOCKET, _sk.SO_REUSEADDR, 1)
    lst.bind(("127.0.0.1", 24898))
    lst.listen(8)

    def _serve():
        while True:
            try:
                c, _a = lst.accept()
            except OSError:
                return
            try:
                c.sendall(_encode({"t": "hello", "side": "right",
                                   "screen": [1920, 1080]}))
            except OSError:
                pass
            c.close()

    _threading.Thread(target=_serve, daemon=True).start()
    time.sleep(0.2)
    res = discovery.scan_lan([24898], timeout=0.2, workers=64,
                             resolve=False, subnets=[loopback])
    hit = next((r for r in res if r["ip"] == "127.0.0.1"), None)
    check("tcp scan fallback", hit is not None, "%d 台" % len(res))
    if hit:
        check("scan identifies kvm service",
              hit["services"][0]["kind"] == "kvm", str(hit["services"]))
    lst.close()
except Exception as e:
    check("tcp scan fallback", False, repr(e))

# ---- 4. 键鼠共享协议回环（行分隔 JSON，双向互通的一条链路）----
try:
    from sharemouse.protocol import Connection

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    port = srv.getsockname()[1]
    got = {}

    def serve():
        c, _ = srv.accept()
        conn = Connection(c)
        got["hello"] = conn.recv()
        conn.send({"t": "hello", "side": "left"})
        c.close()

    _threading.Thread(target=serve, daemon=True).start()
    time.sleep(0.2)
    cli = socket.create_connection(("127.0.0.1", port), timeout=3)
    cconn = Connection(cli)
    cconn.send({"t": "hello", "side": "right"})
    got["reply"] = cconn.recv()
    cli.close()
    srv.close()
    check("kvm protocol loopback",
          bool(got.get("hello")) and bool(got.get("reply"))
          and got["reply"].get("side") == "left",
          json.dumps(got, ensure_ascii=False))
except Exception as e:
    check("kvm protocol loopback", False, repr(e))

print("=" * 56)
print("PASS %d / FAIL %d" % (ok, fail))
print("=" * 56)
sys.exit(1 if fail else 0)
