pub mod book_detail;
pub mod browse;
pub mod downloads;
pub mod extensions;
#[cfg(test)]
mod gallery;
pub mod history;
pub mod library;
pub mod migrate;
pub mod modals;
mod novel_updates;
pub mod reader;
pub mod settings;
mod speech;
pub mod updates;
use super::*;
use grimoire_core::{DesktopAppearance, ThemeMode};
use grimoire_theme::{BODY, Theme, components::*, icons, space};
use rune::{Cx, El, col, el, icon, row, text};

pub fn view(s: &State, cx: &mut Cx<State>) -> El {
    let appearance = s
        .startup
        .state
        .as_ref()
        .map(|m| m.appearance.clone())
        .unwrap_or_default();
    let DesktopAppearance {
        theme_mode,
        color_theme,
    } = appearance;
    let dark = match theme_mode {
        ThemeMode::Dark => true,
        ThemeMode::Light => false,
        ThemeMode::System => cx.system_dark(),
    };
    let mut theme = Theme::new(color_theme, dark);
    if dark && s.settings.prefs.pure_black {
        theme.colors.bg_canvas = rune::Color::srgb(0);
    }
    let c = &theme.colors;
    let i = &s.i18n;
    cx.focus_ring(2., 1., c.accent);
    let insets = cx.chrome_insets();
    let mut body = col().w_full().h_full();
    if s.error {
        body = body.child(
            InlineAlert::new()
                .variant(AlertKind::Danger)
                .title(i.t("errors.actionFailed"))
                .build(&theme.kit),
        );
    }
    if let Some(model) = s.startup.state.as_ref()
        && s.startup.startup_phase == StartupPhase::Running
    {
        if matches!(s.route, Route::Reader { .. }) {
            return modals::overlay(s, model, &theme, reader::view(s, cx));
        }
        if let Some(check) = &model.browser_challenge {
            let source = model
                .sources
                .iter()
                .find(|src| {
                    src.web.as_ref().is_some_and(|w| {
                        w.site == check.site
                            || w.mirror_sites
                                .as_ref()
                                .is_some_and(|sites| sites.contains(&check.site))
                    })
                })
                .cloned()
                .unwrap_or_else(|| grimoire_core::BrowseSource {
                    source_id: format!("verification-{}", check.site),
                    name: check.site.clone(),
                    web: Some(grimoire_core::SourceWeb {
                        site: check.site.clone(),
                        base_url: check.url.clone(),
                        ..Default::default()
                    }),
                    ..Default::default()
                });
            let url = check.url.clone();
            let retry = check.retryable;
            body = body.child(
                row()
                    .center_y()
                    .gap(8.)
                    .px(12.)
                    .py(6.)
                    .fill(c.warn_soft)
                    .child(
                        text(i.t_args("sourceBrowser.verifyTitle", &[("source", &source.name)]))
                            .font(BODY)
                            .color(c.text_primary)
                            .grow(1.)
                            .truncate(),
                    )
                    .child(
                        ActionButton::Primary
                            .build(
                                c,
                                i.t("sourceBrowser.verifyInBrowser"),
                                move |s: &mut State| s.open_source(&source, Some(&url), retry),
                            )
                            .disabled(s.browser_active || model.offline)
                            .key("verify-source"),
                    )
                    .child(
                        ActionButton::Ghost.build(c, i.t("common.cancel"), |s: &mut State| {
                            s.send(Command::DismissBrowserChallenge)
                        }),
                    ),
            );
        }
        let shell = AppShell {
            show_novel_updates: s.settings.prefs.show_novel_updates,
            update_available: s.settings.offer.is_some(),
            colors: c,
            i18n: i,
            route: s.route,
            collapsed: s.collapsed,
            incognito: !model.history_recording,
            offline: model.offline,
        };
        let root = shell.build(
            insets,
            body.child(slot(s, model, &theme).key(format!("view-{:?}", s.route))),
            State::dispatch,
        );
        let root = if s.route == Route::Library && s.modals.dialog.is_none() {
            root.children(library::dialogs(s, model, &theme))
        } else {
            root
        };
        return modals::overlay(s, model, &theme, root);
    }
    window(c, i, insets, startup(s, &theme))
}

