package com.example.apptrigger;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.os.IBinder;
import android.os.Looper;
import android.os.UserManager;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.widget.Toast;

/**
 * v66: one-tap WiFi tile for the Quick Settings shade ("drop area").
 *
 * A15/16 hide WiFi behind the "Internet" tile (two taps). This tile is a
 * first-level switch. The platform blocks WifiManager.setWifiEnabled() for
 * ordinary third-party apps, but this app already holds WRITE_SECURE_SETTINGS
 * (adb grant on debug builds / priv-app signature on production), so direct
 * toggle is attempted first. If that is denied, we do NOT pretend success and
 * we do NOT give up: v70.16 retries through SystemUI's own Internet tile
 * (privileged, so the trough-ROM restriction does not apply). Opening the
 * system WiFi page is the last resort, only before unlock where the panel path
 * cannot run at all.
 *
 * Long press always goes to the WiFi details page (ACTION_WIFI_SETTINGS).
 */
public final class WifiTileService extends TileService {
    private static final String TAG = "WifiTile";
    private static String lastResult = "idle";
    private final Handler h = new Handler(Looper.getMainLooper());

    /**
     * v70.3: WiFi can be flipped by anybody (Settings, the system Internet tile,
     * a factory test, our own panel path). Without listening to the state
     * broadcast the tile keeps showing the cached value — user reported
     * "wifi is on, the toggle shows off". Registered only while the tile is
     * visible, so there is no background cost.
     */
    private BroadcastReceiver wifiRx;

    /** v70.15: broadcasts are ours only while the tile service lives. */
    private BroadcastReceiver unlockRx;

    /**
     * v70.15: this tile is directBootAware, so it is also bound BEFORE the user
     * unlocks (that is the only way SystemUI can bind it while the shade is up
     * on a locked phone). In that window credential-encrypted storage is not
     * available and every SharedPreferences read throws, so the code must ask
     * first — see WifiMode / Prefs.
     */
    private boolean locked() {
        try {
            UserManager um = (UserManager) getSystemService(Context.USER_SERVICE);
            return um != null && !um.isUserUnlocked();
        } catch (Throwable t) {
            return false;
        }
    }

    // v70.23: lifecycle accounting. Two ints, one log line per event — enough to
    // tell "destroyed then recreated" from "a second instance appeared", which is
    // what the once-per-hour 'tile service created' lines needed to answer.
    private static int instancesCreated, instancesDestroyed;
    private int instance;

