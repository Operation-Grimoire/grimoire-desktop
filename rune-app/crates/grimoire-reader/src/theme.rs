//! Reader colors and typography settings.
//!
//! Colors are taken from `src/index.css` (the seven Grimoire palettes, light and dark, with the
//! optional AMOLED black) and from `READER_THEMES` in `ReaderView.tsx` (the reader's own Light,
//! Sepia, Dark and Black themes that override the app palette).

use rune::Color;
use serde::{Deserialize, Serialize};

/// The seven Grimoire palettes (`data-palette` in `index.css`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum Palette {
    #[default]
    Default,
    Grimoire,
    Ocean,
    Sunset,
    Forest,
    Rose,
    Midnight,
}

impl Palette {
    pub const ALL: [Palette; 7] = [
        Palette::Default,
        Palette::Grimoire,
        Palette::Ocean,
        Palette::Sunset,
        Palette::Forest,
        Palette::Rose,
        Palette::Midnight,
    ];

    pub fn key(self) -> &'static str {
        match self {
            Palette::Default => "palette.default",
            Palette::Grimoire => "palette.grimoire",
            Palette::Ocean => "palette.ocean",
            Palette::Sunset => "palette.sunset",
            Palette::Forest => "palette.forest",
            Palette::Rose => "palette.rose",
            Palette::Midnight => "palette.midnight",
        }
    }
}

/// The reader's own color themes (`ReaderColorTheme`); `None` follows the app palette.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum ReaderColorTheme {
    Light,
    Sepia,
    Dark,
    Black,
}

/// Every color the reader paints with.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ThemeColors {
    pub dark: bool,
    /// Page background.
    pub bg: Color,
    /// Body text.
    pub fg: Color,
    /// Secondary text (progress label, captions, footnotes).
    pub muted: Color,
    /// Hairlines.
    pub border: Color,
    /// Top and bottom bar background.
    pub bar_bg: Color,
    /// Accent (links, active find match, progress fill).
    pub accent: Color,
    /// Text on top of an accent fill.
    pub accent_fg: Color,
    /// Soft accent wash (spoken paragraph, hovered controls).
    pub accent_soft: Color,
    /// Raised surfaces: drawer, code blocks, table header.
    pub surface: Color,
}

fn c(rgb: u32) -> Color {
    Color::srgb(rgb)
}

fn ca(r: u8, g: u8, b: u8, a: f32) -> Color {
    Color::srgb_u8(r, g, b).alpha(a)
}

/// The palette's colors in the app's light or dark theme (`amoled` only affects dark).
pub fn palette_colors(palette: Palette, dark: bool, amoled: bool) -> ThemeColors {
    if dark {
        let (bg, surface, text_primary, muted, accent, accent_fg, border, bar) = match palette {
            Palette::Default => (0x111116, 0x17171f, 0xf3f3f7, 0x9090a1, 0xd0bcff, 0x1d1038, ca(255, 255, 255, 0.075), 0x111116),
            Palette::Grimoire => (0x07100b, 0x0d1a13, 0xd7e8db, 0x7d9d8b, 0x7cffb2, 0x003920, ca(124, 255, 178, 0.09), 0x07100b),
            Palette::Ocean => (0x0c131a, 0x121c26, 0xf3f3f7, 0x8b9aa8, 0x82cfff, 0x00344c, ca(255, 255, 255, 0.075), 0x0c131a),
            Palette::Sunset => (0x16100d, 0x201713, 0xf3f3f7, 0xa59188, 0xffb59a, 0x5c1900, ca(255, 255, 255, 0.075), 0x16100d),
            Palette::Forest => (0x0e150f, 0x152017, 0xf3f3f7, 0x87a58c, 0x8fd587, 0x003a05, ca(255, 255, 255, 0.075), 0x0e150f),
            Palette::Rose => (0x170f13, 0x21161c, 0xf3f3f7, 0xa98e9c, 0xffb1c5, 0x640030, ca(255, 255, 255, 0.075), 0x170f13),
            Palette::Midnight => (0x0e101b, 0x151828, 0xf3f3f7, 0x9196ac, 0xbbc3ff, 0x0a1a8b, ca(255, 255, 255, 0.075), 0x0e101b),
        };
        let (bg, surface, bar) = if amoled { (0x000000, 0x0b0b0f, 0x000000) } else { (bg, surface, bar) };
        ThemeColors {
            dark: true,
            bg: c(bg),
            fg: c(text_primary),
            muted: c(muted),
            border,
            bar_bg: c(bar).alpha(0.9),
            accent: c(accent),
            accent_fg: c(accent_fg),
            accent_soft: c(accent).alpha(0.16),
            surface: c(surface),
        }
    } else {
        let (bg, surface, text_primary, muted, accent, border) = match palette {
            Palette::Default => (0xffffff, 0xf2f2f6, 0x14141b, 0x616172, 0x6650a4, ca(15, 15, 25, 0.085)),
            Palette::Grimoire => (0xf4fbf5, 0xe6f2e9, 0x161d17, 0x4d6654, 0x006c44, ca(0, 57, 32, 0.09)),
            Palette::Ocean => (0xf8fbfd, 0xe8f0f6, 0x14141b, 0x53626e, 0x00658e, ca(15, 15, 25, 0.085)),
            Palette::Sunset => (0xfdfaf8, 0xf4eae5, 0x14141b, 0x6b5951, 0xa53a0a, ca(15, 15, 25, 0.085)),
            Palette::Forest => (0xf8fbf7, 0xe9f1e8, 0x14141b, 0x4f654c, 0x276a2a, ca(15, 15, 25, 0.085)),
            Palette::Rose => (0xfdf9fb, 0xf4e7ec, 0x14141b, 0x70545f, 0xb3265d, ca(15, 15, 25, 0.085)),
            Palette::Midnight => (0xf9f9fd, 0xeaecf6, 0x14141b, 0x585d75, 0x3c4aba, ca(15, 15, 25, 0.085)),
        };
        ThemeColors {
            dark: false,
            bg: c(bg),
            fg: c(text_primary),
            muted: c(muted),
            border,
            bar_bg: c(bg).alpha(0.9),
            accent: c(accent),
            accent_fg: c(0xffffff),
            accent_soft: c(accent).alpha(0.12),
            surface: c(surface),
        }
    }
}

