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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

/** A service that will not take edits for a while still gives what other devices changed, and gets the edits later. */
class SendingHoldTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private val service = FakeSyncService()
    private var now = 0L
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private inner class Computer {
        private val dir = temp.newFolder().toPath()

        /** What the service answers a push with instead of taking it, or null. */
        var refusal: SyncRemoteException? = null

        /** Whether the refused push was in fact taken: only its answer was. */
        var takenAnyway = false
        val pushes = ArrayList<Pair<String, List<SyncEdit>>>()
        val logged = ArrayList<String>()
        private val remote = object : SyncRemote by service.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse = push(deviceId, clientToken, edits, null)
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?): PushResponse {
                pushes += clientToken to edits.map { it.edit }
                refusal?.let {
                    if (takenAnyway) service.remote.push(deviceId, clientToken, edits, hiddenLock)
                    throw it
                }
                return service.remote.push(deviceId, clientToken, edits, hiddenLock)
            }
        }
        lateinit var library: LocalLibrary
        val rows get() = LibraryRows(library)
        lateinit var hold: SendingHold
        private lateinit var engine: SyncEngine

        init { start() }

        fun start() {
            library = LocalLibrary(dir).also { opened += it }
            val database = DesktopSyncDatabase(library)
            val mirror = DesktopLibraryMirror(Random(++seed))
            hold = SendingHold(SqlSyncStore(database, mirror), remote, clock = { now }, log = logged::add)
            engine = SyncEngine("owner", syncDevice("1.0"), hold.store, hold.remote, random = Random(++seed))
            runBlocking { database.transaction { mirror.install(it) } }
        }

        fun restart() {
            library.close()
            opened -= library
            start()
        }

        fun sync() = runBlocking { hold.sync(engine) }
        fun queued() = rows.long("SELECT COUNT(*) FROM sync_outbox")!!
        fun titles() = library.saved().map { it.key.url }.sorted()
    }

    private fun wait(seconds: Long?) = SyncRemoteException(RemoteFailure.UNAVAILABLE, "HTTP 429", retryAfterSeconds = seconds)

    @Test fun whatOthersChangedStillComesWhileEditsWait() {
        val a = Computer()
        val b = Computer()
        b.sync()
        a.rows.save(Book(1))
        a.sync()
        b.rows.save(Book(2))
        b.refusal = wait(600)
        b.sync()
        assertEquals(listOf("/n/1", "/n/2"), b.titles())
        assertEquals(1L, b.queued())
        assertEquals(600_000L, b.hold.heldFor())
        // Meanwhile a sync sends nothing and takes everything, and a new edit joins the queue.
        val sent = b.pushes.size
        a.rows.save(Book(3))
        a.sync()
        b.rows.save(Book(4))
        now += 599_000
        b.sync()
        assertEquals(listOf("/n/1", "/n/2", "/n/3", "/n/4"), b.titles())
        assertEquals(sent, b.pushes.size)
        assertEquals(2L, b.queued())
        // The wait is over: everything goes, once.
        now += 1_000
        assertNull(b.hold.heldFor())
        b.refusal = null
        b.sync()
        assertEquals(0L, b.queued())
        a.sync()
        assertEquals(b.titles(), a.titles())
    }

    @Test fun theQueueOutlivesARestart() {
        val a = Computer()
        val b = Computer()
        listOf(a, b).forEach { it.sync() }
        b.rows.save(Book(2, rating = 4))
        b.refusal = wait(3_600 * 20)
        b.sync()
        // However long the service asks for, it is asked again within half an hour.
        assertEquals(1_800_000L, b.hold.heldFor())
        b.restart()
        assertEquals(1L, b.queued())
        // The service still refuses, and the edit still waits.
        b.sync()
        assertEquals(1L, b.queued())
        b.refusal = null
        now += 1_800_000
        b.sync()
        assertEquals(0L, b.queued())
        a.sync()
        assertEquals(4, a.library.saved().single().userRating)
    }

    @Test fun aRefusedPushThatWasTakenAfterAllIsSentAgainWithoutHarm() {
        val a = Computer()
        val b = Computer()
        listOf(a, b).forEach { it.sync() }
        b.rows.save(Book(2, rating = 4))
        b.takenAnyway = true
        b.refusal = wait(1)
        b.sync()
        // At least 15 seconds, so that a service in trouble is not asked over and over.
        assertEquals(15_000L, b.hold.heldFor())
        b.rows.save(Book(2, rating = 5))
        now += 15_000
        b.refusal = null
        b.sync()
        a.sync()
        assertEquals(5, a.library.saved().single().userRating)
        assertEquals(5, b.library.saved().single().userRating)
        assertEquals("each push has its own token", b.pushes.size, b.pushes.map { it.first }.distinct().size)
    }

    @Test fun aRunOfRefusalsIsLoggedOnceByKindAndWait() {
        val b = Computer()
        b.sync()
        b.rows.save(Book(2))
        b.refusal = wait(600)
        b.sync()
        now += 600_000
        b.sync()
        assertEquals(listOf("UNAVAILABLE, 600 s"), b.logged)
        // One that comes after a push went through is news again.
        now += 600_000
        b.refusal = null
        b.sync()
        b.rows.save(Book(3))
        b.refusal = wait(20)
        b.sync()
        assertEquals(listOf("UNAVAILABLE, 600 s", "UNAVAILABLE, 20 s"), b.logged)
    }

    @Test fun anyOtherFailureIsTheEnginesOwn() {
        val b = Computer()
        b.sync()
        b.rows.save(Book(2))
        b.refusal = wait(null)
        assertThrows(SyncRemoteException::class.java) { b.sync() }
        assertNull(b.hold.heldFor())
        assertEquals(1L, b.queued())
        // It keeps its token: the same push goes again.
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
        b.refusal = wait(600)
        val key = ChapterKey(b.rows.key(1), "/c/1")
        for (fraction in listOf(0.3, 0.6)) {
            b.library.position(key, 0, 0, portable = PortableChapterProgress(fraction, 1, 0))
            b.library.flush()
            b.sync()
        }
        now += 600_000
        b.refusal = null
        b.sync()
        assertNotNull(b.hold)
        val last = b.pushes.last().second.filterIsInstance<SyncEdit.PutChapterState>()
        assertTrue(last.toString(), last.any { it.progress?.fraction == 0.6 })
        assertEquals(0L, b.queued())
    }
}