fn startup(s: &State, t: &Theme) -> El {
    let c = &t.colors;
    let i = &s.i18n;
    let timed_out = s.startup.startup_phase == StartupPhase::TimedOut;
    if timed_out || s.startup.startup_phase == StartupPhase::Exited {
        let title = if s.startup.state.is_some() {
            "engine.stopped"
        } else {
            "engine.couldNotStart"
        };
        let detail = if timed_out {
            i.t("engine.startTimedOut")
        } else {
            s.startup
                .startup_error
                .clone()
                .or_else(|| s.startup.exit_error.clone())
                .unwrap_or_else(|| i.t("errors.engineUnavailable"))
        };
        let actions = row()
            .gap(10.)
            .child(
                ActionButton::Primary
                    .build(c, i.t("engine.restart"), State::restart)
                    .key("restart"),
            )
            .child(open_folder_button(i.t("engine.openDataFolder"), t));
        return EmptyState {
            illustration: el()
                .size(72., 72.)
                .center()
                .radius(36.)
                .fill(c.warn_soft)
                .child(icon(&icons::ALERT, 36.).color(c.warn)),
            title: i.t(title),
            detail,
            actions,
        }
        .build(c)
        .key("recovery");
    }
    if !s.preview.is_empty() && !s.startup.slow {
        let grid = row()
            .w_full()
            .flex_wrap()
            .gap(12.)
            .px(space::PAGE)
            .children(s.preview.iter().map(|book| {
                col()
                    .w(152.)
                    .gap(6.)
                    .child(
                        el().size(152., 192.)
                            .radius(10.)
                            .fill(c.bg_surface)
                            .center()
                            .child(icon(&icons::BOOK, 64.).color(c.accent)),
                    )
                    .child(
                        text(book.title.clone())
                            .font(BODY)
                            .color(c.text_primary)
                            .truncate(),
                    )
            }));
        return col()
            .grow(1.)
            .min_h(0.)
            .child(SectionHeader::build(
                c,
                i.t("nav.library"),
                text(i.t("engine.starting"))
                    .font(BODY)
                    .color(c.text_secondary),
            ))
            .child(col().grow(1.).clip_rounded(0.).child(grid));
    }
    let mut panel = col()
        .grow(1.)
        .center()
        .gap(16.)
        .child(icon(&icons::LOGO, 64.))
        .child(
            text(i.t(if s.startup.slow {
                "engine.startingSlow"
            } else {
                "engine.starting"
            }))
            .font(BODY)
            .color(c.text_secondary),
        );
    if s.startup.slow {
        panel = panel.child(
            ActionButton::Secondary
                .build(c, i.t("engine.restart"), State::restart)
                .key("restart"),
        );
    }
    panel
}

fn open_folder_button(label: String, t: &Theme) -> El {
    ActionButton::Secondary
        .build(&t.colors, label, |s: &mut State, tx: &mut rune::Tx| {
            if let Some(dir) = &s.startup.data_dir {
                s.error = tx.open_path(dir).is_err();
            }
        })
        .key("open-data")
}

/// Each feature replaces one match arm with its view of the same pushed state.
pub fn slot(s: &State, model: &ReaderState, theme: &Theme) -> El {
    match s.route {
        Route::Library => library::view(s, model, theme),
        Route::Updates => updates::view(s, model, theme),
        Route::History => history::view(s, model, theme),
        Route::Downloads => downloads::view(s, model, theme),
        Route::Extensions => extensions::view(s, model, theme),
        Route::Browse => browse::view(s, model, theme),
        Route::Settings(tab) => settings::view(s, model, theme, tab),
        Route::BookDetail(_) => book_detail::view(s, model, theme),
        Route::NovelUpdates => novel_updates::view(s, model, theme),
        Route::Reader { .. } => unreachable!("the immersive reader owns the whole window"),
    }
}
