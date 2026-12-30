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
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Source HTTP for the desktop host. Cookies live in [store], which the Tauri source browser fills
 * after a login or a browser check. Requests introduce themselves as Grimoire, except to a site whose session
 * came from that browser: those carry the browser's user agent, because a passed check is tied to it
 * (Cloudflare's `cf_clearance`, and the checks some sites run themselves). A challenge page is never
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
    @Volatile private var network: SourceTransport? = null
    override val userAgent: String get() = network?.agent ?: DEFAULT_USER_AGENT
    internal fun configure(settings: org.json.JSONObject): SourceTransport {
        val agent = settings.optString("userAgent").trim()
        require(agent.length <= 512 && agent.all { it.code in 32..126 })
        val transport = SourceTransport(
            agent.ifBlank { DEFAULT_USER_AGENT }, settings.optBoolean("doh"),
            settings.optBoolean("systemProxy", true), settings.optInt("timeoutSeconds", 30).coerceIn(5, 120),
            cookieJar, networkInterceptors,
        )
        network = transport
        return transport
    }

    /** The user agent for a request to [url]: the browser's where its session came from there, else Grimoire's own. */
    fun userAgent(url: HttpUrl): String = store.browserAgent(url) ?: userAgent

    /**
     * Network interceptors see every hop of a redirect, so a mirror that forwards to another domain
     * gets that domain's cookies and, when it holds a browser session, the browser's user agent. An
     * application interceptor sees only the first address, whose site may hold no session at all.
     */
    override val networkInterceptors: List<Interceptor> = listOf(
        // A source may set its own user agent; a browser session only works with the browser's.
        Interceptor { chain ->
            val request = chain.request()
            request.tag(Hop::class.java)?.address = remoteAddress(chain.connection()?.route())
            val browser = store.browserAgent(request.url) ?: userAgent.takeUnless { it == DEFAULT_USER_AGENT }
            chain.proceed(if (browser == null) request else request.newBuilder().header("User-Agent", browser).build())
        },
        session.networkInterceptor,
    )

    override val interceptors = listOf(
        Interceptor { chain ->
            if (!networkEnabled.get()) throw IOException("Offline mode is enabled")
            chain.proceed(chain.request())
        },
        Interceptor { chain ->
            val hop = Hop()
            val request = chain.request().newBuilder().tag(Hop::class.java, hop).build()
            // SourceNetwork retains its original client for the process lifetime.
            // Use a new transport only for custom routing. Keep the same session
            // interceptors and run the normal challenge handling on the result.
            val transport = network
            val response = if (transport == null) chain.proceed(request)
            else if (transport.doh || !transport.systemProxy) {
                transport.client.newCall(request).execute()
            } else {
                chain.withConnectTimeout(transport.timeout, TimeUnit.SECONDS)
                    .withReadTimeout(transport.timeout, TimeUnit.SECONDS)
                    .withWriteTimeout(transport.timeout, TimeUnit.SECONDS).proceed(request)
            }
            // After redirects this is the address that actually answered, often another mirror.
            val answered = response.request.url.toString()
            val asked = request.url.toString()
            // Every answer updates the memory, so an address that stopped redirecting is its own again.
            challenges.answered(asked, answered)
            if (!response.isSourceBrowserChallenge()) return@Interceptor response
            logRepeatedCheck(response, hop)
            response.close()
            // The browser check belongs to the host that showed it, so the source browser opens that
            // host and saves its cookies, not those of the address the source asked for.
            challenges.detected(answered)
            throw BrowserCheckRequired(answered)
        },
    )

    /**
     * One line when a site still asks for a check although the browser handed over its session, to tell a session that
     * was not sent as the browser would from one the site refuses. Cookie names only, never a value.
     */
    private fun logRepeatedCheck(response: Response, hop: Hop) {
        val url = response.request.url
        val browser = store.browserAgent(url) ?: return
        // What went over the network: the cookies and the user agent are only added there.
        val sent = response.networkResponse?.request ?: response.request
        val names = sent.header("Cookie").orEmpty().split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }
        fun yes(value: Boolean) = if (value) "yes" else "no"
        System.getLogger("BrowserCheck").log(
            System.Logger.Level.WARNING,
            "Browser check again despite a browser session: host=${url.host} status=${response.code} " +
                "cf-mitigated=${yes(response.header("cf-mitigated") != null)} cookies=${loggedNames(names)} " +
                "clearance-stored=${yes(store.holds(url, CLEARANCE_COOKIE))} clearance-sent=${yes(CLEARANCE_COOKIE in names)} " +
                "browser-agent=${yes(sent.header("User-Agent") == browser)} address=${hop.address} protocol=${response.protocol}",
        )
    }

    /** What a request learns on its way that its response does not tell: the address family of its last hop. */
    private class Hop {
        @Volatile var address = "unknown"
    }

    companion object {
        const val DEFAULT_USER_AGENT = "Grimoire-Desktop/0.1 (+https://github.com/Operation-Grimoire/grimoire)"

        internal fun remoteAddress(route: Route?): String = when {
            route == null -> "unknown"
            route.proxy.type() != Proxy.Type.DIRECT -> "proxy"
            route.socketAddress.address is Inet6Address -> "IPv6"
            else -> "IPv4"
        }
    }
}

