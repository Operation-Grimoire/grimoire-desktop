package io.grimoire.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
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
            fun refused(id: String, reason: String = "Invalid shelf challenge") {
                val error = assertThrows(IllegalStateException::class.java) { model.verifiedShelfUnlock(gate, id) }
                assertEquals(reason, error.message)
                assertFalse(model.state.value.hiddenShelvesUnlocked)
            }
            refused("bogus")
            val busy = gate.challenge()!!
            model.operate { release.await() }
            refused(busy, "Reader operation in progress")
            release.complete(Unit)
            withTimeout(5000) { model.state.first { !it.busy } }
            refused(busy)
            val valid = gate.challenge()!!
            model.verifiedShelfUnlock(gate, valid)
            assertTrue(model.state.value.hiddenShelvesUnlocked)
            model.lockHiddenShelves()
            withTimeout(5000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
            refused(valid)
            val duringRestore = gate.challenge()!!
            model.replaceLibrary { refused(duringRestore, "Library replacement in progress") }
            refused(duringRestore)
        } finally {
            release.complete(Unit)
            model.close()
        }
    }

    @Test fun closingModelRefusesEvenAValidChallenge() = runBlocking {
        val dir = folder.root.toPath()
        val model = desktopReaderModel(LocalLibrary(dir), "1.6.0", AtomicBoolean(false))
        // Keep a valid PIN accessible after the database has closed.
        val gate = ShelfVerification(dir.resolve("pref")) { "record" }
        gate.configure(true, true)
        val id = gate.challenge()!!
        model.close()
        val error = assertThrows(IllegalStateException::class.java) { model.verifiedShelfUnlock(gate, id) }
        assertEquals("Grimoire is closing", error.message)
        assertFalse(model.state.value.hiddenShelvesUnlocked)
        assertFalse(gate.consume(id))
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

    @Test fun deviceFlowRejectsAnUnexpectedVerificationPage() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """{"verification_uri":"https://other.test/login/device","device_code":"private","user_code":"SHOW","expires_in":60}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK")
                .code(200).body(body.toResponseBody()).build()
        }.build()
        val auth = GitHubDevice(this, MemoryStore(), { true }, "client", client)
        yield()
        auth.dispatch("githubStart")
        yield()
        val result = auth.dispatch("githubStatus")
        assertEquals("failed", result.getString("status"))
        assertFalse(result.has("userCode"))
        assertFalse(result.has("verificationUri"))
    }

    @Test fun cancellationNeverPersistsAndSuccessfulFlowKeepsSecretsOutOfRpc() = runTest {
        val store = MemoryStore()
        var polls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (chain.request().url.encodedPath) {
                "/login/device/code" -> """{"device_code":"private","user_code":"SHOW","verification_uri":"$DEVICE_PAGE","expires_in":60}"""
                "/login/oauth/access_token" -> {
                    if (++polls == 1) throw IOException("temporary")
                    """{"access_token":"example"}"""
                }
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
        assertEquals("waiting", auth.dispatch("githubStatus").getString("status"))
        kotlinx.coroutines.delay(5000)
        assertEquals(2, polls)
        val connected = auth.dispatch("githubStatus")
        assertEquals("reader", connected.getString("username"))
        assertFalse(connected.toString().contains("example"))
        assertTrue(store.saved!!.contains("example"))
        auth.dispatch("githubSignOut")
        assertNull(store.saved)
    }

    @Test fun onlyAnonymousFramesAreKeptAndOldReportsArePruned() {
        val dir = folder.root.toPath()
        var tick = 0L
        fun open() = Diagnostics(dir, "", "dev", clock = { tick }) { true }
        val diagnostics = open()
        val stack = "Cookie: secret\nfn@file:///home/person/token=secret:45:6"
        assertEquals("at UI:45:6", uiTrace(stack))
        assertFalse(safeTrace(IllegalStateException(stack)).contains("secret"))
        repeat(10) {
            diagnostics.dispatch("uiCrash", JSONObject().put("stack", stack))
            tick += TimeUnit.MINUTES.toNanos(1)
        }
        val reports = open().dispatch("privacyStatus", JSONObject()).getJSONArray("reports")
        assertEquals(8, reports.length())
        assertFalse(reports.toString().contains("secret"))
        diagnostics.dispatch("clearReports", JSONObject())
        assertEquals(0, open().dispatch("privacyStatus", JSONObject()).getJSONArray("reports").length())
    }

    @Test fun crashConsentAndBurstLimitApplyBeforeUploading() {
        var tick = 0L
        var attempts = 0
        fun app(key: String) = Diagnostics(folder.root.toPath(), key, "dev", clock = { tick }) { attempts++; false }
        val diagnostics = app("A-US-test")
        val consent = JSONObject().put("field", "crashes").put("enabled", true)
        diagnostics.dispatch("privacySet", consent)
        fun crash(line: Int) = diagnostics.dispatch("uiCrash", JSONObject().put("stack", "$line:10"))
        repeat(25) { crash(1) }
        assertEquals(1, attempts)
        repeat(20) { crash(it + 2) }
        assertEquals(8, attempts)
        tick += TimeUnit.MINUTES.toNanos(1)
        val reports = crash(1).getJSONArray("reports")
        assertEquals(9, attempts)
        assertEquals(8, reports.length())
        assertFalse(reports.getString(0).endsWith("UI:1:10"))
        app("").dispatch("uiCrash", JSONObject().put("stack", "27:1"))
        diagnostics.dispatch("privacySet", consent.put("enabled", false))
        crash(42)
        assertEquals(9, attempts)
    }

    @Test fun jvmCrashSurvivesUiBurstAndChainsPreviousHandler() {
        val diagnostics = Diagnostics(folder.root.toPath(), "", "dev", clock = { 0L }) { false }
        repeat(8) { diagnostics.dispatch("uiCrash", JSONObject().put("stack", "$it:1")) }
        val failure = IllegalStateException("sensitive message")
        val thread = Thread.currentThread()
        var forwarded = 0
        val handler = diagnostics.handler(Thread.UncaughtExceptionHandler { actualThread, actualFailure ->
            assertSame(thread, actualThread)
            assertSame(failure, actualFailure)
            forwarded++
        })
        repeat(2) { handler.uncaughtException(thread, failure) }
        assertEquals(2, forwarded)
        val reports = diagnostics.dispatch("privacyStatus", JSONObject()).getJSONArray("reports")
        assertEquals(8, reports.length())
        assertTrue(reports.getString(6).contains("· UI"))
        assertTrue(reports.getString(7).contains("· JVM"))
        assertFalse(reports.toString().contains("sensitive message"))
    }

    @Test fun missingHandlerStillLogsRedactedFailureWhenDiskIsUnavailable() {
        val dir = folder.newFolder().toPath()
        val diagnostics = Diagnostics(dir, "", "dev") { false }
        Files.delete(dir)
        val bytes = ByteArrayOutputStream()
        val handler = diagnostics.handler(null, PrintStream(bytes))
        handler.uncaughtException(Thread("private thread"), IllegalStateException("sensitive message"))
        val log = bytes.toString()
        assertTrue(log.contains("java.lang.IllegalStateException"))
        assertTrue(log.contains("SystemSettingsTest"))
        assertFalse(log.contains("sensitive message"))
        assertFalse(log.contains("private thread"))

        class SensitiveSourceException : RuntimeException("private detail")
        bytes.reset()
        handler.uncaughtException(Thread.currentThread(), SensitiveSourceException())
        val redacted = bytes.toString()
        assertTrue(redacted.contains("Uncaught JVM failure (Throwable)"))
        assertFalse(redacted.contains("SensitiveSourceException"))
        assertFalse(redacted.contains("private detail"))
    }

    @Test fun failedConsentWriteLeavesAnalyticsOff() {
        val dir = folder.newFolder().toPath()
        val diagnostics = Diagnostics(dir, "A-EU-test", "dev") { error("unexpected analytics request") }
        Files.delete(dir)
        assertThrows(IOException::class.java) {
            diagnostics.dispatch("privacySet", JSONObject().put("field", "analytics").put("enabled", true))
        }
        assertFalse(diagnostics.dispatch("privacyStatus", JSONObject()).getBoolean("analytics"))
        diagnostics.track(Usage.APP_OPENED)
    }

    @Test fun optingOutCancelsTheActiveCrashUpload() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            throw IOException("test transport")
        }.build()
        val diagnostics = Diagnostics(folder.root.toPath(), "A-EU-test", "dev", clientFactory = { client }) { true }
        val consent = JSONObject().put("field", "crashes").put("enabled", true)
        try {
            diagnostics.dispatch("privacySet", consent)
            diagnostics.dispatch("uiCrash", JSONObject().put("stack", "19:3"))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val call = client.dispatcher.runningCalls().single()
            assertFalse(call.isCanceled())
            diagnostics.dispatch("privacySet", consent.put("enabled", false))
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
            client.dispatcher.executorService.shutdown()
        }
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
