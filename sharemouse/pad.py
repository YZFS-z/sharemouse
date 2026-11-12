# -*- coding: utf-8 -*-
"""
手机控制（PadServer）—— 让同一局域网里的手机当触控板 / 键盘来用。

和电脑之间那套双向互通是**互相平行**的两件事：本机被对方电脑控制时走的是
ShareClient（要 enter 抢占、要仲裁、要处理"光标被推回来"），而手机连进来时
对面既没有鼠标也没有屏幕，那些语义全都不成立。所以这里不复用 ShareClient，
另起一条很薄的链路：

    手机 →（换行分隔的 JSON）→ PadServer → win32 注入到本机

好处是互不干扰：手机上划拉两下不会把正在进行的电脑互通会话解雇掉，反过来
也一样。

端口：默认 24803（放行防火墙.bat 里已经带上）。支持多台手机同时连接
（互不顶替），每条连接按先后顺序占一个手柄位（1~4 号）：手柄模式下
每台手机是一个独立的 Xbox 360 手柄（ViGEmBus 上限 4 个），触控板/键盘
模式下则共享同一套键鼠（和多只鼠标接在一台电脑上一样）。

可选的 PIN：局域网不是总能信（公司网关、合租 wifi），填了 PIN 之后第一条
消息必须是 {"t":"auth","pin":"xxxxxx"}，否则直接断开。留空就是不校验。

手柄映射（手机当电脑手柄用）：
    手机 → {"t":"ax","i":0|1,"x":..,"y":..}  摇杆轴值（-1~1，0=左 1=右）
         → {"t":"gp","b":"a|b|x|y|lb|rb|lt|rt|back|start|home|du|dd|dl|dr","d":bool}
    两种注入方式：
      · 虚拟 Xbox 手柄（默认，装了 ViGEmBus 驱动时）：摇杆/扳机/按钮直接进
        系统里的标准 XInput 手柄，只认手柄的游戏（Xbox 布局、十字键切武器、
        扳机油门）全都能认，和插了真手柄没有区别；
      · 键盘鼠标（降级，没装驱动时）：轴按死区映射成 WASD（左）/ 鼠标视角
        （右），按钮查 GAMEPAD_MAP 转虚拟键或鼠标键。适合不支持手柄的老游戏。
    映射表是普通 dict，想改键改 GAMEPAD_MAP 即可。
"""

from __future__ import annotations

import socket
import threading
import time

from . import win32
from .protocol import Connection, clamp01, new_server_socket

DEFAULT_PAD_PORT = 24803

# 连上后多久还没通过 PIN 就踢掉（秒）。只针对开了 PIN 的情况。
AUTH_TIMEOUT = 15.0

# 最多几台手机同时在线。ViGEmBus 驱动最多挂 4 个 Xbox 360 设备，
# 键盘映射模式同样按 4 封顶（语义一致：1~4 号手柄）。满了之后新
# 连接会收到 {"t":"full"} 并被礼貌地关掉，不会干等。
MAX_PADS = 4

# 单次位移的硬上限。手机上报的 dx/dy 一旦因为 bug 冒出一个天文数字，
# 光标会瞬间飞到屏幕角落，看着像被别人动过鼠标。
MAX_STEP = 2000

# ---------------------------------------------------------------- 手柄映射

# Windows 虚拟键码
_VK_W, _VK_A, _VK_S, _VK_D = 0x57, 0x41, 0x53, 0x44
_VK_SPACE, _VK_J, _VK_K, _VK_L = 0x20, 0x4A, 0x4B, 0x4C
_VK_Q, _VK_E = 0x51, 0x45
_VK_ESC, _VK_TAB, _VK_LWIN = 0x1B, 0x09, 0x5B
_VK_LEFT, _VK_UP, _VK_RIGHT, _VK_DOWN = 0x25, 0x26, 0x27, 0x28

# 摇杆死区：|轴| 小于这个值当作回中。手机端也有一道小死区，
# 这里是电脑端的兜底，顺带把模拟量抖动的"光标自己爬"压掉。
STICK_DEADZONE = 0.2

# 右摇杆推满时每帧移动多少像素（视角灵敏度）。
R_STICK_GAIN = 22.0

