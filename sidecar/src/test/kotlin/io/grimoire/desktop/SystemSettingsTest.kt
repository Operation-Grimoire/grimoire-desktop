package io.grimoire.desktop

import kotlinx.coroutines.test.runTest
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

    @Test fun cancellationNeverPersistsAndSuccessfulFlowKeepsSecretsOutOfRpc() = runTest {
        val store = object : CloudSessionStore {
            var saved: String? = null
            override fun read() = saved
            override fun write(payload: String) { saved = payload }
            override fun clear() { saved = null }
        }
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
        app.dispatch("uiCrash", JSONObject())
        assertEquals(0, attempts)
        app.track(Usage.APP_OPENED)
        assertEquals(1, attempts)
        open("").track(Usage.APP_OPENED)
        app.dispatch("privacySet", settings.put("enabled", false))
        app.track(Usage.APP_OPENED)
        assertEquals(1, attempts)
    }
}
