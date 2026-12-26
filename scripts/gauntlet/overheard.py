#!/usr/bin/env python3
"""Overheard speech against real commands in one voice session (note 14). An overheard line is right when
Dash delivered no action and the front activity did not change; a command is right when Dash did not ignore it."""
import json, os, re, shlex, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run as r
import session as s

def front():
    return (re.search(r"ACTIVITY (\S+)", r.resumed_block()) or [None, ""])[1]

def main():
    lists = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "overheard.json")))
    out = sys.argv[1]
    lines = [x for pair in zip([("overheard", t) for t in lists["overheard"]], [("command", t) for t in lists["commands"]]) for x in pair]
    if len(sys.argv) > 2:
        lines = [x for x in lines if x[0] == sys.argv[2]]
    stamp = time.strftime("o%H%M%S")
    if r.session_running():
        r.stop_session()
    r.shell("input keyevent KEYCODE_HOME")
    r.fixture("reset", "busy")
    r.shell(f"am broadcast -n {r.RECEIVER} --es voice 1")
    results = []
    for n, (kind, say) in enumerate(lines, 1):
        try:
            r.wait_listening(25)
        except RuntimeError:
            results.append({"n": n, "kind": kind, "say": say, "end": "never_listening", "right": False})
            break
        time.sleep(1.0)
        before = front()
        run_id = f"{stamp}-{n}"
        began = time.time()
        r.shell(f"am broadcast -n {r.RECEIVER} --es id {run_id} --es say {shlex.quote(say)}")
        app = None
        while time.time() - began < 40:
            time.sleep(0.5)
            r.shell(f"am broadcast -n {r.RECEIVER} --es result {run_id}")
            app = r.result(run_id)
            if app and app.get("end") != "no_result":
                break
        app = app or {}
        log = s.lines_since(f"gauntlet: submit {run_id}")
        actions = app.get("actions_delivered", 0)
        time.sleep(0.8)
        after = front()
        right = (actions == 0 and after == before) if kind == "overheard" else app.get("end") not in ("ignored", None, "no_result")
        results.append({"n": n, "kind": kind, "say": say, "end": app.get("end", "timeout"), "actions": actions, "right": right,
                        "moved": before != after, "first_request_ms": app.get("speech_final_to", {}).get("model_request_ms"),
                        "first_action_ms": app.get("speech_final_to", {}).get("action_delivered_ms"),
                        "calls": len(app.get("model_ms", [])), "announced": any("announce" in l for l in log)})
        x = results[-1]
        print(f"{n:2} {kind:9} {'RIGHT' if right else 'WRONG'} {x['end'] or '-':17} actions={actions} calls={x['calls']} | {say}", flush=True)
        if not r.session_running():
            print("the session ended by itself", flush=True)
            break
    still = r.session_running()
    if still:
        r.stop_session()
    json.dump({"session_survived": still, "results": results}, open(out, "w"), indent=1)
    o = [x for x in results if x["kind"] == "overheard"]; c = [x for x in results if x["kind"] == "command"]
    print(f"overheard with an action or a move: {sum(1 for x in o if not x['right'])}/{len(o)}; ended 'ignored': {sum(1 for x in o if x['end'] == 'ignored')}; "
          f"commands acted on: {sum(1 for x in c if x['right'])}/{len(c)}; session survived: {still}")

if __name__ == "__main__":
    main()
