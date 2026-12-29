//! Run automatically when a development installDist is present. The isolated
//! subprocess sets the JVM data directory without mutating the test runner's env.
use super::*;
use grimoire_reader::{ChapterDocument, ProgressEvent, ReadingCheckpoint, TopOfPage};
use std::{path::Path, process::Command as Process, time::Duration};
use tokio::sync::watch;

#[test]
fn live_epub_round_trip() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../..");
    let lib = root.join("sidecar/build/install/grimoire-sidecar/lib");
    if !lib.is_dir() {
        eprintln!("Skipping live JVM smoke until sidecar installDist is available");
        return;
    }
    if std::env::var_os("GRIMOIRE_TEST_CHILD").is_some() {
        let dir = grimoire_core::sidecar::default_data_dir().unwrap();
        assert!(dir.join("synthetic.epub").is_file());
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(smoke(&dir));
        return;
    }
    let dir = tempfile::tempdir().unwrap();
    assert!(
        Process::new("python3")
            .arg(root.join("rune-app/scripts/sample-epub.py"))
            .arg(dir.path().join("synthetic.epub"))
            .status()
            .unwrap()
            .success()
    );
    let mut child = Process::new(std::env::current_exe().unwrap());
    child
        .args(["--exact", "live::live_epub_round_trip", "--nocapture"])
        .env("GRIMOIRE_TEST_CHILD", "1")
        .env("GRIMOIRE_DATA_DIR", dir.path())
        .env("GRIMOIRE_SIDECAR_LIB", lib.canonicalize().unwrap())
        .env_remove("GRIMOIRE_EXTENSION");
    if let Some(home) = std::env::var_os("JAVA_HOME") {
        child.env(
            "GRIMOIRE_JAVA_BIN",
            Path::new(&home)
                .join("bin")
                .join(format!("java{}", std::env::consts::EXE_SUFFIX)),
        );
    }
    assert!(child.status().unwrap().success());
}

async fn wait(
    rx: &mut watch::Receiver<StartupState>,
    s: &mut State,
    name: &str,
    predicate: impl Fn(&ReaderState) -> bool,
) {
    tokio::time::timeout(Duration::from_secs(30), async {
        loop {
            let snap = rx.borrow_and_update().clone();
            assert!(
                !snap.exited,
                "engine exited at {name}: {:?}",
                snap.exit_error
            );
            s.receive(snap);
            if s.startup
                .state
                .as_ref()
                .is_some_and(|m| !m.busy && predicate(m))
            {
                break;
            }
            rx.changed().await.unwrap();
        }
    })
    .await
    .unwrap_or_else(|_| {
        panic!(
            "timeout at {name} ({:?}, {:?})",
            s.route,
            s.startup.state.as_ref().and_then(|m| m.error.as_deref())
        )
    });
}

async fn open(rx: &mut watch::Receiver<StartupState>, s: &mut State, rpc: &grimoire_core::Rpc) {
    let m = s.startup.state.as_ref().unwrap();
    let b = &m.library[0];
    assert_eq!(b.novel.title, "The Glass Harbor");
    rpc.call(Command::OpenSaved {
        source_id: b.source_id.clone(),
        novel_url: b.novel_url.clone(),
    })
    .await
    .unwrap();
    wait(rx, s, "detail", |m| {
        m.view == ViewName::Book && m.book.as_ref().is_some_and(|b| b.chapters.is_some())
    })
    .await;
    assert!(matches!(s.route, Route::BookDetail(_)));
    let chapters = s
        .startup
        .state
        .as_ref()
        .unwrap()
        .book
        .as_ref()
        .unwrap()
        .chapters
        .as_ref()
        .unwrap();
    assert_eq!(chapters.len(), 2);
    rpc.call(Command::Read {
        chapter_url: chapters[0].url.clone(),
    })
    .await
    .unwrap();
    wait(rx, s, "read", |m| {
        m.view == ViewName::Reader && !m.pages.is_empty()
    })
    .await;
    assert!(matches!(s.route, Route::Reader { .. }));
    assert!(
        s.reader
            .model
            .chapter_text()
            .text_of(0)
            .unwrap()
            .contains("Lantern 0")
    );
}

