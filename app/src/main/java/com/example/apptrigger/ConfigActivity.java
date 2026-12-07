package com.example.apptrigger;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.quicksettings.TileService;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Simple configuration screen: package list, permissions, detection toggles, status. */
public class ConfigActivity extends Activity {
    private TextView targetHint;
    private TextView statusView;
    private TextView powerNote;
    private CheckBox restoreBox;
    /** v70.34: START / STOP each own two independent actions + one order. */
    private CheckBox startDarkBox, startInvertBox, stopDarkBox, stopInvertBox;
    private Button startOrderBtn, stopOrderBtn;
    private TextView planView;
    /** v70.37: red banner shown when the accessibility service is not bound. */
    private TextView a11yWarn;
    /** v70.38: the three permission buttons, painted green once granted. */
    private Button permSecure, permUsage, permA11y, permLoc;
    private int permColorDefault;
    /** v70.40: request code for the optional location grant (WiFi name in the tile). */
    private static final int REQ_LOCATION = 1;
    private CheckBox idleStopBox;
    private CheckBox autoInstallBox;
    private CheckBox smartDarkBox;
    private CheckBox smartDarkAutoBox;
    /** v70.19: guard so a programmatic repaint does not re-run the add/remove action. */
    private boolean qsRepaint;
    private EditText idleTimeoutEdit;
    private Switch watcherSwitch;
    private boolean diagnosticsVisible = false;
    private boolean syncingSwitch = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        setContentView(sv);

        addTitle(root, "AppTrigger — app start/stop → system setting change");

