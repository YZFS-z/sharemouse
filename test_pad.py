# -*- coding: utf-8 -*-
"""
自测：手机控制（PadServer）。

把 win32 里真正会动硬件的注入函数换成"记账"的假实现 —— 测试不能真的去
挪用户的鼠标、敲用户的键盘，但又要确认指令被翻译成了正确的调用。

服务器端的行为也不再依赖真实网络时钟：开一个临时端口、本机连上去，
收发的都是内存里的字节。
"""

import os
import socket
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from sharemouse import pad as pad_mod                      # noqa: E402
from sharemouse.protocol import Connection                 # noqa: E402

PASSED = FAILED = 0


def check(name, cond, extra=""):
    global PASSED, FAILED
    if cond:
        PASSED += 1
    else:
        FAILED += 1
        print("  [FAIL] %s %s" % (name, extra))


# ---------------------------------------------------------------- 假注入层

calls = []


def fake_inject_button(b, down):
    calls.append(("button", b, down))


def fake_inject_wheel(d, h=False):
    calls.append(("wheel", d, h))


def fake_inject_vk(v, up):
    calls.append(("vk", v, up))


def fake_inject_text(t):
    calls.append(("text", t))


CURSOR = [100, 100]
SCREEN = (0, 0, 1920, 1080)


def fake_get_cursor():
    return tuple(CURSOR)


def fake_set_cursor(x, y):
    CURSOR[0], CURSOR[1] = x, y
    calls.append(("pos", x, y))


def fake_screen():
    return SCREEN


pad_mod.win32.inject_mouse_button = fake_inject_button
pad_mod.win32.inject_wheel = fake_inject_wheel
pad_mod.win32.inject_vk = fake_inject_vk
pad_mod.win32.inject_text = fake_inject_text
pad_mod.win32.get_cursor_pos = fake_get_cursor
pad_mod.win32.set_cursor_pos = fake_set_cursor
pad_mod.win32.get_virtual_screen = fake_screen

# ---- 辅助：连上一个临时端口，返回 (server, Connection)


def spin_up(port, pin="", gamepad_backend="kbd"):
    # gamepad_backend 默认 "kbd"：装了 ViGEmBus 的机器上 auto 会走虚拟
    # 手柄，键盘映射那几组就什么都验不到了 —— 要显式选后端。
    logs = []
    peers = []
    srv = pad_mod.PadServer(port=port, pin=pin,
                            gamepad_backend=gamepad_backend,
                            on_log=lambda *a: logs.append(" ".join(
                                str(x) for x in a)),
                            on_peer=lambda p: peers.append(p))
    srv.start()
    deadline = time.time() + 3
    conn = None
    while time.time() < deadline:
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=0.5)
            sock.settimeout(2)
            conn = Connection(sock)
            break
        except OSError:
            time.sleep(0.05)
    return srv, conn, logs, peers


print("=" * 60)
print("手机控制（PadServer）自测")
print("=" * 60)

PORT = 24937
srv, conn, logs, peers = spin_up(PORT)
check("能连上", conn is not None)
check("running 为真", srv.running)

