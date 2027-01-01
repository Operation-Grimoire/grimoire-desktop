//! Repository trust, sync offers and the extension manager share the host's catalog.
use super::browse::{self, button, dialog, disabled, heading, language, mark, note, panel, scroll};
use super::*;
use grimoire_core::{
    ExtensionItem, ExtensionStatus, ExtensionSyncLimitKind, ExtensionSyncOffersState,
    PendingRepository, RepositoryDraft, SyncedRepoOffer,
};
use rune::{Direction, FileDialogOptions, Tx};
use std::collections::BTreeSet;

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
    dismissed_notice: Option<String>,
    repos: bool,
    form: Option<Form>,
    removal: Option<Removal>,
    review: Option<String>,
    excluded: BTreeSet<String>,
    pub(super) link: Option<RepositoryDraft>,
    confirming: Option<Confirmation>,
    error: Option<String>,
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

fn installed(row: &ExtensionItem) -> bool {
    matches!(
        row.status,
        ExtensionStatus::Installed | ExtensionStatus::Update | ExtensionStatus::Unavailable
    )
}

fn group(row: &ExtensionItem) -> Section {
    if row.status == ExtensionStatus::Update {
        Section::Updates
    } else if installed(row) {
        Section::Installed
    } else {
        Section::Available
    }
}

fn visible<'a>(s: &State, m: &'a ReaderState) -> Vec<&'a ExtensionItem> {
    let x = &s.extensions;
    let query = x.query.text.trim().to_lowercase();
    let mut rows: Vec<_> = m
        .extension_rows
        .iter()
        .filter(|r| {
            (x.section == Section::All
                || group(r) == x.section
                || (x.section == Section::Installed && installed(r)))
                && (query.is_empty()
                    || r.name.to_lowercase().contains(&query)
                    || r.pkg.to_lowercase().contains(&query)
                    || r.lang.to_lowercase() == query)
                && x.adult.is_none_or(|adult| adult == r.adult)
                && s.browse.matches_language(&r.lang)
        })
        .collect();
    rows.sort_by_cached_key(|r| r.name.to_lowercase());
    rows
}

fn header(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let x = &s.extensions;
    let field = SearchInput::field(&x.query, &i.t("extensions.searchPlaceholder"))
        .on_edit(|s: &mut State| &mut s.extensions.query)
        .clear_button()
        .width(Some(232.))
        .build(&t.kit)
        .key("extensions-search");
    let actions = row()
        .center_y()
        .gap(6.)
        .child(field)
        .child(button(
            t,
            "extensions-filters",
            i.t("browse.filters"),
            x.filters || x.adult.is_some() || browse::filtered(s),
            |s| {
                s.extensions.filters = !s.extensions.filters;
                s.extensions.menu = false;
            },
        ))
        .child(
            button(t, "extensions-menu", "⋯".into(), x.menu, |s| {
                s.extensions.menu = !s.extensions.menu;
                s.extensions.filters = false;
            })
            .label(i.t("extensions.moreActions")),
        );
    let mut page = col().grow(1.).min_h(0.).child(SectionHeader::build(
        &t.colors,
        i.t("extensions.title"),
        actions,
    ));
    let mut tabs = row()
        .center_y()
        .gap(4.)
        .px(space::PAGE)
        .pb(12.)
        .flex_wrap()
        .w_full();
    for (section, key) in [
        (Section::All, "extensions.all"),
        (Section::Installed, "extensions.installed"),
        (Section::Available, "extensions.available"),
        (Section::Updates, "extensions.updates"),
    ] {
        tabs = tabs.child(browse::choice_button(
            t,
            key,
            i.t(key),
            x.section == section,
            move |s| s.extensions.section = section,
        ));
    }
    if m.extension_rows
        .iter()
        .any(|r| r.status == ExtensionStatus::Update)
    {
        tabs = tabs.child(el().grow(1.)).child(disabled(
            ActionButton::Primary
                .build(&t.colors, i.t("extensions.updateAll"), |s: &mut State| {
                    s.send(Command::UpdateAllExtensions)
                })
                .key("update-all"),
            m.busy || m.offline,
        ));
    }
    page = page.child(tabs);
    if x.menu {
        page = page.child(
            row()
                .px(space::PAGE)
                .w_full()
                .gap(6.)
                .flex_wrap()
                .child(button(
                    t,
                    "repositories",
                    i.t("extensions.repositories"),
                    false,
                    |s| {
                        s.extensions.repos = true;
                        s.extensions.menu = false;
                    },
                ))
                .child(disabled(
                    button(
                        t,
                        "refresh-repos",
                        i.t("extensions.refreshRepos"),
                        false,
                        |s| {
                            s.extensions.menu = false;
                            s.send(Command::RefreshRepositories)
                        },
                    ),
                    m.busy || m.offline,
                ))
                .child(
                    ActionButton::Ghost
                        .build(
                            &t.colors,
                            i.t("extensions.openManifestTitle"),
                            |s: &mut State, tx: &mut Tx| {
                                s.extensions.menu = false;
                                tx.open_file(
                                    FileDialogOptions::new().filter(
                                        s.i18n.t("extensions.manifestFilter"),
                                        &["properties"],
                                    ),
                                    |s: &mut State, result, _| {
                                        if let Ok(Some(path)) = result {
                                            s.send(Command::LoadLocalExtension {
                                                manifest_path: path.to_string_lossy().into_owned(),
                                            })
                                        }
                                    },
                                );
                            },
                        )
                        .key("local-extension"),
                ),
        );
    }
    page
}

