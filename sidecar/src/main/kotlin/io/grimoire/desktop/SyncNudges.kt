package io.grimoire.desktop

import io.grimoire.reading.sync.HttpCellRemote
import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeRefusedException
import io.grimoire.reading.sync.NudgeSocket
import io.grimoire.reading.sync.NudgeTiming
import io.grimoire.reading.sync.SyncNudgeClient
import io.grimoire.reading.sync.SyncRemoteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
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
 * How the Sync Nudge WebSocket is doing. While it is wanted and not open, sync pulls more often
 * ([SyncTimes.unlinked]) and the window says that live updates are off.
 */
internal class NudgeLink(
    /** Milliseconds from any fixed point, never going back. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Takes what kind of failure it was: a type, a refusal's name or an HTTP status. Never an address or a ticket. */
    private val log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.WARNING, "Live updates could not connect ($it)") },
) {
    enum class State {
        /** Nobody wants a socket: signed out, offline, away, or the service has none. */
        IDLE,
        CONNECTING,
        OPEN,

        /** It failed or closed. The client tries again after its wait, or at once on [mayRetry]. */
        WAITING,

        /** The account was refused. Asking again soon changes nothing. */
        REFUSED,
    }

    private val current = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = current.asStateFlow()

    /** Sync has to look for changes by itself: a socket is wanted and none is open. A refused account is not asked more often. */
    val down: Flow<Boolean> = current.map { it == State.CONNECTING || it == State.WAITING }.distinctUntilChanged()

    /** What the window says, only once it has lasted [after]: opening a socket takes a moment. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun off(after: Long = NOTE_AFTER): Flow<Boolean> = current
        .map { it == State.CONNECTING || it == State.WAITING }
        .distinctUntilChanged()
        .transformLatest { off ->
            if (off) delay(after)
            emit(off)
        }
        .onStart { emit(false) }
        .distinctUntilChanged()

    /** When someone coming back may try again at once, or null when they may now. */
    @Volatile private var retryAt: Long? = null

    /** Until when the service asked not to be asked for a ticket, or null. */
    @Volatile private var askedUntil: Long? = null

    /** Failures since a socket was last open. */
    private var failures = 0
    private var logged = false

    fun idle() { current.value = State.IDLE }
    fun connecting() { current.value = State.CONNECTING }
    fun refused() { current.value = State.REFUSED }

    /**
     * Whether someone coming back may try at once. An attempt under way goes on, and one that failed just now
     * is not repeated: the gap grows with each failure, and is never shorter than the service asked for.
     */
    fun mayRetry(): Boolean = current.value == State.WAITING && retryAt.let { it == null || clock() >= it }

    /** Returns once the wait the service asked for is over. [SyncNudgeClient] knows only its own. */
    suspend fun waitAsAsked() {
        askedUntil?.let { delay(it - clock()) }
        askedUntil = null
    }

    /** The socket [connect] opens. It counts as open until it is closed. */
    suspend fun open(connect: suspend () -> NudgeSocket): NudgeSocket {
        val socket = attempt(connect)
        logged = false
        retryAt = null
        failures = 0
        current.value = State.OPEN
        return object : NudgeSocket by socket {
            override fun close() {
                current.compareAndSet(State.OPEN, State.WAITING)
                socket.close()
            }
        }
    }

    /** One step on the way to a socket. Of a run of failures the log names the first. */
    suspend fun <T> attempt(step: suspend () -> T): T {
        try {
            return step()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val now = clock()
            val asked = (failure as? SyncRemoteException)?.retryAfterSeconds?.let { now + it.coerceIn(0, LONGEST_WAIT) * 1000 }
            askedUntil = asked
            retryAt = maxOf(now + (RETRY_GAP shl failures.coerceAtMost(8)).coerceAtMost(LONGEST_GAP), asked ?: now)
            failures++
            current.value = State.WAITING
            if (!logged) log(kind(failure))
            logged = true
            throw failure
        }
    }

    private fun kind(failure: Exception): String = when (failure) {
        is NudgeRefusedException -> "HTTP 429"
        is NudgeConnectException -> failure.kind
        is SyncRemoteException -> listOfNotNull(failure.failure.name, failure.message?.let(STATUS::find)?.value).joinToString(", ")
        else -> failure.javaClass.simpleName
    }

    companion object {
        /** A connect that failed this lately is not tried again just because someone used the window. */
        const val RETRY_GAP = 5_000L

        /** What the gap grows to while connecting keeps failing. */
        const val LONGEST_GAP = 60_000L

        /** Seconds. The service knows best when to come back, but not to stay away for good. */
        private const val LONGEST_WAIT = 30 * 60L

        /** How long live updates are off before the window says so. */
        const val NOTE_AFTER = 20_000L

        /** The status in a refusal's message. The rest of it is the service's words, and not for the log. */
        private val STATUS = Regex("""HTTP \d{3}""")
    }
}

