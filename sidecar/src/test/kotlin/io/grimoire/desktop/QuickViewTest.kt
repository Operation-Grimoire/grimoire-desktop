package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.SyncIds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class QuickViewTest {
    @get:Rule val temp = TemporaryFolder()

    private val sourceId = sourceIdFor(PKG)
    private val key = NovelKey(sourceId, "/story")
    private val buddy = NovelKey(sourceId, "/buddy")
    private val buddyInFull = NovelKey(sourceId, "https://example.test/buddy")

    /** A model on Browse with the fixture's popular list loaded. */
    private fun browsing(challenges: BrowserChallenges? = null, test: suspend (ReaderModel, LocalLibrary) -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true), challenges = challenges)
            try {
                model.load(quickViewFixture(temp.newFolder().toPath()))
                model.await { !it.busy && it.sources.isNotEmpty() }
                model.showBrowse()
                model.await { !it.busy && it.novels.isNotEmpty() }
                test(model, library)
            } finally {
                model.close()
            }
        }
    }

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(5_000) { state.first(condition) }

    @Test
    fun previewLoadsDetailsWithoutLeavingBrowseOrStoringAnything() = browsing { model, library ->
        model.openQuickView(sourceId, "/story")
        val state = model.await { it.quickView?.loading == false }
        val preview = checkNotNull(state.quickView)
        assertNull(preview.error)
        assertEquals("A synopsis", preview.novel.description)
        assertEquals(NovelStatus.ONGOING, preview.novel.status)
        assertEquals(2, preview.chapters?.size)
        assertEquals(View.BROWSE, state.view)
        assertFalse(state.busy)
        assertNull(library.book(key))

        model.closeQuickView()
        assertNull(model.state.value.quickView)
        assertTrue(model.state.value.novels.isNotEmpty())
    }

    @Test
    fun addAndRemoveKeepTheSheetOpenAndFullDetailsReuseIt() = browsing { model, library ->
        model.openQuickView(sourceId, "/story")
        model.await { it.quickView?.loading == false }
        model.setQuickViewLibrary(true)
        val added = model.await { !it.busy && it.library.any { book -> book.key == key } }
        assertNull(added.error)
        assertNotNull(added.quickView)
        assertEquals(View.BROWSE, added.view)
        model.setQuickViewLibrary(false)
        model.await { !it.busy && it.library.isEmpty() }
        assertEquals(false, library.book(key)?.favorite)

        model.openQuickViewDetails()
        val opened = model.await { it.view == View.BOOK && !it.busy }
        assertEquals(key, opened.book?.key)
        assertEquals(View.BROWSE, opened.bookOrigin)
        assertNull(opened.quickView)
    }

    @Test
    fun aStoredNovelIsShownAtOnceWithItsEdits() = browsing { model, library ->
        val listed = model.state.value.novels.first { it.url == "/story" }
        library.remember(key, listed.copy(description = "Stored"), listOf(io.grimoire.api.model.novel.Chapter("/c", "One")))
        library.updateBookMetadata(key) { it.copy(overrides = NovelOverrides(title = "My title")) }
        model.openQuickView(sourceId, "/story")
        val preview = checkNotNull(model.state.value.quickView)
        assertFalse(preview.loading)
        assertEquals("My title", preview.novel.title)
        assertEquals("Stored", preview.novel.description)
    }

    @Test
    fun aFailureStaysOnTheSheetAndCannotBeAdded() = browsing { model, library ->
        model.openQuickView(sourceId, "/empty")
        val failed = model.await { it.quickView?.loading == false }
        assertEquals("The source returned no chapters", failed.quickView?.error)
        assertNull(failed.error)
        model.setQuickViewLibrary(true)
        model.await { !it.busy && it.error != null }
        assertNull(library.book(NovelKey(sourceId, "/empty")))
        assertThrows(IllegalStateException::class.java) { model.openQuickView(sourceId, "/not-listed") }
    }

    @Test
    fun globalSearchResultsArePreviewedFromTheirOwnSource() = browsing { model, _ ->
        model.showGlobalSearch()
        model.await { !it.busy && it.globalSearch != null }
        // Only the search results are on screen, so the catalog behind them is not offered.
        assertThrows(IllegalStateException::class.java) { model.openQuickView(sourceId, "/story") }
        model.searchAllSources("found")
        model.await { it.globalSearch?.pending == 0 && it.globalSearch?.results?.isNotEmpty() == true }
        model.openQuickView(sourceId, "/found")
        val preview = checkNotNull(model.await { it.quickView?.loading == false }.quickView)
        assertEquals(NovelKey(sourceId, "/found"), preview.key)
        assertEquals("A synopsis", preview.novel.description)
        val refused = assertThrows(IllegalStateException::class.java) { model.openQuickView(sourceId + 1, "/found") }
        assertEquals("This title is no longer listed", refused.message)
    }

    /** Starts a preview whose source ignores cancellation, runs [meanwhile], then lets the source answer and waits for it. */
    private suspend fun answerLate(model: ReaderModel, url: String, meanwhile: suspend () -> Unit) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        System.getProperties()[GATE] = arrayOf(started, release)
        try {
            model.openQuickView(sourceId, url)
            val answering = checkNotNull(model.quickViewJob)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            meanwhile()
            release.countDown()
            withTimeout(5_000) { answering.join() }
        } finally {
            release.countDown()
            System.getProperties().remove(GATE)
        }
    }

    @Test
    fun aLateAnswerNeverReopensOrReplacesASheet() = browsing { model, _ ->
        for (url in listOf("/slow", "/slow-failure")) {
            answerLate(model, url) { model.closeQuickView() }
            assertNull(model.state.value.quickView)

            answerLate(model, url) {
                model.openQuickView(sourceId, "/story")
                model.await { it.quickView?.loading == false }
            }
            val shown = checkNotNull(model.state.value.quickView)
            assertEquals("/story", shown.key.url)
            assertNull(shown.error)
            assertNull(model.state.value.error)
            model.closeQuickView()
        }
    }

    @Test
    fun aBrowserCheckClosesTheSheetAndRetryOpensItAgain() {
        val challenges = BrowserChallenges()
        browsing(challenges) { model, _ ->
            model.openQuickView(sourceId, "/blocked")
            val blocked = model.await { it.quickView == null && it.error != null }
            assertEquals(View.BROWSE, blocked.view)
            assertEquals(true, challenges.state.value?.retryable)
            assertTrue(challenges.retry())
            val retried = model.await { it.quickView?.loading == false }
            assertEquals("/blocked", retried.quickView?.key?.url)
            assertNull(retried.quickView?.error)
            assertNull(retried.error)
        }
    }

    @Test
    fun aRetryAfterLeavingBrowseOpensNothing() {
        val challenges = BrowserChallenges()
        browsing(challenges) { model, _ ->
            model.openQuickView(sourceId, "/blocked")
            model.await { it.quickView == null && it.error != null }
            model.showLibrary()
            assertTrue(challenges.retry())
            assertEquals(View.LIBRARY, model.state.value.view)
            assertNull(model.state.value.quickView)
        }
    }

    /** Android keys a novel by its listing's URL, never by the one its details give, and so does the desktop. */
    @Test
    fun aNovelIsStoredUnderItsListingAddressAsAndroidStoresIt() = browsing { model, library ->
        model.openQuickView(sourceId, "/moved")
        val preview = checkNotNull(model.await { it.quickView?.loading == false }.quickView)
        assertEquals(NovelKey(sourceId, "/moved"), preview.key)
        model.setQuickViewLibrary(true)
        model.await { !it.busy && it.library.isNotEmpty() }
        assertEquals("/moved", library.book(NovelKey(sourceId, "/moved"))?.novel?.url)
        assertNull(library.book(key))
    }

    @Test
    fun aSourceThatSpellsTheUrlInFullStillKeysByTheListing() = browsing { model, library ->
        model.openQuickView(sourceId, "/buddy")
        val preview = checkNotNull(model.await { it.quickView?.loading == false }.quickView)
        assertNull(preview.error)
        assertEquals(buddy, preview.key)
        // The chapter list is asked for with the source's own URL, as Android asks: this source refuses another.
        assertEquals(2, preview.chapters?.size)
        model.setQuickViewLibrary(true)
        model.await { !it.busy && it.library.isNotEmpty() }
        val book = checkNotNull(library.book(buddy))
        assertEquals("/buddy", book.novel.url)
        assertNull(library.book(buddyInFull))
        // The sync id Android makes for the novel it lists at /buddy.
        assertEquals(SyncIds.novelId(sourceId, "/buddy"), SyncIds.novelId(book.key.sourceId, book.key.url))

        // A refresh asks with the source's URL too.
        model.openQuickViewDetails()
        model.await { it.view == View.BOOK && !it.busy }
        model.refreshBook()
        val refreshed = model.await { !it.busy }
        assertNull(refreshed.error)
        assertEquals(buddy, refreshed.book?.key)
    }

    /** What an older desktop stored under the details URL, with what was kept for it. */
    private fun storeOlderDesktopCopy(library: LocalLibrary, model: ReaderModel, hidden: Boolean = false) {
        val listed = model.state.value.novels.first { it.url == "/buddy" }
        library.remember(buddyInFull, listed.copy(url = buddyInFull.url, description = "Older"),
            listOf(io.grimoire.api.model.novel.Chapter("/c/1", "One", 0L, 1f), io.grimoire.api.model.novel.Chapter("/c/2", "Two", 0L, 2f)))
        library.favorite(buddyInFull, true)
        val shelf = library.ensureCategory(if (hidden) "Secret" else "Shelf", hidden = hidden)
        library.updateBookMetadata(buddyInFull) { it.copy(categoryId = shelf, userRating = 9) }
        runBlocking { model.markChapters(listOf(io.grimoire.reading.ChapterKey(buddyInFull, "/c/1")), read = true) }
    }

    private fun assertFoldedIntoTheListing(library: LocalLibrary) {
        assertNull(library.book(buddyInFull))
        val book = checkNotNull(library.book(buddy))
        assertTrue(book.favorite)
        assertEquals(9, book.userRating)
        assertEquals("Shelf", library.categories().first { it.id == book.categoryId }.name)
        assertEquals(setOf("/c/1"), book.readChapters)
    }

    @Test
    fun anOlderDesktopCopyFoldsIntoTheListingWhenAddedFromTheSheet() = browsing { model, library ->
        storeOlderDesktopCopy(library, model)
        model.openQuickView(sourceId, "/buddy")
        val preview = checkNotNull(model.await { it.quickView?.loading == false }.quickView)
        assertNull(preview.error)
        assertEquals(buddy, preview.key)
        // Nothing is folded until the novel is added or opened.
        assertNotNull(library.book(buddyInFull))
        model.setQuickViewLibrary(true)
        model.await { !it.busy && it.library.any { book -> book.key == buddy } }
        assertFoldedIntoTheListing(library)
    }

    @Test
    fun anOlderDesktopCopyFoldsIntoTheListingWhenOpenedFromBrowse() = browsing { model, library ->
        storeOlderDesktopCopy(library, model)
        model.details(model.state.value.novels.first { it.url == "/buddy" })
        val opened = model.await { it.view == View.BOOK && !it.busy }
        assertNull(opened.error)
        assertEquals(buddy, opened.book?.key)
        assertFoldedIntoTheListing(library)
        assertEquals(listOf(buddy), library.saved().map { it.key })
    }

    @Test
    fun aMigrationTargetIsKeyedByTheSearchResult() = browsing { model, library ->
        val old = NovelKey(sourceId + 1, "/elsewhere")
        library.remember(old, io.grimoire.api.model.novel.Novel(old.url, "Buddy", io.grimoire.api.model.lang.Language.EN),
            listOf(io.grimoire.api.model.novel.Chapter("/c/1", "One", 0L, 1f)))
        library.favorite(old, true)
        model.openSaved(checkNotNull(library.book(old)))
        model.await { it.view == View.BOOK && !it.busy && it.book?.key == old }
        model.startMigration("buddy")
        model.await { it.migration?.pending == 0 && it.migration?.results?.any { r -> r.novels.isNotEmpty() } == true }
        model.previewMigration(sourceId, "/buddy")
        val preview = checkNotNull(model.await { !it.busy && it.migration?.preview != null }.migration?.preview)
        assertEquals("/buddy", preview.targetNovel.url)
        // Asked with the source's own URL: this source gives no chapters for the listed one.
        assertEquals(2, preview.targetChapters.size)
        model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = false)
        model.await { !it.busy && library.book(buddy) != null }
        assertNull(library.book(buddyInFull))
        assertTrue(checkNotNull(library.book(buddy)).favorite)
    }

    @Test
    fun anOlderCopyOnAHiddenShelfIsNotPreviewedOrFolded() = browsing { model, library ->
        storeOlderDesktopCopy(library, model, hidden = true)
        model.openQuickView(sourceId, "/buddy")
        val preview = checkNotNull(model.await { it.quickView?.loading == false }.quickView)
        assertTrue(preview.error != null)
        assertNull(preview.fetched)
        assertNotNull(library.book(buddyInFull))
        assertNull(library.book(buddy))
    }

    @Test
    fun aSheetKeepsLoadingWhileBrowseRepublishes() = browsing { model, _ ->
        answerLate(model, "/slow") {
            model.showBrowse()
            model.await { !it.busy }
            // The fixture answers even when cancelled; most sources would not.
            assertEquals(true, model.quickViewJob?.isActive)
        }
        val preview = checkNotNull(model.state.value.quickView)
        assertEquals("/slow", preview.key.url)
        assertFalse(preview.loading)
        assertEquals(2, preview.chapters?.size)
    }

    @Test
    fun aStoredNovelIsRefreshedBeforeItOpensOnline() = browsing { model, library ->
        val listed = model.state.value.novels.first { it.url == "/story" }
        library.remember(key, listed, listOf(io.grimoire.api.model.novel.Chapter("/c", "One")))
        model.openQuickView(sourceId, "/story")
        assertEquals(1, model.state.value.quickView?.chapters?.size)
        model.openQuickViewDetails()
        val opened = model.await { !it.busy && (it.view == View.BOOK || it.error != null) }
        assertNull(opened.error)
        assertTrue(opened.book?.chapters.orEmpty().map { it.url }.containsAll(listOf("/c/1", "/c/2")))
    }

    @Test
    fun aSheetStillLoadingDoesNotOpenOffline() = browsing { model, _ ->
        answerLate(model, "/slow") {
            model.offline(true)
            model.openQuickViewDetails()
            val refused = model.await { !it.busy && it.error != null }
            assertEquals("Novel refresh is unavailable offline", refused.error)
            assertEquals(View.BROWSE, refused.view)
        }
    }

    @Test
    fun aStoredNovelOpensOffline() = browsing { model, library ->
        val listed = model.state.value.novels.first { it.url == "/story" }
        library.remember(key, listed, listOf(io.grimoire.api.model.novel.Chapter("/c", "One")))
        model.openQuickView(sourceId, "/story")
        model.offline(true)
        model.openQuickViewDetails()
        val opened = model.await { !it.busy && (it.view == View.BOOK || it.error != null) }
        assertNull(opened.error)
        assertEquals(listOf("/c"), opened.book?.chapters?.map { it.url })
    }

    @Test
    fun hiddenNovelsAreNotPreviewed() = browsing { model, library ->
        val listed = model.state.value.novels.first { it.url == "/story" }
        library.remember(key, listed, listOf(io.grimoire.api.model.novel.Chapter("/c", "One")))
        library.favorite(key, true)
        model.openQuickView(sourceId, "/story")
        val shelf = library.ensureCategory("Secret", hidden = true)
        library.updateBookMetadata(key) { it.copy(categoryId = shelf) }
        assertNull(model.clientState().quickView)
        model.closeQuickView()
        assertThrows(IllegalStateException::class.java) { model.openQuickView(sourceId, "/story") }
    }
}

