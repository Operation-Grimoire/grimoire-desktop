//! Moving a novel to another copy: find it on this or another source, compare the two, migrate.
use super::book_detail::date_label;
use crate::State;
use grimoire_core::{
    BrowseSource, Command, MigrationPreview, MigrationState, Novel, ReaderState, SavedBook,
    SourceFailure, SourceFailureKind,
};
use grimoire_theme::{
    BODY, Colors, META, Theme,
    components::{
        ActionButton, BookCover, CheckboxRow, CoverThumb, EmptyState, FilterChip, IconButton,
        IconButtonKind, ListRow, ModalDialog, SearchInput, StatusBanner,
    },
    icons, radius,
};
use rune::{
    Direction, El, LoopSpec, Pixels, SurfaceFit, TextEdit, TextStyle, Tx, col, el, icon, row, text,
};
use rune_kit::{Menu, MenuItem, Placement};
use std::collections::HashSet;

/// Matches shown per source: a loose search can return a page of unrelated novels.
const MATCHES_PER_SOURCE: usize = 6;
// Reserve the other two slots for the current book and migration preview.
const MATCHES_PER_PAGE: usize = super::book_detail::MAX_DETAIL_COVERS - 2;

/// What moves to the new copy, and what happens to the old one.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Options {
    pub chapters: bool,
    pub category: bool,
    pub details: bool,
    pub remove_original: bool,
    pub delete_downloads: bool,
}
impl Default for Options {
    fn default() -> Self {
        Self {
            chapters: true,
            category: true,
            details: true,
            remove_original: true,
            delete_downloads: false,
        }
    }
}

#[derive(Clone, Debug)]
pub struct Match {
    pub source_id: String,
    pub source_name: String,
    pub novel: Novel,
}

pub struct MigrateUi {
    pub open: bool,
    pub picked: Vec<String>,
    pub(super) result_page: usize,
    sources_open: bool,
    picker_open: bool,
    pub chosen: Option<Match>,
    pub options: Options,
    draft: TextEdit,
    /// The match being migrated to, until the engine switches to it.
    pending: Option<Match>,
    pub(crate) request: u64,
    generation: u64,
    baseline: (u64, u64, Option<String>),
    saw_busy: bool,
    pending_same: bool,
    /// Sources whose page was opened for a check or a sign-in; asking again can help now.
    visited: HashSet<String>,
    /// Sources whose browser window was already requested, so a closed or failed visit can retry.
    attempted: HashSet<String>,
}
impl Default for MigrateUi {
    fn default() -> Self {
        Self {
            open: false,
            picked: Vec::new(),
            result_page: 0,
            sources_open: false,
            picker_open: false,
            chosen: None,
            options: Options::default(),
            draft: TextEdit::new(""),
            pending: None,
            request: 0,
            generation: 0,
            baseline: Default::default(),
            saw_busy: false,
            pending_same: false,
            visited: HashSet::new(),
            attempted: HashSet::new(),
        }
    }
}

// ---------------------------------------------------------------- pure logic

/// Whether `source_id` is shown: while none is picked, every source is that is not optional.
pub fn is_picked(m: &MigrationState, picked: &[String], source_id: &str) -> bool {
    if picked.is_empty() {
        !m.optional.iter().any(|o| o == source_id)
    } else {
        picked.iter().any(|p| p == source_id)
    }
}

/// Every match in the order the sources answered, so none moves while others still load. The current
/// source is searched too: only this exact book (same source and same URL) is left out.
pub(super) fn candidates<'a>(
    m: &'a MigrationState,
    picked: &'a [String],
    current: (&'a str, &'a str),
) -> impl Iterator<Item = (&'a grimoire_core::MigrationResult, &'a Novel)> {
    m.results
        .iter()
        .filter(move |r| is_picked(m, picked, &r.source_id))
        .flat_map(move |r| {
            r.novels
                .iter()
                .filter(move |n| !(r.source_id == current.0 && n.url == current.1))
                .take(MATCHES_PER_SOURCE)
                .map(move |n| (r, n))
        })
}

pub(super) fn result_range(page: usize, count: usize) -> std::ops::Range<usize> {
    let start = page.min(count.saturating_sub(1) / MATCHES_PER_PAGE) * MATCHES_PER_PAGE;
    start..(start + MATCHES_PER_PAGE).min(count)
}

pub fn matches(m: &MigrationState, picked: &[String], current: (&str, &str)) -> Vec<Match> {
    candidates(m, picked, current)
        .map(|(r, n)| Match {
            source_id: r.source_id.clone(),
            source_name: r.name.clone(),
            novel: n.clone(),
        })
        .collect()
}

pub struct Summary<'a> {
    pub failed: Vec<&'a grimoire_core::MigrationResult>,
    pub empty: Vec<&'a grimoire_core::MigrationResult>,
    pub waiting: usize,
}
pub fn summary<'a>(m: &'a MigrationState, picked: &[String]) -> Summary<'a> {
    let results: Vec<_> = m
        .results
        .iter()
        .filter(|r| is_picked(m, picked, &r.source_id))
        .collect();
    Summary {
        // In a fixed order: a source that fails again must not move under the pointer.
        failed: m
            .candidates
            .iter()
            .filter_map(|id| {
                results
                    .iter()
                    .copied()
                    .find(|r| &r.source_id == id && r.failure.is_some())
            })
            .collect(),
        empty: results
            .iter()
            .copied()
            .filter(|r| r.failure.is_none() && r.novels.is_empty())
            .collect(),
        waiting: m
            .searching
            .iter()
            .filter(|id| is_picked(m, picked, id) && !results.iter().any(|r| &r.source_id == *id))
            .count(),
    }
}

/// The picked sources the current title was not searched in yet.
pub fn unsearched(m: &MigrationState, picked: &[String]) -> Vec<String> {
    m.candidates
        .iter()
        .filter(|id| {
            is_picked(m, picked, id)
                && !m.searching.contains(id)
                && !m.results.iter().any(|r| &r.source_id == *id)
        })
        .cloned()
        .collect()
}

/// Picking exactly the sources shown without a filter is the same as picking none.
pub fn toggle_picked(picked: &[String], id: &str, shown: &[String]) -> Vec<String> {
    let mut next: Vec<String> = if picked.iter().any(|p| p == id) {
        picked.iter().filter(|p| *p != id).cloned().collect()
    } else {
        picked.iter().cloned().chain([id.to_owned()]).collect()
    };
    if next.len() == shown.len() && shown.iter().all(|s| next.contains(s)) {
        next.clear();
    }
    next
}

/// The comparison with this match; one of another match may still be in the state while this one loads.
pub fn preview_of<'a>(
    m: Option<&'a MigrationState>,
    choice: &Match,
) -> Option<&'a MigrationPreview> {
    m?.preview.as_ref().filter(|p| {
        p.target_source_id == choice.source_id && p.target_novel.url == choice.novel.url
    })
}

