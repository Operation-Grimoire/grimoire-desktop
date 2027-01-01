//! Installed sources, global search and a single source's catalog.
use super::*;
use grimoire_core::{
    BrowseFiltersStatus, BrowseMode, BrowseSource, FilterEntry, FilterInput, FilterKind,
    FilterState, Novel, SortValue, SourceSettingType, SourceSettingsPanel,
};
use grimoire_theme::components::{
    ActionButton, ActionSize, Badge, BadgeTone, BookCard, BookCover, CheckboxRow, ConfirmDialog,
    CoverOverlayBadge, CoverThumb, DayGroupHeader, EmptyState, FilterChip, FilterChipState,
    FiltersButton, IconButton, IconButtonKind, OptionSelect, PageColumn, PageHeader, PageToolbar,
    SearchInput, SegmentedTabs, Sheet, StatusBanner, Switch,
};
use grimoire_theme::{BODY, Colors, META, TITLE, Theme, icons, radius, space};
use rune::{
    Color, Direction, El, Icon, LoopSpec, Pixels, ScrollSpec, SurfaceFit, TextEdit, TextStyle, Tx,
    col, el, icon, row, text,
    rune_json::{self, Value, json},
};
use rune_headless::Button as HeadlessButton;
use rune_kit::{Field, Menu, MenuItem, Placement, TextInput};
use std::{
    collections::{BTreeSet, HashMap, HashSet, VecDeque},
    fs,
    hash::{DefaultHasher, Hash, Hasher},
    path::{Path, PathBuf},
};

const HISTORY_LIMIT: usize = 200;

fn multi(code: &str) -> bool {
    matches!(
        code.trim().to_lowercase().as_str(),
        "" | "multi" | "all" | "mul" | "und" | "xx"
    )
}

/// Sidecar failures occasionally carry JVM exception text. Keep human explanations, localize internals.
fn has_internal_error_text(raw: &str) -> bool {
    let lower = raw.to_lowercase();
    if [
        "lock poisoned",
        "failed to write to sidecar",
        "unknown sidecar error",
        "unknown method:",
        "jsonobject[",
        "jsonarray[",
    ]
    .iter()
    .any(|pattern| lower.contains(pattern))
    {
        return true;
    }
    if lower.contains("\tat ") || lower.contains(" at java.") {
        return true;
    }
    let cleaned: String = raw
        .chars()
        .map(|ch| {
            if ch.is_ascii_alphanumeric() || ch == '_' || ch == '$' || ch == '.' {
                ch
            } else {
                ' '
            }
        })
        .collect();
    for word in cleaned.split_whitespace() {
        let last = word.rsplit('.').next().unwrap_or(word);
        let starts_upper = last.chars().next().is_some_and(|ch| ch.is_ascii_uppercase());
        if starts_upper
            && last.len() > 5
            && (last.ends_with("Exception") || last.ends_with("Error"))
        {
            return true;
        }
        // Qualified JVM class names (`java.io.IOException`) never name a user-facing problem.
        if word.contains('.')
            && word.chars().next().is_some_and(|ch| ch.is_ascii_lowercase())
            && last.chars().next().is_some_and(|ch| ch.is_ascii_uppercase())
            && last.len() > 3
        {
            return true;
        }
    }
    false
}

fn user_message(s: &State, raw: &str) -> String {
    let raw = raw.trim();
    if raw.is_empty() {
        s.i18n.t("errors.generic")
    } else if has_internal_error_text(raw) {
        s.i18n.t("errors.actionFailed")
    } else {
        raw.to_owned()
    }
}

type SourceBrowser = Box<dyn Fn(&BrowseSource, &mut Tx) + Send + Sync>;

#[derive(Default)]
pub(crate) struct Browse {
    global: TextEdit,
    catalog: TextEdit,
    source: Option<String>,
    modes: Vec<BrowseMode>,
    pinned_only: bool,
    list: bool,
    pins: BTreeSet<String>,
    languages: BTreeSet<String>,
    groups_open: BTreeSet<String>,
    tile_menu: Option<String>,
    cookies: Option<String>,
    quick_open: bool,
    pub(super) recent: Vec<Recent>,
    current: Option<String>,
    expanded: bool,
    private_visit: Option<String>,
    storage: Option<PathBuf>,
    generation: u64,
    pub(super) images: VecDeque<(String, Pixels)>,
    loading: HashSet<String>,
    remote: bool,
    filters: Option<Filters>,
    settings: Settings,
    browser: Option<SourceBrowser>,
}

impl State {
    /// The platform host can supply its session-aware source browser here.
    pub fn set_source_browser(
        &mut self,
        launch: impl Fn(&BrowseSource, &mut Tx) + Send + Sync + 'static,
    ) {
        self.browse.browser = Some(Box::new(launch));
    }
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct Recent {
    pub(super) source: String,
    pub(super) url: String,
    pub(super) title: String,
    pub(super) cover: Option<String>,
    pub(super) at: i64,
}

impl Recent {
    pub(super) fn key(&self) -> String {
        format!("{}:{}", self.source, self.url)
    }
    fn read(v: &Value) -> Option<Self> {
        let field = |k| v.get(k)?.as_str().map(str::to_owned);
        Some(Self {
            source: field("source")?,
            url: field("url")?,
            title: field("title")?,
            cover: field("cover"),
            at: v.get("at").and_then(Value::as_i64).unwrap_or_default(),
        })
    }
}

fn strings(value: &Value, name: &str) -> BTreeSet<String> {
    value
        .get(name)
        .and_then(Value::as_array)
        .unwrap_or_default()
        .iter()
        .filter_map(Value::as_str)
        .map(str::to_owned)
        .collect()
}

impl Browse {
    pub(crate) fn blocking(&self) -> bool {
        self.filters.is_some()
    }
    pub(crate) fn reset_account(&mut self) {
        let browser = self.browser.take();
        *self = Self {
            browser,
            ..Default::default()
        };
    }
    pub(super) fn load(&mut self, dir: PathBuf) {
        let file = dir.join("browse.json");
        // The previous writer could leave a copy after an interrupted write.
        let _ = fs::remove_file(dir.join("browse.json.tmp"));
        self.storage = Some(dir);
        self.recent.clear();
        self.languages.clear();
        self.pins.clear();
        self.list = false;
        let Some(data) = fs::read_to_string(file)
            .ok()
            .and_then(|s| rune_json::parse_owned(&s).ok())
        else {
            return;
        };
        self.pins = strings(&data, "pins");
        self.languages = normalized_languages(strings(&data, "languages").iter());
        self.list = data.get("list").and_then(Value::as_bool).unwrap_or(false);
        self.recent = data
            .get("recent")
            .and_then(Value::as_array)
            .unwrap_or_default()
            .iter()
            .filter_map(Recent::read)
            .take(HISTORY_LIMIT)
            .collect();
        self.prune();
    }

    fn save(&self) -> bool {
        let Some(dir) = &self.storage else {
            return true;
        };
        let array =
            |set: &BTreeSet<String>| Value::Array(set.iter().cloned().map(Value::from).collect());
        let recent = Value::Array(self.recent.iter().map(|r| json!({
            "at": r.at, "source": r.source.as_str(), "url": r.url.as_str(), "title": r.title.as_str(),
            "cover": r.cover.as_deref().map(Value::from).unwrap_or(Value::Null)
        })).collect());
        let data = json!({"pins": array(&self.pins), "languages": array(&self.languages), "list": self.list, "recent":recent});
        use std::io::Write;
        if let Ok(bytes) = rune_json::to_vec(&data)
            && let Ok(mut temp) = tempfile::NamedTempFile::new_in(dir)
            && temp.write_all(&bytes).is_ok()
            && temp.persist(dir.join("browse.json")).is_ok()
        {
            self.prune();
            return true;
        }
        false
    }

    pub(super) fn retain_visits(&mut self, keep: impl Fn(&Recent) -> bool) -> bool {
        let original = self.recent.clone();
        self.recent.retain(keep);
        if self.save() {
            return true;
        }
        self.recent = original;
        false
    }

    fn prune(&self) {
        let Some(dir) = &self.storage else { return };
        let keep: HashSet<_> = self
            .recent
            .iter()
            .filter_map(|r| r.cover.as_ref())
            .map(|url| cover_file(dir, url))
            .collect();
        let folder = dir.join("browse-covers");
        if folder.symlink_metadata().is_ok_and(|m| m.is_dir())
            && let Ok(files) = fs::read_dir(folder)
        {
            for item in files.flatten() {
                if !keep.contains(&item.path())
                    && item
                        .file_name()
                        .to_str()
                        .is_some_and(|n| n.len() == 16 && n.bytes().all(|b| b.is_ascii_hexdigit()))
                {
                    let _ = fs::remove_file(item.path());
                }
            }
        }
    }

    pub(super) fn record(&mut self, m: &ReaderState) -> Option<String> {
        let open = m
            .book
            .as_ref()
            .filter(|_| matches!(m.view, ViewName::Book | ViewName::Reader));
        let visit = open.map(|b| format!("{}:{}", b.source_id, b.novel_url));
        let entering = self.current != visit;
        self.current = visit.clone();
        if self.private_visit != visit {
            self.private_visit = None;
        }
        if !m.history_recording {
            self.private_visit = visit;
        }
        let before = self.recent.len();
        if !self.recent.is_empty() {
            let favorites: HashSet<_> = m
                .library
                .iter()
                .chain(open)
                .filter(|b| b.favorite)
                .map(|b| (b.source_id.as_str(), b.novel_url.as_str()))
                .collect();
            self.recent
                .retain(|r| !favorites.contains(&(r.source.as_str(), r.url.as_str())));
        }
        if let Some(book) = open
            && m.view == ViewName::Book
            && m.book_origin == ViewName::Browse
            && m.history_recording
            && !book.favorite
            && self.private_visit.is_none()
            && !locked(m, &book.source_id, &book.novel_url)
        {
            let entry = Recent {
                source: book.source_id.clone(),
                url: book.novel_url.clone(),
                title: book.novel.title.clone(),
                cover: book.novel.thumbnail_url.clone(),
                at: if entering {
                    super::updates::now()
                } else {
                    self.recent
                        .first()
                        .map_or_else(super::updates::now, |v| v.at)
                },
            };
            if self.recent.first() != Some(&entry) {
                self.recent
                    .retain(|r| r.source != entry.source || r.url != entry.url);
                let added = entry.cover.clone();
                self.recent.insert(0, entry);
                self.recent.truncate(HISTORY_LIMIT);
                self.save();
                return added;
            }
        }
        if self.recent.len() != before {
            self.save();
        }
        None
    }

    pub(super) fn matches_language(&self, lang: &str) -> bool {
        self.languages.is_empty()
            || multi(lang)
            || self.languages.contains(&lang.trim().to_lowercase())
    }
}

fn locked(m: &ReaderState, source: &str, url: &str) -> bool {
    m.locked_novels
        .as_ref()
        .is_some_and(|keys| keys.contains(&format!("{source}:{url}")))
}

pub(crate) fn receive(s: &mut State) {
    let Some(m) = s.startup.state.clone() else {
        return;
    };
    let b = &mut s.browse;
    if b.generation != s.startup.generation {
        b.generation = s.startup.generation;
        b.images.clear();
        b.loading.clear();
        b.settings = Settings::default();
        b.remote = false;
    }
    if let Some(dir) = s.startup.data_dir.as_deref().map(Path::new)
        && b.storage.as_deref() != Some(dir)
    {
        b.load(dir.to_owned());
        if !s.settings.prefs.content_languages.is_empty() {
            b.languages = normalized_languages(s.settings.prefs.content_languages.iter());
        }
    }
    if b.source != m.browse_source || b.modes != m.browse_modes {
        b.filters = None;
        b.catalog = TextEdit::new(m.browse_query.clone());
        b.source = m.browse_source.clone();
        b.modes = m.browse_modes.clone();
    }
    if !matches!(m.view, ViewName::Browse | ViewName::Book | ViewName::Reader) {
        b.remote = false;
    }
    if let Some(f) = &mut b.filters
        && let Some(user) = &m.browse_filters
        && f.status != user.status
    {
        *f = Filters::from_model(&m, false);
    }
    b.settings.sync(m.source_settings.as_ref());
    if let Some(url) = b.record(&m)
        && let (Some(cache), Some(dir)) = (s.covers.clone(), b.storage.clone())
    {
        // Only a deliberate book visit populates this local copy. The proxy may go
        // online on misses, so a home tile must never call it, even for a retry.
        let source = url.clone();
        s.background(
            async move {
                let bytes = cache.get(&source).await.ok()?;
                tokio::task::spawn_blocking(move || {
                    let (w, h, rgba) =
                        rune::raster_rgba_contain(&bytes, 252, 332, rune::ImageLimits::new())
                            .ok()?;
                    rune::encode_png_rgba8(w, h, &rgba).ok()
                })
                .await
                .ok()
                .flatten()
            },
            move |s, bytes| {
                // Commit on the same thread as removal. A late fetch must never revive a deleted file.
                if let Some(bytes) = bytes
                    && s.browse.storage.as_ref() == Some(&dir)
                    && s.browse
                        .recent
                        .iter()
                        .any(|r| r.cover.as_ref() == Some(&url))
                    && fs::create_dir_all(dir.join("browse-covers")).is_ok()
                {
                    let _ = fs::write(cover_file(&dir, &url), bytes);
                }
            },
        );
    }
}

fn cover_file(dir: &Path, url: &str) -> PathBuf {
    let mut hash = DefaultHasher::new();
    url.hash(&mut hash);
    dir.join("browse-covers")
        .join(format!("{:016x}", hash.finish()))
}

pub(super) fn decode(bytes: &[u8]) -> Option<Pixels> {
    let (w, h, rgba) = rune::raster_rgba_contain(bytes, 288, 416, rune::ImageLimits::new()).ok()?;
    Some(Pixels::from_rgba(w, h, rgba))
}

async fn read_image(
    cache: Option<Arc<CoverCache>>,
    file: Option<PathBuf>,
    url: String,
) -> Option<Pixels> {
    // A cached-only tile receives no proxy handle, so a cache miss is final.
    let bytes = if let Some(cache) = cache {
        Some(cache.get(&url).await.ok()?)
    } else {
        None
    };
    tokio::task::spawn_blocking(move || {
        if let Some(bytes) = bytes {
            return decode(&bytes);
        }
        let path = file?;
        if fs::metadata(&path).ok()?.len() > 1024 * 1024 {
            return None;
        }
        decode(&fs::read(path).ok()?)
    })
    .await
    .ok()
    .flatten()
}

pub(super) fn picture(s: &State, url: Option<&str>, remote: bool, face: El, fallback: El) -> El {
    let Some(url) = url.filter(|url| !url.is_empty()) else {
        return face.child(fallback);
    };
    if let Some((_, pixels)) = s.browse.images.iter().find(|(key, _)| key == url) {
        return face.pixels_fit(pixels, SurfaceFit::Fill);
    }
    let url = url.to_owned();
    face.child(fallback)
        .key(format!("image-{url}"))
        .on_visible(move |s: &mut State, visible, _| {
            if !visible || s.engine.is_none() || !s.browse.loading.insert(url.clone()) {
                return;
            }
            let remote = remote
                && s.startup.state.as_ref().is_some_and(|m| {
                    !m.offline
                        && ((s.route == Route::Extensions && m.view == ViewName::Extensions)
                            || (s.route == Route::NovelUpdates
                                && m.view == ViewName::NovelUpdates)
                            || (s.route == Route::Browse
                                && m.view == ViewName::Browse
                                && s.browse.remote))
                });
            let cache = if remote { s.covers.clone() } else { None };
            let path = s.browse.storage.as_ref().map(|dir| cover_file(dir, &url));
            let key = url.clone();
            s.background(
                async move {
                    let pixels = read_image(cache, path, key.clone()).await;
                    (key, pixels)
                },
                |s, (key, pixels)| {
                    s.browse.loading.remove(&key);
                    if let Some(pixels) = pixels {
                        s.browse.images.push_front((key, pixels));
                        s.browse.images.truncate(96);
                    }
                },
            );
        })
}

pub(super) fn language(s: &State, lang: &str) -> String {
    if multi(lang) {
        s.i18n.t("common.multipleLanguages")
    } else {
        super::settings::LANGUAGES
            .iter()
            .find(|(code, _)| code.eq_ignore_ascii_case(lang))
            .map_or_else(|| lang.to_uppercase(), |(_, name)| name.to_string())
    }
}

fn normalized_languages<'a>(codes: impl Iterator<Item = &'a String>) -> BTreeSet<String> {
    codes
        .map(|code| code.trim().to_ascii_lowercase())
        .filter(|code| !code.is_empty())
        .collect()
}

