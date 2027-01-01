//! Reading history belongs to the engine. Browsing history is a bounded,
//! persistent Browse list of non-library visits, never recorded in Incognito.
use super::updates::{Item, chapter_name, cover_thumb, day, day_label, list, time};
use crate::State;
use grimoire_core::{Command, HistoryEntry, ReaderState, SavedBook, ViewName};
use grimoire_theme::{CAPTION, META, Theme, components::*, icons};
use rune::{El, TextEdit, col, row, text};
use std::{
    cell::RefCell,
    collections::{HashMap, HashSet},
    rc::Rc,
    sync::{Arc, Weak},
};

use super::browse::Recent as Visit;
#[derive(Default)]
pub(crate) struct History {
    browsing: bool,
    collapsed: HashSet<i64>,
    query: TextEdit,
    menu: bool,
    entry: Option<String>,
    pub(crate) confirm: bool,
    reading: RefCell<Option<ReadingRows>>,
}

impl History {
    pub(crate) fn receive(&mut self, m: &ReaderState) {
        if m.view != ViewName::History {
            self.menu = false;
            self.entry = None;
            self.confirm = false;
        }
    }

    fn clear(b: &mut super::browse::Browse, m: &ReaderState) -> bool {
        b.retain_visits(|v| hidden(m, &v.key()))
    }
}

fn hidden(m: &ReaderState, key: &str) -> bool {
    m.locked_novels
        .as_ref()
        .is_some_and(|locked| locked.iter().any(|k| k == key))
}

fn resume(e: &HistoryEntry, book: Option<&SavedBook>) -> Command {
    // A summary with no chapter array is normal. Only fall back when the
    // chapter is known to be absent, e.g. after removing local chapters.
    if e.chapter_url.is_empty()
        || (e.id < 0 && book.is_none())
        || book.is_some_and(|b| match &b.chapters {
            Some(chapters) => !chapters
                .iter()
                .any(|ch| ch.url == e.chapter_url && !ch.locked),
            None => b.total_chapters == 0,
        })
    {
        Command::OpenHistoryBook { id: e.id }
    } else {
        Command::ReadHistory { id: e.id }
    }
}

enum Row {
    Day(i64),
    Reading(usize, Option<usize>),
    Browsing(usize),
}

struct ReadingRows {
    model: Weak<ReaderState>,
    query: String,
    collapsed: HashSet<i64>,
    rows: Rc<Vec<Item<Row>>>,
}

// Focus changes, incoming thumbnails and opening a menu should not scan the log.
fn visible(s: &State, m: &ReaderState) -> (Rc<Vec<Item<Row>>>, bool) {
    let h = &s.history;
    if h.browsing {
        let (rows, any) = project(h, m, &s.browse.recent);
        return (Rc::new(rows), any);
    }
    let mut cache = h.reading.borrow_mut();
    if let Some(last) = &*cache
        && std::ptr::eq(last.model.as_ptr(), m)
        && last.query == h.query.text
        && last.collapsed == h.collapsed
    {
        return (last.rows.clone(), !m.history.is_empty());
    }
    let (rows, any) = project(h, m, &s.browse.recent);
    let rows = Rc::new(rows);
    if let Some(model) = &s.startup.state {
        *cache = Some(ReadingRows {
            model: Arc::downgrade(model),
            query: h.query.text.clone(),
            collapsed: h.collapsed.clone(),
            rows: rows.clone(),
        });
    }
    (rows, any)
}

fn project(h: &History, m: &ReaderState, visits: &[Visit]) -> (Vec<Item<Row>>, bool) {
    let query = h.query.text.trim().to_lowercase();
    let mut rows = vec![];
    let mut previous = None;
    let mut add = |at, key, value| {
        let date = day(at);
        if previous != Some(date) {
            rows.push(Item::new(
                format!("history-day-{date}"),
                44.,
                Row::Day(date),
            ));
            previous = Some(date);
        }
        if !h.collapsed.contains(&date) {
            rows.push(Item::new(key, 64., value));
        }
    };
    let mut any = false;
    if h.browsing {
        for (n, v) in visits.iter().enumerate() {
            if hidden(m, &v.key()) {
                continue;
            }
            any = true;
            if query.is_empty() || v.title.to_lowercase().contains(&query) {
                add(
                    v.at,
                    format!("history-browsed-{}", v.key()),
                    Row::Browsing(n),
                );
            }
        }
    } else {
        let books: HashMap<_, _> = m
            .library
            .iter()
            .enumerate()
            .map(|(n, b)| ((&b.source_id, &b.novel_url), n))
            .collect();
        any = !m.history.is_empty();
        for (n, e) in m.history.iter().enumerate() {
            if query.is_empty()
                || e.novel_title.to_lowercase().contains(&query)
                || e.chapter_title.to_lowercase().contains(&query)
            {
                let book = books.get(&(&e.source_id, &e.novel_url)).copied();
                add(
                    e.opened_at_millis,
                    format!("history-entry-{}", e.id),
                    Row::Reading(n, book),
                );
            }
        }
    }
    (rows, any)
}

