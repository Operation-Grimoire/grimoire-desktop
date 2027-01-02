package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.BookFetchResult
import io.grimoire.reading.sync.BookRest
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookFileMismatchException
import io.grimoire.reading.sync.BookFileRefusal
import io.grimoire.reading.sync.BookFileTooLargeException
import io.grimoire.reading.sync.BookFileTransport
import io.grimoire.reading.sync.BookLockerException
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookLockerUnavailableException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.HttpBookLocker
import io.grimoire.reading.sync.JdkBookFileTransport
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.BookFileChangedException
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal fun Exception.rethrowAccountFailure() {
    if (this is io.grimoire.reading.sync.SyncRemoteException &&
        (failure == io.grimoire.reading.sync.RemoteFailure.SIGNED_OUT ||
            // A paused account stops sync, whatever the reason: the account says why, and a person settles it.
            failure == io.grimoire.reading.sync.RemoteFailure.QUOTA_EXCEEDED && (pause != null || quotaCode == "devices"))) throw this
}

/** Why a book's file is not in the Book Locker, or could not come from it. As Android's `BookFileProblem`. */
enum class BookFileProblem(val wire: String) {
    /** Larger than the Book Locker takes (100 MB). */
    TOO_LARGE("tooLarge"),

    /** The account's Book Locker is full. */
    STORAGE_FULL("storageFull"),

    /** The plan or trial ended: the Book Locker takes nothing new until a plan is chosen. Not a full Book Locker. */
    PLAN_ENDED("planEnded"),

    /** Removed under a takedown notice: it cannot be stored again. */
    BLOCKED("blocked"),

    /** The service has no Book Locker storage now. */
    UNAVAILABLE("unavailable"),

    /** The Book Locker has no file for the book any more. */
    NOT_FOUND("notFound"),

    /** The bytes were not the book's file. Nothing was kept. */
    DAMAGED("damaged"),

    /** The file arrived whole, and this computer cannot open it: too large to read here, or not a book it reads. */
    UNREADABLE("unreadable"),
    INVALID_EPUB("invalidEpub"),

    /** The network or the service failed: it is tried again later. */
    FAILED("failed"),
}

/** What one imported book's file is doing on this computer. */
sealed interface BookTransfer {
    data object Uploading : BookTransfer

    data object Downloading : BookTransfer

    data object Deleting : BookTransfer

    data class Failed(val problem: BookFileProblem, val upload: Boolean, val delete: Boolean = false) : BookTransfer
}

/** One imported book's file as this computer sees it: here, in the Book Locker, or both. */
data class BookFileView(
    /** The original is on this computer. */
    val local: Boolean,
    /** The Book Locker holds the file sync knows for the book. */
    val inCloud: Boolean,
    /** Its size, from the file here or the one sync knows. */
    val size: Long?,
    val transfer: BookTransfer? = null,
    /** Deleted from the cloud, here or elsewhere: it stays on this computer until a person uploads it again. */
    val keptLocal: Boolean = false,
    val cloudHash: String? = null,
    val read: Int? = null,
    val chapter: Int? = null,
    val canUpload: Boolean = true,
    val localMatchesCloud: Boolean = false,
) {
    /** The book came from sync and its file is not here yet: it can be downloaded. */
    val cloudOnly get() = !local && inCloud
}

/** Opens the Book Locker of a session for one request, and closes what it opened. */
internal interface BookLockers {
    suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T
}

/** A [BookFileTransport] that sends nothing in offline mode, as [CloudConnection] does not. */
internal class OnlineBookFileTransport(
    private val online: () -> Boolean,
    private val files: BookFileTransport = OkHttpBookFileTransport(),
) : BookFileTransport {
    override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int {
        if (!online()) throw IOException("Offline mode is on")
        return files.put(url, headers, length, body)
    }

    override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T {
        if (!online()) throw IOException("Offline mode is on")
        return files.get(url, read)
    }
}


/** The Book Locker over HTTP, on a [CloudConnection] of its own for each request. */
internal fun httpBookLockers(online: () -> Boolean, files: BookFileTransport = OnlineBookFileTransport(online)) = object : BookLockers {
    override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T =
        CloudConnection(session, online).use { connection -> block(HttpBookLocker(connection.session, connection, files)) }
}

/**
 * Imported books (EPUB and TXT files keyed by their SHA-256) in the Book Locker, as Android's
 * `BookLockerSync` (Operation-Grimoire/grimoire `app/.../data/sync/BookLockerSync.kt`) does it:
 *
 * - **Upload**, after a sync ([upload]): each imported book in the library that the service holds
 *   without a file, whose original is here, goes up once, then a `putNovel` with its file is queued so
 *   the service keeps it. Nothing goes when the account's locker is off, or for a file over 100 MB. A
 *   file that fails waits for a person ([uploadAgain]) or the next start; nothing it does holds back the
 *   library's sync, and a file the service refuses in a push leaves the rest of the edit to go.
 * - **Download**, when asked ([download]): the file of a book that came from sync goes to its place
 *   among the originals only once its size and hash check, then the book is made readable from it.
 * - **Delete from cloud** ([deleteFromCloud]): the Book Locker's copy goes. The copy here and the novel
 *   stay, and so does every other device's copy. `book_locker_files` remembers, per account, which books
 *   this computer saw with a file in the cloud. One that was deleted, or seen in the cloud and later
 *   without it, is kept local and not uploaded again until a person asks.
 */