pub(super) fn apply_languages(s: &mut State) {
    s.browse.languages = normalized_languages(s.settings.prefs.content_languages.iter());
    s.browse.save();
}
fn save_languages(s: &mut State) {
    let selected = s.browse.languages.iter().cloned().collect();
    super::settings::save(s, |p| p.content_languages = selected);
    s.browse.save();
}
pub(super) fn clear_languages(s: &mut State) {
    s.browse.languages.clear();
    save_languages(s);
}
pub(super) fn language_codes(s: &State) -> Vec<String> {
    s.browse.languages.iter().cloned().collect()
}
pub(super) fn toggle_language(s: &mut State, code: String) {
    if !s.browse.languages.remove(&code) {
        s.browse.languages.insert(code);
    }
    save_languages(s);
}

fn cover_face(s: &State, t: &Theme, url: Option<&str>, w: f32, h: f32) -> El {
    let c = &t.colors;
    let glyph = 32f32.min(w * 0.5).max(14.);
    let fallback = icon(&icons::BOOK_OPEN, glyph)
        .color(c.text_muted)
        .a11y_hidden();
    picture(s, url, true, el().size(w, h).center(), fallback)
}

fn content_width() -> f32 {
    let content = rune::memo::layout_size("content").map_or(1052., |size| size[0]);
    (content.min(960.) - 48.).max(240.)
}

fn grid_metrics(avail: f32, min_width: f32, gap: f32, max_cols: usize) -> (usize, f32) {
    let cols = (((avail + gap) / (min_width + gap)).floor() as usize)
        .clamp(1, max_cols);
    let width = ((avail - gap * (cols.saturating_sub(1) as f32)) / cols as f32 - 0.5).max(72.);
    (cols, width)
}

fn section_heading(c: &Colors, label: String) -> El {
    text(label)
        .role("heading")
        .font(TextStyle {
            weight: 600.,
            ..BODY
        })
        .color(c.text_secondary)
}

fn loading_status(c: &Colors, label: String, key: &str) -> El {
    row()
        .key(key)
        .gap(8.)
        .center_y()
        .px(space::PAGE)
        .py(16.)
        .role("status")
        .child(
            icon(&icons::LOADER, 15.)
                .color(c.text_secondary)
                .looping(LoopSpec::rotation(0.9))
                .a11y_hidden(),
        )
        .child(text(label).font(BODY).color(c.text_secondary))
}

fn mark_no_session(s: &State, t: &Theme, name: &str, url: Option<&str>, remote: bool, size: f32) -> El {
    let c = &t.colors;
    let fallback = text(
        name.chars()
            .next()
            .unwrap_or('?')
            .to_uppercase()
            .to_string(),
    )
    .color(c.accent)
    .font(if size >= 36. { TITLE } else { META });
    picture(
        s,
        url,
        remote,
        el().size(size, size)
            .center()
            .fill(c.accent_soft)
            .clip_rounded(if size >= 36. { 10. } else { 8. }),
        fallback,
    )
}

fn source_icon_url<'a>(m: &'a ReaderState, source: &BrowseSource) -> Option<&'a str> {
    source
        .pkg
        .as_ref()
        .and_then(|pkg| m.extension_rows.iter().find(|r| r.pkg == *pkg))
        .and_then(|r| r.icon_url.as_deref())
}

fn source_mark(s: &State, m: &ReaderState, t: &Theme, source: &BrowseSource, size: f32) -> El {
    let url = source_icon_url(m, source);
    let remote = m.browse_source.is_some() && s.browse.remote;
    mark_no_session(s, t, &source.name, url, remote, size)
}

fn source_icon_at(s: &State, m: &ReaderState, t: &Theme, source_id: &str, name: &str, size: f32) -> El {
    match m.sources.iter().find(|src| src.source_id == source_id) {
        Some(source) => source_mark(s, m, t, source, size),
        None => mark_no_session(s, t, name, None, true, size),
    }
}

fn select(s: &mut State, source_id: String, query: String) {
    s.browse.remote = true;
    s.browse.catalog = TextEdit::new(query.clone());
    s.send(Command::SelectSource { source_id, query });
}

fn search(s: &mut State) {
    let Some(m) = s.startup.state.as_ref() else {
        return;
    };
    if m.offline || m.busy {
        return;
    }
    let catalog = m.browse_source.is_some();
    let query = if catalog {
        &s.browse.catalog
    } else {
        &s.browse.global
    }
    .text
    .trim()
    .to_owned();
    if query.is_empty() {
        return;
    }
    s.browse.remote = true;
    s.browse.pinned_only = false;
    s.send(if catalog {
        Command::Search { query }
    } else {
        Command::SearchAllSources {
            query,
            languages: s.browse.languages.iter().cloned().collect(),
        }
    })
}

fn clear_global(s: &mut State) {
    s.browse.global = TextEdit::default();
    s.browse.pinned_only = false;
    s.browse.remote = false;
    s.send(Command::ClearGlobalSearch);
}

fn global_search_bar(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let shown = m.global_search.query.clone();
    let draft = s.browse.global.text.trim().to_owned();
    let field = SearchInput::field(&s.browse.global, &i.t("browse.searchInstalled"))
        .width(None)
        .on_edit(|s: &mut State| &mut s.browse.global)
        .on_submit(|s: &mut State, _| search(s))
        .on_change(move |s: &mut State, _| {
            if s.browse.global.text.is_empty()
                && s.startup
                    .state
                    .as_ref()
                    .is_some_and(|m| !m.global_search.query.is_empty())
            {
                clear_global(s);
            }
        })
        .build(&t.kit)
        .key("browse-query");
    let mut bar = row()
        .w_full()
        .gap(10.)
        .center_y()
        .child(el().grow(1.).min_w(180.).max_w(720.).child(field));
    if !draft.is_empty() && draft != shown {
        bar = bar.child(
            ActionButton::Primary
                .disabled(m.offline || m.busy)
                .build(c, i.t("common.search"), search)
                .key("browse-search"),
        );
    }
    bar
}

fn catalog_search_bar(s: &State, _m: &ReaderState, t: &Theme, source: &BrowseSource) -> El {
    let i = &s.i18n;
    let placeholder = i.t_args("browse.searchPlaceholder", &[("source", &source.name)]);
    let field = SearchInput::field(&s.browse.catalog, &placeholder)
        .width(None)
        .on_edit(|s: &mut State| &mut s.browse.catalog)
        .on_submit(|s: &mut State, _| search(s))
        .on_change(|s: &mut State, _| {
            if !s.browse.catalog.text.is_empty() {
                return;
            }
            let Some(m) = s.startup.state.as_ref() else {
                return;
            };
            if m.browse_query.is_empty() {
                return;
            }
            let mode = m
                .browse_modes
                .iter()
                .copied()
                .find(|mode| *mode != BrowseMode::Search)
                .unwrap_or(BrowseMode::Search);
            s.send(Command::SetBrowseMode { mode });
        })
        .build(&t.kit)
        .key("browse-query");
    el().grow(1.).min_w(140.).max_w(320.).child(field).key("browse-search")
}

#[derive(Clone, Copy)]
enum Open {
    Recent,
    Global,
    Source,
}

impl Open {
    fn command(&self, id: &str, url: &str, title: &str) -> Command {
        let (source_id, novel_url) = (id.to_owned(), url.to_owned());
        match self {
            Self::Recent | Self::Global => Command::OpenBrowsedNovel {
                source_id,
                novel_url,
                title: title.to_owned(),
            },
            Self::Source => Command::Details { novel_url },
        }
    }
    fn quick_view(&self, id: &str, url: &str) -> Command {
        Command::OpenQuickView {
            source_id: id.to_owned(),
            novel_url: url.to_owned(),
        }
    }
}

fn is_saved(m: &ReaderState, source: &str, url: &str) -> bool {
    m.library
        .iter()
        .any(|b| b.source_id == source && b.novel_url == url)
}

struct CardOpts<'a> {
    source: &'a str,
    novel: &'a Novel,
    kind: Open,
    width: f32,
    key: Option<String>,
    quick: bool,
}

fn book_card(s: &State, m: &ReaderState, t: &Theme, opts: CardOpts<'_>) -> El {
    let CardOpts {
        source,
        novel: n,
        kind,
        width,
        key,
        quick,
    } = opts;
    let i = &s.i18n;
    let c = &t.colors;
    let saved = is_saved(m, source, n.url.as_str());
    let h = (width * 1.5).round();
    let cover = cover_face(s, t, n.thumbnail_url.as_deref(), width, h);
    let (id, url, title_for_open) = (source.to_owned(), n.url.clone(), n.title.clone());
    let offline = m.offline;
    let mut card = BookCard::new(n.title.clone(), cover).width(width);
    if saved {
        card = card.badge(
            CoverOverlayBadge::new(i.t("cover.inLibrary"))
                .icon(&icons::CHECK)
                .build(c),
        );
    }
    if let Some(key) = key {
        card = card.key(key);
    }
    let built = card.build(c, move |s: &mut State| {
        if !offline || matches!(kind, Open::Recent) {
            s.send(kind.command(&id, &url, &title_for_open));
        }
    });
    if !quick {
        return built;
    }
    let qid = source.to_owned();
    let qurl = n.url.clone();
    let rid = source.to_owned();
    let rurl = n.url.clone();
    let label = i.t_args("cover.quickViewOf", &[("title", &n.title)]);
    let eye = IconButton::new(&icons::EYE, label.clone())
        .variant(IconButtonKind::Control)
        .size(ActionSize::Sm)
        .tooltip(i.t("cover.quickView"))
        .key(format!("quick-{source}:{}", n.url))
        .build(c, move |s: &mut State| {
            s.send(kind.quick_view(&qid, &qurl));
        });
    let x = if i.is_rtl() { 8. } else { width - 36. };
    el()
        .hover_group()
        .child(built)
        .child(eye.absolute(x, 8.).group_opacity(0.0, 1.0))
        .on_secondary_press(move |s: &mut State, _, _| {
            s.send(kind.quick_view(&rid, &rurl));
        })
}

fn book_list_row(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    source: &str,
    n: &Novel,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let saved = is_saved(m, source, n.url.as_str());
    let thumb = CoverThumb::new(Some(cover_face(s, t, n.thumbnail_url.as_deref(), 42., 60.)))
        .width(42.)
        .height(60.)
        .build(c);
    let mut text_col = col().grow(1.).min_w(0.).gap(2.).child(
        text(n.title.clone())
            .font(TextStyle {
                weight: 500.,
                ..BODY
            })
            .color(c.text_primary)
            .dir(Direction::Auto)
            .truncate(),
    );
    if let Some(author) = &n.author {
        text_col = text_col.child(
            text(author.clone())
                .font(META)
                .color(c.text_secondary)
                .dir(Direction::Auto)
                .truncate(),
        );
    }
    let mut face = row()
        .h_full()
        .min_h(68.)
        .grow(1.)
        .min_w(0.)
        .gap(12.)
        .center_y()
        .px(10.)
        .py(4.)
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.focus_ring)
        .hover_group()
        .child(thumb)
        .child(text_col);
    if saved {
        face = face.child(
            text(i.t("cover.inLibrary"))
                .font(META)
                .color(c.text_secondary),
        );
    }
    let (source_id, url, title) = (source.to_owned(), n.url.clone(), n.title.clone());
    let offline = m.offline;
    let open = HeadlessButton::new(face)
        .label(n.title.clone())
        .on_press(move |s: &mut State| {
            if !offline {
                s.send(Command::Details {
                    novel_url: url.clone(),
                });
            }
        })
        .build()
        .key(format!("open-{source}:{}", n.url));
    let qid = source_id.clone();
    let qurl = n.url.clone();
    let label = i.t_args("cover.quickViewOf", &[("title", &title)]);
    let eye = IconButton::new(&icons::EYE, label)
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(i.t("cover.quickView"))
        .key(format!("quick-{source}:{}", n.url))
        .build(c, move |s: &mut State| {
            s.send(Command::OpenQuickView {
                source_id: qid.clone(),
                novel_url: qurl.clone(),
            });
        });
    row()
        .key(format!("novel-{source}:{}", n.url))
        .w_full()
        .center_y()
        .gap(4.)
        .pr(8.)
        .child(open)
        .child(eye)
}

