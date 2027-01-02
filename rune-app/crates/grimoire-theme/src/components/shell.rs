//! Window chrome, sidebar and app shell shared by every view.
use super::{IconButton, IconButtonKind, StatusToggle, ToggleTone};
use crate::icons;
use crate::{BODY, Colors, TITLE, direction, radius};
use grimoire_core::{Route, SettingsTab};
use grimoire_i18n::I18n;
use rune::{ChromeInsets, El, Icon, TextStyle, col, el, icon, row, text};
use rune_headless::Button as HeadlessButton;
use std::cell::{Cell, RefCell};

thread_local! {
    static CHROME: RefCell<(ChromeInsets, bool)> =
        RefCell::new((ChromeInsets::default(), false));
    static SIDEBAR_WIDTH: Cell<f32> = const { Cell::new(228.) };
}

/// Publish the window's chrome insets and layout direction for the current view build so
/// `PageHeader` can keep controls clear of the OS window buttons.
pub fn set_chrome_state(insets: ChromeInsets, rtl: bool) {
    CHROME.with(|cell| *cell.borrow_mut() = (insets, rtl));
}

/// Publish the sidebar's current width so caption clearance reflects how much of the window
/// edge the sidebar covers (the compact 60px rail leaves more of a trailing caption area exposed).
pub fn set_chrome_sidebar_width(width: f32) {
    SIDEBAR_WIDTH.with(|cell| {
        cell.set(if width.is_finite() { width.max(0.) } else { 228. });
    });
}

pub(crate) fn chrome_state() -> (ChromeInsets, bool) {
    CHROME.with(|cell| *cell.borrow())
}

