# AppTrigger — self-built MacroDroid-like APK

Built on 10.83.3.99 (`SuperMan`, Ubuntu 24.04), project at `/data/08_AI/MarcoDroid_self`.
Replicates the MacroDroid function: **when a specific app enters/leaves the foreground,
automatically change system settings**. Default behaviour (matches the request):

| Event | Dark mode (`ui_night_mode`) | Reverse color (`accessibility_display_inversion_enabled`) |
|---|---|---|
| Target app starts (foreground) | OFF (1) | ON (1) |
| Target app stops (background) | ON (2) | OFF (0) |

A checkbox in the app switches "exit" from fixed values to *restore the original values
captured before entry* (recommended for daily use).

## REA evidence (why these exact keys)

From static analysis of MacroDroid 6.1.5 (`com.arlosoft.macrodroid`, v6.1.5):

| MacroDroid class | Finding |
|---|---|
| `InvertColoursAction.invokeAction()` | `Settings.Secure.putInt(cr, "accessibility_display_inversion_enabled", 1/0)` |
| `DarkThemeAction.invokeAction()` | `Settings.Secure.putInt(cr, "ui_night_mode", 1=off / 2=on)` wrapped with `UiModeManager.enableCarMode(0)/disableCarMode(0)` to force refresh |
| `MacroDroidAccessibilityServiceJellyBean.onAccessibilityEvent()` | detects foreground app via `TYPE_WINDOW_STATE_CHANGED` |
| `RunningApplicationServiceV22` + `byd.doInBackground()` | fallback: polls `UsageStatsManager` every 1.5 s |
| `ApplicationLaunchedTrigger` | `m_launched` flag + `requiresAccessibility()` / `requiresUsageAccess()` |

This APK mirrors all of the above: Accessibility path (primary, event-driven) +
UsageStats polling path (fallback, 1.5 s), both feeding a de-duplicating tracker.

### "No longer on top" == EXIT (REA-confirmed, v2)
REA of `byd.doInBackground()` shows MacroDroid keeps `str2` = previous top package and
`str` = current top package (max `lastTimeUsed`); on **any** change `str != str2` it
fires "closed" for the old package (`str3 = r0() ? str : str2`). It defaults `str` to
`"com.google.android.launcher"` when no app is foregrounded. So home, recents/overview,
or another app coming forward are all treated as "app closed".

v2 implements this explicitly:
- `ForegroundTracker.onTargetNotOnTop()` — any launcher/SystemUI/overview surface from
  the accessibility event forces the EXIT transition.
- Accessibility and UsageStats paths are **mutually exclusive** (accessibility wins when
  bound), matching MacroDroid's `settings.c.z()` switch and preventing a re-ENTER race
  while the target is only visible as a recents card (`lastTimeUsed` still points at it).

### Multi-package support
The target field accepts **comma-separated packages** (end users pick their own apps).
`ForegroundTracker.isTarget()` exact-matches each trimmed entry. Verified on-device with
the target in the *second* list position.

**Package picker (v3):** the "Pick installed app(s)… (single or multi)" button opens a
scrollable, alphabetically sorted multi-select dialog of **launchable apps only**
(48 on the test DUT, down from 296 installed packages), showing `AppLabel [packageName]`.
Service-only / library / resource / stub packages are excluded via
`PackageManager.getLaunchIntentForPackage()` + `resolveActivity()`. Current targets are
pre-checked; Save writes the checked packages as the comma-separated target list.

### State-based detection (v8 — "on top = START, not on top = STOP")
The tracker is now **state-based, not event-edge-based**: no package-name de-dup.
`ForegroundTracker.reconcile(pkg)` compares "is this package a target?" with the
current `inTarget` state and only writes Secure settings when the desired state
differs. This is what makes returning from recents / regaining split-screen focus
re-apply START even when the SAME package reappears after an EXIT.

Detection sources, in priority order (all feed `reconcile`):
1. **Active accessibility window** (`AccessibilityService.getWindows()` →
   `isActive()` root package) — the ground truth for "who has focus NOW". Required
   because split-screen focus changes emit **no** window-state event and **no**
   UsageStats event (verified on the DUT). Authoritative: when available, the
   UsageStats fallback is skipped so stale BG events cannot override it.
2. **UsageStats `queryEvents()` FG/BG events** — fallback when no active window.
   A BG (`ACTIVITY_PAUSED`/`ACTIVITY_STOPPED`) event only tells us what LEFT the
   top, so `topExcept()` derives the revealed app from `lastTimeUsed` excluding
   that package (covers both recents-card return and HOME-from-target).
3. **Accessibility `TYPE_WINDOW_STATE_CHANGED`** — fast path for overview/home
   EXIT. A 1.5 s recents-close guard prevents a stale overview event from undoing
   a fresh START.

Accessibility config now uses `flagRetrieveInteractiveWindows` +
`canRetrieveWindowContent=true` so window roots are retrievable (verified bound,
`capabilities=1`).

## v29 → v30 — UsageStats top detection, and the BG-starvation bug (2026-11-27)

**v28** switched the top-app decision to MacroDroid parity: `getLastTimeUsed()`
maximum only (no accessibility event package), because REA showed MacroDroid's
`RunningApplicationServiceV22` → `byd.doInBackground()` never trusts event
packages — that is why edoor's residual recents card does not false-trigger it.
The accessibility active window is kept ONLY for split-screen focus.

**v29 — blindness probe + fallback.** Added a one-shot probe log and an
`ACTIVITY_RESUMED` event fallback so an empty bucket query can never silently
disable detection. Measured on the DUT (HYMA A10 / Android 16):
`usage probe: 60s-window=66 buckets, 25h-window=136 buckets` — the 60 s window
works there, so **the empty-bucket theory was wrong** (kept the wider query
anyway; harmless).

**v30 — the real root cause: a single BG event starved the whole detector.**
`freshTargetBg()` re-read the SAME `ACTIVITY_PAUSED/STOPPED` event on every
1.5 s tick (it stays inside the 20 s query window), and `pollOnce()` `return`ed
right after handling it. Because `onTargetGone()`'s `!inTarget` branch never
advanced `markTransition()`, the watermark never moved — so for up to 20 s
after ANY target BG event **the decision path was never reached**. A close →
re-open cycle is ~7 s, i.e. entirely inside the blind window: "detects nothing
at all", exactly the reported symptom.

Fix: a consumed-event watermark (`lastBgConsumedMs`), `max()`-ed into the
`freshTargetBg()` threshold, plus `markTransition()` in the `!inTarget` branch.
One BG event is now consumed exactly once.

DUT `LBTSUKJRTSM749C6` results (edoor 5.1.1, adb-driven, no manual touch):

| Scenario | Runs | Inversion ON when app on top | After close | Re-light |
|---|---|---|---|---|
| start → `am force-stop` | 6/6 | 1 | 0 | none |
| start → HOME (kept in recents) | 3/3 | 1 | 0 (+2/+5/+8 s) | none |
| start → lock → unlock → close | 1/1 | 1 (restored on unlock) | 0 (+2/+6 s) | none |

Logs show one `reconcile … want=true` (ENTER) and one `EXIT` per cycle, no
repeat `top -> target` afterwards. APK: `AppTrigger-v30-bgconsume.apk`
(md5 `a55069351f8d6d203f7eff5888988589`, 85,641 B).

### v31 — per-PACKAGE background test (the "random detection" fix)

Manual use exposed what adb `am start`/`am force-stop` never did: **devmanager
relaunches through a splash activity**, so `usagestats` shows

```
16:46:18 PAUSED+STOPPED MainmksActivity     (old activity)
16:46:20 RESUMED SplashmksActivity          (same package, still on top)
16:46:22 PAUSED Splash -> RESUMED Main
16:46:23 STOPPED SplashmksActivity
```

Any `PAUSED/STOPPED` for a *target package* was treated as "left the top" →
EXIT, then ENTER was deferred by the post-exit guard for 2-4 ticks. Result:
inversion toggled on its own every time the app came back → "detect app
start/stop randomly".

Fixes:

1. `freshTargetBg()` groups events **per package** and only reports an exit when
   the package's *latest* lifecycle event is a background one (`bgTs > fgTs`).
2. `reconcile(c, pkg, strongEvidence)`: when UsageStats top **and** the focused
   visible accessibility window both name the target, ENTER bypasses the
   post-exit guard (two agreeing live sources are not a stale animation). A
   quick HOME → re-open used to log `ENTER deferred` 3-4 times in a row.
