# PLAN_MOBILE — on-device mobile-use agent inside Dandroid

A second agent mode for Dandroid: OpenAI plans, orchestrates and verifies; **Sico-GUI-0.8B runs locally
through QVAC** and predicts every UI action; the existing accessibility service executes them.

Status: plan only. Nothing here is built or measured yet. Research date: 2026-12-19.

---

## 0. Decisions (settled 2026-12-19)

1. **OpenAI only.** No Gemini, no provider abstraction beyond one small interface used for test fakes.
2. **UI: fastest to set up.** One new Compose screen (`AgentActivity`) for the agent. Existing View-based
   setup and sign-in screens are not touched.
3. **Least orchestrator possible.** No separate planner, verifier or plan data structure. **One OpenAI call
   per step** looks at the latest screenshot and returns either the next one-line instruction or "done".
   The Kotlin side is a plain loop with counters (§5).
4. **Local model: Sico-GUI-2B by default**, 0.8B for bring-up and weaker phones (§1a). Pending your OK.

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
  screenshot. Output is one action. So each step hands Sico one short instruction as its "Task" with an empty
  "History"; OpenAI keeps the real history.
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
to plan, remember and recover over many steps. Here OpenAI does that and the local model only turns one
short instruction ("tap the Wi-Fi switch") plus a screenshot into one action. That is a much easier job,
but nobody publishes single-step accuracy for these models, so Gate 0 (G4) measures it.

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
| G2 | Load `Sico-GUI-0.8B-Q4_K_M.gguf` with **no** projector, text-only prompt | Coherent tokens. Proves `qwen35` arch + tokenizer + template |
| G3 | Load with `projectionModelSrc` = mmproj (f16 first, then Q8_0), send one screenshot | No load error; output refers to what is on screen. Proves the projector |
| G4 | Send Sico's real system prompt + `Task:` + screenshot on 10 fixed screenshots with known targets | ≥ 9/10 outputs parse as `<tool_call>` JSON; click points land inside the target element |
| G5 | Model source: HuggingFace HTTPS URL, then an absolute path in `filesDir` | At least one works from Kotlin, with progress events |
| G6 | Thinking control and raw output: find the Kotlin option that turns thinking on/off, and confirm we receive the `<think>`/`<summary>` text rather than having it stripped | We can read `<summary>` and `<tool_call>` in both modes |
| G7 | Latency per step at 3 image sizes (long edge 768 / 1024 / 1344), thinking on vs off, CPU vs GPU, Q4_K_M vs Q8_0 | Numbers recorded in `docs/benchmark.md`. Target in §5 |

If a check fails:

- **G2/G3 fail (arch or projector unsupported in fabric 0.38):** try a newer QVAC release if one exists →
  ask upstream (QVAC is active; they already target Qwen3.5) → last resort, a thin llama.cpp JNI executor
  behind the same `Executor` interface. That last option leaves QVAC, so it needs your sign-off.
- **G5 fails for both:** register the model through QVAC's lower-level `files.model` path, or host a
  registry entry.
- **G7 misses the target:** smaller image, thinking off, Q4, or accept slower steps. This is a product
  call, not a blocker.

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

```
User task ─► ┌───────────────── loop (Kotlin, ~100 lines) ─────────────────┐
             │ screenshot ─► OpenAI.next() ─► instruction ─► Sico (QVAC)   │
             │      ▲                                            │ Action  │
             │      └──── settle ◄── ActionExecutor (a11y) ◄─────┘         │
             └──────────────────────────────────────────────────────────────┘
```

**OpenAI** is planner, orchestrator and verifier in a single call per step: given the task, the short
history and the newest screenshot, it judges whether the last instruction worked and says what to do next.
**Kotlin** only loops, counts, times out and stops. **Sico is the only component that chooses actions:**
the OpenAI response schema has an instruction string and no field that could carry coordinates or an action.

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
start:  [load + warm Sico] ‖ [MediaProjection consent] ‖ [open HTTPS connection to OpenAI]
loop:
  shot = ScreenSource.latest()
  next = OpenAI.next(task, history, shot)         // DONE / BLOCKED → stop and report
  if next.risky → ask the user to confirm
  pred = Sico.predict(next.instruction, [], shot) // same screenshot OpenAI just saw
  execute(pred.action); await settle              // parse or dispatch failure → executed = false
  history += Turn(next.instruction, pred.summary, executed)
