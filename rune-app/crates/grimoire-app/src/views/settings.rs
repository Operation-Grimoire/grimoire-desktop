//! Settings use the same rows for display and search. The sidecar owns the model.
//! Local preferences are kept separately, scoped to the active data directory.
use super::{
    State,
    modals::{self, Dialog, Pin},
};
use grimoire_core::{
    BookLockerState, CloudAccountState, CloudPause, ColorTheme, Command, DesktopPreferences,
    GithubStatus, MarkAsReadStrategy, ReaderColorTheme, ReaderFont, ReaderState, ReaderTextAlign,
    Route, SettingsTab as Tab, SyncStatus, ThemeMode, ViewName,
};
use grimoire_i18n::I18n;
use grimoire_theme::{BODY, DISPLAY, META, Theme, components::*, icons};
use grimoire_theme::Colors;
use rune::{
    Color, Direction, El, Icon, ScrollSpec, TextStyle, TextEdit, Tx, col, el, icon, row, text,
};
use rune_headless::Button as HeadlessButton;
use std::{
    cell::RefCell,
    collections::HashSet,
    fs,
    path::{Path, PathBuf},
    rc::Rc,
    sync::Arc,
    time::Duration,
};

pub(super) use grimoire_theme::icons::{BOOK_OPEN as BOOK, CLOUD};

#[derive(Default)]
pub struct Settings {
    pub prefs: DesktopPreferences,
    pub(crate) offer: Option<grimoire_platform::updater::Update>,
    importing_updates: bool,
    checked: Option<(u64, &'static str)>,
    check_id: u64,
    download_id: u64,
    transfer: Option<tokio::task::AbortHandle>,
    font: Option<Vec<u8>>,
    pub search: TextEdit,
    directory: Option<PathBuf>,
    loaded_generation: Option<u64>,
    user_agent: TextEdit,
    network_generation: Option<u64>,
    github: GithubStatus,
    privacy: Option<Privacy>,
    cloud_key: TextEdit,
    pub(crate) has_cloud_key: bool,
    provider_busy: bool,
    provider_state: Option<&'static str>,
    cloud_voices: Vec<(String, String)>,
    biometric: Option<bool>,
    biometric_pin: Option<bool>,
    saving_privacy: bool,
    github_request: u64,
    storage: Option<Storage>,
    pub(super) voices: Vec<String>,
    voices_generation: Option<u64>,
    pub(crate) languages_open: bool,
    reports_expanded: Option<HashSet<usize>>,
}

impl Settings {
    pub(super) fn cloud_voice_label(&self) -> &str {
        self.cloud_voices
            .iter()
            .find(|(id, _)| Some(id) == self.prefs.cloud_voice.as_ref())
            .map_or("ElevenLabs", |(_, name)| name.as_str())
    }

    pub(crate) fn reset_requests(&mut self) {
        self.cancel_download();
        self.saving_privacy = false;
        self.provider_busy = false;
        self.importing_updates = false;
        self.biometric_pin = None;
        self.loaded_generation = None;
        self.checked = None;
        self.voices_generation = None;
        self.cloud_key = TextEdit::new("").secure();
    }
}

fn inherit_updates(
    p: &mut DesktopPreferences,
    old: grimoire_platform::source_browser::LegacyUpdates,
) {
    if p.update_channel.is_none() {
        p.update_channel = old
            .update_channel
            .filter(|v| matches!(v.as_str(), "stable" | "alpha" | "beta"));
    }
    if p.skipped_version.is_empty() && semver::Version::parse(&old.skipped_update_version).is_ok() {
        p.skipped_version = old.skipped_update_version;
    }
}

pub(crate) fn receive(s: &mut State) {
    let Some(dir) = s.startup.data_dir.as_ref().map(PathBuf::from) else {
        return;
    };
    if s.settings.directory.as_ref() != Some(&dir) {
        let mut prefs = fs::read(dir.join("desktop-preferences.json"))
            .ok()
            .and_then(|data| DesktopPreferences::decode(&data).ok())
            .unwrap_or_default();
        if let Some(options) = s
            .startup
            .state
            .as_ref()
            .and_then(|m| m.reader_settings.desktop_options.as_ref())
        {
            restore_reader_options(&mut prefs, options);
        }
        if let Some(lang) = &prefs.language {
            s.i18n.set_locale(lang)
        }
        s.settings = Settings {
            user_agent: TextEdit::new(&prefs.user_agent),
            cloud_key: TextEdit::new("").secure(),
            directory: Some(dir.clone()),
            prefs,
            ..Default::default()
        };
        if s.engine.is_some() {
            #[cfg(windows)]
            grimoire_platform::updater::clean_installers(&dir);
            if grimoire_platform::updater::take_failure(&dir) {
                s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Failed));
            }
        }
        if !dir.join("desktop-preferences.json").exists()
            && s.engine.is_some()
            && std::env::var_os("GRIMOIRE_DATA_DIR").is_none()
        {
            s.settings.importing_updates = true;
            s.background(
                async {
                    tokio::task::spawn_blocking(grimoire_platform::source_browser::legacy_updates)
                        .await
                        .unwrap_or_default()
                },
                |s, old| {
                    s.settings.importing_updates = false;
                    if let Some(old) = old {
                        save(s, |prefs| inherit_updates(prefs, old));
                    }
                    receive(s);
                },
            );
        }
        if s.settings.prefs.custom_font.is_some() {
            load_font(s, dir.join("reader.font"), false);
        }
    }
    if s.engine.is_some() && s.settings.network_generation != Some(s.startup.generation) {
        s.settings.network_generation = Some(s.startup.generation);
        s.send(Command::SetNetworkSettings(network_options(
            &s.settings.prefs,
        )));
    }
    s.sync_tray();
    let channel = channel(s);
    if s.engine.is_some()
        && !s.settings.importing_updates
        && s.settings.checked != Some((s.startup.generation, channel))
        && s.startup.state.as_ref().is_some_and(|m| !m.offline)
    {
        check_updates(s, channel, false);
    }
    if matches!(s.route, Route::Settings(_) | Route::Reader { .. })
        && s.settings.voices_generation != Some(s.startup.generation)
    {
        s.settings.voices_generation = Some(s.startup.generation);
        s.background(
            async {
                tokio::task::spawn_blocking(super::speech::system_voices)
                    .await
                    .unwrap_or_default()
            },
            |s, voices| s.settings.voices = voices,
        );
    }
    if let Some(m) = &s.startup.state
        && s.settings.biometric_pin != Some(m.hidden_shelf_pin_configured)
    {
        s.settings.biometric_pin = Some(m.hidden_shelf_pin_configured);
        s.settings.biometric = None;
        if m.hidden_shelf_pin_configured {
            biometric(s, None);
        }
    }
    // A search can land directly on these rows without a tab click. Defer
    // the directory walk until Settings opens.
    if !matches!(s.route, Route::Settings(_))
        || s.settings.loaded_generation == Some(s.startup.generation)
    {
        return;
    }
    s.settings.loaded_generation = Some(s.startup.generation);
    if s.settings.prefs.cloud_speech {
        provider(s, "elevenLabsStatus");
    }
    privacy_query(s, "privacyStatus", serde_json::json!({}));
    github(s, "githubStatus");
    refresh_storage(s);
}

fn network_options(p: &DesktopPreferences) -> serde_json::Value {
    serde_json::json!({"userAgent":p.user_agent, "doh":p.doh, "systemProxy":p.system_proxy.unwrap_or(true),
        "timeoutSeconds":p.timeout_seconds.unwrap_or(30).clamp(5,120)})
}

fn reader_options(p: &DesktopPreferences) -> serde_json::Value {
    serde_json::json!({"readerWidth":p.reader_width, "paginated":p.paginated, "readerRtl":p.reader_rtl,
        "margins":p.margins, "hideChrome":p.hide_chrome, "customFont":p.custom_font,
        "voice":p.voice, "cloudSpeech":p.cloud_speech, "cloudVoice":p.cloud_voice, "cloudModel":p.cloud_model,
        "rate":p.rate, "pitch":p.pitch, "autoAdvance":p.auto_advance})
}

fn restore_reader_options(p: &mut DesktopPreferences, options: &serde_json::Value) {
    let mut merged = serde_json::to_value(&*p).unwrap();
    for key in reader_options(p).as_object().unwrap().keys() {
        if let Some(value) = options.get(key) {
            merged[key] = value.clone();
        }
    }
    if let Ok(prefs) = serde_json::from_value(merged) {
        *p = prefs;
    }
}

pub(super) fn save(s: &mut State, change: impl FnOnce(&mut DesktopPreferences)) {
    let languages = s.settings.prefs.content_languages.clone();
    let network = network_options(&s.settings.prefs);
    let reader = reader_options(&s.settings.prefs);
    change(&mut s.settings.prefs);
    s.sync_tray();
    if network != network_options(&s.settings.prefs) {
        s.send(Command::SetNetworkSettings(network_options(
            &s.settings.prefs,
        )));
    }
    let options = reader_options(&s.settings.prefs);
    if reader != options {
        s.send(Command::SetReaderSettings(
            serde_json::json!({"desktopOptions":options}),
        ));
    }
    if languages != s.settings.prefs.content_languages {
        super::browse::apply_languages(s);
    }
    s.book_detail.show_novel_updates = s.settings.prefs.show_novel_updates;
    let Some(dir) = &s.settings.directory else {
        return;
    };
    let tmp = dir.join("desktop-preferences.tmp");
    let dest = dir.join("desktop-preferences.json");
    s.error = s
        .settings
        .prefs
        .encode()
        .map_err(std::io::Error::other)
        .and_then(|data| fs::write(&tmp, data))
        .and_then(|_| fs::rename(tmp, dest))
        .is_err();
}

const TABS: [(Tab, &str, &Icon); 12] = [
    (Tab::Account, "cloud.title", &icons::CLOUD),
    (Tab::Appearance, "settings.appearance", &icons::PALETTE),
    (Tab::Reader, "settings.readerDefaults", &icons::BOOK_OPEN),
    (Tab::ReadAloud, "readAloud.title", &icons::AUDIO),
    (Tab::Library, "settings.libraryUpdates", &icons::UPDATES),
    (Tab::Backup, "backup.title", &icons::DOWNLOADS),
    (Tab::Privacy, "privacy.title", &icons::LOCK),
    (Tab::Github, "github.title", &icons::CODE),
    (Tab::Network, "settings.network", &icons::BROWSE),
    (Tab::Storage, "settings.dataStorage", &icons::DISK),
    (Tab::Tours, "tours.section", &icons::HELP),
    (Tab::About, "settings.about", &icons::INFO),
];

fn mono() -> TextStyle {
    TextStyle::new(12.5, 400.).mono().lh(16.)
}

