//! One novel's page: hero and actions, the Book Locker line, chapters, and the dialogs that
//! belong to this book. The engine model stays immutable; everything here is transient view state.
use crate::State;
use grimoire_core::{
    BookFileProblem, BookLockerFile, BookLockerFileTransfer, BookLockerState, BrowseSource,
    Chapter, ChapterQueueStatus, ChapterSort, CloudAccountState, CloudPause, Command,
    ExtensionStatus, NovelOverrides, NovelRef, NuMatchStatus, ReaderState, Route, SavedBook,
    SyncStatus,
};
use grimoire_theme::{
    BODY, Colors, DISPLAY, META, TITLE, Theme,
    components::{
        ActionButton, ActionSize, AlertKind, Badge, BadgeTone, BookCover, EmptyState, IconButton,
        IconButtonKind, InlineAlert, ListRow, ModalDialog, OptionSelect, PageHeader, ProgressBar,
        SearchInput, SegmentedTabs, SelectionBar, ShellAction, StatusBanner, Switch,
    },
    icons, radius, space,
};
use rune::{
    Direction, El, Icon, LoopSpec, Pixels, ScrollSpec, SurfaceFit, TextEdit, TextStyle, Tx, col,
    el, icon, row, text,
};
use rune_headless::Button;
use rune_kit::{Menu, MenuItem, Placement, Popover, SelectOption, SelectState, TextArea, root};
use std::{
    cell::RefCell,
    collections::{HashMap, HashSet},
    rc::Rc,
};

const CHAPTER_ROW: f32 = 44.;
const GENRE_LIMIT: usize = 8;
const STATUSES: [(&str, &str); 5] = [
    ("ONGOING", "status.ongoing"),
    ("COMPLETED", "status.completed"),
    ("ON_HIATUS", "status.onHiatus"),
    ("CANCELLED", "status.cancelled"),
    ("UNKNOWN", "status.unknown"),
];

// ---------------------------------------------------------------- transient state

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Filter {
    All,
    Unread,
    Downloaded,
    Locked,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum BookMenu {
    Overflow,
    Library,
    Bulk,
    Sort,
}

/// What the Book Locker holds of the file whose last copy is deleted, as the engine looked just before.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LocalDeletion {
    /// `same`, `only`, `other`, `unknown`, or `local` when nobody looked (signed out).
    pub kind: String,
    pub sha256: Option<String>,
    pub size: Option<i64>,
    /// The book it was for: an answer is no answer for another book.
    pub book: (String, String),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum BookDialog {
    DeleteLocal(LocalDeletion),
    DeleteCloud((String, String), String),
    DeleteChapters(Vec<String>, bool),
    DeleteCopy(i64, String),
    RemoveImported,
    Edit,
    Reset,
    Share,
}

pub struct EditForm {
    title: TextEdit,
    author: TextEdit,
    genres: TextEdit,
    description: TextEdit,
    cover: TextEdit,
    cover_at_open: String,
    cover_picked: bool,
    reading_cover: bool,
    status: String,
}

pub enum Cover {
    Loading,
    Ready(Pixels),
    Failed,
}

/// Decoded covers by their original URL. Requests go through the engine's loopback proxy only.
#[derive(Default)]
pub struct CoverStore {
    slots: HashMap<String, Cover>,
}
impl CoverStore {
    pub fn pixels(&self, url: Option<&str>) -> Option<&Pixels> {
        match self.slots.get(url?) {
            Some(Cover::Ready(p)) => Some(p),
            _ => None,
        }
    }
    pub fn put(&mut self, url: &str, pixels: Pixels) {
        self.slots.insert(url.to_owned(), Cover::Ready(pixels));
    }
}

/// Ask for `url` once per engine generation. A failure is final until the generation changes.
pub fn request_cover(s: &mut State, url: &str) {
    if url.is_empty() || s.book_detail.covers.slots.contains_key(url) {
        return;
    }
    let Some(cache) = s.covers.clone() else {
        return;
    };
    if s.engine.is_none() {
        return;
    }
    s.book_detail
        .covers
        .slots
        .insert(url.to_owned(), Cover::Loading);
    let raw = url.to_owned();
    let key = raw.clone();
    s.background(
        async move {
            let bytes = if raw.starts_with("data:") {
                super::library::inline_raster(&raw, 128 * 1024)
                    .ok_or("invalid jacket")?
                    .into()
            } else {
                cache.get(&raw).await?
            };
            rune::decode_rgba_scaled(bytes, 720, rune::ImageLimits::new())
                .await
                .map_err(|e| e.to_string())
        },
        move |s, result| {
            let slot = match result {
                Ok((w, h, rgba)) => Cover::Ready(Pixels::from_rgba(w, h, rgba)),
                Err(_) => Cover::Failed,
            };
            if let Some(current @ Cover::Loading) = s.book_detail.covers.slots.get_mut(&key) {
                *current = slot;
            }
        },
    );
}

struct Display {
    order: Rc<Vec<u32>>,
    numbers: Rc<Vec<Option<f64>>>,
}
struct DisplayCache {
    model: usize,
    filter: Filter,
    query: String,
    sort: ChapterSort,
    display: (Rc<Vec<u32>>, Rc<Vec<Option<f64>>>),
}

pub struct BookDetailUi {
    scope: String,
    chapter_session: String,
    /// Opt-in desktop setting; hidden until the owner of Settings turns it on.
    pub show_novel_updates: bool,
    /// Remembered across books, as the section is collapsed by default.
    pub novel_updates_open: bool,
    menu: Option<BookMenu>,
    rating_open: bool,
    alerts_open: bool,
    status_select: SelectState,
    jump_open: bool,
    dialog: Option<BookDialog>,
    filter: Filter,
    query: TextEdit,
    jump: TextEdit,
    jump_error: Option<String>,
    filtered_jump: Option<String>,
    highlight: Option<String>,
    share: [bool; 3],
    share_notice: Option<&'static str>,
    description_open: bool,
    genres_open: bool,
    lightbox: bool,
    selecting: bool,
    selected: HashSet<String>,
    selection_anchor: Option<String>,
    chapter_menu: Option<(String, rune::PointerPress)>,
    scroll_y: f32,
    checking_copy: bool,
    asked: Option<String>,
    edit: EditForm,
    pub covers: CoverStore,
    cache: RefCell<Option<DisplayCache>>,
}
impl Default for BookDetailUi {
    fn default() -> Self {
        Self {
            scope: String::new(),
            chapter_session: String::new(),
            show_novel_updates: false,
            novel_updates_open: false,
            menu: None,
            rating_open: false,
            alerts_open: false,
            status_select: SelectState::new(),
            jump_open: false,
            dialog: None,
            filter: Filter::All,
            query: TextEdit::new(""),
            jump: TextEdit::new(""),
            jump_error: None,
            filtered_jump: None,
            highlight: None,
            share: [false; 3],
            share_notice: None,
            description_open: false,
            genres_open: false,
            lightbox: false,
            selecting: false,
            selected: HashSet::new(),
            selection_anchor: None,
            chapter_menu: None,
            scroll_y: 0.,
            checking_copy: false,
            asked: None,
            edit: EditForm {
                title: TextEdit::new(""),
                author: TextEdit::new(""),
                genres: TextEdit::new(""),
                description: TextEdit::new(""),
                cover: TextEdit::new(""),
                cover_at_open: String::new(),
                cover_picked: false,
                reading_cover: false,
                status: String::new(),
            },
            covers: CoverStore::default(),
            cache: RefCell::new(None),
        }
    }
}
impl BookDetailUi {
    /// Per-book state starts over when another book opens. Remembered toggles stay.
    fn reset(&mut self, scope: String) {
        let covers = std::mem::take(&mut self.covers);
        *self = Self {
            scope,
            show_novel_updates: self.show_novel_updates,
            novel_updates_open: self.novel_updates_open,
            covers,
            ..Self::default()
        };
    }
    /// Drops what names chapters by link, as a link may now belong to another chapter. The rest of the page stays.
    fn retire_chapter_choices(&mut self) {
        if matches!(
            self.dialog,
            Some(BookDialog::DeleteChapters(..) | BookDialog::DeleteCopy(..))
        ) {
            self.dialog = None;
        }
        self.chapter_menu = None;
        self.selecting = false;
        self.selected.clear();
        self.selection_anchor = None;
        self.filtered_jump = None;
        self.highlight = None;
    }
    pub(crate) fn blocking(&self) -> bool {
        self.dialog.is_some()
            || self.lightbox
            || self.rating_open
            || self.alerts_open
            || self.jump_open
            || self.chapter_menu.is_some()
            || self.menu.is_some()
    }
    pub(crate) fn dismiss_popover(&mut self, tx: &mut Tx) -> bool {
        if self.rating_open {
            self.rating_open = false;
            tx.focus("bd-rate", true);
            true
        } else if self.jump_open {
            self.jump_open = false;
            tx.focus("bd-bulk", true);
            true
        } else {
            false
        }
    }
    pub fn dialog(&self) -> Option<&BookDialog> {
        self.dialog.as_ref()
    }
    pub fn migrate_open(&self) -> bool {
        false
    }
    fn display(&self, model: &ReaderState) -> Option<Display> {
        let book = model.book.as_ref()?;
        let chapters = book.chapters.as_deref().unwrap_or_default();
        let key = model as *const ReaderState as usize;
        let q = self.query.text.trim().to_lowercase();
        let mut cache = self.cache.borrow_mut();
        let fresh = cache.as_ref().is_some_and(|c| {
            c.model == key
                && c.filter == self.filter
                && c.query == q
                && c.sort == book.chapter_sort_order
        });
        if !fresh {
            let numbers = chapter_numbers(chapters);
            let mut order: Vec<u32> = (0..chapters.len() as u32).collect();
            match book.chapter_sort_order {
                ChapterSort::NumberAsc => {}
                ChapterSort::NumberDesc => order.reverse(),
                ChapterSort::DateAsc => order.sort_by_key(|&i| chapters[i as usize].upload_date),
                ChapterSort::DateDesc => {
                    order.sort_by_key(|&i| std::cmp::Reverse(chapters[i as usize].upload_date))
                }
            }
            order.retain(|&i| {
                let c = &chapters[i as usize];
                let keep = match self.filter {
                    Filter::All => true,
                    Filter::Unread => !c.read.unwrap_or(false) && !c.locked,
                    Filter::Downloaded => c.downloaded.unwrap_or(false),
                    Filter::Locked => c.locked,
                };
                keep && (q.is_empty() || matches_chapter(&c.name, numbers[i as usize], &q))
            });
            *cache = Some(DisplayCache {
                model: key,
                filter: self.filter,
                query: q,
                sort: book.chapter_sort_order,
                display: (Rc::new(order), Rc::new(numbers)),
            });
        }
        let (order, numbers) = cache.as_ref()?.display.clone();
        Some(Display { order, numbers })
    }
}

// Bound retained RGBA surfaces and prioritize the current book and preview.
pub(super) const MAX_DETAIL_COVERS: usize = 24;
fn active_covers<'a>(
    model: &'a ReaderState,
    book: &'a SavedBook,
    picked: &'a [String],
    page: usize,
) -> HashSet<&'a str> {
    let mut urls = HashSet::new();
    urls.extend(book.novel.thumbnail_url.as_deref());
    if let Some(m) = &model.migration {
        urls.extend(
            m.preview
                .as_ref()
                .and_then(|p| p.target_novel.thumbnail_url.as_deref()),
        );
        let matches: Vec<_> =
            super::migrate::candidates(m, picked, (&book.source_id, &book.novel_url)).collect();
        urls.extend(
            matches[super::migrate::result_range(page, matches.len())]
                .iter()
                .filter_map(|(_, n)| n.thumbnail_url.as_deref()),
        );
    }
    urls
}

pub(super) fn refresh_covers(s: &mut State, model: &ReaderState, book: &SavedBook) {
    let picked = s.migrate.picked.clone();
    let urls = active_covers(model, book, &picked, s.migrate.result_page);
    s.book_detail
        .covers
        .slots
        .retain(|url, _| urls.contains(url.as_str()));
    for url in urls {
        request_cover(s, url);
    }
}

/// Called after every state push: reset per-book state, fetch the cover, ask for a first chapter list.
pub fn on_state(s: &mut State, model: &ReaderState) {
    s.book_detail.cache.get_mut().take();
    if model.view != grimoire_core::ViewName::Book
        || model
            .book
            .as_ref()
            .is_none_or(|b| book_id(b) != s.book_detail.scope)
    {
        s.deletion_seq += 1;
        s.book_detail.checking_copy = false;
        s.book_detail.dialog = None;
    }
    let Some(book) = &model.book else {
        s.book_detail.covers = CoverStore::default();
        return;
    };
    let id = book_id(book);
    if s.book_detail.scope != id {
        s.book_detail.reset(id.clone());
    }
    if model.chapter_session != s.book_detail.chapter_session {
        s.book_detail.retire_chapter_choices();
        s.book_detail
            .chapter_session
            .clone_from(&model.chapter_session);
    }
    refresh_covers(s, model, book);
    if matches!(s.book_detail.dialog, Some(BookDialog::Edit)) {
        let current = book.overrides.custom_cover_url.clone().unwrap_or_default();
        if s.book_detail.edit.reading_cover {
            s.book_detail.edit.reading_cover = false;
            if current != s.book_detail.edit.cover.text {
                s.book_detail.edit.cover = TextEdit::new(current);
                s.book_detail.edit.cover_picked = true;
            }
        } else if s.book_detail.edit.cover_picked && current != s.book_detail.edit.cover.text {
            s.book_detail.edit.cover = TextEdit::new(current);
        }
    }
    if model.view == grimoire_core::ViewName::Book {
        let facts = Facts::new(s, model, book);
        if let Some(list) = facts.list_empty
            && facts.ask_list
        {
            let marker = format!("{id}:{list:?}");
            if s.book_detail.asked.as_deref() != Some(&marker) {
                s.book_detail.asked = Some(marker);
                s.send(Command::ListChapters {
                    source_id: book.source_id.clone(),
                    novel_url: book.novel_url.clone(),
                    retry: false,
                });
            }
        }
    }
}

fn book_id(book: &SavedBook) -> String {
    format!("{}:{}", book.source_id, book.novel_url)
}

// ---------------------------------------------------------------- pure book logic

/// Chapter numbers in reading order: the source's own, else positions when it numbers nothing.
pub fn chapter_numbers(chapters: &[Chapter]) -> Vec<Option<f64>> {
    let numbered = chapters.iter().any(|c| c.chapter_number > 0.);
    chapters
        .iter()
        .enumerate()
        .map(|(i, c)| {
            if !numbered {
                Some(i as f64 + 1.)
            } else if c.chapter_number >= 0. {
                Some(c.chapter_number)
            } else {
                None
            }
        })
        .collect()
}

/// `12`, `12.5`; numbers cross the bridge as 32-bit floats, so 12.1 arrives as 12.100000381.
pub fn format_number(n: f64) -> String {
    if (n - n.round()).abs() < 1e-3 {
        format!("{}", n.round() as i64)
    } else {
        let s = format!("{n:.2}");
        s.trim_end_matches('0').trim_end_matches('.').to_owned()
    }
}

fn matches_chapter(name: &str, number: Option<f64>, query: &str) -> bool {
    if name.to_lowercase().contains(query) {
        return true;
    }
    let digits: String = query
        .chars()
        .map(|c| match c {
            '٠'..='٩' => char::from_digit(c as u32 - 0x660, 10).unwrap_or(c),
            c => c,
        })
        .collect();
    number.is_some_and(|n| {
        digits.starts_with(|c: char| c.is_ascii_digit())
            && format!("{}", (n * 100.).round() / 100.).starts_with(&digits)
    })
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum FileStatus {
    Uploading,
    Downloading,
    Deleting,
    Failed {
        problem: BookFileProblem,
        upload: bool,
        delete: bool,
    },
    CloudOnly,
    Saved,
    KeptLocal,
    Waiting,
    NotUploaded,
    Missing,
}

pub fn file_status(locker: &BookLockerState, file: &BookLockerFile) -> FileStatus {
    if let Some(t) = file.transfer {
        return match t {
            BookLockerFileTransfer::Uploading => FileStatus::Uploading,
            BookLockerFileTransfer::Downloading => FileStatus::Downloading,
            BookLockerFileTransfer::Deleting => FileStatus::Deleting,
        };
    }
    if let Some(problem) = file.problem {
        let delete = file.delete.unwrap_or(false);
        return FileStatus::Failed {
            problem,
            upload: !delete && file.upload.unwrap_or(false),
            delete,
        };
    }
    if file.in_cloud {
        return if file.local {
            FileStatus::Saved
        } else {
            FileStatus::CloudOnly
        };
    }
    if !file.local {
        return FileStatus::Missing;
    }
    if file.can_upload == Some(false) && file.kept_local {
        return FileStatus::KeptLocal;
    }
    if locker.enabled == Some(false) {
        return FileStatus::NotUploaded;
    }
    if file.size.is_some_and(|n| n > locker.max_file_bytes) {
        return FileStatus::Failed {
            problem: BookFileProblem::TooLarge,
            upload: true,
            delete: false,
        };
    }
    if file.kept_local {
        FileStatus::KeptLocal
    } else {
        FileStatus::Waiting
    }
}

pub fn problem_key(p: BookFileProblem) -> &'static str {
    match p {
        BookFileProblem::TooLarge => "bookLocker.tooLarge",
        BookFileProblem::StorageFull => "bookLocker.full",
        BookFileProblem::PlanEnded => "cloud.pausedTitle",
        BookFileProblem::Blocked => "bookLocker.blocked",
        BookFileProblem::Unavailable => "bookLocker.unavailable",
        BookFileProblem::NotFound => "bookLocker.notFound",
        BookFileProblem::Damaged => "bookLocker.damaged",
        BookFileProblem::InvalidEpub => "errors.invalidEpub",
        BookFileProblem::Unreadable => "bookLocker.unreadable",
        BookFileProblem::Failed => "bookLocker.failed",
    }
}

pub fn status_key(status: FileStatus) -> Option<&'static str> {
    Some(match status {
        FileStatus::Uploading => "bookLocker.uploading",
        FileStatus::Downloading => "bookLocker.downloading",
        FileStatus::Deleting => "bookLocker.deleting",
        FileStatus::Failed { problem, .. } => problem_key(problem),
        FileStatus::CloudOnly => "bookLocker.cloudOnly",
        FileStatus::Saved => "bookLocker.saved",
        FileStatus::KeptLocal => "bookLocker.keptLocal",
        FileStatus::Waiting => "bookLocker.waiting",
        FileStatus::NotUploaded => "bookLocker.notUploaded",
        FileStatus::Missing => return None,
    })
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum FileAction {
    Download,
    UploadAgain,
    Delete,
}

/// What a Book Locker line offers. A source book fetches its file through Continue and never gets a
/// second Download action, even after a failure.
pub fn file_action(
    status: FileStatus,
    file: &BookLockerFile,
    source_book: bool,
    limit: i64,
) -> Option<FileAction> {
    if source_book {
        if status == FileStatus::Saved {
            return Some(FileAction::Delete);
        }
        if !file.in_cloud && (file.can_upload == Some(false) || limit == 0) {
            return None;
        }
    }
    match status {
        FileStatus::CloudOnly => Some(FileAction::Download),
        FileStatus::KeptLocal => Some(FileAction::UploadAgain),
        FileStatus::Failed {
            problem,
            upload,
            delete,
        } => {
            if matches!(
                problem,
                BookFileProblem::TooLarge
                    | BookFileProblem::Blocked
                    | BookFileProblem::Unreadable
                    | BookFileProblem::PlanEnded
            ) {
                None
            } else if !upload && file.in_cloud && !file.local {
                Some(FileAction::Download)
            } else if delete && file.in_cloud {
                Some(FileAction::Delete)
            } else if file.local {
                Some(FileAction::UploadAgain)
            } else {
                None
            }
        }
        _ => None,
    }
}

/// Why sync is paused now: only when the account is signed in, online, and the service refused it.
pub fn cloud_pause(cloud: &CloudAccountState, offline: bool) -> Option<CloudPause> {
    if cloud.loading
        || cloud.signing_in
        || cloud.email.is_none()
        || cloud.account_mismatch.is_some()
        || offline
        || cloud.sync_status != SyncStatus::Failed
        || cloud.sync_error.as_deref() != Some("QUOTA_EXCEEDED")
    {
        return None;
    }
    cloud.sync_pause
}

/// A pause replaces a waiting upload's own line, or a refused upload's.
pub fn file_pause(status: FileStatus, pause: Option<CloudPause>) -> Option<CloudPause> {
    match status {
        FileStatus::Failed {
            problem: BookFileProblem::PlanEnded,
            ..
        } => Some(pause.unwrap_or(CloudPause::PlanEnded)),
        FileStatus::Waiting => pause,
        _ => None,
    }
}

pub fn pause_keys(pause: CloudPause) -> (&'static str, Option<&'static str>) {
    match pause {
        CloudPause::PlanEnded => ("cloud.pausedTitle", Some("cloud.pausedBody")),
        CloudPause::Device => ("cloud.deviceOffTitle", Some("cloud.deviceOffBody")),
        CloudPause::Unknown => ("cloud.pausedTitle", None),
    }
}

