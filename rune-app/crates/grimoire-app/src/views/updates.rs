//! Activity lists use the engine snapshot as backing storage. The projection contains
//! stable keys and indices only. Rune constructs elements only for the mounted window.
use crate::State;
use grimoire_core::{Command, ReaderState, UpdateEntry, UpdateIssueSeverity, ViewName};
use grimoire_i18n::I18n;
use grimoire_theme::{BODY, CAPTION, Colors, META, TITLE, Theme, components::*, icons};
use rune::{
    Direction, El, Image, ImageCache, LocalTime, ScrollSpec, SurfaceFit, col, el, icon, row, text,
};
use rune_headless::Button as HeadlessButton;
use std::{
    cell::RefCell,
    collections::{HashMap, HashSet, VecDeque},
    rc::Rc,
    sync::{Arc, Weak},
    time::{SystemTime, UNIX_EPOCH},
};

pub(super) fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

pub(super) fn chapter_name(title: &str, number: Option<f64>) -> String {
    let Some(number) = number.filter(|n| *n > 0. && n.is_finite()) else {
        return title.to_owned();
    };
    let mut written = title
        .split(|c: char| !c.is_ascii_digit() && c != '.')
        .filter_map(|part| part.parse::<f64>().ok());
    if written.any(|n| (n - number).abs() < 0.001) {
        title.to_owned()
    } else {
        format!("{number}  {title}")
    }
}

pub(super) fn day(ms: i64) -> i64 {
    (ms.div_euclid(1000) + i64::from(LocalTime::at(ms).offset)).div_euclid(86400)
}

pub(super) fn day_label(i: &I18n, date: i64) -> String {
    match day(now()) - date {
        0 => i.t("common.today"),
        1 => i.t("common.yesterday"),
        _ => {
            let d = LocalTime::at_offset(date.saturating_mul(86_400_000), 0);
            if i.locale() == "en" {
                let month = [
                    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov",
                    "Dec",
                ][d.month as usize - 1];
                format!("{month} {}, {}", d.day, d.year)
            } else {
                format!("{:02}/{:02}/{}", d.day, d.month, d.year)
            }
        }
    }
}

pub(super) fn time(ms: i64) -> String {
    let t = LocalTime::at(ms);
    format!("{:02}:{:02}", t.hour, t.minute)
}

pub(super) struct Item<T> {
    key: String,
    height: f32,
    pub(super) value: T,
}

impl<T> Item<T> {
    pub(super) fn new(key: String, height: f32, value: T) -> Self {
        Self { key, height, value }
    }
}

/// Virtualized activity list inside the shared centered 960px `PageColumn`.
pub(super) fn list<T: 'static, F>(
    key: &'static str,
    items: Rc<Vec<Item<T>>>,
    theme: &Theme,
    render: F,
) -> El
where
    F: Fn(&State, &ReaderState, &Theme, &T) -> El + 'static,
{
    let keys = items.clone();
    let heights = items.clone();
    let shared = Rc::new(Theme {
        colors: theme.colors,
        kit: theme.kit.clone(),
    });
    let rows = col()
        .key("activity-rows")
        .w_full()
        .virtual_rows_key_with(
            items.len(),
            64.,
            move |_: &State, n, emit| emit(&keys[n].key),
            move |s: &State, n| {
                let item = &items[n];
                let Some(m) = s.startup.state.as_deref() else {
                    return el();
                };
                col()
                    .h(item.height)
                    .w_full()
                    .clip_y()
                    .child(render(s, m, &shared, &item.value))
            },
        )
        .virtual_row_heights(move |_: &State, n| heights[n].height)
        .virtual_overscan(0.4, 0.2);
    let column = PageColumn::new().child(rows).build();
    col()
        .key(key)
        .grow(1.)
        .min_h(0.)
        .w_full()
        .scroll(ScrollSpec::default())
        .child(column)
}

// Fetch only mounted covers, using the generation-scoped proxy. Decoding and
// downsampling run off the UI thread. Keep a small working set across all three views.
#[derive(Default)]
struct Covers {
    images: VecDeque<(String, Option<Image>)>,
    loading: HashSet<String>,
}

