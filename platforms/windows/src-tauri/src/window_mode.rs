//! Windows 窗口「精简版 / 完整版」切换与跨重启持久化。
//!
//! 精简版只是把主窗口调整到配置的最小尺寸（390x600，逻辑像素），
//! 不改动窗口 resizable/maximizable 等原生行为；完整版恢复到切换前的
//! 尺寸和位置。切换前的还原态几何与当前模式写入应用数据目录，
//! 以便重启后继续保持精简态，并在下次恢复时有据可依。

use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tauri::{
    AppHandle, LogicalSize, Manager, PhysicalPosition, PhysicalSize, Position, Size, WebviewWindow,
};

const COMPACT_WIDTH: f64 = 390.0;
const COMPACT_HEIGHT: f64 = 600.0;
const FULL_WIDTH: f64 = 1080.0;
const FULL_HEIGHT: f64 = 720.0;
const STATE_FILE: &str = "window-mode.json";

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
struct SavedGeometry {
    x: i32,
    y: i32,
    /// 内容区（inner）物理像素，与 WebviewWindow::set_size 语义一致。
    width: u32,
    height: u32,
}

impl SavedGeometry {
    fn valid(&self) -> bool {
        self.width >= 200 && self.height >= 200 && self.x.abs() < 100_000 && self.y.abs() < 100_000
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedState {
    compact: bool,
    #[serde(default)]
    saved: Option<SavedGeometry>,
}

impl Default for PersistedState {
    fn default() -> Self {
        Self {
            compact: false,
            saved: None,
        }
    }
}

/// 命令返回给前端的状态；命令可用即表示宿主支持窗口模式切换。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WindowModeState {
    pub compact: bool,
    pub supported: bool,
}

static STATE: Mutex<PersistedState> = Mutex::new(PersistedState {
    compact: false,
    saved: None,
});

fn state_path(app: &AppHandle) -> Result<PathBuf, String> {
    app.path()
        .app_data_dir()
        .map(|dir| dir.join(STATE_FILE))
        .map_err(|error| format!("无法获取应用数据目录：{error}"))
}

fn read_state(app: &AppHandle) -> PersistedState {
    let Ok(path) = state_path(app) else {
        return PersistedState::default();
    };
    let Ok(raw) = fs::read_to_string(path) else {
        return PersistedState::default();
    };
    serde_json::from_str(&raw).unwrap_or_default()
}

fn write_state(app: &AppHandle, state: &PersistedState) {
    match state_path(app) {
        Ok(path) => {
            if let Some(parent) = path.parent() {
                if let Err(error) = fs::create_dir_all(parent) {
                    eprintln!("[window-mode] 创建状态目录失败：{error}");
                    return;
                }
            }
            match serde_json::to_string_pretty(state) {
                Ok(json) => {
                    if let Err(error) = fs::write(path, json) {
                        eprintln!("[window-mode] 写入状态失败：{error}");
                    }
                }
                Err(error) => eprintln!("[window-mode] 序列化状态失败：{error}"),
            }
        }
        Err(error) => eprintln!("[window-mode] {error}"),
    }
}

fn notify_frontend(window: &WebviewWindow, compact: bool) {
    let payload = if compact { "true" } else { "false" };
    let script = format!(
        "window.dispatchEvent(new CustomEvent('clash-window-mode-changed', {{ detail: {payload} }}));"
    );
    let _ = window.eval(script);
}

fn capture_geometry(window: &WebviewWindow) -> Result<SavedGeometry, String> {
    let pos = window
        .outer_position()
        .map_err(|error| format!("读取窗口位置失败：{error}"))?;
    let size = window
        .inner_size()
        .map_err(|error| format!("读取窗口尺寸失败：{error}"))?;
    Ok(SavedGeometry {
        x: pos.x,
        y: pos.y,
        width: size.width,
        height: size.height,
    })
}

/// 若窗口已最大化，先还原以获取真实的还原态几何。
async fn ensure_restored(window: &WebviewWindow) -> Result<(), String> {
    let maximized = window
        .is_maximized()
        .map_err(|error| format!("读取窗口最大化状态失败：{error}"))?;
    if !maximized {
        return Ok(());
    }
    window
        .unmaximize()
        .map_err(|error| format!("还原窗口失败：{error}"))?;
    for _ in 0..10 {
        tokio::time::sleep(Duration::from_millis(30)).await;
        if !window.is_maximized().unwrap_or(false) {
            return Ok(());
        }
    }
    Ok(())
}

/// 把还原态位置限制在当前显示器工作区内，避免外接屏拔出后窗口跑出可视范围。
fn clamp_position(window: &WebviewWindow, x: i32, y: i32) -> (i32, i32) {
    let monitor = window
        .current_monitor()
        .ok()
        .flatten()
        .or_else(|| window.primary_monitor().ok().flatten());
    let Some(monitor) = monitor else {
        return (x, y);
    };
    let work = monitor.work_area();
    let width = work.size.width as i32;
    let height = work.size.height as i32;
    if width < 240 || height < 160 {
        return (x, y);
    }
    let min_x = work.position.x - width + 120;
    let max_x = work.position.x + width - 120;
    let min_y = work.position.y;
    let max_y = work.position.y + height - 80;
    (x.clamp(min_x, max_x), y.clamp(min_y, max_y))
}

fn apply_geometry(window: &WebviewWindow, geometry: &SavedGeometry) -> Result<(), String> {
    let (x, y) = clamp_position(window, geometry.x, geometry.y);
    let _ = window.set_position(Position::Physical(PhysicalPosition::new(x, y)));
    window
        .set_size(Size::Physical(PhysicalSize::new(
            geometry.width,
            geometry.height,
        )))
        .map_err(|error| format!("恢复窗口尺寸失败：{error}"))
}

async fn toggle(app: &AppHandle) -> Result<WindowModeState, String> {
    let Some(window) = app.get_webview_window("main") else {
        return Err("主窗口不可用".to_string());
    };
    ensure_restored(&window).await?;

    // 以内存态为准，持久化文件仅用于启动恢复；写盘失败时连续切换仍正确。
    let mut state = STATE
        .lock()
        .map(|current| current.clone())
        .unwrap_or_else(|_| read_state(app));
    if state.compact {
        match state.saved.filter(|geometry| geometry.valid()) {
            Some(geometry) => apply_geometry(&window, &geometry)?,
            None => {
                window
                    .set_size(Size::Logical(LogicalSize::new(FULL_WIDTH, FULL_HEIGHT)))
                    .map_err(|error| format!("恢复默认窗口尺寸失败：{error}"))?;
                let _ = window.center();
            }
        }
        state.compact = false;
    } else {
        let geometry = capture_geometry(&window)?;
        window
            .set_size(Size::Logical(LogicalSize::new(COMPACT_WIDTH, COMPACT_HEIGHT)))
            .map_err(|error| format!("切换到精简尺寸失败：{error}"))?;
        state.compact = true;
        state.saved = Some(geometry);
    }

    if let Ok(mut current) = STATE.lock() {
        *current = state.clone();
    }
    write_state(app, &state);
    notify_frontend(&window, state.compact);
    Ok(WindowModeState {
        compact: state.compact,
        supported: true,
    })
}

/// 启动时恢复上次持久化的精简态；在窗口显示之前调用，避免尺寸闪烁。
pub fn restore_on_launch(app: &AppHandle) {
    let state = read_state(app);
    if let Ok(mut current) = STATE.lock() {
        *current = state.clone();
    }
    if state.compact {
        if let Some(window) = app.get_webview_window("main") {
            let _ = window.set_size(Size::Logical(LogicalSize::new(
                COMPACT_WIDTH,
                COMPACT_HEIGHT,
            )));
        }
    }
}

#[tauri::command]
pub fn get_window_mode() -> WindowModeState {
    let compact = STATE.lock().map(|state| state.compact).unwrap_or(false);
    WindowModeState {
        compact,
        supported: true,
    }
}

#[tauri::command]
pub async fn toggle_window_mode(app: AppHandle) -> Result<WindowModeState, String> {
    toggle(&app).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn saved_geometry_rejects_empty_values() {
        assert!(SavedGeometry { x: 100, y: 80, width: 1080, height: 720 }.valid());
        assert!(!SavedGeometry { x: 0, y: 0, width: 0, height: 0 }.valid());
        assert!(!SavedGeometry { x: 999_999, y: 0, width: 1080, height: 720 }.valid());
    }

    #[test]
    fn persisted_state_defaults_to_full_mode() {
        let state: PersistedState = serde_json::from_str("{}").unwrap();
        assert!(!state.compact);
        assert!(state.saved.is_none());
    }
}
