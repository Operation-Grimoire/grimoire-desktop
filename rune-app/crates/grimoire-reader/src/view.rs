//! The Rune reader view: continuous (virtualized) scrolling and paginated modes, reader chrome,
//! the settings drawer, find bar, read-aloud highlight, illustrations and links.
//!
//! The view is generic over the host's state `S`: pass a [`ReaderLens`] that reaches the
//! [`ReaderModel`] inside it. Text selection uses Rune's native `selectable` text with one
//! `selection_group` over the whole chapter, so a drag selects across paragraphs, double click
//! selects a word and Ctrl/Cmd+C copies, including text in rows that are scrolled out of the
//! mounted window.

use std::rc::Rc;

use grimoire_theme::components::{
    ActionButton, ActionSize, FilterChip, IconButton, IconButtonKind, InfoTip, ProgressBar,
};
use grimoire_theme::{Theme, icons};
use rune::{
    Align, Color, Cx, Direction, El, Key, KeyEvent, Link, ScrollSpec, SurfaceFit, TextHighlight,
    TextStyle, Tx, col, el, rich, row, text,
};

use crate::flow::{BlockBox, BlockClass, Flow, Item, ItemKind, LinkTarget, TextAlignment};
use crate::model::{ReaderEvent, ReaderModel, SCROLL_KEY};
use crate::parser::footnote_index;
use crate::theme::{
    Palette, ReaderColorTheme, ReaderFont, ReaderWidth, ReadingMode, TextAlign, ThemeColors,
};

fn color_theme(palette: Palette) -> grimoire_theme::ColorTheme {
    use grimoire_theme::ColorTheme as C;
    match palette {
        Palette::Default => C::Default,
        Palette::Grimoire => C::Grimoire,
        Palette::Ocean => C::Ocean,
        Palette::Sunset => C::Sunset,
        Palette::Forest => C::Forest,
        Palette::Rose => C::Rose,
        Palette::Midnight => C::Midnight,
    }
}

/// The shared component theme tuned to the reader's resolved page colors.
fn chrome_theme(m: &ReaderModel, resolved: &ThemeColors) -> Theme {
    let mut theme = Theme::new_with(color_theme(m.palette), resolved.dark, m.amoled);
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

/// How the view reaches the [`ReaderModel`] inside the host state.
pub struct ReaderLens<S: 'static> {
    pub get: fn(&S) -> &ReaderModel,
    pub get_mut: fn(&mut S) -> &mut ReaderModel,
}

impl<S: 'static> Clone for ReaderLens<S> {
    fn clone(&self) -> Self {
        *self
    }
}
impl<S: 'static> Copy for ReaderLens<S> {}

const UI: TextStyle = TextStyle::new(13.0, 500.0);
const UI_SMALL: TextStyle = TextStyle::new(12.0, 500.0);

/// Builds the whole reader screen: top bar, text, bottom bar, drawers.
pub fn reader_view<S: 'static>(s: &S, cx: &mut Cx<S>, lens: ReaderLens<S>) -> El {
    reader_view_sized(s, cx, lens, None)
}

/// Like [`reader_view`], with an optional top inset reserved by host chrome (such as a
/// custom window titlebar). The reader's measured layout height already excludes any bars
/// stacked above it; the inset is subtracted so overlays and pagination match the visible area.
pub fn reader_view_sized<S: 'static>(
    s: &S,
    cx: &mut Cx<S>,
    lens: ReaderLens<S>,
    top_inset: Option<f32>,
) -> El {
    let m = (lens.get)(s);
    let (vw, measured_h) = rune::memo::layout_size("reader")
        .filter(|size| size[0] > 0. && size[1] > 0.)
        .map_or_else(|| cx.window_size(), |size| (size[0], size[1]));
    let vh = match top_inset {
        Some(inset) => (measured_h - inset).max(1.0),
        None => measured_h,
    };
    m.set_viewport(vw, vh);
    let theme = if m.follow_system {
        crate::theme::resolve_theme(m.reader_theme, m.palette, cx.system_dark(), m.amoled)
    } else {
        m.theme()
    };
    let ct = chrome_theme(m, &theme);
    let flow = m.flow();

    let content = match m.settings.mode {
        ReadingMode::Continuous => continuous(m, &flow, lens, &theme),
        ReadingMode::Paginated => paginated(m, &flow, lens, &theme, vw),
    };

    let mut root = col()
        .key("reader")
        .w_full()
        .grow(1.)
        .min_h(0.)
        .fill(theme.bg)
        .focusable(true)
        .on_key(move |s: &mut S, k: &KeyEvent, tx: &mut Tx| handle_key((lens.get_mut)(s), k, tx))
        .child(content);
    if m.read_only { return root; }
    if m.chrome_visible {
        root = root.child(bottom_bar(m, lens, &theme, &ct, vh));
        root = root.child(top_bar(m, lens, &theme, &ct));
    } else {
        let progress = progress_bar(m, &theme, &ct, 2.)
            .key("progress-track")
            .absolute(0., 0.);
        let show = IconButton::new(&icons::LIST, m.strings.toggle_controls.clone())
            .variant(IconButtonKind::Control)
            .size(ActionSize::Md)
            .tooltip(m.strings.toggle_controls.clone())
            .key("show-controls")
            .build(&ct.colors, move |s: &mut S| {
                (lens.get_mut)(s).chrome_visible = true
            });
        root = root
            .on_press(move |s: &mut S, tx: &mut Tx| {
                if tx.text_selection().is_none() && tx.virtual_document_selection().is_none() {
                    (lens.get_mut)(s).chrome_visible = true;
                }
            })
            .child(progress)
            .child(show.absolute(8., 8.));
    }
    if m.settings_open {
        let backdrop = el()
            .key("settings-backdrop")
            .absolute(0., ReaderModel::TOP_BAR_H)
            .w_full()
            .h((vh - ReaderModel::TOP_BAR_H).max(0.))
            .fill(Color::srgb(0x000000).alpha(0.2))
            .on_press(move |s: &mut S, _: &mut Tx| (lens.get_mut)(s).settings_open = false);
        root = root
            .child(backdrop)
            .child(settings_drawer(m, lens, &theme, &ct));
    }
    if m.find.borrow().open {
        root = root.child(find_bar(m, lens, &theme, &ct));
    }
    root
}

