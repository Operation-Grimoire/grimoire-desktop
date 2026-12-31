//! Reader state: the open chapter, its layout, scroll/page position, find, read-aloud highlight
//! and the outbox of events the host application acts on.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::ops::Range;
use std::rc::Rc;

use rune::{Pixels, ScrollPos, Tx};

use crate::flow::{Flow, FlowStyle, ImageSizes, ItemKind};
use crate::parser::ChapterDocument;
use crate::progress::{
    ChapterText, MarkAsReadRule, ProgressEvent, ProgressTracker, ReadingCheckpoint, ReadingView, READER_TOP_EDGE_PX, TopOfPage,
    shown_percent,
};
use crate::theme::{Palette, ReaderColorTheme, ReaderSettings, ReadingMode, ThemeColors, resolve_theme};

/// Key of the scroll viewport.
pub const SCROLL_KEY: &str = "reader-scroll";

/// What the host application should do.
#[derive(Clone, Debug, PartialEq)]
pub enum ReaderEvent {
    Back,
    /// The chapter picker button was pressed.
    OpenChapterPicker,
    /// The table of contents / bookmarks button was pressed.
    OpenToc,
    ToggleReadAloud,
    ToggleRead,
    StopReadAloud,
    ChooseFont,
    PaletteChanged(Palette),
    RequestImage(String),
    PreviousChapter,
    NextChapter,
    /// An illustration was pressed: show it in a lightbox.
    OpenLightbox { src: String, alt: String },
    /// An `http(s)` link was pressed.
    OpenUrl(String),
    /// A footnote reference was pressed; the reader already scrolled to the note.
    FootnoteOpened(String),
    /// Reading progress to persist or report (see [`ProgressEvent`]).
    Progress(ProgressEvent),
    /// Typography or mode changed: persist the settings.
    SettingsChanged(ReaderSettings),
}

/// Chapter navigation context for the chrome.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ChapterInfo {
    pub title: String,
    /// 1-based position in the book.
    pub number: usize,
    pub total: usize,
    pub has_previous: bool,
    pub has_next: bool,
    /// The chapter is already marked read.
    pub read: bool,
    /// Incognito: nothing is recorded.
    pub incognito: bool,
    pub book_title: String,
}

/// The spoken stretch reported by the speech engine: a paragraph (page ordinal) and optionally the
/// word or sentence being spoken as `char` offsets (Unicode scalar values, end exclusive) into
/// the page's plain text.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SpokenRange {
    pub ordinal: u32,
    pub chars: Option<(usize, usize)>,
}

/// One find-in-chapter hit.
#[derive(Clone, Debug, PartialEq)]
pub struct FindMatch {
    pub block: usize,
    pub item: usize,
    pub bytes: Range<usize>,
}

/// Find-in-chapter state.
#[derive(Clone, Debug, Default)]
pub struct FindState {
    pub open: bool,
    pub query: String,
    pub matches: Vec<FindMatch>,
    pub active: usize,
    /// Query/flow revision the matches were computed for.
    computed_for: Option<(String, u64)>,
}

/// A loaded illustration.
#[derive(Clone)]
pub struct LoadedImage {
    pub pixels: Pixels,
    pub width: u32,
    pub height: u32,
}

#[derive(Clone, Debug, PartialEq)]
struct FlowKey {
    style: FlowStyle,
    images_rev: u64,
    doc_rev: u64,
    mode: ReadingMode,
}

struct CachedFlow {
    key: FlowKey,
    flow: Rc<Flow>,
    /// Pages for [`ReadingMode::Paginated`]: `(top, bottom)` content ranges.
    pages: Rc<Vec<(f32, f32)>>,
}

/// The reader.
pub struct ReaderModel {
    pub strings: crate::ReaderStrings,
    pub settings: ReaderSettings,
    pub palette: Palette,
    pub app_dark: bool,
    pub follow_system: bool,
    pub amoled: bool,
    pub reader_theme: Option<ReaderColorTheme>,
    pub info: ChapterInfo,
    pub mark_rule: MarkAsReadRule,
    pub chrome_visible: bool,
    pub read_only: bool,
    pub settings_open: bool,
    pub find: RefCell<FindState>,
    pub find_input: rune::TextEdit,
    pub speech: Option<SpokenRange>,
    /// Current page in paginated mode (0-based).
    pub page: Cell<usize>,

