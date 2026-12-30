mod colors;
pub mod components;
pub mod icons;

pub use colors::Colors;
pub use grimoire_core::ColorTheme;
use grimoire_i18n::I18n;
use rune::{Direction, TextStyle};
use rune_kit::{Kit, PaletteSeed};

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
        let colors = Colors::new(palette, dark);
        let mut kit = Kit::from_palette(PaletteSeed {
            bg: colors.bg_canvas,
            fg: colors.text_primary,
            accent: colors.accent,
        });
        kit.c.text_faint = colors.text_muted;
        kit.c.text_weak = colors.text_secondary;
        kit.c.border_weak = colors.border_strong;
        kit.elevation = kit.elevation.with_input(vec![rune::Shadow {
            spread: 1.,
            color: colors.text_secondary,
            ..Default::default()
        }]);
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
