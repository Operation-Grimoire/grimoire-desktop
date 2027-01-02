//! Use the integrated window for every capture, including both activity feeds.
use super::*;
use std::fs;

/// Rune's built-in Windows caption buttons live in its own chrome namespace. Their labels come
/// from the OS label set, not Grimoire's translations, so exclude only these exact nodes.
fn is_rune_caption_node(node: &serde_json::Value) -> bool {
    matches!(
        node["key"].as_str(),
        Some("rune-caption-minimize" | "rune-caption-maximize" | "rune-caption-close")
    )
}

fn reader_ar_visible_text(nodes: &[serde_json::Value], app_name: &str) -> String {
    nodes
        .iter()
        .filter(|node| !is_rune_caption_node(node))
        .flat_map(|node| {
            [node["text"].as_str(), node["label"].as_str()]
                .into_iter()
                .flatten()
        })
        .filter(|text| *text != app_name)
        .collect::<Vec<_>>()
        .join(" ")
}

fn compact(s: &mut State, locale: &str) {
    *s = updates::tests::scene(updates::tests::sample(false), locale);
    s.collapsed = true;
    Arc::make_mut(s.startup.state.as_mut().unwrap()).offline = true;
}
fn recovery(s: &mut State, locale: &str) {
    s.scene(locale, true);
    s.startup.startup_phase = StartupPhase::Exited;
    s.startup.startup_error = Some("internal diagnostic".into());
}

fn alert_scene(s: &mut State, locale: &str) {
    book_detail::scene_remote(s);
    s.i18n.set_locale(locale);
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.cloud = None;
    m.sources[0].epub = Some(false);
    m.book.as_mut().unwrap().alerts.notify = true;
}

fn offer(s: &mut State, ar: bool) {
    reader::scene(s, ar);
    s.reader.model.settings.show_book_percent = true;
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.history_recording = false;
    m.place_offer = Some(grimoire_core::PlaceOffer::Further {
        fraction: 0.65,
        percent: 65.,
    });
    m.browser_challenge = Some(grimoire_core::BrowserChallenge {
        site: "example.org".into(),
        url: "https://example.org/".into(),
        retryable: true,
        error: None,
    });
}
fn quick(s: &mut State, locale: &str) {
    browse::scene(s, locale);
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.quick_view = Some(grimoire_core::QuickView {
        source_name: "Harbour Reads".into(),
        novel: grimoire_core::Novel {
            title: "The Lantern Road".into(),
            ..Default::default()
        },
        chapter_count: Some(42),
        ..Default::default()
    });
}
fn series(s: &mut State, locale: &str) {
    s.scene(locale, false);
    s.settings.prefs.show_novel_updates = true;
    s.route = Route::NovelUpdates;
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.view = ViewName::NovelUpdates;
    m.novel_updates = Some(grimoire_core::NovelUpdatesState {
        series: Some(grimoire_core::SeriesPanel {
            series: Some(grimoire_core::NuSeries {
                title: "The Lantern Road".into(),
                genres: vec!["Adventure".into()],
                rating: Some(4.5),
                ..Default::default()
            }),
            ..Default::default()
        }),
        ..Default::default()
    });
}

fn later_results(s: &mut State, locale: &str) {
    book_detail::scene_migrate_recovery(s);
    s.i18n.set_locale(locale);
    s.migrate.chosen = None;
    s.migrate.result_page = 1;
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap())
        .migration
        .as_mut()
        .unwrap();
    let sample = m.results[0].clone();
    m.results = (0..5)
        .map(|id| {
            let mut result = sample.clone();
            result.source_id = id.to_string();
            result.novels = (0..6)
                .map(|j| grimoire_core::Novel {
                    url: format!("match-{id}-{j}"),
                    ..sample.novels[0].clone()
                })
                .collect();
            result
        })
        .collect();
}

fn review(s: &mut State, locale: &str) {
    book_detail::audit_scene(s, locale, "book");
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    let book = m.book.as_mut().unwrap();
    book.novel.description = None;
    book.recovery = vec![grimoire_core::RecoveryItem {
        id: 1,
        title: if locale == "ar" {
            "الخريطة القديمة"
        } else {
            "The Old Map"
        }
        .into(),
        url: "/map".into(),
        has_copy: true,
        read: Some(true),
        place: true,
        reason: "SAVED".into(),
    }];
    book.chapters.as_mut().unwrap()[0].withheld = true;
    if locale == "ar" {
        book.novel.title = "جزيرة الكنز".into();
        book.novel.author = Some("روبرت لويس ستيفنسون".into());
        book.novel.genres.clear();
        for (i, ch) in book.chapters.as_mut().unwrap().iter_mut().enumerate() {
            ch.name = format!("الفصل {}", i + 1);
        }
    }
}

