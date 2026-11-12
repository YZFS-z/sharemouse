"""真机诊断：60Hz 心跳命令是否在常驻 su shell 的 stdin 里排队积压。

背景：RootSink 的心跳线程每 16ms 往 su shell 写一条
  printf '\\NNN...' | dd of=<touchDev> bs=24 count=N
但单帧实测约 17ms（fork dd + 写设备）。写 stdin 是「生产」，shell 逐条
执行是「消费」；生产快于消费时命令在管道里无限排队，输入延迟持续累积，
表现就是「游戏里移动越来越不灵敏 / 不跟手」。

本脚本用全 0 的 struct input_event（= 空 SYN_REPORT，内核忽略，不会误触屏幕）
写真实触屏节点，逐帧回显标记，量出每帧的端到端延迟曲线。

用法：
  python host_backpressure_probe.py            # 16ms / 25ms 两组对照
  python host_backpressure_probe.py --busy     # 额外加 CPU 负载模拟游戏
"""
import subprocess
import sys
import threading
import time

FRAME_EVENTS = 4           # SLOT + X + Y + SYN
EVENT_SIZE = 24            # 64 位 struct input_event
ZERO = "\\000" * (FRAME_EVENTS * EVENT_SIZE)
DEV = "/dev/input/event4"  # 小米 2106118C 的 fts 触屏


