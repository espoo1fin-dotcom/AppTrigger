# AppTrigger 详细设计说明书（HDD）

| 项 | 值 |
|---|---|
| 文档编号 | HDD-APPTRIGGER-001 |
| 版本 | **v1.2**（对应软件 v70.40-wifissid / versionCode 110） |
| 文档版本策略 | v1.1 起后续需求并入本版，直到用户指定 v1.2+ |
| 日期 | 2026-12-01 |
| 代码规模 | 17 个 Java 类，5834 行；APK 70,262 B |
| 包名 | `com.example.apptrigger` |

---

> **需求 ↔ 代码对照**：每条 FR/NFR/L 对应的类、`file:line` 与验收命令见
> [`TRACEABILITY_AppTrigger_v1.0.md`](TRACEABILITY_AppTrigger_v1.0.md)（脚本生成，勿手改）。
> 本文负责"怎么设计"，矩阵负责"落在哪一行"。

## 1. 架构总览

### 1.1 分层

```
┌────────────────────────────────────────────────────────────────┐
│ 表现层   MainActivity / ConfigActivity / WifiPrefsActivity     │
│          配置读写、权限引导、状态展示、手动测试                 │
├────────────────────────────────────────────────────────────────┤
│ 业务层   ForegroundTracker  (进入/退出状态机)                  │
│          AutoClicker       (安装器点击)                        │
│          SmartDark         (force-dark 收敛)                   │
│          WifiMode + WifiViaInternet + WifiOneTap (WiFi 策略)   │
├────────────────────────────────────────────────────────────────┤
│ 调度层   ForegroundWatcherService (FGS + 单线程 executor)      │
│          门禁: ScreenGate / PinGate / IdleGate                 │
├────────────────────────────────────────────────────────────────┤
│ 系统接口 TriggerAccessibilityService (a11y 主检测)             │
│          WifiTileService (QS 磁贴)                             │
│          SettingsController (Secure 设置读写)                  │
│          Prefs (SharedPreferences 缓存)                        │
└────────────────────────────────────────────────────────────────┘
```

### 1.2 组件与入口

| 组件 | 类型 | exported | 说明 |
|---|---|---|---|
| `MainActivity` | Activity | true | LAUNCHER |
| `ConfigActivity` | Activity | true | `<intent-filter>` `QS_TILE_PREFERENCES`（磁贴长按入口） |
| `WifiPrefsActivity` | Activity | — | 18 行外壳，复用 WiFi 配置界面 |
| `WifiTileService` | Service | true | `<intent-filter>` `QS_TILE` |
| `ForegroundWatcherService` | Service | false | FGS，轮询/事件驱动主循环 |
| `TriggerAccessibilityService` | Service | true | `<intent-filter>` `AccessibilityService` |
| `BootReceiver` | Receiver | true | `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` |

### 1.3 权限

| 权限 | 目的 | 获取方式 |
|---|---|---|
| `WRITE_SECURE_SETTINGS` | 写 `ui_night_mode` / `accessibility_display_inversion_enabled` / `hwui_force_dark` | 一次性 adb（无 root） |
| `PACKAGE_USAGE_STATS` | UsageStats 备用检测 | 系统设置手动开启 |
| `QUERY_ALL_PACKAGES` | 列出可安装应用供选择 | 安装时授予 |
| `FOREGROUND_SERVICE` | watcher 常驻 | 安装时授予 |
| `RECEIVE_BOOT_COMPLETED` | 开机恢复 | 安装时授予 |
| `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE` | WiFi 状态读/切 | 安装时授予 |

---

## 2. 进程与线程模型

- **进程**：单进程 `com.example.apptrigger`（a11y、FGS、tile 宿主同进程，靠静态状态共享）。
- **线程**：

| 线程 | 来源 | 职责 |
|---|---|---|
| `main` | Android | Activity、a11y 回调、TileService 全部回调、各 `Handler.postDelayed` |
| `pool-4-thread-1` | `ForegroundWatcherService.java:58-59` `newSingleThreadScheduledExecutor()` | **唯一自建线程**，串行执行 `tick()` |
| `binder:*` | 系统 | 系统管理，按并发增长 |
| ART 基线 | 系统 | Signal Catcher / JIT / HeapTaskDaemon / Finalizer 等 |

- **设计决定**：tick 是串行状态机，`pending`（`ScheduledFuture`）保证同一时刻只有一个未完成 tick；不使用多线程池（无并行对象，且会引入竞态）。
- 实测：16–17 条线程中只有 3 条真正消耗过 CPU，自建线程累计 0.46 s（进程存活 1 分钟）。

---

## 3. 数据模型

### 3.1 `shared_prefs/apptrigger_prefs.xml`（`Prefs.java`）

