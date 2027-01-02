//! Signed in-app update support for the Windows desktop shell.
//!
//! 优化点：
//! - 检查结果缓存 60 秒，并复用检查时得到的 `Update` 对象，`install_app_update` 不再重复联网 check；
//! - 下载/安装过程通过 `get_update_progress` 暴露阶段与百分比，前端可以显示真实进度而不是空转；
//! - 更新器安装包启动前（Tauri 会 `std::process::exit(0)`）通过 `on_before_exit` 同步完成
//!   “关闭系统代理 → 停止内核释放 TUN → 终止 sidecar”再退出，保证宿主机网络不被留坏。

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use tauri::{AppHandle, Emitter};
use tauri_plugin_updater::{Update, Updater, UpdaterExt};

const CHECK_CACHE_TTL: Duration = Duration::from_secs(60);
const RELEASE_REPO_URL: &str = "https://github.com/Muzixy/Clash-App/releases/latest";

/// 安装流程是否正在进行；`install_app_update` 进入时置位，结束时复位。
static INSTALLING: AtomicBool = AtomicBool::new(false);
/// 前端点击“取消”后置位：下载阶段会中止下载并回到 idle，进入安装阶段后不再响应。
static CANCEL_REQUESTED: AtomicBool = AtomicBool::new(false);

struct CachedCheck {
    update: Option<Update>,
    result: serde_json::Value,
    checked_at: Instant,
}

fn check_cache() -> &'static Mutex<Option<CachedCheck>> {
    static CACHE: OnceLock<Mutex<Option<CachedCheck>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(None))
}

fn progress_slot() -> &'static Mutex<serde_json::Value> {
    static PROGRESS: OnceLock<Mutex<serde_json::Value>> = OnceLock::new();
    PROGRESS.get_or_init(|| Mutex::new(serde_json::json!({"stage": "idle"})))
}

fn set_progress(value: serde_json::Value) {
    let mut slot = progress_slot().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    *slot = value;
}

#[tauri::command]
pub fn get_update_progress() -> serde_json::Value {
    progress_slot().lock().unwrap_or_else(|poisoned| poisoned.into_inner()).clone()
}

fn cached_result_fresh() -> Option<serde_json::Value> {
    let slot = check_cache().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    slot.as_ref()
        .filter(|cached| cached.checked_at.elapsed() < CHECK_CACHE_TTL)
        .map(|cached| cached.result.clone())
}

fn cached_update() -> Option<Update> {
    let slot = check_cache().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    slot.as_ref().and_then(|cached| cached.update.clone())
}

fn store_result(update: Option<Update>, result: serde_json::Value) {
    let mut slot = check_cache().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    *slot = Some(CachedCheck {
        update,
        result,
        checked_at: Instant::now(),
    });
}

/// 构造更新器：安装前必须同步关闭系统代理与 TUN，再终止 sidecar，最后交给 Tauri 清理与进程退出。
fn build_updater(app: &AppHandle) -> Result<Updater, String> {
    let handle = app.clone();
    app.updater_builder()
        .on_before_exit(move || {
            crate::shutdown::cleanup_network_blocking(3000);
            crate::sidecars::shutdown_all(&handle);
            // 必须等 clash-core.exe（helper + web 两个角色）与托管内核真正退出、释放文件句柄，
            // 再让 Tauri 拉起 setup.exe，否则覆盖安装会撞上 "无法打开要写入的文件"。
            crate::shutdown::wait_for_updater_targets_gone(Duration::from_secs(5));
            handle.cleanup_before_exit();
        })
        .build()
        .map_err(|error| format!("无法初始化更新器：{error}"))
}

pub(crate) fn message_box(title: &str, body: &str) {
    use std::ffi::c_void;
    #[link(name = "user32")]
    extern "system" {
        fn MessageBoxW(hwnd: *mut c_void, text: *const u16, caption: *const u16, kind: u32) -> i32;
    }
    let title: Vec<u16> = title.encode_utf16().chain(std::iter::once(0)).collect();
    let body: Vec<u16> = body.encode_utf16().chain(std::iter::once(0)).collect();
    unsafe { MessageBoxW(std::ptr::null_mut(), body.as_ptr(), title.as_ptr(), 0x40); }
}

