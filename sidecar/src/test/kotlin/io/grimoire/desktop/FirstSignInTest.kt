package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/** What a sign-in says and shows beside what `continue-sync-vectors-first.json` has: other accounts, times, a book added later. */
class FirstSignInTest {
    @get:Rule val temp = memoryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private val now = AtomicLong(BASE)
    private val key = NovelKey(LibraryRows.SOURCE, "/n/first")
    private val novelId = checkNotNull(DesktopLibraryMirror.syncNovelId(key))
    private var seed = 1L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private fun service() = FakeSyncService { now.get() }
    private fun at(second: Int) = now.set(BASE + second * 1000L)

    private fun FakeSyncService.chapter(n: Int) = record(RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "/c/$n"))) as? SyncRecord.ChapterState
    private fun FakeSyncService.resume() = record(RecordRef(RecordKind.RESUME, novelId)) as? SyncRecord.Resume
    private fun second(record: SyncRecord?) = checkNotNull(record).hlc.wallMillis.minus(BASE) / 1000.0

    private inner class Computer(inLibrary: Boolean = true) {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        private val clock = SyncClock.wallOnly { now.get() }
        private val database = DesktopSyncDatabase(library)
        private val mirror = DesktopLibraryMirror(Random(++seed), clock = clock)
        private val store = SqlSyncStore(database, mirror)
        private var engine: SyncEngine? = null

        init {
            library.setHistoryRecording(true)
            library.remember(key, Novel(key.url, "First", Language.EN, initialized = true), (1..6).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) })
            if (inLibrary) library.favorite(key, true)
        }

        fun signIn(service: FakeSyncService, account: String = "one", pulls: Boolean = true) {
            runBlocking {
                database.transaction {
                    LibraryAccount(it, clock).claim(account)
                    mirror.install(it)
                }
            }
            engine = SyncEngine(account, syncDevice("1.0"), store, service.remote, clock = clock, random = Random(++seed))
            if (pulls) sync()
        }

        fun sync() = runBlocking {
            // The triggers date notes by the real clock.
            exec("UPDATE sync_changes SET at = ${now.get()}")
            assertEquals(0, engine!!.sync().rejected)
        }

        fun signOut() = runBlocking { database.transaction { LibraryAccount(it, clock).leave() } }

        fun open(n: Int) {
            library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, "/c/$n"), "First", "Chapter $n", knownRead = "/c/$n" in book().readChapters), now.get())
            library.selectResumeChapter(ChapterKey(key, "/c/$n"))
            library.updateBookMetadata(key) { it.copy(lastReadAt = now.get(), resumeOpenedAt = now.get()) }
        }

        fun mark(n: Int, read: Boolean) = library.markChapters(listOf(ChapterKey(key, "/c/$n")), read, now.get())

        fun scroll(n: Int, fraction: Double) {
            library.position(ChapterKey(key, "/c/$n"), 0, 0, portable = PortableChapterProgress(fraction, 1, 0), recording = true, forceSync = true)
            library.flush()
        }

        fun book() = library.book(key)!!
        fun category(name: String) = library.categories().single { it.name == name }.id
        fun categories() = library.categories().map { it.name }.sorted()
        fun exec(sql: String) = library.extensionWrite { it.execute(sql) }
    }

    @Test fun anotherAccountIsToldAsAtAFirstSignIn() {
        val computer = Computer()
        computer.signIn(service())
        at(10); computer.open(3)
        at(20); computer.mark(3, true); computer.mark(2, true)
        at(21); computer.sync()
        at(30); computer.signOut()
        at(40); computer.mark(2, false)
        val other = service()
        at(50); computer.signIn(other, "two")
        assertEquals(10.0, second(other.resume()), 0.0)
        assertTrue(other.chapter(3)!!.read)
        assertEquals("finished when it was, not when it signed in", 20.0, second(other.chapter(3)), 0.0)
        assertFalse("nobody knows here when it became unread, but it was", other.chapter(2)!!.read)
        assertTrue("no unread is said", other.pushed.none { it is SyncEdit.PutChapterState && it.chapterUrl == "/c/2" && it.read != null })
        assertTrue(computer.library.extensionWrite { c -> c.query("SELECT name FROM settings WHERE name LIKE 'account_known%'") { it.getString(1) } }.isEmpty())
    }

    /** An unread without a date, seen under an old number of an EPUB, keeps its time when a place comes after it. */
    @Test fun anUnreadWithoutADateOutlastsAPlace() {
        fun record(read: Boolean, second: Int, place: Double?) = SyncRecord.ChapterState(
            chapterId = SyncIds.chapterId(novelId, "/n/first/2"), novelId = novelId, chapterUrl = "/n/first/2", read = read, firstReadAt = null,
            progress = place?.let(::ChapterProgress), seq = second.toLong(), hlc = Hlc(BASE + second * 1000L, 0, "dev_other"), chapterTitle = "Chapter 3",
        )
        val finish = record(true, 5, null)
        val unread = record(false, 10, null)
        val place = record(false, 15, 0.5)
        Computer().library.extensionWrite { connection ->
            val sql = JdbcSyncSql(connection)
            SourceChapters.noteChange(sql, finish, unread)
            SourceChapters.noteChange(sql, unread, place)
            assertEquals(unread.hlc, SourceChapters.markedAt(sql, place))
            SourceChapters.noteChange(sql, place, record(false, 16, 0.6))
            assertEquals("a second place", unread.hlc, SourceChapters.markedAt(sql, record(false, 16, 0.6)))
            SourceChapters.noteChange(sql, place, record(true, 20, 0.6))
            assertNull("finished again", SourceChapters.markedAt(sql, record(false, 21, 0.6)))
            SourceChapters.noteChange(sql, unread, place)
            assertEquals("the finish was never seen here", unread.hlc, SourceChapters.markedAt(sql, place))
        }
    }

    /** The two ways a book can be when another account comes: put back, and still out of the library. */
    @Test fun anotherAccountHearsNothingOfARemoval() {
        for (back in listOf(true, false)) {
            val computer = Computer()
            at(1); computer.signIn(service())
            at(10); computer.open(3); computer.scroll(3, 0.5)
            at(11); computer.sync()
            at(12); computer.library.favorite(key, false)
            at(30); computer.open(3)
            if (back) computer.library.favorite(key, true)
            val other = service()
            val peer = Computer()
            at(20); peer.open(3); peer.scroll(3, 0.75); peer.signIn(other, "two")
            at(40); computer.signIn(other, "two")
            if (!back) {
                at(41); computer.library.favorite(key, true); computer.sync()
            }
            assertEquals("its place has the time of the opening, put back $back", 30.0, second(other.chapter(3)), 0.0)
            assertEquals(0.5, other.chapter(3)!!.progress!!.fraction, 1e-6)
            assertEquals("Continue, put back $back", 30.0, second(other.resume()), 0.0)
        }
    }

    @Test fun theSameAccountIsToldWhatChangedAlsoAfterASecondSignOut() {
        val service = service()
        val computer = Computer()
        computer.signIn(service)
        at(10); computer.mark(2, true); computer.mark(3, true)
        at(11); computer.sync()
        at(30); computer.signOut()
        at(40); computer.mark(2, false)
        // Leaving sync that was left already forgets nothing.
        at(45); computer.signOut()
        at(50); service.pushed.clear(); computer.signIn(service)
        assertFalse(service.chapter(2)!!.read)
        assertEquals("not before the sign-out", 30.0, second(service.chapter(2)), 1.0)
        assertTrue(service.chapter(3)!!.read)
        assertTrue("what did not change is not said", service.pushed.none { it is SyncEdit.PutChapterState && it.chapterUrl == "/c/3" })
    }

    @Test fun aSignInThatNeverFinishedForgetsNothing() {
        val service = service()
        val computer = Computer()
        computer.signIn(service)
        at(10); computer.mark(2, true); computer.open(1)
        at(11); computer.sync()
        at(30); computer.signOut()
        at(40); computer.mark(2, false); computer.open(5)
        // The pull never comes through, and the computer signs out again.
        at(50); computer.signIn(service, pulls = false)
        at(60); computer.signOut()
        at(70); computer.signIn(service)
        assertFalse(service.chapter(2)!!.read)
        assertEquals(30.0, second(service.chapter(2)), 1.0)
        assertFalse("/c/2" in computer.book().readChapters)
        assertEquals(40.0, second(service.resume()), 0.0)
    }

    @Test fun aMarkThatNeverWentAndWasTakenBackWhileSignedOutIsSaid() {
        val service = service()
        val (computer, other) = List(2) { Computer() }
        computer.signIn(service); other.signIn(service)
        at(5); computer.mark(2, true); computer.mark(4, true); computer.sync(); other.sync()
        // Neither goes to the account before the sign-out. The other device does the same a little later.
        at(10); computer.mark(3, true); computer.mark(2, false)
        computer.exec("UPDATE sync_changes SET at = ${now.get()}")
        at(20); other.mark(3, true); other.mark(2, false); other.sync()
        at(30); computer.signOut()
        at(40); computer.mark(3, false); computer.mark(2, true)
        at(50); computer.signIn(service); other.sync()
        assertFalse(service.chapter(3)!!.read)
        assertEquals("not before the sign-out", 30.0, second(service.chapter(3)), 1.0)
        assertTrue(service.chapter(2)!!.read)
        for (device in listOf(computer, other)) assertEquals(setOf("/c/2", "/c/4"), device.book().readChapters.toSet())
    }

    @Test fun anOpeningWithoutATimeIsFollowedButIsNoLineOfHistory() {
        val service = service()
        val first = Computer()
        at(500); first.open(4); at(0)
        // More than two minutes ahead of the clock: nobody knows when that was.
        first.signIn(service)
        assertEquals(DesktopLibraryMirror.UNKNOWN_TIME, service.resume()!!.hlc.wallMillis)
        val second = Computer()
        val lastRead = second.book().lastReadAt
        at(10); second.signIn(service)
        assertEquals("/c/4", second.book().continueChapter()!!.url)
        assertTrue(second.library.openedHistory().isEmpty())
        assertEquals(lastRead, second.book().lastReadAt)
    }

    @Test fun openingTheAccountsChapterLaterBeatsAThirdDeviceInBetween() {
        val service = service()
        val (a, b, c) = List(3) { Computer() }
        at(5); a.open(3)
        at(10); c.open(2)
        at(20); b.open(3)
        at(30); a.signIn(service)
        at(31); b.signIn(service)
        assertEquals(20.0, second(service.resume()), 0.0)
        at(32); c.signIn(service)
        at(33); for (device in listOf(a, b, c)) {
            device.sync()
            assertEquals("/c/3", device.book().continueChapter()!!.url)
        }
    }

    @Test fun aBookThatComesInLaterSaysWhenItWasRead() {
        val service = service()
        val computer = Computer(inLibrary = false)
        computer.signIn(service)
        at(10); computer.open(1); computer.mark(1, true)
        at(20); computer.open(2); computer.scroll(2, 0.5)
        at(25); computer.sync()
        assertNull(service.chapter(1))
        at(1000); computer.library.favorite(key, true)
        computer.sync()
        assertTrue(service.chapter(1)!!.read)
        assertEquals(10.0, second(service.chapter(1)), 0.0)
        assertEquals(0.5, service.chapter(2)!!.progress!!.fraction, 1e-6)
        assertEquals(20.0, second(service.chapter(2)), 0.0)
        assertEquals(20.0, second(service.resume()), 0.0)
    }

    private fun FakeSyncService.categories() = live().values.filterIsInstance<SyncRecord.Category>()

    @Test fun aCategoryStaysOneThroughSignOutsOfTheSameAccount() {
        val service = service()
        val computer = Computer()
        computer.signIn(service)
        at(10); computer.library.createCategory("Fiction"); computer.sync()
        val id = service.categories().single().categoryId
        val other = Computer()
        other.signIn(service)
        for (round in 1..2) {
            at(20 * round); computer.signOut()
            // Leaving twice, and a sign-in that never finishes, change nothing either.
            computer.signOut()
            at(20 * round + 5); computer.signIn(service, pulls = false); computer.signOut()
            service.pushed.clear()
            at(20 * round + 10); computer.signIn(service); computer.sync()
            assertEquals(listOf(id), service.categories().map { it.categoryId })
            assertTrue("nothing changed in it", service.pushed.none { it is SyncEdit.PutCategory })
            other.sync()
            for (device in listOf(computer, other)) assertEquals(listOf("Fiction"), device.categories())
        }
    }

    @Test fun anotherAccountGetsTheCategoryUnderAnIdOfItsOwn() {
        val service = service()
        val computer = Computer()
        computer.signIn(service)
        at(10); computer.library.createCategory("Fiction"); computer.sync()
        val id = service.categories().single().categoryId
        at(20); computer.signOut()
        val second = service()
        at(30); computer.signIn(second, "two")
        assertEquals(listOf("Fiction"), second.categories().map { it.name })
        assertTrue(second.categories().single().categoryId != id)
        assertEquals(listOf("Fiction"), computer.categories())
    }

    @Test fun whatChangedInCategoriesWhileSignedOutIsSaidOnce() {
        val service = service()
        val computer = Computer()
        computer.signIn(service)
        val names = listOf("Hidden", "Kept", "Renamed", "Renamed there", "Deleted", "Deleted there")
        at(10); names.forEach { computer.library.createCategory(it) }
        computer.library.updateBooksCategory(listOf(key), computer.category("Deleted there"))
        computer.sync()
        val ids = service.categories().associate { it.name to it.categoryId }
        val other = Computer()
        other.signIn(service); other.sync()
        // Made while signed in, and not sent before the sign-out.
        at(15); computer.library.createCategory("Waiting")
        at(20); computer.signOut()
        at(30)
        with(computer.library) {
            setCategoryHidden(computer.category("Hidden"), true)
            renameCategory(computer.category("Renamed"), "Renamed here")
            deleteCategory(computer.category("Deleted"))
            createCategory("New")
            val order = categories().map { it.id }
            reorderCategories(order.reversed())
        }
        other.library.renameCategory(other.category("Renamed there"), "Other name")
        other.library.deleteCategory(other.category("Deleted there"))
        other.sync()
        at(40); computer.signIn(service); computer.sync(); other.sync(); computer.sync()
        val expected = listOf("Deleted", "Hidden", "Kept", "New", "Other name", "Renamed here", "Waiting")
        for (device in listOf(computer, other)) assertEquals(expected, device.categories())
        val now = service.categories().associateBy { it.categoryId }
        assertEquals(expected, now.values.map { it.name }.sorted())
        assertEquals("Renamed here", now.getValue(ids.getValue("Renamed")).name)
        assertEquals("Other name", now.getValue(ids.getValue("Renamed there")).name)
        assertTrue(now.getValue(ids.getValue("Hidden")).hidden)
        // As on Android: nobody told the account of a category deleted while signed out.
        assertTrue(ids.getValue("Deleted") in now)
        assertNull(computer.book().categoryId)
        fun order(device: Computer) = device.library.categories().filter { it.name != "Deleted" }.map { it.name }
        assertEquals(listOf("New", "Waiting", "Other name", "Renamed here", "Kept", "Hidden"), order(computer))
        assertEquals(order(computer), order(other))
    }

    private companion object {
        const val BASE = 1_780_000_000_000L
    }
}
