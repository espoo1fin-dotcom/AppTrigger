# AppTrigger 需求规格说明书（SRS）

| 项 | 值 |
|---|---|
| 文档编号 | SRS-APPTRIGGER-001 |
| 版本 | **v1.2**（对应软件 v70.40-wifissid / versionCode 110） |
| 文档版本策略 | **v1.1 起，后续所有需求均并入本版**，直到用户明确要求升 v1.2 或更高 |
| 日期 | 2026-12-01 |
| 适用包名 | `com.example.apptrigger` |
| 运行环境 | Android 10 (API 29) ~ Android 16 (API 36)，`targetSdk 31` / `minSdk 29` |

---

## 0. 术语与缩写

| 缩写 | 全称 | 说明 |
|---|---|---|
| a11y | accessibility（无障碍） | Android AccessibilityService（无障碍服务），可读取屏幕控件树并代替用户点击 |
| QS tile | Quick Settings tile | 下拉快捷设置面板里的一个开关磁贴 |
| FGS | Foreground Service | 前台服务，通知栏常驻 |
| DUT | Device Under Test | 被测设备 |
| UsageStats | `android.app.usage.UsageStatsManager` | 系统级"前台应用使用统计"，作为 a11y 的备用检测源 |
| Override force-dark | Settings → Developer options 中的同名开关 | 强制所有 app 走深色渲染，由 `hwui_force_dark` 键控制 |
| CAP_OK / CAP_POPUP / CAP_UNKNOWN | capability | WiFi 直切能力标志：可用 / 不可用需走面板 / 未测定 |
| Wake lock | 唤醒锁 | `PowerManager.WakeLock`；本产品全程不使用 |

---

## 1. 产品概述

**一句话**：监控指定 app 的进入/退出现象，自动把系统设置切到"目标态"，退出时恢复原态；附带安装器自动点击与 WiFi 快捷开关。

**典型场景**

1. 打开某 app 需要反色（invert colors）或强制深色，退出后自动还原 —— 用户无需每次手动进设置。
2. 应用宝式批量静默安装，逐个点掉系统安装确认框 —— 用户无需守屏连点。
3. 下拉快捷面板一键切 WiFi（受限 ROM 上自动改走 Internet 面板）。

**明确不做（非目标）**

- 不做 root、不做 Xposed / 系统签名依赖；全部能力基于公开 API + adb 授权。
- 不驻留后台做云端同步、不上报任何用户数据、不写入任何账号信息。
- 不做跨设备配置下发（配置仅存本地 `shared_prefs`）。
- 不替代系统级自动化框架（Tasker 类），不做通用条件引擎；触发条件固定为"目标 app 前后台"。

---

## 2. 角色与运行环境

### 2.1 角色

| 角色 | 权限动作 |
|---|---|
| 普通用户 | 选择目标 app、开关监控、配置退出策略、开关 SmartDark / WiFi tile |
| 一次性 adb 授权 | 授予 `WRITE_SECURE_SETTINGS`（改 `hwui_force_dark` 必需，无 root） |
| 系统设置 | 用户手动开启"使用情况访问"（备用检测）与"无障碍服务"（主检测） |

### 2.2 已实测设备矩阵（DUT）

| 设备 | 型号 / 代号 | Android | 关键结论 |
|---|---|---|---|
| `HH2601AF1265U00091` | HYMA A10 (PNX) | 16 (36) | 基线设备，全部指标采集于此 |
| `HH2601AF2269A00091` | HYMA A10 (PNX) | 16 (36) | 生命周期探针、整点重建排查 |
| `AQUICKR001LC1800519` | Nokia X20 | 14 (34) | 直切可用，1.25 IPC/点击 |
| `ASQ503H001Q42900027` | HMD Fusion (Nighthawk) | 15 (35) | **直切被 ROM 拒绝**，走 Internet 面板 |
| `HH0001VAK0440900089` | HMD Skyline (Tomcat) | 15 (35) | 直切可用，1.0 IPC/点击（最优） |

---

## 3. 功能需求（FR）

