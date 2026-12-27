# Android application source

The Android app packages the same learning web frontend, launches the Python service with Chaquopy, and provides foreground media playback.

## Build prerequisites

- JDK 17
- Android SDK 36 and a compatible Android Studio installation
- Android Gradle Plugin 8.13.0 / Gradle 8.13
- Chaquopy 17.2.0 and Python 3.11

Chaquopy will use its default Python discovery. To select a local interpreter, set Gradle property `pythonExecutable` or environment variable `PYTHON_EXECUTABLE`.

Build a debug APK with `:app:assembleKokoroDebug` or `:app:assembleKittenDebug`.

## External runtime assets

The source-only repository deliberately omits the large/private assets required for a fully populated app: dictionary chunks, article manifest and text files, and Kokoro/Kitten/Matcha model files. The runtime expects these under `app/src/main/assets/dictionary/`, `app/src/main/assets/bundled_output/`, `app/src/main/assets/tts/`, and the manifest at `app/src/main/assets/bundled_output_manifest.json`. Add only data you have permission to use and distribute. An APK built without these files will not reproduce the full offline behavior of the locally installed app.

The native Sherpa-ONNX libraries under `app/src/main/jniLibs/` and associated license notices are included because the app references them at runtime.