/// The reader's fixed themes from `READER_THEMES`; the accent still follows `palette`.
pub fn reader_theme_colors(theme: ReaderColorTheme, palette: Palette) -> ThemeColors {
    let accent = palette_colors(palette, theme.is_dark(), false);
    let (bg, fg, muted, border, bar, surface) = match theme {
        ReaderColorTheme::Light => (0xffffff, 0x1a1a1f, 0x6d6d7a, ca(0, 0, 0, 0.085), c(0xffffff).alpha(0.9), 0xf2f2f6),
        ReaderColorTheme::Sepia => (0xfbf0d9, 0x4a3728, 0x7d654e, ca(74, 55, 40, 0.13), c(0xfbf0d9).alpha(0.92), 0xf2e4c4),
        ReaderColorTheme::Dark => (0x16161d, 0xd8dae6, 0x7e8094, ca(255, 255, 255, 0.085), c(0x16161d).alpha(0.9), 0x1e1e28),
        ReaderColorTheme::Black => (0x000000, 0xcccccc, 0x7a7a7a, ca(255, 255, 255, 0.1), c(0x000000).alpha(0.92), 0x0b0b0f),
    };
    ThemeColors {
        dark: theme.is_dark(),
        bg: c(bg),
        fg: c(fg),
        muted: c(muted),
        border,
        bar_bg: bar,
        accent: accent.accent,
        accent_fg: accent.accent_fg,
        accent_soft: accent.accent_soft,
        surface: c(surface),
    }
}

impl ReaderColorTheme {
    pub fn is_dark(self) -> bool {
        matches!(self, ReaderColorTheme::Dark | ReaderColorTheme::Black)
    }
}

/// `resolveReaderTheme`: the reader's own theme when set, else the app's light/dark palette.
pub fn resolve_theme(
    reader: Option<ReaderColorTheme>,
    palette: Palette,
    app_dark: bool,
    amoled: bool,
) -> ThemeColors {
    match reader {
        Some(t) => reader_theme_colors(t, palette),
        None => palette_colors(palette, app_dark, amoled),
    }
}

/// Reading font choice.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum ReaderFont {
    /// The UI sans (Inter).
    #[default]
    Default,
    /// A serif stack ([`crate::fonts::SERIF`]), led by the bundled Newsreader.
    Serif,
    Monospace,
    /// A family by name, installed or registered with [`crate::ReaderModel::add_font_bytes`].
    Custom(String),
}

/// Text alignment (`ReaderTextAlign`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum TextAlign {
    /// Start of the line: left in LTR, right in RTL.
    #[default]
    Auto,
    Left,
    Right,
    Center,
    Justify,
}

/// How the reader moves through a chapter.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum ReadingMode {
    #[default]
    Continuous,
    Paginated,
}

