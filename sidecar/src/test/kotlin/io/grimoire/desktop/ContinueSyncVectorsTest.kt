package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.place.ContinueRule
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.encodeHlc
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs every timeline of `continue-sync-vectors.json` against Desktop's mirror: two installs of the desktop app share one
 * fake sync service, each with its own clock. The same file is meant for every client of the shared Continue rule.
 */
class ContinueSyncVectorsTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { runCatching { it.close() } }

    private val vectors: JSONObject = JSONObject(
        checkNotNull(javaClass.getResourceAsStream("/continue-sync-vectors.json")) { "continue-sync-vectors.json is missing" }
            .bufferedReader().use { it.readText() },
    )

    @Test fun theFileUsesTheRuleOfContinue() {
        assertEquals(ContinueRule.REREAD_AFTER_MILLIS, vectors.getLong("rereadAfterMillis"))
    }

    @Test fun everyVectorHoldsOnDesktop() = everyVectorHolds(imported = false)

    /** The same timelines with an imported TXT book: it syncs under the source of imported books, not the local one. */
    @Test fun everyVectorHoldsForAnImportedBook() = everyVectorHolds(imported = true)

    private fun everyVectorHolds(imported: Boolean) {
        val failures = ArrayList<String>()
        val all = vectors.getJSONArray("vectors")
        for (i in 0 until all.length()) {
            val vector = all.getJSONObject(i)
            // An imported book's chapters are named by its file, so no link of one is ever shared with another chapter.
            val steps = vector.getJSONArray("steps")
            if (imported && (0 until steps.length()).any { steps.getJSONObject(it).getString("do") == "share" }) continue
            runCatching { Timeline(vector, imported).run() }.onFailure { failures += "${vector.getString("name")}: ${it.message}" }
        }
        assertEquals("Vectors that do not hold:\n" + failures.joinToString("\n"), emptyList<String>(), failures)
    }

    private inner class Timeline(private val vector: JSONObject, imported: Boolean) {
        private val book = vectors.getJSONObject("book")
        private val key = if (imported) NovelKey(ANDROID_LOCAL_SOURCE_ID, IMPORTED) else NovelKey(LibraryRows.SOURCE, book.getString("url"))
        private val novelId = checkNotNull(DesktopLibraryMirror.syncNovelId(key))
        private val outside = vector.optJSONArray("outside")?.let { all -> (0 until all.length()).map(all::getString).toSet() }.orEmpty()

        init {
            // An imported book syncs under the source of imported books on every platform, never under the local one here.
            if (imported) assertEquals(SyncIds.novelId(ImportedBookIdentity.SYNC_SOURCE_ID, IMPORTED), novelId)
        }

        /** The URL of chapter [n]: an imported TXT book's chapters are its numbers under its own URL. */
        private fun url(n: Int) = if (key.sourceId == ANDROID_LOCAL_SOURCE_ID) "${key.url}/$n" else "/c/$n"
        private val now = AtomicLong(BASE)
        private val service = FakeSyncService { now.get() }
        private val devices = LinkedHashMap<String, Device>()

        fun run() {
            for (name in listOf("desktop", "phone")) devices[name] = Device(name, temp.newFolder().toPath()).also { it.setUp() }
            val steps = vector.getJSONArray("steps")
            for (i in 0 until steps.length()) {
                val step = steps.getJSONObject(i)
                if (step.has("at")) now.set(BASE + step.getLong("at") * 1000)
                try {
                    step(step)
                    // The triggers date notes by the real clock: none may be later than the timeline's.
                    for (device in devices.values) device.pinNotes()
                } catch (failure: Throwable) {
                    throw AssertionError("step ${i + 1} ${step}: ${failure.message}", failure)
                }
            }
        }

        private fun step(step: JSONObject) {
            val what = step.getString("do")
            if (what == "expect") return expect(step)
            val name = step.getString("device")
            val device = devices.getValue(name)
            when (what) {
                "open" -> device.open(step.getInt("chapter"), step.optBoolean("incognito"), step.optBoolean("unnoted"), step.optLong("chosenBefore"))
                "read" -> device.read(step.getJSONArray("chapters").ints())
                "scroll" -> device.scroll(step.getInt("chapter"), step.getDouble("fraction"))
                "list" -> device.list(step.getInt("chapters"))
                "sync", "signIn" -> {
                    val before = sentResumes()
                    device.sync()
                    if (step.has("sendsResume")) {
                        assertEquals("$name sends a Resume claim", step.getBoolean("sendsResume"), sentResumes() > before)
                    }
                }
                "fetch" -> device.fetch()
                "collect" -> device.collect()
                "reject" -> device.exec("UPDATE sync_outbox SET rejection = 'vector' WHERE kind = 'RESUME'")
                "hold" -> if (step.optBoolean("releasable")) {
                    // Held for the chapter's link, as a claim of the opening at [since]: released after a `verified` step.
                    val n = step.getInt("chapter")
                    device.exec(
                        "INSERT INTO chapter_holds (source_id, novel_url, chapter_url, kind, reason, provenance, field, account, stamp, payload) " +
                            "VALUES (?, ?, ?, 'edit', 'link', 'vector', 'resume', (SELECT account FROM sync_state WHERE id = 1), ?, ?)",
                        key.sourceId, key.url, url(n), encodeHlc(Hlc(BASE + step.getLong("since") * 1000, 0, "desktop-device")),
                        JSONObject().put("title", "Chapter $n").put("number", n.toDouble()).put("known", false).toString(),
                    )
                } else device.exec(
                    "INSERT INTO chapter_holds (source_id, novel_url, chapter_url, kind, reason, provenance, field) " +
                        "VALUES (?, ?, ?, 'edit', 'link', 'vector', 'resume')",
                    key.sourceId, key.url, url(step.getInt("chapter")),
                )
                "verified" -> device.exec("UPDATE chapter_holds SET reason = 'VERIFY' WHERE kind = 'edit' AND field = 'resume'")
                "share" -> device.exec(
                    "INSERT OR REPLACE INTO chapter_addresses (source_id, novel_url, chapter_url, permanent) VALUES (?, ?, ?, 'SHARED')",
                    key.sourceId, key.url, url(step.getInt("chapter")),
                )
                "signOut" -> device.signOut()
                "remove" -> device.library.favorite(key, false)
                "add", "undo" -> device.library.favorite(key, true)
                "restart" -> devices[name] = device.restart()
                "forgetRepair" -> device.exec("DELETE FROM settings WHERE name LIKE 'continue_follows_account:%'")
                else -> error("Unknown step $what")
            }
        }

        private fun expect(step: JSONObject) {
            if (step.has("account")) {
                val place = service.record(RecordRef(RecordKind.RESUME, novelId)) as? SyncRecord.Resume
                assertEquals("the account's place", chapterId(step.getInt("account")), place?.chapterId)
            }
            step.optJSONObject("continue")?.let { all ->
                for (name in all.keys()) {
                    assertEquals("Continue on $name", url(all.getInt(name)), devices.getValue(name).library.book(key)!!.continueChapter()?.url)
                }
            }
            step.optJSONObject("history")?.let { all ->
                for (name in all.keys()) {
                    assertEquals(
                        "History on $name",
                        all.getJSONArray(name).ints().map(::url),
                        devices.getValue(name).library.openedHistory().map { it.chapter.key.url },
                    )
                }
            }
            step.optJSONObject("held")?.let { all ->
                for (name in all.keys()) assertEquals("Held claims on $name", all.getInt(name), devices.getValue(name).held())
            }
        }

        private fun sentResumes() = service.pushed.count { it is SyncEdit.PutResume }

        private fun chapterId(n: Int) = SyncIds.chapterId(novelId, url(n))

        private fun chapters(name: String): Int = vector.optJSONObject("chapters")?.optInt(name, 0)?.takeIf { it > 0 } ?: book.getInt("chapters")

        private fun label(name: String, n: Int): String = "Chapter $n"

        private inner class Device(val name: String, val dir: Path, private val restarted: Boolean = false) {
            val library = LocalLibrary(dir).also { opened += it }
            private val db = DesktopSyncDatabase(library)
            private val clock = SyncClock.wallOnly { now.get() + skew() }
            private val mirror = DesktopLibraryMirror(Random(++seed), clock = clock)
            private val store = SqlSyncStore(db, mirror)
            private var engine = engine()
            private var installed = restarted

            private fun engine() = SyncEngine("owner", syncDevice("1.0"), store, service.remote, clock = clock, random = Random(++seed))

            private fun skew(): Long = vector.optJSONObject("clocks")?.optLong(name, 0L)?.times(1000) ?: 0L

            fun setUp() {
                library.setHistoryRecording(true)
                list(chapters(name))
                // A device in `outside` has the book stored, but not in its library.
                if (name !in outside) library.favorite(key, true)
                sync()
            }

            /** Lists chapters 1 to [count] here, as a refresh of the book that finds new ones. */
            fun list(count: Int) {
                val list = (1..count).map { Chapter(url(it), label(name, it), 0L, it.toFloat()) }
                library.remember(key, Novel(key.url, "Vectors", Language.EN, initialized = true), list)
                for (chapter in list) {
                    val pages = (0 until 8).map { NovelPage(it, PageContent.Text("Paragraph $it of ${chapter.url} with enough words to fill lines.")) }
                    val payload = encodeChapterContent(pages)
                    val claim = library.claim(ChapterKey(key, chapter.url)) {} ?: continue
                    library.commit(claim, PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
                }
            }

            private fun at() = now.get() + skew()

            /** With [chosenBefore], the chapter was chosen that many milliseconds before History was written and noted. */
            fun open(n: Int, incognito: Boolean, unnoted: Boolean, chosenBefore: Long) {
                val chapter = ChapterKey(key, url(n))
                val at = at()
                val chosen = at - chosenBefore
                if (!incognito) {
                    library.recordOpenedChapter(DesktopOpenedChapter(chapter, "Vectors", label(name, n), knownRead = chapter.url in library.book(key)!!.readChapters), chosen)
                }
                library.selectResumeChapter(chapter)
                library.updateBookMetadata(key) { it.copy(lastReadAt = chosen, resumeOpenedAt = chosen) }
                if (unnoted) exec("DELETE FROM sync_changes WHERE kind = 'resume'")
                else exec("UPDATE sync_changes SET at = ? WHERE kind = 'resume' AND chapter_url = ?", at, chapter.url)
            }

            fun pinNotes() = exec("UPDATE sync_changes SET at = ? WHERE at > ?", at(), at())

            fun read(chapters: List<Int>) = library.markChapters(chapters.map { ChapterKey(key, url(it)) }, read = true, now = at())

            fun scroll(n: Int, fraction: Double) {
                library.position(
                    ChapterKey(key, url(n)),
                    paragraph = (fraction * 7).toInt(),
                    offset = 0,
                    portable = PortableChapterProgress(fraction, (fraction * 7).toInt(), 0),
                    recording = true,
                    forceSync = true,
                )
                library.flush()
            }

            fun sync() = runBlocking {
                if (!installed) {
                    db.transaction { mirror.install(it) }
                    installed = true
                }
                engine.sync().also { assertEquals("rejected edits", 0, it.rejected) }
            }

            fun fetch() = runBlocking { engine.fetch() }

            fun collect() = runBlocking { store.transaction { queued(0, 100) } }

            fun signOut() = runBlocking {
                db.transaction { LibraryAccount(it).leave() }
                installed = false
                engine = engine()
            }

            fun restart(): Device {
                library.close()
                return Device(name, dir, restarted = true)
            }

            fun held(): Int = library.extensionWrite {
                it.query("SELECT COUNT(*) FROM chapter_holds WHERE kind = 'edit' AND field = 'resume'") { r -> r.getInt(1) }.single()
            }

            fun exec(sql: String, vararg args: Any?) = library.extensionWrite { it.execute(sql, *args) }
        }
    }

    private fun JSONArray.ints(): List<Int> = (0 until length()).map { getInt(it) }

    private companion object {
        /** 2026-12-31 20:53:00 UTC: the times in the file are seconds after it. */
        const val BASE = 1_798_750_380_000L

        /** The imported TXT book the timelines run with a second time. */
        const val IMPORTED = "txt:sha256:7d3b1d5c8e2f40a6b9c1e4f7a0d3b6c9e2f5a8b1c4d7e0f3a6b9c2d5e8f1a4b7"
    }
}
