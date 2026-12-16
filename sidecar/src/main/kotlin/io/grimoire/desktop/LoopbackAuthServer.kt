package io.grimoire.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Where the browser comes back to after signing in or out: a web server on this computer only, for
 * one request. It knows nothing about the sign-in service, and logs nothing of what it is sent.
 */
internal object LoopbackAuthServer {
    const val SIGN_OUT_PORT = 47315
    const val SIGNED_OUT_PAGE = "https://grimoireapp.org/signed-out"

    /** Listens on a free port until the callback was awaited or closed. */
    fun signIn(): SignInListener = SignInListener()

    /**
     * Listens for the browser to come back from signing out. When [port] cannot be had there is no
     * listener, and [SignOutRedirect.logoutUri] is [fallback], so that signing out never fails on it and
     * never sends the browser to another program. The port is free again after the visit, or after [timeout].
     */
    fun signOut(port: Int = SIGN_OUT_PORT, fallback: String = SIGNED_OUT_PAGE, timeout: Duration = 2.minutes): SignOutRedirect =
        try {
            SignOutRedirect.listening(port, timeout)
        } catch (_: IOException) {
            SignOutRedirect.elsewhere(fallback)
        }
}

/** What the sign-in page answered. The text form has no values: the code and the state are secrets. */
internal sealed interface SignInCallback {
    class Authorized(val code: String, val state: String) : SignInCallback {
        override fun toString() = "Authorized"
    }

    /** [error] is OAuth's code, such as `access_denied`. Both texts come from a URL anyone could have opened. */
    class Refused(val error: String, val description: String?) : SignInCallback {
        override fun toString() = "Refused"
    }
}

/** Waits for one sign-in callback at [redirectUri]. */
internal class SignInListener : Closeable {
    private val result = CompletableDeferred<SignInCallback>()
    private val taken = AtomicBoolean(false)
    @Volatile private var expectedState: String? = null
    private val server = LoopbackServer(0, "/callback", ::answer) { result.complete(it) }

    val redirectUri: String = server.uri

    /**
     * Ignores callbacks without this state, errors too, so that another page cannot end the wait. OAuth has
     * the service send the state back with both. Call it before opening the browser. The caller still has
     * to check the state it gets.
     */
    fun expect(state: String) {
        expectedState = state
    }

    /** The callback, or null when none came within [timeout]. The port is free again when this returns or is cancelled. */
    suspend fun await(timeout: Duration = 5.minutes): SignInCallback? = use { withTimeoutOrNull(timeout) { result.await() } }

    override fun close() = server.close()

    private fun answer(rawQuery: String?): Pair<Page, SignInCallback?> {
        val callback = parse(rawQuery)
        return when {
            callback == null || !taken.compareAndSet(false, true) -> Page.NOT_EXPECTED to null
            callback is SignInCallback.Authorized -> Page.SIGNED_IN to callback
            else -> Page.NOT_SIGNED_IN to callback
        }
    }

    private fun parse(rawQuery: String?): SignInCallback? {
        val query = parseQuery(rawQuery) ?: return null
        val state = query["state"]
        val expected = expectedState
        if (expected == null || state != expected) return null
        val error = query["error"]
        if (!error.isNullOrBlank()) return SignInCallback.Refused(error, query["error_description"])
        val code = query["code"]
        if (code.isNullOrBlank() || state.isNullOrBlank()) return null
        return SignInCallback.Authorized(code, state)
    }
}

/** Where to send the browser after signing out. Closing it early is allowed and not needed. */
internal class SignOutRedirect private constructor(
    val logoutUri: String,
    private val server: LoopbackServer<Unit>?,
) : Closeable {
    /** False when the browser goes to the fallback page instead of here. */
    val isLoopback: Boolean get() = server != null

    override fun close() {
        server?.close()
    }

    companion object {
        @Throws(IOException::class)
        fun listening(port: Int, timeout: Duration): SignOutRedirect {
            val server = LoopbackServer(port, "/signed-out", { Page.SIGNED_OUT to Unit }, { close() })
            server.closeAfter(timeout)
            return SignOutRedirect(server.uri, server)
        }

        fun elsewhere(uri: String) = SignOutRedirect(uri, null)
    }
}

