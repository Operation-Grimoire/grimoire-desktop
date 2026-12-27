//! Quitting the app and hiding its window. What was read last must not be lost to either: the page hands over
//! the place it had not saved yet, and the engine sends it to the reader's other devices before it stops.
//! The window is gone from the screen at once, and the rest happens behind it, for a few seconds at most.

use crate::sidecar::SidecarManager;
use crate::{source_browser, window_state};
use serde::Serialize;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::{AppHandle, Emitter, Manager, State};
use tokio::sync::oneshot;

/// Asks the page for what it has not saved. It answers with `reader_flushed`.
const FLUSH_EVENT: &str = "app://flush";
/// How long the page gets. One that hangs does not keep the app open.
const FLUSH_WAIT: Duration = Duration::from_millis(300);

#[derive(Clone, Serialize)]
struct FlushRequest {
    id: u64,
    /// The app is about to stop, so whatever plays has to stop too.
    quitting: bool,
}

#[derive(Default)]
pub struct Closing {
    quitting: AtomicBool,
    /// Someone opened the app again while it was quitting.
    reopen: AtomicBool,
    /// Forwarded CLI arguments from a second launch intercepted while quitting (e.g. a `grimoire://` link).
    reopen_args: Mutex<Option<Vec<String>>>,
    flush: Mutex<(u64, Option<oneshot::Sender<()>>)>,
}

impl Closing {
    /// True for the first call only.
    fn begin(&self) -> bool {
        !self.quitting.swap(true, Ordering::SeqCst)
    }

    #[cfg(target_os = "linux")]
    pub fn quitting(&self) -> bool {
        self.quitting.load(Ordering::SeqCst)
    }

    /// The app was opened again. Returns whether it is quitting, and then starts again once it has.
    #[cfg(any(target_os = "macos", test))]
    pub fn reopen(&self) -> bool {
        let quitting = self.quitting.load(Ordering::SeqCst);
        if quitting {
            self.reopen.store(true, Ordering::SeqCst);
        }
        quitting
    }

    /// Records a second launch (and its forwarded CLI arguments, if any) while the app is quitting.
    pub fn reopen_with_args(&self, args: &[String]) -> bool {
        let quitting = self.quitting.load(Ordering::SeqCst);
        if quitting {
            self.reopen.store(true, Ordering::SeqCst);
            let forwarded: Vec<String> = args.iter().skip(1).cloned().collect();
            if !forwarded.is_empty() {
                if let Ok(mut slot) = self.reopen_args.lock() {
                    *slot = Some(forwarded);
                }
            }
        }
        quitting
    }

    fn take_reopen_args(&self) -> Option<Vec<String>> {
        self.reopen_args
            .lock()
            .ok()
            .and_then(|mut slot| slot.take())
    }

    fn ask(&self) -> (u64, oneshot::Receiver<()>) {
        let (done, answered) = oneshot::channel();
        let mut flush = self.flush.lock().unwrap_or_else(|e| e.into_inner());
        flush.0 += 1;
        flush.1 = Some(done);
        (flush.0, answered)
    }

    /// The page answered request `id`. An answer that comes after a later request says nothing about that one.
    fn answer(&self, id: u64) {
        let mut flush = self.flush.lock().unwrap_or_else(|e| e.into_inner());
        if flush.0 == id {
            if let Some(done) = flush.1.take() {
                let _ = done.send(());
            }
        }
    }
}

#[tauri::command]
pub fn reader_flushed(closing: State<'_, Closing>, id: u64) {
    closing.answer(id);
}

/// Has the page save the reading place it still holds, and waits for it a moment.
async fn flush_page(app: &AppHandle, quitting: bool) {
    let (id, answered) = app.state::<Closing>().ask();
    if app.emit_to("main", FLUSH_EVENT, FlushRequest { id, quitting }).is_ok() {
        let _ = tokio::time::timeout(FLUSH_WAIT, answered).await;
    }
}

/// Give a visible upgrade question its normal dismissal before the webview
/// becomes hidden. A missing or hung engine must not trap the window.
async fn dismiss_prompt(app: &AppHandle) {
    if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
        let _ = tokio::time::timeout(
            Duration::from_secs(2),
            sidecar.call("windowClosing", serde_json::json!({})),
        )
        .await;
    }
}

