package com.example.apptrigger;

import android.content.Context;
import android.content.SharedPreferences;

/** Tiny SharedPreferences wrapper. */
public final class Prefs {
    private static final String P = "apptrigger_prefs";

    public static final String KEY_TARGETS = "targets";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_EXIT_MODE = "exit_mode"; // "fixed" | "restore"
    /** Legacy stop order. Still read as the fallback for {@link #KEY_STOP_ORDER}. */
    public static final String KEY_RECOVER_ORDER = "recover_order"; // "invert_first" | "night_first"

    // ---- v70.34: START / STOP are two independent actions each, with their own order ----
    /** START: change light/dark mode at all? Default true (kept from v70.33 behaviour). */
    public static final String KEY_START_DARK = "start_dark";
    /** START: turn reverse colour (inverse) on at all? Default true. */
    public static final String KEY_START_INVERT = "start_invert";
    /** START write order: "night_first" (default) | "invert_first". */
    public static final String KEY_START_ORDER = "start_order";
    /** STOP: change light/dark mode at all? Default true. */
    public static final String KEY_STOP_DARK = "stop_dark";
    /** STOP: turn reverse colour (inverse) off at all? Default true. */
    public static final String KEY_STOP_INVERT = "stop_invert";
    /** STOP write order: "invert_first" (default) | "night_first". */
    public static final String KEY_STOP_ORDER = "stop_order";
    public static final String KEY_IDLE_STOP = "idle_stop"; // opt-in: stop detection after N s without touch
    public static final String KEY_IDLE_TIMEOUT_SEC = "idle_timeout_sec"; // 10..120, default 10
    public static final String KEY_HAS_SNAP = "has_snap";
    public static final String KEY_SNAP_NIGHT = "snap_night";
    public static final String KEY_SNAP_INVERT = "snap_invert";
    public static final String KEY_LAST_ERROR = "last_error";
    /** v43: auto-click the system installer (应用宝 batch update). Default OFF. */
    public static final String KEY_AUTO_INSTALL = "auto_install";
    /** v56: keep SmartDark (dev options → Override force-dark) on. Default ON. */
    public static final String KEY_SMART_DARK = "smart_dark";
    /** v63: after boot, re-enable SmartDark via the one-tap UI when the silent write fails. */
    public static final String KEY_SMART_DARK_AUTO = "smart_dark_auto";

    private static final String DEFAULT_TARGETS = "com.unionpay";
    private static boolean listening = false;
    // The hot detection path reads these every 1.5 s. SharedPreferences is a
    // disk-backed map; cache the two hot keys in memory and let a listener keep
    // them in sync. This removes a file read from every poll.
    private static volatile String cachedTargets;
    private static volatile Boolean cachedEnabled;

    private static final SharedPreferences.OnSharedPreferenceChangeListener LISTENER =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                    if (KEY_TARGETS.equals(key)) {
                        cachedTargets = sp.getString(KEY_TARGETS, DEFAULT_TARGETS);
                    } else if (KEY_ENABLED.equals(key)) {
                        cachedEnabled = sp.getBoolean(KEY_ENABLED, true);
                    }
                }
            };

    private Prefs() {}

    public static SharedPreferences get(Context c) {
        SharedPreferences sp = c.getSharedPreferences(P, Context.MODE_PRIVATE);
        synchronized (Prefs.class) {
            if (!listening) {
                cachedTargets = sp.getString(KEY_TARGETS, DEFAULT_TARGETS);
                cachedEnabled = sp.getBoolean(KEY_ENABLED, true);
                sp.registerOnSharedPreferenceChangeListener(LISTENER);
                listening = true;
            }
        }
        return sp;
    }

    public static String targets(Context c) {
        get(c);
        String s = cachedTargets;
        return s != null ? s : DEFAULT_TARGETS;
    }

    public static boolean enabled(Context c) {
        get(c);
        Boolean b = cachedEnabled;
        return b == null ? true : b;
    }

    public static String exitMode(Context c) {
        return get(c).getString(KEY_EXIT_MODE, "fixed");
    }

    /** Opt-in: freeze detection after N s with no touch / click / scroll. Default OFF. */
    public static boolean idleStop(Context c) {
        return get(c).getBoolean(KEY_IDLE_STOP, false);
    }

    /** Idle timeout in seconds, clamped to 10..120 (default 10). */
    public static int idleTimeoutSec(Context c) {
        int v = get(c).getInt(KEY_IDLE_TIMEOUT_SEC, 10);
        return v < 10 ? 10 : (v > 120 ? 120 : v);
    }

    /** Order used when leaving a target app. Default: invert OFF first, then dark ON. */
    public static boolean invertFirstOnRecover(Context c) {
        return !"night_first".equals(get(c).getString(KEY_RECOVER_ORDER, "invert_first"));
    }

    // ---------------------------------------------------------------- v70.34
    // Two actions (theme + reverse colour) x two phases (start / stop). Each phase
    // decides WHETHER each action runs and in WHICH order, independently.

    /** START: change light/dark mode? Default true = the old always-on behaviour. */
    public static boolean startDark(Context c) {
        return get(c).getBoolean(KEY_START_DARK, true);
    }

    /** START: turn reverse colour on? Default true. */
    public static boolean startInvert(Context c) {
        return get(c).getBoolean(KEY_START_INVERT, true);
    }

    /** START order. Default night_first — same order v70.33 used. */
    public static boolean startInvertFirst(Context c) {
        return "invert_first".equals(get(c).getString(KEY_START_ORDER, "night_first"));
    }

    /** STOP: change light/dark mode? Default true. */
    public static boolean stopDark(Context c) {
        return get(c).getBoolean(KEY_STOP_DARK, true);
    }

    /** STOP: turn reverse colour off? Default true. */
    public static boolean stopInvert(Context c) {
        return get(c).getBoolean(KEY_STOP_INVERT, true);
    }

    /**
     * STOP order. Default invert_first — same order v70.33 used. When the new key
     * has never been written we fall back to the legacy {@code recover_order}, so an
     * existing installation keeps the order its owner already chose.
     */
    public static boolean stopInvertFirst(Context c) {
        SharedPreferences p = get(c);
        if (!p.contains(KEY_STOP_ORDER)) return invertFirstOnRecover(c);
        return "invert_first".equals(p.getString(KEY_STOP_ORDER, "invert_first"));
    }

    /** v43: auto-click the system installer's 更新/完成 buttons. Default OFF. */
    public static boolean autoInstall(Context c) {
        return get(c).getBoolean(KEY_AUTO_INSTALL, false);
    }

    /**
     * v56: keep SmartDark (developer options → "Override force-dark") switched on.
     * DEFAULTS TO TRUE — the dev option resets itself on every power cycle, so the
     * useful default is "always re-enable it", not "leave it off".
     */
    public static boolean smartDark(Context c) {
        return get(c).getBoolean(KEY_SMART_DARK, true);
    }

    /** v63: default true — without this the property stays off after every reboot. */
    public static boolean smartDarkAuto(Context c) {
        return get(c).getBoolean(KEY_SMART_DARK_AUTO, true);
    }
}