// ---------------------------------------------------------------------------------------------
// Keys
// ---------------------------------------------------------------------------------------------

/// Keyboard handling for hosts: forward `AppSpec::on_key` here so Left/Right/Space/PageUp/PageDown,
/// `Cmd+F`, `Enter`, `Shift+Enter` and `Esc` work while no control has focus. [`reader_view`] also
/// installs it on the reader root for when a reader control has focus.
pub fn handle_key(m: &mut ReaderModel, k: &KeyEvent, tx: &mut Tx) -> bool {
    // Find and the controls are not drawn over a read-only copy.
    if m.read_only
        && (matches!(&k.key, Key::Command(_)) || matches!(&k.key, Key::Text(t) if t.eq_ignore_ascii_case("m")))
    {
        return false;
    }
    let find_open = m.find.borrow().open;
    match &k.key {
        Key::Escape => {
            if find_open {
                m.close_find();
                tx.focus(if m.chrome_visible {"find"}else{"reader"},true);
                return true;
            }
            if m.settings_open {
                m.settings_open = false;
                return true;
            }
            false
        }
        Key::Command('f') if k.mods.cmd || k.mods.ctrl => {
            m.open_find();
            tx.focus("find-query", true);
            true
        }
        Key::Enter if find_open => {
            if m.find_step(!k.mods.shift).is_some() {
                m.reveal_active_match(tx);
            }
            true
        }
        _ if find_open || k.mods.alt || k.mods.cmd || k.mods.ctrl || k.mods.logo => false,
        Key::Text(t) if t.eq_ignore_ascii_case("m") => {
            m.chrome_visible = !m.chrome_visible;
            m.settings_open = false;
            true
        }
        _ if m.settings_open => false,
        Key::Text(t) if matches!(t.as_str(),"j"|"k") && m.settings.mode == ReadingMode::Continuous => {
            m.scroll_step(t=="j", tx);
            true
        }
        Key::Left | Key::Right if m.settings.mode == ReadingMode::Continuous => {
            let next = (k.key==Key::Right) != m.is_rtl();
            if next && m.info.has_next {m.push_event(ReaderEvent::NextChapter);}
            if !next && m.info.has_previous {m.push_event(ReaderEvent::PreviousChapter);}
            true
        }
        _ if m.settings.mode == ReadingMode::Paginated => {
            let rtl = m.is_rtl();
            match &k.key {
                Key::Right => {
                    if rtl {
                        m.previous_page()
                    } else {
                        m.next_page()
                    }
                    true
                }
                Key::Left => {
                    if rtl {
                        m.next_page()
                    } else {
                        m.previous_page()
                    }
                    true
                }
                Key::Text(t) if t == " " => {
                    if k.mods.shift {
                        m.previous_page()
                    } else {
                        m.next_page()
                    }
                    true
                }
                Key::PageDown => {
                    m.next_page();
                    true
                }
                Key::PageUp => {
                    m.previous_page();
                    true
                }
                Key::Home => {
                    m.go_to_page(0);
                    true
                }
                Key::End => {
                    let last = m.page_count() - 1;
                    m.go_to_page(last);
                    true
                }
                _ => false,
            }
        }
        _ => false,
    }
}

/// Mirrors a row for right-to-left books (previous on the right, next on the left).
fn mirror(e: El, rtl: bool) -> El {
    if rtl { e.dir(Direction::Rtl) } else { e }
}

// ---------------------------------------------------------------------------------------------
// Chapter content
// ---------------------------------------------------------------------------------------------

fn continuous<S: 'static>(
    m: &ReaderModel,
    flow: &Rc<Flow>,
    lens: ReaderLens<S>,
    theme: &ThemeColors,
) -> El {
    let count = flow.blocks.len() + 2;
    let theme = *theme;
    let col_w = flow.style.col_w;
    let flow_k = flow.clone();
    let _ = m;
    col()
        .key(SCROLL_KEY)
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .scroll(ScrollSpec {
            stick_bottom: false,
        })
        .on_scroll_offset_state(move |s: &mut S, pos, tx: &mut Tx| {
            let m = (lens.get_mut)(s);
            m.on_scroll(pos);
            tx.wake_after(std::time::Duration::from_millis(
                crate::progress::SAVE_DEBOUNCE_MS,
            ));
        })
        .child(
            col()
                .key("reader-rows")
                .w_full()
                .pb(ReaderModel::BOTTOM_BAR_H)
                .selection_group(true)
                .virtual_rows(
                    count,
                    120.0,
                    |_: &S, i| format!("r{i}").into(),
                    move |s: &S, i| {
                        let m = (lens.get)(s);
                        let flow = m.flow();
                        row_el(m, &flow, i, lens, &theme, col_w)
                    },
                )
                .virtual_row_heights(move |_: &S, i| Some(row_height(&flow_k, i))),
        )
}

fn row_height(flow: &Flow, i: usize) -> f32 {
    if i == 0 {
        flow.header_h
    } else if i <= flow.blocks.len() {
        let b = &flow.blocks[i - 1];
        b.gap_before + b.height
    } else {
        flow.footer_h
    }
}

fn row_el<S: 'static>(
    m: &ReaderModel,
    flow: &Rc<Flow>,
    i: usize,
    lens: ReaderLens<S>,
    theme: &ThemeColors,
    col_w: f32,
) -> El {
    let h = row_height(flow, i);
    let inner = if i == 0 {
        header_el(flow, theme)
    } else if i <= flow.blocks.len() {
        block_el(m, flow, i - 1, lens, theme).mt(flow.blocks[i - 1].gap_before)
    } else {
        footer_el(m, lens, theme, col_w)
    };
    col()
        .key(format!("row{i}"))
        .w_full()
        .h(h)
        .items_center()
        .child(inner)
}

fn header_el(flow: &Flow, theme: &ThemeColors) -> El {
    let mut e = el().key("title").w(flow.style.col_w).h(flow.header_h);
    for (n, it) in flow.header.iter().enumerate() {
        e = e.child(item_el(flow, it, theme, &ItemCtx::plain(n)));
    }
    e
}

