//! The queue is paged. Novel summaries cover the complete library, and chapter
//! arrays are sent only for books requested with openDownloadChapters.
use super::updates::{Item, cover_thumb, list};
use crate::State;
use Status::*;
use grimoire_core::{
    BookLockerFileTransfer, Command, DownloadChapterState as Status, DownloadQueue,
    DownloadQueueItemStatus, DownloadTarget, NovelDownloads, ReaderState, ViewName,
};
use grimoire_theme::{CAPTION, Colors, META, TITLE, Theme, components::*, icons};
use rune::{Direction, El, col, el, icon, row, text};
use std::{
    cell::RefCell,
    collections::{BTreeSet, HashMap, HashSet},
    rc::Rc,
};

const STATES: [(Status, &str); 4] = [
    (Downloading, "downloads.filterDownloading"),
    (Queued, "queue.filterQueued"),
    (Downloaded, "downloads.filterDone"),
    (Failed, "queue.filterFailed"),
];

#[derive(Default)]
pub(crate) struct Downloads {
    filters: BTreeSet<Status>,
    expanded: HashMap<String, bool>,
    menu: bool,
    hide_done: bool,
    confirm: Option<Pending>,
    selecting: bool,
    selection: HashMap<String, HashSet<String>>,
}

#[derive(Clone)]
enum Pending {
    Delete(Vec<DownloadTarget>, usize),
    CancelAll,
}

fn key(b: &NovelDownloads) -> String {
    format!("{}:{}", b.source_id, b.novel_url)
}
fn book_target(b: &NovelDownloads) -> DownloadTarget {
    DownloadTarget {
        source_id: b.source_id.clone(),
        novel_url: b.novel_url.clone(),
        chapter_urls: None,
    }
}
fn books(m: &ReaderState) -> &[NovelDownloads] {
    m.downloads.as_deref().unwrap_or_default()
}
fn count(b: &NovelDownloads, state: Status) -> i64 {
    b.counts.get(&state).copied().unwrap_or_else(|| {
        b.chapters
            .iter()
            .flatten()
            .filter(|a| a.state == state)
            .count() as i64
    })
}

impl Downloads {
    pub(crate) fn confirming(&self) -> bool {
        self.confirm.is_some()
    }
    pub(crate) fn receive(&mut self, m: &ReaderState) {
        if m.view != ViewName::Downloads {
            self.menu = false;
            self.confirm = None;
            self.finish();
        }
        if m.download_queue
            .as_ref()
            .is_some_and(|q| q.queued > 0 && q.saved == 0)
        {
            self.hide_done = false;
        }
    }

    fn finish(&mut self) {
        self.selecting = false;
        self.selection.clear();
    }
    fn shows(&self, status: Status) -> bool {
        if self.filters.is_empty() {
            !self.hide_done || status != Downloaded
        } else {
            self.filters.contains(&status)
        }
    }
    fn expanded(&self, b: &NovelDownloads) -> bool {
        self.expanded
            .get(&key(b))
            .copied()
            .unwrap_or_else(|| count(b, Downloading) + count(b, Failed) > 0)
    }
    fn opened(&self, m: &ReaderState) -> Vec<DownloadTarget> {
        books(m)
            .iter()
            .filter(|b| {
                b.source_id != "0" && (self.expanded(b) || self.selection.contains_key(&key(b)))
            })
            .map(book_target)
            .collect()
    }
    fn selected_count(&self) -> usize {
        self.selection.values().map(HashSet::len).sum()
    }
}

fn request_chapters(s: &mut State) {
    if let Some(m) = &s.startup.state {
        let books = s.downloads.opened(m);
        s.send(Command::OpenDownloadChapters { books });
    }
}

enum Row {
    Book(usize),
    Chapter(usize, usize),
    Loading,
    QueueTitle(usize),
    Queue(usize, Status),
    File(usize, bool),
}

fn queue_status(
    q: &DownloadQueue,
    id: &str,
    status: DownloadQueueItemStatus,
    offline: bool,
) -> Status {
    if status == DownloadQueueItemStatus::Failed {
        Failed
    } else if !offline
        && !q.paused
        && (q.active_id.as_deref() == Some(id) || q.active_ids.iter().flatten().any(|k| k == id))
    {
        Downloading
    } else {
        Queued
    }
}

