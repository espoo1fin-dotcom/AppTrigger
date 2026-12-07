package com.example.apptrigger;

import android.content.Context;
import android.util.Log;

/**
 * Single source of truth for "which app is in the foreground".
 * Both detection paths funnel through here; the tracker de-duplicates so a
 * setting change only happens on a real target ENTER / EXIT transition.
 */
public final class ForegroundTracker {
    private static final String TAG = "ForegroundTracker";

    private static String lastPkg = null;
    private static boolean inTarget = false;
    // MacroDroid uses EITHER the accessibility path OR the UsageStats path, never
    // both at once. When the accessibility service is bound it is authoritative;
    // the UsageStats poll is then disabled to avoid a re-ENTER race while the
    // target is only visible as a recents card (lastTimeUsed still points at it).
    private static volatile boolean accessibilityBound = false;
    // Timestamp of the last ENTER/EXIT transition, used by the watchdog to avoid
    // undoing a fresh ENTER before UsageStats has recorded the resume event.
    private static volatile long lastTransitionMs = 0L;
    private static volatile long lastEnterMs = 0L;
    private static final long WATCHDOG_GRACE_MS = 3000L;
    // A recents card can emit a *stale* overview/home window event just after the
    // target activity has resumed. Ignore "not on top" signals inside this window.
    private static final long RECENTS_CLOSE_GUARD_MS = 1500L;
    // Mirror guard for the opposite race (v21): after the app really closes, its
    // window keeps emitting stale WINDOW_STATE_CHANGED events and stays "active"
    // during the transition animation. Without this guard those stale signals
    // re-ENTER the target and the user sees inversion flip OFF -> ON -> OFF.
    // Re-entry inside this window requires a genuinely NEW target FG event.
    private static volatile long lastExitMs = 0L;
    // v27: timestamp of ANY exit (including overview/drop-area), used only for
    // the UsageStats cross-check window — not for the hard-close guard.
    private static volatile long lastAnyExitMs = 0L;
    private static final long POST_EXIT_GUARD_MS = 2000L;
    // v70.36: last moment a POLL actually saw the FOCUSED window owned by an
    // overview surface (launcher / recents / SystemUI). Recorded only from a live
    // window read, never from an accessibility event: a swipe-home emits the
    // launcher event while the app window is still focused for the animation, so
    // trusting the event would let us re-ENTER mid-swipe (the old flash bug).
    // A recents CARD is active but never FOCUSED (v25/v40), therefore
    // "overview was focused, now a target window is focused" is a real return.
    private static volatile long overviewOnTopMs = 0L;
    private static final long OVERVIEW_TRUST_MS = 6000L;
    // v23: unlock-restore retry cadence (300 ms via kick, capped by the watcher).
    private static final long UNLOCK_RETRY_MS = 300L;
    // Set when unlock restore is still pending; the watcher retries on its ticks.
    private static volatile long unlockPendingUntilMs = 0L;
    private static final long UNLOCK_PENDING_WINDOW_MS = 2500L;

    private ForegroundTracker() {}

    private static void markTransition() { lastTransitionMs = System.currentTimeMillis(); }
    public static long getLastTransitionMs() { return lastTransitionMs; }
    /** v27: true if an EXIT happened within the last {@code windowMs}. */
    private static long lastExitTime() {
        return lastAnyExitMs > lastExitMs ? lastAnyExitMs : lastExitMs;
    }
    public static boolean recentlyExited(long windowMs) {
        long t = lastExitTime();
        return t > 0L && System.currentTimeMillis() - t < windowMs;
    }
    /** v27: timestamp of the most recent exit, for fresh-FG comparison. */
    public static long getLastAnyExitMs() { return lastExitTime(); }
    public static boolean pastWatchdogGrace() {
        return System.currentTimeMillis() - lastTransitionMs > WATCHDOG_GRACE_MS;
    }

    public static void setAccessibilityBound(boolean bound) { accessibilityBound = bound; }
    public static boolean isAccessibilityBound() { return accessibilityBound; }

    /**
     * v70.36: called by the poll only when the LIVE focused window belongs to an
     * overview surface. This is the licence to skip the UsageStats corroboration
     * hold on the way back — see {@link #overviewWasOnTop()}.
     */
    public static void noteOverviewOnTop() {
        overviewOnTopMs = System.currentTimeMillis();
    }