fn footer_el<S: 'static>(
    m: &ReaderModel,
    lens: ReaderLens<S>,
    theme: &ThemeColors,
    col_w: f32,
) -> El {
    let t = *theme;
    let prev = nav_button(
        "prev-chapter",
        &m.strings.previous_chapter,
        &t,
        false,
        m.info.has_previous,
        move |s: &mut S, _tx: &mut Tx| {
            (lens.get_mut)(s).push_event(ReaderEvent::PreviousChapter);
        },
    );
    let next = nav_button(
        "next-chapter",
        &m.strings.next_chapter,
        &t,
        true,
        m.info.has_next,
        move |s: &mut S, _tx: &mut Tx| {
            (lens.get_mut)(s).push_event(ReaderEvent::NextChapter);
        },
    );
    let mid = if m.info.has_next {
        el()
    } else {
        text(m.strings.end_of_chapters.clone())
            .font(UI)
            .color(t.muted)
    };
    mirror(
        row()
            .key("footer")
            .w(col_w)
            .h(48.0)
            .mt(56.0)
            .items_center()
            .justify_between(),
        m.strings.rtl,
    )
    .children([prev, mid, next])
}

fn nav_button<S: 'static>(
    key: &'static str,
    label: &str,
    t: &ThemeColors,
    primary: bool,
    enabled: bool,
    f: impl Fn(&mut S, &mut Tx) + 'static,
) -> El {
    let (bg, fg) = if primary {
        (t.accent, t.accent_fg)
    } else {
        (Color::srgb(0x000000).alpha(0.0), t.fg)
    };
    let b = el()
        .key(key)
        .role("button")
        .label(label.to_owned())
        .h(40.0)
        .padding(0.0)
        .px(16.0)
        .radius(10.0)
        .items_center()
        .justify_center()
        .fill(bg)
        .opacity(if enabled { 1.0 } else { 0.35 })
        .child(text(label.to_owned()).font(UI.lh(18.0)).color(fg));
    if enabled {
        b.focusable(true)
            .hover_fill(if primary { t.accent } else { t.accent_soft })
            .on_press(f)
    } else {
        b
    }
}

struct ItemCtx {
    /// Find hits: `(byte range, is_active)`.
    find: Vec<(std::ops::Range<usize>, bool)>,
    /// Spoken stretch (word/sentence) byte ranges.
    spoken: Vec<std::ops::Range<usize>>,
    id: usize,
}

impl ItemCtx {
    fn plain(id: usize) -> Self {
        Self {
            find: Vec::new(),
            spoken: Vec::new(),
            id,
        }
    }
}

/// One block as a fixed-size container of absolutely placed items.
fn block_el<S: 'static>(
    m: &ReaderModel,
    flow: &Rc<Flow>,
    bi: usize,
    lens: ReaderLens<S>,
    theme: &ThemeColors,
) -> El {
    let b = &flow.blocks[bi];
    let find_matches = if m.find.borrow().open {
        m.find_matches()
    } else {
        Vec::new()
    };
    let active = m.find.borrow().active;
    let spoken_here = m.speech.filter(|sp| sp.ordinal == b.ordinal);
    let word_ranges = spoken_here
        .and_then(|sp| sp.chars)
        .map(|(cs, ce)| {
            let a = flow.letter_of_plain_char(b.ordinal, cs);
            let z = flow.letter_of_plain_char(b.ordinal, ce);
            flow.letter_ranges(b.ordinal, a, z.max(a + 1))
        })
        .unwrap_or_default();

    let mut e = el().key(format!("b{bi}")).w(flow.style.col_w).h(b.height);
    if spoken_here.is_some() {
        e = e.child(
            el().key("spoken-wash")
                .absolute(0.0, 0.0)
                .w(flow.style.col_w)
                .h(b.height)
                .radius(10.0)
                .fill(theme.accent_soft),
        );
    }
    for (ii, it) in b.items.iter().enumerate() {
        let ctx = ItemCtx {
            find: find_matches
                .iter()
                .enumerate()
                .filter(|(_, f)| f.block == bi && f.item == ii)
                .map(|(n, f)| (f.bytes.clone(), n == active))
                .collect(),
            spoken: word_ranges
                .iter()
                .filter(|(b2, i2, _)| *b2 == bi && *i2 == ii)
                .map(|(_, _, r)| r.clone())
                .collect(),
            id: ii,
        };
        e = e.child(item_el_with(flow, it, theme, &ctx, Some((m, lens))));
    }
    // Footnote references scroll to their note.
    let _ = (BlockBox::bottom, BlockClass::Text);
    e
}

fn item_el(flow: &Flow, it: &Item, theme: &ThemeColors, ctx: &ItemCtx) -> El {
    item_el_with::<()>(flow, it, theme, ctx, None)
}