    doc: ChapterDocument,
    texts: ChapterText,
    doc_rev: u64,
    images: HashMap<String, LoadedImage>,
    pub(crate) failed_images: std::collections::HashSet<String>,
    image_sizes: ImageSizes,
    images_rev: u64,
    revealed: std::collections::HashSet<String>,
    flow: RefCell<Option<CachedFlow>>,
    viewport: Cell<[f32; 2]>,
    scroll_y: Cell<f32>,
    has_moved: Cell<bool>,
    top: Cell<TopOfPage>,
    pending_scroll: Cell<Option<f32>>,
    tracker: RefCell<ProgressTracker>,
    now_ms: Cell<u64>,
    settle_pages: Cell<bool>,
    events: RefCell<Vec<ReaderEvent>>,
    speech_scrolled: Cell<bool>,
    fonts: Vec<Vec<u8>>,
}

impl Default for ReaderModel {
    fn default() -> Self {
        Self::new(ReaderSettings::default())
    }
}

impl ReaderModel {
    pub fn new(settings: ReaderSettings) -> Self {
        Self {
            strings: Default::default(),
            settings: settings.sanitized(),
            palette: Palette::Default,
            app_dark: false,
            follow_system: false,
            amoled: false,
            reader_theme: None,
            info: ChapterInfo::default(),
            mark_rule: MarkAsReadRule::default(),
            chrome_visible: true,
            read_only: false,
            settings_open: false,
            find: RefCell::new(FindState::default()),
            find_input: rune::TextEdit::default(),
            speech: None,
            page: Cell::new(0),
            doc: ChapterDocument::default(),
            texts: ChapterText::default(),
            doc_rev: 0,
            images: HashMap::new(),
            failed_images: Default::default(),
            image_sizes: ImageSizes::new(),
            images_rev: 0,
            revealed: Default::default(),
            flow: RefCell::new(None),
            viewport: Cell::new([1280.0, 800.0]),
            scroll_y: Cell::new(0.0),
            has_moved: Cell::new(false),
            top: Cell::new(TopOfPage::Start),
            pending_scroll: Cell::new(None),
            tracker: RefCell::new(ProgressTracker::new(MarkAsReadRule::default(), true, false)),
            now_ms: Cell::new(0),
            settle_pages: Cell::new(false),
            events: RefCell::new(Vec::new()),
            speech_scrolled: Cell::new(false),
            fonts: Vec::new(),
        }
    }

    // ----- theme ---------------------------------------------------------------------------

    pub fn theme(&self) -> ThemeColors {
        resolve_theme(self.reader_theme, self.palette, self.app_dark, self.amoled)
    }

    pub fn set_app_theme(&mut self, palette: Palette, dark: bool, amoled: bool) {
        self.palette = palette;
        self.app_dark = dark;
        self.amoled = amoled;
    }

    // ----- chapter -------------------------------------------------------------------------

    /// Opens a chapter, resuming at `checkpoint` when given.
    pub fn open_chapter(&mut self, doc: ChapterDocument, info: ChapterInfo, checkpoint: Option<&ReadingCheckpoint>) {
        self.flush_progress();
        self.images.clear();
        self.failed_images.clear();
        self.image_sizes.clear();
        self.revealed.clear();
        self.pending_scroll.set(None);
        self.texts = ChapterText::from_document(&doc);
        self.doc = doc;
        self.doc_rev += 1;
        self.tracker = RefCell::new(ProgressTracker::new(self.mark_rule, !info.incognito, info.read));
        self.info = info;
        *self.flow.borrow_mut() = None;
        self.scroll_y.set(0.0);
        self.has_moved.set(false);
        self.top.set(TopOfPage::Start);
        self.page.set(0);
        self.settle_pages.set(self.settings.mode == ReadingMode::Paginated);
        self.find.borrow_mut().matches.clear();
        self.speech = None;
        if let Some(cp) = checkpoint {
            // Resolve against the real chapter text: the checkpoint may come from another device.
            let (flow, pages) = self.ensure_flow();
            let resolved = cp.resolve(flow.places(), &self.texts);
            self.top.set(resolved.top);
            self.apply_restore(&flow, &pages);
        }
    }

    /// Old hosts stored a vertical layout offset from the paragraph box.
    pub fn restore_legacy(&self, ordinal: u32, pixels: i64) {
        let (flow, pages) = self.ensure_flow();
        let Some(block) = flow.blocks[flow.page_blocks(ordinal)].first() else {
            return;
        };
        let h = self.viewport.get()[1];
        let y = (block.top + pixels as f32 - READER_TOP_EDGE_PX).clamp(0., flow.max_scroll(h));
        self.top
            .set(flow.top_at(y + READER_TOP_EDGE_PX, y, h, false));
        self.apply_restore(&flow, &pages);
    }

