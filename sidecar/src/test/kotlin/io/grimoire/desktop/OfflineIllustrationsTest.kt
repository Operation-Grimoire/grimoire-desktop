package io.grimoire.desktop

import com.sun.net.httpserver.HttpServer
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

class OfflineIllustrationsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun htmlLoginResponseIsRejectedAndNeverCached() = runBlocking {
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        origin.createContext("/chapter.png") { exchange ->
            val html = "<html>Sign in first</html>".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        origin.start()
        val directory = temp.newFolder()
        val proxy = CoverProxyServer(directory.toPath(), AtomicBoolean(true))
        proxy.start()
        try {
            val url = "http://127.0.0.1:${origin.address.port}/chapter.png"
            val failure = runCatching { proxy.cacheChapterImages(listOf(NovelPage(0, PageContent.Image(url)))) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertNull(proxy.cachedEpubImage(url))
            assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
        } finally {
            proxy.stop()
            origin.stop(0)
        }
    }

    @Test
    fun chapterImageIsAvailableOfflineAfterRestartWithoutHavingBeenViewed() = runBlocking {
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val online = AtomicBoolean(true)
        val cache = temp.newFolder().toPath()
        val bytes = byteArrayOf(1, 2, 3, 4)
        origin.createContext("/chapter.png") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        origin.start()
        val url = "http://127.0.0.1:${origin.address.port}/chapter.png"
        val initial = CoverProxyServer(cache, online)
        initial.start()
        try {
            initial.cacheChapterImages(listOf(NovelPage(0, PageContent.Image(url))))
        } finally {
            initial.stop()
            origin.stop(0)
        }
        online.set(false)
        val restarted = CoverProxyServer(cache, online)
        val address = restarted.start()
        try {
            val encoded = URLEncoder.encode(url, Charsets.UTF_8)
            val connection = URI("$address/cover?url=$encoded").toURL().openConnection()
            assertEquals("image/png", connection.contentType)
            assertArrayEquals(bytes, connection.getInputStream().use { it.readBytes() })
            assertArrayEquals(bytes, restarted.cachedEpubImage(url)?.bytes)
        } finally {
            restarted.stop()
        }
    }
}
