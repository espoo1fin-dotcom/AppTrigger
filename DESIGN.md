# AppTrigger — 设计说明（需求 → 功能 → 代码映射）

> 目的：别人接手也能照着重现。每个需求都能落到一个具体方法，每个参数都有出处，
> 每一条"坑"都是实机踩出来的（HMD Skyline / Android 15，user build）。
> 代码根目录：`app/src/main/java/com/example/apptrigger/`
> 当前版本：**v65**（v62 一键开启 → v63~v65 新增**开机自动保持**，见 §17）

---

## 0. 一句话定位

一个**轻量触发器**：当指定 app 进入 / 离开前台时，改写两个系统安全设置
（反色 `accessibility_display_inversion_enabled`、深色 `ui_night_mode`）。
外加一个**互不干扰的独立功能**：自动点击系统安装器（Package Installer）弹窗里的
"更新 / 完成"，让应用宝（`com.tencent.android.qqdownloader`）的批量更新无人值守跑完。

为什么不用 MacroDroid：原机行为由 MacroDroid 实现，但 MacroDroid 要装它全家桶、
要它的辅助服务、且很多机型上会被杀。这个 APK 只做这一件事，CPU 占用可测（见 §5）。

---

## 1. 需求 → 功能 → 代码映射

| # | 需求（用户原话/来源） | 实现要点 | 代码位置 |
|---|---|---|---|
| R1 | 目标 app 在前台 → 反色开 + 深色关 | `ui_night_mode=1`、`inversion=1`，一次写两个 Secure setting | `SettingsController.applyTargetState` :120 |
| R2 | 目标 app 退到后台 → 恢复 | `fix` 模式：`night=2`、`invert=0`；`restore` 模式：还原进入前快照 | `SettingsController.applyNormalState` :134、`snapshot` :108、`Prefs.exitMode` |
| R3 | 支持多个目标包（逗号分隔） | 精确匹配 + trim；热路径读内存缓存，不读盘 | `ForegroundTracker.isTarget` :320、`Prefs.targets` :58 |
| R4 | "关闭要快"，不要等 5 s | ① BG 事件按**包**分组只取最新生命周期；② 不一致时 400 ms 快轮询（上限 4 拍） | `ForegroundWatcherService.freshTargetBg` :484、`POLL_FAST_MS`/`FAST_TICKS_MAX` :37-39 |
| R5 | 关闭后不能"复燃"（off→on 抖动） | BG 事件**单次消费**水位线；退出后用 `lastExitMs` 布防，重进需要"新鲜 FG 事件" | `lastBgConsumedMs` :60、`postExitEnterAllowed` :178、`onTargetGone` :236 |
| R6 | 最近任务 / drop area 里展示目标时要正常反色 | 残留卡片"active 但非 focused / 不可见"的窗口一律不采信；真正点回卡片有 RESUMED 事件 | `activeWindowPackage`（focused+visible）:43、`stillTargetWindow` :255 |
| R7 | 启动瞬间不能闪（on→off→on） | 证据矛盾时先 hold，不立刻翻转；hold 满 1.5 s 才接受 | `ENTER_SUSTAIN_MS` :41、`pollOnce` :307-344 |
| R8 | HMD（user build）上"完全检测不到" | `PACKAGE_USAGE_STATS` 是 signature\|privileged，`checkSelfPermission` 永远 DENIED；改查 AppOps `android:get_usage_stats`，查不到就 fail-open | `hasUsageAccess` :375 |
| R9 | 若 CPU 变高，宁可用 v32 的轮询参数 | 基础轮询回到 1500 ms；自调度 one-shot（不是固定延迟），暂停时降到 8 s | `POLL_ACTIVE_MS` :35、`scheduleNext` :102、`POLL_IDLE_MS` :43 |
| R10 | 桌面不能一直反色 | **聚焦窗口是 launcher/recents 时以它为准**，UsageStats 不得覆盖；唯一例外是 2.5 s 内有目标 RESUMED | `pollOnce` :284-301、`isOverviewSurface` :603 |
| R11 | 分屏以"有焦点的那个窗口"为准 | 先遍历 `isFocused()`，再退到 `isActive()`，都要求 `isVisibleToUser()` | `activeWindowPackage` :43-110 |
| R12 | 包列表要 A→Z（中文按拼音）、带图标、单行、可搜索、已选置顶 | `Collator(Locale.CHINA)` 排序；自定义 `BaseAdapter`；搜索框；已选组在前 | `ConfigActivity.showPackagePicker` :321 |
| R13 | 139 邮箱里滚动/切页会闪一下 | SystemUI 拥有状态栏/导航栏/边缘返回手势窗口，它的 `WINDOW_STATE_CHANGED` **不是**"回桌面"信号 | `isOverviewOrHome` :215（已移除 systemui）、`isSystemUi` 分支 :161 |
| R14 | 从最近任务点卡片回 app 要能重新反色 | UsageStats 在 HMD 上滞后 ~3 s；"focused+visible 的目标窗口持续 1.5 s"即接受 ENTER | `ENTER_SUSTAIN_MS` :41、`pollOnce` :323 |
| R15 | 锁屏 / 熄屏 / 固定应用不能乱改设置 | 熄屏暂停全部检测；锁屏时先恢复一次正常态；解锁后限时重试 | `ScreenGate` :69、`ForegroundTracker.onScreenLocked` :70、`onUnlocked` :80、`PinGate` :33 |
| **R16** | **应用宝批量更新：自动点"更新"，装完自动点"完成"** | 独立的 `AutoClicker`，只碰系统安装器窗口，**只按资源 id 选按钮**（语言无关） | `AutoClicker` 全文、`TriggerAccessibilityService` :146-150 |
| **R17** | **成功页只有"完成"（没有"打开"）时也要能过** | `lonePanelButton()`：`buttonPanel` 内恰好一个 clickable 才点；两个就等（不读文案无法区分完成/打开） | `AutoClicker.lonePanelButton` |
| **R20** | **开机后自动保持 SmartDark 开启（普通量产机、非 root）** | `BootReceiver` 重绑 a11y → 服务连接时静写失败则自动跑一次 one-tap（约 20 s 后完成，自动回桌面）；`Prefs.KEY_SMART_DARK_AUTO` 默认 true，可关 | `SmartDark.onServiceReady`、`BootReceiver` v65 |\n| **R19** | **一键打开开发者选项里的 SmartDark（“Override force-dark”），默认开启** | `SmartDark`：有特权就静默写属性；普通机则由无障碍服务打开开发者选项、滚到该行、点一下、回读属性确认 | `SmartDark` 全文、`Prefs.KEY_SMART_DARK`、`ConfigActivity` §6 |
| **R18** | **换屏幕尺寸 / 换 Android 版本不能退化成误点** | 坐标全部来自 `getBoundsInScreen()`；唯一几何阈值用 dp；不认识的界面一律 `unknown` 并停手 | `AutoClicker.tapPositiveByGeometry`、`:189` |