/** System property holding the latches of [QuickViewTest.answerLate]; the fixture has its own class loader. */
private const val GATE = "quickview.test.gate"
private const val PKG = "io.grimoire.extension.quickviewfixture"

/** Lists `/story`, which has details and two chapters, and `/empty`, which has none; a search finds `/found`.
 * `/slow` and `/slow-failure` wait for the gate; `/blocked` meets a browser check the first time; `/moved` is now `/story`.
 * `/buddy`'s details spell its URL in full, as NovelBuddy's do, and its chapter list is only given for that URL. */
private fun quickViewFixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "QuickViewSource", """
    package $PKG;
    import java.util.List;
    import java.util.concurrent.CountDownLatch;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.network.CloudflareException;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.model.filter.Filter;
    import io.grimoire.api.source.feature.PopularSource;
    import io.grimoire.api.source.feature.SearchSource;
    import io.grimoire.api.source.web.ChapterListSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Quick View Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class QuickViewSource implements PopularSource, SearchSource, ChapterListSource {
        private volatile boolean checked = false;
        public String getName() { return "Quick View Fixture"; }
        public Language getLang() { return Language.EN; }
        private static Novel novel(String url, String description, NovelStatus status) {
            return new Novel(url, "Title " + url, Language.EN, null, "Author", description, List.of("Fantasy"), status);
        }
        public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) {
            return page == 1 ? List.of(novel("/story", null, NovelStatus.UNKNOWN), novel("/empty", null, NovelStatus.UNKNOWN),
                novel("/slow", null, NovelStatus.UNKNOWN), novel("/slow-failure", null, NovelStatus.UNKNOWN), novel("/blocked", null, NovelStatus.UNKNOWN),
                novel("/moved", null, NovelStatus.UNKNOWN), novel("/buddy", null, NovelStatus.UNKNOWN)) : List.of();
        }
        public Object searchNovels(String query, int page, List<? extends Filter<?>> filters, Continuation<? super List<Novel>> completion) {
            return List.of(novel(query.equals("buddy") ? "/buddy" : "/found", null, NovelStatus.UNKNOWN));
        }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
            if (novel.getUrl().startsWith("/slow")) {
                CountDownLatch[] gate = (CountDownLatch[]) System.getProperties().get("$GATE");
                gate[0].countDown();
                try { gate[1].await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
                if (novel.getUrl().equals("/slow-failure")) throw new IllegalStateException("Too late");
            }
            if (novel.getUrl().equals("/blocked") && !checked) {
                checked = true;
                throw new RuntimeException("Blocked", new CloudflareException("https://example.test/blocked"));
            }
            if (novel.getUrl().endsWith("/buddy")) return novel("https://example.test/buddy", "A synopsis", NovelStatus.ONGOING);
            return novel(novel.getUrl().equals("/moved") ? "/story" : novel.getUrl(), "A synopsis", NovelStatus.ONGOING);
        }
        public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
            if (novel.getUrl().equals("/buddy")) throw new IllegalStateException("Asked with the listing URL");
            return novel.getUrl().equals("/empty") ? List.of()
                : List.of(new Chapter("/c/1", "One", 0L, 1f), new Chapter("/c/2", "Two", 0L, 2f));
        }
    }
""".trimIndent())