    /// Scrolls (or pages) so that the remembered top of page is at the reading edge again.
    fn apply_restore(&self, flow: &Flow, pages: &[(f32, f32)]) {
        let top = self.top.get();
        let client_h = self.viewport.get()[1];
        if self.settings.mode == ReadingMode::Paginated {
            let y = flow.scroll_for_top(top, 0.0, self.page_area_h()).unwrap_or(0.0);
            let idx = pages.iter().rposition(|(t, _)| *t <= y + 0.5).unwrap_or(0);
            self.page.set(idx.min(pages.len().saturating_sub(1)));
        } else if let Some(y) = flow.scroll_for_top(top, READER_TOP_EDGE_PX, client_h) {
            self.pending_scroll.set(Some(y));
            self.scroll_y.set(y);
        }
    }

    pub fn document(&self) -> &ChapterDocument {
        &self.doc
    }

    pub fn chapter_text(&self) -> &ChapterText {
        &self.texts
    }

    /// Registers font bytes so a [`crate::ReaderFont::Custom`] family resolves; the host forwards
    /// the bytes to `Tx::add_font` through [`ReaderModel::poll`].
    pub fn add_font_bytes(&mut self, bytes: Vec<u8>) {
        self.fonts.push(bytes);
    }

    /// Show a localized retry action until the host can fetch this image again.
    pub fn image_failed(&mut self, src: String) {
        self.failed_images.insert(src);
    }

    /// Supplies a decoded illustration (RGBA8) and re-flows once.
    pub fn set_image(&mut self, src: &str, width: u32, height: u32, rgba: Vec<u8>) {
        if width == 0 || height == 0 || rgba.len() != (width as usize * height as usize * 4) {
            return;
        }
        self.failed_images.remove(src);
        let pixels = Pixels::from_rgba(width, height, rgba);
        self.image_sizes.insert(src.to_owned(), (width, height));
        self.images.insert(src.to_owned(), LoadedImage { pixels, width, height });
        self.images_rev += 1;
    }

    pub fn image(&self, src: &str) -> Option<&LoadedImage> {
        self.images.get(src)
    }

    pub fn reveal_image(&mut self, src: &str) {
        self.revealed.insert(src.to_owned());
        self.images_rev += 1;
    }

    pub fn is_revealed(&self, src: &str) -> bool {
        self.revealed.contains(src)
    }

    // ----- layout --------------------------------------------------------------------------

    /// Records the window size the view saw; the layout follows it.
    pub fn set_viewport(&self, w: f32, h: f32) {
        self.viewport.set([w.max(1.0), h.max(1.0)]);
    }

    pub fn viewport(&self) -> [f32; 2] {
        self.viewport.get()
    }

    /// RTL for this chapter: the setting, else detected from the text.
    pub fn is_rtl(&self) -> bool {
        self.settings.rtl.unwrap_or_else(|| self.doc.is_rtl())
    }

    pub fn scroll_step(&self, down: bool, tx: &mut Tx) {
        let step = self.viewport.get()[1] * if down { 0.33 } else { -0.33 };
        tx.scroll_to_y(SCROLL_KEY, (self.scroll_y.get() + step).max(0.0));
    }

    pub fn page_area_h(&self) -> f32 {
        let [_, vh] = self.viewport.get();
        (vh - Self::TOP_BAR_H - Self::BOTTOM_BAR_H - 2.0 * Self::PAGE_PAD
            - if self.speech.is_some() { 60.0 } else { 0.0 }).max(80.0)
    }

    pub const TOP_BAR_H: f32 = READER_TOP_EDGE_PX;
    pub const BOTTOM_BAR_H: f32 = 44.0;
    pub const PAGE_PAD: f32 = 20.0;

    /// Width of the text column.
    pub fn column_width(&self) -> f32 {
        let [vw, _] = self.viewport.get();
        self.settings.max_width.min(vw - 2.0 * self.settings.margin_x).max(200.0)
    }

    fn flow_key(&self) -> FlowKey {
        let [_, vh] = self.viewport.get();
        let paged = self.settings.mode == ReadingMode::Paginated;
        let top_pad = if paged { 0.0 } else { 88.0 };
        let title = (!self.info.title.is_empty()).then(|| self.info.title.clone());
        let mut style = FlowStyle::from_settings(&self.settings, self.column_width(), vh, self.is_rtl(), top_pad, title);
        // In paged mode the title belongs to the first page; the images cap follows the page.
        if paged {
            style.viewport_h = self.page_area_h() / 0.7;
        }
        FlowKey { style, images_rev: self.images_rev, doc_rev: self.doc_rev, mode: self.settings.mode }
    }

    /// The chapter laid out for the current viewport and settings (cached).
    pub fn flow(&self) -> Rc<Flow> {
        self.ensure_flow().0
    }

