package io.grimoire.desktop

import io.grimoire.reading.sync.PendingHiddenLock
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncStore
import io.grimoire.reading.sync.SyncTransaction

/**
 * Keeps sync taking while the service will not take edits. [SyncEngine.sync] sends first and takes after,
 * so a service that asks for a wait before the next push would also keep other devices' changes away.
 *
 * Once a push is answered with such a wait, [store] keeps the queue from the engine until the wait is
 * over: [sync] then only pulls. The queue itself stays as it is, on disk, and goes when it may.
 *
 * The engine never pulls while a push has no answer, because the answer to the same push sent again can
 * be older than what the pull brought. A push the service would not take is therefore taken apart first:
 * its edits lose its token, and go in a new push later. They set values, so that applies nothing twice.
 */
internal class SendingHold(
    private val inner: SyncStore,
    service: SyncRemote,
    /** Milliseconds from any fixed point, never going back. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Takes what kind of refusal it was and for how long, and nothing the service said with it. */
    private val log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.WARNING, "Sending changes waits ($it)") },
) {
    @Volatile private var until: Long? = null

    /** The refusal of the last push, when it asked for a wait. */
    private var asked: SyncRemoteException? = null

    /** Of a run of refusals the log names the first. */
    private var logged = false

    /** What the engine reads and writes. */
    val store: SyncStore = object : SyncStore by inner {
        override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = inner.transaction {
            if (heldFor() == null) block() else object : SyncTransaction by this {
                override suspend fun sendable(limit: Int): List<QueuedEdit> = emptyList()
                override suspend fun pendingHiddenLock(): PendingHiddenLock? = null
            }.block()
        }
    }

    /** What the engine asks the service with. */
    val remote: SyncRemote = object : SyncRemote by service {
        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
            watched { service.push(deviceId, clientToken, edits) }

        override suspend fun push(
            deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?,
        ): PushResponse = watched { service.push(deviceId, clientToken, edits, hiddenLock) }
    }

    /** How many milliseconds until edits may go again, or null when they may now. */
    fun heldFor(): Long? = until?.let { it - clock() }?.takeIf { it > 0 }

    /** One sync of [engine], which works on [store] and [remote]. While edits may not go, it only pulls. */
    suspend fun sync(engine: SyncEngine): SyncReport {
        asked = null
        return try {
            engine.sync()
        } catch (failure: SyncRemoteException) {
            val wait = failure.retryAfterSeconds
            if (failure !== asked || wait == null) throw failure
            takeApart()
            val seconds = wait.coerceIn(SHORTEST, LONGEST)
            until = clock() + seconds * 1000
            if (!logged) log("${failure.failure.name}, $seconds s")
            logged = true
            engine.sync()
        }
    }

    private suspend fun <T> watched(push: suspend () -> T): T = try {
        push().also { logged = false }
    } catch (failure: SyncRemoteException) {
        if (failure.retryAfterSeconds != null) asked = failure
        throw failure
    }

    private suspend fun takeApart() = inner.transaction {
        // The push under way is at the head of what can be sent.
        sendable(SyncEngine.MAX_BATCH).filter { it.batch != null }.forEach { replace(it.copy(batch = null)) }
        pendingHiddenLock()?.takeIf { it.batch != null }?.let { savePendingHiddenLock(it.copy(batch = null)) }
    }

    private companion object {
        /** Seconds. The service knows best when to come back, but not to hammer it, nor to stay away for good. */
        const val SHORTEST = 15L
        const val LONGEST = 30 * 60L
    }
}