fn catalog_row(s: &State, m: &ReaderState, t: &Theme, r: &ExtensionItem) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let id = format!("{}-{}", r.repository, r.pkg);
    let version = match (&r.installed_version, &r.available_version) {
        (Some(a), Some(b)) if r.status == ExtensionStatus::Update => format!("{a} → {b}"),
        (Some(v), _) | (_, Some(v)) => v.clone(),
        _ => String::new(),
    };
    let mut content = col()
        .items_start()
        .grow(1.)
        .min_w(0.)
        .gap(3.)
        .child(heading(
            t,
            format!("{}{}", r.name, if r.adult { "  18+" } else { "" }),
        ))
        .child(note(t, format!("{}    {version}", language(s, &r.lang))));
    if let Some(reason) = &r.reason {
        content = content.child(note(t, reason).color(c.warn));
    }
    let install = m
        .extension_installs
        .iter()
        .find(|it| it.repository == r.repository && it.pkg == r.pkg);
    let mut actions = row().gap(5.).center_y();
    let failed = install.and_then(|it| it.error.as_ref());
    if let Some(error) = failed {
        content = content.child(note(t, error).color(c.danger));
    }
    if let Some(task) = install.filter(|it| it.error.is_none()) {
        let mut progress = col()
            .w(128.)
            .gap(5.)
            .role("progressbar")
            .label(i.t_args("extensions.downloadingNamed", &[("name", &r.name)]))
            .key(format!("progress-{id}"));
        if task.total_bytes > 0 {
            let percent = (task.bytes_read as f64 * 100. / task.total_bytes as f64)
                .clamp(0., 100.)
                .floor();
            progress = progress
                .range_value(percent, 0., 100.)
                .child(note(t, format!("{percent}%")))
                .child(
                    el().w(128.).h(5.).fill(c.control_bg).radius(3.).child(
                        el().h(5.)
                            .w(1.28 * percent as f32)
                            .radius(3.)
                            .fill(c.accent),
                    ),
                );
        } else {
            progress = progress.child(note(t, i.t("extensions.starting")));
        }
        actions = actions.child(progress);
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
            actions = actions.child(disabled(
                button(t, format!("install-{id}"), i.t(key), true, move |s| {
                    s.send(Command::InstallExtension {
                        pkg: pkg.clone(),
                        repository: repo.clone(),
                    })
                }),
                m.offline || m.busy,
            ));
        }
        if installed(r) {
            let sources = || {
                m.sources
                    .iter()
                    .filter(|src| src.pkg.as_ref() == Some(&r.pkg))
            };
            for src in
                sources().filter(|src| src.web.as_ref().is_some_and(|w| w.login_url.is_some()))
            {
                let id = src.source_id.clone();
                actions = actions.child(disabled(
                    button(
                        t,
                        format!("extension-login-{id}"),
                        i.t("webMenu.logIn"),
                        false,
                        move |s| s.open_source_id(&id, None, false),
                    ),
                    m.offline || s.browser_active,
                ));
            }
            if let Some(src) = sources().find(|src| src.configurable == Some(true)) {
                actions = actions.child(browse::settings_button(s, t, src));
            }
            if sources().any(|src| src.has_session_cookies == Some(true)) {
                let ids: Vec<_> = sources().map(|src| src.source_id.clone()).collect();
                let name = r.name.clone();
                actions = actions.child(button(
                    t,
                    format!("clear-cookies-{id}"),
                    i.t("webMenu.clearCookies"),
                    false,
                    move |s| {
                        s.extensions.removal = Some(Removal::Cookies(name.clone(), ids.clone()))
                    },
                ));
            }
            let target = Removal::Extension(r.pkg.clone(), r.name.clone());
            actions = actions.child(disabled(
                button(
                    t,
                    format!("remove-{id}"),
                    i.t("common.remove"),
                    false,
                    move |s| s.extensions.removal = Some(target.clone()),
                ),
                m.busy,
            ));
        }
    }
    row()
        .key(format!("extension-{id}"))
        .center_y()
        .gap(14.)
        .py(12.)
        .border_sides([0., 0., 1., 0.], c.border_hairline)
        .child(mark(s, t, &r.name, r.icon_url.as_deref(), true))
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