| Key | 类型 | 默认 | 语义 |
|---|---|---|---|
| `targets` | String | — | 目标包名，逗号分隔 |
| `enabled` | bool | true | 监控总开关（用户态）；新装 app 的实际起点由引导决定 |
| `exit_mode` | String | `fixed` | `fixed` 固定态 / `restore` 快照恢复 |
| `recover_order` | String | `invert_first` | **旧键**：STOP 顺序的历史位置；`stop_order` 未写入时作为回落值 |
| `start_dark` | bool | true | START 是否切换浅/深色（目标值 = 浅色） |
| `start_invert` | bool | true | START 是否打开反色 |
| `start_order` | String | `night_first` | START 两条写入的先后 |
| `stop_dark` | bool | true | STOP 是否切换浅/深色（深色或快照还原） |
| `stop_invert` | bool | true | STOP 是否关闭反色 |
| `stop_order` | String | `invert_first` | STOP 两条写入的先后 |
| `idle_stop` | bool | false | opt-in：无触摸 N 秒后停检 |
| `idle_timeout_sec` | int | 10 | 10–120 |
| `has_snap` | bool | false | 是否已拍快照 |
| `snap_night` | int | — | 快照：`ui_night_mode` |
| `snap_invert` | int | — | 快照：`accessibility_display_inversion_enabled` |
| `last_error` | String | — | 最近一次错误，供界面展示 |
| `auto_install` | bool | false | 安装器自动点击 |
| `smart_dark` | bool | true | SmartDark 总开关 |
| `smart_dark_auto` | bool | true | 允许自动收敛 |

`Prefs` 内部对 `targets` / `enabled` 做**静态缓存**（`cachedTargets` / `cachedEnabled`），避免 1.5 s 一次的 tick 反复读盘（`:35-56`）。

### 3.2 `WifiMode` 的能力标志（同一 prefs 文件）

| Key | 值域 | 语义 |
|---|---|---|
| `wifi_mode` | 1 / 2 / 3 | 用户或种子化的模式 |
| `wifi_cap_on` | 0/1/2 | 开方向能力：`CAP_UNKNOWN` / `CAP_OK` / `CAP_POPUP` |
| `wifi_cap_off` | 0/1/2 | 关方向能力 |
| `wifi_cap_src` | String | 来源描述，如 `observed ON` |

---

## 4. 模块详细设计

### 4.1 `ForegroundWatcherService`（727 行）—— 调度核心

**常量**

| 常量 | 值 | 含义 |
|---|---|---|
| `POLL_ACTIVE_MS` | 1500 | 稳态采样 |
| `POLL_FAST_MS` | 400 | 双源冲突加速窗口 |
| `FAST_TICKS_MAX` | 4 | 加速最多持续 4 跳 |
| `ENTER_SUSTAIN_MS` | 1500 | 进入判定需持续的时长 |
| `POLL_PINNED_MS` | 2000 | 屏幕固定/锁任务时 |
| `POLL_IDLE_STOP_MS` | 2000 | IdleGate 触发后 |
| `POLL_PARKED_MS` | **0** | **哨兵：不排定时器**（park） |

**`tick()` 判定顺序（早期返回）**

```
tick()
 ├─ wanted(c)? ──否──▶ 日志 "poll stopped: no app selected…" ; scheduleNext(300000) ; return
 │                       （不做 PinGate / 不碰 a11y / 不查 UsageStats）
 ├─ 屏幕/锁屏不允许? ──是──▶ 日志 "poll parked: <reason> — no timer, zero wakeups…"
 │                            return（不排定时器，等广播）
 ├─ pinned? ──是──▶ PinGate 轻检查 ; nPinned ; scheduleNext(2000)
 ├─ IdleGate 触发? ──是──▶ scheduleNext(POLL_IDLE_STOP_MS)
 ├─ 冲突加速窗口内? ──是──▶ scheduleNext(400)
 └─ 正常 ──▶ 一次 a11y + UsageStats 采样 → ForegroundTracker.onWatcherTick()
              scheduleNext(1500)
```

**唤醒源**：`ScreenGate` 动态注册的 `ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF` / `ACTION_USER_PRESENT`（a11y 与 watcher 各注册一次，引用计数），回调 `scheduleNext(0)`；任意 a11y 事件也 `kick(0)`；`START_STICKY` 保证被杀后重建。

**门禁**

| 门 | 文件 | 判据 |
|---|---|---|
| `wanted()` | `:126` | `Prefs.enabled(c) && targets 非空`（异常时返回 true，保守） |
| `ScreenGate.allowed()` | `:69` | 交互态且未锁屏（`PowerManager.isInteractive()` + `KeyguardManager.isKeyguardLocked()`） |
| `PinGate.pinned()` | `:33` | 屏幕固定/锁任务 |
| `IdleGate.stopNow()` | `:68` | opt-in 且 `now - lastInteraction > timeoutMs` |