pub(super) fn view(s: &State, m: &ReaderState, t: &Theme, tab: Tab) -> El {
    let c = &t.colors;
    let i = &s.i18n;
    let search = SearchInput::field(&s.settings.search, &i.t("common.search"))
        .on_edit(|s: &mut State| &mut s.settings.search)
        .build(&t.kit)
        .w(200.)
        .key("settings-search");
    let query = s.settings.search.text.trim().to_lowercase();
    let current = if tab == Tab::Account && m.cloud.is_none() {
        Tab::Appearance
    } else {
        tab
    };
    let window_width = rune::memo::window_width().unwrap_or(1280.);
    let content_width = (window_width - if s.collapsed { 60. } else { 228. } - 1.).max(240.);
    let rail_width = if content_width < 620. { 192. } else { 252. };
    let pane_pad = if content_width < 620. { 20. } else { 32. };
    let pane_outer = (content_width - rail_width - 1.).min(680.);
    let pane_content = (pane_outer - 2. * pane_pad - 24.).max(96.);
    let layer = Rc::new(RefCell::new(Vec::<El>::new()));
    let mut sections = Vec::new();
    for (id, key, glyph) in TABS {
        if id == Tab::Account && m.cloud.is_none() {
            continue;
        }
        let title = i.t(key);
        let filter = if title.to_lowercase().contains(&query) {
            String::new()
        } else {
            query.clone()
        };
        let mut section = Section {
            i,
            c,
            t,
            layer: layer.clone(),
            filter: &filter,
            max_control: pane_content,
            list: vec![],
        };
        if current == id || !query.is_empty() {
            populate(&mut section, id, s, m);
            if section.list.is_empty() && !query.is_empty() {
                continue;
            }
        }
        sections.push((id, key, glyph, title, section.list));
    }
    let selected = if sections.iter().any(|item| item.0 == current) {
        Some(current)
    } else {
        sections.first().map(|item| item.0)
    };
    let mut rail = col()
        .key("settings-rail")
        .role("navigation")
        .label(i.t("settings.sections"))
        .w_full()
        .h_full()
        .gap(2.)
        .scroll(ScrollSpec::default());
    let mut pane = col()
        .key(selected.map_or_else(
            || "settings-empty".into(),
            |id| format!("settings-pane-{id:?}"),
        ))
        .grow(1.)
        .min_w(0.)
        .h_full()
        .scroll(ScrollSpec::default())
        .px(pane_pad)
        .pt(24.)
        .pb(40.);
    if selected.is_none() {
        pane = pane.child(
            EmptyState::new(&icons::SEARCH_X, c, i.t("browse.noResults"))
                .detail(i.t("common.search"))
                .actions(
                    ActionButton::Secondary
                        .sm()
                        .build(c, i.t("common.clearSearch"), |s: &mut State| {
                            s.settings.search = TextEdit::new("");
                        })
                        .key("settings-clear-search"),
                )
                .build(c),
        )
    }
    for (id, key, glyph, title, items) in sections {
        let active = Some(id) == selected;
        let fg = if active { c.accent } else { c.text_secondary };
        let face = row()
            .w_full()
            .h(32.)
            .px(10.)
            .gap(10.)
            .center_y()
            .radius(6.)
            .fill(if active {
                c.accent_soft
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(c.row_hover)
            .focus_ring(2., 1., c.focus_ring)
            .child(icon(glyph, 17.).color(fg).a11y_hidden())
            .child(
                text(title.clone())
                    .font(BODY)
                    .grow(1.)
                    .min_w(0.)
                    .truncate()
                    .color(if active {
                        c.text_primary
                    } else {
                        c.text_secondary
                    }),
            );
        rail = rail.child(
            HeadlessButton::new(face)
                .label(title.clone())
                .pressed(active)
                .on_press(move |s: &mut State, tx: &mut Tx| {
                    tx.instant();
                    s.route = Route::Settings(id);
                    s.settings.languages_open = false;
                    match id {
                        Tab::Storage => refresh_storage(s),
                        Tab::Github => github(s, "githubStatus"),
                        _ => {}
                    }
                })
                .build()
                .key(format!("settings-tab-{id:?}")),
        );
        if active {
            pane = pane.child(
                col()
                    .key(key)
                    .w_full()
                    .child(
                        text(title)
                            .role("heading")
                            .font(DISPLAY)
                            .color(c.text_primary)
                            .wrap(),
                    )
                    .child(el().h(10.))
                    .children(items),
            );
        }
    }
    let header = PageHeader::new(i.t("settings.title"))
        .search(search)
        .build(c);
    let root = SettingsLayout::new()
        .header(header)
        .rail(el().w_full().h_full().child(rail))
        .pane(pane)
        .rail_width(rail_width)
        .pane_width(680.)
        .build(c)
        .key("settings");
    let overlays = std::mem::take(&mut *layer.borrow_mut());
    if overlays.is_empty() {
        root
    } else {
        root.children(overlays)
    }
}

struct Section<'a> {
    i: &'a I18n,
    c: &'a Colors,
    t: &'a Theme,
    layer: Rc<RefCell<Vec<El>>>,
    filter: &'a str,
    max_control: f32,
    list: Vec<El>,
}

impl Section<'_> {
    fn add(&mut self, key: &str, terms: &str, el: El) {
        if self.filter.is_empty() || terms.to_lowercase().contains(self.filter) {
            self.list.push(el.key(format!("settings-{key}")));
        }
    }
    fn frame(
        &mut self,
        key: &str,
        terms: &str,
        title: String,
        subtitle: Option<String>,
        hint: Option<String>,
        control: Option<El>,
    ) {
        let mut row = SettingRow::new(title);
        if let Some(subtitle) = subtitle.filter(|s| !s.trim().is_empty()) {
            row = row.subtitle(subtitle);
        }
        if let Some(hint) = hint.filter(|h| !h.trim().is_empty()) {
            row = row.hint(hint);
        }
        if let Some(control) = control {
            row = row.control(control.max_w(self.max_control));
        }
        self.add(key, terms, row.build(self.c));
    }
    fn item(&mut self, key: &str, title: String, detail: String, action: El) {
        let terms = format!(
            "{title} {detail} {}",
            action.label_ref().unwrap_or_default()
        );
        let subtitle = (!detail.is_empty()).then_some(detail);
        self.frame(key, &terms, title, subtitle, None, Some(action));
    }
    fn item_hint(&mut self, key: &str, title: String, hint: String, action: El) {
        let terms = format!(
            "{title} {hint} {}",
            action.label_ref().unwrap_or_default()
        );
        self.frame(key, &terms, title, None, Some(hint), Some(action));
    }
    fn switch_control(
        &self,
        title: &str,
        on: bool,
        disabled: bool,
        toggle: impl Fn(&mut State) + 'static,
    ) -> El {
        Switch::new(on)
            .disabled(disabled)
            .build(self.c, title.to_owned(), toggle)
    }
    fn switch(&mut self, key: &str, detail: &str, on: bool, f: impl Fn(&mut State) + 'static) {
        let title = self.i.t(key);
        let subtitle = if detail.is_empty() {
            String::new()
        } else {
            self.i.t(detail)
        };
        let terms = format!("{title} {subtitle}");
        let control = self.switch_control(&title, on, false, f);
        self.frame(
            key,
            &terms,
            title,
            (!subtitle.is_empty()).then_some(subtitle),
            None,
            Some(control),
        );
    }
    fn switch_hint(&mut self, key: &str, hint_key: &str, on: bool, f: impl Fn(&mut State) + 'static) {
        let title = self.i.t(key);
        let hint = self.i.t(hint_key);
        let terms = format!("{title} {hint}");
        let control = self.switch_control(&title, on, false, f);
        self.frame(key, &terms, title, None, Some(hint), Some(control));
    }
    fn switch_hint_disabled(
        &mut self,
        key: &str,
        hint: Option<&str>,
        on: bool,
        disabled: bool,
        f: impl Fn(&mut State) + 'static,
    ) {
        let title = self.i.t(key);
        let hint = hint.map(|h| self.i.t(h));
        let terms = format!("{title} {}", hint.clone().unwrap_or_default());
        let control = self.switch_control(&title, on, disabled, f);
        self.frame(key, &terms, title, None, hint, Some(control));
    }
    fn group(&mut self, key: &str, extra: &str, body: El) {
        let title = self.i.t(key);
        let group = SettingGroup::new().title(title.clone()).child(body).build(self.c);
        self.add(key, &format!("{title} {extra}"), group);
    }
    fn step(
        &mut self,
        key: &str,
        label: String,
        value: i64,
        range: std::ops::RangeInclusive<i64>,
        step: i64,
        set: impl Fn(&mut State, i64) + Copy + 'static,
    ) {
        let title = self.i.t(key);
        let dec = (value - step).clamp(*range.start(), *range.end());
        let inc = (value + step).clamp(*range.start(), *range.end());
        let dec_label = self
            .i
            .t_args("settings.decreaseNamed", &[("name", &title)]);
        let inc_label = self
            .i
            .t_args("settings.increaseNamed", &[("name", &title)]);
        let control = row()
            .gap(4.)
            .center_y()
            .child(
                IconButton::new(&icons::MINUS, dec_label)
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .disabled(value <= *range.start())
                    .key(format!("{key}-dec"))
                    .build(self.c, move |s: &mut State| set(s, dec)),
            )
            .child(
                el().min_w(56.).center().child(
                    text(label)
                        .font(TextStyle {
                            weight: 500.,
                            ..BODY
                        })
                        .color(self.c.text_primary),
                ),
            )
            .child(
                IconButton::new(&icons::PLUS, inc_label)
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .disabled(value >= *range.end())
                    .key(format!("{key}-inc"))
                    .build(self.c, move |s: &mut State| set(s, inc)),
            );
        self.item(key, title, String::new(), control);
    }
    fn step_plain(
        &mut self,
        key: &str,
        value: i64,
        range: std::ops::RangeInclusive<i64>,
        step: i64,
        set: impl Fn(&mut State, i64) + Copy + 'static,
    ) {
        let title = self.i.t(key);
        let dec = self
            .i
            .t_args("settings.decreaseNamed", &[("name", &title)]);
        let inc = self
            .i
            .t_args("settings.increaseNamed", &[("name", &title)]);
        let control = Stepper::new(
            format!("{key}-stepper"),
            title.clone(),
            value,
            *range.start(),
            *range.end(),
            step,
        )
        .labels(dec, inc)
        .build(self.c, set);
        self.item(key, title, String::new(), control);
    }
    fn choices<T: Copy + PartialEq + 'static>(
        &mut self,
        key: &str,
        values: &[(T, &str)],
        selected: T,
        set: impl Fn(&mut State, T) + Copy + 'static,
    ) {
        let title = self.i.t(key);
        let labels: Vec<String> = values.iter().map(|(_, label)| self.i.t(label)).collect();
        let terms = format!("{title} {}", labels.join(" "));
        let index = values.iter().position(|(v, _)| *v == selected).unwrap_or(0);
        let control = if values.len() <= 4 {
            let vals: Vec<T> = values.iter().map(|(v, _)| *v).collect();
            SegmentedTabs::new(&labels, Some(index))
                .key(format!("{key}-tabs"))
                .build(self.c, move |s: &mut State, index| {
                    if let Some(value) = vals.get(index) {
                        set(s, *value);
                    }
                })
        } else {
            let mut select = OptionSelect::new(format!("{key}-select"), title.clone());
            for (index, label) in labels.iter().enumerate() {
                select = select.option(index.to_string(), label.clone());
            }
            let vals: Vec<T> = values.iter().map(|(v, _)| *v).collect();
            select
                .current(Some(&index.to_string()))
                .build()
                .on_choose(move |s: &mut State, id: &str, _: &mut Tx| {
                    if let Ok(index) = id.parse::<usize>()
                        && let Some(value) = vals.get(index)
                    {
                        set(s, *value);
                    }
                })
                .build(&self.t.kit, &mut self.layer.borrow_mut())
        };
        let row = SettingRow::new(title)
            .control(control.max_w(self.max_control))
            .build(self.c);
        self.add(key, &terms, row);
    }
}

pub(super) fn link(c: &Colors, label: String, url: &'static str, primary: bool) -> El {
    (if primary {
        ActionButton::Primary
    } else {
        ActionButton::Secondary
    })
    .build(c, label, move |s: &mut State, tx: &mut Tx| {
        s.error = tx.open_url(url).is_err();
    })
}

fn bytes(n: i64) -> String {
    let mut size = n.max(0) as f64;
    for unit in ["B", "KB", "MB", "GB", "TB"] {
        if size < 1024. || unit == "TB" {
            return if size.fract() < 0.05 || size >= 10. {
                format!("{size:.0} {unit}")
            } else {
                format!("{size:.1} {unit}")
            };
        }
        size /= 1024.;
    }
    unreachable!()
}

// Convert the sidecar's Unix milliseconds with the civil-date algorithm used for its log.
/// When something happened or will, on this computer's clock: Settings shows times as the reader's own clock does.
fn timestamp(ms: i64) -> String {
    clock_time(rune::LocalTime::at(ms))
}

fn clock_time(t: rune::LocalTime) -> String {
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}",
        t.year, t.month, t.day, t.hour, t.minute
    )
}

fn pause(a: &CloudAccountState, offline: bool) -> Option<CloudPause> {
    if a.email.is_some()
        && !a.loading
        && !a.signing_in
        && !offline
        && a.account_mismatch.is_none()
        && a.sync_status == SyncStatus::Failed
        && a.sync_error.as_deref() == Some("QUOTA_EXCEEDED")
    {
        a.sync_pause
    } else {
        None
    }
}

fn auto_visible(locker: &BookLockerState) -> bool {
    locker.source_book_files == Some(true) || locker.auto_upload_source_books == Some(true)
}

fn status(i: &I18n, a: &CloudAccountState, offline: bool) -> String {
    let mut result = i.t(if a.loading {
        "common.loading"
    } else if a.signing_in {
        "cloud.waiting"
    } else if a.email.is_none() {
        "cloud.hint"
    } else if a.account_mismatch.is_some() {
        "cloud.mismatch"
    } else if offline {
        "nav.offline"
    } else if a.sync_status == SyncStatus::Waiting {
        "cloud.waitingSync"
    } else if a.sync_status == SyncStatus::Syncing {
        "cloud.syncing"
    } else if a.sync_status == SyncStatus::Synced && a.sync_held_until.is_some() {
        "cloud.heldStatus"
    } else if a.sync_status != SyncStatus::Off && a.last_synced_at.is_some() {
        "cloud.synced"
    } else if a.sync_status == SyncStatus::Synced {
        "cloud.waitingSync"
    } else {
        "cloud.notSyncing"
    });
    if let Some(ms) = a.last_synced_at {
        result = result.replace("{time}", &timestamp(ms))
    }
    if a.live_updates_off == Some(true)
        && !offline
        && !a.loading
        && !a.signing_in
        && a.account_mismatch.is_none()
        && matches!(a.sync_status, SyncStatus::Synced | SyncStatus::Syncing)
    {
        result.push_str(&format!("\n{}", i.t("cloud.liveOff")));
    }
    result
}

pub(super) fn account_error_key(err: &str) -> &'static str {
    match err {
        "expired" => "cloud.expired",
        "disconnected" => "cloud.refused",
        "offline" => "nav.offline",
        "browser" => "cloud.browser",
        "temporary" => "cloud.temporary",
        "storage" => "cloud.storage",
        "restore" => "cloud.restore",
        "clear" => "cloud.clear",
        "timeout" | "invalid_grant" => "cloud.restart",
        "access_denied" => "cloud.denied",
        "rate_limited" => "cloud.limited",
        "unavailable" => "cloud.unavailable",
        _ => "cloud.failed",
    }
}

fn push_alert(
    section: &mut Section,
    key: &str,
    title: String,
    detail: String,
    notice: bool,
) {
    let tone = if notice {
        BannerTone::Info
    } else {
        BannerTone::Danger
    };
    let terms = format!("{title} {detail}");
    let mut banner = StatusBanner::new(tone)
        .card()
        .title(title)
        .role(if notice { "status" } else { "alert" });
    if !detail.trim().is_empty() {
        banner = banner.message(detail);
    }
    let built = banner.build(section.c, &section.t.kit);
    section.add(key, &terms, built);
}

fn alerts(section: &mut Section, a: &CloudAccountState, offline: bool, full: bool) {
    let i = section.i;
    let show = |section: &mut Section, key: &str, detail: String, notice: bool| {
        push_alert(section, key, i.t(key), detail, notice);
    };
    if let Some(err) = a.error.as_deref() {
        let key = account_error_key(err);
        show(section, key, String::new(), err == "disconnected");
        if err == "disconnected" {
            return;
        }
    }
    if a.loading || a.signing_in {
        return;
    }
    if a.sync_error.as_deref() == Some("ACCOUNT_DELETING") {
        show(section, "cloud.deleting", String::new(), false);
        return;
    }
    if a.email.is_none() {
        return;
    }
    if let Some(p) = pause(a, offline) {
        let (key, body) = match p {
            CloudPause::PlanEnded => ("cloud.pausedTitle", "cloud.pausedBody"),
            CloudPause::Device => ("cloud.deviceOffTitle", "cloud.deviceOffBody"),
            CloudPause::Unknown => ("cloud.pausedTitle", ""),
        };
        let title = i.t(key);
        let detail = if body.is_empty() {
            String::new()
        } else {
            i.t(body)
        };
        push_alert(section, key, title, detail, false);
        return;
    }
    let mut storage_full = full;
    if !offline && a.account_mismatch.is_none() {
        let failed = a.sync_status == SyncStatus::Failed;
        let code = if failed {
            a.sync_error.as_deref()
        } else {
            None
        };
        match code {
            Some("QUOTA_EXCEEDED") => match a.sync_quota_code.as_deref() {
                Some("device_limit" | "devices") => {
                    let key = "cloud.deviceLimit";
                    push_alert(section, key, i.t(key), i.t("cloud.deviceLimitBody"), false)
                }
                Some("book_storage") => storage_full = true,
                _ => show(section, "cloud.quota", String::new(), false),
            },
            Some("SIGNED_OUT") => show(section, "cloud.refused", String::new(), false),
            Some("ACCOUNT_UNAVAILABLE") => show(section, "cloud.accountUnavailable", String::new(), false),
            Some("ACCOUNT_NOT_PROVISIONED") => show(section, "cloud.provisioning", String::new(), false),
            _ => {
                if let Some(ms) = a.sync_held_until {
                    let (title_key, detail_key) = if a.sync_held_all == Some(true) {
                        ("cloud.heldAllTitle", "cloud.heldAllBody")
                    } else {
                        ("cloud.heldTitle", "cloud.heldBody")
                    };
                    show(
                        section,
                        title_key,
                        i.t_args(detail_key, &[("time", &timestamp(ms))]),
                        true,
                    );
                } else if failed {
                    show(section, "cloud.syncFailed", String::new(), false)
                }
            }
        }
        if !failed && let Some(n) = a.rejected.filter(|n| *n > 0) {
            let title = i.t_args("cloud.rejected", &[("count", &n.to_string())]);
            push_alert(section, "cloud.rejected", title, String::new(), false);
        }
    }
    if storage_full {
        let key = "bookLocker.full";
        push_alert(section, key, i.t(key), i.t("bookLocker.fullHint"), false)
    }
}

pub(super) fn sign_in(i: &I18n, c: &Colors, a: &CloudAccountState, offline: bool) -> El {
    let cancel = a.signing_in;
    ActionButton::Primary
        .build(
            c,
            i.t(if cancel {
                "common.cancel"
            } else {
                "cloud.signIn"
            }),
            move |s: &mut State| {
                s.send(if cancel {
                    Command::CancelCloudSignIn
                } else {
                    Command::StartCloudSignIn
                });
            },
        )
        .key("cloud-sign-in")
        .disabled(!cancel && (offline || a.loading))
}

