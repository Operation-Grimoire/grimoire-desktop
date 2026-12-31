export type ViewName =
  | "LIBRARY"
  | "UPDATES"
  | "DOWNLOADS"
  | "BROWSE"
  | "BOOK"
  | "READER"
  | "HISTORY"
  | "EXTENSIONS"
  | "SETTINGS"
  | "NOVEL_UPDATES";

export type ThemeMode = "SYSTEM" | "LIGHT" | "DARK";
export type ColorTheme =
  | "DEFAULT"
  | "GRIMOIRE"
  | "OCEAN"
  | "SUNSET"
  | "FOREST"
  | "ROSE"
  | "MIDNIGHT";
export type BrowseMode = "POPULAR" | "LATEST" | "SEARCH";

export type FilterKind =
  | "HEADER"
  | "SEPARATOR"
  | "TEXT"
  | "CHECKBOX"
  | "TRISTATE"
  | "SELECT"
  | "GROUP"
  | "SORT"
  | "UNSUPPORTED";

export interface SortValue {
  index: number;
  ascending: boolean;
}

/** string (TEXT), boolean (CHECKBOX), number (TRISTATE 0 ignore / 1 include / 2 exclude, SELECT index), SortValue or null (SORT). */
export type FilterState = string | boolean | number | SortValue | null;

export interface FilterEntry {
  kind: FilterKind;
  name: string;
  state: FilterState;
  default: FilterState;
  values: string[];
  children: FilterEntry[];
}

export interface BrowseFilters {
  status: "READY" | "NEEDS_LOAD" | "LOADING" | "LOADED" | "ERROR";
  error: string | null;
  /** The listing shows filtered search results. */
  applied: boolean;
  activeCount: number;
  /** The source combines a typed query with filters. */
  searchWithFilters: boolean;
  entries: FilterEntry[];
}
export type ReaderFont = "DEFAULT" | "SERIF" | "MONOSPACE";
export type ReaderColorTheme = "LIGHT" | "SEPIA" | "DARK" | "BLACK";
export type ReaderTextAlign = "AUTO" | "LEFT" | "RIGHT" | "CENTER" | "JUSTIFY";
export type ChapterSort = "NUMBER_ASC" | "NUMBER_DESC" | "DATE_ASC" | "DATE_DESC";
export type MarkAsReadStrategy = "PERCENT" | "PARAGRAPHS_FROM_END" | "AT_END";
export type ExtensionStatus =
  | "INSTALLED"
  | "UPDATE"
  | "AVAILABLE"
  | "INCOMPATIBLE"
  | "CONFLICT"
  | "UNAVAILABLE";

export interface BrowseSource {
  /** 64-bit id; a string because it exceeds JavaScript's exact integer range. */
  sourceId: string;
  name: string;
  lang: string;
  /** The source's `@SourceInfo` declares PARTIAL or FULL adult content. */
  adult: boolean;
  /** The source's website; null when it has none. */
  web?: SourceWeb | null;
  /**
   * The source's site holds live cookies in the engine: a sign-in or a passed browser check.
   * Only this flag leaves the sidecar, never a cookie. False or absent when the source has no website.
   */
  hasSessionCookies?: boolean;
  /** The extension package, which keys the source's stored settings. */
  pkg?: string | null;
  /** The source declares its own settings (a ConfigurableSource). */
  configurable?: boolean;
  /** The source delivers whole books (an EpubSource), so the library counts its novels as EPUB. */
  epub?: boolean;
}

/** How a per-source setting is drawn; a password never comes back from the engine. */
export type SourceSettingType = "SWITCH" | "TEXT" | "PASSWORD";

export interface SourceSettingField {
  key: string;
  type: SourceSettingType;
  title: string;
  summary: string | null;
  /** The declared default, as text ("true"/"false" for a switch); blank for a password. */
  default: string;
  /** What the source runs with; blank for a password. */
  value: string;
  /** Nothing is stored, so the source uses its declared default. */
  isDefault: boolean;
  /** A password is set (for other fields: the value is not empty). */
  hasValue: boolean;
}

