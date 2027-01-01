mod colors;
pub mod components;
pub mod icons;

pub use colors::Colors;
pub use grimoire_core::ColorTheme;
use grimoire_i18n::I18n;
use rune::{Color, Direction, Shadow, Spring, TextStyle};
use rune_kit::{
    BadgeMetrics, ButtonMetrics, BySize, CalloutMetrics, CheckboxColors, CheckboxMetrics,
    ControlSize, DialogMetrics, FieldMetrics, FocusRingMetrics, IconButtonMetrics, Kit,
    MenuCheckPlacement, MenuMetrics, Metrics, Motion, PaletteFocus, PaletteSeed, PopoverMetrics,
    PopupRowMetrics, ProgressMetrics, Radius, SegmentedLook, SegmentedMetrics,
    StandardSwitchMetrics, StateColors, SwitchLook, SwitchMetrics, TextAreaMetrics, Type,
};

pub const TITLEBAR: f32 = if cfg!(target_os = "macos") {
    30.0
} else {
    36.0
};
pub const CAPTION: TextStyle = TextStyle::new(11., 500.).lh(14.);
pub const META: TextStyle = TextStyle::new(12.5, 500.).lh(16.);
pub const BODY: TextStyle = TextStyle::new(13.5, 450.).lh(20.);
pub const TITLE: TextStyle = TextStyle::new(15., 600.).lh(20.);
pub const DISPLAY: TextStyle = TextStyle::new(22., 650.).lh(28.);
pub mod space {
    pub const RHYTHM: [f32; 6] = [4., 8., 12., 16., 24., 32.];
    pub const TOOLBAR: f32 = 44.;
    pub const PAGE: f32 = 24.;
    pub const SECTION: f32 = 24.;
}
pub mod radius {
    pub const CONTROL: f32 = 6.;
    pub const SURFACE: f32 = 10.;
    pub const DIALOG: f32 = 14.;
}
pub mod motion {
    use std::time::Duration;
    pub const POP: Duration = Duration::from_millis(140);
    pub const FADE: Duration = POP;
    pub const SHEET: Duration = Duration::from_millis(220);
}

pub fn direction(i: &I18n) -> Direction {
    if i.is_rtl() {
        Direction::Rtl
    } else {
        Direction::Ltr
    }
}
pub struct Theme {
    pub colors: Colors,
    pub kit: Kit,
}
impl Theme {
    pub fn new(palette: ColorTheme, dark: bool) -> Self {
        Self::new_with(palette, dark, false)
    }