/// Titles this novel also goes by, without the query itself.
pub fn other_titles(book: &SavedBook, series_names: &[String], query: &str) -> Vec<String> {
    let mut seen = HashSet::from([query.trim().to_lowercase()]);
    [book.novel.title.clone(), book.source_novel.title.clone()]
        .into_iter()
        .chain(series_names.iter().cloned())
        .filter_map(|t| {
            let t = t.trim().to_owned();
            (!t.is_empty() && seen.insert(t.to_lowercase())).then_some(t)
        })
        .collect()
}

pub fn failure_key(kind: SourceFailureKind) -> &'static str {
    match kind {
        SourceFailureKind::BrowserCheck => "migrate.failure.BROWSER_CHECK",
        SourceFailureKind::Timeout => "migrate.failure.TIMEOUT",
        SourceFailureKind::Unreachable => "migrate.failure.UNREACHABLE",
        SourceFailureKind::NoChapters => "migrate.failure.NO_CHAPTERS",
        SourceFailureKind::Unreadable => "migrate.failure.UNREADABLE",
        SourceFailureKind::Failed => "migrate.failure.FAILED",
    }
}

/// What is wrong with a source, in its own words when it has them.
pub fn failure_text(s: &State, failure: &SourceFailure, visited: bool) -> String {
    let i = &s.i18n;
    if visited && failure.kind == SourceFailureKind::BrowserCheck {
        return i.t("migrate.stillChecked");
    }
    failure
        .detail
        .clone()
        .unwrap_or_else(|| i.t(failure_key(failure.kind)))
}

// ---------------------------------------------------------------- commands

fn current(s: &State) -> Option<(String, String)> {
    let b = s.startup.state.as_ref()?.book.as_ref()?;
    Some((b.source_id.clone(), b.novel_url.clone()))
}
fn migration(s: &State) -> Option<&MigrationState> {
    let (id, url) = current(s)?;
    s.startup
        .state
        .as_ref()?
        .migration
        .as_ref()
        .filter(|m| m.source_id == id && m.novel_url == url)
}

/// Opens the window and searches this novel's title in every source that can hold it.
pub fn open(s: &mut State) {
    let title = s
        .startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .map(|b| b.novel.title.clone())
        .unwrap_or_default();
    s.migrate = MigrateUi {
        generation: s.migrate.generation + 1,
        request: s.migrate.request,
        open: true,
        draft: TextEdit::new(title.clone()),
        ..Default::default()
    };
    start(s, title);
}

fn start(s: &mut State, query: String) {
    let query = query.trim().to_owned();
    if query.is_empty() || s.startup.state.as_ref().is_some_and(|m| m.offline) {
        return;
    }
    s.migrate.generation += 1;
    s.migrate.sources_open = false;
    s.migrate.result_page = 0;
    s.migrate.visited.clear();
    s.migrate.attempted.clear();
    s.migrate.draft = TextEdit::new(query.clone());
    let picked = s.migrate.picked.clone();
    s.send(Command::StartMigration {
        query,
        languages: s.settings.prefs.content_languages.clone(),
        source_ids: (!picked.is_empty()).then_some(picked),
    });
}

fn search_again(s: &mut State, source_id: &str) {
    s.migrate.visited.remove(source_id);
    s.send(Command::SearchMigrationSources {
        source_ids: vec![source_id.to_owned()],
    });
}

fn choose(s: &mut State, choice: Match) {
    s.migrate.visited.remove(&choice.source_id);
    s.send(Command::PreviewMigration {
        source_id: choice.source_id.clone(),
        novel_url: choice.novel.url.clone(),
    });
    s.migrate.chosen = Some(choice);
}

fn back(s: &mut State) {
    s.migrate.chosen = None;
    s.send(Command::ClearMigrationPreview);
}

fn close(s: &mut State) {
    s.migrate.pending = None;
    s.migrate.open = false;
    s.send(Command::CancelMigration);
}

fn reload(s: &mut State) {
    let Some(choice) = s.migrate.chosen.clone() else {
        return;
    };
    let needs_download = migration(s)
        .and_then(|m| preview_of(Some(m), &choice))
        .is_some_and(|p| p.needs_download);
    s.migrate.visited.remove(&choice.source_id);
    if needs_download {
        s.send(Command::DownloadMigrationTarget);
    } else {
        s.send(Command::PreviewMigration {
            source_id: choice.source_id,
            novel_url: choice.novel.url,
        });
    }
}

fn confirm(s: &mut State) {
    let Some(choice) = s.migrate.chosen.clone() else {
        return;
    };
    let downloads = s
        .startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .is_some_and(|b| b.downloaded_count > 0);
    let o = s.migrate.options;
    if s.migrate.pending.is_some() {
        return;
    }
    s.migrate.request += 1;
    s.migrate.baseline = (
        s.startup.busy_seq,
        s.startup.failure_seq,
        s.startup.state.as_ref().and_then(|m| m.error.clone()),
    );
    s.migrate.saw_busy = false;
    s.migrate.pending_same = s
        .startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .is_some_and(|b| b.source_id == choice.source_id);
    s.migrate.pending = Some(choice);
    s.send(Command::ConfirmMigration {
        migrate_chapters: o.chapters,
        migrate_category: o.category,
        migrate_rating: o.details,
        delete_old: o.remove_original,
        delete_downloads: o.delete_downloads && downloads,
    });
}

/// Called after every state push: once the engine shows the new copy, the window is done.
pub fn on_state(s: &mut State, model: &ReaderState) {
    if model.view != grimoire_core::ViewName::Book && s.migrate.open {
        s.migrate.open = false;
        s.migrate.pending = None;
        s.migrate.pending_same = false;
        s.migrate.generation += 1;
        return;
    }
    let Some(pending) = s.migrate.pending.clone() else {
        return;
    };
    if let Some(book) = &model.book
        && book.source_id == pending.source_id
        && book.novel_url == pending.novel.url
    {
        let same = s.migrate.pending_same;
        s.migrate.pending = None;
        s.migrate.pending_same = false;
        s.migrate.open = false;
        let message = if same {
            s.i18n.t("migrate.toastSame")
        } else {
            s.i18n
                .t_args("migrate.toast", &[("source", &pending.source_name)])
        };
        s.toast_success(message);
    } else {
        let ui = &mut s.migrate;
        ui.saw_busy |= model.busy || ui.baseline.0 != s.startup.busy_seq;
        if (ui.saw_busy && !model.busy)
            || ui.baseline.1 != s.startup.failure_seq
            || (model.error.is_some() && model.error != ui.baseline.2)
        {
            ui.pending = None;
            ui.pending_same = false;
        }
    }
}
impl MigrateUi {
    pub(crate) fn reject(&mut self, id: u64) -> bool {
        if self.request == id && self.pending.take().is_some() {
            self.pending_same = false;
            true
        } else {
            false
        }
    }
}