---

## 2. 架构（两条检测路径 + 一个状态机 + 两个执行器）

```
┌─────────────────────────── 输入（谁在前台）───────────────────────────┐
│ A. TriggerAccessibilityService（事件驱动，主路径）                    │
│      TYPE_WINDOWS_CHANGED  → coalesce 150ms → watcher.kick()           │
│      TYPE_WINDOW_STATE_CHANGED:                                        │
│        launcher       → onTargetNotOnTop()   （真·回桌面）             │
│        systemui       → 忽略（只打日志）      ← v39 闪烁修复            │
│        其他           → watcher.kick()                                 │
│      activeWindowPackage(): getWindows() 里 focused+visible 的包名     │
│ B. ForegroundWatcherService（1.5 s 轮询，MacroDroid 同款）              │
│      mruPackage()      = UsageStats.getLastTimeUsed() 最大             │
│      freshTargetBg()   = 20 s 内目标包最新生命周期是 BG                │
│      freshTargetFg()   = 5 s 内有目标 RESUMED（正证据）                │
└───────────────────────────────┬───────────────────────────────────────┘
                                ▼
                    pollOnce() 决策（§3 优先级表）
                                ▼
        ForegroundTracker.reconcile(pkg, strongEvidence)
                    │ 状态机：inTarget true/false
                    ├── enter()  → SettingsController.applyTargetState()
                    └── exit()   → SettingsController.applyNormalState()

     （旁路，与上面完全无关）AutoClicker：安装器窗口 → 点 button1 / button2
```

关键设计取舍：**两个证据源都读、只决策一次**。任何"先按事件翻状态、再被轮询纠正"
的写法都会产生 50–400 ms 的可见闪烁（R13/R14 就是这么来的）。

---

## 3. 决策优先级（`ForegroundWatcherService.pollOnce` 实际顺序）

| 序 | 条件 | 动作 | 代码 |
|---|---|---|---|
| 0 | `!Prefs.enabled` | 直接返回 | :203 |
| 1 | 有待完成的解锁恢复 | 先试一次（最多 2.5 s） | :207 → `onWatcherTick` |
| 2 | `usageTop` 取 MRU；为空则退回 5 min 事件流 | — | :233-238 |
| 3 | `active` = focused+visible 窗口包名 | — | :239 |
| 4 | 2.5 s 内有目标 RESUMED 且 active 是目标 | 直接把 `usageTop` 当目标（跳过滞后） | :246-255 |
| 5 | 目标包最新生命周期是 BG 且未被消费 | `EXIT`（**除非**两个源都说目标在屏上） | :265-281 |
| 6 | 聚焦窗口是 launcher / recents / 搜索 | **以它为准**（唯一例外：2.5 s 内目标 RESUMED） | :284-301 |
| 7 | 聚焦窗口是别的真实 app | 以它为准 → `EXIT` | :302-306 |
| 8 | 聚焦窗口是目标，但 UsageStats 不认 | hold，满 1.5 s 接受；不足则快轮询；打完 4 拍继续等（**不否决**） | :307-344 |
| 9 | 完全读不到窗口 | 只用 `usageTop`（这就是 MacroDroid 的全部逻辑） | :345-350 |
| 10 | — | `ForegroundTracker.reconcile(decision, strong)` | :351-357 |

状态机侧还有两道护栏（`ForegroundTracker`）：

- `postExitEnterAllowed()` :178 — EXIT 后 2 s 内重进必须"有新鲜 FG 事件"，挡掉将死窗口的残留事件。
- `onTargetNotOnTop()` :212 — ENTER 后 1.5 s 内收到 home/recents 信号时，如果 live 窗口还是目标、或 ENTER 附近有目标 RESUMED，就忽略这条信号（v36）。

---

## 4. 关键参数（改之前先读注释）

| 常量 | 值 | 位置 | 作用 |
|---|---|---|---|
| `POLL_ACTIVE_MS` | 1500 | `ForegroundWatcherService` :35 | 稳态轮询（= v32，实测 1.1% CPU） |
| `POLL_FAST_MS` | 400 | :37 | 证据矛盾时的追击节奏 |
| `FAST_TICKS_MAX` | 4 | :39 | 快轮询硬上限，防止变成常态 |
| `ENTER_SUSTAIN_MS` | 1500 | :41 | focused 目标窗口持续多久才接受 ENTER |
| `POLL_IDLE_MS` | 8000 | :43 | 熄屏/锁屏时的空转 |
| `POLL_PINNED_MS` | 2000 | :45 | 固定应用时的廉价检查 |
| `POST_EXIT_GUARD_MS` | 2000 | `ForegroundTracker` :38 | 退出后重进护栏 |
| `RECENTS_CLOSE_GUARD_MS` | 1500 | :28 | 残留卡片事件护栏 |
| `SAME_DIALOG_MS` | 8000 | `AutoClicker` :66 | 同一个安装弹窗只点一次 |
| `WATCH_EVERY_MS` | 400 | `AutoClicker` :78 | 安装器窗口在场时的观察节奏（v44 起替代固定 burst） |
| `WATCH_MAX_TICKS` | 150（60 s） | :80 | 单次安装硬上限，防止卡死轮询 |
| `WATCH_IDLE_TICKS` | 3（1.2 s） | :82 | 无安装器窗口即停 |
| `WATCH_UNKNOWN_TICKS` | 25（10 s） | :84 | 陌生安装器界面放弃时间 |
| `minGap` | `max(48dp, 取消按钮宽×0.5)` | `tapPositiveByGeometry` | v46：几何兜底安全阀（旧值是 120 px） |
| `GEOMETRY_RETRY_MS` | 2500 | `AutoClicker` | v50：几何点击的退避间隔（节点点击仍是 8 s 幂等） |

CPU 实测（DUT 桌面稳态 60 s，`/proc/<pid>/stat` 的 utime+stime）：
v37(1000 ms)=1.6% → **v38/v43(1500 ms)=1.1%**。v32"慢"的真因是 2×1500 ms 防闪 hold，不是轮询间隔。

---

## 5. 配置项（SharedPreferences `apptrigger_prefs`）