    /// Build the theme with the complete Grimoire token set mapped into `rune_kit::Kit`.
    /// `amoled` applies the legacy pure-black surface overrides while in dark mode.
    pub fn new_with(palette: ColorTheme, dark: bool, amoled: bool) -> Self {
        let colors = Colors::new_with(palette, dark, amoled);
        let mut kit = Kit::from_palette_focus(
            PaletteSeed {
                bg: colors.bg_canvas,
                fg: colors.text_primary,
                accent: colors.accent,
            },
            PaletteFocus::Custom(colors.focus_ring),
        );
        kit.blend_over = Some(colors.bg_canvas);

        // Surfaces, ink, lines and status roles come from the single Grimoire palette.
        let mut c = kit.c;
        c.page = colors.bg_canvas;
        c.bg_base = colors.bg_canvas;
        c.bg_deep = colors.bg_canvas;
        c.layer_01 = colors.bg_surface;
        c.layer_02 = colors.bg_surface_hover;
        c.layer_03 = colors.bg_elevated;
        c.layer_04 = colors.bg_elevated;
        c.bg_inverse = colors.text_primary;
        c.bg_contrast = colors.text_primary;
        c.bg_button_neutral = colors.bg_surface;
        c.bg_icon_button_contrast = colors.accent;
        c.bg_accent = colors.accent;
        c.submit_highlight = Color::WHITE.alpha(0.18);
        c.submit_hover = colors.accent_strong;
        c.submit_fg = colors.accent_fg;
        c.submit_icon = colors.accent_fg;
        c.text_base = colors.text_primary;
        c.text_muted = colors.text_secondary;
        c.text_faint = colors.text_muted;
        c.text_inverse = colors.bg_canvas;
        c.text_contrast = colors.accent_fg;
        c.text_accent = colors.accent;
        c.icon_base = colors.text_primary;
        c.icon_muted = colors.text_secondary;
        c.icon_faint = colors.text_muted;
        c.icon_inverse = colors.bg_canvas;
        c.icon_contrast = colors.accent_fg;
        c.icon_accent = colors.accent;
        c.border_muted = colors.border_hairline;
        c.border_base = colors.border_hairline;
        c.border_strong = colors.border_strong;
        c.border_focus = colors.focus_ring;
        c.hover = colors.row_hover;
        c.pressed = colors.row_active;
        c.contrast_hover = Color::BLACK.alpha(0.12);
        c.contrast_pressed = Color::BLACK.alpha(0.2);
        c.scrim = colors.overlay;
        c.white = Color::WHITE;
        c.black = Color::BLACK;
        c.knob = Color::WHITE;
        c.knob_on = Color::WHITE;
        c.success = StateColors {
            bg: colors.success_soft,
            fg: colors.success,
            border: colors.success.alpha(0.35),
            icon: colors.success,
        };
        c.warning = StateColors {
            bg: colors.warn_soft,
            fg: colors.warn,
            border: colors.warn.alpha(0.35),
            icon: colors.warn,
        };
        c.danger = StateColors {
            bg: colors.danger_soft,
            fg: colors.danger,
            border: colors.danger.alpha(0.35),
            icon: colors.danger,
        };
        c.info = StateColors {
            bg: colors.info_soft,
            fg: colors.info,
            border: colors.info.alpha(0.35),
            icon: colors.info,
        };
        c.surface_base = colors.bg_surface;
        c.surface_weak = colors.bg_surface;
        c.surface_hover = colors.bg_surface_hover;
        c.surface_raised = colors.bg_elevated;
        c.surface_raised_base = colors.bg_elevated;
        c.surface_raised_hover = colors.bg_surface_hover;
        c.surface_float = colors.bg_elevated;
        c.surface_disabled = colors.bg_surface;
        c.border_weak = colors.border_hairline;
        c.border_hover = colors.control_border_hover;
        c.border_active = colors.accent;
        c.border_disabled = colors.border_hairline;
        c.text_strong = colors.text_primary;
        c.text_weak = colors.text_secondary;
        c.text_invert_strong = colors.accent_fg;
        c.icon_weaker = colors.text_muted;
        c.std_border = colors.control_border_hover;
        c.std_icon = colors.text_secondary;
        c.std_icon_invert = colors.bg_canvas;
        c.std_icon_strong = colors.text_primary;
        c.std_text = colors.text_primary;
        kit.c = c;

        // The five-step Grimoire type scale (CAPTION/META/BODY/TITLE/DISPLAY).
        kit.ty = Type {
            ui: BODY,
            ui_medium: TextStyle::new(13.5, 600.).lh(20.),
            ui_compact: TextStyle::new(13.5, 450.).lh(16.),
            small: CAPTION,
            small_medium: META,
            body: TITLE,
            body_medium: TITLE,
            text_small: BODY,
            text_small_medium: TextStyle::new(13.5, 500.).lh(20.),
            text_xsmall: META,
            text_xsmall_medium: META,
            mono: TextStyle::new(12.5, 400.).mono().lh(16.),
        };

        kit.radius = Radius {
            xs: 4.,
            sm: radius::CONTROL,
            md: radius::SURFACE,
            lg: radius::DIALOG,
            xl: radius::DIALOG,
        };

        // Legacy shadow-popover for floating surfaces and the quiet --control-shadow.
        let popover = vec![
            Shadow {
                y: 10.,
                blur: 30.,
                spread: -8.,
                color: Color::BLACK.alpha(0.45),
                ..Default::default()
            },
            Shadow {
                y: 2.,
                blur: 6.,
                spread: -2.,
                color: Color::BLACK.alpha(0.30),
                ..Default::default()
            },
        ];
        let control = vec![colors.control_shadow];
        let elements = vec![Shadow {
            y: 1.,
            blur: 2.,
            spread: 0.,
            color: Color::BLACK.alpha(if dark { 0.30 } else { 0.12 }),
            ..Default::default()
        }];
        let knob = vec![Shadow {
            y: 1.,
            blur: 2.,
            spread: 0.,
            color: Color::BLACK.alpha(0.22),
            ..Default::default()
        }];
        kit.elevation = kit
            .elevation
            .with_input(control.clone());
        kit.elevation.raised = popover.clone();
        kit.elevation.floating = popover.clone();
        kit.elevation.overlay = popover.clone();
        kit.elevation.md = popover;
        kit.elevation.button_neutral = control;
        kit.elevation.button_contrast = elements.clone();
        kit.elevation.elements = elements;
        kit.elevation.switch_off = vec![];
        kit.elevation.switch_on = vec![];
        kit.elevation.knob = knob;
        kit.ring = Some(|c| c.border_base);

        kit.motion = Motion {
            control: Spring::new(motion::POP.as_secs_f32(), 0.0),
            overlay: Spring::new(motion::FADE.as_secs_f32(), 0.0),
            disclosure: Spring::new(motion::SHEET.as_secs_f32(), 0.0),
            hover: None,
            press: None,
        };

        let mut metrics = Metrics::default();
        let button = |height, padding_x, icon| ButtonMetrics {
            height,
            padding_x,
            radius: radius::CONTROL,
            icon,
        };
        metrics.button = Some(BySize {
            mini: button(24., 8., 14.),
            small: button(28., 10., 14.),
            regular: button(32., 12., 14.),
            large: button(36., 16., 16.),
            extra_large: button(36., 16., 16.),
        });
        let icon_button = |size, icon| IconButtonMetrics {
            size,
            radius: radius::CONTROL,
            icon,
        };
        metrics.icon_button = Some(BySize {
            mini: icon_button(24., 14.),
            small: icon_button(28., 16.),
            regular: icon_button(32., 16.),
            large: icon_button(36., 16.),
            extra_large: icon_button(36., 18.),
        });
        let switch = SwitchMetrics {
            track_width: 32.,
            track_height: 18.,
            knob_width: 14.,
            knob_height: 14.,
            inset: 2.,
        };
        metrics.switch = Some(BySize {
            mini: switch,
            small: switch,
            regular: switch,
            large: switch,
            extra_large: switch,
        });
        metrics.switch_look = Some(SwitchLook {
            sheen: false,
            knob_depth: false,
            track_border: 0.,
            track_border_off: colors.control_border_hover,
            track_border_on: colors.accent,
        });
        metrics.field = Some(FieldMetrics {
            height: 32.,
            large_height: 44.,
            padding_x: 10.,
            radius: radius::CONTROL,
            focus_width: 2.,
            focus_offset: 1.,
        });
        metrics.text_area = Some(TextAreaMetrics {
            style: BODY,
            padding: 10.,
        });
        metrics.text_area_min_height = Some(80.);
        metrics.focus_ring = Some(FocusRingMetrics {
            width: 2.,
            offset: 2.,
        });
        metrics.checkbox = Some(CheckboxColors {
            fill: colors.accent,
            border: colors.accent,
            mark: colors.accent_fg,
            unchecked_fill: Some(colors.bg_surface),
            unchecked_border: Some(colors.border_strong),
            size: 16.,
            radius: 4.,
            border_width: 1.,
        });
        metrics.checkbox_metrics = Some(CheckboxMetrics {
            gap: 8.,
            text_gap: 2.,
            label_line_height: 20.,
            description_line_height: 16.,
        });
        metrics.segmented = Some(SegmentedMetrics {
            height: 32.,
            padding_x: 10.,
            radius: radius::SURFACE,
            inset: 2.,
            gap: 2.,
        });
        metrics.segmented_look = Some(SegmentedLook {
            track_fill: colors.bg_surface,
            track_border_width: 0.,
            track_border_color: colors.border_hairline,
            indicator_fill: colors.bg_elevated,
            indicator_border_width: 0.,
            indicator_border_color: colors.border_strong,
            indicator_elevated: false,
            hover_fill: colors.row_hover,
            active_ink: colors.text_primary,
            inactive_ink: colors.text_secondary,
            flat: true,
        });
        metrics.disclosure_header_height = Some(36.);
        metrics.progress = Some(ProgressMetrics {
            height: 4.,
            border_width: 0.,
            track_radius: 999.,
            fill_radius: 999.,
        });
        metrics.divider_thickness = Some(1.);
        metrics.standard_switch = Some(StandardSwitchMetrics {
            track_width: 32.,
            track_height: 18.,
            thumb: 14.,
            inset: 2.,
        });
        metrics.badge = Some(BadgeMetrics {
            height: 16.,
            padding_x: 6.,
            radius: radius::CONTROL,
            border_width: 0.,
        });
        metrics.callout = Some(CalloutMetrics {
            padding_x: 12.,
            padding_y: 10.,
            gap: 10.,
            radius: radius::SURFACE,
            border_width: 1.,
            neutral_fill: Some(colors.bg_surface),
            neutral_border: Some(colors.border_hairline),
        });
        metrics.dialog = Some(DialogMetrics {
            radius: radius::DIALOG,
            padding: 20.,
            title: Some(TITLE),
            fill: Some(colors.bg_elevated),
            border_width: 1.,
            border_color: Some(colors.border_strong),
            close_button_size: Some(ControlSize::Small),
        });
        metrics.popup_row = Some(PopupRowMetrics {
            height: 32.,
            radius: radius::CONTROL,
            selected_fill: Some(colors.row_active),
        });
        metrics.popover = Some(PopoverMetrics {
            min_width: 160.,
            max_width: 320.,
            border_width: 1.,
            border_color: Some(colors.border_strong),
        });
        metrics.menu = Some(MenuMetrics {
            padding: 4.,
            standard_padding: 4.,
            separator_above: 4.,
            separator_below: 4.,
            standard_separator_above: 4.,
            standard_separator_below: 4.,
            standard_inner_border: 1.,
            border_width: 1.,
            border_color: Some(colors.border_strong),
            fill: Some(colors.bg_elevated),
            check_placement: MenuCheckPlacement::Trailing,
            check_color: Some(colors.accent),
            selected_fill: Some(colors.row_active),
        });
        kit.metrics = metrics;
        Self { colors, kit }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn update_offer_is_a_keyboard_button_in_both_sidebar_sizes() {
        use components::{AppShell, ShellAction};
        use rune::{Env, Key, KeyEvent, Runtime};
        for compact in [false, true] {
            let mut rt = Runtime::new(
                (compact, false),
                |s: &(bool, bool), _| {
                    AppShell {
                        colors: &Colors::new(ColorTheme::Default, false),
                        i18n: &I18n::default(),
                        route: grimoire_core::Route::Library,
                        collapsed: s.0,
                        show_novel_updates: false,
                        update_available: true,
                        incognito: false,
                        offline: false,
                    }
                    .build(
                        Default::default(),
                        rune::el(),
                        |s: &mut (bool, bool), action| {
                            s.1 = matches!(action, ShellAction::Update);
                        },
                    )
                },
                (1280., 800.),
                Env::new(false, 1.),
            );
            rt.frame(0.);
            assert!(
                rt.elements()
                    .iter()
                    .any(|e| e.key.as_deref() == Some("app-update")
                        && e.focusable
                        && e.role == "button")
            );
            rt.update(|_, tx| tx.focus("app-update", true));
            rt.frame(0.);
            rt.key(KeyEvent {
                key: Key::Enter,
                mods: Default::default(),
            });
            rt.frame(0.);
            assert!(rt.state.1);
        }
    }

    #[derive(Clone, Copy)]
    struct ShellProbe {
        collapsed: bool,
        toggled: bool,
        insets: rune::ChromeInsets,
        rtl: bool,
    }

    fn shell_probe_view(s: &ShellProbe, _: &mut rune::Cx<ShellProbe>) -> rune::El {
        let colors = Colors::new(ColorTheme::Default, false);
        let i18n = I18n::new(if s.rtl { "ar" } else { "en" });
        components::AppShell {
            colors: &colors,
            i18n: &i18n,
            route: grimoire_core::Route::Library,
            collapsed: s.collapsed,
            show_novel_updates: false,
            update_available: false,
            incognito: false,
            offline: false,
        }
        .build(s.insets, rune::el(), shell_probe_dispatch)
    }

    fn shell_probe_dispatch(s: &mut ShellProbe, action: components::ShellAction) {
        if matches!(action, components::ShellAction::Collapse) {
            s.collapsed = !s.collapsed;
            s.toggled = true;
        }
    }

    #[test]
    fn sidebar_toggle_stays_clickable_under_window_chrome_insets() {
        use rune::{ChromeInsets, Env, Runtime};
        for (name, insets) in [
            ("windows", ChromeInsets::new(0., 138., 32.)),
            ("macos", ChromeInsets::new(78., 0., 28.)),
        ] {
            for rtl in [false, true] {
                for compact in [false, true] {
                    let mut rt = Runtime::new(
                        ShellProbe {
                            collapsed: compact,
                            toggled: false,
                            insets,
                            rtl,
                        },
                        shell_probe_view,
                        (960., 720.),
                        Env::new(rtl, 1.),
                    );
                    rt.frame(0.);
                    let toggle = rt
                        .elements()
                        .into_iter()
                        .find(|e| e.key.as_deref() == Some("sidebar-toggle"))
                        .unwrap_or_else(|| panic!("{name} rtl={rtl} compact={compact}: no toggle"));
                    assert_eq!(
                        (toggle.focusable, toggle.role),
                        (true, "button"),
                        "{name} rtl={rtl} compact={compact}"
                    );
                    let [x, y, w, h] = toggle.rect;
                    assert!(
                        x >= 0. && y >= 0. && x + w <= 960. && y + h <= 720.,
                        "{name} rtl={rtl} compact={compact}: toggle outside window: {toggle:?}"
                    );
                    rt.click("sidebar-toggle");
                    rt.frame(0.);
                    assert!(
                        rt.state.toggled && rt.state.collapsed != compact,
                        "{name} rtl={rtl} compact={compact}: toggle click missed"
                    );
                }
            }
        }
    }

    #[derive(Clone, Copy)]
    struct SelectionProbe {
        insets: rune::ChromeInsets,
        rtl: bool,
        clicked: bool,
    }

    fn selection_probe_click(s: &mut SelectionProbe) {
        s.clicked = true;
    }

    fn selection_probe_dispatch(_: &mut SelectionProbe, _: components::ShellAction) {}

    fn selection_probe_view(s: &SelectionProbe, _: &mut rune::Cx<SelectionProbe>) -> rune::El {
        components::set_chrome_state(s.insets, s.rtl);
        components::set_chrome_sidebar_width(228.);
        let colors = Colors::new(ColorTheme::Default, false);
        let i18n = I18n::new(if s.rtl { "ar" } else { "en" });
        let action = components::ActionButton::Secondary
            .build(&colors, "Remove".into(), selection_probe_click)
            .key("selection-action");
        let content = rune::col().grow(1.).min_h(0.).child(
            components::SelectionBar::new()
                .window_chrome()
                .key("selection-bar")
                .title("Selected")
                .count(1)
                .action(action)
                .build(&colors),
        );
        components::AppShell {
            colors: &colors,
            i18n: &i18n,
            route: grimoire_core::Route::Library,
            collapsed: false,
            show_novel_updates: false,
            update_available: false,
            incognito: false,
            offline: false,
        }
        .build(s.insets, content, selection_probe_dispatch)
    }

    #[test]
    fn selection_bar_action_is_clickable_under_window_chrome_insets() {
        use rune::{ChromeInsets, Env, Runtime};
        let width = 960.;
        let height = 720.;
        for (name, insets) in [
            ("windows", ChromeInsets::new(0., 138., 32.)),
            ("macos", ChromeInsets::new(78., 0., 28.)),
        ] {
            for rtl in [false, true] {
                let mut rt = Runtime::new(
                    SelectionProbe {
                        insets,
                        rtl,
                        clicked: false,
                    },
                    selection_probe_view,
                    (width, height),
                    Env::new(false, 1.),
                );
                rt.frame(0.);
                let action = rt
                    .elements()
                    .into_iter()
                    .find(|e| e.key.as_deref() == Some("selection-action"))
                    .unwrap_or_else(|| panic!("{name} rtl={rtl}: missing selection action"));
                let [x, y, w, h] = action.rect;
                let overlaps = |zone: [f32; 4]| {
                    x < zone[0] + zone[2]
                        && zone[0] < x + w
                        && y < zone[1] + zone[3]
                        && zone[1] < y + h
                };
                assert!(
                    !overlaps([0., 0., insets.leading, insets.height]),
                    "{name} rtl={rtl}: action under leading caption area: {action:?}"
                );
                assert!(
                    !overlaps([
                        width - insets.trailing,
                        0.,
                        insets.trailing,
                        insets.height
                    ]),
                    "{name} rtl={rtl}: action under trailing caption area: {action:?}"
                );
                rt.click("selection-action");
                rt.frame(0.);
                assert!(
                    rt.state.clicked,
                    "{name} rtl={rtl}: selection action click missed"
                );
            }
        }
        components::set_chrome_state(ChromeInsets::default(), false);
        components::set_chrome_sidebar_width(228.);
    }

    #[test]
    fn content_chrome_padding_tracks_sidebar_side() {
        use rune::ChromeInsets;
        // Windows LTR, expanded sidebar: controls cover the content's trailing edge.
        components::set_chrome_sidebar_width(228.);
        components::set_chrome_state(ChromeInsets::new(0., 138., 32.), false);
        assert_eq!(components::content_chrome_padding(), (0., 138.));
        // Windows RTL, expanded sidebar: the 228px right rail covers the 138px caption area.
        components::set_chrome_state(ChromeInsets::new(0., 138., 32.), true);
        assert_eq!(components::content_chrome_padding(), (0., 0.));
        // Windows RTL, compact 60px rail: the remaining 78px of caption buttons spills onto content.
        components::set_chrome_sidebar_width(60.);
        assert_eq!(components::content_chrome_padding(), (78., 0.));
        // macOS LTR, expanded sidebar: traffic lights sit over the left sidebar.
        components::set_chrome_sidebar_width(228.);
        components::set_chrome_state(ChromeInsets::new(78., 0., 28.), false);
        assert_eq!(components::content_chrome_padding(), (0., 0.));
        // macOS LTR, compact rail: 18px of traffic lights spill onto content.
        components::set_chrome_sidebar_width(60.);
        assert_eq!(components::content_chrome_padding(), (18., 0.));
        // macOS-like left inset in RTL always pads the content's left edge.
        components::set_chrome_sidebar_width(228.);
        components::set_chrome_state(ChromeInsets::new(78., 0., 28.), true);
        assert_eq!(components::content_chrome_padding(), (0., 78.));
        // Windows RTL runtime insets put the mirrored caption buttons on the physical left.
        components::set_chrome_sidebar_width(228.);
        components::set_chrome_state(ChromeInsets::new(138., 0., 32.), true);
        assert_eq!(components::content_chrome_padding(), (0., 138.));
        components::set_chrome_state(ChromeInsets::default(), false);
        components::set_chrome_sidebar_width(228.);
    }

    #[test]
    fn kit_maps_the_single_grimoire_design_system() {
        use ColorTheme::*;
        for palette in [Default, Grimoire, Ocean, Sunset, Forest, Rose, Midnight] {
            for dark in [true, false] {
                let c = Colors::new(palette, dark);
                let theme = Theme::new(palette, dark);
                let k = &theme.kit;
                assert_eq!(k.c.page, c.bg_canvas);
                assert_eq!(k.c.bg_base, c.bg_canvas);
                assert_eq!(k.c.bg_deep, c.bg_canvas);
                assert_eq!(k.c.layer_01, c.bg_surface);
                assert_eq!(k.c.layer_02, c.bg_surface_hover);
                assert_eq!(k.c.layer_03, c.bg_elevated);
                assert_eq!(k.c.border_base, c.border_hairline);
                assert_eq!(k.c.border_strong, c.border_strong);
                assert_eq!(k.c.border_focus, c.focus_ring);
                assert_eq!(k.c.hover, c.row_hover);
                assert_eq!(k.c.pressed, c.row_active);
                assert_eq!(k.c.scrim, c.overlay);
                assert_eq!(k.c.text_base, c.text_primary);
                assert_eq!(k.c.text_muted, c.text_secondary);
                assert_eq!(k.c.text_faint, c.text_muted);
                assert_eq!(k.c.icon_base, c.text_primary);
                assert_eq!(k.c.icon_muted, c.text_secondary);
                assert_eq!(k.c.icon_faint, c.text_muted);
                assert_eq!(k.c.bg_accent, c.accent);
                assert_eq!(k.c.text_accent, c.accent);
                assert_eq!(k.c.warning.bg, c.warn_soft);
                assert_eq!(k.c.warning.fg, c.warn);
                assert_eq!(k.c.danger.bg, c.danger_soft);
                assert_eq!(k.c.danger.fg, c.danger);
                assert_eq!(k.c.success.bg, c.success_soft);
                assert_eq!(k.c.success.fg, c.success);
                assert_eq!(k.c.info.bg, c.info_soft);
                assert_eq!(k.c.info.fg, c.info);
                assert_eq!(k.radius.xs, 4.);
                assert_eq!(k.radius.sm, radius::CONTROL);
                assert_eq!(k.radius.md, radius::SURFACE);
                assert_eq!(k.radius.lg, radius::DIALOG);
                assert_eq!(k.radius.xl, radius::DIALOG);
                assert_eq!(k.ty.ui.size, BODY.size);
                assert_eq!(k.ty.ui_medium.size, BODY.size);
                assert_eq!(k.ty.small.size, CAPTION.size);
                assert_eq!(k.ty.small_medium.size, META.size);
                assert_eq!(k.ty.body.size, TITLE.size);
                assert_eq!(k.motion.control.duration, motion::POP.as_secs_f32());
                assert_eq!(k.motion.overlay.duration, motion::FADE.as_secs_f32());
                assert_eq!(k.motion.disclosure.duration, motion::SHEET.as_secs_f32());
                let dialog = k.metrics.dialog.expect("dialog metrics");
                assert_eq!(dialog.radius, 14.);
                assert_eq!(dialog.padding, 20.);
                assert_eq!(dialog.fill, Some(c.bg_elevated));
                assert_eq!(dialog.border_width, 1.);
                assert_eq!(dialog.border_color, Some(c.border_strong));
                let menu = k.metrics.menu.expect("menu metrics");
                assert_eq!(menu.fill, Some(c.bg_elevated));
                assert_eq!(menu.border_color, Some(c.border_strong));
                assert_eq!(menu.border_width, 1.);
                let row = k.metrics.popup_row.expect("popup row metrics");
                assert_eq!(row.height, 32.);
                assert_eq!(row.radius, radius::CONTROL);
                let popover = k.metrics.popover.expect("popover metrics");
                assert_eq!(popover.border_color, Some(c.border_strong));
                assert_eq!(k.metrics.field.expect("field").height, 32.);
                assert_eq!(k.metrics.progress.expect("progress").height, 4.);
                assert_eq!(k.elevation.input(), &[c.control_shadow]);
                assert_eq!(k.elevation.overlay.len(), 2);
                assert_eq!(k.elevation.overlay[0].spread, -8.);
                assert_eq!(k.elevation.overlay[0].blur, 30.);
            }
        }
    }

    #[test]
    fn amoled_overrides_every_dark_surface() {
        for palette in [ColorTheme::Default, ColorTheme::Grimoire, ColorTheme::Ocean] {
            let c = Colors::new_with(palette, true, true);
            assert_eq!(c.bg_sidebar, Color::srgb(0));
            assert_eq!(c.bg_canvas, Color::srgb(0));
            assert_eq!(c.bg_surface, Color::srgb(0x0b0b0f));
            assert_eq!(c.bg_surface_hover, Color::srgb(0x131319));
            assert_eq!(c.bg_elevated, Color::srgb(0x14141b));
            assert_eq!(c.header_glass, Color::srgb(0).alpha(0.86));
            let theme = Theme::new_with(palette, true, true);
            assert_eq!(theme.kit.c.bg_base, c.bg_canvas);
            assert_eq!(theme.kit.c.layer_01, c.bg_surface);
            assert_eq!(theme.kit.c.layer_03, c.bg_elevated);
            assert_ne!(Colors::new(palette, true).bg_canvas, Color::srgb(0));
        }
        let light = Colors::new_with(ColorTheme::Default, false, true);
        assert_eq!(light.bg_canvas, Color::srgb(0xffffff));
    }

    #[test]
    fn text_and_buttons_meet_contrast_in_all_palettes() {
        use ColorTheme::*;
        for palette in [Default, Grimoire, Ocean, Sunset, Forest, Rose, Midnight] {
            for dark in [true, false] {
                let c = Colors::new(palette, dark);
                for text in [c.text_primary, c.text_secondary, c.text_muted] {
                    assert!(text.contrast(c.bg_canvas) >= 4.5, "{palette:?} {dark}");
                }
                assert!(c.accent_fg.contrast(c.accent) >= 4.5);
            }
        }
    }
}
