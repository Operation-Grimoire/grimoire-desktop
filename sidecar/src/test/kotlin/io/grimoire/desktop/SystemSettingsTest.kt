package io.grimoire.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SystemSettingsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun biometricEnrollmentNeedsPinAndRejectsReplayOrChangedPin() {
        var pin: String? = null
        val gate = ShelfVerification(folder.root.toPath().resolve("pref")) { pin }
        assertNull(gate.challenge())
        assertThrows(IllegalStateException::class.java) { gate.configure(true, true) }
        pin = "record"
        assertThrows(IllegalStateException::class.java) { gate.configure(true, false) }
        gate.configure(true, true)
        val id = gate.challenge()!!
        assertTrue(gate.consume(id))
        assertFalse(gate.consume(id))
        val stale = gate.challenge()!!
        pin = "replacement"
        assertFalse(gate.consume(stale))
        assertFalse(gate.enabled())
    }

    @Test fun verifiedUnlockPublishesBeforeReturningOrRefusesTheRpc() = runBlocking {
        val dir = folder.root.toPath()
        val library = LocalLibrary(dir)
        library.createHiddenShelfPin(HiddenShelfPin.hash("654321"))
        val gate = ShelfVerification(dir.resolve("pref"), library::hiddenShelfPin)
        val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(false))
        val release = CompletableDeferred<Unit>()
        try {
            gate.configure(true, true)
            fun refused(id: String) {
                assertThrows(IllegalStateException::class.java) { model.verifiedShelfUnlock(gate, id) }
                assertFalse(model.state.value.hiddenShelvesUnlocked)
            }
            refused("bogus")
            val busy = gate.challenge()!!
            model.operate { release.await() }
            refused(busy)
            release.complete(Unit)
            withTimeout(5000) { model.state.first { !it.busy } }
            refused(busy)
            val valid = gate.challenge()!!
            model.verifiedShelfUnlock(gate, valid)
            assertTrue(model.state.value.hiddenShelvesUnlocked)
            model.lockHiddenShelves()
            withTimeout(5000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
            refused(valid)
        } finally {
            release.complete(Unit)
            model.close()
        }
    }

    @Test fun onlyExactGitHubOriginsReceiveCredentialsEvenOnRedirect() {
        val first = extensionRequest(Request.Builder().url("https://github.com/org/repo").build(), "example")
        assertEquals("Bearer example", first.header("Authorization"))
        val api = extensionRequest(first.newBuilder().url("https://api.github.com/repos/a/b/releases/assets/1").build(), "example")
        assertEquals("application/octet-stream", api.header("Accept"))
        assertEquals("Bearer example", api.header("Authorization"))
        for (url in listOf("http://github.com", "https://github.com.attacker.test", "https://api.github.com:444",
                "https://github.com@attacker.test", "https://cdn.test", "https://raw.githubusercontent.com")) {
            assertNull(extensionRequest(first.newBuilder().url(url).build(), "example").header("Authorization"))
        }
        assertNull(extensionRequest(first, null).header("Authorization"))
    }

    @Test fun deviceFlowSlowsDownAndStops() {
        val poll = DevicePoll(100, 5)
        assertEquals("waiting", poll.next("authorization_pending", 10))
        assertEquals("waiting", poll.next("slow_down", 20))
        assertEquals(10L, poll.seconds)
        assertEquals("expired", poll.next("authorization_pending", 100))
        assertEquals("denied", poll.next("access_denied", 30))
        assertEquals("failed", poll.next("unexpected", 30))
    }

    private class MemoryStore(var saved: String? = null) : CloudSessionStore {
        override fun read() = saved
        override fun write(payload: String) { saved = payload }
        override fun clear() { saved = null }
    }

    @Test fun githubInterceptorFollowsRedirectWithoutLeakingAndHandlesQuotaAndRevocation() = runTest {
        val store = MemoryStore("""{"login":"reader","token":"example"}""")
        val auth = GitHubDevice(this, store, { true }, "client")
        yield()
        MockWebServer().use { server ->
            // Give the interceptor production origins while OkHttp connects only to loopback.
            // Keep the actual request headers and let OkHttp follow the server's redirect.
            val client = OkHttpClient.Builder().addNetworkInterceptor { chain ->
                val original = chain.request()
                val host = when (original.url.encodedPath) {
                    "/release" -> "github.com"
                    "/asset" -> "cdn.test"
                    else -> "api.github.com"
                }
                auth.intercept(object : Interceptor.Chain by chain {
                    override fun request() = original.newBuilder().url("https://$host" + original.url.encodedPath).build()
                    override fun proceed(request: Request) = chain.proceed(request.newBuilder().url(original.url).build())
                })
            }.build()
            fun fetch(path: String) {
                client.newCall(Request.Builder().url(server.url(path)).build()).execute().close()
            }

            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/asset")))
            server.enqueue(MockResponse().setBody("asset"))
            fetch("/release")
            assertEquals("Bearer example", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
            assertNull(server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
            server.enqueue(MockResponse().setHeader("X-RateLimit-Remaining", "83").setHeader("X-RateLimit-Limit", "100"))
            fetch("/repos")
            assertEquals("83 / 100", auth.dispatch("githubStatus").getString("quota"))
            server.enqueue(MockResponse().setResponseCode(401))
            fetch("/repos")
            yield()
            assertNull(store.saved)
            assertEquals("idle", auth.dispatch("githubStatus").getString("status"))
        }
    }

    @Test fun cancellationNeverPersistsAndSuccessfulFlowKeepsSecretsOutOfRpc() = runTest {
        val store = MemoryStore()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (chain.request().url.encodedPath) {
                "/login/device/code" -> """{"device_code":"private","user_code":"SHOW","verification_uri":"$DEVICE_PAGE","expires_in":60}"""
                "/login/oauth/access_token" -> """{"access_token":"example"}"""
                "/user" -> """{"login":"reader"}"""
                else -> error("unexpected endpoint")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK")
                .code(200).body(body.toResponseBody()).build()
        }.build()
        val auth = GitHubDevice(this, store, { true }, "client", client)
        yield()
        auth.dispatch("githubStart")
        yield()
        val waiting = auth.dispatch("githubStatus")
        assertEquals("SHOW", waiting.getString("userCode"))
        assertFalse(waiting.toString().contains("private"))
        auth.dispatch("githubCancel")
        kotlinx.coroutines.delay(6000)
        assertNull(store.saved)
        auth.dispatch("githubStart")
        kotlinx.coroutines.delay(6000)
        val connected = auth.dispatch("githubStatus")
        assertEquals("reader", connected.getString("username"))
        assertFalse(connected.toString().contains("example"))
        assertTrue(store.saved!!.contains("example"))
        auth.dispatch("githubSignOut")
        assertNull(store.saved)
    }

    @Test fun onlyAnonymousFramesAreKeptAndOldReportsArePruned() {
        val dir = folder.root.toPath()
        fun open() = Diagnostics(dir, "", "dev") { true }
        val diagnostics = open()
        val stack = "Cookie: secret\nfn@file:///home/person/token=secret:45:6"
        assertEquals("at UI:45:6", uiTrace(stack))
        assertFalse(safeTrace(IllegalStateException(stack)).contains("secret"))
        repeat(10) { diagnostics.dispatch("uiCrash", JSONObject().put("stack", stack)) }
        val reports = open().dispatch("privacyStatus", JSONObject()).getJSONArray("reports")
        assertEquals(8, reports.length())
        assertFalse(reports.toString().contains("secret"))
        diagnostics.dispatch("clearReports", JSONObject())
        assertEquals(0, open().dispatch("privacyStatus", JSONObject()).getJSONArray("reports").length())
    }

    @Test fun telemetryRequiresBothConsentAndKey() {
        var attempts = 0
        fun open(key: String) = Diagnostics(folder.root.toPath(), key, "dev") { attempts++; false }
        val settings = JSONObject().put("field", "analytics").put("enabled", true)
        val app = open("A-EU-test")
        app.track(Usage.APP_OPENED)
        assertEquals(0, attempts)
        app.dispatch("privacySet", settings)
        app.dispatch("uiCrash", JSONObject().put("stack", "23:4"))
        assertEquals(0, attempts)
        app.track(Usage.APP_OPENED)
        assertEquals(1, attempts)
        app.dispatch("privacySet", JSONObject().put("field", "crashes").put("enabled", true))
        val ignored = app.dispatch("uiCrash", JSONObject().put("stack", "routine failure"))
        assertEquals(1, ignored.getJSONArray("reports").length())
        assertEquals(1, attempts)
        open("").track(Usage.APP_OPENED)
        app.dispatch("privacySet", settings.put("enabled", false))
        app.track(Usage.APP_OPENED)
        assertEquals(1, attempts)
    }
}
