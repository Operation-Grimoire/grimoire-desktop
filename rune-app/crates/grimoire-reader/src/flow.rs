//! The chapter laid out as a vertical flow: every block, line and illustration with an exact
//! position, computed with Rune's own text measurer so the numbers are the ones the renderer lays
//! out. The flow is theme independent (colors are roles resolved at paint time) and is what the
//! view virtualizes, paginates, searches and reads reading places from, with no DOM and no
//! asynchronous geometry queries.

use std::collections::HashMap;
use std::ops::Range;

use rune::text::{RichLayoutOptions, measure_line_metrics_styled};
use rune::{Align, Color, Family, Span, TextStyle};

use crate::parser::{Block, ChapterDocument, Inline, ListItem};
use crate::progress::{
    PlaceBlock, PlaceKind, TextPlaces, TopOfPage, byte_offset_of_letter, is_text_place_letter,
    letters_in,
};
use crate::theme::{ReaderFont, ReaderSettings, TextAlign, ThemeColors};

/// A color chosen at paint time from the active [`ThemeColors`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role {
    Fg,
    Muted,
    Accent,
    Surface,
    Border,
    AccentSoft,
}

impl Role {
    pub fn resolve(self, t: &ThemeColors) -> Color {
        match self {
            Role::Fg => t.fg,
            Role::Muted => t.muted,
            Role::Accent => t.accent,
            Role::Surface => t.surface,
            Role::Border => t.border,
            Role::AccentSoft => t.accent_soft,
        }
    }
}

/// One uniformly styled stretch of an item's text.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Run {
    pub range: Range<usize>,
    pub weight: Option<f32>,
    pub italic: bool,
    pub mono: bool,
    pub size: Option<f32>,
    pub color: Option<Role>,
    pub underline: Option<Role>,
    pub bg: Option<Role>,
    /// Inline baseline shift in px (positive raises: superscript).
    pub baseline: f32,
    pub strike: bool,
}

/// What pressing a stretch of text does.
#[derive(Clone, Debug, PartialEq)]
pub enum LinkTarget {
    /// An `http(s)` address.
    Url(String),
    /// A footnote or endnote reference by element id.
    Note(String),
}

/// Text of one item with its styling.
#[derive(Clone, Debug, PartialEq)]
pub struct RichText {
    pub text: String,
    pub runs: Vec<Run>,
    /// Byte ranges that are not chapter text (ruby annotations): never counted as letters.
    pub synthetic: Vec<Range<usize>>,
    pub links: Vec<(Range<usize>, LinkTarget)>,
    pub size: f32,
    pub line_height: f32,
    pub weight: f32,
    pub italic: bool,
    pub mono: bool,
    pub color: Role,
}

impl RichText {
    fn is_synthetic(&self, byte: usize) -> bool {
        self.synthetic.iter().any(|r| r.contains(&byte))
    }

    /// Letters of chapter text (never synthetic) before byte `offset`.
    pub fn letters_before(&self, offset: usize) -> u32 {
        let end = offset.min(self.text.len());
        let mut n = 0;
        for (i, ch) in self.text.char_indices() {
            if i >= end {
                break;
            }
            if is_text_place_letter(ch) && !self.is_synthetic(i) {
                n += ch.len_utf16() as u32;
            }
        }
        n
    }

    /// Chapter-text letters in the whole item.
    pub fn letters(&self) -> u32 {
        self.letters_before(self.text.len())
    }

    /// Byte offset of the `letter`-th chapter letter of this item (the last one when past the end).
    pub fn byte_of_letter(&self, letter: u32) -> usize {
        if self.synthetic.is_empty() {
            return byte_offset_of_letter(&self.text, letter);
        }
        let mut acc = 0u32;
        let mut last = 0usize;
        for (i, ch) in self.text.char_indices() {
            if !is_text_place_letter(ch) || self.is_synthetic(i) {
                continue;
            }
            let w = ch.len_utf16() as u32;
            last = i;
            if letter < acc + w {
                return i;
            }
            acc += w;
        }
        last
    }

    /// The Rune text style of this item.
    pub fn style(&self, family: Family) -> TextStyle {
        let mut s = TextStyle::new(self.size, self.weight).lh(self.line_height).family(if self.mono { Family::Mono } else { family });
        s.italic = self.italic;
        s
    }

    /// Rune spans for `runs`; colors only matter for painting, never for layout.
    pub fn spans(&self, theme: &ThemeColors) -> Vec<Span> {
        self.runs
            .iter()
            .map(|r| {
                let mut s = Span::new(r.range.start, r.range.end);
                s.weight = r.weight;
                s.italic = r.italic;
                s.mono = r.mono;
                s.size = r.size;
                s.color = r.color.map(|c| c.resolve(theme));
                s.bg = r.bg.map(|c| c.resolve(theme));
                if r.bg.is_some() {
                    s.bg_pad = 2.0;
                }
                s.underline = r.underline.map(|c| c.resolve(theme));
                s
            })
            .collect()
    }
}

/// A visual line of a text item (positions relative to the item).
#[derive(Clone, Debug, PartialEq)]
pub struct LineBox {
    pub top: f32,
    pub bottom: f32,
    pub bytes: Range<usize>,
}

/// What an item paints.
#[derive(Clone, Debug, PartialEq)]
pub enum ItemKind {
    Text { rich: RichText, lines: Vec<LineBox>, align: TextAlignment, letters_before: u32 },
    /// A filled rectangle (quote bar, code and table-header background, rule).
    Rect { fill: Role, radius: f32 },
    /// An illustration. `natural` is its pixel size when known.
    Image { src: String, alt: String },
}

/// Horizontal text alignment of an item, in flow terms.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TextAlignment {
    Start,
    Center,
    End,
    Justify,
}

impl TextAlignment {
    pub fn align(self) -> Align {
        match self {
            TextAlignment::Start | TextAlignment::Justify => Align::Start,
            TextAlignment::Center => Align::Center,
            TextAlignment::End => Align::End,
        }
    }
}

/// A positioned piece of a block (relative to the block's top-left corner of the text column).
#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub kind: ItemKind,
}

/// The semantic kind of a laid out block, for place arithmetic and painting.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BlockClass {
    Text,
    Image,
    Separator,
}

