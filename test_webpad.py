# -*- coding: utf-8 -*-
"""网页手柄（webpad.py）端到端自测：真 HTTP + 真 WebSocket 握手。

注入层用假实现：win32 换成记账函数，vgamepad 换成 FakeX360，
所以测试不会真去挪鼠标 / 建系统手柄，但协议链路全是真的。
"""
from __future__ import annotations

import base64
import hashlib
import http.client
import json
import os
import socket
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from sharemouse import pad as pad_mod          # noqa: E402
from sharemouse import webpad as web_mod       # noqa: E402

PASSED = 0
FAILED = 0


def check(name, cond, extra=""):
    global PASSED, FAILED
    if cond:
        PASSED += 1
    else:
        FAILED += 1
        print("[FAIL]", name, extra)


# ---------------------------------------------------------------- 假注入层
CALLS = []
CURSOR = [100, 100]


def fake_vk(v, up):
    CALLS.append(("vk", v, up))


def fake_button(b, down):
    CALLS.append(("button", b, down))


def fake_wheel(d, h):
    CALLS.append(("wheel", d, h))


def fake_text(v):
    CALLS.append(("text", v))


def fake_pos():
    return tuple(CURSOR)


def fake_setpos(x, y):
    CURSOR[0], CURSOR[1] = x, y
    CALLS.append(("pos", x, y))


def fake_screen():
    return (0, 0, 1920, 1080)


pad_mod.win32.inject_vk = fake_vk
pad_mod.win32.inject_mouse_button = fake_button
pad_mod.win32.inject_wheel = fake_wheel
pad_mod.win32.inject_text = fake_text
pad_mod.win32.get_cursor_pos = fake_pos
pad_mod.win32.set_cursor_pos = fake_setpos
pad_mod.win32.get_virtual_screen = fake_screen


class FakeX360:
    def __init__(self):
        self.buttons = []
        self.triggers = []
        self.sticks = []
        self.resets = 0

    def button(self, name, down):
        self.buttons.append((name, down))

    def trigger(self, side, value):
        self.triggers.append((side, value))

    def stick(self, side, x, y):
        self.sticks.append((side, x, y))

    def release(self):
        self.resets += 1


MADE = []
orig_vigem = pad_mod.ViGEmX360Pad
pad_mod.ViGEmX360Pad = lambda: (MADE.append(FakeX360()) or MADE[-1])


# ---------------------------------------------------------------- WS 客户端
class WS:
    """最小 WebSocket 客户端：客户端帧必须带掩码（RFC 6455）。"""

    def __init__(self, port, token_in_path=True, origin=None):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=3)
        self.sock.settimeout(3)
        key = base64.b64encode(os.urandom(16)).decode()
        path = "/ws"
        req = ("GET %s HTTP/1.1\r\nHost: 127.0.0.1:%d\r\n"
               "Upgrade: websocket\r\nConnection: Upgrade\r\n"
               "Sec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n"
               % (path, port, key))
        if origin:
            req += "Origin: %s\r\n" % origin
        req += "\r\n"
        self.sock.sendall(req.encode("ascii"))
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise RuntimeError("handshake EOF")
            buf += chunk
        self.head, self.buf = buf.split(b"\r\n\r\n", 1)
        self.key = key

    def send(self, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        mask = os.urandom(4)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(data))
        n = len(data)
        head = bytearray([0x81])
        if n < 126:
            head.append(0x80 | n)
        elif n < 65536:
            head.append(0x80 | 126)
            head += struct.pack(">H", n)
        else:
            head.append(0x80 | 127)
            head += struct.pack(">Q", n)
        self.sock.sendall(bytes(head) + mask + masked)

    def _read(self, n):
        while len(self.buf) < n:
            try:
                chunk = self.sock.recv(65536)
            except socket.timeout:
                return None
            if not chunk:
                return None
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def recv(self, timeout=2.0):
        self.sock.settimeout(timeout)
        hdr = self._read(2)
        if not hdr:
            return None
        opcode = hdr[0] & 0x0F
        n = hdr[1] & 0x7F
        if n == 126:
            ext = self._read(2)
            n = struct.unpack(">H", ext)[0] if ext else 0
        elif n == 127:
            ext = self._read(8)
            n = struct.unpack(">Q", ext)[0] if ext else 0
        payload = self._read(n)
        if payload is None or opcode == 0x8:
            return None
        if opcode != 0x1:
            return self.recv(timeout)
        return json.loads(payload.decode("utf-8"))

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def http_get(port, path):
    c = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        c.request("GET", path)
        r = c.getresponse()
        return r.status, r.getheader("Content-Type", ""), r.read()
    finally:
        c.close()