fn source_web_action(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    source: &BrowseSource,
) -> Option<(String, String, El)> {
    let i = &s.i18n;
    let web = source.web.as_ref()?;
    let url = web
        .login_url
        .clone()
        .unwrap_or_else(|| web.base_url.clone());
    let label = i.t(if web.login_url.is_some() {
        "webMenu.logIn"
    } else {
        "common.openInBrowser"
    });
    let source_clone = source.clone();
    let open_url = url.clone();
    let action = ActionButton::Ghost
        .sm()
        .disabled(m.offline)
        .build(&t.colors, label.clone(), move |s: &mut State, tx: &mut Tx| {
            if let Some(open) = &s.browse.browser {
                open(&source_clone, tx);
            } else if open_url.starts_with("https://") || open_url.starts_with("http://") {
                s.error = tx.open_url_redacted(&open_url).is_err();
            }
        })
        .key(format!("source-sign-in-{}", source.source_id));
    Some((label, url, action))
}

fn settings_icon(s: &State, t: &Theme, source: &BrowseSource, icon_only: bool) -> Option<El> {
    if source.configurable != Some(true) {
        return None;
    }
    let id = source.source_id.clone();
    let label = s
        .i18n
        .t_args("browse.sourceSettingsNamed", &[("source", &source.name)]);
    if icon_only {
        Some(
            IconButton::new(&icons::GEAR, label)
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Md)
                .tooltip(s.i18n.t("browse.sourceSettings"))
                .key(format!("source-settings-{id}"))
                .build(&t.colors, move |s: &mut State| {
                    s.send(Command::OpenSourceSettings {
                        source_id: id.clone(),
                    });
                }),
        )
    } else {
        Some(
            ActionButton::Ghost
                .sm()
                .build(&t.colors, s.i18n.t("browse.sourceSettings"), move |s: &mut State| {
                    s.send(Command::OpenSourceSettings {
                        source_id: id.clone(),
                    });
                })
                .key(format!("source-settings-{}", source.source_id)),
        )
    }
}

fn pin_source(s: &mut State, id: String) {
    if !s.browse.pins.remove(&id) {
        s.browse.pins.insert(id);
    }
    if s.browse.pins.is_empty() {
        s.browse.pinned_only = false;
    }
    s.browse.save();
}

fn source_overflow(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    source: &BrowseSource,
    layer: &mut Vec<El>,
) -> Option<El> {
    let i = &s.i18n;
    let c = &t.colors;
    let id = source.source_id.clone();
    let pinned = s.browse.pins.contains(&id);
    let has_actions = source.web.is_some()
        || source.configurable == Some(true)
        || source.has_session_cookies == Some(true);
    if !has_actions {
        return None;
    }
    let open = s.browse.tile_menu.as_deref() == Some(source.source_id.as_str());
    let label = i.t_args("common.actionsFor", &[("name", &source.name)]);
    let trigger = IconButton::new(&icons::MORE, label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(label.clone())
        .key(format!("source-menu-{}", source.source_id))
        .build(c, move |s: &mut State| {
            s.browse.tile_menu = Some(id.clone());
        });
    let mut menu = Menu::new(format!("source-menu-{}-list", source.source_id))
        .label(label)
        .trigger(trigger)
        .open(open)
        .placement(Placement::BottomEnd)
        .on_close(|s: &mut State| s.browse.tile_menu = None);
    let pin_id = source.source_id.clone();
    menu = menu.item(
        MenuItem::new(i.t(if pinned { "browse.unpin" } else { "browse.pin" }))
            .key(format!("pin-{}", source.source_id))
            .on_select(move |s: &mut State| {
                s.browse.tile_menu = None;
                pin_source(s, pin_id.clone());
            }),
    );
    if source.configurable == Some(true) {
        let sid = source.source_id.clone();
        menu = menu.item(
            MenuItem::new(i.t("browse.sourceSettings"))
                .key(format!("source-settings-{}", source.source_id))
                .on_select(move |s: &mut State| {
                    s.browse.tile_menu = None;
                    s.send(Command::OpenSourceSettings {
                        source_id: sid.clone(),
                    });
                }),
        );
    }
    if let Some(web) = source.web.as_ref() {
        let source_clone = source.clone();
        let url = web
            .login_url
            .clone()
            .unwrap_or_else(|| web.base_url.clone());
        let login_label = i.t(if web.login_url.is_some() {
            "webMenu.logIn"
        } else {
            "common.openInBrowser"
        });
        let offline = m.offline;
        menu = menu
            .separator()
            .item(
                MenuItem::new(login_label)
                    .key(format!("source-sign-in-{}", source.source_id))
                    .aria_disabled(offline)
                    .on_select_tx(move |s: &mut State, tx: &mut Tx| {
                        s.browse.tile_menu = None;
                        if offline {
                            return;
                        }
                        if let Some(open) = &s.browse.browser {
                            open(&source_clone, tx);
                        } else if url.starts_with("https://") || url.starts_with("http://") {
                            s.error = tx.open_url_redacted(&url).is_err();
                        }
                    }),
            );
    }
    if source.has_session_cookies == Some(true) {
        let sid = source.source_id.clone();
        menu = menu.item(
            MenuItem::new(i.t("webMenu.clearCookies"))
                .key(format!("clear-cookies-{}", source.source_id))
                .on_select(move |s: &mut State| {
                    s.browse.tile_menu = None;
                    s.browse.cookies = Some(sid.clone());
                }),
        );
    }
    Some(menu.build(&t.kit, layer))
}

fn tile(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    source: &BrowseSource,
    width: f32,
    language_label: Option<String>,
    layer: &mut Vec<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let id = source.source_id.clone();
    let session = source.has_session_cookies == Some(true);
    let icon = if session {
        el().child(source_mark(s, m, t, source, 32.)).child(
            el().size(9., 9.)
                .radius(4.5)
                .fill(c.accent)
                .border(2., c.bg_surface)
                .absolute(23., 23.),
        )
    } else {
        source_mark(s, m, t, source, 32.)
    };
    let mut labels = col().grow(1.).min_w(0.).gap(1.);
    let name = text(source.name.clone())
        .font(TextStyle {
            weight: 500.,
            ..BODY
        })
        .color(c.text_primary)
        .dir(Direction::Auto);
    if let Some(language) = language_label {
        labels = labels
            .child(name.truncate())
            .child(
                text(language)
                    .font(META)
                    .color(c.text_secondary)
                    .truncate(),
            );
    } else {
        labels = labels.child(name.max_lines(2).wrap_anywhere());
    }
    let has_menu = source.web.is_some()
        || source.configurable == Some(true)
        || source.has_session_cookies == Some(true);
    let mut face = row()
        .w(width)
        .min_h(52.)
        .gap(10.)
        .center_y()
        .pl(10.)
        .pr(if has_menu { 36. } else { 10. })
        .radius(radius::SURFACE)
        .fill(c.bg_surface)
        .hover_fill(c.bg_surface_hover)
        .focus_ring(2., 1., c.focus_ring)
        .hover_group()
        .child(icon)
        .child(labels);
    if source.adult {
        face = face.child(Badge::new("18+").tone(BadgeTone::Danger).build(c));
    }
    let offline = m.offline;
    let open = HeadlessButton::new(face)
        .label(source.name.clone())
        .on_press(move |s: &mut State| {
            if !offline {
                select(s, id.clone(), String::new());
            }
        })
        .build()
        .key(format!("source-{}", source.source_id));
    let mut wrapper = el()
        .key(format!("source-tile-{}", source.source_id))
        .w(width)
        .hover_group()
        .child(open);
    if let Some(menu) = source_overflow(s, m, t, source, layer) {
        let x = if i.is_rtl() { 6. } else { width - 34. };
        wrapper = wrapper.child(menu.absolute(x, 10.).group_opacity(0.0, 1.0));
    }
    wrapper
}

fn recent_books(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    width: f32,
) -> Option<El> {
    let i = &s.i18n;
    let c = &t.colors;
    if !m.history_recording {
        return None;
    }
    let recent: Vec<_> = s
        .browse
        .recent
        .iter()
        .filter(|r| {
            m.sources.iter().any(|src| src.source_id == r.source)
                && !locked(m, &r.source, &r.url)
                && !m.library.iter().any(|book| {
                    book.favorite && r.source == book.source_id && r.url == book.novel_url
                })
        })
        .collect();
    if recent.is_empty() {
        return None;
    }
    let (cols, card_w) = grid_metrics(width, 120., 12., 6);
    let limit = if s.browse.expanded { recent.len() } else { cols.max(1) };
    let mut heading = row().w_full().center_y().child(
        section_heading(c, i.t("browse.recentlyViewed")).grow(1.),
    );
    if recent.len() > cols.max(1) {
        let label = if s.browse.expanded {
            i.t("browse.showLess")
        } else {
            i.t_args("browse.showAll", &[("count", &recent.len().to_string())])
        };
        heading = heading.child(
            ActionButton::Ghost
                .sm()
                .build(c, label, |s: &mut State| {
                    s.browse.expanded = !s.browse.expanded
                })
                .key("recent-all"),
        );
    }
    Some(
        col()
            .key("browse-recent")
            .w_full()
            .gap(10.)
            .child(heading)
            .child(
                row()
                    .w_full()
                    .flex_wrap()
                    .gap(12.)
                    .children(recent.into_iter().take(limit).map(|r| {
                        let novel = Novel {
                            url: r.url.clone(),
                            title: r.title.clone(),
                            thumbnail_url: r.cover.clone(),
                            ..Default::default()
                        };
                        book_card(
                            s,
                            m,
                            t,
                            CardOpts {
                                source: &r.source,
                                novel: &novel,
                                kind: Open::Recent,
                                width: card_w,
                                key: Some(format!("novel-{}:{}", r.source, r.url)),
                                quick: false,
                            },
                        )
                    })),
            ),
    )
}

fn group_rank(lang: &str, ui_locale: &str, chosen: &BTreeSet<String>) -> u8 {
    let base = |code: &str| code.trim().to_lowercase().split('-').next().unwrap_or("").to_owned();
    if base(lang) == base(ui_locale) {
        0
    } else if chosen.contains(lang) {
        1
    } else {
        2
    }
}

fn source_directory(s: &State, m: &ReaderState, t: &Theme, width: f32, layer: &mut Vec<El>) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let b = &s.browse;
    let mut visible: Vec<_> = m
        .sources
        .iter()
        .filter(|src| b.matches_language(&src.lang))
        .collect();
    visible.sort_by_cached_key(|src| src.name.to_lowercase());
    let pinned: Vec<_> = visible
        .iter()
        .copied()
        .filter(|src| b.pins.contains(&src.source_id))
        .collect();
    let mut groups: std::collections::BTreeMap<String, Vec<&BrowseSource>> =
        std::collections::BTreeMap::new();
    for source in visible.iter().copied().filter(|src| !b.pins.contains(&src.source_id)) {
        let key = if multi(&source.lang) {
            "multi".to_owned()
        } else {
            source.lang.trim().to_lowercase()
        };
        groups.entry(key).or_default().push(source);
    }
    let mut group_list: Vec<_> = groups
        .into_iter()
        .map(|(key, mut sources)| {
            sources.sort_by_cached_key(|src| src.name.to_lowercase());
            let label = if key == "multi" {
                i.t("common.multipleLanguages")
            } else {
                language(s, &key)
            };
            (key, label, sources)
        })
        .collect();
    group_list.sort_by(|a, b| {
        group_rank(&a.0, i.locale(), &s.browse.languages)
            .cmp(&group_rank(&b.0, i.locale(), &s.browse.languages))
            .then_with(|| a.1.to_lowercase().cmp(&b.1.to_lowercase()))
    });
    let tile_groups = ((width + 8.) / (204. + 8.)).floor().clamp(1., 6.);
    let tile_w = ((width - 8. * (tile_groups - 1.)) / tile_groups - 0.5).max(180.);
    let mut body = col().key("browse-directory").w_full().gap(24.);
    if let Some(recent) = recent_books(s, m, t, width) {
        body = body.child(recent);
    }
    if !pinned.is_empty() {
        let langs: BTreeSet<String> = pinned
            .iter()
            .map(|src| language(s, &src.lang))
            .collect();
        let show_lang = langs.len() > 1;
        body = body.child(
            col()
                .key("pinned")
                .w_full()
                .gap(10.)
                .child(section_heading(c, i.t("browse.pinned")))
                .child(
                    row()
                        .w_full()
                        .flex_wrap()
                        .gap(8.)
                        .children(pinned.into_iter().map(|src| {
                            tile(
                                s,
                                m,
                                t,
                                src,
                                tile_w,
                                show_lang.then(|| language(s, &src.lang)),
                                layer,
                            )
                        })),
                ),
        );
    }
    for (key, label, sources) in group_list {
        let expanded = s.browse.groups_open.contains(&key);
        let total = sources.len();
        let limit = if expanded { total } else { 8 };
        let hidden = total > 8;
        let mut group = col()
            .key(format!("lang-{key}"))
            .w_full()
            .gap(10.)
            .child(section_heading(c, label))
            .child(
                row()
                    .w_full()
                    .flex_wrap()
                    .gap(8.)
                    .children(sources.into_iter().take(limit).map(|src| {
                        tile(s, m, t, src, tile_w, None, layer)
                    })),
            );
        if hidden {
            let toggle_key = key.clone();
            let label = if expanded {
                i.t("browse.showLess")
            } else {
                i.t_args("browse.showAll", &[("count", &total.to_string())])
            };
            group = group.child(
                ActionButton::Ghost
                    .sm()
                    .build(c, label, move |s: &mut State| {
                        if !s.browse.groups_open.remove(&toggle_key) {
                            s.browse.groups_open.insert(toggle_key.clone());
                        }
                    })
                    .key(format!("lang-toggle-{key}")),
            );
        }
        body = body.child(group);
    }
    if visible.len() < m.sources.len() {
        body = body.child(
            text(i.t_args(
                "browse.hiddenByLanguage",
                &[("count", &(m.sources.len() - visible.len()).to_string())],
            ))
            .font(META)
            .color(c.text_secondary)
            .wrap(),
        );
    }
    body
}