fn account(section: &mut Section, m: &ReaderState, a: &CloudAccountState) {
    let i = section.i;
    let c = section.c;
    let full = a.book_locker.as_ref().is_some_and(|l| {
        l.enabled == Some(true)
            && l.limit_bytes != Some(0)
            && (l
                .files
                .values()
                .any(|f| f.problem == Some(grimoire_core::BookFileProblem::StorageFull))
                || l.book_bytes
                    .zip(l.limit_bytes)
                    .is_some_and(|(used, limit)| used >= limit))
    });
    alerts(section, a, m.offline, full);
    let extensions = a.extension_sync_available == Some(true);
    if let Some(email) = &a.email {
        let primary = full
            || (!m.offline
                && a.account_mismatch.is_none()
                && a.sync_status == SyncStatus::Failed
                && a.sync_error.as_deref() == Some("QUOTA_EXCEEDED"));
        let name = a.name.as_ref().filter(|v| !v.is_empty());
        let manage = i.t("cloud.manage");
        let out = i.t("cloud.signOut");
        let terms = format!("{email} {} {manage} {out}", name.unwrap_or(email));
        let mut account_row = SettingRow::new(name.unwrap_or(email).clone());
        if name.is_some() {
            account_row = account_row.subtitle(email.clone());
        }
        account_row = account_row.control(
            row()
                .shrink()
                .gap(8.)
                .center_y()
                .child(
                    link(c, manage, "https://cloud.grimoireapp.org", primary)
                        .key("manage-account"),
                )
                .child(
                    ActionButton::Secondary
                        .build(c, out, |s: &mut State| s.send(Command::SignOutCloud))
                        .key("sign-out"),
                ),
        );
        section.add("account", &terms, account_row.build(c));
        let sync = i.t(if a.account_mismatch.is_some() {
            "cloud.chooseSync"
        } else {
            "cloud.syncNow"
        });
        let sync_action = (if primary {
            ActionButton::Secondary
        } else {
            ActionButton::Primary
        })
        .build(c, sync, |s: &mut State| {
            s.modals.dismissed = None;
            s.send(Command::SyncCloudNow)
        })
        .key("sync-now")
        .disabled(m.offline || matches!(a.sync_status, SyncStatus::Syncing | SyncStatus::Off));
        section.item(
            "cloud.sync",
            i.t("cloud.sync"),
            status(i, a, m.offline),
            sync_action,
        );
        if let Some(l) = &a.book_locker {
            if l.enabled == Some(true)
                && let Some((used, limit)) =
                    l.book_bytes.zip(l.limit_bytes).filter(|(_, max)| *max > 0)
            {
                let usage = i.t_args(
                    if l.trial == Some(true) {
                        "bookLocker.usageTrial"
                    } else {
                        "bookLocker.usage"
                    },
                    &[("used", &bytes(used)), ("limit", &bytes(limit))],
                );
                let title = i.t("bookLocker.title");
                let manage = i.t("bookLocker.manageFiles");
                let terms = format!("{title} {manage} {usage}");
                let fraction = (used as f32 / limit as f32).clamp(0., 1.);
                let control = row()
                    .gap(10.)
                    .center_y()
                    .child(
                        el().w(160.).child(
                            ProgressBar::determinate(fraction)
                                .label(title.clone())
                                .build(c),
                        ),
                    )
                    .child(
                        ActionButton::Ghost
                            .sm()
                            .build(c, manage.clone(), |s: &mut State, tx: &mut Tx| {
                                s.error = tx.open_url("https://cloud.grimoireapp.org/account").is_err()
                            })
                            .key("book-locker-manage"),
                    );
                section.frame(
                    "locker",
                    &terms,
                    title,
                    Some(usage),
                    None,
                    Some(control),
                );
            }
            if auto_visible(l) {
                let on = l.auto_upload_source_books == Some(true);
                section.switch(
                    "bookLocker.automatic",
                    if on {
                        "bookLocker.newOnly"
                    } else {
                        "bookLocker.choose"
                    },
                    on,
                    move |s| s.send(Command::SetAutoUploadSourceBooks { enabled: !on }),
                );
            }
            if l.enabled != Some(false) {
                let on = l.auto_download_book_locker != Some(false);
                let status = if on && l.auto_download_low_space == Some(true) {
                    "bookLocker.lowSpace"
                } else {
                    ""
                };
                section.switch("bookLocker.autoDownload", status, on, move |s| {
                    s.send(Command::SetAutoDownloadBookLocker { enabled: !on })
                });
            }
        }
        if extensions {
            let on = a.sync_extensions_enabled.unwrap_or(false);
            section.switch_hint_disabled(
                "extSync.title",
                Some("extSync.privacy"),
                on,
                a.extension_sync_upgrade_prompt == Some(true),
                move |s: &mut State| s.send(Command::SetSyncExtensionsEnabled { enabled: !on }),
            );
        }
    } else {
        let detail = if a.error.as_deref() == Some("disconnected") {
            String::new()
        } else {
            status(i, a, m.offline)
        };
        section.item(
            "sign-in",
            i.t("cloud.signIn"),
            detail,
            sign_in(i, c, a, m.offline),
        );
    }
    let mut list = col().w_full().gap(10.);
    let mut terms = String::new();
    for (key, glyph) in [
        ("cloud.syncLibrary", &icons::LIBRARY),
        ("cloud.syncPin", &icons::LOCK),
        ("cloud.syncReading", &icons::BOOK_OPEN),
        ("cloud.syncHistory", &icons::HISTORY),
        ("cloud.syncExtensions", &icons::EXTENSIONS),
        ("cloud.syncLocker", &icons::CLOUD),
    ] {
        if key == "cloud.syncExtensions" && !extensions {
            continue;
        }
        let label = i.t(key);
        terms.push_str(&format!(" {label}"));
        list = list.child(
            row()
                .key(key)
                .w_full()
                .gap(10.)
                .center_y()
                .child(icon(glyph, 16.).color(c.text_muted).a11y_hidden())
                .child(
                    text(label)
                        .font(BODY)
                        .color(c.text_secondary)
                        .grow(1.)
                        .min_w(0.)
                        .wrap(),
                ),
        );
    }
    section.group("cloud.whatSyncs", &terms, list);
}

pub(super) const LANGUAGES: [(&str, &str); 19] = [
    ("en", "English"),
    ("ar", "العربية"),
    ("de", "Deutsch"),
    ("es", "Español"),
    ("fr", "Français"),
    ("hi", "हिन्दी"),
    ("id", "Bahasa Indonesia"),
    ("it", "Italiano"),
    ("ja", "日本語"),
    ("ko", "한국어"),
    ("pl", "Polski"),
    ("pt", "Português"),
    ("ru", "Русский"),
    ("th", "ไทย"),
    ("tr", "Türkçe"),
    ("uk", "Українська"),
    ("vi", "Tiếng Việt"),
    ("zh-CN", "简体中文"),
    ("zh-TW", "繁體中文"),
];

pub(super) fn languages(s: &State, c: &Colors, content: bool) -> El {
    let i = &s.i18n;
    let mut body = col().gap(8.).w_full();
    if !content {
        let label = LANGUAGES
            .iter()
            .find(|(tag, _)| *tag == i.locale())
            .unwrap()
            .1;
        body = body.child(
            row()
                .center_y()
                .w_full()
                .gap(6.)
                .child(
                    text(i.t("settings.appLanguage"))
                        .font(BODY)
                        .color(c.text_primary)
                        .grow(1.)
                        .wrap(),
                )
                .child(
                    ActionButton::Secondary
                        .trailing_icon(&icons::CHEVRON_DOWN)
                        .build(c, label.to_owned(), |s: &mut State| {
                            s.settings.languages_open = !s.settings.languages_open
                        })
                        .key("languages"),
                ),
        );
        if !s.settings.languages_open {
            return body;
        }
    }
    let mut list = row().w_full().flex_wrap().gap(6.);
    if content {
        list = list.child(
            FilterChip::new(i.t("onboarding.allLanguages"))
                .active(s.settings.prefs.content_languages.is_empty())
                .key("all")
                .build(c, |s: &mut State| {
                    save(s, |p| p.content_languages.clear())
                }),
        );
    } else {
        let lang = crate::system_language();
        let label = LANGUAGES
            .iter()
            .find(|(code, _)| *code == lang.locale())
            .map_or("English", |(_, name)| *name);
        list = list.child(
            FilterChip::new(i.t_args("language.systemDefaultNamed", &[("name", label)]))
                .active(s.settings.prefs.language.is_none())
                .key("language-system")
                .build(c, |s: &mut State| {
                    s.i18n = crate::system_language();
                    s.settings.languages_open = false;
                    save(s, |p| p.language = None);
                }),
        );
    }
    for (code, name) in LANGUAGES {
        let on = if content {
            s.settings
                .prefs
                .content_languages
                .iter()
                .any(|v| v.trim().eq_ignore_ascii_case(code))
        } else {
            s.settings.prefs.language.as_deref() == Some(code)
        };
        list = list.child(
            FilterChip::new(name.to_owned())
                .active(on)
                .key(code)
                .build(c, move |s: &mut State| {
                    if content {
                        save(s, |p| {
                            if on {
                                p.content_languages
                                    .retain(|v| !v.trim().eq_ignore_ascii_case(code))
                            } else {
                                p.content_languages.push(code.into())
                            }
                        });
                    } else {
                        s.i18n.set_locale(code);
                        s.settings.languages_open = false;
                        save(s, |p| p.language = Some(code.into()));
                    }
                }),
        );
    }
    body.child(list)
}

const PALETTES: [(ColorTheme, &str, [u32; 3], [u32; 3]); 7] = [
    (
        ColorTheme::Default,
        "palette.default",
        [0x6650a4, 0x625b71, 0x7d5260],
        [0xd0bcff, 0xccc2dc, 0xefb8c8],
    ),
    (
        ColorTheme::Grimoire,
        "palette.grimoire",
        [0x006c44, 0x3c6a52, 0x8af8b8],
        [0x7cffb2, 0x0b1610, 0xa8f0c6],
    ),
    (
        ColorTheme::Ocean,
        "palette.ocean",
        [0x00658e, 0x4f616e, 0xc4e7ff],
        [0x82cfff, 0x004c6c, 0xcbc1ea],
    ),
    (
        ColorTheme::Sunset,
        "palette.sunset",
        [0xb1400d, 0x77574a, 0xffdbcd],
        [0xffb59a, 0x872800, 0xd9c68b],
    ),
    (
        ColorTheme::Forest,
        "palette.forest",
        [0x276a2a, 0x53634f, 0xaaf2a1],
        [0x8fd587, 0x075213, 0xa1ced3],
    ),
    (
        ColorTheme::Rose,
        "palette.rose",
        [0xb3265d, 0x74565f, 0xffd9e2],
        [0xffb1c5, 0x8c0846, 0xefbd94],
    ),
    (
        ColorTheme::Midnight,
        "palette.midnight",
        [0x3c4aba, 0x5c5d72, 0xdee0ff],
        [0xbbc3ff, 0x2333a1, 0xebb8cd],
    ),
];

fn app_language_select(s: &State, t: &Theme, layer: &Rc<RefCell<Vec<El>>>) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let system_locale = crate::system_language();
    let system_name = LANGUAGES
        .iter()
        .find(|(code, _)| *code == system_locale.locale())
        .map_or("English", |(_, name)| *name);
    let selected = s.settings.prefs.language.as_deref().unwrap_or("system");
    let mut select = OptionSelect::new("app-language", i.t("settings.appLanguage"))
        .option(
            "system",
            i.t_args("language.systemDefaultNamed", &[("name", system_name)]),
        );
    for (code, name) in LANGUAGES {
        select = select.option(code, name);
    }
    let _ = c;
    let select = select
        .current(Some(selected))
        .build()
        .open(s.settings.languages_open)
        .on_toggle(|s: &mut State| s.settings.languages_open = !s.settings.languages_open)
        .on_close(|s: &mut State| s.settings.languages_open = false)
        .on_choose(move |s: &mut State, value: &str, _: &mut Tx| {
            s.settings.languages_open = false;
            if value == "system" {
                s.i18n = crate::system_language();
                save(s, |p| p.language = None);
            } else {
                s.i18n.set_locale(value);
                save(s, |p| p.language = Some(value.to_owned()));
            }
        });
    select.build(&t.kit, &mut layer.borrow_mut())
}

fn appearance(section: &mut Section, s: &State, m: &ReaderState, onboarding: bool) {
    let i = section.i;
    let c = section.c;
    section.choices(
        "onboarding.theme",
        &[
            (ThemeMode::System, "theme.system"),
            (ThemeMode::Light, "theme.light"),
            (ThemeMode::Dark, "theme.dark"),
        ],
        m.appearance.theme_mode,
        |s, theme_mode| s.send(Command::SetThemeMode { theme_mode }),
    );
    section.switch("settings.pureBlack", "", s.settings.prefs.pure_black, |s| {
        save(s, |p| p.pure_black = !p.pure_black)
    });
    let mut grid = row().w_full().flex_wrap().gap(6.);
    let mut terms = String::new();
    for (color_theme, key, light, dark) in PALETTES {
        let selected = m.appearance.color_theme == color_theme;
        let label = i.t(key);
        terms.push_str(&format!(" {label}"));
        let swatches = if c.bg_canvas.luminance() < 0.5 {
            dark
        } else {
            light
        };
        let face = col()
            .min_w(96.)
            .px(12.)
            .py(12.)
            .items_center()
            .gap(8.)
            .radius(9.)
            .fill(if selected {
                c.accent_soft
            } else {
                c.bg_surface
            })
            .hover_fill(c.bg_surface_hover)
            .focus_ring(2., 2., c.focus_ring)
            .child(row().gap(2.).children(
                swatches.map(|rgb| el().size(18., 18.).radius(9.).fill(Color::srgb(rgb))),
            ))
            .child(
                text(label.clone())
                    .font(META)
                    .color(if selected { c.accent } else { c.text_primary })
                    .wrap(),
            );
        let card = HeadlessButton::new(face)
            .label(label)
            .pressed(selected)
            .on_press(move |s: &mut State| s.send(Command::SetColorTheme { color_theme }))
            .build()
            .key(key);
        grid = grid.child(card);
    }
    section.group("settings.colorPalette", &terms, grid);
    if !onboarding {
        let control = app_language_select(s, section.t, &section.layer);
        let names = LANGUAGES.map(|(_, n)| n).join(" ");
        let terms = format!("{} {names}", i.t("settings.appLanguage"));
        section.frame(
            "language",
            &terms,
            i.t("settings.appLanguage"),
            None,
            None,
            Some(control),
        );
        section.switch_hint(
            "settings.showNovelUpdates",
            "settings.showNovelUpdatesHint",
            s.settings.prefs.show_novel_updates,
            |s| save(s, |p| p.show_novel_updates = !p.show_novel_updates),
        );
    }
}

pub(super) fn welcome_appearance(s: &State, m: &ReaderState, t: &Theme) -> El {
    let layer = Rc::new(RefCell::new(Vec::<El>::new()));
    let mut section = Section {
        i: &s.i18n,
        c: &t.colors,
        t,
        layer: layer.clone(),
        filter: "",
        max_control: 420.,
        list: vec![],
    };
    appearance(&mut section, s, m, true);
    let overlays = std::mem::take(&mut *layer.borrow_mut());
    col().w_full().children(section.list).children(overlays)
}

