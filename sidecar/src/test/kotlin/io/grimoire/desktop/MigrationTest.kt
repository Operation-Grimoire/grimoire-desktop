package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.network.CloudflareException
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

private const val LISTED = "io.grimoire.extension.migrationlistedfixture"
private const val WHOLE = "io.grimoire.extension.migrationwholefixture"

class MigrationTest {
    @get:Rule val temp = TemporaryFolder()

    private val old = NovelKey(10L, "/old")
    private val target = NovelKey(sourceIdFor(LISTED), "/found")

    private fun chapter(url: String, name: String, number: Float = -1f) = Chapter(url, name, 0L, number)
    private fun novel(key: NovelKey, title: String = "The Arcane Archive") = Novel(key.url, title, Language.EN)
    private val oldChapters = (1..4).map { chapter("/o/$it", "Chapter $it", it.toFloat()) }
    private val newChapters = (1..5).map { chapter("/n/$it", "Ch. $it", it.toFloat()) }

    // ---- Which chapter is which ----

    @Test
    fun chaptersMatchByNameThenNumber() {
        val matches = matchMigratedChapters(
            listOf(chapter("/s/p", "Prologue", 0f), chapter("/s/1", "Chapter 1: Awakening", 1f), chapter("/s/2", "Trial", 2f)),
            listOf(chapter("/t/p", " prologue ", 0f), chapter("/t/1", "Ch. 1 — Awake", 1f), chapter("/t/9", "Trial", 9f), chapter("/t/2", "Two", 2f)),
        )
        assertEquals(mapOf("/s/p" to "/t/p", "/s/1" to "/t/1", "/s/2" to "/t/9"), matches)
    }

    @Test
    fun aNumberInTheNameCountsWhenTheSourceGivesNone() {
        assertEquals(mapOf("/s" to "/t"),
            matchMigratedChapters(listOf(chapter("/s", "Chapter 12.5 The Gate")), listOf(chapter("/t", "Gate", 12.5f))))
    }

    @Test
    fun nothingIsMatchedWhenNeitherNamesNorNumbersAgree() {
        val others = listOf("Alpha", "Beta", "Gamma").mapIndexed { i, name -> chapter("/t/$i", name) }
        assertEquals(emptyMap<String, String>(), matchMigratedChapters(oldChapters, others))
        val book = SavedBook(old, novel(old), oldChapters, readChapters = setOf("/o/1", "/o/2"))
        val preview = migrationPreview(book, BrowseSource(1L, "New", "en"), novel(target), others)
        assertEquals(2, preview.sourceReadCount)
        assertEquals(0, preview.matchedReadCount)
        assertEquals("Alpha", preview.targetNextChapter)
    }

    @Test
    fun repeatedNumbersAndOtherVolumesMatchNothing() {
        // Numbering that starts again in every volume cannot say which chapter 1 is meant.
        val volumes = listOf(chapter("/s/1", "Vol. 1 Chapter 1", 1f), chapter("/s/2", "Vol. 2 Chapter 1", 1f), chapter("/s/3", "Vol. 2 Chapter 3", 3f))
        assertEquals(emptyMap<String, String>(), matchMigratedChapters(volumes, listOf(chapter("/t/1", "One", 1f))))
        assertEquals(emptyMap<String, String>(), matchMigratedChapters(listOf(chapter("/s", "One", 1f)), volumes))
        assertEquals(emptyMap<String, String>(), matchMigratedChapters(volumes, listOf(chapter("/t/3", "Vol. 1 Chapter 3 End", 3f))))
        val repeated = listOf(chapter("/t/a", "Interlude"), chapter("/t/b", "Interlude"))
        assertEquals(emptyMap<String, String>(), matchMigratedChapters(listOf(chapter("/s", "Interlude")), repeated))
    }

