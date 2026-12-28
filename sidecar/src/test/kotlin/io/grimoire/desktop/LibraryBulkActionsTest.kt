package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LibraryBulkActionsTest {
    @get:Rule val temp = TemporaryFolder()

    private val first = NovelKey(42L, "/first")
    private val second = NovelKey(42L, "/second")
    private val imported = NovelKey(ANDROID_LOCAL_SOURCE_ID, "txt:abc")
    private val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", chapterNumber = it.toFloat(), locked = it == 3) }

    private fun LocalLibrary.add(key: NovelKey, chapterUrls: List<Chapter> = chapters.map { it.copy(url = "${key.url}${it.url}") }) {
        remember(key, Novel(key.url, "Story ${key.url}", Language.EN), chapterUrls)
        favorite(key, true)
    }

    private suspend fun ReaderModel.settle(action: ReaderModel.() -> Unit): ReaderState {
        action()
        return withTimeout(5_000) { state.first { !it.busy } }
    }

    @Test
    fun removedNovelsComeBackAsTheyWere() = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            val rows = LibraryRows(lib)
            val shelf = rows.category("Shelf")
            rows.category("Default", order = 1, isDefault = true)
            val rated = rows.save(Book(1, category = shelf, rating = 4, title = "Mine", chapters = listOf(1, 2)))
            val loose = rows.save(Book(2, chapters = listOf(1)))
            lib.markChapters(listOf(io.grimoire.reading.ChapterKey(rated, "/c/1")), true, 5L)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                val before = lib.saved().associateBy { it.key }
                assertEquals(null, before.getValue(loose).categoryId)
                model.removeFromLibrary(listOf(rated, loose))
                // Written before the call returns, so an answer to it means it is done.
                assertTrue(lib.saved().isEmpty())
                withTimeout(5_000) { model.state.first { it.library.none { book -> book.favorite } } }
                model.restoreToLibrary(listOf(rated, loose))
                assertEquals(before, lib.saved().associateBy { it.key })
                withTimeout(5_000) { model.state.first { it.library.count { book -> book.favorite } == 2 } }
                Unit
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun markReadCoversEveryReadableChapterAndUnreadClearsThem() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.add(first)
            lib.add(second)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                val read = model.settle { bulkMarkBooksRead(listOf(first, second), true) }
                assertNull(read.error)
                assertEquals(setOf("/first/c/1", "/first/c/2"), lib.book(first)!!.readChapters)
                assertEquals(setOf("/second/c/1", "/second/c/2"), lib.book(second)!!.readChapters)

                model.settle { bulkMarkBooksRead(listOf(first), false) }
                assertTrue(lib.book(first)!!.readChapters.isEmpty())
                assertEquals(2, lib.book(second)!!.readChapters.size)
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun downloadQueuesUnlockedChaptersAndSkipsImportedBooks() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.add(first)
            lib.add(imported)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                val state = model.settle { bulkDownloadBooks(listOf(first, imported, first)) }
                assertNull(state.error)
                val queue = lib.downloadQueue(0, null, true)
                assertEquals(2, queue.queued)
                assertEquals(setOf("/first/c/1", "/first/c/2"), queue.items.map { it.key.url }.toSet())
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun markReadIsOneTransactionAndAFailureMarksNothing() = runBlocking {
        val commits = AtomicInteger()
        val fail = AtomicBoolean(false)
        LocalLibrary(temp.newFolder().toPath()) { boundary ->
            if (boundary == StorageCheckpoint.AFTER_COMMIT) commits.incrementAndGet()
            if (boundary == StorageCheckpoint.BEFORE_COMMIT && fail.getAndSet(false)) error("Disk full")
        }.use { lib ->
            lib.add(first)
            lib.add(second)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                fail.set(true)
                assertEquals("Disk full", model.settle { bulkMarkBooksRead(listOf(first, second), true) }.error)
                assertTrue(lib.allBooks().all { it.readChapters.isEmpty() })

                commits.set(0)
                assertNull(model.settle { bulkMarkBooksRead(listOf(first, second), true) }.error)
                assertEquals(1, commits.get())
                assertEquals(listOf(2, 2), lib.allBooks().map { it.readChapters.size })

                // The same for chapters selected on the novel's own page.
                model.openSaved(checkNotNull(lib.book(first)))
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                commits.set(0)
                val state = model.settle { markChaptersRead(listOf("/first/c/1", "/first/c/2", "/gone"), false) }
                assertNull(state.error)
                assertEquals(1, commits.get())
                assertTrue(checkNotNull(state.book).readChapters.isEmpty())
            } finally {
                model.close()
            }
        }
    }

    /** A bulk mark is the user's own choice, so sync sends it, in incognito too; a novel already in that state sends nothing. */
    @Test
    fun syncSendsWhatABulkMarkChanged() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.add(first)
            lib.add(second)
            val database = DesktopSyncDatabase(lib)
            val mirror = DesktopLibraryMirror()
            database.transaction { mirror.install(it) }
            val store = SqlSyncStore(database, mirror)
            store.transaction { saveState(SyncState("owner", "dev_a")) }
            val stamp = Hlc(1, 0, "dev_b")
            var seq = 0L
            // Sends what is queued, and stores the read states as the service would return them.
            suspend fun sentReads() = store.transaction {
                val sent = queued(0, 1_000)
                dequeue(sent.map { it.position })
                sent.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { edit ->
                    val read = edit.read?.read ?: return@mapNotNull null
                    put(SyncRecord.ChapterState(edit.chapterId, edit.novelId, edit.chapterUrl, read, 1L, seq = ++seq, hlc = stamp), 1)
                    edit.chapterUrl to read
                }
            }
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                sentReads()
                model.setHistoryRecording(false)
                model.settle { bulkMarkBooksRead(listOf(first), true) }
                assertEquals(listOf("/first/c/1" to true, "/first/c/2" to true), sentReads())
                model.settle { bulkMarkBooksRead(listOf(first), true) }
                assertEquals(emptyList<Pair<String, Boolean>>(), sentReads())
                model.settle { bulkMarkBooksRead(listOf(first, second), false) }
                assertEquals(listOf("/first/c/1" to false, "/first/c/2" to false), sentReads())
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun cancellingABulkMarkBeforeItCommitsMarksNothing() = runBlocking {
        val cancelAtCommit = AtomicReference<Job?>()
        LocalLibrary(temp.newFolder().toPath()) { boundary ->
            if (boundary == StorageCheckpoint.BEFORE_COMMIT) cancelAtCommit.getAndSet(null)?.cancel()
        }.use { lib ->
            lib.add(first)
            lib.add(second)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                val keys = listOf(first, second).map { ChapterKey(it, "${it.url}/c/1") }
                val marking = launch(start = CoroutineStart.LAZY) { model.markChapters(keys, read = true) }
                cancelAtCommit.set(marking)
                marking.join()
                assertNull("the mark must have reached its commit", cancelAtCommit.get())
                assertTrue(marking.isCancelled)
                assertTrue(lib.allBooks().all { it.readChapters.isEmpty() })

                model.markChapters(keys, read = true)
                assertEquals(listOf(1, 1), lib.allBooks().map { it.readChapters.size })
            } finally {
                model.close()
            }
        }
    }

    @Test fun markingOnlyOtherChaptersUnreadKeepsTheResumeChapterUntilItIsIncludedOrWholeBook() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.add(first)
            val resume = ChapterKey(first, "/first/c/2")
            lib.selectResumeChapter(resume)
            val openedAt = lib.book(first)!!.resumeOpenedAt!!
            val other = ChapterKey(first, "/first/c/1")
            lib.markChapters(listOf(other), false, openedAt + 1000, asked = listOf(other))
            val kept = lib.book(first)!!
            assertEquals(resume.url, kept.resumeChapterUrl)
            assertNull(kept.unreadResetAt)
            val asked = lib.book(first)!!.chapters.map { ChapterKey(first, it.url) }
            lib.markChapters(asked, false, openedAt + 2000, asked = asked)
            val reset = lib.book(first)!!
            assertNull(reset.resumeChapterUrl)
            assertNotNull(reset.unreadResetAt)
        }
    }

    @Test fun libraryAndDetailPreserveAPendingPartialPlaceUntilTheBookIsReallyUnread() = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            lib.add(first)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                val chapter = ChapterKey(first, "/first/c/2")
                lib.selectResumeChapter(chapter)
                lib.position(chapter, 7, 3, portable = PortableChapterProgress(0.42, 8, 3))
                assertNull(model.settle { bulkMarkBooksRead(listOf(first), false) }.error)
                val partial = lib.book(first)!!
                assertTrue(partial.isStarted())
                assertEquals(chapter.url, partial.position?.chapterUrl)
                assertEquals(chapter.url, partial.continueChapter()!!.url)
                assertEquals(0.42, lib.chapterProgress(chapter)!!, 1e-6)
                lib.selectResumeChapter(chapter)
                lib.position(chapter, 9, 1, portable = PortableChapterProgress(0.2, 10, 1))
                lib.flush()
                lib.markChapters(listOf(ChapterKey(first, "/first/c/1")), true, 123L)
                model.openSaved(lib.book(first)!!)
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                val single = model.settle { markChaptersRead(listOf("/first/c/1"), false) }.book!!
                assertEquals(chapter.url, single.continueChapter()!!.url)
                assertEquals(0.2, single.portableProgress.getValue(chapter.url).fraction, 1e-6)
                val kept = model.settle { markChaptersRead(single.chapters.map { it.url }, false) }.book!!
                assertEquals(chapter.url, kept.continueChapter()!!.url)
                assertEquals(0.2, kept.portableProgress.getValue(chapter.url).fraction, 1e-6)
                lib.finishChapter(chapter, recording = true)
                val all = model.settle { markChaptersRead(single.chapters.map { it.url }, false) }.book!!
                assertFalse(all.isStarted())
                assertNull(all.resumeChapterUrl)
                assertNull(all.resumeOpenedAt)
                assertEquals("/first/c/1", all.continueChapter()!!.url)
            } finally {
                model.close()
            }
        }
        LocalLibrary(dir).use { assertFalse(it.book(first)!!.isStarted()) }
    }
}