    /// The pages of paginated mode.
    pub fn pages(&self) -> Rc<Vec<(f32, f32)>> {
        self.ensure_flow().1
    }

    fn ensure_flow(&self) -> (Rc<Flow>, Rc<Vec<(f32, f32)>>) {
        let key = self.flow_key();
        {
            let slot = self.flow.borrow();
            if let Some(c) = slot.as_ref()
                && c.key == key
            {
                return (c.flow.clone(), c.pages.clone());
            }
        }
        self.settle_pages.set(key.mode == ReadingMode::Paginated);
        let had_previous = self.flow.borrow().is_some();
        let flow = Rc::new(Flow::new(&self.doc, key.style.clone(), &self.image_sizes_for_flow()));
        let pages = Rc::new(if key.mode == ReadingMode::Paginated { flow.paginate(self.page_area_h()) } else { Vec::new() });
        *self.flow.borrow_mut() = Some(CachedFlow { key: key.clone(), flow: flow.clone(), pages: pages.clone() });
        // Keep the reader's place across reflow (resize, font change, illustration loaded).
        if had_previous {
            self.apply_restore(&flow, &pages);
        }
        (flow, pages)
    }

    fn image_sizes_for_flow(&self) -> ImageSizes {
        let mut sizes = self.image_sizes.clone();
        if self.settings.hide_inline_images {
            // Hidden illustrations that were revealed lay out at their real size again.
            sizes.retain(|k, _| self.revealed.contains(k));
        }
        sizes
    }

    // ----- scrolling and progress ----------------------------------------------------------

    /// Time in ms (any monotonic origin) used by the progress machine; the host advances it
    /// through [`ReaderModel::poll`].
    pub fn now_ms(&self) -> u64 {
        self.now_ms.get()
    }

    /// The scroll viewport reported a new position.
    pub fn on_scroll(&mut self, pos: ScrollPos) {
        let y = pos.offset[1];
        let client_h = pos.viewport[1];
        let flow = self.flow();
        if let Some(target) = self.pending_scroll.get() {
            // A restore is in flight: ignore positions until we arrive.
            if (y - target).abs() > 1.5 && (pos.max[1] - target).abs() > 1.5 {
                return;
            }
            self.pending_scroll.set(None);
            self.scroll_y.set(y);
            self.top.set(flow.top_at(y + READER_TOP_EDGE_PX, y, client_h, self.has_moved.get()));
            let events = self.tracker.borrow_mut().layout_settled(self.now_ms.get(), &self.reading_view(&flow, y, client_h));
            self.queue_progress(events);
            return;
        }
        if (y - self.scroll_y.get()).abs() < 0.25 && self.has_moved.get() {
            return;
        }
        let moved = (y - self.scroll_y.get()).abs() >= 0.25;
        if !moved && !self.has_moved.get() {
            let events=self.tracker.borrow_mut().layout_settled(self.now_ms.get(),&self.reading_view(&flow,y,client_h));
            self.queue_progress(events);
            return;
        }
        self.scroll_y.set(y);
        if moved {
            self.has_moved.set(true);
        }
        let top = flow.top_at(y + READER_TOP_EDGE_PX, y, client_h, self.has_moved.get());
        self.top.set(top);
        let view = self.reading_view(&flow, y, client_h);
        let cp = ReadingCheckpoint::capture(flow.places(), &self.texts, top);
        let events = self.tracker.borrow_mut().scrolled(self.now_ms.get(), &view, cp);
        self.queue_progress(events);
    }

    fn reading_view(&self, flow: &Flow, y: f32, client_h: f32) -> ReadingView {
        ReadingView {
            scroll_top: y,
            scroll_height: flow.total_h,
            client_height: client_h,
            paragraphs: flow.blocks.iter().map(|b| (b.top, b.bottom())).collect(),
        }
    }

    fn queue_progress(&self, events: Vec<ProgressEvent>) {
        let mut out = self.events.borrow_mut();
        out.extend(events.into_iter().map(ReaderEvent::Progress));
    }



    /// The checkpoint of what the top edge shows now.
    pub fn checkpoint(&self) -> ReadingCheckpoint {
        let flow = self.flow();
        ReadingCheckpoint::capture(flow.places(), &self.texts, self.top.get())
    }

    /// Completion is a persistence marker. Speech needs the first line still visible.
    pub fn speech_checkpoint(&self) -> ReadingCheckpoint {
        if self.top.get() != TopOfPage::End {
            return self.checkpoint();
        }
        let (flow, pages) = self.ensure_flow();
        let top = if let Some(&(y, _)) = pages.get(self.page.get()) {
            flow.top_at(y + 0.5, y, self.page_area_h(), false)
        } else {
            let y = self.scroll_y.get();
            flow.top_at(y + READER_TOP_EDGE_PX, y, self.viewport.get()[1], false)
        };
        ReadingCheckpoint::capture(flow.places(), &self.texts, top)
    }

