//! Repository trust, sync offers and the extension manager share the host's catalog.
use super::*;
use grimoire_core::{
    ExtensionItem, ExtensionStatus, ExtensionSyncLimitKind, ExtensionSyncOffersState,
    PendingRepository, RepositoryDraft, SyncedRepoOffer,
};
use grimoire_theme::components::{
    ActionButton, ActionSize, Badge, BadgeTone, Card, CheckboxRow, EmptyState, FilterChip,
    FilterChipState, FiltersButton, IconButton, IconButtonKind, InfoTip, ListRow, PageColumn,
    PageHeader, PageToolbar, ProgressBar, SearchInput, SegmentedTabs, StatusBanner, Switch,
};
use grimoire_theme::{BODY, Colors, META, TITLE, Theme, icons, radius};
use rune::{
    Direction, El, FileDialogOptions, Pixels, ScrollSpec, SurfaceFit, TextEdit, TextStyle, Tx, col,
    el, icon, row, text,
};
use rune_kit::{Field, Menu, MenuItem, Placement, Popover};
use std::collections::{BTreeSet, HashSet, VecDeque};

#[derive(Default, Clone, Copy, PartialEq, Eq)]
enum Section {
    #[default]
    All,
    Updates,
    Installed,
    Available,
}

#[derive(Default)]
pub(crate) struct Extensions {
    query: TextEdit,
    section: Section,
    adult: Option<bool>,
    menu: bool,
    filters: bool,
    row_menu: Option<String>,
    dismissed_notice: Option<String>,
    repos: bool,
    form: Option<Form>,
    removal: Option<Removal>,
    review: Option<String>,
    excluded: BTreeSet<String>,
    pub(super) link: Option<RepositoryDraft>,
    confirming: Option<Confirmation>,
    error: Option<String>,
    images: VecDeque<(String, Pixels)>,
    loading: HashSet<String>,
}

impl Extensions {
    pub(crate) fn blocking(&self) -> bool {
        self.link.is_some()
            || self.review.is_some()
            || self.form.is_some()
            || self.removal.is_some()
            || self.confirming.is_some()
    }
}
struct Confirmation {
    generation: u64,
    busy_seq: u64,
    failure_seq: u64,
    saw_busy: bool,
}

impl Confirmation {
    fn begin(s: &State) -> Self {
        Self {
            generation: s.startup.generation,
            busy_seq: s.startup.busy_seq,
            failure_seq: s.startup.failure_seq,
            saw_busy: false,
        }
    }
}

#[derive(Default)]
struct Form {
    name: TextEdit,
    url: TextEdit,
    key: TextEdit,
    token: Option<String>,
}

#[derive(Clone)]
enum Removal {
    Extension(String, String),
    Repository(String, String),
    Cookies(String, Vec<String>),
}

fn sync(m: &ReaderState) -> Option<&ExtensionSyncOffersState> {
    let cloud = m.cloud.as_ref()?;
    if cloud.extension_sync_available != Some(true) || cloud.sync_extensions_enabled != Some(true) {
        return None;
    }
    m.extension_sync
        .as_ref()
        .filter(|sync| !sync.offers.is_empty() || sync.hidden_count > 0)
}

fn offer<'a>(m: &'a ReaderState, token: &str) -> Option<&'a SyncedRepoOffer> {
    sync(m)?
        .offers
        .iter()
        .find(|o| o.token == token && o.conflict != Some(true))
}

fn valid_prefill(m: &ReaderState, form: &Form) -> bool {
    form.token.as_ref().is_none_or(|token| {
        offer(m, token).is_some_and(|o| o.reviewed && o.index_url.as_ref() == Some(&form.url.text))
    })
}

impl State {
    pub fn review_link(&mut self, link: grimoire_platform::deep_link::RepoLink) {
        if !RepositoryDraft::valid_index(&link.index_url) {
            return;
        }
        if matches!(
            self.modals.dialog,
            Some(modals::Dialog::Welcome(_) | modals::Dialog::CloudIntro)
        ) {
            self.modals.dialog = None;
        }
        self.extensions.link = Some(RepositoryDraft {
            name: link.name,
            index_url: link.index_url,
            public_key: link.public_key,
        });
        if self.startup.state.is_some() {
            self.dispatch(ShellAction::Navigate(Route::Extensions));
        }
    }
}

pub(crate) fn open_url(s: &mut State, link: &str, _: &mut Tx) {
    if let Some(link) = grimoire_platform::deep_link::parse(link) {
        s.review_link(link);
    }
}

pub(crate) fn receive(s: &mut State) {
    let Some(m) = s.startup.state.clone() else {
        return;
    };
    let x = &mut s.extensions;
    if m.extension_notice.is_none() {
        x.dismissed_notice = None;
    }
    if x.review
        .as_ref()
        .is_some_and(|token| offer(&m, token).is_none())
    {
        x.review = None;
        x.excluded.clear();
    }
    if x.form.as_ref().is_some_and(|f| !valid_prefill(&m, f)) {
        x.form = None;
        x.repos = false;
    }
    if let Some(token) = m
        .pending_repository
        .as_ref()
        .and_then(|p| p.offer_token.as_ref())
        && x.form.as_ref().and_then(|f| f.token.as_ref()) != Some(token)
    {
        s.send(Command::CancelRepository);
        return;
    }
    if let Some(pending) = &mut x.confirming {
        pending.saw_busy |= m.busy || pending.busy_seq != s.startup.busy_seq;
        if pending.generation != s.startup.generation
            || pending.failure_seq != s.startup.failure_seq
        {
            x.confirming = None;
        } else if !m.busy && (pending.saw_busy || m.pending_repository.is_none()) {
            x.confirming = None;
            if m.pending_repository.is_none() && m.error.is_none() {
                x.form = None;
            }
        }
    }
    if x.link.is_some() && m.view != ViewName::Extensions && !m.busy {
        s.dispatch(ShellAction::Navigate(Route::Extensions));
    }
}

fn is_installed(status: ExtensionStatus) -> bool {
    matches!(
        status,
        ExtensionStatus::Installed | ExtensionStatus::Update | ExtensionStatus::Unavailable
    )
}

fn in_section(row: &ExtensionItem, section: Section) -> bool {
    match section {
        Section::All => row.status != ExtensionStatus::Conflict,
        Section::Updates => row.status == ExtensionStatus::Update,
        Section::Installed => is_installed(row.status),
        Section::Available => {
            row.status != ExtensionStatus::Conflict
                && !is_installed(row.status)
                && row.status != ExtensionStatus::Update
        }
    }
}

fn group(row: &ExtensionItem) -> Section {
    if row.status == ExtensionStatus::Update {
        Section::Updates
    } else if is_installed(row.status) {
        Section::Installed
    } else {
        Section::Available
    }
}

fn conflict_reason<'a>(m: &'a ReaderState, row: &'a ExtensionItem) -> Option<&'a str> {
    if row.reason.is_some() {
        return row.reason.as_deref();
    }
    m.extension_rows
        .iter()
        .find(|r| r.pkg == row.pkg && r.status == ExtensionStatus::Conflict)
        .and_then(|r| r.reason.as_deref())
}

fn visible<'a>(s: &State, m: &'a ReaderState) -> Vec<&'a ExtensionItem> {
    let x = &s.extensions;
    let query = x.query.text.trim().to_lowercase();
    let mut rows: Vec<_> = m
        .extension_rows
        .iter()
        .filter(|r| {
            in_section(r, x.section)
                && (query.is_empty()
                    || r.name.to_lowercase().contains(&query)
                    || r.pkg.to_lowercase().contains(&query)
                    || r.lang.to_lowercase() == query)
                && x.adult.is_none_or(|adult| adult == r.adult)
                && s.browse.matches_language(&r.lang)
        })
        .collect();
    rows.sort_by_cached_key(|r| (r.name.to_lowercase(), r.pkg.clone()));
    rows
}

fn active_filter_count(s: &State, x: &Extensions) -> usize {
    usize::from(x.adult.is_some()) + usize::from(!browse::language_codes(s).is_empty())
}

fn language_name(i: &I18n, lang: &str) -> String {
    let code = lang.trim().to_lowercase();
    if matches!(code.as_str(), "" | "all" | "multi" | "mul" | "und" | "xx") {
        i.t("common.multipleLanguages")
    } else {
        settings::LANGUAGES
            .iter()
            .find(|(c, _)| c.eq_ignore_ascii_case(&code))
            .map_or_else(|| code.to_uppercase(), |(_, name)| (*name).to_owned())
    }
}

fn language_choices(s: &State, m: &ReaderState) -> Vec<String> {
    let codes: BTreeSet<String> = m
        .extension_rows
        .iter()
        .map(|r| r.lang.clone())
        .chain(m.sources.iter().map(|src| src.lang.clone()))
        .chain(browse::language_codes(s))
        .map(|code| code.trim().to_lowercase())
        .filter(|code| {
            !matches!(
                code.as_str(),
                "" | "all" | "multi" | "mul" | "und" | "xx"
            )
        })
        .collect();
    let mut list: Vec<_> = codes.into_iter().collect();
    list.sort_by_key(|code| language_name(&s.i18n, code));
    list
}

pub(super) fn decode_icon(bytes: &[u8]) -> Option<Pixels> {
    let (w, h, rgba) = rune::raster_rgba_contain(bytes, 288, 416, rune::ImageLimits::new()).ok()?;
    Some(Pixels::from_rgba(w, h, rgba))
}

fn picture_ext(
    s: &State,
    url: Option<&str>,
    remote: bool,
    face: El,
    fallback: El,
) -> El {
    let Some(url) = url.filter(|url| !url.is_empty()) else {
        return face.child(fallback);
    };
    if let Some((_, pixels)) = s.extensions.images.iter().find(|(key, _)| key == url) {
        return face.pixels_fit(pixels, SurfaceFit::Fill);
    }
    let url = url.to_owned();
    face.child(fallback)
        .key(format!("extension-image-{url}"))
        .on_visible(move |s: &mut State, visible, _| {
            if !visible || !s.extensions.loading.insert(url.clone()) {
                return;
            }
            let remote = remote
                && s.startup.state.as_ref().is_some_and(|m| {
                    !m.offline && s.route == Route::Extensions && m.view == ViewName::Extensions
                });
            let cache = if remote { s.covers.clone() } else { None };
            let key = url.clone();
            let fetch = url.clone();
            s.background(
                async move {
                    let pixels = async move {
                        let cache = cache?;
                        let bytes = cache.get(&fetch).await.ok()?;
                        tokio::task::spawn_blocking(move || decode_icon(&bytes))
                            .await
                            .ok()
                            .flatten()
                    }
                    .await;
                    (key, pixels)
                },
                |s, (key, pixels)| {
                    s.extensions.loading.remove(&key);
                    if let Some(pixels) = pixels {
                        s.extensions.images.push_front((key, pixels));
                        s.extensions.images.truncate(96);
                    }
                },
            );
        })
}

