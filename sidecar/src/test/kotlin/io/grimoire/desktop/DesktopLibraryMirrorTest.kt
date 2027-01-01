package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.web.ChapterListSource
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.state.ReadingCompletionInput
import io.grimoire.reading.state.ReadingStateFacade
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncState
import io.grimoire.reading.sync.SyncTransaction
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import io.grimoire.reading.sync.NovelOverrides as SyncOverrides

/**
 * [DesktopLibraryMirror] on the desktop library's own tables: what it queues for a change in the
 * library, and what it writes for a record. The scenarios are those of Android's `LibraryMirrorTest`
 * (Operation-Grimoire/grimoire, app/src/test/.../data/sync), in the same order, on the desktop schema:
 * a book is a `books` row written whole by [putBook], a chapter is an entry of its chapter list, and
 * its read state a `reading_states` row. Where the desktop app behaves differently, the test says so.
 */
class DesktopLibraryMirrorTest {
    @get:Rule val temp = TemporaryFolder()

    private var seq = 0L
    private var seed = 0L
    private val devices = ArrayList<Device>()

    @After fun close() = devices.forEach { it.library.close() }

    /** Stands in for the service where a test needs its answer: the last writer of each field wins. */
    private val service = HashMap<RecordRef, SyncRecord>()

    private fun answer(entry: QueuedEdit): SyncRecord = answer(entry.edit, entry.hlc)

