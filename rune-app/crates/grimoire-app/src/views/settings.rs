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
use grimoire_theme::{BODY, Colors, META, TITLE, Theme, components::*, icons};
use rune::{Color, El, Icon, ScrollSpec, TextEdit, Tx, col, el, icon, row, text, text_input};
use std::{
    fs,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

#[derive(Default)]
pub struct Settings {
    pub prefs: DesktopPreferences,
    pub(crate) offer: Option<grimoire_platform::updater::Update>,
    checked: Option<(u64, &'static str)>,
    check_id: u64,
    font: Option<Vec<u8>>,
    pub search: TextEdit,
    directory: Option<PathBuf>,
    loaded_generation: Option<u64>,
    user_agent: TextEdit,
    github: GithubStatus,
    github_request: u64,
    storage: Option<Storage>,
    voices: Vec<String>,
    pub(crate) languages_open: bool,
}

pub(crate) fn receive(s: &mut State) {
    let Some(dir) = s.startup.data_dir.as_ref().map(PathBuf::from) else {
        return;
    };
    if s.settings.directory.as_ref() != Some(&dir) {
        let prefs = fs::read(dir.join("desktop-preferences.json"))
            .ok()
            .and_then(|data| DesktopPreferences::decode(&data).ok())
            .unwrap_or_default();
        if let Some(lang) = &prefs.language {
            s.i18n.set_locale(lang)
        }
        s.settings = Settings {
            user_agent: TextEdit::new(&prefs.user_agent),
            directory: Some(dir.clone()),
            prefs,
            ..Default::default()
        };
        if s.settings.prefs.custom_font.is_some() {
            load_font(s, dir.join("reader.font"), false);
        }
    }
    let channel = channel(s);
    if s.engine.is_some()
        && s.settings.checked != Some((s.startup.generation, channel))
        && s.startup.state.as_ref().is_some_and(|m| !m.offline)
    {
        check_updates(s, channel, false);
    }
    // A search can land directly on these rows without a tab click. Defer
    // system voice discovery and the directory walk until Settings opens.
    if !matches!(s.route, Route::Settings(_))
        || s.settings.loaded_generation == Some(s.startup.generation)
    {
        return;
    }
    s.settings.loaded_generation = Some(s.startup.generation);
    github(s, "githubStatus");
    refresh_storage(s);
    s.background(
        async {
            tokio::task::spawn_blocking(system_voices)
                .await
                .unwrap_or_default()
        },
        |s, voices| s.settings.voices = voices,
    );
}

pub(super) fn save(s: &mut State, change: impl FnOnce(&mut DesktopPreferences)) {
    let languages = s.settings.prefs.content_languages.clone();
    change(&mut s.settings.prefs);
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
    (Tab::Account, "cloud.title", &CLOUD),
    (Tab::Appearance, "settings.appearance", &PALETTE),
    (Tab::Reader, "settings.readerDefaults", &BOOK),
    (Tab::ReadAloud, "readAloud.title", &AUDIO),
    (Tab::Library, "settings.libraryUpdates", &icons::UPDATES),
    (Tab::Backup, "backup.title", &icons::DOWNLOADS),
    (Tab::Privacy, "privacy.title", &LOCK),
    (Tab::Github, "github.title", &CODE),
    (Tab::Network, "settings.network", &icons::BROWSE),
    (Tab::Storage, "settings.dataStorage", &DISK),
    (Tab::Tours, "tours.section", &HELP),
    (Tab::About, "settings.about", &INFO),
];

macro_rules! glyph {
    ($name:ident,$path:literal) => {
        pub(super) static $name:Icon=Icon{name:stringify!($name),view:24.,body:concat!(
        r#"<path fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" d=""#,
        $path,r#""/>"#)};
    };
}
glyph!(
    CLOUD,
    "M6 19a5 5 0 0 1-1-10 7 7 0 0 1 13.5 1A4.5 4.5 0 0 1 18 19Z"
);
glyph!(LOCK, "M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3m-4 4v3");
glyph!(
    PALETTE,
    "M12 3a9 9 0 1 0 0 18c5 0-1-6 4-6 9 0 5-12-4-12zM7 12v.1m2-4v.1m4-1v.1m4 3v.1"
);
glyph!(CODE, "M7 6l-5 6 5 6m10-12 5 6-5 6M14 4l-4 16");
glyph!(AUDIO, "M3 10v4m4-8v12m5-15v18m5-15v12m4-8v4");
glyph!(BOOK, "M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14");
glyph!(DISK, "M3 14l3-9h12l3 9v5H3zM3 14h18m-4 2.5h.1");
glyph!(INFO, "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 11v5m0-9v.3");
glyph!(
    HELP,
    "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M9 9a3 3 0 1 1 5 2.5L12 13v1m0 3v.1"
);

pub(super) fn view(s: &State, m: &ReaderState, t: &Theme, tab: Tab) -> El {
    let c = &t.colors;
    let i = &s.i18n;
    let search = SearchInput::field(&s.settings.search, &i.t("common.search"))
        .on_edit(|s: &mut State| &mut s.settings.search)
        .clear_button()
        .build(&t.kit)
        .key("settings-search");
    let query = s.settings.search.text.trim().to_lowercase();
    let current = if tab == Tab::Account && m.cloud.is_none() {
        Tab::Appearance
    } else {
        tab
    };
    let mut sections = Vec::new();
    for (id, key, glyph) in TABS {
        if id == Tab::Account && m.cloud.is_none() {
            continue;
        }
        let title = i.t(key);
        let mut rows = Rows {
            i,
            c,
            filter: if title.to_lowercase().contains(&query) {
                ""
            } else {
                &query
            },
            list: vec![],
        };
        if current == id || !query.is_empty() {
            populate(&mut rows, id, s, m);
            if rows.list.is_empty() && !query.is_empty() {
                continue;
            }
        }
        sections.push((id, key, glyph, title, rows.list));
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
        .w(221.)
        .h_full()
        .px(12.)
        .gap(3.)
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
        .px(24.)
        .pb(30.);
    if selected.is_none() {
        pane = pane.child(
            text(i.t("browse.noResults"))
                .font(TITLE)
                .color(c.text_secondary),
        )
    }
    for (id, key, glyph, title, items) in sections {
        let active = Some(id) == selected;
        let fg = if active { c.accent } else { c.text_secondary };
        rail = rail.child(
            row()
                .key(format!("settings-tab-{id:?}"))
                .w_full()
                .min_h(38.)
                .py(7.)
                .px(10.)
                .gap(10.)
                .center_y()
                .radius(7.)
                .fill(if active {
                    c.accent_soft
                } else {
                    Color::TRANSPARENT
                })
                .hover_fill(c.row_hover)
                .role("button")
                .a11y_selected(active)
                .label(title.clone())
                .focusable(true)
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
                .child(icon(glyph, 17.).color(fg))
                .child(
                    text(title.clone())
                        .font(BODY)
                        .grow(1.)
                        .min_w(0.)
                        .wrap()
                        .color(fg),
                ),
        );
        if active {
            pane = pane.child(
                col()
                    .key(key)
                    .w_full()
                    .max_w(790.)
                    .child(
                        text(title)
                            .font(grimoire_theme::DISPLAY)
                            .color(c.text_primary)
                            .wrap(),
                    )
                    .child(el().h(10.))
                    .children(items),
            );
        }
    }
    col()
        .grow(1.)
        .min_h(0.)
        .child(SectionHeader::build(c, i.t("settings.title"), search))
        .child(
            row()
                .grow(1.)
                .min_h(0.)
                .child(rail)
                .child(el().w(1.).h_full().fill(c.border_hairline))
                .child(pane),
        )
}

struct Rows<'a> {
    i: &'a I18n,
    c: &'a Colors,
    filter: &'a str,
    list: Vec<El>,
}
impl Rows<'_> {
    fn add(&mut self, key: &str, terms: &str, el: El) {
        if self.filter.is_empty() || terms.to_lowercase().contains(self.filter) {
            self.list.push(el.key(format!("settings-{key}")));
        }
    }
    fn item(&mut self, key: &str, title: String, detail: String, action: El) {
        let terms = format!(
            "{title} {detail} {}",
            action.label_ref().unwrap_or_default()
        );
        let mut labels = col()
            .grow(1.)
            .min_w(0.)
            .gap(2.)
            .child(text(title).font(BODY).color(self.c.text_primary).wrap());
        if !detail.is_empty() {
            labels = labels.child(text(detail).font(META).color(self.c.text_secondary).wrap())
        }
        self.add(
            key,
            &terms,
            col()
                .w_full()
                .child(
                    row()
                        .w_full()
                        .center_y()
                        .gap(12.)
                        .py(12.)
                        .child(labels)
                        .child(action),
                )
                .child(el().h(1.).w_full().fill(self.c.border_hairline)),
        );
    }
    fn setting(&mut self, key: &str, detail: &str, action: El) {
        self.item(key, self.i.t(key), self.i.t(detail), action);
    }
    fn switch(&mut self, key: &str, detail: &str, on: bool, f: impl Fn(&mut State) + 'static) {
        self.setting(key, detail, switch(self.c, self.i.t(key), on, f));
    }
    fn group(&mut self, key: &str, extra: &str, body: El) {
        let title = self.i.t(key);
        self.add(
            key,
            &format!("{title} {extra}"),
            col()
                .w_full()
                .py(12.)
                .gap(10.)
                .child(text(title).font(TITLE).color(self.c.text_primary).wrap())
                .child(body),
        );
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
        let button = |symbol: &str, delta: i64, id: &str| {
            let next = (value + delta).clamp(*range.start(), *range.end());
            ActionButton::Secondary
                .build(self.c, symbol.into(), move |s: &mut State| set(s, next))
                .key(id)
                .label(self.i.t_args(id, &[("name", &self.i.t(key))]))
                .disabled(value == next)
        };
        self.setting(
            key,
            "",
            row()
                .gap(4.)
                .center_y()
                .child(button("−", -step, "settings.decreaseNamed"))
                .child(
                    el().w(54.)
                        .center()
                        .child(text(label).color(self.c.text_primary).font(BODY)),
                )
                .child(button("+", step, "settings.increaseNamed")),
        );
    }
    fn choices<T: Copy + PartialEq + 'static>(
        &mut self,
        key: &str,
        values: &[(T, &str)],
        selected: T,
        set: impl Fn(&mut State, T) + Copy + 'static,
    ) {
        let mut options = row().w_full().flex_wrap().gap(6.);
        let mut terms = String::new();
        for &(value, label) in values {
            let title = self.i.t(label);
            terms.push_str(&format!(" {title}"));
            options = options.child(choice(self.c, label, title, value == selected, move |s| {
                set(s, value)
            }));
        }
        self.group(key, &terms, options);
    }
}

fn switch<M>(c: &Colors, label: String, on: bool, toggle: impl rune::IntoPressHandler<M>) -> El {
    el().key("switch")
        .role("switch")
        .checked(on)
        .label(label)
        .focusable(true)
        .on_press(toggle)
        .size(38., 22.)
        .radius(11.)
        .fill(if on { c.accent } else { c.text_muted })
        .child(
            el().size(16., 16.)
                .radius(8.)
                .fill(if on { c.accent_fg } else { c.bg_canvas })
                .absolute(if on { 19. } else { 3. }, 3.),
        )
}

fn choice(
    c: &Colors,
    key: &str,
    label: String,
    selected: bool,
    press: impl Fn(&mut State) + 'static,
) -> El {
    el().key(key.to_owned())
        .role("button")
        .a11y_selected(selected)
        .label(label.clone())
        .focusable(true)
        .on_press(move |s: &mut State, tx: &mut Tx| {
            // A direction switch must not animate both panes through each other.
            tx.instant();
            press(s);
        })
        .fill(if selected {
            c.accent_soft
        } else {
            c.bg_surface
        })
        .hover_fill(c.bg_surface_hover)
        .radius(7.)
        .px(13.)
        .py(8.)
        .center()
        .child(
            text(label)
                .font(BODY)
                .color(if selected { c.accent } else { c.text_primary })
                .wrap(),
        )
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
fn timestamp(ms: i64) -> String {
    let minutes = ms.div_euclid(60_000);
    let days = minutes.div_euclid(1440) + 719468;
    let era = days.div_euclid(146097);
    let d = days.rem_euclid(146097);
    let y = (d - d / 1460 + d / 36524 - d / 146096) / 365;
    let day = d - (365 * y + y / 4 - y / 100);
    let m = (5 * day + 2) / 153;
    let date = day - (153 * m + 2) / 5 + 1;
    let month = if m < 10 { m + 3 } else { m - 9 };
    let year = era * 400 + y + i64::from(month <= 2);
    format!(
        "{year:04}-{month:02}-{date:02} {:02}:{:02} UTC",
        minutes.div_euclid(60).rem_euclid(24),
        minutes.rem_euclid(60)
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

fn offers_locked(m: &ReaderState) -> bool {
    (m.has_hidden_shelves
        || m.hidden_shelf_pin_configured
        || m.categories.iter().any(|c| c.is_hidden))
        && !m.hidden_shelves_unlocked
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

fn alerts(rows: &mut Rows, a: &CloudAccountState, offline: bool, full: bool) {
    let i = rows.i;
    let c = rows.c;
    let mut show = |key: &str, detail: String, notice: bool| {
        let title = i.t(key);
        let terms = format!("{title} {detail}");
        let mut panel = col()
            .w_full()
            .radius(8.)
            .padding(12.)
            .gap(3.)
            .role(if notice { "status" } else { "alert" })
            .fill(if notice { c.bg_surface } else { c.danger_soft })
            .child(
                text(title)
                    .font(TITLE)
                    .color(if notice { c.text_primary } else { c.danger })
                    .wrap(),
            );
        if !detail.is_empty() {
            panel = panel.child(text(detail).font(BODY).color(c.text_secondary).wrap())
        }
        rows.add(key, &terms, panel);
    };
    if let Some(err) = a.error.as_deref() {
        let key = match err {
            "expired" => "cloud.expired",
            "disconnected" => "cloud.refused",
            "offline" => "nav.offline",
            "browser" => "cloud.browser",
            "storage" => "cloud.storage",
            "restore" => "cloud.restore",
            "clear" => "cloud.clear",
            "timeout" | "invalid_grant" => "cloud.restart",
            "access_denied" => "cloud.denied",
            "rate_limited" => "cloud.limited",
            "unavailable" => "cloud.unavailable",
            _ => "cloud.failed",
        };
        show(key, String::new(), err == "disconnected");
        if err == "disconnected" {
            return;
        }
    }
    if a.loading || a.signing_in {
        return;
    }
    if a.sync_error.as_deref() == Some("ACCOUNT_DELETING") {
        show("cloud.deleting", String::new(), false);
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
        show(key, i.t(body), false);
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
                    show("cloud.deviceLimit", i.t("cloud.deviceLimitBody"), false)
                }
                Some("book_storage") => storage_full = true,
                _ => show("cloud.quota", String::new(), false),
            },
            Some("SIGNED_OUT") => show("cloud.refused", String::new(), false),
            Some("ACCOUNT_UNAVAILABLE") => show("cloud.accountUnavailable", String::new(), false),
            Some("ACCOUNT_NOT_PROVISIONED") => show("cloud.provisioning", String::new(), false),
            _ => {
                if let Some(ms) = a.sync_held_until {
                    let (title, detail) = if a.sync_held_all == Some(true) {
                        ("cloud.heldAllTitle", "cloud.heldAllBody")
                    } else {
                        ("cloud.heldTitle", "cloud.heldBody")
                    };
                    show(title, i.t_args(detail, &[("time", &timestamp(ms))]), true);
                } else if failed {
                    show("cloud.syncFailed", String::new(), false)
                }
            }
        }
        if !failed && let Some(n) = a.rejected.filter(|n| *n > 0) {
            show(
                &i.t_args("cloud.rejected", &[("count", &n.to_string())]),
                String::new(),
                false,
            );
        }
    }
    if storage_full {
        show("bookLocker.full", i.t("bookLocker.fullHint"), false)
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

fn account(rows: &mut Rows, m: &ReaderState, a: &CloudAccountState) {
    let i = rows.i;
    let c = rows.c;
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
    alerts(rows, a, m.offline, full);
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
        let mut labels = col().min_w(140.).grow(1.).gap(2.).child(
            text(name.unwrap_or(email).clone())
                .font(TITLE)
                .color(c.text_primary)
                .wrap(),
        );
        if name.is_some() {
            labels = labels.child(
                text(email.clone())
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
            )
        }
        rows.add(
            "account",
            &terms,
            col()
                .w_full()
                .child(
                    row()
                        .w_full()
                        .flex_wrap()
                        .gap(8.)
                        .center_y()
                        .py(12.)
                        .child(labels)
                        .child(
                            link(c, manage, "https://cloud.grimoireapp.org", primary)
                                .key("manage-account"),
                        )
                        .child(
                            ActionButton::Secondary
                                .build(c, out, |s: &mut State| s.send(Command::SignOutCloud))
                                .key("sign-out"),
                        ),
                )
                .child(el().h(1.).fill(c.border_hairline)),
        );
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
        rows.item(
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
                rows.add(
                    "locker",
                    &terms,
                    col()
                        .w_full()
                        .py(9.)
                        .gap(6.)
                        .child(
                            row()
                                .w_full()
                                .center_y()
                                .gap(10.)
                                .child(text(title).grow(1.).font(BODY).color(c.text_primary).wrap())
                                .child(text(usage).font(META).color(c.text_secondary)),
                        )
                        .child(
                            row()
                                .w_full()
                                .h(5.)
                                .radius(3.)
                                .fill(c.bg_surface_hover)
                                .child(el().grow(fraction).h(5.).radius(3.).fill(c.accent))
                                .child(el().grow(1. - fraction)),
                        )
                        .child(
                            text(manage.clone())
                                .font(META)
                                .color(c.accent)
                                .wrap()
                                .role("link")
                                .label(manage)
                                .focusable(true)
                                .on_press(|s: &mut State, tx: &mut Tx| {
                                    s.error = tx
                                        .open_url("https://cloud.grimoireapp.org/account")
                                        .is_err()
                                }),
                        ),
                );
            }
            if auto_visible(l) {
                let on = l.auto_upload_source_books == Some(true);
                rows.switch(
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
        }
        if extensions {
            let on = a.sync_extensions_enabled.unwrap_or(false);
            let mut hint = i.t("extSync.privacy");
            if offers_locked(m) {
                hint.push_str(&format!("\n{}", i.t("extSync.locked")))
            }
            rows.item(
                "extSync.title",
                i.t("extSync.title"),
                hint,
                switch(c, i.t("extSync.title"), on, move |s: &mut State| {
                    s.send(Command::SetSyncExtensionsEnabled { enabled: !on })
                })
                .disabled(a.extension_sync_upgrade_prompt == Some(true)),
            );
        }
    } else {
        rows.item(
            "sign-in",
            i.t("cloud.signIn"),
            if a.error.as_deref() == Some("disconnected") {
                String::new()
            } else {
                status(i, a, m.offline)
            },
            sign_in(i, c, a, m.offline),
        );
    }
    let mut list = col().w_full().gap(7.);
    let mut terms = String::new();
    for (key, glyph) in [
        ("cloud.syncLibrary", &icons::LIBRARY),
        ("cloud.syncPin", &LOCK),
        ("cloud.syncReading", &BOOK),
        ("cloud.syncHistory", &icons::HISTORY),
        ("cloud.syncExtensions", &icons::EXTENSIONS),
        ("cloud.syncLocker", &CLOUD),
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
                .child(icon(glyph, 16.).color(c.text_muted))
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
    rows.group("cloud.whatSyncs", &terms, list);
}

const LANGUAGES: [(&str, &str); 19] = [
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
                        .build(c, format!("{label}   ▾"), |s: &mut State| {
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
        list = list.child(choice(
            c,
            "all",
            i.t("onboarding.allLanguages"),
            s.settings.prefs.content_languages.is_empty(),
            |s| save(s, |p| p.content_languages.clear()),
        ));
    }
    for (code, name) in LANGUAGES {
        let on = if content {
            s.settings.prefs.content_languages.iter().any(|v| v == code)
        } else {
            i.locale() == code
        };
        list = list.child(choice(c, code, name.into(), on, move |s| {
            if content {
                save(s, |p| {
                    if on {
                        p.content_languages.retain(|v| v != code)
                    } else {
                        p.content_languages.push(code.into())
                    }
                });
            } else {
                s.i18n.set_locale(code);
                s.settings.languages_open = false;
                save(s, |p| p.language = Some(code.into()));
            }
        }));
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

fn appearance(r: &mut Rows, s: &State, m: &ReaderState, onboarding: bool) {
    let i = r.i;
    let c = r.c;
    r.choices(
        "onboarding.theme",
        &[
            (ThemeMode::System, "theme.system"),
            (ThemeMode::Light, "theme.light"),
            (ThemeMode::Dark, "theme.dark"),
        ],
        m.appearance.theme_mode,
        |s, theme_mode| s.send(Command::SetThemeMode { theme_mode }),
    );
    r.switch("settings.pureBlack", "", s.settings.prefs.pure_black, |s| {
        save(s, |p| p.pure_black = !p.pure_black)
    });
    let mut grid = row().w_full().flex_wrap().gap(6.);
    let mut terms = String::new();
    for (color_theme, key, light, dark) in PALETTES {
        let selected = m.appearance.color_theme == color_theme;
        let label = i.t(key);
        terms.push_str(&format!(" {label}"));
        let colors = if c.bg_canvas.luminance() < 0.5 {
            dark
        } else {
            light
        };
        grid = grid.child(
            col()
                .key(key)
                .w(92.)
                .py(12.)
                .items_center()
                .gap(9.)
                .radius(9.)
                .role("button")
                .a11y_selected(selected)
                .label(label.clone())
                .focusable(true)
                .on_press(move |s: &mut State| s.send(Command::SetColorTheme { color_theme }))
                .fill(if selected {
                    c.accent_soft
                } else {
                    c.bg_surface
                })
                .hover_fill(c.bg_surface_hover)
                .child(row().gap(2.).children(
                    colors.map(|rgb| el().size(18., 18.).radius(9.).fill(Color::srgb(rgb))),
                ))
                .child(
                    text(label)
                        .font(META)
                        .color(if selected { c.accent } else { c.text_primary })
                        .wrap(),
                ),
        );
    }
    r.group("settings.colorPalette", &terms, grid);
    if !onboarding {
        let term = format!(
            "{} {}",
            i.t("settings.appLanguage"),
            LANGUAGES.map(|(_, n)| n).join(" ")
        );
        r.add("language", &term, languages(s, c, false).py(12.));
        r.switch(
            "settings.showNovelUpdates",
            "settings.showNovelUpdatesHint",
            s.settings.prefs.show_novel_updates,
            |s| save(s, |p| p.show_novel_updates = !p.show_novel_updates),
        );
    }
}

pub(super) fn welcome_appearance(s: &State, m: &ReaderState, t: &Theme) -> El {
    let mut rows = Rows {
        i: &s.i18n,
        c: &t.colors,
        filter: "",
        list: vec![],
    };
    appearance(&mut rows, s, m, true);
    col().w_full().children(rows.list)
}

fn reader(r: &mut Rows, m: &ReaderState, p: &DesktopPreferences) {
    let d = &m.reader_settings;
    // Resolve the rest of the preferences at the time of the event.
    fn update(s: &mut State, patch: impl FnOnce(&mut grimoire_core::DesktopReaderSettings)) {
        if let Some(m) = &s.startup.state {
            let mut settings = m.reader_settings.clone();
            patch(&mut settings);
            s.send(Command::SetReaderSettings(settings));
        }
    }
    r.choices(
        "settings.readerTheme",
        &[
            (None, "settings.auto"),
            (Some(ReaderColorTheme::Light), "settings.readerLight"),
            (Some(ReaderColorTheme::Sepia), "settings.readerSepia"),
            (Some(ReaderColorTheme::Dark), "settings.readerDark"),
            (Some(ReaderColorTheme::Black), "settings.readerBlack"),
        ],
        d.color_theme,
        |s, v| update(s, |d| d.color_theme = v),
    );
    r.choices(
        "settings.typeface",
        &[
            (ReaderFont::Default, "settings.fontSans"),
            (ReaderFont::Serif, "settings.fontSerif"),
            (ReaderFont::Monospace, "settings.fontMono"),
        ],
        d.font,
        |s, v| {
            save(s, |p| p.custom_font = None);
            update(s, |d| d.font = v)
        },
    );
    r.item(
        "custom-font",
        r.i.t("settings.typeface"),
        p.custom_font.clone().unwrap_or_default(),
        ActionButton::Secondary
            .build(r.c, r.i.t("library.import"), |s: &mut State| {
                if let Some(path) = grimoire_platform::desktop::pick_font() {
                    load_font(s, path, true);
                }
            })
            .key("import-font"),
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
    r.choices("settings.readingWidth", &widths, selected, |s, v| {
        save(s, |p| p.reader_width = Some(v.into()))
    });
    r.choices(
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
    r.step(
        "settings.fontSize",
        format!("{} px", d.font_size),
        d.font_size,
        12..=32,
        1,
        |s, v| update(s, |d| d.font_size = v),
    );
    r.step(
        "settings.lineHeight",
        format!("{:.1}", d.line_height_times10 as f32 / 10.),
        d.line_height_times10,
        10..=30,
        1,
        |s, v| update(s, |d| d.line_height_times10 = v),
    );
    r.step(
        "settings.paragraphSpacing",
        format!("{} px", d.paragraph_spacing),
        d.paragraph_spacing,
        0..=32,
        2,
        |s, v| update(s, |d| d.paragraph_spacing = v),
    );
    let margin = p.margins.unwrap_or(24);
    r.step(
        "Margins",
        format!("{margin} px"),
        margin,
        0..=96,
        4,
        |s, v| save(s, |p| p.margins = Some(v)),
    );
    r.choices(
        "Reading mode",
        &[(false, "Scroll"), (true, "Paginated")],
        p.paginated,
        |s, v| save(s, |p| p.paginated = v),
    );
    r.switch("Keep screen on", "", p.keep_screen_on, |s| {
        save(s, |p| p.keep_screen_on = !p.keep_screen_on)
    });
    r.switch("Hide reader controls", "", p.hide_chrome, |s| {
        save(s, |p| p.hide_chrome = !p.hide_chrome)
    });
    r.choices(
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
        MarkAsReadStrategy::Percent => r.step(
            "settings.readThreshold",
            format!("{}%", d.mark_as_read_threshold),
            d.mark_as_read_threshold,
            50..=100,
            5,
            |s, v| update(s, |d| d.mark_as_read_threshold = v),
        ),
        MarkAsReadStrategy::ParagraphsFromEnd => r.step(
            "settings.paragraphsFromEnd",
            d.mark_as_read_paragraphs_from_end.to_string(),
            d.mark_as_read_paragraphs_from_end,
            0..=20,
            1,
            |s, v| update(s, |d| d.mark_as_read_paragraphs_from_end = v),
        ),
        _ => {}
    }
    r.switch(
        "settings.hideImages",
        "settings.hideImagesHint",
        d.hide_inline_images,
        |s| update(s, |d| d.hide_inline_images = !d.hide_inline_images),
    );
    r.switch(
        "settings.shimmer",
        "settings.shimmerHint",
        d.grimoire_easter_egg,
        |s| update(s, |d| d.grimoire_easter_egg = !d.grimoire_easter_egg),
    );
}

fn system_voices() -> Vec<String> {
    #[cfg(target_os = "macos")]
    let output = std::process::Command::new("say").args(["-v", "?"]).output();
    #[cfg(target_os="windows")]
    let output=std::process::Command::new("powershell").args(["-NoProfile","-Command","Add-Type -AssemblyName System.Speech; (New-Object System.Speech.Synthesis.SpeechSynthesizer).GetInstalledVoices().VoiceInfo.Name"]).output();
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    let output = std::process::Command::new("espeak-ng")
        .arg("--voices")
        .output()
        .or_else(|_| {
            std::process::Command::new("espeak")
                .arg("--voices")
                .output()
        });
    let Ok(output) = output else { return vec![] };
    let mut voices: Vec<_> = String::from_utf8_lossy(&output.stdout)
        .lines()
        .filter_map(|line| {
            if cfg!(target_os = "windows") {
                Some(line.trim().to_owned())
            } else if cfg!(target_os = "macos") {
                let mut parts = line
                    .split('#')
                    .next()?
                    .split_whitespace()
                    .collect::<Vec<_>>();
                parts.pop();
                Some(parts.join(" "))
            } else {
                let mut words = line.split_whitespace();
                words.next()?.parse::<u32>().ok()?;
                Some(words.nth(2)?.to_owned())
            }
        })
        .filter(|v| !v.is_empty())
        .collect();
    voices.sort();
    voices.dedup();
    voices
}

fn read_aloud(r: &mut Rows, settings: &Settings) {
    let p = &settings.prefs;
    let mut list = row().w_full().flex_wrap().gap(5.).child(choice(
        r.c,
        "default",
        r.i.t("readAloud.systemVoice"),
        p.voice.is_none(),
        |s| save(s, |p| p.voice = None),
    ));
    for name in &settings.voices {
        let voice = name.clone();
        list = list.child(choice(
            r.c,
            name,
            name.clone(),
            p.voice.as_ref() == Some(name),
            move |s| save(s, |p| p.voice = Some(voice.clone())),
        ));
    }
    let speed = p.rate.unwrap_or(10);
    let pitch = p.pitch.unwrap_or(10);
    r.step(
        "readAloud.speed",
        format!("{:.1}×", speed as f32 / 10.),
        speed,
        5..=30,
        1,
        |s, v| save(s, |p| p.rate = Some(v)),
    );
    r.step(
        "readAloud.pitch",
        format!("{:.1}", pitch as f32 / 10.),
        pitch,
        1..=20,
        1,
        |s, v| save(s, |p| p.pitch = Some(v)),
    );
    r.switch("readAloud.autoAdvance", "", p.auto_advance, |s| {
        save(s, |p| p.auto_advance = !p.auto_advance)
    });
    r.group("readAloud.voice", &settings.voices.join(" "), list);
}

fn library(r: &mut Rows, m: &ReaderState, p: &DesktopPreferences) {
    fn update(s: &mut State, patch: impl FnOnce(&mut grimoire_core::LibraryUpdateSettings)) {
        if let Some(m) = &s.startup.state {
            let mut settings = m.library_update_settings.clone();
            patch(&mut settings);
            s.send(Command::SetLibraryUpdateSettings(settings));
        }
    }
    let l = &m.library_update_settings;
    r.switch("settings.checkOnLaunch", "", l.update_on_launch, |s| {
        update(s, |l| l.update_on_launch = !l.update_on_launch)
    });
    r.switch(
        "settings.autoUpdates",
        "settings.libraryUpdatesHint",
        l.auto_update,
        |s| update(s, |l| l.auto_update = !l.auto_update),
    );
    if l.auto_update {
        r.choices(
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
        r.step(
            "settings.preferredTime",
            if hour < 0 {
                r.i.t("settings.anyTime")
            } else {
                format!("{hour:02}:{:02}", l.preferred_minutes.unwrap_or(0) % 60)
            },
            hour,
            -1..=23,
            1,
            |s, v| update(s, |l| l.preferred_minutes = (v >= 0).then_some(v * 60)),
        );
    }
    r.switch("settings.skipCompleted", "", l.skip_completed, |s| {
        update(s, |l| l.skip_completed = !l.skip_completed)
    });
    r.switch("Skip unread novels", "", p.skip_unread, |s| {
        save(s, |p| p.skip_unread = !p.skip_unread)
    });
    r.switch("Skip started novels", "", p.skip_started, |s| {
        save(s, |p| p.skip_started = !p.skip_started)
    });
    r.choices(
        "settings.parallelChecks",
        &[(1, "1"), (2, "2"), (4, "4"), (6, "6"), (8, "8")],
        l.concurrency,
        |s, v| update(s, |l| l.concurrency = v),
    );
    let mut categories = row().w_full().flex_wrap().gap(6.).child(choice(
        r.c,
        "all",
        "All categories".into(),
        p.update_categories.is_empty(),
        |s| save(s, |p| p.update_categories.clear()),
    ));
    for category in m
        .categories
        .iter()
        .filter(|c| !c.is_hidden || m.hidden_shelves_unlocked)
    {
        let id = category.id;
        let selected = p.update_categories.contains(&id);
        categories = categories.child(choice(
            r.c,
            &format!("category-{id}"),
            category.name.clone(),
            selected,
            move |s| {
                save(s, |p| {
                    if selected {
                        p.update_categories.retain(|k| *k != id)
                    } else {
                        p.update_categories.push(id)
                    }
                })
            },
        ));
    }
    r.group("Global update categories", "", categories);
    if let Some(last) = &m.last_library_update {
        r.setting("settings.lastUpdate", &timestamp(last.finished_at), el());
    }
}

#[derive(Clone, Copy)]
pub(crate) enum FileAction {
    Backup,
    Restore,
    Import,
    Folder,
}
pub(crate) fn choose_file(s: &mut State, _: &mut Tx, action: FileAction) {
    use grimoire_platform::desktop;
    let path = match action {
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
        FileAction::Backup => Command::CreateBackup { path },
        FileAction::Restore => Command::PrepareRestore { path },
        FileAction::Import => Command::PrepareBookImport { path },
        FileAction::Folder => {
            let Some(m) = &s.startup.state else { return };
            let mut settings = m.auto_backup.clone();
            settings.enabled |= settings.folder.is_empty();
            settings.folder = path;
            Command::SetAutoBackupSettings(settings)
        }
    };
    s.send(cmd);
}
fn backup(r: &mut Rows, m: &ReaderState) {
    let i = r.i;
    let c = r.c;
    let b = &m.auto_backup;
    let mut buttons = row().w_full().flex_wrap().gap(8.);
    for (key, action, kind) in [
        ("backup.create", FileAction::Backup, ActionButton::Primary),
        (
            "backup.restore",
            FileAction::Restore,
            ActionButton::Secondary,
        ),
    ] {
        buttons = buttons.child(
            kind.build(c, i.t(key), move |s: &mut State, tx: &mut Tx| {
                choose_file(s, tx, action)
            })
            .key(key)
            .disabled(m.busy),
        );
    }
    let terms = format!(
        "{} {} {}",
        i.t("backup.create"),
        i.t("backup.restore"),
        i.t("backup.description")
    );
    r.add(
        "backup",
        &terms,
        col()
            .w_full()
            .gap(14.)
            .py(12.)
            .child(
                text(i.t("backup.description"))
                    .font(BODY)
                    .color(c.text_secondary)
                    .wrap(),
            )
            .child(buttons),
    );
    if let Some(n) = &m.backup_notice {
        r.add(
            "notice",
            n,
            text(n.clone()).font(BODY).color(c.text_secondary).wrap(),
        )
    }
    r.setting(
        "backup.automatic",
        "backup.automaticDescription",
        switch(
            c,
            i.t("backup.automatic"),
            b.enabled,
            |s: &mut State, tx: &mut Tx| {
                if let Some(m) = &s.startup.state {
                    let mut b = m.auto_backup.clone();
                    if !b.enabled && b.folder.is_empty() {
                        return choose_file(s, tx, FileAction::Folder);
                    }
                    b.enabled = !b.enabled;
                    s.send(Command::SetAutoBackupSettings(b));
                }
            },
        ),
    );
    r.setting(
        "backup.folder",
        &b.folder,
        ActionButton::Secondary.build(c, i.t("backup.change"), |s: &mut State, tx: &mut Tx| {
            choose_file(s, tx, FileAction::Folder)
        }),
    );
    r.choices(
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
                s.send(Command::SetAutoBackupSettings(b))
            }
        },
    );
    let mut detail = b
        .next_at
        .map(|ms| i.t_args("backup.next", &[("time", &timestamp(ms))]))
        .unwrap_or_default();
    if let Some(last) = &m.last_auto_backup {
        detail.push_str(&format!("\n{} · {}", last.message, timestamp(last.at)));
    }
    r.item(
        "backup.now",
        i.t("backup.automaticTitle"),
        detail,
        ActionButton::Secondary
            .build(c, i.t("backup.backUpNow"), |s: &mut State| {
                s.send(Command::BackUpNow)
            })
            .disabled(b.folder.is_empty() || m.auto_backup_running),
    );
}

fn privacy(r: &mut Rows, m: &ReaderState) {
    let c = r.c;
    let i = r.i;
    let enabled = m.history_recording;
    r.switch(
        "nav.incognito",
        "privacy.incognitoHint",
        !enabled,
        move |s| s.send(Command::SetHistoryRecording { enabled: !enabled }),
    );
    r.switch("Record reading history", "", enabled, move |s| {
        s.send(Command::SetHistoryRecording { enabled: !enabled })
    });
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
    let mut terms = String::new();
    for &(mode, key) in modes {
        terms.push_str(&i.t(key));
        actions = actions.child(
            ActionButton::Secondary
                .build(c, i.t(key), move |s: &mut State| modals::pin(s, mode))
                .key(key)
                .disabled(m.busy),
        );
    }
    if m.hidden_shelves_unlocked {
        actions = actions.child(
            ActionButton::Ghost
                .build(c, i.t("hidden.lockAction"), |s: &mut State| {
                    s.send(Command::LockHiddenShelves)
                })
                .key("lock"),
        );
    }
    r.group(
        "hidden.pinTitle",
        &terms,
        col()
            .w_full()
            .gap(10.)
            .child(
                text(i.t(if m.hidden_shelf_pin_configured {
                    "hidden.pinSyncedHint"
                } else {
                    "hidden.noPinHint"
                }))
                .font(BODY)
                .color(c.text_secondary)
                .wrap(),
            )
            .child(actions),
    );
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
fn github_view(r: &mut Rows, g: &GithubStatus, offline: bool) {
    let c = r.c;
    let i = r.i;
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
    r.item(
        "github",
        g.username.clone().unwrap_or(status),
        i.t("github.hint"),
        ActionButton::Primary
            .build(c, i.t(label), move |s: &mut State| github(s, method))
            .disabled(
                method == "githubStart"
                    && (offline || matches!(g.status.as_str(), "" | "loading" | "disabled")),
            ),
    );
    if g.status == "waiting"
        && let Some(code) = g.user_code.clone()
    {
        let mut panel = col()
            .w_full()
            .gap(10.)
            .child(
                text(code.clone())
                    .font(grimoire_theme::DISPLAY)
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
        r.group("github.code", "", panel);
    }
}

fn network(r: &mut Rows, s: &State, m: &ReaderState) {
    let i = r.i;
    let c = r.c;
    let p = &s.settings.prefs;
    let offline = m.offline;
    r.switch(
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
        r.item(
            &key,
            name.clone(),
            i.t("webMenu.clearCookies"),
            ActionButton::Secondary.build(c, i.t("webMenu.clearCookies"), move |s: &mut State| {
                s.modals.dialog = Some(Dialog::Cookies(id.clone(), name.clone(), site.clone()));
            }),
        );
    }
    if !m
        .sources
        .iter()
        .any(|source| source.has_session_cookies == Some(true))
    {
        r.setting(
            "webMenu.clearCookies",
            "",
            ActionButton::Secondary
                .build(c, i.t("common.clear"), |_: &mut State| {})
                .disabled(true),
        );
    }
    r.group("User-Agent","",col().gap(8.).child(text("Custom network preferences are saved locally. This engine uses its own network defaults.").font(META).color(c.text_secondary).wrap())
        .child(text_input(&s.settings.user_agent,BODY).key("user-agent").single_line().on_edit(|s:&mut State|&mut s.settings.user_agent)
            .color(c.text_primary).fill(c.bg_surface).w_full().padding(10.).radius(6.).label("User-Agent"))
        .child(ActionButton::Secondary.build(c,i.t("common.save"),|s:&mut State|{
            let agent=s.settings.user_agent.text.trim().to_owned();
            save(s,|p|p.user_agent=agent);
        })));
    r.switch("DNS over HTTPS (DoH)", "", p.doh, |s| {
        save(s, |p| p.doh = !p.doh)
    });
    r.switch("Use system proxy", "", p.system_proxy, |s| {
        save(s, |p| p.system_proxy = !p.system_proxy)
    });
    let timeout = p.timeout_seconds.unwrap_or(30);
    r.step(
        "Request timeout",
        format!("{timeout} s"),
        timeout,
        5..=120,
        5,
        |s, v| save(s, |p| p.timeout_seconds = Some(v)),
    );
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
fn storage(r: &mut Rows, s: &State) {
    let i = r.i;
    let c = r.c;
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
            r.setting(
                key,
                "",
                text(bytes(size)).font(BODY).color(c.text_secondary),
            );
        }
        // Chapter illustrations share cover-cache. Only the engine knows which
        // hashes must be kept for offline chapters and in-flight downloads.
        r.item(
            "cache",
            format!("{} · {}", i.t("settings.coverCache"), bytes(u.cache)),
            i.t("settings.clearCoversMessage"),
            ActionButton::Secondary
                .build(c, i.t("settings.clearCache"), |s: &mut State| {
                    s.modals.dialog = Some(Dialog::Cache)
                })
                .disabled(u.cache == 0),
        );
    } else {
        r.setting(
            "settings.storageUnreadable",
            "",
            ActionButton::Secondary.build(c, i.t("common.retry"), refresh_storage),
        );
    }
    let dir = s.startup.data_dir.clone().unwrap_or_default();
    r.item(
        "folder",
        i.t("settings.dataFolder"),
        dir.clone(),
        ActionButton::Secondary
            .build(
                c,
                i.t("settings.openFolder"),
                move |s: &mut State, tx: &mut Tx| {
                    if let Some(dir) = &s.startup.data_dir {
                        s.error = tx.open_path(dir).is_err()
                    }
                },
            )
            .disabled(dir.is_empty()),
    );
}

fn tours(r: &mut Rows, p: &DesktopPreferences) {
    for (index, (id, _)) in modals::TOURS.iter().enumerate() {
        let done = p.completed_tours.iter().any(|k| k == id);
        let key = format!("tours.{id}.title");
        r.setting(
            &key,
            if *id == "reader" {
                "tours.reader.hint"
            } else {
                ""
            },
            ActionButton::Secondary.build(
                r.c,
                r.i.t(if done { "tours.replay" } else { "tours.start" }),
                move |s: &mut State| modals::tour(s, index),
            ),
        );
    }
    r.setting(
        "tours.resetAll",
        "",
        ActionButton::Ghost
            .build(r.c, r.i.t("tours.resetAll"), |s: &mut State| {
                save(s, |p| p.completed_tours.clear())
            })
            .disabled(p.completed_tours.is_empty()),
    );
}

const REPO: &str = "https://github.com/Operation-Grimoire/grimoire-desktop";
fn about(r: &mut Rows, p: &DesktopPreferences, m: &ReaderState) {
    let i = r.i;
    let c = r.c;
    r.item(
        "app",
        i.t("settings.appName"),
        i.t_args(
            "settings.versionNamed",
            &[("version", env!("CARGO_PKG_VERSION"))],
        ),
        ActionButton::Secondary.build(c, i.t("settings.shortcuts"), |s: &mut State| {
            s.modals.dialog = Some(Dialog::Shortcuts)
        }),
    );
    let channels = [
        ("stable", "settings.channelStable"),
        ("beta", "settings.channelBeta"),
        ("alpha", "settings.channelAlpha"),
    ];
    let (channel, label) = channels
        .iter()
        .copied()
        .find(|v| Some(v.0) == p.update_channel.as_deref())
        .unwrap_or(channels[2]);
    r.choices("settings.updateChannel", &channels, channel, |s, v| {
        save(s, |p| p.update_channel = Some(v.into()));
        s.settings.offer = None;
        s.settings.checked = None;
        if s.startup.state.as_ref().is_some_and(|m| !m.offline) {
            check_updates(s, v, false);
        }
    });
    r.item(
        "updates",
        i.t("settings.appUpdates"),
        i.t_args("settings.updatesFromChannel", &[("channel", &i.t(label))]),
        ActionButton::Primary
            .build(c, i.t("settings.checkNow"), move |s: &mut State| {
                check_updates(s, channel, true)
            })
            .disabled(m.offline),
    );
    if !p.skipped_version.is_empty() {
        r.setting(
            "settings.skippedVersion",
            &p.skipped_version,
            ActionButton::Secondary.build(c, i.t("settings.offerAgain"), |s: &mut State| {
                save(s, |p| p.skipped_version.clear())
            }),
        );
    }
    r.setting(
        "Open source",
        "",
        row()
            .gap(8.)
            .child(link(c, "GitHub".into(), REPO, false).key("repo"))
            .child(
                link(
                    c,
                    "License".into(),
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
    Available(String),
    Downloading,
    Failed,
}

fn load_font(s: &mut State, path: PathBuf, import: bool) {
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
    match s.settings.prefs.update_channel.as_deref() {
        Some("stable") => "stable",
        Some("beta") => "beta",
        _ => "alpha",
    }
}

pub(crate) fn show_offer(s: &mut State) {
    if let Some(offer) = &s.settings.offer {
        s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Available(
            offer.version().to_string(),
        )));
    }
}

#[cfg(target_os = "macos")]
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
    let current = Version::parse(env!("CARGO_PKG_VERSION")).expect("Cargo version");
    let skip = Version::parse(&s.settings.prefs.skipped_version).ok();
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

pub(super) fn can_install() -> bool {
    cfg!(windows)
        || (cfg!(target_os = "macos")
            && std::env::current_exe().is_ok_and(|p| {
                p.ancestors()
                    .any(|a| a.extension().is_some_and(|x| x == "app"))
            }))
        || (cfg!(target_os = "linux") && std::env::var_os("APPIMAGE").is_some())
}

pub(super) fn download(s: &mut State) {
    if !can_install() || s.browser_active {
        return;
    }
    let Some(offer) = s.settings.offer.take() else {
        return;
    };
    let Some(engine) = &s.engine else {
        return;
    };
    let ui = engine.handle.clone();
    let generation = s.startup.generation;
    s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Downloading));
    engine.runtime.spawn(async move {
        let result = offer.download(|_, _| {}).await;
        ui.update(move |s, tx| {
            if generation != s.startup.generation
                || !matches!(
                    s.modals.dialog,
                    Some(Dialog::Updates(UpdateCheck::Downloading))
                )
            {
                return;
            }
            match result {
                Ok(file) if !s.browser_active => {
                    *s.install.lock().unwrap() = Some(file);
                    tx.quit();
                }
                _ => s.modals.dialog = Some(Dialog::Updates(UpdateCheck::Failed)),
            }
        });
    });
}
fn populate(r: &mut Rows, tab: Tab, s: &State, m: &ReaderState) {
    let p = &s.settings.prefs;
    match tab {
        Tab::Account => {
            if let Some(a) = &m.cloud {
                account(r, m, a)
            }
        }
        Tab::Appearance => appearance(r, s, m, false),
        Tab::Reader => reader(r, m, p),
        Tab::ReadAloud => read_aloud(r, &s.settings),
        Tab::Library => library(r, m, p),
        Tab::Backup => backup(r, m),
        Tab::Privacy => privacy(r, m),
        Tab::Github => github_view(r, &s.settings.github, m.offline),
        Tab::Network => network(r, s, m),
        Tab::Storage => storage(r, s),
        Tab::Tours => tours(r, p),
        Tab::About => about(r, p, m),
    }
}

fn scene(s: &mut State, tab: Tab, paused: bool, locale: &str) {
    s.scene(locale, false);
    s.route = Route::Settings(tab);
    let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.view = ViewName::Settings;
    m.appearance.color_theme = ColorTheme::Ocean;
    m.hidden_shelf_pin_configured = paused;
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
                s.settings.search = TextEdit::new("SAVE books automatically");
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
    fn locked_note_requires_hidden_shelves_or_pin_and_a_locked_device() {
        for hidden in [true, false] {
            for pin in [true, false] {
                for unlocked in [true, false] {
                    let model = ReaderState {
                        has_hidden_shelves: hidden,
                        hidden_shelf_pin_configured: pin,
                        hidden_shelves_unlocked: unlocked,
                        ..Default::default()
                    };
                    assert_eq!(offers_locked(&model), (hidden || pin) && !unlocked);
                }
            }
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
            assert!(rt.find(key).is_some(), "{key}")
        }
        rt.click("ar");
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
        assert_eq!(timestamp(0), "1970-01-01 00:00 UTC");
        assert_eq!(timestamp(1709164800000), "2024-02-29 00:00 UTC");
    }
}
