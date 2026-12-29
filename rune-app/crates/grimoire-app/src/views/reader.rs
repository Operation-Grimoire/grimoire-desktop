//! The reader owns layout and progress timers. This adapter owns the chapter identity
//! and the conversion between the JVM projection and the reader's model.
use super::{State, modals, settings};
use core::{Command, ReaderState, Route};
use grimoire_core as core;
use grimoire_reader as reader;
use reader::{
    ChapterDocument, ChapterInfo, ProgressEvent, ReaderEvent, ReaderModel, ReaderWidth,
    ReadingCheckpoint, ReadingMode, TopOfPage, progress::MarkAsReadRule,
};
use rune::{Cx, El, KeyEvent, Tx};

#[derive(Default)]
pub(crate) struct Session {
    pub model: ReaderModel,
    identity: Option<(Route, Option<i64>)>,
    pub(super) speech: super::speech::Speech,
    requested: std::collections::HashSet<String>,
    lightbox: Option<(String, String)>,
    picking: bool,
    pending_advance: Option<Route>,
}

impl Session {
    pub(crate) fn stop(&mut self) {
        self.speech.stop();
    }
}

fn top(value: &core::TopOfPage) -> TopOfPage {
    match *value {
        core::TopOfPage::Start => TopOfPage::Start,
        core::TopOfPage::End => TopOfPage::End,
        core::TopOfPage::Text { ordinal, letter } => TopOfPage::Text {
            ordinal: ordinal.max(0) as u32,
            letter: letter.max(0) as u32,
        },
        core::TopOfPage::Image {
            ordinal,
            scrolled_past,
        } => TopOfPage::Image {
            ordinal: ordinal.max(0) as u32,
            scrolled_past,
        },
    }
}

fn restore(m: &ReaderState) -> Option<ReadingCheckpoint> {
    let v = m.restore_viewport.as_ref()?;
    let paragraph_index = v.index.max(0) as u32;
    let char_offset = v.offset.max(0) as u32;
    Some(ReadingCheckpoint {
        paragraph_index,
        char_offset,
        fraction: v.place.or(v.fraction).unwrap_or_default(),
        snippet: String::new(),
        top: v.top.as_ref().map(top).unwrap_or(if v.end {
            TopOfPage::End
        } else {
            TopOfPage::Text {
                ordinal: paragraph_index,
                letter: char_offset,
            }
        }),
    })
}

pub fn document(m: &ReaderState) -> ChapterDocument {
    use reader::parser::ReaderPage as Page;
    let pages = m
        .pages
        .iter()
        .map(|p| match p {
            core::ReaderPage::Text {
                ordinal,
                text,
                html,
            } => Page::Text {
                ordinal: *ordinal as u32,
                text: text.clone(),
                html: html.clone(),
            },
            core::ReaderPage::Image { ordinal, url } => Page::Image {
                ordinal: *ordinal as u32,
                url: url.clone(),
            },
            core::ReaderPage::Separator { ordinal } => Page::Separator {
                ordinal: *ordinal as u32,
            },
        })
        .collect::<Vec<_>>();
    ChapterDocument::from_pages(&pages)
}

