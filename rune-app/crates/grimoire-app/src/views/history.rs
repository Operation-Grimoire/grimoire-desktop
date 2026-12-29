//! Reading history belongs to the engine. Browsing history is a bounded,
//! session-local list of non-library visits, never recorded in Incognito.
use super::updates::{
    Item, chapter_name, chip, confirm, cover, day, day_label, list, menu, more, now, symbol, time,
};
use crate::State;
use grimoire_core::{Command, HistoryEntry, ReaderState, SavedBook, ViewName};
use grimoire_theme::{BODY, Colors, META, TITLE, Theme, components::*, icons};
use rune::{Direction, El, TextEdit, col, el, icon, row, text};
use std::{
    cell::RefCell,
    collections::{HashMap, HashSet},
    rc::Rc,
    sync::{Arc, Weak},
};

struct Visit {
    source: String,
    url: String,
    title: String,
    thumbnail: Option<String>,
    at: i64,
}

impl Visit {
    fn key(&self) -> String {
        format!("{}:{}", self.source, self.url)
    }
}

#[derive(Default)]
pub(crate) struct History {
    browsing: bool,
    visits: Vec<Visit>,
    current: Option<String>,
    collapsed: HashSet<i64>,
    query: TextEdit,
    menu: bool,
    confirm: bool,
    reading: RefCell<Option<ReadingRows>>,
}

impl History {
    pub(crate) fn receive(&mut self, m: &ReaderState) {
        if m.view != ViewName::History {
            self.menu = false;
            self.confirm = false;
        }
        if !self.visits.is_empty() {
            let library: HashSet<_> = m
                .library
                .iter()
                .filter(|b| b.favorite)
                .map(|b| (&b.source_id, &b.novel_url))
                .collect();
            self.visits
                .retain(|e| !library.contains(&(&e.source, &e.url)));
        }
        let Some(b) = m
            .book
            .as_ref()
            .filter(|_| matches!(m.view, ViewName::Reader | ViewName::Book))
        else {
            self.current = None;
            return;
        };
        let key = format!("{}:{}", b.source_id, b.novel_url);
        if b.favorite {
            self.visits.retain(|v| v.key() != key);
        }
        // Keep the visit boundary even when recording is off. Turning history
        // back on while looking at a private book must not add that visit.
        if self.current.as_ref() == Some(&key) {
            return;
        }
        self.current = Some(key.clone());
        if !m.history_recording
            || m.book_origin != ViewName::Browse
            || m.view != ViewName::Book
            || b.favorite
            || hidden(m, &key)
        {
            return;
        }
        self.visits.retain(|v| v.key() != key);
        self.visits.insert(
            0,
            Visit {
                source: b.source_id.clone(),
                url: b.novel_url.clone(),
                title: b.novel.title.clone(),
                thumbnail: b.novel.thumbnail_url.clone(),
                at: now(),
            },
        );
        self.visits.truncate(200);
    }

