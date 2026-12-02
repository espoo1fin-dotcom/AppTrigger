package com.example.apptrigger;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.TileService;
import android.util.Log;

/** Restart the watcher after boot if monitoring is enabled. */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context c, Intent intent) {
        try {
            TileService.requestListeningState(c,
                    new ComponentName(c, WifiTileService.class));
        } catch (Throwable t) { }
        Log.i(TAG, "boot received");
        ForegroundTracker.reset(c);
        if (Prefs.enabled(c)) ForegroundWatcherService.start(c);
        // v56: SmartDark is a volatile system property, so it is back to "off" after
        // every power cycle. Try the silent (privileged) write here; on a normal
        // retail device this is a no-op and the user uses the one-tap button instead.
        try {
            SmartDark.armBoot(c);
        } catch (Throwable t) {
            Log.w(TAG, "smartdark at boot failed: " + t);
        }
        // v65: on this ROM the a11y service is enabled but NOT bound after boot
        // ("Ignoring non-encryption-aware service"). Re-writing the two secure
        // settings re-triggers the bind; onServiceConnected then does the SmartDark
        // catch-up (and also re-arms the watcher). Idempotent — safe every boot.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    android.provider.Settings.Secure.putString(
                            c.getContentResolver(),
                            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            "com.example.apptrigger/com.example.apptrigger.TriggerAccessibilityService");
                    android.provider.Settings.Secure.putInt(
                            c.getContentResolver(),
                            android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                    Log.i(TAG, "a11y rebind written at boot");
                } catch (Throwable t) {
                    Log.w(TAG, "a11y rebind failed: " + t);
                }
            }
        }, 3000L);
    }
}
