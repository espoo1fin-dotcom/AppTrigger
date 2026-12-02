package com.example.apptrigger;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import android.content.ComponentName;

import java.util.ArrayList;
import java.util.List;

/**
 * v69: "mix-up" WiFi toggle.
 *
 * WHY: with targetSdk 28, turning WiFi ON via WifiManager.setWifiEnabled(true)
 * makes the platform show a third-party confirmation dialog (one-frame flash
 * even when auto-clicked). Turning it OFF is silent. SystemUI's own Internet
 * tile -> wifi_toggle path does NOT show that dialog, because SystemUI is
 * privileged and the isThirdParty check never fires.
 *
 * So instead we drive SystemUI's own UI through the existing
 * AccessibilityService: expand QS -> tap the "Internet" tile -> tap SystemUI's
 * wifi_toggle. SystemUI is privileged, so the dialog never exists.
 *
 * v70: the sequence is direction-agnostic — arm(ctx, true) turns WiFi on,
 * arm(ctx, false) turns it off (the same wifi_toggle is clicked when its
 * checked state differs from the requested one). WifiMode decides per
 * direction whether this path is used (values 2 and 3).
 *
 * Resource ids are read from the DUT a11y dump (2026-11-30, HH2601AF2269A00091):
 *   Internet dialog root : com.android.systemui:id/internet_connectivity_dialog
 *   WiFi switch          : com.android.systemui:id/wifi_toggle   (clickable, checked)
 *   Done button          : com.android.systemui:id/done_button
 * The Internet QS tile itself has NO resource id (Button), so it is located by
 * its child com.android.systemui:id/tile_label text. This is a SYSTEM string
 * (not our app UI), matched bilingually: 互联网 / Internet. This is NOT a
 * "multi-language fallback" for an installer button — there simply is no id.
 *
 * Fallback: if this sequence times out a11y is unavailable, we degrade to the
 * v68 direct path (setWifiEnabled + confirm auto-click) so the tile never
 * becomes a dead button.
 */
public final class WifiViaInternet {
    private static final String TAG = "WifiViaNet";
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final int TICK_MS = 120;
    private static final int MAX_TICKS = 100;       // 12 s
    private static final int VERIFY_MS = 600;       // v70.7: was 900
    private static final int MAX_SCROLLS = 2;       // v70.7: QS pages to page through
    /** v70.7: consecutive ticks with no AccessibilityService bound. */
    private static int nullTicks;
    private static int scrollTries;
    /** v70.10: dismissDialog must run once per sequence (stage 3 ticks every 120 ms). */
    private static boolean dismissed;

    private static final String ID_DIALOG = "com.android.systemui:id/internet_connectivity_dialog";
    private static final String ID_TOGGLE = "com.android.systemui:id/wifi_toggle";
    private static final String ID_DONE = "com.android.systemui:id/done_button";
    private static final String ID_TILE_LABEL = "com.android.systemui:id/tile_label";
    /** v70.7: the QS pages container — the Internet tile may live on page 2. */
    private static final String ID_PAGER = "com.android.systemui:id/qs_pager";

    // stage 0 = need QS expand, 1 = need Internet tile tap, 2 = need wifi_toggle tap,
    // stage 3 = need done + verify
    private static AccessibilityService svc;
    private static Context app;
    private static boolean pending, busy, qsExpanded;
    /** v70: desired final state — true = turn ON, false = turn OFF. */
    private static boolean want = true;
    private static int stage, ticks;
    private static int toggleClicks;          // v69.1: prove exactly ONE click
    /** v70.17: verify retries before declaring failure (HMD Fusion flips late). */
    private static int verifyTries;
    private static int tileClicks;
    private static String lastResult = "idle";

    public static String status() { return lastResult; }
    public static boolean isPending() { return pending; }
    public static void bind(AccessibilityService s) { svc = s; }

    /** v69 entry point kept for the ON direction. */
    public static void arm(Context c) { arm(c, true); }

    /**
     * Start the sequence for the requested final state. Only call when the
     * current state is the opposite of {@code target}.
     */
    public static void arm(Context c, boolean target) {
        SmartDark.cancelPending();
        WifiOneTap.cancel();
        app = c.getApplicationContext();
        want = target;
        pending = true;
        busy = false;
        qsExpanded = false;
        stage = 0;
        ticks = 0;
        toggleClicks = 0;
        tileClicks = 0;
        nullTicks = 0;
        scrollTries = 0;
        dismissed = false;
        verifyTries = 0;
        lastResult = "armed (want " + (want ? "ON" : "OFF")
                + ") — looking for the Internet tile";
        Log.i(TAG, lastResult);
        H.removeCallbacks(tick);
        H.removeCallbacks(verify);
        schedule();
    }