fn resume_command(id: i64, fallback: bool) -> Command {
    if fallback {
        Command::OpenHistoryBook { id }
    } else {
        Command::ReadHistory { id }
    }
}


fn row_menu(
    s: &State,
    t: &Theme,
    layer: &Rc<RefCell<Vec<El>>>,
    key: &str,
    open: impl Fn(&mut State) + 'static,
    remove: impl Fn(&mut State) + 'static,
) -> El {
    let trigger = IconButton::new(&icons::MORE, s.i18n.t("common.actionsFor"))
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(s.i18n.t("common.actionsFor"))
        .key(format!("history-more-{key}"))
        .build(&t.colors, {
            let key = key.to_owned();
            move |s: &mut State| {
                s.history.entry = if s.history.entry.as_deref() == Some(&key) {
                    None
                } else {
                    Some(key.clone())
                }
            }
        });
    let menu = Menu::new(format!("history-menu-{key}"))
        .label(s.i18n.t("common.actionsFor"))
        .trigger(trigger)
        .open(s.history.entry.as_deref() == Some(key))
        .placement(Placement::BottomEnd)
        .on_close(|s: &mut State| s.history.entry = None)
        .item(
            MenuItem::new(s.i18n.t("history.openDetails"))
                .key(format!("history-open-{key}"))
                .on_select(move |s: &mut State| {
                    s.history.entry = None;
                    open(s);
                }),
        )
        .item(
            MenuItem::new(s.i18n.t("history.removeEntry"))
                .key(format!("history-remove-{key}"))
                .danger(true)
                .on_select(move |s: &mut State| {
                    s.history.entry = None;
                    remove(s);
                }),
        );
    menu.build(&t.kit, &mut layer.borrow_mut())
}

fn render(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    layer: &Rc<RefCell<Vec<El>>>,
    item: &Row,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    match *item {
        Row::Day(date) => {
            let collapsed = s.history.collapsed.contains(&date);
            DayGroupHeader::new(day_label(i, date))
                .key(format!("history-fold-{date}"))
                .collapsible(true)
                .expanded(!collapsed)
                .build_toggle(c, move |s: &mut State| {
                    if !s.history.collapsed.remove(&date) {
                        s.history.collapsed.insert(date);
                    }
                })
        }
        Row::Reading(n, book) => {
            let e = &m.history[n];
            let book = book.map(|index| &m.library[index]);
            let id = e.id;
            let fallback = matches!(resume(e, book), Command::OpenHistoryBook { .. });
            let title = e.novel_title.clone();
            let detail = chapter_name(&e.chapter_title, e.chapter_number);
            let thumbnail = book.and_then(|b| b.novel.thumbnail_url.as_deref());
            let key = id.to_string();
            let cover = cover_thumb(s, c, thumbnail, &title);
            let trigger = row_menu(
                s,
                t,
                layer,
                &key,
                move |s| s.send(resume_command(id, true)),
                move |s| s.send(Command::RemoveHistory { id }),
            );
            ListRow::new(title)
                .height(64.)
                .leading(cover)
                .subtitle(detail)
                .trailing(
                    row()
                        .shrink()
                        .gap(8.)
                        .center_y()
                        .child(
                            text(time(e.opened_at_millis))
                                .font(CAPTION)
                                .color(c.text_muted),
                        )
                        .child(trigger),
                )
                .build_button(c, move |s: &mut State| {
                    s.send(resume_command(id, fallback))
                })
        }
        Row::Browsing(n) => {
            let e = &s.browse.recent[n];
            let detail = m
                .sources
                .iter()
                .find(|a| a.source_id == e.source)
                .map(|a| a.name.clone())
                .or_else(|| {
                    m.known_source_names.as_ref()?.get(&e.source).map(|source| {
                        i.t_args("detail.sourceNotInstalled", &[("source", source)])
                    })
                })
                .unwrap_or_else(|| i.t("history.sourceNotInstalled"));
            let key = e.key();
            let title = e.title.clone();
            let cover = cover_thumb(s, c, e.cover.as_deref(), &title);
            let open_source = e.source.clone();
            let open_url = e.url.clone();
            let open_title = e.title.clone();
            let remove_key = key.clone();
            let trigger = row_menu(
                s,
                t,
                layer,
                &key,
                move |s| {
                    s.send(Command::OpenBrowsedNovel {
                        source_id: open_source.clone(),
                        novel_url: open_url.clone(),
                        title: open_title.clone(),
                    })
                },
                move |s| {
                    if !s.browse.retain_visits(|v| v.key() != remove_key) {
                        s.failure = Some(s.i18n.t("errors.actionFailed"));
                    }
                },
            );
            let source = e.source.clone();
            let url = e.url.clone();
            let title = e.title.clone();
            ListRow::new(title.clone())
                .height(64.)
                .leading(cover)
                .subtitle(detail)
                .trailing(
                    row()
                        .shrink()
                        .gap(8.)
                        .center_y()
                        .child(text(time(e.at)).font(CAPTION).color(c.text_muted))
                        .child(trigger),
                )
                .build_button(c, move |s: &mut State| {
                    s.send(Command::OpenBrowsedNovel {
                        source_id: source.clone(),
                        novel_url: url.clone(),
                        title: title.clone(),
                    })
                })
        }
    }
}

