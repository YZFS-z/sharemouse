"""真机诊断：MODE_PAD（内核虚拟蓝牙手柄）端到端。

流程：切 mode=3 → 设备端后台抓 getevent → 两个 WebSocket 控制端同时发帧
→ 读 /api/info 的 uhidPads → dumpsys input 看设备类别 → 统计内核事件。
验证的是「网页输入 → Java → /dev/uhid helper → 内核 /dev/input/eventN」全链路，
不是应用层的注入计数。

用法：adb forward tcp:28805 tcp:24805 && python host_uhid_probe.py
"""
import json
import os
import re
import subprocess
import sys
import time

from host_button_probe import WS, info, control, KEYS

EV_SCRIPT = "/sdcard/sm_uhid_ev.sh"
EV_LOG = "/sdcard/sm_uhid_ev.log"


def adb(script):
    """adb shell 只接一整条命令串，避免管道/引号被宿主 shell 拆开。"""
    return subprocess.run(["adb", "shell", script],
                          capture_output=True, text=True, timeout=30).stdout


def state(lx=0, ly=0, rx=0, ry=0, down=()):
    return {
        "type": "input",
        "state": {
            "axes": {"lx": lx, "ly": ly, "rx": rx, "ry": ry},
            "buttons": dict((k, 1 if k in down else 0) for k in KEYS),
        },
        "ts": int(time.time() * 1000),
    }


def install_ev_script():
    body = ("#!/system/bin/sh\n"
            ": > %s\n"
            "getevent -l -c 160 >> %s 2>&1 &\n"
            "GP=$!\n"
            "sleep 5\n"
            "kill $GP 2>/dev/null\n"
            "echo EVDUMP_DONE >> %s\n" % (EV_LOG, EV_LOG, EV_LOG))
    tmp = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sm_uhid_ev.sh")
    with open(tmp, "w", newline="\n") as f:
        f.write(body)
    subprocess.run(["adb", "push", tmp, "//sdcard/sm_uhid_ev.sh"],
                   capture_output=True, check=True)
    os.remove(tmp)


def main():
    st = info()
    orig = st.get("mode")
    token = st.get("token")
    print("初始：mode=%s backend=%s uhidReady=%s uhid=%s"
          % (orig, st.get("backend"), st.get("uhidReady"), st.get("uhid")))
    if not st.get("uhidReady"):
        print("!! 内核 UHID 不可用，先检查 root / /dev/uhid")
        return 2

    if orig != 3:
        control("mode", value=3)
        print("已切到 mode=3 实体手柄")
        time.sleep(0.6)

    install_ev_script()
    grab = subprocess.Popen(["adb", "shell", "su", "-c", "sh " + EV_SCRIPT],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(0.6)

    pads = []
    try:
        for _ in range(2):
            w = WS()
            w.send({"type": "join", "role": "controller",
                    "token": token, "name": "uhid-probe"})
            reply = w.recv()
            pads.append((w, reply))
        print("两个控制端已加入：", [r for _w, r in pads])

        # 交替状态，保证每一帧内核都产生可观察的轴 / 按键事件
        for i in range(28):
            even = (i % 2 == 0)
            pads[0][0].send(state(lx=-1 if even else 1, ly=0,
                                  down=("a", "up") if even else ()))
            pads[1][0].send(state(rx=-1 if even else 1, ry=0,
                                  down=("b", "r2") if even else ()))
            time.sleep(0.055)
        for w, _r in pads:
            w.send(state())
        time.sleep(0.35)

        live = info()
        print("\n=== 运行中 /api/info ===")
        print("  mode=%s  uhid=%s  uhidPads=%s  injected=%s"
              % (live.get("mode"), live.get("uhid"),
                 live.get("uhidPads"), live.get("injected")))

        print("\n=== dumpsys input（虚拟手柄）===")
        dump = adb("su -c 'dumpsys input'")
        for line in dump.splitlines():
            if re.search(r"ShareMouse Gamepad|Classes:|ControllerNumber|KeyLayoutFile",
                         line):
                print("  " + line.strip())
    finally:
        for w, _r in pads:
            w.close()
        try:
            grab.wait(timeout=12)
        except subprocess.TimeoutExpired:
            grab.kill()
        adb("su -c 'pkill -f getevent'")

    print("\n=== 内核事件统计 ===")
    raw = adb("cat " + EV_LOG)
    lines = raw.splitlines()
    counts = {}
    devs = set()
    for ln in lines:
        m = re.search(r"(/dev/input/event\d+): (EV_\w+)\s+(\w+)\s+(\S+)", ln)
        if not m:
            continue
        dev, _etype, code, val = m.groups()
        devs.add(dev)
        key = (code, val if val in ("DOWN", "UP") else "value")
        counts[key] = counts.get(key, 0) + 1
    for (code, val), n in sorted(counts.items()):
        print("  %-16s %-5s × %d" % (code, val, n))
    print("  事件来自输入节点：", ", ".join(sorted(devs)) or "（无）")

    ok = (live.get("uhidPads", 0) >= 2
          and counts.get(("BTN_GAMEPAD", "DOWN"), 0) > 0
          and counts.get(("BTN_GAMEPAD", "UP"), 0) > 0
          and counts.get(("BTN_EAST", "DOWN"), 0) > 0
          and counts.get(("ABS_X", "value"), 0) > 0
          and len(devs) >= 2)
    print("\n结论：", "PASS 双手柄内核事件链路正常" if ok
          else "FAIL 请检查上面的事件统计")

    if orig != 3:
        control("mode", value=orig)
        print("已还原 mode =", orig)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
