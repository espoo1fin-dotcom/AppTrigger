package com.example.apptrigger;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.PowerManager;
import android.util.Log;

/**
 * Single gate for "is detection allowed right now".
 *
 * Detection is suspended when the screen is off or the keyguard (lock screen)
 * is up. On screen-off we restore normal settings once so the lock screen is
 * never inverted; no further detection work runs during the pause. The
 * watcher reconciles against real foreground state on unlock.
 *
 * The receiver is registered dynamically (ACTION_SCREEN_ON/OFF and
 * ACTION_USER_PRESENT are not reliable as manifest receivers on Android 8+).
 * Both long-lived components (the accessibility service and the foreground
 * watcher) register, so at least one receiver stays alive in normal use.
 */
public final class ScreenGate {
    private static final String TAG = "ScreenGate";

    private static final Object LOCK = new Object();
    private static int refs = 0;
    private static Context app;
    private static Receiver receiver;
    private static volatile boolean screenOn = true;
    private static volatile Runnable onGateChange;

    private ScreenGate() {}

    /** One listener is enough: the watcher uses it to restart its poll. */
    public static void setOnGateChange(Runnable r) { onGateChange = r; }

    public static synchronized void register(Context c) {
        if (c == null) return;
        if (app == null) app = c.getApplicationContext();
        if (++refs != 1) return;
        screenOn = interactive(app);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        receiver = new Receiver();
        try {
            app.registerReceiver(receiver, f);
            Log.i(TAG, "registered, initial=" + reason(app));
        } catch (Throwable t) {
            Log.w(TAG, "register failed: " + t.getMessage());
            receiver = null;
        }
    }

    public static synchronized void unregister(Context c) {
        if (refs <= 0) return;
        if (--refs > 0) return;
        if (receiver != null) {
            try { app.unregisterReceiver(receiver); }
            catch (Throwable t) { Log.w(TAG, "unregister failed: " + t.getMessage()); }
            receiver = null;
        }
        app = null;
    }

    /** True only when enabled, screen on, device interactive and unlocked. */
    public static boolean allowed(Context c) {
        if (!Prefs.enabled(c)) return false;
        if (!screenOn) return false;
        if (!interactive(c)) return false;
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        return km == null || !km.isKeyguardLocked();
    }

    /** Human-readable status, also used by the config screen and watcher logs. */
    public static String reason(Context c) {
        if (!Prefs.enabled(c)) return "PAUSED - monitoring disabled";
        if (!screenOn) return "PAUSED - screen off";
        if (!interactive(c)) return "PAUSED - device not interactive";
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) return "PAUSED - lock screen";
        return "ACTIVE";
    }

    private static boolean interactive(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isInteractive();
    }

    private static final class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                screenOn = false;
                // Lock screen must not inherit the target app's inversion.
                ForegroundTracker.onScreenLocked(c);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                screenOn = true;
                IdleGate.reset();   // v33: waking the screen is user activity
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                screenOn = true;
                IdleGate.reset();   // v33: unlocking must never be "idle"
                // Re-apply target state immediately if it is already on top.
                ForegroundTracker.onUnlocked(c);
            }
            Log.i(TAG, "event " + action + " -> " + reason(app));
            Runnable r = onGateChange;
            if (r != null) r.run();
        }
    }
}
