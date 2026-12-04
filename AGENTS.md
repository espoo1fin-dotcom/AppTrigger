# AGENTS.md — 接手本仓库的操作契约

> 这份文件面向**下一个接手的人或 AI**。目标：不靠对话上下文，也能把「需求 → 设计 → 代码 → 验收」对上，
> 并知道哪些东西碰了会出事。

## 1. 开工顺序（照这个顺序读，别跳）

| 顺序 | 读什么 | 得到什么 |
|---|---|---|
| 1 | `README.md` | 项目是什么、有哪些模块、怎么构建/安装 |
| 2 | **`docs/TRACEABILITY_AppTrigger_v1.0.md`** | **FR/NFR/L → 类 → `file:line` → 验收命令** 的完整矩阵（由脚本生成，行号是真实的） |
| 3 | `docs/SRS_AppTrigger_v1.0.md` 里你关心的那一条 FR | 需求原文、来源、验收标准、v1.x 修订历史 |
| 4 | `docs/HDD_AppTrigger_v1.0.md` §4.x 同名模块 | 设计细节：状态机、常量、时序、踩坑 |
| 5 | 追溯矩阵给的 `file:line` | 真实代码 |

**冲突时的优先级**：实测日志 > SRS（需求）> HDD（设计）> 代码注释 > README。
文档里所有"实测"结论都带设备序列号与日期，可复现。

## 2. 追溯规则（硬性）

1. 任何代码改动后必须执行：

   ```bash
   python tools/gen_traceability.py          # 重新生成矩阵
   python tools/gen_traceability.py --check   # 只校验锚点（CI 用）
   ```

   锚点是用「文件 + 正则」描述的，**改方法名/删方法会让脚本 exit 1 并列出缺口** —— 这是刻意的：
   文档不许静默漂移。
2. 新增需求要三件事同一个 commit：① SRS 加 `FR-xx`；② `tools/gen_traceability.py` 的 `ITEMS` 加一条
   （id / title / design / anchors / verify）；③ 重跑脚本产出矩阵。
3. ID 全局唯一且跨文档一致：`FR-xx` 功能、`NFR-xx` 非功能、`L-xx` 平台限制、`S-xx` 安全发现、`T-xx` 待办。
4. 在代码注释里引用需求时写 ID（如 `// FR-09: 组件必须回到 ENABLED`），方便反向 grep。

## 3. 代码地图（17 个类，都在 `app/src/main/java/com/example/apptrigger/`）

| 类 | 一句话职责 | 关键常量 / 陷阱 |
|---|---|---|
| `ForegroundWatcherService` | FGS 主循环：门禁判定 → 排下一次 tick | `POLL_ACTIVE_MS=1500`、`POLL_FAST_MS=400`、`POLL_PARKED_MS=0`（=不排定时器） |
| `ForegroundTracker` | 进入/退出状态机，双源融合、去重 | `WATCHDOG_GRACE_MS=3000`、`RECENTS_CLOSE_GUARD_MS=1500` |
| `TriggerAccessibilityService` | a11y 主检测源 | 事件日志"先比后拼"，勿在热路径做字符串拼接 |
| `AutoClicker` | 安装器弹窗自动点击 | `WATCH_MAX_TICKS=150 ≈ 60 s` 硬超时；`treeDumped` 一次性守卫 |
| `SmartDark` | `hwui_force_dark` 写入 / 已 ON 时深链跳转 | 深链 `DevelopmentSettingsDashboardFragment` + `fragment_args_key` |
| `WifiTileService` | QS 磁贴：点击、重绘、增删 | `refresh()` 有 800 ms 去重；`removeTile()` 必须回滚组件到 ENABLED |
| `WifiMode` | 能力学习 → `DIRECT/PANEL/MIXED` | `CAP_UNKNOWN=0` 是"无证据"，不得据此下结论 |
| `WifiViaInternet` | 面板路径（SystemUI Internet 磁贴） | `MAX_TICKS=100`(12 s)、只点一次 toggle |
| `WifiOneTap` | 弹窗路径（点 Allow） | `MAX_TICKS=60`(7.2 s) |
| `SettingsController` | Secure 设置读写 + 快照 | `putSecureViaRoot()` 会自动试 su（见 S-03） |
| `ScreenGate` / `PinGate` / `IdleGate` | 三层门禁 | 不通过即 park，**不排定时器** |
| `Prefs` | prefs 字典 + 静态缓存 | 写盘只在用户操作时 `apply()`（NFR-04） |
| `ConfigActivity` | 配置页 + picker（唯一入口） | 数值文案必须动态生成（FR-14） |
| `MainActivity` / `WifiPrefsActivity` | 入口壳 / WiFi 配置壳 | — |
| `BootReceiver` | `BOOT_COMPLETED` 恢复 | — |