3. The guard clock now starts at the **event timestamp**, not at poll time, so a
   genuine re-open RESUMED inside the 1.5 s detection gap is not mis-ranked.
4. `pollOnce()` samples both sources first, logs `top -> … STRONG` when they
   agree, and logs `BG ignored (target still on top)` for intra-app churn.

### v32 — no flash on open

When UsageStats already named the target but the focused window was still
launcher (launch race), ENTER fired and EXIT followed 1.5 s later: the visible
"ON → OFF → ON" flash. Now such an ENTER is **held for at most 2 ticks** while
the contradiction lasts, then accepted anyway (so a broken accessibility window
can never block detection permanently).

DUT `LBTSUKJRTSM749C6`, 1 Hz timeline sampling (`tl.sh`), v32:

| Scenario | Timeline (1 sample / s) | Verdict |
|---|---|---|
| devmanager open ×3 | `0 1 1 1 1 1 1 1` | ON within 1 s, stable |
| devmanager → HOME ×3 | `1 0 0 0 0 0` | OFF within 1 s, no re-light |
| edoor open ×2 | `0 1 1 1 1 1` | ON within 1 s |
| edoor force-stop ×2 | `1 0 0 0 0 0` | OFF within 1 s, no re-light |

Logs: exactly one `STRONG` ENTER and one `EXIT` per cycle, plus
`BG ignored (target still on top)` on the splash transitions. 10/10 cycles.
APK: `AppTrigger-v32-noflicker.apk` (md5 `9fc957b8a6cafc684a1926ac2124dbd9`,
87,465 B).

## v33/v34/v35 — "detects nothing at all" on HMD (user build) + latency

Two independent bugs made the HMD Skyline (`HH0001VAK0440900089`, **user build**,
Android 15) detect absolutely nothing while every permission looked granted:

1. **`checkSelfPermission(PACKAGE_USAGE_STATS)` is a lie on a user build.**
   The permission is `signature|privileged`, so it is never "granted" to a normal
   app even when the user allowed *Usage access* (that is an AppOps:
   `android:get_usage_stats = allow`). `pollOnce()` returned at that gate on
   EVERY tick → zero detection, zero logs. v33 checks the AppOps instead and
   never hard-stops there (queries are wrapped in try/catch).
2. **`idle_stop=true` froze detection forever.** The idle gate starts its clock
   on the first tick; on this build no `TYPE_TOUCH_INTERACTION_*` /
   `TYPE_VIEW_*` event is ever delivered, so nothing could refresh the timer:
   `IdleGate: no touch for 10s: detection PAUSED` and it never resumed
   (verified in logcat). v33 fails open until a real interaction is seen and
   counts any accessibility event as activity; v35 never freezes while a target
   owns the screen and resumes on an MRU change (4 s probe).

Latency (v32 held an ENTER for up to 2 ticks = ~3 s to kill the launch flash):

| item | v32 | v35 |
|---|---|---|
| base poll | 1500 ms | **1000 ms** |
| launch/close race poll | 1500 ms | **300 ms** (while the two sources disagree) |
| anti-flash hold | 2 ticks (~3 s) | **1 fast tick (~0.3 s)** |
| close (EXIT) | instant via overview event | unchanged, instant |

v35 also adds a 10 s `hb delay=… inTarget=… gate=… idleStop=…` heartbeat, which
is what exposed `gate=PAUSED - screen off` during testing.

Verified on HMD (unlocked, v33): `active window -> com.qinlin.edoor` →
`top -> com.qinlin.edoor (STRONG)` → `reconcile want=true`, then one `EXIT`
~1 s after force-stop, no re-light. DUT re-verification is pending (device was
offline). APKs: `AppTrigger-v33-idlegate.apk` (md5 `cb3aae42…`),
`AppTrigger-v34-fast.apk` (md5 `ea0cf3d8…`), `AppTrigger-v35-hb.apk`
(md5 `c4a995f0138f4aa234409a1a7daf08c9`).

## v36/v37 — idle-stop retired + flash-free launch (HMD verified)

v35 was still not enough: even with the MRU backstop, `idle_stop=true` produced
whole rounds with zero detection (a paused tick cannot see a close, and on this
device no touch event can ever un-pause it). **v37 retires the idle gate**: the
screen-off gate already stops all polling, and correctness beats that battery
margin. `Prefs.idleStop` is still read, but `IdleGate.stopNow()` always returns
false (logs `idle-stop RETIRED` once).

v36 fixes the last visible glitch: a launch emits `launcher3`
WINDOW_STATE_CHANGED *after* the app resumed, so `EXIT (overview/home)` fired
~0.8 s after `ENTER` (on → off → on). The recents-close guard now also accepts a
target RESUMED event around the ENTER as proof the app is opening; the 1 s poll
still applies the real state, so a genuine instant close is delayed one tick at
most, never stuck.

HMD (`HH0001VAK0440900089`, user build, unlocked, `idle_stop=true` as the user
set it), 200 ms sampling, v37:

| round | open (10 samples x 200 ms from launch) | close |
|---|---|---|
| 1 | `0 0 0 0 1 1 …` | `1 1 0 0 …` |
| 2 | `0 0 0 0 0 0 0 1 1 …` | `1 1 0 0 …` |
| 3 | `0 0 0 0 1 1 …` | `1 0 0 …` |
| 4 | `0 0 0 0 1 1 …` | `0 0 0 …` |
| 5 | `0 0 0 0 0 1 1 …` | `1 0 0 …` |

ENTER 0.6–1.4 s (includes edoor cold start), EXIT 0.2–0.6 s, **no ON→OFF→ON and
no re-light**. With the accessibility service bound the ENTER also uses the
`STRONG` (usage + focused visible window) path.

APKs: `AppTrigger-v36-flashfix.apk` (md5 `6e6be13845be8db0986bc55c7932ed82`),
`AppTrigger-v37-idleoff.apk` (md5 `9f06689a3886102f5e8beb415eeeddf7`).

## v38 — "desktop stays inverted" (HMD loop) + poll cadence back to v32

**Symptom (HMD, `HH0001VAK0440900089`)**: sitting on the launcher, colour
inversion stayed ON, and the watcher was pinned at the 300 ms fast poll.

**Root cause**: on that device the launcher never bumps `lastTimeUsed`, so
`queryUsageStats` kept reporting the last real app (`com.unionpay`) as the MRU
forever, while the focused accessibility window correctly said
`com.android.launcher3`. The old decision order trusted UsageStats first, and the
anti-flash rule said "after one hold tick, accept anyway":

```
ENTER held #1: active=launcher3 contradicts usage=unionpay
ENTER accepted after hold: active=launcher3      <- trusted the stale statistic
reconcile com.unionpay want=true                 <- inversion ON on the desktop
EXIT (overview/home surface: launcher3)          <- 300 ms later, off
... repeated forever, delay never left POLL_FAST_MS
```

**Fix (v38)**

| # | Change |
|---|---|
| 1 | The **focused window wins**: if it is a launcher/recents/search surface the decision is that surface, UsageStats cannot override it |
| 2 | `ENTER denied` replaces `ENTER accepted after hold` — a target window that no second source corroborates is refused, so the two sources can never ping-pong |
| 3 | One exception kept for launch lag: a genuine target `RESUMED` within 2.5 s still ENTERs even if the window has not taken focus yet (a stale MRU produces no such event) |
| 4 | Poll cadence back to **v32's 1500 ms base**; the fast burst is bounded to **4 × 400 ms** and stops as soon as the surface is a definitive launcher/recents one |

**CPU (DUT `LBTSUKJRTSM749C6`, launcher steady state, `/proc/<pid>/stat` jiffies over 60 s)**

| Build | Base poll | Measured CPU |
|---|---|---|
| v37 | 1000 ms | 1.6 % of one core |
| v38 | 1500 ms | **1.1 % of one core** |

v32 was also 1500 ms, so v38 costs the same as v32 per tick and in cadence.
The "v32 feels slow" problem was the 2 × 1500 ms anti-flash hold, which v38 keeps
at one 400 ms tick — responsiveness no longer requires a faster poll.

**Verified**

| Device | Scenario | Result |
|---|---|---|
| DUT (userdebug, A16) | edoor open/close ×5, devmanager open/home ×4, lock→unlock→close | ENTER 0.4–0.8 s, EXIT 0.2–0.4 s, 0 `held`, 0 `denied`, no re-light |
| HMD (user, A15) | 40 s desktop soak | `0 0 0 0 0 0 0 0 0 0`, `hb delay=1500` (was stuck at 300) |
| HMD | edoor open/close ×3 + back to desktop 20 s | ENTER ≈0.8 s, EXIT ≈0.4 s, desktop stays `0` |

