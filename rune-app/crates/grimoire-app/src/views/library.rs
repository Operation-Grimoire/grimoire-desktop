//! Library controls operate on the sidecar projection. Only mounted rows request images.
use crate::State;
use grimoire_core::{BookRef, Category, Command, ReaderState, Route, SavedBook};
use grimoire_i18n::I18n;
use grimoire_theme::{
    BODY, CAPTION, Colors, DISPLAY, META, TITLE, Theme,
    components::{ActionButton, EmptyState, ModalDialog, PinInput, SearchInput, ShellAction, content_chrome_padding},
    icons, radius, space,
};
use rune::{
    Align, Color, Direction, El, Icon, ImageCache, Pixels, ScrollSpec, Side, SurfaceFit, TextEdit,
    Tx, col, el, icon, row, text,
};
use std::{
    collections::{HashMap, HashSet},
    hash::{DefaultHasher, Hash, Hasher},
    path::{Path, PathBuf},
    rc::Rc,
    sync::Arc,
};

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Hash)]
enum Tab {
    #[default]
    All,
    Uncategorized,
    Category(i64),
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
enum Sort {
    #[default]
    LastRead,
    Title,
    Added,
    Unread,
    Rating,
    Updated,
    Total,
}

const SORTS: [(Sort, &str); 7] = [
    (Sort::LastRead, "library.sortLastRead"),
    (Sort::Title, "library.sortTitle"),
    (Sort::Added, "library.sortAdded"),
    (Sort::Unread, "library.sortUnread"),
    (Sort::Rating, "library.sortRating"),
    (Sort::Updated, "library.sortLastUpdated"),
    (Sort::Total, "library.sortTotal"),
];

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum Filter {
    Unread,
    Started,
    Completed,
    Downloaded,
    Locker,
}

const FILTERS: [(Filter, &str); 5] = [
    (Filter::Unread, "library.filterUnread"),
    (Filter::Started, "history.reading"),
    (Filter::Completed, "status.completed"),
    (Filter::Downloaded, "library.filterDownloaded"),
    (Filter::Locker, "bookLocker.title"),
];

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum Panel {
    #[default]
    Closed,
    Categories,
    Filters,
    Sort,
    Move,
    Remove,
    Pin,
    Import,
}

struct Pin {
    first: TextEdit,
    confirm: TextEdit,
    error: Option<String>,
    submitted: bool,
}
impl Default for Pin {
    fn default() -> Self {
        Self {
            first: TextEdit::new("").secure(),
            confirm: TextEdit::new("").secure(),
            error: None,
            submitted: false,
        }
    }
}

struct Picker {
    path: TextEdit,
    entries: Vec<(PathBuf, bool)>,
    error: bool,
}

#[derive(Default)]
pub(crate) struct Library {
    pub(crate) images: Option<ImageCache>,
    tab: Tab,
    list: bool,
    sort: Sort,
    ascending: bool,
    filters: HashSet<Filter>,
    sources: HashSet<String>,
    selecting: bool,
    selected: HashSet<BookRef>,
    panel: Panel,
    pin: Pin,
    category_name: TextEdit,
    editing: Option<i64>,
    deleting: Option<i64>,
    hide: Option<i64>,
    undo: Vec<BookRef>,
    picker: Option<Picker>,
    // The CLI scenes have no engine or network.
    samples: HashMap<String, Pixels>,
    start_at_middle: bool,
}

impl Library {
    pub(crate) fn reset_account(&mut self) {
        self.reset_session();
        self.filters.clear();
    }
    pub(crate) fn modal_open(&self) -> bool {
        self.panel != Panel::Closed
    }
    fn close(&mut self) {
        self.panel = Panel::Closed;
        self.pin = Pin::default();
        self.category_name = TextEdit::new("");
        self.editing = None;
        self.deleting = None;
        self.hide = None;
        self.picker = None;
    }

    fn finish_selection(&mut self) {
        self.selecting = false;
        self.selected.clear();
        self.close();
    }

    pub(crate) fn reset_session(&mut self) {
        self.finish_selection();
        self.tab = Tab::All;
        self.sources.clear();
        self.undo.clear();
    }

    pub(crate) fn receive(&mut self, m: &ReaderState, route: Route) {
        if route != Route::Library {
            self.undo.clear();
            if self.selecting || self.panel != Panel::Closed {
                self.finish_selection();
            }
            return;
        }
        if self.panel == Panel::Pin && m.hidden_shelves_unlocked {
            self.close();
        }
        let access = Access::new(m);
        if !access.has_tab(self.tab) {
            self.tab = Tab::All;
        }
        if !self.selected.is_empty() {
            let available: HashSet<_> = m
                .library
                .iter()
                .filter(|b| access.allows(b))
                .map(|b| (b.source_id.as_str(), b.novel_url.as_str()))
                .collect();
            self.selected
                .retain(|b| available.contains(&(b.source_id.as_str(), b.novel_url.as_str())));
            if self.selected.is_empty() && matches!(self.panel, Panel::Remove | Panel::Move) {
                self.close();
            }
        }
    }

    fn clear_filters(&mut self) {
        self.filters.clear();
        self.sources.clear();
    }
}

// A locked category can be absent entirely. Never treat a missing category as Uncategorized.
struct Access<'a> {
    categories: HashMap<i64, &'a Category>,
    locked: HashSet<(&'a str, &'a str)>,
}
impl<'a> Access<'a> {
    fn new(m: &'a ReaderState) -> Self {
        Self {
            categories: m
                .categories
                .iter()
                .filter(|c| !c.is_hidden || m.hidden_shelves_unlocked)
                .map(|c| (c.id, c))
                .collect(),
            locked: m
                .locked_novels
                .iter()
                .flatten()
                .filter_map(|key| key.split_once(':'))
                .collect(),
        }
    }
    fn allows(&self, b: &SavedBook) -> bool {
        b.category_id
            .is_none_or(|id| self.categories.contains_key(&id))
            && !self
                .locked
                .contains(&(b.source_id.as_str(), b.novel_url.as_str()))
    }
    fn has_tab(&self, tab: Tab) -> bool {
        !matches!(tab, Tab::Category(id) if !self.categories.contains_key(&id))
    }
}

fn identity(b: &SavedBook) -> String {
    format!("{}:{}", b.source_id, b.novel_url)
}

fn in_locker(m: &ReaderState, b: &SavedBook) -> bool {
    m.cloud
        .as_ref()
        .filter(|c| c.email.is_some())
        .and_then(|c| c.book_locker.as_ref())
        .and_then(|locker| {
            if b.source_id == "0" {
                locker.files.get(&b.novel_url)
            } else {
                locker.files.get(&identity(b))
            }
        })
        .is_some_and(|file| file.in_cloud)
}

fn total(b: &SavedBook) -> i64 {
    (b.total_chapters - b.locked_count).max(0)
}

fn downloadable(m: &ReaderState, b: &SavedBook) -> bool {
    b.source_id != "0"
        && b.source_original != Some(true)
        && !m
            .sources
            .iter()
            .any(|s| s.source_id == b.source_id && s.epub == Some(true))
}

fn source_label(m: &ReaderState, i: &I18n, id: &str) -> String {
    if id == "0" {
        return i.t("library.localBooks");
    }
    m.sources
        .iter()
        .find(|s| s.source_id == id)
        .map(|s| s.name.clone())
        .or_else(|| m.known_source_names.as_ref()?.get(id).cloned())
        .unwrap_or_else(|| {
            i.t_args(
                "library.sourceNamed",
                &[("id", &id.chars().take(6).collect::<String>())],
            )
        })
}

struct Results<'a> {
    categories: Vec<&'a Category>,
    counts: HashMap<Tab, usize>,
    sources: Vec<(&'a str, String)>,
    selected: Vec<&'a SavedBook>,
    visible: Vec<usize>,
}

fn project<'a>(s: &State, m: &'a ReaderState) -> Results<'a> {
    let l = &s.library;
    let access = Access::new(m);
    let tab = if access.has_tab(l.tab) {
        l.tab
    } else {
        Tab::All
    };
    let categories = m
        .categories
        .iter()
        .filter(|c| access.categories.contains_key(&c.id))
        .collect();
    let mut counts = HashMap::new();
    let mut ids = HashSet::new();
    let mut selected = Vec::new();
    let mut visible = Vec::new();
    let q = s.search.text.trim().to_lowercase();
    for (idx, b) in m
        .library
        .iter()
        .enumerate()
        .filter(|(_, b)| access.allows(b))
    {
        ids.insert(b.source_id.as_str());
        let own = b.category_id.map_or(Tab::Uncategorized, Tab::Category);
        let public = b
            .category_id
            .is_none_or(|id| !access.categories[&id].is_hidden);
        *counts.entry(own).or_default() += 1;
        if public {
            *counts.entry(Tab::All).or_default() += 1;
        }
        if l.selecting && !l.selected.is_empty() && l.selected.contains(&BookRef::from(b)) {
            selected.push(b);
        }
        if !(own == tab || (tab == Tab::All && public)) {
            continue;
        }
        if !q.is_empty()
            && !b.novel.title.to_lowercase().contains(&q)
            && b.novel
                .author
                .as_ref()
                .is_none_or(|a| !a.to_lowercase().contains(&q))
        {
            continue;
        }
        if l.filters.iter().all(|filter| match filter {
            Filter::Unread => b.unread_count > 0,
            Filter::Started => b.started,
            Filter::Completed => b.novel.status == "COMPLETED",
            Filter::Downloaded => b.downloaded_count > 0,
            Filter::Locker => in_locker(m, b),
        }) {
            visible.push(idx);
        }
    }
    // A source may temporarily disappear on relock. Its name and filter must disappear too.
    if l.sources.iter().any(|id| ids.contains(id.as_str())) {
        visible.retain(|&idx| l.sources.contains(&m.library[idx].source_id));
    }
    let mut sources: Vec<_> = ids
        .into_iter()
        .map(|id| (id, source_label(m, &s.i18n, id)))
        .collect();
    sources.sort_by(|a, b| a.1.cmp(&b.1).then(a.0.cmp(b.0)));
    if l.sort == Sort::Title {
        visible.sort_by_cached_key(|&idx| m.library[idx].novel.title.to_lowercase());
        if !l.ascending {
            visible.reverse();
        }
    } else {
        visible.sort_by(|&a, &b| {
            let (a, b) = (&m.library[a], &m.library[b]);
            let title = || a.novel.title.cmp(&b.novel.title);
            let order = match l.sort {
                Sort::LastRead => a.last_read_at.cmp(&b.last_read_at),
                Sort::Added => a.added_at.cmp(&b.added_at),
                Sort::Updated => a.last_updated.cmp(&b.last_updated),
                Sort::Unread => a.unread_count.cmp(&b.unread_count),
                Sort::Rating => a.user_rating.cmp(&b.user_rating),
                Sort::Total => total(a).cmp(&total(b)),
                Sort::Title => unreachable!(),
            };
            (if l.ascending { order } else { order.reverse() }).then_with(title)
        });
    }
    Results {
        categories,
        counts,
        sources,
        selected,
        visible,
    }
}