/** The open per-source settings screen. */
export interface SourceSettingsPanel {
  sourceId: string;
  pkg: string;
  name: string;
  fields: SourceSettingField[];
  /** The source can run "Test configuration". */
  canValidate: boolean;
  /** Why the source could not list or apply its settings. */
  problem: string | null;
  validation: { running: boolean; success: boolean; message: string | null } | null;
}

export interface SourceWeb {
  baseUrl: string;
  /** Registrable domain whose cookies belong to the source, e.g. "example.com". */
  site: string;
  /** Set when the source supports signing in. */
  loginUrl: string | null;
  /** Reaching a URL containing this ends the login; null means the user closes the window. */
  loginSuccessUrl: string | null;
  /**
   * The other mirrors a mirrored source declares, without `site`. `site` is the mirror the source is on now, read
   * again whenever the state is sent.
   */
  mirrorSites?: string[];
}

/** A Cloudflare check a source request hit, until it is verified in the source browser or dismissed. */
export interface BrowserChallenge {
  url: string;
  site: string;
  /** True when retryBrowserChallenge repeats the failed action. */
  retryable: boolean;
  /** The error the failed action reported; the check card replaces it. */
  error?: string | null;
}

export interface DesktopCategory {
  id: number;
  name: string;
  sortOrder: number;
  isDefault: boolean;
  isHidden: boolean;
}

export interface NovelOverrides {
  title: string | null;
  author: string | null;
  description: string | null;
  status: string | null;
  genres: string[] | null;
  customCoverUrl: string | null;
}

export interface Novel {
  url: string;
  title: string;
  lang: string;
  thumbnailUrl: string | null;
  author: string | null;
  description: string | null;
  status: string;
  genres: string[];
}

export interface Chapter {
  withheld?: boolean;
  url: string;
  name: string;
  chapterNumber: number;
  uploadDate: number;
  locked: boolean;
  downloaded?: boolean;
  read?: boolean;
  /** Read in incognito only: it stays on this computer until it is finished again outside incognito, or marked by hand. */
  incognitoRead?: boolean;
  queueStatus?: "DOWNLOADING" | "QUEUED" | "FAILED" | null;
  /** The open novel's chapters only: how far into it the reader got, 0 to 1; null when it was never opened. */
  progress?: number | null;
  /** The open chapter only: its page on the source's site; null when it has none. */
  webUrl?: string | null;
}

export interface ReadPosition {
  chapterUrl: string;
  paragraph: number;
  offset: number;
}

export interface SavedBook {
  recovery?: { id: number; title: string; url: string; hasCopy: boolean; reason: string; read?: boolean | null; place?: boolean }[];
  sourceOriginal?: boolean;
  /** 64-bit id; a string because it exceeds JavaScript's exact integer range. */
  sourceId: string;
  novelUrl: string;
  novel: Novel;
  sourceNovel: Novel;
  overrides: NovelOverrides;
  favorite: boolean;
  categoryId: number | null;
  lastReadAt: number;
  lastUpdated: number;
  addedAt: number;
  userRating: number | null;
  readerTextAlign: ReaderTextAlign;
  chapterSortOrder: ChapterSort;
  totalChapters: number;
  downloadedCount: number;
  readCount: number;
  unreadCount: number;
  lockedCount: number;
  /** The chapter read last, which the chapter list marks. */
  resumeChapterUrl: string | null;
  /** What Continue opens: the chapter read last, or the next unread one once that is finished. The open novel only. */
  continueChapterUrl?: string | null;
  /** The reader has opened, read or synced a chapter of it. */
  started: boolean;
  position: ReadPosition | null;
  chapters?: Chapter[];
  /** Per-novel new-chapter settings. */
  alerts: NewChapterAlerts;
  /** The open novel only: fetching its first chapter list, while it has none. */
  chapterListing?: ChapterListing | null;
  /** The open novel only: resolved display name of its source (installed, synced snapshot, or catalog). */
  sourceName?: string | null;
  /**
   * The open novel only: its absolute page on the source's site, for opening and copying. [novelUrl] is often just a
   * path. Null for imported books, and for a path whose source is not installed.
   */
  webUrl?: string | null;
}

