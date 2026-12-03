package io.grimoire.desktop

import com.sun.net.httpserver.HttpServer
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.DownloadRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
            proxy.cacheChapterImages(listOf(NovelPage(0, PageContent.Image(url))))
            assertNull(proxy.cachedEpubImage(url))
            assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
        } finally {
            proxy.stop()
            origin.stop(0)
        }
    }

    @Test
    fun missingIllustrationDoesNotPreventChapterSaveOrCachingTheNextImage() = runBlocking {
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bytes = byteArrayOf(1, 2, 3, 4)
        origin.createContext("/missing.png") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        origin.createContext("/present.png") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        origin.start()
        val proxy = CoverProxyServer(temp.newFolder().toPath(), AtomicBoolean(true))
        proxy.start()
        try {
            val base = "http://127.0.0.1:${origin.address.port}"
            val missing = "$base/missing.png"
            val present = "$base/present.png"
            val pages = listOf(PageContent.Text("Readable offline"), PageContent.Image(missing),
                PageContent.Image(present)).mapIndexed(::NovelPage)
            val key = NovelKey(55, "/story")
            val chapter = Chapter("/chapter", "Chapter", 0L, 1f)
            val chapterKey = ChapterKey(key, chapter.url)
            LocalLibrary(temp.newFolder().toPath()).use { library ->
                library.remember(key, Novel(key.url, "Story", Language.EN), listOf(chapter))
                val downloads = DownloadRepository(DesktopDownloadDao(library))
                val attempt = checkNotNull(downloads.claim(chapterKey))
                proxy.cacheChapterImages(pages)
                assertTrue(downloads.commit(attempt, pages) is DownloadCommit.Committed)
                assertEquals(pages, library.downloaded(chapterKey))
            }
            assertNull(proxy.cachedEpubImage(missing))
            assertArrayEquals(bytes, proxy.cachedEpubImage(present)?.bytes)
        } finally {
            proxy.stop()
            origin.stop(0)
        }
    }

    @Test
    fun batchClearsFailedChapterAndSavesTheNextOne() = runBlocking {
        val key = NovelKey(55, "/story")
        val failed = Chapter("/first", "First", 0L, 1f)
        val later = Chapter("/second", "Second", 0L, 2f)
        val pages = listOf(NovelPage(0, PageContent.Text("The second chapter.")))
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.remember(key, Novel(key.url, "Story", Language.EN), listOf(failed, later))
            val model = desktopReaderModel(library, "test", AtomicBoolean(true))
            try {
                val book = checkNotNull(library.book(key))
                val seen = mutableListOf<ChapterDownloadProgress?>()
                val failure = runCatching {
                    model.downloadInto(book, listOf(failed.url, later.url)) { chapter ->
                        seen += model.state.value.chapterDownload
                        if (chapter == failed) error("Chapter pages unavailable")
                        pages
                    }
                }.exceptionOrNull()
                assertEquals(listOf(
                    ChapterDownloadProgress(key, "Story", failed.name, 0, 2),
                    ChapterDownloadProgress(key, "Story", later.name, 1, 2),
                ), seen)
                assertNull(model.state.value.chapterDownload)
                assertTrue(failure is IllegalStateException)
                assertEquals("Could not save 1 chapter: Chapter pages unavailable", failure?.message)
                assertNull(library.downloaded(ChapterKey(key, failed.url)))
                assertNull(library.activeAttempt(ChapterKey(key, failed.url)))
                assertEquals(pages, library.downloaded(ChapterKey(key, later.url)))
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun readerSaveClearsItsClaimOnCancellationAndAnUncommittedWrite() = runBlocking {
        val key = NovelKey(55, "/story")
        val chapter = Chapter("/first", "First", 0L, 1f)
        val chapterKey = ChapterKey(key, chapter.url)
        val pages = listOf(NovelPage(0, PageContent.Text("Already available offline.")))
        val cancelSave = AtomicBoolean(true)
        val failNextCommit = AtomicBoolean(false)
        LocalLibrary(temp.newFolder().toPath(), checkpoint = { checkpoint ->
            if (checkpoint == StorageCheckpoint.BEFORE_COMMIT && failNextCommit.compareAndSet(true, false)) {
                error("Chapter write failed")
            }
        }).use { library ->
            library.remember(key, Novel(key.url, "Story", Language.EN), listOf(chapter))
            val downloads = DownloadRepository(DesktopDownloadDao(library))
            assertTrue(downloads.commit(checkNotNull(downloads.claim(chapterKey)), pages) is DownloadCommit.Committed)
            val receipt = checkNotNull(downloads.currentReceipt(chapterKey))
            val model = desktopReaderModel(library, "test", AtomicBoolean(false), cacheImages = {
                if (cancelSave.get()) throw CancellationException("Save cancelled")
                failNextCommit.set(true)
            })
            try {
                model.openSaved(checkNotNull(library.book(key)))
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                model.read(chapter)
                assertEquals(View.READER, withTimeout(5_000) { model.state.first { !it.busy } }.view)

                model.download()
                val cancelled = withTimeout(5_000) { model.state.first { !it.busy } }
                assertNull(cancelled.error)
                assertNull(cancelled.chapterDownload)
                assertNull(library.activeAttempt(chapterKey))
                assertEquals(receipt, downloads.currentReceipt(chapterKey))

                cancelSave.set(false)
                model.download()
                val failed = withTimeout(5_000) { model.state.first { !it.busy } }
                assertEquals("Chapter write failed", failed.error)
                assertNull(failed.chapterDownload)
                assertNull(library.activeAttempt(chapterKey))
                assertEquals(receipt, downloads.currentReceipt(chapterKey))
                assertEquals(pages, library.downloaded(chapterKey))
            } finally {
                model.close()
            }
        }
    }

    private fun LocalLibrary.activeAttempt(key: ChapterKey): String? = extensionRead { db ->
        db.query("SELECT active_attempt FROM contents WHERE source_id=? AND novel_url=? AND chapter_url=?",
            key.novel.sourceId, key.novel.url, key.url) { it.getString(1) }.single()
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
