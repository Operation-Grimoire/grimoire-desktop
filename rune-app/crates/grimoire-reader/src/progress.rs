//! Reading places and checkpoints: a Rust twin of `src/utils/readerProgress.ts`
//! (and so of `io.grimoire.reading.place.TextPlaces` in reading-core).
//!
//! A reading place is screen-size independent: the count of non-whitespace UTF-16 units before the
//! line at the 52 px top edge, summed over the chapter's pages (an inline image weighs
//! [`TEXT_PLACE_IMAGE_WEIGHT`] letters, a separator nothing). Every function here is pure and
//! deterministic, and the numeric behavior is the same as the TypeScript module's so a place saved
//! by this reader opens at the same spot in the web reader, on Android and on other devices.
//!
//! On top of the place sits [`ReadingCheckpoint`], the unit the view saves and restores:
//! `{ paragraph_index, char_offset, fraction, snippet }` plus the exact [`TopOfPage`], with a
//! fallback chain snippet → paragraph → fraction when the chapter text changed since it was saved,
//! and [`ProgressTracker`], the debounce / idle / completion state machine (Incognito-aware).

use std::collections::HashMap;

use serde::{Deserialize, Serialize};

use crate::parser::{ChapterDocument, ReaderPage};

/// Constant height of the floating reader top bar, whether chrome is visible or hidden.
pub const READER_TOP_EDGE_PX: f32 = 52.0;
/// Letter weight of an inline image (`TextPlaces.IMAGE` in reading-core).
pub const TEXT_PLACE_IMAGE_WEIGHT: u32 = 500;
/// Stored just below 1 when the end is on screen while the chapter is still unread.
pub const TEXT_PLACE_UNFINISHED_END: f64 = 0.9999;
/// How long a one-screen chapter stays wholly visible before leaving marks its place finished.
pub const ONE_SCREEN_READ_MS: u64 = 3000;
/// How long the reader stands still before the position is saved (`savePositionSoon`).
pub const SAVE_DEBOUNCE_MS: u64 = 160;
/// How long the reader stands still before reading counts as paused (`READING_IDLE_MS`).
pub const READING_IDLE_MS: u64 = 6000;
/// Browsers round two heights apart, so a chapter that just fits can measure a pixel taller.
const ROUNDING_PX: f32 = 1.0;

// ---------------------------------------------------------------------------------------------
// Letters
// ---------------------------------------------------------------------------------------------

/// Whether `ch` counts as a place letter: everything but whitespace, matching Kotlin's
/// `!Char.isWhitespace()` as the TS module spells it. No-break space and the control separators
/// U+001C..U+001F are whitespace; zero-width space (U+200B) and the BOM (U+FEFF) are letters.
pub fn is_text_place_letter(ch: char) -> bool {
    if ch == '\u{FEFF}' {
        return true;
    }
    // JavaScript `\s` (without U+FEFF, handled above) plus U+001C..U+001F.
    !matches!(
        ch,
        '\t' | '\n' | '\u{0B}' | '\u{0C}' | '\r' | ' ' | '\u{1C}'..='\u{1F}' | '\u{A0}' | '\u{1680}'
            | '\u{2000}'..='\u{200A}' | '\u{2028}' | '\u{2029}' | '\u{202F}' | '\u{205F}' | '\u{3000}'
    )
}

/// Non-whitespace UTF-16 units in `text` (astral characters count 2, as in the JS and Kotlin
/// `String`s the place was defined on).
pub fn letters_in(text: &str) -> u32 {
    text.chars().filter(|c| is_text_place_letter(*c)).map(|c| c.len_utf16() as u32).sum()
}

/// Letters in `text` before the UTF-8 byte `offset` (rounded down to a character boundary).
pub fn letters_before(text: &str, offset: usize) -> u32 {
    let end = offset.min(text.len());
    let mut n = 0;
    for (i, c) in text.char_indices() {
        if i >= end {
            break;
        }
        if is_text_place_letter(c) {
            n += c.len_utf16() as u32;
        }
    }
    n
}

/// UTF-8 byte offset of the `letter`-th non-whitespace unit (0-based), never inside a character.
/// Past the last letter it is the start of the last letter's character; without letters, 0.
pub fn byte_offset_of_letter(text: &str, letter: u32) -> usize {
    let mut acc = 0u32;
    let mut last = 0usize;
    for (i, c) in text.char_indices() {
        if !is_text_place_letter(c) {
            continue;
        }
        let w = c.len_utf16() as u32;
        last = i;
        if letter < acc + w {
            return i;
        }
        acc += w;
    }
    last
}

// ---------------------------------------------------------------------------------------------
// Places
// ---------------------------------------------------------------------------------------------

/// What the top edge of the reader shows (`TopOfPage`), serialized exactly as the engine's JSON.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum TopOfPage {
    Start,
    End,
    Text { ordinal: u32, letter: u32 },
    Image { ordinal: u32, scrolled_past: f64 },
}

/// The weight class of a page for place arithmetic.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlaceKind {
    /// A text page of this many letters.
    Text(u32),
    Image,
    Separator,
}

/// One page of the chapter as [`TextPlaces`] sees it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PlaceBlock {
    pub ordinal: u32,
    pub kind: PlaceKind,
}

impl PlaceBlock {
    pub fn text(ordinal: u32, text: &str) -> Self {
        Self { ordinal, kind: PlaceKind::Text(letters_in(text)) }
    }
    pub fn image(ordinal: u32) -> Self {
        Self { ordinal, kind: PlaceKind::Image }
    }
    pub fn separator(ordinal: u32) -> Self {
        Self { ordinal, kind: PlaceKind::Separator }
    }
}