/// A laid out top-level block.
#[derive(Clone, Debug, PartialEq)]
pub struct BlockBox {
    pub ordinal: u32,
    pub class: BlockClass,
    /// Absolute content y of the block's first pixel.
    pub top: f32,
    pub height: f32,
    /// Space between the previous block and this one, included in the virtual row but not in `height`.
    pub gap_before: f32,
    pub items: Vec<Item>,
    /// Chapter-text letters of this block.
    pub letters: u32,
    /// Plain text (see `Block::plain_text`), for mapping speech offsets.
    pub plain: String,
}

impl BlockBox {
    pub fn bottom(&self) -> f32 {
        self.top + self.height
    }
}

/// What the flow is laid out for.
#[derive(Clone, Debug, PartialEq)]
pub struct FlowStyle {
    /// Width of the text column in px.
    pub col_w: f32,
    /// Viewport height in px (caps illustrations at 70%).
    pub viewport_h: f32,
    pub font_size: f32,
    pub line_height: f32,
    pub paragraph_spacing: f32,
    pub font: ReaderFont,
    pub align: TextAlign,
    pub rtl: bool,
    pub hide_images: bool,
    /// Space above the chapter title.
    pub top_pad: f32,
    /// Show the chapter title above the text.
    pub title: Option<String>,
}

impl FlowStyle {
    pub fn from_settings(s: &ReaderSettings, col_w: f32, viewport_h: f32, rtl: bool, top_pad: f32, title: Option<String>) -> Self {
        Self {
            col_w,
            viewport_h,
            font_size: s.font_size,
            line_height: s.line_height(),
            paragraph_spacing: s.paragraph_spacing,
            font: s.font.clone(),
            align: s.align,
            rtl,
            hide_images: s.hide_inline_images,
            top_pad,
            title,
        }
    }

    /// The Rune font family for `font`.
    pub fn family(&self) -> Family {
        match &self.font {
            ReaderFont::Default => Family::Sans,
            ReaderFont::Serif => Family::Named("Newsreader, Iowan Old Style, Georgia, serif"),
            ReaderFont::Monospace => Family::Mono,
            ReaderFont::Custom(name) => Family::try_intern(name).unwrap_or(Family::Sans),
        }
    }

    fn alignment(&self) -> TextAlignment {
        match self.align {
            TextAlign::Auto | TextAlign::Left | TextAlign::Right => TextAlignment::Start,
            TextAlign::Center => TextAlignment::Center,
            TextAlign::Justify => TextAlignment::Justify,
        }
    }
}

/// Known pixel sizes of illustrations (`src` → width, height).
pub type ImageSizes = HashMap<String, (u32, u32)>;

/// A laid out chapter.
#[derive(Clone, Debug)]
pub struct Flow {
    pub style: FlowStyle,
    /// Chapter title block shown above the text (not a page).
    pub header: Vec<Item>,
    pub header_h: f32,
    pub blocks: Vec<BlockBox>,
    pub footer_h: f32,
    pub total_h: f32,
    places: TextPlaces,
}

/// Top and bottom of a laid out line in absolute content coordinates.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct LineRef {
    pub block: usize,
    pub item: usize,
    pub line: usize,
    pub top: f32,
    pub bottom: f32,
}

const FOOTER_H: f32 = 56.0 + 48.0 + 32.0;
const TITLE_MARGIN_BOTTOM: f32 = 32.0;
/// Fallback aspect of an illustration that has not loaded.
const PLACEHOLDER_ASPECT: f32 = 2.0 / 3.0;

struct Ctx<'a> {
    st: &'a FlowStyle,
    images: &'a ImageSizes,
}

impl Flow {
    /// Lays `doc` out for `style`.
    pub fn new(doc: &ChapterDocument, style: FlowStyle, images: &ImageSizes) -> Flow {
        let cx = Ctx { st: &style, images };
        let mut header = Vec::new();
        let mut y = style.top_pad;
        if let Some(title) = &style.title {
            let size = style.font_size * 1.65;
            let rich = RichText {
                text: title.clone(),
                runs: Vec::new(),
                synthetic: Vec::new(),
                links: Vec::new(),
                size,
                line_height: (size * 1.2).round(),
                weight: 650.0,
                italic: false,
                mono: false,
                color: Role::Fg,
            };
            let item = text_item(&cx, 0.0, y, style.col_w, rich, TextAlignment::Start);
            y += item.h + TITLE_MARGIN_BOTTOM;
            header.push(item);
        }
        let header_h = y;

        let mut blocks: Vec<BlockBox> = Vec::with_capacity(doc.blocks.len());
        let mut prev_margin = 0.0f32;
        let mut cursor = header_h;
        let mut first = true;
        for cb in &doc.blocks {
            let (margin_top, margin_bottom) = margins(&cb.block, &style);
            let gap = if first { 0.0 } else { prev_margin.max(margin_top) };
            let (items, height, class) = layout_block(&cx, &cb.block);
            let plain = cb.block.plain_text();
            let letters: u32 = items
                .iter()
                .map(|i| match &i.kind {
                    ItemKind::Text { rich, .. } => rich.letters(),
                    _ => 0,
                })
                .sum();
            // `letters_before` of each text item within the block.
            let mut items = items;
            let mut seen = 0u32;
            for it in &mut items {
                if let ItemKind::Text { rich, letters_before, .. } = &mut it.kind {
                    *letters_before = seen;
                    seen += rich.letters();
                }
            }
            cursor += gap;
            blocks.push(BlockBox { ordinal: cb.ordinal, class, top: cursor, height, gap_before: gap, items, letters, plain });
            cursor += height;
            prev_margin = margin_bottom;
            first = false;
        }
        let total_h = cursor + FOOTER_H;
        let places = places_for(&blocks);
        Flow { style, header, header_h, blocks, footer_h: FOOTER_H, total_h, places }
    }

    pub fn places(&self) -> &TextPlaces {
        &self.places
    }

    /// Index of the first block whose bottom is below `y`.
    pub fn block_at_y(&self, y: f32) -> usize {
        self.blocks.partition_point(|b| b.bottom() <= y)
    }

    /// Absolute content y of line `line` of text item `item` in block `block`.
    pub fn line_ref(&self, block: usize, item: usize, line: usize) -> Option<LineRef> {
        let b = self.blocks.get(block)?;
        let it = b.items.get(item)?;
        let ItemKind::Text { lines, .. } = &it.kind else { return None };
        let l = lines.get(line)?;
        Some(LineRef { block, item, line, top: b.top + it.y + l.top, bottom: b.top + it.y + l.bottom })
    }

