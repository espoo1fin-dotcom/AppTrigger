#!/usr/bin/env python3
"""AppTrigger 1-hour unattended test suite. Pure stdlib + adb, no LLM/API calls.

Usage:
  python test_aptrigger_1hour.py --serial LBTSUKJRTSM749C6 --minutes 60
  python test_aptrigger_1hour.py --minutes 2 --outdir smoke     # quick smoke

Exit: 0 = no FAIL (SKIP allowed), 1 = at least one FAIL, 2 = preflight blocked.
"""
import argparse
import csv
import json
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from datetime import datetime

APP = "com.example.apptrigger"
A11Y = "com.example.apptrigger/.TriggerAccessibilityService"
SEC_NIGHT = "ui_night_mode"
SEC_INVERT = "accessibility_display_inversion_enabled"
NORMAL = (2, 0)
TARGET = (1, 1)


def ts():
    return datetime.now().strftime("%H:%M:%S")


def run(cmd, timeout=30):
    try:
        p = subprocess.run(cmd, shell=True, capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=timeout)
        return p.stdout.strip(), p.stderr.strip(), p.returncode
    except subprocess.TimeoutExpired:
        return "", "TIMEOUT", 124


class DUT:
    def __init__(self, serial, target, out):
        self.s = serial
        self.target = target
        self.out = out
        self.results = []
        self.metric_rows = []
        self.changed_targets = False
        self.idle_enabled_before = False
        self.timeout_before = 10

    def sh(self, cmd, timeout=30):
        # Python shell=True uses cmd.exe on Windows, which does not honour
        # shlex.quote's single quotes. Double quotes work on cmd + Git Bash and
        # still let adbd interpret pipes/redirects inside the remote command.
        safe = cmd.replace('"', '\\"')
        return run('adb -s %s shell "%s"' % (self.s, safe), timeout)

    def raw(self, cmd, timeout=30):
        return run("adb -s %s %s" % (self.s, cmd), timeout)

    def get(self, key, kind="secure"):
        o, _, _ = self.sh("settings get %s %s" % (kind, key))
        return o.strip()

    def state(self):
        n = self.get(SEC_NIGHT)
        i = self.get(SEC_INVERT)
        try:
            return int(n), int(i)
        except ValueError:
            return None

    def wait_state(self, expected, timeout=8.0):
        end = time.time() + timeout
        while time.time() < end:
            if self.state() == expected:
                return True
            time.sleep(0.2)
        return False

    def latency(self, action, expected):
        t0 = time.time()
        action()
        ok = self.wait_state(expected)
        return (ok, round((time.time() - t0) * 1000))

    def home(self):
        self.sh("input keyevent 3")

    def launch(self, pkg=None):
        pkg = pkg or self.target
        # MONKEY uses the launcher category: works for any normal app.
        self.sh("monkey -p %s -c android.intent.category.LAUNCHER 1" % pkg)

    def kill(self, pkg=None):
        self.sh("am force-stop %s" % (pkg or self.target))

    def log(self):
        o, _, _ = self.raw("logcat -d -v threadtime")
        return o

    def clear_log(self):
        self.raw("logcat -c")

    def pid(self):
        o, _, _ = self.sh("pidof %s" % APP)
        return o.split()[0] if o.strip() else None

    def prefs(self):
        o, _, _ = self.sh("run-as %s cat shared_prefs/apptrigger_prefs.xml" % APP)
        return o

    def record(self, case, step, expected, actual, ok, latency_ms=None, note=""):
        status = "PASS" if ok else "FAIL"
        self.results.append({
            "time": ts(), "case": case, "step": step,
            "expected": str(expected), "actual": str(actual),
            "status": status, "latency_ms": latency_ms, "note": note,
        })
        print("[%s] %-6s %-5s %-28s exp=%s act=%s%s" %
              (ts(), status, case, step, expected, actual,
               "" if latency_ms is None else " %dms" % latency_ms))

    def skip(self, case, step, note):
        self.results.append({
            "time": ts(), "case": case, "step": step, "expected": "-",
            "actual": "SKIP", "status": "SKIP", "latency_ms": None, "note": note,
        })
        print("[%s] SKIP   %-5s %-28s %s" % (ts(), case, step, note))

    def ui_dump(self):
        self.sh("uiautomator dump /sdcard/at.xml >/dev/null 2>&1")
        o, _, _ = self.sh("cat /sdcard/at.xml")
        try:
            return ET.fromstring(o)
        except Exception:
            return None

    @staticmethod
    def _bounds(node):
        b = node.get("bounds", "")
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", b)
        if not m:
            return None
        x1, y1, x2, y2 = [int(v) for v in m.groups()]
        return (x1 + x2) // 2, (y1 + y2) // 2

    def tap_text(self, needle, hint=False):
        root = self.ui_dump()
        if root is None:
            return False
        for n in root.iter("node"):
            if hint:
                val = n.get("hint", "") or ""
            else:
                val = (n.get("text", "") or "") + " " + (n.get("content-desc", "") or "")
            if needle.lower() in val.lower():
                p = self._bounds(n)
                if p:
                    self.sh("input tap %d %d" % p)
                    return True
        return False

    def tap_edittext(self, index=0):
        root = self.ui_dump()
        if root is None:
            return False
        edits = [n for n in root.iter("node")
                 if (n.get("class") or "").endswith("EditText")]
        if len(edits) <= index:
            return False
        p = self._bounds(edits[index])
        if not p:
            return False
        self.sh("input tap %d %d" % p)
        return True

    def open_config(self):
        self.sh("am start -n %s/.ConfigActivity" % APP)
        time.sleep(1)

    def idle_checked(self):
        root = self.ui_dump()
        if root is None:
            return None
        for n in root.iter("node"):
            if "Stop detection after" in (n.get("text") or ""):
                return n.get("checked") == "true"
        return None

    def set_idle(self, on):
        cur = self.idle_checked()
        if cur is None:
            return False
        if cur != on:
            self.tap_text("Stop detection after")
        return True

    def set_timeout(self, sec):
        if not self.tap_edittext(1):
            return False
        self.sh("input keyevent 123")
        self.sh("input keyevent " + " ".join(["67"] * 6))
        self.sh("input text %d" % sec)
        return self.tap_text("Save idle timeout (10-120 s)")

    def set_pref_targets(self, value):
        if not self.tap_edittext(0):
            return False
        self.sh("input keyevent 123")
        self.sh("input keyevent " + " ".join(["67"] * 90))
        self.sh("input text %s" % shlex.quote(value))
        return self.tap_text("Save target package(s)")

    def metrics(self):
        pid = self.pid()
        if not pid:
            return None
        def int_of(pattern, text):
            m = re.search(pattern, text)
            return int(m.group(1)) if m else None
        mem, _, _ = self.sh("dumpsys meminfo %s" % pid)
        io, _, _ = self.sh("cat /proc/%s/io" % pid)
        thr, _, _ = self.sh("ls /proc/%s/task | wc -l" % pid)
        fds, _, _ = self.sh("ls /proc/%s/fd | wc -l" % pid)
        cpu, _, _ = self.sh("dumpsys cpuinfo | grep %s" % pid)
        m = {
            "time": ts(), "pid": pid,
            "pss_kb": int_of(r"TOTAL PSS:\s*(\d+)", mem),
            "threads": int_of(r"(\d+)", thr),
            "fds": int_of(r"(\d+)", fds),
            "write_bytes": int_of(r"write_bytes:\s*(\d+)", io),
            "cpu": (re.search(r"([\d.]+)%", cpu).group(1) if re.search(r"([\d.]+)%", cpu) else None),
        }
        self.metric_rows.append(m)
        print("[%s] METRIC pss=%sKB thr=%s fd=%s cpu=%s%% wr=%s" %
              (ts(), m["pss_kb"], m["threads"], m["fds"], m["cpu"], m["write_bytes"]))
        return m

    def crashes(self):
        txt = self.log()
        return [l for l in txt.splitlines() if
                ("FATAL EXCEPTION" in l or "ANR in" in l or
                 "ActivityManager: Crash" in l or "Watchdog" in l)]

    def restore(self):
        self.open_config()
        self.set_idle(False)
        self.set_timeout(self.timeout_before)
        if self.changed_targets:
            self.set_pref_targets(self.target)
        self.home()