macro_rules! glyph {
    ($name:ident, $path:literal) => {
        static $name: Icon = Icon { name: stringify!($name), view: 24., body: concat!(
            r#"<path fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" d=""#,
            $path, r#""/>"#) };
    }
}
glyph!(GRID, "M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z");
glyph!(LIST, "M3 5h1m4 0h13M3 12h1m4 0h13M3 19h1m4 0h13");
glyph!(FILTER, "M3 5h18M6 12h12M9 19h6");
glyph!(SORT_UP, "M3 6h9m-9 6h7m-7 6h5m9 1V4m-4 4 4-4 4 4");
glyph!(SORT_DOWN, "M3 6h9m-9 6h7m-7 6h5m9-14v15m-4-4 4 4 4-4");
glyph!(CHECK, "M5 12l5 5L20 7");
glyph!(SELECT, "M12 4H4v16h16V10M8 11l4 4L21 4");
glyph!(CLOSE, "M6 6l12 12M6 18 18 6");
glyph!(LOCK, "M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3m-4 5v2");
glyph!(UNLOCK, "M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0m-4 8v2");
glyph!(
    CLOUD,
    "M6 18h12a4.5 4.5 0 0 0 0-9 6 6 0 0 0-11.5 0A4.5 4.5 0 0 0 6 18Z"
);
glyph!(NEXT, "M9 5l7 7-7 7");
glyph!(ADD, "M12 4v16M4 12h16");

fn control(c: &Colors, label: String, active: bool) -> El {
    row()
        .h(34.)
        .px(10.)
        .gap(6.)
        .center()
        .radius(radius::CONTROL)
        .role("button")
        .label(label.clone())
        .help(label)
        .fill(if active {
            c.accent_soft
        } else {
            Color::TRANSPARENT
        })
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.accent)
}

/// A checkbox with its label, as Manage categories shows "Default" and "Hidden": a box that shows a tick when on.
fn choice(c: &Colors, label: String, on: bool) -> El {
    let mut tick = el()
        .size(16., 16.)
        .radius(4.)
        .center()
        .fill(c.bg_surface)
        .border(1., c.control_border_hover);
    if on {
        tick = tick
            .fill(c.accent)
            .border(1., c.accent)
            .child(icon(&CHECK, 13.).color(c.accent_fg));
    }
    control(c, label.clone(), false)
        .role("checkbox")
        .checked(on)
        .child(tick)
        .child(
            text(label)
                .font(META)
                .color(if on { c.text_primary } else { c.text_secondary }),
        )
}

fn tool(c: &Colors, label: String, glyph: &'static Icon, active: bool, wide: bool) -> El {
    let color = if active { c.accent } else { c.text_secondary };
    let face =
        control(c, label.clone(), active).child(icon(glyph, 17.).mirror_in_rtl().color(color));
    if wide {
        face.child(text(label).font(BODY).color(color).truncate())
    } else {
        face.w(34.).px(0.)
    }
}

fn count(i: &I18n, key: &str, n: usize) -> String {
    i.t_args(key, &[("count", &n.to_string())])
}

fn toggle<T: Eq + Hash>(set: &mut HashSet<T>, value: T) {
    if !set.remove(&value) {
        set.insert(value);
    }
}

const SCROLL: &str = "library-scroll";

fn top(_: &mut State, tx: &mut Tx) {
    tx.scroll_to_instant(SCROLL, 0., 0.);
}

fn toolbar(s: &State, m: &ReaderState, t: &Theme, width: f32, populated: bool) -> El {
    let (l, i, c) = (&s.library, &s.i18n, &t.colors);
    let (chrome_left, chrome_right) = content_chrome_padding();
    let mut bar = row()
        .key("library-toolbar")
        .w_full()
        .h(74.)
        .pl(space::PAGE + chrome_left)
        .pr(space::PAGE + chrome_right)
        .gap(6.)
        .center_y()
        .window_drag()
        .child(
            text(i.t("library.title"))
                .font(DISPLAY)
                .color(c.text_primary)
                .max_w(155.)
                .truncate(),
        )
        .child(el().w(6.))
        .child(
            el().grow(1.).min_w(0.).child(
                SearchInput::field(&s.search, &i.t("library.searchPlaceholder"))
                    .on_edit(|s: &mut State| &mut s.search)
                    .on_change(top)
                    .build(&t.kit)
                    .key("library-search")
                    .w_full(),
            ),
        );
    if populated {
        let sort = SORTS.iter().find(|(v, _)| *v == l.sort).unwrap().1;
        let wide = width >= 915.;
        bar = bar
            .child(
                tool(
                    c,
                    i.t(sort),
                    if l.ascending { &SORT_UP } else { &SORT_DOWN },
                    l.panel == Panel::Sort,
                    wide,
                )
                .key("library-sort")
                .label(i.t("library.sortBy"))
                .max_w(150.)
                .on_press(|s: &mut State| s.library.panel = Panel::Sort),
            )
            .child(
                tool(
                    c,
                    i.t("library.filters"),
                    &FILTER,
                    l.panel == Panel::Filters,
                    wide,
                )
                .key("library-filters")
                .max_w(110.)
                .on_press(|s: &mut State| s.library.panel = Panel::Filters),
            )
            .child(
                row()
                    .gap(2.)
                    .radius(8.)
                    .fill(c.control_bg)
                    .padding(2.)
                    .children(
                        [
                            (false, "library.switchToGrid", &GRID),
                            (true, "library.switchToList", &LIST),
                        ]
                        .map(|(list, key, glyph)| {
                            tool(c, i.t(key), glyph, list == l.list, false)
                                .key(if list { "library-list" } else { "library-grid" })
                                .on_press(move |s: &mut State, tx: &mut Tx| {
                                    s.library.list = list;
                                    top(s, tx);
                                })
                        }),
                    ),
            )
            .child(
                tool(c, i.t("library.selectMultiple"), &SELECT, false, false)
                    .key("library-select")
                    .on_press(|s: &mut State| s.library.selecting = true),
            );
    }
    let label = i.t("chapterList.importBook");
    bar.child(
        if width >= 650. {
            ActionButton::Primary
                .build(c, label, choose_book)
                .max_w(155.)
        } else {
            tool(c, label, &ADD, true, false).on_press(choose_book)
        }
        .key("library-import")
        .disabled(m.busy),
    )
}

fn tabs(s: &State, m: &ReaderState, results: &Results, c: &Colors, width: f32) -> El {
    let i = &s.i18n;
    let tab = |value: Tab, name: String, hidden: bool| {
        let active = value == s.library.tab;
        let n = results.counts.get(&value).copied().unwrap_or(0);
        let fg = if active { c.accent } else { c.text_secondary };
        let mut face = control(c, name.clone(), active)
            .key(format!("library-tab-{value:?}"))
            .max_w(220.);
        if hidden {
            face = face.child(icon(&LOCK, 14.).color(fg));
        }
        face.child(text(name).font(BODY).color(fg).truncate().shrink())
            .child(text(n.to_string()).font(META).color(fg))
            .on_press(move |s: &mut State, tx: &mut Tx| {
                s.library.tab = value;
                top(s, tx);
            })
    };
    let strip = row()
        .key("library-tabs")
        .scroll_x()
        .grow(1.)
        .min_w(0.)
        .h(42.)
        .center_y()
        .gap(4.)
        .child(tab(Tab::All, i.t("library.all"), false))
        .children(
            results
                .categories
                .iter()
                .map(|cat| tab(Tab::Category(cat.id), cat.name.clone(), cat.is_hidden)),
        )
        .child(tab(Tab::Uncategorized, i.t("library.uncategorized"), false));
    let mut bar = row()
        .w_full()
        .center_y()
        .px(space::PAGE)
        .gap(8.)
        .pb(10.)
        .child(strip)
        .child(
            tool(c, i.t("library.manageCategories"), &LIST, false, false)
                .key("manage-categories")
                .on_press(|s: &mut State| s.library.panel = Panel::Categories),
        );
    if m.has_hidden_shelves || m.hidden_shelves_unlocked {
        let open = m.hidden_shelves_unlocked;
        bar = bar.child(
            tool(
                c,
                i.t(if open { "hidden.lock" } else { "hidden.unlock" }),
                if open { &UNLOCK } else { &LOCK },
                open,
                width >= 690.,
            )
            .key("library-lock")
            .max_w(235.)
            .disabled(m.busy)
            .on_press(move |s: &mut State| {
                if open {
                    s.library.finish_selection();
                    s.library.tab = Tab::All;
                    s.send(Command::LockHiddenShelves);
                } else {
                    s.library.panel = Panel::Pin;
                }
            }),
        );
    }
    bar
}

fn clear(s: &mut State, tx: &mut Tx) {
    s.library.clear_filters();
    top(s, tx);
}

fn filter_controls(s: &State, r: &Results, c: &Colors, chips: bool) -> El {
    let (l, i) = (&s.library, &s.i18n);
    let prefix = if chips { "library-chip" } else { "library" };
    let option = |name: String, active: bool| {
        let mut face = control(c, name.clone(), active).max_w(266.).child(
            text(name)
                .font(BODY)
                .color(if active { c.accent } else { c.text_primary })
                .shrink()
                .truncate(),
        );
        if chips {
            face = face
                .radius(17.)
                .h(30.)
                .child(icon(&CLOSE, 14.).color(c.accent));
        } else {
            face = face
                .role("checkbox")
                .checked(active)
                .border(1., c.border_hairline);
            if active {
                face = face.child(icon(&CHECK, 14.).color(c.accent));
            }
        }
        face
    };
    let mut body = if chips {
        row()
            .key("library-chips")
            .h(34.)
            .center_y()
            .gap(6.)
            .scroll_x()
            .grow(1.)
            .min_w(0.)
    } else {
        row().w_full().flex_wrap().gap(6.)
    };
    for (filter, key) in FILTERS {
        let active = l.filters.contains(&filter);
        if active || !chips {
            body = body.child(
                option(
                    if filter == Filter::Started && i.locale() == "en" {
                        // The existing translated catalogs call this reading state "Reading".
                        "Started".into()
                    } else {
                        i.t(key)
                    },
                    active,
                )
                .key(format!("{prefix}-filter-{filter:?}"))
                .on_press(move |s: &mut State, tx: &mut Tx| {
                    toggle(&mut s.library.filters, filter);
                    top(s, tx);
                }),
            );
        }
    }
    if !chips {
        body = col().w_full().gap(10.).child(body).child(
            text(i.t("library.source"))
                .font(TITLE)
                .color(c.text_primary),
        );
    }
    for &(id, ref name) in &r.sources {
        let active = l.sources.contains(id);
        if active || !chips {
            let id = id.to_owned();
            body = body.child(
                option(name.clone(), active)
                    .key(format!("{prefix}-source-{id}"))
                    .on_press(move |s: &mut State, tx: &mut Tx| {
                        toggle(&mut s.library.sources, id.clone());
                        top(s, tx);
                    }),
            );
        }
    }
    body
}

fn popup(s: &State, r: &Results, c: &Colors) -> El {
    let (l, i) = (&s.library, &s.i18n);
    let (trigger, heading, mut content) = match l.panel {
        Panel::Filters => (
            "library-filters",
            "library.filters",
            filter_controls(s, r, c, false),
        ),
        Panel::Sort => {
            let mut options = col().gap(4.);
            for (sort, key) in SORTS {
                let label = i.t(key);
                options = options.child(
                    control(c, label.clone(), l.sort == sort)
                        .key(format!("library-sort-{sort:?}"))
                        .child(text(label).font(BODY).color(c.text_primary))
                        .on_press(move |s: &mut State, tx: &mut Tx| {
                            s.library.sort = sort;
                            s.library.panel = Panel::Closed;
                            top(s, tx);
                        }),
                );
            }
            options = options.child(el().h(1.).fill(c.border_hairline)).children(
                [
                    (true, "library.ascending", &SORT_UP),
                    (false, "library.descending", &SORT_DOWN),
                ]
                .map(|(asc, key, glyph)| {
                    tool(c, i.t(key), glyph, l.ascending == asc, true)
                        .key(key)
                        .on_press(move |s: &mut State, tx: &mut Tx| {
                            s.library.ascending = asc;
                            s.library.panel = Panel::Closed;
                            top(s, tx);
                        })
                }),
            );
            ("library-sort", "library.sortBy", options)
        }
        Panel::Move => {
            let targets = std::iter::once((None, i.t("library.uncategorized"))).chain(
                r.categories
                    .iter()
                    .map(|cat| (Some(cat.id), cat.name.clone())),
            );
            let choices = col().gap(4.).children(targets.map(|(id, label)| {
                ActionButton::Ghost
                    .build(c, label, move |s: &mut State| bulk(s, Bulk::Move(id)))
                    .key(format!("library-move-{id:?}"))
            }));
            ("library-move", "library.category", choices)
        }
        _ => unreachable!(),
    };
    if l.panel == Panel::Filters {
        content = content.child(
            ActionButton::Secondary
                .build(c, i.t("common.clearFilters"), clear)
                .key("library-reset-filters"),
        );
    }
    col()
        .key("library-popup")
        .w(318.)
        .max_h(410.)
        .padding(14.)
        .gap(10.)
        .radius(12.)
        .border(1., c.border_strong)
        .fill(c.bg_elevated)
        .anchored_fit(trigger, Side::Bottom, Align::End, 6.)
        .modal(true, |s: &mut State| s.library.close())
        .child(
            row()
                .center_y()
                .child(
                    text(i.t(heading))
                        .font(TITLE)
                        .color(c.text_primary)
                        .grow(1.),
                )
                .child(
                    tool(c, i.t("common.close"), &CLOSE, false, false)
                        .key("library-popup-close")
                        .on_press(|s: &mut State| s.library.close()),
                ),
        )
        .child(
            col()
                .shrink()
                .min_h(0.)
                .scroll(ScrollSpec::default())
                .child(content),
        )
}

#[derive(Clone, Copy)]
enum Bulk {
    Read(bool),
    Move(Option<i64>),
    Download,
    Remove,
}

fn bulk_command(m: &ReaderState, selected: &[&SavedBook], action: Bulk) -> Option<Command> {
    if m.busy || (matches!(action, Bulk::Download) && m.offline) {
        return None;
    }
    let books: Vec<_> = selected
        .iter()
        .copied()
        .filter(|b| !matches!(action, Bulk::Download) || downloadable(m, b))
        .map(BookRef::from)
        .collect();
    if books.is_empty() {
        return None;
    }
    Some(match action {
        Bulk::Read(read) => Command::BulkMarkBooksRead { books, read },
        Bulk::Move(category_id) => Command::BulkSetBookCategory { books, category_id },
        Bulk::Download => Command::BulkDownloadBooks { books },
        Bulk::Remove => Command::RemoveFromLibrary { books },
    })
}

fn bulk(s: &mut State, action: Bulk) {
    let Some(m) = s.startup.state.as_ref() else {
        return;
    };
    let result = project(s, m);
    if let Some(command) = bulk_command(m, &result.selected, action) {
        s.library.finish_selection();
        if let Command::RemoveFromLibrary { books } = &command {
            s.library.undo.clone_from(books);
        }
        s.send(command);
    }
}

fn selection_bar(s: &State, m: &ReaderState, r: &Results, c: &Colors) -> El {
    let i = &s.i18n;
    let disabled = r.selected.is_empty() || m.busy;
    let mut actions = row()
        .gap(4.)
        .center_y()
        .flex_wrap()
        .child(
            ActionButton::Secondary
                .build(c, i.t("library.category"), |s: &mut State| {
                    s.library.panel = Panel::Move
                })
                .key("library-move")
                .disabled(disabled),
        )
        .children(
            [(true, "library.markRead"), (false, "library.markUnread")].map(|(read, key)| {
                ActionButton::Ghost
                    .build(c, i.t(key), move |s: &mut State| bulk(s, Bulk::Read(read)))
                    .key(key)
                    .disabled(disabled)
            }),
        );
    if r.selected.iter().any(|b| downloadable(m, b)) {
        actions = actions.child(
            ActionButton::Ghost
                .build(c, i.t("common.download"), |s: &mut State| {
                    bulk(s, Bulk::Download)
                })
                .key("library-download")
                .disabled(disabled || m.offline)
                .help(i.t(if m.offline {
                    "library.goOnlineToDownload"
                } else {
                    "library.queueAllChapters"
                })),
        );
    }
    let actions = actions.child(
        ActionButton::Danger
            .build(c, i.t("common.remove"), |s: &mut State| {
                s.library.panel = Panel::Remove
            })
            .key("library-remove")
            .disabled(disabled),
    );
    let (chrome_left, chrome_right) = content_chrome_padding();
    row()
        .key("library-selection")
        .label(i.t("library.selectionRegion"))
        .w_full()
        .pl(space::PAGE + chrome_left)
        .pr(space::PAGE + chrome_right)
        .py(14.)
        .window_drag()
        .center_y()
        .gap(8.)
        .flex_wrap()
        .justify_between()
        .child(
            row()
                .gap(8.)
                .center_y()
                .child(
                    tool(c, i.t("library.exitSelection"), &CLOSE, false, false)
                        .key("library-exit")
                        .on_press(|s: &mut State| s.library.finish_selection()),
                )
                .child(
                    text(count(i, "common.selectedCount", r.selected.len()))
                        .font(TITLE)
                        .color(c.text_primary),
                )
                .child(
                    ActionButton::Secondary
                        .build(
                            c,
                            count(i, "library.selectVisible", r.visible.len()),
                            |s: &mut State| {
                                if let Some(m) = &s.startup.state {
                                    s.library.selected = project(s, m)
                                        .visible
                                        .into_iter()
                                        .map(|idx| BookRef::from(&m.library[idx]))
                                        .collect();
                                }
                            },
                        )
                        .key("library-select-visible"),
                ),
        )
        .child(actions)
}

// Imported EPUB jackets arrive inline, already bounded to 96 KiB by DesktopBookImport.
// These are not proxy URLs. Accept only the raster forms emitted by the sidecar.
fn inline_jacket(url: &str) -> Option<Vec<u8>> {
    inline_raster(url, 128 * 1024)
}
pub(super) fn inline_raster(url: &str, limit: usize) -> Option<Vec<u8>> {
    let (mime, data) = url.strip_prefix("data:image/")?.split_once(";base64,")?;
    if !matches!(mime, "png" | "jpeg" | "webp" | "gif")
        || data.len() > limit
        || data.is_empty()
        || !data.len().is_multiple_of(4)
    {
        return None;
    }
    let mut bytes = Vec::with_capacity(data.len() / 4 * 3);
    let mut bits = 0u32;
    let mut remaining = 0;
    for c in data.trim_end_matches('=').bytes() {
        let digit = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            _ => return None,
        };
        bits = (bits << 6) | u32::from(digit);
        remaining += 6;
        if remaining >= 8 {
            remaining -= 8;
            bytes.push((bits >> remaining) as u8);
        }
    }
    Some(bytes)
}