| key | 类型 | 默认 | 含义 |
|---|---|---|---|
| `targets` | string | `com.unionpay` | 逗号分隔目标包 |
| `enabled` | bool | true | 总开关（同时决定 watcher 服务是否运行） |
| `exit_mode` | string | `fixed` | `fixed` = 退出后 反色关+深色开；`restore` = 还原进入前快照 |
| `recover_order` | string | `invert_first` | 退出时先关反色再开深色（闪烁更少） |
| `idle_stop` | bool | false | 10 s 无触摸暂停检测（默认关） |
| `idle_timeout_sec` | int | 10 | 10–120 |
| `has_snap`/`snap_night`/`snap_invert` | bool/int/int | — | 进入前快照 |
| `last_error` | string | — | 诊断屏显示 |
| **`auto_install`** | bool | **false** | v43 自动点击安装器弹窗 |

---

## 6. 权限与前置条件

| 项 | 命令 / 位置 | 说明 |
|---|---|---|
| 写安全设置 | `adb shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS` | 正常 app 装不上这个权限，adb 授权即可（或签平台签名放 `/system/priv-app`） |
| 用途访问 | 设置 → 特殊应用权限 → 使用情况访问 | 走 AppOps，**不要**用 `checkSelfPermission` 判断 |
| 无障碍 | 设置 → 无障碍 → AppTrigger | 主检测路径；`install -r` **会清空**这个列表，必须重设 |
| 无障碍 flags | `res/xml/accessibility_config.xml` | 必须有 `flagReportViewIds`（否则 `getViewIdResourceName()` 全 null）和 `canPerformGestures` |

---

## 7. 构建 / 部署 / 回归（可复制）

### 7.1 手动 aapt2 构建（v46 实际使用，Windows 本机，无需 gradle）

```bash
SDK=/c/tools/android-sdk-windows; BT=$SDK/build-tools/36.1.0-rc1; AJ=$SDK/platforms/android-33/android.jar
# manifest 需要临时注入 package（AGP 才会做的事，aapt2 手动要自己给）
sed 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android">|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.apptrigger">|' \
  app/src/main/AndroidManifest.xml > $W/AndroidManifest.xml
$BT/aapt2 compile --dir app/src/main/res -o $W/res.zip
$BT/aapt2 link -o $W/base.apk -I $AJ --manifest $W/AndroidManifest.xml -R $W/res.zip \
  --java $W/gen --auto-add-overlay --version-code 46 --version-name v46 \
  --min-sdk-version 29 --target-sdk-version 31 --debug-mode
javac -source 8 -target 8 -bootclasspath $AJ -d $W/classes $(find app/src/main/java $W/gen -name '*.java')
java -cp $BT/lib/d8.jar com.android.tools.r8.D8 --min-api 29 --lib $AJ --output $W $(find $W/classes -name '*.class')
python -c "import zipfile;z=zipfile.ZipFile(r'$W/base.apk','a',zipfile.ZIP_DEFLATED);z.write(r'$W/classes.dex','classes.dex');z.close()"
$BT/zipalign.exe -f 4 $W/base.apk $W/aligned.apk
java -jar $BT/lib/apksigner.jar sign --ks ~/.android/debug.keystore --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android --out AppTrigger-v46-portable.apk $W/aligned.apk
```

### 7.2 远端 gradle 构建（历史方式）

构建机：`android@10.83.3.99:/data/08_AI/MarcoDroid_self`（Gradle 7.6 随仓库携带）

```bash
# 1) 上传改动（源码在 C:/Users/android/rea_work/MarcoDroid_self/…）
sftp> put app/src/main/java/com/example/apptrigger/*.java  → 同路径

# 2) 编译
cd /data/08_AI/MarcoDroid_self && ./gradle/gradle-7.6/bin/gradle :app:assembleDebug --no-daemon -q
md5sum app/build/outputs/apk/debug/app-debug.apk

# 3) 安装 + 修复被 install -r 清掉的无障碍绑定
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> shell settings put --user 0 secure enabled_accessibility_services \
  'com.arlosoft.macrodroid/.triggers.services.MacroDroidAccessibilityServiceJellyBean:li.songe.gkd/com.google.android.accessibility.selecttospeak.SelectToSpeakService:com.example.apptrigger/.TriggerAccessibilityService'
adb -s <serial> shell settings put --user 0 secure accessibility_enabled 1
adb -s <serial> shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS
```

回归测试前**必须**：`svc power stayon true`（或 `settings put global stay_on_while_plugged_in 15`），
确认 `dumpsys power | grep mWakefulness` = `Awake` 且 keyguard `showing=false`。
否则 ScreenGate 会让检测"暂停"，所有结果都是假 0。

验证脚本套路（每轮都记录 `settings get secure accessibility_display_inversion_enabled`）：

| 场景 | 期望 |
|---|---|
| 启动目标 app | 反色 1（≤1 s） |
| HOME / 返回桌面 | 反色 0（≤0.8 s） |
| 最近任务点卡片回 app | 反色 1（≤2 s） |
| 桌面静置 40 s | 反色恒 0，日志无 `EXIT/ENTER` 抖动 |
| 139 邮箱：切"笔记"页 / 左滑返回 | 不闪（日志只有 `systemui window event ignored`） |
| 应用宝装完一个包 | 日志 `clicked android:id/button1` → 之后 `clicked android:id/button2 (done)` |

日志过滤：`logcat -s TriggerAccSvc:V AutoClick:V ForegroundWatcher:V ForegroundTracker:V`

---

## 8. 踩过的坑（接手前必读）

1. `install -r` 会清空 `enabled_accessibility_services` → 装完必须重设，否则"完全不工作"。
2. `PACKAGE_USAGE_STATS` 是 signature\|privileged，user build 上 `checkSelfPermission` **永远 DENIED**，
   但 AppOps 可能是 allow。用 `AppOpsManager.checkOpNoThrow("android:get_usage_stats")`。
3. 熄屏 / 锁屏时 ScreenGate 暂停检测，此时手动测试的结论全部无效。
4. `queryUsageStats(INTERVAL_*, now-60s, now)` 会返回**空**（bucket 从零点开始），必须用日级窗口。
5. HMD 的 launcher 不更新 `lastTimeUsed` → MRU 长期停在上一个 app，会让"桌面常亮反色"。桌面判定必须以**聚焦窗口**为准。
6. `com.android.systemui` 的窗口事件 ≈ 状态栏/导航栏/边缘返回手势，**不是** home 信号。
7. `getViewIdResourceName()` 需要 `flagReportViewIds`；没有它，一切"按 id 判角色"都是空。
8. 判安装弹窗**不能**用 `contains("install_confirm")` —— `uninstall_confirm` 也包含它，
   会把"确定卸载"点下去。规则：取最后一个 `/` 之后的部分，要求 `startsWith(marker)`。
