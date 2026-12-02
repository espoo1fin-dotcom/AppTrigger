# AppTrigger v46 — 变更 / 审计 / 测试报告

> 目的：供 review。每条变更都带 `file:line` 和实机证据；每条优化都标明"已实施 / 建议未实施"。
> 日期：2026-11-28 · 被测版本：v46（md5 `07c35979322a86571de76458f6722b5a`，49,707 B）
> 设备：DUT `LBTSUKJRTSM749C6`（HYMA A10 / Android 16 / sdk36 / 1080×2305 @2.625）

---

## 1. 摘要

| 问题 | 结论 |
|---|---|
| v46 能否在别的屏幕尺寸工作 | **能**。所有点击坐标来自实时 `getBoundsInScreen()`；唯一几何阈值已从 px 改为 dp |
| v46 能否在别的 Android 版本工作 | **大部分能，且失败安全**。认不出的安装器界面一律 `unknown` → 10 s 后停手，不会误点 |
| 已发现的功能缺口 | **1 个**：Android 16 侧载（文件管理器装 APK）的"未知来源警告页"没有 `install_confirm` id，v46 判为 unknown 不点（安全但未覆盖）→ 见 §4 |
| 是否影响已有功能 | **否**。反色跟随回归见 §3；AutoClicker 与前台检测无共享状态 |
| 是否引入性能退化 | **没有**。稳态 CPU 1.05%（≈ v38 的 1.1%）；watcher 只在安装器窗口在场时运行 |

---

## 2. 变更清单（5 项，全部为增量，无重写）

### C1 — 几何兜底阈值：px → dp（跨分辨率的核心修复）

- 位置：`AutoClicker.java` `tapPositiveByGeometry()`
- 改动：
  ```java
  // before
  if (free < 120) return false;
  int x = nb.right + Math.min(80, free / 2);
  // after（v46）
  float den = svc.getResources().getDisplayMetrics().density;
  int minGap = (int) Math.max(48f * den, nb.width() * 0.5f);
  if (free < minGap) return false;
  int x = nb.right + free / 2;
  ```
- 依据：`free` 是"取消按钮右侧到按钮条右边缘的空隙"。只有一个按钮时它等于面板内边距（本机 30 px ≈ 11 dp）；有两个按钮时它约等于第二个按钮的宽度。
- 旧值 120 px 在 420 dpi 上 = 46 dp（够用），在 240 dpi 上 = 80 dp（**会把双按钮误判成单按钮**，永不点击）。
- 实机证据（DUT，density 2.625）：
  ```
  positive button not in tree — tapping geometry (904,1377) gap=212 minGap=126 density=2.625 neg=[623,1306][798,1448]
  clicked android:id/button1 (positive) on 亲邻开门 [pkg=com.google.android.packageinstaller]
  ```
  `minGap=126` = max(48×2.625=126, 175×0.5=87.5)，与新的 dp 公式一致。

### C2 — `flatten()` 节点上限 400 → 1500

- 位置：`AutoClicker.java` `flatten()`
- 依据：新版全屏安装页（权限列表）节点数可超 400；BFS 截断会静默丢掉按钮行。`findAccessibilityNodeInfosByViewId` 自带遍历，不受此上限影响，只有 walk 兜底受影响。
- 风险：单次遍历内存增加（最多 1500 个引用，约 12 KB）；只在安装器窗口在场时发生。

### C3 — `idsOf()` 打印上限 12 → 24

- 位置：`AutoClicker.idsOf()`
- 依据：陌生 ROM 一次日志看全 id，避免"贴一半日志再来一轮"。

### C4 — unknown 界面打印机型自识别信息

- 位置：`AutoClicker.click()` 的 unknown 分支
- 新增一行日志：`MANUFACTURER / MODEL / sdk / width×height / density / 安装器包名`
- 实机证据：
  ```
  unrecognised installer: FOXX Development Inc HYMA A10 sdk=36 screen=1080x2305 density=2.625 pkg=com.google.android.packageinstaller
  ```
  → 换机后一份 logcat 就能判断是哪台设备、什么密度，不用问用户。

