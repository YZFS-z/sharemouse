# -*- coding: utf-8 -*-
"""
主控端（Server）—— **内部组件**，不是用户可选项。

用户只面对一种模式：双向互通（bidir.ShareLink）。它在每台机器上同时起一个
ShareServer（本机控制对方）和一个 ShareClient（对方控制本机），所以这两个类
是双向互通的左右半边，单独拿出来跑就是旧版的单向模式（已不再对外提供）。

职责：
  1. 用低级钩子抓取本地键鼠事件；
  2. 鼠标碰到设定方位的屏幕边缘 -> 进入远端模式，之后所有键鼠事件被拦截并转发给被控端；
  3. 被控端把光标推回边缘 -> 退出远端模式，重新接管本机。

关于"为什么进入远端后要把光标钉在屏幕中心"：
  远端模式下本机事件被全部拦截。这里有个极易踩错的点 —— **钩子返回非零不只是
  屏蔽消息，系统会连光标位置一起不更新**（已实测确认）。也就是说一旦开始拦截，
  本机光标就**冻在原地**了，再怎么推鼠标都动不了，转发给对端的位移恒为 0，
  表现为"鼠标跨到另一台机器上就再也不动"。

  所以每次处理完事件都要主动把光标拉回中心：下一次移动才有空间，钩子每次上报
  的"打算去的位置"= 中心 + 本次位移，减掉中心就得到真实增量。
  拉回之后务必把基准同步成落点，否则下一次会把这次拉回的距离也算成位移，
  变成一次巨大的反向跳动。

双向互通（见 bidir.ShareLink）时本机同时也是被控端，于是多出三条约束：
  * 本机正被对方控制时不允许再穿越过去 —— 同一时刻只能有一个方向的会话；
  * 双方几乎同时想接管对方时，用小概率不一致的"谁先到"是判不出来的，必须有一
    个双方算出来一样的规则（比较会话 ID，见 ShareClient._on_enter）；
  * 控制权回到本机时光标就停在边缘上，必须要求它先离开边缘一段距离才允许再次
    穿越，否则之后每一次微小移动都会立刻又穿过去。
"""

from __future__ import annotations

import atexit
import queue
import socket
import threading
import time
import uuid

from . import win32
from .discovery import Beacon
from .hook import (
    WM_LBUTTONDOWN, WM_LBUTTONUP, WM_MBUTTONDOWN, WM_MBUTTONUP,
    WM_MOUSEHWHEEL, WM_MOUSEMOVE, WM_MOUSEWHEEL,
    WM_RBUTTONDOWN, WM_RBUTTONUP, WM_XBUTTONDOWN, WM_XBUTTONUP,
    InputHook,
)
from .keys import modifier_of, parse_hotkey
from .protocol import (
    DEFAULT_PORT, SIDES, Connection, clamp01, new_server_socket,
    port_conflict,
)
from .win32 import (
    cursor_visible, get_cursor_pos, get_virtual_screen, hide_cursor,
    set_cursor_pos, wheel_delta_from_mouse_data,
)

MOUSE_BUTTON_MSGS = {
    WM_LBUTTONDOWN: (0, 1),
    WM_LBUTTONUP: (0, 0),
    WM_RBUTTONDOWN: (1, 1),
    WM_RBUTTONUP: (1, 0),
    WM_MBUTTONDOWN: (2, 1),
    WM_MBUTTONUP: (2, 0),
}

ENTER_BLOCK_SEC = 0.25     # 刚切回本机时的防抖时间
ARM_DISTANCE = 12          # 控制权回到本机后，光标要离开边缘这么远才允许再次穿越
CHURN_WINDOW = 20.0        # 连接抖动检测窗口（秒）
CHURN_COUNT = 4            # 窗口内 accept 这么多次就判定"被反复顶掉"


@atexit.register
def _restore_cursor_on_exit() -> None:
    """
    进程退出时的兜底：把光标恢复成可见。

    ShowCursor 用的是全局计数器，进程崩溃 / 被强杀时**不会**自动复位，会留下一个
    "看不见的光标"，用户只能靠重启资源管理器找回。宁可多还一次也不要漏。
    """
    try:
        ShareServer._ensure_cursor_visible()
    except Exception:
        pass


