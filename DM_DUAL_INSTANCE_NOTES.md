# Device Manager — two simultaneous instances in split screen

Device: `LBTSUKJRTSM749C6` (Android 16 / SDK 36). Saved 2026-11-27. Reference only — no code change to AppTrigger.

## 1. Symptom
Two `com.mks.devmanager` windows visible at once (top and bottom half of split screen), with clone app / work profile NOT enabled.

## 2. Ground truth (verified via adb)
| Check | Result | Meaning |
|---|---|---|
| `pm list users` | only `UserInfo{0:Owner}` | no work profile / clone |
| `ps -A` | one process `u0_a124 / PID 26978` | one UID/PID, not two apps |
| Task #103 | `[0,0][1080,1205]`, `rootTaskId=2`, `mode=multi-window`, `visible=true`, `sz=1` | top half |
| Task #83 | `[0,1231][1080,2436]`, `rootTaskId=2`, same flags | bottom half |
| `topResumedActivity` | t103 / t83, both `/.activities.MainmksActivity` | same component twice |
| `cmd package dump` | `launchMode=2` on DM activities | singleTask |
| manifest (`aapt dump xmltree`) | `SplashmksActivity` exported=true, launchMode=0x2, MAIN/LAUNCHER; `MainmksActivity` launchMode=0x2; `resizeableActivity=0xffffffff`; `targetSdk=36`; supportsScreens includes resizeable | split eligible |

## 3. Root cause
Three conditions must hold simultaneously:
1. **SystemUI split action** — logcat `11-27 11:35:35.823  ActivityTaskManager: START u0 {flg=0x10100000 xflg=0x4 cmp=...SplashmksActivity} with LAUNCH_SINGLE_TASK from uid 0 (realCallingUid=10173)`. `realCallingUid=10173` = SystemUI. `flg=0x10100000` = FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED → component launched into the *other* split root task. Original observation had the same pattern: `10:47:47` launcher uid 10171 → t99; `10:47:56` SystemUI uid 10173 → t94.
2. **`launchMode=2` (`singleTask`)** — singleTask constrains "one instance *per task*", not "one instance per process". Two split halves are two independent root tasks, so each can hold one TaskRecord of the same component, sharing one process.
3. **`resizeableActivity=true`** — App may enter multi-window.

Because AMS could not find / reused an existing task with matching affinity in the target root task, it created or reused a second TaskRecord. That is why task numbers changed from t94/t99 (original) to t83/t103 (after the cleanup incident below) — force-stop killed the old process but left historical task #83 reusable.

## 4. Manual reproduction (verified)
1. Open Device Manager.
2. Recents -> DM card icon -> **Split screen**; DM occupies the top half.
3. In the empty bottom half, open Device Manager again **from the launcher / taskbar icon** — do NOT pick DM from the split-candidate list.
4. Result: two DM windows, one process.

Do NOT use `am start --windowingMode 3/4` to force this. That moves tasks out of the split container and leaves SystemUI believing DM cannot split (see §6).

## 5. Can other apps do it?
Only if the target Activity is `singleTask` (2) or `singleInstance` (3) **and** resizeable **and** launched by the SystemUI split action. Static launchMode inventory on this device (`cmd package dump`):

| App | launchMode | Value | Two-pane possible? |
|---|---|---|---|
| `com.mks.devmanager` | `singleTask` | 2 | YES — verified |
| `com.tiktok.lite.go` | `singleTop` | 1 | NO — reuses task |
| `com.example.apptrigger` | `standard` | 0 | NO — measured `sz=2`, two activities in one task |
| `com.android.settings` | `standard` | 0 | NO |
| `com.android.launcher3` | `LAUNCH_MULTIPLE` | 0 | NO |

`launchMode` integer values (from `ActivityInfo`): 0=standard/LAUNCH_MULTIPLE, 1=singleTop, 2=singleTask, 3=singleInstance. The `2` comes from manifest `android:launchMode="singleTask"`, encoded by aapt into the binary manifest as `0x2`, read by PackageParser into `ActivityInfo.launchMode`, displayed as decimal by `cmd package dump`. It is a necessary condition but not sufficient — the SystemUI split action is what actually creates the second task.

Note: many apps have multiple *historical* tasks in `dumpsys activity recents`; that is NOT the same as two simultaneously visible windows. Only DM had two `visible=true` windows.

## 6. Incident record (do not repeat)
While probing whether a third-party app could reproduce this, `am start --windowingMode 4 -n com.example.apptrigger/.ConfigActivity` and `am start --windowingMode 3/4 --activity-multiple-task -n com.mks.devmanager/.activities.SplashmksActivity` moved DM tasks #94/#99 out of the split root task. `cmd activity stack move-task 94 3 true` then failed with `No rootTask for rootTaskId=3/4`. Symptom: DM could no longer be selected as the second split app ("other app ok, can't select DM"). DM itself was fine — manifest confirmed resizeable. Fix: `am force-stop com.mks.devmanager` + `am force-stop com.example.apptrigger`, clean relaunch `am start -n com.mks.devmanager/.activities.SplashmksActivity` (fresh task #103), `cmd activity task resizeable 103 1`; then the user restored split via Recents -> DM icon -> Split screen. Verified "Split screen" menu and DM candidate reappeared, and two-pane state was re-established by the SystemUI action.

## 7. Impact on AppTrigger
Both panes report the same package `com.mks.devmanager`. `TriggerAccessibilityService.activeWindowPackage()` returns only the package name, so focus switching between the two panes produces no package change -> `ForegroundTracker` sees no ENTER/EXIT -> dark mode / inversion do not toggle on focus change. Supporting this requires foreground identity to become package + active window id / taskId / bounds. Code not changed.
