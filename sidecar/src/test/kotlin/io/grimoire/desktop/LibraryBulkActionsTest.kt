package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean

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
}
