package io.grimoire.desktop

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal class SourceOffline : IOException("Offline mode is enabled")

// Most source calls execute synchronously on the calling coroutine. Keep the
// response available to the extension (it may try another mirror). Only a
// failed download consumes the retry hint, even across dispatcher switches.
internal class DownloadResponse {
    var failure: SourceHttpFailure? = null

    companion object {
        private val current = ThreadLocal<DownloadResponse>()

        fun answered(status: Int, retryAfter: String?) {
            current.get()?.failure = if (status == 408 || status == 429 || status in 500..599)
                SourceHttpFailure(status, retryAfter) else null
        }

        suspend fun <T> track(fetch: suspend () -> T): T {
            val response = DownloadResponse()
            return withContext(current.asContextElement(response)) {
                try {
                    fetch()
                } catch (failure: Exception) {
                    if (failure !is kotlinx.coroutines.CancellationException && browserCheckOf(failure) == null) {
                        response.failure?.let { throw it.initCause(failure) }
                    }
                    throw failure
                }
            }
        }
    }
}

internal class SourceHttpFailure(val status: Int, retryAfter: String?) : IOException("HTTP $status") {
    val delayMillis = retryAfter?.trim()?.let { header ->
        header.toLongOrNull()?.coerceIn(0, Long.MAX_VALUE / 1000)?.times(1000)
            ?: runCatching {
                ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis()
            }.getOrNull()
    }?.coerceIn(0L, 15 * 60_000L) ?: 0L
}

internal fun Throwable.causes() = generateSequence(this) { it.cause }.take(8)

internal fun sourceCategory(failure: Throwable): String = networkCategory(failure) ?: "source_unavailable"

internal fun networkCategory(failure: Throwable): String? = when {
    browserCheckOf(failure) != null -> "browser_check"
    failure.causes().any { it is UnknownHostException || it is java.net.NoRouteToHostException || it is SourceOffline } -> "offline"
    failure.causes().any { it is InterruptedIOException || it is TimeoutCancellationException || it is java.util.concurrent.TimeoutException } -> "timeout"
    failure.causes().any { it is SourceHttpFailure } -> "source_unavailable"
    failure.causes().any { it is java.net.SocketException || it is javax.net.ssl.SSLException || it is java.io.EOFException } -> "connection"
    else -> null
}

internal fun sourceDiagnostic(failure: Throwable, host: String?): String {
    val types = failure.causes().joinToString(" <- ") { it.javaClass.simpleName }
    return "Source request failed ($types)" + if (host == null) "" else " host=$host"
}

internal fun logSourceFailure(failure: Throwable, host: String? = null) =
    System.getLogger("Source").log(System.Logger.Level.WARNING, sourceDiagnostic(failure, host))
