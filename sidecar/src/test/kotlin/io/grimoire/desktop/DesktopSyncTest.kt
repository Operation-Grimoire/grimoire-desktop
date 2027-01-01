package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [DesktopSync] with a whole install behind it: library, window model, scheduler and HTTP client. The
 * service is a server on this computer that takes every edit and has one novel for `acct_b`.
 */
class DesktopSyncTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val server = MockWebServer()

    private val opened = ArrayList<AutoCloseable>()

    @After fun close() = opened.asReversed().forEach { it.close() }

    private class Accounts(endpoint: String) : SyncAccounts {
        override val session = MutableStateFlow<SyncSession?>(null)
        val ended = CopyOnWriteArrayList<String>()
        private val endpoint = endpoint
        fun signIn(accountId: String) { session.value = SyncSession(accountId, endpoint) { accountId } }
        override suspend fun end(accountId: String) {
            ended += accountId
            session.update { it?.takeUnless { session -> session.accountId == accountId } }
        }
    }

    /** What the service got, each with the account whose token came along. */
    private val requests = CopyOnWriteArrayList<String>()
    private val pushed = CopyOnWriteArrayList<String>()

    /** Answers instead of the service, unless it gives null. */
    @Volatile private var instead: (RecordedRequest) -> MockResponse? = { null }

    private fun serve() {
        var seq = 0
        val stored = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val account = request.getHeader("authorization")!!.removePrefix("Bearer ")
                requests += "$account ${request.method} ${request.path!!.substringBefore('?').substringBefore("/dev_")}"
                instead(request)?.let { return it }
                return when (request.method) {
                    "PUT" -> MockResponse().setBody("{}")
                    "DELETE" -> MockResponse().setResponseCode(204)
                    "GET" -> {
                        val items = ArrayList<String>()
                        if ("cursor=" !in request.path!!) {
                            if (account == "acct_b") items += novel("/theirs", ++seq)
                            stored[account]?.let { map -> synchronized(map) { items.addAll(map.values) } }
                        }
                        MockResponse().setBody("""{"changes":[${items.joinToString(",")}],"cursor":"c1","upToDate":true,"serverTime":"2026-12-15T00:00:00Z"}""")
                    }
                    else -> {
                        val results = JSONArray()
                        val accountStore = stored.computeIfAbsent(account) { LinkedHashMap() }
                        for (mutation in JSONObject(request.body.readUtf8()).getJSONArray("mutations")) {
                            val (kind, edit) = (mutation as JSONObject).let { it.keys().next().let { name -> name to it.getJSONObject(name) } }
                            val record = when (kind) {
                                "putNovel" -> "novel".also {
                                    // A category-only mutation has no membership. The service returns the complete novel.
                                    val key = "novel:" + edit.getString("novelId")
                                    val previous = synchronized(accountStore) { accountStore[key] }?.let { JSONObject(it).getJSONObject("novel") }
                                    if (previous != null) {
                                        for (field in listOf("inLibrary", "snapshot", "categoryId", "rating", "overrides")) {
                                            if (!edit.has(field)) edit.put(field, previous.opt(field))
                                        }
                                    }
                                    if (edit.optBoolean("clearCategory")) edit.remove("categoryId")
                                    if (edit.optBoolean("clearRating")) edit.remove("rating")
                                    if (!edit.has("inLibrary")) edit.put("inLibrary", false)
                                    val changed = edit.getBoolean("inLibrary") != (previous?.optBoolean("inLibrary") ?: false)
                                    edit.put("membershipRevision", (previous?.optLong("membershipRevision") ?: 0L) + if (changed) 1 else 0)
                                }
                                "putCategory" -> "category"
                                "putChapterState" -> "chapterState"
                                "putResume" -> "resume"
                                else -> error("No test sends $kind")
                            }
                            pushed += "$account ${edit.optString("novelUrl").ifEmpty { record }}"
                            // A record says what the chapter is, an edit what the reader did.
                            edit.optJSONObject("read")?.let { edit.put("read", it.getBoolean("read")) }
                            edit.put("seq", ++seq)
                            val wrapped = JSONObject().put(record, edit)
                            val key = if (record == "novel") "novel:" + edit.getString("novelId")
                            else "$record:" + (edit.optString("chapterId").ifEmpty {
                                edit.optString("categoryId").ifEmpty { edit.optString("novelId") }
                            })
                            synchronized(accountStore) { accountStore[key] = wrapped.toString() }
                            results.put(JSONObject().put("applied", JSONObject().put("record", wrapped)))
                        }
                        MockResponse().setBody(JSONObject().put("results", results).put("serverTime", "2026-12-15T00:00:00Z").toString())
                    }
                }
            }
        }
    }

    private fun novel(url: String, seq: Int) = """{"novel":{"novelId":"${SyncIds.novelId(LibraryRows.SOURCE, url)}",
        "sourceId":"${LibraryRows.SOURCE}","novelUrl":"$url","inLibrary":true,"membershipRevision":1,"snapshot":{"title":"Theirs"},
        "seq":$seq,"hlc":{"wallMillis":1,"counter":0,"deviceId":"dev_theirs"}}}"""

    private fun denied(reason: String) =
        MockResponse().setResponseCode(403).setBody("""{"__type":"AccessDeniedException","reason":"$reason"}""")

    private inner class Install(times: SyncTimes = SyncTimes(focusGap = 0, chapters = 50, edit = 50), cacheImages: suspend () -> Unit = {}) {
        val directory = temp.newFolder().toPath()
        val rows = LibraryRows(LocalLibrary(directory))
        val accounts = Accounts("http://localhost:${server.port}")
        val networkEnabled = AtomicBoolean(true)
        val model = desktopReaderModel(rows.library, "1.6.0", networkEnabled, cacheImages = { cacheImages() })
            .also { opened += AutoCloseable { runBlocking { it.close() } } }
        val sync = DesktopSync(accounts, rows.library, model, networkEnabled, "1.0", times)

        init { serve() }

        val lastSynced get() = rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'")

        /** No triggers, no notes, and every table of sync empty but the ids of the categories: the same account knows them by these. */
        fun assertOutOfSync() {
            assertEquals(0L, rows.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%sync_changes%'"))
            for (table in listOf("sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states",
                "sync_changes", "sync_history", "sync_reentry", "sync_retractions")) {
                assertEquals(table, 0L, rows.long("SELECT COUNT(*) FROM $table"))
            }
        }

        fun running(block: suspend CoroutineScope.() -> Unit) = runBlocking {
            val job = launch(Dispatchers.Default) { sync.run() }
            try { block() } finally { job.cancelAndJoin() }
        }

        suspend inline fun <reified T : SyncStatus> status(crossinline wanted: (T) -> Boolean = { true }): T =
            withTimeout(10_000) { sync.status.first { it is T && wanted(it) } as T }

        suspend fun synced(accountId: String) {
            accounts.signIn(accountId)
            withTimeout(10_000) { while (rows.text("SELECT cursor FROM sync_state WHERE account = ?", accountId) == null) delay(10) }
            status<SyncStatus.Synced>()
        }
    }

    // ---- Signing out ----

    @Test fun signOutClearsProjectedHistoryFromTheWindowEvenWithoutASession() {
        val install = Install()
        val key = install.rows.save(Book(1, chapters = listOf(1)))
        install.rows.exec(
            """INSERT INTO sync_history(source_id,novel_url,chapter_url,opened_at,seq,service_at,previous_last_read)
               VALUES(?,?,'/c/1',1000,7,1000,0)""", key.sourceId, key.url,
        )
        install.running {
            install.model.showHistory()
            withTimeout(5_000) { install.model.state.first { it.view == View.HISTORY && !it.busy } }
            assertTrue(install.model.clientState().history.single().id < 0)
            install.sync.signOutCleanup()
            assertTrue(install.model.clientState().history.isEmpty())
            install.assertOutOfSync()
        }
    }

    @Test fun signingOutKeepsTheLibraryAndForgetsTheSync() {
        val install = Install()
        install.rows.save(Book(1, rating = 8, category = install.rows.category("Shelf")))
        instead = { request -> if (request.method == "POST") MockResponse().setResponseCode(503) else null }
        install.running {
            install.accounts.signIn("acct_a")
            install.status<SyncStatus.Failed>()
            val before = install.rows.library()
            install.sync.signOutCleanup()
            assertEquals(before, install.rows.library())
            assertEquals(listOf("acct_a"), install.accounts.ended)
            install.assertOutOfSync()
            // The next sign-in is compared with it.
            assertEquals("acct_a", install.lastSynced)
            assertEquals("acct_a DELETE /v1/devices", requests.last())
            install.status<SyncStatus.Off>()

            // The same account takes up where it was, also what was never sent.
            instead = { null }
            install.rows.exec("DELETE FROM categories")
            install.synced("acct_a")
            assertEquals(listOf("acct_a /n/1"), pushed)
        }
    }

    @Test fun signingOutNeedsNeitherTheServiceNorASession() {
        val install = Install()
        install.rows.save(Book(1))
        install.running {
            install.synced("acct_a")
            instead = { MockResponse().setResponseCode(500) }
            install.sync.signOutCleanup()
            install.assertOutOfSync()

            instead = { null }
            install.synced("acct_a")
            val asked = requests.size
            // The session was gone before the user signed out.
            install.accounts.session.value = null
            install.sync.signOutCleanup()
            install.assertOutOfSync()

            install.synced("acct_a")
            install.sync.signOutCleanup(unregisterBestEffort = false)
            assertTrue(requests.drop(asked).none { "DELETE" in it })
        }
    }

    // ---- Closing ----

    @Test fun aClosingAppSendsTheLastPlaceAndNothingWhenItMayNot() {
        val install = Install(times = SyncTimes(focusGap = 0, chapters = 600_000, edit = 600_000))
        install.rows.save(Book(1, chapters = listOf(1)))
        install.rows.library.setHistoryRecording(true)
        install.model.setHistoryRecording(true)
        install.running {
            withTimeout(10_000) { install.model.state.first { it.historyRecording } }
            install.synced("acct_a")
            fun read(fraction: Double) {
                install.rows.library.position(ChapterKey(install.rows.key(1), "/c/1"), 0, 0, portable = PortableChapterProgress(fraction, 1, 0))
                install.rows.library.flush()
            }
            fun sent() = pushed.count { it == "acct_a chapterState" || it == "acct_a /n/1" }
            var before = sent()
            install.sync.finish()
            assertEquals("nothing waits", before, sent())
            read(0.4)
            install.sync.finish()
            assertTrue(sent() > before)

            // Incognito and offline mode send nothing.
            before = requests.size
            read(0.5)
            install.model.setHistoryRecording(false)
            withTimeout(10_000) { install.model.state.first { !it.historyRecording } }
            install.sync.finish()
            install.model.setHistoryRecording(true)
            withTimeout(10_000) { install.model.state.first { it.historyRecording } }
            install.networkEnabled.set(false)
            install.sync.finish()
            assertEquals(before, requests.size)
            install.networkEnabled.set(true)

            // A service that hangs holds the app back no longer than the cap, and the place stays queued.
            instead = { MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE) }
            val began = System.nanoTime()
            install.sync.finish(cap = 700)
            val took = (System.nanoTime() - began) / 1_000_000
            assertTrue("$took ms", took in 600..3_000)
            assertTrue(install.rows.long("SELECT COUNT(*) FROM sync_outbox")!! > 0)
        }
        // Signed out there is nobody to send to.
        install.accounts.session.value = null
        val asked = requests.size
        runBlocking { install.sync.finish() }
        assertEquals(asked, requests.size)
    }

    // ---- A service that asks to wait ----

    @Test fun aServiceThatAnswersNothingYetHoldsTheWholeSync() {
        val install = Install()
        install.running {
            instead = { MockResponse().setResponseCode(429).setHeader("Retry-After", "600").setBody("{}") }
            install.accounts.signIn("acct_a")
            install.status<SyncStatus.Failed> { it.retryInMillis != null }
            val state = CloudAccountRpc(null, install.sync).state.first { it.has("syncHeldUntil") }
            assertEquals("off" to true, state.getString("syncStatus") to state.getBoolean("syncHeldAll"))
        }
    }

    @Test fun editsAServiceWillNotTakeYetSurviveARestartAndGoWhenItMay() {
        val install = Install()
        install.running {
            install.synced("acct_a")
            instead = { request ->
                if (request.method != "POST") null
                else MockResponse().setResponseCode(429).setHeader("Retry-After", "36000")
                    .setBody("""{"__type":"ThrottlingException","retryAfterSeconds":36000}""")
            }
            install.rows.save(Book(1))
            val held = install.status<SyncStatus.Synced> { it.sendsInMillis != null }
            // It says when, and never leaves it for longer than half an hour.
            assertTrue(held.sendsInMillis.toString(), held.sendsInMillis!! in 1_700_000..1_800_000)
            assertEquals(1L, install.rows.long("SELECT COUNT(*) FROM sync_outbox"))
            val rpc = CloudAccountRpc(null, install.sync)
            assertFalse(rpc.state.first { it.has("syncHeldUntil") }.getBoolean("syncHeldAll"))
            // Asked again, it still takes what others changed, and sends nothing.
            val posts = requests.count { "POST" in it }
            val pulls = requests.count { "GET" in it }
            install.sync.syncNow()
            withTimeout(10_000) { while (requests.count { "GET" in it } == pulls) delay(10) }
            assertEquals(posts, requests.count { "POST" in it })
        }
        // Another run of the app, with the service back: the edit is still there, and goes.
        assertEquals(1L, install.rows.long("SELECT COUNT(*) FROM sync_outbox"))
        assertTrue(pushed.isEmpty())
        instead = { null }
        val again = DesktopSync(install.accounts, install.rows.library, install.model, install.networkEnabled, "1.0")
        runBlocking {
            val job = launch(Dispatchers.Default) { again.run() }
            withTimeout(10_000) { while (install.rows.long("SELECT COUNT(*) FROM sync_outbox") != 0L) delay(10) }
            job.cancelAndJoin()
        }
        assertEquals(listOf("acct_a /n/1"), pushed)
    }

    // ---- An account that is being deleted ----

    @Test fun anAccountInDeletionEndsSyncHereAndKeepsTheLibrary() {
        val install = Install()
        install.rows.save(Book(1, chapters = listOf(1)))
        install.running {
            install.synced("acct_a")
            install.rows.save(Book(2))
            install.rows.setRead(1, 1, read = true)
            val before = install.rows.library()
            instead = { denied("account_deleting") }
            install.sync.focused()
            val status = install.status<SyncStatus.Failed>()
            assertEquals(SyncStatus.Failed(SyncFailure(RemoteFailure.ACCOUNT_DELETING), null), status)
            withTimeout(10_000) { install.accounts.session.first { it == null } }
            assertEquals(listOf("acct_a"), install.accounts.ended)
            install.assertOutOfSync()
            assertEquals(before, install.rows.library())
            assertEquals("acct_a", install.lastSynced)
        }
    }

    @Test fun anAccountRequestThatFindsTheDeletionEndsSyncToo() {
        val install = Install()
        install.rows.save(Book(1))
        install.running {
            install.synced("acct_a")
            instead = { denied("account_deleting") }
            val failure = runCatching { install.sync.account { getAccount() } }.exceptionOrNull() as SyncRemoteException
            assertEquals(RemoteFailure.ACCOUNT_DELETING, failure.failure)
            assertNull(install.accounts.session.value)
            install.assertOutOfSync()
            // Nobody is left to ask for.
            val nobody = runCatching { install.sync.account { getAccount() } }.exceptionOrNull() as SyncRemoteException
            assertEquals(RemoteFailure.SIGNED_OUT, nobody.failure)
        }
    }

    @Test fun deletingTheAccountSignsOutAndAFailureDoesNot() {
        val install = Install()
        install.rows.save(Book(1))
        install.running {
            install.synced("acct_a")
            instead = { MockResponse().setResponseCode(503) }
            assertEquals(RemoteFailure.UNAVAILABLE, (runCatching { install.sync.deleteAccount() }.exceptionOrNull() as SyncRemoteException).failure)
            assertNotNull(install.accounts.session.value)
            assertEquals("acct_a", install.rows.text("SELECT account FROM sync_state"))

            instead = { request -> if (request.method == "DELETE") denied("account_deleting") else null }
            install.sync.deleteAccount()
            assertNull(install.accounts.session.value)
            install.assertOutOfSync()
            assertEquals(listOf("1|1|null|null|null|null"), install.rows.novels())
        }
        assertTrue("acct_a DELETE /v1/account" in requests)
    }

    // ---- Another account ----

    @Test fun anotherAccountAsksAndMergingSendsItTheLibrary() {
        val install = Install()
        install.rows.save(Book(1))
        install.rows.save(Book(2, sourceId = ANDROID_LOCAL_SOURCE_ID))
        install.running {
            install.synced("acct_a")
            install.sync.signOutCleanup()
            install.accounts.signIn("acct_b")
            val switch = install.status<SyncStatus.ChoiceRequired>().switch
            assertEquals(AccountSwitch("acct_a", "acct_b", novels = 2, importedBooks = 1), switch)
            // Nothing of the library reached the new account, and nothing here was touched.
            assertTrue(requests.none { it.startsWith("acct_b") })
            install.assertOutOfSync()

            // An answer to another question changes nothing.
            for (stale in listOf(switch.copy(accountId = "acct_c"), switch.copy(previousAccountId = "acct_c"))) {
                install.sync.choose(stale, AccountSwitchChoice.REPLACE_LOCAL_LIBRARY)
                assertEquals(2, install.rows.novels().size)
                assertEquals("acct_a", install.lastSynced)
            }

            val beforeChoice = install.model.state.value.accountEpoch
            install.sync.choose(switch, AccountSwitchChoice.MERGE_INTO_NEW_ACCOUNT)
            assertTrue(install.model.state.value.accountEpoch > beforeChoice)
            assertFalse(install.model.state.value.hiddenShelvesUnlocked)
            install.status<SyncStatus.Synced>()
            assertEquals("acct_b", install.lastSynced)
            assertEquals(listOf("acct_a /n/1", "acct_b /n/1"), pushed)
            assertEquals(setOf("/n/1", "/n/2", "/theirs"), install.rows.library.allBooks().map { it.key.url }.toSet())

            // The question is settled.
            install.sync.choose(switch, AccountSwitchChoice.REPLACE_LOCAL_LIBRARY)
            assertEquals(3, install.rows.novels().size)
        }
    }

    @Test fun replacingStopsWhatUsesTheLibraryAndTakesTheNewAccounts() {
        val downloading = CompletableDeferred<Unit>()
        val downloadStopped = CompletableDeferred<Unit>()
        val install = Install(cacheImages = {
            downloading.complete(Unit)
            try { awaitCancellation() } finally { downloadStopped.complete(Unit) }
        })
        val rows = install.rows
        val source = sourceIdFor("io.grimoire.extension.queuefixture")
        val slow = NovelKey(source, "/slow")
        val shelf = rows.category("Mine")
        rows.library.remember(slow, Novel(slow.url, "Slow", Language.EN), listOf(Chapter("/c/1", "Chapter 1")))
        rows.exec("UPDATE books SET favorite = 1, category_id = ?", shelf)
        val text = temp.newFile("Imported.txt").toPath().also { Files.writeString(it, "Chapter 1\n\nOne.\n\nChapter 2\n\nTwo.") }
        val imported = rows.library.importLocalBook(parseLocalBook(text), 1L)
        rows.exec("UPDATE books SET favorite = 1")
        val model = install.model
        install.running {
            install.synced("acct_a")
            install.sync.signOutCleanup()
            model.load(queueFixtureManifest(temp.newFolder().toPath()))
            withTimeout(5_000) { model.state.first { st -> !st.busy && st.sources.any { it.sourceId == source } } }
            model.openSaved(checkNotNull(rows.library.book(imported.key)))
            withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
            model.read(imported.chapters.first())
            withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
            model.updateLibrary(null)
            model.bulkDownloadBooks(listOf(slow))
            withTimeout(5_000) { downloading.await(); model.state.first { it.libraryUpdate?.current == "Slow" } }

            install.accounts.signIn("acct_b")
            val switch = install.status<SyncStatus.ChoiceRequired>().switch
            assertEquals(2 to 1, switch.novels to switch.importedBooks)
            // The question stops nothing by itself.
            assertFalse(downloadStopped.isCompleted)
            assertEquals(View.READER, model.state.value.view)

            val beforeChoice = install.model.state.value.accountEpoch
            install.sync.choose(switch, AccountSwitchChoice.REPLACE_LOCAL_LIBRARY)
            assertTrue(install.model.state.value.accountEpoch > beforeChoice)
            assertFalse(install.model.state.value.hiddenShelvesUnlocked)
            assertTrue(downloadStopped.isCompleted)
            install.status<SyncStatus.Synced>()
            withTimeout(5_000) { model.state.first { st -> st.library.map { it.key.url } == listOf("/theirs") } }
            val shown = model.state.value
            assertEquals(View.LIBRARY, shown.view)
            assertNull(shown.book)
            assertNull(shown.chapter)
            assertNull(shown.libraryUpdate)
            assertEquals(emptyList<DesktopHistoryEntry>(), shown.history)
            assertEquals(emptyList<DesktopCategory>(), shown.categories)
            assertFalse(shown.busy)
            assertEquals(listOf("/theirs"), rows.library.allBooks().map { it.key.url })
            for (table in listOf("contents", "reading_states", "opened_history", "download_queue")) {
                assertEquals(table, 0L, rows.long("SELECT COUNT(*) FROM $table"))
            }
            assertEquals("acct_b", install.lastSynced)
            // The old library's removal is not an edit of the new account's, and the old account heard nothing.
            assertTrue(pushed.none { it.startsWith("acct_b") })
            assertTrue(requests.none { it.startsWith("acct_a DELETE") && it != "acct_a DELETE /v1/devices" })
            // The user's file is theirs.
            val original = install.directory.resolve("books/${ImportedBookIdentity.sha256(imported.key.url)}.txt")
            assertEquals(Files.readString(text), Files.readString(original))

            // The window still works: a book can be imported and opened.
            val again = rows.library.importLocalBook(parseLocalBook(text), 2L)
            model.openSaved(again)
            withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy && it.book?.key == imported.key } }
        }
    }

    @Test fun updatesAndDownloadsWaitForAReplacementAndWorkAfterIt() {
        for (fails in listOf(false, true)) {
            val install = Install()
            val model = install.model
            val rows = install.rows
            val source = sourceIdFor("io.grimoire.extension.queuefixture")
            fun add(url: String): NovelKey = NovelKey(source, url).also { key ->
                rows.library.remember(key, Novel(url, url, Language.EN), listOf(Chapter("/c/1", "Chapter 1")))
                rows.exec("UPDATE books SET favorite = 1 WHERE novel_url = ?", url)
            }
            runBlocking {
                model.load(queueFixtureManifest(temp.newFolder().toPath()))
                withTimeout(5_000) { model.state.first { st -> !st.busy && st.sources.any { it.sourceId == source } } }
                val before = add("/before")
                val clearing = CompletableDeferred<Unit>()
                val clear = CompletableDeferred<Unit>()
                val replacing = launch(Dispatchers.Default) {
                    val result = runCatching {
                        model.replaceLibrary {
                            clearing.complete(Unit)
                            clear.await()
                            if (fails) error("stuck")
                            rows.exec("DELETE FROM books")
                        }
                    }
                    assertEquals(fails, result.isFailure)
                }
                withTimeout(5_000) { clearing.await() }
                model.updateLibrary(null)
                model.retryUpdateIssue(before)
                assertNull(model.state.value.libraryUpdate)
                assertEquals(emptySet<NovelKey>(), model.state.value.retryingIssues)
                clear.complete(Unit)
                replacing.join()

                // `/slow` keeps the update running until it is cancelled, so its size cannot be missed. The title it is
                // at can: another novel that starts at the same time may put its own there.
                val downloaded = add("/after")
                val slow = add("/slow")
                model.bulkDownloadBooks(listOf(downloaded))
                withTimeout(5_000) { while (rows.library.book(downloaded)!!.downloaded.isEmpty()) delay(10) }
                withTimeout(5_000) { model.state.first { !it.busy } }
                model.updateLibrary(null)
                withTimeout(5_000) { model.state.first { it.libraryUpdate?.total == if (fails) 3 else 2 } }
                assertEquals(fails, rows.library.book(before) != null)
                assertNotNull(rows.library.book(slow))
            }
        }
    }

    @Test fun aLibraryThatCannotBeEmptiedStaysWhole() {
        val install = Install()
        install.rows.save(Book(1, chapters = listOf(1)))
        install.running {
            install.synced("acct_a")
            install.sync.signOutCleanup()
            install.accounts.signIn("acct_b")
            val switch = install.status<SyncStatus.ChoiceRequired>().switch
            val before = install.rows.library()
            install.rows.category("Shelf")
            install.rows.exec("CREATE TRIGGER stuck BEFORE DELETE ON categories BEGIN SELECT RAISE(ABORT, 'stuck'); END")
            val failure = runCatching { install.sync.choose(switch, AccountSwitchChoice.REPLACE_LOCAL_LIBRARY) }.exceptionOrNull()
            assertTrue("$failure", generateSequence(failure) { it.cause }.any { "stuck" in it.message.orEmpty() })
            assertEquals(before + "category Shelf|0|0", install.rows.library().sortedBy { it.startsWith("category") })
            assertEquals("acct_a", install.lastSynced)
            // Still a question, not a sync.
            install.status<SyncStatus.ChoiceRequired>()
            assertTrue(requests.none { it.startsWith("acct_b") })
            assertFalse(install.model.state.value.busy)
        }
    }

    @Test fun anotherSessionsEndLeavesTheFirstAccountsSyncStateAlone() {
        for (deleting in listOf(false, true)) {
            val install = Install()
            install.rows.save(Book(1))
            install.running {
                install.synced("acct_a")
                // Something of acct_a's that was never sent.
                instead = { request -> if (request.method == "POST") MockResponse().setResponseCode(503) else null }
                install.rows.save(Book(2))
                install.status<SyncStatus.Failed>()
                assertEquals(1L, install.rows.long("SELECT COUNT(*) FROM sync_outbox"))
                install.accounts.signIn("acct_b")
                install.status<SyncStatus.ChoiceRequired>()
                if (deleting) {
                    instead = { denied("account_deleting") }
                    assertTrue(runCatching { install.sync.account { getAccount() } }.isFailure)
                } else {
                    install.sync.signOutCleanup()
                }
                assertNull(install.accounts.session.value)
                assertEquals("acct_a", install.rows.text("SELECT account FROM sync_state"))
                assertEquals(1L, install.rows.long("SELECT COUNT(*) FROM sync_outbox"))
                install.rows.save(Book(3))
                assertTrue(install.rows.notes().isNotEmpty())
                instead = { null }
            }
        }
    }

    // ---- Which app counted the chapters of a source EPUB ----

    /** Another device's mark under an old chapter number, in a novel whose pages all have the same name. */
    private fun numberedRead(n: Int, device: String, seq: Int): String {
        val novel = SyncIds.novelId(LibraryRows.SOURCE, "/n/1")
        val url = "/n/1/$n"
        return """{"chapterState":{"chapterId":"${SyncIds.chapterId(novel, url)}","novelId":"$novel","chapterUrl":"$url","read":true,
            "chapterTitle":"Tales","seq":$seq,"hlc":{"wallMillis":1700000000000,"counter":0,"deviceId":"$device"}}}"""
    }

    @Test fun theAccountSaysWhichAppCountedTheChapters() {
        val install = Install()
        val key = NovelKey(LibraryRows.SOURCE, "/n/1")
        // Android listed the second page, which has only a heading.
        val book = NumberedBook(List(6) { BookPage("Tales", text = it != 1) }, temp.newFile().toPath())
        with(NumberedBook) { install.rows.library.storeNumbered(key, book) }
        assertTrue(install.rows.library.moveSourceBook(key))
        val changes = CopyOnWriteArrayList(listOf(novel("/n/1", 89), numberedRead(4, "dev_phone", 90), numberedRead(2, "dev_gone", 91)))
        var answers = 0
        instead = { request ->
            when {
                request.path!!.startsWith("/v1/devices?") -> when (answers++) {
                    0 -> MockResponse().setResponseCode(503)
                    1 -> MockResponse().setBody("""{"devices":[{"id":"dev_pc","platform":"desktop_linux","appVersion":"1.0","createdAt":"2026-12-01T00:00:00Z"}],"nextToken":"more"}""")
                    else -> MockResponse().setBody("""{"devices":[{"id":"dev_phone","platform":"android","appVersion":"1.0","createdAt":"2026-12-01T00:00:00Z"}]}""")
                }
                request.path!!.startsWith("/v1/sync/changes") && changes.isNotEmpty() -> MockResponse().setBody(
                    """{"changes":[${changes.joinToString(",")}],"cursor":"c1","upToDate":true,"serverTime":"2026-12-15T00:00:00Z"}""").also { changes.clear() }
                else -> null
            }
        }
        fun read() = install.rows.library.book(key)!!.run { chapters.indices.filter { chapters[it].url in readChapters } }
        fun asked() = requests.count { it.endsWith("GET /v1/devices") }
        install.running {
            install.synced("acct_a")
            withTimeout(10_000) { while (answers < 1) delay(10) }
            delay(200)
            assertEquals("No answer, and nothing guessed", emptyList<Int>(), read())
            install.rows.save(Book(2))
            withTimeout(10_000) { while (read().isEmpty()) delay(10) }
            assertEquals("Its fifth page. What a device the account does not know wrote stays in doubt", listOf(4), read())
            assertEquals(3, asked())
            install.rows.save(Book(3))
            withTimeout(10_000) { while (pushed.none { it.endsWith("/n/3") }) delay(10) }
            delay(300)
            assertEquals("Nobody asks again", 3, asked())
        }
        // Said at its lasting address too, for the devices that go by it.
        assertTrue(install.rows.long("SELECT COUNT(*) FROM sync_chapter_states WHERE chapterUrl = ?", book.addresses[4]) == 1L)
    }

    /** Another device only opened a chapter: its place in the book asks the account too, and Continue goes there. */
    @Test fun aPlaceToContinueAsksWhichAppCountedTheChapters() {
        val install = Install()
        val key = NovelKey(LibraryRows.SOURCE, "/n/1")
        val book = NumberedBook(List(6) { BookPage("Tales", text = it != 1) }, temp.newFile().toPath())
        with(NumberedBook) { install.rows.library.storeNumbered(key, book) }
        assertTrue(install.rows.library.moveSourceBook(key))
        val novelId = SyncIds.novelId(LibraryRows.SOURCE, "/n/1")
        val changes = CopyOnWriteArrayList<String>()
        val place = """{"resume":{"novelId":"$novelId","chapterId":"${SyncIds.chapterId(novelId, "/n/1/4")}",
            "chapterTitle":"Tales","seq":90,"hlc":{"wallMillis":1700000000000,"counter":0,"deviceId":"dev_phone"}}}"""
        instead = { request ->
            when {
                request.path!!.startsWith("/v1/devices?") -> MockResponse().setBody(
                    """{"devices":[{"id":"dev_phone","platform":"android","appVersion":"1.0","createdAt":"2026-12-01T00:00:00Z"}]}""")
                request.path!!.startsWith("/v1/sync/changes") && changes.isNotEmpty() -> MockResponse().setBody(
                    """{"changes":[${changes.joinToString(",")}],"cursor":"c2","upToDate":true,"serverTime":"2026-12-15T00:00:00Z"}""").also { changes.clear() }
                else -> null
            }
        }
        install.running {
            install.synced("acct_a")
            withTimeout(10_000) { while (pushed.none { it.endsWith("/n/1") }) delay(10) }
            delay(300)
            // The book is in the library already: only the place comes now.
            assertEquals("Nothing to ask yet", 0, requests.count { it.endsWith("GET /v1/devices") })
            changes += place
            install.rows.save(Book(2))
            withTimeout(10_000) { while (install.rows.library.book(key)!!.resumeChapterUrl == null) delay(10) }
            assertEquals("Its fifth page", book.addresses[4], install.rows.library.book(key)!!.continueChapter()?.url)
            assertEquals(1, requests.count { it.endsWith("GET /v1/devices") })
        }
    }

    // ---- The rule ----

    @Test fun onlyALibraryThatHoldsAnotherAccountsThingsAsks() {
        for (empty in listOf(true, false)) {
            for ((last, asks) in listOf(null to false, "a" to false, "b" to true)) {
                assertEquals("$empty $last", asks && !empty, needsAccountChoice(empty, last, "a"))
            }
        }
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()).also { opened += it })
        val database = DesktopSyncDatabase(rows.library)
        fun switch(account: String) = runBlocking { database.transaction { LibraryAccount(it).switchTo(account) } }
        rows.save(Book(1, favorite = false))
        assertNull(switch("b"))
        runBlocking { database.transaction { LibraryAccount(it).claim("a") } }
        // A novel that was only opened is not in the library.
        assertNull(switch("b"))
        // A shelf is synced, so it counts.
        rows.category("Shelf")
        assertEquals(AccountSwitch("a", "b", 0, 0), switch("b"))
        assertNull(switch("a"))
        // Custom repositories and installed extensions are local data a merge can upload.
        rows.exec("INSERT INTO extension_repositories(repository,index_url,public_key) VALUES('community','https://example.org/index.json','key')")
        assertEquals(AccountSwitch("a", "b", 0, 0, localExtensions = true), switch("b"))
        // A library that synced before this was kept says it in its sync state.
        rows.exec("DELETE FROM settings WHERE name = 'last_synced_account'")
        assertNull(switch("b"))
        rows.exec("INSERT INTO sync_state (id, account, deviceId, fullResync, generation) VALUES (1, 'old', 'dev_a', 0, 0)")
        assertEquals("old", switch("b")?.previousAccountId)
        // And does so after it left sync.
        runBlocking { database.transaction { LibraryAccount(it).leave() } }
        assertEquals("old", switch("b")?.previousAccountId)
    }
}