/// Shared 36×48 `CoverThumb` with the activity feed's mounted-only async cover cache.
pub(super) fn cover_thumb(s: &State, c: &Colors, url: Option<&str>, title: &str) -> El {
    if let Some((_, Some(image))) = s
        .updates
        .covers
        .images
        .iter()
        .find(|(k, _)| Some(k.as_str()) == url)
    {
        return CoverThumb::image(
            el().size(36., 48.).pixels_fit(image.pixels(), SurfaceFit::Fill),
        )
        .build(c);
    }
    let palette = [
        (c.accent_soft, c.accent),
        (c.warn_soft, c.warn),
        (c.danger_soft, c.danger),
        (c.bg_surface_hover, c.text_secondary),
    ];
    let (bg, fg) = palette[title.bytes().map(usize::from).sum::<usize>() % palette.len()];
    let fallback = CoverThumb::new(Some(
        el()
            .size(36., 48.)
            .fill(bg)
            .center()
            .child(icon(&icons::BOOK_OPEN, 20.).color(fg).a11y_hidden()),
    ))
    .build(c);
    let Some(url) = url.filter(|u| !u.is_empty()) else {
        return fallback;
    };
    let pending = !s.updates.covers.loading.contains(url)
        && !s.updates.covers.images.iter().any(|(k, _)| k == url);
    if !pending {
        return fallback;
    }
    let url = url.to_owned();
    fallback
        .key(format!("cover-{url}"))
        .on_mount(move |s: &mut State, _| {
            let Some(proxy) = s.covers.clone() else {
                return;
            };
            let cache = &mut s.updates.covers;
            if cache.images.iter().any(|(k, _)| k == &url) || !cache.loading.insert(url.clone()) {
                return;
            }
            let raw = url.clone();
            let key = url.clone();
            let owner = Arc::downgrade(&proxy);
            s.background(
                async move {
                    let bytes = proxy.get(&raw).await.ok()?;
                    tokio::task::spawn_blocking(move || {
                        let cache = ImageCache::new(Arc::new(|| {}));
                        let img = cache.load_resized(bytes, [36., 48.], 2., SurfaceFit::Fill);
                        img.wait().ok()?;
                        Some(img)
                    })
                    .await
                    .ok()
                    .flatten()
                },
                move |s, img| {
                    if !s
                        .covers
                        .as_ref()
                        .is_some_and(|p| Weak::ptr_eq(&owner, &Arc::downgrade(p)))
                    {
                        return;
                    }
                    let cache = &mut s.updates.covers;
                    cache.loading.remove(&key);
                    cache.images.push_front((key, img));
                    cache.images.truncate(48);
                },
            );
        })
}

type CachedFeed = (Weak<ReaderState>, Rc<Feed>);

#[derive(Default)]
pub(crate) struct Updates {
    unread: bool,
    subscribed: bool,
    issues: bool,
    expanded: HashSet<String>,
    menu: bool,
    pub(crate) clear: bool,
    entry: Option<i64>,
    covers: Covers,
    feed: RefCell<Option<CachedFeed>>,
}

impl Updates {
    pub(crate) fn reset_covers(&mut self) {
        self.covers = Default::default();
    }
    pub(crate) fn receive(&mut self, m: &ReaderState) {
        if m.update_issues.is_empty() {
            self.issues = false;
        }
        if !m.library.iter().any(subscribed) {
            self.subscribed = false;
        }
        if m.view != ViewName::Updates {
            self.close();
        }
    }
    fn close(&mut self) {
        self.menu = false;
        self.clear = false;
        self.entry = None;
    }
    fn invalidate(&mut self) {
        self.feed.get_mut().take();
    }
}

fn subscribed(b: &grimoire_core::SavedBook) -> bool {
    b.favorite && (b.alerts.notify || b.alerts.notify_locked)
}

enum Row {
    Date(i64),
    Header {
        index: usize,
        group: Vec<usize>,
    },
    Chapter {
        index: usize,
    },
    Toggle(String, usize),
    Issue(usize),
}

#[derive(Default)]
struct Feed {
    rows: Rc<Vec<Item<Row>>>,
    unread: Vec<i64>,
    subscriptions: bool,
}

fn project(m: &ReaderState, u: &Updates) -> Feed {
    let subscriptions: HashSet<_> = m
        .library
        .iter()
        .filter(|b| subscribed(b))
        .map(|b| (&b.source_id, &b.novel_url))
        .collect();
    let mut feed = Feed {
        subscriptions: !subscriptions.is_empty(),
        ..Default::default()
    };
    let mut rows = Vec::new();
    // A day can contain interleaved releases from the same novel.
    let mut groups: Vec<(i64, Vec<usize>)> = Vec::new();
    let mut seen = HashMap::new();
    for (index, e) in m.updates.iter().enumerate() {
        if u.unread && e.read
            || u.subscribed
                && feed.subscriptions
                && !subscriptions.contains(&(&e.source_id, &e.novel_url))
        {
            continue;
        }
        if !e.read && !e.locked {
            feed.unread.push(e.id)
        }
        let date = day(e.found_at);
        let pos = *seen
            .entry((date, &e.source_id, &e.novel_url))
            .or_insert_with(|| {
                groups.push((date, vec![]));
                groups.len() - 1
            });
        groups[pos].1.push(index);
    }
    let mut previous = None;
    for (date, indices) in groups {
        if previous != Some(date) {
            rows.push(Item::new(
                format!("updates-day-{date}"),
                44.,
                Row::Date(date),
            ));
            previous = Some(date);
        }
        let first = &m.updates[indices[0]];
        let key = format!("{date}:{}:{}", first.source_id, first.novel_url);
        let expanded = u.expanded.contains(&key);
        let count = indices.len();
        let limit = if expanded { count } else { count.min(3) };
        rows.push(Item::new(
            format!("update-header-{key}"),
            56.,
            Row::Header {
                index: indices[0],
                group: indices.clone(),
            },
        ));
        for &index in &indices[..limit] {
            rows.push(Item::new(
                format!("update-{}", m.updates[index].id),
                40.,
                Row::Chapter { index },
            ));
        }
        if count > 3 {
            rows.push(Item::new(
                format!("updates-toggle-{key}"),
                32.,
                Row::Toggle(key, count - 3),
            ));
        }
    }
    feed.rows = Rc::new(rows);
    feed
}

