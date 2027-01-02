package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.NudgeConnector
import io.grimoire.reading.sync.NudgeTiming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    nudgeTiming: NudgeTiming = DesktopSyncNudges.NUDGE_TIMING,
    /** The Book Locker of a session. */
    lockers: BookLockers = httpBookLockers(networkEnabled::get),
) {
    private val device = syncDevice(appVersion)
    private val link = NudgeLink()
    private val database = DesktopSyncDatabase(library)
    val extensions = DesktopExtensionSync(library, model, accounts)
    suspend fun setExtensions(enabled: Boolean, answering: Boolean, promptId: String? = null) {
        extensions.switch(enabled, answering, promptId)
        if (enabled) scheduler.nudged()
    }

    /** Imported books' files in the Book Locker: uploaded after each sync, downloaded and deleted when asked. */
    val books: DesktopBookLocker = DesktopBookLocker(
        database, library, lockers,
        session = { accounts.session.value },
        unlocked = { model.state.value.hiddenShelvesUnlocked },
        online = { networkEnabled.get() && !model.state.value.offline },
        changed = { scheduler.nudged() },
        uploadAsked = { scheduler.uploadAsked() },
        published = { withContext(Dispatchers.IO) { model.publishSyncedLibrary() } },
    )

    suspend fun downloadAndRead(key: io.grimoire.reading.NovelKey, tap: ReaderModel.LockerTap = model.lockerTap()): Boolean {
        return if (key.sourceId != 0L) books.downloadSource(key) { valid -> model.openLockerBook(key, tap, valid) }
        else {
            val owner = accounts.session.value ?: return false
            books.download(key.url).also { done ->
                if (done) model.openLockerBook(key, tap) { accounts.session.value === owner && library.hasBookText(key) }
            }
        }
    }

    private val scheduler: SyncScheduler = SyncScheduler(
        accounts,
        connect = { session ->
            DesktopSyncClient(
                library, session, device, networkEnabled::get,
                books = books,
                open = { openChapter(model.state.value) },
                sourceName = model::resolveSourceName, extensions = extensions,
            )
        },
        online = model.state.map { !it.offline }.distinctUntilChanged(),
        writes = kotlinx.coroutines.flow.combine(library.writes, extensions.revision) { a, b -> a + b },
        waiting = { withContext(Dispatchers.IO) { library.localChange() } ?: LocalChange.EDIT.takeIf { extensions.actionable() } },
        publish = { withContext(Dispatchers.IO) { model.publishSyncedLibrary() } },
        deleting = { session -> leave(session) },
        times = times,
        unlinked = link.down,
    )

    private val nudgeHolder = connector?.let {
        DesktopSyncNudges.Holder(
            connector = it,
            online = networkEnabled::get,
            pull = scheduler::nudged,
            timing = nudgeTiming,
            link = link,
            fetch = scheduler::nudged,
        )
    }

    private val nudges = nudgeHolder?.let { holder ->
        DesktopSyncNudges(
            live = scheduler.live,
            online = model.state.map { !it.offline }.distinctUntilChanged(),
            present = presence.present,
            woken = presence.woken,
            link = link,
            onRetry = holder::retry,
            onNetworkReturned = holder::networkReturned,
            hold = holder::hold,
        )
    }

    val status: StateFlow<SyncStatus> get() = scheduler.status

    /** Whether fetching the latest place on chapter open can reach the service now. */
    val canFetch: Boolean get() = scheduler.canFetch && networkEnabled.get() && accounts.session.value != null

    /** Milliseconds since the last sync or fetch ended, or null before the first. */
    val sinceFetch: Long? get() = scheduler.sinceFetch

    /** Pulls what other devices changed until now and returns once published. */
    suspend fun latest(): Boolean = canFetch && scheduler.latest()

    /**
     * The chapter another device opened last in [key], when, and the stamp of its record; null when none is known,
     * when this computer opened the last one, or while signed out.
     */
    suspend fun openedElsewhere(key: io.grimoire.reading.NovelKey): OpenedElsewhere? {
        if (accounts.session.value == null) return null
        val novelId = DesktopLibraryMirror.syncNovelId(key) ?: return null
        return database.transaction { sql ->
            val here = sql.query("SELECT deviceId FROM sync_state WHERE id = 1") { it.text(0) }.firstOrNull()
            val resume = io.grimoire.reading.sync.SyncRecords(sql).resume(novelId) ?: return@transaction null
            if (resume.hlc.deviceId == here) return@transaction null
            val url = DesktopLibraryMirror.resolveResumeUrl(sql, key, resume) ?: return@transaction null
            OpenedElsewhere(url, sql.deviceTime(resume.hlc.wallMillis), io.grimoire.reading.sync.encodeHlc(resume.hlc))
        }
    }

    /** The stamp of the account's place in [key], whichever device made it; null when there is none or while signed out. */
    suspend fun accountPlace(key: io.grimoire.reading.NovelKey): String? {
        if (accounts.session.value == null) return null
        val novelId = DesktopLibraryMirror.syncNovelId(key) ?: return null
        return database.transaction { sql ->
            io.grimoire.reading.sync.SyncRecords(sql).resume(novelId)?.hlc?.let { io.grimoire.reading.sync.encodeHlc(it) }
        }
    }

    /** Another device's changes are not announced for now, and come with the next look a minute apart. */
    val liveUpdatesOff: Flow<Boolean> = link.off()

    init {
        model.extensions?.sync = extensions
        model.hiddenLock.anchor = { extensions.active?.engine?.monotonicAnchor }
        model.hiddenLock.onLibraryWritten = { withContext(Dispatchers.IO) { model.publishSyncedLibrary() } }
        library.syncAnchor = { extensions.active?.engine?.monotonicAnchor }
        library.sourceName = model::resolveSourceName
        // A PIN set or removed here goes at once.
        model.hiddenLock.requestSync = {
            extensions.active?.engine?.signalLibraryWork()
            scheduler.nudged()
        }
        model.syncHook = object : ReaderSyncHook {
            override suspend fun account() = currentAccount()
            override val canFetch: Boolean get() = this@DesktopSync.canFetch
            override val sinceFetch: Long? get() = this@DesktopSync.sinceFetch
            override suspend fun latest(): Boolean = this@DesktopSync.latest()
            override suspend fun openedElsewhere(key: io.grimoire.reading.NovelKey): OpenedElsewhere? =
                this@DesktopSync.openedElsewhere(key)
            override suspend fun accountPlace(key: io.grimoire.reading.NovelKey): String? =
                this@DesktopSync.accountPlace(key)
        }
    }

    /** Runs until it is cancelled. With nobody signed in it only waits. The nudge socket follows the session. */
    suspend fun run() = coroutineScope {
        // What the last run held back for a chapter that was open when the app stopped.
        releaseHeldPlaces(openChapter(model.state.value))
        // At the start and after every sync that went through, a nudged one too: the PIN here and the account's
        // lock are brought in line, and another device's newer lock locks the hidden shelves at once.
        launch {
            library.writes.collect {
                if (library.localChange() != null) extensions.active?.engine?.signalLibraryWork()
            }
        }
        launch {
            model.state.map { it.hiddenShelvesUnlocked to it.hiddenShelfPinConfigured }
                .distinctUntilChanged().collect {
                    books.touched()
                    extensions.changed(true)
                }
        }
        launch {
            var previous = accounts.session.value
            accounts.session.collect { next ->
                if (previous?.accountId != next?.accountId) model.accountChanged()
                if (previous !== next) {
                    books.reset()
                    if (next != null) books.downloads.wake()
                }
                previous = next
            }
        }
        launch { books.downloads.run() }
        launch {
            model.state.map { it.offline }.distinctUntilChanged().collect {
                if (it) books.downloads.stop(false) else books.downloads.wake()
            }
        }
        launch { scheduler.status.collect { if (it is SyncStatus.Failed) books.downloads.wake() } }
        launch { scheduler.synced.collect { reconcileHiddenLock() } }
        launch { scheduler.synced.collect { learnWriters() } }
        nudges?.let {
            launch { it.run() }
            launch { presence.run() }
            launch {
                var wasOnline: Boolean? = null
                model.state.map { !it.offline }.distinctUntilChanged().collect { isOnline ->
                    if (wasOnline == false && isOnline) it.networkReturned()
                    wasOnline = isOnline
                }
            }
        }
        scheduler.run()
    }

    /** The window has focus again: also someone is here, for the nudge socket. */
    fun focused() {
        presence.activity()
        nudges?.retry()
        scheduler.focused()
    }

    /** Someone used the window. Only the nudge socket cares: it closes after half an hour without, and one that is down is tried at once. */
    fun active() {
        presence.activity()
        nudges?.retry()
    }

    /** The computer is about to sleep: the nudge socket closes. */
    fun sleeping() = presence.sleeping()

    /** The computer woke: the nudge socket opens again, with a catch-up sync. */
    fun woke() {
        presence.woke()
        nudges?.networkReturned()
    }

    /** Connectivity returned (OS online event or offline mode turned off): wake sync and renew the nudge socket. */
    fun networkReturned() {
        if (!networkEnabled.get()) return
        presence.activity()
        nudges?.networkReturned()
        scheduler.networkReturned()
        books.downloads.wake()
    }

    /** A novel of the library was opened. See [SyncScheduler.opened]. */
    fun opened() = scheduler.opened()

    /** The reader has stood still a while. See [SyncScheduler.readingPaused]. */
    fun readingPaused() {
        presence.activity()
        nudges?.retry()
        scheduler.readingPaused()
    }

    /**
     * The reader left a chapter, and its place is saved. A place another device sent for it meanwhile is
     * taken now, unless reading went on here after it. What was read here goes out at once ([SyncScheduler.leftChapter]),
     * unless reading is not recorded.
     */
    suspend fun leftChapter() {
        releaseHeldPlaces(openChapter(model.state.value))
        if (model.state.value.historyRecording) scheduler.leftChapter()
    }

    private suspend fun releaseHeldPlaces(open: ChapterKey?) {
        var written = false
        SqlSyncStore(database).seedInChunks { sql, sync, _ ->
            written = DesktopLibraryMirror.releaseHeldPlaces(sql, sync, open)
            false
        }
        if (written) withContext(Dispatchers.IO) { model.publishSyncedLibrary() }
    }

    /**
     * The window closes or hides: what was read or changed last goes to the other devices now, if anything
     * waits. It takes [cap] milliseconds at most, and what did not go by then goes the next time. Incognito
     * and offline mode send nothing, and neither does a library nobody signed in to sync.
     */
    suspend fun finish(cap: Long = FINISH_MS) {
        releaseHeldPlaces(null)
        if (accounts.session.value == null || !networkEnabled.get() || !model.state.value.historyRecording) return
        withTimeoutOrNull(cap) { scheduler.flush() }
    }

    suspend fun transfer(action: suspend () -> Boolean): Boolean {
        val owner = accounts.current() ?: return false
        try {
            return action()
        } catch (failure: SyncRemoteException) {
            scheduler.refusedByLocker(owner, failure)
            return false
        }
    }

    /**
     * The user asked for a sync. While a choice is open, it asks again instead, with what the library
     * holds now: the counts the question shows may be out of date.
     */
    suspend fun syncNow() {
        books.invalidateStatus()
        scheduler.requestSync()
    }

    /** The account signed in now, or null. */
    suspend fun currentAccount(): String? = accounts.current()?.accountId

    /** How many times sync has found nobody signed in and settled down to wait. */
    internal val signedOutPasses: StateFlow<Long> get() = scheduler.signedOutPasses

    fun relockAccount() = model.accountChanged()

    /**
     * Signs out on this computer. The library stays, and stays known as this account's, so that another
     * account's sign-in asks before it takes it. What was not sent yet is sent if the same account
     * signs in again, because its first sync compares the whole library.
     *
     * With [unregisterBestEffort] the account forgets this computer, if the service can be reached.
     */
    suspend fun signOutCleanup(unregisterBestEffort: Boolean = true) = scheduler.paused {
        relockAccount()
        books.reset()
        val session = accounts.current()
        if (session != null && unregisterBestEffort && networkEnabled.get()) client(session) { unregister() }
        // Also with no session left, such as one the sign-in service ended: the user wants out of sync here.
        if (session != null) leave(session) else {
            database.transaction { LibraryAccount(it).leave() }
            model.refreshHistory()
        }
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
        relockAccount()
        books.reset()
        when (choice) {
            AccountSwitchChoice.REPLACE_LOCAL_LIBRARY -> replaceLocalLibrary(open.accountId)
            AccountSwitchChoice.MERGE_INTO_NEW_ACCOUNT -> {
                database.transaction { LibraryAccount(it).claim(open.accountId) }
                model.refreshHistory()
            }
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

    /**
     * The two apps numbered the chapters of a source EPUB differently. Where a sync brought such a number and only the app
     * that counted could say which chapter it is, the account is asked once which one each device has, and the next sync
     * reads those records again.
     */
    private suspend fun learnWriters() {
        val session = accounts.session.value ?: return
        suspend fun <T> ofAccount(block: (SyncSql) -> T): T? = database.transaction { sql ->
            if (LibraryAccount(sql).syncing() == session.accountId) block(sql) else null
        }
        val asked = ofAccount(NumberWriters::asked)?.ifEmpty { null } ?: return
        val listed = try {
            client(session) {
                buildMap<String, SyncDevice.Platform?> {
                    var next: String? = null
                    val pages = HashSet<String>()
                    do {
                        val page = listDevices(next)
                        page.devices.forEach { put(it.id, it.platform) }
                        next = page.nextToken
                    } while (next != null && pages.add(next))
                }
            }
        } catch (_: SyncRemoteException) {
            return // They stay in doubt until a later sync asks again.
        }
        ofAccount { sql ->
            NumberWriters.remember(sql, asked.associateWith { null } + listed)
            sql.query("SELECT source_id, novel_url FROM epub_numbers") { NovelKey(it.long(0)!!, it.text(1)!!) }
                .forEach { DesktopLibraryMirror.numbersToRead(sql, it) }
        } ?: return
        scheduler.nudged()
    }

    /** Forgets the sync state and then the session, so that nothing syncs in between. Call it with sync stopped. */
    private suspend fun leave(session: SyncSession) {
        relockAccount()
        books.reset()
        try {
            database.leaveAccount(session.accountId)
            model.refreshHistory()
        } finally {
            accounts.end(session.accountId)
        }
    }

    private suspend fun <T> client(session: SyncSession, request: suspend DesktopAccountClient.() -> T): T =
        CloudConnection(session, networkEnabled::get).use { connection ->
            DesktopAccountClient(connection, device) { database.transaction { LibraryAccount(it).deviceId(session.accountId) } }.request()
        }

    companion object {
        /** The longest a closing window waits for its last sync. */
        const val FINISH_MS = 4_000L
    }
}

/** Also used when Cognito ends the session during a sync request. */
internal suspend fun DesktopSyncDatabase.leaveAccount(accountId: String) = transaction { sql ->
    val owner = LibraryAccount(sql)
    // Another account's state is not this session's to forget.
    if (owner.syncing().let { it == null || it == accountId }) owner.leave()
}