9. 无障碍节点树会在事件到达时整体失效，走树中途 `getChild()` 可能返回 null（表现为"按钮消失"）→
   用框架的 `findAccessibilityNodeInfosByViewId`，并做多次重试。
10. 应用宝会掉登录态，掉登录后只剩"微信登录/QQ登录"页面，无法复现更新流程。
11. 设备上还装着 GKD（`li.songe.gkd`）和 MacroDroid 的辅助服务，它们也在收事件；调试时别把它们的日志当成自己的。

---

## 9. 版本演进（只记"为什么"）

| 版本 | 改了什么 | 触发问题 |
|---|---|---|
| v28 | 按 MacroDroid 方式只用 UsageStats MRU | 对齐原机行为 |
| v30 | BG 事件加消费水位线 | 同一事件每拍重读，决策被饿死 |
| v31 | BG 按包分组；strongEvidence 跳过护栏 | devmanager Splash→Main 被误判退出 |
| v32 | 加 ENTER hold 防开屏闪 | 启动闪 |
| v33 | AppOps + fail-open | HMD 零检测 |
| v34 | 矛盾时 400 ms 快轮询 | 感知慢 |
| v37 | 退役 idle gate | 无触摸事件导致永久冻结 |
| v38 | 桌面/最近任务表面优先；hold 用尽改 DENY | HMD 桌面常亮反色（ping-pong） |
| v39 | SystemUI 事件不再当 home | 139 邮箱滚动/切页闪烁 |
| v40 | DENY 改为"持续 1.5 s 就接受" | 从最近任务回 app 时不反色 |
| v41/v42 | 选择器：拼音序 + 图标 + 搜索 + 已选置顶 | 找不到 app |
| v43 | 系统安装器弹窗自动点击 | 应用宝批量更新要 2×N 次手点 |
| v44 | contentChanged + 持续盯 + 几何兜底 | 服务侧树里没有 button1，固定 burst 用完就死 |
| v45 | 去掉 includeNotImportantViews / 多余窗口探测 | 压 CPU |
| v46 | dp 阈值 + 1500 节点 + 单按钮"完成" | 换机型/换分辨率会漏判；成功页只有"完成" |
| v47 | 未知来源警告页（`message` + 无 `alertTitle`）/ 单点笔画 `lineTo` / 手势回调 | DUT 上侧载链路断在警告页；注入手势静默丢失 |
| v50 | 几何点击改为"重试 + 继续盯"（`GEOMETRY_RETRY_MS`） | 一次注入被丢弃就放弃太脆弱 |
| v53 | `refreshTree()` 逐层 refresh 绕过子节点缓存 | 服务侧树缺 `button1`，疑似缓存过期（实测本机仍缺） |
| v55 | 失败页 `install_failed*` 也按完页处理 | 失败页不点掉会卡住整批 |
| v56~v62 | SmartDark 一键开启（默认 ON） | 开发者选项每次开机重置，手动翻太麻烦 |\n| v63~v65 | 开机自动保持 | 用户不可能每次开机手动点一次 |

---

## 10. v43 新功能：系统安装器弹窗自动点击

### 10.1 用户流程（应用宝）

```
应用宝 → 应用更新 → 一键更新（批量下载）
        ↓ 下载完成，交给系统安装器
   [确认弹窗]  标题=app名  正文="要更新此应用吗？"  按钮=取消 / 更新
        ↓ 自动点 button1（更新）
   安装中 …（应用宝继续下一个）
   [成功弹窗]  正文="已安装应用。"                按钮=完成 / 打开
        ↓ 自动点 button2（完成，绝不点"打开"）
   应用宝弹下一个安装确认 → 循环
```

### 10.2 判定规则（**只用资源 id，不用文案**）

| 步骤 | 依据 | 结果 |
|---|---|---|
| 窗口归属 | `root.getPackageName()` 含 `packageinstaller` / `packagemanager` | 否则完全不碰（应用宝自身界面永不点击） |
| 屏幕类型 | id 最后一段 `startsWith("install_success")` | 成功页 |
|  | id 最后一段 `startsWith("install_confirm")` | 确认页 |
|  | 都不是 | 打日志 + 落地一份控件树，**不点** |
| 按钮 | 确认页 → `android:id/button1`；成功页 → `android:id/button2`（缺失时退 `button1`） | 语言无关 |
| 幂等 | `pkg + 标题 + 屏幕类型` 8 s 内只点一次 | 重试风暴不会连点 |
| 点击 | `ACTION_CLICK` → 可点祖先 → `dispatchGesture` 兜底 | 三种 ROM 实现都能点 |

### 10.3 已验证 / 待验证

已验证（HMD HH0001VAK0440900089）：

- 安装确认弹窗（`com.google.android.packageinstaller`）的 id 集：
  `alertTitle` / `install_confirm_question_update` / `buttonPanel` / `button2=取消` / `button1=更新`
- 成功弹窗 id 集：`install_success` / `button2=完成` / `button1=打开`
- 用**卸载确认弹窗**做的安全回归：本类正确判为 "unknown installer screen"，
  **没有**误点"确定"（`uninstall_confirm` 不被当成安装弹窗），控件树 dump 也证明
  服务侧能看到 `button1/button2` 且 `clickable=true`。

待验证：整条应用宝链路（设备上的应用宝已掉登录态，只剩微信/QQ 登录页）。
登录后按 §7 的场景表跑一遍即可，日志里应出现
`clicked android:id/button1 (positive) on <app>` → `clicked android:id/button2 (done) on <app>`。

### 10.4 开关与测试入口

配置页第 5 节：

- **Auto-click the install prompt** 复选框（默认关）→ `Prefs.KEY_AUTO_INSTALL`
- **Click the install prompt on screen NOW** 按钮 → 一次性手动点击，用于现场验证
- 诊断屏显示 `Auto-install clicker: ON — clicked install on 美团 (clicks=3)`

---

## 11. v44 — 自动点击真正跑通（2026-11-27 实测 60+ 应用批量更新）

§10 的结论「纯 id 判角色就够了」在现场被推翻了一次，原因不在 id，而在**无障碍树本身**。

### 11.1 关键发现：服务侧的树里没有 button1

在同一秒、同一个窗口（`type=1 active=true focused=true`），两个观察者看到的树不同：

| 观察者 | 结果 |
|---|---|
| 我们的 AccessibilityService | `buttonPanel → LinearLayout → Button button2(取消)`，**没有 button1** |
| `adb shell uiautomator dump` | `buttonPanel → LinearLayout → button2(取消) [663..823] / button1(更新) [823..983]` |