class Shell:
    def __init__(self):
        self.p = subprocess.Popen(
            ["adb", "shell", "su"], stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
        self.acks = []
        self.ready = []
        self.marks = []          # 所有 SM* 回显标记 (tag, 到达时刻)
        threading.Thread(target=self._reader, daemon=True).start()
        self.cmd("echo SMREADY_9527")
        deadline = time.perf_counter() + 5
        while not self.ready and time.perf_counter() < deadline:
            time.sleep(0.05)
        if not self.ready:
            raise RuntimeError("拿不到 root shell（检查 Magisk 授权）")

    def _reader(self):
        while True:
            try:
                line = self.p.stdout.readline()
            except Exception:
                break
            if not line:
                break
            s = line.decode("utf-8", "replace").strip()
            if s.startswith("SMREADY_9527"):
                self.ready.append(time.perf_counter())
            elif s.startswith("SMACK"):
                try:
                    self.acks.append((int(s[5:]), time.perf_counter()))
                except ValueError:
                    pass
            if s.startswith("SM"):
                self.marks.append((s, time.perf_counter()))

    def cmd(self, s):
        self.p.stdin.write((s + "\n").encode())
        self.p.stdin.flush()

    def close(self):
        try:
            self.cmd("exit")
            self.p.stdin.close()
        except Exception:
            pass
        try:
            self.p.kill()
        except Exception:
            pass


def frame_cmd(seq):
    # 用 ';' 保证 dd 失败也回 ACK，避免探针永久等待
    return ("printf '%s' | dd of=%s bs=%d count=%d 2>/dev/null; echo SMACK%d"
            % (ZERO, DEV, EVENT_SIZE, FRAME_EVENTS, seq))


def run(interval_ms, frames=90, label=""):
    sh = Shell()
    sent = {}
    t0 = time.perf_counter()
    for i in range(frames):
        sent[i] = time.perf_counter()
        sh.cmd(frame_cmd(i))
        time.sleep(interval_ms / 1000.0)
    produced_at = time.perf_counter()
    deadline = produced_at + 20
    while len(sh.acks) < frames and time.perf_counter() < deadline:
        time.sleep(0.05)
    drain_at = time.perf_counter()
    sh.close()

    pairs = [(sent[i], t) for i, t in sh.acks if i in sent]
    lat = [(t - s) * 1000 for s, t in pairs]
    print("\n[%s] 间隔 %dms × %d 帧" % (label, interval_ms, frames))
    print("  生产耗时      : %.0f ms" % ((produced_at - t0) * 1000))
    print("  全部执行完耗时: %.0f ms（含生产结束后的排空 %.0f ms）"
          % ((drain_at - t0) * 1000, (drain_at - produced_at) * 1000))
    print("  收到 ACK      : %d / %d" % (len(sh.acks), frames))
    if lat:
        n = min(10, len(lat))
        print("  首 %d 帧延迟  : %.0f ms" % (n, sum(lat[:n]) / n))
        print("  末 %d 帧延迟  : %.0f ms" % (n, sum(lat[-n:]) / n))
        print("  最大延迟      : %.0f ms" % max(lat))
        print("  实际吞吐      : %.1f 帧/秒" % (len(lat) / (drain_at - t0)))
        verdict = ("积压！延迟随时间线性增长" if len(lat) > 20 and
                   sum(lat[-n:]) / n > sum(lat[:n]) / n + 100
                   else "基本无积压")
        print("  判定          : %s" % verdict)
    return sh.acks


def run_edges(repeat=10):
    """模拟 RootSink.hold() 的按下沿：8 条 sendevent 文本命令（每条 fork 一次）。"""
    sh = Shell()
    t0 = time.perf_counter()
    for i in range(repeat):
        cmd = "".join("sendevent %s 0 0 0;" % DEV for _ in range(8))
        sh.cmd(cmd + " echo SMEDGE%d" % i)
    # Shell 的 reader 只认 SMACK，这里另起一个简单等待：用最后一条 SMACK 兜底
    sh.cmd("echo SMACK999")
    deadline = time.perf_counter() + 15
    while not any(i == 999 for i, _ in sh.acks) and time.perf_counter() < deadline:
        time.sleep(0.05)
    dt = (time.perf_counter() - t0) * 1000
    sh.close()
    print("\n[按下沿] %d 次 × 8 条 sendevent" % repeat)
    print("  总耗时        : %.0f ms" % dt)
    print("  单次按下沿    : %.0f ms（这就是「按下摇杆→手指真正落地」的起始延迟）" % (dt / repeat))
    return dt / repeat


def run_binary_edges(repeat=10):
    """新路径对照：把 8 个沿事件编成一整帧 printf|dd，一次写入。"""
    sh = Shell()
    zero8 = "\\000" * (8 * EVENT_SIZE)
    t0 = time.perf_counter()
    for i in range(repeat):
        sh.cmd("printf '%s' | dd of=%s bs=%d count=8 2>/dev/null; echo SMBEDGE%d"
               % (zero8, DEV, EVENT_SIZE, i))
    sh.cmd("echo SMACK999")
    deadline = time.perf_counter() + 15
    while not any(i == 999 for i, _ in sh.acks) and time.perf_counter() < deadline:
        time.sleep(0.05)
    dt = (time.perf_counter() - t0) * 1000
    sh.close()
    print("\n[按下沿·二进制整帧] %d 次 × 8 事件" % repeat)
    print("  总耗时        : %.0f ms" % dt)
    print("  单次按下沿    : %.0f ms（旧文本 sendevent 是 45ms）" % (dt / repeat))
    return dt / repeat


def run_key_in_heartbeat(frames=96, with_hb=True, label=""):
    """模拟「一边推摇杆(60Hz 心跳)一边按 ABXY」：量 input keyevent 的实际延迟。"""
    sh = Shell()
    key_send = {}
    t0 = time.perf_counter()
    for i in range(frames):
        if with_hb:
            sh.cmd(frame_cmd(i))
        if i % 12 == 6:
            seq = i // 12
            key_send[seq] = time.perf_counter()
            sh.cmd("input keyevent 96; echo SMKEY%d" % seq)
        time.sleep(0.016)
    deadline = time.perf_counter() + 20
    want = len(key_send)
    while time.perf_counter() < deadline:
        got = sum(1 for tag, _ in sh.marks if tag.startswith("SMKEY"))
        if got >= want:
            break
        time.sleep(0.05)
    sh.close()
    lats = []
    for seq, sent in key_send.items():
        tag = "SMKEY%d" % seq
        for t, at in sh.marks:
            if t == tag:
                lats.append((at - sent) * 1000)
                break
    print("\n[%s] %d 次按键，%s" % (label, want, "有 60Hz 心跳" if with_hb else "无心跳(对照)"))
    print("  收到回执      : %d / %d" % (len(lats), want))
    if lats:
        print("  平均延迟      : %.0f ms" % (sum(lats) / len(lats)))
        print("  最大延迟      : %.0f ms" % max(lats))
        print("  逐次延迟(ms)  : %s" % " ".join("%.0f" % v for v in lats))
    return lats


def main():
    busy = "--busy" in sys.argv
    # adb daemon 刚重启时第一次 su 会失败，这里先预热
    subprocess.call(["adb", "devices"], stdout=subprocess.DEVNULL)
    subprocess.call(["adb", "shell", "true"], stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL)
    time.sleep(0.3)
    if busy:
        print("== 加 CPU 负载 ==")
        subprocess.call(["adb", "shell", "su -c 'for i in 1 2 3 4; do (while :; do :; done) & done'"])
        time.sleep(0.5)
    run(16, label="当前实现 16ms")
    run(25, label="对照 25ms")
    run_edges()
    run_binary_edges()
    run_key_in_heartbeat(label="推摇杆时按键", with_hb=True)
    run_key_in_heartbeat(label="空闲时按键", with_hb=False)
    if busy:
        subprocess.call(["adb", "shell", "su -c 'pkill -f \"while :; do :; done\"'"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
