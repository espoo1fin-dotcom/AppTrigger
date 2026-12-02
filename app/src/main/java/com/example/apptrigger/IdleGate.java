package com.example.apptrigger;

import android.content.Context;
import android.util.Log;

/**
 * Opt-in "no touch for N seconds -> stop detection" gate.
 * Disabled by default; N is user adjustable (10..120 s, default 10).
 * Touch / click / scroll / text input resets the timer and wakes the watcher
 * immediately; while idle, no UsageStats query, no window walk and no
 * settings write happen.
 */
public final class IdleGate {
    private static final String TAG = "IdleGate";

    private static volatile long lastInteractionMs = 0L;
    private static volatile boolean wasIdle = false;
    /**
     * v33: true only after at least ONE real interaction event has been seen.
     * Some builds do not deliver TYPE_TOUCH_INTERACTION_* / TYPE_VIEW_* to a
     * non-touch-exploration service (HMD Skyline / Android 15: zero events, ever).
     * The gate used to start its clock on the first tick anyway, so 10 s later it
     * paused detection FOREVER — "detects absolutely nothing" while every
     * permission looked granted. Fail open until evidence exists.
     */
    private static volatile boolean interactionSeen = false;
    private static volatile boolean inertLogged = false;

    private IdleGate() {}

    private static long timeoutMs(Context c) {
        return Prefs.idleTimeoutSec(c) * 1000L;
    }

    /** Call on every touch / click / scroll / text event. */
    public static void noteInteraction() {
        lastInteractionMs = System.currentTimeMillis();
        interactionSeen = true;
    }

    /** Call when the option or timeout changes, to avoid an instant timeout. */
    public static void reset() {
        lastInteractionMs = System.currentTimeMillis();
        wasIdle = false;
    }

    public static boolean isIdle(Context c) {
        if (!interactionSeen) return false;   // v33: no evidence -> never idle
        long last = lastInteractionMs;
        return last != 0L && System.currentTimeMillis() - last >= timeoutMs(c);
    }

    /** True => the watcher must skip all detection work on this tick. */
    public static boolean stopNow(Context c) {
        // v37: RETIRED. This gate caused three separate "detection stopped
        // working" regressions: on devices that deliver no TYPE_TOUCH_INTERACTION_*
        // / TYPE_VIEW_* events the clock can never be refreshed, and even with the
        // MRU-change backstop a paused tick still misses a close (state sticks ON).
        // The screen-off gate already stops all polling when nobody is looking, so
        // the battery win here is negligible — correctness wins.
        if (Prefs.idleStop(c) && !inertLogged) {
            inertLogged = true;
            Log.i(TAG, "idle-stop RETIRED: detection is never paused by inactivity");
        }
        return false;
    }

    private static boolean stopNowLegacy(Context c) {
        if (!Prefs.idleStop(c)) return false;
        // v35: never freeze while a target app owns the screen. Freezing there
        // means the close that follows can be missed entirely (target state
        // sticks ON), and the user sees "detection stopped working".
        if (ForegroundTracker.isInTarget()) return false;
        if (!interactionSeen) {
            // v33: the option is on but this build never delivered an interaction
            // event. Pausing here would freeze detection permanently.
            if (!inertLogged) {
                inertLogged = true;
                Log.i(TAG, "idle-stop INERT: no interaction events delivered by this build — detection stays on");
            }
            return false;
        }
        long last = lastInteractionMs;
        if (last == 0L) {
            lastInteractionMs = System.currentTimeMillis();
            return false;
        }
        boolean idle = System.currentTimeMillis() - last >= timeoutMs(c);
        if (idle != wasIdle) {
            Log.i(TAG, idle
                    ? "no touch for " + Prefs.idleTimeoutSec(c) + "s: detection PAUSED (state frozen, touch to resume)"
                    : "touch detected: detection RESUMED");
            wasIdle = idle;
        }
        return idle;
    }

    public static String status(Context c) {
        if (!Prefs.idleStop(c)) return "idle-stop off";
        return "idle-stop requested but retired (never pauses detection)";
    }
}