`findAccessibilityNodeInfosByViewId("android:id/button1")` 返回空、全量遍历也没有这个节点，
所以「按 id 判角色」空转：日志里刷的是
`no button yet, screen=confirm ids=…install_confirm_question_update…,android:id/button2`。
更致命的是**固定的重试 burst 用完就彻底放弃**（8 s / 10 次），而那时按钮还没进树、之后弹窗静止
不再产生任何事件 —— 弹窗就一直挂在那里，看起来像"完全不工作"。

三个修正，缺一不可：

1. **改成"安装器窗口在场就持续盯"**：`WATCH` runnable 每 400 ms 一次，最长 60 s；
   无安装器窗口 3 tick 后停、未知界面 25 tick 后停、点掉即停。稳态零开销（只因事件启动）。
2. **`android:id/button1` 缺失时走几何兜底**：AlertDialog 的按钮条按视图顺序
   `[negative][positive]` 排在**结束边**，所以 positive 的左边界 == negative 的右边界
   （本机两者均 160 px，共享 x=823）。守卫是"右侧空位 ≥ 120 px 才点"，即确认真的还存在第二个按钮：
   - 确认态：取消在 [663..823]，右侧空 190 px → 点 (903,1355) ✅
   - 准备态：取消是唯一按钮，与结束边齐平（空 30 px）→ **不点**，绝不可能误触取消
3. **订阅 `typeWindowContentChanged`**（GKD 的 eventTypes 也正是
   `WINDOW_STATE_CHANGED + WINDOW_CONTENT_CHANGED`）：让它能在弹窗内容变化后重新取树。
   顺带补了 `flagIncludeNotImportantViews`（能让容器层可见，v45 因 CPU 又去掉了）。

### 11.2 第二处修正：`install ForegroundWatcherService` 没起来

反复 `adb install -r` 之后，无障碍服务会自己回来，但 `ForegroundWatcherService`（START_STICKY）
没有立刻被系统重启 —— 结果"反色跟随"整条功能静默失效（日志里连 `hb` 心跳都没有），
看起来像是新功能把老功能搞坏了。修法：`TriggerAccessibilityService.onServiceConnected()`
里调 `ensureWatcherRunning()`，用一个可靠的锚点把 watcher 拉起来：

```
if (!Prefs.enabled(this)) return;
if (ForegroundWatcherService.isRunning()) return;
Log.i(TAG, "watcher not running — starting it from the a11y service");
ForegroundWatcherService.start(this);
```

### 11.3 实测结果（HMD HH0001VAK0440900089）

| 项 | 结果 |
|---|---|
| 60+ 应用批量更新 | 连续跑通，`建议更新` 从 60+ 降到 1；日志成对出现 `button1 (positive)` → `button2 (done)` |
| 失败安装（Play Protect 无网扫描失败） | `未安装应用。` 页面同样被 `button2 完成` 收掉，不卡流程 |
| 反色跟随回归 | 139邮箱 → `invert=1`（0.3 s），HOME → `invert=0`（0.3 s），2/2 |
| watcher 自愈 | 装完不手动开配置页，日志出现 `watcher not running — starting it` 且心跳恢复 |
| 误点风险 | 全程无 `clicked ... button2` 出现在"确认态"（即从未点过取消） |

### 11.4 版本与取舍

- `v44`（md5 `a71490f2…`）= 现场验证跑通的那一版（含 contentChanged + includeNotImportantViews）
- `v45`（md5 `0e0a0cef…`）= 去掉两个纯开销项（`flagIncludeNotImportantViews`、
  SystemUI/null 事件的窗口探测、每秒窗口树 dump），逻辑与 v44 相同，用于压 CPU
- 已知现象：Play Protect 会拦截部分应用；无网时扫描失败 → `未安装应用。`（非本功能问题）

---

## 12. v46 — 跨机型 / 跨 Android 版本加固

目标：换一台不同分辨率、不同 Android 版本、不同 OEM 安装器的机器时，行为不能退化，更不能点错。

### 12.1 结论（先看这个）

| 维度 | 结论 | 依据 |
|---|---|---|
| 屏幕尺寸 / 密度 | 天然兼容 | 所有点击坐标来自实时 `getBoundsInScreen()`，无硬编码屏幕坐标 |
| Android 版本 | 大概率兼容，且失败安全 | 判定全靠资源 id；不认识 → `unknown` → 10 s 后放弃，绝不猜 |
| OEM 自绘安装器 | 可能失效但绝不误操作 | 包名含 `packageinstaller/packagemanager` 才介入；id 不匹配就停手 |

### 12.2 五处改动

1. **几何兜底阈值 120 px → dp**（`AutoClicker.tapPositiveByGeometry`）
   旧值 120 px 在 420 dpi 上是 46 dp，在 240 dpi 上是 80 dp —— 低密度屏会把"真有两个按钮"误判成"只有一个取消"，于是永远不点。
   新判据 `minGap = max(48dp, 取消按钮宽度 × 0.5)`，落点取 `取消.right + free/2`（第二个按钮中心），密度无关。
2. **`flatten()` 节点上限 400 → 1500**
   新版全屏安装页（权限列表）可能超过 400 节点，BFS 截断会静默丢掉按钮行。`findAccessibilityNodeInfosByViewId` 不受影响，只有 walk 兜底受影响。
3. **`idsOf()` 打印上限 12 → 24**，陌生 ROM 一次看全 id。
4. **unknown 时打印自识别日志**：`MANUFACTURER / MODEL / sdk / 分辨率 / density / 安装器包名`，一份日志即可判断机型。
5. **成功页只有"完成"时点它**（`lonePanelButton()`）
   仅当 `android:id/buttonPanel` 内**恰好一个** clickable 时才点：
   - 一个按钮 → 必然是"完成/Finish"，直接点（无需读文案）
   - 两个按钮 → 不读文案无法区分"完成"与"打开" → **放弃等待**，绝不点"打开"
   - 旧代码在此 fallback 到 `button1`，而双按钮布局里 `button1` 就是"打开"，会误启动 app —— v46 修掉的隐患。

### 12.3 换机 5 分钟验证法

```bash
adb logcat -c; adb logcat -s AutoClick
# 手动触发一次安装弹窗，然后看：
#   正常      -> clicked android:id/button1 (positive) on <app>
#   陌生 ROM  -> installer screen=unknown ids=...  +  unrecognised installer: <MODEL> sdk=<N> ...
```
看到 `unknown` 就把日志里的真实 id 加进 `ID_CONFIRM` / `ID_SUCCESS`（两者都是 `startsWith` 比较，加前缀即可）。