    /// Every text line in reading order.
    pub fn lines(&self) -> impl Iterator<Item = LineRef> + '_ {
        self.blocks.iter().enumerate().flat_map(move |(bi, b)| {
            b.items.iter().enumerate().flat_map(move |(ii, it)| {
                let n = match &it.kind {
                    ItemKind::Text { lines, .. } => lines.len(),
                    _ => 0,
                };
                (0..n).filter_map(move |li| self.line_ref(bi, ii, li))
            })
        })
    }

    /// The range of blocks sharing the ordinal of block `block` (one reader page).
    pub fn page_blocks(&self, ordinal: u32) -> Range<usize> {
        let start = self.blocks.iter().position(|b| b.ordinal == ordinal);
        match start {
            None => 0..0,
            Some(s) => {
                let e = self.blocks[s..].iter().position(|b| b.ordinal != ordinal).map_or(self.blocks.len(), |n| s + n);
                s..e
            }
        }
    }

    /// Maximum scroll offset for a viewport of `client_h`.
    pub fn max_scroll(&self, client_h: f32) -> f32 {
        (self.total_h - client_h).max(0.0)
    }

    /// `measureTopOfPage`: what sits at `edge_y` (an absolute content y; the scroll offset plus the
    /// 52 px top edge). `scroll_y`/`client_h` decide whether the end is on screen.
    pub fn top_at(&self, edge_y: f32, scroll_y: f32, client_h: f32, has_moved: bool) -> TopOfPage {
        const ROUNDING: f32 = 1.0;
        if self.blocks.is_empty() {
            return TopOfPage::Start;
        }
        if has_moved {
            let last = self.blocks.iter().rev().find(|b| b.class != BlockClass::Separator).unwrap_or(&self.blocks[self.blocks.len() - 1]);
            if last.bottom() <= scroll_y + client_h + ROUNDING || scroll_y + client_h >= self.total_h - ROUNDING {
                return TopOfPage::End;
            }
        }
        if scroll_y <= 0.0 {
            return TopOfPage::Start;
        }
        if self.blocks[0].top >= edge_y - 0.5 {
            return TopOfPage::Start;
        }
        let from = self.block_at_y(edge_y).min(self.blocks.len() - 1);
        for bi in from..self.blocks.len() {
            let b = &self.blocks[bi];
            match b.class {
                BlockClass::Separator => continue,
                BlockClass::Image => {
                    let Some(img) = b.items.iter().find(|i| matches!(i.kind, ItemKind::Image { .. })) else { continue };
                    let (top, bottom) = (b.top + img.y, b.top + img.y + img.h);
                    if bottom <= edge_y {
                        continue;
                    }
                    if top >= edge_y {
                        return TopOfPage::Image { ordinal: b.ordinal, scrolled_past: 0.0 };
                    }
                    let h = img.h.max(1.0);
                    return TopOfPage::Image { ordinal: b.ordinal, scrolled_past: f64::from(((edge_y - top) / h).clamp(0.0, 1.0)) };
                }
                BlockClass::Text => {
                    if b.top >= edge_y - 0.5 {
                        return TopOfPage::Text { ordinal: b.ordinal, letter: self.letters_before_block(bi) };
                    }
                    if let Some(letter) = self.first_whole_line_letter(bi, edge_y) {
                        return TopOfPage::Text { ordinal: b.ordinal, letter };
                    }
                }
            }
        }
        let last = &self.blocks[self.blocks.len() - 1];
        TopOfPage::Text { ordinal: last.ordinal, letter: 0 }
    }

    /// Letters of the page (ordinal) before block `bi`: 0 unless the page spans several blocks.
    fn letters_before_block(&self, bi: usize) -> u32 {
        let ord = self.blocks[bi].ordinal;
        self.blocks[..bi].iter().rev().take_while(|b| b.ordinal == ord).map(|b| b.letters).sum()
    }

    fn first_whole_line_letter(&self, bi: usize, edge_y: f32) -> Option<u32> {
        let min_top = edge_y - 0.5;
        let b = &self.blocks[bi];
        let base = self.letters_before_block(bi);
        for it in &b.items {
            let ItemKind::Text { rich, lines, letters_before, .. } = &it.kind else { continue };
            for l in lines {
                let line_top = b.top + it.y + l.top;
                if line_top >= min_top && rich.letters_before(l.bytes.end) > rich.letters_before(l.bytes.start) {
                    return Some(base + letters_before + rich.letters_before(l.bytes.start));
                }
            }
        }
        None
    }

    /// `scrollTopForTopOfPage`: the scroll offset that puts `top` at `edge_px` below the viewport.
    pub fn scroll_for_top(&self, top: TopOfPage, edge_px: f32, client_h: f32) -> Option<f32> {
        let max = self.max_scroll(client_h);
        let clamp = |v: f32| v.floor().clamp(0.0, max);
        match top {
            TopOfPage::Start => Some(0.0),
            TopOfPage::End => Some(max),
            TopOfPage::Image { ordinal, scrolled_past } => {
                let r = self.page_blocks(ordinal);
                let b = self.blocks[r].iter().find(|b| b.class == BlockClass::Image)?;
                let img = b.items.iter().find(|i| matches!(i.kind, ItemKind::Image { .. }))?;
                let ratio = if scrolled_past.is_finite() { scrolled_past.clamp(0.0, 1.0) as f32 } else { 0.0 };
                Some(clamp(b.top + img.y + img.h * ratio - edge_px))
            }
            TopOfPage::Text { ordinal, letter } => {
                let r = self.page_blocks(ordinal);
                if r.is_empty() {
                    return None;
                }
                let first = &self.blocks[r.start];
                if letter == 0 {
                    return Some(clamp(first.top - edge_px));
                }
                // Walk the page's text items in order, spending letters.
                let mut remaining = letter;
                let mut last_line_top = first.top;
                for bi in r.clone() {
                    let b = &self.blocks[bi];
                    for it in &b.items {
                        let ItemKind::Text { rich, lines, .. } = &it.kind else { continue };
                        let n = rich.letters();
                        if n == 0 {
                            continue;
                        }
                        if remaining < n {
                            let byte = rich.byte_of_letter(remaining);
                            if let Some(l) = lines.iter().find(|l| byte >= l.bytes.start && byte < l.bytes.end).or(lines.last()) {
                                return Some(clamp(b.top + it.y + l.top - edge_px));
                            }
                        }
                        remaining -= n.min(remaining);
                        if let Some(l) = lines.last() {
                            last_line_top = b.top + it.y + l.top;
                        }
                    }
                }
                Some(clamp(last_line_top - edge_px))
            }
        }
    }

    /// The `(block, item, byte range)` stretches of text covering chapter letters
    /// `start..end` of the page with `ordinal` (end exclusive).
    pub fn letter_ranges(&self, ordinal: u32, start: u32, end: u32) -> Vec<(usize, usize, Range<usize>)> {
        let mut out = Vec::new();
        if end <= start {
            return out;
        }
        let mut base = 0u32;
        for bi in self.page_blocks(ordinal) {
            let b = &self.blocks[bi];
            for (ii, it) in b.items.iter().enumerate() {
                let ItemKind::Text { rich, .. } = &it.kind else { continue };
                let n = rich.letters();
                if n == 0 {
                    continue;
                }
                let (lo, hi) = (base, base + n);
                base = hi;
                if start >= hi || end <= lo {
                    continue;
                }
                let s = start.saturating_sub(lo);
                let e = (end - lo).min(n);
                let bs = rich.byte_of_letter(s);
                                let be = {
                    // End just after the last spoken letter, so trailing spaces stay out.
                    let last = rich.byte_of_letter(e - 1);
                    last + rich.text[last..].chars().next().map_or(0, char::len_utf8)
                };
                if be > bs {
                    out.push((bi, ii, bs..be));
                }
            }
        }
        out
    }

    /// Letters of page `ordinal` before the `char_index`-th character of its plain text.
    pub fn letter_of_plain_char(&self, ordinal: u32, char_index: usize) -> u32 {
        let r = self.page_blocks(ordinal);
        let mut plain = String::new();
        for (n, bi) in r.enumerate() {
            if n > 0 {
                plain.push('\n');
            }
            plain.push_str(&self.blocks[bi].plain);
        }
        plain.chars().take(char_index).filter(|c| is_text_place_letter(*c)).map(|c| c.len_utf16() as u32).sum()
    }

    /// Splits the flow into pages of at most `page_h` px: breaks fall only before a whole line
    /// or object, so no line is ever cut. Returns `(top, bottom)` content ranges; pages after the
    /// first start at the line that did not fit.
    pub fn paginate(&self, page_h: f32) -> Vec<(f32, f32)> {
        let mut atoms: Vec<(f32, f32)> = Vec::new();
        for it in &self.header {
            if let ItemKind::Text { lines, .. } = &it.kind {
                atoms.extend(lines.iter().map(|l| (it.y + l.top, it.y + l.bottom)));
            }
        }
        for b in &self.blocks {
            for it in &b.items {
                match &it.kind {
                    ItemKind::Text { lines, .. } => atoms.extend(lines.iter().map(|l| (b.top + it.y + l.top, b.top + it.y + l.bottom))),
                    ItemKind::Image { .. } => atoms.push((b.top + it.y, b.top + it.y + it.h)),
                    ItemKind::Rect { .. } => {}
                }
            }
            if b.class == BlockClass::Separator {
                atoms.push((b.top, b.top + b.height.max(1.0)));
            }
        }
        atoms.sort_by(|a, b| a.0.total_cmp(&b.0).then(a.1.total_cmp(&b.1)));
        let mut pages: Vec<(f32, f32)> = Vec::new();
        let page_h = page_h.max(1.0);
        if atoms.is_empty() {
            return vec![(0.0, page_h)];
        }
        let mut page_top = 0.0f32;
        let mut last_bottom = page_top;
        for &(top, bottom) in &atoms {
            if bottom > page_top + page_h + 0.01 && last_bottom > page_top {
                pages.push((page_top, last_bottom.min(top).max(page_top + 1.0)));
                page_top = top;
            }
            last_bottom = last_bottom.max(bottom);
        }
        pages.push((page_top, last_bottom.max(page_top + 1.0)));
        pages
    }
}