fn feed(s: &State, m: &ReaderState) -> Rc<Feed> {
    let mut cache = s.updates.feed.borrow_mut();
    if let Some((last, feed)) = &*cache
        && std::ptr::eq(last.as_ptr(), m)
    {
        return feed.clone();
    }
    let feed = Rc::new(project(m, &s.updates));
    if let Some(model) = &s.startup.state {
        *cache = Some((Arc::downgrade(model), feed.clone()));
    }
    feed
}

fn open(s: &mut State, source_id: &str, novel_url: &str) {
    s.send(Command::OpenSavedFromUpdates {
        source_id: source_id.into(),
        novel_url: novel_url.into(),
        origin: ViewName::Updates,
    });
}

fn header_row(
    s: &State,
    m: &ReaderState,
    c: &Colors,
    e: &UpdateEntry,
    group: &[usize],
) -> El {
    let i = &s.i18n;
    let id = e.id;
    let source = e.source_id.clone();
    let url = e.novel_url.clone();
    let cover = cover_thumb(s, c, e.thumbnail_url.as_deref(), &e.novel_title);
    let face = row()
        .min_w(0.)
        .h_full()
        .gap(10.)
        .center_y()
        .child(cover)
        .child(
            text(e.novel_title.clone())
                .dir(Direction::Auto)
                .font(TITLE)
                .color(c.text_primary)
                .min_w(0.)
                .grow(1.)
                .truncate(),
        );
    let book = HeadlessButton::new(face)
        .label(e.novel_title.clone())
        .on_press(move |s: &mut State| open(s, &source, &url))
        .build()
        .key(format!("updates-book-{id}"));
    let downloadable: Vec<_> = group
        .iter()
        .map(|&n| &m.updates[n])
        .filter(|a| !a.locked && !a.downloaded)
        .map(|a| a.id)
        .collect();
    let unread: Vec<_> = group
        .iter()
        .map(|&n| &m.updates[n])
        .filter(|a| !a.locked && !a.read)
        .map(|a| a.id)
        .collect();
    let mut actions = row().shrink().gap(4.).center_y();
    if downloadable.len() > 1 {
        actions = actions.child(
            IconButton::new(&icons::DOWNLOADS, i.t("updates.downloadAll"))
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Sm)
                .tooltip(i.t("updates.downloadAll"))
                .disabled(m.offline || m.busy)
                .key(format!("updates-download-all-{id}"))
                .build(c, move |s: &mut State| {
                    s.send(Command::DownloadUpdates {
                        ids: downloadable.clone(),
                    })
                }),
        );
    }
    if unread.len() > 1 {
        actions = actions.child(
            IconButton::new(&icons::CHECK_CIRCLE, i.t("updates.markAllReadShort"))
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Sm)
                .tooltip(i.t("updates.markAllReadShort"))
                .key(format!("updates-read-all-{id}"))
                .build(c, move |s: &mut State| {
                    s.send(Command::MarkUpdatesRead {
                        ids: unread.clone(),
                        read: true,
                    })
                }),
        );
    }
    row()
        .h_full()
        .w_full()
        .center_y()
        .gap(8.)
        .px(10.)
        .radius(6.)
        .hover_fill(c.row_hover)
        .child(book)
        .child(el().grow(1.))
        .child(actions)
}

