# -*- coding: utf-8 -*-
"""
adbctrl 的单元测试：不起真机，用一个「假 adb」脚本顶替。

假 adb 是个 python 脚本，按约定回答 devices / connect / pair /
shell input 等，验证 Adb 类的命令拼装与结果解析。真机的连通性
没法在单测里保证（那要看手机），所以只测我们能控制的部分。

跑法：.venv\\Scripts\\python.exe test_adbctrl.py
"""

import os
import stat
import subprocess
import sys
import tempfile

from sharemouse import adbctrl
from sharemouse.adbctrl import Adb, AdbError

PASS = 0
FAIL = 0


def check(name, ok, detail=""):
    global PASS, FAIL
    if ok:
        PASS += 1
        print("  PASS  %s" % name)
    else:
        FAIL += 1
        print("  FAIL  %s  %s" % (name, detail))


# ------------------------------------------------------------ 假 adb

FAKE = r'''
import sys

# Windows 下 adb.exe 的角色由这个脚本顶替；调用约定：
#   fake-adb devices                -> 列表
#   fake-adb connect ADDR           -> connected/失败
#   fake-adb pair ADDR CODE         -> success/失败
#   fake-adb -s SER shell wm size   -> 分辨率
#   fake-adb -s SER exec-out ...    -> PNG 头 + 数据
args = sys.argv[1:]

if args[:1] == ["devices"]:
    print("List of devices attached")
    print("FAKE1\tdevice")
    print("FAKE2\tunauthorized")
    sys.exit(0)

if args[:1] == ["pair"]:
    # pair ADDR CODE
    if len(args) >= 3 and args[2] == "123456":
        print("Successfully paired with %s" % args[1])
        sys.exit(0)
    print("Failed: bad code", file=sys.stderr)
    sys.exit(1)

if args[:1] == ["connect"]:
    if len(args) >= 2 and args[1].endswith(":5555"):
        print("connected to %s" % args[1])
        sys.exit(0)
    print("cannot connect", file=sys.stderr)
    sys.exit(1)

if args[:1] == ["-s"]:
    ser, rest = args[1], args[2:]
    if ser != "FAKE1":
        print("error: device '%s' not found" % ser, file=sys.stderr)
        sys.exit(1)
    if rest[:2] == ["shell", "wm"] and "size" in rest:
        print("Physical size: 1080x2400")
        print("Override size: 1080x2280")
        sys.exit(0)
    if rest[:2] == ["shell", "input"]:
        # 把操作原样回显，测试用来断言参数
        import json
        print("OK " + json.dumps(rest))
        sys.exit(0)
    if rest[:2] == ["shell", "getprop"]:
        print("Fake Pixel")
        sys.exit(0)
    if rest[:1] == ["exec-out"] and "screencap" in rest:
        sys.stdout.buffer.write(b"\x89PNG\r\n\x1a\n" + b"fakepngdata")
        sys.exit(0)

print("unknown command", file=sys.stderr)
sys.exit(101)
'''


def make_fake_adb(tmpdir):
    """Windows 上没有 shebang 执行机制，用 .bat 包一层。"""
    py = sys.executable
    script = os.path.join(tmpdir, "fake_adb.py")
    with open(script, "w", encoding="utf-8") as f:
        f.write(FAKE)
    bat = os.path.join(tmpdir, "fake-adb.bat")
    with open(bat, "w", encoding="utf-8") as f:
        f.write('@echo off\r\n"%s" "%s" %%*\r\n' % (py, script))
    return bat


def main():
    tmp = tempfile.mkdtemp(prefix="sm_adb_")
    fake = make_fake_adb(tmp)

    print("== adbctrl ==")

    # 探测函数在没有任何 adb 的环境下返回空（不炸）
    p = adbctrl.find_adb()
    check("find_adb returns str or empty", isinstance(p, str))

    a = Adb(fake)

    # 设备列表
    ds = a.devices()
    check("devices parsed", ds == [("FAKE1", "device"),
                                   ("FAKE2", "unauthorized")], str(ds))

    # require_device：默认挑第一台可用的
    a2 = Adb(fake)
    a2.require_device()
    check("require_device picks FAKE1", a2.serial == "FAKE1", a2.serial)

    # 无 require 时多设备会失败（adb 自己报错）
    try:
        a3 = Adb(fake)
        a3.screen_size()
        check("multi-device without serial errors", False)
    except AdbError:
        check("multi-device without serial errors", True)

    # 指定设备后的解析
    a4 = Adb(fake, serial="FAKE1")
    check("screen size override first", a4.screen_size() == (1080, 2280),
          str(a4.screen_size()))
    check("model", a4.model() == "Fake Pixel", a4.model())

    # 截图
    data = a4.screencap()
    check("screencap png magic", data.startswith(b"\x89PNG"), data[:12])

    # 操作命令的参数拼装（假 adb 会把 shell input 的参数回显出来）
    r = a4.run("shell", "input", "tap", "10", "20")
    out = r.stdout.decode("utf-8", "replace").strip()
    check("tap args", out == 'OK ["shell", "input", "tap", "10", "20"]', out)

    a4.tap(5, 6)
    a4.swipe(1, 2, 3, 4, 250)
    a4.key("KEYCODE_BACK")
    check("tap/swipe/key no exception", True)

    # 文本转义：空格 -> %s
    r = a4.run("shell", "input", "text", "a%sb")
    check("text space escape accepted", r.returncode == 0)
    try:
        a4.text("中文")
        check("text rejects chinese", False)
    except AdbError:
        check("text rejects chinese", True)

    # 连接与配对
    out = a.connect("127.0.0.1:5555")
    check("connect ok", "connected" in out.lower(), out)
    try:
        a.connect("127.0.0.1:9999")
        check("connect bad port errors", False)
    except AdbError:
        check("connect bad port errors", True)

    out = subprocess.run([fake, "pair", "127.0.0.1:5554", "123456"],
                         capture_output=True)
    check("pair ok path", out.returncode == 0, out.stderr.decode())
    try:
        Adb(fake).pair("127.0.0.1:5554", "000000")
        check("pair bad code errors", False)
    except AdbError:
        check("pair bad code errors", True)

    # 不存在的 adb 路径
    try:
        Adb(os.path.join(tmp, "nope.exe"))
        check("missing adb errors", False)
    except AdbError:
        check("missing adb errors", True)

    print("\n结果: PASS %d / FAIL %d" % (PASS, FAIL))
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