### 4.2 `ForegroundTracker`（329 行）—— 进入/退出状态机

公开 API：`onWatcherTick` / `onForegroundPackage` / `onTargetNotOnTop` / `onTargetGone` / `onScreenLocked` / `onUnlocked` / `tryRestoreOnUnlock` / `reset`。

- `enter(c)`（`:139`）：拍快照（若未拍）→ `SettingsController.applyTargetState()`。
- `exit(c, why, evidenceMs)`（`:148`）：按 `exit_mode` 决定 `applyNormalState()` 或快照恢复；`recover_order` 控制 `invert` 与 `night` 的先后。
- 双源仲裁：`onForegroundPackage`（a11y 强证据）与 `onWatcherTick`（UsageStats 弱证据）冲突时，`markTransition()` 打时间戳，watcher 转入 400 ms 加速采样，最多 `FAST_TICKS_MAX` 跳。
- `recentlyExited(windowMs)` / `pastWatchdogGrace()`：防止"退出抖动"导致反复触发。

### 4.3 `TriggerAccessibilityService`（330 行）

- `onAccessibilityEvent`（`:120`）：对事件类型做白名单（`isInteraction(type)`，`:232`），过滤 Overview/Home 与 SystemUI（`:249/:258`），把前台包名交给 `ForegroundTracker`；同时 `IdleGate.noteInteraction()`（仅两次字段赋值）。
- **热路径零分配**（v70.29）：先比 `int lastEvtType` 与 `CharSequence lastEvtPkg`，只有真要打日志时才拼 `type + "/" + pkg`。
- `onServiceConnected` → `ensureWatcherRunning()`（`:278`）：首行 `if (!Prefs.enabled(c)) return;`，随后拉起 FGS。
- `clickInstallerNow()`（`:271`）：供手动测试调用。
- a11y 配置 XML 订阅 8 类事件，`notificationTimeout=250` 合并高频内容变化事件。

### 4.4 `AutoClicker`（929 行）—— 安装器自动点击

流水线：`onEvent(svc,pkg,cls)` → `isInstaller(pkg)` → `arm(svc)`（400 ms 轮询，上限 150 跳 ≈ 60 s）→ `click(svc,manual)` → `act(root, …)`。

匹配策略按优先级：

1. 文本匹配（继续 / 安装 / 完成 / Install / Next）；
2. `viewId` 标记匹配（`hasViewId(root, pkg, marker)`，`:727`）；
3. 几何兜底 `tapPositiveByGeometry`（`:504`，右下象限的肯定按钮）；
4. 最终 `dispatchTap`（`GestureDescription`，`:562`）。

调试落盘：`dumpTree()`（`:878`）开头有 `if (treeDumped) return;` 的**进程级一次性守卫**（字段 `:120`，全文件无重置点）→ 整个进程最多写一次 `tree.txt`。v70.29 已删除无调用点的 `dumpWindows()` 与 `win.txt` 路径。

### 4.5 `SettingsController`（177 行）

- 目标键：`ui_night_mode`（1=light / 2=dark）、`accessibility_display_inversion_enabled`（1/0）。
- `canWriteSecure()`：`Settings.System.canWrite` 等价判定；不可写时 `putSecureViaRoot` 分支（`:69`）作为兜底（实际不依赖 root 时会失败并记 `last_error`）。
- `snapshot()` / `applyTargetState()` / `applyNormalState()`：三态操作，`restore` 模式读 `has_snap` 决定是否覆盖。
- **v70.34 相位化**：`applyTargetState()`（START）/ `applyNormalState()`（STOP）都先读该相位的两个开关，**为 OFF 的动作直接不写**（不产生任何 Secure 写入，也不调 `setUiMode`）；两条写入的先后由该相位自己的 `start_order` / `stop_order` 决定。两个都 OFF 时整段空转 —— START 相位连 `snapshot()` 都不调。
- 写入收敛到两个私有原语：`writeNight(c, night)`（Secure 写入 + `setUiMode` 跟随）与 `writeInvert(c, on)`；两者各打一行 `write <key>=<v> ok=<bool>` 日志，**日志行序即真实写入顺序**（验收靠它）。
- `setUiMode(c, mode)`：`ui_night_mode` 特殊处理（写后需系统重新解析）；仅在深色动作启用时调用。
- 默认值组合与 v70.33 等价（四项全 ON、`night_first` + `invert_first`），升级零行为差异。

### 4.6 `SmartDark`（496 行）