    /** True if an overview surface held focus moments ago (recents/home return). */
    public static boolean overviewWasOnTop() {
        long t = overviewOnTopMs;
        return t > 0L && System.currentTimeMillis() - t < OVERVIEW_TRUST_MS;
    }

    /**
     * Screen turned off. The lock screen must not inherit the target's
     * inversion: restore normal state once, clear the flag, then freeze.
     */
    public static synchronized void onScreenLocked(Context c) {
        if (!Prefs.enabled(c)) return;
        if (PinGate.pinned(c)) return;   // fixed app on top: keep state frozen
        if (!inTarget) return;
        Log.i(TAG, "screen locked: restore normal (lock screen must not be inverted)");
        lastPkg = null;
        exit(c, "screen locked");
    }

    /** Device unlocked: re-apply target state if it is on top. */
    public static synchronized void onUnlocked(Context c) {
        if (!Prefs.enabled(c)) return;
        if (PinGate.pinned(c)) return;
        // Consume lock-time UsageStats BG events: without this they look "fresh"
        // after unlock and a real close would be confused with the lock exit.
        markTransition();
        // v23: right after USER_PRESENT the accessibility active window is often
        // still null / the previous surface for ~1 s (verified on HMD Skyline:
        // 1/1 only came back at +1.0-1.4 s). Keep a pending window so the watcher
        // retries the restore on each tick until the real top window is readable.
        unlockPendingUntilMs = System.currentTimeMillis() + UNLOCK_PENDING_WINDOW_MS;
        if (!tryRestoreOnUnlock(c)) {
            ForegroundWatcherService.kick(UNLOCK_RETRY_MS);
        }
    }

    /** Called by the watcher each tick; performs a pending unlock restore. */
    public static synchronized void onWatcherTick(Context c) {
        if (unlockPendingUntilMs == 0L) return;
        if (System.currentTimeMillis() > unlockPendingUntilMs) {
            unlockPendingUntilMs = 0L;
            return;
        }
        if (tryRestoreOnUnlock(c)) unlockPendingUntilMs = 0L;
    }

    /** One unlock-restore attempt. True when no further retry is needed. */
    public static synchronized boolean tryRestoreOnUnlock(Context c) {
        if (!Prefs.enabled(c)) return true;
        if (inTarget) return true;                     // already restored
        if (PinGate.pinned(c)) return true;
        if (!ScreenGate.allowed(c)) return false;      // keyguard still up — retry
        String active = TriggerAccessibilityService.activeWindowPackage();
        if (active == null || !isTarget(c, active)) return false; // not readable yet
        Log.i(TAG, "unlock: target on top (" + active + ") -> restore");
        lastPkg = active;
        enter(c);
        return true;
    }

    public static synchronized void onForegroundPackage(Context c, String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        if (!Prefs.enabled(c)) return;

        String previous = lastPkg;
        boolean previouslyInTarget = inTarget;
        lastPkg = pkg;

        // STATE-BASED, not edge-based: the desired state is simply "is the app
        // currently reported on top a target?". We deliberately do NOT de-dup on
        // package name. Returning from recents / regaining split-screen focus can
        // report the SAME package again after an EXIT; that must re-apply START.
        boolean wantTarget = isTarget(c, pkg);
        if (wantTarget == previouslyInTarget) return;  // no log/alloc on the hot path
        Log.i(TAG, "fg " + previous + " -> " + pkg + " want=" + wantTarget);
        if (wantTarget) enter(c);
        else exit(c, pkg);
    }

    private static void enter(Context c) {
        inTarget = true;
        lastEnterMs = System.currentTimeMillis();
        overviewOnTopMs = 0L;   // v70.36: the licence is single-use
        markTransition();
        SettingsController.applyTargetState(c);
    }

    private static void exit(Context c, String why) { exit(c, why, 0L); }

