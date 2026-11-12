# -*- coding: utf-8 -*-
"""局域网发现模块的端到端测试。

    .venv\\Scripts\\python.exe test_discovery.py
"""

import json
import os
import socket
import struct
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from sharemouse import discovery                      # noqa: E402
from sharemouse.protocol import (                     # noqa: E402
    Connection, encode, new_server_socket,
)
from sharemouse.server import ShareServer             # noqa: E402

TAG_CONTROL = b"C"


def framed_send_json(sock, tag, obj):
    """分帧发送一帧 [4B 长度][tag][JSON]（旧流转协议的写法，留着喂扫描器）。"""
    payload = json.dumps(obj, separators=(",", ":"),
                         ensure_ascii=False).encode("utf-8")
    sock.sendall(struct.pack("!I", len(payload) + 1) + tag + payload)

PASSED = FAILED = 0


def check(name, cond, extra=""):
    global PASSED, FAILED
    if cond:
        PASSED += 1
        print("[PASS]", name, extra)
    else:
        FAILED += 1
        print("[FAIL]", name, extra)


def serve_kvm(port, stop_after=None):
    """模拟主控端：accept 后立刻发一句行分隔 JSON hello。"""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", port))
    srv.listen(8)

    def loop():
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                return
            try:
                c.sendall(encode({"t": "hello", "side": "right",
                                  "screen": [1920, 1080]}))
            except OSError:
                pass
            threading.Thread(target=lambda s=c: (time.sleep(0.5),
                                                 s.close()),
                             daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()
    return srv


def serve_framed(port):
    """模拟旧「窗口流转」的分帧协议服务端：accept 后发 [4B 长度][b'C'][JSON]。

    流转功能已移除，扫描器不再识别这种 banner —— 它应该被判成普通开放端口。
    """
    srv = new_server_socket(port)

    def loop():
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                return
            try:
                framed_send_json(c, TAG_CONTROL,
                                 {"t": "hello", "title": "测试窗口",
                                  "w": 800, "h": 600})
            except OSError:
                pass
            threading.Thread(target=lambda s=c: (time.sleep(0.5),
                                                 s.close()),
                             daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()
    return srv


def serve_dumb(port):
    """开了端口但一句话不说 —— 应该被识别成 'open' 而不是 ShareMouse。"""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", port))
    srv.listen(8)

    def loop():
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                return
            threading.Thread(target=lambda s=c: (time.sleep(0.5),
                                                 s.close()),
                             daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()
    return srv


LOOPBACK_NET = {
    "ip": "127.0.0.1",
    "mask": "255.255.255.0",
    "prefix": 24,
    "network": "127.0.0.0",
    "broadcast": "127.0.0.255",
    "cidr": "127.0.0.0/24",
    "size": 256,
}

print("=" * 60)
print("局域网发现测试")
print("=" * 60)

# ---- 1. 网段枚举 ----
subs = discovery.local_subnets()
check("检测到局域网网段", len(subs) > 0,
      " / ".join(s["cidr"] for s in subs))
if subs:
    s0 = subs[0]
    check("网段字段完整",
          all(k in s0 for k in ("ip", "mask", "prefix", "network",
                                "broadcast", "cidr", "size")),
          str(s0["cidr"]))
    check("掩码位数合理", 0 < s0["prefix"] < 32, "/%d" % s0["prefix"])

# ---- 2. hosts_of 跳过网络号与广播地址 ----
hosts = list(discovery.hosts_of(LOOPBACK_NET))
check("hosts_of 不含网络号", "127.0.0.0" not in hosts)
check("hosts_of 不含广播地址", "127.0.0.255" not in hosts)
check("hosts_of 数量正确", len(hosts) == 254, "%d 个" % len(hosts))
check("hosts_of 包含 .1", "127.0.0.1" in hosts)

# ---- 3. UDP 信标能被扫到 ----
beacon = discovery.Beacon(24891, "kvm", {"side": "left", "screen": [1366, 768]})
beacon.start()
time.sleep(0.3)
found = discovery.udp_discover([24891], timeout=1.5)
check("UDP 广播发现信标", len(found) >= 1,
      "%d 台" % len(found))
if found:
    svc = found[0]["services"][0]
    check("信标类型正确", svc["kind"] == "kvm", str(svc))
    check("信标带方位信息", svc["info"] == "对方在左边", svc.get("info", ""))
beacon.stop()

# 关掉信标后就不该再被找到
time.sleep(0.2)
check("停止信标后不再应答",
      len(discovery.udp_discover([24891], timeout=0.8)) == 0)

# ---- 4. 真实 ShareServer 会带信标 ----
srv = ShareServer(port=24892, side="right", hotkey="ctrl+alt+s")
try:
    srv.start()
    time.sleep(0.4)
    got = discovery.udp_discover([24892], timeout=1.5)
    check("真实主控端可被发现", len(got) >= 1, "%d 台" % len(got))
    if got:
        kinds = [s["kind"] for s in got[0]["services"]]
        check("主控端标识为 kvm", "kvm" in kinds, str(kinds))
finally:
    srv.stop()

# ---- 5. TCP 扫描兜底：能区分端口类型 ----
k = serve_kvm(24893)
f = serve_framed(24894)
d = serve_dumb(24895)
time.sleep(0.3)
try:
    res = discovery.scan_lan([24893, 24894, 24895], timeout=0.25,
                             workers=128, resolve=False,
                             subnets=[LOOPBACK_NET])
    by_ip = {r["ip"]: r for r in res}
    hit = by_ip.get("127.0.0.1")
    check("TCP 扫描发现本机", hit is not None, "%d 台" % len(res))
    if hit:
        kinds = {s["port"]: s["kind"] for s in hit["services"]}
        check("识别键鼠共享端口", kinds.get(24893) == "kvm", str(kinds))
        check("旧流转分帧端口判为普通开放端口",
              kinds.get(24894) == "open", str(kinds))
        check("无 banner 判为普通开放端口",
              kinds.get(24895) == "open", str(kinds))
        check("键鼠端口带方位信息",
              any(s["port"] == 24893 and "右边" in s["info"]
                  for s in hit["services"]))
finally:
    for s in (k, f, d):
        try:
            s.close()
        except OSError:
            pass

# ---- 6. 取消 ----
cancel = threading.Event()
seen = []

def prog(done, total, n):
    seen.append(done)
    if done >= 40:
        cancel.set()

t0 = time.perf_counter()
discovery.scan_lan([24899], timeout=0.2, workers=64, resolve=False,
                   subnets=[LOOPBACK_NET], progress=prog, cancel=cancel)
check("可中途取消扫描", cancel.is_set(),
      "用时 %.1fs，扫到 %d 个就停" % (time.perf_counter() - t0, max(seen or [0])))
check("取消后提前返回", (time.perf_counter() - t0) < 20)

# ---- 6b. 扫描结果里绝不能出现本机自己 ----
#
# 本机也在广播信标，必然收到自己的应答。把它当成"另一台电脑"填进「对方 IP」
# 就会变成"本机 client 连本机 server"：鼠标一推到边缘就被自己接住并弹回，
# 日志刷「双方同时发起控制」，而用户只会觉得"跨屏坏了"。
own = discovery.local_ips()
check("local_ips 至少含回环地址", "127.0.0.1" in own, "%d 个地址" % len(own))

beacon = discovery.Beacon(24877, "kvm", {"side": "right"})
beacon.start()
time.sleep(0.3)
try:
    raw = discovery.udp_discover((24877,), timeout=1.2)
    filt = discovery.udp_discover((24877,), timeout=1.2,
                                  self_ids={beacon.id},
                                  exclude_ips=discovery.local_ips())
finally:
    beacon.stop()
check("自己的信标本来是能被扫到的（对照组）", len(raw) >= 1,
      "%d 条" % len(raw))
check("传 self_ids/exclude_ips 后自己被剃掉", len(filt) == 0,
      "%d 条" % len(filt))

# TCP 兜底扫描同样要跳过本机地址
k = serve_kvm(24896)
time.sleep(0.2)
try:
    hit = discovery.scan_lan([24896], timeout=0.25, workers=64,
                             resolve=False, subnets=[LOOPBACK_NET])
    skip = discovery.scan_lan([24896], timeout=0.25, workers=64,
                              resolve=False, subnets=[LOOPBACK_NET],
                              exclude_ips={"127.0.0.1"})
finally:
    k.close()
check("TCP 扫描能发现本机（对照组）",
      any(r["ip"] == "127.0.0.1" for r in hit), "%d 台" % len(hit))
check("TCP 扫描跳过 exclude_ips",
      not any(r["ip"] == "127.0.0.1" for r in skip), "%d 台" % len(skip))

# ---- 7. 展示格式 ----
line = discovery.describe({"ip": "192.168.1.7", "hostname": "DESKTOP-A",
                           "services": [{"port": 24800, "kind": "kvm",
                                         "info": "对方在右边"}]})
check("结果行格式", line.startswith("192.168.1.7") and "键鼠共享(24800)" in line,
      repr(line))

print("=" * 60)
print("PASS %d / FAIL %d" % (PASSED, FAILED))
print("=" * 60)
sys.exit(1 if FAILED else 0)