    @Override public void onCreate() {
        super.onCreate();
        instance = ++instancesCreated;
        Log.i(TAG, "tile service created #" + instance
                + " alive=" + (instancesCreated - instancesDestroyed)
                + " pid=" + android.os.Process.myPid()
                + " (locked=" + locked() + ")");
        // v70.15: once the user unlocks, the mode prefs become readable again —
        // repaint so the tile does not keep the pre-unlock rendering.
        unlockRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                Log.i(TAG, "user unlocked -> refresh");
                h.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 300);
            }
        };
        try {
            registerReceiver(unlockRx, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
        } catch (Throwable t) {
            Log.w(TAG, "unlock rx failed: " + t);
            unlockRx = null;
        }
    }

    @Override public void onDestroy() {
        super.onDestroy();
        instancesDestroyed++;
        Log.i(TAG, "tile service destroyed #" + instance
                + " alive=" + (instancesCreated - instancesDestroyed));
        if (unlockRx != null) {
            try { unregisterReceiver(unlockRx); } catch (Throwable t) { }
            unlockRx = null;
        }
    }

    @Override public IBinder onBind(Intent intent) {
        Log.i(TAG, "onBind #" + instance + " action="
                + (intent == null ? "null" : intent.getAction()));
        return super.onBind(intent);
    }

    @Override public void onStartListening() {
        super.onStartListening();
        Log.i(TAG, "onStartListening #" + instance + " (tile="
                + (getQsTile() == null ? "null" : "ok") + ")");
        // v70.27: the unconditional 400 ms repaint cost one extra updateTile()
        // IPC on every shade open even when the first paint had already
        // succeeded (measured: 55 paints for 8 taps on a v70.23 device). Keep
        // the retry only for the case it was written for — tile still null.
        satisfied = false;
        refresh();
        registerWifiRx();
        if (!satisfied) {
            h.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 400);
        }
    }

    @Override public void onStopListening() {
        super.onStopListening();
        Log.i(TAG, "onStopListening #" + instance);
        unregisterWifiRx();
    }

    private void registerWifiRx() {
        if (wifiRx != null) return;
        wifiRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                Log.i(TAG, "wifi state broadcast -> refresh");
                optimistic = null;   // real state wins from now on
                h.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 150);
            }
        };
        IntentFilter f = new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION);
        // v70.40: the radio being ON is not the same as being CONNECTED, and the
        // subtitle shows the SSID — so also listen for join/leave of a network.
        f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        try {
            registerReceiver(wifiRx, f);
        } catch (Throwable t) {
            Log.w(TAG, "register wifi rx failed: " + t);
            wifiRx = null;
        }
    }

    private void unregisterWifiRx() {
        if (wifiRx == null) return;
        try { unregisterReceiver(wifiRx); } catch (Throwable t) { }
        wifiRx = null;
    }

    @Override public void onTileAdded() {
        super.onTileAdded();
        refresh();
    }

    /**
     * v70: the path is decided per direction by WifiMode, so one build serves
     * ROMs that never prompt (value 1), ROMs that prompt only on enable
     * (value 3) and ROMs that prompt both ways (value 2). See WifiMode.
     */
    @Override public void onClick() {
        super.onClick();
        boolean on = isOn(this);
        boolean want = !on;
        // v70.15: before unlock the mode prefs are unreadable and the a11y
        // service (CE storage) is not bound, so the only path that can work is
        // the direct one.
        boolean locked = locked();
        boolean direct = locked
                || (on ? WifiMode.directOff(this) : WifiMode.directOn(this));
        Log.i(TAG, "onClick: current=" + (on ? "ON" : "OFF")
                + " want=" + (want ? "ON" : "OFF")
                + " mode=" + (locked ? "locked-pre-unlock" : String.valueOf(WifiMode.effectiveMode(this)))
                + " path=" + (direct ? "direct" : "internet-panel"));
        // v70.7: paint the requested state right away, then let the real state
        // (broadcast) take over. See the optimistic field.
        optimistic = Boolean.valueOf(want);
        runToggle(want, direct, locked);
        refresh();
    }

    private void runToggle(boolean want, boolean direct, boolean locked) {
        if (direct) {
            int r = applyDirect(this, want);
            if (r > 0) {
                lastResult = "direct setWifiEnabled(" + want + ") accepted";
                Log.i(TAG, lastResult);
                refreshSoon();
            } else if (locked) {
                // Before unlock the a11y service (CE storage) is not bound, so
                // the panel path cannot run — Settings stays the only option.
                optimistic = null;
                lastResult = "direct blocked before unlock — opened WiFi settings";
                Log.i(TAG, lastResult);
                openWifiSettings();
            } else {
                // v70.16: a ROM that refuses setWifiEnabled() for third-party
                // callers (HMD Fusion: "setWifiEnabled in Airplane mode: only
                // Settings can toggle wifi") used to dump the user into the
                // WiFi settings page on every tap. Retry through SystemUI's own
                // Internet tile instead — same path as value 2 — and record the
                // direction as "needs panel" so detection stops picking value 1
                // for this ROM. Settings is now only a last resort.
                WifiMode.note(this, want, true);
                lastResult = "direct refused — retrying via Internet panel (want "
                        + (want ? "ON" : "OFF") + ")";
                Log.i(TAG, lastResult);
                WifiViaInternet.arm(this, want);
                refreshSoon();
                clearOptimisticLater(6000);
            }
        } else {
            WifiViaInternet.arm(this, want);
            lastResult = "via Internet panel (want " + (want ? "ON" : "OFF") + ")";
            Log.i(TAG, lastResult);
            refreshSoon();
        }
    }

    private void refreshSoon() {
        // v70.27: the 2500 ms follow-up was a pure duplicate. The optimistic
        // value it repaints is only ever cleared by the wifi-state broadcast,
        // and that broadcast already repaints ~150 ms after it lands — so the
        // late paint either repeats a state that is already on screen or
        // repeats the same optimistic value. One follow-up stays as the safety
        // net for ROMs with a slow or missing broadcast.
        h.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 700);
    }

    /**
     * v70.16: the optimistic icon is normally dropped by the first
     * WIFI_STATE_CHANGED broadcast. If the retry never gets there (a11y dead,
     * panel path failed) nothing would clear it and the tile would keep showing
     * a state that is not true, so expire it explicitly.
     */
    private void clearOptimisticLater(long ms) {
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (optimistic == null) return;
                optimistic = null;
                Log.i(TAG, "optimistic expired -> repaint from real state");
                refresh();
            }
        }, ms);
    }

    private void openWifiSettings() {
        Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivityAndCollapse(i);
        } catch (Throwable t) {
            try { startActivity(i); }
            catch (Throwable t2) { Log.w(TAG, "open WiFi settings failed: " + t2); }
        }
    }

    /**
     * Policy-driven toggle for the config screen ("Toggle WiFi now") — exactly
     * what a tile click does, minus the shade.
     *
     * @return 1 = request accepted (direct or panel armed), 0 = direct refused,
     *         -1 = no WifiManager
     */
    public static int toggle(Context c) {
        boolean on = isOn(c);
        boolean want = !on;
        boolean direct = on ? WifiMode.directOff(c) : WifiMode.directOn(c);
        Log.i(TAG, "toggle() want=" + (want ? "ON" : "OFF")
                + " mode=" + WifiMode.effectiveMode(c) + " direct=" + direct);
        if (direct) {
            int r = applyDirect(c, want);
            if (r > 0) return r;
            // v70.16: same self-healing retry as a tile tap.
            WifiMode.note(c, want, true);
            lastResult = "direct refused — retrying via Internet panel (want "
                    + (want ? "ON" : "OFF") + ")";
            Log.i(TAG, lastResult);
            WifiViaInternet.arm(c, want);
            return 1;
        }
        WifiViaInternet.arm(c, want);
        lastResult = "armed Internet panel (want " + (want ? "ON" : "OFF") + ")";
        Log.i(TAG, lastResult);
        return 1;
    }

    /**
     * Direct WifiManager path (value 1 and the OFF half of value 3).
     *
     * WifiOneTap is armed for BOTH directions: it auto-confirms the platform
     * dialog if one appears, and reports back whether one appeared at all, so
     * WifiMode can learn this ROM's behaviour from real use.
     */
    public static int applyDirect(Context c, boolean target) {
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            lastResult = "no WifiManager";
            return -1;
        }
        boolean ok = false;
        Throwable failure = null;
        try { ok = wm.setWifiEnabled(target); }
        catch (Throwable t) { failure = t; }
        lastResult = "setWifiEnabled(" + target + ") -> " + ok
                + (failure == null ? "" : " threw " + failure);
        Log.i(TAG, lastResult);
        if (ok) {
            boolean watch = false;
            try { watch = WifiMode.needsPopupWatch(c, target); } catch (Throwable t) { }
            if (watch) WifiOneTap.arm(c, target);
        }
        return ok ? 1 : 0;
    }

    /** v69 fallback entry used when the Internet-panel sequence times out. */
    public static int toggleDirect(Context c, boolean target) {
        int r = applyDirect(c, target);
        Log.i(TAG, "fallback direct(" + target + ") -> " + r);
        return r;
    }

    public static boolean isOn(Context c) {
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        return wm != null && wm.isWifiEnabled();
    }

    public static String status() {
        return lastResult;
    }

    // ---- v70.19: is our tile in Quick Settings? ---------------------------

    /**
     * Read-only probe. SystemUI keeps {@code Settings.Secure.SYSUI_QS_TILES} in
     * sync with its tile list, so this is the cheapest honest answer to "is the
     * tile there" without binding the tile.
     */
    public static boolean inQs(Context c) {
        try {
            String v = Settings.Secure.getString(c.getContentResolver(), "sysui_qs_tiles");
            return v != null && v.contains(c.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Ask SystemUI to add the tile.
     *
     * A13+ public API TileService.requestAddTileService (reflected: the android.jar
     * we compile against does not stub it). It may show the system's one-time
     * "add tile?" confirmation — that is the platform's rule, not ours.
     */
    public static boolean addTile(Context c) {
        ComponentName cn = new ComponentName(c, WifiTileService.class);
        // A previous "switch off" may have disabled the component.
        try {
            c.getPackageManager().setComponentEnabledSetting(cn,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP);
        } catch (Throwable t) { }
        if (inQs(c)) return true;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                java.lang.reflect.Method m = TileService.class.getMethod(
                        "requestAddTileService", ComponentName.class,
                        CharSequence.class, Icon.class, java.util.concurrent.Executor.class,
                        java.util.function.Consumer.class);
                m.invoke(null, new ComponentName(c, WifiTileService.class), "WiFi",
                        Icon.createWithResource(c, R.drawable.ic_wifi_tile),
                        new java.util.concurrent.Executor() {
                            @Override public void execute(Runnable r) {
                                new Handler(Looper.getMainLooper()).post(r);
                            }
                        },
                        new java.util.function.Consumer<Integer>() {
                            @Override public void accept(Integer result) {
                                Log.i(TAG, "requestAddTileService result=" + result);
                            }
                        });
                // The system may still be showing its confirmation UI — report
                // what the tile list actually says within ~1.2 s.
                return settledPresent(c, 1200);
            } catch (Throwable t) {
                Log.w(TAG, "requestAddTileService unavailable: " + t);
            }
        }
        // Fallback (A12 and older, or the API above is missing): hidden
        // StatusBarManager.addTile. Allowed to reflect because this app targets
        // SDK 28 (pre-P hidden-API enforcement).
        try {
            Object sbm = c.getSystemService(Context.STATUS_BAR_SERVICE);
            if (sbm != null) {
                java.lang.reflect.Method m = sbm.getClass().getMethod("addTile", ComponentName.class);
                m.invoke(sbm, new ComponentName(c, WifiTileService.class));
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "StatusBarManager.addTile failed: " + t);
        }
        return false;
    }

    /**
     * Remove the tile.
     *
     * There is no public API for "remove my tile". The hidden
     * {@code StatusBarManager.remTile(ComponentName)} is the direct path; writing
     * {@code sysui_qs_tiles} ourselves only helps on ROMs where SystemUI does not
     * immediately rewrite that key (measured 2026-12-01: A15 HMD honours the
     * write, Pixel 10 / A17 restores it within ~50 ms).
     *
     * @return true when the tile is gone afterwards (verified, not assumed).
     */
    public static boolean removeTile(Context c) {
        ComponentName cn = new ComponentName(c, WifiTileService.class);
        // Measured 2026-12-01 on A15 HMD and A17 Pixel — the platform offers NO
        // third-party removal path:
        //   - TileService: add-only (requestAddTileService).
        //   - StatusBarManager.remTile / IStatusBarService.remTile: gone
        //     (NoSuchMethodException on both).
        //   - "cmd statusbar remove-tile": works, but needs android.permission
        //     .STATUS_BAR (verified: "Neither user 10252 nor current process has
        //     android.permission.STATUS_BAR").
        //   - "settings put secure sysui_qs_tiles": SystemUI rewrites the key from
        //     its own list within tens of ms.
        // What we CAN do is make the component unavailable, which is what makes
        // SystemUI drop the slot: disable it and see whether the list shrinks.
        try {
            c.getPackageManager().setComponentEnabledSetting(cn,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP);
            Log.i(TAG, "tile component disabled");
        } catch (Throwable t) {
            Log.w(TAG, "cannot disable tile component: " + t);
        }
        boolean gone = settledGone(c, 1200);
        // v70.33: always leave the component ENABLED again, even when the removal
        // worked. A disabled component is invisible to the QS editor, so "switch
        // the tile off" used to lock the user out of adding it back by hand — the
        // only remaining entry was our own checkbox (measured 2026-12-01, A15 HMD:
        // tile gone while the component stayed DISABLED). Enabling the component
        // does NOT re-insert the tile: only the QS list (sysui_qs_tiles) does.
        try {
            c.getPackageManager().setComponentEnabledSetting(cn,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP);
            Log.i(TAG, "tile component re-enabled (addable) gone=" + gone);
        } catch (Throwable t) { }
        if (!gone) return false;            // SystemUI kept the slot — tile is there
        // Some ROMs rebuild the list from their own cache right after the
        // component comes back; re-verify so the checkbox never lies.
        if (settledPresent(c, 400)) {
            Log.i(TAG, "tile came back after re-enable -> still present");
            return false;
        }
        return true;
    }

    /**
     * True only when the tile is STILL absent after a short settle: SystemUI
     * rewrites {@code sysui_qs_tiles} from its own list within tens of ms, so a
     * single early "gone" reading is a false positive (measured: reported ok,
     * tile came back 300 ms later).
     */
    private static boolean settledPresent(Context c, long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            if (inQs(c)) return true;
            try { Thread.sleep(50); } catch (InterruptedException e) { break; }
        }
        return inQs(c);
    }

    private static boolean settledGone(Context c, long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            try { Thread.sleep(50); } catch (InterruptedException e) { break; }
        }
        return !inQs(c);
    }

    /**
     * v70.7: optimistic visual state for the tile icon ONLY.
     *
     * The radio itself cannot be hurried: on a ROM that forces the third-party
     * confirmation dialog, WiFi really becomes ENABLED ~1.0 s after the tap
     * (measured 18:25, A16: setWifiEnabled 01.012 -> dialog 01.623 -> ACTIVE
     * 02.077). Waiting for that to repaint the tile is what feels "slow,
     * especially for on". So the tile is painted with the requested state
     * immediately, and the first WIFI_STATE_CHANGED broadcast (or any other
     * refresh) drops the override and repaints from the real state. This does
     * not fake the state to anything else — it only removes up to ~1 s of
     * "icon still shows the old value" lag.
     */
    private Boolean optimistic;
    /** v70.24: dedupe of updateTile() IPC + log spam (see refresh()). */
    private long lastPaintAt, lastPaintLog;
    private boolean lastPaintedOn;
    /** v70.40: SSID currently painted — part of the dedupe key, not just the state. */
    private String lastPaintedSsid;
    private long lastRebind;

    /**
     * v70.27: true once the current onStartListening() has a tile that either
     * got painted or was already showing the right state. Only a null tile
     * leaves it false, which is the one case that still needs the 400 ms retry.
     */
    private boolean satisfied;

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) {
            // v70.12: SystemUI stops listening while the Internet dialog is up
            // and does not always re-arm afterwards (we saw the tile freeze at
            // "WiFi, Off" while WiFi was on, and at "Unavailable" right after an
            // APK update). Ask SystemUI to bind/listen again, throttled.
            long now = SystemClock.uptimeMillis();
            if (now - lastRebind > 2000) {
                lastRebind = now;
                try {
                    TileService.requestListeningState(this,
                            new ComponentName(this, WifiTileService.class));
                    Log.i(TAG, "refresh tile=null -> requested listening state");
                } catch (Throwable x) { }
            }
            return;
        }
        boolean on = optimistic != null ? optimistic.booleanValue() : isOn(this);
        // v70.40: the tile shows the joined network's name in the sub text. Only
        // a REAL name is ever painted — when the platform redacts the SSID the
        // subtitle stays empty instead of showing "<unknown ssid>".
        String ssid = on ? WifiName.shorten(WifiName.connectedSsid(this), 24) : null;
        // v70.24/v70.27 (light resources): a single tap used to fire refresh()
        // from onClick, the wifi-state broadcast, refreshSoon() x2 and the
        // onStartListening retry — 6.9 updateTile() IPCs per tap were measured
        // (55 paints / 8 taps). updateTile() is an IPC to SystemUI, so:
        //   - same state within 800 ms is never worth a second paint;
        //   - a real state change is never swallowed (the guard also requires
        //     on == lastPaintedOn), so this is side-effect free.
        // v70.40: the SSID joins the guard — a network change repaints at once,
        // repeating the same (state, name) pair still does not.
        long now = SystemClock.uptimeMillis();
        boolean sameSsid = ssid == null ? lastPaintedSsid == null : ssid.equals(lastPaintedSsid);
        if (on == lastPaintedOn && sameSsid && now - lastPaintAt < 800L) {
            satisfied = true;   // tile already shows the right state
            return;
        }
        if (on != lastPaintedOn || !sameSsid || now - lastPaintLog > 1000L) {
            lastPaintLog = now;
            Log.i(TAG, "refresh tile=" + (t == null ? "null" : "ok")
                    + " state=" + (on ? "ACTIVE" : "INACTIVE")
                    + " ssid=" + (ssid == null ? "none" : "\"" + ssid + "\""));
        }
        lastPaintAt = now;
        lastPaintedOn = on;
        lastPaintedSsid = ssid;
        if (t == null) return;
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("WiFi");
        // Tile#setSubtitle is API 29+ (minSdk is 29); guarded because a few ROMs
        // ship a broken Tile implementation that throws from the setter.
        try { t.setSubtitle(ssid); } catch (Throwable x) { Log.w(TAG, "setSubtitle: " + x); }
        t.setContentDescription(on
                ? (ssid == null ? "WiFi on — tap to turn off"
                                : "WiFi on, " + ssid + " — tap to turn off")
                : "WiFi off — tap to turn on");
        t.setIcon(Icon.createWithResource(this, R.drawable.ic_wifi_tile));
        t.updateTile();
        satisfied = true;
    }
}
