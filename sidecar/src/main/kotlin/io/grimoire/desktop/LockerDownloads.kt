package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/** One consumer owns the queue. A wake during a run causes a fresh look after it finishes. */
internal class LockerDownloads(
    private val database: DesktopSyncDatabase,
    private val library: LocalLibrary,
    private val lockers: BookLockers,
    private val session: () -> SyncSession?,
    private val online: () -> Boolean,
    private val available: () -> Boolean,
    private val now: () -> Long,
    private val random: () -> Double,
    private val space: () -> Long,
    private val sync: () -> Unit,
    private val publish: suspend () -> Unit,
    private val change: () -> Unit,
    private val claim: (NovelKey) -> Boolean,
    private val release: (NovelKey) -> Unit,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val generation = AtomicLong()
    @Volatile private var full = false
    private val running = kotlinx.coroutines.sync.Mutex()
    private var lastCall: Long? = null
    private var active: Flight? = null

    private class Flight(val key: NovelKey, val job: Job, val sha: String) {
        @Volatile var manual = false
        val result = CompletableDeferred<BookFetchResult>()
    }

    var enabled: Boolean
        get() = library.autoDownloadBookLocker()
        set(value) {
            library.setAutoDownloadBookLocker(value)
            if (!value) stop(false) else wake()
            change()
        }

    fun wake() { wake.trySend(Unit) }

    @Synchronized fun stop(signOut: Boolean) {
        generation.incrementAndGet()
        active?.takeIf { signOut || !it.manual }?.job?.cancel()
        full = false
        if (!signOut) wake()
    }

    suspend fun lowSpace(unlocked: Boolean): Boolean {
        if (!full || !enabled || !available()) return false
        return database.transaction { sql ->
            val synced = synced(sql)
            LockerShelf.missing(sql, library).any {
                BookFetchRule.isDue(it.book, now(), synced) && (unlocked || !library.isHiddenBook(it.key))
            }
        }
    }

    suspend fun complete(account: String) {
        database.transaction { sql ->
            if (ready(sql, account)) LockerShelf.complete(sql, now())
        }
        wake()
    }

    private fun ready(sql: SyncSql, account: String) = sql.query(
        "SELECT 1 FROM sync_state WHERE account=? AND fullResync=0 AND cursor IS NOT NULL", listOf(account),
    ) { true }.isNotEmpty()

    private fun synced(sql: SyncSql) = sql.query("SELECT synced FROM locker_queue", emptyList()) { it.long(0)!! }.single()

    suspend fun run() {
        wake()
        for (signal in wake) {
            try {
                val state = drain()
                change()
                val until = when (state) {
                    is BookFetchState.Paused -> state.until
                    is BookFetchState.Done -> state.again
                    else -> null
                }
                if (until != null) {
                    withTimeoutOrNull((until - now()).coerceAtLeast(1)) { wake.receive() }
                    wake()
                }
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (failure: Exception) {
                // Do not include the message or stack trace. Either can identify a hidden book.
                System.getLogger("Sync").log(System.Logger.Level.WARNING,
                    "Automatic Book Locker check failed (${failure.javaClass.simpleName})")
                delay(60_000)
                wake()
            }
        }
    }

    suspend fun drain(): BookFetchState {
        running.lock()
        try {
            return runOnce().also { full = it is BookFetchState.Full }
        } finally {
            running.unlock()
        }
    }

    private suspend fun runOnce(): BookFetchState {
        val owner = session() ?: return BookFetchState.Stopped
        val epoch = generation.get()
        if (!online() || !enabled || !available()) return BookFetchState.Stopped
        val last = database.transaction { sql ->
            if (session() !== owner || generation.get() != epoch || !ready(sql, owner.accountId)) return@transaction null
            val first = sql.query("SELECT firstRun FROM locker_queue", emptyList()) { it.long(0) }.single()
            if (first != null) {
                save(sql, BookFetchRule.beginning(first == 1L, now(), random()))
                sql.execute("UPDATE locker_queue SET firstRun=NULL")
            }
            synced(sql)
        } ?: return BookFetchState.Stopped
        return BookFetchQueue(Run(owner, epoch, last), now, random).run()
    }

    private fun save(sql: SyncSql, pause: FetchPause?) {
        sql.execute("UPDATE locker_queue SET reason=?,tries=?,since=?,untilTime=?",
            listOf(pause?.reason?.name, pause?.tries, pause?.since, pause?.until))
    }

    /** Null means no automatic request owns this book. */
    suspend fun takeOver(key: NovelKey): Pair<String, BookFetchResult>? {
        val flight = synchronized(this) {
            active?.takeIf { it.key == key }?.also { if (!it.job.isCancelled) it.manual = true }
        } ?: return null
        val result = flight.result.await()
        // A cancelled automatic transfer must first release its slot for the new manual request.
        return if (flight.manual) flight.sha to result else null
    }

    private inner class Run(val owner: SyncSession, val epoch: Long, val last: Long) : BookFetchShelf {
        private fun current() = session() === owner && generation.get() == epoch
        override suspend fun mayGoOn() = current() && online() && enabled && available()
        override fun syncedAt() = last
        override suspend fun freeBytes() = space()
        override suspend fun books() = database.transaction { sql -> LockerShelf.missing(sql, library).map { it.book } }
        override suspend fun pause() = database.transaction { sql ->
            sql.query("SELECT reason,tries,since,untilTime FROM locker_queue WHERE reason IS NOT NULL", emptyList()) {
                FetchPause(FetchPause.Reason.valueOf(it.text(0)!!), it.long(1)!!.toInt(), it.long(2)!!, it.long(3))
            }.firstOrNull()
        }
        override suspend fun setPause(pause: FetchPause?) {
            database.transaction { if (current() && ready(it, owner.accountId)) save(it, pause) }
        }

        private fun find(sql: SyncSql, wanted: WantedBook): LockerShelf.Missing? {
            if (session() !== owner || !ready(sql, owner.accountId)) return null
            return LockerShelf.missing(sql, library, wanted.novelId).singleOrNull()?.takeIf {
                it.file.sha256 == wanted.sha256 && it.file.size == wanted.size && BookFetchRule.isDue(it.book, now(), last)
            }
        }

        override suspend fun rest(book: WantedBook, rest: BookRest) {
            val stored = database.transaction { sql ->
                if (!current() || find(sql, book) == null) return@transaction false
                sql.execute("INSERT OR REPLACE INTO locker_rest VALUES(?,?,?,?,?,?,?)",
                    listOf(book.novelId, book.sha256, rest.reason.name, rest.tries, rest.since, rest.recordSeq, rest.detail))
                true
            }
            if (stored && rest.reason == BookRest.Reason.WRONG_FILE && rest.tries == 1) sync()
            change()
        }

        override suspend fun fetch(book: WantedBook): BookFetchResult = supervisorScope {
            val item = database.transaction { find(it, book) } ?: return@supervisorScope BookFetchResult.Skipped
            lateinit var flight: Flight
            val task = async(Dispatchers.IO, start = CoroutineStart.LAZY) { transfer(item, flight) }
            flight = Flight(item.key, task, book.sha256)
            synchronized(this@LockerDownloads) {
                if (!current() || !claim(item.key)) {
                    task.cancel()
                    return@supervisorScope BookFetchResult.Skipped
                }
                active = flight
            }
            var result: BookFetchResult = BookFetchResult.Stopped
            try {
                result = task.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
            } finally {
                synchronized(this@LockerDownloads) {
                    active = null
                    if (session() === owner) release(item.key)
                    flight.result.complete(result)
                }
            }
            when {
                flight.manual && result != BookFetchResult.Fetched -> BookFetchResult.Skipped
                result is BookFetchResult.Pauses && database.transaction { find(it, book) == null } -> BookFetchResult.Skipped
                else -> result
            }
        }

        private suspend fun transfer(item: LockerShelf.Missing, flight: Flight): BookFetchResult {
            val job = currentCoroutineContext().job
            val (key, file, wanted) = item
            fun valid(sql: SyncSql) {
                job.ensureActive()
                if (!flight.manual && (!current() || !enabled || !online() || !available())) throw CancellationException()
                if (find(sql, wanted) == null) throw Discard()
            }
            suspend fun beforeRequest() {
                if (!flight.manual) lastCall?.let { delay((BookFetchRule.SPACING_MILLIS - (now() - it)).coerceIn(0, BookFetchRule.SPACING_MILLIS)) }
                database.transaction { valid(it) }
                lastCall = now()
            }
            val path = try { library.lockerStage(file.format) } catch (_: java.io.IOException) { return BookFetchResult.Full }
            try {
                val response = LockerResponse()
                try {
                    withContext(response) {
                        lockers.use(owner) { remote ->
                            suspend fun get() = remote.download(wanted.novelId, path.toFile(), file, ::beforeRequest)
                            try {
                                get()
                            } catch (e: BookTransferException) {
                                if (e.status != 403) throw e
                                get()
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is TimeoutCancellationException && job.isActive) return BookFetchResult.Rests(BookRest.Reason.CUT_SHORT)
                    if (e is Discard || e is CancellationException) throw e
                    if (!online() || !current() || response.disconnected) return BookFetchResult.Stopped
                    if (generateSequence<Throwable>(e) { it.cause }.any { it is java.net.UnknownHostException || it is java.net.NoRouteToHostException })
                        return BookFetchResult.Stopped
                    val code = (e as? BookTransferException)?.status ?: response.status
                    if (code == 503) return BookFetchResult.Pauses(FetchPause.Reason.UNAVAILABLE, response.retryAfter)
                    if (code == 401) return BookFetchResult.Pauses(FetchPause.Reason.REFUSED)
                    if (code == 404) return BookFetchResult.Rests(BookRest.Reason.GONE)
                    val result = BookFetchResult.of(e)
                    return if (result is BookFetchResult.Pauses && response.retryAfter != null)
                        result.copy(retryAfterSeconds = response.retryAfter) else result
                }
                job.ensureActive()
                if (Files.size(path) != file.size || Files.newInputStream(path).use(LocalBooks::sha256) != file.sha256)
                    return BookFetchResult.Rests(BookRest.Reason.WRONG_FILE)
                val title = library.book(key)?.novel?.title ?: return BookFetchResult.Skipped
                if (key.sourceId == 0L) {
                    val parsed = try { runInterruptible { parseLocalBook(path, file.fileName ?: "$title.${file.format}") } }
                        catch (bad: Exception) {
                            job.ensureActive()
                            return BookFetchResult.Rests(BookRest.Reason.UNREADABLE, file.format)
                        }
                    if (parsed.novel.url != key.url) return BookFetchResult.Rests(BookRest.Reason.WRONG_FILE)
                    library.importDownloadedBook(parsed, now(), automatic = true) { valid(JdbcSyncSql(it)) }
                } else {
                    val parsed = try { runInterruptible { readSourceBook(path, file.sha256, key.url, title, library.hasLastingChapters(key)) } }
                        catch (bad: Exception) {
                            job.ensureActive()
                            return BookFetchResult.Rests(BookRest.Reason.UNREADABLE, file.format)
                        }
                    library.storeSourceEpub(key, parsed.novel, parsed.chapters, now(), path, file.sha256,
                        addresses = parsed.addresses, automatic = true) { valid(JdbcSyncSql(it)) } ?: return BookFetchResult.Skipped
                }
                publish()
                return BookFetchResult.Fetched
            } catch (_: Discard) {
                return BookFetchResult.Skipped
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return if (space() < BookFetchRule.KEPT_FREE_BYTES || e.message?.contains("SQLITE_FULL") == true)
                    BookFetchResult.Full else BookFetchResult.Rests(BookRest.Reason.CUT_SHORT)
            } finally {
                runCatching { Files.deleteIfExists(path) }
            }
        }
    }

    private class Discard : Exception()
}

/** Carry transport hints that are not part of the shared download exception. Only installed around an automatic request. */
internal class LockerResponse : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<LockerResponse>
    var status: Int? = null
    var retryAfter: Long? = null
    var disconnected = false

    fun received(code: Int, retry: String?) {
        status = code
        retryAfter = retry?.trim()?.toLongOrNull() ?: retry?.let {
            runCatching {
                val date = java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                (date.toEpochSecond() - java.time.Instant.now().epochSecond).coerceAtLeast(0)
            }.getOrNull()
        }
    }

    fun failed(e: Throwable) {
        disconnected = e is java.net.UnknownHostException || e is java.net.NoRouteToHostException
    }
}
