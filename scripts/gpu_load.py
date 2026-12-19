"""Summarise GPU load from a Perfetto trace of MediaTek GED events (scripts/bench-gpu.sh).

ged/GPU_DVFS__Loading is the GPU busy percentage the DVFS governor itself uses; ged/GPU_DVFS__Frequency
and power/gpu_frequency give the clock. Field names differ between kernels, so they are discovered.
Usage: python scripts/gpu_load.py trace.pftrace
"""
import sys
from perfetto.trace_processor import TraceProcessor


def series(tp, event, want):
    rows = tp.query(f"""
        select e.ts as ts, a.key as key, coalesce(a.int_value, a.real_value) as v
        from ftrace_event e join args a using (arg_set_id)
        where e.name = '{event}' and coalesce(a.int_value, a.real_value) is not null
        order by e.ts""").as_pandas_dataframe()
    if rows.empty:
        return None, None
    keys = sorted(set(rows.key))
    pick = next((k for k in keys if any(w in k.lower() for w in want)), keys[0])
    return pick, rows[rows.key == pick].reset_index(drop=True)


def main(path):
    tp = TraceProcessor(trace=path)
    names = tp.query("select name, count(*) as n from ftrace_event group by name").as_pandas_dataframe()
    print("events:", ", ".join(f"{r.name}={r.n}" for r in names.itertuples()) or "none")
    key, load = series(tp, "GPU_DVFS__Loading", ["loading", "load", "util"])
    if load is None:
        print("no GPU load events captured")
    else:
        busy = load.v.clip(0, 100)
        active = busy[busy > 0]
        print(f"GPU load ({key}): mean {busy.mean():.0f}%, p50 {busy.median():.0f}%, p95 {busy.quantile(.95):.0f}%, "
              f"max {busy.max():.0f}%; mean while active {active.mean() if len(active) else 0:.0f}%; samples {len(busy)}")
    for event in ("GPU_DVFS__Frequency", "gpu_frequency"):
        key, freq = series(tp, event, ["freq", "state"])
        if freq is not None:
            print(f"GPU clock ({event}.{key}): median {freq.v.median():.0f}, max {freq.v.max():.0f}")
            break


if __name__ == "__main__":
    main(sys.argv[1])