APK: `AppTrigger-v38-desktopfix.apk` (89,957 B, md5 `5d344161919474a4c0b845841e222116`).

## Build info

- APK: `app-debug.apk` (65 KB), SHA-256 `bcf85ab63e678d23d16886aaffbed2c282b2bc7ada61d9347f8c36582d8e6cb2`
  (v8 — state-based reconcile, active-window focus detection, recents-return fix, launcher-UI picker)
- Previous v3 SHA-256: `fb6d5e0cd1bfb012065d22cf04ae0be12d5d8853519eee19c9e6e8944e2d98f5`
- Package: `com.example.apptrigger`, version 1.0
- minSdk 29 (Android 10) / targetSdk 31 (Android 12) / compileSdk 33
- Built with Gradle 7.6 + AGP 7.4.2 + JDK 17, Android SDK under `/data/08_AI/MarcoDroid_self/sdk`
- Toolchain source: local.properties `sdk.dir=/data/08_AI/MarcoDroid_self/sdk`

Rebuild:
```sh
cd /data/08_AI/MarcoDroid_self
export ANDROID_HOME=$PWD/sdk ANDROID_SDK_ROOT=$PWD/sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
./gradle/gradle-7.6/bin/gradle :app:assembleDebug --no-daemon
```

## Install & grant permissions

1. `adb install -r app-debug.apk`
2. `adb shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS`
   - **This is the critical one.** `WRITE_SECURE_SETTINGS` is signature|privileged;
     a normal install cannot grant it. Works on userdebug/engineering/rooted builds.
   - For production: sign with the platform key and install as a priv-app in
     `/system/priv-app/AppTrigger/` so the permission is granted automatically.
   - Without it, you can also grant via root shell:
     `adb root && adb shell settings put secure ui_night_mode 2` (manual only).
3. Open the app → tap **"Pick installed app(s)…"** → tick one or more apps → Save
   (only apps with a launcher UI are listed; manual comma-separated entry still works).
4. Enable **Usage access** for the app (fallback detector) and **Accessibility** service
   (primary detector) — both via buttons in the app.
5. Start the watcher service (foreground notification keeps it alive).

## Why MacroDroid looks like it does not need WRITE_SECURE_SETTINGS

It does need it. REA/JADX on `com.arlosoft.macrodroid` 6.1.5 shows the same
permission is declared in its manifest, and both relevant actions use exactly two paths:

| MacroDroid method | Root path | Non-root path | Failure message |
|---|---|---|---|
| `InvertColoursAction.invokeAction()` | `dvd.a()` → `settings put secure accessibility_display_inversion_enabled <0/1>` | `Settings.Secure.putInt(...)` | toast: `adb shell pm grant com.arlosoft.macrodroid android.permission.WRITE_SECURE_SETTINGS` |
| `DarkThemeAction.U(int)` | `dvd.a()` → `settings put secure ui_night_mode <i>` | `Settings.Secure.putInt(...)` | same toast |

`defpackage.dvd.a()` is a root check (RootTools `su` lookup + `isAccessGiven`).
So on a rooted device MacroDroid silently uses the root shell and the user never
sees a grant step; on a non-rooted device it needs the same adb grant as this app.
The only real difference is UX: we expose a grant button/status, MacroDroid only
shows a toast on failure. Shizuku permission is declared in its manifest but is
not used by these two action implementations.

Evidence: `aapt dump permissions macrodroid.apk`; REA evidence IDs
`ev_398b21d41908c6dc902659de05d78527750c62f3ab2904e964280844b571a745`,
`ev_4817a3ceb031f7abf328e3eee83c13ff20dd4277de548dea07e35ab33da995ce`,
`ev_8f1f781ce824c06779a5ffa3112202e07aa02f677476b09d07f373f608d4f7f1`.

## Production readiness (status)

| Scenario | v9 APK | MacroDroid 6.2.8 |
|---|---|---|
| userdebug + `pm grant` | PASS (5/5 foreground + 4/4 split focus on LBTS) | PASS |
| rooted (Magisk-style, app can exec `su`), no `pm grant` | root fallback implemented, not verifiable on LBTS (see below) | PASS (`wyd.a()` → `settings put secure`) |
| LBTS userdebug, no `pm grant` | FAIL: SELinux denies app exec of `/system/xbin/su` (`inaccessible or not found`) | same restriction: RootTools also runs `su` from app process |
| stock production, no root, no adb grant | FAIL | FAIL — 6.2.8 still declares `WRITE_SECURE_SETTINGS` and its ActionInfo returns it from `getAdbHackPermissionRequired()` |
| stock production, platform-signed priv-app | not packaged yet | N/A (Play Store app) |

Official MacroDroid references: wiki states secure/global setting changes require
root or the ADB hack; developer's ADB-hack thread lists
`adb shell pm grant com.arlosoft.macrodroid android.permission.WRITE_SECURE_SETTINGS`.
Latest 6.2.8 beta REA confirmed the same code paths as 6.1.5.

The v9 root fallback tries `su 0 ...`, `su -c '...'`, absolute su paths, then plain `su`.
On LBTS the app process cannot exec `su` (SELinux), so that fallback cannot succeed there;
MacroDroid's RootTools would hit the same restriction. The normal granted path remains PASS.

To claim production readiness on our own devices, package as a platform-signed
priv-app with a `privapp-permissions` allowlist.

## Battery / memory behaviour (v10)

Detection is gated by `ScreenGate`, a single dynamic receiver for
`ACTION_SCREEN_OFF`, `ACTION_SCREEN_ON` and `ACTION_USER_PRESENT`.

| State | Detection | Setting state |
|---|---|---|
| screen on, unlocked | ACTIVE — 1.5 s poll + window-state events | normal reconciliation |
| screen off | PAUSED — no UsageStats query, no window walk, no write; 8 s no-work tick | frozen (no ENTER/EXIT written) |
| lock screen up | PAUSED — same as above | frozen |
| unlock (`USER_PRESENT`) | resumes immediately, re-checks real foreground | corrected on the next poll |

Other savings in v10:
- Accessibility event mask reduced from `windowStateChanged|windowContentChanged|viewFocused`
  to `typeWindowStateChanged` only; `notificationTimeout` 100 → 250 ms.
  The two removed event types were high-frequency and caused node churn.
- `AccessibilityWindowInfo` and `AccessibilityNodeInfo` objects are now recycled
  on every active-window poll (previously only nodes were recycled, windows leaked).
- The two hot `SharedPreferences` keys (`targets`, `enabled`) are cached in memory
  with a change listener, removing a file read from the 1.5 s poll.
- The watcher uses a self-rescheduling one-shot timer instead of an unconditional
  fixed-delay timer; a paused gate does zero detection work.
- Per-event debug string building on the hot path was removed.

Status panel is collapsed by default (tap "Show diagnostics" at the bottom) and
shows `Detection: ACTIVE / PAUSED - screen off / PAUSED - lock screen`.

## Resource cost — measured (LBTSUKJRTSM749C6, 2026-11-27)

Measured from `/proc/<pid>/stat` (CPU) and `/proc/<pid>/io` (disk) on the real
DUT. "Disk" here means block-device writes (`write_bytes`), i.e. real flash I/O.

| Scenario | CPU | Disk writes |
|---|---|---|
| Screen on, target not top, 20 s idle | 0.30 % | **0 bytes** |
| Screen off (gate paused), 15 s | 0.13 % | **0 bytes** |
| 8x non-target switch (Settings ↔ home) | — | **0 bytes** |
| 1x target ENTER+EXIT (settings write pair) | — | 32 KB (one-off) |
| 5x foreground cycle over 26 s | 1.76 % | ~192 KB (state changes only) |
| Screen pinned / fix-app-on-top, 10 s | 0.10 % | 0 bytes |

Interpretation: **zero disk cost in steady state** — idle, screen-off, locked,
pinned and non-target app switches all produce no flash writes. The only writes
are the Secure-setting changes themselves when the target actually enters or
leaves the top (unavoidable: that IS the feature), plus a 481-byte prefs snapshot.
Memory is flat: PSS 50,940 → 50,907 KB after 45 s idle (no leak); app data dir 18 KB.

## UI / theme changes (v12–v13)

