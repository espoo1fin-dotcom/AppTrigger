package com.example.apptrigger;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;

/** v67: Quick Settings long-press target. SystemUI launches this instead of
 *  App info because of the QS_TILE_PREFERENCES intent-filter. */
public final class WifiPrefsActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); } catch (Throwable t) { }
        finish();
    }
}
