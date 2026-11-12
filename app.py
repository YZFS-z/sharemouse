# -*- coding: utf-8 -*-
"""
ShareMouse 图形界面入口。

用法：
    python app.py

键鼠共享：双向互通，两台机器的鼠标键盘都能顺着屏幕边缘游走到对方
机器上使用。没有单向主控端 / 被控端，也不带任何附加功能。
"""

from __future__ import annotations

import json
import os
import sys
import socket
import threading
import tkinter as tk
import traceback
from tkinter import messagebox, ttk

if getattr(sys, "frozen", False):
    # PyInstaller 打包后：配置必须落在 exe 旁边，而不是临时解压目录里
    BASE_DIR = os.path.dirname(sys.executable)
else:
    BASE_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, BASE_DIR)

from sharemouse import win32  # noqa: E402
from sharemouse.keys import hotkey_is_valid  # noqa: E402
from sharemouse.protocol import (  # noqa: E402
    DEFAULT_PORT, local_ipv4, port_conflict,
)

from sharemouse import discovery  # noqa: E402
from sharemouse import adbctrl  # noqa: E402
from sharemouse.adbctrl import Adb, AdbError  # noqa: E402
from sharemouse.bidir import ShareLink  # noqa: E402
from sharemouse.pad import DEFAULT_PAD_PORT, PadServer  # noqa: E402
from sharemouse.webpad import (  # noqa: E402
    DEFAULT_WEBPAD_PORT, WebPadServer,
)

CONFIG_PATH = os.path.join(BASE_DIR, "config.json")
ICON_REL = os.path.join("assets", "sharemouse.ico")


def resource_path(rel: str) -> str:
    """资源文件路径：打包后在 _MEIPASS 解压目录里，源码运行时在项目根。"""
    p = os.path.join(getattr(sys, "_MEIPASS", BASE_DIR), rel)
    return p if os.path.exists(p) else os.path.join(BASE_DIR, rel)


def apply_icon(widget) -> None:
    """给窗口挂上鼠标图标；失败就保持系统默认，不值得为它报错。"""
    try:
        widget.iconbitmap(resource_path(ICON_REL))
    except Exception:
        pass


# ----------------------------------------------------------------- 统一主题（Design Tokens）
# 三端统一基线：网页端「深色蓝紫霓虹」风。详见 DESIGN_TOKENS.md
# 任何新增 UI 都从这里取色，禁止再硬编码品牌色。
THEME = {
    "bg":      "#080b14",   # 窗口/页面最底
    "bg2":     "#0d1324",   # 次级背景（输入框/凹陷面板）
    "panel":   "#121a30",   # 卡片/浮层
    "panel2":  "#18223d",   # 卡片内分区/悬浮态
    "line":    "#243155",   # 边框/分割线
    "text":    "#eaf0ff",   # 主文本
    "muted":   "#8b9ac0",   # 次要文本
    "dim":     "#5d6c92",   # 弱化文本
    "accent":  "#5b8cff",   # 主色 亮蓝
    "accent2": "#7c5cff",   # 辅助色 紫
    "ok":      "#3ddc97",
    "warn":    "#ffd166",
    "bad":     "#ff5470",
    "font":    "Microsoft YaHei UI",
    "mono":    "Consolas",
}


def apply_dark_theme(root: tk.Tk) -> None:
    """把整个 tkinter 进程改成深色蓝紫霓虹主题（ttk 用 clam 引擎重配）。"""
    s = THEME
    try:
        # tk 原生控件（Canvas/Listbox/Text/Frame）的默认调色板
        root.tk_setPalette(
            background=s["bg"], foreground=s["text"],
            activeBackground=s["panel2"], activeForeground=s["text"],
            selectColor=s["panel2"], selectBackground=s["accent"],
            selectForeground="#ffffff",
        )
    except Exception:
        pass
    try:
        style = ttk.Style()
        style.theme_use("clam")
        style.configure(".", background=s["bg"], foreground=s["text"],
                        bordercolor=s["line"], darkcolor=s["bg"],
                        lightcolor=s["bg"], fieldbackground=s["bg2"],
                        troughcolor=s["bg2"], font=(s["font"], 10))
        style.configure("TFrame", background=s["bg"])
        style.configure("TLabel", background=s["bg"], foreground=s["text"])
        style.configure("TButton", background=s["panel"], foreground=s["text"],
                        bordercolor=s["line"], relief="flat", padding=(12, 6))
        style.map("TButton",
                  background=[("active", s["panel2"]), ("pressed", s["accent"])],
                  foreground=[("pressed", "#ffffff")])
        style.configure("TEntry", fieldbackground=s["bg2"], foreground=s["text"],
                        bordercolor=s["line"], insertcolor=s["text"], padding=6)
        style.configure("TCombobox", fieldbackground=s["bg2"], foreground=s["text"],
                        bordercolor=s["line"], arrowcolor=s["text"], padding=6)
        style.configure("TCheckbutton", background=s["bg"], foreground=s["text"],
                        indicatorcolor=s["bg2"], indicatorbackground=s["bg2"])
        style.map("TCheckbutton", background=[("active", s["bg"])],
                  indicatorcolor=[("selected", s["accent"])])
        style.configure("TRadiobutton", background=s["bg"], foreground=s["text"])
        style.map("TRadiobutton", background=[("active", s["bg"])])
        style.configure("TLabelframe", background=s["bg"],
                        foreground=s["muted"], bordercolor=s["line"])
        style.configure("TLabelframe.Label", background=s["bg"],
                        foreground=s["muted"])
        style.configure("TNotebook", background=s["bg"], bordercolor=s["line"])
        style.configure("TNotebook.Tab", background=s["panel"], foreground=s["muted"],
                        padding=(14, 7))
        style.map("TNotebook.Tab",
                  background=[("selected", s["panel2"])],
                  foreground=[("selected", s["text"])])
        style.configure("Vertical.TScrollbar", background=s["panel"],
                        troughcolor=s["bg2"], bordercolor=s["line"],
                        arrowcolor=s["text"])
        style.configure("Horizontal.TScrollbar", background=s["panel"],
                        troughcolor=s["bg2"], bordercolor=s["line"],
                        arrowcolor=s["text"])
        # 主操作按钮（连接/开始/确认）
        style.configure("Accent.TButton", background=s["accent"], foreground="#ffffff",
                        bordercolor=s["accent"], relief="flat", padding=(12, 6))
        style.map("Accent.TButton",
                  background=[("active", s["accent2"]), ("pressed", s["accent2"])])
        # 危险按钮（断开/停止）
        style.configure("Danger.TButton", background=s["bad"], foreground="#ffffff",
                        bordercolor=s["bad"], relief="flat", padding=(12, 6))
        style.map("Danger.TButton", background=[("active", "#c43d56"),
                                                ("pressed", "#c43d56")])
    except Exception:
        pass

SIDE_ORDER = ("right", "left", "bottom", "top")
# 双向互通下方位按钮的读法主语是"我"
SIDE_MINE = {"left": "我的左边", "right": "我的右边",
             "top": "我的上边", "bottom": "我的下边"}


def safe_traceback() -> None:
    """-w 无控制台模式下 sys.stderr 可能是 None，直接 print_exc 会二次抛错。"""
    try:
        import traceback
        if sys.stderr is not None:
            traceback.print_exc()
    except Exception:
        pass