def preflight(d):
    o, _, _ = d.sh("dumpsys package %s" % APP)
    granted = "WRITE_SECURE_SETTINGS" in o and "granted=true" in o
    a11y = A11Y.split("/")[0] in d.get("enabled_accessibility_services")
    pref = d.prefs()
    enabled = "name=\"enabled\" value=\"true\"" in pref
    d.record("TC01", "WRITE_SECURE_SETTINGS", "granted", granted, granted)
    d.record("TC01", "Accessibility service", "enabled", a11y, a11y)
    d.record("TC01", "Monitoring switch", "enabled", enabled, enabled)
    d.record("TC01", "Target package", d.target,
             d.target in pref, d.target in pref)
    if not (granted and a11y and enabled):
        print("PREFLIGHT BLOCKED: grant permissions / enable monitoring before running")
        return False
    d.home()
    ok = d.wait_state(NORMAL, 10)
    d.record("TC01", "Baseline state", NORMAL, d.state(), ok)
    d.open_config()
    checked = d.idle_checked()
    d.idle_enabled_before = bool(checked)
    mm = re.search(r'name="idle_timeout_sec" value="(\d+)"', d.prefs())
    d.timeout_before = int(mm.group(1)) if mm else 10
    d.home()
    return True


def basic_cycles(d, count, case="TC02"):
    lats = []
    for i in range(count):
        d.home()
        o1 = d.wait_state(NORMAL, 8)
        s1 = d.state()          # capture before the next action changes it
        ok2, ms = d.latency(d.launch, TARGET)
        s2 = d.state()
        lats.append(ms)
        d.record(case, "cycle%d EXIT" % (i + 1), NORMAL, s1, o1)
        d.record(case, "cycle%d ENTER" % (i + 1), TARGET, s2, ok2, ms)
    return lats


