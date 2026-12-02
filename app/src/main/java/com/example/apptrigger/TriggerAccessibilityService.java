package com.example.apptrigger;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.util.Log;

import java.util.List;

/**
 * Primary detection path (event driven, mirrors MacroDroid's
 * MacroDroidAccessibilityServiceJellyBean.onAccessibilityEvent).
 * Listens for window state changes and reports the owning package.
 */
public class TriggerAccessibilityService extends AccessibilityService {
    private static final String TAG = "TriggerAccSvc";
    private static volatile TriggerAccessibilityService instance;
    /** v43 debug: last (eventType/package) logged, to keep logcat readable. */
    /**
     * v70.29 (light resources): compared as (int, CharSequence) instead of a
     * freshly built "type/package" String on every event.
     */
    private static int lastEvtType = -1;
    private static String lastEvtPkg;

    /** TYPE_WINDOWS_CHANGED can arrive in bursts; coalesce into one wake-up. */
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable windowsChanged = new Runnable() {
        @Override public void run() {
            ForegroundWatcherService.kick(0L);
        }
    };
    /** Touch bursts (scrolls) also coalesce; only used when the idle gate is on. */
    private final Runnable interactionKick = new Runnable() {
        @Override public void run() {
            ForegroundWatcherService.kick(0L);
        }
    };

