package io.grimoire.desktop

import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** Sync for one signed-in account, as [SyncScheduler] uses it. */
internal interface SyncClient : AutoCloseable {
    /** One whole sync: it sends what changed here, then takes what changed elsewhere. */
    suspend fun sync(): SyncReport
}

/** What waits in the library for the next sync. */
internal enum class LocalChange {
    /** Only chapters: what reading makes, one after another. */
    CHAPTERS,

    /**
     * Something the user set: a novel in or out of the library, a category, a rating. Also the first
     * chapter list of a novel from another device, whose read state waits in sync until it comes.
     */
    EDIT,
}

/** How long [SyncScheduler] waits, in milliseconds. */
internal data class SyncTimes(
    /** Between the end of a sync and the next, when nothing asks for one sooner. */
    val ordinary: Long = 5 * 60_000L,
    /** Coming back to the window starts no sync this soon after the last. */
    val focusGap: Long = 30_000L,
    /** From the first chapter change, so that a chapter read and the next one go together. */
    val chapters: Long = 60_000L,
    /** From the first other change, so that a few made in a row go together. */
    val edit: Long = 5_000L,
    /** After the service could not be reached. It doubles each time, up to [ordinary]. */
    val retry: Long = 15_000L,
    /** After a failure that another try soon would only repeat. */
    val refused: Long = 30 * 60_000L,
)

/**
 * Decides when to sync, for as long as someone is signed in. It syncs at the start, when the window
 * gets focus, a moment after the library changes, every few minutes, and as soon as offline mode
 * ends. A sync both sends and takes, so nothing more follows one.
 *
 * With nobody signed in there is no client, and the library is neither read nor written for sync.
 */
internal class SyncScheduler(
    private val accounts: SyncAccounts,
    private val connect: (SyncSession) -> SyncClient,
    /** False in offline mode. */
    private val online: Flow<Boolean>,
    /** Changes with every write to the library that sync did not make. */
    private val writes: Flow<Long>,
    /** What those writes left for sync, or null when they left nothing. */
    private val waiting: suspend () -> LocalChange?,
    /** Shows what a sync wrote to the library. */
    private val publish: suspend () -> Unit,
    private val times: SyncTimes = SyncTimes(),
    /** Milliseconds from any fixed point, never going back. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Takes the name of a failure, and nothing the service or the library said with it. */
    private val log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.WARNING, "Sync failed ($it)") },
) {
    private val focus = MutableStateFlow(0L)

    /** A sync may have written to the library since [publish] last ran. */
    private var unpublished = false

    /** One thing that can fail again and again. The same failure again is not news. */
    private inner class Failures {
        private var last: String? = null

        /** Takes how it went: null when it worked. */
        fun report(failure: Exception?) {
            val name = failure?.let(::name)
            if (name != null && name != last) log(name)
            last = name
        }
    }

    private val showing = Failures()

    /** The window has focus again. */
    fun focused() = focus.update { it + 1 }

    /** Runs until it is cancelled. A sync under way is cancelled with it, and loses nothing. */
    suspend fun run() {
        accounts.session.collectLatest { session ->
            // The last account's sync was cut short: what it had written is in the library all the same.
            if (unpublished) show()
            if (session == null) return@collectLatest
            val client = try {
                connect(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Making a client asks nobody, so it fails the same way again: an address sync refuses, say.
                // Another session may have a better one.
                log(name(failure))
                return@collectLatest
            }
            client.use { coroutineScope { Turns(it, signals(this)).run(); coroutineContext.cancelChildren() } }
        }
    }

    private suspend fun show() {
        try {
            publish()
            unpublished = false
            showing.report(null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // The next sync tries again.
            showing.report(failure)
        }
    }

    private data class Signals(val online: Boolean, val focus: Long, val writes: Long)

    private suspend fun signals(scope: CoroutineScope): StateFlow<Signals> = combine(online, focus, writes, ::Signals).stateIn(scope)

    /** The syncs of one session, one after another. */
    private inner class Turns(private val client: SyncClient, private val signals: StateFlow<Signals>) {
        /** When the next sync is due if nothing asks for one sooner. The first is due now. */
        private var due = clock()

        /** When the last one ended, or null before the first. */
        private var ended: Long? = null

        /** When the changes that wait here are due, or null when none do. */
        private var changesDue: Long? = null

        /** The last sync failed. Until [due], a change here does not start another. */
        private var failed = false

        /** It failed in a way that coming back to the window, or online, does not settle either. */
        private var refused = false

        private var retryAfter = times.retry
        private val syncing = Failures()
        private val looking = Failures()

        /** Returns when no later sync of this session can work. */
        suspend fun run() {
            var seen = signals.value
            while (true) {
                val now = clock()
                val next = minOf(due, changesDue?.takeUnless { failed } ?: Long.MAX_VALUE)
                val change = when {
                    !seen.online -> signals.first { it != seen }
                    next > now -> withTimeoutOrNull(next - now) { signals.first { it != seen } }
                    else -> null
                }
                if (change != null) {
                    if (change.online && !seen.online && !refused) due = clock()
                    if (change.focus != seen.focus && !refused && ended.let { it == null || clock() - it >= times.focusGap }) due = clock()
                    if (change.writes != seen.writes) look()
                    seen = change
                    continue
                }
                // Focus from before this sync has been answered by it. A write during it is looked at after it.
                seen = signals.value
                if (!seen.online) continue
                if (!sync()) return
                look()
            }
        }

        private suspend fun look() {
            val change = try {
                waiting().also { looking.report(null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The next sync takes the changes along. What was already due stays so.
                looking.report(failure)
                return
            }
            val at = clock() + when (change) {
                null -> { changesDue = null; return }
                LocalChange.CHAPTERS -> times.chapters
                LocalChange.EDIT -> times.edit
            }
            // From the first change on: one that follows does not put the sync off.
            changesDue = minOf(changesDue ?: at, at)
        }

        private suspend fun sync(): Boolean {
            val owed = unpublished
            unpublished = true
            changesDue = null
            val failure = try {
                // Nothing moved, so this one left nothing to show.
                if (client.sync() == SyncReport()) unpublished = owed
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure
            }
            if (failure is SyncAccountException) {
                // Found before anything is written. Only another session can settle it.
                unpublished = owed
                syncing.report(failure)
                return false
            }
            // A sync that failed can have stored answers before it did.
            if (unpublished) show()
            settle(failure)
            return true
        }

        private fun settle(failure: Exception?) {
            val now = clock()
            ended = now
            failed = failure != null
            refused = false
            syncing.report(failure)
            if (failure == null) {
                retryAfter = times.retry
                due = now + times.ordinary
                return
            }
            due = now + when ((failure as? SyncRemoteException)?.failure) {
                // Sign-in may yet renew the session, or end it.
                RemoteFailure.SIGNED_OUT -> times.ordinary
                RemoteFailure.QUOTA_EXCEEDED, RemoteFailure.INVALID, RemoteFailure.ACCOUNT_UNAVAILABLE, null -> {
                    // Null is no failure of the network or the service, which all come as a SyncRemoteException: the fault is here.
                    refused = true
                    times.refused
                }
                else -> retryAfter.also { retryAfter = minOf(it * 2, times.ordinary) }
            }
        }
    }

    private fun name(failure: Exception): String = (failure as? SyncRemoteException)?.failure?.name ?: failure.javaClass.simpleName
}