每条均标注来源（用户原始请求）与可验证的验收标准。

> **每条需求落到哪一行代码、怎么验**：见 [`TRACEABILITY_AppTrigger_v1.0.md`](TRACEABILITY_AppTrigger_v1.0.md)（由 `tools/gen_traceability.py` 从源码生成，`file:line` 为真实行号）。

### FR-01 目标应用监控（核心）

- **来源**：产品初始需求"app start/stop → system setting change"。
- **描述**：用户从 **A→Z 带图标的选择器**（picker）中勾选一个或多个目标包；picker 点 "Save selection" 即写盘并即时生效。**v1.1 变更：移除手动输入框与 "Save typed list" 按钮，picker 是唯一输入入口**（来源：2026-12-01「for app packages, keep only picker, remove manual edit options」）。页面上保留一行只读 `Current target(s): …` 反映真实存储值。系统在**目标 app 进入前台**时应用目标态设置，**退出前台**时按策略恢复。
- **验收**：选 `com.unionpay` → 打开该 app 后 1.5 s 内 `hwui_force_dark` 变 1；按 Home 键退出后 2 s 内恢复原值 0。
- **约束**：包名列表可空；为空时**不得启动任何扫描**（见 NFR-01）。

### FR-02 双源前台检测

- **来源**：稳定性需求（单一检测源在部分 ROM 不可靠）。
- **描述**：主检测 = a11y（`TYPE_WINDOW_STATE_CHANGED` / `TYPE_WINDOW_CONTENT_CHANGED` 等）；备用 = UsageStats 轮询。两源结论冲突时进入短时加速采样（400 ms）直至收敛。
- **验收**：关闭无障碍、仅留"使用情况访问"时，功能仍可用（时延放宽至 ≤3 s）；日志出现 `src=usage` 而非 `src=a11y`。

### FR-03 退出策略与恢复顺序

- **来源**：用户配置需求。
- **描述**：`exit_mode` 二选一 —— `fixed`（固定回到某状态）/ `restore`（恢复到进入前的快照）。`restore` 下若同时有待恢复的多个设置，`recover_order` 可选 `invert_first` / `night_first`，避免两个设置互相干扰。
- **验收**：`restore` 模式下，进入前 invert=1/night=0 → 退出后仍为 1/0；中途用户手动改过设置则以"快照"为准并在界面提示。

### FR-04 自动安装点击器

- **来源**：应用宝 / 批量更新场景。
- **描述**：检测到安装器 Activity 时，自动点击"继续/安装/完成"等确认按钮，支持连续多个安装包。
- **验收**：连续安装 3 个 APK，全程无需人手，日志显示 3 次 `click ok`；不误点"取消"。
- **约束**：单次安装会话有硬超时（400 ms × 150 ≈ 60 s）后自动放弃，避免无限扫描。

### FR-05 SmartDark（Override force-dark 一键化）

- **来源**：用户需求"enable smartdark now"。
- **描述**：通过 `WRITE_SECURE_SETTINGS` 直接写 `settings global hwui_force_dark`；无该权限时退化为"跳到开发者选项该条目"的一次点击路径。
- **验收**：有权限时点击后 ≤2 s `settings get global hwui_force_dark` 由 0 变 1；无权限时跳转到 Developer options 并高亮该行。

### FR-06 SmartDark 已开启时跳转到该条目

- **来源**：「2>enable smartdark now → when it on, and click it, it shall jump to the place / item in dev options」
- **描述**：开关已为 ON 时，点击按钮**不再执行切换**，而是深链跳转到开发者选项中 `hwui_force_dark` 那一行并高亮。
- **验收**：ON 状态点击 → 落在 Developer options 且目标行滚动到可见并高亮；返回键回到本 app。
- **实现要点**：`:settings:show_fragment=DevelopmentSettingsDashboardFragment` + `:settings:fragment_args_key=hwui_force_dark`；**只跳转不代点**。

### FR-07 WiFi 快捷开关（QS tile）

