# AppTrigger

> 一个**只做一件事**的 Android 触发器：当指定 app 进入 / 离开前台时，改写系统设置
> （深色 `ui_night_mode`、反色 `accessibility_display_inversion_enabled`、SmartDark `hwui_force_dark`），
> 外加一个独立的 QS WiFi 磁贴与"安装器弹窗自动点击"。
> 不 root、不 Xposed、不联网。

**当前版本** `v70.40-wifissid`（versionCode 110）· **minSdk** 29 · **实测** Android 14 / 15 / 16 / 17

<sub>English: A single-purpose Android automation app that flips system settings when a chosen app
enters or leaves the foreground, plus a Quick Settings Wi-Fi tile and an unattended installer-dialog
clicker. No root, no network permission (there is no `INTERNET` permission at all), no telemetry.</sub>

---

> **接手 / 交给别的 AI**：先读 [`AGENTS.md`](AGENTS.md)（红线与验证方法），
> 再读 [`docs/TRACEABILITY_AppTrigger_v1.0.md`](docs/TRACEABILITY_AppTrigger_v1.0.md)（FR → 类 → `file:line` → 验收命令）。

---

## 为什么要它

原机上的这套行为本来是 MacroDroid 实现的，但要装全家桶、要绑它的辅助服务、且在很多 ROM 上会被杀。
本项目只保留这一条链路，代价可测：**稳态 CPU 0.0%、PSS 24.6 MB、常驻唤醒锁 0、周期磁盘写 0**。

## 功能

| 模块 | 做什么 | 关键约束 |
|---|---|---|
| **前后台触发**（FR-01/02/03） | 目标 app 进前台 → 写入目标态设置；离开 → 按 `fixed` / `restore` 策略还原 | 双源检测：a11y 为主、UsageStats 为备；冲突时 400 ms 加速采样 |
| **SmartDark**（FR-05/06） | 一键写 `settings global hwui_force_dark`；已 ON 时改为深链跳到开发者选项对应行 | 无 `WRITE_SECURE_SETTINGS` 时退化为"跳转+高亮"，只跳不代点 |
| **WiFi 磁贴**（FR-07/08/09） | 单击切 WiFi，长按进设置；图标/描述跟随真实状态 | 三模式 `DIRECT / PANEL / MIXED` 由**实测能力**自动学习；部分 ROM 拒绝直切则回退 Internet 面板 |
| **安装器自动点击**（FR-04） | 检测安装器 Activity，自动点"安装/完成/继续"，支持连续批量 | 单会话硬超时 ≈60 s；不误点"取消" |
| **开机自恢复**（FR-12） | `BOOT_COMPLETED` 后恢复监控与待办 | —— |
| **自检与诊断**（FR-10/13/14） | 逐项显示授权状态、当前 WiFi 模式与能力来源、磁贴是否在列表、最近错误 | 所有数值来自配置源，界面文案不写死秒数 |

> FR / NFR 编号与验收标准见 [`docs/SRS_AppTrigger_v1.0.md`](docs/SRS_AppTrigger_v1.0.md)。

## 架构

```
┌──────────────────────────────────────────────────────────────────────┐
│ 表现层   MainActivity / ConfigActivity / WifiPrefsActivity            │
│          配置读写 · 权限引导 · 状态展示 · 手动测试通道                 │
├──────────────────────────────────────────────────────────────────────┤
│ 业务层   ForegroundTracker  (进入/退出状态机，去重)                    │
│          SmartDark         (force-dark 收敛 / 深链)                   │
│          AutoClicker       (安装器弹窗点击)                            │
│          WifiMode · WifiViaInternet · WifiOneTap  (WiFi 策略)         │
├──────────────────────────────────────────────────────────────────────┤
│ 调度层   ForegroundWatcherService (FGS + 单线程 scheduler)             │
│          门禁 ScreenGate / PinGate / IdleGate —— 息屏、锁屏、空闲即 park │
├──────────────────────────────────────────────────────────────────────┤
│ 系统接口 TriggerAccessibilityService (a11y 主检测)                     │
│          WifiTileService (QS 磁贴) · SettingsController (Secure 写)    │
│          Prefs (SharedPreferences 缓存)                               │
└──────────────────────────────────────────────────────────────────────┘
```

设计要点（细节见 [`docs/HDD_AppTrigger_v1.0.md`](docs/HDD_AppTrigger_v1.0.md)）：

- **无目标不扫描**：`enabled && targets 非空` 不成立时不排定时器、不扫 a11y、不查 UsageStats。
- **息屏/锁屏零唤醒**：不排任何定时器（park 语义），仅靠 `SCREEN_ON` / `USER_PRESENT` 广播唤醒。
- **零 Alarm / 零 WakeLock**：调度只在进程内执行器里，进程结束即停。
- **IPC 预算**：单次磁贴点击的 `updateTile()` ≤2 次（乐观一次 + 真实状态一次），实测 1.0~2.5。

