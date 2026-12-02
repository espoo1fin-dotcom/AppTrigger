# AppTrigger v55 — DUT-only 实测报告（含证据）

- 设备：`LBTSUKJRTSM749C6` / **HYMA A10**（FOXX Development Inc）/ Android **16 (sdk 36)** / 1080×2436 @420dpi（可用区 1080×2305）
- 时间：2026-11-28 01:59 – 02:10（GMT+8）
- 交付物：`AppTrigger-v55-portable.apk` md5 `38cc74060a988ed00f71820db799463e`（49,707 B，debug 签名，versionCode 55）
- 原则不变：**按钮角色只用资源 id 判定，不读文案**；不认识的界面一律不动手

---

## 1. 四个安装器界面的实测矩阵

| 界面 | 判定依据 | 结果 | 证据（logcat `AutoClick`） |
|---|---|---|---|
| **未知来源警告页**<br>`message + Cancel/Continue`，无 `install_*` id | `android:id/message` 存在 + **无** `alertTitle` + **无** `uninstall*` id | ✅ 自动点 Continue | `02:08:26.390 clicked android:id/button1 (positive) on ? [screen=warn]` |
| **安装确认页**<br>`install_confirm_question + Cancel/Install` | `install_confirm*` id | ⚠️ **本 ROM 无法点击**，安全等待（见 §2） | `positive button not in tree — tapping geometry (910,1377)` |
| **安装成功页（只有“完成”）** | `install_success` id | ✅ 自动点完成 | `02:09:05.356 clicked android:id/button2 (done) on ProbeNoLaunch [screen=success]` |
| **安装失败页（只有“Done”）** 新增 | `install_failed*` id | ✅ 单按钮直接点掉 | `02:10:08.330 button bar holds a single button — taking it (Button id=android:id/button1)`<br>`02:10:08.332 clicked android:id/button1 (done) on ProbeBad [screen=failed]` |

成功页与失败页点完后焦点立即回到文件管理器（`mCurrentFocus=...documentsui...FilesActivity`），批量不会卡住。

> 本次“只有完成/只有 Done”的弹窗是用 **无启动入口的探针包**（`com.probe.nolaunch`，无 launcher activity ⇒ 系统不显示“打开”）和 **无 dex 的坏包**（触发 `install_failed_invalid_apk`）构造出来的，属于真实系统界面，不是模拟。

---

## 2. 两个硬阻塞（本 DUT 特有，已取到系统级证据）

### 2.1 确认页的正面按钮不在无障碍树里

同一毫秒、同一窗口，两套连接看到的东西不一样：

**我们的服务（`files/tree.txt`）** —— `buttonPanel` 里只有一个按钮：

```
ScrollView id=android:id/buttonPanel  bounds=[70,1295][1010,1459]
  LinearLayout id=null
    Button id=android:id/button2 text=Cancel clickable=true bounds=[635,1306][810,1448]
TextView id=com.android.packageinstaller:id/install_confirm_question  clickable=true
```

**uiautomator（另开一条 a11y 连接）** —— 两个按钮都在：

```
ProbeNoLaunch              | android:id/alertTitle
Do you want to install...  | ...:id/install_confirm_question
Cancel                     | android:id/button2 | [635,1306][810,1448]
Install                    | android:id/button1 | [810,1306][978,1448]
```

排除过的原因（每条都有证据，不是推测）：

| 假设 | 验证 | 结论 |
|---|---|---|
| 缺 `flagIncludeNotImportantViews` | 编译进 APK 并复核：`accessibilityFlags=0x53`（=default\|includeNotImportant\|reportViewIds\|retrieveInteractiveWindows） | ❌ 加了还是看不到；已回退（不用为它付 CPU） |
| 控件树缓存过期 | v50/v53 加 `root.refresh()` + `refreshTree(root,3)`（逐层 refresh） | ❌ 仍然只有 Cancel |
| 文本实时查询能绕过缓存 | v54 `findAccessibilityNodeInfosByText("")` live scan | ❌ 返回空 |
| 按钮在另一个窗口 | `dumpsys window windows`：安装器只有 #7（对话框 28,981–1052,1501）/#9(1199–1283)/#10；Install 的 y=1306–1448 落在 #7 内 | ❌ 同一窗口 |

结论：这是该 ROM（Google 安装器 + FOXX/HYMA 定制）**只对 UiAutomation 类连接暴露该按钮**的行为，第三方无障碍服务拿不到。安全但失效——不会误点“取消”。

### 2.2 注入手势被系统以“遮挡”为由丢弃

几何兜底（`dispatchGesture`）在本机**必然失败**，日志是系统级判定的：

```
W InputDispatcher: Untrusted touch due to occlusion by /1000
W InputDispatcher: Dropping untrusted touch event due to /1000
```

