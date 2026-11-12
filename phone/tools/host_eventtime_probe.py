"""真机诊断：确认注入帧的 struct input_event.time 时间基准是否正确。

Android 的 evdev 事件时间戳是 CLOCK_MONOTONIC（开机秒数，/proc/uptime），
而旧实现写的是 System.currentTimeMillis()/1000（1970 起的墙上时钟）。
InputDispatcher 的 RecentQueue 用 (now - eventTime) 算 age：若事件用的是
墙上时钟，age 会变成一个巨大的负数，事件会被当作异常/未来事件处理。

用法：
  adb forward tcp:28805 tcp:24805 && python host_eventtime_probe.py
"""
import json
import subprocess
import sys
import time
import urllib.request

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from host_button_probe import WS, frame, info, control  # noqa: E402


def dumpsys_recent():
    try:
        out = subprocess.check_output(
            ["adb", "shell", "su -c 'dumpsys input'"],
            stderr=subprocess.STDOUT, timeout=15).decode("utf-8", "replace")
    except Exception as e:
        return "dumpsys 失败: %s" % e
    lines = out.splitlines()
    buf, on = [], False
    for ln in lines:
        if "RecentQueue" in ln:
            on = True
        if on:
            buf.append(ln.strip())
            if "PendingEvent" in ln:
                break
    return "\n".join(buf)


def main():
    st = info()
    orig = st.get("mode")
    print("backend =", st.get("backend"), " touchDev =", st.get("touchDev"))
    print("/proc/uptime =", subprocess.check_output(
        ["adb", "shell", "cat /proc/uptime"]).decode().strip())
    if orig != 1:
        control("mode", value=1)
    ws = WS()
    ws.send({"type": "join", "role": "controller", "token": st["token"],
             "name": "eventtime-probe"})
    ws.recv()

    f = frame([])
    f["state"]["axes"]["lx"] = -1.0
    print("\n推住左摇杆 1.2 秒，期间读取 InputDispatcher RecentQueue …")
    ws.send(f)
    time.sleep(0.6)
    print("\n--- RecentQueue（摇杆按住中）---")
    print(dumpsys_recent())
    time.sleep(0.7)

    ws.send(frame([]))          # 松手
    time.sleep(0.2)

    # 关键实验：一次按钮点击，系统分发层看到的是不是完整的 DOWN/UP 对。
    # RecentQueue 是环形 10 条，3 次点击 = 6 条，能完整看到。
    print("\n--- 3 次按钮点击（按下 90ms / 间隔 90ms）后的 RecentQueue ---")
    for _ in range(3):
        ws.send(frame(["a"]))
        time.sleep(0.09)
        ws.send(frame([]))
        time.sleep(0.09)
    time.sleep(0.05)
    print(dumpsys_recent())

    print("\n--- 3 次快速点击（按下 15ms / 间隔 15ms）后的 RecentQueue ---")
    for _ in range(3):
        ws.send(frame(["a"]))
        time.sleep(0.015)
        ws.send(frame([]))
        time.sleep(0.015)
    time.sleep(0.05)
    print(dumpsys_recent())

    ws.send(frame([]))
    ws.close()
    if orig != 1:
        control("mode", value=orig)
    print("\n已还原 mode =", orig)
    return 0


if __name__ == "__main__":
    sys.exit(main())
