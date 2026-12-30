//! Composable Rune elements. Give siblings distinct keys and build Kit overlays at the root.
use super::*;
use grimoire_core::{Route, SettingsTab};
use rune::{ChromeInsets, Color, El, Icon, TextEdit, col, el, icon, row, text};
use rune_headless::{Button, Switch};
pub use rune_kit::{
    Badge, Callout as InlineAlert, CalloutVariant as AlertKind, Dialog as ModalDialog,
    Toast as ToastBar,
};

pub struct SearchInput;
impl SearchInput {
    pub fn field(edit: &TextEdit, label: &str) -> rune_kit::TextInput {
        rune_kit::TextInput::new(edit)
            .leading_icon(&rune_kit::glyphs::SEARCH)
            .placeholder(label)
            .label(label)
    }
}

#[derive(Clone, Copy)]
pub enum ActionButton {
    Primary,
    Secondary,
    Ghost,
    Danger,
}
impl ActionButton {
    pub fn build<M>(self, c: &Colors, label: String, action: impl rune::IntoPressHandler<M>) -> El {
        let (bg, fg, hover) = match self {
            Self::Primary => (c.accent, c.accent_fg, c.accent_strong),
            Self::Secondary => (c.bg_surface, c.text_primary, c.bg_surface_hover),
            Self::Ghost => (Color::TRANSPARENT, c.text_secondary, c.row_hover),
            Self::Danger => (c.danger, c.danger_fg, c.danger.brightness(0.9)),
        };
        let face = el()
            .h(36.)
            .px(16.)
            .center()
            .fill(bg)
            .hover_fill(hover)
            .radius(radius::CONTROL)
            .focus_ring(2., 2., c.accent)
            .child(
                text(label.clone())
                    .truncate()
                    .font(TextStyle::new(13.5, 600.))
                    .color(fg),
            );
        Button::new(face).label(label).on_press(action).build()
    }
}

pub struct SectionHeader;
impl SectionHeader {
    pub fn build(c: &Colors, title: String, actions: El) -> El {
        row()
            .w_full()
            .h(76.)
            .center_y()
            .gap(16.)
            .px(space::PAGE)
            .child(
                text(title)
                    .font(DISPLAY)
                    .color(c.text_primary)
                    .grow(1.)
                    .truncate(),
            )
            .child(actions)
    }
}

/// Cover content may be a decoded Rune image, loading placeholder or fallback.
pub struct BookCard {
    pub cover: El,
    pub title: String,
    pub subtitle: String,
}
impl BookCard {
    pub fn build<S: 'static>(self, c: &Colors, open: impl Fn(&mut S) + 'static) -> El {
        let face = col()
            .w(164.)
            .gap(4.)
            .padding(8.)
            .radius(radius::SURFACE)
            .hover_fill(c.row_hover)
            .focus_ring(2., 1., c.accent)
            .child(
                el().size(148., 216.)
                    .clip_rounded(radius::CONTROL)
                    .fill(c.bg_surface)
                    .child(self.cover),
            )
            .child(
                text(self.title.clone())
                    .dir(Direction::Auto)
                    .font(TITLE)
                    .color(c.text_primary)
                    .truncate(),
            )
            .child(
                text(self.subtitle)
                    .dir(Direction::Auto)
                    .font(META)
                    .color(c.text_secondary)
                    .truncate(),
            );
        Button::new(face).label(self.title).on_press(open).build()
    }
}

pub struct EmptyState {
    pub illustration: El,
    pub title: String,
    pub detail: String,
    pub actions: El,
}
impl EmptyState {
    pub fn build(self, c: &Colors) -> El {
        col()
            .grow(1.)
            .min_h(0.)
            .center()
            .gap(16.)
            .px(space::PAGE)
            .child(self.illustration)
            .child(
                col()
                    .items_center()
                    .gap(6.)
                    .max_w_full()
                    .child(
                        text(self.title)
                            .font(DISPLAY)
                            .color(c.text_primary)
                            .align(rune::Align::Center)
                            .wrap(),
                    )
                    .child(
                        text(self.detail)
                            .font(BODY)
                            .color(c.text_secondary)
                            .max_w(430.)
                            .align(rune::Align::Center)
                            .wrap(),
                    ),
            )
            .child(self.actions)
    }
}