        // Single master switch at the very top. It is the one and only control:
        // toggles both the persisted enabled flag (honoured by BootReceiver and
        // ForegroundTracker) and the watcher service process.
        watcherSwitch = new Switch(this);
        watcherSwitch.setText("Monitoring  (start / stop)");
        watcherSwitch.setTextSize(16);
        watcherSwitch.setChecked(Prefs.enabled(this));
        root.addView(watcherSwitch, lp());
        watcherSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                if (syncingSwitch) return;   // programmatic state refresh, not a user tap
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_ENABLED, checked).apply();
                if (checked) {
                    ForegroundWatcherService.start(ConfigActivity.this);
                    toast("monitoring started");
                } else {
                    ForegroundTracker.reset(ConfigActivity.this);
                    ForegroundWatcherService.stop(ConfigActivity.this);
                    toast("monitoring stopped");
                }
                refreshA11yWarn();
            }
        });

        // v70.37: Android disables an app's accessibility service on EVERY package
        // update (measured on Skyline: after installing 106 the list went to null).
        // Detection then silently degrades to UsageStats, which is late and out of
        // order on HMD — the app just looked "broken" with no explanation. Say it.
        a11yWarn = new TextView(this);
        a11yWarn.setTextSize(12);
        a11yWarn.setPadding(0, dp(4), 0, dp(8));
        a11yWarn.setVisibility(View.GONE);
        a11yWarn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                catch (Throwable t) { toast("cannot open accessibility settings"); }
            }
        });
        root.addView(a11yWarn, lp());

        addTitle(root, "1. Target app package(s) — pick from the installed list");
        Button pickBtn = addButton(root, "Pick installed app(s)…  (A→Z list with icons)");
        pickBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPackagePicker(); }
        });
        // v70.31: manual text entry removed on request — the picker is the only
        // input path, so what is stored can never drift from what is displayed.
        targetHint = new TextView(this);
        targetHint.setTextSize(12);
        targetHint.setText("Current target(s): " + Prefs.targets(this));
        root.addView(targetHint, lp());

        // ---- 2. START / STOP actions -------------------------------------------
        // v70.34: "light/dark" and "reverse colour" used to be welded together in both
        // directions. They are now four independent switches (two per phase) plus a
        // per-phase write order, so an end user can e.g. only flip reverse colour on
        // entry and only restore the theme on exit.
        addTitle(root, "2. What happens on start / stop — two actions, independent");

        addSubTitle(root, "START — a target app comes to the front");
        startDarkBox = new CheckBox(this);
        startDarkBox.setText("Change light/dark mode  (→ light)");
        startDarkBox.setChecked(Prefs.startDark(this));
        root.addView(startDarkBox, lp());
        startDarkBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_START_DARK, checked).apply();
                refreshPlan();
            }
        });

        startInvertBox = new CheckBox(this);
        startInvertBox.setText("Turn ON reverse colour (inverse)");
        startInvertBox.setChecked(Prefs.startInvert(this));
        root.addView(startInvertBox, lp());
        startInvertBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_START_INVERT, checked).apply();
                refreshPlan();
            }
        });

        startOrderBtn = addButton(root, startOrderText());
        startOrderBtn.setGravity(Gravity.LEFT);
        startOrderBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showOrderPicker(true); }
        });

        addSubTitle(root, "STOP — the target app leaves the front");
        stopDarkBox = new CheckBox(this);
        stopDarkBox.setText("Change light/dark mode  (→ dark, or restore the original)");
        stopDarkBox.setChecked(Prefs.stopDark(this));
        root.addView(stopDarkBox, lp());
        stopDarkBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_STOP_DARK, checked).apply();
                refreshPlan();
            }
        });

        stopInvertBox = new CheckBox(this);
        stopInvertBox.setText("Turn OFF reverse colour (inverse)");
        stopInvertBox.setChecked(Prefs.stopInvert(this));
        root.addView(stopInvertBox, lp());
        stopInvertBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_STOP_INVERT, checked).apply();
                refreshPlan();
            }
        });

        stopOrderBtn = addButton(root, stopOrderText());
        stopOrderBtn.setGravity(Gravity.LEFT);
        stopOrderBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showOrderPicker(false); }
        });

        restoreBox = new CheckBox(this);
        restoreBox.setText("On exit: restore original values (instead of dark ON + invert OFF)");
        restoreBox.setChecked("restore".equals(Prefs.exitMode(this)));
        root.addView(restoreBox, lp());
        restoreBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putString(Prefs.KEY_EXIT_MODE, checked ? "restore" : "fixed").apply();
                refreshPlan();
            }
        });

        planView = new TextView(this);
        planView.setTextSize(12);
        root.addView(planView, lp());
        refreshPlan();

        // Opt-in only, OFF by default: after N s (configurable) without any touch / click /
        // scroll, stop all detection work. Any touch resumes it immediately.
        idleStopBox = new CheckBox(this);
        idleStopBox.setText(idleStopLabel());
        idleStopBox.setChecked(Prefs.idleStop(this));
        root.addView(idleStopBox, lp());
        idleStopBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_IDLE_STOP, checked).apply();
                IdleGate.reset();
                ForegroundWatcherService.kick(0L);
                toast(checked ? "idle stop enabled — touch to keep detection alive"
                        : "idle stop disabled");
            }
        });

        idleTimeoutEdit = new EditText(this);
        idleTimeoutEdit.setSingleLine(true);
        idleTimeoutEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        idleTimeoutEdit.setText(String.valueOf(Prefs.idleTimeoutSec(this)));
        idleTimeoutEdit.setHint("10-120 seconds");
        root.addView(idleTimeoutEdit, lp());
        addButton(root, "Save idle timeout (10-120 s)").setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    int sec = Integer.parseInt(idleTimeoutEdit.getText().toString().trim());
                    if (sec < 10 || sec > 120) { toast("use 10-120 seconds"); return; }
                    Prefs.get(ConfigActivity.this).edit()
                            .putInt(Prefs.KEY_IDLE_TIMEOUT_SEC, sec).apply();
                    refreshIdleTexts();
                    IdleGate.reset();
                    ForegroundWatcherService.kick(0L);
                    toast("idle timeout = " + sec + "s");
                } catch (NumberFormatException e) {
                    toast("enter a number 10-120");
                }
            }
        });

        powerNote = new TextView(this);
        powerNote.setTextSize(12);
        powerNote.setText(powerNoteText());
        root.addView(powerNote, lp());

        addTitle(root, "3. Permissions (grant in order)");
        permSecure = addButton(root, "A. Grant WRITE_SECURE_SETTINGS (adb, no root)");
        permSecure.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showAdbHint(); }
        });
        permUsage = addButton(root, "B. Open Usage access (fallback detector)");
        permUsage.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); }
                catch (Throwable t) { toast("no usage-access screen on this ROM"); }
            }
        });
        permA11y = addButton(root, "C. Open Accessibility (primary detector)");
        permA11y.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                catch (Throwable t) { toast("no accessibility screen"); }
            }
        });
        // v70.40: optional 4th item. The QS WiFi tile shows the joined network's
        // name, and Android 10+ only hands an app the SSID when it holds a
        // location permission AND the system location switch is on. Without both
        // the tile simply has no subtitle — nothing else depends on this.
        permLoc = addButton(root, "D. Location — show the WiFi name in the tile (optional)");
        permLoc.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { askLocationPermission(); }
        });
        permColorDefault = permSecure.getCurrentTextColor();

        addTitle(root, "4. Manual test (no app needed)");
        addButton(root, "Apply START state (as configured in section 2)").setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { SettingsController.applyTargetState(ConfigActivity.this); refreshStatus(); }
        });
        addButton(root, "Apply STOP state (as configured in section 2)").setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { SettingsController.applyNormalState(ConfigActivity.this); refreshStatus(); }
        });
        addTitle(root, "5. Auto-install clicker — 应用宝 / any batch update");
        // Opt-in only, OFF by default: this one taps INSIDE another app's dialog,
        // so it must never surprise anyone. It only ever touches the system
        // installer window (语言无关: 先按 button1/button2 角色选，再按中英文文案兜底).
        autoInstallBox = new CheckBox(this);
        autoInstallBox.setText("Auto-click the install prompt: “update/install” then “done”");
        autoInstallBox.setChecked(Prefs.autoInstall(this));
        root.addView(autoInstallBox, lp());
        autoInstallBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_AUTO_INSTALL, checked).apply();
                toast(checked ? "auto-install clicker ON" : "auto-install clicker OFF");
                refreshStatus();
            }
        });
        addButton(root, "Click the install prompt on screen NOW (one-shot test)")
                .setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        boolean ok = TriggerAccessibilityService.clickInstallerNow();
                        toast(ok ? "clicked: " + AutoClicker.status()
                                : "no install prompt on screen (or accessibility service off)");
                        refreshStatus();
                    }
                });
        TextView autoNote = new TextView(this);
        autoNote.setTextSize(12);
        autoNote.setText("How it works: 应用宝 → 应用更新 → 一键更新 downloads everything, then hands"
                + " each app to the system installer. This taps the confirm dialog's positive button"
                + " and the success dialog's “done” button, so a batch finishes unattended."
                + " Buttons are chosen by RESOURCE-ID only (install_confirm → android:id/button1,"
                + " install_success → android:id/button2), never by label text, so the language"
                + " of the ROM does not matter. 应用宝's own UI is never touched; an unrecognised"
                + " installer screen is left alone.");
        root.addView(autoNote, lp());

        // ---- 6. SmartDark -------------------------------------------------------
        // Measured on the DUT: this developer option writes ONLY the volatile system
        // property debug.hwui.force_dark — no Settings key exists for it — so it goes
        // back to OFF after every power cycle. A normal, unrooted app cannot write that
        // property, hence the two-step design: silent direct write where the build
        // allows it, and a one-tap UI route (our own accessibility service clicks the
        // switch) for retail devices.
        addTitle(root, "6. SmartDark — dev options “Override force-dark” (default: ON)");
        smartDarkBox = new CheckBox(this);
        smartDarkBox.setText("Keep SmartDark ON (it resets after every power cycle)");
        smartDarkBox.setChecked(Prefs.smartDark(this));
        root.addView(smartDarkBox, lp());
        smartDarkBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_SMART_DARK, checked).apply();
                if (checked) SmartDark.applyIfEnabled(ConfigActivity.this);
                toast(checked ? "SmartDark: keep ON" : "SmartDark: not managed by this app");
                refreshStatus();
            }
        });
        smartDarkAutoBox = new CheckBox(this);
        smartDarkAutoBox.setText("Auto re-enable after boot (flashes Developer options ~2 s)");
        smartDarkAutoBox.setChecked(Prefs.smartDarkAuto(this));
        root.addView(smartDarkAutoBox, lp());
        smartDarkAutoBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton v, boolean checked) {
                Prefs.get(ConfigActivity.this).edit()
                        .putBoolean(Prefs.KEY_SMART_DARK_AUTO, checked).apply();
                toast(checked ? "SmartDark: auto re-enable on boot" : "SmartDark: manual only");
                refreshStatus();
            }
        });
        addButton(root, "Enable SmartDark now — one tap (works unrooted)")
                .setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        // v70.19: when it is ALREADY on, a tap is a "take me there"
                        // request — open Developer options with the row highlighted
                        // instead of silently doing nothing.
                        if (Boolean.TRUE.equals(SmartDark.isOn())) {
                            SmartDark.openRow(ConfigActivity.this);
                            toast("SmartDark is ON — jumped to Developer options → Override force-dark");
                            refreshStatus();
                            return;
                        }
                        boolean started = SmartDark.requestOneTap(ConfigActivity.this);
                        toast(started ? "opening Developer options — it will scroll to the switch"
                                : "already ON (or no Developer options screen)");
                        // The one-tap route needs a few seconds (open → scroll → click).
                        for (long d : new long[]{2500L, 6000L, 12000L, 20000L}) {
                            root.postDelayed(new Runnable() {
                                @Override public void run() { refreshStatus(); }
                            }, d);
                        }
                        refreshStatus();
                    }
                });
        addButton(root, "Read current SmartDark state (refresh)").setOnClickListener(
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toast(SmartDark.status());
                        refreshStatus();
                    }
                });
        TextView darkNote = new TextView(this);
        darkNote.setTextSize(12);
        darkNote.setText("Facts, measured on the DUT: this switch is not a Settings row —"
                + " flipping it changes only the system property debug.hwui.force_dark, which is"
                + " volatile, so it is OFF again after every reboot. Path 1 (silent): the app"
                + " writes the property itself on boot / service start — only allowed on"
                + " privileged builds. Path 2 (this button): the app opens Developer options and"
                + " its own accessibility service scrolls to the row, clicks it, reads the"
                + " property back to confirm, then leaves — no root, no shell, normal retail"
                + " device. Nothing is opened unless you tap the button.");
        root.addView(darkNote, lp());

        // ---- 7. WiFi quick-settings tile -----------------------------------------
        addTitle(root, "7. WiFi tile — one tap toggle, long press for WiFi settings");
        // v70.32: from Android 17 on, Quick Settings already ships separate Wi-Fi
        // and mobile-data toggles, so this app's tile adds nothing. Do not offer it
        // here. The TileService stays installed — the user can still add it by hand
        // from the Quick Settings tile editor.
        if (Build.VERSION.SDK_INT >= 37) {
            android.widget.TextView noTile = new android.widget.TextView(this);
            noTile.setText("Not needed on this Android version — Quick Settings already "
                    + "has its own Wi-Fi and mobile-data toggles. This app's tile is "
                    + "only an option on older releases.");
            noTile.setTextSize(13);
            root.addView(noTile, lp());
        } else {
            // v70.19: "add tile" is now a switch that mirrors reality. ON = tile is in
            // Quick Settings, OFF = removed. Reading the live list (not a stored flag)
            // keeps the switch honest even when the user edits tiles by hand.
            final CheckBox qsTileBox = new CheckBox(this);
            qsTileBox.setText("Add WiFi tile to Quick Settings (default: ON)");
            qsTileBox.setChecked(WifiTileService.inQs(this));
            root.addView(qsTileBox, lp());
            qsTileBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton v, final boolean on) {
                    if (qsRepaint) return;
                    boolean ok;
                    if (on) {
                        ok = WifiTileService.addTile(ConfigActivity.this);
                        toast(ok ? "Add WiFi tile requested — confirm in Quick Settings edit"
                                : "Add refused by this ROM — open Quick Settings → edit tiles");
                    } else {
                        ok = WifiTileService.removeTile(ConfigActivity.this);
                        toast(ok ? "WiFi tile removed from Quick Settings"
                                : "Android forbids an app removing its own tile — "
                                  + "long-press Quick Settings → edit → drag it out");
                    }
                    Log.i("ConfigActivity", "qs tile on=" + on + " ok=" + ok
                            + " inQs=" + WifiTileService.inQs(ConfigActivity.this));
                    // The platform is the source of truth: repaint from the live list
                    // shortly after, so a refused action does not leave a lying switch.
                    v.postDelayed(new Runnable() {
                        @Override public void run() {
                            boolean real = WifiTileService.inQs(ConfigActivity.this);
                            if (qsTileBox.isChecked() == real) return;
                            qsRepaint = true;
                            qsTileBox.setChecked(real);
                            qsRepaint = false;
                        }
                    }, 900);
                    refreshStatus();
                }
            });
        }
        addButton(root, "Toggle WiFi now (needs WRITE_SECURE_SETTINGS)")
                .setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int r = WifiTileService.toggle(ConfigActivity.this);
                        toast(r > 0 ? "WiFi toggle requested — check status"
                                : "blocked — open WiFi settings instead");
                        refreshStatus();
                    }
                });
        TextView wifiNote = new TextView(this);
        wifiNote.setTextSize(12);
        wifiNote.setText("A15/16 hide WiFi behind the Internet tile (two taps). This tile is"
                + " first-level: single click toggles, long press opens WiFi details."
                + " Direct toggle needs WRITE_SECURE_SETTINGS (adb grant / priv-app);"
                + " on a stock unrooted device the tile opens the system WiFi page instead.");
        root.addView(wifiNote, lp());

        // v70.2: toggle method is ONE entry inside section 7 — tap to pick 1/2/3.
        // There is no "auto" entry any more; the first run seeds the value from
        // detection and 2 is the fallback when nothing can be detected.
        final TextView wifiModeView = new TextView(this);
        wifiModeView.setTextSize(12);
        final Button wifiModeBtn = addButton(root, modeButtonText());
        wifiModeBtn.setGravity(Gravity.LEFT);
        wifiModeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showModePicker(wifiModeBtn, wifiModeView); }
        });
        root.addView(wifiModeView, lp());
        wifiModeView.setText(WifiMode.describe(this));
        addButton(root, "Re-detect platform flag")
                .setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        String line = WifiMode.detect(ConfigActivity.this);
                        wifiModeBtn.setText(modeButtonText());
                        wifiModeView.setText(WifiMode.describe(ConfigActivity.this));
                        toast(line);
                        refreshStatus();
                    }
                });

        // Diagnostics (status / last error) are collapsed by default so the
        // normal config screen is clean; tap to expand at the very bottom.
        final Button diagBtn = addButton(root, "Show diagnostics ▾");        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setTextIsSelectable(true);
        statusView.setVisibility(View.GONE);
        root.addView(statusView, lp());
        diagBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                diagnosticsVisible = !diagnosticsVisible;
                statusView.setVisibility(diagnosticsVisible ? View.VISIBLE : View.GONE);
                diagBtn.setText(diagnosticsVisible ? "Hide diagnostics ▴" : "Show diagnostics ▾");
                if (diagnosticsVisible) refreshStatus();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // setChecked(true) on an already-checked switch does not fire the
        // listener (e.g. after install -r or activity recreation). Make the
        // master switch's intent authoritative: monitoring ON => service alive.
        if (Prefs.enabled(this) && !ForegroundWatcherService.isRunning()) {
            ForegroundWatcherService.start(this);
        }
        if (watcherSwitch != null) {
            syncingSwitch = true;
            watcherSwitch.setChecked(Prefs.enabled(this));
            syncingSwitch = false;
        }
        refreshA11yWarn();
        refreshPermColors();
        if (diagnosticsVisible) refreshStatus();
    }

    /**
     * v70.38: paint each permission button green when that permission is already
     * granted, so the section answers "what is left to do?" at a glance instead of
     * making the user tap through three system screens to find out.
     */
    private void refreshPermColors() {
        if (permSecure == null) return;
        setGranted(permSecure, hasSecureSettings());
        setGranted(permUsage, hasUsageAccess());
        setGranted(permA11y, !a11yMissing());
        // v70.40: D is blue only when it will actually work, i.e. permission
        // granted AND the system location switch on — the SSID is redacted when
        // either is missing (measured on HYMA_A10/A16), so a permission-only
        // "blue" would be a lie.
        if (permLoc != null) {
            boolean granted = hasLocationPermission();
            boolean on = locationSwitchOn();
            setGranted(permLoc, granted && on);
            permLoc.setText(!granted
                    ? "D. Location — show the WiFi name in the tile (optional)"
                    : (on ? "D. Location — WiFi name in the tile: ready"
                          : "D. Location — permission ok, system location is OFF"));
        }
    }

    /** v70.40: ACCESS_FINE_LOCATION is what unlocks the SSID (see WifiName). */
    private boolean hasLocationPermission() {
        try {
            return checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** v70.40: an app with the permission still sees "&lt;unknown ssid&gt;" when the
     *  system location switch is off — so the switch is part of the requirement. */
    private boolean locationSwitchOn() {
        try {
            android.location.LocationManager lm =
                    (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
            return lm != null && lm.isLocationEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Tap on D: ask for the permission, then for the switch, then say it is ready. */
    private void askLocationPermission() {
        if (!hasLocationPermission()) {
            try {
                requestPermissions(new String[] {
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION }, REQ_LOCATION);
                toast("grant location so the WiFi tile can read the network name");
            } catch (Throwable t) {
                toast("no permission dialog on this ROM: " + t);
            }
            return;
        }
        if (!locationSwitchOn()) {
            try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
            catch (Throwable t) { toast("no location settings screen"); }
            return;
        }
        toast("ready — the WiFi tile shows the connected network name");
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_LOCATION) {
            refreshPermColors();
            refreshStatus();
        }
    }

    private void setGranted(Button b, boolean granted) {
        // v70.38: a granted permission is painted blue + bold. 0xFF1E88E5 is
        // readable on both the light and the dark rendering of
        // Theme.Material.Light (the Skyline renders this page dark).
        b.setTextColor(granted ? 0xFF1E88E5 : permColorDefault);
        b.setTypeface(null, granted ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    /** WRITE_SECURE_SETTINGS is signature|privileged; checkSelfPermission is honest
     *  for a `pm grant`ed normal app (unlike PACKAGE_USAGE_STATS, see below). */
    private boolean hasSecureSettings() {
        try {
            return checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Usage access is an AppOps, not a runtime permission — ask the AppOps service. */
    private boolean hasUsageAccess() {
        try {
            android.app.AppOpsManager ao =
                    (android.app.AppOpsManager) getSystemService(APP_OPS_SERVICE);
            if (ao == null) return false;
            return ao.checkOpNoThrow("android:get_usage_stats",
                    android.os.Process.myUid(), getPackageName())
                    == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * v70.37: warn when the accessibility service is really gone. A service that is
     * merely mid-reconnect still reports bound, so that case never nags the user.
     */
    private void refreshA11yWarn() {
        if (a11yWarn == null) return;
        boolean warn = Prefs.enabled(this) && a11yMissing();
        a11yWarn.setVisibility(warn ? View.VISIBLE : View.GONE);
        if (warn) {
            a11yWarn.setText("⚠ Accessibility service is OFF — Android turns it off on "
                    + "every app update. Detection is now running on usage stats only: "
                    + "returning from recents can take seconds or be missed entirely.\n"
                    + "Tap here to turn it back on.");
        }
    }

    /** True only when the service is neither bound nor listed+enabled in settings. */
    private boolean a11yMissing() {
        if (ForegroundTracker.isAccessibilityBound()) return false;
        try {
            String list = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String on = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED);
            boolean listed = list != null && list.contains(getPackageName());
            return !(listed && "1".equals(on));
        } catch (Throwable t) {
            return false;   // unknown -> never nag on a guess
        }
    }

    /** One row of the picker: package + display label (kept mutable for re-sorting). */
    private static final class PickRow {
        final String pkg;
        final String label;
        PickRow(String pkg, String label) { this.pkg = pkg; this.label = label; }
    }

    /** getApplicationIcon() is the expensive call; 300+ apps scroll a lot. */
    private final java.util.HashMap<String, android.graphics.drawable.Drawable> iconCache =
            new java.util.HashMap<String, android.graphics.drawable.Drawable>();

    private android.graphics.drawable.Drawable iconOf(PackageManager pm, String pkg) {
        android.graphics.drawable.Drawable d = iconCache.get(pkg);
        if (d != null) return d;
        try {
            d = pm.getApplicationIcon(pkg);
        } catch (Throwable t) {
            d = null;
        }
        if (d == null) d = getResources().getDrawable(R.drawable.ic_launcher, null);
        iconCache.put(pkg, d);
        return d;
    }

    /**
     * Scrollable, alphabetically sorted multi-select list of every launchable app.
     * v41: one line per app (icon + label), real alphabetical order (Chinese labels
     * sort by pinyin, not by code point), and a search box — 300+ rows were
     * unsearchable before.
     */
    private void showPackagePicker() {
        final PackageManager pm = getPackageManager();
        final java.util.HashSet<String> chosen = new java.util.HashSet<String>();
        for (String s : Prefs.targets(this).split(",")) {
            if (!s.trim().isEmpty()) chosen.add(s.trim());
        }

        final List<PickRow> all = new ArrayList<PickRow>();
        for (PackageInfo pi : pm.getInstalledPackages(0)) {
            // Only packages a user can actually launch like a normal app. Service-only,
            // library, resource-only and stub packages have no MAIN activity and are
            // dropped — that is what "296 installed" used to clutter the list with.
            if (hasLaunchableUi(pm, pi.packageName)) {
                all.add(new PickRow(pi.packageName, labelOf(pm, pi)));
            }
        }
        // String.compareToIgnoreCase sorts every CJK label after the latin ones and
        // orders Chinese by code point, which reads as random in the list.
        // Collator(Locale.CHINA) is the ICU pinyin ordering users expect.
        final java.text.Collator coll = java.text.Collator.getInstance(java.util.Locale.CHINA);
        // v42: already-selected packages first, so re-opening the picker shows the
        // current selection without scrolling. A→Z inside each of the two groups.
        // The order is fixed for the lifetime of this dialog on purpose: re-sorting
        // on every toggle would make rows jump under the user's finger.
        Collections.sort(all, new Comparator<PickRow>() {
            @Override public int compare(PickRow a, PickRow b) {
                boolean ca = chosen.contains(a.pkg);
                boolean cb = chosen.contains(b.pkg);
                if (ca != cb) return ca ? -1 : 1;
                int c = coll.compare(a.label, b.label);
                return c != 0 ? c : a.pkg.compareToIgnoreCase(b.pkg);
            }
        });

        final List<PickRow> shown = new ArrayList<PickRow>(all);

        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int i) { return shown.get(i); }
            @Override public long getItemId(int i) { return i; }

            @Override public View getView(int pos, View convert, ViewGroup parent) {
                LinearLayout row;
                ImageView icon;
                TextView name;
                CheckBox box;
                if (convert == null) {
                    row = new LinearLayout(ConfigActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(4), dp(6), dp(4), dp(6));
                    icon = new ImageView(ConfigActivity.this);
                    row.addView(icon, new LinearLayout.LayoutParams(dp(32), dp(32)));
                    name = new TextView(ConfigActivity.this);
                    name.setTextSize(15);
                    name.setSingleLine(true);
                    name.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    nlp.leftMargin = dp(12);
                    row.addView(name, nlp);
                    box = new CheckBox(ConfigActivity.this);
                    box.setClickable(false);
                    box.setFocusable(false);
                    row.addView(box, new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT));
                    row.setTag(new View[]{icon, name, box});
                } else {
                    row = (LinearLayout) convert;
                    View[] t = (View[]) row.getTag();
                    icon = (ImageView) t[0];
                    name = (TextView) t[1];
                    box = (CheckBox) t[2];
                }
                PickRow r = shown.get(pos);
                icon.setImageDrawable(iconOf(pm, r.pkg));
                name.setText(r.label);
                box.setChecked(chosen.contains(r.pkg));
                return row;
            }
        };

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search app name or package");
        box.addView(search, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        final ListView list = new ListView(this);
        list.setAdapter(adapter);
        list.setDividerHeight(0);
        box.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (int) (getResources().getDisplayMetrics().heightPixels * 0.55)));

        // Tap a row to toggle; the checkbox is decoration only.
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                String pkg = shown.get(pos).pkg;
                if (!chosen.remove(pkg)) chosen.add(pkg);
                adapter.notifyDataSetChanged();
            }
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                String q = e.toString().trim().toLowerCase(java.util.Locale.ROOT);
                shown.clear();
                for (PickRow r : all) {
                    if (q.isEmpty()
                            || r.label.toLowerCase(java.util.Locale.ROOT).contains(q)
                            || r.pkg.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                        shown.add(r);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });

        new AlertDialog.Builder(this)
                .setTitle("Pick target app(s) — " + all.size() + " apps"
                        + (chosen.isEmpty() ? ", A→Z"
                        : ", selected (" + chosen.size() + ") first, then A→Z"))
                .setView(box)
                .setPositiveButton("Save selection", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        // Write in the same A→Z order the user sees, not tap order.
                        StringBuilder sb = new StringBuilder();
                        for (PickRow r : all) {
                            if (!chosen.contains(r.pkg)) continue;
                            if (sb.length() > 0) sb.append(',');
                            sb.append(r.pkg);
                        }
                        if (sb.length() == 0) { toast("none selected — nothing changed"); return; }
                        String s = sb.toString();
                        Prefs.get(ConfigActivity.this).edit()
                                .putString(Prefs.KEY_TARGETS, s).apply();
                        ForegroundTracker.reset(ConfigActivity.this);
                        ForegroundWatcherService.kick(0L);   // v70.25: un-park the poll loop
                        toast("saved " + chosen.size() + " package(s)");
                        refreshStatus();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** A package counts as a normal app only if it exposes a launchable MAIN activity. */
    private static boolean hasLaunchableUi(PackageManager pm, String pkg) {
        try {
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch == null) return false;
            return launch.resolveActivity(pm) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String labelOf(PackageManager pm, PackageInfo info) {
        try {
            CharSequence l = (info.applicationInfo == null)
                    ? null : pm.getApplicationLabel(info.applicationInfo);
            return (l == null || l.length() == 0) ? info.packageName : l.toString();
        } catch (Throwable t) {
            return info.packageName;
        }
    }

    private void showAdbHint() {
        String cmd = "adb shell pm grant com.example.apptrigger android.permission.WRITE_SECURE_SETTINGS";
        new AlertDialog.Builder(this)
                .setTitle("Grant WRITE_SECURE_SETTINGS")
                .setMessage("Run this once on a PC with adb connected. No root is required — "
                        + "the adb user-level grant is enough on any device with USB debugging enabled:\n\n"
                        + cmd + "\n\nOn devices where adb grant is not available, sign with the "
                        + "platform key and install as a priv-app under /system/priv-app/AppTrigger/ "
                        + "so the permission is granted automatically at install time.")
                .setPositiveButton("OK", null)
                .show();
    }

    private void refreshStatus() {
        StringBuilder s = new StringBuilder();
        PinGate.pinned(this); // refresh lock-task state before rendering it
        String pin = PinGate.status();
        s.append("Detection: ").append(ScreenGate.reason(this))
                .append(pin == null ? "" : " | " + pin)
                .append(" | ").append(IdleGate.status(this)).append("\n");
        s.append("Secure settings: ").append(SettingsController.status(this)).append("\n");
        s.append("Plan: START ").append(planSequence(Prefs.startDark(this) ? "light" : null,
                Prefs.startInvert(this) ? "inverse" : null, Prefs.startInvertFirst(this)))
                .append(" | STOP ").append(planSequence(Prefs.stopDark(this) ? "dark" : null,
                Prefs.stopInvert(this) ? "inverse" : null, Prefs.stopInvertFirst(this))).append("\n");
        s.append("Usage access: ").append(usageGranted(this) ? "GRANTED" : "NOT granted").append("\n");
        s.append("Accessibility enabled: ").append(accEnabled(this) ? "YES" : "NO").append("\n");
        s.append("Last foreground pkg: ").append(ForegroundTracker.getLastPkg()).append("\n");
        s.append("In target state: ").append(ForegroundTracker.isInTarget()).append("\n");
        s.append("Auto-install clicker: ").append(Prefs.autoInstall(this) ? "ON" : "off")
                .append(" — ").append(AutoClicker.status()).append("\n");
        s.append("SmartDark: ").append(Prefs.smartDark(this) ? "ON" : "off")
                .append(" / auto-boot ").append(Prefs.smartDarkAuto(this) ? "ON" : "off")
                .append(" — ").append(SmartDark.status()).append("\n");
        s.append("WiFi: ").append(WifiTileService.isOn(this) ? "ON" : "off")
                .append(" — ").append(WifiTileService.status())
                .append(" / one-tap ").append(WifiOneTap.status()).append("\n");
        s.append("WiFi mode: ").append(WifiMode.describe(this).replace('\n', ' '))
                .append(" / panel ").append(WifiViaInternet.status()).append("\n");
        String err = Prefs.get(this).getString(Prefs.KEY_LAST_ERROR, null);
        if (!TextUtils.isEmpty(err)) s.append("\nLast error: ").append(err).append("\n");
        statusView.setText(s.toString());
        if (targetHint != null) targetHint.setText("Current target(s): " + Prefs.targets(this));
    }

    private boolean usageGranted(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean accEnabled(Context c) {
        AccessibilityManager am = (AccessibilityManager) c.getSystemService(ACCESSIBILITY_SERVICE);
        if (am == null) return false;
        List<AccessibilityServiceInfo> list = am.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_GENERIC);
        if (list == null) return false;
        for (AccessibilityServiceInfo info : list) {
            if (info.getId() != null && info.getId().contains("com.example.apptrigger")) return true;
        }
        return false;
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    /** v70.30: idle-stop wording must follow the configured timeout, not a hardcoded 10 s. */
    private String idleStopLabel() {
        return "Stop detection after " + Prefs.idleTimeoutSec(this)
                + " s without touch (opt-in; touch resumes)";
    }

    private String powerNoteText() {
        return "Battery: detection pauses while the screen is off or the lock screen is up. "
                + "The current setting state is frozen and re-checked on unlock. "
                + "The optional " + Prefs.idleTimeoutSec(this)
                + " s idle stop is OFF unless you enable it above.";
    }

    private void refreshIdleTexts() {
        if (idleStopBox != null) idleStopBox.setText(idleStopLabel());
        if (powerNote != null) powerNote.setText(powerNoteText());
    }

    private TextView addTitle(LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(15);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setPadding(0, dp(14), 0, dp(6));
        root.addView(t, lp());
        return t;
    }

    private Button addButton(LinearLayout root, String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        root.addView(b, lp());
        return b;
    }

    /** v70.34: phase sub-heading inside section 2 (START / STOP). */
    private TextView addSubTitle(LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setPadding(0, dp(10), 0, dp(2));
        root.addView(t, lp());
        return t;
    }

    private String startOrderText() {
        return "Start order: " + (Prefs.startInvertFirst(this)
                ? "reverse colour → then light/dark"
                : "light/dark → then reverse colour") + "   (tap to change)";
    }

    private String stopOrderText() {
        return "Stop order: " + (Prefs.stopInvertFirst(this)
                ? "reverse colour → then light/dark"
                : "light/dark → then reverse colour") + "   (tap to change)";
    }

    /** v70.34: per-phase write order. Only the order changes — the actions stay as picked. */
    private void showOrderPicker(final boolean isStart) {
        final boolean invertFirst = isStart ? Prefs.startInvertFirst(this)
                : Prefs.stopInvertFirst(this);
        String[] items = {
                "1 · light/dark first, then reverse colour",
                "2 · reverse colour first, then light/dark",
        };
        new AlertDialog.Builder(this)
                .setTitle(isStart ? "START write order" : "STOP write order")
                .setSingleChoiceItems(items, invertFirst ? 1 : 0, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Prefs.get(ConfigActivity.this).edit()
                                .putString(isStart ? Prefs.KEY_START_ORDER : Prefs.KEY_STOP_ORDER,
                                        which == 1 ? "invert_first" : "night_first")
                                .apply();
                        if (isStart) startOrderBtn.setText(startOrderText());
                        else stopOrderBtn.setText(stopOrderText());
                        d.dismiss();
                        refreshPlan();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Live summary so the user can see the exact command sequence before trusting it. */
    private void refreshPlan() {
        if (planView == null) return;
        String restore = "restore".equals(Prefs.exitMode(this)) ? " (restore original)" : " (fixed)";
        String s = planSequence(Prefs.startDark(this) ? "light mode" : null,
                Prefs.startInvert(this) ? "inverse ON" : null,
                Prefs.startInvertFirst(this));
        String t = planSequence(Prefs.stopDark(this) ? "dark mode" + restore : null,
                Prefs.stopInvert(this) ? "inverse OFF" : null,
                Prefs.stopInvertFirst(this));
        planView.setText("Effective plan\n  START: " + s + "\n  STOP:  " + t
                + "\nAn action that is off leaves that setting untouched.");
    }

    /** "a → b" in the configured order; a null action simply drops out. */
    private static String planSequence(String dark, String invert, boolean invertFirst) {
        if (dark == null && invert == null) return "(nothing — settings untouched)";
        if (dark == null) return invert;
        if (invert == null) return dark;
        return invertFirst ? invert + " → " + dark : dark + " → " + invert;
    }

    /** v70.2: label of the single "WiFi toggle method" entry. */
    private String modeButtonText() {
        int m = WifiMode.userMode(this);
        String s = "WiFi toggle method: " + WifiMode.label(m);
        // v70.18: value 1 on a ROM that refuses direct actually runs the panel
        // path — say it instead of letting the user believe otherwise.
        if (m == WifiMode.DIRECT && WifiMode.directRefused(this)) {
            s += "  (this ROM refuses direct → uses panel)";
        }
        return s + "  (tap to change)";
    }

    /** v70.2: one entry, three choices — no radio list, no "auto". */
    private void showModePicker(final Button btn, final TextView info) {
        final int[] values = {WifiMode.DIRECT, WifiMode.PANEL, WifiMode.MIXED};
        String[] items = {
                "1 · direct on/off — fastest, only if this ROM never asks",
                "2 · Internet panel on/off — panel animates, never a popup",
                "3 · direct off + Internet panel on",
        };
        if (WifiMode.directRefused(this)) {
            items[0] = "1 · direct on/off — this ROM refuses direct: taps fall back to the panel";
        }
        int cur = WifiMode.userMode(this);
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == cur) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("WiFi toggle method")
                .setSingleChoiceItems(items, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        WifiMode.setUserMode(ConfigActivity.this, values[which]);
                        btn.setText(modeButtonText());
                        info.setText(WifiMode.describe(ConfigActivity.this));
                        d.dismiss();
                        refreshStatus();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void toast(String msg) { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); }
}