fn project(d: &Downloads, m: &ReaderState) -> Vec<Item<Row>> {
    let mut rows = Vec::new();
    if let Some(locker) = m.cloud.as_ref().and_then(|c| c.book_locker.as_ref()) {
        for (n, b) in m.library.iter().enumerate() {
            let id = if b.source_id == "0" {
                b.novel_url.clone()
            } else {
                format!("{}:{}", b.source_id, b.novel_url)
            };
            let Some(file) = locker.files.get(&id) else {
                continue;
            };
            let active = file.transfer == Some(BookLockerFileTransfer::Downloading);
            let failed =
                file.problem.is_some() && file.in_cloud && !file.local && file.transfer.is_none();
            if (active && d.shows(Downloading)) || (failed && d.shows(Failed)) {
                rows.push(Item::new(
                    format!("downloads-file-{id}"),
                    74.,
                    Row::File(n, failed),
                ));
            }
        }
    }
    let mut known = HashSet::new();
    for (n, b) in books(m)
        .iter()
        .enumerate()
        .filter(|(_, b)| b.source_id != "0")
    {
        known.insert((&b.source_id, &b.novel_url));
        if !STATES
            .iter()
            .any(|&(state, _)| d.shows(state) && count(b, state) > 0)
        {
            continue;
        }
        let id = key(b);
        rows.push(Item::new(
            format!("downloads-book-{id}"),
            if b.notice.is_some() { 76. } else { 68. },
            Row::Book(n),
        ));
        if !d.expanded(b) {
            continue;
        }
        if let Some(chapters) = &b.chapters {
            for failed in [true, false] {
                for (j, ch) in chapters
                    .iter()
                    .enumerate()
                    .filter(|(_, ch)| (ch.state == Failed) == failed && d.shows(ch.state))
                {
                    let height = if ch.state == Failed
                        && ch.error.as_deref().is_some_and(|e| !e.trim().is_empty())
                    {
                        68.
                    } else {
                        52.
                    };
                    rows.push(Item::new(
                        format!("downloads-row-{id}:{}", ch.url),
                        height,
                        Row::Chapter(n, j),
                    ));
                }
            }
        } else {
            rows.push(Item::new(
                format!("downloads-loading-{id}"),
                40.,
                Row::Loading,
            ));
        }
    }
    // While the full Downloads snapshot is arriving, render the queue page.
    // Never duplicate a chapter already represented by a novel summary.
    if let Some(q) = &m.download_queue {
        let mut groups = Vec::<Vec<(usize, Status)>>::new();
        let mut by_key = HashMap::new();
        for (n, item) in q.items.iter().enumerate() {
            if item.source_id == "0"
                || item
                    .novel_url
                    .as_ref()
                    .is_some_and(|url| known.contains(&(&item.source_id, url)))
            {
                continue;
            }
            let state = queue_status(q, &item.id, item.status, m.offline);
            if !d.shows(state) {
                continue;
            }
            let id = (
                &item.source_id,
                item.novel_url.as_ref().unwrap_or(&item.book_title),
            );
            let index = *by_key.entry(id).or_insert_with(|| {
                groups.push(vec![]);
                groups.len() - 1
            });
            groups[index].push((n, state));
        }
        for group in groups {
            let first = group[0].0;
            rows.push(Item::new(
                format!("queue-group-{}", q.items[first].id),
                44.,
                Row::QueueTitle(first),
            ));
            for (index, state) in group {
                let error = q.items[index].error.as_deref().is_some_and(|e| !e.is_empty());
                rows.push(Item::new(
                    format!("queue-item-{}", q.items[index].id),
                    if state == Failed && error { 68. } else { 52. },
                    Row::Queue(index, state),
                ));
            }
        }
    }
    rows
}

const SOURCE_EPUB: &str = "grimoire:download:whole-epub";

fn entry_title(s: &State, title: &str) -> String {
    if title == SOURCE_EPUB {
        s.i18n.t("queue.whole")
    } else {
        title.to_owned()
    }
}

fn entry_error(s: &State, url: Option<&str>, error: Option<&str>) -> Option<String> {
    error.map(|reason| {
        if url == Some(SOURCE_EPUB) {
            s.action_failure(reason)
        } else {
            reason.to_owned()
        }
    })
}

fn tally(c: &Colors, b: &NovelDownloads, i: &grimoire_i18n::I18n) -> El {
    let mut meta = MetaRow::new().gap(12.);
    for (state, k) in [
        (Downloaded, "downloads.countDownloaded"),
        (Queued, "queue.queuedCount"),
        (Downloading, "downloads.countDownloading"),
        (Failed, "queue.failedCount"),
    ] {
        let n = count(b, state);
        if n > 0 {
            meta = meta.item(
                text(i.t_args(k, &[("count", &n.to_string())]))
                    .font(CAPTION)
                    .color(if state == Failed {
                        c.danger
                    } else {
                        c.text_secondary
                    }),
            );
        }
    }
    meta.build()
}

fn book_row(
    s: &State,
    t: &Theme,
    layer: &Rc<RefCell<Vec<El>>>,
    b: &NovelDownloads,
    m: &ReaderState,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let id = key(b);
    let notice = b.notice.as_deref().map(|key| {
        m.sources
            .iter()
            .find(|source| source.source_id == b.source_id)
            .map(|source| i.t_args(key, &[("source", &source.name)]))
            .unwrap_or_else(|| i.t("queue.waitingForSource"))
    });
    let expanded = s.downloads.expanded(b);
    let click = {
        let id = id.clone();
        move |s: &mut State| {
            s.downloads.expanded.insert(id.clone(), !expanded);
            request_chapters(s);
        }
    };
    let source_id = b.source_id.clone();
    let novel_url = b.novel_url.clone();
    let chevron = icon(
        if expanded {
            &icons::CHEVRON_DOWN
        } else {
            &icons::CHEVRON_RIGHT
        },
        14.,
    )
    .color(c.text_secondary)
    .a11y_hidden();
    let mut actions = row().gap(2.).center_y();
    if count(b, Queued) > 0 {
        let target = book_target(b);
        actions = actions.child(
            IconButton::new(&icons::ARROW_UP, i.t("queue.moveToTop"))
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Sm)
                .tooltip(i.t("queue.moveToTop"))
                .key(format!("downloads-move-{id}"))
                .build(c, move |s: &mut State| {
                    s.send(Command::MoveDownloadsToTop {
                        targets: vec![target.clone()],
                    })
                }),
        );
    }
    actions = actions.child(
        IconButton::new(&icons::BOOK_OPEN, i.t("downloads.openNovel"))
            .variant(IconButtonKind::Ghost)
            .size(ActionSize::Sm)
            .tooltip(i.t("downloads.openNovel"))
            .key(format!("downloads-open-{id}"))
            .build(c, move |s: &mut State| {
                s.send(Command::OpenDownloadedBook {
                    source_id: source_id.clone(),
                    novel_url: novel_url.clone(),
                })
            }),
    );
    let _ = layer;
    let mut row = ListRow::new(b.title.clone())
        .key(format!("downloads-toggle-{id}"))
        .height(if notice.is_some() { 76. } else { 68. })
        .leading(cover_thumb(s, c, b.thumbnail_url.as_deref(), &b.title))
        .leading(chevron)
        .trailing(tally(c, b, i))
        .action(actions);
    if let Some(notice) = notice {
        row = row.subtitle(notice);
    }
    row.build_button(c, click).help(b.title.clone())
}