pub struct ToggleRow {
    pub label: String,
    pub checked: bool,
    pub glyph: &'static Icon,
    pub compact: bool,
}
impl ToggleRow {
    pub fn build<S: 'static>(self, c: &Colors, toggle: impl Fn(&mut S) + 'static) -> El {
        let mut face =
            control(c, self.compact).child(icon(self.glyph, 19.).color(if self.checked {
                c.accent
            } else {
                c.text_secondary
            }));
        if self.compact && self.checked {
            face = face.child(
                el().key("checked-marker")
                    .size(7., 7.)
                    .radius(3.5)
                    .fill(c.text_primary)
                    .absolute(3., 4.),
            );
        }
        if !self.compact {
            let track = el()
                .size(30., 18.)
                .radius(9.)
                .fill(if self.checked { c.accent } else { c.text_muted })
                .child(
                    el().size(14., 14.)
                        .radius(7.)
                        .fill(if self.checked {
                            c.accent_fg
                        } else {
                            c.bg_canvas
                        })
                        .absolute(if self.checked { 14. } else { 2. }, 2.),
                );
            face = face
                .child(
                    text(self.label.clone())
                        .grow(1.)
                        .truncate()
                        .font(BODY)
                        .color(c.text_primary),
                )
                .child(track);
        }
        Switch::new(self.checked, face)
            .label(self.label)
            .on_toggle(toggle)
            .build()
    }
}
fn control(c: &Colors, compact: bool) -> El {
    let face = row()
        .w_full()
        .h(39.)
        .gap(12.)
        .center_y()
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.accent);
    if compact { face.center() } else { face.px(12.) }
}

#[derive(Clone, Copy, Debug)]
pub enum ShellAction {
    Navigate(Route),
    Collapse,
    Update,
    Incognito,
    Offline,
}

pub const NAVIGATION: [(Route, &str, &Icon); 7] = [
    (Route::Library, "nav.library", &icons::LIBRARY),
    (Route::Updates, "nav.updates", &icons::UPDATES),
    (Route::History, "nav.history", &icons::HISTORY),
    (Route::Browse, "nav.browse", &icons::BROWSE),
    (Route::Extensions, "nav.extensions", &icons::EXTENSIONS),
    (Route::Downloads, "nav.downloads", &icons::DOWNLOADS),
    (
        Route::Settings(SettingsTab::Appearance),
        "nav.settings",
        &icons::SETTINGS,
    ),
];

pub fn visible_navigation(
    extra: bool,
) -> impl DoubleEndedIterator<Item = (Route, &'static str, &'static Icon)> {
    NAVIGATION[..6]
        .iter()
        .copied()
        .chain(extra.then_some((Route::NovelUpdates, "nu.title", &icons::BOOK)))
        .chain([NAVIGATION[6]])
}

