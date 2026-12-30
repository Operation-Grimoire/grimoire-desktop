#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

use grimoire_app::{State, desktop};
use grimoire_core::{preview, sidecar::default_data_dir};
use grimoire_platform::{deep_link, single_instance};
use std::{
    sync::{Arc, Mutex, mpsc},
    time::Duration,
};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    grimoire_app::start_clock();
    let args = std::env::args().collect::<Vec<_>>();
    if args.len() == 2 && args[1] == "--version" {
        println!("{}", grimoire_core::APP_VERSION);
        return Ok(());
    }
    // Headless captures never open a library or forward arguments to a live instance.
    if args.iter().skip(1).any(|arg| arg.starts_with("--")) {
        desktop().run();
        return Ok(());
    }
    let dir = default_data_dir().ok_or("No data directory available")?;
    let app = desktop();
    let ui = app.handle();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()?;
    let Some(primary) = runtime.block_on(single_instance::acquire_or_forward(
        &dir,
        &args,
        move |argv| {
            let link = deep_link::from_args(&argv);
            ui.open();
            ui.update(move |s, tx| {
                tx.focus_window("main");
                if let Some(link) = link {
                    s.review_link(link);
                }
            });
        },
    ))?
    else {
        return Ok(());
    };
    let (tx, rx) = mpsc::channel();
    let preview_dir = dir.clone();
    std::thread::spawn(move || {
        let _ = tx.send(preview::read(&preview_dir));
    });
    let install = Arc::new(Mutex::new(None));
    let request = install.clone();
    let link = deep_link::from_args(&args);
    app.args(Vec::new())
        .init(move || {
            let mut state = State::default();
            state.preview = rx
                .recv_timeout(Duration::from_millis(16))
                .unwrap_or_default();
            state.install = request;
            if let Some(link) = link {
                state.review_link(link);
            }
            state
        })
        .try_run()?;
    // Rune has run the close hook and drained the JVM writer before replacement.
    let update = install.lock().unwrap().take();
    if let Some(file) = update {
        // Capture the current path before the bundle is atomically replaced.
        let executable = std::env::var_os("APPIMAGE")
            .map(std::path::PathBuf::from)
            .unwrap_or(std::env::current_exe()?);
        let result = file.install(&dir);
        drop(primary);
        if !cfg!(windows) || result.is_err() {
            #[cfg(target_os = "macos")]
            let executable = if result.is_ok() {
                let app = executable
                    .ancestors()
                    .nth(3)
                    .ok_or("missing app directory")?;
                grimoire_platform::updater::bundle_executable(app)?
            } else {
                executable
            };
            std::process::Command::new(executable).spawn()?;
        }
        result?;
    }
    Ok(())
}
