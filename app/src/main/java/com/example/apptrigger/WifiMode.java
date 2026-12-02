package com.example.apptrigger;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.util.Log;

/**
 * v70: "how should the WiFi tile toggle?" policy + automatic detection.
 *
 * THREE user-selectable values. There is no "auto" value any more (v70.2):
 * the first run seeds the stored value from detection, then the user's explicit
 * choice rules. Undetectable -> value 2, which is the only path that can never
 * show a popup.
 *
 *   1 DIRECT — WifiManager.setWifiEnabled() for BOTH directions.
 *              Clean when the ROM's WiFi resource overlay sets
 *              config_showConfirmationDialogForThirdPartyAppsEnablingWifi = false
 *              (e.g. HMD Skyline / A15, where the Google RRO disables it).
 *              One binder call, zero UI, fastest.
 *
 *   2 PANEL  — drive SystemUI's own Internet tile -> wifi_toggle for BOTH
 *              directions. SystemUI is privileged, so the third-party
 *              confirmation dialog never exists at all; the cost is the
 *              Internet panel animating in (a window, but no popup).
 *
 *   3 MIXED  — direct OFF (AOSP never prompts on disable) + PANEL ON.
 *              This is the right value for AOSP / MTK-mainline builds whose
 *              flag is true.
 *
 * AUTO used to be a fourth value; it is gone (v70.2). Detection still runs and
 * is the seed for the very first value, from two independent, zero-side-effect
 * sources:
 *
 *   a) the platform resource bool itself, read through
 *      PackageManager.getResourcesForApplication(). That call applies the
 *      enabled RRO overlays, so the value is the exact one WifiServiceImpl
 *      sees — no probing, no toast, no WiFi state change.
 *   b) observations collected during normal use (see WifiOneTap): a direct
 *      call that produced the platform dialog (package contains "wifi.dialog",
 *      android:id/button1) marks that direction "needs popup"; a direct call
 *      that changed the state with no dialog within VERIFY_MS marks it
 *      "direct ok". Observations refine (and can correct) the resource read,
 *      which keeps us honest on vendor ROMs that override the flag.
 *
 * Resolution, exactly as requested (2026-11-30):
 *   no popup for both  -> value 1
 *   popup only for ON  -> value 3
 *   everything else    -> value 2   (includes "cannot detect")
 */
public final class WifiMode {
    private static final String TAG = "WifiMode";

    public static final int DIRECT = 1;
    public static final int PANEL = 2;
    public static final int MIXED = 3;

    /** Value used while detection has nothing to say. */
    public static final int DEFAULT = PANEL;

    /** Capability of one direction: can a plain setWifiEnabled() work silently? */
    public static final int CAP_UNKNOWN = 0;
    public static final int CAP_OK = 1;      // direct works, no platform dialog
    public static final int CAP_POPUP = 2;   // platform forces its dialog

    private static final String KEY_MODE = "wifi_mode";
    private static final String KEY_CAP_ON = "wifi_cap_on";
    private static final String KEY_CAP_OFF = "wifi_cap_off";
    private static final String KEY_SRC = "wifi_cap_src";

    private static final String BOOL_NAME =
            "config_showConfirmationDialogForThirdPartyAppsEnablingWifi";

    /**
     * WiFi resource packages, most specific first. Mainline/apex builds put the
     * resource APK in the wifi apex under the Google package name; AOSP-only
     * builds use com.android.wifi.resources.
     */
    private static final String[] RES_PKGS = {
            "com.google.android.wifi.resources",
            "com.android.wifi.resources",
            "com.android.wifi",
    };

    private WifiMode() {}

    private static SharedPreferences sp(Context c) {
        return Prefs.get(c);
    }

    // ---- user selection ----------------------------------------------------

    /**
     * The value in force (1/2/3). On the very first call the stored value is
     * seeded from detection, so a ROM that never prompts lands on 1 and an
     * undetectable one lands on 2. After that the user's choice is authoritative.
     */
    public static int userMode(Context c) {
        int v = sp(c).getInt(KEY_MODE, 0);
        if (v >= DIRECT && v <= MIXED) return v;
        int d = detectedMode(c);
        sp(c).edit().putInt(KEY_MODE, d).apply();
        Log.i(TAG, "mode seeded from detection -> " + label(d));
        return d;
    }

