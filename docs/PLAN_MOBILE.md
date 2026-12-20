# PLAN_MOBILE — on-device mobile-use agent inside Dandroid

A second agent mode for Dandroid, **hybrid by design**: **Sico-GUI runs locally through QVAC as one
continuous streaming loop** (screen in → action out → execute → repeat) and chooses every UI action; the
existing accessibility service executes them. The loop works **fully offline** with no network at all.
When online, OpenAI can sit on top as an optional planner/verifier that feeds Sico one instruction at a
time (§4). The cloud makes the agent smarter; it is never needed for the loop to run.

Status: plan only. Nothing here is built or measured yet. Research date: 2026-12-19.
Last revised 2026-12-19: Sico owns the loop and works offline; OpenAI is the optional online layer.

---

## 0. Decisions (settled 2026-12-19)

1. **Hybrid, with the local loop as the core.** Sico runs the whole agent loop on the phone, in one
   continuous streaming loop, **offline-capable**. OpenAI is the only cloud planner and is **optional**: used
   when online, skipped when offline. No provider abstraction beyond the small `Brain` interface (§4).
   Voice input: the user's existing **Gemini speech-to-text** is kept for spoken tasks while online
   (to confirm, since this reverses the earlier "no Gemini" rule). Offline, tasks are typed; offline
   speech-to-text is out of scope here.
2. **UI: fastest to set up.** One new Compose screen (`AgentActivity`) for the agent. Existing View-based
   setup and sign-in screens are not touched.
3. **Least orchestrator possible.** One Kotlin loop with counters (§5). Offline it is just
   `screen → Sico → execute`. Online, **one OpenAI call per step** adds a one-line instruction or "done".
   No separate planner, verifier or plan data structure either way.
4. **Local model: Sico-GUI-2B, settled.** Set up and measured **directly on the target phone**; there is no
   laptop `llama-server` stage. We get it running first, then optimize on-device (§2a). The 0.8B is kept
   only as a fallback if the 2B cannot load on the phone (RAM) and as a speed reference; 4B is out for this
   device. Because offline mode has no cloud help, 2B is the minimum for real use.
5. **No WebRTC to Sico.** The loop is in-process on the phone: nothing crosses a network, and Sico takes
   still images, not video. "Streaming" means a pipelined loop (§5), not a network transport.
6. **Mode is chosen per task**, automatically: online and an OpenAI key present → hybrid; otherwise →
   offline. The user can force offline in the UI.

---

## 1. Compatibility verdict (QVAC ↔ Sico-GUI-0.8B)

**Likely compatible, not yet proven.** Every piece has a matching counterpart on paper; three things can
only be settled by running it on a phone. That run is Gate 0 (§2) and blocks all Sico-dependent work.

