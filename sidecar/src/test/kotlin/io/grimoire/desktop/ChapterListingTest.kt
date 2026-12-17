package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.sourceIdFor
import io.grimoire.api.source.web.ChapterListSource
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A novel another device added arrives with no chapter list; opening it here fetches the list once. */
class ChapterListingTest {
    @get:Rule val temp = TemporaryFolder()

    private val sourceId = sourceIdFor(PKG)
    private val stamp = Hlc(1_700_000_000_000L, 0, "dev_other")
    private var seq = 0L

    private fun calls() = (System.getProperties()[CALLS] as AtomicInteger).get()

    @Suppress("UNCHECKED_CAST")
    private fun gate() = System.getProperties()[GATE] as Array<CountDownLatch>

    private fun opened(
        source: (Path) -> Path = ::fixture, test: suspend (ReaderModel, LocalLibrary) -> Unit,
    ) = runBlocking {
        System.getProperties()[CALLS] = AtomicInteger()
        System.getProperties()[GATE] = arrayOf(CountDownLatch(1), CountDownLatch(1))
        try {
            LocalLibrary(temp.newFolder().toPath()).use { library ->
                val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
                try {
                    model.load(source(temp.newFolder().toPath()))
                    model.await { !it.busy && it.sources.isNotEmpty() }
                    test(model, library)
                } finally {
                    model.close()
                }
            }
        } finally {
            gate()[1].countDown()
            System.getProperties().remove(CALLS)
            System.getProperties().remove(GATE)
        }
    }

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(10_000) { state.first(condition) }

    /**
     * Sync brings a novel in the library from another device, with no chapter list, and what was read of it
     * there: the first two chapters read, the third opened. Then the window opens it.
     */
    private suspend fun pulled(
        model: ReaderModel, library: LocalLibrary, url: String, source: Long = sourceId, sourceName: String? = null,
    ): NovelKey {
        val key = NovelKey(source, url)
        val novelId = SyncIds.novelId(key.sourceId, key.url)
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror()
        database.transaction { mirror.install(it) }
        SqlSyncStore(database, mirror).transaction {
            saveState(SyncState("owner", "dev_a"))
            put(SyncRecord.Novel(novelId, key.sourceId, key.url, true, 1, NovelSnapshot("Synced", "Them", null, sourceName),
                null, null, 9, ++seq, stamp), 1)
            for ((chapter, read) in listOf("/c/1" to true, "/c/2" to true, "/c/3" to false)) {
                put(SyncRecord.ChapterState(SyncIds.chapterId(novelId, chapter), novelId, chapter, read, 1_700_000_000_000L,
                    seq = ++seq, hlc = stamp), 1)
            }
        }
        val book = checkNotNull(library.book(key))
        assertTrue(book.favorite && book.chapters.isEmpty() && book.readChapters.isEmpty())
        model.openSaved(book)
        model.await { it.view == View.BOOK && !it.busy && it.book?.key == key }
        return key
    }

