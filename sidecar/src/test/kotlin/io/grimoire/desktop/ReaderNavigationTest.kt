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
}

private const val PKG = "io.grimoire.extension.navigationfixture"

/** Serves every chapter but the third, which fails as a server error does. */
private fun fixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "NavigationSource", """
    package $PKG;
    import java.util.List;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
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
            return List.of(new NovelPage(0, new PageContent.Text("Text of " + chapter.getName())));
        }
    }
""".trimIndent())