## 目录结构

```
app/src/main/java/com/example/apptrigger/     17 个类，约 5.8k 行
├── ForegroundWatcherService.java   FGS 主循环 + 门禁 + 调度
├── ForegroundTracker.java          进入/退出状态机（去重、双源融合）
├── TriggerAccessibilityService.java 主检测源
├── AutoClicker.java                安装器自动点击（多匹配策略）
├── SmartDark.java                  force-dark 写入 / 深链
├── WifiTileService.java            QS 磁贴 + 添加/移除
├── WifiMode / WifiViaInternet / WifiOneTap   WiFi 三模式与面板路径
├── SettingsController.java         Secure 设置读写（含 su 兜底阶梯）
├── ScreenGate / PinGate / IdleGate 三层门禁
├── Prefs.java                      prefs 字典与默认值
├── ConfigActivity / WifiPrefsActivity / MainActivity
└── BootReceiver.java
app/src/main/res/                   strings / styles / values-night / drawable / xml
docs/                               SRS · HDD · 安全评审
build_apptrigger.sh                 手写 aapt2 流水线（debug / release 双模）
migrate_to_release.sh               换签名后的设备迁移（归档 prefs → 重装 → 重授权）
```

## 构建

不依赖 Gradle 守护进程，`build_apptrigger.sh` 直接走 `aapt2 → javac → d8 → zipalign → apksigner`：

```bash
# 调试包：debug 签名，保留 adb run-as 便于现场取样
./build_apptrigger.sh <versionCode> <versionName> <out.apk>

# 发布包：自有 keystore，不注入 android:debuggable
./build_apptrigger.sh <versionCode> <versionName> <out.apk> release
```

`release` 需要 `.signing/apptrigger-release.jks` 与口令（可用 `APPTRIGGER_KS_PASS` 覆盖）。
**该目录已被 `.gitignore` 排除，不在本仓库内**。首次自行建库：

```bash
mkdir -p .signing && head -c 18 /dev/urandom | base64 > .signing/.kspass && chmod 600 .signing/.kspass
keytool -genkeypair -v -keystore .signing/apptrigger-release.jks -alias apptrigger \
  -keyalg RSA -keysize 2048 -validity 10950 -dname "CN=AppTrigger, O=your-org, C=CN" \
  -storepass "$(cat .signing/.kspass)" -keypass "$(cat .signing/.kspass)"
```

> ⚠️ 换签名后**不能覆盖安装**（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），必须先 `adb uninstall`。
> 迁移脚本 `./migrate_to_release.sh <serial> <apk> --yes` 会归档 prefs、重装、重授权、补回磁贴。

改完代码记得重生成追溯矩阵（锚点失配会直接报错，不写文件）：

```bash
python tools/gen_traceability.py           # 重新生成 docs/TRACEABILITY_*.md
python tools/gen_traceability.py --check   # 只校验，适合放进 CI
```

## 安装与授权

```bash
adb install -r AppTrigger-<ver>.apk

# ① 写 Secure 设置（改深色/反色/force-dark 必需，无需 root）
adb shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS

# ② 备用检测：使用情况访问（也可在 设置 > 特殊应用访问 里手动开）
adb shell appops set com.example.apptrigger GET_USAGE_STATS allow

# ③ 主检测：无障碍服务（在 设置 > 无障碍 里手动启用）
# ④ QS 磁贴（Android 13+ 应用无法自行添加时必须用命令）
adb shell cmd statusbar add-tile com.example.apptrigger/.WifiTileService
```

## 实测矩阵

| 设备 | Android | 磁贴路径 | IPC / 点击 | 备注 |
|---|---|---|---|---|
| HMD Skyline | 15 | `mode=1` 直切 | **1.0** | 最优；`setWifiEnabled` 直接生效 |
| Nokia X20 | 14 | `mode=1` 直切 | 1.25 | —— |
| HMD Fusion | 15 | `mode=2` Internet 面板 | 2.0 | ROM 拒绝第三方直切，回退面板并记忆 |
| HYMA A10 (PNX) | 16 | 直切 + a11y 点 Allow | 2.5 | 基线设备，资源指标采集于此 |

全部机型的 `onClick` 均真实翻转 WiFi 状态，**crash = 0**。

## 已知限制

| 编号 | 限制 | 现状 |
|---|---|---|
| L-01 | **A13+ 第三方无法移除 QS 磁贴**（无 `STATUS_BAR` 权限、`sysui_qs_tiles` 会被秒级还原） | 配置页勾选框按真实结果回弹并提示手动移除；`removeTile()` 无论如何都把组件恢复 ENABLED，避免"关得掉、加不回" |
| L-02 | 部分 ROM 拒绝第三方直切 WiFi（`AirplaneModeOn` 残留标志） | 自动回退 Internet 面板（`mode=2`） |
| L-03 | `foregroundServiceType=0x0`、`targetSdk=28` | 待提升到 33/34（连带 `specialUse` + `POST_NOTIFICATIONS`） |
| L-07 | Android 17+ 系统已自带 WiFi / 蜂窝开关，本 app 磁贴无增益 | `SDK_INT ≥ 37` 时配置页不再提供"添加磁贴" |

