package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.sourceIdFor
import io.grimoire.desktop.DownloadState.*
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.DownloadRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DownloadsListingTest {
    @get:Rule val temp = TemporaryFolder()

    private val first = NovelKey(42L, "/first")
    private val second = NovelKey(42L, "/second")
    private val third = NovelKey(42L, "/third")
    private val text = listOf(NovelPage(0, PageContent.Text("Saved text.")))

    private fun LocalLibrary.add(key: NovelKey, favorite: Boolean = true, count: Int = 5, cover: String? = null) {
        remember(key, Novel(key.url, "Story ${key.url}", Language.EN, thumbnailUrl = cover),
            (1..count).map { Chapter("${key.url}/$it", "Chapter $it", chapterNumber = it.toFloat()) })
        if (favorite) favorite(key, true)
    }

    private suspend fun LocalLibrary.save(key: NovelKey, vararg numbers: Int, pages: List<NovelPage> = text) {
        val downloads = DownloadRepository(DesktopDownloadDao(this))
        for (n in numbers) {
            val attempt = checkNotNull(downloads.claim(ChapterKey(key, "${key.url}/$n")))
            assertTrue(downloads.commit(attempt, pages) is DownloadCommit.Committed)
        }
    }

    private fun LocalLibrary.queue(key: NovelKey, vararg numbers: Int) =
        enqueueDownloads(mapOf(key to numbers.map { "${key.url}/$it" }))

    private fun LocalLibrary.fail(key: NovelKey, number: Int) =
        failQueuedDownload(entry(key, number).id, "The source timed out")

    private fun LocalLibrary.entry(key: NovelKey, number: Int) = novelQueue(key).single { it.key.url == "${key.url}/$number" }

    private fun LocalLibrary.list(running: List<QueuedDownload> = emptyList(), opened: Set<NovelKey> = emptySet(), hidden: Boolean = true) =
        novelDownloads(saved().associateBy { it.key }, running, opened, hidden)

    private fun LocalLibrary.waiting() = queuedDownloads(listOf(first, second, third).map { DownloadTarget(it) }, true)
        .filter { it.status == QueuedDownloadStatus.QUEUED }.map { it.key.url }

    private suspend fun ReaderModel.settle(action: ReaderModel.() -> Unit): ReaderState {
        action()
        return withTimeout(5_000) { state.first { !it.busy } }
    }

    /** Deletion runs beside other work, so it ends with a new queue revision or an error rather than with `busy`. */
    private suspend fun ReaderModel.delete(vararg targets: DownloadTarget): ReaderState {
        clearError()
        val before = state.value.downloadQueueRevision
        deleteDownloaded(targets.toList())
        return withTimeout(5_000) { state.first { it.error != null || it.downloadQueueRevision > before } }
    }

    private fun withModel(library: LocalLibrary, removeImages: (Set<String>) -> Unit = {}, body: suspend (ReaderModel) -> Unit) = runBlocking {
        val model = desktopReaderModel(library, "test", AtomicBoolean(false), removeImages = removeImages)
        try { body(model) } finally { model.close() }
    }

    @Test
    fun deletingAllDownloadsFromEitherScreenPreservesReviewTextAndImagesUntilExplicitDeletion() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first)
            val image = "/illustration.png"
            val pages = text + NovelPage(1, PageContent.Image(image))
            val removed = mutableSetOf<String>()
            withModel(library, { removed.addAll(it) }) { model ->
                library.save(first, 1, 2, pages = pages)
                val book = checkNotNull(library.book(first))
                library.extensionWrite { it.detach(book, setOf(book.chapters.first().url)) }
                val held = checkNotNull(library.book(first)).recovery.single()
                fun assertOnlyReviewRemains() {
                    assertTrue(library.novelsWithDownloads(true).isEmpty())
                    assertTrue(checkNotNull(library.book(first)).downloaded.isEmpty())
                    assertEquals(pages, library.savedCopy(first, held.id))
                    assertTrue(library.recoveryBytes(first) > 0)
                    assertTrue(removed.isEmpty())
                }
                assertNull(model.delete(DownloadTarget(first)).error)
                assertOnlyReviewRemains()
                library.save(first, 2, pages = pages)
                assertNull(model.settle { openSaved(checkNotNull(library.book(first))) }.error)
                assertNull(model.settle { deleteDownloads(book.chapters.map { it.url }) }.error)
                assertOnlyReviewRemains()
                assertNull(model.settle { reviewCopy(held.id, state.value.chapterSession, delete = true) }.error)
                assertTrue(checkNotNull(library.book(first)).recovery.isEmpty())
                assertEquals(0L, library.recoveryBytes(first))
                assertEquals(setOf(image), removed)
            }
        }
    }

    @Test
    fun everyChapterWithADownloadIsListedOnceUnderItsNovel() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first)
            library.add(second)
            library.add(third)
            library.save(first, 3, 1)
            library.queue(first, 2, 4, 5)
            library.fail(first, 4)
            library.save(second, 1)
            // Asking again for a saved chapter queues nothing, so it stays listed once.
            library.queue(second, 1)

            val listed = library.list(running = listOf(library.entry(first, 2)), opened = setOf(first))
            assertEquals(listOf(first, second), listed.map { it.book.key })
            assertEquals(DownloadCounts(downloading = 1, queued = 1, downloaded = 2, failed = 1), listed[0].counts)
            assertEquals(
                listOf("/first/2" to DOWNLOADING, "/first/5" to QUEUED, "/first/1" to DOWNLOADED, "/first/3" to DOWNLOADED, "/first/4" to FAILED),
                listed[0].chapters!!.map { it.url to it.state },
            )
            assertEquals("The source timed out", listed[0].chapters!!.last().error)
            assertEquals(DownloadCounts(downloaded = 1), listed[1].counts)
            assertNull("only an opened novel carries its chapters", listed[1].chapters)
        }
    }

    @Test
    fun novelsInProgressComeFirstInTheOrderTheyWillDownload() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first)
            library.add(second)
            library.add(third)
            library.save(first, 1)
            library.queue(second, 1, 2)
            library.queue(third, 1)
            assertEquals(listOf(second, third, first), library.list().map { it.book.key })
            library.moveDownloadToTop(library.entry(third, 1).id, true)
            assertEquals(listOf(third, second, first), library.list().map { it.book.key })
            assertEquals(second, library.list(running = listOf(library.entry(second, 1))).first().book.key)
            // A failed chapter is not work in progress.
            library.fail(second, 1)
            library.fail(second, 2)
            assertEquals(listOf(third, first, second), library.list().map { it.book.key })
        }
    }

    @Test
    fun novelsOutsideTheLibraryAreListedAndImportedBooksAndLockedShelvesAreNot() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val imported = library.importText()
            library.add(first, favorite = false)
            library.add(second)
            library.save(first, 1)
            library.save(second, 1)
            library.updateBooksCategory(listOf(second), library.ensureCategory("Private", hidden = true))
            assertEquals(listOf(first), library.list(hidden = false).map { it.book.key })
            assertEquals(setOf(first, second), library.list(opened = setOf(imported), hidden = true).map { it.book.key }.toSet())
            assertTrue("an imported book stays readable", library.book(imported)!!.downloaded.isNotEmpty())
        }
    }

    @Test
    fun movingNovelsToTheTopKeepsTheirOrderAndSurvivesRestart() = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            library.add(first)
            library.add(second)
            library.add(third)
            library.queue(first, 1, 2)
            library.queue(second, 1, 2)
            library.queue(third, 1, 2, 3)
            library.fail(third, 2)
            withModel(library) { model ->
                model.moveDownloadsToTop(listOf(DownloadTarget(third), DownloadTarget(second, setOf("/second/2"))))
                // In queue order whatever order they were picked in; the failed chapter is left alone.
                val expected = listOf("/second/2", "/third/1", "/third/3", "/first/1", "/first/2", "/second/1")
                assertEquals(expected, library.waiting())
                assertEquals("/second/2", library.nextDownload(setOf(42L), true)?.key?.url)
                assertEquals(QueuedDownloadStatus.FAILED, library.entry(third, 2).status)
            }
        }
        LocalLibrary(dir).use { library ->
            assertEquals(listOf("/second/2", "/third/1", "/third/3"), library.waiting().take(3))
            library.moveDownloadsToTop(listOf(library.entry(first, 2).id), true)
            assertEquals(listOf("/first/2", "/second/2", "/third/1"), library.waiting().take(3))
        }
    }

    @Test
    fun cancelAndRetryTouchOnlyTheChosenChaptersAndStates() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first)
            library.add(second)
            library.save(first, 1)
            library.queue(first, 2, 3, 4)
            library.queue(second, 1, 2)
            library.fail(first, 3)
            library.fail(first, 4)
            library.fail(second, 1)
            withModel(library) { model ->
                model.retryDownloads(listOf(DownloadTarget(first, setOf("/first/1", "/first/2", "/first/3"))))
                assertEquals(listOf("/first/2", "/first/3", "/second/2"), library.waiting())

                model.cancelDownloads(listOf(DownloadTarget(first)), setOf(QUEUED, DOWNLOADING))
                assertEquals(DownloadCounts(downloaded = 1, failed = 1), library.list().first { it.book.key == first }.counts)
                assertEquals(listOf("/second/2"), library.waiting())

                model.cancelDownloads(listOf(DownloadTarget(first), DownloadTarget(second)), setOf(FAILED))
                assertEquals(listOf("/second/2"), library.queuedDownloads(listOf(DownloadTarget(first), DownloadTarget(second)), true).map { it.key.url })
                assertEquals(text, library.downloaded(ChapterKey(first, "/first/1")))
            }
        }
    }

    @Test
    fun aLockedShelfIsLeftOutOfEveryBulkAction() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first)
            library.save(first, 1)
            library.queue(first, 2, 3)
            library.fail(first, 3)
            library.updateBooksCategory(listOf(first), library.ensureCategory("Private", hidden = true))
            withModel(library) { model ->
                val all = listOf(DownloadTarget(first))
                model.cancelDownloads(all, DownloadState.entries.toSet())
                model.retryDownloads(all)
                model.moveDownloadsToTop(all)
                assertNotNull(model.delete(*all.toTypedArray()).error)
                assertEquals(DownloadCounts(queued = 1, downloaded = 1, failed = 1), library.list().single().counts)
            }
        }
    }

    @Test
    fun bulkDeleteUpdatesLibraryCountsInOneTransactionAndSkipsImportedBooks() = runBlocking {
        val commits = AtomicInteger()
        val fail = AtomicBoolean(false)
        LocalLibrary(temp.newFolder().toPath()) { boundary ->
            if (boundary == StorageCheckpoint.AFTER_COMMIT) commits.incrementAndGet()
            if (boundary == StorageCheckpoint.BEFORE_COMMIT && fail.getAndSet(false)) error("Disk full")
        }.use { library ->
            val imported = library.importText()
            library.add(first)
            library.add(second)
            library.save(first, 1, 2, 3)
            library.save(second, 1, 2)
            library.queue(first, 4)
            withModel(library) { model ->
                val targets = arrayOf(DownloadTarget(first), DownloadTarget(second, setOf("/second/2")), DownloadTarget(imported))
                fail.set(true)
                assertEquals("Could not delete downloads: Disk full", model.delete(*targets).error)
                assertEquals(3, library.book(first)!!.downloaded.size)

                commits.set(0)
                val state = model.delete(*targets)
                assertNull(state.error)
                assertEquals(1, commits.get())
                val saved = state.library.associate { it.key to it.downloaded }
                assertEquals(emptySet<String>(), saved[first])
                assertEquals(setOf("/second/1"), saved[second])
                assertTrue(saved.getValue(imported).isNotEmpty())
                assertNull(library.downloaded(ChapterKey(first, "/first/1")))
                assertEquals("a waiting chapter stays queued", listOf("/first/4"), library.waiting())
            }
        }
    }

    @Test
    fun deletingAChapterRemovesOnlyIllustrationsNothingElseShows() = runBlocking {
        fun image(name: String) = NovelPage(1, PageContent.Image("https://images.example/$name.png"))
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first, cover = "https://images.example/cover.png")
            library.add(second)
            library.save(first, 1, pages = text + image("own") + image("shared").copy(index = 2) + image("cover").copy(index = 3))
            library.save(second, 1, pages = text + image("shared"))
            val removed = CopyOnWriteArrayList<String>()
            withModel(library, removeImages = { removed += it }) { model ->
                assertNull(model.delete(DownloadTarget(first)).error)
                assertEquals(listOf("https://images.example/own.png"), removed.toList())
                model.delete(DownloadTarget(second))
                assertEquals(listOf("https://images.example/own.png", "https://images.example/shared.png"), removed.toList())
            }
        }
    }

    @Test
    fun aSavedChapterStillInTheQueueIsCountedListedAndHandledAsQueued() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(first)
            library.queue(first, 2, 3)
            library.fail(first, 3)
            // Committed outside the queue, so both entries stay in it beside the saved text.
            library.save(first, 1, 2, 3)

            val listed = library.list(opened = setOf(first)).single()
            assertEquals(DownloadCounts(queued = 1, downloaded = 1, failed = 1), listed.counts)
            assertEquals(listOf("/first/2" to QUEUED, "/first/1" to DOWNLOADED, "/first/3" to FAILED), listed.chapters!!.map { it.url to it.state })

            withModel(library) { model ->
                assertNull(model.delete(DownloadTarget(first)).error)
                assertEquals(setOf("/first/2", "/first/3"), library.book(first)!!.downloaded)
                assertEquals(listOf("/first/2"), library.waiting())
                assertEquals(QueuedDownloadStatus.FAILED, library.entry(first, 3).status)
            }
        }
    }

    @Test
    fun aRunningDownloadKeepsItsSlotAndItsIllustrations() = runBlocking {
        val pkg = "io.grimoire.extension.imagefixture"
        val key = NovelKey(sourceIdFor(pkg), "/story")
        val image = "https://images.example/banner.png"
        val manifest = sourceFixtureManifest(temp.newFolder().toPath(), pkg, "ImageSource", """
            package $pkg;
            import java.util.List;
            import io.grimoire.api.model.lang.Language;
            import io.grimoire.api.model.novel.*;
            import io.grimoire.api.source.SourceInfo;
            import io.grimoire.api.source.web.PageListSource;
            import kotlin.coroutines.Continuation;

            @SourceInfo(name = "Image Fixture", lang = Language.EN, baseUrl = "https://example.test")
            public final class ImageSource implements PageListSource {
                public String getName() { return "Image Fixture"; }
                public Language getLang() { return Language.EN; }
                public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
                public Object getPageList(Chapter chapter, Continuation<? super List<NovelPage>> completion) {
                    return List.of(new NovelPage(0, new PageContent.Image("$image")));
                }
            }
        """.trimIndent())
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.add(key)
            library.save(key, 1, pages = text + NovelPage(1, PageContent.Image(image)))
            library.queue(key, 2, 3, 4)
            val storing = CompletableDeferred<Unit>()
            val stored = CompletableDeferred<Unit>()
            val removed = CopyOnWriteArrayList<String>()
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true),
                cacheImages = { storing.complete(Unit); stored.await() }, removeImages = { removed += it })
            try {
                assertNull(model.settle { load(manifest) }.error)
                withTimeout(5_000) { storing.await() }
                fun waiting() = library.novelQueue(key).filter { it.status == QueuedDownloadStatus.QUEUED }.map { it.key.url }

                // The running chapter is downloading, not queued: neither action on queued chapters reaches it.
                model.cancelDownloads(listOf(DownloadTarget(key, setOf("/story/2", "/story/3"))), setOf(QUEUED))
                assertEquals(listOf("/story/2", "/story/4"), waiting())

                // Its illustration is stored but not yet committed, so deleting the other chapter that shows it spares it.
                assertNull(model.delete(DownloadTarget(key)).error)
                assertEquals(emptyList<String>(), removed.toList())

                model.cancelDownloads(listOf(DownloadTarget(key, setOf("/story/4"))), setOf(QUEUED))
                stored.complete(Unit)
                withTimeout(5_000) { while (model.clientState().downloadQueue.actives.isNotEmpty()) delay(10) }
                assertEquals(setOf("/story/2"), library.book(key)!!.downloaded)

                // Once saved, it is a chapter like any other, and its illustration goes with it.
                // The ending download raises the queue revision too, so wait for the removal itself.
                model.deleteDownloaded(listOf(DownloadTarget(key)))
                withTimeout(5_000) { while (removed.isEmpty()) delay(10) }
                assertEquals(listOf(image), removed.toList())
                assertNull(model.state.value.error)
            } finally { model.close() }
        }
    }

    @Test
    fun cancellingARunningDownloadStopsIt() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val key = NovelKey(sourceIdFor("io.grimoire.extension.queuefixture"), "/story")
            library.add(key)
            library.queue(key, 1)
            val storing = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true),
                cacheImages = { storing.complete(Unit); try { awaitCancellation() } finally { stopped.complete(Unit) } })
            try {
                model.load(queueFixtureManifest(temp.newFolder().toPath()))
                withTimeout(5_000) { storing.await() }
                model.cancelDownloads(listOf(DownloadTarget(key)), setOf(DOWNLOADING))
                withTimeout(5_000) { stopped.await() }
                assertEquals(emptyList<QueuedDownload>(), library.novelQueue(key))
            } finally { model.close() }
        }
    }

    @Test
    fun removingImagesDeletesTheirStoredFilesOnly() {
        val cache = temp.newFolder().toPath()
        val proxy = CoverProxyServer(cache, AtomicBoolean(true))
        fun store(url: String): List<Path> {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
            return listOf("bin", "mime").map { Files.writeString(cache.resolve("$hash.$it"), "x") }
        }
        val gone = store("https://images.example/gone.png")
        val kept = store("https://images.example/kept.png")
        proxy.removeImages(setOf("https://images.example/gone.png", "https://images.example/never-stored.png"))
        assertTrue(gone.none(Files::exists))
        assertTrue(kept.all(Files::exists))
    }

    @Test
    fun theDownloadsViewPublishesTheListAndOpensItsChapters() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            // Removed from the library with its downloads kept: still listed, and still opens.
            library.add(first, favorite = false)
            library.save(first, 1)
            withModel(library) { model ->
                assertNull(model.clientState().downloads)
                model.settle { showDownloads() }
                assertNull(model.clientState().downloads!!.single().chapters)
                model.openDownloadChapters(setOf(first))
                assertEquals(listOf("/first/1"), model.clientState().downloads!!.single().chapters!!.map { it.url })

                val reading = model.settle { readDownload(ChapterKey(first, "/first/1")) }
                assertNull(reading.error)
                assertEquals(View.READER, reading.view)
                assertEquals(View.BOOK, model.settle { back() }.view)
                assertEquals(View.DOWNLOADS, model.settle { back() }.view)
                val opened = model.settle { openDownloadedBook(first) }
                assertEquals(View.BOOK to View.DOWNLOADS, opened.view to opened.bookOrigin)
            }
        }
    }

    private fun LocalLibrary.importText(): NovelKey {
        val path = temp.newFolder().toPath().resolve("Imported.txt")
        Files.writeString(path, "Imported text")
        return importLocalBook(parseLocalBook(path), 1L).key
    }
}