/// Rust twin of the TypeScript `TextPlaces` class.
#[derive(Clone, Debug)]
pub struct TextPlaces {
    pages: Vec<PlaceBlock>,
    before: Vec<u64>,
    by_ordinal: HashMap<u32, usize>,
}

impl TextPlaces {
    pub fn new(pages: &[PlaceBlock]) -> Self {
        let mut before = Vec::with_capacity(pages.len() + 1);
        before.push(0u64);
        let mut by_ordinal = HashMap::with_capacity(pages.len());
        for (i, p) in pages.iter().enumerate() {
            by_ordinal.insert(p.ordinal, i);
            let w = match p.kind {
                PlaceKind::Text(n) => u64::from(n),
                PlaceKind::Image => u64::from(TEXT_PLACE_IMAGE_WEIGHT),
                PlaceKind::Separator => 0,
            };
            before.push(before[i] + w);
        }
        Self { pages: pages.to_vec(), before, by_ordinal }
    }

    /// Places for the engine's reader pages; text weights come from each page's plain `text`.
    pub fn from_pages(pages: &[ReaderPage]) -> Self {
        let blocks: Vec<PlaceBlock> = pages
            .iter()
            .map(|p| match p {
                ReaderPage::Text { ordinal, text, .. } => PlaceBlock::text(*ordinal, text),
                ReaderPage::Image { ordinal, .. } => PlaceBlock::image(*ordinal),
                ReaderPage::Separator { ordinal } => PlaceBlock::separator(*ordinal),
            })
            .collect();
        Self::new(&blocks)
    }

    /// Places for a parsed document: consecutive blocks sharing an ordinal merge into one page.
    pub fn from_document(doc: &ChapterDocument) -> Self {
        let mut blocks: Vec<PlaceBlock> = Vec::new();
        for b in &doc.blocks {
            let kind = match &b.block {
                crate::parser::Block::Image { .. } => PlaceKind::Image,
                crate::parser::Block::HorizontalRule => PlaceKind::Separator,
                other => PlaceKind::Text(letters_in(&other.plain_text())),
            };
            match (blocks.last_mut(), kind) {
                (Some(last), PlaceKind::Text(n)) if last.ordinal == b.ordinal => {
                    if let PlaceKind::Text(prev) = &mut last.kind {
                        *prev += n;
                    }
                }
                _ => blocks.push(PlaceBlock { ordinal: b.ordinal, kind }),
            }
        }
        Self::new(&blocks)
    }

    pub fn pages(&self) -> &[PlaceBlock] {
        &self.pages
    }

    /// Total letters of the chapter.
    pub fn total(&self) -> u64 {
        *self.before.last().unwrap_or(&0)
    }

    /// Letters before the page with `ordinal` (0 for an unknown one).
    pub fn before_ordinal(&self, ordinal: u32) -> u64 {
        self.by_ordinal.get(&ordinal).map_or(0, |&i| self.before[i])
    }

    pub fn has_ordinal(&self, ordinal: u32) -> bool {
        self.by_ordinal.contains_key(&ordinal)
    }

    /// Letters in the page with `ordinal` (images weigh 500).
    pub fn size_of(&self, ordinal: u32) -> Option<u32> {
        self.by_ordinal.get(&ordinal).map(|&i| (self.before[i + 1] - self.before[i]) as u32)
    }

    /// The reading place in `[0, 1]` that `top` stands for.
    pub fn place_at(&self, top: TopOfPage) -> f64 {
        if matches!(top, TopOfPage::End) {
            return 1.0;
        }
        let total = self.total();
        if total == 0 || matches!(top, TopOfPage::Start) {
            return 0.0;
        }
        let (ordinal, text_letter, scrolled) = match top {
            TopOfPage::Text { ordinal, letter } => (ordinal, Some(letter), 0.0),
            TopOfPage::Image { ordinal, scrolled_past } => (ordinal, None, scrolled_past),
            _ => unreachable!(),
        };
        let Some(&idx) = self.by_ordinal.get(&ordinal) else { return 0.0 };
        let size = self.before[idx + 1] - self.before[idx];
        let inside = match text_letter {
            Some(letter) => u64::from(letter).min(size),
            None => {
                let ratio = if scrolled.is_finite() { scrolled.clamp(0.0, 1.0) } else { 0.0 };
                (ratio * f64::from(TEXT_PLACE_IMAGE_WEIGHT)).floor() as u64
            }
        };
        let passed = (self.before[idx] + size.min(inside)).min(total - 1);
        passed as f64 / total as f64
    }

