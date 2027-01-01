package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PrivateBooksTest {
    @get:Rule val temp = memoryFolder()
    private val opened = mutableListOf<LocalLibrary>()
    private val base = System.currentTimeMillis() + 86_400_000L
    private var now = base
    private var seed = 0L
    private val clock = SyncClock.wallOnly { now }
    private var account = FakeSyncService { now }
    private val pushes = mutableListOf<List<StampedEdit>>()
    private val t0 = 1_577_836_800_000L

    @After fun close() = opened.forEach { it.close() }

    private class Observer {
        var committed: () -> Unit = {}
    }

    private inner class Device(val observer: Observer = Observer()) : LibraryRows(
        LocalLibrary(temp.newFolder().toPath(), checkpoint = {
            if (it == StorageCheckpoint.AFTER_COMMIT) observer.committed()
        }).also { opened += it },
    ) {
        private val db = DesktopSyncDatabase(library)
        lateinit var engine: SyncEngine
        lateinit var store: SqlSyncStore

        fun start(owner: String = "one") = runBlocking {
            val mirror = DesktopLibraryMirror(Random(++seed), clock = clock)
            db.transaction {
                LibraryAccount(it, clock).claim(owner)
                mirror.install(it)
            }
            store = SqlSyncStore(db, mirror)
            engine = SyncEngine(owner, syncDevice("1"), store, account.remote, clock, Random(++seed))
            if (long("SELECT COUNT(*) FROM sync_state") == 0L) engine.queueChunked(emptyList())
            account.onPush = { _, edits -> pushes += edits }
            date()
        }

        fun date() = exec("UPDATE sync_changes SET at=? WHERE at < ?", now, base)
        fun queue() = runBlocking { date(); store.transaction { queued(0, 1000) } }
        fun sync(rejected: Int = 0) = runBlocking {
            date()
            assertEquals(rejected, engine.sync().rejected)
        }
        fun login() { start(); sync() }
        fun logout() = runBlocking { db.transaction { LibraryAccount(it, clock).leave() } }
        fun book(n: Int = 1) = library.book(key(n))!!
        fun move(category: Long?, n: Int = 1) = library.updateBooksCategory(listOf(key(n)), category)
        fun member(value: Boolean, n: Int = 1) = library.favorite(key(n), value)
        fun hidden(n: Int = 1) = library.isHiddenBook(key(n))
        fun cache(n: Int = 1) = library.remember(key(n), novel(key(n)), emptyList())
        fun shelf(name: String) = library.categories().single { it.name == name }.id
        fun remote(n: Int = 1) = account.record(RecordRef(RecordKind.NOVEL, DesktopLibraryMirror.syncNovelId(key(n))!!)) as SyncRecord.Novel
    }

    private fun novel(key: NovelKey) = Novel(key.url, "Story", Language.EN, initialized = true)
    private fun tick() { now += 1000 }
    private fun fresh() { account = FakeSyncService { now }; pushes.clear(); tick() }
    private fun novels() = pushes.flatten().mapNotNull { it.edit as? SyncEdit.PutNovel }

    @Test fun editsPrecedeRemovalAcrossRestartAndReturnFromAnotherDevice() {
        val a = Device()
        a.save(Book(1)); a.login()
        val b = Device()
        b.login()
        pushes.clear()
        tick()
        val shelf = a.category("Private", hidden = true)
        a.move(shelf); a.date()
        val moved = now
        tick()
        a.save(Book(1, category = shelf, rating = 7, title = "New", author = "Author")); a.date()
        tick()
        a.member(false); a.start(); a.sync()
        val batch = pushes.single()
        assertTrue((batch.first().edit as SyncEdit.PutCategory).hidden!!)
        val changes = novels()
        assertEquals(3, changes.size)
        assertEquals(Choice.Set(a.categoryId(shelf)!!), changes[0].category)
        assertEquals(Choice.Set(7), changes[1].rating)
        assertEquals("New", changes[1].overrides!!.title)
        assertTrue(changes.take(2).all { it.membership == null })
        assertEquals(Membership(false, 1), changes.last().membership)
        assertEquals(listOf(moved, moved + 1000, now), batch.drop(1).map { it.hlc.wallMillis })
        val privateId = a.categoryId(shelf)
        b.observer.committed = {
            if (b.text("SELECT categoryId FROM sync_novels WHERE url='/n/1'") == privateId) {
                assertTrue(b.hidden())
                val locked = ReaderState(library = b.library.saved(), book = b.book(), history = b.library.openedHistory())
                    .hideShelves(b.library.hiddenBookKeys(), b.library.hiddenCategoryIds())
                assertTrue(locked.library.isEmpty()); assertNull(locked.book); assertTrue(locked.history.isEmpty())
            }
        }
        b.sync()
        assertFalse(b.book().favorite); assertTrue(b.hidden())
        b.member(true); assertTrue(b.hidden()); b.sync(); a.sync()
        for (device in listOf(a, b)) {
            assertTrue(device.hidden()); assertTrue(device.book().favorite)
            assertEquals(7, device.book().userRating); assertEquals("Author", device.book().overrides.author)
        }
    }

    @Test fun alreadySyncedShelvesAndClearsSurviveRemoval() {
        val d = Device()
        val open = d.category("Open")
        val hidden = d.category("Private", hidden = true)
        d.save(Book(1, category = open, rating = 6, title = "Old")); d.login()
        for (target in listOf(hidden, open, null)) {
            tick(); d.save(Book(1, category = target)); d.member(false); d.sync()
            assertEquals(target?.let(d::categoryId), d.remote().categoryId)
            assertNull(d.remote().rating); assertNull(d.remote().overrides?.title)
            d.member(true); d.sync(); assertEquals(target, d.book().categoryId)
        }
    }

    @Test fun aSingleUnsentChoiceSurvivesRemovalAndLocalReAdd() {
        for (choice in listOf("rating", "Fiction", "Private")) {
            fresh()
            val d = Device()
            d.save(Book(1)); d.login(); tick()
            if (choice == "rating") d.save(Book(1, rating = 5))
            else d.move(d.category(choice, hidden = choice == "Private"))
            d.member(false); d.sync()
            assertFalse(d.remote().inLibrary)
            d.member(true); d.sync()
            assertTrue(d.remote().inLibrary)
            if (choice == "rating") assertEquals(5, d.remote().rating)
            else assertEquals(d.shelf(choice), d.book().categoryId)
        }
    }

    @Test fun bothHistoriesStayPrivateBeforeAndAfterEitherDeviceAddsBack() {
        for (sender in 0..1) for (adding in 0..1) {
            fresh()
            val devices = List(2) { Device() }
            val a = devices[sender]
            val shelf = a.category("Private", hidden = true)
            devices.forEachIndexed { index, d ->
                d.save(Book(1, chapters = listOf(2, 3)))
                d.login()
                d.library.setHistoryRecording(true)
                d.library.recordOpenedChapter(DesktopOpenedChapter(
                    io.grimoire.reading.ChapterKey(d.key(1), "/c/${index + 2}"), "Story", "Chapter"), now)
                assertTrue(d.library.openedHistory().isNotEmpty())
                d.sync()
            }
            a.sync(); tick()
            a.move(shelf); a.member(false); a.sync()
            devices[1 - sender].sync()
            for (added in listOf(false, true)) {
                if (added) {
                    devices[adding].member(true)
                    devices[adding].sync(); devices[1 - adding].sync()
                }
                for (d in devices) {
                    assertEquals(added, d.book().favorite)
                    assertTrue(d.hidden())
                    assertTrue(ReaderState(history = d.library.openedHistory())
                        .hideShelves(d.library.hiddenBookKeys(), d.library.hiddenCategoryIds()).history.isEmpty())
                }
            }
        }
    }

    @Test fun anAccountMoveWinsInEitherOrderAcrossSignOut() {
        for (leaving in 0..1) for (local in listOf("unchanged", "before", "after")) {
            fresh()
            val devices = List(2) { Device() }
            val a = devices[1 - leaving]
            val b = devices[leaving]
            a.save(Book(1, category = a.category("First")))
            a.category("Second"); a.category("Third")
            a.login(); b.login(); tick(); b.logout(); tick()
            if (local == "before") b.move(b.shelf("Third"))
            tick(); a.move(a.shelf("Second")); a.date(); tick()
            if (local == "after") b.move(b.shelf("Third"))
            a.sync(); tick(); b.login(); a.sync()
            for (d in devices) assertEquals(d.shelf("Second"), d.book().categoryId)
        }
    }

    @Test fun bulkUndoBeforeOrAfterCollectionKeepsBothPrivate() {
        for (collect in listOf(false, true)) {
            fresh()
            val d = Device()
            val keys = (1..2).map { d.save(Book(it)) }
            d.login(); pushes.clear(); tick()
            d.library.updateBooksCategory(keys, d.category("New", hidden = true))
            d.library.removeFromLibrary(keys)
            if (collect) d.queue()
            d.start(); d.library.restoreToLibrary(keys)
            assertTrue(keys.all(d.library::isHiddenBook))
            d.sync()
            if (!collect) assertTrue(novels().none { it.membership != null })
            assertTrue((1..2).all { d.remote(it).inLibrary && d.hidden(it) })
        }
    }

    @Test fun ordinaryRemovalAndOfflineAndSignedOutReturns() {
        val d = Device()
        d.save(Book(1, category = d.category("Private", hidden = true))); d.login()
        d.member(false); d.member(true); assertTrue(d.hidden()); d.sync()
        pushes.clear(); d.member(false); d.sync()
        assertEquals(Membership(false, 1), novels().single().membership)
        assertNull(novels().single().category)
        d.logout(); d.member(true); assertTrue(d.hidden()); d.login()
        assertTrue(d.remote().inLibrary); assertTrue(d.hidden())
        d.logout(); d.member(false); d.member(true); d.login(); assertTrue(d.hidden())
    }

    @Test fun lostReplyAtBatchBoundaryLeavesTheBookPrivateBeforeRemoval() {
        val d = Device()
        val shelf = d.category("Private", hidden = true)
        d.save(Book(1)); d.login()
        val peer = Device(); peer.login()
        tick()
        repeat(39) { d.category("Shelf $it") }
        d.move(shelf); d.member(false)
        account.afterPush = { error("lost reply") }
        assertThrows(IllegalStateException::class.java) { d.sync() }
        account.afterPush = {}
        assertEquals(40, pushes.last().size)
        assertTrue(d.remote().inLibrary)
        peer.sync(); assertTrue(peer.book().favorite); assertTrue(peer.hidden())
        d.start(); d.sync(); peer.sync()
        assertFalse(peer.book().favorite); assertTrue(peer.hidden())
    }

    @Test fun refusedPrivateChoiceSurvivesRemovalAndAnotherReturn() {
        for (retry in 0..2) {
            fresh()
            val d = Device()
            d.save(Book(1)); d.login()
            val other = Device(); other.login()
            tick(); d.move(d.category("Private", hidden = true)); d.member(false)
            account.refuse = { it is SyncEdit.PutNovel && it.category != null }
            d.sync(1)
            assertTrue(d.hidden()); assertFalse(d.remote().inLibrary)
            if (retry != 0) d.member(true)
            if (retry == 2) d.member(false)
            account.refuse = { false }
            runBlocking { d.engine.retryRejected() }
            d.sync(); other.sync()
            if (!other.book().favorite) other.member(true)
            other.sync(); d.sync()
            assertTrue(d.hidden()); assertTrue(other.hidden())
        }
    }

    @Test fun hideBetweenTwoRemovalsGoesAlone() {
        val d = Device(); d.save(Book(1)); d.login()
        val other = Device(); other.login()
        d.member(false); d.sync(); other.sync(); pushes.clear(); tick()
        d.member(true); d.move(d.category("Secret", hidden = true)); d.member(false); d.sync()
        assertNull(novels().single().membership)
        other.sync(); assertTrue(other.hidden()); other.member(true); other.sync(); d.sync()
        assertTrue(d.hidden())
    }

    @Test fun firstSignInMatrixUsesDeviceForTiesAndIndependentFieldTimes() {
        for (order in listOf("ab", "ba", "tie")) {
            fresh()
            val a = Device(); val b = Device()
            val ah = a.category("AH", hidden = true); val ao = a.category("AO")
            val bh = b.category("BH", hidden = true); val bo = b.category("BO")
            listOf(ah, ao, ao, null, ah).forEachIndexed { i, c -> a.save(Book(i + 1, category = c, rating = 7, title = "Mine")) }
            listOf(bo, bh, bo, bo, bh).forEachIndexed { i, c -> b.save(Book(i + 1, category = c)) }
            val first = if (order == "ba") b else a
            val last = if (first === a) b else a
            first.start(); first.queue()
            if (order != "tie") tick()
            last.start(); last.queue()
            first.sync(); last.sync(); first.sync()
            val higher = if (a.text("SELECT deviceId FROM sync_state")!! > b.text("SELECT deviceId FROM sync_state")!!) "A" else "B"
            val later = when (order) { "tie" -> higher; "ab" -> "B"; else -> "A" }
            for (d in listOf(a, b)) {
                val expected = listOf("AH", "BH", higher + "O", "BO", later + "H")
                assertEquals(expected.map(d::shelf), (1..5).map { d.book(it).categoryId })
                assertEquals(7, d.book(3).userRating); assertEquals("Mine", d.book(3).overrides.title)
            }
            for (sent in pushes.flatten()) {
                val edit = sent.edit as? SyncEdit.PutNovel ?: continue
                if (edit.category != null && edit.membership == null) assertEquals(t0, sent.hlc.wallMillis)
                if (edit.rating != null) assertTrue(sent.hlc.wallMillis > t0)
            }
        }
    }

    @Test fun everyOrderOfOpenHiddenAndAbsentEndsPrivate() {
        for (order in listOf("012", "021", "102", "120", "201", "210")) {
            fresh()
            val devices = List(3) { Device() }
            devices[0].apply { save(Book(1, category = category("Open"))) }
            devices[1].apply { save(Book(1, category = category("Private", hidden = true))) }
            devices[2].save(Book(1))
            order.forEach { tick(); devices[it.digitToInt()].login() }
            devices.forEach { it.sync(); assertTrue(it.hidden()) }
        }
    }

    @Test fun signedOutMovesCompareWithWholePullAndPreserveOtherChoices() {
        val a = Device()
        val open = a.category("Open"); val hidden = a.category("Private", hidden = true)
        for (n in 1..7) a.save(Book(n, category = if (n % 2 == 1) open else hidden))
        a.login(); val b = Device(); b.login(); tick(); a.logout()
        for (n in 1..6) a.move(if (n % 2 == 1) hidden else open, n)
        a.member(false, 5); a.member(false, 6)
        a.save(Book(7, category = open, rating = 9, title = "New", author = "Writer")); a.member(false, 7)
        val other = b.category("Other", hidden = true)
        b.move(other, 3); b.move(other, 4); b.sync()
        tick(); pushes.clear(); account.pageSize = 1
        a.login()
        assertTrue(novels().none { it.membership?.inLibrary == false || it.novelUrl == "/n/4" && it.category != null })
        b.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("Private", "Open", "Private", "Other", "Private", "Private").map(d::shelf),
                (1..6).map { d.book(it).categoryId })
            assertTrue((1..7).all { d.book(it).favorite })
            assertEquals(9, d.book(7).userRating); assertEquals("New", d.book(7).overrides.title)
            assertEquals("Writer", d.book(7).overrides.author)
        }
    }

    @Test fun aSignedOutMoveStaysPrivateWhenTheShelvesSwapVisibility() {
        val a = Device()
        val q = a.category("Q")
        val p = a.category("P", hidden = true)
        a.save(Book(1, category = q))
        a.login()
        val b = Device()
        b.login()
        tick()
        a.logout()
        a.move(p)
        assertTrue(a.hidden())
        tick()
        b.library.setCategoryHidden(b.shelf("P"), false)
        b.library.setCategoryHidden(b.shelf("Q"), true)
        b.sync()

        tick()
        pushes.clear()
        account.pageSize = 1
        a.start()
        assertTrue(a.queue().any { (it.edit as? SyncEdit.PutNovel)?.category == Choice.Set(a.categoryId(p)!!) })
        a.sync()
        b.sync()
        assertTrue(novels().none { it.category != null })
        for (d in listOf(a, b)) {
            assertEquals(d.shelf("Q"), d.book().categoryId)
            assertTrue(d.hidden())
            assertFalse(d.library.categories().single { it.name == "P" }.isHidden)
        }
        val accountShelf = a.remote().categoryId!!
        assertEquals(a.categoryId(q), accountShelf)
        assertTrue((account.record(RecordRef(RecordKind.CATEGORY, accountShelf)) as SyncRecord.Category).hidden)
    }

    @Test fun aNewHideWithdrawsEvenAClearWithALaterClock() {
        val a = Device(); a.save(Book(1, category = a.category("Open"))); a.login()
        val b = Device(); b.login(); tick()
        b.move(b.category("Other", hidden = true)); b.date(); tick()
        a.logout(); a.move(null); b.sync(); tick()
        pushes.clear(); a.start(); a.queue(); a.start(); a.sync()
        assertTrue(a.hidden()); assertTrue(novels().none { it.category != null })
    }

    @Test fun returningWhileSignedOutCarriesPrivateInTheAdd() {
        val d = Device(); d.save(Book(1)); d.login(); d.member(false); d.sync(); d.logout()
        d.member(true); d.move(d.category("Private", hidden = true))
        tick(); pushes.clear(); d.login()
        assertNotNull(novels().single { it.membership != null }.category)
        assertTrue(d.hidden())
        assertTrue(d.remote().inLibrary)
        val peer = Device()
        peer.login()
        assertTrue(peer.hidden() && peer.book().favorite)
    }

    @Test fun fastClockAndSameMillisecondChoices() {
        for (fast in listOf(false, true)) {
            fresh()
            val d = Device()
            val open = d.category("Open"); val hidden = d.category("Hidden", hidden = true)
            d.save(Book(1)); d.login(); tick()
            d.move(open); d.queue(); d.move(hidden); d.date()
            if (fast) d.exec("UPDATE sync_changes SET at=at+3600000")
            d.member(false)
            val stamps = d.queue().map { it.hlc }
            assertEquals(3, stamps.size); assertTrue(stamps.zipWithNext().all { it.first < it.second })
            d.sync(); assertTrue(d.hidden())
            d.member(true); d.sync(); d.move(open); d.date(); d.exec("UPDATE sync_changes SET at=at+3600000")
            d.member(false); assertEquals(t0, d.queue().first().hlc.wallMillis)
            d.sync(); assertTrue(d.hidden())
        }
    }

    @Test fun refusedFirstAddKeepsFieldsWhenTheSeparateCategorySucceeds() {
        val d = Device()
        d.save(Book(1, category = d.category("Open"), rating = 7, title = "New"))
        account.refuse = { it is SyncEdit.PutNovel && it.membership != null }
        d.start(); d.sync(1)
        assertEquals(0L, d.remote().membershipRevision)
        assertTrue(d.book().favorite); assertEquals(7, d.book().userRating); assertEquals("New", d.book().overrides.title)
    }

    @Test fun removedHistoryAndWaitingMovesStayHidden() {
        val a = Device()
        a.save(Book(1, chapters = listOf(1))); a.login()
        a.library.setHistoryRecording(true)
        a.library.recordOpenedChapter(DesktopOpenedChapter(io.grimoire.reading.ChapterKey(a.key(1), "/c/1"), "Story", "One"), now)
        a.member(false); a.sync()
        assertTrue(a.library.openedHistory().isNotEmpty())
        val b = Device()
        val shelf = b.category("Private", hidden = true)
        b.save(Book(1, category = shelf, chapters = listOf(1)))
        b.save(Book(2, category = shelf, favorite = false))
        b.library.setHistoryRecording(true)
        b.library.recordOpenedChapter(DesktopOpenedChapter(io.grimoire.reading.ChapterKey(b.key(1), "/c/1"), "Story", "One"), now)
        b.member(false); tick(); pushes.clear(); b.login()
        val move = novels().single()
        assertEquals(b.key(1).url, move.novelUrl)
        assertNull(move.membership)
        assertNotNull(move.category)
        assertFalse(b.remote().inLibrary)
        a.sync()
        assertFalse(a.book().favorite)
        assertTrue(a.hidden())
        assertTrue(ReaderState(history = a.library.openedHistory())
            .hideShelves(a.library.hiddenBookKeys(), a.library.hiddenCategoryIds()).history.isEmpty())
        assertTrue(b.hidden()); assertTrue(b.key(1) in b.library.hiddenBookKeys())
        val locked = ReaderState(history = b.library.openedHistory()).hideShelves(b.library.hiddenBookKeys(), b.library.hiddenCategoryIds())
        assertTrue(locked.history.isEmpty())
        b.member(true); assertTrue(b.hidden()); b.sync(); a.sync()
        assertTrue(a.hidden())
    }

    @Test fun incomingHideBeatsARefusedOrWaitingOpenMoveImmediately() {
        for (refused in listOf(false, true)) for (shelfOnly in listOf(false, true)) {
            fresh()
            val a = Device()
            a.save(Book(1, category = a.category("Original"))); a.login()
            val b = Device(); b.login()
            tick(); a.move(a.category("Open"))
            if (refused) {
                account.refuse = { it is SyncEdit.PutNovel && it.category != null }
                a.sync(1); account.refuse = { false }
            } else a.queue()
            tick()
            if (shelfOnly) b.library.setCategoryHidden(b.shelf("Original"), true)
            else b.move(b.category("Private", hidden = true))
            b.sync()
            runBlocking { a.engine.fetch() }
            assertTrue(a.hidden())
            a.start(); assertTrue(a.hidden())
            assertTrue(a.queue().any { it.edit is SyncEdit.PutNovel && it.hlc.wallMillis == now - 1000 })
        }
    }

    @Test fun firstEntryOfAnOutsideBookDoesNotBeatADelayedHide() {
        val a = Device()
        a.save(Book(1, favorite = false, category = a.category("Open"))); a.login()
        val b = Device(); b.save(Book(1)); b.login()
        tick(); b.move(b.category("Private", hidden = true)); b.queue()
        tick(); pushes.clear(); a.sync()
        assertEquals(t0, pushes.flatten().single { (it.edit as? SyncEdit.PutNovel)?.category != null }.hlc.wallMillis)
        b.sync(); a.sync(); assertTrue(a.hidden()); assertTrue(b.hidden())
    }

    @Test fun anotherAccountGetsOnlyCurrentMembersWithFreshIds() {
        for (hidden in listOf(false, true)) {
            fresh()
            val d = Device(); d.login()
            val shelf = d.category("Shelf", hidden = hidden)
            d.save(Book(1, category = shelf)); d.save(Book(2)); d.member(false, 2)
            val first = d.queue()
            val id = d.categoryId(shelf)
            val device = first.first().hlc.deviceId
            if (hidden) assertNotNull(first.map { it.edit }.filterIsInstance<SyncEdit.PutNovel>().single().category)
            d.logout()
            assertEquals(0L, d.long("SELECT COUNT(*) FROM sync_outbox"))
            fresh()
            assertNotNull(d.library.extensionRead { LibraryAccount(JdbcSyncSql(it)).switchTo("two") })
            assertTrue(pushes.isEmpty())
            d.start("two"); d.sync()
            assertNotEquals(device, pushes.first().first().hlc.deviceId); assertNotEquals(id, d.categoryId(shelf))
            assertEquals(setOf("/n/1"), novels().map { it.novelUrl }.toSet())
            if (hidden) assertNotNull(novels().single().category)
        }
    }

    private val stamp get() = Hlc(now, 0, "dev_other")
    private fun record(key: NovelKey, member: Boolean, category: String? = "cat_private") = SyncRecord.Novel(
        DesktopLibraryMirror.syncNovelId(key)!!, ImportedBookIdentity.wireSource(key)!!, key.url, member, 2,
        categoryId = category, seq = 0, hlc = stamp,
    )
    private fun privateShelf() = SyncRecord.Category("cat_private", "Private", 0, true, seq = 0, hlc = stamp)

    private fun Device.pauseAfterBook(member: Boolean, deleted: Boolean = false) {
        account.insert(record(key(1), member))
        account.insert(if (deleted) privateShelf().copy(categoryId = "cat_other") else privateShelf())
        account.pageSize = 1
        var pages = 0
        account.beforePull = { if (++pages == 2) error("between pages") }
        assertThrows(IllegalStateException::class.java) { sync() }
        account.beforePull = {}
        assertEquals(1L, long("SELECT COUNT(*) FROM settings WHERE name GLOB 'book_waiting:*'"))
    }

    @Test fun aCachedOrRemovedBookDoesNotRewriteAccountMetadataAtSignIn() {
        val a = Device()
        for (n in 1..2) a.save(Book(n, rating = 3, title = "Earlier", author = "First"))
        a.login()
        val b = Device()
        b.login()
        tick()
        for (n in 1..2) {
            a.save(Book(n, rating = 8, title = "Current", author = "Second"))
            a.member(false, n)
        }
        a.sync()
        b.sync()
        assertEquals(3, b.book().userRating)
        val c = Device()
        c.login(); c.cache()
        assertNull(c.book().userRating)
        for (d in listOf(b, c)) {
            tick(); d.logout(); tick(); pushes.clear(); d.login()
            assertTrue(novels().none { it.rating != null || it.overrides != null })
            assertEquals(8, d.remote().rating)
            assertEquals("Current", d.remote().overrides?.title)
            assertEquals("Second", d.remote().overrides?.author)
        }
    }

    @Test fun refusedOpenMoveKeepsItsOriginalTimeWhenTheRatingChanges() {
        for (clear in listOf(false, true)) {
            fresh()
            val d = Device()
            d.save(Book(1)); d.login(); tick()
            d.move(d.category("Original")); d.sync(); tick()
            val target = if (clear) null else d.category("Open")
            d.move(target)
            account.refuse = { it is SyncEdit.PutNovel && it.category != null }
            pushes.clear(); d.sync(1)
            val refused = pushes.flatten().single { (it.edit as? SyncEdit.PutNovel)?.category != null }
            tick(); pushes.clear(); account.refuse = { false }
            d.exec("UPDATE books SET user_rating=7")
            d.sync()
            val retry = pushes.flatten().single { (it.edit as? SyncEdit.PutNovel)?.category != null }
            assertEquals(refused.hlc, retry.hlc)
            assertEquals(target?.let(d::categoryId), d.remote().categoryId)
            assertEquals(7, d.remote().rating)
        }
    }

    @Test fun anInterruptedPullCannotBlockUndoIndefinitely() {
        val d = Device()
        val keys = listOf(d.save(Book(2)), d.save(Book(1)))
        d.login(); d.library.removeFromLibrary(keys); d.sync()
        d.pauseAfterBook(member = false)
        val undo = CompletableFuture.runAsync { d.library.restoreToLibrary(keys) }
        val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { undo.get(5, TimeUnit.SECONDS) }
        assertTrue(error.cause is IllegalStateException)
        assertTrue(d.library.saved().isEmpty())
        d.sync()
        d.library.restoreToLibrary(keys)
        assertTrue(d.hidden())
    }

    @Test fun anAccountResetRemovesABookEvenIfItsCategoryIsAlreadyGone() {
        val d = Device()
        d.save(Book(1, category = d.category("Shelf"))); d.login()
        val novel = d.remote()
        runBlocking {
            d.store.transaction {
                remove(RecordRef(RecordKind.CATEGORY, novel.categoryId!!))
                remove(novel.ref)
            }
        }
        assertFalse(d.book().favorite)
        assertEquals(0L, d.long("SELECT COUNT(*) FROM settings WHERE name GLOB 'book_waiting:*'"))
    }

    @Test fun collectedOpenMovesSurviveUndoBeforeAcceptance() {
        for (refused in listOf(false, true)) {
            fresh()
            val d = Device()
            val open = d.category("Open")
            d.save(Book(1, category = d.category("Private", hidden = true)))
            d.login(); tick(); d.move(open)
            if (refused) {
                account.refuse = { it is SyncEdit.PutNovel && it.category != null }
                d.sync(1)
                account.refuse = { false }
            } else d.queue()
            d.member(false)
            d.library.restoreToLibrary(listOf(d.key(1)))
            assertEquals(open, d.book().categoryId)
            runBlocking { d.engine.retryRejected() }
            d.sync()
            assertEquals(d.categoryId(open), d.remote().categoryId)
        }
    }

    @Test fun retryAfterReAddCannotSendAnObsoleteRefusedRemoval() {
        for (withMove in listOf(false, true)) {
            fresh()
            val d = Device()
            d.save(Book(1)); d.login(); tick()
            if (withMove) d.move(d.category("Private", hidden = true))
            d.member(false)
            account.refuse = { it is SyncEdit.PutNovel }
            d.sync(if (withMove) 2 else 1)
            assertTrue(d.remote().inLibrary)
            assertFalse(d.book().favorite)
            d.member(true)
            d.start()
            account.refuse = { false }
            pushes.clear()
            runBlocking { d.engine.retryRejected() }
            d.sync()
            assertTrue(novels().none { it.membership != null })
            assertTrue(d.remote().inLibrary)
            assertTrue(d.book().favorite)
            if (withMove) {
                assertTrue(d.hidden())
                assertEquals(d.categoryId(d.shelf("Private")), d.remote().categoryId)
            }
        }
    }

    @Test fun retryAfterRemovalKeepsRefusedFieldsWithoutAddingTheBookBack() {
        for (withFields in listOf(false, true)) {
            fresh()
            val d = Device()
            d.save(Book(1)); d.login(); d.member(false); d.sync(); tick()
            d.member(true)
            if (withFields) d.save(Book(1, category = d.category("Private", hidden = true), rating = 8, title = "Mine"))
            account.refuse = { it is SyncEdit.PutNovel && it.membership?.inLibrary == true }
            d.sync(1)
            d.member(false)
            account.refuse = { false }
            pushes.clear()
            runBlocking { d.engine.retryRejected() }
            d.sync()
            assertTrue(novels().none { it.membership != null })
            assertFalse(d.remote().inLibrary)
            assertFalse(d.book().favorite)
            if (withFields) {
                assertTrue(d.hidden())
                assertEquals(8, d.remote().rating)
                assertEquals("Mine", d.remote().overrides?.title)
            }
        }
    }

    @Test fun returnWaitsAcrossPagesAndRestartOrReleasesAtEnd() {
        for (deleted in listOf(false, true)) for (initial in listOf(false, true)) {
            fresh()
            val d = Device(); d.start()
            if (!initial) { d.sync(); d.cache() }
            d.pauseAfterBook(member = true, deleted)
            assertTrue(d.library.saved().isEmpty())
            d.start(); assertTrue(d.library.saved().isEmpty()); d.sync()
            assertTrue(d.book().favorite); assertEquals(!deleted, d.hidden())
            if (deleted) assertNull(d.book().categoryId)
        }
        fresh()
        val d = Device(); account.insert(privateShelf()); account.insert(record(d.key(1), true))
        account.pageSize = 1; d.login(); assertTrue(d.hidden())
    }

    private fun Device.backup() {
        fun entry(n: Int, name: String?) = BackupNovel(key(n), novel(key(n)), emptyList(), emptySet(),
            favorite = true, categoryName = name, lastReadAt = 0, lastUpdated = 0, userRating = null,
            readerTextAlign = ReaderTextAlign.AUTO, chapterSortOrder = ChapterSort.NUMBER_ASC, overrides = NovelOverrides())
        library.restoreBackup(BackupContents(1, now,
            listOf(entry(2, "Backup"), entry(1, "Open"), entry(1, null), entry(2, "Open"), entry(3, "Open"), entry(4, null)),
            listOf(BackupCategory("Backup", 1, false, true), BackupCategory("Open", 2, false, false)), emptyList()), now)
    }

    @Test fun restoreKeepsHidingFromAnySideIncludingDuplicateEntries() {
        val d = Device()
        account.insert(privateShelf()); account.insert(record(d.key(1), false)); d.login()
        d.save(Book(4, category = d.category("Local", hidden = true)))
        d.backup()
        assertTrue(d.hidden(1)); assertTrue(d.hidden(2)); assertFalse(d.hidden(3)); assertTrue(d.hidden(4))
        assertEquals(d.shelf("Open"), d.book(3).categoryId)
    }

    @Test fun browseRestoreAndBulkUndoWaitOutsideTheTransaction() {
        for (action in listOf("browse", "restore", "undo")) for (deleted in listOf(false, true)) {
            fresh()
            val d = Device()
            val keys = listOf(d.key(2), d.key(1))
            if (action == "undo") {
                d.save(Book(1)); d.save(Book(2)); d.login()
                d.library.removeFromLibrary(keys); d.sync()
            } else d.start()
            d.pauseAfterBook(member = false, deleted)
            if (!deleted) d.observer.committed = {
                if (d.library.book(d.key(1))?.favorite == true || action == "browse" && d.library.book(d.key(1)) != null) {
                    assertTrue(d.hidden())
                }
            }
            val task = CompletableFuture.runAsync {
                when (action) {
                    "browse" -> d.cache()
                    "restore" -> d.backup()
                    else -> d.library.restoreToLibrary(keys)
                }
            }
            assertThrows(java.util.concurrent.TimeoutException::class.java) { task.get(100, TimeUnit.MILLISECONDS) }
            assertTrue(d.library.saved().isEmpty())
            if (action != "undo") assertTrue(d.library.allBooks().isEmpty())
            if (action == "restore") assertTrue(d.library.categories().isEmpty())
            d.sync(); task.get(5, TimeUnit.SECONDS)
            assertEquals(!deleted, d.hidden())
            if (action == "undo") assertEquals(2, d.library.saved().size)
        }
    }

    @Test fun firstCacheAndStaleCacheRespectTheAccountIncludingAfterLogout() {
        for (signedOut in listOf(false, true)) for (member in listOf(false, true)) {
            fresh()
            val a = Device(); a.save(Book(1, category = a.category("Private", hidden = true))); a.login()
            if (!member) { a.member(false); a.sync() }
            val b = Device(); b.login()
            if (signedOut) b.logout()
            if (member) { b.member(false); b.exec("DELETE FROM books") }
            assertNull(b.library.book(b.key(1)))
            assertTrue(b.library.requiresUnlock(b.key(1)))
            assertEquals(b.shelf("Private"), b.cache().categoryId)
            assertTrue(b.hidden()); b.member(true); assertTrue(b.hidden())
            pushes.clear()
            if (signedOut) b.login() else b.sync()
            a.sync(); assertTrue(a.hidden()); assertTrue(b.hidden())
            assertTrue(novels().none { it.category == Choice.Clear })
        }
        fresh()
        val d = Device()
        account.insert(privateShelf()); account.insert(record(d.key(1), false)); d.login()
        d.save(Book(1, favorite = false)); d.member(true); assertTrue(d.hidden())
        d.move(null); d.member(false); d.member(true); assertFalse(d.hidden())
    }

    @Test fun aPublicOrUnknownBookCanBeCachedAndAddedNormally() {
        val d = Device()
        account.insert(privateShelf().copy(hidden = false))
        account.insert(record(d.key(1), false)); account.insert(record(d.key(2), false, null)); d.login()
        for (n in 1..3) { d.cache(n); d.member(true, n); assertFalse(d.hidden(n)) }
    }

    @Test fun importsArePrivateOnTheFirstWrite() {
        val text = temp.newFile("Story.txt").apply { writeText("Chapter 1\n\nThe lantern flickered.") }
        val epub = temp.newFile("Story.epub")
        ZipOutputStream(epub.outputStream()).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(body.toByteArray()); zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", """<package><manifest><item id="one" href="one.xhtml"/></manifest><spine><itemref idref="one"/></spine></package>""")
            entry("one.xhtml", "<h1>First</h1><p>The book opened.</p>")
        }
        for (file in listOf(text, epub)) {
            fresh()
            val d = Device()
            val imported = parseLocalBook(file.toPath())
            val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, imported.novel.url)
            account.insert(privateShelf()); account.insert(record(key, false)); d.login()
            assertTrue(d.library.requiresUnlock(key))
            val book = d.library.importLocalBook(imported, now)
            assertEquals(d.shelf("Private"), book.categoryId)
            assertTrue(d.library.isHiddenBook(key)); assertTrue(book.downloaded.isNotEmpty())
        }
    }

    @Test fun aReadReplacesOnlyItsMemberOfAnUnsentUnreadList() {
        val d = Device()
        val key = d.save(Book(1, chapters = (1..10).toList()))
        d.login()
        runBlocking {
            d.store.transaction {
                val current = state()!!
                saveState(current.copy(features = current.features.copy(chapterMarks = true)))
            }
        }
        val keys = (1..10).map { io.grimoire.reading.ChapterKey(key, "/c/$it") }
        d.library.markChapters(emptyList(), false, now, asked = keys)
        tick(); d.library.markChapters(keys.take(1), true, now)
        val marks = d.queue().flatMap {
            when (val edit = it.edit) {
                is SyncEdit.PutChapterMarks -> edit.chapters.map { chapter -> chapter.chapterUrl to edit.read }
                is SyncEdit.PutChapterState -> listOf(edit.chapterUrl to edit.read!!.read)
                else -> emptyList()
            }
        }
        assertEquals(10, marks.size)
        assertEquals(keys.associate { it.url to (it == keys.first()) }, marks.toMap())
        assertEquals(0L, d.long("SELECT COUNT(*) FROM sync_read_requests"))
    }

    @Test fun earlierClientsCanStillDateOpenChoicesAtSignIn() {
        val old = Device()
        old.save(Book(1, category = old.category("Private", hidden = true)))
        account.stamped = true; old.login(); account.stamped = false
        val current = Device(); current.save(Book(1, category = current.category("Open")))
        tick(); current.login(); old.sync()
        assertTrue(old.hidden()); assertTrue(current.hidden())
        val legacy = Device(); legacy.save(Book(1, category = legacy.category("Late")))
        tick(); account.stamped = true; legacy.login(); account.stamped = false
        current.sync(); assertFalse(current.hidden())
    }

    @Test fun realOpenStampWinsAndAnOpenChoiceCanWaitThroughAPull() {
        val a = Device(); a.save(Book(1)); a.login(); tick()
        a.move(a.category("Real")); a.sync()
        val b = Device(); b.save(Book(1, category = b.category("Undated"))); tick(); b.login()
        assertEquals(b.shelf("Real"), b.book().categoryId)
        tick(); a.move(a.category("Private", hidden = true)); a.sync()
        val c = Device(); c.save(Book(1, category = c.category("Open"))); c.start(); c.queue()
        runBlocking { c.engine.fetch() }
        assertTrue(c.hidden()); c.start()
        assertEquals(t0, c.queue().single { (it.edit as? SyncEdit.PutNovel)?.category != null }.hlc.wallMillis)
        c.sync(); assertTrue(c.hidden())
    }

    @Test fun deletingPrivateElsewhereOrLocallyEndsTheWait() {
        val a = Device(); val shelf = a.category("Private", hidden = true)
        a.save(Book(1)); a.login(); val b = Device(); b.login()
        b.library.deleteCategory(b.shelf("Private")); b.sync()
        tick(); a.move(shelf); a.member(false); a.sync(); a.member(true); a.sync()
        assertNull(a.book().categoryId)
        fresh()
        val d = Device()
        account.insert(privateShelf()); account.insert(record(d.key(1), false)); d.login()
        d.library.deleteCategory(d.shelf("Private"))
        account.insert(record(d.key(1), true))
        runBlocking { d.engine.fetch() }
        assertTrue(d.book().favorite); assertNull(d.book().categoryId)
        assertEquals(0L, d.long("SELECT COUNT(*) FROM settings WHERE name GLOB 'book_waiting:*'"))
    }

    @Test fun signedOutRemovalKeepsLocalHidingEvenIfAnOpenMoveArrivedElsewhere() {
        val a = Device(); a.save(Book(1, category = a.category("Private", hidden = true))); a.login()
        val b = Device(); b.login(); tick(); a.logout()
        b.move(null); b.sync(); a.member(false); tick(); a.login(); b.sync()
        assertTrue(a.hidden()); assertTrue(b.hidden()); assertTrue(a.book().favorite)
    }

    @Test fun addingAnUnsentCachedBookUsesTheUndatedOpenStamp() {
        val d = Device(); d.login()
        d.save(Book(1, favorite = false, category = d.category("Open"))); d.member(true)
        val entry = d.queue().single { (it.edit as? SyncEdit.PutNovel)?.category != null }
        assertEquals(t0, entry.hlc.wallMillis)
        d.sync(); assertEquals(d.shelf("Open"), d.book().categoryId)
    }

    @Test fun lockedBulkUndoRechecksTheEntireSelectionAfterTheMissingPage() {
        val d = Device()
        val keys = listOf(d.save(Book(2)), d.save(Book(1)))
        d.login(); d.library.removeFromLibrary(keys); d.sync()
        d.pauseAfterBook(member = false)
        val undo = CompletableFuture.runAsync {
            d.library.restoreToLibrary(keys) { check(keys.none(d.library::requiresUnlock)) }
        }
        assertThrows(java.util.concurrent.TimeoutException::class.java) { undo.get(100, TimeUnit.MILLISECONDS) }
        d.sync()
        assertThrows(java.util.concurrent.ExecutionException::class.java) { undo.get(5, TimeUnit.SECONDS) }
        assertTrue(d.library.saved().isEmpty())
        d.library.restoreToLibrary(keys)
        val state = ReaderState(library = d.library.saved()).hideShelves(d.library.hiddenBookKeys(), d.library.hiddenCategoryIds())
        assertEquals(listOf(d.key(2)), state.library.map { it.key })
    }
}