fn task_row(
    s: &State,
    c: &Colors,
    title: &str,
    state: Status,
    error: Option<&str>,
    actions: El,
) -> El {
    let i = &s.i18n;
    let label = STATES.iter().find(|(k, _)| *k == state).unwrap().1;
    let color = match state {
        Downloading => c.accent,
        Failed => c.danger,
        _ => c.text_muted,
    };
    let mut meta_row = ListRow::new(title.to_owned())
        .leading(el().w(30.))
        .leading(el().size(6., 6.).radius(3.).fill(color));
    if let Some(error) = error {
        meta_row = meta_row.subtitle(error.to_owned());
    }
    let mut trailing = row().shrink().gap(8.).center_y();
    trailing = trailing.child(text(i.t(label)).font(META).color(color));
    if state == Downloading {
        trailing = trailing.child(
            el().w(110.).child(
                ProgressBar::indeterminate()
                    .label(title.to_owned())
                    .build(c),
            ),
        );
    }
    trailing = trailing.child(actions);
    meta_row.trailing(trailing).build(c).help(title.to_owned())
}

fn action_icon(
    c: &Colors,
    glyph: &'static rune::Icon,
    label: String,
    key: String,
    disabled: bool,
    action: impl Fn(&mut State) + 'static,
) -> El {
    IconButton::new(glyph, label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(label)
        .disabled(disabled)
        .key(key)
        .build(c, action)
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
        Row::Book(n) => book_row(s, t, layer, &books(m)[n], m),
        Row::Loading => row()
            .px(58.)
            .center_y()
            .child(text(i.t("common.loading")).font(META).color(c.text_muted)),
        Row::File(n, failed) => {
            let b = &m.library[n];
            let source_id = b.source_id.clone();
            let novel_url = b.novel_url.clone();
            let mut trailing = row().shrink().gap(8.).center_y();
            if failed {
                trailing = trailing.child(action_icon(
                    c,
                    &icons::REFRESH_CW,
                    i.t("common.retry"),
                    format!("downloads-retry-file-{n}"),
                    m.offline,
                    move |s: &mut State| {
                        super::book_detail::query_bool(s,"bookLockerDownload",serde_json::json!({"sourceId":source_id,"novelUrl":novel_url,"open":false}))
                    },
                ));
            } else {
                trailing = trailing.child(
                    el().w(140.).child(
                        ProgressBar::indeterminate()
                            .label(b.novel.title.clone())
                            .build(c),
                    ),
                );
            }
            ListRow::new(b.novel.title.clone())
                .height(74.)
                .leading(cover_thumb(
                    s,
                    c,
                    b.novel.thumbnail_url.as_deref(),
                    &b.novel.title,
                ))
                .subtitle(i.t(if failed {
                    "queue.downloadFailed"
                } else {
                    "bookLocker.downloading"
                }))
                .trailing(trailing)
                .build(c)
        }
        Row::QueueTitle(n) => row()
            .center_y()
            .h_full()
            .px(10.)
            .child(
                text(
                    m.download_queue.as_ref().unwrap().items[n]
                        .book_title
                        .clone(),
                )
                .dir(Direction::Auto)
                .truncate()
                .font(TITLE)
                .color(c.text_primary),
            ),
        Row::Queue(n, state) => {
            let e = &m.download_queue.as_ref().unwrap().items[n];
            let mut actions = row().gap(2.).center_y();
            if state == Failed {
                let id = e.id.clone();
                actions = actions.child(action_icon(
                    c,
                    &icons::REFRESH_CW,
                    i.t("common.retry"),
                    format!("downloads-retry-{}", e.id),
                    m.offline,
                    move |s: &mut State| {
                        s.send(Command::RetryQueuedDownload { id: id.clone() })
                    },
                ));
            }
            let id = e.id.clone();
            actions = actions.child(action_icon(
                c,
                &icons::CLOSE,
                i.t(if state == Failed {
                    "common.remove"
                } else {
                    "queue.cancelDownload"
                }),
                format!("downloads-cancel-{}", e.id),
                false,
                move |s: &mut State| s.send(Command::CancelQueuedDownload { id: id.clone() }),
            ));
            task_row(
                s,
                c,
                &entry_title(s, &e.chapter_title),
                state,
                entry_error(s, e.chapter_url.as_deref(), e.error.as_deref()).as_deref(),
                actions,
            )
        }
        Row::Chapter(n, j) => {
            let b = &books(m)[n];
            let ch = &b.chapters.as_ref().unwrap()[j];
            let display = entry_title(s, &ch.name);
            let task_id = format!("{}:{}", key(b), ch.url);
            let state = ch.state;
            if s.downloads.selecting {
                let book = key(b);
                let url = ch.url.clone();
                let selected = s
                    .downloads
                    .selection
                    .get(&book)
                    .is_some_and(|set| set.contains(&url));
                let name = if ch.name.trim().is_empty() {
                    i.t_args("bookLocker.chapter", &[("number", &(j + 1).to_string())])
                } else {
                    display.clone()
                };
                let action_label = i.t_args(
                    if selected {
                        "detail.deselectNamed"
                    } else {
                        "detail.selectNamed"
                    },
                    &[("name", &name)],
                );
                let toggle = {
                    let book = book.clone();
                    let url = url.clone();
                    move |s: &mut State| {
                        let set = s.downloads.selection.entry(book.clone()).or_default();
                        if !set.remove(&url) {
                            set.insert(url.clone());
                        }
                    }
                };
                return row()
                    .h_full()
                    .px(10.)
                    .center_y()
                    .child(
                        CheckboxRow::new(name, selected)
                            .key(format!("downloads-select-{task_id}"))
                            .build(c, toggle)
                            .label(action_label),
                    );
            }
            let target = DownloadTarget {
                chapter_urls: Some(vec![ch.url.clone()]),
                ..book_target(b)
            };
            let waiting = state == Queued && !m.sources.iter().any(|a| a.source_id == b.source_id);
            let detail = if waiting {
                Some(i.t("queue.waitingForSource"))
            } else if state == Failed {
                Some(
                    entry_error(s, Some(&ch.url), ch.error.as_deref())
                        .unwrap_or_else(|| i.t("queue.downloadFailed")),
                )
            } else {
                None
            };
            let mut actions = row().gap(2.).center_y();
            if state == Downloaded {
                let source_id = b.source_id.clone();
                let novel_url = b.novel_url.clone();
                let chapter_url = ch.url.clone();
                actions = actions
                    .child(action_icon(
                        c,
                        &icons::BOOK_OPEN,
                        i.t("library.resumeReading"),
                        format!("downloads-read-{task_id}"),
                        false,
                        move |s| {
                            s.send(Command::ReadDownload {
                                source_id: source_id.clone(),
                                novel_url: novel_url.clone(),
                                chapter_url: chapter_url.clone(),
                            })
                        },
                    ))
                    .child(action_icon(
                        c,
                        &icons::TRASH,
                        i.t("detail.deleteDownload"),
                        format!("downloads-delete-{task_id}"),
                        false,
                        move |s| {
                            s.downloads.confirm = Some(Pending::Delete(vec![target.clone()], 1))
                        },
                    ));
            } else {
                if state == Failed {
                    let retry = target.clone();
                    actions = actions.child(action_icon(
                        c,
                        &icons::REFRESH_CW,
                        i.t("common.retry"),
                        format!("downloads-retry-{task_id}"),
                        m.offline,
                        move |s| {
                            s.send(Command::RetryDownloads {
                                targets: vec![retry.clone()],
                            })
                        },
                    ));
                }
                if state == Queued {
                    let top = target.clone();
                    actions = actions.child(action_icon(
                        c,
                        &icons::ARROW_UP,
                        i.t("queue.moveToTop"),
                        format!("downloads-move-{task_id}"),
                        false,
                        move |s| {
                            s.send(Command::MoveDownloadsToTop {
                                targets: vec![top.clone()],
                            })
                        },
                    ));
                }
                actions = actions.child(action_icon(
                    c,
                    &icons::CLOSE,
                    i.t(if state == Failed {
                        "common.remove"
                    } else {
                        "queue.cancelDownload"
                    }),
                    format!("downloads-cancel-{task_id}"),
                    false,
                    move |s| {
                        s.send(Command::CancelDownloads {
                            targets: vec![target.clone()],
                            states: vec![Downloading, Queued, Failed],
                        })
                    },
                ));
            }
            task_row(s, c, &display, state, detail.as_deref(), actions)
        }
    }
}

