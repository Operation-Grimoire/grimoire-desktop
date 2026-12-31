package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.BookFileRefusal
import io.grimoire.reading.sync.BookFileTransport
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.DEFAULT_SEED_CHUNK_SIZE
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncTransport
import io.grimoire.reading.sync.cursorSeq
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Sync for one signed-in account: the library and its mirror, the engine, and the service over HTTP. */
internal class DesktopSyncClient(
    library: LocalLibrary,
    private val session: SyncSession,
    device: SyncDevice,
    /** False in offline mode: then nothing is sent, and no token is asked for. */
    online: () -> Boolean,
    /**
     * Wall time, and the monotonic time that shows how far the wall clock was moved since the service
     * last answered. The engine keeps the pair for this run only and the mirror stamps with it.
     */
    clock: SyncClock = SyncClock.SYSTEM,
    /** Imported books' files in the Book Locker, moved after each sync. Null: only the library syncs. */
    private val books: DesktopBookLocker? = null,
    /** Carries Book Locker files to and from their presigned addresses. */
    files: BookFileTransport = OnlineBookFileTransport(online),
    /** The chapter open in the reader. Its place here is not written by sync. */
    open: () -> ChapterKey? = { null },
    /** Display name of an extension source by 64-bit source id, for [NovelSnapshot.sourceName]. */
    sourceName: (Long) -> String? = { null },
    private val extensions: DesktopExtensionSync? = null,
) : SyncClient {
    private val accountId = session.accountId
    private val connection = CloudConnection(session, online)
    private val database = DesktopSyncDatabase(library)
    private val mirror: DesktopLibraryMirror = DesktopLibraryMirror(
        clock = clock, anchor = { engine.monotonicAnchor }, open = open, sourceName = sourceName,
    )
    private val store = SqlSyncStore(database, mirror)
    private val attachments = LockerSettlement(store, HttpSyncRemote(connection.session, connection))
    private val engine: SyncEngine = SyncEngine(accountId, device, attachments, attachments, clock,
        extensionsEnabled = { extensions?.active?.session === session && extensions.active?.enabled == true },
        // Asked at every dispatch of an edit that carries a source file, replay and token refresh included.
        sourceFileConsent = { edits -> books?.consent(accountId, edits.mapTo(HashSet()) { it.novelId }) ?: SourceFileConsent(emptySet()) })
    private val locker = io.grimoire.reading.sync.HttpBookLocker(connection.session, connection, files)
    private val preparing = Mutex()
    private var prepared = false

    /** The account behind this sync, over the same connection. */
    val account = DesktopAccountClient(connection, device) { database.transaction { LibraryAccount(it).deviceId(accountId) } }

    override suspend fun start() {
        extensions?.bind(session, engine)
    }

    override suspend fun stop() {
        extensions?.unbind(engine)
    }

    private suspend fun completed(report: SyncReport) = extensions?.afterPull(engine, report) ?: report

    private suspend fun ensurePrepared() {
        preparing.withLock {
            if (!prepared) {
                database.transaction { sql ->
                    val owner = LibraryAccount(sql)
                    owner.switchTo(accountId)?.let { throw AccountChoiceRequiredException(it) }
                    owner.claim(accountId)
                    mirror.install(sql)
                }
                // Makes the sync state the first time, which the stamps below need. It queues nothing.
                if (database.transaction { LibraryAccount(it).syncing() } == null) engine.queueChunked(emptyList())
                store.seedInChunks(step = mirror::seed)
                engine.retryRejected()
                prepared = true
            } else if (database.transaction(mirror::noted) > DEFAULT_SEED_CHUNK_SIZE) {
                // Such as a restored backup. The library is free for the app between two chunks.
                store.seedInChunks(step = mirror::seed)
            }
        }
    }

    /**
     * Sends what changed here, then takes what changed elsewhere, as [SyncEngine.sync] does, with its
     * failures. The first call starts noting changes to the library, queues the whole library if it
     * never synced, and asks again about the edits the service refused in an earlier run: an update
     * of the app or of the service may have settled them.
     *
     * Throws [AccountChoiceRequiredException], and changes nothing, when the library was last synced
     * with another account.
     */
    override suspend fun sync(): SyncReport {
        ensurePrepared()
        return try {
            completed(syncWithBookFiles(engine, accountId, books, locker))
        } catch (failure: SyncRemoteException) {
            failure.report?.let { completed(it) }
            throw failure
        }
    }

    /**
     * Pulls what changed elsewhere and sends nothing. Null before the first sync has prepared this
     * session, or while a push waits for its answer (which only [sync] settles).
     */
    override suspend fun fetch(): SyncReport? {
        if (!prepared) return null
        val report = engine.fetch() ?: return null
        books?.let { applyPulledBookFiles(it, report, accountId, locker) }
        return completed(report)
    }

    override suspend fun deviceId(): String? = database.transaction { LibraryAccount(it).deviceId(accountId) }

    override suspend fun cursorSeq(): Long? = cursorSeq(
        database.transaction { sql -> sql.query("SELECT cursor FROM sync_state WHERE id = 1 AND account = ?", listOf(accountId)) { it.text(0) }.firstOrNull() },
    )

    override fun takeLibraryWritten(): Boolean = mirror.takeWritten()

    override suspend fun unsent(): Boolean = engine.hasPending()

    /** The plan allows devices again: the account says so, and that is all this reads. */
    override suspend fun reactivated(): Boolean = (account.getAccount().entitledDevices ?: 0L) > 0L

    override fun close() = connection.close()
}

/**
 * One sync of [engine], then the Book Locker's turn ([DesktopBookLocker.upload]) with [locker]: the files
 * that wait go up, and when any did, a second sync has the service keep them at once. Nothing a file
 * does fails the library's sync: what the second sync could not send waits in the queue for the next.
 */
