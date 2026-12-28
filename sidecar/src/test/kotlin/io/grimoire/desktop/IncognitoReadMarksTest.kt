package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadingCompletionInput
import io.grimoire.reading.state.ReadingStateFacade
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRecord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/** Seed the old representation directly. New reader actions never create this data. */
internal suspend fun LocalLibrary.seedLegacyPrivateRead(chapter: ChapterKey) {
    val facade = ReadingStateFacade(DesktopReadingStateDao(this, incognito = true), backfill = null)
    facade.submit(checkNotNull(facade.prepareExplicit(ReadingCompletionInput.MarkRead(chapter, System.currentTimeMillis()))))
}

internal fun LocalLibrary.seedLegacyPrivatePlace(chapter: ChapterKey, progress: PortableChapterProgress) {
    updateBookMetadata(chapter.novel) { book ->
        book.copy(portableProgress = book.portableProgress + (chapter.url to progress.copy(privatePlace = true)))
    }
}

/** Private reading is ephemeral. Legacy private marks remain isolated from sync. */
class IncognitoReadMarksTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private val service = FakeSyncService()
    private var seed = 0L
    private val key = NovelKey(LibraryRows.SOURCE, "/n/1")

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    /** A computer that syncs, with a novel of four downloaded chapters. */
    private inner class Computer(favorite: Boolean = true, private val sync: Boolean = true) {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        private val database = DesktopSyncDatabase(library)
        private val mirror = DesktopLibraryMirror(Random(++seed))
        private val engine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(database, mirror), service.remote, random = Random(++seed))
        val model by lazy { desktopReaderModel(library, "1.6.0", AtomicBoolean(false)).also { opened += AutoCloseable { runBlocking { it.close() } } } }

        init {
            val chapters = (1..4).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            library.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
            for (chapter in chapters) {
                val at = ChapterKey(key, chapter.url)
                val payload = encodeChapterContent((0..2).map { NovelPage(it, PageContent.Text("Paragraph $it of ${chapter.name}")) })
                library.commit(checkNotNull(library.claim(at) {}), PreparedDownload(payload, downloadDigest(payload), 15)) {}
            }
            if (favorite) library.favorite(key, true)
            library.setHistoryRecording(true)
            if (sync) install()
        }

        fun install() {
            runBlocking { database.transaction { mirror.install(it) } }
            sync()
            service.pushed.clear()
        }

        fun sync() = runBlocking { assertEquals(0, engine.sync().rejected) }
        fun notes(): List<String> = library.extensionRead { db ->
            db.query("SELECT kind || ' ' || field || ' ' || COALESCE(chapter_url, '') FROM sync_changes ORDER BY id") { it.getString(1) }
        }
        fun marks(): Set<String> = library.extensionRead { it.incognitoReadMarks(key).keys }
        fun read() = library.book(key)!!.readChapters
        fun firstRead(c: Int) = library.book(key)!!.firstReadAt["/c/$c"]
        fun mark(c: Int, read: Boolean, at: Long = 50L) = library.markChapters(listOf(ChapterKey(key, "/c/$c")), read, at)

        suspend fun await(condition: (ReaderState) -> Boolean) = withTimeout(10_000) { model.state.first(condition) }

        suspend fun open(c: Int) {
            model.openSaved(checkNotNull(library.book(key)))
            await { it.view == View.BOOK && !it.busy }
            model.read(checkNotNull(library.book(key)).chapters[c - 1])
            await { it.view == View.READER && !it.busy && it.chapter?.url == "/c/$c" }
        }

        /** As the settings switch does. The model saves it in the background, which a test cannot rely on. */
        suspend fun incognito(on: Boolean) {
            model.setHistoryRecording(!on)
            withTimeout(10_000) { while (library.historyRecording() == on) kotlinx.coroutines.delay(5) }
        }

        suspend fun next(c: Int) {
            model.readNext()
            await { it.view == View.READER && !it.busy && it.chapter?.url == "/c/$c" }
        }

        suspend fun legacyRead(c: Int) = library.seedLegacyPrivateRead(ChapterKey(key, "/c/$c"))

        fun snapshot() = library.extensionRead { db ->
            listOf("books", "contents", "reading_states", "reading_state_receipts", "reading_checkpoints",
                "incognito_read_marks", "chapter_progress", "kept_places", "opened_history", "sync_changes",
                "sync_outbox", "sync_history").associateWith { table ->
                db.query("SELECT * FROM $table") { row ->
                    (1..row.metaData.columnCount).map { row.getString(it) }
                }
            }
        }
    }

    /** The read marks and first reads sent since the last look. */
    private fun sent(): List<String> = service.pushed.filterIsInstance<SyncEdit.PutChapterState>()
        .filter { it.read != null || it.firstReadAt != null }.map { "${it.chapterUrl} ${it.read?.read}" }.also { service.pushed.clear() }

    private fun Computer.assertNothingToSay() {
        assertEquals(emptyList<String>(), notes())
        assertNull(library.localChange())
        sync()
        assertEquals(emptyList<Any>(), service.pushed.toList())
    }

    @Test fun privateReadingIncludingSpeechAndNextLeavesNoDurableTrace() = runBlocking {
        val a = Computer()
        a.incognito(true)
        val before = a.snapshot()
        a.open(1)
        val projection = a.model.state.value.projection!!
        val first = ChapterKey(key, "/c/1")
        a.model.userPosition(projection)
        a.model.position(first, 1, 0, projection, progress = 0.5)
        // Read aloud sends an utterance position, completion and a final end-of-chapter position.
        a.model.position(first, 2, 0, projection, top = TopOfPage.Text(2, 0), final = true)
        a.model.markCurrentChapterRead()
        a.model.position(first, 2, 0, projection, top = TopOfPage.End, final = true)
        a.next(2)
        a.incognito(false)
        a.model.flushPosition()
        assertEquals(before, a.snapshot())
        assertEquals("/c/1", a.library.book(key)!!.continueChapter()!!.url)
        assertEquals(0L, a.library.book(key)!!.lastReadAt)
        assertTrue(a.library.openedHistory().isEmpty())
        a.assertNothingToSay()
    }

    @Test fun togglingMidChapterFlushesOnlyThePublicScrollAndResumesOnFreshInput() = runBlocking {
        val a = Computer()
        a.open(2)
        val chapter = ChapterKey(key, "/c/2")
        val projection = a.model.state.value.projection!!
        a.model.position(chapter, 1, 0, projection, progress = 0.32)
        a.incognito(true)
        assertEquals(0.32, a.library.chapterProgress(chapter)!!, 1e-6)
        val before = a.snapshot()
        a.model.position(chapter, 2, 0, projection, progress = 0.93, final = true)
        a.model.markCurrentChapterRead()
        a.incognito(false)
        a.model.position(chapter, 2, 0, projection, progress = 0.93, recording = false)
        a.model.flushPosition()
        assertEquals(before, a.snapshot())
        assertNull(a.model.state.value.seenAt)
        a.model.position(chapter, 1, 1, projection, progress = 0.45, final = true)
        a.model.flushPosition()
        assertEquals(0.45, a.library.chapterProgress(chapter)!!, 1e-6)
        assertTrue(a.read().isEmpty())
    }

    @Test fun pageLostInIncognitoRestoresThePrivateViewportWithoutWritingAnything() = runBlocking {
        val a = Computer()
        a.open(1)
        val chapter = ChapterKey(key, "/c/1")
        val projection = a.model.state.value.projection!!
        a.incognito(true)
        val before = a.snapshot()
        a.model.position(chapter, 1, 7, projection, progress = 0.42)
        a.model.pageLost()
        val viewport = a.model.state.value.toJson { false }.getJSONObject("restoreViewport")
        assertEquals(1, viewport.getInt("index"))
        assertEquals(7, viewport.getInt("offset"))
        a.model.flushPosition()
        assertEquals(before, a.snapshot())
    }

    @Test fun replacedChapterCannotBePublishedByAnOldPrivatePage() = runBlocking {
        val a = Computer()
        a.incognito(true)
        a.open(1)
        val chapter = ChapterKey(key, "/c/1")
        val projection = a.model.state.value.projection!!
        val payload = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("A replacement chapter"))))
        a.library.commit(checkNotNull(a.library.claim(chapter) {}), PreparedDownload(payload, downloadDigest(payload), 3)) {}
        a.incognito(false)
        a.model.markCurrentChapterRead(afterScroll = true)
        a.model.position(chapter, 1, 0, projection, progress = 0.82, final = true)
        a.model.flushPosition()
        assertTrue(a.model.state.value.positionNotice != null)
        assertTrue(a.read().isEmpty())
        assertNull(a.library.chapterProgress(chapter))
        assertEquals(payload, a.library.readSavedContent(chapter))
        a.assertNothingToSay()
    }

    @Test fun firstPublicScrollCanFinishAfterAPrivateOpenBeforeItsDebouncedPosition() = runBlocking {
        val a = Computer()
        a.incognito(true)
        a.open(1)
        a.model.markCurrentChapterRead(afterScroll = true)
        a.incognito(false)
        a.model.markCurrentChapterRead()
        a.model.drainSettings()
        assertTrue(a.read().isEmpty())
        a.model.markCurrentChapterRead(afterScroll = true)
        a.await { "/c/1" in it.book!!.readChapters }
        a.sync()
        assertEquals(listOf("/c/1 true"), sent())
    }

    @Test fun navigationRequestedInPrivateCannotLeakAfterTheSwitch() = runBlocking {
        val a = Computer()
        a.incognito(true)
        a.open(1)
        a.model.readNext()
        a.model.setHistoryRecording(true)
        a.await { it.view == View.READER && !it.busy && it.chapter?.url == "/c/2" }
        assertTrue(a.read().isEmpty())
        assertTrue(a.marks().isEmpty())
        assertTrue(a.library.openedHistory().isEmpty())
        a.assertNothingToSay()
    }

    @Test fun finishingItAgainOutsideIncognitoSendsIt() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        val inIncognito = a.firstRead(1)!!
        Thread.sleep(5)
        a.open(1)
        a.model.markCurrentChapterRead()
        a.await { it.book!!.incognitoRead.isEmpty() }
        assertEquals(setOf("/c/1"), a.read())
        assertTrue("the first read is not the one in incognito", a.firstRead(1)!! > inIncognito)
        a.sync()
        assertEquals(listOf("/c/1 true"), sent())
        // And with Next, which does nothing to a chapter that is read as any other.
        a.legacyRead(2)
        a.open(2)
        a.next(3)
        a.sync()
        assertEquals(listOf("/c/2 true"), sent())
        assertEquals(emptySet<String>(), a.marks())
    }

    @Test fun aChapterOpenedAgainInIncognitoStaysUnknown() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.incognito(true)
        a.open(1)
        a.model.markCurrentChapterRead()
        a.incognito(false)
        // The page reports the end again after incognito is off, and the reader goes on.
        a.model.markCurrentChapterRead()
        a.next(2)
        a.sync()
        assertEquals(emptyList<String>(), sent())
        assertEquals(setOf("/c/1"), a.marks())
    }

    @Test fun aMarkByHandIsSentInIncognitoToo() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.incognito(true)
        a.open(2)
        a.model.markChaptersRead(listOf("/c/2"), true)
        a.await { !it.busy && "/c/2" in it.book!!.readChapters }
        // The window sends the ones that change, and all it was asked about.
        a.model.markChaptersRead(listOf("/c/3"), true, asked = listOf("/c/1", "/c/3"))
        a.await { !it.busy && "/c/3" in it.book!!.readChapters }
        a.sync()
        assertEquals(setOf("/c/1 true", "/c/2 true", "/c/3 true"), sent().toSet())
        assertEquals(emptySet<String>(), a.marks())
    }

    @Test fun markingItUnreadByHandSaysNothingOfTheReadBefore() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.mark(1, read = false)
        assertEquals(emptySet<String>(), a.read() + a.marks())
        assertNull(a.firstRead(1))
        a.sync()
        assertEquals(emptyList<String>(), sent())
        a.mark(1, read = true)
        a.sync()
        assertEquals(listOf("/c/1 true"), sent())
    }

    @Test fun aChapterReadBeforeKeepsWhatSyncKnowsOfIt() = runBlocking {
        val a = Computer()
        val first = System.currentTimeMillis() - 3_600_000
        a.mark(1, read = true, at = first)
        a.sync()
        a.mark(1, read = false, at = first + 1)
        a.legacyRead(1)
        // The mark by hand made before incognito still goes, and nothing of what came after it.
        a.sync()
        assertEquals(listOf("/c/1 true", "/c/1 false"), sent())
        assertEquals(setOf("/c/1"), a.read())
        a.assertNothingToSay()
        a.mark(1, read = false)
        assertEquals(first, a.firstRead(1))
        a.assertNothingToSay()
    }

    @Test fun aNovelThatEntersTheLibraryDoesNotSendIt() = runBlocking {
        val a = Computer(favorite = false)
        a.legacyRead(1)
        a.mark(2, read = true)
        a.library.favorite(key, true)
        a.sync()
        a.sync()
        assertEquals(listOf("/c/2 true"), sent())
        assertEquals(setOf("/c/1", "/c/2"), a.read())
    }

    @Test fun theBackfillsDoNotSendIt() = runBlocking {
        // Read before this computer first synced.
        val a = Computer(sync = false)
        a.legacyRead(1)
        a.mark(2, read = true)
        a.install()
        a.sync()
        assertEquals(setOf("/c/2"), service.live().values.filterIsInstance<SyncRecord.ChapterState>().filter { it.read }.map { it.chapterUrl }.toSet())
        // An update of the triggers looks at everything read once more.
        a.legacyRead(3)
        a.library.extensionWrite { it.execute("DROP TRIGGER ${DesktopLibraryMirror.PREFIX}chapter_opened") }
        a.install()
        assertEquals(emptyList<String>(), a.notes().filter { it.startsWith("chapter") && !it.endsWith("/c/2") })
        assertEquals(setOf("/c/2"), service.live().values.filterIsInstance<SyncRecord.ChapterState>().filter { it.read }.map { it.chapterUrl }.toSet())
        assertEquals(setOf("/c/1", "/c/3"), a.marks())
    }

    @Test fun itStaysReadHereWhenSyncSaysItIsNot() = runBlocking {
        val a = Computer()
        val b = Computer()
        a.legacyRead(1)
        // The other computer reads a little of it, so what sync has of the chapter is unread.
        b.library.position(ChapterKey(key, "/c/1"), 0, 0, portable = PortableChapterProgress(0.4, 1, 0))
        b.library.flush()
        b.sync()
        a.sync()
        assertEquals(setOf("/c/1"), a.read())
        assertEquals(0.4, a.library.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
        assertEquals(setOf("/c/1"), a.marks())
        a.assertUntold(b)
    }

    private fun Computer.assertUntold(other: Computer) {
        service.pushed.clear()
        repeat(2) { sync(); other.sync() }
        assertEquals(emptyList<String>(), sent())
        assertEquals(emptySet<String>(), other.read())
    }

    @Test fun oneThatAnotherDeviceReadsIsReadAsAnyOther() = runBlocking {
        val a = Computer()
        val b = Computer()
        a.legacyRead(1)
        val at = System.currentTimeMillis() - 3_600_000
        b.mark(1, read = true, at = at)
        b.sync()
        a.sync()
        assertEquals(setOf("/c/1"), a.read())
        assertEquals(emptySet<String>(), a.marks())
        assertEquals(at, a.firstRead(1))
        service.pushed.clear()
        a.assertNothingToSay()
        // So a mark that is taken back there is taken back here.
        b.mark(1, read = false, at = System.currentTimeMillis())
        b.sync()
        a.sync()
        assertEquals(emptySet<String>(), a.read())
    }

    @Test fun itFollowsTheChapterToAnotherUrl() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.legacyRead(3)
        a.mark(2, read = true)
        a.sync()
        assertEquals(listOf("/c/2 true"), sent())
        val moved = (1..4).map { Chapter("/new/$it", "Chapter $it", 0L, it.toFloat()) }
        a.library.applyRefresh(key, a.library.book(key)!!.novel, moved, requireFavorite = true, now = 9L)
        assertEquals(setOf("/new/1", "/new/2", "/new/3"), a.read())
        assertEquals(setOf("/new/1", "/new/3"), a.marks())
        assertEquals(emptyList<String>(), a.notes().filter { it.startsWith("chapter") && !it.endsWith("/new/2") })
        a.sync()
        assertEquals(listOf("/new/2 true"), sent())
        a.assertNothingToSay()
    }

    @Test fun aChapterTakesTheUrlAnotherLeavesWithItsOwnMark() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.mark(2, read = true)
        a.sync()
        service.pushed.clear()
        a.library.extensionWrite { db -> db.rekeyBook(key, key) { mapOf("/c/1" to "/c/2", "/c/2" to "/c/1")[it] ?: it } }
        assertEquals(setOf("/c/1", "/c/2"), a.read())
        assertEquals(setOf("/c/2"), a.marks())
        // A chapter that goes takes its mark with it.
        a.library.extensionWrite { db -> db.rekeyBook(key, key) { url -> url.takeIf { it != "/c/2" } } }
        assertEquals(setOf("/c/1"), a.read())
        assertEquals(emptySet<String>(), a.marks())
    }

    @Test fun aChapterKeepsItsMarkAtTheUrlOfOneThatGoes() = runBlocking {
        val a = Computer()
        a.mark(1, read = true)
        a.legacyRead(2)
        a.sync()
        service.pushed.clear()
        // As when a book comes again without its first chapter, and the others move up a number.
        a.library.extensionWrite { db -> db.rekeyBook(key, key) { mapOf("/c/2" to "/c/1", "/c/3" to "/c/2", "/c/4" to "/c/3")[it] } }
        assertEquals(setOf("/c/1"), a.read())
        assertEquals(setOf("/c/1"), a.marks())
        assertEquals(emptyList<String>(), a.notes().filter { it.startsWith("chapter") })
        a.sync()
        assertEquals(emptyList<String>(), sent())
    }

    @Test fun itGoesToANewCopyOfTheNovelAsItIs() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.legacyRead(3)
        a.mark(2, read = true)
        a.sync()
        service.pushed.clear()
        val copy = NovelKey(LibraryRows.SOURCE + 1, "/copy")
        val chapters = (1..4).map { Chapter("/d/$it", "Chapter $it", 0L, it.toFloat()) }
        a.library.migrateBook(BookMigration(key, copy, Novel(copy.url, "Story", Language.EN, initialized = true), chapters,
            (1..4).associate { "/c/$it" to "/d/$it" }, null, carryProgress = true, carryShelf = true, carryDetails = true, removeOriginal = true), 9L)
        assertEquals(setOf("/d/1", "/d/2", "/d/3"), a.library.book(copy)!!.readChapters)
        assertEquals(setOf("/d/1", "/d/3"), a.library.book(copy)!!.incognitoRead)
        a.sync()
        a.sync()
        assertEquals(listOf("/d/2 true"), sent())
    }

    @Test fun twoSpellingsOfANovelBecomeOneWithoutTellingOfIt() = runBlocking {
        val a = Computer()
        val other = NovelKey(key.sourceId, "/spelled")
        a.legacyRead(1)
        a.legacyRead(2)
        a.mark(4, read = true)
        a.sync()
        service.pushed.clear()
        val chapters = (1..4).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        a.library.remember(other, Novel(other.url, "Story", Language.EN, initialized = true), chapters)
        a.library.markChapters(listOf(ChapterKey(other, "/c/2")), true, 60L)
        a.library.extensionWrite { db ->
            db.execute("INSERT INTO incognito_read_marks VALUES(?,?,?,NULL)", other.sourceId, other.url, "/c/3")
            db.execute("INSERT INTO reading_states SELECT source_id, novel_url, '/c/3', replace(state, '/c/2', '/c/3') FROM reading_states WHERE novel_url='/spelled'")
        }
        a.library.foldBooks(mapOf(other to key))
        assertEquals(setOf("/c/1", "/c/2", "/c/3", "/c/4"), a.read())
        // Chapter 2 was read openly in the other one.
        assertEquals(setOf("/c/1", "/c/3"), a.marks())
        a.sync()
        assertEquals(listOf("/c/2 true"), sent())
    }

    @Test fun aLibraryFromBeforeTheMarksTakesThem() {
        val dir = temp.newFolder().toPath()
        val chapter = ChapterKey(key, "/c/1")
        LocalLibrary(dir).use { library ->
            library.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), listOf(Chapter("/c/1", "Chapter 1", 0L, 1f)))
            library.markChapters(listOf(chapter), true, 50L)
            library.extensionWrite { it.execute("DROP TABLE incognito_read_marks"); it.execute("PRAGMA user_version=19") }
        }
        LocalLibrary(dir).use { library ->
            // What was read before stays as it was: sync has it already.
            assertEquals(setOf("/c/1"), library.book(key)!!.readChapters)
            assertEquals(emptySet<String>(), library.book(key)!!.incognitoRead)
            library.markChapters(listOf(chapter), false, 60L)
        }
    }

    @Test fun aBackupKeepsItApart() = runBlocking {
        val a = Computer()
        a.legacyRead(1)
        a.mark(2, read = true)
        val file = temp.newFolder().toPath().resolve("backup.grimoire")
        writeBackup(file, a.library.saved(), emptyList(), emptyList(), "1", 60L)
        val backup = readBackup(file).novels.single()
        // What Android reads: it would send the mark of a chapter that is read.
        assertEquals(setOf("/c/2"), backup.readChapters)
        assertEquals(setOf("/c/1"), backup.incognitoRead)

        service.pushed.clear()
        val b = Computer()
        b.library.restoreBackup(readBackup(file), 70L)
        assertEquals(setOf("/c/1", "/c/2"), b.read())
        assertEquals(setOf("/c/1"), b.marks())
        b.sync()
        assertEquals(listOf("/c/2 true"), sent())
    }

    /** The place is saved later than the reader scrolled there, and incognito may have been turned on or off since. */
    @Test fun aPlaceCountsAsItWasWhenTheReaderScrolledThere() = runBlocking {
        val a = Computer()
        val chapter = ChapterKey(key, "/c/1")
        fun scroll(fraction: Double, recording: Boolean) =
            a.library.position(chapter, 0, 0, portable = PortableChapterProgress(fraction, 1, 0), recording = recording)

        scroll(0.7, recording = false)
        a.library.setHistoryRecording(true)
        a.library.flush()
        assertNull(a.library.chapterProgress(chapter))
        assertNull(a.library.book(key)!!.portableProgress["/c/1"])
        a.assertNothingToSay()

        // Read openly first, then on in incognito: the first part goes.
        scroll(0.3, recording = true)
        scroll(0.9, recording = false)
        a.library.setHistoryRecording(false)
        a.library.flush()
        assertEquals(0.3, a.library.chapterProgress(chapter)!!, 1e-6)
        assertEquals(0.3, a.library.book(key)!!.portableProgress.getValue("/c/1").fraction, 1e-6)

        // The same through the reader, whose switch is saved in the background.
        a.incognito(true)
        a.open(2)
        val open = a.model.state.value
        a.model.position(ChapterKey(key, "/c/2"), 1, 0, open.projection!!, progress = 0.5)
        a.model.setHistoryRecording(true)
        a.model.flushPosition()
        assertNull(a.library.chapterProgress(ChapterKey(key, "/c/2")))
        a.model.position(ChapterKey(key, "/c/2"), 2, 0, open.projection!!, progress = 0.64, final = true)
        a.model.flushPosition()
        assertEquals(0.64, a.library.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)
        assertEquals("/c/2", a.library.book(key)!!.continueChapter()!!.url)
    }

    @Test fun explicitUnreadAndReadInPrivateStillSync() = runBlocking {
        val a = Computer()
        a.incognito(true)
        a.open(1)
        a.model.bulkMarkBooksRead(listOf(key), true)
        a.await { !it.busy && it.book?.readChapters?.size == 4 }
        a.sync()
        assertEquals(4, sent().size)
        a.model.markChaptersRead(listOf("/c/1"), false)
        a.await { !it.busy && it.book?.readChapters?.size == 3 }
        a.sync()
        assertEquals(listOf("/c/1 false"), sent())
        assertTrue(a.marks().isEmpty())
    }
}
