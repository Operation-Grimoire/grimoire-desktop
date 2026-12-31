package io.grimoire.desktop

import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncAccountException
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Sync for one signed-in account, as [SyncScheduler] uses it. */
internal interface SyncClient : AutoCloseable {
    suspend fun start() {}
    suspend fun stop() {}
    /** One whole sync: it sends what changed here, then takes what changed elsewhere. */
    suspend fun sync(): SyncReport

    /** Pulls what changed elsewhere and sends nothing. Null when a full sync is needed first. */
    suspend fun fetch(): SyncReport? = null

    /** This computer's id with the account, once a sync registered it, or null. */
    suspend fun deviceId(): String? = null

    /** The sequence the saved sync cursor stands at ([io.grimoire.reading.sync.cursorSeq]), or null. */
    suspend fun cursorSeq(): Long? = null

    /**
     * Whether sync wrote to the library since the last call, apart from what it pulled: weighing what
     * changed here can give chapters the read state sync already held, which the report does not count.
     */
    fun takeLibraryWritten(): Boolean = false

    /**
     * How many milliseconds until this may send again, or null when it may now: the service asked for a
     * wait. A sync meanwhile only takes what changed elsewhere, and what changed here stays queued.
     */
    fun sendingHeldFor(): Long? = null

    /** Whether edits queued for the service have no answer yet. */
    suspend fun unsent(): Boolean = false

    /**
     * Whether the account allows sync again after a pause: one read of the account, never a sync. It is asked
     * when the reader comes back to the window, and never on a timer.
     */
    suspend fun reactivated(): Boolean = false
}

/**
 * A session whose last sync went through, so this computer is one of the account's devices: what the
 * Sync Nudge WebSocket needs to ask for a ticket. See [SyncScheduler.live].
 */
internal class LiveSync(val session: SyncSession, val deviceId: String, private val client: SyncClient) {
    /** How far the local cursor stands, read from the library. */
    suspend fun cursorSeq(): Long? = client.cursorSeq()

    override fun equals(other: Any?) = other is LiveSync && other.session === session && other.deviceId == deviceId
    override fun hashCode() = System.identityHashCode(session) * 31 + deviceId.hashCode()
    override fun toString() = "LiveSync(account=${session.accountId}, deviceId=$deviceId)"
}

/** What waits in the library for the next sync. */
internal enum class LocalChange {
    /** Only chapters: what reading makes, one after another, and where to resume a novel. */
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
    /** The same while someone is here and no nudge socket is open to say that another device changed something. */
    val unlinked: Long = 60_000L,
    /** Coming back to the window, or opening a novel of the library, starts no sync this soon after the last. */
    val focusGap: Long = 30_000L,
    /** A pause in reading sends the chapters read so far, but no sooner than this after the last sync. */
    val reading: Long = 60_000L,
    /** A pause, or leaving a chapter, also counts for chapter changes found up to this long after it: the reader saves at nearly the same moment. */
    val pauseLate: Long = 5_000L,
    /** From the first chapter change, so that a chapter read and the next one go together. */
    val chapters: Long = 60_000L,
    /** From the first other change, so that a few made in a row go together. */
    val edit: Long = 5_000L,
    /** After the service could not be reached. It doubles each time, up to [ordinary]. */
    val retry: Long = 15_000L,
    /** After a failure that another try soon would only repeat. */
    val refused: Long = 30 * 60_000L,
)

/** Where sync stands, for the window to show. */
internal sealed interface SyncStatus {
    /** Nobody is signed in. */
    data object Off : SyncStatus

    /** Someone is signed in, and the first sync since then, or since the user's last choice, has yet to begin. In offline mode it waits. */
    data object Waiting : SyncStatus

    data object Syncing : SyncStatus

    /**
     * With [sendsInMillis], the service asked this computer to wait before it sends again: this sync only
     * took what changed elsewhere, and what changed here goes that long after it.
     *
     * [syncedAt] is when all local edits were last fully synced (zero unsent edits remaining), or null if
     * no full sync without pending local edits has completed in this session yet. [at] is when this sync or
     * fetch finished, used for [sendsInMillis] countdowns.
     */
    data class Synced(
        val report: SyncReport,
        val sendsInMillis: Long? = null,
        val syncedAt: Long? = System.currentTimeMillis(),
        val at: Long = syncedAt ?: System.currentTimeMillis(),
    ) : SyncStatus