    /// The top of page that `place` stands for, or `None` for a non-finite place.
    pub fn top_for(&self, place: f64) -> Option<TopOfPage> {
        if !place.is_finite() {
            return None;
        }
        if place >= 1.0 {
            return Some(TopOfPage::End);
        }
        let total = self.total();
        if total == 0 {
            return Some(TopOfPage::Start);
        }
        // JavaScript Math.round: halves round up (the argument is never negative here).
        let passed = ((place.max(0.0) * total as f64) + 0.5).floor() as u64;
        let passed = passed.min(total - 1);
        if passed == 0 {
            return Some(TopOfPage::Start);
        }
        let mut lo = 0usize;
        let mut hi = self.pages.len() - 1;
        while lo < hi {
            let mid = (lo + hi).div_ceil(2);
            if self.before[mid] <= passed {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        while lo + 1 < self.pages.len() && self.before[lo + 1] <= passed {
            lo += 1;
        }
        let page = self.pages[lo];
        let inside = passed - self.before[lo];
        Some(match page.kind {
            PlaceKind::Text(_) => TopOfPage::Text { ordinal: page.ordinal, letter: inside as u32 },
            _ => TopOfPage::Image {
                ordinal: page.ordinal,
                scrolled_past: inside as f64 / f64::from(TEXT_PLACE_IMAGE_WEIGHT),
            },
        })
    }
}

/// The effective place for opening, Continue and percentages: an unread chapter whose stored
/// place is finished (`>= 1`) counts as the start.
pub fn effective_place(read: bool, place: f64) -> f64 {
    if !read && place.is_finite() && place >= 1.0 { 0.0 } else { place }
}

/// The place to store: exact `1` is reserved for a read chapter.
pub fn stored_place(read: bool, place: f64) -> f64 {
    if !read && place.is_finite() && place >= 1.0 { TEXT_PLACE_UNFINISHED_END } else { place }
}

/// Whole percent shown for `place`: rounded down, with 100 only at `>= 1`.
pub fn shown_percent(place: f64) -> u8 {
    if !place.is_finite() || place <= 0.0 {
        return 0;
    }
    if place >= 1.0 {
        return 100;
    }
    ((place * 100.0 + 1e-5).floor() as u8).min(99)
}

/// [`shown_percent`] after [`effective_place`], so an unread finished chapter shows 0.
pub fn shown_percent_for(read: bool, place: f64) -> u8 {
    shown_percent(effective_place(read, place))
}

/// Index of the utterance holding letter `k` for `place`, restarting at 0 only for `<= 0` or `>= 1`.
/// `utterances` are `(ordinal, letter)`; `places` knows the pages.
pub fn utterance_index_for_place(places: &TextPlaces, utterances: &[(u32, u32)], place: f64) -> usize {
    if utterances.is_empty() || !place.is_finite() || place <= 0.0 || place >= 1.0 || places.total() == 0 {
        return 0;
    }
    match places.top_for(place) {
        None | Some(TopOfPage::Start) | Some(TopOfPage::End) => 0,
        Some(TopOfPage::Image { ordinal, .. }) => utterances
            .iter()
            .position(|(o, _)| *o > ordinal)
            .unwrap_or(utterances.len() - 1),
        Some(TopOfPage::Text { ordinal, letter }) => {
            let mut matched = 0;
            for (i, (o, l)) in utterances.iter().enumerate() {
                if *o < ordinal || (*o == ordinal && *l <= letter) {
                    matched = i;
                } else {
                    break;
                }
            }
            matched
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Scroll geometry
// ---------------------------------------------------------------------------------------------

/// Normalizes a raw fraction to `[0, 1]`, or `None` for non-finite input.
pub fn normalize_progress_fraction(value: f64) -> Option<f64> {
    if !value.is_finite() {
        return None;
    }
    Some(value.clamp(0.0, 1.0))
}

/// Whether the whole chapter is on screen, so it can never scroll.
pub fn content_fits_viewport(scroll_height: f32, client_height: f32) -> bool {
    scroll_height > 0.0 && client_height > 0.0 && scroll_height <= client_height + ROUNDING_PX
}

/// A clamped, percentage-quantized `[0, 1]` reading fraction from scroll geometry.
pub fn progress_fraction_for_scroll(scroll_top: f32, scroll_height: f32, client_height: f32) -> f64 {
    if !(scroll_top.is_finite() && scroll_height.is_finite() && client_height.is_finite()) {
        return 0.0;
    }
    if content_fits_viewport(scroll_height, client_height) {
        return 1.0;
    }
    let max = scroll_height - client_height;
    if max <= 0.0 {
        return 0.0;
    }
    let ratio = f64::from((scroll_top / max).clamp(0.0, 1.0));
    ((ratio * 100.0).round()) / 100.0
}

/// The scroll offset in px for a synced `[0, 1]` fraction on the current viewport.
pub fn scroll_top_for_fraction(fraction: f64, scroll_height: f32, client_height: f32) -> f32 {
    let Some(n) = normalize_progress_fraction(fraction) else { return 0.0 };
    if !(scroll_height.is_finite() && client_height.is_finite()) {
        return 0.0;
    }
    let max = (scroll_height - client_height).max(0.0);
    if max <= 0.0 { 0.0 } else { (n * f64::from(max)).round() as f32 }
}

/// The reader's scroll geometry with its paragraphs top to bottom in the same coordinates.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ReadingView {
    pub scroll_top: f32,
    pub scroll_height: f32,
    pub client_height: f32,
    /// `(top, bottom)` of every paragraph.
    pub paragraphs: Vec<(f32, f32)>,
}

/// The "mark as read" strategy (`MarkAsReadStrategy` plus its thresholds).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum MarkAsReadRule {
    Percent { threshold: u32 },
    ParagraphsFromEnd { paragraphs: u32 },
    AtEnd,
}

impl Default for MarkAsReadRule {
    fn default() -> Self {
        MarkAsReadRule::Percent { threshold: 95 }
    }
}

/// Whether scrolling to this place marks the chapter read under `rule`.
pub fn scroll_marks_read(view: &ReadingView, rule: MarkAsReadRule) -> bool {
    let bottom = view.scroll_top + view.client_height;
    match rule {
        MarkAsReadRule::Percent { threshold } => {
            let f = progress_fraction_for_scroll(view.scroll_top, view.scroll_height, view.client_height);
            (f * 100.0).round() as u32 >= threshold
        }
        MarkAsReadRule::AtEnd => bottom >= view.scroll_height - ROUNDING_PX,
        MarkAsReadRule::ParagraphsFromEnd { paragraphs } => {
            let reached = view.paragraphs.iter().filter(|(top, _)| *top <= bottom).count().max(1);
            (view.paragraphs.len() - reached) as u32 <= paragraphs
        }
    }
}

/// Whether the chapter counts as read where it opened, before any scrolling.
pub fn opening_marks_read(view: &ReadingView, rule: MarkAsReadRule) -> bool {
    if content_fits_viewport(view.scroll_height, view.client_height) {
        return true;
    }
    let MarkAsReadRule::ParagraphsFromEnd { paragraphs } = rule else { return false };
    let bottom = view.scroll_top + view.client_height;
    let shown = view.paragraphs.iter().filter(|(_, b)| *b <= bottom).count();
    shown > 0 && (view.paragraphs.len() - shown) as u32 <= paragraphs
}

// ---------------------------------------------------------------------------------------------
// Checkpoints
// ---------------------------------------------------------------------------------------------

/// Letters of the snippet stored with a checkpoint.
pub const SNIPPET_LETTERS: usize = 40;

/// The text of each page keyed by ordinal, for snippets and snippet relocation.
#[derive(Clone, Debug, Default)]
pub struct ChapterText {
    /// `(ordinal, text)` in reading order; blocks sharing an ordinal are joined with `\n`.
    pages: Vec<(u32, String)>,
    index: HashMap<u32, usize>,
}

impl ChapterText {
    pub fn from_document(doc: &ChapterDocument) -> Self {
        let mut pages: Vec<(u32, String)> = Vec::new();
        for b in &doc.blocks {
            let t = b.block.plain_text();
            match pages.last_mut() {
                Some((o, s)) if *o == b.ordinal => {
                    s.push('\n');
                    s.push_str(&t);
                }
                _ => pages.push((b.ordinal, t)),
            }
        }
        let index = pages.iter().enumerate().map(|(i, (o, _))| (*o, i)).collect();
        Self { pages, index }
    }

    pub fn text_of(&self, ordinal: u32) -> Option<&str> {
        self.index.get(&ordinal).map(|&i| self.pages[i].1.as_str())
    }

    pub fn pages(&self) -> &[(u32, String)] {
        &self.pages
    }
}

/// What the reader saves for a place, and syncs between devices.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ReadingCheckpoint {
    /// Ordinal of the page at the top edge (the last page for the end, 0 for the start).
    pub paragraph_index: u32,
    /// Non-whitespace letters into that page (always 0 for images).
    pub char_offset: u32,
    /// The reading place in `[0, 1]`.
    pub fraction: f64,
    /// The next [`SNIPPET_LETTERS`] letters (whitespace removed) from this place, to find it again
    /// when the page numbering or text changed.
    pub snippet: String,
    /// The exact top of page.
    pub top: TopOfPage,
}

/// How a checkpoint was matched to a (possibly changed) chapter.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Anchor {
    /// Same ordinal and the snippet still reads there.
    Exact,
    /// The snippet was found somewhere else in the chapter.
    Snippet,
    /// The paragraph exists but its text changed: its letter offset, clamped.
    Paragraph,
    /// Only the fraction remained.
    Fraction,
}

/// The result of resolving a checkpoint against a chapter.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Resolved {
    pub top: TopOfPage,
    pub anchor: Anchor,
}