#[tauri::command]
pub fn get_app_version(app: AppHandle) -> String {
    app.package_info().version.to_string()
}

#[tauri::command]
pub async fn check_app_update(
    app: AppHandle,
    force: Option<bool>,
) -> Result<serde_json::Value, String> {
    if !force.unwrap_or(false) {
        if let Some(result) = cached_result_fresh() {
            return Ok(result);
        }
    }
    let current_version = app.package_info().version.to_string();
    let updater = build_updater(&app)?;
    match updater
        .check()
        .await
        .map_err(|error| format!("无法从发布地址获取更新信息：{error}"))?
    {
        Some(update) => {
            let result = serde_json::json!({
                "sourceConfigured": true,
                "currentVersion": current_version,
                "updateAvailable": true,
                "latest": {
                    "tag": format!("v{}", update.version),
                    "name": update.version,
                    "body": update.body,
                    "htmlUrl": RELEASE_REPO_URL
                }
            });
            store_result(Some(update), result.clone());
            Ok(result)
        }
        None => {
            let result = serde_json::json!({
                "sourceConfigured": true,
                "currentVersion": current_version,
                "updateAvailable": false
            });
            store_result(None, result.clone());
            Ok(result)
        }
    }
}

/// 返回值：`Ok(true)` 已开始安装（Windows 上进程随后退出），`Ok(false)` 用户取消了下载。
#[tauri::command]
pub async fn install_app_update(app: AppHandle) -> Result<bool, String> {
    if INSTALLING.swap(true, Ordering::SeqCst) {
        return Err("更新正在进行中，请稍候".to_string());
    }
    CANCEL_REQUESTED.store(false, Ordering::SeqCst);
    let outcome = run_install(app).await;
    INSTALLING.store(false, Ordering::SeqCst);
    CANCEL_REQUESTED.store(false, Ordering::SeqCst);
    outcome
}

/// 取消正在进行的更新：仅在下载阶段生效，返回是否成功向进行中的任务发出取消请求。
#[tauri::command]
pub fn cancel_app_update() -> bool {
    if !INSTALLING.load(Ordering::SeqCst) {
        return false;
    }
    CANCEL_REQUESTED.store(true, Ordering::SeqCst);
    true
}

/// 轮询取消标记；配合 `tokio::select!` 在取消时丢弃下载 future 以中止 HTTP 流。
async fn wait_for_cancel() {
    loop {
        if CANCEL_REQUESTED.load(Ordering::SeqCst) {
            return;
        }
        tokio::time::sleep(Duration::from_millis(80)).await;
    }
}

enum DownloadOutcome {
    Bytes(Vec<u8>),
    Cancelled,
    Failed(String),
}