## 安全

- **APK 不含 `INTERNET` 权限**，源码零 socket / HTTP / WebView ⇒ 无远程攻击面、无外传通道。
- `PendingIntent` 全部 `FLAG_IMMUTABLE`；无 exported Provider。
- 发布包必须用 `release` 模式构建（`--debug-mode` 会把 `android:debuggable="true"` 烧进 binary manifest，
  源码 manifest 里看不到它）。
- 完整评审（S-01~S-10、威胁模型、P0/P1/P2 建议）见
  [`docs/SECURITY_REVIEW_AppTrigger_v1.0.md`](docs/SECURITY_REVIEW_AppTrigger_v1.0.md)。

## 文档

| 文档 | 内容 | 什么时候看 |
|---|---|---|
| [`AGENTS.md`](AGENTS.md) | **接手契约**：开工顺序、代码地图、红线、验证命令、自动化陷阱 | 第一次碰这个仓库 |
| [`docs/TRACEABILITY_AppTrigger_v1.0.md`](docs/TRACEABILITY_AppTrigger_v1.0.md) | **追溯矩阵**（脚本生成）：FR/NFR/L → 类 → `file:line` → 验收命令 + 反向索引 + prefs 字典 | 要改某条需求、想确认它落在哪 |
| [`docs/SRS_AppTrigger_v1.0.md`](docs/SRS_AppTrigger_v1.0.md) | **需求规格说明书** v1.1：15 条 FR + 9 条 NFR + 7 条限制 + 验收矩阵 + 版本链 | 要"应该做什么 / 怎么验收" |
| [`docs/HDD_AppTrigger_v1.0.md`](docs/HDD_AppTrigger_v1.0.md) | **详细设计文档** v1.1：分层、线程模型、prefs 字典、9 模块详设、时序、ADR | 要改代码 / 交接 |
| [`docs/SECURITY_REVIEW_AppTrigger_v1.0.md`](docs/SECURITY_REVIEW_AppTrigger_v1.0.md) | 安全评审 + release 签名修复记录 | 发布前必读 |
| [`DESIGN.md`](DESIGN.md) | 早期设计说明（中文，需求→功能→代码映射） | 看历史决策 |
| [`DEVELOPMENT_LOG.md`](DEVELOPMENT_LOG.md) | 逐版本开发日志：每个版本解决的现场问题 + 实测数据 | 查"为什么这么改" |

## 版本链（近 10 版）

| 版本 | code | 主题 |
|---|---|---|
| v70.24-lite | 94 | 去重、日志节流、轻量化第一轮 |
| v70.25-idlegate | 95 | 无目标时零扫描 |
| v70.26-park | 96 | 删除息屏兜底 tick，改 park |
| v70.27-ipclean | 97 | 磁贴 IPC 去重窗口 150→800 ms，补绘改条件触发（6.9→1.0~2.5 次/点击） |
| v70.28-nohb | 98 | 删除 60 s 心跳与 4 个计数器 |
| v70.29-lean2 | 99 | 删死代码、a11y 事件热路径去字符串分配 |
| v70.30-idlelabel | 100 | idle 文案秒数跟随配置 |
| v70.31-pickeronly | 101 | 移除手动包名输入，picker 唯一入口 |
| v70.32-a17notile | 102 | A17+ 不再提供"添加磁贴" |
| **v70.34-split** | **104** | START / STOP 各拆两个独立动作（浅深色 / 反色）+ 各自顺序，OFF 的动作不写入 |
| v70.33-addback | 103 | 修复"关得掉、加不回"：`removeTile()` 一律恢复组件 ENABLED |
| v70.35-recover | 105 | 反色永不"恢复为 ON"：restore 模式拒绝 `snap_invert=1`；进程被杀/重启由 `reset()` + tick 看门狗收回 |
| **v70.36-recents** | **106** | 从最近任务返回的 START 延迟 3187→512 ms（概览面焦点观测 + `ENTER by overview-return` 快路径） |
| v70.37-a11ywarn | 107 | a11y 被系统关闭时显示告警横幅 + 日志，不再静默降级；usage-only 路径改事件判定 |
| **v70.39-permblue** | **109** | 权限按钮按授权状态显示：已授权 → **蓝色加粗**（A/B/C 三源分别检查） |
| **v70.40-wifissid** | **110** | WiFi 磁贴副标题显示已连接网络名（SSID）；无定位授权或系统定位关闭时不显示；配置页新增可选的 `D. Location` 项 |

---

<sub>内部工程工具，未上架应用商店。文档与实测数据均来自真机（HMD Skyline / Fusion / Nokia X20 / HYMA A10 / Z1 Pro）。</sub>