/// The warning before the last copy of a book on this device goes.
pub fn delete_message_key(kind: &str) -> &'static str {
    match kind {
        "only" => "bookLocker.deleteOnly",
        "other" => "bookLocker.deleteOther",
        "unknown" => "bookLocker.deleteUnknown",
        _ => "detail.deleteDownloadsMessage",
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ListEmpty {
    Loading(Option<String>),
    LocalFile,
    CloudFile(FileStatus),
    KeptFile(FileStatus),
    SourceMissing(Option<String>),
    Offline,
    Unsupported,
    Failed(String),
    Empty,
    Idle,
    NotFetched,
}

/// Why a novel with no chapters has none, and what can be done: `None` when it has chapters.
fn list_empty(
    model: &ReaderState,
    book: &SavedBook,
    installed: Option<&BrowseSource>,
    known: Option<&str>,
    file: Option<(FileStatus, &BookLockerFile)>,
    ask_failed: bool,
) -> Option<ListEmpty> {
    if book.total_chapters > 0 {
        return None;
    }
    if book.source_id == "0" {
        return Some(match file {
            Some((status, f)) if f.local => ListEmpty::KeptFile(status),
            Some((status, f)) if f.in_cloud => ListEmpty::CloudFile(status),
            _ => ListEmpty::LocalFile,
        });
    }
    let listing = book.chapter_listing.as_ref();
    let source = installed
        .map(|s| s.name.clone())
        .or_else(|| listing.and_then(|l| l.source_name.clone()))
        .or_else(|| known.map(str::to_owned));
    if listing.is_some_and(|l| l.loading) {
        return Some(ListEmpty::Loading(source));
    }
    if installed.is_none() {
        return Some(ListEmpty::SourceMissing(source));
    }
    if listing.is_some_and(|l| l.unsupported) {
        return Some(ListEmpty::Unsupported);
    }
    if model.offline {
        return Some(ListEmpty::Offline);
    }
    if let Some(e) = listing.and_then(|l| l.error.clone()) {
        return Some(ListEmpty::Failed(e));
    }
    if listing.is_some_and(|l| l.empty) {
        return Some(ListEmpty::Empty);
    }
    Some(if listing.is_none() && !ask_failed {
        ListEmpty::Idle
    } else {
        ListEmpty::NotFetched
    })
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Primary {
    /// One tap restores the file from the Book Locker and opens it.
    Restore,
    DownloadEpub,
    ShowQueue,
    Read,
}

pub struct Facts<'a> {
    pub book: &'a SavedBook,
    model: &'a ReaderState,
    pub locker: Option<&'a BookLockerState>,
    pub file: Option<&'a BookLockerFile>,
    pub status: Option<FileStatus>,
    pub source: Option<&'a BrowseSource>,
    pub is_local: bool,
    pub whole: bool,
    pub remote: bool,
    pub needs_epub: bool,
    pub legacy: bool,
    pub single_file: bool,
    pub refreshing: bool,
    pub list_empty: Option<ListEmpty>,
    ask_list: bool,
    pub start: Option<&'a Chapter>,
    pub source_name: String,
    pub source_known: bool,
}
impl<'a> Facts<'a> {
    pub fn new(s: &State, model: &'a ReaderState, book: &'a SavedBook) -> Self {
        let locker = model
            .cloud
            .as_ref()
            .filter(|c| c.email.is_some())
            .and_then(|c| c.book_locker.as_ref());
        let file = locker.and_then(|l| {
            l.files.get(&if book.source_id == "0" {
                book.novel_url.clone()
            } else {
                format!("{}:{}", book.source_id, book.novel_url)
            })
        });
        let status = locker.zip(file).map(|(l, f)| file_status(l, f));
        let source = model.sources.iter().find(|x| x.source_id == book.source_id);
        let chapters = book.chapters.as_deref().unwrap_or_default();
        let numbered = !chapters.is_empty()
            && chapters
                .iter()
                .enumerate()
                .all(|(i, c)| c.url == format!("{}/{i}", book.novel_url));
        let is_local = book.source_id == "0";
        let whole = book.source_id != "0"
            && (book.source_original == Some(true)
                || file.is_some_and(|f| f.local || f.in_cloud)
                || match source {
                    Some(src) => src.epub == Some(true),
                    None => numbered,
                });
        let downloaded = book.downloaded_count > 0;
        let remote = file.is_some_and(|f| f.in_cloud && !f.local) && !downloaded;
        let needs_epub = whole && !remote && !downloaded;
        let legacy = whole && downloaded && book.source_original != Some(true);
        let known = book
            .source_name
            .clone()
            .or_else(|| {
                model
                    .known_source_names
                    .as_ref()
                    .and_then(|m| m.get(&book.source_id).cloned())
            })
            .or_else(|| {
                book.chapter_listing
                    .as_ref()
                    .and_then(|l| l.source_name.clone())
            });
        let list = if whole {
            None
        } else {
            list_empty(
                model,
                book,
                source,
                known.as_deref(),
                status.zip(file),
                false,
            )
        };
        let ask_list = list.as_ref().is_some_and(|l| {
            matches!(
                l,
                ListEmpty::SourceMissing(_) | ListEmpty::Offline | ListEmpty::Unsupported
            ) || matches!(l, ListEmpty::Idle | ListEmpty::Failed(_) | ListEmpty::Empty)
        }) && book.chapter_listing.is_none();
        let start = book
            .continue_chapter_url
            .as_ref()
            .and_then(|u| chapters.iter().find(|c| &c.url == u && !c.locked));
        let source_name = if is_local {
            if book.novel_url.starts_with("txt:") {
                "TXT".to_owned()
            } else {
                "EPUB".to_owned()
            }
        } else if let Some(src) = source {
            src.name.clone()
        } else if let Some(name) = &known {
            s.i18n
                .t_args("detail.sourceNotInstalled", &[("source", name)])
        } else {
            s.i18n.t("detail.sourceUninstalled")
        };
        Self {
            book,
            model,
            locker,
            file,
            status,
            source,
            is_local,
            whole,
            remote,
            needs_epub,
            legacy,
            single_file: is_local || whole,
            refreshing: model.busy || book.chapter_listing.as_ref().is_some_and(|l| l.loading),
            list_empty: list,
            ask_list,
            start,
            source_name,
            source_known: is_local || source.is_some(),
        }
    }
    pub fn primary(&self) -> Option<Primary> {
        if self.remote {
            Some(Primary::Restore)
        } else if self.needs_epub
            && self
                .book
                .chapter_listing
                .as_ref()
                .is_some_and(|l| l.waiting.is_some())
        {
            Some(Primary::ShowQueue)
        } else if self.needs_epub {
            Some(Primary::DownloadEpub)
        } else if self.start.is_some() {
            Some(Primary::Read)
        } else {
            None
        }
    }
    pub fn primary_enabled(&self) -> bool {
        let busy = self.file.is_some_and(|f| f.transfer.is_some());
        match self.primary() {
            Some(Primary::ShowQueue) => true,
            Some(Primary::Restore) => !self.model.offline && (!busy || self.status == Some(FileStatus::Downloading)),
            Some(Primary::DownloadEpub) => {
                !self.refreshing && !self.model.offline && self.source.is_some()
            }
            Some(Primary::Read) => self
                .start
                .is_some_and(|c| !self.model.offline || c.downloaded.unwrap_or(false)),
            None => false,
        }
    }
    pub fn primary_label(&self, s: &State) -> String {
        let i = &s.i18n;
        match self.primary() {
            Some(Primary::Restore) => {
                let started = self.book.started;
                let f = self.file;
                match f.and_then(|f| f.chapter).filter(|&n| n > 0) {
                    Some(n) => i.t_args("detail.continueChapter", &[("number", &n.to_string())]),
                    None if f.and_then(|f| f.read).unwrap_or(0) > 0 || started => {
                        i.t("detail.continueReading")
                    }
                    None => i.t("detail.startReading"),
                }
            }
            Some(Primary::ShowQueue) => i.t("nav.downloads"),
            Some(Primary::DownloadEpub) => i.t(if self.refreshing {
                "detail.downloading"
            } else {
                "bookLocker.epub"
            }),
            _ => read_label(i, self.start, self.book.started, self.is_local),
        }
    }
    pub fn pause(&self) -> Option<CloudPause> {
        let status = self.status?;
        let cloud = self.model.cloud.as_ref()?;
        file_pause(status, cloud_pause(cloud, self.model.offline))
    }
    pub fn file_action(&self) -> Option<FileAction> {
        let (locker, file, status) = (self.locker?, self.file?, self.status?);
        file_action(status, file, self.whole, locker.limit_bytes.unwrap_or(0))
    }
    /// Imported books keep their file line in the chapter empty state instead.
    fn shows_file_line(&self) -> bool {
        !matches!(
            self.list_empty,
            Some(ListEmpty::CloudFile(_)) | Some(ListEmpty::KeptFile(_))
        )
    }
    /// A source book whose file is not here, or has not been fetched: no chapters, only a summary.
    pub fn summary_only(&self) -> bool {
        self.whole && (self.remote || self.needs_epub)
    }
}

fn read_label(
    i: &grimoire_i18n::I18n,
    ch: Option<&Chapter>,
    started: bool,
    imported: bool,
) -> String {
    if let Some(c) = ch
        && c.chapter_number > 0.
        && !imported
    {
        return if started {
            i.t_args(
                "detail.continueChapter",
                &[("number", &format_number(c.chapter_number))],
            )
        } else {
            i.t("detail.startReading")
        };
    }
    let name = ch.map(|c| c.name.trim()).filter(|n| !n.is_empty());
    match (name, started) {
        (Some(n), true) => i.t_args("detail.continueNamed", &[("name", n)]),
        (Some(n), false) => i.t_args("detail.startNamed", &[("name", n)]),
        (None, true) => i.t("detail.continueReading"),
        (None, false) => i.t("detail.startReading"),
    }
}

// ---------------------------------------------------------------- commands from handlers

/// The book on screen right now: handlers read it at press time, never a captured copy.
fn ident(s: &State) -> Option<(String, String)> {
    let b = s.startup.state.as_ref()?.book.as_ref()?;
    Some((b.source_id.clone(), b.novel_url.clone()))
}
fn book_cmd(s: &mut State, f: impl FnOnce(String, String) -> Command) {
    if let Some((source_id, novel_url)) = ident(s) {
        s.send(f(source_id, novel_url));
    }
}
fn chapters(s: &State) -> &[Chapter] {
    s.startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .and_then(|b| b.chapters.as_deref())
        .unwrap_or_default()
}
fn readable_urls(chapters: &[Chapter]) -> Vec<String> {
    chapters
        .iter()
        .filter(|c| !c.locked)
        .map(|c| c.url.clone())
        .collect()
}
fn urls(s: &State, keep: impl Fn(&Chapter) -> bool) -> Vec<String> {
    chapters(s)
        .iter()
        .filter(|c| keep(c))
        .map(|c| c.url.clone())
        .collect()
}

/// Bookkeeping calls whose answer matters: the engine replies with a flag.
fn locker_failed(result: Result<Option<bool>, String>) -> bool {
    !matches!(result, Ok(Some(true) | None))
}
pub(super) fn query_bool(s: &mut State, method: &'static str, params: serde_json::Value) {
    let Some(rpc) = s.rpc() else {
        return;
    };
    s.background(
        async move { rpc.query::<Option<bool>>(method, params).await },
        move |s, result| {
            if locker_failed(result) {
                s.failure = Some(if method == "bookLockerDownload" {
                    format!(
                        "{} {}",
                        s.i18n.t("queue.downloadFailed"),
                        s.i18n.t("common.retry")
                    )
                } else {
                    s.i18n.t("errors.generic")
                });
            }
        },
    );
}

fn locker_request(
    s: &mut State,
    method: &'static str,
    deletion: Option<&LocalDeletion>,
    open: bool,
    expected: &str,
) {
    let Some((source_id, novel_url)) = ident(s) else {
        return;
    };
    if let Some(d) = deletion
        && !deletion_current(s, s.deletion_seq, &d.book)
    {
        return;
    }
    let (source_id, novel_url) = deletion
        .map(|d| d.book.clone())
        .unwrap_or((source_id, novel_url));
    let params = serde_json::json!({
        "sourceId": source_id,
        "novelUrl": novel_url,
        "expectedSha256": expected,
        "open": open,
        "localSha256": deletion.and_then(|d| d.sha256.clone()).unwrap_or_default(),
        "localSize": deletion.and_then(|d| d.size).unwrap_or(0),
    });
    query_bool(s, method, params);
}

pub(crate) fn cancel_deletion(s: &mut State) {
    s.deletion_seq += 1;
    s.book_detail.checking_copy = false;
    if matches!(s.book_detail.dialog, Some(BookDialog::DeleteLocal(_))) {
        s.book_detail.dialog = None;
    }
}

/// One fresh look at the Book Locker before the last copy of a book goes.
fn deletion_current(s: &State, seq: u64, key: &(String, String)) -> bool {
    matches!(s.route, grimoire_core::Route::BookDetail(_))
        && s.deletion_seq == seq
        && ident(s).as_ref() == Some(key)
}
fn ask_delete_local(s: &mut State) {
    let Some((source_id, novel_url)) = ident(s) else {
        return;
    };
    let id = (source_id.clone(), novel_url.clone());
    s.deletion_seq += 1;
    let request = s.deletion_seq;
    let signed_in = s
        .startup
        .state
        .as_ref()
        .and_then(|m| m.cloud.as_ref())
        .is_some_and(|c| c.email.is_some() && c.book_locker.is_some());
    if !signed_in {
        s.book_detail.dialog = Some(BookDialog::DeleteLocal(LocalDeletion {
            kind: "local".into(),
            sha256: None,
            size: None,
            book: id,
        }));
        return;
    }
    let Some(rpc) = s.rpc() else {
        s.book_detail.dialog = Some(BookDialog::DeleteLocal(LocalDeletion {
            kind: "unknown".into(),
            sha256: None,
            size: None,
            book: id,
        }));
        return;
    };
    s.book_detail.checking_copy = true;
    #[derive(serde::Deserialize, Default)]
    struct Copy {
        kind: String,
        sha256: Option<String>,
        size: Option<i64>,
    }
    s.background(
        async move {
            rpc.query::<Copy>(
                "sourceLastCopy",
                serde_json::json!({"sourceId": source_id, "novelUrl": novel_url}),
            )
            .await
            .unwrap_or(Copy {
                kind: "unknown".into(),
                ..Default::default()
            })
        },
        move |s, copy| {
            if !deletion_current(s, request, &id) {
                return;
            }
            s.book_detail.checking_copy = false;
            let deletion = LocalDeletion {
                kind: copy.kind,
                sha256: copy.sha256,
                size: copy.size,
                book: id,
            };
            if deletion.kind == "same"
                && deletion
                    .sha256
                    .as_ref()
                    .is_some_and(|hash| !hash.is_empty())
                && deletion.size.is_some_and(|size| size > 0)
            {
                locker_request(s, "deleteSourceDownload", Some(&deletion), false, "");
            } else {
                s.book_detail.dialog = Some(BookDialog::DeleteLocal(deletion));
            }
        },
    );
}

fn open_edit(s: &mut State) {
    let Some(book) = s.startup.state.as_ref().and_then(|m| m.book.as_ref()) else {
        return;
    };
    let o = &book.overrides;
    let cover = o.custom_cover_url.clone().unwrap_or_default();
    let form = EditForm {
        title: TextEdit::new(o.title.clone().unwrap_or_default()),
        author: TextEdit::new(o.author.clone().unwrap_or_default()),
        genres: TextEdit::new(o.genres.clone().unwrap_or_default().join(", ")),
        description: TextEdit::new(o.description.clone().unwrap_or_default()),
        cover: TextEdit::new(&cover),
        cover_at_open: cover,
        cover_picked: false,
        reading_cover: false,
        status: o.status.clone().unwrap_or_default(),
    };
    s.book_detail.status_select.close();
    s.book_detail.edit = form;
    s.book_detail.dialog = Some(BookDialog::Edit);
}

fn cancel_edit(s: &mut State) {
    if s.book_detail.edit.reading_cover {
        return;
    }
    let at_open = s.book_detail.edit.cover_at_open.clone();
    let picked = s.book_detail.edit.cover_picked;
    s.book_detail.dialog = None;
    let Some(book) = s.startup.state.as_ref().and_then(|m| m.book.as_ref()) else {
        return;
    };
    let current = book.overrides.custom_cover_url.clone().unwrap_or_default();
    if !picked && current == at_open {
        return;
    }
    let mut overrides = book.overrides.clone();
    overrides.custom_cover_url = (!at_open.is_empty()).then_some(at_open);
    let (source_id, novel_url) = (book.source_id.clone(), book.novel_url.clone());
    s.send(Command::SetBookOverrides {
        source_id,
        novel_url,
        overrides,
    });
}

fn save_overrides(s: &mut State) {
    let ui = &s.book_detail.edit;
    let clean = |e: &TextEdit| Some(e.text.trim().to_owned()).filter(|t| !t.is_empty());
    let genres: Vec<String> = ui
        .genres
        .text
        .split(',')
        .map(|g| g.trim().to_owned())
        .filter(|g| !g.is_empty())
        .collect();
    let overrides = NovelOverrides {
        title: clean(&ui.title),
        author: clean(&ui.author),
        description: clean(&ui.description),
        status: Some(ui.status.clone()).filter(|t| !t.is_empty()),
        genres: Some(genres).filter(|g| !g.is_empty()),
        custom_cover_url: clean(&ui.cover),
    };
    s.book_detail.dialog = None;
    book_cmd(s, |source_id, novel_url| Command::SetBookOverrides {
        source_id,
        novel_url,
        overrides,
    });
}

fn export_epub(s: &mut State, _: &mut Tx) {
    let title = s
        .startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .map(|b| b.novel.title.clone())
        .unwrap_or_default();
    let name: String = title
        .chars()
        .filter(|c| !"<>:\"/\\|?*".contains(*c))
        .take(100)
        .collect();
    let name = if name.trim().is_empty() {
        "Grimoire book".to_owned()
    } else {
        name.trim().to_owned()
    };
    if let Some(path) = grimoire_platform::desktop::export_epub(&format!("{name}.epub")) {
        s.send(Command::ExportEpub {
            path: path.to_string_lossy().into_owned(),
        });
    }
}

fn choose_cover(s: &mut State, tx: &mut Tx) {
    let images = s.i18n.t("detail.images");
    let options =
        rune::FileDialogOptions::default().filter(&images, &["jpg", "jpeg", "png", "gif"]);
    tx.open_file(options, |s: &mut State, result, _| {
        if !matches!(s.book_detail.dialog, Some(BookDialog::Edit)) {
            return;
        }
        match result {
            Ok(Some(path)) => {
                s.book_detail.edit.reading_cover = true;
                s.book_detail.edit.cover_picked = true;
                book_cmd(s, |source_id, novel_url| Command::SetCustomCoverFromFile {
                    source_id,
                    novel_url,
                    path: path.to_string_lossy().into_owned(),
                });
            }
            _ => s.book_detail.edit.reading_cover = false,
        }
    });
}

// ---------------------------------------------------------------- building blocks

fn muted(c: &Colors, content: impl Into<String>) -> El {
    text(content.into())
        .font(META)
        .dir(Direction::Auto)
        .color(c.text_secondary)
}

fn book_cover_el(c: &Colors, pixels: Option<&Pixels>, w: f32, h: f32, radius: f32) -> El {
    let mut cover = BookCover::new(w, h).radius(radius);
    if let Some(p) = pixels {
        cover = cover.content(el().size(w, h).pixels_fit(p, SurfaceFit::Fill));
    }
    cover.build(c)
}

fn menu_item(label: String, key: &str) -> MenuItem {
    MenuItem::new(label).key(key.to_owned())
}

fn close_menu(s: &mut State) {
    s.book_detail.menu = None;
}

// ---------------------------------------------------------------- the page

pub fn view(s: &State, model: &ReaderState, theme: &Theme) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let Some(book) = model.book.as_ref() else {
        return col().grow(1.);
    };
    let f = Facts::new(s, model, book);
    let ui = &s.book_detail;
    let mut layer: Vec<El> = Vec::new();
    let header = header(s, &f, theme, &mut layer);

    let mut page = col()
        .key("bd-page")
        .w_full()
        .max_w(960.)
        .px(space::PAGE)
        .pt(20.)
        .pb(48.);
    if let Some(notice) = &model.export_notice {
        page = page.child(muted(c, notice.clone()).wrap().mb(12.));
    }
    if let Some(issue) = model
        .update_issues
        .iter()
        .find(|u| u.list_kept && u.source_id == book.source_id && u.novel_url == book.novel_url)
    {
        let retrying = issue.retrying;
        page = page.child(
            InlineAlert::new()
                .variant(AlertKind::Warning)
                .title(issue.message.clone())
                .wrap_anywhere()
                .action(
                    ActionButton::Secondary
                        .sm()
                        .key("bd-issue-retry")
                        .build(
                            c,
                            i.t(if retrying {
                                "updates.retrying"
                            } else {
                                "updates.retry"
                            }),
                            |s: &mut State| {
                                book_cmd(s, |a, b| Command::RetryUpdateIssue {
                                    source_id: a,
                                    novel_url: b,
                                })
                            },
                        )
                        .disabled(retrying || model.offline),
                )
                .action(ActionButton::Ghost.sm().key("bd-issue-dismiss").build(
                    c,
                    i.t("updates.dismiss"),
                    |s: &mut State| {
                        book_cmd(s, |a, b| Command::DismissUpdateIssue {
                            source_id: a,
                            novel_url: b,
                        })
                    },
                ))
                .build(&theme.kit)
                .mb(12.),
        );
    }
    page = page.child(hero(s, &f, theme, &mut layer));
    let description = book
        .novel
        .description
        .as_deref()
        .map(crate::rich_text::plain_text)
        .unwrap_or_default();
    if !description.is_empty() {
        page = page.child(description_block(s, &description, c));
    }
    if ui.show_novel_updates {
        page = page.child(novel_updates(s, model, book, theme));
    }
    if !book.recovery.is_empty() {
        let mut review = col()
            .key("saved-review")
            .mt(16.)
            .w_full()
            .gap(8.)
            .child(text(i.t("review.title")).font(TITLE).color(c.text_primary));
        for item in &book.recovery {
            let id = item.id;
            let mut details = Vec::new();
            if let Some(read) = item.read {
                details.push(i.t(if read { "review.read" } else { "review.unread" }));
            }
            if item.place {
                details.push(i.t("review.place"));
            }
            details.push(i.t(if item.has_copy {
                "review.device"
            } else {
                "review.noCopy"
            }));
            let session = model.chapter_session.clone();
            let detail_row =
                row()
                    .flex_wrap()
                    .gap(10.)
                    .children(details.into_iter().map(|detail| {
                        text(detail)
                            .font(META)
                            .dir(Direction::Auto)
                            .color(c.text_secondary)
                    }));
            let mut line = row().w_full().center_y().gap(8.).flex_wrap().child(
                col()
                    .min_w(140.)
                    .grow(1.)
                    .gap(4.)
                    .child(
                        text(item.title.clone())
                            .font(BODY)
                            .color(c.text_primary)
                            .wrap(),
                    )
                    .child(detail_row),
            );
            if item.has_copy {
                line = line.child(
                    ActionButton::Secondary
                        .build(c, i.t("review.open"), move |s: &mut State| {
                            s.send(Command::OpenSavedCopy { id });
                        })
                        .key(format!("open-copy-{id}")),
                );
            }
            review = review.child(
                line.child(
                    ActionButton::Ghost
                        .build(c, i.t("common.delete"), move |s: &mut State| {
                            s.book_detail.dialog =
                                Some(BookDialog::DeleteCopy(id, session.clone()));
                        })
                        .key(format!("delete-copy-{id}")),
                ),
            );
        }
        page = page.child(review);
    }
    page = page.child(chapters_section(s, model, &f, theme, &mut layer));

    let scroll = col()
        .key("bd-scroll")
        .grow(1.)
        .min_h(0.)
        .w_full()
        .items_center()
        .scroll(ScrollSpec::default())
        .on_scroll_offset_state(|s: &mut State, pos, _| s.book_detail.scroll_y = pos.offset[1])
        .child(page);
    #[cfg(test)]
    let scroll = if ui.scroll_y > 0. {
        let y = ui.scroll_y;
        scroll.on_mount(move |_: &mut State, tx| tx.scroll_to_instant("bd-scroll", 0., y))
    } else {
        scroll
    };
    chapter_menu(s, theme, &mut layer);
    let mut shell = col()
        .key("bd-root")
        .grow(1.)
        .min_h(0.)
        .child(header)
        .child(scroll);
    if ui.selecting {
        shell = shell.child(selection_bar(s, &f, theme));
    }
    if ui.scroll_y > 360. {
        let bottom = if ui.selecting { 86. } else { 24. };
        let (left, right) = if i.is_rtl() {
            (Some(24.), None)
        } else {
            (None, Some(24.))
        };
        shell = shell.child(
            IconButton::new(&icons::ARROW_UP, i.t("detail.scrollToTop"))
                .variant(IconButtonKind::Control)
                .size(ActionSize::Lg)
                .key("bd-top")
                .build(c, |_: &mut State, tx: &mut Tx| {
                    tx.scroll_to_y("bd-scroll", 0.)
                })
                .pin(left, None, right, Some(bottom)),
        );
    }
    dialogs(s, &f, theme, &mut layer);
    root(shell, layer)
}