fn selection_bar(s: &State, m: &ReaderState, c: &Colors) -> El {
    let i = &s.i18n;
    let d = &s.downloads;
    let mut all = HashMap::new();
    for b in books(m)
        .iter()
        .filter(|b| b.source_id != "0" && d.expanded(b))
    {
        let urls: HashSet<_> = b
            .chapters
            .iter()
            .flatten()
            .filter(|ch| d.shows(ch.state))
            .map(|ch| ch.url.clone())
            .collect();
        if !urls.is_empty() {
            all.insert(key(b), urls);
        }
    }
    let mut bar = SelectionBar::new()
        .window_chrome()
        .key("downloads-selection")
        .title(i.t("nav.downloads"))
        .count(d.selected_count())
        .leading(
            IconButton::new(&icons::CLOSE, i.t("detail.exitSelection"))
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Sm)
                .tooltip(i.t("detail.exitSelection"))
                .key("downloads-select-exit")
                .build(c, |s: &mut State| s.downloads.finish()),
        )
        .action(
            ActionButton::Ghost
                .sm()
                .build(c, i.t("common.selectAll"), move |s: &mut State| {
                    if s.downloads.selection == all {
                        s.downloads.selection.clear()
                    } else {
                        s.downloads.selection = all.clone()
                    }
                }),
        );
    for (states, label, glyph, kind) in [
        (&[Queued][..], "queue.moveToTop", &icons::ARROW_UP, 0),
        (
            &[Downloading, Queued][..],
            "downloads.cancelSelected",
            &icons::CLOSE,
            2,
        ),
        (&[Failed][..], "common.retry", &icons::REFRESH_CW, 0),
        (&[Failed][..], "queue.clearFailed", &icons::TRASH, 2),
        (&[Downloaded][..], "common.delete", &icons::TRASH, 1),
    ] {
        let mut targets = vec![];
        let mut count = 0;
        for b in books(m) {
            let Some(set) = d.selection.get(&key(b)) else {
                continue;
            };
            let urls: Vec<_> = b
                .chapters
                .iter()
                .flatten()
                .filter(|ch| {
                    set.contains(&ch.url) && states.contains(&ch.state) && d.shows(ch.state)
                })
                .map(|ch| ch.url.clone())
                .collect();
            if !urls.is_empty() {
                count += urls.len();
                targets.push(DownloadTarget {
                    chapter_urls: Some(urls),
                    ..book_target(b)
                });
            }
        }
        if count == 0 {
            continue;
        }
        if kind == 1 {
            bar = bar.action(
                ActionButton::Danger
                    .sm()
                    .leading_icon(glyph)
                    .build(c, i.t(label), move |s: &mut State| {
                        s.downloads.confirm = Some(Pending::Delete(targets.clone(), count));
                    }),
            );
        } else if kind == 2 {
            bar = bar.action(
                ActionButton::Ghost
                    .sm()
                    .leading_icon(glyph)
                    .disabled(m.offline && label == "common.retry")
                    .build(c, i.t(label), move |s: &mut State| {
                        let targets = targets.clone();
                        let command = match label {
                            "common.retry" => Command::RetryDownloads { targets },
                            "queue.moveToTop" => Command::MoveDownloadsToTop { targets },
                            _ => Command::CancelDownloads {
                                targets,
                                states: states.to_vec(),
                            },
                        };
                        s.downloads.finish();
                        s.send(command);
                    })
                    .key(format!("downloads-selection-{label}")),
            );
        } else {
            bar = bar.action(
                IconButton::new(glyph, i.t(label))
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(i.t(label))
                    .disabled(m.offline && label == "common.retry")
                    .build(c, move |s: &mut State| {
                        let targets = targets.clone();
                        let command = match label {
                            "common.retry" => Command::RetryDownloads { targets },
                            "queue.moveToTop" => Command::MoveDownloadsToTop { targets },
                            _ => Command::CancelDownloads {
                                targets,
                                states: states.to_vec(),
                            },
                        };
                        s.downloads.finish();
                        s.send(command);
                    }),
            );
        }
    }
    bar.build(c)
}