fn places_for(blocks: &[BlockBox]) -> TextPlaces {
    let mut out: Vec<PlaceBlock> = Vec::new();
    for b in blocks {
        let kind = match b.class {
            BlockClass::Image => PlaceKind::Image,
            BlockClass::Separator => PlaceKind::Separator,
            BlockClass::Text => PlaceKind::Text(letters_in(&b.plain)),
        };
        match (out.last_mut(), kind) {
            (Some(last), PlaceKind::Text(n)) if last.ordinal == b.ordinal => {
                if let PlaceKind::Text(prev) = &mut last.kind {
                    *prev += n;
                }
            }
            _ => out.push(PlaceBlock { ordinal: b.ordinal, kind }),
        }
    }
    TextPlaces::new(&out)
}

fn margins(block: &Block, st: &FlowStyle) -> (f32, f32) {
    let p = st.paragraph_spacing;
    match block {
        Block::Heading { level, .. } => {
            let em = st.font_size * heading_scale(*level);
            ((p + em * 0.6).max(em), (p * 0.5).max(em * 0.3))
        }
        Block::HorizontalRule => (p.max(16.0), p.max(16.0)),
        Block::Image { .. } => (p.max(8.0), p.max(8.0)),
        Block::CodeBlock(_) | Block::Table { .. } | Block::Blockquote(_) | Block::List { .. } => (p, p),
        _ => (p, p),
    }
}

fn heading_scale(level: u8) -> f32 {
    match level {
        1 => 1.6,
        2 => 1.4,
        3 => 1.22,
        4 => 1.1,
        _ => 1.0,
    }
}

// ---------------------------------------------------------------------------------------------
// Block layout
// ---------------------------------------------------------------------------------------------

fn layout_block(cx: &Ctx<'_>, block: &Block) -> (Vec<Item>, f32, BlockClass) {
    match block {
        Block::HorizontalRule => {
            let item = Item { x: 0.0, y: 0.0, w: cx.st.col_w, h: 1.0, kind: ItemKind::Rect { fill: Role::Border, radius: 0.0 } };
            (vec![item], 1.0, BlockClass::Separator)
        }
        Block::Image { src, alt, caption } => {
            let (items, h) = image_items(cx, src, alt, caption, 0.0, cx.st.col_w);
            (items, h, BlockClass::Image)
        }
        other => {
            let mut items = Vec::new();
            let h = layout_into(cx, other, 0.0, cx.st.col_w, &mut items, 0.0);
            (items, h, BlockClass::Text)
        }
    }
}