    pub fn top_of_page(&self) -> TopOfPage {
        self.top.get()
    }

    /// The reading place in `[0, 1]`.
    pub fn place(&self) -> f64 {
        self.flow().places().place_at(self.top.get())
    }

    /// Whole percent shown in the progress bar.
    pub fn percent(&self) -> u8 {
        shown_percent(self.place())
    }

    pub fn set_recording(&mut self, recording: bool) {
        self.info.incognito = !recording;
        self.tracker.borrow_mut().set_recording(recording);
    }

    /// Sends what waits (chapter closes or changes).
    pub fn flush_progress(&mut self) {
        let events = self.tracker.borrow_mut().flush();
        self.queue_progress(events);
    }

    /// Drains the events for the host.
    pub fn take_events(&self) -> Vec<ReaderEvent> {
        std::mem::take(&mut self.events.borrow_mut())
    }

    pub fn push_event(&self, e: ReaderEvent) {
        self.events.borrow_mut().push(e);
    }

    /// Call from the app's `poll` every frame: advances progress timers, applies a pending scroll
    /// and registers custom fonts. `seconds` is the frame clock.
    pub fn poll(&mut self, seconds: f64, tx: &mut Tx) {
        let now = (seconds * 1000.0).max(0.0) as u64;
        self.now_ms.set(now);
        crate::fonts::register(tx);
        for bytes in std::mem::take(&mut self.fonts) {
            tx.add_font(bytes);
        }
        if let Some(y) = self.pending_scroll.get() {
            tx.instant();
            tx.scroll_to_y(SCROLL_KEY, y);
        }
        self.settle_paginated(now);
        let events = self.tracker.borrow_mut().tick(now);
        if let Some(delay) = self.tracker.borrow().next_wake(now) {
            tx.wake_after(std::time::Duration::from_millis(delay));
        }
        self.queue_progress(events);
        self.follow_speech(tx);
    }

    // ----- paginated mode ------------------------------------------------------------------

    // Paginated layouts have no scroll callback. Settle the visible page
    // once per reflow, after any checkpoint has been applied.
    fn settle_paginated(&self, now: u64) {
        if self.settings.mode != ReadingMode::Paginated || !self.settle_pages.replace(false) {
            return;
        }
        let (flow, pages) = self.ensure_flow();
        self.settle_pages.set(false);
        if let Some(&(y, _)) = pages.get(self.page.get()) {
            let mut view = self.reading_view(&flow, y, self.page_area_h());
            // The scrolling footer is absent in pages mode. The paginator is
            // authoritative even when the footer would push us over the edge.
            if pages.len() == 1 {
                view.scroll_height = view.client_height;
            }
            let events = self.tracker.borrow_mut().layout_settled(now, &view);
            self.queue_progress(events);
        }
    }

    pub fn page_count(&self) -> usize {
        self.pages().len().max(1)
    }

    /// Goes to page `n` (clamped) and records the place.
    pub fn go_to_page(&mut self, n: usize) {
        self.has_moved.set(true);
        self.position_page(n);
        let flow = self.flow();
        let view = self.reading_view(&flow, self.scroll_y.get(), self.page_area_h());
        let cp = ReadingCheckpoint::capture(flow.places(), &self.texts, self.top.get());
        let events = self.tracker.borrow_mut().scrolled(self.now_ms.get(), &view, cp);
        self.queue_progress(events);
    }

    // Speech follows the same page anchor as a manual turn, but has its own
    // progress stream and must not trigger a second, manual read checkpoint.
    fn position_page(&self, n: usize) {
        let pages = self.pages();
        let flow = self.flow();
        let n = n.min(pages.len().saturating_sub(1));
        self.page.set(n);
        let top_y = pages.get(n).map_or(0.0, |p| p.0);
        let page_h = self.page_area_h();
        let top = if n + 1 == pages.len() && n > 0 {
            TopOfPage::End
        } else {
            flow.top_at(top_y + 0.5, top_y.max(1.0), page_h, false)
        };
        self.top.set(top);
        self.scroll_y.set(top_y);
    }

    pub fn next_page(&mut self) {
        let n = self.page.get() + 1;
        if n >= self.page_count() {
            if self.info.has_next {
                self.push_event(ReaderEvent::NextChapter);
            }
            return;
        }
        self.go_to_page(n);
    }