fn results(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    width: f32,
    layer: &mut Vec<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let g = &m.global_search;
    let pinned = |id: &str| s.browse.pins.contains(id);
    let can_filter = g.results.iter().any(|r| pinned(&r.source_id));
    let only = can_filter && s.browse.pinned_only;
    let shown: Vec<_> = g
        .results
        .iter()
        .filter(|r| !only || pinned(&r.source_id))
        .collect();
    let failed: Vec<_> = shown.iter().filter(|r| r.error.is_some()).collect();
    let found = shown.iter().any(|r| r.error.is_none() && !r.novels.is_empty());
    let mut body = col().w_full().gap(24.);
    if !failed.is_empty() {
        let names = failed
            .iter()
            .map(|r| r.name.as_str())
            .collect::<Vec<_>>()
            .join(", ");
        let count = failed.len();
        let message = if count == g.results.len() && g.pending == 0 {
            i.t("browse.searchFailedAll")
        } else {
            i.t_args("browse.searchFailed", &[("sources", &names)])
        };
        let detail = i.t_args(
            "browse.searchFailedCount",
            &[("count", &count.to_string())],
        );
        let mut banner = StatusBanner::warn()
            .key("global-search-failed")
            .icon(&icons::ALERT_TRIANGLE)
            .title(message)
            .message(detail);
        banner = banner.action(
            ActionButton::Secondary
                .sm()
                .disabled(m.offline || m.busy)
                .build(c, i.t("common.tryAgain"), |s: &mut State| {
                    s.browse.remote = true;
                    s.send(Command::RetryGlobalSearch);
                })
                .key("retry-global-search"),
        );
        body = body.child(banner.build(c, &t.kit));
    }
    let (cols, card_w) = grid_metrics(width, 128., 12., 6);
    for result in shown.iter().filter(|r| r.error.is_none() && !r.novels.is_empty()) {
        let id = result.source_id.clone();
        let query = g.query.clone();
        let offline = m.offline;
        let mut header_face = row()
            .h(36.)
            .w_full()
            .gap(10.)
            .center_y()
            .px(8.)
            .radius(radius::CONTROL)
            .hover_fill(c.row_hover)
            .hover_group()
            .focus_ring(2., 1., c.focus_ring)
            .child(source_icon_at(s, m, t, &result.source_id, &result.name, 22.))
            .child(
                text(result.name.clone())
                    .font(TITLE)
                    .color(c.text_primary)
                    .dir(Direction::Auto)
                    .grow(1.)
                    .min_w(0.)
                    .truncate(),
            )
            .child(
                row()
                    .shrink()
                    .gap(4.)
                    .center_y()
                    .child(
                        text(i.t("browse.seeAll"))
                            .font(META)
                            .color(c.accent),
                    )
                    .child(
                        icon(&icons::CHEVRON_RIGHT, 14.)
                            .color(c.accent)
                            .a11y_hidden()
                            .mirror_in_rtl(),
                    ),
            );
        if offline {
            header_face = header_face.opacity(0.5);
        }
        let header = HeadlessButton::new(header_face)
            .label(result.name.clone())
            .on_press(move |s: &mut State| {
                if !offline {
                    select(s, id.clone(), query.clone());
                }
            })
            .build()
            .key(format!("see-all-{}", result.source_id));
        let row_items: Vec<_> = result.novels.iter().take(cols).collect();
        let covers = row().w_full().gap(12.).children(row_items.into_iter().map(|n| {
            book_card(
                s,
                m,
                t,
                CardOpts {
                    source: &result.source_id,
                    novel: n,
                    kind: Open::Global,
                    width: card_w,
                    key: Some(format!("novel-{}:{}", result.source_id, n.url)),
                    quick: true,
                },
            )
        }));
        body = body.child(
            col()
                .key(format!("result-{}", result.source_id))
                .w_full()
                .gap(8.)
                .child(header)
                .child(covers),
        );
    }
    if g.pending > 0 {
        body = body.child(
            row()
                .gap(8.)
                .center_y()
                .role("status")
                .child(
                    icon(&icons::LOADER, 15.)
                        .color(c.text_secondary)
                        .looping(LoopSpec::rotation(0.9))
                        .a11y_hidden(),
                )
                .child(
                    text(i.t_args(
                        "browse.searching",
                        &[("count", &g.pending.to_string())],
                    ))
                    .font(BODY)
                    .color(c.text_secondary),
                ),
        );
        let pending: Vec<_> = m
            .sources
            .iter()
            .filter(|src| {
                !g.results.iter().any(|r| r.source_id == src.source_id)
                    && g.languages.as_ref().is_none_or(|langs| {
                        langs.is_empty()
                            || multi(&src.lang)
                            || langs.contains(&src.lang.to_lowercase())
                    })
            })
            .filter(|src| !only || pinned(&src.source_id))
            .collect();
        if pending.len() == g.pending as usize {
            for src in pending {
                body = body.child(
                    row()
                        .key(format!("pending-{}", src.source_id))
                        .gap(10.)
                        .center_y()
                        .child(source_mark(s, m, t, src, 22.))
                        .child(
                            text(src.name.clone())
                                .font(TITLE)
                                .color(c.text_primary)
                                .grow(1.),
                        )
                        .child(
                            text(i.t("common.loading"))
                                .font(META)
                                .color(c.text_secondary),
                        ),
                );
            }
        }
    }
    if g.pending == 0 && !found && failed.is_empty() {
        let title = i.t("browse.noResults");
        let detail = if only && g.results.iter().any(|r| !r.novels.is_empty()) {
            String::new()
        } else if g.results.is_empty() && g.skipped > 0 {
            i.t("browse.noSearchableInLanguages")
        } else if g.results.is_empty() {
            i.t("browse.installSearchable")
        } else {
            i.t("browse.tryDifferentTitle")
        };
        let mut state = EmptyState::new(&icons::SEARCH_X, c, title).detail_opt(Some(detail));
        if only && g.results.iter().any(|r| !r.novels.is_empty()) {
            state = state.actions(
                ActionButton::Secondary
                    .build(c, i.t("common.all"), |s: &mut State| {
                        s.browse.pinned_only = false;
                    })
                    .key("show-all-results"),
            );
        }
        body = body.child(state.build(c).key("global-search-empty"));
    }
    if g.skipped > 0 {
        body = body.child(
            text(i.t_args("browse.skipped", &[("count", &g.skipped.to_string())]))
                .font(META)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    let _ = layer;
    body
}

fn source_actions(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    source: &BrowseSource,
) -> El {
    let c = &t.colors;
    let id = source.source_id.clone();
    let pinned = s.browse.pins.contains(&id);
    let mut actions = row().center_y().gap(2.);
    if let Some((_label, _url, action)) = source_web_action(s, m, t, source) {
        actions = actions.child(action);
    }
    if let Some(settings) = settings_icon(s, t, source, true) {
        actions = actions.child(settings);
    }
    let pin_label = s.i18n.t(if pinned { "browse.unpin" } else { "browse.pin" });
    actions = actions.child(
        IconButton::new(&icons::PIN, pin_label)
            .variant(if pinned {
                IconButtonKind::Control
            } else {
                IconButtonKind::Ghost
            })
            .size(ActionSize::Md)
            .tooltip(s.i18n.t(if pinned { "browse.unpin" } else { "browse.pin" }))
            .key(format!("pin-{id}"))
            .build(c, move |s: &mut State| {
                pin_source(s, id.clone());
            }),
    );
    actions
}

fn layout_toggle(s: &State, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let list = s.browse.list;
    let track = row()
        .key("browse-layout")
        .h(32.)
        .padding(2.)
        .gap(2.)
        .center_y()
        .radius(radius::SURFACE)
        .fill(c.bg_surface);
    let item = |glyph: &'static Icon, label: String, selected: bool, key: &'static str, to_list: bool| {
        let face = row()
            .size(28., 28.)
            .center()
            .radius(radius::CONTROL)
            .fill(if selected {
                c.bg_elevated
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(if selected {
                c.bg_elevated
            } else {
                c.row_hover
            })
            .focus_ring(2., -2., c.focus_ring)
            .child(
                icon(glyph, 16.)
                    .color(if selected {
                        c.text_primary
                    } else {
                        c.text_secondary
                    })
                    .a11y_hidden(),
            );
        HeadlessButton::new(face)
            .label(label)
            .pressed(selected)
            .on_press(move |s: &mut State| {
                if s.browse.list != to_list {
                    s.browse.list = to_list;
                    s.browse.save();
                }
            })
            .build()
            .key(key)
    };
    track
        .child(item(
            &icons::GRID,
            i.t("browse.showGrid"),
            !list,
            "browse-grid-view",
            false,
        ))
        .child(item(
            &icons::LIST,
            i.t("browse.showList"),
            list,
            "browse-list-view",
            true,
        ))
}

fn catalog(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    source: &BrowseSource,
    layer: &mut Vec<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let back = IconButton::new(&icons::ARROW_LEFT, i.t("browse.title"))
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Md)
        .mirror_in_rtl(true)
        .tooltip(i.t("browse.title"))
        .key("browse-back")
        .build(c, |s: &mut State| s.send(Command::ShowGlobalSearch));
    let title_row = row()
        .center_y()
        .gap(8.)
        .min_w(0.)
        .child(back)
        .child(source_mark(s, m, t, source, 24.));
    let header = PageHeader::new(source.name.clone())
        .key("catalog-header")
        .leading(title_row)
        .actions(source_actions(s, m, t, source))
        .build(c);
    let mut page = col().w_full().grow(1.).min_h(0.).child(header);
    if m.offline {
        let mut state = EmptyState::new(&icons::WIFI_OFF, c, i.t("browse.offlineTitle"))
            .detail(i.t("browse.offlineSource"));
        state = state.actions(
            ActionButton::Primary
                .build(c, i.t("browse.goOnline"), |s: &mut State| {
                    s.send(Command::Offline { offline: false })
                })
                .key("online"),
        );
        return page.child(
            col()
                .grow(1.)
                .min_h(0.)
                .child(PageColumn::new().child(state.build(c).key("catalog-offline")).build()),
        );
    }
    if m.browse_modes.is_empty() {
        return page.child(
            col().grow(1.).min_h(0.).child(
                PageColumn::new()
                    .child(
                        EmptyState::new(&icons::GLOBE, c, i.t("browse.noCatalog"))
                            .detail(i.t_args(
                                "browse.noCatalogHint",
                                &[("source", &source.name)],
                            ))
                            .build(c)
                            .key("catalog-empty"),
                    )
                    .build(),
            ),
        );
    }
    let listings: Vec<BrowseMode> = m
        .browse_modes
        .iter()
        .copied()
        .filter(|mode| *mode != BrowseMode::Search)
        .collect();
    let searchable = m.browse_modes.contains(&BrowseMode::Search);
    let mut toolbar = PageToolbar::new();
    if listings.len() > 1 {
        let labels: Vec<String> = listings
            .iter()
            .map(|mode| {
                i.t(match mode {
                    BrowseMode::Popular => "browse.popular",
                    BrowseMode::Latest => "browse.latest",
                    BrowseMode::Search => "common.search",
                })
            })
            .collect();
        let selected = listings
            .iter()
            .position(|mode| Some(*mode) == m.browse_mode);
        let modes = listings.clone();
        toolbar = toolbar.child(
            SegmentedTabs::new(&labels, selected)
                .key("browse-modes")
                .build(c, move |s: &mut State, index| {
                    if let Some(mode) = modes.get(index).copied() {
                        s.browse.catalog = TextEdit::default();
                        s.browse.remote = true;
                        s.send(Command::SetBrowseMode { mode });
                    }
                }),
        );
    }
    if searchable {
        toolbar = toolbar.child(catalog_search_bar(s, m, t, source));
    }
    if searchable && let Some(f) = &m.browse_filters {
        let count = if f.applied {
            f.active_count.max(1) as usize
        } else {
            0
        };
        toolbar = toolbar.child(
            FiltersButton::new(i.t("browse.filters"))
                .count(count)
                .key("browse-filters")
                .build(c, move |s: &mut State| {
                    if let Some(m) = &s.startup.state {
                        s.browse.filters = Some(Filters::from_model(m, false));
                    }
                }),
        );
        let clear = IconButton::new(&icons::CLOSE, i.t("common.clearFilters"))
            .variant(IconButtonKind::Ghost)
            .size(ActionSize::Md)
            .disabled(m.busy || !f.applied)
            .tooltip(i.t("common.clearFilters"))
            .key("clear-filters")
            .build(c, |s: &mut State| s.send(Command::ClearFilters));
        toolbar = toolbar.child(if f.applied {
            clear
        } else {
            clear.opacity(0.0)
        });
    }
    toolbar = toolbar.child(
        row()
            .grow(1.)
            .justify_end()
            .child(layout_toggle(s, t)),
    );
    page = page.child(toolbar.build());
    let verifying = m.browser_challenge.as_ref().is_some_and(|check| {
        m.error.as_deref() == Some("browser_check")
            || source.web.as_ref().is_some_and(|web| {
                web.site == check.site
                    || web
                        .mirror_sites
                        .as_ref()
                        .is_some_and(|sites| sites.contains(&check.site))
            }) && m.error.is_none()
    });
    let width = content_width();
    let mut content = col().w_full().gap(16.);
    if let Some(error) = &m.error
        && !verifying
    {
        content = content.child(
            EmptyState::new(
                &icons::ALERT_TRIANGLE,
                c,
                i.t_args("browse.loadFailed", &[("source", &source.name)]),
            )
            .detail(s.action_failure(error))
            .actions(
                ActionButton::Secondary
                    .build(c, i.t("common.retry"), |s: &mut State| {
                        s.send(Command::Browse)
                    })
                    .key("catalog-retry"),
            )
            .build(c)
            .key("catalog-failed"),
        );
    } else if m.novels.is_empty() && !verifying {
        if m.busy {
            content = content.child(loading_status(c, i.t("common.loading"), "catalog-loading"));
        } else {
            let filtered = m.browse_filters.as_ref().is_some_and(|f| f.applied);
            let waiting = m.browse_mode == Some(BrowseMode::Search)
                && m.browse_query.is_empty()
                && !filtered;
            let (title, detail) = if waiting {
                let title = i.t_args("browse.searchSource", &[("source", &source.name)]);
                let detail = i.t(if m.browse_filters.is_some() {
                    "browse.enterTitleOrFilters"
                } else {
                    "browse.enterTitle"
                });
                (title, Some(detail))
            } else {
                let detail = if filtered {
                    Some(i.t("browse.tryFilters"))
                } else if m.browse_mode == Some(BrowseMode::Search) {
                    Some(i.t("browse.tryDifferentTitle"))
                } else {
                    None
                };
                (i.t("browse.noTitles"), detail)
            };
            let mut state = EmptyState::new(&icons::SEARCH_X, c, title).detail_opt(detail);
            if !waiting {
                state = state.actions(
                    ActionButton::Secondary
                        .build(c, i.t("common.retry"), |s: &mut State| {
                            s.send(Command::Browse)
                        })
                        .key("catalog-retry"),
                );
            }
            content = content.child(state.build(c).key("catalog-empty"));
        }
    } else if s.browse.list {
        content = content.child(
            col()
                .key(format!("catalog-list-{}", source.source_id))
                .w_full()
                .gap(2.)
                .children(
                    m.novels
                        .iter()
                        .map(|n| book_list_row(s, m, t, &source.source_id, n)),
                ),
        );
    } else {
        let (cols, card_w) = grid_metrics(width, 146., 16., 12);
        let _ = cols;
        content = content.child(
            row()
                .key(format!("catalog-grid-{}", source.source_id))
                .w_full()
                .flex_wrap()
                .gap(16.)
                .children(m.novels.iter().map(|n| {
                    book_card(
                        s,
                        m,
                        t,
                        CardOpts {
                            source: &source.source_id,
                            novel: n,
                            kind: Open::Source,
                            width: card_w,
                            key: Some(format!("novel-{}:{}", source.source_id, n.url)),
                            quick: true,
                        },
                    )
                })),
        );
    }
    if m.browse_has_more && !m.novels.is_empty() {
        content = content.child(
            row().w_full().justify_center().pt(8.).child(
                ActionButton::Secondary
                    .disabled(m.busy)
                    .build(
                        c,
                        i.t(if m.busy {
                            "common.loading"
                        } else {
                            "browse.loadMore"
                        }),
                        |s: &mut State| s.send(Command::LoadMore),
                    )
                    .key("browse-more"),
            ),
        );
    }
    page = page.child(
        col()
            .grow(1.)
            .min_h(0.)
            .scroll(ScrollSpec::default())
            .key(format!(
                "catalog-{}-{:?}-{}",
                source.source_id, m.browse_mode, m.browse_query
            ))
            .child(PageColumn::new().child(content).build()),
    );
    let _ = layer;
    page
}

#[derive(Default)]
struct Filters {
    status: BrowseFiltersStatus,
    query: TextEdit,
    edits: HashMap<String, TextEdit>,
    values: HashMap<String, FilterState>,
    groups_open: BTreeSet<String>,
    group_filters: HashMap<String, TextEdit>,
}

impl Filters {
    fn from_model(m: &ReaderState, reset: bool) -> Self {
        let mut f = Self::default();
        if let Some(host) = &m.browse_filters {
            f.status = host.status;
            if !reset {
                f.query = TextEdit::new(m.browse_query.clone());
            }
            f.visit(&host.entries, "f", reset);
        }
        f
    }
    fn visit(&mut self, entries: &[FilterEntry], prefix: &str, reset: bool) {
        for (index, e) in entries.iter().enumerate() {
            let key = format!("{prefix}-{index}");
            if e.kind == FilterKind::Group {
                self.group_filters.entry(key.clone()).or_default();
            }
            let val = if reset { &e.default } else { &e.state };
            if e.kind == FilterKind::Text {
                self.edits.insert(
                    key.clone(),
                    TextEdit::new(if let Some(FilterState::Text(v)) = val {
                        v.clone()
                    } else {
                        String::new()
                    }),
                );
            } else if let Some(val) = val {
                self.values.insert(key.clone(), val.clone());
            }
            self.visit(&e.children, &key, reset);
        }
    }
    fn inputs(&self, entries: &[FilterEntry], prefix: &str) -> Vec<FilterInput> {
        entries
            .iter()
            .enumerate()
            .map(|(index, e)| {
                let key = format!("{prefix}-{index}");
                FilterInput {
                    state: self
                        .edits
                        .get(&key)
                        .map(|v| FilterState::Text(v.text.to_string()))
                        .or_else(|| self.values.get(&key).cloned()),
                    children: self.inputs(&e.children, &key),
                }
            })
            .collect()
    }
}

fn same_state(a: Option<&FilterState>, b: Option<&FilterState>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(FilterState::Text(x)), Some(FilterState::Text(y))) => x == y,
        (Some(FilterState::Checked(x)), Some(FilterState::Checked(y))) => x == y,
        (Some(FilterState::Index(x)), Some(FilterState::Index(y))) => x == y,
        (Some(FilterState::Sort(x)), Some(FilterState::Sort(y))) => {
            x.index == y.index && x.ascending == y.ascending
        }
        _ => false,
    }
}

fn changed_count(entries: &[FilterEntry], prefix: &str, f: &Filters) -> usize {
    entries
        .iter()
        .enumerate()
        .map(|(index, e)| {
            let key = format!("{prefix}-{index}");
            match e.kind {
                FilterKind::Group => changed_count(&e.children, &key, f),
                FilterKind::Header | FilterKind::Separator | FilterKind::Unsupported => 0,
                FilterKind::Text => {
                    let text = f.edits.get(&key).map(|e| e.text.trim()).unwrap_or("");
                    let default = match &e.default {
                        Some(FilterState::Text(v)) => v.as_str(),
                        _ => "",
                    };
                    usize::from(!text.is_empty() && text != default)
                }
                _ => {
                    let draft = f.values.get(&key);
                    usize::from(!same_state(draft, e.default.as_ref()))
                }
            }
        })
        .sum()
}

fn filter_controls(
    s: &State,
    t: &Theme,
    entries: &[FilterEntry],
    prefix: &str,
    needle: &str,
    layer: &mut Vec<El>,
) -> Vec<El> {
    let mut out = Vec::new();
    for (index, entry) in entries.iter().enumerate() {
        if !needle.is_empty()
            && entry.kind != FilterKind::Separator
            && !entry.name.to_lowercase().contains(needle)
        {
            continue;
        }
        let key = format!("{prefix}-{index}");
        out.push(filter_control(s, t, entry, key, layer));
    }
    out
}

fn filter_control(
    s: &State,
    t: &Theme,
    e: &FilterEntry,
    key: String,
    layer: &mut Vec<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let Some(f) = s.browse.filters.as_ref() else {
        return el();
    };
    let val = f.values.get(&key);
    let set_key = key.clone();
    match e.kind {
        FilterKind::Separator => el().h(8.).w_full(),
        FilterKind::Unsupported => el(),
        FilterKind::Header => text(e.name.clone())
            .role("heading")
            .font(TextStyle {
                weight: 600.,
                ..BODY
            })
            .color(c.text_primary)
            .pt(6.),
        FilterKind::Group => {
            let open = f.groups_open.contains(&key);
            let active = changed_count(&e.children, &key, f);
            let mut trailing = row().gap(6.).center_y();
            if active > 0 {
                trailing = trailing.child(Badge::new(active.to_string()).tone(BadgeTone::Accent).build(c));
            }
            let toggle_key = key.clone();
            let header = DayGroupHeader::new(e.name.clone())
                .key(format!("{key}-group"))
                .collapsible(true)
                .expanded(open)
                .trailing(trailing)
                .build_toggle(c, move |s: &mut State| {
                    if let Some(f) = &mut s.browse.filters
                        && !f.groups_open.remove(&toggle_key)
                    {
                        f.groups_open.insert(toggle_key.clone());
                    }
                });
            let mut group = col().w_full().gap(6.).child(header);
            if open {
                let needle = f
                    .group_filters
                    .get(&key)
                    .map(|edit| edit.text.trim().to_lowercase())
                    .unwrap_or_default();
                let mut inner = col().w_full().gap(8.).pl(10.);
                if e.children.len() > 12 {
                    let find_key = key.clone();
                    let place_name = e.name.to_lowercase();
                    let placeholder = i.t_args(
                        "filters.findInPlaceholder",
                        &[("name", &place_name)],
                    );
                    let search = if let Some(edit) = f.group_filters.get(&key) {
                        SearchInput::field(edit, &placeholder)
                            .width(None)
                            .on_edit_opt(move |s: &mut State| {
                                s.browse
                                    .filters
                                    .as_mut()?
                                    .group_filters
                                    .get_mut(&find_key)
                            })
                            .build(&t.kit)
                            .key(format!("{key}-find"))
                    } else {
                        el()
                    };
                    inner = inner.child(search);
                }
                inner = inner.children(filter_controls(
                    s,
                    t,
                    &e.children,
                    &key,
                    &needle,
                    layer,
                ));
                group = group.child(inner);
            }
            group
        }
        FilterKind::Text => {
            let Some(edit) = f.edits.get(&key) else {
                return el();
            };
            let k = key.clone();
            let input = SearchInput::text(edit, "")
                .width(None)
                .on_edit_opt(move |s: &mut State| {
                    s.browse.filters.as_mut()?.edits.get_mut(&k)
                })
                .build(&t.kit)
                .key(key);
            Field::new().label(e.name.clone()).control(input).build(&t.kit)
        }
        FilterKind::Checkbox => {
            let checked = matches!(val, Some(FilterState::Checked(true)));
            CheckboxRow::new(e.name.clone(), checked)
                .key(key)
                .build(c, move |s: &mut State| {
                    if let Some(f) = &mut s.browse.filters {
                        f.values
                            .insert(set_key.clone(), FilterState::Checked(!checked));
                    }
                })
        }
        FilterKind::Tristate => {
            let value = match val {
                Some(FilterState::Index(v)) => (*v).clamp(0, 2),
                _ => 0,
            };
            let state = match value {
                1 => FilterChipState::On,
                2 => FilterChipState::Exclude,
                _ => FilterChipState::Off,
            };
            let help = i.t(match value {
                1 => "filters.include",
                2 => "filters.exclude",
                _ => "filters.any",
            });
            let next = (value + 1) % 3;
            row().w_full().child(
                FilterChip::new(e.name.clone())
                    .state(state)
                    .key(key)
                    .build(c, move |s: &mut State| {
                        if let Some(f) = &mut s.browse.filters {
                            f.values
                                .insert(set_key.clone(), FilterState::Index(next));
                        }
                    })
                    .help(help),
            )
        }
        FilterKind::Select => {
            let current = match val {
                Some(FilterState::Index(v)) => *v,
                _ => 0,
            };
            let mut select = OptionSelect::new(key.clone(), e.name.clone());
            for (index, label) in e.values.iter().enumerate() {
                select = select.option(index.to_string(), label.clone());
            }
            let current = current.to_string();
            let k = key.clone();
            let trigger = select
                .current(Some(current.as_str()))
                .build()
                .width(200.)
                .on_choose(move |s: &mut State, id: &str, _: &mut Tx| {
                    if let Ok(index) = id.parse::<i64>()
                        && let Some(f) = &mut s.browse.filters
                    {
                        f.values.insert(k.clone(), FilterState::Index(index));
                    }
                })
                .build(&t.kit, layer);
            row()
                .w_full()
                .gap(8.)
                .center_y()
                .child(
                    text(e.name.clone())
                        .font(META)
                        .color(c.text_secondary)
                        .grow(1.)
                        .min_w(0.),
                )
                .child(trigger)
        }
        FilterKind::Sort => {
            let current = match val {
                Some(FilterState::Sort(v)) => Some(v.clone()),
                _ => None,
            };
            let mut col_el = col().w_full().gap(4.).child(
                text(e.name.clone())
                    .font(META)
                    .color(c.text_secondary),
            );
            for (index, label) in e.values.iter().enumerate() {
                let idx = index as i64;
                let selected = current.as_ref().is_some_and(|v| v.index == idx);
                let ascending = current.as_ref().is_some_and(|v| v.ascending);
                let next = if selected {
                    SortValue {
                        index: idx,
                        ascending: !ascending,
                    }
                } else {
                    SortValue {
                        index: idx,
                        ascending: false,
                    }
                };
                let mut face = row()
                    .w_full()
                    .h(32.)
                    .gap(8.)
                    .px(8.)
                    .center_y()
                    .radius(radius::CONTROL)
                    .hover_fill(c.row_hover)
                    .focus_ring(2., 1., c.focus_ring)
                    .child(
                        text(label.clone())
                            .font(BODY)
                            .color(if selected {
                                c.accent
                            } else {
                                c.text_primary
                            })
                            .grow(1.)
                            .min_w(0.)
                            .truncate(),
                    );
                if selected {
                    face = face.child(
                        icon(
                            if ascending {
                                &icons::ARROW_UP
                            } else {
                                &icons::ARROW_DOWN
                            },
                            14.,
                        )
                        .color(c.accent)
                        .a11y_hidden(),
                    );
                }
                let k = key.clone();
                let aria = if selected {
                    format!(
                        "{label}, {}",
                        i.t(if ascending {
                            "filters.ascending"
                        } else {
                            "filters.descending"
                        })
                    )
                } else {
                    label.clone()
                };
                col_el = col_el.child(
                    HeadlessButton::new(face)
                        .label(aria)
                        .pressed(selected)
                        .on_press(move |s: &mut State| {
                            if let Some(f) = &mut s.browse.filters {
                                f.values.insert(k.clone(), FilterState::Sort(next.clone()));
                            }
                        })
                        .build()
                        .key(format!("{key}-choice-{index}")),
                );
            }
            col_el
        }
    }
}

fn filter_drawer(s: &State, m: &ReaderState, t: &Theme, layer: &mut Vec<El>) {
    let i = &s.i18n;
    let c = &t.colors;
    let Some(f) = &s.browse.filters else {
        return;
    };
    let host = m.browse_filters.as_ref();
    let ready = host.is_some_and(|h| {
        matches!(
            h.status,
            BrowseFiltersStatus::Ready | BrowseFiltersStatus::Loaded
        )
    });
    let mut content = col().w_full().gap(12.);
    let mut selects = Vec::new();
    if !ready {
        let loading = host.is_some_and(|h| h.status == BrowseFiltersStatus::Loading);
        let error = host.and_then(|h| h.error.clone());
        if let Some(error) = error {
            content = content.child(
                StatusBanner::danger()
                    .card()
                    .key("filters-load-error")
                    .message(i.t_args(
                        "filters.loadError",
                        &[("error", &user_message(s, &error))],
                    ))
                    .icon(&icons::ALERT_CIRCLE)
                    .build(c, &t.kit),
            );
        } else {
            content = content.child(
                text(i.t("filters.needLoad"))
                    .font(BODY)
                    .color(c.text_secondary)
                    .wrap(),
            );
        }
        content = content.child(
            ActionButton::Secondary
                .disabled(loading || m.busy)
                .build(
                    c,
                    i.t(if loading {
                        "filters.loadingOptions"
                    } else {
                        "filters.loadOptions"
                    }),
                    |s: &mut State| s.send(Command::LoadFilterOptions),
                )
                .key("load-options"),
        );
    } else if let Some(host) = host {
        if host.search_with_filters {
            let k = "filter-title".to_owned();
            let input = SearchInput::text(&f.query, "")
                .width(None)
                .on_edit_opt(move |s: &mut State| {
                    s.browse.filters.as_mut().map(|d| &mut d.query)
                })
                .build(&t.kit)
                .key(k);
            content = content.child(
                Field::new()
                    .label(i.t("filters.titleField"))
                    .control(input)
                    .build(&t.kit),
            );
        }
        let controls = filter_controls(s, t, &host.entries, "f", "", &mut selects);
        content = content.child(col().w_full().gap(10.).children(controls));
    }
    let changed = host.map_or(0, |h| changed_count(&h.entries, "f", f));
    let reset_disabled = !ready
        || (changed == 0
            && (!host.is_some_and(|h| h.search_with_filters)
                || f.query.text.trim().is_empty()));
    let apply_label = if changed > 0 {
        i.t_args("filters.applyCount", &[("count", &changed.to_string())])
    } else {
        i.t("common.apply")
    };
    let reset_button = ActionButton::Ghost
        .disabled(reset_disabled)
        .build(c, i.t("filters.reset"), |s: &mut State| {
            if let Some(m) = &s.startup.state {
                s.browse.filters = Some(Filters::from_model(m, true));
            }
        })
        .key("filters-reset");
    let apply_button = ActionButton::Primary
        .disabled(!ready || m.busy)
        .build(c, apply_label, |s: &mut State| {
            if let Some(d) = s.browse.filters.take()
                && let Some(host) = s
                    .startup
                    .state
                    .as_ref()
                    .and_then(|m| m.browse_filters.as_ref())
            {
                let query = if host.search_with_filters {
                    d.query.text.to_string()
                } else {
                    String::new()
                };
                let filters = d.inputs(&host.entries, "f");
                s.browse.catalog = TextEdit::new(query.clone());
                s.send(Command::ApplyFilters { filters, query });
            }
        })
        .key("filters-apply");
    let footer = row()
        .w_full()
        .gap(8.)
        .center_y()
        .child(reset_button)
        .child(el().grow(1.))
        .child(apply_button);
    Sheet::new("filter-drawer", i.t("filters.title"))
        .width(380.)
        .rtl(i.is_rtl())
        .close_label(i.t("common.close"))
        .on_close_fn(|s: &mut State| s.browse.filters = None)
        .child(content)
        .footer(footer)
        .build(c, layer);
    layer.extend(selects);
}

#[derive(Default)]
struct Settings {
    source: String,
    edits: HashMap<String, TextEdit>,
    saved: HashMap<String, String>,
    reset: bool,
}

impl Settings {
    fn sync(&mut self, panel: Option<&SourceSettingsPanel>) {
        let Some(p) = panel else {
            *self = Self::default();
            return;
        };
        if self.source != p.source_id {
            *self = Self {
                source: p.source_id.clone(),
                ..Default::default()
            };
        }
        for field in &p.fields {
            if field.r#type == SourceSettingType::Switch {
                continue;
            }
            let password = field.r#type == SourceSettingType::Password;
            let value = if password {
                String::new()
            } else {
                field.value.clone()
            };
            if self.saved.get(&field.key) != Some(&value) || !self.edits.contains_key(&field.key)
            {
                self.saved.insert(field.key.clone(), value.clone());
                let mut edit = TextEdit::new(value);
                edit.set_secure(password);
                self.edits.insert(field.key.clone(), edit);
            }
        }
    }
    fn dirty(&self, key: &str) -> bool {
        self.edits.get(key).is_some_and(|v| {
            self.saved
                .get(key)
                .is_some_and(|old| v.text.as_str() != old)
        })
    }
}