// Reserve the decoded surface only while a tile is mounted. Rune wakes the window
// when its worker has decoded the bytes, without rebuilding the Library on arrival.
fn cover_pixels(s: &State, url: &str) -> Option<Pixels> {
    if let Some(sample) = s.library.samples.get(url) {
        return Some(sample.clone());
    }
    let cache = s.covers.clone();
    let engine = s.engine.as_ref()?;
    let images = s.library.images.as_ref()?;
    let mut hash = DefaultHasher::new();
    (s.startup.generation, &s.startup.cover_base_url, url).hash(&mut hash);
    let mut key = [0; 32];
    key[..8].copy_from_slice(&hash.finish().to_le_bytes());
    let (image, slot) = images.reserve_keyed_resized(key, [192., 264.], 2., SurfaceFit::Fill);
    if let Some(slot) = slot {
        let raw = url.to_owned();
        engine.runtime.spawn(async move {
            if !slot.is_wanted() {
                return;
            }
            if raw.starts_with("data:") {
                if let Some(bytes) = inline_jacket(&raw) {
                    slot.load(bytes);
                }
            } else if let Some(cache) = cache
                && let Ok(bytes) = cache.get(&raw).await
            {
                slot.load(bytes);
            }
        });
    }
    Some(image.pixels().clone())
}

fn cover(s: &State, b: &SavedBook, c: &Colors, w: f32, h: f32) -> El {
    let mut art = el()
        .size(w, h)
        .clip_rounded(if s.library.list { 5. } else { 10. })
        .fill(c.bg_surface)
        .border(1., c.border_hairline)
        .center()
        .child(icon(&icons::BOOK, w * 0.55).color(c.accent));
    if let Some(pixels) = b
        .novel
        .thumbnail_url
        .as_deref()
        .filter(|v| !v.is_empty())
        .and_then(|url| cover_pixels(s, url))
    {
        art = art.child(
            el().absolute(0., 0.)
                .size(w, h)
                .pixels_fit(&pixels, SurfaceFit::Fill),
        );
    }
    art
}