    public static void setUserMode(Context c, int mode) {
        if (mode < DIRECT || mode > MIXED) mode = DEFAULT;
        sp(c).edit().putInt(KEY_MODE, mode).apply();
        Log.i(TAG, "user mode -> " + label(mode));
    }

    // ---- capabilities ------------------------------------------------------

    public static int capOn(Context c) { return sp(c).getInt(KEY_CAP_ON, CAP_UNKNOWN); }
    public static int capOff(Context c) { return sp(c).getInt(KEY_CAP_OFF, CAP_UNKNOWN); }

    /**
     * v70.13: is the confirm-dialog watchdog worth arming for this direction?
     *
     * Only when the answer is still unknown or this direction is known to
     * prompt. Walking the a11y tree every 120 ms costs ~0.5-2.7 s of the app's
     * MAIN thread on a big QS tree (measured on A16: one scan blocked 2.7 s),
     * which is exactly what makes a "direct" toggle feel sluggish. Once the
     * ROM is known to be silent in that direction there is nothing to watch.
     */
    public static boolean needsPopupWatch(Context c, boolean enabling) {
        int cap = enabling ? capOn(c) : capOff(c);
        return cap != CAP_OK;
    }
    public static String source(Context c) { return sp(c).getString(KEY_SRC, "none"); }

    // ---- resolution --------------------------------------------------------

    public static int effectiveMode(Context c) {
        return userMode(c);
    }

    /** What detection alone would pick (1/2/3). */
    public static int detectedMode(Context c) {
        return resolve(capOn(c), capOff(c));
    }

    /**
     * Straight from the requirement (2026-11-30):
     *
     *   no popup for both directions           -> value 1 (direct on/off)
     *   popup for ON only                      -> value 3 (direct off + panel on)
     *   anything else                          -> value 2 (panel on/off)
     *
     * "Anything else" covers popup on both directions, the rare
     * "direct ON ok but OFF prompts" case, and every unknown / undetectable
     * state — value 2 is the only path that can never show a popup.
     */
    private static int resolve(int on, int off) {
        if (on == CAP_OK && off == CAP_OK) return DIRECT;
        if (on == CAP_POPUP && off == CAP_OK) return MIXED;
        return PANEL;
    }

    /** true = use WifiManager directly for turning ON. */
    public static boolean directOn(Context c) {
        return effectiveMode(c) == DIRECT;
    }

    /**
     * v70.18: has a real direct call ever been refused / prompted on this ROM?
     *
     * Only used for WORDING in the config screen: value 1 is still selectable
     * (it is the fastest path where it works), but on a ROM such as HMD Fusion
     * - whose WifiService answers "only Settings can toggle wifi" to every
     * third-party caller - a tap on value 1 really runs the panel path. Saying
     * so beats letting the user believe they are on the direct path.
     */
    public static boolean directRefused(Context c) {
        // CAP_UNKNOWN is NOT evidence — a fresh install must not be labelled.
        return capOn(c) == CAP_POPUP || capOff(c) == CAP_POPUP;
    }

    /** true = use WifiManager directly for turning OFF. */
    public static boolean directOff(Context c) {
        int m = effectiveMode(c);
        return m == DIRECT || m == MIXED;
    }

    // ---- detection ---------------------------------------------------------

