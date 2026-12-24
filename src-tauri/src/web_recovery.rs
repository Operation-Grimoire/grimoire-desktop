//! WebKitGTK shows the page in a process of its own. When that process crashes, or is stopped for taking too
//! much memory, the window stays open and blank while the engine runs on. The page is then loaded again, and
//! the engine's state brings back the chapter that was open.
//!
//! Linux only: on macOS Tauri reloads the page itself, and on Windows this is not handled yet.

use crate::closing;
use crate::sidecar::SidecarManager;
use std::collections::VecDeque;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager, WebviewWindow};
use tauri_plugin_dialog::{DialogExt, MessageDialogButtons, MessageDialogKind};
use webkit2gtk::{WebProcessTerminationReason, WebViewExt};

/// A page that keeps crashing is reloaded this often within [`WINDOW`]. After that the user decides.
const MAX_RELOADS: usize = 3;
const WINDOW: Duration = Duration::from_secs(60);

/// When the page was reloaded by itself, the oldest first.
#[derive(Default)]
struct Reloads(VecDeque<Instant>);

impl Reloads {
    /// Whether the page may be reloaded by itself at `now`. If so, that counts as a reload.
    fn allow(&mut self, now: Instant) -> bool {
        while self.0.front().is_some_and(|at| now.duration_since(*at) >= WINDOW) {
            self.0.pop_front();
        }
        let allowed = self.0.len() < MAX_RELOADS;
        if allowed {
            self.0.push_back(now);
        }
        allowed
    }
}

fn describe(reason: WebProcessTerminationReason) -> &'static str {
    match reason {
        WebProcessTerminationReason::Crashed => "it crashed",
        WebProcessTerminationReason::ExceededMemoryLimit => "it exceeded its memory limit",
        WebProcessTerminationReason::TerminatedByApi => "it was terminated by API",
        _ => "for an unknown reason",
    }
}

/// Reloads the page in `window` whenever its process ends.
pub fn watch(window: &WebviewWindow) {
    let app = window.app_handle().clone();
    let reloads = Arc::new(Mutex::new(Reloads::default()));
    let connected = window.with_webview(move |webview| {
        webview.inner().connect_web_process_terminated(move |_, reason| ended(&app, &reloads, reason));
    });
    if let Err(error) = connected {
        eprintln!("[web] could not watch the page's process: {error}");
    }
}

fn ended(app: &AppHandle, reloads: &Arc<Mutex<Reloads>>, reason: WebProcessTerminationReason) {
    let reason = describe(reason);
    if app.state::<closing::Closing>().quitting() {
        eprintln!("[web] the page's process ended while quitting: {reason}");
    } else if lock(reloads).allow(Instant::now()) {
        eprintln!("[web] the page's process ended: {reason}. Reloading the page.");
        reload(app);
    } else {
        eprintln!("[web] the page's process ended: {reason}. It ended {MAX_RELOADS} times before in the last minute, so the page is not reloaded.");
        ask(app, Arc::clone(reloads));
    }
}

fn reload(app: &AppHandle) {
    let Some(window) = app.get_webview_window("main") else {
        return;
    };
    // The page opens the chapter where the reader was, and not where it opened it the last time.
    if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
        sidecar.notify("pageLost");
    }
    if let Err(error) = window.reload() {
        eprintln!("[web] could not reload the page: {error}");
    }
}

/// The page cannot say anything itself, so a native message does.
fn ask(app: &AppHandle, reloads: Arc<Mutex<Reloads>>) {
    let mut message = app
        .dialog()
        .message("The window stopped working several times in a row. Your library is safe. You can reload the window or quit Grimoire.")
        .title("Grimoire stopped working")
        .kind(MessageDialogKind::Error)
        .buttons(MessageDialogButtons::OkCancelCustom("Reload".into(), "Quit".into()));
    // A window in the tray cannot hold a message.
    if let Some(window) = app.get_webview_window("main").filter(|w| w.is_visible().unwrap_or(false)) {
        message = message.parent(&window);
    }
    let app = app.clone();
    message.show(move |again| {
        if again {
            *lock(&reloads) = Reloads::default();
            reload(&app);
            return;
        }
        let quitting = app.clone();
        let _ = app.run_on_main_thread(move || closing::quit(&quitting));
    });
}

fn lock(reloads: &Mutex<Reloads>) -> MutexGuard<'_, Reloads> {
    reloads.lock().unwrap_or_else(|e| e.into_inner())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn allowed(reloads: &mut Reloads, start: Instant, seconds: &[u64]) -> Vec<bool> {
        seconds.iter().map(|s| reloads.allow(start + Duration::from_secs(*s))).collect()
    }

    #[test]
    fn a_page_that_keeps_crashing_is_reloaded_three_times() {
        assert_eq!(allowed(&mut Reloads::default(), Instant::now(), &[0, 1, 2, 3, 30, 59]), [true, true, true, false, false, false]);
    }

    #[test]
    fn crashes_far_apart_are_always_answered() {
        assert_eq!(allowed(&mut Reloads::default(), Instant::now(), &[0, 30, 60, 90, 120, 150]), [true; 6]);
    }

    #[test]
    fn each_reload_counts_for_a_minute() {
        // At 60 only the first has aged out, so one more is allowed and the next is not.
        assert_eq!(allowed(&mut Reloads::default(), Instant::now(), &[0, 50, 55, 60, 61, 110]), [true, true, true, true, false, true]);
    }

    #[test]
    fn a_refused_reload_does_not_count() {
        let mut reloads = Reloads::default();
        let start = Instant::now();
        assert_eq!(allowed(&mut reloads, start, &[0, 1, 2, 40, 41, 42]), [true, true, true, false, false, false]);
        assert_eq!(allowed(&mut reloads, start, &[62, 63, 64, 65]), [true, true, true, false]);
    }

    #[test]
    fn a_reload_the_user_asked_for_starts_over() {
        let mut reloads = Reloads::default();
        let start = Instant::now();
        assert_eq!(allowed(&mut reloads, start, &[0, 1, 2, 3]), [true, true, true, false]);
        reloads = Reloads::default();
        assert_eq!(allowed(&mut reloads, start, &[4, 5, 6, 7]), [true, true, true, false]);
    }

    #[test]
    fn every_reason_is_named() {
        assert_eq!(describe(WebProcessTerminationReason::Crashed), "it crashed");
        assert_eq!(describe(WebProcessTerminationReason::ExceededMemoryLimit), "it exceeded its memory limit");
        assert_eq!(describe(WebProcessTerminationReason::TerminatedByApi), "it was terminated by API");
    }
}
