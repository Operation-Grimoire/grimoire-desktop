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
use grimoire_theme::components::{
    ActionButton, ActionSize, Card, EmptyState, IconButton, IconButtonKind, ListRow, Menu,
    MenuItem, Placement, SearchInput, Sheet, StatusBanner,
};
use grimoire_theme::{META, TITLE, icons};
use rune::{Color, Current, Cx, Direction, El, KeyEvent, TextEdit, Tx, col, el, icon, row, text};

#[derive(Default)]
pub(crate) struct Session {
    pub model: ReaderModel,
    identity: Option<(Route, Option<i64>)>,
    opening_session: String,
    pub(super) speech: super::speech::Speech,
    requested: std::collections::HashSet<String>,
    lightbox: Option<(String, String)>,
    lightbox_zoom: Option<f32>,
    picking: bool,
    toc_filter: TextEdit,
    pending_advance: Option<Route>,
}

impl Session {
    pub(crate) fn blocking(&self) -> bool {
        self.picking
            || self.lightbox.is_some()
            || self.model.find.borrow().open
            || self.model.settings_open
            || self.speech.choosing_voice
    }
    pub(crate) fn stop(&mut self) {
        self.speech.stop();
    }
}

fn app_color_theme(s: &State) -> core::ColorTheme {
    s.startup
        .state
        .as_ref()
        .map(|m| m.appearance.color_theme)
        .unwrap_or(core::ColorTheme::Default)
}

fn chrome_theme(s: &State) -> grimoire_theme::Theme {
    let resolved = s.reader.model.theme();
    let mut theme = grimoire_theme::Theme::new_with(
        app_color_theme(s),
        resolved.dark,
        s.settings.prefs.pure_black,
    );
    let c = &mut theme.colors;
    c.bg_canvas = resolved.bg;
    c.bg_sidebar = resolved.bg;
    c.bg_surface = resolved.surface;
    c.bg_surface_hover = resolved.surface;
    c.bg_elevated = resolved.surface;
    c.header_glass = resolved.bar_bg;
    c.text_primary = resolved.fg;
    c.text_secondary = resolved.muted;
    c.text_muted = resolved.muted;
    c.border_hairline = resolved.border;
    c.border_strong = resolved.border;
    c.accent = resolved.accent;
    c.accent_strong = resolved.accent;
    c.accent_soft = resolved.accent_soft;
    c.accent_fg = resolved.accent_fg;
    c.focus_ring = resolved.accent;
    c.row_hover = resolved.accent_soft;
    c.row_active = resolved.accent_soft;
    c.control_bg = resolved.surface;
    c.control_bg_hover = resolved.surface;
    c.control_border = resolved.border;
    c.control_border_hover = resolved.border;
    theme
}

fn open_picker(s: &mut State) {
    s.reader.picking = true;
    s.reader.toc_filter = TextEdit::new("");
}

