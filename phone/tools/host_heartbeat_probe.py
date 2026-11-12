"""真机验证：模拟控制端持续左拉左摇杆，量被控端 1 秒内的注入帧数。

用法（adb daemon 重启会清掉 forward，所以 forward 与探测要在同一条 shell 命令里）：
  adb forward tcp:28805 tcp:24805 && python host_heartbeat_probe.py

期望：backend 含「60Hz心跳」，1 秒内 injected 增长约 40~60（本地心跳驱动）；
      旧实现只有 10 左右（完全由网络帧驱动）。松开后应停止增长。
"""
import base64
import json
import os
import socket
import struct
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:28805"


def info():
    with urllib.request.urlopen(BASE + "/api/info", timeout=5) as r:
        return json.load(r)


def control(act, **kw):
    body = json.dumps(dict(act=act, **kw)).encode()
    req = urllib.request.Request(BASE + "/api/control", data=body,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=5) as r:
        return json.load(r)


class WS:
    def __init__(self):
        self.s = socket.create_connection(("127.0.0.1", 28805), 5)
        self.s.settimeout(5)
        key = base64.b64encode(os.urandom(16)).decode()
        req = ("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:28805\r\n"
               "Upgrade: websocket\r\nConnection: Upgrade\r\n"
               "Sec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n" % key)
        self.s.sendall(req.encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            buf += self.s.recv(4096)
        head = buf.split(b"\r\n\r\n", 1)[0].decode(errors="replace")
        if "101" not in head.split("\r\n", 1)[0]:
            raise RuntimeError("WS 握手失败: " + head[:200])

    def send(self, obj):
        data = json.dumps(obj).encode()
        mask = os.urandom(4)
        n = len(data)
        if n < 126:
            hdr = bytes([0x81, 0x80 | n])
        elif n < 65536:
            hdr = bytes([0x81, 0x80 | 126]) + struct.pack(">H", n)
        else:
            hdr = bytes([0x81, 0x80 | 127]) + struct.pack(">Q", n)
        payload = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        self.s.sendall(hdr + mask + payload)

    def recv(self):
        b = self.s.recv(2)
        if len(b) < 2:
            return None
        n = b[1] & 0x7f
        if n == 126:
            n = struct.unpack(">H", self.s.recv(2))[0]
        elif n == 127:
            n = struct.unpack(">Q", self.s.recv(8))[0]
        raw = b""
        while len(raw) < n:
            raw += self.s.recv(n - len(raw))
        try:
            return json.loads(raw.decode())
        except Exception:
            return None

    def close(self):
        try:
            self.s.close()
        except Exception:
            pass


def main():
    st = info()
    print("backend   =", st.get("backend"))
    print("root      =", st.get("root"), st.get("rootMsg"))
    print("touchDev  =", st.get("touchDev"))
    print("mode      =", st.get("mode"), " injected0 =", st.get("injected"))
    token = st.get("token")
    if not token:
        print("FAIL: 拿不到 token")
        return 1
    orig_mode = st.get("mode")
    target_mode = 1
    for a in sys.argv[1:]:
        if a.startswith("--mode="):
            target_mode = int(a.split("=", 1)[1])
    if orig_mode != target_mode:
        control("mode", value=target_mode)
        print("已临时把映射方式切到 %d，原值 = %d" % (target_mode, orig_mode))
    print("本次测试模式 =", target_mode)

    ws = WS()
    ws.send({"type": "join", "role": "controller", "token": token, "name": "hb-probe"})
    print("joined    =", ws.recv())

    zero = dict((k, 0) for k in
                ("a", "b", "x", "y", "up", "down", "left", "right",
                 "l1", "l2", "r1", "r2", "start", "select", "home"))
    held = {"axes": {"lx": -1.0, "ly": 0, "rx": 0, "ry": 0}, "buttons": zero}

    a = info()["injected"]
    ws.send({"type": "input", "state": held, "ts": int(time.time() * 1000)})
    time.sleep(1.0)
    b = info()["injected"]
    # 松开：全零状态
    ws.send({"type": "input", "state": {
        "axes": {"lx": 0, "ly": 0, "rx": 0, "ry": 0}, "buttons": zero},
        "ts": int(time.time() * 1000)})
    time.sleep(0.6)
    c = info()["injected"]
    d = info()["injected"]
    ws.close()
    if orig_mode != target_mode:
        control("mode", value=orig_mode)   # 还原用户原来的映射方式
        print("已还原映射方式 =", orig_mode)

    print("\n按住 1 秒注入帧数 =", b - a, "（旧实现约 10，本次目标 40~60）")
    print("松开后 0.6 秒新增 =", c - b, "（沿事件，应很小）")
    print("再查一次新增     =", d - c, "（心跳应已静默，应为 0）")
    ok = (b - a) >= 30 and (d - c) == 0
    print("\n结果:", "PASS 本地心跳在跑" if ok else "CHECK 未达到预期，看 backend/root 状态")
    return 0 if ok else 2


if __name__ == "__main__":
    sys.exit(main())
