#!/usr/bin/env python3
"""One continuous voice session: Start once, then one phrase after another, as the owner uses Dash.

Each phrase's ending is tagged with what Dash logged for it (completed, did not complete, stopped safely
and the stop reason). Phrases come from a JSON list of {"say": ..., optional "screen": fixture screen to
show first, optional "open": fixture screen to put in front}. Emulator only, like run.py.
"""
import argparse, json, os, re, shlex, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run as r


def lines_since(marker):
    log = r.shell(f"run-as {r.APP} tail -n 120 no_backup/steps.log", check=False)
    return [line.split("\t")[-1].strip() for line in log.rpartition(marker)[2].splitlines() if line.strip()]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("phrases")
    parser.add_argument("--out", required=True)
    parser.add_argument("--timeout", type=int, default=45)
    args = parser.parse_args()
    phrases = json.load(open(args.phrases))
    stamp = time.strftime("s%H%M%S")
    if r.session_running():
        r.stop_session()
    for package in ("com.android.settings", "com.google.android.settings.intelligence", "com.google.android.deskclock", "com.google.android.contacts", "com.dash.fixture"):
        r.shell(f"am force-stop {package}")
    r.shell("input keyevent KEYCODE_HOME")
    r.shell(f"am broadcast -n {r.RECEIVER} --es voice 1")
    results = []
    for n, phrase in enumerate(phrases, 1):
        if phrase.get("screen"):
            r.fixture("reset", phrase["screen"])
        try:
            r.wait_listening(20)
        except RuntimeError:
            results.append({"n": n, "say": phrase["say"], "end": "never_listening"})
            break
        time.sleep(1.2)
        run_id = f"{stamp}-{n}"
        began = time.time()
        r.shell(f"am broadcast -n {r.RECEIVER} --es id {run_id} --es say {shlex.quote(phrase['say'])}")
        app = None
        while time.time() - began < args.timeout:
            time.sleep(0.5)
            r.shell(f"am broadcast -n {r.RECEIVER} --es result {run_id}")
            app = r.result(run_id)
            if app and app.get("end") != "no_result":
                break
        log = lines_since(f"gauntlet: submit {run_id}")
        app = app or {}
        # Right or wrong is read from the phone's state, never from Dash or the model saying it finished.
        time.sleep(1.0)
        expect = dict(phrase.get("expect", {}))
        not_top = expect.pop("not_top", None)
        correct, checks, _ = r.judge(expect)
        if not_top:
            found = re.search(not_top, r.resumed_block())
            checks.append({"check": f"top !~ {not_top}", "got": found.group(0) if found else None, "ok": not found})
            correct = correct and not found
        results.append({
            "n": n, "say": phrase["say"], "correct": bool(correct), "checks": checks,
            "end": app.get("end", "timeout"), "success": app.get("success"),
            "stop_reason": next((l.partition("stop reason: ")[2] for l in log if "stop reason: " in l), None),
            "actions": app.get("actions_delivered", 0), "refusals": app.get("refusals", []),
            "first_action_ms": app.get("speech_final_to", {}).get("action_delivered_ms"),
            "first_request_ms": app.get("speech_final_to", {}).get("model_request_ms"),
            "model_ms": app.get("model_ms", []),
            "tokens": [[int(a), int(b)] for a, b in re.findall(r"(\d+) tokens in, (\d+) tokens out", "\n".join(log))],
            "log": log,
        })
        last = results[-1]
        print(f"{n:2} {'RIGHT' if last['correct'] else 'WRONG'} {last['end'] or '-':18} actions={last['actions']} first={last['first_action_ms']} "
              f"calls={len(last['model_ms'])} tokens={last['tokens']} reason={last['stop_reason']} | {phrase['say']}", flush=True)
        if not r.session_running():
            print("the session ended by itself", flush=True)
            break
    still = r.session_running()
    if still:
        r.stop_session()
    json.dump({"session_survived": still, "results": results}, open(args.out, "w"), indent=1)
    right = sum(1 for x in results if x["correct"])
    said = sum(1 for x in results if x["end"] == "completed")
    print(f"right by state {right}/{len(phrases)}; Dash said completed {said}; "
          f"said completed but wrong {sum(1 for x in results if x['end'] == 'completed' and not x['correct'])}; session survived: {still}")


if __name__ == "__main__":
    main()