| 方法 | 作用 |
|---|---|
| `setDirect(c)` | 直接写 `hwui_force_dark`（需 `WRITE_SECURE_SETTINGS`） |
| `applyIfEnabled(c)` | 进入目标态时按 `smart_dark` / `smart_dark_auto` 自动收敛 |
| `requestOneTap(c)` | 无权限路径：跳开发者选项 + a11y 代点该行（**仅用于 OFF 状态**） |
| `openRow(c)` | v70.19 新增：**只发深链不代点**，用于 ON 状态（FR-06） |

深链：`DevelopmentSettingsDashboardFragment` + `fragment_args_key=hwui_force_dark`，直达并高亮目标行。

收敛状态机：`step()`（`:313`）+ `schedule(delay)`（`:307`），450 ms × 40 跳硬上限（≈18 s）后 `cancel()`，保证不会无限轮询。

### 4.7 `WifiTileService`（555 行）

**点击时序**

```
onClick()
 ├─ optimistic = want            // 乐观值，立即重绘（第 1 次 paint）
 ├─ runToggle()
 │   ├─ mode=1 直切 ── 成功(>0) ──▶ refreshSoon() (700ms) + 广播后 150ms 重绘
 │   │                    └─ 失败(<=0) ──▶ optimistic=null
 │   │                                   WifiMode.note(c, want, true)    // 记 CAP_POPUP
 │   │                                   WifiViaInternet.arm(c, want)    // 回退面板
 │   └─ mode=2/3 直接 arm 面板
 └─ clearOptimisticLater(6000)   // 仅异常路径：6 s 仍未清除则兜底重绘
```

**`refresh()` 去重（v70.27，`:509` 起）**

```java
long now = SystemClock.uptimeMillis();
if (on == lastPaintedOn && now - lastPaintAt < 800L) return;  // 只吞"同状态近距离重复"
if (on != lastPaintedOn || now - lastPaintLog > 1000L) { /* 日志 1 s 节流 */ }
lastPaintAt = now; lastPaintedOn = on;
if (t == null) return;          // 无 tile 时只记日志
t.setState(...); t.setLabel("WiFi"); t.setContentDescription(...); t.updateTile();
```

- 去重**同时要求状态相同**，因此真实状态变化永不被吞。
- `refreshSoon()`（`:231`）只保留 700 ms 一条；2500 ms 那条已删除（它用的仍是同一个 `optimistic`，而清理者只有广播，广播自己 150 ms 后已重绘）。
- `onStartListening()`（`:117`）的 400 ms 补绘改为 `satisfied` 条件触发（`:507`）：仅当首次 `getQsTile()` 仍为 null 才补。

**磁贴增删**

| 方向 | 实现 | 结果 |
|---|---|---|
| 添加 | A13+ 反射 `TileService.requestAddTileService`；A12- `StatusBarManager.addTile` | ✅ 可用 |
| 移除 | `IStatusBarService.remTile`（无此方法）→ 重写 `sysui_qs_tiles`（被 SystemUI 毫秒级还原） | ❌ 平台不可行，界面回弹 |

`inQs(c)`：读 `settings get secure sysui_qs_tiles` 是否含包名，作为勾选框的真实状态源。

#### 4.7.1 副标题：当前网络名（v70.40，`WifiName` 81 行）

`Tile#setLabel()` 固定 `WiFi`，`Tile#setSubtitle()` 显示 SSID。写入点在 `WifiTileService.refresh()`：

```java
String ssid = on ? WifiName.shorten(WifiName.connectedSsid(this), 24) : null;
...
try { t.setSubtitle(ssid); } catch (Throwable x) { ... }
```

- **只有真名才画**：`WifiName` 清理返回串（去 `"` 包裹、拒 `<unknown ssid>`、拒 `0x…`），失败一律 `null` → `setSubtitle(null)` 清空。绝不出现占位串。
- **两级探测**：① `WifiManager#getConnectionInfo()`（需 `ACCESS_WIFI_STATE`，SSID 还受定位门槛限制）；② `ConnectivityManager#getNetworkCapabilities(active)#getTransportInfo()`（需 `ACCESS_NETWORK_STATE`）。实测无定位授权时两条都被脱敏，因此把探测结果打成一行日志 `ssid: … via <source>` / `ssid: unavailable (… fine-location=…)`，便于现场判断"是权限没了还是没连上"。
- **平台门槛（不可绕）**：A10+ 需要 `ACCESS_FINE_LOCATION` **且** 系统定位开关 ON。故 manifest 增加 `ACCESS_NETWORK_STATE`（normal，装包即得）与可选 `ACCESS_FINE_LOCATION/COARSE_LOCATION`（运行时授权）；配置页 §3 新增 `D. Location — …` 项：未授权 → `requestPermissions()`；已授权但开关关 → 跳 `ACTION_LOCATION_SOURCE_SETTINGS`；两者都满足才变蓝（"permission ok, system location is OFF" 是中间态文案）。
- **刷新与去重**：`wifiRx` 的 `IntentFilter` 同时收 `WIFI_STATE_CHANGED_ACTION` 与 `NETWORK_STATE_CHANGED_ACTION`；`refresh()` 的去重键从 `on` 扩展为 `(on, ssid)`，同状态同名 800 ms 内不重复 `updateTile()`，换网立即重画。`onStartListening()` 每次展开 QS 都会重读一次，所以关/开定位开关后展开一次即生效。