- 同一坐标（894,1377）用 `adb shell input tap`（**可信**注入）立刻推进到 `InstallInstalling`；用服务注入则毫无反应。
- v47 已修掉一个真实缺陷：单点 Path（0 长度笔画）在本机被静默丢弃 → 改 `moveTo + lineTo(x, y+1)`、时长 60 ms，并接上 `GestureResultCallback`，现在能看到 `gesture geometry completed`——事件发出去了，被 InputDispatcher 挡在窗口外。
- 因此 v50 起几何点击不再“点一次就算成功”：失败即每 2.5 s 重试并继续盯，直到靠 id 点中或 60 s 上限。

---

## 3. 代码变更清单（v47 → v55）

| # | 变更 | 文件 | 为什么 |
|---|---|---|---|
| C6 | 新增 `screen=warn`：`message` 存在 + 无 `alertTitle` + 无 `uninstall*` id → 点正面按钮 | `AutoClicker.click` | 侧载链路上这道门 v46 直接放弃，10 s 后整条流程断死 |
| C7 | 新增 `screen=failed`：`install_failed*` → 只按“按钮条唯一按钮”规则点 | `AutoClicker.act` | 失败页也是完成页，不点掉会卡住批量 |
| C8 | 手势笔画 `moveTo + lineTo(y+1)`、40→60 ms、加完成/取消回调 | `dispatchTap` | 单点笔画在本机被静默丢弃；回调让“发出去没生效”可诊断 |
| C9 | 几何点击改“重试+继续盯”（`GEOMETRY_RETRY_MS=2500`），并打一条明确的丢弃提示 | `AutoClicker.act` | 一次注入失败不代表放弃，id 通道可能随后可用 |
| C10 | 每次弹窗首访 dump 一次控件树 + 打印 `act=`/`windowId`/`bounds` | `AutoClicker.act` | 陌生 ROM 只需一份 logcat 就能定位 |
| — | `root.refresh()` / `refreshTree()` / `findAccessibilityNodeInfosByText("")` 通道 | 同上 | 均为“绕过缓存”的尝试，本机无效但成本在失败路径上，保留作兜底 |
| — | `event.getClassName()` 只在 `TYPE_WINDOW_STATE_CHANGED` 取值 | `TriggerAccessibilityService` | 实测内容变更事件返回的是 `android.widget.ScrollView`（视图类），会污染判定 |

安全边界（保持）：`uninstall_confirm` 之类的 id 一律**不匹配** `install_confirm`（末段 `startsWith` 语义）；两按钮的完成页不点；`button2` 在确认页永不点。

---

## 4. 回归（v55，同机同配置）

| 项 | 结果 |
|---|---|
| 反色跟随 | 目标 app 前台 `invert=1` → HOME `invert=0`，**2/2 通过** |
| 稳态 CPU（launcher 前台、亮屏、20 s） | **22 jiffies / 20 s ≈ 1.1%**（与 v38 的 1.1%、v46 的 1.05% 同级，无退化） |
| watcher 心跳 | `hb delay=1500 inTarget=false gate=ACTIVE idleStop=false` 正常 |
| 崩溃/ANR | 0 / 0（全程 10 分钟真实操作） |

---

## 5. 待决策（需要你拍板）

1. **确认页在本 ROM 不可点击**——要不要接受“这台机器只能靠应用宝自己的安装权限走 AOSP 布局”？还是加一条 `su -c input tap`（root 通道，MacroDroid 同款）作为兜底？后者会引入 root 依赖，我默认不做。
2. 若批量里出现 `install_failed*`，当前会**点掉并继续**（不再等 10 s 放弃）——符合“不许卡住”的目标，但如果你的策略是“失败就停下来人工看”，需要改成报警而非继续。
3. `WATCH_MAX_TICKS` 仍为 150（60 s），按你之前的要求未动。

---

## 6. 推荐方案（针对你们自己出 ROM 的场景）

本 ROM 的确认页对第三方无障碍服务不可见，这在该机型上无解；但**你们是 ROM 方**，有更干净的路径：

- 给 AppTrigger 加 `android.permission.INSTALL_PACKAGES`，做成 **priv-app + 平台签名**。这样它可以直接
  `PackageInstaller.Session.commit()` 提交流程，**完全不需要点“安装”弹窗**，也就绕开了本报告 §2 的两个硬限制。
- 无障碍自动点击继续保留，作为**非特权设备/应用宝自有权限场景**的兜底（那类布局在 HMD 上已验证可点）。
- 这条路也顺带解决“未知来源警告页”：有 INSTALL_PACKAGES 的设备不需要该页。

代价：只有自家 ROM 能这么做；卖给第三方机型时仍要回到无障碍方案，所以两套都要留。