pub struct AppShell<'a> {
    pub colors: &'a Colors,
    pub i18n: &'a I18n,
    pub route: Route,
    pub collapsed: bool,
    pub show_novel_updates: bool,
    pub update_available: bool,
    pub incognito: bool,
    pub offline: bool,
}
impl AppShell<'_> {
    pub fn build<S: 'static>(
        &self,
        insets: ChromeInsets,
        content: El,
        dispatch: fn(&mut S, ShellAction),
    ) -> El {
        let c = self.colors;
        let i = self.i18n;
        let compact = self.collapsed;
        let active = match self.route {
            Route::Settings(_) => Route::Settings(SettingsTab::Appearance),
            Route::BookDetail(_) | Route::Reader { .. } => Route::Library,
            route => route,
        };
        let nav = |(route, key, glyph): (Route, &'static str, &'static Icon)| {
            let selected = active == route;
            let fg = if selected { c.accent } else { c.text_secondary };
            let mut face = control(c, compact)
                .key(key)
                .child(icon(glyph, 19.).color(fg));
            if selected {
                face = face.fill(c.accent_soft).hover_fill(c.accent_soft);
            }
            if !compact {
                face = face.child(
                    text(i.t(key))
                        .font(if selected {
                            TextStyle::new(13.5, 650.)
                        } else {
                            BODY
                        })
                        .color(fg)
                        .truncate(),
                );
            }
            Button::new(face)
                .label(i.t(key))
                .pressed(selected)
                .on_press(move |s: &mut S| dispatch(s, ShellAction::Navigate(route)))
                .build()
        };
        let collapse = Button::new(
            el().key("sidebar-toggle")
                .size(32., 32.)
                .radius(radius::CONTROL)
                .center()
                .hover_fill(c.row_hover)
                .focus_ring(2., 1., c.accent)
                .child(
                    icon(&icons::PANEL, 18.)
                        .mirror_in_rtl()
                        .color(c.text_secondary),
                ),
        )
        .label(i.t(if compact {
            "nav.expandSidebar"
        } else {
            "nav.collapseSidebar"
        }))
        .expanded(!compact)
        .on_press(move |s: &mut S| dispatch(s, ShellAction::Collapse))
        .build();
        let mut brand = row().h(76.).center_y().gap(10.);
        if compact {
            brand = brand.center();
        } else {
            brand = brand.pl(10.).pr(4.).child(icon(&icons::LOGO, 32.)).child(
                text(i.t("common.appName"))
                    .font(TextStyle::new(17., 650.))
                    .color(c.text_primary)
                    .grow(1.)
                    .truncate(),
            );
        }
        let sidebar = col()
            .key("sidebar")
            .role("navigation")
            .label(i.t("nav.primary"))
            .h_full()
            .w(if compact { 64. } else { 228. })
            .px(10.)
            .pb(14.)
            .gap(3.)
            .fill(c.bg_sidebar)
            .child(brand.child(collapse))
            .children(
                visible_navigation(self.show_novel_updates)
                    .filter(|(route, _, _)| !matches!(route, Route::Settings(_)))
                    .map(nav),
            )
            .children(self.update_available.then(|| {
                let label = i.t("appUpdate.updateGrimoire");
                Button::new(
                    control(c, compact)
                        .key("app-update")
                        .fill(c.accent_soft)
                        .child(icon(&icons::UPDATES, 19.).color(c.accent))
                        .children(
                            (!compact)
                                .then(|| text(label.clone()).font(BODY).color(c.accent).truncate()),
                        ),
                )
                .label(label)
                .on_press(move |s: &mut S| dispatch(s, ShellAction::Update))
                .build()
            }))
            .child(el().grow(1.))
            .child(
                ToggleRow {
                    label: i.t("nav.incognito"),
                    checked: self.incognito,
                    glyph: &icons::INCOGNITO,
                    compact,
                }
                .build(c, move |s: &mut S| dispatch(s, ShellAction::Incognito))
                .key("incognito"),
            )
            .child(
                ToggleRow {
                    label: i.t("settings.offlineMode"),
                    checked: self.offline,
                    glyph: &icons::OFFLINE,
                    compact,
                }
                .build(c, move |s: &mut S| dispatch(s, ShellAction::Offline))
                .key("offline"),
            )
            .child(
                el().h(15.)
                    .center_y()
                    .px(8.)
                    .child(el().h(1.).w_full().fill(c.border_hairline)),
            )
            .child(nav(NAVIGATION[6]));
        window(
            c,
            i,
            insets,
            row()
                .grow(1.)
                .min_h(0.)
                .child(sidebar)
                .child(el().w(1.).h_full().fill(c.border_hairline))
                .child(
                    col()
                        .key("content")
                        .role("main")
                        .grow(1.)
                        .min_w(0.)
                        .h_full()
                        .child(content),
                ),
        )
    }
}

/// Keep the title centered even when the OS reserves asymmetric caption insets.
pub fn window(c: &Colors, i: &I18n, insets: ChromeInsets, body: El) -> El {
    let bar = row()
        .key("titlebar")
        .h(TITLEBAR)
        .px(insets.leading.max(insets.trailing))
        .center()
        .fill(c.bg_sidebar)
        .window_drag()
        .child(
            text(i.t("common.appName"))
                .font(META)
                .color(c.text_secondary),
        );
    col()
        .w_full()
        .h_full()
        .dir(direction(i))
        .fill(c.bg_canvas)
        .child(bar)
        .child(el().h(1.).fill(c.border_hairline))
        .child(body)
}