fn filtered_chapters(s: &State) -> Vec<usize> {
    let query = s.reader.toc_filter.text.trim().to_lowercase();
    chapters(s)
        .iter()
        .enumerate()
        .filter(|(index, chapter)| {
            query.is_empty()
                || chapter.name.to_lowercase().contains(&query)
                || (index + 1).to_string().contains(&query)
        })
        .map(|(index, _)| index)
        .collect()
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

fn restore(m: &ReaderState, doc: &ChapterDocument, read: bool) -> Option<ReadingCheckpoint> {
    let v = m.restore_viewport.as_ref()?;
    let places = reader::progress::TextPlaces::from_document(doc);
    let fraction = v
        .place
        .filter(|p| (0.0..=1.0).contains(p))
        .or_else(|| v.fraction.filter(|p| (0.0..=1.0).contains(p)));
    let anchor = if let Some(t) = v.top.as_ref() {
        let t = top(t);
        if !read && v.place.is_some() && (t == TopOfPage::End || v.place == Some(1.)) {
            TopOfPage::Start
        } else {
            t
        }
    } else if v.end {
        if read {
            TopOfPage::End
        } else {
            TopOfPage::Start
        }
    } else {
        places.top_for(reader::progress::effective_place(read, fraction?))?
    };
    Some(ReadingCheckpoint {
        paragraph_index: v.index.max(0) as u32,
        char_offset: 0,
        fraction: fraction.unwrap_or_else(|| places.place_at(anchor)),
        snippet: String::new(),
        top: anchor,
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
        align: match m
            .book
            .as_ref()
            .map(|b| b.reader_text_align)
            .filter(|a| *a != A::Auto)
            .unwrap_or(d.text_align)
        {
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
        show_book_percent: d.show_book_percent,
        show_chapter_percent: d.show_chapter_percent,
    }
    .sanitized();
}

fn readable(ch: &core::Chapter, offline: bool) -> bool {
    !ch.locked && (!offline || ch.downloaded == Some(true))
}

fn adjacent(m: &ReaderState, forward: bool) -> Option<&core::Chapter> {
    let list = m.book.as_ref()?.chapters.as_deref()?;
    let url = &m.chapter.as_ref()?.url;
    let index = list.iter().position(|c| c.url == *url)?;
    let target = if forward {
        list[index + 1..].iter().find(|c| !c.locked)
    } else {
        list[..index].iter().rev().find(|c| !c.locked)
    }?;
    readable(target, m.offline).then_some(target)
}

fn toggle_read(m: &ReaderState) -> Option<Command> {
    let url = &m.chapter.as_ref()?.url;
    let c = m
        .book
        .as_ref()?
        .chapters
        .as_deref()?
        .iter()
        .find(|c| c.url == *url)?;
    Some(Command::MarkChaptersRead {
        chapter_urls: vec![url.clone()],
        read: c.read != Some(true) || c.incognito_read == Some(true),
    })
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
    r.read_only = m.recovery_open;
    if s.reader.identity == Some(identity) && s.reader.opening_session == m.opening_session {
        r.info.has_previous = adjacent(m, false).is_some();
        r.info.has_next = adjacent(m, true).is_some();
        if let Some(Command::MarkChaptersRead { read, .. }) = toggle_read(m) {
            r.info.read = !read;
        }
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
        has_previous: adjacent(m, false).is_some(),
        has_next: adjacent(m, true).is_some(),
        read: chapters.get(index).unwrap_or(ch).read == Some(true)
            && chapters.get(index).unwrap_or(ch).incognito_read != Some(true),
        incognito: !m.history_recording,
        book_title: book.novel.title.clone(),
    };
    let auto = s.reader.pending_advance.take() == Some(s.route)
        || (s.reader.speech.advance
            && s.reader.identity.is_some_and(|(route, _)| route != s.route));
    s.reader.speech.stop();
    if s.reader.identity.is_none() {
        r.chrome_visible = !s.settings.prefs.hide_chrome;
    }
    s.reader.identity = Some(identity);
    s.reader.opening_session.clone_from(&m.opening_session);
    s.reader.lightbox = None;
    s.reader.picking = false;
    s.reader.requested.clear();
    let doc = document(m);
    let cp = restore(m, &doc, info.read);
    r.open_chapter(doc, info, cp.as_ref());
    if cp.is_none()
        && let Some(v) = &m.restore_viewport
        && (v.index > 0 || v.offset > 0)
    {
        r.restore_legacy(v.index.max(0) as u32, v.offset);
    }
    // A flush from the old document may never be attributed to its successor.
    r.take_events();
    if auto && !m.recovery_open {
        s.reader.speech.start(r, &s.settings.prefs);
    }
}

fn save_settings(s: &mut State, st: reader::ReaderSettings) {
    use core::{ReaderColorTheme as T, ReaderFont as F, ReaderTextAlign as A};
    use reader::{ReaderColorTheme, ReaderFont, TextAlign};
    let Some(m) = s.startup.state.as_ref() else {
        return;
    };
    let original = m.reader_settings.clone();
    let mut d = original.clone();
    d.font_size = st.font_size as i64;
    d.line_height_times10 = st.line_height_times10.into();
    d.paragraph_spacing = st.paragraph_spacing as i64;
    d.font = match st.font {
        ReaderFont::Default => F::Default,
        ReaderFont::Custom(_) => d.font,
        ReaderFont::Serif => F::Serif,
        ReaderFont::Monospace => F::Monospace,
    };
    let text_align = match st.align {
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
    if let Some(book) = &m.book
        && text_align != book.reader_text_align
        && !(book.reader_text_align == A::Auto && text_align == d.text_align)
    {
        s.send(Command::SetBookTextAlign {
            source_id: book.source_id.clone(),
            novel_url: book.novel_url.clone(),
            text_align,
        });
    }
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
    s.send(Command::SetReaderSettings(settings::changes(&original, &d)));
}

pub fn progress(m: &ReaderState, event: ProgressEvent) -> Option<Command> {
    if m.recovery_open {
        return None;
    }
    let b = m.book.as_ref()?;
    let source_id = b.source_id.clone();
    let novel_url = b.novel_url.clone();
    let chapter_url = m.chapter.as_ref()?.url.clone();
    Some(match event {
        ProgressEvent::Save {
            user_initiated,
            checkpoint: c,
            recording,
            final_save,
        } => Command::Position {
            source_id,
            novel_url,
            chapter_url,
            paragraph: c.paragraph_index.into(),
            offset: 0,
            user_initiated,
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
        ProgressEvent::ChapterRead { after_scroll } => Command::MarkCurrentChapterRead {
            source_id,
            novel_url,
            chapter_url,
            after_scroll,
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
    // The bundled serif, for the reader and for the font choices in Settings.
    grimoire_reader::fonts::register(tx);
    settings::register_font(s, tx);
    if !matches!(s.route, Route::Reader { .. }) {
        return false;
    }
    if s.startup
        .state
        .as_ref()
        .is_none_or(|m| m.opening_session != s.reader.opening_session)
    {
        s.reader.model.take_events();
        return false;
    }
    super::speech::dispatch_cloud(s);
    let session = &mut s.reader;
    session.model.poll(t, tx);
    let changed = session
        .speech
        .poll(&mut session.model, &s.settings.prefs, tx);
    let events = s.reader.model.take_events();
    let dirty = !events.is_empty();
    for event in events {
        if s.startup.state.as_ref().is_some_and(|m| m.recovery_open)
            && !matches!(
                event,
                ReaderEvent::Back
                    | ReaderEvent::RequestImage(_)
                    | ReaderEvent::OpenLightbox { .. }
                    | ReaderEvent::OpenUrl(_)
            )
        {
            continue;
        }
        match event {
            ReaderEvent::Progress(p) => {
                if let Some(cmd) = s.startup.state.as_ref().and_then(|m| progress(m, p)) {
                    s.send(cmd)
                }
            }
            ReaderEvent::Back => s.send(Command::Back),
            ReaderEvent::OpenChapterPicker | ReaderEvent::OpenToc => open_picker(s),
            ReaderEvent::ToggleRead => {
                if let Some(cmd) = s.startup.state.as_deref().and_then(toggle_read) {
                    s.send(cmd);
                }
            }
            ReaderEvent::PreviousChapter | ReaderEvent::NextChapter => {
                let next = matches!(event, ReaderEvent::NextChapter);
                if s.startup
                    .state
                    .as_deref()
                    .and_then(|m| adjacent(m, next))
                    .is_some()
                {
                    s.send(if next {
                        Command::ReadNext
                    } else {
                        Command::ReadPrevious
                    });
                }
            }
            ReaderEvent::SettingsChanged(st) => save_settings(s, st),
            ReaderEvent::PaletteChanged(palette) => {
                use core::ColorTheme as C;
                use reader::Palette;
                let color_theme = match palette {
                    Palette::Default => C::Default,
                    Palette::Ocean => C::Ocean,
                    Palette::Sunset => C::Sunset,
                    Palette::Rose => C::Rose,
                    Palette::Forest => C::Forest,
                    Palette::Midnight => C::Midnight,
                    Palette::Grimoire => C::Grimoire,
                };
                s.send(Command::SetColorTheme { color_theme });
            }
            ReaderEvent::ChooseFont => {
                if let Some(path) = grimoire_platform::desktop::pick_font() {
                    settings::load_font(s, path, true);
                }
            }
            ReaderEvent::StopReadAloud => {
                s.reader.speech.stop();
                s.reader.model.set_speech(None);
            }
            ReaderEvent::ToggleReadAloud => s
                .reader
                .speech
                .toggle(&mut s.reader.model, &s.settings.prefs),
            ReaderEvent::OpenUrl(url) => {
                s.error = grimoire_platform::desktop::open_external(&url).is_err()
            }
            ReaderEvent::RequestImage(src) => request_image(s, src),
            ReaderEvent::OpenLightbox { src, alt } => {
                s.reader.lightbox = Some((src, alt));
                s.reader.lightbox_zoom = None;
            }
            ReaderEvent::FootnoteOpened(_) => {}
        }
    }
    if dirty {
        tx.wake_after(std::time::Duration::from_millis(1));
    }
    dirty || changed
}

pub(crate) fn key(s: &mut State, k: &KeyEvent, tx: &mut Tx) -> bool {
    if s.reader.picking
        && !tx.text_focused()
        && matches!(&k.key, rune::Key::Text(ch) if ch == "c")
        && !k.mods.cmd
    {
        s.reader.picking = false;
        tx.focus("chapters", true);
        return true;
    }
    if s.reader.lightbox.is_some() {
        match &k.key {
            rune::Key::Escape => {
                s.reader.lightbox = None;
                return true;
            }
            rune::Key::Text(ch) if ch == "+" || ch == "=" => {
                let zoom = s.reader.lightbox_zoom.unwrap_or(1.0);
                s.reader.lightbox_zoom = Some((zoom + 0.25).min(3.0));
                tx.wake_after(std::time::Duration::from_millis(1));
                return true;
            }
            rune::Key::Text(ch) if ch == "-" => {
                let zoom = s.reader.lightbox_zoom.unwrap_or(1.0);
                s.reader.lightbox_zoom = Some((zoom - 0.25).max(0.5));
                tx.wake_after(std::time::Duration::from_millis(1));
                return true;
            }
            rune::Key::Text(ch) if ch == "0" => {
                s.reader.lightbox_zoom = None;
                tx.wake_after(std::time::Duration::from_millis(1));
                return true;
            }
            _ => return false,
        }
    }
    if s.reader.picking {
        return false;
    }
    if modals::key(s, k, tx) {
        return true;
    }
    if !matches!(s.route, Route::Reader { .. }) || s.modals.dialog.is_some() {
        return false;
    }
    // A saved copy has none of the reader's controls, so their shortcuts would open something never drawn.
    if s.startup.state.as_ref().is_some_and(|m| m.recovery_open) {
        if reader::handle_key(&mut s.reader.model, k, tx) {
            return true;
        }
        if k.key == rune::Key::Escape {
            s.send(Command::Back);
            return true;
        }
        return false;
    }
    if s.reader.speech.choosing_voice && (k.key == rune::Key::Escape || k.is_command('f')) {
        s.reader.speech.choosing_voice = false;
        if k.key == rune::Key::Escape {
            return true;
        }
    }
    let find_open = s.reader.model.find.borrow().open;
    if !find_open
        && !k.mods.cmd
        && !k.mods.alt
        && !tx.text_focused()
        && let rune::Key::Text(ch) = &k.key
    {
        match ch.as_str() {
            "c" => {
                s.reader.model.settings_open = false;
                open_picker(s);
            }
            "t" => s.reader.model.settings_open = !s.reader.model.settings_open,
            "r" if s.reader.model.speech.is_none() => s
                .reader
                .speech
                .start(&mut s.reader.model, &s.settings.prefs),
            _ => {
                return s
                    .reader
                    .speech
                    .command(&mut s.reader.model, &s.settings.prefs, ch)
                    || reader::handle_key(&mut s.reader.model, k, tx);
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
        let ct = chrome_theme(s);
        let c = &ct.colors;
        let back = s.i18n.t("reader.backToBook");
        let empty = EmptyState::new(&icons::BOOK_OPEN, c, s.i18n.t(key))
            .actions(
                ActionButton::Primary
                    .build(c, back, |s: &mut State| s.send(Command::Back))
                    .key("reader-back"),
            )
            .build(c);
        return col()
            .w_full()
            .grow(1.)
            .min_h(0.)
            .fill(s.reader.model.theme().bg)
            .child(empty);
    }
    let lens = reader::ReaderLens {
        get: |s: &State| &s.reader.model,
        get_mut: |s| &mut s.reader.model,
    };
    let title_offset = if cx.is_full_screen() {
        0.
    } else {
        grimoire_theme::TITLEBAR + 1.
    };
    let mut root = reader::reader_view_sized(s, cx, lens, Some(title_offset));
    if s.startup.state.as_ref().is_some_and(|m| m.recovery_open) {
        let ct = chrome_theme(s);
        let c = &ct.colors;
        let header = row()
            .w_full()
            .h(52.)
            .center_y()
            .gap(16.)
            .px(24.)
            .fill(c.bg_canvas)
            .border_sides([0., 0., 1., 0.], c.border_hairline)
            .child(
                ActionButton::Ghost
                    .sm()
                    .leading_icon(&icons::ARROW_LEFT)
                    .build(c, s.i18n.t("common.back"), |s: &mut State| {
                        s.send(Command::Back)
                    })
                    .key("reader-back"),
            )
            .child(
                text(s.i18n.t("review.readOnly"))
                    .font(META)
                    .color(c.text_secondary),
            );
        return col()
            .w_full()
            .h_full()
            .fill(s.reader.model.theme().bg)
            .child(header)
            .child(root.grow(1.).min_h(0.))
            .children(lightbox(s, cx));
    }
    let ct = chrome_theme(s);
    let c = &ct.colors;
    let rtl = s.i18n.is_rtl();
    if s.reader.model.speech.is_some()
        && !s.reader.model.find.borrow().open
        && !s.reader.model.settings_open
    {
        let [width, height] = s.reader.model.viewport();
        let paused = s.reader.speech.paused();
        let mut speech_layer = Vec::new();
        let mut controls_row = row().w_full().gap(4.).center_y();
        let prev_label = s.i18n.t("readAloud.previousParagraph");
        controls_row = controls_row.child(
            IconButton::new(&icons::SKIP_PREV, prev_label.clone())
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Md)
                .tooltip(prev_label)
                .mirror_in_rtl(rtl)
                .key("readAloud.previousParagraph")
                .build(c, |s: &mut State| {
                    s.reader
                        .speech
                        .command(&mut s.reader.model, &s.settings.prefs, ",");
                }),
        );
        let (pause_icon, pause_key) = if paused {
            (&icons::PLAY, "readAloud.resume")
        } else {
            (&icons::PAUSE, "readAloud.pause")
        };
        let pause_label = s.i18n.t(pause_key);
        controls_row = controls_row.child(
            IconButton::new(pause_icon, pause_label.clone())
                .variant(IconButtonKind::Control)
                .size(ActionSize::Md)
                .tooltip(pause_label)
                .key(pause_key)
                .build(c, |s: &mut State| {
                    s.reader
                        .speech
                        .command(&mut s.reader.model, &s.settings.prefs, "p");
                }),
        );
        let next_label = s.i18n.t("readAloud.nextParagraph");
        controls_row = controls_row.child(
            IconButton::new(&icons::SKIP_NEXT, next_label.clone())
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Md)
                .tooltip(next_label)
                .mirror_in_rtl(rtl)
                .key("readAloud.nextParagraph")
                .build(c, |s: &mut State| {
                    s.reader
                        .speech
                        .command(&mut s.reader.model, &s.settings.prefs, ".");
                }),
        );
        let stop_label = s.i18n.t("readAloud.stop");
        controls_row = controls_row.child(
            IconButton::new(&icons::STOP, stop_label.clone())
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Md)
                .tooltip(stop_label)
                .key("readAloud.stop")
                .build(c, |s: &mut State| {
                    s.reader
                        .speech
                        .command(&mut s.reader.model, &s.settings.prefs, "r");
                }),
        );
        let system = s.i18n.t("readAloud.systemVoice");
        let cloud = s.settings.prefs.cloud_speech;
        let selected = s.settings.prefs.voice.clone();
        let displayed = if cloud {
            s.settings.cloud_voice_label().to_owned()
        } else {
            selected.clone().unwrap_or_else(|| system.clone())
        };
        let voice_label = s.i18n.t("readAloud.voice");
        let mut trigger = ActionButton::Ghost
            .sm()
            .trailing_icon(&icons::CHEVRON_DOWN)
            .disabled(cloud)
            .build(c, displayed, |s: &mut State| {
                s.reader.speech.choosing_voice = !s.reader.speech.choosing_voice;
            })
            .key("speech-voice");
        if cloud {
            let tip = if !s.settings.has_cloud_key {
                s.i18n.t("readAloud.missing")
            } else if s.settings.prefs.cloud_voice.is_none() {
                s.i18n.t("readAloud.noVoice")
            } else {
                s.i18n.t_args(
                    "cloud.introFindLater",
                    &[
                        ("settings", &s.i18n.t("settings.title")),
                        ("account", &s.i18n.t("readAloud.title")),
                    ],
                )
            };
            trigger = trigger.help(tip);
        }
        let mut menu = Menu::new("speech-voice-menu")
            .label(voice_label)
            .trigger(trigger)
            .open(!cloud && s.reader.speech.choosing_voice)
            .placement(Placement::BottomEnd)
            .on_close(|s: &mut State| s.reader.speech.choosing_voice = false);
        let mut options: Vec<(Option<String>, String)> = vec![(None, system)];
        for name in &s.settings.voices {
            options.push((Some(name.clone()), name.clone()));
        }
        for (index, (value, label)) in options.into_iter().enumerate() {
            let checked = value == selected;
            menu = menu.item(
                MenuItem::new(label)
                    .key(format!("speech-voice-{index}"))
                    .checked(checked)
                    .on_select(move |s: &mut State| {
                        s.reader.speech.choosing_voice = false;
                        settings::save(s, |prefs| prefs.voice = value.clone());
                        s.reader
                            .speech
                            .voice_changed(&mut s.reader.model, &s.settings.prefs);
                    }),
            );
        }
        let voice_trigger = menu.build(&ct.kit, &mut speech_layer);
        controls_row = controls_row.child(voice_trigger);
        let card = Card::new()
            .key("speech-controls")
            .padding(6.)
            .child(controls_row)
            .build(c)
            .w(362.)
            .border(1., c.border_hairline)
            .role("region")
            .label(s.i18n.t("readAloud.controls"))
            .absolute((width - 362.) / 2., height - 104.)
            .dir(if rtl {
                Direction::Rtl
            } else {
                Direction::Ltr
            });
        root = root.child(card);
        if !speech_layer.is_empty() {
            root = root.children(speech_layer);
        }
    }
    if let Some(key) = s.reader.speech.error {
        let banner = StatusBanner::danger()
            .key("speech-error")
            .message(s.i18n.t(key))
            .role("alert")
            .close_label(s.i18n.t("common.close"))
            .on_close(|s: &mut State| s.reader.speech.error = None)
            .build(c, &ct.kit);
        root = root.child(el().absolute(20., 68.).w(460.).max_w(700.).child(banner));
    }
    if s.reader.picking && s.startup.state.is_some() {
        let total = chapters(s).len();
        let read = chapters(s)
            .iter()
            .filter(|chapter| chapter.read == Some(true))
            .count();
        let filtered = filtered_chapters(s);
        let counted = s.i18n.t_args(
            "detail.readOf",
            &[("read", &read.to_string()), ("total", &total.to_string())],
        );
        let mut header = col()
            .key("chapter-header")
            .w_full()
            .sticky_top(0.)
            .fill(c.bg_elevated)
            .pb(8.)
            .gap(8.)
            .child(
                row()
                    .w_full()
                    .center_y()
                    .gap(8.)
                    .child(text(counted).font(META).color(c.text_secondary)),
            );
        if total > 20 {
            let filter = SearchInput::field(&s.reader.toc_filter, &s.i18n.t("reader.filterChapters"))
                .on_edit(|s: &mut State| &mut s.reader.toc_filter)
                .build(&ct.kit)
                .key("toc-filter");
            header = header.child(filter);
        }
        let mut sheet = Sheet::new("chapter-picker", s.i18n.t("reader.chapters"))
            .width(348.)
            .close_label(s.i18n.t("reader.closeChapters"))
            .on_close_fn(|s: &mut State| s.reader.picking = false)
            .child(header);
        let list_content = if filtered.is_empty() {
            if s.reader.toc_filter.text.trim().is_empty() {
                el()
            } else {
                EmptyState::new(
                    &icons::SEARCH_X,
                    c,
                    s.i18n.t("detail.noMatchingChapters"),
                )
                .build(c)
            }
        } else {
            col()
                .w_full()
                .virtual_rows(
                    filtered.len(),
                    44.,
                    |_: &State, n| format!("chapter-{n}").into(),
                    move |s: &State, n| {
                        let Some(&index) = filtered.get(n) else {
                            return el();
                        };
                        let list = chapters(s);
                        let Some(chapter) = list.get(index) else {
                            return el();
                        };
                        let row_theme = chrome_theme(s);
                        let row_colors = &row_theme.colors;
                        let selected = index + 1 == s.reader.model.info.number;
                        let offline = s.startup.state.as_ref().is_some_and(|m| m.offline);
                        let enabled = readable(chapter, offline);
                        let name = if chapter.name.trim().is_empty() {
                            s.i18n.t_args(
                                "bookLocker.chapter",
                                &[("number", &(index + 1).to_string())],
                            )
                        } else {
                            chapter.name.clone()
                        };
                        let mut trailing = row().shrink().gap(6.).center_y();
                        if chapter.locked {
                            trailing = trailing.child(
                                icon(&icons::LOCK, 14.)
                                    .color(row_colors.warn)
                                    .help(s.i18n.t("updates.locked")),
                            );
                        }
                        if selected {
                            trailing = trailing.child(
                                icon(&icons::EYE, 14.)
                                    .color(row_colors.accent)
                                    .help(s.i18n.t("reader.chapters")),
                            );
                        } else if chapter.read == Some(true) {
                            trailing = trailing.child(
                                icon(&icons::CHECK, 14.)
                                    .color(row_colors.text_muted)
                                    .help(s.i18n.t("detail.chapterRead")),
                            );
                        }
                        if chapter.downloaded == Some(true) {
                            trailing = trailing.child(
                                icon(&icons::DOWNLOADS, 14.)
                                    .color(row_colors.text_muted)
                                    .help(s.i18n.t("detail.savedOffline")),
                            );
                        }
                        let url = chapter.url.clone();
                        let full_name = name.clone();
                        let row = ListRow::new(name)
                            .height(44.)
                            .leading(el().w(28.).child(
                                text((index + 1).to_string())
                                    .font(META)
                                    .color(if selected {
                                        row_colors.accent
                                    } else {
                                        row_colors.text_secondary
                                    }),
                            ))
                            .trailing(trailing)
                            .selected(selected)
                            .build_button(row_colors, move |s: &mut State| {
                                if !enabled {
                                    return;
                                }
                                s.reader.picking = false;
                                if !selected {
                                    s.send(Command::Read {
                                        chapter_url: url.clone(),
                                    });
                                }
                            });
                        let row = if selected {
                            row.current(Current::True)
                        } else {
                            row
                        };
                        let row = if enabled {
                            row
                        } else {
                            row.disabled(true).opacity(0.55)
                        };
                        el().h(44.).w_full().clip_y().help(full_name).child(row)
                    },
                )
        };
        let list = col()
            .key("chapter-scroll")
            .w_full()
            .on_mount(|s: &mut State, tx: &mut Tx| {
                tx.scroll_to_y(
                    "body",
                    s.reader.model.info.number.saturating_sub(4) as f32 * 44.,
                );
            })
            .child(list_content);
        sheet = sheet.child(list);
        let mut layer = Vec::new();
        sheet.build(c, &mut layer);
        root = root.children(layer);
    }
    root.children(lightbox(s, cx))
}

/// The pressed illustration over the page, in the reader and in a saved copy.
fn lightbox(s: &State, cx: &Cx<State>) -> Vec<El> {
    let mut layer = Vec::new();
    if let Some((src, alt)) = &s.reader.lightbox
        && let Some(image) = s.reader.model.image(src)
    {
        let (w, h) = cx.window_size();
        let t = grimoire_theme::Theme::new_with(app_color_theme(s), true, false);
        let c = &t.colors;
        let white = Color::srgb(0xffffff);
        let zoom = s.reader.lightbox_zoom.unwrap_or(1.0).clamp(0.5, 3.0);
        let zoom_out_label = s.i18n.t("lightbox.zoomOut");
        let zoom_in_label = s.i18n.t("lightbox.zoomIn");
        let toolbar = row()
            .w_full()
            .h(52.)
            .px(16.)
            .gap(8.)
            .center_y()
            .fill(Color::BLACK.alpha(0.55))
            .child(
                text(alt.clone())
                    .font(TITLE)
                    .color(white)
                    .grow(1.)
                    .min_w(0.)
                    .truncate(),
            )
            .child(
                IconButton::new(&icons::MINUS, zoom_out_label.clone())
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(zoom_out_label)
                    .disabled(zoom <= 0.5)
                    .key("lightbox-zoom-out")
                    .build(c, |s: &mut State| {
                        let z = s.reader.lightbox_zoom.unwrap_or(1.0);
                        s.reader.lightbox_zoom = Some((z - 0.25).max(0.5));
                    }),
            )
            .child(
                text(format!("{}%", (zoom * 100.).round()))
                    .key("lightbox-zoom-label")
                    .font(META)
                    .color(white),
            )
            .child(
                IconButton::new(&icons::PLUS, zoom_in_label.clone())
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(zoom_in_label)
                    .disabled(zoom >= 3.0)
                    .key("lightbox-zoom-in")
                    .build(c, |s: &mut State| {
                        let z = s.reader.lightbox_zoom.unwrap_or(1.0);
                        s.reader.lightbox_zoom = Some((z + 0.25).min(3.0));
                    }),
            )
            .child(
                IconButton::new(&icons::REFRESH_CW, s.i18n.t("library.resetView"))
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(s.i18n.t("library.resetView"))
                    .key("lightbox-reset")
                    .build(c, |s: &mut State| s.reader.lightbox_zoom = None),
            )
            .child(
                ActionButton::Primary
                    .sm()
                    .leading_icon(&icons::DOWNLOADS)
                    .key("lightbox-save")
                    .build(c, s.i18n.t("lightbox.save"), |s: &mut State| {
                        if let Some((url, _)) = s.reader.lightbox.clone()
                            && let Some(path) =
                                grimoire_platform::desktop::save_illustration(&url)
                        {
                            s.send(Command::SaveImage {
                                url,
                                path: path.to_string_lossy().into_owned(),
                            });
                        }
                    }),
            )
            .child(
                IconButton::new(&icons::CLOSE, s.i18n.t("lightbox.close"))
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(s.i18n.t("lightbox.close"))
                    .key("lightbox-close")
                    .build(c, |s: &mut State| s.reader.lightbox = None),
            );
        let img_w = ((w - 80.) * zoom).max(120.);
        let img_h = ((h - 160.) * zoom).max(80.);
        let fits = img_w <= w - 40. && img_h <= h - 120.;
        let mut body = col()
            .key("lightbox-scroll")
            .w_full()
            .grow(1.)
            .min_h(0.)
            .scroll_xy()
            .padding(16.);
        if fits {
            body = body.items_center().justify_center();
        }
        let body = body.child(
            el()
                .w(img_w)
                .h(img_h)
                .pixels_fit(&image.pixels, rune::SurfaceFit::Fit),
        );
        let title_offset = if cx.is_full_screen() {
            0.
        } else {
            grimoire_theme::TITLEBAR + 1.
        };
        let overlay = col()
            .key("illustration-dialog")
            .absolute(0., -title_offset)
            .w_full()
            .h(cx.window_size().1)
            .role("dialog")
            .label(alt.clone())
            .fill(Color::BLACK.alpha(0.92))
            .modal_trap()
            .on_escape(|s: &mut State, _: &mut Tx| s.reader.lightbox = None)
            .on_key(|s: &mut State, key: &KeyEvent, tx: &mut Tx| match &key.key {
                rune::Key::Escape => {
                    s.reader.lightbox = None;
                    true
                }
                rune::Key::Text(ch) if ch == "+" || ch == "=" => {
                    let zoom = s.reader.lightbox_zoom.unwrap_or(1.0);
                    s.reader.lightbox_zoom = Some((zoom + 0.25).min(3.0));
                    tx.wake_after(std::time::Duration::from_millis(1));
                    true
                }
                rune::Key::Text(ch) if ch == "-" => {
                    let zoom = s.reader.lightbox_zoom.unwrap_or(1.0);
                    s.reader.lightbox_zoom = Some((zoom - 0.25).max(0.5));
                    tx.wake_after(std::time::Duration::from_millis(1));
                    true
                }
                rune::Key::Text(ch) if ch == "0" => {
                    s.reader.lightbox_zoom = None;
                    tx.wake_after(std::time::Duration::from_millis(1));
                    true
                }
                rune::Key::Tab | rune::Key::Enter => false,
                rune::Key::Text(ch) if ch == " " => false,
                _ => true,
            })
            .on_mount(|_: &mut State, tx: &mut Tx| tx.focus("lightbox-close", true))
            .child(toolbar)
            .child(body);
        layer.push(overlay);
    }
    layer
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
pub(super) fn picker_scene(s: &mut State, ar: bool) {
    scene(s, ar);
    s.reader.picking = true;
    let m = std::sync::Arc::make_mut(s.startup.state.as_mut().unwrap());
    m.book.get_or_insert_default().chapters = Some(
        (0..40)
            .map(|n| core::Chapter {
                url: format!("chapter-{n}"),
                ..Default::default()
            })
            .collect(),
    );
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
    fn chapter_availability_refresh_and_private_manual_mark() {
        let mut m = projection();
        m.history_recording = false;
        m.offline = true;
        assert!(adjacent(&m, false).is_none() && adjacent(&m, true).is_none());
        assert!(matches!(
            toggle_read(&m),
            Some(Command::MarkChaptersRead { read: true, .. })
        ));
        let mut s = State::default();
        s.scene("en", false);
        s.route = Route::Reader {
            novel_id: 1,
            chapter_id: 1,
        };
        receive(&mut s, &m);
        assert!(!s.reader.model.info.has_next);
        let list = m.book.as_mut().unwrap().chapters.as_mut().unwrap();
        list[0].read = Some(true);
        list[1].downloaded = Some(true);
        receive(&mut s, &m);
        assert!(s.reader.model.info.has_next && s.reader.model.info.read);
        assert!(matches!(
            toggle_read(&m),
            Some(Command::MarkChaptersRead { read: false, .. })
        ));
        m.book.as_mut().unwrap().chapters.as_mut().unwrap()[1].locked = true;
        receive(&mut s, &m);
        assert!(!s.reader.model.info.has_next);
    }

    /// Serif is the bundled Newsreader on any computer, whatever serifs it has installed, and is not the sans.
    #[test]
    fn serif_and_sans_are_different_fonts_without_installed_serifs() {
        let mut rt = crate::desktop().headless_runtime((640., 480.), rune::Env::new(false, 1.));
        rt.frame(0.);
        let serif = rt
            .text
            .resolved_family(rune::Family::Named(grimoire_reader::fonts::SERIF))
            .expect("Serif resolves");
        let sans = rt
            .text
            .resolved_family(rune::Family::Sans)
            .expect("Sans resolves");
        assert!(serif.starts_with("Newsreader"), "{serif}");
        assert_ne!(serif, sans);
    }

    /// The window's own buttons (Windows and Linux on the right, Linux on the left too, the macOS traffic
    /// lights, all mirrored in Arabic) lie over the titlebar. Nothing pressable of the reader may lie under them.
    #[test]
    fn reader_clears_the_window_buttons() {
        let (w, h) = (960., 720.);
        let (leading, trailing) = (84., 138.);
        let bar = grimoire_theme::TITLEBAR;
        let zones = [[0., 0., leading, bar], [w - trailing, 0., trailing, bar]];
        let meets = |a: [f32; 4], b: [f32; 4]| {
            a[0] < b[0] + b[2] && b[0] < a[0] + a[2] && a[1] < b[1] + b[3] && b[1] < a[1] + a[3]
        };
        for (incognito, hidden, ar) in [
            (false, false, false),
            (true, false, false),
            (false, true, false),
            (true, true, false),
            (true, false, true),
            (true, true, true),
        ] {
            let mut rt = crate::desktop().headless_runtime((w, h), rune::Env::new(true, 1.));
            rt.set_chrome_insets(rune::ChromeInsets::new(leading, trailing, bar));
            rt.update(|s, _| {
                scene(s, ar);
                s.reader.model.chrome_visible = !hidden;
                s.reader.model.set_speech(None);
                let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
                m.history_recording = !incognito;
                m.place_offer = Some(core::PlaceOffer::Opened);
            });
            rt.frame(0.);
            rt.frame(0.);
            let case = format!("incognito={incognito} hidden={hidden} ar={ar}");
            assert!(
                rt.find("titlebar").is_some(),
                "{case}: no titlebar to drag the window by"
            );
            assert!(
                rt.find(if hidden { "show-controls" } else { "settings" })
                    .is_some(),
                "{case}"
            );
            assert_eq!(rt.find("incognito-banner").is_some(), incognito, "{case}");
            let pressable = rt
                .elements()
                .into_iter()
                .filter(|e| e.focusable && !e.exiting)
                .collect::<Vec<_>>();
            assert!(pressable.len() > 3, "{case}");
            for e in pressable {
                for zone in zones {
                    assert!(
                        !meets(e.rect, zone),
                        "{case}: {:?} at {:?} is under the window's buttons",
                        e.key,
                        e.rect
                    );
                }
            }
        }
    }

    #[test]
    fn hidden_controls_reveal_without_moving_and_find_owns_punctuation() {
        use rune::{Key, Mods};
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, false);
            s.reader.model.chrome_visible = false;
            s.reader.model.settings.mode = ReadingMode::Paginated;
        });
        rt.frame(0.);
        assert!(rt.find("show-controls").is_some());
        rt.key(Key::Text("m".into()).into());
        rt.frame(0.);
        assert!(rt.find("top-bar").is_some() && rt.find("mark-read").is_some());
        rt.update(|s, _| s.reader.model.settings_open = true);
        rt.frame(0.);
        rt.key(KeyEvent {
            key: Key::Command('f'),
            mods: Mods {
                cmd: true,
                ..Default::default()
            },
        });
        rt.frame(0.);
        rt.frame(0.);
        assert!(rt.find("settings-drawer").is_none());
        assert_eq!(rt.presented_focus_key(), Some("find-query"));
        rt.key(Key::Text("?".into()).into());
        rt.key(Key::Right.into());
        rt.frame(0.);
        assert!(rt.state.modals.dialog.is_none());
        assert_eq!(rt.state.reader.model.find_input.text, "?");
        assert_eq!(rt.state.reader.model.page.get(), 0);
        rt.key(Key::Escape.into());
        rt.frame(0.);
        assert!(rt.find("find-query").is_none());
        assert_eq!(rt.presented_focus_key(), Some("find"));
    }

    #[test]
    fn direction_shortcuts_picker_and_playback_reflow() {
        use rune::Key;
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        rt.update(|s, tx| {
            scene(s, false);
            let r = &mut s.reader.model;
            r.settings.align = reader::TextAlign::Left;
            r.settings.rtl = Some(true);
            assert!(r.is_rtl());
            r.settings.mode = ReadingMode::Paginated;
            let spoken = r.page_area_h();
            r.set_speech(None);
            assert!(r.page_area_h() >= spoken + 60.);
            r.settings.mode = ReadingMode::Continuous;
            r.info.has_next = true;
            assert!(reader::handle_key(r, &Key::Left.into(), tx));
            assert!(
                r.take_events()
                    .iter()
                    .any(|e| matches!(e, ReaderEvent::NextChapter))
            );
            for ch in ["j", "k", "c", "c"] {
                assert!(key(s, &Key::Text(ch.into()).into(), tx));
            }
            assert!(!s.reader.picking);
            scene(s, true);
            s.reader.model.settings.rtl = Some(false);
            s.reader.model.settings.align = reader::TextAlign::Right;
            assert!(!s.reader.model.is_rtl());
        });
    }

    #[test]
    fn fraction_legacy_and_logical_positions_are_distinct() {
        let mut m = projection();
        let doc = document(&m);
        m.restore_viewport = Some(core::RestoreViewport {
            fraction: Some(0.6),
            offset: 80,
            ..Default::default()
        });
        let cp = restore(&m, &doc, false).unwrap();
        assert!(
            cp.paragraph_index == 0
                && matches!(
                    cp.top,
                    TopOfPage::Text {
                        ordinal: 50..=70,
                        ..
                    }
                )
        );
        let vp = m.restore_viewport.as_mut().unwrap();
        vp.fraction = None;
        vp.index = 6;
        assert!(restore(&m, &doc, false).is_none());
        let mut r = ReaderModel::default();
        r.open_chapter(doc.clone(), Default::default(), None);
        r.restore_legacy(6, 0);
        assert!(matches!(
            r.top_of_page(),
            TopOfPage::Text { ordinal: 6, .. }
        ));
        for top in [
            core::TopOfPage::Image {
                ordinal: 2,
                scrolled_past: 0.5,
            },
            core::TopOfPage::Text {
                ordinal: 7,
                letter: 3,
            },
            core::TopOfPage::End,
        ] {
            let expected = super::top(&top);
            m.restore_viewport.as_mut().unwrap().top = Some(top);
            assert_eq!(restore(&m, &doc, true).unwrap().top, expected);
        }
    }
    #[test]
    fn offers_and_verification_are_visible_on_reader_even_in_incognito() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        for (offer, accept) in [
            (core::PlaceOffer::Opened, false),
            (
                core::PlaceOffer::Further {
                    fraction: 0.3,
                    percent: 30.,
                },
                true,
            ),
            (
                core::PlaceOffer::OtherChapter {
                    chapter_url: "other".into(),
                    name: "Other".into(),
                },
                true,
            ),
            (
                core::PlaceOffer::Finished {
                    has_next: true,
                    is_immediate_next: Some(false),
                },
                true,
            ),
            (
                core::PlaceOffer::Finished {
                    has_next: false,
                    is_immediate_next: None,
                },
                false,
            ),
        ] {
            rt.update(move |s, _| {
                s.scene("ar", false);
                let mut snap = s.startup.clone();
                let mut m = projection();
                m.history_recording = false;
                m.offline = true;
                m.place_offer = Some(offer);
                m.browser_challenge = Some(core::BrowserChallenge {
                    site: "example.org".into(),
                    url: "https://example.org/".into(),
                    retryable: true,
                    error: None,
                });
                snap.state = Some(Arc::new(m));
                s.receive(snap);
            });
            rt.frame(0.);
            for id in ["verify-source", "place-dismiss", "incognito-banner"] {
                assert!(rt.find(id).is_some(), "{id}");
            }
            assert_eq!(rt.find("place-accept").is_some(), accept);
        }
        rt.update(|s, _| {
            let mut snap = s.startup.clone();
            let m = Arc::make_mut(snap.state.as_mut().unwrap());
            m.history_recording = true;
            m.browser_challenge = None;
            m.place_offer = None;
            s.receive(snap);
        });
        rt.frame(0.);
        assert!(rt.find("verify-source").is_none() && rt.find("incognito-banner").is_none());
    }
    #[test]
    fn reader_chrome_fits_below_shell_banners() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        rt.update(|s, _| {
            s.scene("en", false);
            let mut snap = s.startup.clone();
            let mut m = projection();
            m.history_recording = false;
            m.place_offer = Some(core::PlaceOffer::Opened);
            m.browser_challenge = Some(core::BrowserChallenge {
                site: "example.org".into(),
                url: "https://example.org/".into(),
                retryable: true,
                error: None,
            });
            snap.state = Some(Arc::new(m));
            s.receive(snap);
        });
        rt.frame(0.);
        rt.frame(0.016);
        let bottom = rt.find("bottom-bar").expect("bottom bar");
        let (_, y) = (bottom.0, bottom.1);
        let element = rt
            .elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some("bottom-bar"))
            .unwrap();
        let bottom_edge = element.rect[1] + element.rect[3];
        assert!(
            (bottom_edge - 720.).abs() < 0.5,
            "bottom bar {}..{} in a 720px window",
            element.rect[1],
            bottom_edge
        );
        assert!(y > 0.);
    }

    #[test]
    fn book_alignment_and_private_only_read_are_scoped() {
        let mut m = projection();
        m.reader_settings.text_align = core::ReaderTextAlign::Left;
        let b = m.book.as_mut().unwrap();
        b.reader_text_align = core::ReaderTextAlign::Right;
        let ch = &mut b.chapters.as_mut().unwrap()[0];
        ch.read = Some(true);
        ch.incognito_read = Some(true);
        let mut s = State::default();
        s.scene("en", false);
        let mut snap = s.startup.clone();
        snap.state = Some(Arc::new(m.clone()));
        s.receive(snap);
        assert!(!s.reader.model.info.read);
        assert_eq!(s.reader.model.settings.align, reader::TextAlign::Right);
        m.book.as_mut().unwrap().reader_text_align = core::ReaderTextAlign::Auto;
        configure(&mut s.reader.model, &m, &s.settings.prefs);
        assert_eq!(s.reader.model.settings.align, reader::TextAlign::Left);
        let cmd = progress(
            &m,
            ProgressEvent::ChapterRead {
                after_scroll: false,
            },
        )
        .unwrap();
        assert_eq!(serde_json::json!(cmd)["params"]["afterScroll"], false);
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
        assert!(rt.find("speech-voice-1").is_some());
        rt.click("speech-voice-1");
        rt.frame(0.);
        assert_eq!(rt.state.settings.prefs.voice.as_deref(), Some("A voice"));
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
    fn host_forwards_space_and_shift_space_in_pages_mode() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(true, 1.));
        rt.update(|s, _| {
            scene(s, false);
            s.reader.model.settings.mode = ReadingMode::Paginated;
        });
        rt.frame(0.);
        assert!(rt.state.reader.model.page_count() > 1);
        for (shift, page) in [(false, 1), (true, 0)] {
            let event = KeyEvent {
                key: rune::Key::Text(" ".into()),
                mods: rune::Mods {
                    shift,
                    ..Default::default()
                },
            };
            rt.update(move |s, tx| assert!(key(s, &event, tx)));
            assert_eq!(rt.state.reader.model.page.get(), page);
        }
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
        assert!(rt.find("chapter-picker-panel").is_some());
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
        assert!(progress(&m, ProgressEvent::ChapterRead { after_scroll: true }).is_none());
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
                    user_initiated: true,
                    recording: true,
                    final_save: true,
                },
            )
            .unwrap(),
        )
        .unwrap();
        assert_eq!(
            packet,
            serde_json::json!({"method":"position","params":{"recording":false,"final":true,"sourceId":"-17","novelUrl":"volume","chapterUrl":"chapter/1","progress":0.25,"paragraph":6,"offset":0,"userInitiated":true,"top":{"kind":"text","ordinal":6,"letter":1}}})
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

    #[test]
    fn a_saved_copy_shows_illustrations_and_ignores_reader_shortcuts() {
        use rune::Key;
        let mut rt = crate::desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        rt.update(|s, _| {
            scene(s, false);
            Arc::make_mut(s.startup.state.as_mut().unwrap()).recovery_open = true;
            s.reader.model.set_speech(None);
            s.reader.model.read_only = true;
            s.reader.model.set_image("map", 1, 1, vec![255; 4]);
        });
        rt.frame(0.);
        let command = |key| KeyEvent {
            key,
            mods: rune::Mods {
                cmd: true,
                ..Default::default()
            },
        };
        for key in ["c", "r", "t", "m"].map(|k| Key::Text(k.into()).into()) {
            rt.key(key);
            rt.frame(0.);
        }
        rt.key(command(Key::Command('f')));
        rt.frame(0.);
        let r = &rt.state.reader;
        assert!(!r.picking && r.model.speech.is_none() && !r.model.settings_open);
        assert!(!r.model.find.borrow().open);

        rt.update(|s, tx| {
            s.reader
                .model
                .push_event(ReaderEvent::RequestImage("art".into()));
            s.reader.model.push_event(ReaderEvent::OpenLightbox {
                src: "map".into(),
                alt: "Map".into(),
            });
            s.reader.model.push_event(ReaderEvent::ToggleRead);
            poll(s, 0., tx);
        });
        rt.frame(0.);
        assert!(rt.state.reader.requested.contains("art"));
        assert!(rt.find("illustration-dialog").is_some());
    }
}