class ScanDialog:
    """局域网扫描窗口。

    策略：**先 UDP 广播找信标，没找到再退回 TCP 端口扫描**。
    因为主控端 accept 循环是「新连接顶掉旧连接」，纯 TCP 扫描会把对方正在
    进行的共享打断，所以只在信标没应答时才用它，并明确提示风险。
    """

    def __init__(self, root, ports, prefer_port, on_pick, log=None,
                 self_ids=None, exclude_ips=None):
        self.root = root
        self.ports = sorted(set(int(p) for p in ports))
        self.prefer_port = int(prefer_port)
        self.on_pick = on_pick
        self.log = log or (lambda *a: None)
        # 本机自己的信标 id 与 IP：扫描结果里要把自己剔掉。
        # 选到自己 = 本机 client 连本机 server，鼠标一推过去就被自己弹回来。
        self.self_ids = set(self_ids or ())
        self.exclude_ips = set(exclude_ips) if exclude_ips else \
            discovery.local_ips()
        self._cancel = threading.Event()
        self._busy = False
        self._deep = False
        self._deep_hint = False
        self._map: dict = {}

        pad = {"padx": 8, "pady": 4}
        self.win = tk.Toplevel(root)
        apply_icon(self.win)
        self.win.title("扫描局域网")
        self.win.geometry("580x430")
        self.win.transient(root)

        subs = discovery.local_subnets()
        txt = "  ".join(s["cidr"] for s in subs) if subs else "未检测到局域网网卡"
        ttk.Label(self.win, text="本机网段：" + txt,
                  foreground="#8b9ac0").pack(anchor="w", **pad)

        self.tip = tk.StringVar(
            value="点「开始扫描」查找局域网内已打开 ShareMouse 的电脑"
                  "（对方不用先点启动）。")
        ttk.Label(self.win, textvariable=self.tip, foreground="#5b8cff",
                  wraplength=556, justify="left").pack(anchor="w", **pad)

        bar = ttk.Frame(self.win)
        bar.pack(fill="x", **pad)
        self.btn = ttk.Button(
            bar, text="开始扫描",
            command=lambda: self.toggle(deep=self._deep_hint))
        self.btn.pack(side="left")
        self.prog = tk.StringVar(value="")
        ttk.Label(bar, textvariable=self.prog).pack(side="left", padx=10)

        self.list = tk.Listbox(self.win, font=("Consolas", 9))
        self.list.pack(fill="both", expand=True, **pad)
        sb = ttk.Scrollbar(self.list, command=self.list.yview)
        sb.pack(side="right", fill="y")
        self.list.configure(yscrollcommand=sb.set)
        self.list.bind("<Double-Button-1>", lambda e: self.pick())

        bar2 = ttk.Frame(self.win)
        bar2.pack(fill="x", **pad)
        ttk.Button(bar2, text="使用选中的地址",
                   command=self.pick).pack(side="left")
        ttk.Button(bar2, text="关闭", command=self.close).pack(side="right")
        self.win.protocol("WM_DELETE_WINDOW", self.close)

    # ---------------------------------------------------------------- 控制

    def toggle(self, deep=False):
        if self._busy:
            self._cancel.set()
            self.btn.configure(state="disabled")
            self.tip.set("正在停止…")
            return
        self._cancel.clear()
        self._busy = True
        self._deep = bool(deep)
        self._map = {}
        self.btn.configure(text="停止")
        self.list.delete(0, "end")
        self.prog.set("")
        threading.Thread(target=self._run, daemon=True,
                         name="Scan").start()

    def _run(self):
        # 第一段：UDP 广播。找到就收工，绝不多跑有风险的 TCP 扫描。
        if not self._deep:
            self._say("正在用 UDP 广播查找（约 1 秒）…")
            try:
                self._merge(discovery.udp_discover(
                    self.ports, timeout=1.2,
                    self_ids=self.self_ids, exclude_ips=self.exclude_ips))
            except Exception as e:
                self._say("UDP 查找出错：%r" % (e,))
            self._refresh()
            if self._map:
                return self._finish(deep_hint=True)
            if self._cancel.is_set():
                return self._finish()

        # 第二段：TCP 端口扫描兜底（会真正连上对方端口）。
        self._say("改用 TCP 端口扫描。注意：这会真正连上对方端口，"
                  "若对方正在共享可能会被顶掉。")

        def prog(done, total, n):
            self.root.after(0, lambda: self.prog.set(
                "已扫 %d/%d 个地址，发现 %d 台" % (done, total, n)))

        try:
            self._merge(discovery.scan_lan(
                self.ports, progress=prog, cancel=self._cancel,
                exclude_ips=self.exclude_ips))
        except Exception as e:
            self._say("TCP 扫描出错：%r" % (e,))
        self._refresh()
        self._finish()

    def _finish(self, deep_hint=False):
        def do():
            self._busy = False
            self._deep_hint = bool(deep_hint)
            n = len(self._map)
            if deep_hint:
                self.btn.configure(text="深度扫描", state="normal")
                self.tip.set(
                    "找到 %d 台。双击或点「使用选中的地址」填入。"
                    "若还有设备没列出，点「深度扫描」用端口扫描再找一遍"
                    "（可能打断对方正在进行的共享）。" % n)
            else:
                self.btn.configure(text="重新扫描", state="normal")
                if n:
                    self.tip.set("找到 %d 台。双击列表或点「使用选中的地址」填入。"
                                 % n)
                else:
                    self.tip.set("没有找到。确认对方已打开 ShareMouse 并勾选了"
                                 "「允许被局域网发现」，且防火墙放行了端口。")
            self.prog.set("")
        self.root.after(0, do)

    def _say(self, text):
        self.root.after(0, lambda: self.tip.set(text))

    def _merge(self, entries):
        for e in entries or []:
            host = (e.get("hostname") or "").strip()
            # 同一台机器可能通过多张网卡被扫到多次：UDP 阶段和 TCP 阶段
            # 各自记一条，靠主机名归并成一条。
            cur = None
            if host:
                for v in self._map.values():
                    if (v.get("hostname") or "").strip() == host:
                        cur = v
                        break
            if cur is None:
                cur = self._map.get(e["ip"])
            if cur is None:
                self._map[e["ip"]] = {"ip": e["ip"],
                                      "alt_ips": list(e.get("alt_ips") or []),
                                      "hostname": host,
                                      "services": list(e["services"])}
                continue

            for alt in [e["ip"]] + list(e.get("alt_ips") or []):
                if alt != cur["ip"] and alt not in cur["alt_ips"]:
                    cur["alt_ips"].append(alt)
            if not cur["hostname"] and host:
                cur["hostname"] = host
            have = {s["port"] for s in cur["services"]}
            for s in e["services"]:
                if s["port"] not in have:
                    cur["services"].append(s)
            cur["services"].sort(key=lambda x: x["port"])

    def _refresh(self):
        rows = [discovery.describe(self._map[k])
                for k in sorted(self._map,
                                key=lambda i: [int(x) for x in i.split(".")])]

        def do():
            self.list.delete(0, "end")
            for r in rows:
                self.list.insert("end", r)
        self.root.after(0, do)

    # ---------------------------------------------------------------- 选用

    def _selected(self):
        sel = self.list.curselection()
        if not sel:
            return None
        rows = sorted(self._map, key=lambda i: [int(x) for x in i.split(".")])
        idx = sel[0]
        return self._map[rows[idx]] if idx < len(rows) else None

    def pick(self):
        e = self._selected()
        if e is None:
            messagebox.showinfo("提示", "先在列表里选中一台")
            return
        port = self.prefer_port
        for s in e["services"]:
            if s["port"] == self.prefer_port:
                port = s["port"]
                break
        else:
            if e["services"]:
                port = e["services"][0]["port"]
        self.on_pick(e["ip"], port)
        extra = "（%s）" % e["hostname"] if e["hostname"] else ""
        if e.get("alt_ips"):
            extra += " 该机其它地址：" + "、".join(e["alt_ips"])
        self.log("已选择 %s:%d%s" % (e["ip"], port, extra))
        self.close()

    def close(self):
        self._cancel.set()
        try:
            self.win.destroy()
        except tk.TclError:
            pass


class DiagDialog:
    """
    连通性自检：把"到底卡在哪一步"一次说清楚。

    双向互通和上一代的单向模式有个关键区别：**两台机器都要监听**，所以两台
    机器都得放行入站端口。只在一台上跑过 放行防火墙.bat 的话，就会出现
    "我能控制对方、对方却控制不了我"。这个窗口就是用来把这类问题一句话挑明的。
    """

    def __init__(self, root, title, host_var, port_var,
                 running=None, log=None):
        self.root = root
        self.host_var = host_var
        self.port_var = port_var
        self.running = running or (lambda: False)
        self.log = log or (lambda *a: None)
        self._busy = False

        pad = {"padx": 8, "pady": 4}
        self.win = tk.Toplevel(root)
        apply_icon(self.win)
        self.win.title(title)
        self.win.geometry("620x460")
        self.win.transient(root)

        ttk.Label(self.win,
                  text="提示：双向互通下**两台机器都要放行端口**，"
                       "只放行一台会出现单向能通、另一向不通。",
                  foreground="#ffd166", wraplength=596,
                  justify="left").pack(anchor="w", **pad)

        bar = ttk.Frame(self.win)
        bar.pack(fill="x", **pad)
        self.btn = ttk.Button(bar, text="开始自检",
                              command=lambda: self.toggle())
        self.btn.pack(side="left")
        ttk.Button(bar, text="关闭",
                   command=self.close).pack(side="right")

        self.text = tk.Text(self.win, wrap="word", font=("Consolas", 9))
        self.text.pack(fill="both", expand=True, **pad)
        self.text.configure(state="disabled")
        self.win.protocol("WM_DELETE_WINDOW", self.close)

    # ---------------------------------------------------------------- 控制

    def _say(self, line=""):
        def do():
            self.text.configure(state="normal")
            self.text.insert("end", line + "\n")
            self.text.see("end")
            self.text.configure(state="disabled")
        self.root.after(0, do)

    def toggle(self):
        if self._busy:
            return

        def clear():
            self.text.configure(state="normal")
            self.text.delete("1.0", "end")
            self.text.configure(state="disabled")

        clear()
        self._busy = True
        self.btn.configure(state="disabled")
        threading.Thread(target=self._run, daemon=True,
                         name="Diag").start()

    def close(self):
        try:
            self.win.destroy()
        except tk.TclError:
            pass

    # ---------------------------------------------------------------- 检测

    @staticmethod
    def _tcp_probe(host: str, port: int, timeout: float = 2.0):
        """返回 (ok, 失败原因)。连不上要区分"被拒"和"没响应"。"""
        try:
            s = socket.create_connection((host, port), timeout=timeout)
        except TimeoutError:
            return False, "超时（多半是防火墙把包丢了）"
        except OSError as e:
            return False, "无法连接（%s）" % (e.strerror or e)
        try:
            s.close()
        except OSError:
            pass
        return True, ""

    @staticmethod
    def _same_process_count():
        """
        本机上正在跑的同名进程数量。

        只在打包后的 exe 里数（源码模式进程名是 python.exe，会数到一堆无关
        进程）。数不出来就返回 None，交给端口冲突那条路去判断。
        """
        if not getattr(sys, "frozen", False):
            return None
        try:
            import subprocess
            name = os.path.basename(sys.executable)
            flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            out = subprocess.run(
                ["tasklist", "/FI", "IMAGENAME eq " + name, "/NH"],
                capture_output=True, timeout=6, creationflags=flags)
            text = out.stdout.decode("gbk", "replace")
            low = name.lower()
            return sum(1 for ln in text.splitlines()
                       if ln.strip().lower().startswith(low))
        except Exception:
            return None

    def _run(self):
        try:
            port = int(self.port_var.get() or DEFAULT_PORT)
        except ValueError:
            port = DEFAULT_PORT
        host = self.host_var.get().strip()

        self._say("=" * 62)
        self._say("自检端口：%d" % port)
        self._say()

        # ---- 1. 本机地址
        ips = local_ipv4()
        self._say("[1] 本机局域网 IP")
        if ips:
            for ip in ips:
                self._say("    %s" % ip)
        else:
            self._say("    没检测到局域网 IP（是不是没连上网？）")
        self._say()

        # ---- 2. 本机监听
        self._say("[2] 本机监听 %d" % port)
        if not self.running():
            self._say("    尚未启动 —— 本机此刻没有在监听这个端口。")
            self._say("    对方现在连不上来是正常的；点启动后再自检一次。")
        else:
            ok, why = self._tcp_probe(ips[0], port) if ips else (False, "无 IP")
            if ok:
                self._say("    监听正常（本机自己连自己通）。")
            else:
                self._say("    连本机失败：%s" % why)
                self._say("    端口可能被别的程序占了，换个端口试试。")
            self._say("    注意：自己连自己通 ≠ 别人能连进来。")
            self._say("    对方若连不上，在本机以管理员运行 放行防火墙.bat。")
        self._say()

        # ---- 3. 对方
        self._say("[3] 对方 %s" % (host or "（还没填 IP）"))
        if not host:
            self._say("    没填对方 IP：本机只能被对方控制。")
        elif host.lower() in ("localhost", "::1") or \
                host in discovery.local_ips():
            self._say("    ★ 这是本机自己的地址！")
            self._say("    自己连自己时，鼠标推到边缘会被本机接住并立刻弹回，")
            self._say("    日志刷「双方同时发起控制」，看着像跨屏坏了。")
            self._say("    请改成另一台电脑的 IP。")
        else:
            ok, why = self._tcp_probe(host, port)
            if ok:
                self._say("    %s:%d 可达 —— 网络这层没问题。" % (host, port))
            else:
                self._say("    %s:%d 连不上：%s" % (host, port, why))
                if "超时" in why:
                    self._say("    → 对方机器上跑过 放行防火墙.bat 吗？"
                              "（要管理员身份；扫描依赖 UDP，别只放行 TCP）")
                    self._say("    → 也可能 IP 填的不是对方在同一个网段的地址。")
                else:
                    self._say("    → 对方还没点启动，或端口填的不一致。")
        self._say()

        # ---- 4. UDP 信标
        self._say("[4] UDP 广播找信标（约 1 秒）")
        try:
            found = discovery.udp_discover([port], timeout=1.2)
        except Exception as e:
            found = []
            self._say("    扫描出错：%r" % (e,))
        if not found:
            self._say("    一个都没扫到。检查：对方软件开着吗？"
                      "对方勾着「允许被局域网发现」吗？")
            self._say("    UDP 被防火墙拦掉也是这个现象。")
        else:
            mine = discovery.local_ips()
            for e in found:
                line = discovery.describe(e)
                if e.get("ip") in mine:
                    line += "  ← 本机（不要选自己）"
                self._say("    %s" % line)
        self._say()

        # ---- 5. 是不是开了多个（「连上-断开-连上」的头号原因）
        self._say("[5] 本机是否重复启动")
        n = self._same_process_count()
        if n is None:
            conflict = port_conflict(port)
            if conflict:
                self._say("    端口 %d 上已经有别的程序在监听。" % port)
                self._say("    若那正是另一个 ShareMouse，两个实例会互相抢连接，"
                          "表现就是一直「连上-断开-连上」。")
            else:
                self._say("    未发现冲突的监听者。")
        elif n > 1:
            self._say("    ★ 本机有 %d 个 ShareMouse 正在运行！" % n)
            self._say("    两个实例会同时去连对方，而对方是「新连接顶掉旧连接」，")
            self._say("    于是两边互相顶 —— 表现就是一直「连上-断开-连上」。")
            self._say("    请只保留一个：任务管理器里结束多余的 ShareMouse.exe。")
        else:
            self._say("    只跑了 1 个，正常。")
        self._say()
        self._say("=" * 62)

        def done():
            self._busy = False
            self.btn.configure(state="normal", text="重新自检")

        self.root.after(0, done)


