//! The Rune reader view: continuous (virtualized) scrolling and paginated modes, reader chrome,
//! the settings drawer, find bar, read-aloud highlight, illustrations and links.
//!
//! The view is generic over the host's state `S`: pass a [`ReaderLens`] that reaches the
//! [`ReaderModel`] inside it. Text selection uses Rune's native `selectable` text with one
//! `selection_group` over the whole chapter, so a drag selects across paragraphs, double click
//! selects a word and Ctrl/Cmd+C copies, including text in rows that are scrolled out of the
//! mounted window.

use std::rc::Rc;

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
    let m = (lens.get)(s);
    let (vw, vh) = cx.window_size();
    m.set_viewport(vw, vh);
    let theme = if m.follow_system {
        crate::theme::resolve_theme(m.reader_theme, m.palette, cx.system_dark(), m.amoled)
    } else {
        m.theme()
    };
    let flow = m.flow();

    let content = match m.settings.mode {
        ReadingMode::Continuous => continuous(m, &flow, lens, &theme),
        ReadingMode::Paginated => paginated(m, &flow, lens, &theme, vw),
    };

    let mut root = col()
        .key("reader")
        .w_full()
        .h_full()
        .fill(theme.bg)
        .focusable(true)
        .on_key(move |s: &mut S, k: &KeyEvent, tx: &mut Tx| handle_key((lens.get_mut)(s), k, tx))
        .child(content);
    if m.chrome_visible {
        root = root.child(bottom_bar(m, lens, &theme));
        root = root.child(top_bar(m, lens, &theme, vw));
    }
    if m.settings_open {
        root = root.child(settings_drawer(m, lens, &theme));
    }
    if m.find.borrow().open {
        root = root.child(find_bar(m, lens, &theme));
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
    let find_open = m.find.borrow().open;
    match &k.key {
        Key::Escape => {
            if find_open {
                m.close_find();
                return true;
            }
            if m.settings_open {
                m.settings_open = false;
                return true;
            }
            false
        }
        Key::Command('f') if k.mods.cmd => {
            m.open_find();
            true
        }
        Key::Enter if find_open => {
            if m.find_step(!k.mods.shift).is_some() {
                m.reveal_active_match(tx);
            }
            true
        }
        Key::Backspace if find_open => {
            let mut q = m.find.borrow().query.clone();
            q.pop();
            m.set_find_query(&q);
            if !m.find_matches().is_empty() {
                m.reveal_active_match(tx);
            }
            true
        }
        Key::Text(t) if find_open && !k.mods.cmd && !t.chars().all(char::is_control) => {
            let q = format!("{}{}", m.find.borrow().query, t);
            m.set_find_query(&q);
            if !m.find_matches().is_empty() {
                m.reveal_active_match(tx);
            }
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
        &m.i18n.t("reader.previousChapter"),
        &t,
        false,
        m.info.has_previous,
        move |s: &mut S, _tx: &mut Tx| {
            (lens.get_mut)(s).push_event(ReaderEvent::PreviousChapter);
        },
    );
    let next = nav_button(
        "next-chapter",
        &m.i18n.t("reader.nextChapter"),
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
        text(m.i18n.t("reader.endOfChapters"))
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
        m.is_rtl(),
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
            .child(text("Show illustration").font(UI).color(theme.accent))
            .on_press(move |s: &mut S| (lens.get_mut)(s).reveal_image(&src));
    }
    match m.image(src) {
        Some(img) => {
            let (src, alt) = (src.to_owned(), alt.to_owned());
            base.pixels_fit(&img.pixels, SurfaceFit::Fit)
                .focusable(true)
                .role("button")
                .label(format!("View illustration {alt}"))
                .on_press(move |s: &mut S, _tx: &mut Tx| {
                    (lens.get_mut)(s).push_event(ReaderEvent::OpenLightbox {
                        src: src.clone(),
                        alt: alt.clone(),
                    });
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
            .label(format!("Illustration {alt}"))
            .child(text("Loading illustration…").font(UI).color(theme.muted)),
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

fn bar_button<S: 'static>(
    key: &'static str,
    label: &str,
    t: &ThemeColors,
    active: bool,
    f: impl Fn(&mut S, &mut Tx) + 'static,
) -> El {
    el().key(key)
        .role("button")
        .label(label.to_owned())
        .focusable(true)
        .h(32.0)
        .px(10.0)
        .radius(8.0)
        .items_center()
        .justify_center()
        .fill(if active {
            t.accent_soft
        } else {
            Color::srgb(0x000000).alpha(0.0)
        })
        .hover_fill(t.accent_soft)
        .on_press(f)
        .child(text(label.to_owned()).font(UI.lh(18.0)).color(t.fg))
}

fn top_bar<S: 'static>(m: &ReaderModel, lens: ReaderLens<S>, t: &ThemeColors, vw: f32) -> El {
    let compact = vw < 760.0;
    let back = bar_button(
        "back",
        &m.i18n.t("common.back"),
        t,
        false,
        move |s: &mut S, _| (lens.get_mut)(s).push_event(ReaderEvent::Back),
    );
    let title = col()
        .grow(1.0)
        .min_w(0.0)
        .px(8.0)
        .child(
            text(m.info.title.clone())
                .font(TextStyle::new(14.0, 600.0).lh(20.0))
                .color(t.fg)
                .truncate(),
        )
        .child(
            text(m.info.book_title.clone())
                .font(UI_SMALL.lh(16.0))
                .color(t.muted)
                .truncate(),
        );
    let find = bar_button(
        "find",
        &m.i18n.t("common.search"),
        t,
        m.find.borrow().open,
        move |s: &mut S, _| {
            let m = (lens.get_mut)(s);
            if m.find.borrow().open {
                m.close_find()
            } else {
                m.open_find()
            }
        },
    );
    let aa = bar_button("settings", "Aa", t, m.settings_open, move |s: &mut S, _| {
        let m = (lens.get_mut)(s);
        m.settings_open = !m.settings_open;
    });
    let listen = bar_button(
        "read-aloud",
        &m.i18n.t("reader.readAloud"),
        t,
        m.speech.is_some(),
        move |s: &mut S, _| (lens.get_mut)(s).push_event(ReaderEvent::ToggleReadAloud),
    );
    let picker = bar_button(
        "chapters",
        &m.i18n.t("reader.chapters"),
        t,
        false,
        move |s: &mut S, _| (lens.get_mut)(s).push_event(ReaderEvent::OpenChapterPicker),
    );
    let mut bar = row()
        .key("top-bar")
        .absolute(0.0, 0.0)
        .w_full()
        .h(ReaderModel::TOP_BAR_H)
        .px(12.0)
        .gap(2.0)
        .items_center()
        .fill(t.bar_bg)
        .child(back)
        .child(title);
    if !compact {
        bar = bar.child(find).child(listen).child(picker);
    }
    bar = mirror(bar.child(aa), m.i18n.is_rtl());
    col()
        .key("top-bar-wrap")
        .absolute(0.0, 0.0)
        .w_full()
        .h(ReaderModel::TOP_BAR_H + 1.0)
        .child(bar)
        .child(el().w_full().h(1.0).fill(t.border))
}

fn bottom_bar<S: 'static>(m: &ReaderModel, lens: ReaderLens<S>, t: &ThemeColors) -> El {
    let place = m.place();
    let pct = m.percent();
    let label = if m.i18n.locale() != "en" {
        let chapter = format!(
            "{}  {} / {}",
            m.i18n.t("reader.chapters"),
            m.info.number,
            m.info.total
        );
        match m.settings.mode {
            ReadingMode::Paginated => {
                format!("{chapter} · {} / {}", m.page.get() + 1, m.page_count())
            }
            ReadingMode::Continuous if m.settings.show_chapter_percent => {
                format!("{chapter} · {pct}%")
            }
            _ => chapter,
        }
    } else {
        match m.settings.mode {
            ReadingMode::Paginated => format!(
                "Chapter {} of {} · Page {} / {}",
                m.info.number,
                m.info.total,
                m.page.get() + 1,
                m.page_count()
            ),
            ReadingMode::Continuous => {
                if m.settings.show_chapter_percent {
                    format!("Chapter {} of {} · {}%", m.info.number, m.info.total, pct)
                } else {
                    format!("Chapter {} of {}", m.info.number, m.info.total)
                }
            }
        }
    };
    let prev = bar_button(
        "bar-prev",
        &m.i18n.t("reader.previousChapter"),
        t,
        false,
        move |s: &mut S, _| (lens.get_mut)(s).push_event(ReaderEvent::PreviousChapter),
    )
    .opacity(if m.info.has_previous { 1.0 } else { 0.35 });
    let next = bar_button(
        "bar-next",
        &m.i18n.t("reader.nextChapter"),
        t,
        false,
        move |s: &mut S, _| (lens.get_mut)(s).push_event(ReaderEvent::NextChapter),
    )
    .opacity(if m.info.has_next { 1.0 } else { 0.35 });
    let fraction = if m.settings.mode == ReadingMode::Paginated {
        (m.page.get() as f32 + 1.0) / m.page_count() as f32
    } else {
        place as f32
    };
    let track = row()
        .key("progress-track")
        .w_full()
        .h(3.0)
        .fill(t.border)
        .child(
            el().key("progress-fill")
                .w_frac(fraction.clamp(0.0, 1.0))
                .h(3.0)
                .fill(t.accent),
        );
    col()
        .key("bottom-bar")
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
                m.is_rtl(),
            )
            .children([
                prev,
                text(label)
                    .key("progress-label")
                    .font(UI.lh(18.0))
                    .color(t.muted),
                next,
            ]),
        )
}

fn find_bar<S: 'static>(m: &ReaderModel, lens: ReaderLens<S>, t: &ThemeColors) -> El {
    let (query, active) = {
        let f = m.find.borrow();
        (f.query.clone(), f.active)
    };
    let n = m.find_matches().len();
    let status = if query.is_empty() {
        String::new()
    } else if n == 0 {
        m.i18n.t("reader.noMatches")
    } else {
        format!("{} / {}", active + 1, n)
    };
    let shown = if query.is_empty() {
        String::new()
    } else {
        query
    };
    let prev = bar_button(
        "find-prev",
        &m.i18n.t("reader.previousMatch"),
        t,
        false,
        move |s: &mut S, tx| {
            let m = (lens.get_mut)(s);
            if m.find_step(false).is_some() {
                m.reveal_active_match(tx);
            }
        },
    );
    let next = bar_button(
        "find-next",
        &m.i18n.t("reader.nextMatch"),
        t,
        false,
        move |s: &mut S, tx| {
            let m = (lens.get_mut)(s);
            if m.find_step(true).is_some() {
                m.reveal_active_match(tx);
            }
        },
    );
    let close = bar_button("find-close", "✕", t, false, move |s: &mut S, _| {
        (lens.get_mut)(s).close_find()
    });
    row()
        .key("find-bar")
        .absolute(0.0, ReaderModel::TOP_BAR_H + 10.0)
        .w_full()
        .justify_end()
        .px(16.0)
        .child(
            row()
                .w(460.0)
                .h(44.0)
                .px(10.0)
                .gap(6.0)
                .items_center()
                .radius(12.0)
                .fill(t.surface)
                .border(1.0, t.border)
                .children([
                    text(if shown.is_empty() {
                        m.i18n.t("reader.findPlaceholder")
                    } else {
                        shown
                    })
                    .key("find-query")
                    .font(UI.lh(18.0))
                    .color(t.fg)
                    .grow(1.0)
                    .truncate(),
                    text(status)
                        .key("find-status")
                        .font(UI_SMALL.lh(16.0))
                        .color(t.muted),
                    prev,
                    next,
                    close,
                ]),
        )
}