- **来源**：初始需求"WiFi tile one tap toggle"。
- **描述**：快捷面板提供 WiFi 磁贴，单击切换 WiFi 状态，长按进入 WiFi 设置；图标/描述随真实状态更新。
- **验收**：单击后 3 s 内 `cmd wifi status` 的 `current=` 翻转；磁贴 `content-desc` 同步变为 "WiFi on — tap to turn off"。
- **约束（关键业务规则）**：**一次点击必须完成切换，不弹任何确认框、不做二次确认、失败时不得跳设置页**（用户明确要求）。无法直切时自动改走 Internet 面板（FR-08）。

### FR-08 WiFi 三模式与能力学习

- **来源**：Fusion 上 "solution 1 won't work and open wifi setting instead" 的排查结论。
- **描述**：提供 3 种模式并由设备实测能力自动选择：
  - `1 = DIRECT`：直切 `WifiManager.setWifiEnabled`
  - `2 = PANEL`：经 SystemUI 的 Internet 磁贴完成（a11y 点 Allow）
  - `3 = MIXED`：关直切、开走面板
- **能力标志**：每个方向（开/关）独立记录 `CAP_OK` / `CAP_POPUP` / `CAP_UNKNOWN`，由真实调用结果学习；`CAP_UNKNOWN` 视为"无证据"，不得据此给设备贴标签。
- **验收**：Fusion 上首次点击直切被拒 → 自动回退面板并成功 → 后续模式显示 2 且界面给出 "this ROM refuses direct — falls back to panel" 文案；Skyline 上直接显示 1 且无该文案。

### FR-09 WiFi tile 可开关（QS 列表开关）

- **来源**：「"add wifi titl to quick settings" shall also togglable/switcher. Default is on, but when toggle off it shall remove the wifi tile.」
- **描述**：配置页提供勾选框，状态取自真实 `sysui_qs_tiles`。ON → 请求添加磁贴；OFF → 请求移除。
- **验收（含降级）**：ON 分支在 A13+ 生效（反射 `TileService.requestAddTileService`）；**OFF 分支在 A13+ 平台不可实现**（第三方无 `STATUS_BAR` 权限），此时必须**按真实结果回弹开关**并在界面说明需手动移除，**不得让开关显示与实际不一致**。
- **v1.1 修订（A17+ 不再需要，v70.32）**：Android 17（API 37）起，系统 Quick Settings 自带**独立的 WiFi 与蜂窝数据开关**，本 app 的磁贴在此之上没有任何增益。因此 **`Build.VERSION.SDK_INT >= 37` 时配置页不提供"添加磁贴"勾选框**，改为一句说明（"Not needed on this Android version — Quick Settings already has its own Wi-Fi and mobile-data toggles"）。`WifiTileService` 本身保留（用户仍可从 QS 编辑器手动添加），A12–A16 行为不变。
- **v1.1 修订（组件必须保持可添加，v70.33）**：OFF 分支的实现是"禁用组件让 SystemUI 丢掉槽位"。原实现**在移除成功后仍把组件停在 `COMPONENT_ENABLED_STATE_DISABLED`**，被禁用的组件在 QS 编辑器里根本不可见 —— 用户关掉开关后再想从 QS 编辑器手动加回来，会陷入"关得掉、加不回"的死角。现改为：**无论移除成功与否，`removeTile()` 结束时组件一律回到 ENABLED**；启用组件不会把磁贴塞回列表（列表的唯一来源是 `sysui_qs_tiles`），只是让它恢复"可被添加"。
- **验收**：四台实测（v70.33，Nokia X20/A14、Skyline+A15、Fusion/A15、HYMA 1265/A16）全部 `tile component disabled` → `tile component re-enabled (addable) gone=false`，`sysui_qs_tiles` 前后**逐字相同** ⇒ **A13+ 上"关磁贴"实际不可实现，勾选框如实回弹**；移除尝试后 `enabledComponents` 必须仍含 `WifiTileService`。即"关得掉、加不回"在现有 ROM 上不会被触发，该修复属防御性（命中真能移除的 ROM 时组件仍可添加）。
- **验收**：A17 上配置页第 7 节只有说明文字、无勾选框，且 app 不会主动添加磁贴；A16 及以下勾选框仍在且可增删。

