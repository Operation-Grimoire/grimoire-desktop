package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.sourceIdFor
import io.grimoire.api.source.web.PaginatedSource
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Chapter lists read page by page, as Android's `fetchAllChapters` reads them. */
class PaginatedSourceTest {
    @get:Rule val temp = TemporaryFolder()

    private val novel = Novel("/story", "Story", Language.EN)

    private fun page(vararg numbers: Int) = numbers.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }

    /** Answers each page from [pages] (1-based); a page past the end is empty. Records every call. */
    private class Pages(
        private val pages: (Int) -> List<Chapter>,
        private val count: suspend () -> Int? = { null },
    ) : PaginatedSource {
        val calls: MutableList<Int> = Collections.synchronizedList(mutableListOf())
        override val name = "Pages"
        override val lang = Language.EN
        override suspend fun getNovelDetails(novel: Novel) = novel
        override suspend fun getChapterList(novel: Novel, page: Int): List<Chapter> {
            calls += page
            return pages(page)
        }
        override suspend fun getPageCount(novel: Novel): Int? = count()
    }

    @Test
    fun pagesAreReadInOrderUntilTheFirstEmptyPage() = runBlocking {
        // Nine pages of two chapters, read four at a time, then an empty page ends the list.
        val source = Pages({ p -> if (p <= 9) page(p * 2 - 1, p * 2) else emptyList() })
        val chapters = paginatedChapters(source, novel, window = 4, retryDelayMs = 0)
        assertEquals((1..18).map { "/c/$it" }, chapters.map { it.url })
        // Pages 1-12 in three windows, and the empty page 10 asked once more before it ends the list.
        assertEquals((1..12).toSet(), source.calls.toSet())
        assertEquals(2, source.calls.count { it == 10 })
    }

    @Test
    fun duplicateChapterUrlsAreKeptOnceWithinAndAcrossPages() = runBlocking {
        val source = Pages({ p ->
            when (p) {
                1 -> page(1, 2, 2)
                2 -> page(2, 3)
                3 -> page(3, 4, 1)
                else -> emptyList()
            }
        })
        val chapters = paginatedChapters(source, novel, window = 2, retryDelayMs = 0)
        assertEquals(listOf("/c/1", "/c/2", "/c/3", "/c/4"), chapters.map { it.url })
    }

    @Test
    fun aPageWithNothingNewEndsTheList() = runBlocking {
        // A site that answers every page number with its last page would otherwise be walked to the limit.
        val source = Pages({ p -> if (p == 1) page(1, 2) else page(3, 4) })
        val chapters = paginatedChapters(source, novel, window = 1, retryDelayMs = 0)
        assertEquals(listOf("/c/1", "/c/2", "/c/3", "/c/4"), chapters.map { it.url })
        assertEquals(listOf(1, 2, 3, 3), source.calls)
    }

    @Test
    fun aSourceThatNeverStopsIsCutOffAtThePageLimit() = runBlocking {
        // Every page has chapters no other page has, as when chapter URLs carry a token that changes each time.
        val source = Pages({ p -> page(p) })
        val chapters = paginatedChapters(source, novel, window = 4, maxPages = 10, retryDelayMs = 0)
        assertEquals(10, chapters.size)
        assertEquals((1..10).toList(), source.calls.sorted())
        // The default limit is Android's.
        assertEquals(1_000, MAX_CHAPTER_PAGES)
    }

    @Test
    fun anEmptyPageBeforeOneWithChaptersFailsRatherThanShortenTheList() = runBlocking {
        val source = Pages({ p ->
            when (p) {
                1 -> page(1)
                2 -> emptyList()
                3 -> page(3)
                else -> emptyList()
            }
        })
        try {
            paginatedChapters(source, novel, window = 4, retryDelayMs = 0)
            fail("A throttled page must not truncate the list")
        } catch (expected: TruncatedChapterListException) {
            assertTrue(expected.message!!.contains("page 2"))
        }
        // It was asked again before giving up.
        assertEquals(2, source.calls.count { it == 2 })
    }

    @Test
    fun anEmptyPageThatAnswersWhenAskedAgainIsKept() = runBlocking {
        val asked = AtomicInteger()
        val source = Pages({ p ->
            when (p) {
                1 -> page(1)
                2 -> if (asked.incrementAndGet() == 1) emptyList() else page(2)
                else -> emptyList()
            }
        })
        val chapters = paginatedChapters(source, novel, window = 4, retryDelayMs = 0)
        assertEquals(listOf("/c/1", "/c/2"), chapters.map { it.url })
    }

    @Test
    fun aDeclaredPageCountIsReadExactlyAndAnEmptyPageInItFails() = runBlocking {
        val source = Pages({ p -> if (p <= 6) page(p) else page(100 + p) }, count = { 3 })
        assertEquals(listOf("/c/1", "/c/2", "/c/3"), paginatedChapters(source, novel, window = 2, retryDelayMs = 0).map { it.url })
        assertEquals(listOf(1, 2, 3), source.calls.sorted())

        // The last declared page is empty: inside the count, that is a failure, not the end.
        val throttled = Pages({ p -> if (p < 3) page(p) else emptyList() }, count = { 3 })
        try {
            paginatedChapters(throttled, novel, window = 4, retryDelayMs = 0)
            fail("An empty page inside the declared count must fail")
        } catch (expected: TruncatedChapterListException) {
            assertTrue(expected.message!!.contains("page 3"))
        }
        assertEquals(2, throttled.calls.count { it == 3 })
    }

    @Test
    fun aPageCountThatFailsOrIsNotPositiveFallsBackToTheWalk() = runBlocking {
        for (count in listOf<suspend () -> Int?>({ error("count unavailable") }, { 0 }, { -4 })) {
            val source = Pages({ p -> if (p <= 2) page(p) else emptyList() }, count = count)
            assertEquals(listOf("/c/1", "/c/2"), paginatedChapters(source, novel, window = 2, retryDelayMs = 0).map { it.url })
        }
        // A count above the limit is held to it.
        val huge = Pages({ p -> page(p) }, count = { Int.MAX_VALUE })
        assertEquals(5, paginatedChapters(huge, novel, window = 2, maxPages = 5, retryDelayMs = 0).size)
    }

    @Test
    fun cancellingTheWalkStopsAskingForPages() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val source = object : PaginatedSource {
            val calls = AtomicInteger()
            override val name = "Slow"
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel
            override suspend fun getChapterList(novel: Novel, page: Int): List<Chapter> {
                calls.incrementAndGet()
                if (page == 1) return page(1)
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val walk = async { paginatedChapters(source, novel, window = 1, retryDelayMs = 0) }
        started.await()
        walk.cancel()
        try {
            walk.await()
            fail("The walk should have been cancelled")
        } catch (_: CancellationException) {
        }
        assertEquals(2, source.calls.get())
        // A source that throws cancellation from its page count is cancelled too, not treated as having no count.
        val cancelling = Pages({ page(1) }, count = { throw CancellationException("stop") })
        try {
            paginatedChapters(cancelling, novel, retryDelayMs = 0)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
        }
        assertTrue(cancelling.calls.isEmpty())
    }

    @Test
    fun theThreeChapterListKindsAreAllReadable() {
        assertTrue(hasChapterList(Pages({ emptyList() })))
        assertFalse(hasChapterList(null))
        assertFalse(hasChapterList(object : io.grimoire.api.source.epub.EpubSource {
            override val name = "Book"
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel
            override suspend fun getEpub(novel: Novel) = ByteArray(0)
        }))
    }

    @Test
    fun aLibraryUpdateFindsChaptersOnNewPages() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            var pages = 2
            val source = Pages({ p -> if (p <= pages) page(p * 2 - 1, p * 2) else emptyList() })
            val key = NovelKey(sourceIdFor(PKG), novel.url)
            library.remember(key, novel, emptyList())
            library.favorite(key, true)
            val updater = LibraryUpdater(library) { source }
            // The first list is not news.
            val first = updater.refreshOne(key)
            assertEquals(RefreshOutcome.Updated(0, null, emptyList()), first)
            assertEquals(4, library.book(key)!!.chapters.size)
            pages = 3
            val second = updater.refreshOne(key) as RefreshOutcome.Updated
            assertEquals(2, second.newChapters)
            assertEquals(listOf("/c/5", "/c/6"), second.found.map { it.url })
            assertEquals(setOf("/c/5", "/c/6"), library.libraryUpdates().map { it.key.url }.toSet())
            assertEquals((1..6).map { "/c/$it" }, library.book(key)!!.chapters.map { it.url })
            // A page that fails mid-list leaves the stored chapters as they are and reports the novel.
            val broken = Pages({ p -> if (p == 2) emptyList() else page(p * 2 - 1, p * 2) }, count = { 3 })
            assertEquals(RefreshOutcome.Failed, LibraryUpdater(library) { broken }.refreshOne(key))
            assertEquals(6, library.book(key)!!.chapters.size)
            assertEquals(key, library.updateIssues().single().key)
        }
    }

    @Test
    fun aNovelWithNoChaptersListsItsPagesWhenOpened() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            try {
                model.load(fixture(temp.newFolder().toPath()))
                withTimeout(10_000) { model.state.first { !it.busy && it.sources.isNotEmpty() } }
                val key = NovelKey(sourceIdFor(PKG), "/story")
                library.remember(key, novel, emptyList())
                library.favorite(key, true)
                model.openSaved(library.book(key)!!)
                withTimeout(10_000) { model.state.first { it.view == View.BOOK && !it.busy && it.book?.key == key } }
                model.listChapters(key)
                val listed = withTimeout(10_000) { model.state.first { it.book?.chapters?.size == 5 && key !in it.chapterListing } }
                assertEquals((1..5).map { "/c/$it" }, listed.book!!.chapters.map { it.url })
                assertNull(listed.error)
                // Refresh reads the pages again.
                model.refreshBook()
                withTimeout(10_000) { model.state.first { !it.busy } }
                assertNull(model.state.value.error)
            } finally {
                model.close()
            }
        }
    }

    private companion object {
        const val PKG = "io.grimoire.extension.paginatedfixture"

        /** Five chapters on three pages of two, then empty pages. */
        fun fixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "PagedSource", """
            package $PKG;
            import java.util.ArrayList;
            import java.util.List;
            import io.grimoire.api.model.lang.Language;
            import io.grimoire.api.model.novel.*;
            import io.grimoire.api.source.SourceInfo;
            import io.grimoire.api.source.feature.PopularSource;
            import io.grimoire.api.source.web.PaginatedSource;
            import kotlin.coroutines.Continuation;

            @SourceInfo(name = "Paged Fixture", lang = Language.EN, baseUrl = "https://example.test")
            public final class PagedSource implements PopularSource, PaginatedSource {
                public String getName() { return "Paged Fixture"; }
                public Language getLang() { return Language.EN; }
                public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) { return List.of(); }
                public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
                    return new Novel(novel.getUrl(), "Paged", Language.EN, null, "Author", "About", List.of(), NovelStatus.ONGOING);
                }
                public Object getPageCount(Novel novel, Continuation<? super Integer> completion) { return null; }
                public Object getChapterList(Novel novel, int page, Continuation<? super List<Chapter>> completion) {
                    List<Chapter> chapters = new ArrayList<>();
                    for (int n = page * 2 - 1; n <= Math.min(page * 2, 5); n++) chapters.add(new Chapter("/c/" + n, "Chapter " + n, 0L, (float) n));
                    return chapters;
                }
            }
        """.trimIndent())
    }
}