/** A novel opened with no chapters, such as one another device added: what fetching its first list came to. */
export interface ChapterListing {
  loading: boolean;
  error: string | null;
  /** The source answered and lists no chapters. */
  empty: boolean;
  /** The installed source is not one this app can list chapters of. */
  unsupported: boolean;
  /** What the device that added the novel called its source. */
  sourceName: string | null;
}

export type ReaderPage =
  | { ordinal: number; kind: "text"; text: string; html: string | null }
  | { ordinal: number; kind: "image"; url: string }
  | { ordinal: number; kind: "separator" };

export type TopOfPage =
  | { kind: "start" }
  | { kind: "end" }
  | { kind: "text"; ordinal: number; letter: number }
  | { kind: "image"; ordinal: number; scrolledPast: number };

export type PlaceOffer =
  | { kind: "opened" }
  | { kind: "further"; fraction: number; percent: number }
  | { kind: "finished"; hasNext: boolean; isImmediateNext?: boolean }
  | { kind: "otherChapter"; chapterUrl: string; name: string };

export interface RestoreViewport {
  index: number;
  offset: number;
  end: boolean;
  /** Synced cross-device reading fraction in [0, 1] when no local paragraph anchor exists. */
  fraction?: number | null;
  /** Screen-size-independent top-of-page target resolved by TextPlaces. */
  top?: TopOfPage | null;
  /** Normalized reading place in [0, 1] for [top]. */
  place?: number | null;
  /** Monotonic sequence bumped on live cross-device or accepted-offer jumps in the open chapter. */
  seq?: number | null;
}

export interface HistoryEntry {
  id: number;
  /** 64-bit id; a string because it exceeds JavaScript's exact integer range. */
  sourceId: string;
  novelUrl: string;
  chapterUrl: string;
  novelTitle: string;
  chapterTitle: string;
  /** The source's number; null when it gives none or no longer lists the chapter. */
  chapterNumber: number | null;
  openedAtMillis: number;
}

export interface ExtensionRow {
  pkg: string;
  /** 64-bit source id matching [SavedBook.sourceId]; string because it exceeds JS safe integers. */
  sourceId?: string;
  name: string;
  lang: string;
  installedVersion: string | null;
  availableVersion: string | null;
  repository: string;
  status: ExtensionStatus;
  reason: string | null;
  /** The repository index rates the source PARTIAL or FULL adult content. */
  adult: boolean;
  /** HTTPS icon from the repository index; the screen falls back to a language badge. */
  iconUrl: string | null;
}

/** An extension download in flight (bytes of the index's total), or the error that stopped it. */
export interface ExtensionInstallProgress {
  repository: string;
  pkg: string;
  bytesRead: number;
  totalBytes: number;
  error: string | null;
}

export interface RepositoryView {
  id: string;
  indexUrl: string;
  enabled: boolean;
  builtin: boolean;
  refreshed: boolean;
  fingerprint: string | null;
  name: string | null;
  verified: boolean;
  extensionCount: number;
  problem: string | null;
  /** Quiet note explaining why this repository stays on this device (e.g. non-public/LAN address). */
  localOnly?: boolean;
}

export interface SyncedExtensionItem {
  pkg: string;
  name: string;
  lang: string;
  version: string | null;
  iconUrl: string | null;
  adult?: boolean;
}

