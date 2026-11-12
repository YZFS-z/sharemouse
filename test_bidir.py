# -*- coding: utf-8 -*-
"""
双向互通（ShareLink）测试：验证 A、B 两台电脑的鼠标真的能互相游走。

两台机器都在**同一台真机**上模拟，所以要把每一端的光标换成各自的空实现，
并把事件直接喂给 `_on_mouse`（SetCursorPos 不产生钩子事件，理由见 test_cross）。

另外要注意自杀连接：一台机器上跑两个 ShareLink 若用同一个端口，各自的 client
会连到自己的 server 上。所以这里用 peer_port 把它们错开 ——
A 监听 24890、连 24891；B 监听 24891、连 24890。真实的两机部署两个端口相同。
"""

import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import ctypes                                             # noqa: E402

from sharemouse.bidir import OPPOSITE, ShareLink          # noqa: E402
from sharemouse.hook import (                             # noqa: E402
    WM_LBUTTONDOWN, WM_LBUTTONUP, WM_MOUSEMOVE,
)
from sharemouse.win32 import (                            # noqa: E402
    KBDLLHOOKSTRUCT, MSLLHOOKSTRUCT,
)

PASSED = FAILED = 0
A_PORT, B_PORT = 24890, 24891
# 两个各自独立的"虚拟桌面"，让两端的坐标不要互相干扰
A_SCREEN = (0, 0, 1920, 1080)
B_SCREEN = (1920, 0, 1600, 900)

A_LOGS, B_LOGS = [], []
A_STATUS, B_STATUS = [], []
# 各端被控端"被要求把光标移到哪"的记录（真机上就是真的移动了系统光标）
moved = []


def check(name, cond, extra=""):
    global PASSED, FAILED
    if cond:
        PASSED += 1
        print("[PASS]", name, extra)
    else:
        FAILED += 1
        print("[FAIL]", name, extra)


def mm(x, y):
    return {"msg": WM_MOUSEMOVE, "x": x, "y": y,
            "data": 0, "flags": 0, "injected": False}


def click(down):
    return {"msg": WM_LBUTTONDOWN if down else WM_LBUTTONUP,
            "x": 0, "y": 0, "data": 0, "flags": 0, "injected": False}


