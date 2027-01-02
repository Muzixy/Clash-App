fn main() {
    // Require UAC elevation so the helper/Core can create the wintun adapter for
    // TUN mode. Non-Windows targets ignore windows attributes.
    let windows =
        tauri_build::WindowsAttributes::new().app_manifest(include_str!("windows-app-manifest.xml"));
    // The frontend is served by the local Go service and invokes these commands
    // over the loopback origin declared in capabilities/default.json.
    let app_manifest = tauri_build::AppManifest::new().commands(&[
        "get_app_version",
        "check_app_update",
        "install_app_update",
        "cancel_app_update",
        "get_update_progress",
        "get_autostart_enabled",
        "set_autostart_enabled",
        "open_external_url",
        "get_window_mode",
        "toggle_window_mode",
    ]);
    let attributes = tauri_build::Attributes::new()
        .windows_attributes(windows)
        .app_manifest(app_manifest);
    tauri_build::try_build(attributes).expect("failed to run tauri-build");
}