pub fn close_window(app: &AppHandle) {
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        dismiss_prompt(&app).await;
        let handle = app.clone();
        let _ = app.run_on_main_thread(move || {
            if !crate::tray::hide(&handle) {
                finish_quit(&handle);
            }
        });
    });
}

/// The window went to the tray. The engine runs on, and sends what was read last.
pub fn hidden(app: &AppHandle) {
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        flush_page(&app, false).await;
        if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
            sidecar.notify("windowHidden");
        }
    });
}

/// Quits the app: takes the window off the screen, saves and sends what was read last, stops the engine
/// and exits. Runs on the main thread. Calling it again changes nothing.
pub fn quit(app: &AppHandle) {
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        dismiss_prompt(&app).await;
        let handle = app.clone();
        let _ = app.run_on_main_thread(move || finish_quit(&handle));
    });
}

fn finish_quit(app: &AppHandle) {
    if !app.state::<Closing>().begin() {
        return;
    }
    if let Some(window) = app.get_webview_window("main") {
        // A hidden window was saved when it closed.
        if window.is_visible().unwrap_or(false) {
            window_state::save(app, &window);
        }
        let _ = window.hide();
    }
    source_browser::close_without_saving(app);
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        flush_page(&app, true).await;
        if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
            let sidecar = Arc::clone(&sidecar);
            let _ = tauri::async_runtime::spawn_blocking(move || sidecar.shutdown()).await;
        }
        // Keep single-instance alive until the engine has fully stopped and released `.library.lock`
        // so a rapid relaunch during shutdown triggers `reopen()` instead of racing the exiting JVM.
        tauri_plugin_single_instance::destroy(&app);
        let closing = app.state::<Closing>();
        if closing.reopen.load(Ordering::SeqCst) {
            // If the relaunch arrived via single-instance with CLI arguments (e.g. a `grimoire://` link),
            // spawn with those arguments rather than replaying the original process's arguments.
            // Prefer `$APPIMAGE` on Linux AppImage builds so the relaunch goes through AppRun.
            if let Some(forwarded_args) = closing.take_reopen_args() {
                let target = std::env::var_os("APPIMAGE")
                    .filter(|v| !v.is_empty())
                    .map(std::path::PathBuf::from)
                    .or_else(|| std::env::current_exe().ok());
                if let Some(exe) = target {
                    if std::process::Command::new(exe).args(&forwarded_args).spawn().is_ok() {
                        app.exit(0);
                        return;
                    }
                }
            }
            app.request_restart();
        } else {
            app.exit(0);
        }
    });
}

/// Stops the engine when the app ends some other way, or did in [`quit`] already. Blocks until it stopped.
pub fn stop_engine(app: &AppHandle) {
    source_browser::close_without_saving(app);
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.hide();
    }
    if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
        sidecar.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_app_quits_once() {
        let closing = Closing::default();
        assert!(!closing.reopen());
        assert!(closing.begin());
        assert!(!closing.begin());
    }

    #[test]
    fn opening_the_app_while_it_quits_starts_it_again() {
        let closing = Closing::default();
        assert!(!closing.reopen());
        assert!(!closing.reopen.load(Ordering::SeqCst));
        closing.begin();
        assert!(closing.reopen());
        assert!(closing.reopen.load(Ordering::SeqCst));
    }

    #[test]
    fn relaunch_with_link_while_quitting_preserves_second_launch_args() {
        let closing = Closing::default();
        let args = vec![
            "grimoire-desktop".to_string(),
            "grimoire://repo/example".to_string(),
        ];
        assert!(!closing.reopen_with_args(&args));
        assert!(closing.take_reopen_args().is_none());

        closing.begin();
        assert!(closing.reopen_with_args(&["grimoire-desktop".to_string()]));
        assert!(closing.take_reopen_args().is_none());
        assert!(closing.reopen_with_args(&args));
        assert_eq!(
            closing.take_reopen_args(),
            Some(vec!["grimoire://repo/example".to_string()])
        );
    }

    #[test]
    fn only_the_answer_to_the_last_request_counts() {
        let closing = Closing::default();
        let (first, _) = closing.ask();
        let (second, mut answered) = closing.ask();
        closing.answer(first);
        assert!(answered.try_recv().is_err());
        closing.answer(second);
        assert!(answered.try_recv().is_ok());
        // A page that answers twice does no harm.
        closing.answer(second);
    }
}