fn item_el_with<S: 'static>(
    flow: &Flow,
    it: &Item,
    theme: &ThemeColors,
    ctx: &ItemCtx,
    host: Option<(&ReaderModel, ReaderLens<S>)>,
) -> El {
    let key = format!("i{}", ctx.id);
    match &it.kind {
        ItemKind::Rect { fill, radius } => el()
            .key(key)
            .absolute(it.x, it.y)
            .w(it.w)
            .h(it.h)
            .radius(*radius)
            .fill(fill.resolve(theme)),
        ItemKind::Image { src, alt } => image_el(it, src, alt, theme, host).key(key),
        ItemKind::Text {
            rich: rt, align, ..
        } => {
            let style = rt.style(flow.style.family());
            let spans = rt.spans(theme);
            let mut e = rich(rt.text.clone(), spans)
                .key(key)
                .absolute(it.x, it.y)
                .w(it.w)
                .font(style)
                .color(rt.color.resolve(theme))
                .align(align.align())
                .wrap()
                .selectable(true);
            if *align == TextAlignment::Justify {
                e = e.justify();
            }
            if flow.style.rtl {
                e = e.dir(Direction::Rtl);
            }
            let strikes: Vec<_> = rt
                .runs
                .iter()
                .filter(|r| r.strike)
                .map(|r| (r.range.start, r.range.end, None))
                .collect();
            if !strikes.is_empty() {
                e = e.strikes(strikes);
            }
            let shifts: Vec<_> = rt
                .runs
                .iter()
                .filter(|r| r.baseline != 0.0)
                .map(|r| (r.range.clone(), r.baseline))
                .collect();
            if !shifts.is_empty() {
                e = e.span_baseline_offsets(shifts);
            }
            // Spoken word first, so a find hit drawn on top stays readable.
            let mut hl: Vec<TextHighlight> = Vec::new();
            for r in &ctx.spoken {
                hl.push(
                    TextHighlight::new(
                        r.clone(),
                        theme.accent.alpha(if theme.dark { 0.42 } else { 0.30 }),
                    )
                    .radius(4.0)
                    .pad(1.0),
                );
            }
            for (r, active) in &ctx.find {
                if *active {
                    hl.push(
                        TextHighlight::new(r.clone(), theme.accent)
                            .color(theme.accent_fg)
                            .ring(theme.accent.alpha(0.5), 2.0)
                            .radius(4.0)
                            .pad(1.0),
                    );
                } else {
                    hl.push(
                        TextHighlight::new(
                            r.clone(),
                            Color::srgb(0xfbbf24).alpha(if theme.dark { 0.40 } else { 0.50 }),
                        )
                        .radius(4.0)
                        .pad(1.0),
                    );
                }
            }
            if !hl.is_empty() {
                e = e.text_highlights(hl);
            }
            if !rt.links.is_empty() {
                for (range, target) in &rt.links {
                    let id = match target {
                        LinkTarget::Url(u) => format!("u:{u}"),
                        LinkTarget::Note(n) => format!("n:{n}"),
                    };
                    let mut link = Link::new(range.clone(), id);
                    if let LinkTarget::Url(u) = target {
                        link = link.href(u.clone());
                    }
                    e = e.link(link);
                }
                if let Some((_, lens)) = host {
                    e = e.on_link(move |s: &mut S, id: &str, tx: &mut Tx| {
                        open_link(lens, s, id, tx)
                    });
                }
            }
            e
        }
    }
}

fn open_link<S: 'static>(lens: ReaderLens<S>, s: &mut S, id: &str, tx: &mut Tx) {
    let m = (lens.get_mut)(s);
    if let Some(url) = id.strip_prefix("u:") {
        m.push_event(ReaderEvent::OpenUrl(url.to_owned()));
    } else if let Some(note) = id.strip_prefix("n:") {
        let flow = m.flow();
        if let Some(&bi) = footnote_index(m.document()).get(note) {
            let y = flow.blocks[bi].top;
            tx.scroll_to_y(SCROLL_KEY, (y - 120.0).max(0.0));
        }
        m.push_event(ReaderEvent::FootnoteOpened(note.to_owned()));
    }
}

fn image_el<S: 'static>(
    it: &Item,
    src: &str,
    alt: &str,
    theme: &ThemeColors,
    host: Option<(&ReaderModel, ReaderLens<S>)>,
) -> El {
    let base = el()
        .absolute(it.x, it.y)
        .w(it.w)
        .h(it.h)
        .radius(10.0)
        .clip_rounded(10.0);
    let Some((m, lens)) = host else {
        return base.fill(theme.surface);
    };
    if m.settings.hide_inline_images && !m.is_revealed(src) {
        let src = src.to_owned();
        return base
            .fill(theme.surface)
            .center()
            .role("button")
            .focusable(true)
            .child(
                text(m.strings.reveal_illustration.clone())
                    .font(UI)
                    .color(theme.accent),
            )
            .on_press(move |s: &mut S| (lens.get_mut)(s).reveal_image(&src));
    }
    match m.image(src) {
        Some(img) => {
            let (src, alt) = (src.to_owned(), alt.to_owned());
            base.pixels_fit(&img.pixels, SurfaceFit::Fit)
                .focusable(true)
                .role("button")
                .label(format!("{} {alt}", m.strings.view_illustration))
                .on_press(move |s: &mut S, _tx: &mut Tx| {
                    (lens.get_mut)(s).push_event(ReaderEvent::OpenLightbox {
                        src: src.clone(),
                        alt: alt.clone(),
                    });
                })
        }
        None if m.failed_images.contains(src) => {
            let src = src.to_owned();
            base.fill(theme.surface)
                .center()
                .role("button")
                .focusable(true)
                .label(m.strings.retry_image.clone())
                .child(
                    text(m.strings.retry_image.clone())
                        .font(UI)
                        .color(theme.accent),
                )
                .on_press(move |s: &mut S| {
                    let m = (lens.get_mut)(s);
                    m.failed_images.remove(&src);
                    m.push_event(ReaderEvent::RequestImage(src.clone()));
                })
        }
        None => base
            .on_mount({
                let src = src.to_owned();
                move |s: &mut S, tx: &mut Tx| {
                    (lens.get_mut)(s).push_event(ReaderEvent::RequestImage(src.clone()));
                    tx.wake_after(std::time::Duration::from_millis(1));
                }
            })
            .fill(theme.surface)
            .border(1.0, theme.border)
            .center()
            .role("img")
            .label(format!("{} {alt}", m.strings.preview))
            .child(text(m.strings.loading.clone()).font(UI).color(theme.muted)),
    }
}

// ---------------------------------------------------------------------------------------------
// Paginated mode
// ---------------------------------------------------------------------------------------------