/// Lays `block` into `items` at `y` within `[x, x + w]`, returning the block's height.
fn layout_into(cx: &Ctx<'_>, block: &Block, x: f32, w: f32, items: &mut Vec<Item>, y: f32) -> f32 {
    let st = cx.st;
    let align = st.alignment();
    match block {
        Block::Paragraph(inl) => {
            let rich = rich_from_inlines(inl, st.font_size, st.line_height, 400.0, false, Role::Fg);
            let item = text_item(cx, x, y, w, rich, align);
            let h = item.h;
            items.push(item);
            h
        }
        Block::Heading { level, text } => {
            let size = st.font_size * heading_scale(*level);
            let rich = rich_from_inlines(text, size, (size * 1.25).round().max(size + 4.0), 650.0, false, Role::Fg);
            let item = text_item(cx, x, y, w, rich, TextAlignment::Start);
            let h = item.h;
            items.push(item);
            h
        }
        Block::Blockquote(children) => {
            let indent = 20.0;
            let mut cy = y;
            let bar_idx = items.len();
            items.push(Item { x: if st.rtl { x + w - 3.0 } else { x }, y, w: 3.0, h: 0.0, kind: ItemKind::Rect { fill: Role::Accent, radius: 1.5 } });
            for (i, c) in children.iter().enumerate() {
                if i > 0 {
                    cy += st.paragraph_spacing * 0.6;
                }
                let cx_off = if st.rtl { x } else { x + indent };
                cy += layout_quote_child(cx, c, cx_off, w - indent, items, cy);
            }
            let h = (cy - y).max(0.0);
            items[bar_idx].h = h;
            h
        }
        Block::List { ordered, start, items: li } => layout_list(cx, *ordered, *start, li, x, w, items, y, 0),
        Block::Table { headers, rows } => layout_table(cx, headers, rows, x, w, items, y),
        Block::CodeBlock(code) => {
            let pad = 12.0;
            let size = st.font_size * 0.88;
            let rich = RichText {
                text: code.clone(),
                runs: Vec::new(),
                synthetic: Vec::new(),
                links: Vec::new(),
                size,
                line_height: (size * 1.5).round(),
                weight: 400.0,
                italic: false,
                mono: true,
                color: Role::Fg,
            };
            let bg_idx = items.len();
            items.push(Item { x, y, w, h: 0.0, kind: ItemKind::Rect { fill: Role::Surface, radius: 8.0 } });
            let item = text_item(cx, x + pad, y + pad, w - 2.0 * pad, rich, TextAlignment::Start);
            let h = item.h + 2.0 * pad;
            items.push(item);
            items[bg_idx].h = h;
            h
        }
        Block::Footnote { blocks, .. } => {
            let mut cy = y;
            for (i, c) in blocks.iter().enumerate() {
                if i > 0 {
                    cy += st.paragraph_spacing * 0.5;
                }
                if let Block::Paragraph(inl) = c {
                    let size = st.font_size * 0.86;
                    let rich = rich_from_inlines(inl, size, (size * st.line_height / st.font_size).round(), 400.0, false, Role::Muted);
                    let item = text_item(cx, x, cy, w, rich, align);
                    cy += item.h;
                    items.push(item);
                } else {
                    cy += layout_into(cx, c, x, w, items, cy);
                }
            }
            (cy - y).max(0.0)
        }
        Block::HorizontalRule => {
            items.push(Item { x, y, w, h: 1.0, kind: ItemKind::Rect { fill: Role::Border, radius: 0.0 } });
            1.0
        }
        Block::Image { src, alt, caption } => {
            let (its, h) = image_items(cx, src, alt, caption, y, w);
            items.extend(its.into_iter().map(|mut i| {
                i.x += x;
                i
            }));
            h
        }
    }
}

fn layout_quote_child(cx: &Ctx<'_>, c: &Block, x: f32, w: f32, items: &mut Vec<Item>, y: f32) -> f32 {
    if let Block::Paragraph(inl) = c {
        let st = cx.st;
        let rich = rich_from_inlines(inl, st.font_size, st.line_height, 400.0, true, Role::Fg);
        let item = text_item(cx, x, y, w, rich, st.alignment());
        let h = item.h;
        items.push(item);
        h
    } else {
        layout_into(cx, c, x, w, items, y)
    }
}

#[allow(clippy::too_many_arguments)]
fn layout_list(cx: &Ctx<'_>, ordered: bool, start: u32, li: &[ListItem], x: f32, w: f32, items: &mut Vec<Item>, y: f32, depth: usize) -> f32 {
    let st = cx.st;
    let gutter = 30.0;
    let mut cy = y;
    for (i, entry) in li.iter().enumerate() {
        if i > 0 {
            cy += (st.paragraph_spacing * 0.35).round();
        }
        let marker = if ordered { format!("{}.", start as usize + i) } else if depth.is_multiple_of(2) { "•".to_owned() } else { "◦".to_owned() };
        let text_x = if st.rtl { x } else { x + gutter };
        let text_w = w - gutter;
        let mut item_h = 0.0;
        if !entry.text.is_empty() {
            let rich = rich_from_inlines(&entry.text, st.font_size, st.line_height, 400.0, false, Role::Fg);
            let it = text_item(cx, text_x, cy, text_w, rich, st.alignment());
            item_h = it.h;
            // The marker sits in the gutter on the first line, as muted text.
            let marker_rich = RichText {
                text: marker,
                runs: Vec::new(),
                synthetic: Vec::new(),
                links: Vec::new(),
                size: st.font_size,
                line_height: st.line_height,
                weight: 400.0,
                italic: false,
                mono: false,
                color: Role::Muted,
            };
            let mx = if st.rtl { x + w - gutter } else { x };
            let mut m = text_item(cx, mx, cy, gutter - 6.0, marker_rich, if st.rtl { TextAlignment::Start } else { TextAlignment::End });
            // A marker is never chapter text.
            if let ItemKind::Text { rich, .. } = &mut m.kind {
                rich.synthetic.push(0..rich.text.len());
            }
            items.push(m);
            items.push(it);
        }
        cy += item_h;
        for child in &entry.children {
            if let Block::List { ordered: o, start: s, items: sub } = child {
                cy += (st.paragraph_spacing * 0.35).round();
                cy += layout_list(cx, *o, *s, sub, text_x, text_w, items, cy, depth + 1);
            } else {
                cy += st.paragraph_spacing * 0.5;
                cy += layout_into(cx, child, text_x, text_w, items, cy);
            }
        }
    }
    cy - y
}