fn queue_banners(s: &State, m: &ReaderState, q: &DownloadQueue, t: &Theme) -> Vec<El> {
    let i = &s.i18n;
    let c = &t.colors;
    let mut banners = Vec::new();
    let mut counts = MetaRow::new().gap(12.);
    if q.queued > 0 {
        counts = counts.item(
            text(i.t_args("queue.queuedCount", &[("count", &q.queued.to_string())]))
                .font(CAPTION)
                .color(c.text_secondary),
        );
    }
    if q.failed > 0 {
        counts = counts.item(
            text(i.t_args("queue.failedCount", &[("count", &q.failed.to_string())]))
                .font(CAPTION)
                .color(c.danger),
        );
    }
    if q.saved > 0 {
        counts = counts.item(
            text(i.t_args(
                "downloads.countDownloaded",
                &[("count", &q.saved.to_string())],
            ))
            .font(CAPTION)
            .color(c.text_secondary),
        );
    }
    let counts = counts.build();
    if m.offline {
        banners.push(
            StatusBanner::warn()
                .key("downloads-status")
                .icon(&icons::OFFLINE)
                .message(i.t("queue.offline"))
                .trailing(counts.clone())
                .build(c, &t.kit),
        );
    } else if q.paused {
        banners.push(
            StatusBanner::warn()
                .key("downloads-status")
                .icon(&icons::PAUSE)
                .message(i.t("queue.paused"))
                .trailing(counts.clone())
                .action(
                    ActionButton::Primary
                        .sm()
                        .build(c, i.t("downloads.resume"), |s: &mut State| {
                            s.send(Command::PauseDownloads { paused: false })
                        })
                        .key("downloads-resume"),
                )
                .build(c, &t.kit),
        );
    }
    let verification = books(m)
        .iter()
        .filter(|b| b.source_id != "0")
        .find_map(|b| {
            let key = b.notice.as_deref()?;
            matches!(key, "queue.verify" | "queue.limitedVerification").then_some((b, key))
        });
    if let Some((b, key)) = verification {
        let source = m.sources.iter().find(|s| s.source_id == b.source_id);
        let name = source
            .map(|s| s.name.clone())
            .unwrap_or_else(|| i.t("queue.waitingForSource"));
        let message = i.t_args(key, &[("source", &name)]);
        let mut banner = StatusBanner::warn()
            .key("downloads-verify-banner")
            .icon(&icons::ALERT_TRIANGLE)
            .message(message)
            .trailing(counts);
        if let Some(source) = source.cloned()
            && source.web.is_some()
        {
            let url = source.web.as_ref().map(|web| {
                let challenge = m.browser_challenge.as_ref().filter(|challenge| {
                    challenge.site == web.site
                        || web
                            .mirror_sites
                            .as_ref()
                            .is_some_and(|sites| sites.contains(&challenge.site))
                });
                challenge
                    .map(|challenge| challenge.url.clone())
                    .unwrap_or_else(|| web.base_url.clone())
            });
            banner = banner.action(
                ActionButton::Secondary
                    .sm()
                    .disabled(m.offline)
                    .build(c, i.t("sourceBrowser.verifyInBrowser"), move |s: &mut State| {
                        s.open_source(&source, url.as_deref(), true)
                    })
                    .key("downloads-verify"),
            );
        }
        banners.push(banner.build(c, &t.kit));
    }
    banners
}

