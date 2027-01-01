package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.DownloadRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DownloadQueueTest {
    @get:Rule val temp = TemporaryFolder()

    private val key = NovelKey(42L, "/book")
    private val chapters = (1..4).map { Chapter("/c/$it", "Chapter $it", chapterNumber = it.toFloat(), locked = it == 4) }
    private val pages = listOf(NovelPage(0, PageContent.Text("Available offline.")))
    private val sources = setOf(42L)

    @Test
    fun pausedBatchSurvivesRestartAndRetriesOnlyTheFailedChapter() = runBlocking {
        val dir = temp.newFolder().toPath()
        val secondStarted = CompletableDeferred<Unit>()
        val requested = listOf("/c/1", "/c/2", "/c/3", "/c/4", "/missing", "/c/1")
        LocalLibrary(dir).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to requested))
            library.enqueueDownloads(mapOf(key to requested))
            assertEquals(3, library.downloadQueue(0, null, true).queued)
            val first = worker(library) { entry ->
                if (entry.key.url == "/c/2") {
                    secondStarted.complete(Unit)
                    awaitCancellation()
                }
                pages
            }
            first.start()
            try {
                withTimeout(5_000) { secondStarted.await() }
                library.setDownloadsPaused(true)
                first.interrupt()
                awaitUntil { first.activeId == null }
                val paused = library.downloadQueue(0, null, true)
                assertTrue(paused.paused)
                assertEquals(2, paused.queued)
                assertEquals(1, paused.saved)
                assertNull(library.activeAttempt(chapter("/c/2")))
            } finally {
                first.stop()?.join()
                first.dispose()
            }
        }

        LocalLibrary(dir).use { library ->
            assertTrue(library.downloadQueue(0, null, true).paused)
            assertNull(library.nextDownload(sources, true))
            assertEquals(pages, library.downloaded(chapter("/c/1")))
            val failSecond = AtomicBoolean(true)
            val attempted = CopyOnWriteArrayList<String>()
            val next = worker(library) { entry ->
                attempted.add(entry.key.url)
                if (entry.key.url == "/c/2" && failSecond.getAndSet(false)) error("Source returned no chapter")
                pages
            }
            next.start()
            try {
                library.setDownloadsPaused(false)
                next.wake()
                awaitUntil {
                    val snapshot = library.downloadQueue(0, next.activeId, true)
                    snapshot.queued == 0 && snapshot.failed == 1 && next.activeId == null
                }
                assertEquals(listOf("/c/2", "/c/3"), attempted.toList())
                assertEquals(pages, library.downloaded(chapter("/c/3")))
                val failed = library.downloadQueue(0, null, true).items.single()
                assertEquals("/c/2", failed.key.url)
                assertEquals(QueuedDownloadStatus.FAILED, failed.status)
                library.retryDownload(failed.id, true)
                next.wake()
                awaitUntil { library.downloaded(chapter("/c/2")) == pages && next.activeId == null }
                assertEquals(listOf("/c/2", "/c/3", "/c/2"), attempted.toList())
                assertTrue(library.downloadQueue(0, null, true).items.isEmpty())
            } finally {
                next.stop()?.join()
                next.dispose()
            }
        }
    }

    @Test
    fun pauseAndCancellationRejectLateWritesWithoutDeletingSavedChapters() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            val saved = DownloadRepository(DesktopDownloadDao(library))
            val existing = checkNotNull(saved.claim(chapter("/c/1")))
            assertTrue(saved.commit(existing, pages) is DownloadCommit.Committed)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2")), addToLibrary = true)
            val entry = checkNotNull(library.nextDownload(sources, true))
            assertEquals("/c/2", entry.key.url)
            val queued = DownloadRepository(DesktopDownloadDao(library, entry.id))
            val attempt = checkNotNull(queued.claim(entry.key))

            library.setDownloadsPaused(true)
            assertTrue(queued.commit(attempt, pages) is DownloadCommit.NotApplied)
            library.setDownloadsPaused(false)
            assertTrue(library.cancelDownload(entry.id, true))
            assertTrue(queued.commit(attempt, pages) is DownloadCommit.NotApplied)
            assertNull(library.downloaded(entry.key))
            assertEquals(pages, library.downloaded(chapter("/c/1")))
            assertFalse(checkNotNull(library.book(key)).favorite)

            library.enqueueDownloads(mapOf(key to listOf("/c/2")), addToLibrary = true)
            val retry = checkNotNull(library.nextDownload(sources, true))
            val request = DownloadRepository(DesktopDownloadDao(library, retry.id))
            assertTrue(request.commit(checkNotNull(request.claim(retry.key)), pages) is DownloadCommit.Committed)
            assertTrue(checkNotNull(library.book(key)).favorite)
        }
    }

    @Test
    fun reopeningResumesAnUnpausedEntryWithAnInterruptedClaim() = runBlocking {
        val dir = temp.newFolder().toPath()
        val entry = LocalLibrary(dir).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1")))
            val queued = checkNotNull(library.nextDownload(sources, true))
            val downloads = DownloadRepository(DesktopDownloadDao(library, queued.id))
            assertNotNull(downloads.claim(queued.key))
            queued
        }

        LocalLibrary(dir).use { library ->
            assertEquals(entry, library.nextDownload(sources, true))
            assertNull(library.activeAttempt(entry.key))
            val resumed = worker(library) { pages }
            resumed.start()
            try {
                awaitUntil { library.downloaded(entry.key) == pages && resumed.activeId == null }
                assertTrue(library.downloadQueue(0, null, true).items.isEmpty())
            } finally {
                resumed.stop()?.join()
                resumed.dispose()
            }
        }
    }

    @Test
    fun oneCheckHoldsOnlyItsSourceAndVerificationDrainsTheRemainingHundred() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val many = (1..109).map { Chapter("/c/$it", "Chapter $it", chapterNumber = it.toFloat()) }
            val other = NovelKey(91, "/other")
            library.remember(key, Novel(key.url, "Story", Language.EN), many)
            library.remember(other, Novel(other.url, "Other", Language.EN), chapters)
            library.enqueueDownloads(linkedMapOf(key to many.map { it.url }, other to listOf("/c/1")))
            val checks = BrowserChallenges()
            val attempts = AtomicInteger()
            val worker = DesktopDownloadWorker(library, Dispatchers.IO, { true }, { false }, { setOf(42L, 91L) },
                fetch = { entry ->
                    if (entry.key.novel == key && attempts.incrementAndGet() == 10) {
                        assertEquals("/c/10", entry.key.url)
                        throw java.io.IOException("wrapped", BrowserCheckRequired("https://example.org/check"))
                    }
                    pages
                },
                save = { repo, attempt, body -> check(repo.commit(attempt, body) is DownloadCommit.Committed) },
                changed = {}, reportError = { error(it) }, challenges = checks, paceMillis = 1)
            worker.start()
            try {
                awaitUntil { library.downloaded(ChapterKey(other, "/c/1")) == pages && worker.activeId == null }
                assertEquals(10, attempts.get())
                assertEquals(100, library.downloadQueue(0, null, true).queued)
                assertEquals(0, library.downloadQueue(0, null, true).failed)
                assertEquals("queue.verify", worker.notice(42))
                assertTrue(checks.state.value!!.retryable)
                assertTrue(checks.retry())
                assertFalse(checks.retry())
                withTimeout(20_000) { while (library.downloadQueue(0, null, true).queued > 0) delay(20) }
                assertEquals(110, attempts.get())
                assertEquals(0, library.downloadQueue(0, null, true).failed)
                assertNull(checks.state.value)
            } finally {
                worker.stop()?.join()
                worker.dispose()
            }
        }
    }

    @Test
    fun anIdleVerifiedSourceReturnsToParallelDownloadsAfterTheRepeatWindow() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1")))
            val checks = BrowserChallenges()
            val first = AtomicBoolean(true)
            val release = CompletableDeferred<Unit>()
            val next = DesktopDownloadWorker(library, Dispatchers.IO, { true }, { false }, { sources },
                fetch = { entry ->
                    if (first.getAndSet(false)) throw BrowserCheckRequired("https://example.org/check")
                    if (entry.key.url != "/c/1") release.await()
                    pages
                },
                save = { repo, attempt, body -> check(repo.commit(attempt, body) is DownloadCommit.Committed) },
                changed = {}, reportError = { error(it) }, challenges = checks, concurrency = { 2 },
                paceMillis = 5, verificationWindowMillis = 150)
            next.start()
            try {
                awaitUntil { checks.state.value?.retryable == true }
                assertTrue(checks.retry())
                awaitUntil { library.downloaded(chapter("/c/1")) == pages && next.activeId == null }
                delay(350)
                library.enqueueDownloads(mapOf(key to listOf("/c/2", "/c/3")))
                next.wake()
                awaitUntil { next.activeIds.size == 2 }
                release.complete(Unit)
                awaitUntil { library.book(key)!!.downloaded.size == 3 }
            } finally {
                next.stop()?.join()
                next.dispose()
            }
        }
    }

    @Test
    fun immediateSecondCheckSlowsTheSourceAndReportsRateLimiting() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1")))
            val checks = BrowserChallenges()
            val attempts = AtomicInteger()
            val worker = DesktopDownloadWorker(library, Dispatchers.IO, { true }, { false }, { sources },
                fetch = {
                    if (attempts.incrementAndGet() <= 2) throw BrowserCheckRequired("https://example.org/check")
                    pages
                },
                save = { repo, attempt, body -> check(repo.commit(attempt, body) is DownloadCommit.Committed) },
                changed = {}, reportError = { error(it) }, challenges = checks, paceMillis = 25)
            worker.start()
            try {
                repeat(2) {
                    awaitUntil { checks.state.value?.retryable == true }
                    assertTrue(checks.retry())
                }
                assertEquals("queue.limited", worker.notice(42))
                delay(100)
                assertEquals(2, attempts.get())
                awaitUntil { library.downloaded(chapter("/c/1")) == pages }
            } finally {
                worker.stop()?.join()
                worker.dispose()
            }
        }
    }

    @Test
    fun verificationDoesNotRetryAnotherFailedWholeBook() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val other = NovelKey(key.sourceId, "/other")
            for (book in listOf(key, other)) {
                library.remember(book, Novel(book.url, "Story", Language.EN), emptyList())
                library.enqueueEpub(book)
            }
            val checks = BrowserChallenges()
            val otherStarted = CompletableDeferred<Unit>()
            val worker = DesktopDownloadWorker(library, Dispatchers.IO, { true }, { false }, { sources },
                fetch = { error("Unexpected chapter") }, save = { _, _, _ -> error("Unexpected save") },
                changed = {}, reportError = {}, concurrency = { 2 }, challenges = checks, epub = { entry ->
                    if (entry.key.novel == key) {
                        otherStarted.await()
                        throw BrowserCheckRequired("https://example.org/check")
                    }
                    otherStarted.complete(Unit)
                    awaitUntil { checks.state.value?.retryable == true }
                    throw EpubFailure("invalid_epub")
                })
            worker.start()
            try {
                awaitUntil { checks.state.value != null && worker.activeId == null }
                val queue = library.downloadQueue(0, null, true)
                assertEquals(1, queue.queued)
                assertEquals(1, queue.failed)
                assertEquals("queue.verify", worker.notice(key.sourceId))
            } finally {
                worker.stop()?.join()
                worker.dispose()
            }
        }
    }

    @Test
    fun parallelFailuresDoNotSpendAnotherChaptersRetryBudget() = runBlocking {
        assertEquals(900_000L, SourceHttpFailure(429, "999999999").delayMillis)
        assertEquals(900_000L, SourceHttpFailure(503, "Fri, 01 Jan 2100 00:00:00 GMT").delayMillis)
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val batch = (1..5).map { Chapter("/c/$it", "Chapter $it") }
            library.remember(key, Novel(key.url, "Story", Language.EN), batch)
            library.enqueueDownloads(mapOf(key to batch.map { it.url }))
            val attempted = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
            val firstWave = CompletableDeferred<Unit>()
            val next = worker(library, concurrency = { 5 }) { entry ->
                if (attempted.add(entry.id)) {
                    if (attempted.size == 5) firstWave.complete(Unit)
                    firstWave.await()
                    throw SourceHttpFailure(429, null)
                }
                pages
            }
            next.start()
            try {
                awaitUntil { library.downloadQueue(0, null, true).queued == 0 }
                assertEquals(0, library.downloadQueue(0, null, true).failed)
                assertEquals(5, library.book(key)!!.downloaded.size)
            } finally {
                next.stop()?.join()
                next.dispose()
            }
        }
    }

    @Test
    fun httpRetriesWaitForTheSourceAndRecover() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1")))
            val requests = CopyOnWriteArrayList<Long>()
            val next = worker(library) {
                requests += System.nanoTime()
                when (requests.size) {
                    1 -> throw SourceHttpFailure(429, "1")
                    2 -> throw SourceHttpFailure(503, null)
                    else -> pages
                }
            }
            next.start()
            try {
                awaitUntil { library.downloaded(chapter("/c/1")) == pages }
                assertEquals(3, requests.size)
                assertTrue(requests[1] - requests[0] >= 990_000_000)
            } finally {
                next.stop()?.join()
                next.dispose()
            }
        }
    }

    @Test
    fun sourceTimeoutRetriesBeforeHoldingTheSource() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            val unavailable = NovelKey(91L, "/unavailable")
            library.remember(unavailable, Novel(unavailable.url, "Missing source", Language.EN), chapters)
            library.enqueueDownloads(linkedMapOf(key to listOf("/c/1", "/c/2"), unavailable to listOf("/c/3")))
            val attempted = CopyOnWriteArrayList<String>()
            val next = worker(library) { entry ->
                attempted += entry.key.url
                if (entry.key.url == "/c/1") withTimeout(30) { awaitCancellation() }
                pages
            }
            next.start()
            try {
                awaitUntil { library.downloaded(chapter("/c/2")) == pages && !next.draining }
                assertEquals(listOf("/c/1", "/c/1", "/c/1", "/c/2"), attempted.toList())
                assertNull(library.activeAttempt(chapter("/c/1")))
                val queue = library.downloadQueue(0, null, true)
                assertEquals(1, queue.failed)
                assertEquals("The source timed out", queue.items.first().error)
                assertEquals(1, queue.queued)
                assertEquals(unavailable, queue.items.last().key.novel)
                assertEquals(0, queue.saved)
            } finally {
                next.stop()?.join()
                next.dispose()
            }
        }
    }

    @Test
    fun eachRunReportsItsOwnSavedAndFailedTotals() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2", "/c/3")))
            val next = worker(library) { entry ->
                if (entry.key.url == "/c/2") throw ChapterDownloadUnavailable("Unavailable")
                pages
            }
            next.start()
            try {
                awaitUntil { next.lastRun != null && !next.draining }
                // The queue drops SAVED rows once nothing is queued, so only the worker still knows the last save.
                assertEquals(0, library.downloadQueue(0, null, true).saved)
                assertEquals(2, next.lastRun!!.saved)
                assertEquals(1, next.lastRun!!.failed)

                val first = next.lastRun
                library.retryAllFailedDownloads(true)
                next.wake()
                awaitUntil { next.lastRun !== first && !next.draining }
                assertEquals(0, next.lastRun!!.saved)
                assertEquals(1, next.lastRun!!.failed)
            } finally {
                next.stop()?.join()
                next.dispose()
            }
        }
    }

    @Test
    fun onlyRunnableChaptersContributeToProgress() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            val unavailable = NovelKey(91L, "/unavailable")
            library.remember(unavailable, Novel(unavailable.url, "Missing source", Language.EN), chapters)
            library.enqueueDownloads(linkedMapOf(key to listOf("/c/1", "/c/2"), unavailable to listOf("/c/3")))
            val failed = checkNotNull(library.nextDownload(sources, true))
            library.failQueuedDownload(failed.id, "The source timed out")
            val active = checkNotNull(library.nextDownload(sources, true))
            val queue = library.downloadQueue(0, active.id, true, sources)
            assertEquals(2, queue.queued)
            assertEquals(1, queue.failed)
            assertEquals(1, queue.runnableQueued)
            assertEquals("/c/2", queue.active?.key?.url)
        }
    }

    @Test
    fun queuePagesClampAndStayInOrderAtPageBoundaries() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val many = (1..DOWNLOAD_QUEUE_PAGE_SIZE + 1).map { Chapter("/chapter/$it", "Chapter $it") }
            library.remember(key, Novel(key.url, "Story", Language.EN), many)
            library.enqueueDownloads(mapOf(key to many.dropLast(1).map { it.url }))
            val fullPage = library.downloadQueue(1, null, true)
            assertEquals(1, fullPage.pageCount)
            assertEquals(0, fullPage.page)
            assertEquals(many.dropLast(1).map { it.url }, fullPage.items.map { it.key.url })

            library.enqueueDownloads(mapOf(key to listOf(many.last().url)))
            val secondPage = library.downloadQueue(1, null, true)
            assertEquals(2, secondPage.pageCount)
            assertEquals(1, secondPage.page)
            assertEquals(many.last().url, secondPage.items.single().key.url)
            assertEquals(secondPage, library.downloadQueue(Int.MAX_VALUE, null, true))
        }
    }

    @Test
    fun deletingAnInFlightDownloadRemovesTheRequestAndRejectsLateWrites() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2")))
            val entry = checkNotNull(library.nextDownload(sources, true))
            val downloads = DownloadRepository(DesktopDownloadDao(library, entry.id))
            val attempt = checkNotNull(downloads.claim(entry.key))

            library.deleteDownload(entry.key)

            assertNull(library.activeAttempt(entry.key))
            assertTrue(downloads.commit(attempt, pages) is DownloadCommit.NotApplied)
            assertNull(library.downloaded(entry.key))
            assertEquals("/c/2", library.nextDownload(sources, true)?.key?.url)
            assertEquals("/c/2", library.downloadQueue(0, entry.id, true).items.single().key.url)
        }
    }

    @Test
    fun lockedShelfIsExcludedFromQueueCountsControlsAndNextChapter() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            val shelf = library.ensureCategory("Private", hidden = true)
            library.updateBookMetadata(key) { it.copy(categoryId = shelf) }
            val publicKey = NovelKey(key.sourceId, "/public")
            library.remember(publicKey, Novel(publicKey.url, "Public title", Language.EN), chapters)
            library.enqueueDownloads(linkedMapOf(key to listOf("/c/1"), publicKey to listOf("/c/2")))
            val privateEntry = checkNotNull(library.nextDownload(sources, true))
            val visible = library.downloadQueue(0, privateEntry.id, false)
            assertNull(visible.active)
            assertEquals(1, visible.queued)
            assertEquals(publicKey, visible.items.single().key.novel)
            assertEquals(publicKey, library.nextDownload(sources, false)?.key?.novel)
            assertFalse(library.cancelDownload(privateEntry.id, false))
            library.failQueuedDownload(privateEntry.id, "Private error")
            assertEquals(0, library.retryDownload(privateEntry.id, false))
            assertEquals(0, library.downloadQueue(0, null, false).failed)
            assertEquals(1, library.downloadQueue(0, null, true).failed)
        }
    }

    @Test
    fun versionSevenMigrationKeepsOfflineContentAndCreatesQueue() = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            remember(library)
            val downloads = DownloadRepository(DesktopDownloadDao(library))
            assertTrue(downloads.commit(checkNotNull(downloads.claim(chapter("/c/1"))), pages) is DownloadCommit.Committed)
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE download_queue")
            db.execute("PRAGMA user_version=7")
        }
        LocalLibrary(dir).use { library ->
            val importedPath = dir.resolve("Imported.txt")
            Files.writeString(importedPath, "Imported text")
            val imported = library.importLocalBook(parseLocalBook(importedPath), 1L)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2"), imported.key to imported.chapters.map { it.url }))
            assertEquals(pages, library.downloaded(chapter("/c/1")))
            assertEquals(chapter("/c/2"), library.downloadQueue(0, null, true).items.single().key)
        }
    }

    @Test
    fun parallelDownloadsRunDistinctEntriesUpToTheSetting() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2", "/c/3")))
            val limit = AtomicInteger(2)
            val running = AtomicInteger()
            val peak = AtomicInteger()
            val release = CompletableDeferred<Unit>()
            val attempted = CopyOnWriteArrayList<String>()
            val parallel = worker(library, concurrency = { limit.get() }) { entry ->
                attempted.add(entry.key.url)
                peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                try { release.await() } finally { running.decrementAndGet() }
                pages
            }
            parallel.start()
            try {
                awaitUntil { attempted.size == 2 && parallel.activeIds.size == 2 }
                assertEquals(setOf("/c/1", "/c/2"), attempted.toSet())
                val queue = library.downloadQueue(0, parallel.activeIds, true, sources)
                assertEquals(listOf("/c/1", "/c/2"), queue.actives.map { it.key.url })
                assertEquals("/c/1", queue.active?.key?.url)
                // Cancelling one running entry, as the Downloads screen does, frees its slot for the next one.
                val cancelled = queue.actives.first().id
                assertTrue(library.cancelDownload(cancelled, true))
                parallel.interrupt(cancelled)
                parallel.wake()
                awaitUntil { attempted.size == 3 }
                assertEquals("/c/3", attempted.last())
                assertEquals(2, parallel.activeIds.size)
                release.complete(Unit)
                awaitUntil { parallel.activeIds.isEmpty() && !parallel.draining }
                assertEquals(2, peak.get())
                assertEquals(pages, library.downloaded(chapter("/c/2")))
                assertEquals(pages, library.downloaded(chapter("/c/3")))
                assertEquals(2, parallel.lastRun?.saved)
            } finally {
                parallel.stop()?.join()
                parallel.dispose()
            }
        }
    }

    @Test
    fun interruptWhereCancelsOnlyTheMatchingRunningEntries() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2", "/c/3")))
            val started = CopyOnWriteArrayList<String>()
            val cancelled = CopyOnWriteArrayList<String>()
            val release = CompletableDeferred<Unit>()
            val parallel = worker(library, concurrency = { 3 }) { entry ->
                started.add(entry.key.url)
                try { release.await() } catch (stop: kotlinx.coroutines.CancellationException) {
                    cancelled.add(entry.key.url)
                    throw stop
                }
                pages
            }
            parallel.start()
            try {
                // A slot is taken before its fetch starts, so wait for all three fetches.
                awaitUntil { started.size == 3 }
                assertEquals(setOf("/c/1", "/c/2", "/c/3"), started.toSet())
                assertEquals(3, parallel.activeIds.size)
                // As a chapter deletion does: the rows leave the queue, then only the matching downloads stop.
                parallel.activeEntries.filter { it.key.url != "/c/2" }.forEach { library.cancelDownload(it.id, true) }
                parallel.interruptWhere { it.key.url != "/c/2" }
                awaitUntil { parallel.activeIds.size == 1 }
                assertEquals(setOf("/c/1", "/c/3"), cancelled.toSet())
                assertEquals("/c/2", parallel.activeEntry?.key?.url)
                release.complete(Unit)
                awaitUntil { library.downloaded(chapter("/c/2")) == pages }
            } finally {
                parallel.stop()?.join()
                parallel.dispose()
            }
        }
    }

    @Test
    fun nextDownloadSkipsEntriesAlreadyRunningAndTheSettingIsClamped() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2")))
            val first = checkNotNull(library.nextDownload(sources, true))
            assertEquals("/c/2", library.nextDownload(sources, true, exclude = setOf(first.id))?.key?.url)
            val second = checkNotNull(library.nextDownload(sources, true, exclude = setOf(first.id)))
            assertNull(library.nextDownload(sources, true, exclude = setOf(first.id, second.id)))

            assertEquals(1, library.downloadConcurrency())
            library.setDownloadConcurrency(3)
            assertEquals(3, library.downloadConcurrency())
            library.setDownloadConcurrency(99)
            assertEquals(5, library.downloadConcurrency())
        }
    }

    @Test
    fun movedEntriesGoFirstAndKeepTheirOrderAcrossRestart() = runBlocking {
        val dir = temp.newFolder().toPath()
        val many = (1..DOWNLOAD_QUEUE_PAGE_SIZE + 2).map { Chapter("/m/$it", "Chapter $it") }
        fun LocalLibrary.urls(page: Int = 0) = downloadQueue(page, null, true).items.map { it.key.url }
        fun LocalLibrary.id(url: String) = (0..1).flatMap { downloadQueue(it, null, true).items }.first { it.key.url == url }.id
        val last = many.last().url
        val ids: Map<String, Long>
        LocalLibrary(dir).use { library ->
            library.remember(key, Novel(key.url, "Story", Language.EN), many)
            library.enqueueDownloads(mapOf(key to many.map { it.url }))
            ids = many.associate { it.url to library.id(it.url) }
            assertTrue(library.moveDownloadToTop(library.id("/m/3"), true))
            assertTrue(library.moveDownloadToTop(library.id(last), true))
            assertEquals(listOf(last, "/m/3", "/m/1", "/m/2", "/m/4"), library.urls().take(5))
            assertEquals(last, library.nextDownload(sources, true)?.key?.url)
        }
        LocalLibrary(dir).use { library ->
            assertEquals(listOf(last, "/m/3", "/m/1", "/m/2", "/m/4"), library.urls().take(5))
            // A download that is running or on screen is known by its id, so moving must not change it.
            assertEquals(ids, many.associate { it.url to library.id(it.url) })
            assertTrue(library.moveDownloadToTop(library.id("/m/3"), true))
            assertEquals(listOf("/m/3", last, "/m/1"), library.urls().take(3))

            // New and cancelled entries leave the order of the others alone.
            assertTrue(library.cancelDownload(library.id("/m/3"), true))
            library.enqueueDownloads(mapOf(key to listOf("/m/3")))
            assertEquals(listOf(last, "/m/1", "/m/2"), library.urls().take(3))
            assertEquals("/m/3", library.urls(page = 1).last())

            val attempted = CopyOnWriteArrayList<String>()
            val worker = worker(library) { entry -> attempted.add(entry.key.url); pages }
            worker.start()
            try {
                awaitUntil { attempted.size == many.size }
                assertEquals(listOf(last, "/m/1", "/m/2"), attempted.take(3))
                assertEquals("/m/3", attempted.last())
            } finally {
                worker.stop()?.join()
                worker.dispose()
            }
        }
    }

    @Test
    fun onlyAWaitingEntryOnAnOpenShelfMovesToTheTop() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            remember(library)
            library.enqueueDownloads(mapOf(key to listOf("/c/1", "/c/2", "/c/3")))
            val (first, second, third) = library.downloadQueue(0, null, true).items
            library.failQueuedDownload(second.id, "The source timed out")
            assertFalse(library.moveDownloadToTop(second.id, true))
            assertFalse(library.moveDownloadToTop(999L, true))
            library.updateBooksCategory(listOf(key), library.ensureCategory("Private", hidden = true))
            assertFalse(library.moveDownloadToTop(third.id, false))
            assertEquals(listOf(second.id, first.id, third.id), library.downloadQueue(0, null, true).items.map { it.id })
            assertTrue(library.moveDownloadToTop(third.id, true))
            assertEquals(listOf(second.id, third.id, first.id), library.downloadQueue(0, null, true).items.map { it.id })
        }
    }

    private fun chapter(url: String) = ChapterKey(key, url)

    private fun remember(library: LocalLibrary) =
        library.remember(key, Novel(key.url, "Story", Language.EN), chapters)

    private fun worker(
        library: LocalLibrary,
        concurrency: () -> Int = { 1 },
        fetch: suspend (QueuedDownload) -> List<NovelPage>,
    ) = DesktopDownloadWorker(library, Dispatchers.IO, { true }, { false }, { sources }, fetch,
        save = { repository, attempt, body -> check(repository.commit(attempt, body) is DownloadCommit.Committed) },
        changed = {}, reportError = { error(it) }, concurrency = concurrency, retryMillis = 10)

    private suspend fun awaitUntil(check: () -> Boolean) = withTimeout(5_000) {
        while (!check()) delay(10)
    }

    private fun LocalLibrary.activeAttempt(key: ChapterKey): String? = extensionRead { db ->
        db.query("SELECT active_attempt FROM contents WHERE source_id=? AND novel_url=? AND chapter_url=?",
            key.novel.sourceId, key.novel.url, key.url) { it.getString(1) }.single()
    }
}
