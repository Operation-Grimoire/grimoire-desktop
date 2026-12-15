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
    val active: QueuedDownload? = null,
    val items: List<QueuedDownload> = emptyList(),
    val runnableQueued: Int = 0,
)

internal const val DOWNLOAD_QUEUE_PAGE_SIZE = 40
internal class ChapterDownloadUnavailable(message: String) : Exception(message)

/** Totals of one drain of the queue, from its first chapter until the queue empties, pauses or goes offline. */
data class DownloadRunSummary(val finishedAt: Long, val saved: Int, val failed: Int)

/** A single drainer owns network work. Pending entries stay durable until the body commits. */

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
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var drain: Job? = null
    private data class Active(val entry: QueuedDownload, val job: Job)
    @Volatile private var active: Active? = null
    @Volatile var draining: Boolean = false
        private set
    // Counted here because the queue deletes SAVED rows as soon as nothing is left queued.
    private val runSaved = AtomicInteger()
    private val runFailed = AtomicInteger()
    /** The last run that saved or failed at least one chapter. */
    @Volatile var lastRun: DownloadRunSummary? = null
        private set
    val activeEntry: QueuedDownload? get() = active?.entry
    val activeId: Long? get() = activeEntry?.id

    @Synchronized fun start() {
        if (drain?.isActive == true) return
        drain = scope.launch {
            for (signal in wakeups) {
                try {
                    while (online()) {
                        ensureActive()
                        val availableSources = sources()
                        val allowHidden = includeHidden()
                        val entry = library.nextDownload(availableSources, allowHidden)
                        if (entry == null) {
                            if (library.clearIdleDownloadProgress(availableSources, allowHidden)) changed()
                            break
                        }
                        if (!draining) {
                            runSaved.set(0)
                            runFailed.set(0)
                        }
                        draining = true
                        runOne(entry)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    log("Download queue stopped", failure)
                    reportError("Could not continue downloads")
                } finally {
                    if (draining) {
                        draining = false
                        val saved = runSaved.get()
                        val failed = runFailed.get()
                        // The client tells runs apart by finishedAt, so two runs in the same millisecond still differ.
                        val finishedAt = maxOf(System.currentTimeMillis(), (lastRun?.finishedAt ?: 0L) + 1)
                        if (saved + failed > 0) lastRun = DownloadRunSummary(finishedAt, saved, failed)
                        changed()
                    }
                }
            }
        }
        wake()
    }

    fun wake() { wakeups.trySend(Unit) }

    fun interrupt(id: Long? = null) {
        active?.takeIf { id == null || it.entry.id == id }?.job?.cancel()
    }

    @Synchronized fun stop(): Job? = drain?.also { it.cancel() }

    fun dispose() { scope.cancel() }

    private suspend fun runOne(entry: QueuedDownload) = supervisorScope {
        val child = async(start = CoroutineStart.LAZY) { download(entry) }
        active = Active(entry, child)
        changed()
        try {
            child.await()
        } catch (_: CancellationException) {
            // Pausing or cancelling one entry must not tear down the queue.
            currentCoroutineContext().ensureActive()
        } finally {
            active = null
            changed()
        }
    }

    private suspend fun download(entry: QueuedDownload) {
        val downloads = DownloadRepository(DesktopDownloadDao(library, entry.id))
        var attempt: DownloadAttempt? = null
        var fetched = false
        var saved = false
        try {
            if (!online()) return
            attempt = downloads.claim(entry.key) ?: run {
                library.failQueuedDownload(entry.id, "Chapter is unavailable or locked")
                runFailed.incrementAndGet()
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
                library.failQueuedDownload(entry.id, reason)
                runFailed.incrementAndGet()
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