    pub fn previous_page(&mut self) {
        let n = self.page.get();
        if n == 0 {
            if self.info.has_previous {
                self.push_event(ReaderEvent::PreviousChapter);
            }
            return;
        }
        self.go_to_page(n - 1);
    }

    // ----- read aloud ----------------------------------------------------------------------

    /// Highlights the spoken paragraph (and word/sentence) and keeps it visible.
    pub fn set_speech(&mut self, spoken: Option<SpokenRange>) {
        self.speech = spoken;
        self.speech_scrolled.set(false);
    }

    fn follow_speech(&self, tx: &mut Tx) {
        let Some(sp) = self.speech else { return };
        if self.speech_scrolled.get() {
            return;
        }
        let flow = self.flow();
        let Some(y) = self.speech_target_y(&flow, sp) else { return };
        self.speech_scrolled.set(true);
        let [_, vh] = self.viewport.get();
        match self.settings.mode {
            ReadingMode::Continuous => {
                let view_top = self.scroll_y.get();
                let (lo, hi) = (view_top + READER_TOP_EDGE_PX + 20.0, view_top + vh - Self::BOTTOM_BAR_H - 100.0);
                if y < lo || y > hi {
                    let target = (y - vh * 0.38).clamp(0., flow.max_scroll(vh));
                    self.pending_scroll.set(Some(target));
                    tx.scroll_to_y(SCROLL_KEY, target);
                }
            }
            ReadingMode::Paginated => {
                let pages = self.pages();
                if let Some(idx) = pages.iter().rposition(|(t, _)| *t <= y + 0.5) && idx != self.page.get() {
                    self.position_page(idx);
                }
            }
        }
    }

    /// Content y of the spoken word (or paragraph start).
    pub fn speech_target_y(&self, flow: &Flow, sp: SpokenRange) -> Option<f32> {
        if let Some((cs, ce)) = sp.chars {
            let (a, b) = (flow.letter_of_plain_char(sp.ordinal, cs), flow.letter_of_plain_char(sp.ordinal, ce));
            if let Some((bi, ii, bytes)) = flow.letter_ranges(sp.ordinal, a, b.max(a + 1)).into_iter().next()
                && let ItemKind::Text { lines, .. } = &flow.blocks[bi].items[ii].kind
                && let Some(li) = lines.iter().position(|l| bytes.start >= l.bytes.start && bytes.start < l.bytes.end.max(l.bytes.start + 1))
            {
                return flow.line_ref(bi, ii, li).map(|l| l.top);
            }
        }
        let r = flow.page_blocks(sp.ordinal);
        flow.blocks.get(r.start).map(|b| b.top)
    }

    // ----- find ----------------------------------------------------------------------------

    pub fn open_find(&mut self) {
        self.settings_open = false;
        let mut f = self.find.borrow_mut();
        f.open = true;
    }

    pub fn close_find(&mut self) {
        self.find_input = rune::TextEdit::default();
        let mut f = self.find.borrow_mut();
        f.open = false;
        f.matches.clear();
        f.query.clear();
        f.computed_for = None;
    }

    pub fn set_find_query(&mut self, q: &str) {
        if self.find_input.text != q {
            self.find_input = rune::TextEdit::new(q);
        }
        let mut f = self.find.borrow_mut();
        f.open = true;
        f.query = q.to_owned();
        f.active = 0;
        f.computed_for = None;
    }

    /// The matches for the current query and layout (computed lazily).
    pub fn find_matches(&self) -> Vec<FindMatch> {
        let flow = self.flow();
        let mut f = self.find.borrow_mut();
        let stamp = (f.query.clone(), self.doc_rev * 1_000_003 + self.images_rev);
        if f.computed_for.as_ref() != Some(&stamp) {
            f.matches = find_in_flow(&flow, &f.query);
            if f.active >= f.matches.len() {
                f.active = 0;
            }
            f.computed_for = Some(stamp);
        }
        f.matches.clone()
    }

    /// Moves to the next (or previous) match; returns the content y to reveal.
    pub fn find_step(&mut self, forward: bool) -> Option<f32> {
        let matches = self.find_matches();
        if matches.is_empty() {
            return None;
        }
        {
            let mut f = self.find.borrow_mut();
            let n = matches.len();
            f.active = if forward { (f.active + 1) % n } else { (f.active + n - 1) % n };
        }
        self.active_match_y()
    }

    /// Content y of the active match's line.
    pub fn active_match_y(&self) -> Option<f32> {
        let matches = self.find_matches();
        let active = self.find.borrow().active;
        let m = matches.get(active)?;
        let flow = self.flow();
        let ItemKind::Text { lines, .. } = &flow.blocks[m.block].items[m.item].kind else { return None };
        let li = lines.iter().position(|l| m.bytes.start >= l.bytes.start && m.bytes.start < l.bytes.end.max(l.bytes.start + 1)).unwrap_or(0);
        flow.line_ref(m.block, m.item, li).map(|l| l.top)
    }