fn layout_table(cx: &Ctx<'_>, headers: &[Vec<Inline>], rows: &[Vec<Vec<Inline>>], x: f32, w: f32, items: &mut Vec<Item>, y: f32) -> f32 {
    let st = cx.st;
    let ncols = headers.len().max(rows.iter().map(Vec::len).max().unwrap_or(0)).max(1);
    let (padx, pady) = (10.0, 6.0);
    let size = st.font_size * 0.95;
    let lh = (size * st.line_height / st.font_size).round();
    let rich_for = |inl: &[Inline], header: bool| rich_from_inlines(inl, size, lh, if header { 650.0 } else { 400.0 }, false, Role::Fg);
    // Natural (max-content) width of each column, then fit to the table width.
    let mut natural = vec![40.0f32; ncols];
    let all_rows = std::iter::once((headers, true)).chain(rows.iter().map(|r| (r.as_slice(), false)));
    for (row, header) in all_rows {
        for (c, cell) in row.iter().enumerate() {
            let rich = rich_for(cell, header);
            let spans = rich.spans(&dummy_theme());
            let (tw, _) = rune::text::measure(&rich.text, &spans, rich.style(st.family()), None);
            natural[c] = natural[c].max(tw + 2.0 * padx + 2.0);
        }
    }
    let sum: f32 = natural.iter().sum();
    let col_w: Vec<f32> = if sum <= w {
        let extra = (w - sum) / ncols as f32;
        natural.iter().map(|n| n + extra).collect()
    } else {
        let min = 56.0f32;
        let scale = (w - min * ncols as f32).max(1.0) / (sum - min * ncols as f32).max(1.0);
        natural.iter().map(|n| min + (n - min).max(0.0) * scale).collect()
    };
    let col_x = |c: usize| -> f32 {
        let off: f32 = col_w[..c].iter().sum();
        if st.rtl { x + w - off - col_w[c] } else { x + off }
    };
    let mut cy = y;
    let draw_row = |cells: &[Vec<Inline>], header: bool, cy: &mut f32, items: &mut Vec<Item>| {
        if cells.is_empty() {
            return;
        }
        let mut texts: Vec<(usize, Item)> = Vec::new();
        let mut row_h = 0.0f32;
        for (c, cell) in cells.iter().enumerate() {
            let rich = rich_for(cell, header);
            let it = text_item(cx, col_x(c) + padx, *cy + pady, (col_w[c] - 2.0 * padx).max(8.0), rich, TextAlignment::Start);
            row_h = row_h.max(it.h);
            texts.push((c, it));
        }
        let h = row_h + 2.0 * pady;
        if header {
            items.push(Item { x, y: *cy, w, h, kind: ItemKind::Rect { fill: Role::Surface, radius: 0.0 } });
        }
        for (_, it) in texts {
            items.push(it);
        }
        items.push(Item { x, y: *cy + h - 1.0, w, h: 1.0, kind: ItemKind::Rect { fill: Role::Border, radius: 0.0 } });
        *cy += h;
    };
    if !headers.is_empty() {
        items.push(Item { x, y: cy, w, h: 1.0, kind: ItemKind::Rect { fill: Role::Border, radius: 0.0 } });
        draw_row(headers, true, &mut cy, items);
    }
    for r in rows {
        draw_row(r, false, &mut cy, items);
    }
    cy - y
}

fn image_items(cx: &Ctx<'_>, src: &str, alt: &str, caption: &[Inline], y: f32, w: f32) -> (Vec<Item>, f32) {
    let st = cx.st;
    let max_h = (st.viewport_h * 0.7).max(120.0);
    let (iw, ih) = if st.hide_images && !cx.images.contains_key(src) {
        (w, 44.0)
    } else {
        match cx.images.get(src) {
            Some(&(pw, ph)) if pw > 0 && ph > 0 => {
                let aspect = ph as f32 / pw as f32;
                let mut dw = (pw as f32).min(w);
                let mut dh = dw * aspect;
                if dh > max_h {
                    dh = max_h;
                    dw = dh / aspect;
                }
                (dw, dh)
            }
            _ => {
                let dw = w;
                let dh = (dw * PLACEHOLDER_ASPECT).min(max_h);
                (dw, dh)
            }
        }
    };
    let mut items = Vec::new();
    items.push(Item { x: ((w - iw) / 2.0).max(0.0), y, w: iw, h: ih, kind: ItemKind::Image { src: src.to_owned(), alt: alt.to_owned() } });
    let mut h = ih;
    if !caption.is_empty() {
        let size = st.font_size * 0.85;
        let rich = rich_from_inlines(caption, size, (size * 1.4).round(), 400.0, true, Role::Muted);
        let it = text_item(cx, 0.0, y + ih + 8.0, w, rich, TextAlignment::Center);
        h = ih + 8.0 + it.h;
        items.push(it);
    }
    (items, h)
}

// ---------------------------------------------------------------------------------------------
// Text items
// ---------------------------------------------------------------------------------------------

fn dummy_theme() -> ThemeColors {
    crate::theme::palette_colors(crate::theme::Palette::Default, false, false)
}

fn measure_options(rtl: bool) -> RichLayoutOptions {
    let o = RichLayoutOptions::new();
    if rtl { o.direction(rune::Direction::Rtl) } else { o }
}

/// Lays out `rich` at width `w` and returns the positioned item with its measured lines.
fn text_item(cx: &Ctx<'_>, x: f32, y: f32, w: f32, rich: RichText, align: TextAlignment) -> Item {
    let st = cx.st;
    let spans = rich.spans(&dummy_theme());
    let style = rich.style(st.family());
    let metrics = measure_line_metrics_styled(&rich.text, &spans, style, Some(w.max(1.0)), measure_options(st.rtl));
    let lines: Vec<LineBox> = metrics
        .iter()
        .map(|m| LineBox { top: m.block_min, bottom: m.block_max, bytes: m.range.clone() })
        .collect();
    let h = lines.last().map_or(rich.line_height, |l| l.bottom).max(rich.line_height);
    Item { x, y, w, h, kind: ItemKind::Text { rich, lines, align, letters_before: 0 } }
}

#[derive(Clone, Default)]
struct Fmt {
    bold: bool,
    italic: bool,
    underline: bool,
    strike: bool,
    sup: bool,
    sub: bool,
    code: bool,
    link: Option<LinkTarget>,
}