def wait_for(fn, timeout=3.0):
    end = time.time() + timeout
    while time.time() < end:
        if fn():
            return True
        time.sleep(0.03)
    return False


print("=" * 60)
print("网页手柄（webpad.py）端到端自测")
print("=" * 60)

PORT = 24961
WEB_PORT = 24962
TOKEN = "ABC123"

srv = pad_mod.PadServer(port=PORT, gamepad_backend="auto",
                        on_log=lambda *_a: None)
srv.start()
web = web_mod.WebPadServer(srv, port=WEB_PORT, token=TOKEN,
                           on_log=lambda *_a: None)
try:
    web.start()
    check("webpad running", web.running)
    check("join_url 带连接码",
          web.join_url("192.168.1.8") ==
          "http://192.168.1.8:%d/?t=%s" % (WEB_PORT, TOKEN),
          web.join_url("192.168.1.8"))
    check("二维码矩阵非空", len(web.qr_matrix()) >= 21,
          str(len(web.qr_matrix())))

    # ---- 1. 静态页
    code, ct, body = http_get(WEB_PORT, "/?t=" + TOKEN)
    check("扫码落地页 200", code == 200, str(code))
    check("落地页是手柄页", b"ShareMouse" in body and b'id="viewPad"' in body)
    check("落地页含触控板视图", b'id="viewTouch"' in body)
    code, ct, body = http_get(WEB_PORT, "/css/touch.css")
    check("触控板样式可取", code == 200 and b".touch-area" in body, str(code))
    code, _, _ = http_get(WEB_PORT, "/js/controller.js")
    check("前端 JS 可取", code == 200, str(code))
    code, _, body = http_get(WEB_PORT, "/api/info")
    check("api/info 返回 JSON", code == 200 and
          json.loads(body.decode()).get("app") == "ShareMouse", repr(body[:80]))
    check("目录穿越被挡", web.static_path("/../config.json") is None)
    code, _, _ = http_get(WEB_PORT, "/nope.js")
    check("不存在的文件 404", code == 404, str(code))

    # ---- 2. WS 握手
    a = WS(WEB_PORT)
    head = a.head.decode("latin1")
    check("WS 握手 101", "101 Switching Protocols" in head, repr(head[:60]))
    expect = base64.b64encode(hashlib.sha1(
        (a.key + web_mod._WS_GUID).encode()).digest()).decode()
    check("Sec-WebSocket-Accept 正确", expect in head, repr(head))

    # 错误 token 必须被拒
    a.send({"type": "join", "role": "controller", "token": "WRONG"})
    err = a.recv()
    check("错连接码收到 error", isinstance(err, dict)
          and err.get("type") == "error", repr(err))
    a.close()

    # ---- 3. 正常 join → 独立手柄位
    CALLS.clear()
    a = WS(WEB_PORT)
    a.send({"type": "join", "role": "controller", "token": TOKEN})
    joined = a.recv()
    check("join 回 joined", isinstance(joined, dict)
          and joined.get("type") == "joined", repr(joined))
    check("网页手柄拿到 1 号位",
          joined.get("index") == 1 and joined.get("hostOnline") is True,
          repr(joined))
    check("握手后建了一个虚拟手柄", len(MADE) == 1, str(len(MADE)))
    check("peers 里标了来源 web",
          wait_for(lambda: any(p.get("source") == "web" for p in srv.peers)),
          repr(srv.peers))

    # ---- 4. MobiPad input 协议 → 摇杆 / 按钮
    state = {
        "axes": {"lx": 0.5, "ly": -0.3, "rx": 1.0, "ry": 0.0},
        "buttons": {"a": 1, "right": 1, "l2": 1},
    }
    a.send({"type": "input", "state": state, "ts": 1})
    check("左摇杆透传且 y 取反",
          wait_for(lambda: (0, 0.5, 0.3) in MADE[0].sticks),
          repr(MADE[0].sticks))
    check("右摇杆透传",
          wait_for(lambda: (1, 1.0, 0.0) in MADE[0].sticks),
          repr(MADE[0].sticks))
    check("A 按钮 → a", wait_for(lambda: ("a", True) in MADE[0].buttons),
          repr(MADE[0].buttons))
    check("十字右 → dr", wait_for(lambda: ("dr", True) in MADE[0].buttons),
          repr(MADE[0].buttons))
    check("L2 → 左扳机全行程",
          wait_for(lambda: (0, 1.0) in MADE[0].triggers),
          repr(MADE[0].triggers))

    # 抬起只发一次（边沿检测）
    a.send({"type": "input", "state": {
        "axes": {"lx": 0, "ly": 0, "rx": 0, "ry": 0},
        "buttons": {"a": 1, "right": 1, "l2": 1}}})
    time.sleep(0.2)
    check("状态不变不重复按", MADE[0].buttons.count(("a", True)) == 1,
          repr(MADE[0].buttons))
    a.send({"type": "input", "state": {
        "axes": {"lx": 0, "ly": 0, "rx": 0, "ry": 0},
        "buttons": {}}})
    check("抬手发 release",
          wait_for(lambda: ("a", False) in MADE[0].buttons),
          repr(MADE[0].buttons))

    # ---- 5. ShareMouse 原生协议（触控板 / 键盘视图）
    CALLS.clear()
    CURSOR[0], CURSOR[1] = 100, 100
    a.send({"t": "mm", "dx": 30, "dy": -20})
    check("原生 mm 移动光标",
          wait_for(lambda: CURSOR == [130, 80]), repr(CURSOR))
    a.send({"t": "m", "b": 0, "d": True})
    a.send({"t": "text", "v": "你好"})
    a.send({"t": "vk", "v": 13, "u": False})
    check("原生 m/text/vk 都转发",
          wait_for(lambda: ("button", 0, True) in CALLS
                   and ("text", "你好") in CALLS
                   and ("vk", 13, False) in CALLS), repr(CALLS))

    # ---- 6. 第二个网页手柄：独立设备、互不串台
    b = WS(WEB_PORT)
    b.send({"type": "join", "role": "controller", "token": TOKEN})
    j2 = b.recv()
    check("第二台拿到 2 号位", isinstance(j2, dict)
          and j2.get("index") == 2, repr(j2))
    check("建了第二个虚拟手柄", len(MADE) == 2, str(len(MADE)))
    b.send({"type": "input", "state": {
        "axes": {"lx": 0, "ly": 0, "rx": 0, "ry": 0},
        "buttons": {"b": 1}}})
    check("2 号只收到自己的 B",
          wait_for(lambda: ("b", True) in MADE[1].buttons),
          repr(MADE[1].buttons))
    check("1 号没被串台", ("b", True) not in MADE[0].buttons,
          repr(MADE[0].buttons))

    # ---- 7. 一台掉线只归位自己
    a.close()
    check("1 号掉线只 reset 自己",
          wait_for(lambda: MADE[0].resets >= 1 and MADE[1].resets == 0),
          "r0=%d r1=%d" % (MADE[0].resets, MADE[1].resets))
    check("2 号仍在 peers",
          wait_for(lambda: [p["i"] for p in srv.peers] == [2]),
          repr(srv.peers))

    # ---- 8. 满员（APK 通道与网页通道共享 4 个位）
    # 此时 b 占 2 号；1/3/4 还空着，c/d/e 正好填满，f 才是第 5 台。
    c = WS(WEB_PORT)
    c.send({"type": "join", "role": "controller", "token": TOKEN})
    d = WS(WEB_PORT)
    d.send({"type": "join", "role": "controller", "token": TOKEN})
    e = WS(WEB_PORT)
    e.send({"type": "join", "role": "controller", "token": TOKEN})
    time.sleep(0.3)
    check("四个手柄位都占满", len(srv.peers) == 4, repr(srv.peers))
    f = WS(WEB_PORT)
    f.send({"type": "join", "role": "controller", "token": TOKEN})
    j5 = f.recv()
    check("第 5 台被拒（上限 4）", isinstance(j5, dict)
          and j5.get("type") == "error"
          and "满" in j5.get("message", ""), repr(j5))
    for w in (b, c, d, e, f):
        w.close()
    check("全部断开后手柄位归还",
          wait_for(lambda: srv.peers == []), repr(srv.peers))

    # ---- 9. ping / pong
    p = WS(WEB_PORT)
    p.send({"type": "join", "role": "controller", "token": TOKEN})
    p.recv()
    p.send({"type": "ping", "t": 12345})
    pong = p.recv()
    check("ping 回 pong", isinstance(pong, dict)
          and pong.get("type") == "pong" and pong.get("t") == 12345,
          repr(pong))
    p.close()
finally:
    web.stop()
    srv.stop()
    pad_mod.ViGEmX360Pad = orig_vigem

check("stop 后不再 running", not web.running and not srv.running)

print("=" * 60)
print("PASS %d / FAIL %d" % (PASSED, FAILED))
print("=" * 60)
sys.exit(1 if FAILED else 0)
