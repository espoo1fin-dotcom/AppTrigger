package com.example.apptrigger;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * v43 — auto-clicker for the SYSTEM PACKAGE INSTALLER, so a batch update queued in
 * 应用宝 (com.tencent.android.qqdownloader, "YYB") finishes without a human tap.
 *
 * <p>Why this exists: 应用宝 downloads in batch, then for EVERY app hands over to the
 * AOSP installer, which shows one confirmation dialog
 * ("要更新此应用吗？" / 取消 / 更新) and, after the install, a success dialog
 * ("已安装应用。" / 完成 / 打开). Both need a tap, so a 78-app batch means 156 taps.
 *
 * <p>Selection is by RESOURCE-ID only — never by label text, so it is language
 * independent by construction (中文 / English / 日本語 behave identically):
 * <pre>
 *   screen   detected by view id                button tapped
 *   confirm  …:id/install_confirm_question…     android:id/button1  (positive)
 *   success  …:id/install_success               android:id/button2  (the non-"open" side)
 * </pre>
 * An installer window that matches neither id is left alone — never guess.
 *
 * <p>Hard safety rules (deliberate, do not "optimise" away):
 * <ul>
 *   <li>Only windows whose package is an INSTALLER are touched. 应用宝's own UI is
 *       never clicked, so a stray tap cannot start an unwanted download.</li>
 *   <li>On the success screen button1 is "打开/Open" (launches the app), so button2
 *       is taken; on the confirm screen button2 is "取消/Cancel", so button1 is
 *       taken. Neither is ever guessed from a label.</li>
 *   <li>Idempotence: the same dialog (installer pkg + title + screen) is clicked at
 *       most once per {@link #SAME_DIALOG_MS}, so the retry burst cannot double-tap
 *       a slow install.</li>
 * </ul>
 *
 * <p>Needs {@code flagReportViewIds} in accessibility_config.xml — without it every
 * {@code getViewIdResourceName()} returns null and this class is blind.
 *
 * <p>v46 — portability. Nothing here is tied to one screen size or density: every tap
 * is derived from live {@code getBoundsInScreen()} values, and the single geometric
 * threshold is expressed in dp, not px (see {@link #tapPositiveByGeometry}). Android
 * version differences are handled the same way as OEM differences: a ROM whose
 * installer does not expose the ids below lands in the "unknown" branch, is left
 * alone and gives up after 10 s — a foreign device fails SAFE (no tap at all)
 * rather than tapping whatever button happens to be there.
 */
public final class AutoClicker {
    private static final String TAG = "AutoClick";

    /** Substrings that identify the system installer's package name. */
    private static final String[] INSTALLER_HINTS = {"packageinstaller", "packagemanager"};

    /** View-id markers that identify WHICH installer screen is up (language free). */
    private static final String ID_SUCCESS = "install_success";
    private static final String ID_CONFIRM = "install_confirm";
    private static final String ID_PROGRESS = "progress_indeterminate";
    /**
     * v47: "App not installed as package appears to be invalid" and friends. A failed
     * install is still a COMPLETION page — it blocks an unattended batch exactly like
     * the success page does, so it has to be dismissed too.
     */
    private static final String ID_FAILED = "install_failed";
    /**
     * v47: {@code android:id/message} — the body of the "your phone is not allowed to
     * install unknown apps" page that sits between 文件管理器 and the real confirm
     * dialog on Android 12+. It has no install_* id, so v46 left it alone and the
     * whole sideload chain stalled. See {@link #isInstallActivity}.
     */
    private static final String ID_MESSAGE = "message";
    /** Present on every AlertDialog that has a title — the warn page has none. */
    private static final String ID_ALERT_TITLE = "alertTitle";

    /** Fixed framework ids of an AlertDialog's two buttons (same in every language). */
    private static final String BTN_POSITIVE = "android:id/button1";
    private static final String BTN_OTHER = "android:id/button2";

    /** Minimum gap before the SAME dialog may be clicked again. */
    private static final long SAME_DIALOG_MS = 8000L;
    /**
     * v50: retry interval for a GEOMETRY tap. A gesture tap can be accepted and then
     * dropped by InputDispatcher (see {@link #dispatchTap}), so one attempt proves
     * nothing — retry sooner than {@link #SAME_DIALOG_MS} while the watcher is alive.
     */
    private static final long GEOMETRY_RETRY_MS = 2500L;
    /**
     * v44: while an installer window is on screen we KEEP looking, instead of a
     * fixed burst. Reason (measured on HMD, 2026-11-27): the update dialog first
     * shows only “取消” while the package is being prepared ("正在准备安装应用…"),
     * and the positive button appears seconds later — sometimes after 8 s. A fixed
     * burst ends too early and then nothing re-arms, because a settled dialog emits
     * no further window events: the dialog just sits there.
     *
     * Cadence is deliberately slow (400 ms) and only runs while an installer window
     * exists, so the steady-state CPU cost when nothing is being installed is zero.
     */
    private static final long WATCH_EVERY_MS = 400L;
    /** Hard cap so a wedged installer window can never be polled forever. */
    private static final int WATCH_MAX_TICKS = 150;         // 400 ms * 150 = 60 s
    /** No installer window for this many ticks -> stop watching. */
    private static final int WATCH_IDLE_TICKS = 3;
    /** An installer window we do not understand (e.g. uninstall) -> give up sooner. */
    private static final int WATCH_UNKNOWN_TICKS = 25;      // 10 s

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static long lastClickMs = 0L;
    private static String lastKey = "";
    private static int clicks = 0;
    private static boolean prefOffLogged = false;
    private static boolean treeDumped = false;
    private static volatile String lastAction = "idle";

    /** v44 watcher state. */
    private static AccessibilityService svcRef = null;
    private static int watchTicks = 0;
    private static int idleTicks = 0;
    private static int unknownTicks = 0;
    /** Set by {@link #click}: was an installer window on screen at that attempt? */
    private static boolean lastPresent = false;
    /** "confirm" | "success" | "progress" | "unknown" | "none" — for logging / the UI status line. */
    private static String lastScreen = "none";
    /** Last id list we logged, so a 400 ms watcher cannot flood logcat. */
    private static String lastIds = "";
    /**
     * v47: Activity class from the last installer event ({@code event.getClassName()}).
     * This is the only language- AND version-independent way to tell
     * {@code PackageInstallerActivity} (install flow) from {@code UninstallerActivity}
     * (uninstall flow): both use the same dialog layout and the same button ids, and
     * both put text in {@code android:id/message}. A class name is code, not a label.
     */
    private static String lastCls = "";
    /** v50: was the last tap a bare gesture (may be dropped by the input pipeline)? */
    private static boolean lastTapGeometry = false;
    private static int geometryTaps = 0;
    private static boolean geometryDroppedLogged = false;
    /** Last dialog whose tree we dumped, so diagnosis costs one dump per dialog. */
    private static String lastDumpKey = "";

    private AutoClicker() {}

    /** One-line state for the config screen / logcat. */
    public static String status() {
        return lastAction + " (clicks=" + clicks + ")";
    }

    static boolean isInstaller(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(java.util.Locale.ROOT);
        for (String h : INSTALLER_HINTS) {
            if (p.contains(h)) return true;
        }
        return false;
    }

    /**
     * Called from the accessibility service for every event. Cheap: it only arms a
     * short retry burst, and only when the event could possibly be the installer
     * (installer package, SystemUI window change, or no package at all).
     */
    static void onEvent(final AccessibilityService svc, String pkg, String cls) {
        if (svc == null) return;
        if (!Prefs.autoInstall(svc)) {
            if (!prefOffLogged) { prefOffLogged = true; Log.i(TAG, "disabled in prefs — not arming"); }
            return;
        }
        prefOffLogged = false;
        // v47: remember which Activity is driving the installer, so the generic
        // "unknown apps" page can be told apart from an uninstall confirmation.
        if (cls != null && cls.length() > 0) lastCls = cls;
        // Only the installer's own events arm the watcher. SystemUI / null-package
        // events were also probed in the first v44 cut, but that put a window walk
        // on a very hot path (every status-bar content change) for no benefit: the
        // dialog always announces itself with its own window-state event, and the
        // "already on screen at reconnect" case is handled by armIfInstallerUp().
        if (isInstaller(pkg)) { arm(svc); }
    }

    /**
     * Start (or restart) the watcher. Called on every installer/SystemUI window
     * event, and once when the accessibility service reconnects — a dialog that was
     * already on screen when we (re)started emits no event of its own.
     */
    static void armIfInstallerUp(AccessibilityService svc) {
        if (svc == null || !Prefs.autoInstall(svc)) return;
        try {
            AccessibilityNodeInfo r = installerRoot(svc);
            if (r == null) return;
            try { r.recycle(); } catch (Throwable ignored) {}
            Log.i(TAG, "installer already on screen at (re)connect — arming");
            arm(svc);
        } catch (Throwable ignored) {}
    }

    /** Is the Activity we last saw the installer's own install flow (not uninstall)? */
    private static boolean isInstallActivity() {
        // PackageInstallerActivity / InstallStart / InstallSuccess / InstallFailed all
        // live in the install flow. UninstallerActivity contains neither substring.
        // NOT used as a hard gate: measured on the DUT, a window-state event for the
        // installer arrives with the PREVIOUS activity still cached (documentsui), so a
        // class-based veto silently disables the whole warn-page path.
        return lastCls.contains("PackageInstallerActivity")
                || lastCls.contains("InstallStart")
                || lastCls.contains("InstallSuccess")
                || lastCls.contains("InstallFailed");
    }    private static void arm(AccessibilityService svc) {
        svcRef = svc;
        H.removeCallbacksAndMessages(null);
        watchTicks = 0;
        idleTicks = 0;
        unknownTicks = 0;
        H.post(WATCH);
    }

    /**
     * The watcher: one attempt every {@link #WATCH_EVERY_MS} while an installer
     * window is on screen. Stops on: click done, window gone, unknown screen for
     * {@link #WATCH_UNKNOWN_TICKS}, or the {@link #WATCH_MAX_TICKS} cap.
     */
    private static final Runnable WATCH = new Runnable() {
        @Override public void run() {
            final AccessibilityService svc = svcRef;
            if (svc == null) { watchTicks = 0; return; }
            if (!Prefs.autoInstall(svc)) { watchTicks = 0; return; }

            watchTicks++;
            boolean clicked = click(svc, false);

            if (clicked) { watchTicks = 0; return; }             // dialog handled

            if (!lastPresent) {
                // Nothing to do on this screen (yet). Keep an eye open for a moment:
                // the installer window may be about to appear.
                if (++idleTicks >= WATCH_IDLE_TICKS) { watchTicks = 0; return; }
            } else {
                idleTicks = 0;
                if ("unknown".equals(lastScreen) && ++unknownTicks >= WATCH_UNKNOWN_TICKS) {
                    Log.i(TAG, "giving up on unknown installer screen after "
                            + unknownTicks + " ticks");
                    watchTicks = 0;
                    return;
                }
            }
            if (watchTicks >= WATCH_MAX_TICKS) { watchTicks = 0; return; }
            H.postDelayed(this, WATCH_EVERY_MS);
        }
    };

    /**
     * One attempt. {@code manual} = the "test now" button: ignores the enable flag
     * and the same-dialog throttle, but still honours the package allow-list and the
     * id-only rule.
     */
    static boolean click(AccessibilityService svc, boolean manual) {
        if (svc == null) return false;
        if (!manual && !Prefs.autoInstall(svc)) return false;

        AccessibilityNodeInfo root = installerRoot(svc);
        lastPresent = root != null;
        if (root == null) {
            lastScreen = "none";
            if (!manual) lastAction = "no installer window";
            return false;
        }
        try {
            // v50: force a re-read of the tree. The first snapshot of a dialog can be
            // taken while it is still being laid out (取消 present, 安装 not yet), and a
            // settled dialog emits no further content change — so every later read
            // returns the SAME partial tree. That is exactly why button1 is "not in the
            // tree" here while uiautomator, querying the same window at the same moment,
            // sees it. refresh() re-reads the node from the source process.
            try { root.refresh(); } catch (Throwable ignored) {}
            String pkg = str(root.getPackageName());
            if (!isInstaller(pkg)) { lastPresent = false; lastScreen = "none"; return false; }

            // Which installer screen is this? Both markers are view ids, so the
            // answer does not depend on the ROM language.
            if (hasViewId(root, pkg, ID_SUCCESS)) {
                lastScreen = "success";
                return act(svc, root, pkg, "success", manual);
            }
            if (hasViewId(root, pkg, ID_CONFIRM)) {
                lastScreen = "confirm";
                return act(svc, root, pkg, "confirm", manual);
            }
            if (hasViewId(root, pkg, ID_FAILED)) {
                lastScreen = "failed";
                return act(svc, root, pkg, "failed", manual);
            }
            // v47: the sideload gate page on Android 12+ ("your phone is not allowed to
            // install unknown apps from this source", 取消 / 继续). It carries no
            // install_* id at all, which is why v46 stalled here for 10 s and left the
            // install half-done.
            //
            // Three structural guards, all of them ids rather than wording, so this is
            // language independent — and all of them must hold, so a foreign ROM fails
            // SAFE (nothing tapped):
            //   * android:id/message exists (a body text is shown);
            //   * android:id/alertTitle does NOT exist — the confirm dialog, the success
            //     dialog and the uninstall dialog all carry a title (the app name), the
            //     warn page does not. This is what separates it from an UNINSTALL
            //     confirmation, which is otherwise the very same Cancel/OK layout and
            //     where tapping the positive button destroys data;
            //   * no id starts with "uninstall" (second, redundant guard).
            // The Activity class is used as an extra veto only when it is known: on this
            // DUT getClassName() reports the event SOURCE (android.widget.ScrollView),
            // not the Activity, so it must never be a hard requirement.
            if (hasViewId(root, pkg, ID_MESSAGE)
                    && !hasViewId(root, pkg, ID_ALERT_TITLE)
                    && !hasViewId(root, pkg, "uninstall")) {
                lastScreen = "warn";
                return act(svc, root, pkg, "warn", manual);
            }
            // Preparation phase ("正在准备安装应用…"): same window, no question yet.
            boolean preparing = hasViewId(root, pkg, ID_PROGRESS);
            lastScreen = preparing ? "progress" : "unknown";
            lastAction = preparing
                    ? "installer is preparing — waiting" : "installer window, unknown screen — left alone";
            String ids = idsOf(root);
            if (!ids.equals(lastIds)) {
                lastIds = ids;
                Log.i(TAG, "installer screen=" + lastScreen + " (no question yet), ids=" + ids);
                if (!preparing) {
                    // v46: one self-identifying line, so a foreign ROM can be diagnosed
                    // from a log alone without asking which device it came from.
                    android.util.DisplayMetrics dm = null;
                    try { dm = svc.getResources().getDisplayMetrics(); } catch (Throwable ignored) {}
                    Log.i(TAG, "unrecognised installer: " + android.os.Build.MANUFACTURER + " "
                            + android.os.Build.MODEL + " sdk=" + android.os.Build.VERSION.SDK_INT
                            + (dm == null ? "" : " screen=" + dm.widthPixels + "x" + dm.heightPixels
                                    + " density=" + dm.density)
                            + " pkg=" + pkg + " act=" + lastCls);
                    dumpTree(svc, root);
                }
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "click error: " + t.getMessage());
            return false;
        } finally {
            // root came from getRootInActiveWindow()/window.getRoot(); this method owns it.
            try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    /** Tap the right button for the screen that is up, once per dialog. */
    private static boolean act(AccessibilityService svc, AccessibilityNodeInfo root,
                               String pkg, String screen, boolean manual) {
        final boolean done = "success".equals(screen) || "failed".equals(screen);
        String title = titleOf(root);
        String key = pkg + "|" + title + "|" + screen;
        long now = System.currentTimeMillis();
        long throttle = lastTapGeometry ? GEOMETRY_RETRY_MS : SAME_DIALOG_MS;
        if (!manual && key.equals(lastKey) && now - lastClickMs < throttle) {
            return false;   // this exact dialog was already handled
        }
        if (!key.equals(lastKey)) { geometryTaps = 0; geometryDroppedLogged = false; }
        // v52: one tree dump per dialog, taken BEFORE any lookup, so a ROM whose confirm
        // page hides its positive button can be diagnosed from the device alone (the
        // earlier dump only ran after a failed tap, i.e. never for the screens that
        // matter). Bounded to one per dialog key, so it cannot flood.
        if (!key.equals(lastDumpKey)) {
            lastDumpKey = key;
            Rect rb = new Rect();
            try { root.getBoundsInScreen(rb); } catch (Throwable ignored) {}
            try { Log.i(TAG, "dialog " + key + " root win=" + root.getWindowId()
                    + " bounds=" + rb.toShortString()); } catch (Throwable ignored) {}
            dumpTree(svc, root);
        }

        AccessibilityNodeInfo hit = null;
        if ("success".equals(screen)) {
            hit = find(root, BTN_OTHER);
            if (hit == null) {
                refreshTree(root, 3);           // v53: see the confirm branch below
                hit = find(root, BTN_OTHER);
            }
            if (hit == null) {
                // v46: some skins show ONLY "完成/Finish" on the success page. When the
                // button bar holds exactly one clickable, that button IS the done side
                // and taking it is safe — no label reading needed. If TWO are present we
                // cannot tell 完成 from 打开 without reading labels (deliberately
                // forbidden), so we do not guess: keep waiting. The old fallback here was
                // find(button1), which on a two-button bar is "打开/Open" and would have
                // launched the app mid-batch.
                hit = lonePanelButton(root);
            }
        } else if ("failed".equals(screen)) {
            // "App not installed …": one 完成/Done button, and on this page it is
            // button1 while button2 does not exist. Only the lone-button rule is safe
            // here; guessing button ids would risk 打开 on a page that also has a retry.
            refreshTree(root, 3);
            hit = lonePanelButton(root);
        } else {
            hit = find(root, BTN_POSITIVE);
            if (hit == null) {
                // v53 — the real reason the positive button "is not in the tree" on this
                // ROM. The framework caches every node's CHILD ID LIST at snapshot time
                // and only re-reads it when the app emits an accessibility event. This
                // installer adds 安装 AFTER the dialog is already on screen and then
                // emits nothing, so the cache keeps "buttonPanel -> [Cancel]" forever:
                // the button is visibly there (uiautomator, which opens a fresh
                // connection for every dump, sees it) but absent for us. Measured tree:
                //   ScrollView id/android:id/buttonPanel
                //     LinearLayout
                //       Button id/android:id/button2 text/Cancel
                // refresh() re-reads a node AND its child list from the app process, so
                // walk the first few levels refreshing, then look again.
                refreshTree(root, 3);
                hit = find(root, BTN_POSITIVE);
            }
            if (hit == null) hit = freshScanPositive(root);
            if (hit == null) hit = positiveFromPanel(root);
        }

        boolean ok;
        String shownId;
        boolean geometry = false;
        if (hit != null) {
            shownId = str(hit.getViewIdResourceName());
            ok = tap(svc, hit);
        } else if (!done) {
            // Last resort: the positive button is drawn but not exposed to us. The
            // negative button IS in the tree, and AlertDialog puts the positive one
            // immediately AFTER it on the end edge. Tap a point just past the
            // negative button's right edge — and only when there is a wide enough
            // gap there to be sure a second button really exists. When 取消 is the
            // only button (the "preparing" state) the gap is ~30 px, so nothing is
            // tapped at all: an unattended run can never cancel an install.
            shownId = "(geometry)";
            geometry = true;
            ok = tapPositiveByGeometry(svc, root);
        } else {
            shownId = "(none)";
            ok = false;
        }

        if (!ok) {
            if (!manual) lastAction = "waiting for " + (done ? "the done button" : "the positive button");
            String ids = idsOf(root);
            boolean newIds = !ids.equals(lastIds);
            if (newIds) {
                lastIds = ids;
                Log.i(TAG, "no button yet, screen=" + screen + " ids=" + ids + " act=" + lastCls);
            }
            // v50: dump once per dialog even when the ids did not change — a partial
            // snapshot is exactly the case where the ids repeat but the tree is wrong.
            if (newIds || !key.equals(lastDumpKey)) {
                lastDumpKey = key;
                dumpTree(svc, root);
            }
            return false;
        }
        lastKey = key;
        lastClickMs = now;
        lastTapGeometry = geometry;
        clicks++;
        lastAction = (done ? "clicked done on " : "clicked install on ") + title;
        Log.i(TAG, "clicked " + shownId + " (" + (done ? "done" : "positive") + ") on "
                + title + " [pkg=" + pkg + ", screen=" + screen + "]");
        if (geometry) {
            // A gesture tap can be ACCEPTED and then dropped: on this DUT (Android 16,
            // HYMA A10) InputDispatcher logs "Untrusted touch due to occlusion by
            // /1000" and "Dropping untrusted touch event" for every injected tap over
            // the installer dialog, while `adb shell input tap` — a trusted injection —
            // works at the same coordinate. So keep the watcher alive and try again
            // after GEOMETRY_RETRY_MS; the id-based click is the only reliable path and
            // it may become available once the tree stops being stale.
            if (++geometryTaps >= 2 && !geometryDroppedLogged) {
                geometryDroppedLogged = true;
                Log.w(TAG, "geometry tap had no visible effect — InputDispatcher drops "
                        + "untrusted touches on occluded windows; waiting for the button id");
            }
            return false;                       // keep watching
        }
        geometryTaps = 0;
        H.removeCallbacksAndMessages(null);     // node click: one tap per dialog is enough
        return true;
    }

    /**
     * Tap the positive side when the node is simply not in the tree we can read.
     *
     * <p>The negative button IS in the tree, and an AlertDialog lays its buttons out
     * on the end edge in view order [negative][positive]. So the positive button
     * starts exactly at the negative button's right edge — on this device both are
     * 160 px wide and share the edge at x=823 (uiautomator, 2026-11-27).
     *
     * <p>The guard is what makes this safe for unattended batches: it only fires
     * when there is a wide gap on that side (>= 120 px), i.e. a SECOND button really
     * exists. In the "正在准备安装应用…" state 取消 is the only button and sits flush
     * against the end edge (30 px gap), so nothing is tapped at all — this can never
     * hit 取消 and cancel an install.
     */
    private static boolean tapPositiveByGeometry(AccessibilityService svc,
                                                 AccessibilityNodeInfo root) {
        AccessibilityNodeInfo panel = find(root, "android:id/buttonPanel");
        if (panel == null) return false;
        Rect pb = new Rect();
        try { panel.getBoundsInScreen(pb); } catch (Throwable t) { return false; }
        if (pb.width() <= 0) return false;

        AccessibilityNodeInfo neg = null;
        for (AccessibilityNodeInfo n : flatten(panel)) {
            boolean clickable;
            try { clickable = n.isClickable(); } catch (Throwable t) { clickable = false; }
            if (clickable) neg = n;          // last clickable = the negative button
        }
        if (neg == null) return false;
        Rect nb = new Rect();
        try { neg.getBoundsInScreen(nb); } catch (Throwable t) { return false; }
        int free = pb.right - nb.right;
        // v46: this guard used to be a raw 120 px. That is 46 dp on the 420 dpi test
        // device but 80 dp on a 240 dpi panel, so on a low-density (or up-scaled)
        // display a genuine two-button bar could be mistaken for the single-button
        // "preparing" state — and nothing would ever be tapped. Use dp, and in
        // addition require a decent fraction of the negative button's own width: when
        // a second button exists it is about as wide as the first, while a lone 取消
        // only has the panel's end padding (~12 dp) behind it.
        float den = 1f;
        try { den = svc.getResources().getDisplayMetrics().density; } catch (Throwable ignored) {}
        if (den <= 0f) den = 1f;
        int minGap = (int) Math.max(48f * den, nb.width() * 0.5f);
        if (free < minGap) return false;
        int x = nb.right + free / 2;          // centre of the (inferred) second button
        int y = nb.centerY();
        Log.i(TAG, "positive button not in tree — tapping geometry (" + x + "," + y
                + ") gap=" + free + " minGap=" + minGap + " density=" + den
                + " neg=" + nb.toShortString());
        return tapAt(svc, x, y);
    }

    /**
     * Raw gesture tap at a screen point.
     *
     * <p>v47 — two fixes, both measured on the DUT (HYMA A10, Android 16, 1080x2436,
     * 2026-11-28):
     * <ol>
     *   <li>The stroke gets a 1 px segment instead of being a single point. A path
     *       built from one {@code moveTo} has zero length, and on this ROM the
     *       generated DOWN/UP pair is silently dropped by the input pipeline:
     *       {@code dispatchGesture} returns true, nothing throws, nothing moves. Four
     *       taps logged at (910,1377) left the dialog untouched, while
     *       {@code input tap 894 1377} on the very same window advanced it at once.</li>
     *   <li>The completion callback is wired up, so logcat can tell "injected and
     *       consumed" apart from "accepted, then cancelled".</li>
     * </ol>
     */
    private static boolean tapAt(AccessibilityService svc, int x, int y) {
        return dispatchTap(svc, x, y, "geometry");
    }

    private static boolean dispatchTap(AccessibilityService svc, final int x, final int y,
                                       final String why) {
        try {
            Path path = new Path();
            path.moveTo(x, y);
            path.lineTo(x, y + 1);            // v47: zero-length strokes are dropped
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, 60))
                    .build();
            boolean ok = svc.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription d) {
                    Log.i(TAG, "gesture " + why + " completed at " + x + "," + y);
                }
                @Override public void onCancelled(GestureDescription d) {
                    Log.w(TAG, "gesture " + why + " CANCELLED at " + x + "," + y);
                }
            }, null);
            if (!ok) Log.w(TAG, "dispatchGesture returned false (" + why + ") at " + x + "," + y);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "tapAt failed: " + t.getMessage());
            return false;
        }
    }

    /**
     * v53: re-read the first {@code depth} levels of a tree from the source process.
     *
     * <p>{@code AccessibilityNodeInfo.refresh()} is the only way to force the framework
     * to drop its cached child-id list for a node; without it a view added to an
     * already-visible window stays invisible to accessibility until the app happens to
     * emit another event. Children are collected AFTER each refresh, which is the whole
     * point of the walk.
     */
    private static void refreshTree(AccessibilityNodeInfo root, int depth) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        for (int level = 0; level <= depth && !q.isEmpty(); level++) {
            int n = q.size();
            for (int i = 0; i < n; i++) {
                AccessibilityNodeInfo x = q.poll();
                if (x == null) continue;
                try { x.refresh(); } catch (Throwable ignored) {}
                int kids = 0;
                try { kids = x.getChildCount(); } catch (Throwable ignored) {}
                for (int k = 0; k < kids; k++) {
                    AccessibilityNodeInfo c = null;
                    try { c = x.getChild(k); } catch (Throwable ignored) {}
                    if (c != null) q.add(c);
                }
            }
        }
    }

    /**
     * v54: last id-based attempt before the gesture fallback.
     *
     * <p>{@code findAccessibilityNodeInfosByText} makes the app process search its own
     * view hierarchy for a text match and hand back the matching nodes. Unlike a
     * {@code getChild()}-walk, which is served from this connection's cached child
     * lists, every hit is a freshly obtained node. Probing it with the empty string is
     * therefore a cheap "give me live nodes from this window" request; the RESULT is
     * still filtered strictly by id — only a node whose id ends in
     * {@code /button1} is accepted, and never {@code /button2}. No label is read, so
     * this stays language independent.
     */
    private static AccessibilityNodeInfo freshScanPositive(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = null;
        try { all = root.findAccessibilityNodeInfosByText(""); } catch (Throwable ignored) {}
        if (all == null || all.isEmpty()) return null;
        AccessibilityNodeInfo best = null;
        StringBuilder sb = new StringBuilder();
        for (AccessibilityNodeInfo n : all) {
            if (n == null) continue;
            String id = str(n.getViewIdResourceName());
            boolean clk = false;
            try { clk = n.isClickable(); } catch (Throwable ignored) {}
            sb.append(id == null ? "-" : id).append(clk ? "(click)" : "").append(' ');
            if (!clk || id == null) continue;
            if (id.endsWith("/button2")) continue;          // never 取消 / Cancel
            if (id.endsWith("/button1")) best = n;
        }
        Log.i(TAG, "live text scan: " + all.size() + " nodes -> " + sb);
        return best;
    }

    /**
     * Look a button up by id. The framework lookup is tried first (it walks its own
     * cached tree), then a manual walk as a fallback.
     */
    private static AccessibilityNodeInfo find(AccessibilityNodeInfo root, String viewId) {
        try {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(viewId);
            if (l != null) {
                for (AccessibilityNodeInfo n : l) {
                    if (n != null) return n;
                }
            }
        } catch (Throwable ignored) {}
        String suffix = viewId.substring(viewId.indexOf('/') + 1);
        for (AccessibilityNodeInfo n : flatten(root)) {
            String id = str(n.getViewIdResourceName());
            if (id != null && (id.equals(viewId) || id.endsWith("/" + suffix))) return n;
        }
        return null;
    }


    /**
     * Last clickable button inside {@code android:id/buttonPanel} whose id is not
     * {@code button2}. See the comment at the call site for why the LAST one is the
     * positive side in both LTR and RTL layouts.
     */
    private static AccessibilityNodeInfo positiveFromPanel(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo panel = find(root, "android:id/buttonPanel");
        if (panel == null) return null;
        AccessibilityNodeInfo best = null;
        for (AccessibilityNodeInfo n : flatten(panel)) {
            String id = str(n.getViewIdResourceName());
            if (id != null && id.endsWith("/button2")) continue;   // never 取消 / Cancel
            boolean clickable;
            try { clickable = n.isClickable(); } catch (Throwable t) { clickable = false; }
            if (!clickable) continue;
            best = n;
        }
        if (best != null) Log.i(TAG, "button1 missing — using last panel button ("
                + best.getClassName() + ")");
        return best;
    }

    /**
     * v46: the ONLY clickable inside {@code android:id/buttonPanel}, or null when the
     * panel is missing or holds more than one.
     *
     * <p>Purpose: a success page that offers nothing but "完成/Finish". With exactly
     * one button there is no 打开 to confuse it with, so tapping it needs no label
     * reading at all. Returning null for two-or-more is the guard that keeps this from
     * ever pressing "打开/Open" — a wrong tap there launches an app in the middle of an
     * unattended batch, which is worse than not finishing.
     */
    private static AccessibilityNodeInfo lonePanelButton(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo panel = find(root, "android:id/buttonPanel");
        if (panel == null) return null;
        AccessibilityNodeInfo only = null;
        int count = 0;
        for (AccessibilityNodeInfo n : flatten(panel)) {
            if (n == panel) continue;
            boolean clickable;
            try { clickable = n.isClickable(); } catch (Throwable t) { continue; }
            if (!clickable) continue;
            if (++count > 1) return null;        // 完成 + 打开: cannot tell them apart
            only = n;
        }
        if (only != null) {
            Log.i(TAG, "button bar holds a single button — taking it ("
                    + only.getClassName() + " id=" + str(only.getViewIdResourceName()) + ")");
        }
        return only;
    }

    /**
     * Is a view with this id present? The id prefix is the installer's own package,
     * which differs per ROM (com.android.packageinstaller vs
     * com.google.android.packageinstaller), so a few candidates are tried.
     */
    private static boolean hasViewId(AccessibilityNodeInfo root, String pkg, String marker) {
        String[] prefixes = {pkg, "com.android.packageinstaller", "com.google.android.packageinstaller"};
        for (String p : prefixes) {
            if (p == null) continue;
            try {
                List<AccessibilityNodeInfo> l =
                        root.findAccessibilityNodeInfosByViewId(p + ":id/" + marker);
                if (l != null && !l.isEmpty()) return true;
            } catch (Throwable ignored) {}
        }
        // …and one walk-based scan for ROMs whose id prefix is something else.
        // NOTE: compare only the part AFTER the last '/', and require it to START
        // with the marker. Therefore:
        //   install_confirm_question_update  -> match
        //   uninstall_confirm               -> NO match (starts with 'u')
        // A plain contains() would confuse the two, and clicking 确定 on an
        // uninstall dialog is destructive.
        for (AccessibilityNodeInfo n : flatten(root)) {
            String id = str(n.getViewIdResourceName());
            if (id == null) continue;
            int slash = id.lastIndexOf('/');
            String tail = slash >= 0 ? id.substring(slash + 1) : id;
            if (tail.startsWith(marker)) return true;
        }
        return false;
    }

    /** Root node of the installer window, regardless of which window holds focus. */
    private static AccessibilityNodeInfo installerRoot(AccessibilityService svc) {
        AccessibilityNodeInfo r = null;
        try { r = svc.getRootInActiveWindow(); } catch (Throwable ignored) {}
        if (r != null) {
            if (isInstaller(str(r.getPackageName()))) return r;
            try { r.recycle(); } catch (Throwable ignored) {}
        }
        try {
            List<AccessibilityWindowInfo> ws = svc.getWindows();
            if (ws == null) return null;
            AccessibilityNodeInfo found = null;
            for (AccessibilityWindowInfo w : ws) {
                if (w == null) continue;
                AccessibilityNodeInfo wr = null;
                try { wr = w.getRoot(); } catch (Throwable ignored) {}
                if (wr == null) continue;
                if (isInstaller(str(wr.getPackageName())) && found == null) {
                    found = wr;            // keep it, do not recycle
                } else {
                    try { wr.recycle(); } catch (Throwable ignored) {}
                }
            }
            return found;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Dialog title = the app being installed; used to tell consecutive dialogs apart. */
    private static String titleOf(AccessibilityNodeInfo root) {
        try {
            List<AccessibilityNodeInfo> l =
                    root.findAccessibilityNodeInfosByViewId("android:id/alertTitle");
            if (l != null) {
                for (AccessibilityNodeInfo n : l) {
                    String t = str(n.getText());
                    if (t != null && t.length() > 0) return t;
                }
            }
        } catch (Throwable ignored) {}
        return "?";
    }

    /**
     * Breadth-first list of every node in the tree. Nodes are NOT recycled per-node
     * here: recycling a parent while walking its children invalidates the walk. The
     * list is short (a dialog is < 40 nodes) and dies with the root.
     *
     * <p>v46 capped at 1500 instead of 400: the classic AlertDialog is tiny, but a
     * newer full-screen installer page (permission list + buttons) can exceed 400
     * nodes, and a BFS cut short would silently lose the button row. Only the
     * walk-based helpers are affected — {@code findAccessibilityNodeInfosByViewId}
     * has its own traversal and is never truncated by this.
     */
    private static List<AccessibilityNodeInfo> flatten(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        while (!q.isEmpty() && out.size() < 1500) {
            AccessibilityNodeInfo n = q.poll();
            out.add(n);
            int kids = 0;
            try { kids = n.getChildCount(); } catch (Throwable ignored) {}
            for (int i = 0; i < kids; i++) {
                AccessibilityNodeInfo c = null;
                try { c = n.getChild(i); } catch (Throwable ignored) {}
                if (c != null) q.add(c);
            }
        }
        return out;
    }

    /**
     * ACTION_CLICK first; if the node is not clickable, walk up to the nearest
     * clickable ancestor; as a last resort tap its bounds by gesture (the service
     * declares canPerformGestures).
     */
    private static boolean tap(AccessibilityService svc, AccessibilityNodeInfo node) {
        try {
            if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }
        } catch (Throwable ignored) {}
        AccessibilityNodeInfo p = node;
        for (int i = 0; i < 3 && p != null; i++) {
            AccessibilityNodeInfo parent = null;
            try { parent = p.getParent(); } catch (Throwable ignored) {}
            if (parent == null) break;
            try {
                if (parent.isClickable()
                        && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
            } catch (Throwable ignored) {}
            p = parent;
        }
        try {
            Rect b = new Rect();
            node.getBoundsInScreen(b);
            if (b.width() <= 0 || b.height() <= 0) return false;
            // v47: same zero-length-stroke fix as tapAt().
            return dispatchTap(svc, b.centerX(), b.centerY(), "node-bounds");
        } catch (Throwable t) {
            return false;
        }
    }

    /** Debug helper: the resource-ids present in this window (bounded, deduped). */
    private static String idsOf(AccessibilityNodeInfo root) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (AccessibilityNodeInfo node : flatten(root)) {
            String id = str(node.getViewIdResourceName());
            if (id == null) continue;
            if (sb.indexOf(id) >= 0) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
            if (++n >= 24) break;      // v46: 12 was too few on a full-screen installer page
        }
        return sb.length() == 0 ? "<none: view ids not reported>" : sb.toString();
    }

    /** Debug helper: one tree dump to a file, only after a dialog we could not handle. */
    private static void dumpTree(AccessibilityService svc, AccessibilityNodeInfo root) {
        if (treeDumped) return;
        treeDumped = true;
        StringBuilder sb = new StringBuilder();
        try {
            List<AccessibilityWindowInfo> ws = svc.getWindows();
            sb.append("windows=").append(ws == null ? -1 : ws.size()).append('\n');
            if (ws != null) {
                for (AccessibilityWindowInfo w : ws) {
                    if (w == null) continue;
                    sb.append("win type=").append(w.getType())
                            .append(" focused=").append(w.isFocused())
                            .append(" active=").append(w.isActive())
                            .append(" layer=").append(w.getLayer())
                            .append('\n');
                    try { w.recycle(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            sb.append("windows error: ").append(t.getMessage()).append('\n');
        }
        sb.append("root pkg=").append(root.getPackageName()).append('\n');
        int i = 0;
        for (AccessibilityNodeInfo n : flatten(root)) {
            if (i++ > 60) break;
            Rect b = new Rect();
            try { n.getBoundsInScreen(b); } catch (Throwable ignored) {}
            sb.append("node class=").append(n.getClassName())
                    .append(" id=").append(n.getViewIdResourceName())
                    .append(" text=").append(n.getText())
                    .append(" clickable=").append(n.isClickable())
                    .append(" bounds=").append(b.toShortString())
                    .append('\n');
        }
        try {
            java.io.File dir = svc.getExternalFilesDir(null);
            java.io.FileOutputStream fo = new java.io.FileOutputStream(
                    new java.io.File(dir, "tree.txt"));
            fo.write(sb.toString().getBytes("UTF-8"));
            fo.close();
            Log.i(TAG, "tree dumped to " + new java.io.File(dir, "tree.txt"));
        } catch (Throwable t) {
            Log.w(TAG, "tree dump failed: " + t.getMessage());
            // Last resort: log it.
            for (String line : sb.toString().split("\n")) Log.i(TAG, " " + line);
        }
    }

    private static String str(CharSequence cs) {
        return (cs == null) ? null : cs.toString();
    }
}
