use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager, PhysicalPosition, PhysicalSize, WebviewWindow};
use tokio::sync::Mutex as AsyncMutex;

const MIN_WIDTH: u32 = 780;
const MIN_HEIGHT: u32 = 540;
#[cfg(any(target_os = "macos", test))]
const DEFAULT_RESTORE_WIDTH: u32 = 1240;
#[cfg(any(target_os = "macos", test))]
const DEFAULT_RESTORE_HEIGHT: u32 = 840;
const SAVE_THROTTLE: Duration = Duration::from_millis(350);

static LAST_SAVE: Mutex<Option<Instant>> = Mutex::new(None);
static RESTORING: AtomicBool = AtomicBool::new(false);
static APPLYING_BOUNDS: AtomicBool = AtomicBool::new(false);
#[cfg(target_os = "macos")]
static MAXIMIZE_CONTROLLER: Mutex<MaximizeController> = Mutex::new(MaximizeController::new());
/// Serializes async toggle_maximize calls off the UI thread without ever blocking the UI thread's
/// `save()`/`restore()` callbacks (which only briefly lock `MAXIMIZE_CONTROLLER`).
static TOGGLE_SERIALIZE: AsyncMutex<()> = AsyncMutex::const_new(());

#[cfg(any(target_os = "macos", test))]
struct ApplyingBoundsGuard;

#[cfg(any(target_os = "macos", test))]
impl ApplyingBoundsGuard {
    fn enter() -> Self {
        APPLYING_BOUNDS.store(true, Ordering::SeqCst);
        Self
    }
}

#[cfg(any(target_os = "macos", test))]
impl Drop for ApplyingBoundsGuard {
    fn drop(&mut self) {
        APPLYING_BOUNDS.store(false, Ordering::SeqCst);
    }
}

fn should_skip_save() -> bool {
    RESTORING.load(Ordering::SeqCst) || APPLYING_BOUNDS.load(Ordering::SeqCst)
}

trait ToggleWindowOps {
    #[cfg(any(target_os = "macos", test))]
    fn set_physical_size(&self, width: u32, height: u32) -> Result<(), String>;
    #[cfg(any(target_os = "macos", test))]
    fn set_physical_position(&self, x: i32, y: i32) -> Result<(), String>;
    fn maximize_window(&self) -> Result<(), String>;
    fn unmaximize_window(&self) -> Result<(), String>;
}

impl ToggleWindowOps for WebviewWindow {
    #[cfg(any(target_os = "macos", test))]
    fn set_physical_size(&self, width: u32, height: u32) -> Result<(), String> {
        self.set_size(PhysicalSize::new(width, height))
            .map_err(|e| e.to_string())
    }

    #[cfg(any(target_os = "macos", test))]
    fn set_physical_position(&self, x: i32, y: i32) -> Result<(), String> {
        self.set_position(PhysicalPosition::new(x, y))
            .map_err(|e| e.to_string())
    }

    fn maximize_window(&self) -> Result<(), String> {
        self.maximize().map_err(|e| e.to_string())
    }

    fn unmaximize_window(&self) -> Result<(), String> {
        self.unmaximize().map_err(|e| e.to_string())
    }
}

