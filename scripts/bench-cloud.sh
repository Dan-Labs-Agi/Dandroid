#!/usr/bin/env bash
# Runs the fixed task set against a real Dandroid install on a device or emulator.
#
#   bash scripts/bench-cloud.sh <run-id> [package]
#
# Every task is started through the agent service with its own run id, and the phone writes one
# JSONL file under filesDir/bench/<run-id>.jsonl. Nothing here scores anything: pass or fail is
# decided from the tree the phone recorded, by scripts/bench-summary.py.
#
# The app must already be installed, signed in, with Dandroid Controls enabled in Accessibility,
# and the cloud brain base URL saved in More options. The service refuses to run without it.
set -u
RUN="${1:?run id, e.g. deepseek-20261224-1}"
PKG="${2:-com.dandroid.debug}"
SERVICE="$PKG/com.dandroid.agent.AgentForeground"
TASKS="$(dirname "$0")/../bench/tasks.json"
DAY="$(date +%-d)"
PER_TASK_TIMEOUT="${PER_TASK_TIMEOUT:-180}"

adb wait-for-device
adb shell am force-stop "$PKG" >/dev/null 2>&1
mkdir -p bench-out
# One clean file per run; the app never truncates it, because every task restarts the service.
adb shell "run-as $PKG rm -f files/bench/$RUN.jsonl" >/dev/null 2>&1

count=$(python3 -c "import json;print(len(json.load(open('$TASKS'))['tasks']))")
echo "run=$RUN package=$PKG tasks=$count"
for i in $(seq 0 $((count - 1))); do
  read -r ID TASK EXPECT <<<"$(python3 - "$TASKS" "$i" "$DAY" <<'PY'
import json,sys
doc=json.load(open(sys.argv[1]))["tasks"][int(sys.argv[2])]
task=doc["task"].replace("{{DAY}}", sys.argv[3])
expect="|".join(doc.get("expect_all",[])).replace("{{DAY}}", sys.argv[3])
print(doc["id"], task.replace(" ", "\u00a0"), expect)
PY
)"
  task_text="${TASK//$'\u00a0'/ }"
  echo "--- [$((i + 1))/$count] $ID: $task_text"
  adb shell am start-foreground-service -n "$SERVICE" \
    --es task "$task_text" --es run "$RUN" >/dev/null
  # Wait for this task's closing line, or give up on it.
  deadline=$(( $(date +%s) + PER_TASK_TIMEOUT ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    done_line=$(adb shell "run-as $PKG grep -c '\"kind\":\"task\"' files/bench/$RUN.jsonl 2>/dev/null" | tr -d '\r')
    if [ "${done_line:-0}" -ge "$((i + 1))" ] 2>/dev/null; then break; fi
    sleep 3
  done
  if [ "${done_line:-0}" -lt "$((i + 1))" ] 2>/dev/null; then
    echo "    no completion line within ${PER_TASK_TIMEOUT}s; recording as timeout"
    # The service checks the intent action, not an extra.
    adb shell am start-foreground-service -n "$SERVICE" -a stop >/dev/null 2>&1
    adb shell am force-stop "$PKG" >/dev/null 2>&1
  fi
done

adb exec-out "run-as $PKG cat files/bench/$RUN.jsonl" > "bench-out/$RUN.jsonl"
echo "wrote bench-out/$RUN.jsonl"
python3 "$(dirname "$0")/bench-summary.py" "bench-out/$RUN.jsonl"
