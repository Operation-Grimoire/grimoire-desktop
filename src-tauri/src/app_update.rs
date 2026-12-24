//! In-app updates. The install path lives in Rust rather than the updater's JS API because the
//! JVM sidecar must be stopped first: on Windows its bundled `java.exe` and JARs are locked while
//! it runs, and the updater exits the process without ever reaching `RunEvent::Exit`.

use crate::sidecar::SidecarManager;
use crate::{closing, window_state};
use serde::Serialize;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::ipc::Channel;
use tauri::utils::platform::bundle_type;
use tauri::{AppHandle, Manager, State};
use tauri_plugin_updater::{Error, Update, UpdaterExt};

const STATE_ERROR: &str = "Update state is unavailable.";

/// Every channel feed lives on the `update-feed` release, one manifest per channel.
const FEED_BASE: &str = "https://github.com/Operation-Grimoire/grimoire-desktop/releases/download/update-feed";

/// The update channels a user can follow. Names arrive from the webview, so only these are accepted.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum UpdateChannel {
    Stable,
    Beta,
    Alpha,
}

impl UpdateChannel {
    fn parse(name: &str) -> Option<Self> {
        match name {
            "stable" => Some(Self::Stable),
            "beta" => Some(Self::Beta),
            "alpha" => Some(Self::Alpha),
            _ => None,
        }
    }

    fn name(self) -> &'static str {
        match self {
            Self::Stable => "stable",
            Self::Beta => "beta",
            Self::Alpha => "alpha",
        }
    }

    fn feed_url(self) -> tauri::Url {
        tauri::Url::parse(&format!("{FEED_BASE}/{}.json", self.name()))
            .expect("channel feed URLs are static and valid")
    }
}

#[derive(Default)]
pub struct AppUpdates {
    available: Mutex<Option<Update>>,
    /// Numbers each check, so only the most recently started one decides what `available` holds.
    latest_check: AtomicU64,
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
pub struct AppUpdateCheck {
    /// The newer version on the channel, if any.
    version: Option<String>,
    /// False when the channel has no feed yet, which is reported as "nothing to install".
    channel_published: bool,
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
        _ => {
            "Could not update Grimoire. Try again, or download the new version from GitHub.".into()
        }
    }
}

#[tauri::command]
pub fn get_app_version(app: AppHandle) -> AppVersion {
    AppVersion {
        version: app.package_info().version.to_string(),
        can_update: can_update(),
    }
}

/// Looks for a newer version on the chosen channel's feed.
#[tauri::command]
pub async fn check_app_update(
    app: AppHandle,
    updates: State<'_, AppUpdates>,
    channel: String,
) -> Result<AppUpdateCheck, String> {
    let channel = UpdateChannel::parse(&channel).ok_or("Unknown update channel.")?;
    if !can_update() {
        return Ok(AppUpdateCheck { version: None, channel_published: true });
    }
    let check_id = updates.latest_check.fetch_add(1, Ordering::SeqCst) + 1;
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
            closing::stop_engine(&hook_app);
            hook_app.cleanup_before_exit();
        })
        .endpoints(vec![channel.feed_url()])
        .map_err(|e| describe(&e))?
        .build()
        .map_err(|e| describe(&e))?
        .check()
        .await;

    // The updater answers ReleaseNotFound for any unsuccessful status, so ask the feed itself
    // whether it is missing (404) or failing (5xx, rate limits), which is still an error.
    let feed_missing = match update {
        Err(Error::ReleaseNotFound) => feed_is_missing(channel).await,
        _ => false,
    };
    let (update, channel_published) = classify_check(update, feed_missing)?;
    // A check for another channel started meanwhile; its answer is the one the webview shows.
    if !is_latest_check(check_id, &updates.latest_check) {
        return Err(SUPERSEDED.into());
    }
    let version = update.as_ref().map(|u| u.version.clone());
    *updates.available.lock().map_err(|_| STATE_ERROR)? = update;
    Ok(AppUpdateCheck { version, channel_published })
}

const SUPERSEDED: &str = "A newer update check replaced this one.";

/// Whether `check_id` is the most recently started check; only that one may store its update.
fn is_latest_check(check_id: u64, latest: &AtomicU64) -> bool {
    latest.load(Ordering::SeqCst) == check_id
}

