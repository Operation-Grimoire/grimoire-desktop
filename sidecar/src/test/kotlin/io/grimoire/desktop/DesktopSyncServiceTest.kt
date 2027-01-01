package io.grimoire.desktop

import io.grimoire.reading.sync.AccountStatus
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Two desktop installs and the sync service itself. Nothing stands in for a part: each install has a
 * library on disk, the mirror, the SQL store, the engine, the HTTP remote and the app's HTTP client.
 * Only the sign-in is missing: the token is the one the service's local build prints.
 *
 * The scenario is the one of Android's `LibrarySyncServiceTest` (Operation-Grimoire/grimoire).
 * Runs only where `GRIMOIRE_SYNC_SERVICE` names the service's local build; see README, "Sync".
 */
class DesktopSyncServiceTest {
    @get:Rule val temp = TemporaryFolder()

    private var service: LocalSyncService? = null
    private val opened = ArrayList<AutoCloseable>()

    @Before fun start() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        service = LocalSyncService.start()
    }

    @After fun stop() {
        opened.asReversed().forEach { it.close() }
        service?.close()
    }

    /** An install signed in to the one account the service has. */
    private inner class Install : LibraryRows(LocalLibrary(temp.newFolder().toPath()).also { opened += it }) {
        private val session = object : SyncSession {
            override val accountId = "owner"
            override val endpoint = checkNotNull(service).endpoint
            override suspend fun idToken(forceRefresh: Boolean) = checkNotNull(service).token
        }
        val client = DesktopSyncClient(library, session, syncDevice("1.0"), { true }).also { opened += it }

        /** A sync in which the service took every edit. */
        fun synced(): SyncReport = runBlocking { client.sync() }.also { assertEquals(0, it.rejected) }

        /** The app's own scheduler over this install, which decides by itself when to sync. Its window is never focused. */
        fun scheduler(model: ReaderModel, times: SyncTimes) = DesktopSync(
            object : SyncAccounts {
                override val session = MutableStateFlow<SyncSession?>(this@Install.session)
                override suspend fun end(accountId: String) { session.value = null }
            },
            library, model, AtomicBoolean(true), "1.0", times,
        )

        fun categoryRow(name: String): Long = checkNotNull(long("SELECT id FROM categories WHERE name = ?", name))

        /** Nothing waits to be collected or sent. */
        fun assertQuiet() {
            assertEquals(emptyList<String>(), notes())
            assertEquals(0L, long("SELECT COUNT(*) FROM sync_outbox"))
        }
    }

    @Test fun twoInstallsConvergeAfterOfflineEditsOnBoth() {
        val a = Install()
        val b = Install()
        val hourAgo = System.currentTimeMillis() - 3_600_000
        // Two `Char`s each, and more of them than the service takes in a title.
        val long = "𝔊".repeat(600)
        val cut = "𝔊".repeat(500)

        // Each has a library before it has sync. The first holds text the service would refuse as it is.
        val fantasy = a.category("Fantasy", 1)
        val one = a.saveRaw("/n/1", long, "", "", NovelOverrides(title = "Mine"), fantasy, 8, listOf("/c/1", "/c/2"))
        a.markRead(one, "/c/1", hourAgo)
        a.save(Book(2))
        a.save(Book(3, favorite = false))
        val later = b.category("Later", hidden = true)
        b.save(Book(2, category = later, rating = 3))
        b.chapter(2, 1, read = true, firstReadAt = hourAgo + 60_000)
        b.save(Book(4))

        // The open category goes separately at the earliest time. Both edits still pull as one book.
        assertEquals(SyncReport(completedPull = true, pushed = 5, pulled = 4, fullResync = true), a.synced())
        // The second looks at the account before it says what was read there: the book that both have comes again after its push.
        assertEquals(SyncReport(completedPull = true, pushed = 4, pulled = 8, fullResync = true), b.synced())
        assertEquals(SyncReport(completedPull = true, pulled = 4), a.synced())
        val merged = listOf(
            "novel /n/1|Fantasy|8|Mine|null|$cut", "novel /n/2|Later|3|null|null|Novel 2", "novel /n/4|null|null|null|null|Novel 4",
            "category Fantasy|1|0", "category Later|0|1",
        )
        assertEquals(merged + listOf("chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|0|null"), a.library().map { it.replace(long, cut) })
        assertEquals(merged + "chapter /n/2/c/1|1|${hourAgo + 60_000}", b.library())
        // The row keeps the title the service took the start of.
        assertEquals(long, a.library.book(one)?.novel?.title)

        // Each fetches the chapters of what came from the other, and the user goes on with both offline.
        a.chapter(2, 1)
        a.chapter(1, 3)
        a.setRead(1, 3, read = true, firstReadAt = hourAgo + 120_000)
        a.exec("UPDATE books SET user_rating = 9, override_author = 'Me' WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET category_id = ? WHERE novel_url = '/n/2'", fantasy)
        a.exec("DELETE FROM categories WHERE id = ?", a.categoryRow("Later"))
        a.save(Book(5))
        // What the second does to the same rating is the later of the two.
        Thread.sleep(20)
        for (c in 1..3) b.chapter(1, c)
        b.setRead(1, 2, read = true, firstReadAt = hourAgo + 180_000)
        b.exec("UPDATE books SET user_rating = 6 WHERE novel_url = '/n/1'")
        b.exec("UPDATE categories SET name = 'Fiction', sort_order = 5 WHERE id = ?", b.categoryRow("Fantasy"))
        b.exec("UPDATE books SET favorite = 0 WHERE novel_url = '/n/4'")

        a.synced()
        b.synced()
        a.synced()
        val converged = listOf(
            "novel /n/1|Fiction|6|Mine|Me|$cut", "novel /n/2|Fiction|3|null|null|Novel 2", "novel /n/5|null|null|null|null|Novel 5",
            "category Fiction|5|0",
            "chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|1|${hourAgo + 180_000}", "chapter /n/1/c/3|1|${hourAgo + 120_000}",
            "chapter /n/2/c/1|1|${hourAgo + 60_000}",
        )
        assertEquals(converged, a.library().map { it.replace(long, cut) })
        assertEquals(converged, b.library())

        // Nothing either wrote for sync comes back as a change of its own.
        for (install in listOf(a, b)) {
            assertEquals(SyncReport(completedPull = true), install.synced())
            install.assertQuiet()
        }
    }

    @Test fun theAccountListsItsDevicesAndGivesACopy() = runBlocking {
        val a = Install()
        val b = Install()
        a.save(Book(1, category = a.category("Fantasy"), rating = 8, chapters = listOf(1)))
        a.setRead(1, 1, read = true, firstReadAt = System.currentTimeMillis() - 60_000)
        a.synced()
        val account = a.client.account
        val held = account.getAccount()
        assertEquals(AccountStatus.ACTIVE, held.status)
        assertEquals(listOf(1L, 1L, 1L, 1L), held.usage.let { listOf(it.novels, it.categories, it.chapterStates, it.devices) })
        assertEquals(listOf(account.thisDevice()), account.listDevices().devices.map { it.id })

        // Any computer signed in to the account gets the same copy, and one that does not sync stays off the list.
        val copy = account.export()
        assertEquals(listOf("/n/1" to 8), copy.novels.map { it.novelUrl to it.rating })
        assertEquals(listOf("Fantasy"), copy.categories.map { it.name })
        assertEquals(listOf(true), copy.chapterStates.map { it.read })
        assertNull(b.client.account.thisDevice())
        assertEquals(copy.records, b.client.account.export().records)
        assertEquals(1, account.listDevices().devices.size)

        // A device that was taken off the list registers again with its next sync.
        account.unregister()
        assertEquals(emptyList<String>(), account.listDevices().devices.map { it.id })
        a.save(Book(2))
        a.synced()
        assertEquals(1, account.listDevices().devices.size)
    }

    @Test fun twoInstallsConvergeThroughTheirSchedulers() {
        val a = Install()
        val b = Install()
        val hourAgo = System.currentTimeMillis() - 3_600_000
        a.save(Book(1, category = a.category("Fantasy"), chapters = listOf(1)))
        b.save(Book(2))
        // Offline by the flag sources read, which is not the one given to sync: nothing else reaches for a network.
        val models = listOf(a, b).map { desktopReaderModel(it.library, "test", AtomicBoolean(false)) }
        val times = SyncTimes(ordinary = 500, chapters = 200, edit = 50, retry = 100)

        /** Waits for what [read] gives to become [expected]. Nobody asks either install to sync. */
        suspend fun <T> becomes(expected: T, read: () -> T) {
            withTimeoutOrNull(30_000) { while (read() != expected) delay(20) }
            assertEquals(expected, read())
        }
        runBlocking {
            val running = listOf(a, b).zip(models) { install, model ->
                launch(Dispatchers.Default) { install.scheduler(model, times).run() }
            }
            try {
                val novels = listOf("novel /n/1|Fantasy|null|null|null|Novel 1", "novel /n/2|null|null|null|null|Novel 2", "category Fantasy|0|0")
                becomes(novels + "chapter /n/1/c/1|0|null") { a.library() }
                becomes(novels) { b.library() }

                // Its source gives the second the chapters of what came from the first, and both go on.
                b.chapter(1, 1)
                b.setRead(1, 1, read = true, firstReadAt = hourAgo)
                b.exec("UPDATE categories SET name = 'Fiction'")
                a.exec("UPDATE books SET user_rating = 9 WHERE novel_url = '/n/2'")
                val converged = listOf(
                    "novel /n/1|Fiction|null|null|null|Novel 1", "novel /n/2|null|9|null|null|Novel 2", "category Fiction|0|0",
                    "chapter /n/1/c/1|1|$hourAgo",
                )
                for (install in listOf(a, b)) becomes(converged) { install.library() }
                // The window of each shows what came from the other.
                for (model in models) {
                    becomes(listOf("Fiction")) { model.state.value.categories.map { it.name } }
                    becomes(mapOf("/n/1" to null, "/n/2" to 9)) { model.state.value.library.associate { it.key.url to it.userRating } }
                }
                for (install in listOf(a, b)) becomes(0L) { install.long("SELECT COUNT(*) FROM sync_outbox") }
            } finally {
                running.forEach { it.cancelAndJoin() }
                models.forEach { it.close() }
            }
        }
    }
}
