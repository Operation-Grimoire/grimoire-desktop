package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.storage.ReadingStateRecord
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.storage.encodeReadingStateRecord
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.UUID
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
                SyncRecord.ChapterState(
                    edit.chapterId, edit.novelId, edit.chapterUrl, edit.read?.read ?: old?.read ?: false,
                    listOfNotNull(old?.firstReadAt, edit.firstReadAt).minOrNull(), seq = ++seq, hlc = hlc,
                )
            }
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

    /** One book as the app writes it: the whole row at once, as [putBook] does. */
    private data class Book(
        val n: Int, val favorite: Boolean = true, val sourceId: Long = SOURCE, val category: Long? = null, val rating: Int? = null,
        val title: String? = null, val author: String? = null, val description: String? = null,
        val name: String = "Novel $n", val chapters: List<Int>? = null, val lastUpdated: Long = 0,
    )

    private inner class Device(install: Boolean = true, state: Boolean = true) {
        val library = LocalLibrary(temp.newFolder().toPath())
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

        fun exec(sql: String, vararg args: Any?) = library.extensionWrite { it.execute(sql, *args) }
        fun long(sql: String, vararg args: Any?): Long? =
            library.extensionRead { db -> db.query(sql, *args) { r -> r.getLong(1).takeUnless { r.wasNull() } }.firstOrNull() }
        fun text(sql: String, vararg args: Any?): String? =
            library.extensionRead { db -> db.query(sql, *args) { it.getString(1) }.firstOrNull() }

        fun key(n: Int, sourceId: Long = SOURCE) = NovelKey(sourceId, "/n/$n")

        /** Writes the whole row of a book, keeping its chapter list unless [Book.chapters] gives one. */
        fun save(book: Book): NovelKey {
            val key = key(book.n, book.sourceId)
            library.extensionWrite { db ->
                val old = db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
                    readBookRow(it, emptyList())
                }.firstOrNull()
                val chapters = book.chapters?.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) } ?: old?.chapters.orEmpty()
                db.putBook(SavedBook(
                    key = key,
                    novel = Novel(key.url, book.name, Language.EN, author = "Author ${book.n}", description = book.description,
                        thumbnailUrl = "https://covers.test/${book.n}", initialized = true),
                    chapters = chapters, favorite = book.favorite, categoryId = book.category, userRating = book.rating,
                    lastUpdated = book.lastUpdated,
                    overrides = NovelOverrides(title = book.title, author = book.author, description = book.description?.let { "Mine" }),
                ))
            }
            return key
        }

        /** Adds a chapter to a book's list, as a refresh does; [read] or [firstReadAt] give it state, as a restore does. */
        fun chapter(n: Int, c: Int, read: Boolean = false, firstReadAt: Long? = null, sourceId: Long = SOURCE) {
            val key = key(n, sourceId)
            library.extensionWrite { db ->
                val old = db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
                    readBookRow(it, emptyList())
                }.single()
                if (old.chapters.none { it.url == "/c/$c" }) {
                    db.putBook(old.copy(chapters = old.chapters + Chapter("/c/$c", "Chapter $c", 0L, c.toFloat())))
                }
                if (read || firstReadAt != null) {
                    val value = ReadingCompletionState(ChapterKey(key, "/c/$c"), if (read) ReadStatus.READ else ReadStatus.UNREAD, firstReadAt)
                    db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.sourceId, key.url, "/c/$c",
                        encodeReadingStateRecord(ReadingStateRecord(UUID.randomUUID().toString(), 0, value)))
                }
            }
        }

        /** What a reading-state command does: prepare the row, then change it. */
        fun setRead(n: Int, c: Int, read: Boolean? = null, firstReadAt: Long? = KEEP, sourceId: Long = SOURCE) {
            val key = ChapterKey(key(n, sourceId), "/c/$c")
            library.extensionWrite { db ->
                val where = "WHERE source_id=? AND novel_url=? AND chapter_url=?"
                val old = db.query("SELECT state FROM reading_states $where", key.novel.sourceId, key.novel.url, key.url) {
                    decodeReadingStateRecord(it.getString(1))
                }.firstOrNull() ?: ReadingStateRecord(UUID.randomUUID().toString(), 0, ReadingCompletionState(key, ReadStatus.UNKNOWN, null)).also {
                    db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.novel.sourceId, key.novel.url, key.url,
                        encodeReadingStateRecord(it))
                }
                val status = when (read) { null -> old.value.status; true -> ReadStatus.READ; false -> ReadStatus.UNREAD }
                val first = if (firstReadAt == KEEP) old.value.firstReadAt else firstReadAt
                db.execute("UPDATE reading_states SET state=? $where",
                    encodeReadingStateRecord(old.copy(intentRevision = old.intentRevision + 1, value = old.value.copy(status = status, firstReadAt = first))),
                    key.novel.sourceId, key.novel.url, key.url)
            }
        }

        fun category(name: String, order: Int = 0, hidden: Boolean = false, isDefault: Boolean = false): Long {
            exec("INSERT INTO categories(name,sort_order,is_default,is_hidden) VALUES(?,?,?,?)", name, order, if (isDefault) 1 else 0, if (hidden) 1 else 0)
            return long("SELECT MAX(id) FROM categories")!!
        }

        /** Every column of a category row, written at once. */
        fun category(id: Long, name: String, order: Int = 0, hidden: Boolean = false, isDefault: Boolean = false) =
            exec("UPDATE categories SET name=?, sort_order=?, is_default=?, is_hidden=? WHERE id=?",
                name, order, if (isDefault) 1 else 0, if (hidden) 1 else 0, id)

        /** `n|favorite|category|rating|overrideTitle|overrideAuthor` of each book. */
        fun novels(): List<String> = library.extensionRead { db ->
            db.query("SELECT novel_url, favorite, category_id, user_rating, override_title, override_author FROM books ORDER BY rowid") {
                "${it.getString(1).removePrefix("/n/")}|${it.getLong(2)}|${it.getObject(3)}|${it.getObject(4)}|${it.getString(5)}|${it.getString(6)}"
            }
        }

        /** `n/c|read|firstReadAt` of each chapter in each book's list, in list order. */
        fun chapters(): List<String> = library.allBooks().flatMap { book ->
            book.chapters.map { chapter ->
                val state = library.readReadingState(ChapterKey(book.key, chapter.url))
                "${book.key.url.removePrefix("/n/")}/${chapter.url.removePrefix("/c/")}|" +
                    "${if (state?.status == ReadStatus.READ) 1 else 0}|${state?.firstReadAt}"
            }
        }

        /** `id|name|order|hidden` of each category. */
        fun categories(): List<String> = library.categories().sortedBy { it.id }
            .map { "${it.id}|${it.name}|${it.sortOrder}|${if (it.isHidden) 1 else 0}" }

        /** The synced part of the library, with nothing in it that differs between devices. */
        fun library(): List<String> {
            val categories = library.categories().associateBy { it.id }
            val books = library.allBooks().filter { it.favorite }.sortedBy { it.key.url }
            return books.map {
                "novel ${it.key.url}|${it.categoryId?.let(categories::get)?.name}|${it.userRating}|${it.overrides.title}|" +
                    "${it.overrides.author}|${it.novel.title}"
            } + categories.values.sortedBy { it.name }.map { "category ${it.name}|${it.sortOrder}|${if (it.isHidden) 1 else 0}" } +
                books.flatMap { book ->
                    book.chapters.sortedBy { it.url }.map { chapter ->
                        val state = library.readReadingState(ChapterKey(book.key, chapter.url))
                        "chapter ${book.key.url}${chapter.url}|${if (state?.status == ReadStatus.READ) 1 else 0}|${state?.firstReadAt}"
                    }
                }
        }

        fun notes(): List<String> = library.extensionRead { db ->
            db.query("SELECT kind, field, novel_url, chapter_url, category_id FROM sync_changes ORDER BY id") {
                val row = when (it.getString(1)) {
                    "novel" -> it.getString(3).removePrefix("/n/")
                    "chapter" -> it.getString(3).removePrefix("/n/") + "/" + it.getString(4).removePrefix("/c/")
                    else -> it.getLong(5).toString()
                }
                "${it.getString(1)} $row ${it.getString(2)}"
            }
        }

        fun categoryId(row: Long): String? = text("SELECT id FROM sync_category_rows WHERE local_id = ?", row)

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
    private fun state(n: Int, c: Int) = SyncEdit.PutChapterState(chapterId(n, c), novelId(n), "/c/$c")
    private fun read(cause: ReadCause = ReadCause.EXPLICIT) = ReadIntent(true, cause)

    private fun novelRecord(
        n: Int, inLibrary: Boolean = true, revision: Long = 1, category: String? = null, rating: Int? = null,
        overrides: SyncOverrides? = null,
    ) = SyncRecord.Novel(novelId(n), SOURCE, "/n/$n", inLibrary, revision, snapshot(n), overrides, category, rating, ++seq, STAMP)

    private fun chapterRecord(n: Int, c: Int, read: Boolean = true, firstReadAt: Long? = null) =
        SyncRecord.ChapterState(chapterId(n, c), novelId(n), "/c/$c", read, firstReadAt, seq = ++seq, hlc = STAMP)

    private fun categoryRecord(id: String, name: String, order: Int = 0, hidden: Boolean = false) =
        SyncRecord.Category(id, name, order, hidden, ++seq, STAMP)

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
        assertNull(a.categoryId(category))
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
                entered(1).copy(overrides = SyncOverrides("Mine"), category = Choice.Set(fantasyId), rating = Choice.Set(8)),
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
                // Chapter 4: read there, marked unread here with an earlier first read.
                state(1, 4).copy(read = ReadIntent(false, ReadCause.BULK), firstReadAt = T - 5),
                state(1, 6).copy(read = read(ReadCause.BULK)),
                entered(2, base = 2).copy(category = Choice.Set(a.categoryId(mine)!!), overrides = SyncOverrides(author = "Me")),
            ),
            a.sent().filterNot { it is SyncEdit.PutCategory },
        )
        assertEquals(listOf("1|1|1|3|Theirs|Them", "2|1|$mine|7|null|Me"), a.novels())
        assertEquals(listOf("1/1|1|$T", "1/2|0|$T", "1/3|1|${T + 5}", "1/4|0|${T - 5}", "1/5|0|null", "1/6|1|null"), a.chapters())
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
        assertEquals(listOf(state(1, 4).copy(read = ReadIntent(false, ReadCause.EXPLICIT))), a.sent())
        assertEquals("1/4|0|null", a.chapters().last())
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
        assertEquals(listOf(state(1, 9).copy(read = read(ReadCause.BULK), firstReadAt = T)), a.sent())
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
                SyncEdit.PutChapterState(SyncIds.chapterId(moved, "/c/1"), moved, "/c/1", read(ReadCause.BULK), T),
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

    /** A library book with these exact texts and this address, written whole as the app writes it. */
    private fun Device.saveRaw(
        url: String, title: String, author: String?, cover: String?, overrides: NovelOverrides = NovelOverrides(),
        category: Long? = null, chapters: List<String> = emptyList(),
    ): NovelKey {
        val key = NovelKey(SOURCE, url)
        library.extensionWrite { db ->
            db.putBook(SavedBook(
                key = key, novel = Novel(url, title, Language.EN, author = author, thumbnailUrl = cover, initialized = true),
                chapters = chapters.mapIndexed { at, it -> Chapter(it, "Chapter $at", 0L, at.toFloat()) },
                favorite = true, categoryId = category, overrides = overrides,
            ))
        }
        return key
    }

    private fun Device.markRead(key: NovelKey, url: String) = library.extensionWrite { db ->
        val value = ReadingCompletionState(ChapterKey(key, url), ReadStatus.READ, T)
        db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.sourceId, key.url, url,
            encodeReadingStateRecord(ReadingStateRecord(UUID.randomUUID().toString(), 0, value)))
    }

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
                    category = Choice.Set(a.categoryId(category)!!),
                ),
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
        a.markRead(far, "/c/1")
        val near = a.saveRaw("/n/3", "Novel 3", "Author 3", "https://covers.test/3", chapters = listOf(address("/c/", 2049), "/c/3"))
        a.markRead(near, address("/c/", 2049))
        a.markRead(near, "/c/3")
        assertEquals(listOf(entered(3), state(3, 3).copy(read = read(ReadCause.BULK), firstReadAt = T)), a.sent())
        a.assertQuiet()

        // Nor does a later change to one of them go out.
        a.exec("UPDATE books SET user_rating = 5, override_title = 'Mine' WHERE novel_url = ?", far.url)
        a.exec("UPDATE reading_states SET state = json_set(state, '$.value.status', 'UNREAD') WHERE chapter_url != '/c/3'")
        a.exec("DELETE FROM books WHERE novel_url = ?", far.url)
        assertTrue(a.notes().isNotEmpty())
        a.assertQuiet()

        // The longest address the service takes is synced.
        val edge = a.saveRaw(address("/n/", 2048), "Novel 4", null, null, chapters = listOf(address("/c/", 2048)))
        a.markRead(edge, address("/c/", 2048))
        val novelId = SyncIds.novelId(SOURCE, edge.url)
        assertEquals(
            listOf(
                SyncEdit.PutNovel(novelId, SOURCE, edge.url, Membership(true, 0), NovelSnapshot("Novel 4")),
                SyncEdit.PutChapterState(
                    SyncIds.chapterId(novelId, address("/c/", 2048)), novelId, address("/c/", 2048), read(ReadCause.BULK), T,
                ),
            ),
            a.sent(),
        )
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
        assertEquals(listOf("1|1|null|9|Theirs|Them", "3|1|null|null|null|null"), a.novels())
        // Shown from the snapshot until its source is opened here; with no snapshot, the URL stands in for the title.
        val one = a.library.book(a.key(1))!!
        assertEquals(listOf("Novel 1", "Author 1", "https://covers.test/1"), listOf(one.novel.title, one.novel.author, one.novel.thumbnailUrl))
        assertTrue(one.chaptersIncomplete && one.chapters.isEmpty() && one.addedAt > 0)
        assertEquals("/n/3", a.library.book(a.key(3))!!.novel.title)

        // The category arrives after the novel that is in it.
        a.pull(categoryRecord(fantasy, "Fantasy", 3, hidden = true))
        assertEquals(listOf("1|Fantasy|3|1"), a.categories())
        assertEquals(listOf("1|1|1|9|Theirs|Them", "3|1|null|null|null|null"), a.novels())
        a.assertQuiet()

        // The chapter list is fetched later: each new chapter takes the state sync holds for it.
        a.library.applyRefresh(a.key(1), Novel("/n/1", "Novel 1", Language.EN, initialized = true),
            (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }, requireFavorite = true, now = 1L)
        assertEquals(listOf("novel 1 chapters"), a.notes())
        a.assertQuiet()
        assertEquals(listOf("1/1|1|$T", "1/2|0|${T + 1}", "1/3|0|null"), a.chapters())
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
            entered(1).copy(category = Choice.Set(kept.categoryId), rating = Choice.Set(7), overrides = SyncOverrides("Mine")),
            restored.filterIsInstance<SyncEdit.PutNovel>().single(),
        )
        // A backup holds which chapters are read, not when each was first read: a restore marks them
        // read at the book's last read (the restore's time when it has none), and that is the first
        // read this computer holds and sends. The service keeps the earliest it hears.
        assertEquals(listOf(state(1, 3).copy(read = read(ReadCause.BULK), firstReadAt = T + 7)), restored.filterIsInstance<SyncEdit.PutChapterState>())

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
        assertEquals(SyncReport(pushed = 4, pulled = 4, fullResync = true), a.engine.sync())
        assertEquals(SyncReport(pulled = 4, fullResync = true), b.engine.sync())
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
            assertEquals(SyncReport(), device.engine.sync())
            device.assertQuiet()
        }
        assertEquals(3, a.library.allBooks().size)
    }

    private companion object {
        const val SOURCE = 17L
        const val DEVICE = "dev_a"

        /** A time of day in 2023. */
        const val T = 1_700_000_000_000L

        /** Before the app existed. */
        const val EARLY = 1_500_000_000_000L

        /** For [Device.setRead]: leave the first read as it is. */
        const val KEEP = Long.MIN_VALUE
        val STAMP = Hlc(T, 0, "dev_other")
    }
}