/// Inline start/end padding a full-width content bar needs so OS window buttons do not cover its
/// controls. Pass the values to `.pl(..)` and `.pr(..)` and use `El::window_drag()` on
/// top-of-content headers. Under RTL, `.pl`/`.pr` swap physical sides, so the values are swapped
/// here to keep the reserved space on the physical edges where the caption buttons sit.
pub fn content_chrome_padding() -> (f32, f32) {
    let (insets, rtl) = chrome_state();
    let sidebar = SIDEBAR_WIDTH.with(|cell| cell.get());
    if rtl {
        let left = insets.leading;
        let right = (insets.trailing - sidebar).max(0.);
        (right, left)
    } else {
        (
            (insets.leading - sidebar).max(0.),
            insets.trailing,
        )
    }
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
        .chain(extra.then_some((Route::NovelUpdates, "nu.title", &icons::BOOK_OPEN)))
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
        let rtl = i.is_rtl();
        let active = match self.route {
            Route::Settings(_) => Route::Settings(SettingsTab::Appearance),
            Route::BookDetail(_) | Route::Reader { .. } => Route::Library,
            route => route,
        };
        let nav_item = |(route, key, glyph): (Route, &'static str, &'static Icon)| {
            let selected = active == route;
            let label = i.t(key);
            let mut face = row()
                .w_full()
                .h(32.)
                .center_y()
                .gap(10.)
                .radius(radius::CONTROL)
                .hover_fill(c.row_hover)
                .hover_group()
                .focus_ring(2., 1., c.focus_ring);
            if compact {
                face = face.center();
            } else {
                face = face.px(10.);
            }
            if selected {
                face = face.fill(c.row_active);
            }
            face = face
                .child(
                    icon(glyph, 17.)
                        .color(if selected { c.accent } else { c.text_secondary })
                        .group_color(c.accent)
                        .a11y_hidden(),
                )
                .children((!compact).then(|| {
                    text(label.clone())
                        .grow(1.)
                        .min_w(0.)
                        .truncate()
                        .font(if selected {
                            TextStyle {
                                weight: 500.,
                                ..BODY
                            }
                        } else {
                            BODY
                        })
                        .color(if selected {
                            c.text_primary
                        } else {
                            c.text_secondary
                        })
                        .group_color(c.text_primary)
                }));
            if compact {
                face = face.help(label.clone());
            }
            let mut built = HeadlessButton::new(face)
                .label(label)
                .pressed(selected)
                .on_press(move |s: &mut S| dispatch(s, ShellAction::Navigate(route)))
                .build();
            built = built.key(key);
            built
        };
        let collapse_label = i.t(if compact {
            "nav.expandSidebar"
        } else {
            "nav.collapseSidebar"
        });
        let collapse = IconButton::new(&icons::PANEL, collapse_label)
            .variant(IconButtonKind::Ghost)
            .size(super::ActionSize::Sm)
            .tooltip(i.t(if compact {
                "nav.expandSidebar"
            } else {
                "nav.collapseSidebar"
            }))
            .mirror_in_rtl(true)
            .key("sidebar-toggle")
            .build(c, move |s: &mut S| dispatch(s, ShellAction::Collapse));
        let logo = {
            let mut mark = el()
                .size(28., 28.)
                .center()
                .child(icon(&icons::LOGO, 28.).a11y_hidden());
            if c.logo_edge.a > 0. {
                mark = mark.border(1., c.logo_edge).radius(6.);
            }
            mark
        };
        let side_inset = if rtl { insets.trailing } else { insets.leading };
        let mut brand = row()
            .key("sidebar-brand")
            .h(52.)
            .w_full()
            .gap(10.)
            .center_y()
            .window_drag();
        if compact {
            brand = brand.center().child(logo);
        } else {
            brand = brand
                .px(6.)
                .child(logo)
                .child(
                    text(i.t("common.appName"))
                        .font(TextStyle {
                            tracking: -0.225,
                            ..TITLE
                        })
                        .color(c.text_primary)
                        .grow(1.)
                        .min_w(0.)
                        .truncate(),
                )
                .child(collapse.clone());
        }
        let mut sidebar = col()
            .key("sidebar")
            .role("navigation")
            .label(i.t("nav.primary"))
            .h_full()
            .w(if compact { 60. } else { 228. })
            .px(if compact { 8. } else { 12. })
            .pb(12.)
            .gap(2.)
            .fill(c.bg_sidebar);
        if side_inset > 0. {
            sidebar = sidebar.child(
                el().key("sidebar-chrome-spacer")
                    .h(insets.height)
                    .w_full()
                    .window_drag(),
            );
        }
        sidebar = sidebar.child(brand);
        if compact {
            sidebar = sidebar.child(
                row()
                    .key("sidebar-expand")
                    .w_full()
                    .h(32.)
                    .justify_center()
                    .child(collapse),
            );
        }
        sidebar = sidebar.children(
            visible_navigation(self.show_novel_updates)
                .filter(|(route, _, _)| !matches!(route, Route::Settings(_)))
                .map(nav_item),
        );
        if self.update_available {
            let label = i.t("appUpdate.updateGrimoire");
            let mut face = row()
                .w_full()
                .h(32.)
                .center_y()
                .gap(10.)
                .radius(radius::CONTROL)
                .fill(c.accent_soft)
                .hover_fill(c.accent_soft)
                .focus_ring(2., 1., c.focus_ring);
            if compact {
                face = face.center();
            } else {
                face = face.px(10.);
            }
            face = face.child(icon(&icons::UPDATES, 17.).color(c.accent).a11y_hidden());
            if !compact {
                face = face.child(
                    text(label.clone())
                        .font(BODY)
                        .color(c.accent)
                        .truncate(),
                );
            } else {
                face = face.help(label.clone());
            }
            let update = HeadlessButton::new(face)
                .label(label)
                .on_press(move |s: &mut S| dispatch(s, ShellAction::Update))
                .build()
                .key("app-update");
            sidebar = sidebar.child(update);
        }
        sidebar = sidebar
            .child(el().grow(1.))
            .child(
                StatusToggle {
                    label: i.t("nav.incognito"),
                    checked: self.incognito,
                    glyph: &icons::INCOGNITO,
                    compact,
                    tone: ToggleTone::Accent,
                    tooltip: i.t(if self.incognito {
                        "nav.incognitoOnTooltip"
                    } else {
                        "nav.incognitoOffTooltip"
                    }),
                }
                .build(c, move |s: &mut S| dispatch(s, ShellAction::Incognito))
                .key("incognito"),
            )
            .child(
                StatusToggle {
                    label: i.t("settings.offlineMode"),
                    checked: self.offline,
                    glyph: &icons::OFFLINE,
                    compact,
                    tone: ToggleTone::Warn,
                    tooltip: i.t(if self.offline {
                        "nav.offlineTitle"
                    } else {
                        "nav.onlineTitle"
                    }),
                }
                .build(c, move |s: &mut S| dispatch(s, ShellAction::Offline))
                .key("offline"),
            )
            .child(
                el().h(15.)
                    .center_y()
                    .px(4.)
                    .child(el().h(1.).w_full().fill(c.border_hairline)),
            )
            .child(nav_item(NAVIGATION[6]));
        col()
            .w_full()
            .h_full()
            .dir(direction(i))
            .fill(c.bg_canvas)
            .child(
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
/// Used by the immersive reader and startup recovery, which own their top chrome.
pub fn window(c: &Colors, i: &I18n, insets: ChromeInsets, body: El) -> El {
    let bar = row()
        .key("titlebar")
        .h(crate::TITLEBAR)
        .px(insets.leading.max(insets.trailing))
        .center()
        .fill(c.bg_sidebar)
        .window_drag()
        .child(
            text(i.t("common.appName"))
                .font(crate::META)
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