### 4.8 `WifiMode`（310 行）—— 能力学习与模式判定

```
note(c, enabling, popupSeen)   // 唯一写入点
  cap = popupSeen ? CAP_POPUP : CAP_OK
  if (cur == cap) return       // 稳态不写盘
  put(KEY_CAP_ON|OFF, cap) + put(KEY_SRC, "observed ON|OFF")

resolve(on, off)
  on==OK && off==OK        -> DIRECT (1)
  on==POPUP && off==OK     -> MIXED (3)
  其他（含 UNKNOWN）       -> PANEL (2)      // 唯一"永不弹窗"的路径

userMode(c)                    // 首次调用按 detectedMode 种子化并落盘
effectiveMode(c) == userMode(c)
directRefused(c) = capOn==POPUP || capOff==POPUP   // UNKNOWN 不算拒绝
```

设计要点：`CAP_UNKNOWN` 明确**不作为证据**，避免新装设备被误标为"ROM 拒绝直切"。

### 4.9 `WifiViaInternet`（475 行）+ `WifiOneTap`（252 行）—— 面板路径

1. `arm(c, want)`（`:93`）：记录目标态，`bind(svc)` 绑定 a11y，`schedule()` 启动 120 ms 轮询（上限 60/100 跳）。
2. 展开 QS → 点击 Internet 磁贴 → 等待 `wifi.dialog` 窗口。
3. `WifiOneTap.scan()`（v70.24 优化）：只对 **root 包名含 `wifi.dialog`** 的窗口调 `findAllowIn(r)`；内部先 `findAccessibilityNodeInfosByViewId("android:id/button1")`，flatten 仅作兜底。原实现 flatten 整树，A16 实测单次阻塞主线程 2.7 s。
4. `finish(ok)`：成功 → `WifiMode.note(c, want, false)`；失败 → `fallback()`（`:153`）/ `dismissNow()`（`:200`，判定失败也关面板，避免残留）。

### 4.10 `Prefs` / `ConfigActivity`（787 行）

配置页 8 个小节（`addTitle` 行号）：

| 节 | 内容 |
|---|---|
| 标题 | `AppTrigger — app start/stop → system setting change` + 监控总开关 |
| 1 | 目标包名：**仅 A→Z 带图标选择器**（v1.1 起移除手输与 "Save typed list"），其下只读显示 `Current target(s)` |
| 2 | 行为：`restore` 模式、恢复顺序、idle stop（标签文案随超时值动态生成）与其超时 |
| 3 | 权限引导 A/B/C |
| 4 | 手动测试（Apply TARGET / NORMAL） |
| 5 | 自动安装点击器 |
| 6 | SmartDark（默认 ON） |
| 7 | WiFi 磁贴（含 QS 列表勾选框 + 模式选择 + 能力说明）；**sdk ≥ 37 时勾选框替换为一句话说明（v70.32）** |

#### 4.10.1 数值型文案的生成方式（v1.1）

| 元素 | 实现 | 取值来源 |
|---|---|---|
| idle 复选框标签 | `idleStopLabel()` | `Prefs.idleTimeoutSec(this)` |
| 电池说明段 | `powerNoteText()` | 同上 |
| 保存后即时刷新 | `refreshIdleTexts()`（保存 `KEY_IDLE_TIMEOUT_SEC` 后调用） | 直接读 `Prefs` |
| 目标包名只读提示 | `refreshStatus()` 末尾更新 `targetHint` | `Prefs.targets(this)` |

**规则**：面向用户的数字一律经 getter 读配置，字符串字面量里不得出现秒数/包名等可变值；改动后同屏刷新，不依赖重建界面。

两处保存 `targets` 后调用 `ForegroundWatcherService.kick(0L)`，实现"改配置立即生效"，不依赖下一次 1.5 s 采样。

---

## 5. 关键时序

### 5.1 目标 app 进入

