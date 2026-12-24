package io.grimoire.desktop

import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeSocket
import io.grimoire.reading.sync.NudgeTiming
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncNudgeClient
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.WsTicket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The Sync Nudge WebSocket on Desktop: tickets and sockets against a real HTTP and WebSocket server, and
 * when the socket is held, in virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncNudgesTest {
    private val server = MockWebServer()
    private val connector = OkHttpNudgeConnector()

    /** Every socket the service opened, to close at the end. */
    private val serverSockets = CopyOnWriteArrayList<WebSocket>()

    @After fun stop() {
        connector.close()
        for (socket in serverSockets) socket.close(1001, null)
        server.shutdown()
    }

    private class Session(
        override val endpoint: String,
        override val wsUrl: String?,
        override val accountId: String = "reader",
    ) : SyncSession {
        override suspend fun idToken(forceRefresh: Boolean) = ID_TOKEN
    }

    private class Client(val cursor: AtomicLong = AtomicLong(-1)) : SyncClient {
        override suspend fun sync() = SyncReport()
        override suspend fun cursorSeq() = cursor.get().takeIf { it >= 0 }
        override fun close() {}
    }

    /** The service: `POST /v1/ws-ticket` hands out numbered tickets, and the socket opens with one of them. */
    private inner class Service {
        val tickets = AtomicInteger()
        val ticketRequests = LinkedBlockingQueue<RecordedRequest>()
        val socketRequests = LinkedBlockingQueue<RecordedRequest>()
        val sockets = LinkedBlockingQueue<WebSocket>()
        val received = LinkedBlockingQueue<String>()
        @Volatile var answerPings = true
        @Volatile var ticketAnswer: (Int) -> MockResponse = { n ->
            MockResponse().setBody(JSONObject().put("wsUrl", wsBase).put("ticket", "secret-ticket-$n")
                .put("expiresAt", "2026-12-16T00:00:30Z").toString())
        }
        @Volatile var socketAnswer: () -> MockResponse = {
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets += webSocket
                    sockets.put(webSocket)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.put(text)
                    if (text == """{"action":"ping"}""" && answerPings) webSocket.send("""{"type":"pong"}""")
                }
            })
        }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                    "/v1/ws-ticket" -> {
                        ticketRequests.put(request)
                        ticketAnswer(tickets.incrementAndGet())
                    }
                    "/socket" -> {
                        socketRequests.put(request)
                        socketAnswer()
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private val api by lazy { server.url("/").toString().trimEnd('/') }
    private val wsBase by lazy { server.url("/socket").toString().replaceFirst("http", "ws") }

    private val fast = NudgeTiming(pingInterval = 300, pongTimeout = 5_000, coalesce = 150, backoffBase = 50, backoffMax = 200, stable = 60_000)

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(10, TimeUnit.SECONDS) ?: throw AssertionError("Nothing came")

    private suspend fun waitFor(what: String, check: () -> Boolean) {
        withTimeout(10_000) { while (!check()) delay(10) }
        assertTrue(what, check())
    }

    @Test fun ticketsAreFreshForEachSocketAndNudgesPullOnlyWhenAhead() = runBlocking {
        val service = Service()
        val client = Client(AtomicLong(5))
        val pulls = AtomicInteger()
        val logged = CopyOnWriteArrayList<String>()
        val live = LiveSync(Session(api, wsBase), "dev_here", client)
        val hold = DesktopSyncNudges.holder(connector, { true }, { pulls.incrementAndGet() }, fast, logged::add)
        val job = launch(Dispatchers.Default) { hold(live) }
        try {
            val ticket = service.ticketRequests.next()
            assertEquals("POST", ticket.method)
            assertEquals("Bearer $ID_TOKEN", ticket.getHeader("Authorization"))
            assertEquals("dev_here", JSONObject(ticket.body.readUtf8()).getString("deviceId"))
            val socket = service.socketRequests.next()
            assertEquals("/socket?ticket=secret-ticket-1", socket.path)
            // The socket carries the ticket only: no token in its address or headers.
            assertFalse(socket.path!!.contains(ID_TOKEN))
            assertEquals(null, socket.getHeader("Authorization"))
            val open = service.sockets.next()
            // One catch-up pull for each socket that opens.
            waitFor("catch-up pull") { pulls.get() >= 1 }

            // Ahead of the local cursor: a pull. (At or behind it, and bursts, are timed in virtual time below.)
            open.send("""{"type":"sync","seq":6}""")
            waitFor("a pull for the nudge") { pulls.get() >= 2 }

            // Pings keep the socket while they are answered: no new ticket.
            assertEquals("""{"action":"ping"}""", service.received.next())
            assertEquals("""{"action":"ping"}""", service.received.next())
            assertEquals(1, service.tickets.get())

            // The service closes it (its two-hour limit, say): a fresh ticket, a new socket, a catch-up pull.
            open.close(1001, "going away")
            val again = service.ticketRequests.next()
            assertEquals("dev_here", JSONObject(again.body.readUtf8()).getString("deviceId"))
            assertEquals("/socket?ticket=secret-ticket-2", service.socketRequests.next().path)
            service.sockets.next()
            waitFor("catch-up pull after reconnecting") { pulls.get() >= 3 }
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(logged.toString(), logged.isEmpty())
    }

    @Test fun aSocketWhosePingGoesUnansweredIsOpenedAgainWithANewTicket() = runBlocking {
        val service = Service()
        service.answerPings = false
        val pulls = AtomicInteger()
        val hold = DesktopSyncNudges.holder(connector, { true }, { pulls.incrementAndGet() }, fast.copy(pongTimeout = 200))
        val job = launch(Dispatchers.Default) { hold(LiveSync(Session(api, wsBase), "dev_here", Client())) }
        try {
            assertEquals("/socket?ticket=secret-ticket-1", service.socketRequests.next().path)
            assertEquals("/socket?ticket=secret-ticket-2", service.socketRequests.next().path)
            waitFor("a catch-up pull for each socket") { pulls.get() >= 2 }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun failuresStayQuietAndNeverCarryTheTicket() = runBlocking {
        val service = Service()
        val pulls = AtomicInteger()
        val logged = CopyOnWriteArrayList<String>()
        // The service fails to give a ticket, then refuses the socket: it is asked again, with backoff, and the log says once why.
        service.ticketAnswer = { n ->
            if (n == 1) MockResponse().setResponseCode(503).setBody("""{"error":"secret-ticket-0"}""")
            else MockResponse().setBody(JSONObject().put("wsUrl", wsBase).put("ticket", "secret-ticket-$n").toString())
        }
        service.socketAnswer = { MockResponse().setResponseCode(403).setBody("secret-ticket") }
        val link = NudgeLink(log = logged::add)
        val hold = DesktopSyncNudges.holder(connector, { true }, { pulls.incrementAndGet() }, fast, logged::add, link)
        val job = launch(Dispatchers.Default) { hold(LiveSync(Session(api, wsBase), "dev_here", Client())) }
        try {
            waitFor("tickets asked again after failures") { service.tickets.get() >= 4 }
            assertTrue(link.down.first())
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(0, pulls.get())
        assertEquals(listOf("UNAVAILABLE"), logged)
        // A run of refused sockets names the status, and nothing the service said with it.
        val refusals = CopyOnWriteArrayList<String>()
        val refusing = NudgeLink(log = refusals::add)
        repeat(3) { runCatching { refusing.open { connector.connect("$wsBase?ticket=secret-ticket-x") } } }
        assertEquals(listOf("HTTP 403"), refusals)

        // What the connector throws names no ticket and no address.
        val failure = runCatching { connector.connect("$wsBase?ticket=secret-ticket-x") }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(failure!!.message!!.contains("secret"))
        assertFalse(failure.message!!.contains("socket?"))
        // Nor anything it was made from.
        generateSequence(failure as Throwable?) { it.cause }.forEach { assertFalse(it.toString(), it.toString().contains("secret")) }
        // Nor does a ticket, shown.
        assertFalse(WsTicket(wsBase, "secret-ticket-y", null).toString().contains("secret-ticket-y"))
    }

    @Test fun anAccountTheServiceRefusesStopsTheSocketAndSaysOnlyWhy() = runBlocking {
        val service = Service()
        service.ticketAnswer = { MockResponse().setResponseCode(401).setBody("""{"code":"UNAUTHORIZED","message":"secret-ticket"}""") }
        val logged = CopyOnWriteArrayList<String>()
        val hold = DesktopSyncNudges.holder(connector, { true }, {}, fast, logged::add)
        withTimeout(10_000) { hold(LiveSync(Session(api, wsBase), "dev_here", Client())) }
        assertEquals(listOf("Sync nudges stopped (SIGNED_OUT)"), logged)
        assertEquals(0, service.socketRequests.size)
    }

    @Test fun offlineModeAsksForNoTicket() = runBlocking {
        val service = Service()
        // Each try to get a ticket asks whether offline mode is on, and stops there.
        val checks = AtomicInteger()
        val hold = DesktopSyncNudges.holder(connector, { checks.incrementAndGet(); false }, {}, fast)
        val job = launch(Dispatchers.Default) { hold(LiveSync(Session(api, wsBase), "dev_here", Client())) }
        waitFor("several tries") { checks.get() >= 3 }
        job.cancelAndJoin()
        assertEquals(0, server.requestCount)
        assertEquals(0, service.tickets.get())
    }

    @Test fun nudgesReachTheSchedulerAndSocketFailuresAreNoSyncFailure() = runBlocking {
        val service = Service()
        val session = Session(api, wsBase)
        val syncs = AtomicInteger()
        val schedulerLog = CopyOnWriteArrayList<String>()
        val accounts = object : SyncAccounts {
            override val session = MutableStateFlow<SyncSession?>(session)
            override suspend fun end(accountId: String) {}
        }
        val scheduler = SyncScheduler(
            accounts,
            connect = {
                object : SyncClient {
                    override suspend fun sync(): SyncReport = SyncReport().also { syncs.incrementAndGet() }
                    override suspend fun deviceId() = "dev_here"
                    override fun close() {}
                }
            },
            online = flowOf(true), writes = flowOf(0L), waiting = { null }, publish = {}, deleting = {},
            log = { schedulerLog += it },
        )
        val nudges = DesktopSyncNudges(scheduler.live, flowOf(true), flowOf(true), MutableStateFlow(0L),
            hold = DesktopSyncNudges.holder(connector, { true }, scheduler::nudged, fast))
        val jobs = listOf(launch(Dispatchers.Default) { scheduler.run() }, launch(Dispatchers.Default) { nudges.run() })
        try {
            val open = service.sockets.next()
            // The first sync, then the catch-up pull of the socket.
            waitFor("catch-up sync") { syncs.get() >= 2 }
            val before = syncs.get()
            open.send("""{"type":"sync","seq":12}""")
            waitFor("the nudged sync") { syncs.get() >= before + 1 }
            // The socket and then the tickets fail: sync goes on as it was.
            service.ticketAnswer = { MockResponse().setResponseCode(503) }
            open.close(1011, null)
            waitFor("tickets asked again") { service.tickets.get() >= 3 }
            assertTrue(scheduler.status.value.toString(), scheduler.status.value is SyncStatus.Synced)
            assertTrue(schedulerLog.toString(), schedulerLog.isEmpty())
        } finally {
            jobs.forEach { it.cancelAndJoin() }
        }
    }

    // When the socket is held, in virtual time.

    private class Lifecycle(scope: TestScope, wsUrl: String? = "wss://ws.example.org") {
        val events = ArrayList<String>()
        val session = Session("https://api.example.org", wsUrl)
        val live = MutableStateFlow<LiveSync?>(LiveSync(session, "dev_here", Client()))
        val online = MutableStateFlow(true)
        val presence = DesktopPresence(clock = { scope.currentTime })
        val link = NudgeLink(clock = { scope.currentTime }, log = {})
        val nudges = DesktopSyncNudges(live, online, presence.present, presence.woken, link) { held ->
            events += "open ${held.deviceId}"
            try {
                awaitCancellation()
            } finally {
                events += "close"
            }
        }
        val jobs = listOf(scope.backgroundScope.launch { nudges.run() }, scope.backgroundScope.launch { presence.run() })

        init { scope.runCurrent() }
    }

    @Test fun theSocketIsHeldWhileSignedInOnlineAndActive() = runTest {
        val run = Lifecycle(this)
        assertEquals(listOf("open dev_here"), run.events)
        // Offline mode closes it, and its end opens it again.
        run.online.value = false
        runCurrent()
        assertEquals(listOf("open dev_here", "close"), run.events)
        run.online.value = true
        runCurrent()
        assertEquals(listOf("open dev_here", "close", "open dev_here"), run.events)
        // Signing out closes it.
        run.live.value = null
        runCurrent()
        assertEquals("close", run.events.last())
        assertEquals(4, run.events.size)
        // The same session after another sync keeps the same socket.
        val live = LiveSync(run.session, "dev_here", Client())
        run.live.value = live
        runCurrent()
        run.live.value = LiveSync(run.session, "dev_here", Client())
        runCurrent()
        assertEquals(5, run.events.size)
        // Shutdown closes it.
        run.jobs.forEach { it.cancel() }
        runCurrent()
        assertEquals("close", run.events.last())
    }

    @Test fun halfAnHourAwayClosesItAndComingBackOpensIt() = runTest {
        val run = Lifecycle(this)
        advanceTimeBy(29 * MINUTE)
        runCurrent()
        run.presence.activity()
        advanceTimeBy(29 * MINUTE)
        runCurrent()
        assertEquals(listOf("open dev_here"), run.events)
        advanceTimeBy(MINUTE + 1)
        runCurrent()
        assertEquals(listOf("open dev_here", "close"), run.events)
        // Away, nothing reopens it on its own.
        advanceTimeBy(5 * 60 * MINUTE)
        runCurrent()
        assertEquals(2, run.events.size)
        // Focus, or any use of the window.
        run.presence.activity()
        runCurrent()
        assertEquals(listOf("open dev_here", "close", "open dev_here"), run.events)
        advanceTimeBy(30 * MINUTE + 1)
        runCurrent()
        assertEquals("close", run.events.last())
    }

    @Test fun sleepClosesItAndWakingOpensANewOne() = runTest {
        val run = Lifecycle(this)
        run.presence.sleeping()
        runCurrent()
        assertEquals(listOf("open dev_here", "close"), run.events)
        // Activity while the computer is said to be asleep does not open it.
        run.presence.activity()
        runCurrent()
        assertEquals(2, run.events.size)
        run.presence.woke()
        runCurrent()
        assertEquals(listOf("open dev_here", "close", "open dev_here"), run.events)
        // The same wake, reported again by the wall clock: no second socket.
        advanceTimeBy(20_000)
        run.presence.woke()
        runCurrent()
        assertEquals(3, run.events.size)
        // A later wake nobody announced still replaces the socket, which may have died meanwhile.
        advanceTimeBy(60_000)
        run.presence.woke()
        runCurrent()
        assertEquals(listOf("open dev_here", "close", "open dev_here", "close", "open dev_here"), run.events)
        // A wake after half an hour away counts as coming back.
        advanceTimeBy(31 * MINUTE)
        runCurrent()
        assertEquals("close", run.events.last())
        run.presence.woke()
        runCurrent()
        assertEquals("open dev_here", run.events.last())
    }

    @Test fun comingBackTriesASocketThatIsDownAtOnceAndOnlyThen() = runTest {
        val run = Lifecycle(this)
        suspend fun fail() = runCatching { run.link.open { throw IOException("secret") } }
        // An attempt under way goes on.
        run.nudges.retry()
        runCurrent()
        assertEquals(1, run.events.size)
        fail()
        // One that failed just now is not repeated by the same click.
        run.nudges.retry()
        runCurrent()
        assertEquals(1, run.events.size)
        advanceTimeBy(NudgeLink.RETRY_GAP)
        run.nudges.retry()
        runCurrent()
        assertEquals(listOf("open dev_here", "close", "open dev_here"), run.events)
        // An open socket is left alone, and so is an account the service refused.
        val socket = run.link.open { FakeSocket() }
        advanceTimeBy(MINUTE)
        run.nudges.retry()
        runCurrent()
        assertEquals(3, run.events.size)
        socket.close()
        run.nudges.retry()
        runCurrent()
        assertEquals(5, run.events.size)
        run.link.refused()
        run.nudges.retry()
        runCurrent()
        assertEquals(5, run.events.size)
    }

    @Test fun theGapBeforeTryingAtOnceGrowsAndIsNeverShorterThanTheServiceAsked() = runTest {
        val link = NudgeLink(clock = { currentTime }, log = {})
        suspend fun gapAfter(failure: Exception): Long {
            runCatching { link.attempt { throw failure } }
            val from = currentTime
            while (!link.mayRetry()) advanceTimeBy(1_000)
            return currentTime - from
        }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L), List(6) { gapAfter(IOException()) })
        link.open { FakeSocket() }.close()
        assertTrue(link.mayRetry())
        val asked = SyncRemoteException(RemoteFailure.UNAVAILABLE, "HTTP 429", retryAfterSeconds = 300)
        assertEquals(300_000L, gapAfter(asked))
        // The client's own next try waits as long too, once.
        runCatching { link.attempt { throw asked } }
        val from = currentTime
        link.waitAsAsked()
        link.waitAsAsked()
        assertEquals(300_000L, currentTime - from)
    }

    @Test fun theLinkSaysItIsDownOnlyWhileASocketIsWanted() = runTest {
        val link = NudgeLink(clock = { currentTime }, log = {})
        val off = ArrayList<Pair<Long, Boolean>>()
        backgroundScope.launch { link.off().collect { off += currentTime to it } }
        runCurrent()
        assertFalse(link.down.first())
        // Opening one takes a moment, and is no news.
        link.connecting()
        assertTrue(link.down.first())
        advanceTimeBy(5_000)
        val socket = link.open { FakeSocket() }
        assertFalse(link.down.first())
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(0L to false), off)
        // It closed and does not open again: after a while the window says so, once.
        socket.close()
        runCatching { link.open { throw IOException("down") } }
        link.connecting()
        runCatching { link.open { throw IOException("down") } }
        advanceTimeBy(NudgeLink.NOTE_AFTER + 1)
        runCurrent()
        assertEquals(listOf(0L to false, 85_000L to true), off)
        // Away, offline or signed out nobody wants one.
        link.idle()
        runCurrent()
        assertFalse(link.down.first())
        assertEquals(false, off.last().second)
    }

    @Test fun someoneHereNeverWaitsMoreThanAMinuteForTheNextTry() {
        assertEquals(MINUTE, DesktopSyncNudges.NUDGE_TIMING.backoffMax)
    }

    @Test fun noSocketWithoutAnAddressOrWhileSignedOut() = runTest {
        val run = Lifecycle(this, wsUrl = null)
        run.presence.woke()
        runCurrent()
        assertEquals(emptyList<String>(), run.events)
        run.live.value = null
        run.online.value = false
        run.presence.activity()
        runCurrent()
        assertEquals(emptyList<String>(), run.events)
    }

    @Test fun aJumpOfTheWallClockIsAWake() = runTest {
        var wall = 1_000_000L
        var wakes = 0
        val job = backgroundScope.launch { watchSuspends({ wakes++ }, tick = 15_000, slack = 30_000, wall = { wall + currentTime }) }
        runCurrent()
        advanceTimeBy(10 * MINUTE)
        runCurrent()
        assertEquals(0, wakes)
        // The computer slept for an hour: no time passed for this process, an hour for the wall clock.
        wall += 60 * MINUTE
        advanceTimeBy(15_001)
        runCurrent()
        assertEquals(1, wakes)
        advanceTimeBy(10 * MINUTE)
        runCurrent()
        assertEquals(1, wakes)
        job.cancel()
    }

    /** A socket in virtual time: what the client sends, and what the test makes the service say. */
    private class FakeSocket : NudgeSocket {
        override val incoming = Channel<String>(Channel.UNLIMITED)
        val sent = ArrayList<String>()
        var closed = false
        override fun send(text: String): Boolean = (!closed).also { if (it) sent += text }
        override fun close() {
            closed = true
            incoming.close()
        }
    }

    @Test fun nineMinutePingsCoalescedNudgesAndBackoffInVirtualTime() = runTest {
        val sockets = ArrayList<FakeSocket>()
        val urls = ArrayList<String>()
        val tickets = AtomicInteger()
        var pulls = 0
        var cursor: Long? = 10
        val client = SyncNudgeClient(
            ticket = { WsTicket(null, "t${tickets.incrementAndGet()}", null) },
            wsUrl = "wss://ws.example.org",
            connector = NudgeConnector { url -> urls += url; FakeSocket().also { sockets += it } },
            cursorSeq = { cursor },
            pull = { pulls++ },
            random = Random(7),
        )
        val job = backgroundScope.launch { client.run() }
        runCurrent()
        assertEquals(listOf("wss://ws.example.org?ticket=t1"), urls)
        assertEquals(1, pulls)
        val socket = sockets.single()

        // The default keepalive: a ping every nine minutes, under API Gateway's ten.
        assertEquals(9 * MINUTE, NudgeTiming().pingInterval)
        advanceTimeBy(9 * MINUTE - 1)
        runCurrent()
        assertEquals(emptyList<String>(), socket.sent)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("""{"action":"ping"}"""), socket.sent)
        socket.incoming.send("""{"type":"pong"}""")
        advanceTimeBy(9 * MINUTE)
        runCurrent()
        assertEquals(2, socket.sent.size)
        socket.incoming.send("""{"type":"pong"}""")
        runCurrent()

        // seq at or behind the cursor is ignored; a burst ahead of it within 250 ms is one pull.
        socket.incoming.send("""{"type":"sync","seq":10}""")
        advanceTimeBy(300)
        runCurrent()
        assertEquals(1, pulls)
        for (seq in 11L..15L) {
            socket.incoming.send("""{"type":"sync","seq":$seq}""")
            advanceTimeBy(40)
        }
        advanceTimeBy(300)
        runCurrent()
        assertEquals(2, pulls)
        // A device that cannot tell how far it is pulls on every nudge.
        cursor = null
        socket.incoming.send("""{"type":"sync","seq":1}""")
        advanceTimeBy(300)
        runCurrent()
        assertEquals(3, pulls)

        // The socket drops after it was stable: back within a second, with a new ticket and a catch-up pull.
        socket.incoming.close()
        runCurrent()
        assertEquals(1, urls.size)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("wss://ws.example.org?ticket=t2", urls.last())
        assertEquals(4, pulls)

        // Sockets that keep failing wait longer each time, never past five minutes.
        val gaps = ArrayList<Long>()
        var last = currentTime
        repeat(12) {
            sockets.last().incoming.close()
            val before = urls.size
            while (urls.size == before) advanceTimeBy(100)
            runCurrent()
            gaps += currentTime - last
            last = currentTime
        }
        assertTrue(gaps.toString(), gaps.zipWithNext().take(6).all { (a, b) -> b >= a / 2 })
        assertTrue(gaps.toString(), gaps.all { it <= 5 * MINUTE + 100 })
        assertTrue(gaps.toString(), gaps.last() >= 5 * MINUTE / 2)
        // Each socket had a ticket of its own.
        assertEquals(urls.size, urls.toSet().size)
        assertEquals(urls.size, tickets.get())
        job.cancel()
        runCurrent()
        assertTrue(sockets.last().closed)
    }

    private companion object {
        const val ID_TOKEN = "header.payload.signature"
        const val MINUTE = 60_000L
    }
}