# ---- 1. 握手
if conn is not None:
    conn.send({"t": "hello"})
    msg = conn.recv()
    check("hello 应答 ready", isinstance(msg, dict) and msg.get("t") == "ready",
          repr(msg))
    check("ready 带上屏幕尺寸", isinstance(msg, dict)
          and msg.get("screen") == [1920, 1080], repr(msg))
    check("ready 带手柄编号和上限", isinstance(msg, dict)
          and msg.get("pad") == 1 and msg.get("max") == 4, repr(msg))

    # ---- 2. ping / pong
    conn.send({"t": "ping"})
    check("ping 回 pong", conn.recv() == {"t": "pong"})

    # ---- 3. 相对移动
    calls.clear()
    CURSOR[0], CURSOR[1] = 100, 100
    conn.send({"t": "mm", "dx": 30, "dy": -20})
    time.sleep(0.25)
    check("mm 产生一次落点", len(calls) == 1, repr(calls))
    check("mm 落到正确坐标", CURSOR == [130, 80], repr(CURSOR))

    # ---- 4. 越界要被夹住
    CURSOR[0], CURSOR[1] = 5, 5
    conn.send({"t": "mm", "dx": -500, "dy": -500})
    time.sleep(0.25)
    check("越界被夹到左上角", CURSOR == [0, 0], repr(CURSOR))

    # ---- 5. 鼠标按键
    calls.clear()
    conn.send({"t": "m", "b": 0, "d": True})
    conn.send({"t": "m", "b": 0, "d": False})
    conn.send({"t": "m", "b": 1, "d": True})
    time.sleep(0.25)
    check("三次按键都到了", calls == [("button", 0, True),
                                 ("button", 0, False),
                                 ("button", 1, True)], repr(calls))

    # ---- 6. 滚轮
    calls.clear()
    conn.send({"t": "w", "d": -120})
    time.sleep(0.2)
    check("滚轮转发", calls == [("wheel", -120, False)], repr(calls))

    # ---- 7. 虚拟键 + 文本
    calls.clear()
    conn.send({"t": "vk", "v": 13, "u": False})
    conn.send({"t": "vk", "v": 13, "u": True})
    conn.send({"t": "text", "v": "你好"})
    time.sleep(0.25)
    check("vk 按下抬起各一次",
          calls[:2] == [("vk", 13, False), ("vk", 13, True)], repr(calls))
    check("文本整串透传", ("text", "你好") in calls, repr(calls))

    # ---- 7b. 组合按动：多修饰键依次按下、反序抬起
    # （手机键盘"按住 Ctrl+Shift 再按 Esc"发出来的就是这一串）
    calls.clear()
    seq = [(0x11, False), (0x10, False),   # Ctrl 按下、Shift 按下
           (0x1B, False), (0x1B, True),    # Esc 按下、抬起
           (0x10, True), (0x11, True)]     # Shift 抬起、Ctrl 抬起（反序）
    for v, u in seq:
        conn.send({"t": "vk", "v": v, "u": u})
    time.sleep(0.3)
    check("多修饰键组合按序注入",
          calls == [("vk", v, u) for v, u in seq], repr(calls))

    # ---- 7c. 手柄：左摇杆 → WASD（死区 / 斜推 / 回中）
    calls.clear()
    conn.send({"t": "ax", "i": 0, "x": 0.0, "y": 0.0})
    conn.send({"t": "ax", "i": 0, "x": 0.1, "y": -0.1})   # 死区内
    conn.send({"t": "ax", "i": 7, "x": 0.9, "y": 0.9})    # 不存在的摇杆
    time.sleep(0.25)
    check("摇杆死区内 / 非法摇杆不按键", calls == [], repr(calls))

    conn.send({"t": "ax", "i": 0, "x": 0.9, "y": 0.0})
    time.sleep(0.2)
    check("右推 = D 按下", calls == [("vk", 0x44, False)], repr(calls))
    conn.send({"t": "ax", "i": 0, "x": 0.9, "y": -0.8})   # 斜推：D + W
    time.sleep(0.2)
    check("斜推补按 W", ("vk", 0x57, False) in calls, repr(calls))
    check("斜推不重复按 D", calls.count(("vk", 0x44, False)) == 1, repr(calls))
    conn.send({"t": "ax", "i": 0, "x": 0.0, "y": 0.0})    # 回中
    time.sleep(0.2)
    check("回中把 D 和 W 都抬起",
          sorted(c for c in calls if c[0] == "vk" and c[2])
          == sorted([("vk", 0x44, True), ("vk", 0x57, True)]), repr(calls))

    # ---- 7d. 手柄：右摇杆 → 鼠标视角
    CURSOR[0], CURSOR[1] = 100, 100
    calls.clear()
    conn.send({"t": "ax", "i": 1, "x": 1.0, "y": -0.5})
    time.sleep(0.2)
    check("右摇杆推满 = 鼠标位移", CURSOR == [122, 89], repr(CURSOR))

    # ---- 7e. 手柄：按钮 → 映射表（A=空格 / LT=鼠标左键）
    calls.clear()
    conn.send({"t": "gp", "b": "a", "d": True})
    conn.send({"t": "gp", "b": "a", "d": True})           # 重复按下幂等
    conn.send({"t": "gp", "b": "lt", "d": True})
    conn.send({"t": "gp", "b": "nope", "d": True})        # 未知按钮忽略
    time.sleep(0.25)
    check("A = 空格按下", ("vk", 0x20, False) in calls, repr(calls))
    check("重复按下只发一次", calls.count(("vk", 0x20, False)) == 1, repr(calls))
    check("LT = 鼠标左键", ("button", 0, True) in calls, repr(calls))
    conn.send({"t": "gp", "b": "a", "d": False})
    conn.send({"t": "gp", "b": "a", "d": False})          # 重复抬起幂等
    time.sleep(0.2)
    check("A 抬起", calls.count(("vk", 0x20, True)) == 1, repr(calls))
    conn.send({"t": "gp", "b": "du", "d": True})
    time.sleep(0.2)
    check("十字上 = 方向上", ("vk", 0x26, False) in calls, repr(calls))

    # ---- 7f. 手柄：虚拟 Xbox 360 后端（键盘映射的游戏不认它）
    #     真后端是 vgamepad+ViGEmBus，这里注入假后端验证映射和接线：
    #     摇杆透传且 y 取反（手机 y 向下、手柄 y 向上）、按钮走 XUSB、
    #     扳机走模拟轴、掉线 reset；此模式下键盘鼠标一次都不该被调用。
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

    fake = FakeX360()
    orig_vigem = pad_mod.ViGEmX360Pad
    pad_mod.ViGEmX360Pad = lambda: fake
    try:
        PORT3 = 24939
        srv3, conn3, logs3, _ = spin_up(PORT3, gamepad_backend="auto")
        calls.clear()
        conn3.send({"t": "ax", "i": 0, "x": 0.5, "y": -0.3})
        time.sleep(0.15)
        check("虚拟手柄：左摇杆透传且 y 取反",
              (0, 0.5, 0.3) in fake.sticks, repr(fake.sticks))
        conn3.send({"t": "ax", "i": 1, "x": 1.0, "y": 0.0})
        time.sleep(0.15)
        check("虚拟手柄：右摇杆透传",
              (1, 1.0, 0.0) in fake.sticks, repr(fake.sticks))
        conn3.send({"t": "gp", "b": "a", "d": True})
        conn3.send({"t": "gp", "b": "dr", "d": True})
        conn3.send({"t": "gp", "b": "lt", "d": True})
        conn3.send({"t": "gp", "b": "rt", "d": True})
        time.sleep(0.2)
        check("虚拟手柄：A 按下", ("a", True) in fake.buttons,
              repr(fake.buttons))
        check("虚拟手柄：十字右按下", ("dr", True) in fake.buttons,
              repr(fake.buttons))
        check("虚拟手柄：左扳机全行程", (0, 1.0) in fake.triggers,
              repr(fake.triggers))
        check("虚拟手柄：右扳机全行程", (1, 1.0) in fake.triggers,
              repr(fake.triggers))
        check("虚拟手柄：键盘鼠标零注入", len(calls) == 0, repr(calls))
        conn3.send({"t": "gp", "b": "lt", "d": False})
        time.sleep(0.2)
        check("虚拟手柄：左扳机回位", (0, 0.0) in fake.triggers,
              repr(fake.triggers))
        conn3.close()
        deadline = time.time() + 3
        while time.time() < deadline and srv3.peers:
            time.sleep(0.05)
        time.sleep(0.2)
        check("虚拟手柄：掉线 reset", fake.resets >= 1, repr(fake.resets))
        srv3.stop()
        check("虚拟手柄：stop 后再 reset", fake.resets >= 2,
              repr(fake.resets))
    finally:
        pad_mod.ViGEmX360Pad = orig_vigem

    # ---- 7g. 虚拟手柄多实例：两台手机 = 两个独立手柄
    #     vgamepad 每建一个 VX360Gamepad 就是一个独立 X360 设备，
    #     这里用「每次调用返回新假后端」的工厂验证两条连接各建各的、
    #     各按各的、一条掉线只 reset 自己那一个。
    class FakeX360Factory:
        def __init__(self):
            self.made = []

        def __call__(self):
            f = FakeX360()
            self.made.append(f)
            return f

    factory = FakeX360Factory()
    orig_vigem = pad_mod.ViGEmX360Pad
    pad_mod.ViGEmX360Pad = factory
    try:
        PORT4 = 24942
        srv4, conn_a, logs4, _ = spin_up(PORT4, gamepad_backend="auto")
        sock_b = socket.create_connection(("127.0.0.1", PORT4), timeout=2)
        conn_b = Connection(sock_b)
        time.sleep(0.5)
        check("多手柄：建了两个独立后端", len(factory.made) == 2,
              repr(len(factory.made)))
        conn_a.send({"t": "gp", "b": "a", "d": True})
        conn_b.send({"t": "gp", "b": "b", "d": True})
        time.sleep(0.3)
        check("多手柄：1 号只收到自己的 A",
              factory.made[0].buttons == [("a", True)],
              repr(factory.made[0].buttons))
        check("多手柄：2 号只收到自己的 B",
              factory.made[1].buttons == [("b", True)],
              repr(factory.made[1].buttons))
        conn_a.close()
        deadline = time.time() + 3
        while time.time() < deadline and len(srv4.peers) > 1:
            time.sleep(0.05)
        time.sleep(0.3)
        check("多手柄：1 号掉线只 reset 自己",
              factory.made[0].resets == 1 and factory.made[1].resets == 0,
              "r0=%d r1=%d" % (factory.made[0].resets,
                               factory.made[1].resets))
        conn_b.send({"t": "gp", "b": "x", "d": True})
        time.sleep(0.25)
        check("多手柄：2 号不受影响继续收键",
              factory.made[1].buttons == [("b", True), ("x", True)],
              repr(factory.made[1].buttons))
        conn_b.close()
        srv4.stop()
    finally:
        pad_mod.ViGEmX360Pad = orig_vigem

    # ---- 8. 掉线 -> 上层收到 None；按着的键全部抬起
    calls.clear()
    conn.send({"t": "ax", "i": 0, "x": 1.0, "y": 0.0})    # D 按住
    conn.send({"t": "gp", "b": "a", "d": True})           # 空格按住
    time.sleep(0.25)
    conn.close()

