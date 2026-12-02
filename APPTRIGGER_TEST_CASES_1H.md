# AppTrigger 1-hour test suite (zero-token)

All checks are local `adb` + Python standard library. No LLM, no network, no AI
tokens. Run unattended; `results.csv`, `metrics.csv`, `result.json`, `report.md`
are written to `--outdir`. Exit code: `0` = no FAIL, `1` = FAIL, `2` = preflight blocked.

```bash
python test_aptrigger_1hour.py --serial LBTSUKJRTSM749C6 --minutes 60
# quick smoke (2 min):
python test_aptrigger_1hour.py --minutes 2 --outdir smoke
```

Preconditions: target app launchable, `WRITE_SECURE_SETTINGS` granted, accessibility
service enabled, monitoring switch ON. The script restores settings, target list,
idle-stop option and leaves the DUT on the launcher at the end.

## Test cases

| ID | Area | Steps | Pass criteria | Automated |
|---|---|---|---|---|
| TC01 | Preflight | Check secure permission, a11y service, monitoring pref, target list, baseline state | All granted/enabled; baseline `night=2 invert=0` | Yes |
| TC02 | Function | 8× HOME → wait EXIT → launch target → wait ENTER | Each EXIT `2/0`, each ENTER `1/1`; log latency | Yes |
| TC03 | Function regression (v16) | Launch target then `am force-stop` at 0.1 / 0.5 / 1.2 s | Within 9 s state returns `2/0`; `onTargetGone` seen on fast kill | Yes |
| TC04 | Function semantics (MacroDroid rule) | Launch target → Recents → reselect target card | Recents = EXIT `2/0`; card reselect = ENTER `1/1` (no re-ENTER race) | Yes |
| TC05 | Multi-target | Temporarily set `target,com.android.settings`, launch Settings, HOME, restore list | Settings ENTER `1/1`, EXIT `2/0`; target list restored | Yes |
| TC06 | Opt-in idle stop | Enable checkbox, set timeout 12 s, wait, swipe, disable | `detection PAUSED` after 12 s; `detection RESUMED` on swipe; option restored OFF/10 s | Yes |
| TC07 | Screen gate | Screen off → wait → screen on → unlock | State frozen while off/locked; re-checked after unlock | Manual (avoid automating power/keyguard on shared DUT) |
| TC08 | Pin/fixed-app gate | Lock task pin target, verify freeze, unpin | No detection writes while pinned; immediate resume on unpin | Manual (needs device-owner lock task) |
| TC09 | Split-screen focus | Two DM panes, tap each pane | Known limitation: same package in both panes → no ENTER/EXIT; needs active-window id/taskId upgrade | Manual / informational |
| TC10 | Stability soak | Repeat 3-cycle batches until 3 min before end | No FAIL accumulation, service/a11y alive, no crash/ANR | Yes |
| TC11 | Resource / leak | Sample PSS, threads, FD count, `write_bytes`, CPU at start, every 10 min, end | PSS growth <20%; FD <100; threads stable; steady-state writes near zero | Yes (PSS asserted; others logged) |
| TC12 | Performance | Latency distribution from all timed transitions; crash/ANR scan | p95 <4000 ms (1.5 s poll + event + scheduling jitter); 0 crash/ANR | Yes |

## Schedule (60 min)

| Time | Activity |
|---|---|
| 00–05 | TC01 preflight + initial metrics |
| 05–15 | TC02–TC06 functional matrix + TC07–TC09 marked SKIP with manual notes |
| 15–57 | TC10 soak, metrics every 10 min |
| 57–60 | Restore, final metrics, TC11/TC12 assertions, report + exit code |

## Notes

- `--minutes N` scales the soak only; functional cases always run once.
- The script never uses `am start --windowingMode` on Device Manager (that
  previously corrupted the split-screen root task). It uses `monkey -p` for
  generic launches.
- Screen/pin/split cases are emitted as SKIP on purpose: automating power
  key or lock-task on a shared DUT is unsafe. Run those by hand with the
  criteria above and append results to `report.md`.
- Resource thresholds are deliberately loose (PSS <20% growth) to avoid false
  positives from ROM background activity; absolute numbers are in `metrics.csv`
  for trend inspection.
