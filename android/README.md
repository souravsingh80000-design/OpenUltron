# Ultron for Android

A Tauri 2 mobile shell around the shared web frontend (`frontend/`). On Android
the frontend shows only the Ultron HUD (`onPhone()` in `frontend/src/lib/phone.ts`).
The desktop app (`frontend/src-tauri`, `desktop/`) is not touched by anything here.

| Feature | How |
|---|---|
| **Standalone AI chat** | Talks straight to any OpenAI-compatible endpoint with your own key (default OpenRouter). Set it in the HUD's settings. No PC needed. |
| **Synced mode** | If the paired PC answers at its Tailscale address, the phone uses the PC's brain and shared history instead. |
| **Native voice** | `ultronvoice` plugin: `src-tauri/src/lib.rs` forwards `listen` / `speak` / `stop` to `native/kotlin/VoicePlugin.kt` (Android `SpeechRecognizer` + `TextToSpeech`). |
| **Persistent history** | Kept on the device (`ultron.phone.history`, last 1000 messages) and survives restarts. It is also queued for upload to the PC on the next sync. |
| **No backups of app data** | `prepare.sh` sets `allowBackup="false"` and `dataExtractionRules` that exclude all data from cloud backup and device-to-device transfer, because WebView storage holds the cloud API key and chat history. |

## Networking: use HTTPS to reach your PC

Release builds block plain `http://` connections. This is Android's default
(`usesCleartextTraffic` is only enabled for debug builds), and this project keeps it.
Cleartext is not enabled globally, and there is no network-security exception.

- **Synced mode:** enter the PC's address as **HTTPS**. The recommended setup is
  Tailscale HTTPS: `https://<pc-name>.<tailnet>.ts.net` (run `tailscale serve`, or
  enable HTTPS certificates for your tailnet, on the PC).
- `http://192.168.x.x:8000` or `http://<pc>.ts.net` addresses will fail in a release APK.
  The phone then stays in standalone mode and keeps working with the cloud model.
- **Standalone chat** is unaffected: OpenRouter and other cloud endpoints are HTTPS.

## Get the APK

GitHub Actions → **Android APK** workflow → artifact `ultron-android-arm64`.
It runs on pushes to `android/**` branches and on `workflow_dispatch`.

For upgrades that install over the previous build without uninstalling it, add these repo secrets:
`ANDROID_KEYSTORE_B64` (a base64 `.jks`), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
Without them each build is signed with a throwaway key. The secrets are only visible to the workflow's signing step.

## Build locally

Needs JDK 17, the Android SDK (`platforms;android-37.0`, `platforms;android-36` for Tauri's library module, `build-tools;37.0.0`) and NDK r30 `30.0.16248370` (`ANDROID_HOME`, `NDK_HOME`), the same versions CI pins, Rust with the `aarch64-linux-android` target, and Node 22 with npm 11.19.

```bash
(cd frontend && npm ci && npm run build:tauri)   # build:tauri writes frontend/dist
bash android/scripts/prepare.sh                   # tauri android init, icons, plugin, manifest
cd android && npm run tauri -- android build --apk --target aarch64   # always via npm run (see package.json)
```

`src-tauri/gen/` is generated and git-ignored. Edit `native/kotlin/VoicePlugin.kt` and
`scripts/prepare.sh`, not the generated project.

## First run on the phone

1. Open Ultron, open settings, and enter the cloud endpoint, key and model.
2. Tap the mic. Android asks for microphone access once.
3. Speech recognition uses the phone's recognizer (Google on Samsung by default). For offline use,
   install the offline language pack in Android settings.
