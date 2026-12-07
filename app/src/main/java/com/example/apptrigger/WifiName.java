package com.example.apptrigger;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;

/**
 * v70.40: the name (SSID) of the WiFi network the device is actually on.
 *
 * <p>Why this is not one line: on Android 10+ the framework redacts the SSID of
 * {@link WifiInfo} to the literal {@code <unknown ssid>} unless the caller holds
 * a location permission (and, on most builds, the system location switch is on).
 * WifiInfo#getSSID() is also deprecated and returns a quoted string
 * ({@code "MyAP"}), so every result has to be unwrapped and validated.
 *
 * <p>The three probes below are tried in order and the outcome is logged, which
 * is what the DUT measurements read:
 * <ol>
 *   <li>{@code WifiManager#getConnectionInfo()} — the cheap one, works when the
 *       app has ACCESS_FINE_LOCATION (or NETWORK_SETTINGS on a priv-app build).</li>
 *   <li>{@code ConnectivityManager}/{@code NetworkCapabilities#getTransportInfo()}
 *       — a separate framework path with the same redaction rule; kept because
 *       some ROMs honour one and not the other.</li>
 *   <li>nothing — the tile then shows no subtitle at all (never a fake name).</li>
 * </ol>
 */
final class WifiName {
    private static final String TAG = "WifiTile";

    /** The framework's placeholder for "you are not allowed to see this". */
    private static final String REDACTED = "<unknown ssid>";
    /** Some ROMs emit the SSID as a hex blob when it cannot be decoded. */
    private static final String HEX_PREFIX = "0x";

    private WifiName() { }

    /**
     * @return the connected SSID, or {@code null} when WiFi is off, not
     *         connected, or the platform refused to tell us.
     */
    static String connectedSsid(Context c) {
        if (c == null) return null;
        String a = fromWifiManager(c);
        if (a != null) {
            logOnce(c, "getConnectionInfo", a, true);
            return a;
        }
        String b = fromNetworkCapabilities(c);
        if (b != null) {
            logOnce(c, "NetworkCapabilities", b, true);
            return b;
        }
        logOnce(c, "all probes", null, false);
        return null;
    }

    /** Probe 1: the classic WifiManager path. */
    private static String fromWifiManager(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return null;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null) return null;
            // COMPLETED is the only state that means "IP configured, usable".
            if (info.getSupplicantState() != SupplicantState.COMPLETED) return null;
            return clean(info.getSSID());
        } catch (Throwable t) {
            Log.w(TAG, "ssid probe 1 failed: " + t);
            return null;
        }
    }

    /** Probe 2: the ConnectivityManager copy of the same WifiInfo. */
    private static String fromNetworkCapabilities(Context c) {
        if (Build.VERSION.SDK_INT < 29) return null;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            if (active == null) return null;
            NetworkCapabilities nc = cm.getNetworkCapabilities(active);
            if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null;
            Object ti = nc.getTransportInfo();
            if (!(ti instanceof WifiInfo)) return null;
            WifiInfo info = (WifiInfo) ti;
            if (info.getSupplicantState() != SupplicantState.COMPLETED) return null;
            return clean(info.getSSID());
        } catch (Throwable t) {
            Log.w(TAG, "ssid probe 2 failed: " + t);
            return null;
        }
    }

    /**
     * Unwrap the quotes WifiInfo#getSSID() always adds and reject every value
     * that does not denote a real network name.
     */
    private static String clean(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.isEmpty()) return null;
        if (REDACTED.equalsIgnoreCase(s)) return null;
        if (s.toLowerCase().startsWith(HEX_PREFIX)) return null;
        return s;
    }

    /** Is the app allowed to see SSIDs at all? (shown in the diagnostics line) */
    static boolean canReadSsid(Context c) {
        try {
            PackageManager pm = c.getPackageManager();
            return pm.checkPermission(android.Manifest.permission.ACCESS_FINE_LOCATION,
                    c.getPackageName()) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * One log line per distinct outcome. The tile refreshes on every shade open
     * and on every WiFi broadcast, so an unconditional line would flood logcat.
     */
    private static String lastLog;
    private static void logOnce(Context c, String source, String ssid, boolean ok) {
        String key = ok + "|" + source + "|" + ssid;
        if (key.equals(lastLog)) return;
        lastLog = key;
        if (ok) {
            Log.i(TAG, "ssid: \"" + ssid + "\" via " + source);
        } else {
            Log.w(TAG, "ssid: unavailable (no probe returned a name; fine-location="
                    + canReadSsid(c) + ") -> no subtitle");
        }
    }

    /** Cut a long SSID so the tile keeps one readable line (SystemUI truncates anyway). */
    static String shorten(String ssid, int max) {
        if (ssid == null) return null;
        if (ssid.length() <= max) return ssid;
        return ssid.substring(0, Math.max(1, max - 1)) + "\u2026";
    }
}
