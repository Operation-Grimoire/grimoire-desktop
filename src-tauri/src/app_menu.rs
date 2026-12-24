//! Native macOS application menu bar (Grimoire / File / Edit / View / Window / Help).
//!
//! Attached only on macOS so Windows and Linux frameless custom titlebars stay unobstructed.

#[cfg(target_os = "macos")]
use crate::{closing, tray, window_state};
#[cfg(target_os = "macos")]
use tauri::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem, Submenu, HELP_SUBMENU_ID, WINDOW_SUBMENU_ID};
#[cfg(target_os = "macos")]
use tauri::{AppHandle, Emitter, Manager};

#[cfg(any(target_os = "macos", test))]
pub const MENU_ACTION_EVENT: &str = "app-menu-action";

#[cfg(any(target_os = "macos", test))]
pub const ID_ABOUT: &str = "app.about";
#[cfg(any(target_os = "macos", test))]
pub const ID_CHECK_UPDATES: &str = "app.check_updates";
#[cfg(any(target_os = "macos", test))]
pub const ID_SETTINGS: &str = "app.settings";
#[cfg(any(target_os = "macos", test))]
pub const ID_QUIT: &str = "app.quit";
#[cfg(any(target_os = "macos", test))]
pub const ID_IMPORT_BOOK: &str = "file.import_book";
#[cfg(any(target_os = "macos", test))]
pub const ID_SYNC_NOW: &str = "file.sync_now";
#[cfg(any(target_os = "macos", test))]
pub const ID_TOGGLE_SIDEBAR: &str = "view.toggle_sidebar";
#[cfg(any(target_os = "macos", test))]
pub const ID_VIEW_LIBRARY: &str = "view.library";
#[cfg(any(target_os = "macos", test))]
pub const ID_VIEW_UPDATES: &str = "view.updates";
#[cfg(any(target_os = "macos", test))]
pub const ID_VIEW_BROWSE: &str = "view.browse";
#[cfg(any(target_os = "macos", test))]
pub const ID_VIEW_DOWNLOADS: &str = "view.downloads";
#[cfg(any(target_os = "macos", test))]
pub const ID_VIEW_EXTENSIONS: &str = "view.extensions";
#[cfg(any(target_os = "macos", test))]
pub const ID_WINDOW_TOGGLE_MAXIMIZE: &str = "window.toggle_maximize";
#[cfg(any(target_os = "macos", test))]
pub const ID_HELP_CHECK_UPDATES: &str = "help.check_updates";
#[cfg(any(target_os = "macos", test))]
pub const ID_HELP_GUIDED_TOUR: &str = "help.guided_tour";
#[cfg(any(target_os = "macos", test))]
pub const ID_HELP_WEBSITE: &str = "help.website";
#[cfg(any(target_os = "macos", test))]
pub const ID_HELP_RELEASE_NOTES: &str = "help.release_notes";
#[cfg(any(target_os = "macos", test))]
pub const ID_HELP_REPORT_ISSUE: &str = "help.report_issue";

#[cfg(any(target_os = "macos", test))]
pub const URL_WEBSITE: &str = "https://grimoireapp.org";
#[cfg(any(target_os = "macos", test))]
pub const URL_RELEASE_NOTES: &str = "https://github.com/Operation-Grimoire/grimoire-desktop/releases";
#[cfg(any(target_os = "macos", test))]
pub const URL_REPORT_ISSUE: &str = "https://github.com/Operation-Grimoire/grimoire-desktop/issues";

