package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.storage.DownloadAttempt
import io.grimoire.reading.storage.DownloadFailure
import io.grimoire.reading.storage.DownloadRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

enum class QueuedDownloadStatus { QUEUED, FAILED, SAVED }

data class QueuedDownload(
    val id: Long,
    val key: ChapterKey,
    val bookTitle: String,
    val chapterTitle: String,
    val status: QueuedDownloadStatus,
    val error: String?,
)

data class DownloadQueueSnapshot(
    val paused: Boolean = false,
    val queued: Int = 0,
    val failed: Int = 0,
    val saved: Int = 0,
    val page: Int = 0,
    val pageCount: Int = 1,
    val items: List<QueuedDownload> = emptyList(),
    val runnableQueued: Int = 0,
    /** Every entry downloading now, oldest first. */
    val actives: List<QueuedDownload> = emptyList(),
) {
    /** The oldest entry downloading now. */
    val active: QueuedDownload? get() = actives.firstOrNull()
}

internal const val DOWNLOAD_QUEUE_PAGE_SIZE = 40
internal class ChapterDownloadUnavailable(message: String) : Exception(message)

/** Totals of one drain of the queue, from its first chapter until the queue empties, pauses or goes offline. */
data class DownloadRunSummary(val finishedAt: Long, val saved: Int, val failed: Int)

/** How many chapters download at once, as Android's "Parallel downloads" setting. */
internal val DOWNLOAD_CONCURRENCY_RANGE = 1..5

/**
 * One drainer owns network work and keeps up to [concurrency] entries downloading at once, each a distinct
 * queue row. Pending entries stay durable until the body commits.
 */