- **Dark mode by default (v12):** `res/values-night/styles.xml` supplies a
  `@android:style/Theme.Material.NoActionBar` variant; the `values/` variant stays
  `Theme.Material.Light.NoActionBar`. The `night` resource qualifier follows the
  system `ui_night_mode` automatically — no AppCompat dependency, no extra work.
  Verified on DUT: light = white bg/dark text, dark = dark bg/light text.
- **Clean UI (v13):** debug/warning/status lines are collapsed behind a
  "Show diagnostics" button at the bottom, hidden by default.
- **WRITE_SECURE_SETTINGS wording corrected:** it is granted by
  `adb shell pm grant ...` (a user-level grant) — **no root required** on any
  device with USB debugging. Old "no root fallback available" error text is
  gone and stale errors auto-clear on the next successful write.
- **One switch (v13):** the top "Monitoring (start / stop)" switch is the single
  control. It drives both `Prefs.enabled` (honoured by `BootReceiver` and
  `ForegroundTracker`) and the watcher service; the redundant "Enable monitoring"
  checkbox was removed.

## Verification

```sh
# initial values
adb shell settings get secure ui_night_mode
adb shell settings get secure accessibility_display_inversion_enabled

# launch target app, then re-check (expect 1 and 1)
adb shell monkey -p com.unionpay 1
adb shell settings get secure ui_night_mode
adb shell settings get secure accessibility_display_inversion_enabled

# leave target app (home), expect 2 and 0
adb shell input keyevent 3
adb shell settings get secure ui_night_mode
adb shell settings get secure accessibility_display_inversion_enabled
```

In-app "Manual test" buttons apply target/normal states directly without launching an app.
Status panel shows all values, grant states, and last foreground package.

## On-device test results (2026-11-26)

DUT: `LBTSUKJRTSM749C6` (HYMA A10, Android 16, userdebug, adb root).
Target app used: `com.mks.devmanager` (Device Manager v3.0.3.3; `com.unionpay` not installed).

| # | Step | Result |
|---|---|---|
| 0 | Baseline | `night=2 invert=0` |
| 1 | Manual "Apply TARGET" / "Apply NORMAL" buttons | `1/1` then `2/0` — PASS |
| 2 | Launch target app | `2/0 → 1/1` — PASS (`applyTargetState` + snapshot) |
| 3 | **Open Recents/overview** (swipe up, `com.android.launcher3` event) | `1/1 → 2/0` — PASS (`onTargetNotOnTop` → EXIT) |
| 4 | Relaunch target from recents | `2/0 → 1/1` — PASS |
| 5 | HOME key | `1/1 → 2/0` — PASS |
| 6 | Multi-package list `com.google.android.calendar,com.mks.devmanager`, launch 2nd entry | `1/1` — PASS |
| 7 | Whole cycle repeat x2 | repeatable, de-dup holds — PASS |

### v3 regression tests (same DUT, 2026-11-26 20:00)

| # | Step | Result |
|---|---|---|
| 8 | **Accessibility OFF**, launch target → `1/1`, HOME → `2/0` | PASS (watchdog: `last resumed=com.android.launcher3`) |
| 9 | **Accessibility OFF**, force-stop target while on top | `1/1 → 2/0` PASS — this was the "not on top never recovers" bug |
| 10 | **Accessibility ON**, launch → `1/1`, swipe to recents → `2/0`, HOME → `2/0` | PASS |
| 11 | Recents gesture with v3 (car-mode toggle removed) | **no `com.android.launcher3` crash** — crash buffer empty, PASS |
| 12 | Package picker | 296 installed → **48 launchable apps**; service-only entries gone; current target pre-checked; multi-select saved 4 packages; PASS |

Notes from testing:
- `input keyevent 187` (APP_SWITCH) is intercepted on this ROM and does **not** open
  recents; use the swipe-up gesture `input swipe 540 2400 540 900 700`.
- Settings/Calendar/TikTok Lite on this DUT open login/permission activities from other
  packages (`permissioncontroller`, `com.google.android.gms`), which correctly trigger
  EXIT ("no longer on top"). Use `com.mks.devmanager` for a clean single-app test.
- Device restored to `night=2 invert=0`, single target `com.mks.devmanager`.

### v8 regression tests (same DUT, 2026-11-26 20:30)

| # | Step | Result |
|---|---|---|
| 13 | Launch → recents → **tap card back to top** → HOME, **5 consecutive cycles** | `1/1 → 2/0 → 1/1 → 2/0` **5/5 PASS** (no flapping) |
| 14 | Split screen: target top, AppTrigger bottom | AppTrigger focused `2/0`; target focused `1/1`; focus back to AppTrigger `2/0`; back to target `1/1` — **PASS** |

Key finding behind v8: on this ROM a recents-card tap emits **no** `ACTIVITY_RESUMED`
for the target (only `ACTIVITY_PAUSED/STOPPED` for launcher), and split-screen focus
changes emit **neither** window-state nor usage events. Hence the active accessibility
window is the only reliable focus source; `lastTimeUsed`-only logic wrongly reported
the target as top in split screen and had to be demoted to a fallback.

### v10 regression tests (same DUT, 2026-11-27 09:30)

| # | Step | Result |
|---|---|---|
| 15 | Launch → recents → card back → HOME, 5 cycles | **5/5 PASS** (no change from v8) |
| 16 | Split-screen focus target ↔ AppTrigger, 4 switches | **4/4 PASS** |
| 17 | Target on top (`1/1`) → `input keyevent 26` screen off | `1/1` unchanged, log `poll paused: PAUSED - screen off` — PASS |
| 18 | Screen on (no secure lock) | `USER_PRESENT -> ACTIVE`, `poll resumed`, state still `1/1` — PASS |
| 19 | Temporary PIN set, screen off/on (keyguard up) | `SCREEN_ON -> PAUSED - lock screen`, no detection — PASS |
| 20 | PIN unlock | `USER_PRESENT -> ACTIVE`, `poll resumed` — PASS |
| 21 | Restore DUT | PIN cleared, keyguard disabled again, `night=2 invert=0` — PASS |

APK: `AppTrigger-v10-power-save.apk`, SHA-256
`138ef8da856c1bd9df314752404705064338cc13c23fa018a713536773540a6a`.

## Event-driven detection + pinned-app gate (v11)

### Is there a "top window changed" event?

There is **no public `TOP_WINDOW_CHANGED` event** in the Android SDK. Available sources:

| Source | Public? | Behaviour on LBTS / Android 16 |
|---|---|---|
| `AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED` | Yes | Fires for new activity/pane (target launch, recents → launcher, split focus *into* target). Does **not** fire for split focus *out of* target. |
| `AccessibilityEvent.TYPE_WINDOWS_CHANGED` | Yes (API 21+) | Fires from the system when a window is added/removed/resized/layer changes. Observed `changes=16` on launch, `changes=1` on recents, `changes=8` on split focus into target; **no event** on split focus out of target. |
| `UsageEvents.ACTIVITY_RESUMED / MOVE_TO_FOREGROUND` | Query-only | `UsageStatsManager.queryEvents()` is pull-based; `registerAppUsageObserver` is a *time-limit* observer, not a top-window push. |
| `ITaskStackListener.onTaskFocusChanged / onTaskMovedToFront / onActivityPinned / onLockTaskModeChanged` | **Hidden AIDL** | This is the real "top task/focus" event source, but it is non-SDK and unsafe for a third-party Play-style APK. |
| `ActivityManager.getLockTaskModeState()` | Yes (API 23+) | Only tells us *whether* an app is pinned/fixed on top; no broadcast. |

Decision: **hybrid**. Events are immediate triggers; a 1.5 s active poll remains the
safety net for the focus-out case that emits no event. `TYPE_WINDOWS_CHANGED` bursts
are coalesced with a 150 ms `Handler` and wake the watcher immediately
(`ForegroundWatcherService.kick(0)`), so launch/recents are detected in ~155 ms
instead of up to 1.5 s. The poll interval was deliberately **not** increased because
split focus out of the target still has no event.

### "Fix app on top" (screen pinning / kiosk mode)

Most vendor "fix the app on top" options are Android lock-task mode. `PinGate` checks
`ActivityManager.getLockTaskModeState()` on every watcher tick (one cheap binder call):
on ENTER it does one last reconcile for the pinned app, then freezes **all** foreground
work — no UsageStats query, no accessibility window walk, no settings write. Only a
2 s pin-state check runs so unpinning is noticed promptly; on EXIT the watcher
reconciles against the real foreground again. The config screen shows
`Detection: ACTIVE | PAUSED - app fixed on top (lock task)`.

