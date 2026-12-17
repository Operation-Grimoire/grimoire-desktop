package io.grimoire.desktop

import io.grimoire.reading.sync.HttpCellRemote
import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeSocket
import io.grimoire.reading.sync.NudgeTiming
import io.grimoire.reading.sync.SyncNudgeClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Whether someone is at this computer, as far as the app can tell: the window got focus, or they used it,
 * in the last [idleAfter] milliseconds, and the computer is not going to sleep. The shell reports focus,
 * use and sleep; [watchSuspends] notices a wake that nobody reported.
 */
internal class DesktopPresence(
    private val idleAfter: Long = IDLE_AFTER,
    /** Milliseconds from any fixed point, never going back. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    @Volatile private var lastActive = clock()
    @Volatile private var lastWake: Long? = null
    private val idle = MutableStateFlow(false)
    private val asleep = MutableStateFlow(false)
    private val wakes = MutableStateFlow(0L)

    /** True while someone is here and the computer is awake. */
    val present: Flow<Boolean> = combine(idle, asleep) { idle, asleep -> !idle && !asleep }.distinctUntilChanged()

    /** Counts the wakes from sleep: each one stands for a socket that may have died meanwhile. */
    val woken: StateFlow<Long> = wakes.asStateFlow()

    /** The window got focus, or someone used it. */
    fun activity() {
        lastActive = clock()
        idle.value = false
    }

    /** The computer is about to sleep. */
    fun sleeping() {
        asleep.value = true
    }

    /**
     * The computer woke up: the person is most likely back. The shell and [watchSuspends] can both report
     * the same wake; one within [WAKE_REPEAT] of the last, with no sleep between, opens no second socket.
     */
    @Synchronized
    fun woke() {
        val now = clock()
        val repeated = !asleep.value && lastWake?.let { now - it < WAKE_REPEAT } == true
        asleep.value = false
        activity()
        if (repeated) return
        lastWake = now
        wakes.update { it + 1 }
    }

    /** Marks the person away after [idleAfter] without [activity]. Runs until cancelled. */
    suspend fun run() {
        while (true) {
            val left = lastActive + idleAfter - clock()
            if (left > 0) {
                delay(left)
                continue
            }
            idle.value = true
            idle.first { !it }
        }
    }

    companion object {
        /** Half an hour without the window's focus or use. */
        const val IDLE_AFTER = 30 * 60_000L

        /** [watchSuspends] notices a wake within its tick and slack of 45 seconds. */
        const val WAKE_REPEAT = 60_000L
    }
}

/**
 * Calls [woke] when the wall clock moved much further than [tick] while this waited one: the computer
 * slept. It works the same on every system, and needs nobody to report the wake. A wall clock that is
 * set forward counts as a wake too, which only opens the socket again.
 */
internal suspend fun watchSuspends(
    woke: () -> Unit,
    tick: Long = 15_000L,
    slack: Long = 30_000L,
    wall: () -> Long = System::currentTimeMillis,
) {
    while (true) {
        val before = wall()
        delay(tick)
        if (wall() - before > tick + slack) woke()
    }
}

/**
 * Holds the Sync Nudge WebSocket while, and only while, the scheduler names a live session that has a
 * socket address, offline mode is off and someone is at this computer ([DesktopPresence]). Each wake from
 * sleep opens it again. Going away, sleep, offline mode, sign-out and shutdown close it at once.
 *
 * Each socket that opens asks for one catch-up sync, as reading-core's [SyncNudgeClient] does: coming
 * back from idle or sleep takes what changed meanwhile. A socket or ticket that fails changes nothing of
 * the sync status: the pull cadence goes on as before.
 */
internal class DesktopSyncNudges(
    private val live: StateFlow<LiveSync?>,
    private val online: Flow<Boolean>,
    private val present: Flow<Boolean>,
    private val woken: Flow<Long>,
    private val hold: suspend (LiveSync) -> Unit,
) {
    suspend fun run() {
        combine(live, online, present, woken) { live, online, present, wake ->
            live?.takeIf { online && present && it.session.wsUrl != null }?.let { it to wake }
        }
            .distinctUntilChanged()
            .collectLatest { held -> if (held != null) hold(held.first) }
    }

    companion object {
        /**
         * Holds one session's socket: tickets from its cell over a connection that sends nothing in offline
         * mode, sockets from [connector], and [pull] for each nudge. Logs only why the account refused it.
         */
        fun holder(
            connector: NudgeConnector,
            online: () -> Boolean,
            pull: () -> Unit,
            timing: NudgeTiming = NudgeTiming(),
            log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.INFO, it) },
        ): suspend (LiveSync) -> Unit = { live ->
            CloudConnection(live.session, online).use { connection ->
                val cell = HttpCellRemote(connection.session, connection)
                val refused = SyncNudgeClient(
                    ticket = { cell.wsTicket(live.deviceId) },
                    wsUrl = live.session.wsUrl,
                    connector = connector,
                    cursorSeq = live::cursorSeq,
                    pull = pull,
                    timing = timing,
                ).run()
                log("Sync nudges stopped ($refused)")
            }
        }
    }
}

/**
 * Sync Nudge WebSockets with OkHttp. This is Android's `OkHttpNudgeConnector`
 * (Operation-Grimoire/grimoire `app/.../data/sync/OkHttpNudgeConnector.kt`).
 *
 * It follows no redirect, and its failures never carry the URL, which holds a single-use ticket.
 */
internal class OkHttpNudgeConnector(client: OkHttpClient = OkHttpClient()) : NudgeConnector, AutoCloseable {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        // The service's own ping keeps the socket: see SyncNudgeClient.
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun connect(url: String): NudgeSocket = suspendCancellableCoroutine { continuation ->
        val socket = Socket()
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: IllegalArgumentException) {
            continuation.resumeWithException(IOException("The nudge socket's address does not read"))
            return@suspendCancellableCoroutine
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // A waiter cancelled between here and its dispatch never gets the socket: close it.
                if (continuation.isActive) continuation.resume(socket) { _ -> socket.close() } else webSocket.cancel()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                socket.incoming.trySend(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(NORMAL, null)
                socket.incoming.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                socket.incoming.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                socket.incoming.close()
                // OkHttp's own message may name the request: say only what kind of failure it was.
                if (continuation.isActive) continuation.resumeWithException(IOException("The nudge socket failed (${t.javaClass.simpleName})"))
            }
        }
        socket.socket = client.newWebSocket(request, listener)
        continuation.invokeOnCancellation { socket.socket?.cancel() }
    }

    /** Lets go of the threads, so they do not keep the engine's process running after the app closes. */
    override fun close() {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private class Socket : NudgeSocket {
        @Volatile var socket: WebSocket? = null
        override val incoming = Channel<String>(Channel.UNLIMITED)

        override fun send(text: String): Boolean = socket?.send(text) ?: false

        override fun close() {
            incoming.close()
            socket?.let { if (!it.close(NORMAL, null)) it.cancel() }
        }

        override fun toString() = "NudgeSocket"
    }

    private companion object {
        const val NORMAL = 1000
    }
}
