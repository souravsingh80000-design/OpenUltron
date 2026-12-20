// The Android build enters through `ultron_mobile_lib::run` (mobile_entry_point);
// this binary only exists so `cargo check` works on a desktop host.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    ultron_mobile_lib::run()
}
