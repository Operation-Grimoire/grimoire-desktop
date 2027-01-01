package io.grimoire.desktop

import io.grimoire.api.network.CloudflareException
import io.grimoire.api.network.UserAgentInterceptor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SourceCookiesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var file: Path
    private lateinit var keys: ProcessCookieKeyStore

    @Before
    fun start() {
        // An IP host keeps cookie scoping the same on every OS; `localhost` has no registrable domain.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        file = temp.root.toPath().resolve(DesktopCookieStore.FILE_NAME)
        keys = ProcessCookieKeyStore()
    }

    private fun openStore(
        keyStore: CloudSessionStore = keys,
        saveDelayMillis: Long = 1_000,
    ): DesktopCookieStore = DesktopCookieStore(file, keyStore, saveDelayMillis = saveDelayMillis)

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

    @Test
    fun sourceFailuresMatchTheMobileCategoriesAndNeverPublishExceptionText() {
        for ((failure, category) in listOf(
            java.net.NoRouteToHostException() to "offline",
            java.util.concurrent.TimeoutException() to "timeout",
            java.net.ConnectException() to "connection",
            java.util.zip.ZipException() to "source_unavailable",
        )) {
            assertEquals(category, sourceCategory(IllegalStateException("private", failure)))
        }
        for ((message, code) in listOf(
            "Incorrect hidden categories PIN" to "Incorrect hidden categories PIN",
            "Repository is already added" to "repo_added",
            "This index URL is already used" to "repo_used",
            "Expected an HTTP(S) JSON index URL" to "repo_url",
            "Invalid repository address" to "repo_url",
            "Repository URL cannot contain a query or fragment" to "repo_url",
            "Use the built-in official repository" to "repo_official",
            "Go online to add a repository" to "offline",
            "Unsigned repository requires confirmation" to "repo_unsigned",
            "The repository key must be a base64 Ed25519 public key" to "repo_key",
            "The index signature does not match the repository key" to "repo_signature",
            "The index signature is not valid base64" to "repo_signature",
            "The index signature is too large" to "repo_signature",
        )) assertEquals(code, ReaderState(error = message).toJson { false }.getString("error"))
        assertEquals("action_failed", ReaderState(error = "private").toJson { false }.getString("error"))
    }

    @Test
    fun unresponsiveMirrorKeepsShorterTimeoutsOnBothRoutes() {
        val store = openStore()
        try {
            val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
            for (proxy in listOf(true, false)) {
                val transport = platform.configure(JSONObject().put("systemProxy", proxy).put("timeoutSeconds", 30))
                val builder = client(platform).newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(80, TimeUnit.MILLISECONDS)
                assertEquals(10_000, transport.configure(builder.build().newBuilder()).build().connectTimeoutMillis)
                val observed = java.util.concurrent.atomic.AtomicInteger()
                val source = builder.addInterceptor { chain ->
                    observed.set(chain.connectTimeoutMillis())
                    chain.proceed(chain.request())
                }.build()
                server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
                val logs = logged("Source") {
                    val failure = assertThrows(java.net.SocketTimeoutException::class.java) { get(source, "/private") }
                    assertEquals("timeout", sourceCategory(failure))
                }
                assertEquals(10_000, observed.get())
                assertTrue(logs.any { "SocketTimeoutException" in it && "host=127.0.0.1" in it })
                assertFalse(logs.any { "private" in it })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun sourceTransportChangesApplyToExistingClients() {
        val store = openStore()
        try {
            val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
            val existing = client(platform)
            val settings = JSONObject().put("userAgent", "TestReader/1").put("timeoutSeconds", 7).put("systemProxy", false)
            val transport = platform.configure(settings)
            server.enqueue(MockResponse().setBody("OK"))
            assertEquals("OK", get(existing))
            assertEquals("TestReader/1", server.takeRequest().getHeader("User-Agent"))
            val configured = transport.configure(OkHttpClient.Builder()).build()
            assertEquals(java.net.Proxy.NO_PROXY, configured.proxy)
            assertEquals(7000, configured.readTimeoutMillis)
            val secure = platform.configure(settings.put("doh", true))
            assertTrue(secure.configure(OkHttpClient.Builder()).build().dns is okhttp3.dnsoverhttps.DnsOverHttps)
            assertTrue(runCatching { platform.configure(settings.put("userAgent", "a\nb")) }.isFailure)
            assertEquals("TestReader/1", platform.userAgent)
        } finally {
            store.close()
        }
    }

    @Test
    fun savedNetworkIsAvailableBeforeTheFirstRequestAndIgnoresTheOldPlaceholder() {
        val prefs = file.resolveSibling("desktop-preferences.json")
        Files.writeString(prefs, """{"systemProxy":false}""")
        assertTrue(initialNetwork(file.parent)!!.getBoolean("systemProxy"))
        Files.writeString(prefs, """{"sourceSystemProxy":false,"userAgent":"Startup","timeoutSeconds":9,"doh":true}""")
        val settings = initialNetwork(file.parent)!!
        assertFalse(settings.getBoolean("systemProxy"))
        assertTrue(settings.getBoolean("doh"))
        assertEquals(9, settings.getInt("timeoutSeconds"))
        assertEquals("Startup", settings.getString("userAgent"))
    }

    @Test
    fun customRoutesKeepSourceInterceptorsRedirectPolicyAndCancellation() {
        val store = openStore()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
            val source = client(platform).newBuilder().followRedirects(false)
                .addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().addHeader("Source", "yes").build())
                }
                .addNetworkInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().addHeader("Hop", "yes").build())
                }.build()
            platform.configure(JSONObject().put("systemProxy", false).put("timeoutSeconds", 20))
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/next"))
            source.newCall(Request.Builder().url(url("/")).build()).execute().use { assertEquals(302, it.code) }
            val sent = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals(listOf("yes"), sent.headers.values("Source"))
            assertEquals(listOf("yes"), sent.headers.values("Hop"))
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val call = source.newCall(Request.Builder().url(url("/wait")).build())
            val result = executor.submit<Boolean> {
                try { call.execute().close(); false } catch (_: IOException) { true }
            }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            call.cancel()
            assertTrue(result.get(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
            store.close()
        }
    }

    private fun browserCookie(vararg pairs: Pair<String, Any?>) = DesktopCookieStore.browserCookie(JSONObject(mapOf(*pairs)))

    @Test
    fun refreshingAnOldSessionAtCapacityKeepsItsDomainCookieAndNewAgentAcrossRestart() {
        val mirror = "https://reader.z-library.sk/book/1".toHttpUrl()
        val unrelated = "https://z-lib.gd/book/1".toHttpUrl()
        val session = JSONObject().put("domain", ".Z-Library.sk").put("name", "remix_userkey")
            .put("value", "old").put("secure", true).put("httpOnly", true)
        val first = DesktopCookieStore.browserCookie(session)!!
        openStore().use { store ->
            val filler = (1 until DesktopCookieStore.MAX_COOKIES).map { first.copy(name = "f$it", domain = "other.test") }
            store.importBrowserCookies(listOf(first) + filler, "Old agent")
            val incoming = listOf(session.put("value", "new"), JSONObject(session.toString()).put("name", "lang"))
            assertEquals(2, importBrowserCookies(JSONObject().put("cookies", incoming).put("userAgent", "New agent"), store))
            assertEquals("New agent", store.browserAgent(mirror))
            assertTrue(store.cookieHeader(mirror).contains("remix_userkey=new"))
        }
        openStore().use { store ->
            val cookie = store.snapshot(mirror).single { it.name == "remix_userkey" }
            assertTrue(cookie.httpOnly)
            assertFalse(cookie.hostOnly)
            assertEquals("new", cookie.value)
            assertEquals("New agent", store.browserAgent(mirror))
            assertEquals("", store.cookieHeader(unrelated))
            assertNull(store.browserAgent(unrelated))
        }
    }

    @Test
    fun responseCookiesAreSentBackAndSurviveRestart() {
        // Non-Base64 characters (!@#_-) guarantee this sentinel can never occur by chance in Base64 ciphertext.
        val sentinel = "sentinel!@#_cookie-value"
        val isolatedKeys = ProcessCookieKeyStore()
        openStore(isolatedKeys, saveDelayMillis = 10_000).use { store ->
            val client = client(DesktopHttpPlatform(AtomicBoolean(true), store))
            server.enqueue(MockResponse().addHeader("Set-Cookie", "session=$sentinel; Path=/; Max-Age=3600; HttpOnly").setBody("ok"))
            server.enqueue(MockResponse().setBody("ok"))
            get(client)
            get(client)
            server.takeRequest()
            assertEquals("session=$sentinel", server.takeRequest().getHeader("Cookie"))
            store.flush()
        }

        // Sealed: verify exact envelope schema, absence of raw cookie fields, and absence of non-Base64 sentinel.
        assertTrue("sealed cookie file was committed", Files.isRegularFile(file))
        val text = String(Files.readAllBytes(file), StandardCharsets.UTF_8)
        val envelope = JSONObject(text)
        assertEquals(setOf("format", "version", "cipher", "iv", "data"), envelope.keySet())
        assertEquals(SourceCookieCipher.FORMAT, envelope.getString("format"))
        assertEquals(SourceCookieCipher.VERSION, envelope.getInt("version"))
        assertEquals(SourceCookieCipher.ALGORITHM, envelope.getString("cipher"))
        assertEquals(12, Base64.getDecoder().decode(envelope.getString("iv")).size)
        assertTrue(Base64.getDecoder().decode(envelope.getString("data")).size > 16)
        assertFalse("raw cookies array leaked on disk", envelope.has("cookies"))
        assertFalse("raw browserAgents leaked on disk", envelope.has("browserAgents"))
        assertFalse("cookie sentinel leaked on disk", text.contains(sentinel))

        // Restart round-trip succeeds with the same isolated key and stays unreadable with a different key.
        openStore(isolatedKeys).use { restarted ->
            assertEquals("session=$sentinel", restarted.cookieHeader(url("/")))
        }
        openStore(ProcessCookieKeyStore()).use { unrelated ->
            assertEquals("", unrelated.cookieHeader(url("/")))
        }
    }

    @Test
    fun savedCookieFileIsOwnerOnly() {
        assumeTrue("posix" in file.fileSystem.supportedFileAttributeViews())
        openStore().use { store ->
            store.setCookie("https://reader.example.com/".toHttpUrl(), "token=1; Path=/; Max-Age=3600")
            store.flush()
        }
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
    }

    @Test
    fun expiringCookieSignsOut() {
        openStore().use { store ->
            val url = "https://reader.example.com/".toHttpUrl()
            store.setCookie(url, "token=1; Path=/; Max-Age=3600")
            assertEquals("token=1", store.cookieHeader(url))
            store.setCookie(url, "token=; Path=/; Max-Age=0")
            assertEquals("", store.cookieHeader(url))
        }
    }

    @Test
    fun sessionCookiesPersistUntilCleared() {
        openStore().use { it.setCookie("https://example.com/".toHttpUrl(), "sid=1; Path=/"); it.flush() }
        openStore().use { assertEquals("sid=1", it.cookieHeader("https://example.com/a".toHttpUrl())) }
    }

    @Test
    fun browserImportMergesWithTheEngineCookies() {
        openStore().use { store ->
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
            assertEquals("Mozilla/5.0 Test", store.browserAgent("https://example.com/".toHttpUrl()))
            assertNull("another site never sees it", store.browserAgent("https://other.org/".toHttpUrl()))
            // The engine's own cookie never reached the browser, so the import leaves it alone.
            assertEquals("old=1; cf_clearance=v; login=me", store.cookieHeader("https://www.example.com/".toHttpUrl()))
            // The Secure clearance cookie stays off plain HTTP.
            assertEquals("old=1; login=me", store.cookieHeader("http://www.example.com/".toHttpUrl()))
            assertEquals("keep=1", store.cookieHeader("https://other.org/".toHttpUrl()))
        }

        openStore().use {
            assertEquals("Mozilla/5.0 Test", it.browserAgent("https://www.example.com/".toHttpUrl()))
            assertNull(it.browserAgent("https://other.org/".toHttpUrl()))
        }
    }

    @Test
    fun browserImportRejectsUnsafeCookies() {
        assertNull(browserCookie("name" to "a", "value" to "b", "domain" to ".com"))
        assertNull(browserCookie("name" to "a", "value" to "b", "domain" to "co.uk"))
        assertNull(browserCookie("name" to "a;b", "value" to "b", "domain" to "example.com"))
        assertNull(browserCookie("name" to "a", "value" to "b", "domain" to "example.com", "sameSite" to "None"))
        assertNotNull(browserCookie("name" to "a", "value" to "b", "domain" to "example.com"))
    }

    /**
     * What `cookie_json` in source_browser.rs sends for a cookie that names no SameSite policy, as Z-Library's check
     * sets it. The webview calls that `None`, which is refused without `Secure`, so the passed check was lost.
     */
    @Test
    fun aCookieWithoutASameSitePolicyArrivesFromTheBrowserAndIsSentToItsSite() {
        val sent = checkNotNull(javaClass.getResource("/browser-cookies.json")).readText()
        openStore().use { store ->
            val params = JSONObject().put("cookies", org.json.JSONArray(sent)).put("userAgent", "Mozilla/5.0 Browser")
            assertEquals(3, importBrowserCookies(params, store))
            assertEquals(listOf("bsrv", "lang"), store.cookiesForRequest("https://z-lib.gd/s/x".toHttpUrl()).map { it.name })
            assertEquals("cf_clearance=v", store.cookieHeader("https://www.foxaholic.com/?s=x".toHttpUrl()))
        }
    }

    @Test
    fun theWindowLearnsHowManyCookiesWereStoredAndTheLogWhyOthersWereNot() {
        openStore().use { store ->
            fun cookie(name: String, domain: String) = JSONObject().put("name", name).put("value", "SECRETVALUE").put("domain", domain)
            val cookies = org.json.JSONArray(listOf(
                cookie("kept", "example.com"),
                cookie("unsafe", "example.com").put("sameSite", "None").put("secure", false),
                cookie("wide", "co.uk"),
                cookie("late", "example.com").put("expires", "SECRETVALUE"),
                cookie("two\nlines", "example.com"),
            ))
            val logged = logged("Cookies") { assertEquals(1, importBrowserCookies(JSONObject().put("cookies", cookies), store)) }.single()
            assertTrue(logged, logged.contains("stored 1 of 5 cookies, clearance not included"))
            assertTrue(logged, logged.contains("rejected 1 (SameSite=None requires Secure): [unsafe]"))
            assertTrue(logged, logged.contains("rejected 1 (Domain is a public suffix): [wide]"))
            assertTrue(logged, logged.contains("rejected 1 (Malformed cookie): [late]"))
            assertTrue(logged, logged.contains("rejected 1 (Invalid cookie name): [two?lines]"))
            assertFalse(logged, logged.contains("SECRET") || logged.contains('\n'))
        }
    }

    /** Runs [action] and returns what [name] logged meanwhile. */
    private fun logged(name: String, action: () -> Unit): List<String> {
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val logger = java.util.logging.Logger.getLogger(name)
        val handler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) { lines += record.message }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        try { action() } finally { logger.removeHandler(handler) }
        return lines
    }

    @Test
    fun aVerifiedSiteThatAsksAgainLogsWhatWasSentWithoutValues() {
        val store = openStore()
        val client = client(DesktopHttpPlatform(AtomicBoolean(true), store))
        fun check() = server.enqueue(MockResponse().setResponseCode(403).setHeader("cf-mitigated", "challenge").setBody("<title>Just a moment...</title>"))
        fun ask() { assertThrows(IOException::class.java) { get(client, "/s?q=SECRETQUERY") } }
        check()
        assertEquals("a site never verified has nothing to compare", emptyList<String>(), logged("BrowserCheck") { ask() })

        store.importBrowserCookies(listOf(
            browserCookie("name" to "sid", "value" to "SECRETSID", "domain" to "127.0.0.1")!!,
            // Stored, but only sent over HTTPS.
            browserCookie("name" to "cf_clearance", "value" to "SECRETCLEARANCE", "domain" to "127.0.0.1", "secure" to true)!!,
        ), "Mozilla/5.0 Browser")
        check()
        assertEquals(listOf("Browser check again despite a browser session: host=127.0.0.1 status=403 cf-mitigated=yes cookies=[sid] " +
            "clearance-stored=yes clearance-sent=no browser-agent=yes address=IPv4 protocol=http/1.1"), logged("BrowserCheck") { ask() })
        store.close()
    }

    @Test
    fun clearSiteRemovesTheSiteAndItsSubdomainsOnly() {
        val store = openStore()
        store.setCookie("https://example.com/".toHttpUrl(), "a=1; Path=/")
        store.setCookie("https://www.example.com/".toHttpUrl(), "b=1; Path=/")
        store.setCookie("https://notexample.com/".toHttpUrl(), "c=1; Path=/")
        assertEquals(2, store.clearSite("example.com"))
        assertEquals(0, store.clearSite("localhost"))
        assertEquals(setOf("notexample.com"), store.domains())
        store.close()
        openStore().use { assertEquals(setOf("notexample.com"), it.domains()) }
    }

    @Test
    fun unreadableStoreStartsEmpty() {
        Files.write(file, "{not json".toByteArray())
        openStore().use { assertTrue(it.domains().isEmpty()) }
    }

    @Test
    fun challengePageFailsAndIsReported() {
        val platform = DesktopHttpPlatform(AtomicBoolean(true), openStore())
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
    fun queuedSourcePreservesRetryAfterWhenAnExtensionDiscardsHeaders() = kotlinx.coroutines.runBlocking {
        val platform = DesktopHttpPlatform(AtomicBoolean(true), openStore())
        try {
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "17"))
            val result = runCatching {
                DownloadResponse.track {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { get(client(platform)) }
                    error("Rejected")
                }
            }
            val rejected = result.exceptionOrNull() as SourceHttpFailure
            assertEquals(429, rejected.status)
            assertEquals(17_000L, rejected.delayMillis)
        } finally {
            platform.store.close()
        }
    }

    @Test
    fun ordinaryForbiddenPageIsNotAChallenge() {
        val platform = DesktopHttpPlatform(AtomicBoolean(true), openStore())
        server.enqueue(MockResponse().setResponseCode(503).setBody("<h1>503 Service Temporarily Unavailable</h1><center>nginx</center>"))
        get(client(platform))
        assertNull(platform.challenges.state.value)
        platform.store.close()
    }

    @Test
    fun clearanceCookieUsesTheBrowserUserAgent() {
        val store = openStore()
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
        val platform = DesktopHttpPlatform(AtomicBoolean(false), openStore())
        server.enqueue(MockResponse().setBody("reached"))
        val failure = assertThrows(IOException::class.java) { get(client(platform)) }
        assertEquals("Offline mode is enabled", failure.message)
        assertEquals(0, server.requestCount)
        platform.store.close()
    }

    @Test
    fun aCookieReplacesTheOldOneWhateverItsScope() {
        val store = openStore()
        val url = "https://example.com/".toHttpUrl()
        store.setCookie(url, "sid=host; Path=/")
        store.setCookie(url, "sid=domain; Domain=example.com; Path=/")
        assertEquals("sid=domain", store.cookieHeader(url))
        store.close()
    }

    @Test
    fun browserImportRemovesOnlyWhatTheBrowserDropped() {
        val store = openStore()
        val url = "https://www.example.com/".toHttpUrl()
        store.setCookie(url, "engine=1; Path=/")
        store.setCookie(url, "session=1; Domain=example.com; Path=/")
        store.setCookie("https://other.com/".toHttpUrl(), "keep=1; Path=/")
        val cookie = browserCookie("name" to "a", "value" to "1", "domain" to ".example.com", "priority" to "HIGH")!!
        assertEquals(io.grimoire.sessions.CookiePriority.HIGH, cookie.priority)
        // The browser signed out: it dropped its session cookie. A public-suffix or blank key matches nothing.
        val removed = listOf(
            BrowserCookieKey("session", ".Example.com", "/"),
            BrowserCookieKey("keep", "com", "/"),
            BrowserCookieKey("", "other.com", "/"),
        )
        assertEquals(1, store.importBrowserCookies(listOf(cookie), null, removed))
        assertEquals("engine=1; a=1", store.cookieHeader(url))
        assertEquals("keep=1", store.cookieHeader("https://other.com/".toHttpUrl()))
        assertThrows(IllegalArgumentException::class.java) { store.clearSite("github.io") }
        store.close()
    }

    private fun coverRequest(base: String, target: String) = Request.Builder()
        .url("$base/cover?url=${java.net.URLEncoder.encode(target, "UTF-8")}").build()

    @Test
    fun coversUseEachHopsOriginWithoutCookiesAndAcceptBinaryParameters() {
        val store = openStore()
        store.setCookie(url("/"), "sid=1; Path=/")
        val proxy = CoverProxyServer(temp.newFolder().toPath(), AtomicBoolean(true), DesktopHttpPlatform(AtomicBoolean(true), store).cookieJar)
        val base = proxy.start()
        try {
            MockWebServer().use { other ->
                other.enqueue(MockResponse().setHeader("Content-Type", "application/octet-stream; charset=binary").setBody("image"))
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/image?size=1"))
                    .setHeader("Set-Cookie", "extra=1; Path=/"))
                OkHttpClient().newCall(coverRequest(base, url("/original?q=1").toString())).execute().use {
                    assertEquals(200, it.code)
                    assertEquals("image", it.body!!.string())
                }
                for ((request, origin) in listOf(server.takeRequest() to url("/"), other.takeRequest() to other.url("/"))) {
                    assertEquals(origin.toString(), request.getHeader("Referer"))
                    assertNull(request.getHeader("Cookie"))
                }
            }
        } finally {
            proxy.stop()
            store.close()
        }
    }

    @Test
    fun unrelatedCoversInTheSameFormerStripeFetchConcurrently() {
        val targets = (0..32).map { url("/$it").toString() }
        val pair = targets.groupBy { target ->
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(target.toByteArray())
            digest.joinToString("") { "%02x".format(it) }.hashCode() and 31
        }.values.first { it.size > 1 }
        val started = java.util.concurrent.CountDownLatch(2)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                started.countDown()
                if (!started.await(5, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                return MockResponse().setHeader("Content-Type", "image/png").setBody("image")
            }
        }
        val proxy = CoverProxyServer(temp.newFolder().toPath(), AtomicBoolean(true))
        val base = proxy.start()
        val client = OkHttpClient()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val results = pair.take(2).map { target ->
                pool.submit<Int> { client.newCall(coverRequest(base, target)).execute().use { it.code } }
            }
            assertEquals(listOf(200, 200), results.map { it.get(10, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
            proxy.stop()
        }
    }

    @Test
    fun onlyTheEngineImageCacheSendsSourceCookies() = kotlinx.coroutines.runBlocking {
        val store = openStore()
        val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
        store.setCookie(url("/"), "sid=1; Path=/")
        val png = okio.Buffer().write(byteArrayOf(1, 2, 3, 4))
        repeat(2) { server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(png.copy())) }
        val proxy = CoverProxyServer(temp.newFolder().toPath(), AtomicBoolean(true), platform.cookieJar, platform::userAgent)
        val base = proxy.start()
        try {
            proxy.cacheChapterImages(listOf(io.grimoire.api.model.novel.NovelPage(0,
                io.grimoire.api.model.novel.PageContent.Image(url("/chapter.png").toString()))))
            val cached = server.takeRequest()
            assertEquals("sid=1", cached.getHeader("Cookie"))
            assertEquals(DesktopHttpPlatform.DEFAULT_USER_AGENT, cached.getHeader("User-Agent"))

            val cover = url("/cover.png").toString()
            OkHttpClient().newCall(Request.Builder().url("$base/cover?url=${java.net.URLEncoder.encode(cover, "UTF-8")}").build())
                .execute().use { assertTrue(it.isSuccessful) }
            val public = server.takeRequest()
            assertEquals("/cover.png", public.path)
            assertNull(public.getHeader("Cookie"))
            assertEquals(DesktopHttpPlatform.DEFAULT_USER_AGENT, public.getHeader("User-Agent"))

            // Images of a site verified in the browser are asked for as that browser, like its pages.
            store.importBrowserCookies(listOf(browserCookie("name" to "check", "value" to "1", "domain" to "127.0.0.1")!!), "Mozilla/5.0 Browser")
            server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(png.copy()))
            proxy.cacheChapterImages(listOf(io.grimoire.api.model.novel.NovelPage(0,
                io.grimoire.api.model.novel.PageContent.Image(url("/verified.png").toString()))))
            assertEquals("Mozilla/5.0 Browser", server.takeRequest().getHeader("User-Agent"))
        } finally {
            proxy.stop()
            store.close()
        }
    }

    @Test
    fun aRedirectedImageIsAskedForAsTheBrowserOnlyOnTheVerifiedSite() = kotlinx.coroutines.runBlocking {
        val store = openStore()
        val platform = DesktopHttpPlatform(AtomicBoolean(true), store)
        store.importBrowserCookies(listOf(browserCookie("name" to "check", "value" to "1", "domain" to "127.0.0.1")!!), "Mozilla/5.0 Browser")
        val proxy = CoverProxyServer(temp.newFolder().toPath(), AtomicBoolean(true), platform.cookieJar, platform::userAgent)
        val verified = url("/a.png")
        val other = verified.newBuilder().host("localhost").build()
        try {
            for ((from, to) in listOf(verified to other, other to verified)) {
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", to.toString()))
                server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody("image"))
                proxy.cacheChapterImages(listOf(io.grimoire.api.model.novel.NovelPage(0,
                    io.grimoire.api.model.novel.PageContent.Image(from.toString()))))
                for (hop in listOf(from, to)) {
                    val expected = if (hop == verified) "Mozilla/5.0 Browser" else DesktopHttpPlatform.DEFAULT_USER_AGENT
                    assertEquals("$hop after $from", expected, server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("User-Agent"))
                }
            }
        } finally {
            proxy.stop()
            store.close()
        }
    }

    @Test
    fun shutdownFlushesPositionWhileImportIsBlockedAndCancelsItsFollowers() = kotlinx.coroutines.runBlocking {
        val commands = SourceCommands(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + coroutineContext.job))
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val followed = AtomicBoolean()
        var position = 0
        var flushed = 0
        try {
            commands.ordered("importBrowserCookies", Long.MAX_VALUE, { fail() }) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            commands.ordered("retryBrowserChallenge", Long.MAX_VALUE, { fail() }) { followed.set(true) }
            val changes = mutableListOf<String>()
            for (method in listOf("favorite", "setReaderSettings", "markCurrentChapterRead", "position", "flushPosition")) {
                commands.ordered(method, Long.MAX_VALUE, { fail() }) {
                    if (method == "position") position = 42
                    changes += method
                }
            }
            kotlinx.coroutines.withTimeout(2_000) {
                commands.shutdown { flushed = position }
            }
            assertEquals(42, flushed)
            assertEquals(listOf("favorite", "setReaderSettings", "markCurrentChapterRead", "position", "flushPosition"), changes)
        } finally {
            release.countDown()
        }
        coroutineContext.job.children.toList().joinAll()
        assertFalse(followed.get())
    }

    @Test
    fun expiredActionsNeverRunAndDoNotLetLaterSourceRequestsOvertakeTheImport() = kotlinx.coroutines.runBlocking {
        val commands = SourceCommands(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + coroutineContext.job),
            waitMillis = 100)
        val release = java.util.concurrent.CountDownLatch(1)
        val expired = java.util.concurrent.LinkedBlockingQueue<String>()
        val executed = java.util.concurrent.LinkedBlockingQueue<String>()
        try {
            commands.ordered("importBrowserCookies", Long.MAX_VALUE, { fail() }) { release.await(5, TimeUnit.SECONDS) }
            for (method in listOf("browse", "retryBrowserChallenge")) {
                commands.ordered(method, Long.MAX_VALUE, { expired.add(method) }) { executed.add(method) }
                assertEquals(method, expired.poll(2, TimeUnit.SECONDS))
            }
            commands.ordered("refreshBook", System.currentTimeMillis() - 1, { expired.add("late") }) { executed.add("late") }
            assertEquals("late", expired.poll())
        } finally {
            release.countDown()
            commands.shutdown {}
        }
        coroutineContext.job.children.toList().joinAll()
        assertTrue(executed.isEmpty())
    }

    @Test
    fun quickImportDrainsBeforeTheLastPositionFlush() = kotlinx.coroutines.runBlocking {
        val commands = SourceCommands(this)
        val order = mutableListOf<String>()
        commands.ordered("importBrowserCookies", Long.MAX_VALUE, { fail() }) { order += "import" }
        commands.ordered("retryBrowserChallenge", Long.MAX_VALUE, { fail() }) { order += "command" }
        commands.shutdown { order += "flush" }
        assertEquals(listOf("import", "command", "flush"), order)
    }

    /** The window calls a save failed when the engine's reply does not carry this count. */
    @Test
    fun theEnginesReplyToTheWindowCarriesTheStoredCount() {
        val lines = LinkedBlockingQueue<String>()
        val account = object : CloudSessionStore {
            override fun read(): String? = null
            override fun write(payload: String) = error("unexpected sign-in")
            override fun clear() {}
        }
        val cookies = org.json.JSONArray(listOf(
            JSONObject().put("name", "kept").put("value", "1").put("domain", "example.com"),
            JSONObject().put("name", "wide").put("value", "1").put("domain", "co.uk"),
        ))
        val requests = ArrayDeque(listOf(
            JSONObject().put("id", 1).put("method", "importBrowserCookies").put("params", JSONObject().put("cookies", cookies)).toString(),
        ))
        runDaemon(mapOf("--data" to temp.newFolder().absolutePath), requests::removeFirstOrNull, { lines.add(it) },
            account, account, githubCredentials = account, cookieKeys = ProcessCookieKeyStore(), installProcessHooks = false)
        val reply = lines.map(::JSONObject).single { it.optInt("id") == 1 }
        assertTrue(reply.getBoolean("ok"))
        assertEquals(1, reply.get("result"))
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