    @Test
    fun theFirstListIsFetchedOnceAndShowsWhatWasReadElsewhereAtOnce() = opened { model, library ->
        val key = pulled(model, library, "/story")
        model.listChapters(key)
        val listed = model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }
        // No sync ran: the read state sync held is on the chapters as soon as they are.
        assertEquals(setOf("/c/1", "/c/2"), listed.book?.readChapters)
        assertEquals("/c/3", listed.book?.resumeChapter()?.url)
        assertEquals(1, calls())
        // It has chapters now: asking again fetches nothing.
        model.listChapters(key)
        assertNull(model.state.value.chapterListing[key])
        assertEquals(1, calls())
    }

    @Test
    fun aSourceThatListsNothingIsNotAskedAgainUntilTheUserDoes() = opened { model, library ->
        val key = pulled(model, library, "/empty")
        model.listChapters(key)
        val done = model.await { it.chapterListing[key]?.loading == false }
        assertEquals(ChapterListing(empty = true), done.chapterListing[key])
        assertEquals(1, calls())
        // Opening it again, or the window asking again, does not loop.
        repeat(3) { model.listChapters(key) }
        delay(200)
        assertEquals(1, calls())
        assertEquals(false, model.state.value.chapterListing[key]?.loading)
        // The user asks: it is fetched again.
        model.listChapters(key, retry = true)
        model.await { it.chapterListing[key]?.loading == false && calls() == 2 }
    }

    @Test
    fun aFailureIsShownAndNotRetriedByItself() = opened { model, library ->
        val key = pulled(model, library, "/broken")
        model.listChapters(key)
        val failed = model.await { it.chapterListing[key]?.let { listing -> !listing.loading && listing.error != null } == true }
        assertEquals("The source is having problems (HTTP 503)", failed.chapterListing[key]?.error)
        assertFalse(failed.chapterListing[key]!!.empty)
        val tries = calls()
        assertTrue(tries >= 1)
        model.listChapters(key)
        delay(200)
        assertEquals(tries, calls())
        assertEquals("The source is having problems (HTTP 503)", model.state.value.chapterListing[key]?.error)
    }

    @Test
    fun offlineItWaitsAndOnlineItFetches() = opened { model, library ->
        val key = pulled(model, library, "/story")
        model.offline(true)
        model.await { it.offline }
        model.listChapters(key)
        assertEquals(ChapterListing(), model.state.value.chapterListing[key])
        delay(200)
        assertEquals(0, calls())
        // Offline did not use up the one fetch it gets by itself.
        model.offline(false)
        model.await { !it.offline }
        model.listChapters(key)
        model.await { it.book?.chapters?.size == 3 }
        assertEquals(1, calls())
    }

    @Test
    fun oneFetchAtATimeWhateverTheWindowOrTheUserAsks() = opened { model, library ->
        val key = pulled(model, library, "/gated")
        model.listChapters(key)
        withContext(Dispatchers.IO) { assertTrue(gate()[0].await(10, TimeUnit.SECONDS)) }
        assertEquals(true, model.state.value.chapterListing[key]?.loading)
        // While it loads, neither the window asking again nor Try again starts a second one.
        model.listChapters(key)
        model.listChapters(key, retry = true)
        gate()[1].countDown()
        // It lists nothing, so a second fetch would ask the source again rather than find the list stored.
        model.await { it.chapterListing[key]?.loading == false }
        delay(300)
        assertEquals(1, calls())
        assertEquals(ChapterListing(empty = true), model.state.value.chapterListing[key])
    }

    @Test
    fun aFetchThatWaitedForALibraryUpdateThatListedTheNovelDoesNotAskAgain() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val calls = AtomicInteger()
            val source = object : ChapterListSource {
                override val name = "Source"
                override val lang = Language.EN
                override suspend fun getNovelDetails(novel: Novel) = novel
                override suspend fun getChapterList(novel: Novel) = listOf(Chapter("/c/1", "One", 0L, 1f)).also { calls.incrementAndGet() }
            }
            val key = NovelKey(sourceId, "/story")
            library.remember(key, Novel("/story", "Story", Language.EN), emptyList())
            val updater = LibraryUpdater(library) { source }
            assertTrue(updater.refreshOne(key, onlyUnlisted = true) is RefreshOutcome.Updated)
            assertEquals(1, calls.get())
            // Listed meanwhile, as by the library update it waited for: the source is not asked again.
            assertEquals(RefreshOutcome.Skipped, updater.refreshOne(key, onlyUnlisted = true))
            assertEquals(1, calls.get())
            // A refresh the user asks for still asks.
            updater.refreshOne(key)
            assertEquals(2, calls.get())
        }
    }

    @Test
    fun aSourceWithNoChapterListHereSaysSoAndFetchesNothing() = opened(::wholeBookFixture) { model, library ->
        val key = pulled(model, library, "/story", source = sourceIdFor(WHOLE_BOOK_PKG))
        model.listChapters(key)
        assertEquals(ChapterListing(unsupported = true), model.state.value.chapterListing[key])
        model.listChapters(key, retry = true)
        delay(200)
        assertEquals(ChapterListing(unsupported = true), model.state.value.chapterListing[key])
        assertEquals(0, calls())
    }

    @Test
    fun withoutItsSourceItSaysWhichSourceItNeeds() = opened { model, library ->
        val key = pulled(model, library, "/story", source = sourceId + 1, sourceName = "Elsewhere Novels")
        model.listChapters(key)
        val listing = checkNotNull(model.state.value.chapterListing[key])
        assertEquals(ChapterListing(sourceName = "Elsewhere Novels"), listing)
        delay(200)
        assertEquals(0, calls())
        assertNotNull(library.book(key))
    }
}

/** Counts the fixture's chapter-list calls; the fixture has its own class loader. */
private const val CALLS = "chapterlisting.test.calls"

/** The latches `/gated` reports it started on, and waits for. */
private const val GATE = "chapterlisting.test.gate"
private const val PKG = "io.grimoire.extension.chapterlistingfixture"
private const val WHOLE_BOOK_PKG = "io.grimoire.extension.wholebookfixture"

/** `/story` has three chapters, `/empty` none, and `/broken` fails as a server error does; `/gated` waits for [GATE] and lists none. */
private fun fixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "ListingSource", """
    package $PKG;
    import java.util.List;
    import java.util.concurrent.atomic.AtomicInteger;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.source.feature.PopularSource;
    import io.grimoire.api.source.web.ChapterListSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Listing Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class ListingSource implements PopularSource, ChapterListSource {
        public String getName() { return "Listing Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) { return List.of(); }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
            return new Novel(novel.getUrl(), "Fetched", Language.EN, null, "Author", "About", List.of(), NovelStatus.ONGOING);
        }
        public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
            ((AtomicInteger) System.getProperties().get("$CALLS")).incrementAndGet();
            if (novel.getUrl().equals("/gated")) {
                java.util.concurrent.CountDownLatch[] gate = (java.util.concurrent.CountDownLatch[]) System.getProperties().get("$GATE");
                gate[0].countDown();
                try { gate[1].await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return List.of();
            }
            if (novel.getUrl().equals("/broken")) throw new IllegalStateException("HTTP 503");
            if (novel.getUrl().equals("/empty")) return List.of();
            return List.of(new Chapter("/c/1", "One", 0L, 1f), new Chapter("/c/2", "Two", 0L, 2f), new Chapter("/c/3", "Three", 0L, 3f));
        }
    }
""".trimIndent())

/** A source with details and no chapter list, as one that delivers whole books is. */
private fun wholeBookFixture(directory: Path): Path = sourceFixtureManifest(directory, WHOLE_BOOK_PKG, "WholeBookSource", """
    package $WHOLE_BOOK_PKG;
    import java.util.List;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.source.feature.PopularSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Whole Book Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class WholeBookSource implements PopularSource {
        public String getName() { return "Whole Book Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) { return List.of(); }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
            ((java.util.concurrent.atomic.AtomicInteger) System.getProperties().get("$CALLS")).incrementAndGet();
            return novel;
        }
    }
""".trimIndent())