fn letters_only(text: &str) -> String {
    text.chars().filter(|c| is_text_place_letter(*c)).collect()
}

impl ReadingCheckpoint {
    /// Captures the checkpoint for `top`.
    pub fn capture(places: &TextPlaces, texts: &ChapterText, top: TopOfPage) -> Self {
        let fraction = places.place_at(top);
        let last_ordinal = places.pages().last().map_or(0, |p| p.ordinal);
        let (paragraph_index, char_offset) = match top {
            TopOfPage::Start => (0, 0),
            TopOfPage::End => (last_ordinal, 0),
            TopOfPage::Text { ordinal, letter } => (ordinal, letter),
            TopOfPage::Image { ordinal, .. } => (ordinal, 0),
        };
        let snippet = match top {
            TopOfPage::Text { ordinal, letter } => snippet_at(texts, ordinal, letter),
            TopOfPage::Start => texts.pages.first().map(|(o, _)| snippet_at(texts, *o, 0)).unwrap_or_default(),
            _ => String::new(),
        };
        Self { paragraph_index, char_offset, fraction, snippet, top }
    }

    /// Resolves this checkpoint against `places` / `texts`: exact place when the paragraph and
    /// snippet still agree, else the snippet's new home, else the paragraph, else the fraction.
    pub fn resolve(&self, places: &TextPlaces, texts: &ChapterText) -> Resolved {
        match self.top {
            TopOfPage::Start => return Resolved { top: TopOfPage::Start, anchor: Anchor::Exact },
            TopOfPage::End => return Resolved { top: TopOfPage::End, anchor: Anchor::Exact },
            _ => {}
        }
        if let TopOfPage::Image { ordinal, scrolled_past } = self.top
            && places.has_ordinal(ordinal)
        {
            return Resolved { top: TopOfPage::Image { ordinal, scrolled_past }, anchor: Anchor::Exact };
        }
        if let TopOfPage::Text { ordinal, letter } = self.top
            && let Some(size) = places.size_of(ordinal)
        {
            let clamped = letter.min(size.saturating_sub(1));
            if self.snippet.is_empty() || snippet_at(texts, ordinal, letter) == self.snippet {
                return Resolved { top: TopOfPage::Text { ordinal, letter: clamped }, anchor: Anchor::Exact };
            }
            if let Some(found) = self.find_snippet(texts, ordinal) {
                return Resolved { top: found, anchor: Anchor::Snippet };
            }
            return Resolved { top: TopOfPage::Text { ordinal, letter: clamped }, anchor: Anchor::Paragraph };
        }
        if let Some(found) = self.find_snippet(texts, self.paragraph_index) {
            return Resolved { top: found, anchor: Anchor::Snippet };
        }
        let top = places.top_for(self.fraction).unwrap_or(TopOfPage::Start);
        Resolved { top, anchor: Anchor::Fraction }
    }