fn paginated<S: 'static>(
    m: &ReaderModel,
    flow: &Rc<Flow>,
    lens: ReaderLens<S>,
    theme: &ThemeColors,
    vw: f32,
) -> El {
    let pages = m.pages();
    let n = m.page.get().min(pages.len().saturating_sub(1));
    let (top, bottom) = pages.get(n).copied().unwrap_or((0.0, 0.0));
    let page_h = m.page_area_h();
    let col_w = flow.style.col_w;

    // Clip at the page's own last line: a paragraph that continues on the next page is cut
    // between lines, never through one.
    let mut page = el()
        .key("page")
        .w(col_w)
        .h((bottom - top).clamp(1.0, page_h))
        .clip_y()
        .selection_group(true);
    if top <= 0.5 {
        for (k, it) in flow.header.iter().enumerate() {
            page = page.child(item_el(flow, it, theme, &ItemCtx::plain(k)));
        }
    }
    for (bi, b) in flow.blocks.iter().enumerate() {
        if b.bottom() <= top - 0.5 || b.top >= top + page_h + 0.5 {
            continue;
        }
        page = page.child(
            block_el(m, flow, bi, lens, theme)
                .absolute(0.0, b.top - top)
                .key(format!("pb{bi}")),
        );
    }

    let rtl = m.is_rtl();
    let zone_w = ((vw - col_w) / 2.0).max(56.0);
    let zone = |key: &'static str, next: bool| {
        el().key(key)
            .role("button")
            .label(if next {m.strings.next_page.clone()} else {m.strings.prev_page.clone()})
            .absolute(if key == "zone-left" { 0.0 } else { vw - zone_w }, 0.0)
            .w(zone_w)
            .h_full()
            .on_press(move |s: &mut S, _tx: &mut Tx| {
                let m = (lens.get_mut)(s);
                if next {
                    m.next_page()
                } else {
                    m.previous_page()
                }
            })
    };
    // In a right-to-left book the left zone turns forward.
    let (left_next, right_next) = if rtl { (true, false) } else { (false, true) };

    el().key("reader-pages")
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .padding(0.0)
        .child(
            col()
                .w_full()
                .h_full()
                .items_center()
                .padding(0.0)
                .pt(MODEL_TOP + ReaderModel::PAGE_PAD)
                .child(page),
        )
        .child(zone("zone-left", left_next))
        .child(zone("zone-right", right_next))
}

const MODEL_TOP: f32 = ReaderModel::TOP_BAR_H;

// ---------------------------------------------------------------------------------------------
// Chrome
// ---------------------------------------------------------------------------------------------

fn progress_fraction(m: &ReaderModel) -> f32 {
    if m.settings.mode == ReadingMode::Paginated {
        (m.page.get() as f32 + 1.0) / m.page_count() as f32
    } else {
        m.place() as f32
    }
}

fn progress_bar(
    m: &ReaderModel,
    t: &ThemeColors,
    ct: &Theme,
    height: f32,
) -> El {
    ProgressBar::determinate(progress_fraction(m).clamp(0.0, 1.0))
        .height(height)
        .color(t.accent)
        .label(m.strings.chapter(m.info.number, m.info.total))
        .build(&ct.colors)
}

fn chrome_button<S: 'static>(
    c: &grimoire_theme::Colors,
    key: &'static str,
    glyph: &'static rune::Icon,
    label: String,
    active: bool,
    action: impl Fn(&mut S) + 'static,
) -> El {
    IconButton::new(glyph, label.clone())
        .variant(if active {
            IconButtonKind::Control
        } else {
            IconButtonKind::Ghost
        })
        .size(ActionSize::Md)
        .tooltip(label)
        .key(key)
        .build(c, action)
}

fn top_bar<S: 'static>(
    m: &ReaderModel,
    lens: ReaderLens<S>,
    t: &ThemeColors,
    ct: &Theme,
) -> El {
    let c = &ct.colors;
    let back = chrome_button(
        c,
        "back",
        &icons::ARROW_LEFT,
        m.strings.back.clone(),
        false,
        move |s: &mut S| (lens.get_mut)(s).push_event(ReaderEvent::Back),
    );
    let title = col()
        .grow(1.0)
        .min_w(0.0)
        .px(8.0)
        .child(
            text(m.info.title.clone())
                .dir(Direction::Auto)
                .font(TextStyle::new(14.0, 600.0).lh(20.0))
                .color(t.fg)
                .truncate(),
        )
        .child(
            text(m.info.book_title.clone())
                .dir(Direction::Auto)
                .font(UI_SMALL.lh(16.0))
                .color(t.muted)
                .truncate(),
        );
    let find = chrome_button(
        c,
        "find",
        &icons::SEARCH,
        m.strings.search.clone(),
        m.find.borrow().open,
        move |s: &mut S| {
            let m = (lens.get_mut)(s);
            if m.find.borrow().open {
                m.close_find()
            } else {
                m.open_find()
            }
        },
    );
    let listen = chrome_button(
        c,
        "read-aloud",
        &icons::AUDIO,
        m.strings.read_aloud.clone(),
        m.speech.is_some(),
        move |s: &mut S| (lens.get_mut)(s).push_event(ReaderEvent::ToggleReadAloud),
    );
    let picker = chrome_button(
        c,
        "chapters",
        &icons::LIST,
        m.strings.chapters.clone(),
        false,
        move |s: &mut S| (lens.get_mut)(s).push_event(ReaderEvent::OpenChapterPicker),
    );
    let mark_label = if m.info.read {
        m.strings.mark_unread.clone()
    } else {
        m.strings.mark_read.clone()
    };
    let mark = IconButton::new(&icons::CHECK, mark_label.clone())
        .variant(if m.info.read {
            IconButtonKind::Primary
        } else {
            IconButtonKind::Ghost
        })
        .size(ActionSize::Md)
        .tooltip(mark_label)
        .key("mark-read")
        .build(c, move |s: &mut S| {
            (lens.get_mut)(s).push_event(ReaderEvent::ToggleRead)
        });
    let settings = chrome_button(
        c,
        "settings",
        &icons::SLIDERS_HORIZONTAL,
        m.strings.settings.clone(),
        m.settings_open,
        move |s: &mut S| {
            let m = (lens.get_mut)(s);
            m.settings_open = !m.settings_open;
            if m.settings_open {
                m.close_find();
            }
        },
    );
    let bar = mirror(
        row()
            .key("top-bar")
            .w_full()
            .h(ReaderModel::TOP_BAR_H)
            .px(12.0)
            .gap(2.0)
            .items_center()
            .fill(t.bar_bg)
            .child(back)
            .child(title)
            .child(find)
            .child(listen)
            .child(picker)
            .child(mark)
            .child(settings),
        m.strings.rtl,
    );
    col()
        .key("top-bar-wrap")
        .absolute(0.0, 0.0)
        .w_full()
        .h(ReaderModel::TOP_BAR_H + 1.0)
        .child(bar)
        .child(el().w_full().h(1.0).fill(t.border))
}