    /**
     * Ground truth for "which app currently has focus", polled by the watcher.
     * Window-state events do NOT fire on split-screen focus changes, so this is
     * the only reliable public source for that case.
     */
    public static String activeWindowPackage() {
        TriggerAccessibilityService s = instance;
        if (s == null) return null;
        if (!ScreenGate.allowed(s)) return null;
        String result = null;
        try {
            // Prefer the window flagged active (API 30+); in split screen this is
            // the pane the user is interacting with. Recycle every window/node:
            // this runs on every active poll, leaking them is a memory drain.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                List<AccessibilityWindowInfo> windows = s.getWindows();
                if (windows != null) {
                    try {
                        // v25: prefer the FOCUSED window, not merely the first
                        // ACTIVE one. On the HMD Skyline the recents panel and a
                        // closing app's translucent card can both be "active";
                        // iterating active windows returned the card's package
                        // (edoor) even while the user saw the launcher/recents.
                        // dumpsys accessibility confirmed only the recents panel
                        // had focused=true. Two passes: focused first, then any
                        // active window as fallback.
                        for (boolean focusedPass : new boolean[]{true, false}) {
                            for (AccessibilityWindowInfo w : windows) {
                                if (w == null || !w.isActive()) continue;
                                if (focusedPass && !w.isFocused()) continue;
                                AccessibilityNodeInfo root = w.getRoot();
                                if (root != null) {
                                    try {
                                        // v26: skip windows the user cannot see.
                                        // The closing app's translucent card stays
                                        // active but isVisibleToUser()==false
                                        // (dumpsys: isOnScreen=false) — trusting it
                                        // re-ENTERed inversion after swipe-to-desk.
                                        if (!root.isVisibleToUser()) continue;
                                        CharSequence name = root.getPackageName();
                                        if (name != null && name.length() > 0) {
                                            result = name.toString();
                                            break;
                                        }
                                    } finally {
                                        root.recycle();
                                    }
                                }
                            }
                            if (result != null) break;
                        }
                    } finally {
                        for (AccessibilityWindowInfo w : windows) {
                            if (w != null) w.recycle();
                        }
                    }
                    if (result != null) return result;
                }
            }
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            if (root != null) {
                try {
                    if (root.isVisibleToUser()) {   // v26: ignore off-screen card
                        CharSequence name = root.getPackageName();
                        if (name != null && name.length() > 0) result = name.toString();
                    }
                } finally {
                    root.recycle();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "activeWindowPackage: " + t.getMessage());
        }
        return result;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        // v43 debug: one line per (type, package) change — it makes the "is the
        // service even receiving events" question answerable from logcat.
        // v70.29 (light resources): this runs on EVERY event, so the comparison
        // must not allocate. Compare the int and the CharSequence first; the
        // String is only built on the rare line that actually prints.
        CharSequence pkgCs = event.getPackageName();
        boolean samePkg = (pkgCs == null) ? (lastEvtPkg == null) : pkgCs.equals(lastEvtPkg);
        if (type != lastEvtType || !samePkg) {
            lastEvtType = type;
            lastEvtPkg = pkgCs == null ? null : pkgCs.toString();
            Log.i(TAG, "evt " + type + "/" + (pkgCs == null ? "null" : pkgCs));
        }
        // v33: ANY accessibility event is proof the device is in use. Some builds
        // (HMD Skyline / Android 15) deliver no TYPE_TOUCH_INTERACTION_* nor
        // TYPE_VIEW_* at all, so the idle gate's only heartbeat was the first
        // tick — it then paused detection 10 s later and NEVER resumed. Counting
        // window events keeps the gate honest, and IdleGate fails open when even
        // these never arrive.
        IdleGate.noteInteraction();
        // Any real user input keeps the optional idle gate alive. Record it
        // BEFORE the pin/screen gates so touch always refreshes the timer.
        if (isInteraction(type)) {
            if (Prefs.idleStop(this)) {
                handler.removeCallbacks(interactionKick);
                handler.postDelayed(interactionKick, 100L);
            }
        }
        // v56: SmartDark one-tap. Only active while a request is in flight (user
        // pressed the button), so this is a two-field check on the hot path. Placed
        // before the pin/screen gates on purpose: the dev-options screen must still be
        // clickable when the user is staring at it.
        // v67: WiFi tile one-tap (only while a tile request is in flight).
        try { WifiOneTap.onA11yEvent(this); } catch (Throwable t) {
            Log.w(TAG, "wifi one-tap event failed: " + t);
        }
        // v69: WiFi ON via SystemUI's Internet tile -> wifi_toggle (no dialog).
        try { WifiViaInternet.onA11yEvent(this); } catch (Throwable t) {
            Log.w(TAG, "wifi-via-internet event failed: " + t);
        }
        try {
            SmartDark.onA11yEvent(this, event.getPackageName() == null
                    ? null : event.getPackageName().toString());
        } catch (Throwable t) {
            Log.w(TAG, "smartdark event failed: " + t);
        }
        // App fixed/pinned on top: freeze all detection. This call also notices
        // unpinning (there is no public pin broadcast) and wakes the watcher.
        if (PinGate.pinned(this)) return;
        // Screen off / lock screen: freeze. No window walk, no settings write.
        if (!ScreenGate.allowed(this)) return;

        // v43: independent feature — auto-click the system installer dialogs used by
        // 应用宝's batch update. Runs before (and regardless of) the target-app state
        // machine: the installer is not a target, so it never affects ACTIVE/INACTIVE.
        // v47: only TYPE_WINDOW_STATE_CHANGED carries a meaningful class name (for an
        // Activity window it is the Activity, e.g. PackageInstallerActivity). For
        // content-changed events the same call returns the SOURCE's view class
        // (measured: android.widget.ScrollView), which would poison the discriminator.
        AutoClicker.onEvent(this, event.getPackageName() == null
                ? null : event.getPackageName().toString(),
                type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.getClassName() != null
                        ? event.getClassName().toString() : null);

        // System windows changed (new/removed/resized/layer or active change).
        // The event's own package is SystemUI, not the focused app, so wake the
        // watcher and let it read the ACTIVE window on its worker thread.
        // Bursts are coalesced to one wake-up 150 ms later.
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            handler.removeCallbacks(windowsChanged);
            handler.postDelayed(windowsChanged, 150L);
            return;
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

        CharSequence p = event.getPackageName();
        if (p == null || p.length() == 0) return;
        String pkg = p.toString();

        // v28 (MacroDroid-style): the event's package name is NOT trusted to
        // decide "target is on top" — REA confirmed MacroDroid decides top only
        // via UsageStats.getLastTimeUsed. A target-tagged WINDOW_STATE_CHANGED
        // can come from a residual recents card / closing animation (edoor case),
        // which caused false re-ENTER after swipe-to-desk. So for ENTER we just
        // wake the watcher, which re-checks UsageStats top. For EXIT we still
        // honour overview/home events (reliable "left the top" signal).
        if (isOverviewOrHome(pkg)) {
            ForegroundTracker.onTargetNotOnTop(this, "overview/home surface: " + pkg);
        } else if (isSystemUi(pkg) && ForegroundTracker.isInTarget()) {
            // v39 — THE FLICKER FIX.
            // com.android.systemui owns the status bar, nav bar, gesture hint,
            // screen-decor, shade, toast host… On the HMD (Android 15) every
            // activity/tab switch makes SystemUI re-publish its window state, so
            // a "com.android.systemui" TYPE_WINDOW_STATE_CHANGED is NOT proof the
            // user left the app. Treating it as home/overview produced, every
            // single time: EXIT (inversion OFF) at t, then the next poll saw the
            // real focused window = target and re-ENTERed at t+50 ms -> a visible
            // flash while scrolling / tapping a bottom tab in 139 mail
            // (logcat 18:08:56.250 EXIT -> 18:08:56.303 reconcile).
            // A real home / recents press is still handled: the launcher package
            // fires its own event, and pollOnce() reads the focused window.
            Log.i(TAG, "systemui window event ignored (not a home signal): "
                    + event.getClassName());
        }
        // Event-driven confirmation: don't wait for the next 1.5 s safety tick.
        // The watcher's pollOnce decides ENTER/EXIT from UsageStats ground truth.
        ForegroundWatcherService.kick(0L);
    }