/** A nudge socket that did not open. [kind] is an error's type or an HTTP status, and is all that is said of it. */
internal class NudgeConnectException(val kind: String) : IOException("The nudge socket failed ($kind)")

/**
 * Holds the Sync Nudge WebSocket while, and only while, the scheduler names a live session that has a
 * socket address, offline mode is off and someone is at this computer ([DesktopPresence]). Each wake from
 * sleep opens it again. Going away, sleep, offline mode, sign-out and shutdown close it at once.
 *
 * Each socket that opens asks for one catch-up sync, as reading-core's [SyncNudgeClient] does: coming
 * back from idle or sleep takes what changed meanwhile. A socket or ticket that fails changes nothing of
 * the sync status: [link] says that it is down, and sync pulls more often until it is open.
 */
internal class DesktopSyncNudges(
    private val live: StateFlow<LiveSync?>,
    private val online: Flow<Boolean>,
    private val present: Flow<Boolean>,
    private val woken: Flow<Long>,
    private val link: NudgeLink = NudgeLink(),
    private val onRetry: (() -> Boolean)? = null,
    private val onNetworkReturned: (() -> Boolean)? = null,
    private val hold: suspend (LiveSync) -> Unit,
) {
    private val retries = MutableStateFlow(0L)

    /** Someone is here: a socket that is down is opened now instead of after its wait. */
    fun retry() {
        if (!link.mayRetry()) return
        if (onRetry?.invoke() == true) return
        retries.update { it + 1 }
    }

    /** Connectivity returned or switched networks: reset normal backoff and renew any half-open socket. */
    fun networkReturned() {
        onNetworkReturned?.invoke()
    }

    suspend fun run() {
        combine(live, online, present, woken, retries) { live, online, present, wake, retry ->
            live?.takeIf { online && present && it.session.wsUrl != null }?.let { Triple(it, wake, retry) }
        }
            .distinctUntilChanged()
            .collectLatest { held ->
                if (held == null) return@collectLatest link.idle()
                link.connecting()
                hold(held.first)
            }
    }

    /** Holds a [SyncNudgeClient] for the active session so [retry] wakes it in place without losing refusal backoff. */
    internal class Holder(
        private val connector: NudgeConnector,
        private val online: () -> Boolean,
        private val pull: () -> Unit,
        private val timing: NudgeTiming = NUDGE_TIMING,
        private val log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.INFO, it) },
        private val link: NudgeLink = NudgeLink(),
        private val fetch: (() -> Unit)? = null,
    ) {
        @Volatile private var active: SyncNudgeClient? = null
        @Volatile private var held: Pair<LiveSync, SyncNudgeClient>? = null
        @Volatile private var currentCell: HttpCellRemote? = null

        fun retry(): Boolean {
            val client = active ?: return false
            client.retry()
            return true
        }

        fun networkReturned(): Boolean {
            val client = active ?: return false
            client.networkReturned()
            return true
        }

        suspend fun hold(live: LiveSync) {
            CloudConnection(live.session, online).use { connection ->
                val cell = HttpCellRemote(connection.session, connection)
                currentCell = cell
                val client = held?.takeIf { it.first == live }?.second ?: SyncNudgeClient(
                    ticket = {
                        link.waitAsAsked()
                        link.connecting()
                        link.attempt { checkNotNull(currentCell) { "No active nudge connection" }.wsTicket(live.deviceId) }
                    },
                    wsUrl = live.session.wsUrl,
                    connector = { url -> link.open { connector.connect(url) } },
                    cursorSeq = live::cursorSeq,
                    pull = pull,
                    timing = timing,
                    fetch = fetch,
                ).also { held = live to it }
                active = client
                try {
                    val refused = client.run()
                    link.refused()
                    log("Sync nudges stopped ($refused)")
                } finally {
                    if (active === client) active = null
                    if (currentCell === cell) currentCell = null
                }
            }
        }
    }

    companion object {
        /** Someone is here while the socket is held, so it is never left closed for longer than a minute. */
        val NUDGE_TIMING = NudgeTiming(backoffMax = 60_000L)

        /**
         * Holds one session's socket: tickets from its cell over a connection that sends nothing in offline
         * mode, sockets from [connector], and [pull] for each nudge. [link] follows it. Logs only why the
         * account refused it.
         */
        fun holder(
            connector: NudgeConnector,
            online: () -> Boolean,
            pull: () -> Unit,
            timing: NudgeTiming = NUDGE_TIMING,
            log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.INFO, it) },
            link: NudgeLink = NudgeLink(),
            fetch: (() -> Unit)? = null,
        ): suspend (LiveSync) -> Unit = Holder(connector, online, pull, timing, log, link, fetch)::hold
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
            continuation.resumeWithException(NudgeConnectException("unreadable address"))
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
                val failure = if (response?.code == TOO_MANY) NudgeRefusedException()
                else NudgeConnectException(response?.let { "HTTP ${it.code}" } ?: t.javaClass.simpleName)
                if (continuation.isActive) continuation.resumeWithException(failure)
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
        const val TOO_MANY = 429
    }
}