### C5 — 成功页只有"完成"时点它（新需求 R17）

- 位置：`AutoClicker.java` 新增 `lonePanelButton()`，`act()` 内替换旧 fallback
- 规则：
  | 按钮条内容 | 动作 |
  |---|---|
  | `button2` 存在 | 点 `button2`（= 完成） |
  | `buttonPanel` 内**恰好 1 个** clickable | 点它（必然是"完成"，无需读文案） |
  | `buttonPanel` 内 **≥2 个** clickable | **放弃等待** |
- 为什么不是"永远点最后一个"：双按钮成功页是 `[完成][打开]`，最后一个就是"打开"——点了会拉起 app，毁掉无人值守批量。
- 修掉的旧隐患：v43 在这里 fallback 到 `find(button1)`，而双按钮布局中 `button1` = "打开"。

---

## 3. 回归测试（DUT LBTSUKJRTSM749C6）

> 脚本：`test_aptrigger_1hour.py`（纯 stdlib + adb，零 token），`--minutes 10`。
> 详见 `test_v46/report.md`、`results.csv`、`metrics.csv`。

### 3.1 总览（`test_v46/report.md`）

| 指标 | 值 |
|---|---|
| 结果 | **239 PASS / 2 FAIL / 4 SKIP** |
| 运行时长 | 7m25s（`--minutes 10`，soak 约 5 min） |
| 崩溃 / ANR | **0 / 0** |
| 切换延迟 p95 | **1894 ms**（阈值 4000） |
| PSS 增长 | **-52.3%**（无泄漏；终值 59 MB） |
| soak 期间 CPU | 6.6%（每 3 s 一次切换的高频工况，**不是**稳态） |
| 稳态 CPU（另测） | **1.05%**（21 jiffies / 20 s，launcher 前台空闲） |

### 3.2 逐项

| 用例 | 结果 | 说明 |
|---|---|---|
| TC01 preflight | PASS | 权限 / 无障碍 / 开关 / 基线 (2,0) 全绿 |
| TC02 8× 进出 | PASS 16/16 | ENTER 1.23–1.90 s |
| TC03 快速 kill（0.1 / 0.5 / 1.2 s） | PASS 3/3 | 均回落 (2,0) |
| TC04 recents → 重选卡片 | PASS 2/2 | 退出 (2,0) / 重进 (1,1) |
| TC05 双目标 | SKIP | 脚本仍走 v41 之前的 UI 路径（选择器已改 ListView+搜索框）→ **脚本问题，非产品** |
| TC06 idle stop | **FAIL 2** | 真实产品缺陷，见 3.3 |
| TC07/08/09 | SKIP | 熄屏 / 固定应用 / 分屏：按设计手动测 |
| TC10 soak | PASS 全绿 | 每 3 s 切换一轮，无一次抖动 |
| TC11 资源 | PASS | PSS 59 MB、增长 -52.3%、FD 164（阈值仅记录） |
| TC12 性能 | PASS | p95 1894 ms < 4000；0 crash/ANR |

### 3.3 TC06 失败的真实原因（产品缺陷，**非 v46 引入**）

`IdleGate.stopNow()` **在 v37 已退役**（函数体直接 `return false`），但配置页仍保留可勾选的复选框 → **开关是死的**。

- 证据 1（勾选后日志）：
  ```
  01:48:29 ForegroundWatcher: hb delay=1500 inTarget=false gate=ACTIVE idleStop=true
  01:48:40 ForegroundWatcher: hb delay=1500 inTarget=false gate=ACTIVE idleStop=true
  ```
  15 s 无触摸，`gate` 恒为 `ACTIVE`，无 `detection PAUSED`。
- 证据 2（源码）：`IdleGate.java` 注释 `v37: RETIRED`，`stopNow()` 恒 false。
- 影响：UI 骗人（用户以为开了省电，实际无效果）；默认 `false` 所以一直没被发现。
- 修复建议（P0，未实施）：复选框置灰 + 文案改为 `Idle stop was retired in v37 (it caused missed closes)`，或直接移除。
- 与 v46 的关系：**无关**。v46 只改 `AutoClicker.java`。