Note: `DeviceAdminReceiver.ACTION_LOCK_TASK_ENTERING / EXITING` are delivered only to
registered device admins (`DevicePolicyManagerService.sendAdminCommandLocked`), so they
cannot be used by a normal third-party app.

### v11 regression tests (LBTSUKJRTSM749C6, 2026-11-27 10:20)

| # | Step | Result |
|---|---|---|
| 22 | Launch → recents → card back → HOME, 5 cycles | **5/5 PASS** |
| 23 | Split-screen focus target ↔ AppTrigger, 4 switches | **4/4 PASS** |
| 24 | Event latency: launch / recents (`WINDOWS_CHANGED` → active window) | ~155 ms (was up to 1500 ms) |
| 25 | Split focus into target: `WINDOW_STATE_CHANGED` + `WINDOWS_CHANGED` → active window | ~140 ms after event — PASS |
| 26 | Split focus out of target: no event, safety poll only | ~2.2 s — PASS (expected) |
| 27 | `cmd activity task lock 83` while target on top (`1/1`) | `PinGate ENTER`, `poll paused: ... app fixed on top`, `1/1` frozen — PASS |
| 28 | HOME key while pinned | still `1/1`, zero detection logs — PASS |
| 29 | `cmd activity task lock stop` | `PinGate EXIT`, `poll resumed` — PASS |
| 30 | Pin a non-target app (Settings, `2/0`), 10 s CPU sample | `2/0` frozen, 1 jiffy / 10.1 s = **0.099 % CPU** — PASS |

APK: `AppTrigger-v11-event-pin.apk`, SHA-256
`f67ce90c3c22027712647bb66d68f0651ee7fb4d811d87d23254e3de71fd71b7`.

## Known limitations / notes

- On some OEM ROMs `ui_night_mode` is overridden by the system dark-mode scheduler;
  the app calls `UiModeManager.setNightMode()` but vendor skins may still win. Verify on
  the exact target device.
- **Car-mode refresh was deliberately removed (v3).** The MacroDroid-style
  `enableCarMode()/disableCarMode()` burst crashed `com.android.launcher3` on this ROM
  during a recents swipe (`RecentsView.cleanupRemoteTargets()` NPE). The Secure writes +
  `setNightMode()` are sufficient.
- Accessibility service must stay enabled; if the user disables it, only the UsageStats
  fallback remains (and it requires Usage access).
- The "fixed" exit mode hardcodes dark ON + invert OFF exactly as requested; switch to
  "restore original values" if you want the pre-launch state preserved instead.
- Static verification was done on 3.99 (`aapt dump badging` / `dump permissions`);
  runtime verification was done separately on the local LBTS device (see test table).
- We intentionally do **not** use hidden `ITaskStackListener` even though it has true
  `onTaskFocusChanged / onTaskMovedToFront / onActivityPinned` events: non-SDK API
  restrictions on Android 9+ make it unreliable for a normal third-party APK.
- `TYPE_WINDOWS_CHANGED` is not emitted on every focus change (verified: split focus
  out of the target emits nothing on this ROM); the 1.5 s poll is a deliberate
  correctness fallback, not dead code.

## v14 — adjustable recovery write order
- New "2. Behaviour" checkbox: **"On exit: turn OFF reverse color FIRST, then dark ON (default)"**.
  Checked (default) writes `accessibility_display_inversion_enabled=0` BEFORE `ui_night_mode=2`;
  unchecked reverses the order. Stored in `Prefs.KEY_RECOVER_ORDER`
  (`invert_first` | `night_first`), read by `SettingsController.applyNormalState()`.
- Rationale: clearing the inversion before the theme flips avoids a brief inverted-dark
  flash on ROMs that animate the night-mode transition. Default matches the request.
- APK: `AppTrigger-v14-recover-order.apk`, SHA-256
  `67aa590b809f3351ad77ec3180c0340d81ae9a0112a6e97a7a3edd19aa22c499`.
- Verified on LBTS: manual "Apply NORMAL state" logs `order=invert_first` by default and
  `order=night_first` after unchecking; new checkbox present and default-checked;
  install kept `WRITE_SECURE_SETTINGS` grant; final settings `ui_night_mode=2`,
  `accessibility_display_inversion_enabled=0`.
- **Full regression (13:14):** a11y service had been turned off by an earlier
  `force-stop`; re-enabled via `settings put secure enabled_accessibility_services
  com.example.apptrigger/.TriggerAccessibilityService` + `accessibility_enabled 1`.
  Then 5 consecutive HOME/DM-foreground cycles: **10/10 PASS** — every EXIT
  `night=2 invert=0 order=invert_first`, every ENTER `night=1 invert=1`.
  Order change did not affect trigger logic.

## v15 — opt-in idle stop (default OFF), timeout 10-120 s
- New "2. Behaviour" checkbox: **"Stop detection after 10 s without touch (opt-in; touch resumes)"**, default UNCHECKED. Numeric input + "Save idle timeout (10-120 s)" button; prefs `Prefs.KEY_IDLE_STOP` (default false) and `Prefs.KEY_IDLE_TIMEOUT_SEC` (default 10, clamped 10..120).
- `IdleGate`: touch / click / long-click / scroll / text-input accessibility events call `noteInteraction()` and `kick(0)` (100 ms coalesced). On a tick, if idle for >= timeout, the watcher skips UsageStats query, active-window walk and settings writes; it only runs a cheap 2 s timer (PinGate still checked). Detection freezes in its current state; any touch resumes immediately.
- Accessibility event mask extended with `typeTouchInteractionStart|typeTouchInteractionEnd|typeViewClicked|typeViewLongClicked|typeViewScrolled|typeViewTextChanged`.
- Also fixed: `ConfigActivity.onResume()` now starts the watcher when `Prefs.enabled` and no service instance exists — `setChecked(true)` on an already-checked switch does not fire the listener (seen after `install -r`), which had left monitoring silently off.
- APK: `AppTrigger-v15-idle-stop.apk`, SHA-256 `eca567b924881a4053ab70338e051019d23ed778be5c49a363b6a333077e985a`.
- LBTS verification: default checkbox unchecked; enabled with timeout 12 s via UI; log `no touch for 12s: detection PAUSED (state frozen, touch to resume)`; `input swipe` produced `touch detected: detection RESUMED` 2 s later; no active-window/reconcile work during the pause. Restored defaults (`idle_stop=false`, `idle_timeout_sec=10`), monitoring still enabled, target list intact.
- Trade-off (accepted because opt-in/OFF by default): during a pause, an app switch caused without touch (incoming call, video auto-next, deep link) is not corrected until the next touch.

## v16 — fast kill / quick exit no longer leaves inversion stuck
- Long-standing bug (present in v14 and earlier, not introduced by v15): on a fast
  exit, `ForegroundTracker`'s 1500 ms `RECENTS_CLOSE_GUARD_MS` swallowed the real
  EXIT (`reconcile EXIT ignored (recents-close guard)` / `onTargetNotOnTop ignored ...`),
  and the accessibility active window could briefly stay on the killed target, so
  nothing ever applied `applyNormalState()`. Screen stayed inverted until a touch
  produced a fresh event. Reproduced on LBTS: rapid `am start` + `am force-stop`
  of `com.mks.devmanager`, and rapid back/recents dismiss.
- Fix (2 files):
  - `ForegroundTracker`: the guard now only suppresses an EXIT if the **live**
    active window still belongs to a target (`stillTargetWindow()`). A real exit
    is applied immediately. Added `onTargetGone()` which bypasses the guard.
  - `ForegroundWatcherService`: `freshTargetBg()` scans UsageStats events for a
    BG/PAUSED/STOPPED event of a target newer than the last transition and calls
    `onTargetGone()` before the active-window branch, so a killed app is detected
    even when the active window is stale.
- APK: `AppTrigger-v16-fast-exit.apk`, SHA-256
  `16c5fe312f28754298b85b91f0100e91ab428b8e33d41240010e5a2e8fd47c03`.
- LBTS verification: `am force-stop` at 0.1 / 0.5 / 1.2 s after launch all ended
  `night=2 invert=0` (`onTargetGone` fired on the 1.2 s case); recents-card reselect
  still re-ENTERS (`night=1 invert=1`); 3 HOME↔DM cycles PASS; guard logs 0 in the
  final cycle. Device left on launcher `night=2 invert=0`, monitoring on, idle-stop
  still OFF/10 s, target list unchanged.

