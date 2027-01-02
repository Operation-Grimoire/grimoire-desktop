package io.grimoire.desktop

import io.grimoire.reading.sync.RemoteFailure
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** The only projection of native account state sent to the webview. */
internal class CloudAccountRpc(
    /** Null for [LocalSyncAccount]: no sign-in, and [identity] names the service on this computer. */
    private val auth: CloudAuthService?,
    private val sync: DesktopSync,
    /** Goes up with every write to the library: an import can add a book whose file the Book Locker takes. */
    libraryWrites: Flow<Long> = flowOf(0L),
    identity: Flow<CloudIdentity> = auth?.identity ?: flowOf(CloudIdentity()),
) {
    val state = combine(identity, sync.status, sync.books.version, combine(libraryWrites, sync.extensions.revision, ::Pair), sync.liveUpdatesOff) { identity, status, _, _, liveOff ->
        val failure = (status as? SyncStatus.Failed)?.failure
        val signedIn = identity.email != null
        val choice = (status as? SyncStatus.ChoiceRequired)?.takeIf { signedIn }
        JSONObject()
            .put("email", identity.email)
            .put("name", identity.name)
            .put("loading", identity.loading)
            .put("signingIn", identity.signingIn)
            .put("error", identity.error)
            .put("syncStatus", when {
                // Also when sign-out could not remove the session from the secret store: nothing syncs.
                !signedIn || status is SyncStatus.Off -> "off"
                status is SyncStatus.Syncing -> "syncing"
                status is SyncStatus.Synced -> if (status.report.unsent && status.sendsInMillis == null) "waiting" else "synced"
                status is SyncStatus.Failed -> "failed"
                choice != null -> "paused"
                else -> "waiting"
            })
            .put("syncError", failure?.reason?.name)
            .put("syncQuotaCode", failure?.quotaCode?.trim()?.ifEmpty { null })
            // Why sync is paused: the plan ended, this device is not one that syncs, or the service did not say.
            .put("syncPause", failure?.takeIf { it.reason == RemoteFailure.QUOTA_EXCEEDED }?.pause?.name)
            // The service asked for a wait: when what changed here goes, or with syncHeldAll the whole sync is tried again.
            .also { json -> heldUntil(status)?.let { json.put("syncHeldUntil", it.until).put("syncHeldAll", it.all) } }
            .put("liveUpdatesOff", signedIn && liveOff)
            .put("lastSyncedAt", (status as? SyncStatus.Synced)?.syncedAt)
            .put("rejected", (status as? SyncStatus.Synced)?.report?.rejected)
            .put("accountMismatch", choice?.let {
                JSONObject().put("id", it.id).put("novels", it.switch.novels).put("importedBooks", it.switch.importedBooks)
                    .put("localExtensions", it.switch.localExtensions)
            })
            .put("bookLocker", bookLocker(signedIn && choice == null))
            .also { if (signedIn && choice == null) sync.extensions.accountJson(it) }
    }

    /** The next look at the service starts with the same wait, so it stays known while that sync runs. */
    @Volatile private var held: Held? = null

    /** [all] when nothing comes from other devices either, and not only sending waits. */
    private class Held(val until: Long, val all: Boolean)

    private fun heldUntil(status: SyncStatus): Held? = when (status) {
        is SyncStatus.Synced -> status.sendsInMillis?.let { Held(status.at + it, all = false) }
        is SyncStatus.Failed -> status.retryInMillis?.takeIf { status.failure.retryAfterSeconds != null }?.let { Held(status.at + it, all = true) }
        is SyncStatus.Syncing -> held?.takeIf { it.until > System.currentTimeMillis() }
        else -> null
    }.also { held = it }

    /** The account's Book Locker and each imported book's file. Only while someone is signed in. */
    private suspend fun bookLocker(signedIn: Boolean): JSONObject? {
        if (!signedIn) return null
        val account = sync.currentAccount() ?: return null
        val views = runCatching { sync.books.views(account) }.getOrElse { return null }
        val lockerStatus = sync.books.status.value?.takeIf { it.account == account }
        return bookLockerJson(lockerStatus?.status, views, lockerStatus?.trial == true)
            .put("autoDownloadBookLocker", sync.books.downloads.enabled)
            .put("autoDownloadLowSpace", sync.books.lowSpace())
            .put("autoUploadSourceBooks", sync.books.automatic)
            .put("sourceBookFiles", sync.books.sourceEnabled())
    }

    /** Runs a Book Locker request for one book: a download can take minutes, so these never wait behind each other. */
    suspend fun book(method: String, params: JSONObject, tap: ReaderModel.LockerTap? = null): Boolean {
        val url = params.getString("novelUrl")
        val source = params.optLong("sourceId", 0L)
        return sync.transfer {
            when (method) {
                "bookLockerDownload" -> if (params.optBoolean("open")) {
                    sync.downloadAndRead(io.grimoire.reading.NovelKey(source, url), requireNotNull(tap))
                } else sync.books.download(url, source)
                "bookLockerDelete" -> sync.books.deleteFromCloud(url, source, params.optString("expectedSha256").ifEmpty { null })
                "bookLockerUploadAgain" -> {
                    sync.books.uploadAgain(url, source)
                    true
                }
                else -> false
            }
        }
    }

    suspend fun dispatch(method: String, params: JSONObject) {
        when (method) {
            "answerExtensionSyncUpgrade", "setSyncExtensionsEnabled" ->
                sync.setExtensions(params.getBoolean("enabled"), method == "answerExtensionSyncUpgrade",
                    if (method == "answerExtensionSyncUpgrade") params.getString("promptId") else null)
            "setAutoDownloadBookLocker" -> sync.books.downloads.enabled = params.getBoolean("enabled")
            "setAutoUploadSourceBooks" -> sync.books.automatic(params.getBoolean("enabled"))
            "startCloudSignIn" -> auth?.start()
            "cancelCloudSignIn" -> auth?.cancel()
            // The account forgets this computer too, if the service answers within a few seconds:
            // the next sign-in registers it again under a new id.
            "signOutCloud" -> if (auth == null || auth.current() != null) sync.signOutCleanup() else {
                sync.relockAccount()
                auth.forget()
            }
            "syncCloudNow" -> sync.syncNow()
            "resolveCloudAccountSwitch" -> {
                val question = sync.status.value as? SyncStatus.ChoiceRequired ?: return
                if (params.optString("id") != question.id) return
                sync.choose(question.switch, AccountSwitchChoice.valueOf(params.getString("choice")))
            }
        }
    }

    companion object {
        val methods = setOf("setAutoDownloadBookLocker", "setAutoUploadSourceBooks", "answerExtensionSyncUpgrade", "setSyncExtensionsEnabled", "startCloudSignIn", "cancelCloudSignIn", "signOutCloud", "syncCloudNow", "resolveCloudAccountSwitch")
        val bookMethods = setOf("bookLockerDownload", "bookLockerDelete", "bookLockerUploadAgain")
    }
}