### 3.4 AutoClicker 端到端（另测，不在上面脚本内）

| 场景 | 结果 | 证据 |
|---|---|---|
| 更新确认页（与应用宝同款） | ✅ 自动点"更新" | `clicked android:id/button1 (positive) on 亲邻开门` |
| 几何兜底 + dp 阈值 | ✅ 生效 | `gap=212 minGap=126 density=2.625` |
| 准备页（只有取消） | ✅ 正确等待 | `installer screen=progress (no question yet)` |
| 服务重连捡起已有弹窗 | ✅ | `installer already on screen at (re)connect — arming` |
| 未知来源警告页 | ⚠️ 不点（安全但未覆盖） | `screen=unknown ids=android:id/message,...` → §4 |
| 成功页"只有完成" | 未能在本机构造 | 需 HMD 侧载或应用宝复现 |


---

## 4. 新发现的功能缺口（v47 候选，已取证）

### 4.1 现象

从「文件管理器 → 点 APK」侧载时，Android 16 先弹一个**未知来源警告页**，结构如下（`tree.txt` 原文）：

```
node class=android.widget.TextView id=android:id/message text=Your phone and personal data are more vulnerable to attack by unknown apps...
node class=android.widget.ScrollView id=android:id/buttonPanel
node class=android.widget.Button id=android:id/button2 text=Cancel   clickable=true bounds=[592,1320][767,1462]
node class=android.widget.Button id=android:id/button1 text=Continue clickable=true bounds=[767,1320][978,1462]
```

- **没有 `install_confirm` 前缀的 id**，因此 v46 判为 `unknown`：
  ```
  installer screen=unknown (no question yet), ids=android:id/message,android:id/buttonPanel,android:id/button2,android:id/button1
  ```
- 行为是**安全**的（没有误点），但功能上是漏的：这一页需要点 `Continue` 才能进入真正的"更新/安装"确认页。
- 我手动点掉这一页后，**下一页立刻被 v46 正确处理**：
  ```
  installer already on screen at (re)connect — arming
  clicked android:id/button1 (positive) on 亲邻开门
  ```
  → 说明缺口只在"警告页"这一层，主链路正常。

### 4.2 为什么不能简单按 id 放行

警告页和**卸载确认页**的结构完全相同：`message + buttonPanel + button1/button2`，只有文案不同（Continue vs OK）。按 id 放行 = 有概率把"确定卸载"点下去，这是设计上明确禁止的。

### 4.3 v47 建议方案（语言无关，不读文案）

用 **Activity 类名**作为第三层判据（由 `AccessibilityEvent.getClassName()` 给出，`TYPE_WINDOW_STATE_CHANGED` 时就是 Activity 全名）：

| Activity 名包含 | 含义 | 动作 |
|---|---|---|
| `PackageInstallerActivity` / `InstallStart` / `InstallStaging` | 安装流程 | 允许"message + button1/button2"结构 → 点 button1 |
| `UninstallerActivity` / `Uninstall*` | 卸载流程 | **永不点击** |
| 其他 | 未知 | 保持现状（不点） |

实现量约 20 行：`onAccessibilityEvent` 把 `event.getClassName()` 传给 `AutoClicker`，`click()` 里多一个分支。**不引入任何文案匹配**。

### 4.4 另一个观察：DocumentsUI 侧载路径存在 session 异常

同一轮测试中观察到反复点击但安装不推进：

```
01:36:14 clicked android:id/button1 (positive) on 亲邻开门
01:36:22 clicked android:id/button1 (positive) on 亲邻开门   ← 8 s 幂等窗口过期后重复
PackageInstaller: No source found for package com.qinlin.edoor
```
`lastUpdateTime` 未变化。根因**未完全归因**，两个候选：
1. 我为了触发弹窗反复 `am start`，产生了多个 InstallStart/session，PackageInstaller 状态被污染（测试方法副作用）；
2. Android 16 从 DocumentsUI 侧载时 staging 文件被 `DeleteStagedFileOnResult` 清理，session 拿不到 source。

