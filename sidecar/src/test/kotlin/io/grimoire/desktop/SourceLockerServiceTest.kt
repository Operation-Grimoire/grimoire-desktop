package io.grimoire.desktop

import com.sun.net.httpserver.HttpServer
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real service and two independent desktop stores. Only object storage is simulated. */
class SourceLockerServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private val uploads = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var loseUploads = 0
    private val blobs = ConcurrentHashMap<String, ByteArray>()
    private val port = ServerSocket(0).use { it.localPort }
    private lateinit var storage: HttpServer
    private lateinit var db: File
    private var process: Process? = null
    private lateinit var token: String
    private val session = object : SyncSession {
        override val endpoint = "http://127.0.0.1:$port"
        override val accountId = "owner"
        override suspend fun idToken(forceRefresh: Boolean) = token
    }
    private val installs = mutableListOf<Install>()

    @Before fun start() {
        Assume.assumeNotNull(LocalSyncService.binary)
        db = File(temp.root, "service.sqlite")
        storage = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        storage.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val copy = it.requestHeaders.getFirst("x-amz-copy-source")
                if (copy != null) {
                    blobs[path] = blobs.getValue(java.net.URI(copy).path)
                    val result = "<CopyObjectResult/>".toByteArray()
                    it.sendResponseHeaders(200, result.size.toLong())
                    it.responseBody.write(result)
                    return@use
                }
                if (it.requestMethod == "DELETE") {
                    blobs.remove(path)
                    it.sendResponseHeaders(204, -1)
                    return@use
                }
                if (it.requestMethod == "PUT") {
                    val bytes = it.requestBody.readBytes()
                    check(it.requestHeaders.getFirst("x-amz-checksum-sha256") ==
                        java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
                    if (uploads.incrementAndGet() > loseUploads) blobs[path] = bytes
                    it.sendResponseHeaders(200, -1)
                    return@use
                }
                val data = blobs[path]
                if (data == null) it.sendResponseHeaders(404, -1) else {
                    it.responseHeaders.set("Content-Length", data.size.toString())
                    it.responseHeaders.set("ETag", "\"test\"")
                    val get = it.requestMethod == "GET"
                    it.sendResponseHeaders(200, if (get) data.size.toLong() else -1)
                    if (get) it.responseBody.write(data)
                }
            }
        }
        storage.start()
        restart()
    }

    private fun stop() {
        process?.let {
            it.destroy()
            if (!it.waitFor(5, TimeUnit.SECONDS)) it.destroyForcibly().waitFor()
        }
    }

    @After fun close() = runBlocking {
        try {
            installs.forEach { it.client.close(); it.model.close(); it.library.close() }
        } finally {
            stop()
            if (::storage.isInitialized) storage.stop(0)
        }
    }

    private fun restart(enabled: Boolean = true, plan: String? = null) {
        stop()
        if (plan != null) DriverManager.getConnection("jdbc:sqlite:$db").use { sql ->
            val account = sql.query("SELECT item_json FROM LocalAccounts") { JSONObject(it.getString(1)) }.single()
            val paid = plan == "paid"
            account.getJSONObject("billingStatus").put("S", if (paid) "active" else "trialing")
            account.getJSONObject("currentPeriodEnd").put("N", (System.currentTimeMillis() + if (paid) 86400000 else -86400000).toString())
            val json = account.toString()
            sql.execute("UPDATE LocalAccounts SET item_json=?,item_size=?", json, json.length)
        }
        val file = File(temp.newFolder(), "token")
        val builder = ProcessBuilder(LocalSyncService.binary!!.absolutePath)
        builder.environment().putAll(mapOf(
            "GRIMOIRE_DEV_DB" to db.absolutePath, "GRIMOIRE_DEV_SUBJECT" to "test-user",
            "GRIMOIRE_DEV_TOKEN_FILE" to file.absolutePath, "CRUCIBLE_ADDR" to "127.0.0.1:$port",
            "GRIMOIRE_SYNC_FEATURES" to "packing,chapterMarks,pushCursor,blocks,actions,extensions" +
                if (enabled) ",sourceBookFiles" else "",
            "BOOK_LOCKER_R2_ENDPOINT" to "http://127.0.0.1:${storage.address.port}",
            "BOOK_LOCKER_R2_BUCKET" to "books", "BOOK_LOCKER_R2_ACCESS_KEY_ID" to "fixture",
            "BOOK_LOCKER_R2_SECRET_ACCESS_KEY" to "fixture"))
        process = builder.redirectErrorStream(true).redirectOutput(File(temp.root, "service.log")).start()
        repeat(300) {
            if (file.isFile && runCatching { Socket("127.0.0.1", port).close() }.isSuccess) {
                token = file.readText().trim()
                return
            }
            check(process!!.isAlive)
            Thread.sleep(50)
        }
        error("Service startup timed out")
    }

    private inner class Install : LibraryRows(LocalLibrary(temp.newFolder().toPath())) {
        val online = AtomicBoolean(true)
        val model = desktopReaderModel(library, "test", online)
        val sync = DesktopSync(object : SyncAccounts {
            override val session = MutableStateFlow<SyncSession?>(this@SourceLockerServiceTest.session)
            override suspend fun end(accountId: String) { session.value = null }
        }, library, model, online, "test")
        val books = sync.books
        val client = DesktopSyncClient(library, session, syncDevice("test"), online::get, books = books)
        init { installs += this }
        fun keep(n: Int, path: java.nio.file.Path) {
            val key = save(Book(n))
            library.keepSourceEpub(key, path, "Tale", System.currentTimeMillis(), if (books.automatic) "owner" else null)
        }
        suspend fun view(n: Int) = books.views("owner").getValue("$SOURCE:/n/$n")
        suspend fun pull() { assertEquals(0, client.sync().rejected) }
    }

    private fun epub(edition: String) = temp.newFolder().toPath().resolve("Tale.epub").also { path ->
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun entry(name: String, data: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data.toByteArray())
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            val chapters = 1..17
            val items = chapters.joinToString("") { """<item id="c$it" href="$it.xhtml" media-type="application/xhtml+xml"/>""" }
            val spine = chapters.joinToString("") { """<itemref idref="c$it"/>""" }
            entry("book.opf", """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Tale</dc:title></metadata>
                <manifest>$items</manifest><spine>$spine</spine></package>""")
            chapters.forEach { entry("$it.xhtml", "<html><body><h1>Chapter $it</h1><p>Edition $edition</p></body></html>") }
        }
    }

    @Test fun missingObjectRetriesOnlyOnceAndPreservesLocalBytes() = runBlocking {
        val a = Install()
        a.books.automatic(true)
        loseUploads = 1
        a.keep(6, epub("retry"))
        val retry = a.client.sync()
        assertEquals(BookFileRefusal.Reason.FILE_MISSING, retry.fileRefusals.single().reason)
        assertTrue(a.view(6).inCloud)
        assertEquals(2, uploads.get())
        loseUploads = 10
        a.keep(7, epub("missing"))
        val failed = a.client.sync()
        assertEquals(2, failed.fileRefusals.size)
        a.pull()
        assertEquals(4, uploads.get())
        assertTrue(a.view(7).local && !a.view(7).inCloud)
    }

    @Test fun competingEditionsAndAlternateNames() = runBlocking {
        val a = Install()
        val b = Install()
        for (n in 4..5) {
            val winner = epub("winner")
            val local = if (n == 4) epub("other") else winner
            val key = a.save(Book(n))
            a.pull()
            b.pull()
            b.books.automatic(true)
            b.keep(n, local)
            b.exec("UPDATE novel_files SET fileName='Alternate.epub' WHERE novel_url=?", key.url)
            CloudConnection(session, { true }).use { connection ->
                val engine = SyncEngine("owner", syncDevice("test"), SqlSyncStore(DesktopSyncDatabase(b.library)),
                    HttpSyncRemote(connection.session, connection))
                val remote = HttpBookLocker(connection.session, connection, JdkBookFileTransport())
                assertTrue(b.books.upload("owner", remote) { engine.queue(it) })
                delay(50)
                a.books.automatic(true)
                a.keep(n, winner)
                a.pull()
                val report = b.client.sync()
                if (n == 4) assertTrue(report.fileConflicts.isNotEmpty())
                val sent = uploads.get()
                b.pull()
                assertEquals(0L, b.long("SELECT autoUpload FROM novel_files WHERE novel_url=?", key.url))
                assertEquals(0L, b.long("SELECT manual FROM novel_files WHERE novel_url=?", key.url))
                assertEquals(n == 5, b.view(n).localMatchesCloud)
                assertEquals(sent, uploads.get())
                assertEquals(-1L, Files.mismatch(local, b.library.sourceOriginal(key)!!))
                assertEquals(a.view(n).cloudHash, b.view(n).cloudHash)
                assertTrue(b.view(n).inCloud && b.view(n).local)
                assertFalse(b.books.upload("owner", remote) { error("Re-upload") })
                b.books.deleteDownload(key)
                assertTrue(b.view(n).cloudOnly)
                assertTrue(b.books.download(key.url, key.sourceId))
                assertEquals(-1L, Files.mismatch(winner, b.library.sourceOriginal(key)!!))
            }
        }
    }

    @Test fun originalConsentResumeAndRemoval() = runBlocking {
        val a = Install()
        val b = Install()
        val file = epub("first")
        val hash = Files.newInputStream(file).use(LocalBooks::sha256)
        a.books.automatic(true)
        a.keep(8, epub("cancelled"))
        a.books.automatic(false)
        a.keep(1, file)
        val key = a.key(1)
        val now = System.currentTimeMillis() - 10000
        a.library.markChapters((0..13).map { ChapterKey(key, "/n/1/$it") }, true, now)
        a.library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key,"/n/1/14"), "Tale", "Chapter 15"), now + 1)
        a.pull()
        assertEquals(500000000L, a.books.status.value!!.status.bookStorageLimitBytes)
        assertTrue(a.books.sourceEnabled())
        assertTrue(a.view(1).keptLocal)
        assertTrue(a.view(8).keptLocal && !a.view(8).inCloud)
        a.books.automatic(true)
        a.keep(2, epub("second"))
        a.pull()
        assertTrue(a.view(2).inCloud)
        assertFalse(a.view(1).inCloud)
        a.books.uploadAgain(key.url, key.sourceId)
        a.pull()
        assertEquals(hash, a.view(1).cloudHash)
        b.pull()
        assertEquals(14, b.view(1).read)
        assertEquals(15, b.view(1).chapter)
        b.model.openSaved(b.library.book(key)!!)
        withTimeout(5000) { b.model.state.first { it.view == View.BOOK && !it.busy } }
        b.online.set(false)
        assertFalse(b.sync.downloadAndRead(key))
        b.online.set(true)
        val live = blobs.keys.single { it.endsWith(hash) && "/pending/" !in it }
        val original = blobs.getValue(live)
        for (bad in listOf(original.copyOf(25), original.reversedArray())) {
            blobs[live] = bad
            assertFalse(b.sync.downloadAndRead(key))
            assertNull(b.library.sourceOriginal(key))
            assertTrue(b.library.book(key)!!.chapters.isEmpty())
        }
        blobs[live] = original
        assertTrue(b.sync.downloadAndRead(key))
        val reader = withTimeout(5000) { b.model.state.first { it.view == View.READER } }
        assertEquals("/n/1/14", reader.chapter?.url)
        assertEquals(-1L, Files.mismatch(file, b.library.sourceOriginal(key)!!))
        assertEquals(14, b.library.book(key)!!.readChapters.size)
        assertFalse(a.books.deleteFromCloud(key.url, key.sourceId, "0".repeat(64)))
        a.pull()
        assertTrue(a.view(1).inCloud)
        restart(false, "paid")
        a.books.invalidateStatus()
        a.pull()
        assertEquals(5000000000L, a.books.status.value!!.status.bookStorageLimitBytes)
        assertFalse(a.books.sourceEnabled())
        a.books.automatic(false)
        val imported = a.library.importLocalBook(parseLocalBook(file), System.currentTimeMillis())
        a.pull()
        assertTrue(a.books.views("owner").getValue(imported.key.url).inCloud)
        assertTrue(a.books.deleteFromCloud(imported.key.url))
        assertNotNull(a.library.importedOriginal(imported.key))
        a.books.automatic(true)
        a.keep(3, epub("third"))
        a.pull()
        assertFalse(a.view(3).inCloud)
        b.pull()
        assertFalse(b.books.sourceEnabled())
        assertTrue(b.books.download("/n/2", key.sourceId))
        assertTrue(a.books.deleteFromCloud("/n/2", key.sourceId, a.view(2).cloudHash))
        val c = Install()
        c.pull()
        restart(true, "ended")
        CloudConnection(session, { true }).use { connection ->
            val locker = HttpBookLocker(connection.session, connection, JdkBookFileTransport())
            assertEquals(0L, locker.status().bookStorageLimitBytes)
            val original = a.library.sourceOriginal(a.key(3))!!
            val file = NovelFile(Files.newInputStream(original).use(LocalBooks::sha256), Files.size(original),
                "epub", "application/epub+zip", "New.epub")
            val refused = runCatching {
                locker.upload(key.sourceId, "/n/3", file, SyncFeatures(sourceBookFiles = true)) { Files.newInputStream(original) }
            }.exceptionOrNull()
            assertTrue("$refused", refused is BookStorageExceededException)
        }
        assertTrue(c.books.download(key.url, key.sourceId))
        assertTrue(c.books.deleteFromCloud(key.url, key.sourceId, hash))
        assertNotNull(a.library.sourceOriginal(key))
        assertNotNull(a.library.sourceOriginal(a.key(3)))
    }

    @Test fun anEndedPlanPausesSyncAndReactivationResumesIt() = runBlocking {
        val a = Install()
        a.save(Book(1))
        a.pull()
        restart(true, "ended")
        a.save(Book(2))
        val refused = runCatching { a.client.sync() }.exceptionOrNull()
        assertTrue("$refused", refused is SyncRemoteException)
        refused as SyncRemoteException
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, refused.failure)
        assertEquals(SyncPause.PLAN_ENDED, refused.pause)
        assertFalse(a.client.reactivated())
        // Nothing was lost on the way: the edit waits, and the next sync sends it.
        restart(true, "paid")
        assertTrue(a.client.reactivated())
        assertEquals(0, a.client.sync().rejected)
        assertFalse(a.client.unsent())
    }
}