/// The engine merges these keys with its latest state, including explicit nulls.
pub(super) fn changes<T: serde::Serialize>(old: &T, next: &T) -> serde_json::Value {
    let before = serde_json::json!(old);
    let mut after = serde_json::json!(next);
    after
        .as_object_mut()
        .expect("settings object")
        .retain(|key, value| key != "nextAt" && before.get(key) != Some(value));
    after
}

fn reader(section: &mut Section, m: &ReaderState, p: &DesktopPreferences) {
    let d = &m.reader_settings;
    // Resolve the rest of the preferences at the time of the event.
    fn update(s: &mut State, patch: impl FnOnce(&mut grimoire_core::DesktopReaderSettings)) {
        if let Some(m) = &s.startup.state {
            let mut settings = m.reader_settings.clone();
            patch(&mut settings);
            s.send(Command::SetReaderSettings(changes(
                &m.reader_settings,
                &settings,
            )));
        }
    }
    let i = section.i;
    let c = section.c;
    let swatches = row()
        .flex_wrap()
        .gap(6.)
        .w(section.max_control.min(380.))
        .children(
            [
                (
                    None,
                    "settings.auto",
                    c.bg_canvas,
                    c.text_primary,
                ),
                (
                    Some(ReaderColorTheme::Light),
                    "settings.readerLight",
                    Color::srgb(0xffffff),
                    Color::srgb(0x1a1a1f),
                ),
                (
                    Some(ReaderColorTheme::Sepia),
                    "settings.readerSepia",
                    Color::srgb(0xfbf0d9),
                    Color::srgb(0x4a3728),
                ),
                (
                    Some(ReaderColorTheme::Dark),
                    "settings.readerDark",
                    Color::srgb(0x16161d),
                    Color::srgb(0xd8dae6),
                ),
                (
                    Some(ReaderColorTheme::Black),
                    "settings.readerBlack",
                    Color::srgb(0x000000),
                    Color::srgb(0xcccccc),
                ),
            ]
            .map(|(value, key, bg, fg)| {
                ThemeSwatch::new(i.t(key), bg, fg)
                    .selected(d.color_theme == value)
                    .key(format!("reader-theme-{key}"))
                    .build(c, move |s: &mut State| update(s, |d| d.color_theme = value))
            }),
        );
    section.item_hint(
        "settings.readerTheme",
        i.t("settings.readerTheme"),
        i.t("settings.readerThemeHint"),
        swatches,
    );
    let typefaces = [
        (ReaderFont::Default, "settings.fontSans"),
        (ReaderFont::Serif, "settings.fontSerif"),
        (ReaderFont::Monospace, "settings.fontMono"),
    ];
    let labels: Vec<String> = typefaces.iter().map(|(_, key)| i.t(key)).collect();
    let selected = typefaces
        .iter()
        .position(|(font, _)| *font == d.font)
        .unwrap_or(0);
    let font_values: Vec<ReaderFont> = typefaces.iter().map(|(font, _)| *font).collect();
    let typeface_control = row()
        .gap(8.)
        .flex_wrap()
        .items_center()
        .child(
            SegmentedTabs::new(&labels, Some(selected))
                .key("settings.typeface-tabs")
                .build(c, move |s: &mut State, index| {
                    if let Some(font) = font_values.get(index) {
                        save(s, |p| p.custom_font = None);
                        update(s, |d| d.font = *font);
                    }
                }),
        )
        .child(
            ActionButton::Secondary
                .sm()
                .build(
                    c,
                    p.custom_font
                        .clone()
                        .unwrap_or_else(|| i.t("detail.chooseFile")),
                    |s: &mut State| {
                        if let Some(path) = grimoire_platform::desktop::pick_font() {
                            load_font(s, path, true);
                        }
                    },
                )
                .key("import-font"),
        );
    let terms = format!(
        "{} {} {} {}",
        i.t("settings.typeface"),
        labels.join(" "),
        i.t("detail.chooseFile"),
        p.custom_font.clone().unwrap_or_default()
    );
    section.frame(
        "settings.typeface",
        &terms,
        i.t("settings.typeface"),
        None,
        None,
        Some(typeface_control),
    );
    let widths = [
        ("narrow", "settings.widthNarrow"),
        ("standard", "settings.widthStandard"),
        ("wide", "settings.widthWide"),
        ("full", "settings.widthFull"),
    ];
    let selected = widths
        .iter()
        .find(|v| Some(v.0) == p.reader_width.as_deref())
        .map_or("standard", |v| v.0);
    section.choices("settings.readingWidth", &widths, selected, |s, v| {
        save(s, |p| p.reader_width = Some(v.into()))
    });
    section.choices(
        "settings.alignment",
        &[
            (ReaderTextAlign::Auto, "settings.auto"),
            (ReaderTextAlign::Left, "settings.alignLeft"),
            (ReaderTextAlign::Center, "settings.alignCenter"),
            (ReaderTextAlign::Right, "settings.alignRight"),
            (ReaderTextAlign::Justify, "settings.alignJustify"),
        ],
        d.text_align,
        |s, v| update(s, |d| d.text_align = v),
    );
    section.step(
        "settings.fontSize",
        format!("{} px", d.font_size),
        d.font_size,
        12..=32,
        1,
        |s, v| update(s, |d| d.font_size = v),
    );
    section.step(
        "settings.lineHeight",
        format!("{:.1}", d.line_height_times10 as f32 / 10.),
        d.line_height_times10,
        10..=30,
        1,
        |s, v| update(s, |d| d.line_height_times10 = v),
    );
    section.step(
        "settings.paragraphSpacing",
        format!("{} px", d.paragraph_spacing),
        d.paragraph_spacing,
        0..=32,
        2,
        |s, v| update(s, |d| d.paragraph_spacing = v),
    );
    let margin = p.margins.unwrap_or(24);
    section.step(
        "reader.margins",
        format!("{margin} px"),
        margin,
        0..=96,
        4,
        |s, v| save(s, |p| p.margins = Some(v)),
    );
    section.choices(
        "reader.readingMode",
        &[(false, "reader.scroll"), (true, "reader.pages")],
        p.paginated,
        |s, v| save(s, |p| p.paginated = v),
    );
    section.switch("reader.hideControls", "", p.hide_chrome, |s| {
        save(s, |p| p.hide_chrome = !p.hide_chrome)
    });
    section.choices(
        "settings.autoMark",
        &[
            (
                MarkAsReadStrategy::ParagraphsFromEnd,
                "settings.markNearEnd",
            ),
            (MarkAsReadStrategy::Percent, "settings.markPercent"),
            (MarkAsReadStrategy::AtEnd, "settings.markAtEnd"),
        ],
        d.mark_as_read_strategy,
        |s, v| update(s, |d| d.mark_as_read_strategy = v),
    );
    match d.mark_as_read_strategy {
        MarkAsReadStrategy::Percent => section.step(
            "settings.readThreshold",
            format!("{}%", d.mark_as_read_threshold),
            d.mark_as_read_threshold,
            50..=100,
            5,
            |s, v| update(s, |d| d.mark_as_read_threshold = v),
        ),
        MarkAsReadStrategy::ParagraphsFromEnd => section.step_plain(
            "settings.paragraphsFromEnd",
            d.mark_as_read_paragraphs_from_end,
            0..=20,
            1,
            |s, v| update(s, |d| d.mark_as_read_paragraphs_from_end = v),
        ),
        _ => {}
    }
    section.switch_hint(
        "settings.hideImages",
        "settings.hideImagesHint",
        d.hide_inline_images,
        |s| update(s, |d| d.hide_inline_images = !d.hide_inline_images),
    );
    section.switch(
        "reader.showChapterPercent",
        "",
        d.show_chapter_percent,
        |s| update(s, |d| d.show_chapter_percent = !d.show_chapter_percent),
    );
    section.switch("reader.showBookPercent", "", d.show_book_percent, |s| {
        update(s, |d| d.show_book_percent = !d.show_book_percent)
    });
}

fn provider(s: &mut State, method: &'static str) {
    if s.settings.provider_busy {
        return;
    }
    let Some(rpc) = s.rpc() else {
        return;
    };
    let params = if method == "elevenLabsSet" {
        let input = std::mem::replace(&mut s.settings.cloud_key, TextEdit::new("").secure());
        serde_json::json!({"key":input.text.trim()})
    } else {
        serde_json::json!({})
    };
    s.settings.provider_busy = true;
    s.settings.provider_state = None;
    s.background(
        async move { rpc.query::<serde_json::Value>(method, params).await },
        move |s, result| {
            s.settings.provider_busy = false;
            let Ok(value) = result else {
                s.settings.provider_state = Some("readAloud.request");
                return;
            };
            if value.get("error").is_some() {
                s.settings.provider_state = Some(super::speech::provider_error(&value));
                return;
            }
            if let Some(has) = value["hasElevenLabsApiKey"].as_bool() {
                s.settings.has_cloud_key = has;
                if !has || method == "elevenLabsSet" {
                    s.settings.cloud_voices.clear();
                    save(s, |p| p.cloud_voice = None);
                }
                if method == "elevenLabsSet" {
                    provider(s, "elevenLabsTest");
                }
            }
            if let Some(voices) = value["voices"].as_array() {
                s.settings.cloud_voices = voices
                    .iter()
                    .filter_map(|voice| {
                        Some((
                            voice["voiceURI"].as_str()?.to_owned(),
                            voice["name"].as_str()?.to_owned(),
                        ))
                    })
                    .collect();
                s.settings.provider_state = Some(if s.settings.cloud_voices.is_empty() {
                    "readAloud.emptyAccount"
                } else {
                    "readAloud.verified"
                });
            }
        },
    );
}
fn provider_state_tone(key: &str) -> BannerTone {
    match key {
        "readAloud.verified" => BannerTone::Success,
        "readAloud.missing" | "readAloud.emptyAccount" | "readAloud.noVoice" => BannerTone::Warn,
        "readAloud.request" | "readAloud.auth" | "readAloud.plan" | "readAloud.limit"
        | "readAloud.storage" => BannerTone::Danger,
        _ => BannerTone::Info,
    }
}

fn read_aloud(section: &mut Section, settings: &Settings) {
    let i = section.i;
    let c = section.c;
    let t = section.t;
    let p = &settings.prefs;
    section.switch_hint(
        "readAloud.engine",
        "readAloud.cloudSummary",
        p.cloud_speech,
        |s| {
            save(s, |p| p.cloud_speech = !p.cloud_speech);
            if s.settings.prefs.cloud_speech {
                provider(s, "elevenLabsStatus");
            } else {
                s.settings.cloud_key = TextEdit::new("").secure();
            }
        },
    );
    if p.cloud_speech {
        let mut buttons = row().gap(8.).flex_wrap().child(
            ActionButton::Primary
                .sm()
                .build(c, i.t("common.save"), |s: &mut State| {
                    provider(s, "elevenLabsSet")
                })
                .disabled(settings.provider_busy || settings.cloud_key.text.trim().is_empty()),
        );
        if settings.has_cloud_key {
            for (method, key) in [
                ("elevenLabsTest", "readAloud.test"),
                ("elevenLabsClear", "common.clear"),
            ] {
                buttons = buttons.child(
                    ActionButton::Secondary
                        .sm()
                        .build(c, i.t(key), move |s: &mut State| provider(s, method))
                        .disabled(settings.provider_busy),
                );
            }
        }
        let mut body = col()
            .gap(8.)
            .child(
                SearchInput::secure(&settings.cloud_key, &i.t("readAloud.apiKey"))
                    .on_edit(|s: &mut State| &mut s.settings.cloud_key)
                    .build(&t.kit)
                    .key("cloud-voice-key"),
            )
            .child(buttons);
        if let Some(key) = settings.provider_state {
            body = body.child(
                StatusBanner::new(provider_state_tone(key))
                    .card()
                    .role("status")
                    .message(i.t(key))
                    .build(c, &t.kit),
            );
        }
        section.group("readAloud.apiKey", "ElevenLabs", body);
        let models = [
            ("eleven_multilingual_v2", "Multilingual v2"),
            ("eleven_flash_v2_5", "Flash v2.5"),
            ("eleven_turbo_v2_5", "Turbo v2.5"),
        ];
        let selected = models
            .iter()
            .find(|(id, _)| Some(*id) == p.cloud_model.as_deref())
            .unwrap_or(&models[0])
            .0;
        section.choices("readAloud.model", &models, selected, |s, id| {
            save(s, |p| p.cloud_model = Some(id.to_owned()))
        });
        if settings.cloud_voices.is_empty() {
            let label = if !settings.has_cloud_key {
                i.t("readAloud.missing")
            } else if p.cloud_voice.is_some() {
                settings.cloud_voice_label().to_owned()
            } else {
                i.t("readAloud.test")
            };
            section.item(
                "readAloud.voice",
                i.t("readAloud.voice"),
                label,
                el(),
            );
        } else {
            let mut voice_select =
                OptionSelect::new("readAloud.cloud-voice", i.t("readAloud.voice"));
            for (id, name) in &settings.cloud_voices {
                voice_select = voice_select.option(id.clone(), name.clone());
            }
            let control = voice_select
                .current(p.cloud_voice.as_deref())
                .build()
                .on_choose(|s: &mut State, id: &str, _: &mut Tx| {
                    save(s, |p| p.cloud_voice = Some(id.to_owned()))
                })
                .build(&t.kit, &mut section.layer.borrow_mut());
            let names = settings
                .cloud_voices
                .iter()
                .map(|(_, name)| name.as_str())
                .collect::<Vec<_>>()
                .join(" ");
            let terms = format!("{} {names}", i.t("readAloud.voice"));
            section.frame(
                "readAloud.voice",
                &terms,
                i.t("readAloud.voice"),
                None,
                None,
                Some(control),
            );
        }
    }
    if !p.cloud_speech {
        let mut select = OptionSelect::new("readAloud.system-voice", i.t("readAloud.voice"))
            .option("system", i.t("readAloud.systemVoice"));
        for (index, name) in settings.voices.iter().enumerate() {
            select = select.option(index.to_string(), name.clone());
        }
        let current = p
            .voice
            .as_ref()
            .and_then(|voice| settings.voices.iter().position(|v| v == voice))
            .map(|index| index.to_string())
            .unwrap_or_else(|| "system".into());
        let control = select
            .current(Some(&current))
            .build()
            .on_choose(|s: &mut State, id: &str, _: &mut Tx| {
                if id == "system" {
                    save(s, |p| p.voice = None);
                } else if let Ok(index) = id.parse::<usize>() {
                    let value = s.settings.voices.get(index).cloned();
                    save(s, |p| p.voice = value);
                }
            })
            .build(&t.kit, &mut section.layer.borrow_mut());
        let mut terms = i.t("readAloud.systemVoice");
        for voice in &settings.voices {
            terms.push(' ');
            terms.push_str(voice);
        }
        terms.push_str(&format!(" {}", i.t("readAloud.voice")));
        section.frame(
            "readAloud.voice",
            &terms,
            i.t("readAloud.voice"),
            None,
            None,
            Some(control),
        );
    }
    let speed = p.rate.unwrap_or(10);
    #[cfg(not(target_os = "macos"))]
    let pitch = p.pitch.unwrap_or(10);
    section.step(
        "readAloud.speed",
        format!("{:.1}×", speed as f32 / 10.),
        speed,
        if p.cloud_speech { 7..=12 } else { 5..=30 },
        1,
        |s, v| save(s, |p| p.rate = Some(v)),
    );
    #[cfg(not(target_os = "macos"))]
    if !p.cloud_speech {
        section.step(
            "readAloud.pitch",
            format!("{:.1}", pitch as f32 / 10.),
            pitch,
            1..=20,
            1,
            |s, v| save(s, |p| p.pitch = Some(v)),
        );
    }
    section.switch("readAloud.autoAdvance", "", p.auto_advance, |s| {
        save(s, |p| p.auto_advance = !p.auto_advance)
    });
}

