//! Close to tray: an opt-in mode where closing the window hides it and leaves the engine running,
//! so scheduled library updates and their notifications continue. The tray icon exists only while
//! the mode is on, so an app that never turned it on starts and quits as before.

use crate::sidecar::SidecarManager;
use crate::{source_browser, window_state};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, State};

const TRAY_ID: &str = "main";
const OPEN: &str = "open";
const UPDATE: &str = "update";
const QUIT: &str = "quit";

#[derive(Default)]
pub struct CloseToTray(AtomicBool);

/// Turns close to tray on or off. The window calls it at start with the stored choice, and when the
/// choice changes. An error means closing the window quits the app for now. Sync on purpose: a sync
/// command runs on the main thread, where tray icons have to be made.
#[tauri::command]
pub fn set_close_to_tray(app: AppHandle, state: State<'_, CloseToTray>, enabled: bool) -> Result<(), String> {
    if !enabled {
        state.0.store(false, Ordering::SeqCst);
        app.remove_tray_by_id(TRAY_ID);
        return Ok(());
    }
    if app.tray_by_id(TRAY_ID).is_none() {
        create(&app)?;
    }
    // Stays on without a tray to show the icon: one may start later, and `hide` looks again.
    state.0.store(true, Ordering::SeqCst);
    if tray_shown() {
        Ok(())
    } else {
        Err("No system tray was found, so Grimoire cannot keep running there.".into())
    }
}

fn create(app: &AppHandle) -> Result<(), String> {
    // Without the appindicator library, creating a Linux tray icon panics instead of returning an error.
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| build(app)))
        .map_err(|_| "its system library is missing".to_string())
        .and_then(|built| built.map_err(|e| e.to_string()))
        .map_err(|e| {
            eprintln!("[tray] could not create the icon: {e}");
            "The system tray is not available, so Grimoire cannot keep running there.".into()
        })
}

fn build(app: &AppHandle) -> tauri::Result<()> {
    let menu = Menu::with_items(
        app,
        &[
            &MenuItem::with_id(app, OPEN, "Open Grimoire", true, None::<&str>)?,
            &MenuItem::with_id(app, UPDATE, "Check for new chapters now", true, None::<&str>)?,
            &PredefinedMenuItem::separator(app)?,
            &MenuItem::with_id(app, QUIT, "Quit", true, None::<&str>)?,
        ],
    )?;
    let mut tray = TrayIconBuilder::with_id(TRAY_ID)
        .tooltip("Grimoire")
        .menu(&menu)
        // Linux trays only open the menu; elsewhere a left click opens the window.
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id().as_ref() {
            OPEN => show_main_window(app),
            UPDATE => update_library(app),
            QUIT => quit(app),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_main_window(tray.app_handle());
            }
        });
    if let Some(icon) = app.default_window_icon() {
        tray = tray.icon(icon.clone());
    }
    tray.build(app)?;
    Ok(())
}

/// Hides the closing main window if close to tray is on and the window can be opened again.
/// Returns false when the close should quit the app.
pub fn hide(app: &AppHandle) -> bool {
    if !app.state::<CloseToTray>().0.load(Ordering::SeqCst) || !tray_shown() {
        return false;
    }
    let Some(window) = app.get_webview_window("main") else {
        return false;
    };
    window.hide().is_ok()
}

pub fn show_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

fn update_library(app: &AppHandle) {
    let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() else {
        return;
    };
    let sidecar = Arc::clone(&sidecar);
    tauri::async_runtime::spawn(async move {
        if let Err(e) = sidecar.call("updateLibrary", serde_json::json!({})).await {
            eprintln!("[tray] could not update the library: {e}");
        }
    });
}

/// `RunEvent::Exit` stops the engine.
fn quit(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        // A hidden window was saved when it closed.
        if window.is_visible().unwrap_or(false) {
            window_state::save(app, &window);
        }
    }
    source_browser::close_without_saving(app);
    app.exit(0);
}

/// Whether the desktop shows tray icons. On Linux that takes a StatusNotifier host, which GNOME has
/// only with an extension; a window hidden without one could not be opened again from the tray.
#[cfg(target_os = "linux")]
fn tray_shown() -> bool {
    use gio::prelude::*;

    const WATCHER: &str = "org.kde.StatusNotifierWatcher";
    let Ok(bus) = gio::bus_get_sync(gio::BusType::Session, gio::Cancellable::NONE) else {
        return false;
    };
    bus.call_sync(
        Some(WATCHER),
        "/StatusNotifierWatcher",
        "org.freedesktop.DBus.Properties",
        "Get",
        Some(&(WATCHER, "IsStatusNotifierHostRegistered").to_variant()),
        None,
        gio::DBusCallFlags::NO_AUTO_START,
        1_000,
        gio::Cancellable::NONE,
    )
    .ok()
    .and_then(|reply| reply.try_child_value(0)?.as_variant()?.get::<bool>())
    .unwrap_or(false)
}

#[cfg(not(target_os = "linux"))]
fn tray_shown() -> bool {
    true
}
