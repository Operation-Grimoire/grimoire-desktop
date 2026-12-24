package io.grimoire.desktop

import com.sun.net.httpserver.HttpServer
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.sourceIdFor
import io.grimoire.api.source.web.PageListSource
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
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.coroutines.Continuation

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
    fun savingAnIllustrationWritesItsOriginalBytes() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        origin.createContext("/present.png") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        origin.start()
        val online = AtomicBoolean(true)
        val proxy = CoverProxyServer(temp.newFolder().toPath(), online)
        proxy.start()
        try {
            val folder = temp.newFolder().toPath()
            val url = "http://127.0.0.1:${origin.address.port}/present.png"
            saveImage(folder.resolve("a.png"), url, proxy::image)
            assertArrayEquals(bytes, Files.readAllBytes(folder.resolve("a.png")))
            // Shown once, it is stored, so it can be saved offline too, over an older file.
            online.set(false)
            Files.writeString(folder.resolve("b.png"), "old")
            saveImage(folder.resolve("b.png"), url, proxy::image)
            assertArrayEquals(bytes, Files.readAllBytes(folder.resolve("b.png")))
            // An illustration of an imported book is inside the chapter itself.
            saveImage(folder.resolve("c.png"), "data:image/png;base64,AQIDBA==", proxy::image)
            assertArrayEquals(bytes, Files.readAllBytes(folder.resolve("c.png")))

            val missing = runCatching { saveImage(folder.resolve("a.png"), "$url?missing", proxy::image) }.exceptionOrNull()
            assertEquals("Could not load this image", missing?.message)
            assertArrayEquals(bytes, Files.readAllBytes(folder.resolve("a.png")))
            val unwritable = runCatching { saveImage(folder.resolve("gone/a.png"), url, proxy::image) }.exceptionOrNull()
            assertEquals("Could not save the image to a.png", unwritable?.message)
            assertEquals(setOf("a.png", "b.png", "c.png"), folder.toFile().list().orEmpty().toSet())
        } finally {
            proxy.stop()
            origin.stop(0)
        }
    }

    @Test
    fun readerSaveReleasesFailedAttemptsAndReopensAfterAnAmbiguousCommit() = runBlocking {
        val key = NovelKey(sourceIdFor("io.grimoire.extension.queuefixture"), "/story")
        val chapter = Chapter("/first", "First", 0L, 1f)
        val chapterKey = ChapterKey(key, chapter.url)
        val cancelCache = AtomicBoolean(true)
        val failureBoundary = AtomicReference<StorageCheckpoint?>()
        lateinit var library: LocalLibrary
        library = LocalLibrary(temp.newFolder().toPath(), checkpoint = { boundary ->
            // Only the chapter write makes its body visible inside this transaction.
            if (failureBoundary.get() == boundary && library.downloaded(chapterKey) != null &&
                failureBoundary.compareAndSet(boundary, null)) {
                error("Injected chapter write failure")
            }
        })
        library.use {
            library.remember(key, Novel(key.url, "Story", Language.EN), listOf(chapter))
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true), cacheImages = {
                if (cancelCache.get()) throw CancellationException("The illustration load was interrupted")
            })
            val receipt = DownloadRepository(DesktopDownloadDao(library))
            suspend fun failedItem(message: String): QueuedDownload {
                val snapshot = withTimeout(5_000) {
                    model.state.first {
                        !it.busy && model.clientState(it).downloadQueue.items.singleOrNull()?.error == message &&
                            library.extensionRead { db ->
                                db.query("SELECT active_attempt FROM contents WHERE source_id=? AND novel_url=? AND chapter_url=?",
                                    key.sourceId, key.url, chapter.url) { row -> row.getString(1) }.single() == null
                            }
                    }
                }
                assertEquals(View.READER, snapshot.view)
                assertNull(receipt.currentReceipt(chapterKey))
                assertNull(library.downloaded(chapterKey))
                return model.clientState(snapshot).downloadQueue.items.single()
            }
            try {
                model.load(queueFixtureManifest(temp.newFolder().toPath()))
                val loaded = withTimeout(5_000) { model.state.first { !it.busy } }
                assertTrue(loaded.error, loaded.sources.any { it.sourceId == key.sourceId })
                model.openSaved(checkNotNull(library.book(key)))
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                model.read(chapter)
                val opened = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
                val projection = checkNotNull(opened.projection)

                model.download()
                val interrupted = failedItem("The source interrupted the chapter download")
                assertSame(opened.checkpointLoad, model.state.value.checkpointLoad)

                cancelCache.set(false)
                failureBoundary.set(StorageCheckpoint.BEFORE_COMMIT)
                model.retryQueuedDownload(interrupted.id)
                val failed = failedItem("Could not save this chapter locally")
                assertSame(opened.checkpointLoad, model.state.value.checkpointLoad)
                model.position(chapterKey, 1, 0, projection)
                assertEquals(projection.capture(1), model.state.value.observedAnchor)

                failureBoundary.set(StorageCheckpoint.AFTER_COMMIT)
                model.retryQueuedDownload(failed.id)
                val saved = withTimeout(5_000) {
                    model.state.first { !it.busy && it.view == View.READER && it.checkpointLoad !== opened.checkpointLoad }
                }
                assertNull(failureBoundary.get())
                assertNotNull(receipt.currentReceipt(chapterKey))
                assertEquals(opened.pages, library.downloaded(chapterKey))
                assertEquals(opened.pages, saved.pages)
                assertTrue(checkNotNull(saved.book).favorite)
                assertEquals(0, model.clientState(saved).downloadQueue.failed)
            } finally {
                model.close()
            }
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

