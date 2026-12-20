fn main() {
    // `ultronvoice` lives in this crate (Rust shim + Kotlin VoicePlugin), so it
    // is declared inline to get `ultronvoice:default` for the capability file.
    let attributes = tauri_build::Attributes::new().plugin(
        "ultronvoice",
        tauri_build::InlinedPlugin::new()
            .commands(&["listen", "speak", "stop"])
            .default_permission(tauri_build::DefaultPermissionRule::AllowAllCommands),
    );
    tauri_build::try_build(attributes).expect("failed to run tauri-build");
}