fn save_preference(s: &mut State, key: &str) {
    let settings = &mut s.browse.settings;
    if !settings.dirty(key) {
        return;
    }
    let edit = settings.edits.get_mut(key).unwrap();
    let value = FilterState::Text(edit.text.to_string());
    if edit.is_secure() {
        *edit = TextEdit::default().secure();
    }
    let source_id = settings.source.clone();
    s.send(Command::SetSourcePreference {
        source_id,
        key: key.to_owned(),
        value,
    });
}

pub(super) fn settings_dialog(s: &State, m: &ReaderState, t: &Theme, layer: &mut Vec<El>) {
    let Some(p) = &m.source_settings else { return };
    let settings = &s.browse.settings;
    let i = &s.i18n;
    let c = &t.colors;
    let source_id = p.source_id.clone();
    let title = |key| i.t_args(key, &[("source", &p.name)]);
    if settings.reset {
        let confirm_id = source_id.clone();
        ConfirmDialog::new(
            "reset-preferences",
            title("sourceSettings.resetTitle"),
            i.t("sourceSettings.resetMessage"),
            i.t("sourceSettings.resetDefaults"),
        )
        .danger()
        .build(
            c,
            &t.kit,
            move |s: &mut State| {
                s.browse.settings.reset = false;
                s.browse.settings.edits.clear();
                s.send(Command::ResetSourcePreferences {
                    source_id: confirm_id.clone(),
                    key: None,
                });
            },
            |s: &mut State| s.browse.settings.reset = false,
            layer,
        );
        return;
    }
    let mut content = col().w_full().gap(14.);
    if let Some(problem) = p.problem.as_ref() {
        content = content.child(
            StatusBanner::warn()
                .card()
                .key("source-settings-problem")
                .message(user_message(s, problem))
                .icon(&icons::ALERT_CIRCLE)
                .build(c, &t.kit),
        );
    } else if let Some(error) = m.error.as_deref() {
        content = content.child(
            StatusBanner::danger()
                .card()
                .key("source-settings-problem")
                .message(s.action_failure(error))
                .icon(&icons::ALERT_CIRCLE)
                .build(c, &t.kit),
        );
    }
    if p.fields.is_empty() {
        content = content.child(
            col()
                .w_full()
                .items_center()
                .py(24.)
                .child(
                    text(i.t("sourceSettings.empty"))
                        .font(BODY)
                        .color(c.text_secondary),
                ),
        );
    }
    for field in &p.fields {
        let key = field.key.clone();
        let id = p.source_id.clone();
        let mut group = col().w_full().gap(4.);
        let mut row_head = row()
            .w_full()
            .gap(8.)
            .center_y()
            .child(
                text(field.title.clone())
                    .font(TextStyle {
                        weight: 500.,
                        ..BODY
                    })
                    .color(c.text_primary)
                    .grow(1.)
                    .min_w(0.)
                    .wrap(),
            );
        if !field.is_default {
            let k = key.clone();
            let source_id = id.clone();
            row_head = row_head.child(
                ActionButton::Ghost
                    .sm()
                    .build(
                        c,
                        i.t(if field.r#type == SourceSettingType::Password {
                            "sourceSettings.clear"
                        } else {
                            "sourceSettings.reset"
                        }),
                        move |s: &mut State| {
                            s.browse.settings.edits.remove(&k);
                            s.send(Command::ResetSourcePreferences {
                                source_id: source_id.clone(),
                                key: Some(k.clone()),
                            });
                        },
                    )
                    .key(format!("reset-{key}")),
            );
        }
        if field.r#type == SourceSettingType::Switch {
            let on = field.value == "true";
            let k = key.clone();
            let switch = Switch::new(on)
                .disabled(m.busy)
                .build(c, field.title.clone(), move |s: &mut State| {
                    s.send(Command::SetSourcePreference {
                        source_id: id.clone(),
                        key: k.clone(),
                        value: FilterState::Checked(!on),
                    });
                });
            row_head = row_head.child(el().key(format!("switch-{key}")).child(switch));
        }
        group = group.child(row_head);
        if let Some(summary) = &field.summary {
            group = group.child(
                text(summary.clone())
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
            );
        }
        if !field.is_default {
            let description = match field.r#type {
                SourceSettingType::Password => i.t(if field.has_value {
                    "sourceSettings.saved"
                } else {
                    "sourceSettings.savedEmpty"
                }),
                SourceSettingType::Switch => i.t_args(
                    "sourceSettings.defaultValue",
                    &[(
                        "value",
                        &i.t(if field.default == "true" {
                            "common.on"
                        } else {
                            "common.off"
                        }),
                    )],
                ),
                SourceSettingType::Text if field.default.is_empty() => {
                    i.t("sourceSettings.defaultEmpty")
                }
                SourceSettingType::Text => {
                    i.t_args("sourceSettings.defaultValue", &[("value", &field.default)])
                }
            };
            group = group.child(
                text(description)
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
            );
        }
        if let Some(edit) = settings.edits.get(&key) {
            let pass = edit.is_secure();
            let placeholder = if pass {
                i.t(if field.has_value {
                    "sourceSettings.typeToReplace"
                } else {
                    "sourceSettings.notSet"
                })
            } else {
                field.default.clone()
            };
            let k = key.clone();
            let submit = key.clone();
            let mut input = TextInput::new(edit)
                .placeholder(placeholder)
                .label(field.title.clone())
                .height(32.)
                .width(None)
                .on_edit_opt(move |s: &mut State| s.browse.settings.edits.get_mut(&k))
                .on_submit(move |s: &mut State, _| save_preference(s, &submit));
            if pass {
                input = input.secure().leading_icon(&icons::LOCK);
            }
            let mut line = row()
                .w_full()
                .gap(6.)
                .center_y()
                .child(
                    el()
                        .grow(1.)
                        .min_w(0.)
                        .child(input.build(&t.kit).key(format!("setting-{key}"))),
                );
            if pass {
                let k = key.clone();
                let revealed = edit.is_revealed();
                let label = i.t_args(
                    if revealed {
                        "sourceSettings.hideNamed"
                    } else {
                        "sourceSettings.showNamed"
                    },
                    &[("name", &field.title)],
                );
                line = line.child(
                    IconButton::new(
                        if revealed {
                            &icons::EYE_OFF
                        } else {
                            &icons::EYE
                        },
                        label,
                    )
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Md)
                    .tooltip(i.t(if revealed {
                        "sourceSettings.hide"
                    } else {
                        "sourceSettings.show"
                    }))
                    .key(format!("reveal-{key}"))
                    .build(c, move |s: &mut State| {
                        if let Some(edit) = s.browse.settings.edits.get_mut(&k) {
                            edit.set_revealed(!edit.is_revealed());
                        }
                    }),
                );
            }
            if settings.dirty(&key) {
                let k = key.clone();
                line = line.child(
                    ActionButton::Primary
                        .sm()
                        .build(c, i.t("common.save"), move |s: &mut State| {
                            save_preference(s, &k)
                        })
                        .key(format!("save-{key}")),
                );
            }
            group = group.child(line);
        }
        content = content.child(group);
    }
    if let Some(v) = &p.validation
        && let Some(msg) = &v.message
    {
        let mut banner = if v.success {
            StatusBanner::success()
        } else {
            StatusBanner::danger()
        };
        banner = banner.key("source-validation").message(msg.clone());
        content = content.child(banner.build(c, &t.kit));
    }
    let mut footer = row()
        .w_full()
        .gap(8.)
        .center_y()
        .flex_wrap()
        .child(
            ActionButton::Secondary
                .disabled(p.fields.iter().all(|f| f.is_default) || m.busy)
                .build(c, i.t("sourceSettings.resetDefaults"), |s: &mut State| {
                    s.browse.settings.reset = true;
                })
                .key("settings-reset"),
        )
        .child(el().grow(1.));
    if p.can_validate {
        let testing = p.validation.as_ref().is_some_and(|v| v.running);
        let dirty = p.fields.iter().any(|f| settings.dirty(&f.key));
        if dirty || m.offline {
            footer = footer.child(
                el().max_w(240.).child(
                    text(i.t(if m.offline {
                        "sourceSettings.goOnlineToTest"
                    } else {
                        "sourceSettings.saveToTest"
                    }))
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
                ),
            );
        }
        footer = footer.child(
            ActionButton::Primary
                .disabled(dirty || m.offline || testing || m.busy)
                .build(
                    c,
                    i.t(if testing {
                        "sourceSettings.checking"
                    } else {
                        "sourceSettings.test"
                    }),
                    move |s: &mut State| {
                        s.send(Command::ValidateSourceSettings {
                            source_id: source_id.clone(),
                        });
                    },
                )
                .key("source-validate"),
        );
    }
    ModalDialog::new("source-settings", title("sourceSettings.title"))
        .width(540.)
        .fit()
        .body_scrollable(true)
        .body_padded(true)
        .open(true)
        .close_label(i.t("common.close"))
        .on_close(|s: &mut State| {
            s.browse.settings = Settings::default();
            s.send(Command::CloseSourceSettings)
        })
        .child(content)
        .footer(footer)
        .build(&t.kit, layer);
}