fn mark(s: &State, t: &Theme, name: &str, url: Option<&str>, size: f32) -> El {
    let c = &t.colors;
    let face = el()
        .size(size, size)
        .center()
        .fill(c.accent_soft)
        .clip_rounded(if size >= 36. { 9. } else { 8. });
    let letter = text(
        name.chars()
            .next()
            .unwrap_or('?')
            .to_uppercase()
            .to_string(),
    )
    .color(c.accent)
    .font(if size >= 36. { TITLE } else { META });
    picture_ext(s, url, true, face, letter)
}

fn settings_button(s: &State, t: &Theme, source_id: &str, name: &str) -> El {
    let id = source_id.to_owned();
    IconButton::new(
        &icons::GEAR,
        s.i18n
            .t_args("extensions.settingsNamed", &[("name", name)]),
    )
    .variant(IconButtonKind::Ghost)
    .size(ActionSize::Md)
    .tooltip(s.i18n.t("extensions.sourceSettings"))
    .key(format!("source-settings-{source_id}"))
    .build(&t.colors, move |s: &mut State| {
        s.send(Command::OpenSourceSettings {
            source_id: id.clone(),
        })
    })
}

fn settings_slot(s: &State, t: &Theme, m: &ReaderState, r: &ExtensionItem, downloading: bool) -> El {
    let slot = el().size(32., 32.);
    if downloading {
        return slot;
    }
    let Some(source) = m
        .sources
        .iter()
        .filter(|src| src.pkg.as_ref() == Some(&r.pkg))
        .find(|src| src.configurable == Some(true))
    else {
        return slot;
    };
    slot.child(settings_button(s, t, &source.source_id, &r.name))
}

fn header(s: &State, m: &ReaderState, t: &Theme, layer: &mut Vec<El>) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let x = &s.extensions;
    let field = SearchInput::field(&x.query, &i.t("extensions.searchPlaceholder"))
        .width(Some(212.))
        .on_edit(|s: &mut State| &mut s.extensions.query)
        .build(&t.kit)
        .key("extensions-search");
    let count = active_filter_count(s, x);
    let filters_trigger = FiltersButton::new(i.t("browse.filters"))
        .count(count)
        .key("extensions-filters")
        .build(c, |s: &mut State| {
            s.extensions.filters = !s.extensions.filters;
            s.extensions.menu = false;
        });
    let mut pop = col().w_full().gap(10.);
    pop = pop.child(
        text(i.t("extensions.adultContent"))
            .font(TextStyle {
                weight: 600.,
                ..BODY
            })
            .color(c.text_primary),
    );
    let mut adult_chips = row().w_full().flex_wrap().gap(6.);
    for (adult, key) in [
        (None, "extensions.all"),
        (Some(false), "extensions.hideAdult"),
        (Some(true), "extensions.onlyAdult"),
    ] {
        let chip_key = format!("adult-{key}");
        adult_chips = adult_chips.child(
            FilterChip::new(i.t(key))
                .state(if x.adult == adult {
                    FilterChipState::On
                } else {
                    FilterChipState::Off
                })
                .key(chip_key)
                .build(c, move |s: &mut State| s.extensions.adult = adult),
        );
    }
    pop = pop.child(adult_chips);
    let codes = language_choices(s, m);
    if codes.len() > 1 {
        let selected = browse::language_codes(s);
        pop = pop.child(
            row()
                .gap(4.)
                .center_y()
                .child(
                    text(i.t("extensions.contentLanguages"))
                        .font(TextStyle {
                            weight: 600.,
                            ..BODY
                        })
                        .color(c.text_primary),
                )
                .child(InfoTip::new(i.t("extensions.savedNote")).build(c)),
        );
        let mut chips = row().w_full().flex_wrap().gap(6.);
        chips = chips.child(
            FilterChip::new(i.t("extensions.allLanguages"))
                .state(if selected.is_empty() {
                    FilterChipState::On
                } else {
                    FilterChipState::Off
                })
                .key("language-all")
                .build(c, |s: &mut State| browse::clear_languages(s)),
        );
        for code in codes {
            let saved = selected.contains(&code);
            let label = language_name(i, &code);
            let key = format!("language-{code}");
            let value = code.clone();
            chips = chips.child(
                FilterChip::new(label)
                    .state(if saved {
                        FilterChipState::On
                    } else {
                        FilterChipState::Off
                    })
                    .key(key)
                    .build(c, move |s: &mut State| {
                        browse::toggle_language(s, value.clone());
                    }),
            );
        }
        pop = pop.child(chips);
    }
    if count > 0 {
        pop = pop.child(
            ActionButton::Ghost
                .sm()
                .build(c, i.t("common.clearFilters"), |s: &mut State| {
                    s.extensions.adult = None;
                    browse::clear_languages(s);
                })
                .key("filters-clear"),
        );
    }
    let filters_button = Popover::new("extensions-filters-popover")
        .trigger(filters_trigger)
        .open(x.filters)
        .placement(Placement::BottomEnd)
        .padding(14.)
        .width(328.)
        .label(i.t("extensions.filters"))
        .focus_return_key("extensions-filters")
        .on_close(|s: &mut State| s.extensions.filters = false)
        .child(pop)
        .build(&t.kit, layer);

    let more = IconButton::new(&icons::MORE, i.t("extensions.moreActions"))
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Md)
        .tooltip(i.t("extensions.moreActions"))
        .key("extensions-menu")
        .build(c, |s: &mut State| {
            s.extensions.menu = !s.extensions.menu;
            s.extensions.filters = false;
        });
    let menu = Menu::new("extensions-overflow-menu")
        .label(i.t("extensions.moreActions"))
        .trigger(more)
        .open(x.menu)
        .placement(Placement::BottomEnd)
        .on_close(|s: &mut State| s.extensions.menu = false)
        .item(
            MenuItem::new(i.t("extensions.refreshRepos"))
                .key("refresh-repos")
                .aria_disabled(m.offline || m.busy)
                .on_select(|s: &mut State| {
                    s.extensions.menu = false;
                    s.send(Command::RefreshRepositories);
                }),
        )
        .item(
            MenuItem::new(i.t("extensions.repositories"))
                .key("repositories")
                .on_select(|s: &mut State| {
                    s.extensions.menu = false;
                    s.extensions.repos = true;
                }),
        )
        .item(
            MenuItem::new(i.t("extensions.openManifestTitle"))
                .key("local-extension")
                .on_select_tx(|s: &mut State, tx: &mut Tx| {
                    s.extensions.menu = false;
                    tx.open_file(
                        FileDialogOptions::new()
                            .filter(s.i18n.t("extensions.manifestFilter"), &["properties"]),
                        |s: &mut State, result, _| {
                            if let Ok(Some(path)) = result {
                                s.send(Command::LoadLocalExtension {
                                    manifest_path: path.to_string_lossy().into_owned(),
                                })
                            }
                        },
                    );
                }),
        );
    let overflow = menu.build(&t.kit, layer);
    PageHeader::new(i.t("extensions.title"))
        .key("extensions-header")
        .search(field)
        .actions(filters_button)
        .overflow(overflow)
        .build(c)
}

fn toolbar(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let x = &s.extensions;
    let keys = [
        "extensions.all",
        "extensions.installed",
        "extensions.available",
        "extensions.updates",
    ];
    let labels: Vec<String> = keys.iter().map(|key| i.t(key)).collect();
    let selected = match x.section {
        Section::All => 0,
        Section::Installed => 1,
        Section::Available => 2,
        Section::Updates => 3,
    };
    let tabs = SegmentedTabs::new(&labels, Some(selected))
        .key("extensions-tabs")
        .build(c, move |s: &mut State, index| {
            s.extensions.section = match index {
                1 => Section::Installed,
                2 => Section::Available,
                3 => Section::Updates,
                _ => Section::All,
            };
            s.extensions.row_menu = None;
        });
    let mut bar = PageToolbar::new().child(tabs);
    if m.extension_rows
        .iter()
        .any(|r| r.status == ExtensionStatus::Update)
    {
        bar = bar.child(
            row().grow(1.).justify_end().child(
                ActionButton::Primary
                    .disabled(m.busy || m.offline)
                    .build(c, i.t("extensions.updateAll"), |s: &mut State| {
                        s.send(Command::UpdateAllExtensions)
                    })
                    .key("update-all"),
            ),
        );
    }
    bar.build()
}