fn library(section: &mut Section, m: &ReaderState) {
    let i = section.i;
    let c = section.c;
    fn update(s: &mut State, patch: impl FnOnce(&mut grimoire_core::LibraryUpdateSettings)) {
        if let Some(m) = &s.startup.state {
            let mut settings = m.library_update_settings.clone();
            patch(&mut settings);
            s.send(Command::SetLibraryUpdateSettings(changes(
                &m.library_update_settings,
                &settings,
            )));
        }
    }
    let l = &m.library_update_settings;
    section.switch("settings.checkOnLaunch", "", l.update_on_launch, |s| {
        update(s, |l| l.update_on_launch = !l.update_on_launch)
    });
    section.switch_hint(
        "settings.autoUpdates",
        "settings.libraryUpdatesHint",
        l.auto_update,
        |s| update(s, |l| l.auto_update = !l.auto_update),
    );
    if l.auto_update {
        section.choices(
            "settings.frequency",
            &[
                (1, "1 h"),
                (3, "3 h"),
                (6, "6 h"),
                (12, "12 h"),
                (24, "settings.daily"),
                (48, "settings.everyTwoDays"),
                (168, "settings.weekly"),
            ],
            l.interval_hours,
            |s, v| update(s, |l| l.interval_hours = v),
        );
        let hour = l.preferred_minutes.map_or(-1, |v| v / 60);
        section.step(
            "settings.preferredTime",
            if hour < 0 {
                i.t("settings.anyTime")
            } else {
                format!("{hour:02}:{:02}", l.preferred_minutes.unwrap_or(0) % 60)
            },
            hour,
            -1..=23,
            1,
            |s, v| update(s, |l| l.preferred_minutes = (v >= 0).then_some(v * 60)),
        );
    }
    section.switch("settings.skipCompleted", "", l.skip_completed, |s| {
        update(s, |l| l.skip_completed = !l.skip_completed)
    });
    section.switch("settings.skipUnread", "", l.skip_unread, |s| {
        update(s, |l| l.skip_unread = !l.skip_unread)
    });
    section.switch("settings.skipStarted", "", l.skip_started, |s| {
        update(s, |l| l.skip_started = !l.skip_started)
    });
    let mut categories = row().w_full().flex_wrap().gap(6.).child(
        FilterChip::new(super::selection_label(
            i.t("common.all"),
            l.update_categories.is_empty(),
        ))
        .active(l.update_categories.is_empty())
        .key("updates-all")
        .build(c, |s: &mut State| update(s, |l| l.update_categories.clear())),
    );
    let mut terms = i.t("common.all");
    for (id, name) in std::iter::once((-1, i.t("tasks.scopeUncategorized"))).chain(
        m.categories
            .iter()
            .filter(|c| !c.is_hidden)
            .map(|c| (c.id, c.name.clone())),
    ) {
        let selected = l.update_categories.contains(&id);
        terms.push(' ');
        terms.push_str(&name);
        categories = categories.child(
            FilterChip::new(super::selection_label(name, selected))
                .active(selected)
                .key(format!("updates-category-{id}"))
                .build(c, move |s: &mut State| {
                    update(s, |l| {
                        if l.update_categories.contains(&id) {
                            l.update_categories.retain(|x| *x != id);
                        } else {
                            l.update_categories.push(id);
                        }
                    })
                }),
        );
    }
    let title = i.t("settings.updateCategories");
    let terms = format!("{title} {terms}");
    let row = SettingRow::new(title.clone())
        .control(categories.max_w(section.max_control))
        .build(c);
    section.add("settings.updateCategories", &terms, row);
    section.choices(
        "settings.parallelChecks",
        &[(1, "1"), (2, "2"), (4, "4"), (6, "6"), (8, "8")],
        l.concurrency,
        |s, v| update(s, |l| l.concurrency = v),
    );
    if let Some(last) = &m.last_library_update {
        section.item(
            "settings.lastUpdate",
            i.t("settings.lastUpdate"),
            timestamp(last.finished_at),
            el(),
        );
    }
}

#[derive(Clone, Copy)]
pub(crate) enum FileAction {
    Backup,
    Upgrade,
    Restore,
    Import,
    Folder,
}
pub(crate) fn choose_file(s: &mut State, _: &mut Tx, action: FileAction) {
    choose_file_plain(s, action)
}
fn choose_file_plain(s: &mut State, action: FileAction) {
    use grimoire_platform::desktop;
    let path = match action {
        FileAction::Upgrade => desktop::save_backup("before-upgrade.json.gz"),
        FileAction::Backup => desktop::save_backup("grimoire-backup.json.gz"),
        FileAction::Restore => desktop::restore_backup(),
        FileAction::Import => desktop::import_book(),
        FileAction::Folder => desktop::pick_folder(),
    };
    let Some(path) = path.and_then(|p| p.into_os_string().into_string().ok()) else {
        return;
    };
    if matches!(s.modals.dialog, Some(Dialog::Welcome(_))) {
        modals::close(s);
    }
    let cmd = match action {
        FileAction::Upgrade => Command::ExportUpgrade { path },
        FileAction::Backup => Command::CreateBackup { path },
        FileAction::Restore => Command::PrepareRestore { path },
        FileAction::Import => Command::PrepareBookImport { path },
        FileAction::Folder => {
            let Some(m) = &s.startup.state else { return };
            let mut settings = m.auto_backup.clone();
            settings.enabled |= settings.folder.is_empty();
            settings.folder = path;
            Command::SetAutoBackupSettings(changes(&m.auto_backup, &settings))
        }
    };
    s.send(cmd);
}

// The legacy notice mixes progress, paths, and exception text. Never interpolate it.
fn backup_status(notice: &str) -> &'static str {
    if notice.starts_with("Writing ") {
        "backup.backingUp"
    } else if notice.starts_with("Reading ") || notice == "Restoring backup…" {
        "common.loading"
    } else if notice.starts_with("Backed up ") || notice.starts_with("Restored ") {
        "common.done"
    } else {
        "errors.actionFailed"
    }
}

fn backup(section: &mut Section, m: &ReaderState) {
    let i = section.i;
    let c = section.c;
    let t = section.t;
    let b = &m.auto_backup;
    let mut buttons = row().gap(8.).flex_wrap().child(
        ActionButton::Primary
            .sm()
            .build(c, i.t("backup.create"), move |s: &mut State, tx: &mut Tx| {
                choose_file(s, tx, FileAction::Backup)
            })
            .key("backup.create")
            .disabled(m.busy),
    );
    buttons = buttons.child(
        ActionButton::Secondary
            .sm()
            .build(c, i.t("backup.restore"), move |s: &mut State, tx: &mut Tx| {
                choose_file(s, tx, FileAction::Restore)
            })
            .key("backup.restore")
            .disabled(m.busy),
    );
    let hint = format!("{} {}", i.t("backup.description"), i.t("backup.keepFiles"));
    let terms = format!(
        "{} {} {} {hint}",
        i.t("backup.create"),
        i.t("backup.restore"),
        i.t("backup.title"),
    );
    let top = row()
        .w_full()
        .gap(8.)
        .center_y()
        .px(12.)
        .py(6.)
        .radius(6.)
        .hover_fill(c.row_hover)
        .child(buttons)
        .child(InfoTip::new(hint).build(c));
    section.add("backup", &terms, top);
    let review_hint = || i.t_args("review.hint", &[("title", &i.t("review.title"))]);
    if m.omissions > 0 {
        let detail = i.t_args(
            if m.kept_complete {
                "review.omitted"
            } else {
                "review.count"
            },
            &[("count", &m.omissions.to_string())],
        );
        let mut banner = StatusBanner::warn()
            .card()
            .key("omissions")
            .title(i.t("review.incomplete"))
            .message(detail.clone());
        if m.omission_warning {
            banner = banner.action(
                ActionButton::Secondary
                    .sm()
                    .build(c, i.t("common.done"), |s: &mut State| {
                        s.send(Command::AcknowledgeOmissions)
                    })
                    .key("acknowledge-omissions"),
            );
        }
        let terms = format!("{} {detail}", i.t("review.incomplete"));
        section.add("omissions", &terms, banner.build(c, &t.kit));
        if m.backup_review {
            let hint = review_hint();
            let review = StatusBanner::info()
                .card()
                .key("omissions-review")
                .message(hint.clone())
                .build(c, &t.kit);
            section.add("omissions-review", &hint, review);
        }
    }
    if m.reviewed > 0 {
        let summary = i.t_args("review.restored", &[("count", &m.reviewed.to_string())]);
        let banner = StatusBanner::success()
            .card()
            .key("restore-review")
            .message(summary.clone())
            .build(c, &t.kit);
        section.add("restore-review", &summary, banner);
    }
    if m.backup_review && m.omissions == 0 {
        let hint = review_hint();
        let banner = StatusBanner::info()
            .card()
            .key("backup-review")
            .message(hint.clone())
            .build(c, &t.kit);
        section.add("backup-review", &hint, banner);
    }
    if m.upgrade_available {
        let actions = row()
            .gap(8.)
            .flex_wrap()
            .child(
                ActionButton::Secondary
                    .sm()
                    .build(c, i.t("common.save"), |s: &mut State, tx: &mut Tx| {
                        choose_file(s, tx, FileAction::Upgrade)
                    })
                    .key("upgrade-save"),
            )
            .child(
                ActionButton::Ghost
                    .sm()
                    .build(c, i.t("common.delete"), |s: &mut State| {
                        s.modals.dialog = Some(Dialog::DeleteUpgrade);
                    })
                    .key("upgrade-delete"),
            );
        let banner = StatusBanner::info()
            .card()
            .key("upgrade")
            .title(i.t("review.upgrade"))
            .message(i.t("review.privacy"))
            .action(actions)
            .build(c, &t.kit);
        section.add(
            "upgrade",
            &format!("{} {}", i.t("review.upgrade"), i.t("review.privacy")),
            banner,
        );
    }
    if let Some(notice) = &m.backup_notice
        && !(m.reviewed > 0 && notice.starts_with("Restored "))
    {
        let status = backup_status(notice);
        let n = if notice.starts_with("Backed up ")
            && let (Some(books), Some(imports)) = (m.backup_mergeable, m.backup_imports)
        {
            i.t_args(
                "backup.createdCounts",
                &[
                    ("books", &books.to_string()),
                    ("imports", &imports.to_string()),
                ],
            )
        } else {
            i.t(status)
        };
        let tone = match status {
            "errors.actionFailed" => BannerTone::Danger,
            "common.done" => BannerTone::Success,
            _ => BannerTone::Info,
        };
        let banner = StatusBanner::new(tone)
            .card()
            .key("notice")
            .message(n.clone())
            .build(c, &t.kit);
        section.add("notice", &n, banner);
    }
    section.switch_hint(
        "backup.automatic",
        "backup.automaticDescription",
        b.enabled,
        |s: &mut State| {
            if let Some(m) = &s.startup.state {
                let mut b = m.auto_backup.clone();
                if !b.enabled && b.folder.is_empty() {
                    return choose_file_plain(s, FileAction::Folder);
                }
                b.enabled = !b.enabled;
                s.send(Command::SetAutoBackupSettings(changes(&m.auto_backup, &b)));
            }
        },
    );
    let folder_control = row()
        .gap(10.)
        .center_y()
        .child(if b.folder.is_empty() {
            el()
        } else {
            text(b.folder.clone())
                .font(mono())
                .dir(Direction::Ltr)
                .color(c.text_secondary)
                .wrap_anywhere()
                .max_w(320.)
                .selectable(true)
        })
        .child(
            ActionButton::Secondary
                .sm()
                .build(c, i.t("backup.change"), |s: &mut State, tx: &mut Tx| {
                    choose_file(s, tx, FileAction::Folder)
                })
                .key("backup-folder-change"),
        );
    section.frame(
        "backup.folder",
        &format!("{} {}", i.t("backup.folder"), b.folder),
        i.t("backup.folder"),
        None,
        None,
        Some(folder_control),
    );
    section.choices(
        "backup.frequency",
        &[
            (6, "6 h"),
            (12, "12 h"),
            (24, "backup.daily"),
            (72, "backup.everyThreeDays"),
            (168, "backup.weekly"),
        ],
        b.interval_hours,
        |s, v| {
            if let Some(m) = &s.startup.state {
                let mut b = m.auto_backup.clone();
                b.interval_hours = v;
                s.send(Command::SetAutoBackupSettings(changes(&m.auto_backup, &b)))
            }
        },
    );
    let next = b
        .next_at
        .map(|ms| i.t_args("backup.next", &[("time", &timestamp(ms))]))
        .unwrap_or_else(|| i.t("backup.automaticTitle"));
    section.item(
        "backup.now",
        next,
        String::new(),
        ActionButton::Secondary
            .sm()
            .build(c, i.t("backup.backUpNow"), |s: &mut State| {
                s.send(Command::BackUpNow)
            })
            .key("backup-now")
            .disabled(b.folder.is_empty() || m.auto_backup_running),
    );
    if let Some(last) = &m.last_auto_backup {
        let (key, tone) = if !last.success {
            ("errors.actionFailed", BadgeTone::Danger)
        } else if last.skipped {
            ("backup.skipped", BadgeTone::Neutral)
        } else {
            ("common.done", BadgeTone::Success)
        };
        let badge = Badge::new(i.t(key)).tone(tone).build(c);
        section.item(
            "backup.last",
            i.t("settings.lastUpdate"),
            timestamp(last.at),
            badge,
        );
    }
}

#[derive(serde::Deserialize)]
struct Privacy {
    configured: bool,
    crashes: bool,
    analytics: bool,
    reports: Vec<String>,
}

