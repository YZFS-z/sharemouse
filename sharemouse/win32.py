# -*- coding: utf-8 -*-
"""
Windows 原生 API 封装。

整个项目只依赖 Python 标准库 + ctypes，不需要 pywin32 / pynput / pyHook，
拷到任意 Windows 机器上用自带 Python 就能跑。
"""

from __future__ import annotations

import ctypes
from ctypes import POINTER, byref, wintypes

user32 = ctypes.WinDLL("user32", use_last_error=True)
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

# ---------------------------------------------------------------- 基础类型

LONG_PTR = ctypes.c_ssize_t
UINT_PTR = ctypes.c_size_t
WPARAM = UINT_PTR
LPARAM = LONG_PTR
LRESULT = LONG_PTR
ULONG_PTR = UINT_PTR

INPUT_MOUSE = 0
INPUT_KEYBOARD = 1
INPUT_HARDWARE = 2

# 鼠标事件标志
MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_XDOWN = 0x0080
MOUSEEVENTF_XUP = 0x0100
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000
MOUSEEVENTF_ABSOLUTE = 0x8000
MOUSEEVENTF_VIRTUALDESK = 0x4000

# 键盘事件标志
KEYEVENTF_EXTENDEDKEY = 0x0001
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004
KEYEVENTF_SCANCODE = 0x0008

# GetSystemMetrics 索引
SM_XVIRTUALSCREEN = 76
SM_YVIRTUALSCREEN = 77
SM_CXVIRTUALSCREEN = 78
SM_CYVIRTUALSCREEN = 79
SM_CMONITORS = 80


# ---------------------------------------------------------------- 结构体

class POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