    private static void exit(Context c, String why, long evidenceMs) {
        inTarget = false;
        long nowTs = System.currentTimeMillis();
        lastAnyExitMs = nowTs;   // v27: any exit, incl. overview
        // v22: arm the post-exit guard ONLY on a hard close — a fresh usage-stats
        // BG/STOPPED event for the target (onTargetGone). An overview/drop-area
        // exit (onTargetNotOnTop / reconcile) is deliberately NOT guarded: the
        // recents card showing the target window is a legitimate re-ENTER and the
        // user wants inversion to follow it. The exit reason is the only reliable
        // discriminator — both paths otherwise emit the same stale window events.
        if (why != null && why.startsWith("usagestats BG")) {
            // v31: start the guard at the EVENT time, not at the moment the 1.5 s
            // poll noticed it. Otherwise a genuine re-open RESUMED that lands in
            // that detection gap looked "older than the exit" and ENTER stayed
            // deferred for another 2 s (observed: 3-4 deferrals in a row).
            lastExitMs = (evidenceMs > 0L && evidenceMs <= nowTs) ? evidenceMs : nowTs;
        }
        markTransition();
        Log.i(TAG, "EXIT (" + why + ")");
        SettingsController.applyNormalState(c);
    }

    /**
     * v21 post-exit guard. A close produces BG/overview events and restores normal
     * state, but for a short while the dying window still reports the target as
     * active (and "drop area" / SystemUI surfacesgenerate target-tagged events).
     * Re-entry inside the guard window needs POSITIVE proof: a fresh target FG
     * usage event newer than the EXIT. Real re-open generates one immediately;
     * stale animation events do not.
     */
    private static boolean postExitEnterAllowed(Context c) {
        long sinceExit = System.currentTimeMillis() - lastExitMs;
        if (lastExitMs == 0L || sinceExit >= POST_EXIT_GUARD_MS) return true;
        boolean fresh = ForegroundWatcherService.freshTargetFg(c, lastExitMs);
        if (!fresh) {
            // Re-check shortly instead of waiting for the next 1.5 s tick, so a
            // genuine re-open still feels immediate. Bounded by the guard window.
            ForegroundWatcherService.kick(300L);
        }
        return fresh;
    }

    /**
     * Explicit "target view is gone" signal used by the accessibility path when the
     * recents/overview or home surface takes over (its package is not an app we track).
     */
    public static synchronized void onTargetNotOnTop(Context c, String reason) {
        if (!Prefs.enabled(c)) return;
        if (!inTarget) return;             // nothing to restore
        // Guard against the stale overview event emitted when a recents card is
        // tapped and the target resumes. Without this the ENTER is immediately
        // undone and the user sees "put app back on top = NOK".
        // Only ignore a "not on top" signal inside the guard when the LIVE
        // active window still belongs to a target. A stale recents event is
        // then harmless; a real exit (kill / back / recents dismiss) is applied
        // immediately instead of leaving the screen inverted forever.
        // v36: a launch emits `launcher3` WINDOW_STATE_CHANGED *after* the app has
        // already resumed (the launcher window is still tearing down). Copying
        // that straight to EXIT gave the visible "on -> off -> on" flash: ENTER at
        // t, EXIT at t+0.8 s, ENTER again at t+3 s. The live-window check cannot
        // catch it (the window list already says launcher), so also accept a
        // target RESUMED event around the ENTER as proof the app is opening. The
        // 1 s poll still applies the real state, so a genuine instant close is
        // only delayed by one tick — never stuck.
        if (System.currentTimeMillis() - lastEnterMs < RECENTS_CLOSE_GUARD_MS
                && (stillTargetWindow(c)
                    || ForegroundWatcherService.freshTargetFg(c, lastEnterMs - 1500L))) {
            Log.i(TAG, "onTargetNotOnTop ignored (recents-close guard): " + reason);
            return;
        }
        Log.i(TAG, "onTargetNotOnTop: " + reason);
        lastPkg = null;
        exit(c, reason);
    }

    /**
     * Strong, independent EXIT evidence: a fresh UsageStats BG/PAUSED event for
     * a target package. Bypasses the recents-close guard because the target has
     * demonstrably left the top (e.g. it was killed right after launch).
     */
    public static synchronized void onTargetGone(Context c, String reason) {
        onTargetGone(c, reason, 0L);
    }

    /**
     * @param eventMs timestamp of the BG event that triggered this, so the guard
     *                window starts at the real close instead of at poll time.
     */
    public static synchronized void onTargetGone(Context c, String reason, long eventMs) {
        if (!Prefs.enabled(c)) return;
        if (!inTarget) {
            // v22: an overview/drop-area exit may have run first, but a fresh
            // target BG event is still HARD evidence the app really closed.
            // Arm the guard even though there is no state transition left to
            // apply, so stale window events cannot re-light it afterwards.
            lastExitMs = (eventMs > 0L && eventMs <= System.currentTimeMillis())
                    ? eventMs : System.currentTimeMillis();
            markTransition();   // v30: do not re-consume the same BG event forever
            Log.i(TAG, "onTargetGone (already exited): guard armed — " + reason);
            return;
        }
        Log.i(TAG, "onTargetGone: " + reason);
        lastPkg = null;
        exit(c, reason, eventMs);
    }