/**
 * Runs account requests one at a time, in the order they came. One can wait long, for a keyring that
 * asks to be unlocked or a slow service, so only a few can wait behind it: any more are refused as
 * busy. A Sync now that is already waiting stands for the next ones too.
 */
internal class CloudCommands(capacity: Int = 8) {
    enum class Submitted { QUEUED, MERGED, BUSY }

    private val queue = Channel<suspend () -> Unit>(capacity)
    private val syncWaiting = AtomicBoolean(false)

    fun submit(method: String, command: suspend () -> Unit): Submitted {
        val merges = method == "syncCloudNow"
        if (merges && !syncWaiting.compareAndSet(false, true)) return Submitted.MERGED
        val queued = queue.trySend {
            if (merges) syncWaiting.set(false)
            command()
        }.isSuccess
        if (!queued && merges) syncWaiting.set(false)
        return if (queued) Submitted.QUEUED else Submitted.BUSY
    }

    /** Runs the requests until it is cancelled. */
    suspend fun run() {
        for (command in queue) command()
    }
}

/** What the window shows for [LocalSyncAccount]: the service's address while it syncs, signed out after Sign out. */
internal fun localSyncIdentity(accounts: SyncAccounts): Flow<CloudIdentity> =
    accounts.session.map { session -> session?.let { CloudIdentity(email = it.endpoint, name = "Local sync") } ?: CloudIdentity() }