fn configure(r: &mut ReaderModel, m: &ReaderState, p: &core::DesktopPreferences) {
    use core::{
        ColorTheme as C, MarkAsReadStrategy as Rule, ReaderColorTheme as T, ReaderFont as F,
        ReaderTextAlign as A,
    };
    use reader::{Palette, ReaderColorTheme, ReaderFont, TextAlign};
    let d = &m.reader_settings;
    let palette = match m.appearance.color_theme {
        C::Default => Palette::Default,
        C::Ocean => Palette::Ocean,
        C::Sunset => Palette::Sunset,
        C::Rose => Palette::Rose,
        C::Forest => Palette::Forest,
        C::Midnight => Palette::Midnight,
        C::Grimoire => Palette::Grimoire,
    };
    r.set_app_theme(
        palette,
        m.appearance.theme_mode == core::ThemeMode::Dark,
        p.pure_black,
    );
    r.follow_system = m.appearance.theme_mode == core::ThemeMode::System;
    r.reader_theme = d.color_theme.map(|t| match t {
        T::Light => ReaderColorTheme::Light,
        T::Dark => ReaderColorTheme::Dark,
        T::Sepia => ReaderColorTheme::Sepia,
        T::Black => ReaderColorTheme::Black,
    });
    r.mark_rule = match d.mark_as_read_strategy {
        Rule::Percent => MarkAsReadRule::Percent {
            threshold: d.mark_as_read_threshold as u32,
        },
        Rule::ParagraphsFromEnd => MarkAsReadRule::ParagraphsFromEnd {
            paragraphs: d.mark_as_read_paragraphs_from_end as u32,
        },
        Rule::AtEnd => MarkAsReadRule::AtEnd,
    };
    r.settings = reader::ReaderSettings {
        font_size: d.font_size as f32,
        line_height_times10: d.line_height_times10 as u32,
        paragraph_spacing: d.paragraph_spacing as f32,
        font: p
            .custom_font
            .clone()
            .map(ReaderFont::Custom)
            .unwrap_or(match d.font {
                F::Default => ReaderFont::Default,
                F::Serif => ReaderFont::Serif,
                F::Monospace => ReaderFont::Monospace,
            }),
        align: match d.text_align {
            A::Auto => TextAlign::Auto,
            A::Left => TextAlign::Left,
            A::Right => TextAlign::Right,
            A::Center => TextAlign::Center,
            A::Justify => TextAlign::Justify,
        },
        max_width: match p.reader_width.as_deref() {
            Some("narrow") => ReaderWidth::Narrow,
            Some("wide") => ReaderWidth::Wide,
            Some("full") => ReaderWidth::Full,
            _ => ReaderWidth::Standard,
        }
        .px(),
        margin_x: p.margins.unwrap_or(24) as f32,
        rtl: p.reader_rtl,
        mode: if p.paginated {
            ReadingMode::Paginated
        } else {
            ReadingMode::Continuous
        },
        hide_inline_images: d.hide_inline_images,
        show_chapter_percent: d.show_chapter_percent,
    }
    .sanitized();
}

pub(crate) fn receive(s: &mut State, m: &ReaderState) {
    let (Route::Reader { .. }, Some(book), Some(ch)) = (s.route, &m.book, &m.chapter) else {
        if s.reader.identity.is_some() || s.reader.pending_advance.is_some() {
            s.reader = Session::default();
        }
        return;
    };
    if m.pages.is_empty() {
        if s.reader.identity.is_some_and(|(route, _)| route != s.route) {
            // Loading a new chapter can take several projections. Never keep
            // reading the old one or apply its progress to the new route.
            let pending = s.reader.speech.advance.then_some(s.route);
            s.reader = Session {
                pending_advance: pending,
                ..Default::default()
            };
        }
        return;
    }
    let identity = (s.route, m.restore_viewport.as_ref().and_then(|v| v.seq));
    let r = &mut s.reader.model;
    if r.strings.locale != s.i18n.locale() {
        r.strings = reader::ReaderStrings::from(&s.i18n);
    }
    configure(r, m, &s.settings.prefs);
    if s.reader.identity == Some(identity) {
        if r.info.incognito == m.history_recording {
            r.set_recording(m.history_recording);
        }
        return;
    }
    let chapters = book.chapters.as_deref().unwrap_or_default();
    let index = chapters
        .iter()
        .position(|c| c.url == ch.url)
        .unwrap_or_default();
    let info = ChapterInfo {
        title: ch.name.clone(),
        number: index + 1,
        total: chapters.len(),
        has_previous: index > 0,
        has_next: index + 1 < chapters.len(),
        read: chapters.get(index).and_then(|c| c.read).unwrap_or(false),
        incognito: !m.history_recording,
        book_title: book.novel.title.clone(),
    };
    let auto = s.reader.pending_advance.take() == Some(s.route)
        || (s.reader.speech.advance
            && s.reader.identity.is_some_and(|(route, _)| route != s.route));
    s.reader.speech.stop();
    s.reader.identity = Some(identity);
    s.reader.lightbox = None;
    s.reader.picking = false;
    s.reader.requested.clear();
    r.chrome_visible = !s.settings.prefs.hide_chrome;
    r.open_chapter(document(m), info, restore(m).as_ref());
    // A flush from the old document may never be attributed to its successor.
    r.take_events();
    if auto {
        s.reader.speech.start(r, &s.settings.prefs);
    }
}

