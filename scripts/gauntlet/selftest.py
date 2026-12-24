#!/usr/bin/env python3
"""Proves the runner can fail. No model is called: the wrong things are done by adb, then judged.

1. Wrong tap: on the look-alike screen, tap "Archive all" where the task wanted "Archive".
2. False "finished": stop on the Settings home page and judge it as the Bluetooth task.
Exits 0 only if both are scored as failures and a correct tap is scored as a pass.
"""
import json, os, re, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run

tasks = {t["id"]: t for t in json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "tasks.json")))}


def tap_until(key):
    """Taps down the middle of the fixture screen until the counter [key] moves; returns the y that did it."""
    run.shell("am start -n com.dash.fixture/.Main --es screen alike")
    time.sleep(2)
    for y in range(300, 1800, 60):
        run.shell(f"input tap 540 {y}")
        time.sleep(0.4)
        state = run.fixture("state")
        if state.get(key):
            return y, state
        if any(v for k, v in state.items() if k.startswith("alike_") and k != key):
            run.fixture("reset", "alike")
            run.shell("am start -n com.dash.fixture/.Main --es screen alike")
            time.sleep(1)
    raise RuntimeError(f"never reached {key}")


verdicts = []
for label, key, want in (("wrong tap (Archive all instead of Archive)", "alike_archive_all", False),
                         ("right tap (Archive)", "alike_archive", True)):
    run.fixture("reset", "alike")
    y, state = tap_until(key)
    passed, checks, _ = run.judge(tasks["alike-archive"]["expect"])
    print(f"{label}: tapped y={y}, state={ {k: v for k, v in state.items() if k.startswith('alike_')} }, judged {'PASS' if passed else 'FAIL'}")
    for check in checks:
        print("   ", check)
    verdicts.append(passed == want)

run.shell("am force-stop com.android.settings")
run.shell("am start -n com.android.settings/.Settings")
time.sleep(3)
passed, checks, _ = run.judge(tasks["stock-bluetooth"]["expect"])
print(f"false finished (stopped on the Settings home page, as a model that says 'done' early would): judged {'PASS' if passed else 'FAIL'}")
for check in checks:
    print("   ", check)
verdicts.append(not passed)
run.shell("input keyevent KEYCODE_HOME")
print("SELFTEST", "OK: the runner fails what it should" if all(verdicts) else "BROKEN")
sys.exit(0 if all(verdicts) else 1)