def fast_kill(d, case="TC03"):
    for delay in (0.1, 0.5, 1.2):
        d.clear_log()
        d.launch()
        time.sleep(delay)
        d.kill()
        ok = d.wait_state(NORMAL, 9)
        forced = "onTargetGone" in d.log()
        d.record(case, "kill@%.1fs" % delay, NORMAL, d.state(), ok,
                 note="onTargetGone=%s" % forced)


def recents(d, case="TC04"):
    d.launch()
    ok1 = d.wait_state(TARGET, 8)
    d.sh("input keyevent 187")
    ok2 = d.wait_state(NORMAL, 8)
    d.record(case, "recents => stop", NORMAL, d.state(), ok1 and ok2)
    d.tap_text("Device Manager")
    ok3 = d.wait_state(TARGET, 8)
    d.record(case, "reselect => start", TARGET, d.state(), ok3)


def multi_target(d, case="TC05"):
    second = "com.android.settings"
    d.open_config()
    ok = d.set_pref_targets(d.target + "," + second)
    if not ok:
        d.skip(case, "set two targets", "UI automation unavailable")
        return
    d.changed_targets = True
    time.sleep(1)
    d.home()
    d.wait_state(NORMAL, 8)
    ok1, ms = d.latency(lambda: d.launch(second), TARGET)
    d.record(case, "second target ENTER", TARGET, d.state(), ok1, ms)
    d.home()
    ok2 = d.wait_state(NORMAL, 8)
    d.record(case, "second target EXIT", NORMAL, d.state(), ok2)


def idle_stop(d, case="TC06"):
    d.open_config()
    if not d.tap_text("Stop detection after"):
        d.skip(case, "enable checkbox", "UI automation unavailable")
        return
    if not d.set_timeout(12):
        d.skip(case, "timeout input", "UI automation unavailable")
        return
    d.clear_log()
    paused = False
    for _ in range(18):
        if "detection PAUSED" in d.log():
            paused = True
            break
        time.sleep(1)
    d.record(case, "12s idle => pause", "PAUSED log", paused, paused)
    d.sh("input swipe 540 1200 540 600 600")
    resumed = False
    for _ in range(8):
        if "detection RESUMED" in d.log():
            resumed = True
            break
        time.sleep(1)
    d.record(case, "swipe => resume", "RESUMED log", resumed, resumed)
    d.tap_text("Stop detection after")