**重要**：这条**不是 v46 引入的**（v46 没改 session/点击时序）。v44 在 HMD 上通过应用宝跑通 60+ 应用更新，session 由应用宝创建，路径不同。建议 v47 加一条防护：**同一 `pkg+title` 连续点击 N 次仍未推进 → 停机并记一条 `stuck` 日志**，避免无意义重复点击（见 O3）。

---

## 5. 优化建议（按收益排序，均未实施）

### P0 — 建议 v47 做

| # | 建议 | 证据 | 代价 |
|---|---|---|---|
| O1 | **AutoClicker 的 400 ms 树遍历迁到 HandlerThread** | `AutoClicker.java` 用 `new Handler(Looper.getMainLooper())`；每 tick 走 `flatten()`（上限已 1500）+ 跨进程 `getBoundsInScreen()` | ~30 行；点击需切回主线程 |
| O2 | 复用 `flatten()` 的 `ArrayList`/`ArrayDeque` | 每 tick new 两个容器，60 s 内 150 次 | 低，注意不可重入 |
| O3 | **卡死检测**：同 `pkg+title` 点击 ≥3 次仍未推进 → 停 + 打 `stuck` | 本次实测的重复点击循环（§4.4） | 低 |
| O4 | 侧载警告页支持（§4.3，用 Activity 类名） | `ids=android:id/message,buttonPanel,button1,button2` 且无 `install_confirm` | ~20 行 |

### P1 — 体验

| # | 建议 | 证据 |
|---|---|---|
| O5 | 配置页"一键授权"（三项状态 + 跳转） | 每次重装要手敲 3 条 adb（§8 坑 1 + §12.5） |
| O6 | 状态行显示"最后点击时间 + 包名" | 现在只有 `clicks=N`（`AutoClicker.status()`） |
| O7 | targets 导入/导出 JSON | 包列表手点，换机要重配 |

### P2 — 功耗 / 内存

| # | 建议 | 证据 / 风险 |
|---|---|---|
| O8 | 自适应轮询 1500 → 2500 ms（亮屏无目标时） | v37(1000)=1.6% → v38(1500)=1.1%，斜率 ≈0.1%/100 ms；但退出延迟会变 2.5 s，与 R4 冲突，需 A/B |
| O9 | `ConfigActivity` 不预取全量 `queryIntentActivities` | 打开配置页时约 200 个 ResolveInfo；只影响打开速度 |
| O10 | `typeWindowContentChanged` 无法动态订阅 | 现靠 `onEvent` 首行 `isInstaller(pkg)` 提前 return 兜住；v44 已证明该事件必需，不建议去掉 |

### 明确不做

| 项 | 原因 |
|---|---|
| 文案/多语言兜底 | 用户明确否决；且 `uninstall_confirm` 误判是真实破坏性风险 |
| `WATCH_MAX_TICKS` 150 → 300 | 用户明确保持 60 s |
| 引入 root / Shizuku 提权 | BSP 场景走 priv-app 平台签名即可 |

---

## 6. MacroDroid 对标结论（详见 DESIGN.md §13）

- 我们**更强**：双源融合（MacroDroid 单 UsageStats 会在桌面/最近任务误判）、事件时延 155 ms vs 1500 ms、ScreenGate/PinGate（MacroDroid 无闸门，灭屏仍轮询）、安装器点击用资源 id（MacroDroid 的 UI Interaction 靠文本/坐标）。
- MacroDroid **更强**：提权通道（root / Shizuku）；通用宏表达力（我们刻意不做）。
- 结论：差距只在提权与通用性，不在核心检测算法。不建议照搬其架构（它 90% 复杂度对单用途是纯开销）。

---

## 7. Review 清单（建议逐项确认）

- [ ] C1 的 `minGap` 公式接受（`max(48dp, 取消按钮宽×0.5)`）
- [ ] C5 的"双按钮不点"策略接受（宁可不完成，也不点"打开"）
- [ ] §4.3 的 Activity 类名方案是否批准（v47）
- [ ] O1/O3 是否立项
- [ ] O8 是否要做 A/B（与"关闭要快"冲突）
