package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.DriverManager
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class StartupDefaultsAndCoverProxyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun coverProxyBindsIpv4LoopbackAndAnswersRequests() {
        val proxy = CoverProxyServer(temp.newFolder("cover-cache").toPath(), AtomicBoolean(false))
        val baseUrl = proxy.start()
        try {
            assertTrue("Expected http://127.0.0.1:<port>, got $baseUrl", Regex("""http://127\.0\.0\.1:\d+""").matches(baseUrl))
            assertEquals(400, getStatus("$baseUrl/cover"))
            assertEquals(400, getStatus("$baseUrl/cover?url=ftp%3A%2F%2Fexample.com%2Fa.jpg"))
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun coverProxyStaysReachableOnIpv4WhenPreferIPv6AddressesIsSystem() {
        val javaHome = Paths.get(System.getProperty("java.home"))
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val javaBin = javaHome.resolve("bin").resolve(exe).toString()
        val cacheDir = temp.newFolder("ipv6-probe-cache").toPath().toAbsolutePath().toString()
        val outputFile = temp.newFile("ipv6-probe.log")
        val process = ProcessBuilder(
            javaBin,
            "-Djava.awt.headless=true",
            "-Djava.net.preferIPv6Addresses=system",
            "-cp",
            System.getProperty("java.class.path"),
            CoverProxyIpv6Probe::class.java.name,
            cacheDir,
        ).redirectErrorStream(true).redirectOutput(outputFile).start()
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        val output = outputFile.readText()
        assertTrue("Probe did not finish in time:\n$output", finished)
        assertEquals("CoverProxyServer probe failed with preferIPv6Addresses=system:\n$output", 0, process.exitValue())
    }

    @Test
    fun freshProfileStartsWithIncognitoOffAndPersistsToggle() {
        val dir = temp.newFolder("fresh-library").toPath()
        assertTrue("ReaderState default should have historyRecording enabled", ReaderState().historyRecording)

        LocalLibrary(dir).use { library ->
            assertTrue("Fresh LocalLibrary should have history recording enabled (Incognito off)", library.historyRecording())
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(false))
            try {
                assertTrue("Fresh ReaderModel should start with Incognito off", model.state.value.historyRecording)
                library.setHistoryRecording(false)
                assertFalse(library.historyRecording())
            } finally {
                runBlocking { model.close() }
            }
        }

        // Reopen: explicit Incognito ON ("0") must persist.
        LocalLibrary(dir).use { library ->
            assertFalse("Explicit Incognito ON must persist across restarts", library.historyRecording())
            library.setHistoryRecording(true)
            assertTrue(library.historyRecording())
        }

        // Reopen: explicit Incognito OFF ("1") must persist.
        LocalLibrary(dir).use { library ->
            assertTrue(library.historyRecording())
        }
    }

    @Test
    fun upgradingPreV22LibraryPreservesExistingIncognitoDefault() {
        // Upgraded pre-v22 library that never wrote record_opened_history ran with Incognito ON.
        val untouchedDir = temp.newFolder("upgraded-default-incognito").toPath()
        LocalLibrary(untouchedDir).use { }
        DriverManager.getConnection("jdbc:sqlite:${untouchedDir.resolve("library.sqlite")}").use { db ->
            db.execute("DELETE FROM settings WHERE name='record_opened_history'")
            db.execute("PRAGMA user_version=21")
        }
        LocalLibrary(untouchedDir).use { library ->
            assertFalse("Upgraded pre-v22 library without a row must keep Incognito ON", library.historyRecording())
            assertEquals(DESKTOP_SCHEMA_VERSION, library.extensionRead { it.query("PRAGMA user_version") { r -> r.getLong(1) }.single() })
        }

        // Upgraded pre-v22 library that explicitly enabled recording ("1") keeps recording ON.
        val optedInDir = temp.newFolder("upgraded-opted-in").toPath()
        LocalLibrary(optedInDir).use { library ->
            library.setHistoryRecording(true)
        }
        DriverManager.getConnection("jdbc:sqlite:${optedInDir.resolve("library.sqlite")}").use { db ->
            db.execute("PRAGMA user_version=21")
        }
        LocalLibrary(optedInDir).use { library ->
            assertTrue("Upgraded pre-v22 library with '1' must keep recording ON", library.historyRecording())
            assertEquals(DESKTOP_SCHEMA_VERSION, library.extensionRead { it.query("PRAGMA user_version") { r -> r.getLong(1) }.single() })
        }
    }

    @Test
    fun mirrorTreatsMissingHistorySettingAsIncognitoOff() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/fresh")
        val novel = Novel(key.url, "Fresh Story", Language.EN, initialized = true)
        val chapters = listOf(Chapter("/c/1", "Chapter 1", 0L, 1f))

        val sender = LocalLibrary(temp.newFolder("sender").toPath())
        val freshReceiver = LocalLibrary(temp.newFolder("receiver").toPath())
        try {
            sender.remember(key, novel, chapters)
            sender.favorite(key, true)
            freshReceiver.remember(key, novel, chapters)
            freshReceiver.favorite(key, true)
            // Confirm neither fresh DB has a record_opened_history row yet.
            assertTrue(freshReceiver.historyRecording())
            assertEquals(
                emptyList<String>(),
                freshReceiver.extensionRead { db ->
                    db.query("SELECT value FROM settings WHERE name='record_opened_history'") { it.getString(1) }
                },
            )

            // Seed a stale privatePlace marker on the receiver while Incognito is NOT turned on (row absent).
            freshReceiver.position(ChapterKey(key, "/c/1"), 0, 0, portable = PortableChapterProgress(0.25, 1, 0, privatePlace = true), recording = false)
            freshReceiver.flush()

            val senderDb = DesktopSyncDatabase(sender)
            val senderMirror = DesktopLibraryMirror(Random(1))
            val senderEngine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(senderDb, senderMirror), service.remote, random = Random(2))
            senderDb.transaction { senderMirror.install(it) }
            assertEquals(0, senderEngine.sync().rejected)

            val receiverDb = DesktopSyncDatabase(freshReceiver)
            val receiverMirror = DesktopLibraryMirror(Random(3))
            val receiverEngine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(receiverDb, receiverMirror), service.remote, random = Random(4))
            receiverDb.transaction { receiverMirror.install(it) }
            assertEquals(0, receiverEngine.sync().rejected)

            // Sender pushes progress 0.70 (recording is ON by default on fresh sender too!).
            sender.position(ChapterKey(key, "/c/1"), 0, 0, portable = PortableChapterProgress(0.70, 1, 0))
            sender.flush()
            assertEquals(0, senderEngine.sync().rejected)

            // Fresh receiver (missing settings row => Incognito OFF) applies synced progress into portableProgress.
            assertEquals(0, receiverEngine.sync().rejected)
            assertEquals(0.70, freshReceiver.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
            assertEquals(0.70, freshReceiver.book(key)!!.portableProgress["/c/1"]!!.fraction, 1e-6)

            // Now turn Incognito ON ("0") and record a private place; subsequent sync keeps the private place on disk.
            freshReceiver.setHistoryRecording(false)
            freshReceiver.position(ChapterKey(key, "/c/1"), 0, 0, portable = PortableChapterProgress(0.40, 1, 0, privatePlace = true), recording = false)
            freshReceiver.flush()
            sender.position(ChapterKey(key, "/c/1"), 0, 0, portable = PortableChapterProgress(0.85, 1, 0))
            sender.flush()
            assertEquals(0, senderEngine.sync().rejected)
            assertEquals(0, receiverEngine.sync().rejected)
            assertEquals(0.85, freshReceiver.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
            assertEquals(0.40, freshReceiver.book(key)!!.portableProgress["/c/1"]!!.fraction, 1e-6)
            assertTrue(freshReceiver.book(key)!!.portableProgress["/c/1"]!!.privatePlace)
        } finally {
            sender.close()
            freshReceiver.close()
        }
    }

    companion object {
        internal fun getStatus(uri: String): Int {
            val connection = URI(uri).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            return try {
                connection.responseCode
            } finally {
                connection.disconnect()
            }
        }
    }
}

/** Subprocess entry point so `java.net.preferIPv6Addresses=system` is read before `InetAddress` initializes. */
internal object CoverProxyIpv6Probe {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = Paths.get(args[0])
        Files.createDirectories(dir)
        val proxy = CoverProxyServer(dir, AtomicBoolean(false))
        val baseUrl = proxy.start()
        try {
            check(baseUrl.startsWith("http://127.0.0.1:")) { "Unexpected baseUrl: $baseUrl" }
            val status = StartupDefaultsAndCoverProxyTest.getStatus("$baseUrl/cover")
            check(status == 400) { "Expected HTTP 400 from $baseUrl/cover, got $status" }
        } finally {
            proxy.stop()
        }
    }
}
