# -*- coding: utf-8 -*-
"""
被控端（Client）—— **内部组件**，不是用户可选项。

用户只面对一种模式：双向互通（bidir.ShareLink）。它在每台机器上同时起一个
ShareServer（本机控制对方）和一个 ShareClient（对方控制本机），所以这两个类
是双向互通的左右半边，单独拿出来跑就是旧版的单向模式（已不再对外提供）。

职责：连接对方的主控端，上报自己的屏幕尺寸，
然后把收到的键鼠事件用 SendInput / SetCursorPos 注入到本系统中。

当本地光标被推回到朝向主控端的那一侧边缘时，主动上报 left，
主控端随即收回控制权。

双向互通（见 bidir.ShareLink）时本机同时也跑着主控端。这时若对方发来 enter
而本机也正在控制对方，双方需要一个**算出来完全一样**的裁决结果，否则会出现
"两边都在往对方注入事件"的回环。这里比较双方各自的会话 ID：大者赢。
"""

from __future__ import annotations

import socket
import threading
import time

from . import win32
from .protocol import (
    DEFAULT_PORT, SIDES, Connection, clamp01, connect,
)
from .win32 import (
    get_cursor_pos, get_virtual_screen, inject_key, inject_mouse_button,
    inject_wheel, set_cursor_pos,
)

ARM_DISTANCE = 12   # 进入后必须离开边缘这么远，才允许再次触发回穿（防来回抖动）
RETRY_INTERVAL = 3.0
PING_INTERVAL = 3.0