    @Test
    fun aDifferentNovelShowsInItsChapterNames() {
        fun named(prefix: String, vararg names: String) =
            names.mapIndexed { i, name -> chapter("/$prefix/$i", "Chapter ${i + 1}: $name", i + 1f) }
        val one = named("s", "Awakening", "The Trial", "Silver Gate", "Old Friends", "Winter Storm")
        val other = named("t", "Cooking Lesson", "Market Day", "Spice Road", "Angry Customer", "Festival")
        val retold = named("r", "Awakened", "Second Trial", "Gate of Silver", "Friends", "Storm")
        assertTrue(chapterNamesDiffer(one, other, matchMigratedChapters(one, other)))
        assertFalse(chapterNamesDiffer(one, retold, matchMigratedChapters(one, retold)))
        assertFalse("bare numbers say nothing", chapterNamesDiffer(oldChapters, newChapters, matchMigratedChapters(oldChapters, newChapters)))

        // A translation's names never look alike, so they are only compared within one language.
        val book = SavedBook(old, novel(old), one)
        fun preview(language: Language) =
            migrationPreview(book, BrowseSource(1L, "New", "en"), Novel(target.url, "Found", language), other)
        assertTrue(preview(Language.EN).namesDiffer)
        assertFalse(preview(Language.FR).namesDiffer)
    }

    @Test
    fun lockedChaptersAreNeitherCountedNorNextToRead() {
        val chapters = oldChapters.map { if (it.url == "/o/2") it.copy(locked = true) else it }
        val book = SavedBook(old, novel(old), chapters, readChapters = setOf("/o/1", "/o/2"))
        val locked = newChapters.map { if (it.url == "/n/1" || it.url == "/n/3") it.copy(locked = true) else it }
        val preview = migrationPreview(book, BrowseSource(1L, "New", "en"), novel(target), locked)
        assertEquals(1, preview.sourceReadCount)
        assertEquals(1, preview.matchedReadCount)
        assertEquals("Ch. 2", preview.targetFirstChapter)
        assertEquals("Ch. 4", preview.targetNextChapter)
    }

    // ---- What a failure needs ----

    @Test
    fun failuresAreClassifiedAndABrowserCheckIsTakenOver() {
        val challenges = BrowserChallenges()
        challenges.detected("https://mirror.test/search")
        val check = sourceFailure(RuntimeException("x", BrowserCheckRequired("https://mirror.test/search")), challenges)
        assertEquals(SourceFailure(SourceFailureKind.BROWSER_CHECK, "https://mirror.test/search"), check)
        assertNull("the caller offers it, not the app-wide card", challenges.state.value)

        challenges.detected("https://other.test/")
        sourceFailure(CloudflareException("https://mirror.test/"), challenges)
        assertEquals("another site's check stays", "other.test", challenges.state.value?.site)

        assertEquals(SourceFailureKind.UNREACHABLE, sourceFailure(RuntimeException(IOException("refused")), null).kind)
        assertEquals(SourceFailureKind.FAILED, sourceFailure(IllegalStateException("parse"), null).kind)
    }

    @Test
    fun answersKeepTheOrderTheyArriveInAndARetryReplacesItsOwn() {
        fun source(id: Long, name: String) = BrowseSource(id, name, "en")
        fun found(id: Long, name: String) = SourceSearchResult(source(id, name), listOf(novel(old)))
        val failed = SourceSearchResult(source(2, "Beta"), emptyList(), "x", SourceFailure(SourceFailureKind.FAILED))
        val state = listOf(found(3, "Zeta"), failed, found(1, "Alpha"))
            .fold(MigrationState(old, "x", searching = setOf(1, 2, 3))) { st, result -> st.answered(result) }
        assertEquals(listOf("Zeta", "Beta", "Alpha"), state.results.map { it.source.name })
        assertEquals(0, state.pending)
        val retried = state.copy(searching = setOf(2)).answered(found(2, "Beta"))
        assertEquals(listOf("Zeta", "Alpha", "Beta"), retried.results.map { it.source.name })
    }

    // ---- Searching ----