```

There is no retry or replan logic in Kotlin: if an action did nothing, OpenAI sees an unchanged screen
plus the history on the next call and rephrases or tries another route itself.

Speed measures, in order of expected impact:

1. **One cloud call per step, not two.** Planning and verification are the same request. The two models
   run in sequence (Sico needs the instruction), so per-step time is one OpenAI round-trip plus one local
   prediction plus settle.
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
| Sico prediction timeout / OpenAI call timeout | 30 s / 20 s (one retry on network error) |
| Stop | Button in `AgentActivity`, notification action, Quick Settings tile; cancels the coroutine scope, `run.cancel()` on QVAC, releases any held gesture |
| User touches the screen | Agent pauses (existing `TYPE_TOUCH_INTERACTION_START` hook), resume from the UI |
| Screen off / lock / rotation | End run (same as Skydive) |
| Risky steps (send, pay, delete, install, share, post) | OpenAI sets `risky`; the loop asks for confirmation before acting |
| Never automated | Password fields, permission and installer dialogs, Dandroid itself (all already enforced by `SkydiveWindows.target()`) |
| Privacy | First run states plainly that screenshots go to OpenAI during a task. Screenshots stay in memory and one overwritten cache file; logs keep action text, not images |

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
| **E. Loop** | `Orchestrator.kt` (the loop in §5) + JVM tests with a fake `Executor`, fake `Brain`, scripted screens (done, blocked, timeout, cancel, repeat-stop) | no | Step 0 |
| **F. UI** | `ui/*` (Compose), `MainActivity` entry point, strings | no (previews) | Step 0 |

Then:

- **Integration:** wire real implementations in `AgentForeground`; run 10 scripted tasks (toggle Wi-Fi, set
  an alarm, open a contact, search in Settings…) as an instrumented suite; fix what breaks.
- **Tuning:** apply G7 results (image size, thinking, quant), tune verifier prompt on logged failures.
- **Hardening:** process death of `:qvac_worker` (QVAC documents that a killed worker needs an app
  restart), low-memory behaviour with WebRTC also in the APK, download resume, no-network behaviour.

Tracks A, D, E, F need no device and no model, so they are unaffected if Gate 0 slips. Only B depends on it.

**Model delivery:** downloaded on first use (2B: 1.23 GB + 365 MB projector; 0.8B: 505 MB + 116 MB), not
bundled. Pin exact file URLs and SHA-256 hashes in code; verify before load. Gate 0 starts on
`bartowski/Sico-GUI-0.8B-GGUF` (the only repo that states its llama.cpp build), then repeats G3, G4 and G7
on `Xylolabs/Sico-GUI-2B-GGUF`.

**Tests:** JVM unit tests for parser, safety policy, orchestrator and Brain JSON handling live in
`app/src/test` and run under the existing `./gradlew testDebugUnitTest`. Device tests go in
`app/src/androidTest`. The existing Node tests are unaffected.

---

## 7. Open risks, ranked

1. **fabric's llama.cpp may not support the Qwen3.5 vision projector.** Unknown until G3. Mitigations in §2.
2. **On-device latency.** CPU-only phones may be too slow to be pleasant. G7 decides device support.
3. **Local-model accuracy on single instructions is unmeasured.** G4 measures it for 0.8B and 2B; 4B is
   the fallback if 2B falls short.
4. **QVAC Kotlin SDK is a preview** with a vendored Maven ZIP; APIs for thinking, KV cache and device
   selection are undocumented in Kotlin. Isolated behind `SicoExecutor` so churn touches one file.
5. **APK size and F-Droid reproducibility** (§3).
6. **Community GGUFs, not official ones.** Pinned by hash; quantisation quality checked in G4.

## 8. Sources

- QVAC: <https://github.com/tetherto/qvac> (`packages/sdk-kotlin`, `packages/llm-llamacpp`, release
  `sdk-v0.27.0`), <https://docs.qvac.tether.io/sdk/kotlin-sdk/>, `/sdk/ai-capabilities/multimodal/`,
  `/sdk/platform-support/`, `/sdk/reference/api/`
- Sico: <https://huggingface.co/microsoft/Sico-GUI-0.8B> (card, `config.json`, `chat_template.jinja`,
  `preprocessor_config.json`), <https://github.com/microsoft/Sico>
  (`evolution/model-evolver/sico-gui/prompts/system.j2`, `sico_gui.py`)
- GGUFs: `bartowski/Sico-GUI-0.8B-GGUF`, `Xylolabs/Sico-GUI-0.8B-GGUF`, `mradermacher/Sico-GUI-0.8B-GGUF`,
  `unsloth/Qwen3.5-0.8B-GGUF`