/** A source for a model to load: a chapter is two paragraphs, and the details of the novel at `/slow` never come. */
internal fun queueFixtureManifest(directory: Path): Path {
    val pkg = "io.grimoire.extension.queuefixture"
    return sourceFixtureManifest(directory, pkg, "QueueSource", """
        package $pkg;
        import java.util.List;
        import io.grimoire.api.model.lang.Language;
        import io.grimoire.api.model.novel.*;
        import io.grimoire.api.source.SourceInfo;
        import io.grimoire.api.source.web.ChapterListSource;
        import io.grimoire.api.source.web.PageListSource;
        import kotlin.coroutines.Continuation;

        @SourceInfo(name = "Queue Fixture", lang = Language.EN, baseUrl = "https://example.test")
        public final class QueueSource implements PageListSource, ChapterListSource {
            public String getName() { return "Queue Fixture"; }
            public Language getLang() { return Language.EN; }
            @SuppressWarnings({"unchecked", "rawtypes"})
            public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
                if (novel.getUrl().equals("/slow")) return kotlinx.coroutines.DelayKt.delay(600000L, (Continuation) completion);
                return novel;
            }
            public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) { return List.of(); }
            public Object getPageList(Chapter chapter, Continuation<? super List<NovelPage>> completion) {
                return List.of(new NovelPage(0, new PageContent.Text("First paragraph.")),
                               new NovelPage(1, new PageContent.Text("Second paragraph.")));
            }
        }
    """.trimIndent())
}

/** Compiles one Java source class and packs it as an extension a model can load. */
internal fun sourceFixtureManifest(directory: Path, pkg: String, simpleName: String, code: String): Path {
    val className = "$pkg.$simpleName"
    val classEntry = className.replace('.', '/') + ".class"
    val source = Files.writeString(directory.resolve("$simpleName.java"), code)
    val compilerPath = listOf(PageListSource::class.java, Continuation::class.java, kotlinx.coroutines.Job::class.java)
        .joinToString(File.pathSeparator) { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
    assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
        "-classpath", compilerPath, "-d", directory.toString(), source.toString()))
    val jar = directory.resolve("source.jar")
    val metadata = Manifest().apply {
        mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        mainAttributes.putValue("Grimoire-Extension-Format", "1")
        mainAttributes.putValue("Grimoire-Source-Package", pkg)
        mainAttributes.putValue("Grimoire-Source-Class", className)
        mainAttributes.putValue("Grimoire-Version-Code", "1")
        mainAttributes.putValue("Grimoire-Version-Name", "1.0")
        mainAttributes.putValue("Grimoire-Source-Version-Code", "1")
        mainAttributes.putValue("Grimoire-Core-Api", "1.6")
        mainAttributes.putValue("Grimoire-Host-Libraries", "")
    }
    JarOutputStream(Files.newOutputStream(jar), metadata).use {
        // Nested classes are files of their own.
        val classes = Files.newDirectoryStream(directory.resolve(classEntry).parent, "*.class").use { files -> files.toList() }
        for (file in classes.sorted()) {
            it.putNextEntry(JarEntry(classEntry.substringBeforeLast('/') + "/" + file.fileName))
            Files.copy(file, it)
            it.closeEntry()
        }
    }
    return Files.writeString(directory.resolve("source.properties"), """
        source.file=source.jar
        source.sha256=${sha256(Files.readAllBytes(jar))}
        source.package=$pkg
        source.class=$className
        source.versionCode=1
        source.versionName=1.0
        source.sourceVersionCode=1
        source.coreApi=1.6
    """.trimIndent())
}
