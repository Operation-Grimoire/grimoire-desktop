//! Native dialogs and desktop integration. Invoke dialogs from the UI thread.
use anyhow::{Result, ensure};
use rfd::FileDialog;
use std::path::PathBuf;
use url::Url;

pub fn import_book() -> Option<PathBuf> {
    FileDialog::new()
        .add_filter("Books", &["epub", "txt"])
        .pick_file()
}

pub fn import_books() -> Option<Vec<PathBuf>> {
    FileDialog::new()
        .add_filter("Books", &["epub", "txt"])
        .pick_files()
}

pub fn export_epub(suggested_name: &str) -> Option<PathBuf> {
    FileDialog::new()
        .add_filter("EPUB", &["epub"])
        .set_file_name(suggested_name)
        .save_file()
}

pub fn pick_folder() -> Option<PathBuf> {
    FileDialog::new().pick_folder()
}

pub fn pick_font() -> Option<PathBuf> {
    FileDialog::new()
        .add_filter("Fonts", &["ttf", "otf", "ttc"])
        .pick_file()
}

fn backup_dialog() -> FileDialog {
    FileDialog::new().add_filter("Grimoire backup", &["grimoire", "json", "gz"])
}

pub fn save_backup(suggested_name: &str) -> Option<PathBuf> {
    backup_dialog().set_file_name(suggested_name).save_file()
}

pub fn restore_backup() -> Option<PathBuf> {
    backup_dialog().pick_file()
}

fn external_url(input: &str) -> Result<Url> {
    let (scheme, rest) = input
        .split_once("://")
        .ok_or_else(|| anyhow::anyhow!("missing scheme"))?;
    ensure!(
        matches!(scheme.to_ascii_lowercase().as_str(), "http" | "https")
            && !rest.starts_with('/')
            && !input.contains('\\')
            && !input.contains(char::is_control),
        "only HTTP(S) addresses can be opened"
    );
    let url = Url::parse(input)?;
    ensure!(
        url.has_host() && url.username().is_empty() && url.password().is_none(),
        "invalid web address"
    );
    Ok(url)
}

pub fn open_external(input: &str) -> Result<()> {
    let url = external_url(input)?;
    open::that_detached(url.as_str())?;
    Ok(())
}

/// Install once on the main thread after NSApplication starts. Retain the menu
/// and queue its action IDs on the Rune event loop, including graceful quit.
#[cfg(target_os = "macos")]
pub fn install_menu(dispatch: impl Fn(String) + Send + Sync + 'static) -> muda::Result<muda::Menu> {
    use muda::{
        Menu, MenuEvent, MenuItem, PredefinedMenuItem as Native, Submenu,
        accelerator::{Accelerator, Code, Modifiers},
    };
    let item = |id: &str, label: &str| MenuItem::with_id(id, label, true, None);
    let shortcut = |id: &str, label: &str, code| {
        MenuItem::with_id(
            id,
            label,
            true,
            Some(Accelerator::new(Modifiers::META, code)),
        )
    };
    let app = Submenu::with_items(
        "Grimoire",
        true,
        &[
            &item("app.about", "About Grimoire"),
            &item("app.check_updates", "Check for Updates…"),
            &Native::separator(),
            &shortcut("app.settings", "Settings…", Code::Comma),
            &Native::separator(),
            &Native::services(None),
            &Native::separator(),
            &Native::hide(None),
            &Native::hide_others(None),
            &Native::show_all(None),
            &Native::separator(),
            &shortcut("app.quit", "Quit Grimoire", Code::KeyQ),
        ],
    )?;
    let file = Submenu::with_items(
        "File",
        true,
        &[
            &shortcut("file.import_book", "Import EPUB / TXT…", Code::KeyO),
            &item("file.sync_now", "Sync Now"),
            &Native::separator(),
            &Native::close_window(None),
        ],
    )?;
    let edit = Submenu::with_items(
        "Edit",
        true,
        &[
            &Native::undo(None),
            &Native::redo(None),
            &Native::separator(),
            &Native::cut(None),
            &Native::copy(None),
            &Native::paste(None),
            &Native::select_all(None),
        ],
    )?;
    let view = Submenu::with_items(
        "View",
        true,
        &[
            &shortcut("view.toggle_sidebar", "Toggle Sidebar", Code::Backslash),
            &Native::separator(),
            &item("view.library", "Library"),
            &item("view.updates", "Updates"),
            &item("view.browse", "Browse"),
            &item("view.downloads", "Downloads"),
            &item("view.extensions", "Extensions"),
            &Native::separator(),
            &Native::fullscreen(None),
        ],
    )?;
    let window = Submenu::with_items(
        "Window",
        true,
        &[
            &Native::minimize(None),
            &item("window.toggle_maximize", "Zoom"),
            &Native::separator(),
            &Native::close_window(None),
            &Native::bring_all_to_front(None),
        ],
    )?;
    let help = Submenu::with_items(
        "Help",
        true,
        &[
            &item("help.check_updates", "Check for Updates…"),
            &item("help.guided_tour", "Guided Tours"),
            &Native::separator(),
            &item("help.website", "Grimoire Website"),
            &item("help.release_notes", "Release Notes"),
            &item("help.report_issue", "Report an Issue"),
        ],
    )?;
    let menu = Menu::with_items(&[&app, &file, &edit, &view, &window, &help])?;
    MenuEvent::set_event_handler(Some(move |event: MenuEvent| dispatch(event.id.0)));
    menu.init_for_nsapp();
    window.set_as_windows_menu_for_nsapp();
    help.set_as_help_menu_for_nsapp();
    Ok(menu)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn external_links_are_canonical_http_only() {
        for url in [
            "file:///tmp/book",
            "javascript:alert(1)",
            "mailto:user@example.org",
            "grimoire://add-repo",
            "http:host",
            "https:///host",
            "https://user@host/",
            "https://host/\n",
            "ftp://host/",
            "https://",
        ] {
            assert!(external_url(url).is_err(), "{url}");
        }
        for url in [
            "HTTP://localhost:8080/",
            "https://example.org/books?q=test#chapter",
        ] {
            assert!(external_url(url).is_ok());
        }
    }
}
