# AppTrigger 追溯矩阵（FR / NFR / L → 设计 → 代码 → 验收）

> 本文件由 `python tools/gen_traceability.py` **从源码生成**，请勿手改。
> 内容指纹 `c962ae4eb97f`（33 条需求 / 113 个锚点）。指纹 = sha256(ID + 路径:行号 + 命中代码)，**源码一动就变**，与 commit 无关 —— CI 重生成后比对即可发现漂移。

## 0. 给接手者（人或 AI）的读法

1. **一条需求算“已实现”的判据**：下面每节都有 ≥1 个代码锚点 **且** 有 1 条可执行验收方式。
   锚点空着的（NFR-05、L-04、L-05）是“靠约束/方法学成立”，验收里给的是 grep 或测试手法，不是代码。
2. **要改某条需求**：先在 §1 找到它对应的类，再读 `docs/HDD_AppTrigger_v1.0.md` 里同名小节（§4.x），
   改完执行 `python tools/gen_traceability.py` —— 如果锚点被重命名/删掉，脚本会 exit 1 并列出缺口。
3. **要新增需求**：在 `tools/gen_traceability.py` 的 `ITEMS` 里加一条（id / title / design / anchors / verify），
   同时在 SRS 里加同名 FR，然后重跑脚本 —— 文档与代码不会脱节。
4. **ID 约定**：`FR-xx` 功能需求、`NFR-xx` 非功能、`L-xx` 平台限制、`S-xx` 安全发现、`T-xx` 待办。
   同一 ID 在 SRS / HDD / 本文 / 代码注释里指同一件事。

## 1. 总览（需求 → 主责类）

| ID | 需求 | 主责代码 | 锚点数 |
|---|---|---|---|
| **FR-01** | 目标应用监控（picker 唯一入口） | `ConfigActivity` · `Prefs` · `ForegroundWatcherService` · `ForegroundTracker` | 5 |
| **FR-02** | 双源前台检测 | `TriggerAccessibilityService` · `ForegroundWatcherService` · `ForegroundTracker` | 6 |
| **FR-03** | 退出策略与恢复顺序 | `Prefs` · `SettingsController` · `ForegroundTracker` | 6 |
| **FR-04** | 安装器自动点击 | `AutoClicker` | 6 |
| **FR-05** | SmartDark 一键写入 | `SmartDark` · `SettingsController` | 4 |
| **FR-06** | SmartDark 已 ON 时跳转到该条目 | `SmartDark` | 2 |
| **FR-07** | WiFi 磁贴（QS tile） | `WifiTileService` | 4 |
| **FR-08** | WiFi 三模式与能力学习 | `WifiMode` · `WifiViaInternet` · `WifiOneTap` | 6 |
| **FR-09** | 磁贴可添加 / 可移除（含降级） | `ConfigActivity` · `WifiTileService` | 6 |
| **FR-10** | 权限引导与自检 | `ConfigActivity` | 2 |
| **FR-11** | 手动测试通道 | `ConfigActivity` | 2 |
| **FR-12** | 开机自恢复 | `BootReceiver` · `ForegroundWatcherService` · `SmartDark` | 3 |
| **FR-13** | 状态与诊断展示 | `ConfigActivity` · `WifiMode` · `SettingsController` · `Prefs` | 4 |
| **FR-14** | 数值文案跟随配置 | `ConfigActivity` · `Prefs` | 4 |
| **FR-15** | START / STOP 动作拆分与各自顺序 | `Prefs` · `SettingsController` · `ConfigActivity` | 12 |
| **FR-16** | 权限按钮按真实授权状态着色 | `ConfigActivity` | 6 |
| **FR-17** | WiFi 磁贴副标题显示当前网络名（SSID） | `WifiName` · `WifiTileService` · `ConfigActivity` | 6 |
| **NFR-01** | 无目标不扫描 | `ForegroundWatcherService` | 2 |
| **NFR-02** | 息屏 / 锁屏零唤醒 | `ForegroundWatcherService` · `ScreenGate` | 3 |
| **NFR-03** | 交互 IPC 预算 ≤2 次/点击 | `WifiTileService` | 3 |
| **NFR-04** | 零周期磁盘写 | `Prefs` · `SettingsController` | 2 |
| **NFR-05** | 无 Alarm / 无 WakeLock | —（约束类） | 0 |
| **NFR-06** | 资源预算 | `ForegroundWatcherService` | 2 |
| **NFR-07** | 跨版本一致 | `WifiMode` · `WifiTileService` | 2 |
| **NFR-08** | 健壮性 | `ForegroundWatcherService` | 3 |
| **NFR-09** | 隐私 | `AutoClicker` · `TriggerAccessibilityService` | 2 |
| **L-01** | A13+ 第三方无法移除 QS 磁贴 | `WifiTileService` | 3 |
| **L-02** | 部分 ROM 拒绝第三方直切 WiFi | `WifiMode` · `WifiViaInternet` | 3 |
| **L-03** | FGS type=0 / targetSdk=28 | `build_apptrigger` | 1 |
| **L-04** | 部分 ROM `click-tile` 不触发 onClick | —（约束类） | 0 |
| **L-05** | 部分 ROM `logcat -s <tag>` 抓不到 | —（约束类） | 0 |
| **L-06** | 第三方安装器界面结构不统一 | `AutoClicker` | 2 |
| **L-07** | A17+ 系统自带 WiFi / 蜂窝开关 | `ConfigActivity` | 1 |