deadline = time.time() + 3
while time.time() < deadline and srv.peers:
    time.sleep(0.05)
check("断开后 peers 归位", srv.peers == [], repr(srv.peers))
time.sleep(0.3)
check("掉线抬起 D", ("vk", 0x44, True) in calls, repr(calls))
check("掉线抬起空格", ("vk", 0x20, True) in calls, repr(calls))
srv.stop()
check("stop 之后不再 running", not srv.running)

# ---- 9. PIN：错的要被踢掉
PORT2 = 24938
srv2, conn2, logs2, _ = spin_up(PORT2, pin="2468")
conn2.send({"t": "hello"})
reply = conn2.recv()
check("没验 PIN 时先回 deny", reply == {"t": "deny", "why": "需要 PIN"},
      repr(reply))
conn2.close()

conn3 = socket.create_connection(("127.0.0.1", PORT2), timeout=2)
conn3.sendall(b'{"t":"auth","pin":"2468"}\n')
time.sleep(0.3)
buf = b""
conn3.settimeout(2)
try:
    while b"\n" not in buf:
        chunk = conn3.recv(4096)
        if not chunk:
            break
        buf += chunk
except OSError:
    pass
check("PIN 正确后回 ready", b'"ready"' in buf, repr(buf))
conn3.close()
srv2.stop()