## v17 — unlock flash removed + zero-token 1-hour test suite
- User observation: on unlock, inversion briefly turned OFF then ON again (~400 ms)
  while the target app remained on top. Log proof: `onTargetGone: usagestats BG
  com.mks.devmanager` at screen-on → `applyNormalState` → `reconcile target` →
  `applyTargetState`.
- Fix: `ScreenGate` records a blocked→allowed transition (`lastResumeMs`) and
  exposes `recentlyResumed(grace)`. `ForegroundTracker` now defers EXIT from
  both `onTargetNotOnTop()` and `reconcile()` during a 1200 ms unlock grace,
  and also invalidates the stale UsageStats BG that `onTargetGone()` would
  otherwise apply on unlock (the BG was recorded when the screen went off).
  A genuine kill during the lock still exits, but only after the grace.
- APK: `AppTrigger-v17-unlock-flash.apk`, SHA-256
  `1c4b3c392e551d29da06f42ca815dfcb7656a1e19fcc6804f95bc1b169ee6fc4`.
- LBTS verification: target on top → screen off/on/unlock, settings stayed
  `1/1` for the full 6 s sample, log only `onTargetGone ignored (unlock grace,
  stale BG)`; target killed while locked → after ~1.2 s grace, `EXIT` and
  `applyNormalState` → `2/0`. No false freeze.
- Test suite (zero LLM/token cost, stdlib + adb only):
  `test_aptrigger_1hour.py` + `APPTRIGGER_TEST_CASES_1H.md`. 12 cases covering
  function, fast-kill regression, recents semantics, multi-target, idle-stop,
  stability soak, PSS/FD/thread/CPU/write sampling, latency p95 and crash/ANR.
  `--minutes 60` default; writes results.csv / metrics.csv / result.json /
  report.md; exit 0 = no FAIL, 1 = FAIL, 2 = preflight blocked.
  Smoke run (`--minutes 2`): 33 PASS, 0 FAIL, 3 SKIP (manual-only screen/pin/split),
  PSS growth 6.9%, p95 1827 ms, 0 crash/ANR.

## v18 — lock screen must NOT be inverted; V17 unlock-grace reverted
- User report: (1) the lock screen itself must not show reverse color just because
  a target app was on top; (2) V17 was NOK — after unlock the target looked
  inverted, then turned OFF ~1-2 s later and stayed off until app restart.
- Decision: fully revert the V17 `unlock grace` approach (`ScreenGate.lastResumeMs`
  / `recentlyResumed(1200)`, `ForegroundTracker.UNLOCK_GRACE_MS` and the three
  deferred-EXIT branches). Replaced with explicit, deterministic lock handling:
  - `ScreenGate.Receiver` on `ACTION_SCREEN_OFF` calls `ForegroundTracker.onScreenLocked(c)`,
    which restores NORMAL state once (invert OFF) so the lock screen is never
    inverted, then freezes detection as before.
  - On `ACTION_USER_PRESENT` it calls `ForegroundTracker.onUnlocked(c)`, which
    re-applies TARGET state synchronously when the active accessibility window
    is still a configured target (no grace window, no stale-BG replay).
  - `ForegroundWatcherService.pollOnce()`: the fresh-BG forced EXIT now only
    runs while `inTarget` is true, so a leftover screen-off BG event can no
    longer override the post-unlock active-window reconcile.
- APK: `AppTrigger-v18-lock-normal.apk`, SHA-256
  `5c3a7e8630d4edf41607abb92192a5227885d5edde9c65455561a2e8af0a7046`.
  Synced local / workspace / `Z:/tmp` / 3.99. Compiled clean.
- ⚠️ Verification pending: LBTS (`LBTSUKJRTSM749C6`) went offline before install;
  only Z1 Pro and YLAE were attached. Device-side check (lock screen not inverted,
  unlock keeps target inverted with no 1-2 s drop) still to be done when LBTS
  returns. Code change is source-verified but NOT yet runtime-verified.

## v19/v20 — intermittent "reverse color after quick close" (post-unlock)
- User report: v18 fixed lock screen, but occasionally after unlocking with the
  target on top and then closing it quickly, inversion stayed ON.
- Root cause (logcat): v18's `freshTargetBg` forced EXIT was gated on
  `isInTarget()`. After a fast kill `inTarget` was already false, so the BG event
  was neither consumed nor `return`ed from; execution fell through to the
  active-window branch, where the accessibility window briefly still named the
  just-killed target -> `reconcile` re-ENTERed -> inversion latched ON.
  (Log showed `target left top: BG ...` repeated with no EXIT.)
- Fix v20 (2 files): (1) `ForegroundWatcherService.pollOnce()` again `return`s
  unconditionally on a fresh target BG event, so a stale active window can never
  re-light inversion; (2) `ForegroundTracker.onUnlocked()` now calls
  `markTransition()` to consume lock-time BG events, so a genuine close after
  unlock produces a NEW BG event that is still detected. Note: lock screen uses
  the SAME rule as closing the app — `onScreenLocked()` calls the same `exit()`
  (EXIT -> applyNormalState), so lock = top-app-changed = normal state.
- APK `AppTrigger-v20-lockclose.apk`, SHA-256
  `613ceeb82ed0e584e6eacfc0ec8402283c674ba1bc920de347b8d9a03b768649`.
  (v19 `5c3a7e86...` was a no-op build: the patch command silently failed on a
  relative path; superseded by v20.)
- LBTS verification: 5/5 cycles enter=1/1, lock=2/0, unlock=1/1, close=2/0;
  6/6 tightest-race (close ~150 ms after unlock swipe) all 2/0; plain fast-kill
  0.1 s / 0.3 s both 2/0. Device left on launcher 2/0, monitoring alive.

## v21 — close is slow / "off then straight back ON" + drop-area flash
- User report (v20): after closing the target app inversion turned off but came
  straight back ON; also the recents "drop area" showing the app's window
  triggered inversion (flash). Both are the SAME stale-signal race.
- Root cause (LBTS logcat, verified): `14:47:56.255 BG -> EXIT (usagestats BG)`
  then `14:47:56.806 reconcile com.mks.devmanager want=true` -> re-ENTER 551 ms
  later. During the close transition the dying window keeps emitting
  `TYPE_WINDOW_STATE_CHANGED` tagged with the target and `activeWindowPackage()`
  still reports it, so BOTH detection paths re-ENTER. v20 only guarded the
  same-tick fall-through, not the following ticks.
- Fix v21 (2 files): `ForegroundTracker` records `lastExitMs` on every `exit()`
  and adds `POST_EXIT_GUARD_MS = 2000`; `reconcile()` refuses any target ENTER
  inside that window unless `ForegroundWatcherService.freshTargetFg()` finds a
  genuinely NEW `MOVE_TO_FOREGROUND`/`ACTIVITY_RESUMED` event for a configured
  target newer than the EXIT (real re-open passes, stale animation/drop-area
  events cannot). EXIT is never blocked; `onUnlocked()` re-enters directly and
  is unaffected. Deferred ENTER re-arms a 300 ms re-check so a genuine re-open
  still feels immediate.
- APK `AppTrigger-v21-postexit.apk`, SHA-256
  `82928e014cc1346a511390567fd468f1907cb97dca67329b967c55f8be290900`
  (local + workspace + 3.99 identical; `Z:/tmp` remains read-only).
- LBTS verification: force-stop / home / recents closes all REFLARES=0;
  recents held 10 s with 0 reflare (the stale `ENTER deferred` was blocked);
  legal re-enter from recents card 100 ms; force-stop + relaunch within 0.3 s
  200 ms; lock=2/0 unlock=1/1; 3 full cycles correct. NOTE: after `-r` install
  the `android:get_usage_stats` appop resets to `default` — must re-grant
  (`appops set com.example.apptrigger android:get_usage_stats allow`) or BG
  detection stops and back/close appears stuck ON.

## v22 — drop-area/recents exempt from the v21 guard
- User: v21's guard is not good for drop area — recents card showing the target
  window must be allowed to trigger inversion again. Keep the hard-close fix.
- Fix (ForegroundTracker only): `exit()` now arms `lastExitMs` ONLY on the hard
  close reason (`usagestats BG`, via `onTargetGone`); `onTargetNotOnTop` /
  `reconcile` (overview / drop area / recents) exits are NOT guarded, so a
  target window shown in recents re-ENTers immediately. `onTargetGone()` also
  arms the guard even when `inTarget` is already false (an overview exit can
  run first) — otherwise a fast force-stop would reflare.