fn apply_toggle_decision<W: ToggleWindowOps>(
    window: &W,
    decision: ToggleDecision,
) -> Result<bool, String> {
    match decision {
        ToggleDecision::Noop => Ok(false),
        #[cfg(any(target_os = "macos", test))]
        ToggleDecision::ApplyBounds { bounds, maximized } => {
            // Suppress resize/move persistence between set_size and set_position so an
            // intermediate frame (work-area size at old origin) cannot look like a manual move
            // and clear the captured pre-maximize bounds.
            let _guard = ApplyingBoundsGuard::enter();
            // In AppKit, setContentSize preserves bottom-left origin while setFrameTopLeftPoint
            // places the top-left corner; sizing first then positioning places the exact frame.
            window.set_physical_size(bounds.width, bounds.height)?;
            window.set_physical_position(bounds.x, bounds.y)?;
            Ok(maximized)
        }
        ToggleDecision::NativeMaximize => {
            window.maximize_window()?;
            Ok(true)
        }
        ToggleDecision::NativeUnmaximize => {
            window.unmaximize_window()?;
            Ok(false)
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct WindowBounds {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ToggleDecision {
    Noop,
    #[cfg(any(target_os = "macos", test))]
    ApplyBounds {
        bounds: WindowBounds,
        maximized: bool,
    },
    NativeMaximize,
    NativeUnmaximize,
}

#[derive(Clone, Copy)]
pub struct MaximizeController {
    #[cfg(any(target_os = "macos", test))]
    restore_bounds: Option<WindowBounds>,
    #[cfg(any(target_os = "macos", test))]
    applied_maximized_bounds: Option<WindowBounds>,
}

impl MaximizeController {
    #[cfg(any(target_os = "macos", test))]
    pub const fn new() -> Self {
        Self {
            restore_bounds: None,
            applied_maximized_bounds: None,
        }
    }

    #[cfg(any(target_os = "macos", test))]
    pub fn seed_restore_bounds(&mut self, bounds: WindowBounds) {
        self.restore_bounds = Some(bounds);
    }

    #[cfg(any(target_os = "macos", test))]
    pub fn restore_bounds(&self) -> Option<WindowBounds> {
        self.restore_bounds
    }

    #[cfg(any(target_os = "macos", test))]
    pub fn clear_restore_bounds(&mut self) {
        self.restore_bounds = None;
        self.applied_maximized_bounds = None;
    }

    #[cfg(any(target_os = "macos", test))]
    pub fn matches_maximized(
        &self,
        native_maximized: bool,
        current: WindowBounds,
        work_area: Option<WindowBounds>,
        scale_factor: f64,
    ) -> bool {
        if native_maximized {
            return true;
        }
        let matches_work_area =
            work_area.is_some_and(|wa| fills_work_area(current, wa, scale_factor));
        let matches_applied_maximized = self
            .applied_maximized_bounds
            .is_some_and(|applied| fills_work_area(current, applied, scale_factor));
        matches_work_area || matches_applied_maximized
    }

    /// Computes the next maximize/restore transition on macOS.
    ///
    /// Under `TitleBarStyle::Overlay` (`NSWindowStyleMask::FullSizeContentView`) with custom traffic
    /// light insets, `tao`'s `is_maximized()` delegates to `NSWindow.isZoomed`, which can report
    /// `false` when the window fills the monitor work area (for example after restoring a maximized
    /// state or tiling), and `tao::Window::set_maximized` dispatches `NSWindow.zoom:` asynchronously
    /// so back-to-back calls race and double-toggle. Tracking explicit restore bounds (plus the last
    /// applied maximized frame in case the Dock/work area changes while maximized) and applying the
    /// target frame directly keeps repeated maximize/restore cycles deterministic.
    #[cfg(any(target_os = "macos", test))]
    pub fn decide_mac_toggle(
        &mut self,
        is_fullscreen: bool,
        native_maximized: bool,
        current: WindowBounds,
        work_area: Option<WindowBounds>,
        scale_factor: f64,
    ) -> ToggleDecision {
        if is_fullscreen {
            return ToggleDecision::Noop;
        }
        let currently_maximized =
            self.matches_maximized(native_maximized, current, work_area, scale_factor);

        if !currently_maximized {
            self.restore_bounds = Some(current);
            self.applied_maximized_bounds = work_area;
            match work_area {
                Some(wa) => ToggleDecision::ApplyBounds {
                    bounds: wa,
                    maximized: true,
                },
                None => ToggleDecision::NativeMaximize,
            }
        } else {
            let saved = self.restore_bounds.take();
            self.applied_maximized_bounds = None;
            if let Some(bounds) = saved {
                if !work_area.is_some_and(|wa| fills_work_area(bounds, wa, scale_factor)) {
                    return ToggleDecision::ApplyBounds {
                        bounds,
                        maximized: false,
                    };
                }
            }
            match work_area {
                Some(wa) => ToggleDecision::ApplyBounds {
                    bounds: fallback_restore_bounds(wa, scale_factor),
                    maximized: false,
                },
                None => ToggleDecision::NativeUnmaximize,
            }
        }
    }

    #[cfg(any(not(target_os = "macos"), test))]
    pub fn decide_standard_toggle(is_fullscreen: bool, native_maximized: bool) -> ToggleDecision {
        if is_fullscreen {
            ToggleDecision::Noop
        } else if native_maximized {
            ToggleDecision::NativeUnmaximize
        } else {
            ToggleDecision::NativeMaximize
        }
    }
}

#[cfg(any(target_os = "macos", test))]
fn fills_work_area(window: WindowBounds, work_area: WindowBounds, scale_factor: f64) -> bool {
    let tol = ((scale_factor.max(1.0).ceil() as u32) * 2).max(4);
    window.x.abs_diff(work_area.x) <= tol
        && window.y.abs_diff(work_area.y) <= tol
        && window.width.abs_diff(work_area.width) <= tol
        && window.height.abs_diff(work_area.height) <= tol
}

#[cfg(any(target_os = "macos", test))]
fn fallback_restore_bounds(work_area: WindowBounds, scale_factor: f64) -> WindowBounds {
    let scale = scale_factor.max(1.0);
    let min_w = ((MIN_WIDTH as f64) * scale).round() as u32;
    let min_h = ((MIN_HEIGHT as f64) * scale).round() as u32;
    let max_w = ((work_area.width as f64) * 0.85).round().max(min_w as f64) as u32;
    let max_h = ((work_area.height as f64) * 0.85).round().max(min_h as f64) as u32;
    let ideal_w = ((DEFAULT_RESTORE_WIDTH as f64) * scale).round() as u32;
    let ideal_h = ((DEFAULT_RESTORE_HEIGHT as f64) * scale).round() as u32;
    let margin = ((40.0 * scale).round() as u32).max(40);
    let width = ideal_w
        .min(max_w)
        .min(work_area.width.saturating_sub(margin).max(min_w))
        .min(work_area.width);
    let height = ideal_h
        .min(max_h)
        .min(work_area.height.saturating_sub(margin).max(min_h))
        .min(work_area.height);
    let x = work_area
        .x
        .saturating_add((work_area.width.saturating_sub(width) / 2) as i32);
    let y = work_area
        .y
        .saturating_add((work_area.height.saturating_sub(height) / 2) as i32);
    WindowBounds {
        x,
        y,
        width,
        height,
    }
}

#[cfg(target_os = "macos")]
fn current_window_bounds(window: &WebviewWindow) -> Option<WindowBounds> {
    let pos = window.outer_position().ok()?;
    let size = window.outer_size().ok()?;
    Some(WindowBounds {
        x: pos.x,
        y: pos.y,
        width: size.width,
        height: size.height,
    })
}

#[cfg(target_os = "macos")]
fn current_work_area(window: &WebviewWindow) -> Option<WindowBounds> {
    let monitor = window.current_monitor().ok().flatten()?;
    let area = monitor.work_area();
    Some(WindowBounds {
        x: area.position.x,
        y: area.position.y,
        width: area.size.width,
        height: area.size.height,
    })
}

#[cfg(target_os = "macos")]
fn is_effectively_maximized(window: &WebviewWindow) -> bool {
    let native_maximized = window.is_maximized().unwrap_or(false);
    if native_maximized {
        return true;
    }
    let scale = window.scale_factor().unwrap_or(1.0);
    let Some(current) = current_window_bounds(window) else {
        return false;
    };
    let work_area = current_work_area(window);
    MAXIMIZE_CONTROLLER
        .lock()
        .map(|controller| controller.matches_maximized(native_maximized, current, work_area, scale))
        .unwrap_or_else(|_| work_area.is_some_and(|wa| fills_work_area(current, wa, scale)))
}

#[cfg(not(target_os = "macos"))]
fn is_effectively_maximized(window: &WebviewWindow) -> bool {
    window.is_maximized().unwrap_or(false)
}

/// Toggles maximized state cleanly across platforms and returns whether the window is now maximized.
///
/// Concurrent calls serialize on `TOGGLE_SERIALIZE` (never touched by the UI thread), while
/// `MAXIMIZE_CONTROLLER` is held only for pure in-memory reads/writes so `save()`/`restore()` on
/// the UI thread can never deadlock against a worker waiting on a Tauri window getter.
pub async fn toggle_maximize(window: &WebviewWindow) -> Result<bool, String> {
    let _serialize = TOGGLE_SERIALIZE.lock().await;

    let is_fullscreen = window.is_fullscreen().unwrap_or(false);
    let native_maximized = window.is_maximized().unwrap_or(false);

    #[cfg(target_os = "macos")]
    {
        let scale = window.scale_factor().unwrap_or(1.0);
        let current = current_window_bounds(window).unwrap_or(WindowBounds {
            x: 0,
            y: 0,
            width: ((DEFAULT_RESTORE_WIDTH as f64) * scale).round() as u32,
            height: ((DEFAULT_RESTORE_HEIGHT as f64) * scale).round() as u32,
        });
        let work_area = current_work_area(window);
        // Compute the transition on a copy and commit only after the native frame update succeeds
        // so a failed setter never discards the user's pre-maximize restore bounds.
        let (next_controller, decision) = {
            let controller = MAXIMIZE_CONTROLLER
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let mut draft = *controller;
            let decision =
                draft.decide_mac_toggle(is_fullscreen, native_maximized, current, work_area, scale);
            (draft, decision)
        };
        let result = apply_toggle_decision(window, decision)?;
        let mut controller = MAXIMIZE_CONTROLLER
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        *controller = next_controller;
        Ok(result)
    }

    #[cfg(not(target_os = "macos"))]
    {
        let decision = MaximizeController::decide_standard_toggle(is_fullscreen, native_maximized);
        apply_toggle_decision(window, decision)
    }
}

/// Standard maximize/unmaximize toggle for non-overlay auxiliary windows (e.g. the source browser).
#[cfg(target_os = "macos")]
pub async fn toggle_standard_window(window: &WebviewWindow) -> Result<bool, String> {
    let _serialize = TOGGLE_SERIALIZE.lock().await;
    if window.is_fullscreen().unwrap_or(false) {
        return Ok(false);
    }
    if window.is_maximized().unwrap_or(false) {
        window.unmaximize().map_err(|e| e.to_string())?;
        Ok(false)
    } else {
        window.maximize().map_err(|e| e.to_string())?;
        Ok(true)
    }
}

#[tauri::command]
pub async fn toggle_window_maximize(window: WebviewWindow) -> Result<bool, String> {
    toggle_maximize(&window).await
}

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
        #[cfg(target_os = "macos")]
        {
            if let Some((rx, ry)) = saved.x.zip(saved.y) {
                if position_visible_on_monitors(window, rx, ry, width, height) {
                    if let Ok(mut controller) = MAXIMIZE_CONTROLLER.lock() {
                        controller.seed_restore_bounds(WindowBounds {
                            x: rx,
                            y: ry,
                            width,
                            height,
                        });
                    }
                }
            }
        }
        let _ = window.maximize();
    }

    RESTORING.store(false, Ordering::SeqCst);
}

pub fn save_throttled(app: &AppHandle, window: &WebviewWindow) {
    if should_skip_save() {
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
    if should_skip_save()
        || window.is_minimized().unwrap_or(false)
        || window.is_fullscreen().unwrap_or(false)
    {
        return;
    }
    let Some(path) = state_path(app) else {
        return;
    };
    let maximized = is_effectively_maximized(window);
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
        let fallback_size = window.inner_size().unwrap_or(PhysicalSize::new(1240, 840));
        #[cfg(target_os = "macos")]
        let captured = MAXIMIZE_CONTROLLER
            .lock()
            .ok()
            .and_then(|controller| controller.restore_bounds());
        #[cfg(not(target_os = "macos"))]
        let captured = None;
        build_maximized_state(
            existing,
            captured,
            (fallback_size.width, fallback_size.height),
            monitor_origin,
        )
    } else {
        // Leaving a maximized frame via manual move/resize invalidates any earlier captured bounds
        // so a later native Zoom or close cannot overwrite the newer normal frame.
        #[cfg(target_os = "macos")]
        if let Ok(mut controller) = MAXIMIZE_CONTROLLER.lock() {
            controller.clear_restore_bounds();
        }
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

fn build_maximized_state(
    existing: Option<SavedWindowState>,
    captured_restore: Option<WindowBounds>,
    fallback_size: (u32, u32),
    monitor_origin: Option<(i32, i32)>,
) -> SavedWindowState {
    if let Some(bounds) = captured_restore {
        return SavedWindowState {
            width: bounds.width.max(MIN_WIDTH),
            height: bounds.height.max(MIN_HEIGHT),
            x: Some(bounds.x),
            y: Some(bounds.y),
            maximized: true,
            maximized_x: monitor_origin
                .map(|(x, _)| x)
                .or_else(|| existing.as_ref().and_then(|prev| prev.maximized_x)),
            maximized_y: monitor_origin
                .map(|(_, y)| y)
                .or_else(|| existing.as_ref().and_then(|prev| prev.maximized_y)),
        };
    }
    match existing {
        Some(prev) => SavedWindowState {
            maximized: true,
            maximized_x: monitor_origin.map(|(x, _)| x).or(prev.maximized_x),
            maximized_y: monitor_origin.map(|(_, y)| y).or(prev.maximized_y),
            ..prev
        },
        None => SavedWindowState {
            width: fallback_size.0.max(MIN_WIDTH),
            height: fallback_size.1.max(MIN_HEIGHT),
            x: None,
            y: None,
            maximized: true,
            maximized_x: monitor_origin.map(|(x, _)| x),
            maximized_y: monitor_origin.map(|(_, y)| y),
        },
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

#[cfg(test)]
mod tests {
    use super::*;

    const RETINA_WORK_AREA: WindowBounds = WindowBounds {
        x: 0,
        y: 76,
        width: 3456,
        height: 2158,
    };

    #[test]
    fn mac_toggle_cycles_normal_maximized_restored_maximized_even_when_is_zoomed_lies() {
        let mut controller = MaximizeController::new();
        let initial = WindowBounds {
            x: 200,
            y: 180,
            width: 2480,
            height: 1680,
        };

        // 1st double-click: normal -> maximized.
        assert_eq!(
            controller.decide_mac_toggle(false, false, initial, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: RETINA_WORK_AREA,
                maximized: true,
            }
        );

        // 2nd double-click: window fills work area, but NSWindow.isZoomed reports false.
        // Must still recognize maximized state and restore the pre-maximize frame.
        assert_eq!(
            controller.decide_mac_toggle(false, false, RETINA_WORK_AREA, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: initial,
                maximized: false,
            }
        );

        // 3rd double-click: restored -> maximized again.
        assert_eq!(
            controller.decide_mac_toggle(false, false, initial, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: RETINA_WORK_AREA,
                maximized: true,
            }
        );

        // 4th double-click: native_maximized is true -> restored again.
        assert_eq!(
            controller.decide_mac_toggle(false, true, RETINA_WORK_AREA, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: initial,
                maximized: false,
            }
        );
    }

    #[test]
    fn mac_toggle_restores_seeded_bounds_when_app_launched_maximized() {
        let mut controller = MaximizeController::new();
        let saved = WindowBounds {
            x: 240,
            y: 160,
            width: 2400,
            height: 1600,
        };
        controller.seed_restore_bounds(saved);

        assert_eq!(
            controller.decide_mac_toggle(false, false, RETINA_WORK_AREA, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: saved,
                maximized: false,
            }
        );
    }

    #[test]
    fn mac_toggle_uses_centered_fallback_when_no_distinct_restore_bounds_exist() {
        let mut controller = MaximizeController::new();
        // Window is already at work-area size with no saved restore bounds.
        let decision = controller.decide_mac_toggle(
            false,
            false,
            RETINA_WORK_AREA,
            Some(RETINA_WORK_AREA),
            2.0,
        );
        match decision {
            ToggleDecision::ApplyBounds { bounds, maximized } => {
                assert!(!maximized);
                assert!(bounds.width < RETINA_WORK_AREA.width);
                assert!(bounds.height < RETINA_WORK_AREA.height);
                assert!(bounds.x > RETINA_WORK_AREA.x);
                assert!(bounds.y > RETINA_WORK_AREA.y);
            }
            other => panic!("expected restored fallback bounds, got {other:?}"),
        }
        // Saved bounds indistinguishable from the work area are also rejected in favor of fallback.
        let mut same_as_work_area = MaximizeController::new();
        same_as_work_area.seed_restore_bounds(RETINA_WORK_AREA);
        match same_as_work_area.decide_mac_toggle(
            false,
            true,
            RETINA_WORK_AREA,
            Some(RETINA_WORK_AREA),
            2.0,
        ) {
            ToggleDecision::ApplyBounds { bounds, maximized } => {
                assert!(!maximized);
                assert!(bounds.width < RETINA_WORK_AREA.width);
                assert!(bounds.height < RETINA_WORK_AREA.height);
            }
            other => panic!("expected fallback bounds when saved bounds fill work area, got {other:?}"),
        }
    }

    #[test]
    fn mac_toggle_tolerates_frame_rounding_and_ignores_fullscreen() {
        let mut controller = MaximizeController::new();
        let initial = WindowBounds {
            x: 100,
            y: 120,
            width: 2000,
            height: 1400,
        };
        controller.decide_mac_toggle(false, false, initial, Some(RETINA_WORK_AREA), 2.0);

        // Fullscreen never toggles maximize.
        assert_eq!(
            controller.decide_mac_toggle(true, false, RETINA_WORK_AREA, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::Noop
        );

        // 2px rounding difference from monitor work area still counts as maximized.
        let slightly_inset = WindowBounds {
            x: RETINA_WORK_AREA.x + 2,
            y: RETINA_WORK_AREA.y + 2,
            width: RETINA_WORK_AREA.width - 2,
            height: RETINA_WORK_AREA.height - 2,
        };
        assert_eq!(
            controller.decide_mac_toggle(false, false, slightly_inset, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: initial,
                maximized: false,
            }
        );
    }

    #[test]
    fn mac_toggle_refreshes_restore_bounds_after_manual_drag_or_resize() {
        let mut controller = MaximizeController::new();
        let first = WindowBounds {
            x: 100,
            y: 120,
            width: 2000,
            height: 1400,
        };
        let moved = WindowBounds {
            x: 320,
            y: 260,
            width: 1900,
            height: 1300,
        };
        controller.decide_mac_toggle(false, false, first, Some(RETINA_WORK_AREA), 2.0);
        // User manually dragged/resized away from maximized; next toggle maximizes and records `moved`.
        assert_eq!(
            controller.decide_mac_toggle(false, false, moved, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: RETINA_WORK_AREA,
                maximized: true,
            }
        );
        // Next toggle restores to `moved`, not `first`.
        assert_eq!(
            controller.decide_mac_toggle(false, false, RETINA_WORK_AREA, Some(RETINA_WORK_AREA), 2.0),
            ToggleDecision::ApplyBounds {
                bounds: moved,
                maximized: false,
            }
        );
    }

    #[test]
    fn mac_toggle_falls_back_to_native_actions_when_work_area_is_unavailable() {
        let mut controller = MaximizeController::new();
        let initial = WindowBounds {
            x: 120,
            y: 140,
            width: 2480,
            height: 1680,
        };
        assert_eq!(
            controller.decide_mac_toggle(false, false, initial, None, 2.0),
            ToggleDecision::NativeMaximize
        );
        assert_eq!(controller.restore_bounds(), Some(initial));

        // When work_area is unavailable and no restore bounds are held, fall back to native unmaximize.
        let mut fresh = MaximizeController::new();
        assert_eq!(
            fresh.decide_mac_toggle(false, true, initial, None, 2.0),
            ToggleDecision::NativeUnmaximize
        );
    }

    #[test]
    fn save_maximized_state_prefers_captured_pre_maximize_bounds_over_stale_or_missing_disk_state() {
        let captured = WindowBounds {
            x: 310,
            y: 220,
            width: 1440,
            height: 920,
        };
        let stale_disk = SavedWindowState {
            width: 1000,
            height: 700,
            x: Some(10),
            y: Some(20),
            maximized: false,
            maximized_x: None,
            maximized_y: None,
        };
        let saved = build_maximized_state(
            Some(stale_disk),
            Some(captured),
            (3456, 2158),
            Some((40, 40)),
        );
        assert_eq!(saved.width, 1440);
        assert_eq!(saved.height, 920);
        assert_eq!(saved.x, Some(310));
        assert_eq!(saved.y, Some(220));
        assert!(saved.maximized);
        assert_eq!(saved.maximized_x, Some(40));
        assert_eq!(saved.maximized_y, Some(40));

        // Even with no prior disk state, captured bounds persist the real pre-maximize frame.
        let fresh_saved = build_maximized_state(None, Some(captured), (3456, 2158), Some((40, 40)));
        assert_eq!((fresh_saved.width, fresh_saved.height), (1440, 920));
        assert_eq!((fresh_saved.x, fresh_saved.y), (Some(310), Some(220)));

        // When monitor_origin is None, preserve existing maximized_x/y while keeping captured bounds.
        let with_prev_monitor = SavedWindowState {
            width: 1000,
            height: 700,
            x: Some(10),
            y: Some(20),
            maximized: true,
            maximized_x: Some(120),
            maximized_y: Some(80),
        };
        let preserved = build_maximized_state(Some(with_prev_monitor), Some(captured), (3456, 2158), None);
        assert_eq!((preserved.width, preserved.height), (1440, 920));
        assert_eq!((preserved.x, preserved.y), (Some(310), Some(220)));
        assert_eq!((preserved.maximized_x, preserved.maximized_y), (Some(120), Some(80)));

        // Once manual move/resize clears captured bounds, save preserves the disk normal frame.
        let mut controller = MaximizeController::new();
        controller.seed_restore_bounds(captured);
        controller.clear_restore_bounds();
        assert_eq!(controller.restore_bounds(), None);
        let after_clear = build_maximized_state(
            Some(SavedWindowState {
                width: 1180,
                height: 760,
                x: Some(90),
                y: Some(80),
                maximized: false,
                maximized_x: None,
                maximized_y: None,
            }),
            controller.restore_bounds(),
            (3456, 2158),
            Some((40, 40)),
        );
        assert_eq!((after_clear.width, after_clear.height), (1180, 760));
        assert_eq!((after_clear.x, after_clear.y), (Some(90), Some(80)));
    }

    #[test]
    fn fallback_restore_bounds_respects_scaled_minimums_on_compact_retina_work_areas() {
        let compact_retina = WindowBounds {
            x: 0,
            y: 50,
            width: 1600,
            height: 1120,
        };
        let bounds = fallback_restore_bounds(compact_retina, 2.0);
        // At 2x, physical MIN_WIDTH = 1560 and MIN_HEIGHT = 1080; fallback stays >= physical min.
        assert!(bounds.width >= MIN_WIDTH * 2);
        assert!(bounds.height >= MIN_HEIGHT * 2);
        assert!(bounds.width <= compact_retina.width);
        assert!(bounds.height <= compact_retina.height);
    }

    #[test]
    fn apply_toggle_decision_sizes_before_positioning_propagates_errors_and_suppresses_intermediate_saves() {
        use std::cell::RefCell;

        struct StubWindow {
            ops: RefCell<Vec<String>>,
            fail_size: bool,
            fail_position: bool,
            skip_seen_during_size: RefCell<bool>,
        }

        impl ToggleWindowOps for StubWindow {
            fn set_physical_size(&self, width: u32, height: u32) -> Result<(), String> {
                *self.skip_seen_during_size.borrow_mut() = should_skip_save();
                self.ops.borrow_mut().push(format!("size:{width}x{height}"));
                if self.fail_size {
                    return Err("set_size failed".into());
                }
                Ok(())
            }

            fn set_physical_position(&self, x: i32, y: i32) -> Result<(), String> {
                self.ops.borrow_mut().push(format!("pos:{x},{y}"));
                if self.fail_position {
                    return Err("set_position failed".into());
                }
                Ok(())
            }

            fn maximize_window(&self) -> Result<(), String> {
                self.ops.borrow_mut().push("maximize".into());
                Ok(())
            }

            fn unmaximize_window(&self) -> Result<(), String> {
                self.ops.borrow_mut().push("unmaximize".into());
                Ok(())
            }
        }

        // Simulate a maximize whose intermediate resize fires while ApplyingBoundsGuard is active:
        // save suppression stays true during set_size, so captured bounds survive until unmaximize.
        let mut controller = MaximizeController::new();
        let initial = WindowBounds {
            x: 200,
            y: 180,
            width: 2480,
            height: 1680,
        };
        let decision = controller.decide_mac_toggle(false, false, initial, Some(RETINA_WORK_AREA), 2.0);
        let ok_stub = StubWindow {
            ops: RefCell::new(Vec::new()),
            fail_size: false,
            fail_position: false,
            skip_seen_during_size: RefCell::new(false),
        };
        assert_eq!(apply_toggle_decision(&ok_stub, decision), Ok(true));
        assert!(*ok_stub.skip_seen_during_size.borrow());
        assert!(!should_skip_save());
        assert_eq!(
            *ok_stub.ops.borrow(),
            vec![
                format!("size:{}x{}", RETINA_WORK_AREA.width, RETINA_WORK_AREA.height),
                format!("pos:{},{}", RETINA_WORK_AREA.x, RETINA_WORK_AREA.y),
            ]
        );
        // Subsequent unmaximize still restores the original frame even if Dock auto-hide enlarges work_area,
        // and matches_maximized agrees with the toggle so save() preserves maximized + restore bounds.
        let enlarged_work_area = WindowBounds {
            x: 0,
            y: 76,
            width: 3456,
            height: 2234,
        };
        assert!(controller.matches_maximized(
            false,
            RETINA_WORK_AREA,
            Some(enlarged_work_area),
            2.0
        ));
        // Draft commit pattern preserves original bounds when a native setter fails.
        let mut draft = controller;
        let restore_decision =
            draft.decide_mac_toggle(false, false, RETINA_WORK_AREA, Some(enlarged_work_area), 2.0);
        assert_eq!(
            restore_decision,
            ToggleDecision::ApplyBounds {
                bounds: initial,
                maximized: false,
            }
        );
        // Simulate failed restore -> controller is NOT overwritten, so retry still restores `initial`.
        assert_eq!(controller.restore_bounds(), Some(initial));
        controller = draft;
        assert_eq!(controller.restore_bounds(), None);

        // Failing set_size aborts before set_position and resets guard.
        let fail_size_stub = StubWindow {
            ops: RefCell::new(Vec::new()),
            fail_size: true,
            fail_position: false,
            skip_seen_during_size: RefCell::new(false),
        };
        assert_eq!(
            apply_toggle_decision(&fail_size_stub, decision),
            Err("set_size failed".to_string())
        );
        assert!(!should_skip_save());
        assert_eq!(
            *fail_size_stub.ops.borrow(),
            vec![format!("size:{}x{}", RETINA_WORK_AREA.width, RETINA_WORK_AREA.height)]
        );

        // Failing set_position propagates the error instead of returning Ok(true), and resets guard.
        let failing_stub = StubWindow {
            ops: RefCell::new(Vec::new()),
            fail_size: false,
            fail_position: true,
            skip_seen_during_size: RefCell::new(false),
        };
        assert_eq!(
            apply_toggle_decision(&failing_stub, decision),
            Err("set_position failed".to_string())
        );
        assert!(!should_skip_save());
        assert_eq!(
            *failing_stub.ops.borrow(),
            vec![
                format!("size:{}x{}", RETINA_WORK_AREA.width, RETINA_WORK_AREA.height),
                format!("pos:{},{}", RETINA_WORK_AREA.x, RETINA_WORK_AREA.y),
            ]
        );

        // NativeMaximize and NativeUnmaximize invoke their single respective native calls.
        let native_stub = StubWindow {
            ops: RefCell::new(Vec::new()),
            fail_size: false,
            fail_position: false,
            skip_seen_during_size: RefCell::new(false),
        };
        assert_eq!(apply_toggle_decision(&native_stub, ToggleDecision::NativeMaximize), Ok(true));
        assert_eq!(apply_toggle_decision(&native_stub, ToggleDecision::NativeUnmaximize), Ok(false));
        assert_eq!(*native_stub.ops.borrow(), vec!["maximize", "unmaximize"]);
    }

    #[test]
    fn standard_toggle_handles_windows_and_linux_states() {
        assert_eq!(MaximizeController::decide_standard_toggle(true, false), ToggleDecision::Noop);
        assert_eq!(MaximizeController::decide_standard_toggle(true, true), ToggleDecision::Noop);
        assert_eq!(
            MaximizeController::decide_standard_toggle(false, false),
            ToggleDecision::NativeMaximize
        );
        assert_eq!(
            MaximizeController::decide_standard_toggle(false, true),
            ToggleDecision::NativeUnmaximize
        );
    }
}