/// Open a failed source's page for a browser check or a sign in; asking again can help afterwards.
fn visit(s: &mut State, source_id: &str, verify: Option<&str>) {
    let Some(model) = s.startup.state.clone() else {
        return;
    };
    let Some(source) = crate::browser::by_id(&model, source_id) else {
        return;
    };
    let visit = Visit {
        generation: s.migrate.generation,
        original: current(s),
        source: source_id.to_owned(),
        login: verify.is_none(),
        preview: s.migrate.chosen.as_ref().map(|c| c.novel.url.clone()),
    };
    s.migrate.attempted.insert(source_id.to_owned());
    s.launch_visit(source, verify, false, Some(visit));
}

pub(crate) struct Visit {
    generation: u64,
    original: Option<(String, String)>,
    source: String,
    login: bool,
    preview: Option<String>,
}
impl Visit {
    pub(crate) fn complete(self, s: &mut State, accepted: usize) {
        if !s.migrate.open
            || self.generation != s.migrate.generation
            || self.original != current(s)
            || self.preview.as_deref() != s.migrate.chosen.as_ref().map(|c| c.novel.url.as_str())
            || s.startup.state.as_ref().is_none_or(|m| m.offline)
        {
            return;
        }
        if accepted > 0 {
            if self.login || self.preview.is_none() {
                if self.preview.is_some() {
                    back(s);
                }
                search_again(s, &self.source);
            } else {
                reload(s);
            }
        }
        s.migrate.visited.insert(self.source);
    }
}

// ---------------------------------------------------------------- failure actions

struct Recovery<'a> {
    failure: &'a SourceFailure,
    source: Option<&'a BrowseSource>,
    source_id: String,
    busy: bool,
    offline: bool,
    /// What asking again does for this failure.
    retry: fn(&mut State, &str),
    sign_in: bool,
}

/// Source settings, Try again, Sign in or Verify: each only when it can help.
fn recovery(s: &State, c: &Colors, r: Recovery, key: &str) -> Vec<El> {
    let i = &s.i18n;
    let mut out = Vec::new();
    let check = r.failure.kind == SourceFailureKind::BrowserCheck
        && r.failure.url.is_some()
        && r.failure.site.is_some();
    let login = r
        .sign_in
        .then(|| {
            r.source
                .and_then(|x| x.web.as_ref())
                .and_then(|w| w.login_url.clone())
        })
        .flatten();
    let visit_url = if check { r.failure.url.clone() } else { login };
    let visited = s.migrate.visited.contains(&r.source_id);
    if r.source.is_some_and(|x| x.configurable == Some(true))
        && r.failure.kind != SourceFailureKind::BrowserCheck
    {
        let id = r.source_id.clone();
        out.push(
            ActionButton::Ghost
                .sm()
                .build(c, i.t("browse.sourceSettings"), move |s: &mut State| {
                    s.send(Command::OpenSourceSettings {
                        source_id: id.clone(),
                    })
                })
                .key(format!("{key}-settings")),
        );
    }
    let retry = r.retry;
    let tried = s.migrate.attempted.contains(&r.source_id) && !s.browser_active;
    if visit_url.is_some() && !r.busy && (!check || visited || tried) {
        let id = r.source_id.clone();
        out.push(
            ActionButton::Ghost
                .sm()
                .build(c, i.t("common.tryAgain"), move |s: &mut State| {
                    retry(s, &id)
                })
                .disabled(r.offline)
                .key(format!("{key}-retry")),
        );
    }
    let label = if r.busy {
        i.t("migrate.waiting")
    } else if check {
        i.t("sourceBrowser.verifyInBrowser")
    } else if visit_url.is_some() {
        i.t("webMenu.logIn")
    } else {
        i.t("common.tryAgain")
    };
    let id = r.source_id.clone();
    let disabled = r.offline || r.busy;
    out.push(
        ActionButton::Secondary
            .sm()
            .loading(r.busy)
            .build(
                c,
                label,
                move |s: &mut State, _: &mut Tx| match &visit_url {
                    Some(url) => visit(s, &id, check.then_some(url.as_str())),
                    None => retry(s, &id),
                },
            )
            .disabled(disabled)
            .key(format!("{key}-main")),
    );
    out
}

// ---------------------------------------------------------------- the window

pub fn dialog(
    s: &State,
    model: &ReaderState,
    book: &SavedBook,
    source_name: &str,
    theme: &Theme,
    layer: &mut Vec<El>,
) {
    if !s.migrate.open {
        return;
    }
    let c = &theme.colors;
    let i = &s.i18n;
    let migration = model
        .migration
        .as_ref()
        .filter(|m| m.source_id == book.source_id && m.novel_url == book.novel_url);
    let (title, body, footer) = match &s.migrate.chosen {
        Some(choice) => (
            i.t_args(
                if choice.source_id == book.source_id {
                    "migrate.toSame"
                } else {
                    "migrate.to"
                },
                &[("source", &choice.source_name)],
            ),
            comparison(s, model, book, source_name, migration, choice, theme),
            Some(comparison_footer(s, model, migration, choice, theme)),
        ),
        None => {
            let (body, footer) = search_view(s, model, book, source_name, migration, theme, layer);
            (i.t("detail.migrateToAnother"), body, footer)
        }
    };
    let mut dialog = ModalDialog::new("mg-dialog", title)
        .width(640.)
        .height(640.)
        .open(true)
        .body_scrollable(true)
        .close_label(i.t("common.close"))
        .on_close(close);
    if s.migrate.chosen.is_some() && s.migrate.pending.is_none() {
        dialog = dialog.header_action(
            IconButton::new(&icons::ARROW_LEFT, i.t("common.back"))
                .variant(IconButtonKind::Ghost)
                .mirror_in_rtl(true)
                .key("mg-back")
                .build(c, back),
        );
    }
    if let Some(message) = &s.failure {
        dialog = dialog.child(
            el().px(16.).pt(8.).child(
                StatusBanner::danger()
                    .message(message.clone())
                    .action(ActionButton::Ghost.sm().key("mg-dismiss-error").build(
                        c,
                        i.t("common.close"),
                        State::dismiss_error,
                    ))
                    .build(c, &theme.kit),
            ),
        );
    }
    dialog = dialog.child(body);
    if let Some(footer) = footer {
        dialog = dialog.footer(footer);
    }
    dialog.build(&theme.kit, layer);
}

fn cover_el(c: &Colors, pixels: Option<&Pixels>, w: f32, h: f32) -> El {
    let mut cover = BookCover::new(w, h).radius(radius::CONTROL);
    if let Some(p) = pixels {
        cover = cover.content(el().size(w, h).pixels_fit(p, SurfaceFit::Fill));
    }
    cover.build(c)
}

fn thumb(s: &State, url: Option<&str>, c: &Colors) -> El {
    let content = s
        .book_detail
        .covers
        .pixels(url)
        .map(|pixels| el().size(36., 48.).pixels_fit(pixels, SurfaceFit::Fill));
    CoverThumb::new(content).build(c)
}

