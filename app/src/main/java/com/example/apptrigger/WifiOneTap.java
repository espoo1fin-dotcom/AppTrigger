package com.example.apptrigger;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * v68: silent WiFi toggle.
 *
 * With targetSdk 28 the platform still honours WifiManager.setWifiEnabled():
 *   - turning WiFi OFF is fully silent;
 *   - turning WiFi ON forces the platform confirmation dialog
 *     ("Allow AppTrigger to turn on Wi-Fi?", com.google.android.wifi.dialog).
 * That dialog is auto-confirmed here via the existing AccessibilityService,
 * so the user never sees / taps the Internet panel. No QS expansion, no
 * navigation - one tile click, one switch.
 */
public final class WifiOneTap {
    private static final String TAG = "WifiTap";
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final int TICK_MS = 120;
    private static final int MAX_TICKS = 60;          // 7.2 s
    private static final int VERIFY_MS = 700;

    private static AccessibilityService svc;
    private static Context app;
    private static boolean pending, busy, target, popupSeen;
    private static int ticks;
    /** v70.13: wall clock of arm() — a tick is 120 ms NOMINAL, real scans take longer. */
    private static long armAt;
    private static String lastResult = "idle";

    public static String status() { return lastResult; }
    public static boolean isPending() { return pending; }
    public static void bind(AccessibilityService s) { svc = s; }

    /** v69: cancel any armed confirm auto-click when the SystemUI path takes over. */
    public static void cancel() {
        if (!pending) return;
        pending = false;
        busy = false;
        H.removeCallbacks(tick);
        H.removeCallbacks(verify);
        lastResult = "cancelled (Internet panel path took over)";
        Log.i(TAG, lastResult);
    }

    /**
     * Watch the platform confirmation dialog after a direct setWifiEnabled().
     *
     * v70: armed for BOTH directions. The dialog only exists when the platform
     * decides to ask (AOSP: enable && targetSdk<29 && third-party &&
     * config_showConfirmation...), so this doubles as the measurement:
     *   - dialog seen  -> auto-confirm it AND record "needs popup" for that
     *                     direction (WifiMode.note);
     *   - dialog absent while the state did flip -> record "direct ok".
     */
    public static void arm(Context c, boolean enabling) {
        SmartDark.cancelPending();
        app = c.getApplicationContext();
        target = enabling;
        pending = true;
        popupSeen = false;
        ticks = 0;
        armAt = android.os.SystemClock.uptimeMillis();
        H.removeCallbacks(tick);
        H.removeCallbacks(verify);
        lastResult = "armed — watching for the platform confirm dialog ("
                + (enabling ? "ON" : "OFF") + ")";
        Log.i(TAG, lastResult);
        schedule();
    }

    private static void schedule() {
        H.removeCallbacks(tick);
        H.postDelayed(tick, TICK_MS);
    }

