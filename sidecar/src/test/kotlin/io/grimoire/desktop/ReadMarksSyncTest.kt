package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEngine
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
    private val service = FakeSyncService()
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private inner class Computer {
        private val dir = temp.newFolder().toPath()
        private val owner = "owner"
        var open: ChapterKey? = null
        lateinit var library: LocalLibrary
        private lateinit var database: DesktopSyncDatabase
        private lateinit var engine: SyncEngine

        init {
            start()
            LibraryRows(library).save(Book(1, chapters = (1..6).toList()))
            library.setHistoryRecording(true)
            sync()
            library.saved()
        }

        fun start() {
            library = LocalLibrary(dir).also { opened += it }
            database = DesktopSyncDatabase(library)
            val mirror = DesktopLibraryMirror(Random(++seed), open = { open })
            engine = SyncEngine(owner, syncDevice("1.0"), SqlSyncStore(database, mirror), service.remote, random = Random(++seed))
            runBlocking { database.transaction { mirror.install(it) } }
        }

        fun restart() {
            library.close()
            opened -= library
            start()
        }

        fun sync() = runBlocking { assertEquals(0, engine.sync().rejected) }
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

    @Test fun wholeBookUnreadRetiresChapterFourOnBothDevicesWithoutInventingAHistoryEntry() {
        val a = Computer()
        val b = Computer()
        val fourth = a.key(4)
        a.library.selectResumeChapter(fourth)
        a.library.recordOpenedChapter(DesktopOpenedChapter(fourth, "Story", "Four"), System.currentTimeMillis())
        a.read(4, 0.2)
        a.mark(1..6, true)
        settle(a, b)
        assertEquals(fourth.url, b.library.book(fourth.novel)!!.resumeChapterUrl)
        service.pushed.clear()
        b.mark(1..6, false)
        settle(b, a)
        assertTrue(service.pushed.none { it is io.grimoire.reading.sync.SyncEdit.PutResume })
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

    @Test fun wholeBookUnreadFromAnOlderClientCanCarryTheOldChapterFourFraction() {
        val a = Computer()
        val chapter = a.key(4)
        a.library.selectResumeChapter(chapter)
        a.library.recordOpenedChapter(DesktopOpenedChapter(chapter, "Story", "Four"), System.currentTimeMillis())
        a.read(4, 0.2)
        a.mark(1..6, true)
        a.sync()
        val stamp = io.grimoire.reading.sync.Hlc(System.currentTimeMillis() + 100, 0, "dev_android")
        service.live().values.filterIsInstance<io.grimoire.reading.sync.SyncRecord.ChapterState>().forEach {
            service.insert(it.copy(read = false, hlc = stamp))
        }
        service.pushed.clear()
        a.sync()
        a.restart()
        a.sync()
        val book = a.library.book(chapter.novel)!!
        assertEquals("/c/1", book.continueChapter()!!.url)
        assertFalse(book.isStarted())
        assertEquals(chapter, a.library.openedHistory().single().chapter.key)
        assertTrue(service.pushed.isEmpty())
    }
}
