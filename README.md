<p align="center">
  <img src="assets/banner.png" alt="Dash" width="100%" />
</p>

Dash is an Android app that uses your phone for you. Say or type what you want, and it opens apps, taps, scrolls and types until it is done. A cloud model that you choose decides each step; Dash checks the step on the phone and carries it out through Android’s Accessibility service.

It needs an ARM64 phone with Android 13 or later. Dash is not affiliated with OpenAI or Google.

## How to use

1. Install the latest APK from [Releases](https://github.com/Dan-Labs-Agi/Dash/releases/latest), open Dash and tap **Next**.
2. Choose **Custom model** and enter your endpoint, or sign in. See [Choose a model](#choose-a-model).
3. Tap **Enable app access**, then turn on **Dash Controls** in Android’s Accessibility settings.
4. Tap **Start** and say what to do.

If **Dash Controls** is greyed out, Android has restricted it because the APK did not come from a store:

1. Tap **Dash Controls** once, so that Android shows the restricted setting message. Tap **OK**.
2. Open **Settings → Apps → Dash**. In Dash, **Open App info** takes you there.
3. Tap **⋮** in the top right corner and choose **Allow restricted settings**. The menu only appears after step 1. Confirm with your screen lock.
4. Go back to **Settings → Accessibility → Dash Controls** and turn it on.

An install with `adb install` is not restricted. Some phones, vivo among them, force-stop background apps, which turns Dash Controls off; turn it on again if **Start** asks for it.

The **•••** menu can add a Home screen widget and a Quick Settings tile, both of which start a session.

**To stop:** tap **Stop** in Dash, tap the notification or the Quick Settings tile, or swipe Dash away. With a custom model, volume down stops the running request.

### Choose a model

Switch under **••• → Model** when no session is running.

| Model | What it needs |
|---|---|
| **Custom model** | Your own endpoint, or a DeepSeek or OpenRouter key. The only choice without a sign-in. |
| **ChatGPT** | **Sign in with OpenAI**, and access to Skydive: ChatGPT Pro in supported regions outside the EU, Switzerland and the UK. |
| **Gemini Live** | A debug build with a Gemini or OpenRouter key, and **Sign in** with Google. Release builds carry no key. |

ChatGPT and Gemini sessions share the screen and end after 10 minutes. If the phone locks, they pause phone control but keep listening until you unlock.

For a custom model, choose the protocol and enter the base URL, the exact model ID and, if the endpoint needs one, an API key. For a proxy, use its documented versioned base path.

| Protocol | Example base URL | Requests |
|---|---|---|
| OpenAI Chat Completions | `https://api.openai.com/v1`, `https://openrouter.ai/api/v1` or `https://api.deepseek.com` | `POST …/chat/completions`, Bearer API key |
| Anthropic Messages | `https://api.anthropic.com/v1` | `POST …/messages`, `x-api-key` and `anthropic-version` |

**Test model** sends a made-up Settings screen, never your real one, and checks that the model picks the right control. A pass does not guarantee that a real task will succeed. A new endpoint or protocol needs its own key. The OpenRouter preset uses `deepseek/deepseek-v4.1-flash-1214`. Your provider may charge you.

### Type instead

With a custom model, **••• → Type instead** opens a text box:

- **Use phone** runs the text as a phone task, once, without the microphone.
- **Send** asks a question.
- **Draft email** prepares a draft and opens your email app. You send it yourself.
- **Dictate to edit first** only fills the box, so that you can check the words.

### What Dash leaves to you

With a custom model or Gemini, Dash checks every step on the phone:

- It never taps Pay or enters a payment PIN.
- It deletes, installs, calls or shares only when your request asks for it. A custom model never stops to ask: what you did not ask for, it leaves out. With Gemini, a prompt asks you first.
- With a custom model, buying is always left to you.
- A custom model can never press Send, Post or Submit. Gemini can, after you say yes.
- It refuses a step if the screen has changed since the model saw it.
- A custom model stops at a screen that shows a password, a code or a payment. Gemini is not shown it, and can only leave it.

ChatGPT sends its own commands, and these checks do not cover them. The rule for [payment apps](#payment-apps) applies to every model.

A custom model reads the names of the controls, so it cannot see graphics without a label. If you tick **Let Dash send pictures of your screen to the model when it needs to see** in the **•••** menu (off by default, Android 14 or later), it can. It does not tap a picture of a screen that mentions money.

## Voice and wake word

This section is about a custom model, which works through one request after another until you stop it. With ChatGPT or Gemini, you simply talk during the session.

The wake word is **“Hey Dani”**. Anyone nearby can say it: it does not check who is speaking. How Dash hears you depends on the build:

- **The phone’s own speech recognition**, in every release build. After **Start**, just talk. Dash listens again after each request. After 2 minutes of silence it waits for “Hey Dani” only, and after 30 more minutes it ends the session.
  - *Languages:* English (India) when the phone is set to English and that model is installed, otherwise the phone’s language. Dash asks Android to download the English (India), Hindi and Kannada models if the phone supports them. On Android 14 and later it switches between the installed languages by itself.
  - *Music or video:* Dash does not listen while it plays, so it cannot act on lyrics. Tap **Talk now** in the notification to say one request.
- **[Sarvam](https://www.sarvam.ai)**, in debug builds with a `SARVAM_API_KEY`. The first request after **Start** needs no wake word; begin each later one with “Hey Dani”. The phone hears the wake word itself, and Sarvam writes down what follows, in English, Hindi, Kannada or a mix. Music pauses while you speak. With a `FISHAUDIO_API_KEY` too, [Fish Audio](https://fish.audio) writes down the same sound, and the custom model works out which version is right. A debug build keeps the last 100 recordings of what you said to Dash in its private storage on the phone, to measure recognition. After 30 minutes without a request, the session ends.

Saying “Hey Dani” while a request runs stops it. Go on talking to correct it or ask for something else. A failed or refused request does not end the session. Locking the phone or turning Dash Controls off does.

### Dan glasses

> The glasses are in testing, and **Connect Dan glasses** is turned off in the menu for now.

Dash can use Dani glasses over Bluetooth, as microphone and speaker, without a computer. They must support the Dani-mobile BLE protocol, with CTRL, MIC and SPK channels and an MTU of at least 168; a `Dani-` or `DAN-` name alone does not mean that they do. The original firmware does not bond, so use your own glasses in a place you trust. “Hey Dani” is detected on the phone. A conversation uses OpenAI Realtime or Gemini Live with your own API key, which is billed separately from a ChatGPT subscription, and only after you enable it. Phone tasks from such a conversation need your approval on the phone. In a debug build with a Fish Audio key, connected glasses listen all the time instead, and with ChatGPT or Gemini a spoken task starts without that approval.

### Music and drawing

“Pause”, “play”, “next song” and “previous song” work at once, without opening the player. Ask Dash to draw something and it draws it over the screen for 30 seconds.

## Payment apps

When a payment or banking app from Dash’s list, or any other app that takes UPI payments, comes to the front, Dash ends the session, switches **Dash Controls** off and leaves a notification to turn it on again. WhatsApp, Truecaller and Amazon also take UPI payments but do not trigger this, because you mostly use them for other things.

Once Dash Controls is back on, a voice session that the payment ended waits for “Hey Dani” again, if you were away for less than 15 minutes. If Android refuses the microphone, a notification asks for a tap.

To have Dash Controls come back by itself when you leave the payment app, allow Dash under **Usage access** in Android’s settings, and grant this once from a computer (`<applicationId>` is `com.dandroid`, or `com.dandroid.debug` for Dash Dev):

```sh
adb shell pm grant <applicationId> android.permission.WRITE_SECURE_SETTINGS
```

Without both, if the payment takes more than 10 minutes, or if Dash can’t tell that you have left, you turn it on from the notification. While it waits, Dash learns only which app is in front, never what is on the screen.

## Privacy

There is no offline mode: a cloud model decides the steps. What leaves the phone depends on what you use:

| You use | What leaves the phone | Goes to |
|---|---|---|
| **Custom model** | Your request as text, recent and related earlier requests, what Dash remembers about you, the names of similar apps when it can’t find the one you named, and the readable text of the screen it is working on. Pictures of the app’s window only if you turned them on. Never microphone audio. | Your endpoint |
| **ChatGPT** | Live video of the whole screen, and the microphone in a voice session. Dash does **not** hide private screens from this video. | OpenAI |
| **Gemini Live** | Pictures of the screen, about one a second, the names of the buttons, and the microphone in a voice session. | Google, or OpenRouter and Google |
| **Sarvam speech** | The audio after **Start** or “Hey Dani” until you stop talking, 1.5 seconds from before the wake word, and the names of up to 60 installed apps so that it can spell them. | Sarvam |
| **Fish Audio speech** | The same audio and app names, when a `FISHAUDIO_API_KEY` is built in. | Fish Audio |
| **Glasses** | Glasses audio during a conversation. In a debug build with a Fish Audio key, whatever is said to connected glasses, without a wake word. | OpenAI, Google or Fish Audio |
| **Google sign-in** | Your Google account sign-in. | Clerk and Google |
| **Updates** (release builds) | A check for a new version. | GitHub |

- Screens that look like they show a payment, password or code are not sent to a custom model or to Gemini. The check can miss one, so keep sensitive information off the screen during a session.
- On Gemini’s free tier, Google may use your voice and pictures to improve its products.
- While you speak to a custom model, Dash opens a connection to your endpoint without sending any words.
- Pictures of the screen are not stored on the phone.
- Endpoint keys, API keys and the ChatGPT sign-in are stored encrypted on the phone, and Dash’s data is left out of Android backups.

**What Dash remembers.** With a custom model, Dash keeps your phone requests, the lasting facts and preferences you state about yourself, and the steps that worked before. They stay on the phone and go only to the endpoint they were learned with. Dash does not keep a request that looks like it holds a password or code, or a fact with a long number. Ask it to forget a fact, use **Clear conversation** to delete the requests and facts, or **Clear what Dash learned** to delete everything. Saving a new model configuration also deletes everything. Clearing does not delete your provider’s copy. Chat messages are kept only while the app runs.

**Debug builds** also keep a log on the phone of what was heard, asked and done. Release builds write none.

### Vault

**••• → Vault** stores secrets such as a Wi-Fi password, encrypted with AES-256-GCM. The key is held by Android Keystore and needs your fingerprint, face or screen lock. Payment PINs, CVVs and OTPs cannot be stored; you always enter those yourself.

A model never receives a stored value. It could only name an entry, as `{{vault:home_wifi}}`, and the phone would type the value into a focused field of an app you allowed for it. In this version no model is told which entries exist, and custom models may not use them. The vault protects only what is stored in it: it does not make anything else on your screen private.

## Build

You need JDK 21, the Android SDK (Platform 37, Build Tools 37.0.0 or 36.0.0, Platform-Tools) with its licences accepted, and Node 24 or later for the runtime tests. Set `JAVA_HOME` and `ANDROID_HOME`.

```sh
git clone https://github.com/Dan-Labs-Agi/Dash.git
cd Dash
./gradlew :app:assembleDebug        # Windows: .\gradlew.bat :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The first build downloads Gradle, the dependencies and the Vosk wake word model, and can take 15 minutes. To build offline later, run `./gradlew :app:fetchWakeModel` once while online; the model stays in `.gradle/voice/`.

The debug app installs as **Dash Dev**, with **Dash Controls (Dev)**, next to the release app. On macOS or Linux, `scripts/install-dev.sh` builds and installs it, turns on its Dash Controls through `adb` and opens it.

### Keys

All keys are optional: a missing one only turns off its feature. The build reads them from environment variables or from a gitignored `.env` file at the repository root, one `NAME=value` per line. Rebuild after a change.

| Name | What it does |
|---|---|
| `CLERK_PUBLISHABLE_KEY` | Google sign-in in debug builds. Use the development key (`pk_test_…`). Release builds use the production instance, `clerk.danlab.dev`, set in `app/build.gradle.kts`. |
| `GEMINI_API_KEY` | Gemini Live straight from Google over WebRTC. Used before OpenRouter. |
| `OPENROUTER_API_KEY` | The same model, `google/gemini-live-1`, through [OpenRouter](https://openrouter.ai/docs/guides/overview/multimodal/realtime) over WebSocket. Bills your credit. |
| `FIREWORKS_API_KEY` | On first launch, saves a Fireworks DeepSeek endpoint and selects **Custom model**. |
| `SARVAM_API_KEY` | Speech recognition by Sarvam. |
| `FISHAUDIO_API_KEY` | Fish Audio speech for the glasses. |
| `IOS_WAITLIST_URL` | The page that **Join the iOS waitlist** opens, in debug and release builds. |

**Don’t share a debug APK.** It carries the five API keys (all but the first and last row), and anyone who has it can extract them; signing in does not protect them. A public build with Gemini needs a server that checks the Clerk session and hands out short-lived tokens.

In the [Clerk](https://clerk.com/docs/android/getting-started/quickstart) dashboard, turn on the Native API and the Google connection for each instance. Under **Native applications**, register `com.dandroid.debug` with your debug certificate in development, and `com.dandroid` with the release certificate in production.

To use a Free DuckDuck router on your computer, keep a debug build connected over USB, run `adb reverse tcp:4191 tcp:4191` and choose **DeepSeek over USB**. It works only over USB and stores no key in the app. Use only router lanes you are authorized to use. Any other endpoint needs HTTPS.

To add a real-time model, implement `LiveModel`, or extend `FunctionCallingModel` for one that calls functions, and add an entry to `LiveProvider`, both in `kernel/service/src/com/dash/control/`. `DashPeer` handles screen capture, WebRTC and the microphone.

### Test

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

`scripts/gauntlet/` runs whole tasks on an emulator, against the test screens in `fixture/`: build both debug apps, start it with `scripts/gauntlet/emu.sh`, then run `scripts/gauntlet/run.py`. It makes real model calls. The [screen video benchmark](docs/benchmark.md) runs on a phone without a ChatGPT account.

To see why a session went wrong in a debug build:

```sh
adb shell run-as com.dandroid.debug cat no_backup/steps.log       # each step, never typed text
adb shell run-as com.dandroid.debug cat no_backup/session.jsonl   # custom model: words heard, replies, actions
```

## Release

GitHub Actions builds the releases:

- **CI** (`.github/workflows/ci.yml`) runs the runtime tests, builds the debug APK and runs the unit tests, on every pull request and every push to `master`.
- **Release** (`.github/workflows/release.yml`) runs on pushes to `master`. On every third push since the last release (`RELEASE_EVERY`), it tests, builds a signed APK and publishes it as `v0.2.<versionCode>`, with the APK named `Dash-v0.2.<versionCode>.apk`. To release right away, use **Actions → Release → Run workflow**.

The signing key comes from the repository secrets `DANDROID_KEYSTORE_B64` (a base64 PKCS12 file, alias `dandroid`) and `DANDROID_PASSWORD`. `scripts/release.sh` builds, tests and checks a signed APK on your own computer instead, with `release.p12` and `password` from `~/.local/share/dandroid` or `DANDROID_KEY_DIR`.

**Keep a backup of the signing key, and keep the application ID `com.dandroid`.** Android installs an update only when both match, and only then do settings, sign-ins and vault entries survive. Android may ask people to turn Dash Controls on again after an update.

In the app, **••• → Check for updates** downloads and installs the newest release. Dash also checks every 6 hours and when you open it, and shows a notification when there is one. Release APKs never contain API keys.

## Licence

Dash began as a copy of [Joyride](https://github.com/fundotinc/joyride) by Thomas Dimson and contributors. Its MIT licence is in [`LICENSE-joyride.txt`](LICENSE-joyride.txt) and stays with the files that came from it. The licences of the bundled speech libraries are in [`app/src/main/assets/licenses`](app/src/main/assets/licenses).
