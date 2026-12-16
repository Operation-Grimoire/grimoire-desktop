package io.grimoire.desktop

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** The only projection of native account state sent to the webview. */
internal class CloudAccountRpc(private val auth: CloudAuthService, private val sync: DesktopSync) {
    val state = combine(auth.identity, sync.status) { identity, status ->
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
                status is SyncStatus.Synced -> "synced"
                status is SyncStatus.Failed -> "failed"
                choice != null -> "paused"
                else -> "waiting"
            })
            .put("syncError", failure?.reason?.name)
            .put("lastSyncedAt", (status as? SyncStatus.Synced)?.at)
            .put("rejected", (status as? SyncStatus.Synced)?.report?.rejected)
            .put("accountMismatch", choice?.let {
                JSONObject().put("id", it.id).put("novels", it.switch.novels).put("importedBooks", it.switch.importedBooks)
            })
    }

    suspend fun dispatch(method: String, params: JSONObject) {
        when (method) {
            "startCloudSignIn" -> auth.start()
            "cancelCloudSignIn" -> auth.cancel()
            // The account forgets this computer too, if the service answers within a few seconds:
            // the next sign-in registers it again under a new id.
            "signOutCloud" -> if (auth.current() != null) sync.signOutCleanup() else auth.forget()
            "syncCloudNow" -> sync.syncNow()
            "resolveCloudAccountSwitch" -> {
                val question = sync.status.value as? SyncStatus.ChoiceRequired ?: return
                if (params.optString("id") != question.id) return
                sync.choose(question.switch, AccountSwitchChoice.valueOf(params.getString("choice")))
            }
        }
    }

    companion object {
        val methods = setOf("startCloudSignIn", "cancelCloudSignIn", "signOutCloud", "syncCloudNow", "resolveCloudAccountSwitch")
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