fn save_settings(s: &mut State, st: reader::ReaderSettings) {
    use core::{ReaderColorTheme as T, ReaderFont as F, ReaderTextAlign as A};
    use reader::{ReaderColorTheme, ReaderFont, TextAlign};
    let Some(m) = s.startup.state.as_ref() else {
        return;
    };
    let mut d = m.reader_settings.clone();
    d.font_size = st.font_size as i64;
    d.line_height_times10 = st.line_height_times10.into();
    d.paragraph_spacing = st.paragraph_spacing as i64;
    d.font = match st.font {
        ReaderFont::Default => F::Default,
        ReaderFont::Custom(_) => d.font,
        ReaderFont::Serif => F::Serif,
        ReaderFont::Monospace => F::Monospace,
    };
    d.text_align = match st.align {
        TextAlign::Auto => A::Auto,
        TextAlign::Left => A::Left,
        TextAlign::Right => A::Right,
        TextAlign::Center => A::Center,
        TextAlign::Justify => A::Justify,
    };
    d.color_theme = s.reader.model.reader_theme.map(|t| match t {
        ReaderColorTheme::Light => T::Light,
        ReaderColorTheme::Dark => T::Dark,
        ReaderColorTheme::Sepia => T::Sepia,
        ReaderColorTheme::Black => T::Black,
    });
    settings::save(s, |p| {
        if !matches!(st.font, ReaderFont::Custom(_)) {
            p.custom_font = None;
        }
        p.reader_width = Some(
            match st.max_width as u32 {
                580 => "narrow",
                860 => "wide",
                1040 => "full",
                _ => "standard",
            }
            .into(),
        );
        p.margins = Some(st.margin_x as i64);
        p.paginated = st.mode == ReadingMode::Paginated;
        p.reader_rtl = st.rtl;
    });
    s.send(Command::SetReaderSettings(d));
}

pub fn progress(m: &ReaderState, event: ProgressEvent) -> Option<Command> {
    let b = m.book.as_ref()?;
    let source_id = b.source_id.clone();
    let novel_url = b.novel_url.clone();
    let chapter_url = m.chapter.as_ref()?.url.clone();
    Some(match event {
        ProgressEvent::Save {
            checkpoint: c,
            recording,
            final_save,
        } => Command::Position {
            source_id,
            novel_url,
            chapter_url,
            paragraph: c.paragraph_index.into(),
            offset: c.char_offset.into(),
            progress: c.fraction,
            recording: recording && m.history_recording,
            final_save,
            top: match c.top {
                TopOfPage::Start => core::TopOfPage::Start,
                TopOfPage::End => core::TopOfPage::End,
                TopOfPage::Text { ordinal, letter } => core::TopOfPage::Text {
                    ordinal: ordinal.into(),
                    letter: letter.into(),
                },
                TopOfPage::Image {
                    ordinal,
                    scrolled_past,
                } => core::TopOfPage::Image {
                    ordinal: ordinal.into(),
                    scrolled_past,
                },
            },
        },
        _ if !m.history_recording => return None,
        ProgressEvent::ChapterRead => Command::MarkCurrentChapterRead {
            source_id,
            novel_url,
            chapter_url,
            after_scroll: true,
        },
        ProgressEvent::ReadingPaused => Command::ReadingPaused,
    })
}