    /**
     * The last sync failed and lost nothing. The next one is [retryInMillis] after it, or sooner if
     * something asks for one. Null: none follows until the user asks for a sync or the session changes.
     *
     * With [RemoteFailure.ACCOUNT_DELETING] the sync state here is gone and the session is over. It is
     * shown until someone signs in again.
     */
    data class Failed(val failure: SyncFailure, val retryInMillis: Long?) : SyncStatus {
        val at = System.currentTimeMillis()
    }

    /** The library was last synced with another account. Nothing syncs until the user chooses. */
    data class ChoiceRequired(val switch: AccountSwitch) : SyncStatus {
        val id = java.util.UUID.randomUUID().toString()
    }
}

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
    /**
     * The service says the account of this session is being deleted. Takes the library out of sync and
     * ends the session. The library itself stays.
     */
    private val deleting: suspend (SyncSession) -> Unit,
    private val times: SyncTimes = SyncTimes(),
    /** True while a nudge socket is wanted and none is open: see [NudgeLink.down]. */
    private val unlinked: Flow<Boolean> = flowOf(false),
    /** Milliseconds from any fixed point, never going back. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Wall-clock epoch milliseconds, for [SyncStatus.Synced.syncedAt] and [SyncStatus.Synced.at]. */
    private val wallClock: () -> Long = System::currentTimeMillis,
    /** Takes the name of a failure, and nothing the service or the library said with it. */
    private val log: (String) -> Unit = { System.getLogger("Sync").log(System.Logger.Level.WARNING, "Sync failed ($it)") },
) {
    private val focus = MutableStateFlow(0L)
    private val reading = MutableStateFlow(0L)
    private val leaving = MutableStateFlow(0L)
    private val manual = MutableStateFlow(0L)
    private val nudges = MutableStateFlow(0L)
    private val fetches = MutableStateFlow(0L)
    private val reconnected = MutableStateFlow(0L)
    private val uploads = MutableStateFlow(0L)
    private val idle = MutableStateFlow(0L)
    private val passes = MutableStateFlow(0L)

    /** Counts the syncs that ended, however they went. */
    private val attempts = MutableStateFlow(0L)
    private val alive = MutableStateFlow<LiveSync?>(null)

    /**
     * The running session once a sync of it went through, and so its device is registered. Null when
     * nobody is signed in, while a choice is open, and after the account or a plan limit refused a sync
     * (signed out, not provisioned, being deleted, unavailable, quota exceeded). A failure of the network
     * leaves it as it is.
     */
    val live: StateFlow<LiveSync?> = alive.asStateFlow()

    /** Counts the syncs that went through. */
    val synced: StateFlow<Long> = passes.asStateFlow()

    /** How many times [run] has found nobody signed in and settled down to wait. */
    val signedOutPasses: StateFlow<Long> = idle.asStateFlow()
    private val shown = MutableStateFlow<SyncStatus>(SyncStatus.Off)
    val status: StateFlow<SyncStatus> = shown.asStateFlow()

    /** Calls of [paused] under way, and how many there have been: after each, sync starts over. */
    private data class Pauses(val now: Int = 0, val ever: Long = 0)

    private val pauses = MutableStateFlow(Pauses())

    /** Held while a session syncs, and by [paused]. */
    private val turn = Mutex()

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

    /** A novel of the library was opened: what other devices read of it is wanted, as on [focused]. */
    fun opened() = focused()

    /**
     * The reader has stood still a while. Chapter changes that wait go sooner than [SyncTimes.chapters]
     * would send them, but no sooner than [SyncTimes.reading] after the last sync. Nothing waits: nothing goes.
     */
    fun readingPaused() = reading.update { it + 1 }

    /** The reader left a chapter, for another one or altogether. Chapter changes that wait go at once. */
    fun leftChapter() = leaving.update { it + 1 }

    fun syncNow() = manual.update { it + 1 }

    /**
     * Sends what changed here and was not sent yet, with one sync, and returns when it ended. Returns at
     * once when nothing waits, nothing syncs, or the service asked for a wait. It can take as long as a
     * sync does, so a caller that cannot wait gives it a time limit.
     */
    suspend fun flush() {
        val turns = turns ?: return
        // One under way may have begun before the last change.
        shown.first { it !is SyncStatus.Syncing }
        if (turns.mustWait() || (waiting() == null && !turns.client.unsent())) return
        val before = attempts.value
        syncNow()
        attempts.first { it > before }
    }

    /**
     * Another device changed something, or the nudge socket just opened and may have missed that. A sync
     * starts at once, unlike [focused], and after the one under way if there is one. It waits out what the
     * service asked for, and does nothing while the last sync was refused in a way only time settles.
     */
    fun nudged() = nudges.update { it + 1 }

    /**
     * The person asked for a Book Locker file to go up. A sync that sends starts at once, after the one under way if
     * there is one, as [nudged] does but never pull-only: the upload follows the library's push. It waits out what the
     * service asked for, and does nothing while offline or while the last sync was refused in a way only time settles.
     */
    fun uploadAsked() = uploads.update { it + 1 }

    /** OS connectivity returned: wake backoff and push waiting edits when online and not refused. */
    fun networkReturned() = reconnected.update { it + 1 }

    /** Whether [latest] would get an answer: signed in, online, and not waiting out a failure or service hold. */
    val canFetch: Boolean get() = turns?.canFetch() == true

    /** Milliseconds since the last sync or fetch ended, or null before the first. */
    val sinceFetch: Long? get() = turns?.sinceEnded()

    /**
     * Pulls what other devices changed until now and returns once it is published. False when sync is
     * off, offline, or waiting out a failure. Callers bound how long they wait.
     */
    suspend fun latest(): Boolean {
        val active = turns?.takeIf { it.canFetch() } ?: return false
        val next = active.began + 1
        fetches.update { it + 1 }
        active.done.first { it >= next }
        return turns === active && active.canFetch()
    }

    /** The syncs of a session are under way, and a [syncNow] reaches them. */
    @Volatile private var turning = false

    /** The syncs under way for the session, or null. */
    @Volatile private var turns: Turns? = null

    @Volatile private var lockerRefusal: Pair<SyncSession, SyncRemoteException>? = null

    /** A user-initiated transfer runs outside Turns. Stop the same session as a failed poll would. */
    suspend fun refusedByLocker(session: SyncSession, failure: SyncRemoteException) {
        if (accounts.session.value !== session) return
        log(name(failure))
        if (failure.failure == RemoteFailure.SIGNED_OUT) accounts.disconnected(session)
        else paused {
            if (accounts.session.value === session) lockerRefusal = session to failure
        }
    }

    /**
     * The user asked for a sync. When no syncs are under way for the session, because a choice is
     * open, the last sync failed in a way only another session settles, or no client could be made,
     * sync starts over for it: [syncNow] alone would reach nobody.
     */
    suspend fun requestSync() {
        lockerRefusal = null
        if (turning || accounts.session.value == null) syncNow() else paused {}
    }

    /**
     * Runs [action] with no sync under way and none starting. One that is under way is cancelled, and
     * loses nothing. Afterwards sync starts over with whoever is signed in by then. Never call it from
     * what this scheduler was given to call: it would wait for itself.
     */
    suspend fun <T> paused(action: suspend () -> T): T {
        pauses.update { it.copy(now = it.now + 1) }
        try {
            return turn.withLock { action() }
        } finally {
            pauses.update { Pauses(it.now - 1, it.ever + 1) }
        }
    }

    /**
     * Runs until it is cancelled. A sync under way is cancelled with it, and loses nothing.
     *
     * A session that does not know where its account lives yet asks ([SyncAccounts.locate]) at the start and
     * after each sync that goes through, outside the syncs: moving the session there starts sync over.
     */
    suspend fun run() = coroutineScope {
        // Every value, the first too: one that is conflated away still leaves the latest to answer.
        launch { passes.collect { accounts.locate() } }
        combine(accounts.session, pauses, ::Pair).collectLatest { (session, pauses) ->
            turn.withLock { if (pauses.now == 0) run(session) }
        }
    }

    private suspend fun run(session: SyncSession?) {
        // The last account's sync was cut short: what it had written is in the library all the same.
        if (unpublished) show()
        lockerRefusal?.let { (owner, failure) ->
            if (session === owner) {
                alive.value = null
                shown.value = SyncStatus.Failed(SyncFailure(failure), null)
                return
            }
            lockerRefusal = null
        }
        if (session == null) {
            alive.value = null
            // That its account is being deleted is why nobody is signed in.
            shown.update { it.takeIf { (it as? SyncStatus.Failed)?.failure?.reason == RemoteFailure.ACCOUNT_DELETING } ?: SyncStatus.Off }
            idle.update { it + 1 }
            return
        }
        alive.value = null
        // What was shown was about another session, or a question that may be answered by now.
        shown.value = SyncStatus.Waiting
        val client = try {
            connect(session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Making a client asks nobody, so it fails the same way again: an address sync refuses, say.
            // Another session may have a better one.
            log(name(failure))
            shown.value = SyncStatus.Failed(SyncFailure(failure), null)
            return
        }
        client.use {
            turning = true
            try {
                try {
                    client.start()
                } catch (choice: AccountChoiceRequiredException) {
                    shown.value = SyncStatus.ChoiceRequired(choice.switch)
                    return
                } catch (failure: SyncAccountException) {
                    log(name(failure))
                    // A restored session may still be at the default API with an old cell URL saved. Ask
                    // where the account lives; a moved session restarts this run with the right endpoint.
                    try {
                        accounts.locate()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (other: Exception) {
                        log(name(other))
                    }
                    if (accounts.session.value !== session) return
                    shown.value = SyncStatus.Failed(SyncFailure(failure), null)
                    return
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // Such as a database error while binding the extension lane: report it like connect().
                    log(name(failure))
                    shown.value = SyncStatus.Failed(SyncFailure(failure), null)
                    return
                }
                coroutineScope {
                    Turns(session, it, signals(this)).also { turns = it }.run()
                    coroutineContext.cancelChildren()
                }
            } finally {
                turning = false
                turns = null
                alive.value = null
                withContext(NonCancellable) { client.stop() }
            }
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

    /** What the reader did. */
    private data class Reader(val paused: Long, val left: Long)

    private data class Pulls(
        val manual: Long, val nudge: Long, val fetch: Long, val unlinked: Boolean, val reconnected: Long, val upload: Long,
    )

    private data class Signals(val online: Boolean, val focus: Long, val reader: Reader, val writes: Long, val pulls: Pulls) {
        val manual get() = pulls.manual
        val nudge get() = pulls.nudge
        val fetch get() = pulls.fetch
        val unlinked get() = pulls.unlinked
        val reconnected get() = pulls.reconnected
        val upload get() = pulls.upload
    }

    private suspend fun signals(scope: CoroutineScope): StateFlow<Signals> =
        combine(
            online,
            focus,
            combine(reading, leaving, ::Reader),
            writes,
            combine(manual, nudges, fetches, unlinked, combine(reconnected, uploads, ::Pair)) { manual, nudge, fetch, unlinked, (back, upload) ->
                Pulls(manual, nudge, fetch, unlinked, back, upload)
            },
        ) { online, focus, reader, writes, pulls ->
            Signals(online, focus, reader, writes, pulls)
        }.stateIn(scope)

    /** The syncs of one session, one after another. */
    private inner class Turns(private val session: SyncSession, val client: SyncClient, private val signals: StateFlow<Signals>) {
        /** When the next sync is due if nothing asks for one sooner. The first is due now. */
        private var due = clock()

        /** When the last one ended, or null before the first. */
        @Volatile private var ended: Long? = null

        /** When the changes that wait here are due, or null when none do. */
        private var changesDue: Long? = null

        /** The last sync failed. Until [due], a change here does not start another. */
        @Volatile private var failed = false

        /** It failed in a way that coming back to the window, or online, does not settle either. */
        @Volatile private var refused = false

        /** Why the last sync was refused when the plan or the devices stop it, or null. Only a pause can end by itself. */
        @Volatile private var pause: SyncPause? = null

        /** When the account was last read to see whether a pause is over, or null. */
        private var pauseCheckedAt: Long? = null

        /** The service asked to be left alone until then, whatever happens here. */
        @Volatile private var heldUntil = Long.MIN_VALUE

        /** The service asked for no more edits until then. Syncs go on, and only take. */
        @Volatile private var sendingHeldUntil = Long.MIN_VALUE

        /** True once a sync or fetch went through without failing or halting. */
        @Volatile private var ready = false

        /** How many syncs/fetches began and ended in this session. */
        @Volatile var began = 0L
        val done = MutableStateFlow(0L)

        /** Whether the next immediate wake only asks to pull (nudge or open-chapter fetch). */
        private var fetchOnly = false

        /** True when the wake came from an explicit time-bounded open-chapter peek ([latest]). */
        private var explicitFetch = false

        /** Wall-clock timestamp of the last sync that left zero unsent local edits behind, or null. */
        private var lastSyncedAt: Long? = null

        /** What waits, as the last look found it. */
        private var waitingKind: LocalChange? = null

        /** When the reader paused with nothing waiting yet, or null. It counts for [SyncTimes.pauseLate]. */
        private var pausedAt: Long? = null

        /** The same for leaving a chapter. */
        private var leftAt: Long? = null

        private var retryAfter = times.retry
        private val syncing = Failures()
        private val looking = Failures()
        private val registering = Failures()
        private var loggedThrottle = false

        fun canFetch(): Boolean = ready && signals.value.online && !failed && clock() >= heldUntil

        fun sinceEnded(): Long? = ended?.let { (clock() - it).coerceAtLeast(0L) }

        /** Returns when no later sync of this session can work. */
        suspend fun run() {
            var seen = signals.value
            try {
                while (true) {
                    val now = clock()
                    val next = minOf(
                        due,
                        changesDue?.takeUnless { failed } ?: Long.MAX_VALUE,
                        // After a failure the wait for the service goes on as it is.
                        ended?.takeIf { seen.unlinked && !failed }?.let { it + times.unlinked } ?: Long.MAX_VALUE,
                    )
                    val change = when {
                        !seen.online || next == Long.MAX_VALUE -> signals.first { it != seen }
                        next > now -> withTimeoutOrNull(next - now) { signals.first { it != seen } }
                        else -> null
                    }
                    if (change != null) {
                        var wantsSend = false
                        var wantsPull = false
                        var wantsExplicitFetch = false
                        if (change.online && !seen.online && !refused) { due = soonest(); wantsSend = true }
                        if (change.reconnected != seen.reconnected && change.online && !refused) { due = soonest(); wantsSend = true }
                        if (change.manual != seen.manual) { due = soonest(); wantsSend = true }
                        // A file the person asked to upload goes in a sync that sends, which a pull alone is not.
                        if (change.upload != seen.upload && !refused) { due = soonest(); wantsSend = true }
                        if (change.nudge != seen.nudge && !refused) {
                            due = soonest()
                            // A nudge/reconnect after a failure or while edits wait promotes to a full push+pull.
                            if (failed || waitingKind != null) wantsSend = true else wantsPull = true
                        }
                        if (change.fetch != seen.fetch && !refused) {
                            due = soonest()
                            wantsPull = true
                            wantsExplicitFetch = true
                        }
                        if (change.focus != seen.focus && !refused && (failed || ended.let { it == null || clock() - it >= times.focusGap })) {
                            due = soonest(); wantsSend = true
                        }
                        // A paused account tries nothing by itself. Coming back to the window, say from the page where
                        // a plan was renewed, reads the account once and starts sync again when it allows devices.
                        if (change.focus != seen.focus && refused && reactivated()) {
                            refused = false
                            due = soonest(); wantsSend = true
                        }
                        if (wantsSend) {
                            fetchOnly = false
                            explicitFetch = false
                        } else if (wantsPull) {
                            fetchOnly = true
                            if (wantsExplicitFetch) explicitFetch = true
                        }
                        if (change.reader.left != seen.reader.left) when (waitingKind) {
                            LocalChange.CHAPTERS -> changesDue = sendable(clock())
                            LocalChange.EDIT -> {}
                            null -> leftAt = clock()
                        }
                        if (change.reader.paused != seen.reader.paused) when (waitingKind) {
                            LocalChange.CHAPTERS -> changesDue = changesDue?.let { minOf(it, readingDue()) }
                            // Edits go in a few seconds anyway.
                            LocalChange.EDIT -> {}
                            null -> pausedAt = clock()
                        }
                        if (change.writes != seen.writes) look()
                        seen = change
                        continue
                    }
                    // Focus from before this sync has been answered by it. A write during it is looked at after it.
                    seen = signals.value
                    if (!seen.online) continue
                    val sendingAllowed = clock() >= sendingHeldUntil
                    // Only stay pull-only for server send-holds, explicit open-chapter peeks, or nudges with nothing waiting.
                    val wasExplicitFetch = explicitFetch
                    val mustSend = !wasExplicitFetch && sendingAllowed && (failed || waitingKind != null || hasUnsent())
                    val pullOnly = (fetchOnly && !mustSend) || !sendingAllowed
                    fetchOnly = false
                    explicitFetch = false
                    began++
                    val goesOn = try {
                        sync(pullOnly, wasExplicitFetch)
                    } finally {
                        attempts.update { it + 1 }
                        done.value = began
                    }
                    if (!goesOn) return
                    look()
                }
            } finally {
                ready = false
                done.value = Long.MAX_VALUE
            }
        }

        private fun soonest() = maxOf(clock(), heldUntil)

        /**
         * Whether the account allows sync again after the plan ended or the devices ran out. A device that
         * is not among the ones to sync waits for "Sync now" instead: the account says nothing new about it.
         * At most one read for each [SyncTimes.focusGap], and only on a return to the window.
         */
        private suspend fun reactivated(): Boolean {
            val reason = pause ?: return false
            if (reason == SyncPause.DEVICE) return false
            val now = clock()
            if (pauseCheckedAt?.let { now - it < times.focusGap } == true) return false
            pauseCheckedAt = now
            return try {
                client.reactivated()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log(name(failure))
                false
            }
        }

        /** Whether the service still wants to be left alone, or sent nothing. */
        fun mustWait() = refused || accounts.session.value !== session || lockerRefusal != null || clock().let { it < heldUntil || it < sendingHeldUntil }

        /** The first moment from [at] on that what changed here may be sent. */
        private fun sendable(at: Long) = maxOf(at, sendingHeldUntil)

        /** While the last sync failed, [changesDue] waits for [due] anyway, so the service's Retry-After needs no check here. */
        private fun readingDue() = sendable(maxOf(clock(), (ended ?: Long.MIN_VALUE / 2) + times.reading))

        private suspend fun hasUnsent(): Boolean {
            val noted = try {
                waiting() != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                looking.report(failure)
                return true
            }
            if (noted) return true
            return try {
                client.unsent()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                looking.report(failure)
                true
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
            waitingKind = change
            val at = when (change) {
                null -> { changesDue = null; return }
                LocalChange.CHAPTERS -> {
                    val now = clock()
                    val left = leftAt?.let { now - it <= times.pauseLate } == true
                    val paused = pausedAt?.let { now - it <= times.pauseLate } == true
                    leftAt = null
                    pausedAt = null
                    when {
                        left -> now
                        paused -> minOf(now + times.chapters, readingDue())
                        else -> now + times.chapters
                    }
                }
                LocalChange.EDIT -> clock() + times.edit
            }
            // From the first change on: one that follows does not put the sync off.
            changesDue = sendable(minOf(changesDue ?: at, at))
        }

        private suspend fun sync(pullOnly: Boolean, explicitFetch: Boolean = false): Boolean {
            val owed = unpublished
            unpublished = true
            var pushed = false
            if (!pullOnly) {
                changesDue = null
                waitingKind = null
                pausedAt = null
                leftAt = null
                shown.value = SyncStatus.Syncing
            }
            var report = SyncReport()
            var throttled: SyncRemoteException? = null
            var fetchedBeforePromote: SyncReport? = null
            val failure = try {
                val fetched = if (pullOnly) client.fetch() else null
                val promoteFetch = fetched != null && fetched.unsent && !explicitFetch && clock() >= sendingHeldUntil
                report = when {
                    fetched == null -> {
                        pushed = true
                        if (pullOnly) {
                            // Fallback when a fetch cannot run (before first sync or unanswered push).
                            changesDue = null
                            waitingKind = null
                            pausedAt = null
                            leftAt = null
                            shown.value = SyncStatus.Syncing
                        }
                        client.sync()
                    }
                    promoteFetch -> {
                        // Edits were found waiting in the outbox during fetch(): promote to a full push+pull when sending is not held.
                        fetchedBeforePromote = fetched
                        pushed = true
                        changesDue = null
                        waitingKind = null
                        pausedAt = null
                        leftAt = null
                        shown.value = SyncStatus.Syncing
                        val sent = client.sync()
                        mergeReports(fetched, sent)
                    }
                    else -> fetched
                }
                // Nothing moved, so this one left nothing to show.
                if (!client.takeLibraryWritten() && report.copy(unsent = false, completedPull = false) == SyncReport()) unpublished = owed
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (limit: SyncRemoteException) {
                if (limit.throttled) {
                    throttled = limit
                    val partial = limit.report ?: SyncReport(unsent = true)
                    report = fetchedBeforePromote?.let { mergeReports(it, partial) } ?: partial
                    if (!client.takeLibraryWritten() && report.copy(unsent = false, completedPull = false) == SyncReport()) unpublished = owed
                    null
                } else {
                    limit
                }
            } catch (failure: Exception) {
                failure
            }
            if (failure == null) {
                remember()
                passes.update { it + 1 }
            } else if (failure is SyncAccountException || (failure as? SyncRemoteException)?.failure?.let { it in HALTING } == true) {
                alive.value = null
            }
            if (failure is AccountChoiceRequiredException || failure is SyncAccountException) {
                // Found before anything is written. Only the user, or another session, can settle it.
                unpublished = owed
                syncing.report(failure)
                // No more syncs of this session: a Sync now from here on starts sync over (requestSync), even
                // one that comes as soon as the window shows the question, before these turns have wound down.
                turning = false
                ready = false
                shown.value = if (failure is AccountChoiceRequiredException) SyncStatus.ChoiceRequired(failure.switch)
                    else SyncStatus.Failed(SyncFailure(failure), null)
                return false
            }
            // A sync that failed can have stored answers before it did.
            if (unpublished) show()
            // reading-core already retried with a renewed token. A final SIGNED_OUT ends
            // this session, including periodic polls, manual syncs and the nudge socket.
            if (failure is SyncRemoteException &&
                (failure.failure == RemoteFailure.ACCOUNT_DELETING || failure.failure == RemoteFailure.SIGNED_OUT)) {
                refused = true
                syncing.report(failure)
                ready = false
                shown.value = SyncStatus.Failed(SyncFailure(failure), null)
                // Ending the session cancels this very call, which must not stop half way.
                withContext(NonCancellable) {
                    try {
                        if (failure.failure == RemoteFailure.SIGNED_OUT) accounts.disconnected(session)
                        else deleting(session)
                    } catch (failed: Exception) {
                        log(name(failed))
                    }
                }
                return false
            }
            settle(failure, throttled, pushed)
            if (failure == null) report.extensionRetryAtMillis?.let { deadline ->
                due = minOf(due, sendable(clock() + (deadline - wallClock()).coerceAtLeast(1000)))
            }
            shown.value = if (failure == null) {
                val nowWall = wallClock()
                val stillUnsent = hasUnsent()
                val anyUnsent = report.unsent || stillUnsent
                // Only advance "Last synced" when zero pending local edits remain (neither report.unsent nor outbox/changes).
                if (!anyUnsent) lastSyncedAt = nowWall
                val settledReport = if (anyUnsent && !report.unsent) report.copy(unsent = true) else report
                SyncStatus.Synced(
                    report = settledReport,
                    sendsInMillis = sendingHeldUntil.takeIf { it > clock() }?.let { it - clock() },
                    syncedAt = lastSyncedAt,
                    at = nowWall,
                )
            } else {
                SyncStatus.Failed(SyncFailure(failure), if (due == Long.MAX_VALUE) null else due - clock())
            }
            return true
        }

        private fun mergeReports(first: SyncReport, second: SyncReport) = second.copy(
            completedPull = first.completedPull || second.completedPull,
            pushed = first.pushed + second.pushed,
            pulled = first.pulled + second.pulled,
            rejected = first.rejected + second.rejected,
            fullResync = first.fullResync || second.fullResync,
            hiddenLock = second.hiddenLock ?: first.hiddenLock,
            fileRefusals = first.fileRefusals + second.fileRefusals,
            unsent = second.unsent,
        )

        /** After a sync that went through, this computer is registered: [live] names it. */
        private suspend fun remember() {
            val deviceId = try {
                client.deviceId().also { registering.report(null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // No nudge socket until the next sync reads it; the log says why, by name only.
                registering.report(failure)
                null
            }
            alive.value = deviceId?.let { id -> alive.value?.takeIf { it.session === session && it.deviceId == id } ?: LiveSync(session, id, client) }
        }

        private fun settle(failure: Exception?, throttled: SyncRemoteException?, pushed: Boolean) {
            val now = clock()
            ended = now
            failed = failure != null
            refused = false
            pause = (failure as? SyncRemoteException)?.takeIf { it.failure == RemoteFailure.QUOTA_EXCEEDED }?.pause
            heldUntil = Long.MIN_VALUE
            when {
                throttled != null -> {
                    val seconds = (throttled.retryAfterSeconds ?: 0L).coerceIn(MIN_THROTTLE_SECONDS, times.refused / 1000)
                    sendingHeldUntil = now + seconds * 1000
                    if (!loggedThrottle) {
                        log("${throttled.failure.name}, $seconds s")
                        loggedThrottle = true
                    }
                }
                else -> {
                    val clientHeld = client.sendingHeldFor()?.let { now + it }
                    sendingHeldUntil = when {
                        clientHeld != null -> clientHeld
                        pushed && failure == null -> {
                            loggedThrottle = false
                            Long.MIN_VALUE
                        }
                        // A pull-only fetch while sending is held keeps the existing hold window.
                        sendingHeldUntil > now -> sendingHeldUntil
                        else -> Long.MIN_VALUE
                    }
                }
            }
            syncing.report(failure)
            if (failure == null) {
                ready = true
                retryAfter = times.retry
                due = now + times.ordinary
                // What the service would not take yet goes as soon as it may.
                if (sendingHeldUntil > now) due = minOf(due, sendingHeldUntil)
                return
            }
            ready = false
            due = when ((failure as? SyncRemoteException)?.failure) {
                // Plan and quota limits need the user to free space, remove a device or upgrade, then select Sync now.
                RemoteFailure.QUOTA_EXCEEDED -> {
                    refused = true
                    Long.MAX_VALUE
                }
                RemoteFailure.INVALID, RemoteFailure.ACCOUNT_UNAVAILABLE, null -> {
                    // Null is no failure of the network or the service, which all come as a SyncRemoteException: the fault is here.
                    refused = true
                    now + times.refused
                }
                // The network or the service, or an account that is not provisioned yet, which takes the
                // service a moment after the first sign-in.
                else -> now + retryAfter.also { retryAfter = minOf(it * 2, times.ordinary) }
            }
            // The service knows better than the doubling when to come back, but not to stay away for good.
            (failure as? SyncRemoteException)?.retryAfterSeconds?.let { seconds ->
                heldUntil = now + minOf(seconds.coerceAtLeast(0), times.refused / 1000) * 1000
                due = maxOf(due, heldUntil)
            }
        }
    }

    private fun name(failure: Exception): String = (failure as? SyncRemoteException)?.failure?.name ?: failure.javaClass.simpleName

    private companion object {
        /** Seconds. Never hammer a throttled service immediately. */
        const val MIN_THROTTLE_SECONDS = 15L

        /** Refusals of the account or its plan limits: no nudge socket for it until a sync goes through again. */
        val HALTING = setOf(
            RemoteFailure.SIGNED_OUT,
            RemoteFailure.ACCOUNT_NOT_PROVISIONED,
            RemoteFailure.ACCOUNT_DELETING,
            RemoteFailure.ACCOUNT_UNAVAILABLE,
            RemoteFailure.QUOTA_EXCEEDED,
        )
    }
}
