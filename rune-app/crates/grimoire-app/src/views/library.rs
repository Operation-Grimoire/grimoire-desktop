//! Library controls operate on the sidecar projection. Only mounted rows request images.
use crate::State;
use grimoire_core::{
    BookLockerFileTransfer, BookRef, Category, Command, ReaderState, Route, SavedBook,
};
use grimoire_i18n::I18n;
use grimoire_theme::{
    BODY, Colors, META, TITLE, Theme,
    components::{
        ActionButton, Badge, BadgeTone, BookCard, BookCover, CoverOverlayBadge, CoverThumb,
        EmptyState, FilterChip, FiltersButton, IconButton, IconButtonKind, ListRow, ModalDialog,
        PageHeader, PinInput, ProgressBar, SearchInput, SelectionBar, ShellAction, StatusBanner,
        ToastTone,
    },
    icons, radius, space,
};
use rune::{
    Color, Direction, El, Icon, ImageCache, Pixels, ScrollSpec, SurfaceFit, TextEdit, Tx, col, el,
    icon, row, text,
};
use rune_headless::Button as HeadlessButton;
use rune_kit::{Menu, MenuItem, Placement, Popover};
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
    Overflow,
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
    selection_menu: bool,
    selected: HashSet<BookRef>,
    panel: Panel,
    pin: Pin,
    category_name: TextEdit,
    editing: Option<i64>,
    editing_name: TextEdit,
    category_menu: Option<i64>,
    deleting: Option<i64>,
    hide: Option<(i64, bool)>,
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
        self.selection_menu = false;
        self.pin = Pin::default();
        self.category_name = TextEdit::new("");
        self.editing = None;
        self.editing_name = TextEdit::new("");
        self.category_menu = None;
        self.deleting = None;
        self.hide = None;
        self.picker = None;
    }

    fn finish_selection(&mut self) {
        self.selecting = false;
        self.selection_menu = false;
        self.selected.clear();
        self.close();
    }

    pub(crate) fn reset_session(&mut self) {
        self.finish_selection();
        self.tab = Tab::All;
        self.sources.clear();
    }

    pub(crate) fn receive(&mut self, m: &ReaderState, route: Route) {
        if route != Route::Library {
            if self.selecting || self.panel != Panel::Closed {
                self.finish_selection();
            }
            return;
        }
        if m.hidden_shelves_unlocked {
            if self.panel == Panel::Pin {
                self.close();
            } else if self.hide.is_some() {
                self.hide = None;
                self.pin = Pin::default();
            }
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

fn locker_file<'a>(m: &'a ReaderState, b: &SavedBook) -> Option<&'a grimoire_core::BookLockerFile> {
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
}

fn in_locker(m: &ReaderState, b: &SavedBook) -> bool {
    locker_file(m, b).is_some_and(|file| file.in_cloud)
}

/// A book whose only copy is in the Book Locker: `Some(downloading)` while it is being fetched.
fn cloud_only(m: &ReaderState, b: &SavedBook) -> Option<bool> {
    let file = locker_file(m, b).filter(|file| file.in_cloud && !file.local)?;
    Some(file.transfer == Some(BookLockerFileTransfer::Downloading))
}

fn total(b: &SavedBook) -> i64 {
    (b.total_chapters - b.locked_count).max(0)
}

