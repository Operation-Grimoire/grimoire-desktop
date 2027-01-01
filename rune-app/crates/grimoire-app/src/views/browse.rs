//! Installed sources, global search and a single source's catalog.
use super::*;
use grimoire_core::{
    BrowseFiltersStatus, BrowseMode, BrowseSource, FilterEntry, FilterInput, FilterKind,
    FilterState, Novel, SortValue, SourceSettingType, SourceSettingsPanel,
};
use grimoire_theme::components::content_chrome_padding;
use grimoire_theme::{Colors, META, TITLE};
use rune::{
    Direction, Icon, Pixels, ScrollSpec, SurfaceFit, Tx,
    rune_json::{self, Value, json},
};
use std::{
    collections::{BTreeSet, HashSet, VecDeque},
    fs,
    hash::{DefaultHasher, Hash, Hasher},
    path::{Path, PathBuf},
};

const HISTORY_LIMIT: usize = 200;
const PIN: Icon = Icon {
    name: "source-pin",
    view: 24.,
    body: r#"<path d="m15 3 6 6-3 1-4 5v4l-9-9h4l5-4zM9 15l-6 6" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" stroke-linecap="round"/>"#,
};
const GEAR: Icon = Icon {
    name: "source-settings",
    view: 24.,
    body: r#"<path d="M10 2h4l.6 2.5 2 .9L19 4l2 3-1.6 2.2.6 2.1 2 1v3l-2.6.5-1.3 2 .7 2-3.4 2-1.7-2h-3.4l-1.7 2-3.4-2 .7-2-1.3-2-2.6-.5v-3l2-1 .6-2.1L3 7l2-3 2.4 1.4 2-.9z" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round"/><circle cx="12" cy="12" r="3.4" stroke="currentColor" stroke-width="1.6" fill="none"/>"#,
};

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
    languages_open: bool,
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