fn source_line(c: &Colors, name: &str, extra: Vec<String>) -> El {
    let mut line = row().gap(10.).center_y().child(
        text(name.to_owned())
            .font(META)
            .dir(Direction::Auto)
            .color(c.text_secondary)
            .truncate(),
    );
    for e in extra {
        line = line.child(
            text(e)
                .font(META)
                .dir(Direction::Auto)
                .color(c.text_muted)
                .truncate(),
        );
    }
    line
}

#[allow(clippy::too_many_arguments)]
fn search_view(
    s: &State,
    model: &ReaderState,
    book: &SavedBook,
    source_name: &str,
    migration: Option<&MigrationState>,
    theme: &Theme,
    layer: &mut Vec<El>,
) -> (El, Option<El>) {
    let c = &theme.colors;
    let i = &s.i18n;
    let ui = &s.migrate;
    let offline = model.offline;
    let query = migration.map_or_else(|| book.novel.title.clone(), |m| m.query.clone());
    let candidates: Vec<&BrowseSource> = model
        .sources
        .iter()
        .filter(|x| migration.is_some_and(|m| m.candidates.contains(&x.source_id)))
        .collect();
    let mut extra = Vec::new();
    if book.total_chapters > 0 {
        extra.push(i.t_args(
            "common.chapterCount",
            &[("count", &book.total_chapters.to_string())],
        ));
        extra.push(i.t_args(
            "migrate.readCount",
            &[("count", &book.read_count.to_string())],
        ));
    }
    let mut head = col().key("mg-head").w_full().gap(12.).child(
        row()
            .gap(12.)
            .center_y()
            .child(thumb(s, book.novel.thumbnail_url.as_deref(), c))
            .child(
                col()
                    .min_w(0.)
                    .gap(2.)
                    .child(
                        text(book.novel.title.clone())
                            .font(TextStyle::new(13.5, 600.))
                            .dir(Direction::Auto)
                            .color(c.text_primary)
                            .truncate(),
                    )
                    .child(source_line(c, source_name, extra)),
            ),
    );
    let searching_text = ui.draft.text.trim().to_owned();
    let mut controls = row().gap(8.).center_y().child(
        el().grow(1.).min_w(0.).child(
            SearchInput::field(&ui.draft, &i.t("migrate.searchPlaceholder"))
                .on_edit(|s: &mut State| &mut s.migrate.draft)
                .on_action(|s: &mut State, _: &mut Tx| {
                    let q = s.migrate.draft.text.clone();
                    start(s, q)
                })
                .build(&theme.kit)
                .key("mg-search"),
        ),
    );
    if !searching_text.is_empty() && searching_text != query {
        controls = controls.child(
            ActionButton::Primary
                .md()
                .key("mg-search-go")
                .build(c, i.t("common.search"), move |s: &mut State| {
                    start(s, searching_text.clone())
                })
                .disabled(offline),
        );
    }
    if candidates.len() > 1 {
        let usual: Vec<&BrowseSource> = candidates
            .iter()
            .copied()
            .filter(|x| migration.is_none_or(|m| !m.optional.contains(&x.source_id)))
            .collect();
        let optional: Vec<&BrowseSource> = candidates
            .iter()
            .copied()
            .filter(|x| migration.is_some_and(|m| m.optional.contains(&x.source_id)))
            .collect();
        let shown: Vec<String> = usual.iter().map(|x| x.source_id.clone()).collect();
        let label = if ui.picked.is_empty() {
            i.t("library.allSources")
        } else {
            i.t_args(
                "migrate.sourceCount",
                &[("count", &ui.picked.len().to_string())],
            )
        };
        let mut menu = Menu::new("mg-sources-menu")
            .label(label.clone())
            .trigger(
                ActionButton::Control
                    .md()
                    .trailing_icon(&icons::CHEVRON_DOWN)
                    .key("mg-sources")
                    .build(c, label, |s: &mut State| s.migrate.picker_open = true),
            )
            .open(ui.picker_open)
            .placement(Placement::BottomEnd)
            .on_close(|s: &mut State| s.migrate.picker_open = false)
            .item(
                MenuItem::new(i.t("library.allSources"))
                    .key("mg-src-all")
                    .checked(ui.picked.is_empty())
                    .on_select(|s: &mut State| pick(s, Vec::new())),
            )
            .separator();
        for x in usual {
            let id = x.source_id.clone();
            let shown = shown.clone();
            menu = menu.item(
                MenuItem::new(x.name.clone())
                    .key(format!("mg-src-{}", x.source_id))
                    .checked(ui.picked.contains(&x.source_id))
                    .on_select(move |s: &mut State| {
                        let next = toggle_picked(&s.migrate.picked, &id, &shown);
                        pick(s, next)
                    }),
            );
        }
        if !optional.is_empty() {
            menu = menu.separator().group_label(i.t("migrate.onlyWhenPicked"));
            for x in optional {
                let id = x.source_id.clone();
                let shown = shown.clone();
                menu = menu.item(
                    MenuItem::new(x.name.clone())
                        .key(format!("mg-src-{}", x.source_id))
                        .checked(ui.picked.contains(&x.source_id))
                        .on_select(move |s: &mut State| {
                            let next = toggle_picked(&s.migrate.picked, &id, &shown);
                            pick(s, next)
                        }),
                );
            }
        }
        controls = controls.child(menu.build(&theme.kit, layer));
    }
    head = head.child(controls);
    let titles = other_titles(book, &[], &query);
    if !titles.is_empty() {
        let mut suggestions = row()
            .key("mg-suggestions")
            .w_full()
            .gap(6.)
            .flex_wrap()
            .center_y()
            .child(
                text(i.t("migrate.otherTitles"))
                    .font(META)
                    .color(c.text_secondary),
            );
        for (index, title) in titles.iter().take(3).cloned().enumerate() {
            let search = title.clone();
            suggestions = suggestions.child(
                FilterChip::new(title)
                    .key(format!("mg-suggestion-{index}"))
                    .build(c, move |s: &mut State| {
                        if offline {
                            return;
                        }
                        start(s, search.clone());
                    }),
            );
        }
        head = head.child(suggestions);
    }

    let mut list = col().key("mg-matches").w_full().gap(2.).pt(12.);
    let picked_matches =
        migration.map(|m| matches(m, &ui.picked, (&book.source_id, &book.novel_url)));
    let sum = migration.map(|m| summary(m, &ui.picked));
    if migration.is_some_and(|m| m.candidates.is_empty()) {
        list = list.child(
            EmptyState::new(&icons::SEARCH_X, c, i.t("migrate.noSources"))
                .build(c)
                .key("mg-no-sources"),
        );
    } else if let Some(found) = picked_matches.filter(|f| !f.is_empty()) {
        let count = found.len();
        let range = result_range(ui.result_page, count);
        if count > MATCHES_PER_PAGE {
            let page = range.start / MATCHES_PER_PAGE;
            let pages = count.div_ceil(MATCHES_PER_PAGE);
            list = list.child(
                row()
                    .w_full()
                    .center_y()
                    .gap(8.)
                    .child(
                        ActionButton::Ghost
                            .sm()
                            .key("mg-prev-page")
                            .build(c, i.t("common.back"), move |s: &mut State| {
                                show_results(s, page.saturating_sub(1))
                            })
                            .disabled(page == 0),
                    )
                    .child(
                        text(i.t_args(
                            "reader.pagePosition",
                            &[
                                ("current", &(page + 1).to_string()),
                                ("total", &pages.to_string()),
                            ],
                        ))
                        .font(BODY)
                        .color(c.text_primary),
                    )
                    .child(
                        ActionButton::Ghost
                            .sm()
                            .key("mg-next-page")
                            .build(c, i.t("common.next"), move |s: &mut State| {
                                show_results(s, page + 1)
                            })
                            .disabled(page + 1 >= pages),
                    ),
            );
        }
        for m in found.into_iter().skip(range.start).take(range.len()) {
            let key = format!("mg-match-{}-{}", m.source_id, m.novel.url);
            let mut row = ListRow::new(m.novel.title.clone())
                .key(key)
                .leading(thumb(s, m.novel.thumbnail_url.as_deref(), c))
                .subtitle(m.source_name.clone())
                .height(56.);
            if let Some(author) = m.novel.author.clone().filter(|a| !a.is_empty()) {
                row = row.trailing(
                    text(author)
                        .font(META)
                        .dir(Direction::Auto)
                        .color(c.text_secondary)
                        .max_w(180.)
                        .truncate(),
                );
            }
            if !m.novel.lang.is_empty()
                && m.novel.lang != book.novel.lang
                && !matches!(m.novel.lang.as_str(), "all" | "other" | "multi")
            {
                row = row.trailing(
                    text(super::browse::language(s, &m.novel.lang))
                        .font(META)
                        .color(c.text_muted),
                );
            }
            row = row.trailing(
                icon(&icons::CHEVRON_RIGHT, 16.)
                    .mirror_in_rtl()
                    .color(c.text_muted)
                    .a11y_hidden(),
            );
            let choice = m.clone();
            let built = row
                .build_button(c, move |s: &mut State| {
                    if !offline {
                        choose(s, choice.clone());
                    }
                })
                .focus_within_ring(2., 1., c.focus_ring);
            list = list.child(if offline { built.opacity(0.5) } else { built });
        }
    } else if sum.as_ref().is_none_or(|x| x.waiting > 0) {
        list = list.child(
            row()
                .key("mg-loading")
                .w_full()
                .py(24.)
                .gap(10.)
                .center_y()
                .child(
                    icon(&icons::LOADER, 18.)
                        .color(c.text_muted)
                        .looping(LoopSpec::rotation(0.9))
                        .a11y_hidden(),
                )
                .child(text(i.t("common.loading")).font(META).color(c.text_muted)),
        );
    } else {
        let mut empty = EmptyState::new(&icons::SEARCH_X, c, i.t("reader.noMatches"))
            .detail(i.t("migrate.noMatchesHint"));
        if let Some(next) = titles.first().cloned() {
            empty = empty.actions(
                ActionButton::Primary
                    .md()
                    .key("mg-next-title")
                    .build(
                        c,
                        i.t_args("migrate.searchFor", &[("title", &next)]),
                        move |s: &mut State| start(s, next.clone()),
                    )
                    .disabled(offline),
            );
        }
        list = list.child(empty.build(c).key("mg-no-matches"));
    }
    let footer = migration
        .zip(sum)
        .and_then(|(m, sum)| sources_footer(s, model, m, &sum, theme));
    (
        col().w_full().px(16.).py(8.).child(head).child(list),
        footer,
    )
}

