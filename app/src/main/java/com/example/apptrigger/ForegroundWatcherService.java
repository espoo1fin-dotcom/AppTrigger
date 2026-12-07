package com.example.apptrigger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fallback detection path (mirrors MacroDroid's RunningApplicationServiceV22 + byd):
 * polls UsageStatsManager every 1.5 s and reports the most recently used package.
 * Runs as a foreground service so it survives background limits on Android 10+.
 */
public class ForegroundWatcherService extends Service {
    private static final String TAG = "ForegroundWatcher";
    private static final String CHANNEL_ID = "apptrigger_watcher";
    /**
     * Base poll cadence. v38: back to v32's 1500 ms. The feel of v32 being
     * "slow" came from the 2x1500 ms anti-flash hold, NOT from this interval —
     * that hold is now 1 short fast tick, so no need to burn 50% more CPU.
     */
    private static final long POLL_ACTIVE_MS = 1500L;
    /** v38: short burst while the evidence sources disagree (launch/close race). */
    private static final long POLL_FAST_MS = 400L;
    /** v38: hard cap on the fast burst, so it can never become the steady rate. */
    private static final int FAST_TICKS_MAX = 4;
    /** v40: how long a focused+visible target window may wait for UsageStats. */
    private static final long ENTER_SUSTAIN_MS = 1500L;
    /**
     * v70.26: there is NO screen-off timer any more. While the screen is off or
     * the keyguard is up the loop parks completely (zero wakeups). Everything
     * that used to justify a slow tick is event driven:
     *   - ScreenGate's dynamic receiver (ACTION_SCREEN_ON / USER_PRESENT) calls
     *     scheduleNext(0) the moment the gate can open, and it also does the
     *     lock/unlock restore work (ForegroundTracker.onScreenLocked/onUnlocked);
     *   - any accessibility event calls kick(0);
     *   - a killed process comes back through START_STICKY -> onCreate -> tick.
     */
    private static final long POLL_PARKED_MS = 0L;   // sentinel: no timer
    /** While an app is pinned/fixed on top: one cheap lock-task check only. */
    private static final long POLL_PINNED_MS = 2000L;
    /** Opt-in idle gate: only a cheap timer check, no detection work. */
    private static final long POLL_IDLE_STOP_MS = 2000L;

    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor();
    private final AtomicReference<ScheduledFuture<?>> pending = new AtomicReference<ScheduledFuture<?>>();
    private volatile boolean destroyed = false;
    private String lastPauseReason = null;
    private static String lastActivePkg = null;
    /** v29: last logged decision / one-shot usage-query probe. */
    private static String lastDecisionPkg = null;
    private static boolean probed = false;
    private static boolean usageDeniedLogged = false;
    /** v70.37: one-shot "a11y is gone" warning so logcat explains a degraded run. */
    private static boolean a11yMissingLogged = false;
    /** v30: timestamp of the newest already-consumed target BG event. */
    private static volatile long lastBgConsumedMs = 0L;
    /** v32: consecutive ticks an ENTER was held because the evidence disagreed. */
    private static int enterHoldTicks = 0;
    /** v70.37: consecutive usage-only ticks that wanted an EXIT without proof. */
    private static int exitHoldTicks = 0;
    /**
     * v70.39: one tick only. Waiting longer bought nothing — measured on 1265 the
     * target's BG event can be 12 s late, so a bigger cap only delayed a legitimate
     * exit (452 ms -> 3.5 s) without ever producing the evidence.
     */
    private static final int EXIT_HOLD_MAX = 1;
    /** v40: when the current hold started (focused target window, no usage yet). */
    private static long enterHoldSinceMs = 0L;
    /** v34: last tick saw the two evidence sources disagree -> poll fast. */
    private static volatile boolean pollUnsettled = false;
    private static int fastTicks = 0;
    /** v70.25: true while the poll loop is parked because nothing is monitored. */
    private static boolean idleNoTarget;
    /** v70.35: first tick at which a modified state looked abandoned (0 = not stuck). */
    private static long stuckSinceMs;
    private static volatile ForegroundWatcherService instance;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        startAsForeground();
        ScreenGate.register(this);
        // Screen-off / unlock events wake the poll immediately instead of
        // waiting for the slow idle tick.
        ScreenGate.setOnGateChange(new Runnable() {
            @Override public void run() { scheduleNext(0L); }
        });
        // Pin/unpin has no public broadcast; PinGate detects it on the tick
        // and calls back here to re-arm immediately.
        PinGate.setOnChange(new Runnable() {
            @Override public void run() { scheduleNext(0L); }
        });
        scheduleNext(0L);
        Log.i(TAG, "watcher started, active=" + POLL_ACTIVE_MS
                + "ms pinned=" + POLL_PINNED_MS + "ms (screen-off: parked, no timer)");
    }

    /** Accessibility events can wake the detector immediately instead of waiting for a tick. */
    public static void kick(long delayMs) {
        ForegroundWatcherService s = instance;
        if (s != null) s.scheduleNext(delayMs);
    }

    /**
     * Self-rescheduling one-shot poll. A fixed-delay timer would wake the CPU
     * every 1.5 s all night; here a paused gate drops to an 8 s no-work tick.
     */
    private void scheduleNext(long delay) {
        if (destroyed) return;
        ScheduledFuture<?> old = pending.getAndSet(executor.schedule(new Runnable() {
            @Override public void run() { tick(); }
        }, delay, TimeUnit.MILLISECONDS));
        if (old != null) old.cancel(false);
    }

    /**
     * v70.25 (light resources): is there anything to monitor at all?
     * Master switch off, or an empty target list, means the whole detection
     * path is pointless — yet the old loop still ran every 1.5 s and did an
     * accessibility window probe plus a UsageStats query each time.
     */
    private static boolean wanted(Context c) {
        try {
            if (!Prefs.enabled(c)) return false;
            String t = Prefs.targets(c);
            return t != null && t.trim().length() > 0;
        } catch (Throwable t) {
            return true;   // unknown -> keep working rather than go blind
        }
    }

    private void tick() {
        if (destroyed) return;
        if (!wanted(this)) {
            if (!idleNoTarget) {
                idleNoTarget = true;
                Log.i(TAG, "poll stopped: no app selected for monitoring — "
                        + "zero accessibility/UsageStats work until one is picked");
            }
            // Prefs read only. No a11y window walk, no UsageStats, no pin probe.
            scheduleNext(300000L);
            return;
        }
        if (idleNoTarget) {
            idleNoTarget = false;
            Log.i(TAG, "poll resumed: an app is being monitored again");
        }
        // v70.35: stuck-state watchdog. has_snap means "we modified the system and
        // never undid it". With no target tracked any more (inTarget=false) the owner
        // of that change is gone — killed process, force-stop, reboot, or the detector
        // went blind (a11y unbound). Nothing else would ever clear the reverse colour,
        // so clear it here after a short grace period (avoids flicker mid-launch).
        if (!ForegroundTracker.isInTarget()
                && Prefs.get(this).getBoolean(Prefs.KEY_HAS_SNAP, false)
                && ScreenGate.allowed(this)) {
            long nowMs = System.currentTimeMillis();
            if (stuckSinceMs == 0L) {
                stuckSinceMs = nowMs;
            } else if (nowMs - stuckSinceMs > 3000L) {
                Log.w(TAG, "stuck state: has_snap set but no target tracked — restoring");
                try { SettingsController.applyNormalState(this); }
                catch (Throwable t) { Log.w(TAG, "stuck-state restore error: " + t.getMessage()); }
                stuckSinceMs = 0L;
            }
        } else {
            stuckSinceMs = 0L;
        }
        long delay;

        // "Fix app on top" / screen pinning is a lock-task mode. There is no
        // public broadcast, so this one cheap binder call is part of every
        // tick, including paused ticks, to notice unpinning promptly.
        boolean pinned = PinGate.pinned(this);
        if (pinned) {
            if (PinGate.consumeEntered()) {
                // Last useful sample: apply the pinned app's state once, then
                // freeze. ScreenGate still allows reading the live window.
                try { pollOnce(this); }
                catch (Throwable t) { Log.w(TAG, "pin-entry reconcile error: " + t.getMessage()); }
            }
            String why = PinGate.status();
            if (!why.equals(lastPauseReason)) {
                Log.i(TAG, "poll paused: " + why + " (state frozen, only cheap pin check runs)");
                lastPauseReason = why;
            }
            // No UsageStats query, no window walk, no settings write.
            delay = POLL_PINNED_MS;
        } else if (IdleGate.stopNow(this)) {
            // v33: while paused, still sample the MRU package cheaply. If it
            // changed, the user clearly did something (opened/switched/closed an
            // app) even when no touch event is deliverable — resume at once.
            // This is the backstop that makes idle-stop safe.
            boolean resumed = resumeIfTopChanged(this);
            delay = resumed ? POLL_FAST_MS : POLL_IDLE_STOP_MS;
        } else if (ScreenGate.allowed(this)) {
            if (lastPauseReason != null) {
                Log.i(TAG, "poll resumed (" + lastPauseReason + " -> ACTIVE)");
                lastPauseReason = null;
            }
            try { pollOnce(this); }
            catch (Throwable t) { Log.w(TAG, "poll error: " + t.getMessage()); }
            // v34: while the two sources disagree (app is mid-launch / mid-close,
            // UsageStats already flipped but the window has not taken focus yet)
            // poll fast instead of waiting a full second. This is what makes
            // detection feel instant again without re-introducing the launch
            // flash: the decision is still only applied when the evidence agrees
            // (or after one short hold).
            if (pollUnsettled && fastTicks < FAST_TICKS_MAX) {
                fastTicks++;
                delay = POLL_FAST_MS;
            } else {
                fastTicks = 0;
                delay = POLL_ACTIVE_MS;
            }
        } else {
            String why = ScreenGate.reason(this);
            // Log on state change only, not on every parked tick.
            if (!why.equals(lastPauseReason)) {
                lastPauseReason = why;
                Log.i(TAG, "poll parked: " + why
                        + " — no timer, zero wakeups until screen-on/unlock/a11y event");
            }
            // No UsageStats query, no accessibility window walk, no settings write,
            // and no reschedule: the gate's own broadcast is what re-arms this.
            return;
        }
        // v70.28 (user choice A): the 60 s heartbeat is gone for good. It was
        // the only caller of ScreenGate.reason() / Prefs.idleStop() from this
        // loop, so each minute of polling now costs zero extra pref reads and
        // zero extra binder calls. Diagnostics are the state-transition lines
        // only: poll stopped / poll resumed / poll paused / poll parked.
        scheduleNext(delay);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        instance = null;
        ScreenGate.setOnGateChange(null);
        PinGate.setOnChange(null);
        ScheduledFuture<?> f = pending.getAndSet(null);
        if (f != null) f.cancel(false);
        executor.shutdownNow();
        ScreenGate.unregister(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    /** Query the most recently foregrounded package. */
    static void pollOnce(Context c) {
        if (!Prefs.enabled(c)) return;
        // v23: finish a pending unlock restore (retry the active window until the
        // real top is readable). Runs before detection so a close in the unlock
        // gap cannot race a not-yet-applied restore.
        ForegroundTracker.onWatcherTick(c);
        if (!hasUsageAccess(c)) {
            // v33: PACKAGE_USAGE_STATS is a signature|privileged permission, so
            // checkSelfPermission() returns DENIED even when the user granted
            // "Usage access" (an AppOps). On the user-build HMD that early
            // return made every single tick a no-op: zero detection, zero logs.
            // Ask the AppOps state instead, and never hard-stop here anyway.
            if (!usageDeniedLogged) {
                usageDeniedLogged = true;
                Log.w(TAG, "usage access blocked (appops) — accessibility path only");
            }
        }
        UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return;
        long now = System.currentTimeMillis();

        // ===== v31: sample evidence first, decide once =====
        // Two independent PACKAGE-level sources, both read before any decision:
        //  - UsageStats "most recently used package"  (MacroDroid parity, v28)
        //  - the accessibility FOCUSED + VISIBLE window (v25/v26)
        // They also qualify the BG ("left the top") signal: per-ACTIVITY
        // PAUSED/STOPPED is NOT proof the app left the screen. devmanager
        // relaunches SplashmksActivity -> MainmksActivity and emits
        // PAUSED/STOPPED for the old activity while the package stays on top
        // (usagestats 2026-11-27 16:46:18 / 16:46:22-23). Treating that as an
        // exit made detection look random.
        String usageTop = mruPackage(usm, now);
        if (usageTop == null) {
            // v29: never go blind if the bucket query yields nothing.
            usageTop = lastResumedPackage(usm, now, 600000L);
            if (usageTop != null) Log.i(TAG, "usageTop (event fallback) = " + usageTop);
        }
        String active = TriggerAccessibilityService.activeWindowPackage();
        if (active == null && !ForegroundTracker.isAccessibilityBound() && !a11yMissingLogged) {
            a11yMissingLogged = true;
            Log.w(TAG, "accessibility service NOT bound — detection is usage-stats only;"
                    + " a recents-card return can be late or missed. Re-enable it in"
                    + " Settings > Accessibility (Android disables it on every app update)");
        }
        if (active != null && !active.equals(lastActivePkg)) {
            lastActivePkg = active;
            Log.i(TAG, "active window -> " + active);
        }
        boolean targetByUsage = usageTop != null && ForegroundTracker.isTarget(c, usageTop);
        boolean targetByActive = active != null && ForegroundTracker.isTarget(c, active);
        if (!targetByUsage && targetByActive && freshTargetFg(c, now - 2500L)) {
            // v31: a live focused target window PLUS a target RESUMED event from
            // the last 2.5 s = the app is really opening. Do not wait for the
            // 1.5 s UsageStats bucket to catch up (that lag was the "close is
            // slow / open is flaky" feel). A residual recents card produces no
            // new RESUMED event, so this cannot re-light a closed app.
            targetByUsage = true;
            usageTop = active;
            Log.i(TAG, "ENTER by fresh FG event: " + active);
        }
        if (!targetByUsage && targetByActive && ForegroundTracker.overviewWasOnTop()) {
            // v70.36 — THE RECENTS-RETURN FIX.
            // Tapping a recents card resumes an activity that was only paused, and
            // the HMD does not bump its lastTimeUsed for that (measured 1265:
            // usage stayed com.android.launcher3 the whole time). The old code then
            // demanded 1500 ms of sustained focus before believing the app was
            // really back: MARK -> write took 3187 ms, versus 462 ms on launch and
            // 459 ms going to recents.
            // A residual recents CARD is never FOCUSED (v25/v40), and we only get
            // here when a previous tick really saw the overview surface focused,
            // so a focused+visible target window now IS the user returning.
            targetByUsage = true;
            usageTop = active;
            Log.i(TAG, "ENTER by overview-return: " + active);
        }
        // Two live sources agree the target is on screen right now.
        boolean strong = targetByUsage && targetByActive;
        // v38: is the FOCUSED window a launcher / recents / search surface?
        boolean activeOverview = active != null && isOverviewSurface(active);
        // v70.36: this is a LIVE window read, not an event — the only trustworthy
        // proof that the user really is sitting on the launcher / recents panel.
        // It is the licence for the fast return path below.
        if (activeOverview) ForegroundTracker.noteOverviewOnTop();
        pollUnsettled = false;

        // Target "left the top": a target package whose LATEST lifecycle event
        // is a background one (freshTargetBg filters intra-app churn).
        FocusEvent gone = freshTargetBg(c, usm, now);
        if (gone != null && gone.timeStamp > lastBgConsumedMs) {
            // v30: one BG event must be consumed exactly ONCE. Without this
            // watermark the same event was re-read on every 1.5 s tick (it stays
            // inside the 20 s query window) and starved the decision path.
            lastBgConsumedMs = gone.timeStamp;
            if (strong) {
                // Stale / close-animation BG while both live sources still show
                // the target: turning inversion off here would just flash.
                Log.i(TAG, "BG ignored (target still on top): " + gone.pkg + " @" + gone.timeStamp);
            } else {
                Log.i(TAG, "target left top: BG " + gone.pkg + " @" + gone.timeStamp);
                enterHoldTicks = 0;
                enterHoldSinceMs = 0L;
                ForegroundTracker.onTargetGone(c, "usagestats BG " + gone.pkg, gone.timeStamp);
                return;
            }
        }

        String decision = null;
        if (activeOverview) {
            // v38 — THE FIX for "the desktop stays inverted".
            // The FOCUSED window is the launcher/recents surface: the user is
            // demonstrably NOT inside a target app, and that live observation must
            // outrank UsageStats. On the HMD (Android 15) the launcher never bumps
            // lastTimeUsed, so the MRU stayed com.unionpay forever; the old "after
            // one hold tick, trust UsageStats anyway" rule then produced an endless
            // 400 ms ENTER/EXIT loop with inversion ON while sitting on the desktop.
            decision = active;
            if (targetByUsage && freshTargetFg(c, now - 2500L)) {
                // …unless a target genuinely RESUMED moments ago and its window has
                // simply not taken focus yet (launch lag). A stale MRU produces no
                // new RESUMED event, so this cannot resurrect the HMD loop.
                decision = usageTop;
                Log.i(TAG, "ENTER on fresh FG despite active=" + active);
            }
            enterHoldTicks = 0;
            enterHoldSinceMs = 0L;
        } else if (active != null && !targetByActive) {
            // Another real app (or a different target) holds focus -> it wins.
            decision = active;
            enterHoldTicks = 0;
            enterHoldSinceMs = 0L;
        } else if (targetByActive) {
            // A focused, visible TARGET window wants ENTER, but a residual recents
            // card looks identical, so demand corroboration: UsageStats agreeing, or
            // a target RESUMED event fresh enough that targetByUsage was set above.
            if (ForegroundTracker.isInTarget()) {
                // v70.36: the desired state is already applied — never run the
                // corroboration hold here. It used to burn a 400 ms fast burst for
                // ever while UsageStats lagged (4 "ENTER held" lines per ~2 s,
                // each with a window walk + a UsageStats query, for as long as the
                // app stayed on top).
                enterHoldTicks = 0;
                enterHoldSinceMs = 0L;
                return;
            }
            if (targetByUsage) {
                decision = active;
                enterHoldTicks = 0;
                enterHoldSinceMs = 0L;
            } else {
                // v40: a recents CARD is active but never FOCUSED (v25: the focused
                // window there is the launcher), so "focused + visible target window
                // that stays that way" is real user-visible foreground. HMD proved a
                // usage lag long enough to outlive the fast burst: returning from
                // recents gave active=cn.cj.pe / usage=com.android.launcher3 for ~3 s,
                // the v38 DENY then left the app on screen WITHOUT inversion
                // (logcat 18:33:08-18:33:09: held #1..#4 -> denied).
                if (enterHoldSinceMs == 0L) enterHoldSinceMs = now;
                long held = now - enterHoldSinceMs;
                if (held >= ENTER_SUSTAIN_MS) {
                    decision = active;
                    enterHoldTicks = 0;
                    enterHoldSinceMs = 0L;
                    Log.i(TAG, "ENTER accepted (focus sustained " + held + "ms, usage="
                            + usageTop + ")");
                } else if (enterHoldTicks < FAST_TICKS_MAX) {
                    enterHoldTicks++;
                    pollUnsettled = true;              // short burst: watch it settle
                    Log.i(TAG, "ENTER held #" + enterHoldTicks + ": active=" + active
                            + " not corroborated by usage=" + usageTop);
                    return;
                } else {
                    // Burst used up but the focus is still there: keep waiting at the
                    // normal cadence instead of denying a foreground app outright.
                    Log.i(TAG, "ENTER pending (focus held " + held + "ms): active=" + active
                            + " usage=" + usageTop);
                    return;
                }
            }
        } else {
            // No usable window info at all -> UsageStats is the only source. This is
            // exactly what MacroDroid does (and the only thing it does).
            // v70.37: with the accessibility service unbound (Android disables it on
            // every APK update!) getLastTimeUsed is not just late, it is out of
            // order: measured on HMD Skyline, a recents-card return updated the
            // target only 7.7 s later and the bucket then flipped back to
            // launcher3, so the state came ON and went OFF again. Read the EVENT
            // timeline instead, and demand proof before believing an exit.
            String freshTarget = freshTargetResumePkg(c, usm, now,
                    Math.max(now - 2500L, lastBgConsumedMs));
            boolean targetResumedNewest = freshTarget != null;
            decision = usageTop;
            if (targetResumedNewest && (decision == null || !ForegroundTracker.isTarget(c, decision))) {
                decision = freshTarget;   // bucket is stale, the events say the target is back
                Log.i(TAG, "usage-only ENTER from event: " + freshTarget + " (bucket=" + usageTop + ")");
                exitHoldTicks = 0;
            } else if (!targetResumedNewest && ForegroundTracker.isInTarget()
                    && (decision == null || !ForegroundTracker.isTarget(c, decision))) {
                // With no window info, "somebody else is on top" from the bucket alone
                // is NOT proof: on HMD the bucket flips to launcher3 right after a
                // recents return (and the launcher's own RESUME lands *after* the
                // app's). Wait for the real evidence — a target BG event, which the
                // block above consumes. The cap is only a safety valve.
                if (exitHoldTicks < EXIT_HOLD_MAX) {
                    exitHoldTicks++;
                    if (exitHoldTicks == 1) {
                        Log.i(TAG, "usage-only EXIT waiting for BG evidence (bucket=" + usageTop + ")");
                    }
                    return;
                }
                Log.w(TAG, "usage-only EXIT forced after " + exitHoldTicks
                        + " ticks with no BG evidence (bucket=" + usageTop + ")");
                exitHoldTicks = 0;
            } else {
                exitHoldTicks = 0;
            }
            pollUnsettled = decision != null && targetByUsage != targetByActive;
        }
        if (decision != null) {
            if (!decision.equals(lastDecisionPkg)) {
                lastDecisionPkg = decision;
                Log.i(TAG, "top -> " + decision + " (usage=" + usageTop + " active=" + active
                        + (strong ? " STRONG" : "") + ")");
            }
            ForegroundTracker.reconcile(c, decision, strong);
        } else if (!"<null>".equals(lastDecisionPkg)) {
            lastDecisionPkg = "<null>";
            Log.w(TAG, "top unreadable (usage and active both null) - state kept");
        }
        // v28: top is decided purely by UsageStats mruPackage above (MacroDroid
        // style). The old lastFocusEvent / lastTimeUsed fallbacks are removed:
        // they were the source of the residual-card false re-ENTER.
    }

    /**
     * v33: usage-access check that actually works on a user build. The
     * PACKAGE_USAGE_STATS permission can never be "granted" to a normal app
     * (signature|privileged), yet the AppOps "usage access" toggle is what really
     * gates queryUsageStats(). checkSelfPermission() therefore lies — it returned
     * DENIED on the HMD while appops said allow, and pollOnce() returned at once
     * on every tick, so nothing at all was detected.
     */
    private static boolean hasUsageAccess(Context c) {
        try {
            android.app.AppOpsManager ao =
                    (android.app.AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            if (ao == null) return true;
            int mode = ao.checkOpNoThrow("android:get_usage_stats",
                    android.os.Process.myUid(), c.getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return true;   // fail open: each query is guarded on its own
        }
    }

    /**
     * v28/v29: MacroDroid-style top package = the one with the greatest
     * lastTimeUsed (getLastTimeUsed), excluding Google search/searchbox which
     * MacroDroid also filters. Returns null when no data.
     *
     * v29 FIX: queryUsageStats() only returns buckets whose beginTime falls
     * inside [begin, end]. A 60 s window therefore returns an EMPTY list (the
     * daily bucket starts at midnight), so v28 detected absolutely nothing.
     * Ask for a full day instead — max(getLastTimeUsed()) is unaffected by the
     * wider window (MacroDroid also queries INTERVAL_DAILY).
     */
    private static String mruPackage(UsageStatsManager usm, long now) {
        java.util.List<android.app.usage.UsageStats> stats;
        try {
            stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 25 * 3600_000L, now);
        } catch (Throwable t) {
            Log.w(TAG, "queryUsageStats failed: " + t.getMessage());
            return null;
        }
        if (!probed) {
            probed = true;
            java.util.List<android.app.usage.UsageStats> s60 = usm.queryUsageStats(
                    UsageStatsManager.INTERVAL_BEST, now - 60000L, now);
            Log.i(TAG, "usage probe: 60s-window=" + (s60 == null ? -1 : s60.size())
                    + " buckets, 25h-window=" + (stats == null ? -1 : stats.size()) + " buckets");
        }
        if (stats == null || stats.isEmpty()) return null;
        long latest = -1L;
        String top = null;
        for (android.app.usage.UsageStats s : stats) {
            String p = s.getPackageName();
            if (p == null || p.equals("com.google.android.googlequicksearchbox")) continue;
            if (s.getLastTimeUsed() > latest) {
                latest = s.getLastTimeUsed();
                top = p;
            }
        }
        return top;
    }

    /**
     * v29: newest ACTIVITY_RESUMED / MOVE_TO_FOREGROUND package in the window.
     * Used only when the UsageStats bucket query comes back empty, so detection
     * can never silently stop working.
     */
    private static String lastResumedPackage(UsageStatsManager usm, long now, long windowMs) {
        UsageEvents events;
        try {
            events = usm.queryEvents(now - windowMs, now);
        } catch (Throwable t) {
            Log.w(TAG, "queryEvents failed: " + t.getMessage());
            return null;
        }
        if (events == null) return null;
        UsageEvents.Event e = new UsageEvents.Event();
        String last = null;
        long lastTs = 0L;
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int t = e.getEventType();
            if (t != UsageEvents.Event.ACTIVITY_RESUMED
                    && t != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
            if (e.getTimeStamp() >= lastTs) {
                lastTs = e.getTimeStamp();
                last = e.getPackageName();
            }
        }
        return last;
    }

    /**
     * v70.39: newest RESUMED event belonging to a CONFIGURED TARGET, newer than
     * {@code afterMs}. Deliberately not "newest resume overall": when a recents
     * card is tapped the launcher activity resumes *after* the app, so the newest
     * event of all is the launcher — which made the usage-only path conclude the
     * target had not come back.
     */
    private static String freshTargetResumePkg(Context c, UsageStatsManager usm,
                                               long now, long afterMs) {
        UsageEvents events;
        try {
            events = usm.queryEvents(now - 6000L, now);
        } catch (Throwable t) {
            Log.w(TAG, "queryEvents(target FG) failed: " + t.getMessage());
            return null;
        }
        if (events == null) return null;
        UsageEvents.Event e = new UsageEvents.Event();
        String best = null;
        long bestTs = afterMs;
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int t = e.getEventType();
            if (t != UsageEvents.Event.ACTIVITY_RESUMED
                    && t != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
            if (e.getTimeStamp() <= bestTs) continue;
            String p = e.getPackageName();
            if (p == null || !ForegroundTracker.isTarget(c, p)) continue;
            bestTs = e.getTimeStamp();
            best = p;
        }
        return best;
    }

    /**
     * v27: true when UsageStats says an overview/home surface is the most
     * recently used package (MacroDroid's getLastTimeUsed ground truth). Used
     * to reject a target-tagged ACTIVE window that is really a residual recents
     * card. Returns false when UsageStats is unavailable/empty so normal
     * active-window reconciliation is never blocked by a data gap.
     */
    private static boolean isOverviewTopByUsage(UsageStatsManager usm, long now) {
        java.util.List<android.app.usage.UsageStats> stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_BEST, now - 60000L, now);
        if (stats == null || stats.isEmpty()) return false;
        long latest = -1L;
        String top = null;
        for (android.app.usage.UsageStats s : stats) {
            if (s.getLastTimeUsed() > latest) {
                latest = s.getLastTimeUsed();
                top = s.getPackageName();
            }
        }
        if (top == null) return false;
        boolean overview = isOverviewSurface(top);
        if (overview) Log.i(TAG, "usage top = " + top + " (overview)");
        return overview;
    }

    /** Fresh BG/PAUSED/STOPPED event for any configured target package. */
    private static FocusEvent freshTargetBg(Context c, UsageStatsManager usm, long now) {
        UsageEvents events;
        try {
            events = usm.queryEvents(now - 20000L, now);
        } catch (Throwable t) {
            Log.w(TAG, "queryEvents(BG) failed: " + t.getMessage());
            return null;
        }
        if (events == null) return null;
        UsageEvents.Event e = new UsageEvents.Event();
        long transition = ForegroundTracker.getLastTransitionMs();
        if (lastBgConsumedMs > transition) transition = lastBgConsumedMs; // v30: never re-read
        // v31: group by PACKAGE and compare the LATEST lifecycle event. A single
        // PAUSED/STOPPED only means "this activity left"; if a RESUMED for the
        // same package came after it, the app is still in the foreground. This
        // is exactly devmanager's SplashActivity -> MainActivity transition
        // (Splash RESUMED 16:46:20, Main RESUMED 16:46:22, Splash STOPPED
        // 16:46:23) which used to be mis-read as "target closed".
        java.util.HashMap<String, long[]> life = new java.util.HashMap<>();
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int t = e.getEventType();
            boolean fg = (t == UsageEvents.Event.MOVE_TO_FOREGROUND
                    || t == UsageEvents.Event.ACTIVITY_RESUMED);
            boolean bg = (t == UsageEvents.Event.MOVE_TO_BACKGROUND
                    || t == UsageEvents.Event.ACTIVITY_PAUSED
                    || t == UsageEvents.Event.ACTIVITY_STOPPED);
            if (!fg && !bg) continue;
            String p = e.getPackageName();
            if (p == null || !ForegroundTracker.isTarget(c, p)) continue;
            long[] v = life.get(p);
            if (v == null) { v = new long[]{0L, 0L}; life.put(p, v); }
            if (fg) { if (e.getTimeStamp() > v[1]) v[1] = e.getTimeStamp(); }
            else if (e.getTimeStamp() > v[0]) v[0] = e.getTimeStamp();
        }
        FocusEvent last = null;
        for (java.util.Map.Entry<String, long[]> en : life.entrySet()) {
            long bgTs = en.getValue()[0];
            long fgTs = en.getValue()[1];
            if (bgTs <= fgTs) continue;        // newest lifecycle event is a resume
            if (bgTs <= transition) continue;  // already consumed / before watermark
            if (last == null || bgTs > last.timeStamp) {
                last = new FocusEvent(en.getKey(), bgTs, true, "BG");
            }
        }
        return last;
    }

    /**
     * v21: positive proof that the user really re-opened a target: a fresh
     * FG/RESUMED event for a configured target newer than {@code afterMs}.
     * Unlike the active-window snapshot this cannot be produced by a dying
     * window's stale animation or a SystemUI "drop area" surface.
     */
    static boolean freshTargetFg(Context c, long afterMs) {
        if (!Prefs.enabled(c)) return false;
        if (!hasUsageAccess(c)) return false;   // v33: appops, not checkSelfPermission
        UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return false;
        long now = System.currentTimeMillis();
        UsageEvents events;
        try {
            events = usm.queryEvents(now - 5000L, now);
        } catch (Throwable t) {
            Log.w(TAG, "queryEvents(FG) failed: " + t.getMessage());
            return false;
        }
        if (events == null) return false;
        UsageEvents.Event e = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int t = e.getEventType();
            boolean fg = (t == UsageEvents.Event.MOVE_TO_FOREGROUND
                    || t == UsageEvents.Event.ACTIVITY_RESUMED);
            if (fg && e.getTimeStamp() > afterMs
                    && ForegroundTracker.isTarget(c, e.getPackageName())) {
                return true;
            }
        }
        return false;
    }

    /** Most recent foreground OR background activity event. */
    private static FocusEvent lastFocusEvent(UsageStatsManager usm, long now) {
        UsageEvents events = usm.queryEvents(now - 20000L, now);
        if (events == null) return null;
        UsageEvents.Event e = new UsageEvents.Event();
        FocusEvent last = null;
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int t = e.getEventType();
            boolean fg = (t == UsageEvents.Event.MOVE_TO_FOREGROUND
                    || t == UsageEvents.Event.ACTIVITY_RESUMED);
            boolean bg = (t == UsageEvents.Event.MOVE_TO_BACKGROUND
                    || t == UsageEvents.Event.ACTIVITY_PAUSED
                    || t == UsageEvents.Event.ACTIVITY_STOPPED);
            if (fg || bg) {
                last = new FocusEvent(e.getPackageName(), e.getTimeStamp(), bg,
                        fg ? "FG" : "BG");
            }
        }
        return last;
    }

    /** Most-recently-used package excluding one (and this app itself). */
    private static String topExcept(UsageStatsManager usm, long now, String exclude) {
        java.util.List<android.app.usage.UsageStats> stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_BEST, now - 60000L, now);
        if (stats == null) return null;
        long latest = -1L;
        String top = null;
        for (android.app.usage.UsageStats s : stats) {
            String p = s.getPackageName();
            if (p.equals(exclude) || p.equals("com.example.apptrigger")) continue;
            if (s.getLastTimeUsed() > latest) { latest = s.getLastTimeUsed(); top = p; }
        }
        return top;
    }

    private static boolean isOverviewSurface(String pkg) {
        if (pkg == null) return true;
        return pkg.equals("com.android.systemui")
                || pkg.contains("launcher3")
                || pkg.contains("searchlauncher")
                || pkg.contains("launcher")
                || pkg.equals("com.google.android.googlequicksearchbox");
    }

    private static final class FocusEvent {
        final String pkg;
        final long timeStamp;
        final boolean paused;
        final String kind;
        FocusEvent(String pkg, long timeStamp, boolean paused, String kind) {
            this.pkg = pkg; this.timeStamp = timeStamp; this.paused = paused; this.kind = kind;
        }
    }

    private void startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "AppTrigger watcher", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Intent pi = new Intent(this, ConfigActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getActivity(this, 0, pi, flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("AppTrigger is watching")
                .setContentText("Monitoring foreground app to toggle dark mode / reverse color")
                .setContentIntent(pending)
                .setOngoing(true)
                .build();
        startForeground(1001, n);
    }

    public static void start(Context c) {
        Intent i = new Intent(c, ForegroundWatcherService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    public static void stop(Context c) {
        c.stopService(new Intent(c, ForegroundWatcherService.class));
    }

    /** True while the watcher service instance is alive (for the UI switch). */
    public static boolean isRunning() {
        return instance != null;
    }

    /** v33: cheap 4 s MRU probe while the idle gate has detection paused. */
    private static String idleBaselinePkg = null;
    private static long idleBaselineMs = 0L;

    private boolean resumeIfTopChanged(Context c) {
        long now = System.currentTimeMillis();
        if (now - idleBaselineMs < 4000L) return false;
        idleBaselineMs = now;
        UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return false;
        String top = mruPackage(usm, now);
        if (top == null) return false;
        if (idleBaselinePkg == null) { idleBaselinePkg = top; return false; }
        if (!top.equals(idleBaselinePkg)) {
            Log.i(TAG, "idle-stop resume: top " + idleBaselinePkg + " -> " + top);
            idleBaselinePkg = top;
            IdleGate.noteInteraction();
            return true;
        }
        return false;
    }
}