    /**
     * Zero side effects: read the platform bool (with overlays applied) and
     * merge it with what normal use has already observed.
     *
     * @return a one-line, user-readable summary (also used by the config UI).
     */
    public static String detect(Context c) {
        Boolean flag = readPlatformFlag(c);
        int observedOff = capOff(c);

        if (flag == null) {
            boolean nothing = capOn(c) == CAP_UNKNOWN && observedOff == CAP_UNKNOWN;
            sp(c).edit().putString(KEY_SRC, nothing ? "none" : "observed only").apply();
            String line = "detect: platform flag unreadable ("
                    + (nothing ? "no data" : "observations only")
                    + ") -> detected mode " + detectedMode(c);
            Log.w(TAG, line);
            return line;
        }

        // AOSP gates the dialog on enable==true only, so OFF stays silent
        // unless we have actually seen a popup on OFF on this ROM.
        int on = flag ? CAP_POPUP : CAP_OK;
        int off = (observedOff == CAP_POPUP) ? CAP_POPUP : CAP_OK;
        apply(c, on, off, "platform bool=" + flag);

        String line = "detect: " + BOOL_NAME + "=" + flag
                + " -> ON " + capLabel(on) + ", OFF " + capLabel(off)
                + " -> detected mode " + resolve(on, off);
        Log.i(TAG, line);
        return line;
    }

    /**
     * Record what a real direct call actually did. Called from WifiOneTap.
     * Only tightens/keeps the existing value when nothing changed, so repeated
     * toggles do not rewrite the prefs file.
     */
    public static void note(Context c, boolean enabling, boolean popupSeen) {
        int cap = popupSeen ? CAP_POPUP : CAP_OK;
        int cur = enabling ? capOn(c) : capOff(c);
        if (cur == cap) return;
        sp(c).edit()
                .putInt(enabling ? KEY_CAP_ON : KEY_CAP_OFF, cap)
                .putString(KEY_SRC, "observed " + (enabling ? "ON" : "OFF"))
                .apply();
        Log.i(TAG, "observed " + (enabling ? "ON" : "OFF") + " popup=" + popupSeen
                + " -> detected mode " + detectedMode(c));
    }

    private static void apply(Context c, int on, int off, String src) {
        sp(c).edit()
                .putInt(KEY_CAP_ON, on)
                .putInt(KEY_CAP_OFF, off)
                .putString(KEY_SRC, src)
                .apply();
    }

    /**
     * Reads the effective value of the confirmation-dialog config bool.
     * getResourcesForApplication() loads the package WITH its enabled overlay
     * paths, so this is the same value WifiServiceImpl reads.
     *
     * @return null when no package exposes the resource (obfuscated names or an
     *         unusual ROM) — caller must then fall back to observations.
     */
    private static Boolean readPlatformFlag(Context c) {
        PackageManager pm = c.getPackageManager();
        for (String pkg : RES_PKGS) {
            try {
                Resources r = pm.getResourcesForApplication(pkg);
                int id = r.getIdentifier(BOOL_NAME, "bool", pkg);
                if (id == 0) {
                    Log.i(TAG, pkg + ": " + BOOL_NAME + " not found");
                    continue;
                }
                boolean v = r.getBoolean(id);
                Log.i(TAG, pkg + ": " + BOOL_NAME + "=" + v);
                return v;
            } catch (Throwable t) {
                Log.i(TAG, pkg + ": unreadable (" + t.getClass().getSimpleName() + ")");
            }
        }
        return null;
    }

    // ---- presentation ------------------------------------------------------

    public static String label(int mode) {
        switch (mode) {
            case DIRECT: return "1 · direct on/off";
            case PANEL:  return "2 · Internet panel on/off";
            case MIXED:  return "3 · direct off + panel on";
            default:     return "2 · Internet panel on/off";
        }
    }

    private static String capLabel(int cap) {
        switch (cap) {
            case CAP_OK:    return "direct ok (no popup)";
            case CAP_POPUP: return "needs popup";
            default:        return "unknown";
        }
    }

    /** Multi-line summary for the config screen / diagnostics. */
    public static String describe(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("Mode: ").append(label(userMode(c)));
        sb.append('\n').append("Detected: ON ").append(capLabel(capOn(c)))
                .append(", OFF ").append(capLabel(capOff(c)))
                .append(" · source ").append(source(c));
        if (capOn(c) == CAP_UNKNOWN && capOff(c) == CAP_UNKNOWN) {
            sb.append('\n').append("No detection data — 2 is the safe default.");
        }
        if (directRefused(c)) {
            sb.append('\n').append("This ROM refuses a direct setWifiEnabled() — a tap on 1 "
                    + "retries through the Internet panel (one tap still works).");
        }
        return sb.toString();
    }
}