fn chapter_row(s: &State, m: &ReaderState, t: &Theme, e: &UpdateEntry) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let id = e.id;
    let can_read = !e.locked && (!m.offline || e.downloaded);
    let chapter = chapter_name(&e.chapter_name, Some(e.chapter_number));
    let mut trailing = row().shrink().gap(8.).center_y();
    if !e.read && !e.locked {
        trailing = trailing.child(
            el()
                .size(6., 6.)
                .radius(3.)
                .fill(c.accent)
                .help(i.t("detail.filterUnread")),
        );
    }
    if e.read {
        trailing = trailing.child(
            icon(&icons::CHECK, 15.)
                .color(c.text_muted)
                .help(i.t("detail.chapterRead")),
        );
    }
    if e.locked {
        trailing = trailing.child(Badge::new(i.t("updates.locked")).tone(BadgeTone::Gold).build(c));
    } else if e.unlocked {
        trailing = trailing.child(
            Badge::new(i.t("updates.unlocked"))
                .tone(BadgeTone::Gold)
                .build(c),
        );
    }
    let saved = if e.downloaded {
        trailing = trailing.child(
            icon(&icons::CHECK_CIRCLE, 15.)
                .color(c.success)
                .help(i.t("updates.saved")),
        );
        true
    } else {
        false
    };
    if !e.locked && !saved {
        trailing = trailing.child(
            IconButton::new(&icons::DOWNLOADS, i.t("updates.download"))
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Sm)
                .tooltip(i.t("updates.download"))
                .disabled(m.offline || m.busy)
                .key(format!("updates-download-{id}"))
                .build(c, move |s: &mut State| {
                    s.send(Command::DownloadUpdates { ids: vec![id] })
                }),
        );
    }
    let trigger = IconButton::new(&icons::MORE, i.t("updates.moreActions"))
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(i.t("updates.moreActions"))
        .key(format!("updates-more-{id}"))
        .build(c, move |s: &mut State| {
            s.updates.entry = if s.updates.entry == Some(id) {
                None
            } else {
                Some(id)
            }
        });
    trailing = trailing.child(
        row()
            .key(format!("updates-entry-{id}-trigger"))
            .child(trigger),
    );
    let full_title = chapter.clone();
    let row = ListRow::new(chapter)
        .height(40.)
        .leading(el().w(48.))
        .trailing(trailing);
    let built = if can_read {
        row.build_button(c, move |s: &mut State| s.send(Command::ReadUpdate { id }))
    } else {
        row.build(c)
    };
    built.help(full_title)
}

fn render(s: &State, m: &ReaderState, t: &Theme, item: &Row) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    match item {
        Row::Date(date) => DayGroupHeader::new(day_label(i, *date)).build(c),
        Row::Header { index, group } => header_row(s, m, c, &m.updates[*index], group),
        Row::Chapter { index } => chapter_row(s, m, t, &m.updates[*index]),
        Row::Toggle(key, n) => {
            let label = if s.updates.expanded.contains(key) {
                i.t("updates.showFewer")
            } else {
                i.t_args("updates.showMore", &[("count", &n.to_string())])
            };
            let key = key.clone();
            row().px(58.).child(
                ActionButton::Ghost
                    .sm()
                    .build(c, label, move |s: &mut State| {
                        if !s.updates.expanded.remove(&key) {
                            s.updates.expanded.insert(key.clone());
                        }
                        s.updates.invalidate();
                    }),
            )
        }
        Row::Issue(index) => {
            let e = &m.update_issues[*index];
            let source = e.source_id.clone();
            let url = e.novel_url.clone();
            let go = move |s: &mut State| open(s, &source, &url);
            let source_id = e.source_id.clone();
            let novel_url = e.novel_url.clone();
            let retry = move |s: &mut State| {
                s.send(Command::RetryUpdateIssue {
                    source_id: source_id.clone(),
                    novel_url: novel_url.clone(),
                })
            };
            let source_id = e.source_id.clone();
            let novel_url = e.novel_url.clone();
            let is_error = e.severity == UpdateIssueSeverity::Error;
            let (glyph, tone) = if is_error {
                (&icons::ALERT_CIRCLE, c.danger)
            } else {
                (&icons::ALERT_TRIANGLE, c.warn)
            };
            let labels = col()
                .grow(1.)
                .min_w(0.)
                .child(
                    text(e.novel_title.clone())
                        .dir(Direction::Auto)
                        .truncate()
                        .font(TITLE)
                        .color(c.text_primary),
                )
                .child(
                    text(e.message.clone())
                        .wrap()
                        .wrap_anywhere()
                        .max_lines(2)
                        .help(e.message.clone())
                        .font(META)
                        .color(tone),
                );
            row()
                .h_full()
                .w_full()
                .center_y()
                .gap(10.)
                .px(10.)
                .radius(6.)
                .hover_fill(c.row_hover)
                .child(icon(glyph, 18.).color(tone).a11y_hidden())
                .child(
                    HeadlessButton::new(labels)
                        .label(e.novel_title.clone())
                        .on_press(go)
                        .build()
                        .grow(1.)
                        .min_w(0.),
                )
                .child(
                    ActionButton::Secondary
                        .sm()
                        .build(
                            c,
                            i.t(if e.retrying {
                                "updates.retrying"
                            } else {
                                "updates.retry"
                            }),
                            retry,
                        )
                        .disabled(e.retrying || m.offline),
                )
                .child(
                    IconButton::new(&icons::CLOSE, i.t("updates.dismiss"))
                        .variant(IconButtonKind::Ghost)
                        .size(ActionSize::Sm)
                        .tooltip(i.t("updates.dismiss"))
                        .build(c, move |s: &mut State| {
                            s.send(Command::DismissUpdateIssue {
                                source_id: source_id.clone(),
                                novel_url: novel_url.clone(),
                            })
                        }),
                )
        }
    }
}

