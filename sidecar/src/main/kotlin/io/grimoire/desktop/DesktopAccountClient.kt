package io.grimoire.desktop

import io.grimoire.reading.sync.AccountExport
import io.grimoire.reading.sync.AccountRemote
import io.grimoire.reading.sync.HttpAccountRemote
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncPause
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.SyncTransport
import io.grimoire.reading.sync.exportAccount
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The way to the sync service for one signed-in account, shared by sync and the account screen.
 *
 * It has an HTTP client of its own. The one that reaches novel sources carries their cookies and
 * headers, and none of those belong in a request to the sync service.
 */
internal class CloudConnection(
    session: SyncSession,
    /** False in offline mode: then nothing is sent, and no token is asked for. */
    private val online: () -> Boolean,
) : SyncTransport, AutoCloseable {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
    private val transport = OkHttpSyncTransport(http)

    /** The session, which renews no token in offline mode: that would be a request of its own. */
    val session: SyncSession = object : SyncSession by session {
        override suspend fun idToken(forceRefresh: Boolean): String? {
            whileOnline()
            return session.idToken(forceRefresh)
        }
    }

    private fun whileOnline() {
        if (!online()) throw IOException("Offline mode is on")
    }

    override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
        whileOnline()
        val hint = kotlinx.coroutines.currentCoroutineContext()[LockerResponse]
        return try {
            transport.send(request).also { reply ->
                hint?.received(reply.status, reply.headers.entries.firstOrNull { it.key.equals("Retry-After", true) }?.value)
            }
        } catch (failure: IOException) {
            hint?.failed(failure)
            throw failure
        }
    }

    override fun close() {
        http.dispatcher.cancelAll()
        // Its threads would keep the engine's process running for a minute after the app closes.
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/**
 * The signed-in account itself, for an account screen: what it holds, its devices, its deletion
 * ([AccountRemote]) and a copy of its data. A refused sign-in is renewed and asked again once, as
 * in sync, and a failure is a [SyncRemoteException].
 */
internal class DesktopAccountClient(
    connection: CloudConnection,
    private val device: SyncDevice,
    /** This computer's device id in the account, or null when it has not synced with it. */
    private val deviceId: suspend () -> String?,
) : AccountRemote by HttpAccountRemote(connection.session, connection) {
    private val sync = HttpSyncRemote(connection.session, connection)

    /** This computer among the account's devices, or null when it has not synced with it. */
    suspend fun thisDevice(): String? = deviceId()

    /**
     * Everything the account holds, read from the service and not from the library here.
     *
     * The service answers only a device it knows. A computer that does not sync yet is registered
     * for the export and removed after it.
     */
    suspend fun export(): AccountExport {
        val known = deviceId()
        val id = known ?: SyncIds.newDeviceId()
        sync.register(id, device)
        return try {
            exportAccount(sync, id)
        } finally {
            if (known == null) unregister(id)
        }
    }

    /** Takes this computer off the account's devices, if the service can be reached soon. */
    suspend fun unregister() {
        deviceId()?.let { unregister(it) }
    }

    /** Nothing depends on it: a device left behind only shows in the list until the user removes it. */
    private suspend fun unregister(id: String) = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(UNREGISTER_MS) { deleteDevice(id) }
        } catch (_: SyncRemoteException) {
        }
    }

    private companion object {
        const val UNREGISTER_MS = 5_000L
    }
}

/** What a failed sync or account request means to the user. It holds no words of the service's. */
internal data class SyncFailure(
    /** Null when the fault is on this computer. */
    val reason: RemoteFailure?,
    /** With [RemoteFailure.QUOTA_EXCEEDED]: `novels`, `chapter_states`, `categories`, `sources`, `devices`, `device_limit` or `book_storage`. */
    val quotaCode: String? = null,
    /** How long the service asked to be left alone. */
    val retryAfterSeconds: Long? = null,
    /**
     * Why a refusal that says the devices of the plan are used up pauses sync, as reading-core read it from the account.
     * Null for any other refusal, and for a limit of the plan itself.
     */
    val pause: SyncPause? = null,
) {
    constructor(failure: Exception) : this(
        (failure as? SyncRemoteException)?.failure,
        (failure as? SyncRemoteException)?.quotaCode,
        (failure as? SyncRemoteException)?.retryAfterSeconds,
        (failure as? SyncRemoteException)?.pause,
    )
}