fn show_results(s: &mut State, page: usize) {
    s.migrate.result_page = page;
    if let Some(model) = s.startup.state.clone()
        && let Some(book) = &model.book
    {
        super::book_detail::refresh_covers(s, &model, book);
    }
}

fn pick(s: &mut State, next: Vec<String>) {
    s.migrate.picked = next;
    s.migrate.picker_open = false;
    show_results(s, 0);
    let missing = migration(s)
        .map(|m| unsearched(m, &s.migrate.picked))
        .unwrap_or_default();
    if !missing.is_empty() && !s.startup.state.as_ref().is_some_and(|m| m.offline) {
        s.send(Command::SearchMigrationSources {
            source_ids: missing,
        });
    }
}

/// One quiet line for the sources that gave nothing; opened, it lists each failed source with what helps.
fn sources_footer(
    s: &State,
    model: &ReaderState,
    m: &MigrationState,
    sum: &Summary,
    theme: &Theme,
) -> Option<El> {
    let c = &theme.colors;
    let i = &s.i18n;
    if sum.waiting > 0 {
        return Some(
            row().w_full().px(16.).h(40.).center_y().child(
                text(i.t_args("migrate.searching", &[("count", &sum.waiting.to_string())]))
                    .key("mg-searching")
                    .font(META)
                    .color(c.text_muted),
            ),
        );
    }
    if sum.failed.is_empty() && sum.empty.is_empty() {
        return None;
    }
    let open = s.migrate.sources_open;
    let summary_text = if sum.failed.is_empty() {
        i.t_args(
            "migrate.emptySources",
            &[("count", &sum.empty.len().to_string())],
        )
    } else {
        i.t_args(
            "migrate.failedSources",
            &[("count", &sum.failed.len().to_string())],
        )
    };
    let mut panel = col()
        .key("mg-sources-panel")
        .w_full()
        .px(16.)
        .py(4.)
        .gap(8.);
    if open {
        let mut details = col().w_full().gap(2.);
        for r in &sum.failed {
            let failure = r.failure.as_ref()?;
            let source = model.sources.iter().find(|x| x.source_id == r.source_id);
            let again = m.searching.contains(&r.source_id);
            let visited = s.migrate.visited.contains(&r.source_id);
            let status = if again {
                i.t("migrate.searchingAgain")
            } else {
                failure_text(s, failure, visited)
            };
            let actions = recovery(
                s,
                c,
                Recovery {
                    failure,
                    source,
                    source_id: r.source_id.clone(),
                    busy: again,
                    offline: model.offline,
                    retry: search_again as fn(&mut State, &str),
                    sign_in: true,
                },
                &format!("mg-fail-{}", r.source_id),
            );
            let built = ListRow::new(r.name.clone())
                .key(format!("mg-fail-{}", r.source_id))
                .leading(icon(&icons::ALERT_CIRCLE, 16.).color(c.warn).a11y_hidden())
                .subtitle(status)
                .height(48.)
                .trailing(row().gap(6.).center_y().flex_wrap().children(actions))
                .build(c);
            details = details.child(built);
        }
        if !sum.empty.is_empty() {
            let names = sum
                .empty
                .iter()
                .map(|r| r.name.clone())
                .collect::<Vec<_>>()
                .join(", ");
            details = details.child(
                text(i.t_args("migrate.noMatchesIn", &[("sources", &names)]))
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
            );
        }
        panel = panel.child(details);
    }
    let face = row()
        .h(28.)
        .px(6.)
        .gap(6.)
        .center_y()
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.focus_ring)
        .child(
            text(summary_text.clone())
                .font(META)
                .color(c.text_secondary),
        )
        .child(
            icon(
                if open {
                    &icons::CHEVRON_UP
                } else {
                    &icons::CHEVRON_DOWN
                },
                14.,
            )
            .color(c.text_muted)
            .a11y_hidden(),
        );
    let toggle = rune_headless::Button::new(face)
        .label(summary_text)
        .expanded(open)
        .on_press(|s: &mut State| s.migrate.sources_open = !s.migrate.sources_open)
        .build()
        .key("mg-sources-toggle");
    panel = panel.child(toggle);
    Some(panel)
}

