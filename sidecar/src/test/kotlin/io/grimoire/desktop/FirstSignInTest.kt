package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.Fact
import io.grimoire.reading.Ledger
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

    @Test fun oldBackupOnlySharesTheOpeningAndYieldsToAccountProgress() {
        for (signedIn in listOf(false, true)) for (remote in listOf(false, true)) {
            at(1)
            val service = service()
            if (remote) {
                val phone = Computer()
                phone.signIn(service)
                at(2)
                phone.open(1)
                phone.scroll(1, 0.61)
                phone.sync()
            }
            val desktop = Computer()
            if (signedIn) desktop.signIn(service)
            service.pushed.clear()
            at(3)
            val atRestore = now.get()
            desktop.library.restoreBackup(temp.newFile().androidPlaces(key, time = atRestore), atRestore)
            val chapter = ChapterKey(key, "/c/1")
            if (signedIn && remote) {
                assertEquals(0.61, desktop.library.chapterProgress(chapter)!!, 1e-6)
                assertNull(desktop.book().portableProgress.getValue(chapter.url).index)
            } else assertNull(desktop.library.chapterProgress(chapter))
            at(4)
            if (!signedIn) desktop.signIn(service)
            desktop.sync()
            assertTrue(service.pushed.filterIsInstance<SyncEdit.PutChapterState>().none { it.progress != null })
            if (remote) {
                assertEquals(0.61, service.chapter(1)!!.progress!!.fraction, 1e-6)
                assertEquals(0.61, desktop.library.chapterProgress(chapter)!!, 1e-6)
                assertEquals(0.61, desktop.book().portableProgress.getValue(chapter.url).fraction, 1e-6)
            } else {
                assertNull(service.chapter(1))
                assertNull(desktop.library.chapterProgress(chapter))
                assertEquals(SyncIds.chapterId(novelId, chapter.url), service.resume()?.chapterId)
                assertEquals(atRestore, service.resume()?.hlc?.wallMillis)
            }
        }
    }

    @Test fun restoredRereadSendsOnlyTheMarkAndPrivatePlaceStaysPrivate() {
        val service = service()
        val desktop = Computer()
        desktop.signIn(service)
        at(2)
        desktop.library.restoreBackup(temp.newFile().androidPlaces(key, time = now.get(), chapters = """
            {"url":"/c/1","name":"Chapter 1","privatePlace":true,"readProgress":0.45,"readAnchorItemIndex":4},
            {"url":"/c/2","name":"Chapter 2","read":true,"readProgress":0.45,"readAnchorItemIndex":2}
        """), now.get())
        desktop.sync()
        assertNull(service.resume())
        assertNull(service.chapter(1))
        assertTrue(service.chapter(2)!!.read)
        assertNull(service.chapter(2)!!.progress)
        assertTrue(service.pushed.filterIsInstance<SyncEdit.PutChapterState>().none { it.progress != null })
    }

    @Test fun oldBackupDefersToAStoredSyncRecordEvenWithoutLocalProgress() {
        val service = service()
        val phone = Computer()
        phone.signIn(service)
        at(1)
        phone.scroll(1, 0.32)
        phone.sync()
        val desktop = Computer()
        desktop.signIn(service)
        assertEquals(0.32, desktop.library.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
        desktop.exec("DELETE FROM chapter_progress")
        desktop.library.updateBookMetadata(key) { it.copy(portableProgress = emptyMap(), position = null) }
        assertTrue(desktop.library.openedHistory().isEmpty())
        at(2)
        desktop.library.restoreBackup(temp.newFile().androidPlaces(key, time = now.get()), now.get())
        assertNull(desktop.book().portableProgress["/c/1"])
        assertNull(desktop.book().position)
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

    private fun FakeSyncService.novel() = record(RecordRef(RecordKind.NOVEL, novelId)) as SyncRecord.Novel
    private fun Computer.move(name: String?) = library.updateBooksCategory(listOf(key), name?.let(::category))
    private fun Computer.shelf() = library.categories().singleOrNull { it.id == book().categoryId }?.name
    private fun Computer.rate(rating: Int?) = exec("UPDATE books SET user_rating = ${rating ?: "NULL"}")
    private fun Computer.call(title: String?, author: String?) =
        exec("UPDATE books SET override_title = ${title?.let { "'$it'" } ?: "NULL"}, override_author = ${author?.let { "'$it'" } ?: "NULL"}")
    private fun Computer.says() = listOf(shelf(), book().userRating, book().overrides.title, book().overrides.author)

    /** Two computers of one account with the book in "One", rated 4, under a title and an author of its own. "Hidden" is hidden. */
    private fun twoComputers(service: FakeSyncService): Pair<Computer, Computer> {
        at(0)
        val computer = Computer()
        computer.signIn(service)
        at(10); listOf("One", "Two", "Three", "Hidden").forEach { computer.library.createCategory(it) }
        computer.library.setCategoryHidden(computer.category("Hidden"), true)
        computer.move("One"); computer.rate(4); computer.call("Own title", "Own author")
        computer.sync()
        val other = Computer()
        other.signIn(service); other.sync()
        assertEquals(listOf("One", 4, "Own title", "Own author"), other.says())
        return computer to other
    }

    private fun settle(service: FakeSyncService, vararg computers: Computer): List<Any?> {
        repeat(2) { computers.forEach { it.sync() } }
        val said = computers.map { it.says() }.distinct().single()
        val record = service.novel()
        val name = (service.record(RecordRef(RecordKind.CATEGORY, record.categoryId ?: "")) as? SyncRecord.Category)?.name
        assertEquals(said, listOf(name, record.rating, record.overrides?.title, record.overrides?.author))
        return said
    }

    @Test fun whatStayedInABookWhileSignedOutIsNotSaidAgain() {
        for ((shelf, rating, title, author) in listOf(listOf("Two", 9, "Theirs", null), listOf("Hidden", 1, null, "Theirs"), listOf(null, null, null, null))) {
            val service = service()
            val (computer, other) = twoComputers(service)
            at(20); computer.signOut()
            at(30); other.move(shelf as String?); other.rate(rating as Int?); other.call(title as String?, author as String?); other.sync()
            // A sign-in that never finishes forgets nothing.
            at(35); computer.signIn(service, pulls = false); computer.signOut()
            service.pushed.clear()
            at(40); computer.signIn(service)
            assertTrue(service.pushed.filterIsInstance<SyncEdit.PutNovel>().none { it.category != null || it.rating != null || it.overrides != null })
            assertEquals(listOf(shelf, rating, title, author), settle(service, computer, other))
        }
    }

    @Test fun whatNobodyChangedInABookStaysThroughASignOut() {
        val service = service()
        val (computer, other) = twoComputers(service)
        at(20); computer.signOut()
        at(40); computer.signIn(service)
        assertEquals(listOf("One", 4, "Own title", "Own author"), settle(service, computer, other))
    }

    @Test fun whatChangedInABookWhileSignedOutIsSaid() {
        for ((shelf, rating, title, author) in listOf(listOf("Two", 9, "Mine", null), listOf("Hidden", 1, null, "Mine"), listOf(null, null, null, null))) {
            val service = service()
            val (computer, other) = twoComputers(service)
            at(20); computer.signOut()
            at(30); computer.move(shelf as String?); computer.rate(rating as Int?); computer.call(title as String?, author as String?)
            at(40); computer.signIn(service)
            assertEquals(listOf(shelf, rating, title, author), settle(service, computer, other))
        }
    }

    @Test fun eachFieldOfABookHasItsOwnSay() {
        val service = service()
        val (computer, other) = twoComputers(service)
        at(20); computer.signOut()
        at(25); computer.rate(8)
        at(30); other.move("Two"); other.call("Theirs", "Theirs"); other.sync()
        at(40); computer.signIn(service)
        assertEquals(listOf("Two", 8, "Theirs", "Theirs"), settle(service, computer, other))
    }

    /** What changed and did not go before the sign-out differs from what the account has, and is said. */
    @Test fun aChangeInABookThatWasNotSentBeforeTheSignOutIsSaid() {
        val service = service()
        val (computer, other) = twoComputers(service)
        at(15); computer.move("Two"); computer.rate(7); computer.call("Late", null)
        at(20); computer.signOut()
        at(40); computer.signIn(service)
        assertEquals(listOf("Two", 7, "Late", null), settle(service, computer, other))
    }

    @Test fun ofTwoMovesApartTheOneWithATimeStands() {
        // There, and here; the last one is what both end with.
        for ((there, here, stands) in listOf(
            Triple("Two", "Three", "Two"), Triple("Hidden", "Three", "Hidden"), Triple(null, "Three", null), Triple("Two", null, "Two"),
            // Into hiding it goes with the time of the sign-in: the book does not stay in the open.
            Triple("Two", "Hidden", "Hidden"),
        )) {
            val service = service()
            val (computer, other) = twoComputers(service)
            at(20); computer.signOut()
            at(25); computer.move(here)
            at(30); other.move(there); other.sync()
            at(40); computer.signIn(service)
            assertEquals("$there there, $here here", stands, settle(service, computer, other).first())
        }
    }

    @Test fun aMoveWhileSignedOutDoesNotTakeABookOutOfAHiddenCategoryUnknowingly() {
        val service = service()
        val (computer, other) = twoComputers(service)
        at(20); computer.signOut()
        at(25); computer.move("Two")
        at(30); other.library.setCategoryHidden(other.category("One"), true); other.sync()
        at(40); computer.signIn(service)
        assertEquals("One", settle(service, computer, other).first())
        // It knows now that it is hidden.
        at(50); computer.signOut()
        at(55); computer.move("Two")
        at(60); computer.signIn(service)
        assertEquals("Two", settle(service, computer, other).first())
    }

    /** Each put the book out of sight, in a category the other one shows. */
    @Test fun aBookHiddenOnBothSidesDoesNotComeIntoTheOpen() {
        for (removed in listOf(false, true)) {
            val service = service()
            val (computer, other) = twoComputers(service)
            if (removed) { at(15); computer.library.favorite(key, false); computer.sync(); other.sync() }
            at(20); computer.signOut()
            at(25); if (removed) computer.library.favorite(key, true)
            computer.move("Hidden"); computer.rate(9); computer.call("Mine", null)
            at(30); other.library.setCategoryHidden(other.category("One"), true)
            other.library.setCategoryHidden(other.category("Hidden"), false); other.sync()
            at(40); computer.signIn(service)
            assertEquals("the rest is said", listOf("One", 9, "Mine", null), settle(service, computer, other))
            assertTrue(service.novel().inLibrary)
            for (device in listOf(computer, other)) {
                assertTrue(device.library.categories().single { it.id == device.book().categoryId }.isHidden)
                assertFalse(device.library.categories().single { it.name == "Hidden" }.isHidden)
            }
        }
    }

    @Test fun aMoveIntoACategoryShownMeanwhileStandsWhenTheAccountHidesNothing() {
        val service = service()
        val (computer, other) = twoComputers(service)
        at(20); computer.signOut()
        at(25); computer.move("Hidden")
        at(30); other.library.setCategoryHidden(other.category("Hidden"), false); other.sync()
        at(40); computer.signIn(service)
        assertEquals("Hidden", settle(service, computer, other).first())
    }

    @Test fun aBookPutBackWhileSignedOutStays() {
        for (shelf in listOf("Hidden", "Two", "One", null)) for (sent in listOf(true, false)) {
            val service = service()
            val (computer, other) = twoComputers(service)
            at(12); computer.open(3); computer.sync(); other.sync()
            at(15); computer.library.favorite(key, false)
            if (sent) { computer.sync(); other.sync(); assertFalse(service.novel().inLibrary) }
            at(20); computer.signOut()
            at(25); computer.library.favorite(key, true); computer.move(shelf)
            at(30); computer.signIn(service, pulls = false); computer.signOut()
            at(40); computer.signIn(service)
            assertEquals("the removal was sent: $sent", shelf, settle(service, computer, other).first())
            assertTrue("$shelf, the removal was sent: $sent", service.novel().inLibrary)
            for (device in listOf(computer, other)) assertTrue(device.book().favorite)
        }
    }

    /** What another device removed after the sign-out stays removed, also when the book was put back here before. */
    @Test fun aLaterRemovalOnAnotherDeviceStands() {
        for (putBack in listOf(true, false)) {
            val service = service()
            val (computer, other) = twoComputers(service)
            if (putBack) { at(15); computer.library.favorite(key, false); computer.sync(); other.sync() }
            at(20); computer.signOut()
            if (putBack) {
                at(22); computer.library.favorite(key, true)
                at(25); other.library.favorite(key, true); other.sync()
            }
            at(30); other.library.favorite(key, false); other.sync()
            at(40); computer.signIn(service); other.sync(); computer.sync()
            assertFalse("put back $putBack", service.novel().inLibrary)
            for (device in listOf(computer, other)) assertFalse(device.book().favorite)
        }
    }

    /** A mark and a place held until their chapter is certain are as old as they are, also after a sign-out. */
    @Test fun whatWasHeldAtTheSignOutKeepsItsTime() {
        // The chapters are certain again before the sign-in, or only after its first complete pull.
        for (whole in listOf(true, false)) for (late in listOf(false, true)) {
            val service = service()
            at(0)
            val computer = Computer()
            computer.signIn(service)
            val other = Computer()
            other.signIn(service)
            fun certain(yes: Boolean) = computer.library.extensionWrite { db ->
                JdbcSyncSql(db).saveLedger(key, Ledger(listOf(2, 3, 4).associate { "/c/$it" to Fact(doubted = !yes, verifying = !yes) }, protectedBook = true))
            }
            at(10); computer.open(3); computer.scroll(3, 0.5)
            if (whole) computer.library.markChapters(listOf(2, 4).map { ChapterKey(key, "/c/$it") }, true, now.get()) else computer.mark(2, true)
            certain(false)
            computer.sync()
            assertNull("held", service.chapter(2))
            assertNull("held", service.chapter(3))
            at(14); other.mark(2, true); other.sync()
            at(15); other.mark(2, false); other.open(3); other.scroll(3, 0.75); other.sync()
            at(16); computer.sync()
            at(20); computer.signOut()
            if (!late) certain(true)
            // The same again after a second sign-out.
            at(30); computer.signIn(service)
            if (late) { at(32); computer.signOut(); at(35); computer.signIn(service); computer.sync() }
            if (late && whole) assertNull("still held", service.chapter(4))
            at(40); certain(true)
            computer.library.remember(key, computer.book().novel, computer.book().chapters)
            computer.sync(); other.sync(); computer.sync()
            assertFalse("the later unread stands", service.chapter(2)!!.read)
            assertEquals("the later place stands", 0.75, service.chapter(3)!!.progress!!.fraction, 1e-6)
            assertFalse("/c/2" in other.book().readChapters)
            if (!late) assertFalse("/c/2" in computer.book().readChapters)
            if (whole) assertEquals("what nobody else marked is said, as old as it is", 10.0, second(service.chapter(4)), 0.0)
        }
    }

    @Test fun anotherAccountIsToldAllOfABook() {
        val (computer, _) = twoComputers(service())
        at(20); computer.signOut()
        val second = service()
        at(40); computer.signIn(second, "two")
        assertEquals(listOf("One", 4, "Own title", "Own author"), settle(second, computer))
        assertTrue(computer.library.extensionWrite { c -> c.query("SELECT name FROM settings WHERE name LIKE 'account_book%'") { it.getString(1) } }.isEmpty())
    }

    private companion object {
        const val BASE = 1_780_000_000_000L
    }
}