fn catalog_row(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    r: &ExtensionItem,
    layer: &mut Vec<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let id = format!("{}-{}", r.repository, r.pkg);
    let version = match (&r.installed_version, &r.available_version) {
        (Some(a), Some(b)) if r.status == ExtensionStatus::Update => format!("{a} -> {b}"),
        (Some(v), _) | (_, Some(v)) => v.clone(),
        _ => String::new(),
    };
    let install = m
        .extension_installs
        .iter()
        .find(|it| it.repository == r.repository && it.pkg == r.pkg);
    let failed = install.and_then(|it| it.error.as_ref());
    let downloading = install.is_some_and(|it| it.error.is_none());
    let mut title = row().gap(6.).center_y().min_w(0.);
    title = title.child(
        text(r.name.clone())
            .font(TextStyle {
                weight: 500.,
                ..BODY
            })
            .color(c.text_primary)
            .dir(Direction::Auto)
            .truncate(),
    );
    if r.adult {
        title = title.child(Badge::new("18+").tone(BadgeTone::Danger).build(c));
    }
    let mut meta = row().gap(12.).center_y().flex_wrap();
    meta = meta.child(
        text(language_name(i, &r.lang))
            .font(META)
            .color(c.text_secondary),
    );
    if !version.is_empty() {
        meta = meta.child(
            text(version)
                .font(META)
                .color(c.text_secondary)
                .dir(Direction::Ltr),
        );
    }
    let mut content = col().grow(1.).min_w(0.).gap(2.).child(title).child(meta);
    if let Some(reason) = conflict_reason(m, r) {
        content = content.child(
            text(reason.to_owned())
                .font(META)
                .color(c.warn)
                .wrap(),
        );
    }
    if let Some(error) = failed {
        content = content.child(
            text(error.clone())
                .font(META)
                .color(c.danger)
                .role("alert")
                .wrap(),
        );
    }
    let mut actions = row().shrink().gap(6.).center_y();
    if let Some(task) = install.filter(|it| it.error.is_none()) {
        let (percent, starting) = if task.total_bytes > 0 {
            (
                (task.bytes_read as f64 * 100. / task.total_bytes as f64)
                    .clamp(0., 100.)
                    .floor(),
                false,
            )
        } else {
            (0., true)
        };
        let progress = ProgressBar::determinate((percent / 100.) as f32)
            .height(4.)
            .label(i.t_args("extensions.downloadingNamed", &[("name", &r.name)]))
            .build(c)
            .key(format!("progress-{id}"));
        let label = if starting {
            i.t("extensions.starting")
        } else {
            format!("{percent}%")
        };
        actions = actions.child(
            row()
                .gap(8.)
                .center_y()
                .child(el().w(112.).child(progress))
                .child(
                    row()
                        .w(64.)
                        .justify_end()
                        .child(
                            text(label)
                                .font(META)
                                .color(c.text_secondary)
                                .dir(Direction::Ltr),
                        ),
                ),
        );
    } else {
        if failed.is_some()
            || matches!(
                r.status,
                ExtensionStatus::Available | ExtensionStatus::Update
            )
        {
            let key = if failed.is_some() {
                "common.retry"
            } else if r.status == ExtensionStatus::Update {
                "extensions.update"
            } else {
                "extensions.install"
            };
            let (pkg, repo) = (r.pkg.clone(), r.repository.clone());
            actions = actions.child(
                ActionButton::Secondary
                    .disabled(m.offline || m.busy)
                    .build(c, i.t(key), move |s: &mut State| {
                        s.send(Command::InstallExtension {
                            pkg: pkg.clone(),
                            repository: repo.clone(),
                        })
                    })
                    .key(format!("install-{id}")),
            );
        }
    }
    if is_installed(r.status) {
        actions = actions.child(settings_slot(s, t, m, r, downloading));
        if downloading {
            actions = actions.child(el().size(32., 32.));
        } else {
            let menu_id = id.clone();
            let open = s.extensions.row_menu.as_deref() == Some(id.as_str());
            let trigger = IconButton::new(
                &icons::MORE,
                i.t_args("common.actionsFor", &[("name", &r.name)]),
            )
            .variant(IconButtonKind::Ghost)
            .size(ActionSize::Md)
            .key(format!("extension-menu-{id}"))
            .build(c, move |s: &mut State| {
                s.extensions.row_menu = Some(menu_id.clone());
            });
            let mut menu = Menu::new(format!("extension-row-menu-{id}"))
                .label(i.t_args("common.actionsFor", &[("name", &r.name)]))
                .trigger(trigger)
                .open(open)
                .placement(Placement::BottomEnd)
                .on_close(|s: &mut State| s.extensions.row_menu = None);
            let sources: Vec<_> = m
                .sources
                .iter()
                .filter(|src| src.pkg.as_ref() == Some(&r.pkg))
                .collect();
            for src in sources.iter().filter(|src| {
                src.web
                    .as_ref()
                    .is_some_and(|web| web.login_url.is_some())
            }) {
                let id = src.source_id.clone();
                let label = i.t_args("browse.logInTo", &[("name", &src.name)]);
                let offline = m.offline;
                let blocked = m.offline || s.browser_active;
                menu = menu.item(
                    MenuItem::new(label)
                        .key(format!("extension-login-{id}"))
                        .aria_disabled(blocked)
                        .on_select(move |s: &mut State| {
                            if offline || s.browser_active {
                                return;
                            }
                            s.extensions.row_menu = None;
                            s.open_source_id(&id.clone(), None, false);
                        }),
                );
            }
            if sources
                .iter()
                .any(|src| src.has_session_cookies == Some(true))
            {
                let ids: Vec<_> = sources.iter().map(|src| src.source_id.clone()).collect();
                let name = r.name.clone();
                menu = menu.item(
                    MenuItem::new(i.t("webMenu.clearCookies"))
                        .key(format!("clear-cookies-{id}"))
                        .on_select(move |s: &mut State| {
                            s.extensions.row_menu = None;
                            s.extensions.removal =
                                Some(Removal::Cookies(name.clone(), ids.clone()));
                        }),
                );
            }
            let target = Removal::Extension(r.pkg.clone(), r.name.clone());
            let busy = m.busy;
            menu = menu.item(
                MenuItem::new(i.t("common.remove"))
                    .key(format!("remove-{id}"))
                    .danger(true)
                    .aria_disabled(busy)
                    .on_select(move |s: &mut State| {
                        if !busy {
                            s.extensions.row_menu = None;
                            s.extensions.removal = Some(target.clone());
                        }
                    }),
            );
            actions = actions.child(menu.build(&t.kit, layer));
        }
    }
    row()
        .key(format!("extension-{id}"))
        .w_full()
        .min_h(56.)
        .center_y()
        .gap(12.)
        .px(4.)
        .py(4.)
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .hover_group()
        .child(mark(s, t, &r.name, r.icon_url.as_deref(), 36.))
        .child(content)
        .child(actions)
}

fn offer_icon<'a>(m: &'a ReaderState, o: &'a SyncedRepoOffer, pkg: &str) -> Option<&'a str> {
    let direct = o
        .extensions
        .iter()
        .find(|e| e.pkg == pkg)?
        .icon_url
        .as_deref()
        .filter(|v| !v.is_empty());
    direct.or_else(|| {
        m.extension_rows
            .iter()
            .find(|r| {
                r.pkg == pkg
                    && (r.repository == o.repo_id
                        || (o.official
                            && m.repositories
                                .iter()
                                .any(|repo| repo.builtin && repo.id == r.repository)))
            })
            .and_then(|r| r.icon_url.as_deref())
    })
}

fn origin(s: &State, c: &Colors, o: &SyncedRepoOffer) -> El {
    if o.official {
        row()
            .gap(4.)
            .center_y()
            .child(
                icon(&icons::CHECK_CIRCLE, 13.)
                    .color(c.accent)
                    .a11y_hidden(),
            )
            .child(
                text(s.i18n.t("extSync.official"))
                    .font(META)
                    .color(c.text_secondary),
            )
    } else {
        row()
            .gap(8.)
            .center_y()
            .flex_wrap()
            .child(
                text(o.name.clone())
                    .font(META)
                    .color(c.text_secondary)
                    .dir(Direction::Auto)
                    .truncate(),
            )
            .children(o.host.as_deref().filter(|h| !h.trim().is_empty()).map(|host| {
                text(host.to_owned())
                    .font(META)
                    .color(c.text_secondary)
                    .dir(Direction::Ltr)
                    .truncate()
            }))
    }
}

fn dismiss_button(s: &State, m: &ReaderState, t: &Theme, o: &SyncedRepoOffer) -> El {
    let c = &t.colors;
    let token = o.token.clone();
    ActionButton::Ghost
        .sm()
        .disabled(m.busy)
        .build(c, s.i18n.t("extSync.decline"), move |s: &mut State| {
            s.extensions.review = None;
            s.send(Command::DismissSyncedOffer {
                token: token.clone(),
            });
        })
        .key(format!("dismiss-{}", o.repo_id))
}

