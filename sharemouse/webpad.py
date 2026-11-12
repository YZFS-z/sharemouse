# -*- coding: utf-8 -*-
"""
网页手柄：手机浏览器扫码就能控制这台电脑（免装 APK）。

前端是 MobiPad 的 PWA 手柄页（webpad_web/），协议原样复用：

    ws://<ip>:<port>/ws
      → {"type":"join","role":"controller","token":"..."}
      ← {"type":"joined","index":1,"color":"#..","hostOnline":true,...}
      → {"type":"input","state":{"axes":{lx,ly,rx,ry},"buttons":{a:1,...}}}
      → {"type":"ping","t":...}   ← {"type":"pong","t":...}

本模块把 input 的 axes/buttons 翻译成 ShareMouse 已有的 GamepadMapper
调用，并通过 PadServer.claim() 占一个手柄位 —— 于是扫码进来的浏览器
手机和装了 APK 的手机**共享 1~4 号手柄位**，都能拿到独立的虚拟 Xbox
360 手柄（没装驱动就降级键盘映射），多人游戏各玩各的。

为什么手写 WebSocket：不想为这么点事把 aiohttp / websockets 拖进 exe。
标准库实现「握手 + 帧解析（客户端掩码）」约 100 行，打包零负担。
"""

from __future__ import annotations

import base64
import hashlib
import json
import mimetypes
import os
import secrets
import socket
import struct
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from .protocol import local_ipv4

DEFAULT_WEBPAD_PORT = 24804
_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_COLORS = ("#4da3ff", "#ff7a59", "#52d3a4", "#c58bff")

# MobiPad 前端按钮名 → ShareMouse / XUSB 按钮名。
# l2/r2 在网页上是普通按钮，进 X360 后走扳机轴（GamepadMapper 里处理）。
BUTTON_MAP = {
    "a": "a", "b": "b", "x": "x", "y": "y",
    "up": "du", "down": "dd", "left": "dl", "right": "dr",
    "l1": "lb", "l2": "lt", "r1": "rb", "r2": "rt",
    "start": "start", "select": "back", "home": "home",
}

# 扫码后落地的页面：这些路径都直接给手柄页（二维码里带 token，
# 前端 JS 自己从 URL 取出来在 join 时发上来）。
_PAGE_ALIASES = {"/", "/c", "/index.html", "/controller.html"}


def _f(v, lo=-1.0, hi=1.0):
    try:
        x = float(v)
    except (TypeError, ValueError):
        return 0.0
    if x != x:                      # NaN
        return 0.0
    return lo if x < lo else (hi if x > hi else x)


# ---------------------------------------------------------------- WebSocket 帧

def _ws_accept(key: str) -> str:
    raw = hashlib.sha1((key + _WS_GUID).encode("ascii")).digest()
    return base64.b64encode(raw).decode("ascii")


def _ws_recv(rfile):
    """读一帧 → (opcode, payload)；连接结束返回 None。

    客户端帧按 RFC 6455 必须带掩码；长度支持 7/16/64 位三种。
    前端发的都是不分片的小 JSON，这里保留分片拼装能力以防万一。
    """
    hdr = rfile.read(2)
    if len(hdr) < 2:
        return None
    b1, b2 = hdr[0], hdr[1]
    fin = bool(b1 & 0x80)
    opcode = b1 & 0x0F
    masked = bool(b2 & 0x80)
    n = b2 & 0x7F
    if n == 126:
        ext = rfile.read(2)
        if len(ext) < 2:
            return None
        n = struct.unpack(">H", ext)[0]
    elif n == 127:
        ext = rfile.read(8)
        if len(ext) < 8:
            return None
        n = struct.unpack(">Q", ext)[0]
    if n > 1 << 20:                 # 别让畸形帧吃掉内存
        return None
    mask = rfile.read(4) if masked else None
    if mask is not None and len(mask) < 4:
        return None
    data = rfile.read(n)
    if len(data) < n:
        return None
    if mask:
        data = bytes(c ^ mask[i & 3] for i, c in enumerate(data))
    return (opcode, data, fin)


