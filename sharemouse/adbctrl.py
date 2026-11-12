# -*- coding: utf-8 -*-
"""
通过 adb 控制安卓手机：电脑的鼠标键盘 -> 手机。

手机上**不用装任何东西**。前提只有一条：电脑能连上 adb ——
  - USB：插线，手机上点一次「允许 USB 调试」；或
  - 无线（Android 11+）：手机 开发者选项 -> 无线调试，先「配对」再「连接」，
    两步都要填手机上显示的 IP:端口（配对还要配对码）。

实现就是封装 adb 命令行：
  截图  adb exec-out screencap -p          （PNG 原始字节）
  点击  adb shell input tap X Y
  滑动  adb shell input swipe X1 Y1 X2 Y2 毫秒
  按键  adb shell input keyevent KEYCODE_*
  文字  adb shell input text ...（只认 ASCII；中文请在手机输入法上打）

adb.exe 的查找顺序：显式指定 -> PATH -> Android Studio 默认 SDK 位置。
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess

# 常见安装位置（找不到 PATH 里的 adb 时按序找）
_ADB_CANDIDATES = (
    os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"),
    os.path.expandvars(r"%ANDROID_HOME%\platform-tools\adb.exe"),
    os.path.expandvars(r"%ANDROID_SDK_ROOT%\platform-tools\adb.exe"),
    r"C:\platform-tools\adb.exe",
    r"D:\platform-tools\adb.exe",
)

# 控制板上要显示的按键：界面文字 -> keyevent 键名
KEYS = (
    ("← 返回", "KEYCODE_BACK"),
    ("◎ 主页", "KEYCODE_HOME"),
    ("▤ 多任务", "KEYCODE_APP_SWITCH"),
    ("通知栏", "KEYCODE_NOTIFICATIONS"),
    ("音量+", "KEYCODE_VOLUME_UP"),
    ("音量−", "KEYCODE_VOLUME_DOWN"),
    ("电源", "KEYCODE_POWER"),
)


def find_adb() -> str:
    """找到可用的 adb.exe，找不到返回空串。"""
    p = shutil.which("adb")
    if p:
        return p
    for c in _ADB_CANDIDATES:
        if os.path.isfile(c):
            return c
    return ""


def _quiet_startup():
    """
    Windows 下跑 adb 时的窗口参数。

    adb 是控制台程序，从图形界面（打包时 --windowed）里起它会闪一个黑框，
    截屏这种高频操作会让任务栏反复抖 —— CREATE_NO_WINDOW 直接不建控制台。
    """
    if os.name != "nt":
        return {}
    try:
        si = subprocess.STARTUPINFO()
        si.dwFlags |= subprocess.STARTF_USESHOWWINDOW
        si.wShowWindow = 0
        return {"startupinfo": si,
                "creationflags": subprocess.CREATE_NO_WINDOW}
    except Exception:
        return {}


class AdbError(Exception):
    pass


class Adb:
    """
    一台（或即将连接的）安卓设备。

    serial 为 None 表示「就一台设备，不用挑」；插了多台时必须指明。
    所有方法都可能抛 AdbError（命令失败/超时/没有设备）。
    """

    def __init__(self, adb_path: str = "", serial: str = ""):
        if adb_path:
            if not os.path.isfile(adb_path):
                raise AdbError("指定的 adb 不存在：%s" % adb_path)
            self.adb = adb_path
        else:
            self.adb = find_adb()
            if not self.adb:
                raise AdbError(
                    "找不到 adb.exe。装一下 Android platform-tools"
                    "（或把 adb.exe 所在目录加进 PATH），"
                    "也可以在下面的输入框里手动指路径。")
        self.serial = serial or ""

    # ------------------------------------------------------------ 底层

    def _base(self):
        cmd = [self.adb]
        if self.serial:
            cmd += ["-s", self.serial]
        return cmd

    def run(self, *args, timeout: float = 15,
            binary: bool = False) -> subprocess.CompletedProcess:
        """跑一条 adb 命令。binary=True 时拿原始字节（截图用）。"""
        try:
            r = subprocess.run(
                self._base() + list(args),
                capture_output=True, timeout=timeout, **_quiet_startup())
        except subprocess.TimeoutExpired:
            raise AdbError("adb 命令超时：%s" % (args,)) from None
        except OSError as e:
            raise AdbError("没法启动 adb：%r" % (e,)) from None
        if r.returncode != 0:
            msg = (r.stderr or r.stdout)
            if isinstance(msg, bytes):
                msg = msg.decode("utf-8", "replace")
            raise AdbError("adb %s 失败：%s" % (" ".join(args), msg.strip()))
        return r

    # ------------------------------------------------------------ 设备

    def devices(self) -> list:
        """列出设备 [(serial, state)]。state: device / offline / unauthorized。"""
        r = self.run("devices", timeout=10)
        out = r.stdout.decode("utf-8", "replace") if isinstance(
            r.stdout, bytes) else r.stdout
        out = out.splitlines()
        rows = []
        for line in out[1:]:
            line = line.strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) >= 2:
                rows.append((parts[0], parts[1]))
        return rows

    def require_device(self) -> None:
        ds = [s for s, st in self.devices() if st == "device"]
        if not ds:
            raise AdbError("还没有已授权的设备。插 USB 线授权，或用无线调试连接。")
        if not self.serial:
            self.serial = ds[0]

    def connect(self, addr: str) -> str:
        """无线调试第二步：adb connect IP:PORT。返回 adb 的说明文字。"""
        r = self.run("connect", addr, timeout=15)
        out = r.stdout.decode("utf-8", "replace").strip() if isinstance(
            r.stdout, bytes) else str(r.stdout).strip()
        if "connected" not in out.lower() and "already" not in out.lower():
            raise AdbError(out or "连接失败")
        return out

    def pair(self, addr: str, code: str) -> str:
        """无线调试第一步：adb pair IP:PORT 配对码。"""
        # 配对端口和连接端口不一样，别搞混（手机上各自都有显示）
        r = subprocess.run([self.adb, "pair", addr, code],
                           capture_output=True, timeout=20, input=None,
                           **_quiet_startup())
        out = ((r.stderr or r.stdout) or b"").decode("utf-8", "replace").strip()
        if r.returncode != 0 or "success" not in out.lower():
            raise AdbError(out or "配对失败：检查 IP:端口 和 6 位配对码")
        return out

    def model(self) -> str:
        try:
            r = self.run("shell", "getprop", "ro.product.model", timeout=10)
            out = r.stdout if isinstance(r.stdout, str) else \
                r.stdout.decode("utf-8", "replace")
            return out.strip() or "Android"
        except AdbError:
            return "Android"

    # ------------------------------------------------------------ 屏幕

    def screen_size(self) -> tuple:
        """屏幕分辨率 (宽, 高)。Override 存在时优先（它才是实际渲染尺寸）。"""
        r = self.run("shell", "wm", "size", timeout=10)
        out = r.stdout if isinstance(r.stdout, str) else \
            r.stdout.decode("utf-8", "replace")
        m = re.search(r"Override size:\s*(\d+)x(\d+)", out) or \
            re.search(r"Physical size:\s*(\d+)x(\d+)", out)
        if not m:
            raise AdbError("读不到屏幕分辨率：%r" % out.strip())
        return int(m.group(1)), int(m.group(2))

    def screencap(self, timeout: float = 20) -> bytes:
        """截屏，返回 PNG 字节。"""
        r = self.run("exec-out", "screencap", "-p",
                     timeout=timeout, binary=True)
        data = r.stdout
        if not data.startswith(b"\x89PNG"):
            # 老系统 exec-out 不可用时退化到文件中转
            r = self.run("shell", "screencap", "-p", "/sdcard/__sm.png",
                         timeout=timeout)
            r = self.run("exec-out", "cat", "/sdcard/__sm.png",
                         timeout=timeout, binary=True)
            data = r.stdout
            try:
                self.run("shell", "rm", "/sdcard/__sm.png", timeout=10)
            except AdbError:
                pass
        if not data.startswith(b"\x89PNG"):
            raise AdbError("截屏失败：拿到 %d 字节，不是 PNG" % len(data))
        return data

    # ------------------------------------------------------------ 操作

    def tap(self, x: int, y: int) -> None:
        self.run("shell", "input", "tap", str(int(x)), str(int(y)),
                 timeout=15)

    def swipe(self, x1, y1, x2, y2, ms: int = 300) -> None:
        self.run("shell", "input", "swipe",
                 str(int(x1)), str(int(y1)),
                 str(int(x2)), str(int(y2)), str(int(ms)), timeout=30)

    def key(self, keycode: str) -> None:
        """keycode 用 KEYCODE_BACK 这类名字或数字都行。"""
        self.run("shell", "input", "keyevent", str(keycode), timeout=15)

    def text(self, s: str) -> None:
        """
        发文字。input text 只认 ASCII：空格用 %s 转义；中文发不了，
        让手机切到它自己的输入法打（界面上要提示）。
        """
        try:
            s.encode("ascii")
        except UnicodeEncodeError:
            raise AdbError(
                "adb 的 input 命令打不了中文。请直接在手机上用输入法打字。"
            ) from None
        s = s.replace(" ", "%s").replace("\n", "\\n")
        self.run("shell", "input", "text", s, timeout=15)
