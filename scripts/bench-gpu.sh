#!/bin/sh
# Benchmark one Sico engine setting on the phone and record what the GPU actually did.
# Usage: scripts/bench-gpu.sh <variant> [runs] [edge]     (variants: app/src/androidTest/.../SicoBenchmark.kt)
#
# Per run it records, in bench-out/<variant>-<time>/:
#   samples.csv  every 5 s: QVAC worker GPU memory (dumpsys gpu), worker RSS, CPU/GPU/skin °C, thermal status
#   gpu.pftrace  MediaTek GED GPU-load and frequency trace events (Perfetto), summarised by scripts/gpu_load.py
#   log.txt      the SicoBench/DandroidAgent log lines (timings, engine-reported device, verification)
# Needs: the debug app + test APK installed, the model pushed (scripts/push-model.sh),
# files/bench/screen.png in the app's storage, and `pip install perfetto` for the GPU-load summary.
set -e
export MSYS_NO_PATHCONV=1
variant=${1:?variant}; runs=${2:-4}; edge=${3:-640}
pkg=com.dandroid.debug
out="bench-out/$variant-$(date +%H%M%S)"; mkdir -p "$out"

temp() { adb shell dumpsys thermalservice | sed -n '/Current temperatures from HAL/,/Current cooling/p' \
  | grep -o "mValue=[0-9.]*, mType=[0-9]*, mName=$1" | head -1 | sed 's/mValue=\([0-9.]*\).*/\1/'; }
status() { adb shell dumpsys thermalservice | grep -m1 "Thermal Status" | grep -o '[0-9]*$'; }

# Start every variant from a comparable temperature, or throttling decides the result.
while :; do
  c=$(temp CPU); s=$(status)
  awk "BEGIN{exit !($c < 46 && $s <= 1)}" && break
  echo "cooling: CPU ${c}°C, thermal status $s"; sleep 20
done

adb logcat -G 16M >/dev/null 2>&1 || true
adb logcat -c
adb shell perfetto --background --txt -c - -o /data/misc/perfetto-traces/bench.pftrace > "$out/perfetto.pid" <<'EOF'
buffers { size_kb: 32768 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "ged/GPU_DVFS__Loading"
  ftrace_events: "ged/GPU_DVFS__Frequency"
  ftrace_events: "power/gpu_frequency"
} } }
duration_ms: 1800000
EOF

adb shell am instrument -e class com.dandroid.SicoBenchmark -e variant "$variant" -e runs "$runs" -e edge "$edge" \
  $pkg.test/androidx.test.runner.AndroidJUnitRunner

echo "t,worker_gpu_mb,worker_rss_mb,cpu_c,gpu_c,skin_c,thermal" > "$out/samples.csv"
t=0
while :; do
  sleep 5; t=$((t + 5))
  pid=$(adb shell pidof $pkg:qvac_worker | tr -d '\r')
  gpu=0; rss=0
  if [ -n "$pid" ]; then
    gpu=$(adb shell dumpsys gpu | grep "Proc $pid total" | awk '{print int($4/1048576)}')
    rss=$(adb shell "run-as $pkg cat /proc/$pid/status" 2>/dev/null | awk '/VmRSS/{print int($2/1024)}')
  fi
  echo "$t,${gpu:-0},${rss:-0},$(temp CPU),$(temp GPU),$(temp SKIN),$(status)" >> "$out/samples.csv"
  adb logcat -d -s SicoBench:I | grep -qE "RESULT|FAILED" && break
  [ $t -ge 1800 ] && { echo "timed out"; break; }
done

adb shell "kill -INT $(tr -d '\r' < "$out/perfetto.pid")" 2>/dev/null || true
sleep 3
adb pull /data/misc/perfetto-traces/bench.pftrace "$out/gpu.pftrace" >/dev/null
adb logcat -d -s SicoBench:I DandroidAgent:I DandroidAgent:W > "$out/log.txt"
grep -E "VERIFY|RESULT|FAILED|calibrate" "$out/log.txt" | cut -c 32- || true
echo "peak worker GPU memory: $(cut -d, -f2 "$out/samples.csv" | sort -n | tail -1) MB," \
  "peak CPU $(cut -d, -f4 "$out/samples.csv" | sort -n | tail -1)°C, peak thermal status $(cut -d, -f7 "$out/samples.csv" | sort -n | tail -1)"
python "$(dirname "$0")/gpu_load.py" "$out/gpu.pftrace" || echo "(GPU load summary needs: pip install perfetto)"
echo "saved $out"