fn toolbar(s: &State, m: &ReaderState, c: &Colors, feed: &Feed) -> El {
    let i = &s.i18n;
    let u = &s.updates;
    let mut bar = PageToolbar::new();
    if !m.update_issues.is_empty() {
        let labels = [
            i.t("updates.title"),
            format!("{} {}", i.t("updates.issues"), m.update_issues.len()),
        ];
        let selected = usize::from(u.issues);
        bar = bar.child(
            SegmentedTabs::new(&labels, Some(selected))
                .key("updates-tabs")
                .build(c, move |s: &mut State, index| s.updates.issues = index == 1),
        );
    }
    if !u.issues && !m.updates.is_empty() {
        bar = bar.child(
            FilterChip::new(i.t("library.filterUnread"))
                .active(u.unread)
                .key("updates-unread")
                .build(c, |s: &mut State, tx: &mut rune::Tx| {
                    s.updates.unread = !s.updates.unread;
                    s.updates.invalidate();
                    tx.scroll_to_instant("updates-list", 0., 0.);
                }),
        );
        if feed.subscriptions {
            bar = bar.child(
                FilterChip::new(i.t("library.filterNotifications"))
                    .active(u.subscribed)
                    .key("updates-subscribed")
                    .build(c, |s: &mut State, tx: &mut rune::Tx| {
                        s.updates.subscribed = !s.updates.subscribed;
                        s.updates.invalidate();
                        tx.scroll_to_instant("updates-list", 0., 0.);
                    }),
            );
        }
    }
    if m.library_update.is_none()
        && let Some(last) = &m.last_library_update
    {
        let label = i.t(if last.failed {
            "updates.failed"
        } else if last.cancelled {
            "updates.cancelled"
        } else {
            "updates.lastUpdated"
        });
        let color = if last.failed {
            c.danger
        } else {
            c.text_secondary
        };
        bar = bar.child(el().grow(1.)).child(
            MetaRow::new()
                .gap(10.)
                .item(text(label).font(CAPTION).color(color))
                .item(
                    text(day_label(i, day(last.finished_at)))
                        .font(CAPTION)
                        .color(c.text_secondary),
                )
                .item(text(time(last.finished_at)).font(CAPTION).color(c.text_secondary))
                .build(),
        );
    }
    bar.build()
}

fn library_progress(s: &State, m: &ReaderState, c: &Colors) -> Option<El> {
    let p = m.library_update.as_ref()?;
    let i = &s.i18n;
    let label = match (p.downloading, p.current.as_deref()) {
        (true, Some(title)) => i.t_args("libraryUpdate.downloadingNewNamed", &[("title", title)]),
        (false, Some(title)) => i.t_args("libraryUpdate.checking", &[("title", title)]),
        (true, None) => i.t("libraryUpdate.downloadingNew"),
        _ => i.t("libraryUpdate.updating"),
    };
    let count = if p.total > 0 {
        format!("{} / {}", p.done, p.total)
    } else {
        i.t("libraryUpdate.starting")
    };
    let fraction = if p.total > 0 {
        p.done as f32 / p.total as f32
    } else {
        0.
    };
    Some(
        PageColumn::new().child(
            Card::new()
                .key("updates-progress")
                .padding(12.)
                .child(
                    row()
                        .w_full()
                        .gap(12.)
                        .center_y()
                        .child(icon(&icons::UPDATES, 18.).color(c.accent).a11y_hidden())
                        .child(
                            col()
                                .min_w(0.)
                                .grow(1.)
                                .gap(6.)
                                .child(text(label).truncate().font(BODY).color(c.text_primary))
                                .child(
                                    ProgressBar::determinate(fraction)
                                        .label(i.t("nav.updates"))
                                        .build(c),
                                ),
                        )
                        .child(
                            text(count)
                                .font(META)
                                .dir(Direction::Ltr)
                                .color(c.text_secondary),
                        )
                        .child(
                            ActionButton::Ghost
                                .sm()
                                .build(c, i.t("common.cancel"), |s: &mut State| {
                                    s.send(Command::CancelLibraryUpdate)
                                })
                                .key("updates-cancel"),
                        ),
                )
                .build(c),
        )
        .build(),
    )
}