export interface SyncedRepoOffer {
  token: string;
  reviewed: boolean;
  indexUrl?: string;
  conflict?: boolean;
  warning?: boolean;
  repoId: string;
  name: string;
  /** Canonical repository address shown in review. */
  address: string | null;
  /** Short host shown quietly in the offer list. */
  host: string | null;
  official: boolean;
  /** True when the repository is already trusted on this device (official is always true). */
  alreadyEnrolled: boolean;
  /** True when the repository signature verified against its synced public key. */
  verified?: boolean;
  /** 32-character grouped Ed25519 fingerprint when signed. */
  fingerprint?: string | null;
  extensions: SyncedExtensionItem[];
  /** Number of extensions in this repo from other devices without a Desktop version. */
  unavailableCount?: number;
}

export interface ExtensionSyncOffersState {
  offers: SyncedRepoOffer[];
  hiddenCount: number;
  restoreToken: string;
  /** Extensions on other devices that do not have a Desktop version. */
  unavailableOnDesktopCount?: number;
}

export interface PendingRepository {
  offerToken?: string;
  id: string;
  indexUrl: string;
  fingerprint: string | null;
  name: string | null;
  verified: boolean;
  extensionCount: number;
  warning: string | null;
}

export interface UpdateEntry {
  id: number;
  /** 64-bit id; a string because it exceeds JavaScript's exact integer range. */
  sourceId: string;
  novelUrl: string;
  chapterUrl: string;
  novelTitle: string;
  thumbnailUrl: string | null;
  chapterName: string;
  chapterNumber: number;
  foundAt: number;
  locked: boolean;
  /** Existed before but was locked; now readable. */
  unlocked: boolean;
  read: boolean;
  downloaded: boolean;
}

export type UpdateIssueSeverity = "WARNING" | "ERROR";

export interface UpdateIssue {
  /** 64-bit id; a string because it exceeds JavaScript's exact integer range. */
  sourceId: string;
  novelUrl: string;
  novelTitle: string;
  severity: UpdateIssueSeverity;
  message: string;
  /** The last refresh was refused, so the novel still shows the chapters it had. */
  listKept: boolean;
  occurredAt: number;
  retrying: boolean;
}

export interface LibraryUpdateProgress {
  done: number;
  total: number;
  /** The novel being checked, or downloaded when `downloading`. */
  current: string | null;
  categoryId: number | null;
  /** After the refresh: done/total count chapters downloaded automatically. */
  downloading: boolean;
}

export interface LibraryUpdateSummary {
  finishedAt: number;
  checked: number;
  newChapters: number;
  warnings: number;
  errors: number;
  cancelled: boolean;
  failed: boolean;
  /** Null for a whole-library run, `UNCATEGORIZED_ID` for novels without a category. */
  categoryId: number | null;
  /** Covered only chosen novels, such as those restored from a backup. */
  targeted: boolean;
}

export interface LibraryUpdateSettings {
  updateOnLaunch: boolean;
  autoUpdate: boolean;
  intervalHours: number;
  concurrency: number;
  skipCompleted: boolean;
  /** Minutes since local midnight that scheduled updates line up with; null for any time. */
  preferredMinutes: number | null;
  /** Epoch ms when the next scheduled update is due; a past time means as soon as possible, null when off. */
  nextAt: number | null;
}

/** `updateLibrary` scope, and `categoryId` of its progress and summary, for novels without a category. */
export const UNCATEGORIZED_ID = -1;

export interface NewChapterAlerts {
  notify: boolean;
  notifyLocked: boolean;
  autoDownload: boolean;
}

export interface ChapterAlert {
  id: number;
  sourceId: string;
  novelUrl: string;
  title: string;
  readable: number;
  locked: number;
}

export interface AutoBackupSettings {
  enabled: boolean;
  /** Absolute folder path; empty until one is chosen. */
  folder: string;
  intervalHours: number;
  /** Epoch ms when the next backup is due; 0 means now, null when off. */
  nextAt: number | null;
}

/** Totals of one drain of the download queue. */
export interface DownloadRunSummary {
  finishedAt: number;
  saved: number;
  failed: number;
}