private val bookFilesLog: System.Logger = System.getLogger("Sync")

internal suspend fun applyPulledBookFiles(
    books: DesktopBookLocker,
    report: SyncReport,
    account: String? = null,
    locker: BookLockerRemote? = null,
) {
    books.synced(report, account)
    // A file failing never fails the library's sync. The log has the name of a failure and nothing else about it.
    try {
        books.restoreKept()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.rethrowAccountFailure()
        bookFilesLog.log(System.Logger.Level.WARNING, "Opening kept book files failed (${failure.javaClass.simpleName})")
    }
    if (account != null && locker != null) {
        try {
            books.refreshStatusIfNeeded(account, locker)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.rethrowAccountFailure()
            bookFilesLog.log(System.Logger.Level.WARNING, "Checking Book Locker usage failed (${failure.javaClass.simpleName})")
        }
    }
}

internal suspend fun syncWithBookFiles(
    engine: SyncEngine, account: String, books: DesktopBookLocker?, locker: BookLockerRemote,
): SyncReport {
    val report = try {
        engine.sync()
    } catch (failure: SyncRemoteException) {
        // At a rate limit or invalid push, reading-core already ran the pull: apply what it brought.
        failure.report?.let { pulled -> books?.let { applyPulledBookFiles(it, pulled, account, locker) } }
        throw failure
    }
    books ?: return report
    applyPulledBookFiles(books, report, account)
    suspend fun upload() = try {
        books.upload(account, locker) { engine.queue(it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.rethrowAccountFailure()
        bookFilesLog.log(System.Logger.Level.WARNING, "Book Locker uploads failed (${failure.javaClass.simpleName})")
        false
    }
    var result = report
    // A missing object can be uploaded once more. Each new attachment gets a fresh edit.
    repeat(2) {
        if (!upload()) return result
        val kept = try {
            engine.sync()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is SyncRemoteException) {
                failure.report?.let { applyPulledBookFiles(books, it, account, locker) }
                if (failure.failure == io.grimoire.reading.sync.RemoteFailure.SIGNED_OUT ||
                    failure.failure == io.grimoire.reading.sync.RemoteFailure.QUOTA_EXCEEDED) throw failure
            }
            bookFilesLog.log(System.Logger.Level.WARNING, "Sync after Book Locker uploads failed (${failure.javaClass.simpleName})")
            return result.copy(unsent = true)
        }
        applyPulledBookFiles(books, kept, account, locker)
        result = kept.copy(
            fileConflicts = result.fileConflicts + kept.fileConflicts,
            completedPull = result.completedPull || kept.completedPull,
            pushed = result.pushed + kept.pushed,
            pulled = result.pulled + kept.pulled,
            rejected = result.rejected + kept.rejected,
            fullResync = result.fullResync || kept.fullResync,
            hiddenLock = kept.hiddenLock ?: result.hiddenLock,
            fileRefusals = result.fileRefusals + kept.fileRefusals,
        )
        if (kept.fileRefusals.none { it.reason == BookFileRefusal.Reason.FILE_MISSING }) return result
    }
    return result
}

/** What this computer tells the service about itself. Its name is left out: the user has not been asked. */
internal fun syncDevice(appVersion: String, osName: String = System.getProperty("os.name").orEmpty()) = SyncDevice(
    when {
        osName.startsWith("Windows", ignoreCase = true) -> SyncDevice.Platform.DESKTOP_WINDOWS
        osName.startsWith("Mac", ignoreCase = true) || osName.startsWith("Darwin", ignoreCase = true) -> SyncDevice.Platform.DESKTOP_MACOS
        else -> SyncDevice.Platform.DESKTOP_LINUX
    },
    appVersion,
)

/**
 * The sync service reached with OkHttp. This is Android's `OkHttpSyncTransport`
 * (Operation-Grimoire/grimoire `app/.../data/sync/OkHttpSyncTransport.kt`).
 *
 * It follows no redirect. The service sends none, and one would take the library, and the sign-in
 * with it, to an address nobody checked. A redirect is returned as the answer it is.
 */
internal class OkHttpSyncTransport(client: OkHttpClient) : SyncTransport {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    /** A request that must go out once ([SyncHttpRequest.once]): it is not sent again after a fault, a 408 or a 503. */
    private val once = this.client.sendingOnce()

    override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
        // With no media type of its own, the body goes out under the header the request names.
        val body = request.body?.toByteArray(Charsets.UTF_8)?.toRequestBody(null)
        val call = (if (request.once) once else client).newCall(
            Request.Builder().url(request.url)
                .apply { request.headers.forEach { (name, value) -> header(name, value) } }
                .method(request.method, body)
                .build(),
        )
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        // Nobody waits for the answer of a sync that was cancelled: it is not read.
                        if (!continuation.isActive) return
                        val answer = try {
                            SyncHttpResponse(it.code, read(it), it.headers.toMap())
                        } catch (failure: Throwable) {
                            // Whatever went wrong, the sync hears of it. Left here, it would wait for ever.
                            if (continuation.isActive) continuation.resumeWithException(failure)
                            return
                        }
                        if (continuation.isActive) continuation.resume(answer)
                    }
                }
            })
        }
    }

    private fun read(response: Response): String {
        val body = response.body ?: return ""
        // More than any answer of the service's: this is something else, and not worth the memory.
        if (body.source().request(MAX_ANSWER + 1)) throw IOException("The answer is longer than $MAX_ANSWER bytes")
        return body.string()
    }

    private companion object {
        const val MAX_ANSWER = 16L * 1024 * 1024
    }
}