pub(crate) fn flush(s: &mut State) {
    if s.reader.identity.is_none() {
        return;
    }
    s.reader.model.flush_progress();
    for e in s.reader.model.take_events() {
        if let ReaderEvent::Progress(p) = e
            && let Some(cmd) = s.startup.state.as_ref().and_then(|m| progress(m, p))
        {
            s.send(cmd);
        }
    }
    s.send(Command::FlushPosition);
}

pub(crate) fn poll(s: &mut State, t: f64, tx: &mut Tx) -> bool {
    settings::register_font(s, tx);
    if !matches!(s.route, Route::Reader { .. }) {
        return false;
    }
    let session = &mut s.reader;
    session.model.poll(t, tx);
    let changed = session
        .speech
        .poll(&mut session.model, &s.settings.prefs, tx);
    let events = s.reader.model.take_events();
    let dirty = !events.is_empty();
    for event in events {
        match event {
            ReaderEvent::Progress(p) => {
                if let Some(cmd) = s.startup.state.as_ref().and_then(|m| progress(m, p)) {
                    s.send(cmd)
                }
            }
            ReaderEvent::Back => s.send(Command::Back),
            ReaderEvent::OpenChapterPicker | ReaderEvent::OpenToc => s.reader.picking = true,
            ReaderEvent::PreviousChapter => s.send(Command::ReadPrevious),
            ReaderEvent::NextChapter => s.send(Command::ReadNext),
            ReaderEvent::SettingsChanged(st) => save_settings(s, st),
            ReaderEvent::ToggleReadAloud => s
                .reader
                .speech
                .toggle(&mut s.reader.model, &s.settings.prefs),
            ReaderEvent::OpenUrl(url) => {
                s.error = grimoire_platform::desktop::open_external(&url).is_err()
            }
            ReaderEvent::RequestImage(src) => request_image(s, src),
            ReaderEvent::OpenLightbox { src, alt } => s.reader.lightbox = Some((src, alt)),
            ReaderEvent::FootnoteOpened(_) => {}
        }
    }
    if dirty {
        tx.wake_after(std::time::Duration::from_millis(1));
    }
    dirty || changed
}

pub(crate) fn key(s: &mut State, k: &KeyEvent, tx: &mut Tx) -> bool {
    if s.reader.lightbox.is_some() || s.reader.picking {
        return false;
    }
    if modals::key(s, k, tx) {
        return true;
    }
    if !matches!(s.route, Route::Reader { .. }) || s.modals.dialog.is_some() {
        return false;
    }
    if s.reader.speech.choosing_voice && k.key == rune::Key::Escape {
        s.reader.speech.choosing_voice = false;
        return true;
    }
    let find_open = s.reader.model.find.borrow().open;
    if !find_open
        && !k.mods.cmd
        && let rune::Key::Text(ch) = &k.key
    {
        match ch.as_str() {
            "c" => s.reader.picking = true,
            "t" => s.reader.model.settings_open = !s.reader.model.settings_open,
            "r" if s.reader.model.speech.is_none() => s
                .reader
                .speech
                .start(&mut s.reader.model, &s.settings.prefs),
            _ => {
                return s
                    .reader
                    .speech
                    .command(&mut s.reader.model, &s.settings.prefs, ch);
            }
        }
        return true;
    }
    if reader::handle_key(&mut s.reader.model, k, tx) {
        return true;
    }
    if k.key == rune::Key::Escape {
        s.send(Command::Back);
        return true;
    }
    false
}