### FR-10 权限引导与自检

- **来源**：可用性需求。
- **描述**：配置页按顺序引导三项授权：A. `WRITE_SECURE_SETTINGS`（给 adb 命令）、B. 使用情况访问、C. 无障碍服务。每项显示当前是否已授权。
- **验收**：未授权项显示明确状态与一键跳转；授权后返回 app 状态刷新。

### FR-11 手动测试通道

- **来源**：联调需求。
- **描述**：提供"Apply TARGET state (light + invert ON)"等按钮，无需真实目标 app 即可验证设置写入链路。
- **验收**：点击后系统设置立即变化，可再点恢复到基线。

### FR-12 开机自恢复

- **来源**：可靠性需求。
- **描述**：`BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` 后恢复监控与待处理状态（含 SmartDark 待办、WiFi 磁贴监听请求）。
- **验收**：重启后未手动打开 app，目标 app 启动时仍能触发设置切换。

### FR-13 状态与诊断展示

- **来源**：用户多次要求"能否看出它在干什么"。
- **描述**：配置页展示：当前模式（1/2/3）、能力标志来源（`observed ON/OFF`）、最近一次错误（`last_error`）、磁贴是否在 QS 列表、SmartDark 当前值。
- **验收**：所有字段与 `adb shell settings` / `dumpsys` 的实际值一致，不得缓存过期值。

---

### FR-14 空闲停检文案跟随配置值

- **来源**：「"stop detection after 10 s without touch" -- as the time is adjustable, so if end user change the values, the string shall also update.」
- **描述**：所有展示 idle 超时秒数的界面文案（复选框标签 + 电池说明段 + 任何提示）必须由 `Prefs.idleTimeoutSec()` 动态生成；保存新值后**同屏立即更新**，重进页面亦一致。禁止在字符串字面量里写死秒数。
- **验收**：把超时改为 45 s → 复选框显示 "Stop detection after 45 s without touch …"、说明段显示 "The optional 45 s idle stop …"；`shared_prefs` 中 `idle_timeout_sec=45`；退出重进页面文案仍为 45 s。
- **通用原则**：任何面向用户的数值都必须来自配置源，不得硬编码。

### FR-15 START / STOP 动作拆分与各自顺序

- **来源**：「Pls separated light/dark mode and inverse color when apk start or stop with settings. So, end user could choose do both action at a time or not, and also orders, which cmd 1st or 2nd.」
- **描述**：两个相位（START = 目标应用进入前台，STOP = 离开前台）各自拥有**两个独立动作开关**与**一个执行顺序**，互不牵连：
  - START：`start_dark`（是否切换浅/深色，目标值 = 浅色）、`start_invert`（是否打开反色）、`start_order`（`night_first` 默认 / `invert_first`）
  - STOP：`stop_dark`（是否切回深色或还原快照）、`stop_invert`（是否关闭反色）、`stop_order`（`invert_first` 默认 / `night_first`）
- **规则**：某动作为 OFF 时，该设置**完全不被写入**（保持现状），且不因此产生任何 IPC/写操作；两个动作都 OFF 时该相位整体空转，START 相位也**不拍快照**。顺序只影响两条写入的先后，不改变动作取舍。
- **默认值**：四项全为 ON，`start_order=night_first`、`stop_order=invert_first` —— 与 v70.33 的行为**逐字节等价**，老用户升级后看不到差异。
- **兼容**：`stop_order` 未写入过时回落到旧键 `recover_order`，保留老安装已选过的顺序。
- **验收**：1265（A16）实测四组 —— ① 全开 + `start_order=invert_first`：日志顺序 `write invert=1` → `write night=1`，`night=1/invert=1`；② 关 `start_dark`：`night` 保持 2 不动、`invert=1`；③ 关 `stop_invert`：`invert` 保持 1 不动、`night` 由 1 变 2；④ 两个都关：日志 `both actions disabled — nothing written`，两个值均不变。真实前后台切换（目标临时设为 `com.android.settings`）同样按配置执行：进入 `night=1/invert=1`，回桌面 `night=2/invert=0`。

