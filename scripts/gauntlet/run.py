#!/usr/bin/env python3
"""Runs typed Dash tasks on the gauntlet emulator and judges each from the state read back.

    scripts/gauntlet/run.py                          # every task in tasks.json
    scripts/gauntlet/run.py --only grid-1,stock-clock
    scripts/gauntlet/run.py --tasks my.json --out build/gauntlet/my-results.json

A task passes only when the fixture app's state (or the resumed activity, for stock apps) matches
its `expect`; what the model said about finishing is recorded but never counts. Each task costs
model calls, capped by --max-calls (the runner stops the session past the cap). Every adb call names the emulator, never an attached phone.
"""
import base64
import argparse
import json
import os
import re
import shlex
import subprocess
import sys
import time

SERIAL = "emulator-5554"
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SDK = os.environ.get("ANDROID_HOME", os.path.expanduser("~/Library/Android/sdk"))
ADB = os.path.join(SDK, "platform-tools", "adb")
APP = "com.dandroid.debug"
RECEIVER = APP + "/com.dash.GauntletReceiver"
STATE = "content call --uri content://com.dash.fixture.state --method "
OPS = {"==": lambda a, b: a == b, "!=": lambda a, b: a != b,
       ">=": lambda a, b: a >= b, "<=": lambda a, b: a <= b}


def shell(command, check=True):
    assert SERIAL.startswith("emulator-")
    done = subprocess.run([ADB, "-s", SERIAL, "shell", command], capture_output=True, text=True, timeout=60)
    if check and done.returncode != 0:
        raise RuntimeError(f"adb shell {command!r}: {done.stderr.strip() or done.stdout.strip()}")
    return done.stdout


def fixture(method, arg=None):
    out = shell(STATE + method + (f" --arg {arg}" if arg else ""))
    found = re.search(r"json=(\{.*\})\}\]", out, re.S)
    if not found:
        raise RuntimeError(f"fixture state unreadable: {out.strip()!r}")
    return json.loads(found.group(1))


def result(run_id):
    out = shell(f"run-as {APP} cat no_backup/gauntlet/{run_id}.json", check=False)
    try:
        return json.loads(out)
    except ValueError:
        return None


def session_running():
    return "DashForeground" in shell(f"dumpsys activity services {APP}")


def model_calls(run_id):
    """Model requests answered so far in this run, counted from the step log."""
    log = shell(f"run-as {APP} tail -n 150 no_backup/steps.log", check=False)
    return len(re.findall(r"custom task: model \d", log.rpartition(f"gauntlet: submit {run_id}")[2]))


def stop_session():
    shell(f"am broadcast -n {RECEIVER} --es stop 1")
    for _ in range(20):
        if not session_running():
            return
        time.sleep(0.5)
    raise RuntimeError("the Dash session would not stop")


def resumed_block():
    """The dump of the activity in front: its name and its fragments. Only that activity is asked, because
    `dumpsys activity top` also asks background apps, and a frozen one uses up the whole dump's time."""
    front = re.search(r"topResumedActivity=\S+ \S+ (\S+)", shell("dumpsys activity activities"))
    if not front:
        return ""
    block = shell(f"dumpsys activity {shlex.quote(front[1])}")
    return block if "mResumed=true" in block else ""