fn header(s: &State, f: &Facts, theme: &Theme, layer: &mut Vec<El>) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let (book, model) = (f.book, f.model);
    let busy = f.file.is_some_and(|x| x.transfer.is_some());
    let downloaded = book.downloaded_count > 0;
    let trigger = IconButton::new(&icons::MORE, i.t("detail.moreActions"))
        .variant(IconButtonKind::Ghost)
        .key("bd-overflow")
        .build(c, |s: &mut State| {
            s.book_detail.menu = Some(BookMenu::Overflow)
        });
    let mut menu = Menu::new("bd-overflow-menu")
        .label(i.t("detail.moreActions"))
        .trigger(trigger)
        .open(s.book_detail.menu == Some(BookMenu::Overflow))
        .placement(Placement::BottomEnd)
        .on_close(close_menu)
        .item(
            menu_item(i.t("detail.editMetadataCover"), "bd-menu-edit").on_select(
                |s: &mut State| {
                    close_menu(s);
                    open_edit(s)
                },
            ),
        );
    if downloaded {
        menu = menu.item(
            menu_item(i.t("detail.exportEpub"), "bd-menu-export")
                .aria_disabled(model.busy)
                .on_select_tx(|s: &mut State, tx: &mut Tx| {
                    close_menu(s);
                    export_epub(s, tx)
                }),
        );
    }
    if !f.is_local && !model.sources.is_empty() {
        menu = menu.item(
            menu_item(
                i.t(if model.offline {
                    "detail.goOnlineToMigrate"
                } else {
                    "detail.migrateToAnother"
                }),
                "bd-menu-migrate",
            )
            .aria_disabled(model.offline)
            .on_select(|s: &mut State| {
                close_menu(s);
                super::migrate::open(s)
            }),
        );
    }
    menu = menu.item(
        menu_item(i.t("detail.shareCard"), "bd-menu-share").on_select(|s: &mut State| {
            close_menu(s);
            s.book_detail.share = [false; 3];
            s.book_detail.share_notice = None;
            s.book_detail.dialog = Some(BookDialog::Share)
        }),
    );
    if f.whole && downloaded && book.source_original == Some(true) && f.source.is_some() {
        menu = menu.item(
            menu_item(
                i.t(if f.refreshing {
                    "detail.downloading"
                } else {
                    "bookLocker.again"
                }),
                "bd-menu-again",
            )
            .aria_disabled(f.refreshing || model.offline || busy)
            .on_select(|s: &mut State| {
                close_menu(s);
                s.send(Command::RefreshBook)
            }),
        );
    }
    if downloaded && (f.whole || (book.source_id == "0" && f.file.is_some_and(|file| file.local_matches_cloud == Some(true)))) {
        menu = menu.item(
            menu_item(i.t("detail.deleteDownload"), "bd-menu-delete-download")
                .danger(true)
                .aria_disabled(model.busy || s.book_detail.checking_copy || busy)
                .on_select(|s: &mut State| {
                    close_menu(s);
                    if ident(s).is_some_and(|(source, _)| source == "0") {
                        locker_request(s, "deleteSourceDownload", None, false, "");
                    } else {
                        ask_delete_local(s)
                    }
                }),
        );
    }
    if let Some(file) = f.file
        && file.in_cloud
        && (if f.whole { f.remote } else { file.local })
    {
        let hash = file.cloud_hash.clone().unwrap_or_default();
        menu = menu.separator().item(
            menu_item(i.t("bookLocker.delete"), "bd-menu-locker-delete")
                .danger(true)
                .aria_disabled(model.offline || busy)
                .on_select(move |s: &mut State| {
                    close_menu(s);
                    s.book_detail.dialog =
                        ident(s).map(|book| BookDialog::DeleteCloud(book, hash.clone()))
                }),
        );
    }
    if let Some(src) = crate::browser::by_id(model, &book.source_id)
        && src.web.as_ref().is_some_and(|w| w.login_url.is_some())
    {
        let id = src.source_id.clone();
        menu = menu.item(
            menu_item(i.t("webMenu.logIn"), "bd-login")
                .aria_disabled(model.offline || s.browser_active)
                .on_select(move |s: &mut State| {
                    close_menu(s);
                    s.open_source_id(&id, None, false);
                }),
        );
    }
    if let Some(url) = share_url(book) {
        let (open, copy) = (url.clone(), url);
        menu = menu
            .separator()
            .item(
                menu_item(i.t("common.openInBrowser"), "bd-menu-browser").on_select_tx(
                    move |s: &mut State, tx: &mut Tx| {
                        close_menu(s);
                        let _ = tx.open_url(&open);
                    },
                ),
            )
            .item(
                menu_item(i.t("detail.copySourceUrl"), "bd-menu-copy-url").on_select_tx(
                    move |s: &mut State, tx: &mut Tx| {
                        close_menu(s);
                        tx.copy_then(copy.clone(), |s: &mut State, res, _| s.error = res.is_err());
                    },
                ),
            );
    }
    let overflow = menu.build(&theme.kit, layer);
    let mut actions = row().shrink().gap(6.).center_y();
    if let Some(url) = share_url(book) {
        let id = book.source_id.clone();
        let known = f.source.is_some();
        actions = actions.child(
            IconButton::new(&icons::GLOBE, i.t("detail.openInBrowserWindow"))
                .variant(IconButtonKind::Ghost)
                .key("bd-web")
                .build(c, move |s: &mut State, tx: &mut Tx| {
                    if known {
                        s.open_source_id(&id, Some(&url), false);
                    } else {
                        let _ = tx.open_url(&url);
                    }
                }),
        );
    }
    if !f.single_file {
        let label = if model.offline {
            i.t("detail.goOnlineToRefresh")
        } else if f.source.is_none() {
            f.source_name.clone()
        } else {
            i.t("detail.refreshFromSource")
        };
        actions = actions.child(
            IconButton::new(&icons::REFRESH_CW, label)
                .variant(IconButtonKind::Ghost)
                .key("bd-refresh")
                .disabled(model.offline || f.source.is_none() || f.refreshing)
                .build(c, |s: &mut State| s.send(Command::RefreshBook)),
        );
    }
    actions = actions.child(overflow);
    let sticky = s.book_detail.scroll_y
        > 20. + rune::memo::layout_size("bd-title").map_or(48., |size| size[1]);
    if sticky {
        // PageHeader owns the visible title; keep the scroll-revealed title addressable.
        actions = actions.child(el().key("bd-sticky-title").size(0., 0.));
    }
    PageHeader::new(if sticky {
        book.novel.title.clone()
    } else {
        String::new()
    })
    .key("bd-header")
    .leading(
        IconButton::new(&icons::ARROW_LEFT, i.t("common.back"))
            .variant(IconButtonKind::Ghost)
            .mirror_in_rtl(true)
            .key("bd-back")
            .build(c, |s: &mut State| s.send(Command::Back)),
    )
    .actions(actions)
    .build(c)
}

fn status_label(s: &State, status: &str) -> Option<String> {
    STATUSES
        .iter()
        .find(|(k, _)| *k == status)
        .filter(|(k, _)| *k != "UNKNOWN")
        .map(|(_, key)| s.i18n.t(key))
}

fn hero(s: &State, f: &Facts, theme: &Theme, layer: &mut Vec<El>) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let (book, model) = (f.book, f.model);
    let width = rune::memo::layout_size("content").map_or(960., |size| size[0]);
    let pixels = s
        .book_detail
        .covers
        .pixels(book.novel.thumbnail_url.as_deref());
    let face = book_cover_el(c, pixels, 134., 201., radius::SURFACE);
    let cover = if pixels.is_some() {
        Button::new(face.key("bd-cover-face"))
            .label(i.t("detail.viewFullCover"))
            .on_press(|s: &mut State| s.book_detail.lightbox = true)
            .build()
            .key("bd-cover")
    } else {
        face.key("bd-cover")
    };

    let mut info = col()
        .items_start()
        .key("bd-info")
        .grow(1.)
        .min_w(0.)
        .gap(4.)
        .child(
            text(book.novel.title.clone())
                .key("bd-title")
                .font(DISPLAY)
                .dir(Direction::Auto)
                .color(c.text_primary)
                .selectable(true)
                .wrap(),
        );
    if let Some(author) = book.novel.author.as_deref().filter(|a| !a.is_empty()) {
        info = info.child(
            text(author.to_owned())
                .key("bd-author")
                .font(BODY)
                .dir(Direction::Auto)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    let mut meta = row().gap(16.).flex_wrap().center_y();
    if let Some(label) = status_label(s, &book.novel.status) {
        meta = meta.child(
            text(label)
                .key("bd-status")
                .font(BODY)
                .color(c.text_secondary),
        );
    }
    meta = meta.child(if f.source_known {
        text(f.source_name.clone())
            .key("bd-source")
            .font(BODY)
            .color(c.text_secondary)
            .dir(Direction::Auto)
            .truncate()
    } else {
        Badge::new(f.source_name.clone())
            .tone(BadgeTone::Warn)
            .build(c)
            .key("bd-source")
    });
    info = info.child(meta);
    if f.legacy && !f.remote {
        info = info.child(
            row().mt(4.).child(
                ActionButton::Secondary
                    .sm()
                    .key("bd-legacy-again")
                    .build(c, i.t("bookLocker.again"), |s: &mut State| {
                        s.send(Command::RefreshBook)
                    })
                    .disabled(f.refreshing || model.offline || f.source.is_none()),
            ),
        );
    }
    if f.whole && book.source_original == Some(true) && f.locker.is_none() {
        info = info.child(file_line(s, f, theme, Some(FileStatus::KeptLocal), true));
    } else if let Some(status) = f.status
        && f.shows_file_line()
    {
        info = info.child(file_line(s, f, theme, Some(status), false));
    }
    let genres = unique_genres(&book.novel.genres);
    if !genres.is_empty() {
        let shown = if s.book_detail.genres_open {
            genres.len()
        } else {
            GENRE_LIMIT
        };
        let mut line = row()
            .key("bd-genres")
            .mt(4.)
            .gap(12.)
            .flex_wrap()
            .center_y();
        for g in genres.iter().take(shown) {
            line = line.child(text(g.clone()).font(META).color(c.text_secondary));
        }
        if genres.len() > GENRE_LIMIT {
            let label = if s.book_detail.genres_open {
                i.t("detail.showLess")
            } else {
                i.t_args(
                    "detail.moreGenres",
                    &[("count", &(genres.len() - GENRE_LIMIT).to_string())],
                )
            };
            line = line.child(
                Button::new(
                    el().key("bd-genres-toggle").child(
                        text(label.clone())
                            .font(TextStyle::new(12.5, 600.))
                            .color(c.accent),
                    ),
                )
                .label(label)
                .on_press(|s: &mut State| s.book_detail.genres_open = !s.book_detail.genres_open)
                .build(),
            );
        }
        info = info.child(line);
    }
    info = info
        .child(el().grow(1.).min_h(8.))
        .child(actions(s, f, theme, layer));
    if width < 640. {
        col()
            .key("bd-hero")
            .w_full()
            .gap(16.)
            .items_start()
            .child(cover)
            .child(info.w_full())
    } else {
        row()
            .key("bd-hero")
            .w_full()
            .gap(24.)
            .items_start()
            .child(cover)
            .child(info)
    }
}

fn unique_genres(raw: &[String]) -> Vec<String> {
    let mut seen = HashSet::new();
    raw.iter()
        .map(|g| g.trim().to_owned())
        .filter(|g| !g.is_empty() && seen.insert(g.to_lowercase()))
        .collect()
}

/// The Book Locker row: where this book's file is, what failed, and the one action that helps.
fn file_line(
    s: &State,
    f: &Facts,
    theme: &Theme,
    status: Option<FileStatus>,
    no_account: bool,
) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let offline = f.model.offline;
    if !no_account && let Some(pause) = f.pause() {
        let (title, body) = pause_keys(pause);
        let mut line = col()
            .key("bd-file-pause")
            .role("status")
            .mt(6.)
            .gap(2.)
            .child(
                row()
                    .gap(6.)
                    .center_y()
                    .child(icon(&icons::ALERT, 14.).color(c.danger))
                    .child(
                        text(i.t(title))
                            .font(TextStyle::new(12.5, 600.))
                            .color(c.danger),
                    ),
            );
        if let Some(body) = body {
            line = line.child(muted(c, i.t(body)).wrap());
        }
        return line.child(row().mt(4.).child(
            ActionButton::Secondary.sm().key("bd-file-manage").build(
                c,
                i.t("cloud.manage"),
                |_: &mut State, tx: &mut Tx| {
                    let _ = tx.open_url("https://cloud.grimoireapp.org");
                },
            ),
        ));
    }
    let Some(status) = status else {
        return el();
    };
    let Some(key) = status_key(status) else {
        return el();
    };
    let failed = matches!(status, FileStatus::Failed { .. });
    let busy = matches!(
        status,
        FileStatus::Uploading | FileStatus::Downloading | FileStatus::Deleting
    );
    let tone = if failed { c.danger } else { c.text_secondary };
    let lead = match status {
        FileStatus::KeptLocal => Some(&icons::MONITOR),
        FileStatus::Saved | FileStatus::CloudOnly => Some(&icons::CLOUD),
        _ => None,
    };
    let mut line = row()
        .key("bd-file-line")
        .role("status")
        .mt(6.)
        .gap(8.)
        .flex_wrap()
        .center_y();
    let mut label = row().gap(6.).center_y();
    if let Some(glyph) = lead {
        label = label.child(icon(glyph, 16.).color(tone));
    }
    line = line.child(label.child(text(i.t(key)).key("bd-file-text").font(META).color(tone)));
    if busy {
        line = line.child(
            el().w(112.).child(
                ProgressBar::indeterminate()
                    .height(4.)
                    .label(i.t(key))
                    .build(c),
            ),
        );
    }
    let action = if no_account { None } else { f.file_action() };
    if let Some(action) = action {
        let hash = f
            .file
            .and_then(|x| x.cloud_hash.clone())
            .unwrap_or_default();
        let label = match action {
            FileAction::Delete => i.t("bookLocker.delete"),
            FileAction::Download if failed => i.t("bookLocker.retry"),
            FileAction::Download => i.t("bookLocker.download"),
            FileAction::UploadAgain if failed => i.t("bookLocker.retry"),
            FileAction::UploadAgain => i.t("bookLocker.upload"),
        };
        line = line.child(
            ActionButton::Secondary
                .sm()
                .key("bd-file-action")
                .build(c, label, move |s: &mut State| match action {
                    FileAction::Delete => {
                        s.book_detail.dialog =
                            ident(s).map(|book| BookDialog::DeleteCloud(book, hash.clone()))
                    }
                    FileAction::Download => {
                        locker_request(s, "bookLockerDownload", None, false, "")
                    }
                    FileAction::UploadAgain => {
                        locker_request(s, "bookLockerUploadAgain", None, false, "")
                    }
                })
                .disabled(offline),
        );
    }
    line
}

