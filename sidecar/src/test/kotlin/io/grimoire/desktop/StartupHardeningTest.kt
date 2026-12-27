package io.grimoire.desktop

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class StartupHardeningTest {
    @get:Rule val temp = TemporaryFolder()

    private fun noopStore() = object : CloudSessionStore {
        override fun read(): String? = null
        override fun write(payload: String) = Unit
        override fun clear() = Unit
    }

    @Test
    fun startupExceptionAfterCoverProxyStartsCleansUpThreadsAndLibraryLock() {
        val dir = temp.newFolder("startup-fail").toPath()
        val store = noopStore()
        val failure = assertThrows(IllegalStateException::class.java) {
            runDaemon(
                mapOf("--data" to dir.toAbsolutePath().toString()),
                readLine = { null },
                writeLine = {},
                sessionStore = store,
                speechStore = store,
                githubCredentials = store,
                cookieKeys = ProcessCookieKeyStore(),
                installProcessHooks = false,
                afterCoverProxyStarted = { throw IllegalStateException("injected post-proxy startup failure") },
            )
        }
        assertEquals("injected post-proxy startup failure", failure.message)

        // The HTTP-Dispatcher thread spawned by CoverProxyServer must have exited once finally ran coverProxy.stop().
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && hasLiveHttpDispatcher()) {
            Thread.sleep(25)
        }
        assertFalse("Expected HTTP-Dispatcher thread to terminate after startup failure", hasLiveHttpDispatcher())

        // The database lock must be released so a subsequent launch can open the library immediately.
        LocalLibrary(dir).use { library ->
            assertTrue(library.historyRecording())
        }

        // Diagnostics must still record the startup crash without leaking the raw exception message.
        val diagnosticsText = Files.readString(dir.resolve("diagnostics.json"))
        assertTrue(diagnosticsText.contains("JVM"))
        assertFalse(diagnosticsText.contains("injected post-proxy startup failure"))
    }

    @Test
    fun subprocessExitsPromptlyOnStartupFailureAfterCoverProxyStarts() {
        val javaHome = Paths.get(System.getProperty("java.home"))
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val javaBin = javaHome.resolve("bin").resolve(exe).toString()
        val dir = temp.newFolder("subprocess-startup-fail").toPath().toAbsolutePath().toString()
        val outputFile = temp.newFile("startup-fail-probe.log")
        val process = ProcessBuilder(
            javaBin,
            "-Djava.awt.headless=true",
            "-cp",
            System.getProperty("java.class.path"),
            StartupFailureExitProbe::class.java.name,
            dir,
        ).redirectErrorStream(true).redirectOutput(outputFile).start()

        val finished = process.waitFor(20, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        val output = outputFile.readText()
        assertTrue("JVM hung as a zombie instead of exiting after startup failure:\n$output", finished)
        assertEquals("Expected non-zero exit code after uncaught startup failure:\n$output", 1, process.exitValue())
        assertTrue("Expected uncaught failure output:\n$output", output.contains("IllegalStateException"))
        assertTrue("Expected startup crash recorded in diagnostics.json", Files.exists(Paths.get(dir, "diagnostics.json")))
    }

    @Test
    fun structuredStartupErrorMarkersClassifyKnownFailuresWithoutLeakingMessages() {
        val locked = LibraryLockedException("Desktop library at /Users/alice/.library.lock is already open")
        assertEquals(ERR_LIBRARY_LOCKED, startupErrorMarker(locked))
        val lockedFormatted = formatRedactedJvmFailure(locked)
        assertTrue(lockedFormatted.contains(ERR_LIBRARY_LOCKED))
        assertFalse(lockedFormatted.contains("/Users/alice"))

        val unsupported = UnsupportedDesktopDatabaseException("Unsupported desktop database in /secret/dir")
        assertEquals(ERR_UNSUPPORTED_DB_VERSION, startupErrorMarker(unsupported))
        val unsupportedFormatted = formatRedactedJvmFailure(unsupported)
        assertTrue(unsupportedFormatted.contains(ERR_UNSUPPORTED_DB_VERSION))
        assertFalse(unsupportedFormatted.contains("/secret/dir"))

        val corrupt = CorruptLibraryException("Desktop storage handoff changed at /secret/library.json")
        assertEquals(ERR_LIBRARY_CORRUPT, startupErrorMarker(corrupt))
        val corruptFormatted = formatRedactedJvmFailure(corrupt)
        assertTrue(corruptFormatted.contains(ERR_LIBRARY_CORRUPT))
        assertFalse(corruptFormatted.contains("/secret/library.json"))

        val generic = IllegalStateException("private token=xyz")
        assertNull(startupErrorMarker(generic))
        val genericFormatted = formatRedactedJvmFailure(generic)
        assertFalse(genericFormatted.contains("GRIMOIRE_ERR_"))
        assertFalse(genericFormatted.contains("token=xyz"))

        // Diagnostics.handler emits the safe marker token while still redacting raw messages.
        val diagnostics = Diagnostics(temp.newFolder("diag-marker").toPath(), "", "dev") { false }
        val stderr = ByteArrayOutputStream()
        diagnostics.handler(null, PrintStream(stderr, true, StandardCharsets.UTF_8))
            .uncaughtException(Thread("private-thread"), locked)
        val logged = stderr.toString(StandardCharsets.UTF_8)
        assertTrue(logged.contains(ERR_LIBRARY_LOCKED))
        assertFalse(logged.contains("/Users/alice"))
        assertFalse(logged.contains("private-thread"))
    }

    @Test
    fun newerSchemaAndCorruptMarkerThrowTypedStartupExceptions() {
        val futureDir = temp.newFolder("future-schema").toPath()
        LocalLibrary(futureDir).use { }
        DriverManager.getConnection("jdbc:sqlite:${futureDir.resolve("library.sqlite")}").use { db ->
            db.execute("PRAGMA user_version=999")
        }
        val futureErr = assertThrows(IllegalArgumentException::class.java) {
            LocalLibrary(futureDir)
        }
        assertEquals(ERR_UNSUPPORTED_DB_VERSION, startupErrorMarker(futureErr))

        val corruptDir = temp.newFolder("corrupt-marker").toPath()
        LocalLibrary(corruptDir).use { }
        Files.writeString(corruptDir.resolve("library.json"), "{not-valid-json")
        val corruptErr = assertThrows(IOException::class.java) {
            LocalLibrary(corruptDir)
        }
        assertEquals(ERR_LIBRARY_CORRUPT, startupErrorMarker(corruptErr))

        // A zero-byte / truncated library.sqlite has application_id=0 and user_version=0;
        // it must be classified as corrupt, NOT as a newer schema version.
        val truncatedDir = temp.newFolder("truncated-sqlite").toPath()
        LocalLibrary(truncatedDir).use { }
        Files.write(truncatedDir.resolve("library.sqlite"), ByteArray(0))
        val truncatedErr = assertThrows(IOException::class.java) {
            LocalLibrary(truncatedDir)
        }
        assertEquals(ERR_LIBRARY_CORRUPT, startupErrorMarker(truncatedErr))
    }

    @Test
    fun resplitTxtBooksSkipsCurrentlyOpenBookAndFlushesPendingPositionsBeforeRekey() {
        val dir = temp.newFolder("resplit-open-book").toPath()
        val txtFile = temp.newFile("sample.txt").toPath()
        Files.writeString(txtFile, "Chapter 1\nHello world\n\nChapter 2\nSecond chapter\n")
        val imported = parseLocalBook(txtFile)

        LocalLibrary(dir).use { library ->
            val saved = library.importLocalBook(imported, 1L)
            val key = saved.key
            // Clear TXT_SPLIT so resplitTxtBooks will attempt to process the imported TXT book.
            library.extensionWrite { db ->
                db.execute("DELETE FROM settings WHERE name='txt_split'")
            }

            // While the book is open before parsing, resplitTxtBooks skips it and leaves txt_split unset.
            assertEquals(0, library.resplitTxtBooks(open = { key }))
            assertNull(
                library.extensionRead { db ->
                    db.query("SELECT value FROM settings WHERE name='txt_split'") { it.getString(1) }.singleOrNull()
                },
            )

            // If the book becomes open while parsing outside the lock, the post-parse recheck skips it too.
            var currentlyOpen: io.grimoire.reading.NovelKey? = null
            assertEquals(
                0,
                library.resplitTxtBooks(open = { currentlyOpen }) { file, name ->
                    currentlyOpen = key
                    parseLocalBook(file, name)
                },
            )
            assertNull(
                library.extensionRead { db ->
                    db.query("SELECT value FROM settings WHERE name='txt_split'") { it.getString(1) }.singleOrNull()
                },
            )

            // A pending position recorded while parsing outside the lock must be flushed BEFORE rekeyBook
            // so the position moves to the chapter's new positional URL instead of staying on the old URL.
            val oldSecondChapter = saved.chapters[1] // "Chapter 2" at <url>/2
            val resplitCount = library.resplitTxtBooks(open = { null }) { file, name ->
                library.position(io.grimoire.reading.ChapterKey(key, oldSecondChapter.url), 1, 20)
                val parsed = parseLocalBook(file, name)
                val prologue = ImportedChapter(
                    title = "Prologue",
                    content = listOf(io.grimoire.api.model.novel.PageContent.Text("Opening")),
                    id = "1",
                )
                val shifted = parsed.chapters.mapIndexed { idx, ch ->
                    ch.copy(id = "${idx + 2}")
                }
                ImportedBook(
                    parsed.novel,
                    listOf(prologue) + shifted,
                    parsed.format,
                    parsed.sha256,
                    parsed.original,
                    parsed.numbering,
                )
            }
            assertEquals(1, resplitCount)
            assertTrue(
                library.extensionRead { db ->
                    db.query("SELECT value FROM settings WHERE name='txt_split'") { it.getString(1) }.isNotEmpty()
                },
            )
            // "Chapter 2" moved from <url>/2 to <url>/3; the flushed position must have been rekeyed to <url>/3.
            assertEquals("${key.url}/3", library.book(key)?.position?.chapterUrl)
        }
    }

    @Test
    fun initialStateJobFailureTriggersFatalHandlerInsteadOfHangingSilently() {
        val dir = temp.newFolder("state-job-fail").toPath()
        val store = noopStore()
        val fatalCalled = CountDownLatch(1)
        val fatalFailure = AtomicReference<Throwable?>()
        val stderrBytes = ByteArrayOutputStream()
        val stderr = PrintStream(stderrBytes, true, StandardCharsets.UTF_8)

        runDaemon(
            mapOf("--data" to dir.toAbsolutePath().toString()),
            readLine = {
                // Simulate stdin staying open until the fatal handler fires.
                fatalCalled.await(10, TimeUnit.SECONDS)
                null
            },
            writeLine = {},
            sessionStore = store,
            speechStore = store,
            githubCredentials = store,
            cookieKeys = ProcessCookieKeyStore(),
            installProcessHooks = false,
            stderr = stderr,
            onFatal = { failure ->
                fatalFailure.set(failure)
                fatalCalled.countDown()
            },
            stateTransformer = { throw IllegalStateException("broken state json secret-value") },
        )

        assertEquals(0L, fatalCalled.count)
        assertEquals("broken state json secret-value", fatalFailure.get()?.message)
        val logged = stderrBytes.toString(StandardCharsets.UTF_8)
        assertTrue("Expected redacted JVM failure on stderr:\n$logged", logged.contains("Uncaught JVM failure"))
        assertFalse("Raw state failure message must not leak:\n$logged", logged.contains("secret-value"))

        val diagnosticsText = Files.readString(dir.resolve("diagnostics.json"))
        assertTrue(diagnosticsText.contains("JVM"))

        // Library lock must have been cleaned up cleanly.
        LocalLibrary(dir).use { library ->
            assertTrue(library.historyRecording())
        }
    }

    @Test
    fun resplitTxtBooksRunsOffPreReadyPathAfterInitialState() {
        val dir = temp.newFolder("async-resplit").toPath()
        val store = noopStore()
        val readySeen = CountDownLatch(1)
        val stateSeen = CountDownLatch(1)
        val resplitStarted = CountDownLatch(1)
        val allowResplitFinish = CountDownLatch(1)
        val resplitFinished = AtomicBoolean(false)
        val allowExit = CountDownLatch(1)
        val lines = LinkedBlockingQueue<JSONObject>()

        val worker = Thread {
            runDaemon(
                mapOf("--data" to dir.toAbsolutePath().toString()),
                readLine = {
                    allowExit.await(15, TimeUnit.SECONDS)
                    null
                },
                writeLine = { raw ->
                    val msg = JSONObject(raw)
                    lines.add(msg)
                    when (msg.optString("type")) {
                        "ready" -> readySeen.countDown()
                        "state" -> stateSeen.countDown()
                    }
                },
                sessionStore = store,
                speechStore = store,
                githubCredentials = store,
                cookieKeys = ProcessCookieKeyStore(),
                installProcessHooks = false,
                resplitTxt = { library, openBook ->
                    resplitStarted.countDown()
                    allowResplitFinish.await(10, TimeUnit.SECONDS)
                    val count = library.resplitTxtBooks(open = openBook)
                    resplitFinished.set(true)
                    count
                },
            )
        }
        worker.start()
        try {
            // Both ready and the initial state must arrive even while resplitTxt is blocked.
            assertTrue("Expected ready before resplitTxt finishes", readySeen.await(10, TimeUnit.SECONDS))
            assertTrue("Expected initial state before resplitTxt finishes", stateSeen.await(10, TimeUnit.SECONDS))
            assertFalse("resplitTxt must not have blocked pre-ready startup", resplitFinished.get())
            assertTrue("Expected background resplitTxt to start after initial state", resplitStarted.await(10, TimeUnit.SECONDS))
            allowResplitFinish.countDown()
        } finally {
            allowResplitFinish.countDown()
            allowExit.countDown()
            worker.join(15_000)
        }
        assertFalse("Daemon thread should have exited cleanly", worker.isAlive)
        assertTrue("Expected background resplitTxt to finish", resplitFinished.get())
    }

    companion object {
        private fun hasLiveHttpDispatcher(): Boolean =
            Thread.getAllStackTraces().keys.any { thread ->
                thread.isAlive && !thread.isDaemon && thread.name == "HTTP-Dispatcher"
            }
    }
}

/**
 * Subprocess entry point verifying that a post-CoverProxy startup failure exits the JVM naturally
 * (without calling exitProcess), proving runDaemon's cleanup stopped the non-daemon HTTP-Dispatcher thread.
 */
internal object StartupFailureExitProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val store = object : CloudSessionStore {
            override fun read(): String? = null
            override fun write(payload: String) = Unit
            override fun clear() = Unit
        }
        runDaemon(
            mapOf("--data" to args[0]),
            readLine = { null },
            writeLine = {},
            sessionStore = store,
            speechStore = store,
            githubCredentials = store,
            cookieKeys = ProcessCookieKeyStore(),
            installProcessHooks = false,
            afterCoverProxyStarted = { throw IllegalStateException("injected-startup-failure") },
        )
    }
}
