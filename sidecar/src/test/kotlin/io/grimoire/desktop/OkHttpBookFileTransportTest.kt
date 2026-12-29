package io.grimoire.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** The Book Locker transfers put one request on the wire each: whoever asks decides whether to ask again. */
class OkHttpBookFileTransportTest {
    private val hits = AtomicInteger()
    private var answer: (com.sun.net.httpserver.HttpExchange) -> Unit = { it.sendResponseHeaders(200, -1); it.close() }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.requestBody.readBytes()
            answer(exchange)
        }
        start()
    }
    private val url get() = "http://127.0.0.1:${server.address.port}/file"
    private val transport = OkHttpBookFileTransport()

    @After fun stop() = server.stop(0)

    private fun put() = runBlocking { transport.put(url, mapOf("Content-Type" to "application/epub+zip"), 3L) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) } }

    @Test fun aPutAnsweredWithATemporaryErrorIsSentOnce() {
        for (status in listOf(503, 408, 429)) {
            hits.set(0)
            answer = { it.responseHeaders.add("Retry-After", "0"); it.sendResponseHeaders(status, -1); it.close() }
            assertEquals(status, put())
            assertEquals("status $status", 1, hits.get())
        }
    }

    @Test fun aRedirectIsNotFollowed() {
        answer = { it.responseHeaders.add("Location", "$url/elsewhere"); it.sendResponseHeaders(307, -1); it.close() }
        assertEquals(307, put())
        assertEquals(1, hits.get())
    }

    @Test fun aBrokenConnectionIsNotRepeated() {
        answer = { it.close() }
        assertThrows(IOException::class.java) { put() }
        assertEquals(1, hits.get())
    }

    @Test fun aSyncRequestMarkedOnceIsNotRepeatedOrRedirected() = runBlocking {
        val sync = OkHttpSyncTransport(okhttp3.OkHttpClient())
        for (status in listOf(503, 408)) {
            hits.set(0)
            answer = { it.responseHeaders.add("Retry-After", "0"); it.sendResponseHeaders(status, -1); it.close() }
            val reply = sync.send(io.grimoire.reading.sync.SyncHttpRequest("POST", url, emptyMap(), "{}", once = true))
            assertEquals(status, reply.status)
            assertEquals("status $status", 1, hits.get())
        }
        hits.set(0)
        answer = { it.close() }
        try { sync.send(io.grimoire.reading.sync.SyncHttpRequest("POST", url, emptyMap(), "{}", once = true)); fail() } catch (_: IOException) {}
        assertEquals(1, hits.get())
    }

    @Test fun cancellingStopsATransferThatIsWaitingForTheOtherEnd() = runBlocking {
        answer = { Thread.sleep(8_000); it.sendResponseHeaders(200, -1); it.close() }
        val started = System.nanoTime()
        val put = launch(kotlinx.coroutines.Dispatchers.IO) {
            transport.put(url, mapOf("Content-Type" to "application/epub+zip"), 3L) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        }
        val get = launch(kotlinx.coroutines.Dispatchers.IO) { transport.get(url) { status, _, _ -> status } }
        delay(400)
        kotlinx.coroutines.withTimeout(3_000) {
            put.cancelAndJoin()
            get.cancelAndJoin()
        }
        assertTrue(put.isCancelled && get.isCancelled)
        assertTrue("stopped at once", (System.nanoTime() - started) / 1_000_000 < 5_000)
    }

    @Test fun aGetIsSentOnceAndHandsOverTheStatus() = runBlocking {
        answer = { it.sendResponseHeaders(503, -1); it.close() }
        assertEquals(503, transport.get(url) { status, _, _ -> status })
        assertEquals(1, hits.get())
    }
}
