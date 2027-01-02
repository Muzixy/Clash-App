#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod autostart;
mod core_control;
mod deep_link;
mod external_links;
mod shutdown;
mod sidecars;
mod stale_cleanup;
mod tray;
mod updater;
mod window_mode;

use std::time::Duration;

use tauri::Manager;

use sidecars::{spawn_sidecars, wait_for_web, SidecarState};

fn main() {
    // 安装器 / 卸载器子命令：请求正在运行的实例优雅退出，或按安装目录精确结束残留进程。
    // 必须在 Tauri 启动前处理，避免启动第二个界面实例。
    #[cfg(windows)]
    if let Some(mode) = shutdown::installer_stop_mode() {
        std::process::exit(shutdown::run_installer_stop(mode));
    }
    tauri::Builder::default()
        // 单实例必须是第一个插件：第二个实例把 clash:// 深链等参数交给首个实例后退出。
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(window) = app.get_webview_window("main") {
                let _ = window.show();
                let _ = window.set_focus();
                let _ = window.unminimize();
            }
            // clash:// 深链事件由 deep-link 插件结合 single-instance 的 deep-link feature 转发。
        }))
        .plugin(tauri_plugin_deep_link::init())
        .plugin(tauri_plugin_shell::init())
        // 自更新：从 tauri.conf.json 的 plugins.updater 读取 endpoints/pubkey。
        .plugin(tauri_plugin_updater::Builder::new().build())
        .invoke_handler(tauri::generate_handler![
            updater::get_app_version,
            updater::check_app_update,
            updater::install_app_update,
            updater::cancel_app_update,
            updater::get_update_progress,
            autostart::get_autostart_enabled,
            autostart::set_autostart_enabled,
            external_links::open_external_url,
            window_mode::get_window_mode,
            window_mode::toggle_window_mode
        ])
        .setup(|app| {
            // Clear orphan sidecars left by an unclean previous exit so the
            // fresh helper/web processes can bind 17891/17890 without conflict.
            #[cfg(windows)]
            stale_cleanup::cleanup_stale_sidecars();

            // Spawn the elevated helper and the unprivileged web service.
            let sidecars = spawn_sidecars(app.handle())?;
            app.manage(SidecarState(std::sync::Mutex::new(sidecars)));

            // Wait until the local web service answers before showing the window,
            // so the WebView never lands on a connection-refused page.
            wait_for_web();

            let _ = tray::build_tray(app.handle());

            // 安装器优雅退出事件 + 关机/注销快速关闭系统代理与 TUN。
            #[cfg(windows)]
            shutdown::install(app.handle());

            // 深链监听在 WebView 加载前注册；冷启动 URL 由前端挂载后主动补拉 get_current。
            deep_link::setup(app);

            // 上次退出时若处于精简模式，在窗口显示前恢复 390x600，避免尺寸闪烁。
            window_mode::restore_on_launch(app.handle());

            if let Some(window) = app.get_webview_window("main") {
                let _ = window.show();
                let _ = window.set_focus();
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                // Hide to tray instead of quitting; the proxy keeps running.
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .build(tauri::generate_context!())
        .expect("failed to build Clash")
        .run(|app, event| {
            // 退出兜底：无论从托盘、系统注销还是其它路径退出，都先关闭系统代理与 TUN，
            // 再显式终止 sidecar（RunEvent::Exit 时托管状态尚未释放）。
            if let tauri::RunEvent::Exit = event {
                #[cfg(windows)]
                shutdown::cleanup_network(1500);
                sidecars::shutdown_all(app);
                shutdown::wait_for_updater_targets_gone(Duration::from_secs(2));
            }
        });
}
