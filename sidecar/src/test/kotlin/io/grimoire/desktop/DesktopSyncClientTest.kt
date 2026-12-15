package io.grimoire.desktop

import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncDevice.Platform
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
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

    private inner class Session(override val account: String = "acct_a", val bearer: () -> String? = { "t-1" }) : SyncSession {
        override val endpoint = url
        override suspend fun token(): String? = bearer()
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
        assertEquals(SyncReport(), runBlocking { client(rows).sync() }.copy(fullResync = false))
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
        assertEquals(3, pushes.size)
        assertEquals(pushes[0].toString(), pushes[1].toString())
        assertEquals(pushes[0].toString(), pushes[2].toString())
        assertEquals(1L, rows.long("SELECT COUNT(*) FROM sync_outbox"))
        // The library is as it was.
        assertEquals(listOf("1|1|null|null|null|null"), rows.novels())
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
                override val account = "acct_a"
                override val endpoint = address
                override suspend fun token(): String? = error("Nobody may ask for it")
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
        } catch (_: SyncAccountException) {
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
        } catch (_: SyncAccountException) {
        }
        assertEquals(0L, bare.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger'"))
        assertEquals(emptyList<String>(), bare.notes())
    }
}