```
a11y WINDOW_STATE_CHANGED(pkg=target)
  → TriggerAccessibilityService.onAccessibilityEvent
  → ForegroundTracker.onForegroundPackage
      → enter() : 快照 → SettingsController.applyTargetState()
      → SmartDark.applyIfEnabled (若开启)
  → IdleGate.noteInteraction
```

### 5.2 目标 app 退出

```
UsageStats/a11y 判定 target 不在前台（持续 > watchdog grace）
  → ForegroundTracker.onTargetNotOnTop / onTargetGone
  → exit(why) : exit_mode==restore ? 快照恢复 : applyNormalState
  → recover_order 决定 invert / night 先后
```

### 5.3 磁贴点击（受限 ROM）

```
onClick → runToggle → applyDirect 返回 0/false
  → note(CAP_POPUP) → WifiViaInternet.arm
  → 展开面板 → click Internet tile → scan() 找 button1 → click
  → note(CAP_OK) → finish → refresh 重绘真实状态
```

---

## 6. 资源与性能设计（实测基线）

| 维度 | 设计手段 | 实测证据 |
|---|---|---|
| CPU | 无目标/息屏零调度；单源命中不做加速采样 | 稳态 0.0% |
| 内存 | `Prefs` 静态缓存；`Context.getApplicationContext()` 复用；无长生命周期大对象 | PSS 24.6 MB（Java 10.6 / native 2.6） |
| 唤醒 | 无 AlarmManager / WakeLock；park 期间零定时器，广播驱动 | `dumpsys power` 中本包 0 锁 |
| 磁盘 | 配置只在值变化时 `apply()`；`dumpTree` 进程级一次性 | 60 s `write_bytes` 增量 0、`syscw +4`（全为 logcat） |
| IPC | `refresh()` 800 ms 同态去重、删冗余补绘、条件补绘 | 1.0 / 1.25 / 2.0 / 2.5 次/点击（四机型） |
| 主线程 | a11y 扫描按 root 包名收窄 + viewId 直查；事件 250 ms 合并 | 面板路径主线程阻塞从 2.7 s 降至可忽略 |
| 日志 | 状态迁移才打；1 s 节流；删除 60 s 心跳 | 热路径无周期日志 |

---

## 7. 兼容性设计

全包仅 4 处 `SDK_INT` 分支，A14/A15/A16 均走同一分支（说明平台差异不在版本号，而在 ROM 定制）：

| 位置 | 阈值 | 行为 |
|---|---|---|
| `WifiTileService.java:375` | `>= 33` | 反射 `requestAddTileService`，否则 `StatusBarManager.addTile` |
| `ForegroundWatcherService.java:662/674/690` | `>= 26` / `>= 23` | 通知渠道 / `FLAG_IMMUTABLE` |
| `TriggerAccessibilityService.java:57` | `>= 30` | 无障碍相关分支 |

真正的差异点与降级：

| 差异 | 表现 | 降级 |
|---|---|---|
| WiFi 直切被拒 | Fusion 返回 false | 自动回退面板 + 能力学习 |
| `cmd statusbar click-tile` 无效 | Skyline | 测试用 `input tap`；用户不受影响 |
| `logcat -s <tag>` 抓不到 | Skyline | 测试用 `--pid` |
| QS 磁贴不可移除 | A13+ | 回弹 + 文案 |
| FGS 类型未声明 | 全机型 `types=0x0` | targetSdk 31 下豁免；升级前须补（T-01） |

---

## 8. 可观测性

| TAG | 类 | 关键日志 |
|---|---|---|
| `ForegroundWatcher` | watcher | `poll stopped: no app selected…` / `poll parked: <why> — no timer…` / `poll resumed (A -> B)` / `top -> <pkg>` |
| `ForegroundTracker` | tracker | `enter <pkg>` / `exit <pkg> why=…` / 恢复顺序 |
| `WifiTile` | tile | `onClick: …` / `direct refused — retrying via Internet panel` / `refresh tile=ok state=ACTIVE` / `tile service created #N` |
| `WifiMode` | 策略 | `mode seeded from detection -> …` / `observed ON popup=true -> detected mode …` |
| `WifiTap` / `WifiViaNet` | 面板 | 找到 Allow / 点击结果 / `fallback` |
| `SmartDark` | 暗色 | 写入结果 / 跳转行 / 收敛超时 |
| `AutoClick` | 安装器 | 命中的按钮文本 / 点击结果 |
| `TriggerAccSvc` | a11y | `evt <type>/<pkg>`（同 key 去重） |
| `SettingsController` | 设置 | `apply target/normal`、`order=` |

**测量方法学**：状态迁移日志优于周期日志 —— 想知道"当时屏幕状态"，看同一窗口内是否有 `poll parked:` / `poll resumed`，比 60 s 采样更准（这也是删除心跳的依据）。

