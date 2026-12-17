use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager, PhysicalPosition, PhysicalSize, WebviewWindow};

const MIN_WIDTH: u32 = 780;
const MIN_HEIGHT: u32 = 540;
const SAVE_THROTTLE: Duration = Duration::from_millis(350);

static LAST_SAVE: Mutex<Option<Instant>> = Mutex::new(None);
static RESTORING: AtomicBool = AtomicBool::new(false);

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SavedWindowState {
    width: u32,
    height: u32,
    x: Option<i32>,
    y: Option<i32>,
    maximized: bool,
    #[serde(default)]
    maximized_x: Option<i32>,
    #[serde(default)]
    maximized_y: Option<i32>,
}

fn state_path(app: &AppHandle) -> Option<PathBuf> {
    let dir = app.path().app_local_data_dir().ok()?;
    Some(dir.join("window-state.json"))
}

pub fn restore(app: &AppHandle, window: &WebviewWindow) {
    let Some(path) = state_path(app) else {
        return;
    };
    let Ok(raw) = fs::read_to_string(path) else {
        return;
    };
    let Ok(saved) = serde_json::from_str::<SavedWindowState>(&raw) else {
        return;
    };

    RESTORING.store(true, Ordering::SeqCst);

    let width = saved.width.max(MIN_WIDTH);
    let height = saved.height.max(MIN_HEIGHT);
    let _ = window.set_size(PhysicalSize::new(width, height));

    let target_pos = if saved.maximized {
        saved
            .maximized_x
            .zip(saved.maximized_y)
            .or_else(|| saved.x.zip(saved.y))
    } else {
        saved.x.zip(saved.y)
    };

    if let Some((x, y)) = target_pos {
        if position_visible_on_monitors(window, x, y, width, height) {
            let _ = window.set_position(PhysicalPosition::new(x, y));
        } else {
            let _ = window.center();
        }
    }

    if saved.maximized {
        let _ = window.maximize();
    }

    RESTORING.store(false, Ordering::SeqCst);
}

pub fn save_throttled(app: &AppHandle, window: &WebviewWindow) {
    if RESTORING.load(Ordering::SeqCst) {
        return;
    }
    let now = Instant::now();
    if let Ok(mut last) = LAST_SAVE.lock() {
        if let Some(prev) = *last {
            if now.duration_since(prev) < SAVE_THROTTLE {
                return;
            }
        }
        *last = Some(now);
    }
    save(app, window);
}

pub fn save(app: &AppHandle, window: &WebviewWindow) {
    // Fullscreen bounds belong to the display, not the restored window.
    if RESTORING.load(Ordering::SeqCst)
        || window.is_minimized().unwrap_or(false)
        || window.is_fullscreen().unwrap_or(false)
    {
        return;
    }
    let Some(path) = state_path(app) else {
        return;
    };
    let maximized = window.is_maximized().unwrap_or(false);
    let existing = fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str::<SavedWindowState>(&s).ok());

    let state = if maximized {
        // Keep the last non-maximized bounds while recording the current monitor's origin.
        let monitor_origin = window
            .current_monitor()
            .ok()
            .flatten()
            .map(|m| {
                let p = m.position();
                (p.x.saturating_add(40), p.y.saturating_add(40))
            })
            .or_else(|| window.outer_position().ok().map(|p| (p.x, p.y)));
        match existing {
            Some(prev) => SavedWindowState {
                maximized: true,
                maximized_x: monitor_origin.map(|(x, _)| x).or(prev.maximized_x),
                maximized_y: monitor_origin.map(|(_, y)| y).or(prev.maximized_y),
                ..prev
            },
            None => {
                let size = window.inner_size().unwrap_or(PhysicalSize::new(1240, 840));
                SavedWindowState {
                    width: size.width.max(MIN_WIDTH),
                    height: size.height.max(MIN_HEIGHT),
                    x: None,
                    y: None,
                    maximized: true,
                    maximized_x: monitor_origin.map(|(x, _)| x),
                    maximized_y: monitor_origin.map(|(_, y)| y),
                }
            }
        }
    } else {
        let Ok(size) = window.inner_size() else {
            return;
        };
        let pos = window.outer_position().ok();
        SavedWindowState {
            width: size.width.max(MIN_WIDTH),
            height: size.height.max(MIN_HEIGHT),
            x: pos.map(|p| p.x),
            y: pos.map(|p| p.y),
            maximized: false,
            maximized_x: None,
            maximized_y: None,
        }
    };

    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(json) = serde_json::to_string_pretty(&state) {
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, &json).is_ok() && fs::rename(&tmp, &path).is_err() {
            // On Windows, fs::rename does not replace an existing file.
            let _ = fs::remove_file(&path);
            if fs::rename(&tmp, &path).is_err() {
                let _ = fs::write(&path, &json);
                let _ = fs::remove_file(&tmp);
            }
        }
    }
}

fn position_visible_on_monitors(
    window: &WebviewWindow,
    x: i32,
    y: i32,
    width: u32,
    height: u32,
) -> bool {
    let Ok(monitors) = window.available_monitors() else {
        return false;
    };
    let title_x = x.saturating_add((width / 2) as i32);
    let title_y = y.saturating_add(24.min(height as i32));
    monitors.into_iter().any(|monitor| {
        let pos = monitor.position();
        let size = monitor.size();
        let left = pos.x;
        let top = pos.y;
        let right = left.saturating_add(size.width as i32);
        let bottom = top.saturating_add(size.height as i32);
        title_x >= left && title_x < right && title_y >= top && title_y < bottom
    })
}
