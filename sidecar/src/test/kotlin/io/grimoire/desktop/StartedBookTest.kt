package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the app is told about a novel nobody opened yet, and about the chapters in reading history. */
class StartedBookTest {
    @get:Rule val temp = TemporaryFolder()

    private val key = NovelKey(55, "/story")
    private val numbered = listOf(
        Chapter("/c/1", "Fury", 0L, 1f), Chapter("/c/2", "Bad", 0L, 2.5f), Chapter("/c/3", "Notes", 0L, -1f),
    )

    private fun library(test: (LocalLibrary) -> Unit) = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), numbered)
        library.favorite(key, true)
        test(library)
    }

    private fun LocalLibrary.asSent(): JSONObject =
        ReaderState(view = View.LIBRARY, library = saved(), history = openedHistory()).toJson { false }

    private fun LocalLibrary.bookSent() = asSent().getJSONArray("library").getJSONObject(0)

    @Test fun aNovelNobodyOpenedNamesItsFirstChapterWithoutBeingStarted() = library { library ->
        assertEquals("/c/1", library.bookSent().getString("resumeChapterUrl"))
        assertFalse(library.bookSent().getBoolean("started"))
        // Telling them apart changes nothing that is saved or synced.
        assertNull(library.book(key)!!.resumeChapterUrl)
    }

    @Test fun openingAChapterStartsTheNovel() = library { library ->
        library.selectResumeChapter(ChapterKey(key, "/c/1"))
        assertTrue(library.bookSent().getBoolean("started"))
        assertEquals("/c/1", library.bookSent().getString("resumeChapterUrl"))
    }

    @Test fun aSyncedReadChapterOrProgressStartsTheNovel() = library { library ->
        val book = library.book(key)!!
        assertFalse(book.isStarted())
        assertTrue(book.copy(readChapters = setOf("/c/1")).isStarted())
        assertTrue(book.copy(resumeChapterUrl = "/c/2").isStarted())
        assertTrue(book.copy(position = ReadPosition("/c/1", 0, 0)).isStarted())
        assertTrue(book.copy(portableProgress = mapOf("/c/1" to PortableChapterProgress(0.4, 2, 45))).isStarted())
    }

    @Test fun historyCarriesTheNumberOfEachChapterTheSourceNumbers() = library { library ->
        for ((at, chapter) in numbered.withIndex()) {
            library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, chapter.url), "Story", chapter.name), at + 1L)
        }
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, "/c/gone"), "Story", "Gone"), 9L)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(NovelKey(56, "/removed"), "/c/1"), "Removed", "One"), 10L)
        val sent = library.asSent().getJSONArray("history")
        val numbers = (0 until sent.length()).map { sent.getJSONObject(it) }
            .map { it.getString("chapterTitle") to if (it.isNull("chapterNumber")) null else it.getDouble("chapterNumber") }
        assertEquals(listOf("One" to null, "Gone" to null, "Notes" to null, "Bad" to 2.5, "Fury" to 1.0), numbers)
    }
}
