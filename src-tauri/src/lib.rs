mod app_menu;
mod app_update;
mod biometric;
mod closing;
mod launch;
mod power;
mod repo_link;
mod save_png;
mod sidecar;
mod source_browser;
mod tray;
#[cfg(target_os = "linux")]
mod web_recovery;
mod window_state;

use serde::Serialize;
use serde_json::Value;
use sidecar::{DaemonSnapshot, SidecarManager};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::Arc;
use tauri::{Manager, RunEvent, State, WindowEvent};

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct StorageInfo {
    data_dir: String,
    database_bytes: u64,
    imported_books_bytes: u64,
    other_bytes: u64,
    cover_cache_bytes: u64,
    cover_cache_files: u64,
    extensions_bytes: u64,
    total_bytes: u64,
}

fn visit_files(path: &Path, visit: &mut impl FnMut(&Path, u64)) {
    let Ok(entries) = fs::read_dir(path) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(meta) = fs::symlink_metadata(&path) else {
            continue;
        };
        if meta.is_file() {
            visit(&path, meta.len());
        } else if meta.is_dir() {
            visit_files(&path, visit);
        }
    }
}

fn compute_storage_info(data_dir: &Path) -> StorageInfo {
    let mut info = StorageInfo {
        data_dir: data_dir.to_string_lossy().to_string(),
        ..Default::default()
    };
    // Count each file once, even while imports, downloads or the SQLite WAL are changing.
    visit_files(data_dir, &mut |path, bytes| {
        let relative = path.strip_prefix(data_dir).expect("file under data directory");
        let bucket = if relative.starts_with("cover-cache") {
            info.cover_cache_files += 1;
            &mut info.cover_cache_bytes
        } else if relative.starts_with("extensions") {
            &mut info.extensions_bytes
        } else if relative.starts_with("books")
            && matches!(relative.extension().and_then(|s| s.to_str()), Some("epub" | "txt"))
        {
            &mut info.imported_books_bytes
        } else if matches!(
            relative.to_str(),
            Some(
                "library.sqlite" | "library.sqlite-wal" | "library.sqlite-shm"
                    | "library.db" | "library.db-wal" | "library.db-shm"
            )
        ) {
            &mut info.database_bytes
        } else {
            &mut info.other_bytes
        };
        *bucket = bucket.saturating_add(bytes);
        info.total_bytes = info.total_bytes.saturating_add(bytes);
    });
    info
}