## 4. 构建与部署

```bash
./build_apptrigger.sh <versionCode> <versionName> <out.apk>            # debug
./build_apptrigger.sh <versionCode> <versionName> <out.apk> release    # 发布
./migrate_to_release.sh <serial> <apk> --yes                           # 换签名后迁移（会先归档 prefs）
```

- `release` 依赖 `.signing/apptrigger-release.jks` + `.signing/.kspass`（**不在仓库内，被 .gitignore 排除**）。
- 换签名后**不能 `install -r`**（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），必须 `adb uninstall` 先。
- 装完补授权：`pm grant ... WRITE_SECURE_SETTINGS`、`appops set ... GET_USAGE_STATS allow`、
  无障碍手动开、`cmd statusbar add-tile com.example.apptrigger/.WifiTileService`（sdk < 37）。

## 5. 红线（做了就是 bug / 事故）

| 不要 | 原因 |
|---|---|
| 提交 `.signing/`、`*.apk`、`backup/` | keystore + 口令泄漏 ⇒ 任何人都能签你的包；APK 会让仓库膨胀 |
| 加 `INTERNET` 权限、引 HTTP/WebView | 当前无远程攻击面是核心安全属性（见安全评审） |
| 引入 `AlarmManager` / `WakeLock` | 违反 NFR-05（息屏零唤醒、无唤醒锁） |
| 在 `ConfigActivity` 里写死秒数等数值 | 违反 FR-14，必须走 `Prefs.idleTimeoutSec()` |
| 改掉 `removeTile()` 的"无条件回 ENABLED" | 会复现"关得掉、加不回"（FR-09 / L-01） |
| 用 `settings put secure sysui_qs_tiles` 改列表 | SystemUI 会毫秒级还原，且需 `STATUS_BAR` 权限 |
| 给 a11y 收窄 `packageNames` 了事 | 前台检测依赖**所有 app** 的 `typeWindowStateChanged`，正确的收法是去掉 `typeViewTextChanged` |
| `adb` 命令不带 `-s <serial>` | 构建机上常有多台设备在线，必然报 `more than one device` |
| 把某个相位的动作写死成"两个一起做" | FR-15：START/STOP 各有 `start_dark`/`start_invert`、`stop_dark`/`stop_invert`，为 OFF 的动作**一次写入都不能发**（含 `setUiMode`）；顺序只由该相位的 `*_order` 决定 |
| 在 `SettingsController` 里直接 `putSecureInt` 写 night/invert | 必须走 `writeNight()` / `writeInvert()`，否则丢掉 `setUiMode` 跟随和 `write <key>=<v>` 顺序日志（验收就靠这行日志的先后） |

## 6. 验证方法（别只看"看起来对"）

```bash
PID=$(adb -s $D shell pidof com.example.apptrigger)

# 磁贴：IPC 次数 = paint 数 / 点击数（预算 ≤2，实测 1.0~2.5）
adb -s $D shell logcat -d --pid=$PID | grep -c "refresh tile=ok"
adb -s $D shell logcat -d --pid=$PID | grep -c onClick

# 息屏零唤醒：息屏 60 s 内应为 0 条日志
# 零周期磁盘写：60 s 窗口 /proc/<pid>/io 的 write_bytes 增量 = 0
adb -s $D shell "cat /proc/$PID/io | grep -E 'write_bytes|syscw'"

# 真实状态
adb -s $D shell "cmd wifi status | head -1"
adb -s $D shell "settings get secure sysui_qs_tiles"
```

## 7. 自动化陷阱（都是踩出来的，复制粘贴前先看）

| 现象 | 真因 | 对策 |
|---|---|---|
| `input text unionpay` 变成汉字 | 默认输入法是讯飞，拼音转换 | 临时 `ime set com.android.adbkeyboard/.AdbIME` + `am broadcast -a ADB_INPUT_TEXT --es msg ...`，完事还原 |
| picker 对话框莫名消失 | 它是 bottom-sheet，**向下 swipe = dismiss** | 只向上滚 |
| 展开 QS 后前 1~2 s 的 `input tap` 无效 | 面板还在动画 | `sleep 3` 再点 |
| `ssh host 'bash -s' < script` 整段零输出 | 脚本里的 `adb` 吃掉了剩余 stdin | `ssh host 'cat > /tmp/x.sh && bash /tmp/x.sh ARG < /dev/null'` |
| 锁屏状态点不动 | 安全锁屏挡住 input | `svc power stayon true` + 先解锁；PIN 锁屏必须人工 |
| `logcat -s <tag>` 抓不到 | 部分 ROM 限制 | `logcat -d --pid=<pid>` |

---

_本文件与 `docs/TRACEABILITY_AppTrigger_v1.0.md` 配套：前者讲"规矩"，后者讲"对得上"。_