fn exceeds_lines(value: &str, lines: usize) -> bool {
    let content = rune::memo::layout_size("content").map_or(1052., |size| size[0]);
    let width = (content.min(960.) - 48.).max(240.);
    let per_line = (width / 7.5).floor().max(16.) as usize;
    let count: usize = value
        .split('\n')
        .map(|paragraph| {
            let chars = paragraph.chars().count();
            if chars == 0 {
                1
            } else {
                chars.div_ceil(per_line)
            }
        })
        .sum();
    count > lines
}

fn quick_view(s: &State, m: &ReaderState, t: &Theme, layer: &mut Vec<El>) {
    let Some(q) = &m.quick_view else { return };
    let i = &s.i18n;
    let c = &t.colors;
    let id = q.id;
    let saved = m
        .library
        .iter()
        .any(|b| b.favorite && b.source_id == q.source_id && b.novel_url == q.novel_url);
    let mut info = col().grow(1.).min_w(0.).gap(4.).child(
        text(q.novel.title.clone())
            .role("heading")
            .font(TITLE)
            .color(c.text_primary)
            .dir(Direction::Auto)
            .wrap(),
    );
    info = info.child(
        text(q.source_name.clone())
            .font(META)
            .color(c.text_secondary)
            .wrap(),
    );
    if let Some(author) = q.novel.author.as_deref().filter(|a| !a.trim().is_empty()) {
        info = info.child(
            text(author.to_owned())
                .font(META)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    let mut body = col().w_full().gap(12.);
    body = body.child(
        row()
            .w_full()
            .gap(14.)
            .items_start()
            .child(
                BookCover::new(84., 126.)
                    .content(cover_face(s, t, q.novel.thumbnail_url.as_deref(), 84., 126.))
                    .build(c),
            )
            .child(info),
    );
    if let Some(description) = q
        .novel
        .description
        .as_deref()
        .map(crate::rich_text::plain_text)
        .filter(|d| !d.is_empty())
    {
        let long = exceeds_lines(&description, 6);
        let open = s.browse.quick_open;
        let mut text_el = text(description)
            .font(BODY)
            .color(c.text_secondary)
            .wrap()
            .wrap_anywhere()
            .selectable(true);
        if !open {
            text_el = text_el.max_lines(6);
        }
        body = body.child(col().w_full().gap(2.).child(text_el));
        if long || open {
            body = body.child(
                ActionButton::Ghost
                    .sm()
                    .build(
                        c,
                        i.t(if open {
                            "quickView.showLess"
                        } else {
                            "quickView.readMore"
                        }),
                        |s: &mut State| s.browse.quick_open = !s.browse.quick_open,
                    )
                    .key("quick-description-toggle"),
            );
        }
    }
    if q.loading {
        body = body.child(loading_status(c, i.t("quickView.loadingDetails"), "quick-loading"));
    }
    if let Some(n) = q.chapter_count {
        body = body.child(
            text(i.t_args("common.chapterCount", &[("count", &n.to_string())]))
                .font(META)
                .color(c.text_secondary),
        );
    }
    if q.error.is_some() {
        body = body.child(
            StatusBanner::danger()
                .card()
                .key("quick-error")
                .message(i.t("errors.actionFailed"))
                .icon(&icons::ALERT_CIRCLE)
                .action(
                    ActionButton::Secondary
                        .sm()
                        .disabled(m.offline || m.busy || q.loading)
                        .build(c, i.t("common.retry"), {
                            let source_id = q.source_id.clone();
                            let novel_url = q.novel_url.clone();
                            move |s: &mut State| {
                                s.send(Command::OpenQuickView {
                                    source_id: source_id.clone(),
                                    novel_url: novel_url.clone(),
                                });
                            }
                        })
                        .key("quick-retry"),
                )
                .build(c, &t.kit),
        );
    }
    let toggle = ActionButton::Secondary
        .disabled(m.busy || q.loading)
        .build(
            c,
            i.t(if saved {
                "quickView.removeFromLibrary"
            } else {
                "quickView.addToLibrary"
            }),
            move |s: &mut State| {
                if s.startup
                    .state
                    .as_ref()
                    .and_then(|m| m.quick_view.as_ref())
                    .is_some_and(|v| v.id == id)
                {
                    s.send(Command::SetQuickViewLibrary { in_library: !saved });
                }
            },
        )
        .key("quick-toggle");
    let open_details = ActionButton::Primary
        .disabled(m.busy)
        .build(c, i.t("quickView.openDetails"), |s: &mut State| {
            s.send(Command::OpenQuickViewDetails)
        });
    ModalDialog::new("quick-view", i.t("quickView.title"))
        .width(540.)
        .fit()
        .body_padded(true)
        .body_scrollable(true)
        .open(true)
        .close_label(i.t("common.close"))
        .on_close(|s: &mut State| s.send(Command::CloseQuickView))
        .child(body)
        .footer(
            row()
                .w_full()
                .gap(8.)
                .flex_wrap()
                .center_y()
                .child(el().grow(1.))
                .child(toggle)
                .child(open_details),
        )
        .build(&t.kit, layer);
}

fn browse_home(s: &State, m: &ReaderState, t: &Theme, layer: &mut Vec<El>) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let mut page = col()
        .w_full()
        .grow(1.)
        .min_h(0.)
        .child(PageHeader::new(i.t("browse.title")).key("browse-header").build(c));
    let mut empty = None;
    if m.sources.is_empty() {
        empty = Some(
            EmptyState::new(&icons::PUZZLE, c, i.t("browse.noSources"))
                .detail(i.t("browse.noSourcesHint"))
                .actions(
                    ActionButton::Secondary
                        .build(c, i.t("browse.manageExtensions"), |s: &mut State| {
                            s.dispatch(ShellAction::Navigate(Route::Extensions))
                        })
                        .key("manage-extensions"),
                )
                .build(c)
                .key("browse-sources-empty"),
        );
    } else if m.offline {
        empty = Some(
            EmptyState::new(&icons::WIFI_OFF, c, i.t("browse.offlineTitle"))
                .detail(i.t("browse.offlineSearch"))
                .actions(
                    ActionButton::Secondary
                        .build(c, i.t("browse.goOnline"), |s: &mut State| {
                            s.send(Command::Offline { offline: false })
                        })
                        .key("go-online"),
                )
                .build(c)
                .key("browse-offline"),
        );
    }
    if let Some(empty) = empty {
        return page.child(
            col()
                .grow(1.)
                .min_h(0.)
                .child(PageColumn::new().child(empty).build()),
        );
    }
    let g = &m.global_search;
    let has_query = !g.query.is_empty();
    let mut toolbar = PageToolbar::new().child(global_search_bar(s, m, t));
    if has_query {
        let can_filter = g.results.iter().any(|r| s.browse.pins.contains(&r.source_id));
        if can_filter {
            toolbar = toolbar.child(
                FilterChip::new(i.t("browse.pinned"))
                    .state(if s.browse.pinned_only {
                        FilterChipState::On
                    } else {
                        FilterChipState::Off
                    })
                    .key("pinned-results")
                    .build(c, |s: &mut State| {
                        s.browse.pinned_only = !s.browse.pinned_only;
                    }),
            );
        }
    }
    page = page.child(toolbar.build());
    let width = content_width();
    let content = if has_query {
        results(s, m, t, width, layer)
    } else {
        source_directory(s, m, t, width, layer)
    };
    page.child(
        col()
            .grow(1.)
            .min_h(0.)
            .scroll(ScrollSpec::default())
            .child(PageColumn::new().child(content).build()),
    )
}

pub fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let mut layer = Vec::new();
    let page = if let Some(source) = m
        .sources
        .iter()
        .find(|x| Some(&x.source_id) == m.browse_source.as_ref())
    {
        catalog(s, m, t, source, &mut layer)
    } else {
        browse_home(s, m, t, &mut layer)
    };
    filter_drawer(s, m, t, &mut layer);
    quick_view(s, m, t, &mut layer);
    settings_dialog(s, m, t, &mut layer);
    if let Some(id) = &s.browse.cookies
        && let Some(source) = m.sources.iter().find(|src| src.source_id == *id)
    {
        let site = source
            .web
            .as_ref()
            .map(|w| w.site.clone())
            .unwrap_or_default();
        let source_id = source.source_id.clone();
        ConfirmDialog::new(
            "clear-cookies",
            i.t_args("webMenu.clearTitle", &[("source", &source.name)]),
            i.t_args("webMenu.clearMessage", &[("site", &site)]),
            i.t("webMenu.clearCookies"),
        )
        .danger()
        .build(
            c,
            &t.kit,
            move |s: &mut State| {
                s.browse.cookies = None;
                s.send(Command::ClearSourceCookies {
                    source_id: source_id.clone(),
                });
            },
            |s: &mut State| s.browse.cookies = None,
            &mut layer,
        );
    }
    page.children(layer)
}