    /// The occurrence of the snippet nearest `near_ordinal`.
    fn find_snippet(&self, texts: &ChapterText, near_ordinal: u32) -> Option<TopOfPage> {
        if self.snippet.chars().count() < 8 {
            return None;
        }
        let mut best: Option<(u32, TopOfPage)> = None;
        for (ordinal, text) in texts.pages() {
            let flat = letters_only(text);
            let mut from = 0usize;
            while let Some(pos) = flat[from..].find(&self.snippet) {
                let at = from + pos;
                let letter = letters_in(&flat[..at]);
                let dist = ordinal.abs_diff(near_ordinal);
                if best.is_none_or(|(d, _)| dist < d) {
                    best = Some((dist, TopOfPage::Text { ordinal: *ordinal, letter }));
                }
                from = at + self.snippet.chars().next().map_or(1, char::len_utf8);
                if from >= flat.len() {
                    break;
                }
            }
        }
        best.map(|(_, t)| t)
    }
}

fn snippet_at(texts: &ChapterText, ordinal: u32, letter: u32) -> String {
    let Some(text) = texts.text_of(ordinal) else { return String::new() };
    let start = byte_offset_of_letter(text, letter);
    text[start..].chars().filter(|c| is_text_place_letter(*c)).take(SNIPPET_LETTERS).collect()
}

// ---------------------------------------------------------------------------------------------
// Progress tracker
// ---------------------------------------------------------------------------------------------

/// What a [`ProgressTracker`] asks the host to do.
#[derive(Clone, Debug, PartialEq)]
pub enum ProgressEvent {
    /// Persist this position (`position` RPC). `recording` is false in Incognito.
    Save {
        checkpoint: ReadingCheckpoint,
        recording: bool,
        final_save: bool,
        user_initiated: bool,
    },
    /// The reader has stood still: tell the engine so sync can run (`readingPaused`).
    ReadingPaused,
    /// The chapter counts as read now (`markCurrentChapterRead`).
    ChapterRead { after_scroll: bool },
}

/// Debounce, idle and completion rules for one open chapter. Time is passed in as milliseconds
/// from any monotonic origin, so the machine is deterministic and tested without a clock.
#[derive(Clone, Debug)]
pub struct ProgressTracker {
    rule: MarkAsReadRule,
    recording: bool,
    marked_read: bool,
    user_moved: bool,
    pending: Option<ReadingCheckpoint>,
    save_at: Option<u64>,
    idle_at: Option<u64>,
    saved_since_idle: bool,
    one_screen_at: Option<u64>,
    last_top: Option<TopOfPage>,
    last_saved: Option<TopOfPage>,
    already_read: bool,
}

impl ProgressTracker {
    /// `recording` is false while the chapter is open in Incognito. `already_read` chapters never
    /// emit [`ProgressEvent::ChapterRead`].
    pub fn new(rule: MarkAsReadRule, recording: bool, already_read: bool) -> Self {
        Self {
            rule,
            recording,
            marked_read: false,
            user_moved: false,
            pending: None,
            save_at: None,
            idle_at: None,
            saved_since_idle: false,
            one_screen_at: None,
            last_top: None,
            last_saved: None,
            already_read,
        }
    }

    pub fn set_recording(&mut self, recording: bool) {
        if self.recording != recording {
            self.pending = None;
            self.user_moved = false;
        }
        self.recording = recording;
        if !recording {
            self.save_at = None;
            self.idle_at = None;
            self.saved_since_idle = false;
            self.one_screen_at = None;
        }
    }

    pub fn recording(&self) -> bool {
        self.recording
    }

    pub fn user_moved(&self) -> bool {
        self.user_moved
    }

    fn completes(&mut self) -> bool {
        if !self.recording || self.marked_read || self.already_read {
            return false;
        }
        self.marked_read = true;
        true
    }

    /// The reader scrolled: `top` is what the top edge shows now, `checkpoint` its checkpoint.
    pub fn scrolled(&mut self, now_ms: u64, view: &ReadingView, checkpoint: ReadingCheckpoint) -> Vec<ProgressEvent> {
        let mut events = Vec::new();
        self.user_moved = true;
        self.one_screen_at = None;
        self.last_top = Some(checkpoint.top);
        if !self.recording {
            // Incognito: nothing is saved while scrolling; `flush` keeps the place private.
            self.pending = Some(checkpoint);
            return events;
        }
        if scroll_marks_read(view, self.rule) && self.completes() {
            events.push(ProgressEvent::ChapterRead { after_scroll: true });
        }
        self.pending = Some(checkpoint);
        self.save_at = Some(now_ms + SAVE_DEBOUNCE_MS);
        if self.idle_at.is_some() {
            // `touch()`: what waits waits for the reader to stand still again.
            self.idle_at = Some(now_ms + READING_IDLE_MS);
        }
        events
    }

    /// The layout settled after opening: applies the opening-read rule and arms the one-screen dwell.
    pub fn layout_settled(&mut self, now_ms: u64, view: &ReadingView) -> Vec<ProgressEvent> {
        let mut events = Vec::new();
        if !self.recording {
            return events;
        }
        if opening_marks_read(view, self.rule) && !content_fits_viewport(view.scroll_height, view.client_height) && self.completes() {
            events.push(ProgressEvent::ChapterRead { after_scroll: false });
        }
        if content_fits_viewport(view.scroll_height, view.client_height) && !self.user_moved && !self.marked_read {
            self.one_screen_at.get_or_insert(now_ms + ONE_SCREEN_READ_MS);
        } else {
            self.one_screen_at = None;
        }
        events
    }

