# -*- coding: utf-8 -*-
"""局域网发现：UDP 广播信标（首选）+ TCP 端口扫描（兜底）。

为什么需要两套手段：

ShareServer 的 accept 循环是「新连接直接顶掉旧连接」
（server.py 里 `old.close()`），所以**一次纯 TCP 连接扫描就会把对方正在
进行的会话踢掉**。因此本模块让服务端额外开一个 UDP 信标（UDP 与 TCP 端口
号互不冲突，可以复用同一个数字），扫描时先发广播问一圈，只有信标没应答
（对方是旧版本、或 UDP 被防火墙拦了）才退回 TCP 扫描，并在 UI 上提示风险。
"""

from __future__ import annotations

import ctypes
import json
import socket
import struct
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed

MAGIC_REQ = b"SMWHO"          # 扫描方 -> 广播
MAGIC_REP = b"SMHERE"         # 服务端 -> 单播回复

KVM_PORT = 24800
DEFAULT_PORTS = (KVM_PORT,)

KIND_LABEL = {
    "kvm": "键鼠共享",
    "file": "文件传送",
    "open": "端口开放",
}

SIDE_TEXT = {
    "left": "对方在左边",
    "right": "对方在右边",
    "top": "对方在上边",
    "bottom": "对方在下边",
}


# ---------------------------------------------------------------- 网段信息

def _get_ip_addr_table():
    """用 GetIpAddrTable 拿到每张网卡的 IP 与子网掩码。

    标准库没有跨平台查询掩码的接口，只能直接调 Win32。
    返回 [(ip, mask)]，本机字节序无关的 DWORD 形式已转成点分十进制。
    """
    out = []
    try:
        iphlpapi = ctypes.windll.iphlpapi
    except (AttributeError, OSError):
        return out

    get = iphlpapi.GetIpAddrTable
    get.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong),
                    ctypes.c_int]
    get.restype = ctypes.c_uint32

    size = ctypes.c_ulong(0)
    get(None, ctypes.byref(size), 0)          # 第一次调用只为取缓冲区大小
    if size.value == 0:
        return out
    buf = ctypes.create_string_buffer(size.value)
    if get(buf, ctypes.byref(size), 0) != 0:
        return out

    (n,) = struct.unpack_from("<I", buf, 0)
    for i in range(n):
        off = 4 + i * 24                      # MIB_IPADDRROW = 24 字节
        if off + 24 > size.value:
            break
        addr, _idx, mask = struct.unpack_from("<III", buf, off)
        if not addr:
            continue
        out.append((socket.inet_ntoa(struct.pack("<I", addr)),
                    socket.inet_ntoa(struct.pack("<I", mask))))
    return out


def local_subnets():
    """列出本机可用的局域网网段。

    返回 [{'ip','mask','prefix','network','broadcast','cidr','size'}]。
    过滤掉回环、APIPA（169.254/16，没拿到 DHCP 时的假地址）和无效掩码。
    """
    subs = []
    seen = set()
    for ip, mask in _get_ip_addr_table():
        prefix = bin(struct.unpack("!I", socket.inet_aton(mask))[0]).count("1")
        if prefix <= 0 or prefix >= 32:
            continue
        if ip.startswith("127.") or ip.startswith("169.254."):
            continue
        ip_i = struct.unpack("!I", socket.inet_aton(ip))[0]
        mask_i = struct.unpack("!I", socket.inet_aton(mask))[0]
        net_i = ip_i & mask_i
        bcast_i = net_i | (~mask_i & 0xFFFFFFFF)
        key = (net_i, prefix)
        if key in seen:
            continue
        seen.add(key)
        subs.append({
            "ip": ip,
            "mask": mask,
            "prefix": prefix,
            "network": socket.inet_ntoa(struct.pack("!I", net_i)),
            "broadcast": socket.inet_ntoa(struct.pack("!I", bcast_i)),
            "cidr": "%s/%d" % (socket.inet_ntoa(struct.pack("!I", net_i)),
                               prefix),
            "size": (~mask_i & 0xFFFFFFFF) + 1,
        })
    return subs