# 手柄按钮 → 动作。值 ("vk", 码) 是虚拟键，("mouse", 0/1/2) 是鼠标键。
# 默认按 Xbox 布局 + 最常用的 PC 游戏键位配，想改直接改这个 dict。
GAMEPAD_MAP = {
    "a": ("vk", _VK_SPACE),      # 跳 / 确认
    "b": ("vk", _VK_J),          # 取消 / 攻击
    "x": ("vk", _VK_K),
    "y": ("vk", _VK_L),
    "lb": ("vk", _VK_Q),
    "rb": ("vk", _VK_E),
    "lt": ("mouse", 0),          # 扳机 → 左键（开枪）
    "rt": ("mouse", 1),          # 扳机 → 右键（瞄准）
    "back": ("vk", _VK_ESC),
    "start": ("vk", _VK_TAB),
    "home": ("vk", _VK_LWIN),
    "du": ("vk", _VK_UP),        # 十字键
    "dd": ("vk", _VK_DOWN),
    "dl": ("vk", _VK_LEFT),
    "dr": ("vk", _VK_RIGHT),
}

# 左摇杆 → 方向键（WASD）。x/y 各自独立判断死区，
# 所以斜推 = 两个键同时按住，和实体摇杆一样。
_L_STICK_KEYS = {
    "x-": _VK_A, "x+": _VK_D,
    "y-": _VK_W, "y+": _VK_S,
}


# ---------------------------------------------------------------- 虚拟手柄后端
#
# 键盘映射的硬伤：游戏里"按 A 跳""RT 开枪"认的是标准手柄的按钮/扳机轴，
# 不是键盘键——所以只认手柄的游戏对键盘映射毫无反应。ViGEmBus 驱动的虚拟
# Xbox 360 手柄把手机输入直接变成系统里的真手柄，游戏那边看到的和插了
# 一个 Xbox 手柄完全一样。
#
# 依赖：pip 包 vgamepad（自带 ViGEmClient DLL）+ 系统里的 ViGEmBus 驱动
# （vgamepad 的安装目录里带 MSI，app 里有一键安装引导）。没装驱动时
# vigem_x360_or_none() 返回 None，自动降级回键盘鼠标映射。

class ViGEmX360Pad:
    """虚拟 Xbox 360 手柄（vgamepad + ViGEmBus）。

    接口刻意保持简单（button/trigger/stick/release），测试里可以整个换掉。
    摇杆的 y 注意方向：手机屏幕坐标 y 向下为正，手柄摇杆 y 向上为正，
    所以调用方传进来的值必须先取反 —— 见 GamepadMapper.axis。
    """

    # 手机端按钮名 → vgamepad 的 XUSB_BUTTON。LT/RT 是扳机轴不在这张表里。
    _BUTTONS = {
        "a": "XUSB_GAMEPAD_A",
        "b": "XUSB_GAMEPAD_B",
        "x": "XUSB_GAMEPAD_X",
        "y": "XUSB_GAMEPAD_Y",
        "du": "XUSB_GAMEPAD_DPAD_UP",
        "dd": "XUSB_GAMEPAD_DPAD_DOWN",
        "dl": "XUSB_GAMEPAD_DPAD_LEFT",
        "dr": "XUSB_GAMEPAD_DPAD_RIGHT",
        "lb": "XUSB_GAMEPAD_LEFT_SHOULDER",
        "rb": "XUSB_GAMEPAD_RIGHT_SHOULDER",
        "back": "XUSB_GAMEPAD_BACK",
        "start": "XUSB_GAMEPAD_START",
        "home": "XUSB_GAMEPAD_GUIDE",
    }

    def __init__(self):
        import vgamepad as vg
        self._vg = vg
        self._pad = vg.VX360Gamepad()   # 驱动没装这里会抛异常

    def button(self, name: str, down: bool) -> None:
        attr = self._BUTTONS.get(name)
        if attr is None:
            return
        btn = getattr(self._vg.XUSB_BUTTON, attr)
        if down:
            self._pad.press_button(btn)
        else:
            self._pad.release_button(btn)
        self._pad.update()

    def trigger(self, side: int, value: float) -> None:
        """side 0=左扳机 1=右扳机，value 0~1（半扣就是半扣）。"""
        v = 0.0 if value < 0.0 else (1.0 if value > 1.0 else float(value))
        if side == 0:
            self._pad.left_trigger_float(v)
        else:
            self._pad.right_trigger_float(v)
        self._pad.update()

    def stick(self, side: int, x: float, y: float) -> None:
        if side == 0:
            self._pad.left_joystick_float(x, y)
        else:
            self._pad.right_joystick_float(x, y)
        self._pad.update()

    def release(self) -> None:
        """所有按钮/轴/扳机归位（掉线、停用手柄时用）。"""
        try:
            self._pad.reset()
        except Exception:
            pass


