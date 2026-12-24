package io.grimoire.desktop

import io.grimoire.api.network.CloudflareException
import io.grimoire.api.network.UserAgentInterceptor
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A mirrored source (Z-Library) asks one mirror and is redirected to another, whose browser check is the one the user
 * has to pass. The check, the cookies the source browser saves and the user agent all have to be for that second host,
 * or every retry hits the check again.
 */
class MirrorChallengeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val server = MockWebServer()
    private val seen = LinkedBlockingQueue<RecordedRequest>()
    private lateinit var store: DesktopCookieStore
    private lateinit var platform: DesktopHttpPlatform

    /** Two registrable domains served by one local server. */
    private val mirrorA = "mirror-a.example"
    private val mirrorB = "mirror-b.example"

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen.add(request)
                val host = request.getHeader("Host").orEmpty().substringBefore(':')
                val cleared = request.getHeader("Cookie").orEmpty().contains("cf_clearance=ok") &&
                    request.getHeader("User-Agent") == BROWSER_AGENT
                return when {
                    host == mirrorA -> MockResponse().setResponseCode(302).setHeader("Location", url(mirrorB, request.path!!))
                    cleared -> MockResponse().setBody("book")
                    else -> MockResponse().setResponseCode(403).setHeader("cf-mitigated", "challenge")
                        .setBody("<html><title>Just a moment...</title></html>")
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        store = DesktopCookieStore(temp.root.toPath().resolve(DesktopCookieStore.FILE_NAME))
        platform = DesktopHttpPlatform(AtomicBoolean(true), store)
    }

    @After
    fun stop() {
        store.close()
        server.shutdown()
    }

    private fun url(host: String, path: String) = "http://$host:${server.port}$path"

    /** As extensions-core's buildSourceHttpClient, with both mirror names pointing at the local server. */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
            })
            .cookieJar(platform.cookieJar)
            .addInterceptor(UserAgentInterceptor { platform.userAgent })
            .apply {
                platform.interceptors.forEach(::addInterceptor)
                platform.networkInterceptors.forEach(::addNetworkInterceptor)
            }
            .build()
    }

    private fun get(url: String, userAgent: String? = null): String =
        client.newCall(Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build())
            .execute().use { it.body!!.string() }

    private fun take() = seen.poll(5, TimeUnit.SECONDS)!!

    /** What the Tauri source browser hands over after the user passed the check on [host]. */
    private fun verifyInBrowser(host: String) {
        val clearance = DesktopCookieStore.browserCookie(
            JSONObject(mapOf("name" to "cf_clearance", "value" to "ok", "domain" to host, "path" to "/", "hostOnly" to false)),
        )!!
        store.importBrowserCookies(listOf(clearance), BROWSER_AGENT)
    }

    @Test
    fun aRedirectedChallengeBelongsToTheMirrorThatShowedIt() {
        val failure = assertThrows(IOException::class.java) { get(url(mirrorA, "/book/1")) }
        assertTrue(failure is CloudflareException)
        assertEquals(url(mirrorB, "/book/1"), (failure as CloudflareException).url)
        val challenge = platform.challenges.state.value!!
        // Before, this was mirror A: the browser opened A and saved A's cookies, never B's clearance.
        assertEquals(url(mirrorB, "/book/1"), challenge.url)
        assertEquals(mirrorB, challenge.site)
    }

    @Test
    fun theSourcesOwnReportIsMovedToTheRedirectTarget() {
        // A mirrored source spots some checks in a 200 page itself and reports the address it asked for.
        assertThrows(IOException::class.java) { get(url(mirrorA, "/s/x")) }
        platform.challenges.dismiss()
        val retried = platform.challenges.failed(CloudflareException(url(mirrorA, "/s/x"), "check")) { true }
        assertTrue(retried)
        assertEquals(mirrorB, platform.challenges.state.value!!.site)
        assertEquals(url(mirrorB, "/s/x"), platform.challenges.state.value!!.url)
        // An address that never redirected keeps its own site.
        platform.challenges.failed(CloudflareException(url(mirrorA, "/other"), "check")) { true }
        assertEquals(mirrorA, platform.challenges.state.value!!.site)
    }

    @Test
    fun aMirrorThatStoppedRedirectingKeepsItsOwnChallenge() {
        val challenges = platform.challenges
        challenges.answered(url(mirrorA, "/x"), url(mirrorB, "/x"))
        // Mirror A now answers itself, and its own page carries the check.
        challenges.answered(url(mirrorA, "/x"), url(mirrorA, "/x"))
        challenges.failed(CloudflareException(url(mirrorA, "/x"), "check")) { true }
        assertEquals(mirrorA, challenges.state.value!!.site)
        // The HTTP stack's own report is never moved, even when the address once redirected.
        challenges.answered(url(mirrorB, "/y"), url(mirrorA, "/y"))
        challenges.failed(IOException("wrapped", BrowserCheckRequired(url(mirrorB, "/y")))) { true }
        assertEquals(mirrorB, challenges.state.value!!.site)
    }

    @Test
    fun theVerifiedMirrorGetsItsClearanceAndTheBrowserAgentAfterARedirect() {
        verifyInBrowser(mirrorB)
        // The source sets its own user agent. The first hop (mirror A) holds no clearance, so it keeps it;
        // the redirected hop to mirror B must carry the browser's, or Cloudflare voids the clearance.
        assertEquals("book", get(url(mirrorA, "/book/1"), userAgent = "SourceAgent/1"))
        val first = take()
        assertEquals(mirrorA, first.getHeader("Host")!!.substringBefore(':'))
        assertNull(first.getHeader("Cookie"))
        val second = take()
        assertEquals(mirrorB, second.getHeader("Host")!!.substringBefore(':'))
        assertEquals(BROWSER_AGENT, second.getHeader("User-Agent"))
        assertEquals("cf_clearance=ok", second.getHeader("Cookie"))
        assertNull(platform.challenges.state.value)
    }

    /** LibGen answers a browser's user agent with an empty page, so verifying another source must not change what it is asked with. */
    @Test
    fun verifyingOneSiteLeavesEveryOtherSiteAskedAsGrimoire() {
        val libgen = "libgen.example"
        verifyInBrowser(mirrorB)
        // A check a site runs itself has no cf_clearance, and is tied to the browser all the same.
        val own = "own-check.example"
        store.importBrowserCookies(listOf(DesktopCookieStore.browserCookie(
            JSONObject(mapOf("name" to "passed", "value" to "1", "domain" to own, "path" to "/", "hostOnly" to false)))!!), BROWSER_AGENT)

        fun agentFor(host: String, userAgent: String? = null): String? {
            runCatching { get(url(host, "/s"), userAgent) }
            return take().getHeader("User-Agent")
        }
        assertEquals(DesktopHttpPlatform.DEFAULT_USER_AGENT, platform.userAgent)
        assertEquals(DesktopHttpPlatform.DEFAULT_USER_AGENT, agentFor(libgen))
        assertEquals("SourceAgent/1", agentFor(libgen, "SourceAgent/1"))
        assertEquals(BROWSER_AGENT, agentFor(own))
        assertEquals(BROWSER_AGENT, agentFor("www.$mirrorB"))

        store.clearSite(mirrorB)
        assertEquals(DesktopHttpPlatform.DEFAULT_USER_AGENT, agentFor(mirrorB))
        assertEquals(BROWSER_AGENT, agentFor(own))
    }

    @Test
    fun clearanceForTheFirstMirrorDoesNotPassTheSecond() {
        // The old loop: the browser saved mirror A's cookies, so mirror B kept asking.
        verifyInBrowser(mirrorA)
        assertThrows(IOException::class.java) { get(url(mirrorA, "/book/1")) }
        assertEquals(mirrorB, platform.challenges.state.value!!.site)
    }

    private companion object {
        const val BROWSER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko)"
    }
}