class PhoneBoard:
    """
    电脑 -> 手机 控制板（走 adb，手机上不用装任何东西）。

    打开时自动找 adb、列设备；USB 授权过或无线调试连上后，这里会显示
    一块手机截图：点一下＝轻点，按住拖动＝滑动手势，滚轮＝滚动列表；
    下面一排安卓导航键；中间输入框发英文/数字（中文请直接在手机上打）。

    adb 的无线调试是两步：手机上「无线调试」页里先「使用配对码配对」
    （这里填配对 IP:端口 + 6 位码），配过一次以后再「连接」IP:端口。
    """

    MAX_W = 420  # 截图显示宽度上限

    def __init__(self, root, log):
        self.master = root
        self.log = log or (lambda *a: None)
        self.win = tk.Toplevel(root)
        self.win.title("ShareMouse - 手机控制板")
        apply_icon(self.win)
        self.win.transient(root)
        self.win.geometry("560x760")

        self.adb = None             # sharemouse.adbctrl.Adb
        self.devices = []           # [(serial, state)]
        self.serial = ""
        self.sub = 1                # 截图缩小的整数倍（坐标映射用）
        self.dev_size = None        # 手机分辨率 (w, h)
        self.shot = None            # tk.PhotoImage（防被 GC）
        self.last_png = b""         # 最近一帧原始 PNG（独立窗口共用）
        self.screen_win = None      # ScreenWindow（弹出后的手机画面）
        self._busy = False
        self._press = None          # 拖动起点 (canvas_x, canvas_y)
        self._drag_id = None        # 拖动预览线

        self.adb_path = tk.StringVar(value="")
        self.pair_addr = tk.StringVar(value="")
        self.pair_code = tk.StringVar(value="")
        self.conn_addr = tk.StringVar(value="")
        self.dev_sel = tk.StringVar(value="")
        self.status = tk.StringVar(value="正在找 adb…")
        self.text_in = tk.StringVar(value="")
        self.auto_refresh = tk.BooleanVar(value=True)

        self._build()
        self._spawn(lambda: Adb(self.adb_path.get() or "").devices(),
                    self._got_devices, self._err, "正在找 adb / 列设备…")

    # ------------------------------------------------------------ 界面

    def _build(self):
        pad = {"padx": 8, "pady": 4}

        frm = ttk.LabelFrame(self.win, text="adb 与设备")
        frm.pack(fill="x", **pad)
        row = ttk.Frame(frm); row.pack(fill="x", **pad)
        ttk.Label(row, text="设备", width=6).pack(side="left")
        self.dev_box = ttk.Combobox(row, textvariable=self.dev_sel,
                                    state="readonly", width=26)
        self.dev_box.pack(side="left")
        ttk.Button(row, text="刷新", width=6,
                   command=self.refresh).pack(side="left", padx=6)
        ttk.Label(row, text="adb 路径（留空自动找）",
                  foreground="#8b9ac0").pack(side="left", padx=6)
        row = ttk.Frame(frm); row.pack(fill="x", **pad)
        ttk.Entry(row, textvariable=self.adb_path).pack(
            side="left", fill="x", expand=True)
        ttk.Button(row, text="应用", width=6,
                   command=self.refresh).pack(side="left", padx=6)

        frm = ttk.LabelFrame(self.win, text="无线调试（Android 11+，"
                                            "手机 开发者选项 → 无线调试）")
        frm.pack(fill="x", **pad)
        row = ttk.Frame(frm); row.pack(fill="x", **pad)
        ttk.Label(row, text="① 配对  ", foreground="#8b9ac0").pack(side="left")
        ttk.Label(row, text="IP:端口").pack(side="left")
        ttk.Entry(row, textvariable=self.pair_addr,
                  width=18).pack(side="left", padx=4)
        ttk.Label(row, text="配对码").pack(side="left")
        ttk.Entry(row, textvariable=self.pair_code,
                  width=8).pack(side="left", padx=4)
        ttk.Button(row, text="配对", width=6,
                   command=self.do_pair).pack(side="left")
        row = ttk.Frame(frm); row.pack(fill="x", **pad)
        ttk.Label(row, text="② 连接  ", foreground="#8b9ac0").pack(side="left")
        ttk.Label(row, text="IP:端口").pack(side="left")
        ttk.Entry(row, textvariable=self.conn_addr,
                  width=18).pack(side="left", padx=4)
        ttk.Button(row, text="连接", width=6,
                   command=self.do_connect).pack(side="left")
        ttk.Label(frm, text="插 USB 线并在手机上点「允许调试」也能连，"
                            "那就不需要这两步。配对端口和连接端口是两个数，"
                            "别填混。",
                  foreground="#8b9ac0", wraplength=520,
                  justify="left").pack(anchor="w", **pad)

        frm = ttk.LabelFrame(self.win, text="手机屏幕")
        frm.pack(fill="x", **pad)
        bar = ttk.Frame(frm); bar.pack(fill="x", **pad)
        ttk.Button(bar, text="重新截屏", width=10,
                   command=self.capture).pack(side="right")
        ttk.Checkbutton(bar, text="每次操作后自动截屏",
                        variable=self.auto_refresh).pack(side="right",
                                                         padx=(0, 10))
        ttk.Button(bar, text="弹出独立窗口", width=12,
                   command=self.pop_screen).pack(side="right", padx=(0, 10))
        self.canvas = tk.Canvas(frm, width=360, height=640,
                                bg="#0d1324", highlightthickness=1,
                                highlightbackground="#243155")
        self.canvas.pack(padx=8, pady=(0, 8))
        self.img_id = self.canvas.create_image((0, 0), anchor="nw")
        self.canvas.bind("<Button-1>", self._on_press)
        self.canvas.bind("<B1-Motion>", self._on_drag)
        self.canvas.bind("<ButtonRelease-1>", self._on_release)
        self.canvas.bind("<MouseWheel>", self._on_wheel)
        ttk.Label(frm, text="点一下＝轻点 · 按住拖动＝滑动手势 · "
                            "滚轮＝滚动列表",
                  foreground="#8b9ac0").pack(anchor="w", padx=8, pady=(0, 4))

        frm = ttk.LabelFrame(self.win, text="按键")
        frm.pack(fill="x", **pad)
        bar = ttk.Frame(frm); bar.pack(fill="x", **pad)
        for label, key in adbctrl.KEYS:
            ttk.Button(bar, text=label, width=7,
                       command=lambda k=key: self.send_key(k)
                       ).pack(side="left", padx=3)

        frm = ttk.LabelFrame(self.win, text="发文字（只支持英文和数字）")
        frm.pack(fill="x", **pad)
        row = ttk.Frame(frm); row.pack(fill="x", **pad)
        ttk.Entry(row, textvariable=self.text_in).pack(
            side="left", fill="x", expand=True)
        ttk.Button(row, text="发送", width=8,
                   command=self.send_text).pack(side="left", padx=6)
        ttk.Label(frm, text="adb 的 input 命令打不了中文——中文请直接"
                            "在手机输入法上打，这里的输入框是给网址、"
                            "账号这类内容用的。",
                  foreground="#8b9ac0", wraplength=520,
                  justify="left").pack(anchor="w", **pad)

        ttk.Label(self.win, textvariable=self.status,
                  foreground="#5b8cff").pack(anchor="w", **pad)
        self.win.protocol("WM_DELETE_WINDOW", self._close)

    # ------------------------------------------------------------ 线程封装

    def _spawn(self, fn, on_ok=None, on_err=None, busy_msg=""):
        """adb 调用都丢后台线程，完了 after() 回主线程，界面不卡。"""
        if self._busy:
            return
        self._busy = True
        if busy_msg:
            self.status.set(busy_msg)

        def work():
            try:
                r = fn()
            except Exception as e:
                self.win.after(0, lambda: self._done(on_err, e))
                return
            self.win.after(0, lambda: self._done(on_ok, r))
        threading.Thread(target=work, daemon=True).start()

    def _done(self, cb, val):
        self._busy = False
        if cb is None:
            self._err(val)
            return
        try:
            cb(val)
        except Exception:
            safe_traceback()

    def _err(self, e):
        msg = str(e) or repr(e)
        self.status.set("✗ " + msg)
        self.log("手机控制板：%s" % msg)

    # ------------------------------------------------------------ 设备

    def refresh(self):
        try:
            adb = Adb(self.adb_path.get() or "")
        except AdbError as e:
            self._err(e)
            return
        self.adb = adb
        self._spawn(adb.devices, self._got_devices, self._err, "正在列设备…")

    def _got_devices(self, rows):
        self.devices = rows
        self.dev_box.configure(
            values=["%s（%s）" % (s, st) for s, st in rows] or ["（无设备）"])
        ready = [s for s, st in rows if st == "device"]
        if not rows:
            self.status.set("没有设备：插 USB 线授权，或用上面的无线调试连接")
            return
        if ready:
            if self.serial not in ready:
                self.serial = ready[0]
            self.dev_sel.set("%s（device）" % self.serial)
            self.status.set("设备已连接：%s" % self.serial)
            self.capture()
        else:
            self.status.set("设备未授权（unauthorized）：看手机屏幕点「允许」")

    def _pick_serial(self):
        i = self.dev_box.current()
        if 0 <= i < len(self.devices):
            self.serial = self.devices[i][0]
        return self.serial

    def do_pair(self):
        addr = self.pair_addr.get().strip()
        code = self.pair_code.get().strip()
        if not addr or ":" not in addr or not code:
            messagebox.showerror(
                "错误", "填手机「无线调试」页里「使用配对码配对设备」弹出的"
                        " IP:端口，配对码是同屏显示的 6 位数字。")
            return
        adb = self.adb or Adb(self.adb_path.get() or "")
        self.adb = adb
        self._spawn(lambda: adb.pair(addr, code),
                    lambda out: (self.status.set("✓ " + out),
                                 self.log("手机配对成功：" + out)),
                    self._err, "正在配对…")

    def do_connect(self):
        addr = self.conn_addr.get().strip()
        if not addr or ":" not in addr:
            messagebox.showerror(
                "错误", "填手机「无线调试」页显示的 IP:端口"
                        "（和配对用的端口不是同一个）。")
            return
        adb = self.adb or Adb(self.adb_path.get() or "")
        self.adb = adb
        self._spawn(lambda: adb.connect(addr),
                    lambda out: (self.status.set("✓ " + out),
                                 self.refresh()),
                    self._err, "正在连接…")

    # ------------------------------------------------------------ 屏幕

    def capture(self):
        if self.adb is None:
            self.refresh()
            return
        self._pick_serial()
        if not self.serial:
            self._err(AdbError("还没有已连接的设备"))
            return

        def work():
            self.adb.serial = self.serial
            return self.adb.screencap(), self.adb.screen_size()
        self._spawn(work, self._show_shot, self._err, "正在截屏…")

    def _show_shot(self, r):
        import base64
        png, size = r
        self.dev_size = size
        self.last_png = png
        img = tk.PhotoImage(data=base64.b64encode(png).decode("ascii"))
        self.sub = max(1, -(-img.width() // self.MAX_W))
        if self.sub > 1:
            img = img.subsample(self.sub, self.sub)
        self.shot = img
        self.canvas.itemconfigure(self.img_id, image=img)
        self.canvas.configure(width=img.width(), height=img.height())
        self.status.set("已连接 %s（%dx%d）"
                        % (self.serial, size[0], size[1]))
        # 独立窗口开着的话，同一帧也喂给它（按它自己的宽度重新取整缩放）
        if self.screen_win is not None:
            self.screen_win.update_frame()

    def pop_screen(self):
        """把手机画面弹成一个独立窗口（可置顶、可拉伸、可单独拖走）。"""
        if self.screen_win is not None and self.screen_win.win.winfo_exists():
            self.screen_win.win.lift()
            self.screen_win.win.focus_force()
            return
        self.screen_win = ScreenWindow(self)

    def _to_device(self, cx, cy):
        w, h = self.dev_size or (0, 0)
        x = max(0, min(int(cx * self.sub), w - 1))
        y = max(0, min(int(cy * self.sub), h - 1))
        return x, y

    # ------------------------------------------------------------ 输入

    def _on_press(self, ev):
        self._press = (ev.x, ev.y)

    def _on_drag(self, ev):
        if self._press is None:
            return
        if self._drag_id:
            self.canvas.delete(self._drag_id)
        self._drag_id = self.canvas.create_line(
            self._press[0], self._press[1], ev.x, ev.y,
            fill="#7fa8ff", width=2)

    def _on_release(self, ev):
        if self._press is None:
            return
        x1, y1 = self._to_device(*self._press)
        x2, y2 = self._to_device(ev.x, ev.y)
        self._press = None
        if self._drag_id:
            self.canvas.delete(self._drag_id)
            self._drag_id = None
        if self.adb is None:
            return
        if abs(x2 - x1) < 8 * self.sub and abs(y2 - y1) < 8 * self.sub:
            self._act(lambda: self.adb.tap(x1, y1))
        else:
            # 时长按实际按住的毫秒数走，松手才发，快滑慢拖都有手感
            ms = 250
            self._act(lambda: self.adb.swipe(x1, y1, x2, y2, ms))

    def _on_wheel(self, ev):
        if self.adb is None or self.dev_size is None:
            return
        x, y = self._to_device(ev.x, ev.y)
        step = -1 if ev.delta > 0 else 1
        y2 = max(0, min(y + step * 480, self.dev_size[1] - 1))
        self._act(lambda: self.adb.swipe(x, y, x, y2, 180))

    def _act(self, fn):
        """发一次触摸/按键操作，勾了自动截屏就跟着刷一帧。"""
        self._spawn(fn, self._after_act, self._err, "")

    def _after_act(self, _=None):
        if self.auto_refresh.get():
            self.capture()

    def send_key(self, keycode):
        if self.adb is None:
            self._err(AdbError("还没有已连接的设备"))
            return
        self._act(lambda: self.adb.key(keycode))

    def send_text(self):
        s = self.text_in.get()
        if not s or self.adb is None:
            return
        self._act(lambda: self.adb.text(s))

    def _close(self):
        if self.screen_win is not None:
            try:
                self.screen_win.win.destroy()
            except Exception:
                pass
        self.win.destroy()


class ScreenWindow:
    """
    独立的手机画面窗口：只有一块截图 + 触摸操作。

    从控制板「弹出独立窗口」打开；和主控板共用同一条 adb 连接与最近
    一帧截图，控制板上刷新时这边跟着换帧。可以置顶（当小监视器用）、
    可以拉伸（画面按窗口宽度重新取整缩放）、画面比窗口高时出滚动条。
    """

    def __init__(self, board):
        self.board = board
        self.win = tk.Toplevel(board.win)
        self.win.title("手机屏幕 - ShareMouse")
        apply_icon(self.win)
        self.win.transient(board.win)
        self.win.geometry("430x800+760+40")

        self.sub = 1
        self.shot = None
        self._press = None
        self._drag_id = None
        self._resize_after = None
        self.topmost = tk.BooleanVar(value=False)

        bar = ttk.Frame(self.win)
        bar.pack(fill="x", padx=8, pady=4)
        ttk.Checkbutton(bar, text="窗口置顶", variable=self.topmost,
                        command=self._set_topmost).pack(side="left")
        ttk.Label(bar, text="点＝轻点 · 拖动＝滑动 · 滚轮＝滚动",
                  foreground="#8b9ac0").pack(side="left", padx=8)
        ttk.Button(bar, text="刷新", width=6,
                   command=self.board.capture).pack(side="right")

        body = ttk.Frame(self.win)
        body.pack(fill="both", expand=True, padx=8, pady=(0, 8))
        self.canvas = tk.Canvas(body, bg="#0d1324", highlightthickness=1,
                                highlightbackground="#243155")
        vs = ttk.Scrollbar(body, orient="vertical",
                           command=self.canvas.yview)
        self.canvas.configure(yscrollcommand=vs.set)
        self.canvas.pack(side="left", fill="both", expand=True)
        vs.pack(side="right", fill="y")
        self.img_id = self.canvas.create_image((0, 0), anchor="nw")

        self.canvas.bind("<Button-1>", self._on_press)
        self.canvas.bind("<B1-Motion>", self._on_drag)
        self.canvas.bind("<ButtonRelease-1>", self._on_release)
        self.canvas.bind("<MouseWheel>", self._on_wheel)
        self.canvas.bind("<Configure>", self._on_resize)
        self.win.protocol("WM_DELETE_WINDOW", self._close)
        self.win.after(50, self.update_frame)

    def _set_topmost(self):
        self.win.attributes("-topmost", bool(self.topmost.get()))

    def update_frame(self):
        import base64
        png = self.board.last_png
        if not png:
            return
        try:
            img = tk.PhotoImage(data=base64.b64encode(png).decode("ascii"))
        except Exception:
            return
        width = self.canvas.winfo_width()
        if width <= 1:      # 窗口还没排完版，先按默认宽算
            width = 400
        self.sub = max(1, -(-img.width() // int(width)))
        if self.sub > 1:
            img = img.subsample(self.sub, self.sub)
        self.shot = img
        self.canvas.itemconfigure(self.img_id, image=img)
        self.canvas.configure(scrollregion=(0, 0, img.width(), img.height()))

    def _on_resize(self, _ev):
        # 拖窗口时别每个像素都重算一遍，停下来 200ms 再缩放
        if self._resize_after is not None:
            try:
                self.win.after_cancel(self._resize_after)
            except Exception:
                pass
        self._resize_after = self.win.after(200, self.update_frame)

    def _to_device(self, cx, cy):
        # 画面可能有滚动偏移，canvasx/canvasy 会把它算进来
        w, h = self.board.dev_size or (0, 0)
        x = max(0, min(int(self.canvas.canvasx(cx) * self.sub), w - 1))
        y = max(0, min(int(self.canvas.canvasy(cy) * self.sub), h - 1))
        return x, y

    def _on_press(self, ev):
        self._press = (ev.x, ev.y)

    def _on_drag(self, ev):
        if self._press is None:
            return
        if self._drag_id:
            self.canvas.delete(self._drag_id)
        self._drag_id = self.canvas.create_line(
            self._press[0], self._press[1], ev.x, ev.y,
            fill="#7fa8ff", width=2)

    def _on_release(self, ev):
        if self._press is None:
            return
        x1, y1 = self._to_device(*self._press)
        x2, y2 = self._to_device(ev.x, ev.y)
        self._press = None
        if self._drag_id:
            self.canvas.delete(self._drag_id)
            self._drag_id = None
        adb = self.board.adb
        if adb is None or not self.board.serial:
            return
        adb.serial = self.board.serial
        if abs(x2 - x1) < 8 * self.sub and abs(y2 - y1) < 8 * self.sub:
            self.board._act(lambda: adb.tap(x1, y1))
        else:
            self.board._act(lambda: adb.swipe(x1, y1, x2, y2, 250))

    def _on_wheel(self, ev):
        adb = self.board.adb
        if adb is None or self.board.dev_size is None:
            return
        adb.serial = self.board.serial
        x, y = self._to_device(ev.x, ev.y)
        step = -1 if ev.delta > 0 else 1
        y2 = max(0, min(y + step * 480, self.board.dev_size[1] - 1))
        self.board._act(lambda: adb.swipe(x, y, x, y2, 180))

    def _close(self):
        self.board.screen_win = None
        self.win.destroy()


class App:
    # 手柄注入选项：值 → 下拉框显示名。
    # auto＝检测到 ViGEmBus 驱动就用虚拟 Xbox 360 手柄（游戏直接可认），
    # 否则自动降级键盘映射；kbd＝强制键盘映射。
    GP_CHOICES = (("auto", "虚拟 Xbox 手柄（推荐）"),
                  ("kbd", "键盘映射（不装驱动）"))

    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("ShareMouse - 局域网键鼠共享")
        apply_icon(self.root)
        # 主窗口高度随屏幕高度自适应，避免小屏（笔记本 + 任务栏）被截断。
        # 给任务栏 / 标题栏留 80px，最小 540、最大 760。
        sh = root.winfo_screenheight()
        h = max(540, min(sh - 80, 760))
        w = 640
        self.root.geometry("%dx%d" % (w, h))
        self.root.minsize(w, 540)
        self.root.resizable(True, True)

        cfg = self._load_config()

        # ---- 键鼠共享（只有双向互通一种模式）
        self.worker = None
        self.port = tk.StringVar(value=str(cfg.get("port", DEFAULT_PORT)))
        self.host = tk.StringVar(value=cfg.get("host", ""))
        self.server_side = tk.StringVar(value=cfg.get("server_side", "right"))
        self.hotkey = tk.StringVar(value=cfg.get("hotkey", "ctrl+alt+s"))
        self.kvm_status = tk.StringVar(value="本机")
        self.kvm_conn = tk.StringVar(value="—")

        # ---- 局域网发现（待机信标：不开共享也能被对方扫到）
        self.standby = tk.BooleanVar(value=cfg.get("standby", True))
        self._beacons: dict = {}
        self._beacon_timer = None

        # ---- 手机控制：同一局域网里的手机当触控板 / 键盘
        self.pad_on = tk.BooleanVar(value=cfg.get("pad_on", False))
        self.pad_port = tk.StringVar(
            value=str(cfg.get("pad_port", DEFAULT_PAD_PORT)))
        self.pad_pin = tk.StringVar(value=cfg.get("pad_pin", ""))
        # 手柄注入方式："auto"＝有 ViGEmBus 就用虚拟 Xbox 手柄，否则键盘映射；
        # "kbd"＝强制键盘映射（不装驱动的降级方案）
        self.pad_gp = tk.StringVar(value=cfg.get("pad_gp", "auto"))
        self.pad_peer = tk.StringVar(value="未连接")
        self.pad_addr = tk.StringVar(value="")
        self.pad = None              # sharemouse.pad.PadServer
        self.pad_gp_combo = None     # 手柄注入下拉框
        self.vigem_btn = None        # 「安装 ViGEmBus 驱动」按钮
        self.vigem_label = None      # 虚拟手柄状态小标签
        self._pad_timer = None
        # ---- 网页手柄：手机浏览器扫码即用（免装 APK），和 APK 共用 1~4 号手柄位
        self.webpad = None           # sharemouse.webpad.WebPadServer
        self.webpad_win = None       # 二维码窗口
        self.webpad_token = cfg.get("webpad_token", "")  # 固定下来，PWA 才能长期用

        self.tab_kvm = self._scrolled_tab(self.root)

        self._build_kvm(self.tab_kvm)

        ok, short, detail = self._vigem_status()
        self._kvm_log("手柄注入：" + detail)

        ips = local_ipv4()
        if ips:
            self.lan_ip.set(" / ".join(ips))
            self._kvm_log("本机局域网 IP：%s" % " / ".join(ips))
        subs = discovery.local_subnets()
        if subs:
            self._kvm_log("可扫描网段：%s"
                          % "，".join(s["cidr"] for s in subs))
        self._kvm_log("屏幕虚拟桌面：%s（显示器 %d 台）"
                      % (win32.get_virtual_screen(), win32.get_monitor_count()))
        self._kvm_log("提示：控制以管理员权限运行的窗口时，请用管理员身份启动。")
        self.root.protocol("WM_DELETE_WINDOW", self.on_close)

        # 端口和方位是逐字符手填的，改动后延迟一会儿再重建信标（见 _queue_…）
        for v in (self.port, self.server_side, self.standby):
            v.trace_add("write", self._queue_beacon_sync)
        self._sync_beacons()
        if self._beacons:
            self._kvm_log("已开启局域网发现：对方现在就能扫到本机。")
        for v in (self.pad_port, self.pad_pin):
            v.trace_add("write", self._pad_changed)
        self._refresh_pad_addr()
        self._sync_pad()

    # ================================================================ 键鼠共享

    def _scrolled_tab(self, parent, title=None):
        """
        给主内容做一层「可滚动」外壳：内容比窗口高时自动出现竖向
        滚动条，保证小屏分辨率下也不会有内容被截断到看不见。

        title 参数已不再使用（以前是 Notebook 页名），保留只是少改调用处。

        返回内层 frame（_build_kvm 往里 pack 内容）。
        """
        outer = ttk.Frame(parent)
        if title and hasattr(parent, "add"):
            parent.add(outer, text=title)
        else:
            outer.pack(fill="both", expand=True, padx=8, pady=8)

        canvas = tk.Canvas(outer, highlightthickness=0)
        vscroll = ttk.Scrollbar(outer, orient="vertical",
                                command=canvas.yview)
        canvas.configure(yscrollcommand=vscroll.set)
        canvas.pack(side="left", fill="both", expand=True)
        vscroll.pack(side="right", fill="y")

        inner = ttk.Frame(canvas)
        inner_id = canvas.create_window((0, 0), window=inner, anchor="nw")

        def _sync(event=None):
            canvas.configure(scrollregion=canvas.bbox("all"))
            # 让内层宽度跟着画布可视宽度走，避免右侧留白
            canvas.itemconfigure(inner_id, width=canvas.winfo_width())

        inner.bind("<Configure>", _sync)
        canvas.bind("<Configure>", _sync)

        # 鼠标滚轮直接滚动当前页
        def _on_wheel(event):
            canvas.yview_scroll(int(-1 * (event.delta / 120)), "units")
        canvas.bind("<MouseWheel>", _on_wheel)
        return inner

    def _build_kvm(self, parent):
        """
        界面自上而下四块：头部（名称+本机 IP）、状态卡、键鼠共享卡、
        手机控制卡，最底下是可随窗口伸缩的运行日志。
        表单统一用 grid：标签一列固定宽，控件贴齐，比 pack 排得整齐。
        """
        pad = {"padx": 8, "pady": 4}
        lab_w = 10  # 标签列统一宽度

        def form_grid(host):
            g = ttk.Frame(host)
            g.pack(fill="x", **pad)
            g.columnconfigure(1, weight=1)
            return g

        def row_label(g, r, text):
            ttk.Label(g, text=text, width=lab_w,
                      anchor="w").grid(row=r, column=0, sticky="w", pady=2)

        def row_cell(g, r):
            cell = ttk.Frame(g)
            cell.grid(row=r, column=1, sticky="w", pady=2)
            return cell

        # ---- 头部
        head = ttk.Frame(parent)
        head.pack(fill="x", **pad)
        ttk.Label(head, text="ShareMouse",
                  font=("Microsoft YaHei UI", 14, "bold")).pack(side="left")
        ttk.Label(head, text="  局域网键鼠共享",
                  foreground="#8b9ac0").pack(side="left", padx=(2, 0))
        ttk.Label(head, text="本机 IP：").pack(side="right")
        self.lan_ip = tk.StringVar(value="…")
        ttk.Label(head, textvariable=self.lan_ip,
                  foreground="#5b8cff").pack(side="right")

        # ---- 状态卡
        frm = ttk.LabelFrame(parent, text="状态")
        frm.pack(fill="x", **pad)
        bar = ttk.Frame(frm); bar.pack(fill="x", **pad)
        self.status_dot = tk.Label(bar, text="●", foreground="#8b9ac0",
                                   font=("Segoe UI", 12))
        self.status_dot.pack(side="left")
        ttk.Label(bar, textvariable=self.kvm_status,
                  font=("Microsoft YaHei UI", 11, "bold")
                  ).pack(side="left", padx=(4, 12))
        ttk.Label(bar, textvariable=self.kvm_conn,
                  foreground="#5b8cff").pack(side="left")
        self.btn_kvm = ttk.Button(bar, text="启动", width=8,
                                  command=self.kvm_toggle)
        self.btn_kvm.pack(side="right")
        ttk.Button(bar, text="自检", width=6,
                   command=self.diag_kvm).pack(side="right", padx=(0, 6))

        # ---- 键鼠共享卡
        frm = ttk.LabelFrame(parent, text="键鼠共享")
        frm.pack(fill="x", **pad)
        g = form_grid(frm)

        row_label(g, 0, "监听端口")
        cell = row_cell(g, 0)
        ttk.Entry(cell, textvariable=self.port, width=8).pack(side="left")
        ttk.Label(cell, text="两台电脑都要放行 TCP 与 UDP"
                  "（各跑一次 放行防火墙.bat）",
                  foreground="#8b9ac0").pack(side="left", padx=6)

        row_label(g, 1, "对方位置")
        cell = row_cell(g, 1)
        for s in SIDE_ORDER:
            ttk.Radiobutton(cell, text=SIDE_MINE[s], value=s,
                            variable=self.server_side).pack(side="left",
                                                            padx=(0, 8))

        row_label(g, 2, "切换热键")
        cell = row_cell(g, 2)
        ttk.Entry(cell, textvariable=self.hotkey, width=12).pack(side="left")
        ttk.Label(cell, text="被对方操作时按下＝抢回本机",
                  foreground="#8b9ac0").pack(side="left", padx=6)

        ttk.Checkbutton(
            g, text="允许被局域网发现（开着本软件就能被对方扫到，无需先启动）",
            variable=self.standby,
            command=self._sync_beacons).grid(row=3, column=0,
                                             columnspan=2, sticky="w", pady=2)

        ttk.Separator(g).grid(row=4, column=0, columnspan=2,
                              sticky="ew", pady=6)

        row_label(g, 5, "对方 IP")
        cell = row_cell(g, 5)
        cell.grid_configure(sticky="ew")
        ttk.Entry(cell, textvariable=self.host).pack(side="left",
                                                     fill="x", expand=True)
        ttk.Button(cell, text="扫描", width=6,
                   command=self.scan_kvm).pack(side="left", padx=6)
        ttk.Label(g, text="对方扫到本机后由它来连也行；不通就点上面的「自检」",
                  foreground="#8b9ac0").grid(row=6, column=0, columnspan=2,
                                          sticky="w", pady=(0, 2))

        # ---- 手机控制卡
        frm = ttk.LabelFrame(parent, text="手机控制（手机当触控板 / 键盘）")
        frm.pack(fill="x", **pad)
        g = form_grid(frm)

        ttk.Checkbutton(g, text="允许手机连接", variable=self.pad_on,
                        command=self._sync_pad).grid(row=0, column=0,
                                                     columnspan=2,
                                                     sticky="w", pady=2)

        row_label(g, 1, "服务端口")
        cell = row_cell(g, 1)
        ttk.Entry(cell, textvariable=self.pad_port, width=8).pack(side="left")
        ttk.Label(cell, text="PIN（可选）",
                  width=10).pack(side="left", padx=(10, 0))
        ttk.Entry(cell, textvariable=self.pad_pin,
                  width=10).pack(side="left")

        row_label(g, 2, "手机上填")
        cell = row_cell(g, 2)
        ttk.Label(cell, textvariable=self.pad_addr,
                  foreground="#5b8cff",
                  font=("Microsoft YaHei UI", 10, "bold")).pack(side="left")
        ttk.Label(cell, text="    当前：").pack(side="left")
        ttk.Label(cell, textvariable=self.pad_peer).pack(side="left")

        # ---- 手柄注入方式（虚拟 Xbox 手柄 / 键盘映射降级）
        row_label(g, 3, "手柄注入")
        cell = row_cell(g, 3)
        self.pad_gp_combo = ttk.Combobox(cell, width=22, state="readonly")
        self.pad_gp_combo["values"] = [lb for _, lb in self.GP_CHOICES]
        for val, lb in self.GP_CHOICES:
            if val == self.pad_gp.get():
                self.pad_gp_combo.set(lb)
                break
        else:
            self.pad_gp_combo.set(self.GP_CHOICES[0][1])
        self.pad_gp_combo.pack(side="left")
        self.pad_gp_combo.bind("<<ComboboxSelected>>", self._on_gp_combo)
        self.vigem_label = ttk.Label(cell, text="", foreground="#8b9ac0")
        self.vigem_label.pack(side="left", padx=(8, 0))
        self.vigem_btn = ttk.Button(cell, text="安装 ViGEmBus 驱动",
                                    command=self._install_vigem)
        self._refresh_vigem_ui()

        btns = ttk.Frame(g)
        btns.grid(row=4, column=0, columnspan=2, sticky="w", pady=(4, 2))
        ttk.Button(btns, text="扫码控制（免装 APK）…",
                   command=self.open_webpad).pack(side="left")
        ttk.Button(btns, text="电脑控制手机（ADB）…",
                   command=self.open_phone_board).pack(side="left", padx=(8, 0))

        ttk.Label(frm,
                  text="两种用法，选一边就行：\n"
                       "① 手机当电脑的触控板 / 键盘 —— 手机装 ShareMouse Pad"
                       "（和电脑同一局域网）→ 填上面这个地址。手指滑动＝移动光标，"
                       "轻点＝左键，长按＝右键，两指滑动＝滚轮。\n"
                       "② 电脑控制手机 —— 点上面「电脑控制手机」，"
                       "用 adb 直接点手机屏幕（手机装什么都不用）。",
                  foreground="#8b9ac0", wraplength=600,
                  justify="left").pack(anchor="w", **pad)

        ttk.Label(frm,
                  text="手机还能当电脑手柄（⚙ → 布局 → 手柄）：\n"
                       "·「虚拟 Xbox 手柄」—— 装了 ViGEmBus 驱动后，摇杆 / 扳机 / "
                       "按钮直接变成系统里的真手柄，只认手柄的游戏（提示“按 A”"
                       "的那种）也能玩；推荐。\n"
                       "·「键盘映射」—— 不装驱动，左摇杆＝WASD、按钮＝键盘键，"
                       "适合支持改键的老游戏。\n"
                       "· 多台手机可以同时连（各占 1~4 号手柄，上限 4 台）："
                       "手柄模式下每人一个独立手柄，本地多人游戏直接开打；"
                       "触控板 / 键盘模式下则像接了好几副鼠标键盘，"
                       "共享同一套输入。",
                  foreground="#8b9ac0", wraplength=600,
                  justify="left").pack(anchor="w", **pad)

        ttk.Label(frm,
                  text="★ 不想装 APK：点上面「扫码控制」，用手机相机扫电脑上的"
                       "二维码，浏览器里直接得到全屏手柄 / 触控板，还能加到主屏幕"
                       "当 PWA 用。网页手柄和 APK 手机共用 1~4 号手柄位。",
                  foreground="#5b8cff", wraplength=600,
                  justify="left").pack(anchor="w", **pad)

        # ---- 运行日志
        frm = ttk.LabelFrame(parent, text="运行日志")
        frm.pack(fill="both", expand=True, **pad)
        bar = ttk.Frame(frm); bar.pack(fill="x", **pad)
        ttk.Button(bar, text="清空", width=6,
                   command=self._clear_log).pack(side="right")
        self.log_kvm = tk.Text(frm, height=8, wrap="word",
                               font=("Consolas", 9))
        self.log_kvm.pack(fill="both", expand=True, padx=8, pady=(0, 8))
        self.log_kvm.configure(state="disabled")

    def _clear_log(self):
        self.log_kvm.configure(state="normal")
        self.log_kvm.delete("1.0", "end")
        self.log_kvm.configure(state="disabled")

    def open_phone_board(self):
        """打开「电脑控制手机」窗口（走 adb）。"""
        PhoneBoard(self.root, self._kvm_log)

    def _append(self, widget, text):
        def do():
            widget.configure(state="normal")
            widget.insert("end", text + "\n")
            widget.see("end")
            widget.configure(state="disabled")
        if threading.current_thread() is threading.main_thread():
            do()
        else:
            self.root.after(0, do)

    def _kvm_log(self, text: str):
        self._append(self.log_kvm, text)

    def _kvm_log_threadsafe(self, text: str):
        self.root.after(0, lambda: self._kvm_log(text))

    def _kvm_set_status(self, mode, conn):
        def do():
            self.kvm_conn.set(conn)
            text, color = {
                "remote": ("正在操作另一台电脑", "#5b8cff"),
                "controlled": ("对方正在操作本机", "#ffd166"),
                "local": ("本机", "#8b9ac0"),
            }.get(mode, ("本机", "#8b9ac0"))
            self.kvm_status.set(text)
            self.status_dot.configure(foreground=color)
        self.root.after(0, do)

    def kvm_toggle(self):
        self.kvm_stop() if self.worker is not None else self.kvm_start()

    def kvm_start(self):
        try:
            port = int(self.port.get() or DEFAULT_PORT)
        except ValueError:
            messagebox.showerror("错误", "端口必须是数字"); return
        if not hotkey_is_valid(self.hotkey.get()):
            messagebox.showerror("错误", "热键格式不对，例如 ctrl+alt+s")
            return
        host = self.host.get().strip()
        if not host:
            messagebox.showerror(
                "错误", "需要填对方 IP（点「扫描」可自动查找；"
                        "对方扫到本机后由它来连也行）")
            return
        if host.lower() in ("localhost", "::1") or \
                host in discovery.local_ips():
            messagebox.showerror(
                "错误", "「对方 IP」填的是这台电脑自己的地址（%s）。\n\n"
                        "自己连自己时，鼠标一推到边缘就会被本机接住并立刻弹回，"
                        "日志会刷「双方同时发起控制」。\n"
                        "点「扫描」在列表里选另一台电脑，或手填它的 IP。" % host)
            return
        try:
            self.worker = ShareLink(host=host, port=port,
                                    side=self.server_side.get(),
                                    hotkey=self.hotkey.get(),
                                    on_status=self._kvm_set_status,
                                    on_log=self._kvm_log)
            self.worker.start()
        except Exception as e:
            msg = str(e)
            if "监听端口" in msg:
                msg += ("\n\n多半是这台机器上已经有一个 ShareMouse 在跑"
                        "（旧进程没关？），或者端口被别的程序占了。\n"
                        "两个实例会互相抢连接，表现为一直「连上-断开-连上」。\n"
                        "请先结束多余的 ShareMouse.exe，或换一个端口。")
            messagebox.showerror("错误", msg)
            return
        self._kvm_log("已启动：把鼠标推到%s的边缘即可控制对方；"
                      "对方也用同样的方式控制本机。"
                      % SIDE_MINE.get(self.server_side.get(), "屏幕"))
        self._kvm_log("对方还没启动也没关系，每 3 秒会自动重连一次。")
        self._kvm_log("双向互通下两边都在监听：两台机器各要跑一次"
                      " 放行防火墙.bat，否则会出现单向能通、另一向不通。")
        self._kvm_log("不通的话点「自检」，它会指出卡在哪一步。")
        self._save_config()
        self.btn_kvm.configure(text="停止")
        self._sync_beacons()

    def kvm_stop(self):
        if self.worker is not None:
            try:
                self.worker.stop()
            except Exception:
                safe_traceback()
            self.worker = None
        self.btn_kvm.configure(text="启动")
        self.kvm_conn.set("—")
        self.kvm_status.set("本机")
        self.status_dot.configure(foreground="#8b9ac0")
        self._sync_beacons()

    def diag_kvm(self):
        """连通性自检：告诉用户到底卡在哪一步。"""
        try:
            port = int(self.port.get() or DEFAULT_PORT)
        except ValueError:
            port = DEFAULT_PORT
        DiagDialog(self.root, "键鼠共享 - 连通性自检",
                   self.host, self.port,
                   running=lambda: self.worker is not None,
                   log=self._kvm_log)

    def scan_kvm(self):
        """扫描局域网里已启动 ShareMouse 的电脑，选中后自动填 IP。"""
        try:
            port = int(self.port.get() or DEFAULT_PORT)
        except ValueError:
            port = DEFAULT_PORT

        def use(ip, p):
            self.host.set(ip)
            self.port.set(str(p))

        ScanDialog(self.root, (port,), port, use,
                   log=self._kvm_log, self_ids=self._self_ids(),
                   exclude_ips=discovery.local_ips())

    def _self_ids(self) -> set:
        """本机正在广播的信标 id —— 扫描时用来把"自己"从结果里剔掉。"""
        return {b.id for b in self._beacons.values() if getattr(b, "id", None)}

    # ================================================================ 手机控制

    def _refresh_pad_addr(self):
        """把"手机上要填什么"显示出来：本机 IP + 当前端口。"""
        ips = local_ipv4()
        port = self._int_or(self.pad_port, DEFAULT_PAD_PORT)
        if ips:
            self.pad_addr.set("%s : %d" % (ips[0], port))
        else:
            self.pad_addr.set("没检测到局域网 IP : %d" % port)

    def _pad_changed(self, *_):
        # 端口是逐字符手填的，改完立刻刷新显示，并在延迟一拍后重启监听。
        self.root.after(0, self._refresh_pad_addr)
        if self._pad_timer is not None:
            try:
                self.root.after_cancel(self._pad_timer)
            except Exception:
                pass
        self._pad_timer = self.root.after(500, self._sync_pad)

    def _pad_peer(self, infos):
        """PadServer 的在线手柄列表 → 一行状态文字。

        infos: [{"i": 手柄编号 1~4, "addr": "ip:port"}, ...]，没人连是空表。
        多台手机同时连时一个个列出来（本地多人游戏一人一个手柄）。
        """

        def fmt():
            if not infos:
                return "未连接"
            parts = []
            for p in infos:
                tag = "%s 号手柄" % p.get("i", "?")
                if p.get("source") == "web":
                    tag += "（网页）"
                addr = p.get("addr") or ""
                parts.append(tag + ("（%s）" % addr if addr else ""))
            return "、".join(parts)

        self.root.after(0, lambda: self.pad_peer.set(fmt()))

    # ------------------------------------------------------------ 网页手柄（扫码）

    def open_webpad(self):
        """弹二维码：手机相机扫一下，浏览器里直接得到手柄 / 触控板。"""
        # 网页手柄依附 PadServer 的手柄位，所以「允许手机连接」得先开着
        if not self.pad_on.get():
            self.pad_on.set(True)
            self._sync_pad()
        if self.pad is None:
            messagebox.showerror("扫码控制",
                                 "手机控制服务没能启动，请检查端口是否被占用。")
            return
        if self.webpad is None:
            try:
                self.webpad = WebPadServer(
                    self.pad, port=DEFAULT_WEBPAD_PORT,
                    token=self.webpad_token or None, on_log=self._kvm_log)
                self.webpad.start()
            except Exception as e:
                self.webpad = None
                messagebox.showerror(
                    "扫码控制", "网页服务没能启动（端口 %d）：%s"
                    % (DEFAULT_WEBPAD_PORT, e))
                return
            if self.webpad.token != self.webpad_token:
                # 连接码固定下来存盘：手机上「添加到主屏幕」之后也能一直用
                self.webpad_token = self.webpad.token
                self._save_config()
        if self.webpad_win is not None and self.webpad_win.winfo_exists():
            self.webpad_win.lift()
            self._refresh_webpad_qr()
            return
        self._build_webpad_window()

    def _build_webpad_window(self):
        win = tk.Toplevel(self.root)
        win.title("扫码控制电脑 · ShareMouse")
        win.resizable(False, False)
        win.transient(self.root)
        self.webpad_win = win
        frm = ttk.Frame(win, padding=16)
        frm.pack(fill="both", expand=True)
        ttk.Label(frm, text="用手机相机扫描二维码",
                  font=("Microsoft YaHei UI", 12, "bold")).pack()
        self.wp_canvas = tk.Canvas(frm, highlightthickness=0, bg="white")
        self.wp_canvas.pack(pady=10)
        self.wp_url = tk.StringVar()
        ttk.Label(frm, textvariable=self.wp_url, foreground="#5b8cff",
                  font=("Consolas", 9), wraplength=360).pack()
        self.wp_token = tk.StringVar()
        ttk.Label(frm, textvariable=self.wp_token).pack(pady=(4, 0))
        ttk.Label(frm,
                  text="手机与电脑连同一个 WiFi。扫出来就是网页，右上角 ⌨ "
                       "可切到触控板 / 键盘；浏览器菜单「添加到主屏幕」"
                       "可全屏当 PWA 用。关掉本窗口即停止扫码服务。",
                  foreground="#8b9ac0", wraplength=360,
                  justify="left").pack(pady=(8, 4))
        self.wp_peers = tk.StringVar(value="当前没有手柄在线")
        ttk.Label(frm, textvariable=self.wp_peers,
                  foreground="#333", wraplength=360,
                  justify="left").pack(pady=(4, 2))
        row = ttk.Frame(frm)
        row.pack(pady=(8, 0))
        ttk.Button(row, text="复制网址",
                   command=self._copy_webpad_url).pack(side="left")
        ttk.Button(row, text="刷新",
                   command=self._refresh_webpad_qr).pack(side="left", padx=6)
        ttk.Button(row, text="关闭并停止",
                   command=self._close_webpad).pack(side="left")
        win.protocol("WM_DELETE_WINDOW", self._close_webpad)
        self._refresh_webpad_qr()
        self._tick_webpad_peers()

    def _refresh_webpad_qr(self):
        """按当前局域网 IP 重画二维码（换 WiFi 后点「刷新」）。"""
        if self.webpad is None or self.webpad_win is None:
            return
        url = self.webpad.join_url()
        self.wp_url.set(url)
        self.wp_token.set("连接码 %s · 端口 %d"
                          % (self.webpad.token, self.webpad.port))
        try:
            matrix = self.webpad.qr_matrix(url)
        except Exception as e:
            self._kvm_log("二维码生成失败：%r" % (e,))
            return
        n = len(matrix)
        quiet, cell = 4, 8
        size = (n + quiet * 2) * cell
        c = self.wp_canvas
        c.configure(width=size, height=size)
        c.delete("all")
        c.create_rectangle(0, 0, size, size, fill="white", outline="white")
        for r, row in enumerate(matrix):
            for col, dark in enumerate(row):
                if dark:
                    x, y = (col + quiet) * cell, (r + quiet) * cell
                    c.create_rectangle(x, y, x + cell, y + cell,
                                       fill="#0b1220", outline="")

    def _copy_webpad_url(self):
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(self.wp_url.get())
            self._kvm_log("已复制网页手柄地址：" + self.wp_url.get())
        except Exception:
            pass

    def _tick_webpad_peers(self):
        win = self.webpad_win
        if win is None or not win.winfo_exists():
            return
        if self.pad is not None:
            peers = self.pad.peers
            if peers:
                parts = []
                for p in peers:
                    tag = "%d 号%s" % (p["i"], "（网页）" if
                                       p.get("source") == "web" else "（APK）")
                    if p.get("addr"):
                        tag += " " + p["addr"]
                    parts.append(tag)
                self.wp_peers.set("在线：" + "、".join(parts))
            else:
                self.wp_peers.set("当前没有手柄在线，扫码即可接入")
        win.after(1000, self._tick_webpad_peers)

    def _close_webpad(self):
        win = self.webpad_win
        self.webpad_win = None
        if win is not None and win.winfo_exists():
            try:
                win.destroy()
            except tk.TclError:
                pass
        if self.webpad is not None:
            try:
                self.webpad.stop()
            except Exception:
                pass
            self.webpad = None
            self._kvm_log("网页手柄服务已停止")

    # ------------------------------------------------------------ 手柄注入

    def _vigem_status(self):
        """虚拟手柄可用性：(ok, 简短状态文字, 详细说明)。

        只做只读检查（找包 + 查驱动服务注册表），不创建设备 —— 真正能不能
        用以 PadServer 构造结果为准（日志里会写）。
        """
        try:
            import importlib.util
            has_pkg = importlib.util.find_spec("vgamepad") is not None
        except Exception:
            has_pkg = False
        if not has_pkg:
            return False, "组件缺失", "vgamepad 包不在，手柄输入走键盘映射"
        try:
            import winreg
            k = winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE,
                               r"SYSTEM\CurrentControlSet\Services\ViGEmBus")
            try:
                winreg.QueryValueEx(k, "ImagePath")
            finally:
                winreg.CloseKey(k)
            return True, "就绪", \
                "虚拟 Xbox 360 手柄：摇杆/扳机/按钮游戏直接可认"
        except OSError:
            return False, "未装驱动", \
                "没检测到 ViGEmBus 驱动，手柄输入走键盘映射（只认键盘的游戏可用）"

    def _refresh_vigem_ui(self):
        """按检测结果更新状态标签和安装按钮（装好了就把按钮藏起来）。"""
        if self.vigem_label is None:
            return
        ok, short, _ = self._vigem_status()
        self.vigem_label.configure(text="虚拟手柄" + short)
        if self.vigem_btn is not None:
            if ok:
                self.vigem_btn.pack_forget()
            else:
                self.vigem_btn.pack(side="left", padx=(8, 0))

    def _on_gp_combo(self, _evt=None):
        """下拉框：显示名 → 值，存盘并重建监听（换后端要重建 PadServer）。"""
        label = self.pad_gp_combo.get()
        for val, lb in self.GP_CHOICES:
            if lb == label:
                self.pad_gp.set(val)
                break
        self._save_config()
        self._sync_pad()

    def _install_vigem(self):
        """一键安装 ViGEmBus 驱动（vgamepad 包里自带 MSI，UAC 提权跑）。"""
        try:
            import vgamepad
            base = os.path.dirname(vgamepad.__file__)
        except ImportError:
            base = ""
        msi = os.path.join(base, "win", "vigem", "install", "x64",
                           "ViGEmBusSetup_x64.msi")
        if not os.path.exists(msi):
            messagebox.showinfo(
                "安装 ViGEmBus",
                "没找到自带的安装包。请手动下载安装：\n"
                "https://github.com/nefarius/ViGEmBus/releases\n"
                "（选 ViGEmBusSetup_x64.msi），装完重启 ShareMouse。")
            return
        import ctypes
        r = ctypes.windll.shell32.ShellExecuteW(
            None, "runas", "msiexec.exe", '/i "%s" /qb' % msi, None, 1)
        if r > 32:
            self._kvm_log("已唤起 ViGEmBus 安装程序（装完重启 ShareMouse 生效）")
            messagebox.showinfo(
                "安装 ViGEmBus",
                "安装程序已启动，请在弹出来的 UAC 窗口点「是」。\n\n"
                "装完后重启 ShareMouse（或重勾一次「允许手机连接」），"
                "手柄注入保持「虚拟 Xbox 手柄」即可，PC 游戏直接能认。")
        else:
            messagebox.showerror(
                "安装 ViGEmBus", "没能启动安装程序（错误码 %d）。\n"
                "也可以手动到上面的官网下载 MSI 安装。" % r)

    def _sync_pad(self):
        """按开关把手机监听拉起来 / 收掉。"""
        self._pad_timer = None
        want = self.pad_on.get()
        if want:
            try:
                port = self._int_or(self.pad_port, DEFAULT_PAD_PORT)
            except ValueError:
                port = DEFAULT_PAD_PORT
            if self.pad is None or self.pad.port != port or \
                    self.pad.pin != self.pad_pin.get().strip() or \
                    self.pad.gamepad_backend != self.pad_gp.get():
                if self.webpad is not None:
                    # 网页手柄抓着旧 PadServer 的手柄位，重建前必须先收掉
                    self._close_webpad()
                if self.pad is not None:
                    self.pad.stop()
                    self.pad = None
                try:
                    self.pad = PadServer(port=port,
                                         pin=self.pad_pin.get().strip(),
                                         gamepad_backend=self.pad_gp.get(),
                                         on_log=self._kvm_log,
                                         on_peer=self._pad_peer)
                    self.pad.start()
                except Exception as e:
                    self._kvm_log("手机控制没能启动：%s" % e)
                    self.pad = None
        else:
            if self.webpad is not None:
                self._close_webpad()
            if self.pad is not None:
                self.pad.stop()
                self.pad = None
                self.pad_peer.set("未连接")
        self.root.after(0, self._save_config)

    # ================================================================ 局域网发现

    def _int_or(self, var, default):
        try:
            return int(var.get() or default)
        except ValueError:
            return default

    def _queue_beacon_sync(self, *_):
        """端口/方位改动后延迟重建信标，避免每敲一个键都去 bind 一次 UDP。"""
        if self._beacon_timer is not None:
            try:
                self.root.after_cancel(self._beacon_timer)
            except Exception:
                pass
        self._beacon_timer = self.root.after(400, self._sync_beacons)

    def _sync_beacons(self):
        """
        维护"待机信标"：软件开着、但还没点启动时，也要能被对方扫到。

        不然就成了鸡生蛋 —— 启动要填对方 IP，而扫描只能扫到已启动的机器。
        有了待机信标，两边只要都打开软件就能互相扫到。

        真正的服务端（ShareServer）自己也会开一个绑在同端口上的
        信标，两者不能并存（Windows 下 UDP 的 SO_REUSEADDR 允许多重绑定，但
        广播包归谁是没保证的），所以某端口一旦有服务在跑就把待机信标让出去。
        """
        self._beacon_timer = None
        want: dict = {}
        if self.standby.get():
            kvm = self._int_or(self.port, DEFAULT_PORT)
            if self.worker is None:
                want[kvm] = ("kvm", {"side": self.server_side.get()}, True)

        for p in list(self._beacons):
            if p not in want:
                try:
                    self._beacons.pop(p).stop()
                except Exception:
                    pass

        for p, (kind, info, standby) in want.items():
            info = dict(info, standby=bool(standby))
            cur = self._beacons.get(p)
            if cur is not None and cur.kind == kind:
                if cur.info != info:
                    cur.info.clear()
                    cur.info.update(info)      # 改标题/待机状态，不用重开
                continue
            if cur is not None:
                cur.stop()
            b = discovery.Beacon(p, kind, info, on_log=self._kvm_log)
            b.start()
            self._beacons[p] = b

    # ================================================================ 通用

    def _load_config(self):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            return {}

    def _save_config(self):
        cfg = {
            "port": int(self.port.get() or DEFAULT_PORT),
            "host": self.host.get(), "server_side": self.server_side.get(),
            "hotkey": self.hotkey.get(),
            "standby": self.standby.get(),
            "pad_on": self.pad_on.get(),
            "pad_port": int(self.pad_port.get() or DEFAULT_PAD_PORT),
            "pad_pin": self.pad_pin.get(),
            "pad_gp": self.pad_gp.get(),
            "webpad_token": self.webpad_token,
        }
        try:
            with open(CONFIG_PATH, "w", encoding="utf-8") as f:
                json.dump(cfg, f, ensure_ascii=False, indent=2)
        except OSError:
            pass

    def on_close(self):
        self.kvm_stop()
        self._close_webpad()
        if self.pad is not None:
            try:
                self.pad.stop()
            except Exception:
                pass
            self.pad = None
        for b in self._beacons.values():
            try:
                b.stop()
            except Exception:
                pass
        self._beacons.clear()
        self.root.destroy()


def main():
    if os.name == "nt":
        win32.set_app_id("ShareMouse.KVM")
    win32.make_dpi_aware()
    root = tk.Tk()
    apply_dark_theme(root)
    App(root)
    root.mainloop()


if __name__ == "__main__":
    main()
