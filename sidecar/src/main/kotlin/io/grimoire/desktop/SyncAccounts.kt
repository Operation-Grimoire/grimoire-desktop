package io.grimoire.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/**
 * Who is signed in to sync on this computer. Sign-in implements this; until it exists every build
 * uses [NoSyncAccount], and sync makes no request and writes nothing to the library. Only a debug
 * build given a service on this computer uses [LocalSyncAccount], for testing.
 */
internal interface SyncAccounts {
    /** The signed-in account, or null. It changes when someone signs in or out, not when a token does. */
    val session: StateFlow<SyncSession?>
}

/** One signed-in account: where its sync service is, and what proves who is asking. */
internal interface SyncSession {
    /** A name for the account that never changes. The sync state in the library belongs to it. */
    val account: String

    /** The service's address: HTTPS, or plain HTTP to this computer itself. */
    val endpoint: String

    /**
     * The bearer token for the next request, renewed when it has to be, or null when the session is
     * over. Asked before each request and never stored or logged by sync. Throws [IOException] when
     * the token has to be renewed and the sign-in service gives no answer.
     */
    suspend fun token(): String?
}

/** Nobody is signed in, and nobody can be. */
internal object NoSyncAccount : SyncAccounts {
    override val session: StateFlow<SyncSession?> = MutableStateFlow(null)
}
