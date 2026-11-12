# -*- coding: utf-8 -*-
"""验证"穿过屏幕边缘 -> 在被控端正常移动 -> 推回来"这条链路。

同一台机器上 A 会 warp 自己的光标、B 会 set_cursor_pos，两者会抢同一个光标，
所以两边的注入都替换成记录器 / 虚拟光标，只观察各自"被要求"移动到哪里。

以前 A 侧是真的挪动本机光标，结果这类测试会被环境干扰：本机是虚拟机宿主，
跑测试期间光标偶尔会被别的窗口抢走，GetCursorPos 直接返回 (0,0)，整条链路
跟着失败。现在 A 侧用自己的虚拟光标，测试只验证逻辑本身。

事件是直接喂给 _on_mouse 的（SetCursorPos 不会产生钩子事件，没法用合成事件
驱动真实钩子），并且按 Windows 的真实语义模拟上报位置：
新位置 = 上一次 warp 后的光标位置 + 相对位移，且被裁剪在虚拟桌面内。
"""

import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from sharemouse import win32                       # noqa: E402
from sharemouse import client as client_mod        # noqa: E402
from sharemouse.client import ShareClient          # noqa: E402
from sharemouse.hook import WM_MOUSEMOVE           # noqa: E402
from sharemouse.server import ShareServer          # noqa: E402

win32.make_dpi_aware()

B_PATH = []
LOG = []
PASSED = FAILED = 0


def check(name, cond, extra=""):
    global PASSED, FAILED
    if cond:
        PASSED += 1
        print("[PASS]", name, extra)
    else:
        FAILED += 1
        print("[FAIL]", name, extra)


client_mod.set_cursor_pos = lambda x, y: B_PATH.append((x, y))

PORT = 24877
srv = ShareServer(port=PORT, side="right", hotkey="ctrl+alt+s",
                  on_log=lambda s: LOG.append("A: " + s),
                  on_status=lambda *a: None)
# A 侧的虚拟光标（见文件头说明）
ACUR = {"x": 0, "y": 0}
ACUR["x"], ACUR["y"] = win32.get_cursor_pos()
# set / get 必须成对换掉。缺了 get 就会自相矛盾：主控端每次处理完事件都会把
# 光标拉回中心、并**读回落点**当基准，若读的还是测试机真实光标，基准就停在
# 真实鼠标所在的位置，和喂进去的"中心 + 位移"对不上 —— 算出来的位移变成
# 几百像素的乱跳，而且**真实鼠标停在哪决定了测试过不过**，纯靠运气。
srv.set_cursor_pos = lambda x, y: ACUR.update(x=x, y=y)
srv.get_cursor_pos = lambda: (ACUR["x"], ACUR["y"])
cli = ShareClient(host="127.0.0.1", port=PORT, side="right",
                  on_log=lambda s: LOG.append("B: " + s),
                  on_status=lambda *a: None)
srv.start()
cli.start()
# 事件全部由下面的 feed() 手动喂给 _on_mouse，真实系统钩子只会添乱：
# 测试机的物理光标随时可能被别的窗口/进程挪动，系统一旦产生 WM_MOUSEMOVE，
# 主控端就会在脚本没预期的时候自己穿越过去。
srv.hook.stop()
time.sleep(1.0)

vx, vy, vw, vh = srv.screen
print("=" * 60)
print("A 屏幕:", srv.screen, "  B 屏幕:", cli.screen)


def feed(dx=0, dy=0, to=None, settle=0.06):
    """模拟一次鼠标移动，返回这次事件是否被放行。

    关键（也是这里**最容易被想当然搞错**的地方）：WH_MOUSE_LL 钩子返回非零
    时，系统**连光标位置都不更新**，不只是屏蔽消息而已 —— 已用探针实测确认：
    光标在 (700,400) 时注入 +30，钩子收到 (775,400)，但真实光标仍是 (700,400)。

    这意味着"无限鼠标"不能靠"拦了消息光标还会照常走"来成立：远端模式下光标
    会被冻在原地，因此必须每次处理完事件主动把它拉回锚点，并把基准同步成落点，
    否则从第二次开始算出来的位移恒为 0 —— 表现就是"鼠标跨到另一台机器上就
    死死停在入口那个点不动"。

    所以模拟器的规则是：钩子总是上报"当前光标 + 位移"（裁剪在虚拟桌面内），
    但只有在回调**放行**时才真的把光标挪过去。
    """
    if to is None:
        x, y = ACUR["x"] + dx, ACUR["y"] + dy
    else:
        x, y = to
    sx, sy, sw, sh = srv.screen
    x = min(max(x, sx), sx + sw - 1)
    y = min(max(y, sy), sy + sh - 1)
    passed = srv._on_mouse({"msg": WM_MOUSEMOVE, "x": x, "y": y,
                            "data": 0, "flags": 0, "injected": False})
    if passed:
        srv.set_cursor_pos(x, y)
    time.sleep(settle)
    return passed


