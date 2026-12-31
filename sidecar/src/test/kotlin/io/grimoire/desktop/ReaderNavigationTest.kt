package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** Going from one chapter to another in the reader, and what happens to the open chapter when the other cannot load. */
class ReaderNavigationTest {
    @get:Rule val temp = TemporaryFolder()

    private val key = NovelKey(sourceIdFor(PKG), "/story")

    /** A novel of four chapters with [saved] downloaded and chapter [open] on screen, read by nobody yet. */
    private fun reading(open: Int, vararg saved: Int, source: Boolean = true, test: suspend (ReaderModel, LocalLibrary) -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val chapters = (1..4).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            library.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
            library.setHistoryRecording(true)
            for (n in saved) {
                val chapter = ChapterKey(key, "/c/$n")
                val payload = encodeChapterContent((0..2).map { NovelPage(it, PageContent.Text("Paragraph $it of chapter $n")) })
                library.commit(checkNotNull(library.claim(chapter) {}), PreparedDownload(payload, downloadDigest(payload), 15)) {}
            }
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            try {
                if (source) {
                    model.load(fixture(temp.newFolder().toPath()))
                    model.await { !it.busy && it.sources.isNotEmpty() }
                }
                model.openSaved(checkNotNull(library.book(key)))
                model.await { it.view == View.BOOK && !it.busy }
                model.read(chapters[open - 1])
                model.await { it.view == View.READER && !it.busy }
                test(model, library)
            } finally {
                model.close()
            }
        }
    }

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(10_000) { state.first(condition) }

    private suspend fun ReaderModel.settle(action: ReaderModel.() -> Unit): ReaderState {
        action()
        return await { !it.busy }
    }

    /** The reader is as it was before the refused move: same chapter, same page, still saving where the user reads. */
    private suspend fun assertStillReading(model: ReaderModel, library: LocalLibrary, before: ReaderState, message: String) {
        val after = model.state.value
        assertEquals(message, after.error)
        assertEquals(View.READER, after.view)
        assertEquals(before.chapter, after.chapter)
        assertSame(before.projection, after.projection)
        assertEquals(emptySet<String>(), after.book?.readChapters)
        assertEquals(emptySet<String>(), library.book(key)?.readChapters)
        assertEquals(before.chapter?.url, library.book(key)?.resumeChapterUrl)
        assertEquals(listOf(before.chapter?.url), library.openedHistory().map { it.chapter.key.url })

        val chapter = ChapterKey(key, before.chapter!!.url)
        model.position(chapter, paragraph = 1, offset = 0, observed = before.projection!!, progress = 0.5)
        model.flushPosition()
        assertNull(model.state.value.positionNotice)
        assertEquals(0.5, library.chapterProgress(chapter)!!, 1e-6)
    }

    @Test
    fun aPageThatIsLoadedAgainOpensTheChapterWhereTheReaderWas() = reading(1, 1, 2) { model, _ ->
        fun shown() = model.state.value.toJson { false }.getJSONObject("restoreViewport").let { it.getInt("index") to it.getInt("offset") }
        // Nothing was read yet.
        model.pageLost()
        assertEquals(0 to 0, shown())
        model.position(ChapterKey(key, "/c/1"), paragraph = 2, offset = 30, observed = model.state.value.projection!!, progress = 0.5)
        // The page keeps to where it opened the chapter while it lives.
        assertEquals(0 to 0, shown())
        model.pageLost()
        assertEquals(2 to 30, shown())
        // The place belongs to this chapter only.
        model.settle { readNext() }
        assertEquals(0 to 0, shown())
        model.pageLost()
        assertEquals(0 to 0, shown())
    }

    @Test
    fun nextOntoAChapterThatIsNotDownloadedStaysOnTheUnreadChapterOffline() = reading(1, 1) { model, library ->
        model.offline(true)
        val before = model.state.value
        model.settle { readNext() }
        assertStillReading(model, library, before, "Download this chapter before reading offline")
    }

    @Test
    fun previousAndTheChapterListAlsoStayOnTheOpenChapterOffline() = reading(2, 2) { model, library ->
        model.offline(true)
        val before = model.state.value
        model.settle { readPrevious() }
        assertEquals("Download this chapter before reading offline", model.state.value.error)
        model.settle { read(before.book!!.chapters[3]) }
        assertStillReading(model, library, before, "Download this chapter before reading offline")
    }

    @Test
    fun nextOntoADownloadedChapterOfflineOpensItAndMarksTheOneBeforeRead() = reading(1, 1, 2) { model, library ->
        model.offline(true)
        val after = model.settle { readNext() }
        assertNull(after.error)
        assertEquals(View.READER, after.view)
        assertEquals("/c/2", after.chapter?.url)
        assertEquals(setOf("/c/1"), after.book?.readChapters)
        assertEquals(setOf("/c/1"), library.book(key)?.readChapters)
    }

    @Test
    fun nextWithoutTheNovelsExtensionStaysOnTheUnreadChapter() = reading(1, 1, source = false) { model, library ->
        val before = model.state.value
        model.settle { readNext() }
        assertStillReading(model, library, before, "Install this novel's extension to read chapters that have not been downloaded")
    }

    @Test
    fun aChapterIsReadOnlyOnceTheNextOneHasLoaded() = reading(1, 1) { model, library ->
        assertEquals("/c/2", model.settle { readNext() }.chapter?.url)
        assertEquals(setOf("/c/1"), library.book(key)?.readChapters)

        // The source fails on chapter 3, so chapter 2 was not finished by going on to it.
        val failed = model.settle { readNext() }
        assertEquals("HTTP 503", failed.error)
        assertFalse("/c/2" in library.book(key)!!.readChapters)
        assertTrue("/c/1" in library.book(key)!!.readChapters)
    }

    @Test
    fun hasReadableContentAcceptsTextOrImageAndRejectsBlankOrSeparatorOnly() {
        assertTrue(hasReadableContent(listOf(NovelPage(0, PageContent.Text("Hello")))))
        assertTrue(hasReadableContent(listOf(NovelPage(0, PageContent.Image("https://example.test/plate.png")))))
        assertTrue(hasReadableContent(listOf(NovelPage(0, PageContent.Separator()), NovelPage(1, PageContent.Image("https://example.test/plate.png")))))
        assertFalse(hasReadableContent(emptyList()))
        assertFalse(hasReadableContent(listOf(NovelPage(0, PageContent.Text("   \n\t  ")))))
        assertFalse(hasReadableContent(listOf(NovelPage(0, PageContent.Separator()))))
        assertFalse(hasReadableContent(listOf(NovelPage(0, PageContent.Image("   ")))))
    }

    @Test
    fun failedAndEmptyChapterLoadsNeverUpdateContinueHistoryOrSyncOutbox() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val database = DesktopSyncDatabase(library)
            val mirror = DesktopLibraryMirror(java.util.Random(1))
            database.transaction {
                LibraryAccount(it).claim("owner")
                mirror.install(it)
            }
            val chapters = (1..6).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            library.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
            library.favorite(key, true)
            library.setHistoryRecording(true)
            val ch1Key = ChapterKey(key, "/c/1")
            val payload = encodeChapterContent((0..2).map { NovelPage(it, PageContent.Text("Paragraph $it of chapter 1")) })
            library.commit(checkNotNull(library.claim(ch1Key) {}), PreparedDownload(payload, downloadDigest(payload), 15)) {}

            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            try {
                model.load(fixture(temp.newFolder().toPath()))
                model.await { !it.busy && it.sources.isNotEmpty() }
                model.openSaved(checkNotNull(library.book(key)))
                model.await { it.view == View.BOOK && !it.busy }

                // Establish chapter 1 as the valid Continue / resume / history place.
                model.settle { read(chapters[0]) }
                model.position(ch1Key, paragraph = 1, offset = 12, observed = model.state.value.projection!!, progress = 0.4)
                model.flushPosition()
                model.back()
                model.await { it.view == View.BOOK && !it.busy }

                val baselineBook = checkNotNull(library.book(key))
                assertEquals("/c/1", baselineBook.resumeChapterUrl)
                assertEquals("/c/1", baselineBook.continueChapter()?.url)
                val baselineLastReadAt = baselineBook.lastReadAt
                assertTrue(baselineLastReadAt > 0L)
                assertEquals(listOf("/c/1"), library.openedHistory().map { it.chapter.key.url })
                // Clear already-queued sync_changes from opening ch1 so any stray write on failure stands out cleanly.
                LibraryRows(library).exec("DELETE FROM sync_changes")

                // Try failing loads via BOTH direct open (fromContinue = false) and Continue open (fromContinue = true):
                // - /c/3: HTTP 503 network/server error
                // - /c/4: Cloudflare challenge exception
                // - /c/5: blank text + separator only ("The chapter has no readable content")
                for (chapterIndex in listOf(2, 3, 4)) {
                    for (fromContinue in listOf(false, true)) {
                        val after = model.settle { read(chapters[chapterIndex], fromContinue = fromContinue) }
                        assertEquals("failed load must stay on BookDetail", View.BOOK, after.view)
                        assertTrue("failed load should surface an error", !after.error.isNullOrBlank())

                        val bookAfter = checkNotNull(library.book(key))
                        assertEquals("resumeChapterUrl untouched on failure", "/c/1", bookAfter.resumeChapterUrl)
                        assertEquals("continueChapter untouched on failure", "/c/1", bookAfter.continueChapter()?.url)
                        assertEquals("lastReadAt untouched on failure", baselineLastReadAt, bookAfter.lastReadAt)
                        assertEquals("reading history untouched on failure", listOf("/c/1"), library.openedHistory().map { it.chapter.key.url })
                        assertNull("no checkpoint written for failed chapter", library.chapterProgress(ChapterKey(key, chapters[chapterIndex].url)))
                        assertEquals(
                            "sync_changes must receive no resume/chapter write for failed chapter",
                            0L,
                            LibraryRows(library).long("SELECT COUNT(*) FROM sync_changes"),
                        )
                    }
                }

                // An illustration-only chapter (/c/6, image with no prose) STILL loads and records history, Continue, and sync!
                val imageChapter = model.settle { read(chapters[5]) }
                assertNull(imageChapter.error)
                assertEquals(View.READER, imageChapter.view)
                assertEquals("/c/6", imageChapter.chapter?.url)
                val bookAfterImage = checkNotNull(library.book(key))
                assertEquals("/c/6", bookAfterImage.resumeChapterUrl)
                assertEquals("/c/6", bookAfterImage.continueChapter()?.url)
                assertEquals("/c/6", library.openedHistory().first().chapter.key.url)
                assertTrue(
                    "sync_changes should record resume after readable illustration chapter loads",
                    (LibraryRows(library).long("SELECT COUNT(*) FROM sync_changes") ?: 0L) > 0L,
                )
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun sidebarNavigationFromBookDetailQueuesWhileBusyAndLatestClickWins() = runBlocking {
        val gate = arrayOf(java.util.concurrent.CountDownLatch(1), java.util.concurrent.CountDownLatch(1))
        System.getProperties()[NAV_GATE] = gate
        try {
            LocalLibrary(temp.newFolder().toPath()).use { library ->
                val gatedKey = NovelKey(sourceIdFor(GATED_PKG), "/story")
                library.remember(gatedKey, Novel(gatedKey.url, "Slow Story", Language.EN, initialized = true),
                    listOf(Chapter("/c/1", "Chapter 1", 0L, 1f)))
                library.favorite(gatedKey, true)
                val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
                try {
                    model.load(gatedFixture(temp.newFolder().toPath()))
                    model.await { !it.busy && it.sources.isNotEmpty() }
                    model.openSaved(checkNotNull(library.book(gatedKey)))
                    model.await { it.view == View.BOOK && !it.busy }

                    // Start a slow operation on BookDetail so busy == true.
                    model.refreshBook()
                    assertTrue(gate[0].await(10, java.util.concurrent.TimeUnit.SECONDS))
                    assertTrue(model.state.value.busy)

                    // Clicking Library while busy is queued instead of silently dropped.
                    model.showLibrary()
                    gate[1].countDown()
                    val back = model.await { it.view == View.LIBRARY && !it.busy }
                    assertNull(back.book)

                    // Open BookDetail again, verify latest-wins across rapid clicks while busy.
                    gate[0] = java.util.concurrent.CountDownLatch(1)
                    gate[1] = java.util.concurrent.CountDownLatch(1)
                    model.openSaved(checkNotNull(library.book(gatedKey)))
                    model.await { it.view == View.BOOK && !it.busy }
                    model.refreshBook()
                    assertTrue(gate[0].await(10, java.util.concurrent.TimeUnit.SECONDS))
                    model.showLibrary()
                    model.showHistory()
                    gate[1].countDown()
                    val hist = model.await { it.view == View.HISTORY && !it.busy }
                    assertNull(hist.book)

                    // showDownloads() eagerly leaves BookDetail.
                    model.openSaved(checkNotNull(library.book(gatedKey)))
                    model.await { it.view == View.BOOK && !it.busy }
                    model.showDownloads()
                    val downloads = model.await { it.view == View.DOWNLOADS && !it.busy }
                    assertNull(downloads.book)

                    // A queued navigation preserves the error from an operation that just failed.
                    gate[0] = java.util.concurrent.CountDownLatch(1)
                    gate[1] = java.util.concurrent.CountDownLatch(1)
                    System.setProperty(NAV_FAIL, "true")
                    model.openSaved(checkNotNull(library.book(gatedKey)))
                    model.await { it.view == View.BOOK && !it.busy }
                    model.refreshBook()
                    assertTrue(gate[0].await(10, java.util.concurrent.TimeUnit.SECONDS))
                    model.showSettings()
                    gate[1].countDown()
                    val settingsAfterFailure = model.await { it.view == View.SETTINGS && !it.busy }
                    assertEquals("HTTP 503", settingsAfterFailure.error)
                } finally {
                    model.close()
                }
            }
        } finally {
            gate[1].countDown()
            System.getProperties().remove(NAV_GATE)
            System.getProperties().remove(NAV_FAIL)
        }
    }

    @Test
    fun aListThatOnlyGrowsKeepsTheOpeningAndItsCommands() {
        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", it.toLong(), it.toFloat()) }
        val book = SavedBook(key, Novel(key.url, "Story", Language.EN), chapters)
        val open = ReaderState(view = View.BOOK, book = book)
        fun token(state: ReaderState) = state.toJson { false }.getString("chapterSession")
        fun next(change: (SavedBook) -> SavedBook) = open.copy(book = change(book)).revisedFrom(open)

        val grown = next { it.copy(chapters = chapters.map { c -> c.copy(uploadDate = 99L) } + Chapter("/c/4", "Chapter 4", 0L, 4f)) }
        assertEquals(token(open), token(grown))
        assertTrue(grown.accepts("downloadChapters", token(open)))

        val replaced = next { it.copy(chapters = listOf(chapters[0].copy(name = "Another")) + chapters.drop(1)) }
        val withheld = next { it.copy(withheld = setOf("/c/2")) }
        val removed = next { it.copy(chapters = chapters.drop(1)) }
        for (changed in listOf(replaced, withheld, removed)) {
            assertFalse(changed.accepts("downloadChapters", token(open)))
            assertTrue(changed.accepts("downloadChapters", token(changed)))
            // The chapter on screen is still the one that was opened.
            assertTrue(changed.accepts("position", token(open)))
            assertEquals(open.toJson { false }.getString("openingSession"), changed.toJson { false }.getString("openingSession"))
        }
        assertFalse(open.accepts("position", token(ReaderState())))
        assertFalse(open.copy(recoveryOpen = true).accepts("read", token(open)))
    }

    @Test
    fun aChapterWithANewDateStillOpensFromTheShownList() = reading(1, 1, 2) { model, library ->
        val shown = model.state.value.book!!
        library.remember(key, shown.novel, shown.chapters.map { it.copy(uploadDate = 99L, translator = "Someone") })
        val after = model.settle { read(shown.chapters[1]) }
        assertNull(after.error)
        assertEquals("/c/2", after.chapter?.url)
    }

    @Test
    fun aFinishedChapterIsMarkedEvenWhenTheReaderHasGoneOn() = reading(1, 1, 2) { model, library ->
        val before = model.state.value
        model.position(ChapterKey(key, "/c/1"), paragraph = 1, offset = 0, observed = before.projection!!, progress = 0.5)
        model.markCurrentChapterRead(afterScroll = true)
        model.back()
        model.await { it.view == View.BOOK && it.chapterSession != before.chapterSession }
        withTimeout(10_000) { while ("/c/1" !in library.book(key)!!.readChapters) kotlinx.coroutines.delay(10) }
    }
}