fn actions(s: &State, f: &Facts, theme: &Theme, layer: &mut Vec<El>) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let (book, model) = (f.book, f.model);
    let mut line = row().key("bd-actions").gap(8.).flex_wrap().center_y();
    if let Some(primary) = f.primary() {
        let label = f.primary_label(s);
        line = line.child(
            ActionButton::Primary
                .lg()
                .key("bd-primary")
                .build(c, label, move |s: &mut State| match primary {
                    Primary::Restore => locker_request(s, "bookLockerDownload", None, true, ""),
                    Primary::ShowQueue => s.send(Command::ShowDownloads),
                    Primary::DownloadEpub => s.send(Command::RefreshBook),
                    Primary::Read => {
                        let target = s
                            .startup
                            .state
                            .as_ref()
                            .and_then(|m| m.book.as_ref())
                            .and_then(|b| b.continue_chapter_url.clone());
                        if let Some(chapter_url) = target {
                            s.send(Command::ReadFromContinue {
                                chapter_url,
                                from_continue: true,
                            });
                        }
                    }
                })
                .disabled(!f.primary_enabled()),
        );
    }
    if let Some(waiting) = book
        .chapter_listing
        .as_ref()
        .and_then(|l| l.waiting.as_deref())
    {
        line = line.child(
            text(i.t_args(waiting, &[("source", &f.source_name)]))
                .font(META)
                .color(c.text_secondary)
                .wrap(),
        );
    }
    // Library: category menu while saved, one tap to add otherwise.
    if book.favorite {
        let mut menu = Menu::new("bd-library-menu")
            .label(i.t("detail.inLibrary"))
            .trigger(
                ActionButton::Secondary
                    .lg()
                    .trailing_icon(&icons::CHEVRON_DOWN)
                    .key("bd-library")
                    .build(c, i.t("detail.inLibrary"), |s: &mut State| {
                        s.book_detail.menu = Some(BookMenu::Library)
                    }),
            )
            .open(s.book_detail.menu == Some(BookMenu::Library))
            .on_close(close_menu);
        if !model.categories.is_empty() {
            menu = menu.group_label(i.t("detail.category")).item(
                menu_item(i.t("detail.uncategorized"), "bd-cat-none")
                    .radio(book.category_id.is_none())
                    .on_select(|s: &mut State| {
                        close_menu(s);
                        book_cmd(s, |a, b| Command::SetBookCategory {
                            source_id: a,
                            novel_url: b,
                            category_id: None,
                        })
                    }),
            );
            for cat in &model.categories {
                let id = cat.id;
                menu = menu.item(
                    menu_item(cat.name.clone(), &format!("bd-cat-{id}"))
                        .radio(book.category_id == Some(id))
                        .on_select(move |s: &mut State| {
                            close_menu(s);
                            book_cmd(s, |a, b| Command::SetBookCategory {
                                source_id: a,
                                novel_url: b,
                                category_id: Some(id),
                            })
                        }),
                );
            }
            menu = menu.separator();
        }
        menu = menu.item(
            menu_item(i.t("library.removeFromLibrary"), "bd-remove")
                .danger(true)
                .on_select(|s: &mut State| {
                    close_menu(s);
                    s.book_detail.dialog = Some(BookDialog::RemoveImported);
                }),
        );
        line = line.child(menu.build(&theme.kit, layer));
    } else {
        line = line.child(ActionButton::Secondary.lg().key("bd-add").build(
            c,
            i.t("detail.addToLibrary"),
            |s: &mut State| s.send(Command::Favorite),
        ));
    }
    if book.favorite && !f.single_file {
        let alerts_on =
            book.alerts.notify || book.alerts.notify_locked || book.alerts.auto_download;
        let alerts_open = s.book_detail.alerts_open;
        let bell = IconButton::new(&icons::BELL, i.t("alerts.title"))
            .variant(if alerts_on {
                IconButtonKind::Control
            } else {
                IconButtonKind::Secondary
            })
            .size(ActionSize::Lg)
            .tooltip(i.t("alerts.title"))
            .key("bd-alerts")
            .build(c, |s: &mut State| {
                s.book_detail.alerts_open = !s.book_detail.alerts_open;
            });
        let mut trigger = row().gap(0.).center_y().child(bell);
        if !alerts_open {
            // The three switch rows only mount while the popover is open; keep their keys
            // addressable from the closed trigger so the bell remains one stable control.
            for index in 0..3 {
                trigger = trigger.child(el().key(format!("bd-alerts-{index}")).size(0., 0.));
            }
        }
        let mut rows = col().gap(2.).child(
            text(i.t("alerts.title"))
                .font(TITLE)
                .color(c.text_primary)
                .mb(4.),
        );
        for (index, key, on, hint) in [
            (0, "alerts.notify", book.alerts.notify, None),
            (
                1,
                "alerts.notifyLocked",
                book.alerts.notify_locked,
                Some("alerts.notifyLockedHint"),
            ),
            (2, "alerts.autoDownload", book.alerts.auto_download, None),
        ] {
            let mut labels = col()
                .grow(1.)
                .min_w(0.)
                .gap(1.)
                .child(text(i.t(key)).font(BODY).color(c.text_primary));
            if let Some(hint) = hint {
                labels = labels.child(text(i.t(hint)).font(META).color(c.text_secondary).wrap());
            }
            rows = rows.child(
                row()
                    .key(format!("bd-alerts-{index}"))
                    .w_full()
                    .min_h(36.)
                    .gap(10.)
                    .center_y()
                    .child(labels)
                    .child(Switch::new(on).build(c, i.t(key), move |s: &mut State| {
                        book_cmd(s, |a, b| Command::SetNewChapterAlerts {
                            source_id: a,
                            novel_url: b,
                            notify: (index == 0).then_some(!on),
                            notify_locked: (index == 1).then_some(!on),
                            auto_download: (index == 2).then_some(!on),
                        })
                    })),
            );
        }
        line = line.child(
            Popover::new("bd-alerts-popover")
                .trigger(trigger)
                .open(alerts_open)
                .placement(Placement::BottomStart)
                .padding(12.)
                .width(300.)
                .on_close(|s: &mut State| s.book_detail.alerts_open = false)
                .focus_return_key("bd-alerts")
                .child(rows)
                .build(&theme.kit, layer),
        );
    }
    // Rate: ten points, one tap each.
    let rating = book.user_rating;
    let trigger = ActionButton::Secondary
        .lg()
        .leading_icon(if rating.is_some() {
            &icons::STAR_FILLED
        } else {
            &icons::STAR
        })
        .key("bd-rate")
        .build(
            c,
            rating.map_or_else(|| i.t("detail.rate"), |r| format!("{r}/10")),
            |s: &mut State| s.book_detail.rating_open = !s.book_detail.rating_open,
        );
    let mut grid = row().w(212.).gap(6.).flex_wrap();
    for score in 1..=10i64 {
        let on = rating == Some(score);
        grid = grid.child(
            Button::new(
                el().key(format!("bd-rate-{score}"))
                    .size(36., 32.)
                    .center()
                    .radius(radius::CONTROL)
                    .fill(if on {
                        c.premium_gold_soft
                    } else {
                        c.bg_surface
                    })
                    .hover_fill(c.bg_surface_hover)
                    .focus_ring(2., 1., c.focus_ring)
                    .child(text(score.to_string()).font(META).color(if on {
                        c.premium_gold
                    } else {
                        c.text_primary
                    })),
            )
            .label(score.to_string())
            .pressed(on)
            .on_press(move |s: &mut State| {
                s.book_detail.rating_open = false;
                book_cmd(s, |a, b| Command::SetBookRating {
                    source_id: a,
                    novel_url: b,
                    rating: Some(score),
                })
            })
            .build(),
        );
    }
    let mut head = row().w_full().center_y().child(
        text(i.t("detail.yourRating"))
            .font(TextStyle::new(12.5, 650.))
            .color(c.text_primary)
            .grow(1.),
    );
    if rating.is_some() {
        head = head.child(ActionButton::Ghost.sm().key("bd-rate-clear").build(
            c,
            i.t("common.clear"),
            |s: &mut State| {
                s.book_detail.rating_open = false;
                book_cmd(s, |a, b| Command::SetBookRating {
                    source_id: a,
                    novel_url: b,
                    rating: None,
                })
            },
        ));
    }
    line.child(
        Popover::new("bd-rate-popover")
            .trigger(trigger)
            .open(s.book_detail.rating_open)
            .placement(Placement::BottomStart)
            .padding(12.)
            .on_close(|s: &mut State| s.book_detail.rating_open = false)
            .focus_return_key("bd-rate")
            .child(
                col()
                    .gap(8.)
                    .child(head)
                    .child(grid)
                    .on_mount(move |_: &mut State, tx: &mut Tx| {
                        tx.focus(format!("bd-rate-{}", rating.unwrap_or(1)), true)
                    })
                    .on_focus_within_change(|s: &mut State, inside, _| {
                        if !inside {
                            s.book_detail.rating_open = false;
                        }
                    }),
            )
            .build(&theme.kit, layer),
    )
}

fn remove_from_library(s: &mut State) {
    if let Some((source_id, novel_url)) = ident(s) {
        s.send(Command::RemoveFromLibrary {
            books: vec![NovelRef {
                source_id,
                novel_url,
            }],
        });
    }
}

fn description_block(s: &State, text_value: &str, c: &Colors) -> El {
    let i = &s.i18n;
    let open = s.book_detail.description_open;
    let clamped = text_value.chars().count() > 260 || text_value.matches('\n').count() >= 3;
    let mut body = text(text_value.to_owned())
        .key("bd-description")
        .font(BODY)
        .dir(Direction::Auto)
        .color(c.text_secondary)
        .selectable(true)
        .wrap();
    if !open {
        body = body.max_lines(3);
    }
    let mut block = col().mt(20.).gap(4.).w_full().child(body);
    if clamped || open {
        let label = i.t(if open {
            "detail.showLess"
        } else {
            "detail.readMore"
        });
        block = block.child(
            Button::new(
                el().key("bd-description-toggle").self_start().child(
                    text(label.clone())
                        .font(TextStyle::new(13., 600.))
                        .color(c.accent),
                ),
            )
            .label(label)
            .expanded(open)
            .on_press(|s: &mut State| {
                s.book_detail.description_open = !s.book_detail.description_open
            })
            .build(),
        );
    }
    block
}

/// A one-line bar, collapsed by default, whose open state is remembered across books.
fn novel_updates(s: &State, model: &ReaderState, book: &SavedBook, theme: &Theme) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let open = s.book_detail.novel_updates_open;
    let nu = model.novel_updates.as_ref();
    let link = nu.and_then(|n| {
        n.links
            .iter()
            .find(|l| l.source_id == book.source_id && l.novel_url == book.novel_url)
    });
    let info = nu
        .and_then(|n| n.book.as_ref())
        .filter(|b| b.source_id == book.source_id && b.novel_url == book.novel_url);
    let series = info.and_then(|b| b.series.as_ref());
    let line = match info.map(|b| b.status) {
        Some(NuMatchStatus::Loading) => i.t("nu.loadingFrom"),
        Some(NuMatchStatus::Matched) => i.t_args(
            "nu.linkedTo",
            &[("title", series.map_or("", |x| x.title.as_str()))],
        ),
        Some(NuMatchStatus::Ambiguous) => i.t("nu.multipleMatches"),
        Some(NuMatchStatus::NotFound) => i.t("nu.noMatch"),
        Some(NuMatchStatus::Error) => info.and_then(|b| b.error.clone()).unwrap_or_default(),
        None if link.is_some() => i.t_args(
            "nu.linkedTo",
            &[("title", link.and_then(|l| l.title.as_deref()).unwrap_or(""))],
        ),
        None => i.t("nu.notLinked"),
    };
    let title = book.novel.title.clone();
    let mut bar = row()
        .key("bd-nu")
        .w_full()
        .min_h(36.)
        .mt(20.)
        .gap(8.)
        .center_y()
        .child(
            Button::new(
                row()
                    .key("bd-nu-toggle")
                    .grow(1.)
                    .min_w(0.)
                    .h(36.)
                    .gap(8.)
                    .px(8.)
                    .center_y()
                    .radius(radius::CONTROL)
                    .hover_fill(c.row_hover)
                    .focus_ring(2., 1., c.accent)
                    .child(
                        icon(
                            if open {
                                &icons::CHEVRON_DOWN
                            } else {
                                &icons::CHEVRON_RIGHT
                            },
                            14.,
                        )
                        .mirror_in_rtl()
                        .color(c.text_muted),
                    )
                    .child(text(i.t("nu.title")).font(TITLE).color(c.text_primary))
                    .child(if open {
                        el()
                    } else {
                        text(line.clone())
                            .font(BODY)
                            .color(c.text_secondary)
                            .truncate()
                            .grow(1.)
                    }),
            )
            .label(i.t("nu.title"))
            .expanded(open)
            .on_press(|s: &mut State| {
                s.book_detail.novel_updates_open = !s.book_detail.novel_updates_open
            })
            .build(),
        );
    if info.is_none() || matches!(info.map(|b| b.status), Some(NuMatchStatus::Error)) {
        let load_title = title.clone();
        let can_load = !(model.offline || title.trim().is_empty());
        bar = bar.child(
            ActionButton::Ghost
                .sm()
                .key("bd-nu-load")
                .build(c, i.t("nu.load"), move |s: &mut State| {
                    book_cmd(s, |a, b| Command::NuLoadBook {
                        source_id: a,
                        novel_url: b,
                        title: load_title.clone(),
                    })
                })
                .disabled(!can_load),
        );
    }
    let mut section = col().w_full().child(bar);
    if open {
        let mut body = col().key("bd-nu-body").px(8.).pb(8.).gap(4.);
        body = body.child(muted(c, line).wrap());
        if let Some(link) = link {
            body = body.child(super::novel_updates::link(
                theme,
                book.into(),
                &link.slug,
                "",
                i.t("nu.unlink"),
                true,
            ));
        }
        let search = |s: &mut State, _: &mut Tx| {
            let query = s.nu_link.text.trim().to_owned();
            if !query.is_empty() {
                s.send(Command::NuSearchForLink { query });
            }
        };
        body = body.child(
            row()
                .gap(8.)
                .child(
                    grimoire_theme::components::SearchInput::field(
                        &s.nu_link,
                        &i.t("nu.seriesTitle"),
                    )
                    .on_edit(|s: &mut State| &mut s.nu_link)
                    .on_submit(search)
                    .build(&theme.kit)
                    .min_w(0.)
                    .grow(1.),
                )
                .child(
                    ActionButton::Secondary
                        .build(c, i.t("nu.linkManually"), search)
                        .disabled(model.offline),
                ),
        );
        if let Some(n) = nu {
            let candidates = if !s.nu_link.text.trim().is_empty()
                && n.link_search.query == s.nu_link.text.trim()
            {
                if let Some(error) = &n.link_search.error {
                    body = body.child(muted(c, error.clone()).wrap());
                }
                &n.link_search.results[..]
            } else {
                info.map(|b| b.candidates.as_slice()).unwrap_or_default()
            };
            for candidate in candidates {
                body = body.child(super::novel_updates::link(
                    theme,
                    book.into(),
                    &candidate.slug,
                    &candidate.title,
                    candidate.title.clone(),
                    false,
                ));
            }
        }
        if let Some(sr) = series {
            let mut facts = Vec::new();
            if let Some(r) = sr.rating {
                facts.push(i.t_args("nu.ratingLabel", &[("rating", &format!("{r:.1}"))]));
            }
            if let Some(st) = &sr.status {
                facts.push(st.clone());
            }
            if !sr.authors.is_empty() {
                facts.push(sr.authors.join(", "));
            }
            if !facts.is_empty() {
                body = body.child(row().flex_wrap().gap(10.).children(facts.into_iter().map(
                    |fact| {
                        text(fact)
                            .font(META)
                            .dir(Direction::Auto)
                            .color(c.text_secondary)
                    },
                )));
            }
            if !sr.genres.is_empty() {
                body = body.child(muted(c, sr.genres.join(", ")).wrap());
            }
            let slug = sr.slug.clone();
            body = body.child(
                ActionButton::Secondary
                    .build(c, i.t("nu.openSeries"), move |s: &mut State| {
                        s.send(Command::NuOpenSeries { slug: slug.clone() })
                    })
                    .disabled(model.offline),
            );
            let url = sr.url.clone();
            body = body.child(row().mt(4.).child(
                ActionButton::Ghost.sm().key("bd-nu-site").build(
                    c,
                    i.t("nu.openOnSite"),
                    move |_: &mut State, tx: &mut Tx| {
                        let _ = tx.open_url(&url);
                    },
                ),
            ));
        }
        section = section.child(body);
    }
    section
}

// ---------------------------------------------------------------- chapters

fn split_sort(sort: ChapterSort) -> (bool, bool) {
    // (by date, ascending)
    match sort {
        ChapterSort::NumberAsc => (false, true),
        ChapterSort::NumberDesc => (false, false),
        ChapterSort::DateAsc => (true, true),
        ChapterSort::DateDesc => (true, false),
    }
}
fn join_sort(by_date: bool, ascending: bool) -> ChapterSort {
    match (by_date, ascending) {
        (false, true) => ChapterSort::NumberAsc,
        (false, false) => ChapterSort::NumberDesc,
        (true, true) => ChapterSort::DateAsc,
        (true, false) => ChapterSort::DateDesc,
    }
}
fn set_sort(s: &mut State, change: impl FnOnce(bool, bool) -> (bool, bool)) {
    close_menu(s);
    let Some(current) = s
        .startup
        .state
        .as_ref()
        .and_then(|m| m.book.as_ref())
        .map(|b| b.chapter_sort_order)
    else {
        return;
    };
    let (d, a) = split_sort(current);
    let (d, a) = change(d, a);
    book_cmd(s, |source_id, novel_url| Command::SetBookChapterSort {
        source_id,
        novel_url,
        sort: join_sort(d, a),
    });
}

/// What an empty chapter list offers: a label, a key, whether it is the main action, and what it does.
type EmptyAction = Box<dyn Fn(&mut State, &mut Tx)>;

fn chapters_section(
    s: &State,
    model: &ReaderState,
    f: &Facts,
    theme: &Theme,
    layer: &mut Vec<El>,
) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let (book, ui) = (f.book, &s.book_detail);
    if f.summary_only() {
        // The file is not on this device: no chapter count, no list, none of the list's tools.
        let mut items = row()
            .key("bd-chapter-summary")
            .w_full()
            .gap(16.)
            .flex_wrap()
            .mt(24.);
        let mut any = false;
        if let Some(read) = f.file.and_then(|x| x.read).filter(|r| *r > 0) {
            items = items.child(
                text(i.t_args("migrate.readCount", &[("count", &read.to_string())]))
                    .font(BODY)
                    .color(c.text_secondary),
            );
            any = true;
        }
        if let Some(number) = f.file.and_then(|x| x.chapter).filter(|&n| n > 0) {
            items = items.child(
                text(i.t_args("bookLocker.chapter", &[("number", &number.to_string())]))
                    .font(BODY)
                    .color(c.text_secondary),
            );
            any = true;
        }
        return if any {
            items
        } else {
            el().key("bd-chapter-summary").h(0.)
        };
    }
    let mut head = row()
        .key("bd-chapters-head")
        .w_full()
        .min_h(44.)
        .mt(24.)
        .gap(8.)
        .center_y()
        .flex_wrap()
        .child(
            text(i.t("detail.chapters"))
                .key("bd-chapters-heading")
                .role("heading")
                .font(TITLE)
                .color(c.text_primary)
                .grow(1.),
        );
    if f.list_empty.is_none() {
        let mut filters = vec![
            (Filter::All, i.t("detail.filterAll"), book.total_chapters),
            (
                Filter::Unread,
                i.t("detail.filterUnread"),
                book.unread_count,
            ),
        ];
        if !f.single_file {
            filters.push((
                Filter::Downloaded,
                i.t("detail.filterDownloaded"),
                book.downloaded_count,
            ));
        }
        if book.locked_count > 0 {
            filters.push((
                Filter::Locked,
                i.t("detail.filterLocked"),
                book.locked_count,
            ));
        }
        let ids: Vec<Filter> = filters.iter().map(|(id, _, _)| *id).collect();
        let selected = ids.iter().position(|id| *id == ui.filter);
        let labels: Vec<String> = filters
            .iter()
            .map(|(_, label, count)| format!("{label} {count}"))
            .collect();
        let tabs = SegmentedTabs::new(&labels, selected)
            .key("bd-filters")
            .build(c, move |s: &mut State, index| {
                if let Some(id) = ids.get(index) {
                    s.book_detail.filter = *id;
                }
            });
        head = head.child(tabs);
        head = head.child(
            SearchInput::field(&ui.query, &i.t("detail.filterChapters"))
                .width(Some(196.))
                .on_edit(|s: &mut State| &mut s.book_detail.query)
                .build(&theme.kit)
                .key("bd-chapter-search"),
        );
        let (by_date, ascending) = split_sort(book.chapter_sort_order);
        let sort_label = i.t(if by_date {
            "detail.sortDate"
        } else {
            "detail.sortNumber"
        });
        let sort_hint = format!(
            "{}: {}, {}",
            i.t("detail.sortChapters"),
            sort_label,
            i.t(if ascending {
                "library.ascending"
            } else {
                "library.descending"
            })
        );
        let sort_menu = Menu::new("bd-sort-menu")
            .label(i.t("detail.sortChapters"))
            .trigger(
                ActionButton::Control
                    .md()
                    .leading_icon(if ascending {
                        &icons::SORT_UP
                    } else {
                        &icons::SORT_DOWN
                    })
                    .trailing_icon(&icons::CHEVRON_DOWN)
                    .key("bd-sort")
                    .build(c, sort_label, |s: &mut State| {
                        s.book_detail.menu = Some(BookMenu::Sort)
                    })
                    .label(sort_hint),
            )
            .open(ui.menu == Some(BookMenu::Sort))
            .on_close(close_menu)
            .group_label(i.t("detail.sortChapters"))
            .item(
                menu_item(i.t("detail.sortNumber"), "bd-sort-number")
                    .radio(!by_date)
                    .on_select(|s: &mut State| set_sort(s, |_, a| (false, a))),
            )
            .item(
                menu_item(i.t("detail.sortDate"), "bd-sort-date")
                    .radio(by_date)
                    .on_select(|s: &mut State| set_sort(s, |_, a| (true, a))),
            )
            .separator()
            .item(
                menu_item(i.t("library.ascending"), "bd-sort-asc")
                    .radio(ascending)
                    .on_select(|s: &mut State| set_sort(s, |d, _| (d, true))),
            )
            .item(
                menu_item(i.t("library.descending"), "bd-sort-desc")
                    .radio(!ascending)
                    .on_select(|s: &mut State| set_sort(s, |d, _| (d, false))),
            )
            .build(&theme.kit, layer);
        head = head
            .child(sort_menu)
            .child(bulk_menu(s, model, f, theme, layer));
    }
    let mut section = col().key("bd-chapters").w_full().child(head);
    if let Some(empty) = &f.list_empty {
        return section.child(empty_state(s, f, empty, theme));
    }
    let Some(display) = ui.display(model) else {
        return section;
    };
    if display.order.is_empty() {
        let searching = !ui.query.text.trim().is_empty();
        return section.child(
            EmptyState::new(&icons::SEARCH_X, c, i.t("detail.noMatchingChapters"))
                .actions(ActionButton::Primary.md().key("bd-clear-filter").build(
                    c,
                    i.t(if searching {
                        "common.clearSearch"
                    } else {
                        "common.clearFilters"
                    }),
                    move |s: &mut State| {
                        if searching {
                            s.book_detail.query = TextEdit::new("");
                        } else {
                            s.book_detail.filter = Filter::All;
                        }
                    },
                ))
                .build(c)
                .key("bd-no-match"),
        );
    }
    let colors = *c;
    let compact = rune::memo::layout_size("content").map_or(960., |size| size[0]) < 700.;
    section = section.child(col().key("bd-rows").w_full().virtual_rows(
        display.order.len(),
        CHAPTER_ROW,
        |s: &State, n| {
            let key = row_chapter(s, n)
                .map_or_else(|| format!("row-{n}"), |(ch, _)| format!("ch-{}", ch.url));
            key.into()
        },
        move |s: &State, n| {
            col()
                .w_full()
                .focus_within_ring(2., 1., colors.focus_ring)
                .child(chapter_row(s, n, &colors, compact))
        },
    ));
    section
}

