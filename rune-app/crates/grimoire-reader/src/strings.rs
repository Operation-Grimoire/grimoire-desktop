//! Resolve the host catalog once per locale change, outside the render loop.
use crate::Palette;
use grimoire_i18n::I18n;

macro_rules! reader_strings {
    ($($field:ident => $key:literal),+ $(,)?) => {
        pub struct ReaderStrings {
            pub locale: &'static str,
            pub rtl: bool,
            palettes: [String; 7],
            $(pub(crate) $field: String,)+
        }

        impl From<&I18n> for ReaderStrings {
            fn from(i: &I18n) -> Self {
                Self {
                    locale: i.locale(),
                    rtl: i.is_rtl(),
                    palettes: Palette::ALL.map(|p| i.t(p.key())),
                    $($field: i.t($key),)+
                }
            }
        }
    };
}

reader_strings! {
    theme_hint => "settings.readerThemeHint",
    mark_read => "reader.markRead",
    mark_unread => "reader.markUnread",
    toggle_controls => "shortcuts.distractionFree",
    next_page => "reader.nextPage",
    prev_page => "reader.previousPage",
    previous_chapter => "reader.previousChapter",
    next_chapter => "reader.nextChapter",
    end_of_chapters => "reader.endOfChapters",
    back => "common.back",
    search => "common.search",
    read_aloud => "reader.readAloud",
    chapters => "reader.chapters",
    no_matches => "reader.noMatches",
    previous_match => "reader.previousMatch",
    next_match => "reader.nextMatch",
    find_position => "reader.findPosition",
    margins => "reader.margins",
    choose_file => "detail.chooseFile",
    stop => "readAloud.stop",
    find_placeholder => "reader.findPlaceholder",
    reveal_illustration => "reader.revealIllustration",
    view_illustration => "reader.viewIllustration",
    preview => "lightbox.preview",
    loading => "common.loading",
    retry_image => "detail.downloadFailedRetry",
    settings => "nav.settings",
    close_find => "reader.closeFind",
    width_narrow => "settings.widthNarrow",
    width_standard => "settings.widthStandard",
    width_wide => "settings.widthWide",
    width_full => "settings.widthFull",
    auto => "settings.auto",
    align_left => "settings.alignLeft",
    align_center => "settings.alignCenter",
    align_justify => "settings.alignJustify",
    align_right => "settings.alignRight",
    font_sans => "settings.fontSans",
    font_serif => "settings.fontSerif",
    font_mono => "settings.fontMono",
    scroll => "reader.scroll",
    pages => "reader.pages",
    left_to_right => "reader.leftToRight",
    right_to_left => "reader.rightToLeft",
    reader_light => "settings.readerLight",
    reader_sepia => "settings.readerSepia",
    reader_dark => "settings.readerDark",
    reader_black => "settings.readerBlack",
    decrease_named => "settings.decreaseNamed",
    increase_named => "settings.increaseNamed",
    font_size => "settings.fontSize",
    line_height => "settings.lineHeight",
    paragraph_spacing => "settings.paragraphSpacing",
    typeface => "settings.typeface",
    reading_width => "settings.readingWidth",
    alignment => "reader.alignmentNovel",
    direction => "reader.direction",
    reading_mode => "reader.readingMode",
    reader_theme => "settings.readerTheme",
    color_palette => "settings.colorPalette",
    chapter_position => "reader.chapterPosition",
    page_position => "reader.pagePosition",
    book_progress => "reader.bookProgress",
    chapter_progress => "reader.chapterProgress",
}

impl Default for ReaderStrings {
    fn default() -> Self {
        Self::from(&I18n::default())
    }
}

impl ReaderStrings {
    pub(crate) fn palette(&self, p: Palette) -> &str {
        &self.palettes[p as usize]
    }

    pub(crate) fn chapter(&self, current: usize, total: usize) -> String {
        position(&self.chapter_position, current, total)
    }

    pub(crate) fn page(&self, current: usize, total: usize) -> String {
        position(&self.page_position, current, total)
    }

    pub(crate) fn percent(&self, value: impl ToString) -> String {
        self.chapter_progress
            .replace("{percent}", &value.to_string())
    }
}

fn position(template: &str, current: usize, total: usize) -> String {
    template
        .replace("{current}", &current.to_string())
        .replace("{total}", &total.to_string())
}