fn privacy_query(s: &mut State, method: &'static str, params: serde_json::Value) {
    let Some(rpc) = s.rpc() else {
        return;
    };
    if s.settings.saving_privacy {
        return;
    }
    s.settings.saving_privacy = true;
    s.background(
        async move { rpc.query::<Privacy>(method, params).await },
        |s, result| {
            s.settings.saving_privacy = false;
            match result {
                Ok(p) => s.settings.privacy = Some(p),
                Err(_) => s.failure = Some(s.i18n.t("errors.actionFailed")),
            }
        },
    );
}
fn biometric(s: &mut State, enabled: Option<bool>) {
    let Some(rpc) = s.rpc() else {
        return;
    };
    let window = crate::verification::window();
    s.background(
        async move {
            if !crate::verification::verify(window, None).await {
                return None;
            }
            Some(
                rpc.query::<bool>(
                    if enabled.is_some() {
                        "biometricSet"
                    } else {
                        "biometricStatus"
                    },
                    serde_json::json!({"enabled":enabled}),
                )
                .await,
            )
        },
        |s, result| match result {
            Some(Ok(on)) => s.settings.biometric = Some(on),
            Some(Err(_)) => s.failure = Some(s.i18n.t("errors.actionFailed")),
            None => s.settings.biometric = None,
        },
    );
}
pub(super) fn biometric_button(s: &State, c: &Colors) -> Option<El> {
    if s.settings.biometric != Some(true) {
        return None;
    }
    Some(
        ActionButton::Secondary.build(c, s.i18n.t("hidden.biometric"), |s: &mut State| {
            let Some(rpc) = s.rpc() else {
                return;
            };
            let reason = s.i18n.t("hidden.unlock");
            let window = crate::verification::window();
            s.background(
                async move {
                    let challenge = rpc.query::<String>("shelfChallenge", ()).await.ok()?;
                    if !crate::verification::verify(window, Some(reason)).await {
                        return None;
                    }
                    rpc.query::<()>(
                        "verifiedShelfUnlock",
                        serde_json::json!({"challenge":challenge}),
                    )
                    .await
                    .ok()
                },
                |s, ok| {
                    if ok.is_none() {
                        s.failure = Some(s.i18n.t("hidden.biometricFallback"));
                    }
                },
            );
        }),
    )
}

fn privacy(section: &mut Section, m: &ReaderState, s: &State) {
    let settings = &s.settings;
    let i = section.i;
    let c = section.c;
    if let Some(p) = &settings.privacy {
        if p.configured {
            for (field, value, key, hint) in [
                (
                    "crashes",
                    p.crashes,
                    "privacy.crashes",
                    "privacy.crashesHint",
                ),
                (
                    "analytics",
                    p.analytics,
                    "privacy.analytics",
                    "privacy.analyticsHint",
                ),
            ] {
                section.switch_hint(key, hint, value, move |s| {
                    privacy_query(
                        s,
                        "privacySet",
                        serde_json::json!({"field":field,"enabled":!value}),
                    )
                });
            }
        }
        if !p.reports.is_empty() {
            let mut children = Vec::new();
            let default_idx = p.reports.len() - 1;
            let mut terms = format!("{} {}", i.t("privacy.reports"), i.t("common.clear"));
            for (idx, report) in p.reports.iter().enumerate().rev() {
                let open = match &settings.reports_expanded {
                    None => idx == default_idx,
                    Some(set) => set.contains(&idx),
                };
                let summary = report.lines().next().unwrap_or_default().to_owned();
                terms.push(' ');
                terms.push_str(&summary);
                let face = row()
                    .w_full()
                    .h(36.)
                    .gap(8.)
                    .center_y()
                    .px(4.)
                    .radius(6.)
                    .hover_fill(c.row_hover)
                    .hover_group()
                    .focus_ring(2., 1., c.focus_ring)
                    .child(
                        icon(
                            if open {
                                &icons::CHEVRON_DOWN
                            } else {
                                &icons::CHEVRON_RIGHT
                            },
                            14.,
                        )
                        .color(c.text_secondary)
                        .a11y_hidden(),
                    )
                    .child(
                        text(summary.clone())
                            .dir(Direction::Auto)
                            .font(BODY)
                            .color(c.text_primary)
                            .grow(1.)
                            .min_w(0.)
                            .truncate(),
                    );
                let header = HeadlessButton::new(face)
                    .label(summary)
                    .expanded(open)
                    .on_press(move |s: &mut State| {
                        let mut set = s.settings.reports_expanded.take().unwrap_or_else(|| {
                            let mut set = HashSet::new();
                            set.insert(default_idx);
                            set
                        });
                        if !set.remove(&idx) {
                            set.insert(idx);
                        }
                        s.settings.reports_expanded = Some(set);
                    })
                    .build()
                    .key(format!("privacy-report-{idx}"));
                children.push(header);
                if open {
                    let body = report
                        .split_once('\n')
                        .map(|(_, rest)| rest)
                        .unwrap_or(report.as_str())
                        .to_owned();
                    let pre = Card::new()
                        .padding(10.)
                        .child(
                            text(body)
                                .font(mono())
                                .dir(Direction::Ltr)
                                .color(c.text_secondary)
                                .wrap()
                                .wrap_anywhere()
                                .selectable(true),
                        )
                        .build(c);
                    let report_copy = report.clone();
                    let saved_report = report.clone();
                    let copied = i.t("privacy.copied");
                    let actions = row()
                        .gap(8.)
                        .flex_wrap()
                        .child(
                            ActionButton::Secondary
                                .sm()
                                .build(c, i.t("privacy.copy"), move |s: &mut State, tx: &mut Tx| {
                                    tx.copy(report_copy.clone());
                                    s.toast_success(copied.clone());
                                })
                                .key(format!("privacy-copy-{idx}")),
                        )
                        .child(
                            ActionButton::Secondary
                                .sm()
                                .build(c, i.t("common.save"), move |s: &mut State| {
                                    let Some(path) = grimoire_platform::desktop::save_backup(
                                        "grimoire-report.txt",
                                    ) else {
                                        return;
                                    };
                                    if std::fs::write(&path, saved_report.as_bytes()).is_ok() {
                                        s.toast_success(s.i18n.t("common.done"));
                                    } else {
                                        s.toast_error(s.i18n.t("errors.actionFailed"));
                                    }
                                })
                                .key(format!("privacy-save-{idx}")),
                        );
                    children.push(col().w_full().gap(8.).pb(8.).child(pre).child(actions));
                }
            }
            let clear = ActionButton::Ghost
                .sm()
                .build(c, i.t("common.clear"), |s: &mut State| {
                    privacy_query(s, "clearReports", serde_json::json!({}))
                })
                .disabled(settings.saving_privacy)
                .key("privacy-clear-reports");
            let mut group = SettingGroup::new()
                .title(i.t("privacy.reports"))
                .action(clear);
            for child in children {
                group = group.child(child);
            }
            let group = group.build(c);
            section.add("privacy.reports", &terms, group);
        }
    }
    if let Some(on) = settings.biometric
        && m.hidden_shelf_pin_configured
    {
        let title = i.t("hidden.biometric");
        let subtitle = (!on && !m.hidden_shelves_unlocked)
            .then(|| i.t("hidden.biometricLockedHint"));
        let control = Switch::new(on)
            .disabled(!on && !m.hidden_shelves_unlocked)
            .build(c, title.clone(), move |s: &mut State| {
                biometric(s, Some(!on))
            });
        let terms = format!("{title} {}", subtitle.clone().unwrap_or_default());
        section.frame(
            "hidden.biometric",
            &terms,
            title,
            subtitle,
            None,
            Some(control),
        );
    }
    let enabled = m.history_recording;
    section.switch_hint(
        "nav.incognito",
        "privacy.incognitoHint",
        !enabled,
        move |s| s.send(Command::SetHistoryRecording { enabled: !enabled }),
    );
    let mut actions = row().w_full().flex_wrap().gap(8.);
    let modes: &[(Pin, &str)] = if !m.hidden_shelf_pin_configured {
        &[(Pin::Create, "hidden.setPinAndUnlock")]
    } else if m.hidden_shelves_unlocked {
        &[
            (Pin::Change, "hidden.changePin"),
            (Pin::Remove, "hidden.removePin"),
        ]
    } else {
        &[(Pin::Unlock, "hidden.unlockAction")]
    };
    let mut terms = if m.hidden_shelf_pin_configured {
        i.t("hidden.pinSyncedHint")
    } else {
        i.t("hidden.noPinHint")
    };
    for &(mode, key) in modes {
        terms.push(' ');
        terms.push_str(&i.t(key));
        actions = actions.child(
            ActionButton::Secondary
                .sm()
                .build(c, i.t(key), move |s: &mut State| modals::pin(s, mode))
                .key(key)
                .disabled(m.busy),
        );
    }
    if m.hidden_shelf_pin_configured
        && !m.hidden_shelves_unlocked
        && let Some(button) = biometric_button(s, c)
    {
        actions = actions.child(button);
    }
    if m.hidden_shelves_unlocked {
        actions = actions.child(
            ActionButton::Ghost
                .sm()
                .build(c, i.t("hidden.lockAction"), |s: &mut State| {
                    s.send(Command::LockHiddenShelves)
                })
                .key("lock"),
        );
    }
    let hint = if m.hidden_shelf_pin_configured {
        i.t("hidden.pinSyncedHint")
    } else {
        i.t("hidden.noPinHint")
    };
    let row = SettingRow::new(i.t("hidden.pinTitle"))
        .hint(hint)
        .control(actions)
        .build(c);
    section.add("hidden.pinTitle", &terms, row);
}


fn github(s: &mut State, method: &'static str) {
    let Some(rpc) = s.rpc() else { return };
    s.settings.github_request += 1;
    let request = s.settings.github_request;
    if method != "githubStatus" {
        s.settings.github.status = "loading".into()
    }
    s.background(
        async move { rpc.query::<GithubStatus>(method, ()).await },
        move |s, result| {
            if s.settings.github_request != request {
                return;
            }
            s.settings.github = result.unwrap_or_else(|_| GithubStatus {
                status: "failed".into(),
                ..Default::default()
            });
            if matches!(s.settings.github.status.as_str(), "starting" | "waiting") {
                s.background(
                    async { tokio::time::sleep(Duration::from_millis(1200)).await },
                    move |s, ()| {
                        if s.settings.github_request == request {
                            github(s, "githubStatus")
                        }
                    },
                );
            }
        },
    );
}
fn github_view(section: &mut Section, g: &GithubStatus, offline: bool) {
    let c = section.c;
    let i = section.i;
    let (label, method) = match g.status.as_str() {
        "starting" | "waiting" => ("common.cancel", "githubCancel"),
        "connected" | "storage" => ("cloud.signOut", "githubSignOut"),
        _ => ("github.connect", "githubStart"),
    };
    let status = match g.status.as_str() {
        "" | "loading" | "starting" => i.t("common.loading"),
        "disabled" => i.t("settings.unavailable"),
        other => i.t(&format!("github.{other}")),
    };
    section.item(
        "github",
        g.username.clone().unwrap_or(status),
        i.t("github.hint"),
        ActionButton::Primary
            .sm()
            .build(c, i.t(label), move |s: &mut State| github(s, method))
            .key("github-action")
            .disabled(
                method == "githubStart"
                    && (offline || matches!(g.status.as_str(), "" | "loading" | "disabled")),
            ),
    );
    if g.status == "connected"
        && let Some(quota) = &g.quota
    {
        section.item("github.quota", i.t("github.quota"), quota.clone(), el());
    }
    if g.status == "waiting"
        && let Some(code) = g.user_code.clone()
    {
        let mut panel = col()
            .w_full()
            .gap(10.)
            .child(
                text(code.clone())
                    .font(DISPLAY)
                    .color(c.text_primary),
            )
            .child(
                ActionButton::Secondary
                    .build(c, i.t("github.copy"), move |_: &mut State, tx: &mut Tx| {
                        tx.copy(code.clone())
                    })
                    .key("copy-code"),
            );
        if g.verification_uri.as_deref() == Some("https://github.com/login/device") {
            panel = panel.child(
                link(
                    c,
                    i.t("github.open"),
                    "https://github.com/login/device",
                    true,
                )
                .key("open-github"),
            );
        }
        section.group("github.code", "", panel);
    }
}


fn network(section: &mut Section, s: &State, m: &ReaderState) {
    let i = section.i;
    let c = section.c;
    let t = section.t;
    let offline = m.offline;
    section.switch_hint(
        "settings.offlineMode",
        "settings.offlineModeHint",
        offline,
        move |s| s.send(Command::Offline { offline: !offline }),
    );
    for source in m
        .sources
        .iter()
        .filter(|source| source.has_session_cookies == Some(true))
    {
        let id = source.source_id.clone();
        let site = source
            .web
            .as_ref()
            .map_or_else(|| source.name.clone(), |w| w.site.clone());
        let name = source.name.clone();
        let key = format!("cookies-{id}");
        section.item(
            &key,
            name.clone(),
            i.t("webMenu.clearCookies"),
            ActionButton::Secondary
                .sm()
                .build(c, i.t("webMenu.clearCookies"), move |s: &mut State| {
                    s.modals.dialog = Some(Dialog::Cookies(id.clone(), name.clone(), site.clone()));
                }),
        );
    }
    if !m
        .sources
        .iter()
        .any(|source| source.has_session_cookies == Some(true))
    {
        section.item(
            "webMenu.clearCookies",
            i.t("webMenu.clearCookies"),
            String::new(),
            ActionButton::Secondary
                .sm()
                .build(c, i.t("common.clear"), |_: &mut State| {})
                .disabled(true),
        );
    }
    let prefs = &s.settings.prefs;
    section.switch("settings.doh", "", prefs.doh, |s| {
        save(s, |p| p.doh = !p.doh)
    });
    section.switch(
        "settings.systemProxy",
        "",
        prefs.system_proxy.unwrap_or(true),
        |s| {
            save(s, |p| {
                p.system_proxy = Some(!p.system_proxy.unwrap_or(true))
            })
        },
    );
    let timeout = prefs.timeout_seconds.unwrap_or(30).clamp(5, 120);
    section.step(
        "settings.timeout",
        format!("{timeout} s"),
        timeout,
        5..=120,
        5,
        |s, v| save(s, |p| p.timeout_seconds = Some(v)),
    );
    let agent = SearchInput::text(&s.settings.user_agent, "User-Agent")
        .on_edit(|s: &mut State| &mut s.settings.user_agent)
        .build(&t.kit)
        .key("user-agent");
    let body = col().gap(8.).child(agent).child(
        ActionButton::Secondary
            .sm()
            .build(c, i.t("common.save"), |s: &mut State| {
                let agent = s.settings.user_agent.text.trim().to_owned();
                if agent.len() <= 512 && agent.bytes().all(|b| (32..=126).contains(&b)) {
                    save(s, |p| p.user_agent = agent);
                } else {
                    s.failure = Some(s.i18n.t("errors.actionFailed"));
                }
            })
            .key("user-agent-save"),
    );
    section.group("User-Agent", "", body);
}


#[derive(Default)]
struct Storage {
    database: i64,
    books: i64,
    extensions: i64,
    cache: i64,
    other: i64,
}

fn storage_usage(dir: &Path) -> std::io::Result<Storage> {
    let mut result = Storage::default();
    let mut dirs = vec![dir.to_owned()];
    while let Some(next) = dirs.pop() {
        for entry in fs::read_dir(next)?.flatten() {
            let path = entry.path();
            let Ok(meta) = fs::symlink_metadata(&path) else {
                continue;
            };
            if meta.is_dir() {
                dirs.push(path);
                continue;
            }
            if !meta.is_file() {
                continue;
            }
            let relative = path.strip_prefix(dir).expect("path below data directory");
            let size = meta.len() as i64;
            let bucket = if relative.starts_with("cover-cache") {
                &mut result.cache
            } else if relative.starts_with("extensions") {
                &mut result.extensions
            } else if relative.starts_with("books")
                && matches!(
                    relative.extension().and_then(|e| e.to_str()),
                    Some("epub" | "txt")
                )
            {
                &mut result.books
            } else if matches!(
                relative.to_str(),
                Some("library.sqlite" | "library.sqlite-wal" | "library.sqlite-shm" | "library.db")
            ) {
                &mut result.database
            } else {
                &mut result.other
            };
            *bucket += size;
        }
    }
    Ok(result)
}
fn refresh_storage(s: &mut State) {
    let Some(dir) = s.settings.directory.clone() else {
        return;
    };
    s.background(
        async move {
            tokio::task::spawn_blocking(move || storage_usage(&dir))
                .await
                .ok()
                .and_then(Result::ok)
        },
        |s, result| s.settings.storage = result,
    );
}

