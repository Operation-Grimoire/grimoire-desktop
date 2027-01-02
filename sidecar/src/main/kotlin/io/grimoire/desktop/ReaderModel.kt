package io.grimoire.desktop

import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.Source
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.FilterSource
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.web.PageListSource
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.ChapterLoader
import io.grimoire.reading.ChapterPageAccess
import io.grimoire.reading.decodeChapterContent
import io.grimoire.reading.ChapterLoadFailure
import io.grimoire.reading.ChapterLoadException
import io.grimoire.reading.storage.*
import io.grimoire.reading.anchor.*
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.startsOver
import io.grimoire.reading.place.shownPercent
import io.grimoire.reading.place.storedPlace
import io.grimoire.reading.state.ReadingCompletionInput
import io.grimoire.reading.state.ReadingStateFacade
import io.grimoire.reading.encodeChapterContent
import io.grimoire.sessions.SessionCookie
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A place in the chapter opened as [opening], and in no other. */
data class SeenPlace(val opening: ReaderCheckpointLoad, val paragraph: Int, val offset: Int, val top: TopOfPage? = null)

/** Screen-size-independent restore target for the open chapter, with [seq] bumped on live jumps. */
data class RestoreTarget(val top: TopOfPage, val place: Double, val seq: Long)

/** Quiet non-blocking offer shown in the reader for another device's reading place. */
sealed interface PlaceOfferView {
    /** The chapter opened at a newer place fetched from another device. */
    data object Opened : PlaceOfferView

    /** Another device was clearly further in this chapter. */
    data class Further(val fraction: Double, val percent: Int) : PlaceOfferView

    /** Another device finished this chapter. */
    data class Finished(val hasNext: Boolean, val isImmediateNext: Boolean = true) : PlaceOfferView

    /** Opened via Continue, while another device opened a different chapter more recently. */
    data class OtherChapter(val chapterUrl: String, val name: String) : PlaceOfferView
}

/**
 * The account's place in a book when another device made it: its chapter, when it was opened by this computer's
 * clock, and the record's own [stamp]. The stamp tells whether the place changed, whatever the clocks say.
 */
internal data class OpenedElsewhere(val chapterUrl: String, val openedAt: Long, val stamp: String)

/** Sync hooks used when opening a chapter online ([PlaceRule.openWait]). */
internal interface ReaderSyncHook {
    suspend fun account(): String? = null
    val canFetch: Boolean get() = false
    val sinceFetch: Long? get() = null
    suspend fun latest(): Boolean = false
    suspend fun openedElsewhere(key: NovelKey): OpenedElsewhere? = null

    /** The stamp of the account's place in [key], whichever device made it, or null when it has none or nobody is signed in. */
    suspend fun accountPlace(key: NovelKey): String? = null

    companion object {
        val NONE = object : ReaderSyncHook {}
    }
}

/**
 * Delays recording a "Continue" opening until the open fetch settles, so opening on a device that is
 * behind does not overwrite another device's newer resume chapter. Records as private if Incognito was
 * on when opened or by the time it settles.
 */
internal class ContinuedOpening(
    private val incognito: () -> Boolean,
    private val record: (private: Boolean) -> Unit,
) {
    private val openedInIncognito = incognito()

    private enum class State { LOOKING, MOVED_WHILE_LOOKING, OFFERED, SETTLED }

    private var state = State.LOOKING

    @Synchronized fun looked(offered: Boolean) {
        if (state == State.SETTLED) return
        if (offered) state = State.OFFERED else chosen()
    }

    @Synchronized fun moved() {
        when (state) {
            State.LOOKING -> state = State.MOVED_WHILE_LOOKING
            State.OFFERED -> chosen()
            else -> Unit
        }
    }

    @Synchronized fun readWhole() {
        if (state == State.LOOKING) moved()
    }

    @Synchronized fun chosen() {
        if (state == State.SETTLED) return
        state = State.SETTLED
        record(openedInIncognito || incognito())
    }

    @Synchronized fun leftForOther() {
        state = State.SETTLED
    }

    @Synchronized fun closed() {
        if (state == State.MOVED_WHILE_LOOKING) chosen()
    }
}

enum class View { LIBRARY, UPDATES, DOWNLOADS, BROWSE, BOOK, READER, HISTORY, EXTENSIONS, SETTINGS, NOVEL_UPDATES }
data class ReaderState(
    val chapterSession: String = java.util.UUID.randomUUID().toString(),
    /** Counts changes of owner among the links shown in this session. */
    val chapterRevision: Int = 0,
    val recoveryOpen: Boolean = false,
    val upgradeAvailable: Boolean = false,
    val manualBackupReview: Boolean? = null,
    val reviewed: Int = 0,
    val partialOmissions: Int = 0,
    val partialExport: Boolean = false,
    val view: View = View.LIBRARY,
    val library: List<SavedBook> = emptyList(),
    val novels: List<Novel> = emptyList(),
    val book: SavedBook? = null,
    val chapter: Chapter? = null,
    val pages: List<NovelPage> = emptyList(),
    val projection: ReadingProjection? = null,
    val observedAnchor: ReadingAnchor? = null,
    val storageObservation: ChapterStorageObservation? = null,
    val checkpointLoad: ReaderCheckpointLoad? = null,
    /** Where the reader is in the open chapter, for [reopenedAt]. */
    val seenAt: SeenPlace? = null,
    /** Where the page opens the chapter that was open when it was lost, instead of where it opened it before. */
    val reopenedAt: SeenPlace? = null,
    val restoreTarget: RestoreTarget? = null,
    val placeOffer: PlaceOfferView? = null,
    val positionNotice: String? = null,
    val sourceName: String? = null,
    val busy: Boolean = false,
    val offline: Boolean = false,
    val error: String? = null,
    val historyRecording: Boolean = true,
    val history: List<DesktopHistoryEntry> = emptyList(),
    val bookOrigin: View = View.LIBRARY,
    val sources: List<BrowseSource> = emptyList(),
    /** The source whose catalog Browse shows; null on its start page, which searches every source. */
    val browseSource: Long? = null,
    val browseModes: List<BrowseMode> = emptyList(),
    val browseMode: BrowseMode? = null,
    /** The submitted search; typing alone does not change it. */
    val browseQuery: String = "",
    /** Pages loaded for the current listing; 0 until the first page arrives. */
    val browsePage: Int = 0,
    val browseHasMore: Boolean = false,
    /** The current source's filters; null when it has none. */
    val browseFilters: BrowseFilterPanel? = null,
    /** The last all-source search. Opening a source or a novel from it keeps it for the way back. */
    val globalSearch: GlobalSearch = GlobalSearch(),
    val extensionRows: List<ExtensionRow> = emptyList(),
    /** Installs and updates in flight or failed, one per repository and package, for per-row progress and Retry. */
    val extensionInstalls: List<ExtensionInstallProgress> = emptyList(),
    val repositories: List<RepositoryView> = emptyList(),
    val pendingRepository: PendingRepository? = null,
    val extensionNotice: String? = null,
    val localExtension: String? = null,
    /** Progress or result of the last backup or restore. */
    val backupNotice: String? = null,
    val backupMergeable: Int? = null,
    val backupImports: Int? = null,
    val backupPreview: BackupPreview? = null,
    val bookImportPreview: BookImportPreview? = null,
    val exportNotice: String? = null,
    val appearance: DesktopAppearance = DesktopAppearance(),
    val readerSettings: DesktopReaderSettings = DesktopReaderSettings(),
    val categories: List<DesktopCategory> = emptyList(),
    val updates: List<DesktopUpdateEntry> = emptyList(),
    val updateIssues: List<DesktopUpdateIssue> = emptyList(),
    /** Non-null while a library refresh runs; it does not block other actions. */
    val libraryUpdate: LibraryUpdateProgress? = null,
    val chapterDownload: ChapterDownloadProgress? = null,
    val downloadQueue: DownloadQueueSnapshot = DownloadQueueSnapshot(),
    /** Every novel with downloads, set by [ReaderModel.clientState] while the Downloads screen is open. */
    val downloads: List<NovelDownloads>? = null,
    /** Chapters downloaded at once, 1..5 as Android's "Parallel downloads". */
    val downloadConcurrency: Int = 1,
    /** Active per-chapter queue statuses for the currently open book (keyed by chapter URL, unpaginated). */
    val bookDownloadStatuses: Map<String, QueuedDownloadStatus> = emptyMap(),
    /** Queue changes invalidate the snapshot; clientState reads the page and totals with shelf visibility applied. */
    val downloadQueueRevision: Long = 0,
    val lastLibraryUpdate: LibraryUpdateSummary? = null,
    /** Counts only, so it needs no hidden-shelf redaction. */
    val lastDownloadRun: DownloadRunSummary? = null,
    val libraryUpdateSettings: LibraryUpdateSettings = LibraryUpdateSettings(),
    /** The run the schedule counts from: the last completed whole-library update or automatic attempt; 0 for none. */
    val lastLibraryUpdateRun: Long = 0L,
    /** Novels whose single-novel retry is running from the issues list. */
    val retryingIssues: Set<NovelKey> = emptySet(),
    val autoBackup: AutoBackupSettings = AutoBackupSettings(),
    val lastAutoBackup: AutoBackupStatus? = null,
    val autoBackupRunning: Boolean = false,
    /** New-chapter notifications for the window to post; it acknowledges each once shown. */
    val chapterAlerts: List<ChapterAlert> = emptyList(),
    val hiddenShelvesUnlocked: Boolean = false,
    val accountEpoch: Long = 0,
    val hiddenShelfPinConfigured: Boolean = false,
    val hiddenShelfPinSynced: Boolean = false,
    val hasHiddenShelves: Boolean = false,
    /**
     * Novels on locked hidden shelves, for the window to leave out of the browsing history it keeps itself.
     * Set only by [hideShelves]; empty while the shelves are unlocked.
     */
    val lockedNovels: Set<NovelKey> = emptySet(),
    val migration: MigrationState? = null,
    /** The open per-source settings screen; null while none is open. */
    val sourceSettings: SourceSettingsPanel? = null,
    /** The quick-view sheet open over Browse; null while none is open. */
    val quickView: QuickView? = null,
    /** Opened novels with no chapter list yet, such as one from another device: what fetching its first list came to. */
    val chapterListing: Map<NovelKey, ChapterListing> = emptyMap(),
    /** Display names for known sources (installed, synced, and catalog) by 64-bit source id. */
    val knownSourceNames: Map<Long, String> = emptyMap(),
    /** Resolved source name for the currently open [book] when its extension is not installed, or null. */
    val bookSourceName: String? = null,
) {
    val omissions: Int get() = lastAutoBackup?.omissions ?: 0
    val keptComplete: Boolean get() = lastAutoBackup?.keptComplete == true
    val omissionWarning: Boolean get() = lastAutoBackup?.let { it.omissions > 0 && !it.warned } == true
    val backupReview: Boolean get() = manualBackupReview ?: (lastAutoBackup?.review == true)
}

/** The same chapter at the same address. Dates, locks and translators change without a change of owner. */
internal fun Chapter.sameOwner(other: Chapter): Boolean =
    url == other.url && name == other.name && chapterNumber == other.chapterNumber

internal fun SavedBook.offers(chapter: Chapter): Boolean =
    chapter.url !in restricted && chapters.any { it.sameOwner(chapter) }

/** Added chapters keep pending commands valid. A link that was removed, withheld or given to another chapter does not. */
internal fun ReaderState.revisedFrom(prior: ReaderState): ReaderState {
    val old = prior.book ?: return this
    val new = book ?: return this
    if (old === new || chapterSession != prior.chapterSession) return this
    if (old.key == new.key && old.withheld == new.withheld && old.chapters == new.chapters) return this
    val current = new.chapters.associateBy { it.url }
    val changed = old.key != new.key || old.chapters.any { chapter ->
        current[chapter.url]?.sameOwner(chapter) != true || (chapter.url in old.withheld) != (chapter.url in new.withheld)
    }
    return if (changed) copy(chapterRevision = prior.chapterRevision + 1) else this
}

/**
 * A novel opened with no chapters. Its first list is fetched once a session by itself, when the
 * source is installed and the app is online; again only when the user asks. Gone once it has chapters.
 */
data class ChapterListing(
    val waiting: String? = null,
    /** The list is being fetched. */
    val loading: Boolean = false,
    /** Why the last fetch failed, or null. */
    val error: String? = null,
    /** The last fetch worked, and the source lists no chapters. */
    val empty: Boolean = false,
    /** The source is installed, and is not one this app can list chapters of. */
    val unsupported: Boolean = false,
    /** What the device that added the novel called its source, for a source that is not installed here. */
    val sourceName: String? = null,
)

