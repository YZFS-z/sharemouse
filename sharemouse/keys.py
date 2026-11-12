# -*- coding: utf-8 -*-
"""虚拟键码与热键字符串解析。"""

from __future__ import annotations

# 修饰键名 -> 该修饰键可能出现的虚拟键码（区分左右）
MODIFIER_VKS = {
    "ctrl": (0x11, 0xA2, 0xA3),      # VK_CONTROL / VK_LCONTROL / VK_RCONTROL
    "alt": (0x12, 0xA4, 0xA5),       # VK_MENU    / VK_LMENU    / VK_RMENU
    "shift": (0x10, 0xA0, 0xA1),     # VK_SHIFT   / VK_LSHIFT   / VK_RSHIFT
    "win": (0x5B, 0x5C),             # VK_LWIN    / VK_RWIN
}

SPECIAL_KEYS = {
    "space": 0x20, "enter": 0x0D, "return": 0x0D, "tab": 0x09,
    "esc": 0x1B, "escape": 0x1B, "backspace": 0x08, "delete": 0x2E,
    "insert": 0x2D, "home": 0x24, "end": 0x23, "pageup": 0x21, "pagedown": 0x22,
    "up": 0x26, "down": 0x28, "left": 0x25, "right": 0x27,
    "scrolllock": 0x91, "scroll": 0x91, "pause": 0x13, "numlock": 0x90,
    "capslock": 0x14, "printscreen": 0x2C, "apps": 0x5D, "sleep": 0x5F,
}

# F1 - F24
for _i in range(1, 25):
    SPECIAL_KEYS["f%d" % _i] = 0x6F + _i


def key_name_to_vk(name: str) -> int:
    """把按键名（如 'a'、'f5'、'esc'）转成虚拟键码，失败返回 0。"""
    name = name.strip().lower()
    if not name:
        return 0
    if name in SPECIAL_KEYS:
        return SPECIAL_KEYS[name]
    if len(name) == 1:
        ch = name
        if "a" <= ch <= "z":
            return ord(ch.upper())
        if "0" <= ch <= "9":
            return ord(ch)
        if ch in "-=[]\\;',./`":
            # 主键盘上的符号键，用 VkKeyScan 的简化映射
            import ctypes
            from ctypes import wintypes
            user32 = ctypes.WinDLL("user32", use_last_error=True)
            res = user32.VkKeyScanW(ctypes.c_wchar(ch))
            if res != -1:
                return res & 0xFF
    return 0


def modifier_of(vk: int):
    """返回该虚拟键码所属的修饰键名，不是修饰键则返回 None。"""
    for name, vks in MODIFIER_VKS.items():
        if vk in vks:
            return name
    return None


def parse_hotkey(text: str):
    """
    解析热键字符串，如 'ctrl+alt+s'。

    返回 (修饰键集合, 触发键虚拟键码)；解析失败返回 (set(), 0)。
    """
    parts = [p.strip().lower() for p in text.split("+") if p.strip()]
    if not parts:
        return set(), 0
    mods = set()
    trigger = 0
    for p in parts:
        if p in MODIFIER_VKS:
            mods.add(p)
        else:
            vk = key_name_to_vk(p)
            if vk:
                trigger = vk
    return mods, trigger


def hotkey_is_valid(text: str) -> bool:
    mods, trigger = parse_hotkey(text)
    return bool(trigger)
