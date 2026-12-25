package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.HttpBookLocker
import io.grimoire.reading.sync.JdkBookFileTransport
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Collections
import java.util.Random
import java.security.MessageDigest

/**
 * The Book Locker over HTTP ([HttpBookLocker]) as the desktop drives it, against a server on this computer
 * that plays both the service and the store: the upload request and the presigned `PUT` with exactly the
 * headers the store signed, a download whose bytes are checked against the record's SHA-256 before the
 * book is read from them, deleting the cloud copy, and the service's 402 and 403.
 */
class BookLockerHttpTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val server = MockWebServer()

    private val http = OkHttpClient()
    private val service = FakeSyncService()
    private val opened = ArrayList<AutoCloseable>()
    private val requests: MutableList<RecordedRequest> = Collections.synchronizedList(ArrayList())

    @After fun close() {
        opened.asReversed().forEach { it.close() }
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private val url get() = "http://localhost:${server.port}"

    private val session = object : SyncSession {
        override val accountId = "owner"
        override val endpoint get() = url
        override suspend fun idToken(forceRefresh: Boolean): String = "t-1"
    }

    private val locker: BookLockerRemote by lazy {
        HttpBookLocker(session, OkHttpSyncTransport(http), OnlineBookFileTransport({ true }, JdkBookFileTransport()))
    }

    private val dir: Path by lazy { temp.newFolder().toPath() }
    private val library by lazy { LocalLibrary(dir).also { opened += it } }
    private val database by lazy { DesktopSyncDatabase(library) }
    private val mirror = DesktopLibraryMirror(Random(1))
    private val engine by lazy { SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(database, mirror), service.remote, random = Random(2)) }
    private val books by lazy {
        DesktopBookLocker(database, library, object : BookLockers {
            override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T = block(locker)
        }, session = { session })
    }

    private fun sync() = runBlocking {
        database.transaction { LibraryAccount(it).claim("owner"); mirror.install(it) }
        syncWithBookFiles(engine, "owner", books, locker)
    }

    /** What the store holds, and how the service answers. */
    private var stored: ByteArray? = null
    private var served: ByteArray? = null
    private var upload: MockResponse? = null
    private var file: NovelFile? = null

    private fun serve() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.path.orEmpty()
                return when {
                    request.method == "GET" && path == "/v1/account" -> MockResponse().setBody(
                        """{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z","usage":{"novels":1,"chapterStates":0,""" +
                            """"categories":0,"sources":0,"devices":1},"bookLockerEnabled":true,"bookBytes":0,"bookStorageLimitBytes":5000000}}""",
                    )
                    request.method == "POST" && path == "/v1/books/upload" -> upload ?: run {
                        val body = JSONObject(request.body.clone().readUtf8())
                        val sha = body.getString("sha256")
                        MockResponse().setBody(JSONObject()
                            .put("exists", false)
                            .put("uploadUrl", "$url/store/up?X-Amz-Signature=1")
                            .put("expiresAt", "2026-12-01T00:15:00Z")
                            .put("requiredHeaders", JSONObject()
                                .put("Content-Length", body.getLong("size").toString())
                                .put("Content-Type", body.getString("mediaType"))
                                .put("x-amz-checksum-sha256", LocalBooks.checksumHeader(sha))
                                .put("x-amz-meta-novel", body.getString("novelId")))
                            .toString())
                    }
                    request.method == "PUT" && path.startsWith("/store/up") -> {
                        stored = request.body.readByteArray()
                        MockResponse()
                    }
                    request.method == "GET" && path.matches(Regex("/v1/books/[^/]+/download")) -> {
                        val held = file ?: return MockResponse().setResponseCode(404)
                            .setBody("""{"__type":"BookNotFoundException","message":"None"}""")
                        MockResponse().setBody(JSONObject()
                            .put("downloadUrl", "$url/store/down?X-Amz-Signature=2")
                            .put("expiresAt", "2026-12-01T00:15:00Z")
                            .put("file", JSONObject().put("sha256", held.sha256).put("size", held.size).put("format", held.format)
                                .put("mediaType", held.mediaType).put("fileName", held.fileName))
                            .toString())
                    }
                    request.method == "GET" && path.startsWith("/store/down") -> MockResponse().setBody(Buffer().write(served!!))
                    request.method == "DELETE" && path.matches(Regex("/v1/books/[^/]+/file")) -> {
                        val id = path.split('/')[3]
                        val novel = service.record(RecordRef(RecordKind.NOVEL, id)) as SyncRecord.Novel
                        service.clearFile(id)
                        MockResponse().setBody(
                            """{"novel":{"novelId":"$id","sourceId":"-1","novelUrl":"${novel.novelUrl}","inLibrary":true,""" +
                                """"membershipRevision":${novel.membershipRevision},"seq":${novel.seq + 1},""" +
                                """"hlc":{"wallMillis":${novel.hlc.wallMillis},"counter":0,"deviceId":"${novel.hlc.deviceId}"}},"bookBytes":0}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
    }

    private fun txt(): Path = temp.root.toPath().resolve("Notes.txt").also { Files.writeString(it, "Chapter 1\nOne.\n\nChapter 2\nTwo.\n") }

    @Test fun anUploadCarriesExactlyWhatTheStoreSignedAndNeverTheToken() {
        serve()
        val path = txt()
        val bytes = Files.readAllBytes(path)
        val sha = LocalBooks.sha256(bytes.inputStream())
        val book = library.importLocalBook(parseLocalBook(path), 1L)
        sync()

        val prepare = requests.single { it.path == "/v1/books/upload" }
        assertEquals("Bearer t-1", prepare.getHeader("authorization"))
        val asked = JSONObject(prepare.body.readUtf8())
        assertEquals(LocalBooks.novelId(io.grimoire.reading.sync.LocalBookFormat.TXT, sha), asked.getString("novelId"))
        assertEquals(sha, asked.getString("sha256"))
        assertEquals(bytes.size.toLong(), asked.getLong("size"))
        assertEquals("txt", asked.getString("format"))
        assertEquals("text/plain", asked.getString("mediaType"))
        assertEquals("Notes.txt", asked.getString("fileName"))

        val put = requests.single { it.method == "PUT" }
        assertArrayEquals(bytes, stored)
        assertNull(put.getHeader("authorization"))
        assertNull(put.getHeader("cookie"))
        assertEquals(bytes.size.toString(), put.getHeader("Content-Length"))
        assertEquals("text/plain", put.getHeader("Content-Type"))
        assertEquals(Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)), put.getHeader("x-amz-checksum-sha256"))
        assertEquals(LocalBooks.novelId(io.grimoire.reading.sync.LocalBookFormat.TXT, sha), put.getHeader("x-amz-meta-novel"))

        // The service keeps it with the novel, in the same sync.
        val record = service.record(RecordRef(RecordKind.NOVEL, asked.getString("novelId"))) as SyncRecord.Novel
        assertEquals(NovelFile(sha, bytes.size.toLong(), "txt", "text/plain", "Notes.txt"), record.file)
        assertEquals(BookFileView(local = true, inCloud = true, size = bytes.size.toLong()), runBlocking { books.views("owner") }[book.key.url])
    }

    @Test fun aFullLockerAndATakenDownFileAreSaidAndTheLibrarySyncs() {
        serve()
        val book = library.importLocalBook(parseLocalBook(txt()), 1L)
        upload = MockResponse().setResponseCode(402)
            .setBody("""{"__type":"BookStorageExceededException","message":"Full","bookBytes":4999999,"bookStorageLimitBytes":5000000}""")
        assertEquals(0, sync().rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), books.transfers.value[book.key.url])
        assertEquals(4_999_999L, books.status.value?.status?.bookBytes)
        assertTrue(service.live().values.any { it is SyncRecord.Novel && it.novelUrl == book.key.url && it.file == null })

        upload = MockResponse().setResponseCode(403).setBody("""{"__type":"grimoire#BookFileBlockedException","message":"Taken down"}""")
        runBlocking { books.uploadAgain(book.key.url) }
        assertEquals(0, sync().rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.BLOCKED, upload = true), books.transfers.value[book.key.url])
        assertTrue(requests.none { it.method == "PUT" })
    }

    @Test fun http402PlanLimitBookStorageHaltsUploadsAndUpdatesUsageWithoutAutoRetry() {
        var accountBytes: Long? = 4_950_000L
        var accountLimit: Long? = 5_000_000L
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.path.orEmpty()
                return when {
                    request.method == "GET" && path == "/v1/account" -> {
                        val account = JSONObject()
                            .put("status", "active")
                            .put("createdAt", "2026-12-01T00:00:00Z")
                            .put("usage", JSONObject().put("novels", 2).put("chapterStates", 0).put("categories", 0).put("sources", 0).put("devices", 1))
                            .put("bookLockerEnabled", true)
                        accountBytes?.let { account.put("bookBytes", it) }
                        accountLimit?.let { account.put("bookStorageLimitBytes", it) }
                        MockResponse().setBody(JSONObject().put("account", account).toString())
                    }
                    request.method == "POST" && path == "/v1/books/upload" -> upload ?: run {
                        val body = JSONObject(request.body.clone().readUtf8())
                        val sha = body.getString("sha256")
                        MockResponse().setBody(JSONObject()
                            .put("exists", false)
                            .put("uploadUrl", "$url/store/up?X-Amz-Signature=1")
                            .put("expiresAt", "2026-12-01T00:15:00Z")
                            .put("requiredHeaders", JSONObject()
                                .put("Content-Length", body.getLong("size").toString())
                                .put("Content-Type", body.getString("mediaType"))
                                .put("x-amz-checksum-sha256", LocalBooks.checksumHeader(sha))
                                .put("x-amz-meta-novel", body.getString("novelId")))
                            .toString())
                    }
                    request.method == "PUT" && path.startsWith("/store/up") -> MockResponse()
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
        val path1 = temp.root.toPath().resolve("First.txt").also { Files.writeString(it, "Chapter 1\nFirst book.\n") }
        val path2 = temp.root.toPath().resolve("Second.txt").also { Files.writeString(it, "Chapter 1\nSecond book.\n") }
        val book1 = library.importLocalBook(parseLocalBook(path1), 1L)
        val book2 = library.importLocalBook(parseLocalBook(path2), 2L)

        // First sync: PlanLimitException(reason = "book_storage") maps to STORAGE_FULL (never FAILED),
        // updates bookBytes/limitBytes, and halts remaining uploads in the pass.
        upload = MockResponse().setResponseCode(402).setBody(
            """{"__type":"PlanLimitException","reason":"book_storage","message":"Book storage limit reached.","bookBytes":4999990,"bookStorageLimitBytes":5000000}""",
        )
        assertEquals(0, sync().rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), books.transfers.value[book1.key.url])
        assertNull(books.transfers.value[book2.key.url])
        assertEquals(4_999_990L, books.status.value?.status?.bookBytes)
        assertEquals(5_000_000L, books.status.value?.status?.bookStorageLimitBytes)
        assertEquals(1, requests.count { it.path == "/v1/books/upload" })

        // Subsequent background sync while still full does NOT auto-retry book1 or hammer /v1/books/upload with book2.
        accountBytes = 5_000_000L
        assertEquals(0, sync().rejected)
        assertEquals(1, requests.count { it.path == "/v1/books/upload" })
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), books.transfers.value[book1.key.url])
        assertNull(books.transfers.value[book2.key.url])

        // Unknown usage (null bookBytes/bookStorageLimitBytes) also keeps the latch set without hammering /v1/books/upload.
        accountBytes = null
        accountLimit = null
        assertEquals(0, sync().rejected)
        assertEquals(1, requests.count { it.path == "/v1/books/upload" })

        // When GET /v1/account reports room (e.g. after remote deletion or plan upgrade) WITHOUT uploadAgain(),
        // the latch clears automatically so waiting book2 uploads on the next sync while failed book1 waits for manual retry.
        accountBytes = 0L
        accountLimit = 10_000_000L
        upload = null
        assertEquals(0, sync().rejected)
        assertTrue(runBlocking { books.views("owner") }.getValue(book2.key.url).inCloud)
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), books.transfers.value[book1.key.url])

        // Manual retry uploads book1 cleanly too.
        runBlocking { books.uploadAgain(book1.key.url) }
        assertEquals(0, sync().rejected)
        val views = runBlocking { books.views("owner") }
        assertTrue(views.getValue(book1.key.url).inCloud)
        assertTrue(views.getValue(book2.key.url).inCloud)
        assertTrue(books.transfers.value.isEmpty())
    }

    @Test fun aDownloadIsKeptOnlyWhenItsBytesAreTheFileAndThenTheBookIsReadable() {
        serve()
        val path = txt()
        val bytes = Files.readAllBytes(path)
        val novelUrl = "txt:sha256:${LocalBooks.sha256(bytes.inputStream())}"
        val id = LocalBooks.parse(novelUrl)!!.novelId
        file = LocalBooks.file(novelUrl, bytes.size.toLong(), "Notes.txt")
        service.insert(SyncRecord.Novel(id, LocalBooks.SOURCE_ID, novelUrl, true, 1, NovelSnapshot("Notes", null, null, null),
            seq = 0, hlc = Hlc(1_700_000_000_000L, 0, "dev_android"), file = file))
        sync()
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, novelUrl)
        assertTrue(runBlocking { books.views("owner") }.getValue(novelUrl).cloudOnly)

        // The same length, other bytes: not kept, nothing half written left, and the book stays cloud-only.
        served = bytes.copyOf().also { it[0] = 'X'.code.toByte() }
        assertFalse(runBlocking { books.download(novelUrl) })
        assertEquals(BookTransfer.Failed(BookFileProblem.DAMAGED, upload = false), books.transfers.value[novelUrl])
        assertEquals(emptyList<String>(), Files.list(dir.resolve("books")).use { it.map { p -> p.fileName.toString() }.toList() })
        assertTrue(library.book(key)!!.chapters.isEmpty())

        served = bytes
        assertTrue(runBlocking { books.download(novelUrl) })
        assertArrayEquals(bytes, Files.readAllBytes(library.importedOriginal(key)!!))
        assertEquals(listOf("$novelUrl/1", "$novelUrl/2"), library.book(key)!!.chapters.map { it.url })
        val store = requests.filter { it.path.orEmpty().startsWith("/store/down") }
        assertTrue(store.all { it.getHeader("authorization") == null })
        assertTrue(requests.any { it.path == "/v1/books/${id}/download" && it.getHeader("authorization") == "Bearer t-1" })

        // Deleting the cloud copy keeps it here.
        assertTrue(runBlocking { books.deleteFromCloud(novelUrl) })
        assertTrue(requests.any { it.method == "DELETE" && it.path == "/v1/books/$id/file" })
        sync()
        assertEquals(listOf("$novelUrl/1", "$novelUrl/2"), library.book(key)!!.chapters.map { it.url })
        val view = runBlocking { books.views("owner") }.getValue(novelUrl)
        assertTrue(view.local && !view.inCloud && view.keptLocal)
        assertTrue(requests.none { it.method == "PUT" })
    }

    @Test fun observingBookLockerTracksTrialBillingStatusWithoutExtraRequests() {
        assertTrue(parseAccountTrial("""{"account":{"billingStatus":"trialing"}}"""))
        assertTrue(parseAccountTrial("""{"account":{"billingStatus":"TRIALING"}}"""))
        assertFalse(parseAccountTrial("""{"account":{"billingStatus":"active"}}"""))
        assertFalse(parseAccountTrial("""{"account":{"status":"active"}}"""))
        assertFalse(parseAccountTrial("not-json"))

        var billingStatus: String? = "trialing"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.path.orEmpty()
                return when {
                    request.method == "GET" && path == "/v1/account" -> {
                        val account = JSONObject()
                            .put("status", "active")
                            .put("createdAt", "2026-12-01T00:00:00Z")
                            .put("usage", JSONObject().put("novels", 0).put("chapterStates", 0).put("categories", 0).put("sources", 0).put("devices", 1))
                            .put("bookLockerEnabled", true)
                            .put("bookBytes", 0)
                            .put("bookStorageLimitBytes", 500_000_000)
                        billingStatus?.let { account.put("billingStatus", it) }
                        MockResponse().setBody(JSONObject().put("account", account).toString())
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }

        val observingLocker = ObservingBookLocker(session, OkHttpSyncTransport(http), OnlineBookFileTransport({ true }, JdkBookFileTransport()))
        val observingBooks = DesktopBookLocker(database, library, object : BookLockers {
            override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T = block(observingLocker)
        }, session = { session })

        runBlocking {
            database.transaction { LibraryAccount(it).claim("owner"); mirror.install(it) }
            syncWithBookFiles(engine, "owner", observingBooks, observingLocker)
        }
        assertEquals(1, requests.count { it.path == "/v1/account" })
        val trialStatus = observingBooks.status.value!!
        assertTrue(trialStatus.trial)
        assertEquals(500_000_000L, trialStatus.status.bookStorageLimitBytes)
        assertTrue(bookLockerJson(trialStatus.status, emptyMap(), trial = trialStatus.trial).getBoolean("trial"))

        // Switching to a paid plan clears trial cleanly on the next status refresh.
        billingStatus = "active"
        observingBooks.invalidateStatus()
        runBlocking { syncWithBookFiles(engine, "owner", observingBooks, observingLocker) }
        val activeStatus = observingBooks.status.value!!
        assertFalse(activeStatus.trial)
        assertFalse(bookLockerJson(activeStatus.status, emptyMap(), trial = activeStatus.trial).getBoolean("trial"))

        // Omitted billingStatus (e.g. local dev server) defaults to trial = false.
        billingStatus = null
        observingBooks.invalidateStatus()
        runBlocking { syncWithBookFiles(engine, "owner", observingBooks, observingLocker) }
        assertFalse(observingBooks.status.value!!.trial)
    }
}