pub(super) fn clear_cache(s: &mut State) {
    let Some(rpc) = s.rpc() else { return };
    s.background(
        async move { rpc.call(Command::ClearCoverCache).await },
        |s, result| {
            s.error = result.is_err();
            if let Some(cache) = &s.covers {
                cache.clear()
            }
            refresh_storage(s);
        },
    );
}
fn storage(section: &mut Section, s: &State) {
    let i = section.i;
    let c = section.c;
    if let Some(u) = &s.settings.storage {
        for (key, size) in [
            ("nav.library", u.database),
            ("settings.importedBooks", u.books),
            ("settings.extensions", u.extensions),
            ("settings.otherData", u.other),
            (
                "settings.storageUsed",
                u.database + u.books + u.extensions + u.other + u.cache,
            ),
        ] {
            section.item(
                key,
                i.t(key),
                String::new(),
                text(bytes(size)).font(BODY).color(c.text_secondary),
            );
        }
        // Chapter illustrations share cover-cache. Only the engine knows which
        // hashes must be kept for offline chapters and in-flight downloads.
        let clear = ActionButton::Secondary
            .sm()
            .build(c, i.t("settings.clearCache"), |s: &mut State| {
                s.modals.dialog = Some(Dialog::Cache)
            })
            .disabled(u.cache == 0)
            .key("settings-clear-cache");
        let terms = format!(
            "{} {} {}",
            i.t("settings.coverCache"),
            bytes(u.cache),
            i.t("settings.clearCoversMessage")
        );
        section.frame(
            "cache",
            &terms,
            i.t("settings.coverCache"),
            Some(bytes(u.cache)),
            Some(i.t("settings.clearCoversMessage")),
            Some(clear),
        );
    } else {
        section.item(
            "settings.storageUnreadable",
            i.t("settings.storageUnreadable"),
            String::new(),
            ActionButton::Secondary
                .sm()
                .build(c, i.t("common.retry"), refresh_storage),
        );
    }
    let dir = s.startup.data_dir.clone().unwrap_or_default();
    let folder_control = row()
        .gap(10.)
        .center_y()
        .child(if dir.is_empty() {
            el()
        } else {
            text(dir.clone())
                .font(mono())
                .dir(Direction::Ltr)
                .color(c.text_secondary)
                .wrap_anywhere()
                .max_w(360.)
                .selectable(true)
        })
        .child(
            ActionButton::Secondary
                .sm()
                .build(
                    c,
                    i.t("settings.openFolder"),
                    move |s: &mut State, tx: &mut Tx| {
                        if let Some(dir) = &s.startup.data_dir {
                            s.error = tx.open_path(dir).is_err()
                        }
                    },
                )
                .disabled(dir.is_empty())
                .key("settings-open-folder"),
        );
    section.frame(
        "folder",
        &format!("{} {dir}", i.t("settings.dataFolder")),
        i.t("settings.dataFolder"),
        None,
        None,
        Some(folder_control),
    );
}


fn tours(section: &mut Section, p: &DesktopPreferences) {
    let i = section.i;
    let c = section.c;
    for (index, (id, _)) in modals::TOURS.iter().enumerate() {
        let done = p.completed_tours.iter().any(|k| k == id);
        let key = format!("tours.{id}.title");
        let title = i.t(&key);
        let hint = (*id == "reader").then(|| i.t("tours.reader.hint"));
        let action = ActionButton::Secondary
            .sm()
            .build(
                c,
                i.t(if done { "tours.replay" } else { "tours.start" }),
                move |s: &mut State| modals::tour(s, index),
            )
            .key(format!("tour-{id}"));
        let terms = format!("{title} {}", hint.clone().unwrap_or_default());
        section.frame(&key, &terms, title, None, hint, Some(action));
    }
    section.item(
        "tours.resetAll",
        i.t("tours.resetAll"),
        String::new(),
        ActionButton::Ghost
            .sm()
            .build(c, i.t("tours.resetAll"), |s: &mut State| {
                save(s, |p| p.completed_tours.clear())
            })
            .disabled(p.completed_tours.is_empty()),
    );
}

const REPO: &str = "https://github.com/Operation-Grimoire/grimoire-desktop";

fn link_url(c: &Colors, label: String, url: String, primary: bool) -> El {
    (if primary {
        ActionButton::Primary
    } else {
        ActionButton::Secondary
    })
    .build(c, label, move |s: &mut State, tx: &mut Tx| {
        s.error = tx.open_url(&url).is_err();
    })
}

fn about(section: &mut Section, s: &State, p: &DesktopPreferences, m: &ReaderState) {
    let i = section.i;
    let c = section.c;
    let settings = &s.settings;
    section.item(
        "app",
        i.t("settings.appName"),
        i.t_args(
            "settings.versionNamed",
            &[("version", grimoire_core::APP_VERSION)],
        ),
        ActionButton::Secondary
            .sm()
            .build(c, i.t("settings.shortcuts"), |s: &mut State| {
                s.modals.dialog = Some(Dialog::Shortcuts)
            })
            .key("shortcuts"),
    );
    let channels = [
        ("stable", "settings.channelStable"),
        ("beta", "settings.channelBeta"),
        ("alpha", "settings.channelAlpha"),
    ];
    let (channel, label) = channels
        .iter()
        .copied()
        .find(|v| v.0 == effective_channel(p.update_channel.as_deref(), grimoire_core::APP_VERSION))
        .unwrap_or(channels[2]);
    section.choices("settings.updateChannel", &channels, channel, |s, v| {
        save(s, |p| p.update_channel = Some(v.into()));
        s.settings.offer = None;
        s.settings.checked = None;
        if s.startup.state.as_ref().is_some_and(|m| !m.offline) {
            check_updates(s, v, false);
        }
    });
    let status_text = if let Some(offer) = &settings.offer {
        let version = offer.version().to_string();
        if version != p.skipped_version {
            i.t_args("settings.readyToInstall", &[("version", &version)])
        } else {
            i.t_args("settings.skippedAvailable", &[("version", &version)])
        }
    } else if !p.skipped_version.is_empty() {
        i.t_args(
            "settings.skippedAvailable",
            &[("version", &p.skipped_version)],
        )
    } else {
        i.t_args(
            "settings.updatesFromChannel",
            &[("channel", &i.t(label))],
        )
    };
    let mut actions = row().gap(8.).flex_wrap();
    if let Some(offer) = &settings.offer {
        let version = offer.version().to_string();
        if version != p.skipped_version {
            actions = actions.child(
                link_url(
                    c,
                    i.t("settings.whatsNew"),
                    format!("{REPO}/releases/tag/v{version}"),
                    false,
                )
                .key("app-update-whats-new"),
            );
        }
    }
    actions = actions.child(
        ActionButton::Primary
            .sm()
            .build(c, i.t("settings.checkNow"), move |s: &mut State| {
                check_updates(s, channel, true)
            })
            .key("check-updates")
            .disabled(m.offline),
    );
    section.item(
        "updates",
        i.t("settings.appUpdates"),
        status_text,
        actions,
    );
    if !p.skipped_version.is_empty() {
        section.item(
            "settings.skippedVersion",
            i.t("settings.skippedVersion"),
            p.skipped_version.clone(),
            ActionButton::Secondary
                .sm()
                .build(c, i.t("settings.offerAgain"), |s: &mut State| {
                    save(s, |p| p.skipped_version.clear())
                })
                .key("offer-again"),
        );
    }
    section.item(
        "settings.openSource",
        i.t("settings.openSource"),
        String::new(),
        row()
            .gap(8.)
            .child(link(c, "GitHub".into(), REPO, false).key("repo"))
            .child(
                link(
                    c,
                    i.t("settings.license"),
                    "https://github.com/Operation-Grimoire/grimoire-desktop/blob/main/LICENSE",
                    false,
                )
                .key("license"),
            ),
    );
}

pub(crate) enum UpdateCheck {
    Checking(&'static str),
    Current(&'static str),
    Available(String, bool),
    Downloading(u64),
    Failed,
}

pub(super) fn load_font(s: &mut State, path: PathBuf, import: bool) {
    let Some(dir) = s.settings.directory.clone() else {
        return;
    };
    s.background(
        async move {
            tokio::task::spawn_blocking(move || {
                if fs::metadata(&path).ok()?.len() > 32 * 1024 * 1024 {
                    return None;
                }
                let bytes = fs::read(path).ok()?;
                if import {
                    let tmp = dir.join("reader.font.tmp");
                    fs::write(&tmp, &bytes).ok()?;
                    fs::rename(tmp, dir.join("reader.font")).ok()?;
                }
                Some(bytes)
            })
            .await
            .ok()
            .flatten()
        },
        |s, data| {
            s.error = data.is_none();
            s.settings.font = data;
        },
    );
}

pub(super) fn register_font(s: &mut State, tx: &mut Tx) {
    if let Some(bytes) = s.settings.font.take() {
        let name = tx.add_font(bytes).into_iter().next();
        if let Some(family) = &name {
            s.reader.model.settings.font = grimoire_reader::ReaderFont::Custom(family.clone());
        }
        if s.settings.prefs.custom_font != name {
            save(s, |p| p.custom_font = name.clone());
        }
        s.error = name.is_none();
    }
}

fn channel(s: &State) -> &'static str {
    effective_channel(
        s.settings.prefs.update_channel.as_deref(),
        grimoire_core::APP_VERSION,
    )
}
fn effective_channel(choice: Option<&str>, version: &str) -> &'static str {
    match choice {
        Some("stable") => "stable",
        Some("beta") => "beta",
        Some("alpha") => "alpha",
        _ => match semver::Version::parse(version)
            .ok()
            .as_ref()
            .map(|v| v.pre.as_str().split('.').next().unwrap_or_default())
        {
            Some("") => "stable",
            Some("rc" | "beta") => "beta",
            _ => "alpha",
        },
    }
}

pub(crate) fn show_offer(s: &mut State) {
    if let Some(offer) = &s.settings.offer {
        s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Available(
            offer.version().to_string(),
            grimoire_platform::updater::can_install(),
        )));
    }
}

pub(crate) fn manual_check(s: &mut State) {
    check_updates(s, channel(s), true);
}

fn check_updates(s: &mut State, name: &'static str, manual: bool) {
    use grimoire_platform::updater::{self, Channel};
    use semver::Version;
    let feed = match name {
        "stable" => Channel::Stable,
        "beta" => Channel::Beta,
        _ => Channel::Alpha,
    };
    let current = Version::parse(grimoire_core::APP_VERSION).expect("Cargo version");
    let skip = if manual {
        None
    } else {
        Version::parse(&s.settings.prefs.skipped_version).ok()
    };
    s.settings.checked = Some((s.startup.generation, name));
    s.settings.check_id += 1;
    let id = s.settings.check_id;
    if manual {
        s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Checking(name)));
    }
    s.background(async move{updater::check(feed,&current,skip.as_ref()).await},move |s,result|{
        if id!=s.settings.check_id || channel(s)!=name{return;}
        let failed=result.is_err();
        s.settings.offer=result.ok().flatten();
        if manual && matches!(s.modals.dialog,Some(Dialog::Updates(UpdateCheck::Checking(active))) if active==name){
            if s.settings.offer.is_some(){show_offer(s);}
            else{s.modals.dialog=Some(Dialog::Updates(if failed{UpdateCheck::Failed}else{UpdateCheck::Current(name)}));}
        }
    });
}

impl Settings {
    pub(super) fn cancel_download(&mut self) {
        if let Some(transfer) = self.transfer.take() {
            transfer.abort();
        }
    }

    fn begin_download(&mut self) -> u64 {
        self.cancel_download();
        self.download_id += 1;
        self.download_id
    }
}

fn download_active(s: &State, generation: u64, id: u64) -> bool {
    generation == s.startup.generation
        && matches!(s.modals.dialog, Some(Dialog::Updates(UpdateCheck::Downloading(active))) if active == id)
}

pub(super) fn download(s: &mut State) {
    if !grimoire_platform::updater::can_install() || s.browser_active {
        s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Failed));
        return;
    }
    // Keep the offer available on failure or cancellation. A retry gets its
    // own identity so a late completion cannot install a dismissed download.
    let Some(offer) = s.settings.offer.clone() else {
        return;
    };
    let Some(engine) = &s.engine else {
        return;
    };
    let ui = engine.handle.clone();
    let generation = s.startup.generation;
    let id = s.settings.begin_download();
    s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Downloading(id)));
    let transfer = engine.runtime.spawn(async move {
        let result = offer.download(|_, _| {}).await;
        ui.update(move |s, tx| {
            if !download_active(s, generation, id) {
                return;
            }
            match result {
                Ok(file) if !s.browser_active && grimoire_platform::updater::can_install() => {
                    *s.install.lock().unwrap() = Some(file);
                    tx.quit();
                }
                _ => s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Failed)),
            }
        });
    });
    s.settings.transfer = Some(transfer.abort_handle());
}
fn populate(section: &mut Section, tab: Tab, s: &State, m: &ReaderState) {
    let p = &s.settings.prefs;
    match tab {
        Tab::Account => {
            if let Some(a) = &m.cloud {
                account(section, m, a)
            }
        }
        Tab::Appearance => appearance(section, s, m, false),
        Tab::Reader => reader(section, m, p),
        Tab::ReadAloud => read_aloud(section, &s.settings),
        Tab::Library => {
            library(section, m);
            let unavailable = p.close_to_tray
                && (s.tray.is_none()
                    || s.tray.as_ref().and_then(|t| t.host_shown()) == Some(false));
            if unavailable {
                section.switch(
                    "settings.tray",
                    "settings.trayUnavailable",
                    p.close_to_tray,
                    |s| save(s, |p| p.close_to_tray = !p.close_to_tray),
                );
            } else {
                section.switch_hint(
                    "settings.tray",
                    "settings.trayHint",
                    p.close_to_tray,
                    |s| save(s, |p| p.close_to_tray = !p.close_to_tray),
                );
            }
        }
        Tab::Backup => backup(section, m),
        Tab::Privacy => privacy(section, m, s),
        Tab::Github => github_view(section, &s.settings.github, m.offline),
        Tab::Network => network(section, s, m),
        Tab::Storage => storage(section, s),
        Tab::Tours => tours(section, p),
        Tab::About => about(section, s, p, m),
    }
}

