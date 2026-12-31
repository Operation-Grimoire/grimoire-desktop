package io.grimoire.desktop

import io.grimoire.desktop.NumberedBook.Companion.PERSUASION
import io.grimoire.desktop.NumberedBook.Companion.storeNumbered
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.sqlite.ProgressHandler
import java.util.Random

/**
 * Source EPUBs that earlier versions of the two apps numbered differently, on devices of one account that move to the
 * lasting addresses at different times, or never. As Android's `NumberedBooksTest`.
 */
class NumberedBooksTest {
    @get:Rule val temp = memoryFolder()

    private val counted = listOf(BookPage("Cover"), BookPage("Volume 1", text = false)) + (1..3).map { BookPage("Chapter $it") } +
        BookPage("Volume 2", text = false) + (1..3).map { BookPage("Chapter $it") }
    /** The way of Northanger Abbey: every page is called like the book. */
    private val alike = listOf(BookPage("Northanger Abbey"), BookPage("Northanger Abbey", text = false)) + List(5) { BookPage("Northanger Abbey") }

    private var service = FakeSyncService()
    /** The answer to the next push is lost. */
    private var loses = false
    private val remote = object : SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) = service.remote.register(deviceId, device)
        override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = service.remote.pull(deviceId, cursor, limit)
        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = push(deviceId, clientToken, edits, null)
        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?): PushResponse {
            val answer = service.remote.push(deviceId, clientToken, edits, hiddenLock)
            if (loses) { loses = false; throw SyncRemoteException(RemoteFailure.UNAVAILABLE) }
            return answer
        }
    }
    private val open = ArrayList<LocalLibrary>()
    @After fun close() = open.forEach { it.close() }
    private var bookReads = 0
    private var seed = 5L
    /** The times of two things that are done one after the other differ. */
    private fun advance(): Long { Thread.sleep(3); return System.currentTimeMillis() }
    private fun restart() { service = FakeSyncService() }
    private val files = HashMap<List<BookPage>, NumberedBook>()

    private inner class Device(pages: List<BookPage>, val computer: Boolean, has: Boolean = true) :
        LibraryRows(LocalLibrary(temp.newFolder().toPath()).also { open += it }) {
        var book = bookOf(pages)
            private set
        private fun bookOf(pages: List<BookPage>) = files.getOrPut(pages) { NumberedBook(pages, temp.newFile().toPath()) }
        private val app = if (computer) NumberingApp.COMPUTER else NumberingApp.PHONE
        private val own = book.listOf(app)
        val key = key(1)
        private val database = DesktopSyncDatabase(library)
        /** Counts how often what is known of all chapters of a book, or the whole record of the book, is read. */
        private val counting = object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = database.transaction { real ->
                block(object : SyncSql by real {
                    override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> {
                        if ("titles, others" in sql && "chapter_url =" !in sql || "SELECT metadata FROM books" in sql || "portableProgress" in sql) bookReads++
                        return real.query(sql, args, read)
                    }
                })
            }
        }
        private val mirror = DesktopLibraryMirror(Random(++seed))
        private var engine = engine()
        private fun engine() = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(counting, mirror), remote, random = Random(++seed))

        init {
            library.setHistoryRecording(true)
            runBlocking { database.transaction { mirror.install(it) } }
            if (has) library.storeNumbered(key, book, app)
            else library.rememberSourceBook(key, book.now.novel.copy(url = key.url)).also { library.favorite(key, true) }
        }

        fun <T> sql(read: (JdbcSyncSql) -> T): T = library.extensionRead { read(JdbcSyncSql(it)) }
        val moved get() = library.hasLastingChapters(key)
        fun move() {
            val now = advance()
            if (computer && library.sourceOriginal(key) != null) assertTrue(library.moveSourceBook(key))
            else library.storeSourceEpub(key, book.now.novel, book.now.chapters, now, book.path, book.hash, null, if (computer) book.now.addresses else book.ofPhone)
            assertTrue(moved)
        }
        /** Stores the file of an edition as a download does, also when it is the one that is here. Pages are counted by it from then on. */
        fun load(pages: List<BookPage>) {
            book = bookOf(pages)
            assertTrue(library.keepSourceEpub(key, book.path, "Book", advance()) != null)
        }
        /** Pulls, and sends nothing. */
        fun fetch() { advance(); runBlocking { checkNotNull(engine.fetch()) } }
        fun sync() { advance(); assertEquals(0, runBlocking { engine.sync() }.rejected) }
        fun signOut() = runBlocking { database.transaction { LibraryAccount(it).leave() } }
        fun signIn() {
            runBlocking { database.transaction { mirror.install(it) } }
            engine = engine()
            sync()
        }
        fun knows(vararg others: Device) = library.extensionWrite { db ->
            NumberWriters.remember(JdbcSyncSql(db), others.associate { other ->
                other.text("SELECT deviceId FROM sync_state")!! to
                    if (other.computer == computer) SyncDevice.Platform.DESKTOP_LINUX else SyncDevice.Platform.ANDROID
            })
        }

        /** After a sync, as `DesktopSync`: asks the account which app a device has, where that is in doubt. */
        fun asks(vararg others: Device) {
            if (sql(NumberWriters::asked).isEmpty()) return
            knows(*others)
            library.extensionWrite { DesktopLibraryMirror.numbersToRead(JdbcSyncSql(it), key) }
        }

        fun has(page: Int) = moved || page in own
        fun url(page: Int) = if (moved) book.addresses[page] else "${key.url}/${own.indexOf(page).also { check(it >= 0) }}"
        fun pageOf(url: String): Int? = if (isAbsentChapter(url)) null else sourceChapterPlace(key.url, url)?.let(own::get) ?: book.addresses.indexOf(url)
        private fun chapter(page: Int) = ChapterKey(key, url(page))
        fun mark(page: Int, read: Boolean = true) = library.markChapters(listOf(chapter(page)), read, advance())
        fun markAll(pages: List<Int>, read: Boolean) = chapters(pages).let { library.markChapters(it, read, advance()) }
        fun chapters(pages: List<Int>) = (if (moved) book.addresses else null).let { all -> pages.map { ChapterKey(key, all?.get(it) ?: url(it)) } }
        fun place(page: Int, at: Double) {
            advance()
            library.position(chapter(page), 0, 0, portable = PortableChapterProgress(at, 1, 0))
            library.flush()
        }
        /** Opens the page as the reader does: Continue is there from then on. */
        fun begin(page: Int) { advance(); library.selectResumeChapter(chapter(page)); open(page) }
        /** Marks the whole book unread, as its page does. */
        fun startAgain() = library.markChapters(library.book(key)!!.chapters.map { ChapterKey(key, it.url) }, false, advance())
        fun placeOf(page: Int) = library.chapterProgress(chapter(page)) ?: 0.0
        fun open(page: Int) = library.recordOpenedChapter(DesktopOpenedChapter(chapter(page), "Book", book.pages[page].title, url(page) in library.book(key)!!.readChapters), advance())

        private fun marked(mark: String) = sql { numberedMarks(it, key) }.filterValues { it == mark }.keys
            .filterTo(HashSet()) { mark != PASSED || it in library.book(key)!!.incognitoMarks }
        /** The pages that are read, without those the reader was only past. A page that has no chapter any more is -1. */
        fun read(): Set<Int> = library.book(key)!!.let { it.readChapters - marked(PASSED) }.map { pageOf(it) ?: -1 }.toSortedSet()
        fun passed(): Set<Int> = marked(PASSED).map { pageOf(it)!! }.toSortedSet()
        fun doubted(): Set<Int> = marked(DOUBTED).map { pageOf(it) ?: -1 }.toSortedSet()
        fun unread(): Int = library.book(key)!!.run { chapters.count { it.url !in readChapters } }

        /** The page the account resumes at, as this device reads it. */
        fun resume(): Int? = sql { sql ->
            val novelId = SyncIds.novelId(key.sourceId, key.url)
            val record = SyncRecords(sql).resume(novelId)?.let { SourceChapters(sql).here(key, it) } ?: return@sql null
            library.book(key)!!.chapters.firstOrNull { SyncIds.chapterId(novelId, it.url) == record.chapterId }?.let { pageOf(it.url) }
        }
        /** The page that the Continue button opens. */
        fun continues(): Int? = library.book(key)!!.continueChapter()?.let { pageOf(it.url) }
        /** The page that Continue opens here. */
        fun goesOn(): Int? = library.book(key)!!.resumeChapterUrl?.let(::pageOf)
    }

    private fun settle(vararg devices: Device) {
        repeat(4) { devices.forEach { it.sync() } }
        val before = service.pushed.size
        devices.forEach { it.sync(); assertEquals(emptyList<String>(), it.notes()) }
        assertEquals("Sent again with no reader action", emptyList<SyncEdit>(), service.pushed.drop(before))
    }
    private fun records() = service.live().values.filterIsInstance<SyncRecord.ChapterState>()

    @Test fun theTwoAppsNumberedTheseBooksDifferently() {
        for (pages in listOf(PERSUASION, counted, alike)) {
            val device = Device(pages, computer = true)
            assertEquals(pages.indices.toList(), device.book.listOf(NumberingApp.PHONE))
            assertEquals(pages.indices.filter { pages[it].text }, device.book.listOf(NumberingApp.COMPUTER))
            assertEquals(pages.map { it.title }, device.book.now.chapters.map { it.title })
        }
    }

    @Test fun everythingOfABookMovesWithItsTimes() {
        val computer = Device(PERSUASION, computer = true)
        computer.mark(2); computer.place(3, .4); computer.open(3); computer.mark(4); computer.mark(4, read = false)
        settle(computer)
        val then = records().associate { it.chapterTitle to it.hlc.wallMillis }
        computer.mark(6) // Waits through the move.
        computer.move()
        // Page 5 is a heading before a chapter that was read.
        assertEquals(setOf(2, 6), computer.read())
        assertEquals(.4, computer.placeOf(3), 1e-6)
        assertEquals(3, computer.goesOn())
        assertEquals(3, computer.resume())
        assertEquals(emptySet<Int>(), computer.doubted())
        settle(computer)
        val now = records().filter { it.chapterUrl.startsWith("epub:") }
        assertEquals(setOf("Kellynch", "Uppercross", "Lyme", "Bath"), now.map { it.chapterTitle }.toSet())
        for (record in now) if (record.chapterTitle != "Bath") assertEquals(record.chapterTitle, then[record.chapterTitle], record.hlc.wallMillis)
        computer.library.keepSourceEpub(computer.key, computer.book.path, "Book", advance())
        settle(computer)
        assertEquals(setOf(2, 6), computer.read())
    }

    @Test fun bothMoveInEitherOrder() {
        for (pages in listOf(PERSUASION, counted)) for (phoneFirst in listOf(true, false)) {
            restart()
            val what = "${pages.first().title}, phone first: $phoneFirst"
            val phone = Device(pages, computer = false)
            val computer = Device(pages, computer = true)
            phone.mark(7); phone.place(3, .4); computer.mark(8)
            settle(phone, computer)
            computer.mark(2)
            val (a, b) = if (phoneFirst) phone to computer else computer to phone
            a.move(); settle(a, b); b.move(); settle(b, a)
            assertEquals(what, setOf(2, 7, 8), phone.read())
            assertEquals(what, setOf(2, 7, 8), computer.read())
            for (device in listOf(phone, computer)) assertEquals(what, .4, device.placeOf(3), 1e-6)
        }
    }

    @Test fun anOldDeviceIsUnderstoodAndShowsNothingWrong() {
        for (phoneMoves in listOf(true, false)) {
            restart()
            val what = "phone moves: $phoneMoves"
            val moves = Device(PERSUASION, computer = !phoneMoves)
            val old = Device(PERSUASION, computer = phoneMoves)
            moves.mark(7); settle(moves, old); moves.move(); settle(moves, old)
            old.mark(4); old.place(6, .5); settle(old, moves)
            assertEquals(what, setOf(4, 7), moves.read())
            assertEquals(what, .5, moves.placeOf(6), 1e-6)
            val before = old.read()
            moves.mark(3); settle(moves, old)
            assertEquals(what, before, old.read())
            old.mark(4, read = false); settle(old, moves)
            assertEquals("$what: a later unread there", setOf(3, 7), moves.read())
            moves.mark(4); settle(moves, old)
            old.move(); settle(old, moves)
            assertEquals(what, setOf(3, 4, 7), old.read())
            assertEquals(what, moves.read(), old.read())
        }
    }

    @Test fun aNewDeviceReadsWhatTheAccountHasUnderNumbers() {
        val phone = Device(PERSUASION, computer = false)
        val computer = Device(PERSUASION, computer = true)
        phone.mark(7); computer.mark(8); phone.place(3, .4); computer.open(4)
        settle(phone, computer)
        val fresh = Device(PERSUASION, computer = true, has = false)
        settle(fresh)
        fresh.library.keepSourceEpub(fresh.key, fresh.book.path, "Book", advance())
        settle(fresh)
        assertEquals(setOf(7, 8), fresh.read())
        assertEquals(.4, fresh.placeOf(3), 1e-6)
        assertEquals(4, fresh.resume())
        assertEquals(4, fresh.goesOn())
    }

    @Test fun continueGoesToTheChapterTheOldNumberMeant() {
        for (phoneMoves in listOf(true, false)) {
            restart()
            val what = "phone moves: $phoneMoves"
            val phone = Device(PERSUASION, computer = false)
            val computer = Device(PERSUASION, computer = true)
            phone.open(2); settle(phone, computer)
            computer.open(7); settle(computer, phone)
            val (moves, other) = if (phoneMoves) phone to computer else computer to phone
            moves.move(); settle(moves, other)
            assertEquals(what, 7, moves.resume())
            assertEquals(what, 7, moves.goesOn())
            other.open(3); settle(other, moves)
            assertEquals(what, 3, moves.resume())
            assertEquals(what, 3, moves.goesOn())
        }
    }

    /** A number that names one chapter on the phone and the next one on the computer. */
    @Test fun aContinueOfThePhoneNeverBecomesTheChapterAfterIt() {
        val titles = listOf(BookPage("Persuasion"), BookPage("Volume 1", text = false)) + (1..12).map { BookPage("Chapter $it") } +
            BookPage("Volume 2", text = false) + (1..12).map { BookPage("Chapter $it") }
        for (syncedBefore in listOf(true, false)) {
            restart()
            val phone = Device(titles, computer = false)
            val computer = Device(titles, computer = true)
            // "Chapter 7" of the second volume: by its number, the computer had "Chapter 9" there.
            val page = titles.indexOfLast { it.title == "Chapter 7" }
            phone.open(page); settle(phone)
            if (syncedBefore) settle(computer)
            computer.move()
            settle(computer)
            assertEquals("synced before: $syncedBefore", page, computer.resume())
            assertEquals("synced before: $syncedBefore", page, computer.goesOn())
            val said = service.pushed.filterIsInstance<SyncEdit.PutResume>().mapNotNull { it.chapterTitle }.toSet()
            assertEquals(setOf("Chapter 7"), said)
            phone.move(); settle(phone, computer)
            assertEquals(page, phone.resume())
        }
    }

    /** The move, or what the old computer does, falls into the time without an account. */
    @Test fun aSignOutInBetween() {
        for (heard in listOf(false, true)) for (movesSignedOut in listOf(false, true)) {
            restart()
            val what = "heard $heard, moves signed out $movesSignedOut"
            val computer = Device(PERSUASION, computer = true)
            val phone = Device(PERSUASION, computer = false)
            computer.mark(2); computer.open(3); settle(computer, phone)
            if (!movesSignedOut) computer.move()
            fun phoneReadsOn() { phone.mark(3); phone.open(7); settle(phone) }
            if (heard) { phoneReadsOn(); computer.sync() }
            computer.signOut()
            if (!heard) phoneReadsOn()
            if (movesSignedOut) computer.move()
            computer.mark(4); computer.open(3)
            computer.signIn()
            settle(computer, phone)
            assertEquals(what, setOf(2, 3, 4), computer.read())
            // Shown as read when it was opened: a reread. Otherwise the computer was simply behind, also where it had the
            // phone's mark only under a number that it could not read yet.
            assertEquals(what, if (heard && !movesSignedOut) 3 else 7, computer.resume())
            phone.move(); settle(phone, computer)
            assertEquals(what, setOf(2, 3, 4), phone.read())
            assertEquals(what, computer.resume(), phone.resume())
        }
    }

    @Test fun equalTitlesNeedToKnowTheApp() {
        for (known in listOf(true, false)) {
            restart()
            val computer = Device(alike, computer = true)
            val phone = Device(alike, computer = false)
            settle(computer, phone)
            if (known) computer.knows(phone)
            phone.mark(3); settle(phone, computer)
            assertEquals("The old fault: another page with that name", setOf(4), computer.read())
            computer.mark(6); settle(computer)
            computer.move()
            assertEquals("It stays here, and is no one else's", setOf(4), computer.doubted())
            settle(computer)
            assertEquals("The account is asked", !known, computer.sql(NumberWriters::asked).isNotEmpty())
            assertEquals("known: $known", if (known) setOf(3, 4, 6) else setOf(4, 6), computer.read())
            assertTrue(records().none { it.chapterUrl == computer.url(4) })
            // The reader has the last word.
            computer.mark(4); settle(computer)
            assertEquals(emptySet<Int>(), computer.doubted())
            assertTrue(records().single { it.chapterUrl == computer.url(4) }.read)
            phone.mark(5); settle(phone, computer)
            assertEquals(known, 5 in computer.read())
        }
    }

    /**
     * A mark in doubt is not sent, however often the book is stored again: from the same file, after its download was
     * deleted, and from other editions, also from one that does not have the chapter. Signing out and in does not send it.
     */
    @Test fun aDoubtLastsWhenTheBookIsStoredAgain() {
        val pages = alike.mapIndexed { at, page -> if (page.text) BookPage(page.title, words = "What page $at tells.") else page }
        val preface = listOf(BookPage("Northanger Abbey", words = "A new preface.")) + pages
        val without = pages.filterIndexed { at, _ -> at != 4 }
        val mixed = listOf(preface[0], pages[0], pages[4], pages[6], pages[3])
        /** By what is done, where the chapter in doubt is after each step. */
        val again = mapOf<String, List<Pair<Int, Device.() -> Unit>>>(
            "not again" to emptyList(),
            "the same file twice" to listOf(4 to { load(pages) }, 4 to { load(pages) }),
            "deleted" to listOf(4 to { library.deleteSourceDownload(key) }),
            "deleted and loaded again" to listOf(4 to { library.deleteSourceDownload(key); load(pages) }),
            "another edition" to listOf(5 to { load(preface) }),
            "another edition and back" to listOf(5 to { load(preface) }, 4 to { load(pages) }),
            "deleted, another edition, and back" to listOf(5 to { library.deleteSourceDownload(key); load(preface) }, 4 to { library.deleteSourceDownload(key); load(pages) }),
            "an edition without the chapter" to listOf(-1 to { load(without) }),
            "one without it and back" to listOf(-1 to { load(without) }, -1 to { load(without) }, 4 to { load(pages) }),
            "one without it and another" to listOf(-1 to { load(without) }, 2 to { load(mixed) }, 5 to { load(preface) }),
        )
        val failures = ArrayList<String>()
        for ((what, steps) in again) for (between in listOf(true, false)) for (known in listOf(true, false)) try {
            restart()
            val computer = Device(pages, computer = true)
            val phone = Device(pages, computer = false)
            settle(computer, phone)
            if (known) computer.knows(phone)
            phone.mark(3); settle(phone, computer)
            computer.mark(6); settle(computer)
            computer.move()
            assertEquals(setOf(4), computer.doubted())
            if (between) settle(computer)
            val addresses = hashSetOf(computer.url(4))
            var page = 4
            for ((at, step) in steps) {
                computer.step()
                page = at
                assertEquals(setOf(at), computer.doubted())
                // Beside the list it does not count.
                assertEquals("$at is read", at >= 0, at in computer.read())
                if (at >= 0) addresses += computer.url(at)
                if (between) settle(computer)
            }
            settle(computer)
            computer.signOut(); computer.signIn(); settle(computer)
            assertEquals("after signing in", setOf(page), computer.doubted())
            assertEquals("not sent", emptyList<Any>(), records().filter { it.chapterUrl in addresses })
            if (page < 0) continue
            // The reader has the last word.
            computer.mark(page); settle(computer)
            assertEquals("marked", emptySet<Int>(), computer.doubted())
            assertTrue(records().single { it.chapterUrl == computer.url(page) }.read)
        } catch (failure: Throwable) {
            failures += "$what, synced between $between, known $known: $failure ${failure.stackTrace.firstOrNull { it.fileName == "NumberedBooksTest.kt" }}"
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /** Which chapter a number without a title of its own means is not guessed, and nothing goes out for it. */
    @Test fun aContinueInDoubtIsLeftAlone() {
        val computer = Device(alike, computer = true)
        val phone = Device(alike, computer = false)
        phone.open(3); settle(phone, computer)
        val before = service.pushed.size
        computer.move(); settle(computer)
        assertEquals(emptyList<SyncEdit>(), service.pushed.drop(before).filterIsInstance<SyncEdit.PutResume>())
        computer.knows(phone)
        computer.library.extensionWrite { DesktopLibraryMirror.numbersToRead(JdbcSyncSql(it), computer.key) }
        settle(computer)
        assertEquals(3, computer.resume())
    }

    /**
     * Another device only opens a chapter, and leaves before a place in it is saved. With equal titles nobody can say which
     * chapter its old number means until the account has said which app the device has. Continue is there after that.
     */
    @Test fun aContinueInDoubtIsFollowedOnceTheAppIsKnown() {
        val failures = ArrayList<String>()
        for (otherIsComputer in listOf(false, true)) for (page in listOf(3, 4, 5)) for (movesFirst in listOf(true, false)) for (otherMoves in listOf(false, true)) for (offline in listOf(false, true)) for (opened in listOf("not", "before", "after", "removed")) {
            /** Known from the start, or only once the account was asked. */
            fun run(late: Boolean): String {
                restart()
                val computer = Device(alike, computer = true)
                val other = Device(alike, computer = otherIsComputer)
                computer.begin(0); settle(computer, other)
                if (!late) computer.knows(other)
                if (movesFirst) { computer.move(); settle(computer) }
                if (opened == "before") computer.begin(2)
                if (opened == "removed") { computer.library.favorite(computer.key, false); settle(computer); other.sync(); other.library.favorite(other.key, true) }
                other.begin(page); other.sync()
                if (opened == "after") computer.begin(2)
                computer.sync()
                if (!movesFirst) { computer.move(); computer.sync() }
                // The device list can be out of reach for a while: the question stays.
                val sent = service.pushed.size
                if (offline) settle(computer)
                computer.asks(other); settle(computer)
                val claims = service.pushed.drop(sent).count { it is SyncEdit.PutResume }
                if (otherMoves) { other.move(); settle(other, computer) }
                return "continues ${computer.continues()}, account ${computer.resume()}, asks ${computer.sql(NumberWriters::asked).size}, claims $claims, " +
                    "history ${computer.library.openedHistory().map { computer.pageOf(it.chapter.key.url) }}"
                        .also { listOf(computer, other).forEach { it.library.close(); open -= it.library } }
            }
            val case = "other is computer $otherIsComputer, page $page, moves first $movesFirst, other moves $otherMoves, offline $offline, opened $opened"
            val (early, late) = run(late = false) to run(late = true)
            if (early != late) failures += "$case: $late, known from the start: $early"
            if ((opened == "not" || opened == "removed") && !late.startsWith("continues $page, account $page, asks 0, claims 0")) failures += "$case: $late"
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    @Test fun anotherDeviceOfTheSameAppIsNoDoubt() {
        val one = Device(alike, computer = true)
        val two = Device(alike, computer = true)
        settle(one, two)
        one.knows(two)
        two.mark(4); settle(two, one)
        one.move(); settle(one)
        assertEquals(emptySet<Int>(), one.doubted())
        assertEquals(setOf(4), one.read())
    }

    @Test fun aFinishedBookStaysFinishedAndNobodyElseHearsOfIt() {
        val computer = Device(PERSUASION, computer = true)
        PERSUASION.indices.filter { PERSUASION[it].text }.forEach { computer.mark(it) }
        settle(computer)
        computer.move()
        assertEquals(setOf(1, 5), computer.passed())
        assertEquals(0, computer.unread())
        settle(computer)
        assertTrue(records().none { it.chapterTitle.orEmpty().startsWith("Volume") })
        assertEquals(0, computer.unread())
        // Unread by hand ends it, and that is said.
        computer.mark(5, read = false); settle(computer)
        assertEquals(setOf(1), computer.passed())
        assertEquals(1, computer.unread())

        restart()
        val partly = Device(PERSUASION, computer = true)
        (0..3).filter { PERSUASION[it].text }.forEach { partly.mark(it) }
        partly.move(); settle(partly)
        assertEquals(setOf(1), partly.passed())
        assertEquals(5, partly.unread())
        assertTrue(records().none { it.chapterTitle.orEmpty().startsWith("Volume") })
        // The place of the next chapter is where it was.
        assertEquals("Lyme", partly.library.book(partly.key)!!.run { chapters.first { it.url !in readChapters } }.name)
    }

    @Test fun anUnreadMarkOfABookThatLeftTheLibraryFindsItsChapter() {
        for (movesAway in listOf(true, false)) {
            restart()
            val phone = Device(PERSUASION, computer = false)
            val computer = Device(PERSUASION, computer = true)
            settle(computer, phone)
            computer.library.favorite(computer.key, false); settle(computer, phone)
            for (page in listOf(4, 7)) { computer.mark(page); computer.mark(page, read = false) }
            assertEquals(2L, computer.long("SELECT COUNT(*) FROM sync_absent_marks"))
            if (movesAway) computer.move()
            service.pushed.clear()
            phone.library.favorite(phone.key, true); phone.sync()
            if (!movesAway) computer.move()
            settle(computer)
            val unread = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().filter { it.read?.read == false }
            assertEquals("moves away: $movesAway", setOf(computer.book.addresses[4], computer.book.addresses[7]), unread.map { it.chapterUrl }.toSet())
            assertEquals(0L, computer.long("SELECT COUNT(*) FROM sync_absent_marks"))
            assertEquals(emptySet<Int>(), computer.read())
        }
    }

    /** What nobody said is not sent: that a chapter is unread, or has no place, when only the other was done to it. */
    @Test fun aPlaceSavedAfterTheMoveTakesNoMarkBackAndAMarkNoPlace() {
        for (otherIsComputer in listOf(true, false)) for (otherMoved in listOf(true, false)) for (before in listOf(true, false)) {
            restart()
            val what = "computer $otherIsComputer, moved $otherMoved, done before the move $before"
            val computer = Device(PERSUASION, computer = true)
            val other = Device(PERSUASION, computer = otherIsComputer)
            settle(computer, other)
            if (otherMoved) other.move()
            other.mark(4); other.place(6, .6); settle(other)
            if (!before) computer.move()
            computer.place(4, .3); computer.mark(6)
            if (before) computer.move()
            settle(computer, other)
            if (!otherMoved) { other.move(); settle(other, computer) }
            for (device in listOf(computer, other)) {
                assertEquals(what, setOf(4, 6), device.read())
                assertEquals(what, .3, device.placeOf(4), 1e-6)
                assertEquals(what, .6, device.placeOf(6), 1e-6)
            }
        }
    }

    /** Both apps had the document at numbers of their own, and one has the mark, the other the place. */
    @Test fun aMarkAndAPlaceUnderTwoNumbersOfOneChapter() {
        for (markFirst in listOf(true, false)) for (late in listOf(true, false)) {
            restart()
            val what = "mark first $markFirst, downloaded after the sync $late"
            val phone = Device(PERSUASION, computer = false)
            val computer = Device(PERSUASION, computer = true)
            phone.sync(); computer.sync()
            fun mark() { phone.mark(6); phone.sync() }
            fun place() { computer.place(6, .5); computer.sync() }
            if (markFirst) { mark(); place() } else { place(); mark() }
            val fresh = Device(PERSUASION, computer = true, has = false)
            if (late) settle(fresh)
            fresh.library.keepSourceEpub(fresh.key, fresh.book.path, "Book", advance())
            settle(fresh)
            assertEquals(what, setOf(6), fresh.read())
            assertEquals(what, .5, fresh.placeOf(6), 1e-6)
        }
    }

    /** The first sync after the move writes something of every chapter. It does not read the whole book for each. */
    @Test fun aLongBookIsNotReadAgainForEachChapter() {
        fun reads(chapters: Int): Int {
            restart()
            val pages = List(chapters) { BookPage("Tale ${it + 1}") }
            val phone = Device(pages, computer = false)
            val computer = Device(pages, computer = true)
            pages.indices.forEach(phone::mark)
            settle(phone)
            computer.move()
            bookReads = 0
            computer.sync()
            assertEquals(chapters * 2, records().size)
            return bookReads
        }
        val reads = reads(120)
        assertTrue("$reads", reads < 40)
    }

    /** Without the file nobody knows yet what the phone's numbers mean: nothing of them goes to the account. */
    @Test fun thePhonesBackupIsSentOnlyOnceTheFileIsHere() {
        for (added in listOf(true, false)) {
            restart()
            val computer = Device(alike, computer = true, has = false)
            if (!added) computer.library.favorite(computer.key, false)
            settle(computer)
            computer.library.restoreBackup(computer.book.backup(computer.key, NumberingApp.PHONE, temp.newFile().toPath(), setOf(3), place = 4), advance())
            settle(computer)
            assertEquals(emptyList<SyncRecord>(), records())
            assertEquals(null, computer.resume())
            computer.library.keepSourceEpub(computer.key, computer.book.path, "Book", advance())
            val tablet = Device(alike, computer = true)
            tablet.move()
            settle(computer, tablet)
            for (device in listOf(computer, tablet)) {
                assertEquals(setOf(3), device.read())
                assertEquals(.4, device.placeOf(4), 1e-6)
            }
            assertEquals(setOf(computer.book.addresses[3], computer.book.addresses[4]), records().map { it.chapterUrl }.toSet())
        }
    }

    /** A mark that waited beside the list for the move is sent after it. */
    @Test fun whatABackupBroughtBesideTheListIsSentAfterTheMove() {
        for (new in listOf(true, false)) {
            restart()
            val pages = if (new) List(4) { BookPage("Chapter ${it + 1}") } else alike
            val computer = Device(pages, computer = true)
            val saved = if (!new) computer.book.backup(computer.key, NumberingApp.PHONE, temp.newFile().toPath(), setOf(3)) else {
                val from = Device(pages, computer = true)
                from.move(); from.mark(3)
                val file = temp.newFile().toPath()
                writeBackup(file, from.library.backupSnapshot().books, emptyList(), emptyList(), "1", 5L)
                readBackup(file)
            }
            settle(computer)
            computer.library.restoreBackup(saved, advance())
            settle(computer)
            assertEquals(emptyList<SyncRecord>(), records())
            computer.move(); settle(computer)
            assertEquals(setOf(3), computer.read())
            assertEquals(listOf(computer.book.addresses[3]), records().filter { it.read }.map { it.chapterUrl })
        }
    }

    /** A place in a page the reader was only past says nothing of its mark, and that stays on this device. */
    @Test fun aPlaceInAPageThatWasOnlyPassed() {
        val phone = Device(PERSUASION, computer = false)
        val computer = Device(PERSUASION, computer = true)
        settle(phone, computer)
        phone.move(); phone.place(1, .3); phone.sync()
        computer.mark(0); computer.mark(2); computer.move()
        settle(computer, phone)
        assertEquals(setOf(1), computer.passed())
        assertEquals(setOf(0, 2), computer.read())
        assertEquals(setOf(0, 2), phone.read())
    }

    /** The same under an old number, from a device that has not moved: the place is taken over, and the account hears nothing of the mark. */
    @Test fun aPlaceUnderAnOldNumberInAPageThatWasOnlyPassed() {
        for (late in listOf(false, true)) {
            restart()
            val phone = Device(PERSUASION, computer = false)
            val computer = Device(PERSUASION, computer = true)
            settle(phone, computer); computer.knows(phone); phone.knows(computer)
            if (!late) { phone.place(1, .3); settle(phone, computer) }
            computer.mark(0); computer.mark(2); computer.move()
            if (late) { settle(computer, phone); phone.place(1, .3); phone.sync() }
            assertEquals("$late", setOf(1), computer.passed())
            settle(computer, phone)
            fun check(what: String) {
                assertEquals(what, .3, computer.placeOf(1), 1e-6)
                assertEquals(what, setOf(1), computer.passed())
                assertEquals(what, setOf(0, 2), computer.read())
                if (phone.moved) assertEquals(what, setOf(0, 2), phone.read())
                assertEquals("$what: nobody said it", emptyList<SyncRecord.ChapterState>(),
                    records().filter { it.chapterUrl == computer.url(1) && (it.read || it.firstReadAt != null) })
                assertEquals(what, emptyList<Boolean>(), service.pushed.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == computer.url(1) }.mapNotNull { it.read?.read })
            }
            check("late $late")
            phone.move(); settle(phone, computer)
            check("late $late, both moved")
            phone.mark(1); settle(phone, computer)
            assertEquals("Now somebody said it", emptySet<Int>(), computer.passed())
            assertEquals(setOf(0, 1, 2), computer.read())
        }
    }

    /** Another device began the book again, and this one heard of that under the old numbers. */
    @Test fun aBookBegunAgainElsewhereBeginsAgainAfterTheMove() {
        for (otherIsComputer in listOf(true, false)) {
            restart()
            val computer = Device(PERSUASION, computer = true)
            val other = Device(PERSUASION, computer = otherIsComputer)
            computer.mark(6); computer.begin(7); settle(computer, other); computer.knows(other); other.knows(computer)
            if (!otherIsComputer) other.mark(6)
            other.mark(6, read = false); settle(other, computer)
            if (otherIsComputer) assertEquals(0, computer.continues())
            computer.move()
            if (otherIsComputer) assertEquals("Before the next sync", 0, computer.continues())
            settle(computer, other)
            assertEquals("computer $otherIsComputer", 0, computer.continues())
        }
    }

    /**
     * This device read something under an old number and has not sent it when the book moves. Another one took it back since.
     * It ends as it does for a book that does not move, and the older mark is not sent from the new address.
     */
    @Test fun aLaterUnreadOfAnotherDeviceStandsOverWhatWaitsThroughTheMove() {
        val failures = ArrayList<String>()
        for (otherIsComputer in listOf(true, false)) for (what in listOf("mark", "place", "both")) for (heard in listOf(false, true)) for (known in listOf(false, true)) for (otherMoved in listOf(false, true)) for (syncs in 0..3) {
            fun run(moves: Boolean): String {
                restart()
                val computer = Device(PERSUASION, computer = true)
                val other = Device(PERSUASION, computer = otherIsComputer || !moves)
                settle(computer, other); computer.knows(other); other.knows(computer)
                if (known) { other.mark(6); other.place(6, .3); settle(other, computer); computer.mark(6, read = false) }
                if (otherMoved && moves) other.move()
                fun between() { if (syncs > 0) other.sync(); if (syncs == 2) computer.fetch(); if (syncs == 3) computer.sync() }
                if (what != "mark") { computer.place(6, .5); between() }
                if (what != "place") { computer.mark(6); between() }
                if (!known) { other.mark(6); between() }
                other.mark(6, read = false); between()
                if (known) other.place(6, 0.0)
                other.sync(); other.sync()
                if (heard) computer.fetch()
                if (moves) computer.move()
                val sent = service.pushed.size
                settle(computer, other)
                if (moves) { if (!other.moved) other.move(); settle(other, computer) }
                val again = moves && service.pushed.drop(sent).any { edit -> edit is SyncEdit.PutChapterState && edit.read?.read == true }
                return "read ${computer.read()} ${other.read()} places ${computer.placeOf(6)} ${other.placeOf(6)} again $again"
                    .also {
                        listOf(computer, other).forEach { it.library.close(); open -= it.library }
                        temp.root.listFiles()!!.filter { it.isDirectory }.forEach { it.deleteRecursively() }
                    }
            }
            val expected = run(moves = false)
            val case = "computer $otherIsComputer, $what, heard $heard, known $known, other moved $otherMoved, syncs $syncs"
            assertTrue("$case: $expected", expected.startsWith("read [] []") && (!known && what != "mark" || "places 0.0 0.0" in expected))
            run(moves = true).let { if (it != expected) failures += "$case: $it, not moved: $expected" }
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /** Two records about one chapter come in one sync, or in two: the mark that arrived is nothing this device said itself. */
    @Test fun aMarkThatArrivesInTheSameSyncIsNotOfThisDevice() {
        val failures = ArrayList<String>()
        for (oldIsComputer in listOf(true, false)) for (unsent in listOf(false, true)) for (placed in listOf(false, true)) for (between in listOf(false, true)) for (moved in listOf(false, true)) for (known in listOf(false, true)) {
            restart()
            val old = Device(PERSUASION, computer = oldIsComputer)
            val laptop = Device(PERSUASION, computer = true)
            val computer = Device(PERSUASION, computer = true)
            val all = arrayOf(old, laptop, computer)
            settle(*all)
            for (device in all) device.knows(*(all.toList() - device).toTypedArray())
            // A chapter that has a mark already is changed by the one that arrives, not begun.
            if (known) { computer.mark(6); computer.mark(6, read = false); settle(*all) }
            if (moved) old.move()
            laptop.move(); computer.move()
            // What is known of it goes to its new address first: while that waits here, nothing that arrives is shown.
            if (known) { computer.sync(); laptop.sync(); computer.sync() }
            if (unsent) computer.place(6, .1)
            laptop.mark(6); laptop.sync()
            if (between) computer.sync()
            if (placed) old.place(6, .5)
            old.mark(6)
            // What is taken back before anybody heard of it is not sent.
            if (known) old.sync()
            old.mark(6, read = false); old.sync()
            computer.sync()
            val first = computer.read()
            settle(*all); if (!old.moved) old.move(); settle(*all)
            if (first.isNotEmpty() || all.any { it.read().isNotEmpty() }) {
                failures += "computer $oldIsComputer, unsent $unsent, placed $placed, between $between, moved $moved, known $known: first $first, then ${all.map { it.read() }}"
            }
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /** The same with a place: the later of the two that arrive counts, whichever address it is at. */
    @Test fun aPlaceThatArrivesInTheSameSyncIsNotOfThisDevice() {
        val failures = ArrayList<String>()
        for (oldIsComputer in listOf(true, false)) for (unsent in listOf(false, true)) for (marked in listOf(false, true)) for (fetched in listOf(false, true)) for (numberIsLater in listOf(false, true)) for (known in listOf(false, true)) {
            restart()
            val old = Device(PERSUASION, computer = oldIsComputer)
            val laptop = Device(PERSUASION, computer = true)
            val computer = Device(PERSUASION, computer = true)
            val all = arrayOf(old, laptop, computer)
            settle(*all)
            for (device in all) device.knows(*(all.toList() - device).toTypedArray())
            if (known) { computer.place(6, .05); settle(*all) }
            laptop.move(); computer.move()
            if (unsent) computer.place(6, .1)
            fun byNumber(at: Double) { old.place(6, at); if (marked) old.mark(6); old.sync() }
            if (numberIsLater) { laptop.place(6, .7); laptop.sync(); byNumber(.4) } else { byNumber(.4); laptop.place(6, .7); laptop.sync() }
            if (fetched) computer.fetch()
            computer.sync(); settle(*all); old.move(); settle(*all)
            val expected = (if (numberIsLater) .4 else .7) to (if (marked) setOf(6) else emptySet<Int>())
            val now = all.map { it.placeOf(6) to it.read() }
            if (now.any { it != expected }) failures += "computer $oldIsComputer, unsent $unsent, marked $marked, fetched $fetched, number later $numberIsLater, known $known: $now"
        }
        assertEquals("${failures.size}\n" + failures.joinToString("\n"), 0, failures.size)
    }

    /** "Unread, at the start of the chapter" says where the reader is too: an older place does not come back. */
    @Test fun theStartOfAChapterThatIsUnreadIsAPlace() {
        for (otherIsComputer in listOf(true, false)) for (otherMoved in listOf(false, true)) for (heard in listOf(false, true)) for (sent in listOf(false, true)) {
            restart()
            val what = "computer $otherIsComputer, other moved $otherMoved, heard $heard, sent $sent"
            val computer = Device(PERSUASION, computer = true)
            val other = Device(PERSUASION, computer = otherIsComputer)
            settle(computer, other); computer.knows(other); other.knows(computer)
            if (otherMoved) other.move()
            other.mark(6); other.place(6, .3)
            if (sent) other.sync()
            computer.place(6, .5)
            if (sent) computer.sync()
            other.mark(6, read = false); other.place(6, 0.0); other.sync(); other.sync()
            if (heard) computer.fetch()
            computer.move(); settle(computer, other)
            if (!other.moved) { other.move(); settle(other, computer) }
            assertEquals(what, listOf(0.0, 0.0), listOf(computer.placeOf(6), other.placeOf(6)))
            assertEquals(what, listOf(emptySet<Int>(), emptySet()), listOf(computer.read(), other.read()))
        }
    }

    /** A record without a place says nothing of where the reader is, and takes no place away. */
    @Test fun aRecordWithoutAPlaceTakesNoneAway() {
        for (otherIsComputer in listOf(true, false)) for (otherMoved in listOf(false, true)) for (heard in listOf(false, true)) for (unread in listOf(false, true)) for (sent in listOf(false, true)) {
            restart()
            val what = "computer $otherIsComputer, other moved $otherMoved, heard $heard, unread $unread, sent $sent"
            val computer = Device(PERSUASION, computer = true)
            val other = Device(PERSUASION, computer = otherIsComputer)
            settle(computer, other); computer.knows(other); other.knows(computer)
            if (otherMoved) other.move()
            computer.place(6, .5)
            if (sent) computer.sync()
            other.mark(6)
            if (unread) other.mark(6, read = false)
            service.pushed.clear(); other.sync()
            // One that has moved passes on the place it knows of.
            if (!sent || !otherMoved) assertEquals("$what: it says nothing of a place", emptyList<Any>(), service.pushed.filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { it.progress })
            if (heard) computer.fetch()
            computer.move(); settle(computer, other)
            if (!other.moved) { other.move(); settle(other, computer) }
            assertEquals(what, if (unread) emptySet<Int>() else setOf(6), computer.read())
            assertEquals(what, listOf(.5, .5), listOf(computer.placeOf(6), other.placeOf(6)))
        }
    }

    /** Pages that count as read only because the reader was past them say nothing once nothing else is read. */
    @Test fun pagesThatWereOnlyPassedMakeNoBookBegun() {
        for (byHand in listOf(false, true)) for (otherIsComputer in listOf(false, true)) {
            restart()
            val what = "by hand $byHand, computer $otherIsComputer"
            val computer = Device(PERSUASION, computer = true)
            val other = Device(PERSUASION, computer = otherIsComputer)
            settle(computer, other); computer.knows(other); other.knows(computer)
            computer.mark(0); computer.mark(2); computer.begin(3); settle(computer, other)
            computer.move(); other.move(); settle(computer, other)
            assertEquals(what, setOf(1), computer.passed())
            val reader = if (byHand) computer else other
            reader.mark(0, read = false)
            settle(other, computer)
            assertEquals("$what: something else is read still", setOf(1), computer.passed())
            reader.mark(2, read = false)
            settle(other, computer)
            assertEquals(what, emptySet<Int>(), computer.passed())
            assertEquals(what, emptySet<String>(), computer.library.book(computer.key)!!.run { readChapters + incognitoMarks.keys })
            assertEquals(what, 0, computer.continues())
            assertEquals("$what: nobody else hears of it", emptyList<SyncEdit>(), service.pushed.filter { it is SyncEdit.PutChapterState && it.chapterUrl == computer.url(1) })
            // It is not read again by what is read later.
            computer.mark(2); settle(computer, other)
            assertEquals(what, setOf(2), computer.read())
            assertEquals(what, emptySet<Int>(), computer.passed())
        }
    }

    /** Pages that were only passed are looked at once for the book, not for each chapter that becomes unread. */
    @Test fun aLongBookWithPassedPagesBecomesUnreadAtOnce() {
        /** Work of the database, in twenties of its steps. A statement that takes fewer is not counted. */
        fun work(passed: Boolean, byHand: Boolean): Long {
            restart()
            val pages = List(600) { BookPage("Tale ${it + 1}", text = !passed || it % 10 != 5) }
            val real = pages.indices.filter { it % 10 != 5 }
            val computer = Device(pages, computer = true)
            val other = Device(pages, computer = true)
            computer.markAll(real, true); settle(computer, other)
            computer.move(); other.move(); settle(computer, other)
            assertEquals(if (passed) 60 else 0, computer.passed().size)
            if (!byHand) { other.markAll(real, false); other.sync() }
            var steps = 0L
            computer.library.extensionRead { db ->
                ProgressHandler.setHandler(db, 20, object : ProgressHandler() { override fun progress(): Int { steps++; return 0 } })
            }
            if (byHand) computer.markAll(real, false) else computer.sync()
            computer.library.extensionRead { ProgressHandler.clearHandler(it) }
            assertEquals(emptySet<String>(), computer.library.book(computer.key)!!.readChapters)
            assertEquals(emptySet<Int>(), computer.passed())
            return steps
        }
        for (byHand in listOf(true, false)) {
            val without = work(passed = false, byHand)
            val with = work(passed = true, byHand)
            assertTrue("by hand $byHand: $with, and $without without such pages", with < without * 3 / 2)
        }
    }

    /** Of two marks under two numbers of one chapter the later one counts, also when this device has yet to send its own again. */
    @Test fun aLaterUnreadUnderAnOldNumberIsNotTakenBackByTheMove() {
        for (syncedBefore in listOf(true, false)) {
            restart()
            val computer = Device(PERSUASION, computer = true)
            val phone = Device(PERSUASION, computer = false)
            settle(computer, phone); computer.knows(phone); phone.knows(computer)
            computer.mark(6); computer.mark(3)
            if (syncedBefore) settle(computer, phone)
            phone.mark(6); phone.mark(6, read = false); phone.sync()
            computer.move(); settle(computer, phone)
            assertEquals("$syncedBefore", setOf(3), computer.read())
            phone.move(); settle(phone, computer)
            assertEquals("$syncedBefore", setOf(3), phone.read())
            assertEquals("$syncedBefore", setOf(3), computer.read())
        }
    }

    /** The move alone, before the next sync, changes nothing of what Continue opens, and nor does that sync. */
    @Test fun continueIsRightAtOnceAfterTheMove() {
        val failures = ArrayList<String>()
        repeat(ROUNDS) { round ->
            restart()
            val random = Random(round * 11L + 3)
            val computer = Device(PERSUASION, computer = true)
            // What the numbers of a phone mean is known only after the move, and Continue goes there with the next sync.
            val other = Device(PERSUASION, computer = true)
            settle(computer, other); computer.knows(other); other.knows(computer)
            val done = ArrayList<String>()
            repeat(12) {
                val device = if (random.nextInt(3) > 0) other else computer
                val who = if (device === computer) "computer" else "other"
                val page = random.nextInt(PERSUASION.size).takeIf(device::has) ?: return@repeat
                when (random.nextInt(8)) {
                    0, 1 -> { device.mark(page); done += "$who marks $page" }
                    2, 3, 4 -> { device.begin(page); done += "$who opens $page" }
                    5 -> { device.place(page, .5); done += "$who place $page" }
                    6 -> { device.startAgain(); done += "$who starts again" }
                    else -> { settle(other, computer); done += "sync" }
                }
            }
            if (random.nextBoolean()) { settle(other, computer); done += "sync" }
            val before = computer.continues()
            computer.move()
            val now = computer.continues()
            val read = computer.read()
            computer.sync(); computer.sync()
            val then = computer.continues()
            // A page that was not listed before can be the first unread one now. And the sync can bring a mark.
            val same = before == now || before != null && now != null && now < before && (now until before).none { PERSUASION[it].text }
            if (!same || now != then && computer.read() == read) failures += "$round: before $before, now $now, after sync $then; $done"
            listOf(computer, other).forEach { it.library.close(); open -= it.library }
        }
        assertEquals("${failures.size}\n" + failures.take(6).joinToString("\n"), 0, failures.size)
    }

    @Test fun aPushThatIsRepeatedStillNamesTheOldNumber() {
        val computer = Device(PERSUASION, computer = true)
        computer.sync()
        computer.mark(7)
        loses = true
        assertTrue(runCatching { computer.sync() }.exceptionOrNull() is SyncRemoteException)
        val old = computer.url(7)
        computer.move(); settle(computer)
        assertEquals(setOf(old, computer.url(7)), records().filter { it.read }.map { it.chapterUrl }.toSet())
        assertEquals(setOf(7), computer.read())
    }

    /** Whatever they do, in whatever order they move: nobody has a chapter read that no one read, and both agree at the end. */
    @Test fun anyOrder() {
        val names = mapOf("volumes" to PERSUASION, "counted" to counted, "alike" to alike)
        for ((name, pages) in names) repeat(ROUNDS) { round ->
            restart()
            val random = Random(round * 7L + name.hashCode())
            val phone = Device(pages, computer = false)
            val computer = Device(pages, computer = true)
            val devices = listOf(phone, computer)
            val ever = HashSet<Int>()
            val done = ArrayList<String>()
            settle(phone, computer)
            devices.forEach { it.knows(*(devices - it).toTypedArray()) }
            repeat(16) {
                val device = devices[random.nextInt(2)]
                val who = if (device === phone) "phone" else "computer"
                when (random.nextInt(11)) {
                    0 -> if (!device.moved) { device.move(); done += "$who moves" }
                    in 1..4 -> random.nextInt(pages.size).takeIf(device::has)?.let { page ->
                        val read = random.nextInt(4) > 0
                        if (read) ever += page
                        device.mark(page, read)
                        done += "$who marks $page $read"
                    }
                    9, 10 -> random.nextInt(pages.size).takeIf(device::has)?.let { page ->
                        device.place(page, (1 + random.nextInt(9)) / 10.0)
                        done += "$who is in $page"
                    }
                    else -> { device.sync(); done += "$who syncs" }
                }
            }
            devices.forEach { if (!it.moved) it.move() }
            settle(phone, computer)
            for (device in devices) {
                val sure = device.read() - device.doubted()
                // Before the move the old fault could mark another page with the same name.
                if (pages !== alike) assertTrue("$name $round: $sure of $ever $done", ever.containsAll(sure))
            }
            if (pages !== alike) assertEquals("$name $round $done", phone.read(), computer.read())
            devices.forEach { it.library.close(); open -= it.library }
        }
    }

    private companion object {
        val ROUNDS = System.getenv("SYNC_FUZZ_SEEDS")?.toIntOrNull() ?: 15
    }
}