/// Converts inline content into measured-ready rich text.
fn rich_from_inlines(inl: &[Inline], size: f32, line_height: f32, weight: f32, italic: bool, color: Role) -> RichText {
    let mut rt = RichText {
        text: String::new(),
        runs: Vec::new(),
        synthetic: Vec::new(),
        links: Vec::new(),
        size,
        line_height,
        weight,
        italic,
        mono: false,
        color,
    };
    walk(inl, &Fmt::default(), &mut rt, size);
    rt
}

fn push_run(rt: &mut RichText, text: &str, f: &Fmt, size: f32, synthetic: bool, extra: impl FnOnce(&mut Run)) {
    if text.is_empty() {
        return;
    }
    let start = rt.text.len();
    rt.text.push_str(text);
    let end = rt.text.len();
    let mut run = Run { range: start..end, ..Run::default() };
    if f.bold {
        run.weight = Some(700.0);
    }
    run.italic = f.italic;
    run.mono = f.code;
    if f.code {
        run.bg = Some(Role::Surface);
        run.size = Some(size * 0.9);
    }
    if f.sup || f.sub {
        run.size = Some(size * 0.72);
        run.baseline = if f.sup { size * 0.36 } else { -size * 0.14 };
    }
    if f.underline {
        run.underline = Some(Role::Fg);
    }
    if f.strike {
        run.strike = true;
    }
    if f.link.is_some() {
        run.color = Some(Role::Accent);
        run.underline = Some(Role::Accent);
    }
    extra(&mut run);
    let has_style = run.weight.is_some()
        || run.italic
        || run.mono
        || run.size.is_some()
        || run.color.is_some()
        || run.underline.is_some()
        || run.bg.is_some()
        || run.baseline != 0.0
        || run.strike;
    if has_style {
        rt.runs.push(run);
    }
    if synthetic {
        rt.synthetic.push(start..end);
    }
    if let Some(l) = &f.link {
        rt.links.push((start..end, l.clone()));
    }
}

