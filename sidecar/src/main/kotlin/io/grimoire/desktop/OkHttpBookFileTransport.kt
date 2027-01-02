package io.grimoire.desktop

import io.grimoire.reading.sync.BookFileTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody
import okhttp3.internal.closeQuietly
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.util.concurrent.TimeUnit

/** An [OkHttpClient] that sends a request once: no new connection after a fault, no `Retry-After` followed, no redirect. */
internal fun OkHttpClient.sendingOnce(): OkHttpClient = newBuilder()
    .followRedirects(false).followSslRedirects(false)
    .retryOnConnectionFailure(false)
    // A connection from before may have been closed by the other end without this side noticing: each request makes its own.
    .connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
    // The client follows a 503 that says `Retry-After: 0` by itself, below every application interceptor.
    .addNetworkInterceptor { chain ->
        val answer = chain.proceed(chain.request())
        if (answer.code == 503 && answer.header("Retry-After") == "0")
            answer.newBuilder().removeHeader("Retry-After").build() else answer
    }
    .build()

/**
 * Carries Book Locker files to and from their presigned addresses, one request on the wire for each call
 * ([BookFileTransport]): whoever asks has just checked that the file may go or come, and checks again before the next try.
 */
internal class OkHttpBookFileTransport(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS).build(),
) : BookFileTransport {
    private val client = client.sendingOnce()

    override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int {
        val type = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value?.toMediaTypeOrNull()
        val declared = headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }?.value?.trim()
        if (declared != null && declared != length.toString()) throw IOException("Content-Length $declared for a body of $length bytes")
        val payload = object : RequestBody() {
            override fun contentType() = type
            override fun contentLength() = length
            // The stream is read once: a request is never sent again with it.
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                body().use { input -> input.source().use { sink.writeAll(it) } }
            }
        }
        val request = Request.Builder().url(url).put(payload).apply {
            for ((name, value) in headers) {
                if (!name.equals("Content-Length", ignoreCase = true) && !name.equals("Content-Type", ignoreCase = true)) header(name, value)
            }
        }.build()
        // Cancelling the coroutine, as sign-out and shutdown do, stops the bytes on the wire.
        return client.newCall(request).await().use { response ->
            withContext(Dispatchers.IO) {
                response.body?.source()?.let { source -> runCatching { source.request(MAX_ANSWER) } }
                response.code
            }
        }
    }

    override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T {
        val hint = kotlinx.coroutines.currentCoroutineContext()[LockerResponse]
        val response = try {
            client.newCall(Request.Builder().url(url).get().build()).await()
        } catch (e: IOException) {
            hint?.failed(e)
            throw e
        }
        hint?.received(response.code, response.header("Retry-After"))
        try {
            val length = response.body?.contentLength()?.takeIf { it >= 0 }
            val stream = response.body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0))
            return stream.use { read(response.code, length, it) }
        } finally {
            response.closeQuietly()
        }
    }

    /** The answer to this call. Cancelling the waiting coroutine cancels the call, and a response that arrives too late is closed. */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, late, _ -> late.closeQuietly() }
            }
        })
    }

    private companion object {
        const val MAX_ANSWER = 64L * 1024
    }
}