    /** A model on the page of the old copy, with [fixture] installed. */
    private fun migrating(fixture: (Path) -> Path = ::listedFixture, challenges: BrowserChallenges? = null,
        test: suspend (ReaderModel, LocalLibrary) -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true), challenges = challenges)
            try {
                model.load(fixture(temp.newFolder().toPath()))
                model.await { !it.busy && it.sources.isNotEmpty() }
                library.remember(old, novel(old), oldChapters)
                library.favorite(old, true)
                model.openSaved(checkNotNull(library.book(old)))
                model.await { it.view == View.BOOK && !it.busy && it.book?.key == old }
                test(model, library)
            } finally {
                model.close()
            }
        }
    }

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(5_000) { state.first(condition) }
    private suspend fun ReaderModel.searched() = checkNotNull(await { it.migration?.pending == 0 }.migration)

    @Test
    fun wholeBookSourcesAreNeverSearched() = migrating(::wholeBookFixture) { model, _ ->
        model.startMigration("arcane")
        val migration = model.searched()
        assertTrue(migration.candidates.isEmpty())
        assertTrue(migration.results.isEmpty())
    }

    @Test
    fun onlySavedLanguagesAndSelectedSourcesAreSearched() = migrating { model, _ ->
        model.startMigration("arcane", languages = listOf("fr"))
        assertTrue(model.searched().candidates.isEmpty())

        model.startMigration("arcane", languages = listOf("en"), sourceIds = emptySet())
        val none = model.searched()
        assertEquals(listOf(target.sourceId), none.candidates.map { it.sourceId })
        assertTrue(none.results.isEmpty())

        // Selecting it later searches it for the same title.
        model.searchMigrationSources(listOf(target.sourceId))
        assertEquals(listOf("/found"), model.await { it.migration?.results?.isNotEmpty() == true }.migration!!.results.single().novels.map { it.url })
    }

    @Test
    fun aBlockedSourceSaysWhereToVerifyAndIsSearchedAgain() {
        val challenges = BrowserChallenges()
        migrating(challenges = challenges) { model, _ ->
            model.startMigration("blocked")
            val blocked = model.searched().results.single()
            assertEquals(SourceFailure(SourceFailureKind.BROWSER_CHECK, "https://example.test/check"), blocked.failure)
            assertNull(challenges.state.value)

            model.searchMigrationSources(listOf(target.sourceId))
            val again = checkNotNull(model.await { it.migration?.results?.singleOrNull()?.failure == null }.migration)
            assertEquals(listOf("/found"), again.results.single().novels.map { it.url })
        }
    }

    @Test
    fun aSearchInBrowseLeavesTheBrowserCheckNotice() {
        val challenges = BrowserChallenges()
        migrating(challenges = challenges) { model, _ ->
            challenges.detected("https://example.test/check")
            model.showBrowse()
            model.await { it.view == View.BROWSE && !it.busy }
            model.searchAllSources("blocked")
            model.await { it.globalSearch.pending == 0 && it.globalSearch.results.isNotEmpty() }
            assertEquals("Browse only shows that the source failed", "example.test", challenges.state.value?.site)
        }
    }

    @Test
    fun aTargetThatDoesNotLoadSaysWhyAndIsPreviewedAgain() = migrating { model, _ ->
        model.startMigration("empty")
        model.searched()
        model.previewMigration(target.sourceId, "/empty")
        val failed = model.await { it.migration?.previewFailure != null }
        assertEquals(SourceFailureKind.NO_CHAPTERS, failed.migration?.previewFailure?.kind)
        assertNull(failed.error)
        model.clearMigrationPreview()
        assertNull(model.state.value.migration?.previewFailure)
        assertEquals("the results stay for another choice", 1, model.state.value.migration?.results?.size)
    }

    @Test
    fun migratingFromASearchCarriesReadingOver() = migrating { model, library ->
        library.markChapters(listOf(ChapterKey(old, "/o/1")), read = true, now = 5L)
        model.openSaved(checkNotNull(library.book(old)))
        model.await { !it.busy && it.book?.readChapters?.isNotEmpty() == true }
        model.startMigration("arcane")
        model.searched()
        model.previewMigration(target.sourceId, "/found")
        val preview = checkNotNull(model.await { it.migration?.preview != null }.migration?.preview)
        assertEquals(1, preview.matchedReadCount)
        assertEquals("Chapter 2", preview.sourceNextChapter)
        assertEquals("Ch. 2", preview.targetNextChapter)
        assertEquals(1_700_000_000_000L, preview.targetUpdatedAt)
        model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = true)
        val moved = model.await { !it.busy && it.book?.key == target }
        assertNull(moved.migration)
        assertEquals(setOf("/n/1"), moved.book?.readChapters)
        assertEquals(listOf(target), library.saved().map { it.key })
    }

    // ---- What moves ----

    private fun LocalLibrary.addOld() {
        remember(old, novel(old), oldChapters)
        favorite(old, true)
    }

    private fun LocalLibrary.save(key: NovelKey, vararg urls: String) = urls.forEach { url ->
        val payload = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Text of $url"))))
        val attempt = checkNotNull(claim(ChapterKey(key, url)) {})
        commit(attempt, PreparedDownload(payload, downloadDigest(payload), 3)) {}
    }

    private fun move(progress: Boolean = true, shelf: Boolean = true, details: Boolean = true, remove: Boolean = true) = BookMigration(
        old, target, novel(target, "Arcane, retold"), newChapters, matchMigratedChapters(oldChapters, newChapters),
        LISTED, progress, shelf, details, remove,
    )

    @Test
    fun everythingAboutTheNovelMovesInOneTransaction() {
        var commits = 0
        var fail = false
        LocalLibrary(temp.newFolder().toPath()) { boundary ->
            if (boundary == StorageCheckpoint.AFTER_COMMIT) commits++
            if (boundary == StorageCheckpoint.BEFORE_COMMIT && fail) { fail = false; error("Disk full") }
        }.use { library ->
            library.addOld()
            library.setHistoryRecording(true)
            library.markChapters(listOf(ChapterKey(old, "/o/1")), read = true, now = 5L)
            library.position(ChapterKey(old, "/o/2"), 7, 3, portable = PortableChapterProgress(0.62, 8, 3))
            library.flush()
            val overrides = NovelOverrides(title = "My title", author = "Me", description = "Mine", customCoverUrl = "https://c.test/1.png")
            library.updateBookMetadata(old) {
                it.copy(overrides = overrides, lastReadAt = 1234L, resumeChapterUrl = "/o/2", userRating = 8)
            }
            library.setNuLink(NuLink(old, "arcane", "Arcane", "old.pkg", 9L))
            commits = 0

            fail = true
            assertThrows(IllegalStateException::class.java) { library.migrateBook(move(), 99L) }
            assertNull(library.book(target))
            assertTrue(library.book(old)!!.favorite)
            assertNull(library.nuLink(target))

            commits = 0
            val moved = library.migrateBook(move(), 99L)
            assertEquals(1, commits)
            assertEquals(setOf("/n/1"), moved.readChapters)
            assertEquals("read when it was read, not now", 5L, library.readReadingState(ChapterKey(target, "/n/1"))?.firstReadAt)
            assertEquals(PortableChapterProgress(0.62, null, null), moved.portableProgress["/n/2"])
            assertEquals(0.62, library.chapterProgress(ChapterKey(target, "/n/2"))!!, 1e-6)
            assertEquals("Ch. 2", moved.resumeChapter()?.name)
            assertEquals(1234L, moved.lastReadAt)
            assertEquals(overrides, moved.overrides)
            assertEquals(8, moved.userRating)
            assertEquals(NuLink(target, "arcane", "Arcane", LISTED, 9L), library.nuLink(target))
            assertFalse(library.book(old)!!.favorite)
        }
    }

    @Test
    fun aPositionStillWaitingToBeSavedMovesToo() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.addOld()
        library.position(ChapterKey(old, "/o/3"), 2, 0, portable = PortableChapterProgress(0.4, 3, 0))
        assertEquals(0.4, library.migrateBook(move(), 1L).portableProgress["/n/3"]!!.fraction, 1e-6)
    }

    @Test
    fun aNovelNeverOpenedIsNotStartedByMovingIt() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.addOld()
        assertFalse(library.migrateBook(move(), 1L).isStarted())
    }

    @Test
    fun whatIsNotSelectedStaysBehind() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.addOld()
        val shelf = library.createCategory("Shelf").last().id
        library.markChapters(listOf(ChapterKey(old, "/o/1")), read = true, now = 5L)
        library.updateBookMetadata(old) { it.copy(categoryId = shelf, userRating = 8, overrides = NovelOverrides(title = "Mine")) }
        val moved = library.migrateBook(move(progress = false, shelf = false, details = false, remove = false), 1L)
        assertTrue(moved.favorite)
        assertNull(moved.categoryId)
        assertNull(moved.userRating)
        assertTrue(moved.overrides.isEmpty)
        assertTrue(moved.readChapters.isEmpty())
        assertTrue(library.book(old)!!.favorite)
    }

    @Test
    fun aCopyAlreadyInTheLibraryKeepsWhatTheOldOneLacks() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.addOld()
        library.remember(target, novel(target), newChapters)
        library.favorite(target, true)
        library.markChapters(listOf(ChapterKey(target, "/n/4")), read = true, now = 5L)
        library.updateBookMetadata(target) { it.copy(userRating = 6, overrides = NovelOverrides(author = "Kept")) }
        val moved = library.migrateBook(move(), 1L)
        assertEquals(6, moved.userRating)
        assertEquals("Kept", moved.overrides.author)
        assertEquals(setOf("/n/4"), moved.readChapters)
    }

    @Test
    fun aHiddenNovelStaysHiddenWithoutKeepShelf() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.addOld()
        val shown = library.createCategory("Shown").last().id
        library.setDefaultCategory(shown)
        val hidden = library.createCategory("Hidden").last().id
        library.setCategoryHidden(hidden, true)
        library.updateBookMetadata(old) { it.copy(categoryId = hidden) }
        assertEquals(hidden, library.migrateBook(move(shelf = false), 1L).categoryId)
        assertTrue(library.isHiddenBook(target))
    }

    @Test
    fun oldDownloadsAreDeletedOnlyWhenAsked() {
        for (delete in listOf(false, true)) migrating { model, library ->
            library.save(old, "/o/1", "/o/2")
            library.enqueueDownloads(mapOf(old to listOf("/o/3")))
            model.seedMigrationPreviewForTest(migrationPreview(library.book(old)!!, BrowseSource(target.sourceId, "New", "en"), novel(target), newChapters))
            model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = true, deleteDownloads = delete)
            model.await { !it.busy && it.book?.key == target }
            assertEquals(if (delete) emptySet<String>() else setOf("/o/1", "/o/2"), library.book(old)!!.downloaded)
            assertEquals(!delete, "/o/3" in library.bookDownloadStatuses(old))
        }
    }
}

