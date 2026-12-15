package io.grimoire.desktop

import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncHttpRequest
import io.grimoire.reading.sync.SyncHttpResponse
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncTransport
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sync for one signed-in account: the library and its mirror, the engine, and the service over HTTP.
 *
 * It has an HTTP client of its own. The one that reaches novel sources carries their cookies and
 * headers, and none of those belong in a request to the sync service.
 */
internal class DesktopSyncClient(
    library: LocalLibrary,
    session: SyncSession,
    device: SyncDevice,
    /** False in offline mode: then nothing is sent, and no token is asked for. */
    private val online: () -> Boolean,
) : SyncClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
    private val transport = OkHttpSyncTransport(http)
    private val database = DesktopSyncDatabase(library)
    private val mirror = DesktopLibraryMirror()
    private val engine = SyncEngine(
        session.account, device, SqlSyncStore(database, mirror),
        HttpSyncRemote(
            session.endpoint,
            token = { whileOnline(); session.token() },
            transport = { whileOnline(); transport.send(it) },
        ),
    )
    private val preparing = Mutex()
    private var prepared = false

    private fun whileOnline() {
        if (!online()) throw IOException("Offline mode is on")
    }

    /**
     * Sends what changed here, then takes what changed elsewhere, as [SyncEngine.sync] does, with its
     * failures. The first call starts noting changes to the library, and asks again about the edits
     * the service refused in an earlier run: an update of the app or of the service may have
     * settled them.
     */
    override suspend fun sync(): SyncReport {
        preparing.withLock {
            if (!prepared) {
                // First, because it fails when the sync state here is another account's: then nothing changes.
                engine.retryRejected()
                database.transaction { mirror.install(it) }
                prepared = true
            }
        }
        return engine.sync()
    }

    override fun close() {
        http.dispatcher.cancelAll()
        // Its threads would keep the engine's process running for a minute after the app closes.
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/** What this computer tells the service about itself. Its name is left out: the user has not been asked. */
internal fun syncDevice(appVersion: String, osName: String = System.getProperty("os.name").orEmpty()) = SyncDevice(
    when {
        osName.startsWith("Windows", ignoreCase = true) -> SyncDevice.Platform.DESKTOP_WINDOWS
        osName.startsWith("Mac", ignoreCase = true) || osName.startsWith("Darwin", ignoreCase = true) -> SyncDevice.Platform.DESKTOP_MACOS
        else -> SyncDevice.Platform.DESKTOP_LINUX
    },
    appVersion,
)

/**
 * The sync service reached with OkHttp. This is Android's `OkHttpSyncTransport`
 * (Operation-Grimoire/grimoire `app/.../data/sync/OkHttpSyncTransport.kt`).
 *
 * It follows no redirect. The service sends none, and one would take the library, and the sign-in
 * with it, to an address nobody checked. A redirect is returned as the answer it is.
 */
internal class OkHttpSyncTransport(client: OkHttpClient) : SyncTransport {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
        // With no media type of its own, the body goes out under the header the request names.
        val body = request.body?.toByteArray(Charsets.UTF_8)?.toRequestBody(null)
        val call = client.newCall(
            Request.Builder().url(request.url)
                .apply { request.headers.forEach { (name, value) -> header(name, value) } }
                .method(request.method, body)
                .build(),
        )
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        // Nobody waits for the answer of a sync that was cancelled: it is not read.
                        if (!continuation.isActive) return
                        val answer = try {
                            SyncHttpResponse(it.code, read(it))
                        } catch (failure: Throwable) {
                            // Whatever went wrong, the sync hears of it. Left here, it would wait for ever.
                            if (continuation.isActive) continuation.resumeWithException(failure)
                            return
                        }
                        if (continuation.isActive) continuation.resume(answer)
                    }
                }
            })
        }
    }

    private fun read(response: Response): String {
        val body = response.body ?: return ""
        // More than any answer of the service's: this is something else, and not worth the memory.
        if (body.source().request(MAX_ANSWER + 1)) throw IOException("The answer is longer than $MAX_ANSWER bytes")
        return body.string()
    }

    private companion object {
        const val MAX_ANSWER = 16L * 1024 * 1024
    }
}