pub(crate) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let c = &t.colors;
    let i = &s.i18n;
    let u = &s.updates;
    let feed = feed(s, m);
    let issues = u.issues && !m.update_issues.is_empty();
    let mut actions = row().gap(8.).center_y();
    if issues {
        actions = actions.child(
            ActionButton::Secondary
                .build(c, i.t("updates.retryAll"), |s: &mut State| {
                    s.send(Command::RetryAllUpdateIssues)
                })
                .disabled(m.offline || m.update_issues.iter().all(|e| e.retrying)),
        );
    } else if !m.updates.is_empty() {
        let all = feed.clone();
        actions = actions.child(
            ActionButton::Secondary
                .build(c, i.t("updates.markAllRead"), move |s: &mut State| {
                    s.send(Command::MarkUpdatesRead {
                        ids: all.unread.clone(),
                        read: true,
                    })
                })
                .key("updates-mark-all")
                .disabled(feed.unread.is_empty()),
        );
    }
    if m.library_update.is_none() {
        actions = actions.child(
            ActionButton::Primary
                .build(c, i.t("libraryUpdate.update"), |s: &mut State| {
                    s.send(Command::UpdateLibrary { category_id: None })
                })
                .key("updates-refresh")
                .disabled(m.offline || m.library.is_empty()),
        );
    }
    let mut layer = Vec::new();
    if issues || !m.updates.is_empty() {
        let trigger = IconButton::new(&icons::MORE, i.t("updates.moreActions"))
            .variant(IconButtonKind::Ghost)
            .tooltip(i.t("updates.moreActions"))
            .key("updates-more")
            .build(c, |s: &mut State| s.updates.menu = !s.updates.menu);
        let menu = Menu::new("updates-more-menu")
            .label(i.t("updates.moreActions"))
            .trigger(trigger)
            .open(u.menu)
            .placement(Placement::BottomEnd)
            .on_close(|s: &mut State| s.updates.menu = false)
            .item(
                MenuItem::new(i.t(if issues {
                    "updates.dismissAllIssues"
                } else {
                    "updates.clear"
                }))
                .key("updates-clear")
                .danger(true)
                .on_select(|s: &mut State| {
                    s.updates.menu = false;
                    s.updates.clear = true;
                }),
            );
        actions = actions.child(menu.build(&t.kit, &mut layer));
    }
    let mut page = col()
        .grow(1.)
        .min_h(0.)
        .child(
            PageHeader::new(i.t("updates.title"))
                .actions(actions)
                .build(c),
        )
        .child(toolbar(s, m, c, &feed));
    if let Some(progress) = library_progress(s, m, c) {
        page = page.child(progress);
    }
    if issues {
        let rows = m
            .update_issues
            .iter()
            .enumerate()
            .map(|(n, e)| {
                let height = if e.message.chars().count() > 64 {
                    76.
                } else {
                    56.
                };
                Item::new(
                    format!("issue-{}:{}", e.source_id, e.novel_url),
                    height,
                    Row::Issue(n),
                )
            })
            .collect();
        page = page.child(list("updates-problems", Rc::new(rows), t, render));
    } else if feed.rows.is_empty() {
        let filtered = !m.updates.is_empty();
        let mut empty = EmptyState::new(
            &icons::UPDATES,
            c,
            i.t(if !filtered {
                "updates.noneYet"
            } else if u.unread {
                "updates.caughtUp"
            } else {
                "browse.noResults"
            }),
        );
        if m.library.is_empty() {
            empty = empty.detail(i.t("updates.emptyNoLibrary"));
        }
        if filtered {
            empty = empty.actions(
                ActionButton::Secondary
                    .build(c, i.t("common.clearFilters"), |s: &mut State| {
                        s.updates.unread = false;
                        s.updates.subscribed = false;
                        s.updates.invalidate();
                    })
                    .key("updates-reset"),
            );
        }
        page = page.child(empty.build(c));
    } else {
        let rows = feed.rows.clone();
        page = page.child(list("updates-list", rows, t, render));
    }
    if let Some(id) = u.entry
        && let Some(e) = m.updates.iter().find(|e| e.id == id)
    {
        let mut menu = Menu::new(format!("updates-entry-{id}"))
            .label(i.t("updates.moreActions"))
            .open(true)
            .placement(Placement::BottomEnd)
            .on_close(|s: &mut State| s.updates.close());
        if !e.locked {
            let read = !e.read;
            menu = menu.item(
                MenuItem::new(i.t(if read {
                    "updates.markRead"
                } else {
                    "updates.markUnread"
                }))
                .key("updates-mark")
                .on_select(move |s: &mut State| {
                    s.updates.close();
                    s.send(Command::MarkUpdatesRead {
                        ids: vec![id],
                        read,
                    })
                }),
            );
        }
        menu = menu.item(
            MenuItem::new(i.t("updates.removeFromList"))
                .key("updates-remove")
                .danger(true)
                .on_select(move |s: &mut State| {
                    s.updates.close();
                    s.send(Command::RemoveUpdates { ids: vec![id] })
                }),
        );
        menu.build_overlay(&t.kit, &mut layer);
    }
    if u.clear {
        let (title, msg, action) = if issues {
            (
                "updates.dismissAllTitle",
                "updates.dismissAllMessage",
                "updates.dismissAll",
            )
        } else {
            ("updates.clearTitle", "updates.clearMessage", "common.clear")
        };
        ConfirmDialog::new(
            "updates-clear-dialog",
            i.t(title),
            i.t(msg),
            i.t(action),
        )
        .danger()
        .build(
            c,
            &t.kit,
            move |s: &mut State| {
                s.updates.close();
                s.send(if issues {
                    Command::ClearUpdateIssues
                } else {
                    Command::ClearUpdates
                })
            },
            |s: &mut State| s.updates.close(),
            &mut layer,
        );
    }
    if !layer.is_empty() {
        page = page.children(layer);
    }
    page
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;
    use grimoire_core::{LibraryUpdateProgress, NewChapterAlerts, SavedBook, StartupPhase};
    use rune::{App, AppSpec, Env, Titlebar};
    use std::fs;
    pub(in crate::views) const TITLES: [&str; 6] = [
        "The Clockmaker’s Garden",
        "The Cartographer of Tides",
        "A House Beyond the Pines",
        "The Orchard at Dusk",
        "Letters from the North",
        "The Last Observatory",
    ];
    const ARABIC: [&str; 6] = [
        "حديقة صانع الساعات",
        "خرائط المد والجزر",
        "منزل خلف أشجار الصنوبر",
        "البستان عند الغروب",
        "رسائل من الشمال",
        "المرصد الأخير",
    ];

    pub(in crate::views) fn scene(m: ReaderState, locale: &str) -> State {
        let mut s = State::default();
        s.i18n.set_locale(locale);
        s.receive(grimoire_core::StartupState {
            ready: true,
            startup_phase: StartupPhase::Running,
            state: Some(Arc::new(m)),
            ..Default::default()
        });
        s
    }

    pub(in crate::views) fn capture(
        name: &str,
        s: State,
        width: u32,
        dark: bool,
    ) -> Vec<serde_json::Value> {
        let root = std::env::temp_dir().join("rune-activity-shots");
        fs::create_dir_all(&root).unwrap();
        let png = root.join(format!("{name}.png"));
        let tree = root.join(format!("{name}.json"));
        let height = if width == 960 { 720 } else { 800 };
        let app = App::new(AppSpec::new(
            "Grimoire",
            (width as f32, height as f32),
            State::default,
            |s, cx| {
                let body = crate::views::view(s, cx);
                if s.route == grimoire_core::Route::Updates && !s.i18n.is_rtl() {
                    body.on_mount(|_: &mut State, tx| {
                        tx.scroll_to_instant("updates-list", 0., 850. * (44. + 6. * (56. + 40.)))
                    })
                } else {
                    body
                }
            },
        ))
        .titlebar(Titlebar::new(grimoire_theme::TITLEBAR).own_frame(true))
        .with_state(s);
        app.args(
            [
                "--theme",
                if dark { "dark" } else { "light" },
                "--size",
                &format!("{width}x{height}"),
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
        let bytes = fs::read(png).unwrap();
        assert_eq!(&bytes[..8], b"\x89PNG\r\n\x1a\n");
        assert_eq!(&bytes[16..20], &width.to_be_bytes());
        let mut json: serde_json::Value = serde_json::from_slice(&fs::read(tree).unwrap()).unwrap();
        assert_eq!(json["dark_system"], dark);
        assert!(
            json["warnings"].as_array().unwrap().is_empty(),
            "{name} {}",
            json["warnings"]
        );
        let nodes = json["elements"].as_array_mut().unwrap();
        assert!(nodes.len() < 550, "{} nodes in {name}", nodes.len());
        std::mem::take(nodes)
    }

    pub(in crate::views) fn sample(ar: bool) -> ReaderState {
        let titles = if ar { ARABIC } else { TITLES };
        let base = now();
        let mut m = ReaderState {
            view: ViewName::Updates,
            history_recording: true,
            library: vec![SavedBook {
                favorite: true,
                source_id: "-123456789012345678".into(),
                novel_url: "book-0".into(),
                alerts: NewChapterAlerts {
                    notify_locked: true,
                    ..Default::default()
                },
                ..Default::default()
            }],
            updates: (0..10200)
                .map(|n| UpdateEntry {
                    id: n,
                    source_id: "-123456789012345678".into(),
                    novel_url: format!("book-{}", n % 6),
                    novel_title: titles[n as usize % 6].into(),
                    chapter_name: if ar {
                        format!("الفصل {} · الطريق إلى المدينة", 72 - n % 6)
                    } else {
                        format!(
                            "Chapter {} · {}",
                            72 - n % 6,
                            [
                                "A secret in the glass",
                                "Across the bay",
                                "The old bridge",
                                "Under a violet sky",
                                "First snow",
                                "Nightfall"
                            ][n as usize % 6]
                        )
                    },
                    chapter_url: format!("chapter-{n}"),
                    found_at: base - n / 6 * 86_400_000,
                    downloaded: n % 3 == 1,
                    locked: n % 6 == 3,
                    read: n % 6 == 1,
                    ..Default::default()
                })
                .collect(),
            ..Default::default()
        };
        if ar {
            m.library_update = Some(LibraryUpdateProgress {
                done: 24,
                total: 38,
                current: Some(titles[0].into()),
                ..Default::default()
            });
        }
        m
    }

    #[test]
    fn virtual_updates_and_rtl_captures() {
        for ar in [false, true] {
            let m = sample(ar);
            assert_eq!(m.updates.len(), 10200);
            let nodes = if ar {
                capture("updates-ar-rtl-dark-960", scene(m, "ar"), 960, true)
            } else {
                capture("updates-10k-en-light-1280", scene(m, "en"), 1280, false)
            };
            let ids: Vec<i64> = nodes
                .iter()
                .filter_map(|e| e["key"].as_str()?.strip_prefix("update-")?.parse().ok())
                .collect();
            eprintln!("Updates: {ids:?}, {} total nodes", nodes.len());
            assert!((6..=25).contains(&ids.len()));
            if ar {
                assert!(ids.contains(&0));
                let x = |key: &str| {
                    nodes.iter().find(|n| n["key"] == key).unwrap()["rect"][0]
                        .as_f64()
                        .unwrap()
                };
                assert!(x("sidebar") > x("content"));
                assert!(x("updates-book-0") > x("updates-download-0"));
                for node in &nodes {
                    let rect = &node["rect"];
                    let x = rect[0].as_f64().unwrap();
                    let w = rect[2].as_f64().unwrap();
                    assert!(x >= -0.1 && x + w <= 960.1, "{}", node["path"]);
                }
            } else {
                assert!(ids.contains(&5100) && !ids.contains(&0));
            }
        }
    }

    #[test]
    fn row_overflow_menu_opens_for_the_clicked_update() {
        let mut rt = crate::desktop()
            .with_state(scene(sample(false), "en"))
            .headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.frame(0.);
        rt.click("updates-more-0");
        rt.frame(0.);
        assert!(rt.find("updates-remove").is_some());
        assert!(rt.find("updates-mark").is_some());
        rt.click("updates-remove");
        rt.frame(0.);
        assert!(rt.state.updates.entry.is_none());
    }

    #[test]
    fn clear_menu_opens_confirmation_after_menu_closes() {
        let mut rt = crate::desktop()
            .with_state(scene(sample(false), "en"))
            .headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.frame(0.);
        rt.click("updates-more");
        rt.frame(0.);
        rt.click("updates-clear");
        rt.frame(0.);
        assert!(rt.state.updates.clear);
        assert!(rt.find("updates-clear-dialog-dialog").is_some());
        assert!(rt.find("confirm").is_some());
    }

    #[test]
    fn filters_intersect_and_bulk_actions_exclude_locked() {
        let mut m = sample(false);
        m.updates.truncate(24);
        m.updates[0].locked = true;
        m.updates[6].read = true;
        let mut rt = crate::desktop()
            .with_state(scene(m, "en"))
            .headless_runtime((960., 720.), Env::new(false, 1.));
        rt.frame(0.);
        rt.click("updates-unread");
        rt.click("updates-subscribed");
        let model = rt.state.startup.state.as_ref().unwrap();
        let filtered = feed(&rt.state, model);
        assert_eq!(filtered.unread, [12, 18]);
        assert_eq!(filtered.rows.len(), 9);
    }

    #[test]
    fn group_preview_expands_independently_per_day() {
        let mut m = sample(false);
        m.updates.truncate(12);
        for e in &mut m.updates {
            e.novel_url = "book-0".into();
        }
        let mut u = Updates::default();
        let rows = project(&m, &u).rows;
        assert_eq!(rows.len(), 12);
        let Row::Toggle(key, 3) = &rows[5].value else {
            panic!()
        };
        u.expanded.insert(key.clone());
        assert_eq!(project(&m, &u).rows.len(), 15);
    }
}