export interface AutoBackupStatus {
  at: number;
  success: boolean;
  message: string;
  fileName: string | null;
  /** Nothing was written because the library was empty. */
  skipped: boolean;
}

export interface DesktopAppearance {
  themeMode: ThemeMode;
  colorTheme: ColorTheme;
}

export interface DesktopReaderSettings {
  fontSize: number;
  lineHeightTimes10: number;
  paragraphSpacing: number;
  font: ReaderFont;
  colorTheme: ReaderColorTheme | null;
  textAlign: ReaderTextAlign;
  showChapterPercent: boolean;
  showBookPercent: boolean;
  grimoireEasterEgg: boolean;
  markAsReadStrategy: MarkAsReadStrategy;
  markAsReadThreshold: number;
  markAsReadParagraphsFromEnd: number;
  hideInlineImages: boolean;
}

export interface DownloadQueueItem {
  id: string;
  sourceId: string;
  novelUrl?: string;
  chapterUrl?: string;
  bookTitle: string;
  chapterTitle: string;
  status: "QUEUED" | "FAILED";
  error: string | null;
}

export interface DownloadQueue {
  paused: boolean;
  queued: number;
  failed: number;
  saved: number;
  page: number;
  pageCount: number;
  activeId: string | null;
  /** Every entry downloading now, oldest first. */
  activeIds?: string[];
  /** Chapters downloaded at once, 1..5. */
  concurrency?: number;
  items: DownloadQueueItem[];
}

/** Where a chapter stands on the Downloads screen, in the order a novel lists them. */
export type DownloadChapterState = "DOWNLOADING" | "QUEUED" | "DOWNLOADED" | "FAILED";

export interface DownloadChapter {
  url: string;
  name: string;
  state: DownloadChapterState;
  error?: string;
}

/** A novel with at least one saved, running, waiting or failed chapter. */
export interface NovelDownloads {
  sourceId: string;
  novelUrl: string;
  title: string;
  thumbnailUrl: string | null;
  counts: Record<DownloadChapterState, number>;
  /** Null until `openDownloadChapters` asks for this novel's chapters. */
  chapters: DownloadChapter[] | null;
}

/** Why a source gave no answer. A browser check names the page to verify and its site. */
export interface SourceFailure {
  kind: "BROWSER_CHECK" | "TIMEOUT" | "UNREACHABLE" | "NO_CHAPTERS" | "UNREADABLE" | "FAILED";
  url: string | null;
  site: string | null;
  /** What the source itself says is wrong, such as a used-up quota. */
  detail: string | null;
}

export interface MigrationPreview {
  targetSourceId: string;
  targetSourceName: string;
  targetNovel: Novel;
  targetChapterCount: number;
  sourceReadCount: number;
  matchedReadCount: number;
  /** When the newest chapter came out; null when the source gives no dates. */
  sourceUpdatedAt: number | null;
  targetUpdatedAt: number | null;
  sourceNextChapter: string | null;
  targetNextChapter: string | null;
  /** Where reading starts when nothing is carried over. */
  targetFirstChapter: string | null;
  /** The chapter names have next to nothing in common. */
  namesDiffer: boolean;
  /** A whole book whose chapters are unknown until its file is downloaded. */
  needsDownload: boolean;
}

export interface MigrationResult {
  sourceId: string;
  name: string;
  failure: SourceFailure | null;
  novels: Novel[];
}

export interface MigrationState {
  sourceId: string;
  novelUrl: string;
  query: string;
  /** The sources this novel can move to, whether or not they were asked. */
  candidates: string[];
  /** The candidates searched only when they are picked: whole-book sources, for a novel that is not one. */
  optional: string[];
  /** Asked and not answered yet, also when a source is tried again. */
  searching: string[];
  /** In the order the sources answered. */
  results: MigrationResult[];
  previewLoading: boolean;
  preview: MigrationPreview | null;
  previewFailure: SourceFailure | null;
}