fn offers(s: &State, m: &ReaderState, t: &Theme, sync: &ExtensionSyncOffersState) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let mut body = col().w_full().gap(8.);
    body = body.child(
        row()
            .gap(8.)
            .center_y()
            .child(
                icon(&icons::MONITOR_SMARTPHONE, 16.)
                    .color(c.text_muted)
                    .a11y_hidden(),
            )
            .child(
                text(i.t("extSync.from"))
                    .role("heading")
                    .font(TextStyle {
                        weight: 600.,
                        ..BODY
                    })
                    .color(c.text_primary),
            ),
    );
    let single_trusted = sync.offers.len() == 1
        && sync.offers[0].already_enrolled
        && sync.offers[0].extensions.len() == 1;
    if single_trusted {
        let o = &sync.offers[0];
        let ext = &o.extensions[0];
        let mut details = col().grow(1.).min_w(0.).gap(2.);
        let mut title = row().gap(6.).center_y();
        title = title.child(
            text(ext.name.clone())
                .font(TextStyle {
                    weight: 500.,
                    ..BODY
                })
                .color(c.text_primary)
                .dir(Direction::Auto)
                .truncate(),
        );
        if ext.adult == Some(true) {
            title = title.child(Badge::new("18+").tone(BadgeTone::Danger).build(c));
        }
        details = details.child(title);
        let mut meta = row().gap(12.).center_y().flex_wrap();
        meta = meta.child(
            text(language_name(i, &ext.lang))
                .font(META)
                .color(c.text_secondary),
        );
        if let Some(version) = ext.version.as_deref().filter(|v| !v.is_empty()) {
            meta = meta.child(
                text(version.to_owned())
                    .font(META)
                    .color(c.text_secondary)
                    .dir(Direction::Ltr),
            );
        }
        meta = meta.child(origin(s, c, o));
        details = details.child(meta);
        let conflict = o.conflict == Some(true);
        let mut buttons = row()
            .shrink()
            .gap(6.)
            .center_y()
            .flex_wrap()
            .child(dismiss_button(s, m, t, o));
        if !conflict {
            let token = o.token.clone();
            let pkg = ext.pkg.clone();
            buttons = buttons.child(
                ActionButton::Secondary
                    .sm()
                    .disabled(m.offline || m.busy)
                    .build(c, i.t("extensions.install"), move |s: &mut State| {
                        s.send(Command::AcceptSyncedOffer {
                            token: token.clone(),
                            pkgs: vec![pkg.clone()],
                        });
                    })
                    .key(format!("accept-{}", o.repo_id)),
            );
        }
        body = body.child(
            row()
                .key(format!("offer-{}", o.repo_id))
                .w_full()
                .flex_wrap()
                .gap(10.)
                .center_y()
                .px(2.)
                .py(4.)
                .radius(radius::CONTROL)
                .hover_fill(c.row_hover)
                .child(
                    row()
                        .grow(1.)
                        .min_w(180.)
                        .gap(10.)
                        .center_y()
                        .child(el().key(format!("offer-icon-{}", o.repo_id)).child(mark(
                            s,
                            t,
                            &ext.name,
                            offer_icon(m, o, &ext.pkg),
                            36.,
                        )))
                        .child(details),
                )
                .child(buttons),
        );
        if conflict {
            body = body.child(
                text(i.t("extSync.conflict"))
                    .font(META)
                    .color(c.warn)
                    .wrap(),
            );
        }
    } else {
        for o in &sync.offers {
            let single = o.already_enrolled && o.extensions.len() == 1;
            let mut left = row().grow(1.).min_w(180.).gap(10.).center_y();
            let mut details = col().grow(1.).min_w(0.).gap(2.);
            if single {
                let ext = &o.extensions[0];
                left = left.child(el().key(format!("offer-icon-{}", o.repo_id)).child(mark(
                    s,
                    t,
                    &ext.name,
                    offer_icon(m, o, &ext.pkg),
                    32.,
                )));
                let mut title = row().gap(6.).center_y();
                title = title.child(
                    text(ext.name.clone())
                        .font(TextStyle {
                            weight: 500.,
                            ..BODY
                        })
                        .color(c.text_primary)
                        .dir(Direction::Auto)
                        .truncate(),
                );
                if ext.adult == Some(true) {
                    title = title.child(Badge::new("18+").tone(BadgeTone::Danger).build(c));
                }
                details = details.child(title);
                let mut meta = row().gap(12.).center_y().flex_wrap();
                meta = meta.child(
                    text(language_name(i, &ext.lang))
                        .font(META)
                        .color(c.text_secondary),
                );
                if let Some(version) = ext.version.as_deref().filter(|v| !v.is_empty()) {
                    meta = meta.child(
                        text(version.to_owned())
                            .font(META)
                            .color(c.text_secondary)
                            .dir(Direction::Ltr),
                    );
                }
                meta = meta.child(origin(s, c, o));
                details = details.child(meta);
            } else if o.already_enrolled {
                details = details.child(origin(s, c, o));
                details = details.child(
                    text(
                        o.extensions
                            .iter()
                            .map(|e| e.name.as_str())
                            .collect::<Vec<_>>()
                            .join(", "),
                    )
                    .font(META)
                    .color(c.text_secondary)
                    .truncate(),
                );
            } else {
                details = details.child(
                    text(o.name.clone())
                        .font(TextStyle {
                            weight: 500.,
                            ..BODY
                        })
                        .color(c.text_primary)
                        .dir(Direction::Auto)
                        .truncate(),
                );
                let mut meta = row().gap(12.).center_y().flex_wrap();
                if let Some(host) = o.host.as_deref().filter(|h| !h.trim().is_empty()) {
                    meta = meta.child(
                        text(host.to_owned())
                            .font(META)
                            .color(c.text_secondary)
                            .dir(Direction::Ltr),
                    );
                }
                meta = meta.child(
                    text(i.t_args(
                        "extensions.repoSummary",
                        &[("count", &o.extensions.len().to_string())],
                    ))
                    .font(META)
                    .color(c.text_secondary),
                );
                details = details.child(meta);
            }
            left = left.child(details);
            let mut right = row().shrink().gap(6.).center_y().flex_wrap();
            right = right.child(dismiss_button(s, m, t, o));
            if o.conflict != Some(true) {
                let token = o.token.clone();
                let direct = single.then(|| o.extensions[0].pkg.clone());
                let enrolled = o.already_enrolled;
                let label = if single {
                    "extensions.install"
                } else {
                    "extSync.review"
                };
                right = right.child(
                    ActionButton::Secondary
                        .sm()
                        .disabled(m.offline || m.busy)
                        .build(c, i.t(label), move |s: &mut State| {
                            if let Some(pkg) = &direct {
                                s.send(Command::AcceptSyncedOffer {
                                    token: token.clone(),
                                    pkgs: vec![pkg.clone()],
                                });
                            } else {
                                s.extensions.review = Some(token.clone());
                                s.extensions.excluded.clear();
                                if !enrolled {
                                    s.send(Command::ReviewSyncedOffer {
                                        token: token.clone(),
                                    });
                                }
                            }
                        })
                        .key(format!("accept-{}", o.repo_id)),
                );
            }
            let mut item = col().key(format!("offer-{}", o.repo_id)).w_full().gap(2.);
            item = item.child(
                row()
                    .w_full()
                    .flex_wrap()
                    .gap(10.)
                    .center_y()
                    .px(2.)
                    .py(6.)
                    .radius(radius::CONTROL)
                    .hover_fill(c.row_hover)
                    .child(left)
                    .child(right),
            );
            if o.conflict == Some(true) {
                item = item.child(
                    text(i.t("extSync.conflict"))
                        .font(META)
                        .color(c.warn)
                        .wrap(),
                );
            }
            body = body.child(item);
        }
    }
    if sync.hidden_count > 0 {
        let token = sync.restore_token.clone();
        body = body.child(
            row()
                .key("dismissed-offers")
                .w_full()
                .center_y()
                .gap(8.)
                .pt(8.)
                .border_sides([1., 0., 0., 0.], c.border_hairline)
                .child(
                    text(format!("{} ({})", i.t("extSync.dismissed"), sync.hidden_count))
                        .font(META)
                        .color(c.text_secondary)
                        .grow(1.),
                )
                .child(
                    ActionButton::Ghost
                        .sm()
                        .disabled(m.busy)
                        .build(c, i.t("controls.restore"), move |s: &mut State| {
                            s.send(Command::RestoreSyncedOffers {
                                token: token.clone(),
                            });
                        })
                        .key("restore-offers"),
                ),
        );
    }
    if !sync.offers.is_empty() && sync.unavailable_on_desktop_count.unwrap_or_default() > 0 {
        body = body.child(
            text(i.t("extSync.unavailable"))
                .key("no-desktop")
                .font(META)
                .color(c.text_secondary),
        );
    }
    Card::new()
        .key("sync-offers")
        .outlined(true)
        .padding(14.)
        .child(body)
        .build(c)
}

fn verified_badge(s: &State, t: &Theme) -> El {
    row()
        .gap(4.)
        .center_y()
        .child(
            icon(&icons::SHIELD_CHECK, 14.)
                .color(t.colors.accent)
                .a11y_hidden(),
        )
        .child(
            text(s.i18n.t("extSync.signed"))
                .font(META)
                .color(t.colors.accent),
        )
}

fn fingerprint_card(s: &State, t: &Theme, fingerprint: &str) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    Card::new()
        .key("signed-fingerprint")
        .padding(10.)
        .child(
            col()
                .w_full()
                .gap(4.)
                .child(
                    row()
                        .gap(4.)
                        .center_y()
                        .child(
                            text(i.t("extSync.fingerprint"))
                                .font(META)
                                .color(c.text_secondary),
                        )
                        .child(InfoTip::new(i.t("extSync.compare")).build(c)),
                )
                .child(
                    text(fingerprint.to_owned())
                        .font(TextStyle::new(12.5, 400.).mono().lh(16.))
                        .color(c.text_primary)
                        .dir(Direction::Ltr)
                        .wrap_anywhere()
                        .selectable(true),
                ),
        )
        .build(c)
}

fn unverified_banner(
    s: &State,
    t: &Theme,
    http: bool,
    action: Option<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let mut message = i.t("extensions.unsignedWarning");
    if http {
        message.push('\n');
        message.push_str(&i.t("extensions.httpWarning"));
    }
    let mut banner = StatusBanner::warn()
        .card()
        .key("unsigned-warning")
        .icon(&icons::SHIELD_ALERT)
        .title(i.t("extensions.unverified"))
        .message(message);
    if let Some(action) = action {
        banner = banner.action(action);
    }
    banner.build(c, &t.kit)
}

fn public_key_card(s: &State, t: &Theme, value: &str) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    Card::new()
        .key("repo-public-key")
        .padding(10.)
        .child(
            col()
                .w_full()
                .gap(4.)
                .child(
                    text(i.t("extensions.publicKey"))
                        .font(META)
                        .color(c.text_secondary),
                )
                .child(
                    text(value.to_owned())
                        .font(TextStyle::new(12.5, 400.).mono().lh(16.))
                        .color(c.text_primary)
                        .dir(Direction::Ltr)
                        .wrap_anywhere()
                        .selectable(true),
                ),
        )
        .build(c)
}

fn signature(s: &State, t: &Theme, verified: bool, fingerprint: Option<&str>, http: bool) -> El {
    if let Some(fp) = fingerprint.filter(|fp| verified && !fp.trim().is_empty()) {
        col()
            .gap(8.)
            .w_full()
            .child(verified_badge(s, t))
            .child(fingerprint_card(s, t, fp))
    } else {
        unverified_banner(s, t, http, None)
    }
}

fn modal(s: &State, key: &str, title: String, width: f32) -> rune_kit::Dialog {
    ModalDialog::new(key, title)
        .width(width)
        .fit()
        .body_padded(true)
        .body_scrollable(true)
        .open(true)
        .close_label(s.i18n.t("common.close"))
}