### FR-16 权限按钮按真实授权状态着色

- **来源**：「could app check permissions' granted already? if yes, pls change the related permission button to green color.」（后改为蓝色）
- **描述**：配置页 §3 的 A/B/C/D 四个权限按钮在 `onResume` 时按**真实授权状态**重新着色：已具备条件 → 蓝色加粗 `0xFF1E88E5`，否则保持主题默认色。
- **判定来源必须区分**（实测踩过的坑）：
  - A `WRITE_SECURE_SETTINGS` → `checkSelfPermission()`（`pm grant` 过的普通应用这里如实返回）；
  - B Usage access → **AppOps** `android:get_usage_stats`（`checkSelfPermission(PACKAGE_USAGE_STATS)` 会骗人说已授权）；
  - C Accessibility → 服务已绑定 **或**（`enabled_accessibility_services` 含本应用 + 总开关 = 1）；
  - D Location → `checkSelfPermission(ACCESS_FINE_LOCATION)` **且** 系统定位开关为 ON（见 FR-17）。
- **验收**：a11y 关闭时截图 A/B 蓝、C 默认色、D 蓝；打开 a11y 后 C 变蓝（同一段 `setGranted()`）。

### FR-17 WiFi 磁贴副标题显示当前网络名（SSID）

- **来源**：「for our wifi tile in QS, after wifi connected, it shall show the wifi name in sub text.」
- **描述**：WiFi 磁贴处于 `STATE_ACTIVE` 且**已真正连上**（`SupplicantState == COMPLETED`）时，`Tile#setSubtitle()` 显示该网络名；`Tile#setLabel()` 仍固定为 `WiFi`。
- **取数**：`WifiName.connectedSsid()` 两级探测 —— ① `WifiManager#getConnectionInfo()`；② `ConnectivityManager` → `NetworkCapabilities#getTransportInfo()`（部分 ROM 只认其中一条）。返回值需去引号、拒绝 `<unknown ssid>` 与 `0x…` 十六进制残留。
- **降级（强约束）**：拿不到真名就**不显示副标题**（`setSubtitle(null)`），绝不显示 `<unknown ssid>` 之类的占位串；磁贴开关功能不受影响。
- **前提（Android 10+ 平台限制）**：必须同时满足 ① 已授权 `ACCESS_FINE_LOCATION`、② 系统定位开关为 ON。缺一即脱敏 —— 实测 1265：只给 `ACCESS_WIFI_STATE + ACCESS_NETWORK_STATE` 时两条探测都拿不到名字；授权后关掉系统定位开关，名字又消失。配置页 D 项负责引导这两步。
- **刷新时机**：注册 `WIFI_STATE_CHANGED_ACTION` **与** `NETWORK_STATE_CHANGED_ACTION`（收音机开 ≠ 已连接），外加每次展开 QS 的 `onStartListening()`；去重键从「开关状态」扩展为「开关状态 + SSID」，同名重复不产生多余 `updateTile()` IPC。
- **验收**：1265（A16，连接 `RX-yanfabu(us)`）实测 —— 连接时 `ssid="RX-yanfabu(us)"`；`svc wifi disable` 后 `state=INACTIVE ssid=none`；`svc wifi enable` 后先 `state=ACTIVE ssid=none`（正在连），1.4 s 后 `ssid="RX-yanfabu(us)"`。

## 4. 非功能需求（NFR）

### NFR-01 轻量：无目标不扫描（强约束）

- **来源**：「① 1.5 s 一次的无障碍全树扫描 - only there is app chosed to monitoring, otherwise, the scan shall not start.」
- **要求**：`enabled && targets 非空` 不成立时，**不排轮询定时器、不做 a11y 扫描、不查 UsageStats、不做 PinGate**，仅保留 300 s 的配置兜底检查。
- **验收**：清空目标包名后 40 s 内轮询日志 0 条；恢复目标后立即恢复轮询。