## 2. 功能需求（FR）

### FR-01 目标应用监控（picker 唯一入口）

**设计**：picker 写 `targets` → `Prefs.targets()` 提供缓存 → `onForegroundPackage()` 驱动状态机；目标为空时 `wanted()` 直接拒绝调度。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:724` | `private void showPackagePicker() {` | 唯一目标选择入口（v70.31 移除手动输入框） |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:864` | `.putString(Prefs.KEY_TARGETS, s).apply();` | SAVE SELECTION 写盘 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:77` | `public static String targets(Context c) {` | 读目标列表（带静态缓存 + 变更监听） |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:138` | `private static boolean wanted(Context c) {` | enabled && targets 非空 才调度 |
| `app/src/main/java/com/example/apptrigger/ForegroundTracker.java:144` | `public static synchronized void onForegroundPackage(Context c, String pkg) {` | 进入/退出状态机入口 |

**验收**：`adb shell settings get secure sysui_qs_tiles` 无关；改完目标后 `adb shell dumpsys package com.example.apptrigger | grep -A2 'shared_prefs'` 不适用 —— 用日志 `ForegroundTracker: enter/exit pkg=` 判定。

### FR-02 双源前台检测

**设计**：a11y 事件为主（`TYPE_WINDOW_STATE_CHANGED` 等），UsageStats 轮询为备；两源冲突时进入 `POLL_FAST_MS=400 ms`、最多 `FAST_TICKS_MAX=4` 次的加速采样直到收敛。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/TriggerAccessibilityService.java:120` | `public void onAccessibilityEvent(AccessibilityEvent event) {` | 主检测源（事件驱动） |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:273` | `static void pollOnce(Context c) {` | 轮询 + 双源融合决策 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:538` | `private static String mruPackage(UsageStatsManager usm, long now) {` | UsageStats 取最近前台包 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:37` | `private static final long POLL_FAST_MS = 400L;` | 冲突加速采样周期 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:39` | `private static final int FAST_TICKS_MAX = 4;` | 加速采样次数上限 |
| `app/src/main/java/com/example/apptrigger/ForegroundTracker.java:72` | `public static void setAccessibilityBound(boolean bound) { accessibilityBound = bound; }` | a11y 绑定状态（决定是否降级到 usage） |

**验收**：关掉无障碍后仍生效，日志 `src=usage`；打开后 `src=a11y`。

### FR-03 退出策略与恢复顺序

**设计**：`exit_mode=fixed|restore`；`restore` 用进入前快照回写。写入顺序自 v70.34 起由各相位自己的 `start_order` / `stop_order` 决定（`recover_order` 仅作 STOP 的回落值），避免两次写入互相覆盖。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/Prefs.java:89` | `public static String exitMode(Context c) {` | 读取 fixed / restore |
| `app/src/main/java/com/example/apptrigger/Prefs.java:105` | `public static boolean invertFirstOnRecover(Context c) {` | recover_order 的解释 |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:108` | `public static void snapshot(Context c) {` | 进入时抓快照（has_snap/snap_night/snap_invert） |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:126` | `public static void applyTargetState(Context c) {` | 进入态写入 |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:157` | `public static void applyNormalState(Context c) {` | 退出态还原（两种顺序） |
| `app/src/main/java/com/example/apptrigger/ForegroundTracker.java:115` | `if (!tryRestoreOnUnlock(c)) {` | 解锁后补还原（防止锁屏期间丢失） |

**验收**：`adb shell settings get secure ui_night_mode` / `... accessibility_display_inversion_enabled` 前后对照。

### FR-04 安装器自动点击

**设计**：仅当顶层包命中 `INSTALLER_HINTS` 或 Activity 属安装会话才 arm；多策略定位（viewId → 文本 → 几何兜底），单会话 `WATCH_MAX_TICKS=150 × 400 ms ≈ 60 s` 硬超时。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:156` | `static boolean isInstaller(String pkg) {` | 安装器包名/Activity 判定 |
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:170` | `static void onEvent(final AccessibilityService svc, String pkg, String cls) {` | a11y 事件入口 |
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:263` | `static boolean click(AccessibilityService svc, boolean manual) {` | 单次点击决策 |
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:356` | `private static boolean act(AccessibilityService svc, AccessibilityNodeInfo root,` | 真实点击（viewId / 文本 / 面板兜底） |
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:52` | `* threshold is expressed in dp, not px (see {@link #tapPositiveByGeometry}). Android` | 几何兜底（未知 ROM） |
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:109` | `private static final int WATCH_MAX_TICKS = 150;         // 400 ms * 150 = 60 s` | 60 s 会话硬超时 |

**验收**：连续装 3 个 APK，`logcat -d -s AutoClick` 出现 3 次 `clicked ... button1`，无 `cancel`。

### FR-05 SmartDark 一键写入

**设计**：有 `WRITE_SECURE_SETTINGS` 时直接 `settings global hwui_force_dark`（对应系统属性 `debug.hwui.force_dark`）；无权限时降级为跳转。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/SmartDark.java:50` | `public static final String PROP = "debug.hwui.force_dark";` | 目标属性名 |
| `app/src/main/java/com/example/apptrigger/SmartDark.java:137` | `public static boolean setDirect(Context c) {` | 直接写入路径 |
| `app/src/main/java/com/example/apptrigger/SmartDark.java:156` | `public static void applyIfEnabled(Context c) {` | 开机/进前台时补写 |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:28` | `public static boolean canWriteSecure(Context c) {` | 权限探测（决定走哪条路） |

**验收**：`adb shell settings get global hwui_force_dark` 由 0 变 1。

### FR-06 SmartDark 已 ON 时跳转到该条目

**设计**：已 ON 则**只跳转不代点**：深链 `DevelopmentSettingsDashboardFragment` + `:settings:fragment_args_key=hwui_force_dark` 让目标行高亮可见。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/SmartDark.java:267` | `"com.android.settings.development.DevelopmentSettingsDashboardFragment");` | 深链目标 Fragment |
| `app/src/main/java/com/example/apptrigger/SmartDark.java:269` | `args.putString(":settings:fragment_args_key", "hwui_force_dark");` | 高亮用的 key |

**验收**：ON 状态点击按钮 → 落在 Developer options 且该行高亮；返回键回到本 app。

### FR-07 WiFi 磁贴（QS tile）

**设计**：`onClick` 先做乐观重绘再走真实切换；状态与图标来自 `WifiManager` 真实值，广播回写后二次对齐。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:176` | `@Override public void onClick() {` | 磁贴点击入口 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:280` | `public static int toggle(Context c) {` | 按模式分发（direct / panel） |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:338` | `public static boolean isOn(Context c) {` | 真实状态读取 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:117` | `@Override public void onStartListening() {` | 面板展开时补绘（条件触发） |

**验收**：单击后 `adb shell cmd wifi status` 的 `current=` 翻转，`content-desc` 同步变化。

### FR-08 WiFi 三模式与能力学习

**设计**：每个方向（开/关）独立记 `CAP_OK / CAP_POPUP / CAP_UNKNOWN`，由**真实调用结果**学习；`effectiveMode` 把能力折叠成 `DIRECT(1) / PANEL(2) / MIXED(3)`。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiMode.java:136` | `public static int effectiveMode(Context c) {` | 能力 → 实际模式 |
| `app/src/main/java/com/example/apptrigger/WifiMode.java:141` | `public static int detectedMode(Context c) {` | 由能力标志推断的模式 |
| `app/src/main/java/com/example/apptrigger/WifiMode.java:65` | `public static final int CAP_POPUP = 2;   // platform forces its dialog` | 平台弹窗（直切被拒）标志 |
| `app/src/main/java/com/example/apptrigger/WifiMode.java:128` | `public static boolean needsPopupWatch(Context c, boolean enabling) {` | 是否需要盯弹窗点 Allow |
| `app/src/main/java/com/example/apptrigger/WifiViaInternet.java:87` | `public static void arm(Context c) { arm(c, true); }` | 面板路径（Internet 磁贴） |
| `app/src/main/java/com/example/apptrigger/WifiOneTap.java:67` | `public static void arm(Context c, boolean enabling) {` | 弹窗路径（点 Allow） |

**验收**：`logcat -d --pid=$(pidof com.example.apptrigger) | grep 'onClick.*mode='`；Fusion 应出现 `mode=2`，Skyline `mode=1`。

### FR-09 磁贴可添加 / 可移除（含降级）

**设计**：ON → `addTile()`（反射 `requestAddTileService`）；OFF → `removeTile()` 禁用组件让 SystemUI 丢槽位，但**无论成败都把组件恢复 ENABLED**（否则 QS 编辑器里隐身，造成“关得掉、加不回”）。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:431` | `if (Build.VERSION.SDK_INT >= 37) {` | A17+ 不渲染勾选框（L-07） |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:354` | `public static boolean inQs(Context c) {` | 真实列表状态（勾选框唯一数据源） |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:370` | `public static boolean addTile(Context c) {` | ON 分支 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:431` | `public static boolean removeTile(Context c) {` | OFF 分支 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:482` | `private static boolean settledPresent(Context c, long ms) {` | 回滚后的二次校验 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:491` | `private static boolean settledGone(Context c, long ms) {` | 移除后的二次校验 |

**验收**：`adb shell settings get secure sysui_qs_tiles` 前后对比 + `adb shell dumpsys package com.example.apptrigger | grep -A2 enabledComponents` 必须仍含 WifiTileService。

### FR-10 权限引导与自检

**设计**：配置页按 A `WRITE_SECURE_SETTINGS` → B 使用情况访问 → C 无障碍 的顺序引导，每项显示实时状态。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:896` | `private void showAdbHint() {` | adb 授权命令提示 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:909` | `private void refreshStatus() {` | 三项授权状态刷新（同时服务 FR-13） |

**验收**：未授权项有明确状态 + 跳转；授权返回后状态自动刷新。

### FR-11 手动测试通道

**设计**：无需真实目标 app 即可验证写入链路：`Apply START state` / `Apply STOP state`（按第 2 节配置执行）。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:307` | `addButton(root, "Apply START state (as configured in section 2)").setOnClickListener(new View.OnClickListener(` | 手动执行 START 相位 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:311` | `@Override public void onClick(View v) { SettingsController.applyNormalState(ConfigActivity.this); refreshStatu` | 手动恢复基线 |

**验收**：点击后 `settings get secure` 立即变化，再点恢复。

### FR-12 开机自恢复

**设计**：`BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` → 重启 watcher、补 SmartDark 待办、恢复磁贴监听。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/BootReceiver.java:15` | `public void onReceive(Context c, Intent intent) {` | 开机广播入口 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:822` | `public static void start(Context c) {` | 重启常驻服务 |
| `app/src/main/java/com/example/apptrigger/SmartDark.java:175` | `public static void armBoot(Context c) {` | 开机补 SmartDark（含 1 分钟节流） |

**验收**：重启后不打开 app，直接进目标 app 仍触发切换。

### FR-13 状态与诊断展示

**设计**：所有诊断字段实时取真实值（不缓存过期值）：当前 WiFi 模式与能力来源、磁贴是否在列表、最近错误、SmartDark 值。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:909` | `private void refreshStatus() {` | 诊断区刷新 |
| `app/src/main/java/com/example/apptrigger/WifiMode.java:132` | `public static String source(Context c) { return sp(c).getString(KEY_SRC, "none"); }` | 能力来源（direct/panel/observed ON/OFF） |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:223` | `public static String status(Context c) {` | 最近一次写入结果 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:34` | `public static final String KEY_LAST_ERROR = "last_error";` | 最近错误落盘 |

**验收**：界面字段与 `settings get` / `dumpsys` 逐项对照一致。

### FR-14 数值文案跟随配置

**设计**：所有展示秒数的文案都由 `Prefs.idleTimeoutSec()` 生成，保存后同屏刷新；禁止字符串里写死数字。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:966` | `private String idleStopLabel() {` | 复选框文案（动态秒数） |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:971` | `private String powerNoteText() {` | 电池说明段（动态秒数） |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:978` | `private void refreshIdleTexts() {` | 保存后同屏刷新 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:99` | `public static int idleTimeoutSec(Context c) {` | 唯一数值来源 |

**验收**：改成 45 s → 两处文案都显示 45 s；重进页面仍 45 s。

### FR-15 START / STOP 动作拆分与各自顺序

**设计**：两个相位各两个独立开关 + 一个顺序：`start_dark`/`start_invert`/`start_order` 与 `stop_dark`/`stop_invert`/`stop_order`。OFF 的动作**完全不写**（也不调 `setUiMode`），两条写入的先后由该相位自己的 order 决定；都 OFF 时整段空转，START 连 `snapshot()` 都不调。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/Prefs.java:114` | `public static boolean startDark(Context c) {` | START 深色开关 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:119` | `public static boolean startInvert(Context c) {` | START 反色开关 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:124` | `public static boolean startInvertFirst(Context c) {` | START 顺序 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:129` | `public static boolean stopDark(Context c) {` | STOP 深色开关 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:134` | `public static boolean stopInvert(Context c) {` | STOP 反色开关 |
| `app/src/main/java/com/example/apptrigger/Prefs.java:143` | `public static boolean stopInvertFirst(Context c) {` | STOP 顺序（回落旧键） |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:126` | `public static void applyTargetState(Context c) {` | START：按开关 + 顺序写 |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:157` | `public static void applyNormalState(Context c) {` | STOP：按开关 + 顺序写 |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:199` | `private static boolean writeNight(Context c, int night) {` | 深色写入原语（含 setUiMode） |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:207` | `private static boolean writeInvert(Context c, int on) {` | 反色写入原语 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:1051` | `private void refreshPlan() {` | 实时 Effective plan 预览 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:1025` | `private void showOrderPicker(final boolean isStart) {` | 顺序选择对话框（按相位） |

**验收**：1265/A16 四组：全开+`invert_first` 日志 `write invert=1` 先于 `write night=1`；关 `start_dark` 后 `night` 不变；关 `stop_invert` 后 `invert` 不变；两个都关日志 `both actions disabled — nothing written`。

### FR-16 权限按钮按真实授权状态着色

**设计**：配置页 §3 的 A/B/C/D 四项在 `onResume` 时按真实授权状态重绘：满足条件 → 蓝色加粗 `0xFF1E88E5`，否则恢复主题默认色。判定源必须分类型：WRITE_SECURE_SETTINGS 用 `checkSelfPermission`、Usage access 用 AppOps `android:get_usage_stats`（对该权限 `checkSelfPermission` 会失真）、a11y 用"已绑定 或（列表含本应用 + 总开关=1）"、Location 用"已授权 且 系统定位开关=ON"。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:558` | `private void refreshPermColors() {` | 四项统一重绘入口（onResume） |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:629` | `private void setGranted(Button b, boolean granted) {` | 蓝色加粗 / 恢复默认 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:640` | `private boolean hasSecureSettings() {` | A：checkSelfPermission |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:650` | `private boolean hasUsageAccess() {` | B：AppOps get_usage_stats |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:680` | `private boolean a11yMissing() {` | C：绑定或列表+总开关 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:590` | `private boolean locationSwitchOn() {` | D：系统定位开关 |

**验收**：a11y 关闭时截图 A/B/D 蓝、C 默认色；打开 a11y 后 C 变蓝；关系统定位后 D 回到中间态文案。

### FR-17 WiFi 磁贴副标题显示当前网络名（SSID）

**设计**：磁贴 ACTIVE 且 `SupplicantState == COMPLETED` 时 `setSubtitle(ssid)`；取不到真名就不显示（`setSubtitle(null)`），绝不画 `<unknown ssid>`。两级探测（getConnectionInfo / NetworkCapabilities#getTransportInfo）后统一清理返回串；去重键 = (开关状态, SSID)，并同时监听 WIFI_STATE_CHANGED 与 NETWORK_STATE_CHANGED。平台门槛：需 ACCESS_FINE_LOCATION 已授权 **且** 系统定位开关为 ON，缺一即脱敏。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiName.java:48` | `static String connectedSsid(Context c) {` | 两级探测入口 |
| `app/src/main/java/com/example/apptrigger/WifiName.java:107` | `private static String clean(String raw) {` | 去引号 + 拒占位串 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:579` | `try { t.setSubtitle(ssid); } catch (Throwable x) { Log.w(TAG, "setSubtitle: " + x); }` | 画副标题（唯一写入点） |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:151` | `f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);` | 连上/断开也重画 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:601` | `private void askLocationPermission() {` | D 项引导授权/开关 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:590` | `private boolean locationSwitchOn() {` | 门槛之二 |

**验收**：1265 连接 RX-yanfabu(us) → `ssid="RX-yanfabu(us)"`；svc wifi disable → INACTIVE/none；enable 后先 ACTIVE/none 再 1.4 s 出现名字；关系统定位 → 无副标题。

## 3. 非功能需求（NFR）

### NFR-01 无目标不扫描

**设计**：`wanted()` 不成立时 `POLL_PARKED_MS=0`（不排定时器），仅保留 300 s 配置兜底。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:138` | `private static boolean wanted(Context c) {` | 总闸 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:88` | `private static boolean idleNoTarget;` | 无目标标记 |

**验收**：清空目标后 40 s 内轮询日志 0 条。

### NFR-02 息屏 / 锁屏零唤醒

**设计**：门禁不通过即 park（不排任何定时器），只靠 `SCREEN_ON` / `USER_PRESENT` 广播唤醒。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:52` | `private static final long POLL_PARKED_MS = 0L;   // sentinel: no timer` | park 语义 |
| `app/src/main/java/com/example/apptrigger/ScreenGate.java:69` | `public static boolean allowed(Context c) {` | 亮屏判定 |
| `app/src/main/java/com/example/apptrigger/ScreenGate.java:78` | `public static String reason(Context c) {` | park 原因（写日志） |

**验收**：息屏 60 s 内日志 0 条；亮屏立刻出现 `poll resumed`。

### NFR-03 交互 IPC 预算 ≤2 次/点击

**设计**：`refresh()` 去重：`on == lastPaintedOn && now - lastPaintAt < 800 ms` 直接返回；`refreshSoon()` 只保留 700 ms 补偿，删掉了 2500 ms 冗余补绘。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:527` | `private void refresh() {` | 去重后的唯一重绘出口 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:514` | `private long lastPaintAt, lastPaintLog;` | 去重时间戳 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:235` | `private void refreshSoon() {` | 短补偿窗口 |

**验收**：`logcat -d --pid=<pid> | grep -c 'refresh tile=ok'` 除以点击次数，实测 1.0~2.5。

### NFR-04 零周期磁盘写

**设计**：配置只在用户操作时 `apply()`；无周期落盘路径（心跳已删）。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/Prefs.java:50` | `private static final SharedPreferences.OnSharedPreferenceChangeListener LISTENER =` | 变更即失效缓存（读路径不写盘） |
| `app/src/main/java/com/example/apptrigger/SettingsController.java:46` | `if (Prefs.get(c).getString(Prefs.KEY_LAST_ERROR, null) != null) {` | 唯一会写的诊断字段（仅出错时） |

**验收**：60 s 窗口 `/proc/<pid>/io` 的 `write_bytes` 增量 = 0，`syscw` 仅 logcat。

### NFR-05 无 Alarm / 无 WakeLock

**设计**：全包不使用 `AlarmManager` 与 `PowerManager.WakeLock`，调度只在进程内 `ScheduledExecutorService`。

_无代码锚点_ —— 该条靠约束或测试方法学成立。

**验收**：`grep -rn 'AlarmManager\|WakeLock' app/src` 无命中；`dumpsys power` 本包 wake lock = 0。

### NFR-06 资源预算

**设计**：CPU ≈0%、PSS ≤30 MB、线程 ≤18（自建仅 1 条）、通知 1 条、唤醒锁 0。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:59` | `Executors.newSingleThreadScheduledExecutor();` | 唯一自建线程池 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:795` | `private void startAsForeground() {` | 常驻通知 |

**验收**：`dumpsys meminfo <pkg> | grep TOTAL PSS`、`top -H -p <pid>`、`dumpsys power | grep -i wakelock`。

### NFR-07 跨版本一致

**设计**：A14/15/16 功能一致；差异只允许出现在平台限制处，且必须有降级路径 + 界面提示。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiMode.java:136` | `public static int effectiveMode(Context c) {` | 按实测能力选择路径（而非按 SDK 硬编码） |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:117` | `@Override public void onStartListening() {` | 各版本 SystemUI 生命周期差异的兜底 |

**验收**：同脚本在 A14/15/16/17 各跑 3 次点击，均 0 crash。

### NFR-08 健壮性

**设计**：a11y 被杀/重绑自动恢复（`START_STICKY` + 广播重注册）；所有循环有硬上限；主线程单次扫描 <300 ms。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:50` | `*   - a killed process comes back through START_STICKY -> onCreate -> tick.` | 进程被杀后自恢复 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:844` | `private boolean resumeIfTopChanged(Context c) {` | 重启后补判定 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java:124` | `private void scheduleNext(long delay) {` | 单定时器（不叠加） |

**验收**：`adb shell am crash com.example.apptrigger` 后 10 s 内服务重现，功能不丢。

### NFR-09 隐私

**设计**：不采集 / 不存储 / 不外传界面内容；a11y 控件树仅当次匹配使用，唯一落盘的 `tree.txt` 进程内一次性。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:879` | `if (treeDumped) return;` | 一次性守卫（进程内只写一次） |
| `app/src/main/java/com/example/apptrigger/TriggerAccessibilityService.java:129` | `boolean samePkg = (pkgCs == null) ? (lastEvtPkg == null) : pkgCs.equals(lastEvtPkg);` | 事件日志先比后拼，不落文本 |

**验收**：`grep -rn 'INTERNET' AndroidManifest.xml` 无命中；`/sdcard/Android/data/.../tree.txt` 只出现一次。

## 4. 平台限制（L）

### L-01 A13+ 第三方无法移除 QS 磁贴

**设计**：OFF 分支实际不可实现：禁用组件后列表不收缩。处理=按真实结果回弹 + 文案引导手动移除；并且无论如何把组件恢复 ENABLED（v70.33）。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:431` | `public static boolean removeTile(Context c) {` | 降级实现 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:491` | `private static boolean settledGone(Context c, long ms) {` | 复核是否真移除 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java:354` | `public static boolean inQs(Context c) {` | 回弹依据 |

**验收**：四机实测 `gone=false` 且 `sysui_qs_tiles` 逐字不变。

### L-02 部分 ROM 拒绝第三方直切 WiFi

**设计**：`CAP_POPUP` 记录平台弹窗，`effectiveMode` 折叠为 PANEL/MIXED，自动回退 Internet 磁贴路径。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/WifiMode.java:65` | `public static final int CAP_POPUP = 2;   // platform forces its dialog` | 能力标志 |
| `app/src/main/java/com/example/apptrigger/WifiMode.java:141` | `public static int detectedMode(Context c) {` | 折叠规则 |
| `app/src/main/java/com/example/apptrigger/WifiViaInternet.java:87` | `public static void arm(Context c) { arm(c, true); }` | 回退实现 |

**验收**：Fusion：首次直切被拒 → 自动面板成功 → 界面显示 mode=2。

### L-03 FGS type=0 / targetSdk=28

**设计**：`build_apptrigger.sh` 显式传 `--target-sdk-version`；提升到 33/34 需同时声明 `specialUse` 并处理 `POST_NOTIFICATIONS`（见 SRS T-01）。

| 位置 | 代码 | 作用 |
|---|---|---|
| `build_apptrigger.sh:32` | `--min-sdk-version 29 --target-sdk-version 28 $DBGFLAG` | 构建脚本里的实际 targetSdk |

**验收**：`aapt2 dump badging <apk> | grep targetSdk`。

### L-04 部分 ROM `click-tile` 不触发 onClick

**设计**：仅影响自动化测试，不影响真实点击；测试改用 `uiautomator dump` 取 bounds + `input tap`。

_无代码锚点_ —— 该条靠约束或测试方法学成立。

**验收**：见 HDD §10.4 测试陷阱。

### L-05 部分 ROM `logcat -s <tag>` 抓不到

**设计**：排查改用 `logcat -d --pid=<pid>`。

_无代码锚点_ —— 该条靠约束或测试方法学成立。

**验收**：见 HDD §10.4。

### L-06 第三方安装器界面结构不统一

**设计**：多匹配策略：viewId → 文本 → 几何兜底；会话超时即放弃，不无限扫描。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:652` | `private static AccessibilityNodeInfo find(AccessibilityNodeInfo root, String viewId) {` | 按 viewId 查找 |
| `app/src/main/java/com/example/apptrigger/AutoClicker.java:52` | `* threshold is expressed in dp, not px (see {@link #tapPositiveByGeometry}). Android` | 几何兜底 |

**验收**：未知 ROM 上 `installer screen=unknown ids=...` 日志可定位。

### L-07 A17+ 系统自带 WiFi / 蜂窝开关

**设计**：`SDK_INT >= 37` 时不渲染磁贴勾选框，改为说明文字；`WifiTileService` 保留供手动添加。

| 位置 | 代码 | 作用 |
|---|---|---|
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java:431` | `if (Build.VERSION.SDK_INT >= 37) {` | 版本门禁 |

**验收**：A17 配置页第 7 节只有说明、无勾选框。

## 5. 反向索引（类 → 它服务了哪些需求）

| 文件 | 需求的 ID |
|---|---|
| `app/src/main/java/com/example/apptrigger/AutoClicker.java` | FR-04, L-06, NFR-09 |
| `app/src/main/java/com/example/apptrigger/BootReceiver.java` | FR-12 |
| `app/src/main/java/com/example/apptrigger/ConfigActivity.java` | FR-01, FR-09, FR-10, FR-11, FR-13, FR-14, FR-15, FR-16, FR-17, L-07 |
| `app/src/main/java/com/example/apptrigger/ForegroundTracker.java` | FR-01, FR-02, FR-03 |
| `app/src/main/java/com/example/apptrigger/ForegroundWatcherService.java` | FR-01, FR-02, FR-12, NFR-01, NFR-02, NFR-06, NFR-08 |
| `app/src/main/java/com/example/apptrigger/Prefs.java` | FR-01, FR-03, FR-13, FR-14, FR-15, NFR-04 |
| `app/src/main/java/com/example/apptrigger/ScreenGate.java` | NFR-02 |
| `app/src/main/java/com/example/apptrigger/SettingsController.java` | FR-03, FR-05, FR-13, FR-15, NFR-04 |
| `app/src/main/java/com/example/apptrigger/SmartDark.java` | FR-05, FR-06, FR-12 |
| `app/src/main/java/com/example/apptrigger/TriggerAccessibilityService.java` | FR-02, NFR-09 |
| `app/src/main/java/com/example/apptrigger/WifiMode.java` | FR-08, FR-13, L-02, NFR-07 |
| `app/src/main/java/com/example/apptrigger/WifiName.java` | FR-17 |
| `app/src/main/java/com/example/apptrigger/WifiOneTap.java` | FR-08 |
| `app/src/main/java/com/example/apptrigger/WifiTileService.java` | FR-07, FR-09, FR-17, L-01, NFR-03, NFR-07 |
| `app/src/main/java/com/example/apptrigger/WifiViaInternet.java` | FR-08, L-02 |
| `build_apptrigger.sh` | L-03 |

## 6. 配置项 → 需求

| prefs key | 类型 / 默认 | 服务的需求 |
|---|---|---|
| `targets` | String，`com.unionpay` | FR-01 |
| `enabled` | bool，true | FR-01 / NFR-01 |
| `exit_mode` | `fixed` / `restore` | FR-03 |
| `recover_order` | `invert_first` / `night_first`（旧键，作 STOP 回落） | FR-03 / FR-15 |
| `start_dark / start_invert` | bool，true / true | FR-15 |
| `start_order` | `night_first`（默认）/ `invert_first` | FR-15 |
| `stop_dark / stop_invert` | bool，true / true | FR-15 |
| `stop_order` | `invert_first`（默认）/ `night_first` | FR-15 |
| `has_snap / snap_night / snap_invert` | bool / int / int | FR-03 |
| `idle_stop` | bool，false | NFR-01 |
| `idle_timeout_sec` | int 10..120，10 | FR-14 / NFR-01 |
| `auto_install` | bool | FR-04 |
| `smart_dark` | bool | FR-05 |
| `smart_dark_auto` | bool | FR-12 |
| `wifi_mode` | int 1/2/3，默认 2 | FR-08 |
| `wifi_cap_on / wifi_cap_off / wifi_cap_src` | int 0/1/2 + String | FR-08 / FR-13 |
| `last_error` | String | FR-10 / FR-13 |

> 权威定义见 `app/src/main/java/com/example/apptrigger/Prefs.java:10-27` 与 `WifiMode.java:67-70`。

## 7. 覆盖自检

- FR 条目：**17**（FR-01 ~ FR-17），全部有 ≥1 代码锚点：✅
- NFR：9 条；其中 1 条无代码锚点（约束类，验收为 grep/测量）。
- L：7 条；其中 2 条无代码锚点（测试方法学）。
- 锚点总数：**113**，全部指向真实存在且可正则命中的行。
- 内容指纹：`c962ae4eb97f`（CI 以 `--check` + 重生成比对作为门禁）。

## 8. 维护规则

- 改代码后必须重跑脚本；**锚点失配 = 构建不完整**，不允许提交。
- 新增需求：SRS 加 FR → 脚本 `ITEMS` 加一条 → 重跑 → 提交（三件事同一 commit）。
- 文档版本随 SRS/HDD 一同升；本文件不单独维护版本号，以生成基准 commit 为准。