// ---------------------------------------------------------------- comparison

fn copy_head(
    s: &State,
    c: &Colors,
    label: String,
    novel_cover: Option<&str>,
    title: String,
    source: Option<String>,
) -> El {
    let mut info = col()
        .grow(1.)
        .min_w(0.)
        .gap(2.)
        .child(text(label).font(META).color(c.text_muted))
        .child(
            text(title)
                .font(TextStyle::new(13.5, 600.))
                .dir(Direction::Auto)
                .color(c.text_primary)
                .max_lines(3)
                .wrap(),
        );
    if let Some(source) = source {
        info = info.child(
            text(source)
                .font(META)
                .dir(Direction::Auto)
                .color(c.text_secondary)
                .truncate(),
        );
    }
    row()
        .grow(1.)
        .flex_basis(0.)
        .min_w(0.)
        .gap(10.)
        .child(cover_el(
            c,
            s.book_detail.covers.pixels(novel_cover),
            70.,
            104.,
        ))
        .child(info)
}

fn grid_row(c: &Colors, key: &str, label: String, current: El, next: El) -> El {
    row()
        .key(key.to_owned())
        .w_full()
        .gap(12.)
        .py(6.)
        .child(text(label).font(META).color(c.text_muted).w(104.))
        .child(el().grow(1.).flex_basis(0.).min_w(0.).child(current))
        .child(el().grow(1.).flex_basis(0.).min_w(0.).child(next))
}

fn value(c: &Colors, v: impl Into<String>) -> El {
    text(v.into())
        .font(BODY)
        .dir(Direction::Auto)
        .color(c.text_primary)
        .wrap()
}

fn difference(c: &Colors, v: String, note: Option<String>, warn: bool) -> El {
    let mut line = row()
        .gap(8.)
        .flex_wrap()
        .child(text(v).font(BODY).color(c.text_primary));
    if let Some(note) = note {
        line = line.child(
            text(note)
                .font(BODY)
                .color(if warn { c.warn } else { c.text_muted }),
        );
    }
    line
}

fn updated(s: &State, at: Option<i64>) -> String {
    at.filter(|v| *v > 0)
        .map(|ms| date_label(&s.i18n, ms))
        .unwrap_or_else(|| s.i18n.t("detail.unknown"))
}