class ShareServer:
    # 双向互通协作钩子的默认值（理由同 ShareClient）。
    block_cross_fn = None
    takeback_fn = None
    # 拖拽投放期间置 True：本机正在拖窗口，不许顺手穿越到对方机器上。
    # 它和 block_cross_fn 的区别是"谁在用"：后者由 ShareLink 表达"本机正被
    # 对方控制"，前者是"本机正忙着做别的事"。
    cross_hold = False

    def __init__(self, port: int = DEFAULT_PORT, side: str = "right",
                 hotkey: str = "ctrl+alt+s", on_status=None, on_log=None,
                 sid: str | None = None):
        if side not in SIDES:
            raise ValueError("未知的方位: %s" % side)
        self.port = port
        self.side = side
        # 会话标识：双向互通时用它裁决"双方同时想接管对方"，两端算出的结果一致。
        self.sid = sid or uuid.uuid4().hex
        self.hotkey_text = hotkey
        self._hk_mods, self._hk_vk = parse_hotkey(hotkey)
        self.on_status = on_status or (lambda *_: None)
        self.on_log = on_log or (lambda *_: None)

        self.screen = get_virtual_screen()
        self.mode = "local"
        self.conn: Connection | None = None
        self._client_screen = None

        self._q: queue.Queue = queue.Queue(maxsize=8192)
        self._stop = threading.Event()
        self._mods = set()
        self._last_x, self._last_y = get_cursor_pos()
        self._enter_block_until = 0.0
        self._cursor_hidden = False
        self._cross_armed = True   # 光标是否已离开过边缘、允许再次穿越
        self._epoch = 0            # 会话序号：每进入一次远端 +1
        self._cur_epoch = None     # 当前会话的序号（回到本机后清空）
        self._srv_sock: socket.socket | None = None
        self.hook: InputHook | None = None
        self._beacon: Beacon | None = None

        # 外部前置钩子（拖拽投放用）。在钩子回调最前面调用：返回 False 表示
        # 这次事件已被消费，本模块不再处理，也就不存在"拖着窗口被误判成
        # 要穿越到另一台机器"的问题。
        self.mouse_pre = None
        self.key_pre = None

        # 双向互通专用协作钩子，由 bidir.ShareLink 注入。留 None 时行为与
        # 纯主控端完全一致，原有功能不受影响。
        self.block_cross_fn = None   # True 表示本机正被对方控制，不许再穿过去
        self.takeback_fn = None      # 热键"抢回本机控制权"

    def set_cursor_pos(self, x: int, y: int) -> None:
        """移动本机光标。测试里替换这个实例方法即可拿到独立的虚拟光标。"""
        set_cursor_pos(x, y)

    def get_cursor_pos(self):
        """读取本机光标。与 set_cursor_pos 配套，测试里可以一起换成虚拟光标。"""
        return get_cursor_pos()

    def _set_cursor_hidden(self, hidden: bool) -> None:
        """
        远端模式下把本机光标藏起来。

        控制权在对方机器上时，本机屏幕上还杵着一个被钉在中心的箭头，既挡视线，
        又让人误以为"鼠标又弹回自己这边了"。
        """
        hidden = bool(hidden)
        if hidden == self._cursor_hidden:
            return
        self._cursor_hidden = hidden
        try:
            if hidden:
                win32.show_cursor(False)
            else:
                self._ensure_cursor_visible()
        except Exception:
            pass

    @staticmethod
    def _ensure_cursor_visible() -> None:
        """确保系统光标处于可见状态（ShowCursor 是全局计数，见 win32）。"""
        win32.ensure_cursor_visible()

    # ------------------------------------------------------------ 生命周期

    def start(self) -> None:
        if self.hook is not None:
            return
        self._stop.clear()
        if port_conflict(self.port):
            # 端口上已经有另一个监听者。多半是这台机器上开了第二个
            # ShareMouse —— 两个实例会同时去连对方，而对端是"新连接顶掉
            # 旧连接"，于是两边互相顶，日志就永远在"连上/断开/连上"。
            # （刚停止又立刻启动时端口还在 TIME_WAIT，也会走到这里；那种
            #  情况无害，所以只提示不阻止。）
            self.on_log("注意：端口 %d 现在无法独占。若这台机器上还开着另一个"
                        "ShareMouse（旧进程没关），两个实例会互相抢连接 —— "
                        "表现为一直「连上-断开-连上」。刚停止又立刻启动时也会"
                        "出现这句，那种情况可以忽略。" % self.port)
        try:
            self._srv_sock = new_server_socket(self.port)
        except OSError as e:
            # WSAEACCES(10013)：端口被别人**独占**着。有了 SO_EXCLUSIVEADDRUSE
            # 之后，重复启动会撞在这里，而不是像以前那样"两个都启动成功、
            # 然后互相抢连接"。
            if getattr(e, "winerror", None) == 10013:
                raise RuntimeError(
                    "端口 %d 已被另一个程序独占 —— 多半是这台机器上已经"
                    "有一个 ShareMouse 在跑（旧进程没关？）" % self.port)
            raise RuntimeError("监听端口 %d 失败：%s" % (self.port, e))
        self.on_log("监听端口 %d，等待被控端连接…" % self.port)
        # UDP 信标：让被控端能直接扫到本机，不必手填 IP。
        # 绑在和 TCP 相同的端口号上（两者端口空间相互独立，不冲突）。
        self._beacon = Beacon(self.port, "kvm",
                              {"side": self.side, "screen": list(self.screen)},
                              on_log=self.on_log)
        self._beacon.start()
        threading.Thread(target=self._accept_loop,
                         daemon=True, name="SM-accept").start()
        threading.Thread(target=self._sender_loop,
                         daemon=True, name="SM-sender").start()
        self.hook = InputHook(self._on_mouse, self._on_key)
        self.hook.start()
        self._status()

    def stop(self) -> None:
        self._stop.set()
        # 无论当前处于什么模式，退出时必须把光标还回去，否则会留下一个
        # 看不见的光标（ShowCursor 是全局计数器，不会因为进程退出自动复位）。
        self._set_cursor_hidden(False)
        if self.hook is not None:
            self.hook.stop()
            self.hook = None
        if self._srv_sock is not None:
            try:
                self._srv_sock.close()
            except OSError:
                pass
            self._srv_sock = None
        if self.conn is not None:
            self.conn.close()
            self.conn = None
        if self._beacon is not None:
            self._beacon.stop()
            self._beacon = None
        self.mode = "local"
        self.on_log("已停止")
        self._status()

    @property
    def running(self) -> bool:
        return self.hook is not None

    # ------------------------------------------------------------ 网络

    def _accept_loop(self):
        recent: list[float] = []
        warned = False
        while not self._stop.is_set():
            try:
                sock, addr = self._srv_sock.accept()
            except OSError:
                break
            # 连接抖动检测：正常情况一次连上就稳定了。短时间内反复被连，
            # 说明有东西在不停"顶掉"上一条连接 —— 典型原因就是两台机器上有
            # 不止一个 ShareMouse 在抢这一个端口。不点破的话，用户只会看到
            # 日志一直「连上-断开-连上」，根本不知道该去关哪个进程。
            now = time.time()
            recent.append(now)
            recent = [t for t in recent if now - t <= CHURN_WINDOW]
            if not warned and len(recent) >= CHURN_COUNT:
                warned = True
                self.on_log(
                    "连接被反复顶掉（%.0f 秒内 %d 次）。通常是本机或对方机器上"
                    "有不止一个 ShareMouse 在抢同一个端口（旧进程没关？）——"
                    "请确认两台机器都只跑了一个 ShareMouse。"
                    % (CHURN_WINDOW, len(recent)))
            self.on_log("被控端已连接：%s:%d" % addr)
            old = self.conn
            self.conn = Connection(sock)
            if old is not None:
                old.close()
            self.mode = "local"
            # 带上自己的会话标识：对方拿到后能判断"我连的是不是我自己"。
            self._send_now({"t": "hello", "side": self.side,
                            "screen": self.screen, "sid": self.sid})
            threading.Thread(target=self._recv_loop, args=(self.conn,),
                             daemon=True, name="SM-recv").start()
            self._status()

    def _recv_loop(self, conn: Connection):
        try:
            while not self._stop.is_set() and self.conn is conn:
                try:
                    msg = conn.recv()
                except (socket.timeout, TimeoutError):
                    continue      # 读超时只是暂时没数据，不是掉线
                if msg is None:
                    break
                self._handle(msg, conn)
        except OSError:
            pass
        finally:
            if self.conn is conn:
                self.conn = None
                self.mode = "local"
                # 掉线也必须把光标还回来，否则会留下一个看不见的光标。
                self._set_cursor_hidden(False)
                self.on_log("被控端断开")
                self._status()

    def _handle(self, msg, conn: Connection):
        t = msg.get("t")
        if t == "hello":
            if msg.get("sid") and msg.get("sid") == self.sid:
                # 有人连了进来，而它的会话标识和我一模一样 —— 那就是我自己。
                # 通常是「对方 IP」填成了本机地址（扫描列表里选到了自己）。
                # 不断开的话，本机推出去的鼠标会被本机自己接住并立刻掐回来，
                # 日志刷"双方同时发起控制"，看着像跨屏功能坏了。
                self.on_log("检测到自己连自己：「对方 IP」填的是本机地址，"
                            "已断开。请填另一台电脑的 IP。")
                try:
                    conn.close()
                except OSError:
                    pass
                return
            self._client_screen = msg.get("screen")
            self.on_log("被控端屏幕：%s" % (self._client_screen,))
        elif t == "left":
            # 被控端的光标被推回了朝向本机的一侧 -> 切回本机
            if self.mode == "remote":
                self._return_local(msg.get("p", 0.5), silent=True)
                self.on_log("光标已回到本机")
        elif t == "deny":
            # 双方同时抢控制权、而对方赢了：这次接管不成立。
            # 必须主动退出远端模式 —— 否则本机鼠标会被一直拦着，事件全发给
            # 一个不接收我的对端，表现为"鼠标彻底不动了"。
            if self.mode == "remote":
                self._return_local(msg.get("p", 0.5), silent=True)
                self.on_log("对方也在控制本机，本次接管已取消")
        elif t == "pong":
            pass

    def _post(self, obj) -> None:
        try:
            self._q.put_nowait(obj)
        except queue.Full:
            pass

    def _send_now(self, obj) -> None:
        conn = self.conn
        if conn is not None:
            try:
                conn.send(obj)
            except OSError:
                pass

    def _sender_loop(self):
        """单线程发送，并把连续的位移增量合并，避免高频鼠标移动刷爆网络。"""
        while not self._stop.is_set():
            try:
                item = self._q.get(timeout=0.2)
            except queue.Empty:
                continue
            conn = self.conn
            if conn is None:
                continue
            try:
                while True:
                    try:
                        nxt = self._q.get_nowait()
                    except queue.Empty:
                        break
                    if item.get("t") == "mm" and nxt.get("t") == "mm":
                        item["dx"] += nxt["dx"]
                        item["dy"] += nxt["dy"]
                        continue
                    conn.send(item)
                    item = nxt
                conn.send(item)
            except (OSError, ValueError):
                pass

    # ------------------------------------------------------------ 鼠标

    def _at_enter_edge(self, x: int, y: int) -> bool:
        vx, vy, vw, vh = self.screen
        if self.side == "right":
            return x >= vx + vw - 1
        if self.side == "left":
            return x <= vx
        if self.side == "bottom":
            return y >= vy + vh - 1
        return y <= vy

    def _edge_distance(self, x: int, y: int) -> int:
        """光标离"穿越用的那条边"还有多远（垂直于边的像素数）。"""
        vx, vy, vw, vh = self.screen
        if self.side == "right":
            return (vx + vw - 1) - x
        if self.side == "left":
            return x - vx
        if self.side == "bottom":
            return (vy + vh - 1) - y
        return y - vy

    def _cross_blocked(self) -> bool:
        """本机正被对方控制 —— 同一时刻只能有一个方向的会话。"""
        fn = self.block_cross_fn
        return bool(fn is not None and fn())

    def disarm_cross(self) -> None:
        """要求光标先离开边缘，才允许下一次穿越。

        控制权回到本机时光标是被摆在边缘上的，不解除武装的话，之后任何一次
        微小移动都会立刻再次穿过去（表现为"鼠标根本回不到自己屏幕"）。
        """
        self._cross_armed = False

    def _on_mouse(self, ev) -> bool:
        pre = self.mouse_pre
        if pre is not None and not pre(ev):
            return False
        if self.mode == "local":
            if ev["msg"] == WM_MOUSEMOVE and self.conn is not None:
                if self.cross_hold:
                    return True          # 本机正在拖窗口，别把这次移动当穿越
                if self._cross_blocked():
                    return True          # 本机正被对方操作，别再穿过去
                if time.time() < self._enter_block_until:
                    return True
                if not self._cross_armed:
                    if self._edge_distance(ev["x"], ev["y"]) > ARM_DISTANCE:
                        self._cross_armed = True
                    else:
                        return True      # 还没离开边缘，不准再次穿越
                if self._at_enter_edge(ev["x"], ev["y"]):
                    self._enter_remote(ev["x"], ev["y"])
                    return False
            return True

        # ---- 远端模式：全部拦截并转发 ----
        msg = ev["msg"]
        if msg == WM_MOUSEMOVE:
            self._remote_move(ev["x"], ev["y"])
        elif msg in (WM_MOUSEWHEEL, WM_MOUSEHWHEEL):
            self._post({"t": "w",
                        "d": wheel_delta_from_mouse_data(ev["data"]),
                        "h": 1 if msg == WM_MOUSEHWHEEL else 0})
        elif msg in (WM_XBUTTONDOWN, WM_XBUTTONUP):
            pass  # 侧键暂不转发
        else:
            btn = MOUSE_BUTTON_MSGS.get(msg)
            if btn is not None:
                self._post({"t": "m", "b": btn[0], "d": btn[1]})
        return False

    def _remote_move(self, x: int, y: int) -> None:
        dx = x - self._last_x
        dy = y - self._last_y
        if dx or dy:
            self._post({"t": "mm", "dx": dx, "dy": dy})
        self._pin_cursor()

    def _pin_cursor(self) -> None:
        """
        把本机光标钉回虚拟桌面中心，并把位移基准同步成落点。

        这里是整个"无限鼠标"能不能成立的关键：**钩子返回拦截后系统不会更新
        光标位置**（实测确认），光标会停在原地。若不主动把它拉回中心，它很快
        就会被推到屏幕边缘卡死，之后的钩子事件上报的都是同一个被夹住的坐标，
        算出来的位移恒为 0 —— 对端光标于是"永远停在入口那个点"。

        落点要读回来而不能用请求值：多显示器非矩形排布时，系统会把光标夹到
        最近的显示器上，直接拿请求值当基准会累积出假位移。
        """
        vx, vy, vw, vh = self.screen
        self.set_cursor_pos(vx + vw // 2, vy + vh // 2)
        self._last_x, self._last_y = self.get_cursor_pos()
        # 远端期间本机光标应当隐藏。别的程序可能把全局 ShowCursor 计数又加回
        # 正值，让光标（通常钉在中央）重新冒出来。这里每次钉位都顺手确认一次，
        # 可见就再 hide 一次，避免"本机光标回到屏幕中间"的现象。
        if cursor_visible():
            hide_cursor()

    # ------------------------------------------------------------ 键盘

    def _on_key(self, ev) -> bool:
        pre = self.key_pre
        if pre is not None and not pre(ev):
            return False
        vk = ev["vk"]
        mod = modifier_of(vk)
        if ev["up"]:
            if mod:
                self._mods.discard(mod)
        else:
            if mod:
                self._mods.add(mod)
            elif self._hk_vk and vk == self._hk_vk and \
                    self._hk_mods.issubset(self._mods):
                self._toggle()
                return False
        if self.mode == "remote":
            self._post({"t": "k", "s": ev["scan"], "u": 1 if ev["up"] else 0})
            return False
        return True

    def _toggle(self) -> None:
        if self.conn is None:
            self.on_log("对方未连接，热键无效")
            return
        if self.mode == "remote":
            self._return_local(0.5)
            self.on_log("热键：切回本机")
            return
        if self._cross_blocked():
            # 双向互通下本机正被对方操作：热键的语义改成"先把控制权抢回来"，
            # 而不是"也切过去"——否则两端会同时往对方注入，互相打架。
            fn = self.takeback_fn
            if fn is None:
                self.on_log("本机正被对方控制，无法切过去")
                return
            fn()
            return
        x, y = get_cursor_pos()
        self._enter_remote(x, y)
        self.on_log("热键：切到对方")

    # ------------------------------------------------------------ 模式切换

    def _enter_remote(self, x: int, y: int) -> None:
        vx, vy, vw, vh = self.screen
        if self.side in ("left", "right"):
            p = (y - vy) / float(vh) if vh else 0.5
        else:
            p = (x - vx) / float(vw) if vw else 0.5
        self.mode = "remote"
        self._cross_armed = False
        # 每进入一次远端就算一个新会话，序号递增。它和 sid 一起被用来判定
        # 对面发来的 leave 是"结束当前这次会话"还是"上一次会话的迟到消息"。
        self._epoch += 1
        self._cur_epoch = self._epoch
        self._post({"t": "enter", "p": clamp01(p), "sid": self.sid,
                    "ep": self._epoch})
        self._set_cursor_hidden(True)
        self._pin_cursor()          # 钉住并把基准同步到落点
        self._status()

    def _return_local(self, p: float = 0.5, silent: bool = False) -> None:
        if self.mode != "remote":
            return
        self.mode = "local"
        self._cross_armed = False      # 重新合闸前必须先离开边缘
        # 带上会话标识：对端收到 leave 时只认"当前正控制我的那一个"。
        # 否则上一次会话残留的异步 leave 会把刚建立的新会话直接掐掉
        # （两端几乎同时抢控制权时很容易撞上）。sid 区分不了"同一个对端的
        # 先后两次会话"，所以额外带上本次会话的序号 ep。
        self._post({"t": "leave", "sid": self.sid, "ep": self._cur_epoch})
        self._cur_epoch = None
        self._set_cursor_hidden(False)
        self._enter_block_until = time.time() + ENTER_BLOCK_SEC
        vx, vy, vw, vh = self.screen
        p = clamp01(p)
        if self.side == "right":
            self.set_cursor_pos(vx + vw - 4, vy + int(p * (vh - 1)))
        elif self.side == "left":
            self.set_cursor_pos(vx + 4, vy + int(p * (vh - 1)))
        elif self.side == "bottom":
            self.set_cursor_pos(vx + int(p * (vw - 1)), vy + vh - 4)
        else:
            self.set_cursor_pos(vx + int(p * (vw - 1)), vy + 4)
        # 光标被摆回了边缘上，位移基准要跟着过去，否则下一次移动算出来的
        # 增量会包含这次瞬移的距离。
        self._last_x, self._last_y = self.get_cursor_pos()
        if not silent:
            self._status()

    def release(self, p: float = 0.5, silent: bool = False) -> None:
        """主动交出控制权并把自己拉回本机（双向互通的裁决 / 抢占会用到）。"""
        self._return_local(p, silent)

    def _status(self) -> None:
        self.on_status(self.mode,
                       "已连接" if self.conn is not None else "未连接")