#[cfg(any(debug_assertions, test))]
pub(crate) fn scene(s: &mut State, locale: &str) {
    use grimoire_core::SourceWeb;
    s.scene(locale, false);
    s.route = Route::Browse;
    let rtl = locale == "ar";
    let names = if rtl {
        ["مكتبة النور", "دار القمر", "أوراق", "حكايات"]
    } else {
        ["Northstar", "Moonlight", "Paper Garden", "Story House"]
    };
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.view = ViewName::Browse;
    for (n, name) in names.iter().enumerate() {
        let source_id = (10 + n).to_string();
        if n < 2 {
            s.browse.pins.insert(source_id.clone());
        }
        m.sources.push(BrowseSource {
            source_id,
            name: name.to_string(),
            lang: if n == 3 { "fr" } else { locale }.into(),
            configurable: Some(true),
            web: Some(SourceWeb {
                login_url: Some("https://example.org/login".into()),
                ..Default::default()
            }),
            ..Default::default()
        });
    }
    let books = if rtl {
        [
            "مملكة الضباب",
            "حديقة القمر",
            "رحلة إلى البحر",
            "مدينة النجوم",
        ]
    } else {
        [
            "The Mist Kingdom",
            "A Garden at Dusk",
            "Beyond the Tide",
            "City of Stars",
        ]
    };
    for (n, title) in books.iter().enumerate() {
        let url = format!("cover-{n}");
        let (sky, land, sun) = [
            ("254767", "12273b", "f9ce91"),
            ("b9665e", "482e4d", "ffdb95"),
            ("447d89", "16434d", "ffe5bd"),
            ("564a80", "222442", "f6d7a6"),
        ][n];
        let y = [60, 80, 53, 72][n];
        let svg = format!(
            r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 126 166" width="126" height="166">
            <rect width="126" height="166" fill="#{sky}"/><circle cx="{y}" cy="62" r="27" fill="#{sun}"/>
            <path d="M0 90 L26 70 73 112 126 62 V166 H0Z" fill="#{land}" opacity=".6"/>
            <path d="M0 120 Q35 78 65 105 T126 109 V166 H0Z" fill="#{land}"/>
            <path d="M12 14h102v138H12z M48 136h30" stroke="#{sun}" fill="none" stroke-width=".7"/>
            <path d="M33 34l1 4 4 1-4 1-1 4-1-4-4-1 4-1z" fill="#{sun}"/></svg>"##
        );
        let (w, h, rgba) = rune::image::svg_rgba(svg.as_bytes(), 332).unwrap();
        s.browse
            .images
            .push_back((url.clone(), Pixels::from_rgba(w, h, rgba)));
        s.browse.recent.push(Recent {
            source: "10".into(),
            url: format!("book-{n}"),
            title: title.to_string(),
            cover: Some(url),
            at: super::updates::now(),
        });
    }
}

#[cfg(test)]
pub(super) fn filter_scene(s: &mut State, locale: &str) {
    scene(s, locale);
    let m = std::sync::Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.browse_source = Some("10".into());
    m.browse_modes = vec![BrowseMode::Latest, BrowseMode::Search];
    m.browse_mode = Some(BrowseMode::Latest);
    m.browse_filters = Some(grimoire_core::BrowseFilters {
        entries: vec![FilterEntry {
            kind: FilterKind::Checkbox,
            name: "Fiction".into(),
            state: Some(FilterState::Checked(true)),
            ..Default::default()
        }],
        ..Default::default()
    });
    receive(s);
    s.browse.filters = Some(Filters::from_model(
        s.startup.state.as_deref().unwrap(),
        false,
    ));
}


