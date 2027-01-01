//! Activity lists use the engine snapshot as backing storage. The projection contains
//! stable keys and indices only. Rune constructs elements only for the mounted window.
use crate::State;
use grimoire_core::{Command, ReaderState, UpdateEntry, ViewName};
use grimoire_i18n::I18n;
use grimoire_theme::{BODY, Colors, META, TITLE, Theme, components::*, icons};
use rune::{
    Align, Direction, El, Image, ImageCache, LocalTime, ScrollSpec, Side, SurfaceFit, col, el,
    icon, row, text,
};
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

pub(super) fn list<T: 'static>(
    key: &'static str,
    items: Rc<Vec<Item<T>>>,
    c: Colors,
    render: fn(&State, &ReaderState, &Colors, &T) -> El,
) -> El {
    let keys = items.clone();
    let heights = items.clone();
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
                    .px(24.)
                    .child(render(s, m, &c, &item.value))
            },
        )
        .virtual_row_heights(move |_: &State, n| heights[n].height)
        .virtual_overscan(0.4, 0.2);
    col()
        .key(key)
        .grow(1.)
        .min_h(0.)
        .scroll(ScrollSpec::default())
        .child(rows)
}

pub(super) fn chip(
    c: &Colors,
    label: String,
    selected: bool,
    click: impl Fn(&mut State, &mut rune::Tx) + 'static,
) -> El {
    el().h(32.)
        .px(12.)
        .center()
        .radius(7.)
        .fill(if selected {
            c.accent_soft
        } else {
            c.bg_surface
        })
        .hover_fill(c.row_hover)
        .role("button")
        .checked(selected)
        .label(label.clone())
        .focusable(true)
        .on_press(click)
        .child(
            text(label)
                .font(META)
                .color(if selected { c.accent } else { c.text_secondary }),
        )
}

pub(super) fn symbol(
    c: &Colors,
    label: String,
    face: El,
    click: impl Fn(&mut State) + 'static,
) -> El {
    el().size(32., 32.)
        .radius(6.)
        .center()
        .hover_fill(c.row_hover)
        .role("button")
        .focusable(true)
        .label(label)
        .on_press(click)
        .child(face)
}

pub(super) fn more(c: &Colors, label: String, click: impl Fn(&mut State) + 'static) -> El {
    symbol(
        c,
        label,
        text("⋯")
            .font(rune::TextStyle::new(21., 600.))
            .color(c.text_primary),
        click,
    )
}

pub(super) fn menu(c: &Colors, anchor: &str, close: fn(&mut State)) -> El {
    col()
        .w(272.)
        .gap(4.)
        .padding(8.)
        .radius(10.)
        .fill(c.bg_elevated)
        .anchored(anchor, Side::Bottom, Align::End, 5.)
        .modal(true, close)
}

pub(super) fn confirm(
    s: &State,
    t: &Theme,
    title: String,
    message: String,
    action: String,
    close: fn(&mut State),
    apply: impl Fn(&mut State) + 'static,
) -> Vec<El> {
    let mut layer = Vec::new();
    let actions = row()
        .w_full()
        .gap(8.)
        .justify_end()
        .child(
            ActionButton::Secondary
                .build(&t.colors, s.i18n.t("common.cancel"), close)
                .key("activity-cancel"),
        )
        .child(
            ActionButton::Danger
                .build(&t.colors, action, apply)
                .key("activity-confirm"),
        );
    ModalDialog::new("activity-dialog", title)
        .description(message)
        .fit()
        .width(422.)
        .open(true)
        .close_label(s.i18n.t("common.close"))
        .on_close(close)
        .child(actions)
        .build(&t.kit, &mut layer);
    layer
}

pub(super) fn progress(c: &Colors, fraction: f32) -> El {
    row().h(5.).w_full().radius(3.).fill(c.border_strong).child(
        el().w_frac(fraction.clamp(0., 1.))
            .h_full()
            .radius(3.)
            .fill(c.accent),
    )
}

// Fetch only mounted covers, using the generation-scoped proxy. Decoding and
// downsampling run off the UI thread. Keep a small working set across all three views.
#[derive(Default)]
struct Covers {
    images: VecDeque<(String, Option<Image>)>,
    loading: HashSet<String>,
}