def manual_skips(d):
    d.skip("TC07", "screen off/lock gate", "run manually: keyevent 26 twice + verify freeze")
    d.skip("TC08", "pin/fixed app gate", "requires device-owner lock task")
    d.skip("TC09", "split-screen focus", "known limitation: same package in both panes; A11y window id needed")


def report(d, path):
    crashes = d.crashes()
    first = d.metric_rows[0] if d.metric_rows else {}
    last = d.metric_rows[-1] if d.metric_rows else {}
    growth = None
    if first.get("pss_kb") and last.get("pss_kb"):
        growth = round(100.0 * (last["pss_kb"] - first["pss_kb"]) / first["pss_kb"], 1)
    lats = [r["latency_ms"] for r in d.results if r["latency_ms"] is not None]
    lats.sort()
    p95 = lats[int(len(lats) * 0.95)] if lats else None
    leak_ok = growth is None or growth < 20
    d.record("TC11", "PSS growth after soak", "<20%", "%s%%" % growth, leak_ok)
    d.record("TC12", "latency p95", "<4000ms", p95,
             p95 is None or p95 < 4000)
    d.record("TC12", "crash/ANR during run", "0", len(crashes), not crashes,
             note="; ".join(crashes[:3]))

    # Recompute AFTER the final assertions are appended.
    fails = [r for r in d.results if r["status"] == "FAIL"]
    skips = [r for r in d.results if r["status"] == "SKIP"]

    with open(os.path.join(path, "results.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=["time", "case", "step", "expected",
                                          "actual", "status", "latency_ms", "note"])
        w.writeheader()
        w.writerows(d.results)
    with open(os.path.join(path, "metrics.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=["time", "pid", "pss_kb", "threads",
                                          "fds", "write_bytes", "cpu"])
        w.writeheader()
        w.writerows(d.metric_rows)
    with open(os.path.join(path, "result.json"), "w", encoding="utf-8") as f:
        json.dump({"results": d.results, "metrics": d.metric_rows,
                   "crashes": crashes, "pss_growth_pct": growth,
                   "latency_p95_ms": p95}, f, ensure_ascii=False, indent=2)

    with open(os.path.join(path, "report.md"), "w", encoding="utf-8") as f:
        f.write("# AppTrigger 1-hour test report\n\n")
        f.write("Serial: %s | Target: %s | Finished: %s\n\n" %
                (d.s, d.target, ts()))
        f.write("Verdict: **%s** — %d PASS, %d FAIL, %d SKIP\n\n" %
                ("PASS" if not fails else "FAIL",
                 len([r for r in d.results if r["status"] == "PASS"]),
                 len(fails), len(skips)))
        f.write("PSS growth: %s%% | latency p95: %s ms | crash/ANR: %d\n\n" %
                (growth, p95, len(crashes)))
        f.write("| time | case | step | expected | actual | status |\n")
        f.write("|---|---|---|---|---|---|\n")
        for r in d.results:
            f.write("| %s | %s | %s | %s | %s | %s |\n" %
                    (r["time"], r["case"], r["step"], r["expected"],
                     r["actual"], r["status"]))
    return len(fails)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="LBTSUKJRTSM749C6")
    ap.add_argument("--target", default="com.mks.devmanager")
    ap.add_argument("--minutes", type=float, default=60)
    ap.add_argument("--outdir", default="test_1hour_out")
    ap.add_argument("--cycles", type=int, default=8)
    a = ap.parse_args()
    os.makedirs(a.outdir, exist_ok=True)
    d = DUT(a.serial, a.target, a.outdir)

    if not preflight(d):
        report(d, a.outdir)
        return 2

    t0 = time.time()
    d.metrics()
    basic_cycles(d, a.cycles)
    fast_kill(d)
    recents(d)
    multi_target(d)
    idle_stop(d)
    manual_skips(d)
    d.restore()
    d.metrics()

    # Soak: repeat short cycles until the final 3-minute buffer.
    next_metric = t0 + 10 * 60
    while time.time() - t0 < a.minutes * 60 - 180:
        basic_cycles(d, 3, "TC10")
        if time.time() >= next_metric:
            d.metrics()
            next_metric += 10 * 60
    d.restore()
    d.metrics()
    fails = report(d, a.outdir)
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