    private static void finish(boolean ok) {
        H.removeCallbacks(tick);
        H.removeCallbacks(verify);
        pending = false;
        if (app != null) {
            try {
                TileService.requestListeningState(app,
                        new ComponentName(app, WifiTileService.class));
            } catch (Throwable t) { }
        }
        if (ok && app != null) {
            boolean now = WifiTileService.isOn(app);
            lastResult = (now == target)
                    ? "OK — WiFi " + (target ? "ON" : "OFF") + (popupSeen ? " (confirm auto-clicked)" : " (no confirm dialog)")
                    : "direct call did not change WiFi";
        }
        Log.i(TAG, lastResult);
    }

    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!pending) return;
            if (++ticks > MAX_TICKS) {
                lastResult = "timeout — confirm dialog not found";
                finish(false);
                return;
            }
            scan();
            // v70.7: stop scanning as soon as the answer is known.
            //   - no dialog appeared and the state already flipped -> this ROM
            //     does not prompt in this direction; waiting the full 7.2 s only
            //     keeps the a11y tree hot and delays the NEXT tile tap.
            //   - 600 ms of silence after the flip is well past the ~300 ms the
            //     platform needs to post the confirmation dialog.
            long elapsed = android.os.SystemClock.uptimeMillis() - armAt;
            if (pending && !popupSeen && app != null && elapsed >= 700
                    && WifiTileService.isOn(app) == target) {
                Log.i(TAG, "no dialog after " + elapsed + " ms — done early");
                WifiMode.note(app, target, false);   // learn "this ROM does not prompt"
                finish(true);
                return;
            }
            if (pending) schedule();
        }
    };

    private static final Runnable verify = new Runnable() {
        @Override public void run() {
            if (!pending || app == null) return;
            boolean now = WifiTileService.isOn(app);
            boolean ok = now == target;
            // State flipped with no dialog on screen: this ROM lets a plain
            // third-party setWifiEnabled() through in this direction.
            if (ok && !popupSeen) WifiMode.note(app, target, false);
            lastResult = ok ? "OK — WiFi " + (target ? "ON" : "OFF")
                            : "direct call did not change WiFi";
            finish(ok);
        }
    };

    public static void onA11yEvent(AccessibilityService s) {
        if (!pending || busy || s == null) return;
        svc = s;
        scan();
    }

    /**
     * v70.24 (light resources): the confirm dialog is a single small window, but
     * the old scan flattened EVERY window's whole tree on the main thread —
     * measured 2.7 s per tick on A16, i.e. the UI thread was busy for the entire
     * duration of a toggle. Filter windows by package first (only the WiFi
     * dialog can ever match) and look the button up by view id, which touches a
     * handful of nodes instead of thousands. Full flatten stays as a fallback.
     */
    private static void scan() {
        if (svc == null || busy) return;
        busy = true;
        try {
            AccessibilityNodeInfo allow = null;
            List<AccessibilityWindowInfo> wins = null;
            try { wins = svc.getWindows(); } catch (Throwable t) { }
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    AccessibilityNodeInfo r = null;
                    try { r = w.getRoot(); } catch (Throwable t) { continue; }
                    if (r == null) continue;
                    CharSequence pn = null;
                    try { pn = r.getPackageName(); } catch (Throwable t) { }
                    String pkg = pn == null ? "" : pn.toString();
                    if (!pkg.contains("wifi.dialog")) continue;
                    allow = findAllowIn(r);
                    if (allow != null) break;
                }
            }
            if (allow == null) {
                AccessibilityNodeInfo r = null;
                try { r = svc.getRootInActiveWindow(); } catch (Throwable t) { }
                if (r != null) {
                    CharSequence pn = null;
                    try { pn = r.getPackageName(); } catch (Throwable t) { }
                    if (pn != null && pn.toString().contains("wifi.dialog")) {
                        allow = findAllowIn(r);
                    }
                }
            }
            if (allow == null) return;
            // v70: the dialog is also the measurement. Note it once, and never
            // click it twice — the 120 ms tick can otherwise fire again before
            // the dialog disappears.
            if (popupSeen) return;
            popupSeen = true;
            if (app != null) WifiMode.note(app, target, true);
            Log.i(TAG, "platform confirm dialog present at tick " + ticks
                    + " id=" + allow.getViewIdResourceName()
                    + " — recording popup for " + (target ? "ON" : "OFF"));
            boolean ok = false;
            try { ok = allow.performAction(AccessibilityNodeInfo.ACTION_CLICK); }
            catch (Throwable t) { Log.w(TAG, "confirm click threw " + t); }
            lastResult = "confirm " + (ok ? "clicked" : "click FAILED");
            H.removeCallbacks(verify);
            H.postDelayed(verify, VERIFY_MS);
        } catch (Throwable t) {
            Log.w(TAG, "scan failed: " + t);
        } finally {
            busy = false;
        }
    }

    private static List<AccessibilityNodeInfo> flatten(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        if (root == null) return out;
        out.add(root);
        int n = root.getChildCount();
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo c = root.getChild(i);
            if (c != null) out.addAll(flatten(c));
        }
        return out;
    }

    /** Fast path: the dialog's positive button has a stable framework id. */
    private static AccessibilityNodeInfo findAllowIn(AccessibilityNodeInfo root) {
        try {
            List<AccessibilityNodeInfo> hits =
                    root.findAccessibilityNodeInfosByViewId("android:id/button1");
            if (hits != null) {
                for (AccessibilityNodeInfo n : hits) {
                    if (isAllow(n)) return n;
                }
            }
        } catch (Throwable t) { }
        for (AccessibilityNodeInfo n : flatten(root)) {
            if (isAllow(n)) return n;
        }
        return null;
    }

    /** Resource id only — language independent, per user requirement. */
    private static boolean isAllow(AccessibilityNodeInfo n) {
        if (n == null || !n.isEnabled() || !n.isClickable()) return false;
        String pkg = String.valueOf(n.getPackageName());
        String id = String.valueOf(n.getViewIdResourceName());
        return pkg.contains("wifi.dialog") && id.equals("android:id/button1");
    }
}
