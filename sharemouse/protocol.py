# -*- coding: utf-8 -*-
"""极简的行分隔 JSON 协议。局域网内延迟足够低，可读性优先。"""

from __future__ import annotations

import json
import socket
import threading

DEFAULT_PORT = 24800

# 被控端相对主控端的方位
SIDES = ("left", "right", "top", "bottom")
SIDE_LABELS = {
    "left": "左侧",
    "right": "右侧",
    "top": "上方",
    "bottom": "下方",
}


def encode(obj) -> bytes:
    return (json.dumps(obj, separators=(",", ":"),
                       ensure_ascii=False) + "\n").encode("utf-8")


def decode(line: bytes):
    return json.loads(line.decode("utf-8"))


class Connection:
    """一条 TCP 连接：send 发一个对象，recv 阻塞收一个对象（EOF 返回 None）。"""

    def __init__(self, sock: socket.socket):
        self.sock = sock
        self._buf = b""
        self._lock = threading.Lock()
        try:
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

    def send(self, obj) -> None:
        with self._lock:
            self.sock.sendall(encode(obj))

    def recv(self):
        while b"\n" not in self._buf:
            try:
                chunk = self.sock.recv(65536)
            except (socket.timeout, TimeoutError):
                # 超时不等于断线：socket.timeout 是 OSError 的子类，
                # 必须在这里先拦掉，否则会被下面当成 EOF。
                raise
            except OSError:
                return None
            if not chunk:
                return None
            self._buf += chunk
        line, self._buf = self._buf.split(b"\n", 1)
        try:
            return decode(line)
        except ValueError:
            return None

    def close(self) -> None:
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


def new_server_socket(port: int, backlog: int = 1) -> socket.socket:
    """
    监听端口。

    ⚠ Windows 的 SO_REUSEADDR 和 Linux 不是一个语义：它允许**两个不同的
    socket 绑到同一个端口**（相当于 Linux 的 SO_REUSEPORT），后绑的还会把
    连接抢走。ShareMouse 一台机器上只该有一个实例在跑，否则两个实例的
    client 会同时去连对方，而对方是"新连接顶掉旧连接" —— 两边互相顶，
    日志就永远在"连上 / 断开 / 连上"。

    所以优先用 SO_EXCLUSIVEADDRUSE（Windows 专有）：端口真被别人占着时
    bind 直接失败，把"其实开了两个"变成一条明确的报错，而不是诡异的反复
    重连。它唯一的副作用是端口处于 TIME_WAIT 时也 bind 失败，所以失败后
    回退到 SO_REUSEADDR —— 保证"刚停止又立刻启动"仍然能用。
    """
    return _bind_listen(port, backlog)


def _bind_listen(port: int, backlog: int) -> socket.socket:
    last: OSError | None = None
    for exclusive in (True, False):
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            opt = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
            if exclusive and opt is not None:
                s.setsockopt(socket.SOL_SOCKET, opt, 1)
            else:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("0.0.0.0", port))
            s.listen(backlog)
            return s
        except OSError as e:
            last = e
            try:
                s.close()
            except OSError:
                pass
    raise last                                    # pragma: no cover


def port_conflict(port: int) -> bool:
    """
    端口上是不是已经有另一个程序在监听（= 很可能已经开了一个 ShareMouse）。

    用独占方式试探：能独占就说明没冲突（试完立刻关掉）。注意端口若处于
    TIME_WAIT 也会失败，所以结论只能当"疑似"，提示语要留余地。
    """
    opt = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        if opt is not None:
            try:
                s.setsockopt(socket.SOL_SOCKET, opt, 1)
            except OSError:
                pass
        s.bind(("0.0.0.0", int(port)))
        return False
    except OSError:
        return True
    finally:
        try:
            s.close()
        except OSError:
            pass


def connect(host: str, port: int, timeout: float = 3.0) -> socket.socket:
    s = socket.create_connection((host, port), timeout=timeout)
    # create_connection 会把 timeout 留在 socket 上，之后每次 recv 都只有
    # timeout 秒。而 socket.timeout 是 OSError 的子类，一旦被当成"断线"
    # 处理，连接就会每隔 timeout 秒重连一次 —— 表现为控制权被反复收回。
    # 这里连接成功后改回阻塞模式，超时只用于建立连接这一步。
    s.settimeout(None)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    return s


def local_ipv4():
    """列出本机在局域网里可用的 IPv4 地址。"""
    ips = []
    try:
        hostname = socket.gethostname()
        for info in socket.gethostbyname_ex(hostname)[2]:
            if info not in ips:
                ips.append(info)
    except OSError:
        pass
    # 用 UDP 探针拿到实际出网网卡地址（不需要真的发包）
    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        probe.connect(("10.255.255.255", 1))
        ip = probe.getsockname()[0]
        probe.close()
        if ip and ip not in ips:
            ips.insert(0, ip)
    except OSError:
        pass
    return ips


def clamp(v, lo, hi):
    return lo if v < lo else (hi if v > hi else v)


def clamp01(v):
    return clamp(v, 0.0, 1.0)