fn badges(s: &State, m: &ReaderState, b: &SavedBook, c: &Colors) -> El {
    let mut strip = row().gap(3.).center_y();
    let badge = |key: &str, number: i64, glyph: Option<&'static Icon>, bg: Color, fg: Color| {
        let mut tag = row()
            .radius(5.)
            .gap(3.)
            .px(5.)
            .h(21.)
            .fill(bg)
            .center()
            .help(s.i18n.t(key));
        if let Some(glyph) = glyph {
            tag = tag.child(icon(glyph, 14.).color(fg));
        }
        if number > 0 {
            tag = tag.child(
                text(if number > 999 {
                    "999+".into()
                } else {
                    number.to_string()
                })
                .font(CAPTION)
                .color(fg),
            );
        }
        tag
    };
    if b.unread_count > 0 {
        strip = strip.child(badge(
            "library.filterUnread",
            b.unread_count,
            None,
            c.accent,
            c.accent_fg,
        ));
    }
    if b.downloaded_count > 0 {
        strip = strip.child(badge(
            "library.filterDownloaded",
            b.downloaded_count,
            Some(&icons::DOWNLOADS),
            c.bg_elevated,
            c.text_primary,
        ));
    }
    if in_locker(m, b) {
        strip = strip.child(badge(
            "bookLocker.title",
            0,
            Some(&CLOUD),
            c.bg_elevated,
            c.accent,
        ));
    }
    strip
}

fn checkbox(c: &Colors, selected: bool) -> El {
    let face = el()
        .size(20., 20.)
        .radius(5.)
        .center()
        .fill(c.bg_surface)
        .border(1., c.control_border_hover);
    if selected {
        face.fill(c.accent)
            .child(icon(&CHECK, 16.).color(c.accent_fg))
    } else {
        face
    }
}

const LIST_HEIGHT: f32 = 90.;
const GAP: f32 = 16.;

fn resume(key: &BookRef) -> Command {
    Command::ResumeSaved {
        source_id: key.source_id.clone(),
        novel_url: key.novel_url.clone(),
    }
}

fn tile(s: &State, m: &ReaderState, b: &SavedBook, c: &Colors, width: f32) -> El {
    let l = &s.library;
    let id = BookRef::from(b);
    let selected = l.selecting && l.selected.contains(&id);
    let title = text(b.novel.title.clone())
        .font(TITLE)
        .dir(Direction::Auto)
        .color(c.text_primary)
        .truncate();
    let byline = b
        .novel
        .author
        .clone()
        .filter(|a| !a.is_empty())
        .unwrap_or_else(|| source_label(m, &s.i18n, &b.source_id));
    let author = text(byline)
        .dir(Direction::Auto)
        .font(META)
        .color(c.text_secondary)
        .truncate();
    let tags = badges(s, m, b, c);
    let mut face = if l.list {
        let mut line = row()
            .w_full()
            .h(LIST_HEIGHT - 6.)
            .px(10.)
            .gap(14.)
            .center_y();
        if l.selecting {
            line = line.child(checkbox(c, selected));
        }
        line = line
            .child(cover(s, b, c, 48., 66.))
            .child(col().min_w(0.).grow(1.).gap(4.).child(title).child(author))
            .child(tags);
        if width > 650. && total(b) > 0 {
            let fraction = (b.read_count as f32 / total(b) as f32).clamp(0., 1.);
            let progress = s.i18n.t_args(
                "library.readProgress",
                &[
                    ("read", &b.read_count.to_string()),
                    ("total", &total(b).to_string()),
                    ("percent", &format!("{:.0}", 100. * fraction)),
                ],
            );
            line = line.child(
                col()
                    .w(166.)
                    .gap(6.)
                    .child(text(progress).font(META).truncate().color(c.text_secondary))
                    .child(
                        row()
                            .h(4.)
                            .radius(2.)
                            .fill(c.control_bg_hover)
                            .child(el().size(166. * fraction, 4.).radius(2.).fill(c.accent)),
                    ),
            );
        }
        if !l.selecting {
            line = line.child(icon(&NEXT, 16.).mirror_in_rtl().color(c.text_muted));
        }
        line
    } else {
        let h = (width * 1.32).round();
        let mut overlay = col()
            .absolute(0., 0.)
            .size(width, h)
            .padding(8.)
            .items_start()
            .child(tags);
        if l.selecting {
            overlay = overlay.child(el().grow(1.)).child(checkbox(c, selected));
        }
        col()
            .w(width)
            .gap(7.)
            .child(cover(s, b, c, width, h).child(overlay))
            .child(col().gap(2.).px(2.).child(title).child(author))
    };
    if !l.selecting && b.started {
        let key = id.clone();
        let name = s.i18n.t("library.resumeReading");
        face = face.child(
            control(c, name, false)
                .size(34., 34.)
                .px(0.)
                .fill(c.bg_surface)
                .hover_fill(c.bg_surface_hover)
                .border(1., c.text_secondary)
                .focus_ring(3., 2., c.text_primary)
                .child(icon(&NEXT, 18.).mirror_in_rtl().color(c.text_primary))
                .absolute(
                    6.,
                    if l.list {
                        18.
                    } else {
                        (width * 1.32).round() - 42.
                    },
                )
                .key(format!("resume-{}", identity(b)))
                .on_press(move |s: &mut State| s.send(resume(&key))),
        );
    }
    face = face
        .key(format!("library-book-{}", identity(b)))
        .label(b.novel.title.clone())
        .radius(radius::SURFACE)
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.accent);
    if selected {
        face = face.fill(c.accent_soft).border(2., c.accent);
    }
    if l.selecting {
        face = face.role("checkbox").checked(selected);
    } else {
        face = face.role("button");
    }
    face.on_press(move |s: &mut State| {
        if s.library.selecting {
            toggle(&mut s.library.selected, id.clone());
        } else {
            s.send(Command::OpenSaved {
                source_id: id.source_id.clone(),
                novel_url: id.novel_url.clone(),
            });
        }
    })
}

fn viewport(s: &State, visible: Vec<usize>, c: Colors, width: f32) -> El {
    let list = s.library.list;
    let space = width - 2. * space::PAGE;
    let columns = if list {
        1
    } else {
        (((space + GAP) / (150. + GAP)) as usize).max(1)
    };
    let tile_width = ((space + GAP) / columns as f32 - GAP).floor();
    let height = if list {
        LIST_HEIGHT
    } else {
        (tile_width * 1.32).round() + 7. + 20. + 2. + 16. + GAP
    };
    let indices = Rc::new(visible);
    let keys = indices.clone();
    let count = indices.len().div_ceil(columns);
    let rows = col()
        .key(if list {
            "library-lines"
        } else {
            "library-cards"
        })
        .w_full()
        .px(space::PAGE)
        .py(4.)
        .virtual_rows(
            count,
            height,
            move |s: &State, idx| {
                let m = s.startup.state.as_ref().unwrap();
                format!("library-row-{}", identity(&m.library[keys[idx * columns]])).into()
            },
            move |s: &State, idx| {
                let m = s.startup.state.as_ref().unwrap();
                let start = idx * columns;
                row().w_full().h(height).gap(GAP).items_start().children(
                    indices[start..(start + columns).min(indices.len())]
                        .iter()
                        .map(|&idx| tile(s, m, &m.library[idx], &c, tile_width)),
                )
            },
        )
        .virtual_overscan(0.45, 0.12);
    let mut viewport = col()
        .key(SCROLL)
        .grow(1.)
        .min_h(0.)
        .w_full()
        .scroll(ScrollSpec::default())
        .child(rows);
    if s.library.start_at_middle {
        viewport = viewport.on_mount(move |_: &mut State, tx| {
            tx.scroll_to_instant(SCROLL, 0., (count / 2) as f32 * height)
        });
    }
    viewport
}

fn empty(s: &State, r: &Results, c: &Colors) -> El {
    let i = &s.i18n;
    let empty_library = r.sources.is_empty();
    let empty_tab = !r.counts.contains_key(&s.library.tab);
    let (title, detail, actions) = if empty_library {
        (
            i.t("library.emptyTitle"),
            i.t("library.emptyHint"),
            ActionButton::Primary
                .build(c, i.t("library.browseSources"), |s: &mut State| {
                    s.dispatch(ShellAction::Navigate(Route::Browse))
                })
                .key("browse-sources"),
        )
    } else {
        let category = match s.library.tab {
            Tab::Category(id) => r
                .categories
                .iter()
                .find(|cat| cat.id == id)
                .map(|cat| cat.name.clone())
                .unwrap_or_default(),
            Tab::Uncategorized => i.t("library.uncategorized"),
            Tab::All => i.t("library.all"),
        };
        (
            if empty_tab {
                format!("{category} · 0")
            } else {
                i.t("library.noMatches")
            },
            if empty_tab {
                i.t("library.emptyHint")
            } else {
                String::new()
            },
            ActionButton::Secondary
                .build(c, i.t("library.resetView"), |s: &mut State| {
                    s.search = TextEdit::new("");
                    s.library.tab = Tab::All;
                    s.library.clear_filters();
                })
                .key("library-reset"),
        )
    };
    EmptyState {
        title,
        detail: (!detail.trim().is_empty()).then_some(detail),
        actions,
        illustration: icon(&icons::BOOK, 96.).color(c.accent),
        secondary: None,
    }
    .build(c)
    .key("library-empty")
}

pub(super) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let (l, i, c) = (&s.library, &s.i18n, &t.colors);
    let width = rune::memo::layout_size("content").map_or(531., |size| size[0].max(320.));
    let r = project(s, m);
    let mut page = col()
        .grow(1.)
        .min_h(0.)
        .w_full()
        .on_escape(|s: &mut State, _| s.library.finish_selection())
        .on_drop_files(|s: &mut State, files, _| {
            if let Some(file) = files.iter().find(|path| is_book(path)) {
                prepare(s, file);
            }
        })
        .child(if l.selecting {
            selection_bar(s, m, &r, c)
        } else {
            toolbar(s, m, t, width, !r.sources.is_empty())
        });
    page = page.child(tabs(s, m, &r, c, width));
    if !l.undo.is_empty()
        && !m.busy
        && l.undo.iter().all(|key| {
            !m.library
                .iter()
                .any(|b| b.favorite && BookRef::from(b) == *key)
        })
    {
        page = page.child(
            row()
                .px(space::PAGE)
                .gap(10.)
                .center_y()
                .child(text(i.t("library.removed")).color(c.text_primary))
                .child(
                    ActionButton::Secondary
                        .build(c, i.t("common.undo"), |s: &mut State| {
                            let books = std::mem::take(&mut s.library.undo);
                            s.send(Command::RestoreToLibrary { books });
                        })
                        .key("undo-removal"),
                )
                .child(
                    ActionButton::Ghost.build(c, i.t("common.close"), |s: &mut State| {
                        s.library.undo.clear()
                    }),
                ),
        );
    }
    if !l.filters.is_empty() || r.sources.iter().any(|(id, _)| l.sources.contains(*id)) {
        page = page.child(
            row()
                .px(space::PAGE)
                .pb(10.)
                .center_y()
                .gap(8.)
                .child(filter_controls(s, &r, c, true))
                .child(
                    ActionButton::Ghost
                        .build(c, i.t("common.clearFilters"), clear)
                        .key("library-clear"),
                ),
        );
    }
    let overlay =
        matches!(l.panel, Panel::Sort | Panel::Filters | Panel::Move).then(|| popup(s, &r, c));
    let content = if r.visible.is_empty() {
        empty(s, &r, c)
    } else {
        viewport(s, r.visible, *c, width)
    };
    // Rune paints siblings in tree order, including anchored popovers.
    page.child(content).children(overlay)
}