    public static void cancel() {
        if (!pending) return;
        pending = false;
        H.removeCallbacks(tick);
        H.removeCallbacks(verify);
        lastResult = "cancelled";
    }

    private static void schedule() {
        H.removeCallbacks(tick);
        H.postDelayed(tick, TICK_MS);
    }

    private static void finish(boolean ok) {
        H.removeCallbacks(tick);
        H.removeCallbacks(verify);
        pending = false;
        if (app != null) {
            try {
                TileService.requestListeningState(app,
                        new ComponentName(app, WifiTileService.class));
            } catch (Throwable t) { }
        }
        if (ok) {
            // Do NOT re-read isWifiEnabled() here: the toggle flips the state a
            // few frames after ACTION_CLICK, and a second read inside finish()
            // can still see the old value (we observed "still off" in logcat
            // while dumpsys already reported enabled). verify/tick already
            // confirmed the state — trust that decision.
            lastResult = "OK — WiFi " + (want ? "ON" : "OFF")
                    + " via SystemUI Internet tile";
        }
        Log.i(TAG, lastResult);
    }

    /** v68 fallback: direct setWifiEnabled(<want>) + confirm auto-click. */
    private static void fallback() {
        Log.w(TAG, "SystemUI path failed — falling back to the direct toggle");
        if (app == null) { finish(false); return; }
        int r = WifiTileService.toggleDirect(app, want);
        finish(r > 0);
    }

    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!pending) return;
            if (++ticks > MAX_TICKS) {
                lastResult = "timeout at stage " + stage;
                Log.w(TAG, lastResult);
                fallback();
                return;
            }
            scan();
            if (pending) schedule();
        }
    };

    private static final Runnable verify = new Runnable() {
        @Override public void run() {
            if (!pending || app == null) return;
            boolean now = WifiTileService.isOn(app);
            if (now == want) {
                lastResult = "OK — WiFi " + (want ? "ON" : "OFF") + " via SystemUI Internet tile";
                // v70.17: never leave the panel on screen once we are done.
                dismissNow();
                finish(true);
                return;
            }
            // v70.17: HMD Fusion reported "still off" 590 ms after the toggle
            // was accepted by WifiService (the flip landed ~700 ms later). One
            // early read is not a verdict; give the radio up to ~1.6 s.
            if (++verifyTries < 4) {
                H.removeCallbacks(verify);
                H.postDelayed(verify, 400);
                return;
            }
            lastResult = "toggle clicked but WiFi is still " + (now ? "on" : "off");
            dismissNow();
            finish(false);
        }
    };

    /** v70.17: close the Internet panel even when the verdict is a failure. */
    private static void dismissNow() {
        if (svc == null) return;
        try { dismissDialog(collect(svc)); } catch (Throwable t) { }
    }

    public static void onA11yEvent(AccessibilityService s) {
        if (!pending || busy || s == null) return;
        svc = s;
        scan();
    }

    private static void scan() {
        if (busy) return;
        if (svc == null) {
            // v70.7: the TileService can still be alive while the
            // AccessibilityService is NOT bound (AOSP drops a service that was
            // force-stopped / crashed: enabled_accessibility_services becomes
            // empty). Without this we stared at a dead 12 s timeout and then
            // toggled via the slow path. Give the binding ~1.2 s, then fall back.
            if (++nullTicks > 10) {
                Log.w(TAG, "no AccessibilityService bound (" + nullTicks
                        + " ticks) — falling back to the direct toggle");
                fallback();
            }
            return;
        }
        nullTicks = 0;
        busy = true;
        try {
            List<AccessibilityNodeInfo> all = collect(svc);

            // v69.1 FIX: only stages 0-2 may tap wifi_toggle. After the first
            // tap we set stage=3, but the dialog stays on screen for several
            // frames still reporting checked=false. Without this guard every
            // 120 ms tick re-entered this branch and clicked AGAIN — the user
            // saw the switch toggle 3 times. Stage 3 must only dismiss the
            // dialog; the single VERIFY_MS runnable owns the verdict.
            AccessibilityNodeInfo dialog = findById(all, ID_DIALOG);
            if (dialog != null && stage <= 2) {
                AccessibilityNodeInfo toggle = findById(all, ID_TOGGLE);
                if (toggle != null && toggle.isEnabled() && toggle.isClickable()) {
                    boolean checked = toggle.isChecked();
                    if (checked == want) {
                        // Already in the desired state (platform flipped it
                        // between stages) — nothing to click, just close.
                        Log.i(TAG, "wifi_toggle already " + (want ? "on" : "off")
                                + " — no click needed");
                        stage = 3;
                        dismissed = true;
                        dismissDialog(all);
                        H.removeCallbacks(verify);
                        H.postDelayed(verify, VERIFY_MS);
                        return;
                    }
                    toggleClicks++;
                    Log.i(TAG, "wifi_toggle click #" + toggleClicks
                            + " checked-before=" + checked + " want=" + want);
                    toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    lastResult = "wifi_toggle clicked — waiting for WiFi "
                            + (want ? "ON" : "OFF");
                    stage = 3;
                    H.removeCallbacks(verify);
                    H.postDelayed(verify, VERIFY_MS);
                    return;
                }
            }

            if (stage == 0) {
                // v70.6: decide "is QS open" by ANY SystemUI tile label, not by
                // the Internet tile itself. With the old Button-only matcher the
                // tile was invisible on A14/A15, so this branch called
                // GLOBAL_ACTION_QUICK_SETTINGS while the shade was already open
                // — that toggles it CLOSED, and then nothing could be clicked.
                if (qsVisible(all) || findInternetTile(all) != null) {
                    Log.i(TAG, "QS already expanded — skipping global action");
                    qsExpanded = true;
                    stage = 1;
                    // fall through to stage 1 in this same scan
                } else {
                    try {
                        boolean ok = svc.performGlobalAction(
                                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS);
                        Log.i(TAG, "expand QS -> " + ok);
                    } catch (Throwable t) {
                        Log.w(TAG, "expand QS threw " + t);
                    }
                    qsExpanded = true;
                    stage = 1;
                    return;  // wait for shade to come up
                }
            }

            if (stage == 1) {
                AccessibilityNodeInfo internet = findInternetTile(all);
                if (internet != null) {
                    boolean ok = internet.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    lastResult = "Internet tile clicked=" + ok + " #" + ++tileClicks
                            + " — waiting for dialog";
                    Log.i(TAG, lastResult);
                    stage = 2;
                } else {
                    // v70.7: the Internet tile is not necessarily on the same QS
                    // page as our WiFi tile. Page the ViewPager instead of
                    // giving up (users do move tiles to page 2). Forward first
                    // (the shade always opens on the page our tile lives on),
                    // then backward, so a tile that sits on an EARLIER page is
                    // found too.
                    if (scrollTries < MAX_SCROLLS * 3) {
                        int dir = scrollTries < MAX_SCROLLS
                                ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                        AccessibilityNodeInfo pager = findById(all, ID_PAGER);
                        boolean ok = pager != null && pager.performAction(dir);
                        scrollTries++;
                        Log.i(TAG, "Internet tile not on this page — pager "
                                + (dir == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                        ? "forward #" : "backward #") + scrollTries + " -> " + ok);
                        lastResult = "paging QS to find the Internet tile #" + scrollTries;
                        // Do NOT bail out on ok==false: at the last page the
                        // ViewPager reports "not handled" while the backward
                        // attempt on the next tick may still find the tile.
                        return;
                    }
                    Log.w(TAG, "Internet tile not found after " + scrollTries
                            + " page step(s) — falling back");
                    fallback();
                }
                return;
            }

            if (stage == 3) {
                // Toggle was clicked; only dismiss the dialog here. The single
                // VERIFY_MS runnable owns the PASS/FAIL decision — letting this
                // tick also call finish() races with the state flip (we saw a
                // "still off" verdict 156 ms after the click while dumpsys
                // already said enabled).
                if (app != null && !dismissed && WifiTileService.isOn(app) == want) {
                    dismissed = true;
                    dismissDialog(all);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "scan failed: " + t);
        } finally {
            busy = false;
        }
    }

    private static void dismissDialog(List<AccessibilityNodeInfo> all) {
        AccessibilityNodeInfo done = findById(all, ID_DONE);
        if (done != null && done.isEnabled() && done.isClickable()) {
            try { done.performAction(AccessibilityNodeInfo.ACTION_CLICK); }
            catch (Throwable t) { Log.w(TAG, "done click threw " + t); }
        }
        // v70.7: if we paged the QS to reach the tile, put the user back on the
        // page they started from (after the dialog is gone).
        if (scrollTries > 0) {
            final int back = scrollTries;
            scrollTries = 0;
            H.postDelayed(new Runnable() {
                @Override public void run() {
                    if (svc == null) return;
                    try {
                        AccessibilityNodeInfo p = findById(collect(svc), ID_PAGER);
                        if (p == null) return;
                        for (int i = 0; i < back; i++) {
                            p.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                        }
                        Log.i(TAG, "QS paged back " + back + " page(s)");
                    } catch (Throwable t) { }
                }
            }, 400);
        }
    }

    private static List<AccessibilityNodeInfo> collect(AccessibilityService s) {
        List<AccessibilityNodeInfo> all = new ArrayList<AccessibilityNodeInfo>();
        List<AccessibilityWindowInfo> wins = null;
        try { wins = s.getWindows(); } catch (Throwable t) { }
        if (wins != null) {
            for (AccessibilityWindowInfo w : wins) {
                AccessibilityNodeInfo r = null;
                try { r = w.getRoot(); } catch (Throwable t) { continue; }
                if (r != null) all.addAll(flatten(r));
            }
        }
        if (all.isEmpty()) {
            AccessibilityNodeInfo r = null;
            try { r = s.getRootInActiveWindow(); } catch (Throwable t) { }
            if (r != null) all.addAll(flatten(r));
        }
        return all;
    }

    private static List<AccessibilityNodeInfo> flatten(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        if (root == null) return out;
        out.add(root);
        int n = root.getChildCount();
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo c = root.getChild(i);
            if (c != null) out.addAll(flatten(c));
        }
        return out;
    }

    private static AccessibilityNodeInfo findById(List<AccessibilityNodeInfo> all, String id) {
        for (AccessibilityNodeInfo n : all) {
            if (n == null) continue;
            if (id.equals(String.valueOf(n.getViewIdResourceName()))) return n;
        }
        return null;
    }

    /**
     * The Internet QS tile has no resource id. It is a clickable SystemUI node
     * whose descendant tile_label reads 互联网 / Internet (SystemUI's own
     * string).
     *
     * v70.6 ROOT-CAUSE FIX: the a11y class name of that node is NOT stable.
     *   A16 / HH2601 (MTK, works)  -> android.widget.Button
     *   A14 Nokia X20 (fails)      -> android.widget.Switch
     *   A15 HMD (fails)            -> android.widget.Switch
     * The old matcher hard-coded Button, so on A14/A15 the tile was invisible
     * to stage 1 -> 12 s timeout -> fallback to the direct toggle (which is
     * exactly the "internet->wifi doesn't work" symptom). Class is now ignored;
     * a candidate is any enabled+clickable SystemUI node that *contains* the
     * Internet label, and the SMALLEST such node wins (the QS container also
     * contains that label and would otherwise match).
     */
    private static AccessibilityNodeInfo findInternetTile(List<AccessibilityNodeInfo> all) {
        AccessibilityNodeInfo best = null;
        long bestArea = Long.MAX_VALUE;
        for (AccessibilityNodeInfo n : all) {
            if (n == null || !n.isClickable() || !n.isEnabled()) continue;
            CharSequence pkg = n.getPackageName();
            if (pkg == null || !"com.android.systemui".equals(pkg.toString())) continue;
            if (!isInternetTile(n)) continue;
            android.graphics.Rect b = new android.graphics.Rect();
            try { n.getBoundsInScreen(b); } catch (Throwable t) { continue; }
            long area = (long) b.width() * b.height();
            if (area <= 0) continue;
            if (area < bestArea) { bestArea = area; best = n; }
        }
        return best;
    }

    /** True when this SystemUI node (or a child tile_label) is the Internet tile. */
    private static boolean isInternetTile(AccessibilityNodeInfo n) {
        for (AccessibilityNodeInfo k : flatten(n)) {
            if (k == null) continue;
            if (!ID_TILE_LABEL.equals(String.valueOf(k.getViewIdResourceName()))) continue;
            if (isInternetWord(String.valueOf(k.getText()))) return true;
        }
        // Some builds drop tile_label and fold the state into content-desc,
        // e.g. "Internet,RX-yanfabu(us)". Keep it as a secondary matcher.
        return isInternetWord(String.valueOf(n.getContentDescription()))
                || isInternetWord(String.valueOf(n.getText()));
    }

    /** Prefix match, NOT equals: the tile appends the active network name. */
    private static boolean isInternetWord(String t) {
        if (t == null) return false;
        String s = t.trim();
        return s.startsWith("Internet") || s.startsWith("互联网") || s.startsWith("互聯網");
    }

    /** QS is open if any SystemUI tile label is on screen (tile-agnostic). */
    private static boolean qsVisible(List<AccessibilityNodeInfo> all) {
        for (AccessibilityNodeInfo n : all) {
            if (n == null) continue;
            if (ID_TILE_LABEL.equals(String.valueOf(n.getViewIdResourceName()))) return true;
        }
        return false;
    }
}
