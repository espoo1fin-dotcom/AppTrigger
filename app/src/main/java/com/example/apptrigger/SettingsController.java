package com.example.apptrigger;

import android.app.UiModeManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Log;

import java.io.InputStream;

/**
 * Encapsulates the two system setting changes, mirroring MacroDroid's implementation:
 *  - dark mode  -> Settings.Secure "ui_night_mode"  (1 = OFF / light, 2 = ON / dark)
 *  - inversion  -> Settings.Secure "accessibility_display_inversion_enabled" (1 = ON, 0 = OFF)
 *
 * Original values are snapshotted on first entry and restored on exit, so we never
 * hardcode the user's "normal" state.
 */
public final class SettingsController {
    private static final String TAG = "SettingsController";

    public static final String KEY_NIGHT = "ui_night_mode";
    public static final String KEY_INVERSION = "accessibility_display_inversion_enabled";

    private SettingsController() {}

    /** True when this app may write Secure settings (adb pm grant / system-sig priv-app). */
    public static boolean canWriteSecure(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    public static int getSecureInt(Context c, String key, int def) {
        try {
            return Settings.Secure.getInt(c.getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean putSecureInt(Context c, String key, int value) {
        try {
            if (Settings.Secure.putInt(c.getContentResolver(), key, value)) {
                // A successful write means permissions are fine now — drop any
                // stale error from an earlier failed attempt.
                if (Prefs.get(c).getString(Prefs.KEY_LAST_ERROR, null) != null) {
                    Prefs.get(c).edit().remove(Prefs.KEY_LAST_ERROR).apply();
                }
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "direct Secure write failed for " + key + ": " + t.getMessage());
        }
        // MacroDroid-style fallback: on rooted/userdebug devices `su -c settings put secure`
        // works even when WRITE_SECURE_SETTINGS was never granted via adb.
        if (putSecureViaRoot(key, value)) {
            Log.i(TAG, "root fallback wrote " + key + "=" + value);
            return true;
        }
        String msg = "WRITE_SECURE_SETTINGS not granted for " + key
                + " — run: adb shell pm grant com.example.apptrigger "
                + "android.permission.WRITE_SECURE_SETTINGS (no root needed)";
        Log.e(TAG, msg);
        Prefs.get(c).edit().putString(Prefs.KEY_LAST_ERROR, msg).apply();
        return false;
    }

    /** Returns true when one of the supported root-shell syntaxes succeeded. */
    private static boolean putSecureViaRoot(String key, int value) {
        String cmd = "settings put secure " + key + " " + value;
        // Different su implementations: Magisk/standard uses "su -c", while
        // this device's toybox su uses "su 0 COMMAND" (WHO then COMMAND).
        String[][] variants = {
                {"/system/bin/sh", "-c", "/system/xbin/su 0 " + cmd},
                {"/system/bin/sh", "-c", "/system/xbin/su -c '" + cmd + "'"},
                {"/system/bin/sh", "-c", "/system/bin/su 0 " + cmd},
                {"/system/bin/sh", "-c", "/system/bin/su -c '" + cmd + "'"},
                {"/system/bin/sh", "-c", "su 0 " + cmd},
                {"/system/bin/sh", "-c", "su -c '" + cmd + "'"},
                {"/system/bin/sh", "-c", "su 0 sh -c '" + cmd + "'"},
                {"/system/bin/sh", "-c", "su root -c '" + cmd + "'"}
        };
        for (String[] argv : variants) {
            Process p = null;
            StringBuilder output = new StringBuilder();
            try {
                p = new ProcessBuilder(argv).redirectErrorStream(true).start();
                InputStream out = p.getInputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = out.read(buf)) != -1) {
                    if (output.length() < 200) output.append(new String(buf, 0, n));
                }
                int rc = p.waitFor();
                if (rc == 0) return true;
                Log.w(TAG, "root fallback rc=" + rc + " argv=" + argv[2]
                        + " out=" + output.toString().trim());
            } catch (Throwable t) {
                Log.w(TAG, "root fallback error: " + t.getMessage());
            } finally {
                if (p != null) p.destroy();
            }
        }
        return false;
    }

    /** Save the user's current values exactly once, before the first change. */
    public static void snapshot(Context c) {
        SharedPreferences p = Prefs.get(c);
        if (p.getBoolean(Prefs.KEY_HAS_SNAP, false)) return;
        p.edit()
                .putInt(Prefs.KEY_SNAP_NIGHT, getSecureInt(c, KEY_NIGHT, 0))
                .putInt(Prefs.KEY_SNAP_INVERT, getSecureInt(c, KEY_INVERSION, 0))
                .putBoolean(Prefs.KEY_HAS_SNAP, true)
                .apply();
        Log.i(TAG, "snapshot saved");
    }

    /**
     * Target app entered foreground.
     *
     * <p>v70.34: the two writes are independent. Each is skipped when its toggle is
     * off, and the surviving ones run in the order the user picked. With both
     * toggles off nothing is written at all and no snapshot is taken.
     */
    public static void applyTargetState(Context c) {
        boolean dark = Prefs.startDark(c);
        boolean inv = Prefs.startInvert(c);
        if (!dark && !inv) {
            Log.i(TAG, "start: both actions disabled — nothing written");
            return;
        }
        snapshot(c);
        boolean invertFirst = Prefs.startInvertFirst(c);
        boolean okNight = false, okInv = false;
        if (invertFirst) {
            if (inv) okInv = writeInvert(c, 1);        // reverse colour ON
            if (dark) okNight = writeNight(c, 1);      // light
        } else {
            if (dark) okNight = writeNight(c, 1);      // light
            if (inv) okInv = writeInvert(c, 1);        // reverse colour ON
        }
        // NOTE: do NOT toggle car mode here. MacroDroid does it to force a UI
        // refresh, but on this ROM it fires a configuration change in the middle
        // of a recents swipe and crashes com.android.launcher3
        // (RecentsView.cleanupRemoteTargets NPE). setNightMode + Secure writes
        // are sufficient.
        Log.i(TAG, "start dark=" + dark + " invert=" + inv
                + " order=" + (invertFirst ? "invert_first" : "night_first")
                + " ok night=" + okNight + " invert=" + okInv);
    }

    /**
     * Target app left foreground. Same rules as {@link #applyTargetState}: an action
     * whose toggle is off is not written at all, so whatever it currently holds stays.
     */
    public static void applyNormalState(Context c) {
        SharedPreferences p = Prefs.get(c);
        boolean dark = Prefs.stopDark(c);
        boolean inv = Prefs.stopInvert(c);
        if (!dark && !inv) {
            p.edit().putBoolean(Prefs.KEY_HAS_SNAP, false).apply();
            Log.i(TAG, "stop: both actions disabled — nothing written");
            return;
        }
        boolean restore = "restore".equals(Prefs.exitMode(c))
                && p.getBoolean(Prefs.KEY_HAS_SNAP, false);
        int night = restore ? p.getInt(Prefs.KEY_SNAP_NIGHT, 2) : 2;      // dark ON by default
        int invert = restore ? p.getInt(Prefs.KEY_SNAP_INVERT, 0) : 0;    // inversion OFF
        // v70.35: never "restore" inversion to ON. A snapshot taken while the screen
        // was already inverted (leftover from a killed process, or a session whose
        // STOP action was off) would otherwise keep the screen inverted for good —
        // exactly the "app left, colour never came back" report.
        if (invert != 0) {
            Log.w(TAG, "restore: snapshot invert=" + invert + " refused — writing 0");
            invert = 0;
        }
        // Write order is user-adjustable per phase. Default is invert OFF first, then
        // dark ON, so the inversion is cleared before the theme flips (avoids a brief
        // inverted-dark flash on ROMs that animate the night-mode change).
        boolean invertFirst = Prefs.stopInvertFirst(c);
        boolean okNight = false, okInv = false;
        if (invertFirst) {
            if (inv) okInv = writeInvert(c, invert);
            if (dark) okNight = writeNight(c, night);
        } else {
            if (dark) okNight = writeNight(c, night);
            if (inv) okInv = writeInvert(c, invert);
        }
        // No car-mode toggle — see comment in applyTargetState().
        p.edit().putBoolean(Prefs.KEY_HAS_SNAP, false).apply();
        Log.i(TAG, "stop dark=" + dark + " invert=" + inv
                + " values night=" + night + " invert=" + invert
                + " order=" + (invertFirst ? "invert_first" : "night_first")
                + " ok night=" + okNight + " invert=" + okInv);
    }

    /** Theme write + the public API call that some ROMs need to actually animate it. */
    private static boolean writeNight(Context c, int night) {
        boolean ok = putSecureInt(c, KEY_NIGHT, night);
        setUiMode(c, night == 1 ? UiModeManager.MODE_NIGHT_NO : UiModeManager.MODE_NIGHT_YES);
        Log.i(TAG, "  write " + KEY_NIGHT + "=" + night + " ok=" + ok);
        return ok;
    }

    /** Reverse-colour (inverse) write. */
    private static boolean writeInvert(Context c, int on) {
        boolean ok = putSecureInt(c, KEY_INVERSION, on);
        Log.i(TAG, "  write " + KEY_INVERSION + "=" + on + " ok=" + ok);
        return ok;
    }

    /** Also drive the public API where available (Android 10+). */
    private static void setUiMode(Context c, int mode) {
        try {
            UiModeManager um = (UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
            um.setNightMode(mode);
        } catch (Throwable t) {
            Log.w(TAG, "setNightMode skipped: " + t.getMessage());
        }
    }

    public static String status(Context c) {
        return "night=" + getSecureInt(c, KEY_NIGHT, -1)
                + " invert=" + getSecureInt(c, KEY_INVERSION, -1)
                + " canWriteSecure=" + canWriteSecure(c);
    }
}