fn submit_pin(s: &mut State, _: &mut Tx) {
    let Some(m) = s.startup.state.as_ref() else {
        return;
    };
    if m.busy || m.hidden_shelves_unlocked {
        return;
    }
    let create = !m.hidden_shelf_pin_configured;
    let pin = &mut s.library.pin;
    let digits = &pin.first.text;
    if !(4..=if create { 8 } else { 12 }).contains(&digits.len())
        || !digits.bytes().all(|d| d.is_ascii_digit())
    {
        pin.error = Some(s.i18n.t(if create {
            "library.pinDigits"
        } else {
            "hidden.unlockDigits"
        }));
        return;
    }
    if create && *digits != pin.confirm.text {
        pin.error = Some(s.i18n.t("hidden.pinMismatch"));
        return;
    }
    let command = Command::UnlockHiddenShelves {
        pin: digits.clone().into(),
        category_id: s.library.hide,
        category_hidden: s.library.hide.map(|_| true),
        create,
    };
    *pin = Pin {
        submitted: true,
        ..Pin::default()
    };
    s.send(command);
}

fn dismiss(s: &mut State) {
    s.library.close();
    if s.startup
        .state
        .as_ref()
        .is_some_and(|m| m.book_import_preview.is_some())
    {
        s.send(Command::CancelBookImport);
    }
}

fn dialog(s: &State, t: &Theme, title: String, body: El, confirm: El) -> ModalDialog {
    ModalDialog::new("library-dialog", title)
        .open(true)
        .width(440.)
        .body_padded(true)
        .body_scrollable(true)
        .fit()
        .close_label(s.i18n.t("common.close"))
        .on_close(dismiss)
        .child(body)
        .footer(
            row()
                .w_full()
                .center_y()
                .gap(8.)
                .child(el().grow(1.))
                .child(
                    ActionButton::Ghost
                        .build(&t.colors, s.i18n.t("common.cancel"), dismiss)
                        .key("library-cancel"),
                )
                .child(confirm.key("library-confirm")),
        )
}

fn save_category(s: &mut State, _: &mut Tx) {
    let name = s.library.category_name.text.trim().to_owned();
    if name.is_empty() {
        return;
    }
    let cmd = match s.library.editing.take() {
        Some(id) => Command::RenameCategory { id, name },
        None => Command::CreateCategory { name },
    };
    s.library.category_name = TextEdit::new("");
    s.send(cmd);
}
fn move_category(s: &mut State, id: i64, up: bool) {
    let Some(model) = s.startup.state.as_ref() else {
        return;
    };
    let mut ids: Vec<_> = model.categories.iter().map(|c| c.id).collect();
    let Some(index) = ids.iter().position(|&value| value == id) else {
        return;
    };
    let neighbor = if up {
        index.saturating_sub(1)
    } else {
        (index + 1).min(ids.len() - 1)
    };
    ids.swap(index, neighbor);
    s.send(Command::ReorderCategories { ids });
}
/// Deleting a hidden category shows its books: on every synced device too, when signed in.
fn delete_category_message(cat: &grimoire_core::Category, m: &ReaderState) -> &'static str {
    if !cat.is_hidden {
        "library.deleteCategoryMessage"
    } else if m.cloud.as_ref().is_some_and(|c| c.email.is_some()) {
        "library.deleteHiddenCategoryMessage"
    } else {
        "library.deleteHiddenCategoryMessageLocal"
    }
}
fn categories(s: &State, m: &ReaderState, t: &Theme) -> ModalDialog {
    let (i, c, l) = (&s.i18n, &t.colors, &s.library);
    if let Some(cat) = m.categories.iter().find(|cat| Some(cat.id) == l.deleting) {
        let id = cat.id;
        return dialog(
            s,
            t,
            i.t_args("library.deleteCategoryTitle", &[("name", &cat.name)]),
            text(i.t(delete_category_message(cat, m)))
                .color(c.text_secondary)
                .wrap()
                .key("delete-category-message"),
            ActionButton::Danger
                .build(c, i.t("common.delete"), move |s: &mut State| {
                    s.library.deleting = None;
                    s.send(Command::DeleteCategory { id });
                })
                .disabled(m.busy),
        );
    }
    let mut body = col().gap(12.).child(
        row()
            .gap(8.)
            .child(
                SearchInput::field(&l.category_name, &i.t("library.newCategory"))
                    .on_edit(|s: &mut State| &mut s.library.category_name)
                    .on_submit(save_category)
                    .build(&t.kit)
                    .grow(1.)
                    .min_w(0.)
                    .key("category-name"),
            )
            .child(
                ActionButton::Primary
                    .build(
                        c,
                        i.t(if l.editing.is_some() {
                            "common.save"
                        } else {
                            "library.add"
                        }),
                        save_category,
                    )
                    .disabled(m.busy || l.category_name.text.trim().is_empty())
                    .key("category-save"),
            ),
    );
    for (idx, cat) in m.categories.iter().enumerate() {
        let (id, name, hidden, default) = (cat.id, cat.name.clone(), cat.is_hidden, cat.is_default);
        let mut line = row()
            .center_y()
            .flex_wrap()
            .gap(4.)
            .child(
                text(name.clone())
                    .font(BODY)
                    .color(c.text_primary)
                    .grow(1.)
                    .min_w(100.)
                    .truncate(),
            )
            .child(
                tool(c, i.t("library.moveUp"), &SORT_UP, false, false)
                    .disabled(m.busy || idx == 0)
                    .on_press(move |s: &mut State| move_category(s, id, true)),
            )
            .child(
                tool(c, i.t("library.moveDown"), &SORT_DOWN, false, false)
                    .disabled(m.busy || idx + 1 == m.categories.len())
                    .on_press(move |s: &mut State| move_category(s, id, false)),
            );
        line = line
            .child(
                choice(c, i.t("library.default"), default)
                    .key(format!("category-default-{id}"))
                    .disabled(hidden || m.busy)
                    .on_press(move |s: &mut State| {
                        s.send(Command::SetDefaultCategory {
                            id: (!default).then_some(id),
                        })
                    }),
            )
            .child(
                choice(c, i.t("library.hidden"), hidden)
                    .key(format!("category-hide-{id}"))
                    .disabled(m.busy)
                    .on_press(move |s: &mut State| {
                        if s.startup
                            .state
                            .as_ref()
                            .is_some_and(|m| m.hidden_shelves_unlocked)
                        {
                            s.send(Command::SetCategoryHidden {
                                id,
                                hidden: !hidden,
                            });
                        } else {
                            s.library.hide = Some(id);
                            s.library.panel = Panel::Pin;
                        }
                    }),
            )
            .child(
                ActionButton::Ghost.build(c, i.t("library.rename"), move |s: &mut State| {
                    s.library.editing = Some(id);
                    s.library.category_name = TextEdit::new(name.clone());
                }),
            )
            .child(
                ActionButton::Ghost.build(c, i.t("common.delete"), move |s: &mut State| {
                    s.library.deleting = Some(id)
                }),
            );
        body = body.child(line);
    }
    if let Some(error) = s.failure.as_ref() {
        body = body.child(text(error.clone()).role("alert").color(c.danger).wrap());
    }
    ModalDialog::new("category-editor", i.t("library.manageCategories"))
        .open(true)
        .width(680.)
        .body_scrollable(true)
        .body_padded(true)
        .fit()
        .close_label(i.t("common.close"))
        .on_close(dismiss)
        .child(body)
}

