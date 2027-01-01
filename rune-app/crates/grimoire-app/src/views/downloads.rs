//! The queue is paged. Novel summaries cover the complete library, and chapter
//! arrays are sent only for books requested with openDownloadChapters.
use super::updates::{Item, chip, confirm, cover, list, menu, more, progress, symbol};
use crate::State;
use Status::*;
use grimoire_core::{
    BookLockerFileTransfer, Command, DownloadChapterState as Status, DownloadQueue,
    DownloadQueueItemStatus, DownloadTarget, NovelDownloads, ReaderState, ViewName,
};
use grimoire_theme::{BODY, Colors, META, TITLE, Theme, components::*, icons};
use rune::{Direction, El, col, el, icon, row, text};
use std::{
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
        rows.push(Item::new(format!("downloads-book-{id}"), 76., Row::Book(n)));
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
                    rows.push(Item::new(
                        format!("downloads-row-{id}:{}", ch.url),
                        52.,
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
                48.,
                Row::QueueTitle(first),
            ));
            for (index, state) in group {
                rows.push(Item::new(
                    format!("queue-item-{}", q.items[index].id),
                    52.,
                    Row::Queue(index, state),
                ));
            }
        }
    }
    rows
}

// Only the run has a known total. Each live transfer gets an indeterminate
// segment, whose midpoint remains visible when reduced motion is enabled.
fn transfer(c: &Colors) -> El {
    row()
        .w_full()
        .h(5.)
        .clip_rounded(3.)
        .fill(c.border_strong)
        .role("progressbar")
        .child(
            el().w_frac(0.25)
                .h_full()
                .radius(3.)
                .fill(c.accent)
                .looping(rune::LoopSpec::slide(1.6, [0., 0.], [3., 0.])),
        )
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

fn book_row(s: &State, c: &Colors, b: &NovelDownloads, m: &ReaderState) -> El {
    let i = &s.i18n;
    let id = key(b);
    let expanded = s.downloads.expanded(b);
    let tally = [
        (Downloaded, "downloads.countDownloaded"),
        (Queued, "queue.queuedCount"),
        (Downloading, "downloads.countDownloading"),
        (Failed, "queue.failedCount"),
    ]
    .into_iter()
    .filter_map(|(state, k)| {
        let n = count(b, state);
        (n > 0).then(|| i.t_args(k, &[("count", &n.to_string())]))
    })
    .collect::<Vec<_>>()
    .join("   ·   ");
    let click = move |s: &mut State| {
        s.downloads.expanded.insert(id.clone(), !expanded);
        request_chapters(s);
    };
    let source_id = b.source_id.clone();
    let novel_url = b.novel_url.clone();
    let mut line = row()
        .h_full()
        .px(10.)
        .center_y()
        .gap(8.)
        .radius(8.)
        .hover_fill(c.row_hover)
        .child(
            row()
                .grow(1.)
                .min_w(0.)
                .center_y()
                .gap(12.)
                .role("button")
                .focusable(true)
                .label(i.t(if expanded {
                    "downloads.collapse"
                } else {
                    "downloads.expand"
                }))
                .key(format!("downloads-toggle-{}", key(b)))
                .on_press(click)
                .child(cover(s, c, b.thumbnail_url.as_deref(), &b.title))
                .child(
                    col()
                        .grow(1.)
                        .min_w(0.)
                        .gap(4.)
                        .child(
                            text(b.title.clone())
                                .font(TITLE)
                                .dir(Direction::Auto)
                                .color(c.text_primary)
                                .truncate(),
                        )
                        .child(
                            text(
                                b.notice
                                    .as_deref()
                                    .map(|key| {
                                        let source = m
                                            .sources
                                            .iter()
                                            .find(|source| source.source_id == b.source_id);
                                        source
                                            .map(|src| i.t_args(key, &[("source", &src.name)]))
                                            .unwrap_or_else(|| i.t("queue.waitingForSource"))
                                    })
                                    .unwrap_or(tally),
                            )
                            .font(META)
                            .color(c.text_secondary)
                            .truncate(),
                        ),
                )
                .child(
                    text(if expanded { "−" } else { "+" })
                        .font(TITLE)
                        .color(c.text_secondary),
                ),
        );
    if count(b, Queued) > 0 {
        let target = book_target(b);
        line = line.child(symbol(
            c,
            i.t("queue.moveToTop"),
            text("↑").font(TITLE).color(c.text_secondary),
            move |s| {
                s.send(Command::MoveDownloadsToTop {
                    targets: vec![target.clone()],
                })
            },
        ));
    }
    line.child(symbol(
        c,
        i.t("downloads.openNovel"),
        icon(&icons::BOOK, 22.).color(c.text_secondary),
        move |s| {
            s.send(Command::OpenDownloadedBook {
                source_id: source_id.clone(),
                novel_url: novel_url.clone(),
            })
        },
    ))
}

fn task(s: &State, c: &Colors, title: &str, state: Status, error: Option<&str>, actions: El) -> El {
    let i = &s.i18n;
    let label = STATES.iter().find(|(k, _)| *k == state).unwrap().1;
    let mut body = col().min_w(0.).grow(1.).gap(3.).child(
        text(title.to_owned())
            .font(BODY)
            .dir(Direction::Auto)
            .truncate()
            .color(c.text_primary),
    );
    if let Some(error) = error {
        body = body.child(
            text(error.to_string())
                .font(META)
                .color(if state == Failed {
                    c.danger
                } else {
                    c.text_muted
                })
                .truncate(),
        );
    }
    if state == Downloading {
        body = body.child(transfer(c));
    }
    let color = match state {
        Downloading => c.accent,
        Failed => c.danger,
        _ => c.text_muted,
    };
    row()
        .h_full()
        .center_y()
        .gap(10.)
        .px(10.)
        .radius(7.)
        .hover_fill(c.row_hover)
        .child(el().w(38.))
        .child(el().size(6., 6.).radius(3.).fill(color))
        .child(body)
        .child(text(i.t(label)).font(META).color(color))
        .child(actions)
}

fn render(s: &State, m: &ReaderState, c: &Colors, item: &Row) -> El {
    let i = &s.i18n;
    let mut actions = row().center_y().gap(4.);
    match *item {
        Row::Book(n) => book_row(s, c, &books(m)[n], m),
        Row::Loading => row()
            .px(58.)
            .center_y()
            .child(text(i.t("common.loading")).font(META).color(c.text_muted)),
        Row::File(n, failed) => {
            let b = &m.library[n];
            let source_id = b.source_id.clone();
            let novel_url = b.novel_url.clone();
            if failed {
                actions = actions.child(
                    ActionButton::Secondary
                        .build(c, i.t("common.retry"), move |s: &mut State| {
                            super::book_detail::query_bool(s,"bookLockerDownload",serde_json::json!({"sourceId":source_id,"novelUrl":novel_url,"open":false}))
                        })
                        .disabled(m.offline),
                );
            }
            let mut labels = col()
                .grow(1.)
                .min_w(0.)
                .gap(4.)
                .child(
                    text(b.novel.title.clone())
                        .dir(Direction::Auto)
                        .font(TITLE)
                        .truncate()
                        .color(c.text_primary),
                )
                .child(
                    text(i.t(if failed {
                        "queue.downloadFailed"
                    } else {
                        "bookLocker.downloading"
                    }))
                    .font(META)
                    .color(if failed { c.danger } else { c.text_secondary }),
                );
            if !failed {
                labels = labels.child(transfer(c));
            }
            row()
                .h_full()
                .px(10.)
                .gap(12.)
                .center_y()
                .child(cover(
                    s,
                    c,
                    b.novel.thumbnail_url.as_deref(),
                    &b.novel.title,
                ))
                .child(labels)
                .child(actions)
        }
        Row::QueueTitle(n) => row().center_y().h_full().px(10.).child(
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
            if state == Failed {
                let id = e.id.clone();
                actions = actions.child(
                    ActionButton::Ghost
                        .build(c, i.t("common.retry"), move |s: &mut State| {
                            s.send(Command::RetryQueuedDownload { id: id.clone() })
                        })
                        .disabled(m.offline),
                );
            }
            let id = e.id.clone();
            actions = actions.child(symbol(
                c,
                i.t(if state == Failed {
                    "common.remove"
                } else {
                    "queue.cancelDownload"
                }),
                text("×").font(TITLE).color(c.text_secondary),
                move |s| s.send(Command::CancelQueuedDownload { id: id.clone() }),
            ));
            task(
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
            let target = DownloadTarget {
                chapter_urls: Some(vec![ch.url.clone()]),
                ..book_target(b)
            };
            let id = format!("{}:{}", key(b), ch.url);
            let state = ch.state;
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
            if s.downloads.selecting {
                let book = key(b);
                let url = ch.url.clone();
                let selected = s
                    .downloads
                    .selection
                    .get(&book)
                    .is_some_and(|set| set.contains(&url));
                actions = actions.child(
                    chip(
                        c,
                        if selected { "✓" } else { "+" }.into(),
                        selected,
                        move |s, _| {
                            let set = s.downloads.selection.entry(book.clone()).or_default();
                            if !set.remove(&url) {
                                set.insert(url.clone());
                            }
                        },
                    )
                    .label(i.t_args(
                        if selected {
                            "detail.deselectNamed"
                        } else {
                            "detail.selectNamed"
                        },
                        &[(
                            "name",
                            &if ch.name.trim().is_empty() {
                                i.t_args("bookLocker.chapter", &[("number", &(j + 1).to_string())])
                            } else {
                                entry_title(s, &ch.name)
                            },
                        )],
                    ))
                    .a11y_selected(selected)
                    .key(format!("downloads-select-{id}")),
                );
            } else if state == Downloaded {
                let source_id = b.source_id.clone();
                let novel_url = b.novel_url.clone();
                let chapter_url = ch.url.clone();
                actions = actions
                    .child(symbol(
                        c,
                        i.t("library.resumeReading"),
                        icon(&icons::BOOK, 20.).color(c.accent),
                        move |s| {
                            s.send(Command::ReadDownload {
                                source_id: source_id.clone(),
                                novel_url: novel_url.clone(),
                                chapter_url: chapter_url.clone(),
                            })
                        },
                    ))
                    .child(
                        symbol(
                            c,
                            i.t("detail.deleteDownload"),
                            text("×").font(TITLE).color(c.text_secondary),
                            move |s| {
                                s.downloads.confirm = Some(Pending::Delete(vec![target.clone()], 1))
                            },
                        )
                        .key(format!("downloads-delete-{id}")),
                    );
            } else {
                if state == Failed {
                    let retry = target.clone();
                    actions = actions.child(
                        ActionButton::Ghost
                            .build(c, i.t("common.retry"), move |s: &mut State| {
                                s.send(Command::RetryDownloads {
                                    targets: vec![retry.clone()],
                                })
                            })
                            .key(format!("downloads-retry-{id}"))
                            .disabled(m.offline),
                    );
                }
                if state == Queued {
                    let top = target.clone();
                    actions = actions.child(symbol(
                        c,
                        i.t("queue.moveToTop"),
                        text("↑").font(TITLE).color(c.text_secondary),
                        move |s| {
                            s.send(Command::MoveDownloadsToTop {
                                targets: vec![top.clone()],
                            })
                        },
                    ));
                }
                actions = actions.child(
                    symbol(
                        c,
                        i.t(if state == Failed {
                            "common.remove"
                        } else {
                            "queue.cancelDownload"
                        }),
                        text("×").font(TITLE).color(c.text_secondary),
                        move |s| {
                            s.send(Command::CancelDownloads {
                                targets: vec![target.clone()],
                                states: vec![Downloading, Queued, Failed],
                            })
                        },
                    )
                    .key(format!("downloads-cancel-{id}")),
                );
            }
            task(
                s,
                c,
                &entry_title(s, &ch.name),
                state,
                detail.as_deref(),
                actions,
            )
        }
    }
}

fn selection(s: &State, m: &ReaderState, c: &Colors) -> El {
    let i = &s.i18n;
    let d = &s.downloads;
    let mut bar = row()
        .center_y()
        .gap(6.)
        .px(24.)
        .py(8.)
        .flex_wrap()
        .fill(c.bg_surface);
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
    bar = bar.child(
        ActionButton::Ghost.build(c, i.t("common.selectAll"), move |s: &mut State| {
            if s.downloads.selection == all {
                s.downloads.selection.clear()
            } else {
                s.downloads.selection = all.clone()
            }
        }),
    );
    for (states, label) in [
        (&[Queued][..], "queue.moveToTop"),
        (&[Downloading, Queued], "downloads.cancelSelected"),
        (&[Failed], "common.retry"),
        (&[Failed], "queue.clearFailed"),
        (&[Downloaded], "common.delete"),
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
        bar = bar.child(
            ActionButton::Ghost
                .build(
                    c,
                    format!("{} ({count})", i.t(label)),
                    move |s: &mut State| {
                        let targets = targets.clone();
                        let command = match label {
                            "common.delete" => {
                                s.downloads.confirm = Some(Pending::Delete(targets, count));
                                return;
                            }
                            "common.retry" => Command::RetryDownloads { targets },
                            "queue.moveToTop" => Command::MoveDownloadsToTop { targets },
                            _ => Command::CancelDownloads {
                                targets,
                                states: states.to_vec(),
                            },
                        };
                        s.downloads.finish();
                        s.send(command);
                    },
                )
                .disabled(m.offline && label == "common.retry"),
        );
    }
    bar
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
    let mut actions = row().gap(6.).center_y();
    if q.paused || m.offline {
        actions = actions.child(
            text(i.t(if q.paused {
                "queue.paused"
            } else {
                "queue.offline"
            }))
            .font(META)
            .color(c.warn),
        );
    }
    if done && !d.hide_done {
        let label = i.t("downloads.clearCompleted");
        actions = actions.child(
            ActionButton::Ghost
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
    actions = actions.child(
        more(c, i.t("downloads.moreActions"), |s| s.downloads.menu = true).key("downloads-more"),
    );
    let mut page =
        col()
            .grow(1.)
            .min_h(0.)
            .child(SectionHeader::build(c, i.t("nav.downloads"), actions));
    if !rows.is_empty() || !d.filters.is_empty() || d.hide_done {
        let mut tabs = row().px(24.).pb(12.).center_y().gap(6.).flex_wrap().child(
            chip(
                c,
                i.t("common.all"),
                d.filters.is_empty() && !d.hide_done,
                |s, tx| {
                    s.downloads.filters.clear();
                    s.downloads.selection.clear();
                    s.downloads.hide_done = false;
                    tx.scroll_to_instant("downloads-list", 0., 0.);
                },
            )
            .key("downloads-all"),
        );
        for (state, label) in STATES {
            tabs = tabs.child(
                chip(c, i.t(label), d.filters.contains(&state), move |s, tx| {
                    let d = &mut s.downloads;
                    d.hide_done = false;
                    if !d.filters.remove(&state) {
                        d.filters.insert(state);
                    }
                    d.selection.clear();
                    tx.scroll_to_instant("downloads-list", 0., 0.);
                })
                .key(format!("downloads-filter-{state:?}")),
            );
        }
        page = page.child(tabs);
    }
    if let Some(run) = &m.chapter_download
        && run.total > 0
        && !q.paused
        && !m.offline
    {
        page = page.child(
            col().px(24.).pb(8.).child(
                col()
                    .key("downloads-progress")
                    .gap(10.)
                    .padding(14.)
                    .radius(8.)
                    .fill(c.bg_surface)
                    .child(
                        row()
                            .gap(10.)
                            .center_y()
                            .child(icon(&icons::DOWNLOADS, 18.).color(c.accent))
                            .child(
                                text(format!(
                                    "{}  ·  {}",
                                    run.book_title,
                                    entry_title(s, &run.chapter_title)
                                ))
                                .font(BODY)
                                .dir(Direction::Auto)
                                .grow(1.)
                                .truncate()
                                .color(c.text_primary),
                            )
                            .child(
                                text(format!("{} / {}", run.done, run.total))
                                    .dir(Direction::Ltr)
                                    .font(META)
                                    .color(c.text_secondary),
                            ),
                    )
                    .child(progress(c, run.done as f32 / run.total as f32)),
            ),
        );
    }
    if rows.is_empty() {
        let filtered = !d.filters.is_empty();
        page = page.child(
            EmptyState {
                title: i.t(if filtered {
                    "downloads.noFilterMatches"
                } else {
                    "downloads.empty"
                }),
                detail: if filtered {
                    None
                } else {
                    Some(i.t("queue.emptySubtitle"))
                },
                illustration: icon(&icons::DOWNLOADS, 48.).color(c.accent),
                actions: el(),
                secondary: None,
            }
            .build(c),
        );
    } else {
        page = page.child(list("downloads-list", Rc::new(rows), *c, render));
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
    if d.selecting {
        page = page.child(selection(s, m, c));
    }
    if d.menu {
        let count = q.concurrency.unwrap_or(1);
        let mut popup = menu(c, "downloads-more", |s| s.downloads.menu = false).child(
            row()
                .center_y()
                .gap(6.)
                .child(
                    text(i.t("queue.parallel"))
                        .grow(1.)
                        .font(META)
                        .truncate()
                        .color(c.text_primary),
                )
                .child(
                    symbol(
                        c,
                        i.t("queue.fewerParallel"),
                        text("−").color(c.text_primary),
                        move |s| s.send(Command::SetDownloadConcurrency { count: count - 1 }),
                    )
                    .disabled(count <= 1),
                )
                .child(text(count.to_string()).font(BODY).color(c.text_primary))
                .child(
                    symbol(
                        c,
                        i.t("queue.moreParallel"),
                        text("+").color(c.text_primary),
                        move |s| s.send(Command::SetDownloadConcurrency { count: count + 1 }),
                    )
                    .disabled(count >= 5),
                ),
        );
        if !books(m).is_empty() {
            popup = popup.child(
                ActionButton::Ghost
                    .build(
                        c,
                        i.t(if d.selecting {
                            "detail.exitSelection"
                        } else {
                            "detail.selectMultiple"
                        }),
                        |s: &mut State| {
                            s.downloads.menu = false;
                            if s.downloads.selecting {
                                s.downloads.finish()
                            } else {
                                s.downloads.selecting = true
                            }
                        },
                    )
                    .key("downloads-select"),
            );
        }
        if q.failed > 0 {
            popup = popup.child(
                ActionButton::Ghost
                    .build(c, i.t("queue.retryAllFailed"), |s: &mut State| {
                        s.downloads.menu = false;
                        s.send(Command::RetryAllFailedDownloads)
                    })
                    .disabled(m.offline)
                    .key("downloads-retry-all"),
            );
        }
        if pending > 0 {
            popup = popup.child(
                ActionButton::Ghost
                    .build(c, i.t("queue.cancelAll"), |s: &mut State| {
                        s.downloads.menu = false;
                        s.downloads.confirm = Some(Pending::CancelAll)
                    })
                    .key("downloads-cancel-all"),
            );
        }
        page = page.child(popup);
    }
    if let Some(action) = &d.confirm {
        let (title, message, label) = match action {
            Pending::CancelAll => (
                i.t("queue.cancelAllTitle"),
                i.t_args("queue.cancelAllMessage", &[("count", &pending.to_string())]),
                i.t_args("queue.removeCount", &[("count", &pending.to_string())]),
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
        page = page.children(confirm(
            s,
            t,
            title,
            message,
            label,
            |s| s.downloads.confirm = None,
            |s| {
                let Some(action) = s.downloads.confirm.take() else {
                    return;
                };
                s.downloads.finish();
                s.send(match action {
                    Pending::CancelAll => Command::CancelAllDownloads,
                    Pending::Delete(targets, _) => Command::DeleteDownloaded { targets },
                });
            },
        ));
    }
    page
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
            3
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
        rt.click("activity-cancel");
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
