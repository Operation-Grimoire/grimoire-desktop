use grimoire_app::{State, desktop};
use grimoire_core::{preview, sidecar::default_data_dir};
use std::{sync::mpsc, time::Duration};

fn main() {
    // Never read local titles during CLI captures. Overlap disk I/O with Rune setup,
    // and allow at most one frame of extra wait on a cold or unavailable drive.
    if std::env::args_os().len() == 1
        && let Some(dir) = default_data_dir()
    {
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let _ = tx.send(preview::read(&dir));
        });
        desktop()
            .init(move || {
                let mut state = State::default();
                state.preview = rx
                    .recv_timeout(Duration::from_millis(16))
                    .unwrap_or_default();
                state
            })
            .run();
    } else {
        desktop().run();
    }
}
