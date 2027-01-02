package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.*
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.place.ContinueChapter
import io.grimoire.reading.place.ContinueRule
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.lettersBefore
import io.grimoire.reading.place.offsetOfLetter
import io.grimoire.reading.place.storedPlace
import io.grimoire.reading.storage.*
import io.grimoire.reading.state.*
import io.grimoire.reading.anchor.AnchorPosition
import io.grimoire.reading.anchor.AnchorPrecision
import io.grimoire.reading.anchor.AnchorResolution
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.anchor.resolveReadingAnchor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.sql.Connection
import java.sql.ResultSet

internal const val UPDATE_FEED_LIMIT = 500
/** The setting that lists the ids of downloads moved to the top, first one first. */
private const val DOWNLOADS_FIRST = "download_queue_first"

/** The TXT split rules imported books follow; see [LocalLibrary.resplitTxtBooks]. */
private const val TXT_SPLIT = "txt_split"
private const val TXT_SPLIT_VERSION = "android-1, unwrapped-1"

/** How the text of imported EPUBs is parsed; see [LocalLibrary.rewrapEpubBooks]. */
private const val EPUB_TEXT = "epub_text"
private const val EPUB_TEXT_VERSION = "reading-core-0.8-rich-1"
private const val EPUB_TEXT_ATTEMPTS = "epub_text_attempts"
private const val MAX_EPUB_UPGRADE_ATTEMPTS = 3
private const val MAX_SOURCE_MOVES = 3

/** How many downloads of a book, one after the other, an address on screen is followed through. */
private const val MAX_CHAPTER_MOVES = 20
private const val SQLITE_FULL = 13

/**
 * How far in-chapter progress has to move to count for sync: one point of a hundred. Less is a scroll
 * that settles, and top (0.0) and bottom (1.0) always count. Sync decides how often it goes out.
 */
internal const val PROGRESS_SYNC_DELTA = 0.01

/** What a kept source original is called: a random identifier, and nothing a book's file could be named. */
private val STORED_NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.epub")

/**
 * Normalizes a chapter reading fraction into `0.0..1.0` matching Android's `Float` wire
 * representation, returning null for missing or non-finite values (`NaN`, `±Infinity`).
 */
internal fun normalizeProgressFraction(value: Double?): Double? {
    if (value == null || !value.isFinite()) return null
    val clamped = value.coerceIn(0.0, 1.0)
    if (clamped == 0.0) return 0.0
    return clamped.toFloat().toString().toDouble().coerceIn(0.0, 1.0)
}

/**
 * Whether moving from [previous] to [current] (both normalized `0.0..1.0`) warrants syncing.
 * Tiny micro-scrolls below [PROGRESS_SYNC_DELTA] are suppressed unless hitting exact top/bottom.
 */
internal fun isMeaningfulProgressChange(current: Double, previous: Double?): Boolean {
    if (previous == null) return current >= PROGRESS_SYNC_DELTA - 1e-9 || current == 1.0
    if (current == previous) return false
    if (current == 0.0 || current == 1.0) return true
    return kotlin.math.abs(current - previous) >= PROGRESS_SYNC_DELTA - 1e-9
}

data class DesktopAppearance(val themeMode: ThemeMode = ThemeMode.SYSTEM, val colorTheme: ColorTheme = ColorTheme.DEFAULT)

data class ReadPosition(val chapterUrl: String, val paragraph: Int, val offset: Int, val portableFallback: Boolean = false)
data class SavedBook(
    val key: NovelKey,
    val novel: Novel,
    val chapters: List<Chapter>,
    val favorite: Boolean = false,
    val downloaded: Set<String> = emptySet(),
    val position: ReadPosition? = null,
    val resumeChapterUrl: String? = null,
    /** Timestamp used by [ContinueRule.select] for [resumeChapterUrl]; defaults to [lastReadAt] when null. */
    val resumeOpenedAt: Long? = null,
    /** True when [io.grimoire.reading.place.ResumeRule] adopted a remote resume (or suppressed a false reread) over local history. */
    val resumeAdopted: Boolean = false,
    val categoryId: Long? = null,
    val lastReadAt: Long = 0L,
    val lastUpdated: Long = 0L,
    val addedAt: Long = 0L,
    val userRating: Int? = null,
    val readerTextAlign: ReaderTextAlign = ReaderTextAlign.AUTO,
    val chapterSortOrder: ChapterSort = ChapterSort.NUMBER_ASC,
    val overrides: NovelOverrides = NovelOverrides(),
    val readChapters: Set<String> = emptySet(),
    /** Those of [readChapters] that were finished in incognito only: sync does not know ([CREATE_INCOGNITO_READ_MARKS]). */
    val incognitoRead: Set<String> = emptySet(),
    /** Underlying pre-incognito `firstReadAt` (null if unread before Incognito) per chapter URL for backup tagging. */
    val incognitoMarks: Map<String, Long?> = emptyMap(),
    /** When each chapter that was ever read was read first, in epoch milliseconds. */
    val firstReadAt: Map<String, Long> = emptyMap(),
    /** Restored from a backup that lists only chapters with reading state; the next refresh completes it. */
    val chaptersIncomplete: Boolean = false,
    val alerts: NewChapterAlerts = NewChapterAlerts(),
    val portableProgress: Map<String, PortableChapterProgress> = emptyMap(),
    /** Keep an older, genuine History entry from becoming Continue again after Mark unread. */
    val unreadResetAt: Long? = null,
    /** Derived from account records on read, never persisted as a local tap. */
    val markedUnreadAt: Long? = null,
    val resumeServiceAt: Long? = null,
    val sourceOriginal: Boolean = false,
    val restricted: Set<String> = emptySet(),
    val withheld: Set<String> = emptySet(),
    val recovery: List<RecoveryItem> = emptyList(),
) {
    /** Effective novel metadata with user overrides winning over source fields. */
    fun effectiveNovel(): Novel = novel.copy(
        title = overrides.title ?: novel.title,
        author = overrides.author ?: novel.author,
        description = overrides.description ?: novel.description,
        status = overrides.status ?: novel.status,
        genres = overrides.genres ?: novel.genres,
        thumbnailUrl = overrides.customCoverUrl ?: novel.thumbnailUrl,
    )
}

internal fun SavedBook.resumeChapter(): Chapter? =
    chapters.find { it.url == resumeChapterUrl && !it.locked && it.url !in restricted }
        ?: chapters.find { it.url == position?.chapterUrl && !it.locked && it.url !in restricted }
        ?: readingOrder(chapters).firstOrNull { !it.locked && it.url !in restricted && it.url !in readChapters }

internal data class FinishedElsewhereTarget(
    val chapter: Chapter,
    /** True ONLY when [chapter] is the immediately following chapter (`current + 1` in reading order). */
    val isImmediateNext: Boolean,
)

/**
 * Target chapter when accepting "You finished this chapter on another device", using reading-core's
 * [ContinueRule.afterFinishedElsewhere] over chapters in reading order and the newest resume chapter.
 */
internal fun SavedBook.afterFinishedElsewhere(
    currentChapterUrl: String,
    resumeUrlOverride: String? = null,
): FinishedElsewhereTarget? {
    val sorted = readingOrder(chapters)
    val current = sorted.indexOfFirst { it.url == currentChapterUrl }
    if (current < 0) return null
    val resumeUrl = resumeUrlOverride ?: resumeChapterUrl ?: position?.chapterUrl
    val resume = resumeUrl?.let { url -> sorted.indexOfFirst { it.url == url } }?.takeIf { it >= 0 }
    val states = sorted.map { chapter ->
        val read = chapter.url in readChapters
        ContinueChapter(
            read = read,
            locked = chapter.locked || chapter.url in restricted,
            progress = effectivePlace(read, portableProgress[chapter.url]?.fraction ?: 0.0),
            firstReadAt = firstReadAt[chapter.url],
        )
    }
    val targetIndex = ContinueRule.afterFinishedElsewhere(states, current, resume) ?: return null
    val target = sorted[targetIndex]
    if (target.locked || target.url in restricted) return null
    return FinishedElsewhereTarget(target, isImmediateNext = targetIndex == current + 1)
}

/**
 * The chapter that Continue opens, using the shared rule every Grimoire app follows ([ContinueRule.select]):
 * - the chapter read last, while it is unread, or half way through once more after it was read;
 * - else the next unread one after it, so a chapter that was finished or marked read is behind;
 * - else the first unread one, the last one that is not locked, or the last one.
 *
 * [resumeChapter] is where the book was read last, whether that chapter is finished or not.
 */
internal fun SavedBook.continueChapter(): Chapter? {
    val sorted = readingOrder(chapters)
    val lastOpened = (resumeChapterUrl ?: position?.chapterUrl)
        ?.let { url -> sorted.indexOfFirst { it.url == url } }
        ?.takeIf { it >= 0 }
    val states = sorted.map { chapter ->
        val read = chapter.url in readChapters
        ContinueChapter(
            read = read,
            locked = chapter.locked || chapter.url in restricted,
            progress = effectivePlace(read, portableProgress[chapter.url]?.fraction ?: 0.0),
            firstReadAt = firstReadAt[chapter.url],
        )
    }
    val openedAt = (resumeOpenedAt ?: lastReadAt).takeIf { it > 0L }
    return ContinueRule.select(states, lastOpened, openedAt, markedUnreadAt = markedUnreadAt ?: unreadResetAt)?.let(sorted::get)?.takeUnless { it.url in restricted }
}

/**
 * Whether opening a finished chapter at [openedAt] reads it again, while the account's place in it, made at [placeAt],
 * does not say so yet: the chapter was first finished at [firstReadAt], after that place. [ContinueRule]'s own test and
 * limit decide, the same as for [continueChapter], so that a claim sent for it and the Continue button agree. The progress
 * is set mid-chapter so that only the times count.
 */
internal fun isNewReread(read: Boolean, firstReadAt: Long?, openedAt: Long, placeAt: Long): Boolean {
    val finished = ContinueChapter(read = read, progress = 0.5, firstReadAt = firstReadAt)
    return ContinueRule.isBeingReread(finished, openedAt) && !ContinueRule.isBeingReread(finished, placeAt)
}

/** Whether any chapter was ever opened or read, here or on a synced device: [resumeChapter] also names one before that. */
internal fun SavedBook.isStarted(): Boolean =
    readChapters.any { it !in restricted } || ((position?.chapterUrl?.let { it !in restricted } == true ||
        resumeChapterUrl?.let { it !in restricted } == true) &&
        (markedUnreadAt ?: unreadResetAt ?: 0L) <= (resumeOpenedAt ?: lastReadAt)) ||
        beside().let { beside -> portableProgress.any { (url, p) -> url !in restricted && url !in beside && effectivePlace(url in readChapters, p.fraction) > 0.0 } }

/** The chapters with a place that wait beside the list ([waitsBeside]): the book does not count them. */
internal fun SavedBook.beside(): Set<String> = portableProgress.keys.filterTo(HashSet()) { waitsBeside(key.url, it) }
    .also { if (it.isNotEmpty()) it -= chapters.mapTo(HashSet()) { chapter -> chapter.url } }

/** Desktop facade; SQL owns committed state, pending positions stay off the UI's disk path. */
class LocalLibrary internal constructor(directory: Path, leaseWait: Long = 0, checkpoint: (StorageCheckpoint) -> Unit) : Closeable {
    constructor(directory: Path) : this(directory, checkpoint = {})
    /** Original files of imported books, named by their SHA-256. */
    private val importedOriginals: Path = directory.resolve("books")
    /** Monotonic anchor of the running sync engine, if any. Set by [DesktopSync]. */
    @Volatile internal var syncAnchor: () -> MonotonicAnchor? = { null }
    /** Display name of an extension source by 64-bit source id. Set by [DesktopSync]. */
    @Volatile internal var sourceName: (Long) -> String? = { null }
    // Imports survive account replacement even when no current library row refers to them.
    private val sourceOriginals = importedOriginals.resolve("sources")

    internal val upgradeRecovery = recoveryFile(directory)
    private val database = DesktopDatabase(directory, checkpoint, leaseWait)
    private val db get() = database.connection
    private val owner = UUID.randomUUID().toString()
    private val pendingPositions = linkedMapOf<NovelKey, ReadPosition>()
    private val pendingObservations = mutableMapOf<NovelKey, ChapterStorageObservation>()
    private val pendingPositionOwners = mutableMapOf<NovelKey, Any?>()
    private val pendingPortableProgress = mutableMapOf<NovelKey, PortableChapterProgress>()
    /** A private open had no checkpoint session. Only a subsequent public scroll can take over. */
    private val pendingAfterPrivate = mutableSetOf<NovelKey>()
    /** Novels whose pending position should bypass scrolling micro-delta suppression on flush. */
    private val pendingForceSync = mutableSetOf<NovelKey>()
    private var positionBooks = emptyMap<NovelKey, SavedBook>()
    private var closed = false

    init {
        try { positionBooks = readBooks().associateBy { it.key } }
        catch (failure: Throwable) { database.close(); throw failure }
    }

