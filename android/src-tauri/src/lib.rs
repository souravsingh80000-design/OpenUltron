//! Ultron for Android.
//!
//! A thin Tauri shell around the shared web frontend (`frontend/dist`). The
//! frontend detects Android (`onPhone()`) and shows only the Ultron HUD. It
//! talks to a cloud model directly (standalone) or to the paired PC (synced),
//! so the only native piece needed here is voice: the `ultronvoice` plugin
//! forwards `listen` / `speak` / `stop` to the Kotlin `VoicePlugin`, which
//! uses Android's own SpeechRecognizer and TextToSpeech (the Android WebView
//! has no Web Speech API).

use serde_json::{json, Value};
use tauri::plugin::{Builder as PluginBuilder, TauriPlugin};
use tauri::{AppHandle, Runtime};

#[cfg(target_os = "android")]
use tauri::Manager;

#[cfg(target_os = "android")]
struct Voice<R: Runtime>(tauri::plugin::PluginHandle<R>);

#[cfg(target_os = "android")]
async fn native<R: Runtime>(
    app: &AppHandle<R>,
    cmd: &str,
    payload: Value,
) -> Result<Value, String> {
    let voice = app
        .try_state::<Voice<R>>()
        .ok_or_else(|| "voice plugin is not loaded".to_string())?;
    voice
        .0
        .run_mobile_plugin_async::<Value>(cmd, payload)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(not(target_os = "android"))]
async fn native<R: Runtime>(
    _app: &AppHandle<R>,
    _cmd: &str,
    _payload: Value,
) -> Result<Value, String> {
    Err("native voice is only available on Android".into())
}

/// Listen for one sentence. Resolves `{ text }`, with `""` on silence / no match.
#[tauri::command]
async fn listen<R: Runtime>(app: AppHandle<R>, lang: Option<String>) -> Result<Value, String> {
    native(&app, "listen", json!({ "lang": lang })).await
}

/// Speak `text`; resolves when the utterance finishes (or is stopped).
#[tauri::command]
async fn speak<R: Runtime>(
    app: AppHandle<R>,
    text: String,
    lang: Option<String>,
) -> Result<Value, String> {
    native(&app, "speak", json!({ "text": text, "lang": lang })).await
}

/// Stop listening and speaking.
#[tauri::command]
async fn stop<R: Runtime>(app: AppHandle<R>) -> Result<Value, String> {
    native(&app, "stop", json!({})).await
}

fn voice_plugin<R: Runtime>() -> TauriPlugin<R> {
    PluginBuilder::new("ultronvoice")
        .invoke_handler(tauri::generate_handler![listen, speak, stop])
        .setup(|_app, _api| {
            #[cfg(target_os = "android")]
            {
                let handle = _api.register_android_plugin("com.ultron.mobile", "VoicePlugin")?;
                _app.manage(Voice(handle));
            }
            Ok(())
        })
        .build()
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(voice_plugin())
        .run(tauri::generate_context!())
        .expect("error while running Ultron");
}
