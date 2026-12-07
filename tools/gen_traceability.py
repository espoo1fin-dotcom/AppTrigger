#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 docs/TRACEABILITY_AppTrigger_v1.0.md —— 需求(FR/NFR/L) → 设计 → 代码 → 验收 的可追溯矩阵。

设计原则：
  1. 锚点用「正则 + 文件」描述，行号在生成时从源码里查出来，所以**永远不会过期**。
  2. 任何一个锚点匹配不到，脚本 exit 1 并列出缺口 —— 防止代码重构后文档静默漂移。
  3. 反向索引（类 → 它服务了哪些需求）由脚本自动反转，不用手写。

用法：
    python tools/gen_traceability.py            # 生成/覆盖 docs/TRACEABILITY_*.md
    python tools/gen_traceability.py --check    # 只校验锚点，不写文件（CI 用）
"""
import os
import re
import hashlib
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = "app/src/main/java/com/example/apptrigger"
OUT = os.path.join(ROOT, "docs", "TRACEABILITY_AppTrigger_v1.0.md")


def j(f):
    return SRC + "/" + f


# ---------------------------------------------------------------- 需求 → 锚点
# anchor = (相对路径, 正则, 该行说明)
ITEMS = [
    # ============================ FR ============================
    dict(id="FR-01", title="目标应用监控（picker 唯一入口）", layer="fr",
         design="picker 写 `targets` → `Prefs.targets()` 提供缓存 → `onForegroundPackage()` 驱动状态机；"
                "目标为空时 `wanted()` 直接拒绝调度。",
         anchors=[(j("ConfigActivity.java"), r"private void showPackagePicker\(", "唯一目标选择入口（v70.31 移除手动输入框）"),
                  (j("ConfigActivity.java"), r"putString\(Prefs\.KEY_TARGETS", "SAVE SELECTION 写盘"),
                  (j("Prefs.java"), r"public static String targets\(", "读目标列表（带静态缓存 + 变更监听）"),
                  (j("ForegroundWatcherService.java"), r"private static boolean wanted\(", "enabled && targets 非空 才调度"),
                  (j("ForegroundTracker.java"), r"public static synchronized void onForegroundPackage", "进入/退出状态机入口")],
         verify="`adb shell settings get secure sysui_qs_tiles` 无关；改完目标后 `adb shell dumpsys package "
                "com.example.apptrigger | grep -A2 'shared_prefs'` 不适用 —— 用日志 `ForegroundTracker: enter/exit pkg=` 判定。"),

    dict(id="FR-02", title="双源前台检测", layer="fr",
         design="a11y 事件为主（`TYPE_WINDOW_STATE_CHANGED` 等），UsageStats 轮询为备；两源冲突时进入 "
                "`POLL_FAST_MS=400 ms`、最多 `FAST_TICKS_MAX=4` 次的加速采样直到收敛。",
         anchors=[(j("TriggerAccessibilityService.java"), r"public void onAccessibilityEvent", "主检测源（事件驱动）"),
                  (j("ForegroundWatcherService.java"), r"static void pollOnce", "轮询 + 双源融合决策"),
                  (j("ForegroundWatcherService.java"), r"private static String mruPackage", "UsageStats 取最近前台包"),
                  (j("ForegroundWatcherService.java"), r"POLL_FAST_MS", "冲突加速采样周期"),
                  (j("ForegroundWatcherService.java"), r"FAST_TICKS_MAX", "加速采样次数上限"),
                  (j("ForegroundTracker.java"), r"setAccessibilityBound", "a11y 绑定状态（决定是否降级到 usage）")],
         verify="关掉无障碍后仍生效，日志 `src=usage`；打开后 `src=a11y`。"),

    dict(id="FR-03", title="退出策略与恢复顺序", layer="fr",
         design="`exit_mode=fixed|restore`；`restore` 用进入前快照回写。写入顺序自 v70.34 起由各相位自己的 "
                "`start_order` / `stop_order` 决定（`recover_order` 仅作 STOP 的回落值），避免两次写入互相覆盖。",
         anchors=[(j("Prefs.java"), r"public static String exitMode", "读取 fixed / restore"),
                  (j("Prefs.java"), r"invertFirstOnRecover", "recover_order 的解释"),
                  (j("SettingsController.java"), r"public static void snapshot", "进入时抓快照（has_snap/snap_night/snap_invert）"),
                  (j("SettingsController.java"), r"public static void applyTargetState", "进入态写入"),
                  (j("SettingsController.java"), r"public static void applyNormalState", "退出态还原（两种顺序）"),
                  (j("ForegroundTracker.java"), r"tryRestoreOnUnlock", "解锁后补还原（防止锁屏期间丢失）")],
         verify="`adb shell settings get secure ui_night_mode` / `... accessibility_display_inversion_enabled` 前后对照。"),

    dict(id="FR-04", title="安装器自动点击", layer="fr",
         design="仅当顶层包命中 `INSTALLER_HINTS` 或 Activity 属安装会话才 arm；多策略定位（viewId → 文本 → 几何兜底），"
                "单会话 `WATCH_MAX_TICKS=150 × 400 ms ≈ 60 s` 硬超时。",
         anchors=[(j("AutoClicker.java"), r"static boolean isInstaller", "安装器包名/Activity 判定"),
                  (j("AutoClicker.java"), r"static void onEvent", "a11y 事件入口"),
                  (j("AutoClicker.java"), r"static boolean click\(", "单次点击决策"),
                  (j("AutoClicker.java"), r"private static boolean act\(", "真实点击（viewId / 文本 / 面板兜底）"),
                  (j("AutoClicker.java"), r"tapPositiveByGeometry", "几何兜底（未知 ROM）"),
                  (j("AutoClicker.java"), r"WATCH_MAX_TICKS", "60 s 会话硬超时")],
         verify="连续装 3 个 APK，`logcat -d -s AutoClick` 出现 3 次 `clicked ... button1`，无 `cancel`。"),

    dict(id="FR-05", title="SmartDark 一键写入", layer="fr",
         design="有 `WRITE_SECURE_SETTINGS` 时直接 `settings global hwui_force_dark`（对应系统属性 `debug.hwui.force_dark`）；"
                "无权限时降级为跳转。",
         anchors=[(j("SmartDark.java"), r"public static final String PROP", "目标属性名"),
                  (j("SmartDark.java"), r"public static boolean setDirect", "直接写入路径"),
                  (j("SmartDark.java"), r"public static void applyIfEnabled", "开机/进前台时补写"),
                  (j("SettingsController.java"), r"public static boolean canWriteSecure", "权限探测（决定走哪条路）")],
         verify="`adb shell settings get global hwui_force_dark` 由 0 变 1。"),

    dict(id="FR-06", title="SmartDark 已 ON 时跳转到该条目", layer="fr",
         design="已 ON 则**只跳转不代点**：深链 `DevelopmentSettingsDashboardFragment` + "
                "`:settings:fragment_args_key=hwui_force_dark` 让目标行高亮可见。",
         anchors=[(j("SmartDark.java"), r"DevelopmentSettingsDashboardFragment", "深链目标 Fragment"),
                  (j("SmartDark.java"), r"fragment_args_key", "高亮用的 key")],
         verify="ON 状态点击按钮 → 落在 Developer options 且该行高亮；返回键回到本 app。"),

    dict(id="FR-07", title="WiFi 磁贴（QS tile）", layer="fr",
         design="`onClick` 先做乐观重绘再走真实切换；状态与图标来自 `WifiManager` 真实值，广播回写后二次对齐。",
         anchors=[(j("WifiTileService.java"), r"public void onClick", "磁贴点击入口"),
                  (j("WifiTileService.java"), r"public static int toggle\(", "按模式分发（direct / panel）"),
                  (j("WifiTileService.java"), r"public static boolean isOn", "真实状态读取"),
                  (j("WifiTileService.java"), r"public void onStartListening", "面板展开时补绘（条件触发）")],
         verify="单击后 `adb shell cmd wifi status` 的 `current=` 翻转，`content-desc` 同步变化。"),

    dict(id="FR-08", title="WiFi 三模式与能力学习", layer="fr",
         design="每个方向（开/关）独立记 `CAP_OK / CAP_POPUP / CAP_UNKNOWN`，由**真实调用结果**学习；"
                "`effectiveMode` 把能力折叠成 `DIRECT(1) / PANEL(2) / MIXED(3)`。",
         anchors=[(j("WifiMode.java"), r"public static int effectiveMode", "能力 → 实际模式"),
                  (j("WifiMode.java"), r"public static int detectedMode", "由能力标志推断的模式"),
                  (j("WifiMode.java"), r"public static final int CAP_POPUP", "平台弹窗（直切被拒）标志"),
                  (j("WifiMode.java"), r"public static boolean needsPopupWatch", "是否需要盯弹窗点 Allow"),
                  (j("WifiViaInternet.java"), r"public static void arm", "面板路径（Internet 磁贴）"),
                  (j("WifiOneTap.java"), r"public static void arm", "弹窗路径（点 Allow）")],
         verify="`logcat -d --pid=$(pidof com.example.apptrigger) | grep 'onClick.*mode='`；Fusion 应出现 `mode=2`，"
                "Skyline `mode=1`。"),

    dict(id="FR-09", title="磁贴可添加 / 可移除（含降级）", layer="fr",
         design="ON → `addTile()`（反射 `requestAddTileService`）；OFF → `removeTile()` 禁用组件让 SystemUI 丢槽位，"
                "但**无论成败都把组件恢复 ENABLED**（否则 QS 编辑器里隐身，造成“关得掉、加不回”）。",
         anchors=[(j("ConfigActivity.java"), r"Build\.VERSION\.SDK_INT >= 37", "A17+ 不渲染勾选框（L-07）"),
                  (j("WifiTileService.java"), r"public static boolean inQs", "真实列表状态（勾选框唯一数据源）"),
                  (j("WifiTileService.java"), r"public static boolean addTile", "ON 分支"),
                  (j("WifiTileService.java"), r"public static boolean removeTile", "OFF 分支"),
                  (j("WifiTileService.java"), r"private static boolean settledPresent", "回滚后的二次校验"),
                  (j("WifiTileService.java"), r"private static boolean settledGone", "移除后的二次校验")],
         verify="`adb shell settings get secure sysui_qs_tiles` 前后对比 + "
                "`adb shell dumpsys package com.example.apptrigger | grep -A2 enabledComponents` 必须仍含 WifiTileService。"),

    dict(id="FR-10", title="权限引导与自检", layer="fr",
         design="配置页按 A `WRITE_SECURE_SETTINGS` → B 使用情况访问 → C 无障碍 的顺序引导，每项显示实时状态。",
         anchors=[(j("ConfigActivity.java"), r"private void showAdbHint", "adb 授权命令提示"),
                  (j("ConfigActivity.java"), r"private void refreshStatus", "三项授权状态刷新（同时服务 FR-13）")],
         verify="未授权项有明确状态 + 跳转；授权返回后状态自动刷新。"),

    dict(id="FR-11", title="手动测试通道", layer="fr",
         design="无需真实目标 app 即可验证写入链路：`Apply START state` / `Apply STOP state`（按第 2 节配置执行）。",
         anchors=[(j("ConfigActivity.java"), r"Apply START state", "手动执行 START 相位"),
                  (j("ConfigActivity.java"), r"applyNormalState\(ConfigActivity\.this\)", "手动恢复基线")],
         verify="点击后 `settings get secure` 立即变化，再点恢复。"),

    dict(id="FR-12", title="开机自恢复", layer="fr",
         design="`BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` → 重启 watcher、补 SmartDark 待办、恢复磁贴监听。",
         anchors=[(j("BootReceiver.java"), r"public void onReceive", "开机广播入口"),
                  (j("ForegroundWatcherService.java"), r"public static void start\(", "重启常驻服务"),
                  (j("SmartDark.java"), r"public static void armBoot", "开机补 SmartDark（含 1 分钟节流）")],
         verify="重启后不打开 app，直接进目标 app 仍触发切换。"),

    dict(id="FR-13", title="状态与诊断展示", layer="fr",
         design="所有诊断字段实时取真实值（不缓存过期值）：当前 WiFi 模式与能力来源、磁贴是否在列表、最近错误、SmartDark 值。",
         anchors=[(j("ConfigActivity.java"), r"private void refreshStatus", "诊断区刷新"),
                  (j("WifiMode.java"), r"public static String source", "能力来源（direct/panel/observed ON/OFF）"),
                  (j("SettingsController.java"), r"public static String status", "最近一次写入结果"),
                  (j("Prefs.java"), r"KEY_LAST_ERROR", "最近错误落盘")],
         verify="界面字段与 `settings get` / `dumpsys` 逐项对照一致。"),

    dict(id="FR-14", title="数值文案跟随配置", layer="fr",
         design="所有展示秒数的文案都由 `Prefs.idleTimeoutSec()` 生成，保存后同屏刷新；禁止字符串里写死数字。",
         anchors=[(j("ConfigActivity.java"), r"private String idleStopLabel", "复选框文案（动态秒数）"),
                  (j("ConfigActivity.java"), r"private String powerNoteText", "电池说明段（动态秒数）"),
                  (j("ConfigActivity.java"), r"private void refreshIdleTexts", "保存后同屏刷新"),
                  (j("Prefs.java"), r"public static int idleTimeoutSec", "唯一数值来源")],
         verify="改成 45 s → 两处文案都显示 45 s；重进页面仍 45 s。"),

    # ============================ NFR ============================
    dict(id="FR-15", title="START / STOP 动作拆分与各自顺序", layer="fr",
         design="两个相位各两个独立开关 + 一个顺序：`start_dark`/`start_invert`/`start_order` 与 "
                "`stop_dark`/`stop_invert`/`stop_order`。OFF 的动作**完全不写**（也不调 `setUiMode`），"
                "两条写入的先后由该相位自己的 order 决定；都 OFF 时整段空转，START 连 `snapshot()` 都不调。",
         anchors=[(j("Prefs.java"), r"public static boolean startDark", "START 深色开关"),
                  (j("Prefs.java"), r"public static boolean startInvert", "START 反色开关"),
                  (j("Prefs.java"), r"public static boolean startInvertFirst", "START 顺序"),
                  (j("Prefs.java"), r"public static boolean stopDark", "STOP 深色开关"),
                  (j("Prefs.java"), r"public static boolean stopInvert", "STOP 反色开关"),
                  (j("Prefs.java"), r"public static boolean stopInvertFirst", "STOP 顺序（回落旧键）"),
                  (j("SettingsController.java"), r"public static void applyTargetState", "START：按开关 + 顺序写"),
                  (j("SettingsController.java"), r"public static void applyNormalState", "STOP：按开关 + 顺序写"),
                  (j("SettingsController.java"), r"private static boolean writeNight", "深色写入原语（含 setUiMode）"),
                  (j("SettingsController.java"), r"private static boolean writeInvert", "反色写入原语"),
                  (j("ConfigActivity.java"), r"private void refreshPlan", "实时 Effective plan 预览"),
                  (j("ConfigActivity.java"), r"private void showOrderPicker", "顺序选择对话框（按相位）")],
         verify="1265/A16 四组：全开+`invert_first` 日志 `write invert=1` 先于 `write night=1`；关 `start_dark` 后 "
                "`night` 不变；关 `stop_invert` 后 `invert` 不变；两个都关日志 `both actions disabled — nothing written`。"),

    dict(id="FR-16", title="权限按钮按真实授权状态着色", layer="fr",
         design="配置页 §3 的 A/B/C/D 四项在 `onResume` 时按真实授权状态重绘：满足条件 → 蓝色加粗 "
                "`0xFF1E88E5`，否则恢复主题默认色。判定源必须分类型：WRITE_SECURE_SETTINGS 用 "
                "`checkSelfPermission`、Usage access 用 AppOps `android:get_usage_stats`（对该权限 "
                "`checkSelfPermission` 会失真）、a11y 用\"已绑定 或（列表含本应用 + 总开关=1）\"、"
                "Location 用\"已授权 且 系统定位开关=ON\"。",
         anchors=[(j("ConfigActivity.java"), r"private void refreshPermColors", "四项统一重绘入口（onResume）"),
                  (j("ConfigActivity.java"), r"private void setGranted", "蓝色加粗 / 恢复默认"),
                  (j("ConfigActivity.java"), r"private boolean hasSecureSettings", "A：checkSelfPermission"),
                  (j("ConfigActivity.java"), r"private boolean hasUsageAccess", "B：AppOps get_usage_stats"),
                  (j("ConfigActivity.java"), r"private boolean a11yMissing", "C：绑定或列表+总开关"),
                  (j("ConfigActivity.java"), r"private boolean locationSwitchOn", "D：系统定位开关")],
         verify="a11y 关闭时截图 A/B/D 蓝、C 默认色；打开 a11y 后 C 变蓝；关系统定位后 D 回到中间态文案。"),

    dict(id="FR-17", title="WiFi 磁贴副标题显示当前网络名（SSID）", layer="fr",
         design="磁贴 ACTIVE 且 `SupplicantState == COMPLETED` 时 `setSubtitle(ssid)`；取不到真名就不显示"
                "（`setSubtitle(null)`），绝不画 `<unknown ssid>`。两级探测（getConnectionInfo / "
                "NetworkCapabilities#getTransportInfo）后统一清理返回串；去重键 = (开关状态, SSID)，"
                "并同时监听 WIFI_STATE_CHANGED 与 NETWORK_STATE_CHANGED。平台门槛：需 "
                "ACCESS_FINE_LOCATION 已授权 **且** 系统定位开关为 ON，缺一即脱敏。",
         anchors=[(j("WifiName.java"), r"static String connectedSsid", "两级探测入口"),
                  (j("WifiName.java"), r"private static String clean\(String raw\)", "去引号 + 拒占位串"),
                  (j("WifiTileService.java"), r"t\.setSubtitle\(ssid\)", "画副标题（唯一写入点）"),
                  (j("WifiTileService.java"), r"NETWORK_STATE_CHANGED_ACTION", "连上/断开也重画"),
                  (j("ConfigActivity.java"), r"private void askLocationPermission", "D 项引导授权/开关"),
                  (j("ConfigActivity.java"), r"private boolean locationSwitchOn", "门槛之二")],
         verify="1265 连接 RX-yanfabu(us) → `ssid=\"RX-yanfabu(us)\"`；svc wifi disable → INACTIVE/none；"
                "enable 后先 ACTIVE/none 再 1.4 s 出现名字；关系统定位 → 无副标题。"),

    dict(id="NFR-01", title="无目标不扫描", layer="nfr",
         design="`wanted()` 不成立时 `POLL_PARKED_MS=0`（不排定时器），仅保留 300 s 配置兜底。",
         anchors=[(j("ForegroundWatcherService.java"), r"private static boolean wanted\(", "总闸"),
                  (j("ForegroundWatcherService.java"), r"idleNoTarget", "无目标标记")],
         verify="清空目标后 40 s 内轮询日志 0 条。"),

    dict(id="NFR-02", title="息屏 / 锁屏零唤醒", layer="nfr",
         design="门禁不通过即 park（不排任何定时器），只靠 `SCREEN_ON` / `USER_PRESENT` 广播唤醒。",
         anchors=[(j("ForegroundWatcherService.java"), r"POLL_PARKED_MS", "park 语义"),
                  (j("ScreenGate.java"), r"public static boolean allowed", "亮屏判定"),
                  (j("ScreenGate.java"), r"public static String reason", "park 原因（写日志）")],
         verify="息屏 60 s 内日志 0 条；亮屏立刻出现 `poll resumed`。"),

    dict(id="NFR-03", title="交互 IPC 预算 ≤2 次/点击", layer="nfr",
         design="`refresh()` 去重：`on == lastPaintedOn && now - lastPaintAt < 800 ms` 直接返回；"
                "`refreshSoon()` 只保留 700 ms 补偿，删掉了 2500 ms 冗余补绘。",
         anchors=[(j("WifiTileService.java"), r"private void refresh\(\)", "去重后的唯一重绘出口"),
                  (j("WifiTileService.java"), r"lastPaintAt", "去重时间戳"),
                  (j("WifiTileService.java"), r"private void refreshSoon", "短补偿窗口")],
         verify="`logcat -d --pid=<pid> | grep -c 'refresh tile=ok'` 除以点击次数，实测 1.0~2.5。"),

    dict(id="NFR-04", title="零周期磁盘写", layer="nfr",
         design="配置只在用户操作时 `apply()`；无周期落盘路径（心跳已删）。",
         anchors=[(j("Prefs.java"), r"OnSharedPreferenceChangeListener", "变更即失效缓存（读路径不写盘）"),
                  (j("SettingsController.java"), r"KEY_LAST_ERROR", "唯一会写的诊断字段（仅出错时）")],
         verify="60 s 窗口 `/proc/<pid>/io` 的 `write_bytes` 增量 = 0，`syscw` 仅 logcat。"),

    dict(id="NFR-05", title="无 Alarm / 无 WakeLock", layer="nfr",
         design="全包不使用 `AlarmManager` 与 `PowerManager.WakeLock`，调度只在进程内 `ScheduledExecutorService`。",
         anchors=[],
         verify="`grep -rn 'AlarmManager\\|WakeLock' app/src` 无命中；`dumpsys power` 本包 wake lock = 0。"),

    dict(id="NFR-06", title="资源预算", layer="nfr",
         design="CPU ≈0%、PSS ≤30 MB、线程 ≤18（自建仅 1 条）、通知 1 条、唤醒锁 0。",
         anchors=[(j("ForegroundWatcherService.java"), r"newSingleThreadScheduledExecutor|new ScheduledThreadPoolExecutor", "唯一自建线程池"),
                  (j("ForegroundWatcherService.java"), r"private void startAsForeground", "常驻通知")],
         verify="`dumpsys meminfo <pkg> | grep TOTAL PSS`、`top -H -p <pid>`、`dumpsys power | grep -i wakelock`。"),

    dict(id="NFR-07", title="跨版本一致", layer="nfr",
         design="A14/15/16 功能一致；差异只允许出现在平台限制处，且必须有降级路径 + 界面提示。",
         anchors=[(j("WifiMode.java"), r"public static int effectiveMode", "按实测能力选择路径（而非按 SDK 硬编码）"),
                  (j("WifiTileService.java"), r"public void onStartListening", "各版本 SystemUI 生命周期差异的兜底")],
         verify="同脚本在 A14/15/16/17 各跑 3 次点击，均 0 crash。"),

    dict(id="NFR-08", title="健壮性", layer="nfr",
         design="a11y 被杀/重绑自动恢复（`START_STICKY` + 广播重注册）；所有循环有硬上限；主线程单次扫描 <300 ms。",
         anchors=[(j("ForegroundWatcherService.java"), r"START_STICKY", "进程被杀后自恢复"),
                  (j("ForegroundWatcherService.java"), r"private boolean resumeIfTopChanged", "重启后补判定"),
                  (j("ForegroundWatcherService.java"), r"private void scheduleNext", "单定时器（不叠加）")],
         verify="`adb shell am crash com.example.apptrigger` 后 10 s 内服务重现，功能不丢。"),

    dict(id="NFR-09", title="隐私", layer="nfr",
         design="不采集 / 不存储 / 不外传界面内容；a11y 控件树仅当次匹配使用，唯一落盘的 `tree.txt` 进程内一次性。",
         anchors=[(j("AutoClicker.java"), r"if \(treeDumped\) return;", "一次性守卫（进程内只写一次）"),
                  (j("TriggerAccessibilityService.java"), r"boolean samePkg", "事件日志先比后拼，不落文本")],
         verify="`grep -rn 'INTERNET' AndroidManifest.xml` 无命中；`/sdcard/Android/data/.../tree.txt` 只出现一次。"),

    # ============================ 限制 ============================
    dict(id="L-01", title="A13+ 第三方无法移除 QS 磁贴", layer="limit",
         design="OFF 分支实际不可实现：禁用组件后列表不收缩。处理=按真实结果回弹 + 文案引导手动移除；"
                "并且无论如何把组件恢复 ENABLED（v70.33）。",
         anchors=[(j("WifiTileService.java"), r"public static boolean removeTile", "降级实现"),
                  (j("WifiTileService.java"), r"private static boolean settledGone", "复核是否真移除"),
                  (j("WifiTileService.java"), r"public static boolean inQs", "回弹依据")],
         verify="四机实测 `gone=false` 且 `sysui_qs_tiles` 逐字不变。"),

    dict(id="L-02", title="部分 ROM 拒绝第三方直切 WiFi", layer="limit",
         design="`CAP_POPUP` 记录平台弹窗，`effectiveMode` 折叠为 PANEL/MIXED，自动回退 Internet 磁贴路径。",
         anchors=[(j("WifiMode.java"), r"public static final int CAP_POPUP", "能力标志"),
                  (j("WifiMode.java"), r"public static int detectedMode", "折叠规则"),
                  (j("WifiViaInternet.java"), r"public static void arm", "回退实现")],
         verify="Fusion：首次直切被拒 → 自动面板成功 → 界面显示 mode=2。"),

    dict(id="L-03", title="FGS type=0 / targetSdk=28", layer="limit",
         design="`build_apptrigger.sh` 显式传 `--target-sdk-version`；提升到 33/34 需同时声明 `specialUse` "
                "并处理 `POST_NOTIFICATIONS`（见 SRS T-01）。",
         anchors=[("build_apptrigger.sh", r"--target-sdk-version", "构建脚本里的实际 targetSdk")],
         verify="`aapt2 dump badging <apk> | grep targetSdk`。"),

    dict(id="L-04", title="部分 ROM `click-tile` 不触发 onClick", layer="limit",
         design="仅影响自动化测试，不影响真实点击；测试改用 `uiautomator dump` 取 bounds + `input tap`。",
         anchors=[],
         verify="见 HDD §10.4 测试陷阱。"),

    dict(id="L-05", title="部分 ROM `logcat -s <tag>` 抓不到", layer="limit",
         design="排查改用 `logcat -d --pid=<pid>`。",
         anchors=[],
         verify="见 HDD §10.4。"),

    dict(id="L-06", title="第三方安装器界面结构不统一", layer="limit",
         design="多匹配策略：viewId → 文本 → 几何兜底；会话超时即放弃，不无限扫描。",
         anchors=[(j("AutoClicker.java"), r"private static AccessibilityNodeInfo find\(", "按 viewId 查找"),
                  (j("AutoClicker.java"), r"tapPositiveByGeometry", "几何兜底")],
         verify="未知 ROM 上 `installer screen=unknown ids=...` 日志可定位。"),

    dict(id="L-07", title="A17+ 系统自带 WiFi / 蜂窝开关", layer="limit",
         design="`SDK_INT >= 37` 时不渲染磁贴勾选框，改为说明文字；`WifiTileService` 保留供手动添加。",
         anchors=[(j("ConfigActivity.java"), r"Build\.VERSION\.SDK_INT >= 37", "版本门禁")],
         verify="A17 配置页第 7 节只有说明、无勾选框。"),
]


def resolve(path, pattern):
    """返回 (line_no, code_snippet) 或 None。"""
    full = os.path.join(ROOT, path)
    if not os.path.exists(full):
        return None
    rx = re.compile(pattern)
    with open(full, "r", encoding="utf-8", errors="replace") as fh:
        for i, line in enumerate(fh, 1):
            if rx.search(line):
                return i, line.strip()[:110]
    return None


def fingerprint(rows):
    """内容指纹：ID + 路径:行号 + 命中代码。源码一动就变，与 commit 无关，CI 可直接比对。"""
    h = hashlib.sha256()
    for it, anchors in rows:
        h.update(it["id"].encode())
        for path, ln, code, _note in anchors:
            h.update(("%s:%d:%s" % (path, ln, code)).encode("utf-8"))
    return h.hexdigest()[:12]


def build():
    rows = []
    missing = []
    for it in ITEMS:
        anchors = []
        for path, pattern, note in it["anchors"]:
            hit = resolve(path, pattern)
            if hit is None:
                missing.append("%s <- %s :: %s" % (it["id"], path, pattern))
            else:
                anchors.append((path, hit[0], hit[1], note))
        rows.append((it, anchors))

    if missing:
        print("ANCHOR MISSING (%d):" % len(missing))
        for m in missing:
            print("  " + m)
        return missing

    return rows


def render(rows):
    fp = fingerprint(rows)
    total_anchors = sum(len(a) for _, a in rows)
    L = []
    A = L.append
    A("# AppTrigger 追溯矩阵（FR / NFR / L → 设计 → 代码 → 验收）")
    A("")
    A("> 本文件由 `python tools/gen_traceability.py` **从源码生成**，请勿手改。")
    A("> 内容指纹 `%s`（%d 条需求 / %d 个锚点）。指纹 = sha256(ID + 路径:行号 + 命中代码)，"
      "**源码一动就变**，与 commit 无关 —— CI 重生成后比对即可发现漂移。" % (fp, len(rows), total_anchors))
    A("")
    A("## 0. 给接手者（人或 AI）的读法")
    A("")
    A("1. **一条需求算“已实现”的判据**：下面每节都有 ≥1 个代码锚点 **且** 有 1 条可执行验收方式。")
    A("   锚点空着的（NFR-05、L-04、L-05）是“靠约束/方法学成立”，验收里给的是 grep 或测试手法，不是代码。")
    A("2. **要改某条需求**：先在 §1 找到它对应的类，再读 `docs/HDD_AppTrigger_v1.0.md` 里同名小节（§4.x），")
    A("   改完执行 `python tools/gen_traceability.py` —— 如果锚点被重命名/删掉，脚本会 exit 1 并列出缺口。")
    A("3. **要新增需求**：在 `tools/gen_traceability.py` 的 `ITEMS` 里加一条（id / title / design / anchors / verify），")
    A("   同时在 SRS 里加同名 FR，然后重跑脚本 —— 文档与代码不会脱节。")
    A("4. **ID 约定**：`FR-xx` 功能需求、`NFR-xx` 非功能、`L-xx` 平台限制、`S-xx` 安全发现、`T-xx` 待办。")
    A("   同一 ID 在 SRS / HDD / 本文 / 代码注释里指同一件事。")
    A("")

    # ---- 总览
    A("## 1. 总览（需求 → 主责类）")
    A("")
    A("| ID | 需求 | 主责代码 | 锚点数 |")
    A("|---|---|---|---|")
    for it, anchors in rows:
        classes = []
        for path, _ln, _code, _note in anchors:
            name = os.path.basename(path).replace(".java", "").replace(".sh", "")
            if name not in classes:
                classes.append(name)
        A("| **%s** | %s | %s | %d |" % (
            it["id"], it["title"],
            " · ".join("`%s`" % c for c in classes) if classes else "—（约束类）",
            len(anchors)))
    A("")

    for label, key in (("## 2. 功能需求（FR）", "fr"),
                       ("## 3. 非功能需求（NFR）", "nfr"),
                       ("## 4. 平台限制（L）", "limit")):
        A(label)
        A("")
        for it, anchors in rows:
            if it["layer"] != key:
                continue
            A("### %s %s" % (it["id"], it["title"]))
            A("")
            A("**设计**：%s" % it["design"])
            A("")
            if anchors:
                A("| 位置 | 代码 | 作用 |")
                A("|---|---|---|")
                for path, ln, code, note in anchors:
                    A("| `%s:%d` | `%s` | %s |" % (path, ln, code.replace("|", "\\|"), note))
            else:
                A("_无代码锚点_ —— 该条靠约束或测试方法学成立。")
            A("")
            A("**验收**：%s" % it["verify"])
            A("")

    # ---- 反向索引
    A("## 5. 反向索引（类 → 它服务了哪些需求）")
    A("")
    A("| 文件 | 需求的 ID |")
    A("|---|---|")
    rev = {}
    for it, anchors in rows:
        for path, _ln, _code, _note in anchors:
            rev.setdefault(path, [])
            if it["id"] not in rev[path]:
                rev[path].append(it["id"])
    for path in sorted(rev):
        ids = sorted(rev[path], key=lambda s: (s.split("-")[0], int(s.split("-")[1])))
        A("| `%s` | %s |" % (path, ", ".join(ids)))
    A("")

    # ---- prefs 字典
    A("## 6. 配置项 → 需求")
    A("")
    A("| prefs key | 类型 / 默认 | 服务的需求 |")
    A("|---|---|---|")
    prefs_map = [
        ("targets", "String，`com.unionpay`", "FR-01"),
        ("enabled", "bool，true", "FR-01 / NFR-01"),
        ("exit_mode", "`fixed` / `restore`", "FR-03"),
        ("recover_order", "`invert_first` / `night_first`（旧键，作 STOP 回落）", "FR-03 / FR-15"),
        ("start_dark / start_invert", "bool，true / true", "FR-15"),
        ("start_order", "`night_first`（默认）/ `invert_first`", "FR-15"),
        ("stop_dark / stop_invert", "bool，true / true", "FR-15"),
        ("stop_order", "`invert_first`（默认）/ `night_first`", "FR-15"),
        ("has_snap / snap_night / snap_invert", "bool / int / int", "FR-03"),
        ("idle_stop", "bool，false", "NFR-01"),
        ("idle_timeout_sec", "int 10..120，10", "FR-14 / NFR-01"),
        ("auto_install", "bool", "FR-04"),
        ("smart_dark", "bool", "FR-05"),
        ("smart_dark_auto", "bool", "FR-12"),
        ("wifi_mode", "int 1/2/3，默认 2", "FR-08"),
        ("wifi_cap_on / wifi_cap_off / wifi_cap_src", "int 0/1/2 + String", "FR-08 / FR-13"),
        ("last_error", "String", "FR-10 / FR-13"),
    ]
    for k, t, ids in prefs_map:
        A("| `%s` | %s | %s |" % (k, t, ids))
    A("")
    A("> 权威定义见 `app/src/main/java/com/example/apptrigger/Prefs.java:10-27` 与 `WifiMode.java:67-70`。")
    A("")
    A("## 7. 覆盖自检")
    A("")
    frs = [it for it, _ in rows if it["layer"] == "fr"]
    missing_zero = [it["id"] for it, a in rows if it["layer"] == "fr" and not a]
    A("- FR 条目：**%d**（FR-01 ~ FR-%02d），全部有 ≥1 代码锚点：%s" % (
        len(frs), len(frs), "✅" if not missing_zero else "❌ " + ", ".join(missing_zero)))
    A("- NFR：%d 条；其中 %d 条无代码锚点（约束类，验收为 grep/测量）。" % (
        len([1 for it, _ in rows if it["layer"] == "nfr"]),
        len([1 for it, a in rows if it["layer"] == "nfr" and not a])))
    A("- L：%d 条；其中 %d 条无代码锚点（测试方法学）。" % (
        len([1 for it, _ in rows if it["layer"] == "limit"]),
        len([1 for it, a in rows if it["layer"] == "limit" and not a])))
    A("- 锚点总数：**%d**，全部指向真实存在且可正则命中的行。" % total_anchors)
    A("- 内容指纹：`%s`（CI 以 `--check` + 重生成比对作为门禁）。" % fp)
    A("")
    A("## 8. 维护规则")
    A("")
    A("- 改代码后必须重跑脚本；**锚点失配 = 构建不完整**，不允许提交。")
    A("- 新增需求：SRS 加 FR → 脚本 `ITEMS` 加一条 → 重跑 → 提交（三件事同一 commit）。")
    A("- 文档版本随 SRS/HDD 一同升；本文件不单独维护版本号，以生成基准 commit 为准。")
    A("")
    return "\n".join(L) + "\n"


def main():
    check_only = "--check" in sys.argv
    rows = build()
    if rows and isinstance(rows, list) and rows and isinstance(rows[0], str):
        return 1  # missing
    text = render(rows)
    if check_only:
        print("anchors OK (%d items)" % len(rows))
        return 0
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)
    print("wrote %s (%d items, %d chars)" % (
        os.path.relpath(OUT, ROOT), len(rows), len(text)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