| Area | Sico-GUI-0.8B | QVAC (sdk-v0.27.0) | Verdict |
|---|---|---|---|
| Architecture | Fine-tune of Qwen3.5-0.8B. HF `model_type: qwen3_5`, GGUF arch `qwen35`. 24 layers, 3 linear-attention : 1 full-attention | llama.cpp via `@qvac/fabric` 0.38. The llm addon README says its backend "is built around Qwen3.5" and lists a `qwen35` tool-call format | **Probably OK.** QVAC does not publish which llama.cpp commit fabric tracks. bartowski's GGUFs were made with llama.cpp `b12969` and need that or newer **if** the arch was new then. Must test |
| Tokenizer | `Qwen2Tokenizer` (BPE), vocab 248,320, ChatML, eos `<\|im_end\|>` | Reads tokenizer from the GGUF | **OK** (embedded in GGUF) |
| Chat template | Jinja in GGUF. Thinking toggled by `enable_thinking` | Jinja rendering. JS has `reasoningEffort` / `reasoningBudget`; Kotlin `QvacGenerationOptions` accepts `reasoningEffort` | **Mostly OK.** How Kotlin maps to `enable_thinking` is undocumented. Must test |
| Vision projector | Qwen3.5 ViT (patch 16, merge 2 → one token per 32×32 px). Projector frozen during fine-tune. Community mmproj GGUFs exist: f16 205 MB, Q8_0 116 MB | `projectionModelSrc` in `modelConfig`; images passed as file paths (`QvacContentPart.Media(path)`). Documented VLMs: Qwen3-VL, SmolVLM2, Qwen2.5-Omni. Qwen3.5 vision is **not** on the documented list | **Biggest unknown.** fabric's mtmd must support the Qwen3.5 projector. Must test |
| Custom model loading | No official GGUF; three community repos | JS docs: `modelSrc` takes a local path, HTTPS URL or registry constant. Kotlin examples only show registry constants, but the helper takes a plain `src` string | **Probably OK.** Must test a HuggingFace URL and a local path from Kotlin |
| Action format | Plain text: `<think>…</think><summary>…</summary><tool_call>{JSON}</tool_call>`. 12 actions, coordinates normalised 0–1000 | Token stream; also has grammar / `json_schema` options | **OK, with one rule:** do **not** enable QVAC tool mode. The GGUF template's tool format is Qwen XML (`<function=…>`), which is not what Sico was trained to emit. We send Sico's own system prompt and parse raw text |
| Build | — | arm64-v8a only, API 29+, compileSdk 36+, Kotlin 2.3+ | **OK.** Dandroid is arm64-only, minSdk 33, compileSdk 37, Kotlin 2.3.10 |
| License | MIT (plus base model's licence) | Apache-2.0 | OK with Dandroid's MIT |

Facts that shape the design:

- **Sico is a full agent, not a grounding model.** Input is a task, a list of past step summaries and one
  screenshot. Output is one action. **Offline**, we use it as designed: the user's task is the "Task" and
  Sico's own `<summary>` lines accumulate as the "History". **Hybrid**, each step hands Sico one short
  OpenAI instruction as its "Task" with an empty "History"; OpenAI keeps the real history.
- **Sico-0.8B is weak alone:** 29.0% on AndroidWorld (the 2B scores 41.1%). See §1a for what
  that number does and does not mean here.
- **Sico's reference harness** (`microsoft/Sico`, `sico_gui.py`) uses temperature 0, thinking on, a
  full-resolution JPEG at quality 85, and a 5 s sleep after each action. We keep the prompt and parsing
  and replace the sleep and the image size (§5).
- **QVAC distribution is awkward:** the Kotlin SDK is "in preview", not on Maven Central. You download a
  Maven-repo ZIP from the GitHub release and point Gradle at it; three Holepunch libraries come from
  JitPack. It embeds a Bare (JS) worker in a separate `:qvac_worker` process.

### 1a. Which local model

Sico's published scores are end-to-end AndroidWorld task success **with the model working alone**: it has
to plan, remember and recover over many steps. That is exactly the **offline** job, so the table below is
the honest expectation offline: roughly 4 in 10 tasks for 2B, 3 in 10 for 0.8B. In **hybrid** mode OpenAI
does the planning and the local model only turns one short instruction ("tap the Wi-Fi switch") plus a
screenshot into one action, which is much easier. Nobody publishes single-step accuracy for these models,
so Gate 0 (G4, G8) measures both cases.

| Model | AndroidWorld alone | Download (Q4_K_M + projector) | Use |
|---|---|---|---|
| Sico-GUI-0.8B | 29.0% | 505 MB + 116 MB | Pipeline bring-up; low-RAM phones |
| **Sico-GUI-2B** | 41.1% | 1.23 GB + 365 MB | **Default** |
| Sico-GUI-4B | 54.3% | 2.74 GB + 672 MB | Only if 2B is not accurate enough and the phone has the RAM; expect it to be slow |

All three share the Qwen3.5 architecture and, going by identical model-card text, the same prompt and
action format, so switching is a URL-and-hash change, and one Gate 0 covers the family. Models from other
families (UI-TARS, Qwen3-VL and others) were not evaluated: each would need its own compatibility check,
prompt and action parser.

---

## 2. Gate 0 — prove compatibility before building on it

One throwaway instrumented test (`app/src/androidTest/.../agent/SicoProbe.kt`) on a real arm64 phone.
Runs **in parallel with** tracks A, C, D, E in §6, which don't need Sico.

| # | Check | Pass criterion |
|---|---|---|
| G1 | Gradle resolves `io.tether:qvac-sdk-android-vision:0.27.0` (vendored ZIP + JitPack) and the debug APK builds and starts next to WebRTC and QuickJS | App launches; `AndroidServiceTransport.connect()` succeeds |
| G2 | Load `Sico-GUI-2B-Q4_K_M.gguf` with **no** projector, text-only prompt (0.8B only if the 2B will not load) | Coherent tokens. Proves `qwen35` arch + tokenizer + template, and that 2B fits in RAM |
| G3 | Load with `projectionModelSrc` = mmproj (f16 first, then Q8_0), send one screenshot | No load error; output refers to what is on screen. Proves the projector |
| G4 | Send Sico's real system prompt + `Task:` + screenshot on 10 fixed screenshots with known targets | ≥ 9/10 outputs parse as `<tool_call>` JSON; click points land inside the target element |
| G5 | Model source: HuggingFace HTTPS URL, then an absolute path in `filesDir` | At least one works from Kotlin, with progress events |
| G6 | Thinking control and raw output: find the Kotlin option that turns thinking on/off, and confirm we receive the `<think>`/`<summary>` text rather than having it stripped | We can read `<summary>` and `<tool_call>` in both modes |
| G7 | Latency per step at 3 image sizes (long edge 768 / 1024 / 1344), thinking on vs off, CPU vs GPU, Q4_K_M vs Q8_0 | Numbers recorded in `docs/benchmark.md`. Target in §5 |
| G8 | **Offline end-to-end:** airplane mode on, model already downloaded, run 10 fixed tasks (toggle Wi-Fi, set an alarm, open a contact, search in Settings…) through the real loop with Sico alone (its own history, no OpenAI) | Record success rate and steps per task. Pass: the loop runs with no network calls (verified by blocking the app's network), stops cleanly on `status`, and the no-progress guard fires on a deliberately impossible task. The success rate sets the offline expectation; it is not a pass/fail gate |

If a check fails:

- **G2/G3 fail (arch or projector unsupported in fabric 0.38):** try a newer QVAC release if one exists →
  ask upstream (QVAC is active; they already target Qwen3.5) → last resort, a thin llama.cpp JNI executor
  behind the same `Executor` interface. That last option leaves QVAC, so it needs your sign-off.
- **G5 fails for both:** register the model through QVAC's lower-level `files.model` path, or host a
  registry entry.
- **G7 misses the target:** smaller image, thinking off, Q4, or accept slower steps. This is a product
  call, not a blocker. §2a is the optimization loop.

---

## 2a. On-phone setup and optimization (Sico-GUI-2B)

**Target device (queried over adb, 2026-12-19):** realme `RMX3782`, MediaTek `mt6835` (Dimensity 6100+
class), `arm64-v8a`, **~5.7 GB RAM total**, 44 GB free storage, Android 15. `libOpenCL.so` is present in
`/vendor/lib64`; a Vulkan driver was **not** confirmed. This is a mid-range, CPU-heavy phone with a Mali
GPU, so treat it as the **slow case** from §5 (GPU projector falls back to CPU).

**Expectations, stated honestly.** The 2B Q4_K_M weights are 1.23 GB and the projector 365 MB (a Q8_0
projector should be smaller; size not yet checked), plus KV cache and compute buffers, on a phone where Android and apps
already use most of 5.7 GB. It probably fits, but memory pressure and the low-memory killer are real risks.
The §5 target of ≤ 5 s per step was set for a flagship and is **unlikely** here at first. Step 1 is to
make it work and measure; the numbers then decide how far optimization has to go.

**Setup order (do each only after the previous passes):**

1. **Dev build on the phone.** Add the QVAC repo + JitPack, build the debug APK (`Dandroid Dev`), install
   with `adb install -r -g`. Passes G1. The phone is already connected and the accessibility service and
   mic are already granted, so no permission work is left.
2. **Get the model files onto the phone.** Download the 2B Q4_K_M GGUF and the mmproj from
   `Xylolabs/Sico-GUI-2B-GGUF` on the laptop, verify SHA-256, and `adb push` them to
   `/sdcard/Android/data/<debug package>/files/models/` (no in-app download needed yet; that is built
   later with hash pinning, §6). Avoids spending the phone's data and tests G5's local-path case first.
3. **G2 → G3 → G6** with `SicoProbe`: text-only load, then the projector with one screenshot, then thinking
   control and raw `<summary>` / `<tool_call>` output.
4. **G4** on 10 screenshots **taken from this phone** (`adb exec-out screencap -p`), with known tap
   targets, so accuracy is measured on the real resolution and UI.
5. **G7 baseline.** One table, recorded in `docs/benchmark.md`, before any tuning: image encode ms,
   prompt-eval tokens/s, generation tokens/s, total ms per step, peak RAM (`dumpsys meminfo`), and
   whether the OS killed the worker. Log with `adb logcat` under one tag.
6. **G8** offline tasks, airplane mode.

**Optimization loop (one change at a time, re-run G4 + G7 after each; keep it only if accuracy holds):**

| Order | Lever | Why it matters on this phone | Keep if |
|---|---|---|---|
| 1 | Screenshot long edge 1344 → 1024 → 768 → 640 | Vision tokens (and encode time) scale with pixels; this is usually the biggest win | G4 accuracy drops ≤ 1 of 10 |
| 2 | Thinking off (or capped budget) | Every `<think>` token costs a generation step at a few tokens/s | `<summary>` + `<tool_call>` still parse |
| 3 | Cap `predict` ~120–200 tokens, stop at `</tool_call>` | Stops runaway output | No truncated calls |
| 4 | KV-cache the ~900-token system prompt | Avoids re-evaluating it every step | Output identical to uncached |
| 5 | Threads: try 4, then 6 big+little mix; pin to big cores if exposed | The mt6835 has few fast cores; too many threads can be **slower** | Lowest ms/step |
| 6 | Projector quantization f16 → Q8_0 | Less RAM and faster encode | G4 accuracy holds |
| 7 | GPU offload via OpenCL (or Vulkan if present), then check the projector separately | May help generation, but Mali drivers are often slower or unstable for these models | Faster **and** stable across 20 runs |
| 8 | Smaller context (`n_ctx` to what a step needs) | Lower RAM and KV cost | No context overflow on 10-turn offline history |
| 9 | Skip redundant frames: do not call Sico if the screen is unchanged after an action | Saves whole steps | No missed state changes |
| 10 | Weights quant Q4_K_M → Q4_0 / IQ4 variants, **or** fall back to 0.8B | Last resort for RAM or speed | Offline success rate (G8) still acceptable |

**Decision rules after the baseline:**

- If a step takes **≤ 10 s** after levers 1–6, ship it as the offline mode and keep optimizing in the
  background.
- If **10–30 s**, offline mode is only for simple, short tasks (the plan's offline-limit in §7); hybrid
  stays the default when online.
- If **> 30 s** or the worker is repeatedly killed, stop and re-decide: 0.8B, a faster device, or running
  Sico on a server (a separate, explicit decision; it leaves the "nothing leaves the phone" promise).

---

## 3. How it fits into Dandroid

Reuse what exists; add one package; touch the Skydive code in three small places.

**Reused as-is**

| Existing | Used for |
|---|---|
| `SkydiveWindows` (accessibility service) | Gesture dispatch, global actions, `target()` safety gate: refuses on lock screen, password fields, permission/installer dialogs and Dandroid's own windows |
| `SkydiveGesture.apply(method, params, width, height, done)` | Taps, long-presses, drags. It scales from "picture" coordinates, so passing `width = height = 1000` consumes Sico's 0–1000 coordinates **directly**, with no conversion code |
| `SkydiveEditor.apply(...)` | Text entry and Enter, with the existing password-field refusal |
| `SkydiveOverlays` / `SkydivePointer` | The on-screen cursor showing where the agent taps |
| `MainActivity.share()` flow | MediaProjection consent |
| `ChatLogin`'s Keystore AES-GCM pattern | Storing the OpenAI key encrypted; prefs are already excluded from backup |
| `HttpsURLConnection` (as in `SkydiveSignaling`) | OpenAI calls. No new HTTP dependency |

**New package** `app/src/main/java/inc/fun/joyride/agent/`

```
agent/
  Action.kt            sealed Action types + AgentState, StepResult        (contract, frozen first)
  ActionParser.kt      Sico text → Action; strict validation
  ActionExecutor.kt    Action → SkydiveGesture / SkydiveEditor / global actions
  ScreenSource.kt      MediaProjection → ImageReader → latest Bitmap, JPEG, settle detection
  SicoExecutor.kt      QVAC client: load, warm, predict(task, history, jpegPath), cancel
  SicoPrompt.kt        Sico system prompt (MIT, from microsoft/Sico) + user message builder
  Brain.kt             interface: next()
  OpenAiBrain.kt       OpenAI implementation with JSON-schema outputs
  Orchestrator.kt      the loop in §5: counters, timeouts, cancellation
  SafetyPolicy.kt      step caps, risky-action confirmation, package blocklist
  AgentForeground.kt   foreground service that owns a run
  ApiKeyStore.kt       Keystore-encrypted key
  ui/AgentActivity.kt  Compose: task box, live screenshot, plan progress, log, Stop
  ui/AgentViewModel.kt
```

**Small edits to existing files**

1. `SkydiveWindows.kt`: it calls `SkydiveForeground.active` directly. Introduce a 3-method interface
   (`ControlSession { end(); observe(); interruptInput() }`) implemented by both `SkydiveForeground` and
   `AgentForeground`, so a user touch pauses the local agent the same way it interrupts Skydive.
2. `MainActivity.kt`: one entry point to `AgentActivity` on the home page; refuse to start one mode while
   the other is live.
3. `AndroidManifest.xml`: `AgentActivity`, `AgentForeground` (`foregroundServiceType="mediaProjection"`).
   `settings.gradle.kts` / `app/build.gradle.kts`: QVAC repo + JitPack (restricted to
   `com.github.holepunchto.*`), Compose compiler plugin, Compose BOM, the two consumer keep rules.

The JS runtime in `kernel/runtime/skydive/` is not touched. Skydive mode keeps working unchanged.

**Build side-effects to accept:** larger APK (QVAC native libs + Bare runtime; size unknown until G1), a
vendored binary Maven repo, and JitPack. That almost certainly breaks the F-Droid reproducible-build setup
noted in `app/build.gradle.kts`. If F-Droid matters, ship the agent as a separate product flavor.

---

## 4. Architecture

One loop, two modes. The loop, Sico and the executor are identical in both; only the source of Sico's
"Task" line differs.

```
OFFLINE (no network, the core)
  User task ─► ┌──────────── streaming loop (Kotlin, ~100 lines) ────────────┐
  (typed)      │ latest frame ─► Sico (QVAC) ─► Action ─► ActionExecutor     │
               │      ▲            (task + own history)         │ (a11y)     │
               │      └──────────── settle ◄────────────────────┘            │
               └──────────────────────────────────────────────────────────────┘

HYBRID (online, optional layer on top)
  User task ─► same loop, but each step first asks OpenAI.next(task, history, frame)
               → one-line instruction (or DONE / BLOCKED) which becomes Sico's "Task"
```

**Sico** is the only component that chooses actions, in both modes. **Offline** it also tracks progress
itself through its `<summary>` history and decides when it is done (`status` action).
**OpenAI**, when present, is planner and verifier in a single call per step: given the task, the short
history and the newest screenshot, it judges whether the last instruction worked and says what to do next.
Its response schema has an instruction string and no field that could carry coordinates or an action.
**Kotlin** only loops, counts, times out and stops.

**Mode selection and fallback.** The mode is picked when a task starts (online + key → hybrid). If the
network drops mid-task, the OpenAI call times out and the loop **continues offline** from the same
history: the history is kept in Sico's format in both modes, so the switch loses nothing. When the network
returns, the next step may use OpenAI again.

### Contracts (frozen first; everything else builds against these)

```kotlin
sealed interface Action {                       // exactly Sico's 12 actions
  data class Click(val x: Int, val y: Int) : Action          // 0..1000
  data class DoubleTap(val x: Int, val y: Int) : Action
  data class LongPress(val x: Int, val y: Int) : Action
  data class Drag(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : Action
  data class InputText(val text: String) : Action
  data class Scroll(val direction: Direction) : Action
  data object Back : Action;  data object Home : Action
  data object Enter : Action; data object Wait : Action
  data class Answer(val text: String) : Action               // not executed; recorded in history
  data class Status(val complete: Boolean) : Action          // not executed; recorded in history
}
interface Executor { suspend fun warm(); suspend fun predict(task: String, history: List<String>, jpeg: File): Prediction; fun cancel() }
interface Brain    { suspend fun next(task: String, history: List<Turn>, screen: ByteArray): Next }
// Optional: the loop runs with brain = null (offline). `history` fed to Sico is the list of its own
// <summary> lines (offline) or empty (hybrid, where OpenAI holds the history).
data class Turn(val instruction: String, val sicoSummary: String, val executed: Boolean)
data class Next(val status: Status /* CONTINUE, DONE, BLOCKED */, val instruction: String?,
                val risky: Boolean, val answer: String?)
data class Prediction(val action: Action, val summary: String, val raw: String, val ms: Long)
```

**Shared validation** (`ActionParser`, pure JVM, unit-tested): take text after the last `</think>`, extract
`<summary>` and exactly one `<tool_call>`, parse JSON, reject unknown `action_type`, coordinates outside
0–1000, empty or over-long text, bad direction. A parse failure counts as a failed attempt; it is never
"repaired" by guessing.

**Execution mapping** (`ActionExecutor`):

| Sico action | Android execution |
|---|---|
| `click` | `SkydiveGesture.apply("click", {x,y}, 1000, 1000)` |
| `long_press` | same with `mouse_button:"right"` (existing 600 ms press; raise to 1000 ms to match Sico's harness if G4 shows misses) |
| `double_tap` | two clicks, second on the first's completion |
| `drag` | `apply("drag", {from_x,from_y,to_x,to_y})` (existing 200 ms stroke; Sico's harness uses 400 ms) |
| `scroll` | drag from screen centre; `down` = finger moves up, 40% of the width as in Sico's harness |
| `input_text` | `SkydiveEditor.apply(...)`: Unicode-safe, unlike the harness's `adb input text` |
| `keyboard_enter` | `SkydiveEditor.apply` with key `enter` |
| `navigate_back` / `navigate_home` | `performGlobalAction` |
| `wait` | wait for screen settle, max 2 s |
| `answer` / `status` | no device action; handed to the orchestrator |

---

## 5. Execution loop and speed

```
start:  [load + warm Sico] ‖ [MediaProjection consent] ‖ [if online: open HTTPS connection to OpenAI]
loop:                                              // ONE loop, both modes
  shot = ScreenSource.latest()                     // continuously captured, never waits for a new request
  if brain != null && online:
      next = brain.next(task, history, shot)       // DONE / BLOCKED → stop and report
      if next.risky → ask the user to confirm
      sicoTask = next.instruction; sicoHistory = []
  else:
      sicoTask = task; sicoHistory = summaries     // offline: Sico plans and tracks progress itself
  pred = Sico.predict(sicoTask, sicoHistory, shot) // tokens stream; execute as soon as </tool_call> closes
  if pred.action is Status(complete=true) or Answer → stop and report
  execute(pred.action); await settle               // parse or dispatch failure → executed = false
  summaries += pred.summary
```

**What "streaming" means here.** No network stream is involved. The loop is pipelined so the phone is never
idle: `ScreenSource` keeps the newest frame ready in memory (downscaled, JPEG-encoded off the main thread)
while the previous action settles; Sico's output is read token by token and the action is dispatched the
moment `</tool_call>` closes, without waiting for the generation to end; the next frame is grabbed the
instant settle detection fires. Sico itself stays loaded with its system prompt cached between steps.

There is no retry or replan logic in Kotlin. **Hybrid:** if an action did nothing, OpenAI sees an unchanged
screen plus the history on the next call and rephrases or tries another route. **Offline:** Sico sees the
unchanged screen plus its own summaries and is expected to try something else; the repeat-stop limit below
is the backstop, and it matters more offline because nothing stronger is checking.

Speed measures, in order of expected impact:

1. **Offline is the fast path: no network in the loop.** Per-step time is one local prediction plus
   settle. In hybrid, planning and verification are one request per step (not two) and the two models run
   in sequence (Sico needs the instruction), so per-step time is one OpenAI round-trip plus one local
   prediction plus settle. Hybrid buys accuracy with latency.
2. **Parallel start-up.** Model load, the consent dialog and the planning call overlap. Sico is loaded
   when `AgentActivity` opens, so it is warm while the user is still typing.
3. **Image size.** One vision token per 32×32 px: a 1080×2400 screenshot is about 2,500 tokens; at long
   edge 1024 it is about 460. Sico's coordinates are normalised, so downscaling needs no coordinate
   maths. G7 picks the smallest size that keeps G4 accuracy.
4. **Prefix cache.** Sico's system prompt is ~900 tokens and identical every step. Keep it in the KV cache
   (JS has `kvCache`; the Kotlin equivalent is confirmed in G6). Never unload between steps.
5. **Short generations.** Temperature 0, `predict` capped (~200 tokens), stop at `</tool_call>`. Thinking
   on or off is decided by G7: the model was trained with it on, but every thinking token costs time.
6. **Settle detection instead of the harness's fixed 5 s sleep:** proceed when frames stop changing
   (150 ms of quiet) or after 2 s.
7. **Cheap cloud calls.** Send OpenAI a reduced-resolution screenshot; keep one HTTPS connection warm;
   request JSON-schema output; cap history at the last ~10 turns; use a small fast vision model (model ID
   is a setting).
8. **GPU.** QVAC selects Vulkan or OpenCL when usable. On Mali and older Adreno the projector falls back
   to CPU by QVAC's own defaults, which is the slow path.

**Honest latency risk.** The only published phone numbers near this workload are QVAC's own, for a
different 1B vision model on a Pixel 10 Pro, CPU only: ~30 s to encode a 768×1024 image, 26.6 tokens/s
prompt evaluation, 4.1 tokens/s generation. If Sico behaves similarly on CPU, a step takes tens of
seconds. Target: **≤ 5 s per step on a GPU-capable flagship**; G7 tells us whether that is reachable and
on which devices. "Very fast" depends on that measurement more than on anything in this plan.

**Limits and controls**

| Control | Default |
|---|---|
| Same instruction repeated with no screen change | 3, then stop |
| Total actions / wall clock per task | 40 / 10 min |
| Sico prediction timeout / OpenAI call timeout | 30 s / 20 s (one retry on network error; after that the task continues **offline**) |
| Offline "no progress" guard | Same screen after 3 actions, or the same action 3 times → stop and tell the user |
| Stop | Button in `AgentActivity`, notification action, Quick Settings tile; cancels the coroutine scope, `run.cancel()` on QVAC, releases any held gesture |
| User touches the screen | Agent pauses (existing `TYPE_TOUCH_INTERACTION_START` hook), resume from the UI |
| Screen off / lock / rotation | End run (same as Skydive) |
| Risky steps (send, pay, delete, install, share, post) | Hybrid: OpenAI sets `risky`. **Offline there is no such flag, so `SafetyPolicy` must catch risky actions itself** (keyword and target checks on the screen text and Sico's `<summary>`, e.g. Send, Pay, Delete, Install) and ask for confirmation. This is weaker than the cloud check and is a known gap (§7) |
| Never automated | Password fields, permission and installer dialogs, Dandroid itself (all already enforced by `SkydiveWindows.target()`) |
| Privacy | **Offline: nothing leaves the phone.** Hybrid: first run states plainly that screenshots go to OpenAI during a task, and spoken tasks go to Gemini for speech-to-text. Screenshots stay in memory and one overwritten cache file; logs keep action text, not images |

---

## 6. Implementation plan — built for parallel work

**Step 0 (first, short, one owner):** commit `Action.kt` + the `Executor` / `Brain` interfaces from §4 and
the Gradle changes. After that, six tracks have **disjoint files** and can run at once, each against fakes.

| Track | Owns | Needs a phone | Depends on |
|---|---|---|---|
| **G. Gate 0 probe** | `androidTest/.../SicoProbe.kt`, `docs/benchmark.md` | yes | Gradle changes |
| **A. Actions** | `ActionParser.kt`, `ActionExecutor.kt`, `SafetyPolicy.kt`, `ControlSession` edit, JVM tests | executor only | Step 0 |
| **B. Sico** | `SicoExecutor.kt`, `SicoPrompt.kt`, model download + checksum + storage | yes | Step 0, then G2–G6 results |
| **C. Screen** | `ScreenSource.kt`, `AgentForeground.kt`, manifest | yes | Step 0 |
| **D. Brain** | `Brain.kt`, `OpenAiBrain.kt`, `ApiKeyStore.kt`, prompt + schema tests with recorded responses | no | Step 0 |
| **E. Loop** | `Orchestrator.kt` (the single loop in §5, both modes) + JVM tests with a fake `Executor`, fake `Brain`, scripted screens (done, blocked, timeout, cancel, repeat-stop, **offline with `brain = null`, and online → offline mid-task switch**) | no | Step 0 |
| **F. UI** | `ui/*` (Compose), `MainActivity` entry point, strings | no (previews) | Step 0 |

Then:

- **Integration:** wire real implementations in `AgentForeground`; run 10 scripted tasks (toggle Wi-Fi, set
  an alarm, open a contact, search in Settings…) as an instrumented suite; fix what breaks.
- **Tuning:** apply G7 results (image size, thinking, quant), tune verifier prompt on logged failures.
- **Hardening:** process death of `:qvac_worker` (QVAC documents that a killed worker needs an app
  restart), low-memory behaviour with WebRTC also in the APK, download resume, no-network behaviour.

Tracks A, D, E, F need no device and no model, so they are unaffected if Gate 0 slips. Only B depends on it.

**Model delivery:** downloaded on first use (2B: 1.23 GB + 365 MB projector; 0.8B: 505 MB + 116 MB), not
bundled. Pin exact file URLs and SHA-256 hashes in code; verify before load. Gate 0 runs on
`Xylolabs/Sico-GUI-2B-GGUF` directly, on the phone (§2a). If G2/G3 fail for the 2B build, try
`bartowski/Sico-GUI-0.8B-GGUF` (the only repo that states its llama.cpp build) to tell a bad GGUF apart from
an unsupported architecture. During bring-up the files are `adb push`ed; the in-app download comes later.

**Tests:** JVM unit tests for parser, safety policy, orchestrator and Brain JSON handling live in
`app/src/test` and run under the existing `./gradlew testDebugUnitTest`. Device tests go in
`app/src/androidTest`. The existing Node tests are unaffected.

---

## 7. Open risks, ranked

1. **fabric's llama.cpp may not support the Qwen3.5 vision projector.** Unknown until G3. Mitigations in §2.
2. **On-device latency.** CPU-only phones may be too slow to be pleasant. G7 decides device support.
3. **Local-model accuracy is unmeasured, and offline it has no safety net.** G4 measures single
   instructions (hybrid) and G8 whole tasks (offline) for 0.8B and 2B; 4B is the fallback if 2B falls
   short. Published AndroidWorld scores (29% / 41%) suggest offline will fail often on multi-step tasks.
   Offline also lacks OpenAI's risky-action flag, so `SafetyPolicy` carries that job with weaker keyword
   checks (§5). Consider limiting offline mode to simple tasks until G8 says otherwise.
4. **Voice is not offline.** Gemini speech-to-text needs the network, so offline tasks are typed.
   An on-device speech model is a separate piece of work and is not in this plan.
5. **QVAC Kotlin SDK is a preview** with a vendored Maven ZIP; APIs for thinking, KV cache and device
   selection are undocumented in Kotlin. Isolated behind `SicoExecutor` so churn touches one file.
6. **APK size and F-Droid reproducibility** (§3).
7. **Community GGUFs, not official ones.** Pinned by hash; quantisation quality checked in G4.

## 8. Sources

- QVAC: <https://github.com/tetherto/qvac> (`packages/sdk-kotlin`, `packages/llm-llamacpp`, release
  `sdk-v0.27.0`), <https://docs.qvac.tether.io/sdk/kotlin-sdk/>, `/sdk/ai-capabilities/multimodal/`,
  `/sdk/platform-support/`, `/sdk/reference/api/`
- Sico: <https://huggingface.co/microsoft/Sico-GUI-0.8B> (card, `config.json`, `chat_template.jinja`,
  `preprocessor_config.json`), <https://github.com/microsoft/Sico>
  (`evolution/model-evolver/sico-gui/prompts/system.j2`, `sico_gui.py`)
- GGUFs: `bartowski/Sico-GUI-0.8B-GGUF`, `Xylolabs/Sico-GUI-0.8B-GGUF`, `mradermacher/Sico-GUI-0.8B-GGUF`,
  `unsloth/Qwen3.5-0.8B-GGUF`
