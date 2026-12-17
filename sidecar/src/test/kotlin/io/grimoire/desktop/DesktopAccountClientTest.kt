package io.grimoire.desktop

import io.grimoire.reading.sync.AccountStatus
import io.grimoire.reading.sync.AccountSummary
import io.grimoire.reading.sync.AccountUsage
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/** [DesktopAccountClient] over the connection sync uses, against a server on this computer. */
class DesktopAccountClientTest {
    @get:Rule val server = MockWebServer()

    private val opened = ArrayList<AutoCloseable>()
    private val asked = ArrayList<Boolean>()
    private var online = true

    @After fun close() = opened.forEach { it.close() }

    private fun client(deviceId: String? = KNOWN): DesktopAccountClient {
        val session = SyncSession("acct_a", "http://localhost:${server.port}", "reader@example.test") { force ->
            asked += force
            if (force) "renewed" else "t-1"
        }
        val connection = CloudConnection(session) { online }.also { opened += it }
        return DesktopAccountClient(connection, syncDevice("1.2.3", "Linux")) { deviceId }
    }

    private fun <T> ask(deviceId: String? = KNOWN, request: suspend DesktopAccountClient.() -> T): T =
        runBlocking { client(deviceId).request() }

    private fun failure(deviceId: String? = KNOWN, request: suspend DesktopAccountClient.() -> Unit): SyncFailure = try {
        ask(deviceId, request)
        throw AssertionError("No failure")
    } catch (failure: SyncRemoteException) {
        SyncFailure(failure)
    }

    private fun answer(body: String, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    private fun denied(reason: String) = answer("""{"__type":"AccessDeniedException","reason":"$reason"}""", 403)
    private fun taken(): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "No request" }
    private fun lines(): List<String> = List(server.requestCount) { taken() }.map { "${it.method} ${it.path}" }
    private fun page(changes: String, cursor: String, last: Boolean) =
        answer("""{"changes":[$changes],"cursor":"$cursor","upToDate":$last,"serverTime":"2026-12-15T00:00:00Z"}""")