    pub fn next_wake(&self, now: u64) -> Option<u64> {
        [self.save_at, self.idle_at, self.one_screen_at].into_iter().flatten().min().map(|at| at.saturating_sub(now))
    }

    /// Advances the machine to `now_ms`.
    pub fn tick(&mut self, now_ms: u64) -> Vec<ProgressEvent> {
        let mut events = Vec::new();
        if let Some(at) = self.save_at
            && now_ms >= at
        {
            self.save_at = None;
            if let Some(cp) = self.pending.take() {
                self.last_saved = Some(cp.top);
                self.saved_since_idle = true;
                events.push(ProgressEvent::Save {
                    user_initiated: true,
                    checkpoint: cp,
                    recording: true,
                    final_save: false,
                });
                self.idle_at = Some(now_ms + READING_IDLE_MS);
            }
        }
        if let Some(at) = self.idle_at
            && now_ms >= at
        {
            self.idle_at = None;
            if self.saved_since_idle && self.recording {
                self.saved_since_idle = false;
                events.push(ProgressEvent::ReadingPaused);
            }
        }
        if let Some(at) = self.one_screen_at
            && now_ms >= at
        {
            self.one_screen_at = None;
            if !self.user_moved && self.completes() {
                events.push(ProgressEvent::ChapterRead {
                    after_scroll: false,
                });
            }
        }
        events
    }