class MSLLHOOKSTRUCT(ctypes.Structure):
    """WH_MOUSE_LL 钩子回调携带的数据"""
    _fields_ = [
        ("pt", POINT),
        ("mouseData", wintypes.DWORD),
        ("flags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class KBDLLHOOKSTRUCT(ctypes.Structure):
    """WH_KEYBOARD_LL 钩子回调携带的数据"""
    _fields_ = [
        ("vkCode", wintypes.DWORD),
        ("scanCode", wintypes.DWORD),
        ("flags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", ctypes.c_long),
        ("dy", ctypes.c_long),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD),
        ("wParamH", wintypes.WORD),
    ]


class _INPUTUNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _anonymous_ = ("u",)
    _fields_ = [("type", wintypes.DWORD), ("u", _INPUTUNION)]


# ---------------------------------------------------------------- 函数原型

user32.SendInput.argtypes = [wintypes.UINT, POINTER(INPUT), ctypes.c_int]
user32.SendInput.restype = wintypes.UINT
user32.SetCursorPos.argtypes = [ctypes.c_int, ctypes.c_int]
user32.SetCursorPos.restype = wintypes.BOOL
user32.GetCursorPos.argtypes = [POINTER(POINT)]
user32.GetCursorPos.restype = wintypes.BOOL
user32.GetSystemMetrics.argtypes = [ctypes.c_int]
user32.GetSystemMetrics.restype = ctypes.c_int
user32.ShowCursor.argtypes = [wintypes.BOOL]
user32.ShowCursor.restype = ctypes.c_int
kernel32.GetModuleHandleW.argtypes = [wintypes.LPCWSTR]
kernel32.GetModuleHandleW.restype = wintypes.HMODULE
kernel32.GetCurrentThreadId.argtypes = []
kernel32.GetCurrentThreadId.restype = wintypes.DWORD


def make_dpi_aware() -> None:
    """
    声明进程为 DPI 感知，否则在高 DPI 缩放下 GetCursorPos 拿到的是被系统
    虚拟化过的坐标，会导致跨机定位偏移。
    """
    try:
        shcore = ctypes.WinDLL("shcore", use_last_error=True)
        # PROCESS_PER_MONITOR_DPI_AWARE = 2
        shcore.SetProcessDpiAwareness(2)
        return
    except Exception:
        pass
    try:
        user32.SetProcessDPIAware()
    except Exception:
        pass


def set_app_id(app_id: str) -> None:
    """
    给进程设一个显式 AppUserModelID。

    不设的话 Windows 任务栏会按「python.exe」归类，显示的是 Python 默认
    图标；设了之后任务栏/开始菜单才认 exe 自己的图标。
    """
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(app_id)
    except Exception:
        pass


def get_virtual_screen():
    """返回整个虚拟桌面（多显示器合并后）的矩形 (x, y, w, h)，单位为逻辑像素。"""
    x = user32.GetSystemMetrics(SM_XVIRTUALSCREEN)
    y = user32.GetSystemMetrics(SM_YVIRTUALSCREEN)
    w = user32.GetSystemMetrics(SM_CXVIRTUALSCREEN)
    h = user32.GetSystemMetrics(SM_CYVIRTUALSCREEN)
    return (x, y, w, h)


def get_monitor_count() -> int:
    return user32.GetSystemMetrics(SM_CMONITORS)


def get_cursor_pos():
    p = POINT()
    user32.GetCursorPos(byref(p))
    return (p.x, p.y)


def set_cursor_pos(x: int, y: int) -> None:
    user32.SetCursorPos(int(x), int(y))


def show_cursor(show: bool) -> int:
    """
    显示 / 隐藏系统光标，返回系统级的显示计数（>= 0 表示当前可见）。

    ShowCursor 用的是一个**全局计数器**，别的程序也在用同一个计数，所以
    调用必须成对；恢复时不能只调一次，得一直加到计数转正为止。
    """
    return user32.ShowCursor(1 if show else 0)


def ensure_cursor_visible() -> None:
    """
    把系统光标恢复到"一定可见"。

    ShowCursor 只有一个**全局**计数、而且只提供"增减并返回新值"，没有只读
    的查询接口。别的程序也在动同一个计数，所以不能想当然地"补一次"了事：
    这里先减后加探出当前值，再一路加到计数非负为止。
    """
    n = show_cursor(False)     # 返回 原计数 - 1
    n = show_cursor(True)      # 抵消，返回 原计数
    for _ in range(50):
        if n >= 0:
            break
        n = show_cursor(True)


def hide_cursor() -> int:
    """
    把系统光标变成"一定隐藏"。与 ensure_cursor_visible 对称：一路往下减到
    计数转负为止。

    ShowCursor 是全局计数、会被别的程序改掉，所以"减一次"未必够 —— 这里
    一直减到确实为负（即光标隐藏）。
    """
    n = show_cursor(False)
    for _ in range(50):
        if n < 0:
            break
        n = show_cursor(False)
    return n


class _CURSORINFO(ctypes.Structure):
    _fields_ = [("cbSize", ctypes.c_int),
                ("flags", ctypes.c_int),
                ("hCursor", ctypes.c_void_p),
                ("ptScreenPos", wintypes.POINT)]


def cursor_visible() -> bool:
    """本机系统光标当前是否可见（CURSOR_SHOWING 标志）。

    用来兜底：远端模式下我们以为光标已经隐藏了，但若别的程序把全局
    ShowCursor 计数又加回正值，光标就会在屏幕上（通常钉在屏幕中央）重新
    出现。_pin_cursor 每次都拿它判断，可见就再 hide 一次。
    """
    try:
        ci = _CURSORINFO()
        ci.cbSize = ctypes.sizeof(_CURSORINFO)
        if not user32.GetCursorInfo(ctypes.byref(ci)):
            return True     # 查不到就当可见，避免误判成已隐藏而漏掉
        return bool(ci.flags & 0x1)
    except Exception:
        return True


def send_inputs(inputs) -> int:
    n = len(inputs)
    arr = (INPUT * n)(*inputs)
    return user32.SendInput(n, arr, ctypes.sizeof(INPUT))


# ---------------------------------------------------------------- 注入辅助

def _mouse_input(flags, dx=0, dy=0, data=0) -> INPUT:
    inp = INPUT()
    inp.type = INPUT_MOUSE
    inp.mi.dx = dx
    inp.mi.dy = dy
    inp.mi.mouseData = data
    inp.mi.dwFlags = flags
    inp.mi.time = 0
    inp.mi.dwExtraInfo = 0
    return inp


def inject_mouse_button(button: int, down: bool) -> None:
    """button: 0=左键 1=右键 2=中键"""
    table = {
        (0, True): MOUSEEVENTF_LEFTDOWN,
        (0, False): MOUSEEVENTF_LEFTUP,
        (1, True): MOUSEEVENTF_RIGHTDOWN,
        (1, False): MOUSEEVENTF_RIGHTUP,
        (2, True): MOUSEEVENTF_MIDDLEDOWN,
        (2, False): MOUSEEVENTF_MIDDLEUP,
    }
    flags = table.get((button, down))
    if flags is None:
        return
    send_inputs([_mouse_input(flags)])


def inject_wheel(delta: int, horizontal: bool = False) -> None:
    flags = MOUSEEVENTF_HWHEEL if horizontal else MOUSEEVENTF_WHEEL
    send_inputs([_mouse_input(flags, data=int(delta))])


def inject_key(scan_code: int, up: bool) -> None:
    """
    用扫描码注入按键。

    走扫描码而不是虚拟键码的好处：完全不受两端键盘布局差异影响，
    主控端按下的物理键位在被控端上就是同一个物理键位。
    """
    flags = KEYEVENTF_SCANCODE
    ext = (scan_code >> 16) & 0xFF
    if ext in (0xE0, 0xE1):
        flags |= KEYEVENTF_EXTENDEDKEY
    if up:
        flags |= KEYEVENTF_KEYUP
    inp = INPUT()
    inp.type = INPUT_KEYBOARD
    inp.ki.wVk = 0
    inp.ki.wScan = scan_code & 0xFF
    inp.ki.dwFlags = flags
    inp.ki.time = 0
    inp.ki.dwExtraInfo = 0
    send_inputs([inp])


def wheel_delta_from_mouse_data(mouse_data: int) -> int:
    """MSLLHOOKSTRUCT.mouseData 的高 16 位是带符号的滚轮增量。"""
    return ctypes.c_short((mouse_data >> 16) & 0xFFFF).value


# ---------------------------------------------------------------- 手机端辅助

# 这些键必须带 EXTENDEDKEY 才有效（小键盘 / 方向键 / 编辑键区那一族），
# 少了这一位会被当成小键盘上的同名数字。
_EXTENDED_VKS = frozenset({
    0x21, 0x22, 0x23, 0x24,        # PGUP PGDN END HOME
    0x25, 0x26, 0x27, 0x28,        # ← ↑ → ↓
    0x2D, 0x2E,                    # INSERT DELETE
    0x5B, 0x5C,                    # 左右 Win
    0xA3,                          # 右 Ctrl
    0xA5,                          # 右 Alt（RMenu）
    0x6F, 0x90,                    # 小键盘除号 / NumLock
})


def inject_vk(vk: int, up: bool) -> None:
    """
    按**虚拟键码**注入按键（给手机面板这类"只有逻辑键"的发送方用）。

    和 inject_key（扫描码）的区别： inject_key 关心的是物理键位，跨机手传
    键盘事件时用它；手机面板上没有物理布局，直接给 VK 更直观，也更容易
    表达 Win / Ctrl+Alt+Del 这类组合。
    """
    vk = int(vk) & 0xFF
    if not vk:
        return
    flags = KEYEVENTF_KEYUP if up else 0
    if vk in _EXTENDED_VKS:
        flags |= KEYEVENTF_EXTENDEDKEY
    inp = INPUT()
    inp.type = INPUT_KEYBOARD
    inp.ki.wVk = vk
    inp.ki.wScan = 0
    inp.ki.dwFlags = flags
    inp.ki.time = 0
    inp.ki.dwExtraInfo = 0
    send_inputs([inp])


def inject_text(text: str) -> None:
    """
    直接把一串字符"输入"进去（每个字符走 KEYEVENTF_UNICODE）。

    绕开了键盘布局：中文、符号都不用逐个找键位，也不会受当前输入法状态
    影响。代价是不经过输入法组合过程，IME 候选窗不会被触发 —— 对"手机上
    打几个字发过去"的场景反而更合适。
    """
    if not text:
        return
    for ch in text:
        # BMP 之外的字符（emoji 等）在 UTF-16 里是一对代理项，要连着发。
        for unit in _utf16_units(ch):
            for up in (False, True):
                inp = INPUT()
                inp.type = INPUT_KEYBOARD
                inp.ki.wVk = 0
                inp.ki.wScan = unit
                inp.ki.dwFlags = KEYEVENTF_UNICODE | (
                    KEYEVENTF_KEYUP if up else 0)
                inp.ki.time = 0
                inp.ki.dwExtraInfo = 0
                send_inputs([inp])


def _utf16_units(ch: str):
    cp = ord(ch)
    if cp > 0xFFFF:
        cp -= 0x10000
        return (0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF))
    return (cp,)
