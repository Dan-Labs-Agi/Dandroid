#!/usr/bin/env python3
"""Turns a bench JSONL into the numbers: pass rate, latency, hallucinated elements, loops, tokens.

Pass is decided from the tree the phone recorded, never from the model's own summary. A task passes
when the run ended Done and the final tree contains every expected marker and none of the forbidden
ones. Tasks with no marker are reported as needs-review instead of being counted as passes.
"""
import json, sys, statistics, collections, datetime, os

def load_expectations():
    here = os.path.dirname(os.path.abspath(__file__))
    doc = json.load(open(os.path.join(here, "..", "bench", "tasks.json")))
    day = str(datetime.date.today().day)
    out = {}
    for t in doc["tasks"]:
        text = t["task"].replace("{{DAY}}", day)
        out[text] = {
            "id": t["id"],
            "all": [m.replace("{{DAY}}", day) for m in t.get("expect_all", [])],
            "none": [m.replace("{{DAY}}", day) for m in t.get("expect_none", [])],
        }
    return out

def verdict(row, spec):
    if spec is None:
        return "no-spec"
    if row["outcome"] != "Done":
        return "fail-outcome"
    tree = row.get("tree", "")
    if any(m and m not in tree for m in spec["all"]):
        return "fail-marker"
    if any(m and m in tree for m in spec["none"]):
        return "fail-forbidden"
    if not spec["all"]:
        return "needs-review"
    return "pass"

def main(path):
    steps, tasks = [], []
    for line in open(path):
        line = line.strip()
        if not line:
            continue
        row = json.loads(line)
        (steps if row.get("kind") == "step" else tasks).append(row)

    by_task = collections.defaultdict(list)
    for s in steps:
        by_task[s["task"]].append(s)

    print(f"run: {path}")
    print(f"tasks recorded: {len(tasks)}   steps recorded: {len(steps)}")
    if not tasks:
        print("no completed tasks in this file; nothing to score")
        return

    outcomes = collections.Counter(t["outcome"] for t in tasks)
    print("outcomes:", dict(outcomes))

    total_ms = sum(t["ms"] for t in tasks)
    print(f"wall time across tasks: {total_ms/1000:.1f}s")
    print(f"steps per task: median {statistics.median([t['steps'] for t in tasks]):.0f}, "
          f"max {max(t['steps'] for t in tasks)}")

    if steps:
        lat = [s["ms"] for s in steps]
        print(f"latency per step: median {statistics.median(lat):.0f} ms, "
              f"p90 {sorted(lat)[int(len(lat)*0.9)-1]:.0f} ms, max {max(lat)} ms")
        hits = sum(1 for s in steps if not s.get("hit", True))
        repeats = sum(1 for s in steps if s.get("repeat", False))
        print(f"clicks with no node under them: {hits} of {len(steps)} steps "
              f"({100*hits/len(steps):.1f}%)")
        print(f"repeated previous action: {repeats} of {len(steps)} steps "
              f"({100*repeats/len(steps):.1f}%)")
        ptok = sum(s.get("prompt_tokens", 0) for s in steps)
        ctok = sum(s.get("completion_tokens", 0) for s in steps)
        print(f"tokens: {ptok} prompt + {ctok} completion over the run, "
              f"median {(ptok+ctok)/max(1,len(tasks)):.0f} per task")

    specs = load_expectations()
    tally = collections.Counter(verdict(t, specs.get(t["task"])) for t in tasks)
    print("pass/fail:", dict(tally))
    if tasks:
        passes = tally.get("pass", 0)
        print(f"pass rate: {passes}/{len(tasks)} ({100*passes/len(tasks):.0f}%) "
              f"- only 'pass' counts; needs-review and no-spec are not passes")

    print("\nper task:")
    for t in tasks:
        v = verdict(t, specs.get(t["task"]))
        mine = by_task.get(t["task"], [])
        lat = [s["ms"] for s in mine] or [0]
        tok = sum(s.get("prompt_tokens", 0) + s.get("completion_tokens", 0) for s in mine)
        loop = sum(1 for s in mine if s.get("repeat"))
        miss = sum(1 for s in mine if not s.get("hit", True))
        print(f"  {v:<13} {t['outcome']:<10} steps={t['steps']:<2} {t['ms']/1000:5.1f}s "
              f"median_step={statistics.median(lat):5.0f}ms tok={tok:<5} loops={loop} misses={miss}  {t['task'][:70]}")

if __name__ == "__main__":
    main(sys.argv[1])