pub(crate) fn view(s: &State, cx: &mut Cx<State>) -> El {
    if s.reader.model.document().blocks.is_empty() {
        let key = match s.startup.state.as_deref() {
            Some(m) if m.error.is_some() || s.error => "errors.actionFailed",
            Some(m) if m.busy => "controls.loadingChapter",
            _ => "readAloud.noReadableText",
        };
        let theme = s.reader.model.theme();
        let back = s.i18n.t("reader.backToBook");
        return rune::col()
            .w_full()
            .h_full()
            .center()
            .gap(14.)
            .fill(theme.bg)
            .child(rune::text(s.i18n.t(key)).color(theme.fg))
            .child(
                rune::el()
                    .focusable(true)
                    .role("button")
                    .label(back.clone())
                    .padding(10.)
                    .radius(8.)
                    .fill(theme.accent_soft)
                    .child(rune::text(back).color(theme.accent))
                    .on_press(|s: &mut State| s.send(Command::Back)),
            );
    }
    let lens = reader::ReaderLens {
        get: |s: &State| &s.reader.model,
        get_mut: |s| &mut s.reader.model,
    };
    let mut root = reader::reader_view(s, cx, lens);
    if s.reader.model.speech.is_some()
        && !s.reader.model.find.borrow().open
        && !s.reader.model.settings_open
    {
        let (width, height) = cx.window_size();
        let theme = s.reader.model.theme();
        let pause = if s.reader.speech.paused() {
            ("▶", "readAloud.resume")
        } else {
            ("Ⅱ", "readAloud.pause")
        };
        let mut controls = rune::row()
            .absolute((width - 362.) / 2., height - 104.)
            .dir(if s.i18n.is_rtl() {
                rune::Direction::Rtl
            } else {
                rune::Direction::Ltr
            })
            .label(s.i18n.t("readAloud.controls"))
            .key("speech-controls")
            .gap(4.)
            .px(6.)
            .py(6.)
            .radius(14.)
            .fill(theme.surface)
            .border(1., theme.border);
        let (prev, next) = if s.i18n.is_rtl() {
            ("›", "‹")
        } else {
            ("‹", "›")
        };
        for (action, (glyph, label)) in [
            (",", (prev, "readAloud.previousParagraph")),
            ("p", pause),
            (".", (next, "readAloud.nextParagraph")),
            ("r", ("■", "readAloud.stop")),
        ] {
            controls = controls.child(
                rune::el()
                    .key(label)
                    .role("button")
                    .focusable(true)
                    .label(s.i18n.t(label))
                    .size(43., 35.)
                    .center()
                    .radius(9.)
                    .hover_fill(theme.accent_soft)
                    .child(
                        rune::text(glyph)
                            .color(theme.accent)
                            .font(rune::TextStyle::new(19., 600.)),
                    )
                    .on_press(move |s: &mut State| {
                        s.reader
                            .speech
                            .command(&mut s.reader.model, &s.settings.prefs, action);
                    }),
            );
        }
        let system = s.i18n.t("readAloud.systemVoice");
        let selected = s.settings.prefs.voice.as_ref();
        let voice_label = s.i18n.t("readAloud.voice");
        let voice = rune::el()
            .key("speech-voice")
            .size(156., 35.)
            .center()
            .role("button")
            .focusable(true)
            .label(voice_label.clone())
            .hover_fill(theme.accent_soft)
            .child(
                rune::text(selected.unwrap_or(&system).clone())
                    .truncate()
                    .color(theme.fg),
            )
            .on_press(|s: &mut State| {
                s.reader.speech.choosing_voice = !s.reader.speech.choosing_voice;
            });
        root = root.child(controls.child(voice));
        if s.reader.speech.choosing_voice {
            let mut list = rune::col().w_full().gap(3.);
            for (index, name) in std::iter::once(None)
                .chain(s.settings.voices.iter().map(Some))
                .enumerate()
            {
                let label = name.unwrap_or(&system).clone();
                let value = name.cloned();
                list = list.child(
                    rune::el()
                        .key(format!("speech-voice-{index}"))
                        .role("button")
                        .label(label.clone())
                        .focusable(true)
                        .a11y_selected(name == selected)
                        .w_full()
                        .h(34.)
                        .px(8.)
                        .center_y()
                        .hover_fill(theme.accent_soft)
                        .child(rune::text(label).truncate().color(if name == selected {
                            theme.accent
                        } else {
                            theme.fg
                        }))
                        .on_press(move |s: &mut State| {
                            settings::save(s, |prefs| prefs.voice = value.clone());
                            s.reader
                                .speech
                                .voice_changed(&mut s.reader.model, &s.settings.prefs);
                        }),
                );
            }
            root = root.child(
                rune::col()
                    .key("speech-voices")
                    .label(voice_label)
                    .absolute((width - 362.) / 2., height - 354.)
                    .w(362.)
                    .h(244.)
                    .padding(8.)
                    .radius(12.)
                    .fill(theme.surface)
                    .border(1., theme.border)
                    .scroll(rune::ScrollSpec::default())
                    .child(list),
            );
        }
    }
    if let Some(key) = s
        .reader
        .speech
        .error
        .or(s.error.then_some("errors.actionFailed"))
    {
        root = root.child(
            rune::text(s.i18n.t(key))
                .absolute(20., 68.)
                .color(s.reader.model.theme().fg)
                .fill(s.reader.model.theme().surface)
                .px(12.)
                .py(8.),
        );
    }
    if s.reader.picking
        && let Some(model) = s.startup.state.as_ref()
    {
        let height = (cx.window_size().1 - 100.).min(640.);
        let mut layer = Vec::new();
        let theme =
            grimoire_theme::Theme::new(model.appearance.color_theme, s.reader.model.theme().dark);
        let colors = theme.colors;
        let list = rune::col().w_full().virtual_rows(
            chapters(s).len(),
            40.,
            |_: &State, n| format!("chapter-{n}").into(),
            move |s: &State, n| {
                let Some(chapter) = chapters(s).get(n) else {
                    return rune::el();
                };
                let name = if chapter.name.trim().is_empty() {
                    s.i18n
                        .t_args("bookLocker.chapter", &[("number", &(n + 1).to_string())])
                } else {
                    chapter.name.clone()
                };
                let selected = n + 1 == s.reader.model.info.number;
                let url = chapter.url.clone();
                rune::el()
                    .role("button")
                    .label(name.clone())
                    .w_full()
                    .h(40.)
                    .px(16.)
                    .center_y()
                    .focusable(true)
                    .hover_fill(colors.bg_canvas)
                    .child(
                        rune::text(name)
                            .truncate()
                            .dir(rune::Direction::Auto)
                            .color(if selected {
                                colors.accent
                            } else {
                                colors.text_primary
                            }),
                    )
                    .on_press(move |s: &mut State| {
                        s.reader.picking = false;
                        if !selected {
                            s.send(Command::Read {
                                chapter_url: url.clone(),
                            });
                        }
                    })
            },
        );
        grimoire_theme::components::ModalDialog::new("chapter-picker", s.i18n.t("reader.chapters"))
            .open(true)
            .width(520.)
            .height(height)
            .close_label(s.i18n.t("reader.closeChapters"))
            .on_close(|s: &mut State| s.reader.picking = false)
            .child(
                rune::col()
                    .w_full()
                    .h(height - 90.)
                    .scroll(rune::ScrollSpec::default())
                    .child(list),
            )
            .build(&theme.kit, &mut layer);
        root = root.children(layer);
    }
    if let Some((src, alt)) = &s.reader.lightbox
        && let Some(image) = s.reader.model.image(src)
    {
        let mut layer = Vec::new();
        let (w, h) = cx.window_size();
        let t = grimoire_theme::Theme::new(
            s.startup.state.as_ref().unwrap().appearance.color_theme,
            s.reader.model.theme().dark,
        );
        grimoire_theme::components::ModalDialog::new("illustration", alt.clone())
            .open(true)
            .width(w - 80.)
            .height(h - 80.)
            .close_label(s.i18n.t("common.close"))
            .on_close(|s: &mut State| s.reader.lightbox = None)
            .child(
                rune::el()
                    .w_full()
                    .h(h - 180.)
                    .pixels_fit(&image.pixels, rune::SurfaceFit::Fit),
            )
            .build(&t.kit, &mut layer);
        root = root.children(layer);
    }
    root
}

