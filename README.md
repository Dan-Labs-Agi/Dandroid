# Dandroid

Best mobile use agent on phone, powered by Lenskart glasses.

You’ll also need an ARM64 phone running **Android 13 or later**.




## How to use

1. Open Dandroid and tap **Next**.
2. Sign in.
3. Tap **Enable app access**, then turn on **Dandroid Controls** in Android’s Accessibility settings.
4. Tap **Start**.



To add a home screen widget, open the **•••** menu and choose **Add Widget to Home**. Tap the Dandroid mascot in the widget to start a session. The widget stays empty until the session ends and the mascot returns.

During a session, Dandroid shares your screen and microphone audio with OpenAI. Return to Dandroid and tap **Stop** to end sharing. Sessions end automatically after 10 minutes.

## Dan glasses

Install **`dandroid.apk`** on your phone. Bluetooth, speaker and microphone tests and “Hey Dani” standby work locally. You don’t need a computer, sign-in, phone microphone, Accessibility or screen sharing for these checks.

1. Turn on the glasses and disconnect them from other phones. Don’t pair them as a headset.
2. Open Dandroid, tap **Next**, then select **Connect Dan glasses** on the **Sign in** screen. Already signed in? Open **More options** on the home screen instead.
3. Tap **Scan nearby**, allow **Nearby devices** and turn on Bluetooth if prompted.
4. Match your glasses by name and Bluetooth address. Tap **Connect** and wait for **Connected**.
5. Tap **Ping** and look for `pong`. Tap **Test tone** and listen for the tone from the glasses.
6. Turn on **Hands-free “Hey Dani”** and wait for **Standby · Say “Hey Dani”**. Speak and watch the **Glasses microphone** level and packet count rise.
7. Say **“Hey Dani”** by itself, then pause. Without voice pairing, a sign-in or pairing prompt means the phone detected the phrase locally. No cloud conversation starts.

Turn off hands-free to stop local listening, or tap **Disconnect** to close Bluetooth. Anyone nearby can trigger the wake phrase. It isn’t speaker authentication.

The glasses must support the [Dani-mobile BLE protocol](https://github.com/Dan-Labs-Agi/Dani-mobile/blob/18a035a943e57d3570695e25fc27a2dd6f00a863/apps/mobile/modules/glasses/BLE-PROTOCOL.md) with CTRL, MIC and SPK channels and MTU ≥168. A `Dani-` or `DAN-` name alone doesn’t establish compatibility. The original firmware doesn’t bond; use your own hardware in a trusted setting.

### Optional: live ChatGPT voice over USB

Live voice requires a trusted Mac running the voice gateway and the official Codex CLI. Neither is in the APK. Sign in to ChatGPT separately in Dandroid and in Codex on the Mac. Signing in to Dandroid doesn’t authorize Codex.

Install Node 24+ and Android Platform Tools on the Mac. Connect the phone over USB and authorize USB debugging. Open Terminal at the root of the Dandroid source matching your APK (the directory containing `gradlew` and `voice/`):

```sh
cd voice
npm ci --ignore-scripts
./node_modules/.bin/codex login status
```

If Codex isn’t signed in with ChatGPT, run `./node_modules/.bin/codex login` and choose ChatGPT. In the same terminal, generate a private pairing code, copy it to the Mac clipboard and start the gateway:

```sh
unset DANDROID_VOICE_MODEL
export DANDROID_VOICE_TOKEN="dan_$(node -p 'require("node:crypto").randomBytes(32).toString("base64url")')"
printf %s "$DANDROID_VOICE_TOKEN" | pbcopy
adb reverse tcp:8791 tcp:8791
npm start
```

On the phone, open **Connect Dan glasses → Pair OpenAI voice**. Transfer only the `dan_` code privately, tap **Save**, then clear both clipboards. Never enter an API key or ChatGPT credentials in the pairing field.

Keep the Mac awake, the gateway running and USB connected. Repeat `adb reverse tcp:8791 tcp:8791` after reconnecting. To revoke a code, stop the gateway, generate a new code, restart and use **Change pairing code**.

- Tap **Talk** or say **“Hey Dani”** in standby. Wait for **Listening and speaking** before asking your question. The phone microphone never substitutes for the glasses.
- Tap **End** or long-press the glasses to close cloud voice without dropping Bluetooth. A call also ends after 30 seconds of conversational silence.
- For a proposed phone action, tap **Review on phone**, check the exact request and tap **Continue** only if you approve. Dandroid Controls and Android screen-sharing consent still apply.

The default `chatgpt-realtime` mode uses Codex without an API key. Account limits apply. There’s no automatic fallback to paid API voice. For separately billed API voice, supply `OPENAI_API_KEY` through your Mac’s secret manager and explicitly select a model your project can access, for example `DANDROID_VOICE_MODEL=gpt-realtime npm start`.

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

Gradle downloads and verifies the Vosk wake model on the first build. To cache it before building offline, run `./gradlew :app:fetchWakeModel` while online. The archive stays in `.gradle/voice/`; the APK includes the model.

For a debug build, run `./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.
Look for **Dandroid Dev** and **Dandroid Controls (Dev)** when testing alongside the release app.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

The [device benchmark](docs/benchmark.md) runs locally without a ChatGPT account.

## Release

Bump `versionCode` and `versionName` in `app/build.gradle.kts`. Point `DANDROID_KEY_DIR` (default `~/.local/share/dandroid`) at the original `release.p12` (alias `dandroid`) and its one-line `password` file.

Run `./scripts/release.sh` to test, sign, and verify. Attach `dandroid.apk` and `dandroid.apk.sha256` from `app/build/outputs/apk/release/` to a private GitHub Release.

---