    /// Reveals the active match: scrolls (continuous) or turns to its page.
    pub fn reveal_active_match(&mut self, tx: &mut Tx) {
        let Some(y) = self.active_match_y() else { return };
        let [_, vh] = self.viewport.get();
        match self.settings.mode {
            ReadingMode::Continuous => tx.scroll_to_y(SCROLL_KEY, (y - vh * 0.33).max(0.0)),
            ReadingMode::Paginated => {
                let pages = self.pages();
                if let Some(idx) = pages.iter().rposition(|(t, _)| *t <= y + 0.5) {
                    self.go_to_page(idx);
                }
            }
        }
    }

    // ----- settings ------------------------------------------------------------------------

    /// Applies a settings change, keeps the reading place, and tells the host to persist it.
    pub fn update_settings(&mut self, f: impl FnOnce(&mut ReaderSettings)) {
        let mut s = self.settings.clone();
        f(&mut s);
        let s = s.sanitized();
        if s != self.settings {
            self.settings = s.clone();
            self.push_event(ReaderEvent::SettingsChanged(s));
        }
    }
}

fn find_in_flow(flow: &Flow, query: &str) -> Vec<FindMatch> {
    let q = query.trim();
    if q.is_empty() {
        return Vec::new();
    }
    let needle = fold(q);
    let mut out = Vec::new();
    for (bi, b) in flow.blocks.iter().enumerate() {
        for (ii, it) in b.items.iter().enumerate() {
            let ItemKind::Text { rich, .. } = &it.kind else { continue };
            // Markers and annotations are not searchable text.
            let hay = fold_with_map(&rich.text);
            let mut from = 0;
            while let Some(pos) = hay.0[from..].find(&needle) {
                let at = from + pos;
                let start = hay.1[at];
                let end_fold = at + needle.len();
                let end = hay.1.get(end_fold).copied().unwrap_or(rich.text.len());
                if rich.synthetic.iter().all(|r| !(r.start <= start && start < r.end)) && end > start {
                    out.push(FindMatch { block: bi, item: ii, bytes: start..end });
                }
                from = at + needle.len().max(1);
                if from >= hay.0.len() {
                    break;
                }
            }
        }
    }
    out
}

/// Case-folded text (per scalar, so byte offsets can be mapped back).
fn fold(s: &str) -> String {
    s.chars().flat_map(char::to_lowercase).collect()
}

