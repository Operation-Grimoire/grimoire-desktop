pub(crate) mod library;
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
    let theme = Theme::new(color_theme, dark);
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
        let shell = AppShell {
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
        return if s.route == Route::Library {
            root.children(library::dialogs(s, model, &theme))
        } else {
            root
        };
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
    let i = &s.i18n;
    let c = &theme.colors;
    let (heading, hint, glyph) = match s.route {
        Route::Library => return library::view(s, model, theme),
        Route::Updates => ("nav.updates", "tours.welcome.updates.body", &icons::UPDATES),
        Route::History => ("nav.history", "history.readingEmptyHint", &icons::HISTORY),
        Route::Downloads => ("nav.downloads", "queue.emptySubtitle", &icons::DOWNLOADS),
        Route::Extensions => (
            "nav.extensions",
            "tours.welcome.extensions.body",
            &icons::EXTENSIONS,
        ),
        Route::Browse => ("nav.browse", "tours.welcome.browse.body", &icons::BROWSE),
        Route::Settings(_) => (
            "nav.settings",
            "tours.welcome.settings.body",
            &icons::SETTINGS,
        ),
        Route::BookDetail(_) | Route::Reader { .. } => {
            let title = model
                .book
                .as_ref()
                .map(|b| b.novel.title.clone())
                .unwrap_or_default();
            return col().grow(1.).child(SectionHeader::build(
                c,
                title,
                ActionButton::Secondary
                    .build(c, i.t("common.back"), |s: &mut State| s.send(Command::Back)),
            ));
        }
    };
    EmptyState {
        title: i.t(heading),
        detail: i.t(hint),
        illustration: icon(glyph, 48.).color(c.accent),
        actions: el(),
    }
    .build(c)
}
