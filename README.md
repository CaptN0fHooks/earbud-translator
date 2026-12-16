# Earbud Translator

Real-time English ↔ Spanish translator for Android. You keep one earbud, hand the other to the person you're talking with, and each of you hears the other in your own language.

- **Phone:** Galaxy S26+ (Android), **earbuds:** any Bluetooth stereo earbuds (tested target: AirPods 4)
- **Core:** Rust (`/core`) compiled for Android, called from a small Kotlin app (`/android`)
- **Cost:** $0. GitHub Actions builds the app (free and unlimited for public repos); installs come from the Releases page

## Install on your phone

1. On the phone, open **https://github.com/CaptN0fHooks/earbud-translator/releases/latest** (no sign-in needed, the repo is public).
2. Tap the `.apk` file to download it, then open it.
3. If Android asks, allow installs from your browser ("Install unknown apps").
4. New builds install over the old one, so no need to uninstall first.

## Roadmap

| Step | What | Status |
|---|---|---|
| 1 | Repo + build pipeline → installable APK | ✅ |
| 2 | Ear test: mic on, beep LEFT then RIGHT, route check | ✅ passed on S26+ with AirPods 4 |
| 3 | Whisper speech-to-text in Rust, auto English/Spanish detection | ✅ ~0.2 s per phrase on S26+ |
| 4 | Offline translation (ML Kit) + voice playback per ear | 🔧 built, needs on-phone check |
| 5 | Friendlier UI: big Start button, earbud cards, conversation bubbles, setup checklist | 🔧 in progress |

## Build locally (WSL, optional)

CI does the builds, so you don't need this. If you want it anyway, you'll need: Rust, `cargo-ndk`, the Android SDK + NDK, and JDK 17.

```bash
cd core && cargo test
export ANDROID_NDK_HOME=~/Android/Sdk/ndk/<version>
cargo ndk -t arm64-v8a -P 26 -o ../android/app/src/main/jniLibs build --release
cd ../android && ./gradlew assembleDebug
```

## Notes

- `android/app/debug.keystore` is a throwaway debug key with the standard public `android` passwords. It's committed so every build installs as an update. Swap it for a real release key before ever publishing to the Play Store.
- The speech model (Whisper `ggml-base.bin`, ~148 MB) downloads once inside the app; after that, recognition runs fully offline.
- The app records with the **phone's** mic on purpose: using the earbuds' mic forces Bluetooth into mono call mode, which breaks the left/right split.