/// Width presets (`READER_WIDTH_PX`).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum ReaderWidth {
    Narrow,
    Standard,
    Wide,
    Full,
}

impl ReaderWidth {
    pub fn px(self) -> f32 {
        match self {
            ReaderWidth::Narrow => 580.0,
            ReaderWidth::Standard => 700.0,
            ReaderWidth::Wide => 860.0,
            ReaderWidth::Full => 1040.0,
        }
    }
}

/// Typography and layout settings (`DesktopReaderSettings` plus width, margins and mode).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ReaderSettings {
    /// 12–36 px.
    pub font_size: f32,
    /// Line height times ten (17 = 1.7).
    pub line_height_times10: u32,
    /// Gap between paragraphs in px.
    pub paragraph_spacing: f32,
    pub font: ReaderFont,
    pub align: TextAlign,
    /// Maximum text column width in px.
    pub max_width: f32,
    /// Minimum horizontal margin on each side in px.
    pub margin_x: f32,
    pub mode: ReadingMode,
    /// Right-to-left layout for the whole book; `None` detects it from the chapter text.
    pub rtl: Option<bool>,
    pub hide_inline_images: bool,
    #[serde(default)]
    pub show_book_percent: bool,
    pub show_chapter_percent: bool,
}

impl Default for ReaderSettings {
    fn default() -> Self {
        Self {
            font_size: 18.0,
            line_height_times10: 17,
            paragraph_spacing: 14.0,
            font: ReaderFont::Default,
            align: TextAlign::Auto,
            max_width: ReaderWidth::Standard.px(),
            margin_x: 24.0,
            mode: ReadingMode::Continuous,
            rtl: None,
            hide_inline_images: false,
            show_book_percent: false,
            show_chapter_percent: true,
        }
    }
}

impl ReaderSettings {
    pub const MIN_FONT_SIZE: f32 = 12.0;
    pub const MAX_FONT_SIZE: f32 = 36.0;

    /// Settings with every value clamped to its supported range.
    pub fn sanitized(mut self) -> Self {
        self.font_size = if self.font_size.is_finite() { self.font_size.clamp(Self::MIN_FONT_SIZE, Self::MAX_FONT_SIZE) } else { 18.0 };
        self.line_height_times10 = self.line_height_times10.clamp(10, 30);
        self.paragraph_spacing = if self.paragraph_spacing.is_finite() { self.paragraph_spacing.clamp(0.0, 64.0) } else { 14.0 };
        self.max_width = if self.max_width.is_finite() { self.max_width.clamp(320.0, 1400.0) } else { 700.0 };
        self.margin_x = if self.margin_x.is_finite() { self.margin_x.clamp(0.0, 200.0) } else { 24.0 };
        self
    }

    /// Line height in px.
    pub fn line_height(&self) -> f32 {
        (self.font_size * self.line_height_times10 as f32 / 10.0).round()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seven_palettes_light_and_dark_differ() {
        assert_eq!(Palette::ALL.len(), 7);
        for p in Palette::ALL {
            let (l, d) = (palette_colors(p, false, false), palette_colors(p, true, false));
            assert!(l.bg.luminance() > 0.8, "{p:?} light bg");
            assert!(d.bg.luminance() < 0.05, "{p:?} dark bg");
            // Body text keeps AA contrast on its own background.
            assert!(l.fg.contrast(l.bg) >= 7.0 && d.fg.contrast(d.bg) >= 7.0, "{p:?}");
            assert!(l.muted.contrast(l.bg) >= 4.5 && d.muted.contrast(d.bg) >= 4.5, "{p:?} muted");
        }
        assert_eq!(palette_colors(Palette::Ocean, true, true).bg, Color::srgb(0x000000));
    }

    #[test]
    fn reader_themes_override_the_app_palette() {
        let sepia = resolve_theme(Some(ReaderColorTheme::Sepia), Palette::Ocean, true, false);
        assert_eq!(sepia.bg, Color::srgb(0xfbf0d9));
        assert!(!sepia.dark);
        assert_eq!(resolve_theme(None, Palette::Ocean, true, false), palette_colors(Palette::Ocean, true, false));
    }

    #[test]
    fn settings_clamp_to_supported_ranges() {
        let s = ReaderSettings { font_size: 99.0, line_height_times10: 0, paragraph_spacing: -3.0, ..Default::default() }.sanitized();
        assert_eq!((s.font_size, s.line_height_times10, s.paragraph_spacing), (36.0, 10, 0.0));
        assert_eq!(ReaderSettings::default().line_height(), 31.0);
    }
}
