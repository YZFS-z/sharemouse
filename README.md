# ShareMouse

一套键鼠，控制两台 Windows 电脑；同一局域网里的手机还能当这台电脑的触控板 + 键盘。

- **核心零依赖**：键鼠共享只用 Python 标准库 + `ctypes`；可选的虚拟 Xbox 手柄（`vgamepad`）与二维码（`segno`）只在启用对应功能、或打包 exe 时才需要。
- **双向互通**：没有固定"主控端 / 被控端"，任意一侧把鼠标推到屏幕边缘都能接管对方，推回来就交还。
- **手机控制**：装个 APK（`ShareMouse-Pad.apk`），手机就能推光标、点鼠标、打字。和电脑之间的互通互不影响，可以只开这一个。
- **局域网发现**：不用查 IP，点「扫描」就能看到网段里开着 ShareMouse 的机器。

> 早期版本里的「窗口流转」「剪贴板共享」「跨机拖文件 / 文件传送」都已整体移除 ——
> 现在只做**键鼠共享**，外加手机上那一个附属能力。

**开源协议**：[MIT](LICENSE)。仓库只保留源码、文档与构建脚本；可直装的
`ShareMouse.exe` / `ShareMouse-Pad.apk` / 便携包放在 Releases 里，不进 git 历史。

---

## 快速开始（两台电脑之间）

1. 两台电脑在同一个局域网里。
2. 各拷一份 `ShareMouse-Portable`（或直接用源码跑 `python app.py`）。
3. 两台各自执行一次 **`放行防火墙.bat`（右键 → 以管理员身份运行）**。
   - 这一步不能省：两边都在监听，只放行一台的结果是"我能控制对方、对方控制不了我"。
4. 打开软件 → 点「扫描」选中对方那台机器（或手填它的 IP）→ 点「启动」。
5. 把鼠标推到对方所在的那一侧边缘，就到了另一台机器上；推回来就回来。

小抄：

| 操作 | 结果 |
| --- | --- |
| 鼠标推到边缘 | 接管对方；这台的光标停在边缘上，不再动本机 |
| 鼠标推回来 | 控制权回到本机 |
| 被对方控制时按热键（默认 `Ctrl+Alt+S`） | 把本机控制权抢回来 |
| 连不上 | 点「自检」，它会一步步指出卡在哪（端口 / 防火墙 / 开了多个实例） |

要控制以管理员权限运行的窗口，就用管理员身份启动 ShareMouse。

---

## 手机控制（ShareMouse Pad）

安卓手机安装 `dist/ShareMouse-Pad.apk`（第一次允许一下"未知来源"）：

1. 电脑上勾「**允许手机连接**」，记下界面上显示的地址（例如 `192.168.1.8 : 24803`）。
2. 手机连同一个 WiFi → 打开 ShareMouse Pad → 点 **⚙** 图标 → 填上那个地址 → 点「连接」。
3. 电脑跑一次 `放行防火墙.bat`（里面已经带上 24803 和 24804）。

### 不想装 APK：浏览器扫码直接用（融合版）

把 MobiPad 的 PWA 手柄前端接了进来，**手机不用装任何东西**：

1. 电脑上点「**扫码控制（免装 APK）**」，弹出二维码窗口（会自动打开手机控制服务）。
2. 手机相机扫码（或把窗口里的网址发到手机上打开）→ 浏览器里直接是**全屏虚拟手柄**。
3. 右上角 **⌨** 一键切到**触控板 / 键盘**：单指滑动移光标、轻点左键、长按右键、双指滚轮，底部有鼠标三键、常用键和文字输入框（直接调手机输入法，中文也能打）。
4. 浏览器菜单「添加到主屏幕」可全屏当 PWA 用；连接码固定存盘，下次从图标直接进。

网页手柄和装了 APK 的手机**共用 1~4 号手柄位**（二维码窗口实时列出谁在线、是网页还是 APK）。端口 `24804` 也在 `放行防火墙.bat` 里。扫码网址带连接码，同网段的人没扫到码连不进来。

> ⚠️ **手柄模式需要新版的 `ShareMouse.exe`**：电脑端的手柄映射是后加的，旧版 exe 收不到手机的摇杆/按键消息（表现就是“手柄模式没反应”，而触摸板/键盘照常能用）。**2026-10-17 15:57 之后构建的 exe** 才带多手机多手柄（每台手机一个独立 Xbox 手柄，上限 4 台），直接替换旧文件即可。

