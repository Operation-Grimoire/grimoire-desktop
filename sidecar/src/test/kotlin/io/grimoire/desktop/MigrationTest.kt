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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val LISTED = "io.grimoire.extension.migrationlistedfixture"
private const val WHOLE = "io.grimoire.extension.migrationwholefixture"
private const val SLOW = "migration.test.slow"
private const val CALLS = "migration.test.calls"
private const val BYTES = "migration.test.bytes"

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

    @Test
    fun aWholeBooksPlaceInItsFileIsNotAChapterNumber() {
        fun book(prefix: String, vararg names: String) = names.mapIndexed { i, name -> chapter("/$prefix/$i", name, i + 1f) }
        val current = book("a", "Cover", "Chapter 1", "Chapter 2")
        val foreword = book("b", "Cover", "Foreword", "Ch. 1 Dawn", "Ch. 2 Dusk")
        // Its third section is chapter 2, not chapter 3; the names say which.
        assertEquals(mapOf("/a/0" to "/b/0", "/a/1" to "/b/2", "/a/2" to "/b/3"), matchCopies(current, true, foreword, true))
        val listed = listOf(chapter("/n/1", "Dawn", 1f), chapter("/n/2", "Dusk", 2f), chapter("/n/3", "Night", 3f))
        assertEquals(mapOf("/a/1" to "/n/1", "/a/2" to "/n/2"), matchCopies(current, true, listed, false))
        assertEquals(mapOf("/n/1" to "/a/1", "/n/2" to "/a/2"), matchCopies(listed, false, current, true))
        // Two books of one length match by place what the names leave open; other lengths never do.
        assertEquals(mapOf("/a/0" to "/c/0", "/a/1" to "/c/1", "/a/2" to "/c/2"), matchCopies(current, true, book("c", "Front", "I", "II"), true))
        assertEquals(emptyMap<String, String>(), matchCopies(current, true, book("c", "I", "II"), true))
    }

    @Test
    fun aWholeBookIsKnownByItsSourceOrWithoutItByItsChapters() {
        val sections = listOf(chapter("/old/0", "One"), chapter("/old/1", "Two"))
        assertTrue(isWholeBook(SavedBook(old, novel(old), sections), null))
        assertFalse(isWholeBook(SavedBook(old, novel(old), oldChapters), null))
        assertFalse(isWholeBook(SavedBook(old, novel(old), emptyList()), null))
    }

    @Test
    fun onlyTheVeryBookItselfIsLeftOut() {
        val book = NovelKey(10L, "/book/1")
        assertTrue(isSameBook(book, 10L, "/book/1"))
        assertTrue(isSameBook(NovelKey(10L, "https://z.test/book/1"), 10L, "/book/1"))
        assertTrue(isSameBook(book, 10L, "https://z.test/book/1"))
        assertFalse(isSameBook(book, 10L, "/book/12"))
        assertFalse("another source may use the same address", isSameBook(book, 11L, "/book/1"))
    }

    @Test
    fun wholeBookSourcesWaitToBeSelectedUnlessTheNovelIsOne() {
        val listed = BrowseSource(1L, "Listed", "en")
        val books = BrowseSource(2L, "Books", "all", epub = true)
        assertEquals(setOf(2L), optionalCandidates(listOf(listed, books), wholeBook = false))
        assertEquals(emptySet<Long>(), optionalCandidates(listOf(listed, books), wholeBook = true))
        assertEquals("nothing else to ask", emptySet<Long>(), optionalCandidates(listOf(books), wholeBook = false))
    }

    /** Installs [wholeBookFixture] beside the source a test loads. */
    private fun withWholeBooks(library: LocalLibrary): ExtensionManager {
        val jar = Files.readAllBytes(wholeBookFixture(temp.newFolder().toPath()).resolveSibling("source.jar"))
        val repo = OFFICIAL_REPOSITORY
        val manager = ExtensionManager(library, "1.6.0", { _, _ -> jar }, listOf(repo))
        val catalog = JSONObject().put("format", 1).put("repository", repo.repository).put("sequence", 1).put("libraries", JSONArray())
            .put("extensions", JSONArray().put(JSONObject().put("pkg", WHOLE).put("name", "Whole Fixture").put("lang", "en")
                .put("sourceClass", "$WHOLE.WholeSource").put("versionCode", 1).put("versionName", "1.0").put("sourceVersionCode", 1)
                .put("coreApi", "1.6").put("hostLibraries", JSONArray()).put("file", "whole.jar").put("sha256", sha256(jar))
                .put("size", jar.size).put("iconUrl", "https://example.invalid/whole.png")))
        library.extensionWrite { db ->
            db.execute("UPDATE extension_repositories SET catalog=?, sequence=1, index_sha256=? WHERE repository=?",
                catalog.toString().toByteArray(), "a".repeat(64), repo.repository)
        }
        manager.install(repo.repository, WHOLE)
        return manager
    }

    @Test
    fun aNovelReadByChapterAsksAWholeBookSourceOnlyWhenItIsSelected() = migrating(extensions = ::withWholeBooks) { model, _ ->
        val books = sourceIdFor(WHOLE)
        model.startMigration("arcane")
        val usual = model.searched()
        assertEquals(setOf(target.sourceId, books), usual.candidates.map { it.sourceId }.toSet())
        assertEquals(setOf(books), usual.optional)
        assertEquals(listOf(target.sourceId), usual.results.map { it.source.sourceId })

        model.searchMigrationSources(listOf(books))
        assertEquals(setOf(target.sourceId, books), model.searched().results.map { it.source.sourceId }.toSet())

        model.startMigration("arcane", sourceIds = setOf(books))
        assertEquals(listOf(books), model.searched().results.map { it.source.sourceId })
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

    /** Both are IOExceptions: a mirror that answered with something else was reached, one without an address was not. */
    @Test
    fun aSourceThatAnsweredIsNotCalledUnreachable() = migrating { model, _ ->
        for ((query, kind) in listOf("refused" to SourceFailureKind.FAILED, "unreachable" to SourceFailureKind.UNREACHABLE)) {
            model.startMigration(query)
            assertEquals(query, SourceFailure(kind), model.searched().results.single().failure)
        }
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

    /** A model on the page of the old copy [from], with [fixture] installed. */
    private fun migrating(fixture: (Path) -> Path = ::listedFixture, challenges: BrowserChallenges? = null, from: NovelKey = old,
        chapters: List<Chapter> = oldChapters, extensions: (LocalLibrary) -> ExtensionManager? = { null }, test: suspend (ReaderModel, LocalLibrary) -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true), extensions(library), challenges = challenges)
            try {
                model.load(fixture(temp.newFolder().toPath()))
                model.await { !it.busy && it.sources.isNotEmpty() }
                library.remember(from, novel(from), chapters)
                library.favorite(from, true)
                model.openSaved(checkNotNull(library.book(from)))
                model.await { it.view == View.BOOK && !it.busy && it.book?.key == from }
                test(model, library)
            } finally {
                model.close()
            }
        }
    }

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(5_000) { state.first(condition) }
    private suspend fun ReaderModel.searched() = checkNotNull(await { it.migration?.pending == 0 }.migration)

    @Test
    fun theNovelsOwnSourceIsSearchedForOtherCopiesInAnyLanguage() = migrating(from = target, chapters = newChapters) { model, library ->
        library.markChapters(listOf(ChapterKey(target, "/n/1")), read = true, now = 5L)
        library.save(target, "/n/1", "/n/2")
        model.openSaved(checkNotNull(library.book(target)))
        model.await { !it.busy && it.book?.downloaded?.size == 2 }
        model.startMigration("editions", languages = listOf("fr"))
        val migration = model.searched()
        assertEquals(listOf(target.sourceId), migration.candidates.map { it.sourceId })
        assertEquals("never itself", listOf("/second"), migration.results.single().novels.map { it.url })
        assertThrows(IllegalStateException::class.java) { model.previewMigration(target.sourceId, target.url) }

        // The other copy lists chapters at the same addresses: each novel keeps its own.
        val second = NovelKey(target.sourceId, "/second")
        model.previewMigration(second.sourceId, second.url)
        assertEquals(1, model.await { it.migration?.preview != null }.migration?.preview?.matchedReadCount)
        library.remember(second, novel(second), newChapters)
        library.save(second, "/n/1")
        model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = true, deleteDownloads = true)
        val moved = model.await { !it.busy && it.book?.key == second }.book!!
        assertEquals(setOf("/n/1"), moved.readChapters)
        assertEquals("only the old copy's downloads go", setOf("/n/1"), moved.downloaded)
        assertTrue(library.book(target)!!.downloaded.isEmpty())
        assertFalse(library.book(target)!!.favorite)
        assertEquals(listOf(second), library.saved().map { it.key })
    }

    @Test
    fun anAnswerToASearchThatWasReplacedIsDropped() = replacesASearch("slow")

    /** Cancelling does not stop a source that then fails: its failure still arrives. */
    @Test
    fun aFailureOfASearchThatWasReplacedIsDropped() = replacesASearch("slow failure")

    private fun replacesASearch(query: String) = migrating { model, _ ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        System.getProperties()[SLOW] = arrayOf(entered, release)
        try {
            model.startMigration(query)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val replaced = model.migrationJob!!
            model.startMigration("arcane")
            val current = model.searched()
            assertFalse(replaced.isCompleted)
            release.countDown()
            withTimeout(5_000) { replaced.join() }
            assertEquals(current, model.state.value.migration)
            assertEquals("arcane", current.query)
            assertEquals(listOf("/found"), current.results.single().novels.map { it.url })
        } finally {
            release.countDown()
            System.getProperties().remove(SLOW)
        }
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
    fun refreshingAFailedComparisonUsesTheNewSearchUrl() = migrating { model, _ ->
        model.startMigration("rotating")
        val stale = model.searched().results.single().novels.single()
        assertEquals("/empty", stale.url)
        model.previewMigration(target.sourceId, stale.url)
        model.await { it.migration?.previewFailure != null }
        model.clearMigrationPreview()
        model.searchMigrationSources(listOf(target.sourceId))
        val fresh = model.searched().results.single().novels.single()
        assertEquals("/found", fresh.url)
        assertThrows(IllegalStateException::class.java) { model.previewMigration(target.sourceId, stale.url) }
        model.previewMigration(target.sourceId, fresh.url)
        assertEquals(fresh.url, model.await { it.migration?.preview != null }.migration!!.preview!!.targetNovel.url)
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

    /** The visit changed nothing at the source: it asks again, and can be verified again. */
    @Test
    fun aSourceStillBlockedAfterItsVisitSaysSoAgain() {
        val challenges = BrowserChallenges()
        migrating(challenges = challenges) { model, _ ->
            model.startMigration("walled")
            val first = model.searched().results.single()
            model.searchMigrationSources(listOf(target.sourceId))
            val again = model.await { it.migration?.pending == 0 && it.migration.results.single() !== first }.migration!!.results.single()
            assertEquals(SourceFailure(SourceFailureKind.BROWSER_CHECK, "https://example.test/wall"), again.failure)
            assertNull(challenges.state.value)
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
    fun aTargetWhoseSourceAsksForACheckIsComparedOnceItIsVerified() {
        val challenges = BrowserChallenges()
        migrating(challenges = challenges) { model, _ ->
            model.startMigration("guarded")
            model.searched()
            model.previewMigration(target.sourceId, "/guarded")
            val blocked = model.await { it.migration?.previewFailure != null }
            assertEquals(SourceFailure(SourceFailureKind.BROWSER_CHECK, "https://example.test/guarded"), blocked.migration?.previewFailure)
            assertFalse(blocked.migration!!.previewLoading)
            assertNull(blocked.migration.preview)
            assertNull("the window offers it itself", challenges.state.value)
            assertNull(blocked.error)
            model.previewMigration(target.sourceId, "/guarded")
            val loaded = model.await { it.migration?.preview != null }.migration!!
            assertNull(loaded.previewFailure)
            assertEquals(5, loaded.preview?.targetChapters?.size)
        }
    }

    // ---- Whole books ----

    private val edition = NovelKey(sourceIdFor(WHOLE), "/book/1")
    private val other = NovelKey(sourceIdFor(WHOLE), "/book/2")

    /** On the page of a book of three chapters, its second read, whose source has another edition. */
    private fun withEditions(test: suspend (ReaderModel, LocalLibrary, AtomicInteger) -> Unit) {
        val calls = AtomicInteger()
        System.getProperties()[CALLS] = calls
        System.getProperties()[BYTES] = EpubSourceTest.book(listOf("Foreword" to "Words first.") + EpubSourceTest.CHAPTERS)
        val chapters = EpubSourceTest.CHAPTERS.mapIndexed { i, (name) -> chapter("/book/1/$i", name, i + 1f) }
        try {
            migrating(::wholeBookFixture, from = edition, chapters = chapters) { model, library ->
                library.markChapters(listOf(ChapterKey(edition, "/book/1/1")), read = true, now = 5L)
                model.openSaved(checkNotNull(library.book(edition)))
                model.await { !it.busy && it.book?.readChapters?.isNotEmpty() == true }
                model.startMigration("book")
                val found = model.searched()
                assertTrue(found.optional.isEmpty())
                assertEquals(listOf("/book/2"), found.results.single().novels.map { it.url })
                model.previewMigration(other.sourceId, other.url)
                model.await { it.migration?.preview != null }
                test(model, library, calls)
            }
        } finally {
            listOf(CALLS, BYTES).forEach(System.getProperties()::remove)
        }
    }

    @Test
    fun aWholeBookIsDownloadedWhenAskedComparedAndStoredOnce() = withEditions { model, library, calls ->
        val unknown = checkNotNull(model.state.value.migration?.preview)
        assertNotNull(unknown.toDownload)
        assertEquals("Them", unknown.targetNovel.author)
        assertFalse(unknown.namesDiffer)
        assertEquals("choosing it downloads nothing", 0, calls.get())
        model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = true)
        assertEquals("Download this book first", model.await { !it.busy && it.error != null }.error)
        assertNull(library.book(other))

        model.downloadMigrationTarget()
        val preview = checkNotNull(model.await { it.migration?.preview?.toDownload == null }.migration?.preview)
        assertEquals(4, preview.targetChapters.size)
        assertEquals(1, preview.matchedReadCount)
        assertEquals("Foreword", preview.targetFirstChapter)
        assertEquals("Downloaded Book", preview.targetNovel.title)
        assertNull("nothing is stored before Migrate", library.book(other))

        model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = true)
        val moved = model.await { !it.busy && it.book?.key == other }.book!!
        assertEquals(1, calls.get())
        assertFalse(java.nio.file.Files.exists(preview.file!!.path))
        assertTrue(java.nio.file.Files.readAllBytes(library.sourceOriginal(other)!!).contentEquals(System.getProperties()[BYTES] as ByteArray))
        assertEquals("the same chapter, one place later", setOf(moved.chapters[2].url), moved.readChapters)
        assertEquals(4, moved.downloaded.size)
        assertEquals("Words first.", (library.downloaded(ChapterKey(other, moved.chapters[0].url))!!.first().content as PageContent.Text).text)
        assertEquals(listOf(other), library.saved().map { it.key })
    }

    @Test
    fun aBookThatCannotBeDownloadedOrReadKeepsTheComparisonAndTheOldCopy() = withEditions { model, library, calls ->
        val good = System.getProperties()[BYTES] as ByteArray
        System.getProperties()[BYTES] = ByteArray(0)
        model.downloadMigrationTarget()
        val quota = model.await { it.migration?.previewFailure != null }.migration!!
        assertEquals(SourceFailure(SourceFailureKind.FAILED, detail = "Daily download limit reached."), quota.previewFailure)
        assertNotNull(quota.preview?.toDownload)

        System.getProperties()[BYTES] = "not a zip".toByteArray()
        model.downloadMigrationTarget()
        assertEquals(SourceFailure(SourceFailureKind.UNREADABLE), model.await { it.migration?.previewFailure?.kind == SourceFailureKind.UNREADABLE }.migration?.previewFailure)
        assertTrue(library.book(edition)!!.favorite)

        System.getProperties()[BYTES] = good
        model.downloadMigrationTarget()
        assertEquals(4, model.await { it.migration?.preview?.toDownload == null }.migration?.preview?.targetChapters?.size)
        assertEquals(3, calls.get())
        val staged = model.state.value.migration!!.preview!!.file!!.path
        assertTrue(java.nio.file.Files.exists(staged))
        model.cancelMigration()
        assertFalse(java.nio.file.Files.exists(staged))
        assertNull(library.sourceOriginal(other))
    }

    @Test
    fun aBookAlreadyHereIsComparedAndMovedToWithoutAnotherDownload() = withEditions { model, library, calls ->
        library.rememberSourceBook(other, Novel(other.url, "Second", Language.EN))
        val (epub, chapters) = parseSourceEpub(System.getProperties()[BYTES] as ByteArray, other.url, "Second")
        library.storeSourceEpub(other, epub, chapters, 1L)
        library.markChapters(listOf(ChapterKey(other, "/book/2/0")), read = true, now = 6L)
        model.previewMigration(other.sourceId, other.url)
        val preview = checkNotNull(model.await { it.migration?.preview?.targetChapters?.size == 4 }.migration?.preview)
        assertNull(preview.toDownload)
        assertEquals("Downloaded Book", preview.targetNovel.title)
        model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = false)
        val moved = model.await { !it.busy && it.book?.key == other }.book!!
        assertEquals(setOf("/book/2/0", "/book/2/2"), moved.readChapters)
        assertEquals(4, moved.downloaded.size)
        assertEquals(0, calls.get())
        assertEquals(setOf(edition, other), library.saved().map { it.key }.toSet())
    }

    @Test
    fun aBookFileMovesInOneTransactionOverAnOlderCopy() {
        var fail = false
        LocalLibrary(temp.newFolder().toPath()) { boundary ->
            if (boundary == StorageCheckpoint.BEFORE_COMMIT && fail) { fail = false; error("Disk full") }
        }.use { library ->
            library.addOld()
            val shelf = library.createCategory("Shelf").last().id
            library.markChapters(listOf(ChapterKey(old, "/o/1")), read = true, now = 5L)
            library.updateBookMetadata(old) { it.copy(categoryId = shelf, userRating = 8) }
            // The target was here once, in an edition whose chapters sat elsewhere.
            library.remember(other, novel(other), listOf(chapter("/book/2/0", "Chapter 2", 1f)))
            library.markChapters(listOf(ChapterKey(other, "/book/2/0")), read = true, now = 6L)
            val path = temp.newFile("preview.epub").toPath()
            java.nio.file.Files.write(path, EpubSourceTest.book(listOf("Chapter 1" to "One.", "Chapter 2" to "Two.")))
            val (epub, chapters) = parseSourceEpub(path, other.url, "Second")
            val listed = sourceEpubChapters(other.url, chapters)
            val move = BookMigration(old, other, novel(other), listed, matchCopies(oldChapters, false, listed, true), WHOLE,
                carryProgress = true, carryShelf = true, carryDetails = true, removeOriginal = true, file = SourceBookFile(epub, chapters, path, null))
            fail = true
            assertThrows(IllegalStateException::class.java) { library.migrateBook(move, 9L) }
            assertEquals(1, library.book(other)!!.chapters.size)
            assertTrue(library.book(old)!!.favorite)

            val moved = library.migrateBook(move, 9L)
            assertEquals(-1L, java.nio.file.Files.mismatch(path, library.sourceOriginal(other)!!))
            // "Chapter 2" of the older copy only counts: nothing says it is the second chapter of this file. It stays beside the list.
            assertEquals(setOf("/book/2/0"), moved.readChapters)
            assertEquals(2, moved.downloaded.size)
            assertEquals(shelf, moved.categoryId)
            assertEquals(8, moved.userRating)
            assertFalse(library.book(old)!!.favorite)
        }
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
    fun theCopyAlreadyInTheLibraryKeepsItsStateWhenItsUrlsChanged() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.addOld()
        library.remember(target, novel(target), newChapters.map { it.copy(url = "/before" + it.url) })
        library.favorite(target, true)
        library.markChapters(listOf(ChapterKey(target, "/before/n/4")), read = true, now = 5L)
        library.save(target, "/before/n/3")
        library.markChapters(listOf(ChapterKey(old, "/o/1")), read = true, now = 6L)

        val moved = library.migrateBook(move(), 9L)
        assertEquals(newChapters, moved.chapters)
        assertEquals(setOf("/n/1", "/n/4"), moved.readChapters)
        assertEquals(setOf("/n/3"), moved.downloaded)
        assertEquals(5L, library.readReadingState(ChapterKey(target, "/n/4"))?.firstReadAt)
        assertNull(library.downloaded(ChapterKey(target, "/before/n/3")))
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

/**
 * Searchable with a chapter list; "blocked" asks for a browser check once and "walled" always, "empty" finds a novel
 * without chapters, "guarded" one whose list asks for a check once, "editions" two, and "slow" waits for the test.
 * "refused" is a mirror that answered with nothing usable, and "unreachable" one that never did.
 */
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
        private volatile boolean guarded = true;
        public String getName() { return "Listed Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object searchNovels(String query, int page, List<? extends Filter<?>> filters, Continuation<? super List<Novel>> completion) {
            if (query.equals("rotating") && !checked) {
                checked = true;
                return List.of(new Novel("/empty", "Found", Language.EN));
            }
            if (query.equals("blocked") && !checked) {
                checked = true;
                throw new RuntimeException("Blocked", new CloudflareException("https://example.test/check"));
            }
            if (query.equals("walled")) throw new RuntimeException("Blocked", new CloudflareException("https://example.test/wall"));
            if (query.equals("refused")) throw new java.io.UncheckedIOException(new java.io.IOException("Mirror blocked or unavailable."));
            if (query.equals("unreachable")) {
                try { new java.net.Socket().connect(java.net.InetSocketAddress.createUnresolved("mirror.invalid", 443)); }
                catch (java.io.IOException failure) { throw new RuntimeException("Mirrors unavailable", new java.io.IOException("Mirrors unavailable", failure)); }
            }
            if (query.startsWith("slow")) {
                java.util.concurrent.CountDownLatch[] wait = (java.util.concurrent.CountDownLatch[]) System.getProperties().get("$SLOW");
                wait[0].countDown();
                try { wait[1].await(); } catch (InterruptedException stopped) { throw new RuntimeException(stopped); }
                if (query.equals("slow failure")) throw new RuntimeException("Late");
                return List.of(new Novel("/late", "Late", Language.EN));
            }
            if (query.equals("editions")) return List.of(new Novel("/found", "Found", Language.EN), new Novel("/second", "Found", Language.EN));
            return List.of(new Novel(query.equals("empty") || query.equals("guarded") ? "/" + query : "/found", "Found", Language.EN));
        }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
        public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
            if (novel.getUrl().equals("/guarded") && guarded) {
                guarded = false;
                throw new RuntimeException("Blocked", new CloudflareException("https://example.test/guarded"));
            }
            return novel.getUrl().equals("/empty") ? List.of() : IntStream.rangeClosed(1, 5)
                .mapToObj(i -> new Chapter("/n/" + i, "Ch. " + i, i == 5 ? 1700000000000L : 0L, (float) i)).collect(Collectors.toList());
        }
    }
""".trimIndent())

/** Two editions of one whole book. An empty file stands for a used-up quota, which the source words itself. */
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
            return List.of(new Novel("/book/1", "Book", Language.EN), new Novel("/book/2", "Book", Language.EN));
        }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
            return new Novel(novel.getUrl(), "Book", Language.EN, null, "Them", null, List.of(), NovelStatus.COMPLETED);
        }
        public Object getEpub(Novel novel, Continuation<? super byte[]> completion) {
            ((java.util.concurrent.atomic.AtomicInteger) System.getProperties().get("$CALLS")).incrementAndGet();
            byte[] bytes = (byte[]) System.getProperties().get("$BYTES");
            if (bytes.length == 0) throw new RuntimeException("Failed", new Quota("Daily download limit reached."));
            return bytes;
        }
        private static final class Quota extends java.io.IOException {
            Quota(String message) { super(message); }
        }
    }
""".trimIndent())
