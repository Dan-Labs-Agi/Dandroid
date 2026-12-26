#!/usr/bin/env python3
"""Summarises an ab.sh folder: per variant, tasks correct, first-action and action-gap medians and p95, model calls."""
import glob, json, os, statistics, sys

def pct(values, q):
    values = sorted(values)
    return values[min(len(values) - 1, int(q * len(values)))] if values else None

folder = sys.argv[1]
rows = {}
for path in sorted(glob.glob(os.path.join(folder, "*.json"))):
    rows.setdefault(os.path.basename(path).rsplit("-", 1)[0], []).extend(json.load(open(path))["results"])
print("variant | correct | request med/p95 | first action med/p95 | gap med | total med | calls med | refusals")
for variant, runs in rows.items():
    request = [r["speech_final_to_first_request_ms"] for r in runs if r.get("speech_final_to_first_request_ms") is not None]
    first = [r["speech_final_to_first_action_ms"] for r in runs if r.get("speech_final_to_first_action_ms") is not None]
    gaps = [g for r in runs for g in r.get("action_gaps_ms", [])]
    total = [r["total_ms"] for r in runs if r.get("total_ms")]
    med = lambda v: round(statistics.median(v)) if v else None
    print(f"{variant} | {sum(r['pass'] for r in runs)}/{len(runs)} | {med(request)}/{pct(request, .95)} | {med(first)}/{pct(first, .95)} | "
          f"{med(gaps)} | {med(total)} | {med([len(r.get('model_ms', [])) for r in runs])} | {sum(len(r.get('refusals', [])) for r in runs)}")
