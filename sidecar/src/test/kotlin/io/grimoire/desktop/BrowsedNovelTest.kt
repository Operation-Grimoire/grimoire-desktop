package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean

class BrowsedNovelTest {
    @get:Rule val temp = TemporaryFolder()

    private val key = NovelKey(42L, "/browsed")

    @Test
    fun storedNovelReopensFromHistoryWithoutTheNetwork() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.remember(key, Novel(key.url, "Browsed", Language.EN), listOf(Chapter("/c/1", "One")))
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                model.openBrowsedNovel(key, "Browsed")
                val state = withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                assertNull(state.error)
                assertEquals(key, state.book?.key)
                assertEquals(View.HISTORY, state.bookOrigin)
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun missingNovelNeedsTheNetwork() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            val model = desktopReaderModel(lib, "test", AtomicBoolean(true))
            try {
                withTimeout(5_000) { model.state.first { !it.busy } }
                model.offline(true)
                assertTrue(model.state.value.offline)
                model.openBrowsedNovel(NovelKey(42L, "/gone"), "Gone")
                val state = withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertEquals("Go online to open this novel again", state.error)
                assertNotEquals(View.BOOK, state.view)
            } finally {
                model.close()
            }
        }
    }

    /** The window keeps browsing history itself, so the state must say which of its novels to leave out. */
    @Test
    fun aBrowsedNovelRestoredOntoAHiddenShelfIsWithheldWhileLockedAsReadingHistoryIs() = runBlocking {
        val dir = temp.newFolder().toPath()
        val backup = dir.resolve("backup.json.gz")
        val novel = Novel(key.url, "Browsed", Language.EN)
        val chapter = Chapter("/c/1", "One")
        LocalLibrary(dir.resolve("phone")).use { lib ->
            lib.remember(key, novel, listOf(chapter))
            lib.favorite(key, true)
            lib.updateBooksCategory(listOf(key), lib.ensureCategory("Private", hidden = true))
            writeBackup(backup, lib.allBooks(), lib.categories(), emptyList(), "test", 1L)
        }
        LocalLibrary(dir.resolve("desktop")).use { lib ->
            lib.remember(key, novel, listOf(chapter))
            val other = NovelKey(42L, "/other")
            lib.remember(other, Novel(other.url, "Other", Language.EN), listOf(chapter))
            for (seen in listOf(key, other)) lib.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(seen, chapter.url), "Title", "One"), 1L)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            suspend fun shown(ready: (ReaderState) -> Boolean) =
                model.clientState(withTimeout(5_000) { model.state.first { !it.busy && ready(it) } })
            fun ReaderState.read() = history.map { it.chapter.key.novel }.toSet()
            try {
                assertEquals(emptySet<NovelKey>(), shown { true }.lockedNovels)

                model.restoreBackup(backup)
                val locked = shown { it.history.isNotEmpty() }
                assertEquals(setOf(key), locked.lockedNovels)
                assertEquals(setOf(other), locked.read())

                model.unlockHiddenShelves("123456", create = true)
                val unlocked = shown { it.hiddenShelvesUnlocked }
                assertEquals(emptySet<NovelKey>(), unlocked.lockedNovels)
                assertEquals(setOf(key, other), unlocked.read())

                model.lockHiddenShelves()
                assertEquals(setOf(key), shown { !it.hiddenShelvesUnlocked }.lockedNovels)
            } finally {
                model.close()
            }
        }
    }
}
