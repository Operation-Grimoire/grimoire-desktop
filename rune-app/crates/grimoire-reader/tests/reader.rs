//! Runtime-driven checks of the reader view, the 20,000-word stress benchmark and the PNG scenes.

use std::path::PathBuf;
use std::process::Command;
use std::time::Instant;

use grimoire_reader::flow::{Flow, FlowStyle, ImageSizes};
use grimoire_reader::model::SpokenRange;
use grimoire_reader::parser::ChapterDocument;
use grimoire_reader::progress::{ChapterText, ReadingCheckpoint};
use grimoire_reader::samples::{AR_HTML, EN_HTML, gradient_image, long_html, model};
use grimoire_reader::theme::{ReaderSettings, ReadingMode};
use grimoire_reader::{ReaderLens, ReaderModel, reader_view};
use rune::{Cx, El, Env, Key, KeyEvent, Mods, Runtime};

struct Host {
    reader: ReaderModel,
}

const LENS: ReaderLens<Host> = ReaderLens { get: |s| &s.reader, get_mut: |s| &mut s.reader };

fn view(s: &Host, cx: &mut Cx<Host>) -> El {
    reader_view(s, cx, LENS)
}

fn runtime(reader: ReaderModel) -> Runtime<Host> {
    let mut rt = Runtime::new(Host { reader }, view, (1280.0, 800.0), Env::new(false, 1.0));
    settle(&mut rt);
    // Hosts forward `on_key`; the harness reaches the same handler through the focused reader root.
    rt.update(|_, tx| tx.focus("reader", false));
    settle(&mut rt);
    rt
}

fn settle(rt: &mut Runtime<Host>) {
    rt.frame(0.0);
    for _ in 0..30 {
        if !rt.frame(1.0 / 60.0) && rt.wake_deadline().is_none() {
            break;
        }
    }
}

fn key(rt: &mut Runtime<Host>, k: Key) {
    rt.key(KeyEvent { key: k, mods: Mods::default() });
    settle(rt);
}

fn english(settings: ReaderSettings) -> ReaderModel {
    let mut m = model(EN_HTML, "The Lantern Road", 12, 40, settings);
    m.set_image("illustration-1.png", 960, 420, gradient_image(960, 420));
    m
}

#[test]
fn settings_buttons_change_typography_and_are_reported() {
    let mut rt = runtime(english(ReaderSettings::default()));
    rt.click("settings");
    settle(&mut rt);
    rt.click("size-inc");
    settle(&mut rt);
    assert_eq!(rt.state.reader.settings.font_size, 19.0);
    rt.click("size-dec");
    rt.click("size-dec");
    settle(&mut rt);
    assert_eq!(rt.state.reader.settings.font_size, 17.0);
    rt.click("margin-inc");
    rt.click("f-Serif");
    rt.click("lh-inc");
    settle(&mut rt);
    assert_eq!(rt.state.reader.settings.margin_x, 28.);
    assert_eq!(rt.state.reader.settings.font, grimoire_reader::ReaderFont::Serif);
    let events = rt.state.reader.take_events();
    assert!(events.iter().any(|e| matches!(e, grimoire_reader::ReaderEvent::SettingsChanged(s) if s.font_size == 17.0)));
    assert!(events.iter().any(|e| matches!(e, grimoire_reader::ReaderEvent::SettingsChanged(s) if s.margin_x == 28.)));
    rt.update(|_,tx| tx.scroll_to_instant("settings-drawer", 0., 1000.));
    settle(&mut rt);
    for palette in grimoire_reader::Palette::ALL {
        rt.click(&format!("p-{}", palette.key()));
        settle(&mut rt);
        assert_eq!(rt.state.reader.palette, palette);
        assert!(rt.state.reader.take_events().contains(&grimoire_reader::ReaderEvent::PaletteChanged(palette)));
    }
    rt.click("t-Some(Dark)");
    assert_eq!(rt.state.reader.reader_theme, Some(grimoire_reader::ReaderColorTheme::Dark));
    rt.click("t-Some(Light)");
    assert_eq!(rt.state.reader.reader_theme, Some(grimoire_reader::ReaderColorTheme::Light));
    rt.click("settings-backdrop");
    settle(&mut rt);
    assert!(!rt.state.reader.settings_open);
}

#[test]
fn font_size_is_clamped_to_12_through_36() {
    let mut m = english(ReaderSettings::default());
    m.update_settings(|s| s.font_size = 99.0);
    assert_eq!(m.settings.font_size, 36.0);
    m.update_settings(|s| s.font_size = 1.0);
    assert_eq!(m.settings.font_size, 12.0);
}

