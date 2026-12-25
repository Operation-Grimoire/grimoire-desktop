use std::ffi::OsStr;
use std::sync::atomic::{AtomicBool, Ordering};
use tauri::{AppHandle, Emitter, Manager, State};

/// Tracks whether this app session started quietly (without a deep link or file argument).
/// Once marked non-quiet, it stays non-quiet for the remainder of the session so one-time
/// prompts never interrupt link/file launches.
pub struct LaunchState {
    quiet: AtomicBool,
}

impl Default for LaunchState {
    fn default() -> Self {
        Self {
            quiet: AtomicBool::new(true),
        }
    }
}

impl LaunchState {
    pub fn mark_non_quiet(&self) {
        self.quiet.store(false, Ordering::SeqCst);
    }

    pub fn is_quiet(&self) -> bool {
        self.quiet.load(Ordering::SeqCst)
    }
}

/// Returns false when any argument after the executable looks like a deep link, URL, or file
/// target rather than a benign OS launcher flag (such as macOS Finder's `-psn_*`).
pub fn is_quiet_launch_args<I, S>(args: I) -> bool
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    for arg in args.into_iter().skip(1) {
        let Some(text) = arg.as_ref().to_str() else {
            // Non-UTF-8 OS path argument (e.g. a file path on Unix): not a quiet launch.
            return false;
        };
        let trimmed = text.trim();
        if trimmed.is_empty() {
            continue;
        }
        let lower = trimmed.to_ascii_lowercase();
        let is_uri = lower.starts_with("grimoire:")
            || lower.contains("://");
        let is_book_or_backup = lower.ends_with(".epub")
            || lower.ends_with(".txt")
            || lower.ends_with(".json.gz");
        // Any positional argument (does not start with '-') is a file path or URI target.
        if is_uri || is_book_or_backup || !trimmed.starts_with('-') {
            return false;
        }
    }
    true
}

/// Marks this session non-quiet and notifies the main webview so any pending startup prompt cancels.
pub fn mark_non_quiet(app: &AppHandle) {
    if let Some(state) = app.try_state::<LaunchState>() {
        state.mark_non_quiet();
    }
    let _ = app.emit_to("main", "launch-interrupted", ());
}

#[tauri::command]
pub fn is_quiet_launch(window: tauri::WebviewWindow, state: State<'_, LaunchState>) -> bool {
    if window.label() != "main" {
        return false;
    }
    state.is_quiet()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normal_and_benign_launcher_flags_are_quiet() {
        assert!(is_quiet_launch_args(["grimoire"]));
        assert!(is_quiet_launch_args(["grimoire", "-psn_0_123456"]));
        assert!(is_quiet_launch_args(["grimoire", "--gapplication-service"]));
        assert!(is_quiet_launch_args(["grimoire", ""]));
    }

    #[test]
    fn deep_links_and_file_arguments_are_not_quiet() {
        for args in [
            vec!["grimoire", "grimoire://add-repo?url=https://example.org/index.json"],
            vec!["grimoire", "grimoire://open"],
            vec!["grimoire", "https://grimoireapp.org/add-repo?url=https://example.org/index.json"],
            vec!["grimoire", "file:///home/reader/novel.epub"],
            vec!["grimoire", "/home/reader/novel.epub"],
            vec!["grimoire", "C:\\Users\\reader\\story.txt"],
            vec!["grimoire", "--open", "novel.epub"],
            vec!["grimoire", "--file=/tmp/book.epub"],
            vec!["grimoire", "--url=grimoire://open"],
        ] {
            assert!(!is_quiet_launch_args(args.clone()), "expected non-quiet for {args:?}");
        }
    }
}