fn downloadable(m: &ReaderState, b: &SavedBook) -> bool {
    if b.downloaded_count == 0 && b.source_original != Some(true) && cloud_only(m, b).is_some() {
        return true;
    }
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

fn popup_row<M>(
    c: &Colors,
    key: &str,
    label: String,
    glyph: Option<&'static Icon>,
    selected: bool,
    disabled: bool,
    action: impl rune::IntoPressHandler<M>,
) -> El {
    let mut face = row()
        .w_full()
        .h(32.)
        .px(8.)
        .gap(8.)
        .center_y()
        .radius(radius::CONTROL)
        .fill(if selected {
            c.row_active
        } else {
            Color::TRANSPARENT
        })
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.focus_ring);
    if let Some(glyph) = glyph {
        face = face.child(
            icon(glyph, 16.)
                .mirror_in_rtl()
                .color(if selected { c.accent } else { c.text_secondary })
                .a11y_hidden(),
        );
    }
    face = face.child(
        text(label.clone())
            .font(BODY)
            .color(c.text_primary)
            .grow(1.)
            .min_w(0.)
            .truncate(),
    );
    if selected && glyph.is_none() {
        face = face.child(icon(&icons::CHECK, 14.).color(c.accent).a11y_hidden());
    }
    if disabled {
        face = face.opacity(0.5);
    }
    HeadlessButton::new(face)
        .label(label)
        .pressed(selected)
        .disabled(disabled)
        .on_press(action)
        .build()
        .key(key.to_owned())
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

fn active_filters(s: &State, r: &Results) -> usize {
    s.library.filters.len()
        + r.sources
            .iter()
            .filter(|(id, _)| s.library.sources.contains(*id))
            .count()
}

fn view_toggle(s: &State, i: &I18n, c: &Colors) -> El {
    let item = |list: bool, key: &'static str, label: String, glyph: &'static Icon| {
        let active = s.library.list == list;
        let face = el()
            .size(30., 28.)
            .center()
            .radius(radius::CONTROL)
            .fill(if active {
                c.bg_elevated
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(if active { c.bg_elevated } else { c.row_hover })
            .focus_ring(2., -2., c.focus_ring)
            .child(
                icon(glyph, 16.)
                    .color(if active { c.accent } else { c.text_secondary })
                    .a11y_hidden(),
            );
        let mut button = HeadlessButton::new(face)
            .label(label)
            .pressed(active)
            .on_press(move |s: &mut State, tx: &mut Tx| {
                s.library.list = list;
                top(s, tx);
            })
            .build();
        if active {
            button = button.box_shadow(rune::Shadow {
                y: 1.,
                blur: 2.,
                spread: 0.,
                color: Color::BLACK.alpha(0.18),
                ..Default::default()
            });
        }
        button.key(key)
    };
    row()
        .h(32.)
        .padding(2.)
        .gap(2.)
        .center_y()
        .radius(radius::SURFACE)
        .fill(c.bg_surface)
        .child(item(
            false,
            "library-grid",
            i.t("library.switchToGrid"),
            &icons::GRID,
        ))
        .child(item(
            true,
            "library-list",
            i.t("library.switchToList"),
            &icons::LIST,
        ))
}

fn header(s: &State, m: &ReaderState, r: &Results, t: &Theme, width: f32) -> El {
    let (l, i, c) = (&s.library, &s.i18n, &t.colors);
    let populated = !r.sources.is_empty();
    let wide = width >= 900.;
    let mut actions = row().gap(6.).center_y();
    if populated {
        let sort_key = SORTS.iter().find(|(v, _)| *v == l.sort).unwrap().1;
        let sort_label = i.t(sort_key);
        let sort_hint = format!("{}: {}", i.t("library.sortBy"), sort_label);
        let sort_glyph = if l.ascending {
            &icons::SORT_UP
        } else {
            &icons::SORT_DOWN
        };
        let sort = if wide {
            ActionButton::Control
                .md()
                .leading_icon(sort_glyph)
                .trailing_icon(&icons::CHEVRON_DOWN)
                .key("library-sort")
                .build(c, sort_label, |s: &mut State| s.library.panel = Panel::Sort)
                .label(sort_hint)
                .max_w(170.)
        } else {
            IconButton::new(sort_glyph, i.t("library.sortBy"))
                .variant(IconButtonKind::Control)
                .tooltip(sort_hint)
                .key("library-sort")
                .build(c, |s: &mut State| s.library.panel = Panel::Sort)
        };
        actions = actions.child(sort);
        let mut filters = FiltersButton::new(i.t("library.filters"))
            .count(active_filters(s, r))
            .key("library-filters");
        if !wide {
            filters = filters.hide_label();
        }
        actions = actions.child(filters.build(c, |s: &mut State| s.library.panel = Panel::Filters));
        if wide {
            actions = actions.child(view_toggle(s, i, c));
            actions = actions.child(
                IconButton::new(&icons::SELECT, i.t("library.selectMultiple"))
                    .variant(IconButtonKind::Control)
                    .key("library-select")
                    .build(c, |s: &mut State| s.library.selecting = true),
            );
            actions = actions.child(
                ActionButton::Secondary
                    .md()
                    .leading_icon(&icons::PLUS)
                    .key("library-import")
                    .build(c, i.t("chapterList.importBook"), choose_book)
                    .disabled(m.busy)
                    .max_w(160.),
            );
        }
    }
    let search = SearchInput::field(&s.search, &i.t("library.searchPlaceholder"))
        .width(Some(220.))
        .on_edit(|s: &mut State| &mut s.search)
        .on_change(top)
        .build(&t.kit)
        .key("library-search");
    let mut page = PageHeader::new(i.t("library.title"))
        .key("library-toolbar")
        .search(search);
    if populated {
        page = page.actions(actions);
    }
    if populated || m.has_hidden_shelves || m.hidden_shelves_unlocked {
        page = page.overflow(
            IconButton::new(&icons::MORE_HORIZONTAL, i.t("library.moreActions"))
                .variant(if wide {
                    IconButtonKind::Ghost
                } else {
                    IconButtonKind::Control
                })
                .key("library-overflow")
                .build(c, |s: &mut State| {
                    s.library.panel = if s.library.panel == Panel::Overflow {
                        Panel::Closed
                    } else {
                        Panel::Overflow
                    };
                }),
        );
    }
    page.build(c)
}

fn tabs(s: &State, m: &ReaderState, results: &Results, c: &Colors, width: f32) -> Option<El> {
    if results.sources.is_empty() {
        return None;
    }
    let i = &s.i18n;
    let tab = |value: Tab, name: String, hidden: bool| {
        let active = value == s.library.tab;
        let n = results.counts.get(&value).copied().unwrap_or(0);
        let fg = if active {
            c.text_primary
        } else {
            c.text_secondary
        };
        let mut face = row()
            .h(32.)
            .px(10.)
            .gap(6.)
            .center_y()
            .radius(radius::CONTROL)
            .fill(if active {
                c.row_active
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(if active { c.row_active } else { c.row_hover })
            .focus_ring(2., 1., c.focus_ring);
        if hidden {
            face = face.child(icon(&icons::EYE_OFF, 14.).color(c.text_muted).a11y_hidden());
        }
        face = face
            .child(text(name.clone()).font(META).color(fg).truncate().shrink())
            .child(text(n.to_string()).font(META).color(c.text_muted));
        let label = format!("{name} ({n})");
        HeadlessButton::new(face)
            .label(label)
            .pressed(active)
            .on_press(move |s: &mut State, tx: &mut Tx| {
                s.library.tab = value;
                top(s, tx);
            })
            .build()
            .key(format!("library-tab-{value:?}"))
    };
    let strip = row()
        .key("library-tabs")
        .scroll_x()
        .grow(1.)
        .min_w(0.)
        .h(40.)
        .center_y()
        .gap(2.)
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
        .pt(8.)
        .gap(8.)
        .child(strip)
        .child(
            ActionButton::Ghost
                .md()
                .key("manage-categories")
                .build(c, i.t("library.manageCategories"), |s: &mut State| {
                    s.library.panel = Panel::Categories
                })
                .max_w(190.),
        );
    if m.has_hidden_shelves || m.hidden_shelves_unlocked {
        let open = m.hidden_shelves_unlocked;
        let label = i.t(if open { "hidden.lock" } else { "hidden.unlock" });
        let glyph = if open { &icons::UNLOCK } else { &icons::LOCK };
        let toggle = move |s: &mut State| {
            if open {
                s.library.finish_selection();
                s.library.tab = Tab::All;
                s.send(Command::LockHiddenShelves);
            } else {
                s.library.panel = Panel::Pin;
            }
        };
        let lock = if width >= 820. {
            ActionButton::Control
                .md()
                .selected(open)
                .leading_icon(glyph)
                .key("library-lock")
                .build(c, label.clone(), toggle)
                .disabled(m.busy)
                .max_w(230.)
        } else {
            IconButton::new(glyph, label.clone())
                .variant(if open {
                    IconButtonKind::Control
                } else {
                    IconButtonKind::Ghost
                })
                .tooltip(label)
                .key("library-lock")
                .disabled(m.busy)
                .build(c, toggle)
        };
        bar = bar.child(lock);
    }
    Some(bar)
}

fn clear(s: &mut State, tx: &mut Tx) {
    s.library.clear_filters();
    top(s, tx);
}

fn popup_header(i: &I18n, c: &Colors, title: String) -> El {
    row()
        .w_full()
        .center_y()
        .gap(8.)
        .child(
            text(title)
                .font(TITLE)
                .color(c.text_primary)
                .grow(1.)
                .min_w(0.)
                .truncate(),
        )
        .child(
            IconButton::new(&icons::CLOSE, i.t("common.close"))
                .variant(IconButtonKind::Ghost)
                .size(grimoire_theme::components::ActionSize::Sm)
                .key("library-popup-close")
                .build(c, |s: &mut State| s.library.close()),
        )
}

fn filter_chip_label(i: &I18n, filter: Filter) -> String {
    if filter == Filter::Started && i.locale() == "en" {
        // The existing translated catalogs call this reading state "Reading".
        "Started".into()
    } else {
        i.t(FILTERS.iter().find(|(f, _)| *f == filter).unwrap().1)
    }
}

fn filters_popup(s: &State, r: &Results, c: &Colors) -> El {
    let (l, i) = (&s.library, &s.i18n);
    let mut filter_chips = row().w_full().flex_wrap().gap(6.);
    for (filter, _) in FILTERS {
        filter_chips = filter_chips.child(
            FilterChip::new(filter_chip_label(i, filter))
                .active(l.filters.contains(&filter))
                .key(format!("library-filter-{filter:?}"))
                .build(c, move |s: &mut State, tx: &mut Tx| {
                    toggle(&mut s.library.filters, filter);
                    top(s, tx);
                }),
        );
    }
    let mut source_chips = row().w_full().flex_wrap().gap(6.);
    for &(id, ref name) in &r.sources {
        let id = id.to_owned();
        source_chips = source_chips.child(
            FilterChip::new(name.clone())
                .active(l.sources.contains(&id))
                .key(format!("library-source-{id}"))
                .build(c, move |s: &mut State, tx: &mut Tx| {
                    toggle(&mut s.library.sources, id.clone());
                    top(s, tx);
                }),
        );
    }
    let active = active_filters(s, r);
    col()
        .key("library-popup")
        .w_full()
        .gap(12.)
        .child(popup_header(i, c, i.t("library.filters")))
        .child(filter_chips)
        .child(
            text(i.t("library.source"))
                .font(TITLE)
                .color(c.text_primary),
        )
        .child(source_chips)
        .child(
            row().w_full().justify_end().child(
                ActionButton::Secondary
                    .sm()
                    .key("library-reset-filters")
                    .build(c, i.t("common.clearFilters"), clear)
                    .disabled(active == 0),
            ),
        )
}

fn sort_popup(s: &State, c: &Colors) -> El {
    let (l, i) = (&s.library, &s.i18n);
    let mut options = col()
        .w_full()
        .gap(2.)
        .child(popup_header(i, c, i.t("library.sortBy")));
    for (sort, key) in SORTS {
        options = options.child(popup_row(
            c,
            &format!("library-sort-{sort:?}"),
            i.t(key),
            None,
            l.sort == sort,
            false,
            move |s: &mut State, tx: &mut Tx| {
                s.library.sort = sort;
                s.library.panel = Panel::Closed;
                top(s, tx);
            },
        ));
    }
    options = options.child(el().h(1.).w_full().fill(c.border_hairline));
    for (asc, key, glyph) in [
        (true, "library.ascending", &icons::SORT_UP),
        (false, "library.descending", &icons::SORT_DOWN),
    ] {
        options = options.child(popup_row(
            c,
            key,
            i.t(key),
            Some(glyph),
            l.ascending == asc,
            false,
            move |s: &mut State, tx: &mut Tx| {
                s.library.ascending = asc;
                s.library.panel = Panel::Closed;
                top(s, tx);
            },
        ));
    }
    options
}

fn move_popup(s: &State, r: &Results, c: &Colors) -> El {
    let i = &s.i18n;
    let targets = std::iter::once((None, i.t("library.uncategorized"))).chain(
        r.categories
            .iter()
            .map(|cat| (Some(cat.id), cat.name.clone())),
    );
    let mut options = col()
        .w_full()
        .gap(2.)
        .child(popup_header(i, c, i.t("library.category")));
    for (id, label) in targets {
        options = options.child(popup_row(
            c,
            &format!("library-move-{id:?}"),
            label,
            None,
            false,
            false,
            move |s: &mut State| bulk(s, Bulk::Move(id)),
        ));
    }
    options
}

fn overflow_popup(s: &State, m: &ReaderState, r: &Results, c: &Colors, width: f32) -> El {
    let (l, i) = (&s.library, &s.i18n);
    let populated = !r.sources.is_empty();
    let mut items = col()
        .key("library-overflow-menu")
        .w_full()
        .gap(2.)
        .child(popup_header(i, c, i.t("library.moreActions")));
    items = items.child(popup_row(
        c,
        "library-overflow-import",
        i.t("chapterList.importBook"),
        Some(&icons::PLUS),
        false,
        m.busy,
        move |s: &mut State, tx: &mut Tx| {
            s.library.panel = Panel::Closed;
            choose_book(s, tx);
        },
    ));
    if populated {
        items = items.child(popup_row(
            c,
            "library-overflow-select",
            i.t("library.selectMultiple"),
            Some(&icons::SELECT),
            false,
            false,
            |s: &mut State| {
                s.library.panel = Panel::Closed;
                s.library.selecting = true;
            },
        ));
        if width < 900. {
            let list = !l.list;
            items = items.child(popup_row(
                c,
                "library-overflow-view",
                i.t(if list {
                    "library.switchToList"
                } else {
                    "library.switchToGrid"
                }),
                Some(if list { &icons::LIST } else { &icons::GRID }),
                false,
                false,
                move |s: &mut State, tx: &mut Tx| {
                    s.library.panel = Panel::Closed;
                    s.library.list = list;
                    top(s, tx);
                },
            ));
        }
    }
    if m.has_hidden_shelves || m.hidden_shelves_unlocked {
        let open = m.hidden_shelves_unlocked;
        items = items.child(popup_row(
            c,
            "library-overflow-lock",
            i.t(if open { "hidden.lock" } else { "hidden.unlock" }),
            Some(if open { &icons::UNLOCK } else { &icons::LOCK }),
            open,
            m.busy,
            move |s: &mut State| {
                if open {
                    s.library.panel = Panel::Closed;
                    s.library.finish_selection();
                    s.library.tab = Tab::All;
                    s.send(Command::LockHiddenShelves);
                } else {
                    s.library.panel = Panel::Pin;
                }
            },
        ));
    }
    items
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
    let Some(command) = bulk_command(m, &result.selected, action) else {
        return;
    };
    let n = result.selected.len().to_string();
    let i = &s.i18n;
    let message = match action {
        Bulk::Read(true) => Some(i.t_args("library.markedRead", &[("count", &n)])),
        Bulk::Read(false) => Some(i.t_args("library.markedUnread", &[("count", &n)])),
        Bulk::Move(None) => Some(i.t_args("library.movedUncategorized", &[("count", &n)])),
        Bulk::Move(Some(id)) => m
            .categories
            .iter()
            .find(|c| c.id == id)
            .map(|cat| i.t_args("library.movedTo", &[("count", &n), ("name", &cat.name)])),
        Bulk::Download => Some(i.t_args("library.queuedDownloads", &[("count", &n)])),
        Bulk::Remove => Some(i.t_args("library.removedBooks", &[("count", &n)])),
    };
    let undo_label = i.t("common.undo");
    s.library.finish_selection();
    if let Command::RemoveFromLibrary { books } = &command {
        let books = books.clone();
        s.send(command);
        if let Some(message) = message {
            s.toast_action(message, ToastTone::Info, undo_label, move |s| {
                s.send(Command::RestoreToLibrary {
                    books: books.clone(),
                });
            });
        }
    } else {
        s.send(command);
        if let Some(message) = message {
            s.toast_success(message);
        }
    }
}

fn selection_bar(s: &State, m: &ReaderState, r: &Results, c: &Colors) -> El {
    let i = &s.i18n;
    let disabled = r.selected.is_empty() || m.busy;
    let width = rune::memo::layout_size("content").map_or(960., |size| size[0]);
    let wide = width >= 900.;
    let mut actions: Vec<El> = Vec::new();
    if wide {
        actions.push(
            ActionButton::Ghost
                .md()
                .build(c, i.t("library.category"), |s: &mut State| {
                    s.library.panel = Panel::Move
                })
                .key("library-move")
                .disabled(disabled || m.categories.is_empty()),
        );
        for (read, key) in [(true, "library.markRead"), (false, "library.markUnread")] {
            actions.push(
                ActionButton::Ghost
                    .md()
                    .build(c, i.t(key), move |s: &mut State| bulk(s, Bulk::Read(read)))
                    .key(key)
                    .disabled(disabled),
            );
        }
        if r.selected.iter().any(|b| downloadable(m, b)) {
            actions.push(
                ActionButton::Ghost
                    .md()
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
        actions.push(
            ActionButton::Danger
                .md()
                .build(c, i.t("common.remove"), |s: &mut State| {
                    s.library.panel = Panel::Remove
                })
                .key("library-remove")
                .disabled(disabled),
        );
    } else {
        actions.push(
            IconButton::new(&icons::MORE_HORIZONTAL, i.t("library.moreActions"))
                .variant(IconButtonKind::Control)
                .key("library-selection-overflow")
                .disabled(disabled)
                .build(c, |s: &mut State| {
                    s.library.selection_menu = !s.library.selection_menu;
                }),
        );
    }
    let mut bar = SelectionBar::new()
        .window_chrome()
        .key("library-selection")
        .title(count(i, "common.selectedCount", r.selected.len()))
        .leading(
            IconButton::new(&icons::CLOSE, i.t("library.exitSelection"))
                .variant(IconButtonKind::Ghost)
                .key("library-exit")
                .build(c, |s: &mut State| s.library.finish_selection()),
        )
        .action(
            ActionButton::Ghost
                .md()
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
        );
    for action in actions {
        bar = bar.trailing(action);
    }
    bar.build(c)
}

fn selection_popup(s: &State, m: &ReaderState, r: &Results, c: &Colors) -> El {
    let i = &s.i18n;
    let disabled = r.selected.is_empty() || m.busy;
    let mut items = col()
        .key("library-selection-menu")
        .w_full()
        .gap(2.)
        .child(popup_header(i, c, i.t("library.selectionRegion")));
    items = items
        .child(popup_row(
            c,
            "library-move",
            i.t("library.category"),
            None,
            false,
            disabled || m.categories.is_empty(),
            |s: &mut State| {
                s.library.selection_menu = false;
                s.library.panel = Panel::Move;
            },
        ))
        .child(popup_row(
            c,
            "library-mark-read",
            i.t("library.markRead"),
            None,
            false,
            disabled,
            |s: &mut State| {
                s.library.selection_menu = false;
                bulk(s, Bulk::Read(true))
            },
        ))
        .child(popup_row(
            c,
            "library-mark-unread",
            i.t("library.markUnread"),
            None,
            false,
            disabled,
            |s: &mut State| {
                s.library.selection_menu = false;
                bulk(s, Bulk::Read(false))
            },
        ));
    if r.selected.iter().any(|b| downloadable(m, b)) {
        items = items.child(popup_row(
            c,
            "library-download",
            i.t("common.download"),
            None,
            false,
            disabled || m.offline,
            |s: &mut State| {
                s.library.selection_menu = false;
                bulk(s, Bulk::Download)
            },
        ));
    }
    items.child(popup_row(
        c,
        "library-remove",
        i.t("common.remove"),
        None,
        false,
        disabled,
        |s: &mut State| {
            s.library.selection_menu = false;
            s.library.panel = Panel::Remove
        },
    ))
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

fn cover_pixels_of(s: &State, b: &SavedBook) -> Option<Pixels> {
    b.novel
        .thumbnail_url
        .as_deref()
        .filter(|v| !v.is_empty())
        .and_then(|url| cover_pixels(s, url))
}

fn book_cover(s: &State, b: &SavedBook, c: &Colors, w: f32, h: f32, radius: f32) -> El {
    let mut cover = BookCover::new(w, h).radius(radius);
    if let Some(pixels) = cover_pixels_of(s, b) {
        cover = cover.content(el().size(w, h).pixels_fit(&pixels, SurfaceFit::Fill));
    }
    cover.build(c)
}

fn thumb(s: &State, b: &SavedBook, c: &Colors) -> El {
    let content = cover_pixels_of(s, b)
        .map(|pixels| el().size(36., 48.).pixels_fit(&pixels, SurfaceFit::Fill));
    CoverThumb::new(content).build(c)
}

fn book_format(i: &I18n, m: &ReaderState, b: &SavedBook) -> Option<String> {
    if b.source_id == "0" {
        Some(i.t(if b.novel_url.starts_with("txt:") {
            "library.typeTxt"
        } else {
            "library.typeEpub"
        }))
    } else if m
        .sources
        .iter()
        .any(|s| s.source_id == b.source_id && s.epub == Some(true))
    {
        Some(i.t("library.typeEpub"))
    } else {
        None
    }
}

fn badge_number(n: i64) -> String {
    if n > 999 {
        "999+".into()
    } else {
        n.to_string()
    }
}

fn card_badges(s: &State, m: &ReaderState, b: &SavedBook, c: &Colors) -> (Vec<El>, Vec<El>) {
    let i = &s.i18n;
    let mut start = Vec::new();
    if b.unread_count > 0 {
        start.push(
            CoverOverlayBadge::new(badge_number(b.unread_count))
                .accent(true)
                .build(c)
                .help(i.t("library.filterUnread")),
        );
    }
    if b.downloaded_count > 0 {
        start.push(
            CoverOverlayBadge::new(badge_number(b.downloaded_count))
                .icon(&icons::DOWNLOADS)
                .build(c)
                .help(i.t("library.filterDownloaded")),
        );
    }
    if let Some(format) = book_format(i, m, b) {
        start.push(CoverOverlayBadge::new(format).build(c));
    }
    if let Some(downloading) = cloud_only(m, b) {
        start.push(
            CoverOverlayBadge::new(i.t(if downloading {
                "bookLocker.badgeDownloading"
            } else {
                "bookLocker.badge"
            }))
            .build(c)
            .help(i.t("bookLocker.title")),
        );
    }
    let mut end = Vec::new();
    if let Some(rating) = b.user_rating.filter(|r| *r > 0) {
        end.push(
            CoverOverlayBadge::new(rating.to_string())
                .icon(&icons::STAR_FILLED)
                .build(c)
                .help(i.t("library.yourRating")),
        );
    }
    if b.locked_count > 0 {
        end.push(
            CoverOverlayBadge::new(badge_number(b.locked_count))
                .icon(&icons::LOCK)
                .build(c)
                .help(i.t("detail.filterLocked")),
        );
    }
    (start, end)
}

fn select_marker(c: &Colors, selected: bool) -> El {
    let face = el()
        .size(20., 20.)
        .radius(radius::CONTROL)
        .center()
        .fill(if selected {
            c.accent
        } else {
            Color::BLACK.alpha(0.55)
        })
        .border(
            1.,
            if selected {
                c.accent
            } else {
                Color::srgb(0xffffff).alpha(0.6)
            },
        );
    if selected {
        face.child(icon(&icons::CHECK, 14.).color(c.accent_fg).a11y_hidden())
    } else {
        face
    }
}

const LIST_HEIGHT: f32 = 76.;
const GAP: f32 = 16.;
const CARD_MIN: f32 = 158.;

fn resume(key: &BookRef) -> Command {
    Command::ResumeSaved {
        source_id: key.source_id.clone(),
        novel_url: key.novel_url.clone(),
    }
}

fn open_book_handler(id: BookRef) -> impl Fn(&mut State) + 'static {
    move |s: &mut State| {
        if s.library.selecting {
            toggle(&mut s.library.selected, id.clone());
        } else {
            s.send(Command::OpenSaved {
                source_id: id.source_id.clone(),
                novel_url: id.novel_url.clone(),
            });
        }
    }
}

fn card_grid(s: &State, m: &ReaderState, b: &SavedBook, c: &Colors, width: f32) -> El {
    let l = &s.library;
    let i = &s.i18n;
    let id = BookRef::from(b);
    let selected = l.selecting && l.selected.contains(&id);
    let cover_h = (width * 1.5).round();
    let cover = book_cover(s, b, c, width, cover_h, radius::SURFACE);
    let mut card = BookCard::new(b.novel.title.clone(), cover)
        .width(width)
        .key(format!("library-book-{}", identity(b)))
        .selected(selected);
    if l.selecting {
        card = card.badge(select_marker(c, selected));
    } else {
        let (start, end) = card_badges(s, m, b, c);
        for badge in start {
            card = card.badge(badge);
        }
        for badge in end {
            card = card.end_badge(badge);
        }
    }
    if total(b) > 0 && b.read_count > 0 {
        card = card.progress(b.read_count as f32 / total(b) as f32);
    }
    let restore = cloud_only(m, b).is_some() && b.downloaded_count == 0;
    if !l.selecting && b.started && (total(b) > 0 || restore) {
        let key = id.clone();
        card = card.quick_play(
            i.t_args("cover.resume", &[("title", &b.novel.title)]),
            move |s: &mut State| {
                if restore {
                    super::book_detail::query_bool(
                        s,
                        "bookLockerDownload",
                        serde_json::json!({
                            "sourceId": key.source_id,
                            "novelUrl": key.novel_url,
                            "open": true,
                        }),
                    );
                } else {
                    s.send(resume(&key));
                }
            },
        );
    }
    card.build(c, open_book_handler(id))
}

fn fixed_column(width: f32, content: Option<El>) -> El {
    let mut col_el = row().w(width).justify_end().center_y();
    if let Some(content) = content {
        col_el = col_el.child(content);
    }
    col_el
}

fn card_list(s: &State, m: &ReaderState, b: &SavedBook, c: &Colors, width: f32) -> El {
    let l = &s.library;
    let i = &s.i18n;
    let id = BookRef::from(b);
    let selected = l.selecting && l.selected.contains(&id);
    let byline = b
        .novel
        .author
        .clone()
        .filter(|a| !a.is_empty())
        .unwrap_or_else(|| source_label(m, i, &b.source_id));
    let mut line = ListRow::new(b.novel.title.clone())
        .key(format!("library-book-{}", identity(b)))
        .subtitle(byline)
        .height(LIST_HEIGHT - 4.)
        .divider(true)
        .selected(selected);
    if l.selecting {
        line = line.leading(select_marker(c, selected));
    }
    line = line.leading(thumb(s, b, c));
    let narrow = width < 760.;
    let very_narrow = width < 620.;

    let mut status = row().gap(4.).center_y();
    let mut has_status = false;
    if let Some(format) = book_format(i, m, b) {
        status = status.child(Badge::new(format).build(c));
        has_status = true;
    }
    if let Some(downloading) = cloud_only(m, b) {
        status = status.child(
            Badge::new(i.t(if downloading {
                "bookLocker.badgeDownloading"
            } else {
                "bookLocker.badge"
            }))
            .tone(BadgeTone::Neutral)
            .build(c),
        );
        has_status = true;
    }
    if b.locked_count > 0 {
        status = status.child(
            row()
                .gap(3.)
                .center_y()
                .child(icon(&icons::LOCK, 12.).color(c.text_muted).a11y_hidden())
                .child(
                    text(badge_number(b.locked_count))
                        .font(META)
                        .color(c.text_muted),
                ),
        );
        has_status = true;
    }
    if !narrow {
        line = line.trailing(fixed_column(92., has_status.then_some(status)));
    }

    let rating = b.user_rating.filter(|r| *r > 0).map(|r| {
        row()
            .gap(3.)
            .center_y()
            .child(
                icon(&icons::STAR_FILLED, 12.)
                    .color(c.premium_gold)
                    .a11y_hidden(),
            )
            .child(text(r.to_string()).font(META).color(c.text_secondary))
    });
    line = line.trailing(fixed_column(40., rating));

    if !narrow {
        let downloads = (b.downloaded_count > 0).then(|| {
            row()
                .gap(3.)
                .center_y()
                .child(
                    icon(&icons::DOWNLOADS, 12.)
                        .color(c.text_muted)
                        .a11y_hidden(),
                )
                .child(
                    text(badge_number(b.downloaded_count))
                        .font(META)
                        .color(c.text_secondary),
                )
        });
        line = line.trailing(fixed_column(64., downloads));
    }
    if !very_narrow {
        let progress = (total(b) > 0).then(|| {
            let total = total(b);
            let fraction = (b.read_count as f32 / total as f32).clamp(0., 1.);
            col()
                .w_full()
                .gap(4.)
                .child(
                    text(format!("{} / {}", b.read_count, total))
                        .font(META)
                        .color(c.text_secondary),
                )
                .child(ProgressBar::determinate(fraction).height(3.).build(c))
        });
        line = line.trailing(fixed_column(104., progress));
        let percent = (total(b) > 0).then(|| {
            text(format!(
                "{}%",
                (100. * b.read_count as f32 / total(b) as f32).round()
            ))
            .font(META)
            .color(c.text_secondary)
        });
        line = line.trailing(fixed_column(40., percent));
    }
    let unread = (b.unread_count > 0).then(|| {
        text(badge_number(b.unread_count))
            .font(META)
            .color(c.accent)
    });
    line = line.trailing(fixed_column(44., unread));
    line = line.trailing(fixed_column(
        16.,
        (!l.selecting).then(|| {
            icon(&icons::CHEVRON_RIGHT, 16.)
                .mirror_in_rtl()
                .color(c.text_muted)
                .a11y_hidden()
        }),
    ));
    line.build_button(c, open_book_handler(id))
        .focus_within_ring(2., 1., c.focus_ring)
}

fn viewport(s: &State, visible: Vec<usize>, c: Colors, width: f32) -> El {
    let list = s.library.list;
    let space = width - 2. * space::PAGE;
    let columns = if list {
        1
    } else {
        (((space + GAP) / (CARD_MIN + GAP)) as usize).max(1)
    };
    let tile_width = ((space + GAP) / columns as f32 - GAP).floor();
    let cover_h = (tile_width * 1.5).round();
    let height = if list {
        LIST_HEIGHT
    } else {
        cover_h + 8. + 32. + GAP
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
                        .map(|&idx| {
                            let b = &m.library[idx];
                            if list {
                                card_list(s, m, b, &c, width)
                            } else {
                                card_grid(s, m, b, &c, tile_width)
                            }
                        }),
                )
            },
        )
        .virtual_overscan(0.35, 0.12);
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
    if r.sources.is_empty() {
        let browse = ActionButton::Primary
            .md()
            .build(c, i.t("library.browseSources"), |s: &mut State| {
                s.dispatch(ShellAction::Navigate(Route::Browse))
            })
            .key("browse-sources");
        let import = ActionButton::Secondary
            .md()
            .leading_icon(&icons::PLUS)
            .key("library-empty-import")
            .build(c, i.t("chapterList.importBook"), choose_book);
        EmptyState::new(&icons::LIBRARY, c, i.t("library.emptyTitle"))
            .detail(i.t("library.emptyHint"))
            .actions(browse)
            .secondary(import)
            .build(c)
            .key("library-empty")
    } else {
        let empty_tab = !r.counts.contains_key(&s.library.tab);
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
        let title = if empty_tab {
            category
        } else {
            i.t("library.noMatches")
        };
        let detail = if empty_tab {
            i.t("library.noMatches")
        } else {
            String::new()
        };
        let reset = ActionButton::Primary
            .md()
            .build(c, i.t("library.resetView"), |s: &mut State| {
                s.search = TextEdit::new("");
                s.library.tab = Tab::All;
                s.library.clear_filters();
            })
            .key("library-reset");
        EmptyState::new(&icons::SEARCH_X, c, title)
            .detail(detail)
            .actions(reset)
            .build(c)
            .key("library-empty")
    }
}

pub(super) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let (l, c) = (&s.library, &t.colors);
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
            header(s, m, &r, t, width)
        });
    if let Some(tabs) = tabs(s, m, &r, c, width) {
        page = page.child(tabs);
    }
    let content = if r.visible.is_empty() {
        empty(s, &r, c)
    } else {
        viewport(s, r.visible, *c, width)
    };
    page.child(content)
}

fn submit_pin(s: &mut State, _: &mut Tx) {
    let Some(m) = s.startup.state.as_ref() else {
        return;
    };
    if m.busy || (m.hidden_shelves_unlocked && s.library.hide.is_none()) {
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
    let target = s.library.hide;
    let command = Command::UnlockHiddenShelves {
        pin: digits.clone().into(),
        category_id: target.map(|(id, _)| id),
        category_hidden: target.map(|(_, hidden)| hidden),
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
                    ActionButton::Secondary
                        .build(&t.colors, s.i18n.t("common.cancel"), dismiss)
                        .key("library-cancel"),
                )
                .child(confirm.key("library-confirm")),
        )
}

fn category_name_taken(m: &ReaderState, name: &str, except: Option<i64>) -> bool {
    let wanted = name.trim().to_lowercase();
    m.categories
        .iter()
        .any(|cat| Some(cat.id) != except && cat.name.trim().to_lowercase() == wanted)
}

fn save_category(s: &mut State, _: &mut Tx) {
    let name = s.library.category_name.text.trim().to_owned();
    if name.is_empty() {
        return;
    }
    if s.startup
        .state
        .as_ref()
        .is_some_and(|m| category_name_taken(m, &name, None))
    {
        let message = s.i18n.t_args("library.categoryExists", &[("name", &name)]);
        s.toast_error(message);
        return;
    }
    s.library.category_name = TextEdit::new("");
    s.send(Command::CreateCategory { name });
}

fn save_rename(s: &mut State, _: &mut Tx) {
    let Some(id) = s.library.editing else {
        return;
    };
    let name = s.library.editing_name.text.trim().to_owned();
    if name.is_empty() {
        return;
    }
    if s.startup
        .state
        .as_ref()
        .is_some_and(|m| category_name_taken(m, &name, Some(id)))
    {
        let message = s.i18n.t_args("library.categoryExists", &[("name", &name)]);
        s.toast_error(message);
        return;
    }
    s.library.editing = None;
    s.library.editing_name = TextEdit::new("");
    s.send(Command::RenameCategory { id, name });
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

const CLOUD_SITE: &str = "cloud.grimoireapp.org";
const CLOUD_URL: &str = "https://cloud.grimoireapp.org";

fn pin_recovery_hint(i: &I18n, c: &Colors, m: &ReaderState, create: bool) -> Option<El> {
    let synced = m.cloud.as_ref().is_some_and(|a| {
        a.email.is_some()
            && a.account_mismatch.is_none()
            && a.sync_status != grimoire_core::SyncStatus::Off
    });
    let recover = synced && (create || m.hidden_shelf_pin_synced == Some(true));
    if !create && !recover {
        return None;
    }
    if !recover {
        return Some(
            text(i.t("library.pinCreateHint"))
                .key("pin-recovery-hint")
                .font(META)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    let key = if create {
        "library.pinCreateHintSynced"
    } else {
        "hidden.pinForgotSynced"
    };
    let template = i.t_args(key, &[("site", "\u{1}")]);
    let (before, after) = template.split_once('\u{1}').unwrap_or((&template, ""));
    let link_face = text(CLOUD_SITE)
        .font(META)
        .color(c.accent)
        .dir(Direction::Ltr);
    let link = HeadlessButton::new(
        el().radius(4.)
            .px(2.)
            .focus_ring(2., 1., c.focus_ring)
            .child(link_face),
    )
    .label(CLOUD_SITE)
    .on_press(|_: &mut State, tx: &mut Tx| {
        let _ = tx.open_url(CLOUD_URL);
    })
    .build()
    .key("pin-recovery-link");
    let mut line = row()
        .key("pin-recovery-hint")
        .w_full()
        .gap(4.)
        .flex_wrap()
        .center_y();
    if !before.is_empty() {
        line = line.child(text(before.to_owned()).font(META).color(c.text_secondary));
    }
    line = line.child(link);
    if !after.is_empty() {
        line = line.child(text(after.to_owned()).font(META).color(c.text_secondary));
    }
    Some(line)
}

fn pin_error(s: &State, m: &ReaderState) -> Option<String> {
    let pin = &s.library.pin;
    let i = &s.i18n;
    pin.error.clone().or_else(|| {
        if pin.submitted && !m.busy {
            m.error
                .as_deref()
                .map(|message| s.action_failure(message))
                .or_else(|| s.failure.clone())
                .or_else(|| s.error.then(|| i.t("errors.actionFailed")))
        } else {
            None
        }
    })
}

fn pin_fields(s: &State, m: &ReaderState, t: &Theme, prefix: &str, autofocus: bool) -> El {
    let (i, c, pin) = (&s.i18n, &t.colors, &s.library.pin);
    let create = !m.hidden_shelf_pin_configured;
    let mut body = col().w_full().gap(10.);
    let mut first = PinInput::field(
        &pin.first,
        &i.t(if create {
            "hidden.pinRange"
        } else {
            "hidden.pin"
        }),
        if create { 8 } else { 12 },
    );
    if autofocus {
        first = first.autofocus();
    }
    body = body.child(
        first
            .on_edit(|s: &mut State| &mut s.library.pin.first)
            .on_submit(submit_pin)
            .build(&t.kit)
            .w_full()
            .key(format!("{prefix}-pin")),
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
                .key(format!("{prefix}-pin-confirm")),
        );
    }
    if let Some(hint) = pin_recovery_hint(i, c, m, create) {
        body = body.child(hint);
    }
    if let Some(error) = pin_error(s, m) {
        body = body.child(
            StatusBanner::danger()
                .key("library-pin-error")
                .message(error)
                .build(c, &t.kit),
        );
    }
    body
}

fn pin_dialog(s: &State, m: &ReaderState, t: &Theme) -> ModalDialog {
    let i = &s.i18n;
    let c = &t.colors;
    let create = !m.hidden_shelf_pin_configured;
    let title = i.t(if create {
        "hidden.setPinTitle"
    } else {
        "hidden.unlock"
    });
    dialog(
        s,
        t,
        title,
        pin_fields(s, m, t, "library", true),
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

fn category_menu(
    key: String,
    s: &State,
    cat: &grimoire_core::Category,
    idx: usize,
    total: usize,
) -> Menu {
    let i = &s.i18n;
    let (id, name, hidden, default) = (cat.id, cat.name.clone(), cat.is_hidden, cat.is_default);
    let mut menu = Menu::new(key)
        .label(i.t_args("common.actionsFor", &[("name", &name)]))
        .open(s.library.category_menu == Some(id))
        .placement(Placement::BottomEnd)
        .on_close(|s: &mut State| s.library.category_menu = None);
    let rename_name = name.clone();
    menu = menu.item(
        MenuItem::new(i.t("library.rename"))
            .key(format!("category-rename-{id}"))
            .on_select(move |s: &mut State| {
                s.library.category_menu = None;
                s.library.editing = Some(id);
                s.library.editing_name = TextEdit::new(rename_name.clone());
            }),
    );
    menu = menu
        .item(
            MenuItem::new(i.t("library.moveUp"))
                .key(format!("category-up-{id}"))
                .aria_disabled(idx == 0)
                .on_select(move |s: &mut State| {
                    if idx > 0 {
                        s.library.category_menu = None;
                        move_category(s, id, true);
                    }
                }),
        )
        .item(
            MenuItem::new(i.t("library.moveDown"))
                .key(format!("category-down-{id}"))
                .aria_disabled(idx + 1 == total)
                .on_select(move |s: &mut State| {
                    if idx + 1 < total {
                        s.library.category_menu = None;
                        move_category(s, id, false);
                    }
                }),
        );
    if !hidden {
        menu = menu.item(
            MenuItem::new(i.t("library.default"))
                .key(format!("category-default-{id}"))
                .checked(default)
                .on_select(move |s: &mut State| {
                    if s.startup.state.as_ref().is_some_and(|m| m.busy) {
                        return;
                    }
                    s.library.category_menu = None;
                    s.send(Command::SetDefaultCategory {
                        id: (!default).then_some(id),
                    });
                }),
        );
    }
    menu = menu
        .item(
            MenuItem::new(i.t("library.hidden"))
                .key(format!("category-hide-{id}"))
                .checked(hidden)
                .on_select(move |s: &mut State| {
                    let Some(model) = s.startup.state.as_ref() else {
                        return;
                    };
                    if model.busy {
                        return;
                    }
                    s.library.category_menu = None;
                    if model.hidden_shelves_unlocked {
                        s.send(Command::SetCategoryHidden {
                            id,
                            hidden: !hidden,
                        });
                    } else {
                        s.library.hide = Some((id, !hidden));
                        s.library.pin = Pin::default();
                    }
                }),
        )
        .separator()
        .item(
            MenuItem::new(i.t("common.delete"))
                .key(format!("category-delete-{id}"))
                .danger(true)
                .on_select(move |s: &mut State| {
                    s.library.category_menu = None;
                    s.library.deleting = Some(id);
                }),
        );
    menu
}

fn category_edit_row(s: &State, t: &Theme, id: i64) -> El {
    let (i, c, l) = (&s.i18n, &t.colors, &s.library);
    row()
        .key(format!("category-row-{id}"))
        .w_full()
        .min_h(36.)
        .px(8.)
        .gap(8.)
        .center_y()
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .child(
            SearchInput::text(&l.editing_name, &i.t("library.newCategory"))
                .autofocus()
                .on_edit(|s: &mut State| &mut s.library.editing_name)
                .on_submit(save_rename)
                .build(&t.kit)
                .grow(1.)
                .min_w(0.)
                .key(format!("category-rename-{id}")),
        )
        .child(
            ActionButton::Primary
                .sm()
                .build(c, i.t("common.save"), save_rename)
                .key(format!("category-rename-save-{id}")),
        )
        .child(
            ActionButton::Ghost
                .sm()
                .build(c, i.t("common.cancel"), |s: &mut State| {
                    s.library.editing = None;
                    s.library.editing_name = TextEdit::new("");
                })
                .key(format!("category-rename-cancel-{id}")),
        )
}

fn category_row(
    s: &State,
    t: &Theme,
    cat: &grimoire_core::Category,
    idx: usize,
    total: usize,
) -> El {
    let (i, c) = (&s.i18n, &t.colors);
    let (id, name, hidden, default) = (cat.id, cat.name.clone(), cat.is_hidden, cat.is_default);
    let trigger = IconButton::new(
        &icons::MORE,
        i.t_args("common.actionsFor", &[("name", &name)]),
    )
    .variant(IconButtonKind::Ghost)
    .size(grimoire_theme::components::ActionSize::Sm)
    .key(format!("category-menu-trigger-{id}"))
    .build(c, move |s: &mut State| {
        s.library.category_menu = if s.library.category_menu == Some(id) {
            None
        } else {
            Some(id)
        };
    });
    let menu = category_menu(format!("category-menu-{id}"), s, cat, idx, total)
        .trigger(trigger)
        .build_trigger(&t.kit);
    let mut line = row()
        .key(format!("category-row-{id}"))
        .w_full()
        .min_h(36.)
        .px(8.)
        .gap(8.)
        .center_y()
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .child(
            text(name.clone())
                .font(BODY)
                .color(c.text_primary)
                .dir(Direction::Auto)
                .grow(1.)
                .min_w(0.)
                .truncate(),
        );
    if default {
        line = line.child(Badge::new(i.t("library.default")).build(c));
    }
    if hidden {
        line = line.child(
            Badge::new(i.t("library.hidden"))
                .tone(BadgeTone::Neutral)
                .build(c),
        );
    }
    line.child(menu)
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
    if let Some((cat_id, target_hidden)) = l.hide {
        let cat = m.categories.iter().find(|cat| cat.id == cat_id);
        let name = cat.map(|cat| cat.name.clone()).unwrap_or_default();
        let create = !m.hidden_shelf_pin_configured;
        let heading = if create {
            i.t_args("library.setPinToHide", &[("name", &name)])
        } else if target_hidden {
            i.t_args("library.enterPinToHide", &[("name", &name)])
        } else {
            i.t_args("library.enterPinToUnhide", &[("name", &name)])
        };
        let clear = |s: &mut State| {
            s.library.hide = None;
            s.library.pin = Pin::default();
        };
        let body = col()
            .w_full()
            .gap(12.)
            .child(
                text(heading)
                    .font(TITLE)
                    .color(c.text_primary)
                    .wrap()
                    .key("category-pin-title"),
            )
            .child(pin_fields(s, m, t, "category", true))
            .child(
                row()
                    .w_full()
                    .justify_end()
                    .gap(8.)
                    .child(
                        ActionButton::Secondary
                            .build(c, i.t("common.cancel"), clear)
                            .key("category-pin-cancel"),
                    )
                    .child(
                        ActionButton::Primary
                            .build(
                                c,
                                i.t(if create {
                                    "library.setPinHide"
                                } else {
                                    "hidden.unlock"
                                }),
                                submit_pin,
                            )
                            .disabled(m.busy)
                            .key("category-pin-submit"),
                    ),
            );
        return ModalDialog::new("category-editor", i.t("library.manageCategories"))
            .open(true)
            .width(520.)
            .body_scrollable(true)
            .body_padded(true)
            .fit()
            .close_label(i.t("common.close"))
            .on_close(dismiss)
            .child(body);
    }
    let mut body = col().w_full().gap(4.);
    body = body.child(
        row()
            .w_full()
            .gap(8.)
            .child(
                SearchInput::text(&l.category_name, &i.t("library.newCategory"))
                    .on_edit(|s: &mut State| &mut s.library.category_name)
                    .on_submit(save_category)
                    .build(&t.kit)
                    .grow(1.)
                    .min_w(0.)
                    .key("category-name"),
            )
            .child(
                ActionButton::Primary
                    .sm()
                    .build(c, i.t("library.add"), save_category)
                    .disabled(m.busy || l.category_name.text.trim().is_empty())
                    .key("category-save"),
            ),
    );
    if !m.categories.is_empty() {
        body = body.child(el().h(4.));
    }
    for (idx, cat) in m.categories.iter().enumerate() {
        if l.editing == Some(cat.id) {
            body = body.child(category_edit_row(s, t, cat.id));
        } else {
            body = body.child(category_row(s, t, cat, idx, m.categories.len()));
        }
    }
    if let Some(error) = s.failure.as_ref() {
        body = body.child(
            StatusBanner::danger()
                .key("category-error")
                .message(error.clone())
                .build(c, &t.kit),
        );
    }
    ModalDialog::new("category-editor", i.t("library.manageCategories"))
        .open(true)
        .width(520.)
        .body_scrollable(true)
        .body_padded(true)
        .fit()
        .close_label(i.t("common.close"))
        .on_close(dismiss)
        .child(body)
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
        body = body.child(
            StatusBanner::danger()
                .key("library-path-error")
                .message(i.t("errors.actionFailed"))
                .build(c, &t.kit),
        );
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
    if m.book_import_preview.is_none() {
        let panel = s.library.panel;
        if matches!(
            panel,
            Panel::Filters | Panel::Sort | Panel::Move | Panel::Overflow
        ) {
            let r = project(s, m);
            let close = |s: &mut State| s.library.close();
            match panel {
                Panel::Filters => {
                    Popover::new("library-filters")
                        .content_key("library-popup")
                        .anchor_key("library-filters")
                        .open(true)
                        .placement(Placement::BottomEnd)
                        .padding(14.)
                        .width(340.)
                        .on_close(close)
                        .child(filters_popup(s, &r, c))
                        .build_overlay(&t.kit, &mut layer);
                }
                Panel::Sort => {
                    Popover::new("library-sort-menu")
                        .content_key("library-sort-popup")
                        .anchor_key("library-sort")
                        .open(true)
                        .placement(Placement::BottomEnd)
                        .padding(4.)
                        .width(240.)
                        .on_close(close)
                        .child(sort_popup(s, c))
                        .build_overlay(&t.kit, &mut layer);
                }
                Panel::Move => {
                    Popover::new("library-move-menu")
                        .content_key("library-move-popup")
                        .anchor_key("library-move")
                        .open(true)
                        .placement(Placement::BottomEnd)
                        .padding(4.)
                        .width(240.)
                        .on_close(close)
                        .child(move_popup(s, &r, c))
                        .build_overlay(&t.kit, &mut layer);
                }
                Panel::Overflow => {
                    let width = rune::memo::layout_size("content").map_or(960., |size| size[0]);
                    Popover::new("library-overflow-menu")
                        .content_key("library-overflow-popup")
                        .anchor_key("library-overflow")
                        .open(true)
                        .placement(Placement::BottomEnd)
                        .padding(4.)
                        .width(240.)
                        .on_close(close)
                        .child(overflow_popup(s, m, &r, c, width))
                        .build_overlay(&t.kit, &mut layer);
                }
                _ => {}
            }
            return layer;
        }
        if s.library.selecting && s.library.selection_menu && s.library.panel == Panel::Closed {
            let r = project(s, m);
            Popover::new("library-selection-menu")
                .content_key("library-selection-popup")
                .anchor_key("library-selection-overflow")
                .open(true)
                .placement(Placement::BottomEnd)
                .padding(4.)
                .width(250.)
                .on_close(|s: &mut State| s.library.selection_menu = false)
                .child(selection_popup(s, m, &r, c))
                .build_overlay(&t.kit, &mut layer);
            return layer;
        }
    }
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
    if s.library.panel == Panel::Categories
        && let Some(open_id) = s.library.category_menu
        && let Some((idx, cat)) = m
            .categories
            .iter()
            .enumerate()
            .find(|(_, cat)| cat.id == open_id)
    {
        category_menu(
            format!("category-menu-{open_id}"),
            s,
            cat,
            idx,
            m.categories.len(),
        )
        .build_overlay(&t.kit, &mut layer);
    }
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
                for key in ["library-search", "library-sort", "library-filters"] {
                    rect(key);
                }
                if scene == "library-grid" {
                    for key in ["library-select", "library-import"] {
                        rect(key);
                    }
                }
                if scene == "library-ar" {
                    rect("library-overflow");
                }
            }
            if scene == "library-1500-scroll" {
                assert!(books.len() <= 24 && nodes.len() < 800);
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
    fn manage_categories_shows_hidden_as_a_badge_and_an_overflow_menu() {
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
        assert!(
            elements.iter().any(|e| e.text.as_deref() == Some("Hidden")),
            "a hidden category carries a Hidden badge"
        );
        rt.click(&format!("category-menu-trigger-{id}"));
        rt.frame(0.);
        let elements = rt.elements();
        let find = |key: String| {
            elements
                .iter()
                .find(|e| e.key.as_deref() == Some(key.as_str()))
                .unwrap_or_else(|| panic!("{key}"))
        };
        for key in [
            format!("category-hide-{id}"),
            format!("category-rename-{id}"),
            format!("category-up-{id}"),
            format!("category-delete-{id}"),
        ] {
            find(key);
        }
        // A hidden category cannot be the default one.
        assert!(
            elements
                .iter()
                .all(|e| e.key.as_deref() != Some(&format!("category-default-{id}"))),
            "hidden categories have no Default action"
        );
        rt.click(&format!("category-hide-{id}"));
        rt.frame(0.);
        assert!(
            rt.find(&format!("category-hide-{id}")).is_none(),
            "choosing an action closes the menu"
        );
        // Rename edits the row in place.
        rt.click(&format!("category-menu-trigger-{id}"));
        rt.frame(0.);
        rt.click(&format!("category-rename-{id}"));
        rt.frame(0.);
        assert!(rt.find(&format!("category-rename-{id}")).is_some());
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
        // Five columns of 2:3 cards: 500pt rows put volume 750 near the top of the view.
        rt.update(|_, tx| tx.scroll_to_instant(SCROLL, 0., 50_700.));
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
        assert!((6..=60).contains(&mounted));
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
        rt.click("library-overflow");
        rt.frame(0.);
        rt.click("library-overflow-select");
        rt.click("library-book-1:volume-0-open");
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
        rt.click("library-filters");
        rt.frame(0.);
        rt.click("library-reset-filters");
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