- APK `AppTrigger-v22-droparea-exempt.apk`, SHA-256
  `11d33d18e972b1fd39b238a844a9c0d7c34761006cd22fe0e3da3d851e2b6f80`
  (local + workspace + 3.99 identical).
- LBTS verification: force-stop x12 reflare=0; recents/drop-area x5 all
  re-ENTER (2/0 -> 1/1) and reselect 1/1; lock=2/0 unlock=1/1 close=2/0.
  Re-grant `appops set com.example.apptrigger android:get_usage_stats allow`
  after every `-r` install.

## Device Manager two-instance split — saved separately
- See `DM_DUAL_INSTANCE_NOTES.md` (also in workspace + `Z:/tmp`) for the full
  evidence-based write-up: SystemUI split action (`realCallingUid=10173`,
  `FLAG_ACTIVITY_NEW_TASK`) + `singleTask` (`launchMode=2`) + resizeable manifest,
  reproduction steps, why other apps can't, and the task-state corruption incident.

## v70.34 — START / STOP split into two independent actions, per-phase order (2026-12-04)

Request: *"Pls separated light/dark mode and inverse color when apk start or stop with
settings. So, end user could choose do both action at a time or not, and also orders,
which cmd 1st or 2nd."*

Until v70.33 the two writes were welded together in both directions: START always did
`night=1` + `invert=1`, STOP always did `invert=0` + `night=2` (or the snapshot). The only
knob was the STOP order (`recover_order`).

Now each phase owns two independent switches plus its own write order:

| Phase | Switches | Order key | Default |
|---|---|---|---|
| START | `start_dark`, `start_invert` | `start_order` | both ON, `night_first` |
| STOP | `stop_dark`, `stop_invert` | `stop_order` | both ON, `invert_first` |

Rules that matter:

- An action whose switch is OFF is **not written at all** — no Secure write, no
  `setUiMode()`. That setting simply keeps whatever it had.
- With both switches OFF the phase is a no-op; START does not even take a snapshot.
- `stop_order` falls back to the legacy `recover_order` when the new key was never
  written, so existing installs keep the order their owner picked.
- Defaults reproduce v70.33 byte-for-byte, so an upgrade changes nothing.

Writes were funnelled into two primitives, `writeNight()` / `writeInvert()`, each logging
`write <key>=<v> ok=<bool>` — the log line order **is** the real write order, which is how
this was verified.

UI (§2) is now two labelled groups (START / STOP) with two checkboxes each, a per-phase
order button, the existing `restore` checkbox, and a live "Effective plan" summary:

```
Effective plan
  START: light mode → inverse ON
  STOP:  inverse OFF → dark mode (fixed)
An action that is off leaves that setting untouched.
```

### Verified on HYMA 1265 (A16, v70.34-split, debug)

| Scenario | Settings before | Settings after | Log proof |
|---|---|---|---|
| START, both ON, `invert_first` | night=2 invert=0 | night=1 invert=1 | `write invert=1` then `write night=1` |
| STOP, both ON, `invert_first` | night=1 invert=1 | night=2 invert=0 | `write invert=0` then `write night=2` |
| START, `start_dark` OFF | night=2 invert=0 | night=2 **invert=1** | `start dark=false invert=true` |
| START, both OFF | night=2 invert=1 | unchanged | `start: both actions disabled — nothing written` |
| STOP, `stop_invert` OFF | night=1 invert=1 | **night=2** invert=1 | only `write ui_night_mode=2` |
| STOP, both OFF | night=2 invert=1 | unchanged | `stop: both actions disabled — nothing written` |
| Real foreground switch (target temporarily `com.android.settings`) | night=2 invert=0 | enter → night=1 invert=1; home → night=2 invert=0 | `start …` / `EXIT (com.android.launcher3)` / `stop …` |

Automation note that cost a round: with `smart_dark=true` (default) a fresh install
re-opens Developer options ~10 s after the accessibility service rebinds, which steals
focus from ConfigActivity mid-test. Setting `debug.hwui.force_dark=true` over adb stops the
auto one-tap and keeps the UI still.

## v70.35-recover (105) — 反色"回不来"的三处加固

用户报告：**"app exist, but screen is in inverse color, didn't recover"**（离开目标应用后屏幕仍是反色）。
v70.34 相位化把写入拆开之后，出现了三条"反色没有回收者"的路径，全部在 1265 上复现并修掉：

| # | 触发条件 | 旧行为 | 修复 |
|---|---|---|---|
| 1 | `exit_mode=restore` 且 `snap_invert=1`（快照被上一次会话污染） | STOP 写 `invert=1`，屏幕永久反色 | `applyNormalState()` 把 restore 的 invert 强制降为 0，日志 `restore: snapshot invert=1 refused — writing 0` |
| 2 | 进程被杀 / `am force-stop` / 重启，且当时处于反色 | `inTarget` 是静态字段，重启后为 false ⇒ `reset()` 不回收，无人解锁 | `reset()` 增加 `has_snap` 判断：`inTarget \|\| outstanding` 都执行 `applyNormalState()` |
| 3 | 检测失明（a11y 被解绑 / usage access 被拒），进程还活着 | 永远等不到 EXIT 事件 | `tick()` 增加 stuck-state 看门狗：`has_snap` 置位且无目标在跟踪超过 3 s 就收回 |

实测（HH2601AF1265U00091，HYMA_A10 / A16，v70.35-recover debug）：

```
A  fixed + reverse-only       baseline invert=0 → 进入 1 → recents 0 → 点回 1   ✅ 无回归
B  进入后 am force-stop        杀进程时 invert=1 / has_snap=1
                               重启应用 8 s 后 invert=0 / has_snap=0            ✅ 自愈
C  restore + snap_invert=1     进入 1 → recents 0（日志 refused，写 0）          ✅ 不再恢复成反色
```

产物：`AppTrigger-v70.35-recover.apk`（debug，DUT 用）/ `AppTrigger-v70.35-recover-rel.apk`
（release，`CN=AppTrigger`，md5 `223a6a1f40d3c9b87953d61f83c9838f`，已投 `Z:/tmp/`）。

## v70.36-recents (106) — 从最近任务返回时反色明显变慢

用户反馈：**"when the tested APP back from recent view, it's much slower to inverse the color as
compare to start, exit, or go to recent view."**

### 实测（HH2601AF1265U00091 / HYMA_A10 / A16，reverse-only + fixed，target=com.android.settings）

以 `log -t MARK` 打点，取 MARK → `SettingsController: write` 的时间差（v70.35，修复前）：

| 相位 | 耗时 |
|---|---|
| A 从桌面启动 app | 462 ms |
| B app → 最近任务 | 459 ms |
| **C 最近任务 → 点回 app** | **3187 ms** |

C 的日志暴露了全部原因：

```
ENTER held #1..#4: active=com.android.settings not corroborated by usage=com.android.launcher3
ENTER pending (focus held 1161ms): active=com.android.settings usage=com.android.launcher3
ENTER accepted (focus sustained 2691ms, usage=com.android.launcher3)
```

点最近任务卡片只是 **resume** 一个已被 pause 的 Activity，HMD 不为它刷新 `lastTimeUsed`，
于是 `usageTop` 一直是 launcher3 ⇒ `targetByUsage=false` ⇒ 走 `ENTER_SUSTAIN_MS=1500` 的
"焦点持续" 佐证路径；4 个 400 ms 快 tick 用完后回到 1500 ms 常规节奏，再等一拍才 accept
⇒ 3.1 s。

### 修法（三处，均在检测层，不动写入逻辑）

| # | 改动 | 说明 |
|---|---|---|
| 1 | `ForegroundTracker.noteOverviewOnTop()/overviewWasOnTop()` | 只有**轮询实际读到焦点窗口 = 概览面**（launcher / SystemUI）才记录时间戳。故意不记 a11y 事件：滑动回桌面时 launcher 事件先到、app 窗口还持有焦点，信事件会重现 v36 的 "on→off→on" 闪烁 |
| 2 | `pollOnce()` 新增 `ENTER by overview-return` | `targetByActive && !targetByUsage && overviewWasOnTop()` ⇒ 判为真实返回（recents 里的**卡片永远不会拿到焦点**，这是 v25/v40 已验证的事实），直接 `strong=true` 走 ENTER |
| 3 | `targetByActive` 分支 `isInTarget()` 早退 | 状态已正确时不再跑佐证循环。旧代码在 app 停留期间每 400 ms 打 4 行 `ENTER held`，每行都带一次窗口遍历 + UsageStats 查询 |

