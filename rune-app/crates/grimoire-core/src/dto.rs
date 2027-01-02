//! The JVM state projection from DaemonMain, CloudAccountRpc and src/api/types.ts.
//! Source IDs are decimal strings on the wire. Keep them lossless, including negative IDs.
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const UNCATEGORIZED_ID: i64 = -1;

#[derive(Clone, Debug, Eq, Hash, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BookRef {
    pub source_id: String,
    pub novel_url: String,
}

impl From<&SavedBook> for BookRef {
    fn from(book: &SavedBook) -> Self {
        Self {
            source_id: book.source_id.clone(),
            novel_url: book.novel_url.clone(),
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(untagged)]
pub enum FilterState {
    Text(String),
    Checked(bool),
    Index(i64),
    Sort(SortValue),
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum ReaderPage {
    Text {
        ordinal: i64,
        text: String,
        html: Option<String>,
    },
    Image {
        ordinal: i64,
        url: String,
    },
    Separator {
        ordinal: i64,
    },
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(
    tag = "kind",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub enum TopOfPage {
    Start,
    End,
    Text { ordinal: i64, letter: i64 },
    Image { ordinal: i64, scrolled_past: f64 },
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(
    tag = "kind",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub enum PlaceOffer {
    Opened,
    Further {
        fraction: f64,
        percent: f64,
    },
    Finished {
        has_next: bool,
        is_immediate_next: Option<bool>,
    },
    OtherChapter {
        chapter_url: String,
        name: String,
    },
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ViewName {
    #[default]
    #[serde(rename = "LIBRARY")]
    Library,
    #[serde(rename = "UPDATES")]
    Updates,
    #[serde(rename = "DOWNLOADS")]
    Downloads,
    #[serde(rename = "BROWSE")]
    Browse,
    #[serde(rename = "BOOK")]
    Book,
    #[serde(rename = "READER")]
    Reader,
    #[serde(rename = "HISTORY")]
    History,
    #[serde(rename = "EXTENSIONS")]
    Extensions,
    #[serde(rename = "SETTINGS")]
    Settings,
    #[serde(rename = "NOVEL_UPDATES")]
    NovelUpdates,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ThemeMode {
    #[default]
    #[serde(rename = "SYSTEM")]
    System,
    #[serde(rename = "LIGHT")]
    Light,
    #[serde(rename = "DARK")]
    Dark,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ColorTheme {
    #[default]
    #[serde(rename = "OCEAN")]
    Ocean,
    #[serde(rename = "DEFAULT")]
    Default,
    #[serde(rename = "GRIMOIRE")]
    Grimoire,
    #[serde(rename = "SUNSET")]
    Sunset,
    #[serde(rename = "FOREST")]
    Forest,
    #[serde(rename = "ROSE")]
    Rose,
    #[serde(rename = "MIDNIGHT")]
    Midnight,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum BrowseMode {
    #[default]
    #[serde(rename = "POPULAR")]
    Popular,
    #[serde(rename = "LATEST")]
    Latest,
    #[serde(rename = "SEARCH")]
    Search,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum FilterKind {
    #[default]
    #[serde(rename = "HEADER")]
    Header,
    #[serde(rename = "SEPARATOR")]
    Separator,
    #[serde(rename = "TEXT")]
    Text,
    #[serde(rename = "CHECKBOX")]
    Checkbox,
    #[serde(rename = "TRISTATE")]
    Tristate,
    #[serde(rename = "SELECT")]
    Select,
    #[serde(rename = "GROUP")]
    Group,
    #[serde(rename = "SORT")]
    Sort,
    #[serde(rename = "UNSUPPORTED")]
    Unsupported,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ReaderFont {
    #[default]
    #[serde(rename = "DEFAULT")]
    Default,
    #[serde(rename = "SERIF")]
    Serif,
    #[serde(rename = "MONOSPACE")]
    Monospace,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ReaderColorTheme {
    #[default]
    #[serde(rename = "LIGHT")]
    Light,
    #[serde(rename = "SEPIA")]
    Sepia,
    #[serde(rename = "DARK")]
    Dark,
    #[serde(rename = "BLACK")]
    Black,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ReaderTextAlign {
    #[default]
    #[serde(rename = "AUTO")]
    Auto,
    #[serde(rename = "LEFT")]
    Left,
    #[serde(rename = "RIGHT")]
    Right,
    #[serde(rename = "CENTER")]
    Center,
    #[serde(rename = "JUSTIFY")]
    Justify,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ChapterSort {
    #[default]
    #[serde(rename = "NUMBER_ASC")]
    NumberAsc,
    #[serde(rename = "NUMBER_DESC")]
    NumberDesc,
    #[serde(rename = "DATE_ASC")]
    DateAsc,
    #[serde(rename = "DATE_DESC")]
    DateDesc,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum MarkAsReadStrategy {
    #[default]
    #[serde(rename = "PERCENT")]
    Percent,
    #[serde(rename = "PARAGRAPHS_FROM_END")]
    ParagraphsFromEnd,
    #[serde(rename = "AT_END")]
    AtEnd,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ExtensionStatus {
    #[default]
    #[serde(rename = "INSTALLED")]
    Installed,
    #[serde(rename = "UPDATE")]
    Update,
    #[serde(rename = "AVAILABLE")]
    Available,
    #[serde(rename = "INCOMPATIBLE")]
    Incompatible,
    #[serde(rename = "CONFLICT")]
    Conflict,
    #[serde(rename = "UNAVAILABLE")]
    Unavailable,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum SourceSettingType {
    #[default]
    #[serde(rename = "SWITCH")]
    Switch,
    #[serde(rename = "TEXT")]
    Text,
    #[serde(rename = "PASSWORD")]
    Password,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum UpdateIssueSeverity {
    #[default]
    #[serde(rename = "WARNING")]
    Warning,
    #[serde(rename = "ERROR")]
    Error,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum DownloadChapterState {
    #[default]
    #[serde(rename = "DOWNLOADING")]
    Downloading,
    #[serde(rename = "QUEUED")]
    Queued,
    #[serde(rename = "DOWNLOADED")]
    Downloaded,
    #[serde(rename = "FAILED")]
    Failed,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum NuMatchStatus {
    #[default]
    #[serde(rename = "LOADING")]
    Loading,
    #[serde(rename = "MATCHED")]
    Matched,
    #[serde(rename = "AMBIGUOUS")]
    Ambiguous,
    #[serde(rename = "NOT_FOUND")]
    NotFound,
    #[serde(rename = "ERROR")]
    Error,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum NuTab {
    #[default]
    #[serde(rename = "SEARCH")]
    Search,
    #[serde(rename = "BOOKMARKS")]
    Bookmarks,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum BookFileProblem {
    #[default]
    #[serde(rename = "tooLarge")]
    TooLarge,
    #[serde(rename = "storageFull")]
    StorageFull,
    #[serde(rename = "planEnded")]
    PlanEnded,
    #[serde(rename = "blocked")]
    Blocked,
    #[serde(rename = "unavailable")]
    Unavailable,
    #[serde(rename = "notFound")]
    NotFound,
    #[serde(rename = "damaged")]
    Damaged,
    #[serde(rename = "unreadable")]
    Unreadable,
    #[serde(rename = "invalidEpub")]
    InvalidEpub,
    #[serde(rename = "failed")]
    Failed,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum CloudPause {
    #[default]
    #[serde(rename = "PLAN_ENDED")]
    PlanEnded,
    #[serde(rename = "DEVICE")]
    Device,
    #[serde(rename = "UNKNOWN")]
    Unknown,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SortValue {
    pub index: i64,
    pub ascending: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FilterEntry {
    pub kind: FilterKind,
    pub name: String,
    pub state: Option<FilterState>,
    pub default: Option<FilterState>,
    pub values: Vec<String>,
    pub children: Vec<FilterEntry>,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum BrowseFiltersStatus {
    #[default]
    #[serde(rename = "READY")]
    Ready,
    #[serde(rename = "NEEDS_LOAD")]
    NeedsLoad,
    #[serde(rename = "LOADING")]
    Loading,
    #[serde(rename = "LOADED")]
    Loaded,
    #[serde(rename = "ERROR")]
    Error,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowseFilters {
    pub status: BrowseFiltersStatus,
    pub error: Option<String>,
    pub applied: bool,
    pub active_count: i64,
    pub search_with_filters: bool,
    pub entries: Vec<FilterEntry>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowseSource {
    pub source_id: String,
    pub name: String,
    pub lang: String,
    pub adult: bool,
    pub web: Option<SourceWeb>,
    pub has_session_cookies: Option<bool>,
    pub pkg: Option<String>,
    pub configurable: Option<bool>,
    pub epub: Option<bool>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceSettingField {
    pub key: String,
    pub r#type: SourceSettingType,
    pub title: String,
    pub summary: Option<String>,
    pub default: String,
    pub value: String,
    pub is_default: bool,
    pub has_value: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Validation {
    pub running: bool,
    pub success: bool,
    pub message: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceSettingsPanel {
    pub source_id: String,
    pub pkg: String,
    pub name: String,
    pub fields: Vec<SourceSettingField>,
    pub can_validate: bool,
    pub problem: Option<String>,
    pub validation: Option<Validation>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceWeb {
    pub base_url: String,
    pub site: String,
    pub login_url: Option<String>,
    pub login_success_url: Option<String>,
    pub mirror_sites: Option<Vec<String>>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowserChallenge {
    pub url: String,
    pub site: String,
    pub retryable: bool,
    pub error: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Category {
    pub id: i64,
    pub name: String,
    pub sort_order: i64,
    pub is_default: bool,
    pub is_hidden: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelOverrides {
    pub title: Option<String>,
    pub author: Option<String>,
    pub description: Option<String>,
    pub status: Option<String>,
    pub genres: Option<Vec<String>>,
    pub custom_cover_url: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Novel {
    pub url: String,
    pub title: String,
    pub lang: String,
    pub thumbnail_url: Option<String>,
    pub author: Option<String>,
    pub description: Option<String>,
    pub status: String,
    pub genres: Vec<String>,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ChapterQueueStatus {
    #[default]
    #[serde(rename = "DOWNLOADING")]
    Downloading,
    #[serde(rename = "QUEUED")]
    Queued,
    #[serde(rename = "FAILED")]
    Failed,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Chapter {
    #[serde(default)]
    pub withheld: bool,
    pub url: String,
    pub name: String,
    pub chapter_number: f64,
    pub upload_date: i64,
    pub locked: bool,
    pub downloaded: Option<bool>,
    pub read: Option<bool>,
    pub incognito_read: Option<bool>,
    pub queue_status: Option<ChapterQueueStatus>,
    pub progress: Option<f64>,
    pub web_url: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReadPosition {
    pub chapter_url: String,
    pub paragraph: i64,
    pub offset: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecoveryItem {
    pub id: i64,
    pub title: String,
    pub url: String,
    pub has_copy: bool,
    #[serde(default)]
    pub read: Option<bool>,
    #[serde(default)]
    pub place: bool,
    pub reason: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedBook {
    #[serde(default)]
    pub recovery: Vec<RecoveryItem>,
    pub source_original: Option<bool>,
    pub source_id: String,
    pub novel_url: String,
    pub novel: Novel,
    pub source_novel: Novel,
    pub overrides: NovelOverrides,
    pub favorite: bool,
    pub category_id: Option<i64>,
    pub last_read_at: i64,
    pub last_updated: i64,
    pub added_at: i64,
    pub user_rating: Option<i64>,
    pub reader_text_align: ReaderTextAlign,
    pub chapter_sort_order: ChapterSort,
    pub total_chapters: i64,
    pub downloaded_count: i64,
    pub read_count: i64,
    pub unread_count: i64,
    pub locked_count: i64,
    pub resume_chapter_url: Option<String>,
    pub continue_chapter_url: Option<String>,
    pub started: bool,
    pub position: Option<ReadPosition>,
    pub chapters: Option<Vec<Chapter>>,
    pub alerts: NewChapterAlerts,
    pub chapter_listing: Option<ChapterListing>,
    pub source_name: Option<String>,
    pub web_url: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChapterListing {
    pub waiting: Option<String>,
    pub loading: bool,
    pub error: Option<String>,
    pub empty: bool,
    pub unsupported: bool,
    pub source_name: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RestoreViewport {
    pub index: i64,
    pub offset: i64,
    pub end: bool,
    pub fraction: Option<f64>,
    pub top: Option<TopOfPage>,
    pub place: Option<f64>,
    pub seq: Option<i64>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistoryEntry {
    pub id: i64,
    pub source_id: String,
    pub novel_url: String,
    pub chapter_url: String,
    pub novel_title: String,
    pub chapter_title: String,
    pub chapter_number: Option<f64>,
    pub opened_at_millis: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionItem {
    pub pkg: String,
    pub source_id: Option<String>,
    pub name: String,
    pub lang: String,
    pub installed_version: Option<String>,
    pub available_version: Option<String>,
    pub repository: String,
    pub status: ExtensionStatus,
    pub reason: Option<String>,
    pub adult: bool,
    pub icon_url: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionInstallProgress {
    pub repository: String,
    pub pkg: String,
    pub bytes_read: i64,
    pub total_bytes: i64,
    pub error: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RepositoryView {
    pub id: String,
    pub index_url: String,
    pub enabled: bool,
    pub builtin: bool,
    pub refreshed: bool,
    pub fingerprint: Option<String>,
    pub name: Option<String>,
    pub verified: bool,
    pub extension_count: i64,
    pub problem: Option<String>,
    pub local_only: Option<bool>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncedExtensionItem {
    pub pkg: String,
    pub name: String,
    pub lang: String,
    pub version: Option<String>,
    pub icon_url: Option<String>,
    pub adult: Option<bool>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncedRepoOffer {
    pub token: String,
    pub reviewed: bool,
    pub index_url: Option<String>,
    pub conflict: Option<bool>,
    pub warning: Option<bool>,
    pub repo_id: String,
    pub name: String,
    pub address: Option<String>,
    pub host: Option<String>,
    pub official: bool,
    pub already_enrolled: bool,
    pub verified: Option<bool>,
    pub fingerprint: Option<String>,
    pub extensions: Vec<SyncedExtensionItem>,
    pub unavailable_count: Option<i64>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionSyncOffersState {
    pub offers: Vec<SyncedRepoOffer>,
    pub hidden_count: i64,
    pub restore_token: String,
    pub unavailable_on_desktop_count: Option<i64>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingRepository {
    pub offer_token: Option<String>,
    pub id: String,
    pub index_url: String,
    pub fingerprint: Option<String>,
    pub name: Option<String>,
    pub verified: bool,
    pub extension_count: i64,
    pub warning: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateEntry {
    pub id: i64,
    pub source_id: String,
    pub novel_url: String,
    pub chapter_url: String,
    pub novel_title: String,
    pub thumbnail_url: Option<String>,
    pub chapter_name: String,
    pub chapter_number: f64,
    pub found_at: i64,
    pub locked: bool,
    pub unlocked: bool,
    pub read: bool,
    pub downloaded: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateIssue {
    pub source_id: String,
    pub novel_url: String,
    pub novel_title: String,
    pub severity: UpdateIssueSeverity,
    pub message: String,
    pub list_kept: bool,
    pub occurred_at: i64,
    pub retrying: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryUpdateProgress {
    pub done: i64,
    pub total: i64,
    pub current: Option<String>,
    pub category_id: Option<i64>,
    pub downloading: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryUpdateSummary {
    pub finished_at: i64,
    pub checked: i64,
    pub new_chapters: i64,
    pub warnings: i64,
    pub errors: i64,
    pub cancelled: bool,
    pub failed: bool,
    pub category_id: Option<i64>,
    pub targeted: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryUpdateSettings {
    pub update_on_launch: bool,
    pub auto_update: bool,
    pub interval_hours: i64,
    pub concurrency: i64,
    pub skip_completed: bool,
    #[serde(default)]
    pub skip_unread: bool,
    #[serde(default)]
    pub skip_started: bool,
    #[serde(default)]
    pub update_categories: Vec<i64>,
    pub preferred_minutes: Option<i64>,
    pub next_at: Option<i64>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NewChapterAlerts {
    pub notify: bool,
    pub notify_locked: bool,
    pub auto_download: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChapterAlert {
    pub id: i64,
    pub source_id: String,
    pub novel_url: String,
    pub title: String,
    pub readable: i64,
    pub locked: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutoBackupSettings {
    pub enabled: bool,
    pub folder: String,
    pub interval_hours: i64,
    pub next_at: Option<i64>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadRunSummary {
    pub finished_at: i64,
    pub saved: i64,
    pub failed: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutoBackupStatus {
    pub at: i64,
    pub success: bool,
    pub message: String,
    pub file_name: Option<String>,
    pub skipped: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopAppearance {
    pub theme_mode: ThemeMode,
    pub color_theme: ColorTheme,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopReaderSettings {
    pub desktop_options: Option<serde_json::Value>,
    pub font_size: i64,
    pub line_height_times10: i64,
    pub paragraph_spacing: i64,
    pub font: ReaderFont,
    pub color_theme: Option<ReaderColorTheme>,
    pub text_align: ReaderTextAlign,
    pub show_chapter_percent: bool,
    pub show_book_percent: bool,
    pub grimoire_easter_egg: bool,
    pub mark_as_read_strategy: MarkAsReadStrategy,
    pub mark_as_read_threshold: i64,
    pub mark_as_read_paragraphs_from_end: i64,
    pub hide_inline_images: bool,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum DownloadQueueItemStatus {
    #[default]
    #[serde(rename = "QUEUED")]
    Queued,
    #[serde(rename = "FAILED")]
    Failed,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadQueueItem {
    pub id: String,
    pub source_id: String,
    pub novel_url: Option<String>,
    pub chapter_url: Option<String>,
    pub book_title: String,
    pub chapter_title: String,
    pub status: DownloadQueueItemStatus,
    pub error: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadQueue {
    pub paused: bool,
    pub queued: i64,
    pub failed: i64,
    pub saved: i64,
    pub page: i64,
    pub page_count: i64,
    pub active_id: Option<String>,
    pub active_ids: Option<Vec<String>>,
    pub concurrency: Option<i64>,
    pub items: Vec<DownloadQueueItem>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadTarget {
    pub source_id: String,
    pub novel_url: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub chapter_urls: Option<Vec<String>>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadChapter {
    pub url: String,
    pub name: String,
    pub state: DownloadChapterState,
    pub error: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelDownloads {
    pub notice: Option<String>,
    pub source_id: String,
    pub novel_url: String,
    pub title: String,
    pub thumbnail_url: Option<String>,
    pub counts: BTreeMap<DownloadChapterState, i64>,
    pub chapters: Option<Vec<DownloadChapter>>,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum SourceFailureKind {
    #[default]
    #[serde(rename = "BROWSER_CHECK")]
    BrowserCheck,
    #[serde(rename = "TIMEOUT")]
    Timeout,
    #[serde(rename = "UNREACHABLE")]
    Unreachable,
    #[serde(rename = "NO_CHAPTERS")]
    NoChapters,
    #[serde(rename = "UNREADABLE")]
    Unreadable,
    #[serde(rename = "FAILED")]
    Failed,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceFailure {
    pub kind: SourceFailureKind,
    pub url: Option<String>,
    pub site: Option<String>,
    pub detail: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationPreview {
    pub target_source_id: String,
    pub target_source_name: String,
    pub target_novel: Novel,
    pub target_chapter_count: i64,
    pub source_read_count: i64,
    pub matched_read_count: i64,
    pub source_updated_at: Option<i64>,
    pub target_updated_at: Option<i64>,
    pub source_next_chapter: Option<String>,
    pub target_next_chapter: Option<String>,
    pub target_first_chapter: Option<String>,
    pub names_differ: bool,
    pub needs_download: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationResult {
    pub source_id: String,
    pub name: String,
    pub failure: Option<SourceFailure>,
    pub novels: Vec<Novel>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationState {
    pub source_id: String,
    pub novel_url: String,
    pub query: String,
    pub candidates: Vec<String>,
    pub optional: Vec<String>,
    pub searching: Vec<String>,
    pub results: Vec<MigrationResult>,
    pub preview_loading: bool,
    pub preview: Option<MigrationPreview>,
    pub preview_failure: Option<SourceFailure>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchResult {
    pub source_id: String,
    pub name: String,
    pub error: Option<String>,
    pub novels: Vec<Novel>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GlobalSearch {
    pub query: String,
    pub pending: i64,
    pub skipped: i64,
    pub languages: Option<Vec<String>>,
    pub results: Vec<SearchResult>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BackupPreview {
    pub file_name: String,
    pub novels: i64,
    pub hidden_shelves: i64,
    pub local_books: i64,
    pub reader_preferences: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BookImportPreview {
    pub title: String,
    pub author: Option<String>,
    pub chapter_count: i64,
    pub in_library: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChapterDownload {
    pub book_title: String,
    pub chapter_title: String,
    pub done: i64,
    pub total: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReaderState {
    #[serde(default)]
    pub chapter_session: String,
    /// One opening of a view. Unlike `chapter_session`, a changed chapter list keeps it.
    #[serde(default)]
    pub opening_session: String,
    #[serde(default)]
    pub recovery_open: bool,
    #[serde(default)]
    pub upgrade_available: bool,
    #[serde(default)]
    pub omissions: i64,
    #[serde(default)]
    pub reviewed: i64,
    #[serde(default)]
    pub backup_review: bool,
    #[serde(default)]
    pub kept_complete: bool,
    #[serde(default)]
    pub partial_omissions: i64,
    #[serde(default)]
    pub omission_warning: bool,
    #[serde(default)]
    pub partial_export: bool,
    pub cloud: Option<CloudAccountState>,
    pub view: ViewName,
    pub book_origin: ViewName,
    pub busy: bool,
    pub offline: bool,
    pub error: Option<String>,
    pub source_name: Option<String>,
    pub history_recording: bool,
    pub has_hidden_shelves: bool,
    pub locked_novels: Option<Vec<String>>,
    pub hidden_shelves_unlocked: bool,
    pub hidden_shelf_pin_configured: bool,
    pub hidden_shelf_pin_synced: Option<bool>,
    pub browse_source: Option<String>,
    pub browse_mode: Option<BrowseMode>,
    pub browse_modes: Vec<BrowseMode>,
    pub browse_query: String,
    pub browse_page: i64,
    pub browse_has_more: bool,
    pub browse_filters: Option<BrowseFilters>,
    pub global_search: GlobalSearch,
    pub extension_notice: Option<String>,
    pub local_extension: Option<String>,
    #[serde(default)]
    pub account_epoch: u64,
    pub backup_mergeable: Option<i64>,
    pub backup_imports: Option<i64>,
    pub backup_notice: Option<String>,
    pub backup_preview: Option<BackupPreview>,
    pub book_import_preview: Option<BookImportPreview>,
    pub export_notice: Option<String>,
    pub position_notice: Option<String>,
    pub sources: Vec<BrowseSource>,
    pub known_source_names: Option<BTreeMap<String, String>>,
    pub categories: Vec<Category>,
    pub library: Vec<SavedBook>,
    pub novels: Vec<Novel>,
    pub book: Option<SavedBook>,
    pub chapter: Option<Chapter>,
    pub pages: Vec<ReaderPage>,
    pub place_offer: Option<PlaceOffer>,
    pub restore_viewport: Option<RestoreViewport>,
    pub history: Vec<HistoryEntry>,
    pub extension_rows: Vec<ExtensionItem>,
    pub extension_installs: Vec<ExtensionInstallProgress>,
    pub repositories: Vec<RepositoryView>,
    pub pending_repository: Option<PendingRepository>,
    pub extension_sync: Option<ExtensionSyncOffersState>,
    pub appearance: DesktopAppearance,
    pub reader_settings: DesktopReaderSettings,
    pub updates: Vec<UpdateEntry>,
    pub update_issues: Vec<UpdateIssue>,
    pub library_update: Option<LibraryUpdateProgress>,
    pub chapter_download: Option<ChapterDownload>,
    pub download_queue: Option<DownloadQueue>,
    pub downloads: Option<Vec<NovelDownloads>>,
    pub last_library_update: Option<LibraryUpdateSummary>,
    pub last_download_run: Option<DownloadRunSummary>,
    pub library_update_settings: LibraryUpdateSettings,
    pub auto_backup: AutoBackupSettings,
    pub last_auto_backup: Option<AutoBackupStatus>,
    pub auto_backup_running: bool,
    pub chapter_alerts: Vec<ChapterAlert>,
    pub migration: Option<MigrationState>,
    pub browser_challenge: Option<BrowserChallenge>,
    pub source_settings: Option<SourceSettingsPanel>,
    pub novel_updates: Option<NovelUpdatesState>,
    pub quick_view: Option<QuickView>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuSearchResult {
    pub title: String,
    pub slug: String,
    pub url: String,
    pub cover_url: Option<String>,
    pub rating: Option<f64>,
    pub language: Option<String>,
    pub stats: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuRelease {
    pub date: String,
    pub group: String,
    pub group_url: Option<String>,
    pub chapter: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuReview {
    pub id: String,
    pub author: String,
    pub rating: Option<f64>,
    pub date: Option<String>,
    pub progress: Option<String>,
    pub body: String,
    pub likes: Option<i64>,
    pub permalink: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Recommendation {
    pub title: String,
    pub url: String,
    pub slug: String,
    pub cover_url: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuSeries {
    pub slug: String,
    pub url: String,
    pub title: String,
    pub r#type: Option<String>,
    pub language: Option<String>,
    pub authors: Vec<String>,
    pub artists: Vec<String>,
    pub associated_names: Vec<String>,
    pub description: Option<String>,
    pub genres: Vec<String>,
    pub tags: Vec<String>,
    pub status: Option<String>,
    pub year: Option<String>,
    pub original_publishers: Vec<String>,
    pub english_publishers: Vec<String>,
    pub release_frequency: Option<String>,
    pub licensed: Option<bool>,
    pub completely_translated: Option<bool>,
    pub reading_list_count: Option<i64>,
    pub rating: Option<f64>,
    pub rating_votes: Option<i64>,
    pub cover_url: Option<String>,
    pub recommendations: Vec<Recommendation>,
    pub releases: Vec<NuRelease>,
    pub reviews: Vec<NuReview>,
    pub review_count: Option<i64>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuSearchState {
    pub query: String,
    pub loading: bool,
    pub searched: bool,
    pub error: Option<String>,
    pub results: Vec<NuSearchResult>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuBookmark {
    pub slug: String,
    pub url: String,
    pub title: String,
    pub cover_url: Option<String>,
    pub added_at: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuLink {
    pub source_id: String,
    pub novel_url: String,
    pub slug: String,
    pub title: Option<String>,
    pub linked_at: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NuBookInfo {
    pub source_id: String,
    pub novel_url: String,
    pub status: NuMatchStatus,
    pub error: Option<String>,
    pub series: Option<NuSeries>,
    pub candidates: Vec<NuSearchResult>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeriesPanel {
    pub slug: String,
    pub loading: bool,
    pub error: Option<String>,
    pub series: Option<NuSeries>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelUpdatesState {
    pub tab: NuTab,
    pub search: NuSearchState,
    pub link_search: NuSearchState,
    pub series: Option<SeriesPanel>,
    pub bookmarks: Vec<NuBookmark>,
    pub links: Vec<NuLink>,
    pub book: Option<NuBookInfo>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QuickView {
    pub id: i64,
    pub source_id: String,
    pub novel_url: String,
    pub listing_url: String,
    pub source_name: String,
    pub novel: Novel,
    pub chapter_count: Option<i64>,
    pub loading: bool,
    pub error: Option<String>,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum BookLockerFileTransfer {
    #[default]
    #[serde(rename = "uploading")]
    Uploading,
    #[serde(rename = "downloading")]
    Downloading,
    #[serde(rename = "deleting")]
    Deleting,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BookLockerFile {
    pub cloud_hash: Option<String>,
    pub local_matches_cloud: Option<bool>,
    pub can_upload: Option<bool>,
    pub chapter: Option<i64>,
    pub read: Option<i64>,
    pub local: bool,
    pub in_cloud: bool,
    pub size: Option<i64>,
    pub kept_local: bool,
    pub transfer: Option<BookLockerFileTransfer>,
    pub problem: Option<BookFileProblem>,
    pub upload: Option<bool>,
    pub delete: Option<bool>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BookLockerState {
    pub auto_download_book_locker: Option<bool>,
    pub auto_download_low_space: Option<bool>,
    pub auto_upload_source_books: Option<bool>,
    pub source_book_files: Option<bool>,
    pub enabled: Option<bool>,
    pub book_bytes: Option<i64>,
    pub limit_bytes: Option<i64>,
    pub trial: Option<bool>,
    pub max_file_bytes: i64,
    pub files: BTreeMap<String, BookLockerFile>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AccountMismatch {
    pub id: String,
    pub novels: i64,
    pub imported_books: i64,
    pub local_extensions: Option<bool>,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum ExtensionSyncLimitKind {
    #[default]
    #[serde(rename = "repos")]
    Repos,
    #[serde(rename = "sources")]
    Sources,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionSyncLimit {
    pub kind: ExtensionSyncLimitKind,
    pub limit: i64,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum SyncStatus {
    #[default]
    #[serde(rename = "off")]
    Off,
    #[serde(rename = "waiting")]
    Waiting,
    #[serde(rename = "syncing")]
    Syncing,
    #[serde(rename = "synced")]
    Synced,
    #[serde(rename = "failed")]
    Failed,
    #[serde(rename = "paused")]
    Paused,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudAccountState {
    pub email: Option<String>,
    pub name: Option<String>,
    pub loading: bool,
    pub signing_in: bool,
    pub error: Option<String>,
    pub sync_status: SyncStatus,
    pub last_synced_at: Option<i64>,
    pub rejected: Option<i64>,
    pub sync_error: Option<String>,
    pub sync_quota_code: Option<String>,
    pub sync_pause: Option<CloudPause>,
    pub sync_held_until: Option<i64>,
    pub sync_held_all: Option<bool>,
    pub live_updates_off: Option<bool>,
    pub account_mismatch: Option<AccountMismatch>,
    pub book_locker: Option<BookLockerState>,
    pub extension_sync_available: Option<bool>,
    pub extension_prompt_id: Option<String>,
    pub sync_extensions_enabled: Option<bool>,
    pub extension_sync_upgrade_prompt: Option<bool>,
    pub extension_sync_limit: Option<ExtensionSyncLimit>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppSettings {
    pub appearance: DesktopAppearance,
    pub reader_settings: DesktopReaderSettings,
    pub library_update_settings: LibraryUpdateSettings,
    pub auto_backup: AutoBackupSettings,
}

impl ReaderState {
    pub fn settings(&self) -> AppSettings {
        AppSettings {
            appearance: self.appearance.clone(),
            reader_settings: self.reader_settings.clone(),
            library_update_settings: self.library_update_settings.clone(),
            auto_backup: self.auto_backup.clone(),
        }
    }
}

/// Local to this installation. Only the reader and network subsets go to the local JVM.
#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct DesktopPreferences {
    pub custom_font: Option<String>,
    pub reader_rtl: Option<bool>,
    pub language: Option<String>,
    pub onboarding_dismissed: bool,
    pub cloud_intro_seen: bool,
    pub content_languages: Vec<String>,
    pub show_novel_updates: bool,
    pub close_to_tray: bool,
    pub pure_black: bool,
    pub reader_width: Option<String>,
    pub margins: Option<i64>,
    pub paginated: bool,
    pub keep_screen_on: bool,
    pub hide_chrome: bool,
    pub voice: Option<String>,
    pub cloud_speech: bool,
    pub cloud_voice: Option<String>,
    pub cloud_model: Option<String>,
    pub rate: Option<i64>,
    pub pitch: Option<i64>,
    pub auto_advance: bool,
    pub user_agent: String,
    pub doh: bool,
    // Older builds always serialized a placeholder systemProxy=false. Only the
    // new field represents user intent. Leave the old boolean absent on downgrade.
    #[serde(rename = "sourceSystemProxy", skip_serializing_if = "Option::is_none")]
    pub system_proxy: Option<bool>,
    pub timeout_seconds: Option<i64>,
    pub completed_tours: Vec<String>,
    pub update_channel: Option<String>,
    pub skipped_version: String,
}

impl DesktopPreferences {
    pub fn decode(data: &[u8]) -> serde_json::Result<Self> {
        serde_json::from_slice(data)
    }
    pub fn encode(&self) -> serde_json::Result<Vec<u8>> {
        serde_json::to_vec(self)
    }
}

/// PINs are sent only as transient RPC parameters. Deliberately no Debug.
#[derive(Serialize)]
pub struct HiddenPinRequest {
    pub pin: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub create: Option<bool>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GithubStatus {
    pub status: String,
    pub username: Option<String>,
    pub quota: Option<String>,
    pub verification_uri: Option<String>,
    pub user_code: Option<String>,
}

#[derive(Deserialize)]
pub struct UpdateFeed {
    pub version: String,
}
impl UpdateFeed {
    pub fn decode(data: &[u8]) -> serde_json::Result<Self> {
        serde_json::from_slice(data)
    }
}

/// A positional filter patch. Source-defined names and available options stay on the host.
#[derive(Debug, Serialize)]
pub struct FilterInput {
    pub state: Option<FilterState>,
    pub children: Vec<FilterInput>,
}

/// Untrusted repository links can only prefill a review, never grant trust.
#[derive(Default)]
pub struct RepositoryDraft {
    pub name: String,
    pub index_url: String,
    pub public_key: String,
}

impl RepositoryDraft {
    pub fn valid_index(index: &str) -> bool {
        index.to_ascii_lowercase().starts_with("https://")
            && !index.contains(['\\', '@'])
            && !index.contains(char::is_whitespace)
            && reqwest::Url::parse(index).is_ok_and(|url| {
                url.has_host()
                    && url.query().is_none()
                    && url.fragment().is_none()
                    && url.path().to_ascii_lowercase().ends_with(".json")
            })
    }

    pub fn from_link(link: &str) -> Option<Self> {
        let url = reqwest::Url::parse(link).ok()?;
        if !url.username().is_empty()
            || url.password().is_some()
            || url.port().is_some()
            || !matches!(
                (url.scheme(), url.host_str(), url.path()),
                ("grimoire", Some("add-repo"), "" | "/")
                    | ("https", Some("grimoireapp.org"), "/add-repo")
            )
        {
            return None;
        }
        let (mut name, mut index, mut key) = (None, None, None);
        for (field, value) in url.query_pairs() {
            let slot = match field.as_ref() {
                "name" => &mut name,
                "url" => &mut index,
                "key" => &mut key,
                _ => continue,
            };
            if slot.replace(value.into_owned()).is_some() {
                return None;
            }
        }
        let index_url = index?.trim().to_owned();
        let public_key = key.unwrap_or_default().replace(' ', "+");
        // A 32-byte Ed25519 key occupies 43 Base64 characters plus optional padding.
        let raw = public_key.strip_suffix('=').unwrap_or(&public_key);
        if !Self::valid_index(&index_url)
            || (!public_key.is_empty()
                && (raw.len() != 43
                    || !raw
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/'))
                    || !raw.ends_with([
                        'A', 'E', 'I', 'M', 'Q', 'U', 'Y', 'c', 'g', 'k', 'o', 's', 'w', '0', '4',
                        '8',
                    ])))
        {
            return None;
        }
        Some(Self {
            name: name.unwrap_or_default().trim().to_owned(),
            index_url,
            public_key,
        })
    }
}