    private fun readBooks(): List<SavedBook> {
        database.verifyMarker()
        return db.query("SELECT $BOOK_COLUMNS FROM books ORDER BY rowid") { row ->
            readBook(row)
        }
    }
    private fun readBook(row: ResultSet): SavedBook {
        val key = NovelKey(row.getLong(1), row.getString(2))
        val downloaded = db.query("SELECT chapter_url FROM contents WHERE source_id=? AND novel_url=? AND has_content=1",
            key.sourceId, key.url) { it.getString(1) }.filter { !isAbsentChapter(it) }
        val states = db.query("SELECT chapter_url, state FROM reading_states WHERE source_id=? AND novel_url=?",
            key.sourceId, key.url) { r ->
            r.getString(1) to runCatching { decodeReadingStateRecord(r.getString(2)).value }.getOrNull()
        }
        val stored = readBookRow(row, downloaded)
        // A chapter kept beside the list ([waitsBeside]) is nothing the book counts.
        val waiting = states.mapNotNull { (url, _) -> url.takeIf { waitsBeside(key.url, it) } }
        val beside = if (waiting.isEmpty()) emptySet() else waiting - stored.chapters.mapTo(HashSet()) { it.url }
        val marks = db.incognitoReadMarks(key)
        val readChapters = states.filter { it.second?.status == ReadStatus.READ && it.first !in beside }.mapTo(LinkedHashSet()) { it.first }
        val firstReadAt = states.filter { it.first !in beside }.mapNotNull { (url, state) -> state?.firstReadAt?.let { url to it } }.toMap()
        return stored.let {
            val sql = JdbcSyncSql(db)
            val facts = sql.ledger(key).urls
            val restricted = facts.filterValues { f -> f.permanent != null }.keys
            val withheld = restricted + facts.filterValues { f -> f.verifying }.keys
            val unread = if (it.favorite && readChapters.isEmpty() && it.resumeChapterUrl != null) {
                DesktopLibraryMirror.syncNovelId(key)?.let { id ->
                    io.grimoire.reading.sync.SyncRecords(sql).lastUnreadAt(id, ChapterExchange(sql, key)::accepts)?.let(sql::deviceTime)?.takeIf { at ->
                        db.query("SELECT MAX(opened_at) FROM opened_history WHERE source_id=? AND novel_url=?",
                            key.sourceId, key.url) { r -> r.getLong(1) }.single() < at
                    }
                }
            } else null
            val reset = unread != null && unread > (it.resumeOpenedAt ?: it.lastReadAt) &&
                it.beside().let { beside -> it.portableProgress.none { (url, progress) -> url !in beside && effectivePlace(false, progress.fraction) > 0.0 } }
            it.copy(position = pendingPositions[key] ?: it.position.takeUnless { reset }, readChapters = readChapters,
                restricted = restricted, withheld = withheld, recovery = db.recoveryItems(key),
                sourceOriginal = downloaded.isNotEmpty() && key.sourceId != 0L && sourceOriginal(key) != null,
                markedUnreadAt = listOfNotNull(unread, it.unreadResetAt).maxOrNull(),
                incognitoRead = marks.keys.intersect(readChapters), incognitoMarks = marks.mapValues { (_, m) -> m.firstReadAt }, firstReadAt = firstReadAt)
        }
    }
    private fun refresh(): List<SavedBook> = readBooks().also { positionBooks = it.associateBy { b -> b.key } }
    private val writeCount = MutableStateFlow(0L)
    /**
     * Goes up after every write except sync's own, so that sync can look whether one left it something.
     * Also after one that failed: it can fail when it is already committed, and a look that finds nothing costs little.
     */
    internal val writes: StateFlow<Long> = writeCount.asStateFlow()
    private fun <T> write(beforeCommit: () -> Unit = {}, invalidatesPositionEligibility: Boolean = false, action: () -> T): T = try {
        writeWhenReady(beforeCommit, action)
    } catch (failure: Throwable) {
        // Only chapter-list changes can make cached scroll eligibility stale after a lost reply.
        // Autosave/content/membership failures must keep accepting the next scroll position.
        if (invalidatesPositionEligibility) positionBooks = emptyMap()
        throw failure
    } finally {
        writeCount.update { it + 1 }
    }
    // A later page can supply the category. Roll back the entire write, including earlier books in
    // an Undo or restore, and release the monitor so sync can commit that page before we try again.
    // An interrupted pull may never resume. Bound the whole wait, including unrelated sync wakes.
    private fun <T> writeWhenReady(beforeCommit: () -> Unit, action: () -> T): T {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1)
        while (true) {
            try {
                return database.transaction(beforeCommit, action)
            } catch (_: BookChoices.Pending) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Book category unavailable. Try again after syncing." }
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining)
                check(!closed) { "Library closed" }
            }
        }
    }

    /** Extension artifacts live beside the store and share its process lease. */
    internal val extensionDirectory: Path = directory.resolve("extensions")

    @Synchronized internal fun <T> extensionRead(action: (Connection) -> T): T {
        database.verifyMarker()
        return action(db)
    }

    @Synchronized internal fun <T> extensionWrite(action: (Connection) -> T): T = write { action(db) }

    /** One sync transaction ([DesktopSyncDatabase]): a write on the library's connection, under its lock. */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @Synchronized internal fun <T> syncWrite(action: (Connection) -> T): T = try {
        database.transaction { action(db) }
    } finally {
        (this as java.lang.Object).notifyAll()
    }

    /** The library was emptied for another account: unsaved reading positions belong to books that are gone. */
    @Synchronized internal fun forgetPositions() {
        pendingPositions.clear()
        pendingObservations.clear()
        pendingPositionOwners.clear()
        pendingPortableProgress.clear()
        pendingAfterPrivate.clear()
        pendingForceSync.clear()
        positionBooks = emptyMap()
    }

    /** What waits for the next sync: uncollected trigger notes, queued edits, or a pending hidden lock. */
    @Synchronized internal fun localChange(): LocalChange? {
        database.verifyMarker()
        // A chapter the user marked by a command is an edit. Its note is made as the command is, not later by reading.
        val edits = db.query("""SELECT NOT (kind IN ('chapter', 'resume') OR field IN ('chapters', 'backfill'))
            OR (kind = 'chapter' AND field = 'read' AND EXISTS (SELECT 1 FROM sync_read_requests r WHERE r.source_id = c.source_id
                AND r.novel_url = c.novel_url AND r.chapter_url = c.chapter_url AND r.at >= c.at - 1000))
            FROM sync_changes c WHERE NOT ${DesktopLibraryMirror.waitsOutside("c")} GROUP BY 1""") { it.getBoolean(1) }.toMutableList()
        // Edits already drained into the outbox (e.g. during a pull-only fetch or an interrupted push) still wait to go out.
        if (true !in edits) {
            edits += db.query(
                """SELECT kind NOT IN ('CHAPTER_STATE', 'RESUME')
                    OR (kind = 'CHAPTER_STATE' AND json_extract(edit, '$.read.cause') = 'EXPLICIT')
                    FROM sync_outbox WHERE rejection IS NULL GROUP BY 1""",
            ) { it.getBoolean(1) }
        }
        if (true !in edits && db.query("SELECT 1 FROM sync_hidden_lock_outbox WHERE rejection IS NULL LIMIT 1") { true }.isNotEmpty()) {
            edits += true
        }
        return when {
            edits.isEmpty() -> null
            true in edits -> LocalChange.EDIT
            else -> LocalChange.CHAPTERS
        }
    }

    @Synchronized fun saved(): List<SavedBook> = refresh().filter { it.favorite }
    @Synchronized fun book(key: NovelKey): SavedBook? {
        database.verifyMarker()
        val current = db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?",
            key.sourceId, key.url, read = ::readBook).singleOrNull()
        positionBooks = if (current == null) positionBooks - key else positionBooks + (key to current)
        return current
    }

    /**
     * Stores a novel opened from its source. A stored one keeps what it has for each chapter the source still
     * lists, also under another URL, and keeps its whole list when the new one looks cut off, as a refresh
     * does: [onKept] is then told why, and a library novel gets the issue.
     */
    @Synchronized fun remember(key: NovelKey, novel: Novel, chapters: List<Chapter>, onKept: (String) -> Unit = {}): SavedBook {
        require(novel.url == key.url)
        if (key in pendingPositions) flush()
        val kept = write(invalidatesPositionEligibility = true) {
            val now = System.currentTimeMillis()
            val old = book(key)
            when (val plan = db.protectedListing(key, old, chapters) { old?.let(::chaptersInUse).orEmpty() }) {
                null -> null
                is ChapterRefreshPlan.Keep -> plan.reason.also {
                    val current = checkNotNull(old)
                    storeBook(key, current, novel, current.chapters, current.lastUpdated, current.chaptersIncomplete)
                    if (current.favorite) putIssue(key, current.overrides.title ?: novel.title, UpdateIssueSeverity.WARNING, it, now)
                }
                is ChapterRefreshPlan.Apply -> {
                    storeBook(key, book(key)?.let { moveChapters(it, plan.moved) }, novel, chapters.distinctBy { it.url }, now)
                    LIST_KEPT_ISSUES.forEach {
                        db.execute("DELETE FROM update_issues WHERE source_id=? AND novel_url=? AND message=?", key.sourceId, key.url, it)
                    }
                    null
                }
            }
        }
        kept?.let(onKept)
        return book(key)!!
    }

    /**
     * [book] as stored once its chapters are under the URLs the source lists them under now ([moveListedChapters]).
     * Callers hold a transaction, and wrote its unsaved position before it.
     */
    private fun moveChapters(book: SavedBook, moved: Map<String, String>): SavedBook {
        if (moved.isEmpty()) return book
        db.moveListedChapters(book.key, moved)
        return checkNotNull(book(book.key))
    }

    /** The chapters of [book] the reader read, began, downloaded or queued. */
    private fun chaptersInUse(book: SavedBook): Set<String> {
        val key = book.key
        val where = "WHERE source_id=? AND novel_url=?"
        val opened = db.query("SELECT chapter_url, state FROM reading_states $where", key.sourceId, key.url) { row ->
            row.getString(1).takeIf { decodeReadingStateRecord(row.getString(2)).value.firstReadAt != null }
        }.filterNotNull()
        // The book has all progress: that made while history is off has no row of its own.
        val begun = book.portableProgress.filter { (url, p) -> effectivePlace(url in book.readChapters, p.fraction) > 0.0 }.keys
        val queued = db.query("SELECT chapter_url FROM download_queue $where", key.sourceId, key.url) { it.getString(1) }
        return book.readChapters + opened + begun + book.downloaded + queued
    }

    /** Writes metadata and the chapter list; callers hold a transaction. */
    private fun storeBook(key: NovelKey, old: SavedBook?, novel: Novel, chapters: List<Chapter>, lastUpdated: Long,
        chaptersIncomplete: Boolean = false, automatic: Boolean = false) {
        val urls = chapters.mapTo(HashSet(chapters.size)) { it.url }
        val metadata = SavedBook(
            key = key,
            novel = novel,
            chapters = chapters,
            favorite = old?.favorite ?: false,
            position = old?.position,
            resumeChapterUrl = old?.resumeChapterUrl,
            resumeOpenedAt = old?.resumeOpenedAt,
            resumeAdopted = old?.resumeAdopted ?: false,
            resumeServiceAt = old?.resumeServiceAt,
            unreadResetAt = old?.unreadResetAt,
            categoryId = returningCategory(key, old) ?: old?.categoryId,
            lastReadAt = old?.lastReadAt ?: 0L,
            lastUpdated = lastUpdated,
            addedAt = old?.addedAt ?: 0L,
            userRating = old?.userRating,
            readerTextAlign = old?.readerTextAlign ?: ReaderTextAlign.AUTO,
            chapterSortOrder = old?.chapterSortOrder ?: ChapterSort.NUMBER_ASC,
            overrides = old?.overrides ?: NovelOverrides(),
            chaptersIncomplete = chaptersIncomplete,
            alerts = old?.alerts ?: NewChapterAlerts(),
            portableProgress = old?.portableProgress.orEmpty().filterKeys { it in urls || waitsBeside(key.url, it) },
        )
        db.putBook(metadata)
        if (old != null && old.chapters != chapters) db.returningChapters(key, chapters)
        if (old?.recovery?.isNotEmpty() == true) {
            retryChapterImports(metadata)
            db.retryChapterOffers(key)
        }
        if (old != null && (old.chapters != chapters || old.withheld.isNotEmpty())) db.guardPending()
        // A novel from another device shows what was read there as soon as its first list arrives, not a sync later.
        if (old != null && old.favorite && old.chapters.isEmpty() && chapters.isNotEmpty()) {
            DesktopLibraryMirror.takeSyncedReadState(JdbcSyncSql(db), key, urls, automatic)
        }
        // What was read of a chapter the file of a source book does not have (see [SourceEdition]) stays beside the list.
        db.query("SELECT chapter_url FROM reading_states WHERE source_id=? AND novel_url=?", key.sourceId, key.url) { it.getString(1) }
            .filter { it !in urls && !waitsBeside(key.url, it) }.forEach { url ->
                db.execute("DELETE FROM reading_state_receipts WHERE source_id=? AND novel_url=? AND chapter_url=?", key.sourceId, key.url, url)
                db.execute("DELETE FROM reading_states WHERE source_id=? AND novel_url=? AND chapter_url=?", key.sourceId, key.url, url)
            }
        db.query("SELECT chapter_url FROM chapter_progress WHERE source_id=? AND novel_url=?", key.sourceId, key.url) { it.getString(1) }
            .filter { it !in urls && !waitsBeside(key.url, it) }.forEach { url ->
                db.execute("DELETE FROM chapter_progress WHERE source_id=? AND novel_url=? AND chapter_url=?", key.sourceId, key.url, url)
            }
        // Removal/relock revokes both live attempts and replay receipts, without discarding old content.
        val readable = chapters.filterNot { it.locked }.mapTo(HashSet()) { it.url }
        db.query("SELECT chapter_url FROM contents WHERE source_id=? AND novel_url=?", key.sourceId, key.url) { it.getString(1) }
            .filter { it !in readable }.forEach { url ->
                db.execute("""UPDATE contents SET active_attempt=NULL,active_owner=NULL,base_revision=NULL,
                    receipt_attempt=NULL,revision=? WHERE source_id=? AND novel_url=? AND chapter_url=?""",
                    UUID.randomUUID().toString(), key.sourceId, key.url, url)
            }
        db.query("SELECT chapter_url FROM library_updates WHERE source_id=? AND novel_url=?", key.sourceId, key.url) { it.getString(1) }
            .filter { it !in urls }.forEach { url ->
                db.execute("DELETE FROM library_updates WHERE source_id=? AND novel_url=? AND chapter_url=?", key.sourceId, key.url, url)
            }
    }

    /**
     * Applies one library refresh atomically against the latest stored novel, so a local
     * edit made while the source call ran is never replaced by the start-of-run snapshot.
     */
    @Synchronized internal fun applyRefresh(key: NovelKey, fetched: Novel, chapters: List<Chapter>,
        requireFavorite: Boolean, now: Long): RefreshOutcome {
        val unique = chapters.distinctBy { it.url }
        // A chapter the source renames takes its position along, also one not saved yet.
        if (key in pendingPositions) flush()
        return write(invalidatesPositionEligibility = true) {
            val current = book(key) ?: return@write RefreshOutcome.Skipped
            if (requireFavorite && !current.favorite) return@write RefreshOutcome.Skipped
            val title = current.effectiveNovel().title
            val merged = mergeNovelMetadata(current.novel, fetched).copy(url = key.url)
            val regressed = metadataRegressed(current.novel, fetched)
            // Issues, like the feed, belong to library novels; a browsed novel only reports back.
            fun report(message: String?) {
                if (message != null && current.favorite) putIssue(key, title, UpdateIssueSeverity.WARNING, message, now)
                else db.execute("DELETE FROM update_issues WHERE source_id=? AND novel_url=?", key.sourceId, key.url)
            }
            // A list restored from a backup holds only read chapters; completing it is not news.
            // The truncation guard still runs first, so a partial fetch cannot drop restored read state.
            val expected = (chapters as? ChapterListingResult)?.expected
            if (expected != null && current.chapters != expected) return@write RefreshOutcome.Skipped
            val plan = db.protectedListing(key, current, chapters) { chaptersInUse(current) }
                ?: return@write RefreshOutcome.Updated(0, null)
            when (plan) {
                is ChapterRefreshPlan.Keep -> {
                    storeBook(key, current, merged, current.chapters, current.lastUpdated, current.chaptersIncomplete)
                    report(plan.reason)
                    RefreshOutcome.Updated(0, plan.reason)
                }
                is ChapterRefreshPlan.Apply -> {
                    val found = plan.found
                    storeBook(key, moveChapters(checkNotNull(book(key)), plan.moved), merged, unique, if (found.isNotEmpty()) now else current.lastUpdated)
                    val shownTitle = current.overrides.title ?: merged.title
                    if (found.size > MAX_LOGGED_NEW_CHAPTERS) {
                        val burst = "${found.size} chapters appeared at once — update entries suppressed " +
                                "(source likely recovered from an earlier bad sync)"
                        report(burst)
                        return@write RefreshOutcome.Updated(0, burst, moved = plan.moved)
                    }
                    // Only library novels feed the updates list; a browsed novel's refresh is not news.
                    if (current.favorite) found.forEach { (chapter, unlocked) ->
                        db.execute("""INSERT INTO library_updates
                            (source_id,novel_url,chapter_url,novel_title,chapter_name,chapter_number,found_at,locked,unlocked)
                            VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
                            novel_title=excluded.novel_title, chapter_name=excluded.chapter_name,
                            chapter_number=excluded.chapter_number, found_at=excluded.found_at,
                            locked=excluded.locked, unlocked=excluded.unlocked""",
                            key.sourceId, key.url, chapter.url, shownTitle, chapter.name, chapter.chapterNumber.toDouble(),
                            now, if (chapter.locked) 1 else 0, if (unlocked) 1 else 0)
                    }
                    val warning = ISSUE_REGRESSION.takeIf { regressed }
                    report(warning)
                    RefreshOutcome.Updated(found.size, warning, found.map { it.chapter }, plan.moved)
                }
            }
        }.also { book(key) }
    }

    private fun putIssue(key: NovelKey, title: String, severity: UpdateIssueSeverity, message: String, at: Long) {
        db.execute("""INSERT INTO update_issues VALUES(?,?,?,?,?,?) ON CONFLICT(source_id,novel_url) DO UPDATE SET
            novel_title=excluded.novel_title, severity=excluded.severity, message=excluded.message, occurred_at=excluded.occurred_at""",
            key.sourceId, key.url, title, severity.name, message, at)
    }

    @Synchronized internal fun setUpdateIssue(key: NovelKey, title: String, severity: UpdateIssueSeverity, message: String) {
        write { if (book(key)?.favorite == true) putIssue(key, title, severity, message, System.currentTimeMillis()) }
    }

    /** What the device that added the novel called its source, as sync holds it; null when sync has no name for it. */
    @Synchronized internal fun syncedSourceName(key: NovelKey): String? {
        database.verifyMarker()
        return db.query("SELECT sourceName FROM sync_novels WHERE id=?",
            io.grimoire.reading.sync.SyncIds.novelId(key.sourceId, key.url)) { it.getString(1) }
            .firstOrNull()?.trim()?.takeIf(String::isNotEmpty)
    }

    /** Non-blank source names known from synced novel records, keyed by local 64-bit source id. */
    @Synchronized internal fun syncedSourceNames(): Map<Long, String> {
        database.verifyMarker()
        val names = LinkedHashMap<Long, String>()
        db.query("SELECT sourceId, sourceName FROM sync_novels WHERE sourceName IS NOT NULL AND TRIM(sourceName) != ''") { row ->
            val id = row.getLong(1)
            val name = row.getString(2)?.trim()?.takeIf(String::isNotEmpty)
            if (id != ANDROID_LOCAL_SOURCE_ID && name != null) names.putIfAbsent(id, name)
        }
        return names
    }

    @Synchronized internal fun clearUpdateIssue(key: NovelKey) {
        write { db.execute("DELETE FROM update_issues WHERE source_id=? AND novel_url=?", key.sourceId, key.url) }
    }

    @Synchronized internal fun clearUpdateIssues() {
        write { db.execute("DELETE FROM update_issues") }
    }

    @Synchronized internal fun updateIssues(): List<DesktopUpdateIssue> {
        database.verifyMarker()
        return db.query("""SELECT source_id,novel_url,novel_title,severity,message,occurred_at FROM update_issues
            ORDER BY CASE severity WHEN 'ERROR' THEN 0 ELSE 1 END, occurred_at DESC""") { r ->
            DesktopUpdateIssue(NovelKey(r.getLong(1), r.getString(2)), r.getString(3),
                UpdateIssueSeverity.entries.firstOrNull { it.name == r.getString(4) } ?: UpdateIssueSeverity.WARNING,
                r.getString(5), r.getLong(6))
        }
    }

    /** Newest first; [limit] keeps the pushed state small for very large feeds. */
    @Synchronized internal fun libraryUpdates(limit: Int = UPDATE_FEED_LIMIT, includeHidden: Boolean = true): List<DesktopUpdateEntry> {
        database.verifyMarker()
        val visibility = if (includeHidden) "" else "WHERE $visibleUpdate"
        return db.query("""SELECT id,source_id,novel_url,chapter_url,novel_title,chapter_name,chapter_number,found_at,locked,unlocked
            FROM library_updates $visibility ORDER BY found_at DESC, chapter_number DESC, id DESC LIMIT ?""", limit) { r ->
            DesktopUpdateEntry(r.getLong(1), ChapterKey(NovelKey(r.getLong(2), r.getString(3)), r.getString(4)),
                r.getString(5), r.getString(6), r.getDouble(7).toFloat(), r.getLong(8), r.getInt(9) == 1, r.getInt(10) == 1)
        }
    }

    @Synchronized internal fun deleteLibraryUpdates(ids: Collection<Long>) {
        write { ids.forEach { db.execute("DELETE FROM library_updates WHERE id=?", it) } }
    }

    @Synchronized internal fun clearLibraryUpdates(keepHidden: Boolean = false) {
        write {
            if (keepHidden) db.execute("DELETE FROM library_updates WHERE $visibleUpdate")
            else db.execute("DELETE FROM library_updates")
        }
    }

    private val visibleUpdate = """NOT EXISTS (
        SELECT 1 FROM books JOIN categories ON categories.id=books.category_id
        WHERE categories.is_hidden=1 AND books.source_id=library_updates.source_id
        AND books.novel_url=library_updates.novel_url)"""

    @Synchronized internal fun libraryUpdateSettings(): LibraryUpdateSettings {
        database.verifyMarker()
        return LibraryUpdateSettings.decode(db.query("SELECT value FROM settings WHERE name='library_update'") { it.getString(1) }.singleOrNull())
    }

    @Synchronized internal fun setLibraryUpdateSettings(settings: LibraryUpdateSettings) {
        write { setSetting("library_update", settings.normalized().encode()) }
    }

    @Synchronized internal fun lastLibraryUpdate(): LibraryUpdateSummary? {
        database.verifyMarker()
        return LibraryUpdateSummary.decode(db.query("SELECT value FROM settings WHERE name='library_update_last'") { it.getString(1) }.singleOrNull())
    }

    @Synchronized internal fun setLastLibraryUpdate(summary: LibraryUpdateSummary) {
        write { setSetting("library_update_last", summary.encode()) }
    }

    /** When the last completed whole-library update finished; drives the schedule. */
    @Synchronized internal fun lastFullLibraryUpdate(): Long? {
        database.verifyMarker()
        return db.query("SELECT value FROM settings WHERE name='library_update_last_full'") { it.getString(1) }
            .singleOrNull()?.toLongOrNull()
    }

    @Synchronized internal fun setLastFullLibraryUpdate(at: Long) {
        write { setSetting("library_update_last_full", at.toString()) }
    }

    /** When the last automatic update that ended by itself started, also when it failed or was cancelled. */
    @Synchronized internal fun lastScheduledLibraryUpdate(): Long? = setting("library_update_last_scheduled")?.toLongOrNull()

    @Synchronized internal fun setLastScheduledLibraryUpdate(at: Long) {
        write { setSetting("library_update_last_scheduled", at.toString()) }
    }

    private fun setting(name: String): String? {
        database.verifyMarker()
        return db.query("SELECT value FROM settings WHERE name=?", name) { it.getString(1) }.singleOrNull()
    }

    /** Stored values of the settings [pkg]'s source declares; a key with no row uses its declared default. */
    @Synchronized internal fun sourcePreferences(pkg: String): Map<String, String> {
        database.verifyMarker()
        return db.query("SELECT pref_key, value FROM source_preferences WHERE pkg=? ORDER BY pref_key", pkg) {
            it.getString(1) to it.getString(2)
        }.toMap()
    }

    /** Stores [values] for [pkg] in one transaction; a null value removes the key, so it falls back to its default. */
    @Synchronized internal fun setSourcePreferences(pkg: String, values: Map<String, String?>) = write {
        values.forEach { (key, value) ->
            if (value == null) db.execute("DELETE FROM source_preferences WHERE pkg=? AND pref_key=?", pkg, key)
            else db.execute("""INSERT INTO source_preferences(pkg,pref_key,value) VALUES(?,?,?)
                ON CONFLICT(pkg,pref_key) DO UPDATE SET value=excluded.value""", pkg, key, value)
        }
    }

    /** Removes every stored value of [pkg], returning its sources to their declared defaults. */
    @Synchronized internal fun clearSourcePreferences(pkg: String) {
        write { db.execute("DELETE FROM source_preferences WHERE pkg=?", pkg) }
    }

    @Synchronized internal fun autoBackupSettings(): AutoBackupSettings = AutoBackupSettings.decode(setting("auto_backup"))

    @Synchronized internal fun setAutoBackupSettings(settings: AutoBackupSettings) {
        write { setSetting("auto_backup", settings.normalized().encode()) }
    }

    @Synchronized internal fun lastAutoBackup(): AutoBackupStatus? = AutoBackupStatus.decode(setting("auto_backup_last"))

    @Synchronized internal fun setLastAutoBackup(status: AutoBackupStatus) {
        write { setSetting("auto_backup_last", status.encode()) }
    }

    /** File names of automatic backups this library wrote; only these are ever pruned. */
    @Synchronized internal fun ownedAutoBackups(): Set<String> = decodeOwnedBackups(setting("auto_backup_owned"))

    @Synchronized internal fun setOwnedAutoBackups(names: Collection<String>) {
        write { setSetting("auto_backup_owned", encodeOwnedBackups(names)) }
    }

    /** Android's saved NovelUpdates series, kept from restored backups so that a backup made here returns them. */
    @Synchronized internal fun nuBookmarks(): List<JSONObject> =
        restorableNuBookmarks(setting("nu_bookmarks")?.let(::JSONArray))

    /** Saves a NovelUpdates series, or refreshes the one saved under its slug ([upsertNuBookmark]). */
    @Synchronized internal fun saveNuBookmark(bookmark: NuBookmark): NuBookmark = write {
        val next = upsertNuBookmark(nuBookmarks(), bookmark)
        setSetting("nu_bookmarks", JSONArray(next).toString())
        nuBookmarkOf(next.first { it.getString("slug") == bookmark.slug })
    }

    /** Returns whether [slug] was saved. */
    @Synchronized internal fun removeNuBookmark(slug: String): Boolean = write {
        val stored = nuBookmarks()
        val next = stored.filterNot { it.getString("slug") == slug }
        if (next.size != stored.size) setSetting("nu_bookmarks", JSONArray(next).toString())
        next.size != stored.size
    }

    /** Novels pinned to a NovelUpdates series, one per novel. */
    @Synchronized internal fun nuLinks(): List<NuLink> = decodeNuLinks(setting("nu_links"))

    @Synchronized internal fun nuLink(key: NovelKey): NuLink? = nuLinks().firstOrNull { it.key == key }

    @Synchronized internal fun setNuLink(link: NuLink) {
        write { setSetting("nu_links", encodeNuLinks(mergeNuLinks(nuLinks(), listOf(link)))) }
    }

    /** Returns whether [key] was linked. */
    @Synchronized internal fun removeNuLink(key: NovelKey): Boolean = write {
        val stored = nuLinks()
        val next = stored.filterNot { it.key == key }
        if (next.size != stored.size) setSetting("nu_links", encodeNuLinks(next))
        next.size != stored.size
    }

    /** Atomic snapshot of all backup inputs read inside one SQLite transaction so Incognito state stays consistent. */
    internal data class BackupSnapshot(
        val books: List<SavedBook>,
        val categories: List<DesktopCategory>,
        val readerSettings: DesktopReaderSettings,
        val nuBookmarks: List<JSONObject>,
        val nuLinks: List<NuLink>,
        val omissions: Int,
        val review: Boolean,
    )

    @Synchronized internal fun backupSnapshot(): BackupSnapshot {
        if (pendingPositions.isNotEmpty()) flush()
        return database.transaction {
            val selection = db.selectBackup(refresh())
            BackupSnapshot(
                books = selection.books,
                omissions = selection.omitted,
                review = selection.review,
                categories = categories(),
                readerSettings = readerSettings(),
                nuBookmarks = nuBookmarks(),
                nuLinks = nuLinks(),
            )
        }
    }

    /** Every stored novel, in or out of the library. */
    @Synchronized internal fun allBooks(): List<SavedBook> = refresh()

    /** The kept original file of an imported book, if this computer has it. */
    @Synchronized internal fun importedOriginal(key: NovelKey): Path? = originalPlace(key)?.takeIf(Files::isRegularFile)

    /**
     * Where the original of the imported book [key] is kept, whether it is here or not: a download from the
     * Book Locker goes there. Null for a book that is not keyed by its file. The name is the file's hash and
     * a format this version reads, so it never leaves the folder.
     */
    internal fun originalPlace(key: NovelKey): Path? {
        if (key.sourceId != ANDROID_LOCAL_SOURCE_ID) return null
        val book = io.grimoire.reading.sync.LocalBooks.parse(key.url) ?: return null
        return importedOriginals.resolve("${book.sha256}.${book.format.wire}")
    }

    /**
     * At startup remove partial writes and finish explicitly committed import deletions.
     * Keep every other original, including files left by [LibraryAccount.replaceLibrary].
     * Returns the number of files removed.
     */
    @Synchronized internal fun sweepOriginals(): Int {
        if (!Files.isDirectory(importedOriginals) || !database.canSweepBookFiles()) return 0
        var removed = 0
        // A crash after deleting an import’s chapters can leave its marked original.
        val deleted = db.query("SELECT id,local FROM locker_deleted WHERE local IS NOT NULL") {
            it.getString(1) to it.getString(2)
        }.toMap()
        for (folder in listOf(importedOriginals, sourceOriginals)) {
            if (!Files.isDirectory(folder)) continue
            Files.list(folder).use { files -> files.filter(Files::isRegularFile).toList() }.forEach { file ->
                val name = file.fileName.toString()
                val partial = name.startsWith(".import-") && name.endsWith(".tmp") ||
                    name.startsWith(".locker-") && (name.endsWith(".epub") || name.endsWith(".txt")) ||
                    name.startsWith(".") && name.endsWith(".part")
                val ref = if (folder == importedOriginals && deleted.isNotEmpty())
                    LocalBooks.parse("${name.substringAfterLast('.')}:sha256:${name.substringBeforeLast('.')}") else null
                val marked = ref != null && deleted[ref.novelId] == ref.sha256
                if ((partial || marked) && runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    /**
     * TXT books imported before Android's split rules (its headings and charsets) may be split differently
     * from what Android makes of the same file, and their chapters sync by number. Those imported before the
     * parser joined wrapped lines ([TxtWrapping]) hold every line break of their file. Once, before sync starts,
     * each TXT book whose original is here takes the split and the text the parser makes of it now. A chapter
     * keeps its rows (read state, reading checkpoint, the book's place) when a new chapter has its title, in
     * order; the others lose theirs. Returns how many books changed. A file that could not be read just now is
     * tried again at the next start.
     */
    internal fun resplitTxtBooks(
        /** Takes the kind of a failure, never a title or a path. */
        log: (String) -> Unit = { System.err.println("Reading a TXT book again failed ($it)") },
        open: () -> NovelKey? = { null },
        parse: (Path, String) -> ImportedBook = { file, name -> parseLocalBook(file, name) },
    ): Int {
        val (urls, splitBefore) = synchronized(this) {
            if (closed || setting(TXT_SPLIT) == TXT_SPLIT_VERSION) return 0
            if (pendingPositions.isNotEmpty()) flush()
            val list = db.query("SELECT novel_url FROM books WHERE source_id=? AND novel_url GLOB 'txt:sha256:*'", ANDROID_LOCAL_SOURCE_ID) {
                it.getString(1)
            }
            // Then the split is the parser's, and only the name of the text before the first heading may be another:
            // a download from the Book Locker takes it from the cloud's file name.
            list to (setting(TXT_SPLIT) != null)
        }
        var changed = 0
        var left = false
        for (url in urls) {
            val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
            val (title, original) = synchronized(this) {
                if (closed) return changed
                if (open() == key) {
                    left = true
                    return@synchronized null
                }
                val book = book(key)?.takeIf { it.chapters.isNotEmpty() } ?: return@synchronized null
                val file = importedOriginal(key) ?: return@synchronized null
                book.novel.title to file
            } ?: continue
            // Parse outside the library monitor so large TXT books never stall UI reads or initial state emission.
            val imported = try {
                parse(original, "$title.txt").also { require(it.novel.url == url) { "The kept file is not the one that was imported" } }
            } catch (failure: Exception) {
                log(failure.javaClass.simpleName)
                // It may be readable the next time. Anything else is wrong with the file itself.
                if (failure is IOException) left = true
                continue
            }
            val chapters = imported.chapterList()
            val named = if (splitBefore) 1 else 0
            val updated = synchronized(this) {
                if (closed) return changed
                if (open() == key) {
                    left = true
                    return@synchronized false
                }
                // Flush any position recorded while parsing outside the lock before rekeying chapter URLs.
                if (pendingPositions.isNotEmpty()) flush()
                val stored = book(key)?.takeIf { it.chapters.isNotEmpty() } ?: return@synchronized false
                if (stored.chapters.map { it.url } == chapters.map { it.url } &&
                    stored.chapters.drop(named).map { it.name } == chapters.drop(named).map { it.name }) {
                    return@synchronized write { putChangedContent(key, imported) }
                }
                // In order: each old chapter takes the next new chapter with its title.
                val moved = HashMap<String, String>()
                var next = 0
                for (old in stored.chapters) {
                    val match = (next until chapters.size).firstOrNull { chapters[it].name == old.name } ?: continue
                    moved[old.url] = chapters[match].url
                    next = match + 1
                }
                write(invalidatesPositionEligibility = true) {
                    db.rekeyBook(key, key) { moved[it] }
                    putChangedContent(key, imported)
                    book(key)?.let { db.putBook(it.copy(chapters = chapters)) }
                }
                true
            }
            if (updated) changed++
        }
        if (!left) synchronized(this) {
            if (!closed) write { setSetting(TXT_SPLIT, TXT_SPLIT_VERSION) }
        }
        return changed
    }

    /** The pages kept for the chapter at [key], or null when it has none or they are damaged: the book's file has them whole. */
    private fun storedPages(key: ChapterKey): List<NovelPage>? {
        val stored = content(key)?.takeIf { it.hasContent } ?: return null
        return runCatching { decodeChapterContent(stored.validBody()) }
            .onFailure { System.err.println("A stored chapter of an imported book is damaged (${it.javaClass.simpleName})") }.getOrNull()
    }

    /**
     * Gives each chapter of the TXT book at [key] the text its file has now, in the row it has, so that its
     * reading checkpoint stays and moves along ([moveCheckpoint]). Returns whether any was another. Callers
     * hold a transaction.
     */
    private fun putChangedContent(key: NovelKey, imported: ImportedBook): Boolean {
        var changed = false
        imported.chapterList().zip(imported.chapters).forEach { (chapter, parsed) ->
            val stored = storedPages(ChapterKey(key, chapter.url))
            if (stored?.map { it.content } == parsed.content) return@forEach
            putImportedContent(key, chapter, parsed)
            changed = true
        }
        return changed
    }

    /**
     * Re-parses already-imported EPUBs through `reading-core`'s shared [io.grimoire.reading.epub.EpubDocument]
     * text walk. Updates `contents` rows IN PLACE in one transaction per book, carries saved reading
     * places over by letter count without writing `chapter_progress`, keeps read states and synced
     * records of any chapter that disappears, and caps attempts at [MAX_EPUB_UPGRADE_ATTEMPTS] per book
     * (incrementing before parsing so interrupted runs count too).
     */
    internal fun rewrapEpubBooks(
        /** Takes the kind of a failure, never a title or a path. */
        log: (String) -> Unit = { System.err.println("Reading an EPUB again failed ($it)") },
        parse: (Path) -> ImportedBook = { parseLocalBook(it) },
        open: () -> NovelKey? = { null },
    ): Int {
        val urls = synchronized(this) {
            if (closed || setting(EPUB_TEXT) == EPUB_TEXT_VERSION) return 0
            db.query("SELECT novel_url FROM books WHERE source_id=? AND novel_url GLOB 'epub:sha256:*'", ANDROID_LOCAL_SOURCE_ID) {
                it.getString(1)
            }
        }
        var changed = 0
        var left = false
        for (url in urls) {
            val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
            val original = importedOriginal(key) ?: continue
            val attempt = synchronized(this) {
                if (closed) return changed
                if (open() == key) {
                    left = true
                    return@synchronized -1
                }
                val attempts = epubUpgradeAttempts()
                val prior = attempts[url] ?: 0
                if (prior >= MAX_EPUB_UPGRADE_ATTEMPTS) return@synchronized -2
                val next = prior + 1
                write { setEpubUpgradeAttempts(attempts + (url to next)) }
                next
            }
            if (attempt < 0) continue
            val imported = try {
                parse(original).also { require(it.novel.url == url) { "The kept file is not the one that was imported" } }
            } catch (failure: Throwable) {
                log(failure.javaClass.simpleName)
                if (failure is IllegalArgumentException) {
                    // Permanently unreadable/damaged file: exhaust remaining attempts so it is not retried.
                    synchronized(this) {
                        if (!closed) write { setEpubUpgradeAttempts(epubUpgradeAttempts() + (url to MAX_EPUB_UPGRADE_ATTEMPTS)) }
                    }
                } else if (attempt < MAX_EPUB_UPGRADE_ATTEMPTS) {
                    left = true
                }
                continue
            }
            synchronized(this) {
                if (closed) return changed
                if (open() == key) left = true
                else if (write { upgradeEpubInPlace(key, imported) }) changed++
            }
        }
        if (!left) synchronized(this) {
            if (!closed) write {
                setSetting(EPUB_TEXT, EPUB_TEXT_VERSION)
                db.execute("DELETE FROM settings WHERE name=?", EPUB_TEXT_ATTEMPTS)
            }
        }
        return changed
    }

    private fun epubUpgradeAttempts(): Map<String, Int> {
        val raw = setting(EPUB_TEXT_ATTEMPTS) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (k in obj.keySet()) {
                put(k, obj.optInt(k, 0).coerceAtLeast(0))
            }
        }
    }

    private fun setEpubUpgradeAttempts(attempts: Map<String, Int>) {
        val obj = JSONObject()
        attempts.forEach { (k, v) -> obj.put(k, v) }
        setSetting(EPUB_TEXT_ATTEMPTS, obj.toString())
    }

    /**
     * Whitespace and formatting rewrap for a re-imported book (TXT or EPUB). Leaves legacy numbered chapters
     * and non-whitespace heading differences untouched so [upgradeNumberedChapters] keeps its stored content.
     * Callers hold a transaction.
     */
    private fun rewrap(key: NovelKey, imported: ImportedBook): Boolean {
        val chapters = imported.chapterList()
        if (book(key)?.chapters?.map { it.url } != chapters.map { it.url }) return false
        var changed = false
        chapters.zip(imported.chapters).forEach { (chapter, parsed) ->
            val stored = storedPages(ChapterKey(key, chapter.url)) ?: return@forEach
            val pages = parsed.content.mapIndexed { index, content -> NovelPage(index, content) }
            if (stored.map { it.content } == parsed.content || !sameWords(stored, pages)) return@forEach
            putImportedContent(key, chapter, parsed)
            changed = true
        }
        return changed
    }

    /**
     * Updates an imported EPUB in place to [imported]'s chapters and text without writing `chapter_progress`
     * or deleting any existing rows (`reading_states`, `incognito_read_marks`, `reading_checkpoints`, `kept_places`).
     * Callers hold a transaction.
     */
    private fun upgradeEpubInPlace(key: NovelKey, imported: ImportedBook): Boolean {
        val storedBook = book(key) ?: return false
        val newChapters = imported.chapterList()
        val oldUrls = storedBook.chapters.map { it.url }
        // Only upgrade books already keyed by table-of-contents / archive path (not legacy numbered EPUBs).
        if (oldUrls.isNotEmpty() && oldUrls == oldUrls.indices.map { "${key.url}/${it + 1}" }) return false
        var changed = false
        var updatedPosition = storedBook.position
        newChapters.zip(imported.chapters).forEach { (chapter, parsed) ->
            val chapterKey = ChapterKey(key, chapter.url)
            val oldPages = storedPages(chapterKey)
            val newPages = parsed.content.mapIndexed { index, content -> NovelPage(index, content) }
            if (oldPages == null) {
                putImportedContent(key, chapter, parsed)
                changed = true
            } else if (oldPages.map { it.content } != parsed.content) {
                // An HTML-only upgrade must preserve exact paragraph and letter
                // offsets, including positions at a paragraph boundary.
                if (!sameBlocks(oldPages, newPages)) {
                    moveCheckpointByLetters(chapterKey, oldPages, newPages)
                    if (updatedPosition?.chapterUrl == chapter.url) {
                        val mapped = mapParagraphByLetters(oldPages, newPages, updatedPosition.paragraph, updatedPosition.offset)
                        updatedPosition = updatedPosition.copy(paragraph = mapped.first, offset = mapped.second)
                    }
                }
                putImportedContentInPlace(key, chapter, parsed)
                changed = true
            }
        }
        val chaptersChanged = storedBook.chapters.map { it.url to it.name } != newChapters.map { it.url to it.name }
        val positionChanged = updatedPosition != storedBook.position
        if (chaptersChanged || positionChanged) {
            db.putBook(storedBook.copy(chapters = newChapters, position = updatedPosition))
            changed = true
        }
        return changed
    }

    /** Whether the two texts differ in their formatting at most. */
    private fun sameBlocks(old: List<NovelPage>, new: List<NovelPage>): Boolean = old.size == new.size && old.indices.all { i ->
        val a = old[i].content
        val b = new[i].content
        a == b || a is PageContent.Text && b is PageContent.Text && a.text == b.text
    }

    /** Updates `contents` in place without touching `reading_checkpoints` (caller already migrated it) or `chapter_progress`. */
    private fun putImportedContentInPlace(key: NovelKey, chapter: Chapter, parsed: ImportedChapter) {
        val pages = parsed.content.mapIndexed { index, content -> NovelPage(index, content) }
        val payload = encodeChapterContent(pages)
        db.execute("""INSERT INTO contents
            (source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision,word_count)
            VALUES(?,?,?,1,?,?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
            has_content=1, content=excluded.content, content_version=excluded.content_version, digest=excluded.digest,
            revision=excluded.revision, word_count=excluded.word_count, receipt_attempt=NULL, active_attempt=NULL,
            active_owner=NULL, base_revision=NULL""", key.sourceId, key.url, chapter.url, payload.content,
            payload.version, downloadDigest(payload), UUID.randomUUID().toString(), chapterWordCount(pages))
    }

    /** Maps a saved reading checkpoint from [oldPages] to [newPages] by letter count, without touching `chapter_progress`. */
    private fun moveCheckpointByLetters(key: ChapterKey, oldPages: List<NovelPage>, newPages: List<NovelPage>) {
        val state = checkpointState(key) ?: return
        val anchor = state.anchor ?: return
        val oldPos = anchor.position as? AnchorPosition.Block ?: return
        val oldOffset = oldPos.textOffset.coerceAtLeast(0)
        val (newOrdinal, newOffset) = mapParagraphByLetters(oldPages, newPages, oldPos.ordinal, oldOffset)
        val document = CanonicalDocument.fromPages(key, newPages)
        val boundedOrdinal = newOrdinal.coerceIn(0, (newPages.size - 1).coerceAtLeast(0))
        val position = oldPos.copy(
            ordinal = boundedOrdinal,
            fingerprint = document.blockFingerprint(boundedOrdinal),
            textOffset = newOffset,
            precision = if (newOffset > 0) AnchorPrecision.TEXT_OFFSET else AnchorPrecision.BLOCK_START,
        )
        putCheckpoint(state.copy(anchor = anchor.copy(logicalRevision = document.logicalRevision, position = position)))
    }

    /** Counts letters before ([ordinal], [textOffset]) in [oldPages] and finds the matching (ordinal, charOffset) in [newPages]. */
    private fun mapParagraphByLetters(
        oldPages: List<NovelPage>,
        newPages: List<NovelPage>,
        ordinal: Int,
        textOffset: Int,
    ): Pair<Int, Int> {
        if (newPages.isEmpty()) return 0 to 0
        if (oldPages.isEmpty()) return 0 to 0
        val clampedOld = ordinal.coerceIn(0, oldPages.lastIndex)
        var letters = 0L
        for (i in 0 until clampedOld) {
            letters += when (val c = oldPages[i].content) {
                is PageContent.Text -> lettersBefore(c.text, c.text.length).toLong()
                is PageContent.Image -> TextPlaces.IMAGE.toLong()
                is PageContent.Separator -> 0L
            }
        }
        val oldBlock = oldPages[clampedOld].content
        if (oldBlock is PageContent.Text && textOffset > 0) {
            letters += lettersBefore(oldBlock.text, textOffset.coerceAtMost(oldBlock.text.length)).toLong()
        }
        val newPlaces = TextPlaces.of(newPages)
        if (newPlaces.total <= 0L || letters <= 0L) return 0 to 0
        val targetPlace = (letters.coerceAtMost(newPlaces.total - 1).toDouble() / newPlaces.total).coerceIn(0.0, 0.9999999)
        return when (val top = newPlaces.topFor(targetPlace)) {
            is TopOfPage.Text -> {
                val text = (newPages.getOrNull(top.ordinal)?.content as? PageContent.Text)?.text.orEmpty()
                val charOffset = if (top.letter > 0) offsetOfLetter(text, top.letter) else 0
                top.ordinal to charOffset
            }
            is TopOfPage.Image -> top.ordinal to 0
            TopOfPage.End -> newPages.lastIndex to 0
            TopOfPage.Start, null -> 0 to 0
        }
    }

    /**
     * The place saved in [key] is a paragraph of the text it had, by that text. When the text is about to
     * change in its white space only, the place moves to the same paragraph of the new one.
     */
    private fun moveCheckpoint(key: ChapterKey, pages: List<NovelPage>) {
        val state = checkpointState(key) ?: return
        val anchor = state.anchor ?: return
        val stored = storedPages(key) ?: return
        if (stored == pages || !sameWords(stored, pages)) return
        if (resolveReadingAnchor(anchor, CanonicalDocument.fromPages(key, stored)) !is AnchorResolution.Exact) return
        val document = CanonicalDocument.fromPages(key, pages)
        val position = when (val old = anchor.position) {
            is AnchorPosition.Block -> old.copy(fingerprint = document.blockFingerprint(old.ordinal), textOffset = 0,
                precision = AnchorPrecision.BLOCK_START)
            else -> old
        }
        putCheckpoint(state.copy(anchor = anchor.copy(logicalRevision = document.logicalRevision, position = position)))
    }

    /** Content-addressed, so a file already there is the same file. Written whole or not at all. */
    private fun keepOriginal(imported: ImportedBook) {
        keepOriginal(imported.original, imported.sha256, imported.format)
    }

    private fun keepOriginal(path: Path, hash: String, format: String, folder: Path = importedOriginals) {
        val target = folder.resolve("$hash.$format")
        if (Files.isRegularFile(target) && (path == target || Files.newInputStream(target).use(LocalBooks::sha256) == hash)) return
        Files.createDirectories(folder)
        val staging = Files.createTempFile(folder, ".import-", ".tmp")
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            java.security.DigestInputStream(Files.newInputStream(path), digest).use {
                Files.copy(it, staging, StandardCopyOption.REPLACE_EXISTING)
            }
            require(java.util.HexFormat.of().formatHex(digest.digest()) == hash) { "Book changed during import" }
            FileChannel.open(staging, StandardOpenOption.WRITE).use { it.force(true) }
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: FileAlreadyExistsException) {
                // Another import of the same file won.
            }
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    /**
     * An EPUB imported before schema 10 has numbered chapters. Importing the same file again gives
     * each chapter its table-of-contents URL, carrying its state over, when the book has one chapter
     * for each old number and each one's stored content is what the old parser made of this file.
     * Otherwise the book stays as it is. A document the spine listed twice was two chapters and is
     * one now: the first read listing keeps its rows (else the first with a reading checkpoint,
     * else the first), and the book's position, resume chapter and progress follow the document
     * from any listing. The chapter list becomes the new parse's, and a chapter the old parser
     * found empty, so no number named, gets its content. Stored content is kept, because reading
     * checkpoints point into it; where the old parser left out a heading that the new one keeps,
     * the chapter also keeps its old name, which is that heading.
     */
    private fun upgradeNumberedChapters(old: SavedBook, imported: ImportedBook) {
        val chapters = imported.chapterList()
        val urls = old.chapters.map { it.url }
        if (imported.format != "epub" || urls == chapters.map { it.url } ||
            urls != urls.indices.map { "${old.key.url}/${it + 1}" } || urls.size != imported.numbering.size) return
        val byId = imported.chapters.indices.associateBy { imported.chapters[it].id }
        val targets = imported.numbering.map { id -> id?.let(byId::get) ?: return }
        fun digest(content: List<PageContent>) =
            downloadDigest(encodeChapterContent(content.mapIndexed { page, part -> NovelPage(page, part) }))
        val oldNames = HashMap<Int, String>()
        for (number in urls.indices) {
            val stored = db.query("SELECT digest FROM contents WHERE source_id=? AND novel_url=? AND chapter_url=? AND has_content=1",
                old.key.sourceId, old.key.url, urls[number]) { it.getString(1) }.singleOrNull() ?: return
            val chapter = imported.chapters[targets[number]]
            if (stored == digest(chapter.content)) continue
            if (stored != chapter.oldContent?.let(::digest)) return
            // Shorter only by the heading its old name says.
            if (chapter.oldContent.size < chapter.content.size) oldNames[targets[number]] = old.chapters[number].name
        }
        // Of the listings of one document, the first that is read keeps its rows, else the first
        // with a reading checkpoint, else the first; the others drop theirs. A listing that was
        // only opened has a state row too, so the row alone does not count.
        val anchored = db.query("SELECT chapter_url FROM reading_checkpoints WHERE source_id=? AND novel_url=?",
            old.key.sourceId, old.key.url) { it.getString(1) }.toSet()
        val keeper = urls.indices.groupBy { targets[it] }.mapValues { (_, numbers) ->
            numbers.firstOrNull { urls[it] in old.readChapters } ?: numbers.firstOrNull { urls[it] in anchored } ?: numbers.first()
        }
        val renamed = urls.indices.associate { number ->
            urls[number] to chapters[targets[number]].url.takeIf { keeper[targets[number]] == number }
        }
        db.rekeyBook(old.key, old.key) { url -> if (url in renamed) renamed[url] else url }
        // In the order of the new parse. What the book itself points at follows the document, from whichever listing.
        fun document(url: String) = urls.indexOf(url).takeIf { it >= 0 }?.let { chapters[targets[it]].url }
        // A chapter no old number named (the old parser found it empty) gets its content now.
        val named = targets.toSet()
        chapters.indices.filter { it !in named }.forEach { insertImportedContent(old.key, chapters[it], imported.chapters[it]) }
        book(old.key)?.let { book ->
            db.putBook(book.copy(
                chapters = chapters.mapIndexed { index, chapter -> oldNames[index]?.let { chapter.copy(name = it) } ?: chapter },
                position = old.position?.let { p -> document(p.chapterUrl)?.let { p.copy(chapterUrl = it) } } ?: book.position,
                resumeChapterUrl = old.resumeChapterUrl?.let(::document) ?: book.resumeChapterUrl,
                portableProgress = old.portableProgress.mapNotNull { (url, progress) -> document(url)?.let { it to progress } }.toMap() +
                    book.portableProgress,
            ))
        }
    }

    /** The chapter URL each number named before schema 10, read again from the kept file. */
    private fun importedNumbering(key: NovelKey): List<String?>? = try {
        importedOriginal(key)?.let { parseLocalBook(it) }
            ?.takeIf { it.novel.url == key.url }
            ?.let { book -> book.numbering.map { id -> id?.let { "${key.url}/$it" } } }
    } catch (failure: Exception) {
        if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
        // Without the original spine we cannot safely place this book's numbered marks.
        System.err.println("Skipping unavailable chapter numbering (${failure.javaClass.simpleName})")
        null
    }

    @Synchronized internal fun importLocalBook(imported: ImportedBook, now: Long): SavedBook {
        // The chapters may be renamed: a reader's unsaved position names them as they are now.
        if (pendingPositions.isNotEmpty()) flush()
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, imported.novel.url)
        tapLocker(key)
        keepOriginal(imported)
        // A book that came from sync without its file gets its chapters from this one, as a download would give them.
        if (book(key) != null && !hasBookText(key)) importDownloadedBook(imported, now)
        write(invalidatesPositionEligibility = true) {
            val stored = book(key)
            if (stored != null) {
                upgradeNumberedChapters(stored, imported)
                rewrap(key, imported)
                val old = checkNotNull(book(key))
                // A book imported before the description was read takes it now.
                val novel = if (old.novel.description.isNullOrBlank()) old.novel.copy(description = imported.novel.description) else old.novel
                if (!old.favorite) {
                    val catId = returningCategory(key, old) ?: old.categoryId ?: defaultCategoryId()
                    db.putBook(old.copy(novel = novel, favorite = true, addedAt = now, categoryId = catId))
                } else if (novel != old.novel) db.putBook(old.copy(novel = novel))
                return@write
            }
            val chapters = imported.chapterList()
            val category = returningCategory(key, null) ?: defaultCategoryId()
            val book = SavedBook(key, imported.novel, chapters, favorite = true, categoryId = category, addedAt = now, lastReadAt = now)
            db.putBook(book)
            chapters.zip(imported.chapters).forEach { (chapter, parsed) -> insertImportedContent(key, chapter, parsed) }
        }
        return checkNotNull(book(key))
    }

    /**
     * Makes the imported book [imported] readable from its original, which a download from the Book Locker
     * has just put in place ([originalPlace]): its chapters are stored as at import. A book that came from
     * sync keeps its place in the library, its category, rating and overrides, and the title the other
     * device gave it; its chapters take the read state sync holds for them, and it resumes at the chapter
     * sync says another device read last, unless this computer has a place of its own. A book that is
     * gone meanwhile is stored again outside the library. A book that has its chapters already keeps them.
     */
    @Synchronized internal fun importDownloadedBook(imported: ImportedBook, now: Long, automatic: Boolean = false, validate: (Connection) -> Unit = {}): SavedBook {
        if (pendingPositions.isNotEmpty()) flush()
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, imported.novel.url)
        write(invalidatesPositionEligibility = true) {
            validate(db)
            val stored = book(key)
            if (stored != null && hasBookText(key)) return@write
            val chapters = imported.chapterList()
            val title = stored?.novel?.title?.takeIf { it.isNotBlank() && it != key.url }
            val novel = imported.novel.copy(title = title ?: imported.novel.title,
                author = imported.novel.author ?: stored?.novel?.author)
            storeBook(key, stored, novel, chapters, if (automatic) stored?.lastUpdated ?: 0 else now, automatic = automatic)
            chapters.zip(imported.chapters).forEach { (chapter, parsed) -> putImportedContent(key, chapter, parsed) }
            val book = checkNotNull(book(key))
            val resume = book.resumeChapterUrl ?: book.position?.chapterUrl ?: syncedResume(key, chapters)
            db.putBook(book.copy(resumeChapterUrl = resume, chaptersIncomplete = false))
        }
        // A crash here leaves readable chapters. A tap can recover the original.
        if (automatic) {
            val target = checkNotNull(originalPlace(key))
            Files.move(imported.original, target, StandardCopyOption.ATOMIC_MOVE)
        } else keepOriginal(imported)
        return checkNotNull(book(key))
    }

    /** The chapter of [chapters] sync says the book was read at last, on any device. Null without sync or a resume. */
    private fun syncedResume(key: NovelKey, chapters: List<Chapter>): String? {
        val novelId = ImportedBookIdentity.syncNovelId(key) ?: return null
        val held = db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='sync_resumes'") { it.getString(1) }
        if (held.isEmpty()) return null
        val chapterId = db.query("SELECT chapterId FROM sync_resumes WHERE id=?", novelId) { it.getString(1) }.firstOrNull()
            ?: return null
        return chapters.firstOrNull { ImportedBookIdentity.syncChapterId(ChapterKey(key, it.url)) == chapterId }?.url
    }

    /**
     * Stores the details of a whole-book novel opened from its source, in one step with reading what is
     * stored, so a download that finished meanwhile is never undone. A book already downloaded keeps its
     * chapters and what its EPUB gave it (title, author, cover); the source's details only fill blanks then.
     */
    @Synchronized internal fun rememberSourceBook(key: NovelKey, details: Novel): SavedBook {
        require(details.url == key.url)
        write(invalidatesPositionEligibility = true) {
            val current = book(key)
            val novel = if (current == null || current.chapters.isEmpty()) details
                else mergeNovelMetadata(details, current.novel).copy(url = key.url)
            storeBook(key, current, novel, current?.chapters.orEmpty(), current?.lastUpdated ?: System.currentTimeMillis(),
                current?.chaptersIncomplete ?: false)
        }
        return checkNotNull(book(key))
    }

    internal fun lockerStage(format: String): Path {
        Files.createDirectories(importedOriginals)
        return Files.createTempFile(importedOriginals, ".locker-", ".$format")
    }

    internal fun lockerSpace() = Files.getFileStore(importedOriginals.parent).usableSpace

    @Synchronized internal fun hasBookText(key: NovelKey) = db.query(
        "SELECT 1 FROM contents WHERE source_id=? AND novel_url=? AND has_content=1 LIMIT 1", key.sourceId, key.url,
    ) { true }.isNotEmpty()

    @Synchronized internal fun tapLocker(key: NovelKey) {
        val id = DesktopLibraryMirror.syncNovelId(key) ?: return
        write { LockerShelf.tapped(JdbcSyncSql(db), id) }
    }

    @Synchronized internal fun autoDownloadBookLocker() = setting("autoDownloadBookLocker") != "false"

    @Synchronized internal fun setAutoDownloadBookLocker(enabled: Boolean) = write {
        setSetting("autoDownloadBookLocker", enabled.toString())
    }

    @Synchronized internal fun deleteImportDownload(key: NovelKey, account: String): Boolean {
        if (LibraryAccount(JdbcSyncSql(db)).syncing() != account) return false
        val file = importedOriginal(key) ?: return false
        val ref = LocalBooks.parse(key.url) ?: return false
        val current = book(key) ?: return false
        if (db.query("SELECT fileSha256 FROM sync_novels WHERE id=?", ref.novelId) { it.getString(1) }.firstOrNull() != ref.sha256) return false
        write {
            LockerShelf.mark(JdbcSyncSql(db), key, ref.sha256)
            deleteContents(current.chapters.map { ChapterKey(key, it.url) }, deletingImport = true)
        }
        // A locked file can be retried at startup, using the committed mark.
        runCatching { Files.deleteIfExists(file) }
        return true
    }

    @Synchronized internal fun autoUploadSourceBooks() = setting("autoUploadSourceBooks") == "true"

    @Synchronized internal fun setAutoUploadSourceBooks(enabled: Boolean) = write {
        setSetting("autoUploadSourceBooks", enabled.toString())
        if (!enabled) db.execute("UPDATE novel_files SET autoUpload=0 WHERE autoUpload=1")
        Unit
    }

    /**
     * The file a source book keeps. Each book has its own, under a name nobody can guess from its content: two books
     * with the same bytes, or a file imported with them, never share what deleting one of them removes.
     */
    @Synchronized internal fun sourceOriginal(key: NovelKey): Path? =
        sourceStoredName(key)?.let(sourceOriginals::resolve)?.takeIf(Files::isRegularFile)

    private fun isStoredName(name: String) = STORED_NAME.matches(name)

    private fun sourceStoredName(key: NovelKey): String? =
        db.query("SELECT storedAs FROM novel_files WHERE source_id=? AND novel_url=?", key.sourceId, key.url) { it.getString(1) }
            .singleOrNull()?.takeIf(::isStoredName)

    /** The SHA-256 and the size of the file a source book keeps, as they were noted when it was kept. */
    @Synchronized internal fun sourceFileIdentity(key: NovelKey): Pair<String, Long>? =
        db.query("SELECT sha256, size FROM novel_files WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
            it.getString(1) to it.getLong(2)
        }.singleOrNull()

    /** Only what this library names its files is ever deleted with them. */
    private fun discardStored(name: String?) {
        if (name == null || !isStoredName(name)) return
        if (db.query("SELECT 1 FROM novel_files WHERE storedAs=? LIMIT 1", name) { true }.isEmpty()) {
            Files.deleteIfExists(sourceOriginals.resolve(name))
        }
    }

    /**
     * At a start, once the library opened and answered: a kept original no book refers to any more, which a crash
     * between writing the file and the book, or a book that went, left behind. Nothing else is touched, and nothing is
     * deleted when the rows could not be read: a file may be the only copy of an edition. Returns how many went.
     */
    @Synchronized internal fun sweepSourceOriginals(): Int {
        if (closed || !Files.isDirectory(sourceOriginals) || !database.canSweepBookFiles()) return 0
        val referenced = try {
            db.query("SELECT storedAs FROM novel_files WHERE storedAs IS NOT NULL") { it.getString(1) }.toHashSet()
        } catch (_: Exception) {
            return 0
        }
        var removed = 0
        Files.list(sourceOriginals).use { files -> files.filter(Files::isRegularFile).toList() }.forEach { file ->
            val name = file.fileName.toString()
            if (isStoredName(name) && name !in referenced && runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) removed++
        }
        return removed
    }

    @Synchronized internal fun deleteSourceDownload(key: NovelKey) {
        require(key.sourceId != ANDROID_LOCAL_SOURCE_ID)
        val stored = sourceStoredName(key)
        val current = book(key) ?: return
        require(stored != null || isWholeBook(current, null))
        write {
            LockerShelf.mark(JdbcSyncSql(db), key, sourceFileIdentity(key)?.first)
            db.execute("DELETE FROM novel_files WHERE source_id=? AND novel_url=?", key.sourceId, key.url)
            deleteContents(current.chapters.map { ChapterKey(key, it.url) })
        }
        discardStored(stored)
    }

    internal fun keepSourceEpub(key: NovelKey, path: Path, title: String, now: Long, automaticAccount: String? = null,
        automatic: Boolean = false, validate: (Connection) -> Unit = {},
    ): SavedBook? {
        val hash = Files.newInputStream(path).use(LocalBooks::sha256)
        // What the old numbers mean is said best by the file they were made of, which another edition replaces.
        if (sourceFileIdentity(key)?.first != hash) moveSourceBook(key)
        val book = readSourceBook(path, hash, key.url, title, lasting = hasLastingChapters(key))
        return storeSourceEpub(key, book.novel, book.chapters, now, path, hash, automaticAccount, book.addresses, automatic, validate)
    }

    /** Whether the chapters of the source EPUB at [key] left the numbers that earlier versions gave them. */
    @Synchronized internal fun hasLastingChapters(key: NovelKey): Boolean = !closed && savedNumbers(JdbcSyncSql(db), key) != null

    /** Where the chapters of source EPUBs went since the app started: what is on screen can still have their old addresses. */
    private val movedChapters = HashMap<ChapterKey, String?>()

    /** The address now of the chapter that was at [url] in the book at [key]: one it lists, or null. */
    @Synchronized internal fun chapterNow(key: NovelKey, url: String): String? {
        if (closed) return null
        val listed = book(key)?.chapters?.mapTo(HashSet()) { it.url } ?: return null
        var now = url
        repeat(MAX_CHAPTER_MOVES) {
            if (now in listed) return now
            now = movedChapters[ChapterKey(key, now)] ?: return SourceChapters(JdbcSyncSql(db)).chapterAt(key, url, null, null, NumberingApp.COMPUTER)?.takeIf { it in listed }
        }
        return null
    }

    /**
     * Source EPUBs with a kept file whose chapters only have the numbers of an earlier version. A file that failed
     * [MAX_SOURCE_MOVES] times is left alone: its book keeps working by its numbers.
     */
    @Synchronized internal fun numberedSourceBooks(): List<NovelKey> = if (closed) emptyList() else db.query(
        """SELECT f.source_id, f.novel_url FROM novel_files f JOIN books b USING(source_id, novel_url)
           LEFT JOIN epub_moves m ON m.storedAs = f.storedAs
           WHERE f.storedAs IS NOT NULL AND f.source_id != 0 AND COALESCE(m.attempts, 0) < $MAX_SOURCE_MOVES AND NOT EXISTS
           (SELECT 1 FROM epub_numbers n WHERE n.source_id = f.source_id AND n.novel_url = f.novel_url) ORDER BY b.rowid""",
    ) { NovelKey(it.getLong(1), it.getString(2)) }

    /** Files whose move failed since the app started: they wait for the next start. */
    private val failedMoves = HashSet<String>()

    /** A kept source EPUB at [key], read to give its chapters their lasting addresses. */
    internal class SourceMove(val key: NovelKey, val storedAs: String, val read: SourceBook)

    /**
     * Reads the kept file of the source EPUB at [key], whose chapters still have the numbers of an earlier version. Nothing
     * is locked meanwhile. An attempt counts before it is made, so also when the app is closed in the middle of it; a full
     * disk or a file that cannot be read now is none. Null when there is nothing to move, or it cannot.
     */
    internal fun readSourceMove(
        key: NovelKey,
        read: (Path, String, SavedBook) -> SourceBook = { path, hash, book -> readSourceBook(path, hash, book.key.url, book.novel.title) },
    ): SourceMove? {
        val (name, hash, book) = synchronized(this) {
            if (key !in numberedSourceBooks()) return null
            val name = sourceStoredName(key)?.takeIf { it !in failedMoves && Files.isRegularFile(sourceOriginals.resolve(it)) } ?: return null
            countSourceMove(name, 1)
            Triple(name, checkNotNull(sourceFileIdentity(key)).first, checkNotNull(book(key)))
        }
        val path = sourceOriginals.resolve(name)
        val source = try {
            if (Files.newInputStream(path).use(LocalBooks::sha256) != hash) null else read(path, hash, book)
        } catch (failure: Throwable) {
            // Only what the file itself is the reason of fails the same way each time.
            val passing = failure is java.io.IOException && failure !is java.util.zip.ZipException && failure !is java.io.EOFException
            sourceMoveFailed(name, failure, if (passing) -1 else 0)
            return null
        }
        if (source?.addresses == null) {
            sourceMoveFailed(name, null, MAX_SOURCE_MOVES)
            return null
        }
        return SourceMove(key, name, source)
    }

    /** Moves what [readSourceMove] read: with all that names a chapter, or not at all. False when it did not, also while the book is [open]. */
    @Synchronized internal fun applySourceMove(move: SourceMove, open: () -> Boolean = { false }): Boolean {
        if (closed) return false
        if (open() || sourceStoredName(move.key) != move.storedAs || hasLastingChapters(move.key)) {
            countSourceMove(move.storedAs, -1)
            return false
        }
        return try {
            if (pendingPositions.isNotEmpty()) flush()
            write(invalidatesPositionEligibility = true) {
                val current = checkNotNull(book(move.key))
                putSourceEpub(current, null, move.read.chapters, current.lastUpdated, move.read.addresses, same = true)
                db.execute("DELETE FROM epub_moves WHERE storedAs = ?", move.storedAs)
            }
            // Places are saved by the list as it is now.
            book(move.key) != null
        } catch (failure: Exception) {
            sourceMoveFailed(move.storedAs, failure, if ((failure as? java.sql.SQLException)?.errorCode == SQLITE_FULL) -1 else 0)
            false
        }
    }

    /** [readSourceMove] and [applySourceMove] at once, for a book that nothing on screen reads. */
    internal fun moveSourceBook(key: NovelKey): Boolean = readSourceMove(key)?.let { applySourceMove(it) } == true

    @Synchronized private fun sourceMoveFailed(name: String, failure: Throwable?, attempts: Int) {
        // A class name only: a message could name the file.
        System.err.println("Moving a source book failed (${failure?.javaClass?.simpleName ?: "Unreadable"})")
        failedMoves += name
        if (!closed) countSourceMove(name, attempts)
    }

    /** Forgets the attempts for files that no book has any more. */
    @Synchronized internal fun forgetSourceMoves() {
        if (closed) return
        val gone = "storedAs NOT IN (SELECT storedAs FROM novel_files WHERE storedAs IS NOT NULL)"
        if (db.query("SELECT 1 FROM epub_moves WHERE $gone") { true }.isNotEmpty()) write { db.execute("DELETE FROM epub_moves WHERE $gone") }
    }

    private fun countSourceMove(name: String, attempts: Int) {
        if (attempts == 0) return
        write {
            db.execute("INSERT INTO epub_moves VALUES (?, ?) ON CONFLICT(storedAs) DO UPDATE SET attempts = MAX(0, attempts + excluded.attempts)",
                name, attempts)
        }
    }

    /**
     * Stores the book an [io.grimoire.api.source.epub.EpubSource] delivered for [key]: its chapters, each
     * downloaded, at their [addresses], the same on Android, so read state syncs. Without those they are only numbered
     * ([readSourceBook]). [epub] is the parsed file; its title, author and language replace the stored ones when it has them, and its
     * cover is used only when the source shows none. Downloading the book again keeps each chapter's state
     * where its title, or its place in a book of the same length, says it is the same chapter. A novel from
     * another device takes what was read there as its chapters arrive. Null when [key] is not stored.
     */
    @Synchronized internal fun storeSourceEpub(
        key: NovelKey, epub: Novel, chapters: List<ImportedChapter>, now: Long,
        path: Path? = null, hash: String? = null, automaticAccount: String? = null,
        addresses: SourceAddresses? = null, automatic: Boolean = false, validate: (Connection) -> Unit = {},
    ): SavedBook? {
        require(key.sourceId != ANDROID_LOCAL_SOURCE_ID && chapters.isNotEmpty())
        if (pendingPositions.isNotEmpty()) flush()
        val current = book(key) ?: return null
        val previous = sourceStoredName(key)
        val kept = if (path != null) copyOriginal(path, requireNotNull(hash)) else null
        try {
            write(invalidatesPositionEligibility = true) {
                validate(db)
                val details = if (automatic && current.novel.title.isNotBlank() && current.novel.title != key.url)
                    epub.copy(title = current.novel.title) else epub
                putSourceEpub(current, details, chapters, if (automatic) current.lastUpdated else now, addresses,
                    same = previous != null && sourceFileIdentity(key)?.first == hash, automatic = automatic)
                if (kept != null) {
                    retainSource(key, path!!, hash!!, epub.title, automaticAccount, previous, kept)
                    // The same file fails again each time.
                    if (addresses == null) db.execute("INSERT OR REPLACE INTO epub_moves VALUES (?, ?)", kept, MAX_SOURCE_MOVES)
                }
            }
        } catch (failure: Throwable) {
            // Not referenced by any book: nothing but this call knows of it.
            if (kept != null) runCatching { Files.deleteIfExists(sourceOriginals.resolve(kept)) }
            throw failure
        }
        if (previous != null && previous != kept) discardStored(previous)
        return book(key)
    }

    /** Copies [path], which must be the file with [hash], under a name of its own in the folder of source originals. */
    private fun copyOriginal(path: Path, hash: String): String {
        Files.createDirectories(sourceOriginals)
        val name = UUID.randomUUID().toString() + ".epub"
        val target = sourceOriginals.resolve(name)
        val staging = Files.createTempFile(sourceOriginals, ".import-", ".tmp")
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            java.security.DigestInputStream(Files.newInputStream(path), digest).use {
                Files.copy(it, staging, StandardCopyOption.REPLACE_EXISTING)
            }
            require(java.util.HexFormat.of().formatHex(digest.digest()) == hash) { "Book changed during import" }
            FileChannel.open(staging, StandardOpenOption.WRITE).use { it.force(true) }
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staging)
        }
        return name
    }

    private fun retainSource(
        key: NovelKey, path: Path, hash: String, title: String, automaticAccount: String?, previous: String?, storedAs: String,
    ) {
        val id = SyncIds.novelId(key.sourceId, key.url)
        val size = Files.size(path)
        val account = automaticAccount?.takeIf {
            size in 1..LocalBooks.MAX_FILE_SIZE && autoUploadSourceBooks() && previous == null &&
                db.query("SELECT 1 FROM source_file_requests WHERE account=? AND novelId=? AND sha256=? AND settled=1",
                    it, id, hash) { true }.isEmpty()
        }
        // The same file again: what was allowed for it, and not yet sent, stays allowed.
        val kept = if (previous == null) null else db.query(
            "SELECT uploadAccount,manual,autoUpload FROM novel_files WHERE novelId=? AND sha256=?", id, hash,
        ) { Triple(it.getString(1), it.getLong(2), it.getLong(3)) }.firstOrNull()
        db.execute("""INSERT OR REPLACE INTO novel_files
            (novelId,source_id,novel_url,sha256,size,format,mediaType,fileName,autoUpload,manual,uploadAccount,storedAs)
            VALUES(?,?,?,?,?,'epub','application/epub+zip',?,?,?,?,?)""",
            id, key.sourceId, key.url, hash, size,
            LocalBooks.fileName(title + ".epub"), kept?.third ?: if (account == null) 0 else 1, kept?.second ?: 0,
            kept?.first ?: account, storedAs)
    }

    /**
     * [storeSourceEpub] for the stored book [current]. Without an [epub] its details stay as they are. [same] says that the
     * stored chapters were made of this very file. Callers hold a transaction.
     */
    private fun putSourceEpub(
        current: SavedBook, epub: Novel?, chapters: List<ImportedChapter>, now: Long, addresses: SourceAddresses? = null,
        same: Boolean = false, automatic: Boolean = false,
    ) {
        val key = current.key
        val listed = sourceEpubChapters(key.url, chapters, addresses)
        // The rows take the addresses of this file: its chapters by what they say, and a title only when it is all there is.
        val edition = SourceEdition.take(db, key, current.chapters, chapters, addresses, same)
        val stored = checkNotNull(book(key))
        // A novel from another device that had no chapters yet takes what was read there.
        storeBook(key, stored, if (epub == null) stored.novel else withEpubDetails(stored.novel, epub), listed, now, automatic = automatic)
        // A move of its own accord brings no download back that the reader deleted.
        val deleted = if (epub != null) emptySet() else db.query(
            "SELECT chapter_url FROM contents WHERE source_id = ? AND novel_url = ? AND has_content = 0", key.sourceId, key.url,
        ) { it.getString(1) }.toHashSet()
        listed.zip(chapters).forEach { (chapter, parsed) ->
            if (chapter.url in deleted) return@forEach
            if (addresses == null) putImportedContent(key, chapter, parsed) else putContentByLetters(key, chapter, parsed)
        }
        // Not the reader's marks: sync and backups never hear of them.
        for (url in edition.passed) if (url !in stored.readChapters) storeCompletion(ReadingCompletionInput.MarkRead(ChapterKey(key, url), now), incognito = true)
        edition.note(db)
        for ((old, new) in edition.moved) if (old != new) movedChapters[ChapterKey(key, old)] = new
        if (addresses != null) DesktopLibraryMirror.takeNumbered(JdbcSyncSql(db), key, automatic)
    }

    /** Stores the text of a chapter whose saved places move by the letters before them: the old and the new reader can split it apart. */
    private fun putContentByLetters(key: NovelKey, chapter: Chapter, parsed: ImportedChapter) {
        val chapterKey = ChapterKey(key, chapter.url)
        val old = storedPages(chapterKey)
        val new = parsed.content.mapIndexed { index, content -> NovelPage(index, content) }
        if (old != null && old.map { it.content } != parsed.content && !sameBlocks(old, new)) {
            moveCheckpointByLetters(chapterKey, old, new)
            db.storedBook(key)?.let { book ->
                val position = book.position?.takeIf { it.chapterUrl == chapter.url } ?: return@let
                val (paragraph, offset) = mapParagraphByLetters(old, new, position.paragraph, position.offset)
                db.putBook(book.copy(position = position.copy(paragraph = paragraph, offset = offset)))
            }
        }
        putImportedContentInPlace(key, chapter, parsed)
    }

    private fun putImportedContent(key: NovelKey, chapter: Chapter, parsed: ImportedChapter) {
        val pages = parsed.content.mapIndexed { index, content -> NovelPage(index, content) }
        moveCheckpoint(ChapterKey(key, chapter.url), pages)
        val payload = encodeChapterContent(pages)
        db.execute("""INSERT INTO contents
            (source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision,word_count)
            VALUES(?,?,?,1,?,?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
            has_content=1, content=excluded.content, content_version=excluded.content_version, digest=excluded.digest,
            revision=excluded.revision, word_count=excluded.word_count, receipt_attempt=NULL, active_attempt=NULL,
            active_owner=NULL, base_revision=NULL""", key.sourceId, key.url, chapter.url, payload.content,
            payload.version, downloadDigest(payload), UUID.randomUUID().toString(), chapterWordCount(pages))
    }

    private fun insertImportedContent(key: NovelKey, chapter: Chapter, parsed: ImportedChapter) {
        val pages = parsed.content.mapIndexed { index, content -> NovelPage(index, content) }
        val payload = encodeChapterContent(pages)
        db.execute("""INSERT INTO contents
            (source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision,word_count)
            VALUES(?,?,?,1,?,?,?,?,?)""", key.sourceId, key.url, chapter.url, payload.content,
            payload.version, downloadDigest(payload), UUID.randomUUID().toString(), chapterWordCount(pages))
    }

    /** Returns the id of the category with [name], creating it when missing. */
    @Synchronized internal fun ensureCategory(name: String, hidden: Boolean): Long {
        return write { ensureCategoryInTransaction(name, hidden) }
    }

    private fun ensureCategoryInTransaction(name: String, hidden: Boolean): Long {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Category name cannot be empty" }
        categories().firstOrNull { it.name.equals(clean, ignoreCase = true) }?.let {
            if (hidden && !it.isHidden) db.execute("UPDATE categories SET is_hidden=1 WHERE id=?", it.id)
            return it.id
        }
        val nextOrder = db.query("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM categories") { it.getInt(1) }.single()
        db.execute("INSERT INTO categories(name,sort_order,is_default,is_hidden) VALUES(?,?,0,?)",
            clean, nextOrder, if (hidden) 1 else 0)
        return db.query("SELECT last_insert_rowid()") { it.getLong(1) }.single()
    }

    /** [hasEpubs] says whether the books of a source are whole EPUB files, or null when it is not installed. */
    @Synchronized internal fun restoreBackup(contents: BackupContents, now: Long, hasEpubs: (Long) -> Boolean? = { null }): RestoredLibrary {
        if (pendingPositions.isNotEmpty()) flush()
        // Read before the transaction: an EPUB's old numbering comes from parsing its kept file. A TXT's never changed.
        val numberings = contents.novels.filter {
            it.key.sourceId == ANDROID_LOCAL_SOURCE_ID && it.key.url.startsWith("epub:") && it.namesOnlyNumberedChapters()
        }
            .associate { it.key to importedNumbering(it.key) }
        return write(invalidatesPositionEligibility = true) {
            val defaultNames = contents.categories.filter { it.isDefault && !it.isHidden }.mapTo(HashSet()) { it.name }
            val categoryIds = HashMap<String, Long>()
            fun categoryFor(name: String?, hidden: Boolean = false): Long? {
                if (name.isNullOrBlank() || name in defaultNames) return null
                val normalized = name.trim().lowercase(java.util.Locale.ROOT)
                if (hidden) return ensureCategoryInTransaction(name, true).also { categoryIds[normalized] = it }
                return categoryIds.getOrPut(normalized) { ensureCategoryInTransaction(name, false) }
            }
            contents.categories.sortedBy { it.order }.forEach { categoryFor(it.name, it.isHidden) }
            var added = 0
            var marked = 0
            val restored = contents.novels.filter { it.key.sourceId != ANDROID_LOCAL_SOURCE_ID || book(it.key) != null }
            val beforeRestore = db.query("SELECT coalesce(max(id),0) FROM sync_changes") { it.getLong(1) }.single()
            val publicMarks = hashSetOf<ChapterKey>()
            val publicPlaces = hashSetOf<ChapterKey>()
            val openings = mutableMapOf<NovelKey, String>()
            val binding = BackupBinding()
            for (backup in restored) {
                val old = book(backup.key)
                // Only the chapters of an EPUB were numbered by an app.
                val app = contents.app.takeIf { backup.isNumberedEpub(db, old, hasEpubs(backup.key.sourceId)) }
                val own = backup.withOwnNumbers(db, app)
                val entry = when {
                    backup.key.sourceId == ANDROID_LOCAL_SOURCE_ID -> backup.onImportedBook(checkNotNull(old), numberings[backup.key])
                    old != null -> db.bindBackup(own, old, now, binding).onSourceBook(db, old, app)
                    else -> db.bindBackup(own, null, now, binding)
                }
                if (old == null) added++
                val stored = mergeBackupNovel(entry, categoryFor(entry.categoryName), now, old)
                marked += restoreChapterValues(entry, stored, now)
                val resume = entry.resumeChapterUrl
                if (entry.progressFormat != BackupProgressFormat.TOP && stored.favorite && !entry.resumeAbsent &&
                    resume != null && resume == stored.resumeChapterUrl && entry.lastReadAt > (old?.lastReadAt ?: 0L) &&
                    entry.progress[resume]?.privatePlace != true && resume !in entry.incognitoRead) {
                    openings[entry.key] = resume
                }
                for (page in backup.noteNumbers(db, old, checkNotNull(book(backup.key)), app)) {
                    storeCompletion(ReadingCompletionInput.MarkRead(page, now), incognito = true)
                    putNumberedMark(JdbcSyncSql(db), page, PASSED)
                }
                entry.readChapters.mapTo(publicMarks) { ChapterKey(entry.key, it) }
                entry.progress.filterValues { !it.privatePlace && it.fraction > 0 }.keys.mapTo(publicPlaces) { ChapterKey(entry.key, it) }
            }
            if (contents.readerPreferences.isNotEmpty()) {
                val settings = readerSettings().withBackupPreferences(contents.readerPreferences)
                setSetting("reader", settings.encode())
            }
            if (contents.nuBookmarks.isNotEmpty()) {
                setSetting("nu_bookmarks", JSONArray(mergeNuBookmarks(nuBookmarks(), contents.nuBookmarks)).toString())
            }
            if (contents.nuLinks.isNotEmpty()) {
                setSetting("nu_links", encodeNuLinks(mergeNuLinks(nuLinks(), contents.nuLinks)))
            }
            // A backup from Android keys a Browse-added novel as its listing did; an older desktop copy folds into it.
            val folded = foldRespelledBooks(db)
            // Preserve the existing public import behavior. Don't synthesize a Resume or
            // publish state generated by private folding, aliasing or skipped occurrences.
            db.query("""SELECT id,source_id,novel_url,chapter_url,field,kind FROM sync_changes
                WHERE id>? AND kind IN ('chapter','resume')""", beforeRestore) { row ->
                val keep = row.getString(6) == "chapter" && row.getString(4)?.let { url ->
                    val key = ChapterKey(NovelKey(row.getLong(2), row.getString(3)), url)
                    if (row.getString(5) == DesktopLibraryMirror.PROGRESS) key in publicPlaces else key in publicMarks
                } == true
                row.getLong(1).takeUnless { keep }
            }.filterNotNull().forEach { db.execute("DELETE FROM sync_changes WHERE id=?", it) }
            // A dated public opening can fill a missing Resume. It is neither local History nor a scroll.
            for ((key, url) in openings) {
                if (key !in folded) db.execute("""INSERT INTO sync_changes(kind,field,at,source_id,novel_url,chapter_url)
                    VALUES('resume',?,?,?,?,?)""", DesktopLibraryMirror.BACKFILL, now, key.sourceId, key.url, url)
            }
            RestoredLibrary(restored.mapTo(HashSet()) { folded[it.key] ?: it.key }, added, marked, contents.novels.size - restored.size, binding.reviewed)
        }
    }

    /** Books stored under an old desktop spelling of a key another book has, each with that key ([respelledBooks]). */
    @Synchronized internal fun respelledBooks(): Map<NovelKey, NovelKey> {
        database.verifyMarker()
        return db.respelledBooks()
    }

    /**
     * Folds each book stored under a key of [pairs] into the book of the key it maps to, another spelling
     * of the same novel ([foldBook]), in one transaction. A pair whose first book is gone is skipped.
     */
    @Synchronized internal fun foldBooks(pairs: Map<NovelKey, NovelKey>) {
        database.verifyMarker()
        // Nothing to fold writes nothing: sync looks again after every write.
        val present = pairs.filterKeys { db.storedBook(it) != null }
        if (present.isEmpty()) return
        if (pendingPositions.isNotEmpty()) flush()
        write(invalidatesPositionEligibility = true) { present.forEach { (from, into) -> db.foldBook(from, into) } }
    }

    /**
     * Merges one backed-up novel with what this computer has, following Android's restore rules:
     * library membership and dates only grow, backup metadata and overrides win when present.
     * Read state is applied separately through the reading-state protocol.
     */
    @Synchronized internal fun importBackupNovel(entry: BackupNovel, categoryId: Long?, now: Long): SavedBook {
        write(invalidatesPositionEligibility = true) {
            val old = book(entry.key)
            val bound = db.bindBackup(entry, old, now)
            mergeBackupNovel(if (old == null) bound else bound.onSourceBook(db, old), categoryId, now, old)
        }
        return book(entry.key)!!
    }

    private fun restoreChapterValues(entry: BackupNovel, stored: SavedBook, now: Long): Int {
        var marked = 0
        for ((url, level) in entry.privateMarks) {
            if (url in entry.incognitoRead || url in entry.readChapters || url in stored.readChapters) continue
            val key = ChapterKey(entry.key, url)
            val prior = stateRecord(key)
            if (prior != null && prior.value.status != ReadStatus.UNKNOWN) continue
            val value = ReadingCompletionState(key, ReadStatus.UNREAD, entry.firstReadAt[url])
            db.putIncognitoReadMark(key, IncognitoReadMark(entry.firstReadAt[url].takeIf { level == 1 }))
            putStateRecord(ReadingStateRecord(UUID.randomUUID().toString(), 0, value))
        }
        for (url in entry.readChapters - (stored.readChapters - stored.incognitoRead) + (entry.incognitoRead - stored.readChapters)) {
            val key = ChapterKey(entry.key, url)
            val incognito = url !in entry.readChapters
            val mark = db.incognitoReadMark(key)
            val existing = stateRecord(key)
            // Unlisted marks are deliberately absent from SavedBook.readChapters.
            if (waitsBeside(entry.key.url, url) && existing?.value?.status == ReadStatus.READ && (mark == null || incognito)) continue
            val record = existing?.behind(mark)
                ?: ReadingStateRecord(UUID.randomUUID().toString(), 0, ReadingCompletionState(key, ReadStatus.UNKNOWN, null))
            val binding = ReadingStateBinding(key, owner, record.incarnation, record.intentRevision)
            val atMillis = entry.firstReadAt[url] ?: entry.lastReadAt.takeIf { it > 0 } ?: now
            val input = ReadingCompletionInput.MarkRead(key, atMillis)
            val command = ReadingStateCommand(UUID.randomUUID().toString(), binding, input, null, 0)
            val transition = decideReadingState(command, record, null, true, false)
            if (mark != null) {
                putStateRecord(record)
                db.dropIncognitoReadMark(key)
            } else if (incognito) {
                // privateMark == 1: only the read mark is private; a pre-existing firstReadAt stays public.
                // privateMark == 2 (or legacy): both the read mark and firstReadAt are private.
                val priorFirstReadAt = if (entry.privateMarks[url] == 1) {
                    record.value.firstReadAt ?: entry.firstReadAt[url]
                } else {
                    record.value.firstReadAt
                }
                db.putIncognitoReadMark(key, IncognitoReadMark(priorFirstReadAt))
            }
            putStateRecord(checkNotNull(transition.record) { "Could not restore chapter read state" })
            marked++
        }
        return marked
    }

    private fun retryChapterImports(book: SavedBook) {
        val pending = db.pendingImports(book)
        if (pending.isEmpty()) return
        val before = db.query("SELECT coalesce(max(id),0) FROM sync_changes") { it.getLong(1) }.single()
        // An explicit action since import has precedence over a delayed offer. What was here before it merges as
        // in any restore. Compared before the first offer is applied, which changes the values itself.
        val stored = book(book.key) ?: return
        val untouched = pending.filter { offer ->
            db.localReading(stored, offer.entry.chapters.single().url).let { it == null || it == offer.local }
        }.mapTo(hashSetOf()) { it.id }
        for ((id, entry, at) in pending) {
            val current = book(book.key) ?: return
            if (id in untouched) {
                val merged = mergeBackupNovel(entry, null, at, current)
                restoreChapterValues(entry, merged, at)
            }
            db.removeRecovery(book.key, id)
        }
        db.execute("DELETE FROM sync_changes WHERE id>? AND kind IN ('chapter','resume')", before)
    }

    /** An old Android place is only a fallback, even when the file has a newer opening time. */
    private fun BackupNovel.availableProgress(old: SavedBook?): Map<String, PortableChapterProgress> {
        if (progressFormat == BackupProgressFormat.TOP || progress.isEmpty()) return progress
        val occupied = old?.portableProgress.orEmpty().keys.toMutableSet()
        old?.position?.chapterUrl?.let(occupied::add)
        for (table in listOf("opened_history", "chapter_progress")) {
            occupied += db.query("SELECT chapter_url FROM $table WHERE source_id=? AND novel_url=?",
                key.sourceId, key.url) { it.getString(1) }
        }
        DesktopLibraryMirror.syncNovelId(key)?.let { id ->
            occupied += db.query("SELECT chapterUrl FROM sync_chapter_states WHERE novelId=? AND progress IS NOT NULL",
                id) { it.getString(1) }
        }
        occupied += db.query("SELECT chapter_url,state FROM reading_checkpoints WHERE source_id=? AND novel_url=?",
            key.sourceId, key.url) { row ->
            row.getString(1).takeIf { it in progress && decodeReadingCheckpoint(row.getString(2)).anchor != null }
        }.filterNotNull()
        return progress - occupied
    }

    private fun mergeBackupNovel(entry: BackupNovel, categoryId: Long?, now: Long, old: SavedBook?): SavedBook {
        val key = entry.key
        val novel = if (old == null) entry.novel else mergeNovelMetadata(old.novel, entry.novel).copy(url = key.url)
        val known = old?.chapters?.mapTo(HashSet()) { it.url }.orEmpty()
        // Numbers of the phone are the list only while there is nothing better.
        val waiting = old?.chapters.orEmpty().filter { chapterPlaceOf(it.url) != null }
            .takeIf { it.isNotEmpty() && entry.chapters.any { c -> chapterPlaceOf(c.url) == null } }.orEmpty()
        for (chapter in waiting) db.execute(
            "INSERT OR IGNORE INTO source_chapter_identities (source_id, novel_url, chapter_url, titles, listed) VALUES (?, ?, ?, ?, 0)",
            key.sourceId, key.url, chapter.url, joinTitles(listOf(chapter.name)),
        )
        val chapters = old?.chapters.orEmpty() - waiting.toSet() + entry.chapters.filter { it.url !in known }
        val favorite = entry.favorite || old?.favorite == true
        val incomingResume = if (entry.resumeAbsent) null else entry.resumeChapterUrl?.takeIf { url ->
            chapters.any { it.url == url && !it.locked } && entry.progress[url]?.privatePlace != true
        } ?: readingOrder(chapters).lastOrNull {
            !it.locked && it.url in entry.progress && entry.progress[it.url]?.privatePlace != true &&
                it.url !in entry.readChapters && it.url !in entry.incognitoRead
        }?.url
        val localResume = (old?.resumeChapterUrl ?: old?.position?.chapterUrl)?.takeIf { url ->
            url !in old?.restricted.orEmpty() && chapters.any { it.url == url && !it.locked }
        }
        val incomingIsNewer = !entry.resumeAbsent && (old == null || entry.lastReadAt > old.lastReadAt)
        val resume = if (incomingIsNewer) incomingResume ?: localResume
            else localResume ?: incomingResume
        val incomingProgress = entry.availableProgress(old)
        val progress = old?.portableProgress.orEmpty().toMutableMap()
        var position = old?.position
        fun mergedPrivatePlace(local: PortableChapterProgress?, incoming: PortableChapterProgress): Boolean = when {
            local == null -> incoming.privatePlace
            incoming.fraction > local.fraction -> incoming.privatePlace
            local.fraction > incoming.fraction -> local.privatePlace
            else -> local.privatePlace && incoming.privatePlace
        }
        incomingProgress.forEach { (url, incoming) ->
            val local = progress[url]
            val legacy = position?.takeIf { it.chapterUrl == url }
            val isPrivate = mergedPrivatePlace(local, incoming)
            if (url == incomingResume && incomingIsNewer && !incoming.privatePlace && local?.privatePlace != true && url !in entry.readChapters) {
                progress[url] = incoming.withCompletionAtLeast(local?.fraction ?: 0.0).copy(privatePlace = isPrivate)
                val cleared = db.execute("DELETE FROM reading_checkpoints WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    key.sourceId, key.url, url) > 0
                // Keep the legacy position readable by older Desktop versions. When this build
                // opens the chapter, it maps the Android coordinates against the actual body.
                if (position == null || legacy != null || cleared) {
                    val pages = old?.takeIf { url in it.downloaded && it.chapters.any { c -> c.url == url && !c.locked } }
                        ?.let { downloaded(ChapterKey(key, url)) }
                    val paragraph = pages?.let { incoming.toDesktopViewport(it)?.index }
                        ?: incoming.index?.takeIf { incoming.fraction > 0 }?.let { (it - 1).coerceAtLeast(0) }
                    position = ReadPosition(url, paragraph ?: legacy?.paragraph ?: 0, 0, portableFallback = true)
                }
            } else {
                progress[url] = when {
                    local != null -> local.withCompletionAtLeast(incoming.fraction).copy(privatePlace = isPrivate)
                    legacy != null -> PortableChapterProgress(incoming.fraction, null, null, privatePlace = incoming.privatePlace)
                    else -> incoming
                }
            }
        }
        val existingHidden = old?.categoryId?.let(::categoryIsHidden) == true
        val accountHidden = BookChoices.hidden(JdbcSyncSql(db), key, missing = old == null, restoring = true)
        val targetCategory = when {
            categoryId?.let(::categoryIsHidden) == true -> categoryId
            existingHidden -> old?.categoryId
            else -> accountHidden ?: categoryId ?: old?.categoryId
        }
        val merged = SavedBook(
            key = key,
            novel = novel,
            chapters = chapters,
            favorite = favorite,
            position = position,
            resumeChapterUrl = resume,
            resumeOpenedAt = if (incomingIsNewer) entry.lastReadAt.takeIf { it > 0L } else old?.resumeOpenedAt,
            resumeServiceAt = if (incomingIsNewer) null else old?.resumeServiceAt,
            resumeAdopted = if (incomingIsNewer) false else (old?.resumeAdopted ?: false),
            categoryId = targetCategory,
            lastReadAt = if (entry.resumeAbsent) old?.lastReadAt ?: 0L else maxOf(entry.lastReadAt, old?.lastReadAt ?: 0L),
            lastUpdated = maxOf(entry.lastUpdated, old?.lastUpdated ?: 0L),
            addedAt = old?.addedAt?.takeIf { it > 0 } ?: if (favorite) now else 0L,
            userRating = entry.userRating ?: old?.userRating,
            readerTextAlign = entry.readerTextAlign.takeIf { it != ReaderTextAlign.AUTO }
                ?: old?.readerTextAlign ?: ReaderTextAlign.AUTO,
            chapterSortOrder = entry.chapterSortOrder,
            overrides = entry.overrides.over(old?.overrides ?: NovelOverrides()),
            // A novel this computer already fetched keeps its full list.
            chaptersIncomplete = old == null || old.chapters.isEmpty() || old.chaptersIncomplete,
            // Android's restore merge: a setting on either side stays on.
            alerts = entry.alerts or (old?.alerts ?: NewChapterAlerts()),
            readChapters = old?.readChapters.orEmpty(),
            portableProgress = progress,
        )
        db.putBook(merged)
        incomingProgress.forEach { (url, incoming) ->
            // Restore follows the backup's privacy flags regardless of the current Incognito toggle, and never
            // promotes a further local Incognito place into chapter_progress.
            if (!incoming.privatePlace && url !in entry.readChapters && url !in entry.incognitoRead) {
                normalizeProgressFraction(incoming.fraction)?.takeIf { it > 0.0 }?.let { fraction ->
                    val chKey = ChapterKey(key, url)
                    val currentSynced = chapterProgressInTransaction(chKey) ?: 0.0
                    if (fraction > currentSynced) writeSyncedChapterProgress(chKey, fraction, forceSync = true)
                }
            }
        }
        return merged
    }

    @Synchronized fun favorite(key: NovelKey, value: Boolean): SavedBook = updateMembership(key, value) ?: error("Novel is no longer stored")

    @Synchronized internal fun historyRecording(): Boolean {
        database.verifyMarker()
        // Fresh installs start with history recording on (Incognito off) unless explicitly turned off ("0").
        return db.query("SELECT value FROM settings WHERE name='record_opened_history'") { it.getString(1) }.singleOrNull() != "0"
    }

    @Synchronized internal fun setHistoryRecording(enabled: Boolean) {
        write {
            db.execute("INSERT INTO settings VALUES('record_opened_history',?) ON CONFLICT(name) DO UPDATE SET value=excluded.value",
                if (enabled) "1" else "0")
            if (enabled) SyncedHistory.catchUp(JdbcSyncSql(db))
        }
    }

    /** Unknown or missing values fall back to the defaults, so a newer build's choice never blocks startup. */
    @Synchronized fun appearance(): DesktopAppearance {
        database.verifyMarker()
        val values = db.query("SELECT name, value FROM settings WHERE name IN ('theme_mode','color_theme')") {
            it.getString(1) to it.getString(2)
        }.toMap()
        return DesktopAppearance(
            ThemeMode.entries.firstOrNull { it.name == values["theme_mode"] } ?: ThemeMode.SYSTEM,
            ColorTheme.entries.firstOrNull { it.name == values["color_theme"] } ?: ColorTheme.DEFAULT,
        )
    }

    @Synchronized fun setAppearance(appearance: DesktopAppearance) {
        write {
            setSetting("theme_mode", appearance.themeMode.name)
            setSetting("color_theme", appearance.colorTheme.name)
        }
    }

    @Synchronized fun setThemeMode(themeMode: ThemeMode) = write { setSetting("theme_mode", themeMode.name) }

    @Synchronized fun setColorTheme(colorTheme: ColorTheme) = write { setSetting("color_theme", colorTheme.name) }

    private fun setSetting(name: String, value: String) {
        db.execute("INSERT INTO settings VALUES(?,?) ON CONFLICT(name) DO UPDATE SET value=excluded.value", name, value)
    }

    @Synchronized fun readerSettings(): DesktopReaderSettings {
        database.verifyMarker()
        return decodeReaderSettings(db.query("SELECT value FROM settings WHERE name='reader'") { it.getString(1) }.singleOrNull())
    }

    @Synchronized fun setReaderSettings(settings: DesktopReaderSettings) {
        write {
            setSetting("reader", settings.normalized().encode())
        }
    }

    @Synchronized internal fun openedHistory(): List<DesktopHistoryEntry> {
        database.verifyMarker()
        val local = db.query("""SELECT id,source_id,novel_url,chapter_url,novel_title,chapter_title,opened_at
            FROM opened_history ORDER BY opened_at DESC,id DESC""") { row ->
            DesktopHistoryEntry(row.getLong(1),
                DesktopOpenedChapter(ChapterKey(NovelKey(row.getLong(2), row.getString(3)), row.getString(4)),
                    row.getString(5), row.getString(6)), row.getLong(7))
        }
        // The numbers come from the books already in memory; writing clears that copy, so it is read again when empty.
        val books = positionBooks.ifEmpty { refresh(); positionBooks }
        val entries = SyncedHistory.merge(db, local, books)
        val numbers = entries.groupBy({ it.chapter.key.novel }, { it.chapter.key.url }).flatMap { (novel, urls) ->
            val wanted = urls.toHashSet()
            books[novel]?.chapters.orEmpty().filter { it.url in wanted && it.chapterNumber >= 0f }
                .map { ChapterKey(novel, it.url) to it.chapterNumber }
        }.toMap()
        return entries.map { it.copy(chapterNumber = numbers[it.chapter.key]) }
    }

    @Synchronized internal fun recordOpenedChapter(snapshot: DesktopOpenedChapter, openedAtMillis: Long) {
        val key = snapshot.key
        val knownRead = snapshot.knownRead?.let { if (it) 1 else 0 }
        write {
            db.execute("""INSERT INTO opened_history(source_id,novel_url,chapter_url,novel_title,chapter_title,opened_at,known_read)
                VALUES(?,?,?,?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
                novel_title=excluded.novel_title, chapter_title=excluded.chapter_title, opened_at=excluded.opened_at,
                known_read=excluded.known_read""",
                key.novel.sourceId, key.novel.url, key.url, snapshot.novelTitle, snapshot.chapterTitle, openedAtMillis, knownRead)
        }
    }

    /** Clear only what the user could see, including a local entry covered by a remote one. */
    @Synchronized internal fun visibleHistoryIds(entries: List<DesktopHistoryEntry>): List<Long> {
        val covered = entries.filter { it.id < 0 }.mapTo(HashSet()) { it.chapter.key }
        if (covered.isEmpty()) return entries.map { it.id }
        val underneath = db.query("SELECT id,source_id,novel_url,chapter_url FROM opened_history") { row ->
            row.getLong(1).takeIf { ChapterKey(NovelKey(row.getLong(2), row.getString(3)), row.getString(4)) in covered }
        }
        return entries.map { it.id } + underneath.filterNotNull()
    }

    @Synchronized internal fun deleteOpenedHistory(ids: List<Long>) = write {
        ids.forEach { id ->
            if (id < 0) db.execute("UPDATE sync_history SET dismissed=1 WHERE id=?", -id)
            else db.execute("DELETE FROM opened_history WHERE id=?", id)
        }
    }

    @Synchronized internal fun clearOpenedHistory() {
        write {
            db.execute("DELETE FROM opened_history")
            db.execute("UPDATE sync_history SET dismissed=1")
        }
    }

    /** Navigation selects a chapter without inventing a position or altering a delayed checkpoint. */
    @Synchronized internal fun selectResumeChapter(key: ChapterKey): SavedBook = write {
        require(eligibility(key) == null) { "Chapter is unavailable or locked" }
        val current = requireNotNull(book(key.novel))
        val now = System.currentTimeMillis()
        val updated = current.copy(resumeChapterUrl = key.url, lastReadAt = now, resumeOpenedAt = now, resumeAdopted = false, resumeServiceAt = null)
        db.putBook(updated)
        requireNotNull(book(key.novel))
    }
    @Synchronized internal fun updateMembership(key: NovelKey, value: Boolean): SavedBook? {
        write {
            val current = book(key) ?: return@write
            storeMembership(current, value)
        }
        return book(key)
    }

    /** Takes [keys] out of the library, all or none. What each novel has here stays, for [restoreToLibrary] or a later add. */
    @Synchronized internal fun removeFromLibrary(keys: Collection<NovelKey>) = setMemberships(keys, false)

    /** Puts [keys] back as they were when [removeFromLibrary] took them: one with no shelf gets no default one. */
    @Synchronized internal fun restoreToLibrary(keys: Collection<NovelKey>, validate: () -> Unit = {}) =
        setMemberships(keys, true, validate)

    private fun setMemberships(keys: Collection<NovelKey>, favorite: Boolean, validate: () -> Unit = {}) {
        write {
            for (key in keys.distinct()) storeMembership(checkNotNull(book(key)) { "Novel is no longer stored" }, favorite, undo = true)
            validate()
        }
        keys.forEach(::book)
    }

    private fun defaultCategoryId(): Long? =
        db.query("SELECT id FROM categories WHERE is_default=1 AND is_hidden=0 ORDER BY sort_order ASC, id ASC LIMIT 1") {
            it.getLong(1)
        }.singleOrNull()

    private fun returningCategory(key: NovelKey, old: SavedBook?): Long? =
        if (old?.favorite == true || old?.categoryId?.let(::categoryIsHidden) == true) null
        else BookChoices.hidden(JdbcSyncSql(db), key, missing = old == null)

    private fun storeMembership(book: SavedBook, favorite: Boolean, undo: Boolean = false) {
        val sql = JdbcSyncSql(db)
        val key = book.key
        if (book.favorite && !favorite) {
            DesktopLibraryMirror.rememberRemoval(sql, key)
            OutsideLibrary.left(sql, key)
        }
        if (favorite && !book.favorite) OutsideLibrary.entered(sql, key, firstTime = book.addedAt == 0L)
        val returning = favorite && !book.favorite && DesktopLibraryMirror.returning(sql, key)
        val addedAt = if (favorite && !undo && book.addedAt == 0L) System.currentTimeMillis() else book.addedAt
        val categoryId = if (!favorite) book.categoryId else returningCategory(key, book) ?: book.categoryId
            ?: defaultCategoryId().takeUnless { undo || returning }
        db.putBook(book.copy(favorite = favorite, addedAt = addedAt, categoryId = categoryId))
        if (returning) DesktopLibraryMirror.noteMovedOutside(sql, key)
        if (returning) DesktopLibraryMirror.restoreMembership(sql, key, pendingPositions[key]?.let { ChapterKey(key, it.chapterUrl) })
    }

    @Synchronized internal fun updateBookMetadata(key: NovelKey, transform: (SavedBook) -> SavedBook): SavedBook? {
        write {
            val current = book(key) ?: return@write
            val updated = transform(current)
            db.putBook(updated)
        }
        return book(key)
    }

    @Synchronized fun categories(): List<DesktopCategory> {
        database.verifyMarker()
        return db.query("SELECT id,name,sort_order,is_default,is_hidden FROM categories ORDER BY sort_order ASC, id ASC") { r ->
            DesktopCategory(r.getLong(1), r.getString(2), r.getInt(3), r.getInt(4) == 1, r.getInt(5) == 1)
        }
    }

    private fun categoryIsHidden(id: Long): Boolean =
        db.query("SELECT is_hidden FROM categories WHERE id=?", id) { it.getInt(1) == 1 }.singleOrNull() == true

    @Synchronized internal fun hiddenCategoryIds(): Set<Long> =
        if (closed) emptySet() else db.query("SELECT id FROM categories WHERE is_hidden=1") { it.getLong(1) }.toHashSet()

    @Synchronized internal fun hiddenBookKeys(): Set<NovelKey> {
        if (closed) return emptySet()
        return db.query("""SELECT source_id,novel_url FROM books
            JOIN categories ON categories.id=books.category_id WHERE categories.is_hidden=1""") {
            NovelKey(it.getLong(1), it.getString(2))
        }.toHashSet()
    }

    /** Browse and file previews can precede the first cache write. */
    @Synchronized internal fun requiresUnlock(key: NovelKey): Boolean {
        if (closed) return false
        val favorite = db.query("SELECT favorite FROM books WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
            it.getInt(1) == 1
        }.firstOrNull()
        if (isHiddenBook(key)) return true
        if (favorite == true) return false
        return try {
            BookChoices.hidden(JdbcSyncSql(db), key, missing = favorite == null) != null
        } catch (_: BookChoices.Pending) {
            true
        }
    }

    @Synchronized internal fun isHiddenBook(key: NovelKey): Boolean {
        if (closed) return false
        return db.query("""SELECT 1 FROM books JOIN categories ON categories.id=books.category_id
            WHERE categories.is_hidden=1 AND source_id=? AND novel_url=?""", key.sourceId, key.url) { true }.isNotEmpty()
    }

    /** The PIN's hash as [HiddenShelfLock] keeps it ([LocalPin]), or null for none. Only [HiddenShelfLock] writes it. */
    @Synchronized internal fun hiddenShelfPin(): String? = setting(HiddenShelfLock.PIN)

    @Synchronized fun createCategory(name: String): List<DesktopCategory> {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Category name cannot be empty" }
        write {
            requireUniqueCategoryName(clean, except = null)
            val nextOrder = db.query("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM categories") { it.getInt(1) }.single()
            db.execute("INSERT INTO categories(name,sort_order,is_default,is_hidden) VALUES(?,?,0,0)", clean, nextOrder)
        }
        return categories()
    }

    @Synchronized fun renameCategory(id: Long, name: String): List<DesktopCategory> {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Category name cannot be empty" }
        write {
            requireUniqueCategoryName(clean, except = id)
            db.execute("UPDATE categories SET name=? WHERE id=?", clean, id)
        }
        return categories()
    }

    /**
     * The user cannot make two categories with one name, hidden ones included, ignoring case. The
     * database allows it (SQL9): sync can bring a same-named category from another device, and both
     * are kept, as on Android.
     */
    private fun requireUniqueCategoryName(name: String, except: Long?) {
        val taken = categories().any { it.id != except && it.name.equals(name, ignoreCase = true) }
        require(!taken) { "A category named \"$name\" already exists" }
    }

    @Synchronized fun deleteCategory(id: Long): List<DesktopCategory> {
        write {
            db.execute("DELETE FROM categories WHERE id=?", id)
            // Detach books that belonged to the deleted category.
            db.execute("UPDATE books SET category_id=NULL WHERE category_id=?", id)
        }
        return categories()
    }

    @Synchronized fun setCategoryHidden(id: Long, hidden: Boolean): List<DesktopCategory> {
        write {
            if (hidden) {
                db.execute("UPDATE categories SET is_hidden=1, is_default=0 WHERE id=?", id)
            } else {
                db.execute("UPDATE categories SET is_hidden=0 WHERE id=?", id)
            }
        }
        return categories()
    }

    @Synchronized fun setDefaultCategory(id: Long?): List<DesktopCategory> {
        write {
            if (id != null) {
                require(!categoryIsHidden(id)) { "A hidden category cannot be the default category" }
            }
            db.execute("UPDATE categories SET is_default=0")
            if (id != null) {
                db.execute("UPDATE categories SET is_default=1 WHERE id=? AND is_hidden=0", id)
            }
        }
        return categories()
    }

    @Synchronized fun reorderCategories(orderedIds: List<Long>): List<DesktopCategory> {
        write {
            val all = categories()
            val byId = all.associateBy { it.id }
            val reordered = orderedIds.distinct().mapNotNull { byId[it] }
            if (reordered.isEmpty()) return@write
            val movingIds = reordered.mapTo(HashSet()) { it.id }
            // Keep omitted (e.g. locked hidden) categories in their original slot positions.
            val iter = reordered.iterator()
            val merged = all.map { existing ->
                if (existing.id in movingIds) iter.next() else existing
            }
            merged.forEachIndexed { index, category ->
                db.execute("UPDATE categories SET sort_order=? WHERE id=?", index, category.id)
            }
        }
        return categories()
    }

    @Synchronized fun updateBooksCategory(keys: List<NovelKey>, categoryId: Long?) {
        if (keys.isEmpty()) return
        write {
            keys.distinct().forEach { key ->
                db.execute("UPDATE books SET category_id=? WHERE source_id=? AND novel_url=?", categoryId, key.sourceId, key.url)
            }
        }
    }

    @Synchronized internal fun savedCopy(key: NovelKey, id: Long): List<NovelPage> =
        db.query("""SELECT b.content,b.content_version FROM chapter_holds h JOIN chapter_holds b ON b.id=h.body_id
            WHERE h.source_id=? AND h.novel_url=? AND h.id=? AND b.kind='body'""", key.sourceId, key.url, id) {
            decodeChapterContent(StoredChapterContent(it.getString(1), it.getInt(2)))
        }.single()

    @Synchronized internal fun deleteRecovery(key: NovelKey, id: Long) = write { db.removeRecovery(key, id) }

    @Synchronized internal fun recoveryBytes(key: NovelKey) = db.query("""SELECT coalesce(sum(length(cast(content AS BLOB))),0)
        FROM chapter_holds h WHERE source_id=? AND novel_url=? AND kind='body' AND NOT EXISTS
        (SELECT 1 FROM contents c WHERE c.source_id=h.source_id AND c.novel_url=h.novel_url AND c.has_content=1
        AND c.content_version=h.content_version AND c.content=h.content)""", key.sourceId, key.url) { it.getLong(1) }.single()

    @Synchronized private fun rawIllustrationContents(): List<StoredChapterContent> {
        if (closed) return emptyList()
        database.verifyMarker()
        return db.query(
            "SELECT content, content_version FROM contents WHERE has_content=1 AND content IS NOT NULL AND content LIKE '%image%' " +
                "UNION ALL SELECT content,content_version FROM chapter_holds WHERE kind='body' AND content LIKE '%image%'",
        ) { r ->
            StoredChapterContent(r.getString(1), r.getInt(2))
        }
    }

    @Synchronized private fun rawIllustrationContents(keys: Collection<ChapterKey>): List<StoredChapterContent> =
        keys.flatMap { key ->
            db.query("""SELECT content, content_version FROM contents WHERE has_content=1 AND content LIKE '%image%'
                AND source_id=? AND novel_url=? AND chapter_url=?""", key.novel.sourceId, key.novel.url, key.url) { r ->
                StoredChapterContent(r.getString(1), r.getInt(2))
            }
        }

    /** Returns image URLs referenced by downloaded chapters so cache clearing never breaks offline illustrations. */
    internal fun protectedIllustrationUrls(): Set<String> = illustrationUrls(rawIllustrationContents())

    /** Image URLs the saved text of [keys] refers to. */
    internal fun illustrationUrls(keys: Collection<ChapterKey>): Set<String> = illustrationUrls(rawIllustrationContents(keys))

    private fun illustrationUrls(rows: List<StoredChapterContent>): Set<String> {
        val urls = HashSet<String>()
        for (stored in rows) {
            runCatching { decodeChapterContent(stored) }.getOrNull()?.forEach { page ->
                val url = (page.content as? PageContent.Image)?.url
                if (!url.isNullOrBlank() && !url.startsWith("data:image/")) {
                    urls += url
                }
            }
        }
        return urls
    }

    @Synchronized fun downloaded(key: ChapterKey): List<NovelPage>? = readSavedContent(key)?.let(::decodeChapterContent)
    @Synchronized internal fun readSavedContent(key: ChapterKey): StoredChapterContent? = readSnapshot(key)?.content
    @Synchronized internal fun readSnapshot(key: ChapterKey): SavedChapterSnapshot? {
        val book = book(key.novel) ?: return null
        val row = content(key) ?: return null
        if (!row.hasContent) return null
        require(key.url !in book.restricted && book.chapters.any { it.url == key.url && !it.locked }) { "Chapter is unavailable or locked" }
        return SavedChapterSnapshot(row.validBody(), row.revision)
    }

    /** Inspect an existing generation without creating one, even for an absent chapter. */
    @Synchronized internal fun readPrivate(key: ChapterKey): ObservedSavedChapter {
        val snapshot = readSnapshot(key)
        val observation = content(key)?.let { row ->
            ChapterStorageObservation(key, owner, row.revision,
                if (row.hasContent) ChapterContentPresence.SAVED else ChapterContentPresence.ABSENT)
        }
        return ObservedSavedChapter(snapshot, observation)
    }

    @Synchronized internal fun bindPublic(key: ChapterKey, previous: ChapterStorageObservation?): ChapterStorageObservation? {
        if (closed || eligibility(key) != null || (if (previous == null) content(key) != null else !observationCurrent(previous))) return null
        return previous ?: readObserved(key).observation
    }

    @Synchronized internal fun completeIfCurrent(input: ReadingCompletionInput, observation: ChapterStorageObservation): Boolean {
        if (closed || input.key != observation.key || !observationCurrent(observation)) return false
        write { storeCompletion(input) }
        return true
    }

    /** Seed only protocol identity; the body, receipt, legacy position and membership stay untouched. */
    @Synchronized internal fun readObserved(key: ChapterKey, beforeCommit: () -> Unit = {}): ObservedSavedChapter = write(beforeCommit) {
        val saved = readSnapshot(key)
        if (eligibility(key) != null) return@write ObservedSavedChapter(saved, null)
        val row = content(key) ?: run {
            db.execute("INSERT INTO contents(source_id,novel_url,chapter_url,revision) VALUES(?,?,?,?)",
                key.novel.sourceId, key.novel.url, key.url, UUID.randomUUID().toString())
            requireNotNull(content(key))
        }
        ObservedSavedChapter(saved, ChapterStorageObservation(key, owner, row.revision,
            if (row.hasContent) ChapterContentPresence.SAVED else ChapterContentPresence.ABSENT))
    }

    @Synchronized internal fun isObservationCurrent(observation: ChapterStorageObservation, beforeCommit: () -> Unit = {}): Boolean {
        if (closed) return false
        return write(beforeCommit) { observationCurrent(observation) }
    }

    private fun observationCurrent(observation: ChapterStorageObservation): Boolean {
        if (observation.scope != owner || eligibility(observation.key) != null) return false
        return content(observation.key)?.let { row ->
            row.revision == observation.generation && row.hasContent == (observation.presence == ChapterContentPresence.SAVED)
        } == true
    }

    @Synchronized internal fun registerReadingSession(observation: ChapterStorageObservation, document: CanonicalDocument,
        beforeCommit: () -> Unit): ReadingSession? {
        if (closed) return null
        return write(beforeCommit) {
            if (!canRegisterReadingSession(observation, document) || !observationCurrent(observation)) return@write null
            val previous = checkpointState(observation.key)
            val session = ReadingSession(UUID.randomUUID().toString(), observation, document, previous?.anchor)
            putCheckpoint(ReadingCheckpointState(session.binding, anchor = previous?.anchor))
            session
        }
    }

    @Synchronized internal fun commitReadingCheckpoint(command: CheckpointCommand, beforeCommit: () -> Unit): CheckpointCommit {
        if (closed) return CheckpointCommit.NotApplied(CheckpointRejection.STALE)
        return write(beforeCommit) {
            val result = decideCheckpoint(command, checkpointState(command.session.observation.key),
                observationCurrent(command.session.observation))
            if (result is CheckpointCommit.Committed && !result.replayed) {
                putCheckpoint(ReadingCheckpointState(command.session.binding, command.sequence, command.anchor))
            }
            result
        }
    }

    @Synchronized internal fun readReadingCheckpoint(key: ChapterKey): ReadingAnchor? {
        database.verifyMarker()
        if (eligibility(key) != null) return null
        return checkpointState(key)?.anchor
    }

    private fun checkpointState(key: ChapterKey): ReadingCheckpointState? = db.query(
        "SELECT state FROM reading_checkpoints WHERE source_id=? AND novel_url=? AND chapter_url=?",
        key.novel.sourceId, key.novel.url, key.url) { decodeReadingCheckpoint(it.getString(1)) }.singleOrNull()?.also {
            require(it.binding.observation.key == key) { "Checkpoint identity mismatch" }
        }

    private fun putCheckpoint(state: ReadingCheckpointState) {
        val key = state.binding.observation.key
        db.execute("""INSERT INTO reading_checkpoints VALUES(?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url)
            DO UPDATE SET state=excluded.state""", key.novel.sourceId, key.novel.url, key.url, encodeReadingCheckpoint(state))
    }

    private fun hasReadingStateChapter(key: ChapterKey) = book(key.novel)?.chapters?.any { it.url == key.url } == true
    private fun stateRecord(key: ChapterKey) = db.query("SELECT state FROM reading_states WHERE source_id=? AND novel_url=? AND chapter_url=?",
        key.novel.sourceId, key.novel.url, key.url) { decodeReadingStateRecord(it.getString(1)) }.singleOrNull()?.also {
        require(it.value.key == key) { "Reading state identity mismatch" }
    }
    private fun putStateRecord(record: ReadingStateRecord) {
        val key = record.value.key
        db.execute("INSERT INTO reading_states VALUES(?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET state=excluded.state",
            key.novel.sourceId, key.novel.url, key.url, encodeReadingStateRecord(record))
    }
    @Synchronized internal fun prepareReadingState(key: ChapterKey, beforeCommit: () -> Unit): PreparedReadingState? {
        if (closed) return null
        return write(beforeCommit) {
            if (!hasReadingStateChapter(key)) null else prepareStateRecord(key)
        }
    }

    /** Callers hold a transaction and know that the chapter exists. */
    private fun prepareStateRecord(key: ChapterKey): PreparedReadingState {
        val r = stateRecord(key) ?: ReadingStateRecord(UUID.randomUUID().toString(), 0, ReadingCompletionState(key, ReadStatus.UNKNOWN, null)).also {
            db.execute("DELETE FROM reading_state_receipts WHERE source_id=? AND novel_url=? AND chapter_url=?", key.novel.sourceId, key.novel.url, key.url)
            putStateRecord(it)
        }
        return PreparedReadingState(ReadingStateBinding(key, owner, r.incarnation, r.intentRevision), r.value)
    }

    /**
     * Marks many chapters read or unread in one transaction: all of them, or none. Each chapter takes the steps
     * of a single explicit command, so reading state and what sync notes are the same as for one at a time.
     * A chapter its novel does not list is skipped.
     *
     * [asked] are the chapters the command was about, also those that were as asked already: a mark another
     * device made before now and sends later does not undo it.
     */
    @Synchronized internal fun markChapters(chapters: Collection<ChapterKey>, read: Boolean, now: Long,
        asked: Collection<ChapterKey> = chapters, tap: ChapterMarkTap? = null,
        onMirrorWritten: () -> Unit = {}, beforeCommit: () -> Unit = {}) {
        if (closed || chapters.isEmpty() && asked.isEmpty()) return
        val request = tap ?: markTap((asked + chapters).map { it.novel }, now)
        val requested = asked
        val changes = chapters
        // Make a pending scroll part of the decision, so a later autosave cannot undo the reset.
        if (!read && asked.any { it.novel in pendingPositions }) flush()
        write(beforeCommit) {
            val targets = (requested + changes).distinct().groupBy { it.novel }.flatMap { (key, candidates) ->
                book(key)?.let { db.targets(request, it, candidates, read) }.orEmpty()
            }.toHashSet()
            val asked = requested.filter { it in targets }
            val chapters = changes.filter { it in targets }
            // The reader's own word ends a doubt, also where nothing changes by it. Nobody heard of that mark before.
            for (key in asked) {
                val said = db.query("SELECT app FROM numbered_marks WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    key.novel.sourceId, key.novel.url, key.url) { it.getString(1) }.singleOrNull() ?: continue
                db.execute("DELETE FROM numbered_marks WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    key.novel.sourceId, key.novel.url, key.url)
                if (said == DOUBTED && (key.url in request.books.getValue(key.novel).readChapters) == read) {
                    DesktopLibraryMirror.noteMarkedAgain(JdbcSyncSql(db), key)
                }
            }
            val captured = mutableSetOf<NovelKey>()
            var collectedWritten = false
            val before = db.query("SELECT COALESCE(MAX(id),0) FROM sync_changes") { it.getLong(1) }.single()
            if (db.query("SELECT 1 FROM sync_state") { true }.isNotEmpty()) asked.groupBy { it.novel }.forEach { (novel, keys) ->
                val original = request.books.getValue(novel)
                if (book(novel)?.favorite != true) {
                    db.rememberAbsent(request, novel, keys, read)
                    return@forEach
                }
                if (db.queueMarks(original, keys, read, request, syncAnchor, sourceName, alreadyWritten = collectedWritten, onMirrorWritten = {
                    collectedWritten = true
                    onMirrorWritten()
                })) {
                    captured += novel
                    return@forEach
                }
                val listed = original.chapters.mapTo(HashSet()) { it.url }
                keys.filter { it.url in listed }.forEach { key ->
                    db.execute("INSERT OR REPLACE INTO sync_read_requests VALUES(?,?,?,?,?)",
                        novel.sourceId, novel.url, key.url, if (read) 1 else 0, now)
                }
            }
            // One that is read since incognito only is not as asked to sync, though it looks so here.
            val hidden = if (read) asked.filter { db.incognitoReadMark(it) != null } else emptyList()
            // Mirror collection before queuing marks may have populated synced read state on a newly listed chapter
            // that looked unchanged before collection; apply the explicit command to those chapters too.
            val syncedMismatch = if (!collectedWritten) emptyList() else asked.groupBy { it.novel }.flatMap { (novel, keys) ->
                val live = book(novel) ?: return@flatMap emptyList()
                keys.filter { (it.url in live.readChapters) != read }
            }
            val askedSet = asked.toHashSet()
            (chapters + hidden + syncedMismatch).distinct().groupBy { it.novel }.forEach { (novel, keys) ->
                val stored = book(novel) ?: return@forEach
                val listed = stored.chapters.mapTo(HashSet()) { it.url }
                var updatedProgress = stored.portableProgress
                keys.filter { it.url in listed }.forEach { key ->
                    storeCompletion(if (read) ReadingCompletionInput.MarkRead(key, now) else ReadingCompletionInput.MarkUnread(key))
                    var currentPlace = chapterProgressInTransaction(key)
                    val portable = updatedProgress[key.url]
                    val atUnfinishedEnd = read && (
                        (currentPlace != null && currentPlace >= TextPlaces.UNFINISHED_END - 1e-6 && currentPlace < 1.0) ||
                            (portable != null && portable.fraction >= TextPlaces.UNFINISHED_END - 1e-6 && portable.fraction < 1.0)
                        )
                    if (atUnfinishedEnd) {
                        val recording = key in askedSet
                        if (recording) {
                            db.execute(
                                "INSERT OR REPLACE INTO chapter_progress(source_id, novel_url, chapter_url, fraction) VALUES(?,?,?,?)",
                                novel.sourceId, novel.url, key.url, 1.0,
                            )
                            currentPlace = 1.0
                        }
                        if (portable != null) {
                            updatedProgress = updatedProgress + (key.url to portable.copy(fraction = 1.0, privatePlace = !recording))
                        }
                    }
                    reconcileKeptPlaceInTransaction(key, place = currentPlace, read = read, now = now)
                }
                if (updatedProgress !== stored.portableProgress) {
                    db.putBook(stored.copy(portableProgress = updatedProgress))
                }
            }
            // Whether the book is begun is asked next.
            if (!read) endPassed(JdbcSyncSql(db))
            if (!read) asked.groupBy { it.novel }.forEach { (key, targets) ->
                val book = book(key) ?: return@forEach
                val urls = targets.mapTo(HashSet()) { it.url }
                if (book.readChapters.isNotEmpty() || book.chapters.none { it.url in urls }) return@forEach
                val all = book.chapters.all { it.url in urls }
                val sql = JdbcSyncSql(db)
                if (!DesktopLibraryMirror.canRestartUnread(sql, key, now, book.resumeOpenedAt ?: book.lastReadAt)) return@forEach
                val resume = book.resumeChapterUrl ?: book.position?.chapterUrl
                val includesResume = resume != null && resume in urls
                if (all) {
                    // A deliberate restart may have no changed flags or fractions to notify peers.
                    if (key !in captured && includesResume) DesktopLibraryMirror.noteUnreadRestart(sql, ChapterKey(key, resume!!), now)
                    // A completed fraction is effectively zero after marking unread.
                    val beside = db.query("SELECT chapter_url FROM chapter_progress WHERE source_id=? AND novel_url=? AND fraction<>0", key.sourceId, key.url) {
                        it.getString(1)
                    }.partition { it !in urls && waitsBeside(key.url, it) }
                    if (beside.first.isEmpty()) db.execute("UPDATE chapter_progress SET fraction=0 WHERE source_id=? AND novel_url=? AND fraction<>0", key.sourceId, key.url)
                    else for (url in beside.second) db.execute("UPDATE chapter_progress SET fraction=0 WHERE source_id=? AND novel_url=? AND chapter_url=?",
                        key.sourceId, key.url, url)
                    db.query("SELECT state FROM reading_checkpoints WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
                        decodeReadingCheckpoint(it.getString(1))
                    }.filter { it.anchor != null }.forEach { putCheckpoint(it.copy(sequence = 0, anchor = null)) }
                    db.execute("DELETE FROM kept_places WHERE source_id=? AND novel_url=?", key.sourceId, key.url)
                    db.execute("DELETE FROM sync_held_places WHERE source_id=? AND novel_url=?", key.sourceId, key.url)
                }
                val resetResume = all || includesResume
                db.putBook(if (!resetResume) book else book.copy(
                    resumeChapterUrl = null, resumeOpenedAt = null, resumeAdopted = false, resumeServiceAt = null, position = null,
                    unreadResetAt = if (resume != null) now else book.unreadResetAt,
                    portableProgress = if (all) book.beside().let { beside -> book.portableProgress.filterKeys { it in beside } } else book.portableProgress,
                ))
            }
            // Only the read triggers from this command are redundant. Preserve separate progress and label notes.
            for (key in captured) db.execute("""DELETE FROM sync_changes WHERE id>? AND source_id=? AND novel_url=?
                AND kind='chapter' AND field='read'""", before, key.sourceId, key.url)
        }
    }

    /** One explicit read or unread mark. Callers hold a transaction and know that the chapter exists. */
    private fun storeCompletion(input: ReadingCompletionInput, incognito: Boolean = false) {
        val binding = prepareStateRecord(input.key).binding
        applyReadingState(ReadingStateCommand(UUID.randomUUID().toString(), binding, input, null, 0), stateRecord(input.key), incognito)
    }

    /**
     * Stores [move]'s new copy with what it takes over from the current one, and removes that one from the library when
     * asked: all of it, or nothing. What the new copy already had stays where the current one has nothing to give.
     */
    @Synchronized internal fun migrateBook(move: BookMigration, now: Long): SavedBook {
        require(move.from != move.to && move.novel.url == move.to.url)
        flush() // Where reading stopped may still wait to be saved.
        val previous = move.file?.let { sourceStoredName(move.to) }
        val kept = move.file?.let { copyOriginal(it.path, it.hash) }
        try { write(invalidatesPositionEligibility = true) {
            val from = requireNotNull(book(move.from)) { "Novel is no longer stored" }
            val present = book(move.to)
            if (move.file == null) {
                val plan = db.protectedListing(move.to, present, move.chapters) { present?.let(::chaptersInUse).orEmpty() }
                require(plan !is ChapterRefreshPlan.Keep) { "Target chapters changed" }
                if (plan is ChapterRefreshPlan.Apply) storeBook(move.to, book(move.to)?.let { moveChapters(it, plan.moved) },
                    move.novel, move.chapters.distinctBy { it.url }, now)
            }
            else {
                storeBook(move.to, present, move.novel, present?.chapters.orEmpty(), now)
                putSourceEpub(requireNotNull(book(move.to)), move.file.epub, move.file.chapters, now, move.file.addresses,
                    same = previous != null && sourceFileIdentity(move.to)?.first == move.file.hash)
                retainSource(move.to, move.file.path, move.file.hash, move.file.epub.title, move.file.account, previous, kept!!)
            }
            val stored = requireNotNull(book(move.to))
            val urls = move.chapters.mapTo(HashSet()) { it.url }
            val matches = if (move.carryProgress) move.chapterMatches.filter { (a, b) ->
                b in urls && a !in from.withheld && b !in stored.withheld
            } else emptyMap()
            // A hidden novel's new copy stays hidden: the default shelf would show it.
            val shelf = if (move.carryShelf || !stored.favorite && move.from in hiddenBookKeys()) from.categoryId else null
            var next = stored.copy(
                categoryId = shelf ?: stored.categoryId,
                portableProgress = stored.portableProgress + matches.mapNotNull { (old, new) ->
                    // The item index counts the old copy's paragraphs; how far through the chapter holds in both.
                    val progress = from.portableProgress[old]?.copy(index = null, offset = null) ?: return@mapNotNull null
                    if (progress.fraction > (stored.portableProgress[new]?.fraction ?: 0.0)) new to progress else null
                },
            )
            if (move.carryProgress) {
                val carriedResume = from.takeIf { it.isStarted() }?.resumeChapter()?.let { matches[it.url] }
                next = next.copy(
                    lastReadAt = maxOf(from.lastReadAt, stored.lastReadAt),
                    resumeChapterUrl = carriedResume ?: stored.resumeChapterUrl,
                    resumeOpenedAt = if (carriedResume != null) {
                        from.resumeOpenedAt ?: from.lastReadAt.takeIf { it > 0L }
                    } else stored.resumeOpenedAt,
                    resumeServiceAt = if (carriedResume != null) from.resumeServiceAt else stored.resumeServiceAt,
                    resumeAdopted = if (carriedResume != null) from.resumeAdopted else stored.resumeAdopted,
                )
            }
            if (move.carryDetails) {
                next = next.copy(
                    userRating = from.userRating ?: stored.userRating,
                    alerts = from.alerts or stored.alerts,
                    readerTextAlign = from.readerTextAlign.takeIf { it != ReaderTextAlign.AUTO } ?: stored.readerTextAlign,
                    chapterSortOrder = from.chapterSortOrder,
                    overrides = from.overrides.over(stored.overrides),
                )
            }
            storeMembership(next, true)
            for ((old, new) in matches) {
                val key = ChapterKey(move.to, new)
                // Only what sync may see: reading done in incognito has no row here.
                chapterProgress(ChapterKey(move.from, old))?.let { fraction ->
                    if (fraction > (chapterProgress(key) ?: 0.0)) writeSyncedChapterProgress(key, fraction)
                }
                // Read in incognito only, it is so in the new copy too, unless that one is read already.
                val incognito = old in from.incognitoRead
                if (old in from.readChapters && (new !in stored.readChapters || new in stored.incognitoRead && !incognito)) {
                    val readAt = stateRecord(ChapterKey(move.from, old))?.value?.firstReadAt ?: now
                    storeCompletion(ReadingCompletionInput.MarkRead(key, readAt), incognito)
                }
            }
            val links = nuLinks()
            links.firstOrNull { it.key == move.from }?.takeIf { links.none { link -> link.key == move.to } }?.let { link ->
                setSetting("nu_links", encodeNuLinks(mergeNuLinks(links, listOf(link.copy(key = move.to, pkg = move.targetPackage)))))
            }
            if (move.removeOriginal) storeMembership(from, false)
        } } catch (failure: Throwable) {
            if (kept != null) runCatching { Files.deleteIfExists(sourceOriginals.resolve(kept)) }
            throw failure
        }
        if (previous != null && previous != kept) discardStored(previous)
        return requireNotNull(book(move.to))
    }
    @Synchronized internal fun registerStateWriter(binding: ReadingStateBinding, content: ChapterStorageObservation, document: CanonicalDocument,
        kind: ReadingStateWriterKind, beforeCommit: () -> Unit): ReadingStateSession? {
        if (closed) return null
        return write(beforeCommit) {
            if (!hasReadingStateChapter(binding.key)) return@write null
            val r = stateRecord(binding.key) ?: return@write null
            if (binding.scope != owner || binding.incarnation != r.incarnation || binding.intentRevision != r.intentRevision ||
                content.key != binding.key || !canRegisterReadingSession(content, document) || !observationCurrent(content)) return@write null
            ReadingStateSession(UUID.randomUUID().toString(), binding, content, document, kind).also { putStateRecord(bindReadingStateWriter(r, it)) }
        }
    }
    @Synchronized internal fun retireStateWriter(session: ReadingStateSession, beforeCommit: () -> Unit): Boolean {
        if (closed) return false
        return write(beforeCommit) {
            if (!hasReadingStateChapter(session.binding.key)) return@write false
            val next = retireReadingStateWriter(stateRecord(session.binding.key), session, session.binding.scope == owner)
                ?: return@write false
            putStateRecord(next); true
        }
    }
    /** With [incognito], a chapter that [command] finishes is read on this computer only. */
    @Synchronized internal fun commitReadingState(command: ReadingStateCommand, incognito: Boolean = false, beforeCommit: () -> Unit): ReadingStateCommit {
        if (closed) return ReadingStateCommit.NotApplied(ReadingStateRejection.STALE)
        return write(beforeCommit) {
            val key = command.binding.key
            applyReadingState(command, if (hasReadingStateChapter(key)) stateRecord(key) else null, incognito)
        }
    }

    /**
     * Decides [command] against the stored record [r] and writes the result with its receipt. Callers hold a transaction.
     *
     * A chapter that becomes read by an [incognito] command gets a mark that keeps it from sync
     * ([CREATE_INCOGNITO_READ_MARKS]). Any other command on a chapter with a mark finds it as sync knows it, and
     * its result is an ordinary change.
     */
    private fun applyReadingState(command: ReadingStateCommand, r: ReadingStateRecord?, incognito: Boolean): ReadingStateCommit {
        val key = command.binding.key
        val mark = if (incognito) null else db.incognitoReadMark(key)
        val known = r?.behind(mark)
        val receipt = if (r?.incarnation == command.binding.incarnation) db.query(
            "SELECT receipt FROM reading_state_receipts WHERE source_id=? AND novel_url=? AND chapter_url=? AND command_id=?",
            key.novel.sourceId, key.novel.url, key.url, command.id) { decodeReadingStateReceipt(it.getString(1)) }.singleOrNull() else null
        val transition = decideReadingState(command, known, receipt, command.binding.scope == owner,
            command.session?.let { observationCurrent(it.content) } ?: false)
        transition.record?.let { raw ->
            // An already-read chapter without a first-read timestamp must not leak an Incognito timestamp to sync.
            val next = if (incognito && r?.value?.status == ReadStatus.READ && r.value.firstReadAt == null && raw.value.firstReadAt != null) {
                raw.copy(value = raw.value.copy(firstReadAt = null))
            } else raw
            if (mark != null) {
                putStateRecord(checkNotNull(known))
                db.dropIncognitoReadMark(key)
            } else if (incognito && next.value.status == ReadStatus.READ && r?.value?.status != ReadStatus.READ) {
                db.putIncognitoReadMark(key, IncognitoReadMark(r?.value?.firstReadAt))
            }
            putStateRecord(next)
            if (!incognito) {
                reconcileKeptPlaceInTransaction(
                    key,
                    place = chapterProgressInTransaction(key),
                    read = next.value.status == ReadStatus.READ,
                    now = System.currentTimeMillis(),
                )
            }
            db.execute("INSERT INTO reading_state_receipts VALUES(?,?,?,?,?)", key.novel.sourceId, key.novel.url, key.url,
                command.id, encodeReadingStateReceipt(requireNotNull(transition.receipt)))
        }
        return transition.result
    }
    @Synchronized internal fun readReadingState(key: ChapterKey): ReadingCompletionState? {
        database.verifyMarker()
        return if (hasReadingStateChapter(key)) stateRecord(key)?.value ?: ReadingCompletionState(key, ReadStatus.UNKNOWN, null) else null
    }

    @Synchronized internal fun enqueueDownloads(requests: Map<NovelKey, List<String>>, addToLibrary: Boolean = false) = write {
        for ((key, urls) in requests) {
            if (key.sourceId == ANDROID_LOCAL_SOURCE_ID) continue
            val book = book(key) ?: continue
            val byUrl = book.chapters.associateBy { it.url }
            val title = book.effectiveNovel().title
            for (url in urls.distinct()) {
                val chapter = byUrl[url] ?: continue
                if (chapter.locked || url in book.restricted || url in book.downloaded) continue
                db.execute("""INSERT INTO download_queue(source_id,novel_url,chapter_url,book_title,chapter_title,add_to_library)
                    VALUES(?,?,?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
                    status='QUEUED', error=NULL, book_title=excluded.book_title, chapter_title=excluded.chapter_title,
                    add_to_library=MAX(download_queue.add_to_library,excluded.add_to_library)""",
                    key.sourceId, key.url, url, title, chapter.name, if (addToLibrary) 1 else 0)
            }
        }
    }

    @Synchronized internal fun hasQueuedDownloads(sourceId: Long): Boolean =
        !closed && db.query("SELECT 1 FROM download_queue WHERE source_id=? AND status='QUEUED' LIMIT 1", sourceId) { true }.isNotEmpty()

    @Synchronized internal fun isQueued(id: Long): Boolean =
        !closed && db.query("SELECT 1 FROM download_queue WHERE id=? AND status='QUEUED'", id) { true }.isNotEmpty()

    @Synchronized internal fun enqueueEpub(key: NovelKey) = write {
        val title = checkNotNull(book(key)).effectiveNovel().title
        db.execute("""INSERT INTO download_queue(source_id,novel_url,chapter_url,book_title,chapter_title,add_to_library)
            VALUES(?,?,?,?,?,0) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
            status='QUEUED', error=NULL, book_title=excluded.book_title""",
            key.sourceId, key.url, SOURCE_EPUB, title, SOURCE_EPUB)
    }

    /** Called inside the file replacement transaction. A cancelled or replaced entry cannot publish a late file. */
    internal fun finishEpub(entry: QueuedDownload) {
        check(queuedSaveMembership(entry.id, entry.key) != null)
        db.execute("DELETE FROM download_queue WHERE id=?", entry.id)
        clearCompletedQueue()
    }

    @Synchronized internal fun setDownloadsPaused(paused: Boolean) = write {
        setSetting("download_queue_paused", paused.toString())
    }

    /** The next runnable entry in queue order, skipping [exclude]: the entries already downloading. */
    @Synchronized internal fun nextDownload(
        sources: Set<Long>, includeHidden: Boolean, exclude: Set<Long> = emptySet(),
    ): QueuedDownload? {
        if (closed || sources.isEmpty() || downloadsPaused()) return null
        database.verifyMarker()
        val inScope = if (includeHidden) "" else "AND $publicDownload"
        val skip = if (exclude.isEmpty()) "" else "AND q.id NOT IN (${exclude.joinToString(",") { "?" }})"
        val args = arrayOf<Any>(*sources.toTypedArray(), *exclude.toTypedArray())
        return db.query("""SELECT $downloadColumns FROM $orderedQueue WHERE q.status='QUEUED'
            AND q.source_id IN (${sources.joinToString(",") { "?" }}) $skip $inScope ORDER BY $downloadOrder LIMIT 1""",
            *args, read = ::readQueuedDownload).singleOrNull()
    }

    @Synchronized internal fun downloadConcurrency(): Int =
        setting("download_concurrency")?.toIntOrNull()?.coerceIn(DOWNLOAD_CONCURRENCY_RANGE) ?: DOWNLOAD_CONCURRENCY_RANGE.first

    @Synchronized internal fun setDownloadConcurrency(count: Int) = write {
        setSetting("download_concurrency", count.coerceIn(DOWNLOAD_CONCURRENCY_RANGE).toString())
    }

    @Synchronized internal fun downloadQueue(
        page: Int, activeId: Long?, includeHidden: Boolean, runnableSources: Set<Long> = emptySet(),
    ): DownloadQueueSnapshot = downloadQueue(page, listOfNotNull(activeId), includeHidden, runnableSources)

    @Synchronized internal fun downloadQueue(
        page: Int, activeIds: List<Long>, includeHidden: Boolean, runnableSources: Set<Long> = emptySet(),
    ): DownloadQueueSnapshot {
        if (closed) return DownloadQueueSnapshot()
        database.verifyMarker()
        val where = if (includeHidden) "1=1" else publicDownload
        val counts = db.query("SELECT q.status,COUNT(*) FROM download_queue q WHERE $where GROUP BY q.status") {
            QueuedDownloadStatus.valueOf(it.getString(1)) to it.getInt(2)
        }.toMap()
        val queued = counts[QueuedDownloadStatus.QUEUED] ?: 0
        val failed = counts[QueuedDownloadStatus.FAILED] ?: 0
        val pages = ((queued + failed - 1) / DOWNLOAD_QUEUE_PAGE_SIZE + 1).coerceAtLeast(1)
        val currentPage = page.coerceIn(0, pages - 1)
        val items = db.query("""SELECT $downloadColumns FROM $orderedQueue WHERE $where AND q.status<>'SAVED'
            ORDER BY (q.status='FAILED') DESC,$downloadOrder LIMIT ? OFFSET ?""",
            DOWNLOAD_QUEUE_PAGE_SIZE, currentPage * DOWNLOAD_QUEUE_PAGE_SIZE, read = ::readQueuedDownload)
        // Visible entries still queued, in the worker's claim order.
        val actives = if (activeIds.isEmpty()) emptyList() else {
            val found = db.query("""SELECT $downloadColumns FROM download_queue q
                WHERE $where AND q.status='QUEUED' AND q.id IN (${activeIds.joinToString(",") { "?" }})""",
                *activeIds.toTypedArray(), read = ::readQueuedDownload).associateBy { it.id }
            activeIds.mapNotNull { found[it] }
        }
        val runnable = if (queued == 0 || runnableSources.isEmpty()) 0 else {
            val ids = runnableSources.toTypedArray()
            db.query("""SELECT COUNT(*) FROM download_queue q WHERE $where AND q.status='QUEUED'
                AND q.source_id IN (${ids.joinToString(",") { "?" }})""", *ids) { it.getInt(1) }.single()
        }
        val activeFromUnloadedSources = actives.count { it.key.novel.sourceId !in runnableSources }
        return DownloadQueueSnapshot(downloadsPaused(), queued, failed,
            counts[QueuedDownloadStatus.SAVED] ?: 0, currentPage, pages, items,
            runnable + activeFromUnloadedSources, actives)
    }

    @Synchronized internal fun bookDownloadStatuses(key: NovelKey): Map<String, QueuedDownloadStatus> {
        if (closed) return emptyMap()
        database.verifyMarker()
        return db.query(
            "SELECT chapter_url,status FROM download_queue WHERE source_id=? AND novel_url=? AND status<>'SAVED'",
            key.sourceId, key.url,
        ) { it.getString(1) to QueuedDownloadStatus.valueOf(it.getString(2)) }.toMap()
    }

    /** Novels of a source holding a saved, waiting or failed chapter, in the order they were added. */
    @Synchronized internal fun novelsWithDownloads(includeHidden: Boolean): List<NovelKey> {
        if (closed) return emptyList()
        database.verifyMarker()
        val hidden = if (includeHidden) emptySet() else hiddenBookKeys()
        return db.query("""SELECT b.source_id,b.novel_url FROM books b WHERE b.source_id<>? AND
            (EXISTS(SELECT 1 FROM contents c WHERE c.source_id=b.source_id AND c.novel_url=b.novel_url AND c.has_content=1) OR
            EXISTS(SELECT 1 FROM download_queue q WHERE q.source_id=b.source_id AND q.novel_url=b.novel_url AND q.status<>'SAVED'))
            ORDER BY b.rowid""", ANDROID_LOCAL_SOURCE_ID) { NovelKey(it.getLong(1), it.getString(2)) }.filterNot { it in hidden }
    }

    /** What the queue holds of each novel, counted without reading its rows. */
    @Synchronized internal fun queuedNovels(): Map<NovelKey, QueuedNovel> {
        if (closed) return emptyMap()
        return db.query("""SELECT q.source_id,q.novel_url,SUM(q.status='QUEUED'),SUM(q.status='FAILED'),
            SUM(EXISTS(SELECT 1 FROM contents c WHERE c.source_id=q.source_id AND c.novel_url=q.novel_url
                AND c.chapter_url=q.chapter_url AND c.has_content=1)),
            MIN(CASE WHEN q.status='QUEUED' THEN IFNULL(m.place-(1<<40),q.id) END)
            FROM $orderedQueue WHERE q.status<>'SAVED' GROUP BY q.source_id,q.novel_url""") {
            NovelKey(it.getLong(1), it.getString(2)) to
                QueuedNovel(it.getInt(3), it.getInt(4), it.getInt(5), it.getLong(6).takeUnless { _ -> it.wasNull() })
        }.toMap()
    }

    /** The waiting, running and failed entries of one novel, in the order they download. */
    @Synchronized internal fun novelQueue(key: NovelKey): List<QueuedDownload> {
        if (closed) return emptyList()
        return db.query("""SELECT $downloadColumns FROM $orderedQueue
            WHERE q.source_id=? AND q.novel_url=? AND q.status<>'SAVED' ORDER BY $downloadOrder""",
            key.sourceId, key.url, read = ::readQueuedDownload)
    }

    /** The waiting, running and failed entries [targets] cover, in the order they download. */
    @Synchronized internal fun queuedDownloads(targets: List<DownloadTarget>, includeHidden: Boolean): List<QueuedDownload> {
        if (closed) return emptyList()
        database.verifyMarker()
        val where = if (includeHidden) "1=1" else publicDownload
        return db.query("""SELECT $downloadColumns FROM $orderedQueue
            WHERE $where AND q.status<>'SAVED' ORDER BY $downloadOrder""", read = ::readQueuedDownload)
            .filter { entry -> targets.any { entry.key in it } }
    }

    @Synchronized internal fun retryDownload(id: Long, includeHidden: Boolean): Int = retryDownloads(listOf(id), includeHidden)

    @Synchronized internal fun retryDownloads(ids: List<Long>, includeHidden: Boolean): Int = write {
        val where = if (includeHidden) "1=1" else publicDownload
        db.execute("""UPDATE download_queue AS q SET status='QUEUED',error=NULL
            WHERE $where AND id IN (SELECT value FROM json_each(?)) AND status='FAILED'""", JSONArray(ids).toString())
    }

    /** Puts a waiting entry ahead of every other one. False when it is not waiting, or is on a locked shelf. */
    @Synchronized internal fun moveDownloadToTop(id: Long, includeHidden: Boolean): Boolean =
        moveDownloadsToTop(listOf(id), includeHidden) == 1

    /** Puts the waiting entries among [ids] ahead of every other one, in the order given. Returns how many moved. */
    @Synchronized internal fun moveDownloadsToTop(ids: List<Long>, includeHidden: Boolean): Int = write {
        val where = if (includeHidden) "1=1" else publicDownload
        val waiting = db.query("""SELECT q.id FROM download_queue q WHERE $where AND q.status='QUEUED'
            AND q.id IN (SELECT value FROM json_each(?))""", JSONArray(ids).toString()) { it.getLong(1) }.toSet()
        val first = ids.distinct().filter { it in waiting }
        if (first.isEmpty()) return@write 0
        // Entries that have left the queue are dropped here; their ids are never used again.
        val moved = db.query("""SELECT j.value FROM settings s, json_each(s.value) j
            WHERE s.name='$DOWNLOADS_FIRST' AND j.value IN (SELECT id FROM download_queue) ORDER BY j.key""") { it.getLong(1) }
        setSetting(DOWNLOADS_FIRST, JSONArray(first + (moved - waiting)).toString())
        first.size
    }

    @Synchronized internal fun cancelDownload(id: Long, includeHidden: Boolean): Boolean =
        cancelDownloads(listOf(id), includeHidden) == 1

    @Synchronized internal fun cancelDownloads(ids: List<Long>, includeHidden: Boolean): Int = write {
        val where = if (includeHidden) "1=1" else publicDownload
        val removed = db.execute("""DELETE FROM download_queue AS q
            WHERE $where AND id IN (SELECT value FROM json_each(?)) AND status<>'SAVED'""", JSONArray(ids).toString())
        clearCompletedQueue()
        removed
    }

    @Synchronized internal fun retryAllFailedDownloads(includeHidden: Boolean): Int = write {
        val where = if (includeHidden) "1=1" else publicDownload
        db.execute("UPDATE download_queue AS q SET status='QUEUED',error=NULL WHERE $where AND status='FAILED'")
    }

    @Synchronized internal fun clearFailedDownloads(includeHidden: Boolean): Int = write {
        val where = if (includeHidden) "1=1" else publicDownload
        val removed = db.execute("DELETE FROM download_queue AS q WHERE $where AND status='FAILED'")
        clearCompletedQueue()
        removed
    }

    @Synchronized internal fun cancelAllDownloads(includeHidden: Boolean): Int = write {
        val where = if (includeHidden) "1=1" else publicDownload
        val removed = db.execute("DELETE FROM download_queue AS q WHERE $where AND status<>'SAVED'")
        clearCompletedQueue()
        removed
    }

    /**
     * Whether the failure of entry [id] was recorded. Not when the entry has left [chapterUrl], where it was
     * downloading: a refresh found the chapter under another URL, and it stays queued to be fetched from there.
     */
    @Synchronized internal fun failQueuedDownload(id: Long, message: String, chapterUrl: String? = null): Boolean = write {
        !downloadsPaused() && db.execute("""UPDATE download_queue SET status='FAILED',error=?
            WHERE id=? AND status='QUEUED' AND chapter_url=COALESCE(?,chapter_url)""", message, id, chapterUrl) > 0
    }

    private fun clearCompletedQueue() {
        db.execute("""DELETE FROM download_queue WHERE status='SAVED'
            AND NOT EXISTS (SELECT 1 FROM download_queue WHERE status='QUEUED')""")
    }

    /** Reset progress when remaining entries cannot run. Keep a paused batch's progress. */
    @Synchronized internal fun clearIdleDownloadProgress(sources: Set<Long>, includeHidden: Boolean): Boolean {
        if (closed || downloadsPaused() || nextDownload(sources, includeHidden) != null) return false
        if (db.query("SELECT 1 FROM download_queue WHERE status='SAVED' LIMIT 1") { it.getInt(1) }.isEmpty()) return false
        return write { db.execute("DELETE FROM download_queue WHERE status='SAVED'") > 0 }
    }

    @Synchronized internal fun downloadsPaused(): Boolean = setting("download_queue_paused") == "true"

    /** Entries moved to the top, the last one moved first, then the rest as they were added. */
    private val orderedQueue = """download_queue q LEFT JOIN (SELECT j.value AS id,j.key AS place
        FROM settings s, json_each(s.value) j WHERE s.name='$DOWNLOADS_FIRST') m ON m.id=q.id"""
    private val downloadOrder = "m.place NULLS LAST,q.id"
    private val downloadColumns = "q.id,q.source_id,q.novel_url,q.chapter_url,q.book_title,q.chapter_title,q.status,q.error"
    private val publicDownload = """NOT EXISTS (SELECT 1 FROM books b
        JOIN categories c ON c.id=b.category_id
        WHERE b.source_id=q.source_id AND b.novel_url=q.novel_url AND c.is_hidden=1)"""

    private fun readQueuedDownload(row: ResultSet) =
        QueuedDownload(row.getLong(1), ChapterKey(NovelKey(row.getLong(2), row.getString(3)), row.getString(4)),
            row.getString(5), row.getString(6), QueuedDownloadStatus.valueOf(row.getString(7)), row.getString(8))

    private fun queuedSaveMembership(id: Long, key: ChapterKey): Boolean? {
        if (downloadsPaused()) return null
        return db.query("""SELECT add_to_library FROM download_queue
            WHERE id=? AND source_id=? AND novel_url=? AND chapter_url=? AND status='QUEUED'""",
            id, key.novel.sourceId, key.novel.url, key.url) { it.getInt(1) == 1 }.singleOrNull()
    }

    @Synchronized internal fun claim(key: ChapterKey, queueId: Long? = null, beforeCommit: () -> Unit): DownloadAttempt? = write(beforeCommit) {
        if (queueId != null && queuedSaveMembership(queueId, key) == null) return@write null
        if (eligibility(key) != null) return@write null
        val previous = content(key)
        previous?.let { if (it.hasContent) it.validBody() }
        val revision = previous?.revision ?: UUID.randomUUID().toString()
        val attempt = DownloadAttempt(key, UUID.randomUUID().toString(), revision)
        db.execute("""INSERT INTO contents(source_id,novel_url,chapter_url,revision,active_attempt,active_owner,base_revision)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
            active_attempt=excluded.active_attempt,active_owner=excluded.active_owner,base_revision=excluded.base_revision""",
            key.novel.sourceId, key.novel.url, key.url, revision, attempt.id, owner, revision)
        attempt
    }

    @Synchronized internal fun commit(
        attempt: DownloadAttempt, prepared: PreparedDownload, queueId: Long? = null, beforeCommit: () -> Unit,
    ): DownloadCommit = write(beforeCommit) {
        require(prepared.content.version == 2 && downloadDigest(prepared.content) == prepared.digest &&
            chapterWordCount(decodeChapterContent(prepared.content)) == prepared.wordCount) { "Invalid prepared download" }
        val decoded = decodeChapterContent(prepared.content)
        require(decoded.any {
            when (val content = it.content) {
                is PageContent.Text -> content.text.isNotBlank()
                is PageContent.Image -> content.url.isNotBlank()
                is PageContent.Separator -> false
            }
        }) { "Chapter has no readable content" }
        val key = attempt.key
        eligibility(key)?.let { return@write DownloadCommit.NotApplied(it) }
        val current = content(key) ?: return@write DownloadCommit.NotApplied(DownloadRejection.STALE)
        if (current.hasContent) current.validBody()
        if (current.receipt == attempt.id) {
            require(current.digest == prepared.digest && current.version == prepared.content.version.toLong()) { "Download retry conflicts with the committed payload" }
            if (queueId != null) {
                val addToLibrary = queuedSaveMembership(queueId, key)
                if (addToLibrary == true) book(key.novel)?.takeUnless { it.favorite }?.let { storeMembership(it, true) }
                if (addToLibrary != null) {
                    db.execute("UPDATE download_queue SET status='SAVED' WHERE id=?", queueId)
                    clearCompletedQueue()
                }
            }
            return@write DownloadCommit.Committed(current.receipt(key)!!, true)
        }
        val addToLibrary = if (queueId == null) false else queuedSaveMembership(queueId, key)
            ?: return@write DownloadCommit.NotApplied(DownloadRejection.STALE)
        if (current.active != attempt.id || current.owner != owner || current.base != attempt.baseRevision ||
            current.revision != attempt.baseRevision) return@write DownloadCommit.NotApplied(DownloadRejection.STALE)
        val revision = UUID.randomUUID().toString()
        db.execute("""UPDATE contents SET has_content=1,content=?,content_version=?,digest=?,revision=?,word_count=?,
            receipt_attempt=?,active_attempt=NULL,active_owner=NULL,base_revision=NULL
            WHERE source_id=? AND novel_url=? AND chapter_url=?""", prepared.content.content, prepared.content.version,
            prepared.digest, revision, prepared.wordCount.takeIf { it > 0 } ?: current.wordCount,
            attempt.id, key.novel.sourceId, key.novel.url, key.url)
        if (queueId != null) {
            if (addToLibrary) book(key.novel)?.takeUnless { it.favorite }?.let { storeMembership(it, true) }
            db.execute("UPDATE download_queue SET status='SAVED' WHERE id=?", queueId)
            clearCompletedQueue()
        }
        DownloadCommit.Committed(content(key)!!.receipt(key)!!, false)
    }

    @Synchronized internal fun fail(attempt: DownloadAttempt, beforeCommit: () -> Unit): Boolean = write(beforeCommit) {
        val key = attempt.key
        db.execute("""UPDATE contents SET active_attempt=NULL,active_owner=NULL,base_revision=NULL WHERE
            source_id=? AND novel_url=? AND chapter_url=? AND active_attempt=? AND active_owner=? AND
            base_revision=? AND revision=?""", key.novel.sourceId, key.novel.url, key.url, attempt.id, owner,
            attempt.baseRevision, attempt.baseRevision) == 1
    }

    @Synchronized internal fun currentReceipt(key: ChapterKey): DownloadReceipt? {
        database.verifyMarker()
        return content(key)?.let { if (it.hasContent) it.validBody(); it.receipt(key) }
    }

    @Synchronized internal fun deleteDownload(key: ChapterKey) = deleteDownloads(listOf(key))

    /** Cancellation and deletion use the same serialization boundary as commit. All of [keys] go, or none do. */
    @Synchronized internal fun deleteDownloads(keys: Collection<ChapterKey>) = write { deleteContents(keys) }

    private fun deleteContents(keys: Collection<ChapterKey>, deletingImport: Boolean = false) {
        check(deletingImport || keys.none { it.novel.sourceId == ANDROID_LOCAL_SOURCE_ID }) { "Imported book chapters must stay available offline" }
        for (key in keys) {
            db.execute("DELETE FROM download_queue WHERE source_id=? AND novel_url=? AND chapter_url=?",
                key.novel.sourceId, key.novel.url, key.url)
            db.execute("""UPDATE contents SET has_content=0,content=NULL,content_version=NULL,digest=NULL,
                receipt_attempt=NULL,active_attempt=NULL,active_owner=NULL,base_revision=NULL,revision=?
                WHERE source_id=? AND novel_url=? AND chapter_url=?""", UUID.randomUUID().toString(),
                key.novel.sourceId, key.novel.url, key.url)
        }
        clearCompletedQueue()
    }

    private fun eligibility(key: ChapterKey): DownloadRejection? {
        val book = book(key.novel) ?: return DownloadRejection.MISSING
        val chapter = book.chapters.find { it.url == key.url } ?: return DownloadRejection.MISSING
        return if (chapter.locked || key.url in book.restricted) DownloadRejection.LOCKED else null
    }

    /**
     * No SQL or filesystem I/O on the scroll callback, which says itself whether it is [recording]: incognito may
     * have been turned on or off by the time [flush] saves the place.
     */
    @Synchronized fun position(key: ChapterKey, paragraph: Int, offset: Int, owner: Any? = null, portable: PortableChapterProgress? = null,
        recording: Boolean = historyRecording(), forceSync: Boolean = false, resumeAfterPrivate: Boolean = false, observation: ChapterStorageObservation? = null) {
        if (!recording) return
        check(!closed) { "Desktop library is closed" }
        require(paragraph >= 0 && offset >= 0)
        val book = positionBooks[key.novel] ?: return
        require(key.url !in book.restricted && book.chapters.any { it.url == key.url && !it.locked })
        pendingPositions[key.novel] = ReadPosition(key.url, paragraph, offset)
        pendingPositionOwners[key.novel] = owner
        if (observation == null) pendingObservations.remove(key.novel) else pendingObservations[key.novel] = observation
        if (resumeAfterPrivate) pendingAfterPrivate += key.novel else pendingAfterPrivate -= key.novel
        if (portable != null) {
            pendingPortableProgress[key.novel] = portable.copy(privatePlace = false)
            if (forceSync) pendingForceSync += key.novel
        } else {
            pendingPortableProgress.remove(key.novel)
            pendingForceSync -= key.novel
        }
    }

    /** Records a chapter finished at exact place `1.0`, e.g. when advancing with Next chapter. */
    @Synchronized internal fun finishChapter(key: ChapterKey, recording: Boolean) {
        if (closed || !recording) return
        write {
            val current = book(key.novel) ?: return@write
            if (key.url in current.restricted || current.chapters.none { it.url == key.url && !it.locked }) return@write
            val existing = current.portableProgress[key.url]
            val updated = existing?.copy(fraction = 1.0, privatePlace = false)
                ?: PortableChapterProgress(1.0, null, null, privatePlace = false)
            db.putBook(current.copy(portableProgress = current.portableProgress + (key.url to updated)))
            writeSyncedChapterProgress(key, 1.0, forceSync = true)
            reconcileKeptPlaceInTransaction(key, place = 1.0, read = true, now = System.currentTimeMillis())
        }
    }

    /**
     * When a chapter that was stopped at the bottom ([TextPlaces.UNFINISHED_END]) is marked read,
     * promotes its stored place to exact `1.0` so finished chapters consistently end at `1.0`.
     */
    @Synchronized internal fun promoteEndPlaceIfAtEnd(key: ChapterKey, recording: Boolean, reachedEnd: Boolean = false) {
        if (closed || !recording) return
        val pending = pendingPortableProgress[key.novel]?.takeIf { pendingPositions[key.novel]?.chapterUrl == key.url }
        val pendingAtEnd = pending != null && pending.fraction >= TextPlaces.UNFINISHED_END - 1e-6
        val storedBook = book(key.novel) ?: return
        if (key.url !in storedBook.readChapters) return
        val storedAtEnd = (storedBook.portableProgress[key.url]?.fraction ?: 0.0) >= TextPlaces.UNFINISHED_END - 1e-6
        val syncedAtEnd = (chapterProgress(key) ?: 0.0) >= TextPlaces.UNFINISHED_END - 1e-6
        if (!reachedEnd && !pendingAtEnd && !storedAtEnd && !syncedAtEnd) return
        if (pendingAtEnd) {
            pendingPortableProgress[key.novel] = pending!!.copy(fraction = 1.0, privatePlace = false)
            pendingForceSync += key.novel
        }
        finishChapter(key, recording = recording)
    }

    /** A retired flush cannot discard a newer view's legacy resume selection, even for the same chapter. */
    @Synchronized internal fun discardPendingPosition(key: ChapterKey, owner: Any) {
        if (pendingPositionOwners[key.novel] === owner && pendingPositions[key.novel]?.chapterUrl == key.url) {
            pendingPositions.remove(key.novel); pendingPositionOwners.remove(key.novel); pendingObservations.remove(key.novel)
            pendingPortableProgress.remove(key.novel)
            pendingAfterPrivate.remove(key.novel)
            pendingForceSync.remove(key.novel)
        }
    }

    @Synchronized internal fun chapterProgress(key: ChapterKey): Double? {
        database.verifyMarker()
        return chapterProgressInTransaction(key)
    }

    private fun chapterProgressInTransaction(key: ChapterKey): Double? = db.query(
        "SELECT fraction FROM chapter_progress WHERE source_id=? AND novel_url=? AND chapter_url=?",
        key.novel.sourceId, key.novel.url, key.url,
    ) { it.getDouble(1) }.singleOrNull()

    /** The kept offer from another device for [key] (local-only, never synced), or null. */
    @Synchronized internal fun keptPlace(key: ChapterKey): PlaceOffer? {
        database.verifyMarker()
        return DesktopLibraryMirror.keptPlace(JdbcSyncSql(db), key)
    }

    @Synchronized internal fun putKeptPlace(key: ChapterKey, offer: PlaceOffer?) = write {
        DesktopLibraryMirror.keepPlace(JdbcSyncSql(db), key, offer)
    }

    @Synchronized internal fun dismissKeptPlace(key: ChapterKey) = write {
        DesktopLibraryMirror.keepPlace(JdbcSyncSql(db), key, null)
        db.execute("DELETE FROM sync_held_places WHERE source_id=? AND novel_url=? AND chapter_url=?",
            key.novel.sourceId, key.novel.url, key.url)
    }

    private fun reconcileKeptPlaceInTransaction(key: ChapterKey, place: Double?, read: Boolean, now: Long) {
        val sql = JdbcSyncSql(db)
        val kept = DesktopLibraryMirror.keptPlace(sql, key) ?: return
        val next = PlaceRule.moved(kept, place, read, now)
        if (next != kept) DesktopLibraryMirror.keepPlace(sql, key, next)
    }

    private fun writeSyncedChapterProgress(key: ChapterKey, rawFraction: Double, forceSync: Boolean = false) {
        val fraction = normalizeProgressFraction(rawFraction) ?: return
        val existing = chapterProgressInTransaction(key)
        if (forceSync) {
            if (existing == fraction) return
        } else if (!isMeaningfulProgressChange(fraction, existing)) {
            return
        }
        db.execute(
            """INSERT INTO chapter_progress(source_id,novel_url,chapter_url,fraction) VALUES(?,?,?,?)
                ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET fraction=excluded.fraction""",
            key.novel.sourceId, key.novel.url, key.url, fraction,
        )
    }

    @Synchronized fun flush() {
        if (pendingPositions.isEmpty()) return
        val pending = pendingPositions.entries.toList()
        val now = System.currentTimeMillis()
        write {
            pending.forEach { (key, position) ->
                if (pendingObservations[key]?.let { !observationCurrent(it) } == true) return@forEach
                val book = book(key) ?: return@forEach
                val chapterRead = position.chapterUrl in book.readChapters
                val progress = pendingPortableProgress[key]?.let { p ->
                    val stored = storedPlace(chapterRead, p.fraction)
                    if (stored == p.fraction) p else p.copy(fraction = stored)
                }
                val chapter = ChapterKey(key, position.chapterUrl)
                val resumed = if (key in pendingAfterPrivate) {
                    // The new public viewport supersedes an anchor from before the private open.
                    checkpointState(chapter)?.takeIf { it.anchor != null }?.let {
                        putCheckpoint(it.copy(sequence = 0L, anchor = null))
                    }
                    book.copy(resumeChapterUrl = chapter.url, resumeOpenedAt = now, lastReadAt = now, resumeAdopted = false, resumeServiceAt = null)
                } else book
                val updated = if (progress == null) resumed else resumed.copy(
                    portableProgress = resumed.portableProgress + (chapter.url to progress))
                db.putBook(updated)
                if (progress != null) {
                    writeSyncedChapterProgress(chapter, progress.fraction, forceSync = key in pendingForceSync)
                    reconcileKeptPlaceInTransaction(chapter, progress.fraction, chapterRead, now)
                }
                positionBooks = positionBooks + (key to updated)
            }
        }
        pendingPositions.clear()
        pendingObservations.clear()
        pendingPositionOwners.clear()
        pendingPortableProgress.clear()
        pendingAfterPrivate.clear()
        pendingForceSync.clear()
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @Synchronized override fun close() {
        if (closed) return
        flush() // Preserve a usable store and pending positions if persistence fails.
        database.close()
        closed = true
        (this as java.lang.Object).notifyAll()
    }

    private fun content(key: ChapterKey): ContentRow? = db.query("""SELECT has_content,content,content_version,digest,revision,
        word_count,receipt_attempt,active_attempt,active_owner,base_revision,typeof(content_version),typeof(word_count)
        FROM contents WHERE source_id=? AND novel_url=? AND chapter_url=?""", key.novel.sourceId, key.novel.url, key.url) { row ->
        require(row.getString(12) == "integer" && row.getLong(6) in 0..Int.MAX_VALUE.toLong()) { "Invalid desktop word count" }
        ContentRow(row.getInt(1) == 1, row.getString(2), row.getLong(3), row.getString(4), row.getString(5),
            row.getInt(6), row.getString(7), row.getString(8), row.getString(9), row.getString(10), row.getString(11))
    }.singleOrNull()

    private data class ContentRow(val hasContent: Boolean, val body: String?, val version: Long, val digest: String?,
        val revision: String, val wordCount: Int, val receipt: String?, val active: String?, val owner: String?, val base: String?, val versionType: String) {
        fun validBody(): StoredChapterContent {
            require(versionType == "integer" && version in 1..2 && body != null) { "Invalid desktop content version or missing indexed body" }
            return StoredChapterContent(body, version.toInt()).also {
                require(downloadDigest(it) == digest) { "Downloaded chapter is corrupt" }
                decodeChapterContent(it)
            }
        }
        fun receipt(key: ChapterKey): DownloadReceipt? = receipt?.let {
            require(hasContent && revision.isNotBlank()) { "Invalid desktop receipt" }
            DownloadReceipt(key, it, revision, digest!!, version.toInt(), wordCount)
        }
    }
}

/** Whether two texts of a chapter differ in nothing but white space, paragraph by paragraph. */
internal fun sameWords(one: List<NovelPage>, other: List<NovelPage>): Boolean {
    fun words(content: PageContent) = if (content is PageContent.Text) content.copy(text = content.text.filterNot(Char::isWhitespace), html = null) else content
    return one.size == other.size && one.indices.all { words(one[it].content) == words(other[it].content) }
}