/// Folded text plus, for each byte of the folded string, the byte offset in the original.
fn fold_with_map(s: &str) -> (String, Vec<usize>) {
    let mut out = String::with_capacity(s.len());
    let mut map = Vec::with_capacity(s.len() + 1);
    for (i, ch) in s.char_indices() {
        for lc in ch.to_lowercase() {
            let before = out.len();
            out.push(lc);
            for _ in before..out.len() {
                map.push(i);
            }
        }
    }
    map.push(s.len());
    (out, map)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::parser::parse_chapter_html;

    fn model(html: &str) -> ReaderModel {
        let mut m = ReaderModel::default();
        m.set_viewport(1280.0, 800.0);
        m.open_chapter(parse_chapter_html(html), ChapterInfo { title: "T".into(), number: 1, total: 3, ..Default::default() }, None);
        m
    }

    #[test]
    fn find_is_case_insensitive_and_maps_back_to_bytes() {
        let m = model("<p>The Quick brown fox. the QUICK end</p><p>Nothing</p>");
        let mut m = m;
        m.set_find_query("quick");
        let found = m.find_matches();
        assert_eq!(found.len(), 2);
        let flow = m.flow();
        let ItemKind::Text { rich, .. } = &flow.blocks[0].items[found[0].item].kind else { panic!() };
        assert_eq!(&rich.text[found[0].bytes.clone()], "Quick");
        assert_eq!(&rich.text[found[1].bytes.clone()], "QUICK");
        assert!(m.find_step(true).is_some());
        assert_eq!(m.find.borrow().active, 1);
        assert!(m.find_step(true).is_some());
        assert_eq!(m.find.borrow().active, 0, "wraps around");
        m.set_find_query("zzz");
        assert!(m.find_matches().is_empty());
    }

    #[test]
    fn settings_changes_are_clamped_and_reported_once() {
        let mut m = model("<p>x</p>");
        m.update_settings(|s| s.font_size = 80.0);
        assert_eq!(m.settings.font_size, 36.0);
        m.update_settings(|s| s.font_size = 80.0);
        let ev = m.take_events();
        assert_eq!(ev.iter().filter(|e| matches!(e, ReaderEvent::SettingsChanged(_))).count(), 1);
    }

    #[test]
    fn illustration_retry_clears_failure_and_chapter_change_clears_cache() {
        let mut m = model("<p>Test</p>");
        m.image_failed("art".into());
        assert!(m.failed_images.contains("art"));
        assert!(m.image("art").is_none());
        m.set_image("art", 1, 1, vec![255; 4]);
        assert!(!m.failed_images.contains("art"));
        assert!(m.image("art").is_some());
        m.image_failed("next".into());
        m.open_chapter(
            parse_chapter_html("<p>Next</p>"),
            ChapterInfo::default(),
            None,
        );
        assert!(m.image("art").is_none());
        assert!(m.failed_images.is_empty());
    }

    #[test]
    fn paginated_single_page_marks_after_dwell_without_scrolling() {
        let mut m = model("<p>One page.</p>");
        m.settings.mode = ReadingMode::Paginated;
        assert_eq!(m.page_count(), 1);
        m.settle_paginated(100);
        assert!(m.tracker.borrow_mut().tick(101).is_empty());
        assert_eq!(m.tracker.borrow_mut().tick(5000), vec![ProgressEvent::ChapterRead { after_scroll: false }]);
        assert!(m.tracker.borrow_mut().tick(9000).is_empty());
    }

    #[test]
    fn one_page_excludes_scrolling_footer_from_dwell() {
        let mut m = model(&"<p>Short paragraph.</p>".repeat(8));
        m.settings.mode = ReadingMode::Paginated;
        let flow = m.flow();
        let h = flow.total_h - flow.footer_h / 2.0;
        m.set_viewport(1280.0, h + ReaderModel::TOP_BAR_H + ReaderModel::BOTTOM_BAR_H + 2.0 * ReaderModel::PAGE_PAD);
        assert_eq!(m.page_count(), 1);
        assert!(m.flow().total_h > m.page_area_h());
        m.settle_paginated(100);
        assert_eq!(m.tracker.borrow_mut().tick(5000), vec![ProgressEvent::ChapterRead { after_scroll: false }]);
    }

    #[test]
    fn speech_at_end_starts_at_visible_text_and_preserves_completion() {
        let html = "<p>Short paragraph.</p>".repeat(80);
        let mut m = model(&html);
        m.settings.mode = ReadingMode::Paginated;
        // Choose a last page with several paragraphs, independent of font metrics.
        let end = m.flow().total_h - m.flow().footer_h;
        m.set_viewport(1280.0, end * 0.6 + ReaderModel::TOP_BAR_H + ReaderModel::BOTTOM_BAR_H + 2.0 * ReaderModel::PAGE_PAD);
        assert_eq!(m.page_count(), 2);
        m.go_to_page(1);
        let speech = m.speech_checkpoint();
        assert!(speech.paragraph_index > 0);
        assert!(speech.paragraph_index < m.checkpoint().paragraph_index);
        assert_eq!(m.top_of_page(), TopOfPage::End);
        let m = model(&html);
        let flow = m.flow();
        let y = flow.total_h - m.viewport.get()[1];
        m.scroll_y.set(y);
        m.top.set(flow.top_at(y + READER_TOP_EDGE_PX, y, m.viewport.get()[1], true));
        assert_eq!(m.top_of_page(), TopOfPage::End);
        let speech = m.speech_checkpoint();
        assert!(speech.paragraph_index > 0);
        assert!(speech.paragraph_index < m.checkpoint().paragraph_index);
        assert_eq!(m.checkpoint().top, TopOfPage::End);
    }

    #[test]
    fn reflow_keeps_the_place() {
        let html: String = (0..80).map(|i| format!("<p>{} paragraph {}</p>", "word ".repeat(60), i)).collect();
        let mut m = model(&html);
        let flow = m.flow();
        let y = flow.total_h * 0.5;
        m.top.set(flow.top_at(y + 52.0, y, 800.0, true));
        let before = m.place();
        m.update_settings(|s| s.font_size = 26.0);
        m.set_viewport(900.0, 700.0);
        let after = m.place();
        assert!((before - after).abs() < 1e-9, "the logical place does not move on reflow");
        let new_flow = m.flow();
        let target = m.pending_scroll.get().expect("a restore scroll is queued");
        let top = new_flow.top_at(target + 52.0, target, 700.0, true);
        let p = new_flow.places().place_at(top);
        assert!((p - before).abs() < 0.01, "{p} vs {before}");
    }
}
