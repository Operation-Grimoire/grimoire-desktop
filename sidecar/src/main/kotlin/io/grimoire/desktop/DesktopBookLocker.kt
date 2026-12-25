package io.grimoire.desktop

import io.grimoire.reading.NovelKey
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
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Why a book's file is not in the Book Locker, or could not come from it. As Android's `BookFileProblem`. */
enum class BookFileProblem(val wire: String) {
    /** Larger than the Book Locker takes (100 MB). */
    TOO_LARGE("tooLarge"),

    /** The account's Book Locker is full. */
    STORAGE_FULL("storageFull"),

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
    private val files: BookFileTransport = JdkBookFileTransport(),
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

/** Extracts whether a `GET /v1/account` payload reports an active trial (`billingStatus == "trialing"`). */
internal fun parseAccountTrial(body: String): Boolean = runCatching {
    val account = JSONObject(body).optJSONObject("account") ?: return false
    account.optString("billingStatus").equals("trialing", ignoreCase = true)
}.getOrDefault(false)

private fun isAccountPath(url: String): Boolean = runCatching {
    URI(url).path?.trimEnd('/') == "/v1/account"
}.getOrDefault(false)

/**
 * Wraps [HttpBookLocker] and observes `GET /v1/account` responses on the same transport so Desktop
 * knows whether the account is on a trial without adding any extra network request.
 */
internal class ObservingBookLocker(
    session: SyncSession,
    transport: SyncTransport,
    files: BookFileTransport,
) : BookLockerRemote {
    @Volatile var trial: Boolean? = null
        private set

    private val observing = SyncTransport { request ->
        transport.send(request).also { response ->
            if (request.method.equals("GET", ignoreCase = true) && response.status in 200..299 && isAccountPath(request.url)) {
                trial = parseAccountTrial(response.body)
            }
        }
    }

    private val delegate = HttpBookLocker(session, observing, files)

    override suspend fun status(): BookLockerStatus = delegate.status()

    override suspend fun prepareUpload(file: NovelFile) = delegate.prepareUpload(file)

    override suspend fun upload(file: NovelFile, open: () -> InputStream) = delegate.upload(file, open)

    override suspend fun prepareDownload(novelId: String) = delegate.prepareDownload(novelId)

    override suspend fun download(novelId: String, target: File, expected: NovelFile?) =
        delegate.download(novelId, target, expected)

    override suspend fun deleteFile(novelId: String) = delegate.deleteFile(novelId)
}

/** The Book Locker over HTTP, on a [CloudConnection] of its own for each request. */
internal fun httpBookLockers(online: () -> Boolean, files: BookFileTransport = OnlineBookFileTransport(online)) = object : BookLockers {
    override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T =
        CloudConnection(session, online).use { connection -> block(ObservingBookLocker(connection.session, connection, files)) }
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
    private val session: suspend () -> SyncSession?,
    /** Asks for a sync, after something changed the service's records. */
    private val changed: () -> Unit = {},
    /** Shows the window what the library holds now, after a book became readable. */
    private val published: suspend () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _transfers = MutableStateFlow<Map<String, BookTransfer>>(emptyMap())

    /** What each imported book's file is doing now, by novel URL. */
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

    private fun touched() = _version.update { it + 1 }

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

    /** Signed out, or another account signed in: what was known of the files belongs to the account before. */
    fun reset() {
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
            val kept = sql.query("SELECT url FROM book_locker_files WHERE account = ? AND state = '$KEPT_LOCAL'", listOf(account)) {
                it.text(0)!!
            }.toHashSet()
            sql.query(
                "SELECT b.novel_url, s.fileSha256, s.fileSize FROM books b LEFT JOIN sync_novels s ON s.sourceId = ? AND s.url = b.novel_url " +
                    "WHERE b.source_id = ? AND (b.novel_url GLOB 'epub:sha256:*' OR b.novel_url GLOB 'txt:sha256:*')",
                listOf(LocalBooks.SOURCE_ID, ANDROID_LOCAL_SOURCE_ID),
            ) { Triple(it.text(0)!!, it.text(1), it.long(2)) }.map { (url, cloud, cloudSize) -> Row(url, cloud, cloudSize, url in kept) }
        }
        val transfers = _transfers.value
        return withContext(Dispatchers.IO) {
            rows.mapNotNull { row ->
                val key = LocalBooks.parse(row.url) ?: return@mapNotNull null
                val original = library.importedOriginal(NovelKey(ANDROID_LOCAL_SOURCE_ID, row.url))
                if (row.cloud != key.sha256) deletedHere -= row.url
                val inCloud = row.cloud == key.sha256 && row.url !in deletedHere
                row.url to BookFileView(
                    local = original != null,
                    inCloud = inCloud,
                    size = original?.let { runCatching { Files.size(it) }.getOrNull() } ?: row.cloudSize,
                    transfer = transfers[row.url],
                    keptLocal = !inCloud && (row.kept || row.url in deletedHere),
                )
            }.toMap()
        }
    }