fn row_chapter(s: &State, n: usize) -> Option<(&Chapter, Option<f64>)> {
    let model = s.startup.state.as_deref()?;
    let display = s.book_detail.display(model)?;
    let idx = *display.order.get(n)? as usize;
    let ch = model.book.as_ref()?.chapters.as_ref()?.get(idx)?;
    Some((ch, display.numbers.get(idx).copied().flatten()))
}

/// "Chapter 12: The Gate" is "The Gate" beside the 12 already shown.
pub fn chapter_title(name: &str, number: Option<f64>) -> String {
    let Some(number) = number else {
        return name.to_owned();
    };
    let t = name.trim();
    let lower = t.to_lowercase();
    let mut rest = t;
    for word in ["chapter", "chap", "ch"] {
        if lower.starts_with(word) {
            rest = t[word.len()..].trim_start_matches('.').trim_start();
            break;
        }
    }
    let digits: String = rest
        .chars()
        .take_while(|c| c.is_ascii_digit() || *c == '.')
        .collect();
    let after = rest[digits.len()..].trim_start();
    let Ok(written) = digits.trim_end_matches('.').parse::<f64>() else {
        return name.to_owned();
    };
    let tail = after
        .strip_prefix(':')
        .or_else(|| after.strip_prefix('-'))
        .or_else(|| after.strip_prefix('–'))
        .or_else(|| after.strip_prefix('—'))
        .map(str::trim_start)
        .filter(|r| !r.is_empty());
    match tail {
        Some(r) if (written - number).abs() < 1e-3 => r.to_owned(),
        _ => name.to_owned(),
    }
}

fn civil_parts(ms: i64) -> (i64, i64, i64) {
    let days = ms.div_euclid(86_400_000);
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    (y, m, d)
}

/// A chapter's upload date in the reader's locale, never a bare ISO date.
pub fn date_label(i: &grimoire_i18n::I18n, ms: i64) -> String {
    let (y, m, d) = civil_parts(ms);
    if i.locale() == "en" {
        let month = [
            "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
        ][(m - 1).clamp(0, 11) as usize];
        format!("{month} {d}, {y}")
    } else {
        format!("{d:02}/{m:02}/{y}")
    }
}

fn chapter_row(s: &State, n: usize, c: &Colors, compact: bool) -> El {
    let Some((ch, number)) = row_chapter(s, n) else {
        return el().h(CHAPTER_ROW);
    };
    let i = &s.i18n;
    let model = s
        .startup
        .state
        .as_deref()
        .expect("a row exists only with a model");
    let book = model.book.as_ref().expect("a row exists only with a book");
    let single = book.source_id == "0" || book.source_original == Some(true);
    let downloaded = ch.downloaded.unwrap_or(false);
    let read = ch.read.unwrap_or(false);
    let readable = !ch.locked && (!model.offline || downloaded);
    let current = book.started && book.resume_chapter_url.as_deref() == Some(ch.url.as_str());
    let selecting = s.book_detail.selecting;
    let selected = s.book_detail.selected.contains(&ch.url);
    let highlight = s.book_detail.highlight.as_ref() == Some(&ch.url);
    let url = ch.url.clone();
    let name = chapter_title(&ch.name, number);
    let percent = (!read && !ch.locked)
        .then_some(ch.progress)
        .flatten()
        .map(|p| {
            if p <= 1. {
                (p * 100.).round()
            } else {
                p.round()
            }
        })
        .filter(|p| *p > 0. && *p < 100.);

    let number_label = number.map(format_number).unwrap_or_else(|| "—".to_owned());
    let mut row = ListRow::new(name.clone())
        .key(format!("bd-ch-{}", ch.url))
        .height(CHAPTER_ROW)
        .divider(true)
        .selected(selected || current || highlight)
        .leading(
            el().w(if compact { 30. } else { 42. }).child(
                text(number_label)
                    .font(META)
                    .color(c.text_muted)
                    .align(rune::Align::End),
            ),
        );
    if ch.withheld {
        let label = i.t(if ch.locked {
            "settings.unavailable"
        } else {
            "review.device"
        });
        row = row.trailing(
            Badge::new(label)
                .tone(if ch.locked {
                    BadgeTone::Neutral
                } else {
                    BadgeTone::Warn
                })
                .build(c),
        );
    }
    if !compact {
        row = row.trailing(fixed_col(
            46.,
            percent.map(|p| text(format!("{p:.0}%")).font(META).color(c.accent)),
        ));
        row = row.trailing(fixed_col(
            96.,
            (ch.upload_date > 0).then(|| {
                text(date_label(i, ch.upload_date))
                    .font(META)
                    .color(c.text_muted)
            }),
        ));
    }
    let state_slot = if ch.locked {
        Some(icon(&icons::LOCK, 14.).color(c.text_muted).a11y_hidden())
    } else if selecting {
        Some(
            el().size(18., 18.)
                .radius(4.)
                .center()
                .fill(if selected {
                    c.accent
                } else {
                    c.bg_surface_hover
                })
                .children(selected.then(|| icon(&icons::CHECK, 13.).color(c.accent_fg))),
        )
    } else {
        None
    };
    row = row.trailing(fixed_col(if compact { 22. } else { 28. }, state_slot));

    let slot = |child: Option<El>| {
        if let Some(child) = child {
            child
        } else {
            el().size(28., 28.)
        }
    };
    if !selecting && !ch.locked {
        let mark = url.clone();
        row = row.action(slot(Some(
            IconButton::new(
                if read { &icons::EYE_OFF } else { &icons::EYE },
                i.t(if read {
                    "detail.markUnread"
                } else {
                    "detail.markRead"
                }),
            )
            .variant(IconButtonKind::Ghost)
            .size(ActionSize::Sm)
            .key(format!("bd-ch-read-{}", ch.url))
            .build(c, move |s: &mut State| {
                s.send(Command::MarkChaptersRead {
                    chapter_urls: vec![mark.clone()],
                    read: !read,
                })
            }),
        )));
        if !single {
            let target = url.clone();
            let queued = matches!(
                ch.queue_status,
                Some(ChapterQueueStatus::Queued | ChapterQueueStatus::Downloading)
            );
            let failed = ch.queue_status == Some(ChapterQueueStatus::Failed);
            let downloading = ch.queue_status == Some(ChapterQueueStatus::Downloading);
            let (glyph, label, enabled, kind) = if downloaded {
                (
                    &icons::CHECK,
                    i.t("detail.savedOfflineDelete"),
                    true,
                    IconButtonKind::Ghost,
                )
            } else if downloading {
                (
                    &icons::LOADER,
                    i.t("detail.downloading"),
                    false,
                    IconButtonKind::Ghost,
                )
            } else if queued {
                (
                    &icons::DOWNLOADS,
                    i.t("detail.queued"),
                    false,
                    IconButtonKind::Ghost,
                )
            } else if failed {
                (
                    &icons::ALERT_CIRCLE,
                    i.t("detail.downloadFailedRetry"),
                    !model.offline,
                    IconButtonKind::Danger,
                )
            } else {
                (
                    &icons::DOWNLOADS,
                    i.t("detail.downloadChapter"),
                    !model.offline,
                    IconButtonKind::Ghost,
                )
            };
            row = row.action(slot(Some(
                IconButton::new(glyph, label)
                    .variant(kind)
                    .size(ActionSize::Sm)
                    .key(format!("bd-ch-dl-{}", ch.url))
                    .disabled(!enabled)
                    .build(c, move |s: &mut State| {
                        if downloaded {
                            s.book_detail.dialog =
                                Some(BookDialog::DeleteChapters(vec![target.clone()], false));
                        } else {
                            s.send(Command::DownloadChapters {
                                chapter_urls: vec![target.clone()],
                            });
                        }
                    }),
            )));
        } else {
            row = row.action(slot(None));
        }
        let more_url = url.clone();
        row = row.action(slot(Some(
            IconButton::new(
                &icons::MORE,
                format!("{}: {}", i.t("detail.moreActions"), ch.name),
            )
            .variant(IconButtonKind::Ghost)
            .size(ActionSize::Sm)
            .key(format!("bd-ch-more-{}", ch.url))
            .build(c, move |s: &mut State, tx: &mut Tx| {
                let point = tx
                    .press_point()
                    .map(|p| p.window())
                    .unwrap_or(rune::PointerPress { x: 320., y: 160. });
                s.book_detail.chapter_menu = Some((more_url.clone(), point));
            }),
        )));
    } else {
        row = row.action(slot(None)).action(slot(None)).action(slot(None));
    }
    let open_url = url.clone();
    let locked = ch.locked;
    let built = row.build_button(c, move |s: &mut State, tx: &mut Tx| {
        if s.book_detail.selecting || tx.mods().shift {
            select_chapter(s, &open_url, tx.mods().shift);
        } else if !locked && readable {
            s.send(Command::Read {
                chapter_url: open_url.clone(),
            });
        }
    });
    let mut line = built.h(CHAPTER_ROW).clip_rounded(0.);
    if !ch.locked {
        let target = url.clone();
        line = line.on_secondary_press(move |s: &mut State, point, _| {
            s.book_detail.chapter_menu = Some((target.clone(), point));
        });
    }
    if ch.locked {
        line = line.opacity(0.55);
    }
    line
}

fn fixed_col(width: f32, content: Option<El>) -> El {
    let mut col_el = row().w(width).justify_end().center_y();
    if let Some(content) = content {
        col_el = col_el.child(content);
    }
    col_el
}

// Anchor by chapter URL so sorting and filtering cannot retarget a Shift click.
fn select_chapter(s: &mut State, url: &str, shift: bool) {
    let Some(model) = s.startup.state.as_deref() else {
        return;
    };
    let ui = &mut s.book_detail;
    let Some(display) = ui.display(model) else {
        return;
    };
    let list = model
        .book
        .as_ref()
        .and_then(|b| b.chapters.as_deref())
        .unwrap_or_default();
    let position = |target: &str| {
        display
            .order
            .iter()
            .position(|&idx| list[idx as usize].url == target)
    };
    let Some(end) = position(url) else { return };
    if list[display.order[end] as usize].locked {
        return;
    }
    ui.selecting = true;
    if shift && let Some(start) = ui.selection_anchor.as_deref().and_then(position) {
        ui.selected.extend(
            display.order[start.min(end)..=start.max(end)]
                .iter()
                .map(|&idx| &list[idx as usize])
                .filter(|ch| !ch.locked)
                .map(|ch| ch.url.clone()),
        );
    } else if !ui.selected.remove(url) {
        ui.selected.insert(url.to_owned());
    }
    ui.selection_anchor = Some(url.to_owned());
}

// The sidecar supplies reading order. Include the clicked chapter, as on Tauri.
fn previous_urls(list: &[Chapter], url: &str) -> Vec<String> {
    let Some(end) = list.iter().position(|ch| ch.url == url && !ch.locked) else {
        return vec![];
    };
    readable_urls(&list[..=end])
}

fn chapter_menu(s: &State, theme: &Theme, layer: &mut Vec<El>) {
    let active = s.book_detail.chapter_menu.as_ref();
    let mut menu = rune_kit::context_menu("bd-chapter-menu", el(), active.map(|(_, p)| *p))
        .on_close(|s: &mut State| s.book_detail.chapter_menu = None);
    if let Some((url, _)) = active {
        let model = s.startup.state.as_deref();
        let book = model.and_then(|m| m.book.as_ref());
        let single = book.is_some_and(|b| b.source_id == "0" || b.source_original == Some(true));
        let offline = model.is_some_and(|m| m.offline);
        let chapter = chapters(s).iter().find(|ch| &ch.url == url);
        if let Some(ch) = chapter {
            let read = ch.read.unwrap_or(false);
            let downloaded = ch.downloaded.unwrap_or(false);
            let queued = matches!(
                ch.queue_status,
                Some(ChapterQueueStatus::Queued | ChapterQueueStatus::Downloading)
            );
            let target = url.clone();
            menu = menu.item(
                menu_item(
                    s.i18n.t(if read {
                        "detail.markUnread"
                    } else {
                        "detail.markRead"
                    }),
                    "bd-chapter-read",
                )
                .on_select(move |s: &mut State| {
                    s.book_detail.chapter_menu = None;
                    s.send(Command::MarkChaptersRead {
                        chapter_urls: vec![target.clone()],
                        read: !read,
                    });
                }),
            );
            menu = menu.separator();
            for (key, label, mark) in [
                ("bd-previous-read", "detail.markPreviousRead", true),
                ("bd-previous-unread", "detail.markPreviousUnread", false),
            ] {
                let target = url.clone();
                menu = menu.item(menu_item(s.i18n.t(label), key).on_select(
                    move |s: &mut State| {
                        s.book_detail.chapter_menu = None;
                        let chapter_urls = previous_urls(chapters(s), &target);
                        if !chapter_urls.is_empty() {
                            s.send(Command::MarkChaptersRead {
                                chapter_urls,
                                read: mark,
                            });
                        }
                    },
                ));
            }
            if !single {
                menu = menu.separator();
                if downloaded {
                    let target = url.clone();
                    menu = menu.item(
                        menu_item(s.i18n.t("detail.deleteDownload"), "bd-chapter-delete")
                            .danger(true)
                            .on_select(move |s: &mut State| {
                                s.book_detail.chapter_menu = None;
                                s.book_detail.dialog =
                                    Some(BookDialog::DeleteChapters(vec![target.clone()], false));
                            }),
                    );
                } else {
                    let target = url.clone();
                    menu = menu.item(
                        menu_item(s.i18n.t("detail.downloadChapter"), "bd-chapter-download")
                            .aria_disabled(offline || queued)
                            .on_select(move |s: &mut State| {
                                if s.startup.state.as_ref().is_some_and(|m| m.offline) {
                                    return;
                                }
                                s.book_detail.chapter_menu = None;
                                s.send(Command::DownloadChapters {
                                    chapter_urls: vec![target.clone()],
                                });
                            }),
                    );
                }
            }
        }
    }
    menu.build_overlay(&theme.kit, layer);
}

fn bulk_menu(s: &State, model: &ReaderState, f: &Facts, theme: &Theme, layer: &mut Vec<El>) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let (book, ui) = (f.book, &s.book_detail);
    let chapters = book.chapters.as_deref().unwrap_or_default();
    let unread: Vec<&Chapter> = chapters
        .iter()
        .filter(|c| !c.locked && !c.read.unwrap_or(false))
        .collect();
    let undownloaded = unread
        .iter()
        .filter(|c| !c.downloaded.unwrap_or(false))
        .count();
    let any_downloaded = chapters.iter().any(|c| c.downloaded.unwrap_or(false));
    let can_download = !model.offline && f.source.is_some() && !model.busy;
    let trigger = IconButton::new(&icons::MORE, i.t("detail.bulkActions"))
        .variant(IconButtonKind::Ghost)
        .key("bd-bulk")
        .build(c, |s: &mut State| s.book_detail.menu = Some(BookMenu::Bulk));
    let mut menu = Menu::new("bd-bulk-menu")
        .label(i.t("detail.bulkActions"))
        .trigger(trigger)
        .open(ui.menu == Some(BookMenu::Bulk))
        .placement(Placement::BottomEnd)
        .on_close(close_menu);
    if book.started && book.resume_chapter_url.is_some() {
        menu = menu.item(
            menu_item(i.t("detail.jumpToCurrent"), "bd-bulk-current").on_select_tx(
                |s: &mut State, tx: &mut Tx| {
                    close_menu(s);
                    let url = s
                        .startup
                        .state
                        .as_ref()
                        .and_then(|m| m.book.as_ref())
                        .and_then(|b| b.resume_chapter_url.clone());
                    if let Some(url) = url {
                        locate(s, tx, url, None);
                    }
                },
            ),
        );
    }
    if book.total_chapters > 10 {
        menu = menu.item(
            menu_item(i.t("detail.jumpToNumber"), "bd-bulk-jump").on_select(|s: &mut State| {
                close_menu(s);
                s.book_detail.jump_error = None;
                s.book_detail.filtered_jump = None;
                s.book_detail.jump_open = true
            }),
        );
    }
    menu = menu.item(
        menu_item(i.t("detail.selectMultiple"), "bd-bulk-select")
            .aria_disabled(ui.selecting)
            .on_select(|s: &mut State| {
                close_menu(s);
                s.book_detail.selecting = true
            }),
    );
    if !f.single_file {
        menu = menu
            .separator()
            .item(
                menu_item(
                    i.t_args("detail.downloadNext", &[("count", "5")]),
                    "bd-bulk-next",
                )
                .aria_disabled(!can_download || undownloaded == 0)
                .on_select(|s: &mut State| {
                    close_menu(s);
                    let mut u = urls(s, |c| {
                        !c.locked && !c.read.unwrap_or(false) && !c.downloaded.unwrap_or(false)
                    });
                    u.truncate(5);
                    s.send(Command::DownloadChapters { chapter_urls: u })
                }),
            )
            .item(
                menu_item(
                    i.t_args(
                        "detail.downloadAllUnread",
                        &[("count", &undownloaded.to_string())],
                    ),
                    "bd-bulk-all",
                )
                .aria_disabled(!can_download || undownloaded == 0)
                .on_select(|s: &mut State| {
                    close_menu(s);
                    let u = urls(s, |c| {
                        !c.locked && !c.read.unwrap_or(false) && !c.downloaded.unwrap_or(false)
                    });
                    s.send(Command::DownloadChapters { chapter_urls: u })
                }),
            );
    }
    menu = menu
        .separator()
        .item(
            menu_item(i.t("detail.markAllRead"), "bd-bulk-read")
                .aria_disabled(unread.is_empty())
                .on_select(|s: &mut State| {
                    close_menu(s);
                    let u = readable_urls(self::chapters(s));
                    s.send(Command::MarkChaptersRead {
                        chapter_urls: u,
                        read: true,
                    })
                }),
        )
        .item(
            menu_item(i.t("detail.markAllUnread"), "bd-bulk-unread")
                .aria_disabled(!book.started)
                .on_select(|s: &mut State| {
                    close_menu(s);
                    let u = urls(s, |_| true);
                    s.send(Command::MarkChaptersRead {
                        chapter_urls: u,
                        read: false,
                    })
                }),
        );
    if !f.single_file && any_downloaded {
        menu = menu.separator().item(
            menu_item(i.t("detail.deleteAllDownloads"), "bd-bulk-delete")
                .danger(true)
                .on_select(|s: &mut State| {
                    close_menu(s);
                    let u = urls(s, |c| c.downloaded.unwrap_or(false));
                    s.book_detail.dialog = Some(BookDialog::DeleteChapters(u, true))
                }),
        );
    }
    let trigger = menu.build(&theme.kit, layer);
    let jump = row()
        .gap(6.)
        .center_y()
        .child(
            rune_kit::TextInput::new(&ui.jump)
                .width(Some(120.))
                .placeholder(i.t_args(
                    "detail.chapterNumberPlaceholder",
                    &[("max", &book.total_chapters.to_string())],
                ))
                .label(i.t("detail.chapterNumber"))
                .on_edit(|s: &mut State| &mut s.book_detail.jump)
                .on_action(|s: &mut State, tx: &mut Tx| jump_to_number(s, tx))
                .build(&theme.kit)
                .key("bd-jump-input"),
        )
        .child(ActionButton::Primary.sm().key("bd-jump-go").build(
            c,
            i.t("detail.go"),
            |s: &mut State, tx: &mut Tx| jump_to_number(s, tx),
        ));
    let mut jump = col()
        .w(260.)
        .gap(8.)
        .child(jump)
        .on_mount(|_: &mut State, tx: &mut Tx| tx.focus_in("bd-jump-input", "input", true))
        .on_focus_within_change(|s: &mut State, inside, _| {
            if !inside {
                s.book_detail.jump_open = false;
            }
        });
    if let Some(error) = &ui.jump_error {
        jump = jump.child(text(error.clone()).font(META).color(c.warn).wrap());
    }
    if let Some(url) = ui.filtered_jump.clone() {
        jump = jump.child(ActionButton::Ghost.sm().key("bd-jump-clear").build(
            c,
            i.t("common.clearFilters"),
            move |s: &mut State, tx: &mut Tx| {
                s.book_detail.filter = Filter::All;
                s.book_detail.query = TextEdit::default();
                locate(s, tx, url.clone(), None);
            },
        ));
    }
    Popover::new("bd-jump-popover")
        .focus_return_key("bd-bulk")
        .trigger(trigger)
        .open(ui.jump_open)
        .placement(Placement::BottomEnd)
        .padding(8.)
        .on_close(|s: &mut State| s.book_detail.jump_open = false)
        .child(jump)
        .build(&theme.kit, layer)
}