### 手机控制手机（被控模式）

被控的安卓手机**只装一个 `ShareMouse-Pad.apk`**，控制端手机用浏览器扫码即可，**零安装**。这是「手机当电脑手柄」的反方向——一台手机被另一台手机/电脑操控，映射方式可选：

- **🕹 手柄模式**：控制端页面整屏变成手柄（双摇杆 + ABXY + 十字键 + 肩键 + 扳机），被控手机按 `③ 映射方式 / ④ 坐标映射` 把按键映射到屏幕坐标（触摸坐标 / 手柄按键两种风格），适配所有触屏游戏。
- **⌨ 键鼠模式**：控制端页面是一块触摸板 + 全键盘，移动光标、左/右键、滚轮、打字——适合日常操作、远程输入。

两种模式都用**同一个扫码入口**，控制端页面右上角点 **⌨** 即时切换，被控端自动识别你发的是哪种协议（手柄走 `type:input`、键鼠走原生 `mm/m/w/vk/text`）。被控端内部把鼠标语义翻译成触摸：移动维护一个屏幕百分比光标，左键拖动 = 持续滑动，右键 = 长按，滚轮 = 短促纵向滑动；注入走 **root `input` 命令**（已 root 自动优先）或**系统无障碍手势**（免 root，按住靠周期刷新维持）。

上限 **4 台**控制端同时连（与电脑端手柄位共用编号空间）。更多说明见 `使用说明.txt` 的「四、手机控制手机（被控模式）」。

#### 被控端 ③ 映射方式

| 模式 | 行为 |
| --- | --- |
| 关闭 | 只连接不注入，调坐标时避免误触游戏 |
| 触摸坐标 | 按钮 → 屏幕点击，摇杆 → 虚拟摇杆滑动；所有触屏游戏都能玩（默认推荐） |
| 手柄按键 | 按钮 → `KEYCODE_BUTTON_*`（摇杆仍走触摸坐标）。发的是合成 KeyEvent（`deviceId=0`），云游戏 / 模拟器壳可能概率性忽略 |
| **实体手柄** | 通过内核 `/dev/uhid` 注册一个蓝牙 HID 游戏手柄，游戏看到的就是接了一台真手柄 |

**实体手柄模式**（`mode=3`，需 root + 内核 `CONFIG_UHID`）走的是和蓝牙手柄完全相同的内核通路，
不用配对、没有无线延迟，也不存在合成事件被游戏过滤的问题。系统识别为
`KEYBOARD | GAMEPAD | JOYSTICK | EXTERNAL`、`bus=0x0005`，套用 `Generic.kl`：
按钮是 `KEYCODE_BUTTON_A/B/X/Y/L1/R1/L2/R2/START/SELECT/MODE`，摇杆是
`AXIS_X/Y/Z/RZ`，十字键走 HAT，`deviceId ≠ 0`。每个扫码加入的控制端独占一个手柄
（`ControllerNumber 1~4`），多人游戏互不串键；切离该模式会销毁虚拟设备，不留幽灵手柄。
`phone/native/sm_uhid.c` 是 helper 源码，`phone/assets/native/sm_uhid{32,64}` 是用
Android NDK 预编译的 armv7 / arm64 版本，App 启动时释放到 `/data/local/tmp` 执行。

触摸坐标模式下按钮是干净的 `ACTION_DOWN → ACTION_UP`：60Hz 真触屏心跳**只重发摇杆槽位**，
按钮不进心跳（否则按下期间不断收到 `ACTION_MOVE`，游戏会判成拖拽而丢按），并由被控端
本地保证最短按压时长，不依赖控制端网络时序。


主界面只有一块触摸区和一个⚙图标（颜色＝连接状态：灰/蓝/橙）。⚙**按住可以拖到屏幕任意位置**（位置按比例记住，横竖屏切换后自动恢复；万一⚙被拖到找不到的地方，设置面板里有「⚙ 回右上角」一键复位）。连接、布局模式、速度、拖动都在⚙点出来的独立设置面板里。

手机上怎么用：