---

## 9. 构建与发布

```bash
./build_apptrigger.sh <verCode> <name> <outApk>
# 例：./build_apptrigger.sh 99 v70.29-lean2 AppTrigger-v70.29-lean2.apk
```

- `versionCode` 单调递增，`versionName` 形如 `v<主>.<次>-<关键词>`。
- 版本链：86 → 99（见 SRS §8）。
- 安装：`export MSYS_NO_PATHCONV=1`（否则 Git Bash 会把 `/data/local/tmp` 改写为 Windows 路径，报 `remote secure_mkdirs() failed`）。
- 当前产物：`AppTrigger-v70.29-lean2.apk`，md5 `2796b242fa2893b2234f7a0a3f24f8d9`，70,262 B。

---

## 10. 测试与验证方法

### 10.1 磁贴 IPC 计数

```bash
D=<serial>; adb -s $D logcat -c
for i in 1 2 3 4; do
  adb -s $D shell cmd statusbar expand-settings; sleep 1
  adb -s $D shell cmd statusbar click-tile com.example.apptrigger/.WifiTileService; sleep 2
  adb -s $D shell cmd statusbar collapse; sleep 1
done
adb -s $D logcat -d -s WifiTile:V | grep -c "refresh tile=ok"   # paints
```

### 10.2 息屏零唤醒

```bash
adb -s $D shell input keyevent KEYCODE_SLEEP; sleep 60
adb -s $D logcat -d -s ForegroundWatcher:V | tail          # 应为 0 条
adb -s $D shell input keyevent KEYCODE_WAKEUP              # 应出现 poll resumed
```

### 10.3 零周期磁盘写

```bash
P=$(adb -s $D shell pidof com.example.apptrigger)
adb -s $D shell cat /proc/$P/io > /tmp/t0; sleep 60
adb -s $D shell cat /proc/$P/io > /tmp/t1; diff /tmp/t0 /tmp/t1   # write_bytes 应不变
```

### 10.4 已知测试陷阱

| 陷阱 | 现象 | 规避 |
|---|---|---|
| `click-tile` 不触发 onClick | 无 onClick 日志 | `uiautomator dump` 取 bounds → `input tap` |
| tag 过滤抓不到日志 | 0 行 | `logcat -d --pid=<pid>` |
| `adb -r` 后 prefs 保留 | 模式仍是旧值 | `pm clear` 才会重探 |
| 3.99 上 `pkill -f "adb.*logcat"` | 匹配到 SSH 自身 → 命令静默自杀 | 用具体 PID，勿用宽泛 pattern |

---

## 11. 设计决策记录（ADR 摘要）

| 决策 | 备选 | 选择理由 |
|---|---|---|
| 息屏 park（零定时器）而非兜底 tick | 8 s 兜底 / 30 s 兜底 | 兜底 tick 唯一动作是打日志，恢复全在广播接收器；实测删除后无功能损失 |
| 心跳日志彻底删除 | 加开关 / 只删 getter | 无任何代码消费；每 60 s 花 2 次 binder + 2 次 pref 读 |
| 去重窗口 800 ms 而非更大 | 1500 ms / 按 tick 周期 | 守卫含"状态相同"条件，更大的窗口只会拖慢真实变化的呈现 |
| WiFi 失败回退面板而非跳设置页 | 打开 WiFi 设置 | 用户明确要求一次点击完成、不跳转 |
| 模式按设备学习而非全局常量 | 统一直切 | 同一 APK 在不同 ROM 上行为不同，硬编码必然在一半设备上失败 |
| `CAP_UNKNOWN` 不参与判定 | 视为不可用 | 避免新装设备被误标"ROM 拒绝" |

---

## 12. 遗留与演进

| 编号 | 事项 | 优先级 | 说明 |
|---|---|---|---|
| T-01 | FGS `types=0x0` | 中 | 提 targetSdk ≥34 的前置；需 manifest + 权限 + 三参 `startForeground` + `POST_NOTIFICATIONS` |
| T-02 | tick 线程命名 | 低 | 纯可读性 |
| T-03 | Fusion 直切归因 | 低 | app 侧无法绕过框架门，需框架层 dump |
| T-04 | A14/A15 的"息屏 park / 无目标不扫描"复测 | 低 | 需先在设备上启用监控（新装默认关闭） |

---

## 13. 文档变更记录

