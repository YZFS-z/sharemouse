# ShareMouse 跨端设计令牌（Design Tokens）

> 单一事实来源。PC（tkinter）、手机 App（Android 自绘 View）、网页（H5 控制器 / 被控面板）
> 三端统一引用本文件的语义色，禁止各端各自硬编码品牌色。
> 基线：网页端现有「深色蓝紫霓虹」风。

## 1. 颜色（语义令牌）

| Token | 值 | 用途 |
|-------|-----|------|
| `--bg`        | `#080b14` | 窗口 / 页面最底层背景 |
| `--bg-2`      | `#0d1324` | 次级背景（输入区 / 凹陷面板） |
| `--panel`     | `#121a30` | 卡片 / 浮层背景 |
| `--panel-2`   | `#18223d` | 卡片内分区 / 悬浮态 |
| `--line`      | `#243155` | 边框 / 分割线 / 描边 |
| `--text`      | `#eaf0ff` | 主文本 |
| `--muted`     | `#8b9ac0` | 次要文本 |
| `--dim`       | `#5d6c92` | 弱化文本 / 占位 |
| `--accent`    | `#5b8cff` | 主色（亮蓝） |
| `--accent-2`  | `#7c5cff` | 辅助色（紫） |
| `--accent-grad` | `linear-gradient(135deg,#5b8cff,#7c5cff)` | 主按钮 / Logo 渐变 |
| `--accent-soft` | `rgba(91,140,255,.14)` | 选中底 / 高亮底 |
| `--ok`   | `#3ddc97` | 成功 / 在线 |
| `--warn` | `#ffd166` | 警告 / 连接中 |
| `--bad`  | `#ff5470` | 危险 / 离线 / 断开 |

### 状态语义（三端一致）
- 在线 / 已连接：`--ok`（绿）
- 连接中 / 等待：`--warn`（黄，可加呼吸动画）
- 离线 / 错误 / 断开：`--bad`（红）
- 主操作（连接 / 开始 / 确认）：`--accent-grad`

## 2. 手柄 ABXY（统一为网页同款，消除 Xbox 经典配色差异）

| 键 | 值 | 说明 |
|----|-----|------|
| A | `#ff6b81` | 红 |
| B | `#ffc04d` | 黄 |
| X | `#5b9cff` | 蓝 |
| Y | `#38c98d` | 绿 |

> 手机 App 原本是 A绿/B红/X蓝/Y黄（Xbox 经典），与网页控制器不一致 → 改为上表。

## 3. 多手柄玩家区分色（功能性，非品牌色，保持不变）

`#4DA3FF` · `#FF7A59` · `#57D38C` · `#C58AFF`（1–4 号位）
网页与 App 共用同一组，保证「同一玩家在两端看到的颜色一致」。

## 4. 几何 / 排版令牌

| Token | 值 | 用途 |
|-------|-----|------|
| `--radius-lg` | `18px` | 卡片 / 浮层 |
| `--radius`    | `12px` | 按钮 / 输入框 / 面板分区 |
| `--radius-sm` | `9px`  | 小按钮 / 标签 / 图标按钮 |
| `--shadow` | `0 18px 48px rgba(0,0,0,.45)` | 浮层 / 卡片投影 |
| `--font` | `"Segoe UI","Microsoft YaHei UI","PingFang SC",Roboto,sans-serif` | 三端统一字体栈 |
| `--font-mono` | `ui-monospace,SFMono-Regular,Menlo,Consolas,monospace` | 设备码 / 日志 / 坐标 |

## 5. 组件规范（三端对应实现）

| 组件 | 网页（CSS 变量） | 手机 App（Theme.java） | PC（ttk.Style + THEME 字典） |
|------|------------------|------------------------|------------------------------|
| 主按钮 | `.btn` accent-grad | 同色 9 宫格按钮 | TButton accent-grad |
| 次按钮 | `.btn--ghost` panel 底 + line 边 | panel 底 + line 边 | TButton ghost |
| 危险按钮 | `.btn--danger` | bad-soft 底 + bad 边 | TButton danger |
| 卡片 | `.card` panel 底 + line 边 + 顶光线 | panel 底 + line 边 + 圆角 | TLabelframe / Frame |
| 输入框 | `.input` bg-2 底 + line 边 + 聚焦 accent | EditText 同款 | TEntry |
| 状态点 | `.dot--online/connecting/offline` | 同语义色圆点 | 同语义色 Label ● |
| 顶栏 | `.pad-top` / `.topbar` | MainActivity 顶栏 | 同款标题栏 |

## 6. 品牌

- 名称：ShareMouse（三端一致）
- Logo：圆角方块 + 蓝紫渐变（`linear-gradient(145deg,#5b8cff,#7c5cff)`），内部白色图形
- 主标题字体权重 800，字间距略收紧
