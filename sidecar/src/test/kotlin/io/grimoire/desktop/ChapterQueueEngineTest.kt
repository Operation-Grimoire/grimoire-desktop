package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.reading.*
import io.grimoire.reading.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Random

class ChapterQueueEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private val remote = FakeSyncService()
    private val mirror = DesktopLibraryMirror(Random(1))
    private val pushes = mutableListOf<Pair<String, List<StampedEdit>>>()
    private val key = NovelKey(LibraryRows.SOURCE, "/n/1")
    private val novel = checkNotNull(DesktopLibraryMirror.syncNovelId(key))
    private lateinit var library: LocalLibrary
    private lateinit var store: SqlSyncStore
    private fun chapter(n: Int) = ChapterKey(key, "/c/$n")
    private val random = Random(7)
    private fun engine() = SyncEngine("owner", syncDevice("1.0"), store, remote.remote, random = random)

    private fun scenario(block: suspend () -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use {
            library = it
            val db = DesktopSyncDatabase(it)
            db.transaction { sql -> mirror.install(sql) }
            store = SqlSyncStore(db, mirror)
            LibraryRows(it).save(Book(1, chapters = (1..10).toList()))
            it.setHistoryRecording(true)
            engine().sync()
            remote.pushed.clear()
            remote.onPush = { token, edits -> pushes += token to edits }
            block()
        }
    }

    private fun restrict() = library.extensionWrite { db ->
        JdbcSyncSql(db).saveLedger(key, Ledger(mapOf(
            "/c/2" to Fact(permanent = Reason.SHARED),
            "/c/3" to Fact(doubted = true, verifying = true),
        ), protectedBook = true))
    }

    private suspend fun enqueue(vararg chapters: Int) {
        store.transaction {
            val now = System.currentTimeMillis()
            enqueue(SyncEdit.PutChapterMarks(novel, true, ReadCause.BULK, now,
                chapters.map { ChapterMark(chapter(it).url, "Chapter $it", it.toDouble()) }),
                Hlc(now, 0, checkNotNull(state()).deviceId), null)
        }
    }

    private fun sent() = remote.pushed.filterIsInstance<SyncEdit.PutChapterState>().map { it.chapterUrl }

    @Test fun freshListIsSplitByTheEngineBeforeItFreezesThePush() = scenario {
        enqueue(1, 2, 3, 4)
        restrict()
        store.transaction { assertEquals(4, (queued(0, 5).single().edit as SyncEdit.PutChapterMarks).chapters.size) }
        engine().sync()
        assertEquals(listOf("/c/1", "/c/4"), sent())
        assertEquals(listOf("RESTRICTED", "VERIFY"), library.book(key)!!.recovery.map { it.reason })
        store.transaction { assertTrue(queued(0, 10).isEmpty()) }
    }

    @Test fun aFrozenPushRetainsTokenAndPayloadButItsTailIsRechecked() = scenario {
        // The first 40 form one fallback slice. The remainder of the same list has no token yet.
        val list = (1..42).filter { it != 3 } + 3
        LibraryRows(library).save(Book(1, chapters = list))
        engine().sync()
        pushes.clear()
        remote.pushed.clear()
        enqueue(*list.toIntArray())
        remote.onPush = { token, edits ->
            pushes += token to edits
            if (pushes.size == 1) throw IOException("Connection interrupted")
        }
        assertTrue(runCatching { engine().sync() }.exceptionOrNull() is IOException)
        restrict()
        engine().sync()
        assertEquals(3, pushes.size)
        assertEquals(pushes[0], pushes[1])
        assertNotEquals(pushes[1].first, pushes[2].first)
        assertEquals(40, pushes.first().second.size)
        assertEquals(list.dropLast(1).map { "/c/$it" }, sent())
        assertTrue(library.book(key)!!.recovery.any { it.url == "/c/3" && it.reason == "VERIFY" })
    }

    @Test fun queuedOfflineMarkSurvivesAnOrdinaryListRemoval() = scenario {
        library.markChapters(listOf(chapter(10)), true, System.currentTimeMillis())
        store.transaction { assertTrue(queued(0, 5).isNotEmpty()) }
        val book = library.book(key)!!
        library.remember(key, book.novel, book.chapters.dropLast(1))
        assertEquals(9, library.book(key)!!.chapters.size)
        engine().sync()
        assertEquals(listOf("/c/10"), sent())
        assertTrue(library.book(key)!!.recovery.isEmpty())
    }

    private suspend fun returnAfterAbsence(doubt: Boolean = false, replace: (Chapter) -> Chapter) {
        val old = library.book(key)!!
        val list = old.chapters.map { if (it.url == "/c/1") it.copy(locked = true) else it }
        library.remember(key, old.novel, list)
        library.markChapters(listOf(chapter(10)), true, System.currentTimeMillis())
        library.position(chapter(9), 0, 0, portable = PortableChapterProgress(0.45, 1, 0))
        library.flush()
        engine().sync()
        assertEquals(8, library.remember(key, old.novel, list.dropLast(2)).chapters.size)
        engine().sync()
        if (doubt) library.extensionWrite { db ->
            val sql = JdbcSyncSql(db)
            val prior = sql.ledger(key)
            sql.saveLedger(key, prior.copy(urls = prior.urls + listOf(9, 10).associate { chapter(it).url to Fact(doubted = true) }))
        }
        library.remember(key, old.novel, list.take(8) + list.takeLast(2).map(replace))
        engine().sync()
    }

    @Test fun exactReturnsInALockedBookRecoverMarkAndPlace() = scenario {
        returnAfterAbsence { it }
        assertTrue("/c/10" in library.book(key)!!.readChapters)
        assertEquals(0.45, library.chapterProgress(chapter(9))!!, 0.001)
    }

    @Test fun changedReturnsCannotClaimThePreviousMarkOrPlace() = scenario {
        returnAfterAbsence { it.copy(name = "Another chapter") }
        assertFalse("/c/10" in library.book(key)!!.readChapters)
        assertNull(library.chapterProgress(chapter(9)))
    }

    @Test fun doubtDuringAbsenceRetiresTheOriginalClaimsEvenForAnExactLabel() = scenario {
        returnAfterAbsence(doubt = true) { it }
        assertFalse("/c/10" in library.book(key)!!.readChapters)
        assertNull(library.chapterProgress(chapter(9)))
    }

    @Test fun signOutForgetsDeparturesWithoutClearingBookProtection() = scenario {
        val old = library.book(key)!!
        val list = old.chapters.map { if (it.url == "/c/1") it.copy(locked = true) else it }
        library.remember(key, old.novel, list)
        library.remember(key, old.novel, list.dropLast(1))
        DesktopSyncDatabase(library).transaction { sql ->
            fun notes() = sql.query("SELECT account FROM chapter_holds WHERE kind='departed'") { it.text(0) }
            assertEquals(listOf("owner"), notes())
            LibraryAccount(sql).leave()
            assertTrue(notes().isEmpty())
            assertTrue(sql.ledger(key).protectedBook)
        }
    }

    @Test fun interleavedPullClassifiesEachBookOnceAndKeepsRecordOrder() = scenario {
        val keys = (1..12).map { LibraryRows(library).save(Book(it, chapters = listOf(1, 2, 3))) }
        engine().sync()
        store.transactionWithSql { sql, sync ->
            var loads = 0
            val delegate = sql
            val counted = object : SyncSql by delegate {
                override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> {
                    if (sql.startsWith("SELECT metadata FROM books WHERE source_id=? AND novel_url=?")) loads++
                    return delegate.query(sql, args, read)
                }
            }
            keys.forEach { sql.saveLedger(it, Ledger(mapOf("/c/1" to Fact(permanent = Reason.SHARED),
                "/c/2" to Fact(permanent = Reason.SHARED)), protectedBook = true)) }
            val order = keys + keys.reversed()
            for ((i, book) in order.withIndex()) {
                val id = checkNotNull(DesktopLibraryMirror.syncNovelId(book))
                val url = if (i < keys.size) "/c/1" else "/c/2"
                mirror.stored(counted, sync, SyncRecord.ChapterState(SyncIds.chapterId(id, url), id, url, true,
                    seq = i.toLong(), hlc = Hlc(System.currentTimeMillis(), i, "peer")))
            }
            for ((i, book) in keys.withIndex()) {
                val id = checkNotNull(DesktopLibraryMirror.syncNovelId(book))
                mirror.stored(counted, sync, SyncRecord.Resume(id, SyncIds.chapterId(id, "/c/3"),
                    seq = (order.size + i).toLong(), hlc = Hlc(System.currentTimeMillis(), i, "peer")))
            }
            mirror.pulled(counted, sync)
            assertEquals(keys.size, loads)
            assertEquals(order.map { it.url }, sql.query("SELECT novel_url FROM chapter_holds WHERE kind='incoming' ORDER BY id") { it.text(0) })
        }
    }
}