#[cfg(test)]
mod tests {
    use super::*;

    use grimoire_core::{BrowseFilters, GlobalSearch, SavedBook, SearchResult, SourceSettingField};
    use rune::Env;
    use serde_json::json as wire;

    #[test]
    fn another_source_check_keeps_catalogue_retry() {
        let mut s = State::default();
        filter_scene(&mut s, "en");
        s.browse.filters = None;
        let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
        m.error = Some("timeout".into());
        m.browser_challenge = Some(grimoire_core::BrowserChallenge {
            url: "https://other.example/".into(),
            site: "other.example".into(),
            retryable: true,
            error: None,
        });
        let nodes = crate::views::updates::tests::capture("verify-other", s, 1280, false);
        assert!(nodes.iter().any(|n| n["key"] == "catalog-retry"));
    }

    #[test]
    fn catalogue_verification_shows_one_banner() {
        for (capture, uncertain) in [("verify", false), ("verify-uncertain", true)] {
            let mut s = State::default();
            filter_scene(&mut s, "en");
            s.browse.filters = None;
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.sources[0].web.as_mut().unwrap().site = "example.org".into();
            m.error = Some("browser_check".into());
            m.browser_challenge = Some(grimoire_core::BrowserChallenge {
                url: "https://example.org/".into(),
                site: "example.org".into(),
                retryable: true,
                error: m.error.clone(),
            });
            if uncertain {
                s.failure = Some(s.i18n.t("sourceBrowser.unknown"));
            }
            let nodes = crate::views::updates::tests::capture(capture, s, 1280, false);
            assert_eq!(
                nodes.iter().filter(|n| n["key"] == "verify-source").count(),
                1
            );
            assert!(
                !nodes
                    .iter()
                    .any(|n| n["key"] == "catalog-retry" || n["key"] == "model-error")
            );
        }
    }

    #[test]
    fn directory_is_local_until_intent_and_mirrors_in_arabic() {
        for (locale, width) in [("en", 1280.), ("ar", 960.)] {
            let mut rt = desktop().headless_runtime((width, 720.), Env::new(locale == "ar", 1.));
            rt.update(move |s, _| scene(s, locale));
            rt.frame(0.);
            assert!(!rt.state.browse.remote);
            assert!(rt.state.browse.loading.is_empty());
            for key in [
                "browse-query",
                "browse-recent",
                "source-menu-10",
                "source-10",
                "source-13",
            ] {
                let (x, y) = rt.find(key).unwrap_or_else(|| panic!("missing {key}"));
                assert!(x > 0. && x < width && y > 0. && y < 720., "{key}: {x} {y}");
            }
            rt.click("source-menu-10");
            rt.frame(0.);
            assert!(rt.find("source-sign-in-10").is_some());
            assert!(rt.find("source-settings-10").is_some());
            rt.click("pin-10");
            rt.frame(0.);
            assert!(!rt.state.browse.pins.contains("10"));
            rt.update(|s, _| {
                s.settings.prefs.content_languages = vec![locale.into()];
                apply_languages(s);
            });
            rt.frame(0.);
            assert!(rt.find("source-13").is_none());
            assert!(!rt.state.browse.remote);
            rt.click("source-11");
            assert!(rt.state.browse.remote);
        }
    }

    #[test]
    fn chinese_tags_survive_settings_browse_and_disk_round_trips() {
        let dir = tempfile::tempdir().unwrap();
        for code in ["zh-CN", "zh-TW"] {
            let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
            rt.update(|s, _| {
                scene(s, "en");
                Arc::make_mut(s.startup.state.as_mut().unwrap()).sources[0].lang =
                    code.to_lowercase();
                s.browse.storage = Some(dir.path().to_owned());
                s.settings.prefs.content_languages = vec![code.to_owned()];
                apply_languages(s);
                s.browse.load(dir.path().to_owned());
            });
            rt.frame(0.);
            assert!(rt.find("source-10").is_some() && rt.find("source-11").is_none());
            assert!(rt.state.browse.matches_language(code));
            rt.update(|s, _| clear_languages(s));
            rt.frame(0.);
            assert!(rt.state.browse.languages.is_empty());
        }
    }

    #[test]
    fn source_login_only_launches_from_explicit_press() {
        use std::sync::atomic::{AtomicBool, Ordering};
        let clicked = Arc::new(AtomicBool::new(false));
        let signal = clicked.clone();
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(move |s, _| {
            scene(s, "en");
            s.set_source_browser(move |src, _| {
                assert_eq!(src.source_id, "10");
                assert_eq!(
                    src.web.as_ref().unwrap().login_url.as_deref(),
                    Some("https://example.org/login")
                );
                signal.store(true, Ordering::Relaxed);
            });
        });
        rt.frame(0.);
        assert!(!clicked.load(Ordering::Relaxed));
        rt.click("source-menu-10");
        rt.frame(0.);
        rt.click("source-sign-in-10");
        assert!(clicked.load(Ordering::Relaxed));
        assert!(!rt.state.browse.remote);
    }

    #[test]
    fn local_history_deduplicates_persists_and_respects_incognito_and_favorites() {
        let dir = std::env::temp_dir().join(format!("rune-browse-test-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut b = Browse {
            storage: Some(dir.clone()),
            ..Default::default()
        };
        b.pins.insert("1".into());
        let mut m = ReaderState {
            view: ViewName::Book,
            book_origin: ViewName::Browse,
            book: Some(SavedBook {
                source_id: "1".into(),
                novel_url: "a".into(),
                novel: Novel {
                    title: "Book A".into(),
                    thumbnail_url: Some("cover a".into()),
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
        m.view = ViewName::Browse;
        b.record(&m);
        m.view = ViewName::Book;
        assert_eq!(b.record(&m).as_deref(), Some("cover a"));
        assert!(b.record(&m).is_none());
        let mut restored = Browse::default();
        restored.load(dir.clone());
        assert_eq!(restored.recent, b.recent);
        assert_eq!(restored.pins, b.pins);
        assert_eq!(restored.recent.len(), 1);
        m.book.as_mut().unwrap().favorite = true;
        restored.record(&m);
        assert!(restored.recent.is_empty());
        fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn cached_covers_decode_offline_and_misses_stay_local() {
        let file = std::env::temp_dir().join(format!("rune-recent-{}.png", std::process::id()));
        let url = "https://example.org/cover.png".to_owned();
        fs::write(
            &file,
            rune::encode_png_rgba8(1, 1, &[80, 120, 160, 255]).unwrap(),
        )
        .unwrap();
        assert!(
            read_image(None, Some(file.clone()), url.clone())
                .await
                .is_some()
        );
        fs::remove_file(&file).unwrap();
        assert!(read_image(None, Some(file), url).await.is_none());
    }

    #[test]
    fn locked_novels_and_uninstalled_sources_stay_out_of_recent() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, "en");
            Arc::make_mut(s.startup.state.as_mut().unwrap()).locked_novels =
                Some(vec!["10:book-0".into()]);
            s.browse.recent[1].source = "404".into();
        });
        rt.frame(0.);
        assert!(rt.find("novel-10:book-0").is_none());
        assert!(rt.find("novel-404:book-1").is_none());
        assert!(rt.find("novel-10:book-2").is_some());
    }

    #[test]
    fn browse_results_keep_search_open_for_quick_add() {
        let cmd = serde_json::to_value(Open::Global.command("11", "book", "Title")).unwrap();
        assert_eq!(
            cmd,
            serde_json::json!({"method":"openBrowsedNovel", "params":{"sourceId":"11","novelUrl":"book","title":"Title"}})
        );
        let source = serde_json::to_value(Open::Source.command("11", "book", "Title")).unwrap();
        assert_eq!(
            source,
            serde_json::json!({"method":"details", "params":{"novelUrl":"book"}})
        );
        assert!(matches!(
            Open::Recent.command("11", "book", "Title"),
            Command::OpenBrowsedNovel { .. }
        ));
        let add = serde_json::to_value(Command::SetQuickViewLibrary { in_library: true }).unwrap();
        assert_eq!(add["params"]["inLibrary"], true);
    }

    #[test]
    fn global_search_groups_and_handles_partial_failure() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.global_search = GlobalSearch {
                query: "Sky".into(),
                pending: 2,
                results: vec![
                    SearchResult {
                        source_id: "10".into(),
                        name: "Northstar".into(),
                        novels: vec![Novel {
                            url: "sky".into(),
                            title: "Sky".into(),
                            ..Default::default()
                        }],
                        ..Default::default()
                    },
                    SearchResult {
                        source_id: "11".into(),
                        name: "Moonlight".into(),
                        error: Some("Offline".into()),
                        ..Default::default()
                    },
                ],
                ..Default::default()
            };
            m.library.push(SavedBook {
                source_id: "10".into(),
                novel_url: "sky".into(),
                ..Default::default()
            });
        });
        rt.frame(0.);
        for key in [
            "see-all-10",
            "novel-10:sky",
            "retry-global-search",
            "pending-12",
            "pending-13",
        ] {
            assert!(rt.find(key).is_some(), "{key}");
        }
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("In library"))
        );
        rt.click("pinned-results");
        assert!(rt.find("pending-12").is_none());
    }

    #[test]
    fn catalog_layout_and_nested_filters_round_trip() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.browse_source = Some("10".into());
            m.browse_mode = Some(BrowseMode::Latest);
            m.browse_modes = vec![BrowseMode::Popular, BrowseMode::Latest, BrowseMode::Search];
            m.browse_has_more = true;
            m.novels.push(Novel {
                title: "River".into(),
                url: "river".into(),
                ..Default::default()
            });
            m.browse_filters = Some(BrowseFilters {
                entries: vec![FilterEntry {
                    kind: FilterKind::Group,
                    name: "Genres".into(),
                    children: vec![
                        FilterEntry {
                            kind: FilterKind::Checkbox,
                            name: "Fiction".into(),
                            state: Some(FilterState::Checked(false)),
                            default: Some(FilterState::Checked(false)),
                            ..Default::default()
                        },
                        FilterEntry {
                            kind: FilterKind::Text,
                            name: "Author".into(),
                            state: Some(FilterState::Text("A".into())),
                            ..Default::default()
                        },
                    ],
                    ..Default::default()
                }],
                ..Default::default()
            });
            receive(s);
        });
        rt.frame(0.);
        for key in ["browse-modes", "browse-more", "novel-10:river"] {
            assert!(rt.find(key).is_some(), "{key}");
        }
        rt.click("browse-list-view");
        assert!(rt.state.browse.list);
        rt.click("browse-filters");
        rt.frame(0.);
        rt.settle_all();
        rt.frame(0.);
        assert!(rt.find("filter-drawer-close").is_some());
        rt.key(rune::Key::Escape.into());
        rt.frame(0.);
        assert!(rt.state.browse.filters.is_none());
        rt.click("browse-filters");
        rt.frame(0.);
        rt.click("f-0-group");
        rt.frame(0.);
        rt.click("f-0-0");
        let draft = rt.state.browse.filters.as_ref().unwrap();
        let entries = &rt
            .state
            .startup
            .state
            .as_ref()
            .unwrap()
            .browse_filters
            .as_ref()
            .unwrap()
            .entries;
        let command = Command::ApplyFilters {
            filters: draft.inputs(entries, "f"),
            query: String::new(),
        };
        let packet = serde_json::to_value(command).unwrap();
        assert_eq!(
            packet["params"]["filters"],
            wire!([{"state":null,"children":[{"state":true,"children":[]},{"state":"A","children":[]}]}])
        );
        rt.click("filters-reset");
        rt.click("filters-apply");
        assert!(rt.state.browse.filters.is_none());
    }

    #[test]
    fn browse_dialogs_show_only_localized_failures() {
        for quick in [false, true] {
            let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
            rt.update(move |s, _| {
                scene(s, "en");
                let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
                let error = Some("InternalException".into());
                if quick {
                    m.quick_view = Some(grimoire_core::QuickView {
                        error,
                        ..Default::default()
                    });
                } else {
                    m.source_settings = Some(SourceSettingsPanel {
                        source_id: "10".into(),
                        name: "Northstar".into(),
                        problem: error,
                        ..Default::default()
                    });
                }
            });
            rt.frame(0.);
            let messages = rt
                .elements()
                .into_iter()
                .filter_map(|e| e.text)
                .collect::<Vec<_>>();
            assert!(messages.contains(&rt.state.i18n.t("errors.actionFailed")));
            assert!(!messages.iter().any(|t| t.contains("InternalException")));
        }
    }

    #[test]
    fn source_settings_keep_drafts_private_and_discard_on_close() {
        let mut rt = desktop().headless_runtime((960., 720.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, "en");
            Arc::make_mut(s.startup.state.as_mut().unwrap()).source_settings =
                Some(SourceSettingsPanel {
                    source_id: "10".into(),
                    name: "Northstar".into(),
                    can_validate: true,
                    fields: vec![
                        SourceSettingField {
                            key: "token".into(),
                            title: "Access".into(),
                            r#type: SourceSettingType::Password,
                            value: "not-displayed".into(),
                            has_value: true,
                            ..Default::default()
                        },
                        SourceSettingField {
                            key: "switch".into(),
                            title: "Full titles".into(),
                            ..Default::default()
                        },
                    ],
                    ..Default::default()
                });
            receive(s);
        });
        rt.frame(0.);
        assert!(rt.find("source-settings-dialog").is_some());
        let edit = &rt.state.browse.settings.edits["token"];
        assert!(edit.is_secure() && edit.text.is_empty());
        assert!(rt.find("switch-switch").is_some());
        rt.click("settings-reset");
        rt.frame(0.);
        assert!(rt.find("confirm").is_some());
        assert!(rt.find("cancel").is_some());
        rt.update(|s, _| {
            Arc::make_mut(s.startup.state.as_mut().unwrap()).source_settings = None;
            receive(s);
        });
        assert!(rt.state.browse.settings.edits.is_empty());
    }
}