    @Test fun theAccountSaysWhatItHolds() {
        answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",
            "usage":{"novels":12,"chapterStates":345,"categories":4,"sources":2,"devices":3}}}""")
        assertEquals(
            AccountSummary(AccountStatus.ACTIVE, "2026-12-01T00:00:00Z", AccountUsage(12, 345, 4, 2, 3)),
            ask { getAccount() },
        )
        val request = taken()
        assertEquals("GET /v1/account HTTP/1.1", request.requestLine)
        assertEquals("Bearer t-1", request.getHeader("authorization"))
        // The address the user signed in with is for the window, not for the service.
        assertTrue(request.headers.toString(), "reader@" !in request.headers.toString())
        assertNull(request.getHeader("cookie"))
    }

    @Test fun devicesComeInPagesAndOneCanBeRemoved() {
        fun device(id: String, platform: String) =
            """{"id":"$id","platform":"$platform","appVersion":"1.0","createdAt":"2026-12-01T00:00:00Z"}"""
        answer("""{"devices":[${device(KNOWN, "desktop_linux")}],"nextToken":"a+b/c"}""")
        answer("""{"devices":[${device("dev_other", "something_new")}]}""")
        answer("", 204)
        runBlocking {
            val client = client()
            val first = client.listDevices()
            assertEquals(client.thisDevice(), first.devices.single().id)
            assertEquals(SyncDevice.Platform.DESKTOP_LINUX, first.devices.single().platform)
            val second = client.listDevices(first.nextToken)
            assertNull(second.devices.single().platform)
            assertNull(second.nextToken)
            client.deleteDevice("dev_other")
        }
        assertEquals(
            listOf("GET /v1/devices?maxResults=50", "GET /v1/devices?maxResults=50&nextToken=a%2Bb%2Fc", "DELETE /v1/devices/dev_other"),
            lines(),
        )
    }

    @Test fun aRefusedSignInIsRenewedOnceHereToo() {
        denied("unauthenticated")
        answer("", 204)
        ask { deleteAccount() }
        assertEquals(listOf(false, true), asked)
        assertEquals(listOf("Bearer t-1", "Bearer renewed"), List(2) { taken().getHeader("authorization") })

        denied("unauthenticated")
        answer("", 401)
        assertEquals(SyncFailure(RemoteFailure.SIGNED_OUT), failure { getAccount() })
        assertEquals(4, server.requestCount)
    }

    @Test fun offlineModeAsksNobody() {
        online = false
        assertEquals(RemoteFailure.UNAVAILABLE, failure { getAccount() }.reason)
        assertEquals(RemoteFailure.UNAVAILABLE, failure { export() }.reason)
        ask { unregister() }
        assertEquals(emptyList<Boolean>(), asked)
        assertEquals(0, server.requestCount)
    }

    @Test fun aRedirectIsNotFollowed() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("location", "/elsewhere"))
        assertEquals(RemoteFailure.UNAVAILABLE, failure { deleteAccount() }.reason)
        assertEquals(listOf("DELETE /v1/account"), lines())
    }

    @Test fun anExportHoldsEveryPageAndKeepsThisDevice() {
        answer("{}")
        page(category("cat_b", "Later", 1), "c1", last = false)
        page(category("cat_a", "Fantasy", 2), "c2", last = true)
        val export = ask { export() }
        assertEquals(listOf("cat_a" to "Fantasy", "cat_b" to "Later"), export.categories.map { it.categoryId to it.name })
        val json = JSONObject(export.toJson())
        assertEquals(1, json.getInt("formatVersion"))
        assertEquals(2, json.getJSONObject("records").getJSONArray("categories").length())
        val requests = List(server.requestCount) { taken() }
        assertEquals(listOf("PUT", "GET", "GET"), requests.map { it.method })
        assertEquals("/v1/devices/$KNOWN", requests[0].path)
        assertTrue(requests.drop(1).all { KNOWN in it.path.orEmpty() })
    }

    @Test fun anExportHoldsChapterLabelsAndWhereToResume() {
        answer("{}")
        val stamp = """"hlc":{"wallMillis":1,"counter":0,"deviceId":"$KNOWN"}"""
        page(
            """{"chapterState":{"chapterId":"chp_a","novelId":"nvl_a","chapterUrl":"/c/1","read":true,"chapterTitle":"One",""" +
                """"chapterNumber":1,"seq":1,$stamp}},""" +
                """{"resume":{"novelId":"nvl_a","chapterId":"chp_a","chapterTitle":"One","chapterNumber":1,"seq":2,$stamp}}""",
            "c1", last = true,
        )
        val export = ask { export() }
        assertEquals(listOf("One" to 1.0), export.chapterStates.map { it.chapterTitle to it.chapterNumber })
        assertEquals(listOf(Triple("nvl_a", "One", 1.0)), export.resumes.map { Triple(it.novelId, it.chapterTitle, it.chapterNumber) })
        val records = JSONObject(export.toJson()).getJSONObject("records")
        assertEquals("One", records.getJSONArray("resumes").getJSONObject(0).getString("chapterTitle"))
        assertEquals("One", records.getJSONArray("chapterStates").getJSONObject(0).getString("chapterTitle"))
    }

    @Test fun anExportFromAComputerThatDoesNotSyncLeavesNoDeviceBehind() {
        answer("{}")
        page("", "c1", last = true)
        answer("", 204)
        ask(deviceId = null) { export() }
        val (put, get, delete) = List(3) { taken() }
        val device = checkNotNull(put.path).substringAfterLast('/')
        assertTrue(device, Regex("dev_[a-z2-7]{26}").matches(device))
        assertTrue(get.path.orEmpty(), device in get.path.orEmpty())
        assertEquals("DELETE /v1/devices/$device", "${delete.method} ${delete.path}")

        // Also when the export fails, and the answer to the removal does not matter.
        answer("{}")
        answer("", 503)
        answer("", 500)
        assertEquals(RemoteFailure.UNAVAILABLE, failure(deviceId = null) { export() }.reason)
        assertEquals(listOf("PUT", "GET", "DELETE"), List(3) { taken() }.map { it.method })
    }

    @Test fun unregisteringIsBestEffort() {
        ask(deviceId = null) { unregister() }
        assertEquals(0, server.requestCount)
        for (status in listOf(204, 500)) {
            answer("", status)
            ask { unregister() }
        }
        assertEquals(List(2) { "DELETE /v1/devices/$KNOWN" }, lines())
    }

    private fun category(id: String, name: String, seq: Int) =
        """{"category":{"categoryId":"$id","name":"$name","order":0,"hidden":false,"seq":$seq,
            "hlc":{"wallMillis":1,"counter":0,"deviceId":"$KNOWN"}}}"""

    private companion object {
        const val KNOWN = "dev_aaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
