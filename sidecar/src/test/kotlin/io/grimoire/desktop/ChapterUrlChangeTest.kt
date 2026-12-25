package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.storage.downloadDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A source that lists its chapters under other URLs: which stored chapter is which, when the new list is
 * refused, and that everything kept for a chapter stays with it.
 */
class ChapterUrlChangeTest {
    @get:Rule val temp = TemporaryFolder()

    private val key = NovelKey(sourceIdFor(PKG), "/novel/shadow-slave")
    private val novel = Novel(key.url, "Shadow Slave", Language.EN, initialized = true)
    private val at = 1_700_000_000_000L

    private fun chapter(url: String, name: String, number: Number = -1, locked: Boolean = false) =
        Chapter(url, name, chapterNumber = number.toFloat(), locked = locked)

    /** The site's list before it changed every chapter address, and after. */
    private fun before(count: Int) = (1..count).map { chapter("/shadow-slave/chapter-$it", "Chapter $it: Title $it", it) }
    private fun after(count: Int) = (1..count).map { chapter("/title/77/c-$it-${it * 31}", "Chapter $it: Title $it", it) }

    private fun matched(existing: List<Chapter>, fetched: List<Chapter>) = matchChapters(existing, fetched).map { it?.url }

    // ---- Which chapter is which ----

    @Test
    fun theUrlWinsOverTheNameAndTheNumber() {
        val existing = listOf(chapter("/1", "One", 1), chapter("/2", "Two", 2))
        // "/1" was renamed and renumbered, and a new chapter took its old name and number.
        assertEquals(listOf("/1", null, "/2"), matched(existing, listOf(chapter("/1", "Renamed", 9), chapter("/9", "One", 1), chapter("/2", "Two", 2))))
    }

    @Test
    fun aNameMatchesOnlyWhenItIsTheOnlyOneOnBothSides() {
        assertEquals(listOf(null, "/a"), matched(listOf(chapter("/a", " One ")), listOf(chapter("/n0", "Prologue"), chapter("/n1", "One"))))
        val twice = listOf(chapter("/a", "Interlude"), chapter("/b", "Interlude"))
        assertEquals(listOf(null, null), matched(twice, listOf(chapter("/n1", "Interlude"), chapter("/n2", "Interlude"))))
        assertEquals(listOf(null), matched(twice, listOf(chapter("/n1", "Interlude"))))
        assertEquals(listOf(null, null), matched(twice.take(1), listOf(chapter("/n1", "Interlude"), chapter("/n2", "Interlude"))))
        assertEquals(listOf(null), matched(listOf(chapter("/a", " ")), listOf(chapter("/n1", ""))))
        // As on Android: a name one stored chapter kept its URL for is free for the other, but counts in the whole new list.
        assertEquals(listOf("/a", null), matched(twice, listOf(chapter("/a", "Interlude"), chapter("/n2", "Interlude"))))
        assertEquals(listOf("/a", "/b"), matched(twice, listOf(chapter("/a", "Renamed"), chapter("/n2", "Interlude"))))
    }

    // ---- When the new list is refused ----

    @Test
    fun onlyAShorterListCanBeCutOff() {
        val strangers = (1..40).map { chapter("/x/$it", "Stranger $it") }
        val existing = before(40)
        fun plan(fetched: List<Chapter>) = planChapterRefresh(existing, fetched)
        val refused = ChapterRefreshPlan.Keep(ISSUE_CHAPTER_LIST_CHANGED)
        assertEquals(refused, plan(existing.take(19)))
        assertEquals(refused, plan(after(40).take(19)))
        assertEquals(refused, plan(strangers.take(39)))
        // Half of the list is still a plausible removal, as before.
        assertTrue(plan(existing.take(20)) is ChapterRefreshPlan.Apply)
        // As long as the stored list, or longer: not cut off, whatever it holds.
        assertTrue(plan(strangers) is ChapterRefreshPlan.Apply)
        assertEquals(ChapterRefreshPlan.Keep(ISSUE_NO_CHAPTERS), plan(emptyList()))
    }

    @Test
    fun aRenamedChapterIsNewsOnlyWhenItWasUnlocked() {
        val existing = listOf(chapter("/a", "One", 1), chapter("/b", "Two", 2, locked = true))
        val plan = planChapterRefresh(existing, listOf(chapter("/n1", "One", 1), chapter("/n2", "Two", 2), chapter("/n3", "Three", 3)))
        assertEquals(ChapterRefreshPlan.Apply(
            listOf(FoundChapter(chapter("/n2", "Two", 2), unlocked = true), FoundChapter(chapter("/n3", "Three", 3), unlocked = false)),
            moved = mapOf("/a" to "/n1", "/b" to "/n2"),
        ), plan)
    }