/** A Browse result previewed without leaving the listing. Nothing is stored until it is added or opened. */
data class QuickView(
    /** Tells a late answer for an earlier preview from this one. */
    val id: Long,
    /** The result as the source listed it. */
    val listing: Novel,
    val key: NovelKey,
    val sourceName: String,
    /** What the sheet shows: the stored copy, or the listing until the source's details arrive. */
    val novel: Novel,
    /** The source's own details, stored when the novel is added or opened; null for a stored copy. Keyed as [listing]. */
    val fetched: Novel? = null,
    /** The URL the source's details gave, when they were fetched; an older desktop stored the novel under it. */
    val sourceUrl: String? = null,
    /** Null until the chapter list is loaded. */
    val chapters: List<Chapter>? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/** One extension download: bytes so far of the index's total, or the error that stopped it. */
data class ExtensionInstallProgress(
    val repository: String,
    val pkg: String,
    val bytesRead: Long,
    val totalBytes: Long,
    val error: String? = null,
) {
    fun isFor(row: ExtensionRow) = row.repository == repository && row.pkg == pkg
}

/** [adult]: the source's `@SourceInfo` declares PARTIAL or FULL adult content, as Android reads it. */
data class BrowseSource(
    val sourceId: Long,
    val name: String,
    val lang: String,
    val adult: Boolean = false,
    /** What the source browser opens and Clear cookies removes; null when the source has no website. */
    val web: SourceWeb? = null,
    /** The extension package, which keys the source's stored settings. */
    val pkg: String? = null,
    /** The source is a ConfigurableSource, so it has a settings screen. */
    val configurable: Boolean = false,
    /** The source is an [EpubSource]: its novels are whole books, which the library counts as EPUB. */
    val epub: Boolean = false,
)

data class ChapterDownloadProgress(
    val key: NovelKey,
    val bookTitle: String,
    val chapterTitle: String,
    val done: Int,
    val total: Int,
)

internal fun ReaderState.hideShelves(hidden: Set<NovelKey>, hiddenIds: Set<Long>): ReaderState {
    val hideBook = book?.key in hidden
    return copy(
        hasHiddenShelves = true,
        lockedNovels = hidden,
        categories = categories.filterNot { it.isHidden || it.id in hiddenIds },
        library = library.filterNot { it.key in hidden },
        history = history.filterNot { it.chapter.key.novel in hidden },
        updates = updates.filterNot { it.key.novel in hidden },
        updateIssues = updateIssues.filterNot { it.key in hidden },
        chapterAlerts = chapterAlerts.filterNot { it.key in hidden },
        chapterDownload = chapterDownload?.takeUnless { it.key in hidden },
        libraryUpdate = libraryUpdate?.takeUnless { it.categoryId in hiddenIds }?.copy(current = null),
        lastLibraryUpdate = lastLibraryUpdate?.takeUnless { it.categoryId in hiddenIds },
        view = if (hideBook) View.LIBRARY else view,
        book = book.takeUnless { hideBook },
        bookDownloadStatuses = if (hideBook) emptyMap() else bookDownloadStatuses,
        chapter = chapter.takeUnless { hideBook },
        projection = projection.takeUnless { hideBook },
        checkpointLoad = checkpointLoad.takeUnless { hideBook },
        restoreTarget = restoreTarget.takeUnless { hideBook },
        placeOffer = placeOffer.takeUnless { hideBook },
        positionNotice = positionNotice.takeUnless { hideBook },
        exportNotice = exportNotice.takeUnless { hideBook },
        migration = migration?.takeUnless { hideBook || it.sourceKey in hidden },
        quickView = quickView?.takeUnless { it.key in hidden },
    )
}

/** Owns operations and source lifetime; the Compose screen only projects this state. */
class ReaderModel(
    private val library: LocalLibrary,
    private val hostApi: String,
    private val networkEnabled: AtomicBoolean,
    private val chapterLoader: ChapterLoader,
    private val membership: LibraryRepository,
    checkpointDao: ReadingCheckpointDao = DesktopReadingCheckpointDao(library),
    operationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    internal val extensions: ExtensionManager? = null,
    startScheduler: Boolean = false,
    private val cacheImages: suspend (List<NovelPage>) -> Unit = {},
    private val cachedImage: (String) -> EpubImage? = { null },
    private val removeImages: (Set<String>) -> Unit = {},
    private val challenges: BrowserChallenges? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    novelUpdatesClient: NovelUpdatesClient = NovelUpdatesClient.http(),
) {
    private val scope = CoroutineScope(SupervisorJob() + operationDispatcher)
    private val checkpoints = ReaderCheckpoints(checkpointDao)
    private val readingStates = ReadingStateFacade(DesktopReadingStateDao(library), backfill = null)
    private class PrivatePage(val load: ReaderCheckpointLoad, val key: ChapterKey, var identity: ChapterStorageObservation?)
    @Volatile private var privatePage: PrivatePage? = null

    private fun bindPublicPage(page: PrivatePage): ChapterStorageObservation? {
        val observation = library.bindPublic(page.key, page.identity)
        if (observation == null) {
            checkpoints.revoke(page.load)
            mutable.update { if (it.checkpointLoad === page.load) it.copy(positionNotice = CheckpointNotice.RELOAD.message) else it }
        } else page.identity = observation
        return observation
    }

    private val privateLoader = ChapterLoader(SavedChapterRepository(DesktopSavedChapterDao(library, readOnly = true)))
    // Layout, a delayed speech callback or Next after leaving Incognito must not retroactively
    // complete a private chapter. A new public scroll or utterance enables saving again.
    @Volatile private var awaitingPublicMovement = false
    @Volatile internal var syncHook: ReaderSyncHook = ReaderSyncHook.NONE
    private val restoreSeq = AtomicLong(0)
    @Volatile private var readerHasMoved = false
    @Volatile private var activeContinued: ContinuedOpening? = null
    /** Preserves the remote/pre-open resume chapter that labelled an active [PlaceOfferView.Finished] offer. */
    @Volatile private var finishedOfferResume: Pair<ChapterKey, String>? = null

    /** The open chapter and the stamp of the account's place when it was opened: a place that came since is another's. */
    @Volatile private var placeAtOpen: Pair<ChapterKey, String?>? = null
    private var openFetchJob: Job? = null
    private val closing = AtomicBoolean(false)
    private val storageClosed = AtomicBoolean(false)
    private val closeWrites = Mutex()
    private val operationLock = Any()
    internal var globalSearchJob: Job? = null
        private set
    /** The operation loading a catalog page, so leaving the source can stop it. Guarded by [operationLock]. */
    private var catalogJob: Job? = null
    /** What Browse does once the load in [catalogJob] has stopped; the last request wins. Guarded by [operationLock]. */
    private var afterCatalogJob: (suspend () -> Unit)? = null
    /** The latest sidebar navigation requested while an operation was busy; runs when it finishes. Guarded by [operationLock]. */
    private var pendingNavigation: (() -> Unit)? = null
    /** Failure message from an operation whose queued navigation is draining now; kept across the switch. Guarded by [operationLock]. */
    private var drainingQueuedError: String? = null
    @Volatile private var catalogSourceNames: Map<Long, String> =
        runCatching { extensions?.knownSourceNames() }.getOrNull().orEmpty()
    @Volatile private var syncedSourceNamesCache: Map<Long, String> = library.syncedSourceNames()
    internal var migrationJob: Job? = null
        private set
    private var migrationPreviewJob: Job? = null
    internal var quickViewJob: Job? = null
        private set
    private val quickViewIds = AtomicLong(0)
    // Installed extensions by package, plus at most one development manifest for this session.
    // Library updates read both from their own worker, so writes must be visible across threads.
    private val installed: MutableMap<String, LocalExtension> = java.util.concurrent.ConcurrentHashMap()
    @Volatile private var sessionExtension: LocalExtension? = null
    private var extensionFailures: Map<String, String> = emptyMap()
    private val sourceSettings = SourceSettings(library)
    // "Test configuration" may wait on the network; close cancels it instead of waiting.
    private val validationScope = CoroutineScope(SupervisorJob() + operationDispatcher)
    private var validationJob: Job? = null
    private val mutable = MutableStateFlow(
        ReaderState(
            library = library.saved(),
            historyRecording = library.historyRecording(),
            downloadConcurrency = library.downloadConcurrency(),
            appearance = library.appearance(),
            readerSettings = library.readerSettings(),
            categories = library.categories(),
            hiddenShelfPinConfigured = library.hiddenShelfPin() != null,
            hiddenShelfPinSynced = LocalPin.decode(library.hiddenShelfPin()) is LocalPin.Synced,
            updates = library.libraryUpdates(),
            updateIssues = library.updateIssues(),
            lastLibraryUpdate = library.lastLibraryUpdate(),
            libraryUpdateSettings = library.libraryUpdateSettings(),
            lastLibraryUpdateRun = maxOf(library.lastFullLibraryUpdate() ?: 0L, library.lastScheduledLibraryUpdate() ?: 0L),
            autoBackup = library.autoBackupSettings(),
            lastAutoBackup = library.lastAutoBackup(),
            upgradeAvailable = Files.isRegularFile(library.upgradeRecovery),
        ),
    )
    // Backups and restores never overlap, so a backup never captures a half-restored library.
    private val backupLock = Mutex()
    private var pendingExport: Path? = null
    private var pendingRestore: BackupContents? = null
    private var pendingBook: ImportedBook? = null
    // Library refreshes run beside navigation instead of claiming the busy flag.
    private val updaterScope = CoroutineScope(SupervisorJob() + operationDispatcher)
    private val updater = LibraryUpdater(library, store = { key, fetched, chapters, requireFavorite ->
        storeRefresh(key, fetched, chapters, requireFavorite)
    }) { id -> extensionFor(id)?.source }
    private var libraryUpdateJob: Job? = null
    /** Every refresh of stored novels under way, so that [replaceLibrary] can stop them all. */
    private val refreshJobs: MutableSet<Job> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** [replaceLibrary] is running: no refresh starts. */
    @Volatile private var replacingLibrary = false
    private val publishLock = Any()
    /** Outside-library novels already retried after a library update this session. */
    private val leftoverAttempts: MutableSet<NovelKey> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Novels whose first chapter list was fetched by itself this session: opening one again does not fetch it again. */
    private val listAttempts: MutableSet<NovelKey> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val alertIds = AtomicLong(0)
    // The history worker is drained separately from navigation jobs before closing the store.
    private val historyScope = CoroutineScope(SupervisorJob() + operationDispatcher)
    private val historyWrites = OpenedHistoryWrites(historyScope, DesktopOpenedHistoryDao(library)) { failure ->
        System.getLogger("OpenedHistory").log(System.Logger.Level.WARNING, "Reading history action failed (${failure.javaClass.simpleName})")
    }
    private var lastHistoryOpen: Deferred<Result<Unit>>? = null
    // Reader settings save in order without blocking the reader; close drains them.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var restoringReaderSettings = false
    private val themeModeGeneration = AtomicLong(0)
    private val colorThemeGeneration = AtomicLong(0)
    private val historyRecordingGeneration = AtomicLong(0)
    val state = mutable.asStateFlow()
    /** NovelUpdates search, series pages, saved series and links; its state is published beside [state]. */
    val novelUpdates = NovelUpdatesService(library, novelUpdatesClient, online = { networkEnabled.get() && !closing.get() },
        challenges, pkgOf = { extensionFor(it)?.packageName }, checkVisible = ::requireVisible, dispatcher = operationDispatcher, clock = clock)
    // Installed sources publish their filters during initialization.
    private val filterLock = Any()
    @Volatile private var filterSource: Source? = null
    private var filterList: List<Filter<*>> = emptyList()
    private var filterDefaults: List<FilterEntry> = emptyList()
    /** Novels whose chapters the Downloads screen shows. */
    @Volatile private var openedDownloads: Set<NovelKey> = emptySet()
    /**
     * Illustrations of the chapters downloading now, by queue id. No saved chapter refers to them until the download
     * commits, so deleting other chapters must spare them. Its lock also orders storing images against removing them.
     */
    private val pendingImages = HashMap<Long, Set<String>>()
    private val downloadWorker = DesktopDownloadWorker(
        library, operationDispatcher,
        online = { networkEnabled.get() && !closing.get() },
        includeHidden = { state.value.hiddenShelvesUnlocked },
        sources = ::downloadSources,
        fetch = ::fetchQueuedChapter,
        save = ::saveQueuedChapter,
        changed = ::publishDownloadQueue,
        reportError = { message -> mutable.update { it.copy(error = message) } },
        concurrency = { state.value.downloadConcurrency },
        challenges = challenges,
        epub = ::downloadSourceEpub,
        ended = { entry ->
            synchronized(pendingImages) { pendingImages.remove(entry.id) }
            if (entry.key.url == SOURCE_EPUB) finishEpubListing(entry.key.novel)
        },
    )

    internal fun startDownloads() = downloadWorker.start()

    private fun downloadSources(): Set<Long> = state.value.sources.mapTo(HashSet()) { it.sourceId }

    internal fun clientState(snapshot: ReaderState = state.value): ReaderState {
        val hiddenIds = library.hiddenCategoryIds()
        val canSeeHidden = hiddenIds.isEmpty() || snapshot.hiddenShelvesUnlocked && state.value.hiddenShelvesUnlocked
        val sources = downloadSources()
        val queue = library.downloadQueue(0, downloadWorker.activeIds, canSeeHidden, sources)
        val next = if (queue.active == null && queue.runnableQueued > 0 && downloadWorker.draining && networkEnabled.get()) {
            library.nextDownload(downloadWorker.available(), canSeeHidden)
        } else null
        val download = (queue.active ?: next)?.takeUnless { queue.paused || !networkEnabled.get() }?.let {
            ChapterDownloadProgress(it.key.novel, it.bookTitle, it.chapterTitle, queue.saved, queue.saved + queue.runnableQueued)
        }
        val bookStatuses = if (snapshot.view == View.BOOK) {
            snapshot.book?.let { library.bookDownloadStatuses(it.key) } ?: emptyMap()
        } else {
            emptyMap()
        }
        val downloads = if (snapshot.view != View.DOWNLOADS) null else library.novelDownloads(
            known = snapshot.library.associateBy { it.key },
            running = if (queue.paused || !networkEnabled.get()) emptyList() else queue.actives,
            opened = openedDownloads,
            includeHidden = canSeeHidden,
        ).map { row ->
            val id = row.book.key.sourceId
            if (row.counts.queued > 0) row.copy(notice = downloadWorker.notice(id)) else row
        }
        val live = liveSources(snapshot.sources)
        val openBookSourceName = snapshot.book?.takeIf { it.key.sourceId != ANDROID_LOCAL_SOURCE_ID }?.let { open ->
            live.firstOrNull { it.sourceId == open.key.sourceId }?.name ?: resolveSourceName(open.key)
        }
        val epubKey = snapshot.book?.key?.takeIf { bookStatuses[SOURCE_EPUB] == QueuedDownloadStatus.QUEUED }
        val listings = if (epubKey == null) snapshot.chapterListing else {
            val waiting = when {
                snapshot.offline || !networkEnabled.get() -> "queue.offline"
                queue.paused -> "queue.paused"
                epubKey.sourceId !in sources -> "queue.waitingForSource"
                queue.actives.any { it.key == ChapterKey(epubKey, SOURCE_EPUB) } -> null
                else -> downloadWorker.notice(epubKey.sourceId) ?: "queue.queued"
            }
            snapshot.chapterListing + (epubKey to ChapterListing(
                loading = waiting == null, waiting = waiting, sourceName = openBookSourceName,
            ))
        }
        val withQueue = snapshot.copy(
            pendingRepository = snapshot.pendingRepository?.takeIf { pending ->
                pending.offerToken?.let { token ->
                    runCatching { checkNotNull(extensions?.sync).offers.verifyPrefill(token, pending.trust.indexUrl) }.isSuccess
                } ?: true
            },
            // A mirrored source may have moved to another mirror since the list was built.
            sources = live,
            knownSourceNames = computeKnownSourceNames(live),
            bookSourceName = openBookSourceName,
            downloadQueue = queue,
            downloads = downloads,
            chapterDownload = download,
            bookDownloadStatuses = bookStatuses - SOURCE_EPUB,
            chapterListing = listings,
            lastDownloadRun = downloadWorker.lastRun,
        )
        if (canSeeHidden) return withQueue.copy(hasHiddenShelves = hiddenIds.isNotEmpty())
        val visible = withQueue.hideShelves(library.hiddenBookKeys(), hiddenIds)
        // If hidden entries used any of the feed's slots, refill them from the visible rows.
        val updates = if (visible.updates.size < snapshot.updates.size) library.libraryUpdates(includeHidden = false)
            else visible.updates
        return visible.copy(hiddenShelvesUnlocked = false, updates = updates)
    }

    private fun requireVisible(key: NovelKey) {
        check(state.value.hiddenShelvesUnlocked || !library.requiresUnlock(key)) { "Unlock hidden categories to open this book" }
    }

    /**
     * The hidden shelves PIN, synced with the account and checked here, offline. Whether the shelves are
     * unlocked is this model's alone.
     */
    internal val hiddenLock = HiddenShelfLock(library, sourceName = ::resolveSourceName)

    /** How many times another device's lock locked the shelves. Written under [publishLock]. */
    @Volatile private var relocks = 0L

    fun unlockHiddenShelves(
        pin: String,
        create: Boolean,
        categoryId: Long? = null,
        categoryHidden: Boolean? = null,
    ) {
        // A lock another device set, taken from the moment this was asked until the PIN is checked, wins:
        // the unlock does not go through.
        val relocked = relocks
        operate { unlockHiddenShelves(pin, create, categoryId, categoryHidden, relocked) }
    }

    private suspend fun unlockHiddenShelves(pin: String, create: Boolean, categoryId: Long?, categoryHidden: Boolean?, relocked: Long) {
        val existing = hiddenLock.configured()
        check(existing || create) { "Set a PIN for hidden categories first" }
        check(!existing || !create) { "A hidden category PIN already exists" }
        if (categoryId != null && categoryHidden != null) {
            check(library.categories().any { it.id == categoryId }) { "Category not found" }
        }
        if (create) hiddenLock.create(pin)
        else check(hiddenLock.verify(pin)) { "Incorrect hidden categories PIN" }
        synchronized(publishLock) {
            check(relocks == relocked) { "The hidden categories PIN changed on another device. Enter the new PIN" }
            if (categoryId != null && categoryHidden != null) library.setCategoryHidden(categoryId, categoryHidden)
            publishCategories {
                it.copy(
                    hiddenShelvesUnlocked = true,
                    hiddenShelfPinConfigured = true,
                    hiddenShelfPinSynced = hiddenLock.isSyncedFormat(),
                )
            }
        }
        downloadWorker.wake()
    }

    /** A new PIN of 4 to 8 digits, for this computer and the account's other devices. The shelves stay unlocked. */
    fun changeHiddenShelfPin(pin: String) = operate {
        check(state.value.hiddenShelvesUnlocked) { "Unlock hidden categories with your PIN first" }
        hiddenLock.change(pin)
        publishCategories { it.copy(hiddenShelfPinConfigured = true, hiddenShelfPinSynced = hiddenLock.isSyncedFormat()) }
    }

    /**
     * Removes the PIN here and on the account's other devices. Hidden shelves stay hidden, and lock now:
     * a new PIN shows them again.
     */
    fun removeHiddenShelfPin() = operate {
        check(state.value.hiddenShelvesUnlocked) { "Unlock hidden categories with your PIN first" }
        hiddenLock.remove()
        hiddenPinSynced(relock = true)
    }

    /**
     * Sync brought the PIN here in line with the account's lock. With [relock] (another device's lock was
     * taken) an unlocked session locks at once: hidden shelves, their books and their downloads go from view.
     */
    internal fun hiddenPinSynced(relock: Boolean) {
        if (closing.get()) return
        // Also when nothing is unlocked yet: an unlock checking the replaced PIN must not go through.
        if (relock) synchronized(publishLock) { relocks++ }
        val configured = hiddenLock.configured()
        val synced = hiddenLock.isSyncedFormat()
        if (relock && state.value.hiddenShelvesUnlocked) {
            if (state.value.libraryUpdate?.categoryId in library.hiddenCategoryIds()) cancelLibraryUpdate()
            synchronized(publishLock) {
                mutable.update {
                    it.copy(hiddenShelvesUnlocked = false, hiddenShelfPinConfigured = configured, hiddenShelfPinSynced = synced)
                }
            }
            interruptHiddenDownload()
        } else if (state.value.hiddenShelfPinConfigured != configured || state.value.hiddenShelfPinSynced != synced) {
            synchronized(publishLock) {
                mutable.update { it.copy(hiddenShelfPinConfigured = configured, hiddenShelfPinSynced = synced) }
            }
        }
    }

    // The native prompt can outlast an operation. Consume even a refused challenge and
    // acknowledge the RPC only after publishing, so callers can reliably offer the PIN.
    internal fun verifiedShelfUnlock(verification: ShelfVerification, challenge: String) {
        synchronized(operationLock) {
            check(verification.consume(challenge)) { "Invalid category challenge" }
            check(!closing.get()) { "Grimoire is closing" }
            check(!replacingLibrary) { "Library replacement in progress" }
            check(!state.value.busy) { "Reader operation in progress" }
            publishCategories { it.copy(hiddenShelvesUnlocked = true, error = null) }
        }
        downloadWorker.wake()
    }

    // Account transitions must invalidate an unlock even when a navigation operation is busy.
    internal fun accountChanged() {
        synchronized(publishLock) {
            relocks++
            mutable.update { st ->
                val next = if (st.hiddenShelvesUnlocked && st.book?.let { library.isHiddenBook(it.key) } == true)
                    st.leaveBook(View.LIBRARY) else st
                next.copy(hiddenShelvesUnlocked = false, accountEpoch = st.accountEpoch + 1,
                    browseQuery = "", globalSearch = GlobalSearch(), novels = emptyList(),
                    browsePage = 0, browseHasMore = false, browseFilters = null,
                    sourceSettings = null, error = null, placeOffer = null)
            }
        }
        if (state.value.libraryUpdate?.categoryId in library.hiddenCategoryIds()) cancelLibraryUpdate()
        interruptHiddenDownload()
    }

    fun lockHiddenShelves() = navigate {
        extensions?.sync?.changed(true)
        if (state.value.libraryUpdate?.categoryId in library.hiddenCategoryIds()) cancelLibraryUpdate()
        publishView { st ->
            val next = if (st.book?.let { library.isHiddenBook(it.key) } == true) st.leaveBook(View.LIBRARY) else st
            next.copy(hiddenShelvesUnlocked = false, error = null)
        }
        interruptHiddenDownload()
    }

    // Only extension operations share this lock. Catalog downloads never claim the reader's busy flag.
    private val catalogLock = Mutex()
    private data class CatalogCheck(val completedAt: Long, val failures: List<String>)
    @Volatile private var lastCatalogCheck: CatalogCheck? = null

    init {
        // Installed extensions load from the local store before the first frame; no network access.
        extensions?.let { manager ->
            try {
                val (loaded, failures) = manager.loadInstalled()
                sourceSettings.locked { installed.putAll(loaded.onEach { (_, extension) -> configure(extension) }) }
                extensionFailures = failures
                publishSources()
                publishExtensions()
            } catch (failure: Exception) {
                // The library stays usable without extensions; the Extensions screen shows why.
                mutable.update { it.copy(extensionNotice = "Could not load installed extensions: ${failure.message}") }
            }
        }
        if (startScheduler) {
            if (extensions != null) startCatalogScheduler()
            startLibraryUpdateScheduler()
            startAutoBackupScheduler()
        }
    }

    private fun extensionFor(sourceId: Long?): LocalExtension? = sourceId?.let { id ->
        installed.values.firstOrNull { it.sourceId == id } ?: sessionExtension?.takeIf { it.sourceId == id }
    }

    /** Best display name for [sourceId]: installed/session source, then cached extension artifacts and enabled catalogs. */
    internal fun resolveSourceName(sourceId: Long): String? {
        if (sourceId == ANDROID_LOCAL_SOURCE_ID) return null
        return extensionFor(sourceId)?.source?.name ?: catalogSourceNames[sourceId]
    }

    /**
     * Best display name for [key]: installed/session source, then the name synced on [key]'s own record,
     * then cached extension catalogs/artifacts (or any sibling synced record of that source).
     */
    internal fun resolveSourceName(key: NovelKey): String? {
        if (key.sourceId == ANDROID_LOCAL_SOURCE_ID) return null
        return extensionFor(key.sourceId)?.source?.name
            ?: library.syncedSourceName(key)
            ?: catalogSourceNames[key.sourceId]
            ?: syncedSourceNamesCache[key.sourceId]
    }

    private fun computeKnownSourceNames(sources: List<BrowseSource>): Map<Long, String> {
        val names = LinkedHashMap<Long, String>()
        names.putAll(catalogSourceNames)
        names.putAll(syncedSourceNamesCache)
        for (source in sources) names[source.sourceId] = source.name
        return names
    }

    /** [sources] with each website read from the live source: the mirror it is on now, and its other mirrors. */
    internal fun liveSources(sources: List<BrowseSource> = state.value.sources): List<BrowseSource> =
        refreshSourceWebs(sources) { extensionFor(it)?.source }

    private fun browseSources(): List<BrowseSource> = (installed.values + listOfNotNull(sessionExtension))
        .distinctBy { it.sourceId }
        .map {
            BrowseSource(it.sourceId, it.source.name, it.source.lang.code, it.source.declaresAdultContent(), sourceWeb(it.source),
                it.packageName, it.source is ConfigurableSource, it.source is EpubSource)
        }
        .sortedBy { it.name.lowercase() }

    /** Loads the filter list when the Browse source changes, or its extension was reloaded. */
    private fun syncBrowseFilters() = synchronized(filterLock) {
        val id = state.value.browseSource
        val source = extensionFor(id)?.source
        if (source === filterSource) return
        filterSource = source
        val list = if (source is FilterSource && source is SearchSource) {
            runCatching { source.getFilterList() }.getOrDefault(emptyList())
        } else emptyList()
        filterList = list
        filterDefaults = snapshotFilters(list, null)
        val panel = if (id == null || list.isEmpty()) null else BrowseFilterPanel(
            sourceId = id,
            status = if (runCatching { (source as FilterSource).hasDynamicFilters }.getOrDefault(false)) FilterStatus.NEEDS_LOAD else FilterStatus.READY,
            entries = filterDefaults,
            searchWithFilters = runCatching { (source as SearchSource).supportsSearchWithFilters }.getOrDefault(false),
        )
        mutable.update { st ->
            // Results filtered through the replaced objects can't be paged further; start over.
            if (st.browseFilters?.applied == true && st.browseMode == BrowseMode.SEARCH) {
                st.copy(browseFilters = panel, novels = emptyList(), browsePage = 0, browseHasMore = false)
            } else st.copy(browseFilters = panel)
        }
    }

    /** Puts every filter back to its default; the listing is no longer filtered. */
    private fun clearBrowseFilters() = synchronized(filterLock) {
        applyFilterInputs(filterList, defaultInputs(filterDefaults))
        val entries = snapshotFilters(filterList, filterDefaults)
        mutable.update { st -> st.copy(browseFilters = st.browseFilters?.copy(entries = entries, applied = false)) }
    }

    /** Fetches filter options that come from the site, such as its genre list. */
    fun loadFilterOptions() = navigate {
        val source = synchronized(filterLock) { filterSource } as? FilterSource ?: error("This source has no filters")
        check(!state.value.offline) { "Loading filter options is unavailable offline" }
        fun publish(change: (BrowseFilterPanel) -> BrowseFilterPanel) = mutable.update { st ->
            val panel = st.browseFilters
            if (panel == null || filterSource !== source) st else st.copy(browseFilters = change(panel))
        }
        publish { it.copy(status = FilterStatus.LOADING, error = null) }
        try {
            val list = source.fetchFilterOptions()
            synchronized(filterLock) {
                if (filterSource !== source) return@navigate
                filterList = list
                filterDefaults = snapshotFilters(list, null)
                publish { it.copy(status = if (list.isEmpty()) FilterStatus.ERROR else FilterStatus.LOADED,
                    entries = filterDefaults, applied = false,
                    error = if (list.isEmpty()) "The source returned no filter options" else null) }
            }
        } catch (cancelled: CancellationException) {
            publish { it.copy(status = FilterStatus.NEEDS_LOAD) }
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            publish { it.copy(status = FilterStatus.ERROR, error = failure.message ?: failure.javaClass.simpleName) }
        }
    }

    /** Searches with [inputs] written into the source's filters; [query] counts only where the source allows it. */
    fun applyFilters(inputs: List<FilterInput>, query: String) = navigate {
        check(!state.value.offline) { "Browsing is unavailable offline" }
        check(BrowseMode.SEARCH in state.value.browseModes) { "This source cannot search" }
        val panel = state.value.browseFilters ?: error("This source has no filters")
        check(panel.status.canApply) { "Load the filter options first" }
        val entries = synchronized(filterLock) {
            applyFilterInputs(filterList, inputs)
            snapshotFilters(filterList, filterDefaults)
        }
        val text = if (panel.searchWithFilters) query.trim() else ""
        publishView { it.leaveBook(View.BROWSE).copy(browseMode = BrowseMode.SEARCH, browseQuery = text, browsePage = 0,
            browseHasMore = false, novels = emptyList(), browseFilters = panel.copy(entries = entries, applied = true)) }
        loadCatalog(reset = true)
    }

    /** Back to an unfiltered listing: a typed search runs again without filters, a blank one gives way to the first listing. */
    fun clearFilters() = navigate {
        clearBrowseFilters()
        publishView {
            val mode = if (it.browseMode == BrowseMode.SEARCH && it.browseQuery.isBlank()) it.browseModes.firstOrNull() else it.browseMode
            it.leaveBook(View.BROWSE).copy(browseMode = mode, browsePage = 0, browseHasMore = false, novels = emptyList())
        }
        val st = state.value
        if (!st.offline && (st.listsWithoutQuery || (st.browseMode == BrowseMode.SEARCH && st.browseQuery.isNotBlank()))) {
            loadCatalog(reset = true)
        }
    }

    /** Publishes the source list. Browse shows [open] while that source is loaded, and its start page otherwise. */
    private fun publishSources(open: (ReaderState) -> Long? = { it.browseSource }) {
        val sources = browseSources()
        mutable.update { current ->
            val chosen = open(current)?.takeIf { id -> sources.any { it.sourceId == id } }
            val modes = extensionFor(chosen)?.source?.let(::browseModes).orEmpty()
            val named = current.copy(
                sources = sources,
                knownSourceNames = computeKnownSourceNames(sources),
                bookSourceName = current.book?.takeIf { it.key.sourceId != ANDROID_LOCAL_SOURCE_ID }?.let { openBook ->
                    sources.firstOrNull { it.sourceId == openBook.key.sourceId }?.name ?: resolveSourceName(openBook.key)
                },
                browseSource = chosen,
                sourceName = sources.firstOrNull { it.sourceId == chosen }?.name,
            )
            // A different source starts on its first listing with nothing loaded; the start page has none.
            if (chosen != null && chosen == current.browseSource && current.browseMode in modes) named.copy(browseModes = modes)
            else named.copy(browseModes = modes, browseMode = modes.firstOrNull(), browseQuery = "", browsePage = 0,
                browseHasMore = false, novels = emptyList())
        }
        syncBrowseFilters()
        downloadWorker.wake()
        refreshSourceSettings()
    }

    private fun publishExtensions(notice: String? = null, preserveNotice: Boolean = false) {
        val manager = extensions ?: return
        val rows = manager.rows(extensionFailures)
        val repositories = manager.repositoryViews()
        catalogSourceNames = manager.knownSourceNames()
        mutable.update { current ->
            // A failure only stays while its row does, so a removed repository or package leaves no stale Retry.
            val installs = current.extensionInstalls.filter { install -> install.error == null || rows.any(install::isFor) }
            current.copy(extensionRows = rows, repositories = repositories, extensionInstalls = installs,
                knownSourceNames = computeKnownSourceNames(current.sources),
                extensionNotice = if (preserveNotice) current.extensionNotice else notice)
        }
    }

    fun load(manifest: Path) = navigate {
        val loaded = LocalExtension.open(manifest, hostApi)
        if (loaded.packageName in installed || extensions?.installed()?.any { it.pkg == loaded.packageName } == true) {
            loaded.close()
            error("${loaded.source.name} is installed. Remove it before opening a local copy.")
        }
        try { sessionExtension?.close() }
        catch (failure: Exception) { loaded.close(); throw failure }
        sourceSettings.locked { sessionExtension = configure(loaded) }
        val saved = library.saved()
        publishSources { null }
        publishView { it.copy(localExtension = loaded.source.name, view = if (it.view == View.EXTENSIONS) View.EXTENSIONS else View.LIBRARY,
            novels = emptyList(), browsePage = 0, browseHasMore = false, book = null, chapter = null, pages = emptyList(), library = saved,
            projection = null, observedAnchor = null, storageObservation = null, checkpointLoad = null, positionNotice = null) }
    }

    private fun startCatalogScheduler() {
        updaterScope.launch {
            state.map { it.offline }.distinctUntilChanged().collectLatest { offline ->
                if (offline) return@collectLatest
                var justConnected = true
                while (isActive) {
                    try {
                        refreshCatalogs(background = true, justConnected = justConnected)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // Keep URLs and credentials out of diagnostics.
                        System.getLogger("ExtensionCatalog").log(System.Logger.Level.WARNING,
                            "Background extension check failed (${failure.javaClass.simpleName})")
                    }
                    justConnected = false
                    delay(SCHEDULER_TICK_MS)
                }
            }
        }
    }

    fun refreshRepositories() {
        val previous = lastCatalogCheck
        operate { refreshCatalogs(previous = previous) }
    }

    private suspend fun refreshCatalogs(
        background: Boolean = false,
        justConnected: Boolean = false,
        previous: CatalogCheck? = lastCatalogCheck,
    ) {
        val manager = extensions ?: return
        catalogLock.withLock {
            if (closing.get()) return
            val latest = lastCatalogCheck
            if (background) {
                if (!networkEnabled.get() || state.value.offline) return
                if (latest != null) {
                    // Retry a failed check sooner on reconnect, but debounce rapid offline toggles.
                    val retry = justConnected && latest.failures.isNotEmpty()
                    val interval = if (retry) SCHEDULER_TICK_MS else CATALOG_INTERVAL_MS
                    if (clock() - latest.completedAt < interval) return
                }
            }
            check(!state.value.offline) { "Go online to refresh extension repositories" }
            // A manual request made during a scheduled fetch shares its result, including any errors.
            val failures = if (latest != null && latest !== previous) latest.failures else {
                val context = currentCoroutineContext()
                val result = runInterruptible { manager.refresh { context.ensureActive() } }
                lastCatalogCheck = CatalogCheck(clock(), result)
                result
            }
            if (!closing.get()) {
                if (background && failures.isNotEmpty()) {
                    System.getLogger("ExtensionCatalog").log(System.Logger.Level.WARNING,
                        "Background extension check failed for ${failures.size} repositories")
                }
                publishExtensions(failures.takeIf { it.isNotEmpty() }?.joinToString("\n"), preserveNotice = background)
            }
        }
    }

    @Volatile private var extensionOperation: Job? = null

    internal suspend fun stopExtensionWork() {
        extensionOperation?.cancelAndJoin()
        mutable.update { it.copy(pendingRepository = null) }
    }

    internal fun clearOfferPreview() {
        mutable.update { if (it.pendingRepository?.offerToken == null) it else it.copy(pendingRepository = null) }
    }

    /** Test hook: waits for already launched settings work (history gate, completion, reader settings). */
    internal suspend fun drainSettings() = withContext(settingsScope.coroutineContext) { }

    private fun operateOnExtensions(count: Int = 1, action: suspend (DesktopExtensionSync.Action?) -> Unit) {
        val owner = extensions?.sync?.active
        val ticket = extensions?.sync?.Action(count)
        operate {
            val job = currentCoroutineContext().job
            extensionOperation = job
            try {
                catalogLock.withLock {
                    if (extensions?.sync?.active === owner) action(ticket)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                System.getLogger("Extensions").log(System.Logger.Level.WARNING,
                    "Extension action failed (${failure.javaClass.simpleName})")
                throw IllegalStateException(extensionFailureMessage(failure, "Could not update extensions"))
            } finally {
                extensionOperation = null
            }
        }
    }

    internal val sessionPackage get() = sessionExtension?.packageName

    internal fun syncedOffer(method: String, token: String, selected: Set<String>) = operateOnExtensions(selected.size + 1) { ticket ->
        val manager = checkNotNull(extensions)
        val offers = checkNotNull(manager.sync).offers
        when (method) {
            "restoreSyncedOffers" -> offers.restore(token)
            "dismissSyncedOffer" -> offers.dismiss(token)
            "reviewSyncedOffer" -> runInterruptible { offers.review(token) }
            "acceptSyncedOffer" -> {
                val activated = runInterruptible { offers.accept(token, selected, checkNotNull(ticket)) }
                val (reloaded, failed) = manager.loadInstalled { it.pkg !in installed && it.pkg !in selected }
                sourceSettings.locked {
                    activated.forEach { installed[it.packageName] = configure(it) }
                    installed.putAll(reloaded.onEach { (_, extension) -> configure(extension) })
                }
                extensionFailures = extensionFailures - selected - reloaded.keys + failed
                publishSources()
                publishExtensions()
            }
        }
    }

    fun installExtension(row: ExtensionRow) = operateOnExtensions { ticket ->
        val manager = extensions ?: return@operateOnExtensions
        check(!state.value.offline) { "Go online to install extensions" }
        check(sessionExtension?.packageName != row.pkg) { "Close the local copy first" }
        val loaded = try { installTracked(manager, row, ticket) }
        finally { publishExtensions() }
        if (loaded == null) return@operateOnExtensions
        val replaced = sourceSettings.locked { installed.put(row.pkg, configure(loaded)) }
        extensionFailures = extensionFailures - row.pkg
        runCatching { replaced?.close() }
        publishSources()
        publishExtensions()
    }

    /**
     * Installs [row] while publishing its download progress, as Android's per-row install state. A failure
     * stays on the row with its message, for Retry, instead of becoming the app-wide error; null then.
     */
    private suspend fun installTracked(manager: ExtensionManager, row: ExtensionRow, ticket: DesktopExtensionSync.Action?): LocalExtension? {
        fun publish(bytesRead: Long, totalBytes: Long, error: String? = null, done: Boolean = false) = mutable.update {
            val others = it.extensionInstalls.filterNot { install -> install.isFor(row) }
            it.copy(extensionInstalls = if (done) others
                else others + ExtensionInstallProgress(row.repository, row.pkg, bytesRead, totalBytes, error))
        }
        var shownPercent = -1
        publish(0, 0)
        return try {
            runInterruptible {
                manager.install(row.repository, row.pkg, ticket) { read, total ->
                    // One update per percent keeps a fast download from flooding the client with states.
                    val percent = if (total > 0) (read * 100 / total).toInt() else 0
                    if (percent != shownPercent) {
                        shownPercent = percent
                        publish(read, total)
                    }
                }
            }.also { publish(0, 0, done = true) }
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            // A cancelled install clears its row; anything else stays on it for Retry.
            if (failure is CancellationException) { publish(0, 0, done = true); throw failure }
            try {
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                publish(0, 0, done = true)
                throw cancelled
            }
            System.getLogger("Extensions").log(System.Logger.Level.WARNING,
                "Extension install failed (${failure.javaClass.simpleName})")
            publish(0, 0, extensionFailureMessage(failure, "Could not update extensions"))
            null
        }
    }

    fun updateAllExtensions() {
        val manager = extensions ?: return
        val pending = state.value.extensionRows.filter {
            it.status == ExtensionStatus.UPDATE && sessionExtension?.packageName != it.pkg
        }
        if (pending.isEmpty()) return
        val tickets = pending.map { manager.sync?.Action(1) }
        operateOnExtensions(0) {
            check(!state.value.offline) { "Go online to update extensions" }
            var updatedCount = 0
            val failedNames = mutableListOf<String>()
            for ((index, row) in pending.withIndex()) {
                currentCoroutineContext().ensureActive()
                val loaded = installTracked(manager, row, tickets[index])
                if (loaded == null) {
                    failedNames += row.name
                    continue
                }
                currentCoroutineContext().ensureActive()
                val replaced = sourceSettings.locked { installed.put(row.pkg, configure(loaded)) }
                extensionFailures = extensionFailures - row.pkg
                runCatching { replaced?.close() }
                updatedCount++
            }
            publishSources()
            val notice = when {
                failedNames.isEmpty() -> "Updated $updatedCount extension${if (updatedCount == 1) "" else "s"}"
                updatedCount == 0 -> "Could not update ${failedNames.joinToString(", ")}"
                else -> "Updated $updatedCount; failed: ${failedNames.joinToString(", ")}"
            }
            publishExtensions(notice)
        }
    }

    fun removeExtension(row: ExtensionRow) = operateOnExtensions { ticket ->
        val manager = extensions ?: return@operateOnExtensions
        manager.remove(row.pkg, ticket)
        extensionFailures = extensionFailures - row.pkg
        mutable.update { it.copy(extensionInstalls = it.extensionInstalls.filterNot { install -> install.pkg == row.pkg }) }
        installed.remove(row.pkg)?.let { runCatching { it.close() } }
        publishSources()
        publishExtensions()
    }

    fun checkRepository(indexUrl: String, publicKey: String, name: String? = null, offerToken: String? = null) = operateOnExtensions {
        val manager = extensions ?: return@operateOnExtensions
        check(!state.value.offline) { "Go online to add a repository" }
        fun verify() {
            if (offerToken != null) checkNotNull(manager.sync).offers.verifyPrefill(offerToken, indexUrl)
        }
        val pending = manager.check(indexUrl, publicKey, name, ::verify).copy(offerToken = offerToken)
        library.extensionRead {
            verify()
            mutable.update { it.copy(pendingRepository = pending, extensionNotice = null) }
        }
    }

    fun confirmRepository(acceptUnsigned: Boolean = false) = operateOnExtensions { ticket ->
        val manager = extensions ?: return@operateOnExtensions
        val pending = state.value.pendingRepository ?: return@operateOnExtensions
        manager.enroll(pending, acceptUnsigned, ticket)
        mutable.update { it.copy(pendingRepository = null) }
        // Packages it owns under this key load now instead of after a restart.
        val (loaded, failures) = manager.loadInstalled { it.repository == pending.trust.repository && it.pkg !in installed }
        sourceSettings.locked { installed.putAll(loaded.onEach { (_, extension) -> configure(extension) }) }
        extensionFailures = extensionFailures.filterKeys { it !in loaded } + failures
        publishSources()
        publishExtensions(null)
    }

    fun cancelRepository() = mutable.update { it.copy(pendingRepository = null) }

    fun setRepositoryEnabled(repository: String, enabled: Boolean) = operateOnExtensions {
        extensions?.setEnabled(repository, enabled) ?: return@operateOnExtensions
        extensions.sync?.changed(true)
        publishExtensions()
    }

    fun removeRepository(repository: String) = operateOnExtensions { ticket ->
        val manager = extensions ?: return@operateOnExtensions
        manager.removeRepository(repository, ticket)
        mutable.update { it.copy(extensionInstalls = it.extensionInstalls.filterNot { install -> install.repository == repository }) }
        // Revoked trust stops its extensions now, not only after a restart.
        val revoked = manager.installed().filter { it.repository == repository }.map { it.pkg }
        revoked.forEach { pkg -> installed.remove(pkg)?.let { runCatching { it.close() } } }
        extensionFailures = extensionFailures + revoked.associateWith { "Repository is no longer trusted" }
        publishSources()
        publishExtensions()
    }

    /** Gives a newly loaded source its stored settings before anything else uses it; publish it inside [SourceSettings.locked]. */
    private fun configure(extension: LocalExtension): LocalExtension =
        extension.also { sourceSettings.apply(it.packageName, it.source) }

    /** A mirror refresh can replace the source instance. Browse must rebind its filters
     * to that instance, just as it does when an extension is reloaded.
     */
    private fun changeSourceSettings(change: () -> Unit) {
        sourceSettings.locked(change)
        syncBrowseFilters()
    }

    /** Complete the handoff before the browser closes and its caller retries. */
    internal fun finishSourceLogin(sourceId: Long, origin: String?, imported: Collection<SessionCookie>) {
        changeSourceSettings {
            val extension = extensionFor(sourceId) ?: return@changeSourceSettings
            sourceSettings.refreshMirror(extension, origin, imported)
        }
        mutable.update { it.copy(sources = liveSources(it.sources)) }
        if (state.value.sourceSettings?.sourceId == sourceId) refreshSourceSettings(clearValidation = true)
    }

    /** Opens the settings screen of [sourceId], as Android's source settings route. */
    fun openSourceSettings(sourceId: Long) {
        val extension = extensionFor(sourceId) ?: error("This source is no longer installed")
        synchronized(operationLock) {
            validationJob?.cancel()
            val previous = state.value.sourceSettings?.takeIf { it.sourceId == sourceId }
            val panel = sourceSettings.panel(sourceId, extension.packageName, extension.source.name, extension.source, previous)
            mutable.update { it.copy(sourceSettings = panel.copy(validation = panel.validation?.takeUnless { v -> v.running })) }
        }
    }

    fun closeSourceSettings() = synchronized(operationLock) {
        validationJob?.cancel()
        val current = state.value
        mutable.update { it.copy(sourceSettings = null) }
        // A reader may just test the existing mirror, without saving a new value.
        // Give the failed comparison a fresh attempt in that case too.
        if (current.migration?.previewFailure != null) changeSourceSettings {
            val extension = extensionFor(current.sourceSettings?.sourceId) ?: return@changeSourceSettings
            sourceSettings.refreshMirror(extension)
        }
    }

    /** Stores one setting and hands the source its new settings; a refused value throws, leaving everything as it was. */
    fun setSourcePreference(sourceId: Long, key: String, value: Any?) {
        // Under the settings lock, so a source being replaced by an update cannot miss the change.
        try {
            changeSourceSettings {
                val extension = extensionFor(sourceId) ?: error("This source is no longer installed")
                sourceSettings.edit(extension, key) { sourceSettings.set(extension.packageName, it, key, value) }
            }
        }
        finally { refreshSourceSettings(clearValidation = true) }
    }

    /** Returns one setting, or all of them when [key] is null, to the source's declared defaults. */
    fun resetSourcePreferences(sourceId: Long, key: String?) {
        try {
            changeSourceSettings {
                val extension = extensionFor(sourceId) ?: error("This source is no longer installed")
                sourceSettings.edit(extension, key) { sourceSettings.reset(extension.packageName, it, key) }
            }
        }
        finally { refreshSourceSettings(clearValidation = true) }
    }

    /** Runs the source's own check of its saved settings (usually a sign-in), as Android's "Test configuration". */
    fun validateSourceSettings(sourceId: Long) = synchronized(operationLock) {
        val panel = state.value.sourceSettings?.takeIf { it.sourceId == sourceId } ?: error("Open this source's settings first")
        val source = extensionFor(sourceId)?.source as? ConfigurableSource ?: error("This source has no settings")
        if (panel.validation?.running == true) return@synchronized
        check(!state.value.offline) { "Go online to test this source's settings" }
        fun publish(validation: SourceValidation) = mutable.update { current ->
            val open = current.sourceSettings?.takeIf { it.sourceId == sourceId } ?: return@update current
            current.copy(sourceSettings = open.copy(validation = validation))
        }
        publish(SourceValidation(running = true))
        validationJob = validationScope.launch {
            val result = withTimeoutOrNull(VALIDATION_TIMEOUT_MS) {
                try { Result.success(source.validateConfiguration()) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (fatal: VirtualMachineError) { throw fatal }
                catch (failure: Throwable) { Result.failure(failure) }
            } ?: Result.failure(IllegalStateException("The source did not answer in time."))
            synchronized(operationLock) { if (isActive) publish(SourceSettings.validation(result)) }
        }
    }

    /** Rebuilds the open settings screen from the loaded source, or closes it once the source is gone. */
    private fun refreshSourceSettings(clearValidation: Boolean = false) = synchronized(operationLock) {
        val open = state.value.sourceSettings ?: return@synchronized
        val extension = extensionFor(open.sourceId)
        if (extension == null) {
            validationJob?.cancel()
            mutable.update { it.copy(sourceSettings = null) }
            return@synchronized
        }
        if (clearValidation) validationJob?.cancel()
        val panel = runCatching {
            sourceSettings.panel(open.sourceId, extension.packageName, extension.source.name, extension.source,
                open.takeUnless { clearValidation })
        }.getOrElse { failure -> open.copy(problem = failure.message ?: failure.javaClass.simpleName) }
        mutable.update { current -> if (current.sourceSettings?.sourceId == open.sourceId) current.copy(sourceSettings = panel) else current }
    }

    /**
     * Opens one source's catalog: its first listing, or its results for [query]. The last all-source search is kept,
     * and its results for the same words are shown at once instead of being asked for again.
     */
    fun selectSource(sourceId: Long, query: String = "") = browseInstead {
        check(extensionFor(sourceId) != null) { "This source is no longer installed" }
        val text = query.trim()
        // Opening the source that is already open starts over too.
        if (state.value.browseFilters?.applied == true) clearBrowseFilters()
        publishSources { sourceId }
        val searching = text.isNotEmpty() && BrowseMode.SEARCH in state.value.browseModes
        val found = state.value.globalSearch.takeIf { searching && it.query == text }?.results
            ?.firstOrNull { it.source.sourceId == sourceId && it.error == null }?.novels.orEmpty()
        publishView {
            it.leaveBook(View.BROWSE).copy(browseMode = if (searching) BrowseMode.SEARCH else it.browseModes.firstOrNull(),
                browseQuery = if (searching) text else "", novels = found, browsePage = if (found.isEmpty()) 0 else 1,
                browseHasMore = found.isNotEmpty())
        }
        if (state.value.listsWithoutQuery || (searching && found.isEmpty() && !state.value.offline)) loadCatalog(reset = true)
    }

    /** Reloads the first page of the current listing. */
    fun browse() = navigate {
        loadCatalog(reset = true)
    }

    /**
     * Browse as it was left, without asking any source for anything. From Browse itself, or with [home],
     * its start page.
     */
    fun showBrowse(home: Boolean = false) {
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.view == View.BROWSE) {
                pendingNavigation = null
                showGlobalSearch()
                return
            }
            if (state.value.busy) {
                pendingNavigation = {
                    if (home) showBrowse(home = true)
                    else if (state.value.view != View.BROWSE) showBrowse(home = false)
                }
                return
            }
            pendingNavigation = null
            navigate {
                if (home) publishSources { null }
                showSection(View.BROWSE)
            }
        }
    }

    /** Closes the open source, also while its catalog still loads. The last search is still there. */
    fun showGlobalSearch() {
        synchronized(operationLock) {
            if (closing.get() || state.value.view != View.BROWSE || state.value.browseSource == null) return
            catalogJob?.cancel()
            afterCatalogJob = null
            mutable.update { it.copy(error = null) }
            publishSources { null }
        }
    }

    /** Searches every source that can search and is in [languages] (empty means every language). */
    fun searchAllSources(query: String, languages: List<String> = emptyList()) {
        val term = query.trim()
        require(term.isNotEmpty()) { "Enter a title to search for" }
        synchronized(operationLock) {
            checkCanSearch()
            val searchable = searchableSources()
            val targets = searchable.filter { (source, _) -> matchesContentLanguage(source.lang, languages) }
            startGlobalSearch(GlobalSearch(query = term, skipped = searchable.size - targets.size, languages = languages), targets)
        }
    }

    /** Asks the sources that failed in the last search, or were cut off by going offline, again; the other results stay. */
    fun retryGlobalSearch() {
        synchronized(operationLock) {
            checkCanSearch()
            val last = state.value.globalSearch
            val failed = last.results.filter { it.error != null }.mapTo(HashSet()) { it.source.sourceId }
            if (last.pending > 0 || failed.isEmpty()) return
            startGlobalSearch(last.copy(results = last.results.filter { it.error == null }),
                searchableSources().filter { (source, _) -> source.sourceId in failed })
        }
    }

    /** Stops the all-source search and forgets its results. */
    fun clearGlobalSearch() {
        synchronized(operationLock) {
            globalSearchJob?.cancel()
            mutable.update { it.copy(globalSearch = GlobalSearch()) }
        }
    }

    private fun checkCanSearch() = check(!closing.get() && state.value.view == View.BROWSE && !state.value.offline) {
        "All-source search is unavailable"
    }

    private fun searchableSources(): List<Pair<BrowseSource, SearchSource>> = browseSources().mapNotNull { source ->
        (extensionFor(source.sourceId)?.source as? SearchSource)?.let { source to it }
    }

    /** This search stopped early: the sources that had not answered count as failed, so they can be tried again. */
    private fun GlobalSearch.interrupted(): GlobalSearch {
        if (pending == 0) return this
        val answered = results.mapTo(HashSet()) { it.source.sourceId }
        val cutOff = searchableSources().map { it.first }
            .filter { it.sourceId !in answered && matchesContentLanguage(it.lang, languages) }
        return copy(pending = 0, results = results + cutOff.map { SourceSearchResult(it, emptyList(), "The search was interrupted") })
    }

    /** Runs [search] on [targets], adding each source's results below the ones already shown. Callers hold [operationLock]. */
    private fun startGlobalSearch(search: GlobalSearch, targets: List<Pair<BrowseSource, SearchSource>>) {
        globalSearchJob?.cancel()
        mutable.update { it.copy(globalSearch = search.copy(pending = targets.size)) }
        globalSearchJob = updaterScope.launch {
            val requests = Semaphore(4)
            coroutineScope {
                targets.forEach { (source, extension) ->
                    launch {
                        val result = requests.withPermit { searchSource(source, extension, search.query) }
                        ensureActive()
                        synchronized(operationLock) publishResults@{
                            if (!isActive) return@publishResults
                            // Kept in the order they arrive, so nothing on screen moves while others still load.
                            mutable.update { st ->
                                st.copy(globalSearch = st.globalSearch.copy(
                                    results = st.globalSearch.results + result,
                                    pending = st.globalSearch.pending - 1,
                                ))
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The first page of [query] on one source; a source that fails or takes too long says so in the result. Only a caller
     * that offers a browser check itself passes [takeOver], as that drops the app-wide notice.
     */
    private suspend fun searchSource(
        source: BrowseSource,
        extension: SearchSource,
        query: String,
        takeOver: BrowserChallenges? = null,
    ): SourceSearchResult = try {
        val novels = withTimeoutOrNull(15_000) { extension.searchNovels(query, 1, emptyList()) }
        if (novels == null) SourceSearchResult(source, emptyList(), "The source timed out", SourceFailure(SourceFailureKind.TIMEOUT))
        else SourceSearchResult(source, novels.distinctBy { it.url })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: VirtualMachineError) {
        throw fatal
    } catch (failure: Throwable) {
        System.getLogger("SourceSearch").log(System.Logger.Level.WARNING, "Source ${source.sourceId} search failed", failure)
        SourceSearchResult(source, emptyList(), "Search failed for this source. Try again.", sourceFailure(failure, takeOver))
    }

    fun openSearchResult(sourceId: Long, url: String) = navigate {
        val current = state.value
        check(current.view == View.BROWSE && !current.offline) { "This search is no longer current" }
        val novel = current.globalSearch.results.firstOrNull { it.source.sourceId == sourceId }
            ?.novels?.firstOrNull { it.url == url } ?: error("This search result is no longer available")
        openCatalogNovel(sourceId, novel)
    }

    /**
     * Android's browsing history: reopens a novel seen in Browse. The copy stored when it was opened
     * is shown, so this works offline; only a novel no longer stored is fetched from its source again.
     * Back returns to where it was opened from: Browse's recently viewed row, or History.
     */
    fun openBrowsedNovel(key: NovelKey, title: String) = navigate {
        requireVisible(key)
        val origin = if (state.value.view == View.BROWSE) View.BROWSE else View.HISTORY
        val stored = openedBook(key)
        if (stored != null) {
            publishView { it.leaveBook(View.BOOK).copy(book = stored, bookOrigin = origin) }
        } else {
            check(!state.value.offline) { "Go online to open this novel again" }
            openCatalogNovel(key.sourceId, Novel(key.url, title, Language.UNKNOWN), origin)
        }
    }

    fun setBrowseMode(mode: BrowseMode) = browseInstead {
        check(mode in state.value.browseModes) { "This source does not offer ${mode.label.lowercase()} titles" }
        // Popular and Latest are unfiltered; Search starts blank.
        if (state.value.browseFilters?.applied == true) clearBrowseFilters()
        publishView { it.leaveBook(View.BROWSE).copy(browseMode = mode, browseQuery = "", browsePage = 0, browseHasMore = false,
            novels = emptyList()) }
        if (state.value.listsWithoutQuery) loadCatalog(reset = true)
    }

    fun search(query: String) = browseInstead {
        val text = query.trim()
        require(text.isNotEmpty()) { "Enter a title to search for" }
        check(BrowseMode.SEARCH in state.value.browseModes) { "This source cannot search" }
        // A plain search is separate from filtering, as on Android.
        if (state.value.browseFilters?.applied == true) clearBrowseFilters()
        publishView { it.leaveBook(View.BROWSE).copy(browseMode = BrowseMode.SEARCH, browseQuery = text, browsePage = 0,
            browseHasMore = false, novels = emptyList()) }
        loadCatalog(reset = true)
    }

    fun loadMore() = navigate {
        check(state.value.view == View.BROWSE && state.value.browseHasMore) { "There are no more titles to load" }
        loadCatalog(reset = false)
    }

    /** Popular and Latest load on arrival; Search waits for a submitted query. */
    private val ReaderState.listsWithoutQuery: Boolean
        get() = !offline && browseSource != null && browseMode != null && browseMode != BrowseMode.SEARCH

    /** [navigate], which also replaces a catalog page still loading instead of being ignored until it lands. */
    private fun browseInstead(action: suspend () -> Unit) {
        synchronized(operationLock) {
            val loading = catalogJob ?: return navigate(action)
            val waiting = afterCatalogJob != null
            afterCatalogJob = action
            if (waiting) return
            loading.invokeOnCompletion {
                synchronized(operationLock) { afterCatalogJob.also { afterCatalogJob = null } }?.let(::navigate)
            }
            loading.cancel()
        }
    }

    private suspend fun loadCatalog(reset: Boolean) {
        check(!state.value.offline) { "Browsing is unavailable offline" }
        val request = state.value
        val source = extensionFor(request.browseSource)?.source ?: error("Choose a source to browse")
        val mode = request.browseMode ?: error("This source has no catalog to browse")
        val page = if (reset) 1 else request.browsePage + 1
        val filtered = mode == BrowseMode.SEARCH && request.browseFilters?.applied == true
        val filters = if (filtered) synchronized(filterLock) { filterList.takeIf { filterSource === source } }
            ?: error("The filters changed; apply them again") else emptyList()
        val job = currentCoroutineContext().job
        synchronized(operationLock) {
            // Left before the request went out.
            if (state.value.browseSource != request.browseSource) return
            catalogJob = job
        }
        // Asked for beside this operation: a source that ignores cancellation must not keep the app busy once it was left.
        val answer = updaterScope.async { catalogPage(source, mode, request.browseQuery, page, filters) }
        val result = try {
            answer.await()
        } finally {
            answer.cancel()
            synchronized(operationLock) { catalogJob = null }
        }
        publishView { current ->
            // A result for another source, listing, query or filter set is dropped.
            if (current.browseSource != request.browseSource || current.browseMode != mode || current.browseQuery != request.browseQuery ||
                current.browseFilters?.applied != request.browseFilters?.applied) current
            else {
                val listing = mergeCatalog(if (reset) emptyList() else current.novels, result)
                current.leaveBook(View.BROWSE).copy(novels = listing.novels, browsePage = page, browseHasMore = listing.hasMore)
            }
        }
    }

    fun details(novel: Novel) = navigate {
        check(state.value.view == View.BROWSE && novel in state.value.novels) { "This catalog selection is no longer current" }
        check(!state.value.offline) { "Novel refresh is unavailable offline" }
        val sourceId = state.value.browseSource ?: error("Select a source first")
        openCatalogNovel(sourceId, novel)
    }

    /**
     * Keyed by the listing's URL, as Android keys it, never by the URL the source's details give:
     * the sync id is made from the key, so both apps have to agree on it.
     */
    private suspend fun openCatalogNovel(sourceId: Long, novel: Novel, origin: View = View.BROWSE) {
        val loaded = extensionFor(sourceId) ?: error("This source is no longer installed")
        val key = NovelKey(loaded.sourceId, novel.url)
        requireVisible(key)
        val source = loaded.source
        check(hasChapterList(source) || source is EpubSource) { "This source's chapter list is unsupported" }
        val details = source.getNovelDetails(novel)
        if (source is EpubSource) {
            // A whole-book source lists its chapters once the book is downloaded, which the reader asks for
            // (Load chapters): a download may be large or count against the user's quota at the source.
            adoptListingKey(key, details.url)
            library.rememberSourceBook(key, mergeNovelMetadata(novel, details).copy(url = key.url))
            val book = checkNotNull(openedBook(key))
            publishView { it.leaveBook(View.BOOK).copy(book = book, bookOrigin = origin) }
            return
        }
        // The chapter list is asked for with the source's own details, as Android asks.
        val chapters = sourceChapters(source, details.copy(url = details.url.ifBlank { key.url }))
        check(chapters.isNotEmpty()) { "The source returned no chapters" }
        adoptListingKey(key, details.url)
        val book = rememberListed(key, details.copy(url = key.url), chapters)
        publishView { it.leaveBook(View.BOOK).copy(book = book, bookOrigin = origin) }
    }

    /** Stores [novel] with the list its source gave. When that one is refused, a library novel shows the issue. */
    private fun rememberListed(key: NovelKey, novel: Novel, chapters: List<Chapter>): SavedBook {
        val noted = state.value.updateIssues.any { it.key == key && it.message in LIST_KEPT_ISSUES }
        var kept: String? = null
        val book = library.remember(key, novel, chapters) { kept = it }
        if (book.favorite && (kept != null || noted)) publishUpdateResults(key)
        else kept?.let { reason -> mutable.update { it.copy(error = reason) } }
        return book
    }

    /**
     * An older desktop stored a novel from Browse under the URL its source's details gave ([detailsUrl]).
     * Opened from its listing again, that copy folds into [listing], with all that was kept for it.
     * Only when the details URL is the listing's written out in full ([isAbsoluteSpellingOf]): two
     * listings whose details agree otherwise can be two novels, as Android keeps them.
     */
    private fun adoptListingKey(listing: NovelKey, detailsUrl: String?) {
        val old = olderDesktopKey(listing, detailsUrl) ?: return
        if (library.book(old) == null) return
        requireVisible(old)
        // A download of the old copy in flight would write under a key that is gone; it starts again under the new one.
        downloadWorker.interruptWhere { it.key.novel == old }
        library.foldBooks(mapOf(old to listing))
        downloadWorker.wake()
    }

    private fun olderDesktopKey(listing: NovelKey, detailsUrl: String?): NovelKey? =
        detailsUrl?.takeIf { isAbsoluteSpellingOf(it, listing.url) }?.let { NovelKey(listing.sourceId, it) }

    /** Previews a listed novel without leaving Browse. A stored copy is shown as it is; any other is loaded from its source. */
    fun openQuickView(sourceId: Long, url: String) = synchronized(operationLock) {
        if (closing.get()) return@synchronized
        val current = state.value
        check(current.view == View.BROWSE) { "This title is no longer listed" }
        val listed = when (current.browseSource) {
            null -> current.globalSearch.results.firstOrNull { it.source.sourceId == sourceId }?.novels.orEmpty()
            sourceId -> current.novels
            else -> emptyList()
        }
        startQuickView(sourceId, listed.firstOrNull { it.url == url } ?: error("This title is no longer listed"))
    }

    fun closeQuickView() = synchronized(operationLock) {
        quickViewJob?.cancel()
        mutable.update { it.copy(quickView = null) }
    }

    /** Callers hold [operationLock]. */
    private fun startQuickView(sourceId: Long, listing: Novel) {
        val extension = extensionFor(sourceId) ?: error("This source is no longer installed")
        val key = NovelKey(sourceId, listing.url)
        requireVisible(key)
        val stored = library.book(key)?.takeUnless { it.chaptersIncomplete || it.chapters.isEmpty() }
        check(stored != null || !state.value.offline) { "Go online to preview this novel" }
        val preview = QuickView(
            id = quickViewIds.incrementAndGet(), listing = listing, key = key, sourceName = extension.source.name,
            novel = stored?.effectiveNovel() ?: listing, chapters = stored?.chapters, loading = stored == null,
        )
        quickViewJob?.cancel()
        mutable.update { it.copy(quickView = preview) }
        if (stored == null) quickViewJob = updaterScope.launch { loadQuickView(preview, extension.source) }
    }

    private suspend fun loadQuickView(preview: QuickView, source: Source) {
        fun show(change: (QuickView) -> QuickView?) = mutable.update { st ->
            val open = st.quickView?.takeIf { it.id == preview.id } ?: return@update st
            st.copy(quickView = change(open))
        }
        try {
            val details = source.getNovelDetails(preview.listing)
            // Keyed by the listing, as Android keys it; the source's own URL only asks for the chapters.
            val fetched = mergeNovelMetadata(preview.listing, details)
            // An older desktop's copy is shown as the one it becomes when the novel is added.
            val stored = library.book(preview.key) ?: olderDesktopKey(preview.key, details.url)?.let { old ->
                library.book(old)?.also { requireVisible(old) }
            }
            val shown = stored?.copy(novel = fetched)?.effectiveNovel() ?: fetched
            show { it.copy(novel = shown, fetched = fetched, sourceUrl = details.url) }
            // A whole-book source has its chapters only once the book is downloaded, as on Android.
            if (source is EpubSource) {
                show { it.copy(chapters = stored?.chapters.orEmpty(), loading = false) }
                return
            }
            val chapters = sourceChapters(source, fetched.copy(url = details.url.ifBlank { fetched.url }))
            check(chapters.isNotEmpty()) { "The source returned no chapters" }
            show { it.copy(chapters = chapters, loading = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            val message = failure.message ?: failure.javaClass.simpleName
            synchronized(operationLock) {
                // Closed or replaced while the source was still answering.
                if (closing.get() || state.value.quickView?.id != preview.id) return
                // The browser check card explains itself behind the sheet, so the sheet makes way for it.
                if (challenges?.failed(failure) { retryQuickView(preview) } == true) {
                    mutable.update { it.copy(quickView = null, error = "browser_check") }
                } else show { it.copy(loading = false, error = message) }
            }
        }
    }

    /** After Verify in browser. Off Browse there is no listing to preview over, so the retry is spent. */
    private fun retryQuickView(preview: QuickView): Boolean = synchronized(operationLock) {
        if (!closing.get() && state.value.view == View.BROWSE) {
            mutable.update { it.copy(error = null) }
            startQuickView(preview.key.sourceId, preview.listing)
        }
        true
    }

    /** Adds the previewed novel to the library, or removes it, leaving the sheet open. */
    fun setQuickViewLibrary(inLibrary: Boolean) = operate {
        val preview = state.value.quickView ?: return@operate
        requireVisible(preview.key)
        if (inLibrary) storeQuickView(preview)
        setMembership(preview.key, inLibrary)
        mutable.update { it.copy(library = library.saved()) }
    }

    /**
     * Opens the full details with what the sheet loaded from the source. A stored copy is refreshed first,
     * as a click on the result does, unless the app is offline.
     */
    fun openQuickViewDetails() = navigate {
        val preview = state.value.quickView ?: error("This title is no longer listed")
        if (preview.chapters != null && (preview.fetched != null || state.value.offline)) {
            requireVisible(preview.key)
            val book = storeQuickView(preview)
            publishView { it.leaveBook(View.BOOK).copy(book = book, bookOrigin = View.BROWSE) }
        } else {
            check(!state.value.offline) { "Novel refresh is unavailable offline" }
            openCatalogNovel(preview.key.sourceId, preview.listing)
        }
    }

    private fun storeQuickView(preview: QuickView): SavedBook {
        val chapters = checkNotNull(preview.chapters) { "The chapter list is still loading" }
        val fetched = preview.fetched ?: return library.book(preview.key) ?: error("Novel is no longer stored")
        adoptListingKey(preview.key, preview.sourceUrl)
        if (extensionFor(preview.key.sourceId)?.source is EpubSource) return library.rememberSourceBook(preview.key, fetched)
        return rememberListed(preview.key, fetched, chapters)
    }

    fun showLibrary() {
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showLibrary
                return
            }
            pendingNavigation = null
            navigate(eager = { it.leaveBook(View.LIBRARY) }) { showSection(View.LIBRARY) }
        }
    }

    fun showHistory() {
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showHistory
                return
            }
            pendingNavigation = null
            navigate(eager = { it.leaveBook(View.HISTORY) }) { showSection(View.HISTORY) }
        }
    }

    fun showNovelUpdates() {
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showNovelUpdates
                return
            }
            pendingNavigation = null
            navigate(eager = { it.leaveBook(View.NOVEL_UPDATES) }) { showSection(View.NOVEL_UPDATES) }
        }
    }

    /** Opens a NovelUpdates series page, from a novel's page or anywhere else. */
    fun showNovelUpdatesSeries(slugOrUrl: String) {
        novelUpdates.openSeries(slugOrUrl)
        showNovelUpdates()
    }

    fun showExtensions() {
        val previous = lastCatalogCheck
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showExtensions
                return
            }
            pendingNavigation = null
            navigate(eager = { it.leaveBook(View.EXTENSIONS) }) {
                showSection(View.EXTENSIONS)
                mutable.update { it.copy(extensionNotice = null) }
                // A first visit joins an in-flight check so its failures still appear on this screen.
                if (!state.value.offline && state.value.repositories.any { it.enabled && !it.refreshed }) {
                    try { refreshCatalogs(previous = previous) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { publishExtensions(failure.message) }
                }
            }
        }
    }

    fun showSettings() {
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showSettings
                return
            }
            pendingNavigation = null
            if (state.value.view != View.READER) {
                mutable.update { it.leaveBook(View.SETTINGS).copy(error = drainingQueuedError) }
                return
            }
        }
        navigate { showSection(View.SETTINGS) }
    }

    fun reviewCopy(id: Long, session: String, delete: Boolean) = operate {
        val current = state.value
        require(current.view == View.BOOK && current.chapterSession == session)
        val book = checkNotNull(current.book)
        requireVisible(book.key)
        val item = book.recovery.single { it.id == id }
        if (delete) {
            val before = library.protectedIllustrationUrls()
            library.deleteRecovery(book.key, id)
            synchronized(pendingImages) {
                removeImages(before - library.protectedIllustrationUrls() - pendingImages.values.flatten().toSet())
            }
            mutable.update { it.copy(book = library.book(book.key), library = library.saved()) }
            return@operate
        }
        // A recovery projection has no history, observation, checkpoint writer or network fallback.
        val chapter = Chapter("recovery/$id", item.title)
        val pages = library.savedCopy(book.key, id).mapNotNull { page ->
            val image = page.content as? PageContent.Image ?: return@mapNotNull page
            if (image.url.startsWith("data:image/")) return@mapNotNull page
            val file = cachedImage(image.url) ?: return@mapNotNull null
            page.copy(content = PageContent.Image("data:${file.mime};base64," + java.util.Base64.getEncoder().encodeToString(file.bytes)))
        }
        val projection = ReadingProjection.create(ChapterKey(book.key, chapter.url), pages,
            pages.mapIndexed { ordinal, page -> ProjectedPage(ordinal, page) })
        requireVisible(book.key)
        publishView {
            require(it.chapterSession == session)
            it.leaveBook(View.READER).copy(book = book, chapter = chapter, pages = pages, projection = projection, recoveryOpen = true)
        }
    }

    fun manageRecovery(path: Path?) = operate {
        val source = library.upgradeRecovery
        if (path == null) {
            Files.delete(source)
            mutable.update { it.copy(upgradeAvailable = false) }
        } else {
            require(path.toAbsolutePath().normalize() != source.toAbsolutePath().normalize())
            Files.copy(source, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun back() = navigate {
        val current = state.value
        when (current.view) {
            View.READER -> {
                val book = current.book?.let { library.book(it.key) } ?: current.book
                publishView { it.leaveBook(View.BOOK).copy(book = book) }
            }
            View.BOOK -> showSection(current.bookOrigin)
            else -> Unit
        }
    }

    private suspend fun showSection(section: View) {
        when (section) {
            View.LIBRARY -> {
                val saved = library.saved()
                publishView { it.leaveBook(section).copy(library = saved) }
            }
            View.UPDATES -> synchronized(publishLock) {
                val saved = library.saved()
                val feed = library.libraryUpdates()
                val issues = library.updateIssues()
                publishView { it.leaveBook(section).copy(library = saved, updates = feed, updateIssues = issues) }
            }
            View.HISTORY -> {
                lastHistoryOpen?.join()
                val entries = library.openedHistory()
                publishView { it.leaveBook(section).copy(history = entries) }
            }
            else -> publishView { it.leaveBook(section) }
        }
    }

    private fun ReaderState.leaveBook(view: View): ReaderState {
        stopMigration()
        openFetchJob?.cancel()
        openFetchJob = null
        activeContinued?.closed()
        activeContinued = null
        finishedOfferResume = null
        // Another page of the same listing may land while the sheet is open over it.
        if (view != View.BROWSE) quickViewJob?.cancel()
        return copy(
            chapterSession = java.util.UUID.randomUUID().toString(), recoveryOpen = false,
            quickView = quickView.takeIf { view == View.BROWSE },
            view = view, book = null, chapter = null, pages = emptyList(), projection = null,
            observedAnchor = null, storageObservation = null, checkpointLoad = null,
            restoreTarget = null, placeOffer = null, positionNotice = null,
            exportNotice = null, migration = null,
        )
    }

    /**
     * Searches the sources [query] could move the open novel to, or only [sourceIds] of those: the one it is on now,
     * which may have another copy, and those in [languages]. Whole-book sources are asked by themselves only
     * for a novel that is a whole book, or when there is nothing else to ask.
     */
    fun startMigration(query: String, languages: List<String> = emptyList(), sourceIds: Set<Long>? = null) {
        val term = query.trim()
        require(term.isNotEmpty()) { "Enter a title to search for" }
        synchronized(operationLock) {
            val current = state.value
            val book = current.book ?: error("Open a novel first")
            requireVisible(book.key)
            check(current.view == View.BOOK) { "Open a novel first" }
            check(!current.offline) { "Go online to migrate novels" }
            check(book.key.sourceId != ANDROID_LOCAL_SOURCE_ID) { "Local books cannot be migrated" }
            if (closing.get()) return
            stopMigration()
            val candidates = browseSources().filter {
                canMigrateTo(extensionFor(it.sourceId)?.source) &&
                    (it.sourceId == book.key.sourceId || matchesContentLanguage(it.lang, languages))
            }
            val optional = optionalCandidates(candidates, isWholeBook(book, extensionFor(book.key.sourceId)?.source))
            val asked = candidates.map { it.sourceId }.filter { if (sourceIds == null) it !in optional else it in sourceIds }
            mutable.update { it.copy(migration = MigrationState(book.key, term, candidates, optional), error = null) }
            migrationJob = SupervisorJob(updaterScope.coroutineContext.job)
            searchMigration(asked)
        }
    }

    /** Asks [sourceIds] again, or for the first time when they were not selected, for the current search's title. */
    fun searchMigrationSources(sourceIds: List<Long>) {
        synchronized(operationLock) {
            check(!state.value.offline) { "Go online to migrate novels" }
            if (closing.get()) return
            searchMigration(sourceIds)
        }
    }

    /** Adds each answer of [sourceIds] to the results. Callers hold [operationLock]. */
    private fun searchMigration(sourceIds: Collection<Long>) {
        val parent = migrationJob ?: return
        val migration = state.value.migration ?: return
        val targets = migration.candidates.filter { it.sourceId in sourceIds && it.sourceId !in migration.searching }.mapNotNull { source ->
            (extensionFor(source.sourceId)?.source as? SearchSource)?.let { source to it }
        }
        if (targets.isEmpty()) return
        val refreshing = targets.mapTo(HashSet()) { it.first.sourceId }
        mutable.update { st ->
            // A successful search may have returned URLs for an old mirror. Do not offer
            // them while refreshing. Keep failures visible with their retry spinner.
            st.copy(migration = st.migration?.copy(
                searching = st.migration.searching + refreshing,
                results = st.migration.results.filterNot { it.source.sourceId in refreshing && it.novels.isNotEmpty() },
            ))
        }
        val requests = Semaphore(4)
        targets.forEach { (source, extension) ->
            updaterScope.launch(parent) {
                val found = requests.withPermit { searchSource(source, extension, migration.query, takeOver = challenges) }
                // The novel's own source finds the novel itself too.
                val result = found.copy(novels = found.novels.filterNot { isSameBook(migration.sourceKey, source.sourceId, it.url) })
                synchronized(operationLock) {
                    if (migrationJob === parent && parent.isActive) {
                        mutable.update { it.copy(migration = it.migration?.answered(result)) }
                    }
                }
            }
        }
    }

    /**
     * Loads a search result's details and chapters to compare with the open novel. Another call replaces it. A whole
     * book has its chapters only in its file, which counts against a quota at some sources, so
     * [downloadMigrationTarget] waits until the user asks. A book stored here already has them.
     */
    fun previewMigration(targetSourceId: Long, targetNovelUrl: String) {
        synchronized(operationLock) {
            val current = state.value
            val sourceBook = current.book ?: error("Open a novel first")
            val migration = current.migration?.takeIf { it.sourceKey == sourceBook.key } ?: error("Start a migration search first")
            requireVisible(sourceBook.key)
            requireVisible(NovelKey(targetSourceId, targetNovelUrl))
            check(!current.offline) { "Go online to preview migration" }
            val result = migration.results.firstOrNull { it.source.sourceId == targetSourceId }
                ?: error("Target source is no longer available")
            val candidate = result.novels.firstOrNull { it.url == targetNovelUrl }
                ?: error("Target novel is no longer in search results")
            val source = extensionFor(targetSourceId)?.source ?: error("Target extension is not installed")
            check(canMigrateTo(source)) { "This source does not support chapter lists" }
            if (closing.get()) return
            val wholeBook = isWholeBook(sourceBook, extensionFor(sourceBook.key.sourceId)?.source)
            loadMigrationPreview(migration.copy(preview = null), targetSourceId) {
                val details = source.getNovelDetails(candidate)
                // The target is keyed by the search result, as Android keys it.
                val merged = mergeNovelMetadata(candidate, details)
                if (source is EpubSource) {
                    val stored = library.book(NovelKey(targetSourceId, targetNovelUrl))
                        ?.takeIf { it.chapters.isNotEmpty() && it.chapters.all { chapter -> chapter.url in it.downloaded } }
                    return@loadMigrationPreview if (stored != null) {
                        // As when it is opened: its file said more than its page does.
                        val novel = mergeNovelMetadata(merged, stored.novel).copy(url = merged.url)
                        migrationPreview(sourceBook, result.source, novel, stored.chapters, wholeBook)
                    } else {
                        migrationPreview(sourceBook, result.source, merged, emptyList(), wholeBook)
                            .copy(toDownload = chapterListNovel(merged, details))
                    }
                }
                val chapters = sourceChapters(source, merged.copy(url = details.url.ifBlank { merged.url }))
                if (chapters.isEmpty()) null else migrationPreview(sourceBook, result.source, merged, chapters, wholeBook)
            }
        }
    }

    /** Downloads the previewed whole book and compares its chapters. [confirmMigration] stores that same file. */
    fun downloadMigrationTarget() {
        synchronized(operationLock) {
            val current = state.value
            val book = current.book ?: error("Open a novel first")
            val migration = current.migration?.takeIf { it.sourceKey == book.key } ?: error("Start a migration search first")
            val preview = migration.preview ?: error("Select a target novel to migrate to")
            val request = preview.toDownload ?: return
            check(!current.offline) { "Go online to download this book" }
            val target = migration.candidates.firstOrNull { it.sourceId == preview.targetSourceId } ?: error("Target source is no longer available")
            val source = extensionFor(preview.targetSourceId)?.source as? EpubSource ?: error("Target extension is not installed")
            if (closing.get() || migration.previewLoading) return
            loadMigrationPreview(migration, preview.targetSourceId) {
                val account = if (library.autoUploadSourceBooks()) syncHook.account() else null
                val bytes = source.getEpub(request)
                val path = java.nio.file.Files.createTempFile("grimoire-source-", ".epub")
                try {
                    val file = withContext(Dispatchers.IO) {
                        java.nio.file.Files.write(path, bytes)
                        val to = NovelKey(preview.targetSourceId, preview.targetNovel.url)
                        val hash = java.nio.file.Files.newInputStream(path).use(io.grimoire.reading.sync.LocalBooks::sha256)
                        val read = readSourceBook(path, hash, to.url, preview.targetNovel.title, lasting = library.hasLastingChapters(to))
                        SourceBookFile(read.novel, read.chapters, path, account, read.addresses)
                    }
                    migrationPreview(book, target, withEpubDetails(preview.targetNovel, file.epub),
                        sourceEpubChapters(preview.targetNovel.url, file.chapters, file.addresses),
                        isWholeBook(book, extensionFor(book.key.sourceId)?.source)).copy(file = file)
                } catch (failure: Throwable) {
                    java.nio.file.Files.deleteIfExists(path)
                    if (failure is IllegalArgumentException) throw UnreadableBookFile(failure)
                    throw failure
                }
            }
        }
    }

    /** Shows [migration] as loading, then what [load] returns; null when the target has no chapters. Callers hold [operationLock]. */
    private fun loadMigrationPreview(migration: MigrationState, targetSourceId: Long, load: suspend () -> MigrationPreview?) {
        migrationPreviewJob?.cancel()
        state.value.migration?.preview?.file?.close()
        mutable.update { it.copy(migration = migration.copy(previewLoading = true, previewFailure = null)) }
        lateinit var job: Job
        job = updaterScope.launch(start = CoroutineStart.LAZY) {
            var staged: SourceBookFile? = null
            val change: (MigrationState) -> MigrationState = try {
                val preview = load()
                staged = preview?.file
                if (preview != null) ({ it.copy(preview = preview) })
                else ({ it.copy(previewFailure = SourceFailure(SourceFailureKind.NO_CHAPTERS)) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (failure: Throwable) {
                System.getLogger("SourceSearch").log(System.Logger.Level.WARNING,
                    "Source $targetSourceId migration preview failed", failure)
                val why = sourceFailure(failure, challenges);
                { it.copy(previewFailure = why) }
            }
            synchronized(operationLock) {
                if (migrationPreviewJob === job && job.isActive && state.value.migration != null) {
                    mutable.update { st -> st.copy(migration = st.migration?.let { change(it).copy(previewLoading = false) }) }
                } else staged?.close()
            }
        }
        migrationPreviewJob = job
        job.start()
    }

    fun clearMigrationPreview() {
        synchronized(operationLock) {
            migrationPreviewJob?.cancel()
            migrationPreviewJob = null
            state.value.migration?.preview?.file?.close()
            mutable.update { st ->
                st.copy(migration = st.migration?.copy(previewLoading = false, preview = null, previewFailure = null))
            }
        }
    }

    /** Moves the open novel to the previewed copy. [deleteDownloads] also deletes the current copy's saved chapters. */
    fun confirmMigration(
        migrateChapters: Boolean,
        migrateCategory: Boolean,
        migrateRating: Boolean,
        deleteOld: Boolean,
        deleteDownloads: Boolean = false,
    ) = operate {
        val current = state.value
        val from = current.book?.key ?: error("Open a novel first")
        val preview = current.migration?.preview?.takeIf { it.sourceKey == from }
            ?: error("Select a target novel to migrate to")
        check(preview.toDownload == null) { "Download this book first" }
        val to = NovelKey(preview.targetSourceId, preview.targetNovel.url)
        requireVisible(from)
        requireVisible(to)
        val migrated = library.migrateBook(BookMigration(
            from = from,
            to = to,
            novel = preview.targetNovel,
            chapters = preview.targetChapters,
            chapterMatches = preview.chapterMatches,
            targetPackage = extensionFor(to.sourceId)?.packageName,
            carryProgress = migrateChapters,
            carryShelf = migrateCategory,
            carryDetails = migrateRating,
            removeOriginal = deleteOld,
            file = preview.file,
        ), clock())
        stopMigration()
        mutable.update { it.copy(view = View.BOOK, book = migrated, library = library.saved(), migration = null) }
        novelUpdates.reload()
        if (deleteDownloads) {
            val saved = library.book(from)?.downloaded.orEmpty() + library.bookDownloadStatuses(from).keys
            deleteSavedChapters(saved.map { ChapterKey(from, it) })
            downloadWorker.interruptWhere { it.key.novel == from }
            mutable.update { it.copy(library = library.saved()) }
            publishDownloadQueue()
        }
    }

    fun cancelMigration() {
        synchronized(operationLock) {
            stopMigration()
            mutable.update { it.copy(migration = null) }
        }
    }

    private fun stopMigration() = synchronized(operationLock) {
        migrationJob?.cancel()
        migrationJob = null
        migrationPreviewJob?.cancel()
        migrationPreviewJob = null
        state.value.migration?.preview?.file?.close()
    }

    /** Test hook to seed a migration preview without requiring live network extensions. */
    internal fun seedMigrationPreviewForTest(preview: MigrationPreview) {
        mutable.update { it.copy(migration = MigrationState(preview.sourceKey, preview.targetNovel.title, preview = preview)) }
    }

    fun setHistoryRecording(enabled: Boolean) {
        synchronized(operationLock) {
            if (closing.get()) return
            val gen = historyRecordingGeneration.incrementAndGet()
            if (!enabled) {
                openFetchJob?.cancel()
                openFetchJob = null
                activeContinued = null
                if (state.value.view == View.READER) awaitingPublicMovement = true
            }
            mutable.update {
                it.copy(
                    historyRecording = enabled,
                    // Keep the in-memory recovery position while in Incognito; drop it when leaving Incognito.
                    seenAt = if (enabled) null else it.seenAt,
                    reopenedAt = if (enabled) null else it.reopenedAt,
                    observedAnchor = if (enabled) null else it.observedAnchor,
                    placeOffer = if (!enabled) null else it.placeOffer,
                    error = null,
                )
            }
            settingsScope.launch {
                var flushFailure: Exception? = null
                if (!enabled) {
                    try {
                        flushStoredPositions()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        flushFailure = failure
                    }
                }
                try {
                    // A later toggle owns the gate: never let this older flush overwrite it.
                    if (historyRecordingGeneration.get() != gen) return@launch
                    // The Incognito gate is always written, even when the last public place could not be saved.
                    library.setHistoryRecording(enabled)
                    if (enabled && state.value.view == View.HISTORY) refreshHistory()
                    val placeFailure = flushFailure
                    if (placeFailure != null && historyRecordingGeneration.get() == gen) {
                        System.getLogger("Reader").log(System.Logger.Level.WARNING,
                            "Saving reading place before Incognito failed (${placeFailure.javaClass.simpleName})")
                        mutable.update { current ->
                            current.copy(error = "Could not save your reading place. Turn Incognito off and on again to retry.")
                        }
                    }
                } catch (failure: Exception) {
                    if (historyRecordingGeneration.get() != gen) return@launch
                    val stored = runCatching { library.historyRecording() }.getOrElse { !enabled }
                    mutable.update { current ->
                        current.copy(
                            historyRecording = stored,
                            error = "Could not save history setting: ${failure.message ?: failure.javaClass.simpleName}",
                        )
                    }
                }
            }
        }
    }

    fun setAppearance(appearance: DesktopAppearance) = updateAppearance(
        updatesThemeMode = true,
        updatesColorTheme = true,
        optimistic = { appearance },
        write = { library.setAppearance(appearance) },
    )

    fun setThemeMode(themeMode: ThemeMode) = updateAppearance(
        updatesThemeMode = true,
        updatesColorTheme = false,
        optimistic = { it.copy(themeMode = themeMode) },
        write = { library.setThemeMode(themeMode) },
    )

    fun setColorTheme(colorTheme: ColorTheme) = updateAppearance(
        updatesThemeMode = false,
        updatesColorTheme = true,
        optimistic = { it.copy(colorTheme = colorTheme) },
        write = { library.setColorTheme(colorTheme) },
    )

    private fun updateAppearance(
        updatesThemeMode: Boolean,
        updatesColorTheme: Boolean,
        optimistic: (DesktopAppearance) -> DesktopAppearance,
        write: () -> Unit,
    ) {
        synchronized(operationLock) {
            if (closing.get()) return
            val modeGen = if (updatesThemeMode) themeModeGeneration.incrementAndGet() else null
            val colorGen = if (updatesColorTheme) colorThemeGeneration.incrementAndGet() else null
            mutable.update { it.copy(appearance = optimistic(it.appearance), error = null) }
            settingsScope.launch {
                try {
                    write()
                } catch (failure: Exception) {
                    val stored = runCatching { library.appearance() }.getOrNull()
                    mutable.update { current ->
                        val reconciled = if (stored == null) current.appearance else current.appearance.copy(
                            themeMode = if (modeGen != null && themeModeGeneration.get() == modeGen) stored.themeMode else current.appearance.themeMode,
                            colorTheme = if (colorGen != null && colorThemeGeneration.get() == colorGen) stored.colorTheme else current.appearance.colorTheme,
                        )
                        current.copy(
                            appearance = reconciled,
                            error = "Could not save appearance: ${failure.message ?: failure.javaClass.simpleName}",
                        )
                    }
                }
            }
        }
    }

    /** Applies immediately; the save runs in the background and reports a failure as an error. */
    fun setReaderSettings(settings: DesktopReaderSettings) = changeReaderSettings { settings }

    fun changeReaderSettings(update: (DesktopReaderSettings) -> DesktopReaderSettings) {
        synchronized(operationLock) {
            if (closing.get() || restoringReaderSettings) return
            val value = update(state.value.readerSettings).normalized()
            mutable.update { it.copy(readerSettings = value) }
            settingsScope.launch {
                try { library.setReaderSettings(value) }
                catch (failure: Exception) {
                    mutable.update { it.copy(error = "Could not save reader settings: ${failure.message ?: failure.javaClass.simpleName}") }
                }
            }
        }
    }

    fun clearError() {
        synchronized(operationLock) {
            if (state.value.error != null) mutable.update { it.copy(error = null) }
        }
    }

    fun readPrevious() = readAdjacent(-1)

    fun readNext() = readAdjacent(1)

    private fun readAdjacent(step: Int) {
        // As it is when the command comes: the next chapter can take a while to load.
        val finish = step > 0 && state.value.historyRecording && !awaitingPublicMovement
        navigateChapter { privateOpen -> readAdjacent(step, finish, privateOpen) }
    }

    private suspend fun readAdjacent(step: Int, finish: Boolean, privateOpen: Boolean) {
        val current = state.value
        check(current.view == View.READER) { "Open a chapter first" }
        val book = current.book ?: error("Open a novel first")
        val chapter = current.chapter ?: error("Open a chapter first")
        val finished = if (finish) {
            val page = privatePage?.takeIf { it.load === current.checkpointLoad }
            if (page == null || bindPublicPage(page) != null) ChapterKey(book.key, chapter.url) else null
        } else null
        val target = adjacentChapter(book.chapters, chapter, step) ?: error(if (step < 0) "This is the first chapter" else "This is the last chapter")
        val refreshedBook = library.book(book.key) ?: book
        readChapter(refreshedBook, target, current.bookOrigin, finished = finished, privateOpen = privateOpen)
    }

    /** Marks the active chapter in Reader read (e.g. after scrolling past threshold) without interrupting reading. */
    fun markCurrentChapterRead(afterScroll: Boolean = false) {
        val current = state.value
        val book = current.book ?: return
        val chapter = current.chapter ?: return
        if (current.view != View.READER || current.recoveryOpen || chapter.url in book.restricted) return
        // The UI can reach the threshold on the first public scroll, before its debounced position.
        if (!current.historyRecording || (awaitingPublicMovement && !afterScroll)) return
        val page = privatePage?.takeIf { it.load === current.checkpointLoad }
        val binding = if (page != null) bindPublicPage(page) ?: return else null
        if (afterScroll) awaitingPublicMovement = false
        // Finished again outside incognito, a chapter that was read in incognito only is an ordinary one.
        if (chapter.url in book.readChapters && chapter.url !in book.incognitoRead) return
        val key = ChapterKey(book.key, chapter.url)
        synchronized(operationLock) {
            if (closing.get()) return
            settingsScope.launch {
                runCatching {
                    // The reader may have gone on already. Only a changed owner retires the mark.
                    if (library.book(book.key)?.offers(chapter) != true) return@runCatching
                    val input = ReadingCompletionInput.MarkRead(key, System.currentTimeMillis())
                    if (binding == null) readingStates.prepareExplicit(input)?.let { readingStates.submit(it) }
                    else if (!library.completeIfCurrent(input, binding)) {
                        page?.let(::bindPublicPage)
                        return@runCatching
                    }
                    val reachedEnd = state.value.let { st ->
                        st.seenAt?.takeIf { it.opening === st.checkpointLoad }?.top == TopOfPage.End
                    }
                    library.promoteEndPlaceIfAtEnd(key, recording = true, reachedEnd = reachedEnd)
                    val updated = library.book(book.key)
                    val finishedResume = if (updated != null) {
                        finishedElsewhereResumeUrl(updated, chapter, finishedOfferResume?.takeIf { it.first == key }?.second)
                    } else null
                    mutable.update { st ->
                        val nextOffer = if (st.view == View.READER && updated != null && st.chapter?.url == chapter.url && st.historyRecording) {
                            resolvePlaceOffer(updated, st.chapter, library.keptPlace(key), st.placeOffer, clock(), finishedResume)
                        } else st.placeOffer
                        st.copy(
                            book = if (st.book?.key == book.key && updated != null) updated else st.book,
                            library = library.saved(),
                            placeOffer = nextOffer,
                        )
                    }
                }
            }
        }
    }

    /** One transaction for all of [chapters], so a failure or a cancelled operation leaves none of them marked. */
    internal suspend fun markChapters(chapters: Collection<ChapterKey>, read: Boolean, now: Long = System.currentTimeMillis(),
        asked: Collection<ChapterKey> = chapters, tap: ChapterMarkTap = library.markTap((asked + chapters).map { it.novel }, now)) =
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            var mirrorWritten = false
            library.markChapters(chapters, read, tap.at, asked, tap, onMirrorWritten = { mirrorWritten = true }) { context.ensureActive() }
            if (mirrorWritten) publishSyncedLibrary()
        }

    private fun markAction(keys: List<NovelKey>, block: suspend (ChapterMarkTap) -> Unit) {
        val tap = library.markTap(keys)
        operate { block(tap) }
    }

    /** [asked] are the chapters the command was about, also those that were as asked already. */
    fun markChaptersRead(chapterUrls: List<String>, read: Boolean, asked: List<String> = chapterUrls) {
        val book = state.value.book ?: return
        markAction(listOf(book.key)) { tap ->
            markChapters(chapterUrls.map { ChapterKey(book.key, it) }, read, asked = asked.map { ChapterKey(book.key, it) }, tap = tap)
            val updated = library.book(book.key)
            val openNow = state.value.takeIf { it.view == View.READER }?.chapter
            val finishedResume = if (updated != null && openNow != null && (openNow.url in chapterUrls || state.value.placeOffer is PlaceOfferView.Finished)) {
                finishedElsewhereResumeUrl(
                    updated,
                    openNow,
                    finishedOfferResume?.takeIf { it.first == ChapterKey(updated.key, openNow.url) }?.second,
                )
            } else null
            mutable.update { st ->
                val openChapter = st.chapter
                val nextOffer = if (st.view == View.READER && st.historyRecording && updated != null && openChapter != null &&
                    (openChapter.url in chapterUrls || st.placeOffer is PlaceOfferView.Finished)) {
                    resolvePlaceOffer(
                        updated,
                        openChapter,
                        library.keptPlace(ChapterKey(updated.key, openChapter.url)),
                        st.placeOffer,
                        clock(),
                        finishedResume,
                    )
                } else st.placeOffer
                st.copy(book = updated ?: st.book, library = library.saved(), placeOffer = nextOffer)
            }
        }
    }

    /** Same guards as a library update: a blank or truncated response never replaces the stored list. */
    fun refreshBook() = operate {
        val current = state.value.book ?: error("Open a novel first")
        check(current.key.sourceId != ANDROID_LOCAL_SOURCE_ID) { "Imported books are already stored on this device" }
        check(!state.value.offline) { "Go online to refresh this novel" }
        val loaded = extensionFor(current.key.sourceId) ?: error("This novel's source is not installed")
        val source = loaded.source
        if (source is EpubSource) {
            // Refreshing a whole-book novel downloads the book again: chapters keep their read state.
            enqueueEpub(current.key)
            return@operate
        }
        check(hasChapterList(source)) { "This source's chapter list is unsupported" }
        val details = source.getNovelDetails(current.novel)
        val chapters = sourceChapters(source, chapterListNovel(current.novel, details))
        (chapters as? ChapterListingResult)?.expected = current.chapters
        val outcome = storeRefresh(current.key, details, chapters, requireFavorite = false, claimed = true)
        publishUpdateResults(current.key)
        (outcome as? RefreshOutcome.Updated)?.warning?.let { error(it) }
    }

    /**
     * Applies a refresh to the store. When the source now lists chapters under other URLs, what this model
     * holds by URL follows: the chapter open in the reader, which keeps its pages and its place, the history
     * on screen and the download queue. [claimed] says that the caller is the operation that runs now.
     */
    private suspend fun storeRefresh(key: NovelKey, fetched: Novel, chapters: List<Chapter>, requireFavorite: Boolean,
        claimed: Boolean = false): RefreshOutcome {
        fun apply() = library.applyRefresh(key, fetched, chapters, requireFavorite, System.currentTimeMillis())
        fun readingUnlisted() = state.value.let { st ->
            st.view == View.READER && !st.recoveryOpen && st.book?.key == key && st.chapter?.let { open ->
                val raw = (chapters as? ChapterListingResult)?.raw ?: chapters.rows()
                chapters.singleOrNull { it.url == open.url }
                    ?.let { it.sameOwner(open) && it.locked == open.locked } != true || raw.count { it.url == open.url } != 1
            } == true
        }
        val outcome = if (!readingUnlisted()) apply() else {
            if (!claimed) claimDownloadCommit()
            val current = state.value
            val previous = current.checkpointLoad.takeIf { readingUnlisted() }
            try {
                if (previous != null) {
                    // The open view writes under the old URL: what it has is saved first, and nothing more until it has moved.
                    checkpoints.retire()
                    flushStoredPositions()
                    lastHistoryOpen?.join()
                }
                apply().also { result ->
                    val url = (result as? RefreshOutcome.Updated)?.moved?.get(current.chapter?.url)
                    if (previous != null && url != null) followOpenChapter(key, url, current.pages, previous)
                    else if (previous != null && result is RefreshOutcome.Updated) {
                        val latest = library.book(key)
                        if (latest != null && current.chapter?.let(latest::offers) != true) {
                            publishView { if (it.checkpointLoad === previous) it.leaveBook(View.BOOK).copy(book = latest) else it }
                        }
                    }
                }
            } finally {
                resumeClaimedReader(previous)
                if (!claimed) releaseBusy()
            }
        }
        if ((outcome as? RefreshOutcome.Updated)?.moved?.isNotEmpty() == true) publishMoved()
        return outcome
    }

    /** What this model lists by address, after chapters moved: the history on screen and the download queue. */
    private fun publishMoved() {
        if (state.value.history.isNotEmpty()) refreshHistory()
        publishDownloadQueue()
        downloadWorker.wake()
    }

    /**
     * The stored novel at [key], for the operation that opens it. A source EPUB whose chapters still have the numbers of an
     * earlier version gets their lasting addresses first.
     */
    private suspend fun openedBook(key: NovelKey): SavedBook? {
        val moved = withContext(Dispatchers.IO) {
            val move = library.readSourceMove(key) ?: return@withContext false
            lastHistoryOpen?.join()
            library.applySourceMove(move)
        }
        if (moved) {
            publishMoved()
            publishUpdateResults(key)
        }
        return library.book(key)
    }

    /** The chapter that was at [url], which the window can have from before this novel's chapters moved. */
    private fun SavedBook.chapterNow(url: String): Chapter? {
        val now = library.chapterNow(key, url) ?: return null
        return chapters.find { it.url == now }
    }

    /**
     * Gives the chapters of the library's source EPUBs their lasting addresses, one novel after the other. Only the move
     * itself holds up the window, not the reading of the file. A novel open in the reader waits until it is opened again.
     */
    internal suspend fun moveSourceBooks() {
        library.forgetSourceMoves()
        for (key in library.numberedSourceBooks()) {
            currentCoroutineContext().ensureActive()
            fun reading() = state.value.let { it.view == View.READER && it.book?.key == key }
            if (reading()) continue
            val move = library.readSourceMove(key) ?: continue
            claimDownloadCommit()
            try {
                lastHistoryOpen?.join()
                if (library.applySourceMove(move, ::reading)) {
                    publishMoved()
                    publishUpdateResults(key)
                }
            } finally {
                releaseBusy()
            }
        }
    }

    /** Replaces the file of the source EPUB at [key]; the chapter open in the reader follows. */
    private suspend fun replaceSource(key: NovelKey, replace: () -> SavedBook?): SavedBook? {
        fun reading() = state.value.let { it.view == View.READER && !it.recoveryOpen && it.book?.key == key && it.chapter != null }
        if (!reading()) return replace().also { publishMoved() }
        claimDownloadCommit()
        val current = state.value
        val previous = current.checkpointLoad.takeIf { reading() }
        try {
            if (previous != null) {
                checkpoints.retire()
                flushStoredPositions()
                lastHistoryOpen?.join()
            }
            val book = replace()
            val open = current.chapter?.url
            if (previous != null && book != null && open != null) {
                val now = library.chapterNow(key, open)
                if (now != null) followOpenChapter(key, now, book, previous)
                else publishView { if (it.checkpointLoad === previous) it.leaveBook(View.BOOK).copy(book = book) else it }
            }
            publishMoved()
            return book
        } finally {
            resumeClaimedReader(previous)
            releaseBusy()
        }
    }

    /** Shows the open chapter as the one it is now, at [url], with the text the new file has. */
    private suspend fun followOpenChapter(key: NovelKey, url: String, book: SavedBook, previous: ReaderCheckpointLoad) {
        val pages = library.readSavedContent(ChapterKey(key, url))?.let(::decodeChapterContent)
        if (pages != null) followOpenChapter(key, url, pages, previous)
        else publishView { if (it.checkpointLoad === previous) it.leaveBook(View.BOOK).copy(book = book) else it }
    }

    /** Shows the open chapter as the one it is now, at [url], with the [pages] it already has. */
    private suspend fun followOpenChapter(key: NovelKey, url: String, pages: List<NovelPage>, previous: ReaderCheckpointLoad) {
        try {
            val book = checkNotNull(library.book(key))
            val chapter = book.chapters.first { it.url == url }
            publishChapter(book, chapter, chapterLoader.load(ChapterKey(key, url)) { ChapterPageAccess.Available { pages } })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Such as a chapter that is locked now. The refresh itself is stored.
            System.getLogger("LibraryUpdate").log(System.Logger.Level.WARNING, "Could not follow the open chapter (${failure.javaClass.simpleName})")
            checkpoints.revoke(previous)
            mutable.update { it.copy(positionNotice = CheckpointNotice.RELOAD.message) }
        }
    }

    /**
     * Downloads the book the source delivers for [entry] and stores its chapters, read with the importer's
     * parser and limits (Android's `downloadBook`). The bytes are held only while they are read.
     */
    private suspend fun downloadSourceEpub(entry: QueuedDownload) {
        val key = entry.key.novel
        requireVisible(key)
        val source = extensionFor(key.sourceId)?.source as? EpubSource ?: throw EpubFailure("source_missing")
        val stored = library.book(key) ?: error("This novel is no longer available")
        val account = if (library.autoUploadSourceBooks()) syncHook.account() else null
        // Some listings already identify the file. Other sources can resolve a different
        // download URL in details, so don't try a potentially quota-consuming download twice.
        val novel = stored.novel
        val listing = novel.url.substringBefore('#')
        val download = if (listing.substringBefore('?').endsWith("/edition.php") &&
            Regex("[?&]md5=[a-fA-F0-9]{32}(&|$)").containsMatchIn(listing)
        ) {
            novel
        } else {
            chapterListNovel(novel, source.getNovelDetails(novel))
        }
        val bytes = source.getEpub(download)
        try {
            withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                withSourceFile(bytes) { file ->
                    replaceSource(key) {
                        library.keepSourceEpub(key, file, stored.effectiveNovel().title, System.currentTimeMillis(), account) {
                            context.ensureActive()
                            library.finishEpub(entry)
                        }
                    }
                }
            } ?: error("This novel is no longer available")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalArgumentException) {
            throw EpubFailure("invalid_epub", failure)
        } catch (failure: Exception) {
            throw EpubFailure("epub_save", failure)
        }
        publishUpdateResults(key)
    }

    private fun enqueueEpub(key: NovelKey) {
        requireVisible(key)
        library.tapLocker(key)
        library.enqueueEpub(key)
        challenges?.remind()
        publishDownloadQueue()
        downloadWorker.wake()
    }

    private fun finishEpubListing(key: NovelKey) {
        if (closing.get() || key !in state.value.chapterListing) return
        val entry = library.novelQueue(key).firstOrNull { it.key.url == SOURCE_EPUB }
        if (entry?.status == QueuedDownloadStatus.QUEUED) return
        mutable.update { st ->
            val listing = st.chapterListing[key] ?: return@update st
            st.copy(chapterListing = if (entry == null) st.chapterListing - key else
                st.chapterListing + (key to listing.copy(loading = false, error = entry.error)))
        }
    }

    fun downloadChapters(chapterUrls: List<String>) = operate {
        val book = state.value.book ?: error("Open a novel first")
        requireVisible(book.key)
        enqueueDownloads(mapOf(book.key to chapterUrls))
    }

    private fun enqueueDownloads(chapters: Map<NovelKey, List<String>>, addToLibrary: Boolean = false) {
        library.enqueueDownloads(chapters, addToLibrary)
        challenges?.remind()
        publishDownloadQueue()
        downloadWorker.wake()
    }

    fun showDownloads() {
        challenges?.remind()
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showDownloads
                return
            }
            pendingNavigation = null
            navigate(eager = { it.leaveBook(View.DOWNLOADS) }) { publishView { it.leaveBook(View.DOWNLOADS) } }
        }
    }

    /** The Downloads screen's open novels; only their chapters are published. */
    fun openDownloadChapters(keys: Set<NovelKey>) {
        openedDownloads = keys
        publishDownloadQueue()
    }

    /** Opens a novel from the Downloads screen, which also lists novels that have left the library. */
    fun openDownloadedBook(key: NovelKey) = navigate {
        requireVisible(key)
        val stored = openedBook(key) ?: error("This novel is no longer available")
        publishView { it.leaveBook(View.BOOK).copy(book = stored, bookOrigin = View.DOWNLOADS) }
    }

    fun readDownload(key: ChapterKey) = navigateChapter { privateOpen ->
        val book = openedBook(key.novel) ?: error("This novel is no longer available")
        val chapter = book.chapterNow(key.url)?.takeIf { !it.locked }
            ?: error("This chapter is locked or unavailable")
        readChapter(book, chapter, View.DOWNLOADS, privateOpen = privateOpen)
    }

    /** The queue entries of [targets] that the Downloads screen shows in one of [states]. */
    private fun queuedIn(targets: List<DownloadTarget>, states: Set<DownloadState>): List<Long> {
        val unlocked = state.value.hiddenShelvesUnlocked
        val running = if (networkEnabled.get() && !library.downloadsPaused()) downloadWorker.activeIds.toSet() else emptySet()
        return library.queuedDownloads(targets, unlocked).filter { it.stateAmong(running) in states }.map { it.id }
    }

    /** Takes the waiting, running or failed chapters of [targets] out of the queue; saved ones are not touched. */
    fun cancelDownloads(targets: List<DownloadTarget>, states: Set<DownloadState>) {
        val ids = queuedIn(targets, states).toSet()
        library.cancelDownloads(ids.toList(), state.value.hiddenShelvesUnlocked)
        downloadWorker.interruptWhere { it.id in ids }
        afterCancellation()
        publishDownloadQueue()
        downloadWorker.wake()
    }

    fun retryDownloads(targets: List<DownloadTarget>) {
        library.retryDownloads(queuedIn(targets, setOf(DownloadState.FAILED)), state.value.hiddenShelvesUnlocked)
        publishDownloadQueue()
        downloadWorker.wake()
    }

    /** The waiting chapters of [targets] download next and keep their order; running ones keep their slots. */
    fun moveDownloadsToTop(targets: List<DownloadTarget>) {
        library.moveDownloadsToTop(queuedIn(targets, setOf(DownloadState.QUEUED)), state.value.hiddenShelvesUnlocked)
        publishDownloadQueue()
    }

    /** Deletes the saved chapters of [targets]. Imported books are skipped, as on Android: their text has no other source. */
    fun deleteDownloaded(targets: List<DownloadTarget>) = background("Could not delete downloads") {
        targets.forEach { requireVisible(it.novel) }
        val keys = targets.filter { it.novel.sourceId != ANDROID_LOCAL_SOURCE_ID }.flatMap { target ->
            val pending = library.bookDownloadStatuses(target.novel).keys
            library.book(target.novel)?.downloaded.orEmpty().map { ChapterKey(target.novel, it) }
                .filter { it in target && it.url !in pending }
        }
        deleteSavedChapters(keys.distinct())
        publishUpdateResults(null)
        publishDownloadQueue()
    }

    /** Deletes saved text and the illustrations only it used. */
    private fun deleteSavedChapters(keys: List<ChapterKey>) {
        if (keys.isEmpty()) return
        val images = library.illustrationUrls(keys)
        library.deleteDownloads(keys)
        if (images.isEmpty()) return
        // A chapter often repeats the novel's cover, which the library still shows.
        val covers = keys.map { it.novel }.distinct().mapNotNull(library::book)
            .flatMap { listOfNotNull(it.novel.thumbnailUrl, it.effectiveNovel().thumbnailUrl) }
        synchronized(pendingImages) {
            // Read before the saved chapters: a download that ends in between has committed its images by then.
            val pending = pendingImages.values.flatten().toSet()
            val unused = images - pending - library.protectedIllustrationUrls() - covers.toSet()
            if (unused.isNotEmpty()) removeImages(unused)
        }
    }

    fun pauseDownloads(paused: Boolean) {
        library.setDownloadsPaused(paused)
        if (paused) downloadWorker.interrupt() else challenges?.remind()
        publishDownloadQueue()
        downloadWorker.wake()
    }

    fun setDownloadConcurrency(count: Int) {
        require(count in DOWNLOAD_CONCURRENCY_RANGE) { "Parallel downloads must be between 1 and 5" }
        library.setDownloadConcurrency(count)
        // Lowering it lets running chapters finish; raising it starts more at once.
        mutable.update { it.copy(downloadConcurrency = count) }
        downloadWorker.wake()
    }

    private fun afterCancellation() {
        downloadWorker.pruneHolds()
        state.value.chapterListing.filterValues { it.loading }.keys
            .filter { extensionFor(it.sourceId)?.source is EpubSource }.forEach(::finishEpubListing)
    }

    fun cancelQueuedDownload(id: Long) {
        if (library.cancelDownload(id, state.value.hiddenShelvesUnlocked)) downloadWorker.interrupt(id)
        afterCancellation()
        publishDownloadQueue()
        downloadWorker.wake()
    }

    fun retryQueuedDownload(id: Long) {
        library.retryDownload(id, state.value.hiddenShelvesUnlocked)
        publishDownloadQueue()
        downloadWorker.wake()
    }

    fun retryAllFailedDownloads() {
        library.retryAllFailedDownloads(state.value.hiddenShelvesUnlocked)
        publishDownloadQueue()
        downloadWorker.wake()
    }

    fun clearFailedDownloads() {
        library.clearFailedDownloads(state.value.hiddenShelvesUnlocked)
        publishDownloadQueue()
    }

    fun cancelAllDownloads() {
        val unlocked = state.value.hiddenShelvesUnlocked
        downloadWorker.interruptWhere { unlocked || !library.isHiddenBook(it.key.novel) }
        library.cancelAllDownloads(state.value.hiddenShelvesUnlocked)
        afterCancellation()
        publishDownloadQueue()
    }

    private fun publishDownloadQueue() {
        if (!closing.get()) mutable.update { it.copy(downloadQueueRevision = it.downloadQueueRevision + 1) }
    }

    private fun interruptHiddenDownload() {
        downloadWorker.interruptWhere { library.isHiddenBook(it.key.novel) }
    }

    private suspend fun fetchQueuedChapter(entry: QueuedDownload): List<NovelPage>? {
        val key = entry.key
        if (!state.value.hiddenShelvesUnlocked && library.isHiddenBook(key.novel)) {
            return null
        }
        val current = state.value
        val pages = if (current.view == View.READER && current.book?.key == key.novel && current.chapter?.url == key.url) {
            current.pages
        } else {
            val book = library.book(key.novel) ?: throw ChapterDownloadUnavailable("Novel is missing from the library")
            val chapter = book.chapters.firstOrNull { it.url == key.url && !it.locked }
                ?: throw ChapterDownloadUnavailable("Chapter is unavailable or locked")
            val extension = extensionFor(key.novel.sourceId)?.source
            if (extension is EpubSource) throw ChapterDownloadUnavailable("Refresh this book to download it again from its source")
            val source = extension as? PageListSource
                ?: throw ChapterDownloadUnavailable("The extension cannot download chapters")
            source.getPageList(chapter)
        }
        val images = pages.mapNotNullTo(HashSet()) { (it.content as? PageContent.Image)?.url }
        if (images.isNotEmpty()) synchronized(pendingImages) { pendingImages[entry.id] = images }
        cacheImages(pages)
        return pages
    }

    private suspend fun claimDownloadCommit(): ReaderState {
        while (true) {
            state.first { !it.busy }
            currentCoroutineContext().ensureActive()
            synchronized(operationLock) {
                if (closing.get()) throw CancellationException("Application closing")
                val current = state.value
                if (!current.busy) {
                    mutable.update { it.copy(busy = true) }
                    return current
                }
            }
        }
    }

    private suspend fun saveQueuedChapter(downloads: DownloadRepository, attempt: DownloadAttempt, pages: List<NovelPage>) {
        // Only the local commit reserves navigation. A slow source or image never holds it.
        val current = claimDownloadCommit()
        val key = attempt.key
        val chapter = current.chapter?.takeIf {
            current.view == View.READER && current.book?.key == key.novel && it.url == key.url
        }
        val previous = current.checkpointLoad.takeIf { chapter != null }
        var committed = false
        try {
            if (previous != null) {
                checkpoints.retire()
                flushStoredPositions()
            }
            try {
                check(downloads.commit(attempt, pages) is DownloadCommit.Committed) { "Download attempt is no longer current" }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // A write can commit before its reply fails. Preserve the committed receipt.
                val receipt = downloads.currentReceipt(key)
                if (receipt?.attemptId != attempt.id || receipt.digest != downloadDigest(encodeChapterContent(pages))) throw failure
            }
            committed = true
            publishUpdateResults(key.novel)
            if (chapter != null) {
                val saved = chapterLoader.load(key) { ChapterPageAccess.Unavailable(ChapterLoadFailure.SOURCE_UNAVAILABLE) }
                publishChapter(checkNotNull(current.book), chapter, saved)
            }
        } finally {
            if (previous != null && state.value.checkpointLoad === previous) {
                if (!committed) resumeClaimedReader(previous)
                else {
                    checkpoints.revoke(previous)
                    mutable.update { it.copy(positionNotice = CheckpointNotice.RELOAD.message) }
                }
            }
            releaseBusy()
        }
    }

    fun showUpdates() {
        synchronized(operationLock) {
            if (closing.get()) return
            if (state.value.busy) {
                pendingNavigation = ::showUpdates
                return
            }
            pendingNavigation = null
            navigate(eager = { it.leaveBook(View.UPDATES) }) { showSection(View.UPDATES) }
        }
    }

    /** Refreshes the whole library, one category, or the [UNCATEGORIZED_ID] novels. Runs beside reading and browsing. */
    fun updateLibrary(categoryId: Long?) = startLibraryUpdate(categoryId, scheduled = false)

    private fun startLibraryUpdate(categoryId: Long?, scheduled: Boolean) {
        synchronized(operationLock) {
            if (closing.get() || replacingLibrary || libraryUpdateJob?.isActive == true) return
            if (!state.value.hiddenShelvesUnlocked && categoryId in library.hiddenCategoryIds()) return
            if (state.value.offline) {
                // A scheduled update stays due and runs once the app is online again.
                if (!scheduled) mutable.update { it.copy(error = "Go online to update your library") }
                return
            }
            mutable.update { it.copy(libraryUpdate = LibraryUpdateProgress(0, 0, null, categoryId), error = null) }
            libraryUpdateJob = launchRefresh { runLibraryUpdate(categoryId, scheduled = scheduled) }
        }
    }

    /**
     * Refreshes [keys] only, regardless of the skip-completed setting; never moves the schedule.
     * Waits for a running update, whose targets were chosen before these novels existed.
     * Returns false when nothing will run (offline, closing or no keys).
     */
    private fun updateBooks(keys: Set<NovelKey>): Boolean {
        synchronized(operationLock) {
            if (closing.get() || replacingLibrary || keys.isEmpty() || state.value.offline) return false
            val running = libraryUpdateJob?.takeIf { it.isActive }
            if (running != null) {
                launchRefresh { running.join(); updateBooks(keys) }
                return true
            }
            mutable.update { it.copy(libraryUpdate = LibraryUpdateProgress(0, 0, null, null)) }
            libraryUpdateJob = launchRefresh { runLibraryUpdate(null, keys) }
            return true
        }
    }

    private fun launchRefresh(refresh: suspend () -> Unit): Job = updaterScope.launch { refresh() }.also { job ->
        refreshJobs += job
        job.invokeOnCompletion { refreshJobs -= job }
    }

    /** Queues a notification and an automatic download for a library novel, as its settings ask. */
    private fun noteNewChapters(key: NovelKey, found: List<Chapter>, autoDownloads: MutableMap<NovelKey, List<String>>) {
        if (library.isHiddenBook(key)) return
        val book = library.book(key)?.takeIf { it.favorite } ?: return
        val plan = planNewChapters(book.alerts, found)
        if (plan.readable + plan.locked > 0) {
            val alert = ChapterAlert(alertIds.incrementAndGet(), key, book.effectiveNovel().title, plan.readable, plan.locked)
            mutable.update { st -> st.copy(chapterAlerts = (st.chapterAlerts + alert).takeLast(MAX_PENDING_ALERTS)) }
        }
        if (plan.download.isNotEmpty()) autoDownloads.merge(key, plan.download) { a, b -> a + b }
    }

    /** Drops notifications the window has shown. */
    fun acknowledgeChapterAlerts(ids: Collection<Long>) {
        val shown = ids.toSet()
        mutable.update { st -> st.copy(chapterAlerts = st.chapterAlerts.filterNot { it.id in shown }) }
    }

    fun setNewChapterAlerts(key: NovelKey, change: (NewChapterAlerts) -> NewChapterAlerts) = mutateBook(key) {
        it.copy(alerts = change(it.alerts))
    }

    fun cancelLibraryUpdate() {
        libraryUpdateJob?.cancel()
    }

    private suspend fun runLibraryUpdate(categoryId: Long?, only: Set<NovelKey>? = null, scheduled: Boolean = false) {
        val startedAt = clock()
        val checked = AtomicInteger()
        val found = AtomicInteger()
        val warnings = AtomicInteger()
        val errors = AtomicInteger()
        val lastPublish = AtomicLong(0L)
        var finished = false
        var failed = false
        // Novels that asked for new chapters to be downloaded, drained after the refresh like Android.
        val autoDownloads = java.util.concurrent.ConcurrentHashMap<NovelKey, List<String>>()
        try {
            val settings = state.value.libraryUpdateSettings.visibleScope(library.categories())
            // Chosen novels may be outside the library (restored reading history).
            val hidden = library.hiddenBookKeys()
            // Only an explicitly selected, unlocked hidden category participates in a refresh.
            val unlockedCategory = categoryId?.takeIf { state.value.hiddenShelvesUnlocked }
            val targets = if (only != null) library.allBooks().filter { it.key in only && it.key !in hidden }
            else library.saved().filter { book ->
                book.key.sourceId != ANDROID_LOCAL_SOURCE_ID &&
                    (book.key !in hidden || unlockedCategory != null && book.categoryId == unlockedCategory) &&
                    settings.includes(book, categoryId) &&
                    !(settings.skipCompleted && book.effectiveNovel().status == NovelStatus.COMPLETED)
            }
            updater.run(
                targets,
                settings.concurrency,
                requireFavorite = only == null,
                onProgress = { done, total, title ->
                    mutable.update { st ->
                        val p = st.libraryUpdate ?: return@update st
                        st.copy(libraryUpdate = p.copy(done = done, total = total, current = title ?: p.current))
                    }
                },
                onNovelDone = { key, outcome ->
                    checked.incrementAndGet()
                    when (outcome) {
                        is RefreshOutcome.Updated -> {
                            found.addAndGet(outcome.newChapters)
                            if (outcome.warned) warnings.incrementAndGet()
                            if (outcome.found.isNotEmpty()) runCatching { noteNewChapters(key, outcome.found, autoDownloads) }
                        }
                        RefreshOutcome.Failed -> errors.incrementAndGet()
                        RefreshOutcome.Skipped -> Unit
                    }
                    // Re-reading the whole library per novel is quadratic; publish at most once a second.
                    val now = System.currentTimeMillis()
                    val previous = lastPublish.get()
                    if ((now - previous >= 1_000L && lastPublish.compareAndSet(previous, now)) ||
                        outcome.newChapters > 0 || state.value.book?.key == key) {
                        runCatching { publishUpdateResults(key) }
                    }
                },
            )
            finished = true
            if (autoDownloads.isNotEmpty()) enqueueDownloads(autoDownloads)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failed = true
            mutable.update { it.copy(error = "Library update failed: ${failure.message ?: failure.javaClass.simpleName}") }
        } finally {
            val summary = LibraryUpdateSummary(clock(), checked.get(), found.get(), warnings.get(),
                errors.get(), cancelled = !finished && !failed, failed = failed, categoryId = categoryId,
                targeted = only != null)
            // A targeted run (restored novels) is housekeeping; it keeps the library run's summary.
            if (!closing.get()) withContext(NonCancellable) {
                if (only == null) runCatching { library.setLastLibraryUpdate(summary) }
                // Only a completed whole-library run moves the schedule.
                val full = finished && categoryId == null && only == null
                if (full) runCatching { library.setLastFullLibraryUpdate(summary.finishedAt) }
                // A cancelled or failed automatic update waits for its next turn too, instead of restarting every
                // tick. One that closing the app cut short is not recorded, so the next launch runs it again.
                if (scheduled) runCatching { library.setLastScheduledLibraryUpdate(startedAt) }
                if (full || scheduled) mutable.update {
                    it.copy(lastLibraryUpdateRun = maxOf(it.lastLibraryUpdateRun, if (full) summary.finishedAt else startedAt))
                }
                runCatching { publishUpdateResults(null) }
            }
            mutable.update { st -> st.copy(libraryUpdate = null, lastLibraryUpdate = if (only == null) summary else st.lastLibraryUpdate) }
            // Restored reading history outside the library is not a library target. After a whole-library
            // run, finish its lists once per session, and only where the source is installed.
            if (finished && categoryId == null && only == null && !closing.get()) {
                val leftover = runCatching {
                    library.allBooks().filter {
                        !it.favorite && it.chaptersIncomplete && it.key !in leftoverAttempts && extensionFor(it.key.sourceId) != null
                    }.mapTo(HashSet()) { it.key }
                }.getOrDefault(emptySet())
                leftoverAttempts += leftover
                if (leftover.isNotEmpty()) updaterScope.launch { updateBooks(leftover) }
            }
        }
    }

    /**
     * Snapshot and publish happen under one lock, so a slower publisher can never put back
     * rows that a newer one (a later novel, a removal, a dismissal) already replaced.
     */
    private fun publishUpdateResults(key: NovelKey?) = synchronized(publishLock) {
        val saved = library.saved()
        val feed = library.libraryUpdates()
        val issues = library.updateIssues()
        val openKey = state.value.book?.key?.takeIf { key == null || it == key }
        val open = openKey?.let { library.book(it) }
        mutable.update { st ->
            st.copy(library = saved, updates = feed, updateIssues = issues,
                book = if (open != null && st.book?.key == open.key) open else st.book)
        }
    }

    /**
     * Another device keys a novel added from Browse by its listing URL; a copy this computer stored
     * under the source's full spelling of it before this version folds into that one. The open book
     * waits for a later pass, as does everything while an operation runs: the window, the reader and
     * the operation hold keys. A failure leaves both copies, and never keeps what sync wrote from being shown.
     */
    private fun foldRespelledBooks() {
        try {
            synchronized(operationLock) {
                if (closing.get() || state.value.busy) return
                val open = state.value.book?.key
                val folded = library.respelledBooks().filter { (from, into) -> from != open && into != open }
                if (folded.isEmpty()) return
                downloadWorker.interruptWhere { it.key.novel in folded }
                library.foldBooks(folded)
                downloadWorker.wake()
            }
        } catch (failure: Exception) {
            System.getLogger("NovelRespelling").log(System.Logger.Level.WARNING, "Could not fold older novel keys (${failure.javaClass.simpleName})")
        }
    }

    /** Shows what a sync wrote: novels, categories and read state, also of the open book and any kept offer. */
    internal fun publishSyncedLibrary() {
        if (closing.get()) return
        foldRespelledBooks()
        synchronized(publishLock) {
            syncedSourceNamesCache = library.syncedSourceNames()
            val saved = library.saved()
            val categories = library.categories()
            val feed = library.libraryUpdates()
            val issues = library.updateIssues()
            val open = state.value.book?.let { library.book(it.key) }
            val currentChapter = state.value.chapter
            val keptFor = if (state.value.view == View.READER && state.value.historyRecording && open != null && currentChapter != null) {
                ChapterKey(open.key, currentChapter.url)
            } else null
            val history = if (state.value.view == View.HISTORY) library.openedHistory() else null
            val kept = keptFor?.let { library.keptPlace(it) }
            val now = clock()
            mutable.update { st ->
                val updatedBook = if (open != null && st.book?.key == open.key) open else st.book
                val updatedOffer = if (
                    st.view == View.READER &&
                    updatedBook != null &&
                    st.chapter != null &&
                    st.historyRecording &&
                    keptFor != null &&
                    updatedBook.key == keptFor.novel &&
                    st.chapter.url == keptFor.url
                ) {
                    val preservedResume = finishedOfferResume?.takeIf { it.first == keptFor }?.second
                    resolvePlaceOffer(updatedBook, st.chapter, kept, st.placeOffer, now, preservedResume)
                } else st.placeOffer
                st.copy(library = saved, categories = categories, updates = feed, updateIssues = issues,
                    knownSourceNames = computeKnownSourceNames(st.sources),
                    bookSourceName = updatedBook?.takeIf { it.key.sourceId != ANDROID_LOCAL_SOURCE_ID }?.let { openBook ->
                        st.sources.firstOrNull { it.sourceId == openBook.key.sourceId }?.name ?: resolveSourceName(openBook.key)
                    },
                    history = history ?: st.history, book = updatedBook, placeOffer = updatedOffer)
            }
        }
        // Another device may have hidden a category that is updating or downloading here. Locking it here stops both too.
        if (!state.value.hiddenShelvesUnlocked) {
            if (state.value.libraryUpdate?.categoryId in library.hiddenCategoryIds()) cancelLibraryUpdate()
            interruptHiddenDownload()
        }
    }

    /**
     * Runs [clear], which empties the library, when nothing reads or writes it: refreshes and downloads
     * are stopped, the open book is closed with its position saved, and no other operation runs. Then
     * shows what is left. If [clear] fails, the library is as it was.
     */
    internal suspend fun replaceLibrary(clear: suspend () -> Unit) {
        // In the model's scope: closing the app waits for it, and a caller that gives up does not cut it short.
        scope.async { clearedLibrary(clear) }.await()
    }

    private suspend fun clearedLibrary(clear: suspend () -> Unit) {
        val stoppingDownloads = synchronized(operationLock) {
            check(!closing.get()) { "Grimoire is closing" }
            replacingLibrary = true
            quickViewJob?.cancel()
            refreshJobs.forEach { it.cancel() }
            downloadWorker.stop()
        }
        try {
            // A source that ignores cancellation is not waited for: what it brings finds no book to belong to.
            withTimeoutOrNull(UPDATER_SHUTDOWN_MS) { refreshJobs.toList().joinAll(); stoppingDownloads?.join() }
            claimDownloadCommit()
            try {
                checkpoints.retire()
                // Saved and not dropped, because the library stays if it cannot be emptied. One that cannot be saved goes with its book.
                try { flushStoredPositions() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) {}
                publishView { it.leaveBook(View.LIBRARY).copy(quickView = null) }
                lastHistoryOpen?.join()
                settingsScope.coroutineContext.job.children.toList().joinAll()
                withContext(Dispatchers.IO) { clear() }
                leftoverAttempts.clear()
                // The next sync brings the novels back with no chapter lists: each gets its one fetch again.
                listAttempts.clear()
                mutable.update { it.copy(chapterListing = emptyMap()) }
            } finally {
                try { showReplacedLibrary() } finally {
                    synchronized(operationLock) {
                        pendingNavigation = null
                        mutable.update { it.copy(busy = false) }
                    }
                }
            }
        } finally {
            replacingLibrary = false
            if (stoppingDownloads != null && !closing.get()) downloadWorker.start()
        }
    }

    private fun showReplacedLibrary() = synchronized(publishLock) {
        syncedSourceNamesCache = library.syncedSourceNames()
        val saved = library.saved()
        val categories = library.categories()
        val feed = library.libraryUpdates()
        val issues = library.updateIssues()
        val entries = library.openedHistory()
        mutable.update {
            it.copy(library = saved, categories = categories, updates = feed, updateIssues = issues, history = entries,
                knownSourceNames = computeKnownSourceNames(it.sources),
                bookSourceName = null,
                chapterAlerts = emptyList(), retryingIssues = emptySet(), libraryUpdate = null, hiddenShelvesUnlocked = false,
                downloadQueueRevision = it.downloadQueueRevision + 1)
        }
    }

    /** Checks shortly after launch, when asked to or when an update came due while the app was closed, and then on schedule. */
    private fun startLibraryUpdateScheduler() {
        updaterScope.launch {
            delay(LAUNCH_UPDATE_DELAY_MS)
            if (state.value.libraryUpdateSettings.updateOnLaunch || libraryUpdateDue()) startScheduledUpdate()
            while (isActive) {
                delay(SCHEDULER_TICK_MS)
                if (libraryUpdateDue()) startScheduledUpdate()
            }
        }
    }

    private fun libraryUpdateDue(): Boolean =
        nextLibraryUpdateAt(state.value.libraryUpdateSettings, state.value.lastLibraryUpdateRun)?.let { clock() >= it } == true

    private fun startScheduledUpdate() {
        if (state.value.library.isNotEmpty()) startLibraryUpdate(null, scheduled = true)
    }

    /**
     * Applies [change] to the latest settings at once, so quick successive toggles each build on
     * the previous one; saves run in order and the last one stores the final value.
     */
    fun changeLibraryUpdateSettings(change: (LibraryUpdateSettings) -> LibraryUpdateSettings) {
        val value = synchronized(operationLock) {
            if (closing.get()) return
            val current = state.value.libraryUpdateSettings
            val next = change(current).normalized()
                .let { if (it.sameSchedule(current)) it else it.copy(scheduledAt = clock()) }
            mutable.update { it.copy(libraryUpdateSettings = next) }
            next
        }
        background("Could not save library update settings") { library.setLibraryUpdateSettings(value) }
    }

    fun retryAllUpdateIssues() {
        if (state.value.offline) {
            mutable.update { it.copy(error = "Go online to retry failed updates") }
            return
        }
        clientState().updateIssues.forEach { issue ->
            retryUpdateIssue(issue.key)
        }
    }

    fun retryUpdateIssue(key: NovelKey) {
        requireVisible(key)
        synchronized(operationLock) {
            if (closing.get() || replacingLibrary || key in state.value.retryingIssues) return
            if (state.value.offline) {
                mutable.update { it.copy(error = "Go online to retry this update") }
                return
            }
            mutable.update { it.copy(retryingIssues = it.retryingIssues + key, error = null) }
            launchRefresh {
                try {
                    updater.refreshOne(key)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    mutable.update { it.copy(error = "Retry failed: ${failure.message ?: failure.javaClass.simpleName}") }
                } finally {
                    mutable.update { it.copy(retryingIssues = it.retryingIssues - key) }
                    if (!closing.get()) runCatching { publishUpdateResults(key) }
                }
            }
        }
    }

    /**
     * Fetches the first chapter list of [key], a novel the window shows with no chapters, such as one
     * another device added. By itself ([retry] false) it runs once a session per novel, so a source that
     * fails or lists nothing is not asked again and again; [retry] is the user asking. Offline, without
     * the source, or with one that has no chapter list, it only says so. One fetch at a time per novel,
     * on the refresh path a library update takes, with its retries and its guards.
     */
    fun listChapters(key: NovelKey, retry: Boolean = false) {
        requireVisible(key)
        synchronized(operationLock) {
            if (closing.get() || replacingLibrary) return
            val book = library.book(key)
            if (key.sourceId == ANDROID_LOCAL_SOURCE_ID || book?.chapters?.isNotEmpty() == true) {
                if (key in state.value.chapterListing) mutable.update { it.copy(chapterListing = it.chapterListing - key) }
                return
            }
            val current = state.value.chapterListing[key]
            if (current?.loading == true) return
            val source = extensionFor(key.sourceId)?.source
            val sourceName = current?.sourceName
                ?: library.syncedSourceName(key)
                ?: if (source == null) catalogSourceNames[key.sourceId] else null
            val wholeBook = source is EpubSource
            val supported = hasChapterList(source) || wholeBook
            // Every answer leaves an entry, so the window never waits on one that does not come. A whole
            // book is downloaded only when the user asks (Load chapters), never on opening, as on Android.
            val start = book != null && !state.value.offline && supported &&
                (if (wholeBook) retry else listAttempts.add(key) || retry)
            val listing = ChapterListing(
                loading = start && !wholeBook,
                error = current?.error.takeUnless { start },
                empty = current?.empty == true && !start,
                unsupported = source != null && !supported,
                sourceName = sourceName,
            )
            mutable.update { it.copy(chapterListing = it.chapterListing + (key to listing), error = if (start) null else it.error) }
            if (!start) return
            if (wholeBook) {
                enqueueEpub(key)
                return
            }
            launchRefresh {
                var outcome: RefreshOutcome? = null
                var error: String? = null
                try {
                    outcome = updater.refreshOne(key, onlyUnlisted = true)
                    if (outcome == RefreshOutcome.Failed) {
                        error = library.updateIssues().firstOrNull { it.key == key }?.message ?: "The source could not be read"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = describe(failure)
                } finally {
                    // The book first: a window that saw the fetch end before its chapters would ask again.
                    if (!closing.get()) runCatching { publishUpdateResults(key) }
                    val listed = runCatching { library.book(key)?.chapters?.isNotEmpty() == true }.getOrDefault(false)
                    // Only a source that answered lists nothing. Cancelled, skipped or without its source
                    // (removed while the fetch waited), the novel may be fetched by itself again.
                    val answered = (outcome as? RefreshOutcome.Updated)?.let { it.warning != ISSUE_SOURCE_MISSING } == true
                    if (!listed && error == null && !answered) listAttempts.remove(key)
                    mutable.update { st ->
                        st.copy(chapterListing = when {
                            listed -> st.chapterListing - key
                            // The library was replaced meanwhile: its entries are gone, and this one is too.
                            key !in st.chapterListing -> st.chapterListing
                            else -> st.chapterListing + (key to listing.copy(loading = false, error = error, empty = error == null && answered))
                        })
                    }
                }
            }
        }
    }

    fun dismissUpdateIssue(key: NovelKey) = background("Could not dismiss the issue") {
        requireVisible(key)
        library.clearUpdateIssue(key)
        publishUpdateResults(null)
    }

    fun clearUpdateIssues() = background("Could not clear issues") {
        if (state.value.hiddenShelvesUnlocked || library.hiddenCategoryIds().isEmpty()) library.clearUpdateIssues()
        else clientState().updateIssues.forEach { library.clearUpdateIssue(it.key) }
        publishUpdateResults(null)
    }

    fun removeUpdates(ids: List<Long>) = background("Could not remove updates") {
        library.deleteLibraryUpdates(clientState().updates.filter { it.id in ids }.map { it.id })
        publishUpdateResults(null)
    }

    fun clearUpdates() = background("Could not clear updates") {
        library.clearLibraryUpdates(keepHidden = !state.value.hiddenShelvesUnlocked)
        publishUpdateResults(null)
    }

    fun markUpdatesRead(ids: List<Long>, read: Boolean) {
        val chapters = clientState().updates.filter { it.id in ids }.map { it.key }
        val tap = library.markTap(chapters.map { it.novel })
        background("Could not update read state") {
            markChapters(chapters, read, tap = tap)
            publishUpdateResults(null)
        }
    }

    fun downloadUpdates(ids: List<Long>) = operate {
        val byNovel = clientState().updates.filter { it.id in ids }
            .groupBy({ it.key.novel }, { it.key.url })
        enqueueDownloads(byNovel)
    }

    fun readUpdate(id: Long) = navigateChapter { privateOpen ->
        val entry = clientState().updates.firstOrNull { it.id == id } ?: error("This update is no longer listed")
        val book = openedBook(entry.key.novel) ?: error("This novel is no longer available")
        val chapter = book.chapterNow(entry.key.url)?.takeIf { !it.locked }
            ?: error("This chapter is locked or unavailable")
        readChapter(book, chapter, View.UPDATES, privateOpen = privateOpen)
    }

    /** Writes an Android-compatible backup of the library and reading state to [path]. */
    fun answerPartial(confirmed: Boolean) {
        val path = pendingExport ?: return
        pendingExport = null
        mutable.update { it.copy(partialExport = false, partialOmissions = 0) }
        if (confirmed) createBackup(path, true)
    }

    fun acknowledgeOmissions() {
        val status = state.value.lastAutoBackup ?: return
        if (status.omissions == 0 || status.warned) return
        val seen = status.copy(warned = true)
        library.setLastAutoBackup(seen)
        mutable.update { it.copy(lastAutoBackup = seen) }
    }

    fun createBackup(path: Path, partial: Boolean = false) = operate {
        mutable.update { it.copy(reviewed = 0, backupNotice = "Writing ${path.fileName}…") }
        reportBackupFailure("Backup failed") {
            val count = backupLock.withLock {
                val snapshot = library.backupSnapshot()
                mutable.update { it.copy(manualBackupReview = snapshot.review) }
                if (snapshot.omissions > 0 && !partial) {
                    pendingExport = path
                    mutable.update { it.copy(partialExport = true, partialOmissions = snapshot.omissions, backupNotice = null) }
                    return@reportBackupFailure
                }
                writeLibraryBackup(path, snapshot)
            }
            mutable.update { it.copy(backupNotice = "$count to ${path.fileName}",
                backupMergeable = count.mergeable, backupImports = count.imports) }
        }
    }

    private data class BackupCounts(val mergeable: Int, val imports: Int) {
        override fun toString() = "Backed up ${plural(mergeable, "novel")}" +
            if (imports == 0) "" else " (${plural(imports, "imported book")} requires original files before restore)"
    }

    /** Writes an automatic backup and prunes older ones of its kind. */
    private fun writeOwnedBackup(path: Path, snapshot: LocalLibrary.BackupSnapshot): BackupCounts {
        // Owned before the file exists, so even an interrupted write is pruned later.
        val owned = library.ownedAutoBackups().plus(path.fileName.toString()).toList().takeLast(OWNED_AUTO_BACKUP_LIMIT).toSet()
        library.setOwnedAutoBackups(owned)
        val count = writeLibraryBackup(path, snapshot)
        val removed = autoBackupsToDelete(path.parent, owned, path)
            .filter { runCatching { Files.deleteIfExists(it) }.getOrDefault(false) }
            .mapTo(HashSet()) { it.fileName.toString() }
        if (removed.isNotEmpty()) library.setOwnedAutoBackups(owned - removed)
        return count
    }

    private fun writeLibraryBackup(path: Path, snapshot: LocalLibrary.BackupSnapshot): BackupCounts {
        require(path.toAbsolutePath().normalize() != library.upgradeRecovery.toAbsolutePath().normalize())
        writeBackup(path, snapshot.books, snapshot.categories, extensions?.repositoryViews().orEmpty(),
            System.getProperty("grimoire.version") ?: "dev", System.currentTimeMillis(), snapshot.readerSettings, snapshot.nuBookmarks,
            encodeAndroidNuLinks(snapshot.nuLinks) { extensionFor(it)?.packageName }, readPages = library::downloaded)
        val saved = snapshot.books.filter(SavedBook::hasBackupData)
        val imports = saved.count { it.key.sourceId == ANDROID_LOCAL_SOURCE_ID }
        return BackupCounts(saved.size - imports, imports)
    }

    /** Backs up into the chosen folder now, whether or not one is due. */
    fun backUpNow() {
        synchronized(operationLock) {
            if (closing.get() || state.value.autoBackupRunning) return
            updaterScope.launch { runAutoBackup() }
        }
    }

    /** Like [changeLibraryUpdateSettings]: applied at once, saved in order. */
    fun changeAutoBackupSettings(change: (AutoBackupSettings) -> AutoBackupSettings) {
        val value = synchronized(operationLock) {
            if (closing.get()) return
            val next = change(state.value.autoBackup).normalized()
            mutable.update { it.copy(autoBackup = next) }
            next
        }
        background("Could not save automatic backup settings") { library.setAutoBackupSettings(value) }
    }

    /** Checks once a minute while the app is open; a missed backup runs on the next launch. */
    private fun startAutoBackupScheduler() {
        updaterScope.launch {
            delay(LAUNCH_BACKUP_DELAY_MS)
            while (isActive) {
                val due = nextAutoBackupAt(state.value.autoBackup, state.value.lastAutoBackup)
                if (due != null && System.currentTimeMillis() >= due) runAutoBackup()
                delay(SCHEDULER_TICK_MS)
            }
        }
    }

    private suspend fun runAutoBackup() {
        // A manual backup or restore is running; the next tick tries again.
        synchronized(operationLock) {
            if (closing.get() || !backupLock.tryLock()) return
            mutable.update { it.copy(autoBackupRunning = true) }
        }
        try {
            val status = withContext(Dispatchers.IO) { writeAutoBackup(state.value.autoBackup) }
            if (!closing.get()) runCatching { library.setLastAutoBackup(status) }
            mutable.update { it.copy(lastAutoBackup = status, manualBackupReview = null) }
        } finally {
            // Together, as [backUpNow] sees them: a backup asked for as soon as this one shows as done finds the lock free.
            synchronized(operationLock) {
                backupLock.unlock()
                mutable.update { it.copy(autoBackupRunning = false) }
            }
        }
    }

    private fun writeAutoBackup(settings: AutoBackupSettings): AutoBackupStatus {
        val now = System.currentTimeMillis()
        return try {
            require(settings.folder.isNotBlank()) { "Choose a backup folder" }
            val folder = Paths.get(settings.folder)
            // A missing folder is usually an unplugged drive; never recreate it somewhere unexpected.
            check(Files.isDirectory(folder)) { "Backup folder not found: ${settings.folder}" }
            val snapshot = library.backupSnapshot()
            val books = snapshot.books
            if (snapshot.omissions > 0) {
                val name = autoBackupFileName().replace(".json.gz", ".incomplete.json.gz")
                val count = writeOwnedBackup(folder.resolve(name), snapshot)
                return AutoBackupStatus(now, true, count.toString(), name, omissions = snapshot.omissions,
                    review = snapshot.review, keptComplete = hasCompleteBackup(folder, library.ownedAutoBackups()))
            }
            // An empty backup would only push older, useful ones out of the rotation.
            if (books.none { it.favorite || it.readChapters.isNotEmpty() } && library.nuBookmarks().isEmpty()) {
                return AutoBackupStatus(now, true, "Nothing to back up yet", skipped = true, review = snapshot.review)
            }
            val name = autoBackupFileName()
            val path = folder.resolve(name)
            val count = writeOwnedBackup(path, snapshot)
            AutoBackupStatus(now, true, count.toString(), name, review = snapshot.review)
        } catch (failure: java.nio.file.AccessDeniedException) {
            AutoBackupStatus(now, false, "Grimoire can't write to ${settings.folder}")
        } catch (failure: Exception) {
            AutoBackupStatus(now, false, failure.message ?: failure.javaClass.simpleName)
        }
    }

    /** Parses a Desktop or Android backup and shows what will be restored for confirmation. */
    fun prepareRestore(path: Path) = operate {
        pendingRestore = null
        mutable.update { it.copy(reviewed = 0, backupPreview = null, backupNotice = "Reading ${path.fileName}…") }
        reportBackupFailure("Could not preview backup") {
            val contents = readBackup(path)
            val localKeys = library.allBooks().filter { it.key.sourceId == ANDROID_LOCAL_SOURCE_ID }.mapTo(HashSet()) { it.key }
            val skipped = contents.novels.count { it.key.sourceId == ANDROID_LOCAL_SOURCE_ID && it.key !in localKeys }
            pendingRestore = contents
            mutable.update { it.copy(backupNotice = null, backupPreview = BackupPreview(
                path.fileName.toString(),
                contents.novels.size - skipped,
                contents.categories.count { category -> category.isHidden },
                skipped,
                contents.readerPreferences.size,
            )) }
        }
    }

    fun prepareBookImport(path: Path) = operate {
        pendingBook = null
        mutable.update { it.copy(bookImportPreview = null) }
        // A successful preview can still be cancelled. Confirmation clears the mark in importLocalBook.
        var attempted: NovelKey? = null
        val imported = try {
            parseLocalBook(path, identified = { key ->
                requireVisible(key)
                attempted = key
            })
        } catch (failure: Exception) {
            // An identified import attempt counts even when the file fails to parse.
            attempted?.let(library::tapLocker)
            throw failure
        }
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, imported.novel.url)
        requireVisible(key)
        pendingBook = imported
        mutable.update { it.copy(bookImportPreview = BookImportPreview(
            imported.novel.title, imported.novel.author, imported.chapters.size,
            inLibrary = library.book(key)?.favorite == true)) }
    }

    fun cancelBookImport() = operate {
        pendingBook = null
        mutable.update { it.copy(bookImportPreview = null) }
    }

    fun confirmBookImport() = navigate {
        val imported = pendingBook ?: return@navigate
        requireVisible(NovelKey(ANDROID_LOCAL_SOURCE_ID, imported.novel.url))
        val book = library.importLocalBook(imported, System.currentTimeMillis())
        pendingBook = null
        publishView { it.leaveBook(View.BOOK).copy(
            library = library.saved(), book = book, bookOrigin = View.LIBRARY, bookImportPreview = null) }
    }

    fun exportEpub(path: Path) = operate {
        val book = state.value.book ?: error("Open a book first")
        requireVisible(book.key)
        mutable.update { it.copy(exportNotice = "Exporting book…") }
        try {
            val stored = library.book(book.key) ?: error("The book is no longer available")
            val written = writeEpub(path, stored, readPages = { url ->
                library.downloaded(ChapterKey(stored.key, url)) ?: error("A saved chapter changed during export")
            }, cachedImage = cachedImage)
            mutable.update { it.copy(exportNotice = "Exported ${plural(written, "chapter")} to ${path.fileName}") }
        } catch (failure: Exception) {
            mutable.update { it.copy(exportNotice = null) }
            throw failure
        }
    }

    fun cancelRestore() = operate {
        pendingRestore = null
        mutable.update { it.copy(backupPreview = null) }
    }

    /** Merges the previewed backup and schedules incomplete chapter lists for online refresh. */
    fun confirmRestore() = navigate {
        val contents = pendingRestore ?: return@navigate
        pendingRestore = null
        mutable.update { it.copy(backupPreview = null, backupNotice = "Restoring backup…") }
        reportBackupFailure("Restore failed") { backupLock.withLock { restoreLibraryBackup(contents) } }
    }

    fun restoreBackup(path: Path) = navigate {
        mutable.update { it.copy(reviewed = 0, backupNotice = "Reading ${path.fileName}…") }
        reportBackupFailure("Restore failed") { backupLock.withLock { restoreLibraryBackup(readBackup(path)) } }
    }

    /** A failure replaces the progress notice, so it never looks like work is still running. */
    private suspend fun reportBackupFailure(prefix: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            mutable.update { it.copy(backupNotice = "$prefix: cancelled") }
            throw cancelled
        } catch (failure: Exception) {
            mutable.update { it.copy(backupNotice = "$prefix: ${failure.message ?: failure.javaClass.simpleName}") }
            throw failure
        }
    }

    private suspend fun restoreLibraryBackup(contents: BackupContents) {
        val pending = synchronized(operationLock) {
            restoringReaderSettings = true
            settingsScope.coroutineContext.job.children.toList()
        }
        try {
            pending.joinAll()
            applyLibraryBackup(contents)
        } finally {
            synchronized(operationLock) { restoringReaderSettings = false }
        }
    }

    private fun applyLibraryBackup(contents: BackupContents) {
        if (state.value.libraryUpdate?.categoryId in library.hiddenCategoryIds()) cancelLibraryUpdate()
        mutable.update { it.copy(hiddenShelvesUnlocked = false) }
        interruptHiddenDownload()
        val restored = library.restoreBackup(contents, System.currentTimeMillis()) { extensionFor(it)?.source?.let { source -> source is EpubSource } }
        // A download of a book the restore folded into another spelling ([foldRespelledBooks]) starts again under the new key.
        downloadWorker.interruptWhere { library.book(it.key.novel) == null }
        downloadWorker.wake()
        novelUpdates.reload()
        val missingSources = restored.keys.map { it.sourceId }
            .filter { it != ANDROID_LOCAL_SOURCE_ID && extensionFor(it) == null }.toSet()
        synchronized(publishLock) {
            val categories = library.categories()
            val settings = library.readerSettings()
            val saved = library.saved()
            val updates = library.libraryUpdates()
            val issues = library.updateIssues()
            val history = library.openedHistory()
            publishView { it.leaveBook(View.SETTINGS).copy(
                categories = categories, readerSettings = settings, library = saved, updates = updates,
                updateIssues = issues, history = history, hiddenShelvesUnlocked = false,
            ) }
        }

        // Includes restored reading history outside the library.
        val hidden = library.hiddenBookKeys()
        val incomplete = library.allBooks().filter { it.chaptersIncomplete && it.key !in hidden }.mapTo(HashSet()) { it.key }
        val notes = buildList {
            add("Restored ${plural(restored.keys.size, "novel")} (${restored.added} new), ${plural(restored.marked, "read chapter")}")
            if (missingSources.isNotEmpty()) add("${plural(missingSources.size, "source")} not installed — install them in Extensions to read and update those novels")
            if (restored.localBooks > 0) add("${plural(restored.localBooks, "imported book")} skipped (book files are not in backups)")
            if (restored.keys.any { it in hidden }) add("Hidden books stay locked. Unlock hidden categories from Library")
            val repos = contents.repositories.map { it.indexUrl }.toSet() -
                extensions?.repositoryViews().orEmpty().map { it.indexUrl }.toSet()
            if (repos.isNotEmpty()) add("${plural(repos.size, "repository")} not added — review each repository before adding it: ${repos.map(io.grimoire.reading.sync.SyncRepoUrls::safeHostForLog).distinct().joinToString()}")
        }
        val fetching = updateBooks(incomplete)
        val lists = when {
            incomplete.isEmpty() -> null
            fetching -> "Fetching full chapter lists for ${plural(incomplete.size, "novel")}…"
            else -> "Go online and update the library to fetch full chapter lists"
        }
        mutable.update { it.copy(reviewed = restored.reviewed, backupNotice = (notes + listOfNotNull(lists)).joinToString(".\n") + ".") }
    }

    /** Short store writes that must not wait behind, or block, a running operation. */
    private fun background(failurePrefix: String, action: suspend () -> Unit) {
        synchronized(operationLock) {
            if (closing.get()) return
            settingsScope.launch {
                try { action() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    mutable.update { it.copy(error = "$failurePrefix: ${failure.message ?: failure.javaClass.simpleName}") }
                }
            }
        }
    }

    fun deleteDownloads(chapterUrls: List<String>) = operate {
        val book = state.value.book ?: error("Open a novel first")
        requireVisible(book.key)
        deleteSavedChapters(chapterUrls.distinct().map { ChapterKey(book.key, it) })
        downloadWorker.interruptWhere { it.key.novel == book.key && it.key.url in chapterUrls }
        mutable.update { it.copy(book = library.book(book.key) ?: it.book, library = library.saved()) }
        publishDownloadQueue()
    }

    /**
     * Written in the call itself, as [createCategory]: the client offers Undo as soon as it returns, so
     * neither may be dropped because something else runs. All of [keys] leave, or none.
     */
    fun removeFromLibrary(keys: Collection<NovelKey>) = changeMembership(keys) { selected ->
        selected.forEach(::requireVisible)
        library.removeFromLibrary(selected)
    }

    /** Undoes [removeFromLibrary]: the novels come back with the shelf, rating and settings they had. */
    fun restoreToLibrary(keys: Collection<NovelKey>) = changeMembership(keys) { selected ->
        // A pull page may have arrived while the selection waited for its categories.
        library.restoreToLibrary(selected) { selected.forEach(::requireVisible) }
    }

    private fun changeMembership(keys: Collection<NovelKey>, change: (Collection<NovelKey>) -> Unit) {
        check(!closing.get()) { "Grimoire is closing" }
        change(keys)
        synchronized(publishLock) {
            val open = state.value.book?.key?.takeIf { it in keys }?.let(library::book)
            val saved = library.saved()
            mutable.update { st -> st.copy(book = if (open != null && st.book?.key == open.key) open else st.book, library = saved, error = null) }
        }
    }

    /**
     * Publishes the stored categories, with any other [change] they come with. They are read and
     * published under one lock, so a slower call cannot put an older list over a newer one.
     */
    private fun publishCategories(change: (ReaderState) -> ReaderState = { it }) = synchronized(publishLock) {
        val categories = library.categories()
        mutable.update { change(it).copy(categories = categories) }
    }

    /**
     * Written in the call itself, not through [operate], which drops an action while another runs:
     * the client hears every refusal (an empty or taken name), and success means it is stored.
     */
    fun createCategory(name: String) {
        check(!closing.get()) { "Grimoire is closing" }
        library.createCategory(name)
        publishCategories()
    }

    /** Written in the call itself, as [createCategory]. */
    fun renameCategory(id: Long, name: String) {
        check(!closing.get()) { "Grimoire is closing" }
        check(clientState().categories.any { it.id == id }) { "Category not found" }
        library.renameCategory(id, name)
        publishCategories()
    }

    fun deleteCategory(id: Long) = operate {
        check(clientState().categories.any { it.id == id }) { "Category not found" }
        library.deleteCategory(id)
        if (id in state.value.libraryUpdateSettings.updateCategories) {
            changeLibraryUpdateSettings { it.copy(updateCategories = it.updateCategories - id) }
        }
        val activeBook = state.value.book?.let { library.book(it.key) }
        publishCategories { it.copy(library = library.saved(), book = activeBook ?: it.book) }
    }

    fun setCategoryHidden(id: Long, hidden: Boolean) = operate {
        check(clientState().categories.any { it.id == id }) { "Category not found" }
        check(hiddenLock.configured()) { "Set a hidden category PIN before hiding a category" }
        check(state.value.hiddenShelvesUnlocked) { "Unlock hidden categories with your PIN first" }
        library.setCategoryHidden(id, hidden)
        publishCategories()
    }

    fun setDefaultCategory(id: Long?) = operate {
        if (id != null) {
            val target = clientState().categories.firstOrNull { it.id == id }
                ?: error("Category not found")
            check(!target.isHidden) { "A hidden category cannot be the default category" }
        }
        library.setDefaultCategory(id)
        publishCategories()
    }

    fun reorderCategories(orderedIds: List<Long>) = operate {
        val visibleIds = clientState().categories.mapTo(HashSet()) { it.id }
        val safeIds = orderedIds.filter { it in visibleIds }
        library.reorderCategories(safeIds)
        publishCategories()
    }

    fun bulkSetBookCategory(keys: List<NovelKey>, categoryId: Long?) = operate {
        check(categoryId == null || clientState().categories.any { it.id == categoryId }) { "Category not found" }
        keys.forEach(::requireVisible)
        library.updateBooksCategory(keys, categoryId)
        val activeBook = state.value.book?.let { library.book(it.key) }
        mutable.update { it.copy(library = library.saved(), book = activeBook ?: it.book) }
    }

    /** Android's library "Mark as read/unread": every readable chapter of each novel. */
    fun bulkMarkBooksRead(keys: List<NovelKey>, read: Boolean) = markAction(keys.toList()) { tap ->
        keys.forEach(::requireVisible)
        val books = tap.books.values
        // Locked chapters cannot be read; unread still clears a read mark they carry.
        val asked = books.flatMap { book -> book.chapters.filter { !read || !it.locked }.map { ChapterKey(book.key, it.url) } }
        // Chapters already in the target state are left alone here.
        val already = books.associate { it.key to it.readChapters }
        markChapters(asked.filter { (it.url in already.getValue(it.novel)) != read }, read, asked = asked, tap = tap)
        val activeBook = state.value.book?.let { library.book(it.key) }
        mutable.update { it.copy(library = library.saved(), book = activeBook ?: it.book) }
    }

    /** Queues every unlocked chapter not yet saved, for each novel; imported books are skipped. */
    fun bulkDownloadBooks(keys: List<NovelKey>) = operate {
        keys.forEach(::requireVisible)
        // A book that is one file (from an EPUB source, or with its file kept) has no chapters to fetch one by one.
        val queued = keys.distinct().filter { key -> extensionFor(key.sourceId)?.source !is EpubSource && library.sourceOriginal(key) == null }
        enqueueDownloads(queued.associateWith { key -> library.book(key)?.chapters?.map { it.url }.orEmpty() })
    }

    fun setBookCategory(key: NovelKey, categoryId: Long?) {
        check(categoryId == null || clientState().categories.any { it.id == categoryId }) { "Category not found" }
        mutateBook(key) { it.copy(categoryId = categoryId) }
    }

    fun setBookRating(key: NovelKey, rating: Int?) = mutateBook(key) {
        it.copy(userRating = rating?.coerceIn(1, 10))
    }

    fun setBookChapterSort(key: NovelKey, sort: ChapterSort) = mutateBook(key) {
        it.copy(chapterSortOrder = sort)
    }

    fun setBookTextAlign(key: NovelKey, align: ReaderTextAlign) = mutateBook(key) {
        it.copy(readerTextAlign = align)
    }

    fun setBookOverrides(key: NovelKey, overrides: NovelOverrides) = mutateBook(key) {
        it.copy(overrides = overrides)
    }

    /**
     * Android's "cover from file": the image is read here and kept inline in the override. It runs inside
     * the RPC, so the reply means the cover is in state and a failure reaches the caller.
     */
    fun setCustomCoverFromFile(key: NovelKey, path: Path) {
        requireVisible(key)
        val cover = try {
            customCoverDataUrl(path)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("Could not use that image: ${failure.message}", failure)
        }
        mutateBook(key) { it.copy(overrides = it.overrides.copy(customCoverUrl = cover)) }
    }

    private fun mutateBook(key: NovelKey, transform: (SavedBook) -> SavedBook) {
        requireVisible(key)
        synchronized(operationLock) {
            if (closing.get()) return
            mutable.update { st ->
                st.copy(
                    book = if (st.book?.key == key) transform(st.book) else st.book,
                    library = st.library.map { if (it.key == key) transform(it) else it },
                    error = null,
                )
            }
            settingsScope.launch {
                try {
                    val saved = library.updateBookMetadata(key, transform)
                    mutable.update { st ->
                        st.copy(
                            book = if (st.book?.key == key && saved != null) saved else st.book,
                            library = library.saved(),
                        )
                    }
                } catch (failure: Exception) {
                    mutable.update { it.copy(error = "Could not update book: ${failure.message ?: failure.javaClass.simpleName}") }
                }
            }
        }
    }

    /** Also refresh the cached list on sign-out, even when another section is visible. */
    internal fun refreshHistory() {
        if (closing.get()) return
        val entries = library.openedHistory()
        mutable.update { it.copy(history = entries) }
    }

    fun removeHistory(id: Long) = changeHistory {
        val entry = clientState().history.firstOrNull { it.id == id } ?: error("History entry not found")
        // A remote row may cover an older local open of the same chapter; remove both so it does not reappear.
        val visible = library.visibleHistoryIds(listOf(entry))
        historyWrites.delete(visible)!!.await().getOrThrow()
    }

    fun clearHistory() = changeHistory {
        val visible = library.visibleHistoryIds(clientState().history)
        historyWrites.delete(visible)?.await()?.getOrThrow()
    }

    private fun changeHistory(change: suspend () -> Unit) = operate {
        if (state.value.view != View.HISTORY) return@operate
        try {
            change()
        } finally {
            refreshHistory()
        }
    }

    fun openSaved(book: SavedBook, origin: View = View.LIBRARY) {
        require(origin in setOf(View.LIBRARY, View.UPDATES, View.HISTORY, View.NOVEL_UPDATES)) { "Unsupported origin" }
        requireVisible(book.key)
        synchronized(operationLock) {
            if (!state.value.busy && !closing.get() && state.value.view != View.READER) {
                mutable.update { it.leaveBook(View.BOOK).copy(book = book, bookOrigin = origin) }
            }
        }
        navigate {
            syncedSourceNamesCache = library.syncedSourceNames()
            val stored = openedBook(book.key)
            publishView { it.leaveBook(View.BOOK).copy(book = stored, bookOrigin = origin) }
        }
    }

    fun openHistoryBook(entry: DesktopHistoryEntry) = navigate {
        require(state.value.view == View.HISTORY && entry in state.value.history) { "This history entry is no longer current" }
        val key = entry.chapter.key.novel
        requireVisible(key)
        val stored = openedBook(key) ?: error("This novel is no longer available")
        publishView { it.leaveBook(View.BOOK).copy(book = stored, bookOrigin = View.HISTORY) }
    }

    internal data class LockerTap(val privateOpen: Boolean, val generation: Long, val origin: View)

    internal fun lockerTap() = synchronized(operationLock) {
        LockerTap(!state.value.historyRecording, historyRecordingGeneration.get(), state.value.view)
    }

    /** The download was explicit. Opening it still belongs to the original tap and view. */
    internal fun openLockerBook(key: NovelKey, tap: LockerTap, valid: () -> Boolean) {
        fun current(): Boolean {
            val ui = state.value
            return ui.view == tap.origin && (ui.view == View.LIBRARY || ui.view == View.BOOK && ui.book?.key == key) &&
                tap.generation == historyRecordingGeneration.get() && valid()
        }
        if (!current()) return
        navigateChapter { privateOpen ->
            if (!current()) return@navigateChapter
            val book = openedBook(key) ?: return@navigateChapter
            val target = book.continueChapter()?.takeUnless { it.locked } ?: return@navigateChapter
            val origin = if (tap.origin == View.LIBRARY) View.LIBRARY else state.value.bookOrigin
            readChapter(book, target, origin, fromContinue = true, privateOpen = tap.privateOpen || privateOpen,
                stillValid = valid)
        }
    }

    fun resumeSaved(key: NovelKey) = navigateChapter { privateOpen ->
        requireVisible(key)
        val stored = openedBook(key) ?: error("Book not found in library")
        val target = stored.continueChapter()
        if (target != null && !target.locked) {
            readChapter(stored, target, View.LIBRARY, fromContinue = true, privateOpen = privateOpen)
        } else {
            publishView { it.leaveBook(View.BOOK).copy(book = stored, bookOrigin = View.LIBRARY) }
        }
    }

    fun favorite() = operate {
        val current = state.value.book ?: return@operate
        val book = setMembership(current.key, !current.favorite)
        mutable.update { it.copy(book = book, library = library.saved()) }
    }

    fun read(chapter: Chapter, fromContinue: Boolean = false) = navigateChapter { privateOpen ->
        val book = state.value.book ?: error("Open a novel first")
        require(!chapter.locked && book.chapters.any { it == chapter }) { "This chapter is locked or unavailable" }
        readChapter(book, chapter, state.value.bookOrigin, fromContinue = fromContinue, privateOpen = privateOpen)
    }

    fun readHistory(entry: DesktopHistoryEntry) = navigateChapter { privateOpen ->
        require(state.value.view == View.HISTORY && entry in state.value.history) { "This history entry is no longer current" }
        val key = entry.chapter.key
        val book = openedBook(key.novel) ?: error("This novel is no longer available")
        val chapter = book.chapterNow(key.url)?.takeIf { !it.locked }
            ?: error("This chapter is locked or unavailable")
        readChapter(book, chapter, View.HISTORY, privateOpen = privateOpen)
    }

    /** Dismisses any active cross-device reading offer and forgets the chapter's kept place. */
    fun dismissPlaceOffer() {
        val current = state.value
        val book = current.book ?: return
        val chapter = current.chapter ?: return
        if (current.view != View.READER || !current.historyRecording) return
        val key = ChapterKey(book.key, chapter.url)
        val offer = current.placeOffer
        if (offer is PlaceOfferView.OtherChapter) activeContinued?.chosen()
        if (offer is PlaceOfferView.Finished && finishedOfferResume?.first == key) finishedOfferResume = null
        mutable.update { it.copy(placeOffer = null) }
        background("Could not dismiss offer") { library.dismissKeptPlace(key) }
    }

    /** Acts on the active cross-device offer: jumps to the further place, opens the next chapter, or opens the other chapter. */
    fun acceptPlaceOffer() {
        val current = state.value
        val book = current.book ?: return
        val chapter = current.chapter ?: return
        val offer = current.placeOffer ?: return
        if (current.view != View.READER) return
        val key = ChapterKey(book.key, chapter.url)
        when (offer) {
            is PlaceOfferView.Opened -> dismissPlaceOffer()
            is PlaceOfferView.Further -> {
                val pages = current.pages
                val places = TextPlaces.of(pages)
                val targetTop = places.topFor(offer.fraction) ?: TopOfPage.Start
                val targetOrdinal = when (targetTop) {
                    is TopOfPage.Text -> targetTop.ordinal
                    is TopOfPage.Image -> targetTop.ordinal
                    TopOfPage.End -> (pages.size - 1).coerceAtLeast(0)
                    TopOfPage.Start -> 0
                }
                val recording = current.historyRecording
                val projection = current.projection
                val checkpoint = current.checkpointLoad
                val androidIndex = pages.androidItemIndex(targetOrdinal)
                val portable = PortableChapterProgress(offer.fraction, androidIndex, 0, privatePlace = !recording)
                synchronized(operationLock) {
                    readerHasMoved = true
                    if (checkpoint != null && checkpoints.canObserve(checkpoint)) {
                        checkpoints.userPosition(checkpoint)
                        if (checkpoints.canRecordPosition(checkpoint)) {
                            library.position(key, targetOrdinal, 0, checkpoint, portable, recording, forceSync = true)
                            checkpoints.capture(checkpoint, targetOrdinal)
                        }
                    }
                    mutable.update { st ->
                        st.copy(
                            placeOffer = null,
                            restoreTarget = RestoreTarget(targetTop, offer.fraction, restoreSeq.incrementAndGet()),
                            observedAnchor = projection?.capture(targetOrdinal) ?: st.observedAnchor,
                            seenAt = checkpoint?.let { SeenPlace(it, targetOrdinal, 0, targetTop) } ?: st.seenAt,
                        )
                    }
                }
                background("Could not save reading position") {
                    library.dismissKeptPlace(key)
                    library.flush()
                }
            }
            is PlaceOfferView.Finished -> {
                val preservedResume = finishedOfferResume?.takeIf { it.first == key }?.second
                finishedOfferResume = null
                val previous = current.checkpointLoad
                mutable.update { it.copy(placeOffer = null) }
                navigate {
                    library.dismissKeptPlace(key)
                    val refreshed = library.book(book.key) ?: book
                    val resumeUrl = finishedElsewhereResumeUrl(refreshed, chapter, preservedResume)
                    val target = refreshed.afterFinishedElsewhere(chapter.url, resumeUrl)
                    if (target != null) {
                        readChapter(refreshed, target.chapter, current.bookOrigin)
                    } else {
                        // Nothing to open (e.g. remaining chapters became locked/unlisted): restore the
                        // open chapter's checkpoint so position tracking stays active.
                        resumeClaimedReader(previous)
                    }
                }
            }
            is PlaceOfferView.OtherChapter -> {
                val target = book.chapters.firstOrNull { it.url == offer.chapterUrl && !it.locked } ?: return dismissPlaceOffer()
                activeContinued?.leftForOther()
                mutable.update { it.copy(placeOffer = null) }
                navigate {
                    val refreshed = library.book(book.key) ?: book
                    readChapter(refreshed, target, current.bookOrigin)
                }
            }
        }
    }

    /** Capture privacy before navigation suspends to flush the outgoing chapter. */
    private fun navigateChapter(action: suspend (Boolean) -> Unit) {
        val privateOpen = !state.value.historyRecording
        navigate { action(privateOpen || !state.value.historyRecording) }
    }

    /** Opens [chapter]. [finished] is the chapter that going on to this one completes, once this one has loaded. */
    private suspend fun readChapter(
        book: SavedBook,
        chapter: Chapter,
        origin: View,
        finished: ChapterKey? = null,
        fromContinue: Boolean = false,
        privateOpen: Boolean = false,
        stillValid: () -> Boolean = { true },
    ) {
        requireVisible(book.key)
        require(chapter.url !in book.restricted && library.book(book.key)?.offers(chapter) == true) { "Chapter unavailable" }
        val key = ChapterKey(book.key, chapter.url)
        // The open chapter stays open when it is already known that this one cannot load.
        if (state.value.view == View.READER && library.readSavedContent(key) == null) {
            val access = pageAccess(book, chapter)
            if (access is ChapterPageAccess.Unavailable) error(unavailableMessage(book, access.reason))
        }
        val privateAtStart = privateOpen || !state.value.historyRecording
        val generation = historyRecordingGeneration.get()
        val chosenAt = clock()
        val beforeBook = library.book(book.key) ?: book
        val beforeRead = chapter.url in beforeBook.readChapters
        val beforeRawPlace = beforeBook.portableProgress[chapter.url]?.fraction
        val beforePlace = beforeRawPlace?.let { effectivePlace(beforeRead, it) }
        // The account's place before the fetch. One that the fetch brings is newer, whatever the clocks say.
        val placeBefore = if (privateAtStart) null else syncHook.accountPlace(book.key)
        val wait = if (privateAtStart) 0L else PlaceRule.openWait(syncHook.canFetch, syncHook.sinceFetch)
        val fetchStartedNanos = System.nanoTime()
        val fetchJob = if (wait > 0L) scope.launch { runCatching { syncHook.latest() } } else null
        // Retire the old view before storage/source suspension can admit stale callbacks.
        publishView { it.leaveBook(View.BOOK).copy(book = book, bookOrigin = origin) }
        readerHasMoved = false
        val loadedChapter = try {
            (if (privateAtStart) privateLoader else chapterLoader).load(key) { pageAccess(book, chapter) }.also { loaded ->
                check(hasReadableContent(loaded.pages)) { "The chapter has no readable content" }
            }
        } catch (failure: ChapterLoadException) {
            fetchJob?.cancel()
            error(unavailableMessage(book, failure.reason))
        } catch (failure: Throwable) {
            fetchJob?.cancel()
            throw failure
        }
        if (fetchJob != null) {
            val remaining = wait - (System.nanoTime() - fetchStartedNanos) / 1_000_000L
            if (remaining > 0L) withTimeoutOrNull(remaining) { fetchJob.join() }
        }
        if (!stillValid()) { fetchJob?.cancel(); return }
        val incognitoAtOpen = privateAtStart || !state.value.historyRecording || generation != historyRecordingGeneration.get()
        placeAtOpen = key to placeBefore
        val fetchSettled = fetchJob == null || !fetchJob.isActive
        val afterBook = library.book(book.key) ?: beforeBook
        val now = clock()
        val asked = fetchJob != null && fetchSettled
        val finishedMeanwhile = asked && !incognitoAtOpen && (chapter.url in afterBook.readChapters) && !beforeRead
        val afterRead = chapter.url in afterBook.readChapters
        val afterPlace = afterBook.portableProgress[chapter.url]?.fraction?.let { effectivePlace(afterRead, it) }
        val remoteJump = if (asked && !incognitoAtOpen) {
            PlaceRule.opensAt(beforePlace, afterPlace, hasMoved = false, finishedMeanwhile = finishedMeanwhile)
        } else null
        val otherChapter = if (fromContinue && asked && !incognitoAtOpen) {
            findOtherChapterOffer(afterBook, chapter, placeBefore)
        } else null
        if (finishedMeanwhile) {
            library.putKeptPlace(key, PlaceOffer.Finished(now))
        }
        val kept = if (incognitoAtOpen) null else library.keptPlace(key)
        val finishedResumeUrl = if (!incognitoAtOpen && (finishedMeanwhile || kept is PlaceOffer.Finished)) {
            finishedElsewhereResumeUrl(afterBook, chapter)
        } else null
        val initialOffer = when {
            incognitoAtOpen -> null
            finishedMeanwhile -> finishedElsewhereOffer(afterBook, chapter, finishedResumeUrl)
            remoteJump != null -> PlaceOfferView.Opened
            else -> resolvePlaceOffer(afterBook, chapter, kept, otherChapter, now, finishedResumeUrl)
        }
        val deferRecord = fromContinue && (!fetchSettled || otherChapter != null)
        val recordResumeNow = !deferRecord && !incognitoAtOpen
        // Wire ContinuedOpening before publishChapter exposes View.READER so an immediate scroll or
        // read-aloud utterance cannot race ahead of activeContinued; clear it if publishing fails.
        val continued = if (deferRecord) {
            ContinuedOpening(incognito = { incognitoAtOpen || !state.value.historyRecording }) { privateOpen ->
                if (!privateOpen) {
                    historyWrites.open(incognito = false, openedAtMillis = chosenAt) {
                        DesktopOpenedChapter(key, book.novel.title, chapter.name, knownRead = beforeRead)
                    }?.let { lastHistoryOpen = it }
                    background("Could not update resume chapter") { library.selectResumeChapter(key) }
                }
            }.also { activeContinued = it }
        } else null
        val resetUnreadBeforeFetch = !beforeRead && beforeRawPlace != null && beforeRawPlace.isFinite() && beforeRawPlace >= 1.0
        val checkpoint = try {
            publishChapter(
                book = afterBook,
                chapter = chapter,
                loaded = loadedChapter,
                finished = finished,
                recordResumeNow = recordResumeNow,
                privateOpen = incognitoAtOpen,
                forcedPlace = if (finishedMeanwhile) (beforePlace ?: 0.0) else remoteJump,
                initialOffer = initialOffer,
                resetToStart = finishedMeanwhile && resetUnreadBeforeFetch,
            )
        } catch (failure: Throwable) {
            if (continued != null && activeContinued === continued) activeContinued = null
            fetchJob?.cancel()
            throw failure
        }
        // Only record opened history and Continue once the chapter's text or image is loaded and shown.
        if (continued != null) {
            if (fetchSettled) {
                continued.looked(otherChapter != null)
            }
        } else {
            historyWrites.open(incognito = incognitoAtOpen || !state.value.historyRecording, openedAtMillis = chosenAt) {
                DesktopOpenedChapter(key, book.novel.title, chapter.name, knownRead = beforeRead)
            }?.also { lastHistoryOpen = it }?.await()
        }
        if (fetchJob != null && !fetchSettled) {
            openFetchJob = scope.launch {
                fetchJob.join()
                onLateOpenFetch(checkpoint, key, beforeRead, beforePlace, placeBefore, fromContinue, incognitoAtOpen)
            }
        }
    }

    /**
     * Another device's place in another chapter, when the fetch brought it: its record is not the one the account had
     * before ([placeBefore]). By the record and not by its time, so that one stamped earlier than an opening here
     * is offered too, and Continue cannot overwrite it.
     */
    private suspend fun findOtherChapterOffer(book: SavedBook, chapter: Chapter, placeBefore: String?): PlaceOfferView.OtherChapter? {
        val other = syncHook.openedElsewhere(book.key) ?: return null
        val otherUrl = other.chapterUrl
        if (otherUrl == chapter.url || other.stamp == placeBefore) return null
        val target = book.chapters.firstOrNull { it.url == otherUrl && !it.locked } ?: return null
        return PlaceOfferView.OtherChapter(target.url, target.name)
    }

    private suspend fun onLateOpenFetch(
        checkpoint: ReaderCheckpointLoad,
        key: ChapterKey,
        beforeRead: Boolean,
        beforePlace: Double?,
        placeBefore: String?,
        fromContinue: Boolean,
        incognitoAtOpen: Boolean,
    ) {
        if (closing.get() || incognitoAtOpen || !state.value.historyRecording) return
        val current = state.value
        if (current.view != View.READER || current.checkpointLoad !== checkpoint) return
        val afterBook = library.book(key.novel) ?: return
        val chapter = current.chapter?.takeIf { it.url == key.url } ?: return
        val now = clock()
        // While open on screen, the local reader may have marked this chapter read before the fetch settled.
        // Only a remote finish written by sync while the chapter was open populates PlaceOffer.Finished in kept_places.
        val kept = library.keptPlace(key)
        val finishedElsewhere = kept is PlaceOffer.Finished && !beforeRead
        val afterRead = chapter.url in afterBook.readChapters
        val afterPlace = afterBook.portableProgress[chapter.url]?.fraction?.let { effectivePlace(afterRead, it) }
        val otherChapter = if (fromContinue) findOtherChapterOffer(afterBook, chapter, placeBefore) else null
        activeContinued?.looked(otherChapter != null)
        val preservedResume = finishedOfferResume?.takeIf { it.first == key }?.second
        val finishedResumeUrl = if (finishedElsewhere || kept is PlaceOffer.Finished) {
            finishedElsewhereResumeUrl(afterBook, chapter, preservedResume)
        } else null
        if (finishedElsewhere) {
            val offer = finishedElsewhereOffer(afterBook, chapter, finishedResumeUrl)
            synchronized(operationLock) {
                if (state.value.checkpointLoad !== checkpoint) return
                mutable.update { st ->
                    st.copy(
                        book = afterBook,
                        placeOffer = offer,
                    )
                }
            }
            return
        }
        val moved = readerHasMoved
        val jump = PlaceRule.opensAt(beforePlace, afterPlace, hasMoved = moved, finishedMeanwhile = false)
        synchronized(operationLock) {
            val st = state.value
            if (st.checkpointLoad !== checkpoint) return
            if (jump != null && !readerHasMoved) {
                val top = TextPlaces.of(st.pages).topFor(jump) ?: TopOfPage.Start
                mutable.update { cur ->
                    cur.copy(
                        book = afterBook,
                        restoreTarget = RestoreTarget(top, jump, restoreSeq.incrementAndGet()),
                        placeOffer = otherChapter ?: PlaceOfferView.Opened,
                    )
                }
            } else {
                val nextOffer = resolvePlaceOffer(afterBook, chapter, kept, otherChapter ?: st.placeOffer, now, finishedResumeUrl)
                mutable.update { cur -> cur.copy(book = afterBook, placeOffer = nextOffer) }
            }
        }
    }

    /**
     * Resolves the resume URL used by both the [PlaceOfferView.Finished] label and accept action:
     * prefers another device's place that came since the chapter was opened (a record other than the account's
     * place then, whatever the clocks say), else the book's resume when it is not the open chapter, else the
     * pre-open resume captured before opening overwrote `resumeChapterUrl`.
     */
    private suspend fun finishedElsewhereResumeUrl(
        book: SavedBook,
        chapter: Chapter,
        preOpenResumeUrl: String? = null,
    ): String? {
        val opened = placeAtOpen?.takeIf { it.first == ChapterKey(book.key, chapter.url) }
        val localAt = book.resumeOpenedAt ?: book.lastReadAt
        val remote = syncHook.openedElsewhere(book.key)
            ?.takeIf { it.chapterUrl != chapter.url && if (opened != null) it.stamp != opened.second else it.openedAt >= localAt }
            ?.chapterUrl
        if (remote != null) return remote
        if (book.resumeChapterUrl != null && book.resumeChapterUrl != chapter.url) return book.resumeChapterUrl
        return preOpenResumeUrl?.takeIf { it != chapter.url }
    }

    private fun finishedElsewhereOffer(
        book: SavedBook,
        chapter: Chapter,
        resolvedResumeUrl: String? = null,
    ): PlaceOfferView.Finished {
        val key = ChapterKey(book.key, chapter.url)
        val resumeUrl = resolvedResumeUrl
            ?: book.resumeChapterUrl?.takeIf { it != chapter.url }
            ?: finishedOfferResume?.takeIf { it.first == key }?.second
        finishedOfferResume = resumeUrl?.let { key to it }
        val target = book.afterFinishedElsewhere(chapter.url, resumeUrl)
        return PlaceOfferView.Finished(
            hasNext = target != null,
            isImmediateNext = target?.isImmediateNext == true,
        )
    }

    private fun resolvePlaceOffer(
        book: SavedBook,
        chapter: Chapter,
        kept: PlaceOffer?,
        currentOffer: PlaceOfferView?,
        now: Long,
        finishedResumeUrl: String? = null,
    ): PlaceOfferView? {
        val read = chapter.url in book.readChapters
        val currentPlace = book.portableProgress[chapter.url]?.fraction?.let { effectivePlace(read, it) }
        val standing = PlaceRule.moved(kept, currentPlace, read, now)
        return when {
            standing is PlaceOffer.Finished -> finishedElsewhereOffer(book, chapter, finishedResumeUrl)
            standing is PlaceOffer.Further -> PlaceOfferView.Further(standing.fraction, shownPercent(read = false, standing.fraction))
            currentOffer is PlaceOfferView.OtherChapter && currentOffer.chapterUrl != chapter.url -> currentOffer
            currentOffer is PlaceOfferView.Opened -> currentOffer
            else -> null
        }
    }

    private fun computeRestoreTarget(
        book: SavedBook?,
        chapter: Chapter,
        pages: List<NovelPage>,
        checkpoint: ReaderCheckpointLoad,
        forcedPlace: Double?,
        resetToStart: Boolean = false,
    ): RestoreTarget {
        val places = TextPlaces.of(pages)
        val seq = restoreSeq.incrementAndGet()
        if (forcedPlace != null && !startsOver(forcedPlace)) {
            val top = places.topFor(forcedPlace) ?: TopOfPage.Start
            return RestoreTarget(top, forcedPlace.coerceIn(0.0, 1.0), seq)
        }
        val read = book != null && chapter.url in book.readChapters
        val portable = book?.portableProgress?.get(chapter.url)
        val rawStoredPlace = portable?.fraction
        // A backup can supply just the Android paragraph. Zero is no estimate of its text position.
        val anchorOnly = rawStoredPlace == 0.0 && portable.index != null
        val effectiveStored = rawStoredPlace?.takeUnless { anchorOnly }?.let { effectivePlace(read, it) }
        val hasPartialStoredPlace = rawStoredPlace != null && rawStoredPlace.isFinite() && rawStoredPlace > 0.0 && rawStoredPlace < 1.0
        val vp = checkpoint.restore.viewport
        if (resetToStart ||
            (rawStoredPlace != null && startsOver(rawStoredPlace)) ||
            (!hasPartialStoredPlace && vp.end)
        ) {
            return RestoreTarget(TopOfPage.Start, 0.0, seq)
        }
        // Ignore a stale `end` checkpoint when an unread chapter now has partial progress (e.g. marked unread
        // and read to 42% on another device): fall through to restore the synced partial place instead.
        if ((checkpoint.restore.logical is AnchorResolution.Exact || anchorOnly) && !vp.end) {
            val fromPlace = effectiveStored?.let { places.topFor(it) }
            val top = when {
                fromPlace is TopOfPage.Text && fromPlace.ordinal == vp.index -> fromPlace
                fromPlace is TopOfPage.Image && fromPlace.ordinal == vp.index -> fromPlace
                fromPlace is TopOfPage.End && vp.end -> TopOfPage.End
                fromPlace is TopOfPage.Start && vp.index == 0 -> TopOfPage.Start
                vp.end -> TopOfPage.End
                vp.index <= 0 -> TopOfPage.Start
                vp.index in pages.indices && pages[vp.index].content is PageContent.Image -> TopOfPage.Image(vp.index, 0.0)
                vp.index in pages.indices -> TopOfPage.Text(vp.index, 0)
                else -> TopOfPage.Start
            }
            return RestoreTarget(top, effectiveStored ?: places.placeAt(top), seq)
        }
        if (effectiveStored != null) {
            val top = places.topFor(effectiveStored) ?: TopOfPage.Start
            return RestoreTarget(top, effectiveStored.coerceIn(0.0, 1.0), seq)
        }
        val top = if (vp.end) TopOfPage.End else TopOfPage.Start
        return RestoreTarget(top, if (vp.end) 1.0 else 0.0, seq)
    }

    /** How [chapter] can be fetched now, when it is not saved. */
    private fun pageAccess(book: SavedBook, chapter: Chapter): ChapterPageAccess {
        if (state.value.offline) return ChapterPageAccess.Unavailable(ChapterLoadFailure.OFFLINE)
        val loaded = extensionFor(book.key.sourceId)
            ?: return ChapterPageAccess.Unavailable(ChapterLoadFailure.SOURCE_UNAVAILABLE)
        val source = loaded.source as? PageListSource
            ?: return ChapterPageAccess.Unavailable(ChapterLoadFailure.PAGES_UNSUPPORTED)
        return ChapterPageAccess.Available { source.getPageList(chapter) }
    }

    private fun unavailableMessage(book: SavedBook, reason: ChapterLoadFailure): String {
        val wholeBook = extensionFor(book.key.sourceId)?.source is EpubSource
        return when (reason) {
            ChapterLoadFailure.OFFLINE ->
                if (wholeBook) "Go online and refresh this book to download it again"
                else "Download this chapter before reading offline"
            ChapterLoadFailure.SOURCE_UNAVAILABLE -> "Install this novel's extension to read chapters that have not been downloaded"
            ChapterLoadFailure.PAGES_UNSUPPORTED ->
                if (wholeBook) "Refresh this book to download it again from its source"
                else "This source cannot provide chapter pages"
        }
    }

    private suspend fun publishChapter(
        book: SavedBook,
        chapter: Chapter,
        loaded: io.grimoire.reading.LoadedChapter,
        finished: ChapterKey? = null,
        recordResumeNow: Boolean = true,
        privateOpen: Boolean = !state.value.historyRecording,
        forcedPlace: Double? = null,
        initialOffer: PlaceOfferView? = null,
        resetToStart: Boolean = false,
    ): ReaderCheckpointLoad {
        val key = ChapterKey(book.key, chapter.url)
        require(library.book(book.key)?.offers(chapter) == true)
        val pages = loaded.pages
        check(hasReadableContent(pages)) { "The chapter has no readable content" }
        val projection = ReadingProjection.create(key, pages, pages.mapIndexed { ordinal, page -> ProjectedPage(ordinal, page) })
        val legacyBook = library.book(book.key)
        val rawStoredPlace = legacyBook?.portableProgress?.get(chapter.url)?.fraction
        val hasPartialStoredPlace = rawStoredPlace != null && rawStoredPlace.isFinite() && rawStoredPlace > 0.0 && rawStoredPlace < 1.0
        val resetUnreadFinished = resetToStart || (rawStoredPlace != null && startsOver(rawStoredPlace))
        val legacy = if (resetUnreadFinished) null else legacyBook?.resumeViewport(chapter.url, pages)
        val observation = loaded.storageObservation.takeUnless { privateOpen || !state.value.historyRecording }
        val checkpoint = checkpoints.open(projection, observation, legacy)
        val effectiveResetToStart = resetUnreadFinished || (!hasPartialStoredPlace && checkpoint.restore.viewport.end)
        val restoreTarget = computeRestoreTarget(legacyBook, chapter, pages, checkpoint, forcedPlace, resetToStart = effectiveResetToStart)
        val restoredFromSyncedFraction = effectiveResetToStart || forcedPlace != null || (checkpoint.restore.logical == null &&
            legacyBook?.position?.takeIf { it.chapterUrl == chapter.url && !it.portableFallback } == null &&
            legacyBook?.portableProgress?.get(chapter.url)?.let { it.index == null } == true)
        val notice = if (effectiveResetToStart) null else checkpoint.restore.notice?.takeUnless { restoredFromSyncedFraction && it == CheckpointNotice.LEGACY }?.message
        if (finished != null && !privateOpen && state.value.historyRecording) {
            val input = ReadingCompletionInput.Next(
                key = finished,
                loadedChapter = finished,
                hasSuccessor = true,
                atMillis = clock(),
            )
            val previous = privatePage?.takeIf { it.key == finished }
            if (previous == null) {
                readingStates.prepareExplicit(input)?.let { readingStates.submit(it) }
                library.finishChapter(finished, recording = true)
            } else synchronized(library) {
                val binding = bindPublicPage(previous)
                if (binding != null && library.completeIfCurrent(input, binding)) library.finishChapter(finished, recording = true)
            }
        }
        privatePage = if (privateOpen || !state.value.historyRecording) PrivatePage(checkpoint, key, loaded.storageObservation) else null
        awaitingPublicMovement = privateOpen || !state.value.historyRecording
        val stored = if (recordResumeNow && !awaitingPublicMovement) library.selectResumeChapter(key) else (library.book(book.key) ?: book)
        publishView { it.copy(view = View.READER, chapterSession = java.util.UUID.randomUUID().toString(), book = stored, chapter = chapter, pages = projection.originalPages,
            projection = projection, observedAnchor = null, storageObservation = observation,
            checkpointLoad = checkpoint, restoreTarget = restoreTarget, placeOffer = initialOffer, positionNotice = notice) }
        return checkpoint
    }

    fun download() = operate {
        val current = state.value
        val book = current.book ?: return@operate
        val chapter = current.chapter ?: return@operate
        requireVisible(book.key)
        enqueueDownloads(mapOf(book.key to listOf(chapter.url)), addToLibrary = true)
    }

    fun offline(value: Boolean) {
        synchronized(operationLock) {
            if (state.value.busy || closing.get()) return
            if (value) globalSearchJob?.cancel()
            networkEnabled.set(!value)
            mutable.update { it.copy(offline = value, error = null,
                globalSearch = if (value) it.globalSearch.interrupted() else it.globalSearch) }
            if (value) downloadWorker.interrupt()
            downloadWorker.wake()
        }
    }

    private suspend fun setMembership(key: NovelKey, inLibrary: Boolean): SavedBook {
        requireVisible(key)
        val entry = membership.setMembership(key, inLibrary) ?: error("Novel is no longer stored")
        return library.book(entry.key) ?: error("Novel is no longer stored")
    }

    /** Every state change passes here, so that none can replace a listing without retiring its commands. */
    private inline fun MutableStateFlow<ReaderState>.update(change: (ReaderState) -> ReaderState) {
        while (true) {
            val prior = value
            if (compareAndSet(prior, change(prior).revisedFrom(prior))) return
        }
    }

    private fun publishView(change: (ReaderState) -> ReaderState) = synchronized(operationLock) {
        mutable.update(change)
    }

    fun position(
        key: ChapterKey,
        paragraph: Int,
        offset: Int,
        observed: ReadingProjection,
        userInitiated: Boolean = true,
        progress: Double? = null,
        recording: Boolean = true,
        top: TopOfPage? = null,
        final: Boolean = false,
    ) {
        synchronized(operationLock) {
            if (closing.get() || offset < 0) return
            val current = state.value
            val book = current.book ?: return
            val chapter = current.chapter ?: return
            if (current.view != View.READER || current.projection !== observed ||
                key != ChapterKey(book.key, chapter.url) || paragraph !in 0 until observed.itemCount) return
            val checkpoint = current.checkpointLoad ?: return
            if (!recording || !checkpoints.canObserve(checkpoint)) return
            if (!current.historyRecording) {
                // Incognito writes nothing, but page recovery still needs where the reader is in memory.
                mutable.update { it.copy(seenAt = SeenPlace(checkpoint, paragraph, offset, top)) }
                return
            }
            val page = privatePage?.takeIf { it.load === checkpoint }
            if (awaitingPublicMovement && !userInitiated) return
            val binding = if (page != null) bindPublicPage(page) ?: return else null
            if (userInitiated) {
                awaitingPublicMovement = false
                readerHasMoved = true
                activeContinued?.moved()
                checkpoints.userPosition(checkpoint)
            } else if (top == TopOfPage.End) {
                activeContinued?.readWhole()
            }
            if (!checkpoints.canRecordPosition(checkpoint)) return
            val computedPlace = top?.let { TextPlaces.of(observed.originalPages).placeAt(it) } ?: progress
            // If markCurrentChapterRead just committed read=true to SQLite ahead of state.book catching up,
            // check the store before clamping an end-of-chapter position down to UNFINISHED_END (0.9999).
            val chapterRead = chapter.url in book.readChapters || (
                computedPlace != null && computedPlace.isFinite() && computedPlace >= 1.0 &&
                    chapter.url in (library.book(book.key)?.readChapters ?: emptySet())
                )
            val normalizedPlace = normalizeProgressFraction(computedPlace?.let { storedPlace(chapterRead, it) })
            val portable = normalizedPlace?.let {
                val androidIndex = observed.originalPages.androidItemIndex(paragraph)
                PortableChapterProgress(it, androidIndex, 0)
            }
            library.position(key, paragraph, offset, checkpoint, portable, recording = true, forceSync = final,
                resumeAfterPrivate = current.storageObservation == null, observation = binding)
            val captured = checkpoints.capture(checkpoint, paragraph)
            val nextOffer = updateOfferAfterMove(current.placeOffer, normalizedPlace, chapterRead, userInitiated, recording = true)
            mutable.update { it.copy(observedAnchor = observed.capture(paragraph), seenAt = SeenPlace(checkpoint, paragraph, offset, top),
                placeOffer = nextOffer, positionNotice = if (captured != null) null else it.positionNotice) }
        }
    }

    private fun updateOfferAfterMove(
        current: PlaceOfferView?,
        place: Double?,
        read: Boolean,
        userInitiated: Boolean,
        recording: Boolean,
    ): PlaceOfferView? {
        if (current == null) return null
        if (userInitiated && current is PlaceOfferView.Opened) return null
        if (userInitiated && current is PlaceOfferView.OtherChapter) return null
        if (!recording || place == null) return current
        val now = clock()
        return when (current) {
            is PlaceOfferView.Further -> if (PlaceRule.moved(PlaceOffer.Further(current.fraction, now), place, read, now) != null) current else null
            is PlaceOfferView.Finished -> if (PlaceRule.moved(PlaceOffer.Finished(now), place, read, now) != null) current else null
            else -> current
        }
    }

    /** The page is about to load again, after its process ended: it opens the chapter where the reader was. */
    fun pageLost() = synchronized(operationLock) { mutable.update { it.copy(reopenedAt = it.seenAt) } }

    suspend fun flushPosition() {
        val prefix = "Could not save reading position:"
        try {
            withContext(Dispatchers.IO) { flushStoredPositions() }
            mutable.update { if (it.error?.startsWith(prefix) == true) it.copy(error = null) else it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutable.update { it.copy(error = "$prefix ${failure.message ?: failure.javaClass.simpleName}") }
        }
    }

    suspend fun close() = closeWrites.withLock {
        synchronized(operationLock) { closing.set(true); checkpoints.retire() }
        stopMigration()
        novelUpdates.closeAndJoin()
        validationScope.coroutineContext.job.children.forEach { it.cancel() }
        val stoppingDownloads = downloadWorker.stop()
        // Extension network calls may not be cancellable; never let one hold up shutdown for long.
        updaterScope.coroutineContext.job.children.forEach { it.cancel() }
        withTimeoutOrNull(UPDATER_SHUTDOWN_MS) { updaterScope.coroutineContext.job.children.toList().joinAll() }
        var heldBackup = false
        try {
            withTimeoutOrNull(UPDATER_SHUTDOWN_MS) { stoppingDownloads?.join() }
            // Let the claimed operation finish, then save before cancelling the usable scope.
            scope.coroutineContext.job.children.toList().joinAll()
            lastHistoryOpen?.join()
            settingsScope.coroutineContext.job.children.toList().joinAll()
            // A backup file write ignores cancellation; let it finish before the store closes.
            heldBackup = withTimeoutOrNull(BACKUP_SHUTDOWN_MS) { backupLock.lock(); true } == true
            withContext(Dispatchers.IO) {
                if (!storageClosed.get()) {
                    checkpoints.retire(); flushStoredPositions(); library.close(); storageClosed.set(true)
                }
            }
        } catch (failure: Exception) {
            synchronized(operationLock) { closing.set(false); state.value.checkpointLoad?.let(checkpoints::resume) }
            downloadWorker.start()
            throw failure
        } finally {
            // Closing is set, so no backup starts after this; a repeated close must not wait on it.
            if (heldBackup) backupLock.unlock()
        }
        scope.coroutineContext.job.cancelAndJoin()
        downloadWorker.dispose()
        updaterScope.coroutineContext.job.cancel()
        historyScope.coroutineContext.job.cancelAndJoin()
        settingsScope.coroutineContext.job.cancelAndJoin()
        withContext(Dispatchers.IO) {
            (installed.values + listOfNotNull(sessionExtension)).forEach { runCatching { it.close() } }
            installed.clear()
            sessionExtension = null
        }
    }

    fun userPosition(observed: ReadingProjection) = synchronized(operationLock) {
        if (!closing.get() && state.value.historyRecording && state.value.projection === observed) state.value.checkpointLoad?.let(checkpoints::userPosition)
    }

    private fun applyRevocations(loads: List<ReaderCheckpointLoad>) {
        loads.forEach { load -> load.projection.document?.key?.let { library.discardPendingPosition(it, load) } }
        val current = state.value.checkpointLoad
        if (current != null && checkpoints.isRevoked(current)) mutable.update {
            if (it.checkpointLoad === current) it.copy(positionNotice = CheckpointNotice.RELOAD.message) else it
        }
    }

    private suspend fun flushStoredPositions() {
        try { applyRevocations(checkpoints.flush()) }
        catch (rejected: ReaderCheckpointRejected) { applyRevocations(rejected.revokedLoads); throw rejected }
        library.flush()
    }

    private fun navigate(action: suspend () -> Unit) = navigate(eager = null, action = action)

    private fun navigate(eager: ((ReaderState) -> ReaderState)?, action: suspend () -> Unit) =
        operate(retireReader = true, eager = eager) {
            flushStoredPositions(); action()
        }

    private fun resumeClaimedReader(previous: ReaderCheckpointLoad?) = synchronized(operationLock) {
        if (!closing.get() && previous != null && state.value.checkpointLoad === previous) checkpoints.resume(previous)
    }

    /** Starts [action] again unless another operation (or this one's cleanup) still runs. */
    private fun retryOperation(retireReader: Boolean, action: suspend () -> Unit): Boolean = synchronized(operationLock) {
        if (state.value.busy || closing.get()) return false
        operate(retireReader = retireReader, action = action)
        true
    }

    private fun releaseBusy(failedError: String? = null) = synchronized(operationLock) {
        mutable.update { it.copy(busy = false) }
        val next = if (closing.get()) {
            pendingNavigation = null
            null
        } else {
            pendingNavigation.also { pendingNavigation = null }
        }
        if (next != null) {
            drainingQueuedError = failedError
            try { next.invoke() } finally { drainingQueuedError = null }
        }
    }

    /** Internal so tests can drive the failure and retry path without a source. */
    internal fun operate(
        retireReader: Boolean = false,
        eager: ((ReaderState) -> ReaderState)? = null,
        action: suspend () -> Unit,
    ) {
        synchronized(operationLock) {
            if (state.value.busy || closing.get()) return
            pendingNavigation = null
            val previous = if (retireReader) state.value.checkpointLoad else null
            if (retireReader) checkpoints.retire()
            // Claim/retirement/job registration are atomic with callbacks and close.
            mutable.update { current ->
                val base = if (eager != null && current.view != View.READER) eager(current) else current
                base.copy(busy = true, error = drainingQueuedError)
            }
            scope.launch {
                var failedError: String? = null
                try { action() }
                catch (cancelled: CancellationException) { resumeClaimedReader(previous); throw cancelled }
                catch (fatal: VirtualMachineError) { resumeClaimedReader(previous); throw fatal }
                // Extension code can fail with an Error (initializer, linkage); report it like any failure.
                catch (failure: Throwable) {
                    resumeClaimedReader(previous)
                    // After Verify in browser, the same action runs again with the new cookies.
                    challenges?.failed(failure) { retryOperation(retireReader, action) }
                    val snapshot = state.value
                    val sourceId = snapshot.book?.key?.sourceId ?: snapshot.browseSource
                    val host = (browserCheckOf(failure)?.url ?: snapshot.sources.firstOrNull {
                        it.sourceId == sourceId
                    }?.web?.baseUrl)?.toHttpUrlOrNull()?.host
                    logSourceFailure(failure, host)
                    // An IOException may also be local (for example, a corrupt ZIP).
                    // Preserve local validation messages in the model. The wire only sends safe codes.
                    val message = networkCategory(failure) ?: failure.message ?: failure.javaClass.simpleName
                    failedError = message
                    mutable.update { it.copy(error = message) }
                }
                finally {
                    releaseBusy(failedError)
                }
            }
        }
    }

}

/** True when [pages] contains at least one non-blank text block or non-blank image URL to display. */
internal fun hasReadableContent(pages: List<NovelPage>): Boolean = pages.any {
    when (val content = it.content) {
        is PageContent.Text -> content.text.isNotBlank()
        is PageContent.Image -> content.url.isNotBlank()
        is PageContent.Separator -> false
    }
}

private const val LAUNCH_UPDATE_DELAY_MS = 8_000L
/** A settings test that runs longer than this reports a failure instead of spinning. */
private const val VALIDATION_TIMEOUT_MS = 60_000L
private const val LAUNCH_BACKUP_DELAY_MS = 20_000L
/** Notifications waiting for the window; older ones drop off if it never shows them. */
private const val MAX_PENDING_ALERTS = 50
private const val BACKUP_SHUTDOWN_MS = 30_000L
/** Plenty for seven per folder across many folders; the oldest names drop off. */
private const val OWNED_AUTO_BACKUP_LIMIT = 200

private fun plural(count: Int, noun: String): String {
    val word = if (count == 1) noun else if (noun.endsWith("y")) noun.dropLast(1) + "ies" else noun + "s"
    return "%,d %s".format(count, word)
}
private const val CATALOG_INTERVAL_MS = 6 * 60 * 60_000L
private const val SCHEDULER_TICK_MS = 60_000L
private const val UPDATER_SHUTDOWN_MS = 3_000L