# ---- 1. 推到 A 的右边缘，应进入远端模式 ----
feed(to=(vx + vw - 1, vy + vh // 2))
time.sleep(0.3)
check("推到边缘后进入远端模式", srv.mode == "remote", "mode=%s" % srv.mode)
check("A 的光标被 warp 到中心", abs(ACUR["x"] - (vx + vw // 2)) < 3,
      str(ACUR))
check("B 收到 enter 并激活", cli.active, "B 位置=%s" % (B_PATH[-1:],))
entry = (cli.x, cli.y)
check("B 的光标落在朝向 A 的那条边（左边缘 x=0）", entry[0] == 0,
      str(entry))

# ---- 2. 进入后持续向右移动，B 应该平滑跟随 ----
B_PATH.clear()
for _ in range(20):
    feed(dx=20)
xs = [p[0] for p in B_PATH]
check("B 端收到了位移更新", len(xs) >= 15, "%d 次" % len(xs))
check("B 端 x 单调递增（没有回跳）",
      len(xs) > 1 and all(b > a for a, b in zip(xs, xs[1:])),
      "x: %s...%s" % (xs[:3], xs[-3:] if xs else []))
check("位移量正确（每步 +20）",
      len(xs) > 1 and all(b - a == 20 for a, b in zip(xs, xs[1:])),
      "步进: %s" % sorted({b - a for a, b in zip(xs, xs[1:])}))

# ---- 3. 一路推到右边界触发 recenter，不应出现大跳变 ----
B_PATH.clear()
for _ in range(60):
    feed(dx=25)
xs3 = [p[0] for p in B_PATH]
jumps = [b - a for a, b in zip(xs3, xs3[1:])]
check("recenter 后没有发生位置重置",
      all(j == 25 for j in jumps),
      "最大跳变=%s 应为 25，序列前 8 个=%s" % (max(jumps) if jumps else 0,
                                              xs3[:8]))
check("B 的光标没有卡在固定位置", len(set(xs3)) > 10,
      "不同位置数=%d" % len(set(xs3)))

print("    B 端 x 轨迹（进入后共 %d 步）: %s ... %s"
      % (len(xs3), xs3[:6], xs3[-6:]))

# ---- 4. 往回推（向左），应触发回穿把控制权交还 A ----
B_PATH.clear()
for _ in range(120):
    feed(dx=-30)
    if srv.mode == "local":
        break
time.sleep(0.3)
check("向左推到底后控制权回到 A", srv.mode == "local", "mode=%s" % srv.mode)
check("B 端已退出激活态", not cli.active)

# ---- 5. 连接稳定性（这条链路以前每 3 秒重连一次）----
connects = sum(1 for s in LOG if "被控端已连接" in s)
check("全程只建立了一次连接", connects == 1, "%d 次" % connects)

# ---- 6. 空闲一段时间后不能掉线 ----
LOG.clear()
srv.mode = "remote"
cli.active = True
time.sleep(5.0)
check("空闲 5 秒后仍保持连接",
      not any("断开" in s or "已连接" in s for s in LOG),
      "期间的日志: %s" % (LOG or "无"))

# ---- 7. connect() 不能把超时留在 socket 上 ----
import socket as _sk                                        # noqa: E402
from sharemouse.protocol import connect as _pconnect        # noqa: E402

_tmp = _sk.socket()
_tmp.bind(("127.0.0.1", 0))
_tmp.listen(1)
_port = _tmp.getsockname()[1]
_s = _pconnect("127.0.0.1", _port, timeout=3.0)
check("连接成功后超时被清除（阻塞模式）", _s.gettimeout() is None,
      "gettimeout()=%s" % _s.gettimeout())
_s.close()
_tmp.close()

# ---- 8. 远端模式要隐藏本机光标，切回来 / 掉线时必须还回去 ----
# ShowCursor 用的是**全局**计数器，进程崩溃都不会自动复位 —— 漏一次就会给
# 用户留下一只"看不见的光标"，只能靠重启资源管理器找回。
VIS = []
_real_show = win32.show_cursor
win32.show_cursor = lambda on: (VIS.append(bool(on)), 0)[1]

P8 = 24896
s8 = ShareServer(port=P8, side="right", hotkey="ctrl+alt+s",
                 on_log=lambda s: None, on_status=lambda *a: None)
c8 = {"x": vx + 4, "y": vy + vh // 2}
s8.set_cursor_pos = lambda x, y: c8.update(x=x, y=y)
s8.get_cursor_pos = lambda: (c8["x"], c8["y"])
k8 = ShareClient(host="127.0.0.1", port=P8, side="right",
                 on_log=lambda s: None, on_status=lambda *a: None)
k8.set_cursor_pos = lambda x, y: None
s8.start()
k8.start()
for _ in range(200):
    if s8.conn is not None:
        break
    time.sleep(0.05)

VIS.clear()
s8._enter_remote(vx + vw - 1, vy + vh // 2)
check("进入远端模式会隐藏本机光标", VIS and VIS[-1] is False, str(VIS))

VIS.clear()
s8._return_local(0.5)
check("切回本机时把光标还回来", VIS and VIS[-1] is True, str(VIS))

# 掉线路径：远端模式下连接断开，也必须把光标还回来
VIS.clear()
s8.mode = "remote"
s8._set_cursor_hidden(True)
s8.conn.close()
for _ in range(120):
    if VIS and VIS[-1] is True:
        break
    time.sleep(0.05)
check("远端模式下掉线也会把光标还回来", VIS and VIS[-1] is True, str(VIS))

win32.show_cursor = _real_show
s8.stop()
k8.stop()

srv.stop()
cli.stop()
print("=" * 60)
print("PASS %d / FAIL %d" % (PASSED, FAILED))
print("=" * 60)
sys.exit(1 if FAILED else 0)