/** Searchable with a chapter list; "blocked" asks for a browser check once, "empty" finds a novel without chapters. */
private fun listedFixture(directory: Path): Path = sourceFixtureManifest(directory, LISTED, "ListedSource", """
    package $LISTED;
    import java.util.List;
    import java.util.stream.*;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.network.CloudflareException;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.model.filter.Filter;
    import io.grimoire.api.source.feature.SearchSource;
    import io.grimoire.api.source.web.ChapterListSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Listed Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class ListedSource implements SearchSource, ChapterListSource {
        private volatile boolean checked = false;
        public String getName() { return "Listed Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object searchNovels(String query, int page, List<? extends Filter<?>> filters, Continuation<? super List<Novel>> completion) {
            if (query.equals("blocked") && !checked) {
                checked = true;
                throw new RuntimeException("Blocked", new CloudflareException("https://example.test/check"));
            }
            return List.of(new Novel(query.equals("empty") ? "/empty" : "/found", "Found", Language.EN));
        }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
        public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
            return novel.getUrl().equals("/empty") ? List.of() : IntStream.rangeClosed(1, 5)
                .mapToObj(i -> new Chapter("/n/" + i, "Ch. " + i, i == 5 ? 1700000000000L : 0L, (float) i)).collect(Collectors.toList());
        }
    }
""".trimIndent())

/** Searchable, but each novel is one whole book without a chapter list. */
private fun wholeBookFixture(directory: Path): Path = sourceFixtureManifest(directory, WHOLE, "WholeSource", """
    package $WHOLE;
    import java.util.List;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.model.filter.Filter;
    import io.grimoire.api.source.epub.EpubSource;
    import io.grimoire.api.source.feature.SearchSource;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Whole Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class WholeSource implements SearchSource, EpubSource {
        public String getName() { return "Whole Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object searchNovels(String query, int page, List<? extends Filter<?>> filters, Continuation<? super List<Novel>> completion) {
            return List.of(new Novel("/book", "Book", Language.EN));
        }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
        public Object getEpub(Novel novel, Continuation<? super byte[]> completion) { return new byte[0]; }
    }
""".trimIndent())