def make_link(port, peer_port, side, screen, logs, status):
    link = ShareLink(host="127.0.0.1", port=port, side=side,
                     hotkey="ctrl+alt+q",
                     on_log=lambda s: logs.append(s),
                     on_status=lambda m, c: status.append((m, c)),
                     peer_port=peer_port)
    link.server.screen = screen
    link.client.screen = screen
    # 每端一份独立的虚拟光标（真机上两端各有各的物理光标）。
    #
    # 注意 set / get 必须成对换掉，缺一个就会自相矛盾：主控端每次处理完事件
    # 都会把光标拉回中心、并**读回落点**当基准。若 set 是空实现而 get 仍读
    # 真实光标，基准就会停在测试机真实鼠标所在的位置，和下面喂进去的
    # "中心 + 位移"坐标对不上，算出来的增量变成几百像素的乱跳。
    cur = {"x": screen[0] + 4, "y": screen[1] + screen[3] // 2}
    link.server.set_cursor_pos = lambda x, y: cur.update(x=x, y=y)
    link.server.get_cursor_pos = lambda: (cur["x"], cur["y"])
    # 被控端只往系统里注入，用记录器就能观察到"被要求移到哪"
    link.client.set_cursor_pos = lambda x, y: moved.append((x, y))
    link.cursor = cur
    return link


def feed(link, dx=0, dy=0, to=None, settle=0.04):
    """在 link 这一端模拟一次鼠标移动，返回这次事件是否被放行。

    规则与 test_cross 一致：钩子总是上报"当前光标 + 位移"（裁剪在虚拟桌面内），
    但只有当回调**放行**时系统才真的把光标挪过去 —— 拦截时光标是冻住的。
    """
    cur = link.cursor
    sx, sy, sw, sh = link.server.screen
    if to is None:
        x, y = cur["x"] + dx, cur["y"] + dy
    else:
        x, y = to
    x = min(max(x, sx), sx + sw - 1)
    y = min(max(y, sy), sy + sh - 1)
    passed = link.server._on_mouse({"msg": WM_MOUSEMOVE, "x": x, "y": y,
                                    "data": 0, "flags": 0,
                                    "injected": False})
    if passed:
        link.server.set_cursor_pos(x, y)
    time.sleep(settle)
    return passed


def wait_for(pred, timeout=4.0):
    """等一个条件成立。

    发送线程是从队列里取数据的（`get(timeout=0.2)`），一次突发最坏情况要等
    0.2 秒才被发出去，再加上本机繁忙时的调度抖动 —— 用固定 sleep 做断言会
    偶发失败，所以这里统一改成轮询等待。
    """
    end = time.time() + timeout
    while time.time() < end:
        if pred():
            return True
        time.sleep(0.05)
    return False


def wait_ready(timeout=10.0):
    end = time.time() + timeout
    while time.time() < end:
        if (A.server.conn is not None and B.server.conn is not None
                and A.client.conn is not None and B.client.conn is not None):
            return True
        time.sleep(0.1)
    return False


# A 在左，B 在右
A = make_link(A_PORT, B_PORT, "right", A_SCREEN, A_LOGS, A_STATUS)
B = make_link(B_PORT, A_PORT, "left", B_SCREEN, B_LOGS, B_STATUS)

print("=" * 66)
print("A 屏幕:", A_SCREEN, "  B 屏幕:", B_SCREEN)
print("A 的主控端 side=right（对方在我的右边） -> A 的被控端 side=%s"
      % A.client.side)
print("B 的主控端 side=left（对方在我的左边） -> B 的被控端 side=%s"
      % B.client.side)

A.start()
B.start()
# 事件全部由脚本直接喂给 _on_mouse，真实系统钩子在这里只会添乱：
# 两端的 screen 是**虚构**的两个桌面（A 占 0..1920、B 占 1920..3520），
# 而测试机的物理光标常常就落在 B 的边缘判定范围内。只要系统产生一次
# WM_MOUSEMOVE（其它测试刚移动过光标就会），那一端便自己穿越过去，
# 后面所有断言全乱。所以起好服务后立刻把真实钩子停掉。
for _lk in (A, B):
    _lk.server.hook.stop()
check("两条链路在 10 秒内都连上了", wait_ready(),
      "A.server.conn=%s B.server.conn=%s"
      % (A.server.conn is not None, B.server.conn is not None))

check("A 的被控端方位是主控端的反方向",
      A.client.side == OPPOSITE["right"] == "left", A.client.side)
check("B 的被控端方位是主控端的反方向",
      B.client.side == OPPOSITE["left"] == "right", B.client.side)
check("初始状态两端各管各的",
      A.mode == "local" and B.mode == "local",
      "A=%s B=%s" % (A.mode, B.mode))

# ================================================== 0. 注入事件必须被忽略
#
# 这是双向互通能不能成立的前提：本机注入到系统里的事件，一定会被本机的低级
# 钩子再次看到。不忽略的话 A 转发给 B -> B 注入 -> B 的钩子看到 -> B 又转发给
# A -> A 注入 -> A 的钩子看到 …… 立刻形成自激循环。

print("-" * 66)
print("0. 软件注入的事件不会再次被本机钩子处理（防止自激循环）")

from sharemouse import hook as hook_mod                   # noqa: E402

LLMHF_INJECTED = hook_mod.LLMHF_INJECTED
LLKHF_INJECTED = hook_mod.LLKHF_INJECTED
WM_KEYDOWN = hook_mod.WM_KEYDOWN

seen = []
h = hook_mod.InputHook(lambda e: (seen.append(("mouse", e)), True)[1],
                       lambda e: (seen.append(("key", e)), True)[1])
h._next = lambda *a: 0        # 绕开真正的 CallNextHookEx，测试里不需要往下传


def feed_hook(injected):
    st = MSLLHOOKSTRUCT()
    st.pt.x, st.pt.y = 500, 300
    st.flags = LLMHF_INJECTED if injected else 0
    r1 = h._mouse_callback(0, WM_MOUSEMOVE, ctypes.addressof(st))
    ks = KBDLLHOOKSTRUCT()
    ks.vkCode, ks.scanCode = 0x53, 0x1F
    ks.flags = LLKHF_INJECTED if injected else 0
    r2 = h._key_callback(0, WM_KEYDOWN, ctypes.addressof(ks))
    return r1, r2


check("钩子默认开启'忽略注入事件'", h.ignore_injected)
seen.clear()
r1, r2 = feed_hook(injected=True)
check("注入的鼠标事件没有交给业务层", not seen, str(seen))
check("注入的鼠标事件被放行给系统", r1 == 0, str(r1))
check("注入的键盘事件被放行给系统", r2 == 0, str(r2))
seen.clear()
feed_hook(injected=False)
check("真实硬件的鼠标事件照常处理",
      seen and seen[0][0] == "mouse" and seen[0][1]["x"] == 500, str(seen[:1]))
check("真实硬件的键盘事件照常处理",
      any(k == "key" for k, _ in seen))
check("区分注入与真实：给业务层的事件带 injected 标记",
      all(e["injected"] is False for _, e in seen))

try:
    ShareLink(host="1.2.3.4", side="sideways")
    check("未知方位应该报错", False, "没有抛异常")
except ValueError:
    check("未知方位会报错", True)

# ================================================== 1. A 控制 B

print("-" * 66)
print("1. A 把光标推到右边缘 -> 应该接管 B")
ax, ay, aw, ah = A_SCREEN
bx, by, bw, bh = B_SCREEN
feed(A, to=(ax + aw - 1, ay + ah // 2))
check("A 进入远端模式", A.server.mode == "remote", A.server.mode)
check("B 的客户端进入激活态（被 A 操作）", wait_for(lambda: B.client.active))
check("B 这端上报的状态是 controlled", B.mode == "controlled", B.mode)
check("B 的主控端没有跟着切到远端", B.server.mode == "local", B.server.mode)
check("B 的光标落在朝向 A 的那条边（B 的左边缘）",
      B.client.x == bx, str((B.client.x, B.client.y)))

# B 此时是"被控制"的一方，它的鼠标不许再穿回 A
check("被控期间，B 的主控端被互斥拦住", B.server._cross_blocked())
feed(B, to=(bx, by + bh // 2))
time.sleep(0.2)
check("B 在本机左边缘移动时没有试图接管 A",
      B.server.mode == "local" and B.client.active,
      "B.mode=%s" % B.server.mode)

# A 的操作应该到达 B
seen_by_b = []
orig_handle = B.client._handle
B.client._handle = lambda m: (seen_by_b.append(m), orig_handle(m))[1]
feed(A, 20)
kinds = lambda: [m.get("t") for m in seen_by_b]        # noqa: E731
check("A 的位移转发到了 B", wait_for(lambda: "mm" in kinds()), str(kinds()))
mm1 = [m for m in seen_by_b if m.get("t") == "mm"]
check("位移增量是真实的相对量（+20）",
      bool(mm1) and mm1[-1]["dx"] == 20 and mm1[-1]["dy"] == 0, str(mm1))

# ---- 回归：跨过去之后必须能持续移动，不能卡在入口那个点 ----
# 以前会卡死：远端模式拦截事件后系统根本不更新光标位置，于是从第二次开始
# 算出来的增量恒为 0，对端光标"回到原点"再也不动（只在加减速时抖一下）。
seen_by_b.clear()
for _ in range(10):
    feed(A, 20)
got = [m for m in seen_by_b if m.get("t") == "mm"]
total = sum(m["dx"] for m in got)
check("跨过去之后能持续移动（不会卡在入口点）",
      len(got) >= 3 and total == 200 and all(m["dy"] == 0 for m in got),
      "收到 %d 条位移，合计 %s" % (len(got), total))

A.server._on_mouse(click(True))
A.server._on_mouse(click(False))
check("A 的一次完整点击转发到了 B",
      wait_for(lambda: [m.get("d") for m in seen_by_b
                        if m.get("t") == "m"] == [1, 0]),
      str([m for m in seen_by_b if m.get("t") == "m"]))
B.client._handle = orig_handle

# ================================================== 2. B 把控制权还给 A

print("-" * 66)
print("2. B 的光标滑回自己的左边缘 -> 控制权还给 A")
B.client.x = bx + 5
B.client.y = by + bh // 2
B.client.armed = True
B.client.active = True
B.client._move(-10, 0)
check("B 退出激活态", wait_for(lambda: not B.client.active))
check("A 的控制权回到本机", wait_for(lambda: A.server.mode == "local"),
      A.server.mode)

# ================================================== 3. 光标停在边缘不能反复穿越

print("-" * 66)
print("3. 光标停在边缘上时，重复移动不应该反复穿越")
A.server._cross_armed = False
A.server._on_mouse(mm(ax + aw - 1, ay + ah // 2))
time.sleep(0.2)
check("光标仍贴在边缘 -> 不会再次穿越", A.server.mode == "local", A.server.mode)
check("仍处于未解除武装状态", not A.server._cross_armed)
A.server._on_mouse(mm(ax + aw - 5, ay + ah // 2))
time.sleep(0.1)
check("离边缘只有 4px -> 仍未解除武装、不穿越",
      A.server.mode == "local" and not A.server._cross_armed)
A.server._on_mouse(mm(ax + aw - 60, ay + ah // 2))
time.sleep(0.1)
check("离开边缘足够远后自动解除武装", A.server._cross_armed)
check("解除武装的那一步并没有顺手穿过去", A.server.mode == "local",
      A.server.mode)

# ================================================== 4. 反向：B 控制 A

print("-" * 66)
print("4. 反向：B 把光标推到左边缘 -> 应该接管 A")
B.server._on_mouse(mm(bx, by + bh // 2))
check("B 进入远端模式", B.server.mode == "remote", B.server.mode)
check("A 的客户端进入激活态（被 B 操作）", wait_for(lambda: A.client.active))
check("A 这端上报的状态是 controlled", A.mode == "controlled", A.mode)
check("A 的光标落在朝向 B 的那条边（A 的右边缘）",
      A.client.x == ax + aw - 1, str(A.client.x))

# ================================================== 5. 热键：A 抢回控制权

print("-" * 66)
print("5. A 按下热键 -> 从 B 手里把控制权抢回来")
A.server.takeback_fn()
check("A 的客户端退出激活态", wait_for(lambda: not A.client.active))
check("B 回到了本机模式", wait_for(lambda: B.server.mode == "local"),
      B.server.mode)
check("抢回后不会立刻又滑过去（武装已解除）", not A.server._cross_armed)
check("两端都回到各管各的状态",
      A.mode == "local" and B.mode == "local",
      "A=%s B=%s" % (A.mode, B.mode))

# ================================================== 6. 同时发起控制的裁决

print("-" * 66)
print("6. 两端几乎同时想接管对方 -> 有且只有一个赢家")
A.server.mode = "remote"
B.server.mode = "remote"
A.client._on_enter(0.5, B.sid)     # A 收到 B 的 enter
B.client._on_enter(0.5, A.sid)     # B 收到 A 的 enter
time.sleep(0.3)
if max(A.sid, B.sid) == A.sid:
    check("A 的会话 ID 更大 -> A 保住控制权",
          A.server.mode == "remote", A.server.mode)
    check("B 让出并接受 A 的控制",
          B.server.mode == "local" and B.client.active,
          "mode=%s active=%s" % (B.server.mode, B.client.active))
else:
    check("B 的会话 ID 更大 -> B 保住控制权",
          B.server.mode == "remote", B.server.mode)
    check("A 让出并接受 B 的控制",
          A.server.mode == "local" and A.client.active,
          "mode=%s active=%s" % (A.server.mode, A.client.active))
check("裁决结果唯一：有且只有一方在远端模式",
      (A.server.mode == "remote") != (B.server.mode == "remote"),
      "A=%s B=%s" % (A.server.mode, B.server.mode))
check("有且只有一方的客户端处于激活态",
      A.client.active != B.client.active,
      "A=%s B=%s" % (A.client.active, B.client.active))

# ================================================== 6b. 迟到的 leave 不许掐断新会话
#
# 抢回控制权后对方立刻再次接管时，上一次会话的 leave 可能还飘在网络上。
# 它的 sid 和"这一次的会话"完全一样（同一台机器），只比 sid 是分不出来的，
# 必须再叠一层会话序号 ep。

print("-" * 66)
print("6b. 上一次会话迟到的 leave 不能掐断刚建立的新会话")
A.server.mode = "local"
A.client._on_leave()
A.client._on_enter(0.5, B.sid, 7)
check("已建立 ep=7 的会话", A.client.active)
A.client._handle({"t": "leave", "sid": B.sid, "ep": 6})
check("上一次会话迟到的 leave 被忽略", A.client.active, "active=%s"
      % A.client.active)
A.client._handle({"t": "leave", "sid": B.sid, "ep": 7})
check("本次会话的 leave 正常生效", not A.client.active)

# 老版本对端不发 ep，sid 仍然是唯一依据
A.client._on_enter(0.5, B.sid, None)
A.client._handle({"t": "leave", "sid": B.sid})
check("不带会话序号时仍按 sid 判定（兼容旧版）", not A.client.active)
A.client._on_enter(0.5, B.sid, None)
A.client._handle({"t": "leave", "sid": "别的机器"})
check("别的机器发来的 leave 被忽略", A.client.active)
A.client._on_leave()

# ================================================== 7. 停止

print("-" * 66)
print("7. 停止")
A.stop()
B.stop()
time.sleep(0.3)
check("两端都已停止", not A.running and not B.running)
check("停止后没有残留的激活态",
      not A.client.active and not B.client.active)
check("停止后连接已断开",
      A.server.conn is None and B.server.conn is None)

# ================================================== 8. 没填对方 IP 时的降级

print("-" * 66)
print("8. 没填对方 IP：本机照常监听，但不去连任何人")
C_LOGS = []
C = ShareLink(host="", port=A_PORT + 2, side="right",
              peer_port=A_PORT + 2,
              on_log=lambda s: C_LOGS.append(s),
              on_status=lambda *a: None)
C.server.screen = A_SCREEN
C.client.screen = A_SCREEN
C.server.set_cursor_pos = lambda x, y: None
C.client.set_cursor_pos = lambda x, y: None
C.start()
time.sleep(0.4)
check("本机依然在监听（对方可以来控制）", C.running)
check("没有主动去连任何地址", not C.client.running and C.client.conn is None)
check("日志里说明了只能用单向控制",
      any("对方 IP" in s for s in C_LOGS), str(C_LOGS[:2]))
C.stop()
check("降级场景也能干净停止", not C.running)

# ================================================== 9. 自连防护

print("-" * 66)
print("9. 自己连自己：必须被认出来并断开，不能变成「双方同时发起控制」")

S_PORT = A_PORT + 4          # 本机 client 与本机 server 用同一个端口 = 自连
S_LOGS = []
S = ShareLink(host="127.0.0.1", port=S_PORT, side="right",
              peer_port=S_PORT,
              on_log=lambda s: S_LOGS.append(s),
              on_status=lambda *a: None)
S.server.screen = A_SCREEN
S.client.screen = A_SCREEN
cur = {"x": 500, "y": 500}
S.server.set_cursor_pos = lambda x, y: cur.__setitem__("x", x) or cur.__setitem__("y", y)
S.server.get_cursor_pos = lambda: (cur["x"], cur["y"])
S.client.set_cursor_pos = lambda x, y: None
S.start()
S.server.hook.stop()
S.server.hook = None

deadline = time.time() + 3
while time.time() < deadline and not any("自己" in s for s in S_LOGS):
    time.sleep(0.05)
check("握手阶段认出连的是自己", any("自己" in s for s in S_LOGS),
      str(S_LOGS[:3]))
time.sleep(0.5)
check("自连的连接已被断开",
      S.server.conn is None and S.client.conn is None)
check("并停止重试（不会每 3 秒刷一次）",
      any("已停止重连" in s for s in S_LOGS))

S_LOGS.clear()
vx, vy, vw, vh = S.server.screen
S.server._on_mouse(mm(vx + vw - 1, vy + 100))
time.sleep(0.4)
check("推出去不会被「双方同时发起控制」掐掉",
      not any("双方同时发起控制" in s for s in S_LOGS), str(S_LOGS[:3]))
S.stop()

# ================================================== 10. 重复启动保护

print("-" * 66)
print("10. 一台机器上开两个：第二个必须启动失败，而不是互相抢连接")

import socket                                             # noqa: E402
from sharemouse.protocol import port_conflict             # noqa: E402
from sharemouse.server import ShareServer                 # noqa: E402

D_PORT = A_PORT + 6
check("空闲端口没有冲突", port_conflict(D_PORT) is False)

first = ShareServer(port=D_PORT, side="right",
                    on_log=lambda s: None, on_status=lambda *a: None)
first.start()
ok_first = first.running          # running 看的是钩子，停掉前先记下来
first.hook.stop()
first.hook = None
check("第一个实例监听成功", ok_first and first._srv_sock is not None)
check("该端口随后就被判定为冲突", port_conflict(D_PORT) is True)

dup_err = ""
try:
    second = ShareServer(port=D_PORT, side="right",
                         on_log=lambda s: None, on_status=lambda *a: None)
    second.start()
    second.stop()
except RuntimeError as e:
    dup_err = str(e)
check("第二个实例启动失败（不再悄悄劫持端口）", bool(dup_err), dup_err)
check("报错说清了原因", "已经有一个 ShareMouse" in dup_err, dup_err)

# 连接抖动检测：短时间内被反复连上，必须明确提示"两个实例在互相顶"
churn_logs = []
watcher = ShareServer(port=D_PORT + 1, side="right",
                      on_log=lambda s: churn_logs.append(s),
                      on_status=lambda *a: None)
watcher.start()
watcher.hook.stop()
watcher.hook = None
for _ in range(5):
    try:
        s = socket.create_connection(("127.0.0.1", D_PORT + 1), timeout=2)
    except OSError:
        break
    time.sleep(0.05)
    s.close()
time.sleep(0.6)
check("反复被连时提示「被顶掉」",
      any("反复顶掉" in s for s in churn_logs), str(churn_logs[-1:]))
watcher.stop()
first.stop()

print("=" * 66)
print("PASS %d / FAIL %d" % (PASSED, FAILED))
print("=" * 66)
sys.exit(1 if FAILED else 0)