private const val NAV_GATE = "navigation.test.gate"
private const val NAV_FAIL = "navigation.test.fail"
private const val GATED_PKG = "io.grimoire.extension.gatednavfixture"

private fun gatedFixture(directory: Path): Path = sourceFixtureManifest(directory, GATED_PKG, "GatedNavSource", """
    package $GATED_PKG;
    import java.util.List;
    import java.util.concurrent.CountDownLatch;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.source.web.ChapterListSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Gated Nav Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class GatedNavSource implements ChapterListSource {
        public String getName() { return "Gated Nav Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
            CountDownLatch[] gate = (CountDownLatch[]) System.getProperties().get("$NAV_GATE");
            if (gate != null) {
                gate[0].countDown();
                try { gate[1].await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
            }
            if ("true".equals(System.getProperty("$NAV_FAIL"))) throw new IllegalStateException("HTTP 503");
            return novel;
        }
        public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
            return List.of(new Chapter("/c/1", "Chapter 1", 0L, 1f));
        }
    }
""".trimIndent())

private const val PKG = "io.grimoire.extension.navigationfixture"

/**
 * Serves chapters with distinct outcomes:
 * - /c/3 throws HTTP 503
 * - /c/4 throws CloudflareException
 * - /c/5 returns only blank text and a separator (no readable content)
 * - /c/6 returns an illustration-only page (image with no text)
 * - all others return normal text
 */
private fun fixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "NavigationSource", """
    package $PKG;
    import java.util.List;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.network.CloudflareException;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.source.web.PageListSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Navigation Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class NavigationSource implements PageListSource {
        public String getName() { return "Navigation Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
        public Object getPageList(Chapter chapter, Continuation<? super List<NovelPage>> completion) {
            if (chapter.getUrl().equals("/c/3")) throw new IllegalStateException("HTTP 503");
            if (chapter.getUrl().equals("/c/4")) throw new RuntimeException("Blocked", new CloudflareException("https://example.test/c/4"));
            if (chapter.getUrl().equals("/c/5")) return List.of(new NovelPage(0, new PageContent.Text("   ")), new NovelPage(1, new PageContent.Separator()));
            if (chapter.getUrl().equals("/c/6")) return List.of(new NovelPage(0, new PageContent.Image("https://example.test/plate.png")));
            return List.of(new NovelPage(0, new PageContent.Text("Text of " + chapter.getName())));
        }
    }
""".trimIndent())