pub(super) fn cover(s: &State, c: &Colors, url: Option<&str>, title: &str) -> El {
    let tile = el().size(36., 50.).radius(5.).center();
    if let Some((_, Some(image))) = s
        .updates
        .covers
        .images
        .iter()
        .find(|(k, _)| Some(k.as_str()) == url)
    {
        return tile.pixels_fit(image.pixels(), SurfaceFit::Fill);
    }
    let palette = [
        (c.accent_soft, c.accent),
        (c.warn_soft, c.warn),
        (c.danger_soft, c.danger),
        (c.bg_surface_hover, c.text_secondary),
    ];
    let (bg, fg) = palette[title.bytes().map(usize::from).sum::<usize>() % palette.len()];
    let fallback = tile.fill(bg).child(icon(&icons::BOOK, 26.).color(fg));
    let Some(url) = url.filter(|u| !u.is_empty()) else {
        return fallback;
    };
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
                        let img = cache.load_resized(bytes, [36., 50.], 2., SurfaceFit::Fill);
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
    Chapter {
        index: usize,
        group: Option<Vec<usize>>,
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
        let start = rows.len();
        for (n, &index) in indices[..limit].iter().enumerate() {
            rows.push(Item::new(
                format!("update-{}", m.updates[index].id),
                if n == 0 { 68. } else { 36. },
                Row::Chapter { index, group: None },
            ));
        }
        rows[start].value = Row::Chapter {
            index: indices[0],
            group: Some(indices),
        };
        if count > 3 {
            rows.push(Item::new(
                format!("updates-toggle-{key}"),
                36.,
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

fn chapter(s: &State, m: &ReaderState, c: &Colors, e: &UpdateEntry, group: Option<&[usize]>) -> El {
    let i = &s.i18n;
    let id = e.id;
    let can_read = !e.locked && (!m.offline || e.downloaded);
    let mut line = row()
        .w_full()
        .h_full()
        .center_y()
        .px(10.)
        .gap(12.)
        .radius(8.)
        .hover_fill(c.row_hover);
    let mut labels = col().min_w(0.).grow(1.).gap(3.);
    if let Some(group) = group {
        let source = e.source_id.clone();
        let url = e.novel_url.clone();
        let go = move |s: &mut State| open(s, &source, &url);
        labels = labels.child(
            row()
                .gap(10.)
                .center_y()
                .w_full()
                .role("button")
                .focusable(true)
                .label(e.novel_title.clone())
                .on_press(go)
                .key(format!("updates-book-{id}"))
                .child(cover(s, c, e.thumbnail_url.as_deref(), &e.novel_title).size(26., 36.))
                .child(
                    text(e.novel_title.clone())
                        .dir(Direction::Auto)
                        .font(TITLE)
                        .color(c.text_primary)
                        .min_w(0.)
                        .grow(1.)
                        .truncate(),
                ),
        );
        let mut actions = row().gap(4.);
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
        if downloadable.len() > 1 {
            actions = actions.child(
                ActionButton::Ghost
                    .build(c, i.t("updates.downloadAll"), move |s: &mut State| {
                        s.send(Command::DownloadUpdates {
                            ids: downloadable.clone(),
                        })
                    })
                    .disabled(m.offline || m.busy),
            );
        }
        if unread.len() > 1 {
            actions = actions.child(ActionButton::Ghost.build(
                c,
                i.t("updates.markAllReadShort"),
                move |s: &mut State| {
                    s.send(Command::MarkUpdatesRead {
                        ids: unread.clone(),
                        read: true,
                    })
                },
            ));
        }
        line = line
            .child(labels.child(chapter_link(c, e, can_read, i)))
            .child(actions);
    } else {
        line = line
            .child(el().w(36.))
            .child(labels.child(chapter_link(c, e, can_read, i)));
    }
    if e.locked || e.unlocked {
        line = line.child(
            text(i.t(if e.locked {
                "updates.locked"
            } else {
                "updates.unlocked"
            }))
            .font(META)
            .color(c.warn),
        );
    }
    if e.downloaded {
        line = line.child(text(i.t("updates.saved")).font(META).color(c.text_muted));
    } else if !e.locked {
        line = line.child(
            symbol(
                c,
                i.t("updates.download"),
                icon(&icons::DOWNLOADS, 18.).color(c.accent),
                move |s| s.send(Command::DownloadUpdates { ids: vec![id] }),
            )
            .key(format!("updates-download-{id}"))
            .disabled(m.offline || m.busy),
        );
    }
    line.child(
        more(c, i.t("updates.moreActions"), move |s| {
            s.updates.entry = Some(id)
        })
        .key(format!("updates-more-{id}")),
    )
}

fn chapter_link(c: &Colors, e: &UpdateEntry, enabled: bool, i: &grimoire_i18n::I18n) -> El {
    let id = e.id;
    let chapter = chapter_name(&e.chapter_name, Some(e.chapter_number));
    let status = i.t(if e.read {
        "detail.chapterRead"
    } else {
        "detail.filterUnread"
    });
    let marker = if e.read { "✓" } else { "●" };
    text(format!("{marker} {chapter}"))
        .label(format!("{status} · {chapter}"))
        .dir(Direction::Auto)
        .font(BODY)
        .truncate()
        .color(if !enabled || e.read {
            c.text_muted
        } else {
            c.text_primary
        })
        .key(format!("updates-read-{id}"))
        .role("button")
        .focusable(enabled)
        .disabled(!enabled)
        .on_press(move |s: &mut State| s.send(Command::ReadUpdate { id }))
}

fn render(s: &State, m: &ReaderState, c: &Colors, item: &Row) -> El {
    let i = &s.i18n;
    match item {
        Row::Date(date) => row()
            .h_full()
            .center_y()
            .gap(12.)
            .child(
                text(day_label(i, *date))
                    .font(TITLE)
                    .color(c.text_secondary),
            )
            .child(el().h(1.).grow(1.).fill(c.border_hairline)),
        Row::Chapter { index, group } => chapter(s, m, c, &m.updates[*index], group.as_deref()),
        Row::Toggle(key, n) => {
            let label = if s.updates.expanded.contains(key) {
                i.t("updates.showFewer")
            } else {
                i.t_args("updates.showMore", &[("count", &n.to_string())])
            };
            let key = key.clone();
            row().child(el().w(44.)).child(ActionButton::Ghost.build(
                c,
                label,
                move |s: &mut State| {
                    if !s.updates.expanded.remove(&key) {
                        s.updates.expanded.insert(key.clone());
                    }
                    s.updates.invalidate();
                },
            ))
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
            row()
                .h_full()
                .center_y()
                .gap(10.)
                .child(icon(&icons::ALERT, 20.).color(c.warn))
                .child(
                    col()
                        .grow(1.)
                        .min_w(0.)
                        .on_press(go)
                        .role("button")
                        .focusable(true)
                        .child(
                            text(e.novel_title.clone())
                                .dir(Direction::Auto)
                                .truncate()
                                .font(TITLE)
                                .color(c.text_primary),
                        )
                        .child(
                            text(e.message.clone())
                                .truncate()
                                .font(META)
                                .color(c.text_secondary),
                        ),
                )
                .child(
                    ActionButton::Secondary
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
                .child(ActionButton::Ghost.build(
                    c,
                    i.t("updates.dismiss"),
                    move |s: &mut State| {
                        s.send(Command::DismissUpdateIssue {
                            source_id: source_id.clone(),
                            novel_url: novel_url.clone(),
                        })
                    },
                ))
        }
    }
}

fn toolbar(s: &State, m: &ReaderState, c: &Colors, feed: &Feed) -> El {
    let i = &s.i18n;
    let u = &s.updates;
    let mut bar = row().px(24.).gap(6.).center_y().pb(10.).flex_wrap();
    if !m.update_issues.is_empty() {
        for issues in [false, true] {
            let label = if issues {
                format!("{}  {}", i.t("updates.issues"), m.update_issues.len())
            } else {
                i.t("updates.title")
            };
            bar = bar.child(
                chip(c, label, u.issues == issues, move |s, _| {
                    s.updates.issues = issues
                })
                .key(if issues {
                    "updates-issues"
                } else {
                    "updates-feed"
                }),
            );
        }
    }
    if !u.issues && !m.updates.is_empty() {
        bar = bar.child(
            chip(c, i.t("library.filterUnread"), u.unread, |s, tx| {
                s.updates.unread = !s.updates.unread;
                s.updates.invalidate();
                tx.scroll_to_instant("updates-list", 0., 0.);
            })
            .key("updates-unread"),
        );
        if feed.subscriptions {
            bar = bar.child(
                chip(
                    c,
                    i.t("library.filterNotifications"),
                    u.subscribed,
                    |s, tx| {
                        s.updates.subscribed = !s.updates.subscribed;
                        s.updates.invalidate();
                        tx.scroll_to_instant("updates-list", 0., 0.);
                    },
                )
                .key("updates-subscribed"),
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
        bar = bar.child(el().grow(1.)).child(
            text(format!(
                "{label}  {} · {}",
                day_label(i, day(last.finished_at)),
                time(last.finished_at)
            ))
            .font(META)
            .color(if last.failed {
                c.danger
            } else {
                c.text_secondary
            }),
        );
    }
    bar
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
    if issues || !m.updates.is_empty() {
        actions = actions.child(
            more(c, i.t("updates.moreActions"), |s| s.updates.menu = true).key("updates-more"),
        );
    }
    let mut page = col()
        .grow(1.)
        .min_h(0.)
        .child(SectionHeader::build(c, i.t("updates.title"), actions))
        .child(toolbar(s, m, c, &feed));
    if let Some(p) = &m.library_update {
        let label = match (p.downloading, p.current.as_deref()) {
            (true, Some(title)) => {
                i.t_args("libraryUpdate.downloadingNewNamed", &[("title", title)])
            }
            (false, Some(title)) => i.t_args("libraryUpdate.checking", &[("title", title)]),
            (true, None) => i.t("libraryUpdate.downloadingNew"),
            _ => i.t("libraryUpdate.updating"),
        };
        let count = if p.total > 0 {
            format!("{} / {}", p.done, p.total)
        } else {
            i.t("libraryUpdate.starting")
        };
        page = page.child(
            col().px(24.).pb(8.).child(
                row()
                    .key("updates-progress")
                    .role("status")
                    .padding(12.)
                    .gap(12.)
                    .center_y()
                    .radius(8.)
                    .fill(c.bg_surface)
                    .child(icon(&icons::UPDATES, 20.).color(c.accent))
                    .child(
                        col()
                            .min_w(0.)
                            .grow(1.)
                            .gap(6.)
                            .child(text(label).truncate().font(BODY).color(c.text_primary))
                            .child(progress(c, p.done as f32 / p.total.max(1) as f32)),
                    )
                    .child(
                        text(count)
                            .font(META)
                            .dir(Direction::Ltr)
                            .color(c.text_secondary),
                    )
                    .child(
                        ActionButton::Ghost
                            .build(c, i.t("common.cancel"), |s: &mut State| {
                                s.send(Command::CancelLibraryUpdate)
                            })
                            .key("updates-cancel"),
                    ),
            ),
        );
    }
    if issues {
        let rows = m
            .update_issues
            .iter()
            .enumerate()
            .map(|(n, e)| {
                Item::new(
                    format!("issue-{}:{}", e.source_id, e.novel_url),
                    64.,
                    Row::Issue(n),
                )
            })
            .collect();
        page = page.child(list("updates-problems", Rc::new(rows), *c, render));
    } else if feed.rows.is_empty() {
        let filtered = !m.updates.is_empty();
        page = page.child(
            EmptyState {
                illustration: icon(&icons::UPDATES, 48.).color(c.accent),
                title: i.t(if !filtered {
                    "updates.noneYet"
                } else if u.unread {
                    "updates.caughtUp"
                } else {
                    "browse.noResults"
                }),
                detail: if m.library.is_empty() {
                    Some(i.t("updates.emptyNoLibrary"))
                } else {
                    None
                },
                actions: if filtered {
                    ActionButton::Secondary
                        .build(c, i.t("common.clearFilters"), |s: &mut State| {
                            s.updates.unread = false;
                            s.updates.subscribed = false;
                            s.updates.invalidate();
                        })
                        .key("updates-reset")
                } else {
                    el()
                },
                secondary: None,
            }
            .build(c),
        );
    } else {
        page = page.child(list("updates-list", feed.rows.clone(), *c, render));
    }
    if u.menu {
        page = page.child(
            menu(c, "updates-more", |s| s.updates.close()).child(
                ActionButton::Ghost
                    .build(
                        c,
                        i.t(if issues {
                            "updates.dismissAllIssues"
                        } else {
                            "updates.clear"
                        }),
                        |s: &mut State| {
                            s.updates.menu = false;
                            s.updates.clear = true;
                        },
                    )
                    .key("updates-clear"),
            ),
        );
    }
    if let Some(id) = u.entry
        && let Some(e) = m.updates.iter().find(|e| e.id == id)
    {
        let mut popup = menu(c, &format!("updates-more-{id}"), |s| s.updates.close());
        if !e.locked {
            let read = !e.read;
            popup = popup.child(
                ActionButton::Ghost
                    .build(
                        c,
                        i.t(if read {
                            "updates.markRead"
                        } else {
                            "updates.markUnread"
                        }),
                        move |s: &mut State| {
                            s.updates.close();
                            s.send(Command::MarkUpdatesRead {
                                ids: vec![id],
                                read,
                            })
                        },
                    )
                    .key("updates-mark"),
            );
        }
        page = page.child(
            popup.child(
                ActionButton::Ghost
                    .build(c, i.t("updates.removeFromList"), move |s: &mut State| {
                        s.updates.close();
                        s.send(Command::RemoveUpdates { ids: vec![id] })
                    })
                    .key("updates-remove"),
            ),
        );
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
        page = page.children(confirm(
            s,
            t,
            i.t(title),
            i.t(msg),
            i.t(action),
            |s| s.updates.close(),
            move |s| {
                s.updates.close();
                s.send(if issues {
                    Command::ClearUpdateIssues
                } else {
                    Command::ClearUpdates
                })
            },
        ));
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
                        tx.scroll_to_instant("updates-list", 0., 850. * (44. + 6. * 68.))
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
        assert_eq!(filtered.rows.len(), 6);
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
        assert_eq!(rows.len(), 10);
        let Row::Toggle(key, 3) = &rows[4].value else {
            panic!()
        };
        u.expanded.insert(key.clone());
        assert_eq!(project(&m, &u).rows.len(), 13);
    }
}