# ---- 10. 多连接并存：两条各按各的，一条掉线只归位自己
PORT3 = 24939
srv3, c_a, logs3, peers3 = spin_up(PORT3)
time.sleep(0.3)
sock_b = socket.create_connection(("127.0.0.1", PORT3), timeout=2)
c_b = Connection(sock_b)
time.sleep(0.5)
check("两条连接都登记在案", len(srv3.peers) == 2, repr(srv3.peers))
check("手柄位按顺序分到 1 和 2", [p["i"] for p in srv3.peers] == [1, 2],
      repr(srv3.peers))
calls.clear()
c_a.send({"t": "gp", "b": "a", "d": True})     # 1 号按 A = 空格
c_b.send({"t": "gp", "b": "b", "d": True})     # 2 号按 B = J
time.sleep(0.3)
check("多连接：1 号的 A=空格到了", ("vk", 0x20, False) in calls, repr(calls))
check("多连接：2 号的 B=J 到了", ("vk", 0x4A, False) in calls, repr(calls))

# 1 号推着左摇杆（D 按住）时掉线：只许抬起 1 号的东西
calls.clear()
c_a.send({"t": "ax", "i": 0, "x": 1.0, "y": 0.0})
time.sleep(0.2)
c_a.close()
time.sleep(0.5)
check("多连接：1 号掉线抬起它的 D", ("vk", 0x44, True) in calls, repr(calls))
check("多连接：1 号掉线后 2 号还在",
      [p["i"] for p in srv3.peers] == [2], repr(srv3.peers))