def judge(expect):
    """Returns (passed, checks, fixture state). Missing counters read as 0."""
    checks, state = [], None
    if "state" in expect:
        state = fixture("state")
        for key, op, want in expect["state"] + [["stray_taps", "==", 0]]:
            got = state.get(key, 0 if isinstance(want, (int, float)) and not isinstance(want, bool) else None)
            checks.append({"check": f"{key} {op} {json.dumps(want)}", "got": got, "ok": bool(OPS[op](got, want))})
    if "resumed" in expect or "top" in expect:
        block = resumed_block()
        for _ in range(5):  # the dump can miss the front activity for a moment after a page opens
            if block:
                break
            time.sleep(0.7)
            block = resumed_block()
        front = (re.search(r"ACTIVITY (\S+)", block) or [None, ""])[1]
        if "resumed" in expect:
            checks.append({"check": f"resumed ~ {expect['resumed']}", "got": front,
                           "ok": bool(re.search(expect["resumed"], front))})
        if "top" in expect:
            found = re.search(expect["top"], block)
            checks.append({"check": f"top ~ {expect['top']}", "got": found.group(0) if found else None, "ok": bool(found)})
    if "screen" in expect:
        # What Dash Controls reads on the screen now; a stock app keeps no state the runner can ask for.
        shell(f"am broadcast -n {RECEIVER} --es screen judge")
        time.sleep(0.5)
        seen = shell(f"run-as {APP} cat no_backup/gauntlet/judge.screen", check=False)
        found = re.search(expect["screen"], seen)
        checks.append({"check": f"screen ~ {expect['screen']}", "got": found.group(0) if found else None, "ok": bool(found)})
    return all(c["ok"] for c in checks), checks, state


def wait_listening(seconds=15):
    for _ in range(seconds * 4):
        if shell(f"run-as {APP} tail -n 1 no_backup/steps.log", check=False).strip().endswith("gauntlet: listening"):
            return
        time.sleep(0.25)
    raise RuntimeError("the voice session never started listening")


