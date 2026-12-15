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
}