fn pin_dialog(s: &State, m: &ReaderState, t: &Theme) -> ModalDialog {
    let (i, c, pin) = (&s.i18n, &t.colors, &s.library.pin);
    let create = !m.hidden_shelf_pin_configured;
    let title = i.t(if create {
        "hidden.setPinTitle"
    } else {
        "hidden.unlock"
    });
    let mut body = col().gap(10.).child(
        PinInput::field(
            &pin.first,
            &i.t(if create {
                "hidden.pinRange"
            } else {
                "hidden.pin"
            }),
            if create { 8 } else { 12 },
        )
        .autofocus()
        .on_edit(|s: &mut State| &mut s.library.pin.first)
        .on_submit(submit_pin)
        .build(&t.kit)
        .w_full()
        .key("library-pin"),
    );
    if !create
        && pin.first.text.is_empty()
        && s.library.hide.is_none()
        && let Some(button) = super::settings::biometric_button(s, c)
    {
        body = body.child(button);
    }
    if create {
        body = body.child(
            PinInput::field(&pin.confirm, &i.t("hidden.confirmPin"), 8)
                .on_edit(|s: &mut State| &mut s.library.pin.confirm)
                .on_submit(submit_pin)
                .build(&t.kit)
                .w_full()
                .key("library-pin-confirm"),
        );
    }
    let synced = m.cloud.as_ref().is_some_and(|a| {
        a.email.is_some()
            && a.account_mismatch.is_none()
            && a.sync_status != grimoire_core::SyncStatus::Off
    });
    if create || (synced && m.hidden_shelf_pin_synced == Some(true)) {
        let key = if !synced {
            "library.pinCreateHint"
        } else if create {
            "library.pinCreateHintSynced"
        } else {
            "hidden.pinForgotSynced"
        };
        body = body.child(
            text(i.t_args(key, &[("site", "cloud.grimoireapp.org")]))
                .font(BODY)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    let error = pin.error.clone().or_else(|| {
        if pin.submitted && !m.busy {
            m.error
                .as_deref()
                .map(|message| s.action_failure(message))
                .or_else(|| s.failure.clone())
                .or_else(|| s.error.then(|| i.t("errors.actionFailed")))
        } else {
            None
        }
    });
    if let Some(error) = error {
        body = body.child(
            text(error)
                .key("library-pin-error")
                .font(BODY)
                .role("alert")
                .color(c.danger)
                .wrap(),
        );
    }
    dialog(
        s,
        t,
        title,
        body,
        ActionButton::Primary
            .build(
                c,
                i.t(if create {
                    "hidden.setPinAndUnlock"
                } else {
                    "hidden.unlockAction"
                }),
                submit_pin,
            )
            .disabled(m.busy),
    )
}

fn removal(s: &State, m: &ReaderState, t: &Theme) -> ModalDialog {
    let (i, c) = (&s.i18n, &t.colors);
    let selected = project(s, m).selected;
    let imports = selected.iter().filter(|b| b.source_id == "0").count();
    let signed_in = m.cloud.as_ref().is_some_and(|a| a.email.is_some());
    let mut lines = Vec::new();
    if imports > 0 {
        lines.push(count(i, "library.bulkRemoveImported", imports));
    }
    lines.push(i.t(if signed_in {
        "library.bulkRemoveEverywhere"
    } else {
        "library.bulkRemoveHere"
    }));
    if selected.iter().any(|b| in_locker(m, b)) {
        lines.push(i.t("library.bulkRemoveKeepsFiles"));
    }
    let title = if let [book] = selected.as_slice() {
        i.t_args("library.removeTitle", &[("title", &book.novel.title)])
    } else {
        count(i, "library.bulkRemoveTitle", selected.len())
    };
    dialog(
        s,
        t,
        title,
        text(lines.join(" "))
            .wrap()
            .font(BODY)
            .color(c.text_secondary),
        ActionButton::Danger
            .build(c, i.t("common.remove"), |s: &mut State| {
                bulk(s, Bulk::Remove)
            })
            .disabled(m.busy || selected.is_empty()),
    )
}

fn is_book(path: &Path) -> bool {
    path.extension()
        .and_then(|ext| ext.to_str())
        .is_some_and(|ext| ext.eq_ignore_ascii_case("epub") || ext.eq_ignore_ascii_case("txt"))
}

fn prepare(s: &mut State, path: &Path) {
    let Some(path) = path.to_str().filter(|_| is_book(path)) else {
        return;
    };
    if s.startup
        .state
        .as_ref()
        .is_none_or(|m| m.busy || m.book_import_preview.is_some())
    {
        return;
    }
    s.library.close();
    s.send(Command::PrepareBookImport {
        path: path.to_owned(),
    });
}

// Native file dialogs are optional in Rune. Keep the picker usable on builds without them.
fn browse(s: &mut State, path: PathBuf) {
    let label = path.to_string_lossy().into_owned();
    s.library.picker = Some(Picker {
        path: TextEdit::new(&label),
        entries: Vec::new(),
        error: false,
    });
    s.library.panel = Panel::Import;
    s.background(
        async move {
            tokio::task::spawn_blocking(move || {
                if path.is_file() && is_book(&path) {
                    return Ok(None);
                }
                let mut entries = Vec::new();
                for file in std::fs::read_dir(&path)?.flatten() {
                    if file.file_name().to_string_lossy().starts_with('.') {
                        continue;
                    }
                    let path = file.path();
                    let dir = path.is_dir();
                    if dir || is_book(&path) {
                        entries.push((path, dir));
                    }
                }
                entries.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
                if let Some(parent) = path.parent() {
                    entries.insert(0, (parent.to_owned(), true));
                }
                Ok::<_, std::io::Error>(Some(entries))
            })
            .await
        },
        move |s, result| {
            let Some(picker) = s.library.picker.as_mut().filter(|p| p.path.text == label) else {
                return;
            };
            match result {
                Ok(Ok(Some(entries))) => picker.entries = entries,
                Ok(Ok(None)) => prepare(s, Path::new(&label)),
                _ => picker.error = true,
            }
        },
    );
}

fn choose_book(s: &mut State, tx: &mut Tx) {
    if s.rpc().is_some() {
        if let Some(path) = grimoire_platform::desktop::import_book() {
            prepare(s, &path);
        }
        return;
    }
    let options =
        rune::FileDialogOptions::default().filter(s.i18n.t("library.books"), &["epub", "txt"]);
    tx.open_file(options, |s: &mut State, result, _| {
        if s.route != Route::Library {
            return;
        }
        match result {
            Ok(Some(file)) => prepare(s, &file),
            Ok(None) => (),
            Err(_) => browse(
                s,
                std::env::home_dir().unwrap_or_else(|| PathBuf::from(".")),
            ),
        }
    });
}

fn pick_path(s: &mut State, _: &mut Tx) {
    if let Some(picker) = &s.library.picker {
        browse(s, PathBuf::from(&picker.path.text));
    }
}

fn import_dialog(s: &State, picker: &Picker, t: &Theme) -> ModalDialog {
    let (i, c) = (&s.i18n, &t.colors);
    let mut body = col()
        .gap(8.)
        .child(
            text(i.t("library.dropToImport"))
                .font(BODY)
                .color(c.text_secondary),
        )
        .child(
            SearchInput::field(&picker.path, &i.t("library.import"))
                .on_edit_opt(|s: &mut State| s.library.picker.as_mut().map(|p| &mut p.path))
                .on_submit(pick_path)
                .build(&t.kit)
                .key("library-path"),
        );
    if picker.error {
        body = body.child(text(i.t("errors.actionFailed")).font(BODY).color(c.danger));
    }
    let entries = col().w_full().virtual_rows(
        picker.entries.len(),
        36.,
        |_: &State, idx| format!("library-file-{idx}").into(),
        {
            let c = *c;
            move |s: &State, idx| {
                let picker = s.library.picker.as_ref().unwrap();
                let (path, dir) = &picker.entries[idx];
                let label = if Some(path.as_path()) == Path::new(&picker.path.text).parent() {
                    s.i18n.t("common.back")
                } else {
                    path.file_name()
                        .unwrap_or_default()
                        .to_string_lossy()
                        .into_owned()
                };
                let label = if *dir { format!("{label}/") } else { label };
                let path = path.clone();
                ActionButton::Ghost
                    .build(&c, label, move |s: &mut State| browse(s, path.clone()))
                    .h(36.)
            }
        },
    );
    body = body.child(col().h(215.).scroll(ScrollSpec::default()).child(entries));
    dialog(
        s,
        t,
        i.t("chapterList.importBook"),
        body,
        ActionButton::Primary.build(c, i.t("common.done"), pick_path),
    )
}

pub(super) fn dialogs(s: &State, m: &ReaderState, t: &Theme) -> Vec<El> {
    let (i, c) = (&s.i18n, &t.colors);
    let mut layer = Vec::new();
    let modal = if let Some(b) = &m.book_import_preview {
        let mut lines = vec![b.title.clone()];
        if let Some(author) = &b.author {
            lines.push(i.t_args("library.byAuthor", &[("author", author)]));
        }
        lines.push(count(i, "common.chapterCount", b.chapter_count as usize));
        if b.in_library {
            lines.push(i.t("library.progressKept"));
        }
        dialog(
            s,
            t,
            i.t(if b.in_library {
                "library.alreadyAdded"
            } else {
                "chapterList.importBook"
            }),
            text(lines.join("\n"))
                .dir(Direction::Auto)
                .font(BODY)
                .color(c.text_primary)
                .wrap(),
            ActionButton::Primary
                .build(
                    c,
                    i.t(if b.in_library {
                        "bookLocker.openFile"
                    } else {
                        "library.addToLibrary"
                    }),
                    |s: &mut State| s.send(Command::ConfirmBookImport),
                )
                .disabled(m.busy),
        )
    } else {
        match s.library.panel {
            Panel::Categories => categories(s, m, t),
            Panel::Pin => pin_dialog(s, m, t),
            Panel::Remove => removal(s, m, t),
            Panel::Import => import_dialog(s, s.library.picker.as_ref().unwrap(), t),
            _ => return layer,
        }
    };
    modal.build(&t.kit, &mut layer);
    layer
}

// Original jacket fixtures keep screenshots independent of the network, fonts and user data.
fn jacket(index: usize) -> Pixels {
    let (sky, horizon, ridge, sun): (u32, u32, u32, u32) = [
        (0x14253b, 0x619bb1, 0x122039, 0xffedc3),
        (0x75283e, 0xffb371, 0x411d34, 0xffdc96),
        (0x283444, 0x96c1a4, 0x143834, 0xf3eebc),
        (0x25204a, 0x976cba, 0x241c44, 0xffd597),
        (0xba573f, 0xf2cb90, 0x493342, 0xffefbf),
        (0x123849, 0x5fadb0, 0x0b2139, 0xd4f3e7),
    ][index % 6];
    let mut pixels = Vec::with_capacity(240 * 320 * 4);
    let phase = index as f32 * 1.73;
    for y in 0..320 {
        for x in 0..240 {
            let u = x as f32 / 240.;
            let v = y as f32 / 320.;
            let grain = ((x * 127 + y * 79 + x * y * 13) % 13) as f32 - 6.;
            let distance =
                ((u - 0.5 - 0.18 * phase.sin()).powi(2) + ((v - 0.37) * 1.33).powi(2)).sqrt();
            let mut shade = (sky, horizon, (v * 1.7).min(1.));
            if distance < 0.17
                || (distance - 0.2).abs() < 0.002
                || (v < 0.44 && (x * 53 + y * 31 + x * y) % 941 == 0)
            {
                shade = (sun, sun, 0.);
            }
            for layer in 0..4 {
                let k = layer as f32;
                let t = u * (6.5 + k) + phase + k * 2.9;
                let line = 0.51
                    + k * 0.11
                    + 0.12 * t.sin()
                    + 0.035 * (3.4 * t).sin()
                    + 0.01 * (9. * t).cos();
                if v > line {
                    shade = (horizon, ridge, 0.42 + 0.19 * k);
                }
            }
            for shift in [16, 8, 0] {
                let a = ((shade.0 >> shift) & 255u32) as f32;
                let b = ((shade.1 >> shift) & 255u32) as f32;
                pixels.push((a + (b - a) * shade.2 + grain) as u8);
            }
            pixels.push(255);
        }
    }
    Pixels::from_rgba(240, 320, pixels)
}

fn scene(s: &mut State, ar: bool, size: usize) {
    use grimoire_core::{BookLockerFile, BookLockerState, BrowseSource, CloudAccountState, Novel};
    s.scene(if ar { "ar" } else { "en" }, false);
    let titles = if ar {
        [
            "طريق القمر",
            "جزر الغروب",
            "حديقة الأسرار",
            "ليل المدينة",
            "حكاية الصحراء",
            "بحر النجوم",
            "أصداء الربيع",
            "The Winter Gate",
            "أغنية الجبال",
            "مكتبة الرياح",
            "آخر الرحلة",
            "ضوء الفجر",
        ]
    } else {
        [
            "The Moon Atlas",
            "City of Embers",
            "Under the Pines",
            "Seven Evenings",
            "Letters from Sol",
            "Tides of Glass",
            "The Amber Coast",
            "The Winter Gate",
            "An Atlas of Birds",
            "The Hollow Vale",
            "Autumn Roads",
            "A Quiet Dawn",
        ]
    };
    let authors = if ar {
        [
            "نور علي",
            "سليم خليل",
            "هدى منصور",
            "ليلى غانم",
            "كريم حسن",
            "منى سالم",
        ]
    } else {
        [
            "Mira Chen",
            "Mae Ellis",
            "Nora Hale",
            "Iris Vale",
            "Evan Moon",
            "Dev Anand",
        ]
    };
    let names = if ar {
        ["الآن", "المفضلة", "لاحقاً"]
    } else {
        ["Reading", "Favorites", "Later"]
    };
    let mut locker = BookLockerState::default();
    for n in 0..titles.len() {
        s.library.samples.insert(format!("jacket-{n}"), jacket(n));
    }
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.has_hidden_shelves = true;
    m.hidden_shelf_pin_configured = true;
    m.categories = names
        .into_iter()
        .enumerate()
        .map(|(n, name)| Category {
            id: n as i64 + 1,
            name: name.into(),
            ..Default::default()
        })
        .collect();
    m.sources = ["Northwind", "Paper Moon", "Archive"]
        .into_iter()
        .enumerate()
        .map(|(n, name)| BrowseSource {
            source_id: (n + 1).to_string(),
            name: name.into(),
            epub: Some(n == 2),
            ..Default::default()
        })
        .collect();
    m.library = (0..size)
        .map(|idx| {
            let n = idx % titles.len();
            let total = 24 + (idx * 17 % 96) as i64;
            let unread = (idx * 7 % 21 + 3) as i64;
            let book = SavedBook {
                source_id: (if n == 11 {
                    0
                } else if n == 10 {
                    3
                } else {
                    n % 2 + 1
                })
                .to_string(),
                novel_url: format!("volume-{idx}"),
                novel: Novel {
                    title: if size > 100 {
                        format!("{} · {}", titles[n], idx + 1)
                    } else {
                        titles[n].into()
                    },
                    author: Some(authors[n % authors.len()].into()),
                    thumbnail_url: Some(format!("jacket-{n}")),
                    status: if n.is_multiple_of(3) {
                        "COMPLETED"
                    } else {
                        "ONGOING"
                    }
                    .into(),
                    ..Default::default()
                },
                started: true,
                favorite: true,
                category_id: [Some(1), Some(2), Some(3), None][n % 4],
                last_read_at: (size - idx) as i64,
                added_at: idx as i64,
                total_chapters: total,
                read_count: total - unread,
                unread_count: unread,
                downloaded_count: if n.is_multiple_of(3) { 12 } else { 0 },
                user_rating: Some((n % 10 + 1) as i64),
                ..Default::default()
            };
            if n % 4 == 1 {
                locker.files.insert(
                    identity(&book),
                    BookLockerFile {
                        in_cloud: true,
                        ..Default::default()
                    },
                );
            }
            book
        })
        .collect();
    m.cloud = Some(CloudAccountState {
        email: Some("reader@example.invalid".into()),
        book_locker: Some(locker),
        ..Default::default()
    });
}

#[cfg(test)]
pub(super) fn editor_scene(s: &mut State, ar: bool) {
    scene(s, ar, 30);
    s.library.panel = Panel::Categories;
}
pub(crate) fn grid_scene(s: &mut State) {
    scene(s, false, 24);
    s.library.filters.insert(Filter::Unread);
    s.library.sources.extend(["1".into(), "2".into()]);
}
pub(crate) fn list_scene(s: &mut State) {
    scene(s, false, 24);
    s.library.list = true;
    s.library.selecting = true;
    let books = &s.startup.state.as_ref().unwrap().library;
    s.library
        .selected
        .extend([0, 2, 3].map(|n| BookRef::from(&books[n])));
}
pub(crate) fn scroll_scene(s: &mut State) {
    scene(s, false, 1500);
    s.library.list = true;
    s.library.start_at_middle = true;
}
pub(crate) fn arabic_scene(s: &mut State) {
    scene(s, true, 24);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::desktop;
    use rune::{CpuFirst, Env};
    use serde_json::{Value, json};
    use std::fs;

    #[test]
    fn import_and_pin_contracts() {
        assert!(is_book(Path::new("Title.EpuB")));
        assert!(is_book(Path::new("Novel.TXT")));
        assert!(!is_book(Path::new("Novel.txt.zip")));
        assert_eq!(
            inline_jacket("data:image/png;base64,iVBORw==").unwrap(),
            b"\x89PNG"
        );
        assert!(inline_jacket("data:text/html;base64,iVBORw==").is_none());
        let command = Command::UnlockHiddenShelves {
            pin: "01234567".to_string().into(),
            category_id: None,
            category_hidden: None,
            create: true,
        };
        assert!(!format!("{command:?}").contains("01234567"));
        assert_eq!(
            serde_json::to_value(command).unwrap(),
            json!({"method":"unlockHiddenShelves","params":{"pin":"01234567","create":true}})
        );
    }

    #[test]
    fn captures() {
        let dir = std::env::temp_dir().join("rune-library-shots");
        fs::create_dir_all(&dir).unwrap();
        for (scene, name, w, h, dark) in [
            (
                "library-grid",
                "library-grid-en-light-1280",
                1280u32,
                800u32,
                false,
            ),
            ("library-list", "library-list-en-dark-1280", 1280, 800, true),
            (
                "library-1500-scroll",
                "library-1500-scroll-dark-1280",
                1280,
                800,
                true,
            ),
            ("library-ar", "library-ar-rtl-dark-960", 960, 720, true),
        ] {
            let png = dir.join(format!("{name}.png"));
            let tree = dir.join(format!("{name}.json"));
            for path in [&png, &tree] {
                if path.exists() {
                    fs::remove_file(path).unwrap();
                }
            }
            desktop()
                .cpu_first(CpuFirst::Only)
                .args(
                    [
                        "--scene",
                        scene,
                        "--theme",
                        if dark { "dark" } else { "light" },
                        "--size",
                        &format!("{w}x{h}"),
                        "--scale",
                        "1",
                        "--settle",
                        "--snap",
                        png.to_str().unwrap(),
                        "--tree",
                        tree.to_str().unwrap(),
                    ]
                    .map(str::to_owned),
                )
                .try_run()
                .unwrap();
            let data = fs::read(png).unwrap();
            assert_eq!(&data[..8], b"\x89PNG\r\n\x1a\n");
            assert_eq!(&data[16..20], &w.to_be_bytes());
            assert_eq!(&data[20..24], &h.to_be_bytes());
            let tree: Value = serde_json::from_slice(&fs::read(tree).unwrap()).unwrap();
            assert_eq!(tree["dark_system"], dark);
            let nodes = tree["elements"].as_array().unwrap();
            let books: Vec<_> = nodes
                .iter()
                .filter_map(|n| {
                    n["path"]
                        .as_str()?
                        .rsplit('/')
                        .next()?
                        .strip_prefix("library-book-")
                })
                .collect();
            eprintln!(
                "{name} · {} nodes, {} mounted books {books:?}",
                nodes.len(),
                books.len()
            );
            assert!(!books.is_empty());
            let rect = |key: &str| {
                let n = nodes
                    .iter()
                    .find(|n| n["path"].as_str().unwrap().ends_with(&format!("/{key}")))
                    .unwrap_or_else(|| panic!("{name} missing {key}"));
                let [x, y, width, height] = std::array::from_fn(|j| n["rect"][j].as_f64().unwrap());
                assert!(
                    x >= 0.
                        && y >= 0.
                        && width > 0.
                        && height > 0.
                        && x + width <= w as f64 + 0.01
                        && y + height <= h as f64 + 0.01,
                    "{name} {key} {:?}",
                    n["rect"]
                );
                x
            };
            let ar = scene == "library-ar";
            assert_eq!(rect("sidebar") > rect("content"), ar);
            rect("library-tabs");
            rect("library-lock");
            rect(SCROLL);
            if scene == "library-list" {
                for key in [
                    "library-selection",
                    "library-move",
                    "library-download",
                    "library-remove",
                ] {
                    rect(key);
                }
            } else {
                for key in [
                    "library-search",
                    "library-sort",
                    "library-filters",
                    "library-select",
                    "library-import",
                ] {
                    rect(key);
                }
            }
            if scene == "library-grid" {
                rect("library-chips");
            }
            if scene == "library-1500-scroll" {
                assert!(books.len() <= 20 && nodes.len() < 500);
                assert!(books.contains(&"1:volume-750"));
                assert!(!books.contains(&"1:volume-0"));
            } else if scene != "library-list" {
                assert_eq!(
                    rect("library-book-1:volume-0") > rect("library-book-2:volume-1"),
                    ar
                );
            }
            assert_eq!(tree["warnings"], json!([]), "{name}");
        }
    }

    #[test]
    fn deleting_a_hidden_category_says_its_books_become_visible() {
        let message = |hidden: bool, signed_in: bool| {
            let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
            rt.update(|s, _| {
                editor_scene(s, false);
                let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
                m.categories[0].is_hidden = hidden;
                if !signed_in {
                    m.cloud = None;
                }
                s.library.deleting = Some(m.categories[0].id);
            });
            rt.frame(0.);
            rt.elements()
                .into_iter()
                .find(|e| e.key.as_deref() == Some("delete-category-message"))
                .and_then(|e| e.text)
                .expect("the dialog says what deleting does")
        };
        let i = I18n::new("en");
        assert_eq!(message(false, true), i.t("library.deleteCategoryMessage"));
        assert_eq!(
            message(true, true),
            i.t("library.deleteHiddenCategoryMessage")
        );
        assert_eq!(
            message(true, false),
            i.t("library.deleteHiddenCategoryMessageLocal")
        );
        assert!(message(true, true).contains("synced devices"));
        assert!(!message(true, false).contains("synced"));
    }

    #[test]
    fn manage_categories_shows_hidden_as_a_checkbox_like_default() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            editor_scene(s, false);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.categories[0].is_hidden = true;
            m.hidden_shelves_unlocked = true;
        });
        rt.frame(0.);
        let id = rt.state.startup.state.as_ref().unwrap().categories[0].id;
        let elements = rt.elements();
        let find = |key: String| {
            elements
                .iter()
                .find(|e| e.key.as_deref() == Some(key.as_str()))
                .unwrap_or_else(|| panic!("{key}"))
        };
        for key in [
            format!("category-hide-{id}"),
            format!("category-default-{id}"),
        ] {
            let control = find(key.clone());
            assert_eq!(control.role, "checkbox", "{key}");
        }
        let hide = find(format!("category-hide-{id}"));
        let default = find(format!("category-default-{id}"));
        assert_eq!(hide.accessible_name.as_deref(), Some("Hidden"));
        assert!(!hide.disabled);
        // A hidden category cannot be the default one.
        assert!(default.disabled);
        // The two read as one row of the same kind of control.
        assert_eq!(hide.rect[3], default.rect[3]);
        assert_eq!(hide.rect[1], default.rect[1]);
    }

    #[test]
    fn category_lock_is_independent_of_locker_and_readable_chapters() {
        let mut s = State::default();
        scene(&mut s, false, 6);
        let mut m = (**s.startup.state.as_ref().unwrap()).clone();
        m.categories[0].is_hidden = true;
        m.locked_novels = Some(vec![identity(&m.library[1])]);
        m.library[2].category_id = Some(999);
        s.library.selecting = true;
        s.library.selected = m.library.iter().map(BookRef::from).collect();
        s.library.tab = Tab::Category(1);
        s.library.receive(&m, Route::Library);
        assert_eq!(s.library.tab, Tab::All);
        let r = project(&s, &m);
        assert_eq!(r.visible, [3, 5]);
        assert_eq!(r.selected.len(), 2);
        assert_eq!(r.categories.len(), 2);
        assert!(in_locker(&m, &m.library[5]));
        m.hidden_shelves_unlocked = true;
        m.locked_novels = None;
        assert_eq!(project(&s, &m).visible, [1, 3, 5]);
        s.library.tab = Tab::Category(1);
        assert_eq!(project(&s, &m).visible, [0, 4]);
        s.library.tab = Tab::Uncategorized;
        assert_eq!(project(&s, &m).visible, [3]);
    }

    #[test]
    fn search_sources_sort_and_bulk_wire_format() {
        let mut s = State::default();
        scene(&mut s, false, 12);
        let m = s.startup.state.clone().unwrap();
        s.search = TextEdit::new("  miRA  ");
        assert_eq!(project(&s, &m).visible, [0, 6]);
        s.search = TextEdit::new("");
        s.library.sources.extend(["1".into(), "2".into()]);
        s.library.filters.insert(Filter::Downloaded);
        s.library.sort = Sort::Added;
        assert_eq!(project(&s, &m).visible, [9, 6, 3, 0]);
        s.library.ascending = true;
        assert_eq!(project(&s, &m).visible, [0, 3, 6, 9]);
        s.library.selecting = true;
        s.library.selected = m.library.iter().map(BookRef::from).collect();
        let mut m = (*m).clone();
        m.library[9].source_original = Some(true);
        m.library[0].source_id = "-9223372036854775808".into();
        s.library.selected.insert(BookRef::from(&m.library[0]));
        let selected = project(&s, &m).selected;
        assert_eq!(selected.len(), 12);
        let command = |a| serde_json::to_value(bulk_command(&m, &selected, a).unwrap()).unwrap();
        let download = command(Bulk::Download);
        assert_eq!(download["method"], "bulkDownloadBooks");
        assert_eq!(download["params"]["books"].as_array().unwrap().len(), 9);
        assert_eq!(
            download["params"]["books"][0],
            json!({"sourceId":"-9223372036854775808","novelUrl":"volume-0"})
        );
        assert_eq!(
            command(Bulk::Move(None))["params"]["categoryId"],
            Value::Null
        );
        assert_eq!(command(Bulk::Read(false))["params"]["read"], false);
        assert_eq!(command(Bulk::Remove)["method"], "removeFromLibrary");
        let Command::RemoveFromLibrary { books } =
            bulk_command(&m, &selected, Bulk::Remove).unwrap()
        else {
            panic!()
        };
        let read = serde_json::to_value(resume(&books[0])).unwrap();
        assert_eq!(read["method"], "resumeSaved");
        assert_eq!(read["params"], command(Bulk::Remove)["params"]["books"][0]);
        let undo = serde_json::to_value(Command::RestoreToLibrary { books }).unwrap();
        assert_eq!(
            undo["params"]["books"],
            command(Bulk::Remove)["params"]["books"]
        );
        m.offline = true;
        assert!(bulk_command(&m, &project(&s, &m).selected, Bulk::Download).is_none());
    }

    #[test]
    fn sort_status_and_empty_category() {
        let mut s = State::default();
        scene(&mut s, false, 4);
        let mut m = (**s.startup.state.as_ref().unwrap()).clone();
        m.library[0].novel.title = "apricot".into();
        m.library[1].novel.title = "Bananas".into();
        m.library[1].started = false;
        s.library.sort = Sort::Title;
        s.library.ascending = true;
        assert_eq!(project(&s, &m).visible, [0, 1, 3, 2]);
        s.library.filters.insert(Filter::Started);
        assert_eq!(project(&s, &m).visible, [0, 3, 2]);
        s.library.filters.insert(Filter::Completed);
        assert_eq!(project(&s, &m).visible, [0, 3]);
        s.library.clear_filters();
        s.library.filters.insert(Filter::Locker);
        assert_eq!(project(&s, &m).visible, [1]);
        s.library.clear_filters();
        s.library.tab = Tab::Category(3);
        m.library[2].category_id = None;
        let r = project(&s, &m);
        assert!(r.visible.is_empty());
        assert!(!r.sources.is_empty());
        assert!(!r.counts.contains_key(&s.library.tab));
    }

    #[test]
    fn grid_keeps_only_nearby_rows_when_scrolled() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| scene(s, false, 1500));
        rt.frame(0.);
        rt.frame(0.);
        assert!(rt.find("library-book-1:volume-0").is_some());
        rt.update(|_, tx| tx.scroll_to_instant(SCROLL, 0., 32_875.));
        rt.frame(0.);
        let elements = rt.elements();
        let mounted = elements
            .iter()
            .filter(|node| {
                node.key
                    .as_deref()
                    .is_some_and(|key| key.starts_with("library-book-"))
            })
            .count();
        eprintln!(
            "Scrolled grid · {} nodes, {mounted} mounted books",
            elements.len()
        );
        assert!((6..=48).contains(&mounted));
        assert!(elements.len() < 800);
        assert!(rt.find("library-book-1:volume-0").is_none());
        assert!(rt.find("library-book-1:volume-750").is_some());
    }

    #[test]
    fn library_pin_feedback_localizes_failures_without_exposing_diagnostics() {
        let mut rt = desktop().headless_runtime((960., 720.), Env::new(true, 1.));
        rt.update(|s, _| scene(s, true, 12));
        rt.frame(0.);
        rt.click("library-lock");
        rt.update(|s, _| s.library.pin.first = TextEdit::new("1234").secure());
        rt.click("library-confirm");
        for (error, expected) in [
            ("Incorrect hidden categories PIN", "hidden.incorrectPin"),
            (
                "The hidden categories PIN changed on another device. Enter the new PIN",
                "hidden.pinChangedElsewhere",
            ),
            ("InternalException", "errors.actionFailed"),
        ] {
            rt.update(|s, _| {
                let mut next = s.startup.clone();
                Arc::make_mut(next.state.as_mut().unwrap()).error = Some(error.into());
                s.receive(next);
            });
            rt.frame(0.);
            assert!(
                rt.elements()
                    .iter()
                    .any(|e| e.text.as_ref() == Some(&rt.state.i18n.t(expected)))
            );
            assert!(
                !rt.elements()
                    .iter()
                    .any(|e| e.text.as_deref() == Some(error))
            );
        }
    }

    #[test]
    fn pin_unlock_uses_authoritative_state_and_relock_removes_hidden_controls() {
        let mut rt = desktop().headless_runtime((960., 720.), Env::new(true, 1.));
        rt.update(|s, _| {
            scene(s, false, 12);
            Arc::make_mut(s.startup.state.as_mut().unwrap()).categories[0].is_hidden = true;
        });
        rt.frame(0.);
        assert!(rt.find("library-book-1:volume-0").is_none());
        rt.click("library-lock");
        rt.update(|s, _| s.library.pin.first = TextEdit::new("0123456789").secure());
        rt.click("library-confirm");
        assert!(rt.state.library.pin.submitted);
        assert!(rt.state.library.pin.first.text.is_empty());
        assert!(rt.find("library-book-1:volume-0").is_none());
        rt.update(|s, _| {
            let mut next = s.startup.clone();
            Arc::make_mut(next.state.as_mut().unwrap()).hidden_shelves_unlocked = true;
            s.receive(next);
        });
        rt.frame(0.);
        assert!(rt.state.library.panel == Panel::Closed);
        rt.click("library-tab-Category(1)");
        rt.click("library-select");
        rt.click("library-book-1:volume-0");
        assert_eq!(rt.state.library.selected.len(), 1);
        rt.update(|s, _| {
            let mut next = s.startup.clone();
            Arc::make_mut(next.state.as_mut().unwrap()).hidden_shelves_unlocked = false;
            s.receive(next);
        });
        rt.frame(0.);
        assert_eq!(rt.state.library.tab, Tab::All);
        assert!(rt.state.library.selected.is_empty());
        assert!(rt.find("library-book-1:volume-0").is_none());
        assert!(rt.find("library-tab-Category(1)").is_none());
    }

    #[test]
    fn toggle_filter_select_and_confirm() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(true, 1.));
        rt.update(|s, _| grid_scene(s));
        rt.frame(0.);
        rt.click("library-clear");
        rt.click("library-filters");
        rt.click("library-source-1");
        rt.click("library-source-2");
        assert_eq!(rt.state.library.sources.len(), 2);
        rt.click("library-reset-filters");
        rt.click("library-filter-Downloaded");
        rt.click("library-popup-close");
        assert!(rt.state.library.filters.contains(&Filter::Downloaded));
        rt.click("library-list");
        assert!(rt.state.library.list);
        rt.click("library-select");
        rt.click("library-select-visible");
        assert_eq!(rt.state.library.selected.len(), 8);
        rt.click("library-remove");
        assert!(rt.state.library.panel == Panel::Remove);
        rt.click("library-cancel");
        assert_eq!(rt.state.library.selected.len(), 8);
        rt.click("library-remove");
        rt.click("library-confirm");
        assert!(!rt.state.library.selecting);
        rt.click("library-lock");
        rt.click("library-confirm");
        assert!(rt.state.library.pin.error.is_some());
        rt.click("library-cancel");
        assert!(rt.state.library.pin.first.text.is_empty());
    }
}
