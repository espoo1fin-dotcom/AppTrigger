# AppTrigger 安全评审 v1.0

- 评审对象：`AppTrigger-v70.33-addback.apk`（versionCode 103，md5 `84e5124a89160e08780a24e408e02e86`，70262 B）
- 源码：`C:\Users\android\rea_work\MarcoDroid_self\app\src\main\`（17 个类）
- 评审日期：2026-12-01
- 评审方法：manifest/权限静态核对 + `aapt2 dump badging` + `apksigner verify --print-certs` + 全量源码 grep（网络/反射/进程/文件/无障碍）+ 四机运行时观察

## 0. 结论（TL;DR）

**没有远程攻击面**：APK **未申请 `INTERNET` 权限**，代码里也没有任何 socket/HTTP/WebView 调用，因此不存在"数据外传/远程控制"通道。风险面集中在两类本地场景：

1. **APK 是 debug 构建**（`android:debuggable=true` + 公开的 Android Debug 证书签名）→ 任何拿到 USB 调试的人可以 `run-as` 读私有数据、JDWP 挂调试器；且同名同包可被同证书重签替换。
2. **无障碍服务是全量监听**（无 `packageNames` 过滤、含文本变化事件、可执行手势）→ 能力上限远大于实际用途，属"过度授权"。

其余为低风险工程卫生项。**没有发现后门、硬编码密钥、命令注入、明文传输、动态加载 dex 之类的高危实现**。

## 1. 权限与组件面

| 权限 | 等级 | 用途 | 评价 |
|---|---|---|---|
| `WRITE_SECURE_SETTINGS` | signature\|privileged | 写 `ui_night_mode` / `accessibility_display_inversion_enabled` | **门槛最高的一项，需 adb `pm grant` 或系统签名**。拿到它就等于能改任意系统设置，属必要之恶 |
| `PACKAGE_USAGE_STATS` | 特殊（设置页授权） | 前台应用兜底检测 | 合理 |
| `QUERY_ALL_PACKAGES` | 敏感 | 应用选择器列全部已装应用 | 功能必要；若上架 Google Play 需申报用途 |
| `FOREGROUND_SERVICE` / `RECEIVE_BOOT_COMPLETED` | normal | 常驻 watcher / 开机恢复 | 合理 |
| `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE` | normal | 磁贴 | 合理 |
| `BIND_ACCESSIBILITY_SERVICE`（service 自保护） | signature | 无障碍 | 平台强制，正常 |
| `BIND_QUICK_SETTINGS_TILE`（service 自保护） | signature | 磁贴 | 平台强制，正常 |

组件暴露面：`ConfigActivity`(launcher, 正常)、`WifiPrefsActivity`(exported 无权限，见 S-05)、`WifiTileService`/`TriggerAccessibilityService`(均有 signature 级 `android:permission` 保护，正常)、`BootReceiver`(`BOOT_COMPLETED` 是 protected broadcast，正常)、`ForegroundWatcherService`(exported=false，正常)。**没有 exported 的 Provider，也没有暴露的写操作入口。**

## 2. 发现清单

| ID | 等级 | 问题 | 证据 | 影响 |
|---|---|---|---|---|
| **S-01** | **高（发布前必修）— ✅ 已修（构建链）** | APK 为 debug 构建：`application-debuggable`，签名证书 `C=US, O=Android, CN=Android Debug`（SHA-256 `6c2d23d8…e45c3`，私钥口令公开为 `android`） | `build_apptrigger.sh:20`（`--debug-mode`）、`:32-33`（`~/.android/debug.keystore`、`pass:android`）、`aapt2 dump badging` | ① `adb shell run-as com.example.apptrigger` 可读写私有 prefs；② JDWP 可挂调试器任意改内存/调用方法；③ 任何人可用同一公开证书签"同名同包"APK 并被系统当作合法升级（替换安装） |
| **S-02** | 中高 | 无障碍服务全量监听：`packageNames="@null"`（所有应用）+ `typeViewTextChanged` + `flagRetrieveInteractiveWindows` + `canRetrieveWindowContent` + `canPerformGestures` | `res/xml/accessibility_config.xml:5-13` | 能力上可读任意 App 界面文本（含聊天/验证码/密码框可见文本）并代替用户点击。**代码实际只做三件事**：记 `type/pkg`、点安装器对话框、点 WiFi 确认框的 Allow。能力 ≫ 用途 |
| **S-03** | 中 | 权限缺失时**自动尝试 8 种 `su` 提权写法** | `SettingsController.java:71-96`（`putSecureViaRoot`） | 在装了 Magisk 的设备上会弹 root 授权框，属"意外提权尝试"，也污染日志。参数拼接为固定 key + int，**无命令注入面** |
| S-04 | 中低 | `targetSdk=28`（`build.gradle` 写 31 被脚本覆盖） | `build_apptrigger.sh:20` `--target-sdk-version 28` | P 之后的 hidden-API 限制、后台启动限制、PendingIntent 不可变强制、`exported` 语义收紧等**全部不生效**——这正是它能反射 `StatusBarManager.addTile` 的原因，也是它比其他 app 更容易被诱导的原因 |
| S-05 | 低 | `WifiPrefsActivity` exported 且无权限保护 | `AndroidManifest.xml:38-45` | 任意本机 app 可拉起这个半透明页（跳 WiFi 设置）。可用于界面闪现/诱导点击铺垫，副作用很小 |
| S-06 | 低 | `allowBackup="true"` 且未配置 `fullBackupContent` | `AndroidManifest.xml:20` | prefs（目标包名、开关、WiFi 模式）可被 `adb backup`/云备份带走。无凭证，价值低 |
| S-07 | 低 | 未识别安装器时把窗口树写入 `/sdcard/Android/data/com.example.apptrigger/files/tree.txt` | `AutoClicker.java:878-918` | **仅 installer 窗口**（`isInstaller()` 在 `:283` 提前 return，只有 `packageinstaller`/`packagemanager` 才走到 `dumpTree`），内容为安装对话框文本；`treeDumped` 进程级一次性。app 专属外部目录在 A10+ 其他 app 不可读 |
| S-08 | 低 | 日志打印包名、su 命令行、root 回退输出 | `SettingsController.java:97-99`、`TriggerAccessibilityService` 的 `evt`/`pkg` 行 | 本机 logcat 可读（A15 起第三方 app 间已隔离）；接 USB 调试时可被采集 |
| S-09 | —（正向） | **无 `INTERNET` 权限**，源码零网络 API | `aapt2 dump badging` 无 `uses-permission: android.permission.INTERNET`；grep `http/socket/URLConnection/WebView` 命中 0 | 无外传通道，远程利用不可能 |
| S-10 | —（正向） | `PendingIntent` 已显式 `FLAG_IMMUTABLE`（API≥23 分支） | `ForegroundWatcherService.java:669-671` | 即便 targetSdk 28，也没有可变 PendingIntent 被劫持的经典问题 |

## 3. 威胁模型

- **远程攻击者**：不可达（无网络权限、无导出深链、无 Provider）。
- **同机恶意 app**：可拉起 `WifiPrefsActivity`（S-05）、可在屏幕上伪造带同名 view-id 的安装对话框诱导 AutoClicker 点击（已由"安装器包名白名单 + id 匹配 + 未知分支不点"缓解，见 `AutoClicker.java:62-76, 759-771`）。**无法**直接触发设置写入、无法读本 app 数据。
- **物理接触 / 已授权 USB 调试**：S-01 是主要问题 —— `run-as`、JDWP、替换安装三条路都通。这也是当前唯一的"真·高危"路径。

## 4. 建议（按优先级）

**P0（对外分发前必须做）**
1. 出 release 变体：`--debug-mode` 去掉、用自建 keystore 签名（口令不入库）、`android:debuggable` 显式 `false`。
2. `targetSdk` 提到 33（或 34）。连带项已在别处立项：`foregroundServiceType="specialUse"` + `FOREGROUND_SERVICE_SPECIAL_USE` + `POST_NOTIFICATIONS`（SRS T-01）；提 34 后还要复核反射 `StatusBarManager.addTile` 是否仍可用（hidden API 黑名单）。

**P1（能力收敛，改动小、收益大）**
3. `accessibility_config.xml` 的 `packageNames` 收窄为 `com.android.packageinstaller,com.google.android.packageinstaller,com.android.systemui`（安装器 + WiFi 确认框所在进程）。**这一项就把 S-02 的隐私面从"全机"降到"两个系统进程"**，且不影响现有三条功能路径——需回归：安装器自动点击、WiFi 确认框 Allow、前台应用检测（注意：前台检测依赖 `typeWindowStateChanged` 来自**所有** app，若收窄会失效 → 因此实际做法是**保留全量 `typeWindowStateChanged`，但去掉 `typeViewTextChanged`** 这类高敏事件，或按事件类型分流两个 service）。
4. 去掉 `su` 阶梯，或改成用户显式勾选"允许尝试 root"后才执行（默认关）。当前四台测试设备都已通过 adb 授权，用不到 su。
5. `dumpTree` 改写到 `getFilesDir()`（内部存储）或干脆只打日志不落盘。

**P2（卫生项）**
6. `allowBackup="false"`（或 `fullBackupContent` 排除 prefs）。
7. `WifiPrefsActivity` 加一个 `android:permission` 不可行（系统发 action），可改为：进入后立刻 `finish()` 并只用 `Intent.FLAG_ACTIVITY_NEW_TASK` 跳设置，不做任何可被诱导的操作（当前已接近此行为，确认即可）。
8. 日志：`su` 回退只打 argv[0] 与实际 rc，不打完整命令行；`evt`/`pkg` 行在生产包里降为 `Log.d` 或由 `Prefs` 开关控制。

## 5. 未覆盖 / 待补

- 未做动态污点分析、未做 frida hook 级验证。
- 未审 `SmartDark` 的 `SystemProperties.set` 失败路径在非 root 机上是否会产生崩溃（功能面，非安全面）。
- 未审 4 台设备 ROM 侧的 `WRITE_SECURE_SETTINGS` 是否被额外放宽（属平台差异）。

## 6. S-01 修复记录（2026-12-01）

### 6.1 根因
`build_apptrigger.sh:20` 的 `aapt2 link ... --debug-mode` 会把 `android:debuggable="true"` 直接烧进
binary manifest（源码 manifest 里并没有这一项，所以肉眼查 manifest 查不出来）；`:32-33` 又用
`~/.android/debug.keystore`（口令 `android`，公钥公开）签名。

### 6.2 已做的修改
| 项 | 内容 |
|---|---|
| 新 keystore | `.signing/apptrigger-release.jks`，`alias=apptrigger`，RSA 2048，有效期 10950 天（30 年），DN `CN=AppTrigger, O=rongxun, C=CN` |
| 口令 | `.signing/.kspass`（chmod 600，随机 20 字符）；也可用环境变量 `APPTRIGGER_KS_PASS` 覆盖 |
| 构建脚本 | 第 4 个参数 `debug|release`（默认 debug 保持现有测试流程）：`release` 时**不传 `--debug-mode`**，改用 release keystore 签名 |
| 护栏 | 构建结束自动 `aapt2 dump badging | grep application-debuggable`，命中即打印"do NOT distribute"；并回显证书 DN |

**⚠️ `.signing/` 必须备份到安全位置**：丢失 jks 或口令 ⇒ 已发布的 app 永远无法再升级（只能换包名）。

### 6.3 验证
```
$ ./build_apptrigger.sh 103 v70.33-addback-rel AppTrigger-v70.33-addback-rel.apk release
Signer #1 certificate DN: CN=AppTrigger, O=rongxun, C=CN      ← 不再是 CN=Android Debug
$ aapt2 dump badging ... | grep application-                  ← 无 application-debuggable
```
对照 debug 版：`application-debuggable` 存在、证书 `CN=Android Debug`。

### 6.4 设备侧迁移（一次性，每台约 2 分钟）
签名换了 ⇒ **不能 `install -r`**，实测报
`INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package ... signatures do not match newer version`。

```
adb uninstall com.example.apptrigger                     # 卸载 debug 版（prefs 一并清掉）
adb install AppTrigger-v70.33-addback-rel.apk
adb shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS
# 再手工做三件事：① 设置 > 无障碍 里重新启用 AppTrigger（旧绑定随卸载消失）
#                ② 设置 > 使用情况访问 里重新授权  ③ 配置页重新挑一次目标应用
adb shell cmd statusbar add-tile com.example.apptrigger/.WifiTileService   # 如磁贴不在列表
```
**prefs 无法迁移**：release 版不可 `run-as`，卸载后 `shared_prefs/` 随数据目录删除；目标应用需重新选。
旧值的导出只能在卸载**前**用 `adb shell run-as com.example.apptrigger cat shared_prefs/apptrigger_prefs.xml > prefs.xml` 留档（仅作记录，不能回灌）。

### 6.5 迁移进度

| 设备 | 状态 | 证据 |
|---|---|---|
| **HMD Skyline (A15)** | ✅ **已完成 2026-12-01 18:07** | `versionName=v70.33-addback-rel`；`run-as: package not debuggable`（决定性证据）；`WRITE_SECURE_SETTINGS granted=true`；`GET_USAGE_STATS allow`；a11y 已绑；磁贴回到 `sysui_qs_tiles` 首位；3 个 ServiceRecord；3 次点击 = 3 `onClick`/3 paint（1.0 IPC/点击，`mode=1 direct`），crash 0 |
| Fusion / 1265 / Nokia X20 / YLAE / 2269 | 仍为 debug 版，待迁移 | `migrate_to_release.sh` 一条命令 |

**Skyline 迁移实测记录**
- prefs 归档：`backup/HH0001VAK0440900089-prefs-20261201-175225.xml`（9 个目标包、`enabled=true`、`idle_stop=true/45s`、`wifi_mode=1`）
- 迁移后 prefs 为默认值（`targets=com.unionpay`、`enabled=true`），用 picker 的 **搜索框**（`Search app name or package`，支持按包名搜）按 9 个包名逐个重选，并从 `Current target(s)` 回读校验，逐字一致
- 坑：① 该 ROM 的默认输入法是讯飞，`input text` 会被拼音转成汉字（实测 `unionpay` → `com。吃那我人类的。`），必须临时 `ime set com.android.adbkeyboard/.AdbIME` 走 `ADB_INPUT_TEXT` 广播，事后还原 `com.iflytek.inputmethod/.FlyIME`；② picker 是 bottom-sheet，**向下 swipe 会直接 dismiss**，只能单向上滚；③ 表头 `selected (N)` 是打开时的快照，不会实时更新，不能作为计数依据，只能靠 `Current target(s)`

## 7. v70.40 权限面变化（WiFi 磁贴副标题）

新增权限，均为"为了显示已连接网络名"这一件事，**不扩大任何对外攻击面**（仍然无 `INTERNET`、无 exported Provider、无命令执行）：

| 权限 | 类型 | 授权方式 | 用途 | 风险评估 |
|---|---|---|---|---|
| `ACCESS_NETWORK_STATE` | normal | 装包即授予 | 让 `ConnectivityManager#getNetworkCapabilities()` 可用（SSID 第二条探测） | 低。只能读连接类型/计费属性，读不到内容 |
| `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | dangerous（运行时） | 配置页 §3 `D` 项弹系统对话框；或 `adb pm grant` | A10+ 平台**唯一**允许应用看到 SSID 的门槛 | 中（用户可见的隐私授权）。缓解：① 完全可选 —— 不授权只是"磁贴没有副标题"，其他功能零影响；② 应用只在**画磁贴时**调用 `getConnectionInfo()/getNetworkCapabilities()`，不做任何扫描、不落盘、不联网（无 INTERNET 权限，物理上无法外传）；③ 系统定位开关关闭时名字自动消失，用户可用开关随时"临时关闭该能力" |

关键实测结论（HYMA_A10 / A16，1265）：

```
只有 ACCESS_WIFI_STATE + ACCESS_NETWORK_STATE：
  probe1 -> "<unknown ssid>"（脱敏）；probe2 抛 SecurityException（缺 ACCESS_NETWORK_STATE）
加 ACCESS_NETWORK_STATE 后：
  两条探测都返回脱敏值 -> 无副标题
加 ACCESS_FINE_LOCATION(已授权) 且系统定位 ON：
  ssid: "RX-yanfabu(us)" via getConnectionInfo   ✅
同权限但系统定位 OFF：
  ssid: unavailable (fine-location=true) -> no subtitle   ← 平台仍脱敏
```

因此文档与 UI 都明确写了这条门槛，避免用户以为"功能坏了"。
