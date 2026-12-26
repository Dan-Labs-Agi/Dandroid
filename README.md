<p align="center">
  <img src="assets/banner.png" alt="Dash" width="100%" />
</p>

## How to use

1. Open Dash and tap **Next**.
2. Choose **Custom model** and enter your endpoint (see [Use your own endpoint](#use-your-own-endpoint)), or sign in. Google sign-in only works in a build that has a Clerk key (see [Choose a model](#choose-a-model)).
3. Tap **Enable app access**, then turn on **Dash Controls** in Android’s Accessibility settings.
4. Tap **Start**.

If you installed the APK yourself, Android 13 and later may grey out **Dash Controls** and say the setting is restricted. To allow it:

1. Tap **Dash Controls** once, so Android shows the restricted setting message. Tap **OK**.
2. Open **Settings → Apps → Dash** (the App info page). In Dash, **Open App info** takes you there.
3. Tap **⋮** in the top right corner and choose **Allow restricted settings**. Confirm with your screen lock.
4. Go back to **Settings → Accessibility → Dash Controls** and turn it on.

The **⋮** menu only appears after step 1. An install with `adb install` is not restricted, so you can skip these steps.


To add a home screen widget, open the **•••** menu and choose **Add Widget to Home**. Tap the Dash mascot in the widget to start a session. The widget stays empty until the session ends and the mascot returns.

During a session, Dash shares your screen and microphone audio with OpenAI. Return to Dash and tap **Stop** to end sharing. Sessions end automatically after 10 minutes.

### Choose a model

Dash can run voice sessions with **ChatGPT** (**Sign in with OpenAI**, requires Skydive access) or **Gemini Live** (**Sign in**, with a Google account). **Custom model** can chat, draft email, and run phone tasks without either account. Switch when no session is running under **••• → Model**.

Google sign-in uses [Clerk](https://clerk.com/docs/android/getting-started/quickstart). The build reads these from a `.env` file at the repository root, or from environment variables of the same name. The file is gitignored and there is no example file: create it yourself, one `NAME=value` per line. All of them are optional. The build succeeds without `.env`, and a missing key only turns off its feature. Rebuild after a change.

| Name | Needed for | Required |
|---|---|---|
| `CLERK_PUBLISHABLE_KEY` | **Sign in** with Google in debug builds. Use the development key (`pk_test_…`). Without it, sign-in says it isn’t set up. Release builds ignore it and use the production instance, `clerk.danlab.dev`, set in `app/build.gradle.kts`. | Optional |
| `GEMINI_API_KEY` | Gemini straight from Google over WebRTC. It is used first. | Optional |
| `OPENROUTER_API_KEY` | The same model, `google/gemini-live-1`, through [OpenRouter](https://openrouter.ai/docs/guides/overview/multimodal/realtime), which is WebSocket only and bills your credit. | Optional |
| `FIREWORKS_API_KEY` | On first launch, a debug build saves a Fireworks DeepSeek endpoint and selects **Custom model**, so there is nothing to type. Without it, set up Custom model by hand. | Optional |
| `FISHAUDIO_API_KEY` | Fish Audio speech for the glasses. Without it, that speech is off. | Optional |
| `IOS_WAITLIST_URL` | The page **Join the iOS waitlist** opens. Read by debug and release builds. | Optional |

In the Clerk dashboard, turn on the Native API and the Google connection for each instance. Under **Native applications**, register `com.dandroid.debug` with your debug certificate in development, and `com.dandroid` with the release certificate in production.

Only debug builds carry the four API keys (Gemini, OpenRouter, Fireworks and Fish Audio). Signing in doesn’t protect them: anyone with the APK can extract them, so don’t share one. A public release needs a server that checks the Clerk session and hands out short-lived Gemini tokens.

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

- **To stop:** tap **Stop** in Dash, the notification or the Quick Settings tile, or swipe Dash away. The session also ends when the phone locks, a payment app opens or Dash Controls turns off. After 2 minutes of silence it waits for “Hey Dani” only, for 30 more minutes, then ends.
- **Languages:** Dash listens in English (India) when the phone is set to English and that model is installed, otherwise in the phone’s language, and asks Android to download the English (India), Hindi and Kannada models if the phone supports them. On Android 14 and later it detects and switches between the installed languages, such as English, Hindi and Kannada.
- **Voice with a Sarvam key (debug builds, `SARVAM_API_KEY` in `.env`):** after **Start**, begin each command with “Hey Dani”. The wake word is heard on the phone; the audio that follows it goes to [Sarvam](https://www.sarvam.ai) to be written down, in English, Hindi, Kannada or a mix. Saying “Hey Dani” while it works stops the task at once, and so does the volume-down button. Without a key, Dash uses the phone’s recognizer as described here.
- **Payment apps:** when a listed or UPI payment or banking app comes to the front, Dash ends the session and switches **Dash Controls** off, and leaves a notification to turn it on again. Once it is back on, a voice session that the payment interrupted listens again for “Hey Dani”, if you were away for less than 15 minutes; if Android refuses the microphone, a notification asks for a tap. To have it come back by itself once you leave the payment app, grant this once from a computer (`<applicationId>` is `com.dandroid`, or `com.dandroid.debug` for Dash Dev), and allow Dash under **Usage access** in Android’s settings:

  ```sh
  adb shell pm grant <applicationId> android.permission.WRITE_SECURE_SETTINGS
  ```

  Without both, or if Dash can’t tell that you have left, you turn it on from the notification.
- **Memory:** a custom model keeps your phone requests on the phone, and sends recent and related ones to your endpoint with a new request. It also remembers lasting preferences and facts you state about yourself, keeps them on the phone, and sends them to your endpoint with later requests; passwords, codes and long numbers are not kept. Ask it to forget one, or use **Clear conversation** or **Clear what Dash learned** to delete everything.
- **Pictures (off by default):** the menu option **Let Dash send pictures of your screen to the model when it needs to see** lets it read screens that have no text. Dash asks you before every tap it places on a picture.
- **While music or video plays:** Dash does not listen, so it can’t act on lyrics. Tap the **Paused while music plays** pill, or **Talk now** in the notification, to say one request. It listens by itself again when playback stops.
- **While a request runs:** the microphone is closed. Approval prompts only accept a tap.

Start needs **Dash Controls**, the microphone and on-device speech recognition. While you speak, Dash opens a connection to your endpoint without sending any words. Typed requests and reviewed glasses requests run once, without the microphone.

To type, choose **••• → Type instead**. Ask a question with **Send**. **Dictate to edit first** only fills the editor so you can review the text. Chat shares messages and a short recent conversation with the selected endpoint, not screen text or microphone audio. Conversation stays in memory until the app stops, you clear it, or you save a model configuration. It is not a permanent address book. **Draft email** prepares an editable draft and opens your email app for review; you send it yourself.

Choose **Use phone** to run typed text as a device task. The model can plan up to four steps at once; Dash checks the screen again before each one. It requires **Dash Controls** and also shares readable accessibility text with the endpoint. In one app, and only after you tick **Send pictures of the screen in Subway Surfers** in the **•••** menu, it also sends a picture of that app's screen when the screen has nothing readable (Android 14 or later); pictures are never taken on a locked, private or payment screen and are not stored. Otherwise it shares no screenshots or microphone audio, stops at known private screens, and refuses stale controls. A text-only model cannot see unlabeled graphics. A passing synthetic model test does not guarantee a specific task will succeed.

Use HTTPS on a real network. For Free DuckDuck on this Mac, use the debug APK, keep the phone connected over USB, run `adb reverse tcp:4191 tcp:4191`, then pick **DeepSeek over USB**. It uses the configured ZRO DeepSeek alias over loopback, with no key in the app. The route cannot work off USB unless you configure a reachable HTTPS endpoint. Only use authorized router lanes; if a lane runs out of quota, use a user-owned key or wait for the provider's reset.

## Dan glasses

> Glasses are in testing, and **Connect Dan glasses** is turned off in the app for now.

Install the Dash APK on your phone. Bluetooth, speaker and microphone tests and “Hey Dani” standby work locally. You don’t need a computer, sign-in, phone microphone, Accessibility or screen sharing for these checks.

1. Turn on the glasses and disconnect them from other phones. Don’t pair them as a headset.
2. Open Dash, tap **Next**, then select **Connect Dan glasses** on the **Sign in** screen. Already signed in? Open **More options** on the home screen instead.
3. Tap **Scan nearby**, allow **Nearby devices** and turn on Bluetooth if prompted.
4. Match your glasses by name and Bluetooth address. Tap **Connect** and wait for **Connected**.
5. Tap **Ping** and look for `pong`. Tap **Test tone** and listen for the tone from the glasses.
6. Turn on **Hands-free “Hey Dani”** and wait for **Standby · Say “Hey Dani”**. Speak and watch the **Glasses microphone** level and packet count rise.
7. Say **“Hey Dani”** by itself, then pause. If voice isn’t enabled, a sign-in or setup prompt confirms local detection. No cloud conversation starts.

Turn off hands-free to stop local listening, or tap **Disconnect** to close Bluetooth. Anyone nearby can trigger the wake phrase. It isn’t speaker authentication.

The glasses must support the Dani-mobile BLE protocol with CTRL, MIC and SPK channels and MTU ≥168. A `Dani-` or `DAN-` name alone doesn’t establish compatibility. The original firmware doesn’t bond; use your own hardware in a trusted setting.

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

### Build and install

You need an ARM64 phone with Android 13 or later, USB debugging turned on, and `adb` from the Android SDK Platform-Tools.

1. Install JDK 21 and the Android SDK (Platform 37, Build Tools 37.0.0 or 36.0.0, Platform-Tools). Accept the SDK licences, in Android Studio’s SDK Manager or with `sdkmanager --licenses`.
2. Set `JAVA_HOME` to the JDK and `ANDROID_HOME` to the SDK.
3. Clone the repository and open a terminal at its root. On Windows, use PowerShell.

   ```sh
   git clone https://github.com/Dan-Labs-Agi/Dash.git
   cd Dash
   ```

4. Optional: create `.env` with the keys from [Choose a model](#choose-a-model). No API key is required at build time.
5. Build the debug APK. The first build downloads Gradle, the dependencies and the wake model, and can take 15 minutes.

   macOS or Linux:

   ```sh
   ./gradlew :app:assembleDebug
   ```

   Windows:

   ```powershell
   .\gradlew.bat :app:assembleDebug
   ```

6. Connect the phone over USB and install the APK. The command is the same on every system.

   ```sh
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

7. Open **Dash Dev** on the phone and tap **Next**.
8. Choose **Custom model** and enter your endpoint, or sign in if you set `CLERK_PUBLISHABLE_KEY`.
9. Tap **Enable app access** and turn on **Dash Controls (Dev)**. If Android says the setting is restricted, follow the steps in [How to use](#how-to-use).
10. Tap **Start**.

The debug app installs as **Dash Dev** with **Dash Controls (Dev)**, next to the release app. On macOS or Linux, `scripts/install-dev.sh` runs steps 5 and 6, turns on Dash Controls (Dev) through `adb` and opens the app.

Some phones, vivo among them, force-stop background apps, and that turns Dash Controls off. Turn it on again if **Start** asks for it.

### Test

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

GitHub Actions builds every release. Get the latest APK, named `Dash-v0.2.<versionCode>.apk`, from [Releases](https://github.com/Dan-Labs-Agi/Dash/releases/latest).

- **CI** (`.github/workflows/ci.yml`) runs on every push and pull request. It runs the runtime tests, builds the debug APK and runs the unit tests.
- **Release** (`.github/workflows/release.yml`) runs on pushes to `master`. Every 3 pushes since the last `v*` tag (`RELEASE_EVERY`), it builds a signed release APK, tags it `v0.2.<versionCode>` and publishes it with release notes. To release right away, use **Actions → Release → Run workflow**.
- The signing key comes from the `DANDROID_KEYSTORE_B64` (base64 PKCS12, alias `dandroid`) and `DANDROID_PASSWORD` repository secrets. Keep a backup of the key: Android only installs an update when it is signed with the same key.
- In the app, **••• → Check for updates** downloads and installs the newest release. Dash also checks every 6 hours and when you open it, and shows a notification when a new version is out.

Release APKs never contain API keys.

## Credits

Dash began as a copy of [Joyride](https://github.com/fundotinc/joyride) by Thomas Dimson and contributors. Its MIT licence is in [`LICENSE-joyride.txt`](LICENSE-joyride.txt).

---