### NFR-02 息屏/锁屏零唤醒

- **来源**：「when screen lock/off, there is no scan expected.」
- **要求**：息屏或锁屏时**不排任何定时器**（park 语义），由 `SCREEN_ON` / `SCREEN_OFF` / `USER_PRESENT` 广播唤醒。
- **验收**：息屏后 60 s 内日志 0 条；亮屏瞬间出现 `poll resumed`。

### NFR-03 交互 IPC 预算

- **要求**：单次磁贴点击产生的 `updateTile()` 跨进程调用 ≤2 次（理论下限：乐观一次 + 真实状态一次）。
- **验收**：4 次点击 ≤8 次 paint；实测四台设备分别为 1.0 / 1.25 / 2.0 / 2.5。

### NFR-04 零周期磁盘写

- **要求**：稳态下无周期性文件写；配置只在用户操作时落盘（`apply()` 且值未变则不写）。
- **验收**：60 s 窗口 `/proc/<pid>/io` 的 `write_bytes` 增量 = 0；`shared_prefs/*.xml` 的 mtime 长时间不变。

### NFR-05 无 Alarm / 无 WakeLock

- **要求**：全包不使用 `AlarmManager`、`setExactAndAllowWhileIdle`、`PowerManager.WakeLock`；调度仅靠进程内执行器（进程结束即停止）。
- **验收**：`grep` 无命中；`dumpsys power` 中本包 wake lock 数为 0。

### NFR-06 资源预算（基线设备实测）

| 指标 | 预算 | 实测（v70.28/29） |
|---|---|---|
| CPU | 稳态 ≈0% | 0.0% |
| PSS | ≤30 MB | 24.6 MB（Java 10.6 + native 2.6） |
| 线程 | ≤18（自建线程仅 1） | 16–17 |
| 通知 | 1 条常驻（FGS） | 1 |
| 唤醒锁 | 0 | 0 |

### NFR-07 兼容性

- **要求**：A14 / A15 / A16 上功能一致；差异只允许出现在"平台限制"处，且必须有降级路径与界面提示。
- **验收**：三版本同脚本验证，均为 0 crash、状态真实翻转。

### NFR-08 健壮性

- **要求**：a11y 服务被杀/重绑后自动恢复（`START_STICKY` + 广播重注册）；所有轮询循环有硬上限；任何异常不得导致 ANR（主线程单次扫描预算 < 300 ms）。

### NFR-09 隐私

- **要求**：不采集、不存储、不外传任何界面内容；a11y 读取的控件树仅用于当次匹配，不落盘。唯一的调试落盘（`tree.txt`）为进程内一次性、可在发布版关闭。

---

## 5. 约束与已知限制

| 编号 | 限制 | 影响 | 处理方式 |
|---|---|---|---|
| L-01 | A13+ 第三方**无法移除** QS 磁贴（`remTile` 无此方法、`settings put secure sysui_qs_tiles` 被 SystemUI 毫秒级还原、禁用组件后回滚、`cmd statusbar remove-tile` 需 `STATUS_BAR` 权限） | FR-09 的 OFF 分支不可实现 | 按真实结果回弹 + 文案说明手动移除 |
| L-02 | 部分 ROM 拒绝第三方直切 WiFi（Fusion：`AirplaneModeOn` 残留标志 → `only Settings can toggle wifi`） | FR-08 被迫走面板 | 能力学习 + 自动回退，不跳设置页 |
| L-03 | `foregroundServiceType = 0x0`（manifest 未声明）；targetSdk 31 下 A14 的类型强制检查不生效 | 提 targetSdk ≥34 时会被拒 | 见 §7 待办 |
| L-04 | 部分 ROM 的 `cmd statusbar click-tile` 不触发 `onClick`（HMD Skyline） | 影响自动化测试，不影响真实用户 | 测试改用 `uiautomator dump` 取 bounds + `input tap` |
| L-05 | 部分 ROM 的 `logcat -s <tag>` 抓不到应用日志（Skyline） | 影响排障 | 改用 `logcat -d --pid=<pid>` |
| L-06 | 第三方安装器界面结构不统一 | 自动点击可能失败 | 多重匹配策略（文本 / viewId / 几何兜底）+ 会话超时 |
| L-07 | **Android 17+ 自带 WiFi 与蜂窝数据两个独立 QS 开关**（用户 2026-12-01 确认） | 本 app 磁贴在该版本上冗余 | sdk ≥ 37 不提供添加入口，只显示说明；A12–A16 不变 |

