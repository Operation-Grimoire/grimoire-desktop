package io.grimoire.desktop

import kotlinx.coroutines.flow.combine
import org.json.JSONObject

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
                !signedIn -> "off"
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
            "signOutCloud" -> if (auth.current() != null) sync.signOutCleanup(unregisterBestEffort = false)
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