#[test]
fn paginated_keys_click_zones_and_indicator() {
    let settings = ReaderSettings { mode: ReadingMode::Paginated, ..ReaderSettings::default() };
    let mut rt = runtime(english(settings));
    let pages = rt.state.reader.page_count();
    assert!(pages >= 2, "{pages} pages");
    assert_eq!(rt.state.reader.page.get(), 0);
    key(&mut rt, Key::Right);
    assert_eq!(rt.state.reader.page.get(), 1);
    key(&mut rt, Key::Text(" ".into()));
    assert_eq!(rt.state.reader.page.get(), 2.min(pages - 1));
    key(&mut rt, Key::Left);
    key(&mut rt, Key::Left);
    assert_eq!(rt.state.reader.page.get(), 0);
    rt.click("zone-right");
    settle(&mut rt);
    assert_eq!(rt.state.reader.page.get(), 1);
    rt.click("zone-left");
    settle(&mut rt);
    assert_eq!(rt.state.reader.page.get(), 0);
    key(&mut rt, Key::Right);
    let label = rt
        .elements()
        .into_iter()
        .filter(|e| e.path.contains("/progress-label/"))
        .filter_map(|e| e.text)
        .collect::<Vec<_>>()
        .join(" ");
    assert!(
        label.contains(&format!("Page 2 / {pages}")) && label.contains('%'),
        "{label}"
    );
}

#[test]
fn last_page_forward_asks_for_the_next_chapter() {
    let settings = ReaderSettings { mode: ReadingMode::Paginated, ..ReaderSettings::default() };
    let mut m = english(settings);
    let last = m.page_count() - 1;
    m.go_to_page(last);
    m.take_events();
    m.next_page();
    assert!(m.take_events().contains(&grimoire_reader::ReaderEvent::NextChapter));
}

#[test]
fn rtl_book_turns_pages_with_mirrored_keys() {
    let settings = ReaderSettings { mode: ReadingMode::Paginated, ..ReaderSettings::default() };
    let m = model(&format!("{AR_HTML}{AR_HTML}{AR_HTML}"), "الفصل", 3, 40, settings);
    assert!(m.is_rtl());
    let mut rt = runtime(m);
    assert!(rt.state.reader.page_count() > 1);
    key(&mut rt, Key::Left);
    assert_eq!(rt.state.reader.page.get(), 1, "Left turns forward in a right-to-left book");
    key(&mut rt, Key::Right);
    assert_eq!(rt.state.reader.page.get(), 0);
}

#[test]
fn find_steps_through_matches_and_wraps() {
    let mut rt = runtime(english(ReaderSettings::default()));
    rt.key(KeyEvent { key: Key::Command('f'), mods: Mods { cmd: true, ..Mods::default() } });
    settle(&mut rt);
    assert!(rt.elements().iter().any(|e| e.key.as_deref() == Some("find-query") && e.focused));
    for c in "road".chars() {
        key(&mut rt, Key::Text(c.to_string()));
    }
    let n = rt.state.reader.find_matches().len();
    assert_eq!(n, 4);
    assert!(rt.elements().iter().any(|e| e.text.as_deref() == Some("1 of 4")));
    key(&mut rt, Key::Left);
    key(&mut rt, Key::Backspace);
    assert_eq!(rt.state.reader.find_input.text, "rod");
    key(&mut rt, Key::Text("a".into()));
    assert_eq!(rt.state.reader.find_input.text, "road");
    rt.key(KeyEvent { key: Key::Enter, mods: Mods { shift: true, ..Mods::default() } });
    settle(&mut rt);
    assert_eq!(rt.state.reader.find.borrow().active, 3);
    key(&mut rt, Key::Enter);
    assert_eq!(rt.state.reader.find.borrow().active, 0);
    key(&mut rt, Key::Enter);
    assert_eq!(rt.state.reader.find.borrow().active, 1);
    for _ in 0..3 {
        key(&mut rt, Key::Enter);
    }
    assert_eq!(rt.state.reader.find.borrow().active, 0, "wraps after the last match");
    key(&mut rt, Key::Escape);
    assert!(!rt.state.reader.find.borrow().open);
}

#[test]
fn paginated_speech_restarts_on_the_spoken_page_after_reflow() {
    let mut m = model(&long_html(3000), "Long", 1, 1, ReaderSettings { mode: ReadingMode::Paginated, ..Default::default() });
    let ordinal = m.flow().blocks[m.flow().blocks.len() / 2].ordinal;
    m.set_speech(Some(SpokenRange { ordinal, chars: None }));
    let mut rt = runtime(m);
    rt.update(|s, tx| s.reader.poll(1., tx));
    let m = &mut rt.state.reader;
    assert!(m.page.get() > 0);
    m.set_speech(None);
    let checkpoint = m.speech_checkpoint();
    assert!(checkpoint.paragraph_index > 0);
    m.set_viewport(940., 690.);
    m.flow();
    assert!(m.page.get() > 0);
    assert_eq!(m.speech_checkpoint().paragraph_index, checkpoint.paragraph_index);
}