export interface ReaderState {
  /** Sent back with chapter commands. It also changes when a listed link gets another owner. */
  chapterSession?: string;
  /** One opening of a view, whatever happens to the list meanwhile. */
  openingSession?: string;
  recoveryOpen?: boolean;
  upgradeAvailable?: boolean;
  omissions?: number;
  reviewed?: number;
  backupReview?: boolean;
  keptComplete?: boolean;
  partialOmissions?: number;
  omissionWarning?: boolean;
  partialExport?: boolean;
  cloud?: import("../utils/cloudAccount").CloudAccount;
  view: ViewName;
  bookOrigin: ViewName;
  busy: boolean;
  offline: boolean;
  error: string | null;
  sourceName: string | null;
  historyRecording: boolean;
  hasHiddenShelves: boolean;
  /** Novels on locked hidden shelves, as `sourceId:novelUrl`; empty while the shelves are unlocked. */
  lockedNovels?: string[];
  hiddenShelvesUnlocked: boolean;
  hiddenShelfPinConfigured: boolean;
  /** True when the configured PIN is in the synced format (not a legacy local-only or 9–12 digit PIN). */
  hiddenShelfPinSynced?: boolean;
  /** The source whose catalog Browse shows; null on its start page. */
  browseSource: string | null;
  browseMode: BrowseMode | null;
  browseModes: BrowseMode[];
  browseQuery: string;
  browsePage: number;
  browseHasMore: boolean;
  browseFilters: BrowseFilters | null;
  /** The last search across every source; `query` is empty when there is none. */
  globalSearch: {
    query: string;
    pending: number;
    /** Searchable sources left out by the saved content languages. */
    skipped: number;
    /** The content languages the search ran with. */
    languages?: string[];
    results: { sourceId: string; name: string; error: string | null; novels: Novel[] }[];
  };
  extensionNotice: string | null;
  localExtension: string | null;
  /** Progress or result of the last backup or restore. */
  backupNotice: string | null;
  backupPreview: {
    fileName: string;
    novels: number;
    hiddenShelves: number;
    localBooks: number;
    readerPreferences: number;
  } | null;
  /** `inLibrary`: the same file is in the library already. */
  bookImportPreview: { title: string; author: string | null; chapterCount: number; inLibrary: boolean } | null;
  exportNotice: string | null;
  positionNotice: string | null;
  sources: BrowseSource[];
  /** Known display names by sourceId across installed extensions, synced snapshots, and enabled repository catalogs. */
  knownSourceNames?: Record<string, string>;
  categories: DesktopCategory[];
  library: SavedBook[];
  novels: Novel[];
  book: SavedBook | null;
  chapter: Chapter | null;
  pages: ReaderPage[];
  placeOffer?: PlaceOffer | null;
  restoreViewport: RestoreViewport | null;
  history: HistoryEntry[];
  extensionRows: ExtensionRow[];
  /** Installs and updates in flight or failed, one per repository and package. */
  extensionInstalls: ExtensionInstallProgress[];
  repositories: RepositoryView[];
  pendingRepository: PendingRepository | null;
  extensionSync?: ExtensionSyncOffersState | null;
  appearance: DesktopAppearance;
  readerSettings: DesktopReaderSettings;
  updates: UpdateEntry[];
  updateIssues: UpdateIssue[];
  libraryUpdate: LibraryUpdateProgress | null;
  chapterDownload: { bookTitle: string; chapterTitle: string; done: number; total: number } | null;
  downloadQueue?: DownloadQueue;
  /** Set only while the Downloads screen is open: novels in progress first. */
  downloads?: NovelDownloads[] | null;
  lastLibraryUpdate: LibraryUpdateSummary | null;
  lastDownloadRun: DownloadRunSummary | null;
  libraryUpdateSettings: LibraryUpdateSettings;
  autoBackup: AutoBackupSettings;
  lastAutoBackup: AutoBackupStatus | null;
  autoBackupRunning: boolean;
  chapterAlerts: ChapterAlert[];
  migration: MigrationState | null;
  browserChallenge?: BrowserChallenge | null;
  /** The open per-source settings screen; null while none is open. */
  sourceSettings?: SourceSettingsPanel | null;
  novelUpdates?: NovelUpdatesState;
  quickView?: QuickView | null;
}