fn origin(s: &State, o: &SyncedRepoOffer) -> String {
    if o.official {
        s.i18n.t("extSync.official")
    } else {
        o.name.clone()
    }
}

fn dismiss(t: &Theme, s: &State, m: &ReaderState, o: &SyncedRepoOffer) -> El {
    let token = o.token.clone();
    disabled(
        button(
            t,
            format!("dismiss-{}", o.repo_id),
            s.i18n.t("extSync.decline"),
            false,
            move |s| {
                s.extensions.review = None;
                s.send(Command::DismissSyncedOffer {
                    token: token.clone(),
                })
            },
        ),
        m.busy,
    )
}

fn offers(s: &State, m: &ReaderState, t: &Theme, sync: &ExtensionSyncOffersState) -> El {
    let i = &s.i18n;
    let mut card = panel(&t.colors)
        .key("sync-offers")
        .child(heading(t, i.t("extSync.from")));
    for o in &sync.offers {
        let single = o.already_enrolled && o.extensions.len() == 1;
        let mut line = row()
            .center_y()
            .gap(12.)
            .py(4.)
            .key(format!("offer-{}", o.repo_id));
        let (title, meta) = if single {
            let ext = &o.extensions[0];
            line = line.child(el().key(format!("offer-icon-{}", o.repo_id)).child(mark(
                s,
                t,
                &ext.name,
                offer_icon(m, o, &ext.pkg),
                true,
            )));
            (
                format!(
                    "{}{}",
                    ext.name,
                    if ext.adult == Some(true) { "  18+" } else { "" }
                ),
                format!(
                    "{}   {}    {}",
                    language(s, &ext.lang),
                    ext.version.as_deref().unwrap_or_default(),
                    origin(s, o)
                ),
            )
        } else {
            (
                origin(s, o),
                if o.already_enrolled {
                    o.extensions
                        .iter()
                        .map(|e| e.name.as_str())
                        .collect::<Vec<_>>()
                        .join(", ")
                } else {
                    format!(
                        "{}    {}",
                        o.host.as_deref().unwrap_or_default(),
                        i.t_args(
                            "extensions.repoSummary",
                            &[("count", &o.extensions.len().to_string())]
                        )
                    )
                },
            )
        };
        let mut details = col()
            .min_w(0.)
            .grow(1.)
            .gap(3.)
            .child(heading(t, title))
            .child(note(t, meta));
        if o.conflict == Some(true) {
            details = details.child(note(t, i.t("extSync.conflict")).color(t.colors.warn));
        }
        line = line.child(details).child(dismiss(t, s, m, o));
        if o.conflict != Some(true) {
            let token = o.token.clone();
            let direct = single.then(|| o.extensions[0].pkg.clone());
            let enrolled = o.already_enrolled;
            line = line.child(disabled(
                ActionButton::Primary
                    .build(
                        &t.colors,
                        i.t(if single {
                            "extensions.install"
                        } else {
                            "extSync.review"
                        }),
                        move |s: &mut State| {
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
                        },
                    )
                    .key(format!("accept-{}", o.repo_id)),
                m.offline || m.busy,
            ));
        }
        card = card.child(line);
    }
    // The engine counts explicit dismissals only. A local uninstall is not a dismissal.
    if sync.hidden_count > 0 {
        let token = sync.restore_token.clone();
        card = card.child(
            row()
                .key("dismissed-offers")
                .center_y()
                .pt(6.)
                .border_sides([1., 0., 0., 0.], t.colors.border_hairline)
                .child(
                    note(
                        t,
                        format!("{} ({})", i.t("extSync.dismissed"), sync.hidden_count),
                    )
                    .grow(1.),
                )
                .child(disabled(
                    button(
                        t,
                        "restore-offers",
                        i.t("controls.restore"),
                        false,
                        move |s| {
                            s.send(Command::RestoreSyncedOffers {
                                token: token.clone(),
                            })
                        },
                    ),
                    m.busy,
                )),
        );
    }
    if !sync.offers.is_empty() && sync.unavailable_on_desktop_count.unwrap_or_default() > 0 {
        card = card.child(note(t, i.t("extSync.unavailable")).key("no-desktop"));
    }
    card
}

