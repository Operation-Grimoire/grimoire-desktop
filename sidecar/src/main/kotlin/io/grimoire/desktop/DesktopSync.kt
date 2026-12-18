package io.grimoire.desktop

import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeTiming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sync for this install: the library, what the window shows of it, the app's offline mode and who is
 * signed in. It runs the [SyncScheduler], and does what an account screen asks for: signing out, the
 * choice when another account signs in, and the account itself. Each of those stops sync first.
 */
internal class DesktopSync(
    private val accounts: SyncAccounts,
    private val library: LocalLibrary,
    private val model: ReaderModel,
    private val networkEnabled: AtomicBoolean,
    appVersion: String,
    times: SyncTimes = SyncTimes(),
    /** Opens the Sync Nudge WebSocket. Null holds none: sync keeps to its own cadence. */
    connector: NudgeConnector? = null,
    /** Whether someone is at this computer, for the nudge socket. */
    private val presence: DesktopPresence = DesktopPresence(),
    nudgeTiming: NudgeTiming = NudgeTiming(),
    /** The Book Locker of a session. */
    lockers: BookLockers = httpBookLockers(networkEnabled::get),
) {
    private val device = syncDevice(appVersion)
    private val database = DesktopSyncDatabase(library)

    /** Imported books' files in the Book Locker: uploaded after each sync, downloaded and deleted when asked. */
    val books: DesktopBookLocker = DesktopBookLocker(
        database, library, lockers,
        session = { accounts.current() },
        changed = { scheduler.syncNow() },
        published = { withContext(Dispatchers.IO) { model.publishSyncedLibrary() } },
    )

    private val scheduler: SyncScheduler = SyncScheduler(
        accounts,
        connect = { session -> DesktopSyncClient(library, session, device, networkEnabled::get, books = books) },
        online = model.state.map { !it.offline }.distinctUntilChanged(),
        writes = library.writes,
        waiting = { withContext(Dispatchers.IO) { library.localChange() } },
        publish = { withContext(Dispatchers.IO) { model.publishSyncedLibrary() } },
        deleting = { session -> leave(session) },
        times = times,
    )

    private val nudges = connector?.let {
        DesktopSyncNudges(
            live = scheduler.live,
            online = model.state.map { !it.offline }.distinctUntilChanged(),
            present = presence.present,
            woken = presence.woken,
            hold = DesktopSyncNudges.holder(it, networkEnabled::get, scheduler::nudged, nudgeTiming),
        )
    }

    val status: StateFlow<SyncStatus> get() = scheduler.status

    init {
        // A PIN set or removed here goes at once.
        model.hiddenLock.requestSync = scheduler::syncNow
    }

    /** Runs until it is cancelled. With nobody signed in it only waits. The nudge socket follows the session. */
    suspend fun run() = coroutineScope {
        // At the start and after every sync that went through, a nudged one too: the PIN here and the account's
        // lock are brought in line, and another device's newer lock locks the hidden shelves at once.
        launch { scheduler.synced.collect { reconcileHiddenLock() } }
        nudges?.let {
            launch { it.run() }
            launch { presence.run() }
        }
        scheduler.run()
    }

    /** The window has focus again: also someone is here, for the nudge socket. */
    fun focused() {
        presence.activity()
        scheduler.focused()
    }

    /** Someone used the window. Only the nudge socket cares: it closes after half an hour without. */
    fun active() = presence.activity()

    /** The computer is about to sleep: the nudge socket closes. */
    fun sleeping() = presence.sleeping()

    /** The computer woke: the nudge socket opens again, with a catch-up sync. */
    fun woke() = presence.woke()

    /** A novel of the library was opened. See [SyncScheduler.opened]. */
    fun opened() = scheduler.opened()

    /** The reader has stood still a while. See [SyncScheduler.readingPaused]. */
    fun readingPaused() {
        presence.activity()
        scheduler.readingPaused()
    }

    /**
     * The user asked for a sync. While a choice is open, it asks again instead, with what the library
     * holds now: the counts the question shows may be out of date.
     */
    suspend fun syncNow() = scheduler.requestSync()

    /** The account signed in now, or null. */
    suspend fun currentAccount(): String? = accounts.current()?.accountId

    /** How many times sync has found nobody signed in and settled down to wait. */
    internal val signedOutPasses: StateFlow<Long> get() = scheduler.signedOutPasses

    /**
     * Signs out on this computer. The library stays, and stays known as this account's, so that another
     * account's sign-in asks before it takes it. What was not sent yet is sent if the same account
     * signs in again, because its first sync compares the whole library.
     *
     * With [unregisterBestEffort] the account forgets this computer, if the service can be reached.
     */
    suspend fun signOutCleanup(unregisterBestEffort: Boolean = true) = scheduler.paused {
        val session = accounts.current()
        if (session != null && unregisterBestEffort && networkEnabled.get()) client(session) { unregister() }
        // Also with no session left, such as one the sign-in service ended: the user wants out of sync here.
        if (session != null) leave(session) else database.transaction { LibraryAccount(it).leave() }
    }

    /**
     * What the user chose when [SyncStatus.ChoiceRequired] asked about [switch]. Sync starts after it.
     * Does nothing when the question is no longer open, such as when someone else signed in meanwhile,
     * or when the library changed since it was asked: the user agreed to what it said then. Sync asks
     * again afterwards, with what the library holds now.
     */
    suspend fun choose(switch: AccountSwitch, choice: AccountSwitchChoice) = scheduler.paused {
        val accountId = accounts.current()?.accountId
        val open = accountId?.let { id -> database.transaction { LibraryAccount(it).switchTo(id) } }
        if (open != switch) return@paused
        when (choice) {
            AccountSwitchChoice.REPLACE_LOCAL_LIBRARY -> replaceLocalLibrary(open.accountId)
            AccountSwitchChoice.MERGE_INTO_NEW_ACCOUNT -> database.transaction { LibraryAccount(it).claim(open.accountId) }
        }
    }

    /** Empties the library for the account, after everything that reads or writes it has stopped. The next sync fills it. */
    private suspend fun replaceLocalLibrary(accountId: String) = model.replaceLibrary {
        database.transaction { LibraryAccount(it).replaceLibrary(accountId) }
        library.forgetPositions()
        books.reset()
    }

    /**
     * Asks the signed-in account something: its summary, its devices, an export. Sync goes on meanwhile.
     * An account that turns out to be in deletion ends the session, as in sync.
     */
    suspend fun <T> account(request: suspend DesktopAccountClient.() -> T): T {
        val session = accounts.current() ?: throw SyncRemoteException(RemoteFailure.SIGNED_OUT, "Nobody is signed in")
        return try {
            client(session, request)
        } catch (failure: SyncRemoteException) {
            if (failure.failure == RemoteFailure.ACCOUNT_DELETING) scheduler.paused { leave(session) }
            throw failure
        }
    }

    /** Deletes the account and signs out. The library on this computer stays. */
    suspend fun deleteAccount() = scheduler.paused {
        val session = accounts.current() ?: throw SyncRemoteException(RemoteFailure.SIGNED_OUT, "Nobody is signed in")
        try {
            client(session) { deleteAccount() }
        } catch (failure: SyncRemoteException) {
            // It was asked for before.
            if (failure.failure != RemoteFailure.ACCOUNT_DELETING) throw failure
        }
        leave(session)
    }

    private suspend fun reconcileHiddenLock() {
        val relock = model.hiddenLock.reconcile()
        withContext(Dispatchers.IO) { model.hiddenPinSynced(relock) }
    }

    /** Forgets the sync state and then the session, so that nothing syncs in between. Call it with sync stopped. */
    private suspend fun leave(session: SyncSession) {
        books.reset()
        try {
            database.leaveAccount(session.accountId)
        } finally {
            accounts.end(session.accountId)
        }
    }

    private suspend fun <T> client(session: SyncSession, request: suspend DesktopAccountClient.() -> T): T =
        CloudConnection(session, networkEnabled::get).use { connection ->
            DesktopAccountClient(connection, device) { database.transaction { LibraryAccount(it).deviceId(session.accountId) } }.request()
        }
}

/** Also used when Cognito ends the session during a sync request. */
internal suspend fun DesktopSyncDatabase.leaveAccount(accountId: String) = transaction { sql ->
    val owner = LibraryAccount(sql)
    // Another account's state is not this session's to forget.
    if (owner.syncing().let { it == null || it == accountId }) owner.leave()
}
