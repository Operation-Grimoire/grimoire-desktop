package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.shownPercent
import io.grimoire.reading.place.storedPlace
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeSocket
import io.grimoire.reading.sync.NudgeTiming
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncNudgeClient
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.WsTicket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end verification of `reading-core 0.8.0` adoption on Desktop:
 * - Sync helpers (`SyncReport.unsent`, `SyncEngine.hasPending()`, `SyncNudgeClient.networkReturned()`),
 * - Item A: `Continue` after two devices read apart (`SyncMirror.pulled`, `ResumeRule.resolve`,
 *   local-only `PutResume.knownRead`, own-older-resume guard, `sourceName` preservation & piggybacking),
 * - Item B: `"You finished this chapter on another device"` offer via `ContinueRule.afterFinishedElsewhere`
 *   (`"Next chapter"` only for `current + 1`, else `"Continue"`, re-evaluated fresh on accept),
 * - Item C: unread-at-`1.0` rules (`effectivePlace`, `storedPlace`, `shownPercent`, stale checkpoint/position
 *   suppression, open-and-leave safety with zero sync writes, stale offer removal),
 * - Item D spoken/shown gating & EPUB 0.8.0 helpers (`lettersBefore`, `continuationTitle`, 4-arg `chapterTitle`,
 *   in-place upgrade from `reading-core-0.7` to `reading-core-0.8`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReadingCore080AdoptionTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private fun newLibrary(): LocalLibrary = LocalLibrary(temp.newFolder().toPath()).also { opened += it }

    private fun novelId(key: NovelKey) = SyncIds.novelId(key.sourceId, key.url)

    private fun chapterId(key: NovelKey, url: String) = SyncIds.chapterId(novelId(key), url)

    private fun ZipOutputStream.entry(name: String, body: String) {
        putNextEntry(ZipEntry(name))
        write(body.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private inner class Peer(
        val service: FakeSyncService,
        val now: AtomicLong = AtomicLong(1_700_000_000_000L),
        sourceName: (Long) -> String? = { null },
    ) {
        val library = newLibrary()
        val db = DesktopSyncDatabase(library)
        val clock = SyncClock.wallOnly { now.get() }
        val mirror = DesktopLibraryMirror(Random(++seed), clock = clock, sourceName = sourceName)
        val store = SqlSyncStore(db, mirror)
        val engine = SyncEngine("owner", syncDevice("1.0"), store, service.remote, clock = clock, random = Random(++seed))
        private var installed = false

        fun install() = runBlocking {
            if (!installed) {
                db.transaction { mirror.install(it) }
                installed = true
            }
        }

        fun sync(): SyncReport = runBlocking {
            install()
            engine.sync().also { assertEquals(0, it.rejected) }
        }

        fun hasPending(): Boolean = runBlocking { engine.hasPending() }

        fun saveNovel(key: NovelKey, range: IntRange, pagesPerChapter: Int = 8) {
            library.setHistoryRecording(true)
            val chapters = range.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            library.remember(key, Novel(key.url, "Story ${key.url}", Language.EN, initialized = true), chapters)
            library.favorite(key, true)
            for (n in range) {
                val ck = ChapterKey(key, "/c/$n")
                val pages = (0 until pagesPerChapter).map {
                    NovelPage(it, PageContent.Text("Paragraph $it of chapter $n with enough words to fill lines."))
                }
                val payload = encodeChapterContent(pages)
                library.commit(checkNotNull(library.claim(ck) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
            }
        }

        fun open(key: NovelKey, n: Int, at: Long = now.get(), knownRead: Boolean? = null) {
            val ck = ChapterKey(key, "/c/$n")
            val readBefore = knownRead ?: (ck.url in library.book(key)!!.readChapters)
            library.recordOpenedChapter(DesktopOpenedChapter(ck, "Story ${key.url}", "Chapter $n", knownRead = readBefore), at)
            library.selectResumeChapter(ck)
            library.updateBookMetadata(key) { it.copy(lastReadAt = at, resumeOpenedAt = at) }
            // Keep trigger timestamps aligned with the test's synthetic clock `at`.
            library.extensionWrite { db ->
                db.execute(
                    "UPDATE sync_changes SET at = ? WHERE kind = 'resume' AND source_id = ? AND novel_url = ? AND chapter_url = ?",
                    at, key.sourceId, key.url, ck.url,
                )
            }
        }

        fun scroll(key: NovelKey, n: Int, fraction: Double) {
            val ck = ChapterKey(key, "/c/$n")
            library.position(
                ck,
                paragraph = (fraction * 7).toInt().coerceIn(0, 7),
                offset = 0,
                portable = PortableChapterProgress(fraction, (fraction * 7).toInt(), 0),
                recording = true,
                forceSync = true,
            )
            library.flush()
        }

        fun markRead(key: NovelKey, vararg chapters: Int, read: Boolean = true, at: Long = now.get()) {
            library.markChapters(chapters.map { ChapterKey(key, "/c/$it") }, read = read, now = at)
        }

        fun deviceId(): String = runBlocking { store.transaction { state()?.deviceId } }!!
    }

    // ---- 1. Sync 0.8.0 helpers ----

    @Test fun syncEngineHasPendingAndDesktopSyncClientUnsentTrackQueuedEdits() = runBlocking {
        val service = FakeSyncService()
        val peer = Peer(service)
        val key = NovelKey(LibraryRows.SOURCE, "/n/pending")
        peer.saveNovel(key, 1..2)
        peer.sync()
        assertFalse(peer.hasPending())

        // Make a local change and collect into the outbox without pushing.
        peer.markRead(key, 1, read = true)
        peer.store.transaction { queued(0, 100) }
        assertTrue("SyncEngine.hasPending() must be true while an edit waits in the outbox", peer.hasPending())

        // DesktopSyncClient.unsent() delegates to SyncEngine.hasPending() on the same database.
        val session = object : SyncSession {
            override val accountId = "owner"
            override val endpoint = "https://sync.test"
            override suspend fun idToken(forceRefresh: Boolean) = "tok"
        }
        DesktopSyncClient(peer.library, session, syncDevice("1.0"), online = { true }).use { client ->
            assertTrue("DesktopSyncClient.unsent() must reflect SyncEngine.hasPending()", client.unsent())
        }

        // Pushing clears the outbox.
        peer.sync()
        assertFalse(peer.hasPending())
        DesktopSyncClient(peer.library, session, syncDevice("1.0"), online = { true }).use { client ->
            assertFalse(client.unsent())
        }
    }

    @Test fun schedulerPromotesFetchToSyncWhenReportUnsentAndNotServerHeld() = runTest {
        val session = MutableStateFlow<SyncSession?>(object : SyncSession {
            override val accountId = "acct"
            override val endpoint = "https://sync.test"
            override suspend fun idToken(forceRefresh: Boolean) = "tok"
        })
        val online = MutableStateFlow(true)
        val writes = MutableStateFlow(0L)
        val calls = ArrayList<String>()
        var pending = false
        var fetchReturnsUnsent = false
        var heldFor: Long? = null

        val accounts = object : SyncAccounts {
            override val session = session
            override suspend fun end(accountId: String) = Unit
            override suspend fun locate() = Unit
        }
        val scheduler = SyncScheduler(
            accounts,
            connect = {
                object : SyncClient {
                    override suspend fun sync(): SyncReport {
                        calls += "sync"
                        pending = false
                        fetchReturnsUnsent = false
                        return SyncReport(pushed = 1, unsent = false)
                    }
                    override suspend fun fetch(): SyncReport {
                        calls += "fetch"
                        return SyncReport(pulled = 1, unsent = pending || fetchReturnsUnsent)
                    }
                    override suspend fun unsent() = pending
                    override fun sendingHeldFor() = heldFor
                    override fun close() = Unit
                }
            },
            online = online,
            writes = writes,
            waiting = { null },
            publish = {},
            deleting = {},
            clock = { testScheduler.currentTime },
            wallClock = { testScheduler.currentTime },
        )

        val job = launch { scheduler.run() }
        runCurrent()
        assertEquals(listOf("sync"), calls)
        val initialSyncedAt = (scheduler.status.value as SyncStatus.Synced).syncedAt
        assertNotNull(initialSyncedAt)

        // Case 1a: fetch reports unsent=true (e.g. write appeared during fetch) and sending is NOT held -> promoted to sync()!
        calls.clear()
        pending = false
        fetchReturnsUnsent = true
        advanceTimeBy(10_000)
        scheduler.nudged()
        runCurrent()
        assertEquals(listOf("fetch", "sync"), calls)
        val promoted = scheduler.status.value as SyncStatus.Synced
        assertFalse(promoted.report.unsent)
        assertNotNull("Last synced advances once promoted sync drains unsent edits", promoted.syncedAt)
        assertTrue(promoted.syncedAt!! > initialSyncedAt!!)

        // Case 1b: unsent() is already true before a nudge -> skips pull-only fetch and runs full sync() directly.
        calls.clear()
        pending = true
        advanceTimeBy(10_000)
        scheduler.nudged()
        runCurrent()
        assertEquals(listOf("sync"), calls)
        val afterDirect = scheduler.status.value as SyncStatus.Synced
        assertFalse(afterDirect.report.unsent)

        // Case 2: server puts a send-hold (sendingHeldFor > 0) during sync -> next nudge stays on fetch(), Last synced NOT stamped.
        calls.clear()
        pending = true
        heldFor = 30_000L
        advanceTimeBy(10_000)
        scheduler.syncNow()
        runCurrent()
        assertEquals(listOf("sync"), calls)
        val beforeHeldAt = (scheduler.status.value as SyncStatus.Synced).syncedAt

        calls.clear()
        pending = true
        advanceTimeBy(5_000)
        scheduler.nudged()
        runCurrent()
        assertEquals(listOf("fetch"), calls)
        val heldStatus = scheduler.status.value as SyncStatus.Synced
        assertTrue(heldStatus.report.unsent)
        assertEquals("Last synced must not advance while unsent edits remain", beforeHeldAt, heldStatus.syncedAt)
        assertNotNull(heldStatus.sendsInMillis)

        job.cancelAndJoin()
    }

    @Test fun schedulerNetworkReturnedWakesBackoffImmediatelyAndNudgeClientRenewsSocket() = runTest {
        val session = MutableStateFlow<SyncSession?>(object : SyncSession {
            override val accountId = "acct"
            override val endpoint = "https://sync.test"
            override suspend fun idToken(forceRefresh: Boolean) = "tok"
        })
        val online = MutableStateFlow(true)
        val writes = MutableStateFlow(0L)
        val attempts = AtomicInteger(0)
        var shouldFail = true

        val accounts = object : SyncAccounts {
            override val session = session
            override suspend fun end(accountId: String) = Unit
            override suspend fun locate() = Unit
        }
        val scheduler = SyncScheduler(
            accounts,
            connect = {
                object : SyncClient {
                    override suspend fun sync(): SyncReport {
                        attempts.incrementAndGet()
                        if (shouldFail) throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "offline blip")
                        return SyncReport(pulled = 1)
                    }
                    override suspend fun unsent() = false
                    override fun close() = Unit
                }
            },
            online = online,
            writes = writes,
            waiting = { null },
            publish = {},
            deleting = {},
            clock = { testScheduler.currentTime },
            wallClock = { testScheduler.currentTime },
        )

        val job = launch { scheduler.run() }
        runCurrent()
        assertEquals(1, attempts.get())
        assertTrue(scheduler.status.value is SyncStatus.Failed)

        // Without waiting for the full 15s backoff, networkReturned() triggers an immediate retry.
        shouldFail = false
        advanceTimeBy(1_000)
        scheduler.networkReturned()
        runCurrent()
        assertEquals(2, attempts.get())
        assertTrue(scheduler.status.value is SyncStatus.Synced)
        job.cancelAndJoin()

        // SyncNudgeClient.networkReturned() resets failure backoff and renews a live zombie socket.
        val connects = AtomicInteger(0)
        val closed = AtomicInteger(0)
        val connector = NudgeConnector { _ ->
            val n = connects.incrementAndGet()
            if (n == 1) throw IOException("initial network drop")
            val events = Channel<String>(Channel.UNLIMITED)
            object : NudgeSocket {
                override val incoming = events
                override fun send(text: String) = true
                override fun close() {
                    closed.incrementAndGet()
                    events.close()
                }
            }
        }
        val tickets = AtomicInteger(0)
        val nudgeClient = SyncNudgeClient(
            ticket = { WsTicket(null, "t${tickets.incrementAndGet()}", null) },
            wsUrl = "wss://ws.example.org",
            connector = connector,
            cursorSeq = { 0L },
            pull = {},
            timing = NudgeTiming(backoffBase = 30_000L, backoffMax = 60_000L, pingInterval = 120_000L),
            random = Random(1),
        )
        val nudgeJob = launch { nudgeClient.run() }
        runCurrent()
        assertEquals(1, connects.get()) // failed first attempt, now waiting 30s backoff
        advanceTimeBy(1_000)
        nudgeClient.networkReturned() // wakes immediately -> connects attempt #2!
        runCurrent()
        assertEquals(2, connects.get())
        // Renews a live zombie socket on networkReturned() -> closes socket #2, opens socket #3.
        nudgeClient.networkReturned()
        runCurrent()
        assertEquals(1, closed.get())
        assertEquals(3, connects.get())
        nudgeJob.cancelAndJoin()
    }

    // ---- 2. Item A: Continue after two devices read apart + sourceName ----

    @Test fun twoDevicesReadApartTakeArrivingWithoutRewritingLocalHistory() {
        val service = FakeSyncService()
        val now = AtomicLong(1_700_000_000_000L)
        val a = Peer(service, now)
        val b = Peer(service, now)
        val key = NovelKey(LibraryRows.SOURCE, "/n/apart")
        a.saveNovel(key, 161..166)
        a.sync()
        b.saveNovel(key, 161..166)
        b.sync()

        // Device B finishes ch. 163 & 164 and advances to ch. 165 at 45%, then syncs.
        now.addAndGet(1_000)
        b.open(key, 163)
        b.markRead(key, 163, 164, read = true)
        now.addAndGet(1_000)
        b.open(key, 165)
        b.scroll(key, 165, 0.45)
        b.sync()

        // Device A was offline and opened ch. 163 at a LATER wall clock time (not known read locally).
        now.addAndGet(60_000)
        a.open(key, 163, knownRead = false)
        assertEquals("/c/163", a.library.book(key)!!.resumeChapterUrl)
        assertEquals(listOf("/c/163"), a.library.openedHistory().map { it.chapter.key.url })

        // When A syncs, SyncMirror.pulled calls ResumeRule.resolve -> TAKE_ARRIVING:
        // A drops its waiting PutResume(ch. 163), adopts ch. 165 (at 45%) for Continue,
        // and does NOT rewrite A's local opened_history. History shows B's opening at its own time, under A's later one.
        a.sync()
        val bookA = a.library.book(key)!!
        assertEquals("/c/165", bookA.continueChapter()?.url)
        assertEquals(0.45, bookA.portableProgress["/c/165"]!!.fraction, 1e-6)
        assertEquals(
            "TAKE_ARRIVING shows the adopted ch. 165 in History at its own time, under the later local ch. 163",
            listOf("/c/163", "/c/165"),
            a.library.openedHistory().map { it.chapter.key.url },
        )
        assertEquals(
            "TAKE_ARRIVING must not fabricate ch. 165 into local opened_history",
            listOf("/c/163"),
            runBlocking { a.db.transaction { sql -> sql.query("SELECT chapter_url FROM opened_history") { it.text(0)!! } } },
        )

        // Device B's Continue also stays on ch. 165 (A never overwrote it with ch. 163).
        b.sync()
        assertEquals("/c/165", b.library.book(key)!!.continueChapter()?.url)
    }

    @Test fun twoDevicesReadApartKeepWaitingFreshWhenLocalIsFurther() {
        val service = FakeSyncService()
        val now = AtomicLong(1_700_000_000_000L)
        val a = Peer(service, now)
        val b = Peer(service, now)
        val key = NovelKey(LibraryRows.SOURCE, "/n/keep-fresh")
        a.saveNovel(key, 161..166)
        a.sync()
        b.saveNovel(key, 161..166)
        b.sync()

        // Device A finishes ch. 163 & 164 and opens ch. 165 while offline at t+1s.
        now.addAndGet(1_000)
        a.markRead(key, 163, 164, read = true)
        a.open(key, 165, knownRead = false)

        // Device B reads ch. 163 at a LATER timestamp (t+60s) and syncs first.
        now.addAndGet(60_000)
        b.open(key, 163, knownRead = false)
        b.sync()

        // When A syncs, ResumeRule.resolve -> KEEP_WAITING_FRESH re-stamps ch. 165 above B's HLC.
        now.addAndGet(1_000)
        a.sync()
        assertEquals("/c/165", a.library.book(key)!!.continueChapter()?.url)

        b.sync()
        assertEquals("/c/165", b.library.book(key)!!.continueChapter()?.url)
    }

    @Test fun genuineRereadSetsKnownReadTrueAndKeepsResume() {
        val service = FakeSyncService()
        val now = AtomicLong(1_700_000_000_000L)
        val a = Peer(service, now)
        val b = Peer(service, now)
        val key = NovelKey(LibraryRows.SOURCE, "/n/reread")
        a.saveNovel(key, 161..166)
        a.markRead(key, 161, 162, read = true)
        a.sync()
        b.saveNovel(key, 161..166)
        b.sync()

        // Device B advances to ch. 165 and syncs.
        now.addAndGet(1_000)
        b.markRead(key, 163, 164, read = true)
        b.open(key, 165, knownRead = false)
        b.sync()

        // Device A genuinely re-opens ch. 162 (ALREADY read on A -> knownRead = true!) at a later time.
        now.addAndGet(60_000)
        a.open(key, 162, knownRead = true)
        a.sync()

        // NEWEST_WINS keeps A's genuine reread of ch. 162.
        assertEquals("/c/162", a.library.book(key)!!.resumeChapterUrl)
        b.sync()
        assertEquals("/c/162", b.library.book(key)!!.resumeChapterUrl)
    }

    @Test fun openingUnreadChapterThenFinishingBeforeSyncKeepsKnownReadFalse() = runBlocking {
        val service = FakeSyncService()
        val now = AtomicLong(1_700_000_000_000L)
        val a = Peer(service, now)
        val key = NovelKey(LibraryRows.SOURCE, "/n/unread-then-read")
        a.saveNovel(key, 1..3)
        a.sync()

        // Open unread ch. 1 (persists known_read = 0 in opened_history), then mark it read BEFORE collecting.
        now.addAndGet(1_000)
        a.open(key, 1, knownRead = false)
        a.markRead(key, 1, read = true)

        val queued = a.store.transaction {
            queued(0, 100).map { q -> q.edit }
        }
        val putResume = queued.filterIsInstance<SyncEdit.PutResume>().single()
        assertFalse("Chapter opened while unread must queue PutResume(knownRead = false)", putResume.knownRead)
    }

    @Test fun ownOlderStoredResumeNeverWinsOverNewerChapter() {
        val service = FakeSyncService()
        val now = AtomicLong(System.currentTimeMillis())
        val a = Peer(service, now)
        a.install()
        val key = NovelKey(LibraryRows.SOURCE, "/n/own-older")
        a.saveNovel(key, 161..166)
        a.open(key, 162, knownRead = false)
        a.sync()

        // Verify sync_resumes holds Device A's own older resume on ch. 162.
        val ownDeviceId = a.deviceId()
        val storedResume = runBlocking { a.db.transaction { SyncRecords(it).resume(novelId(key)) } }!!
        assertEquals(ownDeviceId, storedResume.hlc.deviceId)
        assertEquals(chapterId(key, "/c/162"), storedResume.chapterId)

        // Device A now advances offline to ch. 165 (mark 162..164 read, open 165).
        now.addAndGet(10_000)
        a.markRead(key, 162, 163, 164, read = true)
        a.open(key, 165, knownRead = false)

        // Syncing runs pulled() -> reconcileResumes() while sync_resumes still has A's own ch. 162:
        // A's own older resume MUST NOT win over ch. 165!
        a.sync()
        assertEquals("/c/165", a.library.book(key)!!.resumeChapterUrl)
        assertEquals("/c/165", a.library.book(key)!!.continueChapter()?.url)

        // Even if A's own older SyncRecord.Resume is re-delivered via show(), it must not roll ch. 165 back.
        runBlocking {
            a.store.transaction {
                put(storedResume, 1L)
            }
        }
        assertEquals("/c/165", a.library.book(key)!!.resumeChapterUrl)
    }

    @Test fun sourceNamePreservationAndPiggybackWithoutPingPong() {
        val service = FakeSyncService()
        val now = AtomicLong(1_700_000_000_000L)
        val a = Peer(service, now, sourceName = { if (it == LibraryRows.SOURCE) "Royal Road" else null })
        val b = Peer(service, now, sourceName = { null })
        val c = Peer(service, now, sourceName = { if (it == LibraryRows.SOURCE) "RoyalRoad" else null })
        val key1 = NovelKey(LibraryRows.SOURCE, "/n/src-1")
        val key2 = NovelKey(LibraryRows.SOURCE, "/n/src-2")

        // A adds novel 1 with installed source -> B receives "Royal Road".
        a.saveNovel(key1, 1..2)
        a.sync()
        b.sync()
        assertEquals("Royal Road", b.library.syncedSourceName(key1))

        // B (without source installed) removes and re-adds novel 1 -> "Royal Road" is preserved (never overwritten by null).
        now.addAndGet(1_000)
        b.library.favorite(key1, false)
        b.sync()
        now.addAndGet(1_000)
        b.library.favorite(key1, true)
        b.sync()
        a.sync()
        assertEquals("Royal Road", a.library.syncedSourceName(key1))

        // B adds novel 2 without sourceName -> A pulls it, stays quiet while untouched, and piggybacks on rating edit.
        now.addAndGet(1_000)
        b.saveNovel(key2, 1..2)
        b.sync()
        a.sync()
        assertNull(a.library.syncedSourceName(key2))
        assertEquals(SyncReport(completedPull = true), a.sync())
        now.addAndGet(1_000)
        a.library.updateBookMetadata(key2) { it.copy(userRating = 8) }
        a.sync()
        b.sync()
        assertEquals("Royal Road", b.library.syncedSourceName(key2))

        // Device C has a different label ("RoyalRoad"): editing never overwrites "Royal Road" or ping-pongs.
        c.sync()
        assertEquals("Royal Road", c.library.syncedSourceName(key1))
        assertEquals(SyncReport(completedPull = true), c.sync())
        now.addAndGet(1_000)
        c.library.updateBookMetadata(key1) { it.copy(userRating = 9) }
        c.sync()
        a.sync()
        assertEquals("Royal Road", a.library.syncedSourceName(key1))
        assertEquals(SyncReport(completedPull = true), c.sync())
        assertEquals(SyncReport(completedPull = true), a.sync())
    }

    @Test fun signOutClearsResumeAdoptedFlag() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/adopted")
        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Adopted", Language.EN, initialized = true), chapters)
        lib.favorite(key, true)
        lib.updateBookMetadata(key) { it.copy(resumeChapterUrl = "/c/2", resumeOpenedAt = 1234L, resumeAdopted = true) }
        assertTrue(lib.book(key)!!.resumeAdopted)

        DesktopSyncDatabase(lib).transaction { sql ->
            LibraryAccount(sql).claim("acct")
            LibraryAccount(sql).leave()
        }
        assertFalse(lib.book(key)!!.resumeAdopted)
    }

    // ---- 3. Item B: "You finished this chapter on another device" offer ----

    @Test fun finishedElsewhereOfferLabelsNextChapterOnlyForImmediateNextAndContinueWhenSkippingAhead() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/offer-b")
        val chapters = (161..166).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Long Serial", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..9).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name} with body prose.")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val now = System.currentTimeMillis()
        val ch163 = ChapterKey(key, "/c/163")
        val ch164 = ChapterKey(key, "/c/164")
        val ch165 = ChapterKey(key, "/c/165")

        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }

        // Case 1: ch. 163 finished elsewhere, ch. 164 is unread -> target == current + 1 -> "Next chapter" (isImmediateNext = true).
        lib.markChapters(listOf(ch163), read = true, now = now)
        lib.putKeptPlace(ch163, PlaceOffer.Finished(now))
        model.read(chapters[2]) // ch. 163
        val immediate = withTimeout(5_000) {
            model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/163" }
        }
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = true), immediate.placeOffer)
        assertTrue(immediate.toJson { false }.getJSONObject("placeOffer").getBoolean("isImmediateNext"))

        // Case 2: Remote also finished ch. 164 and read 45% of ch. 165 (resume = ch. 165) -> target != current + 1 -> "Continue" (isImmediateNext = false).
        lib.markChapters(listOf(ch164), read = true, now = now + 1000)
        lib.position(ch165, 4, 0, portable = PortableChapterProgress(0.45, 4, 0), recording = true, forceSync = true)
        lib.flush()
        lib.updateBookMetadata(key) { it.copy(resumeChapterUrl = "/c/165", resumeOpenedAt = now + 2000) }
        lib.putKeptPlace(ch163, PlaceOffer.Finished(now + 2000))

        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[2]) // ch. 163
        val skipAhead = withTimeout(5_000) {
            model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/163" }
        }
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = false), skipAhead.placeOffer)
        assertFalse(skipAhead.toJson { false }.getJSONObject("placeOffer").getBoolean("isImmediateNext"))

        // Accepting the offer re-evaluates fresh chapters & jumps directly to ch. 165 at its synced 45% place!
        model.acceptPlaceOffer()
        val landed = withTimeout(5_000) {
            model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/165" }
        }
        assertEquals(0.45, landed.restoreTarget!!.place, 1e-6)
        assertNull(landed.placeOffer)

        // Case 3: When viewing the last chapter (ch. 166) finished elsewhere -> hasNext = false.
        val ch166 = ChapterKey(key, "/c/166")
        lib.markChapters(listOf(ch165, ch166), read = true, now = now + 3000)
        lib.putKeptPlace(ch166, PlaceOffer.Finished(now + 3000))
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters.last()) // ch. 166
        val lastDone = withTimeout(5_000) {
            model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/166" }
        }
        assertEquals(PlaceOfferView.Finished(hasNext = false, isImmediateNext = false), lastDone.placeOffer)
    }

    @Test fun acceptingFinishedOfferWhenTargetDisappearsKeepsOpenChapterSavingPosition() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/offer-target-gone")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Vanishing Target", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..7).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name} prose.")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val now = System.currentTimeMillis()
        val ch1 = ChapterKey(key, "/c/1")
        lib.markChapters(listOf(ch1), read = true, now = now)
        lib.putKeptPlace(ch1, PlaceOffer.Finished(now))

        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val open1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.placeOffer is PlaceOfferView.Finished } }
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = true), open1.placeOffer)

        // Chapter 2 becomes locked before the user clicks the offer button.
        lib.updateBookMetadata(key) { book ->
            book.copy(chapters = book.chapters.map { if (it.url == "/c/2") it.copy(locked = true) else it })
        }
        model.acceptPlaceOffer()
        val afterAccept = withTimeout(5_000) { model.state.first { !it.busy && it.placeOffer == null } }
        assertEquals("/c/1", afterAccept.chapter?.url)

        // Position tracking on the still-open chapter must remain active (checkpoint was resumed, not left retired).
        model.position(ch1, paragraph = 4, offset = 0, observed = afterAccept.projection!!, userInitiated = true, progress = 0.55, final = true)
        model.flushPosition()
        assertEquals(0.55, lib.chapterProgress(ch1)!!, 1e-6)
    }

    @Test fun finishedElsewhereOfferLabelAndAcceptStayAlignedAcrossResumeUpdateAndIgnoreUnchangedRemoteResume() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/offer-align")
        val chapters = (161..166).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Aligned Serial", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..7).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name} prose.")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val now = System.currentTimeMillis()
        val ch163 = ChapterKey(key, "/c/163")
        val ch166 = ChapterKey(key, "/c/166")
        // Chapter 164 is UNREAD, while adopted resume is ch. 166 at 35%.
        lib.markChapters(listOf(ch163), read = true, now = now)
        lib.position(ch166, 3, 0, portable = PortableChapterProgress(0.35, 3, 0), recording = true, forceSync = true)
        lib.flush()
        lib.updateBookMetadata(key) { it.copy(resumeChapterUrl = "/c/166", resumeOpenedAt = now + 1000) }
        lib.putKeptPlace(ch163, PlaceOffer.Finished(now + 1000))

        // Sync hook reports no remote resume (simulating PutResume(/c/163) already pushed).
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }

        // Opening ch. 163 overwrites book.resumeChapterUrl to /c/163, yet label is "Continue" (target = ch. 166)
        // AND accepting still jumps to ch. 166 at 35% (matching the label instead of falling back to ch. 164)!
        model.read(chapters[2])
        val open163 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/163" } }
        assertEquals("/c/163", lib.book(key)!!.resumeChapterUrl)
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = false), open163.placeOffer)

        // Sync publishing after open must preserve the remembered resume (not revert the pill to "Next chapter").
        model.publishSyncedLibrary()
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = false), model.state.value.placeOffer)

        model.acceptPlaceOffer()
        val landed166 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/166" } }
        assertEquals(0.35, landed166.restoreTarget!!.place, 1e-6)

        // A remote resume that was already the account's place when the chapter opened (the same record before and after
        // the fetch) must NOT override local resume, whatever its time says.
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        lib.updateBookMetadata(key) { it.copy(resumeChapterUrl = "/c/163", resumeOpenedAt = now + 5_000) }
        lib.putKeptPlace(ch163, PlaceOffer.Finished(now + 5_000))
        model.syncHook = object : ReaderSyncHook {
            override val canFetch = false
            override suspend fun openedElsewhere(key: NovelKey): OpenedElsewhere? = OpenedElsewhere("/c/166", now + 60_000, "unchanged")
            override suspend fun accountPlace(key: NovelKey): String? = "unchanged"
        }
        model.read(chapters[2])
        val openIgnoredOld = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/163" } }
        assertEquals(
            "An unchanged remote resume must not override local reading",
            PlaceOfferView.Finished(hasNext = true, isImmediateNext = true),
            openIgnoredOld.placeOffer,
        )
    }

    /** The offer of another device's chapter goes by the record the fetch brought, not by its time. */
    @Test fun otherChapterOfferComparesTheAccountRecordNotItsTime() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/offer-identity")
        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Identity", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..5).map { NovelPage(it, PageContent.Text("Body $it of ${ch.name}")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        fun hook(before: String, after: OpenedElsewhere) = object : ReaderSyncHook {
            override val canFetch = true
            override val sinceFetch: Long? = null
            override suspend fun latest(): Boolean = true
            override suspend fun openedElsewhere(key: NovelKey): OpenedElsewhere? = after
            override suspend fun accountPlace(key: NovelKey): String? = before
        }
        suspend fun openFromContinue(): ReaderState {
            model.openSaved(lib.book(key)!!)
            withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
            model.read(chapters[0], fromContinue = true)
            return withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        }
        val now = System.currentTimeMillis()
        // A new record, though stamped a minute before this opening: offered.
        model.syncHook = hook("before", OpenedElsewhere("/c/3", now - 60_000, "after"))
        openFromContinue()
        assertEquals(PlaceOfferView.OtherChapter("/c/3", "Chapter 3"), withTimeout(5_000) { model.state.first { it.placeOffer != null } }.placeOffer)
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        // The same record as before the fetch, though stamped a minute after: not offered.
        model.syncHook = hook("same", OpenedElsewhere("/c/3", System.currentTimeMillis() + 60_000, "same"))
        openFromContinue()
        delay(300)
        assertNotEquals(PlaceOfferView.OtherChapter("/c/3", "Chapter 3"), model.state.value.placeOffer)
    }

    @Test fun unreadChapterWithStaleEndCheckpointAndSyncedPartialProgressRestoresPartialProgress() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/stale-end-42")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Synced Partial", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..9).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name} prose with words.")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val ch1 = ChapterKey(key, "/c/1")
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        // Finish ch. 1 here (leaving a saved `end` reading_checkpoint).
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val open1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        model.markCurrentChapterRead()
        withTimeout(5_000) { model.state.first { "/c/1" in (it.book?.readChapters ?: emptySet()) } }
        model.position(ch1, paragraph = 9, offset = 0, observed = open1.projection!!, userInitiated = true, top = TopOfPage.End, final = true)
        model.flushPosition()
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }

        // Another device marks ch. 1 unread and reads to 42% (sync delivers read=false, portableProgress=0.42,
        // while the local `end` checkpoint remains on disk).
        lib.markChapters(listOf(ch1), read = false, now = System.currentTimeMillis() + 1_000)
        lib.updateBookMetadata(key) {
            it.copy(portableProgress = it.portableProgress + ("/c/1" to PortableChapterProgress(0.42, null, null)))
        }

        // Opening ch. 1 must restore 42% (NOT drop to 0.0 / TopOfPage.Start because of the stale `end` checkpoint!).
        model.read(chapters[0])
        val reopened = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        assertNotEquals(TopOfPage.Start, reopened.restoreTarget?.top)
        assertNotEquals(TopOfPage.End, reopened.restoreTarget?.top)
        assertEquals(0.42, reopened.restoreTarget!!.place, 1e-6)
    }

    @Test fun restoredAndroidParagraphIsLocalUntilTheReaderMoves() = runBlocking {
        val service = FakeSyncService()
        val peer = Peer(service)
        val key = NovelKey(LibraryRows.SOURCE, "/n/paragraph")
        val chapter = ChapterKey(key, "/c/1")
        peer.saveNovel(key, 1..2)
        peer.sync()
        peer.library.restoreBackup(temp.newFile().androidPlaces(key), 200)
        val model = desktopReaderModel(peer.library, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        val book = peer.library.book(key)!!
        model.openSaved(book)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(book.chapters.first())
        val opened = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
        assertEquals(TopOfPage.Text(2, 0), opened.restoreTarget?.top)
        assertEquals(2, opened.toJson { false }.getJSONObject("restoreViewport").getInt("index"))
        model.position(chapter, 2, 0, opened.projection!!, userInitiated = false, progress = 0.0, final = true)
        model.flushPosition()
        peer.sync()
        assertNull(peer.library.chapterProgress(chapter))
        assertTrue(service.pushed.filterIsInstance<SyncEdit.PutChapterState>().none { it.progress != null })
        model.position(chapter, 3, 0, opened.projection, userInitiated = true, progress = 0.4, final = true)
        model.flushPosition()
        assertEquals(0.4, peer.library.chapterProgress(chapter)!!, 1e-6)
    }

    // ---- 4. Item C: Chapter marked unread at 1.0 + open & leave safety ----

    @Test fun unreadChapterAtOnePointZeroOpensAtTopShowsZeroAndLeavingQueuesNothingToSync() = runBlocking {
        val service = FakeSyncService()
        val now = AtomicLong(1_700_000_000_000L)
        val peer = Peer(service, now)
        val key = NovelKey(LibraryRows.SOURCE, "/n/unread-100")
        peer.saveNovel(key, 1..3, pagesPerChapter = 10)
        peer.sync()

        val ch1 = ChapterKey(key, "/c/1")
        val model = desktopReaderModel(peer.library, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }

        // Step 1: Open ch. 1, read to end (creating both an `end` checkpoint AND books.metadata.position AND 1.0 progress),
        // and leave ch. 2 unread at 42%.
        model.openSaved(peer.library.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(peer.library.book(key)!!.chapters[0])
        val open1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        model.markCurrentChapterRead()
        withTimeout(5_000) { model.state.first { "/c/1" in (it.book?.readChapters ?: emptySet()) } }
        model.position(ch1, paragraph = 9, offset = 0, observed = open1.projection!!, userInitiated = true, top = TopOfPage.End, final = true)
        model.flushPosition()
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }

        // Save ch. 2 unread at 42%.
        peer.scroll(key, 2, 0.42)
        peer.sync()
        assertEquals(1.0, peer.library.book(key)!!.portableProgress["/c/1"]!!.fraction, 1e-6)
        assertTrue("/c/1" in peer.library.book(key)!!.readChapters)

        // Step 2: Mark ch. 1 UNREAD (stored place remains 1.0) and sync the unread mark so sync is quiet.
        now.addAndGet(5_000)
        model.markChaptersRead(listOf("/c/1"), read = false)
        val bookState = withTimeout(5_000) { model.state.first { it.view == View.BOOK && "/c/1" !in (it.book?.readChapters ?: emptySet()) } }
        peer.sync()
        assertFalse(peer.hasPending())

        // Step 3: Verify displayed percent is 0 (NOT 100%) for unread ch. 1, while unread ch. 2 keeps 42%.
        val bookAfterUnread = peer.library.book(key)!!
        assertFalse("/c/1" in bookAfterUnread.readChapters)
        assertEquals(1.0, bookAfterUnread.portableProgress["/c/1"]!!.fraction, 1e-6)
        assertEquals(0.0, effectivePlace(read = false, 1.0), 1e-9)
        assertEquals(0, shownPercent(read = false, 1.0))
        assertEquals(42, shownPercent(read = false, 0.42))

        val chaptersJson = bookState.toJson { false }.getJSONObject("book").getJSONArray("chapters")
        assertEquals(0.0, chaptersJson.getJSONObject(0).getDouble("progress"), 1e-9)
        assertEquals(0.42, chaptersJson.getJSONObject(1).getDouble("progress"), 1e-6)

        // Step 4: Open ch. 1 -> lands cleanly at the very top (TopOfPage.Start, 0.0, index=0, end=false, no positionNotice).
        service.pushed.clear()
        model.read(bookAfterUnread.chapters[0])
        val reopened = withTimeout(5_000) {
            model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" }
        }
        assertEquals(TopOfPage.Start, reopened.restoreTarget?.top)
        assertEquals(0.0, reopened.restoreTarget!!.place, 1e-9)
        assertNull(reopened.positionNotice)
        val vpJson = reopened.toJson { false }.getJSONObject("restoreViewport")
        assertEquals(0, vpJson.getInt("index"))
        assertEquals(0, vpJson.getInt("offset"))
        assertFalse(vpJson.getBoolean("end"))
        assertEquals(0.0, vpJson.getDouble("place"), 1e-9)

        // Step 5: Leave ch. 1 immediately without scrolling -> stays unread and sends NOTHING to sync!
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.flushPosition()
        assertFalse("Leaving an unread-at-1.0 chapter immediately must keep it unread", "/c/1" in peer.library.book(key)!!.readChapters)
        val afterLeaveReport = peer.sync()
        assertEquals("Opening and leaving immediately must send nothing to sync", 0, afterLeaveReport.pushed)
        assertTrue(service.pushed.isEmpty())
        assertFalse(peer.hasPending())
    }

    @Test fun scrollingToEndWhileUnreadStoresUnfinishedEndAndMarkReadPromotesToOnePointZero() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/unfinished-end")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Bottom Stop", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..7).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name} text.")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val ch1 = ChapterKey(key, "/c/1")
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val open1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }

        // Scroll to the end while STILL unread -> storedPlace clamps to TextPlaces.UNFINISHED_END (0.9999), NOT 1.0.
        assertEquals(TextPlaces.UNFINISHED_END, storedPlace(read = false, 1.0), 1e-9)
        model.position(ch1, paragraph = 7, offset = 0, observed = open1.projection!!, userInitiated = true, top = TopOfPage.End, final = true)
        model.flushPosition()
        assertEquals(TextPlaces.UNFINISHED_END, lib.chapterProgress(ch1)!!, 1e-6)
        assertEquals(99, shownPercent(read = false, lib.chapterProgress(ch1)!!))

        // Reopening stays near the end (does NOT reset to 0.0!).
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val reopened = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        assertNotEquals(TopOfPage.Start, reopened.restoreTarget?.top)
        assertTrue(reopened.restoreTarget!!.place >= 0.99)

        // Marking read promotes 0.9999 -> 1.0!
        model.markCurrentChapterRead()
        withTimeout(5_000) { model.state.first { "/c/1" in (it.book?.readChapters ?: emptySet()) } }
        withTimeout(5_000) { while ((lib.chapterProgress(ch1) ?: 0.0) < 1.0) delay(10) }
        assertEquals(1.0, lib.chapterProgress(ch1)!!, 1e-9)
    }

    @Test fun unreadFinishedChapterThatFinishesElsewhereDuringOpenStillOpensAtStartWithNoPositionNotice() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/unread-finishes-during-open")
        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Mid-Open Finish", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..9).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name}.")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val ch1 = ChapterKey(key, "/c/1")
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        // Read ch. 1 to end (creates saved end checkpoint + 1.0 progress), then mark it unread.
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val open1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        model.markCurrentChapterRead()
        withTimeout(5_000) { model.state.first { "/c/1" in (it.book?.readChapters ?: emptySet()) } }
        model.position(ch1, paragraph = 9, offset = 0, observed = open1.projection!!, userInitiated = true, top = TopOfPage.End, final = true)
        model.flushPosition()
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.markChaptersRead(listOf("/c/1"), read = false)
        withTimeout(5_000) { model.state.first { "/c/1" !in (it.book?.readChapters ?: emptySet()) } }

        // Another device finishes ch. 1 during the open fetch!
        model.syncHook = object : ReaderSyncHook {
            override val canFetch = true
            override val sinceFetch: Long? = null
            override suspend fun latest(): Boolean {
                lib.markChapters(listOf(ch1), read = true, now = System.currentTimeMillis())
                return true
            }
            override suspend fun openedElsewhere(key: NovelKey): OpenedElsewhere? = null
        }

        model.read(chapters[0])
        val reopened = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        assertEquals(TopOfPage.Start, reopened.restoreTarget?.top)
        assertEquals(0.0, reopened.restoreTarget!!.place, 1e-9)
        assertNull("Resetting an unread-finished chapter to start must suppress stale checkpoint notices", reopened.positionNotice)
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = true), reopened.placeOffer)
    }

    @Test fun markingUnreadDropsStaleFinishedAndFurtherOnePointZeroOffers() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/stale-offers")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Offers", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..5).map { NovelPage(it, PageContent.Text("Body $it of ${ch.name}")) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val ch1 = ChapterKey(key, "/c/1")
        val now = System.currentTimeMillis()
        lib.markChapters(listOf(ch1), read = true, now = now)
        lib.putKeptPlace(ch1, PlaceOffer.Finished(now))

        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val open1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.placeOffer is PlaceOfferView.Finished } }
        assertTrue(open1.placeOffer is PlaceOfferView.Finished)

        // Marking ch. 1 unread drops the stale Finished offer immediately in both DB and live ReaderState!
        model.markChaptersRead(listOf("/c/1"), read = false)
        // Wait for the command to release the reader before Back, which ignores input while busy.
        val afterUnread = withTimeout(5_000) {
            model.state.first { !it.busy && "/c/1" !in (it.book?.readChapters ?: emptySet()) && it.placeOffer == null }
        }
        assertNull(afterUnread.placeOffer)
        assertNull(lib.keptPlace(ch1))

        // A stale Further(1.0) kept offer is also dropped on resolve/reconcile when unread!
        lib.putKeptPlace(ch1, PlaceOffer.Further(1.0, now))
        model.back()
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val reopened = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        assertNull("PlaceRule.moved must drop stale Further(1.0) offers", reopened.placeOffer)
    }

    // ---- 5. Item D (spoken/shown gating) & EPUB 0.8.0 helpers ----

    @Test fun continuedOpeningRecordsHistoryAndResumeWhenReadAloudAdvances() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/spoken")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Audio Story", Language.EN, initialized = true), chapters)
        val pages = (0..4).map { NovelPage(it, PageContent.Text("Sentence $it spoken aloud.")) }
        val payload = encodeChapterContent(pages)
        lib.commit(checkNotNull(lib.claim(ChapterKey(key, "/c/1")) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val hook = object : ReaderSyncHook {
            override val canFetch = true
            override val sinceFetch: Long? = null
            override suspend fun latest(): Boolean = true
            override suspend fun openedElsewhere(key: NovelKey): OpenedElsewhere? =
                OpenedElsewhere("/c/2", System.currentTimeMillis() + 60_000L, "fetched")
        }
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            it.syncHook = hook
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        // Opening from Continue when another device opened ch. 2 defers history & resume while offering OtherChapter.
        model.read(chapters[0], fromContinue = true)
        val openState = withTimeout(5_000) {
            model.state.first { it.view == View.READER && !it.busy && it.placeOffer is PlaceOfferView.OtherChapter }
        }
        assertTrue("Deferred Continue open writes no history yet", lib.openedHistory().isEmpty())
        assertNull("Deferred Continue open writes no resume yet", lib.book(key)?.resumeChapterUrl)

        // Read-aloud starts speaking and reports a user-initiated spoken place -> records history & resume!
        model.position(
            ChapterKey(key, "/c/1"),
            paragraph = 1,
            offset = 0,
            observed = openState.projection!!,
            userInitiated = true,
            progress = 0.25,
            top = TopOfPage.Text(1, 0),
            final = true,
        )
        withTimeout(5_000) {
            while (lib.openedHistory().isEmpty() || lib.book(key)?.resumeChapterUrl != "/c/1") delay(10)
        }
        assertEquals(listOf("/c/1"), lib.openedHistory().map { it.chapter.key.url })
        assertEquals("/c/1", lib.book(key)?.resumeChapterUrl)
    }

    @Test fun epub080MidFileTocAndContinuationTitleMatchAndroidAndRewrapUpgradesFrom07() {
        val dir = temp.newFolder().toPath()
        // Case 1: Mid-file TOC entry after chapter content (Project Gutenberg style)
        val midFileEpub = dir.resolve("MidFileToc.epub")
        ZipOutputStream(Files.newOutputStream(midFileEpub)).use { zip ->
            zip.entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""")
            zip.entry(
                "OEBPS/content.opf",
                """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <metadata><dc:title>A Modest Proposal</dc:title><dc:creator>Jonathan Swift</dc:creator></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="c1" href="part1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="part2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c3" href="part3.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/></spine>
                </package>
                """.trimIndent(),
            )
            zip.entry(
                "OEBPS/toc.ncx",
                """
                <ncx><navMap>
                  <navPoint id="p1" playOrder="1">
                    <navLabel><text>A Modest Proposal</text></navLabel>
                    <content src="part1.xhtml"/>
                  </navPoint>
                  <navPoint id="p2" playOrder="2">
                    <navLabel><text>THE FULL PROJECT GUTENBERG™ LICENSE</text></navLabel>
                    <content src="part2.xhtml#pg-license"/>
                  </navPoint>
                </navMap></ncx>
                """.trimIndent(),
            )
            zip.entry(
                "OEBPS/part1.xhtml",
                """<html><body><h1>A Modest Proposal</h1><p>Opening essay text.</p></body></html>""",
            )
            zip.entry(
                "OEBPS/part2.xhtml",
                """
                <html><body>
                  <p>It is a melancholy object to those who walk through this great town.</p>
                  <section id="pg-license">
                    <h2>THE FULL PROJECT GUTENBERG™ LICENSE</h2>
                    <p>Section 1. General Terms of Use.</p>
                  </section>
                </body></html>
                """.trimIndent(),
            )
            zip.entry(
                "OEBPS/part3.xhtml",
                """
                <html><body>
                  <p>Section 2. Continuation text before a mid-document subheading.</p>
                  <h2>Mid-document Subheading</h2>
                  <p>More continuation text.</p>
                </body></html>
                """.trimIndent(),
            )
        }
        val parsedMid = parseLocalBook(midFileEpub)
        assertEquals(
            listOf(
                "A Modest Proposal",
                "A Modest Proposal · THE FULL PROJECT GUTENBERG™ LICENSE",
                "Chapter 3",
            ),
            parsedMid.chapters.map { it.title },
        )

        // Case 2: Standalone boilerplate file where TOC entry sits at the very start of the file
        val startFileEpub = dir.resolve("StartToc.epub")
        ZipOutputStream(Files.newOutputStream(startFileEpub)).use { zip ->
            zip.entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""")
            zip.entry(
                "OEBPS/content.opf",
                """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <metadata><dc:title>The Yellow Wallpaper</dc:title></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="c1" href="story.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="license.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="c1"/><itemref idref="c2"/></spine>
                </package>
                """.trimIndent(),
            )
            zip.entry(
                "OEBPS/toc.ncx",
                """
                <ncx><navMap>
                  <navPoint id="p1" playOrder="1">
                    <navLabel><text>The Yellow Wallpaper</text></navLabel>
                    <content src="story.xhtml"/>
                  </navPoint>
                  <navPoint id="p2" playOrder="2">
                    <navLabel><text>THE FULL PROJECT GUTENBERG™ LICENSE</text></navLabel>
                    <content src="license.xhtml#pg-license"/>
                  </navPoint>
                </navMap></ncx>
                """.trimIndent(),
            )
            zip.entry("OEBPS/story.xhtml", "<html><body><h1>The Yellow Wallpaper</h1><p>It is very seldom that mere ordinary people.</p></body></html>")
            zip.entry(
                "OEBPS/license.xhtml",
                """<html><body><section id="pg-license"><h2>THE FULL PROJECT GUTENBERG™ LICENSE</h2><p>Terms.</p></section></body></html>""",
            )
        }
        val parsedStart = parseLocalBook(startFileEpub)
        assertEquals(
            listOf("The Yellow Wallpaper", "THE FULL PROJECT GUTENBERG™ LICENSE"),
            parsedStart.chapters.map { it.title },
        )

        // Case 3: In-place rewrapEpubBooks() upgrades a reading-core-0.7 EPUB to reading-core-0.8 without touching chapter_progress.
        val lib = newLibrary()
        val imported = lib.importLocalBook(parsedMid, 1_000L)
        val ch1 = ChapterKey(imported.key, imported.chapters.first().url)
        lib.position(ch1, 1, 0, portable = PortableChapterProgress(0.42, 1, 0), recording = true, forceSync = true)
        lib.flush()
        assertEquals(0.42, lib.chapterProgress(ch1)!!, 1e-6)

        // Simulate a 0.7 library state with old chapter title and previous EPUB text version setting.
        lib.updateBookMetadata(imported.key) { book ->
            book.copy(
                chapters = book.chapters.mapIndexed { idx, ch ->
                    if (idx == 1) ch.copy(name = "THE FULL PROJECT GUTENBERG™ LICENSE") else ch
                },
            )
        }
        lib.extensionWrite { db ->
            db.execute("INSERT OR REPLACE INTO settings(name, value) VALUES('epub_text', 'reading-core-0.7')")
        }
        assertEquals("reading-core-0.7", lib.extensionRead { db ->
            db.query("SELECT value FROM settings WHERE name='epub_text'") { it.getString(1) }.single()
        })

        val upgradedCount = lib.rewrapEpubBooks()
        assertEquals(1, upgradedCount)
        assertEquals("reading-core-0.8-rich-1", lib.extensionRead { db ->
            db.query("SELECT value FROM settings WHERE name='epub_text'") { it.getString(1) }.single()
        })
        val upgraded = lib.book(imported.key)!!
        assertEquals("A Modest Proposal · THE FULL PROJECT GUTENBERG™ LICENSE", upgraded.chapters[1].name)
        assertEquals(0.42, lib.chapterProgress(ch1)!!, 1e-6)
    }
}