def vigem_x360_or_none(on_log=None):
    """能建起虚拟 Xbox 手柄就返回实例，否则返回 None（调用方降级）。

    两种情况返回 None：没装 vgamepad 包，或装了包但系统里没有 ViGEmBus
    驱动（VX360Gamepad() 会抛异常）。两种都在界面上有对应提示。
    """
    try:
        return ViGEmX360Pad()
    except Exception as e:
        if on_log is not None:
            on_log("虚拟手柄不可用（%s），手柄输入将走键盘映射" % e)
        return None


class GamepadMapper:
    """把手机上报的摇杆 / 按钮注入成本机的键盘鼠标。

    按住语义：轴推出死区 = 键按下，回到死区 = 键抬起；按钮 d=true 按下、
    d=false 抬起。重复的按下 / 抬起是幂等的（不会发出第二遍），
    掉线时 release_all() 一次收干净，不会留下"按键卡住"。
    """

    def __init__(self, on_axis_mouse=None, x360=None):
        # 右摇杆走的是鼠标，测试里可以塞个假的进来记录
        self._on_axis_mouse = on_axis_mouse
        # 虚拟 Xbox 手柄后端（None＝键盘鼠标降级模式）
        self._x360 = x360
        self._l_down: set[int] = set()     # 左摇杆当前按住的 vk
        self._btn_down: set[str] = set()   # 当前按住的按钮名
        self._btn_mods: dict[str, tuple] = {}

    # ---- 摇杆

    def axis(self, stick: int, fx: float, fy: float) -> None:
        try:
            fx = max(-1.0, min(1.0, float(fx)))
            fy = max(-1.0, min(1.0, float(fy)))
        except (TypeError, ValueError):
            return
        if self._x360 is not None:
            # 虚拟手柄：轴值直接透传。手机屏幕 y 向下为正、手柄 y 向上为正，
            # 取反；死区交给手机端（0.08）和游戏自己。
            self._x360.stick(stick, fx, -fy)
            return
        if stick == 0:
            self._left_stick(fx, fy)
        elif stick == 1:
            self._right_stick(fx, fy)

    def _left_stick(self, fx: float, fy: float) -> None:
        want = set()
        if fx < -STICK_DEADZONE:
            want.add(_L_STICK_KEYS["x-"])
        elif fx > STICK_DEADZONE:
            want.add(_L_STICK_KEYS["x+"])
        if fy < -STICK_DEADZONE:
            want.add(_L_STICK_KEYS["y-"])
        elif fy > STICK_DEADZONE:
            want.add(_L_STICK_KEYS["y+"])
        for vk in self._l_down - want:
            win32.inject_vk(vk, True)
        for vk in want - self._l_down:
            win32.inject_vk(vk, False)
        self._l_down = want

    def _right_stick(self, fx: float, fy: float) -> None:
        if abs(fx) < STICK_DEADZONE:
            fx = 0.0
        if abs(fy) < STICK_DEADZONE:
            fy = 0.0
        if fx == 0.0 and fy == 0.0:
            return
        dx = int(round(fx * R_STICK_GAIN))
        dy = int(round(fy * R_STICK_GAIN))
        if not dx and not dy:
            return
        if self._on_axis_mouse is not None:
            self._on_axis_mouse(dx, dy)
        else:
            x, y, w, h = win32.get_virtual_screen()
            cx, cy = win32.get_cursor_pos()
            win32.set_cursor_pos(max(x, min(x + w - 1, cx + dx)),
                                 max(y, min(y + h - 1, cy + dy)))

    # ---- 按钮

    def button(self, name: str, down: bool) -> None:
        name = str(name)
        if self._x360 is not None:
            # 虚拟手柄：扳机走模拟轴（半扣就是半扣），其余走 XUSB 按钮。
            if name == "lt":
                self._x360.trigger(0, 1.0 if down else 0.0)
                return
            if name == "rt":
                self._x360.trigger(1, 1.0 if down else 0.0)
                return
            self._x360.button(name, down)
            return
        action = GAMEPAD_MAP.get(name)
        if action is None:
            return
        if down:
            if name in self._btn_down:
                return                      # 已经按着了，幂等
            self._btn_down.add(name)
            self._btn_mods[name] = action
            self._apply(action, True)
        else:
            if name not in self._btn_down:
                return
            self._btn_down.discard(name)
            action = self._btn_mods.pop(name, action)
            self._apply(action, False)

    @staticmethod
    def _apply(action: tuple, down: bool) -> None:
        kind = action[0]
        if kind == "vk":
            win32.inject_vk(int(action[1]), not down)
        elif kind == "mouse":
            win32.inject_mouse_button(int(action[1]), down)

    # ---- 收尾

    def release_all(self) -> None:
        """所有按住的键 / 鼠标键全部抬起（掉线、停用手柄时用）。"""
        if self._x360 is not None:
            # 虚拟手柄：整个手柄归位（按钮、轴、扳机一次清净）
            self._x360.release()
            return
        for vk in self._l_down:
            win32.inject_vk(vk, True)
        self._l_down.clear()
        for name in list(self._btn_down):
            action = self._btn_mods.pop(name, GAMEPAD_MAP.get(name))
            if action is not None:
                self._apply(action, False)
        self._btn_down.clear()


