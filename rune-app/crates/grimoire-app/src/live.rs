//! Run automatically when a development installDist is present. The isolated
//! subprocess sets the JVM data directory without mutating the test runner's env.
use super::*;
use grimoire_reader::{ChapterDocument, ProgressEvent, ReadingCheckpoint, TopOfPage};
use std::{path::Path, process::Command as Process, time::Duration};
use tokio::sync::watch;

#[test]
fn live_epub_round_trip() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .ancestors()
        .nth(3)
        .unwrap();
    let lib = root.join("sidecar/build/install/grimoire-sidecar/lib");
    if !lib.is_dir() {
        assert!(
            std::env::var_os("GRIMOIRE_REQUIRE_LIVE_TEST").is_none(),
            "installDist required for live smoke"
        );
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
        Process::new(if cfg!(windows) { "python" } else { "python3" })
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
        .env("GRIMOIRE_SIDECAR_LIB", lib)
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
    // OpenSaved publishes an eager detail preview before it claims the
    // operation. ResumeSaved opens the stored book in one operation.
    rpc.call(Command::ResumeSaved {
        source_id: b.source_id.clone(),
        novel_url: b.novel_url.clone(),
    })
    .await
    .unwrap();
    wait(rx, s, "resume", |m| {
        matches!(m.view, ViewName::Book | ViewName::Reader)
            && m.book.as_ref().is_some_and(|b| b.chapters.is_some())
    })
    .await;
    let m = s.startup.state.as_ref().unwrap();
    let chapters = m.book.as_ref().unwrap().chapters.as_ref().unwrap();
    assert_eq!(chapters.len(), 2);
    if m.view == ViewName::Book {
        rpc.queue_for(
            Command::Read {
                chapter_url: chapters[0].url.clone(),
            },
            Some(&m.chapter_session),
        )
        .unwrap()
        .await
        .unwrap();
    }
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
    // Compare the stored chapter's rich JVM projection to the original XHTML.
    let content=Process::new(if cfg!(windows) { "python" } else { "python3" }).args(["-c","import zipfile,sys;sys.stdout.buffer.write(zipfile.ZipFile(sys.argv[1]).read('one.xhtml'))"])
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
    for method in [
        "windowFocused",
        "windowFocused",
        "userActive",
        "systemSleeping",
        "systemResumed",
        "networkReturned",
    ] {
        rpc.notify(method).unwrap();
    }
    rpc.call(Command::PrepareBookImport {
        path: dir.join("missing.epub").display().to_string(),
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "ack then model error", |m| {
        m.error.is_some()
    })
    .await;
    assert!(s.failure.is_some());
    s.dismiss_error();
    rpc.call(Command::ClearError).await.unwrap();
    wait(&mut rx, &mut s, "clear failure", |m| m.error.is_none()).await;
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
    let pages = &s.startup.state.as_ref().unwrap().pages;
    assert!(
        matches!(&pages[0], grimoire_core::ReaderPage::Text { html: Some(markup), .. }
        if markup.contains("<em>harbor</em>"))
    );
    assert!(
        matches!(pages.last(), Some(grimoire_core::ReaderPage::Image { url, .. })
        if url.starts_with("data:image/png;base64,"))
    );
    assert_eq!(r.document().blocks[0].block, original.blocks[1].block);
    assert!(r.document().blocks.last().unwrap().block.is_image());
    let top = TopOfPage::Text {
        ordinal: 22,
        letter: 5,
    };
    let model = s.startup.state.as_ref().unwrap();
    // A delayed save from a different session must not rewind the same chapter on restart.
    for (session, place) in [
        (model.chapter_session.as_str(), top),
        ("expired", TopOfPage::Start),
    ] {
        let checkpoint = ReadingCheckpoint::capture(r.flow().places(), r.chapter_text(), place);
        let cmd = views::reader::progress(
            model,
            ProgressEvent::Save {
                checkpoint,
                user_initiated: true,
                recording: true,
                final_save: true,
            },
        )
        .unwrap();
        rpc.queue_for(cmd, Some(session)).unwrap().await.unwrap();
        rpc.call(Command::FlushPosition).await.unwrap();
    }
    rpc.call(Command::Back).await.unwrap();
    wait(&mut rx, &mut s, "back", |m| m.view == ViewName::Book).await;
    assert!(matches!(s.route, Route::BookDetail(_)));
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
    rpc.call(Command::SetNetworkSettings(
        serde_json::json!({"userAgent":"TestReader/1",
        "doh":false,"systemProxy":true,"timeoutSeconds":15}),
    ))
    .await
    .unwrap();
    rpc.call(Command::SetLibraryUpdateSettings(
        serde_json::json!({"skipUnread":true,
        "skipStarted":true,"updateCategories":[-1]}),
    ))
    .await
    .unwrap();
    rpc.call(Command::SetReaderSettings(
        serde_json::json!({"desktopOptions":{
        "margins":32,"paginated":true,"rate":14,"autoAdvance":true}}),
    ))
    .await
    .unwrap();
    wait(&mut rx, &mut s, "reader and update preferences", |m| {
        m.reader_settings.desktop_options.is_some() && m.library_update_settings.skip_unread
    })
    .await;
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
    let persisted = s.startup.state.as_ref().unwrap();
    assert!(
        persisted.library_update_settings.skip_unread
            && persisted.library_update_settings.skip_started
    );
    assert_eq!(persisted.library_update_settings.update_categories, [-1]);
    let options = persisted.reader_settings.desktop_options.as_ref().unwrap();
    assert_eq!(options["margins"], 32);
    assert_eq!(options["paginated"], true);
    assert_eq!(options["rate"], 14);
    assert_eq!(options["autoAdvance"], true);
    let pid = manager.process_id().unwrap();
    let rpc = manager.rpc().unwrap();
    open(&mut rx, &mut s, &rpc).await;
    assert_eq!(s.reader.model.top_of_page(), top);
    rpc.call(Command::ShowLibrary).await.unwrap();
    wait(&mut rx, &mut s, "library again", |m| {
        m.view == ViewName::Library
    })
    .await;
    for (idx, name) in ["First", "Second"].into_iter().enumerate() {
        rpc.call(Command::CreateCategory { name: name.into() })
            .await
            .unwrap();
        wait(&mut rx, &mut s, "create category", |m| {
            m.categories.len() == idx + 1
        })
        .await;
    }
    let m = s.startup.state.as_ref().unwrap();
    let (first, second) = (m.categories[0].id, m.categories[1].id);
    let book = grimoire_core::BookRef::from(&m.library[0]);
    rpc.call(Command::ReorderCategories {
        ids: vec![second, first],
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "reorder", |m| m.categories[0].id == second).await;
    rpc.call(Command::RenameCategory {
        id: first,
        name: "Renamed".into(),
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "rename", |m| {
        m.categories.iter().any(|c| c.name == "Renamed")
    })
    .await;
    rpc.call(Command::SetDefaultCategory { id: Some(second) })
        .await
        .unwrap();
    wait(&mut rx, &mut s, "default", |m| m.categories[0].is_default).await;
    rpc.call(Command::BulkSetBookCategory {
        books: vec![book],
        category_id: Some(first),
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "move", |m| {
        m.library[0].category_id == Some(first)
    })
    .await;
    let unlock = |create| Command::UnlockHiddenShelves {
        pin: "1234".to_owned().into(),
        create,
        category_id: create.then_some(first),
        category_hidden: create.then_some(true),
    };
    rpc.call(unlock(true)).await.unwrap();
    wait(&mut rx, &mut s, "hide", |m| {
        m.categories.iter().any(|c| c.is_hidden)
    })
    .await;
    manager.restart().unwrap();
    assert_reaped(pid);
    wait(&mut rx, &mut s, "locked after restart", |m| {
        m.has_hidden_shelves && m.library.is_empty() && !m.hidden_shelves_unlocked
    })
    .await;
    let rpc = manager.rpc().unwrap();
    let pid = manager.process_id().unwrap();
    rpc.call(unlock(false)).await.unwrap();
    wait(&mut rx, &mut s, "unlock", |m| m.library.len() == 1).await;
    rpc.call(Command::RemoveHiddenShelfPin).await.unwrap();
    wait(&mut rx, &mut s, "pin removal preserves hiding", |m| {
        !m.hidden_shelf_pin_configured && m.has_hidden_shelves && m.library.is_empty()
    })
    .await;
    rpc.call(unlock(true)).await.unwrap();
    wait(&mut rx, &mut s, "recreate", |m| m.hidden_shelves_unlocked).await;
    rpc.call(Command::SetCategoryHidden {
        id: first,
        hidden: false,
    })
    .await
    .unwrap();
    wait(&mut rx, &mut s, "unhide", |m| !m.has_hidden_shelves).await;
    rpc.call(Command::DeleteCategory { id: first })
        .await
        .unwrap();
    wait(&mut rx, &mut s, "delete", |m| {
        m.categories.len() == 1 && m.library[0].category_id.is_none()
    })
    .await;
    rpc.notify("windowClosing").unwrap();
    rpc.notify("windowHidden").unwrap();
    manager.shutdown();
    assert_reaped(pid);
    assert!(
        !std::fs::read_to_string(dir.join("sidecar.log"))
            .unwrap()
            .contains("did not stop in time")
    );
    eprintln!(
        "EPUB checkpoint 22:5 restored after JVM restart. Category workflow verified and children reaped."
    );
}

fn assert_reaped(pid: u32) {
    if cfg!(target_os = "linux") {
        assert!(!Path::new(&format!("/proc/{pid}")).exists());
    }
}
