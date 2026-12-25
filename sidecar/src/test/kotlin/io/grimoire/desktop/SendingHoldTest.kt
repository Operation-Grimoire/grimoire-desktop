package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

/**
 * reading-core 0.7.0's native throttling & pull-only fetch behavior:
 * when the service throttles pushes (`throttled = true`), SyncEngine retries smaller batches,
 * pulls incoming changes from other devices (`failure.report` and `engine.fetch()`), and keeps
 * unsent edits intact across restarts until the hold passes.
 */
class SendingHoldTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private val service = FakeSyncService()
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private inner class Computer {
        private val dir = temp.newFolder().toPath()

        /** What the service answers a push with instead of taking it, or null. */
        var refusal: ((List<StampedEdit>) -> SyncRemoteException?)? = null

        /** Whether a refused push was in fact taken on the service before the error returned. */
        var takenAnyway = false
        val pushes = ArrayList<Pair<String, List<SyncEdit>>>()
        private val remote = object : SyncRemote by service.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                push(deviceId, clientToken, edits, null)

            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
            ): PushResponse {
                pushes += clientToken to edits.map { it.edit }
                refusal?.invoke(edits)?.let {
                    if (takenAnyway) service.remote.push(deviceId, clientToken, edits, hiddenLock)
                    throw it
                }
                return service.remote.push(deviceId, clientToken, edits, hiddenLock)
            }
        }
        lateinit var library: LocalLibrary
        val rows get() = LibraryRows(library)
        private lateinit var engine: SyncEngine

        init { start() }

        fun start() {
            library = LocalLibrary(dir).also { opened += it }
            val database = DesktopSyncDatabase(library)
            val mirror = DesktopLibraryMirror(Random(++seed))
            engine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(database, mirror), remote, random = Random(++seed))
            runBlocking { database.transaction { mirror.install(it) } }
        }

        fun restart() {
            library.close()
            opened -= library
            start()
        }

        fun sync() = runBlocking { engine.sync() }
        fun fetch() = runBlocking { engine.fetch() }
        fun queued() = rows.long("SELECT COUNT(*) FROM sync_outbox")!!
        fun titles() = library.saved().map { it.key.url }.sorted()
    }

    private fun throttled(seconds: Long?) =
        SyncRemoteException(RemoteFailure.UNAVAILABLE, "Throttled", retryAfterSeconds = seconds, throttled = true)

    @Test fun whatOthersChangedStillComesWhileEditsWait() {
        val a = Computer()
        val b = Computer()
        b.sync()
        a.rows.save(Book(1))
        a.sync()
        b.rows.save(Book(2))
        b.refusal = { throttled(600) }
        val failure = assertThrows(SyncRemoteException::class.java) { b.sync() }
        assertTrue(failure.throttled)
        assertNotNull("throttled sync still pulls what others changed", failure.report)
        assertEquals(listOf("/n/1", "/n/2"), b.titles())
        assertEquals(1L, b.queued())

        // Pull-only fetch while sending is held pulls new remote edits without pushing.
        val sent = b.pushes.size
        a.rows.save(Book(3))
        a.sync()
        b.rows.save(Book(4))
        b.fetch()
        assertEquals(listOf("/n/1", "/n/2", "/n/3", "/n/4"), b.titles())
        assertEquals(sent, b.pushes.size)

        // When throttling ends, everything goes cleanly.
        b.refusal = null
        b.sync()
        assertEquals(0L, b.queued())
        a.sync()
        assertEquals(b.titles(), a.titles())
    }

    @Test fun throttledBatchRetriesSmallerBatchesBeforeGivingUp() {
        val b = Computer()
        b.sync()
        for (i in 1..6) b.rows.save(Book(i))
        // Reject batches larger than 2 edits with throttled = true, accept batches of <= 2.
        b.refusal = { edits -> if (edits.size > 2) throttled(60) else null }
        b.sync()
        assertEquals(0L, b.queued())
        assertTrue("larger batch was tried first then split", b.pushes.any { it.second.size > 2 } && b.pushes.any { it.second.size <= 2 })
    }

    @Test fun theQueueOutlivesARestart() {
        val a = Computer()
        val b = Computer()
        listOf(a, b).forEach { it.sync() }
        b.rows.save(Book(2, rating = 4))
        b.refusal = { throttled(3_600 * 20) }
        val failure = assertThrows(SyncRemoteException::class.java) { b.sync() }
        assertTrue(failure.throttled)
        b.restart()
        assertEquals(1L, b.queued())
        b.refusal = null
        b.sync()
        assertEquals(0L, b.queued())
        a.sync()
        assertEquals(4, a.library.saved().single().userRating)
    }

    @Test fun aThrottledPushThatWasTakenAfterAllIsSentAgainWithoutHarm() {
        val a = Computer()
        val b = Computer()
        listOf(a, b).forEach { it.sync() }
        b.rows.save(Book(2, rating = 4))
        b.takenAnyway = true
        b.refusal = { throttled(1) }
        assertThrows(SyncRemoteException::class.java) { b.sync() }
        b.rows.save(Book(2, rating = 5))
        b.refusal = null
        b.sync()
        a.sync()
        assertEquals(5, a.library.saved().single().userRating)
        assertEquals(5, b.library.saved().single().userRating)
        assertEquals("each push has its own token after throttle", b.pushes.size, b.pushes.map { it.first }.distinct().size)
    }

    @Test fun aNonThrottledFailureKeepsItsPushToken() {
        val b = Computer()
        b.sync()
        b.rows.save(Book(2))
        b.refusal = { SyncRemoteException(RemoteFailure.UNAVAILABLE, "HTTP 503", retryAfterSeconds = null, throttled = false) }
        assertThrows(SyncRemoteException::class.java) { b.sync() }
        assertEquals(1L, b.queued())
        b.refusal = null
        b.sync()
        val (first, second) = b.pushes.takeLast(2)
        assertEquals(first, second)
    }

    @Test fun readingGoesOnWhileEditsWait() {
        val b = Computer()
        b.rows.save(Book(1, chapters = listOf(1)))
        b.library.setHistoryRecording(true)
        b.library.saved()
        b.sync()
        b.refusal = { throttled(600) }
        val key = ChapterKey(b.rows.key(1), "/c/1")
        for (fraction in listOf(0.3, 0.6)) {
            b.library.position(key, 0, 0, portable = PortableChapterProgress(fraction, 1, 0))
            b.library.flush()
            assertThrows(SyncRemoteException::class.java) { b.sync() }
        }
        b.refusal = null
        b.sync()
        val last = b.pushes.last().second.filterIsInstance<SyncEdit.PutChapterState>()
        assertTrue(last.toString(), last.any { it.progress?.fraction == 0.6 })
        assertEquals(0L, b.queued())
    }
}