    @Test
    fun aCutOffListUnderNewUrlsIsRefusedAndNothingMoves() = library { library ->
        library.remember(key, novel, before(100))
        library.favorite(key, true)
        library.read("/shadow-slave/chapter-3")
        val outcome = library.applyRefresh(key, novel, after(100).take(30), requireFavorite = true, now = 2L)
        assertEquals(RefreshOutcome.Updated(0, ISSUE_CHAPTER_LIST_CHANGED), outcome)
        val book = library.book(key)!!
        assertEquals(before(100), book.chapters)
        assertEquals(setOf("/shadow-slave/chapter-3"), book.readChapters)
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, library.updateIssues().single().message)
        assertTrue(library.libraryUpdates().isEmpty())
    }

    @Test
    fun anotherNovelsListIsRefusedOnceSomethingIsReadBegunDownloadedOrQueued() {
        val other = (1..45).map { chapter("/other/$it", "Chapter $it: ${it * 37} tales", it) }
        val url = before(3).last().url
        val uses = listOf<LocalLibrary.() -> Unit>(
            { read(url) },
            { scroll(url, 0.3, 1) },
            { download(url) },
            { enqueueDownloads(mapOf(key to listOf(url))) },
        )
        for (use in uses) library { library ->
            library.remember(key, novel, before(40))
            library.use()
            val rows = library.rows() - "books"
            assertEquals(RefreshOutcome.Updated(0, ISSUE_CHAPTERS_UNRECOGNISED),
                library.applyRefresh(key, novel, other, requireFavorite = false, now = 2L))
            assertEquals(before(40), library.book(key)!!.chapters)
            assertEquals(rows, library.rows() - "books")
            // Its own new list is taken.
            assertEquals(1, library.applyRefresh(key, novel, after(41), requireFavorite = false, now = 3L).newChapters)
        }
        library { library ->
            library.remember(key, novel, before(40))
            library.applyRefresh(key, novel, other, requireFavorite = false, now = 2L)
            assertEquals(other, library.book(key)!!.chapters)
        }
    }

    // ---- What is kept for a chapter ----

    @Test
    fun aLongNovelWhoseSourceChangedEveryUrlKeepsEverythingAndOnlyNewChaptersAreNews() = library { library ->
        // The oldest 1,000 were saved when the site spelled its titles another way.
        val saved = before(3157).map { if (it.chapterNumber <= 1000) it.copy(name = "C.${it.chapterNumber.toInt()} Title ${it.chapterNumber.toInt()}") else it }
        val listed = after(3278)
        library.remember(key, novel, saved)
        library.favorite(key, true)
        library.updateBookMetadata(key) { it.copy(alerts = NewChapterAlerts(notify = true, autoDownload = true)) }
        library.setHistoryRecording(true)
        val read = saved.take(3000).map { ChapterKey(key, it.url) }
        library.markChapters(read, read = true, now = at)
        val states = library.readingStates()
        assertEquals(3000, states.count { it.value.firstReadAt != null })
        val downloaded = saved.subList(2990, 3010).map { it.url }
        downloaded.forEach { library.download(it) }
        for (n in listOf(3001, 3002, 3003)) library.scroll(saved[n - 1].url, 0.1 * (n - 3000), paragraph = n - 3000)
        library.checkpoint(saved[3002].url)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, saved[3002].url), "Shadow Slave", saved[3002].name), at)
        library.selectResumeChapter(ChapterKey(key, saved[3002].url))
        library.enqueueDownloads(mapOf(key to listOf(saved[3150].url)))
        val old = library.book(key)!!
        val moved = saved.map { it.url }.zip(listed.map { it.url }).toMap()

        val outcome = library.applyRefresh(key, novel, listed, requireFavorite = true, now = at + 5) as RefreshOutcome.Updated

        assertNull(outcome.warning)
        assertEquals(121, outcome.newChapters)
        assertEquals(listed.drop(3157), outcome.found)
        assertEquals(moved, outcome.moved)
        assertEquals(listed.drop(3157).map { it.url }.toSet(), library.libraryUpdates().map { it.key.url }.toSet())
        assertTrue(library.updateIssues().isEmpty())
        val book = library.book(key)!!
        assertEquals(listed, book.chapters)
        assertEquals(old.readChapters.map(moved::get).toSet(), book.readChapters)
        assertEquals(3000, book.readChapters.size)
        assertEquals(states.entries.associate { (url, state) -> moved.getValue(url) to state.copy(key = ChapterKey(key, moved.getValue(url))) },
            library.readingStates())
        assertEquals(old.portableProgress.mapKeys { moved[it.key] }, book.portableProgress)
        assertEquals(old.position!!.copy(chapterUrl = listed[3002].url), book.position)
        assertEquals(listed[3002].url, book.resumeChapterUrl)
        assertEquals(old.lastReadAt, book.lastReadAt)
        assertEquals(0.3, library.chapterProgress(ChapterKey(key, listed[3002].url))!!, 1e-6)
        assertEquals(ChapterKey(key, listed[3002].url), library.readReadingCheckpoint(ChapterKey(key, listed[3002].url))!!.key)
        assertEquals(listOf(listed[3002].url), library.openedHistory().map { it.chapter.key.url })
        assertEquals(downloaded.map(moved::get).toSet(), book.downloaded)
        for (url in downloaded) assertEquals(text(url), library.downloaded(ChapterKey(key, moved.getValue(url))))
        assertEquals(listOf(listed[3150].url), library.novelQueue(key).map { it.key.url })
        library.assertNothingLeftBehind(listed)

        // The next refresh finds nothing to do.
        assertEquals(RefreshOutcome.Updated(0), library.applyRefresh(key, novel, listed, requireFavorite = true, now = at + 9))
        assertEquals(book, library.book(key))
    }

    @Test
    fun aFailedRefreshLeavesEveryRowUnderItsOldUrl() {
        var fail = false
        val directory = temp.newFolder().toPath()
        LocalLibrary(directory) { if (fail && it == StorageCheckpoint.BEFORE_COMMIT) error("Disk full") }.use { library ->
            library.fill()
            val rows = library.rows()
            fail = true
            assertThrows(IllegalStateException::class.java) { library.applyRefresh(key, novel, after(31), requireFavorite = true, now = 2L) }
            fail = false
            assertEquals(rows, library.rows())
            // Nothing half done stands in the way of the next one.
            assertEquals(1, library.applyRefresh(key, novel, after(31), requireFavorite = true, now = 3L).newChapters)
            library.assertNothingLeftBehind(after(31))
        }
        LocalLibrary(directory).use { library ->
            assertEquals(setOf(after(1).single().url), library.book(key)!!.readChapters)
            assertEquals(setOf(after(2).last().url), library.book(key)!!.downloaded)
        }
    }

    @Test
    fun aChapterTakesTheUrlOfOneTheBookNoLongerLists() = library { library ->
        // Short lists may drop chapters; saved text and history of a dropped one stay under its URL.
        library.remember(key, novel, listOf(chapter("/a", "One", 1), chapter("/b", "Two", 2), chapter("/x", "Notice"), chapter("/y", "Notice 2")))
        library.setHistoryRecording(true)
        for (url in listOf("/x", "/y", "/a")) library.download(url)
        for ((order, url) in listOf("/a", "/x", "/y", "/b").withIndex()) {
            library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, url), "Shadow Slave", url), at + order)
        }
        library.applyRefresh(key, novel, listOf(chapter("/a", "One", 1), chapter("/b", "Two", 2)), requireFavorite = false, now = 2L)

        library.applyRefresh(key, novel, listOf(chapter("/x", "One", 1), chapter("/y", "Two", 2)), requireFavorite = false, now = 3L)
        // One had its own text. Two had none, and takes what is saved under its URL.
        assertEquals(text("/a"), library.downloaded(ChapterKey(key, "/x")))
        assertEquals(text("/y"), library.downloaded(ChapterKey(key, "/y")))
        assertEquals(listOf("/y" to at + 3, "/x" to at + 1), library.openedHistory().map { it.chapter.key.url to it.openedAtMillis })
        library.assertNothingLeftBehind(listOf(chapter("/x", ""), chapter("/y", "")))
    }

    @Test
    fun aPositionNotSavedYetMovesToo() = library { library ->
        library.remember(key, novel, before(3))
        library.position(ChapterKey(key, before(3)[1].url), 4, 7, portable = PortableChapterProgress(0.4, 5, 0))
        library.applyRefresh(key, novel, after(3), requireFavorite = false, now = 2L)
        val book = library.book(key)!!
        assertEquals(ReadPosition(after(3)[1].url, 4, 7), book.position)
        assertEquals(0.4, book.portableProgress.getValue(after(3)[1].url).fraction, 1e-6)
    }

    @Test
    fun aRestoredListTakesItsStateToTheNewUrlsWithoutNews() = library { library ->
        val restored = before(400).filter { it.chapterNumber.toInt() % 4 == 0 }
        library.importBackupNovel(BackupNovel(key, novel, restored, readChapters = emptySet(), favorite = true, categoryName = null,
            lastReadAt = 0L, lastUpdated = 0L, userRating = null, readerTextAlign = ReaderTextAlign.AUTO,
            chapterSortOrder = ChapterSort.NUMBER_ASC, overrides = NovelOverrides()), null, 1L)
        assertTrue(library.book(key)!!.chaptersIncomplete)
        library.markChapters(restored.map { ChapterKey(key, it.url) }, read = true, now = at)
        assertEquals(0, library.applyRefresh(key, novel, after(400), requireFavorite = true, now = 2L).newChapters)
        val book = library.book(key)!!
        assertEquals(after(400).filter { it.chapterNumber.toInt() % 4 == 0 }.map { it.url }.toSet(), book.readChapters)
        assertTrue(library.libraryUpdates().isEmpty() && !book.chaptersIncomplete)
    }

    @Test
    fun openingAStoredNovelFromItsSourceFollowsTheSameRules() = library { library ->
        library.fill()
        library.applyRefresh(key, novel, before(5), requireFavorite = true, now = 2L)
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, library.updateIssues().single().message)

        var kept: String? = null
        // A cut-off answer keeps the list, whoever asked for it.
        library.remember(key, novel, after(9)) { kept = it }
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, kept)
        assertEquals(before(30), library.book(key)!!.chapters)
        assertEquals(1, library.updateIssues().size)

        kept = null
        val book = library.remember(key, novel, after(31)) { kept = it }
        assertNull(kept)
        assertEquals(setOf(after(1).single().url), book.readChapters)
        assertEquals(setOf(after(2).last().url), book.downloaded)
        assertTrue(library.updateIssues().isEmpty())
        library.assertNothingLeftBehind(after(31))
    }

    @Test
    fun aDownloadUnderWayWhenItsChapterMovesIsFetchedFromTheNewUrl() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.remember(key, novel, before(3))
            library.enqueueDownloads(mapOf(key to listOf(before(3)[1].url)))
            val asked = CopyOnWriteArrayList<String>()
            val worker = DesktopDownloadWorker(library, Dispatchers.IO, { true }, { false }, { setOf(key.sourceId) },
                fetch = { entry ->
                    asked += entry.key.url
                    if (asked.size == 1) library.applyRefresh(key, novel, after(3), requireFavorite = false, now = 2L)
                    text(entry.key.url)
                },
                save = { repository, attempt, body -> check(repository.commit(attempt, body) is DownloadCommit.Committed) },
                changed = {}, reportError = { error(it) })
            worker.start()
            try {
                withTimeout(5_000) { while (library.book(key)!!.downloaded.isEmpty() || worker.draining) delay(10) }
                assertEquals(listOf(before(3)[1].url, after(3)[1].url), asked.toList())
                assertEquals(text(after(3)[1].url), library.downloaded(ChapterKey(key, after(3)[1].url)))
                assertEquals(DownloadRunSummary(worker.lastRun!!.finishedAt, saved = 1, failed = 0), worker.lastRun)
            } finally {
                worker.stop()?.join()
                worker.dispose()
            }
        }
    }

    @Test
    fun aReaderOpenOnAChapterThatMovesStaysOnItAndKeepsSaving() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.remember(key, novel, before(3))
            library.favorite(key, true)
            library.setHistoryRecording(true)
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            suspend fun await(condition: (ReaderState) -> Boolean) = withTimeout(10_000) { model.state.first(condition) }
            try {
                model.load(fixture(temp.newFolder().toPath()))
                await { !it.busy && it.sources.isNotEmpty() }
                model.openSaved(library.book(key)!!)
                await { it.view == View.BOOK && !it.busy }
                model.read(before(3)[1])
                val open = await { it.view == View.READER && !it.busy }
                model.position(ChapterKey(key, before(3)[1].url), 2, 0, open.projection!!, progress = 0.5)

                model.updateLibrary(null)
                val moved = await { it.libraryUpdate == null && it.lastLibraryUpdate != null && !it.busy }
                val url = after(3)[1].url
                assertEquals(1, moved.lastLibraryUpdate!!.newChapters)
                assertEquals(View.READER, moved.view)
                assertEquals(url, moved.chapter?.url)
                assertEquals(open.pages, moved.pages)
                assertEquals(2, moved.checkpointLoad!!.restore.viewport.index)
                assertNull(moved.error)
                assertEquals(0.5, library.chapterProgress(ChapterKey(key, url))!!, 1e-6)

                model.position(ChapterKey(key, url), 3, 0, moved.projection!!, progress = 0.8)
                model.flushPosition()
                assertNull(model.state.value.error)
                assertNull(model.state.value.positionNotice)
                assertEquals(0.8, library.chapterProgress(ChapterKey(key, url))!!, 1e-6)
                model.readNext()
                assertEquals(after(3)[2].url, await { !it.busy && it.chapter?.url != url }.chapter?.url)
                assertEquals(setOf(url), library.book(key)!!.readChapters)
                library.assertNothingLeftBehind(after(4))
            } finally {
                model.close()
            }
        }
    }

    /** What opening the novel from its source's listing shows. The source lists four chapters. */
    private fun opened(stored: List<Chapter>, favorite: Boolean, noted: Boolean = false, check: (ReaderState) -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.remember(key, novel, stored)
            if (favorite) library.favorite(key, true)
            if (noted) library.setUpdateIssue(key, "Shadow Slave", UpdateIssueSeverity.WARNING, ISSUE_CHAPTER_LIST_CHANGED)
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            suspend fun await(condition: (ReaderState) -> Boolean) = withTimeout(10_000) { model.state.first(condition) }
            try {
                model.load(fixture(temp.newFolder().toPath()))
                await { !it.busy && it.sources.isNotEmpty() }
                assertEquals(if (noted) 1 else 0, model.state.value.updateIssues.size)
                model.selectSource(key.sourceId)
                val listed = await { !it.busy && it.novels.isNotEmpty() }
                model.details(listed.novels.single())
                check(await { !it.busy && it.view == View.BOOK })
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun openingALibraryNovelWhoseListIsRefusedShowsTheIssue() = opened(before(30), favorite = true) {
        assertEquals(before(30), it.book!!.chapters)
        assertEquals(listOf(key to ISSUE_CHAPTER_LIST_CHANGED), it.updateIssues.map { issue -> issue.key to issue.message })
        assertNull(it.error)
    }

    @Test
    fun openingAnotherNovelWhoseListIsRefusedSaysWhy() = opened(before(30), favorite = false) {
        assertEquals(before(30), it.book!!.chapters)
        assertEquals(ISSUE_CHAPTER_LIST_CHANGED, it.error)
        assertTrue(it.updateIssues.isEmpty())
    }

    @Test
    fun openingALibraryNovelWhoseListIsTakenAgainClearsTheIssue() = opened(before(3), favorite = true, noted = true) {
        assertEquals(after(4), it.book!!.chapters)
        assertTrue(it.updateIssues.isEmpty())
        assertNull(it.error)
    }

    // ---- Helpers ----

    private fun library(test: (LocalLibrary) -> Unit) = LocalLibrary(temp.newFolder().toPath()).use(test)

    private fun text(url: String) = (0..4).map { NovelPage(it, PageContent.Text("Paragraph $it of $url")) }

    private fun LocalLibrary.download(url: String) {
        val payload = encodeChapterContent(text(url))
        val attempt = checkNotNull(claim(ChapterKey(key, url)) {})
        assertTrue(commit(attempt, PreparedDownload(payload, downloadDigest(payload), chapterWordCount(text(url)))) {} is DownloadCommit.Committed)
    }

    private fun LocalLibrary.read(url: String) = markChapters(listOf(ChapterKey(key, url)), read = true, now = at)

    private fun LocalLibrary.scroll(url: String, fraction: Double, paragraph: Int) {
        position(ChapterKey(key, url), paragraph, 0, portable = PortableChapterProgress(fraction, paragraph + 1, 0))
        flush()
    }

    private fun LocalLibrary.checkpoint(url: String) {
        val chapter = ChapterKey(key, url)
        val pages = checkNotNull(downloaded(chapter))
        val projection = ReadingProjection.create(chapter, pages, pages.mapIndexed(::ProjectedPage))
        val session = checkNotNull(registerReadingSession(checkNotNull(readObserved(chapter).observation), checkNotNull(projection.document)) {})
        assertTrue(commitReadingCheckpoint(CheckpointCommand(session, 1, checkNotNull(projection.capture(3)))) {} is CheckpointCommit.Committed)
    }

    /** Thirty chapters with a row in every table: the first read, the second downloaded and open at a checkpoint, the third queued. */
    private fun LocalLibrary.fill() {
        remember(key, novel, before(29))
        favorite(key, true)
        applyRefresh(key, novel, before(30), requireFavorite = true, now = 1L)
        setHistoryRecording(true)
        val urls = before(3).map { it.url }
        read(urls[0])
        download(urls[1])
        checkpoint(urls[1])
        scroll(urls[1], 0.5, 2)
        recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, urls[1]), "Shadow Slave", "Two"), at)
        enqueueDownloads(mapOf(key to listOf(urls[2])))
    }

    /** What is kept of reading each chapter, by its URL. Read at once: a long book is slow to ask chapter by chapter. */
    private fun LocalLibrary.readingStates(): Map<String, ReadingCompletionState> = extensionRead { db ->
        db.query("SELECT chapter_url, state FROM reading_states") { it.getString(1) to decodeReadingStateRecord(it.getString(2)).value }.toMap()
    }

    private val tables = listOf("contents", "reading_checkpoints", "reading_states", "reading_state_receipts", "chapter_progress",
        "opened_history", "library_updates", "download_queue")

    private fun LocalLibrary.rows(): Map<String, List<String>> = extensionRead { db ->
        (tables + "books").associateWith { table ->
            db.query("SELECT * FROM $table ORDER BY rowid") { row -> (1..row.metaData.columnCount).joinToString("|") { row.getString(it) ?: "null" } }
        }
    }

    /** Every row kept for a chapter is under a URL the source lists now, once, and points at what it belongs to. */
    private fun LocalLibrary.assertNothingLeftBehind(listed: List<Chapter>) = extensionRead { db ->
        val urls = listed.mapTo(HashSet()) { it.url }
        for (table in tables) {
            val kept = db.query("SELECT chapter_url FROM $table") { it.getString(1) }
            assertEquals(table, emptyList<String>(), kept.filter { it !in urls })
            if (table != "reading_state_receipts") assertEquals(table, kept.size, kept.toSet().size)
        }
        assertEquals(emptyList<String>(), db.query("PRAGMA foreign_key_check") { it.getString(1) })
    }
}