pub(crate) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let c = &t.colors;
    let i = &s.i18n;
    let d = &s.downloads;
    let empty = DownloadQueue::default();
    let q = m.download_queue.as_ref().unwrap_or(&empty);
    let rows = project(d, m);
    let done = books(m)
        .iter()
        .any(|b| b.source_id != "0" && count(b, Downloaded) > 0);
    let pending = q.queued + q.failed;
    let layer = Rc::new(RefCell::new(Vec::<El>::new()));
    let banners = queue_banners(s, m, q, t);
    let banner_column = || {
        if banners.is_empty() {
            el()
        } else {
            col()
                .w_full()
                .max_w(960.)
                .self_center()
                .px(24.)
                .pt(12.)
                .gap(8.)
                .children(banners.iter().cloned())
        }
    };
    if d.selecting {
        let mut page = col()
            .grow(1.)
            .min_h(0.)
            .child(selection_bar(s, m, c))
            .child(banner_column());
        page = page.child(downloads_page(s, m, t, rows, q, layer, false));
        return page;
    }
    let mut actions = row().gap(6.).center_y();
    if done && !d.hide_done {
        let label = i.t("downloads.clearCompleted");
        actions = actions.child(
            ActionButton::Ghost
                .sm()
                .build(c, label, |s: &mut State| {
                    // Completed items are saved chapters. Clearing the queue is view-only.
                    s.downloads.hide_done = true;
                    s.downloads.filters.remove(&Downloaded);
                    s.downloads.finish();
                })
                .key("downloads-clear-done"),
        );
    }
    if q.failed > 0 {
        actions = actions.child(
            ActionButton::Secondary
                .sm()
                .build(c, i.t("queue.clearFailed"), |s: &mut State| {
                    s.send(Command::ClearFailedDownloads)
                })
                .key("downloads-clear-failed"),
        );
    }
    if q.queued > 0 || q.paused || m.chapter_download.is_some() {
        let paused = !q.paused;
        actions = actions.child(
            ActionButton::Primary
                .sm()
                .build(
                    c,
                    i.t(if q.paused {
                        "downloads.resume"
                    } else {
                        "downloads.pause"
                    }),
                    move |s: &mut State| s.send(Command::PauseDownloads { paused }),
                )
                .key("downloads-pause"),
        );
    }
    if !books(m).is_empty() {
        actions = actions.child(
            IconButton::new(&icons::SELECT, i.t("detail.selectMultiple"))
                .variant(IconButtonKind::Ghost)
                .tooltip(i.t("detail.selectMultiple"))
                .key("downloads-select")
                .build(c, |s: &mut State| s.downloads.selecting = true),
        );
    }
    {
        let count = q.concurrency.unwrap_or(1);
        let stepper = Stepper::new(
            "downloads-concurrency",
            i.t("queue.parallel"),
            count,
            1,
            5,
            1,
        )
        .labels(i.t("queue.fewerParallel"), i.t("queue.moreParallel"))
        .build(c, move |s: &mut State, value: i64| {
            s.send(Command::SetDownloadConcurrency { count: value })
        });
        let trigger = IconButton::new(&icons::MORE, i.t("downloads.moreActions"))
            .variant(IconButtonKind::Ghost)
            .tooltip(i.t("downloads.moreActions"))
            .key("downloads-more")
            .build(c, |s: &mut State| s.downloads.menu = true);
        let mut menu = Menu::new("downloads-more-menu")
            .label(i.t("downloads.moreActions"))
            .trigger(trigger)
            .open(d.menu)
            .placement(Placement::BottomEnd)
            .on_close(|s: &mut State| s.downloads.menu = false)
            .custom(
                row()
                    .gap(8.)
                    .center_y()
                    .px(8.)
                    .h(32.)
                    .child(
                        text(i.t("queue.parallel"))
                            .grow(1.)
                            .font(META)
                            .color(c.text_primary),
                    )
                    .child(stepper),
            );
        if q.failed > 0 {
            let offline = m.offline;
            menu = menu.item(
                MenuItem::new(i.t("queue.retryAllFailed"))
                    .key("downloads-retry-all")
                    .aria_disabled(offline)
                    .on_select(move |s: &mut State| {
                        s.downloads.menu = false;
                        if !offline {
                            s.send(Command::RetryAllFailedDownloads);
                        }
                    }),
            );
        }
        if pending > 0 {
            menu = menu.item(
                MenuItem::new(i.t("queue.cancelAll"))
                    .key("downloads-cancel-all")
                    .danger(true)
                    .on_select(|s: &mut State| {
                        s.downloads.menu = false;
                        s.downloads.confirm = Some(Pending::CancelAll)
                    }),
            );
        }
        let trigger = menu.build(&t.kit, &mut layer.borrow_mut());
        actions = actions.child(trigger);
    }
    let mut page = col()
        .grow(1.)
        .min_h(0.)
        .child(
            PageHeader::new(i.t("nav.downloads"))
                .actions(actions)
                .build(c),
        );
    page = page.child(banner_column());
    page.child(downloads_page(s, m, t, rows, q, layer, true))
}

fn downloads_page(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    rows: Vec<Item<Row>>,
    q: &DownloadQueue,
    layer: Rc<RefCell<Vec<El>>>,
    with_filters: bool,
) -> El {
    let c = &t.colors;
    let i = &s.i18n;
    let d = &s.downloads;
    let mut page = col().grow(1.).min_h(0.);
    if with_filters && (!rows.is_empty() || !d.filters.is_empty() || d.hide_done) {
        let total_all: i64 = STATES
            .iter()
            .map(|&(state, _)| {
                books(m)
                    .iter()
                    .filter(|b| b.source_id != "0")
                    .map(|b| count(b, state))
                    .sum::<i64>()
            })
            .sum();
        let mut chips = PageToolbar::new().child(
            FilterChip::new(format!("{} {}", i.t("common.all"), total_all))
                .active(d.filters.is_empty() && !d.hide_done)
                .key("downloads-all")
                .build(c, |s: &mut State, tx: &mut rune::Tx| {
                    s.downloads.filters.clear();
                    s.downloads.selection.clear();
                    s.downloads.hide_done = false;
                    tx.scroll_to_instant("downloads-list", 0., 0.);
                }),
        );
        for (state, label) in STATES {
            let n: i64 = books(m)
                .iter()
                .filter(|b| b.source_id != "0")
                .map(|b| count(b, state))
                .sum();
            let selected = d.filters.contains(&state);
            let disabled = n == 0 && !selected;
            let mut chip = FilterChip::new(format!("{} {}", i.t(label), n))
                .active(selected)
                .key(format!("downloads-filter-{state:?}"))
                .build(c, move |s: &mut State, tx: &mut rune::Tx| {
                    if disabled {
                        return;
                    }
                    let d = &mut s.downloads;
                    d.hide_done = false;
                    if !d.filters.remove(&state) {
                        d.filters.insert(state);
                    }
                    d.selection.clear();
                    tx.scroll_to_instant("downloads-list", 0., 0.);
                });
            if disabled {
                chip = chip.disabled(true).aria_disabled(true).opacity(0.45);
            }
            chips = chips.child(chip);
        }
        page = page.child(chips.build());
    }
    if let Some(run) = &m.chapter_download
        && run.total > 0
    {
        page = page.child(
            PageColumn::new()
                .child(
                    Card::new()
                        .key("downloads-progress")
                        .padding(14.)
                        .child(
                            row()
                                .w_full()
                                .gap(12.)
                                .center_y()
                                .child(icon(&icons::DOWNLOADS, 18.).color(c.accent).a11y_hidden())
                                .child(
                                    col()
                                        .grow(1.)
                                        .min_w(0.)
                                        .gap(8.)
                                        .child(
                                            MetaRow::new()
                                                .gap(10.)
                                                .text(c, run.book_title.clone())
                                                .text(c, entry_title(s, &run.chapter_title))
                                                .build(),
                                        )
                                        .child(
                                            ProgressBar::determinate(
                                                run.done as f32 / run.total as f32,
                                            )
                                            .label(entry_title(s, &run.chapter_title))
                                            .build(c),
                                        ),
                                )
                                .child(
                                    text(format!("{} / {}", run.done, run.total))
                                        .dir(Direction::Ltr)
                                        .font(META)
                                        .color(c.text_secondary),
                                ),
                        )
                        .build(c),
                )
                .build(),
        );
    }
    if rows.is_empty() {
        let filtered = !d.filters.is_empty();
        let mut empty = EmptyState::new(
            &icons::DOWNLOADS,
            c,
            i.t(if filtered {
                "downloads.noFilterMatches"
            } else {
                "downloads.empty"
            }),
        );
        if !filtered {
            empty = empty.detail(i.t("queue.emptySubtitle"));
        }
        page = page.child(empty.build(c));
    } else {
        let render_layer = layer.clone();
        page = page.child(list("downloads-list", Rc::new(rows), t, move |s, m, t, item| {
            render(s, m, t, &render_layer, item)
        }));
    }
    if books(m)
        .iter()
        .any(|b| b.source_id != "0" && d.expanded(b) && b.chapters.is_none())
    {
        page = page.child(
            el().key("downloads-request")
                .h(0.)
                .on_mount(|s: &mut State, _| request_chapters(s)),
        );
    }
    if let Some(action) = &d.confirm {
        let (title, message, label) = match action {
            Pending::CancelAll => (
                i.t("queue.cancelAllTitle"),
                i.t_args("queue.cancelAllMessage", &[("count", &pending(q).to_string())]),
                i.t_args("queue.removeCount", &[("count", &pending(q).to_string())]),
            ),
            Pending::Delete(_, count) => (
                if *count == 1 {
                    i.t("detail.deleteDownloadTitle")
                } else {
                    i.t_args(
                        "detail.deleteDownloadsTitle",
                        &[("count", &count.to_string())],
                    )
                },
                i.t("detail.deleteDownloadsMessage"),
                i.t("common.delete"),
            ),
        };
        ConfirmDialog::new("downloads-confirm", title, message, label)
        .danger()
        .build(
            c,
            &t.kit,
            |s: &mut State| {
                let Some(action) = s.downloads.confirm.take() else {
                    return;
                };
                s.downloads.finish();
                s.send(match action {
                    Pending::CancelAll => Command::CancelAllDownloads,
                    Pending::Delete(targets, _) => Command::DeleteDownloaded { targets },
                });
            },
            |s: &mut State| s.downloads.confirm = None,
            &mut layer.borrow_mut(),
        );
    }
    let overlays = std::mem::take(&mut *layer.borrow_mut());
    if !overlays.is_empty() {
        page = page.children(overlays);
    }
    page
}

