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
| **NVIDIA Nemotron by default** | Fresh installs use `https://integrate.api.nvidia.com/v1` with `nvidia/nemotron-3.5-lightning-30b-a3b`. Saved settings are never overwritten. Nemotron requests send `chat_template_kwargs: {enable_thinking: false}` and a 1024/2048 token budget. API errors are shown in the chat. |
| **Background listening (opt-in)** | Settings > Phone > Background listening. A microphone foreground service (`native/kotlin/WakeService.kt`) listens for “Ultron” / “Ultron, get up” while you use other apps. Android shows its notification, with **Stop listening**, the whole time. When it hears its name it posts a notification you tap to talk. It does not open itself, and on the lock screen it does not show what you said. It pauses while Ultron is open and during calls. |
| **Phone control (opt-in)** | `native/kotlin/PhoneControl.kt`: an accessibility service you turn on in Android Settings. It only sees which app is in front and can press Back/Home/Recents/Notifications. Every action is confirmed in the app. It never acts while a banking, payment, wallet or trading app is in front. Calls and messages only open the dialer/composer, and you press Call/Send yourself. Settings has an **Emergency stop**. |
| **No backups of app data** | `prepare.sh` sets `allowBackup="false"` and `dataExtractionRules` that exclude all data from cloud backup and device-to-device transfer, because WebView storage holds the cloud API key and chat history. |

## Permissions you grant yourself

| Permission | When | Why |
|---|---|---|
| Microphone | First mic tap, or turning on background listening | Speech recognition |
| Notifications (Android 13+) | Turning on background listening | Background listening only runs while its notification is visible |
| Battery: Unrestricted (optional) | If background listening stops on its own | Samsung may stop background apps (Settings > Apps > Ultron > Battery) |
| Accessibility: “Ultron phone control” (optional) | Android Settings > Accessibility > Installed apps | Back/Home/Recents/Notifications actions |

Background listening runs Android's speech recognizer in a loop. It uses battery, and on some phones
the recognizer plays a short sound each time it starts. Android may refuse the microphone to
background apps when the screen is locked. Ultron does not try to get around that.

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