async fn run_install(app: AppHandle) -> Result<bool, String> {
    // 复用最近一次检查得到的 Update，避免点击“立即更新”时重复执行耗时的联网检查。
    let update = match cached_update() {
        Some(update) => update,
        None => {
            let updater = build_updater(&app)?;
            updater
                .check()
                .await
                .map_err(|error| format!("无法从发布地址获取更新信息：{error}"))?
                .ok_or_else(|| "当前已是最新版本".to_string())?
        }
    };
    let version = update.version.clone();
    set_progress(serde_json::json!({
        "stage": "downloading",
        "version": version,
        "downloaded": 0,
        "total": null,
        "percent": 0
    }));
    let chunk_version = version.clone();
    let finish_version = version.clone();
    // tauri-plugin-updater 的 on_chunk 回调传入的是「本次分片长度」，不是累计字节数；
    // 必须自行累加，否则进度永远显示最后一片（约 16 KB）且百分比接近 0%。
    let downloaded_bytes = Arc::new(AtomicU64::new(0));
    let chunk_bytes = downloaded_bytes.clone();
    let finish_bytes = downloaded_bytes.clone();
    // 拆成 download + install，是为了能在下载阶段响应取消：
    // select! 命中取消分支时会丢弃 download future，HTTP 流被关闭、已下载缓冲被释放。
    let outcome = {
        let download = update.download(
            move |chunk, total| {
                let downloaded = chunk_bytes.fetch_add(chunk as u64, Ordering::Relaxed) + chunk as u64;
                let percent = total
                    .filter(|total| *total > 0)
                    .map(|total| ((downloaded.saturating_mul(100) / total).min(100)) as i64)
                    .unwrap_or(-1);
                set_progress(serde_json::json!({
                    "stage": "downloading",
                    "version": chunk_version,
                    "downloaded": downloaded,
                    "total": total,
                    "percent": percent
                }));
            },
            move || {
                set_progress(serde_json::json!({
                    "stage": "installing",
                    "version": finish_version,
                    "downloaded": finish_bytes.load(Ordering::Relaxed),
                    "percent": 100
                }));
            },
        );
        tokio::pin!(download);
        tokio::select! {
            result = &mut download => match result {
                Ok(bytes) => DownloadOutcome::Bytes(bytes),
                Err(error) => DownloadOutcome::Failed(format!("下载或安装更新失败：{error}")),
            },
            _ = wait_for_cancel() => DownloadOutcome::Cancelled,
        }
    };
    let bytes = match outcome {
        DownloadOutcome::Bytes(bytes) => bytes,
        DownloadOutcome::Cancelled => {
            set_progress(serde_json::json!({ "stage": "idle" }));
            return Ok(false);
        }
        DownloadOutcome::Failed(message) => {
            set_progress(serde_json::json!({
                "stage": "error",
                "version": version,
                "error": message
            }));
            return Err(message);
        }
    };
    // 下载刚好结束时取消：不再拉起安装器，避免进程退出后用户没法反悔。
    if CANCEL_REQUESTED.load(Ordering::SeqCst) {
        set_progress(serde_json::json!({ "stage": "idle" }));
        return Ok(false);
    }
    set_progress(serde_json::json!({
        "stage": "installing",
        "version": version,
        "downloaded": downloaded_bytes.load(Ordering::Relaxed),
        "percent": 100
    }));
    match update.install(&bytes) {
        Ok(()) => {
            set_progress(serde_json::json!({
                "stage": "installing",
                "version": version,
                "percent": 100
            }));
            app.emit("app-update-installed", ()).map_err(|error| error.to_string())?;
            // Windows 上 install 内部已启动安装器并退出当前进程；若平台返回则重启。
            app.restart();
        }
        Err(error) => {
            let message = format!("下载或安装更新失败：{error}");
            set_progress(serde_json::json!({
                "stage": "error",
                "version": version,
                "error": message
            }));
            Err(message)
        }
    }
}

/// Called from the tray "检查更新" item.
pub fn check_and_install(app: &AppHandle) {
    let handle = app.clone();
    tauri::async_runtime::spawn(async move {
        let updater = match build_updater(&handle) {
            Ok(updater) => updater,
            Err(error) => {
                message_box("检查更新失败", &error);
                return;
            }
        };
        match updater.check().await {
            Ok(Some(update)) => {
                let version = update.version.clone();
                set_progress(serde_json::json!({
                    "stage": "downloading",
                    "version": version,
                    "downloaded": 0,
                    "total": null,
                    "percent": 0
                }));
                match update.download_and_install(|_, _| {}, || {}).await {
                    Ok(()) => {
                        message_box("更新完成", &format!("已安装 v{version}，应用即将重启。"));
                        handle.restart();
                    }
                    Err(error) => {
                        set_progress(serde_json::json!({
                            "stage": "error",
                            "version": version,
                            "error": error.to_string()
                        }));
                        message_box("更新安装失败", &error.to_string());
                    }
                }
            }
            Ok(None) => message_box("检查更新", "当前已是最新版本。"),
            Err(error) => message_box("检查更新失败", &error.to_string()),
        }
    });
}
