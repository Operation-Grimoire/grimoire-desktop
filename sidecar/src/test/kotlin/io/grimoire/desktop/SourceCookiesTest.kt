package io.grimoire.desktop

import io.grimoire.api.network.CloudflareException
import io.grimoire.api.network.UserAgentInterceptor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

class SourceCookiesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var file: Path

    @Before
    fun start() {
        // An IP host keeps cookie scoping the same on every OS; `localhost` has no registrable domain.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        file = temp.root.toPath().resolve(DesktopCookieStore.FILE_NAME)
    }

    @After
    fun stop() = server.shutdown()

    /** MockWebServer names its host canonically (`localhost` on Linux), which has no registrable domain. */
    private fun url(path: String) = server.url(path).newBuilder().host("127.0.0.1").build()

    /** Mirrors extensions-core's buildSourceHttpClient, which is internal to that module. */
    private fun client(platform: DesktopHttpPlatform): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(platform.cookieJar)
        .addInterceptor(UserAgentInterceptor { platform.userAgent })
        .apply {
            platform.interceptors.forEach(::addInterceptor)
            platform.networkInterceptors.forEach(::addNetworkInterceptor)
        }
        .build()

    private fun get(client: OkHttpClient, path: String = "/", userAgent: String? = null): String =
        client.newCall(Request.Builder().url(url(path)).apply { userAgent?.let { header("User-Agent", it) } }.build())
            .execute().use { it.body!!.string() }

    private fun browserCookie(vararg pairs: Pair<String, Any?>) = DesktopCookieStore.browserCookie(JSONObject(mapOf(*pairs)))

    @Test
    fun responseCookiesAreSentBackAndSurviveRestart() {
        val store = DesktopCookieStore(file, saveDelayMillis = 10_000)
        val client = client(DesktopHttpPlatform(AtomicBoolean(true), store))
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=abc; Path=/; Max-Age=3600; HttpOnly").setBody("ok"))
        server.enqueue(MockResponse().setBody("ok"))
        get(client)
        get(client)
        server.takeRequest()
        assertEquals("session=abc", server.takeRequest().getHeader("Cookie"))

        store.close()
        val text = String(Files.readAllBytes(file))
        assertTrue(text.contains("\"httpOnly\":true"))
        val restarted = DesktopCookieStore(file)
        assertEquals("session=abc", restarted.cookieHeader(url("/")))
        restarted.close()
    }

    @Test
    fun savedCookieFileIsOwnerOnly() {
        assumeTrue("posix" in file.fileSystem.supportedFileAttributeViews())
        val store = DesktopCookieStore(file)
        store.setCookie("https://reader.example.com/".toHttpUrl(), "token=1; Path=/; Max-Age=3600")
        store.close()
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
    }

    @Test
    fun expiringCookieSignsOut() {
        val store = DesktopCookieStore(file)
        val url = "https://reader.example.com/".toHttpUrl()
        store.setCookie(url, "token=1; Path=/; Max-Age=3600")
        assertEquals("token=1", store.cookieHeader(url))
        store.setCookie(url, "token=; Path=/; Max-Age=0")
        assertEquals("", store.cookieHeader(url))
        store.close()
    }

    @Test
    fun sessionCookiesPersistUntilCleared() {
        DesktopCookieStore(file).use { it.setCookie("https://example.com/".toHttpUrl(), "sid=1; Path=/") }
        DesktopCookieStore(file).use { assertEquals("sid=1", it.cookieHeader("https://example.com/a".toHttpUrl())) }
    }

    @Test
    fun browserImportReplacesOnlyTheImportedDomains() {
        val store = DesktopCookieStore(file)
        store.setCookie("https://example.com/".toHttpUrl(), "old=1; Domain=example.com; Path=/")
        store.setCookie("https://other.org/".toHttpUrl(), "keep=1; Path=/")
        val imported = listOfNotNull(
            browserCookie("name" to "cf_clearance", "value" to "v", "domain" to ".example.com", "path" to "/",
                "secure" to true, "httpOnly" to true, "sameSite" to "None", "expires" to (System.currentTimeMillis() / 1000 + 3600).toDouble()),
            browserCookie("name" to "login", "value" to "me", "domain" to "www.example.com", "path" to "/"),
        )
        assertEquals(2, imported.size)
        assertFalse(imported[0].hostOnly)
        assertTrue(imported[1].hostOnly)

        assertEquals(2, store.importBrowserCookies(imported, "Mozilla/5.0 Test"))
        assertEquals("Mozilla/5.0 Test", store.browserUserAgent)
        assertEquals("cf_clearance=v; login=me", store.cookieHeader("https://www.example.com/".toHttpUrl()))
        // The Secure clearance cookie stays off plain HTTP.
        assertEquals("login=me", store.cookieHeader("http://www.example.com/".toHttpUrl()))
        assertEquals("keep=1", store.cookieHeader("https://other.org/".toHttpUrl()))
        store.close()

        DesktopCookieStore(file).use { assertEquals("Mozilla/5.0 Test", it.browserUserAgent) }
    }

    @Test
    fun browserImportRejectsUnsafeCookies() {
        assertNull(browserCookie("name" to "a", "value" to "b", "domain" to ".com"))
        assertNull(browserCookie("name" to "a", "value" to "b", "domain" to "co.uk"))
        assertNull(browserCookie("name" to "a;b", "value" to "b", "domain" to "example.com"))
        assertNull(browserCookie("name" to "a", "value" to "b", "domain" to "example.com", "sameSite" to "None"))
        assertNotNull(browserCookie("name" to "a", "value" to "b", "domain" to "example.com"))
    }

    @Test
    fun clearSiteRemovesTheSiteAndItsSubdomainsOnly() {
        val store = DesktopCookieStore(file)
        store.setCookie("https://example.com/".toHttpUrl(), "a=1; Path=/")
        store.setCookie("https://www.example.com/".toHttpUrl(), "b=1; Path=/")
        store.setCookie("https://notexample.com/".toHttpUrl(), "c=1; Path=/")
        assertEquals(2, store.clearSite("example.com"))
        assertEquals(0, store.clearSite("localhost"))
        assertEquals(setOf("notexample.com"), store.domains())
        store.close()
        DesktopCookieStore(file).use { assertEquals(setOf("notexample.com"), it.domains()) }
    }

    @Test
    fun unreadableStoreStartsEmpty() {
        Files.write(file, "{not json".toByteArray())
        DesktopCookieStore(file).use { assertTrue(it.domains().isEmpty()) }
    }

    @Test
    fun challengePageFailsAndIsReported() {
        val platform = DesktopHttpPlatform(AtomicBoolean(true), DesktopCookieStore(file))
        server.enqueue(MockResponse().setResponseCode(403).setHeader("cf-mitigated", "challenge")
            .setBody("<html><title>Just a moment...</title></html>"))
        val failure = assertThrows(IOException::class.java) { get(client(platform), "/novel/1") }
        assertTrue(failure is CloudflareException)
        val challenge = platform.challenges.state.value!!
        assertEquals(url("/novel/1").toString(), challenge.url)
        assertEquals(siteOf(url("/").toString()), challenge.site)
        assertFalse(challenge.retryable)
        platform.store.close()
    }

    @Test
    fun ordinaryForbiddenPageIsNotAChallenge() {
        val platform = DesktopHttpPlatform(AtomicBoolean(true), DesktopCookieStore(file))
        server.enqueue(MockResponse().setResponseCode(503).setBody("<h1>503 Service Temporarily Unavailable</h1><center>nginx</center>"))
        get(client(platform))
        assertNull(platform.challenges.state.value)
        platform.store.close()
    }

    @Test
    fun clearanceCookieUsesTheBrowserUserAgent() {
        val store = DesktopCookieStore(file)
        val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
        val client = client(platform)
        repeat(3) { server.enqueue(MockResponse().setBody("ok")) }

        get(client)
        assertEquals(DesktopHttpPlatform.DEFAULT_USER_AGENT, server.takeRequest().getHeader("User-Agent"))

        val clearance = browserCookie("name" to "cf_clearance", "value" to "x", "domain" to url("/").host, "path" to "/")!!
        store.importBrowserCookies(listOf(clearance), "Mozilla/5.0 Browser")
        get(client)
        assertEquals("Mozilla/5.0 Browser", server.takeRequest().getHeader("User-Agent"))
        // A source's own user agent would void the clearance, so it is replaced.
        get(client, userAgent = "SourceAgent/1")
        val request = server.takeRequest()
        assertEquals("Mozilla/5.0 Browser", request.getHeader("User-Agent"))
        assertEquals("cf_clearance=x", request.getHeader("Cookie"))
        store.close()
    }

    @Test
    fun offlineModeBlocksRequests() {
        val platform = DesktopHttpPlatform(AtomicBoolean(false), DesktopCookieStore(file))
        server.enqueue(MockResponse().setBody("reached"))
        val failure = assertThrows(IOException::class.java) { get(client(platform)) }
        assertEquals("Offline mode is enabled", failure.message)
        assertEquals(0, server.requestCount)
        platform.store.close()
    }

    @Test
    fun aCookieReplacesTheOldOneWhateverItsScope() {
        val store = DesktopCookieStore(file)
        val url = "https://example.com/".toHttpUrl()
        store.setCookie(url, "sid=host; Path=/")
        store.setCookie(url, "sid=domain; Domain=example.com; Path=/")
        assertEquals("sid=domain", store.cookieHeader(url))
        store.close()
    }

    @Test
    fun browserImportKeepsPriorityAndReplacesReportedDomains() {
        val store = DesktopCookieStore(file)
        store.setCookie("https://example.com/".toHttpUrl(), "stale=1; Path=/")
        val cookie = browserCookie("name" to "a", "value" to "1", "domain" to "example.com", "priority" to "HIGH")!!
        assertEquals(io.grimoire.sessions.CookiePriority.HIGH, cookie.priority)
        // The browser reported example.com, but none of its cookies were usable: the stale copy still goes.
        store.importBrowserCookies(emptyList(), null, setOf(".example.com", "com"))
        assertEquals("", store.cookieHeader("https://example.com/".toHttpUrl()))
        assertThrows(IllegalArgumentException::class.java) { store.clearSite("github.io") }
        // A site the browser visited and signed out of leaves no cookie behind: its stored session goes too.
        store.setCookie("https://www.example.com/".toHttpUrl(), "session=1; Path=/")
        store.setCookie("https://other.org/".toHttpUrl(), "keep=1; Path=/")
        store.importBrowserCookies(emptyList(), null, sites = setOf("example.com"))
        assertEquals(setOf("other.org"), store.domains())
        store.close()
    }

    @Test
    fun siteReplacementNeverSpansAPublicSuffix() {
        val store = DesktopCookieStore(file)
        store.setCookie("https://other.com/".toHttpUrl(), "keep=1; Path=/")
        store.setCookie("https://shop.co.uk/".toHttpUrl(), "keep=1; Path=/")
        store.importBrowserCookies(emptyList(), null, sites = setOf("com", ".co.uk", "co.uk"))
        assertEquals(setOf("other.com", "shop.co.uk"), store.domains())
        store.close()
    }

    @Test
    fun onlyTheEngineImageCacheSendsSourceCookies() = kotlinx.coroutines.runBlocking {
        val store = DesktopCookieStore(file)
        val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
        store.setCookie(url("/"), "sid=1; Path=/")
        val png = okio.Buffer().write(byteArrayOf(1, 2, 3, 4))
        repeat(2) { server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(png.copy())) }
        val proxy = CoverProxyServer(temp.newFolder().toPath(), AtomicBoolean(true), platform.cookieJar) { "Agent/1" }
        val base = proxy.start()
        try {
            proxy.cacheChapterImages(listOf(io.grimoire.api.model.novel.NovelPage(0,
                io.grimoire.api.model.novel.PageContent.Image(url("/chapter.png").toString()))))
            val cached = server.takeRequest()
            assertEquals("sid=1", cached.getHeader("Cookie"))
            assertEquals("Agent/1", cached.getHeader("User-Agent"))

            val cover = url("/cover.png").toString()
            OkHttpClient().newCall(Request.Builder().url("$base/cover?url=${java.net.URLEncoder.encode(cover, "UTF-8")}").build())
                .execute().use { assertTrue(it.isSuccessful) }
            val public = server.takeRequest()
            assertEquals("/cover.png", public.path)
            assertNull(public.getHeader("Cookie"))
        } finally {
            proxy.stop()
            store.close()
        }
    }

    @Test
    fun aFailedOperationBehindABrowserCheckRunsAgain() = kotlinx.coroutines.runBlocking {
        val challenges = BrowserChallenges()
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true), challenges = challenges)
            try {
                var runs = 0
                model.operate {
                    runs++
                    throw IllegalStateException("Could not load", BrowserCheckRequired("https://www.example.com/novel"))
                }
                kotlinx.coroutines.withTimeout(5_000) { challenges.state.first { it != null } }
                assertTrue(challenges.state.value!!.retryable)
                kotlinx.coroutines.withTimeout(5_000) { model.state.first { !it.busy } }
                assertTrue(challenges.retry())
                kotlinx.coroutines.withTimeout(5_000) { challenges.state.first { it != null } }
                assertEquals(2, runs)
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun browserCheckFailureCanBeRetried() {
        val challenges = BrowserChallenges()
        var runs = 0
        assertFalse(challenges.failed(IllegalStateException("other")) { runs++; true })
        assertNull(challenges.state.value)

        challenges.detected("https://www.example.com/novel")
        assertFalse(challenges.state.value!!.retryable)
        val wrapped = RuntimeException("Could not update book", BrowserCheckRequired("https://www.example.com/novel"))
        assertTrue(challenges.failed(wrapped) { runs++; true })
        assertEquals("example.com", challenges.state.value!!.site)
        assertTrue(challenges.state.value!!.retryable)
        assertEquals("Could not update book", challenges.state.value!!.error)

        assertTrue(challenges.retry())
        assertEquals(1, runs)
        assertNull(challenges.state.value)
        assertFalse(challenges.retry())

        challenges.detected("https://www.example.com/novel")
        challenges.dismiss()
        assertNull(challenges.state.value)

        // A background request on another site does not replace a failure the user can retry.
        challenges.failed(BrowserCheckRequired("https://www.example.com/novel")) { true }
        challenges.detected("https://other.org/feed")
        assertEquals("example.com", challenges.state.value!!.site)
        assertTrue(challenges.state.value!!.retryable)
        challenges.dismiss()

        // While the app is still busy the retry cannot start; the challenge stays for another try.
        challenges.failed(BrowserCheckRequired("https://www.example.com/novel")) { false }
        assertFalse(challenges.retry())
        assertTrue(challenges.state.value!!.retryable)
    }

    @Test
    fun siteIsTheRegistrableDomain() {
        assertEquals("example.co.uk", siteOf("https://www.example.co.uk/path"))
        assertEquals("example.com", siteOf("https://example.com"))
        assertEquals("localhost", siteOf("http://localhost:8080/"))
        assertEquals("127.0.0.1", siteOf("http://127.0.0.1:8080/"))
        assertNull(siteOf("https://github.io/"))
        assertEquals("me.github.io", siteOf("https://me.github.io/"))
        assertNull(siteOf("not a url"))
    }
}