| 手势 / 按钮 | 作用 |
| --- | --- |
| 单指滑动 | 移动光标（相对位移，速度在触摸区底部或设置面板里调） |
| 轻点（又短又稳） | 左键单击 |
| 长按（按住不动） | 右键单击 |
| 双指上下滑 | 滚轮（横着滑＝横向滚轮） |
| 底部鼠标按键 | 左 / 中 / 右（按住＝按下、松手＝抬起，快速点一下就是单击）+ 拖动开关 + 速度四档，画在触摸区上 |
| 组合按动 | 一根手指按住 ⇧ / Ctrl / Alt / ⊞，另一根手指按字母就是真组合（Ctrl+C、Ctrl+Shift+Esc、⇧+方向键选字）；按住期间可连按多个组合，抬手才松。也可以单击 Ctrl/Alt 粘滞（键体变蓝，组合发完自动松） |
| 全键盘 | app 自己的完整键盘，主键盘就是一张实体键盘（US ANSI 5 行：` 1 2 3 4 5 6 7 8 9 0 - = ⌫ / q w e r t y u i o p [ ] \ / a s d f g h j k l ; ' ⏎ / ⇧ z x c v b n m , . / / Ctrl ⊞ Alt ␣），⇧ 显示上层符号、支持大写锁定，另有符号页和功能页（F1–F12、导航块、方向键、组合键） |

五种布局，设置面板里切换（记住上次选择，横竖屏自动跟着方向变）：

| 模式 | 效果 |
| --- | --- |
| 分栏 | 竖屏＝上触摸板 + 下键盘；横屏＝左键盘 + 右触摸板 |
| 全键盘 | 键盘占满内容区，专心打字 |
| 全触板 | 触摸板占满内容区，专心点按 |
| 叠加 | 键盘铺满并进入触控板模式：在键盘上直接滑动＝移动光标，轻点键位＝打字，一指按住修饰键＋一指按字母＝组合按动，双指＝滚轮，底部同样有鼠标按键。滑动/打字按起手点到当前的**直线距离**区分（约 6dp），键面上的抖动不会误判成滑动；键缝处起手即滑即应 |
| 手柄 | 整屏变成电脑手柄：双摇杆 + ABXY + 十字键 + 肩键扳机，详见下面「手柄模式」 |

不想被同一网段的人随便连，就在电脑上填一个 **PIN**：手机连上后第一条必须是 `auth`，否则直接断开。

### 手柄模式

设置面板「布局」选**手柄**，手机就变成一台标准布局的手柄（横竖屏都有一套排布）。默认走**虚拟 Xbox 360 手柄**（推荐）：电脑端装一次 ViGEmBus 驱动后，手机就是一台货真价实的 Xbox 手柄——PC 游戏、模拟器、Steam 直接认，摇杆是模拟量、扳机有行程，不用改任何键位。

| 控件 | 虚拟手柄 | 键盘映射（降级） |
| --- | --- | --- |
| 左摇杆 | 左摇杆（模拟量，斜推＝真斜量） | WASD（死区两级，不漂移） |
| 右摇杆 | 右摇杆（模拟量） | 鼠标视角（FPS / 第三人称） |
| A / B / X / Y | A / B / X / Y | 空格 / J / K / L |
| LB / RB | LB / RB | Q / E |
| LT / RT | 左 / 右扳机（半扣就是半扣） | 鼠标左键 / 右键 |
| 十字键 | 十字键 | 方向键 |
| ◀ / ≡ / ⊞ | Back / Start / Guide | Esc / Tab / Win 键 |

按住不放就是一直按着、抬手才松，和真手柄一样；摇杆和按钮可以多指同时来。掉线时所有输入自动归位，不会「按键卡住」。

**多人游戏（多手机 = 多手柄）**：最多 **4 台手机同时连**，按连接顺序各占 1~4 号手柄位。手柄模式下每台手机是一个独立的 Xbox 360 手柄（ViGEmBus 驱动上限就是 4 个），互不干扰——一台掉线只归位它自己那一个，其他人照玩；断开腾出的手柄位会自动回收给后来者。满了之后第 5 台会收到「手柄位已满」提示并被礼貌断开。触控板/键盘模式下多台手机则共享同一套键鼠（像接了好几副鼠标键盘）。想确认自己是几号手柄：电脑端「手机上填」那行的「当前」会列出每个在线手柄的编号和 IP。

**首次使用**：电脑端设置面板「手机控制」卡里，「手柄注入」选「虚拟 Xbox 手柄」，旁边会显示驱动状态；没装驱动时点「安装 ViGEmBus 驱动」按钮，UAC 弹窗点「是」，装完重启 ShareMouse 即可（驱动只装一次，卸载/重装同一个小按钮）。

**驱动装不了或不想装**：「手柄注入」切到「键盘映射」就行——不装任何驱动，代价是上面右列：多数游戏只认键盘，部分只认手柄 API 的游戏不响应。想改键盘映射：源码 `sharemouse/pad.py` 里的 `GAMEPAD_MAP` 就是映射表（十六进制虚拟键码）。

> ⚠️ **手柄模式需要新版的 `ShareMouse.exe`**：电脑端的手柄映射是后加的，旧版 exe 收不到手机的摇杆/按键消息（表现就是“手柄模式没反应”，而触摸板/键盘照常能用）。**2026-10-17 15:30 之后构建的 exe** 才带虚拟 Xbox 手柄（同时兼容键盘映射），直接替换旧文件即可。

---

## 电脑控制手机（ADB 控制板）

反方向的也有：点「手机控制」区的 **电脑控制手机（ADB）**，电脑屏幕上出现
一块手机截图，鼠标直接点它就是点手机。**手机上不用装任何东西**，
靠的是 adb（Android 调试桥）。

前提：电脑装了 adb（Android platform-tools；装过 Android Studio 的机器
一般都有），且手机允许调试 —— 二选一：

- **USB**：插线，手机上点一次「允许 USB 调试」。最省事。
- **无线（Android 11+）**：手机 开发者选项 → 无线调试：
  1. 点「使用配对码配对设备」，把弹出的 IP:端口 和 6 位配对码填进控制板
     的「① 配对」，点配对（这一步每对一次都要重新取码）；
  2. 平时连接用「无线调试」主页显示的 IP:端口（**和配对端口不是同一个数**），
     填「② 连接」点连接。

连上之后：

| 操作 | 作用 |
| --- | --- |
| 在截图上点一下 | 轻点手机 |
| 按住拖动再松手 | 滑动手势（解锁、翻页、拖滑块） |
| 截图上滚滚轮 | 滚动列表 |
| 按键条 | 返回 / 主页 / 多任务 / 通知栏 / 音量 / 电源 |
| 文字框 | 发英文和数字（`input` 打不了中文，中文请用手机输入法） |
| 重新截屏 | 手动刷新画面；勾「每次操作后自动截屏」则操作完自动刷 |

说明：截图是一帧一帧来的（每帧约半秒到一秒），看视频这种连续画面请直接
用 scrcpy；这个控制板定位是「躺着用电脑键鼠点手机」。

**弹出独立窗口**：点「弹出独立窗口」可以把手机画面单独拆成一个窗口——
能置顶（当小监视器）、能拉伸（画面随窗口宽度重新缩放）、能拖到屏幕任意
角落，控制面板本体可以收起来或放到别处。两个窗口共享同一条 adb 连接，
在哪个窗口操作都会刷新两边画面。

---

## 端口

| 端口 | 协议 | 用途 |
| --- | --- | --- |
| 24800 | TCP + UDP | 键鼠共享（TCP 走数据，UDP 走扫描信标） |
| 24803 | TCP | 手机控制 |

`放行防火墙.bat` 放的就是这两个。UDP 那一半别漏：不放行 UDP 会扫不到机器，但不影响已经填好 IP 的直连。

---

## 原理简述

1. **抓取**：`WH_MOUSE_LL` / `WH_KEYBOARD_LL` 两个低级钩子。回调返回 `1` 即拦截本机事件，返回 `CallNextHookEx` 即放行 —— 这是"同一时刻只有一台机器拿到键鼠"的实现基础。
2. **穿越判定**：鼠标走到设定方位的虚拟桌面边缘时进入远端模式，之后事件被拦截，位移增量经 TCP 发给对方。
3. **无限鼠标**：远端模式下本机光标被挪到屏幕中心，靠近边界再拉回中心。否则 Windows 会把光标限制在屏内，继续朝外推就不再产生位移，表现为"鼠标到对面就不动了"。
4. **回穿**：对端把增量累加到自己的光标上，撞到朝向这一侧的那条边就上报 `left`，控制权随即回到本机，并把光标放到对应边缘。刚回来的一段 12px 内不响应再次穿越，免得两端来回抖。
5. **注入**：用 `SendInput` 注入按键（走**扫描码**，不受两台机器键盘布局差异影响）、用 `SetCursorPos` 定位光标。
6. **双向互通**（`bidir.py`）：本机同时跑一个主控端和一个被控端，两条 TCP 链路各管一个方向，于是两边的鼠标都能滑到对方机器上。

### 手机那条链路为什么另起一套

电脑之间要处理"谁先抢占、光标被推回来、热键抢回控制权"这些语义；手机上既没有鼠标也没有屏幕，那些语义全都谈不上。所以 `pad.py` 走的是另一条很薄的链路：

```
手机 →（换行分隔的 JSON）→ PadServer → win32 注入到本机
```

好处是互不干扰：手机上划两下不会解雇正在进行的电脑互通会话。端口 24803，消息是换行分隔的 JSON（`{"t":"mm","dx":12,"dy":-3}` 这种），编解码和电脑之间用的是同一个 `Connection`。

---

## 目录结构

```
app.py                    tkinter 图形界面入口（一个标签页：键鼠共享 + 手机控制）
sharemouse/
├── win32.py              Win32 API ctypes 封装（注入 / 屏幕 / DPI）
├── hook.py               WH_MOUSE_LL / WH_KEYBOARD_LL 低级钩子线程
├── keys.py               虚拟键码与热键解析
├── protocol.py           行分隔 JSON 协议 + TCP 连接封装
├── server.py             内部组件：抓事件、判定边缘穿越、转发（本机控制对方）
├── client.py             内部组件：收事件、注入到本系统（对方控制本机）
├── bidir.py              双向互通：把上面两个组装成一台机器上的完整角色
├── discovery.py          局域网发现：UDP 信标 + TCP 端口扫描 + 网段枚举
├── pad.py                手机控制：PadServer（24803，多连接各占手柄位）+ 手柄映射 GamepadMapper（虚拟 Xbox 360 / 键盘映射双后端）
├── webpad.py             网页手柄：HTTP + WebSocket（24804），MobiPad input 协议 ↔ ShareMouse 原生指令，复用同一组手柄位
└── adbctrl.py            电脑控制手机：adb 封装（设备/截图/点击/滑动/按键）
webpad_web/               网页端 PWA（手柄 + 触控板双视图，CSS/JS/图标，打进 exe）
phone/                    Android 端源码 + 手工打包脚本（不依赖 Gradle）
├── AndroidManifest.xml
├── build_apk.py          javac → d8 → aapt2 → zipalign → apksigner
├── java/com/sharemouse/pad/
│   ├── MainActivity / PadClient / PadView / KeyboardView / MouseStrip / GamepadView / Theme
│   └── Host* 被控端：HostActivity / HostService / HostEngine / HostServer /
│       HostInjector（四种映射模式）/ RootSink（真触屏 60Hz 注入）/
│       A11ySink / UhidPad（内核虚拟手柄）/ HidMapping（HID 报告映射）
├── native/sm_uhid.c      UHID helper 源码（NDK 编译，写 /dev/uhid）
├── assets/host/          被控面板 + 控制端网页（由 webpad_web/ 同步而来）
├── assets/native/        预编译 sm_uhid32 / sm_uhid64
├── tools/                JVM 回归测试、真机探针、测试桩
└── 构建APK.bat
测试
├── smoke_test.py         键鼠共享逻辑自测
├── test_bidir.py         双向互通自测（64 项，含同时抢控制权的裁决）
├── test_cross.py         边缘穿越 → 移动 → 回穿 全链路自测
├── test_discovery.py     局域网发现端到端自测
├── test_pad.py           手机控制服务端自测（含手柄映射、多手柄隔离，注入层用假实现）
├── test_webpad.py        网页手柄端到端自测（真 HTTP + 真 WebSocket 握手，38 项）
├── test_adbctrl.py       adb 控制自测（16 项，用假 adb 脚本，不碰真机）
└── frozen_smoke.py       冻结环境（exe）冒烟自测（31 项）
```

---

## 自己构建

**电脑端 exe**（需要 PyInstaller，除此之外没有其他依赖）：

```bat
build_exe.bat                 →  dist\ShareMouse.exe
```

**手机端 APK**（不需要 Gradle，只要有 Android SDK + 任意 JDK）：

```bat
phone\构建APK.bat             →  dist\ShareMouse-Pad.apk
```

两个都跑完之后，`dist` 里就是可以直接拿走的东西：

```
dist\ShareMouse.exe              电脑端单文件程序
dist\ShareMouse-Pad.apk          手机端安装包
dist\ShareMouse-Portable.zip     便携包（exe + 说明 + 防火墙脚本 + APK）
```

## 自测

```bat
.venv\Scripts\python.exe test_cross.py
.venv\Scripts\python.exe test_bidir.py
.venv\Scripts\python.exe test_discovery.py
.venv\Scripts\python.exe test_pad.py
.venv\Scripts\python.exe test_webpad.py
.venv\Scripts\python.exe smoke_test.py
.venv\Scripts\python.exe frozen_smoke.py
```

都是独立脚本（不依赖 pytest），按文件名直接跑，失败时以非 0 退出码结束。
`test_pad.py` 把 win32 的注入函数换成了记账用的假实现 —— 单元测试不能真的去挪你的鼠标。

---

## 从源码构建：首次克隆后的两件事

1. **本机配置**：`config.json` 不入库。把 `config.example.json` 复制成 `config.json`，
   填自己的局域网 IP、PIN 等；程序首次运行时也会自动生成一份。
2. **APK 签名**：`phone/sharemouse-pad.keystore` 不入库。`phone/build_apk.py`
   依次读取环境变量 `SM_KEYSTORE_PASS` → 本地文件 `phone/.keystore.pass`；两者都没有
   就生成随机口令写进该本地文件，并用它在首次构建时新建 keystore。
   ⚠️ 因此**你自己打的 APK 与 Releases 里的签名不同**，不能直接覆盖安装，需要先卸载旧版。

UHID helper 一般不用重编译（`phone/assets/native/` 里已有 armv7 / arm64 预编译版）。
要改 C 源码时用 Android NDK：

```bat
set NDK=%LOCALAPPDATA%\Android\Sdk\ndk\23.2.8568313
"%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe" --target=aarch64-linux-android21 -O2 -o phone\assets\native\sm_uhid64 phone\native\sm_uhid.c
"%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe" --target=armv7a-linux-androideabi21 -O2 -o phone\assets\native\sm_uhid32 phone\native\sm_uhid.c
```

## 开源、脱敏与安全

`.gitignore` 已排除以下内容，**请勿手工 `git add -f`**：

| 类别 | 内容 |
| --- | --- |
| 构建产物 | `.venv/`、`build/`、`dist/`、`ShareMouse-Portable/`、`phone/build*/`、`*.class`、`*.dex`、`*.apk` |
| 签名密钥 | `*.keystore`、`*.jks`、`phone/.keystore.pass`（口令已从 `build_apk.py` 移出） |
| 运行时配置 | `config.json`、`.env*`（含 `webpad_token`、`pad_pin`、本机内网 IP） |
| 缓存 / 日志 | `__pycache__/`、`*.pyc`、`*.log`、编辑器与系统文件 |

可直装的 `ShareMouse.exe`、`ShareMouse-Pad.apk`、`ShareMouse-Portable.zip` 请从
**Releases** 下载，不要提交进 git 历史（也避免仓库体积膨胀）。

本项目会用到 root 注入、无障碍服务、虚拟手柄驱动与局域网监听。请只在自己的设备上、
可信局域网内使用；公网暴露端口前务必设置 PIN。MIT 许可不提供任何担保。

## 第三方组件

| 组件 | 用途 | 许可 / 说明 |
| --- | --- | --- |
| `webpad_web/js/qrcode.js` | 控制端生成扫码二维码 | MIT，Copyright (c) 2009 Kazuhiko Arase，<https://github.com/kazuhikoarase/qrcode-generator> |
| `phone/tools/json.jar` | `HostServer` 的 JVM 单元测试 | org.json，JSON License，<https://www.json.org/license.html>；仅测试用，不进 APK |
| ViGEmBus | 电脑端虚拟 Xbox 360 手柄驱动 | 第三方驱动，**本仓库不分发 MSI**；由 `vgamepad` 在首次使用时引导安装 |
| `vgamepad` / `segno` / PyInstaller | 手柄绑定、二维码、exe 打包 | 各自许可以其官方仓库为准，不含在本仓库中 |
| Android SDK build-tools / NDK / JDK | 编译 APK 与 UHID helper | 构建工具，不随仓库分发 |
| MobiPad | 网页扫码控电脑的协议参考 | 仅兼容其 `type:input` 输入协议，**未包含 MobiPad 的代码或 APK** |

`assets/` 下的图标与 UI 预览图、`phone/res/` 下的图标均为本项目自制。