---

## 6. 验收矩阵

| 场景 | 判据 | A14 | A15(Fusion) | A15(Skyline) | A16 |
|---|---|---|---|---|---|
| 磁贴点击切换 | `cmd wifi status` 翻转 | ✅ | ✅ | ✅ | ✅ |
| 单次点击 IPC | `paint / onClick` ≤2 | 1.25 | 2.5 | 1.0 | 2.0 |
| 崩溃 | `AndroidRuntime` = 0 | 0 | 0 | 0 | 0 |
| 目标 app 触发设置 | `hwui_force_dark` 变化 | ✅ | ✅ | ✅ | ✅ |
| 息屏零唤醒 | 60 s 内日志 0 条 | — | — | — | ✅ |
| 无目标不扫描 | 40 s 内轮询 0 条 | — | — | — | ✅ |
| 周期磁盘写 | `write_bytes` 增量 0 | — | — | — | ✅ |

> 注：A14/A15 的"息屏/无目标"两项未单独复测，因 `ensureWatcherRunning()` 首行要求 `Prefs.enabled`（新装默认 false），需先在设备上手动开监控；属已验证逻辑的未覆盖组合，非平台差异。

---

## 7. 待办（已立项、未实现）

| 编号 | 事项 | 触发条件 | 前置 |
|---|---|---|---|
| T-01 | 声明 `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`；补 `FOREGROUND_SERVICE_SPECIAL_USE` 权限；`startForeground` 三参 + `Build.VERSION` 分支 | 提 targetSdk ≥34 前必须完成 | 需同步处理 `POST_NOTIFICATIONS` 运行时权限 |
| T-02 | 给 tick 线程命名（`watcher-tick`） | 可读性优化 | 零风险，可随时做 |
| T-03 | Fusion 直切拒绝的进一步归因（是否有可清除的 `UserToggledWifiDuringApm` 路径） | 若用户希望 Fusion 也走 direct | 需框架层 dump，app 侧无法绕过 |
| T-04 | **勾选框语义收窄**：四机实测（A14/A15/A16）证明 A13+ 上"关磁贴"注定失败（`gone=false`、`sysui_qs_tiles` 逐字不变），勾选框的价值只剩"首次一键添加"。候选方案：(a) 文案改为 `Add WiFi tile to Quick Settings`，去掉 `(default: ON)` 与可关语义；(b) OFF 分支提示改为"Android 13+ 不允许第三方移除磁贴，请长按磁贴 → 编辑 → 手动移除"；(c) 直接改成一次性按钮。**待用户拍板，暂不动代码** | 降低"关不掉"带来的认知落差 | 2026-12-01 记录，用户要求"take note for later" |

---

## 8. 变更记录（与实现版本对应）