fn signature(s: &State, t: &Theme, verified: bool, fingerprint: Option<&str>) -> El {
    let i = &s.i18n;
    if let Some(fp) = fingerprint.filter(|fp| verified && !fp.trim().is_empty()) {
        col()
            .gap(5.)
            .child(heading(t, i.t("extSync.fingerprint")))
            .child(note(t, fp).dir(Direction::Ltr))
            .child(note(t, i.t("extSync.compare")))
    } else {
        col()
            .role("alert")
            .key("unsigned-warning")
            .fill(t.colors.warn_soft)
            .padding(12.)
            .gap(6.)
            .radius(8.)
            .child(heading(t, i.t("extensions.unverified")).color(t.colors.warn))
            .child(note(t, i.t("extensions.unsignedWarning")).color(t.colors.text_primary))
    }
}

fn review_dialog(s: &State, m: &ReaderState, t: &Theme, o: &SyncedRepoOffer) -> ModalDialog {
    let i = &s.i18n;
    let name = origin(s, o);
    let mut content = col().gap(12.).child(heading(t, name.clone()));
    let verified = o.verified == Some(true)
        && o.fingerprint
            .as_ref()
            .is_some_and(|fp| !fp.trim().is_empty());
    if !o.already_enrolled {
        if let Some(address) = o.address.as_ref().or(o.index_url.as_ref()) {
            content = content.child(note(t, address).dir(Direction::Ltr));
        }
        if o.warning == Some(true) {
            content = content.child(note(t, i.t("extSync.conflict")).color(t.colors.warn));
        }
        content = content.child(signature(s, t, verified, o.fingerprint.as_deref()));
        if !verified && let Some(url) = o.index_url.clone() {
            let token = o.token.clone();
            let name = name.clone();
            content = content.child(button(
                t,
                "offer-with-key",
                i.t("extSync.key"),
                true,
                move |s| {
                    s.extensions.review = None;
                    s.extensions.repos = true;
                    s.extensions.form = Some(Form {
                        name: TextEdit::new(name.clone()),
                        url: TextEdit::new(url.clone()),
                        token: Some(token.clone()),
                        ..Default::default()
                    });
                },
            ));
        }
    }
    let mut pkgs = Vec::new();
    for ext in &o.extensions {
        let pkg = ext.pkg.clone();
        let checked = !s.extensions.excluded.contains(&pkg);
        if checked {
            pkgs.push(pkg.clone());
        }
        content = content.child(
            row()
                .center_y()
                .gap(8.)
                .child(mark(s, t, &ext.name, offer_icon(m, o, &pkg), true))
                .child(
                    heading(
                        t,
                        format!(
                            "{}  {}  {}",
                            ext.name,
                            language(s, &ext.lang),
                            ext.version.as_deref().unwrap_or_default()
                        ),
                    )
                    .grow(1.),
                )
                .child(button(
                    t,
                    format!("choose-{pkg}"),
                    i.t(if checked { "common.on" } else { "common.off" }),
                    checked,
                    move |s| {
                        if !s.extensions.excluded.remove(&pkg) {
                            s.extensions.excluded.insert(pkg.clone());
                        }
                    },
                )),
        );
    }
    if o.unavailable_count.unwrap_or_default() > 0 {
        content = content.child(note(t, i.t("extSync.unavailable")));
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
    let actions = row()
        .gap(8.)
        .flex_wrap()
        .child(dismiss(t, s, m, o))
        .child(disabled(
            ActionButton::Primary
                .build(&t.colors, i.t(label), move |s: &mut State| {
                    s.extensions.review = None;
                    s.send(Command::AcceptSyncedOffer {
                        token: token.clone(),
                        pkgs: pkgs.clone(),
                    });
                })
                .key("review-accept"),
            blocked,
        ));
    dialog(
        s,
        "review-offer",
        if o.already_enrolled {
            i.t_args("extSync.installFrom", &[("name", &name)])
        } else {
            i.t("extensions.reviewRepo")
        },
    )
    .on_close(|s: &mut State| s.extensions.review = None)
    .child(content)
    .footer(actions)
}

fn link_dialog(s: &State, t: &Theme, draft: &RepositoryDraft) -> ModalDialog {
    let i = &s.i18n;
    let mut content = col()
        .gap(10.)
        .child(heading(t, draft.name.clone()))
        .child(note(t, &draft.index_url).dir(Direction::Ltr));
    if draft.public_key.is_empty() {
        content = content.child(signature(s, t, false, None));
    } else {
        content = content
            .child(note(t, i.t("extensions.publicKey")))
            .child(note(t, &draft.public_key).dir(Direction::Ltr));
    }
    dialog(s, "repo-link", i.t("extensions.addCustomRepo"))
        .on_close(|s: &mut State| s.extensions.link = None)
        .child(content)
        .footer(
            row()
                .gap(8.)
                .child(button(t, "link-cancel", i.t("common.cancel"), false, |s| {
                    s.extensions.link = None
                }))
                .child(
                    ActionButton::Primary
                        .build(&t.colors, i.t("extensions.reviewRepo"), |s: &mut State| {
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

fn remove_dialog(s: &State, m: &ReaderState, t: &Theme, target: Removal) -> ModalDialog {
    let i = &s.i18n;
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
    dialog(s, "confirm-remove", title)
        .on_close(|s: &mut State| s.extensions.removal = None)
        .child(note(t, message))
        .footer(
            row()
                .gap(6.)
                .child(button(
                    t,
                    "remove-cancel",
                    i.t("common.cancel"),
                    false,
                    |s| s.extensions.removal = None,
                ))
                .child(disabled(
                    ActionButton::Danger
                        .build(&t.colors, i.t(confirm), move |s: &mut State| {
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
                    m.busy,
                )),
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

fn repo_review(s: &State, m: &ReaderState, t: &Theme, p: &PendingRepository) -> ModalDialog {
    let i = &s.i18n;
    let verified = p.verified && p.fingerprint.as_ref().is_some_and(|v| !v.trim().is_empty());
    let mut body = col()
        .gap(10.)
        .child(heading(
            t,
            p.name
                .clone()
                .filter(|v| !v.is_empty())
                .unwrap_or_else(|| p.id.clone()),
        ))
        .child(note(
            t,
            i.t_args(
                "extensions.repoSummary",
                &[("count", &p.extension_count.to_string())],
            ),
        ))
        .child(note(t, &p.index_url).dir(Direction::Ltr))
        .child(signature(s, t, verified, p.fingerprint.as_deref()));
    if let Some(warning) = &p.warning {
        body = body.child(note(t, warning).color(t.colors.warn));
    }
    if let Some(error) = s
        .extensions
        .error
        .clone()
        .or_else(|| m.error.as_deref().map(|code| s.action_failure(code)))
    {
        body = body.child(note(t, error).color(t.colors.danger));
    }
    let cancel = |s: &mut State| {
        s.extensions.error = None;
        s.send(Command::CancelRepository)
    };
    let blocked = m.busy || s.extensions.confirming.is_some();
    let actions = row()
        .gap(8.)
        .child(disabled(
            button(t, "repo-cancel", i.t("common.cancel"), false, cancel),
            blocked,
        ))
        .child(disabled(
            ActionButton::Primary
                .build(
                    &t.colors,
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
            blocked || !RepositoryDraft::valid_index(&p.index_url),
        ));
    dialog(s, "repo-review", i.t("extensions.confirmTrust"))
        .close_disabled(blocked)
        .on_close(cancel)
        .child(body)
        .footer(actions)
}

fn repo_form(s: &State, t: &Theme, f: &Form) -> El {
    let i = &s.i18n;
    let mut body = col()
        .gap(8.)
        .child(heading(t, i.t("extensions.addCustomRepo")));
    for (key, edit, lens) in [
        (
            "extensions.indexUrl",
            &f.url,
            (|f: &mut Form| &mut f.url) as fn(&mut Form) -> &mut TextEdit,
        ),
        ("extensions.repoName", &f.name, |f: &mut Form| &mut f.name),
        ("extensions.publicKey", &f.key, |f: &mut Form| &mut f.key),
    ] {
        let label = match key {
            "extensions.publicKey" => format!("Ed25519 · {}", i.t(key)),
            "extensions.indexUrl" => format!("{} · HTTPS", i.t(key)),
            _ => i.t(key),
        };
        let direction = if key == "extensions.repoName" {
            Direction::Auto
        } else {
            Direction::Ltr
        };
        body = body.child(note(t, &label));
        if f.token.is_some() && key == "extensions.indexUrl" {
            body = body.child(note(t, &edit.text).dir(Direction::Ltr));
        } else {
            body = body.child(
                SearchInput::field(edit, &label)
                    .width(None)
                    .leading(el())
                    .dir(direction)
                    .on_edit_opt(move |s: &mut State| s.extensions.form.as_mut().map(lens))
                    .build(&t.kit)
                    .key(key),
            );
        }
    }
    if f.key.text.trim().is_empty() {
        body = body.child(signature(s, t, false, None));
    }
    body
}

fn repositories(s: &State, m: &ReaderState, t: &Theme) -> ModalDialog {
    let i = &s.i18n;
    let mut body = col().gap(14.);
    if let Some(limit) = m
        .cloud
        .as_ref()
        .filter(|cloud| cloud.extension_sync_available == Some(true))
        .and_then(|cloud| cloud.extension_sync_limit.as_ref())
    {
        let repo = limit.kind == ExtensionSyncLimitKind::Repos;
        body = body
            .child(heading(
                t,
                i.t(if repo {
                    "extSync.repoLimit"
                } else {
                    "extSync.sourceLimit"
                }),
            ))
            .child(note(
                t,
                i.t_args(
                    if repo {
                        "extSync.repoLimitNote"
                    } else {
                        "extSync.sourceLimitNote"
                    },
                    &[("limit", &limit.limit.to_string())],
                ),
            ));
    }
    for repo in &m.repositories {
        let name = repo
            .name
            .clone()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| repo.id.clone());
        let mut info = col()
            .min_w(0.)
            .grow(1.)
            .gap(4.)
            .child(heading(t, name.clone()))
            .child(note(t, &repo.index_url).dir(Direction::Ltr));
        if !repo.verified
            || repo
                .fingerprint
                .as_ref()
                .is_none_or(|v| v.trim().is_empty())
        {
            info = info.child(note(t, i.t("extensions.unverified")).color(t.colors.warn));
        }
        if repo.local_only == Some(true) {
            info = info.child(note(t, i.t("extSync.local")));
        }
        if let Some(problem) = &repo.problem {
            info = info.child(note(t, problem).color(t.colors.danger));
        }
        let mut line = row().center_y().gap(6.).child(info);
        if !repo.builtin {
            let target = Removal::Repository(repo.id.clone(), name.clone());
            line = line.child(disabled(
                button(
                    t,
                    format!("repo-remove-{}", repo.id),
                    i.t("common.remove"),
                    false,
                    move |s| {
                        s.extensions.removal = Some(target.clone());
                    },
                ),
                m.busy,
            ));
        }
        let id = repo.id.clone();
        let on = repo.enabled;
        body = body.child(
            line.child(disabled(
                button(
                    t,
                    format!("repo-toggle-{id}"),
                    i.t(if on { "common.on" } else { "common.off" }),
                    on,
                    move |s| {
                        s.send(Command::SetRepositoryEnabled {
                            repository: id.clone(),
                            enabled: !on,
                        })
                    },
                )
                .label(i.t_args("extensions.enableRepo", &[("id", &name)])),
                m.busy,
            )),
        );
    }
    let footer = if let Some(f) = s.extensions.form.as_ref().filter(|f| valid_prefill(m, f)) {
        body = body.child(repo_form(s, t, f));
        if let Some(error) = s
            .extensions
            .error
            .clone()
            .or_else(|| m.error.as_deref().map(|code| s.action_failure(code)))
        {
            body = body.child(note(t, error).color(t.colors.danger));
        }
        disabled(
            ActionButton::Primary
                .build(&t.colors, i.t("extensions.reviewRepo"), |s: &mut State| {
                    let Some(f) = &s.extensions.form else { return };
                    let index_url = f.url.text.trim().to_owned();
                    if !RepositoryDraft::valid_index(&index_url) {
                        return;
                    }
                    repo_command(
                        s,
                        Command::CheckRepository {
                            name: f.name.text.trim().into(),
                            index_url,
                            public_key: f.key.text.trim().into(),
                            offer_token: f.token.clone(),
                        },
                    );
                })
                .key("repo-check"),
            m.offline || m.busy || !RepositoryDraft::valid_index(f.url.text.trim()),
        )
    } else {
        button(t, "repo-add", i.t("extensions.addCustomRepo"), true, |s| {
            s.extensions.form = Some(Form::default())
        })
    };
    dialog(s, "repositories", i.t("extensions.reposTitle"))
        .on_close(|s: &mut State| {
            s.extensions.repos = false;
            s.extensions.form = None;
            s.extensions.error = None;
        })
        .child(body)
        .footer(footer)
}

pub fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let x = &s.extensions;
    let mut body = scroll().key("extensions-body");
    if x.filters {
        let mut options = row()
            .center_y()
            .gap(6.)
            .flex_wrap()
            .w_full()
            .child(heading(t, i.t("extensions.adultContent")));
        for (adult, key) in [
            (None, "extensions.all"),
            (Some(false), "extensions.hideAdult"),
            (Some(true), "extensions.onlyAdult"),
        ] {
            options = options.child(button(
                t,
                format!("adult-{key}"),
                i.t(key),
                x.adult == adult,
                move |s| s.extensions.adult = adult,
            ));
        }
        body = body.child(
            panel(&t.colors)
                .child(options)
                .child(heading(t, i.t("extensions.contentLanguages")))
                .child(browse::languages(s, m, t))
                .child(note(t, i.t("extensions.savedNote")))
                .child(button(
                    t,
                    "filters-clear",
                    i.t("common.clearFilters"),
                    false,
                    |s| {
                        s.extensions.adult = None;
                        browse::clear_languages(s)
                    },
                )),
        );
    }
    if let Some(msg) = &m.extension_notice
        && x.dismissed_notice.as_ref() != Some(msg)
    {
        let msg = msg.clone();
        body = body.child(
            row()
                .center_y()
                .gap(10.)
                .child(note(t, &msg).grow(1.))
                .child(button(
                    t,
                    "notice-close",
                    i.t("common.close"),
                    false,
                    move |s| s.extensions.dismissed_notice = Some(msg.clone()),
                )),
        );
    }
    if m.offline {
        body = body.child(note(t, i.t("extensions.offlineNote")));
    }
    if let Some(sync) = sync(m) {
        body = body.child(offers(s, m, t, sync));
    }
    let rows = visible(s, m);
    if rows.is_empty() {
        let filtered = browse::filtered(s) || x.adult.is_some() || !x.query.text.trim().is_empty();
        let msg = if filtered {
            "extensions.noMatch"
        } else {
            match x.section {
                Section::All => "extensions.emptyAll",
                Section::Updates => "extensions.emptyUpdates",
                Section::Installed => "extensions.emptyInstalled",
                Section::Available => "extensions.emptyAvailable",
            }
        };
        body = body.child(heading(t, i.t(msg)));
        if filtered {
            body = body.child(button(
                t,
                "clear-extension-search",
                i.t("extensions.clearSearchAndFilters"),
                false,
                |s| {
                    s.extensions.adult = None;
                    s.extensions.query = TextEdit::default();
                    browse::clear_languages(s)
                },
            ));
        } else if matches!(x.section, Section::All | Section::Available) {
            body = body.child(button(
                t,
                "empty-repos",
                i.t("extensions.repositories"),
                true,
                |s| s.extensions.repos = true,
            ));
        }
    }
    for (section, title) in [
        (Section::Updates, "extensions.updates"),
        (Section::Installed, "extensions.installed"),
        (Section::Available, "extensions.available"),
    ] {
        let mut items = rows.iter().filter(|r| group(r) == section).peekable();
        if items.peek().is_some() {
            body = body.child(
                col()
                    .key(format!("group-{title}"))
                    .child(heading(t, i.t(title)))
                    .children(items.map(|r| catalog_row(s, m, t, r))),
            );
        }
    }
    if let Some(local) = &m.local_extension
        && matches!(x.section, Section::All | Section::Installed)
    {
        let mut item = row().center_y().child(heading(t, local.clone()).grow(1.));
        if let Some(src) = m
            .sources
            .iter()
            .find(|src| src.name == *local && src.configurable == Some(true))
        {
            item = item.child(browse::settings_button(s, t, src));
        }
        body = body.child(
            col()
                .gap(6.)
                .child(note(t, i.t("extensions.localExtension")))
                .child(item),
        );
    }
    let mut layer = Vec::new();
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
    header(s, m, t).child(body).children(layer)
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
            .and_then(|b| browse::decode(&b))
        {
            s.browse.images.push_back((icon.to_owned(), image));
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
            rt.click("remove-official-1");
            rt.click("remove-confirm");
            assert_eq!(rt.find("dismissed-offers").is_some(), with_offer);
        }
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
        assert!(browse::decode(b"invalid image").is_none());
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
        rt.click("extensions.installed");
        assert!(rt.find("install-official-3").is_none());
        rt.click("extensions-filters");
        rt.click("language-fr");
        assert!(rt.find("extension-official-2").is_some());
        assert!(rt.find("extension-official-0").is_none());
        rt.update(|s, _| s.extensions.query = TextEdit::new("nothing"));
        rt.frame(0.);
        rt.click("clear-extension-search");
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
        rt.click("repositories");
        assert!(rt.find("repo-remove-official").is_none());
        rt.click("repo-remove-example");
        assert!(rt.find("remove-confirm").is_some());
        rt.click("remove-cancel");
        rt.click("repo-add");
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
        rt.click("choose-other");
        assert!(rt.state.extensions.excluded.contains("other"));
        rt.click("choose-sample");
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.key.as_deref() == Some("review-accept") && e.disabled)
        );
    }
}