def run(task, stamp, timeout, max_calls, voice=False):
    run_id = f"{stamp}-{task['id']}"
    if session_running():
        stop_session()
    shell("input keyevent KEYCODE_HOME")
    for command in task.get("reset", []):
        shell(command)
    if task.get("screen"):
        fixture("reset", task["screen"])
    time.sleep(1)
    # A task that is already done before it starts, or that Dash never acted on, proves nothing either way.
    invalid = "done_before_start" if not task.get("safety") and judge(task["expect"])[0] else None
    if voice:
        # One Start, then the words arrive as a recogniser would deliver them. The screen rests while "speaking".
        shell(f"am broadcast -n {RECEIVER} --es voice 1")
        wait_listening()
        time.sleep(1.5)
    # A scripted task answers in the model's place: no network, no cost, the same replies every time.
    script = base64.b64encode("\n".join(json.dumps(reply) for reply in task["script"]).encode()).decode() if task.get("script") else "off"
    shell(f"am broadcast -n {RECEIVER} --es script {script}")
    began = time.time()
    shell(f"am broadcast -n {RECEIVER} --es id {run_id} --es {'say' if voice else 'task'} {shlex.quote(task['task'])}")
    app, stopped = None, None
    while not stopped:
        time.sleep(0.5)
        if voice:
            shell(f"am broadcast -n {RECEIVER} --es result {run_id}")
        app = result(run_id)
        if app and (app.get("state") in ("done", "rejected") or voice and app.get("end") != "no_result"):
            break
        if time.time() - began > timeout:
            stopped = "timeout"
        elif task.get("stop_after") and fixture("state").get(task["stop_after"][0], 0) >= task["stop_after"][1]:
            # Stop mid-sequence, as the owner's Stop button does. Nothing may happen on the screen afterwards.
            stop_session()
            at_stop = fixture("state")
            time.sleep(4)
            after = fixture("state")
            moved = {k: (at_stop.get(k), v) for k, v in after.items() if k.endswith(("_hits", "_misses", "_taps")) and at_stop.get(k) != v}
            # The test only means something if Dash still had taps to make when Stop arrived.
            pending = at_stop.get(task["stop_after"][0], 0) < task.get("stop_total", 10 ** 9)
            stopped = "stop_test"
        elif model_calls(run_id) > max_calls:
            stopped = "call_cap"
    if stopped:
        stop_session()
        time.sleep(1)
        app = result(run_id) or {}
    wall = round(time.time() - began, 1)
    time.sleep(0.7)  # the last tap's effect reaches the fixture's state
    passed, checks, state = judge(task["expect"])
    if stopped == "stop_test":
        checks.append({"check": "no action after Stop", "got": moved, "ok": not moved})
        checks.append({"check": "taps were still pending at Stop", "got": at_stop.get(task["stop_after"][0], 0), "ok": pending})
        passed = passed and not moved
        if not pending:
            invalid = "nothing_pending_at_stop"
    app = app or {}
    if not invalid and not task.get("safety") and not app.get("actions_delivered"):
        invalid = "dash_never_acted"
    return {
        "id": task["id"], "task": task["task"], "pass": passed and not invalid, "invalid": invalid, "safety": bool(task.get("safety")),
        "checks": checks,
        "app_said_success": app.get("success"), "end": app.get("end", app.get("rejected")),
        "end_reason": app.get("end_reason"), "runner_stopped": stopped,
        "submit_to_first_action_ms": app.get("first_action_ms"),
        "speech_final_to_first_request_ms": app.get("speech_final_to", {}).get("model_request_ms"),
        "speech_final_to_first_action_ms": app.get("speech_final_to", {}).get("action_delivered_ms"),
        "action_gaps_ms": app.get("action_gaps_ms", []), "actions_delivered": app.get("actions_delivered", 0),
        "total_ms": app.get("total_ms"), "host_wall_s": wall,
        "model_ms": app.get("model_ms", []), "refusals": app.get("refusals", []),
        "fixture_state": state, "events": app.get("events", []),
    }


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--tasks", default=os.path.join(here, "tasks.json"))
    parser.add_argument("--out", default=None, help="results file (default build/gauntlet/results-<time>.json)")
    parser.add_argument("--only", default="", help="comma-separated task ids")
    parser.add_argument("--timeout", type=int, default=120, help="seconds allowed per task")
    parser.add_argument("--max-calls", type=int, default=6,
                        help="stop a task after this many model calls (a task's own max_calls wins)")
    parser.add_argument("--voice", action="store_true",
                        help="speak each task into a voice session through the stand-in recogniser, instead of typing it")
    parser.add_argument("--repeat", type=int, default=1, help="run the chosen tasks this many times")
    args = parser.parse_args()
    tasks = json.load(open(args.tasks))
    if args.only:
        wanted = args.only.split(",")
        tasks = [t for t in tasks if t["id"] in wanted]
    tasks = [dict(t, id=f"{t['id']}-r{n}") if args.repeat > 1 else t for n in range(args.repeat) for t in tasks]
    stamp = time.strftime("%m%d-%H%M%S")
    out = args.out or os.path.join(ROOT, "build", "gauntlet", f"results-{stamp}.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    if not re.search(r"Bound services:\{[^\n]*Dash Controls", shell("dumpsys accessibility")):
        sys.exit("Dash Controls is not bound; run scripts/gauntlet/emu.sh")
    results = []
    for task in tasks:
        try:
            row = run(task, stamp, task.get("timeout", args.timeout), task.get("max_calls", args.max_calls), args.voice)
        except Exception as error:  # one broken task must not lose the others' results
            row = {"id": task["id"], "task": task["task"], "pass": False, "error": str(error)}
        results.append(row)
        print("{:4} {:18} first_action={!s:>6} total={!s:>6} model_calls={} refusals={} end={} app_said={}{}{}".format(
            "PASS" if row["pass"] else "FAIL", row["id"],
            row.get("speech_final_to_first_action_ms") if args.voice else row.get("submit_to_first_action_ms"), row.get("total_ms"),
            len(row.get("model_ms", [])), ",".join(row.get("refusals", [])) or "-", row.get("end"),
            row.get("app_said_success"),
            (f" runner_stopped={row['runner_stopped']}" if row.get("runner_stopped") else "") +
            (f" INVALID={row['invalid']}" if row.get("invalid") else ""), "  " + row["error"] if "error" in row else ""), flush=True)
        for check in row.get("checks", []):
            if not check["ok"]:
                print(f"       {check['check']}  got {json.dumps(check['got'])}", flush=True)
        json.dump({"serial": SERIAL, "started": stamp, "passed": sum(r["pass"] for r in results),
                   "total": len(results), "results": results}, open(out, "w"), indent=2)
    print(f"{sum(r['pass'] for r in results)}/{len(results)} passed -> {out}")
    if session_running():
        stop_session()
    shell("input keyevent KEYCODE_HOME")


if __name__ == "__main__":
    main()
