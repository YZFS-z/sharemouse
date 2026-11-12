# -*- coding: utf-8 -*-
"""
底层键鼠钩子。

使用 WH_MOUSE_LL / WH_KEYBOARD_LL 两个低级钩子在一个独立线程里抓取事件。
回调返回 True 表示放行（交给系统继续处理），返回 False 表示拦截（系统收不到）。

这是"跨屏"能成立的关键：主控端进入远端模式后必须把本地事件全部拦掉，
否则本机也会跟着一起响应点击和按键。
"""

from __future__ import annotations

import ctypes
import threading
import time
import traceback
from ctypes import POINTER, byref, wintypes

from . import win32
from .win32 import (
    KBDLLHOOKSTRUCT,
    MSLLHOOKSTRUCT,
    kernel32,
    user32,
)

WH_MOUSE_LL = 14
WH_KEYBOARD_LL = 13

WM_MOUSEMOVE = 0x0200
WM_LBUTTONDOWN = 0x0201
WM_LBUTTONUP = 0x0202
WM_RBUTTONDOWN = 0x0204
WM_RBUTTONUP = 0x0205
WM_MBUTTONDOWN = 0x0207
WM_MBUTTONUP = 0x0208
WM_MOUSEWHEEL = 0x020A
WM_MOUSEHWHEEL = 0x020E
WM_XBUTTONDOWN = 0x020B
WM_XBUTTONUP = 0x020C

WM_KEYDOWN = 0x0100
WM_KEYUP = 0x0101
WM_SYSKEYDOWN = 0x0104
WM_SYSKEYUP = 0x0105

WM_QUIT = 0x0012

# 事件注入标志：我们自己 SetCursorPos / SendInput 产生的事件要忽略，避免自激循环
LLMHF_INJECTED = 0x0001
LLMHF_LOWER_IL_INJECTED = 0x0002
LLKHF_INJECTED = 0x0010
LLKHF_UP = 0x0080

HOOKPROC = ctypes.WINFUNCTYPE(
    win32.LRESULT, ctypes.c_int, win32.WPARAM, win32.LPARAM)

user32.SetWindowsHookExW.argtypes = [
    ctypes.c_int, HOOKPROC, wintypes.HMODULE, wintypes.DWORD]
user32.SetWindowsHookExW.restype = wintypes.HHOOK
user32.UnhookWindowsHookEx.argtypes = [wintypes.HHOOK]
user32.UnhookWindowsHookEx.restype = wintypes.BOOL
user32.CallNextHookEx.argtypes = [
    wintypes.HHOOK, ctypes.c_int, win32.WPARAM, win32.LPARAM]
user32.CallNextHookEx.restype = win32.LRESULT
user32.PostThreadMessageW.argtypes = [
    wintypes.DWORD, wintypes.UINT, win32.WPARAM, win32.LPARAM]
user32.PostThreadMessageW.restype = wintypes.BOOL
user32.GetMessageW.argtypes = [
    POINTER(wintypes.MSG), wintypes.HWND, wintypes.UINT, wintypes.UINT]
user32.GetMessageW.restype = wintypes.BOOL
user32.TranslateMessage.argtypes = [POINTER(wintypes.MSG)]
user32.DispatchMessageW.argtypes = [POINTER(wintypes.MSG)]