# 2 号继续按，仍然生效
calls.clear()
c_b.send({"t": "gp", "b": "x", "d": True})
time.sleep(0.25)
check("多连接：2 号后续按键仍然生效", ("vk", 0x4B, False) in calls,
      repr(calls))

# 断开腾出的位要回收：新连接拿到 1 号位
sock_c = socket.create_connection(("127.0.0.1", PORT3), timeout=2)
c_c = Connection(sock_c)
time.sleep(0.5)
check("多连接：空位回收给后来的连接",
      [p["i"] for p in srv3.peers] == [1, 2], repr(srv3.peers))
c_b.close()
c_c.close()
srv3.stop()

# ---- 11. 满员：第 5 条连接收到 full 并被关掉，不影响已在线的 4 条
PORT5 = 24943
srv5, c1, logs5, _ = spin_up(PORT5)
extra = []
try:
    for _ in range(3):
        s = socket.create_connection(("127.0.0.1", PORT5), timeout=2)
        extra.append(Connection(s))
    time.sleep(0.5)
    check("满员前正好 4 条在线", len(srv5.peers) == 4, repr(srv5.peers))
    s5 = socket.create_connection(("127.0.0.1", PORT5), timeout=2)
    s5.settimeout(2)
    c5 = Connection(s5)
    msg5 = c5.recv()
    check("第 5 条收到 full", isinstance(msg5, dict)
          and msg5.get("t") == "full", repr(msg5))
    check("full 消息带上限", isinstance(msg5, dict)
          and msg5.get("max") == 4, repr(msg5))
    check("第 5 条随后被关闭", c5.recv() is None)
    check("满员拒绝不影响已在的 4 条", len(srv5.peers) == 4,
          repr(srv5.peers))
finally:
    for c in extra:
        try:
            c.close()
        except OSError:
            pass
    c1.close()
srv5.stop()

print("=" * 60)
print("PASS %d / FAIL %d" % (PASSED, FAILED))
print("=" * 60)
sys.exit(1 if FAILED else 0)