    fn clear(&mut self, m: &ReaderState) {
        self.visits.retain(|v| hidden(m, &v.key()));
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
        let (rows, any) = project(h, m);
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
    let (rows, any) = project(h, m);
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

fn project(h: &History, m: &ReaderState) -> (Vec<Item<Row>>, bool) {
    let query = h.query.text.trim().to_lowercase();
    let mut rows = vec![];
    let mut previous = None;
    let mut add = |at, key, value| {
        let date = day(at);
        if previous != Some(date) {
            rows.push(Item::new(
                format!("history-day-{date}"),
                46.,
                Row::Day(date),
            ));
            previous = Some(date);
        }
        if !h.collapsed.contains(&date) {
            rows.push(Item::new(key, 68., value));
        }
    };
    let mut any = false;
    if h.browsing {
        for (n, v) in h.visits.iter().enumerate() {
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

fn render(s: &State, m: &ReaderState, c: &Colors, item: &Row) -> El {
    let i = &s.i18n;
    let (title, detail, thumbnail, at, key, open, remove) = match *item {
        Row::Day(date) => {
            let collapsed = s.history.collapsed.contains(&date);
            return row()
                .h_full()
                .gap(10.)
                .center_y()
                .child(
                    row()
                        .gap(8.)
                        .center_y()
                        .role("button")
                        .focusable(true)
                        .key(format!("history-fold-{date}"))
                        .child(text(day_label(i, date)).font(TITLE).color(c.text_primary))
                        .child(
                            text(if collapsed { "+" } else { "−" })
                                .font(TITLE)
                                .color(c.text_secondary),
                        )
                        .on_press(move |s: &mut State| {
                            if !s.history.collapsed.remove(&date) {
                                s.history.collapsed.insert(date);
                            }
                        }),
                )
                .child(el().h(1.).grow(1.).fill(c.border_hairline));
        }
        Row::Reading(n, book) => {
            let e = &m.history[n];
            let book = book.map(|index| &m.library[index]);
            let id = e.id;
            let fallback = matches!(resume(e, book), Command::OpenHistoryBook { .. });
            let action = if fallback {
                "history.openDetails"
            } else {
                "library.resumeReading"
            };
            let read = move |s: &mut State| {
                s.send(if fallback {
                    Command::OpenHistoryBook { id }
                } else {
                    Command::ReadHistory { id }
                })
            };
            let open = ActionButton::Ghost
                .build(c, i.t(action), read)
                .key(format!("history-open-{id}"));
            let remove = symbol(
                c,
                i.t("history.removeEntry"),
                text("×").font(TITLE).color(c.text_secondary),
                move |s| s.send(Command::RemoveHistory { id }),
            )
            .key(format!("history-remove-{id}"));
            (
                &e.novel_title,
                chapter_name(&e.chapter_title, e.chapter_number),
                book.and_then(|b| b.novel.thumbnail_url.as_deref()),
                e.opened_at_millis,
                id.to_string(),
                open,
                remove,
            )
        }
        Row::Browsing(n) => {
            let e = &s.history.visits[n];
            let detail =
                m.sources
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
            let open = ActionButton::Ghost
                .build(c, i.t("history.openDetails"), visit_action(e))
                .key(format!("history-open-{key}"));
            let remove = symbol(
                c,
                i.t("history.removeEntry"),
                text("×").font(TITLE).color(c.text_secondary),
                move |s| s.history.visits.retain(|v| v.key() != key),
            )
            .key(format!("history-remove-{}", e.key()));
            (
                &e.title,
                detail,
                e.thumbnail.as_deref(),
                e.at,
                e.key(),
                open,
                remove,
            )
        }
    };
    let body = row()
        .center_y()
        .gap(12.)
        .grow(1.)
        .min_w(0.)
        .role("button")
        .focusable(true)
        .label(i.t("history.openDetails"))
        .key(format!("history-detail-{key}"))
        .child(cover(s, c, thumbnail, title))
        .child(
            col()
                .grow(1.)
                .min_w(0.)
                .gap(4.)
                .child(
                    text(title.clone())
                        .dir(Direction::Auto)
                        .font(TITLE)
                        .truncate()
                        .color(c.text_primary),
                )
                .child(
                    text(detail)
                        .dir(Direction::Auto)
                        .font(BODY)
                        .truncate()
                        .color(c.text_secondary),
                ),
        );
    let body = match *item {
        Row::Reading(n, _) => {
            let id = m.history[n].id;
            body.on_press(move |s: &mut State| s.send(Command::OpenHistoryBook { id }))
        }
        Row::Browsing(n) => body.on_press(visit_action(&s.history.visits[n])),
        _ => unreachable!(),
    };
    row()
        .h_full()
        .center_y()
        .gap(10.)
        .px(10.)
        .radius(8.)
        .hover_fill(c.row_hover)
        .child(body)
        .child(text(time(at)).font(META).color(c.text_muted))
        .child(open)
        .child(remove)
}

fn visit_action(v: &Visit) -> impl Fn(&mut State) + use<> {
    let (source_id, novel_url, title) = (v.source.clone(), v.url.clone(), v.title.clone());
    move |s| {
        s.send(Command::OpenBrowsedNovel {
            source_id: source_id.clone(),
            novel_url: novel_url.clone(),
            title: title.clone(),
        })
    }
}

pub(crate) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let h = &s.history;
    let (rows, any) = visible(s, m);
    let search = SearchInput::field(&h.query, &i.t("history.searchPlaceholder"))
        .on_edit(|s: &mut State| &mut s.history.query)
        .build(&t.kit)
        .w(252.)
        .key("history-search");
    let actions =
        row().gap(10.).center_y().child(search).child(
            more(c, i.t("history.moreActions"), |s| s.history.menu = true).key("history-more"),
        );
    let tabs = row()
        .gap(6.)
        .px(24.)
        .pb(12.)
        .children([false, true].map(|browsing| {
            chip(
                c,
                i.t(if browsing {
                    "history.browsing"
                } else {
                    "history.reading"
                }),
                h.browsing == browsing,
                move |s, tx| {
                    s.history.browsing = browsing;
                    s.history.query = TextEdit::new("");
                    tx.scroll_to_instant("history-list", 0., 0.);
                },
            )
            .key(if browsing {
                "history-browsing"
            } else {
                "history-reading"
            })
        }));
    let mut page = col()
        .grow(1.)
        .min_h(0.)
        .child(SectionHeader::build(c, i.t("history.title"), actions))
        .child(tabs);
    if !m.history_recording {
        page = page.child(
            col().px(24.).pb(6.).child(
                row()
                    .key("history-incognito")
                    .role("status")
                    .gap(12.)
                    .padding(14.)
                    .radius(8.)
                    .center_y()
                    .fill(c.accent_soft)
                    .child(icon(&icons::INCOGNITO, 22.).color(c.accent))
                    .child(
                        col()
                            .grow(1.)
                            .min_w(0.)
                            .gap(2.)
                            .child(
                                text(i.t("history.incognitoActive"))
                                    .font(TITLE)
                                    .color(c.text_primary),
                            )
                            .child(
                                text(i.t("privacy.incognitoHint"))
                                    .font(BODY)
                                    .color(c.text_secondary)
                                    .wrap(),
                            ),
                    ),
            ),
        );
    }
    if rows.is_empty() {
        page = page.child(
            EmptyState {
                illustration: icon(
                    if h.browsing {
                        &icons::BROWSE
                    } else {
                        &icons::HISTORY
                    },
                    48.,
                )
                .color(c.accent),
                title: i.t(if any {
                    "history.noMatches"
                } else if h.browsing {
                    "history.browsingEmpty"
                } else {
                    "history.readingEmpty"
                }),
                detail: if !any && !h.browsing && m.history_recording {
                    i.t("history.readingEmptyHint")
                } else {
                    String::new()
                },
                actions: if any {
                    ActionButton::Secondary
                        .build(c, i.t("common.clearSearch"), |s: &mut State| {
                            s.history.query = TextEdit::new("")
                        })
                        .key("history-reset")
                } else {
                    el()
                },
            }
            .build(c),
        );
    } else {
        page = page.child(list("history-list", rows, *c, render));
    }
    if h.menu {
        let enabled = !m.history_recording;
        let label = if i.locale() == "en" {
            "Record browsing history".into()
        } else {
            i.t("history.record")
        };
        page = page.child(
            menu(c, "history-more", |s| s.history.menu = false)
                .child(
                    ToggleRow {
                        label,
                        checked: m.history_recording,
                        glyph: &icons::HISTORY,
                        compact: false,
                    }
                    .build(c, move |s: &mut State| {
                        s.history.menu = false;
                        s.send(Command::SetHistoryRecording { enabled })
                    })
                    .key("history-record"),
                )
                .child(
                    ActionButton::Ghost
                        .build(c, i.t("history.clearAll"), |s: &mut State| {
                            s.history.menu = false;
                            s.history.confirm = true;
                        })
                        .key("history-clear")
                        .disabled(!any),
                ),
        );
    }
    if h.confirm {
        let (title, detail) = if h.browsing {
            ("history.clearBrowsingTitle", "history.clearBrowsingMessage")
        } else {
            ("history.clearReadingTitle", "history.clearReadingMessage")
        };
        page = page.children(confirm(
            s,
            t,
            i.t(title),
            i.t(detail),
            i.t("common.clear"),
            |s| s.history.confirm = false,
            |s| {
                s.history.confirm = false;
                s.history.query = TextEdit::new("");
                if s.history.browsing {
                    if let Some(m) = &s.startup.state {
                        s.history.clear(m)
                    }
                } else {
                    s.send(Command::ClearHistory)
                }
            },
        ));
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
        let base = now();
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
        assert!(nodes.iter().any(|e| e["key"] == "history-incognito"));
        assert!(
            nodes
                .iter()
                .any(|e| e["text"] == "Nothing you read is saved or synced.")
        );
        let mut rt = crate::desktop()
            .with_state(scene(sample(), "en"))
            .headless_runtime((1280., 800.), Env::new(true, 1.));
        rt.frame(0.);
        rt.update(|_, tx| tx.scroll_to_instant("history-list", 0., 510. * (46. + 5. * 68.)));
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
        assert!(rt.find("history-record").is_some());
        rt.click("history-clear");
        rt.frame(0.);
        assert!(rt.state.history.confirm);
        assert!(rt.find("activity-confirm").is_some());
        rt.click("activity-cancel");
        rt.frame(0.);
        assert!(!rt.state.history.confirm);
        rt.click("history-browsing");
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
        h.receive(&m);
        m.history_recording = true;
        h.receive(&m);
        assert!(h.visits.is_empty());
        for url in ["a", "b", "a"] {
            m.book.as_mut().unwrap().novel_url = url.into();
            h.receive(&m);
        }
        assert_eq!(h.visits.len(), 2);
        m.locked_novels = Some(vec!["1:b".into()]);
        h.browsing = true;
        assert_eq!(project(&h, &m).0.len(), 2);
        h.clear(&m);
        assert_eq!(h.visits[0].url, "b");
        assert!(!project(&h, &m).1);
    }
}