### 12.4 v46 实测（Phoenix A10 / Android 16 / 1080x2436 @420dpi）

| 项 | 结果 |
|---|---|
| 反色跟随回归 | 目标 app 前台 `invert=1`，HOME `invert=0`，2/2 |
| watcher 心跳 | `ForegroundWatcher: watcher started, active=1500ms` 正常 |
| 无障碍绑定 | `Bound services: AppTrigger ... capabilities=33`（含手势） |
| 自动点击 | 本机无应用宝；已用真实安装弹窗做端到端验证，结果见 `REVIEW_REPORT_v46.md` §3.4 |
| 部署 | 已手动安装到 HMD（HH0001VAK0440900089）；批量队列结果见 `REVIEW_REPORT_v46.md` §3.4 |

### 12.5 新增坑

- **覆盖安装可能换签名**：本机 debug key 与设备历史版本证书不同（`6c2d23…` vs `2ade46…`），`install -r` 报 `UPDATE_INCOMPATIBLE`，只能先 `uninstall`。
- **重装后必须重新授权**，否则功能静默失效：
  ```bash
  adb shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS
  adb shell appops set com.example.apptrigger GET_USAGE_STATS allow
  adb shell settings put secure enabled_accessibility_services com.example.apptrigger/com.example.apptrigger.TriggerAccessibilityService
  ```
- **直接写 prefs 文件后必须 `am force-stop` 再启动**：SharedPreferences 已缓存在内存，写盘不生效，表现为"文件里配置对、功能不认"。恢复顺序：
  ```bash
  adb shell "run-as com.example.apptrigger sh -c 'cat > shared_prefs/apptrigger_prefs.xml'" < backup.xml
  adb shell am force-stop com.example.apptrigger
  adb shell am start -n com.example.apptrigger/.ConfigActivity
  ```
- **手动 aapt2 构建必须显式给** `--version-code / --min-sdk-version / --target-sdk-version / --debug-mode`，否则 versionCode=0、targetSdk=0 会被拒装，`run-as` 也不可用。


---

## 13. 对标 MacroDroid（审计，2026-11-28）

依据：`MacroDroid_REA_AppTriggerDesign.md`（6.1.5 静态反编译 + 6.2.8 复核，含 evidence id）。
结论：**两者是同一权限层级的不同取舍**——MacroDroid 是通用宏引擎，我们是单用途工具。

### 13.1 逐项对照

| 维度 | MacroDroid 6.2.8 | AppTrigger v46 | 判定 |
|---|---|---|---|
| 前台检测 | 单一 UsageStats 1.5 s 轮询（`byd.doInBackground`） | 双源：UsageStats + a11y 聚焦窗口；事件即时唤醒 | **我们更准**（MacroDroid 在桌面/最近任务上会把残留 app 当顶部） |
| 检测时延 | 最坏 1500 ms | launch ≈155 ms（150 ms 合并 + 事件） | **我们更快 10×** |
| 熄屏/锁屏 | 无闸门，循环照跑 | `ScreenGate` 冻结，解锁立即校准 | **我们省电** |
| 固定应用 | 仅在自己确认框里判 `getLockTaskModeState()` | `PinGate` 冻结全部前台检测，2 s 廉价检查 | **我们更稳** |
| 深色写入 | `enableCarMode` 包住 + 写两次 | 同技术（`SettingsController`） | 持平 |
| 提权 | root `su` → adb grant → Shizuku | adb grant / priv-app 平台签名 | **我们少两条路**（见 13.3） |
| 安装器点击 | 无内置；靠通用 UI Interaction（文本/坐标） | 资源 id 判角色 + dp 几何兜底 + 单按钮判定 | **我们更确定**（多语言/多分辨率不脆） |
| 失败可见性 | toast | 诊断行 + logcat + 控件树落盘 | **我们更好调试** |
| 体积 | 数十 MB / 54155 类 | 50 KB / 3188 行 | — |

### 13.2 抄对了的三件事

1. **1.5 s UsageStats 轮询**：不是我们自创，MacroDroid `ApplicationLaunchedTrigger` 就是固定 1500 ms 睡眠循环（§1.6）。我们保留它当兜底，只在上面加了窗口证据。
2. **carMode 包裹写 `ui_night_mode`**：直接写 Secure 在 Android 10+ 可能不刷新 UI，MacroDroid 用 `enableCarMode(0)/disableCarMode(0)` 强制重载，写两次保险。我们照抄，实测生效。
3. **a11y 事件组合**：MacroDroid 订阅 `WINDOW_STATE_CHANGED + WINDOW_CONTENT_CHANGED`，和 GKD 一致；我们再加 `WINDOWS_CHANGED` 拿到窗口增删。

### 13.3 MacroDroid 比我们强的地方（真实差距）

| 差距 | 影响 | 我们的现状 |
|---|---|---|
| root 回退（`su -c settings put ...`） | 普通用户没 adb 时的唯一出路 | 无。BSP 场景用 priv-app 平台签名可覆盖，产品化时是缺口 |
| Shizuku 通道 | 同上，免 root 提权 | 无 |
| 通用宏（任意 trigger/action） | 能覆盖我们没做的场景 | 刻意不做，单用途换低占用 |

**结论**：差距只在"提权通道"和"通用性"，不在核心算法。我们没有理由照搬它的架构——它 90% 的复杂度（宏解析、约束、变量）对这个需求是纯开销。

### 13.4 我们明显更强、且必须守住的地方

- **窗口证据优先于 UsageStats**（R10/R11）：MacroDroid 单源方案在 HMD 上就是"桌面常亮反色"的根因（§8 坑 5）。
- **失败安全**：不认识的安装器界面宁可不动（`unknown` → 10 s 停），MacroDroid 的 UI Interaction 会按坐标盲点。

---

## 14. 优化建议（评审用；未实施，按收益排序）

每条都标了证据位置，方便 review 时逐条否掉或立项。

### P0 — 正确性 / 性能（建议下一版做）

| # | 建议 | 依据（证据） | 风险/代价 |
|---|---|---|---|
| O1 | **AutoClicker 的 400 ms 树遍历搬到独立 HandlerThread** | `AutoClicker.WATCH` 跑在 `Looper.getMainLooper()`（:86）；每 tick 调 `flatten()`（最多 1500 节点）+ 跨进程 `getBoundsInScreen()`。安装期间主线程每 400 ms 干一次重活 | 改动约 30 行；点击仍需回主线程（`dispatchGesture` 可在任意线程，`performAction` 建议主线程） |
| O2 | **复用 `flatten()` 的容器** | 每 tick `new ArrayList` + `new ArrayDeque`（:552-568），60 s 内 150 次分配 | 低；需注意不可重入 |
| O3 | **幂等 key 加窗口 token** | `key = pkg + title + screen`（:256），同名包连续重装（同版本）会被 `SAME_DIALOG_MS` 误挡 8 s | 低 |
| O4 | **`lonePanelButton` 扩展到"整窗唯一 clickable Button"** | 当前只认 `android:id/buttonPanel`（:459），非 AlertDialog 的自绘单按钮页不处理 | 中；必须要求 className 含 Button 且全窗仅 1 个，否则会误点 |