    private class Row(val url: String, val cloud: String?, val cloudSize: Long?, val kept: Boolean)

    /** What a sync's answer said of files the service refused. The rest of each edit went without its file. */
    fun synced(report: SyncReport) {
        for (refusal in report.fileRefusals) {
            val problem = when (refusal.reason) {
                BookFileRefusal.Reason.STORAGE_EXCEEDED -> {
                    storageFull = true
                    BookFileProblem.STORAGE_FULL
                }
                BookFileRefusal.Reason.FILE_BLOCKED -> BookFileProblem.BLOCKED
                BookFileRefusal.Reason.LOCKER_UNAVAILABLE -> BookFileProblem.UNAVAILABLE
                BookFileRefusal.Reason.INVALID_FILE -> BookFileProblem.DAMAGED
                BookFileRefusal.Reason.FILE_MISSING, BookFileRefusal.Reason.OTHER -> BookFileProblem.FAILED
            }
            set(refusal.file.novelUrl, BookTransfer.Failed(problem, upload = true))
        }
        touched()
    }

    /** A book that waits for its upload, as sync and this computer have it. */
    private class Waiting(val novelUrl: String, val title: String?)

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
        if (lastAccount != null && lastAccount != account) reset()
        lastAccount = account
        val waiting = waiting(account).filter { book ->
            // What failed waits for a person, or for the next start of the app, before it is tried again.
            val transfer = _transfers.value[book.novelUrl]
            (transfer !is BookTransfer.Failed || !transfer.upload) && original(book.novelUrl) != null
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
                val size = original(book.novelUrl)?.let { path -> withContext(Dispatchers.IO) { runCatching { Files.size(path) }.getOrNull() } } ?: 0L
                size in 1..LocalBooks.MAX_FILE_SIZE && status.fits(size)
            }
            if (!hasRoom) return false
            storageFull = false
        }
        var queued = false
        for (book in waiting) {
            val file = original(book.novelUrl) ?: continue
            val size = withContext(Dispatchers.IO) { Files.size(file) }
            val novelFile = LocalBooks.file(book.novelUrl, size, uploadName(book.title, book.novelUrl))
            if (novelFile == null) {
                set(book.novelUrl, BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true))
                continue
            }
            set(book.novelUrl, BookTransfer.Uploading)
            val outcome = transfer(account, upload = true) {
                // The name is the hash: a file that changed here is not the book's any more, and is not sent.
                val hash = withContext(Dispatchers.IO) { Files.newInputStream(file).use(LocalBooks::sha256) }
                if (hash != novelFile.sha256) throw BookFileMismatchException("The original here changed")
                // The locker answers that it holds these bytes even at its limit; otherwise a full one refuses before any byte goes.
                if (locker.upload(novelFile) { Files.newInputStream(file) }) {
                    // What it holds now, until the service next says.
                    _status.value?.takeIf { it.account == account }?.let { known ->
                        remember(account, known.status.copy(bookBytes = (known.status.bookBytes ?: 0L) + size), known.trial)
                    }
                }
            }
            if (outcome == null) {
                queue(SyncEdit.PutNovel(LocalBooks.parse(book.novelUrl)!!.novelId, LocalBooks.SOURCE_ID, book.novelUrl, file = novelFile))
                queued = true
                // Kept once the service answers the push that follows.
                set(book.novelUrl, null)
            } else {
                if (outcome.problem == BookFileProblem.STORAGE_FULL) {
                    storageFull = true
                }
                set(book.novelUrl, outcome)
                // The locker or the network is down: the rest would fail the same way.
                if (outcome.problem in STOPPING) break
            }
        }
        return queued
    }

    private suspend fun cloudFilesFingerprint(): String = database.transaction { sql ->
        sql.query(
            "SELECT id, fileSha256, fileSize FROM sync_novels WHERE sourceId = ? AND fileSha256 IS NOT NULL ORDER BY id",
            listOf(LocalBooks.SOURCE_ID),
        ) { "${it.text(0)}:${it.text(1)}:${it.long(2)}" }.joinToString("|")
    }

    private suspend fun refreshStatus(
        account: String,
        locker: BookLockerRemote,
        fingerprint: String? = null,
    ): BookLockerStatus? = try {
        val currentFingerprint = fingerprint ?: cloudFilesFingerprint()
        locker.status().also {
            lastFilesFingerprint = currentFingerprint
            statusDirty = false
            val trial = (locker as? ObservingBookLocker)?.trial ?: false
            remember(account, it, trial)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /**
     * Imported books in the library that the service holds with no file, and no file queued for, but
     * those whose file left the cloud. It first notes which books have a file in the cloud, and which had
     * one and have none now.
     */
    private suspend fun waiting(account: String): List<Waiting> {
        val local = LocalBooks.SOURCE_ID
        val rows = database.transaction { sql ->
            sql.execute(
                "INSERT OR REPLACE INTO book_locker_files (account, url, state) SELECT ?, url, '$IN_CLOUD' FROM sync_novels " +
                    "WHERE sourceId = $local AND fileSha256 IS NOT NULL",
                listOf(account),
            )
            sql.execute(
                "UPDATE book_locker_files SET state = '$KEPT_LOCAL' WHERE account = ? AND state = '$IN_CLOUD' AND url IN " +
                    "(SELECT url FROM sync_novels WHERE sourceId = $local AND fileSha256 IS NULL)",
                listOf(account),
            )
            sql.query(
                "SELECT b.novel_url, COALESCE(b.override_title, json_extract(b.metadata, '$.title')) FROM books b " +
                    "JOIN sync_novels s ON s.sourceId = $local AND s.url = b.novel_url " +
                    "WHERE b.favorite = 1 AND b.source_id = $ANDROID_LOCAL_SOURCE_ID AND s.inLibrary = 1 AND s.fileSha256 IS NULL " +
                    "AND NOT EXISTS (SELECT 1 FROM book_locker_files k WHERE k.account = ? AND k.url = b.novel_url AND k.state = '$KEPT_LOCAL') " +
                    "ORDER BY b.rowid",
                listOf(account),
            ) { Waiting(it.text(0)!!, it.text(1)) }
        }.filter { LocalBooks.parse(it.novelUrl) != null }
        if (rows.isEmpty()) return rows
        return SqlSyncStore(database).transaction {
            rows.filter { book ->
                val ref = RecordRef(RecordKind.NOVEL, LocalBooks.parse(book.novelUrl)!!.novelId)
                queuedFor(ref, 0).none { (it.edit as? SyncEdit.PutNovel)?.file != null }
            }
        }
    }

    private fun original(novelUrl: String): Path? = library.importedOriginal(NovelKey(ANDROID_LOCAL_SOURCE_ID, novelUrl))

    /**
     * Downloads the file of the book at [novelUrl] from the Book Locker and makes the book readable from
     * it, with the read state and the place to resume that sync holds. False, with the reason in
     * [transfers], when it could not; a file that arrived and could not be opened is not kept.
     */
    suspend fun download(novelUrl: String): Boolean {
        val key = LocalBooks.parse(novelUrl) ?: return false
        val running = session() ?: return false
        val target = library.originalPlace(NovelKey(ANDROID_LOCAL_SOURCE_ID, novelUrl)) ?: return false
        // One download of a book at a time.
        while (true) {
            val current = _transfers.value
            if (current[novelUrl] == BookTransfer.Downloading) return false
            if (_transfers.compareAndSet(current, current + (novelUrl to BookTransfer.Downloading))) break
        }
        touched()
        val expected = database.transaction { sql ->
            sql.query(
                "SELECT fileSha256, fileSize, fileFormat, fileMediaType, fileName FROM sync_novels WHERE id = ?", listOf(key.novelId),
            ) { row -> row.text(0)?.let { runCatching { NovelFile(it, row.long(1)!!, row.text(2)!!, row.text(3)!!, row.text(4)) }.getOrNull() } }
                .firstOrNull()
        }
        val title = library.book(NovelKey(ANDROID_LOCAL_SOURCE_ID, novelUrl))?.novel?.title?.takeIf { it != novelUrl }
        val hadFile = withContext(Dispatchers.IO) { Files.isRegularFile(target) }
        val outcome = try {
            transfer(running.accountId, upload = false) {
                val file = if (hadFile) expected else {
                    lockers.use(running) { it.download(key.novelId, target.toFile(), expected?.takeIf { file -> file.sha256 == key.sha256 }) }
                }
                val name = file?.fileName ?: title?.let { "$it.${key.format.wire}" }
                val book = withContext(Dispatchers.IO) {
                    try {
                        parseLocalBook(target, name)
                    } catch (failure: Exception) {
                        throw UnreadableBookException(failure)
                    }
                }
                // Verified against the record already; the file named by its hash is the book.
                if (book.novel.url != novelUrl) throw BookFileMismatchException("The file is another book")
                withContext(Dispatchers.IO) { library.importDownloadedBook(book, now()) }
                published()
            }
        } catch (cancelled: CancellationException) {
            // Do not leave a newly downloaded file behind when importing it was cancelled; the coroutine is cancelled already.
            if (!hadFile) withContext(NonCancellable + Dispatchers.IO) { runCatching { Files.deleteIfExists(target) } }
            set(novelUrl, null)
            throw cancelled
        }
        // A book whose file could not be opened stays cloud-only, so the user can try again.
        if (outcome != null && !hadFile) withContext(Dispatchers.IO) { runCatching { Files.deleteIfExists(target) } }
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
                } catch (_: Exception) {
                    // Best effort: the book downloaded cleanly even if the usage check failed.
                }
            }
        }
        return outcome == null
    }

    /**
     * Imported books that came from sync without chapters while their original is on this computer, such as
     * after an account switch kept the files: they open from it, as a download would leave them.
     */
    suspend fun restoreKept() {
        val urls = database.transaction { sql ->
            sql.query(
                "SELECT novel_url FROM books WHERE source_id = ? AND (novel_url GLOB 'epub:sha256:*' OR novel_url GLOB 'txt:sha256:*')",
                listOf(ANDROID_LOCAL_SOURCE_ID),
            ) { it.text(0)!! }
        }
        for (url in urls) {
            val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
            val kept = withContext(Dispatchers.IO) { library.importedOriginal(key) != null && library.book(key)?.chapters?.isEmpty() == true }
            if (kept) download(url)
        }
    }

    /** Deletes the Book Locker's copy of the book at [novelUrl]. The copy here and the novel stay. */
    suspend fun deleteFromCloud(novelUrl: String): Boolean {
        val key = LocalBooks.parse(novelUrl) ?: return false
        val running = session() ?: return false
        set(novelUrl, BookTransfer.Deleting)
        val outcome = transfer(running.accountId, upload = false, delete = true) {
            val deleted = lockers.use(running) { it.deleteFile(key.novelId) }
            _status.value?.takeIf { it.account == running.accountId }?.let {
                remember(running.accountId, it.status.copy(bookBytes = deleted.bookBytes), it.trial)
            }
        }
        // Gone already is what was asked for.
        val done = outcome == null || outcome.problem == BookFileProblem.NOT_FOUND
        if (done) {
            storageFull = false
            // It stays out of the cloud until a person asks again: the next sync would upload it.
            database.transaction { sql ->
                sql.execute(
                    "INSERT OR REPLACE INTO book_locker_files (account, url, state) VALUES (?, ?, '$KEPT_LOCAL')",
                    listOf(running.accountId, novelUrl),
                )
                // What the service's record says now, before a pull brings it: no step reads the deleted file as there.
                sql.execute(
                    "UPDATE sync_novels SET fileSha256 = NULL, fileSize = NULL, fileFormat = NULL, fileMediaType = NULL, fileName = NULL " +
                        "WHERE id = ? AND fileSha256 = ?",
                    listOf(key.novelId, key.sha256),
                )
            }
            lastFilesFingerprint = runCatching { cloudFilesFingerprint() }.getOrNull() ?: lastFilesFingerprint
            deletedHere += novelUrl
            changed()
        }
        set(novelUrl, if (done) null else outcome)
        return done
    }

    /** Lets the file of the book at [novelUrl] go up in the next sync: after a failure, or after it left the cloud. */
    suspend fun uploadAgain(novelUrl: String) {
        if (LocalBooks.parse(novelUrl) == null) return
        storageFull = false
        deletedHere -= novelUrl
        session()?.accountId?.let { account ->
            database.transaction { sql ->
                sql.execute("DELETE FROM book_locker_files WHERE account = ? AND url = ?", listOf(account, novelUrl))
            }
        }
        set(novelUrl, null)
        changed()
    }

    /** Runs [block], and says what went wrong in it, or null when nothing did. */
    private suspend fun transfer(account: String, upload: Boolean, delete: Boolean = false, block: suspend () -> Unit): BookTransfer.Failed? {
        val problem = try {
            block()
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BookFileTooLargeException) {
            BookFileProblem.TOO_LARGE
        } catch (full: BookStorageExceededException) {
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
            BookFileProblem.STORAGE_FULL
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
        } catch (_: Exception) {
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

        private const val IN_CLOUD = "cloud"
        private const val KEPT_LOCAL = "local"

        /** How often an idle sync asks the service how full the locker is, for the account screen. */
        private const val STATUS_EVERY = 15 * 60_000L

        /** A problem of the locker or the network, not of one file. */
        private val STOPPING = setOf(BookFileProblem.STORAGE_FULL, BookFileProblem.UNAVAILABLE, BookFileProblem.FAILED)
    }
}

/** The account's Book Locker and each imported book's file, for the window. */
internal fun bookLockerJson(status: BookLockerStatus?, views: Map<String, BookFileView>, trial: Boolean = false): JSONObject {
    val files = JSONObject()
    for ((url, view) in views) {
        val failed = view.transfer as? BookTransfer.Failed
        files.put(url, JSONObject()
            .put("local", view.local)
            .put("inCloud", view.inCloud)
            .put("size", view.size)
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
