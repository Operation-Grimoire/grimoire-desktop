package io.grimoire.desktop

import io.grimoire.api.network.CloudflareException
import io.grimoire.api.network.SourceBrowserCookies
import io.grimoire.api.network.SourceCookieStore
import io.grimoire.api.network.SourceHttpNetworkInterceptors
import io.grimoire.api.network.SourceHttpPlatform
import io.grimoire.api.network.isSourceBrowserChallenge
import io.grimoire.sessions.BrowserSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.CookieJar
import okhttp3.Interceptor
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Source HTTP for the desktop host. Cookies live in [store], which the Tauri source browser fills
 * after a login or a Cloudflare check. Once a browser session was imported, requests use that
 * browser's user agent, because Cloudflare binds `cf_clearance` to it. A challenge page is never
 * handed to a source as content: it fails with [CloudflareException] and is reported to [challenges].
 */
class DesktopHttpPlatform(
    private val networkEnabled: AtomicBoolean,
    val store: DesktopCookieStore,
    val challenges: BrowserChallenges = BrowserChallenges(),
) : SourceHttpPlatform, SourceHttpNetworkInterceptors, SourceBrowserCookies {
    private val session = BrowserSession(store)

    override val cookieJar: CookieJar = session.cookieJar
    override val cookies: SourceCookieStore = store
    override val networkInterceptors: List<Interceptor> = listOf(session.networkInterceptor)
    override val userAgent: String get() = store.browserUserAgent ?: DEFAULT_USER_AGENT

    override val interceptors = listOf(
        Interceptor { chain ->
            if (!networkEnabled.get()) throw IOException("Offline mode is enabled")
            chain.proceed(chain.request())
        },
        // A source may set its own user agent; a clearance cookie only works with the browser's.
        Interceptor { chain ->
            val request = chain.request()
            val browser = store.browserUserAgent
            if (browser == null || request.header("User-Agent") == browser || !store.has(request.url, CLEARANCE_COOKIE)) {
                chain.proceed(request)
            } else {
                chain.proceed(request.newBuilder().header("User-Agent", browser).build())
            }
        },
        Interceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            if (!response.isSourceBrowserChallenge()) return@Interceptor response
            response.close()
            val url = request.url.toString()
            challenges.detected(url)
            throw BrowserCheckRequired(url)
        },
    )

    companion object {
        const val DEFAULT_USER_AGENT = "Grimoire-Desktop/0.1 (+https://github.com/Operation-Grimoire/grimoire)"
        private const val CLEARANCE_COOKIE = "cf_clearance"
    }
}

/** A site answered with a browser check (Cloudflare) that only the source browser can pass. */
class BrowserCheckRequired(url: String) : CloudflareException(
    url,
    "${siteOf(url) ?: "This site"} is asking for a browser check (Cloudflare), so Grimoire could not load it.",
)

/** The latest browser check a source request hit, shown as "Verify in browser" until it is solved or dismissed. */
data class BrowserChallenge(
    val url: String,
    val site: String,
    /** True when the failed action can be repeated with [BrowserChallenges.retry]. */
    val retryable: Boolean,
    /** The error the failed action reported, so the UI can show the challenge in its place. */
    val error: String? = null,
)

class BrowserChallenges {
    private val lock = Any()
    private val mutable = MutableStateFlow<BrowserChallenge?>(null)
    private var retryAction: (() -> Boolean)? = null

    val state: StateFlow<BrowserChallenge?> = mutable.asStateFlow()

    /** Called by the HTTP stack for every challenged request. */
    fun detected(url: String) = synchronized(lock) {
        val site = siteOf(url) ?: return
        val current = mutable.value
        // Keep a failure the user can retry (a background refresh must not replace it) and an
        // existing notice for the same site.
        if (current != null && (current.retryable || current.site == site)) return
        retryAction = null
        mutable.value = BrowserChallenge(url, site, retryable = false)
    }

    /**
     * Records [retry] when [failure] was caused by a browser check, so the action can run again
     * once the user verified in the source browser. Returns whether it was a browser check.
     */
    fun failed(failure: Throwable, retry: () -> Boolean): Boolean {
        val check = generateSequence(failure) { it.cause }.take(8).filterIsInstance<CloudflareException>().firstOrNull()
            ?: return false
        val site = siteOf(check.url) ?: return true
        synchronized(lock) {
            retryAction = retry
            mutable.value = BrowserChallenge(check.url, site, retryable = true, error = failure.message ?: failure.javaClass.simpleName)
        }
        return true
    }

    /**
     * Clears the challenge and repeats the failed action, when there is one. When the action cannot
     * start yet (the app is still busy), the challenge stays so the user can retry again.
     */
    fun retry(): Boolean {
        val (action, challenge) = synchronized(lock) {
            val pending = retryAction to mutable.value
            retryAction = null
            mutable.value = null
            pending
        }
        if (action == null) return false
        if (action()) return true
        synchronized(lock) {
            if (mutable.value == null) {
                retryAction = action
                mutable.value = challenge
            }
        }
        return false
    }

    fun dismiss() = synchronized(lock) {
        retryAction = null
        mutable.value = null
    }
}