### P1 — 体验

| # | 建议 | 依据 | 风险 |
|---|---|---|---|
| O5 | 配置页加"一键授权"（跳 3 个系统页 + 显示当前状态） | 每次重装都要手敲 3 条 adb（§12.5），现场成本高 | 低 |
| O6 | 状态行加"最后一次点击时间 + 包名" | 现在只有 `clicks=N`（`AutoClicker.status` :109） | 低 |
| O7 | targets 导入/导出（JSON 分享） | 包列表靠手点（R12），换机要重配 | 低 |

### P2 — 系统功耗 / 内存

| # | 建议 | 依据 | 风险 |
|---|---|---|---|
| O8 | 自适应轮询：亮屏无目标 1500→2500 ms | v37(1000 ms)=1.6%、v38(1500 ms)=1.1%，斜率约 0.1%/100 ms；但 2500 ms 会把退出延迟拉到 2.5 s | 与 R4"关闭要快"冲突，需 A/B 后再定 |
| O9 | `typeWindowContentChanged` 只在安装器窗口期间有价值，但订阅是静态配置 | `accessibility_config.xml` 无法动态改；现靠 `onEvent` 首行 `isInstaller(pkg)` 提前 return（:139） | 无法再优化，除非放弃 contentChanged（v44 已证明必需） |
| O10 | 去掉 `ConfigActivity` 的包列表全量 `queryIntentActivities` 缓存 | 打开配置页时约 200 个 `ResolveInfo`；关闭即释放 | 低；只影响打开速度 |

### 不建议做

| 项 | 原因 |
|---|---|
| 文本/多语言兜底 | 用户明确否决；且 `uninstall_confirm` 类误判是真实风险（§8 坑 8） |
| `WATCH_MAX_TICKS` 加大 | 用户明确保持 150（60 s） |
| 引入 root/Shizuku 提权 | 本场景走 priv-app 平台签名即可，加通道会扩大攻击面与维护成本 |


---

## 15. DUT 实测（2026-11-28，`LBTSUKJRTSM749C6` / HYMA A10 / Android 16 / 1080×2436@420）

完整证据见 `REVIEW_REPORT_v55_DUT.md`。结论先行：

| 界面 | 结果 |
|---|---|
| 未知来源警告页（`message` + Cancel/Continue） | ✅ 自动点 Continue（`screen=warn`） |
| 安装确认页（`install_confirm_question`） | ⚠️ **本 ROM 点不到**，安全等待（§15.2） |
| 成功页（只有"完成"） | ✅ 自动点掉（`screen=success`） |
| 失败页（只有"Done"） | ✅ 单按钮规则点掉（`screen=failed`） |
| 反色跟随回归 | ✅ `invert 1 → 0`，2/2 |
| 稳态 CPU | ✅ 1.1%（22 jiffies/20 s @launcher），与 v38/v46 同级 |

### 15.1 判定规则（全部是 id，不读文案）

- `warn`：`android:id/message` 存在 **且** `android:id/alertTitle` 不存在 **且** 无 `uninstall*` id。
  第三条是给卸载确认页留的安全阀——两者布局完全一样，点错就是删数据。
- `failed`：id 末段以 `install_failed` 开头（如 `install_failed_invalid_apk`），只按"按钮条唯一按钮"点。
- 顺序：`success` → `confirm` → `failed` → `warn`，先命中先处理。

### 15.2 本 ROM 的两个硬限制（不是代码问题）

1. **确认页的 `button1` 不在无障碍树里。** 同一毫秒同一窗口，服务看到 `buttonPanel → [button2 Cancel]`，uiautomator 看到两个按钮。已排除：标志位（`accessibilityFlags=0x53` 实测生效）、缓存（`refresh()`/`refreshTree()`）、文本实时查询、另一个窗口（`dumpsys window` 证明按钮在对话框窗口内）。结论：该 ROM 只对 UiAutomation 类连接暴露它。
2. **注入手势被 InputDispatcher 丢弃**：`Untrusted touch due to occlusion by /1000` + `Dropping untrusted touch event`。同坐标 `adb shell input tap`（可信）立刻生效。因此几何兜底在本机永远无效——它只能当"其他 ROM 的兜底"，不能当主力。

### 15.3 交接要点

- 服务侧树缺按钮时，日志一定是这一对：`positive button not in tree — tapping geometry (...)` 紧跟 `gesture geometry completed`，然后 `InputDispatcher: Dropping untrusted touch event`。看到这个组合就别再调参数了，是平台限制。
- 想在这台机器上跑通整条链，只有两条路：给安装器/来源授予安装权限走 AOSP 布局（应用宝场景本来就是这样），或引入 root `input tap` 通道（默认不做）。


---

## 16. SmartDark（开发者选项 “Override force-dark”）— v62

### 16.1 它到底是什么（实测，不是推断）

DUT：`LBTSUKJRTSM749C6` / HYMA A10 / Android 16 / 1080×2436@420。

| 步骤 | 操作 | 结果 |
|---|---|---|
| 1 | `aapt2 dump resources MtkSettings.apk` | 该 ROM 把 AOSP 的 `force_dark_title` / `force_dark_summary` 改名为 **SmartDark**（"Override force-dark"），`development_settings.xml` 里的 preference key 是 **`hwui_force_dark`** |
| 2 | 手工进入开发者选项并打开该开关 | `getprop debug.hwui.force_dark` 由 `false` → **`true`** |
| 3 | 切换前后各 dump 一遍 `settings list secure/global/system` | **三个命名空间零差异**（`diff` 全部为空）→ 背后**没有** Settings 行，只有这个系统属性 |
| 4 | 重启验证 | `debug.*` 属性不持久 → 每次开机回落 `false`（与现场反馈一致） |

结论：**SmartDark = 易失系统属性 `debug.hwui.force_dark`**。它不属于 Secure 设置，所以 `WRITE_SECURE_SETTINGS` 帮不上忙。

### 16.2 两条路径（对应用户要求：量产机、非 root、普通设备）