fn incomplete(s: &mut State) {
    settings::hardening_scene(s, SettingsTab::Backup, "en");
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.upgrade_available = true;
    m.omissions = 3;
    m.omission_warning = true;
    m.backup_review = true;
    m.kept_complete = true;
    m.auto_backup.enabled = true;
    m.auto_backup.folder = "Documents/Backups".into();
}

#[test]
fn integrated_gallery() {
    let root = std::env::temp_dir().join("rune-integrated-shots");
    fs::create_dir_all(&root).unwrap();
    type Scene = (&'static str, bool, u32, fn(&mut State));
    let scenes: &[Scene] = &[
        ("book-recovery-review-light", false, 1280, |s| {
            review(s, "en")
        }),
        ("book-recovery-review-dark", true, 1280, |s| review(s, "en")),
        ("recovery-ar-rtl-960", false, 960, |s| review(s, "ar")),
        ("book-review-status-light", false, 1280, |s| {
            review(s, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            let items = &mut m.book.as_mut().unwrap().recovery;
            items.push(grimoire_core::RecoveryItem {
                id: 2,
                title: "The Black Spot".into(),
                read: Some(false),
                ..Default::default()
            });
            items.push(grimoire_core::RecoveryItem {
                id: 3,
                title: "The Letter".into(),
                place: true,
                ..Default::default()
            });
        }),
        ("settings-restore-review-light", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::Backup, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.backup_notice = Some("Restored 1 novel".into());
            m.reviewed = 3;
        }),
        ("settings-restore-clean-light", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::Backup, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.backup_notice = Some("Restored 1 novel".into());
        }),
        ("settings-incomplete-first-light", false, 1280, |s| {
            incomplete(s);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.kept_complete = false;
            m.upgrade_available = false;
        }),
        ("settings-backup-review-light", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::Backup, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.backup_notice = Some("Backed up 1 novel".into());
            m.backup_mergeable = Some(1);
            m.backup_imports = Some(0);
            m.backup_review = true;
        }),
        ("settings-partial-export-dark", true, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::Backup, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.partial_export = true;
            m.partial_omissions = 3;
            s.modals.dialog = Some(modals::Dialog::Partial);
        }),
        ("settings-incomplete-backup-light", false, 1280, incomplete),
        ("settings-incomplete-backup-dark", true, 1280, incomplete),
        ("reader-recovery-readonly-dark", true, 1280, |s| {
            reader::scene(s, false);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.recovery_open = true;
            s.reader.model.set_speech(None);
            s.reader.model.read_only = true;
            s.reader.model.set_recording(false);
        }),
        ("polish-card-de", false, 960, |s| {
            book_detail::audit_scene(s, "de", "share")
        }),
        ("polish-card-ar", true, 960, |s| {
            book_detail::audit_scene(s, "ar", "share")
        }),
        ("polish-cover-ar", true, 960, |s| {
            book_detail::audit_scene(s, "ar", "cover")
        }),
        ("polish-edit-en", false, 960, |s| {
            book_detail::audit_scene(s, "en", "edit")
        }),
        ("polish-jump-de", false, 960, |s| {
            book_detail::audit_scene(s, "de", "jump")
        }),
        ("polish-rating-ar", true, 960, |s| {
            book_detail::audit_scene(s, "ar", "rating")
        }),
        ("polish-latin-ar", false, 1280, |s| {
            book_detail::audit_scene(s, "ar", "book")
        }),
        ("polish-drawer-ar", true, 960, |s| {
            browse::filter_scene(s, "ar")
        }),
        ("polish-drawer-de", false, 960, |s| {
            browse::filter_scene(s, "de")
        }),
        ("polish-palettes-de", false, 960, |s| {
            settings::hardening_scene(s, SettingsTab::Appearance, "de")
        }),
        ("polish-tray-ar", true, 960, |s| {
            settings::hardening_scene(s, SettingsTab::Library, "ar")
        }),
        ("polish-backup-de", false, 960, |s| {
            settings::hardening_scene(s, SettingsTab::Backup, "de");
            let m = std::sync::Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.backup_notice = Some("Backed up 0 novels".into());
            m.backup_mergeable = Some(0);
            m.backup_imports = Some(2);
        }),
        ("polish-update-en", false, 960, |s| {
            settings::hardening_scene(s, SettingsTab::About, "en");
            s.modals.dialog = Some(modals::Dialog::Updates(settings::UpdateCheck::Failed));
        }),
        ("polish-import-de", false, 960, |s| {
            library::grid_scene(s);
            s.i18n.set_locale("de");
            let m = std::sync::Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.book_import_preview = Some(grimoire_core::BookImportPreview {
                title: "Treasure Island".into(),
                author: Some("Robert Louis Stevenson".into()),
                in_library: true,
                chapter_count: 34,
            });
            modals::receive(s);
        }),
        ("polish-grid-forest", false, 960, |s| {
            library::grid_scene(s);
            std::sync::Arc::make_mut(s.startup.state.as_mut().unwrap())
                .appearance
                .color_theme = grimoire_core::ColorTheme::Forest;
        }),
        ("polish-grid-dark", true, 960, library::grid_scene),
        ("polish-reader-hidden", false, 960, |s| {
            reader::scene(s, false);
            s.reader.model.chrome_visible = false;
            s.reader.model.set_speech(None);
        }),
        ("polish-picker-ar", true, 960, |s| {
            reader::picker_scene(s, true)
        }),
        ("polish-reader-paged", true, 960, |s| {
            reader::scene(s, false);
            s.reader.model.settings.mode = grimoire_reader::ReadingMode::Paginated;
        }),
        ("polish-activity-ar", true, 960, |s| {
            *s = updates::tests::scene(updates::tests::sample(true), "ar")
        }),
        ("polish-history-ar", false, 1280, |s| {
            *s = updates::tests::scene(history::tests::sample(), "ar")
        }),
        ("polish-extensions-ar", false, 1280, |s| {
            extensions::scene(s, false);
            s.i18n.set_locale("ar");
        }),
        ("polish-sources-ar", true, 960, |s| browse::scene(s, "ar")),
        ("polish-find-en-light", false, 1280, |s| {
            reader::scene(s, false);
            s.reader
                .model
                .set_app_theme(grimoire_reader::Palette::Ocean, false, false);
            s.reader.model.set_speech(None);
            s.reader.model.set_find_query("road");
        }),
        ("polish-find-ar-dark", true, 1280, |s| {
            reader::scene(s, true);
            let r = &mut s.reader.model;
            r.set_find_query("طريق");
        }),
        ("polish-settings-en-light", false, 1280, |s| {
            reader::scene(s, false);
            s.reader
                .model
                .set_app_theme(grimoire_reader::Palette::Ocean, false, false);
            s.reader.model.set_speech(None);
            s.reader.model.settings_open = true;
        }),
        ("polish-settings-ar-dark", true, 1280, |s| {
            reader::scene(s, true);
            s.reader.model.settings_open = true;
        }),
        (
            "polish-chapters",
            false,
            1280,
            book_detail::chapter_actions_scene,
        ),
        ("polish-pin", false, 1280, modals::incorrect_pin_scene),
        ("polish-browse", false, 1280, |s| {
            browse::scene(s, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.browse_source = Some("10".into());
            m.browse_mode = Some(grimoire_core::BrowseMode::Popular);
            m.browse_modes = vec![
                grimoire_core::BrowseMode::Popular,
                grimoire_core::BrowseMode::Latest,
            ];
            m.error = Some("InternalException".into());
        }),
        ("24-picker-en", false, 1280, |s| {
            reader::picker_scene(s, false)
        }),
        ("24-picker-ar", true, 960, |s| reader::picker_scene(s, true)),
        ("25-results-en", false, 1280, |s| later_results(s, "en")),
        ("25-results-ar", true, 960, |s| later_results(s, "ar")),
        ("26-about-en", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::About, "en")
        }),
        ("26-about-ar", true, 960, |s| {
            settings::hardening_scene(s, SettingsTab::About, "ar")
        }),
        ("20-cloud-only-en", false, 1280, |s| {
            book_detail::cloud_only_warning(s, "en")
        }),
        ("20-cloud-only-ar", true, 960, |s| {
            book_detail::cloud_only_warning(s, "ar")
        }),
        ("21-reader-prefs-en", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::Reader, "en")
        }),
        ("21-reader-prefs-ar", true, 960, |s| {
            settings::hardening_scene(s, SettingsTab::Reader, "ar")
        }),
        ("22-compact-en", false, 1280, |s| compact(s, "en")),
        ("22-compact-ar", true, 960, |s| compact(s, "ar")),
        ("23-recovery-en", false, 1280, |s| recovery(s, "en")),
        ("23-recovery-ar", true, 960, |s| recovery(s, "ar")),
        ("18-alerts-en", false, 1280, |s| alert_scene(s, "en")),
        ("18-alerts-ar", true, 960, |s| alert_scene(s, "ar")),
        (
            "19-delete-en",
            false,
            1280,
            book_detail::scene_delete_warning,
        ),
        ("19-delete-ar", true, 960, |s| {
            book_detail::scene_delete_warning(s);
            s.i18n.set_locale("ar");
        }),
        ("10-categories-en", false, 1280, |s| {
            library::editor_scene(s, false)
        }),
        ("10-categories-ar", true, 960, |s| {
            library::editor_scene(s, true)
        }),
        ("11-offer-en", false, 1280, |s| offer(s, false)),
        ("11-offer-ar", true, 960, |s| offer(s, true)),
        ("12-quick-en", false, 1280, |s| quick(s, "en")),
        ("12-quick-ar", true, 960, |s| quick(s, "ar")),
        ("13-series-en", false, 1280, |s| series(s, "en")),
        ("13-series-ar", true, 960, |s| series(s, "ar")),
        ("14-speech-en", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::ReadAloud, "en")
        }),
        ("14-speech-ar", true, 960, |s| {
            settings::hardening_scene(s, SettingsTab::ReadAloud, "ar")
        }),
        ("15-privacy-en", false, 1280, |s| {
            settings::hardening_scene(s, SettingsTab::Privacy, "en")
        }),
        ("15-privacy-ar", true, 960, |s| {
            settings::hardening_scene(s, SettingsTab::Privacy, "ar")
        }),
        ("16-migration-ar", true, 960, |s| {
            book_detail::scene_migrate_recovery(s);
            s.i18n.set_locale("ar");
        }),
        ("17-downloads-ar", true, 960, |s| {
            *s = updates::tests::scene(downloads::tests::sample(), "ar")
        }),
        ("01-library-grid-light", false, 1280, library::grid_scene),
        (
            "02-book-detail-menu-dark",
            true,
            1280,
            book_detail::scene_local_menu,
        ),
        ("03-reader-readaloud-dark", true, 1280, |s| {
            reader::scene(s, false)
        }),
        ("04-reader-ar-rtl-dark", true, 1280, |s| {
            reader::scene(s, true)
        }),
        ("04b-reader-ar-settings", true, 1280, |s| {
            reader::scene(s, true);
            s.reader.model.settings_open = true;
        }),
        ("04c-reader-ar-find", true, 1280, |s| {
            reader::scene(s, true);
            s.reader.model.settings.mode = grimoire_reader::ReadingMode::Paginated;
            s.reader.model.open_find();
        }),
        ("04d-reader-ar-voice", true, 1280, |s| {
            reader::scene(s, true);
            s.reader
                .model
                .set_speech(Some(grimoire_reader::SpokenRange {
                    ordinal: 1,
                    chars: None,
                }));
            s.reader.speech.choosing_voice = true;
            s.settings.voices = vec!["ليلى".into(), "فارس".into()];
        }),
        ("05-browse-extensions-light", false, 1280, |s| {
            browse::scene(s, "en")
        }),
        ("05b-extensions-offers-light", false, 1280, |s| {
            extensions::scene(s, true)
        }),
        ("05c-extensions-no-offers-light", false, 1280, |s| {
            extensions::scene(s, false)
        }),
        ("06-updates-history-dark", true, 1280, |s| {
            *s = updates::tests::scene(updates::tests::sample(false), "en")
        }),
        ("06b-history-incognito-dark", true, 1280, |s| {
            *s = updates::tests::scene(history::tests::sample(), "en")
        }),
        ("06c-downloads-dark", true, 1280, |s| {
            *s = updates::tests::scene(downloads::tests::sample(), "en")
        }),
        (
            "07-settings-account-paused-light",
            false,
            1280,
            settings::paused_scene,
        ),
        ("08-app-ar-rtl-960", true, 960, library::arabic_scene),
        (
            "09-migrate-recovery-light",
            false,
            1280,
            book_detail::scene_migrate_recovery,
        ),
    ];
    let mut warnings = Vec::new();
    for &(name, dark, w, scene) in scenes {
        let root = if name.starts_with("polish-") {
            std::env::temp_dir().join("rune-polish-batch1-shots")
        } else {
            root.clone()
        };
        fs::create_dir_all(&root).unwrap();
        let mut state = State::default();
        scene(&mut state);
        let height = if name.starts_with("polish-settings") {
            1080
        } else if name.starts_with("book-recovery-review") || name == "book-review-status-light" {
            820
        } else if name == "reader-recovery-readonly-dark" {
            888
        } else if w == 960 {
            720
        } else {
            800
        };
        let png = root.join(format!("{name}.png"));
        let tree = root.join(format!("{name}.json"));
        let size = format!("{w}x{height}");
        crate::desktop()
            .with_state(state)
            .args(
                [
                    "--theme",
                    if dark { "dark" } else { "light" },
                    "--size",
                    &size,
                    "--scale",
                    "1",
                    "--settle",
                    "--snap",
                    png.to_str().unwrap(),
                    "--tree",
                    tree.to_str().unwrap(),
                ]
                .map(String::from),
            )
            .try_run()
            .unwrap();
        let data = fs::read(png).unwrap();
        assert_eq!(&data[..8], b"\x89PNG\r\n\x1a\n");
        assert_eq!(&data[16..20], &w.to_be_bytes());
        let tree: serde_json::Value = serde_json::from_slice(&fs::read(tree).unwrap()).unwrap();
        assert_eq!(tree["dark_system"], dark);
        if tree["warnings"] != serde_json::json!([]) {
            warnings.push((name, tree["warnings"].clone()));
        }
        let nodes = tree["elements"].as_array().unwrap();
        assert!(nodes.len() > 10, "{name}");
        match name {
            "book-review-status-light" => {
                for key in ["review.read", "review.unread", "review.place"] {
                    let label = I18n::new("en").t(key);
                    assert!(
                        nodes
                            .iter()
                            .any(|n| n["text"].as_str().is_some_and(|t| t.contains(&label))),
                        "{key}"
                    );
                }
            }
            "settings-restore-review-light" => {
                let label = I18n::new("en").t_args("review.restored", &[("count", "3")]);
                assert!(nodes.iter().any(|n| n["text"] == label));
            }
            "settings-restore-clean-light" => {
                assert!(!nodes.iter().any(|n| {
                    n["text"]
                        .as_str()
                        .is_some_and(|t| t.contains("Entries sent to review"))
                }));
            }
            "settings-incomplete-first-light" => {
                let label = I18n::new("en").t_args("review.count", &[("count", "3")]);
                assert!(nodes.iter().any(|n| n["text"] == label));
                assert!(!nodes.iter().any(|n| {
                    n["text"]
                        .as_str()
                        .is_some_and(|t| t.contains("last complete backup"))
                }));
            }
            "settings-backup-review-light" => {
                assert!(nodes.iter().any(|n| {
                    n["text"]
                        .as_str()
                        .is_some_and(|t| t.contains("Saved chapters to review"))
                }));
                assert!(
                    !nodes
                        .iter()
                        .any(|n| n["text"] == "Incomplete automatic backup")
                );
            }
            "polish-find-en-light" | "polish-find-ar-dark" => {
                let count = if dark { "1 من 4" } else { "1 of 4" };
                assert!(
                    nodes
                        .iter()
                        .any(|n| n["key"] == "find-status" && n["text"] == count),
                    "{name}"
                );
            }
            "polish-tray-ar" => assert!(nodes.iter().any(|n| n["key"] == "updates-all"
                && n["label"].as_str().is_some_and(|s| s.starts_with('✓')))),
            "polish-card-ar" | "polish-card-de" => {
                for key in [
                    "share.synopsis",
                    "share.yourRating",
                    "share.readingProgress",
                ] {
                    assert!(
                        nodes.iter().any(|n| n["key"] == key
                            && n["label"].as_str().is_some_and(|s| s.starts_with('✓'))),
                        "{name} {key}"
                    );
                }
                for key in [
                    "bd-share-card",
                    "share.readingProgress",
                    "bd-share-copy",
                    "bd-share-save",
                    "bd-share-image",
                ] {
                    assert!(nodes.iter().any(|n| n["key"] == key), "{name} {key}");
                }
            }
            "polish-jump-de" => assert!(nodes.iter().any(|n| n["key"] == "bd-jump-input")),
            "polish-cover-ar" => {
                let rect = |key: &str| &nodes.iter().find(|n| n["key"] == key).unwrap()["rect"];
                let bottom =
                    |r: &serde_json::Value| r[1].as_f64().unwrap() + r[3].as_f64().unwrap();
                assert!(bottom(rect("bd-lightbox-image")) < bottom(rect("bd-lightbox-dialog")));
            }
            "polish-pin" => assert!(
                nodes
                    .iter()
                    .any(|n| n["text"] == I18n::new("en").t("hidden.incorrectPin"))
            ),
            "polish-browse" => {
                assert!(!tree.to_string().contains("InternalException"));
                assert!(
                    nodes
                        .iter()
                        .any(|n| n["text"] == I18n::new("en").t("errors.actionFailed"))
                );
            }
            "polish-chapters" => {
                for key in [
                    "bd-sticky-title",
                    "bd-top",
                    "bd-previous-read",
                    "bd-previous-unread",
                ] {
                    assert!(nodes.iter().any(|n| n["key"] == key), "{key}");
                }
            }
            _ => {}
        }
        if name == "04b-reader-ar-settings" {
            let i = I18n::new("ar");
            for (key, setting) in [
                ("size", "settings.fontSize"),
                ("lh", "settings.lineHeight"),
                ("sp", "settings.paragraphSpacing"),
            ] {
                for (button, verb) in [
                    ("inc", "settings.increaseNamed"),
                    ("dec", "settings.decreaseNamed"),
                ] {
                    let label = i.t_args(verb, &[("name", &i.t(setting))]);
                    let id = format!("{key}-{button}");
                    assert!(nodes.iter().any(|n| n["key"] == id && n["label"] == label));
                }
            }
        }
        if name.starts_with("24-picker") {
            assert!(
                nodes.iter().any(|n| n["key"] == "chapter-picker-panel"),
                "{name}"
            );
            let locale = if name.ends_with("ar") { "ar" } else { "en" };
            let chapter = I18n::new(locale).t_args("bookLocker.chapter", &[("number", "1")]);
            assert!(
                nodes
                    .iter()
                    .any(|n| n["label"].as_str() == Some(chapter.as_str())),
                "{name}"
            );
        }
        if name == "04d-reader-ar-voice" {
            for key in ["speech-voice-0", "speech-voice-1", "speech-voice-2"] {
                assert!(nodes.iter().any(|n| n["key"] == key), "{name} {key}");
            }
        }
        if matches!(name, "09-migrate-recovery-light" | "16-migration-ar") {
            assert!(
                nodes
                    .iter()
                    .any(|n| n["key"] == "mg-confirm" && n["focusable"] == false),
                "{name}"
            );
        }
        if name.starts_with("25-results") {
            assert!(nodes.iter().any(|n| n["key"] == "mg-prev-page"), "{name}");
            assert!(
                nodes.iter().any(|n| n["key"] == "mg-match-3-match-3-4"),
                "{name}"
            );
            assert!(
                !nodes.iter().any(|n| n["key"] == "mg-match-0-match-0-0"),
                "{name}"
            );
        }
        if name.starts_with("20-cloud-only") {
            let i = I18n::new(if name.ends_with("ar") { "ar" } else { "en" });
            let message = i.t("bookLocker.deleteRemote");
            assert!(nodes.iter().any(|node| node["text"] == message));
            assert!(
                !nodes
                    .iter()
                    .any(|node| node["text"] == i.t("bookLocker.deleteText"))
            );
        }
        if name.starts_with("22-compact") {
            assert!(nodes.iter().any(|node| node["key"] == "checked-marker"));
        }
        if name.starts_with("23-recovery") {
            assert!(
                !nodes
                    .iter()
                    .any(|node| node["text"] == "internal diagnostic")
            );
        }
        if name.starts_with("18-alerts") {
            for n in 0..3 {
                let key = format!("bd-alerts-{n}");
                assert!(
                    nodes.iter().any(|node| node["key"] == key),
                    "{name} missing {key}"
                );
            }
        }
        if name.contains("reader-ar") {
            // The app's name in the titlebar is a name, the same in every language.
            let app_name = grimoire_i18n::I18n::new("ar").t("common.appName");
            let visible = reader_ar_visible_text(nodes, &app_name);
            assert!(
                !visible.chars().any(|c| c.is_ascii_alphabetic()),
                "{name} {visible}"
            );
            for key in [
                "reader.readAloud",
                "reader.chapters",
                "reader.nextChapter",
                "nav.settings",
                match name {
                    "04b-reader-ar-settings" => "settings.fontSize",
                    "04c-reader-ar-find" => "reader.findPlaceholder",
                    "04d-reader-ar-voice" => "readAloud.systemVoice",
                    _ => "common.back",
                },
            ] {
                assert!(
                    visible.contains(&grimoire_i18n::I18n::new("ar").t(key)),
                    "{name} {key} {visible}"
                );
            }
            let x = |suffix: &str| {
                nodes
                    .iter()
                    .find(|n| n["path"].as_str().unwrap().ends_with(suffix))
                    .unwrap()["rect"][0]
                    .as_f64()
                    .unwrap()
            };
            assert!(x("/back") > x("/settings"), "{name}");
            if name.ends_with("find") {
                assert!(visible.contains("الصفحة"));
            }
        }
        if name == "03-reader-readaloud-dark" {
            assert!(
                nodes
                    .iter()
                    .any(|n| n["text"] == "Read aloud" || n["label"] == "Read aloud")
            );
        }
    }
    assert!(warnings.is_empty(), "{warnings:?}");
}