fn picture(s: &State, url: Option<&str>, remote: bool, face: El, fallback: El) -> El {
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

pub(super) fn mark(s: &State, t: &Theme, name: &str, url: Option<&str>, remote: bool) -> El {
    let c = &t.colors;
    picture(
        s,
        url,
        remote,
        el().size(40., 40.)
            .center()
            .fill(c.accent_soft)
            .clip_rounded(10.),
        text(
            name.chars()
                .next()
                .unwrap_or('?')
                .to_uppercase()
                .to_string(),
        )
        .color(c.accent)
        .font(TITLE),
    )
}

pub(super) fn heading(t: &Theme, label: String) -> El {
    text(label)
        .font(TITLE)
        .color(t.colors.text_primary)
        .dir(Direction::Auto)
        .truncate()
}

pub(super) fn note(t: &Theme, label: impl Into<String>) -> El {
    text(label.into())
        .font(META)
        .color(t.colors.text_secondary)
        .wrap()
}

pub(super) fn button(
    t: &Theme,
    key: impl Into<String>,
    label: String,
    active: bool,
    press: impl Fn(&mut State) + 'static,
) -> El {
    let c = &t.colors;
    ActionButton::Ghost
        .build(c, label, press)
        .key(key.into())
        .fill(if active {
            c.accent_soft
        } else {
            rune::Color::TRANSPARENT
        })
        .px(11.)
}

pub(super) fn choice_button(
    t: &Theme,
    key: impl Into<String>,
    label: String,
    active: bool,
    press: impl Fn(&mut State) + 'static,
) -> El {
    let visible = if active {
        format!("✓ {label}")
    } else {
        label.clone()
    };
    button(t, key, visible, active, press)
        .label(label)
        .a11y_selected(active)
}

pub(super) fn disabled(e: El, off: bool) -> El {
    if off {
        e.disabled(true).opacity(0.48)
    } else {
        e
    }
}

pub(super) fn scroll() -> El {
    col()
        .grow(1.)
        .min_h(0.)
        .scroll(ScrollSpec::default())
        .px(space::PAGE)
        .pt(8.)
        .pb(28.)
        .gap(20.)
}

pub(super) fn panel(c: &Colors) -> El {
    col()
        .fill(c.bg_surface)
        .border_sides([1.; 4], c.border_hairline)
        .radius(12.)
        .padding(16.)
        .gap(10.)
}

fn multi(code: &str) -> bool {
    matches!(
        code.trim().to_lowercase().as_str(),
        "" | "multi" | "all" | "mul" | "und" | "xx"
    )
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

pub(super) fn language_button(s: &State, t: &Theme) -> El {
    let n = s.browse.languages.len();
    let mut label = s.i18n.t(if n == 0 {
        "extensions.allLanguages"
    } else {
        "extensions.contentLanguages"
    });
    if n > 0 {
        label.push_str(&format!(" ({n})"))
    }
    button(
        t,
        "content-languages",
        label,
        s.browse.languages_open,
        |s| s.browse.languages_open = !s.browse.languages_open,
    )
}

pub(super) fn languages(s: &State, m: &ReaderState, t: &Theme) -> El {
    let codes: BTreeSet<_> = m
        .sources
        .iter()
        .map(|x| &x.lang)
        .chain(m.extension_rows.iter().map(|x| &x.lang))
        .chain(&s.browse.languages)
        .filter(|code| !multi(code))
        .map(|code| code.trim().to_lowercase())
        .collect();
    row()
        .w_full()
        .flex_wrap()
        .gap(6.)
        .child(choice_button(
            t,
            "language-all",
            s.i18n.t("extensions.allLanguages"),
            s.browse.languages.is_empty(),
            |s| {
                clear_languages(s);
            },
        ))
        .children(codes.into_iter().map(|code| {
            choice_button(
                t,
                format!("language-{code}"),
                language(s, &code),
                s.browse.languages.contains(&code),
                move |s| {
                    if !s.browse.languages.remove(&code) {
                        s.browse.languages.insert(code.clone());
                    }
                    save_languages(s);
                },
            )
        }))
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
pub(super) fn filtered(s: &State) -> bool {
    !s.browse.languages.is_empty()
}

fn action_icon(
    t: &Theme,
    glyph: &'static Icon,
    key: String,
    label: String,
    active: bool,
    act: impl Fn(&mut State) + 'static,
) -> El {
    let c = &t.colors;
    el().key(key)
        .role("button")
        .label(label)
        .focusable(true)
        .focus_ring(2., 1., c.accent)
        .size(32., 32.)
        .radius(7.)
        .center()
        .hover_fill(c.row_hover)
        .on_press(act)
        .child(icon(glyph, 18.).color(if active { c.accent } else { c.text_secondary }))
}

pub(super) fn settings_button(s: &State, t: &Theme, source: &BrowseSource) -> El {
    let source_id = source.source_id.clone();
    action_icon(
        t,
        &GEAR,
        format!("source-settings-{source_id}"),
        s.i18n
            .t_args("browse.sourceSettingsNamed", &[("source", &source.name)]),
        false,
        move |s| {
            s.send(Command::OpenSourceSettings {
                source_id: source_id.clone(),
            })
        },
    )
}

fn source_actions(s: &State, m: &ReaderState, t: &Theme, source: &BrowseSource) -> El {
    let id = source.source_id.clone();
    let pinned = s.browse.pins.contains(&id);
    let mut actions = row().center_y().gap(2.);
    if let Some(web) = &source.web {
        let source = source.clone();
        let url = web
            .login_url
            .clone()
            .unwrap_or_else(|| web.base_url.clone());
        let label = s.i18n.t(if web.login_url.is_some() {
            "webMenu.logIn"
        } else {
            "common.openInBrowser"
        });
        actions = actions.child(disabled(
            ActionButton::Ghost
                .build(&t.colors, label, move |s: &mut State, tx: &mut Tx| {
                    if let Some(open) = &s.browse.browser {
                        open(&source, tx);
                    } else if url.starts_with("https://") || url.starts_with("http://") {
                        s.error = tx.open_url_redacted(&url).is_err();
                    }
                })
                .px(4.)
                .key(format!("source-sign-in-{id}")),
            m.offline,
        ));
    }
    if source.configurable == Some(true) {
        actions = actions.child(settings_button(s, t, source));
    }
    actions.child(action_icon(
        t,
        &PIN,
        format!("pin-{id}"),
        s.i18n.t(if pinned { "browse.unpin" } else { "browse.pin" }),
        pinned,
        move |s| {
            if !s.browse.pins.remove(&id) {
                s.browse.pins.insert(id.clone());
            }
            if s.browse.pins.is_empty() {
                s.browse.pinned_only = false;
            }
            s.browse.save();
        },
    ))
}

fn source_mark(s: &State, m: &ReaderState, t: &Theme, source: &BrowseSource) -> El {
    let url = source
        .pkg
        .as_ref()
        .and_then(|pkg| m.extension_rows.iter().find(|r| r.pkg == *pkg))
        .and_then(|r| r.icon_url.as_deref());
    mark(
        s,
        t,
        &source.name,
        url,
        m.browse_source.is_some() && s.browse.remote,
    )
}

fn select(s: &mut State, source_id: String, query: String) {
    s.browse.remote = true;
    s.browse.catalog = TextEdit::new(query.clone());
    s.send(Command::SelectSource { source_id, query })
}

fn tile(s: &State, m: &ReaderState, t: &Theme, source: &BrowseSource) -> El {
    let c = &t.colors;
    let id = source.source_id.clone();
    let open = row()
        .grow(1.)
        .min_w(0.)
        .gap(9.)
        .center_y()
        .key(format!("source-{id}"))
        .role("button")
        .label(source.name.clone())
        .focusable(true)
        .focus_ring(2., 1., c.accent)
        .child(source_mark(s, m, t, source))
        .child(
            col()
                .items_start()
                .grow(1.)
                .min_w(0.)
                .gap(2.)
                .child(
                    text(source.name.clone())
                        .dir(Direction::Auto)
                        .color(c.text_primary)
                        .font(TITLE)
                        .wrap(),
                )
                .child(note(t, language(s, &source.lang))),
        )
        .on_press(move |s: &mut State| select(s, id.clone(), String::new()));
    row()
        .key(format!("source-tile-{}", source.source_id))
        .min_h(70.)
        .min_w(320.)
        .grow(1.)
        .px(12.)
        .py(10.)
        .gap(6.)
        .center_y()
        .fill(c.bg_surface)
        .hover_fill(c.bg_surface_hover)
        .radius(10.)
        .border_sides([1.; 4], c.border_hairline)
        .child(disabled(open, m.offline))
        .child(source_actions(s, m, t, source))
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

fn search_bar(s: &State, m: &ReaderState, t: &Theme, source: Option<&BrowseSource>) -> El {
    let i = &s.i18n;
    let (query, placeholder, clear) = match source {
        Some(src) => (
            &s.browse.catalog,
            i.t_args("browse.searchPlaceholder", &[("source", &src.name)]),
            !m.browse_query.is_empty(),
        ),
        None => (
            &s.browse.global,
            i.t("browse.searchInstalled"),
            !m.global_search.query.is_empty(),
        ),
    };
    let catalog = source.is_some();
    let field = SearchInput::field(query, &placeholder)
        .width(None)
        .on_edit(move |s: &mut State| {
            if catalog {
                &mut s.browse.catalog
            } else {
                &mut s.browse.global
            }
        })
        .on_submit(|s: &mut State, _| search(s))
        .build(&t.kit)
        .key("browse-query");
    let mut bar = row()
        .gap(10.)
        .center_y()
        .child(el().grow(1.).min_w(0.).child(field));
    if clear {
        bar = bar.child(button(
            t,
            "browse-clear",
            i.t("common.clear"),
            false,
            move |s| {
                if catalog {
                    s.browse.catalog = TextEdit::default();
                    if let Some(&mode) = s.browse.modes.first() {
                        s.send(Command::SetBrowseMode { mode })
                    }
                } else {
                    s.browse.global = TextEdit::default();
                    s.browse.pinned_only = false;
                    s.browse.remote = false;
                    s.send(Command::ClearGlobalSearch)
                }
            },
        ));
    }
    bar.child(disabled(
        ActionButton::Primary
            .build(&t.colors, i.t("common.search"), search)
            .key("browse-search"),
        m.offline || m.busy || query.text.trim().is_empty(),
    ))
}

enum Open {
    Recent,
    Global,
    Source,
}

impl Open {
    fn command(&self, id: &str, url: &str, title: &str) -> Command {
        let (source_id, novel_url) = (id.to_owned(), url.to_owned());
        match self {
            Self::Recent => Command::OpenBrowsedNovel {
                source_id,
                novel_url,
                title: title.to_owned(),
            },
            Self::Global | Self::Source => Command::OpenQuickView {
                source_id,
                novel_url,
            },
        }
    }
}

fn book(s: &State, m: &ReaderState, t: &Theme, source: &str, n: &Novel, kind: Open) -> El {
    let c = &t.colors;
    let saved = m
        .library
        .iter()
        .any(|b| b.source_id == source && b.novel_url == n.url);
    let list = s.browse.list && matches!(kind, Open::Source);
    let recent = matches!(kind, Open::Recent);
    let (w, h) = if list {
        (42., 60.)
    } else if recent {
        (126., 166.)
    } else {
        (148., 208.)
    };
    let cover = picture(
        s,
        n.thumbnail_url.as_deref(),
        !recent,
        el().size(w, h)
            .clip_rounded(9.)
            .center()
            .fill(c.accent_soft),
        icon(&icons::BOOK, w * 0.62).color(c.accent),
    );
    let mut info = col().items_start().gap(3.).min_w(0.).child(
        text(n.title.clone())
            .font(BODY)
            .color(c.text_primary)
            .dir(Direction::Auto)
            .truncate(),
    );
    if list && let Some(author) = &n.author {
        info = info.child(
            text(author.clone())
                .font(META)
                .color(c.text_secondary)
                .dir(Direction::Auto)
                .truncate(),
        );
    }
    if saved {
        info = info.child(
            el().radius(5.).fill(c.accent_soft).px(6.).py(2.).child(
                text(s.i18n.t("browse.inLibrary"))
                    .font(META)
                    .color(c.accent),
            ),
        );
    }
    let face = if list {
        row()
            .w_full()
            .center_y()
            .gap(12.)
            .child(cover)
            .child(info.grow(1.))
    } else {
        col().w(w).gap(6.).child(cover).child(info)
    };
    let (id, url, title) = (source.to_owned(), n.url.clone(), n.title.clone());
    face.key(format!("novel-{id}:{url}"))
        .role("button")
        .label(n.title.clone())
        .focusable(true)
        .focus_ring(2., 2., c.accent)
        .hover_fill(c.row_hover)
        .radius(8.)
        .on_press(move |s: &mut State| s.send(kind.command(&id, &url, &title)))
}

fn directory(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let b = &s.browse;
    let mut body = scroll().key("browse-directory");
    if b.languages_open {
        body = body.child(languages(s, m, t));
    }
    if m.offline {
        body = body.child(
            row()
                .center_y()
                .gap(8.)
                .child(note(t, i.t("browse.offlineSearch")))
                .child(button(t, "go-online", i.t("browse.goOnline"), false, |s| {
                    s.send(Command::Offline { offline: false })
                })),
        );
    }
    if m.sources.is_empty() {
        return body
            .child(heading(t, i.t("browse.noSources")))
            .child(note(t, i.t("browse.noSourcesHint")))
            .child(
                ActionButton::Primary
                    .build(
                        &t.colors,
                        i.t("browse.manageExtensions"),
                        |s: &mut State| s.dispatch(ShellAction::Navigate(Route::Extensions)),
                    )
                    .key("manage-extensions"),
            );
    }
    let mut visible: Vec<_> = m
        .sources
        .iter()
        .filter(|src| b.matches_language(&src.lang))
        .collect();
    visible.sort_by_key(|src| (src.lang.clone(), src.name.to_lowercase()));
    let installed = if i.t("browse.pinned") == i.t("extensions.installed") {
        "tours.browse.sources.title"
    } else {
        "extensions.installed"
    };
    for (pinned, key) in [(true, "browse.pinned"), (false, installed)] {
        let rows: Vec<_> = visible
            .iter()
            .filter(|src| b.pins.contains(&src.source_id) == pinned)
            .collect();
        if rows.is_empty() {
            continue;
        }
        body = body.child(
            col()
                .gap(10.)
                .key(if pinned { "pinned" } else { "installed" })
                .child(heading(t, i.t(key)))
                .child(
                    row()
                        .flex_wrap()
                        .w_full()
                        .gap(10.)
                        .children(rows.into_iter().map(|src| tile(s, m, t, src))),
                ),
        );
    }
    if visible.len() < m.sources.len() {
        body = body.child(note(
            t,
            i.t_args(
                "browse.hiddenByLanguage",
                &[("count", &(m.sources.len() - visible.len()).to_string())],
            ),
        ));
    }
    if m.history_recording {
        let recent: Vec<_> = b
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
        if !recent.is_empty() {
            let mut title = row()
                .center_y()
                .child(heading(t, i.t("browse.recentlyViewed")).grow(1.));
            if recent.len() > 6 {
                let label = if b.expanded {
                    i.t("browse.showLess")
                } else {
                    i.t_args("browse.showAll", &[("count", &recent.len().to_string())])
                };
                title = title.child(button(t, "recent-all", label, false, |s| {
                    s.browse.expanded = !s.browse.expanded
                }));
            }
            body = body.child(
                col().gap(10.).key("browse-recent").child(title).child(
                    row().w_full().flex_wrap().gap(16.).children(
                        recent
                            .into_iter()
                            .take(if b.expanded { HISTORY_LIMIT } else { 6 })
                            .map(|r| {
                                book(
                                    s,
                                    m,
                                    t,
                                    &r.source,
                                    &Novel {
                                        url: r.url.clone(),
                                        title: r.title.clone(),
                                        thumbnail_url: r.cover.clone(),
                                        ..Default::default()
                                    },
                                    Open::Recent,
                                )
                            }),
                    ),
                ),
            );
        }
    }
    body
}

fn results(s: &State, m: &ReaderState, t: &Theme) -> El {
    let g = &m.global_search;
    let i = &s.i18n;
    let mut body = scroll().key(format!("global-{}", g.query));
    if s.browse.languages_open {
        body = body.child(languages(s, m, t));
    }
    let pinned = |id: &str| s.browse.pins.contains(id);
    let can_filter = g.results.iter().any(|r| pinned(&r.source_id));
    let only = can_filter && s.browse.pinned_only;
    if can_filter {
        body = body.child(row().child(choice_button(
            t,
            "pinned-results",
            i.t("browse.pinned"),
            only,
            move |s| s.browse.pinned_only = !only,
        )));
    }
    let mut found = false;
    for r in g.results.iter().filter(|r| !only || pinned(&r.source_id)) {
        if r.novels.is_empty() && r.error.is_none() {
            continue;
        }
        let id = r.source_id.clone();
        let query = g.query.clone();
        let mut group = col().gap(8.).key(format!("result-{id}")).child(
            row()
                .gap(12.)
                .center_y()
                .child(heading(t, r.name.clone()).grow(1.))
                .child(disabled(
                    button(
                        t,
                        format!("see-all-{id}"),
                        i.t("browse.seeAll"),
                        false,
                        move |s| select(s, id.clone(), query.clone()),
                    ),
                    m.offline,
                )),
        );
        if r.error.is_some() {
            group = group.child(
                row()
                    .center_y()
                    .gap(12.)
                    .child(
                        note(t, i.t("errors.actionFailed"))
                            .color(t.colors.danger)
                            .grow(1.),
                    )
                    .child(disabled(
                        button(
                            t,
                            format!("retry-{}", r.source_id),
                            i.t("common.retry"),
                            false,
                            |s| {
                                s.browse.remote = true;
                                s.send(Command::RetryGlobalSearch)
                            },
                        ),
                        g.pending > 0 || m.offline || m.busy,
                    )),
            );
        } else {
            found = true;
            group = group.child(
                row().flex_wrap().gap(14.).w_full().children(
                    r.novels
                        .iter()
                        .map(|n| book(s, m, t, &r.source_id, n, Open::Global)),
                ),
            );
        }
        body = body.child(group);
    }
    if g.pending > 0 {
        body = body.child(note(
            t,
            i.t_args("browse.searching", &[("count", &g.pending.to_string())]),
        ));
        // The host sends completed source IDs and a pending count. Only identify
        // remaining sources when that count accounts for every eligible source.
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
            .collect();
        if pending.len() == g.pending as usize {
            for src in pending
                .into_iter()
                .filter(|src| !only || pinned(&src.source_id))
            {
                body = body.child(
                    row()
                        .gap(12.)
                        .key(format!("pending-{}", src.source_id))
                        .child(heading(t, src.name.clone()))
                        .child(note(t, i.t("common.loading"))),
                );
            }
        }
    } else if !found {
        body = body.child(note(
            t,
            i.t(if g.results.is_empty() && g.skipped > 0 {
                "browse.noSearchableInLanguages"
            } else {
                "browse.noResults"
            }),
        ));
    }
    if g.skipped > 0 {
        body = body.child(note(
            t,
            i.t_args("browse.skipped", &[("count", &g.skipped.to_string())]),
        ));
    }
    body
}

fn catalog(s: &State, m: &ReaderState, t: &Theme, source: &BrowseSource) -> El {
    let i = &s.i18n;
    let (chrome_left, chrome_right) = content_chrome_padding();
    let mut page = col().grow(1.).min_h(0.).child(
        row()
            .h(76.)
            .pl(space::PAGE + chrome_left)
            .pr(space::PAGE + chrome_right)
            .center_y()
            .gap(12.)
            .window_drag()
            .child(button(t, "browse-back", i.t("browse.title"), false, |s| {
                s.send(Command::ShowGlobalSearch)
            }))
            .child(source_mark(s, m, t, source))
            .child(heading(t, source.name.clone()).grow(1.))
            .child(source_actions(s, m, t, source)),
    );
    if m.offline {
        return page.child(
            scroll()
                .child(note(t, i.t("browse.offlineSource")))
                .child(button(t, "online", i.t("browse.goOnline"), false, |s| {
                    s.send(Command::Offline { offline: false })
                })),
        );
    }
    if m.browse_modes.is_empty() {
        return page.child(scroll().child(note(t, i.t("browse.noCatalog"))));
    }
    let mut tabs = row().w_full().center_y().flex_wrap().gap(6.);
    for (mode, key) in [
        (BrowseMode::Popular, "browse.popular"),
        (BrowseMode::Latest, "browse.latest"),
        (BrowseMode::Search, "common.search"),
    ] {
        if m.browse_modes.contains(&mode) {
            tabs = tabs.child(disabled(
                choice_button(t, key, i.t(key), m.browse_mode == Some(mode), move |s| {
                    s.browse.catalog = TextEdit::default();
                    s.browse.remote = true;
                    s.send(Command::SetBrowseMode { mode });
                }),
                m.busy,
            ));
        }
    }
    if let Some(f) = &m.browse_filters {
        tabs = tabs.child(choice_button(
            t,
            "browse-filters",
            i.t("browse.filters"),
            f.applied,
            |s| {
                if let Some(m) = &s.startup.state {
                    s.browse.filters = Some(Filters::from_model(m, false));
                }
            },
        ));
        if f.applied {
            tabs = tabs.child(disabled(
                button(t, "clear-filters", i.t("common.clearFilters"), false, |s| {
                    s.send(Command::ClearFilters)
                }),
                m.busy,
            ));
        }
    }
    let list = s.browse.list;
    tabs = tabs.child(el().grow(1.)).child(button(
        t,
        "browse-layout",
        i.t(if list {
            "browse.showGrid"
        } else {
            "browse.showList"
        }),
        false,
        |s| {
            s.browse.list = !s.browse.list;
            s.browse.save();
        },
    ));
    let mut toolbar = col().gap(10.).px(space::PAGE).pb(12.).child(tabs);
    if m.browse_modes.contains(&BrowseMode::Search) {
        toolbar = toolbar.child(search_bar(s, m, t, Some(source)));
    }
    page = page.child(toolbar);
    let mut body = scroll().key(format!(
        "catalog-{}-{:?}-{}",
        source.source_id, m.browse_mode, m.browse_query
    ));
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
    if let Some(error) = &m.error
        && !verifying
    {
        body = body
            .child(note(t, s.action_failure(error)).color(t.colors.danger))
            .child(button(
                t,
                "catalog-retry",
                i.t("common.retry"),
                false,
                |s| s.send(Command::Browse),
            ));
    } else if m.novels.is_empty() && !verifying {
        let waiting = m.browse_mode == Some(BrowseMode::Search)
            && m.browse_query.is_empty()
            && !m.browse_filters.as_ref().is_some_and(|f| f.applied);
        body = body.child(note(
            t,
            i.t(if m.busy {
                "common.loading"
            } else if waiting {
                "browse.enterTitle"
            } else {
                "browse.noTitles"
            }),
        ));
    }
    let grid = if list { col() } else { row().flex_wrap() };
    body = body.child(
        grid.w_full().gap(16.).children(
            m.novels
                .iter()
                .map(|n| book(s, m, t, &source.source_id, n, Open::Source)),
        ),
    );
    if m.browse_has_more {
        body = body.child(disabled(
            button(
                t,
                "browse-more",
                i.t(if m.busy {
                    "common.loading"
                } else {
                    "browse.loadMore"
                }),
                false,
                |s| s.send(Command::LoadMore),
            ),
            m.busy,
        ));
    }
    page.child(body)
}

pub fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let mut page = if let Some(src) = m
        .sources
        .iter()
        .find(|x| Some(&x.source_id) == m.browse_source.as_ref())
    {
        catalog(s, m, t, src)
    } else {
        let mut page = col().grow(1.).min_h(0.).child(SectionHeader::build(
            &t.colors,
            i.t("browse.title"),
            language_button(s, t),
        ));
        if !m.sources.is_empty() {
            page = page.child(
                col()
                    .px(space::PAGE)
                    .pb(14.)
                    .child(search_bar(s, m, t, None)),
            );
        }
        page.child(
            if m.global_search.query.is_empty() || m.sources.is_empty() {
                directory(s, m, t)
            } else {
                results(s, m, t)
            },
        )
    };
    let mut layer = Vec::new();
    if let (Some(f), Some(host)) = (&s.browse.filters, &m.browse_filters) {
        let mut content = col().gap(12.);
        let ready = matches!(
            host.status,
            BrowseFiltersStatus::Ready | BrowseFiltersStatus::Loaded
        );
        if !ready {
            let loading = host.status == BrowseFiltersStatus::Loading;
            content = content
                .child(note(
                    t,
                    i.t(if host.error.is_some() {
                        "errors.actionFailed"
                    } else {
                        "filters.needLoad"
                    }),
                ))
                .child(disabled(
                    button(
                        t,
                        "load-options",
                        i.t(if loading {
                            "filters.loadingOptions"
                        } else {
                            "filters.loadOptions"
                        }),
                        false,
                        |s| s.send(Command::LoadFilterOptions),
                    ),
                    loading || m.busy,
                ));
        } else {
            if host.search_with_filters {
                content = content.child(
                    SearchInput::field(&f.query, &i.t("filters.titleField"))
                        .width(None)
                        .on_edit_opt(|s: &mut State| {
                            s.browse.filters.as_mut().map(|d| &mut d.query)
                        })
                        .build(&t.kit)
                        .key("filter-title"),
                );
            }
            content = controls(s, t, content, &host.entries, "f");
        }
        let footer = row()
            .gap(8.)
            .child(disabled(
                button(t, "filters-reset", i.t("filters.reset"), false, |s| {
                    if let Some(m) = &s.startup.state {
                        s.browse.filters = Some(Filters::from_model(m, true));
                    }
                }),
                !ready,
            ))
            .child(disabled(
                ActionButton::Primary
                    .build(&t.colors, i.t("common.apply"), |s: &mut State| {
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
                    .key("filters-apply"),
                !ready || m.busy,
            ));
        // Overlay the trailing edge so the listing never loses its minimum width.
        let (drawer_left, drawer_right) = content_chrome_padding();
        let drawer = col()
            .modal_tx(true, |s: &mut State, tx| {
                s.browse.filters = None;
                tx.focus("browse-filters", true);
            })
            .role("dialog")
            .label(i.t("filters.title"))
            .focus_return("browse-filters")
            .on_mount(|_: &mut State, tx: &mut Tx| tx.focus("filters-close", true))
            .w(340. + drawer_left + drawer_right)
            .max_w_full()
            .h_full()
            .fill(t.colors.bg_surface)
            .pl(16. + drawer_left)
            .pr(16. + drawer_right)
            .pt(16.)
            .pb(16.)
            .gap(12.)
            .child(
                row()
                    .center_y()
                    .child(heading(t, i.t("filters.title")).grow(1.))
                    .child(button(
                        t,
                        "filters-close",
                        i.t("common.close"),
                        false,
                        |s| s.browse.filters = None,
                    )),
            )
            .child(content.grow(1.).min_h(0.).scroll(ScrollSpec::default()))
            .child(footer);
        page = page.child(
            row()
                .absolute(0., 0.)
                .w_full()
                .h_full()
                .justify_end()
                .child(
                    el().grow(1.)
                        .h_full()
                        .fill(rune::Color::srgb(0).alpha(0.22))
                        .key("filters-scrim")
                        .label(i.t("common.close"))
                        .on_press(|s: &mut State| s.browse.filters = None),
                )
                .child(drawer.key("filter-drawer")),
        );
    }
    if let Some(q) = &m.quick_view {
        let id = q.id;
        let saved = m
            .library
            .iter()
            .any(|b| b.favorite && b.source_id == q.source_id && b.novel_url == q.novel_url);
        let c = &t.colors;
        let mut body = col()
            .gap(10.)
            .child(heading(t, q.novel.title.clone()))
            .child(note(t, q.source_name.clone()));
        if let Some(description) = q
            .novel
            .description
            .as_deref()
            .map(crate::rich_text::plain_text)
            && !description.is_empty()
        {
            body = body.child(note(t, description));
        }
        if q.loading {
            body = body.child(note(t, i.t("quickView.loadingDetails")));
        }
        if let Some(n) = q.chapter_count {
            body = body.child(note(
                t,
                i.t_args("common.chapterCount", &[("count", &n.to_string())]),
            ));
        }
        if q.error.is_some() {
            body = body.child(note(t, i.t("errors.actionFailed")));
        }
        dialog(s, "quick-view", i.t("quickView.title"))
            .on_close(|s: &mut State| s.send(Command::CloseQuickView))
            .child(body)
            .footer(
                row()
                    .gap(8.)
                    .flex_wrap()
                    .child(
                        ActionButton::Secondary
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
                            .disabled(m.busy || q.loading)
                            .key("quick-toggle"),
                    )
                    .child(
                        ActionButton::Primary
                            .build(c, i.t("quickView.openDetails"), |s: &mut State| {
                                s.send(Command::OpenQuickViewDetails)
                            })
                            .disabled(m.busy),
                    ),
            )
            .build(&t.kit, &mut layer);
    }
    settings_dialog(s, m, t, &mut layer);
    page.children(layer)
}

#[derive(Default)]
struct Filters {
    status: BrowseFiltersStatus,
    query: TextEdit,
    edits: HashMap<String, TextEdit>,
    values: HashMap<String, FilterState>,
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

fn controls(s: &State, t: &Theme, mut body: El, entries: &[FilterEntry], prefix: &str) -> El {
    let f = s.browse.filters.as_ref().unwrap();
    for (ix, e) in entries.iter().enumerate() {
        let key = format!("{prefix}-{ix}");
        let val = f.values.get(&key);
        let set = |v: FilterState| {
            let key = key.clone();
            move |s: &mut State| {
                if let Some(f) = &mut s.browse.filters {
                    f.values.insert(key.clone(), v.clone());
                }
            }
        };
        match e.kind {
            FilterKind::Separator => body = body.child(el().h(1.).fill(t.colors.border_hairline)),
            FilterKind::Unsupported => {}
            FilterKind::Header => body = body.child(heading(t, e.name.clone())),
            FilterKind::Group => {
                body = controls(
                    s,
                    t,
                    body.child(heading(t, e.name.clone())),
                    &e.children,
                    &key,
                )
            }
            FilterKind::Text => {
                if let Some(edit) = f.edits.get(&key) {
                    body = body.child(note(t, &e.name)).child(
                        SearchInput::field(edit, &e.name)
                            .width(None)
                            .leading(el())
                            .on_edit_opt({
                                let k = key.clone();
                                move |s: &mut State| s.browse.filters.as_mut()?.edits.get_mut(&k)
                            })
                            .build(&t.kit)
                            .key(key),
                    );
                }
            }
            FilterKind::Checkbox => {
                let checked = matches!(val, Some(FilterState::Checked(true)));
                let state = s.i18n.t(if checked { "common.on" } else { "common.off" });
                body = body.child(choice_button(
                    t,
                    key.clone(),
                    format!("{} · {state}", e.name),
                    checked,
                    set(FilterState::Checked(!checked)),
                ));
            }
            FilterKind::Tristate | FilterKind::Select | FilterKind::Sort => {
                let labels = if e.kind == FilterKind::Tristate {
                    ["filters.any", "filters.include", "filters.exclude"]
                        .map(|k| s.i18n.t(k))
                        .to_vec()
                } else {
                    e.values.clone()
                };
                body = body.child(note(t, &e.name)).child(
                    row().w_full().flex_wrap().gap(5.).children(
                        labels.into_iter().enumerate().map(|(j, mut label)| {
                            let index = j as i64;
                            let (selected, next) = if e.kind == FilterKind::Sort {
                                let current = match val {
                                    Some(FilterState::Sort(v)) if v.index == index => {
                                        Some(v.ascending)
                                    }
                                    _ => None,
                                };
                                if let Some(asc) = current {
                                    label.push_str(if asc { " ↑" } else { " ↓" });
                                }
                                (
                                    current.is_some(),
                                    FilterState::Sort(SortValue {
                                        index,
                                        ascending: !current.unwrap_or(false),
                                    }),
                                )
                            } else {
                                (
                                    matches!(val,Some(FilterState::Index(v)) if *v==index),
                                    FilterState::Index(index),
                                )
                            };
                            choice_button(
                                t,
                                format!("{key}-choice-{j}"),
                                label,
                                selected,
                                set(next),
                            )
                        }),
                    ),
                );
            }
        }
    }
    body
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
            if self.saved.get(&field.key) != Some(&value) || !self.edits.contains_key(&field.key) {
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

pub(super) fn dialog(s: &State, key: &str, title: String) -> ModalDialog {
    ModalDialog::new(key, title)
        .width(540.)
        .fit()
        .body_scrollable(true)
        .body_padded(true)
        .open(true)
        .close_label(s.i18n.t("common.close"))
}

pub(super) fn settings_dialog(s: &State, m: &ReaderState, t: &Theme, layer: &mut Vec<El>) {
    let Some(p) = &m.source_settings else { return };
    let settings = &s.browse.settings;
    let i = &s.i18n;
    let source_id = p.source_id.clone();
    let title = |key| i.t_args(key, &[("source", &p.name)]);
    if settings.reset {
        dialog(s, "reset-preferences", title("sourceSettings.resetTitle"))
            .on_close(|s: &mut State| s.browse.settings.reset = false)
            .child(note(t, i.t("sourceSettings.resetMessage")))
            .footer(
                ActionButton::Danger
                    .build(
                        &t.colors,
                        i.t("sourceSettings.resetDefaults"),
                        move |s: &mut State| {
                            s.browse.settings.reset = false;
                            s.browse.settings.edits.clear();
                            s.send(Command::ResetSourcePreferences {
                                source_id: source_id.clone(),
                                key: None,
                            });
                        },
                    )
                    .key("reset-confirm"),
            )
            .build(&t.kit, layer);
        return;
    }
    let mut content = col().gap(14.);
    if p.problem.is_some() || m.error.is_some() {
        content = content.child(note(t, i.t("errors.actionFailed")).color(t.colors.danger));
    }
    if p.fields.is_empty() {
        content = content.child(note(t, i.t("sourceSettings.empty")));
    }
    for field in &p.fields {
        let key = field.key.clone();
        let id = p.source_id.clone();
        let mut group = col().gap(5.);
        let mut row_head = row()
            .gap(8.)
            .center_y()
            .child(heading(t, field.title.clone()).grow(1.));
        if !field.is_default {
            let k = key.clone();
            let source_id = id.clone();
            row_head = row_head.child(button(
                t,
                format!("reset-{key}"),
                i.t(if field.r#type == SourceSettingType::Password {
                    "sourceSettings.clear"
                } else {
                    "sourceSettings.reset"
                }),
                false,
                move |s| {
                    s.browse.settings.edits.remove(&k);
                    s.send(Command::ResetSourcePreferences {
                        source_id: source_id.clone(),
                        key: Some(k.clone()),
                    })
                },
            ));
        }
        if field.r#type == SourceSettingType::Switch {
            let on = field.value == "true";
            let key = key.clone();
            row_head = row_head.child(choice_button(
                t,
                format!("switch-{key}"),
                i.t(if on { "common.on" } else { "common.off" }),
                on,
                move |s| {
                    s.send(Command::SetSourcePreference {
                        source_id: id.clone(),
                        key: key.clone(),
                        value: FilterState::Checked(!on),
                    })
                },
            ));
        }
        group = group.child(row_head);
        if let Some(summary) = &field.summary {
            group = group.child(note(t, summary));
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
            group = group.child(note(t, description));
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
            let input = SearchInput::field(edit, &field.title)
                .leading(el())
                .placeholder(placeholder)
                .width(None)
                .on_edit_opt(move |s: &mut State| s.browse.settings.edits.get_mut(&k))
                .on_submit(move |s: &mut State, _| save_preference(s, &submit));
            let input = if pass { input.secure() } else { input };
            let mut line = row().gap(6.).center_y().child(
                el().grow(1.)
                    .min_w(0.)
                    .child(input.build(&t.kit).key(format!("setting-{key}"))),
            );
            if pass {
                let k = key.clone();
                line = line.child(button(
                    t,
                    format!("reveal-{key}"),
                    i.t(if edit.is_revealed() {
                        "sourceSettings.hide"
                    } else {
                        "sourceSettings.show"
                    }),
                    false,
                    move |s| {
                        if let Some(edit) = s.browse.settings.edits.get_mut(&k) {
                            edit.set_revealed(!edit.is_revealed());
                        }
                    },
                ));
            }
            if settings.dirty(&key) {
                line = line.child(button(
                    t,
                    format!("save-{key}"),
                    i.t("common.save"),
                    true,
                    move |s| save_preference(s, &key),
                ));
            }
            group = group.child(line);
        }
        content = content.child(group);
    }
    let mut actions = row().center_y().gap(8.).child(disabled(
        button(
            t,
            "settings-reset",
            i.t("sourceSettings.resetDefaults"),
            false,
            |s| s.browse.settings.reset = true,
        ),
        p.fields.iter().all(|f| f.is_default),
    ));
    if let Some(v) = &p.validation
        && let Some(msg) = &v.message
    {
        content = content.child(note(t, msg).color(if v.success {
            t.colors.accent
        } else {
            t.colors.danger
        }));
    }
    if p.can_validate {
        let testing = p.validation.as_ref().is_some_and(|v| v.running);
        let dirty = p.fields.iter().any(|f| settings.dirty(&f.key));
        if dirty || m.offline {
            content = content.child(note(
                t,
                i.t(if m.offline {
                    "sourceSettings.goOnlineToTest"
                } else {
                    "sourceSettings.saveToTest"
                }),
            ));
        }
        actions = actions.child(disabled(
            ActionButton::Primary
                .build(
                    &t.colors,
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
            dirty || m.offline || testing || m.busy,
        ));
    }
    dialog(s, "source-settings", title("sourceSettings.title"))
        .child(content)
        .footer(actions)
        .on_close(|s: &mut State| {
            s.browse.settings = Settings::default();
            s.send(Command::CloseSourceSettings)
        })
        .build(&t.kit, layer);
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
                "source-sign-in-10",
                "source-settings-10",
                "source-10",
                "source-13",
                "pin-10",
            ] {
                let (x, y) = rt.find(key).unwrap_or_else(|| panic!("missing {key}"));
                assert!(x > 0. && x < width && y > 0. && y < 720., "{key}: {x} {y}");
            }
            assert_eq!(
                rt.find("source-10").unwrap().0 > rt.find("pin-10").unwrap().0,
                locale == "ar"
            );
            rt.click("pin-10");
            assert!(!rt.state.browse.pins.contains("10"));
            rt.click("content-languages");
            rt.click(&format!("language-{locale}"));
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
                s.browse.languages_open = true;
            });
            rt.frame(0.);
            assert!(rt.find("source-10").is_some() && rt.find("source-11").is_none());
            assert!(rt.state.browse.matches_language(code));
            let key = format!("language-{}", code.to_lowercase());
            assert!(rt.find(&key).is_some());
            assert!(rt.elements().iter().any(|e| {
                e.text
                    .as_deref()
                    .is_some_and(|label| label.starts_with('✓') && e.path.contains(&key))
            }));
            rt.click(&key);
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
        for kind in [Open::Global, Open::Source] {
            let cmd = serde_json::to_value(kind.command("11", "book", "Title")).unwrap();
            assert_eq!(
                cmd,
                serde_json::json!({"method":"openQuickView", "params":{"sourceId":"11","novelUrl":"book"}})
            );
        }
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
            "retry-11",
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
        for key in [
            "browse.popular",
            "browse.latest",
            "common.search",
            "browse-more",
            "novel-10:river",
        ] {
            assert!(rt.find(key).is_some(), "{key}");
        }
        rt.click("browse-layout");
        assert!(rt.state.browse.list);
        rt.click("browse-filters");
        rt.frame(0.);
        rt.settle_all();
        rt.frame(0.);
        assert_eq!(rt.presented_focus_key(), Some("filters-close"));
        rt.key(rune::Key::Escape.into());
        rt.frame(0.);
        assert!(rt.state.browse.filters.is_none());
        assert_eq!(rt.presented_focus_key(), Some("browse-filters"));
        rt.click("browse-filters");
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
        assert!(rt.find("reset-confirm").is_some());
        rt.update(|s, _| {
            Arc::make_mut(s.startup.state.as_mut().unwrap()).source_settings = None;
            receive(s);
        });
        assert!(rt.state.browse.settings.edits.is_empty());
    }
}
