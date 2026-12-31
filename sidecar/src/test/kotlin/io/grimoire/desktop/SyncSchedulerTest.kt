package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** When [SyncScheduler] syncs, in virtual time and with a client that only counts. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncSchedulerTest {
    @get:Rule val temp = TemporaryFolder()

    private class Session(override val accountId: String) : SyncSession {
        override val endpoint = "https://sync.test"
        override suspend fun idToken(forceRefresh: Boolean): String? = error("Only a real client asks")
    }

    private inner class Run(private val scope: TestScope, session: SyncSession? = Session("a")) {
        val session = MutableStateFlow(session)
        val online = MutableStateFlow(true)
        val writes = MutableStateFlow(0L)

        /** Whether a nudge socket is wanted and none is open. */
        val unlinked = MutableStateFlow(false)

        /** How long the service takes no edits, in milliseconds, or null when it does. */
        var sendingHeldFor: Long? = null

        /** Whether edits wait in the queue for the service. */
        var unsent = false
        var waiting: LocalChange? = null
        var look: () -> Unit = {}

        /** The seconds at which a sync or fetch began. */
        val syncs = ArrayList<Long>()
        /** The seconds at which a full push+pull sync began. */
        val fullSyncs = ArrayList<Long>()
        /** The seconds at which a pull-only fetch began. */
        val fetchCalls = ArrayList<Long>()
        val events = ArrayList<String>()
        val logged = ArrayList<String>()
        var published = 0
        var show: () -> Unit = {}

        /** What reading the account to see whether a pause is over answers, and how often it was read. */
        var reactivated: suspend () -> Boolean = { false }
        var accountReads = 0

        /** What a sync does, after its notes were taken. */
        var sync: suspend () -> SyncReport = { SyncReport() }

        /** What a pull-only fetch does; defaults to [sync] so failures behave alike unless overridden. */
        var fetch: suspend () -> SyncReport = { this@Run.sync() }

        /** Whether the next sync wrote to the library by itself, beyond what its report counts. */
        var wrote = false
        var connect: (SyncSession) -> Unit = {}
        var start: suspend (SyncSession) -> Unit = {}

        /** What the library says this computer is called, once registered. */
        var deviceId: String? = "dev_here"
        var deviceFailure: Exception? = null

        /** What asking where the account lives does. */
        var locate: suspend () -> Unit = {}
        var located = 0

        /** What to do when the account of a session is being deleted. */
        var deleting: suspend (SyncSession) -> Unit = {}

        val accounts = object : SyncAccounts {
            override val session = this@Run.session
            override suspend fun end(accountId: String) { this@Run.session.update { on -> on?.takeUnless { it.accountId == accountId } } }
            override suspend fun locate() { located++; this@Run.locate() }
        }
        val scheduler = SyncScheduler(
            accounts,
            connect = { on ->
                connect(on)
                events += "open ${on.accountId}"
                object : SyncClient {
                    override suspend fun start() = this@Run.start(on)
                    override suspend fun sync(): SyncReport {
                        val second = scope.currentTime / 1000
                        syncs += second
                        fullSyncs += second
                        waiting = null
                        return this@Run.sync()
                    }
                    override suspend fun fetch(): SyncReport {
                        val second = scope.currentTime / 1000
                        syncs += second
                        fetchCalls += second
                        return this@Run.fetch()
                    }
                    override suspend fun deviceId() = deviceFailure?.let { throw it } ?: this@Run.deviceId
                    override fun takeLibraryWritten() = wrote.also { wrote = false }
                    override fun sendingHeldFor() = this@Run.sendingHeldFor
                    override suspend fun unsent() = this@Run.unsent
                    override suspend fun reactivated(): Boolean { accountReads++; return this@Run.reactivated() }
                    override fun close() { events += "close ${on.accountId}" }
                }
            },
            deleting = { deleting(it) },
            online = online, writes = writes, waiting = { look(); waiting }, publish = { show(); published++ },
            unlinked = unlinked, clock = { scope.currentTime },
            wallClock = { 1_700_000_000_000L + scope.currentTime }, log = { logged += it },
        )
        val job: Job = scope.backgroundScope.launch { scheduler.run() }

        init { scope.runCurrent() }

        fun write(change: LocalChange?) {
            if (change != null && waiting != LocalChange.EDIT) waiting = change
            writes.update { it + 1 }
            scope.runCurrent()
        }

        fun focus() { scheduler.focused(); scope.runCurrent() }
        fun open() { scheduler.opened(); scope.runCurrent() }
        fun pause() { scheduler.readingPaused(); scope.runCurrent() }
        fun leave() { scheduler.leftChapter(); scope.runCurrent() }
        fun nudge() { scheduler.nudged(); scope.runCurrent() }

        /** Moves to this second, and runs what is due by then. */
        fun until(second: Long) { scope.advanceTimeBy(second * 1000 - scope.currentTime); scope.runCurrent() }

        fun fail(failure: RemoteFailure) { sync = { throw SyncRemoteException(failure, "private words") } }
    }

    @Test fun withNobodySignedInNothingHappens() = runTest {
        val run = Run(this, session = null)
        run.write(LocalChange.EDIT)
        run.focus()
        run.until(3600)
        assertEquals(emptyList<String>(), run.events)
        assertEquals(0, run.published)
    }

    @Test fun manualSyncBypassesFocusGapButHonoursOfflineAndRetryAfter() = runTest {
        val run = Run(this)
        run.sync = { throw SyncRemoteException(RemoteFailure.ACCOUNT_UNAVAILABLE, "busy", retryAfterSeconds = 60) }
        fun manual() { run.scheduler.syncNow(); runCurrent() }
        run.until(1)
        manual()
        run.until(2)
        manual()
        run.until(60)
        assertEquals(listOf(0L, 1L), run.syncs)
        run.online.value = false
        runCurrent()
        manual()
        run.until(70)
        assertEquals(listOf(0L, 1L), run.syncs)
        run.online.value = true
        runCurrent()
        assertEquals(listOf(0L, 1L, 70L), run.syncs)
    }

    @Test fun aNudgeSyncsAtOnceEvenRightAfterTheLast() = runTest {
        val run = Run(this)
        run.until(5)
        run.nudge()
        assertEquals(listOf(0L, 5L), run.syncs)
        // The five minutes count from it.
        run.until(304)
        assertEquals(listOf(0L, 5L), run.syncs)
        run.until(305)
        assertEquals(listOf(0L, 5L, 305L), run.syncs)
    }

    /** Upload to Book Locker, asked by hand, goes at once: a sync that sends, though nothing waits in the queue yet. */
    @Test fun anUploadAskedByHandSendsAtOnce() = runTest {
        val run = Run(this)
        run.until(5)
        run.scheduler.uploadAsked()
        runCurrent()
        assertEquals(listOf(0L, 5L), run.fullSyncs)
        assertEquals(emptyList<Long>(), run.fetchCalls)
        // Offline it waits for the network, and goes when it returns.
        run.online.value = false
        run.until(10)
        run.scheduler.uploadAsked()
        run.until(20)
        assertEquals(listOf(0L, 5L), run.fullSyncs)
        run.online.value = true
        runCurrent()
        assertEquals(listOf(0L, 5L, 20L), run.fullSyncs)
    }

    @Test fun aNudgeDuringASyncSyncsOnceMoreAfterIt() = runTest {
        val run = Run(this)
        val answer = CompletableDeferred<SyncReport>()
        run.until(100)
        run.sync = { answer.await() }
        run.nudge()
        run.until(101)
        run.nudge()
        run.nudge()
        run.sync = { SyncReport() }
        run.until(102)
        answer.complete(SyncReport())
        run.until(103)
        assertEquals(listOf(0L, 100L, 102L), run.syncs)
    }

    @Test fun aNudgeWaitsOutTheServiceAndARefusalAndNothingOffline() = runTest {
        val run = Run(this)
        run.until(10)
        run.sync = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 60) }
        run.nudge()
        assertEquals(listOf(0L, 10L), run.syncs)
        run.until(20)
        run.nudge()
        assertEquals(listOf(0L, 10L), run.syncs)
        run.sync = { SyncReport() }
        run.until(70)
        assertEquals(listOf(0L, 10L, 70L), run.syncs)
        run.fail(RemoteFailure.INVALID)
        run.nudge()
        assertEquals(listOf(0L, 10L, 70L, 70L), run.syncs)
        run.sync = { SyncReport() }
        run.until(80)
        run.nudge()
        assertEquals(listOf(0L, 10L, 70L, 70L), run.syncs)
        run.until(70 + 1800)
        assertEquals(listOf(0L, 10L, 70L, 70L, 1870L), run.syncs)
        run.online.value = false
        runCurrent()
        run.until(1900)
        run.nudge()
        assertEquals(5, run.syncs.size)
        // A nudge is never shown as a failure, nor makes one.
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
    }

    @Test fun liveNamesARegisteredSessionUntilTheAccountRefusesIt() = runTest {
        val run = Run(this, session = null)
        assertNull(run.scheduler.live.value)
        val a = Session("a")
        run.session.value = a
        runCurrent()
        val live = run.scheduler.live.value!!
        assertSame(a, live.session)
        assertEquals("dev_here", live.deviceId)
        assertEquals(1L, run.scheduler.synced.value)
        // A failure of the network leaves it.
        run.fail(RemoteFailure.UNAVAILABLE)
        run.until(300)
        assertSame(live, run.scheduler.live.value)
        assertEquals(1L, run.scheduler.synced.value)
        // The same session after another sync is the same live one: the socket stays.
        run.sync = { SyncReport() }
        run.nudge()
        assertSame(live, run.scheduler.live.value)
        assertEquals(2L, run.scheduler.synced.value)
        run.fail(RemoteFailure.SIGNED_OUT)
        run.nudge()
        assertNull(run.scheduler.live.value)
        run.sync = { SyncReport() }
        run.nudge()
        assertNull(run.scheduler.live.value)
        run.session.value = Session("a")
        runCurrent()
        assertNotNull(run.scheduler.live.value)
        run.session.value = null
        runCurrent()
        assertNull(run.scheduler.live.value)
    }

    @Test fun everyRefusalOfTheAccountClosesTheSocketButNotABusyService() = runTest {
        for (failure in RemoteFailure.values()) {
            val run = Run(this)
            assertNotNull(run.scheduler.live.value)
            run.fail(failure)
            run.nudge()
            val halts = failure in setOf(RemoteFailure.SIGNED_OUT, RemoteFailure.ACCOUNT_NOT_PROVISIONED,
                RemoteFailure.ACCOUNT_DELETING, RemoteFailure.ACCOUNT_UNAVAILABLE, RemoteFailure.QUOTA_EXCEEDED)
            assertEquals(failure.name, halts, run.scheduler.live.value == null)
            run.job.cancel()
        }
    }

    @Test fun aDeviceThatCannotBeReadOpensNoSocketAndSaysWhy() = runTest {
        val run = Run(this, session = null)
        run.deviceFailure = IOException("private words")
        run.session.value = Session("a")
        runCurrent()
        assertNull(run.scheduler.live.value)
        assertEquals(listOf("IOException"), run.logged)
        // The same failure again is not news; reading it again opens the socket.
        run.nudge()
        assertEquals(listOf("IOException"), run.logged)
        run.deviceFailure = null
        run.nudge()
        assertNotNull(run.scheduler.live.value)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
    }

    @Test fun whereTheAccountLivesIsAskedAtTheStartAndAfterEachSyncThatGoesThrough() = runTest {
        val run = Run(this, session = null)
        assertEquals(1, run.located)
        val cell = object : SyncSession {
            override val accountId = "a"
            override val endpoint = "https://api.cell.test"
            override val wsUrl = "wss://ws.cell.test"
            override suspend fun idToken(forceRefresh: Boolean): String? = error("Only a real client asks")
        }
        // The first sync goes to the default API; the session then moves to the cell, and sync starts over there.
        run.locate = { if (run.session.value?.endpoint == "https://sync.test") run.session.value = cell }
        run.session.value = Session("a")
        runCurrent()
        assertEquals(listOf("open a", "close a", "open a"), run.events)
        assertEquals(listOf(0L, 0L), run.syncs)
        assertEquals("wss://ws.cell.test", run.scheduler.live.value!!.session.wsUrl)
        val asked = run.located
        // A failed sync asks nothing; one that goes through asks again, and finds it known.
        run.fail(RemoteFailure.UNAVAILABLE)
        run.nudge()
        assertEquals(asked, run.located)
        run.sync = { SyncReport() }
        run.nudge()
        assertEquals(asked + 1, run.located)
        assertEquals(listOf("open a", "close a", "open a"), run.events)
    }

    @Test fun endpointChangeAsksWhereTheAccountLivesAndRestartsWithTheMovedSession() = runTest {
        val run = Run(this, session = null)
        val old = object : SyncSession {
            override val accountId = "a"
            override val endpoint = "https://old.test"
            override suspend fun idToken(forceRefresh: Boolean): String? = error("Only a real client asks")
        }
        val moved = Session("a")
        run.locate = { if (run.session.value === old) run.session.value = moved }
        run.start = { session -> if (session === old) throw SyncAccountException("Sync endpoint changed") }
        run.session.value = old
        runCurrent()
        assertTrue(run.logged.contains("SyncAccountException"))
        assertEquals(listOf("open a", "close a", "open a"), run.events)
        assertEquals(listOf(0L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
    }

    @Test fun aStartFailureIsReportedAndAnotherSessionCanStillSync() = runTest {
        val run = Run(this)
        run.start = { throw IOException("disk full") }
        run.session.value = Session("b")
        runCurrent()
        assertTrue(run.scheduler.status.value is SyncStatus.Failed)
        assertTrue(run.logged.contains("IOException"))
        run.start = {}
        run.session.value = Session("c")
        runCurrent()
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
        assertEquals(listOf(0L, 0L), run.syncs)
    }

    @Test fun aBookLockerRefusalStopsOnlyTheSameSessionAndRestartsOnRequestSync() = runTest {
        val run = Run(this)
        runCurrent()
        val session = run.session.value!!
        val firstSyncs = run.syncs.toList()
        val stale = Session("a")
        run.scheduler.refusedByLocker(stale, SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "quota", quotaCode = "devices"))
        runCurrent()
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
        assertEquals(emptyList<String>(), run.logged)

        run.scheduler.refusedByLocker(session, SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "quota", quotaCode = "devices"))
        runCurrent()
        assertEquals(SyncStatus.Failed(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, "devices", pause = SyncPause.UNKNOWN), null), run.scheduler.status.value)
        assertTrue(run.logged.contains("QUOTA_EXCEEDED"))
        run.until(600)
        assertEquals(firstSyncs, run.syncs)
        run.scheduler.requestSync()
        runCurrent()
        assertEquals(firstSyncs + 600L, run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)

        val signOut = Run(this)
        runCurrent()
        val active = signOut.session.value!!
        signOut.scheduler.refusedByLocker(active, SyncRemoteException(RemoteFailure.SIGNED_OUT, "signed out"))
        runCurrent()
        assertNull(signOut.session.value)
        assertTrue(signOut.logged.contains("SIGNED_OUT"))
    }

    @Test fun noLiveSessionWithoutADeviceOrWhileAChoiceIsOpen() = runTest {
        val run = Run(this)
        assertNotNull(run.scheduler.live.value)
        run.deviceId = null
        run.nudge()
        assertNull(run.scheduler.live.value)
        run.deviceId = "dev_here"
        run.nudge()
        assertNotNull(run.scheduler.live.value)
        run.sync = { throw SyncAccountException("the store belongs to another account") }
        run.nudge()
        assertNull(run.scheduler.live.value)
    }

    @Test fun itSyncsAtTheStartAndEveryFiveMinutes() = runTest {
        val run = Run(this)
        run.until(299)
        assertEquals(listOf(0L), run.syncs)
        run.until(900)
        assertEquals(listOf(0L, 300L, 600L, 900L), run.syncs)
        // One client for the whole session.
        assertEquals(listOf("open a"), run.events)
    }

    @Test fun focusSyncsUnlessTheLastWasJustNow() = runTest {
        val run = Run(this)
        run.until(29)
        run.focus()
        assertEquals(listOf(0L), run.syncs)
        run.until(40)
        // The one that came too soon is not kept for later.
        assertEquals(listOf(0L), run.syncs)
        run.focus()
        run.until(60)
        run.focus()
        assertEquals(listOf(0L, 40L), run.syncs)
        // The five minutes count from the last sync.
        run.until(340)
        assertEquals(listOf(0L, 40L, 340L), run.syncs)
    }

    @Test fun openingANovelSyncsUnlessTheLastWasJustNow() = runTest {
        val run = Run(this)
        run.until(20)
        run.open()
        assertEquals(listOf(0L), run.syncs)
        run.until(100)
        run.open()
        assertEquals(listOf(0L, 100L), run.syncs)
        // Switching novels, or coming back to the window, right after asks nothing more.
        for (second in 101L..129L) { run.until(second); run.open(); run.focus() }
        assertEquals(listOf(0L, 100L), run.syncs)
        run.until(130)
        run.open()
        assertEquals(listOf(0L, 100L, 130L), run.syncs)
    }

    @Test fun openingANovelDuringASyncIsAnsweredByIt() = runTest {
        val run = Run(this)
        val answer = CompletableDeferred<SyncReport>()
        run.until(100)
        run.sync = { answer.await() }
        run.focus()
        run.until(105)
        run.open()
        run.focus()
        run.until(110)
        run.sync = { SyncReport() }
        answer.complete(SyncReport())
        run.until(139)
        assertEquals(listOf(0L, 100L), run.syncs)
    }

    @Test fun openingANovelSignedOutOrOfflineDoesNothing() = runTest {
        val offline = Run(this)
        offline.until(100)
        offline.online.value = false
        runCurrent()
        offline.write(LocalChange.CHAPTERS)
        offline.until(200)
        offline.open()
        offline.pause()
        offline.until(290)
        assertEquals(listOf(0L), offline.syncs)
        assertEquals(emptyList<String>(), offline.logged)
        // Online again: one sync takes it all.
        offline.online.value = true
        runCurrent()
        offline.until(330)
        assertEquals(listOf(0L, 290L), offline.syncs)

        val out = Run(this, session = null)
        out.open()
        out.pause()
        out.focus()
        out.until(900)
        assertEquals(emptyList<String>(), out.events)
        assertEquals(emptyList<String>(), out.logged)
    }

    @Test fun aPauseInReadingSendsTheChaptersSoonButNotTooSoon() = runTest {
        val run = Run(this)
        run.until(100)
        run.write(LocalChange.CHAPTERS)
        run.until(106)
        run.pause()
        assertEquals(listOf(0L, 106L), run.syncs)
        // The next pause waits out the gap after that sync.
        run.until(110)
        run.write(LocalChange.CHAPTERS)
        run.until(116)
        run.pause()
        run.until(165)
        assertEquals(listOf(0L, 106L), run.syncs)
        // More reading and more pauses meanwhile do not put it off.
        run.write(LocalChange.CHAPTERS)
        run.pause()
        run.until(166)
        assertEquals(listOf(0L, 106L, 166L), run.syncs)
        // A pause with nothing waiting sends nothing, and later chapters wait their minute.
        run.until(230)
        run.pause()
        run.until(290)
        run.write(LocalChange.CHAPTERS)
        run.until(349)
        assertEquals(listOf(0L, 106L, 166L), run.syncs)
        run.until(350)
        assertEquals(listOf(0L, 106L, 166L, 350L), run.syncs)
    }

    @Test fun aPauseBringsChaptersForwardAndLeavesAnEditAlone() = runTest {
        val run = Run(this)
        run.until(100)
        run.focus()
        assertEquals(listOf(0L, 100L), run.syncs)
        // The pause brings the minute forward to the gap after the last sync.
        run.until(120)
        run.write(LocalChange.CHAPTERS)
        run.pause()
        run.until(159)
        assertEquals(listOf(0L, 100L), run.syncs)
        run.until(160)
        assertEquals(listOf(0L, 100L, 160L), run.syncs)
        // An edit waits its few seconds, pause or not.
        run.until(200)
        run.write(LocalChange.EDIT)
        run.pause()
        run.until(204)
        assertEquals(listOf(0L, 100L, 160L), run.syncs)
        run.until(205)
        assertEquals(listOf(0L, 100L, 160L, 205L), run.syncs)
    }

    @Test fun leavingAChapterSendsItAtOnceHoweverRecentTheLastSync() = runTest {
        val run = Run(this)
        run.until(100)
        run.focus()
        run.until(102)
        run.write(LocalChange.CHAPTERS)
        run.leave()
        assertEquals(listOf(0L, 100L, 102L), run.syncs)
        // Also when the place is saved a moment after.
        run.until(110)
        run.leave()
        run.until(111)
        run.write(LocalChange.CHAPTERS)
        assertEquals(listOf(0L, 100L, 102L, 111L), run.syncs)
        // Leaving with nothing new sends nothing, and an edit waits its few seconds.
        run.until(120)
        run.leave()
        run.until(130)
        assertEquals(listOf(0L, 100L, 102L, 111L), run.syncs)
        run.write(LocalChange.EDIT)
        run.leave()
        run.until(134)
        assertEquals(listOf(0L, 100L, 102L, 111L), run.syncs)
        run.until(135)
        assertEquals(listOf(0L, 100L, 102L, 111L, 135L), run.syncs)
    }

    @Test fun withoutLiveUpdatesItLooksEveryMinute() = runTest {
        val run = Run(this)
        run.until(200)
        assertEquals(listOf(0L), run.syncs)
        // The socket went down: the last look is more than a minute old.
        run.unlinked.value = true
        runCurrent()
        assertEquals(listOf(0L, 200L), run.syncs)
        run.until(320)
        assertEquals(listOf(0L, 200L, 260L, 320L), run.syncs)
        // Up again: every five minutes.
        run.unlinked.value = false
        run.until(619)
        assertEquals(listOf(0L, 200L, 260L, 320L), run.syncs)
        run.until(620)
        assertEquals(listOf(0L, 200L, 260L, 320L, 620L), run.syncs)
    }

    @Test fun withoutLiveUpdatesAWaitTheServiceAskedForStillCounts() = runTest {
        val run = Run(this)
        run.unlinked.value = true
        run.until(10)
        run.sync = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 600) }
        run.nudge()
        run.until(609)
        assertEquals(listOf(0L, 10L), run.syncs)
        run.until(610)
        assertEquals(listOf(0L, 10L, 610L), run.syncs)
    }

    @Test fun whileTheServiceTakesNoEditsSyncStillTakesAndChangesWaitForTheirTime() = runTest {
        val run = Run(this)
        run.until(10)
        run.sendingHeldFor = 200_000
        run.nudge()
        assertEquals(200_000L, (run.scheduler.status.value as SyncStatus.Synced).sendsInMillis)
        // What changes here meanwhile starts nothing, however it comes.
        run.until(20)
        run.write(LocalChange.EDIT)
        run.leave()
        run.until(60)
        assertEquals(listOf(0L, 10L), run.syncs)
        // Another device's change does, and leaves the wait as it is.
        run.sendingHeldFor = 150_000
        run.nudge()
        assertEquals(listOf(0L, 10L, 60L), run.syncs)
        run.until(209)
        assertEquals(listOf(0L, 10L, 60L), run.syncs)
        // Then it all goes at once.
        run.sendingHeldFor = null
        run.until(210)
        assertEquals(listOf(0L, 10L, 60L, 210L), run.syncs)
        assertNull((run.scheduler.status.value as SyncStatus.Synced).sendsInMillis)
    }

    @Test fun aClosingAppSendsWhatWaitsWithOneSyncAndNothingElse() = runTest {
        val run = Run(this)
        suspend fun flush() = kotlinx.coroutines.withTimeoutOrNull(4_000) { run.scheduler.flush(); true }
        run.until(100)
        assertEquals(true, flush())
        assertEquals("nothing waits", listOf(0L), run.syncs)
        run.write(LocalChange.CHAPTERS)
        assertEquals(true, flush())
        assertEquals(listOf(0L, 100L), run.syncs)
        // Edits an earlier sync could not send wait too.
        run.until(200)
        run.unsent = true
        assertEquals(true, flush())
        assertEquals(listOf(0L, 100L, 200L), run.syncs)
        // Not while the service takes none.
        run.sendingHeldFor = 60_000
        run.nudge()
        assertEquals(true, flush())
        assertEquals(listOf(0L, 100L, 200L, 200L), run.syncs)
        // A service that never answers costs the closing app no more than it allows.
        run.sendingHeldFor = null
        run.until(300)
        run.sync = { awaitCancellation() }
        val began = currentTime
        assertNull(flush())
        assertEquals(4_000L, currentTime - began)
    }

    @Test fun aClosingAppWaitsOutTheSyncUnderWayAndSendsWhatThatOneMissed() = runTest {
        val run = Run(this)
        val answer = CompletableDeferred<SyncReport>()
        run.until(100)
        run.sync = { answer.await() }
        run.focus()
        run.write(LocalChange.CHAPTERS)
        val closing = backgroundScope.launch { run.scheduler.flush() }
        runCurrent()
        assertFalse(closing.isCompleted)
        run.sync = { SyncReport() }
        run.until(101)
        answer.complete(SyncReport())
        runCurrent()
        assertTrue(closing.isCompleted)
        assertEquals(listOf(0L, 100L, 101L), run.syncs)
        // With nobody signed in there is nothing to send to.
        val out = Run(this, session = null)
        out.write(LocalChange.EDIT)
        out.scheduler.flush()
        assertEquals(emptyList<Long>(), out.syncs)
    }

    @Test fun aPauseThatComesBeforeItsWriteStillSendsIt() = runTest {
        val run = Run(this)
        run.until(100)
        run.pause()
        assertEquals(listOf(0L), run.syncs)
        run.until(101)
        run.write(LocalChange.CHAPTERS)
        assertEquals(listOf(0L, 101L), run.syncs)
        // That sync answered the pause: the next chapters wait their minute again.
        run.until(150)
        run.write(LocalChange.CHAPTERS)
        run.until(209)
        assertEquals(listOf(0L, 101L), run.syncs)
        run.until(210)
        assertEquals(listOf(0L, 101L, 210L), run.syncs)
        // A pause long before the write does not count for it.
        run.until(300)
        run.pause()
        run.until(306)
        run.write(LocalChange.CHAPTERS)
        run.until(365)
        assertEquals(listOf(0L, 101L, 210L), run.syncs)
        run.until(366)
        assertEquals(listOf(0L, 101L, 210L, 366L), run.syncs)
    }

    @Test fun aPauseDuringASyncCountsOnlyForWhatCameAfterIt() = runTest {
        val run = Run(this)
        val answer = CompletableDeferred<SyncReport>()
        run.until(100)
        run.sync = { answer.await() }
        run.focus()
        run.pause()
        run.until(110)
        run.sync = { SyncReport() }
        answer.complete(SyncReport())
        runCurrent()
        // Nothing waited after that sync, so the pause is spent; later chapters wait their minute.
        run.until(200)
        run.write(LocalChange.CHAPTERS)
        run.until(259)
        assertEquals(listOf(0L, 100L), run.syncs)
        run.until(260)
        assertEquals(listOf(0L, 100L, 260L), run.syncs)
    }

    @Test fun aPauseDoesNotHurryARetry() = runTest {
        val run = Run(this)
        run.sync = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "busy", retryAfterSeconds = 90) }
        run.until(40)
        run.focus()
        run.sync = { SyncReport() }
        run.until(50)
        run.write(LocalChange.CHAPTERS)
        run.pause()
        run.until(129)
        assertEquals(listOf(0L, 40L), run.syncs)
        run.until(130)
        assertEquals(listOf(0L, 40L, 130L), run.syncs)
    }

    @Test fun onlyALibraryNovelOpenAWhileAsksForSync() = runTest {
        fun book(url: String, favorite: Boolean = true) = SavedBook(
            key = NovelKey(1L, url), novel = Novel(url, "Title", Language.EN, initialized = true),
            chapters = listOf(Chapter("$url/1", "Chapter 1", 0L, 1f)), favorite = favorite,
        )
        val a = book("/a")
        val states = MutableStateFlow(ReaderState())
        val asked = ArrayList<Long>()
        backgroundScope.launch { watchOpenedNovels(states, 1_000) { asked += currentTime } }
        runCurrent()
        fun show(state: ReaderState, at: Long) { advanceTimeBy(at - currentTime); runCurrent(); states.value = state; runCurrent() }

        show(ReaderState(view = View.BOOK, book = a), 10_000)
        show(ReaderState(view = View.READER, book = a), 10_500)
        show(ReaderState(view = View.READER, book = a, chapter = a.chapters.first()), 10_700)
        advanceTimeBy(5_000); runCurrent()
        // The same novel from its page to its reader asks once, a second after it opened.
        assertEquals(listOf(11_000L), asked)
        // Passing through a novel on the way elsewhere asks nothing.
        show(ReaderState(view = View.LIBRARY), 20_000)
        show(ReaderState(view = View.BOOK, book = book("/b")), 21_000)
        show(ReaderState(view = View.LIBRARY), 21_500)
        // A novel outside the library asks nothing.
        show(ReaderState(view = View.BOOK, book = book("/c", favorite = false)), 22_000)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(listOf(11_000L), asked)
        show(ReaderState(view = View.BOOK, book = a), 30_000)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(listOf(11_000L, 31_000L), asked)
        assertNull(openedNovel(ReaderState(view = View.LIBRARY, book = a)))
    }

    @Test fun leavingAChapterIsNoticedForAnotherChapterAndForAnotherPage() = runTest {
        fun book(url: String) = SavedBook(NovelKey(7, url), Novel(url, "N", Language.EN), listOf(Chapter("$url/1", "One"), Chapter("$url/2", "Two")))
        val a = book("/a")
        val states = MutableStateFlow(ReaderState())
        var left = 0
        backgroundScope.launch { watchLeftChapters(states) { left++ } }
        fun show(state: ReaderState): Int { states.value = state; runCurrent(); return left }

        assertEquals(0, show(ReaderState(view = View.BOOK, book = a)))
        val reading = ReaderState(view = View.READER, book = a, chapter = a.chapters[0])
        assertEquals(0, show(reading))
        // Something else about the page changed.
        assertEquals(0, show(reading.copy(busy = true)))
        assertEquals(1, show(reading.copy(chapter = a.chapters[1])))
        assertEquals(2, show(ReaderState(view = View.BOOK, book = a, chapter = a.chapters[1])))
        assertEquals(2, show(ReaderState()))
    }

    @Test fun aChangeSyncsSoonAndMoreOfThemDoNotPutItOff() = runTest {
        val run = Run(this)
        run.until(100)
        for (second in 100L..104L) { run.until(second); run.write(LocalChange.EDIT) }
        assertEquals(listOf(0L), run.syncs)
        run.until(105)
        assertEquals(listOf(0L, 105L), run.syncs)
        run.until(404)
        assertEquals(listOf(0L, 105L), run.syncs)
    }

    @Test fun chaptersWaitAMinuteFromTheFirst() = runTest {
        val run = Run(this)
        run.until(100)
        run.write(LocalChange.CHAPTERS)
        run.until(140)
        run.write(LocalChange.CHAPTERS)
        run.until(159)
        assertEquals(listOf(0L), run.syncs)
        run.until(160)
        assertEquals(listOf(0L, 160L), run.syncs)
        // Another change takes the chapters with it.
        run.until(200)
        run.write(LocalChange.CHAPTERS)
        run.until(210)
        run.write(LocalChange.EDIT)
        run.until(270)
        assertEquals(listOf(0L, 160L, 215L), run.syncs)
    }

    @Test fun aWriteThatLeavesSyncNothingStartsNone() = runTest {
        val run = Run(this)
        run.until(100)
        run.write(null)
        run.until(299)
        assertEquals(listOf(0L), run.syncs)
    }

    @Test fun aChangeMadeDuringASyncGoesWithTheNext() = runTest {
        val run = Run(this)
        val answer = CompletableDeferred<SyncReport>()
        run.until(100)
        run.sync = { answer.await() }
        run.focus()
        run.write(LocalChange.EDIT)
        run.until(120)
        run.sync = { SyncReport() }
        answer.complete(SyncReport())
        run.until(125)
        assertEquals(listOf(0L, 100L, 125L), run.syncs)
    }

    @Test fun offlineModeHoldsEverySyncUntilItEnds() = runTest {
        val run = Run(this)
        run.until(100)
        run.online.value = false
        run.write(LocalChange.EDIT)
        run.focus()
        run.until(1000)
        assertEquals(listOf(0L), run.syncs)
        run.online.value = true
        runCurrent()
        assertEquals(listOf(0L, 1000L), run.syncs)

        // Also when it was on from the start.
        val late = Run(this, session = null)
        late.online.value = false
        late.session.value = Session("b")
        late.until(1100)
        assertEquals(emptyList<Long>(), late.syncs)
        late.online.value = true
        runCurrent()
        assertEquals(listOf(1100L), late.syncs)
    }

    @Test fun aServiceThatCannotBeReachedIsAskedLessAndLess() = runTest {
        for (failure in listOf(RemoteFailure.UNAVAILABLE, RemoteFailure.REQUEST_IN_FLIGHT)) {
            val start = currentTime / 1000
            val run = Run(this)
            run.until(start + 100)
            run.fail(failure)
            run.focus()
            // A change does not hurry it.
            run.write(LocalChange.EDIT)
            run.until(start + 1200)
            assertEquals(listOf(0L, 100L, 115L, 145L, 205L, 325L, 565L, 865L, 1165L), run.syncs.map { it - start })
            // Coming back to the window does: the network is often back with the user.
            run.sync = { SyncReport() }
            run.focus()
            assertEquals(start + 1200, run.syncs.last())
            // And it starts over.
            run.fail(failure)
            run.until(start + 1515)
            assertEquals(listOf(1500L, 1515L), run.syncs.takeLast(2).map { it - start })
            run.job.cancelAndJoin()
        }
    }

    @Test fun finalSignedOutStopsPollingAndNewLoginSyncsImmediately() = runTest {
        val run = Run(this)
        run.fail(RemoteFailure.SIGNED_OUT)
        run.until(300)
        assertNull(run.session.value)
        assertNull(run.scheduler.live.value)
        assertEquals(listOf("open a", "close a"), run.events)
        run.write(LocalChange.EDIT)
        run.focus()
        run.nudge()
        run.scheduler.requestSync()
        run.online.value = false
        runCurrent()
        run.online.value = true
        run.until(3600)
        assertEquals(listOf(0L, 300L), run.syncs)
        run.sync = { SyncReport() }
        val replacement = Session("a")
        run.session.value = replacement
        runCurrent()
        assertEquals(3600L, run.fullSyncs.last())
        assertSame(replacement, run.scheduler.live.value!!.session)
    }

    @Test fun aRefusalWaitsHalfAnHourWhateverHappens() = runTest {
        val failures = listOf(RemoteFailure.INVALID, RemoteFailure.ACCOUNT_UNAVAILABLE)
            .map { SyncRemoteException(it) } + IllegalStateException("private words")
        for (failure in failures) {
            val start = currentTime / 1000
            val run = Run(this, session = null)
            run.sync = { throw failure }
            run.session.value = Session("a")
            run.until(start + 100)
            run.focus()
            run.write(LocalChange.EDIT)
            run.online.value = false
            runCurrent()
            run.online.value = true
            run.until(start + 1799)
            assertEquals(listOf(0L), run.syncs.map { it - start })
            run.until(start + 1800)
            assertEquals(listOf(0L, 1800L), run.syncs.map { it - start })
            run.job.cancelAndJoin()
        }
    }

    @Test fun quotaExceededHaltsSyncAndNudgesUntilManualSyncNow() = runTest {
        val run = Run(this)
        assertNotNull(run.scheduler.live.value)

        run.sync = { throw SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "Device limit reached", quotaCode = "device_limit") }
        run.until(10)
        run.scheduler.syncNow()
        runCurrent()

        assertEquals(
            SyncStatus.Failed(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "device_limit", pause = SyncPause.UNKNOWN), retryInMillis = null),
            run.scheduler.status.value,
        )
        assertNull(run.scheduler.live.value)
        assertEquals(listOf(0L, 10L), run.syncs)

        // Focus, novel open, nudges, local edits, reading pauses, reconnects, and hours passing do not retry.
        run.until(100)
        run.focus()
        run.open()
        run.nudge()
        run.write(LocalChange.EDIT)
        run.write(LocalChange.CHAPTERS)
        run.pause()
        run.online.value = false
        runCurrent()
        run.online.value = true
        runCurrent()
        run.until(14_400)
        assertEquals(listOf(0L, 10L), run.syncs)
        assertNull(run.scheduler.live.value)

        // Manual syncNow() retries cleanly once the limit is resolved and restores the nudge socket.
        run.sync = { SyncReport() }
        run.scheduler.syncNow()
        runCurrent()
        assertEquals(listOf(0L, 10L, 14_400L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
        assertNotNull(run.scheduler.live.value)

        // requestSync() also resumes after another quota halt.
        run.sync = { throw SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "Device limit reached", quotaCode = "device_limit") }
        run.until(14_410)
        run.scheduler.requestSync()
        runCurrent()
        assertNull(run.scheduler.live.value)
        run.sync = { SyncReport() }
        run.until(14_420)
        run.scheduler.requestSync()
        runCurrent()
        assertEquals(listOf(0L, 10L, 14_400L, 14_410L, 14_420L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
        assertNotNull(run.scheduler.live.value)
    }

    /** A refusal the way reading-core makes it: the pause is set where the account was read, which a test cannot do. */
    private fun refusal(pause: SyncPause?, code: String = "devices") = SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "private words", quotaCode = code).also {
        val set = SyncRemoteException::class.java.methods.single { method -> method.name.startsWith("setPause") }
        set.invoke(it, pause)
    }

    @Test fun aPausedAccountKeepsItsSessionAndItsEditsAndTriesNothingByItself() = runTest {
        for (pause in listOf(SyncPause.PLAN_ENDED, SyncPause.DEVICE, SyncPause.UNKNOWN)) {
            // The clock runs on across the rounds of this test.
            val base = currentTime / 1000
            val run = Run(this)
            run.sync = { throw refusal(pause) }
            run.until(base + 10)
            run.scheduler.syncNow()
            runCurrent()
            assertEquals(
                SyncStatus.Failed(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, "devices", pause = pause), retryInMillis = null),
                run.scheduler.status.value,
            )
            // Signed in, the library as it was: nothing ended the session or left the library.
            assertEquals("a", run.session.value?.accountId)
            assertEquals(listOf(base, base + 10), run.syncs)
            // No tight loop, and not after hours: only the reader coming back reads the account, never a sync.
            run.until(base + 100)
            run.nudge()
            run.write(LocalChange.EDIT)
            run.pause()
            run.leave()
            run.until(base + 36_000)
            assertEquals("$pause", listOf(base, base + 10), run.syncs)
            run.job.cancel()
            runCurrent()
        }
    }

    @Test fun aPlanThatBecameActiveAgainSyncsWhenTheReaderComesBackWithoutAnyPolling() = runTest {
        val run = Run(this)
        run.sync = { throw refusal(SyncPause.PLAN_ENDED) }
        run.until(10)
        run.scheduler.syncNow()
        runCurrent()
        assertEquals(listOf(0L, 10L), run.syncs)
        // Time alone reads nothing.
        run.until(20_000)
        assertEquals(0, run.accountReads)
        // Back in the window while the plan is still over: the account is read, and nothing else happens.
        run.focus()
        assertEquals(1, run.accountReads)
        assertEquals(listOf(0L, 10L), run.syncs)
        // Not again within the gap, however often the window changes.
        run.focus()
        run.open()
        assertEquals(1, run.accountReads)
        // The plan was renewed: the next return syncs, clears the pause and brings the nudge socket back.
        run.until(20_100)
        run.reactivated = { true }
        run.sync = { SyncReport() }
        run.focus()
        assertEquals(2, run.accountReads)
        assertEquals(listOf(0L, 10L, 20_100L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
        assertNotNull(run.scheduler.live.value)
        // It is an ordinary session again: a later refusal pauses it again.
        run.sync = { throw refusal(SyncPause.PLAN_ENDED) }
        run.until(20_500)
        run.nudge()
        assertEquals(SyncPause.PLAN_ENDED, ((run.scheduler.status.value as SyncStatus.Failed).failure).pause)
    }

    @Test fun aDeviceThatIsNotChosenWaitsForSyncNowInsteadOfReadingTheAccountEveryTime() = runTest {
        val run = Run(this)
        run.reactivated = { true }
        run.sync = { throw refusal(SyncPause.DEVICE) }
        run.until(10)
        run.scheduler.syncNow()
        runCurrent()
        run.until(500)
        run.focus()
        assertEquals(0, run.accountReads)
        assertEquals(listOf(0L, 10L), run.syncs)
        run.sync = { SyncReport() }
        run.scheduler.syncNow()
        runCurrent()
        assertEquals(listOf(0L, 10L, 500L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)
    }

    @Test fun aFailedReadOfTheAccountIsNoReasonToSyncAndNoReasonToStop() = runTest {
        val run = Run(this)
        run.sync = { throw refusal(SyncPause.UNKNOWN) }
        run.until(10)
        run.scheduler.syncNow()
        runCurrent()
        run.reactivated = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "private words") }
        run.until(100)
        run.focus()
        assertEquals(1, run.accountReads)
        assertEquals(listOf(0L, 10L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Failed)
        // Later, with the account readable and the plan active, the return syncs.
        run.reactivated = { true }
        run.sync = { SyncReport() }
        run.until(200)
        run.focus()
        assertEquals(listOf(0L, 10L, 200L), run.syncs)
    }

    @Test fun anotherAccountsLibraryStopsItUntilTheSessionChanges() = runTest {
        val run = Run(this, session = null)
        run.sync = { throw SyncAccountException("private words") }
        run.session.value = Session("a")
        run.until(7200)
        run.focus()
        assertEquals(listOf(0L), run.syncs)
        assertEquals(listOf("open a", "close a"), run.events)
        assertEquals(0, run.published)
        run.sync = { SyncReport() }
        run.session.value = Session("b")
        runCurrent()
        assertEquals(listOf(0L, 7200L), run.syncs)
    }

    @Test fun syncNowStartsOverWhenNoSyncsAreUnderWay() = runTest {
        val run = Run(this, session = null)
        run.sync = { throw SyncAccountException("private words") }
        run.session.value = Session("a")
        run.until(60)
        assertTrue(run.scheduler.status.value is SyncStatus.Failed)
        run.sync = { SyncReport() }
        run.scheduler.requestSync()
        runCurrent()
        assertEquals(listOf(0L, 60L), run.syncs)
        assertTrue(run.scheduler.status.value is SyncStatus.Synced)

        // Nor does a client that could not be made stay that way until the session changes.
        run.connect = { throw IOException("private words") }
        run.session.value = Session("b")
        runCurrent()
        assertTrue(run.scheduler.status.value is SyncStatus.Failed)
        run.connect = {}
        run.until(120)
        run.scheduler.requestSync()
        runCurrent()
        assertEquals(listOf(0L, 60L, 120L), run.syncs)

        // While syncs are under way, it is only a signal to them.
        val opened = run.events.count { it.startsWith("open") }
        run.until(130)
        run.scheduler.requestSync()
        runCurrent()
        assertEquals(listOf(0L, 60L, 120L, 130L), run.syncs)
        assertEquals(opened, run.events.count { it.startsWith("open") })
    }

    @Test fun aClientThatCannotBeMadeLeavesTheNextSessionItsChance() = runTest {
        val run = Run(this, session = null)
        run.connect = { require(it.accountId != "a") { "private words" } }
        run.session.value = Session("a")
        run.until(600)
        assertEquals(listOf("IllegalArgumentException"), run.logged)
        run.session.value = Session("b")
        runCurrent()
        assertEquals(listOf(600L), run.syncs)
    }

    @Test fun signingOutAndClosingCutASyncShortAndCloseItsClient() = runTest {
        val run = Run(this)
        run.until(100)
        run.sync = { CompletableDeferred<SyncReport>().await() }
        run.focus()
        run.session.value = Session("b")
        runCurrent()
        assertEquals(listOf("open a", "close a", "open b"), run.events)
        // What the first had written by then is shown.
        assertEquals(1, run.published)
        run.session.value = null
        runCurrent()
        assertEquals("close b", run.events.last())
        assertEquals(2, run.published)
        run.session.value = Session("c")
        runCurrent()
        run.job.cancelAndJoin()
        assertEquals(listOf("open c", "close c"), run.events.takeLast(2))
        // The app closes: nothing is left to show it to.
        assertEquals(2, run.published)
    }

    @Test fun theLibraryIsShownAgainOnlyWhenASyncMayHaveChangedIt() = runTest {
        val run = Run(this)
        assertEquals(0, run.published)
        for ((at, report) in listOf(SyncReport(pulled = 1), SyncReport(pushed = 1), SyncReport(fullResync = true)).withIndex()) {
            run.sync = { report }
            run.until(300L * (at + 1))
            assertEquals(at + 1, run.published)
        }
        // It can have stored a page before it failed.
        run.fail(RemoteFailure.UNAVAILABLE)
        run.until(1200)
        assertEquals(4, run.published)
    }

    @Test fun aSyncThatMovedNothingButWroteTheLibraryShowsIt() = runTest {
        val run = Run(this)
        val shown = run.published
        // Such as chapters that took the read state sync held: the report counts nothing.
        run.wrote = true
        run.until(300)
        assertEquals(shown + 1, run.published)
        run.until(600)
        assertEquals(shown + 1, run.published)
    }

    @Test fun aFailureIsLoggedByNameAndOnlyWhenItIsNew() = runTest {
        val run = Run(this)
        run.fail(RemoteFailure.UNAVAILABLE)
        run.until(1200)
        assertEquals(listOf("UNAVAILABLE"), run.logged)
        run.sync = { throw IOException("private words") }
        run.until(1500)
        assertEquals(listOf("UNAVAILABLE", "IOException"), run.logged)
    }

    @Test fun aLookThatFailsKeepsWhatWasAlreadyDue() = runTest {
        val run = Run(this)
        run.until(100)
        run.look = { error("private words") }
        run.write(LocalChange.EDIT)
        // Nothing is known of this one: it goes with the next ordinary sync.
        run.until(300)
        assertEquals(listOf(0L, 300L), run.syncs)
        assertEquals(listOf("IllegalStateException"), run.logged)

        run.look = {}
        run.until(400)
        run.write(LocalChange.EDIT)
        run.look = { error("private words") }
        run.until(402)
        run.write(LocalChange.EDIT)
        run.until(405)
        assertEquals(listOf(0L, 300L, 405L), run.syncs)
    }

    @Test fun aLibraryThatCannotBeShownIsShownByALaterSyncAndLoggedOnce() = runTest {
        val run = Run(this)
        run.sync = { SyncReport(pulled = 1) }
        run.show = { error("private words") }
        run.until(900)
        assertEquals(listOf("IllegalStateException"), run.logged)
        // The next sync moves nothing, and what the earlier ones wrote is still to be shown.
        run.sync = { SyncReport() }
        run.show = {}
        run.until(1200)
        assertEquals(1, run.published)
        run.until(1500)
        assertEquals(1, run.published)
        // After it worked, a failure is news again.
        run.sync = { SyncReport(pulled = 1) }
        run.show = { error("private words") }
        run.until(1800)
        assertEquals(2, run.logged.size)
    }

    // ---- What the service says about the account ----

    @Test fun anAccountInDeletionStopsSyncAtOnceAndEndsTheSession() = runTest {
        val run = Run(this)
        run.until(100)
        val ended = ArrayList<String>()
        run.deleting = { session ->
            run.accounts.end(session.accountId)
            // Ending the session cancels the sync this is called from. What follows still runs.
            delay(1_000)
            ended += session.accountId
        }
        run.fail(RemoteFailure.ACCOUNT_DELETING)
        run.focus()
        run.until(102)
        assertEquals(listOf("a"), ended)
        assertEquals(listOf("open a", "close a"), run.events)
        val failed = SyncStatus.Failed(SyncFailure(RemoteFailure.ACCOUNT_DELETING), null)
        assertEquals(failed, run.scheduler.status.value)
        // Not a refusal that is asked about again in half an hour.
        run.write(LocalChange.EDIT)
        run.focus()
        run.until(7200)
        assertEquals(listOf(0L, 100L), run.syncs)
        assertEquals(failed, run.scheduler.status.value)
        assertEquals(listOf("ACCOUNT_DELETING"), run.logged)

        run.sync = { SyncReport() }
        run.session.value = Session("b")
        runCurrent()
        assertEquals(listOf(0L, 100L, 7200L), run.syncs)
        assertSynced(SyncReport(), run.scheduler.status.value)
        run.session.value = null
        runCurrent()
        assertEquals(SyncStatus.Off, run.scheduler.status.value)
    }

    @Test fun anAccountInDeletionStopsSyncEvenWhenItCannotBeCleanedUp() = runTest {
        val run = Run(this, session = null)
        run.deleting = { error("private words") }
        run.fail(RemoteFailure.ACCOUNT_DELETING)
        run.session.value = Session("a")
        run.until(7200)
        assertEquals(listOf(0L), run.syncs)
        assertEquals(listOf("ACCOUNT_DELETING", "IllegalStateException"), run.logged)
    }

    @Test fun anAccountThatIsNotProvisionedYetIsAskedAgainSoon() = runTest {
        val run = Run(this, session = null)
        run.fail(RemoteFailure.ACCOUNT_NOT_PROVISIONED)
        run.session.value = Session("a")
        runCurrent()
        assertEquals(SyncStatus.Failed(SyncFailure(RemoteFailure.ACCOUNT_NOT_PROVISIONED), 15_000), run.scheduler.status.value)
        run.until(105)
        assertEquals(listOf(0L, 15L, 45L, 105L), run.syncs)
        assertEquals(listOf("open a"), run.events)
        run.sync = { SyncReport() }
        run.until(225)
        assertSynced(SyncReport(), run.scheduler.status.value)
    }

    @Test fun theServiceSaysHowLongToStayAwayAndNothingHereBeatsIt() = runTest {
        val run = Run(this)
        run.until(100)
        run.sync = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 120) }
        run.focus()
        assertEquals(SyncStatus.Failed(SyncFailure(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 120), 120_000), run.scheduler.status.value)
        run.until(150)
        run.focus()
        run.write(LocalChange.EDIT)
        run.online.value = false
        runCurrent()
        run.online.value = true
        run.until(219)
        assertEquals(listOf(0L, 100L), run.syncs)
        run.sync = { SyncReport() }
        run.until(220)
        assertEquals(listOf(0L, 100L, 220L), run.syncs)
        // It held for that answer only.
        run.until(260)
        run.focus()
        assertEquals(260L, run.syncs.last())
    }

    @Test fun aShortRetryAfterKeepsTheDoublingAndALongOneHasALimit() = runTest {
        for ((seconds, expected) in listOf(1L to 15L, 0L to 15L, 86_400L to 1800L, Long.MAX_VALUE to 1800L)) {
            val start = currentTime / 1000
            val run = Run(this, session = null)
            run.sync = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = seconds) }
            run.session.value = Session("a")
            run.until(start + expected - 1)
            assertEquals("$seconds", listOf(0L), run.syncs.map { it - start })
            run.until(start + expected)
            assertEquals("$seconds", listOf(0L, expected), run.syncs.map { it - start })
            run.job.cancelAndJoin()
        }
    }

    @Test fun aFullAccountSaysWhatIsFull() = runTest {
        val run = Run(this, session = null)
        run.sync = { throw SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "private words", quotaCode = "novels") }
        run.session.value = Session("a")
        runCurrent()
        assertEquals(SyncStatus.Failed(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, "novels"), null), run.scheduler.status.value)
        assertNull(run.scheduler.live.value)
    }

    @Test fun anotherAccountsLibraryIsAQuestionForTheUser() = runTest {
        val run = Run(this, session = null)
        val switch = AccountSwitch("a", "b", novels = 3, importedBooks = 1)
        run.sync = { throw AccountChoiceRequiredException(switch) }
        run.session.value = Session("b")
        run.until(7200)
        run.focus()
        assertEquals(listOf(0L), run.syncs)
        assertEquals(SyncStatus.ChoiceRequired(switch), run.scheduler.status.value)
        assertEquals(0, run.published)

        // The answer is given with sync paused, and sync starts over after it.
        run.sync = { SyncReport() }
        run.scheduler.paused {}
        runCurrent()
        assertEquals(listOf(0L, 7200L), run.syncs)
        assertSynced(SyncReport(), run.scheduler.status.value)
    }

    @Test fun syncNowAsSoonAsTheQuestionShowsAsksAgain() = runTest {
        val run = Run(this, session = null)
        val switch = AccountSwitch("a", "b", novels = 3, importedBooks = 1)
        run.sync = { throw AccountChoiceRequiredException(switch) }
        // The window asks at the first moment it sees the question, while these turns still wind down.
        backgroundScope.launch {
            run.scheduler.status.first { it is SyncStatus.ChoiceRequired }
            run.sync = { throw AccountChoiceRequiredException(switch.copy(novels = 4)) }
            run.scheduler.requestSync()
        }
        run.session.value = Session("b")
        run.until(10)
        assertEquals(listOf(0L, 0L), run.syncs)
        assertEquals(SyncStatus.ChoiceRequired(switch.copy(novels = 4)), run.scheduler.status.value)
    }

    @Test fun whatWasShownEndsWithItsSessionAlsoInOfflineMode() = runTest {
        val run = Run(this, session = null)
        run.sync = { throw AccountChoiceRequiredException(AccountSwitch("a", "b", 1, 0)) }
        run.session.value = Session("b")
        runCurrent()
        run.online.value = false
        // The user answers offline: the question is gone, and its answer waits for the network.
        run.scheduler.paused {}
        runCurrent()
        assertEquals(SyncStatus.Waiting, run.scheduler.status.value)

        run.fail(RemoteFailure.ACCOUNT_DELETING)
        run.deleting = { run.accounts.end(it.accountId) }
        run.online.value = true
        runCurrent()
        assertEquals(RemoteFailure.ACCOUNT_DELETING, (run.scheduler.status.value as SyncStatus.Failed).failure.reason)
        run.online.value = false
        run.session.value = Session("c")
        runCurrent()
        assertEquals(SyncStatus.Waiting, run.scheduler.status.value)
        run.sync = { SyncReport(pulled = 1) }
        run.online.value = true
        runCurrent()
        assertSynced(SyncReport(pulled = 1), run.scheduler.status.value)
        run.online.value = false
        run.session.value = Session("d")
        runCurrent()
        assertEquals(SyncStatus.Waiting, run.scheduler.status.value)
    }

    @Test fun nothingSyncsWhilePaused() = runTest {
        val run = Run(this)
        run.until(100)
        var cut = false
        run.sync = { try { awaitCancellation() } finally { cut = true } }
        run.focus()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val order = ArrayList<String>()
        launch { run.scheduler.paused { assertTrue(cut); order += "first"; first.await() } }
        launch { run.scheduler.paused { order += "second"; second.await() } }
        runCurrent()
        run.sync = { SyncReport() }
        run.session.value = Session("b")
        run.focus()
        run.until(1000)
        assertEquals(listOf("first"), order)
        first.complete(Unit)
        run.until(2000)
        // One after another, and nothing in between.
        assertEquals(listOf("first", "second"), order)
        assertEquals(listOf(0L, 100L), run.syncs)
        second.complete(Unit)
        runCurrent()
        assertEquals(listOf(0L, 100L, 2000L), run.syncs)
        assertEquals("open b", run.events.last())

        // One that fails does not leave sync stopped.
        assertTrue(runCatching { run.scheduler.paused { error("private words") } }.isFailure)
        runCurrent()
        assertEquals(4, run.syncs.size)
    }

    // ---- What the library tells it ----

    @Test fun aWriteThatFailsAfterItWasCommittedIsStillSignalled() {
        var fail = false
        val library = LocalLibrary(temp.newFolder().toPath()) { if (fail && it == StorageCheckpoint.AFTER_COMMIT) throw IOException("Lost") }
        library.use {
            val before = library.writes.value
            fail = true
            try {
                library.createCategory("Kept")
                throw AssertionError("The write did not fail")
            } catch (_: IOException) {
            }
            fail = false
            assertEquals(listOf("Kept"), library.categories().map { it.name })
            assertTrue(library.writes.value > before)
        }
    }

    @Test fun theLibrarySaysWhatWaitsForSync() = runTest {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.library.use { library ->
            val database = DesktopSyncDatabase(library)
            rows.save(Book(1, chapters = listOf(1)))
            // Sync is not set up: there is nothing to note a change in.
            assertNull(library.localChange())
            val before = library.writes.value
            database.transaction { DesktopLibraryMirror().install(it) }
            assertEquals(before, library.writes.value)
            database.transaction { it.execute("DELETE FROM sync_changes") }

            rows.setRead(1, 1, read = true)
            assertTrue(library.writes.value > before)
            assertEquals(LocalChange.CHAPTERS, library.localChange())
            rows.chapter(1, 2)
            assertEquals(LocalChange.CHAPTERS, library.localChange())
            rows.exec("UPDATE books SET user_rating = 5")
            assertEquals(LocalChange.EDIT, library.localChange())
        }
    }

    @Test fun whatASyncWroteIsShown() = runTest {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val model = desktopReaderModel(rows.library, "test", AtomicBoolean(false))
        try {
            assertEquals(emptyList<SavedBook>(), model.state.value.library)
            val shelf = rows.category("Theirs")
            rows.save(Book(1, category = shelf, rating = 7))
            model.publishSyncedLibrary()
            assertEquals(listOf("Theirs"), model.state.value.categories.map { it.name })
            assertEquals(listOf(7), model.state.value.library.map { it.userRating })
        } finally {
            model.close()
        }
        // Too late to show anything, and the library is closed.
        model.publishSyncedLibrary()
    }

    @Test fun theOpenBookShowsWhatASyncWrote() = runBlocking {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val key = rows.save(Book(1, chapters = listOf(1, 2)))
        val model = desktopReaderModel(rows.library, "test", AtomicBoolean(false))
        try {
            model.openSaved(checkNotNull(rows.library.book(key)))
            withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
            rows.setRead(1, 2, read = true)
            rows.exec("UPDATE books SET user_rating = 8")
            model.publishSyncedLibrary()
            val book = checkNotNull(model.state.value.book)
            assertEquals(setOf("/c/2"), book.readChapters)
            assertEquals(8, book.userRating)
        } finally {
            model.close()
        }
    }

    /**
     * Sync brought Android's copy of a novel this computer stored under the source's full spelling of its
     * listing URL. The open copy is not folded under the window; the next sync after it is closed folds it.
     */
    @Test fun anOpenOlderCopyIsFoldedOnlyOnceItIsClosed() = runBlocking {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val library = rows.library
        val inFull = rows.saveRaw("https://site.test/n/1", "Novel 1", null, null, chapters = listOf("/c/1", "/c/2"))
        rows.markRead(inFull, "/c/2", 1_000L)
        val listing = rows.saveRaw("/n/1", "Novel 1", null, null)
        val model = desktopReaderModel(library, "test", AtomicBoolean(false))
        try {
            for (open in listOf(inFull, listing)) {
                model.openSaved(checkNotNull(library.book(open)))
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy && it.book?.key == open } }
                // Nothing runs: only the open book keeps the fold back.
                assertFalse(model.state.value.busy)
                model.publishSyncedLibrary()
                assertEquals(open, model.state.value.book?.key)
                assertNotNull(library.book(inFull))
                assertNotNull(library.book(listing))
                // Library opens once the book's own load is done.
                withTimeout(5_000) {
                    while (model.state.value.view != View.LIBRARY || model.state.value.busy) {
                        model.showLibrary()
                        delay(10)
                    }
                }
            }
            assertNull(model.state.value.book)
            model.publishSyncedLibrary()
            assertNull(library.book(inFull))
            assertEquals(setOf("/c/2"), library.book(listing)?.readChapters)
            assertEquals(listOf(listing), model.state.value.library.map { it.key })
        } finally {
            model.close()
        }
    }

    /** A model that updates [Busy.shelf], or the whole library, and downloads from that shelf. Neither ends by itself. */
    private inner class Busy : AutoCloseable {
        private val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val shelf = rows.category("Private")
        private val downloading = CompletableDeferred<Unit>()
        val downloadStopped = CompletableDeferred<Unit>()
        val model = desktopReaderModel(rows.library, "1.6.0", AtomicBoolean(true), cacheImages = {
            downloading.complete(Unit)
            try { awaitCancellation() } finally { downloadStopped.complete(Unit) }
        })

        suspend fun start(updating: Long?) {
            val source = sourceIdFor("io.grimoire.extension.queuefixture")
            val key = NovelKey(source, "/slow")
            rows.library.remember(key, Novel(key.url, "Slow", Language.EN), listOf(Chapter("/c/1", "Chapter 1")))
            rows.exec("UPDATE books SET favorite = 1, category_id = ?", shelf)
            model.load(queueFixtureManifest(temp.newFolder().toPath()))
            withTimeout(5_000) { model.state.first { st -> !st.busy && st.sources.any { it.sourceId == source } } }
            model.updateLibrary(updating)
            model.bulkDownloadBooks(listOf(key))
            withTimeout(5_000) {
                downloading.await()
                model.state.first { it.libraryUpdate?.current == "Slow" && !it.busy }
            }
        }

        fun hiddenElsewhere() {
            rows.exec("UPDATE categories SET is_hidden = 1")
            model.publishSyncedLibrary()
        }

        override fun close() = runBlocking { model.close() }
    }

    @Test fun aShelfAnotherDeviceHidStopsUpdatingAndDownloading() = runBlocking {
        Busy().use { busy ->
            busy.start(busy.shelf)
            // A sync that hides nothing leaves both running.
            busy.model.publishSyncedLibrary()
            delay(100)
            assertFalse(busy.downloadStopped.isCompleted)
            assertNotNull(busy.model.state.value.libraryUpdate)

            busy.hiddenElsewhere()
            withTimeout(5_000) {
                busy.downloadStopped.await()
                busy.model.state.first { it.libraryUpdate == null }
            }
            assertEquals(true, busy.model.state.value.lastLibraryUpdate?.cancelled)
        }
    }

    @Test fun aShelfHiddenElsewhereGoesOnWhileHiddenShelvesAreUnlocked() = runBlocking {
        Busy().use { busy ->
            busy.start(busy.shelf)
            busy.model.unlockHiddenShelves("123456", create = true)
            withTimeout(5_000) { busy.model.state.first { it.hiddenShelvesUnlocked && !it.busy } }
            busy.hiddenElsewhere()
            delay(100)
            assertFalse(busy.downloadStopped.isCompleted)
            assertEquals("Slow", busy.model.clientState().libraryUpdate?.current)
        }
    }

    @Test fun anUpdateOfTheWholeLibraryGoesOnAndNamesNoNovelOfAHiddenShelf() = runBlocking {
        Busy().use { busy ->
            busy.start(null)
            busy.hiddenElsewhere()
            withTimeout(5_000) { busy.downloadStopped.await() }
            delay(100)
            val shown = busy.model.clientState()
            assertNotNull(shown.libraryUpdate)
            assertNull(shown.libraryUpdate?.current)
            assertEquals(emptyList<SavedBook>(), shown.library)
        }
    }

    private fun assertSynced(expected: SyncReport, actual: SyncStatus, sendsInMillis: Long? = null) {
        val synced = actual as? SyncStatus.Synced ?: throw AssertionError("Expected SyncStatus.Synced, got $actual")
        assertEquals(expected, synced.report)
        assertEquals(sendsInMillis, synced.sendsInMillis)
    }

    @Test fun offlineEditThenUnavailableThenReconnectNudgePushesWithoutManualSyncNow() = runTest {
        val run = Run(this)
        val initialSyncedAt = (run.scheduler.status.value as SyncStatus.Synced).syncedAt
        assertNotNull(initialSyncedAt)

        // Local edit goes to outbox and fails with UNAVAILABLE (network blip while online flag stays true).
        run.until(10)
        run.fail(RemoteFailure.UNAVAILABLE)
        run.unsent = true
        run.write(LocalChange.EDIT)
        run.until(15)
        assertTrue(run.scheduler.status.value is SyncStatus.Failed)
        assertEquals(listOf(0L, 15L), run.fullSyncs)
        assertEquals(emptyList<Long>(), run.fetchCalls)

        // Network recovers and WebSocket reconnect fires nudged(): must promote to full sync(), not pull-only fetch().
        run.until(20)
        run.sync = { run.unsent = false; SyncReport(pushed = 1) }
        run.nudge()
        assertEquals(listOf(0L, 15L, 20L), run.fullSyncs)
        assertEquals(emptyList<Long>(), run.fetchCalls)
        val after = run.scheduler.status.value as SyncStatus.Synced
        assertEquals(SyncReport(pushed = 1), after.report)
        assertEquals(initialSyncedAt!! + 20_000L, after.syncedAt)
    }

    @Test fun focusRetriesImmediatelyWhileFailedIgnoringFocusGap() = runTest {
        val run = Run(this)
        run.until(10)
        run.fail(RemoteFailure.UNAVAILABLE)
        run.unsent = true
        run.write(LocalChange.EDIT)
        run.until(15)
        assertTrue(run.scheduler.status.value is SyncStatus.Failed)

        // Focus arrives only 5s after the failure (well inside the 30s focusGap) and must retry immediately.
        run.until(20)
        run.sync = { run.unsent = false; SyncReport(pushed = 1) }
        run.focus()
        assertEquals(listOf(0L, 15L, 20L), run.fullSyncs)
        assertEquals(emptyList<Long>(), run.fetchCalls)
        assertSynced(SyncReport(pushed = 1), run.scheduler.status.value)
    }

    @Test fun lastSyncedAtStaysPutWhileUnsentEditsRemainDuringPeekOrSendHold() = runTest {
        val run = Run(this)
        val t0 = (run.scheduler.status.value as SyncStatus.Synced).syncedAt!!

        // Edit waits for its 5s debounce; an open-chapter latest() peek pulls without advancing lastSyncedAt
        // and leaves changesDue armed so the edit still pushes at t=15.
        run.until(10)
        run.unsent = true
        run.write(LocalChange.EDIT)
        run.until(12)
        run.fetch = { SyncReport(pulled = 1) }
        val peeked = backgroundScope.launch { assertTrue(run.scheduler.latest()) }
        runCurrent()
        assertTrue(peeked.isCompleted)
        assertEquals(listOf(12L), run.fetchCalls)
        assertEquals(listOf(0L), run.fullSyncs)
        assertEquals(t0, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)

        run.sync = { run.unsent = false; SyncReport(pushed = 1) }
        run.until(15)
        assertEquals(listOf(0L, 15L), run.fullSyncs)
        assertEquals(t0 + 15_000L, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)

        // During a server send-hold, pull-only fetches keep lastSyncedAt put once edits wait.
        // At t=20 no local edits wait yet, so that clean nudge advances lastSyncedAt to t0 + 20s;
        // at t=40 an edit is waiting, so the pull-only nudge must NOT advance lastSyncedAt past t0 + 20s.
        run.until(20)
        run.sendingHeldFor = 120_000L
        run.nudge()
        assertEquals(t0 + 20_000L, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)
        run.until(30)
        run.unsent = true
        run.write(LocalChange.EDIT)
        run.until(40)
        run.sendingHeldFor = 100_000L
        run.nudge()
        assertEquals(listOf(12L, 20L, 40L), run.fetchCalls)
        assertEquals(t0 + 20_000L, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)

        run.sendingHeldFor = null
        run.until(140)
        assertEquals(listOf(0L, 15L, 140L), run.fullSyncs)
        assertEquals(t0 + 140_000L, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)
    }

    @Test fun localChangeSeesUnsentOutboxAndHiddenLockRows() = runTest {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.library.use { library ->
            val database = DesktopSyncDatabase(library)
            database.transaction { DesktopLibraryMirror().install(it) }
            database.transaction { it.execute("DELETE FROM sync_changes") }
            assertNull(library.localChange())

            // Non-rejected NOVEL row in sync_outbox reports EDIT; rejected row is ignored.
            database.transaction {
                it.execute(
                    "INSERT INTO sync_outbox(kind, record, edit, hlc) VALUES('NOVEL', 'n1', '{}', '0-0-d')",
                )
            }
            assertEquals(LocalChange.EDIT, library.localChange())
            database.transaction { it.execute("UPDATE sync_outbox SET rejection = 'invalid'") }
            assertNull(library.localChange())
            database.transaction { it.execute("DELETE FROM sync_outbox") }

            // CHAPTER_STATE progress-only row reports CHAPTERS; explicit read mark reports EDIT.
            database.transaction {
                it.execute(
                    "INSERT INTO sync_outbox(kind, record, edit, hlc) VALUES('CHAPTER_STATE', 'c1', '{\"progress\":{\"fraction\":0.5}}', '0-0-d')",
                )
            }
            assertEquals(LocalChange.CHAPTERS, library.localChange())
            database.transaction {
                it.execute(
                    "INSERT INTO sync_outbox(kind, record, edit, hlc) VALUES('CHAPTER_STATE', 'c2', '{\"read\":{\"read\":true,\"cause\":\"EXPLICIT\"}}', '0-0-d')",
                )
            }
            assertEquals(LocalChange.EDIT, library.localChange())
            database.transaction { it.execute("DELETE FROM sync_outbox") }

            // Non-rejected hidden lock outbox row reports EDIT; rejected row is ignored.
            database.transaction {
                it.execute(
                    "INSERT INTO sync_hidden_lock_outbox(id, enabled, pin, hlc) VALUES(1, 1, '1234', '0-0-d')",
                )
            }
            assertEquals(LocalChange.EDIT, library.localChange())
            database.transaction { it.execute("UPDATE sync_hidden_lock_outbox SET rejection = 'invalid'") }
            assertNull(library.localChange())
        }
    }

    @Test fun realEngineOfflineEditPushesOnReconnectNudgeAndLastSyncedAtStaysTruthful() = runBlocking {
        val service = FakeSyncService()
        val networkDown = AtomicBoolean(false)
        val remote = object : io.grimoire.reading.sync.SyncRemote by service.remote {
            override suspend fun register(deviceId: String, device: io.grimoire.reading.sync.SyncDevice) {
                if (networkDown.get()) throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "offline")
                service.remote.register(deviceId, device)
            }
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<io.grimoire.reading.sync.StampedEdit>,
            ): io.grimoire.reading.sync.PushResponse = push(deviceId, clientToken, edits, null)
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<io.grimoire.reading.sync.StampedEdit>,
                hiddenLock: io.grimoire.reading.sync.StampedHiddenLock?,
            ): io.grimoire.reading.sync.PushResponse {
                if (networkDown.get()) throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "offline")
                return service.remote.push(deviceId, clientToken, edits, hiddenLock)
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): io.grimoire.reading.sync.PullResponse {
                if (networkDown.get()) throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "offline")
                return service.remote.pull(deviceId, cursor, limit)
            }
        }

        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val rows = LibraryRows(library)
            val key = rows.save(Book(1, rating = 6))
            val database = DesktopSyncDatabase(library)
            val mirror = DesktopLibraryMirror()
            val store = io.grimoire.reading.sync.SqlSyncStore(database, mirror)
            val engine = io.grimoire.reading.sync.SyncEngine("owner", syncDevice("1.0"), store, remote)
            database.transaction { LibraryAccount(it).claim("owner"); mirror.install(it) }
            store.seedInChunks(step = mirror::seed)

            val session = MutableStateFlow<SyncSession?>(Session("owner"))
            val online = MutableStateFlow(true)
            val accounts = object : SyncAccounts {
                override val session = session
                override suspend fun end(accountId: String) { session.value = null }
                override suspend fun locate() = Unit
            }
            var fullCount = 0
            var fetchCount = 0
            val wall = java.util.concurrent.atomic.AtomicLong(1_700_000_000_000L)
            val scheduler = SyncScheduler(
                accounts,
                connect = {
                    object : SyncClient {
                        override suspend fun sync(): SyncReport { fullCount++; return engine.sync() }
                        override suspend fun fetch(): SyncReport? { fetchCount++; return engine.fetch() }
                        override suspend fun deviceId() = database.transaction { LibraryAccount(it).deviceId("owner") }
                        override fun takeLibraryWritten() = mirror.takeWritten()
                        override suspend fun unsent() = store.transaction {
                            sendable(1).isNotEmpty() || pendingHiddenLock()?.let { it.rejection == null } == true
                        }
                        override fun close() = Unit
                    }
                },
                online = online,
                writes = library.writes,
                waiting = library::localChange,
                publish = {},
                deleting = {},
                times = SyncTimes(edit = 50L, retry = 60_000L, ordinary = 300_000L),
                wallClock = { wall.addAndGet(1_000L) },
                log = {},
            )
            val job = launch { scheduler.run() }
            try {
                val initial = withTimeout(5_000) { scheduler.status.first { it is SyncStatus.Synced } } as SyncStatus.Synced
                assertEquals(1, fullCount)
                assertEquals(0, fetchCount)
                val initialSyncedAt = checkNotNull(initial.syncedAt)
                val novelRef = io.grimoire.reading.sync.RecordRef(
                    io.grimoire.reading.sync.RecordKind.NOVEL,
                    io.grimoire.reading.sync.SyncIds.novelId(key.sourceId, key.url),
                )
                assertEquals(6, (service.record(novelRef) as io.grimoire.reading.sync.SyncRecord.Novel).rating)

                // Network drops while online toggle stays true; user changes rating to 9.
                networkDown.set(true)
                library.updateBookMetadata(key) { it.copy(userRating = 9) }
                withTimeout(5_000) { scheduler.status.first { it is SyncStatus.Failed } }
                // sync_changes drained into sync_outbox by failed SyncEngine.sync(), yet localChange() still sees it!
                assertEquals(0L, rows.long("SELECT COUNT(*) FROM sync_changes"))
                assertEquals(1L, rows.long("SELECT COUNT(*) FROM sync_outbox WHERE rejection IS NULL"))
                assertEquals(LocalChange.EDIT, library.localChange())
                assertEquals(6, (service.record(novelRef) as io.grimoire.reading.sync.SyncRecord.Novel).rating)

                // Network returns and nudge socket reconnects (calling nudged()) — NO manual syncNow()!
                networkDown.set(false)
                scheduler.nudged()
                val synced = withTimeout(5_000) { scheduler.status.first { it is SyncStatus.Synced } } as SyncStatus.Synced

                // Rating 9 pushed automatically without syncNow(); outbox drained; syncedAt advanced.
                assertEquals(0L, rows.long("SELECT COUNT(*) FROM sync_outbox"))
                assertEquals(9, (service.record(novelRef) as io.grimoire.reading.sync.SyncRecord.Novel).rating)
                assertTrue(synced.syncedAt!! > initialSyncedAt)
                assertEquals(0, fetchCount)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun failingUnsentCheckLogsAndNeverAdvancesLastSyncedAtOrKeepsNudgePullOnly() = runTest {
        val run = Run(this)
        val t0 = (run.scheduler.status.value as SyncStatus.Synced).syncedAt!!

        // If waiting() throws when settling a sync or deciding nudge mode, treat as unsent and log the failure name.
        run.until(10)
        run.look = { error("db busy") }
        run.nudge()
        assertEquals(listOf(0L, 10L), run.fullSyncs)
        assertEquals(emptyList<Long>(), run.fetchCalls)
        assertEquals(t0, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)
        assertEquals(listOf("IllegalStateException"), run.logged)

        // Once the check recovers with zero unsent edits, lastSyncedAt advances again.
        run.look = {}
        run.until(20)
        run.nudge()
        assertEquals(t0 + 20_000L, (run.scheduler.status.value as SyncStatus.Synced).syncedAt)
    }
}