#[test]
fn reader_ar_ascii_check_ignores_rune_caption_but_keeps_app_close() {
    let nodes = vec![
        serde_json::json!({"key": "rune-caption-minimize", "label": "Minimize"}),
        serde_json::json!({"key": "rune-caption-maximize", "label": "Restore"}),
        serde_json::json!({"key": "rune-caption-close", "label": "Close"}),
        serde_json::json!({"key": "reader-settings", "label": "الإعدادات"}),
    ];
    let visible = reader_ar_visible_text(&nodes, "Grimoire");
    assert_eq!(visible, "الإعدادات");
    assert!(!visible.chars().any(|c| c.is_ascii_alphabetic()));

    let mut with_app_close = nodes.clone();
    with_app_close.push(serde_json::json!({"key": "app-close", "label": "Close"}));
    assert_eq!(reader_ar_visible_text(&with_app_close, "Grimoire"), "الإعدادات Close");
}

#[test]
fn automatic_download_gallery() {
    let root = std::env::temp_dir().join("rune-locker-shots");
    fs::create_dir_all(&root).unwrap();
    type Scene = (&'static str, fn(&mut State));
    let scenes: [Scene; 6] = [
        ("01-account-sync-switch", settings::locker_scene),
        ("02-account-sync-low-space", |s| {
            settings::locker_scene(s);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.cloud
                .as_mut()
                .unwrap()
                .book_locker
                .as_mut()
                .unwrap()
                .auto_download_low_space = Some(true);
        }),
        ("03-book-downloading", |s| {
            book_detail::scene_remote(s);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            let locker = m.cloud.as_mut().unwrap().book_locker.as_mut().unwrap();
            locker.files.values_mut().next().unwrap().transfer =
                Some(grimoire_core::BookLockerFileTransfer::Downloading);
        }),
        ("04-book-ready", |s| book_detail::audit_scene(s, "en", "")),
        ("account-compact-dark", settings::locker_scene),
        ("library-compact-dark", |s| book_detail::audit_scene(s, "en", "")),
    ];
    for (name, scene) in scenes {
        let mut state = State::default();
        scene(&mut state);
        state.collapsed = name.ends_with("-compact-dark");
        let png = root.join(format!("{name}.png"));
        crate::desktop()
            .with_state(state)
            .args(
                [
                    "--theme",
                    if name.ends_with("-compact-dark") { "dark" } else { "light" },
                    "--size",
                    "1280x920",
                    "--scale",
                    "1",
                    "--settle",
                    "--snap",
                    png.to_str().unwrap(),
                ]
                .map(String::from),
            )
            .try_run()
            .unwrap();
        assert!(fs::metadata(png).unwrap().len() > 10000);
    }
}