fn locate(s: &mut State, tx: &mut Tx, url: String, number: Option<String>) {
    let visible = s
        .startup
        .state
        .as_deref()
        .and_then(|m| s.book_detail.display(m))
        .is_some_and(|display| {
            display
                .order
                .iter()
                .any(|&n| chapters(s)[n as usize].url == url)
        });
    let ui = &mut s.book_detail;
    ui.jump_open = !visible;
    if !visible {
        ui.filtered_jump = Some(url);
        ui.jump_error = Some(match number {
            Some(number) => s
                .i18n
                .t_args("detail.chapterHidden", &[("number", &number)]),
            None => s.i18n.t("detail.clearFilterToLocate"),
        });
        return;
    }
    ui.jump_error = None;
    ui.filtered_jump = None;
    ui.jump = TextEdit::default();
    // The virtual key is resolved against the next layout, including any cleared filters.
    tx.scroll_center(format!("ch-{url}"));
    ui.highlight = Some(url);
}

fn jump_to_number(s: &mut State, tx: &mut Tx) {
    let text = s.book_detail.jump.text.trim();
    let list = chapters(s);
    if let Ok(wanted) = text.parse::<f64>()
        && wanted > 0.
        && wanted.is_finite()
        && let Some(ch) = list
            .iter()
            .find(|ch| (ch.chapter_number - wanted).abs() < 1e-6)
            .or_else(|| {
                (wanted.fract() == 0.)
                    .then(|| list.get(wanted as usize - 1))
                    .flatten()
            })
    {
        let url = ch.url.clone();
        let number = text.to_owned();
        locate(s, tx, url, Some(number));
    } else {
        s.book_detail.jump_error =
            Some(s.i18n.t_args("detail.chapterNotFound", &[("number", text)]));
        s.book_detail.filtered_jump = None;
    }
}

fn empty_state(s: &State, f: &Facts, empty: &ListEmpty, theme: &Theme) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let model = f.model;
    let offline = model.offline;
    let mut busy = false;
    let mut glyph: &'static Icon = &icons::BOOK_OPEN;
    let mut alert: Option<String> = None;
    let mut actions: Vec<(String, &'static str, bool, bool, EmptyAction)> = Vec::new();
    let ask = |retry: bool| -> EmptyAction {
        Box::new(move |s: &mut State, _: &mut Tx| {
            book_cmd(s, |a, b| Command::ListChapters {
                source_id: a,
                novel_url: b,
                retry,
            })
        })
    };
    let (title, body): (String, Option<String>) = match empty {
        ListEmpty::Loading(source) => {
            busy = true;
            glyph = &icons::LOADER;
            (
                i.t("chapterList.loading"),
                source
                    .as_ref()
                    .map(|n| i.t_args("chapterList.loadingFrom", &[("source", n)])),
            )
        }
        ListEmpty::Idle => {
            busy = true;
            glyph = &icons::LOADER;
            (i.t("chapterList.loading"), None)
        }
        ListEmpty::SourceMissing(name) => {
            glyph = &icons::PUZZLE;
            let installable = model.extension_rows.iter().find(|r| {
                r.source_id.as_deref() == Some(f.book.source_id.as_str())
                    && r.status == ExtensionStatus::Available
            });
            let title = match name {
                Some(n) => i.t_args("chapterList.sourceMissing", &[("source", n)]),
                None => i.t("chapterList.sourceMissingUnnamed"),
            };
            if let Some(row) = installable {
                let progress = model
                    .extension_installs
                    .iter()
                    .find(|p| p.repository == row.repository && p.pkg == row.pkg);
                alert = progress.and_then(|p| p.error.clone());
                let downloading = progress.is_some_and(|p| p.error.is_none());
                let mut label = if downloading {
                    i.t_args("chapterList.installingSource", &[("source", &row.name)])
                } else {
                    i.t_args("chapterList.installSource", &[("source", &row.name)])
                };
                if let Some(pct) = progress
                    .filter(|p| p.total_bytes > 0)
                    .map(|p| (p.bytes_read * 100 / p.total_bytes).clamp(0, 100))
                {
                    label = format!("{label} {pct}%");
                }
                let (pkg, repository) = (row.pkg.clone(), row.repository.clone());
                actions.push((
                    label,
                    "bd-install",
                    !(offline || downloading),
                    downloading,
                    Box::new(move |s: &mut State, _: &mut Tx| {
                        s.send(Command::InstallExtension {
                            pkg: pkg.clone(),
                            repository: repository.clone(),
                        })
                    }),
                ));
            }
            actions.push((
                i.t("chapterList.openExtensions"),
                "bd-open-extensions",
                true,
                false,
                Box::new(|s: &mut State, _: &mut Tx| {
                    s.dispatch(ShellAction::Navigate(Route::Extensions))
                }),
            ));
            let body = if installable.is_some() {
                "chapterList.sourceInstallBody"
            } else {
                "chapterList.sourceMissingBody"
            };
            (title, Some(i.t(body)))
        }
        ListEmpty::Offline => {
            glyph = &icons::WIFI_OFF;
            (
                i.t("chapterList.offline"),
                Some(i.t("chapterList.offlineBody")),
            )
        }
        ListEmpty::Unsupported => {
            glyph = &icons::INFO;
            (
                i.t("chapterList.unsupported"),
                Some(i.t("chapterList.unsupportedBody")),
            )
        }
        ListEmpty::Failed(message) => {
            glyph = &icons::ALERT_TRIANGLE;
            actions.push((
                i.t("chapterList.retry"),
                "bd-list-retry",
                !offline,
                false,
                ask(true),
            ));
            if let Some(src) = f.source.cloned()
                && let Some(web) = src.web.clone()
            {
                let url = f
                    .book
                    .web_url
                    .clone()
                    .or_else(|| Some(web.base_url.clone()));
                actions.push((
                    i.t("detail.openInBrowserWindow"),
                    "bd-open-browser",
                    !offline,
                    false,
                    Box::new(move |s: &mut State, _: &mut Tx| {
                        s.open_source(&src, url.as_deref(), true);
                    }),
                ));
            }
            (i.t("chapterList.failed"), Some(message.clone()))
        }
        ListEmpty::NotFetched => {
            actions.push((
                i.t("chapterList.load"),
                "bd-list-load",
                !offline,
                false,
                ask(true),
            ));
            (
                i.t("chapterList.notFetched"),
                Some(i.t("chapterList.notFetchedBody")),
            )
        }
        ListEmpty::Empty => {
            actions.push((
                i.t("chapterList.retry"),
                "bd-list-retry",
                !offline,
                false,
                ask(true),
            ));
            (i.t("chapterList.empty"), Some(i.t("chapterList.emptyBody")))
        }
        ListEmpty::LocalFile => {
            actions.push((
                i.t("chapterList.importBook"),
                "bd-import",
                true,
                false,
                Box::new(|s: &mut State, tx: &mut Tx| {
                    super::settings::choose_file(s, tx, super::settings::FileAction::Import)
                }),
            ));
            (
                i.t("chapterList.localFile"),
                Some(i.t("chapterList.localFileBody")),
            )
        }
        ListEmpty::KeptFile(status) => {
            let title = i.t("bookLocker.keptFileTitle");
            if *status == FileStatus::Downloading {
                busy = true;
                glyph = &icons::LOADER;
                (title, Some(i.t("common.loading")))
            } else {
                let body = match status {
                    FileStatus::Failed { problem, .. } => i.t(problem_key(*problem)),
                    _ => i.t("bookLocker.keptFile"),
                };
                actions.push((
                    i.t("bookLocker.openFile"),
                    "bd-open-kept",
                    true,
                    false,
                    Box::new(|s: &mut State, _: &mut Tx| {
                        locker_request(s, "bookLockerDownload", None, false, "")
                    }),
                ));
                (title, Some(body))
            }
        }
        ListEmpty::CloudFile(status) => {
            let title = i.t("bookLocker.cloudOnlyTitle");
            if *status == FileStatus::Downloading {
                busy = true;
                glyph = &icons::LOADER;
                (title, Some(i.t("bookLocker.downloading")))
            } else {
                let failed = matches!(status, FileStatus::Failed { .. });
                if failed {
                    glyph = &icons::ALERT_TRIANGLE;
                } else {
                    glyph = &icons::CLOUD;
                }
                let mut body = match status {
                    FileStatus::Failed { problem, .. } => i.t(problem_key(*problem)),
                    _ => i.t("bookLocker.cloudOnly"),
                };
                if offline {
                    body = format!("{body} {}", i.t("chapterList.offlineBody"));
                } else {
                    actions.push((
                        i.t(if failed {
                            "bookLocker.retry"
                        } else {
                            "bookLocker.download"
                        }),
                        "bd-cloud-download",
                        true,
                        false,
                        Box::new(|s: &mut State, _: &mut Tx| {
                            locker_request(s, "bookLockerDownload", None, false, "")
                        }),
                    ));
                }
                (title, Some(body))
            }
        }
    };
    let mut action_row = row().gap(8.).flex_wrap().justify_center();
    for (n, (label, key, enabled, loading, run)) in actions.into_iter().enumerate() {
        let button = if n == 0 {
            ActionButton::Primary
        } else {
            ActionButton::Secondary
        };
        action_row = action_row.child(
            button
                .md()
                .loading(loading)
                .build(c, label, move |s: &mut State, tx: &mut Tx| {
                    if enabled {
                        run(s, tx)
                    }
                })
                .disabled(!enabled)
                .key(key),
        );
    }
    let illustration = if busy {
        icon(&icons::LOADER, 24.)
            .color(c.text_muted)
            .looping(LoopSpec::rotation(0.9))
    } else {
        icon(glyph, 24.).color(c.text_muted)
    };
    let empty_el = EmptyState {
        illustration,
        title,
        detail: body.filter(|b| !b.trim().is_empty()),
        actions: action_row,
        secondary: None,
    }
    .build(c);
    let mut panel = col().key("bd-list-empty").w_full().role("status");
    if let Some(message) = alert {
        panel = panel.child(StatusBanner::danger().message(message).build(c, &theme.kit));
    }
    panel.child(empty_el)
}

fn select_side(s: &mut State, above: bool) {
    let Some(model) = s.startup.state.as_deref() else {
        return;
    };
    let Some(anchor) = s.book_detail.selection_anchor.clone() else {
        return;
    };
    let Some(display) = s.book_detail.display(model) else {
        return;
    };
    let list = model
        .book
        .as_ref()
        .and_then(|b| b.chapters.as_deref())
        .unwrap_or_default();
    let Some(pos) = display
        .order
        .iter()
        .position(|&idx| list[idx as usize].url == anchor)
    else {
        return;
    };
    let range = if above {
        0..pos
    } else {
        (pos + 1)..display.order.len()
    };
    let urls: Vec<String> = display
        .order
        .get(range)
        .into_iter()
        .flatten()
        .map(|&idx| &list[idx as usize])
        .filter(|ch| !ch.locked)
        .map(|ch| ch.url.clone())
        .collect();
    s.book_detail.selected.extend(urls);
}

fn selection_bar(s: &State, f: &Facts, theme: &Theme) -> El {
    let c = &theme.colors;
    let i = &s.i18n;
    let ui = &s.book_detail;
    let chosen: Vec<&Chapter> = chapters(s)
        .iter()
        .filter(|ch| ui.selected.contains(&ch.url) && !ch.locked)
        .collect();
    let readable: Vec<String> = chosen.iter().map(|ch| ch.url.clone()).collect();
    let downloadable: Vec<String> = chosen
        .iter()
        .filter(|ch| !ch.downloaded.unwrap_or(false))
        .map(|ch| ch.url.clone())
        .collect();
    let downloaded: Vec<String> = chosen
        .iter()
        .filter(|ch| ch.downloaded.unwrap_or(false))
        .map(|ch| ch.url.clone())
        .collect();
    let model = f.model;
    let finish = |s: &mut State| {
        s.book_detail.selecting = false;
        s.book_detail.selected.clear();
        s.book_detail.selection_anchor = None;
    };
    let mut bar = SelectionBar::new()
        .key("bd-selection")
        .title(i.t_args(
            "common.selectedCount",
            &[("count", &readable.len().to_string())],
        ))
        .leading(
            IconButton::new(&icons::CLOSE, i.t("detail.exitSelection"))
                .variant(IconButtonKind::Ghost)
                .key("bd-select-exit")
                .build(c, finish),
        )
        .action(ActionButton::Ghost.md().key("bd-select-all").build(
            c,
            i.t("common.selectAll"),
            |s: &mut State| {
                let all = urls(s, |c| !c.locked);
                s.book_detail.selected = all.into_iter().collect();
            },
        ));
    if ui.selection_anchor.is_some() {
        bar = bar
            .action(ActionButton::Ghost.md().key("bd-select-above").build(
                c,
                i.t("detail.selectAbove"),
                |s: &mut State| select_side(s, true),
            ))
            .action(ActionButton::Ghost.md().key("bd-select-below").build(
                c,
                i.t("detail.selectBelow"),
                |s: &mut State| select_side(s, false),
            ));
    }
    if !f.single_file {
        let u = downloadable.clone();
        let can_download = !(model.offline || f.source.is_none());
        bar = bar.action(
            ActionButton::Ghost
                .md()
                .key("bd-select-download")
                .build(
                    c,
                    i.t_args(
                        "detail.downloadCount",
                        &[("count", &downloadable.len().to_string())],
                    ),
                    move |s: &mut State| {
                        s.send(Command::DownloadChapters {
                            chapter_urls: u.clone(),
                        });
                        s.book_detail.selecting = false;
                        s.book_detail.selected.clear();
                        s.book_detail.selection_anchor = None;
                    },
                )
                .disabled(!can_download || downloadable.is_empty()),
        );
    }
    let (r1, r2) = (readable.clone(), readable.clone());
    bar = bar
        .action(
            ActionButton::Ghost
                .md()
                .key("bd-select-read")
                .build(c, i.t("detail.markRead"), move |s: &mut State| {
                    s.send(Command::MarkChaptersRead {
                        chapter_urls: r1.clone(),
                        read: true,
                    });
                    s.book_detail.selecting = false;
                    s.book_detail.selected.clear();
                    s.book_detail.selection_anchor = None;
                })
                .disabled(model.busy || readable.is_empty()),
        )
        .action(
            ActionButton::Ghost
                .md()
                .key("bd-select-unread")
                .build(c, i.t("detail.markUnread"), move |s: &mut State| {
                    s.send(Command::MarkChaptersRead {
                        chapter_urls: r2.clone(),
                        read: false,
                    });
                    s.book_detail.selecting = false;
                    s.book_detail.selected.clear();
                    s.book_detail.selection_anchor = None;
                })
                .disabled(model.busy || readable.is_empty()),
        );
    if !f.single_file && !downloaded.is_empty() {
        let label = i.t_args(
            "detail.deleteCount",
            &[("count", &downloaded.len().to_string())],
        );
        bar = bar.trailing(
            ActionButton::Danger
                .md()
                .key("bd-select-delete")
                .build(c, label, move |s: &mut State| {
                    s.book_detail.dialog =
                        Some(BookDialog::DeleteChapters(downloaded.clone(), false));
                    s.book_detail.selecting = false;
                    s.book_detail.selected.clear();
                    s.book_detail.selection_anchor = None;
                })
                .disabled(model.busy),
        );
    }
    bar.build(c)
}

// ---------------------------------------------------------------- dialogs

#[allow(clippy::too_many_arguments)]
fn confirm(
    theme: &Theme,
    key: &str,
    title: String,
    message: String,
    confirm_label: String,
    danger: bool,
    cancel: fn(&mut State),
    accept: fn(&mut State),
    layer: &mut Vec<El>,
    cancel_label: String,
) {
    let c = &theme.colors;
    let footer = row()
        .w_full()
        .padding(16.)
        .gap(8.)
        .justify_end()
        .child(
            ActionButton::Ghost
                .build(c, cancel_label, cancel)
                .key(format!("{key}-cancel")),
        )
        .child(
            (if danger {
                ActionButton::Danger
            } else {
                ActionButton::Primary
            })
            .build(c, confirm_label, accept)
            .key(format!("{key}-confirm")),
        );
    ModalDialog::alert(key.to_owned(), title)
        .description(message)
        .width(440.)
        .fit()
        .open(true)
        .on_close(cancel)
        .footer(footer)
        .build(&theme.kit, layer);
}

fn share_url(book: &SavedBook) -> Option<String> {
    if book.source_id == "0" {
        return None;
    }
    let url = url::Url::parse(book.web_url.as_deref()?).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return None;
    }
    let public = match url.host()? {
        url::Host::Domain(d) => {
            let name = d.trim_end_matches('.');
            name.contains('.') && !name.ends_with(".localhost") && !name.ends_with(".local")
        }
        url::Host::Ipv4(ip) => {
            !ip.is_loopback()
                && !ip.is_private()
                && !ip.is_link_local()
                && !ip.is_unspecified()
                && !ip.is_multicast()
        }
        url::Host::Ipv6(ip) => {
            ip.to_ipv4_mapped().is_none()
                && !ip.is_loopback()
                && !ip.is_unique_local()
                && !ip.is_unicast_link_local()
                && !ip.is_unspecified()
                && !ip.is_multicast()
        }
    };
    public.then(|| url.to_string())
}

fn share_image(s: &mut State, tx: &mut Tx, save: bool) {
    let account = s.account_revision;
    let scope = s.book_detail.scope.clone();
    tx.capture_subtree("bd-share-card", move |s: &mut State, result, tx| {
        if s.account_revision != account
            || s.book_detail.scope != scope
            || !matches!(s.book_detail.dialog, Some(BookDialog::Share))
        {
            return;
        }
        let Some((w, h, rgba)) = result.ok().and_then(|p| p.to_rgba()) else {
            s.book_detail.share_notice = Some("share.drawFailed");
            return;
        };
        if save {
            if let Some(path) = grimoire_platform::desktop::save_card() {
                let saved = rune::encode_png_rgba8(w, h, &rgba)
                    .is_ok_and(|png| std::fs::write(path, png).is_ok());
                s.book_detail.share_notice = Some(if saved {
                    "share.saved"
                } else {
                    "errors.actionFailed"
                });
            }
        } else if let Some(cache) = &s.library.images {
            tx.copy_image_then(&cache.rgba(w, h, rgba), |s: &mut State, res, _| {
                s.book_detail.share_notice = Some(if res.is_ok() {
                    "share.copied"
                } else {
                    "share.cantCopyImages"
                });
            });
        } else {
            s.book_detail.share_notice = Some("share.cantCopyImages");
        }
    });
}

fn dismiss_dialog(s: &mut State) {
    s.book_detail.dialog = None;
}
fn accept_delete_local(s: &mut State) {
    if let Some(BookDialog::DeleteLocal(d)) = s.book_detail.dialog.take() {
        locker_request(s, "deleteSourceDownload", Some(&d), false, "");
    }
}
fn accept_delete_cloud(s: &mut State) {
    if let Some(BookDialog::DeleteCloud(book, hash)) = s.book_detail.dialog.take()
        && deletion_current(s, s.deletion_seq, &book)
    {
        locker_request(s, "bookLockerDelete", None, false, &hash);
    }
}
fn accept_delete_chapters(s: &mut State) {
    if let Some(BookDialog::DeleteChapters(urls, _)) = s.book_detail.dialog.take() {
        s.send(Command::DeleteDownloads { chapter_urls: urls });
    }
}
fn accept_remove_imported(s: &mut State) {
    s.book_detail.dialog = None;
    remove_from_library(s);
}
fn accept_reset(s: &mut State) {
    s.book_detail.dialog = None;
    book_cmd(s, |source_id, novel_url| Command::SetBookOverrides {
        source_id,
        novel_url,
        overrides: NovelOverrides::default(),
    });
}

fn form_field(
    theme: &Theme,
    label: String,
    edit: &TextEdit,
    placeholder: String,
    lens: for<'a> fn(&'a mut State) -> &'a mut TextEdit,
    key: &str,
) -> El {
    col()
        .gap(4.)
        .child(
            text(label.clone())
                .font(META)
                .color(theme.colors.text_secondary),
        )
        .child(
            rune_kit::TextInput::new(edit)
                .placeholder(placeholder)
                .label(label)
                .on_edit(lens)
                .build(&theme.kit)
                .key(key.to_owned()),
        )
}