class ShareClient:
    # 双向互通协作钩子的默认值。放在类上是为了让 `ShareClient.__new__()`
    # 这种不走 __init__ 的测试构造方式也能安全调用。
    busy_fn = None
    yield_fn = None
    on_active = None
    sid = None

    def __init__(self, host: str, port: int = DEFAULT_PORT,
                 side: str = "left", on_status=None, on_log=None,
                 sid: str | None = None):
        if side not in SIDES:
            raise ValueError("未知的方位: %s" % side)
        self.host = host
        self.port = port
        self.side = side
        self.sid = sid
        self.on_status = on_status or (lambda *_: None)
        self.on_log = on_log or (lambda *_: None)

        self.screen = get_virtual_screen()
        self.x, self.y = get_cursor_pos()
        self.active = False
        self.armed = False
        self._entry = 0
        self._peer_sid = None   # 当前正控制本机的那个会话的标识（哪台机器）
        self._peer_ep = None    # 当前会话的序号（同一台机器的先后两次会话）

        self.conn: Connection | None = None
        self._stop = threading.Event()
        self._started = False
        self._self_connect = False   # 连到了自己：别再 3 秒一次地重试了
        self._down_keys = set()
        self._down_buttons = set()

        # 双向互通专用协作钩子，由 bidir.ShareLink 注入；留 None 时与纯被控端一致。
        self.busy_fn = None      # 本机是否正在控制对方
        self.yield_fn = None     # 本机让出控制权
        self.on_active = None    # 被对方控制的状态发生变化

    def set_cursor_pos(self, x: int, y: int) -> None:
        """移动本机光标。测试里替换这个实例方法即可拿到独立的虚拟光标。"""
        set_cursor_pos(x, y)

    # ------------------------------------------------------------ 生命周期

    def start(self) -> None:
        if self._started:
            return
        self._started = True
        self._stop.clear()
        threading.Thread(target=self._run_loop, daemon=True,
                         name="SM-client").start()
        self._status()

    def stop(self) -> None:
        self._stop.set()
        self._started = False
        if self.conn is not None:
            self.conn.close()
            self.conn = None
        self._set_active(False)
        self._release_all()
        self.on_log("已停止")
        self._status()

    @property
    def running(self) -> bool:
        return self._started and self.conn is not None

    # ------------------------------------------------------------ 连接

    def _run_loop(self):
        while not self._stop.is_set():
            try:
                sock = connect(self.host, self.port, timeout=3.0)
            except OSError as e:
                self.on_log("连接 %s:%d 失败(%s)，%.0f 秒后重试"
                            % (self.host, self.port, e.strerror or e,
                               RETRY_INTERVAL))
                self._status()
                if self._stop.wait(RETRY_INTERVAL):
                    break
                continue
            self.conn = Connection(sock)
            self.on_log("已连上对方 %s:%d" % (self.host, self.port))
            try:
                self.conn.send({"t": "hello", "side": self.side,
                                "screen": self.screen, "sid": self.sid})
            except OSError:
                self.conn.close()
                self.conn = None
                continue
            threading.Thread(target=self._ping_loop, daemon=True,
                             name="SM-ping").start()
            self._recv_loop(self.conn)
            self.conn = None
            self._set_active(False)
            self._release_all()
            if self._self_connect:
                # 自己连自己：重连一百次还是自己，只会把日志刷爆。
                self.on_log("已停止重连。把「对方 IP」改成另一台电脑的地址，"
                            "再重新点一次「启动」。")
                self._status()
                break
            self.on_log("与对方断开")
            self._status()
            if self._stop.is_set():
                break

    def _ping_loop(self):
        conn = self.conn
        while not self._stop.is_set() and self.conn is conn:
            try:
                conn.send({"t": "ping"})
            except OSError:
                return
            if self._stop.wait(PING_INTERVAL):
                return

    def _recv_loop(self, conn: Connection):
        while not self._stop.is_set() and self.conn is conn:
            try:
                msg = conn.recv()
            except (socket.timeout, TimeoutError):
                continue          # 读超时只是暂时没数据，不是掉线
            except OSError:
                break
            if msg is None:
                break
            self._handle(msg)

    # ------------------------------------------------------------ 事件处理

    def _handle(self, msg) -> None:
        t = msg.get("t")
        try:
            if t == "hello":
                self._on_hello(msg)
            elif t == "enter":
                self._on_enter(msg.get("p", 0.5), msg.get("sid"),
                               msg.get("ep"))
            elif t == "leave":
                # 只接受"当前正在控制本机的那个会话"发来的 leave。
                #
                # sid 只区分"是哪台机器"，区分不了"同一台机器的先后两次会话"：
                # 抢回控制权后对方立刻再次接管时，上一次会话的 leave 可能还在
                # 网络上飘着，sid 完全对得上，会把刚建好的新会话直接掐掉
                # （表现为对面动鼠标本机没反应）。所以再叠一层会话序号 ep，
                # 只有 enter 时记下的那个序号才作数。
                if self._is_current_session(msg):
                    self._on_leave()
            elif t == "mm":
                self._move(msg.get("dx", 0), msg.get("dy", 0))
            elif t == "m":
                self._button(msg.get("b", 0), bool(msg.get("d")))
            elif t == "w":
                inject_wheel(msg.get("d", 0), bool(msg.get("h")))
            elif t == "k":
                self._key(msg.get("s", 0), bool(msg.get("u")))
            elif t == "pong":
                pass
        except Exception as e:  # 注入环节出错也不能让连接挂掉
            self.on_log("处理事件出错：%r" % (e,))

    def _send_any(self, payload: dict, kind: str) -> None:
        conn = self.conn
        if conn is None:
            return
        try:
            conn.send(dict(payload, t=kind))
        except OSError as e:
            self.on_log("发送 %s 失败：%s" % (kind, e))

    def _on_hello(self, msg) -> None:
        """
        握手：确认连上的确实是"另一台电脑"。

        最常踩的坑是「对方 IP」填成了**本机地址**（扫描时列表里有自己，
        双击选错就中招）。这时本机 client 连的是本机 server，推出去的鼠标
        会被自己接住 —— 而自己此刻正处在远端模式，于是立刻触发"双方同时
        发起控制"的裁决并被弹回，表现为"鼠标一推过去就被打回来"。
        认出来就断开，并且不再重试。
        """
        peer = msg.get("sid")
        if not peer or not self.sid or peer != self.sid:
            return
        self._self_connect = True
        self.on_log("连上的是本机自己：「对方 IP」填的是这台电脑的地址。")
        self.on_log("请改成另一台电脑的 IP"
                    "（扫描列表里已经把本机剔掉了，重新扫一次即可）。")
        if self.conn is not None:
            try:
                self.conn.close()
            except OSError:
                pass

    def _on_enter(self, p: float, peer_sid=None, peer_ep=None) -> None:
        # ---- 先仲裁：对方要来控制我，可我这边也刚好在控制对方 ----------
        if self._busy():
            if self._we_win(peer_sid):
                self.on_log("双方同时发起控制，本机保留控制权")
                # 必须回一句"你没抢到"：对方此刻已经进了远端模式，事件全被
                # 拦下并往这边发，而我们不接收 —— 它那边的鼠标会彻底失灵，
                # 只能靠按热键自救。
                self._deny_peer()
                return
            self._yield()
            self.on_log("双方同时发起控制，本机让出控制权")
        # --------------------------------------------------------------
        self._release_all()
        self._peer_sid = peer_sid
        self._peer_ep = peer_ep
        cx, cy, cw, ch = self.screen
        p = clamp01(p)
        if self.side in ("left", "right"):
            self.x = cx if self.side == "right" else cx + cw - 1
            self.y = cy + int(p * (ch - 1))
            axis_value = self.x
        else:
            self.y = cy if self.side == "bottom" else cy + ch - 1
            self.x = cx + int(p * (cw - 1))
            axis_value = self.y
        self.set_cursor_pos(self.x, self.y)
        self._entry = axis_value
        self.armed = False
        self._set_active(True)
        self._status()

    # ------------------------------------------------------- 双向互通协作

    def _busy(self) -> bool:
        """本机是否正在控制对方（本机主控端处在远端模式）。"""
        fn = self.busy_fn
        return bool(fn is not None and fn())

    def _we_win(self, peer_sid) -> bool:
        """
        双方同时想接管对方时的裁决。

        规则必须**两端算出来一致**：会话 ID 大的一方赢。赢家忽略对方发来的
        enter 继续控制对方；输家先把自己的主控端拉回本机，再接受对方的控制。
        若用"谁先到谁赢"这类依赖时序的判断，两端可能同时认为自己赢了，于是
        谁都在等对方放手，会话直接僵死。
        """
        if not peer_sid or not self.sid:
            return True          # 没有协商信息时按老办法：本机已在控制，就不让位
        return str(self.sid) > str(peer_sid)

    def _yield(self) -> None:
        fn = self.yield_fn
        if fn is not None:
            fn()

    def _deny_peer(self) -> None:
        """通知对方：这次接管没成功，请退出远端模式。"""
        if self.conn is not None:
            try:
                self.conn.send({"t": "deny"})
            except OSError:
                pass

    def _set_active(self, value: bool) -> None:
        if self.active == value:
            return
        self.active = value
        fn = self.on_active
        if fn is not None:
            try:
                fn(value)
            except Exception:
                pass

    def release_remote(self, p: float = 0.5) -> None:
        """放弃接收对方的输入 —— 本机热键"抢回控制权"时调用。"""
        if not self.active:
            return
        self._go_back(p)
        self.on_log("已收回本机控制权")

    def _is_current_session(self, msg) -> bool:
        """判断这条控制类消息属于"此刻正在控制本机的那个会话"。"""
        ep = msg.get("ep")
        if ep is not None:
            # 带会话序号的一方，序号就是唯一依据（它比 sid 更严格）。
            return ep == self._peer_ep
        sid = msg.get("sid")
        if sid is None or self._peer_sid is None:
            return True
        return sid == self._peer_sid

    def _on_leave(self) -> None:
        self._peer_sid = None
        self._peer_ep = None
        self._set_active(False)
        self.armed = False
        self._release_all()
        self._status()

    def _release_all(self) -> None:
        for scan in list(self._down_keys):
            inject_key(scan, True)
        self._down_keys.clear()
        for b in list(self._down_buttons):
            inject_mouse_button(b, False)
        self._down_buttons.clear()

    def _move(self, dx: int, dy: int) -> None:
        if not self.active or (dx == 0 and dy == 0):
            return
        cx, cy, cw, ch = self.screen
        # 先按"想去的位置"判定是否解除回穿封锁，再裁剪到屏幕内。
        #
        # 关键：必须用**未裁剪**的坐标。刚进来时光标正贴在入口边上，此时往外
        # 推会被 min/max 夹回边线上，裁剪后的位移恒为 0，于是永远解不开封锁
        # —— 表现就是"鼠标到了对端就再也回不来"，只能先往里走一段再往外。
        rawx, rawy = self.x + dx, self.y + dy
        if not self.armed:
            # 刚进来的一段距离内不响应回穿，避免两端来回"打乒乓球"
            raw = rawx if self.side in ("left", "right") else rawy
            if abs(raw - self._entry) > ARM_DISTANCE:
                self.armed = True

        nx = min(max(rawx, cx), cx + cw - 1)
        ny = min(max(rawy, cy), cy + ch - 1)

        if self.armed:
            if self.side == "right" and dx < 0 and nx <= cx:
                self._go_back((ny - cy) / float(ch) if ch else 0.5)
                return
            if self.side == "left" and dx > 0 and nx >= cx + cw - 1:
                self._go_back((ny - cy) / float(ch) if ch else 0.5)
                return
            if self.side == "bottom" and dy < 0 and ny <= cy:
                self._go_back((nx - cx) / float(cw) if cw else 0.5)
                return
            if self.side == "top" and dy > 0 and ny >= cy + ch - 1:
                self._go_back((nx - cx) / float(cw) if cw else 0.5)
                return

        self.x, self.y = nx, ny
        self.set_cursor_pos(nx, ny)

    def _go_back(self, p: float) -> None:
        self._set_active(False)
        self.armed = False
        self._release_all()
        if self.conn is not None:
            try:
                self.conn.send({"t": "left", "p": clamp01(p)})
            except OSError:
                pass
        self._status()

    def _button(self, button: int, down: bool) -> None:
        if down:
            self._down_buttons.add(button)
        else:
            self._down_buttons.discard(button)
        inject_mouse_button(button, down)

    def _key(self, scan: int, up: bool) -> None:
        if up:
            self._down_keys.discard(scan)
        else:
            self._down_keys.add(scan)
        inject_key(scan, up)

    def _status(self) -> None:
        self.on_status("remote" if self.active else "local",
                       "已连接" if self.conn is not None else "未连接")
