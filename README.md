# Moonshot Native Assistant

Offline Android 13+ test app for arm64 devices. The goal is to prove wake-word detection, windowless assistant activation and audio-only replies on a locked Redmi. Builds run on GitHub Actions.

## Phone test

1. Download **Moonshot-Native-Assistant.apk** from a successful Actions run. Open the downloaded APK and keep Play Protect enabled. If it blocks installation, capture the exact warning and note the run number.
2. Open Moonshot Assistant, select it as your default assistant, and grant microphone and notification permissions. If the role picker is missing, use Android **Settings → Apps → Default apps → Digital assistant app**. MIUI may put this under **Manage apps → ⋮ → Default apps → Assist & voice input**.
3. Select **Hey Jarvis** at **0.97** and tap **Start listening**. Listen for “I heard you” after saying “Hey Jarvis, test one” with the screen on.
4. Lock the phone, confirm the screen is dark, and wait 30 seconds. Say “Hey Jarvis, test two” without pausing between the wake word and “test two”. Check that the reply is audible and the screen stays dark. Say a third phrase to test re-arming. Repeat after leaving the phone locked for several minutes.
5. Unlock, tap **Copy diagnostics**, and listen to **Replay last captured phrase** to check the first words. Tap **Stop listening** after replaying. Stopping clears the in-memory capture. The replay itself could be picked up by the microphone, so repeat the capture afterward if needed.

The diagnostic report should show microphone heartbeat, wake detection, assistant session, playback and re-arming. Locked-screen entries should read `locked=true interactive=false display=OFF`. MIUI can suspend foreground services or restrict keyguard sessions. These observations come from the physical phone test.

## Hey Phoenix

Download [the original reviewed model](https://raw.githubusercontent.com/snowmirage/phoenix-wake-word/2c3b0cad6cbb399b100eb74a2754ef3258d153f7/hey_phoenix.tflite) to the phone. Tap **Import Hey Phoenix .tflite** and choose that file. The import checks the reviewed SHA-256 and verifies that Android can instantiate and feed the model. The source repository describes the model as for personal use, so the APK redistributes only the licensed Jarvis model. Phoenix uses the 0.95 cutoff from the [published JSON](https://github.com/snowmirage/phoenix-wake-word/blob/2c3b0cad6cbb399b100eb74a2754ef3258d153f7/hey_phoenix.json).

Stop listening before switching models or changing thresholds. Settings persist separately for each model. Lower the cutoff to accept less confident detections and test for false wakes. Use Jarvis at 0.97 as the baseline.

Both files use schema 3 and return a single uint8 score. Their int8 input tensors have 40 features per frame, with a three-frame stride for Jarvis and two for Phoenix. The Home Assistant engine reads the stride from the model. Phoenix additionally needs SplitV, which this engine already registers.

## Architecture

The selected Android VoiceInteractionService owns a microphone foreground service and a partial CPU wake lock while listening. WakeCapture feeds one continuous 16 kHz mono PCM stream into microWakeWord. Upon detection it preserves up to two seconds of pre-roll and follows the same stream through the command, ending after detected speech and roughly 700 milliseconds of silence or after four seconds. The simple amplitude-based silence detector is approximate. AssistantSessionService creates a VoiceInteractionSession with its UI disabled. Once the session is visible to Android and capture completes, ReplyAudio plays the prerecorded WAV; the microphone worker then resets detection. The latest capture is retained in RAM for manual verification.

The APK has no Internet permission. The OS can show its own microphone indicator. Holding the CPU awake while listening may increase battery usage. Each Actions run uses a new disposable test signing key. To install from a different run, uninstall the earlier build first.

## Third-party sources

- The unmodified C++ microWakeWord module is from [Home Assistant Android at 3644746](https://github.com/home-assistant/android/tree/36447460c8f8635345a95f88964b346dc87d40a7/microwakeword), under Apache 2.0. Its registered JNI class name is preserved. The default-assistant service and recording flow served as references, with newly written Java code for windowless activation and continuous capture.
- The Hey Jarvis v2 model and configuration are from [ESPHome’s model collection at 40ff33f](https://github.com/esphome/micro-wake-word-models/tree/40ff33f57f8fc6ad71a75ef085abbf742495b225/models/v2), under Apache 2.0. The APK includes the model collection’s notice.
- The engine fetches checksum-pinned kissfft, TensorFlow Lite Micro, FlatBuffers, gemmlowp and ruy sources. The APK includes their licenses in `assets/licenses`.
- The response fixture is a WAV created with Windows speech synthesis at development time. It plays as ordinary audio on Android.