fn review_dialog(s: &State, m: &ReaderState, t: &Theme, o: &SyncedRepoOffer) -> rune_kit::Dialog {
    let i = &s.i18n;
    let c = &t.colors;
    let name = if o.official {
        i.t("extSync.official")
    } else {
        o.name.clone()
    };
    let verified = o.verified == Some(true)
        && o
            .fingerprint
            .as_ref()
            .is_some_and(|fp| !fp.trim().is_empty());
    let http = o
        .index_url
        .as_deref()
        .or(o.address.as_deref())
        .is_some_and(|url| url.trim().to_ascii_lowercase().starts_with("http://"));
    let mut content = col().gap(12.).w_full();
    if !o.already_enrolled {
        let mut head = row().gap(8.).center_y().flex_wrap();
        head = head.child(
            text(name.clone())
                .role("heading")
                .font(TITLE)
                .color(c.text_primary)
                .dir(Direction::Auto)
                .wrap(),
        );
        if verified {
            head = head.child(verified_badge(s, t));
        } else {
            head = head.child(Badge::new(i.t("extensions.unverified")).tone(BadgeTone::Warn).build(c));
        }
        content = content.child(head);
        if let Some(address) = o.address.as_ref().or(o.index_url.as_ref()) {
            content = content.child(
                text(address.clone())
                    .font(META)
                    .color(c.text_secondary)
                    .dir(Direction::Ltr)
                    .wrap_anywhere()
                    .selectable(true),
            );
        }
        if o.warning == Some(true) {
            content = content.child(
                text(i.t("extSync.conflict"))
                    .font(BODY)
                    .color(c.warn)
                    .wrap(),
            );
        }
        if verified {
            if let Some(fp) = o.fingerprint.as_deref() {
                content = content.child(fingerprint_card(s, t, fp));
            }
        } else {
            let action = o.index_url.clone().map(|url| {
                let token = o.token.clone();
                let name = name.clone();
                ActionButton::Secondary
                    .sm()
                    .build(c, i.t("extSync.key"), move |s: &mut State| {
                        s.extensions.review = None;
                        s.extensions.repos = true;
                        s.extensions.form = Some(Form {
                            name: TextEdit::new(name.clone()),
                            url: TextEdit::new(url.clone()),
                            token: Some(token.clone()),
                            ..Default::default()
                        });
                    })
                    .key("offer-with-key")
            });
            content = content.child(unverified_banner(s, t, http, action));
        }
    }
    let mut pkgs = Vec::new();
    if !o.extensions.is_empty() {
        content = content.child(
            text(i.t("extSync.from"))
                .font(META)
                .color(c.text_secondary),
        );
        let mut list = col().w_full().gap(2.);
        for ext in &o.extensions {
            let pkg = ext.pkg.clone();
            let checked = !s.extensions.excluded.contains(&pkg);
            if checked {
                pkgs.push(pkg.clone());
            }
            let mut meta = language_name(i, &ext.lang);
            if let Some(version) = ext.version.as_deref().filter(|v| !v.is_empty()) {
                meta.push_str("  ");
                meta.push_str(version);
            }
            let toggle_pkg = pkg.clone();
            let checkbox = CheckboxRow::new(ext.name.clone(), checked)
                .description(meta)
                .key(format!("choose-{pkg}"))
                .build(c, move |s: &mut State| {
                    if !s.extensions.excluded.remove(&toggle_pkg) {
                        s.extensions.excluded.insert(toggle_pkg.clone());
                    }
                });
            let mut item = row().w_full().gap(10.).center_y().child(mark(
                s,
                t,
                &ext.name,
                offer_icon(m, o, &pkg),
                32.,
            ));
            item = item.child(el().grow(1.).min_w(0.).child(checkbox));
            if ext.adult == Some(true) {
                item = item.child(Badge::new("18+").tone(BadgeTone::Danger).build(c));
            }
            list = list.child(item);
        }
        content = content.child(list);
    }
    if o.unavailable_count.unwrap_or_default() > 0 {
        content = content.child(
            text(i.t("extSync.unavailable"))
                .font(META)
                .color(c.text_secondary)
                .pt(6.),
        );
    }
    let label = if o.already_enrolled {
        "extSync.install"
    } else if o.extensions.is_empty() {
        "extensions.trustAndAdd"
    } else if verified {
        "extSync.trust"
    } else {
        "extSync.unsigned"
    };
    let blocked = m.busy || m.offline || (pkgs.is_empty() && !o.extensions.is_empty());
    let token = o.token.clone();
    let accept = if verified || o.already_enrolled {
        ActionButton::Primary
    } else {
        ActionButton::Secondary
    }
    .disabled(blocked)
    .build(c, i.t(label), move |s: &mut State| {
        s.extensions.review = None;
        s.send(Command::AcceptSyncedOffer {
            token: token.clone(),
            pkgs: pkgs.clone(),
        });
    })
    .key("review-accept");
    let dismiss_token = o.token.clone();
    let dismiss = ActionButton::Ghost
        .sm()
        .disabled(m.busy)
        .build(c, i.t("extSync.decline"), move |s: &mut State| {
            s.extensions.review = None;
            s.send(Command::DismissSyncedOffer {
                token: dismiss_token.clone(),
            });
        })
        .key(format!("dismiss-{}-dialog", o.repo_id));
    let footer = row()
        .w_full()
        .flex_wrap()
        .center_y()
        .gap(8.)
        .child(dismiss)
        .child(el().grow(1.))
        .child(accept);
    let title = if o.already_enrolled {
        i.t_args("extSync.installFrom", &[("name", &name)])
    } else {
        i.t("extensions.reviewRepo")
    };
    modal(s, "review-offer", title, 520.)
        .on_close(|s: &mut State| s.extensions.review = None)
        .child(content)
        .footer(footer)
}

fn link_dialog(s: &State, t: &Theme, draft: &RepositoryDraft) -> rune_kit::Dialog {
    let i = &s.i18n;
    let c = &t.colors;
    let http = draft.index_url.trim().to_ascii_lowercase().starts_with("http://");
    let mut content = col()
        .gap(10.)
        .w_full()
        .child(
            text(draft.name.clone())
                .role("heading")
                .font(TITLE)
                .color(c.text_primary)
                .dir(Direction::Auto)
                .wrap(),
        )
        .child(
            text(draft.index_url.clone())
                .font(META)
                .color(c.text_secondary)
                .dir(Direction::Ltr)
                .wrap_anywhere(),
        );
    if draft.public_key.is_empty() {
        content = content.child(signature(s, t, false, None, http));
    } else {
        content = content.child(public_key_card(s, t, &draft.public_key));
    }
    modal(s, "repo-link", i.t("extensions.addCustomRepo"), 540.)
        .on_close(|s: &mut State| s.extensions.link = None)
        .child(content)
        .footer(
            row()
                .gap(8.)
                .flex_wrap()
                .child(
                    ActionButton::Secondary
                        .build(c, i.t("common.cancel"), |s: &mut State| {
                            s.extensions.link = None
                        })
                        .key("link-cancel"),
                )
                .child(
                    ActionButton::Primary
                        .build(c, i.t("extensions.reviewRepo"), |s: &mut State| {
                            if let Some(link) = s.extensions.link.take() {
                                s.extensions.repos = true;
                                s.extensions.form = Some(Form {
                                    name: TextEdit::new(link.name),
                                    url: TextEdit::new(link.index_url),
                                    key: TextEdit::new(link.public_key),
                                    token: None,
                                });
                            }
                        })
                        .key("link-review"),
                ),
        )
}

fn remove_dialog(s: &State, m: &ReaderState, t: &Theme, target: Removal) -> rune_kit::Dialog {
    let i = &s.i18n;
    let c = &t.colors;
    let (title, message) = match &target {
        Removal::Extension(_, name) => (
            i.t_args("extensions.removeTitle", &[("name", name)]),
            i.t("extensions.removeMessage"),
        ),
        Removal::Repository(_, name) => (
            i.t_args("extensions.removeRepoTitle", &[("id", name)]),
            i.t("extensions.removeRepoMessage"),
        ),
        Removal::Cookies(name, ids) => {
            let sites = m
                .sources
                .iter()
                .filter(|src| ids.contains(&src.source_id))
                .filter_map(|src| src.web.as_ref().map(|web| web.site.as_str()))
                .collect::<Vec<_>>()
                .join(", ");
            (
                i.t_args("webMenu.clearTitle", &[("source", name)]),
                i.t_args("webMenu.clearMessage", &[("site", &sites)]),
            )
        }
    };
    let confirm = if matches!(target, Removal::Cookies(..)) {
        "webMenu.clearCookies"
    } else {
        "common.remove"
    };
    modal(s, "confirm-remove", title, 440.)
        .on_close(|s: &mut State| s.extensions.removal = None)
        .child(
            text(message)
                .font(BODY)
                .color(c.text_secondary)
                .wrap(),
        )
        .footer(
            row()
                .w_full()
                .gap(8.)
                .flex_wrap()
                .child(el().grow(1.))
                .child(
                    ActionButton::Secondary
                        .build(c, i.t("common.cancel"), |s: &mut State| {
                            s.extensions.removal = None
                        })
                        .key("remove-cancel"),
                )
                .child(
                    ActionButton::Danger
                        .disabled(m.busy)
                        .build(c, i.t(confirm), move |s: &mut State| {
                            s.extensions.removal = None;
                            match &target {
                                Removal::Extension(pkg, _) => {
                                    s.send(Command::RemoveExtension { pkg: pkg.clone() })
                                }
                                Removal::Repository(id, _) => s.send(Command::RemoveRepository {
                                    repository: id.clone(),
                                }),
                                Removal::Cookies(_, ids) => {
                                    for source_id in ids {
                                        s.send(Command::ClearSourceCookies {
                                            source_id: source_id.clone(),
                                        })
                                    }
                                }
                            }
                        })
                        .key("remove-confirm"),
                ),
        )
}

fn repo_command(s: &mut State, command: Command) {
    s.extensions.error = None;
    let Some(rpc) = s.rpc() else {
        s.extensions.error = Some(s.i18n.t("errors.engineUnavailable"));
        s.extensions.confirming = None;
        return;
    };
    s.background(async move { rpc.call(command).await }, |s, result| {
        if result.is_err() {
            s.extensions.error = Some(s.i18n.t("errors.actionFailed"));
            s.extensions.confirming = None;
        }
    });
}