#[cfg(any(target_os = "macos", test))]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MenuRoute {
    FrontendAction(&'static str),
    OpenExternalUrl(&'static str),
    ToggleMaximize,
    Quit,
    Ignored,
}

#[cfg(any(target_os = "macos", test))]
pub fn route_menu_id(id: &str) -> MenuRoute {
    match id {
        ID_ABOUT => MenuRoute::FrontendAction("about"),
        ID_CHECK_UPDATES | ID_HELP_CHECK_UPDATES => MenuRoute::FrontendAction("check-updates"),
        ID_SETTINGS => MenuRoute::FrontendAction("settings"),
        ID_IMPORT_BOOK => MenuRoute::FrontendAction("import-book"),
        ID_SYNC_NOW => MenuRoute::FrontendAction("sync-now"),
        ID_TOGGLE_SIDEBAR => MenuRoute::FrontendAction("toggle-sidebar"),
        ID_VIEW_LIBRARY => MenuRoute::FrontendAction("nav-library"),
        ID_VIEW_UPDATES => MenuRoute::FrontendAction("nav-updates"),
        ID_VIEW_BROWSE => MenuRoute::FrontendAction("nav-browse"),
        ID_VIEW_DOWNLOADS => MenuRoute::FrontendAction("nav-downloads"),
        ID_VIEW_EXTENSIONS => MenuRoute::FrontendAction("nav-extensions"),
        ID_WINDOW_TOGGLE_MAXIMIZE => MenuRoute::ToggleMaximize,
        ID_QUIT => MenuRoute::Quit,
        ID_HELP_GUIDED_TOUR => MenuRoute::FrontendAction("guided-tour"),
        ID_HELP_WEBSITE => MenuRoute::OpenExternalUrl(URL_WEBSITE),
        ID_HELP_RELEASE_NOTES => MenuRoute::OpenExternalUrl(URL_RELEASE_NOTES),
        ID_HELP_REPORT_ISSUE => MenuRoute::OpenExternalUrl(URL_REPORT_ISSUE),
        _ => MenuRoute::Ignored,
    }
}

#[cfg(any(target_os = "macos", test))]
trait MenuItemEnabler {
    fn apply_enabled(&self, enabled: bool);
}

#[cfg(target_os = "macos")]
impl MenuItemEnabler for MenuItem<tauri::Wry> {
    fn apply_enabled(&self, enabled: bool) {
        let _ = self.set_enabled(enabled);
    }
}

#[cfg(any(target_os = "macos", test))]
struct DynamicMenuItems<T> {
    sync_now: T,
    import_book: T,
    app_check_updates: T,
    help_check_updates: T,
    nav_items: Vec<T>,
}

#[cfg(any(target_os = "macos", test))]
impl<T: MenuItemEnabler> DynamicMenuItems<T> {
    fn apply_states(
        &self,
        sync_enabled: bool,
        import_enabled: bool,
        check_updates_enabled: bool,
        nav_enabled: bool,
    ) {
        self.sync_now.apply_enabled(sync_enabled);
        self.import_book.apply_enabled(import_enabled);
        self.app_check_updates.apply_enabled(check_updates_enabled);
        self.help_check_updates.apply_enabled(check_updates_enabled);
        for item in &self.nav_items {
            item.apply_enabled(nav_enabled);
        }
    }
}

#[cfg(any(target_os = "macos", test))]
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ZoomTarget {
    FocusedMain,
    FocusedAuxiliary(String),
    ShowMain,
}

#[cfg(any(target_os = "macos", test))]
pub fn resolve_zoom_target<'a, I>(windows: I) -> ZoomTarget
where
    I: IntoIterator<Item = (&'a str, bool)>,
{
    for (label, focused) in windows {
        if focused {
            return if label == "main" {
                ZoomTarget::FocusedMain
            } else {
                ZoomTarget::FocusedAuxiliary(label.to_string())
            };
        }
    }
    ZoomTarget::ShowMain
}

#[cfg(target_os = "macos")]
pub fn install(app: &AppHandle) -> tauri::Result<()> {
    let about_item = MenuItem::with_id(app, ID_ABOUT, "About Grimoire", false, None::<&str>)?;
    let app_check_updates = MenuItem::with_id(app, ID_CHECK_UPDATES, "Check for Updates…", false, None::<&str>)?;
    let settings_item = MenuItem::with_id(app, ID_SETTINGS, "Settings…", false, Some("CmdOrCtrl+,"))?;
    let app_submenu = Submenu::with_items(
        app,
        "Grimoire",
        true,
        &[
            &about_item,
            &app_check_updates,
            &PredefinedMenuItem::separator(app)?,
            &settings_item,
            &PredefinedMenuItem::separator(app)?,
            &PredefinedMenuItem::services(app, None)?,
            &PredefinedMenuItem::separator(app)?,
            &PredefinedMenuItem::hide(app, Some("Hide Grimoire"))?,
            &PredefinedMenuItem::hide_others(app, None)?,
            &PredefinedMenuItem::show_all(app, None)?,
            &PredefinedMenuItem::separator(app)?,
            // Not the predefined item, which ends the app before the page can hand over what was read last.
            &MenuItem::with_id(app, ID_QUIT, "Quit Grimoire", true, Some("CmdOrCtrl+Q"))?,
        ],
    )?;

    let import_book = MenuItem::with_id(app, ID_IMPORT_BOOK, "Import EPUB / TXT…", false, Some("CmdOrCtrl+O"))?;
    let sync_now = MenuItem::with_id(app, ID_SYNC_NOW, "Sync Now", false, None::<&str>)?;
    let file_submenu = Submenu::with_items(
        app,
        "File",
        true,
        &[
            &import_book,
            &sync_now,
            &PredefinedMenuItem::separator(app)?,
            &PredefinedMenuItem::close_window(app, None)?,
        ],
    )?;

    let edit_submenu = Submenu::with_items(
        app,
        "Edit",
        true,
        &[
            &PredefinedMenuItem::undo(app, None)?,
            &PredefinedMenuItem::redo(app, None)?,
            &PredefinedMenuItem::separator(app)?,
            &PredefinedMenuItem::cut(app, None)?,
            &PredefinedMenuItem::copy(app, None)?,
            &PredefinedMenuItem::paste(app, None)?,
            &PredefinedMenuItem::select_all(app, None)?,
        ],
    )?;

    let view_library = MenuItem::with_id(app, ID_VIEW_LIBRARY, "Library", false, None::<&str>)?;
    let view_updates = MenuItem::with_id(app, ID_VIEW_UPDATES, "Updates", false, None::<&str>)?;
    let view_browse = MenuItem::with_id(app, ID_VIEW_BROWSE, "Browse", false, None::<&str>)?;
    let view_downloads = MenuItem::with_id(app, ID_VIEW_DOWNLOADS, "Downloads", false, None::<&str>)?;
    let view_extensions = MenuItem::with_id(app, ID_VIEW_EXTENSIONS, "Extensions", false, None::<&str>)?;
    let view_submenu = Submenu::with_items(
        app,
        "View",
        true,
        &[
            &MenuItem::with_id(app, ID_TOGGLE_SIDEBAR, "Toggle Sidebar", true, Some("CmdOrCtrl+\\"))?,
            &PredefinedMenuItem::separator(app)?,
            &view_library,
            &view_updates,
            &view_browse,
            &view_downloads,
            &view_extensions,
            &PredefinedMenuItem::separator(app)?,
            &PredefinedMenuItem::fullscreen(app, None)?,
        ],
    )?;

    let window_submenu = Submenu::with_id_and_items(
        app,
        WINDOW_SUBMENU_ID,
        "Window",
        true,
        &[
            &PredefinedMenuItem::minimize(app, None)?,
            &MenuItem::with_id(app, ID_WINDOW_TOGGLE_MAXIMIZE, "Zoom", true, None::<&str>)?,
            &PredefinedMenuItem::separator(app)?,
            &PredefinedMenuItem::close_window(app, None)?,
        ],
    )?;

    let help_check_updates =
        MenuItem::with_id(app, ID_HELP_CHECK_UPDATES, "Check for Updates…", false, None::<&str>)?;
    let help_guided_tours =
        MenuItem::with_id(app, ID_HELP_GUIDED_TOUR, "Guided Tours", false, None::<&str>)?;
    let help_submenu = Submenu::with_id_and_items(
        app,
        HELP_SUBMENU_ID,
        "Help",
        true,
        &[
            &help_check_updates,
            &help_guided_tours,
            &PredefinedMenuItem::separator(app)?,
            &MenuItem::with_id(app, ID_HELP_WEBSITE, "Grimoire Website", true, None::<&str>)?,
            &MenuItem::with_id(app, ID_HELP_RELEASE_NOTES, "Release Notes", true, None::<&str>)?,
            &MenuItem::with_id(app, ID_HELP_REPORT_ISSUE, "Report an Issue", true, None::<&str>)?,
        ],
    )?;

    let menu = Menu::with_items(
        app,
        &[
            &app_submenu,
            &file_submenu,
            &edit_submenu,
            &view_submenu,
            &window_submenu,
            &help_submenu,
        ],
    )?;

    app.set_menu(menu)?;
    app.manage(DynamicMenuItems {
        sync_now,
        import_book,
        app_check_updates,
        help_check_updates,
        nav_items: vec![
            about_item,
            settings_item,
            view_library,
            view_updates,
            view_browse,
            view_downloads,
            view_extensions,
            help_guided_tours,
        ],
    });
    Ok(())
}

#[cfg(target_os = "macos")]
pub fn handle_menu_event(app: &AppHandle, event: MenuEvent) {
    match route_menu_id(event.id().as_ref()) {
        MenuRoute::FrontendAction(action) => {
            tray::show_main_window(app);
            if let Some(window) = app.get_webview_window("main") {
                let _ = window.emit(MENU_ACTION_EVENT, action);
            }
        }
        MenuRoute::OpenExternalUrl(url) => {
            if let Err(error) = crate::open_external_url(url.to_string()) {
                eprintln!("[menu] could not open help link: {error}");
            }
        }
        MenuRoute::ToggleMaximize => {
            // Target whichever window currently has focus (e.g. the separate source browser)
            // before falling back to showing the main reader window.
            let windows = app.webview_windows();
            let focus_pairs: Vec<(&str, bool)> = windows
                .iter()
                .map(|(label, w)| (label.as_str(), w.is_focused().unwrap_or(false)))
                .collect();
            match resolve_zoom_target(focus_pairs) {
                ZoomTarget::FocusedMain => {
                    if let Some(window) = windows.get("main").cloned() {
                        tauri::async_runtime::spawn(async move {
                            if let Err(error) = window_state::toggle_maximize(&window).await {
                                eprintln!("[menu] could not toggle maximize: {error}");
                            }
                        });
                    }
                }
                ZoomTarget::FocusedAuxiliary(label) => {
                    if let Some(window) = windows.get(&label).cloned() {
                        tauri::async_runtime::spawn(async move {
                            if let Err(error) = window_state::toggle_standard_window(&window).await {
                                eprintln!("[menu] could not toggle maximize: {error}");
                            }
                        });
                    }
                }
                ZoomTarget::ShowMain => {
                    tray::show_main_window(app);
                    if let Some(window) = app.get_webview_window("main") {
                        tauri::async_runtime::spawn(async move {
                            if let Err(error) = window_state::toggle_maximize(&window).await {
                                eprintln!("[menu] could not toggle maximize: {error}");
                            }
                        });
                    }
                }
            }
        }
        MenuRoute::Quit => closing::quit(app),
        MenuRoute::Ignored => {}
    }
}

/// Synchronizes dynamic macOS menu item enabled states with live app state.
#[tauri::command]
pub fn set_menu_item_states(
    app: tauri::AppHandle,
    sync_enabled: bool,
    import_enabled: bool,
    check_updates_enabled: bool,
    nav_enabled: bool,
) {
    #[cfg(target_os = "macos")]
    {
        if let Some(items) = app.try_state::<DynamicMenuItems<MenuItem<tauri::Wry>>>() {
            items.apply_states(
                sync_enabled,
                import_enabled,
                check_updates_enabled,
                nav_enabled,
            );
        }
    }
    #[cfg(not(target_os = "macos"))]
    {
        let _ = (
            &app,
            sync_enabled,
            import_enabled,
            check_updates_enabled,
            nav_enabled,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_menu_id_routes_to_expected_action_or_url() {
        assert_eq!(MENU_ACTION_EVENT, "app-menu-action");
        assert_eq!(route_menu_id(ID_ABOUT), MenuRoute::FrontendAction("about"));
        assert_eq!(route_menu_id(ID_CHECK_UPDATES), MenuRoute::FrontendAction("check-updates"));
        assert_eq!(route_menu_id(ID_HELP_CHECK_UPDATES), MenuRoute::FrontendAction("check-updates"));
        assert_eq!(route_menu_id(ID_SETTINGS), MenuRoute::FrontendAction("settings"));
        assert_eq!(route_menu_id(ID_IMPORT_BOOK), MenuRoute::FrontendAction("import-book"));
        assert_eq!(route_menu_id(ID_SYNC_NOW), MenuRoute::FrontendAction("sync-now"));
        assert_eq!(route_menu_id(ID_TOGGLE_SIDEBAR), MenuRoute::FrontendAction("toggle-sidebar"));
        assert_eq!(route_menu_id(ID_VIEW_LIBRARY), MenuRoute::FrontendAction("nav-library"));
        assert_eq!(route_menu_id(ID_VIEW_UPDATES), MenuRoute::FrontendAction("nav-updates"));
        assert_eq!(route_menu_id(ID_VIEW_BROWSE), MenuRoute::FrontendAction("nav-browse"));
        assert_eq!(route_menu_id(ID_VIEW_DOWNLOADS), MenuRoute::FrontendAction("nav-downloads"));
        assert_eq!(route_menu_id(ID_VIEW_EXTENSIONS), MenuRoute::FrontendAction("nav-extensions"));
        assert_eq!(route_menu_id(ID_WINDOW_TOGGLE_MAXIMIZE), MenuRoute::ToggleMaximize);
        assert_eq!(route_menu_id(ID_QUIT), MenuRoute::Quit);
        assert_eq!(route_menu_id(ID_HELP_GUIDED_TOUR), MenuRoute::FrontendAction("guided-tour"));
        assert_eq!(route_menu_id(ID_HELP_WEBSITE), MenuRoute::OpenExternalUrl(URL_WEBSITE));
        assert_eq!(route_menu_id(ID_HELP_RELEASE_NOTES), MenuRoute::OpenExternalUrl(URL_RELEASE_NOTES));
        assert_eq!(route_menu_id(ID_HELP_REPORT_ISSUE), MenuRoute::OpenExternalUrl(URL_REPORT_ISSUE));
    }

    #[test]
    fn help_urls_are_strictly_https_allowlisted_and_tray_or_unknown_ids_are_ignored() {
        for url in [URL_WEBSITE, URL_RELEASE_NOTES, URL_REPORT_ISSUE] {
            assert!(url.starts_with("https://"), "expected https URL, got {url}");
        }
        assert_eq!(URL_WEBSITE, "https://grimoireapp.org");
        assert_eq!(
            URL_RELEASE_NOTES,
            "https://github.com/Operation-Grimoire/grimoire-desktop/releases"
        );
        assert_eq!(
            URL_REPORT_ISSUE,
            "https://github.com/Operation-Grimoire/grimoire-desktop/issues"
        );
        // Tray menu IDs and unknown IDs must never collide with app menu routing.
        for other in ["open", "update", "quit", "", "help.arbitrary", "javascript:alert(1)"] {
            assert_eq!(route_menu_id(other), MenuRoute::Ignored);
        }
    }

    #[test]
    fn zoom_target_prefers_focused_auxiliary_window_without_raising_main() {
        assert_eq!(
            resolve_zoom_target([("main", false), ("source-browser", true)]),
            ZoomTarget::FocusedAuxiliary("source-browser".to_string())
        );
        assert_eq!(
            resolve_zoom_target([("main", true), ("source-browser", false)]),
            ZoomTarget::FocusedMain
        );
        assert_eq!(
            resolve_zoom_target([("main", false), ("source-browser", false)]),
            ZoomTarget::ShowMain
        );
    }

    #[test]
    fn dynamic_menu_item_states_update_every_installed_item_group() {
        use std::cell::Cell;

        struct RecordingItem {
            id: &'static str,
            enabled: Cell<bool>,
        }

        impl RecordingItem {
            fn new(id: &'static str) -> Self {
                Self {
                    id,
                    enabled: Cell::new(false),
                }
            }
        }

        impl MenuItemEnabler for RecordingItem {
            fn apply_enabled(&self, enabled: bool) {
                self.enabled.set(enabled);
            }
        }

        let items = DynamicMenuItems {
            sync_now: RecordingItem::new(ID_SYNC_NOW),
            import_book: RecordingItem::new(ID_IMPORT_BOOK),
            app_check_updates: RecordingItem::new(ID_CHECK_UPDATES),
            help_check_updates: RecordingItem::new(ID_HELP_CHECK_UPDATES),
            nav_items: vec![
                RecordingItem::new(ID_ABOUT),
                RecordingItem::new(ID_SETTINGS),
                RecordingItem::new(ID_VIEW_LIBRARY),
                RecordingItem::new(ID_VIEW_UPDATES),
                RecordingItem::new(ID_VIEW_BROWSE),
                RecordingItem::new(ID_VIEW_DOWNLOADS),
                RecordingItem::new(ID_VIEW_EXTENSIONS),
                RecordingItem::new(ID_HELP_GUIDED_TOUR),
            ],
        };

        // First enable navigation items (idle app), then disable them (modal/busy) to verify both directions.
        items.apply_states(false, true, false, true);
        assert!(!items.sync_now.enabled.get());
        assert!(items.import_book.enabled.get());
        assert!(!items.app_check_updates.enabled.get());
        assert!(!items.help_check_updates.enabled.get());
        for item in &items.nav_items {
            assert!(item.enabled.get(), "expected {} to be enabled", item.id);
        }

        items.apply_states(true, false, true, false);
        assert!(items.sync_now.enabled.get());
        assert!(!items.import_book.enabled.get());
        assert!(items.app_check_updates.enabled.get());
        assert!(items.help_check_updates.enabled.get());
        assert_eq!(items.nav_items.len(), 8);
        for item in &items.nav_items {
            assert!(!item.enabled.get(), "expected {} to be disabled", item.id);
        }
    }
}