/// Install only the version the user agreed to, never one a later check put in its place.
fn ensure_offered(available: &str, requested: &str) -> Result<(), String> {
    if available == requested {
        Ok(())
    } else {
        Err("The available update changed. Check for updates and try again.".into())
    }
}

/// The channel's feed answers 404: nothing has been published there yet.
async fn feed_is_missing(channel: UpdateChannel) -> bool {
    let Ok(client) = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(15))
        .timeout(Duration::from_secs(30))
        .build()
    else {
        return false;
    };
    match client.head(channel.feed_url()).send().await {
        Ok(response) => response.status() == reqwest::StatusCode::NOT_FOUND,
        Err(error) => {
            eprintln!("[updater] {error}");
            false
        }
    }
}

/// Turns an updater check into (update, channel published). Only a feed known to be missing
/// counts as "nothing published"; every other failure is reported.
fn classify_check<T>(result: Result<Option<T>, Error>, feed_missing: bool) -> Result<(Option<T>, bool), String> {
    match result {
        Ok(update) => Ok((update, true)),
        Err(Error::ReleaseNotFound) if feed_missing => Ok((None, false)),
        Err(error) => Err(describe(&error)),
    }
}

/// Downloads the update found by the last check and verifies its signature.
#[tauri::command]
pub async fn download_app_update(
    updates: State<'_, AppUpdates>,
    version: String,
    on_progress: Channel<DownloadProgress>,
) -> Result<(), String> {
    let update = updates
        .available
        .lock()
        .map_err(|_| STATE_ERROR)?
        .clone()
        .ok_or("No update is ready to download.")?;
    ensure_offered(&update.version, &version)?;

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
        // The engine still sends what was read last, which can take a few seconds.
        let _ = window.hide();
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
    fn only_a_missing_feed_means_nothing_published() {
        let found: Result<Option<String>, Error> = Ok(Some("0.2.0".into()));
        assert_eq!(classify_check(found, false), Ok((Some("0.2.0".into()), true)));
        assert_eq!(classify_check::<String>(Ok(None), false), Ok((None, true)));
        assert_eq!(classify_check::<String>(Err(Error::ReleaseNotFound), true), Ok((None, false)));
        // A failing feed (5xx, rate limit) or the network is still an error.
        let failing = classify_check::<String>(Err(Error::ReleaseNotFound), false).unwrap_err();
        assert!(failing.contains("connection"));
        let offline = Error::Network("offline".into());
        assert!(classify_check::<String>(Err(offline), true).is_err());
    }

    #[test]
    fn a_replaced_check_does_not_store_its_update() {
        let latest = AtomicU64::new(0);
        let first = latest.fetch_add(1, Ordering::SeqCst) + 1;
        assert!(is_latest_check(first, &latest));
        let second = latest.fetch_add(1, Ordering::SeqCst) + 1;
        assert!(!is_latest_check(first, &latest));
        assert!(is_latest_check(second, &latest));
    }

    #[test]
    fn only_the_offered_version_is_downloaded() {
        assert!(ensure_offered("0.2.0", "0.2.0").is_ok());
        assert!(ensure_offered("0.3.0-alpha.1", "0.2.0").is_err());
        assert!(ensure_offered("0.2.0", "").is_err());
    }

    #[test]
    fn only_known_channels_are_accepted() {
        assert_eq!(UpdateChannel::parse("stable"), Some(UpdateChannel::Stable));
        assert_eq!(UpdateChannel::parse("beta"), Some(UpdateChannel::Beta));
        assert_eq!(UpdateChannel::parse("alpha"), Some(UpdateChannel::Alpha));
        for bad in ["", "Alpha", "nightly", "alpha/../stable", "../alpha", "alpha.json", " alpha"] {
            assert_eq!(UpdateChannel::parse(bad), None, "{bad:?}");
        }
    }

    #[test]
    fn each_channel_reads_its_own_feed() {
        for (name, file) in [("stable", "stable.json"), ("beta", "beta.json"), ("alpha", "alpha.json")] {
            let url = UpdateChannel::parse(name).unwrap().feed_url();
            assert_eq!(url.as_str(), format!("{FEED_BASE}/{file}"));
            assert_eq!(url.host_str(), Some("github.com"));
            assert_eq!(url.scheme(), "https");
        }
    }
}