async fn smoke(dir: &Path) {
    // Local EPUB import emits plain pages. Parse the same original chapter's
    // XHTML too, and verify its rendered text against the real JVM projection.
    let content=Process::new("python3").args(["-c","import zipfile,sys;sys.stdout.buffer.write(zipfile.ZipFile(sys.argv[1]).read('one.xhtml'))"])
        .arg(dir.join("synthetic.epub")).output().unwrap();
    assert!(content.status.success());
    let original = ChapterDocument::parse(std::str::from_utf8(&content.stdout).unwrap());
    let mut s = State::default();
    let manager = SidecarManager::spawn();
    let mut rx = manager.subscribe();
    wait(&mut rx, &mut s, "startup", |m| m.view == ViewName::Library).await;
    assert_eq!(s.route, Route::Library);
    let pid = manager.process_id().unwrap();
    let rpc = manager.rpc().unwrap();
    rpc.call(Command::PrepareBookImport {
        path: dir.join("synthetic.epub").display().to_string(),
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "preview", |m| {
        m.book_import_preview.is_some()
    })
    .await;
    rpc.call(Command::ConfirmBookImport).await.unwrap();
    wait(&mut rx, &mut s, "import", |m| m.library.len() == 1).await;
    rpc.call(Command::ShowLibrary).await.unwrap();
    wait(&mut rx, &mut s, "library", |m| m.view == ViewName::Library).await;
    open(&mut rx, &mut s, &rpc).await;
    let r = &s.reader.model;
    assert_eq!(
        original.blocks[1].block.plain_text(),
        r.chapter_text().text_of(0).unwrap()
    );
    let top = TopOfPage::Text {
        ordinal: 22,
        letter: 5,
    };
    let checkpoint = ReadingCheckpoint::capture(r.flow().places(), r.chapter_text(), top);
    let cmd = views::reader::progress(
        s.startup.state.as_ref().unwrap(),
        ProgressEvent::Save {
            checkpoint,
            recording: true,
            final_save: true,
        },
    )
    .unwrap();
    rpc.call(cmd).await.unwrap();
    rpc.call(Command::FlushPosition).await.unwrap();
    rpc.call(Command::Back).await.unwrap();
    wait(&mut rx, &mut s, "back", |m| m.view == ViewName::Book).await;
    rpc.call(Command::ShowSettings).await.unwrap();
    wait(&mut rx, &mut s, "settings", |m| {
        m.view == ViewName::Settings
    })
    .await;
    rpc.call(Command::SetThemeMode {
        theme_mode: grimoire_core::ThemeMode::Dark,
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "theme", |m| {
        m.appearance.theme_mode == grimoire_core::ThemeMode::Dark
    })
    .await;
    for enabled in [false, true] {
        rpc.call(Command::SetHistoryRecording { enabled })
            .await
            .unwrap();
        wait(&mut rx, &mut s, "incognito", |m| {
            m.history_recording == enabled
        })
        .await;
    }
    for offline in [true, false] {
        rpc.call(Command::Offline { offline }).await.unwrap();
        wait(&mut rx, &mut s, "offline", |m| m.offline == offline).await;
    }
    rpc.call(Command::ShowExtensions).await.unwrap();
    wait(&mut rx, &mut s, "extensions", |m| {
        m.view == ViewName::Extensions
    })
    .await;
    assert_eq!(s.route, Route::Extensions);
    rpc.call(Command::ShowBrowse { home: true }).await.unwrap();
    wait(&mut rx, &mut s, "browse", |m| m.view == ViewName::Browse).await;
    assert_eq!(s.route, Route::Browse);
    manager.restart().unwrap();
    assert_reaped(pid);
    wait(&mut rx, &mut s, "relaunch", |m| {
        m.view == ViewName::Library && m.library.len() == 1
    })
    .await;
    let pid = manager.process_id().unwrap();
    let rpc = manager.rpc().unwrap();
    open(&mut rx, &mut s, &rpc).await;
    assert_eq!(s.reader.model.top_of_page(), top);
    rpc.notify("windowClosing").unwrap();
    manager.shutdown();
    assert_reaped(pid);
    assert!(
        !std::fs::read_to_string(dir.join("sidecar.log"))
            .unwrap()
            .contains("did not stop in time")
    );
    eprintln!("EPUB checkpoint 22:5 restored after JVM restart. Both children reaped.");
}

fn assert_reaped(pid: u32) {
    if cfg!(target_os = "linux") {
        assert!(!Path::new(&format!("/proc/{pid}")).exists());
    }
}