fn walk(inl: &[Inline], f: &Fmt, rt: &mut RichText, size: f32) {
    for node in inl {
        match node {
            Inline::Text(t) => push_run(rt, t, f, size, false, |_| {}),
            Inline::Code(t) => push_run(rt, t, &Fmt { code: true, ..f.clone() }, size, false, |_| {}),
            Inline::LineBreak => push_run(rt, "\n", f, size, false, |_| {}),
            Inline::Bold(c) => walk(c, &Fmt { bold: true, ..f.clone() }, rt, size),
            Inline::Italic(c) => walk(c, &Fmt { italic: true, ..f.clone() }, rt, size),
            Inline::Underline(c) => walk(c, &Fmt { underline: true, ..f.clone() }, rt, size),
            Inline::Strikethrough(c) => walk(c, &Fmt { strike: true, ..f.clone() }, rt, size),
            Inline::Superscript(c) => walk(c, &Fmt { sup: true, sub: false, ..f.clone() }, rt, size),
            Inline::Subscript(c) => walk(c, &Fmt { sub: true, sup: false, ..f.clone() }, rt, size),
            Inline::Link { href, text } => walk(text, &Fmt { link: Some(LinkTarget::Url(href.clone())), ..f.clone() }, rt, size),
            Inline::NoteRef { id, label } => {
                let fmt = Fmt { sup: true, link: Some(LinkTarget::Note(id.clone())), ..f.clone() };
                push_run(rt, label, &fmt, size, false, |_| {});
            }
            Inline::Ruby { base, annotation } => {
                walk(base, f, rt, size);
                // No ruby typesetter: the annotation follows its base as small raised text, and
                // never counts as chapter text.
                let fmt = Fmt { sup: true, link: None, ..f.clone() };
                let ann = format!("\u{2009}{annotation}");
                push_run(rt, &ann, &fmt, size, true, |r| {
                    r.size = Some(size * 0.55);
                    r.baseline = size * 0.5;
                    r.color = Some(Role::Muted);
                    r.italic = false;
                });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::parser::{ChapterDocument, ReaderPage, parse_chapter_html};
    use crate::progress::{ChapterText, ReadingCheckpoint, letters_in};

    fn style(w: f32) -> FlowStyle {
        FlowStyle {
            col_w: w,
            viewport_h: 800.0,
            font_size: 18.0,
            line_height: 31.0,
            paragraph_spacing: 14.0,
            font: ReaderFont::Default,
            align: TextAlign::Auto,
            rtl: false,
            hide_images: false,
            top_pad: 88.0,
            title: Some("Chapter One".into()),
        }
    }

    fn lorem(n: usize) -> String {
        let words = ["alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa"];
        (0..n).map(|i| words[(i * 7 + i / 3) % words.len()]).collect::<Vec<_>>().join(" ")
    }

    fn doc(paragraphs: usize) -> ChapterDocument {
        let html: String = (0..paragraphs).map(|i| format!("<p>{} {}.</p>", lorem(40 + i % 17), i)).collect();
        parse_chapter_html(&html)
    }

    #[test]
    fn blocks_stack_without_overlap_and_lines_cover_the_text() {
        let flow = Flow::new(&doc(30), style(640.0), &ImageSizes::new());
        assert!(flow.header_h > 88.0);
        let mut prev_bottom = flow.header_h;
        for b in &flow.blocks {
            assert!(b.top >= prev_bottom, "block {} overlaps: {} < {}", b.ordinal, b.top, prev_bottom);
            prev_bottom = b.bottom();
            let ItemKind::Text { rich, lines, .. } = &b.items[0].kind else { panic!() };
            assert!(lines.len() > 1, "a 40+ word paragraph wraps at 640px");
            assert_eq!(lines.first().unwrap().bytes.start, 0);
            assert!(lines.last().unwrap().bytes.end >= rich.text.trim_end().len());
            for w in lines.windows(2) {
                assert!(w[0].bottom <= w[1].top + 0.01);
            }
        }
        assert!((flow.total_h - (prev_bottom + FOOTER_H)).abs() < 0.01);
    }

    #[test]
    fn letters_match_the_place_arithmetic_for_every_block_kind() {
        let html = "<h2>Title here</h2><p>Some <b>bold</b> and <ruby>漢<rt>kan</rt></ruby> text<sup><a epub:type=\"noteref\" href=\"#n1\">1</a></sup></p>\
                    <ul><li>one</li><li>two<ol><li>deep</li></ol></li></ul>\
                    <blockquote><p>quoted words</p><p>more</p></blockquote>\
                    <table><tr><th>A</th><th>B</th></tr><tr><td>cell one</td><td>cell two</td></tr></table>\
                    <pre>code line</pre><hr><p>after</p>";
        let d = parse_chapter_html(html);
        let flow = Flow::new(&d, style(500.0), &ImageSizes::new());
        for (b, cb) in flow.blocks.iter().zip(&d.blocks) {
            assert_eq!(b.letters, letters_in(&cb.block.plain_text()), "block {:?}", cb.block);
        }
        let places = TextPlaces::from_document(&d);
        assert_eq!(flow.places().total(), places.total());
    }

    #[test]
    fn top_at_and_scroll_for_top_are_inverse_on_every_line() {
        let d = doc(40);
        let flow = Flow::new(&d, style(560.0), &ImageSizes::new());
        let client_h = 800.0;
        let edge = 52.0;
        let mut checked = 0;
        for l in flow.lines().step_by(3) {
            if l.top < flow.header_h + 5.0 || l.top > flow.total_h - client_h - 200.0 {
                continue;
            }
            // Scroll so this line sits exactly at the edge.
            let scroll = l.top - edge;
            let top = flow.top_at(scroll + edge, scroll, client_h, true);
            let TopOfPage::Text { ordinal, letter } = top else { panic!("{top:?}") };
            let back = flow.scroll_for_top(top, edge, client_h).unwrap();
            assert!((back - scroll.floor()).abs() <= 1.0, "ordinal {ordinal} letter {letter}: {back} vs {scroll}");
            checked += 1;
        }
        assert!(checked > 20);
    }

    #[test]
    fn start_end_and_images() {
        let d = ChapterDocument::from_pages(&[
            ReaderPage::Text { ordinal: 0, text: lorem(30), html: None },
            ReaderPage::Image { ordinal: 1, url: "a.png".into() },
            ReaderPage::Text { ordinal: 2, text: lorem(400), html: None },
        ]);
        let mut sizes = ImageSizes::new();
        sizes.insert("a.png".into(), (800, 400));
        let flow = Flow::new(&d, style(500.0), &sizes);
        let img = &flow.blocks[1];
        assert_eq!(img.class, BlockClass::Image);
        assert!((img.height - 250.0).abs() < 0.01, "800x400 at 500px wide: {}", img.height);
        assert_eq!(flow.top_at(52.0, 0.0, 800.0, false), TopOfPage::Start);
        let mid = img.top + 125.0;
        let scroll = mid - 52.0;
        let TopOfPage::Image { ordinal, scrolled_past } = flow.top_at(mid, scroll, 400.0, true) else { panic!() };
        assert_eq!(ordinal, 1);
        assert!((scrolled_past - 0.5).abs() < 1e-3);
        let back = flow.scroll_for_top(TopOfPage::Image { ordinal: 1, scrolled_past: 0.5 }, 52.0, 400.0).unwrap();
        assert!((back - scroll.floor()).abs() <= 1.0);
        assert_eq!(flow.top_at(0.0, flow.max_scroll(400.0) + 1.0, 400.0, true), TopOfPage::End);
    }

    #[test]
    fn checkpoint_survives_a_resize_and_a_font_change() {
        let d = doc(60);
        let texts = ChapterText::from_document(&d);
        let wide = Flow::new(&d, style(760.0), &ImageSizes::new());
        let client_h = 800.0;
        let edge = 52.0;
        let scroll = wide.total_h * 0.37;
        let top = wide.top_at(scroll + edge, scroll, client_h, true);
        let cp = ReadingCheckpoint::capture(wide.places(), &texts, top);
        for (w, size) in [(480.0, 18.0), (900.0, 24.0), (620.0, 14.0)] {
            let mut st = style(w);
            st.font_size = size;
            st.line_height = (size * 1.7).round();
            let flow = Flow::new(&d, st, &ImageSizes::new());
            let resolved = cp.resolve(flow.places(), &texts);
            let new_scroll = flow.scroll_for_top(resolved.top, edge, client_h).unwrap();
            let again = flow.top_at(new_scroll + edge, new_scroll, client_h, true);
            // After restoring, the line at the edge shows the same words (±1 line of letters).
            let (TopOfPage::Text { ordinal: o1, letter: l1 }, TopOfPage::Text { ordinal: o2, letter: l2 }) = (top, again) else { panic!("{top:?} {again:?}") };
            let p = flow.places();
            let a = p.before_ordinal(o1) + u64::from(l1);
            let b = p.before_ordinal(o2) + u64::from(l2);
            assert!(a.abs_diff(b) <= 160, "width {w} size {size}: {a} vs {b}");
        }
    }

    #[test]
    fn pagination_never_cuts_a_line() {
        let d = doc(50);
        let flow = Flow::new(&d, style(600.0), &ImageSizes::new());
        let page_h = 640.0;
        let pages = flow.paginate(page_h);
        assert!(pages.len() > 5);
        for (i, &(top, bottom)) in pages.iter().enumerate() {
            assert!(bottom - top <= page_h + 0.5, "page {i}: {}", bottom - top);
            for l in flow.lines() {
                let inside = l.top >= top - 0.01 && l.bottom <= bottom + 0.01;
                let outside = l.bottom <= top + 0.01 || l.top >= bottom - 0.01;
                assert!(inside || outside, "page {i} [{top},{bottom}) cuts a line {l:?}");
            }
        }
        // Pages tile the chapter: every line belongs to exactly one page.
        for l in flow.lines() {
            let n = pages.iter().filter(|(t, b)| l.top >= *t - 0.01 && l.bottom <= *b + 0.01).count();
            assert_eq!(n, 1, "{l:?}");
        }
    }

    #[test]
    fn letter_ranges_find_the_spoken_words() {
        let d = parse_chapter_html("<p>Alpha beta gamma delta.</p><ul><li>one two</li><li>three four</li></ul>");
        let flow = Flow::new(&d, style(600.0), &ImageSizes::new());
        // "beta" = chars 6..10 of paragraph 0.
        let start = flow.letter_of_plain_char(0, 6);
        let end = flow.letter_of_plain_char(0, 10);
        let r = flow.letter_ranges(0, start, end);
        assert_eq!(r.len(), 1);
        let ItemKind::Text { rich, .. } = &flow.blocks[0].items[0].kind else { panic!() };
        assert_eq!(&rich.text[r[0].2.clone()], "beta");
        // A range spanning two list items yields two stretches.
        let start = flow.letter_of_plain_char(1, 4);
        let end = flow.letter_of_plain_char(1, 14);
        let r = flow.letter_ranges(1, start, end);
        assert_eq!(r.len(), 2, "{r:?}");
    }
}
