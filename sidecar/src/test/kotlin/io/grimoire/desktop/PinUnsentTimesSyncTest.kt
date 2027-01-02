package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadingCompletionInput
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenPin
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Regression tests ensuring that setting, changing, removing, upgrading, or reconciling a hidden-category PIN
 * (and sibling direct-queue writes such as extension sync actions and direct chapter marks) never advance the
 * shared HLC clock ahead of uncollected local openings, read/unread marks, or reading places.
 */
class PinUnsentTimesSyncTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private var now = System.currentTimeMillis()
    private val clock = SyncClock.wallOnly { now }
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private fun novelKey(n: Int = 1) = NovelKey(LibraryRows.SOURCE, "/n/$n")
    private fun novelId(key: NovelKey) = SyncIds.novelId(ImportedBookIdentity.wireSource(key)!!, key.url)
    private fun chapterId(key: NovelKey, url: String) = SyncIds.chapterId(novelId(key), url)

    private inner class Peer(
        val service: FakeSyncService,
        val account: String = "owner",
    ) {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        val rows = LibraryRows(library)
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror(Random(++seed), clock = clock)
        val store = SqlSyncStore(database, mirror)
        val engine = SyncEngine(account, syncDevice("1.0"), store, service.remote, clock = clock, random = Random(++seed))
        val lock = HiddenShelfLock(library, clock = clock, random = Random(++seed))
        private var prepared = false

        fun sync() = runBlocking {
            if (!prepared) {
                database.transaction { mirror.install(it) }
                prepared = true
            }
            engine.sync().also { assertEquals(0, it.rejected) }
        }

        fun syncAndReconcile() {
            sync()
            runBlocking { lock.reconcile() }
        }

        fun saveNovel(key: NovelKey = novelKey(), chapters: IntRange = 1..5) {
            val list = chapters.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            library.remember(key, Novel(key.url, "Novel", Language.EN, initialized = true), list)
            library.favorite(key, true)
            library.setHistoryRecording(true)
        }

        fun open(chapter: Int, key: NovelKey = novelKey(), at: Long = now) {
            library.recordOpenedChapter(
                DesktopOpenedChapter(ChapterKey(key, "/c/$chapter"), "Novel", "Chapter $chapter", knownRead = false),
                at,
            )
        }

        fun finishInReader(chapter: Int, key: NovelKey = novelKey(), at: Long = now) {
            val ck = ChapterKey(key, "/c/$chapter")
            val obs = checkNotNull(library.readObserved(ck).observation)
            assertTrue(library.completeIfCurrent(ReadingCompletionInput.MarkRead(ck, at), obs))
        }

        fun scroll(chapter: Int, fraction: Double, key: NovelKey = novelKey()) {
            library.position(
                ChapterKey(key, "/c/$chapter"),
                paragraph = 0,
                offset = 0,
                portable = PortableChapterProgress(fraction, 1, 0),
            )
            library.flush()
        }

        fun outbox(): List<io.grimoire.reading.sync.QueuedEdit> = runBlocking {
            store.transaction { queued(0, 100) }
        }

        fun continueUrl(key: NovelKey = novelKey()): String? =
            library.book(key)?.continueChapter()?.url
    }

    @Test fun firstPinAndHiddenCategoryPreserveOlderUnsentOpeningOverNewerRemoteOpening() {
        now = System.currentTimeMillis()
        val service = FakeSyncService { now }
        val desktop = Peer(service)
        val phone = Peer(service)
        val key = novelKey()

        // 1. Both devices signed in and in step on a 5-chapter novel.
        desktop.saveNovel(key, 1..5)
        phone.saveNovel(key, 1..5)
        desktop.open(5, key, at = now)
        desktop.scroll(5, 0.75, key)
        desktop.syncAndReconcile()
        phone.syncAndReconcile()
        assertEquals("/c/5", desktop.continueUrl(key))
        assertEquals("/c/5", phone.continueUrl(key))

        // 2. Desktop opens chapter 3 at T1 (real wall time, recorded in sync_changes) and has not synced yet.
        val t1 = System.currentTimeMillis()
        now = t1
        desktop.open(3, key, at = t1)

        // 3. Phone opens chapter 5 later at T2 and syncs.
        val t2 = t1 + 5_000L
        now = t2
        val novel = novelId(key)
        val ch5 = chapterId(key, "/c/5")
        val phoneResume = runBlocking {
            phone.engine.queue(SyncEdit.PutResume(novel, ch5, chapterTitle = "Chapter 5", chapterNumber = 5.0, knownRead = false))
        }
        assertNotNull(phoneResume)
        phone.scroll(5, 0.70, key)
        phone.syncAndReconcile()
        assertEquals(phoneResume!!.hlc, (service.record(RecordRef(RecordKind.RESUME, novel)) as SyncRecord.Resume).hlc)

        // 4. Desktop sets up hidden categories for the first time (new PIN + hidden category + move book) at T3 before syncing.
        val t3 = t1 + 10_000L
        now = t3
        runBlocking { desktop.lock.create("2468") }
        val hiddenId = desktop.library.createCategory("Private").last().id
        desktop.library.setCategoryHidden(hiddenId, true)
        desktop.library.updateBooksCategory(listOf(key), hiddenId)

        // 5. Desktop syncs, then Phone syncs.
        desktop.syncAndReconcile()
        phone.syncAndReconcile()

        // Expected: Continue names chapter 5 on BOTH devices, and the service's Resume is still Phone's ch5!
        val serviceResume = service.record(RecordRef(RecordKind.RESUME, novel)) as SyncRecord.Resume
        assertEquals(ch5, serviceResume.chapterId)
        assertEquals(phoneResume.hlc, serviceResume.hlc)
        assertEquals("/c/5", desktop.continueUrl(key))
        assertEquals("/c/5", phone.continueUrl(key))
        // And the new PIN and hidden category synced cleanly.
        assertNotNull(service.lock)
        assertTrue(service.lock!!.enabled)
        assertTrue(runBlocking { phone.lock.verify("2468") })
        assertTrue(desktop.library.categories().single { it.id == hiddenId }.isHidden)
        assertEquals(hiddenId, desktop.library.book(key)!!.categoryId)
    }

    @Test fun firstPinPreservesOlderUnsentReadMarkOverNewerRemoteMark() {
        now = System.currentTimeMillis()
        val service = FakeSyncService { now }
        val desktop = Peer(service)
        val phone = Peer(service)
        val key = novelKey()

        desktop.saveNovel(key, 1..5)
        phone.saveNovel(key, 1..5)
        desktop.syncAndReconcile()
        phone.syncAndReconcile()

        // Desktop finishes chapter 1 in the reader at T1 (unsent in sync_changes) and marks chapter 2 read via markChapters (non-chapterMarks service -> sync_changes).
        val t1 = System.currentTimeMillis()
        now = t1
        desktop.finishInReader(1, key, at = t1)
        desktop.library.markChapters(listOf(ChapterKey(key, "/c/2")), read = true, now = t1)

        // Phone marks both chapters unread LATER at T2 and syncs.
        val t2 = t1 + 5_000L
        now = t2
        val novel = novelId(key)
        for (c in listOf(1, 2)) {
            val url = "/c/$c"
            val cid = chapterId(key, url)
            runBlocking {
                phone.engine.queue(
                    SyncEdit.PutChapterState(cid, novel, url, read = ReadIntent(false, ReadCause.EXPLICIT)),
                )
            }
        }
        phone.syncAndReconcile()

        // Desktop sets first PIN and moves book to a hidden category at T3 before syncing.
        val t3 = t1 + 10_000L
        now = t3
        runBlocking { desktop.lock.create("2468") }
        val hiddenId = desktop.library.createCategory("Private").last().id
        desktop.library.setCategoryHidden(hiddenId, true)
        desktop.library.updateBooksCategory(listOf(key), hiddenId)

        desktop.syncAndReconcile()
        phone.syncAndReconcile()

        // Phone's newer T2 unread marks must win over Desktop's older T1 read marks on BOTH devices.
        for (c in listOf(1, 2)) {
            val record = service.record(RecordRef(RecordKind.CHAPTER_STATE, chapterId(key, "/c/$c"))) as SyncRecord.ChapterState
            assertFalse("Service chapter $c should stay unread", record.read)
            assertFalse("Desktop chapter $c should be unread", "/c/$c" in desktop.library.book(key)!!.readChapters)
            assertFalse("Phone chapter $c should be unread", "/c/$c" in phone.library.book(key)!!.readChapters)
        }
    }

    @Test fun firstPinPreservesOlderUnsentReadingPlaceOverNewerRemotePlace() {
        for ((desktopFrac, phoneFrac) in listOf(0.40 to 0.75, 0.75 to 0.40)) {
            now = System.currentTimeMillis()
            val service = FakeSyncService { now }
            val desktop = Peer(service)
            val phone = Peer(service)
            val key = novelKey()

            desktop.saveNovel(key, 1..5)
            phone.saveNovel(key, 1..5)
            desktop.syncAndReconcile()
            phone.syncAndReconcile()

            // Desktop scrolls chapter 2 at T1 (unsent in sync_changes).
            val t1 = System.currentTimeMillis()
            now = t1
            desktop.scroll(2, desktopFrac, key)

            // Phone scrolls chapter 2 LATER at T2 and syncs.
            val t2 = t1 + 5_000L
            now = t2
            val novel = novelId(key)
            val cid = chapterId(key, "/c/2")
            runBlocking {
                phone.engine.queue(
                    SyncEdit.PutChapterState(cid, novel, "/c/2", progress = ChapterProgress(phoneFrac)),
                )
            }
            phone.syncAndReconcile()

            // Desktop sets first PIN + hidden category at T3 before syncing.
            val t3 = t1 + 10_000L
            now = t3
            runBlocking { desktop.lock.create("2468") }
            val hiddenId = desktop.library.createCategory("Private").last().id
            desktop.library.setCategoryHidden(hiddenId, true)
            desktop.library.updateBooksCategory(listOf(key), hiddenId)

            desktop.syncAndReconcile()
            phone.syncAndReconcile()

            // Phone's newer T2 place must win over Desktop's older T1 place on BOTH devices.
            val record = service.record(RecordRef(RecordKind.CHAPTER_STATE, cid)) as SyncRecord.ChapterState
            assertEquals("Service progress ($desktopFrac vs $phoneFrac)", phoneFrac, record.progress!!.fraction, 1e-6)
            assertEquals("Desktop progress ($desktopFrac vs $phoneFrac)", phoneFrac, desktop.library.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)
            assertEquals("Phone progress ($desktopFrac vs $phoneFrac)", phoneFrac, phone.library.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)
        }
    }

    @Test fun bookChangesAndPinOperationsKeepPendingTimesOfOpeningsMarksAndPlaces() {
        val changes = listOf(
            "category",
            "hidden",
            "rating",
            "title",
            "remove and add",
            "first PIN",
            "change PIN",
            "remove PIN",
            "upgrade legacy PIN",
            "reconcile local PIN",
        )
        for (change in changes) {
            now = System.currentTimeMillis()
            val service = FakeSyncService { now }
            val desktop = Peer(service)
            val key = novelKey()
            desktop.saveNovel(key, 1..5)
            when (change) {
                "change PIN", "remove PIN" -> {
                    desktop.syncAndReconcile()
                    runBlocking { desktop.lock.create("1111") }
                    desktop.syncAndReconcile()
                    desktop.syncAndReconcile()
                }
                "upgrade legacy PIN" -> {
                    desktop.library.storeLegacyHiddenShelfPin("123456")
                    desktop.syncAndReconcile()
                }
                "reconcile local PIN" -> {
                    desktop.syncAndReconcile()
                    // Write a local synced PIN without queueing it yet, as if reconcile() will send it.
                    val hash = HiddenPin.create("2468", Random(++seed))
                    desktop.library.extensionWrite { db ->
                        db.execute(
                            "INSERT OR REPLACE INTO settings(name,value) VALUES(?,?)",
                            HiddenShelfLock.PIN, LocalPin.encode(hash),
                        )
                    }
                }
                else -> desktop.syncAndReconcile()
            }

            // Record older unsent opening, read mark, and reading place at T1 (real wall time).
            val t1 = System.currentTimeMillis()
            now = t1
            desktop.open(3, key, at = t1)
            desktop.finishInReader(1, key, at = t1)
            desktop.scroll(2, 0.40, key)
            val maxNoteAt = checkNotNull(desktop.rows.long("SELECT MAX(at) FROM sync_changes"))

            // Advance clock well past T1, then apply the change before syncing.
            val tLater = maxNoteAt + 10_000L
            now = tLater
            when (change) {
                "category", "hidden" -> {
                    val id = desktop.library.createCategory("Shelf").last().id
                    if (change == "hidden") desktop.library.setCategoryHidden(id, true)
                    desktop.library.updateBooksCategory(listOf(key), id)
                }
                "rating" -> desktop.library.updateBookMetadata(key) { it.copy(userRating = 8) }
                "title" -> desktop.library.updateBookMetadata(key) { it.copy(overrides = it.overrides.copy(title = "New title")) }
                "remove and add" -> {
                    desktop.library.favorite(key, false)
                    desktop.library.favorite(key, true)
                }
                "first PIN" -> runBlocking { desktop.lock.create("2468") }
                "change PIN" -> runBlocking { desktop.lock.change("2468") }
                "remove PIN" -> runBlocking { desktop.lock.remove() }
                "upgrade legacy PIN" -> assertTrue(runBlocking { desktop.lock.verify("123456") })
                "reconcile local PIN" -> assertFalse(runBlocking { desktop.lock.reconcile() })
            }

            val entries = desktop.outbox()
            val times = entries.mapNotNull { entry ->
                when (val edit = entry.edit) {
                    is SyncEdit.PutResume -> "opening" to entry.hlc.wallMillis
                    is SyncEdit.PutChapterState -> when {
                        edit.read != null -> "mark" to entry.hlc.wallMillis
                        edit.progress != null -> "place" to entry.hlc.wallMillis
                        else -> null
                    }
                    else -> null
                }
            }.toMap()

            assertEquals("$change should keep all three pending reading edits", setOf("opening", "mark", "place"), times.keys)
            for ((kind, stampedAt) in times) {
                assertTrue(
                    "$change stamped pending $kind at $stampedAt instead of <= $maxNoteAt (tLater=$tLater)",
                    stampedAt <= maxNoteAt,
                )
            }
        }
    }

    @Test fun extensionSyncActionPreservesOlderUnsentReadingTimes() {
        for (editKind in listOf("repo add", "repo remove", "source install", "source uninstall")) {
            now = System.currentTimeMillis()
            val service = FakeSyncService { now }
            val desktop = Peer(service)
            val key = novelKey()
            desktop.saveNovel(key, 1..5)
            desktop.syncAndReconcile()
            // Mark extensions feature available on the sync state and bind DesktopExtensionSync.
            runBlocking {
                desktop.store.transaction {
                    val st = checkNotNull(state())
                    saveState(st.copy(features = st.features.copy(extensions = true)))
                }
            }
            val session = object : SyncSession {
                override val accountId = desktop.account
                override val endpoint = "https://sync.example.org"
                override suspend fun idToken(forceRefresh: Boolean) = "token"
            }
            val accounts = object : SyncAccounts {
                override val session = MutableStateFlow<SyncSession?>(session)
                override suspend fun end(accountId: String) { this.session.value = null }
            }
            val model = desktopReaderModel(desktop.library, HostRuntime.apiVersion, AtomicBoolean(true))
            try {
                val ext = DesktopExtensionSync(desktop.library, model, accounts, clock = clock)
                runBlocking { ext.bind(session, desktop.engine) }

                // Record older unsent opening, read mark, and reading place at T1.
                val t1 = System.currentTimeMillis()
                now = t1
                desktop.open(3, key, at = t1)
                desktop.finishInReader(1, key, at = t1)
                desktop.scroll(2, 0.40, key)
                val maxNoteAt = checkNotNull(desktop.rows.long("SELECT MAX(at) FROM sync_changes"))

                // Advance clock well past T1 and commit an extension sync action before syncing.
                val t3 = maxNoteAt + 10_000L
                now = t3
                val trust = RepositoryTrust("io.grimoire.test", "https://catalog.example.org/public/jar-index.json", "")
                val edit: CatalogEdit = when (editKind) {
                    "repo add" -> CatalogEdit.Repo(trust, "Example", add = true)
                    "repo remove" -> CatalogEdit.Repo(trust, "Example", add = false)
                    "source install" -> CatalogEdit.Source(
                        "io.grimoire.ext.demo", trust,
                        InstalledArtifact(
                            ExtensionMetadata("io.grimoire.ext.demo", "io.grimoire.ext.demo.DemoSource", 1, "1.0", 1, "1.6", emptyList()),
                            "Demo", "en", "00".repeat(32), null, null,
                        ),
                    )
                    else -> CatalogEdit.Source("io.grimoire.ext.demo", trust, install = null)
                }
                val action = ext.Action(1)
                action.commit(listOf(edit)) { }

                val times = desktop.outbox().mapNotNull { entry ->
                    when (val queuedEdit = entry.edit) {
                        is SyncEdit.PutResume -> "opening" to entry.hlc.wallMillis
                        is SyncEdit.PutChapterState -> when {
                            queuedEdit.read != null -> "mark" to entry.hlc.wallMillis
                            queuedEdit.progress != null -> "place" to entry.hlc.wallMillis
                            else -> null
                        }
                        else -> null
                    }
                }.toMap()

                assertEquals("$editKind should preserve all three pending reading edits", setOf("opening", "mark", "place"), times.keys)
                for ((kind, stampedAt) in times) {
                    assertTrue(
                        "$editKind stamped pending $kind at $stampedAt instead of <= $maxNoteAt (t3=$t3)",
                        stampedAt <= maxNoteAt,
                    )
                }
                runBlocking { ext.unbind(desktop.engine) }
            } finally {
                runBlocking { model.close() }
            }
        }
    }

    @Test fun directChapterMarkPreservesOlderUnsentReadingTimes() {
        now = System.currentTimeMillis()
        val service = FakeSyncService { now }
        val desktop = Peer(service)
        val phone = Peer(service)
        val key = novelKey()
        desktop.saveNovel(key, 1..5)
        phone.saveNovel(key, 1..5)
        desktop.syncAndReconcile()
        phone.syncAndReconcile()
        // Enable chapterMarks feature so LocalLibrary.markChapters writes directly via Connection.queueMarks.
        runBlocking {
            desktop.store.transaction {
                val st = checkNotNull(state())
                saveState(st.copy(features = st.features.copy(chapterMarks = true)))
            }
        }

        // Desktop records older unsent opening (ch3), reading place (ch2), and reader completion (ch4) at T1.
        val t1 = System.currentTimeMillis()
        now = t1
        desktop.open(3, key, at = t1)
        desktop.scroll(2, 0.40, key)
        desktop.finishInReader(4, key, at = t1)
        val maxNoteAt = checkNotNull(desktop.rows.long("SELECT MAX(at) FROM sync_changes"))

        // Phone opens ch5, scrolls ch2 to 0.75, and marks ch4 unread LATER at T2 and syncs.
        val t2 = maxNoteAt + 5_000L
        now = t2
        val novel = novelId(key)
        runBlocking {
            phone.engine.queue(SyncEdit.PutResume(novel, chapterId(key, "/c/5"), chapterTitle = "Chapter 5", chapterNumber = 5.0, knownRead = false))
            phone.engine.queue(SyncEdit.PutChapterState(chapterId(key, "/c/2"), novel, "/c/2", progress = ChapterProgress(0.75)))
            phone.engine.queue(SyncEdit.PutChapterState(chapterId(key, "/c/4"), novel, "/c/4", read = ReadIntent(false, ReadCause.EXPLICIT)))
        }
        phone.syncAndReconcile()

        // Advance clock to T3 and explicitly mark a different chapter (ch1) as read via direct queueMarks.
        val t3 = maxNoteAt + 10_000L
        now = t3
        desktop.library.markChapters(listOf(ChapterKey(key, "/c/1")), read = true, now = t3)

        val entries = desktop.outbox()
        val openingAt = entries.firstOrNull { it.edit is SyncEdit.PutResume }?.hlc?.wallMillis
        val placeAt = entries.firstOrNull { (it.edit as? SyncEdit.PutChapterState)?.let { e -> e.chapterUrl == "/c/2" && e.progress != null } == true }?.hlc?.wallMillis
        val finishAt = entries.firstOrNull { (it.edit as? SyncEdit.PutChapterState)?.let { e -> e.chapterUrl == "/c/4" && e.read != null } == true }?.hlc?.wallMillis
        val explicitMarkAt = entries.firstOrNull { (it.edit as? SyncEdit.PutChapterState)?.let { e -> e.chapterUrl == "/c/1" && e.read != null } == true }?.hlc?.wallMillis

        assertNotNull("opening should be queued", openingAt)
        assertNotNull("place should be queued", placeAt)
        assertNotNull("finish mark should be queued", finishAt)
        assertNotNull("explicit mark should be queued", explicitMarkAt)
        assertTrue("opening stamped at $openingAt instead of <= $maxNoteAt (t3=$t3)", openingAt!! <= maxNoteAt)
        assertTrue("place stamped at $placeAt instead of <= $maxNoteAt (t3=$t3)", placeAt!! <= maxNoteAt)
        assertTrue("finish mark stamped at $finishAt instead of <= $maxNoteAt (t3=$t3)", finishAt!! <= maxNoteAt)
        assertTrue("explicit mark should keep its own later time ($explicitMarkAt >= $t3)", explicitMarkAt!! >= t3)

        // Sync both peers: Phone's newer T2 opening (ch5), reading place (0.75), and unread mark (ch4) must all win!
        desktop.syncAndReconcile()
        phone.syncAndReconcile()
        assertEquals("/c/5", desktop.continueUrl(key))
        assertEquals("/c/5", phone.continueUrl(key))
        assertEquals(0.75, desktop.library.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)
        assertEquals(0.75, phone.library.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)
        assertFalse("/c/4" in desktop.library.book(key)!!.readChapters)
        assertFalse("/c/4" in phone.library.book(key)!!.readChapters)
        assertTrue("/c/1" in desktop.library.book(key)!!.readChapters)
        assertTrue("/c/1" in phone.library.book(key)!!.readChapters)
    }

    @Test fun reAddingBookBeforePinStillFollowsAccountPlaceAfterPull() {
        now = System.currentTimeMillis()
        val service = FakeSyncService { now }
        val desktop = Peer(service)
        val phone = Peer(service)
        val key = novelKey()
        val novel = novelId(key)

        desktop.saveNovel(key, 1..5)
        phone.saveNovel(key, 1..5)
        desktop.open(1, key, at = now)
        desktop.syncAndReconcile()
        phone.syncAndReconcile()

        // Desktop removes the book and syncs while Phone later opens chapter 5.
        now += 1_000L
        desktop.library.favorite(key, false)
        desktop.syncAndReconcile()

        now += 2_000L
        runBlocking {
            phone.engine.queue(SyncEdit.PutResume(novel, chapterId(key, "/c/5"), chapterTitle = "Chapter 5", chapterNumber = 5.0, knownRead = false))
        }
        phone.syncAndReconcile()

        // Desktop re-adds the book (Undo) and sets its first PIN before the next sync.
        now += 2_000L
        desktop.library.favorite(key, true)
        runBlocking { desktop.lock.create("2468") }

        // The pending follow survived the auxiliary mirror collection in Pending.
        val pending = runBlocking { desktop.database.transaction { Pending.all(it) } }
        assertTrue("Re-added book should remain in Pending for followAccount", novel in pending)

        // At the next complete pull on Desktop's long-lived mirror, Continue follows the account's chapter 5.
        desktop.syncAndReconcile()
        assertEquals("/c/5", desktop.continueUrl(key))
    }

    @Test fun pinCollectionNotifiesWhenMirrorWritesToLibrary() {
        now = System.currentTimeMillis()
        val service = FakeSyncService { now }
        val desktop = Peer(service)
        val phone = Peer(service)
        val key = novelKey()

        // Desktop initially lists only chapters 1..2; Phone lists 1..5 and marks chapter 3 read.
        desktop.saveNovel(key, 1..2)
        phone.saveNovel(key, 1..5)
        desktop.syncAndReconcile()
        phone.syncAndReconcile()

        now += 1_000L
        phone.finishInReader(3, key, at = now)
        phone.syncAndReconcile()
        desktop.syncAndReconcile()
        assertFalse("/c/3" in desktop.library.book(key)!!.readChapters)

        // Desktop refreshes its chapter list to include chapter 3, leaving a CHAPTERS note in sync_changes.
        now += 1_000L
        val refreshed = (1..5).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        desktop.library.remember(key, Novel(key.url, "Novel", Language.EN, initialized = true), refreshed)

        var published = 0
        desktop.lock.onLibraryWritten = { published++ }
        runBlocking { desktop.lock.create("2468") }

        assertTrue("/c/3" in desktop.library.book(key)!!.readChapters)
        assertEquals("Auxiliary PIN collection must notify the UI when the mirror writes to the library", 1, published)
    }

    @Test fun bulkMarkUnreadAfterChapterRefreshDoesNotLeaveNewlyListedChapterRead() {
        now = System.currentTimeMillis()
        val service = FakeSyncService { now }
        val desktop = Peer(service)
        val phone = Peer(service)
        val bookA = novelKey(1)
        val bookB = novelKey(2)

        // Book A is listed in full on both devices; Book B initially lists 1..2 on Desktop and 1..5 on Phone.
        desktop.saveNovel(bookA, 1..2)
        phone.saveNovel(bookA, 1..2)
        desktop.saveNovel(bookB, 1..2)
        phone.saveNovel(bookB, 1..5)
        desktop.syncAndReconcile()
        phone.syncAndReconcile()

        now += 1_000L
        phone.finishInReader(1, bookA, at = now)
        phone.finishInReader(1, bookB, at = now)
        phone.finishInReader(3, bookB, at = now)
        phone.syncAndReconcile()
        desktop.syncAndReconcile()
        assertEquals(setOf("/c/1"), desktop.library.book(bookA)!!.readChapters)
        assertEquals(setOf("/c/1"), desktop.library.book(bookB)!!.readChapters)

        // Enable chapterMarks so markChapters goes through Connection.queueMarks.
        runBlocking {
            desktop.store.transaction {
                val st = checkNotNull(state())
                saveState(st.copy(features = st.features.copy(chapterMarks = true)))
            }
        }

        // Desktop refreshes Book B's chapter list to 1..5, leaving an uncollected CHAPTERS note. Chapter 3 looks unread locally.
        now += 1_000L
        val refreshed = (1..5).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        desktop.library.remember(bookB, Novel(bookB.url, "Novel", Language.EN, initialized = true), refreshed)
        assertFalse("/c/3" in desktop.library.book(bookB)!!.readChapters)

        // User bulk-marks Book A and Book B unread together: Book A's queueMarks call drains sync_changes (writing Book B's ch3),
        // then Book B's queueMarks call runs with sync_changes already empty.
        now += 1_000L
        val asked = (1..2).map { ChapterKey(bookA, "/c/$it") } + (1..5).map { ChapterKey(bookB, "/c/$it") }
        val changedOnly = listOf(ChapterKey(bookA, "/c/1"), ChapterKey(bookB, "/c/1"))
        var mirrorWritten = false
        desktop.library.markChapters(changedOnly, read = false, now = now, asked = asked, onMirrorWritten = { mirrorWritten = true })

        assertTrue("Mirror collection should have reported its write", mirrorWritten)
        assertFalse("Newly listed chapter 3 on Book B must end up unread locally after bulk mark unread", "/c/3" in desktop.library.book(bookB)!!.readChapters)
        assertTrue("Book A should be unread locally", desktop.library.book(bookA)!!.readChapters.isEmpty())
        assertTrue("Book B should be unread locally", desktop.library.book(bookB)!!.readChapters.isEmpty())
        val queuedCh3 = desktop.outbox().firstOrNull {
            (it.edit as? SyncEdit.PutChapterState)?.let { e -> e.novelId == novelId(bookB) && e.chapterUrl == "/c/3" } == true
        }
        assertNotNull("Book B chapter 3 unread mark should be queued", queuedCh3)
        assertEquals(false, (queuedCh3!!.edit as SyncEdit.PutChapterState).read?.read)
        assertNull("Book B chapter 3 was changed by mirror collection before queuing, so it must not be masked as unchanged", queuedCh3.unchangedIndices)
    }
}
