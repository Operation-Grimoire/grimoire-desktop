package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRecord
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

/** Read marks two computers made before either heard of the other's, and the place of a chapter open in the reader. */
class ReadMarksSyncTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    // One clock per exchange. Host scheduling between the fake reply and its receipt must
    // not skew the two peers' clocks past the few milliseconds separating manual commands.
    private var now = System.currentTimeMillis()
    private val clock = SyncClock.wallOnly { now }
    private val service = FakeSyncService { now }
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private inner class Computer(count: Int = 6) {
        private val dir = temp.newFolder().toPath()
        private val owner = "owner"
        var open: ChapterKey? = null
        lateinit var library: LocalLibrary
        private lateinit var database: DesktopSyncDatabase
        private lateinit var engine: SyncEngine

        init {
            start()
            LibraryRows(library).save(Book(1, chapters = (1..count).toList()))
            library.setHistoryRecording(true)
            sync()
            library.saved()
        }

        fun start() {
            library = LocalLibrary(dir).also { opened += it }
            database = DesktopSyncDatabase(library)
            val mirror = DesktopLibraryMirror(Random(++seed), clock = clock, open = { open })
            engine = SyncEngine(owner, syncDevice("1.0"), SqlSyncStore(database, mirror), service.remote, clock = clock, random = Random(++seed))
            runBlocking { database.transaction { mirror.install(it) } }
        }

        fun restart() {
            library.close()
            opened -= library
            start()
        }

        fun sync() = runBlocking {
            now = System.currentTimeMillis()
            assertEquals(0, engine.sync().rejected)
        }
        fun collect() = runBlocking { engine.hasPending() }

        fun key(c: Int) = ChapterKey(LibraryRows(library).key(1), "/c/$c")

        /** The command for [chapters], which changes only those of them that are not so yet, as the window does. */
        fun mark(chapters: IntRange, read: Boolean) {
            // Later than whatever came before it.
            Thread.sleep(5)
            val done = library.book(key(1).novel)!!.readChapters
            library.markChapters(chapters.map(::key).filter { (it.url in done) != read }, read, System.currentTimeMillis(), asked = chapters.map(::key))
        }

        fun read() = library.book(key(1).novel)!!.readChapters.map { it.removePrefix("/c/").toInt() }.sorted()
        fun place(c: Int): Double? = library.chapterProgress(key(c))
        fun read(c: Int, fraction: Double) {
            library.position(key(c), 0, 0, portable = PortableChapterProgress(fraction, 1, 0))
            library.flush()
        }

        fun leave() {
            val before = open
            open = null
            runBlocking {
                SqlSyncStore(database).seedInChunks { sql, sync, _ -> DesktopLibraryMirror.releaseHeldPlaces(sql, sync, null); false }
            }
            check(before != null)
        }
    }

    private fun settle(vararg computers: Computer) = repeat(2) { computers.forEach { it.sync() } }

    @Test fun laterReadWinsEvenWhenAnEarlierUnreadIsFollowedByAScroll() = opposingMarks(true)
    @Test fun laterUnreadWinsEvenWhenAnEarlierReadIsFollowedByAScroll() = opposingMarks(false)

    private fun opposingMarks(laterRead: Boolean) {
        val a = Computer(3)
        val b = Computer(3)
        a.mark(1..1, true); settle(a, b)
        if (!laterRead) { a.mark(1..1, false); settle(a, b) }
        a.mark(1..1, !laterRead)
        a.collect()
        b.mark(1..3, laterRead)
        b.sync()
        Thread.sleep(5)
        a.read(1, 0.8); a.restart()
        settle(a, b); settle(b, a)
        for (d in listOf(a, b)) {
            assertEquals(laterRead, 1 in d.read())
            assertEquals(0.8, d.place(1)!!, 1e-6)
        }
        service.pushed.clear(); settle(a, b)
        assertTrue(service.pushed.isEmpty())
    }

    @Test fun markingAllUnreadUndoesMarksAnotherComputerMadeEarlierAndSendsLater() {
        val a = Computer()
        val b = Computer()
        a.mark(1..4, read = true)
        // Nothing is read here as far as this computer knows. The user still said: all unread.
        b.mark(1..6, read = false)
        settle(a, b)
        assertEquals(emptyList<Int>(), b.read())
        assertEquals(emptyList<Int>(), a.read())
        // Settled for good: more rounds change nothing.
        settle(b, a)
        assertEquals(emptyList<Int>(), b.read() + a.read())
    }

    @Test fun markingReadUndoesAnEarlierUnreadMark() {
        val a = Computer()
        val b = Computer()
        a.mark(1..4, read = true)
        settle(a, b)
        assertEquals(listOf(1, 2, 3, 4), b.read())
        a.mark(1..4, read = false)
        b.mark(1..4, read = true)
        settle(a, b)
        assertEquals(listOf(1, 2, 3, 4), a.read())
        assertEquals(listOf(1, 2, 3, 4), b.read())
    }

    @Test fun aNewerMarkWinsOverTheCommand() {
        val a = Computer()
        val b = Computer()
        b.mark(1..6, read = false)
        a.mark(2..3, read = true)
        settle(b, a)
        settle(a, b)
        assertEquals(listOf(2, 3), a.read())
        assertEquals(listOf(2, 3), b.read())
    }

    @Test fun theLastOfTwoCommandsCounts() {
        val a = Computer()
        val b = Computer()
        a.mark(1..2, read = true)
        b.mark(1..6, read = false)
        b.mark(1..6, read = true)
        settle(a, b)
        assertEquals((1..6).toList(), a.read())
        assertEquals((1..6).toList(), b.read())
    }

    @Test fun theCommandOutlivesARestart() {
        val a = Computer()
        val b = Computer()
        a.mark(1..4, read = true)
        b.mark(1..6, read = false)
        b.sync()
        b.restart()
        settle(a, b)
        assertEquals(emptyList<Int>(), b.read() + a.read())
    }

    @Test fun theCommandFollowsAChapterTheSourceListsElsewhereNow() {
        val a = Computer()
        val b = Computer()
        val key = a.key(1).novel
        // The source changed the address of every chapter; one computer refreshes the novel before the other.
        fun Computer.refresh() = library.applyRefresh(key, library.book(key)!!.novel, (1..6).map {
            Chapter("/new/$it", "Chapter $it", 0L, it.toFloat())
        }, requireFavorite = true, System.currentTimeMillis())
        fun Computer.marked() = library.book(key)!!.readChapters
        a.refresh()
        val read = (1..2).map { ChapterKey(key, "/new/$it") }
        a.library.markChapters(read, true, System.currentTimeMillis())
        b.mark(1..6, read = false)
        b.refresh()
        assertEquals((1..6).map { "/new/$it" }, b.library.extensionRead { db ->
            db.query("SELECT chapter_url FROM sync_read_requests ORDER BY 1") { it.getString(1) }
        })
        settle(a, b)
        assertEquals(emptySet<String>(), a.marked() + b.marked())
    }

    @Test fun aCommandWithoutSyncLeavesNothingBehind() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val rows = LibraryRows(library)
            val key = rows.save(Book(1, chapters = listOf(1, 2)))
            library.markChapters(listOf(ChapterKey(key, "/c/1")), true, 5L)
            assertEquals(setOf("/c/1"), library.book(key)!!.readChapters)
            assertEquals(0L, rows.long("SELECT COUNT(*) FROM sync_read_requests"))
        }
    }

    // ---- The open chapter ----

    @Test fun theOpenChapterKeepsItsPlaceUntilItIsLeft() {
        val a = Computer()
        val b = Computer()
        b.read(1, 0.2)
        settle(b, a)
        b.open = b.key(1)
        a.read(1, 0.7)
        a.read(2, 0.4)
        settle(a, b)
        assertEquals(0.2, b.place(1)!!, 1e-6)
        // Any other chapter takes its place at once.
        assertEquals(0.4, b.place(2)!!, 1e-6)
        b.leave()
        assertEquals(0.7, b.place(1)!!, 1e-6)
        // That was the other computer's reading, and does not go back to it as this one's.
        assertNull(b.library.localChange())
        settle(b, a)
        assertEquals(0.7, a.place(1)!!, 1e-6)
    }

    @Test fun readingOnInTheOpenChapterIsNewerThanThePlaceThatCame() {
        val a = Computer()
        val b = Computer()
        b.open = b.key(1)
        a.read(1, 0.7)
        settle(a, b)
        assertNull(b.place(1))
        b.read(1, 0.3)
        b.leave()
        assertEquals(0.3, b.place(1)!!, 1e-6)
        settle(b, a)
        assertEquals(0.3, a.place(1)!!, 1e-6)
        assertEquals(0.3, b.place(1)!!, 1e-6)
    }

    @Test fun aPlaceHeldWhenTheAppStoppedIsWrittenAtTheNextSync() {
        val a = Computer()
        val b = Computer()
        b.open = b.key(1)
        a.read(1, 0.7)
        settle(a, b)
        b.open = null
        b.restart()
        assertNull(b.place(1))
        b.sync()
        assertEquals(0.7, b.place(1)!!, 1e-6)
        assertFalse(b.library.localChange() == LocalChange.EDIT)
        assertTrue(LibraryRows(b.library).long("SELECT COUNT(*) FROM sync_held_places") == 0L)
    }

    @Test fun directOpenAtChapter500IsNotAWholeBookRestartEvenWithZeroProgress() {
        val a = Computer(500)
        val b = Computer(500)
        val last = a.key(500)
        a.library.selectResumeChapter(last)
        a.library.recordOpenedChapter(DesktopOpenedChapter(last, "Story", "Five hundred"), System.currentTimeMillis())
        settle(a, b)
        val resume = service.live().values.filterIsInstance<SyncRecord.Resume>().single()
        fun checkContinue(device: Computer) {
            val book = device.library.book(last.novel)!!
            assertTrue(book.readChapters.isEmpty())
            assertTrue(book.portableProgress.values.all { it.fraction == 0.0 })
            assertEquals(last.url, book.continueChapter()!!.url)
            assertTrue(book.isStarted())
            assertNull(book.unreadResetAt)
        }
        checkContinue(a)
        checkContinue(b)
        // An older or simultaneous zero-place state arriving later is not a newer unread mark.
        for (stamp in listOf(resume.hlc.wallMillis - 1, resume.hlc.wallMillis)) {
            service.insert(SyncRecord.ChapterState(resume.chapterId, resume.novelId, last.url, false,
                progress = ChapterProgress(0.0), seq = 0L, hlc = Hlc(stamp, 1, "dev_phone")))
            b.sync()
            checkContinue(b)
        }
        a.restart()
        b.restart()
        settle(a, b)
        listOf(a, b, Computer(500)).forEach(::checkContinue)
    }

    @Test fun onlyAnUnreadCommandStrictlyAfterTheLastOpenCanResetAnUnscrolledBook() {
        val a = Computer()
        val b = Computer()
        val fourth = a.key(4)
        for (device in listOf(a, b)) {
            device.library.updateBookMetadata(fourth.novel) { book ->
                book.copy(chapters = book.chapters.mapIndexed { i, ch -> ch.copy(locked = i == 0) })
            }
        }
        val opened = a.library.selectResumeChapter(fourth).resumeOpenedAt!!
        // History can land later than the selected chapter timestamp.
        val history = opened + 3
        a.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), history)
        val all = (1..6).map(a::key)
        for (at in listOf(opened - 1, opened, history - 1, history)) {
            a.library.markChapters(emptyList(), false, at, asked = all)
            val book = a.library.book(fourth.novel)!!
            assertEquals(fourth.url, book.continueChapter()!!.url)
            assertNull(book.unreadResetAt)
        }
        settle(a, b)
        assertEquals(fourth.url, b.library.book(fourth.novel)!!.continueChapter()!!.url)
        // Already unread and unscrolled, so this explicit command changes no flags.
        service.pushed.clear()
        a.mark(1..6, false)
        settle(a, b)
        assertTrue(service.pushed.none { it is SyncEdit.PutResume })
        for (device in listOf(a, b)) {
            device.restart()
            device.sync()
            val book = device.library.book(fourth.novel)!!
            assertEquals("/c/2", book.continueChapter()!!.url)
            assertFalse(book.isStarted())
            assertEquals(fourth, device.library.openedHistory().single().chapter.key)
        }
    }

    // One test for each stamp: since reading-core 0.10.0 the same unread mark sent again keeps the time it was first
    // seen, so a stamp after an identical earlier one is no new mark.
    @Test fun laterHistoryProtectsAnOlderResumeAgainstAnArrivingUnreadMarkBefore() = unreadMarkArrives(-1L)
    @Test fun laterHistoryProtectsAnOlderResumeAgainstAnArrivingUnreadMarkAtTheSameTime() = unreadMarkArrives(0L)
    @Test fun anUnreadMarkAfterLaterHistoryRestartsTheBook() = unreadMarkArrives(1L)

    private fun unreadMarkArrives(offset: Long) {
        val a = Computer()
        val b = Computer()
        val fourth = a.key(4)
        a.library.selectResumeChapter(fourth)
        a.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), System.currentTimeMillis())
        settle(a, b)
        val resume = service.live().values.filterIsInstance<SyncRecord.Resume>().single()
        val later = resume.hlc.wallMillis + 100
        b.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), later)
        val at = later + offset
        service.insert(SyncRecord.ChapterState(resume.chapterId, resume.novelId, fourth.url, false,
            progress = null, seq = 0L, hlc = Hlc(at, 0, "dev_phone")))
        b.sync()
        assertEquals(if (at > later) "/c/1" else fourth.url, b.library.book(fourth.novel)!!.continueChapter()!!.url)
    }

    @Test fun wholeBookUnreadRetiresChapterFourOnBothDevicesWithoutInventingAHistoryEntry() {
        val a = Computer()
        val b = Computer()
        val fourth = a.key(4)
        a.library.selectResumeChapter(fourth)
        a.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), System.currentTimeMillis())
        a.mark(1..6, true)
        a.read(4, 1.0)
        settle(a, b)
        assertEquals(fourth.url, b.library.book(fourth.novel)!!.resumeChapterUrl)
        service.pushed.clear()
        b.mark(1..6, false)
        settle(b, a)
        assertTrue(service.pushed.none { it is SyncEdit.PutResume })
        a.restart()
        b.restart()
        settle(a, b)
        val fresh = Computer()
        for (device in listOf(a, b, fresh)) {
            val book = device.library.book(fourth.novel)!!
            assertEquals("/c/1", book.continueChapter()!!.url)
            assertFalse(book.isStarted())
            assertNull(book.position)
            assertEquals(0.0, device.place(4)!!, 0.0)
            assertEquals(fourth, device.library.openedHistory().single().chapter.key)
        }
        Thread.sleep(5)
        a.library.selectResumeChapter(fourth)
        a.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), System.currentTimeMillis())
        settle(a, b)
        assertEquals(fourth.url, b.library.book(fourth.novel)!!.continueChapter()!!.url)
    }

    @Test fun lastUnreadMarkResetsOnlyWhenThereIsNoOtherReading() {
        val a = Computer()
        val b = Computer()
        val fourth = a.key(4)
        a.library.selectResumeChapter(fourth)
        a.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), System.currentTimeMillis())
        a.mark(3..4, true)
        settle(a, b)
        a.mark(3..3, false)
        settle(a, b)
        assertEquals(fourth.url, b.library.book(fourth.novel)!!.resumeChapterUrl)
        a.mark(4..4, false)
        settle(a, b)
        assertFalse(a.library.book(fourth.novel)!!.isStarted())
        assertFalse(b.library.book(fourth.novel)!!.isStarted())
    }

    @Test fun wholeBookUnreadFromAnOlderClientCannotDiscardPartialProgress() {
        val a = Computer()
        val chapter = a.key(4)
        a.library.selectResumeChapter(chapter)
        a.library.recordOpenedChapter(DesktopOpenedChapter(chapter, "Story", "Four"), System.currentTimeMillis())
        a.read(4, 0.2)
        a.mark(1..6, true)
        a.sync()
        val stamp = Hlc(System.currentTimeMillis() + 100, 0, "dev_android")
        service.live().values.filterIsInstance<SyncRecord.ChapterState>().forEach {
            service.insert(it.copy(read = false, hlc = stamp))
        }
        service.pushed.clear()
        a.sync()
        a.restart()
        a.sync()
        val book = a.library.book(chapter.novel)!!
        assertEquals(chapter.url, book.continueChapter()!!.url)
        assertEquals(0.2, book.portableProgress.getValue(chapter.url).fraction, 1e-6)
        assertTrue(book.isStarted())
        assertEquals(chapter, a.library.openedHistory().single().chapter.key)
        assertTrue(service.pushed.isEmpty())
    }
}
