package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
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

    private class Session(override val account: String) : SyncSession {
        override val endpoint = "https://sync.test"
        override suspend fun token(): String? = error("Only a real client asks")
    }

    private inner class Run(private val scope: TestScope, session: SyncSession? = Session("a")) {
        val session = MutableStateFlow(session)
        val online = MutableStateFlow(true)
        val writes = MutableStateFlow(0L)
        var waiting: LocalChange? = null
        var look: () -> Unit = {}

        /** The seconds at which a sync began. */
        val syncs = ArrayList<Long>()
        val events = ArrayList<String>()
        val logged = ArrayList<String>()
        var published = 0
        var show: () -> Unit = {}

        /** What a sync does, after its notes were taken. */
        var sync: suspend () -> SyncReport = { SyncReport() }
        var connect: (SyncSession) -> Unit = {}

        private val accounts = object : SyncAccounts {
            override val session = this@Run.session
        }
        val scheduler = SyncScheduler(
            accounts,
            connect = { on ->
                connect(on)
                events += "open ${on.account}"
                object : SyncClient {
                    override suspend fun sync(): SyncReport {
                        syncs += scope.currentTime / 1000
                        waiting = null
                        return this@Run.sync()
                    }
                    override fun close() { events += "close ${on.account}" }
                }
            },
            online = online, writes = writes, waiting = { look(); waiting }, publish = { show(); published++ },
            clock = { scope.currentTime }, log = { logged += it },
        )
        val job: Job = scope.backgroundScope.launch { scheduler.run() }

        init { scope.runCurrent() }

        fun write(change: LocalChange?) {
            if (change != null && waiting != LocalChange.EDIT) waiting = change
            writes.update { it + 1 }
            scope.runCurrent()
        }

        fun focus() { scheduler.focused(); scope.runCurrent() }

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

    @Test fun aSessionThatIsOverIsAskedAgainAtTheOrdinaryTime() = runTest {
        val run = Run(this)
        run.fail(RemoteFailure.SIGNED_OUT)
        run.until(300)
        run.write(LocalChange.EDIT)
        run.until(599)
        assertEquals(listOf(0L, 300L), run.syncs)
        run.until(600)
        assertEquals(listOf(0L, 300L, 600L), run.syncs)
    }

    @Test fun aRefusalWaitsHalfAnHourWhateverHappens() = runTest {
        val failures = listOf(RemoteFailure.QUOTA_EXCEEDED, RemoteFailure.INVALID, RemoteFailure.ACCOUNT_UNAVAILABLE)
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

    @Test fun aClientThatCannotBeMadeLeavesTheNextSessionItsChance() = runTest {
        val run = Run(this, session = null)
        run.connect = { require(it.account != "a") { "private words" } }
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
}