fn chip<S: 'static>(
    key: String,
    label: &str,
    t: &ThemeColors,
    on: bool,
    f: impl Fn(&mut S) + 'static,
) -> El {
    el().key(key)
        .role("button")
        .label(label.to_owned())
        .focusable(true)
        .h(30.0)
        .px(10.0)
        .radius(8.0)
        .items_center()
        .justify_center()
        .fill(if on { t.accent } else { t.surface })
        .hover_fill(if on { t.accent } else { t.accent_soft })
        .on_press(move |s: &mut S, _tx: &mut Tx| f(s))
        .child(text(label.to_owned()).font(UI_SMALL.lh(16.0)).color(if on {
            t.accent_fg
        } else {
            t.fg
        }))
}

fn drawer_row(label: &str, t: &ThemeColors, content: El) -> El {
    col().w_full().gap(6.0).children([
        text(label.to_owned())
            .font(TextStyle::new(11.0, 600.0).lh(14.0))
            .color(t.muted),
        content,
    ])
}

fn settings_drawer<S: 'static>(m: &ReaderModel, lens: ReaderLens<S>, t: &ThemeColors) -> El {
    let st = &m.settings;
    let stepper =
        |key: &'static str, value: String, dec: fn(&mut ReaderModel), inc: fn(&mut ReaderModel)| {
            row().w_full().gap(8.0).items_center().children([
                chip(format!("{key}-dec"), "−", t, false, move |s: &mut S| {
                    dec((lens.get_mut)(s))
                }),
                text(value)
                    .font(UI.lh(18.0))
                    .color(t.fg)
                    .grow(1.0)
                    .align(Align::Center),
                chip(format!("{key}-inc"), "+", t, false, move |s: &mut S| {
                    inc((lens.get_mut)(s))
                }),
            ])
        };
    let size = stepper(
        "size",
        format!("{} px", st.font_size as u32),
        |m| m.update_settings(|s| s.font_size -= 1.0),
        |m| m.update_settings(|s| s.font_size += 1.0),
    );
    let lh = stepper(
        "lh",
        format!("{:.1}", st.line_height_times10 as f32 / 10.0),
        |m| m.update_settings(|s| s.line_height_times10 = s.line_height_times10.saturating_sub(1)),
        |m| m.update_settings(|s| s.line_height_times10 += 1),
    );
    let spacing = stepper(
        "sp",
        format!("{} px", st.paragraph_spacing as u32),
        |m| m.update_settings(|s| s.paragraph_spacing -= 2.0),
        |m| m.update_settings(|s| s.paragraph_spacing += 2.0),
    );
    let width = row().w_full().gap(6.0).children(
        [
            ("Narrow", ReaderWidth::Narrow),
            ("Std", ReaderWidth::Standard),
            ("Wide", ReaderWidth::Wide),
            ("Full", ReaderWidth::Full),
        ]
        .map(|(label, w)| {
            chip(
                format!("w-{label}"),
                label,
                t,
                (st.max_width - w.px()).abs() < 1.0,
                move |s: &mut S| (lens.get_mut)(s).update_settings(|x| x.max_width = w.px()),
            )
        }),
    );
    let align = row().w_full().gap(6.0).children(
        [
            ("Auto", TextAlign::Auto),
            ("Left", TextAlign::Left),
            ("Center", TextAlign::Center),
            ("Justify", TextAlign::Justify),
            ("Right", TextAlign::Right),
        ]
        .map(|(label, a)| {
            chip(
                format!("a-{label}"),
                label,
                t,
                st.align == a,
                move |s: &mut S| (lens.get_mut)(s).update_settings(|x| x.align = a),
            )
        }),
    );
    let fonts = row().w_full().gap(6.0).children(
        [
            ("Sans", ReaderFont::Default),
            ("Serif", ReaderFont::Serif),
            ("Mono", ReaderFont::Monospace),
        ]
        .map(|(label, f)| {
            let on = st.font == f;
            chip(format!("f-{label}"), label, t, on, move |s: &mut S| {
                (lens.get_mut)(s).update_settings(|x| x.font = f.clone())
            })
        }),
    );
    let mode = row().w_full().gap(6.0).children(
        [
            ("Scroll", ReadingMode::Continuous),
            ("Pages", ReadingMode::Paginated),
        ]
        .map(|(label, md)| {
            chip(
                format!("m-{label}"),
                label,
                t,
                st.mode == md,
                move |s: &mut S| (lens.get_mut)(s).update_settings(|x| x.mode = md),
            )
        }),
    );
    let dir = row().w_full().gap(6.0).children(
        [("Auto", None), ("LTR", Some(false)), ("RTL", Some(true))].map(|(label, d)| {
            chip(
                format!("d-{label}"),
                label,
                t,
                st.rtl == d,
                move |s: &mut S| (lens.get_mut)(s).update_settings(|x| x.rtl = d),
            )
        }),
    );
    let themes = row().w_full().gap(6.0).children(
        [
            ("App", None),
            ("Light", Some(ReaderColorTheme::Light)),
            ("Sepia", Some(ReaderColorTheme::Sepia)),
            ("Dark", Some(ReaderColorTheme::Dark)),
            ("Black", Some(ReaderColorTheme::Black)),
        ]
        .map(|(label, th)| {
            chip(
                format!("t-{label}"),
                label,
                t,
                m.reader_theme == th,
                move |s: &mut S| {
                    let m = (lens.get_mut)(s);
                    m.reader_theme = th;
                    m.push_event(ReaderEvent::SettingsChanged(m.settings.clone()));
                },
            )
        }),
    );
    let palettes = row().w_full().gap(8.0).children(Palette::ALL.map(|p| {
        let c = crate::theme::palette_colors(p, true, false).accent;
        el().key(format!("p-{}", p.name()))
            .role("button")
            .label(p.name().to_owned())
            .focusable(true)
            .size(26.0, 26.0)
            .radius(13.0)
            .fill(c)
            .border(
                if m.palette == p { 3.0 } else { 1.0 },
                if m.palette == p { t.fg } else { t.border },
            )
            .on_press(move |s: &mut S, _tx: &mut Tx| (lens.get_mut)(s).palette = p)
    }));
    col()
        .key("settings-drawer")
        .absolute(0.0, ReaderModel::TOP_BAR_H + 1.0)
        .w(320.0)
        .padding(16.0)
        .gap(14.0)
        .fill(t.bar_bg.alpha(1.0))
        .border(1.0, t.border)
        .radius(14.0)
        .children([
            drawer_row("FONT SIZE", t, size),
            drawer_row("LINE HEIGHT", t, lh),
            drawer_row("PARAGRAPH SPACING", t, spacing),
            drawer_row("FONT", t, fonts),
            drawer_row("TEXT WIDTH", t, width),
            drawer_row("ALIGNMENT", t, align),
            drawer_row("DIRECTION", t, dir),
            drawer_row("READING MODE", t, mode),
            drawer_row("READER THEME", t, themes),
            drawer_row("PALETTE", t, palettes),
        ])
}
