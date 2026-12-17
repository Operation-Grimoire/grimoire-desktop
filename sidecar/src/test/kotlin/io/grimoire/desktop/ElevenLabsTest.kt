package io.grimoire.desktop

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.LinkedBlockingQueue
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ElevenLabsTest {
    private val key = UUID.randomUUID().toString()
    private val secrets = object : CloudSessionStore {
        private var value: String? = null
        override fun read() = value
        override fun write(payload: String) { value = payload }
        override fun clear() { value = null }
    }
    private val server = MockWebServer()
    private var online = true
    private fun client() = ElevenLabs(secrets, { online }, server.url("/").toString().dropLast(1))
    private val speech = client()
    private fun rpc(name: String, params: JSONObject = JSONObject()) = runBlocking { speech.prepare("elevenLabs$name", params)() }
    private fun save() = rpc("Set", JSONObject().put("key", key))
    private fun chunk(text: String = "こんにちは") = JSONObject().put("voice", "voice1")
        .put("model", "eleven_multilingual_v2").put("rate", 2).put("text", text)
    private fun mp3() = MockResponse().setHeader("Content-Type", "audio/mpeg").setBody("ID3")

    @After fun close() {
        speech.close()
        server.shutdown()
    }

    @Test fun onlyTheSecretStoreRetainsTheKey() {
        val out = System.out
        val err = System.err
        val logs = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(logs))
            System.setErr(PrintStream(logs))
            assertFalse(rpc("Status").getBoolean("hasElevenLabsApiKey"))
            assertEquals("""{"hasElevenLabsApiKey":true}""", save().toString())
            assertEquals(key, secrets.read())
            client().use {
                val restored = runBlocking { it.prepare("elevenLabsStatus", JSONObject())() }
                assertEquals("""{"hasElevenLabsApiKey":true}""", restored.toString())
            }
            server.enqueue(MockResponse().setResponseCode(401).setBody(key))
            assertEquals("""{"error":"auth"}""", rpc("Test").toString())
            assertFalse(rpc("Clear").getBoolean("hasElevenLabsApiKey"))
            assertNull(secrets.read())
            assertEquals("missing", rpc("Voices").getString("error"))
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
        assertFalse(logs.toString().contains(key))
    }

    @Test fun ranksAccountVoicesAndDiscardsUntrustedMetadata() {
        save()
        server.enqueue(MockResponse().setBody("""{"voices":[
            {"name":"Paid","voice_id":"p","voice_type":"community"},
            {"name":"My voice","voice_id":"a","voice_type":"personal"},
            {"name":"Default","voice_id":"d","voice_type":"default","description":"$key"},
            {"name":"$key","voice_id":"x"},{"name":"bad","voice_id":"../"}
        ]}"""))
        val voices = rpc("Voices").getJSONArray("voices")
        assertEquals(3, voices.length())
        assertTrue(voices.getJSONObject(0).getBoolean("default"))
        assertEquals("a", voices.getJSONObject(1).getString("voiceURI"))
        assertTrue(voices.getJSONObject(2).getBoolean("community"))
        assertFalse(key in voices.toString())
        val request = server.takeRequest()
        assertEquals("/v2/voices?page_size=100", request.path)
        assertEquals(key, request.getHeader("xi-api-key"))
    }

    @Test fun synthesizesClampedMp3AndEvictsOnRotationAndOverflow() {
        save()
        repeat(11) { server.enqueue(mp3()) }
        repeat(2) { assertEquals("SUQz", rpc("Synthesize", chunk()).getString("audio")) }
        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/text-to-speech/voice1", request.path)
        assertEquals(key, request.getHeader("xi-api-key"))
        assertEquals("audio/mpeg", request.getHeader("Accept"))
        val payload = JSONObject(request.body.readUtf8())
        assertEquals("こんにちは", payload.getString("text"))
        assertEquals("eleven_multilingual_v2", payload.getString("model_id"))
        val settings = payload.getJSONObject("voice_settings")
        assertEquals(1.2, settings.getDouble("speed"), 0.0)
        assertEquals(0.5, settings.getDouble("stability"), 0.0)
        assertEquals(0.75, settings.getDouble("similarity_boost"), 0.0)
        repeat(8) { rpc("Synthesize", chunk("other$it")) }
        rpc("Synthesize", chunk())
        assertEquals(10, server.requestCount)
        rpc("Set", JSONObject().put("key", UUID.randomUUID().toString()))
        rpc("Synthesize", chunk())
        assertEquals(11, server.requestCount)
    }

    @Test fun rejectsRedirectsAndMapsProviderErrorsWithoutTheirBodies() {
        save()
        for ((status, expected) in listOf(401 to "auth", 403 to "plan", 429 to "limit", 500 to "request", 302 to "request")) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", server.url("/bad")).setBody(key))
            assertEquals("""{"error":"$expected"}""", rpc("Synthesize", chunk()).toString())
        }
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":{"status":"quota_exceeded"}}"""))
        assertEquals("limit", rpc("Test").getString("error"))
        server.enqueue(MockResponse().setBody("html"))
        assertEquals("request", rpc("Synthesize", chunk()).getString("error"))
        assertEquals("request", rpc("Synthesize", chunk("x".repeat(3501))).getString("error"))
        online = false
        assertEquals("offline", rpc("Voices").getString("error"))
        assertEquals(7, server.requestCount)
    }

    @Test fun cancelStopsQueuedAndInFlightSynthesis() {
        save()
        val queued = speech.prepare("elevenLabsSynthesize", chunk())
        rpc("Cancel")
        assertEquals("cancelled", runBlocking { queued() }.getString("error"))
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = CompletableFuture.supplyAsync { rpc("Synthesize", chunk()) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        rpc("Cancel")
        assertTrue(pending.get(5, TimeUnit.SECONDS).has("error"))
    }

    @get:Rule val folder = TemporaryFolder()

    @Test fun daemonStateAfterKeySaveContainsNoSecret() {
        val responses = LinkedBlockingQueue<String>()
        val transcript = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val account = object : CloudSessionStore {
            override fun read(): String? = null
            override fun write(payload: String) = error("unexpected sign-in")
            override fun clear() {}
        }
        fun awaitFrame(matches: (JSONObject) -> Boolean): JSONObject {
            while (true) {
                val json = JSONObject(responses.poll(10, TimeUnit.SECONDS) ?: error("No daemon response"))
                if (matches(json)) return json
            }
        }
        var step = 0
        runDaemon(mapOf("--data" to folder.root.absolutePath), {
            when (step++) {
                0 -> """{"id":1,"method":"elevenLabsSet","params":{"key":"$key"}}"""
                1 -> {
                    val result = awaitFrame { it.optInt("id") == 1 }.getJSONObject("result")
                    assertTrue(result.getBoolean("hasElevenLabsApiKey"))
                    assertEquals(key, secrets.read())
                    """{"id":2,"method":"offline","params":{"offline":true}}"""
                }
                else -> {
                    awaitFrame { it.optJSONObject("state")?.optBoolean("offline") == true }
                    null
                }
            }
        }, { line ->
            transcript.add(line)
            responses.add(line)
        }, account, secrets, installNetwork = {
            // This test loads no extensions. Leave the process-wide source platform to SourcePageUrlTest.
        })
        assertTrue(transcript.none { key in it })
    }

    @Test fun synthesisWaitsForEarlierKeyChangeWithoutBeingCancelled() = runBlocking {
        val set = speech.prepare("elevenLabsSet", JSONObject().put("key", key))
        val next = speech.prepare("elevenLabsSynthesize", chunk())
        server.enqueue(mp3())
        val pending = async(start = CoroutineStart.UNDISPATCHED) { next() }
        assertFalse(pending.isCompleted)
        assertTrue(set().getBoolean("hasElevenLabsApiKey"))
        assertEquals("SUQz", pending.await().getString("audio"))
        assertEquals(key, server.takeRequest().getHeader("xi-api-key"))
    }

    @Test fun catalogFollowsEncodedTokensAndRanksAcrossPages() {
        save()
        val page = """{"has_more":true,"next_page_token":"a&b","voices":[
            {"voice_id":"p","voice_type":"personal","name":"Personal"}]}"""
        server.enqueue(MockResponse().setBody(page))
        server.enqueue(MockResponse().setBody("""{"has_more":false,"voices":[
            {"voice_id":"d","voice_type":"default","name":"Default"}]}"""))
        val voices = rpc("Voices").getJSONArray("voices")
        assertEquals(2, voices.length())
        assertEquals("d", voices.getJSONObject(0).getString("voiceURI"))
        server.takeRequest()
        val next = server.takeRequest()
        assertEquals("a&b", next.requestUrl!!.queryParameter("next_page_token"))
        assertEquals(key, next.getHeader("xi-api-key"))
        repeat(2) { server.enqueue(MockResponse().setBody(page)) }
        server.enqueue(MockResponse().setBody("""{"voices":[]}"""))
        assertEquals("request", rpc("Voices").getString("error"))
        assertEquals(4, server.requestCount)
    }

    @Test fun invalidKeysCannotReplaceTheSavedKey() {
        val valid = "x".repeat(512)
        assertTrue(rpc("Set", JSONObject().put("key", " $valid\n")).getBoolean("hasElevenLabsApiKey"))
        assertEquals(valid, secrets.read())
        for (invalid in listOf("", "  ", "bad key", "a\nb", "a\u007f", "é", "x".repeat(513))) {
            assertEquals("""{"error":"auth"}""", rpc("Set", JSONObject().put("key", invalid)).toString())
            assertEquals(valid, secrets.read())
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun byteBudgetEvictsLeastRecentlyUsedClipBeforeTheEntryLimit() {
        save()
        val sixMiB = "a".repeat(6 * 1024 * 1024)
        repeat(3) { server.enqueue(mp3().setBody(sixMiB)) }
        server.enqueue(mp3())
        for (text in listOf("a", "b", "a", "c")) {
            assertEquals(8 * 1024 * 1024, rpc("Synthesize", chunk(text)).getString("audio").length)
        }
        assertEquals(3, server.requestCount)
        assertEquals("SUQz", rpc("Synthesize", chunk("b")).getString("audio"))
        assertEquals(4, server.requestCount)
    }

    @Test fun rejectsEmptyAndOversizedResponsesWithoutCachingThem() {
        save()
        for (size in listOf(0, 8 * 1024 * 1024 + 1)) {
            server.enqueue(mp3().setBody("x".repeat(size)))
            assertEquals("request", rpc("Synthesize", chunk()).getString("error"))
        }
        server.enqueue(mp3())
        assertEquals("SUQz", rpc("Synthesize", chunk()).getString("audio"))
        val emptyPage = """{"voices":[]}"""
        server.enqueue(MockResponse().setBody(emptyPage.padEnd(2 * 1024 * 1024 + 1)))
        assertEquals("request", rpc("Voices").getString("error"))
        server.enqueue(MockResponse().setBody(emptyPage.padEnd(2 * 1024 * 1024)))
        assertEquals(0, rpc("Voices").getJSONArray("voices").length())
        assertEquals(5, server.requestCount)
    }
}