fn repo_review(s: &State, m: &ReaderState, t: &Theme, p: &PendingRepository) -> rune_kit::Dialog {
    let i = &s.i18n;
    let c = &t.colors;
    let verified = p.verified && p.fingerprint.as_ref().is_some_and(|v| !v.trim().is_empty());
    let http = p.index_url.trim().to_ascii_lowercase().starts_with("http://");
    let name = p
        .name
        .clone()
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| p.id.clone());
    let mut head = row().gap(8.).center_y().flex_wrap();
    head = head.child(
        text(name)
            .role("heading")
            .font(TITLE)
            .color(c.text_primary)
            .dir(Direction::Auto)
            .wrap(),
    );
    if verified {
        head = head.child(verified_badge(s, t));
    } else {
        head = head.child(Badge::new(i.t("extensions.unverified")).tone(BadgeTone::Warn).build(c));
    }
    let mut body = col()
        .gap(10.)
        .w_full()
        .child(head)
        .child(
            text(i.t_args(
                "extensions.repoSummary",
                &[("count", &p.extension_count.to_string())],
            ))
            .font(META)
            .color(c.text_secondary),
        )
        .child(
            text(p.index_url.clone())
                .font(META)
                .color(c.text_secondary)
                .dir(Direction::Ltr)
                .wrap_anywhere()
                .selectable(true),
        );
    if verified {
        if let Some(fp) = p.fingerprint.as_deref() {
            body = body.child(fingerprint_card(s, t, fp));
        }
    } else {
        body = body.child(unverified_banner(s, t, http, None));
    }
    if let Some(warning) = &p.warning {
        body = body.child(
            text(warning.clone())
                .font(META)
                .color(c.warn)
                .wrap(),
        );
    }
    if let Some(error) = s
        .extensions
        .error
        .clone()
        .or_else(|| m.error.as_deref().map(|code| s.action_failure(code)))
    {
        body = body.child(
            StatusBanner::danger()
                .card()
                .key("repo-error")
                .message(error)
                .icon(&icons::ALERT_CIRCLE)
                .build(c, &t.kit),
        );
    }
    let cancel = |s: &mut State| {
        s.extensions.error = None;
        s.send(Command::CancelRepository)
    };
    let blocked = m.busy || s.extensions.confirming.is_some();
    let actions = row()
        .gap(8.)
        .flex_wrap()
        .child(
            ActionButton::Secondary
                .disabled(blocked)
                .build(c, i.t("common.cancel"), cancel)
                .key("repo-cancel"),
        )
        .child(
            ActionButton::Primary
                .disabled(blocked || !RepositoryDraft::valid_index(&p.index_url))
                .build(
                    c,
                    i.t("extensions.trustAndAdd"),
                    move |s: &mut State| {
                        s.extensions.confirming = Some(Confirmation::begin(s));
                        repo_command(
                            s,
                            Command::ConfirmRepository {
                                accept_unsigned: !verified,
                            },
                        );
                    },
                )
                .key("repo-trust"),
        );
    modal(s, "repo-review", i.t("extensions.confirmTrust"), 520.)
        .close_disabled(blocked)
        .on_close(cancel)
        .child(body)
        .footer(actions)
}

fn submit_repo(s: &mut State) {
    let Some(f) = &s.extensions.form else {
        return;
    };
    let index_url = f.url.text.trim().to_owned();
    if !RepositoryDraft::valid_index(&index_url) {
        return;
    }
    if s.startup
        .state
        .as_ref()
        .is_none_or(|m| m.offline || m.busy)
    {
        return;
    }
    let command = Command::CheckRepository {
        name: f.name.text.trim().into(),
        index_url,
        public_key: f.key.text.trim().into(),
        offer_token: f.token.clone(),
    };
    repo_command(s, command);
}

fn repo_form(s: &State, t: &Theme, f: &Form) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let http = f.url.text.trim().to_ascii_lowercase().starts_with("http://");
    let mut body = col().gap(10.).w_full().child(
        text(i.t("extensions.addCustomRepo"))
            .role("heading")
            .font(TITLE)
            .color(c.text_primary),
    );
    for (key, edit, lens) in [
        (
            "extensions.indexUrl",
            &f.url,
            (|f: &mut Form| &mut f.url) as fn(&mut Form) -> &mut TextEdit,
        ),
        ("extensions.repoName", &f.name, |f: &mut Form| &mut f.name),
        ("extensions.publicKey", &f.key, |f: &mut Form| &mut f.key),
    ] {
        let label = i.t(key);
        let direction = if key == "extensions.repoName" {
            Direction::Auto
        } else {
            Direction::Ltr
        };
        if f.token.is_some() && key == "extensions.indexUrl" {
            body = body.child(
                col()
                    .gap(4.)
                    .w_full()
                    .child(
                        text(label)
                            .font(META)
                            .color(c.text_secondary),
                    )
                    .child(
                        text(edit.text.clone())
                            .font(BODY)
                            .color(c.text_primary)
                            .dir(Direction::Ltr)
                            .wrap_anywhere()
                            .selectable(true),
                    ),
            );
            continue;
        }
        let input = SearchInput::text(edit, "")
            .width(None)
            .dir(direction)
            .on_edit_opt(move |s: &mut State| {
                s.extensions.form.as_mut().map(lens)
            })
            .on_submit(|s: &mut State, _| submit_repo(s))
            .build(&t.kit)
            .key(key);
        body = body.child(Field::new().label(label).control(input).build(&t.kit));
    }
    if f.key.text.trim().is_empty() {
        body = body.child(unverified_banner(s, t, http, None));
    }
    body
}

fn repositories(s: &State, m: &ReaderState, t: &Theme) -> rune_kit::Dialog {
    let i = &s.i18n;
    let c = &t.colors;
    let mut body = col().gap(14.).w_full();
    if let Some(limit) = m
        .cloud
        .as_ref()
        .filter(|cloud| cloud.extension_sync_available == Some(true))
        .and_then(|cloud| cloud.extension_sync_limit.as_ref())
    {
        let repo = limit.kind == ExtensionSyncLimitKind::Repos;
        body = body.child(
            StatusBanner::neutral()
                .card()
                .key("sync-limit")
                .title(i.t(if repo {
                    "extSync.repoLimit"
                } else {
                    "extSync.sourceLimit"
                }))
                .message(i.t_args(
                    if repo {
                        "extSync.repoLimitNote"
                    } else {
                        "extSync.sourceLimitNote"
                    },
                    &[("limit", &limit.limit.to_string())],
                ))
                .build(c, &t.kit),
        );
    }
    for repo in &m.repositories {
        let name = repo
            .name
            .clone()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| repo.id.clone());
        let verified = repo.verified
            && repo
                .fingerprint
                .as_ref()
                .is_some_and(|v| !v.trim().is_empty());
        let mut title = row().gap(6.).center_y().flex_wrap();
        title = title.child(
            text(name.clone())
                .font(TextStyle {
                    weight: 500.,
                    ..BODY
                })
                .color(c.text_primary)
                .dir(Direction::Auto)
                .truncate(),
        );
        if !verified {
            title = title.child(Badge::new(i.t("extensions.unverified")).tone(BadgeTone::Warn).build(c));
        }
        let mut info = col().grow(1.).min_w(0.).gap(2.).child(title).child(
            text(repo.index_url.clone())
                .font(META)
                .color(c.text_secondary)
                .dir(Direction::Ltr)
                .wrap_anywhere()
                .selectable(true),
        );
        if repo.local_only == Some(true) {
            info = info.child(
                text(i.t("extSync.local"))
                    .font(META)
                    .color(c.text_secondary),
            );
        }
        if let Some(problem) = &repo.problem {
            info = info.child(
                text(problem.clone())
                    .font(META)
                    .color(c.danger)
                    .wrap(),
            );
        }
        let mut line = row().w_full().min_h(56.).gap(8.).center_y().child(info);
        if !repo.builtin {
            let target = Removal::Repository(repo.id.clone(), name.clone());
            let remove_label = i.t_args("extensions.removeRepo", &[("id", &name)]);
            line = line.child(
                IconButton::new(&icons::TRASH, remove_label)
                    .variant(IconButtonKind::Danger)
                    .size(ActionSize::Md)
                    .tooltip(i.t("common.remove"))
                    .disabled(m.busy)
                    .key(format!("repo-remove-{}", repo.id))
                    .build(c, move |s: &mut State| {
                        s.extensions.removal = Some(target.clone());
                    }),
            );
        }
        let id = repo.id.clone();
        let on = repo.enabled;
        let label = i.t_args("extensions.enableRepo", &[("id", &name)]);
        let switch = Switch::new(on)
            .disabled(m.busy)
            .build(c, label, move |s: &mut State| {
                s.send(Command::SetRepositoryEnabled {
                    repository: id.clone(),
                    enabled: !on,
                })
            });
        line = line.child(el().key(format!("repo-toggle-{}", repo.id)).child(switch));
        body = body.child(
            line.key(format!("repo-{}", repo.id))
                .px(4.)
                .py(4.)
                .radius(radius::CONTROL)
                .hover_fill(c.row_hover),
        );
    }
    let error = s
        .extensions
        .error
        .clone()
        .or_else(|| m.error.as_deref().map(|code| s.action_failure(code)));
    let footer = if let Some(f) = s.extensions.form.as_ref().filter(|f| valid_prefill(m, f)) {
        body = body.child(repo_form(s, t, f));
        if let Some(error) = error {
            body = body.child(
                StatusBanner::danger()
                    .card()
                    .key("repo-error")
                    .message(error)
                    .icon(&icons::ALERT_CIRCLE)
                    .build(c, &t.kit),
            );
        }
        ActionButton::Primary
            .disabled(
                m.offline || m.busy || !RepositoryDraft::valid_index(f.url.text.trim()),
            )
            .build(c, i.t("extensions.reviewRepo"), |s: &mut State| {
                submit_repo(s);
            })
            .key("repo-check")
    } else {
        if let Some(error) = error {
            body = body.child(
                StatusBanner::danger()
                    .card()
                    .key("repo-error")
                    .message(error)
                    .icon(&icons::ALERT_CIRCLE)
                    .build(c, &t.kit),
            );
        }
        ActionButton::Secondary
            .build(c, i.t("extensions.addCustomRepo"), |s: &mut State| {
                s.extensions.form = Some(Form::default());
            })
            .key("repo-add")
    };
    modal(s, "repositories", i.t("extensions.reposTitle"), 560.)
        .on_close(|s: &mut State| {
            s.extensions.repos = false;
            s.extensions.form = None;
            s.extensions.error = None;
        })
        .child(body)
        .footer(footer)
}

fn empty_state(
    s: &State,
    t: &Theme,
    section: Section,
    filtered: bool,
    has_available: bool,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    if filtered {
        return EmptyState::new(&icons::SEARCH_X, c, i.t("extensions.noMatch"))
            .actions(
                ActionButton::Secondary
                    .build(c, i.t("extensions.clearSearchAndFilters"), |s: &mut State| {
                        s.extensions.adult = None;
                        s.extensions.query = TextEdit::default();
                        browse::clear_languages(s);
                    })
                    .key("clear-extension-search"),
            )
            .build(c)
            .key("extensions-empty");
    }
    let (key, detail, action) = match section {
        Section::All => (
            "extensions.emptyAll",
            None,
            Some(
                ActionButton::Secondary
                    .build(c, i.t("extensions.addCustomRepo"), |s: &mut State| {
                        s.extensions.repos = true;
                        s.extensions.form = Some(Form::default());
                    })
                    .key("empty-add-repo"),
            ),
        ),
        Section::Updates => ("extensions.emptyUpdates", None, None),
        Section::Installed => (
            "extensions.emptyInstalled",
            None,
            has_available.then(|| {
                ActionButton::Secondary
                    .build(c, i.t("extensions.showAvailable"), |s: &mut State| {
                        s.extensions.section = Section::Available;
                    })
                    .key("show-available")
            }),
        ),
        Section::Available => (
            "extensions.emptyAvailable",
            Some("extensions.emptyAvailableHint"),
            Some(
                ActionButton::Secondary
                    .build(c, i.t("extensions.repositories"), |s: &mut State| {
                        s.extensions.repos = true;
                    })
                    .key("empty-repos"),
            ),
        ),
    };
    let mut state = EmptyState::new(&icons::PUZZLE, c, i.t(key)).detail_opt(detail.map(|d| i.t(d)));
    if let Some(action) = action {
        state = state.actions(action);
    }
    state.build(c).key("extensions-empty")
}