    /** Touch / click / swipe / text input all count as "screen was operated". */
    private static boolean isInteraction(int type) {
        return type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
                || type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END
                || type == AccessibilityEvent.TYPE_VIEW_CLICKED
                || type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
                || type == AccessibilityEvent.TYPE_VIEW_SCROLLED
                || type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED;
    }

    /**
     * v39: ONLY a real launcher/home/overview surface. com.android.systemui was
     * removed here on purpose: it also owns the status bar / nav bar / screen
     * decor / shade, whose window-state events fire on ordinary tab or activity
     * switches and made us EXIT (inversion off) for ~50 ms — the flicker the user
     * saw in 139 mail. Recents-on-SystemUI devices still work: pollOnce() reads
     * the focused window and its isOverviewSurface() covers SystemUI.
     */
    private static boolean isOverviewOrHome(String pkg) {
        if (pkg == null) return false;
        // "launcher" covers com.android.launcher3, com.android.searchlauncher,
        // com.google.android.apps.nexuslauncher and OEM variants.
        return pkg.contains("launcher")
                || pkg.equals("com.android.launcher")
                || pkg.equals("com.google.android.launcher");
    }

    private static boolean isSystemUi(String pkg) {
        return "com.android.systemui".equals(pkg);
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "interrupted");
    }

    /**
     * v43: one-shot click for the "test now" button on the config screen. Returns
     * true when an installer button was actually tapped.
     */
    public static boolean clickInstallerNow() {
        TriggerAccessibilityService s = instance;
        if (s == null) return false;
        return AutoClicker.click(s, true);
    }

    /** v44: re-arm the polling watcher if it did not survive the process restart. */
    private void ensureWatcherRunning() {
        try {
            if (!Prefs.enabled(this)) return;
            if (ForegroundWatcherService.isRunning()) return;
            Log.i(TAG, "watcher not running — starting it from the a11y service");
            ForegroundWatcherService.start(this);
        } catch (Throwable t) {
            Log.w(TAG, "ensureWatcherRunning failed: " + t.getMessage());
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        ScreenGate.register(this);
        instance = this;
        WifiOneTap.bind(this);
        WifiViaInternet.bind(this);
        // v70: resolve the WiFi strategy once the service is up — reads the
        // platform config bool (zero side effects, overlays included) so the
        // tile knows its path before the first click.
        try { WifiMode.detect(this); } catch (Throwable t) {
            Log.w(TAG, "wifi mode detect failed: " + t);
        }
        ForegroundTracker.setAccessibilityBound(true);
        Log.i(TAG, "accessibility service CONNECTED, gate=" + ScreenGate.reason(this));
        // v44: a dialog that was already on screen when we (re)started emits no new
        // event, so pick it up here instead of waiting for one.
        AutoClicker.armIfInstallerUp(this);
        // v44: same reasoning for the watcher itself. After `adb install -r` the
        // process is killed and the accessibility service comes back long before
        // (or instead of) the START_STICKY watcher, which left the screen with no
        // inversion following at all. The accessibility service is always bound
        // when the app is usable, so it is the natural place to re-arm it.
        ensureWatcherRunning();
        // v56: SmartDark lives in a volatile system property, so a reconnect is a good
        // moment to re-assert it. Direct write only — never opens Settings by itself.
        try {
            SmartDark.onServiceReady(this);
        } catch (Throwable t) {
            Log.w(TAG, "smartdark on connect failed: " + t);
        }
    }

    @Override
    public void onDestroy() {
        instance = null;
        handler.removeCallbacks(windowsChanged);
        ForegroundTracker.setAccessibilityBound(false);
        ScreenGate.unregister(this);
        super.onDestroy();
    }
}