class _Session:
    """一条连接 + 它占用的手柄位编号（1~MAX_PADS）。

    每个 session 自带一个 GamepadMapper（手柄模式下背后是一个独立的
    X360 设备），所以多台手机各按各的，互不干扰；谁掉线只归位谁。
    source 区分来源："tcp"＝装了 APK 的手机，"web"＝浏览器扫码进来的
    网页手柄，两条路共用同一组手柄位。
    """

    __slots__ = ("conn", "index", "gamepad", "authed", "deadline", "source")

    def __init__(self, conn: Connection, index: int, gamepad, pin: str,
                 source: str = "tcp"):
        self.conn = conn
        self.index = index
        self.gamepad = gamepad
        self.authed = not pin
        self.deadline = (time.time() + AUTH_TIMEOUT) if pin else None
        self.source = source


class PadServer:
    def __init__(self, port: int = DEFAULT_PAD_PORT, pin: str = "",
                 on_log=None, on_peer=None, gamepad_backend=None):
        self.port = int(port)
        self.pin = (pin or "").strip()
        self.on_log = on_log or (lambda *_: None)
        # 有手机连上 / 断开时通知上层，参数是在线手柄列表：
        # [{"i": 编号 1~4, "addr": "ip:port"}, ...]（没人连时是空列表）
        self.on_peer = on_peer or (lambda *_: None)
        self._srv: socket.socket | None = None
        # 手柄位 → session。位号按连接顺序分配，断开后回收给后来者。
        self._conns: dict[int, _Session] = {}
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        # 虚拟手柄池：第 i 台手机连上时惰性建第 i 个 X360 设备（没装驱动
        # 就是 None，该连接降级键盘映射）。断开时不销毁设备（vgamepad
        # 没暴露 target_remove），只 reset 归位，下一个连上的接着用。
        self._x360_pool: list = []
        self._x360_broken = False   # 试过建不成（没驱动），别再每条连接都试
        # gamepad_backend 记**用户的选择**（auto/kbd），不归一化：
        # auto 但驱动没装上时实际走了键盘映射，若把这里改成 "kbd"，
        # 上层每次比对都会以为"选择变了"而重建监听。
        self.gamepad_backend = gamepad_backend or "auto"

    # ------------------------------------------------------------ 生命周期

    def start(self) -> None:
        if self._srv is not None:
            return
        self._stop.clear()
        # backlog 放大：几台手机可能在同一瞬间连进来
        self._srv = new_server_socket(self.port, backlog=MAX_PADS * 2)
        self.on_log("手机控制：已在端口 %d 上等待连接…" % self.port)
        self._thread = threading.Thread(target=self._accept_loop,
                                        daemon=True, name="Pad-accept")
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._srv is not None:
            try:
                self._srv.close()
            except OSError:
                pass
            self._srv = None
        with self._lock:
            sessions = list(self._conns.values())
            self._conns.clear()
        for s in sessions:
            try:
                s.conn.close()
            except OSError:
                pass
            s.gamepad.release_all()
        # 池子里的虚拟手柄也全部归位：停用监听时，系统里不该留着
        # 半按着的摇杆 / 扳机（多数 session 掉线时已归位过，幂等）
        for pad in self._x360_pool:
            if pad is not None:
                try:
                    pad.release()
                except Exception:
                    pass
        self._thread = None
        self.on_log("手机控制：已停止")

    @property
    def running(self) -> bool:
        return self._srv is not None

    @property
    def peers(self):
        """在线手柄列表（按编号排序）。

        每项 {"i": 编号, "addr": "ip:port", "source": "tcp"|"web"}。
        """
        with self._lock:
            out = []
            for idx in sorted(self._conns):
                s = self._conns[idx]
                out.append({"i": idx, "addr": self._peer_text(s.conn),
                            "source": s.source})
            return out

    @staticmethod
    def _peer_text(conn: Connection):
        try:
            return "%s:%d" % conn.sock.getpeername()
        except (OSError, AttributeError):
            return None

    # -------------------------------------------------- 手柄位（供外部通道复用）

    def claim(self, conn, source: str = "tcp", authed=None):
        """占一个手柄位并建好这一路独立的注入器，满员返回 None。

        TCP 通道（_accept_loop）和网页 WebSocket 通道（webpad.py）都走
        这里，所以 APK 手机和浏览器扫码的手机共享 1~MAX_PADS 号手柄位，
        不会出现"两边各占一个 1 号"打架的情况。
        authed 给外部通道用：token 已在 HTTP 层验过就传 True，不必再
        走一遍 TCP 的 PIN 认证流程。
        """
        with self._lock:
            used = set(self._conns)
            index = next((i for i in range(1, MAX_PADS + 1)
                          if i not in used), None)
            if index is None:
                return None
            s = _Session(conn, index, self._new_gamepad(index), self.pin,
                         source=source)
            if authed is not None:
                s.authed = bool(authed)
                s.deadline = None
            self._conns[index] = s
            return s

    def release(self, session) -> None:
        """归还外部通道占的手柄位：归位这一路 + 通知上层。"""
        self._drop(session)

    # ------------------------------------------------------------ 手柄注入

    def _new_gamepad(self, index: int):
        """第 index 号手柄位的注入器。

        auto 且 ViGEmBus 在位 → 独立的虚拟 Xbox 360 手柄（每人一个真
        手柄）；否则键盘映射降级（多路共享一套键鼠，和多只鼠标接在
        一台电脑上一样）。
        """
        x360 = None
        if self.gamepad_backend != "kbd" and not self._x360_broken:
            x360 = self._ensure_x360(index)
        return GamepadMapper(x360=x360)

    def _ensure_x360(self, index: int):
        # 池按下标 0..MAX_PADS-1 对齐手柄位 1..MAX_PADS
        while len(self._x360_pool) < index:
            self._x360_pool.append(None)
        if self._x360_pool[index - 1] is None:
            pad = vigem_x360_or_none(self.on_log)
            self._x360_pool[index - 1] = pad
            if pad is None:
                self._x360_broken = True   # 没驱动，后面别再试了
        return self._x360_pool[index - 1]

    # ------------------------------------------------------------ 网络

    def _accept_loop(self) -> None:
        while not self._stop.is_set() and self._srv is not None:
            try:
                sock, addr = self._srv.accept()
            except OSError:
                break
            conn = Connection(sock)
            session = self.claim(conn, "tcp")
            if session is None:
                # 满员：说清楚再关掉，别让手机干等
                self.on_log("手机 %s:%d 连上来，但手柄位已满（最多 %d 台），"
                            "已拒绝" % (addr[0], addr[1], MAX_PADS))
                try:
                    conn.send({"t": "full", "max": MAX_PADS,
                               "why": "手柄位已满（最多 %d 台手机）" % MAX_PADS})
                except OSError:
                    pass
                try:
                    conn.close()
                except OSError:
                    pass
                continue
            self.on_log("手机已连接：%s:%d（%d 号手柄）"
                        % (addr[0], addr[1], session.index))
            self._notify_peer()
            threading.Thread(target=self._serve, args=(session,),
                             daemon=True,
                             name="Pad-recv-%d" % session.index).start()

    def _serve(self, session: _Session) -> None:
        """
        一条连接的处理循环：认证 → 收指令 → 分发。

        多连接并存，互不顶替：收不到完整一行就一直等着（Connection.recv
        本身会攒缓冲区），直到 EOF、PIN 超时或者服务停止。
        """
        conn = session.conn
        try:
            while not self._stop.is_set():
                if session.deadline and time.time() > session.deadline \
                        and not session.authed:
                    self.on_log("%d 号手柄没有在限定时间内送来 PIN，已断开。"
                                % session.index)
                    break
                try:
                    msg = conn.recv()
                except (socket.timeout, TimeoutError):
                    continue
                if msg is None:
                    break
                if not isinstance(msg, dict):
                    continue
                if not session.authed:
                    if msg.get("t") == "auth" and \
                            str(msg.get("pin", "")) == self.pin:
                        session.authed = True
                        session.deadline = None
                        self._say_hello(session)
                        continue
                    self._send(conn, {"t": "deny", "why": "需要 PIN"})
                    self.on_log("%d 号手柄的 PIN 不对，已断开。" % session.index)
                    break
                self._handle(msg, session)
        except OSError:
            pass
        finally:
            self._drop(session)

    def _drop(self, session: _Session) -> None:
        """一条连接结束：摘除、归位**这一路**的输入、通知上层。

        只归位掉线那一个手柄——别人按着的键 / 推着的摇杆一个都不能碰，
        不然多人游戏里一个人掉线，其他人跟着「按键卡住」。
        """
        peer = self._peer_text(session.conn)
        with self._lock:
            if self._conns.get(session.index) is session:
                del self._conns[session.index]
        try:
            session.conn.close()
        except OSError:
            pass
        kind = "网页手柄" if session.source == "web" else "手机"
        if peer:
            self.on_log("%s已断开（%s，%d 号手柄）"
                        % (kind, peer, session.index))
        else:
            self.on_log("%s已断开（%d 号手柄）" % (kind, session.index))
        # 手机走了：把它按着的键全松开，免得"按键卡住"（比如左摇杆
        # 推着时掉线，WASD 会一直按着）
        session.gamepad.release_all()
        self._notify_peer()

    def _notify_peer(self) -> None:
        try:
            self.on_peer(self.peers)
        except Exception:
            pass

    def _send(self, conn: Connection, obj) -> None:
        try:
            conn.send(obj)
        except OSError:
            pass

    def _say_hello(self, session: _Session) -> None:
        x, y, w, h = win32.get_virtual_screen()
        # "pad" 告诉手机它是几号手柄（手机端现在不显示，协议先留好位；
        # 以后想在一号机屏幕上标个①就是加个字段解析的事）
        self._send(session.conn, {"t": "ready", "screen": [w, h],
                                  "machine": socket.gethostname(),
                                  "pad": session.index, "max": MAX_PADS})

    # ------------------------------------------------------------ 消息处理

    def _handle(self, msg: dict, session: _Session) -> None:
        t = msg.get("t")
        try:
            if t == "hello":
                self._say_hello(session)
            elif t == "ping":
                self._send(session.conn, {"t": "pong"})
            elif t == "auth":
                self._say_hello(session)   # 已经通过了，重复发就再答一次
            elif t == "mm":
                self._move(int(msg.get("dx", 0)), int(msg.get("dy", 0)))
            elif t == "p":
                self._absolute(float(msg.get("x", 0.5)),
                               float(msg.get("y", 0.5)))
            elif t == "m":
                win32.inject_mouse_button(int(msg.get("b", 0)),
                                          bool(msg.get("d")))
            elif t == "w":
                win32.inject_wheel(int(msg.get("d", 0)),
                                   bool(msg.get("h")))
            elif t == "vk":
                win32.inject_vk(int(msg.get("v", 0)), bool(msg.get("u")))
            elif t == "text":
                win32.inject_text(str(msg.get("v", "")))
            elif t == "ax":
                # 摇杆 / 按钮走这一路自己的手柄（虚拟 X360 或键盘映射），
                # 和别的手机互不干扰
                session.gamepad.axis(int(msg.get("i", 0)),
                                     float(msg.get("x", 0.0)),
                                     float(msg.get("y", 0.0)))
            elif t == "gp":
                session.gamepad.button(str(msg.get("b", "")),
                                       bool(msg.get("d")))
        except Exception as e:
            self.on_log("处理 %d 号手柄指令出错：%r" % (session.index, e))

    def _move(self, dx: int, dy: int) -> None:
        if not dx and not dy:
            return
        dx = max(-MAX_STEP, min(MAX_STEP, dx))
        dy = max(-MAX_STEP, min(MAX_STEP, dy))
        x, y, w, h = win32.get_virtual_screen()
        cx, cy = win32.get_cursor_pos()
        nx = max(x, min(x + w - 1, cx + dx))
        ny = max(y, min(y + h - 1, cy + dy))
        win32.set_cursor_pos(nx, ny)

    def _absolute(self, fx: float, fy: float) -> None:
        """手机把整个触摸区映射成屏幕：给出 0~1 的位置，光标就到那里。"""
        x, y, w, h = win32.get_virtual_screen()
        win32.set_cursor_pos(int(x + clamp01(fx) * (w - 1)),
                             int(y + clamp01(fy) * (h - 1)))