fn dialogs(s: &State, f: &Facts, theme: &Theme, layer: &mut Vec<El>) {
    if f.model.source_settings.is_some() {
        super::browse::settings_dialog(s, f.model, theme, layer);
        return;
    }
    let c = &theme.colors;
    let i = &s.i18n;
    let (book, ui) = (f.book, &s.book_detail);
    let id = book_id(book);
    let cancel = i.t("common.cancel");
    if ui.lightbox {
        let pixels = ui.covers.pixels(book.novel.thumbnail_url.as_deref());
        let mut image = el()
            .key("bd-lightbox-image")
            .w_full()
            .grow(1.)
            .min_h(0.)
            .clip_rounded(0.)
            .center();
        image = match pixels {
            Some(p) => image.pixels_fit(p, SurfaceFit::Fit),
            None => image.child(icon(&icons::BOOK, 96.).color(c.accent)),
        };
        ModalDialog::new("bd-lightbox", book.novel.title.clone())
            .width(560.)
            .height(720.)
            .open(true)
            .close_label(i.t("common.close"))
            .on_close(|s: &mut State| s.book_detail.lightbox = false)
            .child(col().w_full().grow(1.).min_h(0.).padding(12.).child(image))
            .build(&theme.kit, layer);
    }
    match &ui.dialog {
        Some(BookDialog::DeleteLocal(d)) if format!("{}:{}", d.book.0, d.book.1) == id => confirm(
            theme,
            "bd-delete-import",
            i.t("bookLocker.deleteDownload"),
            i.t(delete_message_key(&d.kind)),
            i.t("detail.deleteDownload"),
            true,
            dismiss_dialog,
            accept_delete_local,
            layer,
            cancel,
        ),
        Some(BookDialog::DeleteCloud(book, _)) if format!("{}:{}", book.0, book.1) == id => {
            confirm(
                theme,
                "bd-delete-cloud",
                i.t("bookLocker.deleteTitle"),
                i.t(if f.file.is_some_and(|file| file.local) {
                    "bookLocker.deleteText"
                } else {
                    "bookLocker.deleteRemote"
                }),
                i.t("bookLocker.delete"),
                true,
                dismiss_dialog,
                accept_delete_cloud,
                layer,
                cancel,
            )
        }
        Some(BookDialog::DeleteCopy(_, _)) => confirm(
            theme,
            "delete-copy",
            i.t("common.delete"),
            i.t("review.remove"),
            i.t("common.delete"),
            true,
            dismiss_dialog,
            |s| {
                if let Some(BookDialog::DeleteCopy(id, session)) = s.book_detail.dialog.take()
                    && s.startup
                        .state
                        .as_ref()
                        .is_some_and(|m| m.chapter_session == session)
                {
                    s.send(Command::DeleteSavedCopy { id });
                }
            },
            layer,
            cancel,
        ),
        Some(BookDialog::DeleteChapters(urls, whole_book)) => confirm(
            theme,
            "bd-delete-chapters",
            if *whole_book {
                i.t("detail.deleteAllDownloads")
            } else if urls.len() == 1 {
                i.t("detail.deleteDownloadTitle")
            } else {
                i.t_args(
                    "detail.deleteDownloadsTitle",
                    &[("count", &urls.len().to_string())],
                )
            },
            i.t("detail.deleteDownloadsMessage"),
            i.t("common.delete"),
            true,
            dismiss_dialog,
            accept_delete_chapters,
            layer,
            cancel,
        ),
        Some(BookDialog::RemoveImported) => {
            let signed_in = f.model.cloud.as_ref().is_some_and(|c| c.email.is_some());
            let mut message = vec![i.t(if signed_in {
                "library.removeEverywhere"
            } else {
                "library.removeHere"
            })];
            if f.file.is_some_and(|x| x.in_cloud) {
                message.push(i.t("library.removeKeepsFile"));
            }
            confirm(
                theme,
                "bd-remove-imported",
                i.t_args("library.removeTitle", &[("title", &book.novel.title)]),
                message.join(" "),
                i.t("common.remove"),
                true,
                dismiss_dialog,
                accept_remove_imported,
                layer,
                cancel,
            )
        }
        Some(BookDialog::Reset) => confirm(
            theme,
            "bd-reset",
            i.t("detail.resetTitle"),
            i.t("detail.resetMessage"),
            i.t("detail.reset"),
            true,
            |s: &mut State| s.book_detail.dialog = Some(BookDialog::Edit),
            accept_reset,
            layer,
            cancel,
        ),
        Some(BookDialog::Edit) => {
            let e = &ui.edit;
            let src = &book.source_novel;
            let default_label = i.t_args(
                "detail.sourceDefault",
                &[(
                    "status",
                    &status_label(s, &src.status).unwrap_or_else(|| i.t("status.unknown")),
                )],
            );
            let mut status_options = vec![SelectOption::new("", default_label)];
            status_options.extend(
                STATUSES
                    .iter()
                    .map(|(value, key)| SelectOption::new(*value, i.t(key))),
            );
            let status = e.status.clone();
            let make_status = |state: &State| {
                OptionSelect::new("bd-edit-status", i.t("detail.fieldStatus"))
                    .with_select_options(&status_options)
                    .current(Some(status.as_str()))
                    .build()
                    .open_state(&state.book_detail.status_select, |s: &mut State| {
                        &mut s.book_detail.status_select
                    })
                    .on_choose(|s: &mut State, id, _| {
                        s.book_detail.edit.status = id.to_owned();
                    })
            };
            let status_field = col()
                .w_full()
                .gap(4.)
                .child(
                    text(i.t("detail.fieldStatus"))
                        .font(META)
                        .color(c.text_secondary),
                )
                .child(make_status(s).build_trigger(&theme.kit));

            let cover_pixels = s
                .book_detail
                .covers
                .pixels(book.novel.thumbnail_url.as_deref());
            let cover_preview = book_cover_el(c, cover_pixels, 54., 81., radius::CONTROL);
            let cover_input: El = if e.cover.text.starts_with("data:") {
                el().h(32.)
                    .px(10.)
                    .center_y()
                    .radius(radius::CONTROL)
                    .fill(c.bg_surface)
                    .border(1., c.border_hairline)
                    .child(
                        text(i.t("detail.imageFromFile"))
                            .font(BODY)
                            .color(c.text_secondary)
                            .truncate(),
                    )
                    .key("bd-edit-cover-file-label")
            } else {
                let placeholder = book
                    .novel
                    .thumbnail_url
                    .as_deref()
                    .filter(|url| url.starts_with("http://") || url.starts_with("https://"))
                    .unwrap_or("https://…");
                rune_kit::TextInput::new(&e.cover)
                    .placeholder(placeholder)
                    .label(i.t("detail.customCover"))
                    .on_edit(|s: &mut State| &mut s.book_detail.edit.cover)
                    .build(&theme.kit)
                    .key("bd-edit-cover")
            };
            let mut cover_actions = row().gap(6.).center_y().child(
                ActionButton::Secondary
                    .md()
                    .loading(e.reading_cover)
                    .key("bd-edit-cover-file")
                    .build(
                        c,
                        i.t(if e.reading_cover {
                            "detail.reading"
                        } else {
                            "detail.chooseFile"
                        }),
                        choose_cover,
                    )
                    .disabled(f.model.busy || e.reading_cover),
            );
            if !e.cover.text.is_empty() {
                cover_actions =
                    cover_actions.child(ActionButton::Ghost.md().key("bd-edit-cover-clear").build(
                        c,
                        i.t("common.clear"),
                        |s: &mut State| {
                            s.book_detail.edit.cover = TextEdit::new("");
                        },
                    ));
            }
            let cover_field = col()
                .w_full()
                .gap(4.)
                .child(
                    text(i.t("detail.customCover"))
                        .font(META)
                        .color(c.text_secondary),
                )
                .child(
                    row()
                        .w_full()
                        .gap(12.)
                        .items_start()
                        .child(cover_preview)
                        .child(
                            col()
                                .grow(1.)
                                .min_w(0.)
                                .gap(8.)
                                .child(cover_input)
                                .child(cover_actions),
                        ),
                );

            let body = col()
                .w_full()
                .px(16.)
                .py(8.)
                .gap(12.)
                .child(form_field(
                    theme,
                    i.t("detail.fieldTitle"),
                    &e.title,
                    src.title.clone(),
                    |s| &mut s.book_detail.edit.title,
                    "bd-edit-title",
                ))
                .child(form_field(
                    theme,
                    i.t("detail.fieldAuthor"),
                    &e.author,
                    src.author.clone().unwrap_or_else(|| i.t("detail.unknown")),
                    |s| &mut s.book_detail.edit.author,
                    "bd-edit-author",
                ))
                .child(status_field)
                .child(form_field(
                    theme,
                    i.t("detail.fieldGenres"),
                    &e.genres,
                    src.genres.join(", "),
                    |s| &mut s.book_detail.edit.genres,
                    "bd-edit-genres",
                ))
                .child(cover_field)
                .child(
                    col()
                        .w_full()
                        .gap(4.)
                        .child(
                            text(i.t("detail.synopsis"))
                                .font(META)
                                .color(c.text_secondary),
                        )
                        .child(
                            TextArea::new(&e.description)
                                .rows(4)
                                .label(i.t("detail.synopsis"))
                                .placeholder(
                                    src.description
                                        .clone()
                                        .unwrap_or_else(|| i.t("detail.synopsisPlaceholder")),
                                )
                                .on_edit(|s: &mut State| &mut s.book_detail.edit.description)
                                .build(&theme.kit)
                                .key("bd-edit-description"),
                        ),
                );
            let footer = row()
                .w_full()
                .padding(16.)
                .gap(8.)
                .center_y()
                .child(
                    ActionButton::Ghost
                        .build(c, i.t("detail.resetOverrides"), |s: &mut State| {
                            s.book_detail.dialog = Some(BookDialog::Reset)
                        })
                        .key("bd-edit-reset"),
                )
                .child(el().grow(1.))
                .child(
                    ActionButton::Secondary
                        .build(c, cancel, cancel_edit)
                        .key("bd-edit-cancel"),
                )
                .child(
                    ActionButton::Primary
                        .build(c, i.t("common.save"), save_overrides)
                        .key("bd-edit-save"),
                );
            ModalDialog::new("bd-edit", i.t("detail.editMetadata"))
                .width(500.)
                .open(true)
                .body_scrollable(true)
                .fit()
                .close_label(i.t("common.close"))
                .on_close(cancel_edit)
                .child(body)
                .footer(footer)
                .build(&theme.kit, layer);
            make_status(s).build_overlay(&theme.kit, layer);
        }
        Some(BookDialog::Share) => {
            let pixels = ui.covers.pixels(book.novel.thumbnail_url.as_deref());
            let mut lines = vec![book.novel.title.clone()];
            if let Some(author) = &book.novel.author {
                lines.push(author.clone());
            }
            let details = [
                (
                    "share.synopsis",
                    book.novel
                        .description
                        .clone()
                        .filter(|s| !s.trim().is_empty()),
                ),
                (
                    "share.yourRating",
                    book.user_rating.map(|r| format!("{r}/10")),
                ),
                (
                    "share.readingProgress",
                    (book.total_chapters > 0).then(|| {
                        i.t_args(
                            "share.chapters",
                            &[
                                ("read", &book.read_count.to_string()),
                                ("total", &book.total_chapters.to_string()),
                            ],
                        )
                    }),
                ),
            ];
            let mut choices = row().w_full().flex_wrap().gap(6.);
            for (index, (label, detail)) in details.into_iter().enumerate() {
                if let Some(detail) = detail {
                    let selected = ui.share[index];
                    if selected {
                        lines.push(detail);
                    }
                    choices = choices.child(
                        ActionButton::Secondary
                            .build(
                                c,
                                super::selection_label(i.t(label), selected),
                                move |s: &mut State| {
                                    s.book_detail.share[index] = !selected;
                                    s.book_detail.share_notice = None;
                                },
                            )
                            .key(label)
                            .a11y_selected(selected)
                            .fill(if selected {
                                c.accent_soft
                            } else {
                                c.bg_surface
                            }),
                    );
                }
            }
            let summary = lines.join("\n");
            let card = row()
                .key("bd-share-card")
                .w_full()
                .padding(16.)
                .gap(16.)
                .fill(c.bg_canvas)
                .child(book_cover_el(c, pixels, 90., 135., radius::SURFACE))
                .child(col().items_start().grow(1.).min_w(0.).gap(6.).children(
                    lines.into_iter().enumerate().map(|(n, line)| {
                        text(line)
                            .font(if n == 0 { TITLE } else { BODY })
                            .dir(Direction::Auto)
                            .color(c.text_primary)
                            .wrap()
                    }),
                ));
            let mut footer = row()
                .w_full()
                .padding(12.)
                .gap(6.)
                .flex_wrap()
                .justify_end()
                .child(
                    ActionButton::Ghost
                        .build(c, i.t("common.close"), dismiss_dialog)
                        .key("bd-share-close"),
                )
                .child(
                    ActionButton::Ghost
                        .build(
                            c,
                            i.t("share.copyText"),
                            move |_: &mut State, tx: &mut Tx| {
                                tx.copy_then(summary.clone(), |s: &mut State, res, _| {
                                    s.book_detail.share_notice = Some(if res.is_ok() {
                                        "common.done"
                                    } else {
                                        "errors.actionFailed"
                                    })
                                });
                            },
                        )
                        .key("bd-share-text"),
                );
            if let Some(url) = share_url(book) {
                footer = footer.child(
                    ActionButton::Ghost
                        .build(
                            c,
                            i.t("share.copyLink"),
                            move |_: &mut State, tx: &mut Tx| {
                                tx.copy_then(url.clone(), |s: &mut State, res, _| {
                                    s.book_detail.share_notice = Some(if res.is_ok() {
                                        "share.copiedUrl"
                                    } else {
                                        "share.copyUrlFailed"
                                    })
                                });
                            },
                        )
                        .key("bd-share-copy"),
                );
            }
            footer = footer
                .child(
                    ActionButton::Secondary
                        .build(c, i.t("share.savePng"), |s: &mut State, tx: &mut Tx| {
                            share_image(s, tx, true)
                        })
                        .key("bd-share-save"),
                )
                .child(
                    ActionButton::Primary
                        .build(c, i.t("share.copyImage"), |s: &mut State, tx: &mut Tx| {
                            share_image(s, tx, false)
                        })
                        .key("bd-share-image"),
                );
            ModalDialog::new("bd-share", i.t("detail.shareCard"))
                .width(680.)
                .height(520.)
                .body_scrollable(true)
                .open(true)
                .on_close(dismiss_dialog)
                .child(
                    col()
                        .w_full()
                        .padding(16.)
                        .gap(12.)
                        .child(choices)
                        .children(ui.share_notice.map(|key| muted(c, i.t(key))))
                        .child(card),
                )
                .footer(footer)
                .build(&theme.kit, layer);
        }
        _ => {}
    }
    super::migrate::dialog(s, f.model, f.book, &f.source_name, theme, layer);
}

// ---------------------------------------------------------------- scenes and fixtures

/// Neutral fixtures for the headless captures and tests: one public-domain novel.
pub mod fixture {
    use super::*;
    use std::collections::BTreeMap;

    #[derive(Clone, Copy, PartialEq, Eq)]
    pub enum Kind {
        Local,
        Remote,
    }

    const TITLES: [&str; 8] = [
        "The Old Sea-dog at the Admiral Benbow",
        "Black Dog Appears and Disappears",
        "The Black Spot",
        "The Sea-chest",
        "The Last of the Blind Man",
        "The Captain's Papers",
        "I Go to Bristol",
        "At the Sign of the Spy-glass",
    ];

    pub const COVER: &str = "scene://treasure-island";

    pub fn chapters(count: usize) -> Vec<Chapter> {
        (0..count)
            .map(|i| Chapter {
                url: format!("/treasure-island/{i}"),
                name: TITLES
                    .get(i)
                    .map_or_else(|| format!("Chapter {}", i + 1), |t| (*t).to_owned()),
                chapter_number: (i + 1) as f64,
                upload_date: 1_700_000_000_000 + i as i64 * 86_400_000,
                downloaded: Some(true),
                read: Some(i < 14),
                ..Default::default()
            })
            .collect()
    }

    pub fn cover() -> Pixels {
        let (w, h) = (120u32, 180u32);
        let mut rgba = Vec::with_capacity((w * h * 4) as usize);
        for y in 0..h {
            for x in 0..w {
                let t = y as f32 / h as f32;
                rgba.extend_from_slice(&[
                    (30. + 90. * t) as u8,
                    (70. + 60. * (x as f32 / w as f32)) as u8,
                    (120. - 50. * t) as u8,
                    255,
                ]);
            }
        }
        Pixels::from_rgba(w, h, rgba)
    }

    pub fn model(kind: Kind, count: usize) -> ReaderState {
        let local = kind == Kind::Local;
        let list = if local { chapters(count) } else { Vec::new() };
        let book = SavedBook {
            source_original: local.then_some(true),
            source_id: "1001".into(),
            novel_url: "/treasure-island".into(),
            novel: grimoire_core::Novel {
                url: "/treasure-island".into(),
                title: "Treasure Island".into(),
                lang: "en".into(),
                thumbnail_url: Some(COVER.into()),
                author: Some("Robert Louis Stevenson".into()),
                description: Some(
                    "Young Jim Hawkins finds a map in a dead sailor's sea-chest and sets out for a distant island with a squire, a doctor and a ship's crew who are not what they seem.".into(),
                ),
                status: "COMPLETED".into(),
                genres: vec!["Adventure".into(), "Classic".into(), "Sea story".into()],
            },
            favorite: true,
            category_id: None,
            user_rating: Some(8),
            total_chapters: list.len() as i64,
            downloaded_count: if local { list.len() as i64 } else { 0 },
            read_count: if local { 14 } else { 0 },
            unread_count: if local { list.len() as i64 - 14 } else { 0 },
            started: true,
            continue_chapter_url: local.then(|| "/treasure-island/14".into()),
            resume_chapter_url: local.then(|| "/treasure-island/14".into()),
            chapters: local.then_some(list),
            source_name: Some("Treasure Island Library".into()),
            ..Default::default()
        };
        let file = BookLockerFile {
            cloud_hash: Some("6f2c".into()),
            local_matches_cloud: Some(true),
            can_upload: Some(true),
            chapter: Some(15),
            read: Some(14),
            local,
            in_cloud: true,
            size: Some(1_800_000),
            ..Default::default()
        };
        ReaderState {
            history_recording: true,
            view: grimoire_core::ViewName::Book,
            cloud: Some(CloudAccountState {
                email: Some("reader@example.com".into()),
                book_locker: Some(BookLockerState {
                    enabled: Some(true),
                    source_book_files: Some(true),
                    limit_bytes: Some(1 << 30),
                    max_file_bytes: 100 << 20,
                    files: BTreeMap::from([("1001:/treasure-island".to_owned(), file)]),
                    ..Default::default()
                }),
                ..Default::default()
            }),
            sources: vec![BrowseSource {
                source_id: "1001".into(),
                name: "Treasure Island Library".into(),
                lang: "en".into(),
                epub: Some(true),
                ..Default::default()
            }],
            book: Some(book),
            ..Default::default()
        }
    }

    pub fn install(s: &mut State, locale: &str, model: ReaderState) {
        s.i18n.set_locale(locale);
        s.book_detail.covers.put(COVER, cover());
        s.route = Route::BookDetail(1);
        s.startup = grimoire_core::StartupState {
            ready: true,
            startup_phase: grimoire_core::StartupPhase::Running,
            state: Some(std::sync::Arc::new(model)),
            ..Default::default()
        };
        if let Some(b) = s.startup.state.as_ref().and_then(|m| m.book.as_ref()) {
            s.book_detail.scope = book_id(b);
        }
    }
}

#[cfg(test)]
pub(super) fn audit_scene(s: &mut State, locale: &str, kind: &str) {
    let mut model = fixture::model(fixture::Kind::Local, 70);
    model.book.as_mut().unwrap().web_url = Some("https://books.example.org/treasure-island".into());
    fixture::install(s, locale, model);
    match kind {
        "share" => {
            s.book_detail.share = [true; 3];
            s.book_detail.dialog = Some(BookDialog::Share);
        }
        "cover" => s.book_detail.lightbox = true,
        "jump" => s.book_detail.jump_open = true,
        "rating" => s.book_detail.rating_open = true,
        "edit" => open_edit(s),
        _ => {}
    }
}

#[cfg(test)]
pub(super) fn chapter_actions_scene(s: &mut State) {
    fixture::install(s, "en", fixture::model(fixture::Kind::Local, 2000));
    s.book_detail.scroll_y = 2400.;
    s.book_detail.chapter_menu = Some((
        "/treasure-island/52".into(),
        rune::PointerPress { x: 920., y: 410. },
    ));
}

pub fn scene_local_menu(s: &mut State) {
    fixture::install(s, "en", fixture::model(fixture::Kind::Local, 34));
    s.book_detail.menu = Some(BookMenu::Overflow);
}
pub fn scene_remote(s: &mut State) {
    fixture::install(s, "en", fixture::model(fixture::Kind::Remote, 0));
}
#[cfg(test)]
pub(super) fn cloud_only_warning(s: &mut State, locale: &str) {
    fixture::install(s, locale, fixture::model(fixture::Kind::Remote, 0));
    s.book_detail.dialog = Some(BookDialog::DeleteCloud(ident(s).unwrap(), "6f2c".into()));
}

