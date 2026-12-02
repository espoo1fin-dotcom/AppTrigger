package com.example.apptrigger;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * SmartDark = the developer option "Override force-dark" on this ROM family
 * (MtkSettings renames the AOSP string {@code force_dark_title} to "SmartDark").
 *
 * <p><b>Measured, not assumed</b> (DUT LBTSUKJRTSM749C6, HYMA A10 / Android 16,
 * 2026-11-29): flipping that switch writes ONLY the volatile system property
 * {@code debug.hwui.force_dark}. Settings.Secure / Global / System were dumped before
 * and after the flip and were byte-identical — there is no Settings row behind this
 * toggle. {@code debug.*} properties are not persisted, so the switch reads back "off"
 * after every power cycle, which is exactly what the field report says.
 *
 * <p>Two ways to switch it on, in this order:
 * <ol>
 *   <li>{@link #setDirect} — {@code SystemProperties.set()} by reflection. Only works
 *       where the caller may write the {@code debug_prop} SELinux label
 *       (platform-signed / privileged build). Silent, no UI, safe from a boot receiver.</li>
 *   <li>{@link #requestOneTap} — drive the Settings switch with our own accessibility
 *       service: open Developer options deep-linked to the preference key, click the row,
 *       verify by reading the property back, then leave. This is the path for a normal,
 *       unrooted retail device (no su, no shell). User-initiated only.</li>
 * </ol>
 *
 * <p>Control flow note (this cost a debugging round): Settings fires a continuous stream
 * of accessibility events while the list scrolls. Re-scheduling the worker on every event
 * starves the post-click verification and the row gets clicked again and again — the
 * switch then flaps on/off. Hence the {@code queued} / {@code waiting} guards: one click,
 * one verification, and events are ignored while a verification is pending.
 */
public final class SmartDark {
    private static final String TAG = "SmartDark";

    /** The one and only knob this feature owns. */
    public static final String PROP = "debug.hwui.force_dark";

    /** Row titles seen in the wild. Matched case-insensitively, substring. */
    private static final String[] TEXTS = {
            "override force-dark", "override force dark", "smartdark", "smart dark",
            "强制深色", "强制暗色", "強制深色", "強制暗色"
    };

    private static final long TICK_MS = 450L;
    private static final int MAX_TICKS = 40;          // ~18 s to locate the row
    private static final long VERIFY_MS = 900L;
    private static final int MAX_CLICKS = 2;

    private static Handler H;
    private static AccessibilityService cur;
    private static boolean pending, queued, waiting;
    private static int ticks, clicks;
    private static String lastResult = "not tried yet";
    private static volatile boolean autoMode;    // current one-tap was started by boot
    private static volatile long lastAutoMs;      // throttle: one auto attempt / minute

    private SmartDark() {}

    private static Handler h() {
        if (H == null) H = new Handler(Looper.getMainLooper());
        return H;
    }

    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            queued = false;
            step();
        }
    };

    private static final Runnable VERIFY = new Runnable() {
        @Override public void run() { verify(); }
    };

    // ---------------------------------------------------------------- state

    /** True / false when the property could be read, null when unknown. */
    public static Boolean isOn() {
        String v = getProp();
        if (v == null) return null;
        return "true".equals(v) || "1".equals(v);
    }

    public static String status() {
        Boolean on = isOn();
        return PROP + "=" + (on == null ? "?" : (on ? "on" : "off"))
                + " last=" + lastResult;
    }

    private static String getProp() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            Object v = get.invoke(null, PROP);
            if (v instanceof String) return ((String) v).trim();
        } catch (Throwable t) {
            Log.w(TAG, "SystemProperties.get failed: " + t);
        }
        // Fallback: a plain getprop child process. Read-only, allowed for any app.
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/getprop", PROP).redirectErrorStream(true).start();
            InputStream in = p.getInputStream();
            StringBuilder sb = new StringBuilder();
            int ch;
            while ((ch = in.read()) != -1 && sb.length() < 64) sb.append((char) ch);
            p.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            Log.w(TAG, "getprop failed: " + t);
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    // ------------------------------------------------------- path 1: direct

    /**
     * Privileged write. Returns true only when the property reads back as on.
     * Never throws, never shows UI — safe to call from a boot receiver.
     */
    public static boolean setDirect(Context c) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method set = sp.getMethod("set", String.class, String.class);
            set.invoke(null, PROP, "true");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            Log.i(TAG, "direct write refused (" + cause.getClass().getSimpleName()
                    + ": " + cause.getMessage() + ") — needs privileged build");
            lastResult = "direct: denied (needs privileged build)";
            return false;
        }
        boolean ok = Boolean.TRUE.equals(isOn());
        lastResult = ok ? "direct: on" : "direct: no effect";
        Log.i(TAG, "direct write ok=" + ok + " (" + status() + ")");
        return ok;
    }

    /** Boot / service start: silent path only. Never opens a screen. */
    public static void applyIfEnabled(Context c) {
        if (!Prefs.smartDark(c)) {
            lastResult = "disabled in prefs";
            return;
        }
        if (Boolean.TRUE.equals(isOn())) {
            lastResult = "already on";
            return;
        }
        setDirect(c);
    }

    // --------------------------------------------------- path 2: one-tap UI

    /**
     * User tapped "enable now": open Developer options deep-linked to the preference and
     * let our accessibility service click the row. Works on unrooted retail devices.
     */
    /** BootReceiver: remember the boot, then try the silent (privileged) write. */
    public static void armBoot(Context c) {
        applyIfEnabled(c);
        Log.i(TAG, "boot: " + status());
    }

    /**
     * Accessibility service connected: the UI path is usable now. If the silent write
     * failed (normal retail device), schedule one automatic one-tap a few seconds later.
     */
    public static void onServiceReady(Context c) {
        applyIfEnabled(c);
        if (!Prefs.smartDark(c) || !Prefs.smartDarkAuto(c)) return;
        if (Boolean.TRUE.equals(isOn())) return;
        // The a11y service is bound on every boot (verified), so this is the reliable
        // trigger — BootReceiver proved unreliable on this ROM. Throttle to one
        // automatic attempt per 60 s so a service reconnect cannot loop.
        long now = System.currentTimeMillis();
        if (now - lastAutoMs < 60000L) return;
        lastAutoMs = now;
        Log.i(TAG, "boot: property still off — scheduling automatic one-tap in 10 s");
        h().postDelayed(new Runnable() {
            @Override public void run() {
                if (!Prefs.smartDark(c) || !Prefs.smartDarkAuto(c)) return;
                if (Boolean.TRUE.equals(isOn())) return;
                autoMode = true;
                boolean started = requestOneTap(c);
                if (!started) autoMode = false;
                Log.i(TAG, "boot: auto one-tap started=" + started);
            }
        }, 10000L);
    }

    public static boolean requestOneTap(Context c) {
        if (Boolean.TRUE.equals(isOn())) {
            lastResult = "already on";
            return false;
        }
        // Developer options must be enabled or the activity redirects to Settings root.
        try {
            Settings.Global.putInt(c.getContentResolver(),
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        } catch (Throwable t) {
            Log.w(TAG, "cannot enable developer options: " + t);
        }
        reset();
        pending = true;
        lastResult = "opening developer options…";
        try {
            c.startActivity(devIntent(c));
            Log.i(TAG, "one-tap: developer options opened (highlight=hwui_force_dark)");
            return true;
        } catch (Throwable t) {
            pending = false;
            lastResult = "no developer options screen";
            Log.w(TAG, "cannot open developer options: " + t);
            return false;
        }
    }

    /**
     * v70.19: READ-ONLY jump. Same deep link as {@link #requestOneTap} — Settings
     * itself scrolls the dashboard to the preference whose key we pass — but
     * nothing is clicked and no a11y worker is armed, so it is safe to call when
     * the property is ALREADY on and the user only wants to look at the row.
     */
    public static boolean openRow(Context c) {
        try {
            Settings.Global.putInt(c.getContentResolver(),
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        } catch (Throwable t) { }
        try {
            c.startActivity(devIntent(c));
            lastResult = "jumped to developer options (SmartDark row highlighted)";
            Log.i(TAG, "openRow: developer options opened (highlight=hwui_force_dark)");
            return true;
        } catch (Throwable t) {
            lastResult = "no developer options screen";
            Log.w(TAG, "openRow failed: " + t);
            return false;
        }
    }

    /**
     * The deep link that makes Settings scroll to our row. Without the fragment
     * args the row sits far down a virtualised RecyclerView and our a11y tree
     * only exposes the first screenful (measured: 35 nodes, and the outer
     * ScrollView "accepts" scrolling without moving).
     */
    private static Intent devIntent(Context c) {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.putExtra(":settings:show_fragment",
                "com.android.settings.development.DevelopmentSettingsDashboardFragment");
        Bundle args = new Bundle();
        args.putString(":settings:fragment_args_key", "hwui_force_dark");
        i.putExtra(":settings:show_fragment_args", args);
        return i;
    }

    public static boolean isPending() {
        return pending;
    }

    public static void cancel() {
        pending = false;
        h().removeCallbacksAndMessages(null);
        queued = waiting = false;
    }

    public static void cancelPending() {
        reset();
        lastResult = "cancelled (other one-tap took over)";
    }

    private static void reset() {
        h().removeCallbacksAndMessages(null);
        queued = waiting = false;
        ticks = 0;
        clicks = 0;
    }

    /**
     * Called from the accessibility service for every event. Cheap no-op unless a
     * one-tap request is in flight and Settings is in front.
     */
    public static void onA11yEvent(AccessibilityService svc, String pkg) {
        if (!pending || waiting || svc == null) return;
        if (pkg == null || !pkg.contains("settings")) return;
        cur = svc;
        schedule(300L);
    }

    private static void schedule(long delay) {
        if (queued || waiting) return;
        queued = true;
        h().postDelayed(TICK, delay);
    }

    private static void step() {
        if (!pending || cur == null) return;
        if (++ticks > MAX_TICKS) {
            finish(false, "row not found — is the Developer options list scrollable?");
            return;
        }
        AccessibilityNodeInfo root = null;
        try {
            root = cur.getRootInActiveWindow();
        } catch (Throwable t) {
            Log.w(TAG, "root failed: " + t);
        }
        if (root == null) {
            schedule(TICK_MS);
            return;
        }
        List<AccessibilityNodeInfo> all = flatten(root);
        if (ticks % 6 == 0) {
            // Diagnostics: what does OUR connection see? (uiautomator uses a different
            // a11y connection and can legitimately differ — that bit us on the installer.)
            Log.i(TAG, "scan tick=" + ticks + " root=" + root.getPackageName()
                    + " nodes=" + all.size() + " first=" + firstText(all)
                    + " match=[" + firstMatch(all) + "]");
        }
        if (tryClickRow(all)) {
            waiting = true;
            clicks++;
            h().postDelayed(VERIFY, VERIFY_MS);
            return;
        }
        if (scrollForward(all)) Log.i(TAG, "one-tap: scrolled (tick " + ticks + ")");
        schedule(TICK_MS);
    }

    private static void verify() {
        waiting = false;
        Boolean on = isOn();
        if (Boolean.TRUE.equals(on)) {
            finish(true, "one-tap: on");
            return;
        }
        if (clicks >= MAX_CLICKS) {
            finish(false, "clicked " + clicks + "x, property still " + on
                    + " (check Developer options manually)");
            return;
        }
        Log.i(TAG, "one-tap: verify failed (prop=" + on + "), one more attempt");
        schedule(400L);
    }

    private static void finish(boolean ok, String why) {
        pending = false;
        lastResult = why;
        Log.i(TAG, "one-tap done ok=" + ok + " — " + why + " (" + status() + ")");
        h().removeCallbacksAndMessages(null);
        queued = waiting = false;
        if (!ok || cur == null) { autoMode = false; return; }
        final AccessibilityService s = cur;
        final boolean wasAuto = autoMode;
        autoMode = false;
        // Bring the user back to our own screen. performGlobalAction(BACK) proved
        // unreliable here (it is dropped just like injected gestures on this ROM), so
        // navigate explicitly instead.
        h().postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (wasAuto) {
                        // Boot-time re-enable: do not hijack the user into our config
                        // screen. Leave Developer options and go to the launcher.
                        Intent home = new Intent(Intent.ACTION_MAIN);
                        home.addCategory(Intent.CATEGORY_HOME);
                        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        s.startActivity(home);
                        return;
                    }
                    Intent back = new Intent(s, ConfigActivity.class);
                    back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    s.startActivity(back);
                } catch (Throwable t) {
                    Log.w(TAG, "return to config failed: " + t);
                }
            }
        }, 400L);
    }

    /** Find the row that owns the force-dark switch and click it. */
    private static boolean tryClickRow(List<AccessibilityNodeInfo> all) {
        for (AccessibilityNodeInfo n : all) {
            CharSequence tx = n.getText();
            if (tx == null || !matches(tx.toString())) continue;
            AccessibilityNodeInfo row = n;
            for (int up = 0; up < 5 && row != null; up++) {
                row = row.getParent();
                if (row == null) break;
                if (!row.isClickable() || !hasSwitch(row)) continue;
                boolean ok = row.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                Log.i(TAG, "one-tap: row click for \"" + tx + "\" ok=" + ok
                        + " (click #" + (clicks + 1) + ")");
                if (!ok) {
                    AccessibilityNodeInfo sw = findSwitch(row);
                    ok = sw != null && sw.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    Log.i(TAG, "one-tap: switch click fallback ok=" + ok);
                }
                return ok;
            }
        }
        return false;
    }

    private static boolean matches(String text) {
        String t = text.toLowerCase();
        for (String k : TEXTS) if (t.contains(k)) return true;
        return false;
    }

    private static String firstMatch(List<AccessibilityNodeInfo> all) {
        for (AccessibilityNodeInfo n : all) {
            CharSequence t = n.getText();
            if (t != null && matches(t.toString())) return t.toString();
        }
        return "-";
    }

    private static String firstText(List<AccessibilityNodeInfo> all) {
        for (AccessibilityNodeInfo n : all) {
            CharSequence t = n.getText();
            if (t != null && t.length() > 0) return t.toString();
        }
        return "-";
    }

    private static boolean hasSwitch(AccessibilityNodeInfo row) {
        for (AccessibilityNodeInfo c : flatten(row)) {
            String cn = c.getClassName() == null ? "" : c.getClassName().toString();
            if (cn.endsWith("Switch") || cn.endsWith("CheckBox")) return true;
        }
        return false;
    }

    private static AccessibilityNodeInfo findSwitch(AccessibilityNodeInfo row) {
        for (AccessibilityNodeInfo c : flatten(row)) {
            String cn = c.getClassName() == null ? "" : c.getClassName().toString();
            if (cn.endsWith("Switch") || cn.endsWith("CheckBox")) return c;
        }
        return null;
    }

    private static boolean scrollForward(List<AccessibilityNodeInfo> all) {
        // The preference list is a RecyclerView nested in a ScrollView. The outer
        // ScrollView accepts ACTION_SCROLL_FORWARD and reports success while nothing
        // moves — measured: 27 "successful" scrolls, identical first row every time.
        AccessibilityNodeInfo recycler = null;
        for (AccessibilityNodeInfo n : all) {
            String cn = n.getClassName() == null ? "" : n.getClassName().toString();
            if (cn.endsWith("RecyclerView")) { recycler = n; break; }
        }
        if (recycler != null && recycler.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            return true;
        }
        for (AccessibilityNodeInfo n : all) {
            if (n.isScrollable() && n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                return true;
            }
        }
        return false;
    }

    private static List<AccessibilityNodeInfo> flatten(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        if (root == null) return out;
        out.add(root);
        for (int i = 0; i < out.size() && out.size() < 800; i++) {
            AccessibilityNodeInfo n = out.get(i);
            int kids = n.getChildCount();
            for (int k = 0; k < kids; k++) {
                AccessibilityNodeInfo c = n.getChild(k);
                if (c != null) out.add(c);
            }
        }
        return out;
    }
}