fn scene(s: &mut State, tab: Tab, paused: bool, locale: &str) {
    s.scene(locale, false);
    s.route = Route::Settings(tab);
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.view = ViewName::Settings;
    m.appearance.color_theme = ColorTheme::Ocean;
    m.hidden_shelf_pin_configured = paused;
    m.reader_settings.font_size = 18;
    m.reader_settings.line_height_times10 = 16;
    m.reader_settings.paragraph_spacing = 12;
    m.cloud = Some(CloudAccountState {
        email: Some("reader@example.org".into()),
        name: Some("Alex Rivera".into()),
        sync_status: if paused {
            SyncStatus::Failed
        } else {
            SyncStatus::Synced
        },
        sync_error: paused.then(|| "QUOTA_EXCEEDED".into()),
        sync_pause: paused.then_some(CloudPause::PlanEnded),
        last_synced_at: Some(1798540200000),
        extension_sync_available: Some(true),
        sync_extensions_enabled: Some(false),
        book_locker: Some(BookLockerState {
            enabled: Some(true),
            book_bytes: Some(326 * 1024 * 1024),
            limit_bytes: Some(1024 * 1024 * 1024),
            source_book_files: Some(!paused),
            auto_upload_source_books: Some(!paused),
            ..Default::default()
        }),
        ..Default::default()
    });
}
#[cfg(test)]
pub(super) fn hardening_scene(s: &mut State, tab: Tab, locale: &str) {
    scene(s, tab, true, locale);
    s.settings.prefs.cloud_speech = true;
    s.settings.privacy = Some(Privacy {
        configured: true,
        analytics: false,
        crashes: false,
        reports: vec![],
    });
}
pub(crate) fn paused_scene(s: &mut State) {
    scene(s, Tab::Account, true, "en")
}
pub(crate) fn locker_scene(s: &mut State) {
    scene(s, Tab::Account, false, "en")
}
pub(crate) fn palettes_scene(s: &mut State) {
    scene(s, Tab::Appearance, false, "en");
    s.settings.languages_open = true
}
pub(crate) fn arabic_scene(s: &mut State) {
    scene(s, Tab::Appearance, false, "ar")
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::Env;

    #[test]
    fn privacy_reports_render_one_group_with_unique_rows() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            hardening_scene(s, Tab::Privacy, "en");
            s.settings.privacy = Some(Privacy {
                configured: true,
                crashes: false,
                analytics: false,
                reports: vec!["First crash\nThread main".into(), "Second crash\nThread ui".into()],
            });
        });
        rt.frame(0.);
        let groups = rt
            .elements()
            .iter()
            .filter(|e| e.key.as_deref() == Some("settings-privacy.reports"))
            .count();
        assert_eq!(groups, 1);
        assert!(rt.find("privacy-report-1").is_some());
        assert!(rt.find("privacy-copy-1").is_some());
        assert!(rt.find("privacy-save-1").is_some());
        assert!(rt.find("privacy-report-0").is_some());
    }

    #[test]
    fn cloud_voice_ids_stay_out_of_display_labels() {
        let mut settings = Settings::default();
        settings.prefs.cloud_voice = Some("opaque-id".into());
        assert_eq!(settings.cloud_voice_label(), "ElevenLabs");
        settings
            .cloud_voices
            .push(("opaque-id".into(), "Named voice".into()));
        assert_eq!(settings.cloud_voice_label(), "Named voice");
    }

    #[test]
    fn backup_notices_never_display_paths_or_exception_text() {
        for notice in [
            "Backup failed: /private/sample",
            "Preview: IOException",
            "Restore: EngineError",
        ] {
            assert_eq!(backup_status(notice), "errors.actionFailed");
        }
        assert_eq!(backup_status("Writing private.gz…"), "backup.backingUp");
        assert_eq!(
            backup_status("Restored 2 novels. private.gz"),
            "common.done"
        );
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, Tab::Backup, false, "en");
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.backup_notice = Some("Preview: EngineError".into());
            m.last_auto_backup = Some(grimoire_core::AutoBackupStatus {
                message: "IOException".into(),
                ..Default::default()
            });
        });
        rt.frame(0.);
        let texts = rt
            .elements()
            .into_iter()
            .filter_map(|e| e.text)
            .collect::<Vec<_>>()
            .join(" ");
        assert!(!texts.contains("IOException") && !texts.contains("EngineError"));
        assert_eq!(
            texts
                .matches(&rt.state.i18n.t("errors.actionFailed"))
                .count(),
            2
        );
    }

    #[test]
    fn legacy_proxy_placeholder_is_ignored_and_unset_values_stay_downgrade_safe() {
        let mut p =
            DesktopPreferences::decode(br#"{"systemProxy":false,"language":"ar"}"#).unwrap();
        assert_eq!(network_options(&p)["systemProxy"], true);
        let encoded: serde_json::Value = serde_json::from_slice(&p.encode().unwrap()).unwrap();
        assert_eq!(encoded["language"], "ar");
        assert!(encoded.get("systemProxy").is_none());
        assert!(encoded.get("sourceSystemProxy").is_none());
        p.system_proxy = Some(false);
        let restored = DesktopPreferences::decode(&p.encode().unwrap()).unwrap();
        assert_eq!(network_options(&restored)["systemProxy"], false);
    }

    #[test]
    fn reader_and_network_payloads_are_scoped_and_restore_their_controls() {
        let p = DesktopPreferences {
            margins: Some(28),
            paginated: true,
            cloud_speech: true,
            rate: Some(12),
            doh: true,
            system_proxy: Some(false),
            timeout_seconds: Some(20),
            user_agent: "TestReader".into(),
            ..Default::default()
        };
        let options = reader_options(&p);
        assert!(options.get("userAgent").is_none());
        let mut restored = DesktopPreferences::default();
        restore_reader_options(&mut restored, &options);
        assert!(restored.paginated && restored.cloud_speech);
        assert_eq!(restored.margins, Some(28));
        assert_eq!(restored.rate, Some(12));
        assert_eq!(
            serde_json::to_value(Command::SetNetworkSettings(network_options(&p))).unwrap(),
            serde_json::json!({"method":"setNetworkSettings","params":{"userAgent":"TestReader","timeoutSeconds":20,"doh":true,"systemProxy":false}})
        );
    }

    #[tokio::test]
    async fn close_and_retry_abort_the_running_transfer() {
        let mut s = State::default();
        for retry in [false, true] {
            let task = tokio::spawn(std::future::pending::<()>());
            s.settings.transfer = Some(task.abort_handle());
            if retry {
                s.settings.begin_download();
            } else {
                modals::close(&mut s);
            }
            assert!(task.await.unwrap_err().is_cancelled());
        }
    }

    #[test]
    fn dismissed_update_cannot_complete_a_retry() {
        let mut s = State::default();
        let generation = s.startup.generation;
        let first = s.settings.begin_download();
        s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Downloading(first)));
        assert!(download_active(&s, generation, first));
        s.modals.dialog = None;
        assert!(!download_active(&s, generation, first));
        let retry = s.settings.begin_download();
        s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Downloading(retry)));
        assert!(!download_active(&s, generation, first));
        assert!(download_active(&s, generation, retry));
        assert!(!download_active(&s, generation + 1, retry));
    }

    #[test]
    fn restart_releases_requests_whose_callbacks_were_dropped() {
        let mut settings = Settings {
            saving_privacy: true,
            provider_busy: true,
            importing_updates: true,
            loaded_generation: Some(1),
            ..Default::default()
        };
        settings.reset_requests();
        assert!(!settings.saving_privacy && !settings.provider_busy && !settings.importing_updates);
        assert!(settings.loaded_generation.is_none());
    }

    #[test]
    fn update_channel_tracks_build_unless_explicit() {
        let old = || {
            serde_json::from_value(
                serde_json::json!({"updateChannel":"beta","skippedUpdateVersion":"0.1.0-beta.7"}),
            )
            .unwrap()
        };
        let mut prefs = DesktopPreferences::default();
        inherit_updates(&mut prefs, old());
        assert_eq!(prefs.update_channel.as_deref(), Some("beta"));
        assert_eq!(prefs.skipped_version, "0.1.0-beta.7");
        prefs.update_channel = Some("stable".into());
        inherit_updates(&mut prefs, old());
        assert_eq!(prefs.update_channel.as_deref(), Some("stable"));
        for (version, channel) in [
            ("1.0.0", "stable"),
            ("1.0.0-beta.5", "beta"),
            ("1.0.0-rc.1", "beta"),
            ("1.0.0-alpha.4", "alpha"),
        ] {
            assert_eq!(effective_channel(None, version), channel);
            assert_eq!(effective_channel(Some("alpha"), version), "alpha");
        }
    }
    #[test]
    fn patches_do_not_replay_an_unrelated_edit() {
        let base = grimoire_core::DesktopReaderSettings::default();
        let mut a = base.clone();
        let mut b = base.clone();
        a.font_size = 28;
        b.line_height_times10 = 18;
        assert_eq!(changes(&base, &a), serde_json::json!({"fontSize":28}));
        assert_eq!(
            changes(&base, &b),
            serde_json::json!({"lineHeightTimes10":18})
        );
    }
    #[test]
    fn github_quota_has_its_own_localized_label() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, Tab::Github, false, "en");
            s.settings.github = GithubStatus {
                status: "connected".into(),
                quota: Some("2 / 10".into()),
                ..Default::default()
            };
        });
        rt.frame(0.);
        for key in ["github.hint", "github.quota"] {
            let value = rt.state.i18n.t(key);
            assert_eq!(
                rt.elements()
                    .iter()
                    .filter(|e| e.text.as_ref() == Some(&value))
                    .count(),
                1
            );
        }
    }

    #[test]
    fn quota_is_optional_and_source_entitlement_does_not_require_a_limit() {
        for limit in [None, Some(0)] {
            assert!(auto_visible(&BookLockerState {
                limit_bytes: limit,
                source_book_files: Some(true),
                ..Default::default()
            }));
        }
        for quota in [None, Some("1 / 10")] {
            let g: GithubStatus =
                serde_json::from_value(serde_json::json!({"status":"connected","quota":quota}))
                    .unwrap();
            assert_eq!(g.quota.as_deref(), quota);
        }
    }

    #[test]
    fn automatic_download_requires_a_locker_and_the_warning_requires_the_switch() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        for (available, on, full) in [
            (None, true, true),
            (Some(true), true, false),
            (Some(true), false, true),
            (Some(false), true, true),
        ] {
            rt.update(move |s, _| {
                locker_scene(s);
                let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
                let locker = m.cloud.as_mut().unwrap().book_locker.as_mut().unwrap();
                locker.enabled = available;
                locker.auto_download_book_locker = Some(on);
                locker.auto_download_low_space = Some(full);
            });
            rt.frame(0.);
            assert_eq!(rt.find("settings-bookLocker.autoDownload").is_some(), available != Some(false));
            let message = rt.state.i18n.t("bookLocker.lowSpace");
            assert_eq!(
                rt.elements().iter().any(|e| e.text.as_ref() == Some(&message)),
                full && on && available != Some(false)
            );
        }
        assert_eq!(
            serde_json::to_value(Command::SetAutoDownloadBookLocker { enabled: false }).unwrap(),
            serde_json::json!({"method":"setAutoDownloadBookLocker","params":{"enabled":false}})
        );
    }

    #[test]
    fn automatic_upload_search_uses_visible_rows_even_after_entitlement_loss() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        for (eligible, on) in [(false, false), (true, false), (true, true), (false, true)] {
            rt.update(move |s, _| {
                locker_scene(s);
                let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
                let locker = m.cloud.as_mut().unwrap().book_locker.as_mut().unwrap();
                locker.source_book_files = Some(eligible);
                locker.auto_upload_source_books = Some(on);
                locker.limit_bytes = Some(0);
                s.route = Route::Settings(Tab::Privacy);
                s.settings.search = TextEdit::new("SAVE books from sources automatically");
            });
            rt.frame(0.);
            assert_eq!(rt.find("settings-tab-Account").is_some(), eligible || on);
            assert_eq!(
                rt.find("settings-bookLocker.automatic").is_some(),
                eligible || on
            );
            assert!(rt.find("settings-extSync.title").is_none());
        }
    }

    #[test]
    fn pause_requires_an_online_failed_quota_sync() {
        for reason in [
            CloudPause::Device,
            CloudPause::PlanEnded,
            CloudPause::Unknown,
        ] {
            let mut a = CloudAccountState {
                email: Some("reader@example.org".into()),
                sync_error: Some("QUOTA_EXCEEDED".into()),
                sync_status: SyncStatus::Failed,
                sync_pause: Some(reason),
                ..Default::default()
            };
            assert_eq!(pause(&a, false), Some(reason));
            assert_eq!(pause(&a, true), None);
            a.account_mismatch = Some(Default::default());
            assert_eq!(pause(&a, false), None);
            a.account_mismatch = None;
            a.sync_status = SyncStatus::Synced;
            assert_eq!(pause(&a, false), None);
        }
    }

    #[test]
    fn appearance_uses_every_catalog_and_mirrors_immediately() {
        assert_eq!(LANGUAGES.map(|v| v.0), I18n::available_locales());
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| palettes_scene(s));
        rt.frame(0.);
        assert!(!rt.state.settings.prefs.show_novel_updates);
        for (_, key, _, _) in PALETTES {
            assert!(rt.find(key).is_some(), "{key}")
        }
        for (key, _) in LANGUAGES {
            assert!(
                rt.find(&format!("app-language-option-{key}")).is_some(),
                "{key}"
            )
        }
        rt.click("app-language-option-ar");
        rt.frame(0.);
        assert!(rt.state.i18n.is_rtl());
        assert!(
            rt.find("settings-rail").unwrap().0 > rt.find("settings-pane-Appearance").unwrap().0
        );
    }

    #[test]
    fn all_settings_tabs_mount_and_keep_their_route() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), Env::new(true, 1.));
        rt.update(|s, _| locker_scene(s));
        for (tab, _, _) in TABS {
            rt.click(&format!("settings-tab-{tab:?}"));
            rt.frame(0.);
            assert_eq!(rt.state.route, Route::Settings(tab));
            assert!(rt.find(&format!("settings-pane-{tab:?}")).is_some());
        }
    }

    #[test]
    fn settings_wire_names_match_the_daemon() {
        assert_eq!(
            serde_json::to_value(Command::SetAutoUploadSourceBooks { enabled: false }).unwrap(),
            serde_json::json!({"method":"setAutoUploadSourceBooks","params":{"enabled":false}})
        );
        assert_eq!(
            serde_json::to_value(Command::AnswerExtensionSyncUpgrade {
                prompt_id: "opaque".into(),
                enabled: false
            })
            .unwrap(),
            serde_json::json!({"method":"answerExtensionSyncUpgrade","params":{"promptId":"opaque","enabled":false}})
        );
        assert_eq!(
            clock_time(rune::LocalTime::at_offset(0, 0)),
            "1970-01-01 00:00"
        );
        assert_eq!(
            clock_time(rune::LocalTime::at_offset(1709164800000, 0)),
            "2024-02-29 00:00"
        );
        // On a clock ahead of UTC, and on one behind it, across a date line.
        assert_eq!(
            clock_time(rune::LocalTime::at_offset(1709164800000, 2 * 3600)),
            "2024-02-29 02:00"
        );
        assert_eq!(
            clock_time(rune::LocalTime::at_offset(1709164800000, -5 * 3600 - 1800)),
            "2024-02-28 18:30"
        );
        assert!(!timestamp(1709164800000).contains("UTC"));
    }
}