private const val PKG = "io.grimoire.extension.urlchangefixture"

/** Lists three known chapters under new URLs and a fourth, and serves a chapter by whatever URL it is asked for. */
private fun fixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "UrlChangeSource", """
    package $PKG;
    import java.util.*;
    import io.grimoire.api.model.lang.Language;
    import io.grimoire.api.model.novel.*;
    import io.grimoire.api.source.SourceInfo;
    import io.grimoire.api.source.feature.PopularSource;
    import io.grimoire.api.source.web.*;
    import kotlin.coroutines.Continuation;

    @SourceInfo(name = "Url Change Fixture", lang = Language.EN, baseUrl = "https://example.test")
    public final class UrlChangeSource implements PopularSource, PageListSource, ChapterListSource {
        public String getName() { return "Url Change Fixture"; }
        public Language getLang() { return Language.EN; }
        public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) {
            return page == 1 ? List.of(new Novel("/novel/shadow-slave", "Shadow Slave", Language.EN)) : List.of();
        }
        public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
        public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
            List<Chapter> chapters = new ArrayList<>();
            for (int n = 1; n <= 4; n++) {
                chapters.add(new Chapter("/title/77/c-" + n + "-" + n * 31, "Chapter " + n + ": Title " + n, 0L, (float) n));
            }
            return chapters;
        }
        public Object getPageList(Chapter chapter, Continuation<? super List<NovelPage>> completion) {
            List<NovelPage> pages = new ArrayList<>();
            for (int n = 0; n < 5; n++) pages.add(new NovelPage(n, new PageContent.Text("Paragraph " + n + " of " + chapter.getName())));
            return pages;
        }
    }
""".trimIndent())