    /// The chapter closes or changes: what waits is sent now. In Incognito the place is saved
    /// privately (`recording: false`) and nothing is reported to sync.
    pub fn flush(&mut self) -> Vec<ProgressEvent> {
        let mut events = Vec::new();
        self.save_at = None;
        if let Some(cp) = self.pending.take() {
            self.last_saved = Some(cp.top);
            events.push(ProgressEvent::Save {
                user_initiated: true,
                checkpoint: cp,
                recording: self.recording,
                final_save: true,
            });
            if self.recording {
                self.saved_since_idle = true;
            }
        }
        self.one_screen_at = None;
        self.idle_at = None;
        if self.recording && self.saved_since_idle {
            self.saved_since_idle = false;
            events.push(ProgressEvent::ReadingPaused);
        }
        events
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::parser::{ChapterDocument, ReaderPage};

    fn pages() -> Vec<ReaderPage> {
        vec![
            ReaderPage::Text { ordinal: 0, text: "Hello brave new world".into(), html: None }, // 18 letters
            ReaderPage::Image { ordinal: 1, url: "a.png".into() },
            ReaderPage::Separator { ordinal: 2 },
            ReaderPage::Text { ordinal: 3, text: "Second  page \u{a0} here".into(), html: None }, // 14 letters
        ]
    }

    #[test]
    fn letter_counting_matches_the_ts_rules() {
        assert_eq!(letters_in("a b\u{a0}c\u{1c}d\u{200b}e\u{feff}"), 7);
        assert_eq!(letters_in("😀 x"), 3, "astral characters are two UTF-16 units");
        assert_eq!(letters_before("a b c", 3), 2);
        assert_eq!(byte_offset_of_letter("ab cd", 2), 3);
        assert_eq!(byte_offset_of_letter("ab cd", 99), 4, "past the end: the last letter");
        assert_eq!(byte_offset_of_letter("   ", 5), 0);
        // Letter 1 of "😀x" is the low surrogate of the emoji: the pair start.
        assert_eq!(byte_offset_of_letter("😀x", 1), 0);
        assert_eq!(byte_offset_of_letter("😀x", 2), 4);
    }

    #[test]
    fn place_and_top_round_trip() {
        let places = TextPlaces::from_pages(&pages());
        assert_eq!(places.total(), 18 + 500 + 14);
        assert_eq!(places.before_ordinal(3), 518);
        assert_eq!(places.place_at(TopOfPage::Start), 0.0);
        assert_eq!(places.place_at(TopOfPage::End), 1.0);
        let top = TopOfPage::Text { ordinal: 3, letter: 5 };
        let place = places.place_at(top);
        assert!((place - 523.0 / 532.0).abs() < 1e-12);
        assert_eq!(places.top_for(place), Some(top));
        // Into the image: half way down.
        let img = TopOfPage::Image { ordinal: 1, scrolled_past: 0.5 };
        assert_eq!(places.top_for(places.place_at(img)), Some(img));
        assert_eq!(places.top_for(f64::NAN), None);
        assert_eq!(places.top_for(1.0), Some(TopOfPage::End));
        assert_eq!(places.top_for(0.0), Some(TopOfPage::Start));
        // Clamp: a letter past the page's end never passes `total - 1`.
        assert!(places.place_at(TopOfPage::Text { ordinal: 3, letter: 9999 }) < 1.0);
        assert_eq!(places.place_at(TopOfPage::Text { ordinal: 99, letter: 3 }), 0.0, "unknown ordinal");
    }

    #[test]
    fn serde_matches_the_engine_json() {
        let json = serde_json::to_string(&TopOfPage::Text { ordinal: 4, letter: 9 }).unwrap();
        assert_eq!(json, r#"{"kind":"text","ordinal":4,"letter":9}"#);
        let json = serde_json::to_string(&TopOfPage::Image { ordinal: 1, scrolled_past: 0.25 }).unwrap();
        assert_eq!(json, r#"{"kind":"image","ordinal":1,"scrolledPast":0.25}"#);
        assert_eq!(serde_json::from_str::<TopOfPage>(r#"{"kind":"end"}"#).unwrap(), TopOfPage::End);
    }

    #[test]
    fn percent_and_stored_places() {
        assert_eq!(shown_percent(0.0), 0);
        assert_eq!(shown_percent(0.999_99), 99);
        assert_eq!(shown_percent(1.0), 100);
        assert_eq!(shown_percent_for(false, 1.0), 0);
        assert_eq!(shown_percent_for(true, 1.0), 100);
        assert_eq!(stored_place(false, 1.0), TEXT_PLACE_UNFINISHED_END);
        assert_eq!(stored_place(true, 1.0), 1.0);
        assert_eq!(effective_place(false, 1.0), 0.0);
    }

    #[test]
    fn scroll_geometry_helpers() {
        assert_eq!(progress_fraction_for_scroll(0.0, 2000.0, 800.0), 0.0);
        assert_eq!(progress_fraction_for_scroll(600.0, 2000.0, 800.0), 0.5);
        assert_eq!(progress_fraction_for_scroll(5.0, 700.0, 800.0), 1.0, "fits: always finished");
        assert_eq!(scroll_top_for_fraction(0.5, 2000.0, 800.0), 600.0);
        assert_eq!(scroll_top_for_fraction(f64::NAN, 2000.0, 800.0), 0.0);
        assert!(content_fits_viewport(801.0, 800.0));
        assert!(!content_fits_viewport(802.0, 800.0));
        let view = ReadingView {
            scroll_top: 1190.0,
            scroll_height: 2000.0,
            client_height: 800.0,
            paragraphs: (0..20).map(|i| (i as f32 * 100.0, i as f32 * 100.0 + 90.0)).collect(),
        };
        assert!(!scroll_marks_read(&view, MarkAsReadRule::AtEnd));
        assert!(scroll_marks_read(&ReadingView { scroll_top: 1200.0, ..view.clone() }, MarkAsReadRule::AtEnd));
        assert!(scroll_marks_read(&ReadingView { scroll_top: 1200.0, ..view.clone() }, MarkAsReadRule::Percent { threshold: 95 }));
        assert!(!scroll_marks_read(&view, MarkAsReadRule::Percent { threshold: 100 }));
        assert!(scroll_marks_read(&view, MarkAsReadRule::ParagraphsFromEnd { paragraphs: 2 }));
        assert!(!opening_marks_read(&view, MarkAsReadRule::AtEnd));
    }

    #[test]
    fn utterance_lookup() {
        let places = TextPlaces::from_pages(&pages());
        let utt = [(0, 0), (0, 9), (3, 0), (3, 7)];
        let p = places.place_at(TopOfPage::Text { ordinal: 0, letter: 10 });
        assert_eq!(utterance_index_for_place(&places, &utt, p), 1);
        let p = places.place_at(TopOfPage::Text { ordinal: 3, letter: 8 });
        assert_eq!(utterance_index_for_place(&places, &utt, p), 3);
        // An image: the utterance after it.
        let p = places.place_at(TopOfPage::Image { ordinal: 1, scrolled_past: 0.2 });
        assert_eq!(utterance_index_for_place(&places, &utt, p), 2);
        assert_eq!(utterance_index_for_place(&places, &utt, 0.0), 0);
    }

    fn doc() -> ChapterDocument {
        ChapterDocument::from_pages(&pages())
    }

    #[test]
    fn checkpoint_round_trip_and_fallback_chain() {
        let doc = ChapterDocument::from_pages(&[
            ReaderPage::Text { ordinal: 0, text: "The quick brown fox jumps over the lazy dog".into(), html: None },
            ReaderPage::Text { ordinal: 1, text: "Pack my box with five dozen liquor jugs".into(), html: None },
            ReaderPage::Text { ordinal: 2, text: "Sphinx of black quartz, judge my vow".into(), html: None },
        ]);
        let places = TextPlaces::from_document(&doc);
        let texts = ChapterText::from_document(&doc);
        let top = TopOfPage::Text { ordinal: 1, letter: 9 };
        let cp = ReadingCheckpoint::capture(&places, &texts, top);
        assert_eq!((cp.paragraph_index, cp.char_offset), (1, 9));
        assert!(cp.snippet.starts_with("withfivedozen"), "{}", cp.snippet);
        assert_eq!(cp.resolve(&places, &texts), Resolved { top, anchor: Anchor::Exact });

        // The chapter was edited: a paragraph was inserted before, so ordinals shifted by one.
        let edited = ChapterDocument::from_pages(&[
            ReaderPage::Text { ordinal: 0, text: "Preface that is new".into(), html: None },
            ReaderPage::Text { ordinal: 1, text: "The quick brown fox jumps over the lazy dog".into(), html: None },
            ReaderPage::Text { ordinal: 2, text: "Pack my box with five dozen liquor jugs".into(), html: None },
            ReaderPage::Text { ordinal: 3, text: "Sphinx of black quartz, judge my vow".into(), html: None },
        ]);
        let (p2, t2) = (TextPlaces::from_document(&edited), ChapterText::from_document(&edited));
        let r = cp.resolve(&p2, &t2);
        assert_eq!(r.anchor, Anchor::Snippet);
        assert_eq!(r.top, TopOfPage::Text { ordinal: 2, letter: 9 });

        // Same ordinal, different text and no snippet match: the paragraph, clamped.
        let rewritten = ChapterDocument::from_pages(&[
            ReaderPage::Text { ordinal: 0, text: "aaaa".into(), html: None },
            ReaderPage::Text { ordinal: 1, text: "bb".into(), html: None },
        ]);
        let (p3, t3) = (TextPlaces::from_document(&rewritten), ChapterText::from_document(&rewritten));
        let r = cp.resolve(&p3, &t3);
        assert_eq!(r.anchor, Anchor::Paragraph);
        assert_eq!(r.top, TopOfPage::Text { ordinal: 1, letter: 1 });

        // The paragraph is gone and the text with it: the fraction decides.
        let short = ChapterDocument::from_pages(&[ReaderPage::Text { ordinal: 0, text: "x".repeat(300), html: None }]);
        let (p4, t4) = (TextPlaces::from_document(&short), ChapterText::from_document(&short));
        let r = cp.resolve(&p4, &t4);
        assert_eq!(r.anchor, Anchor::Fraction);
        assert!(matches!(r.top, TopOfPage::Text { ordinal: 0, letter } if letter > 0));
    }

    #[test]
    fn checkpoint_for_start_end_and_image() {
        let doc = doc();
        let (places, texts) = (TextPlaces::from_document(&doc), ChapterText::from_document(&doc));
        let start = ReadingCheckpoint::capture(&places, &texts, TopOfPage::Start);
        assert_eq!((start.paragraph_index, start.fraction), (0, 0.0));
        let end = ReadingCheckpoint::capture(&places, &texts, TopOfPage::End);
        assert_eq!((end.paragraph_index, end.fraction), (3, 1.0));
        assert_eq!(end.resolve(&places, &texts).top, TopOfPage::End);
        let img = ReadingCheckpoint::capture(&places, &texts, TopOfPage::Image { ordinal: 1, scrolled_past: 0.4 });
        assert_eq!(img.resolve(&places, &texts).top, TopOfPage::Image { ordinal: 1, scrolled_past: 0.4 });
    }

    fn cp(letter: u32) -> ReadingCheckpoint {
        ReadingCheckpoint { paragraph_index: 0, char_offset: letter, fraction: 0.1, snippet: String::new(), top: TopOfPage::Text { ordinal: 0, letter } }
    }

    fn view(top: f32) -> ReadingView {
        ReadingView { scroll_top: top, scroll_height: 4000.0, client_height: 800.0, paragraphs: vec![] }
    }

    #[test]
    fn tracker_debounces_saves_then_reports_idle() {
        let mut t = ProgressTracker::new(MarkAsReadRule::Percent { threshold: 95 }, true, false);
        assert!(t.scrolled(0, &view(100.0), cp(1)).is_empty());
        assert!(t.scrolled(100, &view(200.0), cp(2)).is_empty());
        assert!(t.tick(200).is_empty(), "debounce restarts on each scroll");
        let ev = t.tick(260);
        assert_eq!(ev.len(), 1);
        assert!(
            matches!(&ev[0], ProgressEvent::Save { user_initiated: true, checkpoint, recording: true, final_save: false } if checkpoint.char_offset == 2)
        );
        assert!(t.tick(6000).is_empty());
        assert_eq!(t.tick(6260), vec![ProgressEvent::ReadingPaused]);
        assert!(t.tick(20_000).is_empty());
    }

    #[test]
    fn tracker_completion_fires_once_and_respects_incognito() {
        let mut t = ProgressTracker::new(MarkAsReadRule::Percent { threshold: 95 }, true, false);
        let ev = t.scrolled(0, &view(3200.0), cp(9));
        assert_eq!(ev, vec![ProgressEvent::ChapterRead { after_scroll: true }]);
        assert!(t.scrolled(10, &view(3200.0), cp(10)).is_empty(), "only once");

        let mut p = ProgressTracker::new(MarkAsReadRule::Percent { threshold: 95 }, false, false);
        assert!(p.scrolled(0, &view(3200.0), cp(9)).is_empty(), "Incognito never completes");
        assert!(p.tick(1000).is_empty(), "…and never autosaves while scrolling");
        let ev = p.flush();
        assert_eq!(ev.len(), 1);
        assert!(matches!(&ev[0], ProgressEvent::Save { recording: false, final_save: true, .. }));

        let mut r = ProgressTracker::new(MarkAsReadRule::AtEnd, true, true);
        assert!(r.scrolled(0, &view(3200.0), cp(9)).is_empty(), "an already read chapter stays as it was");
    }

    #[test]
    fn tracker_flush_sends_what_waits_and_one_screen_dwell() {
        let mut t = ProgressTracker::new(MarkAsReadRule::AtEnd, true, false);
        t.scrolled(0, &view(100.0), cp(3));
        let ev = t.flush();
        assert!(matches!(&ev[0], ProgressEvent::Save { final_save: true, recording: true, .. }));
        assert_eq!(ev[1], ProgressEvent::ReadingPaused);
        assert!(t.flush().is_empty());

        let mut one = ProgressTracker::new(MarkAsReadRule::AtEnd, true, false);
        let fits = ReadingView { scroll_top: 0.0, scroll_height: 500.0, client_height: 800.0, paragraphs: vec![] };
        assert!(one.layout_settled(0, &fits).is_empty());
        assert!(one.tick(2999).is_empty());
        assert_eq!(
            one.tick(3000),
            vec![ProgressEvent::ChapterRead {
                after_scroll: false
            }]
        );

        let mut moved = ProgressTracker::new(MarkAsReadRule::AtEnd, true, false);
        moved.layout_settled(0, &fits);
        moved.scrolled(100, &fits, cp(0));
        assert!(
            moved
                .tick(4000)
                .iter()
                .all(|e| !matches!(e, ProgressEvent::ChapterRead { .. }))
        );
    }
}
