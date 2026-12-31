package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.DEFAULT_SEED_CHUNK_SIZE
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice.Platform
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** [DesktopSyncClient] and its transport against a server on this computer that answers what a test tells it to. */
class DesktopSyncClientTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val server = MockWebServer()

    private val http = OkHttpClient()
    private val transport = OkHttpSyncTransport(http)
    private val opened = ArrayList<AutoCloseable>()

    @After fun close() {
        opened.asReversed().forEach { it.close() }
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    // By this name: plain HTTP is for this computer's own address only.
    private val url get() = "http://localhost:${server.port}"
    private fun send(request: SyncHttpRequest): SyncHttpResponse = runBlocking { transport.send(request) }
    private fun taken(): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "No request" }

    private inner class Session(override val accountId: String = "acct_a", val bearer: (forceRefresh: Boolean) -> String? = { "t-1" }) : SyncSession {
        override val endpoint = url
        override suspend fun idToken(forceRefresh: Boolean): String? = bearer(forceRefresh)
    }

    private fun library() = LibraryRows(LocalLibrary(temp.newFolder().toPath()).also { opened += it })
    private fun client(rows: LibraryRows, session: SyncSession = Session(), online: () -> Boolean = { true }) =
        DesktopSyncClient(rows.library, session, syncDevice("1.2.3", "Windows 11"), online).also { opened += it }

    private fun DesktopSyncClient.failure(): RemoteFailure = try {
        runBlocking { sync() }
        throw AssertionError("The sync did not fail")
    } catch (failure: SyncRemoteException) {
        failure.failure
    }

    /** Registers any device, has no changes to give, and answers a push with [push]. */
    private fun serve(push: (JSONObject) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "PUT" -> MockResponse().setBody("{}")
                request.method == "GET" -> MockResponse().setBody("""{"changes":[],"cursor":"c1","upToDate":true,"serverTime":"2026-12-01T00:00:00Z"}""")
                else -> push(JSONObject(request.body.clone().readUtf8()))
            }
        }
    }

    // ---- The transport ----

    @Test fun aRequestGoesOutAsItIsGivenAndItsAnswerComesBack() {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"name":"漢字 😀"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        val headers = mapOf("authorization" to "Bearer t-1", "accept" to "application/json")
        val pushed = send(SyncHttpRequest("POST", "$url/v1/a", headers + ("content-type" to "application/json"), """{"name":"漢字 😀"}"""))
        assertEquals(409 to """{"name":"漢字 😀"}""", pushed.status to pushed.body)
        send(SyncHttpRequest("GET", "$url/v1/b?x=1", headers))

        val post = taken()
        assertEquals("POST /v1/a HTTP/1.1", post.requestLine)
        assertEquals("""{"name":"漢字 😀"}""", post.body.readUtf8())
        // The type the request names, and nothing the client adds to it.
        assertEquals(listOf("application/json"), post.headers.values("content-type"))
        assertEquals("Bearer t-1", post.getHeader("authorization"))
        val get = taken()
        assertEquals("GET /v1/b?x=1 HTTP/1.1", get.requestLine)
        assertNull(get.getHeader("content-type"))
        assertNull(get.getHeader("cookie"))
    }

    @Test fun aRedirectIsAnAnswerAndIsNotFollowed() {
        for (status in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("location", "$url/elsewhere").setBody("Moved"))
            val answer = send(SyncHttpRequest("POST", "$url/v1/a", mapOf("authorization" to "Bearer t-1"), "{}"))
            assertEquals(status to "Moved", answer.status to answer.body)
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun noWholeAnswerIsAFailureToReachTheService() {
        val most = 16L * 1024 * 1024
        fun body(bytes: Long) = MockResponse().setBody(Buffer().write(ByteArray(bytes.toInt()) { 'a'.code.toByte() }))
        server.enqueue(MockResponse().setBody("0123456789").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        server.enqueue(body(most + 1))
        for (what in listOf("cut short", "too long")) {
            try {
                send(SyncHttpRequest("GET", "$url/v1/a", emptyMap()))
                fail("An answer that is $what")
            } catch (_: IOException) {
            }
        }
        server.enqueue(body(most))
        assertEquals(most.toInt(), send(SyncHttpRequest("GET", "$url/v1/a", emptyMap())).body.length)
    }

    @Test fun aSyncThatIsCancelledLetsGoOfItsRequest() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        runBlocking {
            val sending = launch { transport.send(SyncHttpRequest("GET", "$url/v1/a", emptyMap())) }
            withContext(Dispatchers.IO) { taken() }
            sending.cancelAndJoin()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (http.dispatcher.runningCallsCount() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(0, http.dispatcher.runningCallsCount())
    }

    // ---- The client ----

    @Test fun theComputerIsRegisteredAsWhatItIsBeforeAnythingElse() {
        serve { error("Nothing to push") }
        val rows = library()
        assertEquals(SyncReport(completedPull = true), runBlocking { client(rows).sync() }.copy(fullResync = false))
        val registration = taken()
        val deviceId = rows.text("SELECT deviceId FROM sync_state")
        assertEquals("PUT /v1/devices/$deviceId HTTP/1.1", registration.requestLine)
        assertEquals("Bearer t-1", registration.getHeader("authorization"))
        val said = JSONObject(registration.body.readUtf8())
        assertEquals("1.2.3", said.getString("appVersion"))
        assertTrue(said.toString(), said.getString("platform").contains("windows", ignoreCase = true))
        // The computer's name is the user's to give.
        assertEquals(setOf("platform", "appVersion"), said.keySet())
        assertEquals("GET", taken().method)

        assertEquals(Platform.DESKTOP_WINDOWS, syncDevice("1", "Windows 11").platform)
        assertEquals(Platform.DESKTOP_MACOS, syncDevice("1", "Mac OS X").platform)
        assertEquals(Platform.DESKTOP_MACOS, syncDevice("1", "Darwin").platform)
        assertEquals(Platform.DESKTOP_LINUX, syncDevice("1", "Linux").platform)
    }

    @Test fun offlineModeAndASessionThatIsOverSendNothing() {
        serve { error("Nothing may be pushed") }
        val rows = library()
        rows.save(Book(1))
        var online = false
        var asked = 0
        var token: String? = "t-1"
        val client = client(rows, Session { asked++; token }) { online }
        assertEquals(RemoteFailure.UNAVAILABLE, client.failure())
        // No token is renewed either: that would be a request of its own.
        assertEquals(0, asked)
        online = true
        token = null
        assertEquals(RemoteFailure.SIGNED_OUT, client.failure())
        assertEquals(0, server.requestCount)
        // Offline mode turned on while the token was renewed.
        token = "t-1"
        val late = client(rows, Session { online = false; token }) { online }
        assertEquals(RemoteFailure.UNAVAILABLE, late.failure())
        assertEquals(0, server.requestCount)
    }

    @Test fun aPushThatFailsStaysQueuedAndGoesAgainAsItWas() {
        val pushes = ArrayList<JSONObject>()
        var answer = MockResponse().setResponseCode(503).setBody("Busy")
        serve { pushes += it; answer }
        val rows = library()
        rows.save(Book(1))
        val client = client(rows)
        assertEquals(RemoteFailure.UNAVAILABLE, client.failure())
        answer = MockResponse().setResponseCode(403).setBody("""{"__type":"AccessDeniedException","reason":"unauthenticated"}""")
        assertEquals(RemoteFailure.SIGNED_OUT, client.failure())
        answer = MockResponse().setResponseCode(402).setBody("""{"__type":"ServiceQuotaExceededException"}""")
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, client.failure())
        // One each, and one more with a renewed token after the sign-in was refused.
        assertEquals(4, pushes.size)
        assertEquals(1, pushes.map { it.toString() }.toSet().size)
        assertEquals(1L, rows.long("SELECT COUNT(*) FROM sync_outbox"))
        // The library is as it was.
        assertEquals(listOf("1|1|null|null|null|null"), rows.novels())
    }

    @Test fun http402PlanLimitDeviceLimitSurfacesQuotaCodeOnRegisterAndPush() {
        val body = """{"__type":"PlanLimitException","reason":"device_limit","message":"Device limit reached."}"""
        // Registration failure (PUT /v1/devices/{id}).
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(402).setBody(body)
        }
        val rowsRegister = library()
        val registerClient = client(rowsRegister)
        val registerFailure = try {
            runBlocking { registerClient.sync() }
            throw AssertionError("Expected PlanLimitException on device registration")
        } catch (err: SyncRemoteException) {
            SyncFailure(err)
        }
        assertEquals(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "device_limit", pause = SyncPause.UNKNOWN), registerFailure)

        // Push failure (POST /v1/sync/push).
        serve { MockResponse().setResponseCode(402).setBody(body) }
        val rowsPush = library()
        rowsPush.save(Book(1))
        val pushClient = client(rowsPush)
        val pushFailure = try {
            runBlocking { pushClient.sync() }
            throw AssertionError("Expected PlanLimitException on push")
        } catch (err: SyncRemoteException) {
            SyncFailure(err)
        }
        assertEquals(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "device_limit", pause = SyncPause.UNKNOWN), pushFailure)
    }

    /** A push the service refuses with a limit of devices, and the account read that explains it. */
    private fun refusedForDevices(account: MockResponse?, code: String = "devices"): SyncFailure {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/account" -> { reads.incrementAndGet(); account ?: MockResponse().setResponseCode(500) }
                request.method == "PUT" -> MockResponse().setBody("{}")
                else -> MockResponse().setResponseCode(402).setBody("""{"__type":"ServiceQuotaExceededException","quotaCode":"$code"}""")
            }
        }
        val rows = library()
        rows.save(Book(1))
        val failure = try {
            runBlocking { client(rows).sync() }
            throw AssertionError("The sync was not refused")
        } catch (err: SyncRemoteException) {
            SyncFailure(err)
        }
        // One read explains a refusal, whatever it answers, and the original refusal survives it.
        assertTrue(reads.get() <= 1)
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, failure.reason)
        assertEquals(code, failure.quotaCode)
        return failure
    }

    private fun account(devices: String?) = MockResponse().setBody(
        """{"account":{"status":"active","createdAt":"2026-01-01T00:00:00Z",""" +
            """"usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":1}${devices?.let { ""","entitlements":{"devices":$it}""" } ?: ""}}}""",
    )

    @Test fun aRefusalForDevicesSaysWhetherThePlanEndedOrThisDeviceDoesNotSync() {
        assertEquals(SyncPause.PLAN_ENDED, refusedForDevices(account("0")).pause)
        assertEquals(SyncPause.DEVICE, refusedForDevices(account("3")).pause)
        // The account could not say: nothing is guessed.
        assertEquals(SyncPause.UNKNOWN, refusedForDevices(account(null)).pause)
        assertEquals(SyncPause.UNKNOWN, refusedForDevices(null).pause)
        // Another limit is no pause.
        assertNull(refusedForDevices(account("0"), code = "novels").pause)
    }

    @Test fun anEndedPlanRefusingBookStorageIsAPauseAndAFullOneIsNot() {
        val ended = BookStorageExceededException(0L, 0L, "Refused")
        assertEquals(SyncPause.PLAN_ENDED, ended.pause)
        assertNull(BookStorageExceededException(900L, 1_000L, "Refused").pause)
        assertNull(BookStorageExceededException(null, null, "Refused").pause)
    }

    @Test fun theAccountIsReadOnceToSeeWhetherAPauseIsOver() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        var answer = account("0")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/v1/account") reads.incrementAndGet()
                return answer
            }
        }
        val client = client(library())
        assertFalse(runBlocking { client.reactivated() })
        answer = account("3")
        assertTrue(runBlocking { client.reactivated() })
        answer = account(null)
        assertFalse(runBlocking { client.reactivated() })
        answer = MockResponse().setResponseCode(500)
        try {
            runBlocking { client.reactivated() }
            throw AssertionError("A failed read is a failure")
        } catch (_: SyncRemoteException) {
        }
        // Only reads of the account: nothing syncs, nothing registers.
        assertEquals(4, reads.get())
        assertEquals(4, server.requestCount)
    }

    @Test fun whatTheServiceRefusedIsAskedAgainOnceInTheNextRun() {
        val pushed = ArrayList<String>()
        serve { push ->
            pushed += push.getJSONArray("mutations").toString()
            MockResponse().setResponseCode(400).setBody("""{"__type":"ValidationException","fieldList":[{"name":"mutations/0/putNovel/snapshot","message":"No"}]}""")
        }
        val rows = library()
        rows.save(Book(1))
        val first = client(rows)
        assertEquals(1, runBlocking { first.sync() }.rejected)
        // In the same run the answer stands.
        runBlocking { first.sync() }
        assertEquals(1, pushed.size)
        first.close()

        val next = client(rows)
        assertEquals(1, runBlocking { next.sync() }.rejected)
        assertEquals(2, pushed.size)
        assertEquals(pushed[0], pushed[1])
        runBlocking { next.sync() }
        assertEquals(2, pushed.size)
    }

    @Test fun anAddressThatWouldCarryTheTokenInTheClearIsRefused() {
        val rows = library()
        for (address in listOf("http://sync.test", "http://192.168.0.2:8080", "ftp://localhost")) {
            val session = object : SyncSession {
                override val accountId = "acct_a"
                override val endpoint = address
                override suspend fun idToken(forceRefresh: Boolean): String? = error("Nobody may ask for it")
            }
            try {
                client(rows, session)
                fail("Took $address")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun aLibraryThatBelongsToAnotherAccountIsLeftAlone() {
        serve { error("Nothing to push") }
        val rows = library()
        runBlocking { client(rows).sync() }
        rows.save(Book(1))
        val asked = server.requestCount
        try {
            runBlocking { client(rows, Session("acct_b")).sync() }
            fail("Synced another account's library")
        } catch (_: AccountChoiceRequiredException) {
        }
        assertEquals(asked, server.requestCount)
        assertEquals("acct_a", rows.text("SELECT account FROM sync_state"))

        // Nor does it start noting changes in a library that did not yet.
        val bare = library()
        bare.save(Book(1))
        bare.exec("INSERT INTO sync_state (id, account, deviceId, fullResync, generation) VALUES (1, 'acct_a', 'dev_a', 0, 0)")
        try {
            runBlocking { client(bare, Session("acct_b")).sync() }
            fail("Synced another account's library")
        } catch (_: AccountChoiceRequiredException) {
        }
        assertEquals(0L, bare.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%sync_changes%'"))
        assertEquals(emptyList<String>(), bare.notes())
    }

    // ---- What the service refuses ----

    private val refusedSignIn = """{"__type":"AccessDeniedException","reason":"unauthenticated"}"""

    @Test fun aRefusedSignInIsRenewedOnceAndTheSyncGoesOn() {
        for (status in listOf(403, 401)) {
            val rows = library()
            rows.save(Book(1))
            val asked = ArrayList<Boolean>()
            val session = Session { force -> asked += force; if (force) "renewed" else "expired" }
            val seen = ArrayList<String?>()
            val pushes = ArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen += request.getHeader("authorization")
                    if (request.method == "POST") pushes += request.body.clone().readUtf8()
                    return when {
                        request.getHeader("authorization") != "Bearer renewed" ->
                            MockResponse().setResponseCode(status).setBody(if (status == 403) refusedSignIn else "")
                        request.method == "PUT" -> MockResponse().setBody("{}")
                        request.method == "POST" -> MockResponse().setResponseCode(503)
                        else -> error("The push failed, so nothing is pulled")
                    }
                }
            }
            assertEquals(RemoteFailure.UNAVAILABLE, client(rows, session).failure())
            // Each request went twice: with the token there was, and with a renewed one.
            assertEquals(listOf(false, true, false, true), asked)
            assertEquals(listOf("Bearer expired", "Bearer renewed", "Bearer expired", "Bearer renewed"), seen)
            assertEquals(2, pushes.size)
            assertEquals(pushes[0], pushes[1])
        }
    }

    @Test fun aSignInThatCannotBeRenewedEndsTheSyncAndLosesNothing() {
        for (renewed in listOf("still refused", null)) {
            val rows = library()
            rows.save(Book(1, rating = 7, chapters = listOf(1)))
            val before = rows.library()
            val asked = ArrayList<Boolean>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = when (request.method) {
                    "PUT" -> MockResponse().setBody("{}")
                    else -> MockResponse().setResponseCode(403).setBody(refusedSignIn)
                }
            }
            val sent = server.requestCount
            assertEquals(RemoteFailure.SIGNED_OUT, client(rows, Session { force -> asked += force; if (force) renewed else "expired" }).failure())
            // Asked for once, and not again for the answer to the second try.
            assertEquals(listOf(false, false, true), asked)
            assertEquals(if (renewed == null) 2 else 3, server.requestCount - sent)
            assertEquals(before, rows.library())
            assertEquals(1L, rows.long("SELECT COUNT(*) FROM sync_outbox"))
            assertEquals("acct_a", rows.text("SELECT account FROM sync_state"))
        }
    }

    @Test fun eachRefusalOfTheAccountIsToldApart() {
        val rows = library()
        rows.save(Book(1))
        val client = client(rows)
        fun refused(answer: MockResponse): SyncFailure {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = answer
            }
            return try {
                runBlocking { client.sync() }
                throw AssertionError("The sync did not fail")
            } catch (failure: SyncRemoteException) {
                SyncFailure(failure)
            }
        }
        fun denied(reason: String) = MockResponse().setResponseCode(403).setBody("""{"__type":"AccessDeniedException","reason":"$reason"}""")
        assertEquals(SyncFailure(RemoteFailure.ACCOUNT_NOT_PROVISIONED), refused(denied("account_not_provisioned")))
        assertEquals(SyncFailure(RemoteFailure.ACCOUNT_DELETING), refused(denied("account_deleting")))
        // A reason a later service may add.
        assertEquals(SyncFailure(RemoteFailure.ACCOUNT_UNAVAILABLE), refused(denied("something_new")))

        val throttled = """{"__type":"ThrottlingException","retryAfterSeconds":90}"""
        assertEquals(SyncFailure(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 90), refused(MockResponse().setResponseCode(429).setBody(throttled)))
        // Something in front of the service says it in the header only.
        assertEquals(SyncFailure(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 7),
            refused(MockResponse().setResponseCode(429).setHeader("Retry-After", "7")))
        assertEquals(SyncFailure(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "novels"),
            refused(MockResponse().setResponseCode(402).setBody("""{"__type":"ServiceQuotaExceededException","quotaCode":"novels"}""")))
        assertEquals(1L, rows.long("SELECT COUNT(*) FROM sync_outbox"))
    }

    // ---- Whose library it is ----

    @Test fun theLibraryIsTheAccountsFromBeforeTheFirstOfItIsSent() {
        val rows = library()
        rows.save(Book(1))
        assertNull(rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'"))
        val claimed = ArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                claimed += rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'")
                return MockResponse().setResponseCode(503)
            }
        }
        assertEquals(RemoteFailure.UNAVAILABLE, client(rows).failure())
        assertEquals(listOf("acct_a"), claimed)
    }

    @Test fun anEmptyLibraryGoesToWhoeverSignsIn() {
        serve { error("Nothing to push") }
        val rows = library()
        runBlocking { client(rows).sync() }
        val device = rows.text("SELECT deviceId FROM sync_state")
        runBlocking { client(rows, Session("acct_b")).sync() }
        assertEquals("acct_b", rows.text("SELECT account FROM sync_state"))
        assertEquals("acct_b", rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'"))
        // The other account's device is not this one's.
        assertTrue(device != rows.text("SELECT deviceId FROM sync_state"))
    }

    /** Such as a restored backup, while the app runs. */
    @Test fun manyChangesAfterTheFirstSyncAreQueuedInChunksAndSentOnce() {
        val pushed = ArrayList<String>()
        serve { push ->
            val sent = push.getJSONArray("mutations").map { (it as JSONObject).getJSONObject("putNovel") }
            pushed += sent.map { it.getString("novelUrl") }
            val results = sent.joinToString(",") { """{"applied":{"record":{"novel":${it.put("membershipRevision", 1).put("seq", 1)}}}}""" }
            MockResponse().setBody("""{"results":[$results],"serverTime":"2026-12-01T00:00:00Z"}""")
        }
        val rows = library()
        val client = client(rows)
        runBlocking { client.sync() }
        val most = 2 * DEFAULT_SEED_CHUNK_SIZE + 50
        for (n in 1..most) rows.save(Book(n))
        assertTrue(rows.long("SELECT COUNT(*) FROM sync_changes")!! > DEFAULT_SEED_CHUNK_SIZE)
        val report = runBlocking { client.sync() }
        assertEquals(most, report.pushed)
        assertEquals((1..most).map { "/n/$it" }, pushed)
        assertEquals(emptyList<String>(), rows.notes())
        assertEquals(0L, rows.long("SELECT COUNT(*) FROM sync_outbox"))
    }

    /**
     * What the service takes of a chapter's label, and nothing else: one value it refuses would fail the
     * whole push. A title is trimmed and cut to 500 characters; a blank one, and a number below 0, such
     * as the -1 of a chapter with none, or above 1e9, are left out.
     */
    @Test fun chapterLabelsAndWhereToResumeGoOutAsTheServiceTakesThem() {
        val bodies = ArrayList<JSONObject>()
        serve { push -> bodies += push; MockResponse().setResponseCode(503) }
        val rows = library()
        val client = client(rows)
        runBlocking { client.sync() }
        rows.save(Book(1, chapters = listOf(1, 2, 3)))
        rows.library.updateBookMetadata(rows.key(1)) { book ->
            book.copy(
                chapters = book.chapters.map {
                    when (it.url) {
                        "/c/2" -> it.copy(name = "  ", chapterNumber = -1f)
                        "/c/3" -> it.copy(name = " " + "z".repeat(501), chapterNumber = 2e9f)
                        else -> it
                    }
                },
            )
        }
        rows.library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(rows.key(1), "/c/3"), "Novel 1", "Chapter 3"), 1)
        val now = System.currentTimeMillis() - 1_000
        for (c in 1..3) rows.markRead(rows.key(1), "/c/$c", now)
        assertEquals(RemoteFailure.UNAVAILABLE, client.failure())

        val mutations = bodies.last().getJSONArray("mutations").map { it as JSONObject }
        val chapters = mutations.mapNotNull { it.optJSONObject("putChapterState") }.associateBy { it.getString("chapterUrl") }
        assertEquals(setOf("/c/1", "/c/2", "/c/3"), chapters.keys)
        assertEquals("Chapter 1", chapters.getValue("/c/1").getString("chapterTitle"))
        assertEquals(1.0, chapters.getValue("/c/1").getDouble("chapterNumber"), 0.0)
        assertFalse(chapters.getValue("/c/2").has("chapterTitle") || chapters.getValue("/c/2").has("chapterNumber"))
        assertEquals("z".repeat(500), chapters.getValue("/c/3").getString("chapterTitle"))
        assertFalse(chapters.getValue("/c/3").has("chapterNumber"))
        val resume = mutations.mapNotNull { it.optJSONObject("putResume") }.single()
        val novelId = SyncIds.novelId(LibraryRows.SOURCE, "/n/1")
        assertEquals(novelId, resume.getString("novelId"))
        assertEquals(SyncIds.chapterId(novelId, "/c/3"), resume.getString("chapterId"))
        assertEquals("z".repeat(500), resume.getString("chapterTitle"))
        assertFalse(resume.has("chapterNumber"))
    }

    // ---- The clocks ----

    @Test fun aWallClockSetBackDoesNotDateAChangeBeforeTheServicesLastAnswer() {
        val answered = 1_796_000_000_000L
        var wall = answered
        var monotonic = 50_000L
        val clock = object : SyncClock {
            override fun wallMillis() = wall
            override fun monotonicMillis() = monotonic
        }
        val rows = library()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "PUT" -> MockResponse().setBody("{}")
                "GET" -> MockResponse().setBody("""{"changes":[],"cursor":"c1","upToDate":true,"serverTime":"${Instant.ofEpochMilli(answered)}"}""")
                else -> MockResponse().setResponseCode(503)
            }
        }
        val client = DesktopSyncClient(rows.library, Session(), syncDevice("1"), { true }, clock).also { opened += it }
        runBlocking { client.sync() }
        // An hour back, ten real seconds later.
        wall -= 3_600_000
        monotonic += 10_000
        rows.save(Book(1))
        rows.exec("UPDATE sync_changes SET at = ?", wall)
        assertEquals(RemoteFailure.UNAVAILABLE, client.failure())
        assertEquals((answered + 10_000).toString(), rows.text("SELECT lastQueued FROM sync_state")?.substringBefore(':'))
    }
}
