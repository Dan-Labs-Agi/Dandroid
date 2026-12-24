# DeepSeek-only benchmark run book

Purpose: measure Dandroid with the free DeepSeek lane as its only brain, on a real device, and report
pass rate, latency, hallucinated elements, loops and token cost per task. Branch `cloud-brain-test`.

## 0. Machine check, first, before anything else

```sh
uname -m          # arm64 or x86_64 decides whether an emulator can run this app at all
java -version     # needs 21
ls "$HOME/Library/Android/sdk" | head
```

The APK is arm64-v8a only (`app/build.gradle.kts`, `abiFilters`). On an arm64 host (Apple Silicon) the
arm64 emulator image runs it natively. On an x86_64 host it cannot install, and the honest options are a
physical phone over adb or he installs it himself. Stop and report rather than trying to force it.

## 1. Build

```sh
git clone https://github.com/Dan-Labs-Agi/Dandroid.git && cd Dandroid
git checkout cloud-brain-test
./gradlew :app:assembleDebug          # JDK 21, Android SDK 37
```

## 2. Install and set up once

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk     # package com.dandroid.debug
adb shell am start -n com.dandroid.debug/com.dandroid.MainActivity
```

On the device: sign in, enable **Dandroid Controls** in Accessibility, then **More options → Cloud brain**
and enter the base URL the phone can actually reach (the router host, not loopback). Without it the
agent refuses to start with the NOT_SET message, by design.

## 3. Run the fixed set

```sh
bash scripts/bench-cloud.sh deepseek-$(date +%Y%m%d-%H%M)
```

Thirteen tasks, one service start each, per-task timeout 180 s. The phone writes
`files/bench/<run>.jsonl`; the script pulls it to `bench-out/` and prints the summary.

Known risk to settle first: the bench starts the service over adb without a MediaProjection grant. If
Android refuses the mediaProjection foreground service that way, either change this branch's manifest
type to `specialUse` or grant the projection once in the app before the run. Settle it on the first task
before spending time on the other twelve.

## 4. What the numbers mean

- **pass** is decided from the final accessibility tree against `bench/tasks.json` markers, never from
  the model's summary. `needs-review` and `no-spec` are not passes.
- **misses** are clicks whose coordinates had no accessibility node under them: the hallucinated-element
  count.
- **loops** are actions identical to the previous one in the same task.
- **tokens** are the lane's own `prompt_tokens`/`completion_tokens`. Measured 2462 + 44 for one Sico
  step on 24 Dec, so a 40-step task is roughly 100k prompt tokens. On a rolling 7-day free allowance
  that is the binding constraint, not latency.

## 4a. Planned second run: the wrong-target guard (do NOT add before the baseline)

Verified in `agent/safety/SafetyPolicy.kt` on this branch: `check(action, screen, label, summary)` tests
locked screen, coordinate range, unreadable screen, payments, vault placeholders, secret-looking text,
password fields, and a risk class over the label and the summary. It never compares the element actually
being tapped with the element the step said it would tap. A tap on the wrong but harmless row therefore
passes silently. That is the specification-violation class, 14.8% of genuine failures in the audit the
research lane is working from, and it is exactly where the planner's sentence and the model's pixel can
disagree.

The fix is cheap: `ScreenReader.labelAt` already returns the tapped element's label for the risk check, so
comparing it with the target named in the step costs one string match. Deny with a wrong-target verdict and
let the loop re-plan, rather than undoing a bad tap after it lands.

Design constraints, both real:
- It only applies when the instruction names a target. Scroll, wait, back and home have none and must stay
  exempt, or the guard fires on every navigation step.
- Matching has to be fuzzy: labels are localized, truncated and sometimes icon-only. Expect false denials
  and tune the threshold against the baseline run, which is why the baseline comes first.

Sequence, and it is not negotiable: run the thirteen tasks on the branch as it stands, keep that file, then
add the guard, then run the same thirteen again on the same device. Report both numbers and the delta. A
before-and-after on a fixed set is the proof; a single number is not.

## 5. The comparison

Same script, same task file, one variable: the base URL and model saved in Cloud brain. Candidates that
need no card, from the router's provider list: `zai-org/GLM-5.3-Flash` and `MiniMaxAI/MiniMax-M2.7` on
Dahl (one key, three models), `deepseek-v4.1-flash` on Zro, `kado` (DeepSeek on Azure, a host-variance
check rather than a model check). Each needs the vault item to allow sandbox use before a run, so they
are a batch ask, not a per-run one. `auto/chat:free` on FreeAI is excluded from the comparison because
its route changes per request and the model that answers is not fixed.