    private fun answer(edit: SyncEdit, hlc: Hlc): SyncRecord {
        val record = when (edit) {
            is SyncEdit.PutRepo, is SyncEdit.PutSource, is SyncEdit.PutChapterMarks -> error("Not advertised by this fixture")
            is SyncEdit.PutNovel -> {
                val old = service[edit.target] as? SyncRecord.Novel
                    ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                val moved = edit.membership != null && edit.membership!!.inLibrary != old.inLibrary
                old.copy(
                    inLibrary = edit.membership?.inLibrary ?: old.inLibrary,
                    membershipRevision = old.membershipRevision + if (moved) 1 else 0,
                    snapshot = edit.snapshot ?: old.snapshot, overrides = edit.overrides ?: old.overrides,
                    categoryId = edit.category?.let { (it as? Choice.Set)?.value } ?: old.categoryId.takeIf { edit.category == null },
                    rating = edit.rating?.let { (it as? Choice.Set)?.value } ?: old.rating.takeIf { edit.rating == null },
                    seq = ++seq, hlc = hlc,
                )
            }
            is SyncEdit.PutCategory -> {
                // A delete is final: the answer to a later edit is the deletion.
                (service[edit.target] as? SyncRecord.Deleted)?.let { return it }
                val old = service[edit.target] as? SyncRecord.Category
                SyncRecord.Category(
                    edit.categoryId, edit.name ?: old!!.name, edit.order ?: old?.order ?: 0, edit.hidden ?: old?.hidden ?: false,
                    ++seq, hlc,
                )
            }
            is SyncEdit.DeleteCategory -> SyncRecord.Deleted(edit.target, ++seq, hlc)
            is SyncEdit.PutChapterState -> {
                val old = service[edit.target] as? SyncRecord.ChapterState
                // The label is one group: with neither, it stays.
                val labelled = edit.chapterTitle != null || edit.chapterNumber != null
                SyncRecord.ChapterState(
                    edit.chapterId, edit.novelId, edit.chapterUrl, edit.read?.read ?: old?.read ?: false,
                    listOfNotNull(old?.firstReadAt, edit.firstReadAt).minOrNull(),
                    progress = edit.progress ?: old?.progress,
                    seq = ++seq, hlc = hlc,
                    chapterTitle = if (labelled) edit.chapterTitle else old?.chapterTitle,
                    chapterNumber = if (labelled) edit.chapterNumber else old?.chapterNumber,
                )
            }
            is SyncEdit.PutResume ->
                SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc, edit.chapterTitle, edit.chapterNumber)
        }
        service[record.ref] = record
        return record
    }

    /** The same stand-in, as the engine reaches the service. */
    private val remote = object : SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
            edits.forEach { answer(it.edit, it.hlc) }
            val results = edits.map { EditResult.Accepted(EditResult.Outcome.APPLIED, service.getValue(it.edit.target)) }
            return PushResponse(results, System.currentTimeMillis())
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            val after = cursor?.toLong() ?: 0
            val changes = service.values.filter { it.seq > after }.sortedBy { it.seq }
            return PullResponse(changes, (changes.lastOrNull()?.seq ?: after).toString(), true, System.currentTimeMillis())
        }
    }

    private inner class Device(install: Boolean = true, state: Boolean = true) : LibraryRows(LocalLibrary(temp.newFolder().toPath())) {
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror(Random(++seed))
        val store = SqlSyncStore(database, mirror)
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.DESKTOP_WINDOWS, "1.0"), store, remote, random = Random(++seed))

        init {
            devices += this
            if (install) install()
            if (state) runBlocking { store.transaction { saveState(SyncState("owner", DEVICE)) } }
        }

        fun install() = runBlocking { database.transaction { mirror.install(it) } }
        fun uninstall() = runBlocking { database.transaction { mirror.uninstall(it) } }

        fun <T> sync(block: suspend SyncTransaction.() -> T): T = runBlocking { store.transaction(block) }

        /** The queue, after a transaction has collected what changed. */
        fun queue(): List<QueuedEdit> = sync { queued(0, 10_000) }
        fun edits(): List<SyncEdit> = queue().map { it.edit }

        /** Collects, and settles what is queued the way the engine does when the service answers. */
        fun sent(): List<SyncEdit> = sync {
            val all = queued(0, 10_000)
            for (entry in all) {
                dequeue(listOf(entry.position))
                when (val record = answer(entry)) {
                    is SyncRecord.Deleted -> remove(record.ref)
                    else -> put(record, 1)
                }
            }
            all
        }.map { it.edit }

        /** A full pull has ended: sync holds all the account has. */
        fun pulledAll() = sync { saveState(state()!!.copy(cursor = "c", fullResync = false)) }

        /** Records another device changed arrive from the service. */
        fun pull(vararg records: SyncRecord) = sync {
            for (record in records) {
                service[record.ref] = record
                put(record, 1)
            }
        }

        /** Nothing waits to be collected or sent, and collecting again changes nothing. */
        fun assertQuiet() {
            assertEquals(emptyList<SyncEdit>(), edits())
            assertEquals(emptyList<String>(), notes())
        }

        fun triggers(): Map<String, String?> = library.extensionRead { db ->
            db.query("SELECT name, sql FROM sqlite_master WHERE type = 'trigger' ORDER BY name") { it.getString(1) to it.getString(2) }.toMap()
        }
    }

    private fun novelId(n: Int) = SyncIds.novelId(SOURCE, "/n/$n")
    private fun chapterId(n: Int, c: Int) = SyncIds.chapterId(novelId(n), "/c/$c")
    private fun put(n: Int) = SyncEdit.PutNovel(novelId(n), SOURCE, "/n/$n")
    private fun snapshot(n: Int) = NovelSnapshot("Novel $n", "Author $n", "https://covers.test/$n")
    private fun entered(n: Int, base: Long = 0) = put(n).copy(membership = Membership(true, base), snapshot = snapshot(n))
    /** A chapter's label is what its source calls it: [LibraryRows] names chapter c "Chapter c", number c. */
    private fun state(n: Int, c: Int) =
        SyncEdit.PutChapterState(chapterId(n, c), novelId(n), "/c/$c", chapterTitle = "Chapter $c", chapterNumber = c.toDouble())
    private fun read(cause: ReadCause = ReadCause.EXPLICIT) = ReadIntent(true, cause)

    private fun novelRecord(
        n: Int, inLibrary: Boolean = true, revision: Long = 1, category: String? = null, rating: Int? = null,
        overrides: SyncOverrides? = null,
    ) = SyncRecord.Novel(novelId(n), SOURCE, "/n/$n", inLibrary, revision, snapshot(n), overrides, category, rating, ++seq, STAMP)

    private fun chapterRecord(n: Int, c: Int, read: Boolean = true, firstReadAt: Long? = null) =
        SyncRecord.ChapterState(
            chapterId(n, c), novelId(n), "/c/$c", read, firstReadAt, seq = ++seq, hlc = STAMP,
            chapterTitle = "Chapter $c", chapterNumber = c.toDouble(),
        )

    private fun categoryRecord(id: String, name: String, order: Int = 0, hidden: Boolean = false) =
        SyncRecord.Category(id, name, order, hidden, ++seq, STAMP)

    @Test fun sharedResumeCannotReplaceSafeLocalPlaceOrApplyItsMark() {
        val a = Device()
        val key = a.save(Book(1, chapters = listOf(1, 2)))
        a.sent()
        a.pulledAll()
        a.exec("""INSERT OR REPLACE INTO chapter_addresses(source_id,novel_url,chapter_url,permanent)
            VALUES(?,?,?, 'SHARED')""", key.sourceId, key.url, "/c/2")
        a.pull(SyncRecord.Resume(novelId(1), chapterId(1, 1), seq = ++seq, hlc = STAMP))
        val newer = STAMP.copy(wallMillis = STAMP.wallMillis + 10)
        a.pull(chapterRecord(1, 2).copy(progress = io.grimoire.reading.sync.ChapterProgress(0.8), hlc = newer),
            SyncRecord.Resume(novelId(1), chapterId(1, 2), seq = ++seq, hlc = newer))
        val book = checkNotNull(a.library.book(key))
        assertEquals("/c/1", book.resumeChapterUrl)
        assertFalse("/c/2" in book.readChapters)
        assertEquals(listOf("RESTRICTED", "RESTRICTED"), book.recovery.map { it.reason })
        assertNull(a.library.chapterProgress(io.grimoire.reading.ChapterKey(key, "/c/2")))
        assertTrue(a.edits().none { it is SyncEdit.PutResume || it is SyncEdit.PutChapterState })
    }

    // ---- A chunk at a time ----

    private fun Device.fill() {
        val shelves = (0 until 5).map { category("Shelf $it", order = it, hidden = it == 3) }
        for (n in 1..9) save(Book(n, category = shelves.getOrNull(n % 7), rating = n, title = "Mine".takeIf { n % 2 == 0 }, chapters = (1..n * 3).toList()))
        for (n in 1..9) for (c in 1..n * 3) if (c % 2 == 0) setRead(n, c, read = true, firstReadAt = T + c)
        save(Book(10, favorite = false, chapters = listOf(1)))
        save(Book(11, sourceId = ANDROID_LOCAL_SOURCE_ID))
    }

    /** What is queued, with each category by its name: their ids are this device's own. */
    private fun Device.queuedText(): List<String> {
        // First: collecting gives the categories their ids.
        val edits = edits()
        val names = library.extensionRead { db ->
            db.query("SELECT m.id, c.name FROM sync_category_rows m JOIN categories c ON c.id = m.local_id") { it.getString(1) to it.getString(2) }
        }
        return edits.map { names.fold(it.toString()) { text, (id, name) -> text.replace(id, name) } }
    }

    private fun Device.seed(limit: Int, between: (Int) -> Unit = {}): Int = runBlocking {
        var chunk = 0
        store.seedInChunks(limit) { sql, sync, most ->
            val before = sql.query("SELECT COUNT(*) FROM sync_outbox") { it.long(0)!! }.single()
            mirror.seed(sql, sync, most).also {
                val queued = sql.query("SELECT COUNT(*) FROM sync_outbox") { it.long(0)!! }.single() - before
                assertTrue("$queued of $most", queued <= most)
                between(++chunk)
            }
        }
    }

    @Test fun aLibraryQueuedInChunksSaysWhatOneTransactionWould() {
        val whole = Device(install = false).apply { fill(); install() }
        val expected = whole.queuedText()
        // Categories first, as the novels name them; a novel before its chapters.
        assertTrue(expected.size > 60)
        for (limit in listOf(2, 7, 200)) {
            val a = Device(install = false).apply { fill(); install() }
            val chunks = a.seed(limit)
            assertTrue("$chunks chunks of $limit", chunks >= expected.size / limit)
            assertEquals(emptyList<String>(), a.notes())
            val queued = a.queuedText()
            assertEquals(expected.sorted(), queued.sorted())
            for (novel in 1..9) {
                val id = novelId(novel)
                assertTrue(queued.indexOfFirst { "PutNovel(novelId=$id" in it } < queued.indexOfFirst { "PutChapterState" in it && id in it })
            }
            assertEquals(expected.sorted(), a.queuedText().sorted())
        }
    }

    @Test fun aSeedThatIsCutShortGoesOnWhereItStopped() {
        val whole = Device(install = false).apply { fill(); install() }
        val a = Device(install = false).apply { fill(); install() }
        try {
            a.seed(5) { if (it == 4) error("The app closed") }
            fail("Nothing cut it short")
        } catch (_: IllegalStateException) {
        }
        assertTrue(a.notes().isNotEmpty())
        // What the first three chunks queued is there, and starting again notes nothing anew.
        assertTrue(a.long("SELECT COUNT(*) FROM sync_outbox")!! in 1..15)
        val left = a.notes()
        a.install()
        assertEquals(left, a.notes())
        a.seed(5)
        assertEquals(whole.queuedText().sorted(), a.queuedText().sorted())
    }

    @Test fun aChangeBetweenTwoChunksIsNotLost() {
        val a = Device(install = false).apply { fill(); install() }
        runBlocking {
            var chunk = 0
            a.store.seedInChunks(5) { sql, sync, limit -> a.mirror.seed(sql, sync, limit).also { chunk++ } && chunk < 3 }
        }
        a.exec("UPDATE books SET user_rating = 1 WHERE novel_url = '/n/9'")
        a.setRead(9, 1, read = true, firstReadAt = T)
        a.exec("UPDATE categories SET name = 'Renamed' WHERE name = 'Shelf 0'")
        assertTrue(a.seed(5) > 1)
        val known = a.sent()
        assertEquals(Choice.Set(1), known.filterIsInstance<SyncEdit.PutNovel>().last { it.novelId == novelId(9) && it.rating != null }.rating)
        assertEquals(T, known.filterIsInstance<SyncEdit.PutChapterState>().last { it.chapterId == chapterId(9, 1) }.firstReadAt)
        assertEquals("Renamed", known.filterIsInstance<SyncEdit.PutCategory>().last { it.order == 0 || it.name == "Renamed" }.name)
        a.assertQuiet()
    }

    @Test fun nothingIsSeededWithoutASyncState() {
        val a = Device(install = false, state = false).apply { fill(); install() }
        val notes = a.notes()
        assertEquals(0, a.seed(5))
        assertEquals(notes, a.notes())
    }

    // ---- Setting up ----

    @Test fun nothingIsNotedUntilSyncIsInstalledAndNothingAfterItIsTakenOut() {
        val a = Device(install = false)
        val before = a.triggers()
        var round = 0
        fun change(): Long {
            round++
            a.save(Book(round))
            a.chapter(round, 1, read = true)
            val category = a.category("Fantasy $round")
            a.exec("DELETE FROM books WHERE novel_url = ?", "/n/$round")
            return category
        }
        change()
        assertEquals(emptyList<String>(), a.notes())
        assertEquals(emptyList<SyncEdit>(), a.edits())

        a.install()
        assertEquals(DesktopLibraryMirror.TRIGGERS.keys, a.triggers().keys - before.keys)
        val category = change()
        assertTrue(a.notes().isNotEmpty())
        a.edits()
        assertTrue(a.categoryId(category) != null)
        a.exec("UPDATE categories SET name = 'Renamed' WHERE id = ?", category)
        assertEquals(listOf("category $category changed"), a.notes())

        a.uninstall()
        assertEquals(before, a.triggers())
        assertEquals(emptyList<String>(), a.notes())
        assertTrue("the same account gets it under the same id again", a.categoryId(category) != null)
        change()
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun theLibraryAsItIsGoesOutWithTheFirstSync() {
        val a = Device(install = false)
        val fantasy = a.category("Fantasy", order = 2)
        val later = a.category("Later", order = 20_000, hidden = true)
        a.save(Book(1, category = fantasy, rating = 8, title = "Mine"))
        a.save(Book(2))
        a.save(Book(3, favorite = false, rating = 9))
        a.save(Book(4, sourceId = ANDROID_LOCAL_SOURCE_ID))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.chapter(1, 2)
        a.chapter(1, 3, firstReadAt = T + 1)
        a.chapter(2, 1, read = true, firstReadAt = EARLY)
        a.chapter(3, 1, read = true, firstReadAt = T)
        a.chapter(4, 1, read = true, firstReadAt = T, sourceId = ANDROID_LOCAL_SOURCE_ID)

        a.install()
        assertEquals(listOf("category $fantasy changed", "category $later changed", "novel 1 entered", "novel 2 entered"), a.notes())
        val edits = a.edits()
        val fantasyId = a.categoryId(fantasy)!!
        val laterId = a.categoryId(later)!!
        assertEquals(
            listOf(
                SyncEdit.PutCategory(fantasyId, "Fantasy", 2, false),
                // The service takes an order up to 10000.
                SyncEdit.PutCategory(laterId, "Later", 10_000, true),
                entered(1).copy(overrides = SyncOverrides("Mine"), rating = Choice.Set(8)),
                put(1).copy(category = Choice.Set(fantasyId)),
                state(1, 1).copy(read = read(ReadCause.BULK), firstReadAt = T),
                // Read once and marked unread since: the first read still counts.
                state(1, 3).copy(firstReadAt = T + 1),
                // In no category, so none is sent.
                entered(2),
                // A first read from before the app existed is not one the service takes.
                state(2, 1).copy(read = read(ReadCause.BULK)),
            ),
            edits,
        )
        assertTrue(fantasyId.startsWith("cat_") && laterId.startsWith("cat_") && fantasyId != laterId)

        // Installing again, as at every start, notes nothing more and leaves the schema alone.
        val version = a.long("PRAGMA schema_version")
        a.install()
        assertEquals(version, a.long("PRAGMA schema_version"))
        assertEquals(emptyList<String>(), a.notes())
        assertEquals(edits, a.edits())
    }

    @Test fun installReplacesTheTriggersOfAnotherVersion() {
        val a = Device()
        val wanted = a.triggers()
        a.exec("DROP TRIGGER ${DesktopLibraryMirror.PREFIX}novel_rating")
        a.exec("CREATE TRIGGER ${DesktopLibraryMirror.PREFIX}old AFTER DELETE ON opened_history BEGIN DELETE FROM sync_changes; END")
        a.save(Book(1))
        a.sent()

        a.install()
        assertEquals(wanted, a.triggers())
        // Only the first install sends the library.
        a.assertQuiet()
    }

    @Test fun notesWaitUntilTheDeviceHasASyncState() {
        val a = Device(state = false)
        a.save(Book(1))
        assertEquals(emptyList<SyncEdit>(), a.edits())
        assertEquals(listOf("novel 1 membership"), a.notes())

        a.sync { saveState(SyncState("owner", DEVICE)) }
        assertEquals(listOf(entered(1)), a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    // ---- From the app to sync ----

    @Test fun anEditCarriesTheTimeOfTheChangeNotOfTheSync() {
        val a = Device()
        val before = System.currentTimeMillis()
        a.save(Book(1, chapters = listOf(1)))
        val after = System.currentTimeMillis()
        val noted = a.long("SELECT at FROM sync_changes")!!
        assertTrue("$before <= $noted <= $after", noted in before..after)

        a.exec("UPDATE sync_changes SET at = ?", T)
        a.setRead(1, 1, read = true, firstReadAt = T + 500)
        a.exec("UPDATE sync_changes SET at = ? WHERE kind = 'chapter' AND field = 'read'", T + 1_000)
        assertEquals(
            listOf(entered(1) to Hlc(T, 0, DEVICE), state(1, 1).copy(read = read(), firstReadAt = T + 500) to Hlc(T + 1_000, 0, DEVICE)),
            a.queue().map { it.edit to it.hlc },
        )
    }

    @Test fun editsAreQueuedInTheOrderOfTheLastChangeToEachRow() {
        val a = Device()
        a.save(Book(1))
        a.save(Book(2))
        a.exec("UPDATE books SET user_rating = 4 WHERE novel_url = '/n/1'")
        assertEquals(listOf("novel 1 membership", "novel 2 membership", "novel 1 rating"), a.notes())
        for ((id, at) in listOf(1 to T, 2 to T + 10, 3 to T + 20)) a.exec("UPDATE sync_changes SET at = ? WHERE id = ?", at, id)
        // Novel 1 changed last, so it goes last, and no stamp has to move.
        assertEquals(
            listOf(entered(2) to Hlc(T + 10, 0, DEVICE), entered(1).copy(rating = Choice.Set(4)) to Hlc(T + 20, 0, DEVICE)),
            a.queue().map { it.edit to it.hlc },
        )
    }

    @Test fun aNovelSyncDoesNotHoldInTheLibraryIsSentAsInIt() {
        val a = Device()
        a.save(Book(1))
        // The edit that said so is gone from the queue without an answer.
        a.sync { dequeue(queued(0, 10).map { it.position }) }
        a.exec("UPDATE books SET user_rating = 4 WHERE novel_url = '/n/1'")
        assertEquals(listOf("novel 1 rating"), a.notes())
        assertEquals(listOf(entered(1).copy(rating = Choice.Set(4))), a.edits())
    }

    @Test fun aWriteOfTheWholeRowQueuesOnlyWhatChanged() {
        val a = Device()
        val row = Book(1, rating = 4, chapters = listOf(1))
        a.save(row)
        a.sent()

        // What a refresh from the source does: the whole book is written, and nothing sync carries changes.
        a.save(row.copy(name = "Renamed", description = "New", lastUpdated = 9))
        assertEquals(emptyList<String>(), a.notes())

        a.save(row.copy(rating = 6, lastUpdated = 10))
        assertEquals(listOf("novel 1 rating"), a.notes())
        assertEquals(listOf(put(1).copy(rating = Choice.Set(6))), a.edits())
    }

    @Test fun eachFieldOfANovelIsQueuedByItself() {
        val a = Device()
        val fantasy = a.category("Fantasy")
        a.save(Book(1))
        a.sent()
        val id = a.categoryId(fantasy)!!

        a.exec("UPDATE books SET category_id = ? WHERE novel_url = '/n/1'", fantasy)
        assertEquals(listOf(put(1).copy(category = Choice.Set(id))), a.sent())
        a.exec("UPDATE books SET category_id = NULL WHERE category_id = ?", fantasy)
        assertEquals(listOf(put(1).copy(category = Choice.Clear)), a.sent())
        a.exec("UPDATE books SET user_rating = 10 WHERE novel_url = '/n/1'")
        assertEquals(listOf(put(1).copy(rating = Choice.Set(10))), a.sent())
        a.exec("UPDATE books SET user_rating = NULL WHERE novel_url = '/n/1'")
        assertEquals(listOf(put(1).copy(rating = Choice.Clear)), a.sent())
        // The description override stays on this computer.
        a.save(Book(1, title = "Mine", author = "Me", description = "Not synced"))
        assertEquals(listOf(put(1).copy(overrides = SyncOverrides("Mine", "Me"))), a.sent())
        a.exec("UPDATE books SET override_title = NULL WHERE novel_url = '/n/1'")
        assertEquals(listOf(put(1).copy(overrides = SyncOverrides(author = "Me"))), a.sent())
        // Several fields changed between two syncs go in one edit.
        a.exec("UPDATE books SET override_author = NULL, user_rating = 3 WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET category_id = ? WHERE novel_url = '/n/1'", fantasy)
        assertEquals(
            listOf(put(1).copy(overrides = SyncOverrides(), category = Choice.Set(id), rating = Choice.Set(3))),
            a.sent(),
        )
    }

    @Test fun whatIsKnownComesFromTheRecordAndTheQueueOnTopOfIt() {
        val a = Device()
        a.save(Book(1))
        a.sent()
        a.pull(novelRecord(1, revision = 3, rating = 7))
        assertEquals(listOf("1|1|null|7|null|null"), a.novels())

        // Back to the stored value: nothing to send.
        a.exec("UPDATE books SET user_rating = 2 WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET user_rating = 7 WHERE novel_url = '/n/1'")
        assertEquals(emptyList<SyncEdit>(), a.edits())

        a.exec("UPDATE books SET user_rating = 2 WHERE novel_url = '/n/1'")
        assertEquals(listOf(put(1).copy(rating = Choice.Set(2))), a.edits())
        // Back to the stored value while the edit to 2 still waits: the queue must say so.
        a.exec("UPDATE books SET user_rating = 7 WHERE novel_url = '/n/1'")
        assertEquals(listOf(put(1).copy(rating = Choice.Set(2)), put(1).copy(rating = Choice.Set(7))), a.edits())
        // To the queued value again: nothing more.
        a.exec("UPDATE books SET user_rating = 1 WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET user_rating = 7 WHERE novel_url = '/n/1'")
        assertEquals(2, a.sent().size)

        // The base of a membership choice is the revision this device has seen.
        a.library.favorite(a.key(1), false)
        assertEquals(listOf(put(1).copy(membership = Membership(false, 3))), a.sent())
    }

    @Test fun anEditStillQueuedIsWhatSyncKnowsOfEachField() {
        val a = Device()
        val fantasy = a.category("Fantasy")
        a.save(Book(1, chapters = listOf(1)))
        val first = a.edits()
        assertEquals(entered(1), first.last())
        val id = a.categoryId(fantasy)!!

        // In the library by an edit that still waits: it is not said again.
        a.exec("UPDATE books SET category_id = ?, override_title = 'Mine' WHERE novel_url = '/n/1'", fantasy)
        val set = put(1).copy(category = Choice.Set(id), overrides = SyncOverrides("Mine"))
        assertEquals(first + set, a.edits())
        // Back to what the service would say, while those edits wait: the queue must say so.
        a.exec("UPDATE books SET category_id = NULL, override_title = NULL WHERE novel_url = '/n/1'")
        val unset = put(1).copy(category = Choice.Clear, overrides = SyncOverrides())
        assertEquals(first + set + unset, a.edits())

        // A first read that waits, and an earlier one from the service: the earlier is the one to beat.
        a.setRead(1, 1, read = true, firstReadAt = T + 50)
        val read = state(1, 1).copy(read = read(), firstReadAt = T + 50)
        a.pull(chapterRecord(1, 1, firstReadAt = T + 10))
        assertEquals(listOf("1/1|1|${T + 50}"), a.chapters())
        a.setRead(1, 1, firstReadAt = T + 30)
        assertEquals(first + set + unset + read, a.edits())

        // Leaving is a change from the queued choice, based on the revision the device has seen.
        a.exec("UPDATE books SET favorite = 0 WHERE novel_url = '/n/1'")
        assertEquals(first + set + unset + read + put(1).copy(membership = Membership(false, 0)), a.edits())
    }

    @Test fun anEditTheServiceRefusedHoldsNothingBackAndGoesWhenItsRowChanges() {
        val a = Device()
        val fantasy = a.category("Fantasy")
        for (n in 1..2) a.save(Book(n))
        a.sent()
        val id = a.categoryId(fantasy)!!

        a.exec("UPDATE books SET user_rating = 5 WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET user_rating = 6 WHERE novel_url = '/n/2'")
        a.category(fantasy, "Refused")
        a.save(Book(3))
        a.sync { for (entry in queued(0, 100)) replace(entry.copy(rejection = Rejection.QUOTA_EXCEEDED)) }
        val refused = a.edits()
        assertEquals(
            listOf(
                put(1).copy(rating = Choice.Set(5)), put(2).copy(rating = Choice.Set(6)),
                SyncEdit.PutCategory(id, name = "Refused"), entered(3),
            ),
            refused,
        )

        // The service's record is the row when it next arrives. The refused edits stay, for a retry.
        a.pull(novelRecord(1, rating = 8), categoryRecord(id, "Theirs"))
        assertEquals("1|1|null|8|null|null", a.novels()[0])
        assertEquals(listOf("$fantasy|Theirs|0|0"), a.categories())
        assertEquals(refused, a.edits())

        // A row that changes is asked again about what was refused: the old edit goes, and
        // what the row says now is queued.
        a.exec("UPDATE books SET override_title = 'Mine' WHERE novel_url = '/n/2'")
        val again = put(2).copy(rating = Choice.Set(6), overrides = SyncOverrides("Mine"))
        assertEquals(listOf(refused[0], refused[2], refused[3], again), a.edits())

        // Taken out again: the service never had it, and a retry of the refused add cannot bring it back.
        a.exec("UPDATE books SET favorite = 0 WHERE novel_url = '/n/3'")
        assertEquals(listOf(refused[0], refused[2], again), a.edits())

        // A category deleted here: the delete is queued, the refused rename is not.
        a.library.deleteCategory(fantasy)
        assertEquals(listOf(refused[0], again, SyncEdit.DeleteCategory(id)), a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun aChangeMadeAndUndoneQueuesNothing() {
        val a = Device()
        a.save(Book(1, favorite = false))
        a.exec("UPDATE books SET favorite = 1 WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET favorite = 0 WHERE novel_url = '/n/1'")
        val category = a.category("Brief")
        a.exec("DELETE FROM categories WHERE id = ?", category)
        // Added to the library and its row deleted: sync never knew it.
        a.save(Book(2))
        a.exec("DELETE FROM books WHERE novel_url = '/n/2'")
        assertEquals(
            listOf(
                "novel 1 membership", "novel 1 membership", "category $category changed", "category $category changed",
                "novel 2 membership", "novel 2 left",
            ),
            a.notes(),
        )
        a.assertQuiet()
        assertNull(a.categoryId(category))
    }

    @Test fun aNovelOutsideTheLibraryIsNotSynced() {
        val a = Device()
        a.save(Book(1, favorite = false, chapters = listOf(1)))
        a.save(Book(2, sourceId = ANDROID_LOCAL_SOURCE_ID, chapters = listOf(1)))
        for (source in listOf(SOURCE, ANDROID_LOCAL_SOURCE_ID)) {
            val n = if (source == SOURCE) 1 else 2
            a.setRead(n, 1, read = true, firstReadAt = T, sourceId = source)
            a.exec("UPDATE books SET user_rating = 5, category_id = NULL, override_title = 'Mine' WHERE source_id = ? AND novel_url = ?", source, "/n/$n")
        }
        a.exec("UPDATE books SET favorite = 0 WHERE source_id = 0")
        a.exec("UPDATE books SET favorite = 1 WHERE source_id = 0")
        a.exec("DELETE FROM books WHERE source_id = 0")
        assertEquals(emptyList<String>(), a.notes())
        a.assertQuiet()

        // No trigger notes a local book. If something did, it would still not be sent.
        a.save(Book(3, sourceId = ANDROID_LOCAL_SOURCE_ID))
        a.exec("INSERT INTO sync_changes (kind, field, at, source_id, novel_url) VALUES ('novel', 'entered', ?, 0, '/n/3')", T)
        a.assertQuiet()
    }

    @Test fun leavingTheLibraryQueuesOnlyTheRemoval() {
        val a = Device()
        a.save(Book(1, rating = 5, chapters = listOf(2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()

        // A chapter read just before the novel left is noted, and goes nowhere.
        a.setRead(1, 2, read = true, firstReadAt = T)
        assertEquals(listOf("chapter 1/2 read"), a.notes())
        a.exec("UPDATE books SET favorite = 0, user_rating = 9 WHERE novel_url = '/n/1'")
        a.setRead(1, 1, read = false)
        assertEquals(listOf(put(1).copy(membership = Membership(false, 1))), a.sent())
        assertEquals(listOf("1|0|null|9|null|null"), a.novels())
        assertEquals(listOf("1/2|1|$T", "1/1|0|$T"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aReturningSyncedBookTakesRemoteClearsButStillQueuesAnExplicitNewRating() {
        val a = Device()
        a.pulledAll()
        val shelf = a.category("Default", isDefault = true)
        val key = a.save(Book(1, category = shelf, rating = 5, title = "Old", chapters = listOf(1)))
        a.setRead(1, 1, read = true, firstReadAt = T)
        a.sent()
        a.library.favorite(key, false)
        a.sent()
        a.pull(chapterRecord(1, 1, read = false), novelRecord(1, inLibrary = false, revision = 2))
        val book = a.library.favorite(key, true)
        assertEquals(null, book.categoryId)
        assertEquals(null, book.userRating)
        assertEquals(null, book.overrides.title)
        assertTrue(book.readChapters.isEmpty())
        assertTrue(book.firstReadAt.isEmpty())
        // An edit made after re-entry is real even when the add has not been collected yet.
        a.exec("UPDATE books SET user_rating=8 WHERE novel_url='/n/1'")
        a.seed(10)
        assertEquals(listOf(entered(1, 2).copy(rating = Choice.Set(8))), a.sent())
        a.assertQuiet()

        // A category can be on the next page of a website restore.
        a.pull(novelRecord(1, inLibrary = false, revision = 4))
        a.pull(novelRecord(1, revision = 5, category = "cat_late"))
        a.pull(categoryRecord("cat_late", "Restored"))
        assertEquals("cat_late", a.categoryId(a.library.book(key)!!.categoryId!!))
        a.assertQuiet()
    }

    @Test fun aNovelThatEntersKeepsWhatTheUserSetAndTakesTheRest() {
        val a = Device()
        val fantasy = "cat_fantasy"
        a.pull(
            categoryRecord(fantasy, "Fantasy", 4),
            novelRecord(1, inLibrary = false, revision = 2, category = fantasy, rating = 7, overrides = SyncOverrides("Theirs", "Them"))
                .copy(snapshot = snapshot(1).copy(sourceName = "Source")),
            novelRecord(2, inLibrary = false, revision = 2, category = fantasy, rating = 7, overrides = SyncOverrides("Theirs")),
            chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, read = false, firstReadAt = T),
            chapterRecord(1, 3), chapterRecord(1, 4, firstReadAt = T), chapterRecord(1, 5, read = false),
        )
        // Not in the library: sync wrote nothing but the category.
        assertEquals(listOf("1|Fantasy|4|0"), a.categories())
        assertEquals(emptyList<String>(), a.novels())
        val mine = a.category("Mine")
        a.save(Book(1, favorite = false, rating = 3, chapters = listOf(1, 2)))
        a.save(Book(2, favorite = false, category = mine, author = "Me"))
        a.chapter(1, 3, read = true, firstReadAt = T + 5)
        a.chapter(1, 4, firstReadAt = T - 5)
        a.chapter(1, 5)
        a.chapter(1, 6, read = true)
        a.sent()

        a.library.favorite(a.key(1), true)
        a.save(Book(2, category = mine, author = "Me"))
        assertEquals(
            listOf(
                // The rating set here stays; category and overrides were unset here. The app
                // does not keep the source's name: it goes back as the service had it.
                entered(1, base = 2).copy(rating = Choice.Set(3), snapshot = snapshot(1).copy(sourceName = "Source")),
                // Chapter 3 is read on both sides, and only this device knows when.
                state(1, 3).copy(firstReadAt = T + 5),
                // Chapter 4: read there, and nobody knows when it became unread here. Only its earlier first read is said.
                state(1, 4).copy(firstReadAt = T - 5),
                state(1, 6).copy(read = read(ReadCause.BULK)),
                entered(2, base = 2).copy(overrides = SyncOverrides(author = "Me")),
                put(2).copy(category = Choice.Set(a.categoryId(mine)!!)),
            ),
            a.sent().filterNot { it is SyncEdit.PutCategory },
        )
        assertEquals(listOf("1|1|1|3|Theirs|Them", "2|1|$mine|7|null|Me"), a.novels())
        assertEquals(listOf("1/1|1|$T", "1/2|0|$T", "1/3|1|${T + 5}", "1/4|1|${T - 5}", "1/5|0|null", "1/6|1|null"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aFieldChangedOnTheWayInIsTheUsersChoice() {
        val a = Device()
        a.pull(novelRecord(1, inLibrary = false, rating = 7, overrides = SyncOverrides("Theirs")))
        a.save(Book(1, favorite = false))
        a.exec("UPDATE books SET favorite = 1, user_rating = 5, override_title = 'Mine' WHERE novel_url = '/n/1'")
        a.exec("UPDATE books SET user_rating = NULL, override_title = NULL WHERE novel_url = '/n/1'")
        // Unset here, but by the user: it is not taken from the service.
        assertEquals(listOf(entered(1, base = 1).copy(rating = Choice.Clear, overrides = SyncOverrides())), a.sent())
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
    }

    @Test fun aCategoryIsQueuedBeforeTheNovelThatNeedsIt() {
        val a = Device()
        a.save(Book(1))
        a.sent()
        val made = a.category("New")
        a.library.updateBooksCategory(listOf(a.key(1)), made)
        a.category(made, "Renamed", order = 3)
        // The novel's turn comes before the category's, whose last change is the later one.
        assertEquals(listOf("category $made changed", "novel 1 category", "category $made changed"), a.notes())
        val queue = a.queue()
        val id = a.categoryId(made)!!
        assertEquals(
            listOf(SyncEdit.PutCategory(id, "Renamed", 3, false), put(1).copy(category = Choice.Set(id))),
            queue.map { it.edit },
        )
        assertTrue(queue[0].hlc < queue[1].hlc)
    }

    @Test fun aCategoryIsRenamedMovedHiddenAndDeleted() {
        val a = Device()
        val row = a.category("Fantasy", order = 1)
        a.save(Book(1, category = row))
        val id = (a.sent().first() as SyncEdit.PutCategory).categoryId
        a.pull(categoryRecord(id, "Fantasy", 1))

        a.library.renameCategory(row, "Fantastic")
        assertEquals(listOf(SyncEdit.PutCategory(id, name = "Fantastic")), a.sent())
        a.category(row, "Fantastic", order = 6, hidden = true)
        assertEquals(listOf(SyncEdit.PutCategory(id, order = 6, hidden = true)), a.sent())
        // The same row written again changes nothing.
        a.category(row, "Fantastic", order = 6, hidden = true)
        assertEquals(emptyList<String>(), a.notes())

        // As the app deletes a category. On the service a novel that names a deleted
        // category is in none, so nothing is queued for the novel.
        a.library.deleteCategory(row)
        assertEquals(listOf(SyncEdit.DeleteCategory(id)), a.edits())
        assertNull(a.categoryId(row))
        assertEquals(listOf(SyncEdit.DeleteCategory(id)), a.sent())
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        a.assertQuiet()

        // A category whose edit left the queue without an answer: sync has nothing to delete.
        val lost = a.category("Lost")
        a.sync { dequeue(queued(0, 10).map { it.position }) }
        assertTrue(a.categoryId(lost) != null)
        a.exec("DELETE FROM categories WHERE id = ?", lost)
        a.assertQuiet()
        assertNull(a.categoryId(lost))
    }

    /**
     * Desktop has no default-category row: Android's default bucket is a NULL category here. The
     * category marked `is_default` is where new books go on this computer, a preference that stays
     * here; the category itself, and the books in it, sync like any other.
     */
    @Test fun theDefaultMarkStaysOnTheDeviceAndItsCategorySyncs() {
        val a = Device()
        val fantasy = a.category("Fantasy")
        a.save(Book(1, category = fantasy))
        a.sent()
        val id = a.categoryId(fantasy)!!

        a.library.setDefaultCategory(fantasy)
        a.library.setDefaultCategory(null)
        assertEquals(emptyList<String>(), a.notes())
        // A category id that names no row is no category.
        a.exec("UPDATE books SET category_id = NULL WHERE novel_url = '/n/1'")
        assertEquals(listOf(put(1).copy(category = Choice.Clear)), a.sent())
        a.exec("UPDATE books SET category_id = 99 WHERE novel_url = '/n/1'")
        a.assertQuiet()

        // A book added to the library goes to the default category, and sync hears which one.
        a.library.setDefaultCategory(fantasy)
        a.save(Book(2, favorite = false))
        a.library.favorite(a.key(2), true)
        assertEquals(listOf(entered(2).copy(category = Choice.Set(id))), a.sent())

        // Another device renames and moves it, and says it is shown: it stays where new books go here.
        a.pull(categoryRecord(id, "Fiction", order = 2))
        assertEquals(listOf(DesktopCategory(fantasy, "Fiction", 2, isDefault = true, isHidden = false)), a.library.categories())
        a.assertQuiet()

        // Another device hides it. A hidden shelf is never where new books go: the mark goes, as when it is hidden here.
        a.pull(categoryRecord(id, "Fantasy", hidden = true))
        assertEquals(listOf(DesktopCategory(fantasy, "Fantasy", 0, isDefault = false, isHidden = true)), a.library.categories())
        a.assertQuiet()
        a.save(Book(3, favorite = false))
        a.library.favorite(a.key(3), true)
        assertNull(a.library.book(a.key(3))?.categoryId)
        // Shown again, it is not the default category until the user says so.
        a.pull(categoryRecord(id, "Fantasy"))
        assertEquals(listOf(DesktopCategory(fantasy, "Fantasy", 0, isDefault = false, isHidden = false)), a.library.categories())
    }

    @Test fun aChaptersReadStateIsQueuedWhenItChanges() {
        val a = Device()
        a.save(Book(1, chapters = (1..4).toList()))
        a.sent()

        a.setRead(1, 1, read = true, firstReadAt = T)
        assertEquals(listOf(state(1, 1).copy(read = read(), firstReadAt = T)), a.edits())
        // Unread again while that edit waits: the first read is already on its way.
        a.setRead(1, 1, read = false)
        assertEquals(state(1, 1).copy(read = ReadIntent(false, ReadCause.EXPLICIT)), a.sent().last())

        // The app writes every column of a book when a chapter is renamed: the list changed, nothing to send.
        a.library.extensionWrite { db ->
            val book = db.query("SELECT $BOOK_COLUMNS FROM books WHERE novel_url = '/n/1'") { readBookRow(it, emptyList()) }.single()
            db.putBook(book.copy(chapters = book.chapters.map { if (it.url == "/c/4") it.copy(name = "Renamed") else it }))
        }
        assertEquals(listOf("novel 1 chapters"), a.notes())
        a.assertQuiet()
        for (c in 1..3) a.setRead(1, c, read = true, firstReadAt = a.library.readReadingState(ChapterKey(a.key(1), "/c/$c"))?.firstReadAt ?: (T + 9))
        assertEquals(listOf("chapter 1/1 read", "chapter 1/2 read", "chapter 1/3 read"), a.notes())
        assertEquals(
            listOf(
                state(1, 1).copy(read = read()),
                state(1, 2).copy(read = read(), firstReadAt = T + 9),
                state(1, 3).copy(read = read(), firstReadAt = T + 9),
            ),
            a.sent(),
        )
        a.pull(chapterRecord(1, 2, firstReadAt = T + 9))

        // The service keeps the earliest first read: a later one is not news, an earlier one is.
        a.setRead(1, 2, firstReadAt = T + 20)
        assertEquals(emptyList<SyncEdit>(), a.sent())
        a.setRead(1, 2, firstReadAt = T + 3)
        assertEquals(listOf(state(1, 2).copy(firstReadAt = T + 3)), a.sent())
        a.setRead(1, 2, firstReadAt = EARLY)
        a.assertQuiet()

        // Marked read and unread again between two syncs, on a chapter the service holds as read:
        // the row looks untouched, but the user chose.
        a.pull(chapterRecord(1, 4))
        a.setRead(1, 4, read = false)
        a.setRead(1, 4, read = true)
        a.setRead(1, 4, read = false)
        // It goes with the label its source gives it now.
        assertEquals(listOf(state(1, 4).copy(read = ReadIntent(false, ReadCause.EXPLICIT), chapterTitle = "Renamed")), a.sent())
        assertEquals("1/4|0|null", a.chapters().last())
    }

    /** Marking many chapters in one transaction leaves what marking each one does. */
    @Test fun chaptersMarkedTogetherAreStoredAndQueuedAsOneByOne() = runBlocking {
        val one = Device()
        val many = Device()
        val facade = ReadingStateFacade(DesktopReadingStateDao(one.library), backfill = null)
        for (device in listOf(one, many)) {
            device.save(Book(1, chapters = (1..3).toList()))
            device.save(Book(2, chapters = (1..2).toList()))
            device.setRead(1, 1, read = true, firstReadAt = T)
            device.sent()
        }
        val keys = listOf(1 to 1, 1 to 2, 1 to 3, 2 to 1).map { (n, c) -> ChapterKey(one.key(n), "/c/$c") }
        for ((read, at) in listOf(true to T + 5, false to T + 6, true to T + 7)) {
            val inputs = keys.map { if (read) ReadingCompletionInput.MarkRead(it, at) else ReadingCompletionInput.MarkUnread(it) }
            inputs.forEach { input -> facade.prepareExplicit(input)?.let { facade.submit(it) } }
            many.library.markChapters(keys + keys.first() + ChapterKey(one.key(1), "/not-listed"), read, at)

            assertEquals(one.notes(), many.notes())
            assertEquals(keys.map { one.library.readReadingState(it) }, keys.map { many.library.readReadingState(it) })
            assertEquals(one.sent(), many.sent())
        }
        assertEquals(one.long("SELECT COUNT(*) FROM reading_state_receipts"), many.long("SELECT COUNT(*) FROM reading_state_receipts"))
    }

    /**
     * On desktop a chapter is its URL in the book's list. A read state that moves to another URL
     * (as a re-key does) is another chapter; a new URL in the list with no state here takes sync's.
     */
    @Test fun aChapterUnderAnotherUrlIsAnotherChapter() {
        val a = Device()
        a.save(Book(1, chapters = listOf(8)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()
        a.pull(chapterRecord(1, 2, firstReadAt = T - 1))

        // As a re-key moves a chapter: its list entry and every row of it.
        a.library.extensionWrite { db -> db.rekeyBook(a.key(1), a.key(1)) { if (it == "/c/1") "/c/9" else it } }
        // The entry keeps its name and number under its new URL.
        assertEquals(
            listOf(state(1, 9).copy(read = read(ReadCause.BULK), firstReadAt = T, chapterTitle = "Chapter 1", chapterNumber = 1.0)),
            a.sent(),
        )
        // Unread, and now on the URL of a chapter the service holds as read: it takes that state.
        a.library.extensionWrite { db -> db.rekeyBook(a.key(1), a.key(1)) { if (it == "/c/8") "/c/2" else it } }
        a.assertQuiet()
        assertEquals(listOf("1/2|1|${T - 1}", "1/9|1|$T"), a.chapters())
    }

    @Test fun aFirstReadClearedHereComesBackFromTheService() {
        val a = Device()
        a.save(Book(1))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()

        a.setRead(1, 1, read = false, firstReadAt = null)
        assertEquals(listOf(state(1, 1).copy(read = ReadIntent(false, ReadCause.EXPLICIT))), a.sent())
        // The service never clears a first read, and its record is the row.
        assertEquals(listOf("1/1|0|$T"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aNovelWhoseRowIsGoneOrRenamedLeavesTheLibrary() {
        val a = Device()
        a.save(Book(1))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.save(Book(2))
        a.save(Book(3))
        a.sent()
        a.pull(novelRecord(1, revision = 4), novelRecord(2, revision = 5), novelRecord(3))

        // The source's id changed, as when a book is moved to another key.
        a.library.extensionWrite { it.rekeyBook(a.key(1), a.key(1, SOURCE + 1)) { url -> url } }
        a.exec("DELETE FROM books WHERE novel_url = '/n/2'")
        // Deleted and made again before the sync: it never left.
        a.exec("DELETE FROM books WHERE novel_url = '/n/3'")
        a.save(Book(3))
        val moved = SyncIds.novelId(SOURCE + 1, "/n/1")
        assertEquals(
            listOf(
                SyncEdit.PutNovel(moved, SOURCE + 1, "/n/1", Membership(true, 0), snapshot(1)),
                SyncEdit.PutChapterState(
                    SyncIds.chapterId(moved, "/c/1"), moved, "/c/1", read(ReadCause.BULK), T, chapterTitle = "Chapter 1", chapterNumber = 1.0,
                ),
                put(1).copy(membership = Membership(false, 4)),
                put(2).copy(membership = Membership(false, 5)),
            ),
            a.sent(),
        )
        a.assertQuiet()
    }

    /** Desktop only: no write path renames a row in place today, and the trigger covers one that would. */
    @Test fun aRowRenamedInPlaceLeavesAndEnters() {
        val a = Device()
        a.save(Book(1))
        a.save(Book(2, favorite = false))
        a.sent()

        a.exec("UPDATE books SET novel_url = '/n/8' WHERE novel_url = '/n/2'")
        assertEquals(emptyList<String>(), a.notes())
        a.exec("UPDATE books SET novel_url = '/n/9' WHERE novel_url = '/n/1'")
        assertEquals(listOf("novel 1 left", "novel 9 membership"), a.notes())
        // Onto a local book, which does not sync: it only leaves.
        a.exec("UPDATE books SET source_id = 0 WHERE novel_url = '/n/9'")
        assertEquals(listOf("novel 1 left", "novel 9 membership", "novel 9 left"), a.notes())
        assertEquals(listOf(put(1).copy(membership = Membership(false, 1))), a.sent())
        a.assertQuiet()
    }

    /** Desktop only: a chapter exists when the book lists it, so state of any other goes nowhere. */
    @Test fun stateOfAChapterTheBookDoesNotListIsNotSent() {
        val a = Device()
        a.save(Book(1, chapters = listOf(1)))
        a.sent()
        a.setRead(1, 5, read = true, firstReadAt = T)
        assertTrue(a.notes().isNotEmpty())
        a.assertQuiet()
    }

    @Test fun aFailedTransactionKeepsTheNotes() {
        val a = Device()
        a.save(Book(1))
        try {
            a.sync { check(queued(0, 10).size == 1); throw IllegalStateException("stop") }
            fail("The failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("stop", expected.message)
        }
        assertEquals(listOf("novel 1 membership"), a.notes())
        assertEquals(listOf(entered(1)), a.sent())

        // Nor does the mirror remember the chapters it read in a transaction that failed.
        a.chapter(1, 1)
        try {
            a.sync { put(chapterRecord(1, 1, firstReadAt = T), 1); throw IllegalStateException("stop") }
            fail("The failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals(listOf("1/1|0|null"), a.chapters())
        }
        a.chapter(1, 2)
        a.pull(chapterRecord(1, 2, firstReadAt = T))
        assertEquals(listOf("1/1|0|null", "1/2|1|$T"), a.chapters())
    }

    /** A block that suspends keeps the lock and its transaction until it ends, and commits or rolls back whole. */
    @Test fun aTransactionThatSuspendsStaysOneTransaction() = runBlocking {
        val a = Device()
        a.database.transaction { sql ->
            sql.execute("INSERT INTO categories (name, sort_order, is_default, is_hidden) VALUES ('Kept', 0, 0, 0)")
            kotlinx.coroutines.delay(10)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.yield() }
            sql.execute("UPDATE categories SET sort_order = 1 WHERE name = 'Kept'")
        }
        assertEquals(listOf("1|Kept|1|0"), a.categories())
        try {
            a.database.transaction { sql ->
                sql.execute("INSERT INTO categories (name, sort_order, is_default, is_hidden) VALUES ('Lost', 0, 0, 0)")
                kotlinx.coroutines.delay(10)
                throw IllegalStateException("stop")
            }
            fail("The failure was swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("stop", expected.message)
        }
        assertEquals(listOf("1|Kept|1|0"), a.categories())
        assertEquals(listOf("category 1 changed", "category 1 changed"), a.notes())
    }

    @Test fun cancellingTheCallerRollsTheTransactionBack() = runBlocking {
        val a = Device()
        val inside = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            a.database.transaction { sql ->
                sql.execute("INSERT INTO categories (name, sort_order, is_default, is_hidden) VALUES ('Lost', 0, 0, 0)")
                inside.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        kotlinx.coroutines.withTimeout(10_000) {
            inside.await()
            job.cancelAndJoin()
        }
        assertEquals(emptyList<String>(), a.categories())
        assertEquals(emptyList<String>(), a.notes())
    }

    // ---- What the service takes ----

    @Test fun textIsReadAsTheServiceTakesIt() {
        val a = Device()
        // Each of these takes two `Char`s, and the service counts it once.
        val long = "\uD835\uDD0A".repeat(600)
        val cut = "\uD835\uDD0A".repeat(500)
        val category = a.category(long)
        val nameless = a.category("")
        a.saveRaw("/n/1", long, "", "", NovelOverrides(title = "", author = long), category)
        a.saveRaw("/n/2", "", null, "data:image/png;base64," + "c".repeat(2048))
        val far = "/n/" + "u".repeat(700)
        a.saveRaw(far, "", "Author 3", "https://covers.test/3")
        val sent = a.sent()
        assertEquals(
            listOf(
                SyncEdit.PutCategory(a.categoryId(category)!!, cut, 0, false),
                // The service takes no empty name.
                SyncEdit.PutCategory(a.categoryId(nameless)!!, " ", 0, false),
                put(1).copy(
                    membership = Membership(true, 0), snapshot = NovelSnapshot(cut), overrides = SyncOverrides(author = cut),
                ),
                put(1).copy(category = Choice.Set(a.categoryId(category)!!)),
                // With no title, the address is what a device shows. An image is no address.
                put(2).copy(membership = Membership(true, 0), snapshot = NovelSnapshot("/n/2")),
                // An address is cut like any title.
                SyncEdit.PutNovel(
                    SyncIds.novelId(SOURCE, far), SOURCE, far, Membership(true, 0),
                    NovelSnapshot(far.take(500), "Author 3", "https://covers.test/3"),
                ),
            ),
            sent,
        )

        // The answers say what was sent. The rows keep what they hold, and nothing is sent again.
        assertEquals(long, a.text("SELECT override_author FROM books WHERE novel_url = '/n/1'"))
        assertEquals(long, a.text("SELECT name FROM categories WHERE id = ?", category))
        assertEquals("", a.text("SELECT name FROM categories WHERE id = ?", nameless))
        a.assertQuiet()

        // A change the service would not see is no change.
        a.exec("UPDATE books SET override_title = NULL, override_author = ? WHERE novel_url = '/n/1'", cut + "more")
        a.exec("UPDATE categories SET name = ? WHERE id = ?", cut + "more", category)
        a.exec("UPDATE categories SET name = ' ' WHERE id = ?", nameless)
        assertEquals(3, a.notes().size)
        a.assertQuiet()

        // One it would see is sent as it takes it.
        a.exec("UPDATE books SET override_title = ? WHERE novel_url = '/n/1'", "Mine")
        assertEquals(listOf(put(1).copy(overrides = SyncOverrides("Mine", cut))), a.sent())
    }

    @Test fun aLongCategoryNameStaysWholeWhenAnotherDeviceChangesSomethingElse() {
        val a = Device()
        val row = a.category("Fantasy")
        a.sent()
        val id = a.categoryId(row)!!
        val long = "n".repeat(600)
        // The rename still waits for its answer.
        a.exec("UPDATE categories SET name = ? WHERE id = ?", long, row)
        assertEquals(listOf(SyncEdit.PutCategory(id, name = long.take(500))), a.edits())
        a.pull(categoryRecord(id, "Fantasy", order = 4))
        assertEquals(listOf("$row|$long|4|0"), a.categories())
        // And after it was answered.
        a.sent()
        a.pull(categoryRecord(id, long.take(500), order = 4, hidden = true))
        assertEquals(listOf("$row|$long|4|1"), a.categories())
        a.assertQuiet()
    }

    @Test fun aLongOverrideStaysWholeWhenAnotherDeviceChangesTheOther() {
        val a = Device()
        val long = "n".repeat(600)
        val cut = long.take(500)
        a.save(Book(1, author = long))
        a.save(Book(2, title = long))
        a.sent()
        a.pull(
            novelRecord(1, overrides = SyncOverrides("Theirs", cut)),
            novelRecord(2, overrides = SyncOverrides(cut, "Them")),
        )
        assertEquals(listOf("1|1|null|null|Theirs|$long", "2|1|null|null|$long|Them"), a.novels())
        // One that is taken away goes, and the other still stays.
        a.pull(novelRecord(1, overrides = SyncOverrides(author = cut)), novelRecord(2, overrides = SyncOverrides(cut)))
        assertEquals(listOf("1|1|null|null|null|$long", "2|1|null|null|$long|null"), a.novels())
        // And one that differs is replaced.
        a.pull(novelRecord(1, overrides = SyncOverrides(author = "Them")), novelRecord(2))
        assertEquals(listOf("1|1|null|null|null|Them", "2|1|null|null|null|null"), a.novels())
        a.assertQuiet()
    }

    @Test fun whatTheServiceCouldNotAddressStaysOnThisComputer() {
        val a = Device()
        fun address(prefix: String, length: Int) = prefix + "x".repeat(length - prefix.length)
        val far = a.saveRaw(address("/n/", 2049), "Far", null, null, chapters = listOf("/c/1"))
        a.markRead(far, "/c/1", T)
        val near = a.saveRaw("/n/3", "Novel 3", "Author 3", "https://covers.test/3", chapters = listOf(address("/c/", 2049), "/c/3"))
        a.markRead(near, address("/c/", 2049), T)
        a.markRead(near, "/c/3", T)
        // [saveRaw] names each chapter by its place in the list.
        assertEquals(
            listOf(entered(3), state(3, 3).copy(read = read(ReadCause.BULK), firstReadAt = T, chapterTitle = "Chapter 1", chapterNumber = 1.0)),
            a.sent(),
        )
        a.assertQuiet()

        // Nor does a later change to one of them go out.
        a.exec("UPDATE books SET user_rating = 5, override_title = 'Mine' WHERE novel_url = ?", far.url)
        a.exec("UPDATE reading_states SET state = json_set(state, '$.value.status', 'UNREAD') WHERE chapter_url != '/c/3'")
        a.exec("DELETE FROM books WHERE novel_url = ?", far.url)
        assertTrue(a.notes().isNotEmpty())
        a.assertQuiet()

        // The longest address the service takes is synced.
        val edge = a.saveRaw(address("/n/", 2048), "Novel 4", null, null, chapters = listOf(address("/c/", 2048)))
        a.markRead(edge, address("/c/", 2048), T)
        val novelId = SyncIds.novelId(SOURCE, edge.url)
        assertEquals(
            listOf(
                SyncEdit.PutNovel(novelId, SOURCE, edge.url, Membership(true, 0), NovelSnapshot("Novel 4")),
                SyncEdit.PutChapterState(
                    SyncIds.chapterId(novelId, address("/c/", 2048)), novelId, address("/c/", 2048), read(ReadCause.BULK), T,
                    chapterTitle = "Chapter 0", chapterNumber = 0.0,
                ),
            ),
            a.sent(),
        )
    }

    // ---- Chapter labels and where to resume ----

    /** A book in the library whose source names its chapters [names], numbered [numbers]. */
    private fun Device.labelled(n: Int, names: List<String>, numbers: List<Float>) = library.extensionWrite { db ->
        db.putBook(SavedBook(
            key = key(n), novel = Novel("/n/$n", "Novel $n", Language.EN, author = "Author $n", thumbnailUrl = "https://covers.test/$n",
                initialized = true),
            chapters = names.indices.map { Chapter("/c/${it + 1}", names[it], 0L, numbers[it]) }, favorite = true, addedAt = 1,
        ))
    }

    /** The reader opens chapter [c] of book [n] with history recording on: the history takes it. */
    private fun Device.open(n: Int, c: Int, at: Long = T + c) =
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key(n), "/c/$c"), "Novel $n", "Chapter $c"), at)

    /** Where the book resumes here, which the reader writes in incognito too. Sync does not read it. */
    private fun Device.resumeAt(n: Int, url: String) = library.updateBookMetadata(key(n)) { it.copy(resumeChapterUrl = url) }

    private fun resume(
        n: Int,
        c: Int,
        title: String? = "Chapter $c",
        number: Double? = c.toDouble(),
        knownRead: Boolean = false,
    ) = SyncEdit.PutResume(novelId(n), chapterId(n, c), chapterTitle = title, chapterNumber = number, knownRead = knownRead)

    /**
     * A label goes as the service takes it, or the whole push would fail: the title trimmed and cut to 500
     * characters, which a character of two `Char`s counts as one, the number from 0 to 1e9 and as the
     * source wrote it, and a blank title or a number out of range, such as the -1 of a chapter with none, not at all.
     */
    @Test fun aChaptersLabelGoesAsTheServiceTakesIt() {
        val a = Device()
        val names = listOf("  Trimmed  ", "   ", "x".repeat(600), "", "\uD83D\uDE00".repeat(501), "Twelve point one", "Top")
        val numbers = listOf(3f, -1f, 2e9f, 0f, 1e9f, 12.1f, 1_000_000_000.5f)
        a.labelled(1, names, numbers)
        for (c in names.indices) a.markRead(a.key(1), "/c/${c + 1}", T)
        val labels = a.sent().filterIsInstance<SyncEdit.PutChapterState>().map { it.chapterTitle to it.chapterNumber }
        assertEquals(
            listOf(
                "Trimmed" to 3.0, null to null, "x".repeat(500) to null, null to 0.0, "\uD83D\uDE00".repeat(500) to 1e9,
                "Twelve point one" to 12.1, "Top" to 1e9,
            ),
            labels,
        )
        a.assertQuiet()
    }

    /** The source renames a chapter read here: its label goes alone. One nobody read is not sync's to hold. */
    @Test fun aRenamedChapterReadHereSendsItsLabel() {
        val a = Device()
        a.save(Book(1, chapters = (1..3).toList()))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.chapter(1, 2, firstReadAt = T)
        a.sent()
        a.pulledAll()
        a.library.extensionWrite { db ->
            val book = db.query("SELECT $BOOK_COLUMNS FROM books WHERE novel_url = '/n/1'") { readBookRow(it, emptyList()) }.single()
            db.putBook(book.copy(chapters = book.chapters.map { it.copy(name = "New ${it.name}", chapterNumber = it.chapterNumber + 0.5f) }))
        }
        assertEquals(listOf("novel 1 chapters"), a.notes())
        assertEquals(
            listOf(1, 2).map { state(1, it).copy(chapterTitle = "New Chapter $it", chapterNumber = it + 0.5) },
            a.sent(),
        )
        a.assertQuiet()
    }

    private fun Device.rename(n: Int, c: Int, name: String) = library.extensionWrite { db ->
        val book = db.query("SELECT $BOOK_COLUMNS FROM books WHERE novel_url = '/n/$n'") { readBookRow(it, emptyList()) }.single()
        db.putBook(book.copy(chapters = book.chapters.map { if (it.url == "/c/$c") it.copy(name = name) else it }))
    }

    /** A read state the service refused is asked about again when a rename weighs the chapter, as the user's own choice. */
    @Test fun aRenameAsksAgainAboutARefusedReadState() {
        val a = Device()
        a.save(Book(1, chapters = listOf(1, 2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()
        a.pulledAll()
        a.setRead(1, 1, read = false)
        a.sync { for (entry in queued(0, 100)) replace(entry.copy(rejection = Rejection.QUOTA_EXCEEDED)) }
        a.rename(1, 1, "Renamed")
        assertEquals(listOf("novel 1 chapters"), a.notes())
        assertEquals(listOf(state(1, 1).copy(read = ReadIntent(false, ReadCause.EXPLICIT), chapterTitle = "Renamed")), a.sent())
        a.assertQuiet()
    }

    /** A rename found while the library is queued in chunks sends its label in a later chunk. */
    @Test fun aRenameFoundWhileSeedingSendsItsLabelInALaterChunk() {
        val a = Device()
        a.save(Book(1, chapters = listOf(1, 2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()
        a.pulledAll()
        a.rename(1, 1, "Renamed")
        val between = ArrayList<List<String>>()
        a.seed(5) { between += a.notes() }
        assertEquals(listOf("chapter 1/1 label"), between.first())
        assertEquals(listOf(state(1, 1).copy(chapterTitle = "Renamed")), a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    /**
     * An older version sent no labels or resumes. Once sync holds all the account has, what it lacks goes:
     * before, a newer one from another device may be on its way.
     */
    @Test fun whatAnOlderVersionDidNotSendFillsOnlyTheGapsOnceSyncHoldsTheAccount() {
        val a = Device()
        a.save(Book(1, chapters = (1..3).toList()))
        a.save(Book(2, chapters = listOf(1)))
        a.save(Book(3, chapters = listOf(1)))
        for (c in 1..2) a.chapter(1, c, read = true, firstReadAt = T)
        a.sent()
        // Opened while an older version ran: it noted nothing of them. Book 3 was read only in incognito.
        a.exec("DROP TRIGGER ${DesktopLibraryMirror.PREFIX}chapter_opened")
        a.open(1, 1)
        a.open(1, 2)
        a.open(2, 1)
        a.resumeAt(3, "/c/1")
        // As an older version left it: records with no label, no resume, and no notes that wait for one.
        a.sync { queued(0, 10_000).forEach { dequeue(listOf(it.position)) } }
        a.exec("DELETE FROM sync_changes")
        a.pull(chapterRecord(1, 1).copy(chapterTitle = null, chapterNumber = null), chapterRecord(1, 2))
        a.pull(SyncRecord.Resume(novelId(2), chapterId(2, 1), seq = ++seq, hlc = STAMP))
        a.install()
        assertEquals(listOf("chapter 1/1 backfill", "chapter 1/2 backfill", "resume 1 backfill", "resume 2 backfill"), a.notes())
        // They wait for a full pull, through collecting and seeding alike, and the scheduler does not hurry for them.
        assertEquals(LocalChange.CHAPTERS, a.library.localChange())
        assertEquals(emptyList<SyncEdit>(), a.edits())
        assertEquals(1, a.seed(5))
        assertEquals(4, a.notes().size)

        a.pulledAll()
        assertEquals(listOf(state(1, 1), resume(1, 2, knownRead = true)), a.sent())
        a.assertQuiet()
    }

    /** The chapter the reader opened last, as the history has it, with its label. */
    @Test fun whereToResumeIsTheChapterOpenedLast() {
        val a = Device()
        a.save(Book(1, chapters = (1..3).toList()))
        a.sent()
        a.pulledAll()
        a.open(1, 3)
        assertEquals(listOf("resume 1 opened"), a.notes())
        // Reading is not in a hurry: a resume waits as chapters do.
        assertEquals(LocalChange.CHAPTERS, a.library.localChange())
        assertEquals(listOf(resume(1, 3)), a.sent())
        // The same chapter again is nothing new; another one is, and a newer resume with no label clears it.
        a.open(1, 3, at = T + 10)
        a.edits()
        a.assertQuiet()
        a.library.updateBookMetadata(a.key(1)) { book ->
            book.copy(chapters = book.chapters.map { if (it.url == "/c/1") it.copy(name = " ", chapterNumber = -1f) else it })
        }
        a.open(1, 1, at = T + 11)
        assertEquals(listOf(resume(1, 1, title = null, number = null)), a.sent())
        // Nor does a chapter that is not in the list go, nor one of a novel outside the library.
        a.open(1, 9, at = T + 12)
        a.edits()
        a.assertQuiet()
        a.save(Book(2, favorite = false, chapters = listOf(1)))
        a.open(2, 1)
        a.assertQuiet()
    }

    /**
     * In incognito the history records nothing, though the book still resumes where the reader left it.
     * Sync reads only the history: what was read in incognito never goes, when the novel enters the
     * library or with the backfill after an update.
     */
    @Test fun whatIsReadInIncognitoStaysOnThisComputer() {
        val a = Device()
        a.save(Book(1, favorite = false, chapters = (1..2).toList()))
        a.save(Book(2, chapters = (1..2).toList()))
        a.sent()
        a.pulledAll()
        a.resumeAt(1, "/c/2")
        a.resumeAt(2, "/c/2")
        a.assertQuiet()
        a.exec("UPDATE books SET favorite = 1 WHERE novel_url = '/n/1'")
        assertEquals(listOf(entered(1)), a.sent())
        a.exec("DROP TRIGGER ${DesktopLibraryMirror.PREFIX}chapter_opened")
        a.install()
        a.edits()
        a.assertQuiet()
    }

    /** A novel that enters says where to resume it, once sync holds all the account has, and only if sync knows of nowhere. */
    @Test fun aNovelThatEntersSaysWhereToResumeItWhenSyncKnowsNowhere() {
        val a = Device()
        a.save(Book(1, favorite = false, chapters = (1..2).toList()))
        a.save(Book(2, favorite = false, chapters = (1..2).toList()))
        a.open(1, 2)
        a.open(1, 1, at = T)
        a.open(2, 2)
        a.pull(SyncRecord.Resume(novelId(2), chapterId(2, 1), seq = ++seq, hlc = STAMP, chapterTitle = "Chapter 1", chapterNumber = 1.0))
        a.exec("UPDATE books SET favorite = 1")
        assertEquals(listOf(entered(1), entered(2)), a.sent())
        assertEquals(listOf("resume 1 backfill", "resume 2 backfill"), a.notes())
        a.pulledAll()
        assertEquals(listOf(resume(1, 2)), a.sent())
        a.assertQuiet()
    }

    // ---- From sync to the app ----

    @Test fun aNovelFromTheServiceGetsARowAndItsChaptersWhenTheyCome() {
        val a = Device()
        val fantasy = "cat_fantasy"
        a.pull(
            chapterRecord(1, 1, firstReadAt = T),
            novelRecord(1, category = fantasy, rating = 9, overrides = SyncOverrides("Theirs", "Them")),
            novelRecord(2, inLibrary = false, rating = 2),
            SyncRecord.Novel(novelId(3), SOURCE, "/n/3", true, 1, seq = ++seq, hlc = STAMP),
            chapterRecord(1, 2, read = false, firstReadAt = T + 1),
        )
        assertEquals(listOf("3|1|null|null|null|null"), a.novels())
        a.pull(categoryRecord(fantasy, "Fantasy", 3, hidden = true))
        // Shown from the snapshot until its source is opened here; with no snapshot, the URL stands in for the title.
        val one = a.library.book(a.key(1))!!
        assertEquals(listOf("Novel 1", "Author 1", "https://covers.test/1"), listOf(one.novel.title, one.novel.author, one.novel.thumbnailUrl))
        assertTrue(one.chaptersIncomplete && one.chapters.isEmpty() && one.addedAt > 0)
        assertEquals("/n/3", a.library.book(a.key(3))!!.novel.title)

        assertEquals(listOf("1|Fantasy|3|1"), a.categories())
        assertEquals(listOf("1|1|1|9|Theirs|Them", "3|1|null|null|null|null"), a.novels().sorted())
        a.assertQuiet()

        // The chapter list is fetched later: each new chapter takes the state sync holds for it.
        a.library.applyRefresh(a.key(1), Novel("/n/1", "Novel 1", Language.EN, initialized = true),
            (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }, requireFavorite = true, now = 1L)
        // At once, in the transaction that stores the list: no sync has to run first.
        assertEquals(listOf("1/1|1|$T", "1/2|0|${T + 1}", "1/3|0|null"), a.chapters())
        assertEquals(setOf("/c/1"), a.library.book(a.key(1))!!.readChapters)
        assertTrue("novel 1 listed" in a.notes())
        // The next sync finds the chapters as sync has them, and sends nothing.
        a.assertQuiet()
        assertEquals(listOf("1/1|1|$T", "1/2|0|${T + 1}", "1/3|0|null"), a.chapters())
    }

    @Test fun aFirstListTakesNothingFromAnAccountThatLeftOrForABookOutOfTheLibrary() {
        val a = Device()
        a.pull(novelRecord(1), chapterRecord(1, 1, firstReadAt = T), novelRecord(2), chapterRecord(2, 1, firstReadAt = T))
        val chapters = listOf(Chapter("/c/1", "Chapter 1", 0L, 1f))
        // The novel left the library before its list came: its chapters are not sync's to write.
        a.library.favorite(a.key(2), false)
        a.library.applyRefresh(a.key(2), Novel("/n/2", "Novel 2", Language.EN), chapters, requireFavorite = false, now = 1L)
        assertEquals(emptySet<String>(), a.library.book(a.key(2))!!.readChapters)
        // Signed out: the records an account left are not taken.
        runBlocking { a.database.transaction { it.execute("DELETE FROM sync_state", emptyList()) } }
        a.library.applyRefresh(a.key(1), Novel("/n/1", "Novel 1", Language.EN), chapters, requireFavorite = true, now = 1L)
        assertEquals(emptySet<String>(), a.library.book(a.key(1))!!.readChapters)
    }

    @Test fun aFirstListLeavesAReadStateHereAndABookOutOfTheLibraryAlone() {
        val a = Device()
        a.pull(
            novelRecord(1), chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, firstReadAt = T), chapterRecord(1, 3, firstReadAt = T),
            novelRecord(2), chapterRecord(2, 1),
        )
        // A chapter that has a read state here keeps it.
        a.chapter(1, 1)
        a.chapter(1, 2, read = false, firstReadAt = T - 5)
        a.chapter(2, 1)
        // A row that is unread and was never read holds nothing to keep.
        a.chapter(1, 3)
        a.setRead(1, 3, read = false, firstReadAt = null)
        fun state(n: Int, c: Int) = a.library.readReadingState(ChapterKey(a.key(n), "/c/$c"))?.let { "${it.status}|${it.firstReadAt}" }
        assertEquals("UNREAD|null", state(1, 3))
        runBlocking { a.database.transaction { DesktopLibraryMirror.takeSyncedReadState(it, a.key(1), listOf("/c/1", "/c/2", "/c/3")) } }
        assertEquals("READ|$T", state(1, 1))
        assertEquals("UNREAD|${T - 5}", state(1, 2))
        assertEquals("READ|$T", state(1, 3))
        // Out of the library, sync's records are not the book's.
        a.library.favorite(a.key(2), false)
        runBlocking { a.database.transaction { DesktopLibraryMirror.takeSyncedReadState(it, a.key(2), listOf("/c/1")) } }
        assertEquals("UNKNOWN|null", state(2, 1))
    }

    @Test fun aLibraryUpdateListsANovelFromTheServiceAndItsChaptersTakeWhatSyncKnowsAtOnce() = runBlocking {
        val a = Device()
        a.pull(novelRecord(1), chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 3, read = false, firstReadAt = T + 1))
        a.assertQuiet()
        var listed = 3
        val source = object : ChapterListSource {
            override val name = "Source"
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel.copy(title = "Novel 1", language = Language.EN)
            override suspend fun getChapterList(novel: Novel) = (1..listed).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        }
        val updater = LibraryUpdater(a.library) { if (it == SOURCE) source else null }
        suspend fun update() = updater.run(a.library.saved(), 1, { _, _, _ -> }, { _, _ -> })

        // The first list is not news, and its chapters take the read state that waited in sync.
        val first = update()
        assertEquals(listOf(1, 0, 0, 0), listOf(first.checked, first.newChapters, first.warnings, first.errors))
        assertEquals(emptyList<DesktopUpdateEntry>(), a.library.libraryUpdates())
        assertEquals(emptyList<DesktopUpdateIssue>(), a.library.updateIssues())
        val book = a.library.book(a.key(1))!!
        assertTrue(!book.chaptersIncomplete && book.chapters.size == 3 && book.novel.language == Language.EN)
        // What was read elsewhere shows before any sync runs.
        assertEquals(setOf("/c/1"), book.readChapters)
        assertEquals(listOf("1/1|1|$T", "1/2|0|null", "1/3|0|${T + 1}"), a.chapters())
        assertTrue("novel 1 listed" in a.notes())
        // Sync takes it up with the next edit, not a reading session later.
        assertEquals(LocalChange.EDIT, a.library.localChange())
        a.assertQuiet()
        assertNull(a.library.localChange())
        assertEquals(listOf("1/1|1|$T", "1/2|0|null", "1/3|0|${T + 1}"), a.chapters())

        // A later chapter is news, and waits as reading does.
        listed = 4
        assertEquals(1, update().newChapters)
        assertEquals(listOf("/c/4"), a.library.libraryUpdates().map { it.key.url })
        assertEquals(listOf("novel 1 chapters"), a.notes())
        assertEquals(LocalChange.CHAPTERS, a.library.localChange())
        a.assertQuiet()
        assertEquals(listOf("1/1|1|$T", "1/2|0|null", "1/3|0|${T + 1}", "1/4|0|null"), a.chapters())
    }

    /**
     * A novel from another device, read there, as 0.1.0-alpha.3 and alpha.4 left it: the records came
     * before its chapters, which a refresh listed later, and the note that list left is gone. Its chapters
     * show what was read there with the first sync of the next run, with no note to weigh.
     */
    @Test fun chaptersListedBeforeThisVersionTakeTheReadStateSyncHoldsWithTheFirstSync() {
        val a = Device()
        a.pull(
            novelRecord(1), chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, firstReadAt = T + 1),
            chapterRecord(1, 3), chapterRecord(1, 4, read = false, firstReadAt = T + 3), chapterRecord(1, 6, firstReadAt = T + 5),
        )
        // The records found no chapter to show.
        assertEquals(emptyList<String>(), a.chapters())
        for (c in 1..5) a.chapter(1, c)
        // A row that is unread and never read, such as one a reader prepared, holds nothing either.
        a.setRead(1, 3, read = false, firstReadAt = null)
        a.exec("DELETE FROM sync_changes")
        // Sync ran meanwhile in this run, and finds nothing to weigh.
        a.assertQuiet()
        assertEquals(emptySet<String>(), a.library.book(a.key(1))!!.readChapters)

        // The app starts again, on this version.
        val mirror = DesktopLibraryMirror(Random(7))
        val store = SqlSyncStore(a.database, mirror)
        assertEquals(emptyList<QueuedEdit>(), runBlocking { store.transaction { queued(0, 100) } })
        assertEquals(listOf("1/1|1|$T", "1/2|1|${T + 1}", "1/3|1|null", "1/4|0|${T + 3}", "1/5|0|null"), a.chapters())
        assertEquals(setOf("/c/1", "/c/2", "/c/3"), a.library.book(a.key(1))!!.readChapters)
        a.assertQuiet()
        // What it wrote is the window's to show, though it pulled and sent nothing.
        assertTrue(mirror.takeWritten())
        assertTrue(!mirror.takeWritten())

        // A chapter listed later still takes its record, with its own note, also over a row that holds nothing.
        a.setRead(1, 6, read = false, firstReadAt = null)
        a.chapter(1, 6)
        assertEquals(listOf("novel 1 chapters"), a.notes())
        assertEquals(emptyList<QueuedEdit>(), runBlocking { store.transaction { queued(0, 100) } })
        assertEquals("1/6|1|${T + 5}", a.chapters().last())
        assertTrue(mirror.takeWritten())
    }

    @Test fun whatSyncHoldsDoesNotUndoAChangeMadeHereThatWaitsToBeSent() {
        val a = Device()
        a.pull(novelRecord(1), chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, firstReadAt = T))
        a.chapter(1, 1)
        a.chapter(1, 2)
        a.exec("DELETE FROM sync_changes")
        // Read here, then marked unread again, before any sync: the user's last word.
        a.setRead(1, 1, read = true)
        a.setRead(1, 1, read = false, firstReadAt = null)
        val unread = state(1, 1).copy(read = ReadIntent(false, ReadCause.EXPLICIT))
        // The app starts again, on this version: its first sync weighs the change, then what sync holds.
        val store = SqlSyncStore(a.database, DesktopLibraryMirror(Random(7)))
        assertEquals(listOf<SyncEdit>(unread), runBlocking { store.transaction { queued(0, 100) } }.map { it.edit })
        assertEquals(listOf("1/1|0|null", "1/2|1|$T"), a.chapters())
        // Another run weighs the library again, and the edit that waits still wins. The service keeps the
        // earliest first read, so the chapter shows it, as it will once the edit is answered.
        runBlocking { SqlSyncStore(a.database, DesktopLibraryMirror(Random(8))).transaction { queued(0, 100) } }
        assertEquals(listOf("1/1|0|$T", "1/2|1|$T"), a.chapters())
        assertEquals(listOf<SyncEdit>(unread), a.edits())
    }

    /**
     * Sync now in the running app. The chapters take what sync holds as the engine
     * collects, and the service has nothing new, so the report is empty: the mirror says it wrote.
     */
    @Test fun aSyncThatOnlyGaveChaptersTheirReadStateSaysItWroteTheLibrary() = runBlocking {
        val a = Device()
        a.pull(novelRecord(1))
        a.chapter(1, 1)
        a.chapter(1, 2)
        a.engine.sync()
        a.mirror.takeWritten()
        // Another device reads a chapter this one does not list yet: there is nothing to show it on.
        service[chapterRecord(1, 3).ref] = chapterRecord(1, 3, firstReadAt = T)
        a.engine.sync()
        assertEquals(listOf("1/1|0|null", "1/2|0|null"), a.chapters())
        assertTrue(!a.mirror.takeWritten())
        // A library update lists it, and the next sync gives it its read state.
        a.chapter(1, 3)
        assertEquals(SyncReport(completedPull = true), a.engine.sync())
        assertEquals(setOf("/c/3"), a.library.book(a.key(1))!!.readChapters)
        assertTrue(a.mirror.takeWritten())
    }

    @Test fun aRecordIsWrittenOverTheRow() {
        val a = Device()
        val fantasy = a.category("Fantasy", order = 1)
        a.save(Book(1, category = fantasy, rating = 4, title = "Mine", chapters = listOf(2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()
        val id = a.categoryId(fantasy)!!
        val other = "cat_other"
        val untouched = a.library.extensionRead { db -> db.query("SELECT metadata FROM books") { it.getString(1) }.single() }

        a.pull(
            categoryRecord(id, "Fiction", 7, hidden = true), categoryRecord(other, "Other"),
            novelRecord(1, category = other, rating = 10, overrides = SyncOverrides(author = "Them")),
            chapterRecord(1, 1, read = false, firstReadAt = T - 9), chapterRecord(1, 2, firstReadAt = T + 9),
        )
        assertEquals(listOf("$fantasy|Fiction|7|1", "${fantasy + 1}|Other|0|0"), a.categories())
        assertEquals(listOf("1|1|${fantasy + 1}|10|null|Them"), a.novels())
        assertEquals(listOf("1/2|1|${T + 9}", "1/1|0|${T - 9}"), a.chapters())
        a.assertQuiet()

        // The first read is the service's too, also when it is later or gone: a restore can do both.
        a.pull(chapterRecord(1, 1, firstReadAt = T), chapterRecord(1, 2, read = false), novelRecord(1))
        assertEquals(listOf("1/2|0|null", "1/1|1|$T"), a.chapters())
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        // Sync wrote only its own columns of the book.
        assertEquals(untouched, a.library.extensionRead { db -> db.query("SELECT metadata FROM books") { it.getString(1) }.single() })
        a.assertQuiet()
    }

    @Test fun whatIsStillQueuedIsNotWrittenOver() {
        val a = Device()
        val fantasy = a.category("Fantasy", order = 1)
        val mine = a.category("Mine")
        a.save(Book(1, chapters = listOf(1)))
        a.save(Book(2))
        a.sent()
        val id = a.categoryId(fantasy)!!

        // Each of these waits in the queue when the records below arrive.
        a.exec("UPDATE books SET user_rating = 5, category_id = ?, override_author = 'Me' WHERE novel_url = '/n/1'", mine)
        a.setRead(1, 1, read = true, firstReadAt = T)
        a.category(fantasy, "Renamed", order = 1)
        a.category(mine, "Mine", order = 5, hidden = true)
        val waiting = a.edits()
        assertEquals(4, waiting.size)
        val theirs = arrayOf(
            categoryRecord(id, "Theirs", 8, hidden = true),
            categoryRecord(a.categoryId(mine)!!, "Theirs too", 9),
            novelRecord(1, category = id, rating = 9, overrides = SyncOverrides("Theirs")),
            novelRecord(2, category = id, rating = 9, overrides = SyncOverrides("Theirs")),
            chapterRecord(1, 1, read = false, firstReadAt = T - 1),
        )
        a.pull(*theirs)
        // The name of one category, the order and hidden of the other, the novel's three fields and
        // the chapter's flag and first read stay as the user left them.
        assertEquals(listOf("$fantasy|Renamed|8|1", "$mine|Theirs too|5|1"), a.categories())
        assertEquals(listOf("1|1|$mine|5|null|Me", "2|1|$fantasy|9|Theirs|null"), a.novels())
        assertEquals(listOf("1/1|1|$T"), a.chapters())
        assertEquals(waiting, a.edits())

        // Once the service has answered, its record is the row.
        a.sent()
        a.pull(*theirs)
        assertEquals(listOf("$fantasy|Theirs|8|1", "$mine|Theirs too|9|0"), a.categories())
        assertEquals(listOf("1|1|$fantasy|9|Theirs|null", "2|1|$fantasy|9|Theirs|null"), a.novels())
        assertEquals(listOf("1/1|0|${T - 1}"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aChoiceToLeaveOrDeleteWaitsForItsAnswer() {
        val a = Device()
        val fantasy = a.category("Fantasy")
        a.save(Book(1))
        a.save(Book(2))
        val id = (a.sent().first() as SyncEdit.PutCategory).categoryId
        a.pull(categoryRecord(id, "Fantasy"), novelRecord(1), novelRecord(2))

        a.library.favorite(a.key(1), false)
        a.exec("DELETE FROM books WHERE novel_url = '/n/2'")
        a.library.deleteCategory(fantasy)
        assertEquals(3, a.edits().size)
        // The service has not heard yet, and says what it said before.
        a.pull(categoryRecord(id, "Fantasy"), novelRecord(1, rating = 4), novelRecord(2))
        assertEquals(emptyList<String>(), a.categories())
        assertEquals(listOf("1|0|null|null|null|null"), a.novels())
        assertEquals(3, a.sent().size)
        a.assertQuiet()
    }

    @Test fun aRemovalOnTheServiceTakesTheNovelOutOfTheLibraryAndKeepsItsRow() {
        val a = Device()
        a.save(Book(1, rating = 5, chapters = listOf(2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.sent()

        a.pull(
            chapterRecord(1, 2, firstReadAt = T),
            novelRecord(1, inLibrary = false, revision = 2, rating = 9), chapterRecord(1, 1, read = false),
        )
        // Out of the library, sync leaves the row and its chapters as they are: the chapter
        // state that came before the removal is written, the one after it is not.
        assertEquals(listOf("1|0|null|5|null|null"), a.novels())
        assertEquals(listOf("1/2|1|$T", "1/1|1|$T"), a.chapters())
        a.assertQuiet()

        // A record that is not in the library makes no row either.
        a.pull(novelRecord(2, inLibrary = false))
        assertEquals(1, a.novels().size)
    }

    @Test fun aNovelTheServiceAddsToARowAlreadyHereIsWeighedAgainstIt() {
        val a = Device()
        a.save(Book(1, favorite = false, rating = 4, chapters = listOf(2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.pull(chapterRecord(1, 2, firstReadAt = T + 1))
        assertEquals(listOf("1/2|0|null", "1/1|1|$T"), a.chapters())

        a.pull(novelRecord(1, revision = 3, rating = 9, overrides = SyncOverrides("Theirs")))
        assertEquals(listOf("novel 1 entered"), a.notes())
        // The next transaction: what the user set here goes out, the rest comes in.
        assertEquals(
            listOf(put(1).copy(rating = Choice.Set(4)), state(1, 1).copy(read = read(ReadCause.BULK), firstReadAt = T)),
            a.sent(),
        )
        assertEquals(listOf("1|1|null|4|Theirs|null"), a.novels())
        assertEquals(listOf("1/2|1|${T + 1}", "1/1|1|$T"), a.chapters())
        a.assertQuiet()

        // All in one pull, the novel first: nothing of the row is written before it is weighed.
        a.save(Book(2, favorite = false, rating = 4))
        a.chapter(2, 1, read = true, firstReadAt = T)
        a.pull(novelRecord(2, category = "cat_x", rating = 9), categoryRecord("cat_x", "X"), chapterRecord(2, 1, read = false))
        assertEquals("2|1|null|4|null|null", a.novels()[1])
        assertEquals("2/1|1|$T", a.chapters()[2])
        assertEquals(
            listOf(put(2).copy(rating = Choice.Set(4)), state(2, 1).copy(read = read(ReadCause.BULK), firstReadAt = T)),
            a.sent(),
        )
        assertEquals("2|1|1|4|null|null", a.novels()[1])
        assertEquals("2/1|1|$T", a.chapters()[2])
        a.assertQuiet()
        // Weighed, the row is sync's to write again.
        a.pull(novelRecord(2, category = "cat_x", rating = 7), chapterRecord(2, 1, read = false))
        assertEquals("2|1|1|7|null|null", a.novels()[1])
        assertEquals("2/1|0|null", a.chapters()[2])
    }

    @Test fun aChapterStateIsWrittenWheneverItsNovelIsInTheLibraryHere() {
        val a = Device()
        // Of a novel that is not here: nothing to write. What the library held then is not remembered.
        a.pull(chapterRecord(1, 1, read = false))
        a.save(Book(1, chapters = listOf(1)))
        a.chapter(1, 2, read = true, firstReadAt = T)
        // The novel's own edit still waits: the store has no record of the novel.
        val waiting = a.edits()
        assertEquals(listOf(entered(1), state(1, 2).copy(read = read(ReadCause.BULK), firstReadAt = T)), waiting)

        a.pull(chapterRecord(1, 1, firstReadAt = T + 1))
        assertEquals(listOf("1/1|1|${T + 1}", "1/2|1|$T"), a.chapters())
        // And it is taken back the same way.
        a.sync { remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 1))) }
        assertEquals(listOf("1/1|0|null", "1/2|1|$T"), a.chapters())
        assertEquals(waiting, a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun aNovelWithNothingSetHereTakesAllThatSyncHas() {
        val a = Device()
        a.save(Book(1, favorite = false))
        a.pull(
            categoryRecord("cat_one", "One"),
            novelRecord(1, category = "cat_one", rating = 9, overrides = SyncOverrides("Theirs", "Them")),
        )
        // In the library at once; its values come in the next transaction, with nothing to send.
        assertEquals(listOf("1|1|null|null|null|null"), a.novels())
        assertEquals(emptyList<SyncEdit>(), a.edits())
        assertEquals(listOf("1|1|1|9|Theirs|Them"), a.novels())
        a.assertQuiet()
    }

    @Test fun aCategoryDeletedOnTheServiceIsDeletedHere() {
        val a = Device()
        a.pull(
            categoryRecord("cat_one", "One"), categoryRecord("cat_two", "Two"),
            novelRecord(1, category = "cat_one"), novelRecord(2, category = "cat_two"),
        )
        assertEquals(listOf("1|1|1|null|null|null", "2|1|2|null|null|null"), a.novels())

        a.sync {
            remove(RecordRef(RecordKind.CATEGORY, "cat_one"))
            remove(RecordRef(RecordKind.CATEGORY, "cat_unknown"))
        }
        assertEquals(listOf("2|Two|0|0"), a.categories())
        assertEquals(listOf("1|1|null|null|null|null", "2|1|2|null|null|null"), a.novels())
        assertNull(a.categoryId(1))
        a.assertQuiet()

        // A rename of the other category still waits when the service deletes that one too.
        a.library.renameCategory(2, "Renamed")
        assertEquals(listOf(SyncEdit.PutCategory("cat_two", name = "Renamed")), a.edits())
        val gone = SyncRecord.Deleted(RecordRef(RecordKind.CATEGORY, "cat_two"), ++seq, STAMP)
        service[gone.ref] = gone
        a.sync { remove(gone.ref) }
        assertEquals(emptyList<String>(), a.categories())
        // A delete is final on the service: its answer to the rename is the deletion, and nothing comes back.
        assertEquals(1, a.sent().size)
        assertEquals(emptyList<String>(), a.categories())
        assertEquals(listOf("1|1|null|null|null|null", "2|1|null|null|null|null"), a.novels())
        a.assertQuiet()
    }

    @Test fun aRecordTheServiceTookBackIsTakenBackHere() {
        val a = Device()
        a.save(Book(1, rating = 6))
        for (c in 1..3) a.chapter(1, c, read = true, firstReadAt = T)
        a.save(Book(2))
        a.save(Book(3))
        a.sent()
        a.library.favorite(a.key(3), false)
        a.sent()
        // The user's newer choices still wait: one chapter marked unread, one novel added again.
        a.setRead(1, 2, read = false)
        a.library.favorite(a.key(3), true)
        val waiting = listOf(state(1, 2).copy(read = ReadIntent(false, ReadCause.EXPLICIT)), entered(3, base = 2))
        assertEquals(waiting, a.edits())

        // A restore to before these records were made deletes them.
        a.sync {
            remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 1)))
            remove(RecordRef(RecordKind.CHAPTER_STATE, chapterId(1, 2)))
            remove(RecordRef(RecordKind.NOVEL, novelId(2)))
            remove(RecordRef(RecordKind.NOVEL, novelId(3)))
        }
        assertEquals(listOf("1/1|0|null", "1/2|0|null", "1/3|1|$T"), a.chapters())
        assertEquals(listOf("1|1|null|6|null|null", "2|0|null|null|null|null", "3|1|null|null|null|null"), a.novels())
        assertEquals(waiting, a.edits())
        assertEquals(emptyList<String>(), a.notes())
    }

    @Test fun whatAFullPullDoesNotReturnIsTakenBack() {
        val a = Device()
        a.pull(
            categoryRecord("cat_one", "One"), novelRecord(1, category = "cat_one", rating = 6), novelRecord(2),
            chapterRecord(1, 1, firstReadAt = T), chapterRecord(2, 1, firstReadAt = T),
        )
        a.chapter(1, 1)
        a.chapter(2, 1)
        a.assertQuiet()
        assertEquals(listOf("1/1|1|$T", "2/1|1|$T"), a.chapters())

        // The second full pull returns one novel and nothing else.
        a.sync {
            put(novelRecord(2), 2)
            removeOlderThan(2)
        }
        assertEquals(emptyList<String>(), a.categories())
        // The novel that is gone leaves the library with its row as it was; the chapter of the one that stays is unread.
        assertEquals(listOf("1|0|null|6|null|null", "2|1|null|null|null|null"), a.novels())
        assertEquals(listOf("1/1|1|$T", "2/1|0|null"), a.chapters())
        a.assertQuiet()
    }

    @Test fun aRecordOfALocalBookOrANegativeSourceIsIgnored() {
        val a = Device()
        a.pull(
            SyncRecord.Novel("nvl_book", ANDROID_LOCAL_SOURCE_ID, "/book", true, 1, seq = 1, hlc = STAMP),
            SyncRecord.Novel("nvl_negative", -42, "/n/1", true, 1, seq = 2, hlc = STAMP),
        )
        assertEquals(emptyList<String>(), a.novels())
    }

    // ---- The app's own write paths ----

    /** Each way [LocalLibrary] changes a synced value is noted, and queued, with no help from the caller. */
    @Test fun everyWritePathOfTheLibraryIsNoted() = runBlocking {
        val a = Device()
        val key = a.key(1)
        val novel = Novel(key.url, "Novel 1", Language.EN, author = "Author 1", thumbnailUrl = "https://covers.test/1", initialized = true)
        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        a.library.remember(key, novel, chapters.take(2))
        a.assertQuiet()
        a.library.favorite(key, true)
        assertEquals(listOf("novel 1 membership"), a.notes())
        assertEquals(listOf(entered(1)), a.sent())

        a.library.applyRefresh(key, novel, chapters, requireFavorite = true, now = 1L)
        assertEquals(listOf("novel 1 chapters"), a.notes())
        a.assertQuiet()

        val facade = io.grimoire.reading.state.ReadingStateFacade(DesktopReadingStateDao(a.library), backfill = null)
        facade.prepareExplicit(io.grimoire.reading.state.ReadingCompletionInput.MarkRead(ChapterKey(key, "/c/3"), T))
            ?.let { facade.submit(it) }
        assertEquals(1, a.notes().size)
        assertEquals(listOf(state(1, 3).copy(read = read(), firstReadAt = T)), a.sent())

        a.library.updateBookMetadata(key) { it.copy(userRating = 7, overrides = it.overrides.copy(title = "Mine", description = "Local")) }
        // SQLite gives no order between triggers on one statement.
        assertEquals(setOf("novel 1 rating", "novel 1 overrides"), a.notes().toSet())
        assertEquals(listOf(put(1).copy(rating = Choice.Set(7), overrides = SyncOverrides("Mine"))), a.sent())

        val shelf = a.library.createCategory("Shelf").single().id
        a.library.updateBooksCategory(listOf(key), shelf)
        a.library.renameCategory(shelf, "Shelf 2")
        a.library.setCategoryHidden(shelf, true)
        a.library.reorderCategories(listOf(shelf))
        val id = a.edits().filterIsInstance<SyncEdit.PutCategory>().first().categoryId
        assertEquals(
            listOf(SyncEdit.PutCategory(id, "Shelf 2", 0, true), put(1).copy(category = Choice.Set(id))),
            a.sent(),
        )
        a.library.deleteCategory(shelf)
        assertEquals(listOf(SyncEdit.DeleteCategory(id)), a.sent())

        // A backup restored on another computer goes out as that computer's library.
        a.library.setCategoryHidden(a.library.createCategory("Kept").single().id, false)
        a.library.updateBooksCategory(listOf(key), a.library.categories().single().id)
        a.library.updateBookMetadata(key) { it.copy(lastReadAt = T + 7) }
        a.sent()
        val backup = temp.newFolder().toPath().resolve("backup.json.gz")
        writeBackup(backup, a.library.allBooks(), a.library.categories(), emptyList(), "test", T + 50, a.library.readerSettings())
        val b = Device()
        b.library.restoreBackup(readBackup(backup), T + 100)
        val restored = b.edits()
        val kept = restored.filterIsInstance<SyncEdit.PutCategory>().single()
        assertEquals("Kept", kept.name)
        assertEquals(
            listOf(entered(1).copy(rating = Choice.Set(7), overrides = SyncOverrides("Mine")),
                put(1).copy(category = Choice.Set(kept.categoryId))),
            restored.filterIsInstance<SyncEdit.PutNovel>(),
        )
        // A backup carries each read chapter's firstReadAt; restoring preserves it and sync sends it.
        assertEquals(listOf(state(1, 3).copy(read = read(ReadCause.BULK), firstReadAt = T)), restored.filterIsInstance<SyncEdit.PutChapterState>())

        a.library.favorite(key, false)
        assertEquals(listOf(put(1).copy(membership = Membership(false, 1))), a.sent())
        a.assertQuiet()
    }

    // ---- Through the engine ----

    @Test fun twoDevicesEndWithTheSameLibrary() = runBlocking {
        val a = Device(install = false, state = false)
        val b = Device(install = false, state = false)
        // The first device has a library before it has sync.
        val fantasy = a.category("Fantasy", order = 1)
        a.save(Book(1, category = fantasy, rating = 8, title = "Mine", chapters = listOf(2)))
        a.chapter(1, 1, read = true, firstReadAt = T)
        a.save(Book(2))
        a.save(Book(3, favorite = false))
        a.install()
        b.install()
        assertEquals(SyncReport(completedPull = true, pushed = 5, pulled = 4, fullResync = true), a.engine.sync())
        assertEquals(SyncReport(completedPull = true, pulled = 4, fullResync = true), b.engine.sync())
        assertEquals(
            listOf("novel /n/1|Fantasy|8|Mine|null|Novel 1", "novel /n/2|null|null|null|null|Novel 2", "category Fantasy|1|0"),
            b.library(),
        )

        // The second device fetches the chapters, and the user goes on there.
        b.library.applyRefresh(b.key(1), Novel("/n/1", "Novel 1", Language.EN, initialized = true),
            (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }, requireFavorite = true, now = 1L)
        b.setRead(1, 2, read = true, firstReadAt = T + 60_000)
        val later = b.category("Later", hidden = true)
        b.exec("UPDATE books SET category_id = ?, user_rating = 3 WHERE novel_url = '/n/2'", later)
        b.exec("UPDATE books SET override_title = NULL, override_author = 'Me' WHERE novel_url = '/n/1'")
        b.category(1, "Fiction", order = 5)
        assertEquals(5, b.engine.sync().pushed)
        // A chapter the first device has no row for yet is kept until it has.
        a.chapter(1, 3)
        a.setRead(1, 3, read = true, firstReadAt = T + 90_000)
        a.engine.sync()
        b.engine.sync()
        assertEquals(
            listOf(
                "novel /n/1|Fiction|8|null|Me|Novel 1", "novel /n/2|Later|3|null|null|Novel 2",
                "category Fiction|5|0", "category Later|0|1",
                "chapter /n/1/c/1|1|$T", "chapter /n/1/c/2|1|${T + 60_000}", "chapter /n/1/c/3|1|${T + 90_000}",
            ),
            a.library(),
        )
        assertEquals(a.library(), b.library())

        // One device takes a novel out and deletes a category; the other follows.
        b.library.favorite(b.key(2), false)
        b.library.deleteCategory(later)
        b.engine.sync()
        a.engine.sync()
        assertEquals(a.library().filterNot { it.startsWith("novel /n/2") || it.startsWith("category Later") }, a.library())
        assertEquals(a.library(), b.library())

        // Nothing either device wrote for sync comes back as a change of its own.
        for (device in listOf(a, b)) {
            assertEquals(SyncReport(completedPull = true), device.engine.sync())
            device.assertQuiet()
        }
        assertEquals(3, a.library.allBooks().size)
    }

    private companion object {
        const val SOURCE = LibraryRows.SOURCE
        const val DEVICE = "dev_a"

        /** A time of day in 2023. */
        const val T = 1_700_000_000_000L

        /** Before the app existed. */
        const val EARLY = 1_500_000_000_000L
        val STAMP = Hlc(T, 0, "dev_other")
    }
}