/**
 * Serves GET requests for [path] on 127.0.0.1. [answer] gives the page for a query and, when the
 * request is the awaited one, a value that goes to [done] once the browser has its page.
 */
private class LoopbackServer<T : Any>(
    port: Int,
    private val path: String,
    private val answer: (rawQuery: String?) -> Pair<Page, T?>,
    private val done: LoopbackServer<T>.(T) -> Unit,
) : Closeable {
    // A connection that never finishes its request keeps its thread, so there are some to spare for the browser's,
    // and the timeout has its own.
    private val threads = Executors.newFixedThreadPool(16, ::thread)
    private val timer = ScheduledThreadPoolExecutor(1, ::thread)
    private val closed = AtomicBoolean(false)
    private val server: HttpServer = try {
        HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 0)
    } catch (failure: IOException) {
        threads.shutdownNow()
        throw failure
    }

    val uri = "http://127.0.0.1:${server.address.port}$path"

    init {
        server.executor = threads
        server.createContext("/", ::handle)
        server.start()
    }

    fun closeAfter(timeout: Duration) {
        timer.schedule(::close, timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        server.stop(0)
        threads.shutdownNow()
        timer.shutdownNow()
    }

    private fun thread(task: Runnable) = Thread(task, "loopback-auth").apply { isDaemon = true }

    private fun handle(exchange: HttpExchange) {
        var value: T? = null
        try {
            exchange.use {
                val page = when {
                    exchange.requestURI.rawAuthority != null || exchange.requestHeaders["Host"] != listOf("127.0.0.1:${server.address.port}") -> Page.NOT_EXPECTED
                    exchange.requestURI.rawPath != path -> Page.NOT_FOUND
                    exchange.requestMethod != "GET" -> Page.NOT_ALLOWED
                    else -> answer(exchange.requestURI.rawQuery).also { value = it.second }.first
                }
                exchange.send(page)
            }
        } finally {
            // Also when the browser left before it had the page: its request arrived.
            value?.let { done(it) }
        }
    }

    private fun HttpExchange.send(page: Page) {
        responseHeaders.apply {
            set("Content-Type", "text/html; charset=utf-8")
            set("Cache-Control", "no-store")
            set("Content-Security-Policy", Page.POLICY)
            set("Referrer-Policy", "no-referrer")
            set("X-Content-Type-Options", "nosniff")
            set("Connection", "close")
            if (page == Page.NOT_ALLOWED) set("Allow", "GET")
        }
        if (requestMethod == "HEAD") return sendResponseHeaders(page.status, -1)
        val body = page.html.toByteArray()
        sendResponseHeaders(page.status, body.size.toLong())
        responseBody.write(body)
    }
}

private const val STYLE =
    ":root{color-scheme:light dark}body{display:grid;place-items:center;min-height:90vh;font:1.1rem system-ui,sans-serif}"

/** The pages are fixed: nothing from a request is ever shown. */
private enum class Page(val status: Int, message: String) {
    SIGNED_IN(200, "Signed in to Grimoire — you can close this tab"),
    NOT_SIGNED_IN(200, "Grimoire was not signed in — you can close this tab and try again"),
    SIGNED_OUT(200, "Signed out of Grimoire — you can close this tab"),
    NOT_EXPECTED(400, "Grimoire did not expect this request"),
    NOT_FOUND(404, "There is nothing here"),
    NOT_ALLOWED(405, "Only GET works here");

    val html = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\"><title>Grimoire</title>" +
        "<style>$STYLE</style><p>$message</p></html>"

    companion object {
        val POLICY = "default-src 'none'; style-src 'sha256-" +
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(STYLE.toByteArray())) +
            "'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
    }
}

/** Null for a query that has a name twice, which OAuth forbids. The server itself refuses a malformed escape. */
private fun parseQuery(raw: String?): Map<String, String>? {
    val values = HashMap<String, String>()
    for (part in raw.orEmpty().split('&')) {
        if (part.isEmpty()) continue
        val name = URLDecoder.decode(part.substringBefore('='), Charsets.UTF_8)
        if (values.put(name, URLDecoder.decode(part.substringAfter('=', ""), Charsets.UTF_8)) != null) return null
    }
    return values
}