#[test]
fn storage_counts_imported_originals_once_and_accounts_for_every_byte() {
    let dir = std::env::temp_dir().join(format!("grimoire-storage-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    assert_eq!(compute_storage_info(&dir).total_bytes, 0);
    for (file, size) in [
        ("library.sqlite", 10),
        ("library.sqlite-wal", 3),
        ("books/a.epub", 7),
        ("books/b.txt", 11),
        ("books/.download.part", 2),
        ("cover-cache/01/a", 8),
        ("extensions/source.jar", 9),
        ("logs/activity", 4),
    ] {
        let path = dir.join(file);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, vec![0u8; size]).unwrap();
    }
    #[cfg(unix)]
    std::os::unix::fs::symlink(dir.join("books"), dir.join("link")).unwrap();
    let info = compute_storage_info(&dir);
    fs::remove_dir_all(dir).unwrap();
    assert_eq!(info.database_bytes, 13);
    assert_eq!(info.imported_books_bytes, 18);
    assert_eq!(info.cover_cache_bytes, 8);
    assert_eq!(info.cover_cache_files, 1);
    assert_eq!(info.extensions_bytes, 9);
    assert_eq!(info.other_bytes, 6);
    assert_eq!(info.total_bytes, 54);
}

fn resolve_data_dir(sidecar: &SidecarManager, create_if_missing: bool) -> Result<PathBuf, String> {
    let path = sidecar
        .snapshot()
        .data_dir
        .map(PathBuf::from)
        .or_else(sidecar::default_data_dir)
        .ok_or_else(|| "Grimoire data folder is unavailable.".to_string())?;
    if create_if_missing && !path.exists() {
        let _ = fs::create_dir_all(&path);
    }
    if !path.is_dir() {
        return Err("Grimoire data folder does not exist.".into());
    }
    Ok(path)
}

#[tauri::command]
async fn get_storage_info(sidecar: State<'_, Arc<SidecarManager>>) -> Result<StorageInfo, String> {
    let data_dir = resolve_data_dir(&sidecar, false)?;
    tokio::task::spawn_blocking(move || compute_storage_info(&data_dir))
        .await
        .map_err(|e| format!("Could not inspect storage: {e}"))
}

#[tauri::command]
fn open_data_folder(sidecar: State<'_, Arc<SidecarManager>>) -> Result<(), String> {
    let data_dir = resolve_data_dir(&sidecar, true)?;

    #[cfg(target_os = "windows")]
    let status = Command::new("explorer.exe").arg(&data_dir).spawn();

    #[cfg(target_os = "macos")]
    let status = Command::new("open").arg(&data_dir).spawn();

    #[cfg(all(unix, not(target_os = "macos")))]
    let status = Command::new("xdg-open").arg(&data_dir).spawn();

    status
        .map(|mut child| {
            let _ = std::thread::spawn(move || {
                let _ = child.wait();
            });
        })
        .map_err(|e| format!("Could not open data folder: {e}"))
}

#[tauri::command]
async fn save_report(window: tauri::WebviewWindow, report: String) -> Result<(), String> {
    use tauri_plugin_dialog::DialogExt;
    let dialog = window
        .dialog()
        .file()
        .set_parent(&window)
        .set_file_name("Grimoire-crash.txt")
        .add_filter("TXT", &["txt"]);
    tokio::task::spawn_blocking(move || {
        if let Some(file) = dialog.blocking_save_file() {
            let path = file.into_path().map_err(|_| "Invalid path")?;
            if !path
                .extension()
                .is_some_and(|ext| ext.eq_ignore_ascii_case("txt"))
            {
                return Err("Expected a text file".to_string());
            }
            fs::write(path, report).map_err(|_| "Write failed")?;
        }
        Ok(())
    })
    .await
    .map_err(|_| "Write failed")?
}

#[tauri::command]
fn get_initial_state(sidecar: State<'_, Arc<SidecarManager>>) -> DaemonSnapshot {
    sidecar.snapshot()
}

#[tauri::command]
async fn rpc_call(
    method: String,
    params: Option<Value>,
    sidecar: State<'_, Arc<SidecarManager>>,
) -> Result<Value, String> {
    biometric::check_public_method(&method)?;
    sidecar
        .query(&method, params.unwrap_or(Value::Object(Default::default())))
        .await
}

#[tauri::command]
async fn restart_sidecar(sidecar: State<'_, Arc<SidecarManager>>) -> Result<(), String> {
    // Waits for the engine to stop, which the window should not.
    let sidecar = Arc::clone(&sidecar);
    tokio::task::spawn_blocking(move || sidecar.restart())
        .await
        .map_err(|e| format!("Could not restart the Grimoire engine: {e}"))?
}

#[tauri::command]
fn open_external_url(url: String) -> Result<(), String> {
    let trimmed = url.trim();
    let valid_scheme = trimmed.starts_with("https://") || trimmed.starts_with("http://");
    let has_unsafe = trimmed.is_empty()
        || trimmed.len() > 2048
        || trimmed.chars().any(|c| {
            c.is_control()
                || c.is_whitespace()
                || matches!(c, '"' | '\'' | '<' | '>' | '\\' | '`' | '|')
        });
    if !valid_scheme || has_unsafe {
        return Err("Only safe http(s) URLs can be opened externally.".into());
    }

    #[cfg(target_os = "windows")]
    let status = Command::new("rundll32.exe")
        .arg("url.dll,FileProtocolHandler")
        .arg(trimmed)
        .spawn();

    #[cfg(target_os = "macos")]
    let status = Command::new("open").arg(trimmed).spawn();

    #[cfg(all(unix, not(target_os = "macos")))]
    let status = Command::new("xdg-open").arg(trimmed).spawn();

    status
        .map(|mut child| {
            let _ = std::thread::spawn(move || {
                let _ = child.wait();
            });
        })
        .map_err(|e| format!("Could not open browser: {e}"))
}

fn main_window_event(window: &tauri::Window, event: &WindowEvent) {
    match event {
        WindowEvent::CloseRequested { api, .. } => {
            // The window is hidden instead, now or while the app quits.
            api.prevent_close();
            let app = window.app_handle();
            if !tray::hide(app) {
                closing::quit(app);
            }
        }
        WindowEvent::Resized(_) | WindowEvent::Moved(_) => {
            let app = window.app_handle();
            if let Some(wv) = app.get_webview_window(window.label()) {
                window_state::save_throttled(app, &wv);
            }
        }
        WindowEvent::Focused(true) => {
            // Sync takes what other devices changed while the window was away.
            if let Some(sidecar) = window.app_handle().try_state::<Arc<SidecarManager>>() {
                sidecar.notify("windowFocused");
            }
        }
        _ => {}
    }
}

#[cfg(any(target_os = "macos", test))]
fn configure_mac_titlebar(window: &mut tauri::utils::config::WindowConfig) {
    window.decorations = true;
    window.title_bar_style = tauri::TitleBarStyle::Overlay;
    window.hidden_title = true;
    // tao (`inset_traffic_lights`) grows the native title-bar container to the button height (14pt)
    // plus y, measured from the window top, and leaves each button's bottom-origin y alone. On a
    // real Mac, button centers land at y - 2.25pt (y = 38 -> 35.75pt, y = 29 -> 26.75pt). For our
    // 32pt dedicated top strip (visual center 15.5–16.0pt above the 1pt bottom hairline), y = 18.0
    // puts the centers at 15.75pt on whole points (sharp on 1x and 2x screens) and sizes the native
    // title-bar container to 14 + 18 = 32pt so it never spills into the bar below.
    window.traffic_light_position = Some(tauri::utils::config::LogicalPosition { x: 12.0, y: 18.0 });
}

#[test]
fn mac_titlebar_preserves_window_geometry() {
    let mut window = tauri::utils::config::WindowConfig {
        decorations: false,
        width: 1240.0,
        height: 840.0,
        ..Default::default()
    };
    configure_mac_titlebar(&mut window);
    assert!(window.decorations && window.hidden_title);
    assert!(matches!(window.title_bar_style, tauri::TitleBarStyle::Overlay));
    assert_eq!((window.width, window.height), (1240.0, 840.0));
    let position = window.traffic_light_position.unwrap();
    assert_eq!((position.x, position.y), (12.0, 18.0));
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let mut builder = tauri::Builder::default();
    // Opening the app while it sits in the tray shows that window; a second copy could not open the same
    // library anyway. An app with a data folder of its own (development, smoke tests) runs beside the installed one.
    if std::env::var_os("GRIMOIRE_DATA_DIR").is_none() {
        builder = builder.plugin(tauri_plugin_single_instance::init(|app, args, _| {
            if app.try_state::<closing::Closing>().is_some_and(|c| c.reopen_with_args(&args)) {
                return;
            }
            tray::show_main_window(app);
            if !launch::is_quiet_launch_args(&args) {
                launch::mark_non_quiet(app);
            }
            if let [_, link] = args.as_slice() {
                repo_link::receive(app, link);
            }
        }));
    }
    let context = tauri::generate_context!();
    #[cfg(target_os = "macos")]
    let context = {
        let mut context = context;
        if let Some(main) = context.config_mut().app.windows.iter_mut().find(|w| w.label == "main") {
            configure_mac_titlebar(main);
        }
        context
    };
    #[cfg(target_os = "macos")]
    {
        builder = builder.on_menu_event(app_menu::handle_menu_event);
    }
    let app = builder
        .manage(launch::LaunchState::default())
        .manage(repo_link::PendingLink::default())
        .plugin(tauri_plugin_deep_link::init())
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .manage(app_update::AppUpdates::default())
        .manage(source_browser::SourceBrowser::default())
        .manage(tray::CloseToTray::default())
        .manage(closing::Closing::default())
        .setup(|app| {
            #[cfg(target_os = "macos")]
            if let Err(error) = app_menu::install(app.handle()) {
                eprintln!("[menu] could not build application menu: {error}");
            }
            if let Some(window) = app.get_webview_window("main") {
                window_state::restore(app.handle(), &window);
                #[cfg(target_os = "linux")]
                web_recovery::watch(&window);
            }
            #[cfg(target_os = "linux")]
            if std::env::var_os("GRIMOIRE_DATA_DIR").is_none() {
                use tauri_plugin_deep_link::DeepLinkExt;
                if let Err(error) = app.deep_link().register_all() {
                    eprintln!("Could not register grimoire links: {error}");
                }
            }
            let launch_args: Vec<_> = std::env::args_os().collect();
            if !launch::is_quiet_launch_args(&launch_args) {
                app.state::<launch::LaunchState>().mark_non_quiet();
            }
            if let [_, link] = launch_args.as_slice() {
                if let Some(link) = link.to_str() {
                    repo_link::receive(app.handle(), link);
                }
            }
            let manager = SidecarManager::spawn(app.handle().clone());
            app.manage(manager);
            // Sync's nudge socket closes before the computer sleeps and opens again after it wakes.
            power::watch(app.handle());
            Ok(())
        })
        .on_window_event(|window, event| {
            if source_browser::on_window_event(window, event) {
                return;
            }
            main_window_event(window, event);
        })
        .invoke_handler(tauri::generate_handler![
            launch::is_quiet_launch,
            repo_link::take_repo_link,
            get_initial_state,
            rpc_call,
            biometric::biometric_available,
            biometric::biometric_authenticate,
            restart_sidecar,
            open_external_url,
            get_storage_info,
            open_data_folder,
            tray::set_close_to_tray,
            closing::reader_flushed,
            app_menu::set_menu_item_states,
            window_state::toggle_window_maximize,
            save_png::save_png,
            save_report,
            source_browser::open_source_browser,
            source_browser::capture_source_browser,
            source_browser::clear_source_browser_site,
            app_update::get_app_version,
            app_update::check_app_update,
            app_update::download_app_update,
            app_update::install_app_update
        ])
        .build(context)
        .expect("error while building Grimoire Desktop");

    app.run(|app_handle, event| match event {
        RunEvent::Exit => closing::stop_engine(app_handle),
        #[cfg(target_os = "macos")]
        RunEvent::Opened { urls } => {
            if !urls.is_empty() {
                launch::mark_non_quiet(app_handle);
            }
            for url in urls {
                repo_link::receive(app_handle, url.as_str());
            }
        }
        // A click on the Dock icon while the window is hidden.
        #[cfg(target_os = "macos")]
        RunEvent::Reopen { has_visible_windows: false, .. }
            if !app_handle.state::<closing::Closing>().reopen() =>
        {
            tray::show_main_window(app_handle);
        }
        _ => {}
    });
}
