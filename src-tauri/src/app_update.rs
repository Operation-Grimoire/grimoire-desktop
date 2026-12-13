//! In-app updates. The install path lives in Rust rather than the updater's JS API because the
//! JVM sidecar must be stopped first: on Windows its bundled `java.exe` and JARs are locked while
//! it runs, and the updater exits the process without ever reaching `RunEvent::Exit`.

use crate::sidecar::SidecarManager;
use crate::window_state;
use serde::Serialize;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::ipc::Channel;
use tauri::utils::platform::bundle_type;
use tauri::{AppHandle, Manager, State};
use tauri_plugin_updater::{Error, Update, UpdaterExt};

const STATE_ERROR: &str = "Update state is unavailable.";

#[derive(Default)]
pub struct AppUpdates {
    available: Mutex<Option<Update>>,
    downloaded: Mutex<Option<(Update, Vec<u8>)>>,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AppVersion {
    version: String,
    /// False for development builds and bare binaries, which have no installer to replace them.
    can_update: bool,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadProgress {
    downloaded: u64,
    total: Option<u64>,
}

fn can_update() -> bool {
    !tauri::is_dev() && bundle_type().is_some()
}

fn describe(error: &Error) -> String {
    eprintln!("[updater] {error}");
    match error {
        Error::Reqwest(_) | Error::Network(_) | Error::ReleaseNotFound => {
            "Could not reach the update server. Check your connection and try again.".into()
        }
        Error::Minisign(_)
        | Error::Base64(_)
        | Error::SignatureUtf8(_)
        | Error::SignedVersionMismatch { .. }
        | Error::MissingSignedVersion => {
            "The update failed its signature check, so it was not installed.".into()
        }
        Error::TargetNotFound(_) | Error::TargetsNotFound(_) => {
            "This update is not available for your system yet.".into()
        }
        Error::AuthenticationFailed => "The update was not authorized.".into(),
        _ => "Could not install the update. Try again, or download it from GitHub.".into(),
    }
}

#[tauri::command]
pub fn get_app_version(app: AppHandle) -> AppVersion {
    AppVersion {
        version: app.package_info().version.to_string(),
        can_update: can_update(),
    }
}

/// Returns the newer version on the update feed, if any.
#[tauri::command]
pub async fn check_app_update(
    app: AppHandle,
    updates: State<'_, AppUpdates>,
) -> Result<Option<String>, String> {
    if !can_update() {
        return Ok(None);
    }
    let hook_app = app.clone();
    let update = app
        .updater_builder()
        .configure_client(|client| {
            client
                .connect_timeout(Duration::from_secs(15))
                .read_timeout(Duration::from_secs(30))
        })
        // Windows only: runs after the installer is unpacked, right before it launches.
        .on_before_exit(move || {
            if let Some(window) = hook_app.get_webview_window("main") {
                window_state::save(&hook_app, &window);
            }
            if let Some(sidecar) = hook_app.try_state::<Arc<SidecarManager>>() {
                sidecar.shutdown();
            }
            hook_app.cleanup_before_exit();
        })
        .build()
        .map_err(|e| describe(&e))?
        .check()
        .await
        .map_err(|e| describe(&e))?;

    let version = update.as_ref().map(|u| u.version.clone());
    *updates
        .available
        .lock()
        .map_err(|_| STATE_ERROR)? = update;
    Ok(version)
}

/// Downloads the update found by the last check and verifies its signature.
#[tauri::command]
pub async fn download_app_update(
    updates: State<'_, AppUpdates>,
    on_progress: Channel<DownloadProgress>,
) -> Result<(), String> {
    let update = updates
        .available
        .lock()
        .map_err(|_| STATE_ERROR)?
        .clone()
        .ok_or("No update is ready to download.")?;

    let mut downloaded = 0u64;
    let mut last_reported = 0u64;
    let bytes = update
        .download(
            |chunk, total| {
                downloaded += chunk as u64;
                // Chunks are a few KB; report roughly every 1% instead of flooding the webview.
                let step = total.map_or(1 << 20, |t| (t / 100).max(1));
                if downloaded - last_reported >= step {
                    last_reported = downloaded;
                    let _ = on_progress.send(DownloadProgress { downloaded, total });
                }
            },
            || {},
        )
        .await
        .map_err(|e| describe(&e))?;

    *updates.downloaded.lock().map_err(|_| STATE_ERROR)? = Some((update, bytes));
    Ok(())
}

/// Installs the downloaded update and restarts the app. Returns only if that fails.
#[tauri::command]
pub async fn install_app_update(
    app: AppHandle,
    updates: State<'_, AppUpdates>,
    sidecar: State<'_, Arc<SidecarManager>>,
) -> Result<(), String> {
    let (update, bytes) = updates
        .downloaded
        .lock()
        .map_err(|_| STATE_ERROR)?
        .take()
        .ok_or("No update is ready to install.")?;

    // On Windows a successful install never returns: the process exits into the installer.
    let installed = tokio::task::spawn_blocking(move || update.install(bytes))
        .await
        .map_err(|e| format!("Could not install the update: {e}"))?;
    if let Err(error) = installed {
        let message = describe(&error);
        // The Windows hook may already have stopped the engine and hidden the window.
        #[cfg(target_os = "windows")]
        {
            if let Some(window) = app.get_webview_window("main") {
                let _ = window.show();
            }
            let sidecar = Arc::clone(&sidecar);
            let _ = tokio::task::spawn_blocking(move || sidecar.restart()).await;
        }
        return Err(message);
    }

    if let Some(window) = app.get_webview_window("main") {
        window_state::save(&app, &window);
    }
    let sidecar = Arc::clone(&sidecar);
    let _ = tokio::task::spawn_blocking(move || sidecar.shutdown()).await;
    app.restart();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signature_failures_are_not_reported_as_connection_problems() {
        let mismatch = Error::SignedVersionMismatch {
            signed: "0.1.0-alpha.1".into(),
            announced: "0.1.0-alpha.2".into(),
        };
        assert!(describe(&mismatch).contains("signature"));
        assert!(describe(&Error::MissingSignedVersion).contains("signature"));
        assert!(describe(&Error::ReleaseNotFound).contains("connection"));
    }

    #[test]
    fn unbundled_builds_cannot_update() {
        // macOS cannot tell a bare binary from an app bundle.
        if !cfg!(target_os = "macos") {
            assert!(!can_update());
        }
    }
}