pub fn scene_delete_warning(s: &mut State) {
    fixture::install(s, "en", fixture::model(fixture::Kind::Local, 34));
    s.book_detail.dialog = Some(BookDialog::DeleteLocal(LocalDeletion {
        kind: "other".into(),
        sha256: Some("6f2c".into()),
        size: Some(1_800_000),
        book: ("1001".into(), "/treasure-island".into()),
    }));
}
pub fn scene_migrate_recovery(s: &mut State) {
    let mut model = fixture::model(fixture::Kind::Local, 34);
    let mut ui = super::migrate::MigrateUi::default();
    super::migrate::scene_recovery(&mut model, &mut ui);
    fixture::install(s, "en", model);
    s.migrate = ui;
}
pub fn scene_arabic(s: &mut State) {
    let mut model = fixture::model(fixture::Kind::Local, 34);
    if let Some(b) = model.book.as_mut() {
        b.novel.title = "جزيرة الكنز".into();
        b.novel.author = Some("روبرت لويس ستيفنسون".into());
    }
    fixture::install(s, "ar", model);
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::Env;

    fn runtime(scene: fn(&mut State), size: (f32, f32)) -> rune::Runtime<State> {
        let mut rt = crate::desktop().headless_runtime(size, Env::new(true, 1.));
        rt.update(move |s, _| scene(s));
        rt.frame(0.);
        rt
    }
    fn y(rt: &rune::Runtime<State>, key: &str) -> f32 {
        rt.find(key).unwrap_or_else(|| panic!("missing {key}")).1
    }

    #[test]
    fn sign_out_and_same_key_switch_discard_private_edits_and_queries() {
        let mut s = State::default();
        fixture::install(&mut s, "en", fixture::model(fixture::Kind::Remote, 32));
        let mut snap = s.startup.clone();
        std::sync::Arc::make_mut(snap.state.as_mut().unwrap())
            .cloud
            .get_or_insert_default()
            .email = Some("a@example.org".into());
        s.receive(snap);
        s.settings.prefs.pure_black = true;
        for (email, epoch) in [
            (None, 0),
            (Some("b@example.org"), 0),
            (Some("b@example.org"), 1),
        ] {
            open_edit(&mut s);
            s.book_detail.edit.title = TextEdit::new("private edit");
            s.search = TextEdit::new("private search");
            s.settings.search = TextEdit::new("private settings");
            let mut snap = s.startup.clone();
            let model = std::sync::Arc::make_mut(snap.state.as_mut().unwrap());
            model.cloud.get_or_insert_default().email = email.map(String::from);
            model.account_epoch = epoch;
            let revision = s.account_revision;
            s.receive(snap);
            assert!(s.account_revision > revision);
            assert!(s.book_detail.dialog.is_none() && s.book_detail.edit.title.text.is_empty());
            assert!(s.search.text.is_empty() && s.settings.search.text.is_empty());
            assert!(
                s.settings.prefs.pure_black && s.startup.state.as_ref().unwrap().book.is_some()
            );
        }
    }

    #[test]
    fn another_opening_retires_the_selection_but_keeps_the_page() {
        let mut s = State::default();
        fixture::install(&mut s, "en", fixture::model(fixture::Kind::Remote, 32));
        let mut model = s.startup.state.as_deref().unwrap().clone();
        on_state(&mut s, &model);
        s.book_detail.scroll_y = 900.;
        s.book_detail.filter = Filter::Unread;
        s.book_detail.query = TextEdit::new("storm");
        s.book_detail.description_open = true;
        s.book_detail.selecting = true;
        s.book_detail.selected.insert("chapter".into());
        s.book_detail.dialog = Some(BookDialog::DeleteChapters(vec!["chapter".into()], false));
        model.chapter_session = "next:0".into();
        on_state(&mut s, &model);
        let ui = &s.book_detail;
        assert!(ui.dialog.is_none() && !ui.selecting && ui.selected.is_empty());
        assert_eq!((ui.scroll_y, ui.query.text.as_str()), (900., "storm"));
        assert!(ui.filter == Filter::Unread && ui.description_open);
    }

    #[test]
    fn book_popovers_move_focus_and_return_it_on_escape() {
        for (trigger, focus) in [("bd-rate", "bd-rate-8"), ("bd-bulk", "input")] {
            let mut rt = runtime(
                |s| fixture::install(s, "en", fixture::model(fixture::Kind::Local, 64)),
                (960., 720.),
            );
            let settle = |rt: &mut rune::Runtime<State>| {
                rt.frame(0.03);
                rt.settle_all();
                rt.frame(0.02);
            };
            settle(&mut rt);
            rt.click(trigger);
            settle(&mut rt);
            if trigger == "bd-bulk" {
                rt.click("bd-bulk-jump");
                settle(&mut rt);
            }
            assert_eq!(rt.presented_focus_key(), Some(focus));
            rt.key(rune::Key::Escape.into());
            settle(&mut rt);
            assert!(!rt.state.book_detail.blocking());
            assert_eq!(rt.presented_focus_key(), Some(trigger));
        }
    }

    #[test]
    fn dirty_edit_owns_shortcuts_and_menu_until_dismissal() {
        let mut rt = runtime(scene_remote, (960., 720.));
        rt.update(|s, _| {
            open_edit(s);
            s.book_detail.edit.title = TextEdit::new("unsaved");
        });
        rt.frame(0.);
        for key in [
            rune::Key::Command('3'),
            rune::Key::Command('f'),
            rune::Key::Text("?".into()),
        ] {
            let cmd = matches!(key, rune::Key::Command(_));
            rt.key(rune::KeyEvent {
                key,
                mods: rune::Mods {
                    cmd,
                    ..Default::default()
                },
            });
            rt.frame(0.);
            assert!(matches!(rt.state.route, Route::BookDetail(_)));
            assert!(rt.state.modals.dialog.is_none());
            assert!(!rt.state.menu_enabled("view.library"));
            assert_eq!(rt.state.book_detail.edit.title.text, "unsaved");
        }
    }

    #[test]
    fn share_link_is_public_and_independent_of_metadata() {
        let mut book = SavedBook {
            source_id: "1".into(),
            ..Default::default()
        };
        for url in [
            "file:///novel",
            "http://127.0.0.1/book",
            "http://localhost/book",
            "https://reader@example.org/book",
            "/chapter",
        ] {
            book.web_url = Some(url.into());
            assert!(share_url(&book).is_none());
        }
        book.web_url = Some("https://books.example.org/book?q=3".into());
        assert_eq!(share_url(&book), book.web_url);
        book.source_id = "0".into();
        assert!(share_url(&book).is_none());
        let rt = runtime(
            |s| {
                fixture::install(s, "en", fixture::model(fixture::Kind::Local, 30));
                s.book_detail.dialog = Some(BookDialog::Share);
            },
            (960., 720.),
        );
        assert!(rt.find("bd-share-copy").is_none());
        for key in [
            "bd-share-text",
            "bd-share-save",
            "bd-share-image",
            "bd-share-card",
        ] {
            assert!(rt.find(key).is_some(), "{key}");
        }
    }

    #[test]
    fn jump_reports_invalid_and_filtered_targets_before_reveal() {
        let mut rt = runtime(
            |s| fixture::install(s, "en", fixture::model(fixture::Kind::Local, 64)),
            (960., 720.),
        );
        rt.update(|s, tx| {
            s.book_detail.jump_open = true;
            s.book_detail.jump = TextEdit::new("99999");
            jump_to_number(s, tx);
            assert!(s.book_detail.jump_error.is_some() && s.book_detail.jump_open);
            s.book_detail.query = TextEdit::new("no match");
            s.book_detail.jump = TextEdit::new("40");
            jump_to_number(s, tx);
            assert_eq!(
                s.book_detail.jump_error,
                Some(s.i18n.t_args("detail.chapterHidden", &[("number", "40")]))
            );
            let url = s.book_detail.filtered_jump.clone().unwrap();
            s.book_detail.query = TextEdit::default();
            locate(s, tx, url.clone(), None);
            assert_eq!(s.book_detail.highlight, Some(url));
            assert!(!s.book_detail.jump_open);
        });
    }

    #[test]
    fn detail_covers_are_bounded_and_dropped_on_restart() {
        let mut s = State::default();
        scene_remote(&mut s);
        let mut model = (**s.startup.state.as_ref().unwrap()).clone();
        let m = model.migration.get_or_insert_default();
        for id in 0..100 {
            m.results.push(grimoire_core::MigrationResult {
                source_id: format!("source-{id}"),
                novels: vec![grimoire_core::Novel {
                    thumbnail_url: Some(format!("cover-{id}")),
                    ..Default::default()
                }],
                ..Default::default()
            });
        }
        let book = model.book.as_ref().unwrap();
        let active = active_covers(&model, book, &[], 0);
        assert_eq!(active.len(), MAX_DETAIL_COVERS - 1);
        assert!(!active.contains("cover-99"));
        let last = active_covers(&model, book, &[], 4);
        assert!(last.contains("cover-99"));
        assert!(!last.contains("cover-0"));
        let picked = ["source-99".to_string()];
        let filtered = active_covers(&model, book, &picked, 0);
        assert!(filtered.contains("cover-99"));
        assert!(!filtered.contains("cover-0"));
        let url = book.novel.thumbnail_url.as_deref().unwrap();
        assert!(active.contains(url));
        s.book_detail
            .covers
            .slots
            .insert(url.into(), Cover::Loading);
        let mut next = s.startup.clone();
        next.generation += 1;
        s.receive(next);
        assert!(s.book_detail.covers.slots.is_empty());
    }

    #[test]
    fn delayed_last_copy_never_changes_book_or_survives_navigation() {
        let mut s = State::default();
        scene_delete_warning(&mut s);
        let key = ident(&s).unwrap();
        let seq = s.deletion_seq;
        assert!(deletion_current(&s, seq, &key));
        let mut model = (**s.startup.state.as_ref().unwrap()).clone();
        model.book.as_mut().unwrap().novel_url = "second".into();
        let mut snap = s.startup.clone();
        snap.state = Some(std::sync::Arc::new(model));
        s.receive(snap);
        assert!(!deletion_current(&s, seq, &key));
        assert!(s.book_detail.dialog.is_none());
        scene_delete_warning(&mut s);
        assert!(!deletion_current(&s, seq, &key));
        let seq = s.deletion_seq;
        s.send(Command::Back);
        assert!(!deletion_current(&s, seq, &key));
        assert!(s.book_detail.dialog.is_none());
        s.route = Route::Library;
        assert!(!deletion_current(&s, s.deletion_seq, &key));
    }
    #[test]
    fn mark_all_keeps_full_readable_scope() {
        let mut chapters = fixture::chapters(4);
        for (idx, ch) in chapters.iter_mut().enumerate() {
            ch.locked = idx == 3;
            ch.read = Some(idx != 1);
        }
        let all = readable_urls(&chapters);
        assert_eq!(all.len(), 3);
        assert!(all.contains(&chapters[1].url));
        assert!(!all.contains(&chapters[3].url));
        let single = Command::MarkChaptersRead {
            chapter_urls: vec![chapters[1].url.clone()],
            read: true,
        };
        assert_eq!(
            serde_json::json!(single)["params"]["chapterUrls"]
                .as_array()
                .unwrap()
                .len(),
            1
        );
    }
    #[test]
    fn download_refusal_and_transport_are_failures_but_cancel_is_not() {
        assert!(!locker_failed(Ok(None)));
        assert!(!locker_failed(Ok(Some(true))));
        assert!(locker_failed(Ok(Some(false))));
        assert!(locker_failed(Err("offline".into())));
    }
    #[test]
    fn alert_patch_omits_unchanged_fields() {
        let cmd = Command::SetNewChapterAlerts {
            source_id: "1".into(),
            novel_url: "novel".into(),
            notify: None,
            notify_locked: Some(true),
            auto_download: None,
        };
        assert_eq!(
            serde_json::json!(cmd)["params"],
            serde_json::json!({"sourceId":"1","novelUrl":"novel","notifyLocked":true})
        );
    }

    #[test]
    fn overflow_menu_puts_download_again_right_above_delete() {
        let rt = runtime(scene_local_menu, (1280., 800.));
        let order = [
            "bd-menu-edit",
            "bd-menu-export",
            "bd-menu-migrate",
            "bd-menu-share",
            "bd-menu-again",
            "bd-menu-delete-download",
        ];
        let ys: Vec<f32> = order.iter().map(|k| y(&rt, k)).collect();
        assert!(ys.windows(2).all(|w| w[0] < w[1]), "{ys:?}");
        let (again, delete) = (ys[4], ys[5]);
        assert!(delete - again < 40., "nothing sits between them");
        // The Book Locker line sits in the hero, not in the menu.
        assert!(rt.find("bd-menu-locker-delete").is_none());
    }

    #[test]
    fn paused_source_epub_opens_the_queue_instead_of_spinning() {
        let mut model = fixture::model(fixture::Kind::Remote, 0);
        model.cloud = None;
        let book = model.book.as_mut().unwrap();
        book.chapter_listing = Some(grimoire_core::ChapterListing {
            waiting: Some("queue.paused".into()),
            ..Default::default()
        });
        let mut s = State::default();
        let facts = Facts::new(&s, &model, model.book.as_ref().unwrap());
        assert_eq!(facts.primary(), Some(Primary::ShowQueue));
        assert!(facts.primary_enabled());
        assert!(!facts.refreshing);
        fixture::install(&mut s, "en", model);
        let nodes = crate::views::updates::tests::capture("epub-paused", s, 1280, false);
        assert!(nodes.iter().any(|node| node.to_string().contains("Paused")));
    }

    #[test]
    fn remote_book_continues_in_one_tap_without_a_chapters_heading() {
        let rt = runtime(scene_remote, (1280., 800.));
        assert!(rt.find("bd-primary").is_some());
        assert!(rt.find("bd-chapters-heading").is_none());
        assert!(rt.find("bd-filters").is_none());
        assert!(rt.find("bd-chapter-search").is_none());
        let s = &rt.state;
        let model = s.startup.state.as_ref().unwrap();
        let book = model.book.as_ref().unwrap();
        let f = Facts::new(s, model, book);
        assert_eq!(f.primary_label(s), "Continue chapter 15");
        assert!(f.summary_only());
    }

    #[test]
    fn local_book_lists_chapters_and_hides_novel_updates_by_default() {
        let rt = runtime(scene_local_menu, (1280., 800.));
        assert!(rt.find("bd-chapters-heading").is_some());
        assert!(rt.find("bd-filters").is_some());
        assert!(rt.find("bd-nu").is_none(), "opt-in section stays hidden");
    }

    #[test]
    fn novel_updates_opt_in_changes_sidebar_and_book_together() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| fixture::install(s, "en", fixture::model(fixture::Kind::Local, 34)));
        rt.frame(0.);
        assert!(rt.find("nu.title").is_none() && rt.find("bd-nu").is_none());
        for on in [true, false] {
            rt.update(|s, _| super::super::settings::save(s, |p| p.show_novel_updates = on));
            rt.frame(0.);
            assert_eq!(rt.find("nu.title").is_some(), on);
            assert_eq!(rt.find("bd-nu").is_some(), on);
        }
    }

    #[test]
    fn delete_last_copy_copy_matches_each_case() {
        let i = grimoire_i18n::I18n::new("en");
        assert_eq!(
            i.t(delete_message_key("only")),
            "This is the only copy of the book. Your reading place and marks will stay."
        );
        assert_eq!(
            i.t(delete_message_key("other")),
            "Your Book Locker has another edition of this book. Your reading place and marks will stay."
        );
        assert_eq!(
            i.t(delete_message_key("unknown")),
            "Couldn't check your Book Locker. This may be the only copy of the book. Your reading place and marks will stay."
        );
    }

    #[test]
    fn pause_alerts_name_the_account_state() {
        assert_eq!(
            pause_keys(CloudPause::PlanEnded),
            ("cloud.pausedTitle", Some("cloud.pausedBody"))
        );
        assert_eq!(
            pause_keys(CloudPause::Device),
            ("cloud.deviceOffTitle", Some("cloud.deviceOffBody"))
        );
        let i = grimoire_i18n::I18n::new("en");
        assert_eq!(i.t("cloud.pausedTitle"), "Sync is paused");
        assert_eq!(i.t("cloud.deviceOffTitle"), "This device isn't syncing");
    }

    #[test]
    fn shift_range_uses_display_order_and_previous_uses_reading_order() {
        let mut s = State::default();
        let mut m = fixture::model(fixture::Kind::Local, 2000);
        let book = m.book.as_mut().unwrap();
        book.chapter_sort_order = ChapterSort::NumberDesc;
        book.chapters.as_mut().unwrap()[10].locked = true;
        fixture::install(&mut s, "en", m);
        select_chapter(&mut s, "/treasure-island/5", false);
        select_chapter(&mut s, "/treasure-island/1500", true);
        assert_eq!(s.book_detail.selected.len(), 1495);
        assert!(!s.book_detail.selected.contains("/treasure-island/10"));
        let urls = previous_urls(chapters(&s), "/treasure-island/11");
        assert_eq!(urls.len(), 11);
        assert_eq!(urls.last().unwrap(), "/treasure-island/11");
        assert!(previous_urls(chapters(&s), "gone").is_empty());
        s.book_detail.filter = Filter::Unread;
        s.book_detail.selected.clear();
        select_chapter(&mut s, "/treasure-island/16", false);
        select_chapter(&mut s, "/treasure-island/14", true);
        assert_eq!(s.book_detail.selected.len(), 3);
    }

    #[test]
    fn scroll_reveals_sticky_title_and_back_to_top_and_row_actions() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(false, 1.));
        rt.update(|s, _| fixture::install(s, "en", fixture::model(fixture::Kind::Local, 2000)));
        rt.frame(0.);
        assert!(rt.find("bd-sticky-title").is_none() && rt.find("bd-top").is_none());
        rt.update(|_, tx| tx.scroll_to_instant("bd-scroll", 0., 2400.));
        for _ in 0..4 {
            rt.frame(0.);
        }
        assert!(rt.find("bd-sticky-title").is_some() && rt.find("bd-top").is_some());
        let key = rt
            .elements()
            .into_iter()
            .find(|e| {
                e.rect[1] > 200.
                    && e.rect[1] < 560.
                    && e.key
                        .as_deref()
                        .is_some_and(|k| k.starts_with("bd-ch-more-"))
            })
            .unwrap()
            .key
            .unwrap();
        rt.click(&key);
        assert!(rt.find("bd-previous-read").is_some() && rt.find("bd-previous-unread").is_some());
        rt.click("bd-previous-unread");
        assert!(rt.state.book_detail.chapter_menu.is_none());
        rt.click("bd-top");
        for _ in 0..60 {
            rt.frame(1. / 60.);
        }
        assert!(rt.find("bd-top").is_none() && rt.find("bd-sticky-title").is_none());
    }

    #[test]
    fn two_thousand_chapters_build_only_the_visible_rows() {
        let mut rt = crate::desktop().headless_runtime((1280., 800.), Env::new(true, 1.));
        rt.update(|s, _| {
            fixture::install(s, "en", fixture::model(fixture::Kind::Local, 2000));
        });
        rt.frame(0.);
        let rows = (0..2000)
            .filter(|n| rt.find(&format!("bd-ch-/treasure-island/{n}")).is_some())
            .count();
        assert!(rows > 5 && rows < 40, "{rows} rows built");
        assert!(rt.find("bd-ch-/treasure-island/1999").is_none());
    }

    #[test]
    fn arabic_mirrors_the_page_without_overflow() {
        for (scene, rtl) in [
            (scene_local_menu as fn(&mut State), false),
            (scene_arabic, true),
        ] {
            let rt = runtime(scene, (960., 720.));
            let (sidebar, _) = rt.find("sidebar").unwrap();
            let (content, _) = rt.find("content").unwrap();
            assert_eq!(sidebar > content, rtl);
            let (cover, _) = rt.find("bd-cover").unwrap();
            let (info, _) = rt.find("bd-info").unwrap();
            assert_eq!(cover > info, rtl, "cover sits at the leading edge");
        }
    }

    #[test]
    fn chapter_numbers_and_matching() {
        let list = fixture::chapters(3);
        assert_eq!(chapter_numbers(&list), vec![Some(1.), Some(2.), Some(3.)]);
        assert!(matches_chapter("The Black Spot", Some(3.), "black"));
        assert!(matches_chapter("The Black Spot", Some(3.), "3"));
        assert!(!matches_chapter("The Black Spot", Some(3.), "sea"));
    }

    #[test]
    fn every_key_in_both_views_exists_in_every_locale() {
        let literal = regex::Regex::new(
            r#""((?:bookLocker|cloud|common|detail|library|migrate|nu|status|updates|share|reader|browse|webMenu|sourceBrowser|chapterList|queue|alerts|errors)\.[\w.]+)""#,
        ).unwrap();
        let mut keys = std::collections::BTreeSet::new();
        for (source, sentinel) in [
            (include_str!("book_detail.rs"), "bookLocker.deleteRemote"),
            (include_str!("migrate.rs"), "migrate.failure.FAILED"),
        ] {
            let scan = |source: &str| {
                source
                    .lines()
                    .take_while(|line| line.trim() != "mod tests {")
                    .flat_map(|line| literal.captures_iter(line))
                    .map(|c| c[1].to_owned())
                    .collect::<std::collections::BTreeSet<_>>()
            };
            let scanned = scan(source);
            let lf = source.replace("\r\n", "\n");
            assert_eq!(scan(&lf), scan(&lf.replace('\n', "\r\n")));
            assert!(!scanned.contains("migrate.rs"));
            assert!(scanned.contains(sentinel), "{sentinel} not collected");
            keys.extend(scanned);
        }
        for &locale in grimoire_i18n::LOCALES {
            let i = grimoire_i18n::I18n::new(locale);
            for k in &keys {
                // A missing key renders as the key itself.
                assert_ne!(i.t(k), *k, "{locale}: {k}");
            }
        }
    }
}