/** One NovelUpdates search hit. */
export interface NuSearchResult {
  title: string;
  slug: string;
  url: string;
  coverUrl: string | null;
  rating: number | null;
  language: string | null;
  stats: string | null;
}

export interface NuRelease {
  date: string;
  group: string;
  groupUrl: string | null;
  chapter: string;
}

export interface NuReview {
  id: string;
  author: string;
  rating: number | null;
  date: string | null;
  progress: string | null;
  body: string;
  likes: number | null;
  permalink: string | null;
}

/** Everything read from a NovelUpdates series page. */
export interface NuSeries {
  slug: string;
  url: string;
  title: string;
  type: string | null;
  language: string | null;
  authors: string[];
  artists: string[];
  associatedNames: string[];
  description: string | null;
  genres: string[];
  tags: string[];
  status: string | null;
  year: string | null;
  originalPublishers: string[];
  englishPublishers: string[];
  releaseFrequency: string | null;
  licensed: boolean | null;
  completelyTranslated: boolean | null;
  readingListCount: number | null;
  rating: number | null;
  ratingVotes: number | null;
  coverUrl: string | null;
  recommendations: { title: string; url: string; slug: string; coverUrl: string | null }[];
  releases: NuRelease[];
  reviews: NuReview[];
  reviewCount: number | null;
}

export interface NuSearchState {
  query: string;
  loading: boolean;
  searched: boolean;
  error: string | null;
  results: NuSearchResult[];
}

/** A saved NovelUpdates series, as Android's NovelUpdates bookmarks. */
export interface NuBookmark {
  slug: string;
  url: string;
  title: string;
  coverUrl: string | null;
  addedAt: number;
}

/** A library novel pinned to a NovelUpdates series. */
export interface NuLink {
  sourceId: string;
  novelUrl: string;
  slug: string;
  title: string | null;
  linkedAt: number;
}

export type NuMatchStatus = "LOADING" | "MATCHED" | "AMBIGUOUS" | "NOT_FOUND" | "ERROR";

/** The NovelUpdates section of the last novel that asked for it. */
export interface NuBookInfo {
  sourceId: string;
  novelUrl: string;
  status: NuMatchStatus;
  error: string | null;
  series: NuSeries | null;
  candidates: NuSearchResult[];
}

export type NuTab = "SEARCH" | "BOOKMARKS";

export interface NovelUpdatesState {
  tab: NuTab;
  search: NuSearchState;
  linkSearch: NuSearchState;
  series: { slug: string; loading: boolean; error: string | null; series: NuSeries | null } | null;
  bookmarks: NuBookmark[];
  links: NuLink[];
  book: NuBookInfo | null;
}

/** A Browse result previewed without leaving the listing. */
export interface QuickView {
  id: number;
  sourceId: string;
  novelUrl: string;
  /** The address the listing uses; the source's details may correct it. */
  listingUrl: string;
  sourceName: string;
  novel: Novel;
  /** Null until the chapter list is loaded. */
  chapterCount: number | null;
  loading: boolean;
  error: string | null;
}

export type StartupPhase =
  | "spawning"
  | "waiting_ready"
  | "waiting_initial_state"
  | "running"
  | "exited"
  | "timed_out";

export interface DaemonSnapshot {
  generation?: number;
  ready: boolean;
  coverBaseUrl: string | null;
  hostApi: string | null;
  dataDir?: string | null;
  state: ReaderState | null;
  startupError: string | null;
  exited?: boolean;
  exitError?: string | null;
  errorDetails?: string | null;
  startupPhase?: StartupPhase;
  stderrTail?: string[];
}
