package io.grimoire.desktop

import io.grimoire.reading.sync.BookFileTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.internal.closeQuietly
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** An [OkHttpClient] that sends a request once: no new connection after a fault, no `Retry-After` followed, no redirect. */
internal fun OkHttpClient.sendingOnce(): OkHttpClient = newBuilder()
    .followRedirects(false).followSslRedirects(false)
    .retryOnConnectionFailure(false)
    // A connection from before may have been closed by the other end without this side noticing: each request makes its own.
    .connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
    // The client follows a 503 that says `Retry-After: 0` by itself, below every application interceptor.
    .addNetworkInterceptor { chain -> chain.proceed(chain.request()).let { it.newBuilder().removeHeader("Retry-After").build() } }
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

    override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int =
        withContext(Dispatchers.IO) {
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
            client.newCall(request).execute().use { response ->
                response.body?.source()?.let { source -> runCatching { source.request(MAX_ANSWER) } }
                response.code
            }
        }

    override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T {
        val call: Call = client.newCall(Request.Builder().url(url).get().build())
        val response = withContext(Dispatchers.IO) { call.execute() }
        try {
            val length = response.body?.contentLength()?.takeIf { it >= 0 }
            val stream = response.body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0))
            return stream.use { read(response.code, length, it) }
        } finally {
            response.closeQuietly()
        }
    }

    private companion object {
        const val MAX_ANSWER = 64L * 1024
    }
}