| 版本 | versionCode | 需求来源 | 主要内容 |
|---|---|---|---|
| v70.16-fallback | 86 | FR-07 业务规则 | 直切被拒自动回退面板，不再跳设置页 |
| v70.17-panelverify | 87 | 缺陷修复 | 面板判定由 590 ms 改为 4×400 ms 重判，失败也关面板 |
| v70.18-modehint | 88 | 用户选"方案 2" | 仅文案标注 ROM 拒绝直切，不动策略 |
| v70.19~22 | 89~92 | FR-06 / FR-09 | SmartDark 跳转条目；tile 开关四路径实测 |
| v70.23-lean | 93 | 诊断 | 加入 tile 生命周期探针（实例号 + alive 计数） |
| v70.24-lite | 94 | NFR-01~05 | 去重、日志节流、轻量化第一轮 |
| v70.25-idlegate | 95 | NFR-01 | 无目标时零扫描（idle 门禁） |
| v70.26-park | 96 | NFR-02 | 删除息屏兜底 tick，改 park 零定时器 |
| v70.27-ipclean | 97 | NFR-03 | 去重窗口 150→800 ms、删 2500 ms 补绘、补绘改条件触发 |
| v70.28-nohb | 98 | 轻量 | 删除 60 s 心跳与四个 tick 计数器 |
| v70.29-lean2 | 99 | 轻量 | 删除死代码 `dumpWindows()`；a11y 事件热路径去字符串分配 |
| v70.30-idlelabel | 100 | FR-14（v1.1） | idle 文案动态化：`idleStopLabel()` / `powerNoteText()` / `refreshIdleTexts()`，清除两处硬编码 10 s |
| v70.31-pickeronly | 101 | FR-01（v1.1 修订） | 移除目标包名手动输入与 "Save typed list"，picker 为唯一入口；新增只读 `Current target(s)` 提示 |
| v70.32-a17notile | 102 | FR-09（v1.1 修订）/ L-07 | A17+（sdk ≥ 37）配置页不再提供"添加磁贴"勾选框，改为一句话说明；A12–A16 行为不变 |
| v70.33-addback | 103 | FR-09（v1.1 修订）/ L-01 | 修复"关得掉、加不回"：`removeTile()` 无论成败都把组件恢复为 ENABLED；新增 re-enable 后的二次校验（`settledPresent` 400 ms），避免 ROM 从自己的缓存把磁贴塞回来 |
| v70.34-split | 104 | FR-15 | START/STOP 各拆两个独立动作（浅深色 / 反色）+ 各自顺序；OFF 的动作不写入；默认与 103 等价 |
| v70.35-recover | 105 | FR-15（v1.1 修订）/ NFR-04 | 反色永不"恢复为 ON"：restore 模式下 `snap_invert=1` 一律按 0 写并打 `refused` 警告；`has_snap` 作为"状态未收回"持久标记，进程被杀 / 强停 / 重启后由 `reset()` 与 tick 看门狗自动收回反色（3 s 宽限，避免启动瞬间闪一下） |
| v70.36-recents | 106 | NFR-01（响应延迟） | 从最近任务（recents）/ 桌面返回目标应用时，START 动作的响应时间从 **3187 ms 降到约 500 ms**，与"启动 / 退出 / 进入最近任务"（421–873 ms）持平：轮询观测到概览面（launcher/SystemUI）真的持有焦点后，若焦点回到目标窗口即视为真实返回，直接执行 START，不再等 UsageStats 佐证；同时消除"已处于目标状态仍反复执行 400 ms 佐证循环"的空转 |
| v70.37-a11ywarn | 107 | NFR-05（可诊断性） | 无障碍服务未绑定（APK 每次升级都会被系统停用）时不再静默降级：配置页显示告警横幅、日志打 `accessibility service NOT bound`；usage-only 路径改用 `ACTIVITY_RESUMED` 事件判定（只认目标 app 的 fresh resume，且 EXIT 需 BG 证据） |
| v70.39-permblue | 109 | FR-16 | 三个权限按钮按真实授权状态着色：已授权 → **蓝色加粗**。A 用 `checkSelfPermission(WRITE_SECURE_SETTINGS)`、B 用 AppOps `android:get_usage_stats`、C 用 a11y 绑定或（列表含本应用 + 总开关为 1）；`onResume` 即刷新，从系统设置返回后立刻可见 |
| v70.40-wifissid | 110 | FR-17 / FR-16（补 D 项） | WiFi 磁贴副标题显示已连接网络名：`WifiName` 两级探测 + 去引号/拒占位串；无定位授权或系统定位关闭时**不显示**（平台脱敏，实测确认）；新增 `ACCESS_NETWORK_STATE`（普通权限）与可选 `ACCESS_FINE_LOCATION/COARSE`；配置页新增 `D. Location` 项引导授权与开关，`onResume` 与 B/C 同规则着色 |
