package com.example.apptrigger;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;

/**
 * Detects "app fixed / pinned on top" using the PUBLIC lock-task API.
 *
 * Android's screen pinning, kiosk mode and most vendor "fix app on top"
 * options all end up in ActivityManager lock-task mode. There is no public
 * broadcast for entering/leaving it (DeviceAdminReceiver's LOCK_TASK_ENTERING
 * / EXITING are only delivered to registered device admins), so we check the
 * state on the watcher's existing tick. The check is one cheap binder call;
 * while pinned, ALL foreground detection work is skipped.
 */
public final class PinGate {
    private static final String TAG = "PinGate";

    private static volatile boolean pinned = false;
    private static volatile boolean enterPending = false;
    private static volatile Runnable onChange;

    private PinGate() {}

    /** Watcher registers here so pin/unpin wakes the poll immediately. */
    public static void setOnChange(Runnable r) { onChange = r; }

    /**
     * Refresh and return the current lock-task state. Safe to call on every
     * tick and on every accessibility event.
     */
    public static boolean pinned(Context c) {
        if (c == null) return false;
        boolean now = false;
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                // getLockTaskModeState() is public since API 23; minSdk is 29.
                now = am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
            }
        } catch (Throwable t) {
            Log.w(TAG, "getLockTaskModeState failed: " + t.getMessage());
        }
        if (now != pinned) {
            pinned = now;
            if (now) enterPending = true;
            Log.i(TAG, now
                    ? "ENTER lock task (app fixed on top) - freezing foreground detection"
                    : "EXIT lock task - resuming foreground detection");
            Runnable r = onChange;
            if (r != null) r.run();
        }
        return now;
    }

    /** True once after entering pin mode; consumed by the watcher for one final reconcile. */
    public static boolean consumeEntered() {
        boolean v = enterPending;
        enterPending = false;
        return v;
    }

    public static boolean isPinned() { return pinned; }

    /** Human-readable status for the config screen. */
    public static String status() {
        return pinned ? "PAUSED - app fixed on top (lock task)" : null;
    }
}
