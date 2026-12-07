mod sidecar;
mod window_state;

use serde_json::Value;
use sidecar::{DaemonSnapshot, SidecarManager};
use std::process::Command;
use std::sync::Arc;
use tauri::{Manager, RunEvent, State, WindowEvent};

#[tauri::command]
fn get_initial_state(sidecar: State<'_, Arc<SidecarManager>>) -> DaemonSnapshot {
    sidecar.snapshot()
}

#[tauri::command]
async fn rpc_call(
    method: String,
    params: Option<Value>,
    sidecar: State<'_, Arc<SidecarManager>>,
) -> Result<(), String> {
    sidecar
        .call(&method, params.unwrap_or(Value::Object(Default::default())))
        .await
}

#[tauri::command]
fn restart_sidecar(sidecar: State<'_, Arc<SidecarManager>>) -> Result<(), String> {
    sidecar.restart()
}

#[tauri::command]
fn open_external_url(url: String) -> Result<(), String> {
    let trimmed = url.trim();
    let valid_scheme = trimmed.starts_with("https://") || trimmed.starts_with("http://");
    let has_unsafe = trimmed.is_empty()
        || trimmed.len() > 2048
        || trimmed.chars().any(|c| {
            c.is_control()
                || c.is_whitespace()
                || matches!(c, '"' | '\'' | '<' | '>' | '\\' | '`' | '|')
        });
    if !valid_scheme || has_unsafe {
        return Err("Only safe http(s) URLs can be opened externally.".into());
    }

    #[cfg(target_os = "windows")]
    let status = Command::new("rundll32.exe")
        .arg("url.dll,FileProtocolHandler")
        .arg(trimmed)
        .spawn();

    #[cfg(target_os = "macos")]
    let status = Command::new("open").arg(trimmed).spawn();

    #[cfg(all(unix, not(target_os = "macos")))]
    let status = Command::new("xdg-open").arg(trimmed).spawn();

    status
        .map(|mut child| {
            let _ = std::thread::spawn(move || {
                let _ = child.wait();
            });
        })
        .map_err(|e| format!("Could not open browser: {e}"))
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .setup(|app| {
            if let Some(window) = app.get_webview_window("main") {
                window_state::restore(app.handle(), &window);
            }
            let manager = SidecarManager::spawn(app.handle().clone());
            app.manage(manager);
            Ok(())
        })
        .on_window_event(|window, event| match event {
            WindowEvent::CloseRequested { .. } => {
                let app = window.app_handle();
                if let Some(wv) = app.get_webview_window(window.label()) {
                    window_state::save(app, &wv);
                }
                if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
                    sidecar.shutdown();
                }
            }
            WindowEvent::Resized(_) | WindowEvent::Moved(_) => {
                let app = window.app_handle();
                if let Some(wv) = app.get_webview_window(window.label()) {
                    window_state::save_throttled(app, &wv);
                }
            }
            _ => {}
        })
        .invoke_handler(tauri::generate_handler![
            get_initial_state,
            rpc_call,
            restart_sidecar,
            open_external_url
        ])
        .build(tauri::generate_context!())
        .expect("error while building Grimoire Desktop");

    app.run(|app_handle, event| {
        if let RunEvent::Exit = event {
            if let Some(sidecar) = app_handle.try_state::<Arc<SidecarManager>>() {
                sidecar.shutdown();
            }
        }
    });
}
