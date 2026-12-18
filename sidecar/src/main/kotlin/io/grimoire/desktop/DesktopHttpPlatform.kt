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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
    override val userAgent: String get() = store.browserUserAgent ?: DEFAULT_USER_AGENT

    /**
     * Network interceptors see every hop of a redirect, so a mirror that forwards to another domain
     * gets that domain's cookies and, when it holds a clearance, the browser's user agent. An
     * application interceptor sees only the first address, whose site may hold no clearance at all.
     */
    override val networkInterceptors: List<Interceptor> = listOf(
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
        session.networkInterceptor,
    )

    override val interceptors = listOf(
        Interceptor { chain ->
            if (!networkEnabled.get()) throw IOException("Offline mode is enabled")
            chain.proceed(chain.request())
        },
        Interceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            // After redirects this is the address that actually answered, often another mirror.
            val answered = response.request.url.toString()
            val asked = request.url.toString()
            // Every answer updates the memory, so an address that stopped redirecting is its own again.
            challenges.answered(asked, answered)
            if (!response.isSourceBrowserChallenge()) return@Interceptor response
            response.close()
            // The browser check belongs to the host that showed it, so the source browser opens that
            // host and saves its cookies, not those of the address the source asked for.
            challenges.detected(answered)
            throw BrowserCheckRequired(answered)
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

    /** Recent redirects (first address to final one), newest last, so a source's own challenge report can be placed. */
    private val redirects = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_REDIRECTS
    }

    /** Called by the HTTP stack when a request to [from] was answered by [to], after any redirects. */
    fun answered(from: String, to: String) = synchronized(lock) {
        when {
            from == to -> redirects.remove(from)
            from.length <= MAX_URL && to.length <= MAX_URL -> redirects[from] = to
            else -> redirects.remove(from)
        }
    }

    /**
     * The address that showed the browser check. A source that spots a check in a page itself reports
     * the address it asked for; when the HTTP stack saw that address redirect, the check is on the
     * redirect's target (another mirror or a gateway), and that is the site the browser must verify.
     */
    internal fun challengedUrl(url: String): String {
        // The source may report the address as it wrote it; the HTTP stack records OkHttp's spelling.
        val key = url.trim().toHttpUrlOrNull()?.toString() ?: url
        return synchronized(lock) { redirects[key] ?: url }
    }

    /**
     * The sites requests to [site] (or a subdomain) were recently redirected to, newest first: the mirror a source
     * actually reads from. Never [site] itself, and never a sign-in provider (see [isIdentityProviderSite]), so the
     * source browser does not take such a site's cookies for the source's own.
     */
    fun redirectedSites(site: String): List<String> {
        val pairs = synchronized(lock) { redirects.entries.map { it.key to it.value } }
        return pairs.asReversed()
            .filter { (from, _) -> siteOf(from) == site }
            .mapNotNull { (_, to) -> siteOf(to) }
            .filter { it != site && !isIdentityProviderSite(it) }
            .distinct()
    }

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
        // The HTTP stack's own report already names the address that answered.
        val url = if (check is BrowserCheckRequired) check.url else challengedUrl(check.url)
        val site = siteOf(url) ?: return true
        synchronized(lock) {
            retryAction = retry
            mutable.value = BrowserChallenge(url, site, retryable = true, error = failure.message ?: failure.javaClass.simpleName)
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

    private companion object {
        const val MAX_REDIRECTS = 64
        const val MAX_URL = 2048
    }
}

/**
 * Sites of single sign-on and OAuth providers (Google, Apple, Microsoft, Discord, GitHub, Facebook and the like). A
 * sign-in may pass through them, but their cookies are the user's account with that provider and never a source's, so
 * the source browser never saves them. Kept in step with `IDENTITY_PROVIDERS` in `source_browser.rs`.
 */
internal val IDENTITY_PROVIDER_SITES = setOf(
    "google.com", "googleusercontent.com", "gstatic.com", "youtube.com",
    "apple.com", "icloud.com",
    "microsoftonline.com", "microsoft.com", "live.com", "windows.net", "office.com",
    "discord.com", "discordapp.com",
    "github.com",
    "facebook.com", "fb.com", "instagram.com",
    "twitter.com", "x.com",
    "amazon.com", "yahoo.com", "yandex.ru", "vk.com",
    "okta.com", "auth0.com", "onelogin.com", "patreon.com",
)

/** True when [site] (a registrable domain or a host) is, or belongs to, a sign-in provider's site. */
internal fun isIdentityProviderSite(site: String): Boolean {
    val host = site.trim().trimStart('.').trimEnd('.').lowercase()
    return IDENTITY_PROVIDER_SITES.any { host == it || host.endsWith(".$it") }
}
