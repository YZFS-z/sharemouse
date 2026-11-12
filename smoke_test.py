# -*- coding: utf-8 -*-
"""冒烟测试：不装钩子、不注入，只验证纯逻辑与协议。"""
import ctypes
import os
import socket
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from sharemouse import win32
from sharemouse.keys import parse_hotkey, hotkey_is_valid, key_name_to_vk
from sharemouse.protocol import Connection, encode, decode, local_ipv4
from sharemouse.server import ShareServer, MOUSE_BUTTON_MSGS
from sharemouse.client import ShareClient
from sharemouse.hook import WM_LBUTTONDOWN

ok = True


def check(name, cond, extra=""):
    global ok
    status = "PASS" if cond else "FAIL"
    if not cond:
        ok = False
    print("[%s] %s %s" % (status, name, extra))


# 1. 结构体尺寸（x64 上 INPUT 必须是 40 字节）
check("sizeof(INPUT)=40", ctypes.sizeof(win32.INPUT) in (40, 28),
      "actual=%d" % ctypes.sizeof(win32.INPUT))
check("sizeof(MSLLHOOKSTRUCT)", ctypes.sizeof(win32.MSLLHOOKSTRUCT) > 0,
      "actual=%d" % ctypes.sizeof(win32.MSLLHOOKSTRUCT))

# 2. 屏幕与光标
scr = win32.get_virtual_screen()
pos = win32.get_cursor_pos()
check("get_virtual_screen", len(scr) == 4 and scr[2] > 0 and scr[3] > 0, str(scr))
check("get_cursor_pos", len(pos) == 2, str(pos))
print("     显示器数量:", win32.get_monitor_count())

# 3. 热键解析
mods, vk = parse_hotkey("ctrl+alt+s")
check("parse ctrl+alt+s", mods == {"ctrl", "alt"} and vk == 0x53, (mods, hex(vk)))
mods, vk = parse_hotkey("Ctrl + Shift + F5")
check("parse ctrl+shift+f5", mods == {"ctrl", "shift"} and vk == 0x74, (mods, hex(vk)))
check("hotkey_is_valid", hotkey_is_valid("ctrl+alt+s") and not hotkey_is_valid("ctrl+alt"))
check("key_name_to_vk esc", key_name_to_vk("esc") == 0x1B)

# 4. 协议编解码
raw = encode({"t": "mm", "dx": -12, "dy": 340})
check("encode/decode", decode(raw.rstrip(b"\n")) == {"t": "mm", "dx": -12, "dy": 340}, raw)

# 5. 本地 socket 往返
a, b = socket.socketpair()
ca, cb = Connection(a), Connection(b)
ca.send({"t": "enter", "p": 0.42})
check("Connection 往返", cb.recv() == {"t": "enter", "p": 0.42})
cb.send({"t": "left", "p": 0.9})
check("Connection 反向", ca.recv() == {"t": "left", "p": 0.9})
ca.close()
cb.close()

# 6. 主控端边缘判定
vx, vy, vw, vh = scr
s = ShareServer(side="right")
check("right 边缘触发", s._at_enter_edge(vx + vw - 1, vy + 10)
      and not s._at_enter_edge(vx + vw - 50, vy + 10))
s2 = ShareServer(side="left")
check("left 边缘触发", s2._at_enter_edge(vx, vy + 10)
      and not s2._at_enter_edge(vx + 100, vy + 10))
s3 = ShareServer(side="bottom")
check("bottom 边缘触发", s3._at_enter_edge(vx + 10, vy + vh - 1)
      and not s3._at_enter_edge(vx + 10, vy + 10))

# 7. 鼠标按键消息映射
check("左键按下映射", MOUSE_BUTTON_MSGS[WM_LBUTTONDOWN] == (0, 1))

# 8. 被控端进入/回穿判定（不真正注入，直接检查内部状态推导）
c = ShareClient.__new__(ShareClient)
c.side = "right"
c.screen = (0, 0, 1920, 1080)
c.x, c.y, c.active, c.armed, c._entry = 0, 540, True, False, 0
c._down_keys, c._down_buttons = set(), set()
c.on_status = lambda *_: None
c.on_log = lambda *_: None
c.conn = None
sent = []
c.conn = type("FakeConn", (), {"send": lambda self, o: sent.append(o)})()
# 刚进来：向左推也不该回穿
c._move(-5, 0)
check("进入后未解除武装不回穿", not sent and not c.armed)
# 先往里走够距离
c._move(30, 0)
check("离开边缘后解除武装", c.armed and c.x == 30)
# 再一路推回左边缘
c._move(-100, 0)
check("回穿上报", bool(sent) and sent[-1]["t"] == "left", str(sent))
check("回穿坐标 p", abs(sent[-1]["p"] - 0.5) < 1e-6, str(sent[-1]))

# 9. 位移合并（sender 只验证队列不报错）
s4 = ShareServer(side="right")
for _ in range(50):
    s4._post({"t": "mm", "dx": 1, "dy": 2})
check("事件队列入队", s4._q.qsize() == 50, str(s4._q.qsize()))
s4._stop.set()

print("\n本机 IP:", local_ipv4())
print("\n结果:", "全部通过" if ok else "存在失败项")
sys.exit(0 if ok else 1)