internal class DesktopDownloadWorker(
    private val library: LocalLibrary,
    dispatcher: CoroutineDispatcher,
    private val online: () -> Boolean,
    private val includeHidden: () -> Boolean,
    private val sources: () -> Set<Long>,
    private val fetch: suspend (QueuedDownload) -> List<NovelPage>?,
    private val save: suspend (DownloadRepository, DownloadAttempt, List<NovelPage>) -> Unit,
    private val changed: () -> Unit,
    private val reportError: (String) -> Unit,
    private val concurrency: () -> Int = { 1 },
    /** Called once a download has ended, whether it was saved, failed or was cancelled. */
    private val ended: (QueuedDownload) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var drain: Job? = null
    private data class Active(val entry: QueuedDownload, val job: Job)
    // Keyed by queue id, in claim order. Only the drainer adds; each download removes itself when it ends.
    private val active = java.util.Collections.synchronizedMap(LinkedHashMap<Long, Active>())
    // Entries whose failure could not be recorded. They are skipped until the run ends, so a broken store
    // cannot make the drainer refetch the same chapter in a loop.
    private val stalled: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile var draining: Boolean = false
        private set
    // Counted here because the queue deletes SAVED rows as soon as nothing is left queued.
    private val runSaved = AtomicInteger()
    private val runFailed = AtomicInteger()
    /** The last run that saved or failed at least one chapter. */
    @Volatile var lastRun: DownloadRunSummary? = null
        private set
    val activeEntries: List<QueuedDownload> get() = synchronized(active) { active.values.map { it.entry } }
    val activeIds: List<Long> get() = activeEntries.map { it.id }
    /** The oldest entry downloading now. */
    val activeEntry: QueuedDownload? get() = activeEntries.firstOrNull()
    val activeId: Long? get() = activeEntry?.id

    @Synchronized fun start() {
        if (drain?.isActive == true) return
        val previous = drain
        drain = scope.launch {
            // A stopped drainer may still be closing its run; let it finish before this one counts anything.
            previous?.join()
            try {
                supervisorScope {
                    for (signal in wakeups) fill(this)
                }
            } finally {
                // Stopping cancels every download with the drainer. supervisorScope returns only after they have all
                // finished, so the run they leave behind closes with its final counts.
                withContext(NonCancellable) { finishRun() }
            }
        }
        wake()
    }

    /** Starts queued entries until every slot is busy, and ends the run once nothing is left to start or finish. */
    private fun fill(downloads: CoroutineScope) {
        try {
            while (online()) {
                val limit = concurrency().coerceIn(DOWNLOAD_CONCURRENCY_RANGE)
                if (active.size >= limit) return
                val availableSources = sources()
                val allowHidden = includeHidden()
                val entry = library.nextDownload(availableSources, allowHidden, exclude = synchronized(active) { active.keys.toSet() } + stalled)
                if (entry == null) {
                    if (active.isEmpty() && library.clearIdleDownloadProgress(availableSources, allowHidden)) changed()
                    break
                }
                if (!draining) {
                    runSaved.set(0)
                    runFailed.set(0)
                    draining = true
                }
                launchOne(downloads, entry)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log("Download queue stopped", failure)
            reportError("Could not continue downloads")
        }
        if (active.isEmpty()) finishRun()
    }

    private fun finishRun() {
        stalled.clear()
        if (!draining) return
        draining = false
        val saved = runSaved.get()
        val failed = runFailed.get()
        // The client tells runs apart by finishedAt, so two runs in the same millisecond still differ.
        val finishedAt = maxOf(System.currentTimeMillis(), (lastRun?.finishedAt ?: 0L) + 1)
        if (saved + failed > 0) lastRun = DownloadRunSummary(finishedAt, saved, failed)
        changed()
    }

    fun wake() { wakeups.trySend(Unit) }

    /** Cancels the download of entry [id], or every download when null. */
    fun interrupt(id: Long? = null) = interruptWhere { id == null || it.id == id }

    /** Cancels every running download whose entry matches [matches]. */
    fun interruptWhere(matches: (QueuedDownload) -> Boolean) {
        // The predicates query the library, so they run outside the map's lock.
        val running = synchronized(active) { active.values.toList() }
        running.filter { matches(it.entry) }.forEach { it.job.cancel() }
    }

    @Synchronized fun stop(): Job? = drain?.also { it.cancel() }

    fun dispose() { scope.cancel() }

    private fun launchOne(downloads: CoroutineScope, entry: QueuedDownload) {
        val job = downloads.launch(start = CoroutineStart.LAZY) {
            try {
                download(entry)
            } catch (_: CancellationException) {
                // Pausing or cancelling one entry must not tear down the queue.
            } catch (failure: Exception) {
                // download() records source failures itself; this is the queue's own storage failing.
                stalled += entry.id
                log("Download queue stopped", failure)
                reportError("Could not continue downloads")
            } finally {
                ended(entry)
                active.remove(entry.id)
                changed()
                // A slot is free: start the next entry, or close the run.
                wake()
            }
        }
        active[entry.id] = Active(entry, job)
        changed()
        job.start()
    }

    private suspend fun download(entry: QueuedDownload) {
        val downloads = DownloadRepository(DesktopDownloadDao(library, entry.id))
        var attempt: DownloadAttempt? = null
        var fetched = false
        var saved = false
        try {
            if (!online()) return
            attempt = downloads.claim(entry.key) ?: run {
                if (library.failQueuedDownload(entry.id, "Chapter is unavailable or locked", entry.key.url)) runFailed.incrementAndGet()
                return
            }
            val pages = fetch(entry) ?: return
            fetched = true
            currentCoroutineContext().ensureActive()
            save(downloads, attempt, pages)
            saved = true
            runSaved.incrementAndGet()
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            log("Download failed for chapter ${entry.id}", failure)
            if (online()) {
                val reason = when {
                    fetched -> "Could not save this chapter locally"
                    failure is ChapterDownloadUnavailable -> checkNotNull(failure.message)
                    failure is TimeoutCancellationException || failure is SocketTimeoutException -> "The source timed out"
                    failure is CancellationException -> "The source interrupted the chapter download"
                    failure is IOException -> "Could not reach the source"
                    else -> "The source could not load this chapter"
                }
                if (library.failQueuedDownload(entry.id, reason, entry.key.url)) runFailed.incrementAndGet()
            }
        } finally {
            if (!saved && attempt != null) withContext(NonCancellable) {
                try { downloads.fail(attempt, DownloadFailure.ERROR) }
                catch (failure: Exception) { log("Could not release download attempt ${entry.id}", failure) }
            }
        }
    }

    private fun log(message: String, failure: Throwable) =
        System.getLogger("ChapterDownload").log(System.Logger.Level.WARNING, message, failure)
}