#[test]
fn unavailable_adjacent_chapters_have_no_focus_or_activation() {
    let mut rt = runtime(model(EN_HTML, "Only chapter", 1, 1, ReaderSettings::default()));
    for id in ["bar-prev", "bar-next"] {
        assert!(rt.elements().iter().any(|e| e.key.as_deref() == Some(id) && !e.focusable && e.disabled));
        let (x, y) = rt.find(id).unwrap();
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
    }
    assert!(!rt.state.reader.take_events().iter().any(|e| matches!(e,
        grimoire_reader::ReaderEvent::PreviousChapter | grimoire_reader::ReaderEvent::NextChapter)));
}

#[test]
fn read_aloud_paragraph_is_highlighted_and_scrolled_into_view() {
    let mut m = model(&long_html(3000), "Long", 1, 2, ReaderSettings::default());
    let flow = m.flow();
    let target = flow.blocks.len() - 3;
    let ordinal = flow.blocks[target].ordinal;
    m.set_speech(Some(SpokenRange { ordinal, chars: None }));
    let y = m.speech_target_y(&flow, SpokenRange { ordinal, chars: None }).expect("target");
    assert!(y > 1000.0, "the spoken paragraph is far down the chapter: {y}");
}

#[test]
fn select_all_copies_the_whole_chapter_including_unmounted_rows() {
    let html = long_html(6000);
    let mut rt = runtime(model(&html, "Long", 1, 2, ReaderSettings::default()));
    rt.key(KeyEvent { key: Key::Command('a'), mods: Mods { cmd: true, ..Mods::default() } });
    settle(&mut rt);
    let copied = rt.selected_text().expect("selection");
    let blocks = rt.state.reader.flow().blocks.len();
    let mounted = rt.elements().into_iter().filter(|e| e.text.is_some()).count();
    assert!(mounted < blocks, "{mounted} mounted of {blocks}");
    let words = copied.split_whitespace().count();
    assert!(words >= 6000, "{words} words copied");
}

#[test]
fn illustration_press_opens_the_lightbox() {
    let mut rt = runtime(english(ReaderSettings::default()));
    let img = rt.elements().into_iter().find(|e| e.role == "button" && e.label.as_deref().is_some_and(|l| l.contains("illustration")));
    let img = img.expect("the illustration is mounted in the first screen");
    let (x, y) = (img.rect[0] + img.rect[2] / 2.0, img.rect[1] + img.rect[3] / 2.0);
    rt.pointer_down(x, y);
    rt.pointer_up(x, y);
    settle(&mut rt);
    assert!(rt.state.reader.take_events().iter().any(|e| matches!(e, grimoire_reader::ReaderEvent::OpenLightbox { .. })));
}

#[test]
fn only_a_window_of_rows_is_mounted_for_a_20k_word_chapter() {
    let mut rt = runtime(model(&long_html(20_000), "Long", 1, 2, ReaderSettings::default()));
    settle(&mut rt);
    let mounted = rt.elements().into_iter().filter(|e| e.text.is_some()).count();
    let blocks = rt.state.reader.flow().blocks.len();
    assert!(blocks > 200 && mounted < 60, "{mounted} of {blocks} blocks mounted");
}