fn local_extension(s: &State, m: &ReaderState, t: &Theme) -> Option<El> {
    let local = m.local_extension.as_ref()?;
    let c = &t.colors;
    let mut item = ListRow::new(local.clone())
        .key("local-extension-row")
        .height(56.)
        .leading(mark(s, t, local, None, 36.));
    if let Some(src) = m
        .sources
        .iter()
        .find(|src| src.name == *local && src.configurable == Some(true))
    {
        item = item.trailing(settings_button(s, t, &src.source_id, &src.name));
    }
    Some(
        col()
            .w_full()
            .gap(6.)
            .child(
                text(s.i18n.t("extensions.localExtension"))
                    .role("heading")
                    .font(TITLE)
                    .color(c.text_primary),
            )
            .child(item.build(c)),
    )
}

pub fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let x = &s.extensions;
    let mut layer = Vec::new();
    let mut page = col()
        .w_full()
        .grow(1.)
        .min_h(0.)
        .child(header(s, m, t, &mut layer))
        .child(toolbar(s, m, t));
    let mut content = col().w_full().gap(16.);
    if let Some(msg) = &m.extension_notice
        && x.dismissed_notice.as_ref() != Some(msg)
    {
        let msg = msg.clone();
        let dismiss = msg.clone();
        content = content.child(
            StatusBanner::accent()
                .key("extensions-notice")
                .message(msg)
                .close_label(i.t("controls.dismissNotification"))
                .on_close(move |s: &mut State| s.extensions.dismissed_notice = Some(dismiss.clone()))
                .build(c, &t.kit),
        );
    }
    if m.offline {
        content = content.child(
            text(i.t("extensions.offlineNote"))
                .font(BODY)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    if let Some(sync) = sync(m) {
        content = content.child(offers(s, m, t, sync));
    }
    let rows = visible(s, m);
    if rows.is_empty() {
        let filtered = x.adult.is_some()
            || !browse::language_codes(s).is_empty()
            || !x.query.text.trim().is_empty();
        let has_available = m
            .extension_rows
            .iter()
            .any(|r| in_section(r, Section::Available));
        content = content.child(empty_state(s, t, x.section, filtered, has_available));
    } else if x.section == Section::All {
        for (section, key) in [
            (Section::Updates, "extensions.updates"),
            (Section::Installed, "extensions.installed"),
            (Section::Available, "extensions.available"),
        ] {
            let items: Vec<_> = rows
                .iter()
                .copied()
                .filter(|r| group(r) == section)
                .collect();
            if items.is_empty() {
                continue;
            }
            content = content.child(
                col()
                    .key(format!("group-{key}"))
                    .w_full()
                    .gap(4.)
                    .child(
                        text(i.t(key))
                            .role("heading")
                            .font(TITLE)
                            .color(c.text_primary),
                    )
                    .children(
                        items
                            .into_iter()
                            .map(|r| catalog_row(s, m, t, r, &mut layer)),
                    ),
            );
        }
    } else {
        content = content.child(
            col()
                .key("extension-list")
                .w_full()
                .gap(2.)
                .children(
                    rows.iter()
                        .copied()
                        .map(|r| catalog_row(s, m, t, r, &mut layer)),
                ),
        );
    }
    if matches!(x.section, Section::All | Section::Installed)
        && let Some(local) = local_extension(s, m, t)
    {
        content = content.child(local);
    }
    let scroll = col()
        .grow(1.)
        .min_h(0.)
        .scroll(ScrollSpec::default())
        .child(
            PageColumn::new()
                .child(content)
                .build()
                .key("extensions-column"),
        );
    page = page.child(scroll);
    let modal = if let Some(p) = &m.pending_repository {
        p.offer_token
            .as_ref()
            .is_none_or(|token| {
                x.form.as_ref().is_some_and(|f| {
                    f.token.as_ref() == Some(token)
                        && valid_prefill(m, f)
                        && f.url.text == p.index_url
                })
            })
            .then(|| repo_review(s, m, t, p))
    } else if let Some(draft) = &x.link {
        Some(link_dialog(s, t, draft))
    } else if let Some(target) = &x.removal {
        Some(remove_dialog(s, m, t, target.clone()))
    } else if x.repos {
        Some(repositories(s, m, t))
    } else {
        x.review
            .as_deref()
            .and_then(|token| offer(m, token))
            .filter(|o| o.reviewed || o.already_enrolled)
            .map(|o| review_dialog(s, m, t, o))
    };
    if let Some(dialog) = modal {
        dialog.build(&t.kit, &mut layer);
    } else {
        browse::settings_dialog(s, m, t, &mut layer);
    }
    page.children(layer)
}

#[cfg(any(debug_assertions, test))]
pub(crate) fn scene(s: &mut State, with_offer: bool) {
    use grimoire_core::{CloudAccountState, SyncedExtensionItem};
    s.scene("en", false);
    s.route = Route::Extensions;
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.view = ViewName::Extensions;
    m.cloud = Some(CloudAccountState {
        extension_sync_available: Some(true),
        sync_extensions_enabled: Some(true),
        ..Default::default()
    });
    let mut sync = ExtensionSyncOffersState {
        unavailable_on_desktop_count: Some(1),
        ..Default::default()
    };
    if with_offer {
        let icon = "https://example.org/official.png";
        if let Some(image) = std::env::var_os("GRIMOIRE_SCENE_ICON")
            .and_then(|p| std::fs::read(p).ok())
            .and_then(|b| decode_icon(&b))
        {
            s.extensions.images.push_back((icon.to_owned(), image));
        }
        sync.hidden_count = 2;
        sync.restore_token = "restore".into();
        sync.offers.push(SyncedRepoOffer {
            token: "offer".into(),
            repo_id: "official".into(),
            official: true,
            already_enrolled: true,
            extensions: vec![SyncedExtensionItem {
                pkg: "sample".into(),
                name: "River Tales".into(),
                lang: "en".into(),
                version: Some("1.2.4".into()),
                icon_url: Some(icon.into()),
                ..Default::default()
            }],
            ..Default::default()
        });
    }
    m.extension_sync = Some(sync);
    for (n, name) in ["Northstar", "Paper Garden", "Story House", "Blue Lantern"]
        .iter()
        .enumerate()
    {
        m.extension_rows.push(ExtensionItem {
            name: name.to_string(),
            pkg: n.to_string(),
            repository: "official".into(),
            lang: if n == 2 { "fr" } else { "en" }.into(),
            installed_version: (n < 3).then(|| "1.0.2".into()),
            available_version: Some("1.1.0".into()),
            status: match n {
                0 => ExtensionStatus::Update,
                3 => ExtensionStatus::Available,
                _ => ExtensionStatus::Installed,
            },
            ..Default::default()
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use grimoire_core::{ExtensionInstallProgress, RepositoryView, SyncedExtensionItem};
    use rune::Env;

    #[test]
    fn offers_show_correct_labels_and_do_not_count_uninstall_as_dismissal() {
        for with_offer in [true, false] {
            let mut rt = desktop().headless_runtime((1280., 800.), Env::new(!with_offer, 1.));
            rt.update(move |s, _| scene(s, with_offer));
            rt.frame(0.);
            for key in ["group-extensions.installed", "group-extensions.available"] {
                assert!(rt.find(key).is_some(), "{key}");
            }
            for key in [
                "sync-offers",
                "no-desktop",
                "dismissed-offers",
                "restore-offers",
                "offer-icon-official",
                "accept-official",
                "dismiss-official",
            ] {
                assert_eq!(rt.find(key).is_some(), with_offer, "{key}");
            }
            let text = rt
                .elements()
                .into_iter()
                .filter_map(|e| e.text)
                .collect::<Vec<_>>()
                .join(" ");
            assert!(!text.contains("Hidden offers"));
            assert_eq!(text.contains("Dismissed offers"), with_offer);
            assert_eq!(text.contains("From your other devices"), with_offer);
            assert_eq!(
                text.contains("Some other extensions have no Desktop version"),
                with_offer
            );
            rt.click("extension-menu-official-1");
            rt.frame(0.);
            rt.click("remove-official-1");
            rt.frame(0.);
            rt.click("remove-confirm");
            assert_eq!(rt.find("dismissed-offers").is_some(), with_offer);
        }
    }

    #[test]
    fn conflicting_single_offer_hides_install_and_shows_conflict() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, true);
            Arc::make_mut(s.startup.state.as_mut().unwrap())
                .extension_sync
                .as_mut()
                .unwrap()
                .offers[0]
                .conflict = Some(true);
        });
        rt.frame(0.);
        assert!(rt.find("accept-official").is_none());
        assert!(rt.find("dismiss-official").is_some());
        assert!(rt.elements().iter().any(|e| {
            e.text
                .as_deref()
                .is_some_and(|t| t.contains("The signing key or address differs"))
        }));
    }

    #[test]
    fn incompatible_rows_show_in_all_and_available() {
        let mut s = State::default();
        scene(&mut s, false);
        let mut row = s
            .startup
            .state
            .as_ref()
            .unwrap()
            .extension_rows
            .first()
            .unwrap()
            .clone();
        row.status = ExtensionStatus::Incompatible;
        row.reason = Some("Requires a newer version".into());
        let mut m = s.startup.state.as_ref().unwrap().as_ref().clone();
        m.extension_rows.clear();
        m.extension_rows.push(row);
        s.extensions.section = Section::All;
        assert_eq!(visible(&s, &m).len(), 1);
        s.extensions.section = Section::Available;
        assert_eq!(visible(&s, &m).len(), 1);
    }

    #[test]
    fn installed_row_menu_offers_source_sign_in() {
        use grimoire_core::{BrowseSource, SourceWeb};
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, false);
            Arc::make_mut(s.startup.state.as_mut().unwrap())
                .sources
                .push(BrowseSource {
                    source_id: "10".into(),
                    name: "Northstar".into(),
                    pkg: Some("1".into()),
                    web: Some(SourceWeb {
                        site: "example.org".into(),
                        login_url: Some("https://example.org/login".into()),
                        ..Default::default()
                    }),
                    ..Default::default()
                });
        });
        rt.frame(0.);
        rt.click("extension-menu-official-1");
        rt.frame(0.);
        assert!(rt.find("extension-login-10").is_some());
    }

    #[test]
    fn chinese_content_filters_apply_to_extension_rows() {
        let mut s = State::default();
        scene(&mut s, false);
        s.extensions.section = Section::All;
        s.settings.prefs.content_languages = vec!["zh-CN".into(), "zh-TW".into()];
        browse::apply_languages(&mut s);
        let mut m = s.startup.state.as_ref().unwrap().as_ref().clone();
        for (row, lang) in m
            .extension_rows
            .iter_mut()
            .zip(["zh-cn", "ZH-TW", "en", "es"])
        {
            row.lang = lang.into();
        }
        assert_eq!(visible(&s, &m).len(), 2);
    }

    #[test]
    fn offers_require_both_sync_flags_independently_of_the_pin() {
        let mut s = State::default();
        scene(&mut s, true);
        let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
        assert!(sync(m).is_some());
        m.hidden_shelf_pin_configured = true;
        assert!(sync(m).is_some());
        m.hidden_shelves_unlocked = true;
        assert!(sync(m).is_some());
        m.cloud.as_mut().unwrap().sync_extensions_enabled = Some(false);
        assert!(sync(m).is_none());
        m.cloud.as_mut().unwrap().sync_extensions_enabled = Some(true);
        m.cloud.as_mut().unwrap().extension_sync_available = None;
        assert!(sync(m).is_none());
    }

    #[test]
    fn locked_shelves_keep_review_dismissals_and_unsigned_prefill() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, true);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            let o = &mut m.extension_sync.as_mut().unwrap().offers[0];
            o.official = false;
            o.already_enrolled = false;
            o.name = "Example Catalog".into();
            o.index_url = Some("https://example.org/custom.json".into());
            o.repo_id = "sample".into();
            m.has_hidden_shelves = true;
            m.hidden_shelf_pin_configured = true;
            m.hidden_shelves_unlocked = false;
            m.locked_novels = Some(vec!["1:private-book".into()]);
        });
        rt.frame(0.);
        assert!(
            !rt.elements()
                .iter()
                .any(|e| e.text.as_ref().is_some_and(|t| t.contains("private-book")))
        );
        assert!(rt.find("sync-offers").is_some() && rt.find("dismissed-offers").is_some());
        assert!(
            rt.state
                .startup
                .state
                .as_ref()
                .unwrap()
                .categories
                .is_empty()
        );
        assert!(rt.state.startup.state.as_ref().unwrap().library.is_empty());
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("Example Catalog"))
        );
        rt.click("accept-sample");
        assert_eq!(rt.state.extensions.review.as_deref(), Some("offer"));
        assert!(rt.find("review-accept").is_none());
        rt.update(|s, _| {
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.extension_sync.as_mut().unwrap().offers[0].reviewed = true;
            receive(s);
        });
        rt.frame(0.);
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_ref().is_some_and(|v| v.contains("River Tales")))
        );
        assert!(rt.find("unsigned-warning").is_some());
        rt.click("offer-with-key");
        assert!(rt.state.extensions.form.is_some());
        rt.update(|s, _| {
            Arc::make_mut(s.startup.state.as_mut().unwrap()).hidden_shelves_unlocked = true;
            receive(s);
        });
        rt.frame(0.);
        assert!(rt.state.extensions.form.is_some());
        assert!(rt.find("sync-offers").is_some());
    }

    #[test]
    fn offer_icons_use_item_then_official_catalog_only() {
        let mut s = State::default();
        scene(&mut s, true);
        let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
        let mut o = m.extension_sync.as_ref().unwrap().offers[0].clone();
        assert_eq!(
            offer_icon(m, &o, "sample"),
            Some("https://example.org/official.png")
        );
        o.extensions[0].icon_url = None;
        m.extension_rows.push(ExtensionItem {
            pkg: "sample".into(),
            repository: "custom".into(),
            icon_url: Some("unrelated".into()),
            ..Default::default()
        });
        assert!(offer_icon(m, &o, "sample").is_none());
        m.repositories.push(RepositoryView {
            builtin: true,
            id: "builtin".into(),
            ..Default::default()
        });
        m.extension_rows.push(ExtensionItem {
            pkg: "sample".into(),
            repository: "builtin".into(),
            icon_url: Some("cached".into()),
            ..Default::default()
        });
        assert_eq!(offer_icon(m, &o, "sample"), Some("cached"));
        assert!(decode_icon(b"invalid image").is_none());
    }

    #[test]
    fn progress_failure_and_filtering_are_scoped_to_repository_and_package() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, false);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.extension_installs = vec![
                ExtensionInstallProgress {
                    repository: "official".into(),
                    pkg: "0".into(),
                    bytes_read: 25,
                    total_bytes: 40,
                    ..Default::default()
                },
                ExtensionInstallProgress {
                    repository: "official".into(),
                    pkg: "3".into(),
                    error: Some("Download stopped".into()),
                    ..Default::default()
                },
            ];
        });
        rt.frame(0.);
        assert!(rt.find("progress-official-0").is_some());
        assert!(rt.find("install-official-0").is_none());
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("62%"))
        );
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("Retry"))
        );
        rt.click_by_role_in("extensions-tabs", "button", "Installed");
        rt.frame(0.);
        assert!(rt.find("install-official-3").is_none());
        rt.click("extensions-filters");
        rt.frame(0.);
        rt.click("language-fr");
        rt.frame(0.);
        assert!(rt.find("extension-official-2").is_some());
        assert!(rt.find("extension-official-0").is_none());
        rt.update(|s, _| s.extensions.query = TextEdit::new("nothing"));
        rt.frame(0.);
        rt.click("extensions-filters");
        rt.frame(0.);
        rt.click("clear-extension-search");
        rt.frame(0.);
        assert!(rt.find("extension-official-0").is_some());
    }

    #[test]
    fn link_requires_explicit_review_and_repository_trust() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, tx| {
            scene(s, false);
            open_url(
                s,
                "grimoire://add-repo?name=Sample+Shelf&url=https%3A%2F%2Fexample.org%2Findex.json",
                tx,
            );
        });
        rt.frame(0.);
        assert!(rt.find("link-review").is_some());
        assert!(rt.find("repo-trust").is_none());
        rt.click("link-review");
        assert_eq!(
            rt.state.extensions.form.as_ref().unwrap().name.text,
            "Sample Shelf"
        );
        assert!(rt.find("repo-check").is_some());
        assert!(rt.find("unsigned-warning").is_some());
        rt.update(|s, _| {
            Arc::make_mut(s.startup.state.as_mut().unwrap()).pending_repository =
                Some(PendingRepository {
                    index_url: "https://example.org/index.json".into(),
                    verified: true,
                    fingerprint: Some(" ".into()),
                    ..Default::default()
                });
        });
        rt.frame(0.);
        assert!(rt.find("unsigned-warning").is_some());
        assert!(rt.find("repo-trust").is_some());
    }

    #[test]
    fn repository_confirmation_waits_for_engine_completion() {
        let mut s = State::default();
        scene(&mut s, false);
        s.extensions.form = Some(Form::default());
        Arc::make_mut(s.startup.state.as_mut().unwrap()).pending_repository =
            Some(Default::default());
        s.extensions.confirming = Some(Confirmation::begin(&s));
        receive(&mut s);
        assert!(s.extensions.confirming.is_some());
        s.startup.failure_seq += 1;
        receive(&mut s);
        assert!(s.extensions.confirming.is_none());
        assert!(s.extensions.form.is_some());
        s.extensions.confirming = Some(Confirmation::begin(&s));
        s.startup.busy_seq += 1;
        Arc::make_mut(s.startup.state.as_mut().unwrap()).pending_repository = None;
        receive(&mut s);
        assert!(s.extensions.confirming.is_none());
        assert!(s.extensions.form.is_none());
    }

    #[test]
    fn malformed_links_never_prefill() {
        let prefix = "grimoire://add-repo?url=https://example.org/index.json";
        for link in [
            "grimoire://add-repo?url=http://example.org/i.json",
            "grimoire://add-repo?url=file:///example.json",
            "grimoire://add-repo?url=https://user@example.org/i.json",
            &format!("{prefix}&key=invalid"),
            &format!("{prefix}&url=https://example.org/i.json"),
        ] {
            assert!(RepositoryDraft::from_link(link).is_none());
        }
        let link = format!("{prefix}&key={}=", "A".repeat(43));
        assert_eq!(
            RepositoryDraft::from_link(&link).unwrap().public_key.len(),
            44
        );
    }

    #[test]
    fn repositories_menu_protects_builtin_and_confirms_removal() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, false);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            for id in ["official", "example"] {
                m.repositories.push(RepositoryView {
                    id: id.into(),
                    builtin: id == "official",
                    index_url: "https://example.org/index.json".into(),
                    ..Default::default()
                });
            }
        });
        rt.frame(0.);
        rt.click("extensions-menu");
        rt.frame(0.);
        rt.click("repositories");
        rt.frame(0.);
        assert!(rt.find("repo-remove-official").is_none());
        rt.click("repo-remove-example");
        rt.frame(0.);
        assert!(rt.find("remove-confirm").is_some());
        rt.click("remove-cancel");
        rt.frame(0.);
        rt.click("repo-add");
        rt.frame(0.);
        assert!(rt.find("extensions.publicKey").is_some());
    }

    #[test]
    fn reviewed_packages_are_selectable_before_acceptance() {
        let mut rt = desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, true);
            Arc::make_mut(s.startup.state.as_mut().unwrap())
                .extension_sync
                .as_mut()
                .unwrap()
                .offers[0]
                .extensions
                .push(SyncedExtensionItem {
                    name: "Second".into(),
                    pkg: "other".into(),
                    ..Default::default()
                });
        });
        rt.frame(0.);
        rt.click("accept-official");
        rt.frame(0.);
        rt.click("choose-other");
        rt.frame(0.);
        assert!(rt.state.extensions.excluded.contains("other"));
        rt.click("choose-sample");
        rt.frame(0.);
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.key.as_deref() == Some("review-accept") && e.disabled)
        );
    }
}
