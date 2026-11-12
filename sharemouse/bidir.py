# -*- coding: utf-8 -*-
"""
双向互通（ShareLink）—— 让 A、B 两台电脑的鼠标真正"互通"，像一根对拷线。

原来只有单向：A 跑主控端、B 跑被控端，B 自己的键鼠完全用不上。
ShareLink 在一台机器上**同时**跑 ShareServer 和 ShareClient：

    本机 ── ShareServer ── TCP ──> 对方 ShareClient     本机控制对方
    本机 <── ShareClient ── TCP ── 对方 ShareServer     对方控制本机

两条链路各自独立，于是任意一侧把光标推到边缘都能接管对方，推回来就交还。

必须解决三件事，否则两端会互相注入事件形成回环或僵死：

1. **同一时刻只能有一个方向的会话**
   本机正被对方控制时，主控端不许再穿过去（`block_cross_fn`）。

2. **同时发起控制要有确定性裁决**
   两人都把手上的鼠标推到了各自那侧的边缘，两个 enter 几乎同时发出。
   靠"谁先到"是判不出来的（各看各的网络延迟），改比会话 ID：大者赢，
   两端算出的结果一模一样。输家让出后再接受赢家的控制。见 ShareClient._we_win。

3. **被控制时热键的语义要改**
   本机正被对方操作时按热键，不能再"也切过去"（会变成两边同时注入），
   而是"把本机控制权抢回来"（`takeback_fn`）。

关于 side 的方向：主控端的 side 是"对方在我的哪一边"，被控端的 side 数值上
必须和**配对的那台主控端相同**（它描述的是同一个几何关系），所以本机被控端
取主控端的反方向。
"""

from __future__ import annotations

from .client import ShareClient
from .protocol import DEFAULT_PORT
from .server import ShareServer

OPPOSITE = {"left": "right", "right": "left", "top": "bottom", "bottom": "top"}


class ShareLink:
    def __init__(self, host: str = "", port: int = DEFAULT_PORT,
                 side: str = "right", hotkey: str = "ctrl+alt+s",
                 on_status=None, on_log=None, peer_port: int | None = None):
        if side not in OPPOSITE:
            raise ValueError("未知的方位: %s" % side)
        self.host = (host or "").strip()
        self.port = port
        # 对方监听的端口。默认和本机监听端口相同（两台机器对称部署）；
        # 只有在一台机器上同时跑两端做测试时才需要区分。
        self.peer_port = int(peer_port) if peer_port else port
        self.side = side
        # 两端共用：仲裁时本机主控端往 enter 里塞的就是它，本机被控端拿它去比
        self.sid = None
        self.on_status = on_status or (lambda *_: None)
        self.on_log = on_log or (lambda *_: None)

        self.server = ShareServer(port=port, side=side, hotkey=hotkey,
                                  on_status=lambda *a: self._status(),
                                  on_log=self.on_log)
        self.sid = self.server.sid
        self.client = ShareClient(host=self.host, port=self.peer_port,
                                  side=OPPOSITE[side], sid=self.sid,
                                  on_status=lambda *a: self._status(),
                                  on_log=self.on_log)

        self.server.block_cross_fn = lambda: self.client.active
        self.server.takeback_fn = self.take_back
        self.client.busy_fn = lambda: self.server.mode == "remote"
        self.client.yield_fn = self._yield_to_peer
        self.client.on_active = lambda active: self._status()

    # ------------------------------------------------------------ 生命周期

    def start(self) -> None:
        self.server.start()
        if self.host:
            self.client.start()
            self.on_log("双向互通：监听 %d，同时连接 %s:%d"
                        % (self.port, self.host, self.peer_port))
        else:
            self.on_log("未填写对方 IP：本机只能被对方控制。")
            self.on_log("填上对方 IP 后重启启动开关，两边就都能互相控制了。")
        self._status()

    def stop(self) -> None:
        self.client.stop()
        self.server.stop()
        self._status()

    @property
    def running(self) -> bool:
        return self.server.running

    @property
    def mode(self) -> str:
        if self.server.mode == "remote":
            return "remote"          # 本机正在操作对方
        if self.client.active:
            return "controlled"      # 对方正在操作本机
        return "local"

    # ------------------------------------------------------------ 协作回调

    def _yield_to_peer(self) -> None:
        """仲裁输了：先把本机主控端拉回本机，随后自然会接受对方进入。"""
        self.server.release()

    def take_back(self) -> None:
        """本机热键：从对方手里把控制权抢回来。"""
        self.client.release_remote(0.5)
        # 抢回来时光标通常正停在边缘上，不解除武装会立刻又滑过去。
        self.server.disarm_cross()
        self.server.on_log("热键：已抢回本机控制权")

    def _status(self) -> None:
        up = self.server.conn is not None
        down = self.client.running
        if up and down:
            conn = "双向已连接"
        elif up:
            conn = "已连接（对方还没连回来）"
        elif down:
            conn = "已连到对方（对方没连过来）"
        else:
            conn = "等待连接…"
        self.on_status(self.mode, conn)