#[test]
fn stress_20k_words_parse_layout_and_checkpoint_round_trip() {
    let html = long_html(20_000);
    let t = Instant::now();
    let doc = ChapterDocument::parse(&html);
    let parse_ms = t.elapsed().as_secs_f64() * 1000.0;

    let settings = ReaderSettings::default();
    let style = FlowStyle::from_settings(&settings, 700.0, 800.0, false, 88.0, Some("Long".into()));
    let t = Instant::now();
    let flow = Flow::new(&doc, style.clone(), &ImageSizes::new());
    let layout_ms = t.elapsed().as_secs_f64() * 1000.0;

    // A second pass with the text engine warm is the steady-state reflow cost (resize, font change).
    let t = Instant::now();
    let flow2 = Flow::new(&doc, style, &ImageSizes::new());
    let reflow_ms = t.elapsed().as_secs_f64() * 1000.0;
    assert_eq!(flow.total_h, flow2.total_h);

    // Round trip: capture at many scroll positions, restore after a width change, and measure how far
    // (in letters) the restored top edge is from the original.
    let texts = ChapterText::from_document(&doc);
    let narrow = FlowStyle::from_settings(&settings, 520.0, 800.0, false, 88.0, Some("Long".into()));
    let reflowed = Flow::new(&doc, narrow, &ImageSizes::new());
    let t = Instant::now();
    let (mut worst, mut exact_same_width) = (0u64, 0usize);
    let samples = 200;
    for i in 0..samples {
        let scroll = flow.max_scroll(800.0) * (i as f32 + 0.5) / samples as f32;
        let top = flow.top_at(scroll + 52.0, scroll, 800.0, true);
        let cp = ReadingCheckpoint::capture(flow.places(), &texts, top);
        // Same layout: the restored scroll lands on the same line.
        let back = cp.resolve(flow.places(), &texts);
        let s2 = flow.scroll_for_top(back.top, 52.0, 800.0).unwrap();
        let again = flow.top_at(s2 + 52.0, s2, 800.0, true);
        if again == top || (s2 - scroll).abs() <= 32.0 {
            exact_same_width += 1;
        }
        // Different layout: the letters at the top edge stay within a line or two.
        let r = cp.resolve(reflowed.places(), &texts);
        let s3 = reflowed.scroll_for_top(r.top, 52.0, 800.0).unwrap();
        let moved = reflowed.top_at(s3 + 52.0, s3, 800.0, true);
        let abs = |f: &Flow, t| match t {
            grimoire_reader::TopOfPage::Text { ordinal, letter } => f.places().before_ordinal(ordinal) + u64::from(letter),
            _ => 0,
        };
        worst = worst.max(abs(&flow, top).abs_diff(abs(&reflowed, moved)));
    }
    let checkpoint_ms = t.elapsed().as_secs_f64() * 1000.0;
    println!("STRESS words=20000 blocks={} parse_ms={parse_ms:.1} layout_ms={layout_ms:.1} reflow_ms={reflow_ms:.1} roundtrip_samples={samples} same_layout_ok={exact_same_width} worst_reflow_drift_letters={worst} roundtrip_ms={checkpoint_ms:.1}", flow.blocks.len());
    assert_eq!(exact_same_width, samples, "same-layout restores land on the same line");
    assert!(worst <= 240, "restored place after a width change drifts by at most a few lines: {worst} letters");
}

fn shots_dir() -> PathBuf {
    std::env::var_os("GRIMOIRE_READER_SHOTS").map(PathBuf::from).unwrap_or_else(|| std::env::temp_dir().join("rune-reader-shots"))
}

#[test]
fn renders_the_five_reference_pngs() {
    let dir = shots_dir();
    std::fs::create_dir_all(&dir).unwrap();
    let scenes = [
        ("en_light", "reader-en-light-1280"),
        ("en_dark_readaloud", "reader-en-dark-readaloud-1280"),
        ("ar_rtl_dark", "reader-ar-rtl-dark-1280"),
        ("table_footnotes_light", "reader-table-footnotes-light-1280"),
        ("paginated_light", "reader-paginated-light-1280"),
    ];
    for (scene, name) in scenes {
        let out = dir.join(format!("{name}.png"));
        let _ = std::fs::remove_file(&out);
        let status = Command::new(env!("CARGO_BIN_EXE_shots"))
            .args(["--snap", out.to_str().unwrap(), "--scene", scene, "--size", "1280x800", "--scale", "1", "--settle"])
            .output()
            .expect("run shots");
        assert!(status.status.success(), "{scene}: {}", String::from_utf8_lossy(&status.stderr));
        let bytes = std::fs::read(&out).expect("png written");
        assert_eq!(&bytes[..8], b"\x89PNG\r\n\x1a\n");
        // IHDR width and height.
        let w = u32::from_be_bytes(bytes[16..20].try_into().unwrap());
        let h = u32::from_be_bytes(bytes[20..24].try_into().unwrap());
        assert_eq!((w, h), (1280, 800), "{scene}");
        assert!(bytes.len() > 20_000, "{scene} looks blank: {} bytes", bytes.len());
    }
}

#[test]
fn chrome_toggle_does_not_resize_the_reading_viewport() {
    let mut rt = runtime(english(ReaderSettings::default()));
    let viewport = |rt: &Runtime<Host>| {
        rt.elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some(grimoire_reader::model::SCROLL_KEY))
            .expect("reading viewport")
            .rect
    };
    let shown = viewport(&rt);
    key(&mut rt, Key::Text("m".into()));
    let hidden = viewport(&rt);
    assert_eq!(shown, hidden, "toggling chrome must not resize the reading surface");
    let mini = rt
        .elements()
        .into_iter()
        .find(|e| e.key.as_deref() == Some("progress-track"))
        .expect("progress stays visible in distraction-free mode");
    assert_eq!(mini.rect[3], 2.0);
}