class InputHook(threading.Thread):
    """
    on_mouse(event) -> bool
    on_key(event)   -> bool

    mouse event: dict(msg, x, y, data, flags, injected)
    key   event: dict(msg, vk, scan, flags, up, injected)
    """

    def __init__(self, on_mouse, on_key):
        super().__init__(daemon=True, name="ShareMouse-InputHook")
        self._on_mouse = on_mouse
        self._on_key = on_key
        self._tid = None
        self._tid_ready = threading.Event()
        self._hmod = None
        self._hhook_mouse = None
        self._hhook_key = None
        # 必须长期持有这两个回调对象，否则会被 GC 掉导致钩子崩溃
        self._mouse_proc = HOOKPROC(self._mouse_callback)
        self._key_proc = HOOKPROC(self._key_callback)
        self._running = True
        self.error = None
        # 是否忽略"由软件注入"的事件。正常必须为 True，否则自己注入的事件会造成自激循环；
        # 仅在做自动化测试时可以关掉。
        self.ignore_injected = True

    # ------------------------------------------------------------ 回调

    def _mouse_callback(self, code, wparam, lparam):
        if code < 0 or not self._running:
            return self._next(self._hhook_mouse, code, wparam, lparam)
        try:
            st = ctypes.cast(
                ctypes.c_void_p(lparam), POINTER(MSLLHOOKSTRUCT)).contents
            injected = bool(st.flags & (LLMHF_INJECTED |
                                        LLMHF_LOWER_IL_INJECTED))
            event = {
                "msg": int(wparam),
                "x": st.pt.x,
                "y": st.pt.y,
                "data": st.mouseData,
                "flags": st.flags,
                "injected": injected,
            }
            if injected and self.ignore_injected:
                return self._next(self._hhook_mouse, code, wparam, lparam)
            if self._on_mouse(event):
                return self._next(self._hhook_mouse, code, wparam, lparam)
            return 1
        except Exception:
            self.error = traceback.format_exc()
            return self._next(self._hhook_mouse, code, wparam, lparam)

    def _key_callback(self, code, wparam, lparam):
        if code < 0 or not self._running:
            return self._next(self._hhook_key, code, wparam, lparam)
        try:
            st = ctypes.cast(
                ctypes.c_void_p(lparam), POINTER(KBDLLHOOKSTRUCT)).contents
            msg = int(wparam)
            up = msg in (WM_KEYUP, WM_SYSKEYUP)
            event = {
                "msg": msg,
                "vk": st.vkCode,
                "scan": st.scanCode,
                "flags": st.flags,
                "up": up,
                "injected": bool(st.flags & LLKHF_INJECTED),
            }
            if event["injected"] and self.ignore_injected:
                return self._next(self._hhook_key, code, wparam, lparam)
            if self._on_key(event):
                return self._next(self._hhook_key, code, wparam, lparam)
            return 1
        except Exception:
            self.error = traceback.format_exc()
            return self._next(self._hhook_key, code, wparam, lparam)

    def _next(self, hhook, code, wparam, lparam):
        return user32.CallNextHookEx(hhook, code, wparam, lparam)

    # ------------------------------------------------------------ 线程

    def run(self):
        try:
            self._hmod = kernel32.GetModuleHandleW(None)
            self._tid = kernel32.GetCurrentThreadId()
            self._tid_ready.set()

            self._hhook_mouse = user32.SetWindowsHookExW(
                WH_MOUSE_LL, self._mouse_proc, self._hmod, 0)
            self._hhook_key = user32.SetWindowsHookExW(
                WH_KEYBOARD_LL, self._key_proc, self._hmod, 0)
            if not self._hhook_mouse or not self._hhook_key:
                self.error = "安装低级钩子失败（SetWindowsHookEx 返回空）"
                return

            msg = wintypes.MSG()
            while self._running:
                ret = user32.GetMessageW(byref(msg), None, 0, 0)
                if ret <= 0:
                    break
                user32.TranslateMessage(byref(msg))
                user32.DispatchMessageW(byref(msg))
        except Exception:
            self.error = traceback.format_exc()
        finally:
            if self._hhook_mouse:
                user32.UnhookWindowsHookEx(self._hhook_mouse)
            if self._hhook_key:
                user32.UnhookWindowsHookEx(self._hhook_key)
            self._hhook_mouse = None
            self._hhook_key = None

    def stop(self, timeout: float = 3.0):
        self._running = False
        if not self.is_alive():
            return
        self._tid_ready.wait(timeout)
        if self._tid:
            # 线程的 message queue 可能还没建好，失败就重试几次
            for _ in range(30):
                if user32.PostThreadMessageW(self._tid, WM_QUIT, 0, 0):
                    break
                time.sleep(0.05)
        self.join(timeout)
