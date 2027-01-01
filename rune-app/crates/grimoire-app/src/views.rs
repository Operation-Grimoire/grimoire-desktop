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
    let mut body = col().w_full().h_full().fill(c.bg_canvas);
    #[cfg(target_os = "macos")]
    crate::menu::refresh(s);
    let visit_notice = s.browser_notice().filter(|_| {
        s.startup
            .state
            .as_ref()
            .is_some_and(|m| m.browser_challenge.is_some())
    });
    if s.startup.stale || s.error || (s.failure.is_some() && visit_notice.is_none()) {
        body = body.child(
            row()
                .w_full()
                .center_y()
                .px(12.)
                .gap(8.)
                .fill(c.warn_soft)
                .key("model-error")
                .child(
                    text(if s.startup.stale {
                        i.t("errors.engineUnavailable")
                    } else {
                        s.failure
                            .clone()
                            .unwrap_or_else(|| i.t("errors.actionFailed"))
                    })
                    .role("alert")
                    .font(BODY)
                    .color(c.text_primary)
                    .grow(1.)
                    .min_w(0.)
                    .wrap(),
                )
                .child(if s.startup.stale {
                    ActionButton::Primary.build(c, i.t("engine.restart"), State::restart)
                } else {
                    ActionButton::Ghost
                        .build(c, i.t("common.close"), State::dismiss_error)
                        .key("model-error-dismiss")
                }),
        );
    }
    if let Some(model) = s.startup.state.as_ref()
        && s.startup.startup_phase == StartupPhase::Running
    {
        if !model.history_recording {
            body = body.child(
                row()
                    .key("incognito-banner")
                    .center_y()
                    .px(12.)
                    .gap(8.)
                    .fill(c.warn_soft)
                    .child(
                        text(i.t("privacy.incognitoHint"))
                            .role("status")
                            .font(BODY)
                            .color(c.text_primary)
                            .grow(1.)
                            .min_w(0.)
                            .wrap(),
                    )
                    .child(ActionButton::Ghost.build(
                        c,
                        i.t("incognito.turnOff"),
                        |s: &mut State| s.send(Command::SetHistoryRecording { enabled: true }),
                    )),
            );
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
            // A download can register its retry while the browser is already open.
            // The engine also clears a detection that has no action on close.
            body = body.child(
                row()
                    .center_y()
                    .gap(8.)
                    .px(12.)
                    .py(6.)
                    .fill(c.warn_soft)
                    .child(
                        text(visit_notice.cloned().unwrap_or_else(|| {
                            i.t_args("sourceBrowser.verifyTitle", &[("source", &source.name)])
                        }))
                        .font(BODY)
                        .color(c.text_primary)
                        .grow(1.)
                        .min_w(0.)
                        .wrap(),
                    )
                    .child(
                        ActionButton::Primary
                            .build(
                                c,
                                i.t("sourceBrowser.verifyInBrowser"),
                                move |s: &mut State| s.open_source(&source, Some(&url), true),
                            )
                            .disabled(s.browser_active || model.offline)
                            .key("verify-source"),
                    )
                    .child(
                        ActionButton::Ghost.build(c, i.t("common.cancel"), |s: &mut State| {
                            if s.browser_notice().is_some() {
                                s.failure = None;
                            }
                            s.send(Command::DismissBrowserChallenge);
                            // The error that came with the challenge goes with it.
                            s.send(Command::ClearError);
                        }),
                    ),
            );
        }
        if matches!(s.route, Route::Reader { .. }) {
            if let Some(offer) = &model.place_offer {
                let (message, action) = place_offer(i, offer);
                let mut bar = row()
                    .key("place-offer")
                    .center_y()
                    .w_full()
                    .px(12.)
                    .gap(8.)
                    .fill(c.bg_surface)
                    .child(
                        text(message)
                            .role("status")
                            .font(BODY)
                            .color(c.text_primary)
                            .grow(1.)
                            .min_w(0.)
                            .wrap(),
                    );
                if let Some(label) = action {
                    bar = bar.child(
                        ActionButton::Primary
                            .build(c, i.t(label), |s: &mut State| {
                                s.send(Command::AcceptPlaceOffer)
                            })
                            .disabled(model.busy)
                            .key("place-accept"),
                    );
                }
                body = body.child(
                    bar.child(
                        ActionButton::Ghost
                            .build(c, i.t("updates.dismiss"), |s: &mut State| {
                                s.send(Command::DismissPlaceOffer)
                            })
                            .key("place-dismiss"),
                    ),
                );
            }
            // The reader keeps the book's own direction (it sets right to left itself), whatever the window's is.
            let reader = body.child(
                reader::view(s, cx)
                    .dir(rune::Direction::Ltr)
                    .grow(1.)
                    .flex_basis(0.)
                    .min_h(0.),
            );
            // Like every other view, below the titlebar, so that nothing pressable lies under the window's own
            // buttons (or the traffic lights) and the window can be dragged. Full screen has neither.
            let framed = if cx.is_full_screen() {
                reader
            } else {
                window(c, i, insets, reader)
            };
            return modals::overlay(s, model, &theme, framed);
        }
        let shell = AppShell {
            show_novel_updates: s.settings.prefs.show_novel_updates,
            update_available: s.settings.offer.as_ref().is_some_and(|offer| {
                offer.version().to_string() != s.settings.prefs.skipped_version
            }),
            colors: c,
            i18n: i,
            route: if matches!(s.route, Route::BookDetail(_)) {
                match model.book_origin {
                    grimoire_core::ViewName::Browse => Route::Browse,
                    grimoire_core::ViewName::History => Route::History,
                    grimoire_core::ViewName::Updates => Route::Updates,
                    grimoire_core::ViewName::Downloads => Route::Downloads,
                    grimoire_core::ViewName::NovelUpdates => Route::NovelUpdates,
                    _ => Route::Library,
                }
            } else {
                s.route
            },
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

fn place_offer(i: &I18n, offer: &grimoire_core::PlaceOffer) -> (String, Option<&'static str>) {
    use grimoire_core::PlaceOffer::*;
    match offer {
        Opened => (i.t("reader.offerOpened"), None),
        Finished {
            has_next,
            is_immediate_next,
        } => (
            i.t("reader.offerFinished"),
            has_next.then_some(if *is_immediate_next == Some(false) {
                "reader.continue"
            } else {
                "reader.nextChapter"
            }),
        ),
        Further { percent, .. } => (
            i.t_args("reader.offerFurther", &[("percent", &percent.to_string())]),
            Some("reader.offerGoThere"),
        ),
        OtherChapter { name, .. } => (
            i.t_args("reader.offerChapter", &[("name", name)]),
            Some("reader.offerGoThere"),
        ),
    }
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
            i.t("errors.engineUnavailable")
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

fn selection_label(label: String, selected: bool) -> String {
    if selected {
        format!("✓ {label}")
    } else {
        label
    }
}
