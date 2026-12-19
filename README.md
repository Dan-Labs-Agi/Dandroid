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

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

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