fn comparison(
    s: &State,
    model: &ReaderState,
    book: &SavedBook,
    source_name: &str,
    migration: Option<&MigrationState>,
    choice: &Match,
    theme: &Theme,
) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let preview = preview_of(migration, choice);
    let failure = migration.and_then(|m| m.preview_failure.as_ref());
    let same_source = choice.source_id == book.source_id;
    let unknown = preview.is_some_and(|p| p.needs_download);
    let target = preview.map_or(&choice.novel, |p| &p.target_novel);
    let o = s.migrate.options;
    let source_info = model.sources.iter().find(|x| x.source_id == book.source_id);
    let target_info = model
        .sources
        .iter()
        .find(|x| x.source_id == choice.source_id);
    let source_is_book = source_info.is_some_and(|x| x.epub == Some(true));
    let match_is_book = target_info.is_some_and(|x| x.epub == Some(true));
    let skeleton = || el().w(80.).h(14.).radius(4.).fill(c.bg_surface_hover);

    let mut grid = col().key("mg-compare").w_full().gap(0.).child(
        row()
            .w_full()
            .gap(12.)
            .pb(12.)
            .children((failure.is_none()).then(|| el().w(104.)))
            .child(copy_head(
                s,
                c,
                i.t("migrate.current"),
                book.novel.thumbnail_url.as_deref(),
                book.novel.title.clone(),
                (!same_source).then(|| source_name.to_owned()),
            ))
            .child(copy_head(
                s,
                c,
                i.t("migrate.new"),
                target.thumbnail_url.as_deref(),
                target.title.clone(),
                (!same_source).then(|| choice.source_name.clone()),
            )),
    );
    if failure.is_none() {
        let gap = preview
            .filter(|_| !unknown)
            .map_or(0, |p| p.target_chapter_count - book.total_chapters);
        let lost = preview
            .filter(|_| !unknown)
            .map_or(0, |p| p.source_read_count - p.matched_read_count);
        let next = preview.map(|p| {
            if o.chapters {
                p.target_next_chapter.clone()
            } else {
                p.target_first_chapter.clone()
            }
        });
        let resume = book
            .chapters
            .as_ref()
            .and_then(|ch| {
                ch.iter()
                    .find(|x| Some(&x.url) == book.resume_chapter_url.as_ref())
            })
            .map(|x| x.name.clone());
        grid = grid.child(grid_row(
            c,
            "mg-row-chapters",
            i.t("detail.chapters"),
            value(
                c,
                if source_is_book && book.total_chapters == 0 {
                    "–".to_owned()
                } else {
                    book.total_chapters.to_string()
                },
            ),
            match preview {
                _ if unknown => text(i.t("migrate.afterDownload"))
                    .font(BODY)
                    .color(c.text_muted),
                Some(p) => {
                    let note = (gap != 0).then(|| {
                        i.t_args(
                            if gap > 0 {
                                "migrate.more"
                            } else {
                                "migrate.fewer"
                            },
                            &[("count", &gap.abs().to_string())],
                        )
                    });
                    difference(c, p.target_chapter_count.to_string(), note, gap < 0)
                }
                None => skeleton(),
            },
        ));
        if !(source_is_book && match_is_book) {
            grid = grid.child(grid_row(
                c,
                "mg-row-updated",
                i.t("updates.lastUpdated"),
                preview.map_or_else(skeleton, |p| value(c, updated(s, p.source_updated_at))),
                preview.map_or_else(skeleton, |p| value(c, updated(s, p.target_updated_at))),
            ));
        }
        grid = grid.child(grid_row(
            c,
            "mg-row-read",
            i.t("detail.chapterRead"),
            value(c, book.read_count.to_string()),
            match preview {
                _ if unknown => value(c, "–"),
                Some(p) if o.chapters => difference(
                    c,
                    p.matched_read_count.to_string(),
                    (lost > 0).then(|| i.t_args("migrate.lost", &[("count", &lost.to_string())])),
                    true,
                ),
                Some(_) => value(c, "0"),
                None => skeleton(),
            },
        ));
        grid = grid.child(grid_row(
            c,
            "mg-row-next",
            i.t("migrate.nextToRead"),
            value(
                c,
                preview
                    .and_then(|p| p.source_next_chapter.clone())
                    .or(resume)
                    .unwrap_or_else(|| "–".into()),
            ),
            match next {
                Some(n) => value(c, n.unwrap_or_else(|| "–".into())),
                None => skeleton(),
            },
        ));
        if source_is_book || match_is_book {
            grid = grid
                .child(grid_row(
                    c,
                    "mg-row-author",
                    i.t("detail.fieldAuthor"),
                    value(c, book.novel.author.clone().unwrap_or_else(|| "–".into())),
                    value(c, target.author.clone().unwrap_or_else(|| "–".into())),
                ))
                .child(grid_row(
                    c,
                    "mg-row-language",
                    i.t("nu.factLanguage"),
                    value(c, super::browse::language(s, &book.novel.lang)),
                    value(c, super::browse::language(s, &target.lang)),
                ));
        }
    }
    let mut body = col().w_full().px(16.).py(8.).gap(16.).child(grid);
    if let Some(failure) = failure {
        let visited = s.migrate.visited.contains(&choice.source_id);
        let busy = migration.is_some_and(|m| m.preview_loading);
        let mut actions = recovery(
            s,
            c,
            Recovery {
                failure,
                source: target_info,
                source_id: choice.source_id.clone(),
                busy,
                offline: model.offline,
                retry: (|s, _| reload(s)) as fn(&mut State, &str),
                sign_in: failure.kind == SourceFailureKind::Failed,
            },
            "mg-recover",
        );
        if failure.kind != SourceFailureKind::BrowserCheck {
            let id = choice.source_id.clone();
            actions.push(
                ActionButton::Secondary
                    .sm()
                    .key("mg-search-again")
                    .build(c, i.t("migrate.searchAgain"), move |s: &mut State| {
                        back(s);
                        search_again(s, &id);
                    })
                    .disabled(model.offline || busy || s.browser_active),
            );
        }
        body = body.child(
            StatusBanner::danger()
                .key("mg-failure")
                .title(i.t(if unknown {
                    "migrate.downloadFailed"
                } else {
                    "migrate.loadFailed"
                }))
                .message(failure_text(s, failure, visited))
                .action(row().gap(6.).flex_wrap().justify_end().children(actions))
                .build(c, &theme.kit),
        );
    }
    if preview.is_some_and(|p| p.names_differ) {
        body = body.child(
            StatusBanner::warn()
                .key("mg-warning")
                .message(i.t("migrate.namesDiffer"))
                .build(c, &theme.kit),
        );
    }
    if failure.is_none() {
        let hidden = model
            .categories
            .iter()
            .any(|x| Some(x.id) == book.category_id && x.is_hidden);
        let check =
            |key: &str, label: String, on: bool, disabled: bool, toggle: fn(&mut Options)| {
                CheckboxRow::new(label, on)
                    .disabled(disabled)
                    .key(key.to_owned())
                    .build(c, move |s: &mut State| {
                        if !disabled {
                            toggle(&mut s.migrate.options)
                        }
                    })
            };
        let carry = col()
            .grow(1.)
            .flex_basis(0.)
            .gap(2.)
            .child(
                text(i.t("migrate.carryOver"))
                    .font(TextStyle::new(12.5, 650.))
                    .color(c.text_secondary)
                    .role("heading"),
            )
            .child(check(
                "mg-opt-chapters",
                i.t("migrate.carryRead"),
                o.chapters,
                false,
                |o| o.chapters = !o.chapters,
            ))
            .child(check(
                "mg-opt-category",
                i.t("detail.category"),
                o.category || hidden,
                hidden,
                |o| o.category = !o.category,
            ))
            .child(check(
                "mg-opt-details",
                i.t("migrate.carryDetails"),
                o.details,
                false,
                |o| o.details = !o.details,
            ));
        let mut old = col()
            .grow(1.)
            .flex_basis(0.)
            .gap(2.)
            .child(
                text(if same_source {
                    i.t("migrate.currentCopy")
                } else {
                    i.t_args("migrate.oldCopy", &[("source", source_name)])
                })
                .font(TextStyle::new(12.5, 650.))
                .color(c.text_secondary)
                .truncate()
                .role("heading"),
            )
            .child(check(
                "mg-opt-remove",
                i.t("library.removeFromLibrary"),
                o.remove_original,
                false,
                |o| o.remove_original = !o.remove_original,
            ));
        if book.downloaded_count > 0 {
            old = old.child(check(
                "mg-opt-downloads",
                i.t_args(
                    "migrate.deleteDownloads",
                    &[("count", &book.downloaded_count.to_string())],
                ),
                o.delete_downloads,
                false,
                |o| o.delete_downloads = !o.delete_downloads,
            ));
        }
        body = body.child(
            row()
                .w_full()
                .gap(24.)
                .pt(12.)
                .border_sides([1., 0., 0., 0.], c.border_hairline)
                .child(carry)
                .child(old),
        );
    }
    body
}

fn comparison_footer(
    s: &State,
    model: &ReaderState,
    migration: Option<&MigrationState>,
    choice: &Match,
    theme: &Theme,
) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let preview = preview_of(migration, choice);
    let failure = migration.is_some_and(|m| m.preview_failure.is_some());
    let confirming = model.busy || s.migrate.pending.is_some();
    let needs_download = preview.is_some_and(|p| p.needs_download);
    let downloading = needs_download && migration.is_some_and(|m| m.preview_loading);
    let enabled = !(confirming
        || preview.is_none()
        || downloading
        || failure
        || (needs_download && model.offline));
    let label = i.t(if needs_download {
        "migrate.download"
    } else {
        "migrate.action"
    });
    row().w_full().padding(16.).justify_end().child(
        ActionButton::Primary
            .loading(confirming || downloading)
            .disabled(!enabled)
            .build(c, label, move |s: &mut State| {
                if !enabled {
                    return;
                }
                if needs_download {
                    s.send(Command::DownloadMigrationTarget)
                } else {
                    confirm(s)
                }
            })
            .key("mg-confirm"),
    )
}