def _ws_send(wfile, payload: bytes, opcode: int = 0x1) -> None:
    head = bytearray([0x80 | opcode])
    n = len(payload)
    if n < 126:
        head.append(n)
    elif n < 65536:
        head.append(126)
        head += struct.pack(">H", n)
    else:
        head.append(127)
        head += struct.pack(">Q", n)
    wfile.write(bytes(head) + payload)
    wfile.flush()


def _ws_json(wfile, obj) -> None:
    _ws_send(wfile, json.dumps(obj, ensure_ascii=False,
                               separators=(",", ":")).encode("utf-8"))


class _WebConn:
    """给 _Session 用的轻量连接视图：只需 .sock 和 .close()。

    WebSocket 的收发走 BaseHTTPRequestHandler 的 rfile/wfile，这里只
    负责让 PadServer 拿到对端 IP 显示、并在 stop 时能关掉 socket。
    """

    __slots__ = ("sock",)

    def __init__(self, sock):
        self.sock = sock

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


# ---------------------------------------------------------------- HTTP / WS

class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "ShareMouseWebPad/1.0"

    def log_message(self, *_args):
        pass                       # 别把每次静态文件请求刷进控制台

    def handle(self):
        """WebSocket 会话结束后浏览器会直接断 socket，别把连接重置
        当成异常堆栈打到 stderr（不影响功能，但日志很吵）。"""
        try:
            super().handle()
        except (ConnectionError, OSError):
            self.close_connection = True

    # ------------------------------------------------------------ 路由

    def do_GET(self):
        web = self.server.web
        path = urlsplit(self.path).path
        if path == "/ws" and \
                self.headers.get("Upgrade", "").lower() == "websocket":
            return self._websocket(web)
        if path in _PAGE_ALIASES:
            return self._file(web, "/controller.html")
        if path == "/api/info":
            return self._json({
                "app": "ShareMouse", "port": web.port,
                "online": len(web.pad.peers), "max": 4,
            })
        return self._file(web, path)

    def do_HEAD(self):
        web = self.server.web
        path = urlsplit(self.path).path
        full = web.static_path(path if path not in _PAGE_ALIASES
                               else "/controller.html")
        if not full:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", self._mime(full))
        self.send_header("Content-Length", str(os.path.getsize(full)))
        self.end_headers()

    @staticmethod
    def _mime(path):
        mt = mimetypes.guess_type(path)[0] or "application/octet-stream"
        if mt.startswith("text/") or mt in ("application/javascript",
                                            "application/json"):
            mt += "; charset=utf-8"
        return mt

    def _json(self, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _file(self, web, path):
        full = web.static_path(path)
        if not full:
            self.send_error(404)
            return
        try:
            with open(full, "rb") as f:
                data = f.read()
        except OSError:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", self._mime(full))
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(data)

    # ------------------------------------------------------------ 升级

    def _websocket(self, web):
        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            self.send_error(400, "Missing Sec-WebSocket-Key")
            return
        # 防跨站 WebSocket 劫持：只接受从本服务页面发起的连接。
        # 手机浏览器扫码打开的就是 http://<ip>:<port>/，Origin 与 Host 相同。
        origin = self.headers.get("Origin")
        if origin and urlsplit(origin).netloc != self.headers.get("Host", ""):
            self.send_error(403, "Bad Origin")
            return
        try:
            self.wfile.write((
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                "Sec-WebSocket-Accept: %s\r\n\r\n" % _ws_accept(key)
            ).encode("ascii"))
            self.wfile.flush()
        except OSError:
            return
        web._sockets.add(self.connection)
        try:
            web._serve_ws(self.rfile, self.wfile, self.connection,
                          self.client_address)
        finally:
            # 会话结束：别再让 handle_one_request 去读下一个 HTTP 请求，
            # 浏览器这时已经把 socket 关了。
            self.close_connection = True
            web._sockets.discard(self.connection)


# ---------------------------------------------------------------- 服务主体

class WebPadServer:
    """网页手柄服务：静态 PWA + WebSocket，把输入喂进 PadServer 手柄位。"""

    def __init__(self, pad, port: int = DEFAULT_WEBPAD_PORT,
                 on_log=None, token: str | None = None, web_dir=None):
        self.pad = pad
        self.port = int(port)
        self.on_log = on_log or (lambda *_a: None)
        # 一次性 token：二维码 / 网址里带着它，同网段的人没扫码就进不来
        self.token = token or secrets.token_hex(3).upper()
        self.web_dir = web_dir or self._default_web_dir()
        self._httpd = None
        self._thread: threading.Thread | None = None
        self._sockets: set = set()
        self._stop = threading.Event()

    @staticmethod
    def _default_web_dir():
        # PyInstaller onefile：静态页被打进 _MEIPASS（应用根目录是 exe
        # 所在目录，那边没有 webpad_web）；源码运行时则是项目根目录。
        base = getattr(sys, "_MEIPASS", None)
        if base:
            return os.path.join(base, "webpad_web")
        return os.path.join(
            os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
            "webpad_web")

    # ------------------------------------------------------------ 生命周期

    def start(self):
        if self._httpd is not None:
            return
        self._stop.clear()
        httpd = ThreadingHTTPServer(("0.0.0.0", self.port), _Handler)
        httpd.daemon_threads = True
        httpd.web = self
        self._httpd = httpd
        self._thread = threading.Thread(target=httpd.serve_forever,
                                        kwargs={"poll_interval": 0.2},
                                        daemon=True, name="WebPad-http")
        self._thread.start()
        self.on_log("网页手柄：已在端口 %d 上提供服务（扫码或打开 %s）"
                    % (self.port, self.join_url()))

    def stop(self):
        self._stop.set()
        for s in list(self._sockets):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                s.close()
            except OSError:
                pass
        self._sockets.clear()
        if self._httpd is not None:
            try:
                self._httpd.shutdown()
                self._httpd.server_close()
            except Exception:
                pass
            self._httpd = None
        self._thread = None
        self.on_log("网页手柄：已停止")

    @property
    def running(self):
        return self._httpd is not None

    # ------------------------------------------------------------ 地址 / 二维码

    def join_url(self, ip=None):
        if not ip:
            ips = local_ipv4()
            ip = ips[0] if ips else "127.0.0.1"
        return "http://%s:%d/?t=%s" % (ip, self.port, self.token)

    def qr_matrix(self, url=None):
        """二维码黑白矩阵（True＝黑块），给 tkinter Canvas 直接画。"""
        import segno
        qr = segno.make(url or self.join_url(), error="m")
        return [[bool(v) for v in row] for row in qr.matrix]

    def static_path(self, url_path):
        """把 URL 路径映射到 webpad_web/ 下的真实文件，挡住 ../ 穿越。"""
        rel = (url_path or "").lstrip("/").replace("\\", "/")
        if rel.startswith(".") or ".." in rel.split("/"):
            return None
        full = os.path.normpath(os.path.join(self.web_dir, rel))
        root = os.path.normpath(self.web_dir)
        if not (full == root or full.startswith(root + os.sep)):
            return None
        return full if os.path.isfile(full) else None

    # ------------------------------------------------------------ WS 会话

    def _serve_ws(self, rfile, wfile, sock, addr):
        session = None
        last_buttons = {}
        frag = bytearray()
        frag_opcode = 0
        try:
            while not self._stop.is_set():
                frame = _ws_recv(rfile)
                if frame is None:
                    break
                opcode, data, fin = frame
                if opcode == 0x8:            # close
                    break
                if opcode == 0x9:            # ping → pong
                    _ws_send(wfile, data, opcode=0xA)
                    continue
                if opcode == 0x0:            # continuation
                    frag += data
                    if fin:
                        opcode, data, fin = frag_opcode, bytes(frag), True
                        frag.clear()
                    else:
                        continue
                elif not fin:                # 分片起始帧
                    frag = bytearray(data)
                    frag_opcode = opcode
                    continue
                if opcode != 0x1:            # 只处理文本
                    continue
                try:
                    msg = json.loads(data.decode("utf-8"))
                except (UnicodeDecodeError, ValueError):
                    continue
                if not isinstance(msg, dict):
                    continue

                # 触控板 / 键盘视图发的是 ShareMouse 原生指令（{"t": ...}），
                # 直接交给 PadServer 统一分发：移动鼠标、按键、滚轮、打字、
                # 甚至 ax/gp 手柄消息都走这条，和装了 APK 的手机完全等价。
                # 注意 MobiPad 的 ping 也带 "t"（时间戳），所以必须同时
                # 要求没有 "type" 字段，否则 ping 会被这里吃掉、pong 不发。
                if "type" not in msg and "t" in msg:
                    if session is not None:
                        self.pad._handle(msg, session)
                    continue

                t = msg.get("type")
                if t == "join":
                    if session is not None:
                        continue
                    if str(msg.get("token", "")).upper() != self.token:
                        _ws_json(wfile, {
                            "type": "error",
                            "message": "连接码不对或已失效，请重新扫电脑上的二维码",
                        })
                        break
                    session = self.pad.claim(_WebConn(sock), "web",
                                             authed=True)
                    if session is None:
                        _ws_json(wfile, {"type": "error",
                                         "message": "手柄位已满（最多 4 台）"})
                        break
                    idx = session.index
                    _ws_json(wfile, {
                        "type": "joined", "index": idx, "room": "SM",
                        "name": "手柄 %d" % idx,
                        "color": _COLORS[(idx - 1) % len(_COLORS)],
                        "hostOnline": True,
                    })
                    self.on_log("网页手柄已连接：%s:%d（%d 号手柄）"
                                % (addr[0], addr[1], idx))
                    self.pad._notify_peer()
                    continue

                if session is None:
                    continue                 # 没 join 就发别的，忽略
                if t == "ping":
                    _ws_json(wfile, {"type": "pong", "t": msg.get("t")})
                elif t == "rtt":
                    pass                     # 延迟展示留给网页自己
                elif t == "input":
                    self._apply_input(session, msg.get("state") or {},
                                      last_buttons)
                elif t == "rename":
                    _ws_json(wfile, {"type": "renamed",
                                     "name": str(msg.get("name", ""))[:12]})
        except (OSError, ValueError):
            pass
        finally:
            if session is not None:
                try:
                    self.pad.release(session)
                except Exception:
                    pass
            try:
                _ws_send(wfile, b"", opcode=0x8)
            except OSError:
                pass

    @staticmethod
    def _apply_input(session, state, last_buttons):
        """MobiPad 的 axes/buttons → ShareMouse 的 GamepadMapper。

        按钮只在「0↔1 变化时」注入（按下/抬起各一次），轴值每帧透传；
        y 方向两边约定一致（手机屏幕下为正），XUSB 的取反由 mapper 做。
        """
        gp = session.gamepad
        axes = state.get("axes") or {}
        gp.axis(0, _f(axes.get("lx")), _f(axes.get("ly")))
        gp.axis(1, _f(axes.get("rx")), _f(axes.get("ry")))
        buttons = state.get("buttons") or {}
        for src, dst in BUTTON_MAP.items():
            cur = 1 if buttons.get(src) else 0
            if cur != last_buttons.get(src, 0):
                gp.button(dst, cur == 1)
                last_buttons[src] = cur
