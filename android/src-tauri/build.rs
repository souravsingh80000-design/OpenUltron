fn main() {
    // `ultronvoice` lives in this crate (Rust shim + Kotlin plugin), so it is
    // declared inline to get `ultronvoice:default` for the capability file.
    //
    // listen / speak / stop have Rust handlers (src/lib.rs). Every other
    // command is not handled in Rust, so Tauri forwards it to the Kotlin
    // VoicePlugin (as lowerCamelCase: wake_start -> wakeStart). It still has to
    // be listed here, or the ACL rejects it before it gets that far.
    let attributes = tauri_build::Attributes::new().plugin(
        "ultronvoice",
        tauri_build::InlinedPlugin::new()
            .commands(&[
                "listen",
                "speak",
                "stop",
                // background listening (WakeService)
                "wake_start",
                "wake_stop",
                "wake_status",
                "wake_take_pending",
                // permission-based phone control (ActionPolicy)
                "control_request",
                "control_perform",
                "emergency_stop",
                "open_settings",
                // native -> page events (Tauri's built-in plugin listener commands)
                "register_listener",
                "remove_listener",
            ])
            .default_permission(tauri_build::DefaultPermissionRule::AllowAllCommands),
    );
    tauri_build::try_build(attributes).expect("failed to run tauri-build");
}