fn chapters(s: &State) -> &[core::Chapter] {
    s.startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .and_then(|book| book.chapters.as_deref())
        .unwrap_or_default()
}

fn request_image(s: &mut State, src: String) {
    let cache = s.covers.clone();
    if !s.reader.requested.insert(src.clone()) {
        return;
    }
    let identity = s.reader.identity;
    let key = src.clone();
    s.background(
        async move {
            let bytes = if src.starts_with("data:") {
                super::library::inline_raster(&src, 16 * 1024 * 1024)?.into()
            } else {
                cache?.get(&src).await.ok()?
            };
            rune::decode_rgba_scaled(bytes, 1280, rune::ImageLimits::new())
                .await
                .ok()
        },
        move |s, data| {
            if s.reader.identity != identity {
                return;
            }
            s.reader.requested.remove(&key);
            if let Some((w, h, rgba)) = data {
                s.reader.model.set_image(&key, w, h, rgba);
            } else {
                s.reader.model.image_failed(key);
            }
        },
    );
}

pub(crate) fn scene(s: &mut State, ar: bool) {
    use reader::samples::{AR_HTML, EN_HTML, gradient_image, model};
    s.scene(if ar { "ar" } else { "en" }, false);
    s.route = Route::Reader {
        novel_id: 1,
        chapter_id: 2,
    };
    let mut r = if ar {
        model(AR_HTML, "طريق الفوانيس", 3, 40, Default::default())
    } else {
        model(EN_HTML, "The Lantern Road", 12, 40, Default::default())
    };
    r.strings = reader::ReaderStrings::from(&s.i18n);
    r.set_app_theme(reader::Palette::Ocean, true, false);
    if ar {
        r.info.book_title = "دروب المسافرين".into();
        r.settings.font_size = 21.;
    } else {
        r.set_image("illustration-1.png", 960, 420, gradient_image(960, 420));
        r.set_speech(Some(reader::SpokenRange {
            ordinal: 1,
            chars: Some((13, 20)),
        }));
    }
    s.reader.model = r;
}