| 文档版本 | 软件版本 | 变更 |
|---|---|---|
| v1.0 | v70.29-lean2 (99) | 初版：13 条 FR + 9 条 NFR，完整覆盖到 lean2 |
| v1.1 | v70.30-idlelabel (100) | 新增 FR-14：数值型文案必须跟随配置（idle 超时）；HDD §4.10.1 记录实现方式 |
| v1.1 | v70.31-pickeronly (101) | 修订 FR-01：目标包名仅保留 picker；HDD 配置页表格同步 |
| v1.1 | v70.32-a17notile (102) | 配置页第 7 节增加 `Build.VERSION.SDK_INT >= 37` 门禁（A17+ 不再提供添加磁贴，系统已有 WiFi/蜂窝开关）；`WifiTileService` 保留不动 |
| v1.1 | v70.33-addback (103) | `WifiTileService.removeTile()`：`settledGone` 之后**无条件**把组件恢复 `COMPONENT_ENABLED_STATE_ENABLED`（禁用组件在 QS 编辑器中不可见 ⇒ 关掉后无法手动加回），并用 `settledPresent(400 ms)` 二次校验；返回 true 仅当"组件可添加且磁贴确实不在列表" |
| v1.1 | v70.34-split (104) | `SettingsController` 相位化：`start_dark`/`start_invert`/`start_order` + `stop_dark`/`stop_invert`/`stop_order` 六个新键；OFF 的动作不写入、不调 `setUiMode`；`stop_order` 缺失时回落 `recover_order`；`ConfigActivity` §2 改为 START/STOP 两组勾选 + 两个顺序按钮 + 实时 "Effective plan" 预览 |
| v1.1 | v70.35-recover (105) | 反色回收加固：① `applyNormalState()` 在 restore 模式下把 `snap_invert != 0` 一律降为 0（`Log.w "refused"`），杜绝"快照被自己的写入污染 → STOP 把反色又恢复成 ON"；② `has_snap` 复用为持久"状态未收回"标记，`ForegroundTracker.reset()` 在 `inTarget == false` 但 `has_snap == true` 时也执行 `applyNormalState()`（进程被杀/强停后 `inTarget` 静态字段已归零，原来无人回收）；③ `ForegroundWatcherService.tick()` 增加 stuck-state 看门狗：`has_snap` 置位且无目标在跟踪超过 3 s 即收回（覆盖 a11y 掉线导致检测失明的场景） |
| v1.1 | v70.36-recents (106) | 从最近任务返回的 START 延迟修复：① `ForegroundTracker.noteOverviewOnTop()/overviewWasOnTop()` —— 只有**轮询实际读到焦点窗口属于概览面**（launcher / SystemUI）才记时间戳，a11y 事件不记（滑动回桌面时 launcher 事件先到、app 窗口仍持有焦点，信事件会重新触发 v36 的闪烁）；② `pollOnce()` 新增 `ENTER by overview-return` 快路径：`targetByActive && !targetByUsage && overviewWasOnTop()` 即判为真实返回，`strong=true` 直接 ENTER，跳过 1500 ms `ENTER_SUSTAIN_MS` 佐证等待；③ `targetByActive` 分支增加 `isInTarget()` 早退，避免状态已正确时仍每 400 ms 跑一轮窗口遍历 + UsageStats 查询 |
| v1.1 | v70.37-a11ywarn (107) | ① `ConfigActivity.refreshA11yWarn()` + `a11yMissing()`：a11y 未绑定（且设置里未列出/总开关关）时显示红色横幅，点击跳无障碍设置；② `ForegroundWatcherService` 一次性 `Log.w "accessibility service NOT bound"`；③ usage-only 路径新增 `freshTargetResumePkg()`（只认**目标** app 的 fresh resume —— 点最近任务卡片时 launcher 的 resume 常晚于 app，取「最新 resume」会漏判）与 `EXIT_HOLD_MAX=1`（无窗口信息时，桶里的「别人在顶层」不足以判退出，但也不多等） |
| v1.1 | v70.39-permblue (109) | 权限按钮着色：`refreshPermColors()`（`onResume` 调用）三源检查 → `setGranted()` 蓝色加粗 `0xFF1E88E5` / 恢复默认色；`permColorDefault` 在创建时采样，避免主题差异 |
| v1.2 | v70.40-wifissid (110) | 新增 `WifiName`（两级 SSID 探测 + 去引号 + 拒占位串 + 一次性日志）；`WifiTileService.refresh()` 画副标题、去重键加 SSID；`wifiRx` 兼听 `NETWORK_STATE_CHANGED_ACTION`；manifest +`ACCESS_NETWORK_STATE`（normal）/`ACCESS_FINE_LOCATION`+`ACCESS_COARSE_LOCATION`（运行时可选）；`ConfigActivity` §3 增 `D. Location` 项（`askLocationPermission()` / `hasLocationPermission()` / `locationSwitchOn()` / `onRequestPermissionsResult()`），`refreshPermColors()` 纳入 D |