internal class DesktopBookLocker(
    private val database: DesktopSyncDatabase,
    private val library: LocalLibrary,
    private val lockers: BookLockers,
    /** The signed-in session, or null. */
    private val session: () -> SyncSession?,
    /** Asks for a sync, after something changed the service's records. */
    private val changed: () -> Unit = {},
    /** Asks for a sync that sends, at once: the person asked for a file to go up ([uploadAgain]). */
    private val uploadAsked: () -> Unit = changed,
    /** Shows the window what the library holds now, after a book became readable. */
    private val published: suspend () -> Unit = {},
    private val unlocked: () -> Boolean = { false },
    online: () -> Boolean = { true },
    random: () -> Double = Math::random,
    space: () -> Long = library::lockerSpace,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _transfers = MutableStateFlow<Map<String, BookTransfer>>(emptyMap())

    /** Imports use their hash URL. Source books use [slot] to distinguish identical URLs. */
    val transfers: StateFlow<Map<String, BookTransfer>> = _transfers.asStateFlow()

    private val _status = MutableStateFlow<AccountLocker?>(null)

    /** The account's Book Locker as the service last said, or null before it did. */
    val status: StateFlow<AccountLocker?> = _status.asStateFlow()

    private val _version = MutableStateFlow(0L)

    /** Moves on whenever what [views] says may have changed. */
    val version: StateFlow<Long> = _version.asStateFlow()

    /** The Book Locker of one account, with when the service said so. */
    data class AccountLocker(val account: String, val status: BookLockerStatus, val at: Long, val trial: Boolean = false)

    /**
     * Books whose file this computer deleted from the cloud, until a sync brings the record without it: a sync
     * that ran before the service changed the record does not bring the file back in the window.
     */
    private val deletedHere = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Latched when an upload or push fails with storage full so subsequent syncs don't hammer `/v1/books/upload`. */
    @Volatile private var storageFull = false

    /** The account this in-memory state belongs to. */
    @Volatile private var lastAccount: String? = null

    /** Set when an explicit sync or remote change invalidates the cached locker usage figure. */
    @Volatile private var statusDirty = false

    /** Fingerprint of `sync_novels` Book Locker files at the last status refresh, to detect remote changes. */
    @Volatile private var lastFilesFingerprint: String? = null

    private val generation = java.util.concurrent.atomic.AtomicLong()

    private data class Edition(
        val revision: Long?, val cloud: NovelFile?, val local: String?, val content: String?,
        val consent: String?, val imported: Boolean, val present: Boolean,
    )

    private fun edition(sql: SyncSql, key: NovelKey, id: String): Edition? = sql.query(
        """SELECT s.seq,s.fileSha256,s.fileSize,s.fileFormat,s.fileMediaType,s.fileName,f.sha256,
            (SELECT revision FROM contents c WHERE c.source_id=b.source_id AND c.novel_url=b.novel_url
                AND has_content=1 ORDER BY chapter_url LIMIT 1),
            f.uploadAccount || ':' || f.manual || ':' || f.autoUpload, b.source_id
            FROM (SELECT ? AS id) request LEFT JOIN sync_novels s ON s.id=request.id
            LEFT JOIN novel_files f ON f.novelId=request.id
            LEFT JOIN books b ON b.source_id=? AND b.novel_url=?""", listOf(id, key.sourceId, key.url),
    ) { row ->
        val cloud = row.text(1)?.let { NovelFile(it, row.long(2)!!, row.text(3)!!, row.text(4)!!, row.text(5)) }
        Edition(row.long(0), cloud, row.text(6), row.text(7), row.text(8),
            key.sourceId == 0L && library.importedOriginal(key) != null, row.long(9) != null)
    }.singleOrNull()?.takeIf { it.present || key.sourceId == 0L }

    private inner class Transfer(
        val owner: SyncSession, val epoch: Long, val key: NovelKey, val id: String, val initial: Edition,
    ) {
        fun active() = session() === owner && epoch == generation.get()

        fun current(sql: SyncSql, installed: Boolean = false): Boolean {
            if (!active() || LibraryAccount(sql).syncing() != owner.accountId || !visible(key)) return false
            val actual = edition(sql, key, id) ?: return false
            return if (installed) actual.cloud == initial.cloud && actual.revision == initial.revision &&
                actual.local == initial.cloud?.sha256 && actual.content != null else actual == initial
        }

        fun requireCurrent(sql: SyncSql) {
            if (!current(sql)) throw StaleTransfer()
            if (sql.query("SELECT 1 FROM locker_deleted WHERE id=?", listOf(id)) { true }.isNotEmpty()) throw StaleTransfer()
        }
    }

    private class StaleTransfer : Exception()
    internal class DismissedDownload : Exception()

    private suspend fun capture(owner: SyncSession, key: NovelKey): Transfer? {
        val epoch = generation.get()
        val id = SyncIds.novelId(if (key.sourceId == 0L) LocalBooks.SOURCE_ID else key.sourceId, key.url)
        return database.transaction { sql ->
            val before = edition(sql, key, id) ?: return@transaction null
            Transfer(owner, epoch, key, id, before).takeIf { it.current(sql) }
        }
    }

    val automatic get() = library.autoUploadSourceBooks()
    fun automatic(enabled: Boolean) {
        library.setAutoUploadSourceBooks(enabled)
        touched()
    }

    internal fun touched() = _version.update { it + 1 }

    /** Marks cached locker usage stale so the next sync or download refreshes it immediately. */
    fun invalidateStatus() {
        statusDirty = true
    }

    private fun set(novelUrl: String, transfer: BookTransfer?) {
        _transfers.update { if (transfer == null) it - novelUrl else it + (novelUrl to transfer) }
        touched()
    }

    private fun remember(account: String, status: BookLockerStatus, trial: Boolean = false) {
        _status.value = AccountLocker(account, status, now(), trial)
        touched()
    }

    val downloads = LockerDownloads(database, library, lockers, session, online,
        { status.value?.status?.enabled != false }, now, random, space, changed, published, ::touched,
        claim = { key ->
            var claimed = false
            while (true) {
                val before = _transfers.value
                if (before[key.slot] == BookTransfer.Downloading) break
                if (_transfers.compareAndSet(before, before + (key.slot to BookTransfer.Downloading))) {
                    claimed = true
                    touched()
                    break
                }
            }
            claimed
        },
        release = { set(it.slot, null) },
    )

    suspend fun lowSpace() = downloads.lowSpace(unlocked())

    /** Drop the previous session’s live transfers and account status. */
    fun reset() {
        downloads.stop(true)
        generation.incrementAndGet()
        _transfers.value = emptyMap()
        _status.value = null
        deletedHere.clear()
        storageFull = false
        lastAccount = null
        statusDirty = false
        lastFilesFingerprint = null
        touched()
    }

    /**
     * The file of each imported book keyed by its file that this library holds, by novel URL, for
     * [account]: whether it is here, in the cloud, moving, or kept local.
     */
    suspend fun views(account: String): Map<String, BookFileView> {
        val rows = database.transaction { sql ->
            val kept = sql.query("SELECT novelId FROM book_locker_files WHERE account = ? AND state = '$KEPT_LOCAL'", listOf(account)) {
                it.text(0)!!
            }.toHashSet()
            sql.query(
                "SELECT b.novel_url, s.fileSha256, s.fileSize FROM books b LEFT JOIN sync_novels s ON s.sourceId = ? AND s.url = b.novel_url " +
                    "WHERE b.source_id = ? AND (b.novel_url GLOB 'epub:sha256:*' OR b.novel_url GLOB 'txt:sha256:*')",
                listOf(LocalBooks.SOURCE_ID, ANDROID_LOCAL_SOURCE_ID),
            ) { Triple(it.text(0)!!, it.text(1), it.long(2)) }.map { (url, cloud, cloudSize) -> Row(url, cloud, cloudSize, SyncIds.novelId(-1L, url) in kept) }
        }
        val reasons = database.transaction { sql ->
            sql.query("""SELECT s.sourceId,s.url,w.reason,w.detail FROM locker_rest w JOIN sync_novels s ON s.id=w.id
                AND s.fileSha256=w.sha WHERE w.reason='UNREADABLE' OR (w.reason='WRONG_FILE' AND w.tries>1)""", emptyList()) {
                val key = NovelKey(it.long(0)!!.let { source -> if (source == LocalBooks.SOURCE_ID) 0L else source }, it.text(1)!!)
                val problem = when {
                    it.text(2) == "WRONG_FILE" -> BookFileProblem.DAMAGED
                    it.text(3) == "epub" -> BookFileProblem.INVALID_EPUB
                    else -> BookFileProblem.UNREADABLE
                }
                key.slot to BookTransfer.Failed(problem, false)
            }.toMap()
        }
        val transfers = reasons + _transfers.value
        return withContext(Dispatchers.IO) {
            rows.mapNotNull { row ->
                val key = LocalBooks.parse(row.url) ?: return@mapNotNull null
                if (!visible(NovelKey(0, row.url))) return@mapNotNull null
                val original = library.importedOriginal(NovelKey(ANDROID_LOCAL_SOURCE_ID, row.url))
                if (row.cloud != key.sha256) deletedHere -= row.url
                val inCloud = row.cloud == key.sha256 && row.url !in deletedHere
                row.url to BookFileView(
                    local = original != null,
                    inCloud = inCloud,
                    localMatchesCloud = inCloud && original != null,
                    size = original?.let { runCatching { Files.size(it) }.getOrNull() } ?: row.cloudSize,
                    transfer = transfers[row.url],
                    keptLocal = !inCloud && (row.kept || row.url in deletedHere),
                )
            }.toMap() + sourceViews(account, transfers)
        }
    }

    suspend fun sourceEnabled() = features().sourceBookFiles

    private suspend fun features() = SqlSyncStore(database).transaction { state()?.features ?: SyncFeatures() }

    private fun visible(key: NovelKey) = unlocked() || !library.isHiddenBook(key)

    private suspend fun sourceViews(account: String, moving: Map<String, BookTransfer>): Map<String, BookFileView> {
        val enabled = sourceEnabled()
        val hidden = if (unlocked()) emptySet() else library.hiddenBookKeys()
        val rows = database.transaction { sql ->
            sql.query("""WITH marks AS (
                    SELECT novelId,count(*) AS total FROM sync_chapter_states WHERE read=1 GROUP BY novelId
                )
                SELECT b.source_id,b.novel_url,s.fileSha256,COALESCE(f.size,s.fileSize),
                f.uploadAccount, f.autoUpload OR f.manual,
                CASE WHEN COALESCE(last.read,0)=0 AND COALESCE(last.progress,0)<1
                    AND (m.total>0 OR last.progress>0) THEN r.chapterNumber END,
                COALESCE(m.total,0), b.favorite, f.sha256,
                EXISTS(SELECT 1 FROM contents c WHERE c.source_id=b.source_id AND c.novel_url=b.novel_url AND has_content=1
                    AND (s.fileSha256 IS NOT NULL OR f.novelId IS NOT NULL))
                FROM books b LEFT JOIN sync_novels s ON s.sourceId=b.source_id AND s.url=b.novel_url
                LEFT JOIN novel_files f ON f.source_id=b.source_id AND f.novel_url=b.novel_url
                LEFT JOIN sync_resumes r ON r.id=s.id
                LEFT JOIN sync_chapter_states last ON last.id=r.chapterId
                LEFT JOIN marks m ON m.novelId=s.id
                WHERE b.source_id<>0 AND (f.novelId IS NOT NULL OR s.fileSha256 IS NOT NULL OR r.id IS NOT NULL
                    OR m.total IS NOT NULL)""", emptyList()) {
                val key = NovelKey(it.long(0)!!, it.text(1)!!)
                val cloud = it.text(2)
                val armed = it.text(4) == account && it.long(5) == 1L
                key to BookFileView(it.long(10) == 1L, cloud != null, it.long(3), moving[key.slot],
                    keptLocal = !armed || !enabled, cloudHash = cloud, chapter = it.long(6)?.toInt(),
                    read = it.long(7)?.toInt(), canUpload = enabled && it.long(8) == 1L && it.text(9) != null,
                    localMatchesCloud = cloud != null && cloud == it.text(9))
            }
        }
        return rows.filterNot { it.first in hidden }.associate { (key, view) ->
            val original = view.size != null && library.sourceOriginal(key) != null
            key.slot to view.copy(local = view.local || original, localMatchesCloud = original && view.localMatchesCloud,
                canUpload = original && view.canUpload)
        }
    }

    private class Row(val url: String, val cloud: String?, val cloudSize: Long?, val kept: Boolean)

    /** What a sync's answer said of files the service refused. The rest of each edit went without its file. */
    suspend fun synced(report: SyncReport, account: String? = session()?.accountId) {
        if (account == null || session()?.accountId != account) return
        if (report.completedPull) downloads.complete(account)
        // A pull can reveal a winner before this device ever queued its own attachment.
        val settled = database.transaction { sql ->
            if (LibraryAccount(sql).syncing() != account) return@transaction emptySet<String>()
            val held = sql.query("""SELECT f.novelId,f.sha256 FROM novel_files f JOIN sync_novels s ON s.id=f.novelId
                WHERE f.uploadAccount=? AND s.fileSha256 IS NOT NULL AND f.size BETWEEN 1 AND ${LocalBooks.MAX_FILE_SIZE} AND (f.autoUpload OR f.manual)""",
                listOf(account)) { it.text(0)!! to it.text(1)!! }
            val replies = report.fileConflicts.map { it.novelId to it.requested.sha256 }
            (held + replies).onEach { (id, hash) -> sql.recordSourceAnswer(account, id, hash) }.map { it.first }.toSet()
        }
        for (id in settled) {
            val slot = idSlot(id)
            if ((transfers.value[slot] as? BookTransfer.Failed)?.upload == true) set(slot, null)
        }
        for (refusal in report.fileRefusals) {
            val problem = when (refusal.reason) {
                BookFileRefusal.Reason.STORAGE_EXCEEDED -> {
                    storageFull = true
                    // A limit of zero is a plan that ended, and no full Book Locker.
                    if (_status.value?.status?.bookStorageLimitBytes == 0L) BookFileProblem.PLAN_ENDED else BookFileProblem.STORAGE_FULL
                }
                BookFileRefusal.Reason.FILE_BLOCKED -> BookFileProblem.BLOCKED
                BookFileRefusal.Reason.LOCKER_UNAVAILABLE -> BookFileProblem.UNAVAILABLE
                BookFileRefusal.Reason.INVALID_FILE -> BookFileProblem.DAMAGED
                BookFileRefusal.Reason.FILE_MISSING, BookFileRefusal.Reason.OTHER -> BookFileProblem.FAILED
            }
            if (refusal.novelId in settled) continue
            val slot = idSlot(refusal.novelId)
            val retry = refusal.reason == BookFileRefusal.Reason.FILE_MISSING && database.transaction { sql ->
                sql.query("""SELECT 1 FROM source_file_requests WHERE account=? AND novelId=? AND sha256=?
                    AND retries=1 AND settled=0""", listOf(account, refusal.novelId, refusal.file.sha256)) { true }.isNotEmpty()
            }
            if (retry) set(slot, null) else {
                set(slot, BookTransfer.Failed(problem, upload = true))
            }
        }
        touched()
    }

    private suspend fun idSlot(id: String): String = database.transaction { sql ->
        sql.query("SELECT sourceId,url FROM sync_novels WHERE id=?", listOf(id)) {
            if (it.long(0) == LocalBooks.SOURCE_ID) it.text(1)!! else "${it.long(0)}:${it.text(1)}"
        }.firstOrNull() ?: id
    }

    private val NovelKey.slot get() = if (sourceId == 0L) url else "$sourceId:$url"

    private inner class Waiting(val key: NovelKey, val title: String?, val hash: String?, val name: String?) {
        val source = if (key.sourceId == 0L) LocalBooks.SOURCE_ID else key.sourceId
        val id = SyncIds.novelId(source, key.url)
        val slot = key.slot
        fun original() = if (hash == null) library.importedOriginal(key) else library.sourceOriginal(key)
    }

    /**
     * Refreshes locker usage right away when a pulled sync (including pull-only nudges) added, changed,
     * or removed any Book Locker file, or when cached status is missing or invalidated.
     */
    suspend fun refreshStatusIfNeeded(account: String, locker: BookLockerRemote) {
        if (lastAccount != null && lastAccount != account) reset()
        lastAccount = account
        val fingerprint = cloudFilesFingerprint()
        val known = _status.value?.takeIf { it.account == account }
        val filesChanged = lastFilesFingerprint != null && fingerprint != lastFilesFingerprint
        if (known == null || statusDirty || filesChanged) {
            refreshStatus(account, locker, fingerprint)
        } else if (lastFilesFingerprint == null) {
            lastFilesFingerprint = fingerprint
        }
    }

    /**
     * Uploads the files that wait with [locker], the Book Locker of the running sync of [account], and
     * queues each with [queue]. True when any was queued: then the caller syncs once more, so that the
     * service keeps the files at once. Never throws for a file or the locker: the library's sync went
     * through, and a file waits.
     */
    suspend fun upload(account: String, locker: BookLockerRemote, queue: suspend (SyncEdit) -> Unit): Boolean {
        val owner = session()?.takeIf { it.accountId == account } ?: return false
        if (lastAccount != null && lastAccount != account) reset()
        lastAccount = account
        val features = features()
        val waiting = waiting(account, features.sourceBookFiles).filter { book ->
            // What failed waits for a person, or for the next start of the app, before it is tried again.
            val transfer = _transfers.value[book.slot]
            // An ended plan is the exception: the book goes by itself once the account has room again (see storageFull).
            (transfer !is BookTransfer.Failed || !transfer.upload || transfer.problem == BookFileProblem.PLAN_ENDED) && book.original() != null
        }
        val known = _status.value?.takeIf { it.account == account }
        val fingerprint = cloudFilesFingerprint()
        val filesChanged = lastFilesFingerprint != null && fingerprint != lastFilesFingerprint
        if (waiting.isEmpty()) {
            // Idle background syncs throttle status checks; remote file changes or explicit Sync now refresh at once.
            if (known == null || statusDirty || filesChanged || now() - known.at > STATUS_EVERY) {
                refreshStatus(account, locker, fingerprint)
            } else if (lastFilesFingerprint == null) {
                lastFilesFingerprint = fingerprint
            }
            return false
        }
        val status = refreshStatus(account, locker, fingerprint) ?: return false
        // The account's locker is off: nothing goes, and nothing is wrong with the books.
        if (!status.enabled) return false
        if (storageFull) {
            val knownUsage = status.bookBytes != null && status.bookStorageLimitBytes != null
            val hasRoom = knownUsage && waiting.any { book ->
                val size = book.original()?.let { path -> withContext(Dispatchers.IO) { runCatching { Files.size(path) }.getOrNull() } } ?: 0L
                size in 1..LocalBooks.MAX_FILE_SIZE && status.fits(size)
            }
            if (!hasRoom) return false
            storageFull = false
        }
        var queued = false
        for (book in waiting) {
            if (book.hash != null && !eligible(account, book)) continue
            val request = capture(owner, book.key) ?: continue
            if (request.initial.cloud != null || request.initial.local != book.hash) continue
            val file = book.original() ?: continue
            val size = withContext(Dispatchers.IO) { Files.size(file) }
            val novelFile = if (book.hash == null) {
                LocalBooks.file(book.key.url, size, uploadName(book.title, book.key.url))
            } else if (size in 1..LocalBooks.MAX_FILE_SIZE) {
                NovelFile(book.hash, size, "epub", "application/epub+zip", book.name)
            } else null
            if (novelFile == null) {
                set(book.slot, BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true))
                continue
            }
            set(book.slot, BookTransfer.Uploading)
            var withdrawn = false
            val outcome = transfer(request, upload = true) {
                // The name is the hash: a file that changed here is not the book's any more, and is not sent.
                val hash = withContext(Dispatchers.IO) { Files.newInputStream(file).use(LocalBooks::sha256) }
                if (hash != novelFile.sha256) throw BookFileMismatchException("The original here changed")
                // The locker answers that it holds these bytes even at its limit; otherwise a full one refuses before any byte goes.
                val sent = if (book.hash == null) locker.upload(novelFile) { Files.newInputStream(file) }
                else locker.uploadIfAllowed(book.source, book.key.url, novelFile, features, { consent(account, setOf(book.id)) }) {
                    Files.newInputStream(file)
                }
                // Null: the permission was taken back, or the book or the account left, before the request. Nothing is queued.
                if (sent == null) withdrawn = true
                if (sent == true && request.active()) {
                    // What it holds now, until the service next says.
                    _status.value?.takeIf { it.account == account }?.let { known ->
                        remember(account, known.status.copy(bookBytes = (known.status.bookBytes ?: 0L) + size), known.trial)
                    }
                }
            }
            if (!request.active()) break
            if (outcome == null) {
                if (!withdrawn && (book.hash == null || eligible(account, book))) {
                    try {
                        database.transaction(request::requireCurrent)
                        withContext(QueueLockerFile(request::requireCurrent)) {
                            queue(SyncEdit.PutNovel(book.id, book.source, book.key.url, file = novelFile))
                        }
                        queued = true
                    } catch (_: StaleTransfer) {
                        // Another local edition or cloud revision arrived while uploading.
                    }
                }
                // Kept once the service answers the push that follows.
                set(book.slot, null)
            } else {
                if (outcome.problem == BookFileProblem.STORAGE_FULL || outcome.problem == BookFileProblem.PLAN_ENDED) {
                    storageFull = true
                }
                set(book.slot, outcome)
                // The locker or the network is down: the rest would fail the same way.
                if (outcome.problem in STOPPING) break
            }
        }
        return queued
    }

    /**
     * Which of the source books [ids] may have their file sent now, from one look. [SourceFileConsent.holds] asks again
     * directly before the request, in one transaction: the shelf may be locked, the book removed, its permission taken
     * back or the account left while the look or an access token took its time.
     */
    internal suspend fun consent(account: String, ids: Set<String>): SourceFileConsent {
        val owner = session()?.takeIf { it.accountId == account } ?: return SourceFileConsent(emptySet())
        val epoch = generation.get()
        fun hidden() = if (unlocked()) emptySet() else library.hiddenBookKeys()
        fun allowed(sql: SyncSql, hidden: Set<NovelKey>): Set<String> {
            if (LibraryAccount(sql).syncing() != account) return emptySet()
            return ids.filterTo(HashSet()) { id ->
                sql.query("""SELECT b.source_id,b.novel_url FROM novel_files f JOIN books b USING(source_id,novel_url)
                    WHERE f.novelId=? AND f.uploadAccount=? AND f.size BETWEEN 1 AND ${LocalBooks.MAX_FILE_SIZE}
                    AND (f.autoUpload OR f.manual) AND b.favorite=1 AND b.source_id<>0""", listOf(id, account)) {
                    NovelKey(it.long(0)!!, it.text(1)!!)
                }.any { it !in hidden }
            }
        }
        val first = hidden().let { shelf -> database.transaction { allowed(it, shelf) } }
        return SourceFileConsent(first) {
            session() === owner && epoch == generation.get() && database.transactionNow { allowed(it, hidden()) } == first
        }
    }

    private suspend fun cloudFilesFingerprint(): String = database.transaction { sql ->
        sql.query(
            "SELECT id, fileSha256, fileSize FROM sync_novels WHERE fileSha256 IS NOT NULL ORDER BY id",
            emptyList(),
        ) { "${it.text(0)}:${it.text(1)}:${it.long(2)}" }.joinToString("|")
    }

    private suspend fun refreshStatus(
        account: String,
        locker: BookLockerRemote,
        fingerprint: String? = null,
    ): BookLockerStatus? = try {
        val owner = session()
        val epoch = generation.get()
        val currentFingerprint = fingerprint ?: cloudFilesFingerprint()
        locker.status().takeIf { owner === session() && owner?.accountId == account && epoch == generation.get() }?.also {
            lastFilesFingerprint = currentFingerprint
            statusDirty = false
            val trial = it.trial
            remember(account, it, trial)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.rethrowAccountFailure()
        null
    }

    /**
     * Imported books in the library that the service holds with no file, and no file queued for, but
     * those whose file left the cloud. It first notes which books have a file in the cloud, and which had
     * one and have none now.
     */
    private suspend fun eligible(account: String, book: Waiting): Boolean =
        visible(book.key) && features().sourceBookFiles && database.transaction { sql ->
            sql.query("""SELECT 1 FROM novel_files f JOIN books b USING(source_id,novel_url)
                WHERE f.novelId=? AND f.sha256=? AND f.uploadAccount=? AND f.size BETWEEN 1 AND ${LocalBooks.MAX_FILE_SIZE} AND (f.autoUpload OR f.manual)
                AND b.favorite=1""", listOf(book.id, book.hash, account)) { true }.isNotEmpty()
        }

    private suspend fun waiting(account: String, enabled: Boolean): List<Waiting> {
        val local = LocalBooks.SOURCE_ID
        val rows = database.transaction { sql ->
            sql.execute(
                "INSERT OR REPLACE INTO book_locker_files (account, novelId, state) SELECT ?, id, '$IN_CLOUD' FROM sync_novels " +
                    "WHERE sourceId = $local AND fileSha256 IS NOT NULL",
                listOf(account),
            )
            sql.execute(
                "UPDATE book_locker_files SET state = '$KEPT_LOCAL' WHERE account = ? AND state = '$IN_CLOUD' AND novelId IN " +
                    "(SELECT id FROM sync_novels WHERE sourceId = $local AND fileSha256 IS NULL)",
                listOf(account),
            )
            sql.query(
                """SELECT b.source_id,b.novel_url,COALESCE(b.override_title,json_extract(b.metadata,'$.title')),f.sha256,f.fileName
                    FROM books b JOIN sync_novels s ON s.sourceId=CASE WHEN b.source_id=0 THEN $local ELSE b.source_id END
                        AND s.url=b.novel_url LEFT JOIN novel_files f ON f.novelId=s.id
                    WHERE b.favorite=1 AND s.inLibrary=1 AND s.fileSha256 IS NULL AND (
                        (b.source_id=0 AND NOT EXISTS (SELECT 1 FROM book_locker_files k
                            WHERE k.account=? AND k.novelId=s.id AND k.state='$KEPT_LOCAL'))
                        OR (b.source_id<>0 AND ?=1 AND f.uploadAccount=? AND f.size BETWEEN 1 AND ${LocalBooks.MAX_FILE_SIZE} AND (f.autoUpload OR f.manual)))
                    ORDER BY b.rowid""",
                listOf(account, if (enabled) 1L else 0L, account),
            ) { Waiting(NovelKey(it.long(0)!!, it.text(1)!!), it.text(2), it.text(3), it.text(4)) }
        }.filter { if (it.hash == null) LocalBooks.parse(it.key.url) != null else visible(it.key) }
        if (rows.isEmpty()) return rows
        return SqlSyncStore(database).transaction {
            rows.filter { book ->
                val ref = RecordRef(RecordKind.NOVEL, book.id)
                queuedFor(ref, 0).none { (it.edit as? SyncEdit.PutNovel)?.file != null }
            }
        }
    }

    fun prepareBulk(keys: List<NovelKey>): List<NovelKey> = library.syncWrite { db ->
        val sql = JdbcSyncSql(db)
        keys.distinct().filter { key ->
            val id = DesktopLibraryMirror.syncNovelId(key) ?: return@filter false
            val held = visible(key) && sql.query("SELECT 1 FROM sync_novels WHERE id=? AND fileSha256 IS NOT NULL", listOf(id)) { true }.isNotEmpty()
            if (held) LockerShelf.tapped(sql, id)
            held
        }
    }

    suspend fun bulk(keys: List<NovelKey>) {
        val owner = session() ?: return
        for (key in keys) {
            if (session() !== owner) return
            if (!visible(key)) continue
            try {
                download(key.url, key.sourceId, bulk = true)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // This book failed. The rest of the selection is still wanted.
            }
        }
    }

    private suspend fun bulkMissing(key: NovelKey): Boolean {
        val id = DesktopLibraryMirror.syncNovelId(key) ?: return false
        return database.transaction { LockerShelf.missing(it, library, id).isNotEmpty() }
    }

    private suspend fun join(key: NovelKey, owner: SyncSession, open: ((() -> Boolean) -> Unit)?): Boolean? {
        val (sha, result) = downloads.takeOver(key) ?: return null
        if (session() !== owner || !visible(key)) return false
        if (result is BookFetchResult.Rests && result.reason == BookRest.Reason.WRONG_FILE) {
            set(key.slot, BookTransfer.Failed(BookFileProblem.DAMAGED, false))
            changed()
            return false
        }
        val current = capture(owner, key) ?: return false
        if (key.sourceId != 0L && current.initial.cloud?.sha256 != sha && current.initial.content == null) {
            // The tap follows a replacement, but cannot undo a removal or a later deletion.
            return bulkMissing(key) && fetchSource(key, owner, open, takeover = true)
        }
        if (result != BookFetchResult.Fetched) {
            val problem = when ((result as? BookFetchResult.Rests)?.reason) {
                BookRest.Reason.UNREADABLE -> BookFileProblem.UNREADABLE
                BookRest.Reason.GONE -> BookFileProblem.NOT_FOUND
                else -> BookFileProblem.FAILED
            }
            set(key.slot, BookTransfer.Failed(problem, false))
            return false
        }
        open?.invoke { library.syncWrite { current.current(JdbcSyncSql(it)) } }
        return true
    }

    suspend fun downloadSource(key: NovelKey, bulk: Boolean = false, open: ((() -> Boolean) -> Unit)? = null): Boolean {
        val running = session() ?: return false
        if (!visible(key)) return false
        if (bulk && !bulkMissing(key)) return false
        if (!bulk) library.tapLocker(key)
        return join(key, running, open) ?: fetchSource(key, running, open, takeover = false)
    }

    private suspend fun fetchSource(
        key: NovelKey, running: SyncSession, open: ((() -> Boolean) -> Unit)?, takeover: Boolean,
    ): Boolean {
        val request = capture(running, key) ?: run {
            if (session() === running) changed()
            return false
        }
        fun dismissed(): Boolean {
            if (open != null) throw DismissedDownload()
            return false
        }
        suspend fun waitingForSource(): Boolean {
            join(key, running, open)?.let { return it }
            // A manual Download may already have stored the file and still be publishing the library.
            val finished = transfers.first { it[key.slot] != BookTransfer.Downloading }
            if (!request.active() || !visible(key)) return dismissed()
            if (finished[key.slot] is BookTransfer.Failed) return false
            fun installed() = library.syncWrite { request.current(JdbcSyncSql(it), installed = true) }
            if (!installed()) return dismissed()
            open?.invoke(::installed)
            return true
        }
        if (transfers.value[key.slot] == BookTransfer.Downloading) return waitingForSource()
        if (request.initial.content != null || library.sourceOriginal(key) != null) return dismissed()
        val id = request.id
        val expected = request.initial.cloud ?: run {
            set(key.slot, BookTransfer.Failed(BookFileProblem.NOT_FOUND, upload = false))
            changed()
            return false
        }
        val title = library.book(key)?.novel?.title ?: return false
        while (true) {
            val current = transfers.value
            if (current[key.slot] == BookTransfer.Downloading) return waitingForSource()
            if (_transfers.compareAndSet(current, current + (key.slot to BookTransfer.Downloading))) break
        }
        touched()
        var failure: BookTransfer.Failed? = null
        try {
            failure = transfer(request, upload = false) {
                val target = library.lockerStage("epub")
                try {
                    downloadWithOneRetry(request, running) { it.download(id, target.toFile(), expected = expected) }
                    if (!request.active()) throw StaleTransfer()
                    withContext(Dispatchers.IO) {
                        try {
                            checkNotNull(library.keepSourceEpub(key, target, title, now(), automatic = takeover) {
                                val sql = JdbcSyncSql(it)
                                request.requireCurrent(sql)
                                if (takeover && LockerShelf.missing(sql, library, id).isEmpty()) throw StaleTransfer()
                            })
                        } catch (bad: IllegalArgumentException) {
                            throw UnreadableBookException(bad)
                        }
                    }
                    published()
                    open?.invoke { library.syncWrite { request.current(JdbcSyncSql(it), installed = true) } }
                } finally {
                    Files.deleteIfExists(target)
                }
            }
            if (failure?.problem == BookFileProblem.NOT_FOUND && request.active()) changed()
            if (!request.active()) return dismissed()
            return failure == null
        } catch (_: StaleTransfer) {
            return dismissed()
        } finally {
            if (request.active()) set(key.slot, failure)
        }
    }

    /**
     * Deletes the kept copy of a source book. When the person was warned of the Book Locker's state for a file
     * ([lastCopy]), [expected] is that file: if the one here is another by now, nothing is deleted.
     */
    suspend fun deleteDownload(key: NovelKey, expected: Pair<String, Long>? = null): Boolean {
        check(visible(key))
        if (expected != null && library.sourceFileIdentity(key) != expected) {
            set(key.slot, null)
            return false
        }
        if (key.sourceId == 0L) {
            val owner = session() ?: return false
            val ref = LocalBooks.parse(key.url) ?: return false
            if (key.url in deletedHere) return false
            val remote = try {
                kotlinx.coroutines.withTimeoutOrNull(LAST_COPY_WAIT) { lockers.use(owner) { it.prepareDownload(ref.novelId).file } }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (remote?.sha256 != ref.sha256 || session() !== owner || !visible(key) ||
                !library.deleteImportDownload(key, owner.accountId)) return false
        } else library.deleteSourceDownload(key)
        set(key.slot, null)
        published()
        return true
    }

    /** What the Book Locker holds of a book whose kept copy is to be deleted, as it matters to that. */
    enum class LastCopy(val wire: String) {
        /** The same file is there: nothing is lost. */
        SAME("same"),

        /** The Book Locker has no file for the book: this is the only copy. */
        ONLY("only"),

        /** The Book Locker holds another edition of the book. */
        OTHER("other"),

        /** The answer did not come. */
        UNKNOWN("unknown"),
    }

    /**
     * One fresh look at the Book Locker for the file here, which does not wait long: what the account has now, and not
     * what a sync once said. The caller keeps the file's hash and size with the answer: only that file is deleted.
     */
    suspend fun lastCopy(key: NovelKey): Pair<LastCopy, Pair<String, Long>?> {
        check(visible(key))
        val local = library.sourceFileIdentity(key)
        val running = session() ?: return LastCopy.UNKNOWN to local
        val id = SyncIds.novelId(key.sourceId, key.url)
        val answer = try {
            kotlinx.coroutines.withTimeoutOrNull(LAST_COPY_WAIT) { lockers.use(running) { it.prepareDownload(id) } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BookNotFoundException) {
            return LastCopy.ONLY to local
        } catch (_: Exception) {
            null
        } ?: return LastCopy.UNKNOWN to local
        val same = local != null && answer.file.sha256 == local.first && answer.file.size == local.second
        return (if (same) LastCopy.SAME else LastCopy.OTHER) to local
    }

    /**
     * Downloads the file of the book at [novelUrl] from the Book Locker and makes the book readable from
     * it, with the read state and the place to resume that sync holds. False, with the reason in
     * [transfers], when it could not; a file that arrived and could not be opened is not kept.
     */
    suspend fun download(novelUrl: String, sourceId: Long = 0L, bulk: Boolean = false): Boolean {
        if (sourceId != 0L) return downloadSource(NovelKey(sourceId, novelUrl), bulk)
        val key = LocalBooks.parse(novelUrl) ?: return false
        val running = session() ?: return false
        val local = NovelKey(0, novelUrl)
        if (!visible(local)) return false
        if (bulk && !bulkMissing(local)) return false
        if (!bulk) library.tapLocker(local)
        join(local, running, null)?.let { return it }
        val target = library.originalPlace(local) ?: return false
        val request = capture(running, NovelKey(0L, novelUrl)) ?: return false
        if (bulk && (request.initial.imported || request.initial.content != null)) return false
        // One download of a book at a time.
        while (true) {
            val current = _transfers.value
            if (current[novelUrl] == BookTransfer.Downloading) {
                join(local, running, null)?.let { return it }
                // Continue can also arrive while a manual Download is running.
                transfers.first { it[novelUrl] != BookTransfer.Downloading }
                if (session() !== running || !visible(local)) throw DismissedDownload()
                return library.hasBookText(local)
            }
            if (_transfers.compareAndSet(current, current + (novelUrl to BookTransfer.Downloading))) break
        }
        touched()
        val expected = request.initial.cloud
        val title = library.book(NovelKey(ANDROID_LOCAL_SOURCE_ID, novelUrl))?.novel?.title?.takeIf { it != novelUrl }
        val hadFile = request.initial.imported
        val staged = if (hadFile) target else {
            Files.createDirectories(target.parent)
            Files.createTempFile(target.parent, ".locker-", ".${key.format.wire}")
        }
        val outcome = try {
            transfer(request, upload = false) {
                val file = if (hadFile) expected else {
                    downloadWithOneRetry(request, running) { it.download(key.novelId, staged.toFile(), expected?.takeIf { file -> file.sha256 == key.sha256 }) }
                }
                val name = file?.fileName ?: title?.let { "$it.${key.format.wire}" }
                val book = withContext(Dispatchers.IO) {
                    try {
                        parseLocalBook(staged, name)
                    } catch (failure: Exception) {
                        throw UnreadableBookException(failure)
                    }
                }
                // Verified against the record already; the file named by its hash is the book.
                if (book.novel.url != novelUrl) throw BookFileMismatchException("The file is another book")
                withContext(Dispatchers.IO) { library.importDownloadedBook(book, now()) { request.requireCurrent(JdbcSyncSql(it)) } }
                published()
            }
        } catch (_: StaleTransfer) {
            return false
        } finally {
            if (!hadFile) Files.deleteIfExists(staged)
            if (request.active()) set(novelUrl, null)
        }
        if (!request.active()) return false
        set(novelUrl, outcome)
        if (outcome == null) {
            // Refresh usage if the locker status hasn't caught up with the downloaded file yet.
            val known = _status.value?.takeIf { it.account == running.accountId }
            val fingerprint = runCatching { cloudFilesFingerprint() }.getOrNull()
            val needsRefresh = known == null || statusDirty ||
                (fingerprint != null && lastFilesFingerprint != fingerprint) ||
                now() - known.at > STATUS_EVERY
            if (needsRefresh) {
                try {
                    lockers.use(running) { refreshStatus(running.accountId, it, fingerprint) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failure.rethrowAccountFailure()
                    // Best effort: the book downloaded cleanly even if the usage check failed.
                }
            }
        }
        return outcome == null
    }

    /** Deletes the Book Locker's copy of the book at [novelUrl]. The copy here and the novel stay. */
    suspend fun deleteFromCloud(novelUrl: String, sourceId: Long = 0L, displayedHash: String? = null): Boolean {
        val key = NovelKey(sourceId, novelUrl)
        val imported = if (sourceId == 0L) LocalBooks.parse(novelUrl) ?: return false else null
        val id = imported?.novelId ?: SyncIds.novelId(sourceId, novelUrl)
        val hash = imported?.sha256 ?: displayedHash ?: return false
        if (imported == null && !visible(key)) return false
        val running = session() ?: return false
        val request = capture(running, key) ?: return false
        var refresh = false
        set(key.slot, BookTransfer.Deleting)
        val outcome = transfer(request, upload = false, delete = true) {
            val deleted = try {
                lockers.use(running) { if (imported != null) it.deleteFile(id) else it.deleteFile(id, expectedSha256 = hash) }
            } catch (stale: BookFileChangedException) {
                refresh = true
                throw stale
            }
            _status.value?.takeIf { request.active() && it.account == running.accountId }?.let {
                remember(running.accountId, it.status.copy(bookBytes = deleted.bookBytes), it.trial)
            }
        }
        if (!request.active()) return false
        // Gone already is what was asked for.
        val done = outcome == null || outcome.problem == BookFileProblem.NOT_FOUND
        if (done) {
            storageFull = false
            // It stays out of the cloud until a person asks again.
            val applied = database.transaction { sql ->
                if (!request.current(sql) || request.initial.cloud?.sha256 != hash) return@transaction false
                sql.execute("UPDATE novel_files SET manual=0,autoUpload=0 WHERE novelId=? AND uploadAccount=?", listOf(id, running.accountId))
                sql.execute(
                    "INSERT OR REPLACE INTO book_locker_files (account, novelId, state) VALUES (?, ?, '$KEPT_LOCAL')",
                    listOf(running.accountId, id),
                )
                // What the service's record says now, before a pull brings it: no step reads the deleted file as there.
                sql.execute(
                    "UPDATE sync_novels SET fileSha256 = NULL, fileSize = NULL, fileFormat = NULL, fileMediaType = NULL, fileName = NULL " +
                        "WHERE id = ? AND fileSha256 = ?",
                    listOf(id, hash),
                )
                true
            }
            if (!applied || !request.active()) {
                if (request.active()) {
                    set(key.slot, null)
                    changed()
                }
                return false
            }
            lastFilesFingerprint = runCatching { cloudFilesFingerprint() }.getOrNull() ?: lastFilesFingerprint
            if (imported != null) deletedHere += novelUrl
            changed()
        }
        set(key.slot, if (done || refresh) null else outcome)
        if (refresh) changed()
        return done
    }

    /** Lets the file of the book at [novelUrl] go up, in a sync that starts at once: after a failure, or after it left the cloud. */
    suspend fun uploadAgain(novelUrl: String, sourceId: Long = 0L) {
        val key = NovelKey(sourceId, novelUrl)
        val id = if (sourceId == 0L) LocalBooks.parse(novelUrl)?.novelId ?: return else SyncIds.novelId(sourceId, novelUrl)
        val owner = session() ?: return
        val request = capture(owner, key) ?: return
        if (sourceId != 0L && !features().sourceBookFiles) return
        storageFull = false
        if (sourceId == 0L) deletedHere -= novelUrl
        val account = owner.accountId
        database.transaction { sql ->
            if (!request.current(sql)) return@transaction
            sql.execute("DELETE FROM book_locker_files WHERE account = ? AND novelId = ?", listOf(account, id))
            if (sourceId != 0L) {
                sql.execute("""DELETE FROM source_file_requests WHERE account=? AND novelId=?
                    AND sha256=(SELECT sha256 FROM novel_files WHERE novelId=?)""", listOf(account, id, id))
                sql.execute("UPDATE novel_files SET manual=1,uploadAccount=? WHERE novelId=? AND size BETWEEN 1 AND ${LocalBooks.MAX_FILE_SIZE}",
                    listOf(account, id))
            }
        }
        if (!request.active()) return
        set(key.slot, null)
        // It goes now, not with the next sync on the clock: a pull alone would leave it waiting to upload.
        uploadAsked()
    }

    /**
     * A download, once more when no answer came at all (a connection fault) and never otherwise: a store that refused
     * is not asked again. Everything is checked again first (the session, the book and the file it is about), because
     * the person may have changed it while the first request was on its way.
     */
    private suspend fun <T> downloadWithOneRetry(request: Transfer, running: SyncSession, fetch: suspend (BookLockerRemote) -> T): T {
        try {
            return lockers.use(running, fetch)
        } catch (fault: io.grimoire.reading.sync.BookTransferException) {
            if (fault.status != null || !request.active()) throw fault
            database.transaction(request::requireCurrent)
            return lockers.use(running, fetch)
        }
    }

    /** Runs [block], and says what went wrong in it, or null when nothing did. */
    private suspend fun transfer(request: Transfer, upload: Boolean, delete: Boolean = false, block: suspend () -> Unit): BookTransfer.Failed? {
        val account = request.owner.accountId
        val problem = try {
            block()
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (stale: StaleTransfer) {
            throw stale
        } catch (_: BookFileTooLargeException) {
            BookFileProblem.TOO_LARGE
        } catch (full: BookStorageExceededException) {
            if (!request.active()) return BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload)
            // What the service said of the locker comes with its refusal.
            val known = _status.value?.takeIf { it.account == account }
            if (known != null) {
                remember(account, known.status.copy(
                    bookBytes = full.bookBytes ?: known.status.bookBytes,
                    bookStorageLimitBytes = full.bookStorageLimitBytes ?: known.status.bookStorageLimitBytes,
                ), known.trial)
            } else if (full.bookBytes != null && full.bookStorageLimitBytes != null) {
                remember(account, BookLockerStatus(true, full.bookBytes, full.bookStorageLimitBytes))
            }
            // A limit of zero is no full Book Locker: the account's plan or trial ended.
            if (full.pause != null) BookFileProblem.PLAN_ENDED else BookFileProblem.STORAGE_FULL
        } catch (_: BookFileBlockedException) {
            BookFileProblem.BLOCKED
        } catch (_: BookLockerUnavailableException) {
            BookFileProblem.UNAVAILABLE
        } catch (_: BookNotFoundException) {
            BookFileProblem.NOT_FOUND
        } catch (_: BookFileMismatchException) {
            BookFileProblem.DAMAGED
        } catch (_: UnreadableBookException) {
            BookFileProblem.UNREADABLE
        } catch (_: BookLockerException) {
            BookFileProblem.FAILED
        } catch (failure: Exception) {
            if (request.active()) set(request.key.slot, null)
            failure.rethrowAccountFailure()
            BookFileProblem.FAILED
        }
        return BookTransfer.Failed(problem, upload, delete)
    }

    private class UnreadableBookException(cause: Throwable) : Exception(cause)

    internal companion object {
        /**
         * The name a book's file goes up with: its title and the format's extension. A path separator in a
         * title ("Fate/Zero") is part of the title, not a folder. As Android's `uploadName`.
         */
        fun uploadName(title: String?, novelUrl: String): String? {
            val format = LocalBooks.parse(novelUrl)?.format ?: return null
            val name = title?.replace('/', '-')?.replace('\\', '-')?.trim()?.ifEmpty { null } ?: return null
            return LocalBooks.fileName("$name.${format.wire}")
        }

        /** How long the look at the Book Locker before a deletion may take. */
        private const val LAST_COPY_WAIT = 5_000L

        private const val IN_CLOUD = "cloud"
        private const val KEPT_LOCAL = "local"

        /** How often an idle sync asks the service how full the locker is, for the account screen. */
        private const val STATUS_EVERY = 15 * 60_000L

        /** A problem of the locker or the network, not of one file. */
        private val STOPPING = setOf(
            BookFileProblem.STORAGE_FULL, BookFileProblem.PLAN_ENDED, BookFileProblem.UNAVAILABLE, BookFileProblem.FAILED,
        )
    }
}

/** The account's Book Locker and each imported book's file, for the window. */
internal fun bookLockerJson(status: BookLockerStatus?, views: Map<String, BookFileView>, trial: Boolean = false): JSONObject {
    val files = JSONObject()
    for ((url, view) in views) {
        val failed = view.transfer as? BookTransfer.Failed
        files.put(url, JSONObject()
            .put("local", view.local)
            .put("localMatchesCloud", view.localMatchesCloud)
            .put("inCloud", view.inCloud)
            .put("size", view.size)
            .put("cloudHash", view.cloudHash)
            .put("canUpload", view.canUpload)
            .put("read", view.read)
            .put("chapter", view.chapter)
            .put("keptLocal", view.keptLocal)
            .put("transfer", when (view.transfer) {
                BookTransfer.Uploading -> "uploading"
                BookTransfer.Downloading -> "downloading"
                BookTransfer.Deleting -> "deleting"
                else -> null
            })
            .put("problem", failed?.problem?.wire)
            .put("upload", failed?.upload)
            // Which request failed: a download and a delete both say upload = false.
            .put("delete", failed?.delete))
    }
    return JSONObject()
        .put("enabled", status?.enabled)
        .put("bookBytes", status?.bookBytes)
        .put("limitBytes", status?.bookStorageLimitBytes)
        .put("trial", trial)
        .put("maxFileBytes", LocalBooks.MAX_FILE_SIZE)
        .put("files", files)
}
