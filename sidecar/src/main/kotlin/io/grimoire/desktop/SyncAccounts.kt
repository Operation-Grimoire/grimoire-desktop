package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncSessionProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Who is signed in to sync on this computer. [CloudAuthService] supplies the native session.
 * Only a debug build given a service on this computer uses [LocalSyncAccount], for testing.
 *
 * A [SyncSession] is reading-core's: the account's unchanging id, the service's address (HTTPS, or
 * plain HTTP to this computer itself) and `idToken`, which is asked before each request, and once
 * more with `forceRefresh` when the service refused the one it gave. Sync never stores or logs a
 * token. `idToken` gives null when the session is over, and throws [java.io.IOException] when the
 * token has to be renewed and the sign-in service gives no answer.
 */
internal interface SyncAccounts : SyncSessionProvider {
    /** The signed-in account, or null. It changes when someone signs in or out, not when a token does. */
    val session: StateFlow<SyncSession?>

    override suspend fun current(): SyncSession? = session.value

    /** A saved outbox can only follow the same service, including its authenticated cell discovery. */
    fun continuesEndpoint(current: SyncSession, previous: String): Boolean = current.endpoint == previous

    /**
     * The session of [accountId] is over: the user signed out, or the account is being deleted.
     * Sync has already let go of it. An implementation forgets what it stored of the session and sets
     * [session] to null, unless someone else has signed in since.
     */
    suspend fun end(accountId: String)

    /** A final service refusal belongs to this session, even if the next login uses the same account. */
    suspend fun disconnected(refused: SyncSession) {
        if (session.value === refused) end(refused.accountId)
    }

    /**
     * Asks where the signed-in account lives (`GET /v1/bootstrap`) when its session does not know yet, and
     * moves the session there. Sync calls it after each sync that went through. Never throws.
     */
    suspend fun locate() {}
}

/** Nobody is signed in, and nobody can be. */
internal object NoSyncAccount : SyncAccounts {
    override val session: StateFlow<SyncSession?> = MutableStateFlow(null)
    override suspend fun end(accountId: String) = Unit
}