def local_ips() -> set:
    """
    本机自己的所有 IPv4 地址（含回环）。

    用来在扫描结果里把**自己**剔掉。这一点比想象中重要：本机也在广播信标，
    也会应答自己的广播，所以列表里必然有自己；一旦把它当成"另一台电脑"填进
    「对方 IP」，本机 client 就会连到本机 server —— 推出去的鼠标被自己立刻
    掐回来（日志刷"双方同时发起控制"）。
    """
    ips = {"127.0.0.1"}
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None,
                                       socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    for ip, _mask in _get_ip_addr_table():
        ips.add(ip)
    return ips


def hosts_of(subnet, cap=1024):
    """枚举网段内所有可分配的主机地址（跳过网络号与广播地址）。"""
    net_i = struct.unpack("!I", socket.inet_aton(subnet["network"]))[0]
    size = subnet["size"]
    if size - 2 > cap:                        # 超大网段只扫前 cap 个
        size = cap + 2
    bcast = net_i + subnet["size"] - 1
    for k in range(1, size - 1):
        h = net_i + k
        if h == bcast:
            continue
        yield socket.inet_ntoa(struct.pack("!I", h))


# ---------------------------------------------------------------- 信标（服务端）

class Beacon:
    """UDP 信标：收到 SMWHO 就回一句自我介绍。

    UDP 与 TCP 的端口空间相互独立，因此可以绑在和 TCP 服务相同的数字上，
    不需要额外占用端口、也不需要改防火墙规则。
    """

    def __init__(self, port: int, kind: str, info: dict | None = None,
                 on_log=None):
        self.port = int(port)
        self.kind = kind
        self.info = dict(info or {})
        self.on_log = on_log or (lambda *a: None)
        # 同一台机器可能有多张网卡（尤其是装了 VMware/VirtualBox 之后），
        # 广播会被回好几次、源 IP 各不相同。带上随机 id 让扫描方能合并。
        self.id = uuid.uuid4().hex[:12]
        self._sock = None
        self._stop = threading.Event()

    def start(self) -> None:
        if self._sock is not None:
            return
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("0.0.0.0", self.port))
        except OSError as e:
            self.on_log("信标未启动（UDP %d 绑定失败：%s）" % (self.port, e))
            return
        self._sock = s
        self._stop.clear()
        threading.Thread(target=self._loop, daemon=True,
                         name="Beacon-%d" % self.port).start()

    def stop(self) -> None:
        self._stop.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None

    def _payload(self) -> bytes:
        obj = {"kind": self.kind, "port": self.port, "id": self.id}
        obj.update(self.info)
        return MAGIC_REP + json.dumps(
            obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")

    def _loop(self) -> None:
        s = self._sock
        while s is not None and not self._stop.is_set():
            try:
                data, addr = s.recvfrom(1024)
            except OSError:
                break
            if not data.startswith(MAGIC_REQ):
                continue
            try:
                s.sendto(self._payload(), addr)
            except OSError:
                pass


# ---------------------------------------------------------------- 信标扫描（首选）

def _rank_ip(ip: str, subnets) -> int:
    """给候选 IP 排优先级：本机网段内的 > 其它 > 回环。

    一台机器有多张网卡时会回复多个源 IP，只有同网段的那个才是能连上的。
    """
    if ip.startswith("127."):
        return 3
    try:
        ip_i = struct.unpack("!I", socket.inet_aton(ip))[0]
    except OSError:
        return 2
    for s in subnets or []:
        try:
            net_i = struct.unpack("!I", socket.inet_aton(s["network"]))[0]
        except OSError:
            continue
        mask_i = (~((1 << (32 - int(s["prefix"]))) - 1)) & 0xFFFFFFFF
        if (ip_i & mask_i) == (net_i & mask_i):
            return 0
    return 1


def _svc_from_beacon(obj) -> dict:
    """把信标回包转成统一的 service 描述。

    standby=1 表示对方只是开着软件、还没点启动（那个端口上没有 TCP 服务）。
    照样列出来，因为扫到 IP 就能填 —— 对方什么时候启动都会自动连上。
    """
    kind = obj.get("kind", "open")
    if kind == "kvm":
        info = SIDE_TEXT.get(obj.get("side", ""), "")
    elif kind == "file":
        info = ""        # 名字已经在 KIND_LABEL 里了，别重复显示
    else:
        info = ""
    if obj.get("standby"):
        info = ("%s（未启动）" % info) if info else "未启动"
    return {"port": int(obj.get("port", 0) or 0), "kind": kind,
            "info": info, "detail": obj}


def udp_discover(ports=DEFAULT_PORTS, timeout: float = 1.2,
                 subnets=None, self_ids=None, exclude_ips=None):
    """广播问一圈，收集信标回复。快（约 1 秒）、且不会打断对方会话。

    同一台机器有多张网卡时会收到多份回复（源 IP 不同），靠信标里的 id 合并，
    并从中挑一个和本机同网段的 IP 作为主地址。

    self_ids / exclude_ips 用来把**本机自己**从结果里剔掉：本机也在广播信标，
    必然收到自己的应答。选中自己等于让本机 client 连本机 server，会直接把
    "鼠标推过去就被弹回来"当成故障，排查起来非常费劲。

    返回 [{'ip','alt_ips','hostname','services':[{'port','kind','info'}]}]
    """
    ports = list(ports)
    subs = subnets if subnets is not None else local_subnets()
    groups: dict[str, dict] = {}
    self_ids = set(self_ids or ())
    exclude_ips = set(exclude_ips) if exclude_ips else set()

    targets = [("255.255.255.255", p) for p in ports]
    for sub in subs:
        for p in ports:
            pair = (sub["broadcast"], p)
            if pair not in targets:
                targets.append(pair)

    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("", 0))
    except OSError:
        return []

    for addr in targets:
        try:
            s.sendto(MAGIC_REQ, addr)
        except OSError:
            pass

    deadline = time.perf_counter() + timeout
    try:
        while True:
            left = deadline - time.perf_counter()
            if left <= 0:
                break
            s.settimeout(left)
            try:
                data, addr = s.recvfrom(2048)
            except (socket.timeout, OSError):
                break
            if not data.startswith(MAGIC_REP):
                continue
            try:
                obj = json.loads(data[len(MAGIC_REP):].decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                continue

            # 自己回给自己的包，直接丢掉
            if addr[0] in exclude_ips or obj.get("id") in self_ids:
                continue

            # 老版本没有 id，只能按 IP 分组
            key = obj.get("id") or ("ip:" + addr[0])
            g = groups.get(key)
            if g is None:
                g = groups[key] = {"ips": [], "services": []}
            if addr[0] not in g["ips"]:
                g["ips"].append(addr[0])
            svc = _svc_from_beacon(obj)
            if all(x["port"] != svc["port"] for x in g["services"]):
                g["services"].append(svc)
    finally:
        s.close()

    out = []
    for g in groups.values():
        ips = sorted(g["ips"], key=lambda i: (_rank_ip(i, subs), _ip_key(i)))
        out.append({
            "ip": ips[0],
            "alt_ips": ips[1:],
            "hostname": resolve_name(ips[0]),
            "services": sorted(g["services"], key=lambda x: x["port"]),
        })
    return sorted(out, key=lambda e: _ip_key(e["ip"]))


# ---------------------------------------------------------------- TCP 端口扫描（兜底）

def _banner(sock, port: int, timeout: float) -> dict:
    """连上之后读一点数据，判断对面到底是不是 ShareMouse。

    accept 之后服务端会主动发一句 hello：
      键鼠共享 -> 行分隔 JSON: {"t":"hello","side":"right",...}
    """
    kind, info = "open", ""
    try:
        sock.settimeout(timeout)
        data = sock.recv(1024)
    except OSError:
        data = b""

    if data.startswith(b"{"):
        try:
            obj = json.loads(data.split(b"\n", 1)[0].decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            obj = {}
        if obj.get("t") == "hello":
            kind = "kvm"
            info = SIDE_TEXT.get(obj.get("side", ""), "")
    return {"port": port, "kind": kind, "info": info}


def _ip_key(ip: str):
    try:
        return struct.unpack("!I", socket.inet_aton(ip))[0]
    except OSError:
        return 0


def resolve_name(ip: str, timeout: float = 0.8) -> str:
    """反查主机名，查不到就返回空串。"""
    try:
        socket.setdefaulttimeout(timeout)
        name = socket.getfqdn(ip)
    except OSError:
        return ""
    finally:
        socket.setdefaulttimeout(None)
    return "" if not name or name == ip else name


def scan_lan(ports=DEFAULT_PORTS, timeout: float = 0.35, workers: int = 192,
             max_hosts: int = 1024, resolve: bool = True,
             subnets=None, progress=None, cancel=None, exclude_ips=None):
    """TCP connect 扫描。

    progress(done, total, found) 会被周期性回调；cancel 是 threading.Event。
    注意：这会真正连上对方端口，可能顶掉对方正在进行的会话，只作兜底用。

    exclude_ips 用于跳过本机自己的地址（理由同 udp_discover）。
    """
    ports = list(ports)
    subs = subnets if subnets is not None else local_subnets()
    exclude_ips = set(exclude_ips) if exclude_ips else set()

    ips: list[str] = []
    seen = set()
    for sub in subs:
        for ip in hosts_of(sub, cap=max_hosts):
            if ip in exclude_ips:
                continue
            if ip not in seen:
                seen.add(ip)
                ips.append(ip)
    total = len(ips)
    if total == 0:
        return []

    results: list[dict] = []
    done = 0

    def check(ip: str):
        if cancel is not None and cancel.is_set():
            return None
        svcs = []
        for p in ports:
            if cancel is not None and cancel.is_set():
                return None
            try:
                s = socket.create_connection((ip, p), timeout=timeout)
            except OSError:
                continue
            try:
                svcs.append(_banner(s, p, timeout))
            finally:
                try:
                    s.close()
                except OSError:
                    pass
        if not svcs:
            return None
        return {"ip": ip,
                "hostname": resolve_name(ip) if resolve else "",
                "services": sorted(svcs, key=lambda x: x["port"])}

    with ThreadPoolExecutor(max_workers=min(workers, total)) as pool:
        futs = {pool.submit(check, ip): ip for ip in ips}
        for fut in as_completed(futs):
            done += 1
            try:
                r = fut.result()
            except Exception:
                r = None
            if r is not None:
                results.append(r)
            if progress is not None and (done % 8 == 0 or done == total):
                progress(done, total, len(results))
            if cancel is not None and cancel.is_set():
                break
    if progress is not None:
        progress(done, total, len(results))
    if cancel is not None and cancel.is_set():
        for f in futs:
            f.cancel()
    return sorted(results, key=lambda e: _ip_key(e["ip"]))


def describe(entry: dict) -> str:
    """把一条扫描结果格式化成列表里显示的一行。"""
    svc = " / ".join(
        "%s(%d)%s" % (KIND_LABEL.get(s["kind"], s["kind"]), s["port"],
                      (" " + s["info"]) if s["info"] else "")
        for s in entry["services"])
    host = entry.get("hostname") or ""
    ip = entry["ip"]
    if entry.get("alt_ips"):
        ip = "%s(+%d)" % (ip, len(entry["alt_ips"]))
    return "%-17s %-22s %s" % (ip, host[:22], svc)
