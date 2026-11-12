"""真机诊断：按钮「按下沿」在哪一层丢。

模拟控制端连续点 N 次 A 键（每次 down 帧 + 60ms + up 帧），
用 /api/info 的 injected 增量看被控端实际产生了多少次注入命令。

预期（不推摇杆，心跳静默）：
  mode=1 触摸坐标：每次点击 ≈ 2（按下沿 1 条批次 + 抬起沿 1 条批次）
  mode=2 手柄按键：每次点击 ≈ 1（一次 input keyevent，抬手不注入）
若明显小于预期，说明按下沿在被控端被吞；若符合，问题在控制端或游戏不认事件。

用法：
  adb forward tcp:28805 tcp:24805 && python host_button_probe.py --mode=2 --n=20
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
KEYS = ("a", "b", "x", "y", "up", "down", "left", "right",
        "l1", "l2", "r1", "r2", "start", "select", "home")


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
        if "101" not in buf.split(b"\r\n\r\n", 1)[0].decode(errors="replace").split("\r\n", 1)[0]:
            raise RuntimeError("WS 握手失败")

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
        self.s.sendall(hdr + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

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


def frame(keys_down):
    btns = dict((k, 1 if k in keys_down else 0) for k in KEYS)
    return {"type": "input",
            "state": {"axes": {"lx": 0, "ly": 0, "rx": 0, "ry": 0},
                      "buttons": btns},
            "ts": int(time.time() * 1000)}


def run(ws, n, hold_ms, gap_ms, label):
    sa = info()
    a, ab = sa["injected"], sa.get("buttonDowns", 0)
    t0 = time.time()
    for _ in range(n):
        ws.send(frame(["a"]))
        time.sleep(hold_ms / 1000.0)
        ws.send(frame([]))
        time.sleep(gap_ms / 1000.0)
    time.sleep(0.3)                 # 等最后一批命令落地
    sb = info()
    b, bb = sb["injected"], sb.get("buttonDowns", 0)
    dt = time.time() - t0
    print("  %-8s %2d 次点击 → 按下沿 %2d/%2d，injected +%3d (%.1f 次/点击, %.1fs)"
          % (label, n, bb - ab, n, b - a, (b - a) / float(n), dt))
    return b - a


def main():
    opt = dict((a.split("=", 1)[0], a.split("=", 1)[1])
               for a in sys.argv[1:] if a.startswith("--") and "=" in a)
    mode = int(opt.get("--mode", "2"))
    n = int(opt.get("--n", "20"))
    st = info()
    orig = st.get("mode")
    token = st.get("token")
    print("backend =", st.get("backend"), " 当前 mode =", orig)
    if orig != mode:
        control("mode", value=mode)
        print("临时切到 mode =", mode)
    ws = WS()
    ws.send({"type": "join", "role": "controller", "token": token, "name": "btn-probe"})
    ws.recv()

    print("\n--- 正常点击（按下 60ms / 间隔 60ms）---")
    run(ws, n, 60, 60, "单点")
    print("\n--- 快速连点（按下 20ms / 间隔 20ms）---")
    run(ws, n, 20, 20, "连点")

    ws.send(frame([]))
    ws.close()
    if orig != mode:
        control("mode", value=orig)
        print("\n已还原 mode =", orig)
    return 0


if __name__ == "__main__":
    sys.exit(main())
