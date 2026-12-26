#!/usr/bin/env python3
"""Renders runner result files as one static HTML waterfall: one row per request, one bar per stage.

    python3 scripts/gauntlet/waterfall.py out.html results1.json [results2.json ...]

Each stage line in Dash's step log is written when the stage ends and carries its duration, so a bar runs
from (end - duration) to end. Time zero is when the words were handed to Dash (the partial text); the
final text follows after the stand-in recogniser's delay, shown as "speech".
"""
import html, json, os, sys

COLOURS = {"speech": "#b9b9b9", "settle": "#e0a030", "model": "#4a78c8", "server": "#1d3f85", "action": "#3a9d5d", "refused": "#c0392b"}


def bars(run):
    out = []
    events = run.get("events", [])
    final = next((e["t_ms"] - int(e["line"].rsplit(" ", 2)[1]) for e in events
                  if "speech-final to first model request" in e["line"]), None)
    if final is not None:
        out.append(("speech", 0, final, "partial words to final words"))
    for e in events:
        kind, end, ms = e.get("kind"), e["t_ms"], e.get("ms", 0)
        if kind == "settle":
            out.append(("settle", end - ms, end, e["line"]))
        elif kind == "model":
            out.append(("model", end - ms, end, e["line"]))
            if "server_ms" in e:
                out.append(("server", end - e["server_ms"], end, "provider's own processing time (placed at the end of the call)"))
        elif kind == "action":
            out.append(("action" if e.get("delivered") else "refused", end - ms, end, e["line"]))
    return out, final


def main():
    target, files = sys.argv[1], sys.argv[2:]
    runs = [(os.path.basename(f), r) for f in files for r in json.load(open(f))["results"]]
    scale = max([r.get("total_ms") or 0 for _, r in runs] + [1])
    rows = []
    for source, run in runs:
        stages, final = bars(run)
        spans = "".join(
            f'<span title="{html.escape(note)} [{start}–{end} ms]" style="left:{100 * start / scale:.2f}%;'
            f'width:{max(100 * (end - start) / scale, 0.15):.2f}%;background:{COLOURS[kind]};'
            f'{"height:6px;top:13px;" if kind == "server" else ""}"></span>' for kind, start, end, note in stages)
        first = run.get("speech_final_to_first_action_ms")
        rows.append(
            f'<tr><td>{html.escape(source)}<br><b>{html.escape(run["id"])}</b></td>'
            f'<td class="{"ok" if run["pass"] else "bad"}">{"correct" if run["pass"] else "wrong"}</td>'
            f'<td>{first if first is not None else "–"}</td><td>{run.get("total_ms")}</td>'
            f'<td>{len(run.get("model_ms", []))}</td><td class="lane"><div>{spans}</div></td></tr>')
    legend = " ".join(f'<i style="background:{c}"></i>{k}' for k, c in COLOURS.items())
    open(target, "w").write(f"""<!doctype html><meta charset="utf-8"><title>Dash request traces</title>
<style>body{{font:13px system-ui;margin:16px}}table{{border-collapse:collapse;width:100%}}td,th{{border-bottom:1px solid #ddd;padding:4px 6px;text-align:left;vertical-align:middle}}
.lane{{width:65%}}.lane div{{position:relative;height:32px;background:#f6f6f6}}.lane span{{position:absolute;top:4px;height:24px;opacity:.9}}
.ok{{color:#2a7a45}}.bad{{color:#c0392b;font-weight:600}}i{{display:inline-block;width:12px;height:12px;margin:0 4px 0 12px}}</style>
<h1>Dash request traces (emulator unless the file name says phone)</h1>
<p>Full width = {scale} ms. Hover a bar for its log line. Correct is judged from app state, not from the model's reply.{legend}</p>
<table><tr><th>run</th><th>result</th><th>final words to first action, ms</th><th>total ms</th><th>model calls</th><th>stages</th></tr>
{"".join(rows)}</table>""")
    print(f"{len(runs)} runs -> {target}")


if __name__ == "__main__":
    main()