    /** True only if the live accessibility window still shows a target app. */
    private static boolean stillTargetWindow(Context c) {
        String active = TriggerAccessibilityService.activeWindowPackage();
        return active != null && isTarget(c, active);
    }

    /** Called when the service/device restarts so we do not trust a stale inTarget flag. */
    public static synchronized void reset(Context c) {
        // v70.35: inTarget is a static field, so a killed process comes back with
        // inTarget=false while the screen may still be inverted. has_snap is the
        // persistent "we changed something and never undid it" marker — trust it
        // too, otherwise a crash / force-stop / reboot leaves reverse colour on
        // forever with nobody left to clear it.
        boolean outstanding = Prefs.get(c).getBoolean(Prefs.KEY_HAS_SNAP, false);
        Log.d(TAG, "reset (inTarget was " + inTarget + ", outstanding=" + outstanding + ")");
        if (inTarget || outstanding) {
            SettingsController.applyNormalState(c);
        }
        inTarget = false;
        overviewOnTopMs = 0L;
        markTransition();
        lastPkg = null;
    }

    public static synchronized boolean isInTarget() { return inTarget; }
    public static synchronized String getLastPkg() { return lastPkg; }

    /**
     * Reconcile desired state against a ground-truth "current focused/top package".
     * Unlike the event callbacks this is idempotent and has no package de-dup, so it
     * fixes a stuck state after missed/coalesced window events (recents-card return)
     * and handles split-screen focus changes where the SAME package can reappear.
     */
    public static synchronized void reconcile(Context c, String currentFocusedPkg) {
        reconcile(c, currentFocusedPkg, false);
    }

    /**
     * @param strongEvidence two independent live sources (UsageStats top AND the
     *     focused visible accessibility window) both say this package is on
     *     screen right now. Such an ENTER must not be delayed by the post-exit
     *     guard: the guard only exists to filter stale animation/window events,
     *     and two agreeing live sources are not stale. v31 — without this a
     *     quick home -> re-open produced "ENTER deferred" 3-4 ticks in a row
     *     (3-6 s with no inversion), which felt like random detection.
     */
    public static synchronized void reconcile(Context c, String currentFocusedPkg, boolean strongEvidence) {
        if (currentFocusedPkg == null || currentFocusedPkg.isEmpty()) return;
        if (!Prefs.enabled(c)) return;
        boolean wantTarget = isTarget(c, currentFocusedPkg);
        if (wantTarget == inTarget) return;
        // v21: block stale re-ENTER during the close transition. A genuine
        // re-open has a fresh FG event and passes; a dying-window / drop-area
        // event does not. EXIT is never blocked (only ENTER is guarded).
        if (wantTarget && !strongEvidence && !postExitEnterAllowed(c)) {
            Log.i(TAG, "ENTER deferred (post-exit guard): " + currentFocusedPkg);
            return;
        }
        // A stale overview/home event can arrive right after a recents-card tap;
        // ignore it so the fresh START is not immediately undone.
        if (!wantTarget && System.currentTimeMillis() - lastEnterMs < RECENTS_CLOSE_GUARD_MS
                && stillTargetWindow(c)) {
            Log.i(TAG, "reconcile EXIT ignored (recents-close guard): " + currentFocusedPkg);
            return;
        }
        lastPkg = currentFocusedPkg;
        Log.i(TAG, "reconcile " + currentFocusedPkg + " want=" + wantTarget
                + " (was inTarget=" + inTarget + ")");
        if (wantTarget) enter(c);
        else exit(c, currentFocusedPkg);
    }

    /** Comma-separated package list, exact match (trimmed). */
    public static boolean isTarget(Context c, String pkg) {
        if (pkg == null) return false;
        String[] parts = Prefs.targets(c).split(",");
        for (String p : parts) {
            if (p == null) continue;
            if (pkg.equals(p.trim())) return true;
        }
        return false;
    }
}