internal class SourceTransport(
    val agent: String,
    val doh: Boolean,
    val systemProxy: Boolean,
    val timeout: Int,
    cookies: CookieJar,
    interceptors: List<Interceptor>,
) {
    val client: OkHttpClient by lazy {
        configure(OkHttpClient.Builder()).cookieJar(cookies).apply {
            interceptors.forEach(::addNetworkInterceptor)
        }.build()
    }

    fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder.apply {
        if (!systemProxy) proxy(Proxy.NO_PROXY)
        connectTimeout(timeout.toLong(), TimeUnit.SECONDS)
        readTimeout(timeout.toLong(), TimeUnit.SECONDS)
        writeTimeout(timeout.toLong(), TimeUnit.SECONDS)
        if (doh) {
            // Bootstrap by IP. DNS requests never use source cookies or headers.
            val resolver = OkHttpClient.Builder().apply {
                if (!systemProxy) proxy(Proxy.NO_PROXY)
                callTimeout(timeout.toLong(), TimeUnit.SECONDS)
            }.build()
            dns(DnsOverHttps.Builder().client(resolver)
                .url(checkNotNull("https://cloudflare-dns.com/dns-query".toHttpUrlOrNull()))
                .bootstrapDnsHosts(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
                .build())
        }
    }
}

private const val MAX_LOGGED_NAMES = 20
private const val MAX_LOGGED_NAME = 40

/** Cookie names for the log. A site chooses them, so they are cut and cannot break the line. */
internal fun loggedNames(names: Collection<String>): String {
    val shown = names.take(MAX_LOGGED_NAMES).map { name -> name.take(MAX_LOGGED_NAME).map { if (it.code in 0x21..0x7e) it else '?' }.joinToString("") }
    return (if (names.size > shown.size) shown + "+${names.size - shown.size}" else shown).joinToString(",", "[", "]")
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

/** The browser check behind [failure], or null when it failed for another reason. */
internal fun browserCheckOf(failure: Throwable): CloudflareException? =
    generateSequence(failure) { it.cause }.take(8).filterIsInstance<CloudflareException>().firstOrNull()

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
        val check = browserCheckOf(failure) ?: return false
        val url = checkedUrl(check)
        val site = siteOf(url) ?: return true
        synchronized(lock) {
            retryAction = retry
            mutable.value = BrowserChallenge(url, site, retryable = true, error = failure.message ?: failure.javaClass.simpleName)
        }
        return true
    }

    /** The HTTP stack's own report already names the address that answered. */
    private fun checkedUrl(check: CloudflareException): String =
        if (check is BrowserCheckRequired) check.url else challengedUrl(check.url)

    /** The page to verify for [check], when its caller shows it itself: the notice [detected] made for it goes. */
    internal fun takeOver(check: CloudflareException): String {
        val url = checkedUrl(check)
        synchronized(lock) {
            val current = mutable.value
            if (current != null && !current.retryable && current.site == siteOf(url)) mutable.value = null
        }
        return url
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