/// Synthetic state for the headless captures: a failed comparison that offers every way out.
pub fn scene_recovery(model: &mut ReaderState, ui: &mut MigrateUi) {
    use grimoire_core::{MigrationResult, SourceWeb};
    let book = model.book.clone().unwrap_or_default();
    let target = Novel {
        url: "/treasure-island-annotated".into(),
        title: "Treasure Island (Annotated Edition)".into(),
        lang: "en".into(),
        author: Some("Robert Louis Stevenson".into()),
        ..Default::default()
    };
    model.sources.push(BrowseSource {
        source_id: "2002".into(),
        name: "Harbour Reads".into(),
        lang: "en".into(),
        configurable: Some(true),
        web: Some(SourceWeb {
            base_url: "https://harbour.example".into(),
            site: "harbour.example".into(),
            login_url: Some("https://harbour.example/login".into()),
            ..Default::default()
        }),
        ..Default::default()
    });
    model.migration = Some(MigrationState {
        source_id: book.source_id.clone(),
        novel_url: book.novel_url.clone(),
        query: book.novel.title.clone(),
        candidates: vec!["1001".into(), "2002".into()],
        results: vec![MigrationResult {
            source_id: "2002".into(),
            name: "Harbour Reads".into(),
            novels: vec![target.clone()],
            failure: None,
        }],
        preview_failure: Some(SourceFailure {
            kind: SourceFailureKind::Failed,
            detail: Some("Book redirected away. Open Harbour Reads and sign in.".into()),
            ..Default::default()
        }),
        ..Default::default()
    });
    ui.open = true;
    ui.chosen = Some(Match {
        source_id: "2002".into(),
        source_name: "Harbour Reads".into(),
        novel: target,
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use grimoire_core::MigrationResult;

    fn novel(url: &str) -> Novel {
        Novel {
            url: url.into(),
            title: url.into(),
            ..Default::default()
        }
    }
    fn state() -> MigrationState {
        MigrationState {
            candidates: vec!["1".into(), "2".into(), "3".into()],
            optional: vec!["3".into()],
            searching: vec!["2".into()],
            results: vec![
                MigrationResult {
                    source_id: "1".into(),
                    name: "Treasure Island Library".into(),
                    novels: vec![novel("/same"), novel("/other")],
                    failure: None,
                },
                MigrationResult {
                    source_id: "3".into(),
                    name: "Optional".into(),
                    novels: vec![novel("/x")],
                    failure: None,
                },
            ],
            ..Default::default()
        }
    }

    #[test]
    fn decline_busy_failure_then_success_preserve_options() {
        let mut s = State::default();
        crate::views::book_detail::scene_migrate_recovery(&mut s);
        s.migrate.options.category = false;
        confirm(&mut s);
        let first = s.migrate.request;
        assert!(s.migrate.reject(first));
        confirm(&mut s);
        assert!(!s.migrate.reject(first));
        let mut model = (**s.startup.state.as_ref().unwrap()).clone();
        model.busy = true;
        on_state(&mut s, &model);
        assert!(s.migrate.pending.is_some());
        model.busy = false;
        model.error = Some("failed".into());
        on_state(&mut s, &model);
        assert!(s.migrate.pending.is_none() && s.migrate.open && !s.migrate.options.category);
        confirm(&mut s);
        let target = s.migrate.chosen.as_ref().unwrap();
        let b = model.book.as_mut().unwrap();
        b.source_id.clone_from(&target.source_id);
        b.novel_url.clone_from(&target.novel.url);
        on_state(&mut s, &model);
        assert!(!s.migrate.open && s.migrate.pending.is_none());
    }
    #[test]
    fn login_refreshes_search_only_in_the_originating_migration() {
        let mut s = State::default();
        crate::views::book_detail::scene_migrate_recovery(&mut s);
        let visit = |s: &State| Visit {
            generation: s.migrate.generation,
            original: current(s),
            source: "2002".into(),
            login: true,
            preview: s.migrate.chosen.as_ref().map(|v| v.novel.url.clone()),
        };
        visit(&s).complete(&mut s, 0);
        assert!(s.migrate.chosen.is_some());
        let old = visit(&s);
        s.migrate.generation += 1;
        old.complete(&mut s, 1);
        assert!(s.migrate.chosen.is_some());
        let mut verify = visit(&s);
        verify.login = false;
        verify.complete(&mut s, 2);
        assert!(s.migrate.chosen.is_some());
        visit(&s).complete(&mut s, 2);
        assert!(s.migrate.chosen.is_none());
        assert!(s.migrate.visited.contains("2002"));
    }

    #[test]
    fn current_source_stays_but_the_exact_book_goes() {
        let m = state();
        let found = matches(&m, &[], ("1", "/same"));
        assert_eq!(
            found
                .iter()
                .map(|x| x.novel.url.as_str())
                .collect::<Vec<_>>(),
            ["/other"]
        );
        let another_source = matches(&m, &[], ("9", "/same"));
        assert_eq!(another_source.len(), 2);
        let same_url_elsewhere = matches(&m, &[], ("9", "/other"));
        assert!(same_url_elsewhere.iter().any(|x| x.novel.url == "/same"));
    }

    #[test]
    fn optional_sources_show_only_when_picked() {
        let m = state();
        assert!(
            matches(&m, &[], ("0", ""))
                .iter()
                .all(|x| x.source_id != "3")
        );
        assert_eq!(matches(&m, &["3".into()], ("0", "")).len(), 1);
        assert_eq!(unsearched(&m, &[]), Vec::<String>::new());
        assert_eq!(
            unsearched(&m, &["3".into(), "2".into()]),
            Vec::<String>::new()
        );
        let mut fresh = state();
        fresh.results.clear();
        fresh.searching.clear();
        assert_eq!(unsearched(&fresh, &[]), ["1", "2"]);
        assert_eq!(summary(&state(), &[]).waiting, 1);
    }

    #[test]
    fn picking_everything_shown_is_picking_none() {
        let shown = vec!["1".to_owned(), "2".to_owned()];
        assert_eq!(toggle_picked(&[], "1", &shown), ["1"]);
        assert!(toggle_picked(&["1".into()], "2", &shown).is_empty());
        assert!(toggle_picked(&["1".into()], "1", &shown).is_empty());
    }

    #[test]
    fn titles_skip_the_query_and_repeats() {
        let mut book = SavedBook::default();
        book.novel.title = "Treasure Island".into();
        book.source_novel.title = "treasure island".into();
        let names = vec!["Kidnapped".to_owned(), "KIDNAPPED".to_owned()];
        assert_eq!(
            other_titles(&book, &names, "Kidnapped"),
            ["Treasure Island"]
        );
    }

    #[test]
    fn recovery_offers_settings_retry_and_sign_in() {
        use rune::Env;
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| super::super::book_detail::scene_migrate_recovery(s));
        rt.frame(0.);
        for key in [
            "mg-recover-settings",
            "mg-recover-retry",
            "mg-search-again",
            "mg-recover-main",
            "mg-confirm",
            "mg-back",
        ] {
            assert!(rt.find(key).is_some(), "missing {key}");
        }
        assert!(
            rt.find("mg-row-chapters").is_none(),
            "a failed comparison has no rows"
        );
    }
}