### 修复后实测（v70.36-recents debug）

| 相位 | 修复前 | 修复后 |
|---|---|---|
| A 从桌面启动 | 462 ms | 873 ms（受 1500 ms 轮询相位影响，属正常抖动） |
| B → 最近任务 | 459 ms | 421 ms |
| **C 最近任务 → 点回** | **3187 ms** | **512 ms** |
| D 第二次 → 最近任务 | — | 464 ms |
| E 第二次 → 点回 | — | **512 ms** |

C/E 日志均为 `ENTER by overview-return: com.android.settings` → `write ...=1`，
不再出现 `ENTER held` 行。

### 回归验证（无闪烁）

```
F  app → HOME        EXIT 一次（756.128 → write 0 @756.130），之后无任何 re-ENTER
H  app → HOME（二次） EXIT 一次，无 re-ENTER
```
滑动/按键回桌面时不会因为 "overview 时间戳" 被误触发而闪一下 —— 因为该时间戳只由
"焦点确实在概览面" 的轮询观测产生，动画期间焦点仍在 app 窗口。

产物：`AppTrigger-v70.36-recents.apk`（debug，DUT）/ `AppTrigger-v70.36-recents-rel.apk`
（release，`CN=AppTrigger`，md5 `09a38c74b9d9bda83ec5d8a95e9c7f12`，已投 `Z:/tmp/`）。

## v70.37-a11ywarn (107) / v70.39-permblue (109) — 升级后 a11y 被系统关掉 + 权限按钮着色

### 用户报告

1. `install Z:/tmp/AppTrigger-v70.36-recents-rel.apk on hmd skyline` 后 **"back from recents view to top still"**
   不按预期工作。
2. 新需求：App 应自己检查三个权限是否已授权，已授权的按钮显示成绿色（后改为**蓝色**）。

### 根因（Skyline 实测）

```
enabled_accessibility_services = null
accessibility_enabled          = 0
```

**Android 在每次 APK 升级后都会停用该应用的无障碍服务**（1265 上复现：`install -r` 后列表里
AppTrigger 条目被移除，只剩 Mika）。没有 a11y 就只剩 `getLastTimeUsed` 一条腿，而它在
"resume-only 返回" 时既晚又乱序：

```
C_return MARK → 第一次 ENTER  = 7698 ms
1 s 后桶翻回 launcher3 → EXIT  → 反色又关掉
```

即"很久才生效、生效后又自己关掉"，用户看到的就是"不工作"。

### 改动

| # | 改动 | 说明 |
|---|---|---|
| 1 | `ConfigActivity` 告警横幅 `refreshA11yWarn()` | a11y 未绑定且设置里也没列出/总开关为 0 时，页面顶部显示"⚠ Accessibility service is OFF — Android turns it off on every app update…"，点击直达无障碍设置。只在**真丢**时出现，重连中不误报 |
| 2 | `ForegroundWatcher` 一次性 `Log.w "accessibility service NOT bound"` | logcat 里能直接看出这次运行是降级模式 |
| 3 | usage-only 路径改事件判定 `freshTargetResumePkg()` | 只认**目标 app** 的 fresh resume。第一版取"最新 resume"，实测被 launcher 打败：点最近任务卡片时 launcher 的 resume 常**晚于** app，于是判成"不是目标"→ 永不 ENTER |
| 4 | `EXIT_HOLD_MAX=1` | 无窗口信息时，桶里的"别人在顶层"不足以判退出；但实测目标 BG 事件可能晚 12 s，等更久只让正常退出从 452 ms 变 3.5 s，故只多等 1 拍 |
| 5 | `refreshPermColors()` + `setGranted()` | 三个权限按钮按真实状态着色：已授权 → **蓝色加粗 `0xFF1E88E5`**。A=`checkSelfPermission(WRITE_SECURE_SETTINGS)`；B=AppOps `android:get_usage_stats`；C=a11y 已绑定或（列表含本应用 + 总开关=1）。`onResume` 刷新，从系统设置返回立即生效 |

### 实测（HH2601AF1265U00091 / HYMA_A10 / A16，target=com.android.settings）

a11y **开启**（正常路径）：

| 相位 | 耗时 | 日志 |
|---|---|---|
| A 启动 | 495 ms | `top -> ... STRONG` |
| B → 最近任务 | 452 ms | `EXIT (overview/home surface: launcher3)` |
| C 点回 | **712 ms** | `ENTER by overview-return` |
| D → HOME | 442 ms | `EXIT` |

a11y **关闭**（降级路径）：`ACTIVITY_RESUMED` 事件在这台 ROM 上同样延迟 >6 s，
`freshTargetResumePkg` 拿不到证据 → 无法可靠判定。**结论：a11y 是必需项，降级模式只保证
"不会乱翻"，不保证及时** —— 这也正是新增横幅的意义。

### 界面验证

- a11y 关闭时截图：A、B 蓝色加粗，C 保持默认色，顶部横幅可见 ✅
- a11y 开启后（`无障碍功能` 页显示 AppTrigger「已开启」）：C 走同一段 `setGranted(permA11y, !a11yMissing())`
  必然变蓝；因设备被占用未能补拍三蓝截图

产物：`AppTrigger-v70.39-permblue-rel.apk`（release，`CN=AppTrigger`，
md5 `a7dbe144da8988c9e5d32d5da37f732d`，已投 `Z:/tmp/`）。

## v70.40-wifissid (110) — WiFi 磁贴副标题显示当前网络名

用户需求：「for our wifi tile in QS, after wifi connected, it shall show the wifi name in sub text.」

### 实现

| 位置 | 改动 |
|---|---|
| `WifiName.java`（新，81 行） | `connectedSsid()` 两级探测：① `WifiManager#getConnectionInfo()`；② `ConnectivityManager` → `NetworkCapabilities#getTransportInfo()`。返回串统一去引号、拒 `<unknown ssid>` / `0x…`；结果按 (source, ssid) 去重后打一行日志 |
| `WifiTileService.refresh()` | `on` 为真时取 SSID → `setSubtitle()`（API 29+，加 try/catch）；去重键从 `on` 扩展为 `(on, ssid)` |
| `WifiTileService.registerWifiRx()` | `IntentFilter` 兼听 `NETWORK_STATE_CHANGED_ACTION`（收音机开 ≠ 已连接） |
| `AndroidManifest.xml` | `+ACCESS_NETWORK_STATE`（normal）；`+ACCESS_FINE_LOCATION/COARSE_LOCATION`（运行时，可选） |
| `ConfigActivity` §3 | 新增 `D. Location — show the WiFi name in the tile`：未授权 → `requestPermissions`；已授权但系统定位关 → 跳定位设置；两者都满足才变蓝（沿用 v70.39 的蓝色规则） |

### 平台门槛（实测确定，不是猜的）

```
只 ACCESS_WIFI_STATE + ACCESS_NETWORK_STATE   -> probe1 脱敏 "<unknown ssid>"、probe2 SecurityException
+ ACCESS_NETWORK_STATE（已 granted）           -> 两条探测都脱敏  -> 无副标题
+ ACCESS_FINE_LOCATION 且系统定位 ON           -> ssid: "RX-yanfabu(us)" via getConnectionInfo  ✅
同权限但系统定位 OFF                            -> ssid: unavailable (fine-location=true)      ❌
```

### 实测（HH2601AF1265U00091 / HYMA_A10 / A16，连接 `RX-yanfabu(us)`）

| 场景 | 日志 | 界面 |
|---|---|---|
| 连接中 | `refresh tile=ok state=ACTIVE ssid="RX-yanfabu(us)"` | 副标题 `RX-yanfabu(us)` ✅ |
| `svc wifi disable` | `state=INACTIVE ssid=none` | 副标题消失 ✅ |
| `svc wifi enable`（正在连） | `state=ACTIVE ssid=none` | 无副标题（不假报）✅ |
| 重连成功（约 1.4 s） | `ssid: "RX-yanfabu(us)" via getConnectionInfo` | 副标题回来 ✅ |
| 关系统定位后展开 QS | `ssid: unavailable (fine-location=true)` | 无副标题 ✅ |

权限区四按钮（A/B/C/D）在全部满足时均为蓝色加粗，D 文案 `D. Location — WiFi name in the tile: ready`。

产物：`AppTrigger-v70.40-wifissid-rel.apk`（release，`CN=AppTrigger`，无 `application-debuggable`，
`apksigner verify` OK，md5 `9713bf3aa72fad06d401614bd7266447`，已投 `Z:/tmp/`）。