pub(crate) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let h = &s.history;
    let (rows, any) = visible(s, m);
    let layer = Rc::new(RefCell::new(Vec::<El>::new()));
    let search = SearchInput::field(&h.query, &i.t("history.searchPlaceholder"))
        .on_edit(|s: &mut State| &mut s.history.query)
        .build(&t.kit)
        .w(200.)
        .key("history-search");
    let recording = m.history_recording;
    let record = row()
        .key("history-record")
        .gap(8.)
        .center_y()
        .child(
            text(i.t("history.recordShort"))
                .font(META)
                .color(c.text_secondary),
        )
        .child(
            Switch::new(recording)
                .build(c, i.t("history.record"), move |s: &mut State| {
                    s.send(Command::SetHistoryRecording {
                        enabled: !recording,
                    })
                })
                .key("history-record-switch"),
        )
        .help(i.t(if m.history_recording {
            "nav.incognitoOffTooltip"
        } else {
            "nav.incognitoOnTooltip"
        }));
    let more_trigger = IconButton::new(&icons::MORE, i.t("history.moreActions"))
        .variant(IconButtonKind::Ghost)
        .key("history-more")
        .tooltip(i.t("history.moreActions"))
        .build(c, |s: &mut State| s.history.menu = true);
    let more = Menu::new("history-more-menu")
        .label(i.t("history.moreActions"))
        .trigger(more_trigger)
        .open(h.menu)
        .placement(Placement::BottomEnd)
        .on_close(|s: &mut State| s.history.menu = false)
        .item(
            MenuItem::new(i.t("history.clearAll"))
                .key("history-clear")
                .danger(true)
                .on_select(|s: &mut State| {
                    s.history.menu = false;
                    s.history.confirm = true;
                }),
        )
        .build(&t.kit, &mut layer.borrow_mut());
    let actions = row()
        .gap(12.)
        .center_y()
        .child(record)
        .child(more);
    let tabs = PageToolbar::new().child(
        SegmentedTabs::new(
            &[i.t("history.reading"), i.t("history.browsing")],
            Some(usize::from(h.browsing)),
        )
        .key("history-tabs")
        .build(c, |s: &mut State, index| {
            let browsing = index == 1;
            if s.history.browsing != browsing {
                s.history.browsing = browsing;
                s.history.query = TextEdit::new("");
                s.history.entry = None;
            }
        }),
    );
    let mut page = col()
        .grow(1.)
        .min_h(0.)
        .child(
            PageHeader::new(i.t("history.title"))
                .search(search)
                .actions(actions)
                .build(c),
        )
        .child(tabs.build());
    if rows.is_empty() {
        let mut empty = EmptyState::new(
            if h.browsing {
                &icons::BROWSE
            } else {
                &icons::HISTORY
            },
            c,
            i.t(if any {
                "history.noMatches"
            } else if h.browsing {
                "history.browsingEmpty"
            } else {
                "history.readingEmpty"
            }),
        );
        if !any && !h.browsing && m.history_recording {
            empty = empty.detail(i.t("history.readingEmptyHint"));
        }
        if any {
            empty = empty.actions(
                ActionButton::Secondary
                    .build(c, i.t("common.clearSearch"), |s: &mut State| {
                        s.history.query = TextEdit::new("");
                    })
                    .key("history-reset"),
            );
        }
        page = page.child(empty.build(c));
    } else {
        let rows_layer = layer.clone();
        page = page.child(list("history-list", rows, t, move |s, m, t, item| {
            render(s, m, t, &rows_layer, item)
        }));
    }
    if h.confirm {
        let (title, detail) = if h.browsing {
            ("history.clearBrowsingTitle", "history.clearBrowsingMessage")
        } else {
            ("history.clearReadingTitle", "history.clearReadingMessage")
        };
        ConfirmDialog::new(
            "history-clear-dialog",
            i.t(title),
            i.t(detail),
            i.t("common.clear"),
        )
        .danger()
        .build(
            c,
            &t.kit,
            |s: &mut State| {
                s.history.confirm = false;
                s.history.query = TextEdit::new("");
                if s.history.browsing {
                    if let Some(m) = &s.startup.state
                        && !History::clear(&mut s.browse, m)
                    {
                        s.failure = Some(s.i18n.t("errors.actionFailed"));
                    }
                } else {
                    s.send(Command::ClearHistory)
                }
            },
            |s: &mut State| s.history.confirm = false,
            &mut layer.borrow_mut(),
        );
    }
    let overlays = std::mem::take(&mut *layer.borrow_mut());
    if !overlays.is_empty() {
        page = page.children(overlays);
    }
    page
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;
    use crate::views::updates::tests::{TITLES, capture, scene};
    use grimoire_core::{Chapter, Novel};
    use rune::Env;

    pub(in crate::views) fn sample() -> ReaderState {
        let base = super::super::updates::now();
        ReaderState {
            view: ViewName::History,
            history_recording: false,
            history: (0..5100)
                .map(|n| HistoryEntry {
                    id: n,
                    source_id: "-23".into(),
                    novel_url: format!("book-{n}"),
                    novel_title: TITLES[n as usize % 6].into(),
                    chapter_url: format!("chapter-{n}"),
                    chapter_title: format!(
                        "Chapter {} · {}",
                        114 - n % 12,
                        [
                            "Lantern light",
                            "Tide pools",
                            "A knock at the door",
                            "Golden leaves",
                            "Paper boats",
                            "The winter sky"
                        ][n as usize % 6]
                    ),
                    opened_at_millis: base - n / 5 * 86_400_000 - n % 5 * 1_020_000,
                    ..Default::default()
                })
                .collect(),
            ..Default::default()
        }
    }

    #[test]
    fn recording_switch_describes_all_history() {
        for locale in ["ar", "en"] {
            let mut s = scene(sample(), locale);
            s.history.menu = true;
            let label = s.i18n.t("history.record");
            let record_text = s.i18n.t("history.recordShort");
            let nodes = capture(&format!("history-menu-{locale}"), s, 1280, true);
            assert!(
                nodes
                    .iter()
                    .any(|n| n["label"] == label || n["text"] == record_text)
            );
        }
    }

    #[test]
    fn history_incognito_capture_and_mid_list() {
        let m = sample();
        assert_eq!(m.history.len(), 5100);
        let nodes = capture("history-incognito-dark-1280", scene(m, "en"), 1280, true);
        let entries = nodes
            .iter()
            .filter(|e| {
                e["key"]
                    .as_str()
                    .is_some_and(|k| k.starts_with("history-entry-"))
            })
            .count();
        eprintln!("History: {entries} entries, {} total nodes", nodes.len());
        assert!((5..=20).contains(&entries));
        assert_eq!(
            nodes
                .iter()
                .filter(|e| e["key"] == "incognito-banner")
                .count(),
            1
        );
        assert!(
            nodes
                .iter()
                .any(|e| e["text"] == "Nothing you read is saved or synced.")
        );
        let mut rt = crate::desktop()
            .with_state(scene(sample(), "en"))
            .headless_runtime((1280., 800.), Env::new(true, 1.));
        rt.frame(0.);
        rt.update(|_, tx| tx.scroll_to_instant("history-list", 0., 510. * (44. + 5. * 64.)));
        for _ in 0..8 {
            rt.frame(0.016);
        }
        assert!(rt.find("history-entry-2550").is_some());
        assert!(rt.find("history-entry-0").is_none());
        assert!(rt.elements().len() < 550);
    }

    #[test]
    fn tabs_search_fold_and_clear_confirmation() {
        let mut rt = crate::desktop()
            .with_state(scene(sample(), "en"))
            .headless_runtime((960., 720.), Env::new(true, 1.));
        rt.frame(0.);
        rt.update(|s, _| s.history.query = TextEdit::new("tIDE pools"));
        rt.frame(0.);
        assert!(rt.find("history-entry-0").is_none());
        assert!(rt.find("history-entry-1").is_some());
        let day = day(rt.state.startup.state.as_ref().unwrap().history[1].opened_at_millis);
        rt.click(&format!("history-fold-{day}"));
        rt.frame(0.);
        assert!(rt.find("history-entry-1").is_none());
        rt.click("history-more");
        rt.frame(0.);
        rt.click("history-clear");
        rt.frame(0.);
        assert!(rt.state.history.confirm);
        assert!(rt.find("cancel").is_some());
        rt.click("cancel");
        rt.frame(0.);
        assert!(!rt.state.history.confirm);
        let tab = rt
            .elements()
            .into_iter()
            .find(|e| e.label.as_deref() == Some(&rt.state.i18n.t("history.browsing")))
            .expect("browsing tab");
        let x = tab.rect[0] + tab.rect[2] / 2.;
        let y = tab.rect[1] + tab.rect[3] / 2.;
        rt.pointer_move(x, y);
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.);
        assert!(rt.state.history.browsing && rt.state.history.query.text.is_empty());
    }

    #[test]
    fn synced_entry_without_local_chapter_opens_details() {
        let entry = HistoryEntry {
            id: -21,
            chapter_url: "gone".into(),
            ..Default::default()
        };
        let mut book = SavedBook {
            total_chapters: 1,
            chapters: Some(vec![Chapter {
                url: "another".into(),
                ..Default::default()
            }]),
            ..Default::default()
        };
        assert!(matches!(
            resume(&entry, Some(&book)),
            Command::OpenHistoryBook { id: -21 }
        ));
        book.chapters = None;
        assert!(matches!(
            resume(&entry, Some(&book)),
            Command::ReadHistory { id: -21 }
        ));
        book.total_chapters = 0;
        assert!(matches!(
            resume(&entry, Some(&book)),
            Command::OpenHistoryBook { id: -21 }
        ));
    }

    #[test]
    fn private_visit_stays_private_and_clear_respects_hidden_shelves() {
        let mut h = History::default();
        let mut b = super::super::browse::Browse::default();
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().to_owned();
        std::fs::create_dir_all(dir.join("browse-covers")).unwrap();
        b.load(dir.clone());
        let mut m = ReaderState {
            view: ViewName::Book,
            book_origin: ViewName::Browse,
            book: Some(SavedBook {
                source_id: "1".into(),
                novel_url: "private".into(),
                novel: Novel {
                    title: "Winter".into(),
                    ..Default::default()
                },
                ..Default::default()
            }),
            ..Default::default()
        };
        b.record(&m);
        m.history_recording = true;
        b.record(&m);
        assert!(b.recent.is_empty());
        for url in ["a", "b", "a"] {
            m.book.as_mut().unwrap().novel_url = url.into();
            b.record(&m);
        }
        assert_eq!(b.recent.len(), 2);
        m.locked_novels = Some(vec!["1:b".into()]);
        h.browsing = true;
        assert_eq!(project(&h, &m, &b.recent).0.len(), 2);
        b.load(dir.clone());
        assert!(b.recent[0].at > 0);
        b.retain_visits(|v| v.url != "a");
        b.load(dir.clone());
        assert_eq!(b.recent.len(), 1);
        m.book.as_mut().unwrap().novel_url = "c".into();
        b.record(&m);
        let orphan = dir.join("browse-covers/1234567890abcdef");
        std::fs::write(&orphan, b"image").unwrap();
        History::clear(&mut b, &m);
        assert!(!orphan.exists());
        b.load(dir.clone());
        assert_eq!(b.recent.len(), 1);
        std::fs::remove_file(dir.join("browse.json")).unwrap();
        std::fs::create_dir(dir.join("browse.json")).unwrap();
        assert!(!b.retain_visits(|_| false));
        assert_eq!(b.recent[0].url, "b");
        assert!(!project(&h, &m, &b.recent).1);
    }
}