| 路径 | 做法 | 适用 | 实测 |
|---|---|---|---|
| ① 静默直写 | 反射 `SystemProperties.set("debug.hwui.force_dark","true")` | 平台签名 / priv-app 等有 `debug_prop` 写权限的构建；开机（`BootReceiver`）与服务重连各试一次 | 本机 `untrusted_app` 被 SELinux 拒绝：`failed to set system property ... Permission denied` → 返回 false，**不弹任何界面** |
| ② 一键 UI | 用户点按钮 → 打开 `ACTION_APPLICATION_DEVELOPMENT_SETTINGS`（带 `:settings:fragment_args_key=hwui_force_dark` 高亮 + 自动先开 `development_settings_enabled`）→ 无障碍服务找行 → `ACTION_CLICK` → **回读属性** 确认 → 400 ms 后回到本应用的配置页 | 任意普通量产机（只要无障碍已开，本来就必需） | ✅ `prop=true`，点击 1 次，回读确认，自动返回 |

失败安全：属性回读不是 `true` 就**再点一次（最多 2 次）**，仍失败则停下并写清原因；从不盲点。

### 16.3 三个坑（都已修，附证据）

1. **`getRootInActiveWindow()` 只给首屏 35 个节点。** 开发者选项是虚拟化 RecyclerView，未滚动时树里根本没有目标行（`nodes=35 first=Developer options`）。同时发现**外层 ScrollView 的 `ACTION_SCROLL_FORWARD` 会返回 true 却一动不动**（27 次"成功"滚动，首行文本不变）。修法：只对 `RecyclerView` 发滚动，并加 `:settings:fragment_args_key` 深链高亮。
2. **事件风暴饿死验证回调。** Settings 滚动时持续发无障碍事件；早期实现每来一个事件就 `removeCallbacksAndMessages(null)` 重新排程，导致"点了 → 验证没跑 → 又点"，开关被反复翻转（`checked false->false / true->true` 交替）。修法：`queued` / `waiting` 两个守卫，**一次点击配一次验证**，验证期间忽略事件。
3. **`performGlobalAction(BACK)` 在这台机器上被丢弃**（与注入手势同源）。修法：成功后用显式 `Intent` 回到 `ConfigActivity`，不依赖全局返回。

### 16.4 参数与开关

| 项 | 值 | 说明 |
|---|---|---|
| `Prefs.KEY_SMART_DARK` | 默认 **true** | 配置页第 6 节复选框，勾选即"每次开机都保持开启" |
| `TICK_MS` | 450 ms | 找行节奏（仅在用户点了按钮后运行） |
| `MAX_TICKS` | 40（≈18 s） | 找行上限 |
| `VERIFY_MS` | 900 ms | 点击后回读属性的等待 |
| `MAX_CLICKS` | 2 | 防抖：最多点两次，绝不无限翻转 |
| 空闲开销 | 0 | `onA11yEvent` 首行是 `!pending` 判断，常态立即 return |

### 16.5 验证命令（换机 30 秒）

```bash
adb shell setprop debug.hwui.force_dark false      # 先置 off
# AppTrigger → 第 6 节 → "Enable SmartDark now"
adb shell getprop debug.hwui.force_dark            # 期望 true
adb logcat -d -s SmartDark | tail -5
# 期望：row click for "Override force-dark" ok=true (click #1)
#       one-tap done ok=true — one-tap: on
```


---

## 17. 开机自动保持 SmartDark — v65

### 17.1 实测结论（DUT `LBTSUKJRTSM749C6` / HYMA A10 / Android 16）

**v62 开机后不会保持**：属性回落 off，`BootReceiver` 只调 `applyIfEnabled()` → 普通机静写被 SELinux 拒（`Permission denied`），无人再跑 one-tap → 一直 off。

**v65 全自动恢复，重启实测**：

```
10:41   adb shell setprop debug.hwui.force_dark false   # 开机前关掉
10:42:01 SmartDark: boot: auto one-tap started=true
10:42:07 SmartDark: one-tap: row click for "Override force-dark" ok=true (click #1)
10:42:08 SmartDark: one-tap done ok=true — one-tap: on
10:42:10 getprop debug.hwui.force_dark = true
        topResumedActivity = launcher        # 自动回桌面，不停在设置页
```

开机到恢复约 **20 s**（a11y 重绑 3 s + 稳定等待 10 s + one-tap 7 s）。

### 17.2 触发链（两个坑都踩过并修掉）

| 环节 | 问题 | 修法 |
|---|---|---|
| `BootReceiver` | v63 首版依赖它设 `bootArmed`，但开机时有时不触发/日志缺失 | v64 改为**不依赖 boot flag**：a11y 服务连接即检查属性，60 s 节流防重连循环 |
| a11y 绑定 | 本 ROM 开机后 `enabled_accessibility_services` 已设置但 `Bound services:{}`（`Ignoring non-encryption-aware service`） | v65 `BootReceiver` 延迟 3 s **重写两个 secure settings** 触发绑定（幂等） |
| 返回路径 | 自动补开不能跳进 ConfigActivity 打扰用户 | `autoMode=true` 时 `finish()` 改为显式 `ACTION_MAIN/CATEGORY_HOME` 回桌面 |

### 17.3 开关与代价

| 项 | 值 |
|---|---|
| `Prefs.KEY_SMART_DARK_AUTO` | **默认 true**；配置页第 6 节复选框 `Auto re-enable after boot (flashes Developer options ~2 s)` 可关 |
| 开机 UI 打扰 | 约 7 s，期间会短暂闪开发者选项页（用户没碰手机时基本无感）；结束后自动回桌面 |
| 节流 | `lastAutoMs`，60 s 内只自动点一次；属性已 on 则完全不动 |
| 空闲开销 | 0（`onA11yEvent` 里 `!pending` 立即 return） |

### 17.4 普通机 vs 自家 ROM

- **普通量产机（当前方案）**：必须走 UI 自动 one-tap，因为 `debug.*` 属性普通 app 无写权限（实测 `u:r:untrusted_app_30:s0` vs Settings `u:r:system_app:s0`）。代价是开机闪 2~7 s。
- **自家 ROM 平台签名 priv-app**：`setDirect()` 开机静默生效，无 UI、无延迟——把 AppTrigger 装进 `system/priv-app` 并平台签名即可，代码无需改。

### 17.5 回归

| 项 | 结果 |
|---|---|
| 反色跟随 | `inTarget=1` → `home=0`，2/2 |
| 稳态 CPU | 22 jiffies / 20 s ≈ **1.1%**（同 v38/v46/v62） |
| crash / ANR | 0 / 0 |
| 开机后焦点 | 回到 launcher，不停在 Settings |
