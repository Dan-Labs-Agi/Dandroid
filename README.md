<p align="center">
  <img src="assets/banner.png" alt="Dash" width="100%" />
</p>

## How to use

1. Open Dash and tap **Next**.
2. Sign in.
3. Tap **Enable app access**, then turn on **Dash Controls** in Android’s Accessibility settings.
4. Tap **Start**.



To add a home screen widget, open the **•••** menu and choose **Add Widget to Home**. Tap the Dash mascot in the widget to start a session. The widget stays empty until the session ends and the mascot returns.

During a session, Dash shares your screen and microphone audio with OpenAI. Return to Dash and tap **Stop** to end sharing. Sessions end automatically after 10 minutes.

### Choose a model

Dash can run voice sessions with **ChatGPT** (**Sign in with OpenAI**, requires Skydive access) or **Gemini Live** (**Sign in**, with a Google account). **Custom model** can chat, draft email, and run phone tasks without either account. Switch when no session is running under **••• → Model**.

Google sign-in uses [Clerk](https://clerk.com/docs/android/getting-started/quickstart). Set these in the gitignored `.env`, then rebuild:

- `CLERK_PUBLISHABLE_KEY`: the development key (`pk_test_…`), required for **Sign in** in debug builds. Release builds use the production instance, `clerk.danlab.dev`, set in `app/build.gradle.kts`.
- `GEMINI_API_KEY`: runs Gemini straight from Google over WebRTC, and is used first.
- `OPENROUTER_API_KEY`: runs the same model, `google/gemini-live-1`, through [OpenRouter](https://openrouter.ai/docs/guides/overview/multimodal/realtime), which is WebSocket only and bills your credit.
- `IOS_WAITLIST_URL`: the page **Join the iOS waitlist** opens.

In the Clerk dashboard, turn on the Native API and the Google connection for each instance. Under **Native applications**, register `com.dandroid.debug` with your debug certificate in development, and `com.dandroid` with the release certificate in production.

Only debug builds carry the two API keys. Signing in doesn’t protect them: anyone with the APK can extract them, so don’t share one. A public release needs a server that checks the Clerk session and hands out short-lived Gemini tokens.

With Gemini, your voice and pictures of your screen go to Google. On the free tier, Google may use them to improve its products. Dash doesn’t send screens that look like they show a payment, password or code, and asks you before Gemini taps things like Send or Delete.

To add another real-time model, implement `LiveModel` (or extend `FunctionCallingModel` for one that calls functions) and add one entry to `LiveProvider`, both in `kernel/service/src/com/dash/control/LiveModel.kt`. `DashPeer` handles screen capture, WebRTC and the microphone.

### Use your own endpoint

Choose **Custom model** on the sign-in screen, or under **•••**. Choose the protocol, enter your base URL and exact model ID, and enter an API key if your endpoint needs one.

| Protocol | Example base URL | Requests |
|---|---|---|
| OpenAI Chat Completions | `https://api.openai.com/v1`, `https://openrouter.ai/api/v1`, or `https://api.deepseek.com` | `POST …/chat/completions`, Bearer API key |
| Anthropic Messages | `https://api.anthropic.com/v1` | `POST …/messages`, `x-api-key` and `anthropic-version` |

Use the provider's documented versioned base path for custom proxies. **Test model** sends a fixed pretend Settings screen and checks whether the endpoint picks the correct control. It never sends your real screen. **Save** switches to Custom model and stores the key encrypted on the phone, not in the APK. A new endpoint or protocol requires its own key. The OpenRouter preset selects `deepseek/deepseek-v4.1-flash-1214`; it needs your OpenRouter key and may incur charges.

Tap **Start** once and say what to do. Dash shows your words, runs the request when you finish speaking, shows the result, then listens for the next one. Follow-ups such as “play the next one” use the app that is open and up to six recent turns. A failed or refused request does not end the session.

- **To stop:** tap **Stop** in Dash, the notification or the Quick Settings tile, or swipe Dash away. The session also ends when the phone locks, a payment app opens, Dash Controls turns off, or you say nothing for 2 minutes while Dash is listening.
- **While music or video plays:** Dash does not listen, so it can’t act on lyrics. Tap the **Paused while music plays** pill, or **Talk now** in the notification, to say one request. It listens by itself again when playback stops.
- **While a request runs:** the microphone is closed. Approval prompts only accept a tap.

Start needs **Dash Controls**, the microphone and on-device speech recognition. While you speak, Dash opens a connection to your endpoint without sending any words. Typed requests and reviewed glasses requests run once, without the microphone.

To type, choose **••• → Type instead**. Ask a question with **Send**. **Dictate to edit first** only fills the editor so you can review the text. Chat shares messages and a short recent conversation with the selected endpoint, not screen text or microphone audio. Conversation stays in memory until the app stops, you clear it, or you save a model configuration. It is not a permanent address book. **Draft email** prepares an editable draft and opens your email app for review; you send it yourself.

Choose **Use phone** to run typed text as a device task. The model can plan up to four steps at once; Dash checks the screen again before each one. It requires **Dash Controls** and also shares readable accessibility text with the endpoint. It shares no screenshots or microphone audio, stops at known private screens, and refuses stale controls. A text-only model cannot see unlabeled graphics. A passing synthetic model test does not guarantee a specific task will succeed.

Use HTTPS on a real network. For Free DuckDuck on this Mac, use the debug APK, keep the phone connected over USB, run `adb reverse tcp:4191 tcp:4191`, then pick **DeepSeek over USB**. It uses the configured ZRO DeepSeek alias over loopback, with no key in the app. The route cannot work off USB unless you configure a reachable HTTPS endpoint. Only use authorized router lanes; if a lane runs out of quota, use a user-owned key or wait for the provider's reset.

## Dan glasses

> Glasses are in testing, and **Connect Dan glasses** is turned off in the app for now.

Install **`dash.apk`** on your phone. Bluetooth, speaker and microphone tests and “Hey Dani” standby work locally. You don’t need a computer, sign-in, phone microphone, Accessibility or screen sharing for these checks.

1. Turn on the glasses and disconnect them from other phones. Don’t pair them as a headset.
2. Open Dash, tap **Next**, then select **Connect Dan glasses** on the **Sign in** screen. Already signed in? Open **More options** on the home screen instead.
3. Tap **Scan nearby**, allow **Nearby devices** and turn on Bluetooth if prompted.
4. Match your glasses by name and Bluetooth address. Tap **Connect** and wait for **Connected**.
5. Tap **Ping** and look for `pong`. Tap **Test tone** and listen for the tone from the glasses.
6. Turn on **Hands-free “Hey Dani”** and wait for **Standby · Say “Hey Dani”**. Speak and watch the **Glasses microphone** level and packet count rise.
7. Say **“Hey Dani”** by itself, then pause. If voice isn’t enabled, a sign-in or setup prompt confirms local detection. No cloud conversation starts.

Turn off hands-free to stop local listening, or tap **Disconnect** to close Bluetooth. Anyone nearby can trigger the wake phrase. It isn’t speaker authentication.

The glasses must support the [Dani-mobile BLE protocol](https://github.com/Dan-Labs-Agi/Dani-mobile/blob/18a035a943e57d3570695e25fc27a2dd6f00a863/apps/mobile/modules/glasses/BLE-PROTOCOL.md) with CTRL, MIC and SPK channels and MTU ≥168. A `Dani-` or `DAN-` name alone doesn’t establish compatibility. The original firmware doesn’t bond; use your own hardware in a trusted setting.

### Talk through the glasses

The Android app sends audio directly to OpenAI Realtime. It doesn’t need a computer, USB cable, gateway or companion app. **Realtime uses separately billed OpenAI API access, not your ChatGPT subscription.** Signing in alone never starts paid voice.

1. Sign in to Dash and select Online mode. In **More options → OpenAI API key**, save your own Realtime-enabled key. The app encrypts it with Android Keystore. Don’t put a shared key in the APK.
2. Open **Connect Dan glasses** and enable **OpenAI Realtime**. Review the audio sharing and billing prompt. Re-enable it if you change accounts or replace the key.
3. Connect your glasses. Tap **Talk** or say **“Hey Dani”** in standby. Wait for **Listening and speaking**, then ask a question. Only the glasses microphone is used.
4. Speak over a reply or briefly press the glasses button to interrupt. Tap **End** or hold the button for 1.5 seconds to stop talking without dropping Bluetooth. After 30 seconds of conversational silence, voice ends automatically.
5. Phone actions require **Review on phone** and your approval. The voice session cannot execute an action on its own.
## Vault and sensitive data

The Vault lets Dash use a saved secret without sending its value to the AI. Vault entries are encrypted on the phone with AES-256-GCM; their encryption key is held by Android Keystore and requires a biometric or device-lock unlock.

```text
AI receives:     type {{vault:home_wifi}}
                         |
                         v
Phone validates the allowed app and field, then asks for an unlock
                         |
                         v
Vault decrypts and fills the secret directly on the phone
```

The model sees only a placeholder and the entry label—not the secret value. It cannot query, browse, download, or decrypt the vault. The real value is resolved only at the moment Dash fills an allowed field in an allowed app. Payment PINs, CVVs, and OTPs cannot be stored in the Vault and must always be entered by you.

This is a deliberately narrow boundary: a local vault does **not** make any data sent to an online AI private. During online sessions, screen and microphone sharing still leave the device as described above. Keep sensitive information out of anything you choose to share; the Vault protects stored secrets by keeping their values out of the model prompt and cloud calls.

Dash retains the Android application ID `com.dandroid` and existing encryption keys so an update signed with the same key preserves Dandroid settings, sign-in, and vault entries. Android may require you to re-enable Dash Controls after the update. An APK signed with a different key cannot update the existing app.

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

Gradle downloads and verifies the Vosk wake model on the first build. To cache it before building offline, run `./gradlew :app:fetchWakeModel` while online. The archive stays in `.gradle/voice/`; the APK includes the model.

For a clean checkout on Windows, open PowerShell at the repository root with JDK 21 and Android SDK 37 configured. Build the debug APK:

```powershell
.\gradlew.bat :app:assembleDebug
```

On macOS or Linux, use `./gradlew` instead of `.\gradlew.bat`. Install `app/build/outputs/apk/debug/app-debug.apk` on an ARM64 Android 13+ phone. No API key is required at build time.
Look for **Dash Dev** and **Dash Controls (Dev)** when testing alongside the release app.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

If a Gemini session goes wrong, debug builds keep a short log of each step (button names and results, never typed text):

```sh
adb shell run-as com.dandroid.debug cat no_backup/steps.log
```

The [device benchmark](docs/benchmark.md) runs locally without a ChatGPT account.

## Release

GitHub Actions builds every release. Get the latest APK from [Releases](https://github.com/rajarshidattapy/Dandroid/releases/latest).

- **CI** (`.github/workflows/ci.yml`) runs on every push and pull request. It runs the runtime tests, builds the debug APK and runs the unit tests.
- **Release** (`.github/workflows/release.yml`) runs on pushes to `master`. Every 3 pushes since the last `v*` tag (`RELEASE_EVERY`), it builds a signed release APK, tags it `v0.2.<versionCode>` and publishes it with release notes. To release right away, use **Actions → Release → Run workflow**.
- The signing key comes from the `DANDROID_KEYSTORE_B64` (base64 PKCS12, alias `dandroid`) and `DANDROID_PASSWORD` repository secrets. Keep a backup of the key: Android only installs an update when it is signed with the same key.
- In the app, **••• → Check for updates** downloads and installs the newest release. Dash also checks every 6 hours and when you open it, and shows a notification when a new version is out.

Release APKs never contain API keys.

## Credits

Dash began as a copy of [Joyride](https://github.com/fundotinc/joyride) by Thomas Dimson and contributors. Its MIT licence is in [`LICENSE-joyride.txt`](LICENSE-joyride.txt).

---