fn pending(q: &DownloadQueue) -> i64 {
    q.queued + q.failed
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;
    use crate::views::updates::tests::{TITLES, capture, scene};
    use grimoire_core::{
        BookLockerFile, BookLockerState, BrowseSource, ChapterDownload, CloudAccountState,
        DownloadChapter, DownloadQueueItem, Novel, SavedBook,
    };
    use rune::Env;

    pub(in crate::views) fn sample() -> ReaderState {
        let novels = [
            [Downloading, Queued, Downloaded],
            [Failed, Downloading, Queued],
        ]
        .into_iter()
        .enumerate()
        .map(|(n, states)| NovelDownloads {
            source_id: "-100".into(),
            novel_url: format!("book-{n}"),
            title: TITLES[n].into(),
            counts: states.map(|st| (st, 1)).into_iter().collect(),
            chapters: Some(
                states
                    .iter()
                    .enumerate()
                    .map(|(j, &state)| DownloadChapter {
                        url: format!("chapter-{j}"),
                        name: format!(
                            "Chapter {} · {}",
                            32 - n * 8 - j,
                            ["The first crossing", "A narrow escape", "Quiet waters"][j]
                        ),
                        state,
                        error: (state == Failed).then(|| "Connection interrupted".into()),
                    })
                    .collect(),
            ),
            ..Default::default()
        })
        .collect();
        ReaderState {
            view: ViewName::Downloads,
            history_recording: true,
            downloads: Some(novels),
            sources: vec![BrowseSource {
                source_id: "-100".into(),
                ..Default::default()
            }],
            download_queue: Some(DownloadQueue {
                queued: 4,
                failed: 1,
                saved: 7,
                concurrency: Some(2),
                ..Default::default()
            }),
            chapter_download: Some(ChapterDownload {
                book_title: TITLES[0].into(),
                chapter_title: "Chapter 32".into(),
                done: 7,
                total: 11,
            }),
            library: vec![SavedBook {
                source_id: "0".into(),
                novel_url: "import".into(),
                novel: Novel {
                    title: format!("{} · EPUB", TITLES[3]),
                    ..Default::default()
                },
                ..Default::default()
            }],
            cloud: Some(CloudAccountState {
                book_locker: Some(BookLockerState {
                    files: [(
                        "import".into(),
                        BookLockerFile {
                            transfer: Some(BookLockerFileTransfer::Downloading),
                            ..Default::default()
                        },
                    )]
                    .into(),
                    ..Default::default()
                }),
                ..Default::default()
            }),
            ..Default::default()
        }
    }

    #[test]
    fn chapter_buttons_name_the_chapter_and_the_action() {
        for locale in ["ar", "en"] {
            let s = selection_scene(locale);
            let name = "Chapter 32 · The first crossing";
            let label = s.i18n.t_args("detail.deselectNamed", &[("name", name)]);
            let select = s.i18n.t_args(
                "detail.selectNamed",
                &[("name", "Chapter 31 · A narrow escape")],
            );
            let nodes = capture(&format!("downloads-select-{locale}"), s, 1280, true);
            assert!(nodes.iter().any(
                |n| n["key"] == "downloads-select--100:book-0:chapter-0" && n["label"] == label
            ));
            assert!(
                nodes
                    .iter()
                    .any(|n| n["key"] == "downloads-select--100:book-0:chapter-1"
                        && n["label"] == select)
            );
        }
    }

    fn selection_scene(locale: &str) -> State {
        let mut s = scene(sample(), locale);
        s.downloads.selecting = true;
        s.downloads
            .selection
            .entry("-100:book-0".into())
            .or_default()
            .insert("chapter-0".into());
        s
    }

    #[test]
    fn epub_and_held_source() {
        let mut m = sample();
        m.cloud = None;
        let books = m.downloads.as_mut().unwrap();
        for (n, state) in [Downloading, Failed].into_iter().enumerate() {
            books[n].counts = [(state, 1)].into();
            let ch = books[n].chapters.as_mut().unwrap();
            ch.truncate(1);
            ch[0].url = SOURCE_EPUB.into();
            ch[0].name = SOURCE_EPUB.into();
            ch[0].error = (state == Failed).then(|| "timeout".into());
        }
        m.sources.push(BrowseSource {
            source_id: "42".into(),
            name: "Northstar".into(),
            ..Default::default()
        });
        books.push(NovelDownloads {
            source_id: "42".into(),
            novel_url: "novel".into(),
            title: TITLES[2].into(),
            notice: Some("queue.verify".into()),
            counts: [(Queued, 100)].into(),
            ..Default::default()
        });
        let current = m.chapter_download.as_mut().unwrap();
        current.chapter_title = SOURCE_EPUB.into();
        current.total = 108;
        m.download_queue.as_mut().unwrap().queued = 101;
        let nodes = capture("epub-queue", scene(m, "en"), 1280, true);
        for key in [
            "downloads-cancel--100:book-0:grimoire:download:whole-epub",
            "downloads-retry--100:book-1:grimoire:download:whole-epub",
        ] {
            assert!(nodes.iter().any(|n| n["key"] == key));
        }
        assert!(
            nodes
                .iter()
                .any(|n| n.to_string().contains("Waiting for Northstar verification"))
        );
    }

    #[test]
    fn active_queue_capture() {
        let nodes = capture(
            "downloads-active-dark-1280",
            scene(sample(), "en"),
            1280,
            true,
        );
        for key in [
            "downloads-progress",
            "downloads-pause",
            "downloads-clear-done",
            "downloads-clear-failed",
            "downloads-cancel--100:book-0:chapter-0",
            "downloads-retry--100:book-1:chapter-0",
        ] {
            assert!(nodes.iter().any(|e| e["key"] == key), "{key}");
        }
        assert_eq!(
            nodes.iter().filter(|e| e["role"] == "progressbar").count(),
            4
        );
    }

    #[test]
    fn paused_and_verification_surface_a_queue_banner() {
        let mut m = sample();
        m.download_queue.as_mut().unwrap().paused = true;
        let mut rt = crate::desktop()
            .with_state(scene(m, "en"))
            .headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.frame(0.);
        assert!(rt.find("downloads-status").is_some());
        assert!(rt.find("downloads-resume").is_some());
        let mut m = sample();
        m.sources[0].name = "Northstar".into();
        m.sources[0].web = Some(grimoire_core::SourceWeb {
            base_url: "https://example.org".into(),
            site: "example.org".into(),
            ..Default::default()
        });
        m.downloads.as_mut().unwrap()[0].notice = Some("queue.verify".into());
        let mut rt = crate::desktop()
            .with_state(scene(m, "en"))
            .headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.frame(0.);
        assert!(rt.find("downloads-verify-banner").is_some());
        assert!(rt.find("downloads-verify").is_some());
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("Waiting for Northstar verification"))
        );
        let mut m = sample();
        m.sources[0].name = "Northstar".into();
        m.sources[0].web = Some(grimoire_core::SourceWeb {
            base_url: "https://example.org".into(),
            site: "example.org".into(),
            ..Default::default()
        });
        m.downloads.as_mut().unwrap()[0].notice = Some("queue.limited".into());
        let mut rt = crate::desktop()
            .with_state(scene(m, "en"))
            .headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.frame(0.);
        assert!(rt.find("downloads-verify-banner").is_none());
        assert!(rt.find("downloads-verify").is_none());
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref().is_some_and(|t| t.contains("limiting requests")))
        );
    }

    #[test]
    fn clear_done_is_non_destructive_and_delete_needs_confirmation() {
        let mut rt = crate::desktop()
            .with_state(scene(sample(), "en"))
            .headless_runtime((1280., 800.), Env::new(true, 1.));
        rt.frame(0.);
        rt.click("downloads-clear-done");
        rt.frame(0.);
        assert!(rt.state.downloads.hide_done);
        let delete = "downloads-delete--100:book-0:chapter-2";
        assert!(rt.find(delete).is_none());
        rt.click("downloads-filter-Downloaded");
        rt.frame(0.);
        rt.click(delete);
        rt.frame(0.);
        assert!(matches!(
            rt.state.downloads.confirm,
            Some(Pending::Delete(_, 1))
        ));
        rt.click("cancel");
        assert!(rt.state.downloads.confirm.is_none());
    }

    #[test]
    fn queue_fallback_groups_by_source_and_recognizes_active_ids() {
        let mut m = sample();
        m.cloud = None;
        m.downloads = None;
        let q = m.download_queue.as_mut().unwrap();
        q.active_ids = Some(vec!["2".into()]);
        q.items = (0..3)
            .map(|n| DownloadQueueItem {
                id: n.to_string(),
                source_id: format!("{}", 1 + n % 2),
                novel_url: Some("same".into()),
                ..Default::default()
            })
            .collect();
        let rows = project(&Downloads::default(), &m);
        assert_eq!(rows.len(), 5);
        assert!(matches!(rows[2].value, Row::Queue(2, Downloading)));
        m.download_queue.as_mut().unwrap().paused = true;
        assert!(matches!(
            project(&Downloads::default(), &m)[2].value,
            Row::Queue(2, Queued)
        ));
    }

    #[test]
    fn typed_single_item_cancel_preserves_source_and_urls() {
        let cmd = Command::CancelDownloads {
            targets: vec![DownloadTarget {
                source_id: "-901234567890123456".into(),
                novel_url: "book".into(),
                chapter_urls: Some(vec!["part".into()]),
            }],
            states: vec![Downloading, Queued],
        };
        assert_eq!(
            serde_json::to_value(cmd).unwrap(),
            serde_json::json!({"method":"cancelDownloads","params":{"targets":[{"sourceId":"-901234567890123456","novelUrl":"book","chapterUrls":["part"]}],"states":["DOWNLOADING","QUEUED"]}})
        );
    }
}