#[cfg(test)]
mod tests {
    use super::*;
    use grimoire_core::{Chapter, ReaderPage, SavedBook, ViewName};
    use std::sync::Arc;
    fn projection() -> ReaderState {
        let chapter = Chapter {
            name: "One".into(),
            url: "chapter/1".into(),
            ..Default::default()
        };
        let mut m = ReaderState {
            view: ViewName::Reader,
            history_recording: true,
            book: Some(SavedBook {
                source_id: "-17".into(),
                novel_url: "volume".into(),
                chapters: Some(vec![chapter.clone(), Chapter::default()]),
                ..Default::default()
            }),
            chapter: Some(chapter),
            pages: (0..100)
                .map(|ordinal| ReaderPage::Text {
                    ordinal,
                    text: format!("Page {ordinal}"),
                    html: Some(format!("<p>Page <em>{ordinal}</em></p>")),
                })
                .collect(),
            ..Default::default()
        };
        m.reader_settings.font_size = 21;
        m.reader_settings.line_height_times10 = 17;
        m.appearance.color_theme = core::ColorTheme::Forest;
        m
    }
    #[test]
    fn reader_voice_selection_updates_preferences_and_stop_clears_controls() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(true, 1.));
        rt.update(|s, _| {
            scene(s, false);
            s.settings.voices = vec!["A voice".into()];
        });
        rt.frame(0.);
        rt.click("speech-voice");
        rt.frame(0.);
        assert!(rt.find("speech-voices").is_some());
        rt.click("speech-voice-1");
        rt.frame(0.);
        assert_eq!(rt.state.settings.prefs.voice.as_deref(), Some("A voice"));
        assert!(rt.find("speech-voices").is_none());
        rt.click("readAloud.stop");
        rt.frame(0.);
        assert!(rt.state.reader.model.speech.is_none());
        assert!(rt.find("speech-controls").is_none());
    }

    #[test]
    fn locale_change_preserves_the_open_document() {
        let mut s = State::default();
        s.scene("en", false);
        let mut snap = s.startup.clone();
        snap.state = Some(Arc::new(projection()));
        s.receive(snap.clone());
        s.reader.model.open_find();
        s.reader.model.set_find_query("Page");
        s.i18n.set_locale("ar");
        s.receive(snap);
        assert!(s.reader.model.strings.rtl);
        assert_eq!(s.reader.model.find.borrow().query, "Page");
    }

    #[test]
    fn localized_chapter_picker_mounts_inside_reader() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(true, 1.));
        rt.update(|s, _| {
            s.scene("ar", false);
            let mut snap = s.startup.clone();
            snap.state = Some(Arc::new(projection()));
            s.receive(snap);
            s.reader.picking = true;
        });
        rt.frame(0.);
        assert!(rt.find("chapter-picker-dialog").is_some());
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.label.as_deref() == Some("One"))
        );
    }

    #[test]
    fn pushes_preserve_reading_place_and_apply_preferences() {
        let mut s = State::default();
        s.scene("en", false);
        s.settings.prefs.paginated = true;
        s.settings.prefs.margins = Some(36);
        s.settings.prefs.reader_width = Some("wide".into());
        let mut m = projection();
        let mut snap = s.startup.clone();
        snap.state = Some(Arc::new(m.clone()));
        s.receive(snap.clone());
        assert_eq!(s.reader.model.palette, reader::Palette::Forest);
        assert!(s.reader.model.follow_system);
        assert!(s.reader.model.info.has_next);
        let st = &s.reader.model.settings;
        assert_eq!(st.mode, ReadingMode::Paginated);
        assert_eq!((st.max_width, st.margin_x, st.font_size), (860., 36., 21.));
        s.reader.model.go_to_page(1);
        m.history_recording = false;
        m.appearance.theme_mode = core::ThemeMode::Dark;
        snap.state = Some(Arc::new(m));
        s.receive(snap);
        assert_eq!(s.reader.model.page.get(), 1);
        assert!(s.reader.model.info.incognito && s.reader.model.app_dark);
    }

    #[test]
    fn incognito_never_reports_completion_or_sync_and_keeps_private_position() {
        let mut m = projection();
        m.history_recording = false;
        assert!(progress(&m, ProgressEvent::ChapterRead).is_none());
        assert!(progress(&m, ProgressEvent::ReadingPaused).is_none());
        let checkpoint = ReadingCheckpoint {
            paragraph_index: 6,
            char_offset: 1,
            fraction: 0.25,
            top: TopOfPage::Text {
                ordinal: 6,
                letter: 1,
            },
            snippet: String::new(),
        };
        let packet = serde_json::to_value(
            progress(
                &m,
                ProgressEvent::Save {
                    checkpoint,
                    recording: true,
                    final_save: true,
                },
            )
            .unwrap(),
        )
        .unwrap();
        assert_eq!(
            packet,
            serde_json::json!({"method":"position","params":{"recording":false,"final":true,"sourceId":"-17","novelUrl":"volume","chapterUrl":"chapter/1","progress":0.25,"paragraph":6,"offset":1,"top":{"kind":"text","ordinal":6,"letter":1}}})
        );
    }

    #[test]
    fn novel_updates_is_opt_in_for_both_sidebar_and_book_detail() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        rt.update(|s, _| s.scene("en", false));
        rt.frame(0.);
        assert!(rt.find("nu.title").is_none());
        rt.update(|s, _| settings::save(s, |p| p.show_novel_updates = true));
        rt.frame(0.);
        assert!(rt.state.book_detail.show_novel_updates);
        rt.click("nu.title");
        assert_eq!(rt.state.route, Route::NovelUpdates);
    }
}
