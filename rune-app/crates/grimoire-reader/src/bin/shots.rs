//! Headless reader scenes: `shots --snap out.png --scene en_light --size 1280x800`.
//! Rune's own CLI renders each scene to a PNG without a window.

use grimoire_reader::model::SpokenRange;
use grimoire_reader::samples::{AR_HTML, EN_HTML, TABLE_HTML, gradient_image, model};
use grimoire_reader::theme::{Palette, ReaderSettings, ReadingMode};
use grimoire_reader::{ReaderLens, ReaderModel, handle_key, reader_view};
use rune::{AppSpec, Cx, El, Tx};

struct Demo {
    reader: ReaderModel,
}

const LENS: ReaderLens<Demo> = ReaderLens { get: |s| &s.reader, get_mut: |s| &mut s.reader };

fn init() -> Demo {
    Demo { reader: model(EN_HTML, "The Lantern Road", 12, 40, ReaderSettings::default()) }
}

fn view(s: &Demo, cx: &mut Cx<Demo>) -> El {
    reader_view(s, cx, LENS)
}

fn on_key(s: &mut Demo, k: &rune::KeyEvent, tx: &mut Tx) -> bool {
    handle_key(&mut s.reader, k, tx)
}

fn poll(s: &mut Demo, t: f64, tx: &mut Tx) -> bool {
    s.reader.poll(t, tx);
    false
}

fn open(s: &mut Demo, html: &str, title: &str, n: usize, palette: Palette, dark: bool, settings: ReaderSettings) {
    let mut m = model(html, title, n, 40, settings);
    m.set_app_theme(palette, dark, false);
    s.reader = m;
}

fn en_light(s: &mut Demo) {
    open(s, EN_HTML, "The Lantern Road", 12, Palette::Ocean, false, ReaderSettings::default());
    s.reader.set_image("illustration-1.png", 960, 420, gradient_image(960, 420));
}

fn en_dark_readaloud(s: &mut Demo) {
    open(s, EN_HTML, "The Lantern Road", 12, Palette::Ocean, true, ReaderSettings::default());
    s.reader.set_image("illustration-1.png", 960, 420, gradient_image(960, 420));
    // The second paragraph of the chapter (ordinal 1) is spoken; "stopped" is the current word.
    s.reader.set_speech(Some(SpokenRange { ordinal: 1, chars: Some((13, 20)) }));
    s.reader.open_find();
    s.reader.set_find_query("road");
}

fn ar_rtl_dark(s: &mut Demo) {
    open(s, AR_HTML, "طريق الفوانيس", 3, Palette::Ocean, true, ReaderSettings::default());
    s.reader.strings = grimoire_reader::ReaderStrings::from(&grimoire_i18n::I18n::new("ar"));
    s.reader.info.book_title = "دروب المسافرين".into();
}

fn table_footnotes_light(s: &mut Demo) {
    open(s, TABLE_HTML, "Field notes", 13, Palette::Ocean, false, ReaderSettings::default());
}

fn paginated_light(s: &mut Demo) {
    let settings = ReaderSettings { mode: ReadingMode::Paginated, ..ReaderSettings::default() };
    open(s, EN_HTML, "The Lantern Road", 12, Palette::Ocean, false, settings);
    s.reader.set_image("illustration-1.png", 960, 420, gradient_image(960, 420));
    s.reader.go_to_page(1);
}

fn main() {
    rune::run(AppSpec {
        poll: Some(poll),
        on_key: Some(on_key),
        scenes: &[
            ("en_light", en_light),
            ("en_dark_readaloud", en_dark_readaloud),
            ("ar_rtl_dark", ar_rtl_dark),
            ("table_footnotes_light", table_footnotes_light),
            ("paginated_light", paginated_light),
        ],
        ..AppSpec::new("Grimoire reader", (1280.0, 800.0), init, view)
    });
}