fn bottom_bar<S: 'static>(
    m: &ReaderModel,
    lens: ReaderLens<S>,
    t: &ThemeColors,
    ct: &Theme,
    vh: f32,
) -> El {
    let c = &ct.colors;
    let chapter = m.strings.chapter(m.info.number, m.info.total);
    let mut parts = vec![chapter];
    if m.settings.mode == ReadingMode::Paginated {
        parts.push(m.strings.page(m.page.get() + 1, m.page_count()));
    }
    if m.settings.show_chapter_percent {
        parts.push(m.strings.percent(m.percent()));
    }
    if m.settings.show_book_percent && m.info.total > 0 {
        let percent = ((m.info.number.saturating_sub(1) as f64 * 100. + f64::from(m.percent()))
            / m.info.total as f64)
            .round();
        parts.push(
            m.strings
                .book_progress
                .replace("{percent}", &percent.to_string()),
        );
    }
    let prev_label = m.strings.previous_chapter.clone();
    let prev = IconButton::new(&icons::CHEVRON_LEFT, prev_label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(prev_label)
        .mirror_in_rtl(true)
        .disabled(!m.info.has_previous)
        .key("bar-prev")
        .build(c, move |s: &mut S| {
            (lens.get_mut)(s).push_event(ReaderEvent::PreviousChapter)
        });
    let next_label = m.strings.next_chapter.clone();
    let next = IconButton::new(&icons::CHEVRON_RIGHT, next_label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(next_label)
        .mirror_in_rtl(true)
        .disabled(!m.info.has_next)
        .key("bar-next")
        .build(c, move |s: &mut S| {
            (lens.get_mut)(s).push_event(ReaderEvent::NextChapter)
        });
    let mut meta = row().key("progress-label").gap(14.0).items_center();
    for part in parts {
        meta = meta.child(text(part).font(UI.lh(18.0)).color(t.muted));
    }
    let track = progress_bar(m, t, ct, 3.0).key("progress-track");
    col()
        .key("bottom-bar")
        .absolute(0.0, (vh - ReaderModel::BOTTOM_BAR_H).max(0.0))
        .w_full()
        .h(ReaderModel::BOTTOM_BAR_H)
        .fill(t.bar_bg)
        .child(track)
        .child(
            mirror(
                row()
                    .w_full()
                    .grow(1.0)
                    .px(12.0)
                    .items_center()
                    .justify_between(),
                m.strings.rtl,
            )
            .child(prev)
            .child(mirror(meta, m.strings.rtl))
            .child(next),
        )
}

fn find_bar<S: 'static>(
    m: &ReaderModel,
    lens: ReaderLens<S>,
    t: &ThemeColors,
    ct: &Theme,
) -> El {
    let c = &ct.colors;
    let (query, active) = {
        let f = m.find.borrow();
        (f.query.clone(), f.active)
    };
    let n = m.find_matches().len();
    let status = if query.is_empty() {
        String::new()
    } else if n == 0 {
        m.strings.no_matches.clone()
    } else {
        m.strings
            .find_position
            .replace("{current}", &(active + 1).to_string())
            .replace("{total}", &n.to_string())
    };
    let input = rune::text_input(&m.find_input, UI.lh(18.0))
        .key("find-query")
        .single_line()
        .label(m.strings.find_placeholder.clone())
        .placeholder(m.strings.find_placeholder.clone(), t.muted)
        .dir(Direction::Auto)
        .min_w(0.0)
        .grow(1.0)
        .color(t.fg)
        .on_mount(|_: &mut S, tx: &mut Tx| tx.focus("find-query", true))
        .on_edit(move |s: &mut S| &mut (lens.get_mut)(s).find_input)
        .on_input_change(move |s: &mut S, tx: &mut Tx| {
            let m = (lens.get_mut)(s);
            m.set_find_query(&m.find_input.text.clone());
            m.reveal_active_match(tx);
        })
        .on_key_preview(move |s: &mut S, key: &KeyEvent, tx: &mut Tx| {
            matches!(key.key, Key::Enter | Key::Escape)
                && handle_key((lens.get_mut)(s), key, tx)
        });
    let prev_label = m.strings.previous_match.clone();
    let prev = IconButton::new(&icons::CHEVRON_UP, prev_label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(prev_label)
        .key("find-prev")
        .build(c, move |s: &mut S, tx: &mut Tx| {
            let m = (lens.get_mut)(s);
            if m.find_step(false).is_some() {
                m.reveal_active_match(tx);
            }
        });
    let next_label = m.strings.next_match.clone();
    let next = IconButton::new(&icons::CHEVRON_DOWN, next_label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(next_label)
        .key("find-next")
        .build(c, move |s: &mut S, tx: &mut Tx| {
            let m = (lens.get_mut)(s);
            if m.find_step(true).is_some() {
                m.reveal_active_match(tx);
            }
        });
    let close_label = m.strings.close_find.clone();
    let close = IconButton::new(&icons::CLOSE, close_label.clone())
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(close_label)
        .key("find-close")
        .build(c, move |s: &mut S| (lens.get_mut)(s).close_find());
    mirror(row(), m.strings.rtl)
        .key("find-bar")
        .absolute(0.0, ReaderModel::TOP_BAR_H + 10.0)
        .w_full()
        .justify_end()
        .px(16.0)
        .child(
            mirror(row(), m.strings.rtl)
                .w(620.0_f32.min(m.viewport()[0] - 32.0))
                .h(44.0)
                .px(10.0)
                .gap(6.0)
                .items_center()
                .radius(12.0)
                .fill(t.surface)
                .border(1.0, t.border)
                .child(input)
                .child(
                    text(status)
                        .key("find-status")
                        .font(UI_SMALL.lh(16.0))
                        .color(t.muted),
                )
                .child(prev)
                .child(next)
                .child(close),
        )
}

fn drawer_row(label: &str, ct: &Theme, content: El) -> El {
    drawer_row_hint(label, ct, None, content)
}

fn drawer_row_hint(label: &str, ct: &Theme, hint: Option<String>, content: El) -> El {
    let c = &ct.colors;
    let mut title = row().items_center().gap(4.0).child(
        text(label.to_owned())
            .font(grimoire_theme::CAPTION)
            .color(c.text_secondary),
    );
    if let Some(hint) = hint {
        title = title.child(InfoTip::new(hint).build(c));
    }
    col().w_full().gap(6.0).child(title).child(content)
}

fn settings_drawer<S: 'static>(
    m: &ReaderModel,
    lens: ReaderLens<S>,
    t: &ThemeColors,
    ct: &Theme,
) -> El {
    let c = &ct.colors;
    let st = &m.settings;
    let stepper = |key: &'static str,
                   name: &str,
                   value: String,
                   dec: fn(&mut ReaderModel),
                   inc: fn(&mut ReaderModel)| {
        let dec_label = m.strings.decrease_named.replace("{name}", name);
        let inc_label = m.strings.increase_named.replace("{name}", name);
        row()
            .w_full()
            .gap(8.0)
            .items_center()
            .child(
                IconButton::new(&icons::MINUS, dec_label.clone())
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(dec_label)
                    .key(format!("{key}-dec"))
                    .build(c, move |s: &mut S| dec((lens.get_mut)(s))),
            )
            .child(
                text(value)
                    .font(UI.lh(18.0))
                    .color(c.text_primary)
                    .grow(1.0)
                    .align(Align::Center),
            )
            .child(
                IconButton::new(&icons::PLUS, inc_label.clone())
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .tooltip(inc_label)
                    .key(format!("{key}-inc"))
                    .build(c, move |s: &mut S| inc((lens.get_mut)(s))),
            )
    };
    let margins = stepper(
        "margin",
        &m.strings.margins,
        st.margin_x.to_string(),
        |m| m.update_settings(|s| s.margin_x -= 4.),
        |m| m.update_settings(|s| s.margin_x = (s.margin_x + 4.).min(96.)),
    );
    let size = stepper(
        "size",
        &m.strings.font_size,
        (st.font_size as u32).to_string(),
        |m| m.update_settings(|s| s.font_size -= 1.0),
        |m| m.update_settings(|s| s.font_size = (s.font_size + 1.).min(32.)),
    );
    let lh = stepper(
        "lh",
        &m.strings.line_height,
        format!("{:.1}", st.line_height_times10 as f32 / 10.0),
        |m| {
            m.update_settings(|s| {
                s.line_height_times10 = s.line_height_times10.saturating_sub(1)
            })
        },
        |m| m.update_settings(|s| s.line_height_times10 += 1),
    );
    let spacing = stepper(
        "sp",
        &m.strings.paragraph_spacing,
        (st.paragraph_spacing as u32).to_string(),
        |m| m.update_settings(|s| s.paragraph_spacing -= 2.0),
        |m| {
            m.update_settings(|s| s.paragraph_spacing = (s.paragraph_spacing + 2.).min(32.))
        },
    );
    let width = mirror(row(), m.strings.rtl)
        .w_full()
        .flex_wrap()
        .gap(6.0)
        .children(
            [
                (&m.strings.width_narrow, ReaderWidth::Narrow),
                (&m.strings.width_standard, ReaderWidth::Standard),
                (&m.strings.width_wide, ReaderWidth::Wide),
                (&m.strings.width_full, ReaderWidth::Full),
            ]
            .map(|(label, w)| {
                FilterChip::new(label.to_owned())
                    .active((st.max_width - w.px()).abs() < 1.0)
                    .key(format!("w-{w:?}"))
                    .build(c, move |s: &mut S| {
                        (lens.get_mut)(s).update_settings(|x| x.max_width = w.px())
                    })
            }),
        );
    let align = mirror(row(), m.strings.rtl)
        .w_full()
        .flex_wrap()
        .gap(6.0)
        .children(
            [
                (&m.strings.auto, TextAlign::Auto),
                (&m.strings.align_left, TextAlign::Left),
                (&m.strings.align_center, TextAlign::Center),
                (&m.strings.align_justify, TextAlign::Justify),
                (&m.strings.align_right, TextAlign::Right),
            ]
            .map(|(label, a)| {
                FilterChip::new(label.to_owned())
                    .active(st.align == a)
                    .key(format!("a-{a:?}"))
                    .build(c, move |s: &mut S| {
                        (lens.get_mut)(s).update_settings(|x| x.align = a)
                    })
            }),
        );
    let fonts = mirror(row(), m.strings.rtl)
        .w_full()
        .flex_wrap()
        .gap(6.0)
        .children(
            [
                (&m.strings.font_sans, ReaderFont::Default),
                (&m.strings.font_serif, ReaderFont::Serif),
                (&m.strings.font_mono, ReaderFont::Monospace),
            ]
            .map(|(label, f)| {
                let on = st.font == f;
                FilterChip::new(label.to_owned())
                    .active(on)
                    .key(format!("f-{f:?}"))
                    .build(c, move |s: &mut S| {
                        (lens.get_mut)(s).update_settings(|x| x.font = f.clone())
                    })
            }),
        );
    let custom = match &st.font {
        ReaderFont::Custom(name) => name.as_str(),
        _ => &m.strings.choose_file,
    };
    let fonts = fonts.child(
        FilterChip::new(custom.to_owned())
            .active(matches!(st.font, ReaderFont::Custom(_)))
            .key("f-custom")
            .build(c, move |s: &mut S| {
                (lens.get_mut)(s).push_event(ReaderEvent::ChooseFont)
            }),
    );
    let speech = mirror(row(), m.strings.rtl)
        .gap(6.)
        .flex_wrap()
        .child(
            ActionButton::Ghost
                .sm()
                .leading_icon(&icons::AUDIO)
                .selected(m.speech.is_some())
                .key("drawer-listen")
                .build(c, m.strings.read_aloud.clone(), move |s: &mut S| {
                    let m = (lens.get_mut)(s);
                    m.settings_open = false;
                    m.push_event(ReaderEvent::ToggleReadAloud);
                }),
        )
        .children(m.speech.is_some().then(|| {
            ActionButton::Ghost
                .sm()
                .leading_icon(&icons::STOP)
                .key("drawer-stop")
                .build(c, m.strings.stop.clone(), move |s: &mut S| {
                    (lens.get_mut)(s).push_event(ReaderEvent::StopReadAloud)
                })
        }));
    let mode = mirror(row(), m.strings.rtl)
        .w_full()
        .flex_wrap()
        .gap(6.0)
        .children(
            [
                (&m.strings.scroll, ReadingMode::Continuous),
                (&m.strings.pages, ReadingMode::Paginated),
            ]
            .map(|(label, md)| {
                FilterChip::new(label.to_owned())
                    .active(st.mode == md)
                    .key(format!("m-{md:?}"))
                    .build(c, move |s: &mut S| {
                        (lens.get_mut)(s).update_settings(|x| x.mode = md)
                    })
            }),
        );
    let dir = mirror(row(), m.strings.rtl)
        .w_full()
        .flex_wrap()
        .gap(6.0)
        .children(
            [
                (&m.strings.auto, None),
                (&m.strings.left_to_right, Some(false)),
                (&m.strings.right_to_left, Some(true)),
            ]
            .map(|(label, d)| {
                FilterChip::new(label.to_owned())
                    .active(st.rtl == d)
                    .key(format!("d-{d:?}"))
                    .build(c, move |s: &mut S| {
                        (lens.get_mut)(s).update_settings(|x| x.rtl = d)
                    })
            }),
        );
    let auto_colors = crate::theme::palette_colors(m.palette, m.app_dark, m.amoled);
    let theme_choice = |key: String,
                        label: String,
                        bg: Color,
                        fg: Color,
                        selected: bool,
                        th: Option<ReaderColorTheme>| {
        let face = el()
            .key(key)
            .role("button")
            .label(label.clone())
            .focusable(true)
            .a11y_selected(selected)
            .h(34.0)
            .px(12.0)
            .center()
            .radius(8.0)
            .fill(bg)
            .border(
                if selected { 2.0 } else { 1.0 },
                if selected { c.accent } else { c.border_hairline },
            )
            .hover(bg)
            .child(
                text(label)
                    .truncate()
                    .font(UI_SMALL.lh(16.0))
                    .color(fg),
            );
        face.on_press(move |s: &mut S| {
            let m = (lens.get_mut)(s);
            m.reader_theme = th;
            m.push_event(ReaderEvent::SettingsChanged(m.settings.clone()));
        })
    };
    let themes = mirror(row(), m.strings.rtl)
        .w_full()
        .flex_wrap()
        .gap(6.0)
        .children([
            theme_choice(
                "t-None".into(),
                m.strings.auto.clone(),
                auto_colors.bg,
                auto_colors.fg,
                m.reader_theme.is_none(),
                None,
            ),
            theme_choice(
                "t-Some(Light)".into(),
                m.strings.reader_light.clone(),
                Color::srgb(0xffffff),
                Color::srgb(0x1a1a1f),
                m.reader_theme == Some(ReaderColorTheme::Light),
                Some(ReaderColorTheme::Light),
            ),
            theme_choice(
                "t-Some(Sepia)".into(),
                m.strings.reader_sepia.clone(),
                Color::srgb(0xfbf0d9),
                Color::srgb(0x4a3728),
                m.reader_theme == Some(ReaderColorTheme::Sepia),
                Some(ReaderColorTheme::Sepia),
            ),
            theme_choice(
                "t-Some(Dark)".into(),
                m.strings.reader_dark.clone(),
                Color::srgb(0x16161d),
                Color::srgb(0xd8dae6),
                m.reader_theme == Some(ReaderColorTheme::Dark),
                Some(ReaderColorTheme::Dark),
            ),
            theme_choice(
                "t-Some(Black)".into(),
                m.strings.reader_black.clone(),
                Color::srgb(0x000000),
                Color::srgb(0xcccccc),
                m.reader_theme == Some(ReaderColorTheme::Black),
                Some(ReaderColorTheme::Black),
            ),
        ]);
    let palettes = mirror(row(), m.strings.rtl)
        .w_full()
        .gap(8.0)
        .children(Palette::ALL.map(|p| {
            let color = crate::theme::palette_colors(p, true, false).accent;
            el().key(format!("p-{}", p.key()))
                .role("button")
                .label(m.strings.palette(p).to_owned())
                .focusable(true)
                .size(26.0, 26.0)
                .radius(13.0)
                .fill(color)
                .border(
                    if m.palette == p { 3.0 } else { 1.0 },
                    if m.palette == p { t.fg } else { t.border },
                )
                .a11y_selected(m.palette == p)
                .on_press(move |s: &mut S, _tx: &mut Tx| {
                    let m = (lens.get_mut)(s);
                    m.palette = p;
                    m.push_event(ReaderEvent::PaletteChanged(p));
                })
        }));
    let [vw, vh] = m.viewport();
    let drawer_width = vw.min(392.0);
    mirror(col(), m.strings.rtl)
        .key("settings-drawer")
        .absolute(
            if m.strings.rtl {
                vw - drawer_width
            } else {
                0.0
            },
            ReaderModel::TOP_BAR_H + 1.0,
        )
        .w(drawer_width)
        .h((vh - ReaderModel::TOP_BAR_H - 2.0).max(1.0))
        .scroll(ScrollSpec::default())
        .padding(16.0)
        .fill(c.bg_surface)
        .border(1.0, c.border_hairline)
        .radius(14.0)
        .child(col().w_full().gap(14.0).children([
            drawer_row(&m.strings.font_size, ct, size),
            drawer_row(&m.strings.line_height, ct, lh),
            drawer_row(&m.strings.paragraph_spacing, ct, spacing),
            drawer_row(&m.strings.typeface, ct, fonts),
            drawer_row(&m.strings.margins, ct, margins),
            drawer_row(&m.strings.reading_width, ct, width),
            drawer_row(&m.strings.alignment, ct, align),
            drawer_row(&m.strings.direction, ct, dir),
            drawer_row(&m.strings.reading_mode, ct, mode),
            drawer_row_hint(
                &m.strings.reader_theme,
                ct,
                m.reader_theme.is_some().then(|| m.strings.theme_hint.clone()),
                themes,
            ),
            drawer_row(&m.strings.color_palette, ct, palettes),
            speech,
        ]))
}
