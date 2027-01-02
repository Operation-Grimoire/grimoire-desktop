package io.grimoire.desktop

import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.decodeHlc
import io.grimoire.reading.sync.encodeHlc
import io.grimoire.reading.sync.queueWithRequestOrigin
import io.grimoire.reading.sync.queueAt
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.place.PlaceArrival
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.PlaceRule
import io.grimoire.reading.place.ResumeConflict
import io.grimoire.reading.place.ResumeDecision
import io.grimoire.reading.place.ResumeRule
import io.grimoire.reading.place.StampedPlace
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.storage.ReadingStateRecord
import io.grimoire.reading.storage.decodeReadingCheckpoint
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.storage.encodeReadingCheckpoint
import io.grimoire.reading.storage.encodeReadingStateRecord
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EARLIEST_FIRST_READ
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.Membership
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncCollection
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncMirror
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import io.grimoire.reading.sync.SyncTransaction
import io.grimoire.reading.sync.queue
import io.grimoire.reading.sync.splitChapterMarks
import io.grimoire.reading.sync.syncState
import kotlinx.coroutines.runBlocking
import java.security.SecureRandom
import java.util.Random
import java.util.UUID
import org.json.JSONObject
import io.grimoire.reading.sync.NovelOverrides as SyncOverrides

/**
 * Keeps the desktop library (`books`, `categories`, `reading_states`) and the sync records in step.
 * The app goes on reading and writing its tables as before. This is Android's `LibraryMirror`
 * (Operation-Grimoire/grimoire `app/.../data/sync/LibraryMirror.kt`) on the desktop schema, with the
 * same rules; see that class and Android's `docs/sync.md`.
 *
 * Synced: whether a novel is in the library, its category, the user's rating and the title and author
 * the user gave it; each category; each chapter's read flag, first read, in-chapter progress fraction
 * and label (title and number); and the chapter opened last in each novel, as where to resume it. Only
 * novels in the library, and never a record with another negative source id, which no desktop key can hold.
 *
 * **An imported book** syncs when it is keyed by its file (`epub:sha256:<hex>` or `txt:sha256:<hex>`):
 * here under source 0, on the service under [LocalBooks.SOURCE_ID] (see [ImportedBookIdentity.wireSource]),
 * as on Android. One with an older key stays on this computer, and so does an EPUB chapter that has only a
 * number. Its file goes to the Book Locker apart from this mirror ([DesktopBookLocker]): a novel that comes
 * from sync without its file here has a row and no chapters until the file is downloaded. Its cover is
 * kept in the book and is not sent.
 *
 * Labels go one way: what another device sent is kept in the records, and no row takes it, as a label is
 * what this computer's source calls the chapter. In-chapter progress (`ChapterProgress.fraction`) and
 * resumes (`SyncRecord.Resume`) sync both ways. The chapter opened last is the newest of a book's
 * `opened_history`, and synced progress comes from `chapter_progress`; neither records while history
 * recording is off (incognito), so what is read then stays on this computer.
 *
 * **Text is read as the service takes it** ([SyncLimits]): a title, an author or a name of more than
 * 500 characters is read as its first 500, and an empty author, cover or override as none, and a
 * chapter number below 0 or above [SyncLimits.CHAPTER_NUMBER] as none. So is a
 * cover whose address is too long, such as an image kept in a `data:` address. The row keeps what it
 * holds until sync next writes it. A novel or a chapter whose address the service would refuse is not
 * synced.
 *
 * **From the app to sync.** [install] adds triggers that note which row changed, and when, in
 * `sync_changes`. [collect] compares each noted row with what sync knows of it (the stored record
 * with the queued edits applied) and queues an edit for what differs, stamped with the time of the
 * change. Every write path of [LocalLibrary] is covered, because the triggers sit on the columns.
 *
 * **From sync to the app.** [stored] writes a record over its row, except a value that an edit still
 * queued sets. [removed] takes back a record the service has no longer.
 *
 * How the desktop schema differs from Android's, and what the mirror does about it:
 * - A row is named by its key: a book by `(source_id, novel_url)`, a chapter by its URL as well.
 * - A chapter exists when it is in its book's chapter list (`metadata`), and its read state is a
 *   `reading_states` row, written as reading-core's [ReadingStateRecord]. A chapter with no row is
 *   unread with no first read. The mirror's own write moves the record to a new intent revision, so
 *   a reader still bound to the old one has to prepare again.
 * - A new chapter has no row to note. A change to a library book's chapter list is noted instead,
 *   and each chapter of it with no read state here takes what sync knows. A first list, such as
 *   that of a novel from another device, is noted apart, so that it does not wait as reading does,
 *   and its chapters take the read state sync holds as the list is stored ([takeSyncedReadState]).
 *   The first sync of each run also gives every listed chapter that is unread here what sync holds
 *   for it ([Pass.reconcile]): a list stored before this version, whose note is gone, takes it too.
 *   What the mirror writes outside a pull, the window is told of ([takeWritten]).
 * - There is no default-category row: a book in no category has `category_id` NULL. `is_default`
 *   only says where new books go on this computer, so that category syncs like any other and the
 *   flag itself stays here. A category another device hides loses the flag, as one hidden here does.
 *
 * **Marks made by a command.** Another device can have marked a chapter before the user marked it here, and
 * send that later. Where nothing differed here, no edit went out that could win. So the command is kept
 * ([LocalLibrary.markChapters]): an older, opposite mark that arrives does not show, and the command goes out
 * for that chapter with its own time. A newer mark wins, and the command is forgotten.
 *
 * **The open chapter.** The place of the chapter open in the reader is the reader's. One that arrives for it
 * is held, and written once the chapter is left, unless reading went on here after it ([releaseHeldPlaces]).
 *
 * **Stamps.** A note has the wall time of its change. What the monotonic clock said then follows from how
 * long ago that was, so a wall clock set back since the service last answered does not date a change
 * before that answer.
 *
 * One mirror per store. Its calls come one transaction at a time.
 */
class DesktopLibraryMirror(
    private val random: Random = SecureRandom(),
    private val clock: SyncClock = SyncClock.SYSTEM,
    /** [clock]'s monotonic time at the service's latest answer, from the engine, or null before one in this run. */
    private val anchor: () -> MonotonicAnchor? = { null },
    /** The chapter open in the reader, or null. */
    private val open: () -> ChapterKey? = { null },
    /** Display name of an extension source by 64-bit source id, for [NovelSnapshot.sourceName]. */
    private val sourceName: (Long) -> String? = { null },
    /** Whether [collect] runs one-time record reconciliation and pending reentry/retraction projection. */
    private val reconcileOnCollect: Boolean = true,
    /** Whether [collect] releases places held for chapters no longer open in the reader. */
    private val releaseHeldOnCollect: Boolean = true,
) : SyncMirror {
    /** The newest note that was there when the transaction began. Later ones are this mirror's own writes. */
    private var before = 0L

    /** The chapter list of a book, read once in a transaction. */
    private val exchanges = HashMap<NovelKey, ChapterExchange>()
    private fun exchange(sql: SyncSql, key: NovelKey) = exchanges.getOrPut(key) { ChapterExchange(sql, key) }

    private val chapterLists = HashMap<NovelKey, Map<String, Label>>()

    /** By book, the chapters whose place was made in Incognito. Read once in a transaction: a long book has a long record. */
    private val privatePlaces = HashMap<NovelKey, HashSet<String>>()

    /** The books in the library by sync id, worked out once in a transaction. */
    private var libraryRows: Map<String, NovelKey>? = null

    /** Books sync put in the library in this transaction. The next [collect] weighs them; until then they are not written. */
    private val entering = HashSet<NovelKey>()

    /** Whether this session has compared every listed chapter with the read state sync holds ([Pass.reconcile]). */
    private var reconciled = false

    /** [reconciled] once the transaction that did it goes through. */
    private var reconciling = false

    /** Set when the mirror writes to the library outside a pull: see [takeWritten]. */
    @Volatile private var written = false

    /**
     * Whether the mirror wrote to the library since the last call. Weighing what changed here can give
     * a chapter the read state sync holds, which no pull counts, so the window has to be shown it.
     */
    fun takeWritten(): Boolean = written.also { written = false }

    // keep() runs before saveState(). Delay projection until this page's clock has been saved.
    private val resumes = linkedMapOf<String, Pair<SyncTransaction, SyncRecord.Resume>>()

    private suspend fun projectResumes(sql: SyncSql) {
        for ((sync, record) in resumes.values) Pass(sql, sync, emptyMap()).show(record)
        resumes.clear()
    }

    private fun forget() {
        sourceChapters = null
        pulledEditions.clear()
        resumes.clear()
        reconciling = false
        chapterLists.clear()
        privatePlaces.clear()
        exchanges.clear()
        libraryRows = null
        entering.clear()
    }

    /**
     * Starts noting changes to the library. The first time, it notes the whole library as it is, so
     * the next sync sends it; [seed] queues it a chunk at a time. Call it in a transaction, when sync is set up and at every start after
     * that: it replaces triggers an older version made.
     */
    fun install(sql: SyncSql) {
        sql.execute("DELETE FROM sync_read_requests WHERE at < ?", listOf(clock.wallMillis() - REQUEST_MILLIS))
        val present = triggers(sql)
        val wanted = TRIGGERS.mapValues { (name, body) -> "CREATE TRIGGER $name $body" }
        if (present != wanted) {
            present.keys.forEach { sql.execute("DROP TRIGGER $it") }
            wanted.values.forEach { sql.execute(it) }
        }
        if (present.isNotEmpty()) {
            // An older version sent no labels or resumes, and left imported books on this computer: they go
            // once, for what was read by then.
            if (present != wanted) {
                noteImportedBooks(sql)
                noteWhatWasRead(sql)
            }
            return
        }
        // One deleted while signed out comes back from the account, as on Android: nobody told it.
        sql.execute("DELETE FROM sync_category_rows WHERE local_id NOT IN (SELECT id FROM categories)")
        sql.execute("$NOTE SELECT '$CATEGORY', '$CHANGED', $NOW, NULL, NULL, NULL, id FROM categories ORDER BY id")
        sql.execute(
            "$NOTE SELECT '$NOVEL', '$ENTERED', $NOW, source_id, novel_url, NULL, NULL FROM books " +
                "WHERE favorite = 1 AND ${synced()} ORDER BY rowid",
        )
        BookChoices.outside(sql, clock.wallMillis()) { key ->
            sql.execute("$NOTE VALUES ('$NOVEL', '$ENTERED', $NOW, ?, ?, NULL, NULL)", listOf(key.sourceId, key.url))
        }
        SignIns.note(sql, "favorite = 1 AND ${synced()}")
    }

    /** An older version left imported books on this computer: those keyed by their file enter sync once. */
    private fun noteImportedBooks(sql: SyncSql) = sql.execute(
        "$NOTE SELECT '$NOVEL', '$ENTERED', $NOW, source_id, novel_url, NULL, NULL FROM books " +
            "WHERE favorite = 1 AND source_id = $ANDROID_LOCAL_SOURCE_ID AND ${synced()} ORDER BY rowid",
    )

    /** Each chapter read or in progress in the library, and each novel with a chapter to resume: weighed once sync holds the account's records. */
    private fun noteWhatWasRead(sql: SyncSql) {
        sql.execute(
            "$NOTE SELECT '$CHAPTER', '$BACKFILL', $NOW, r.source_id, r.novel_url, r.chapter_url, NULL FROM reading_states r " +
                "JOIN books b ON b.source_id = r.source_id AND b.novel_url = r.novel_url WHERE b.favorite = 1 AND ${synced("b.")} " +
                "AND (${read("r")} OR ${firstRead("r")} IS NOT NULL) AND NOT ${unknownRead("r")} AND NOT ${doubted("r")} ORDER BY r.rowid",
        )
        sql.execute(
            "$NOTE SELECT '$CHAPTER', '$BACKFILL', $NOW, p.source_id, p.novel_url, p.chapter_url, NULL FROM chapter_progress p " +
                "JOIN books b ON b.source_id = p.source_id AND b.novel_url = p.novel_url WHERE b.favorite = 1 AND ${synced("b.")} " +
                "AND p.fraction > 0 AND NOT ${doubted("p")} AND NOT EXISTS (SELECT 1 FROM sync_changes sc WHERE sc.kind = '$CHAPTER' AND sc.field = '$BACKFILL' " +
                "AND sc.source_id = p.source_id AND sc.novel_url = p.novel_url AND sc.chapter_url = p.chapter_url) ORDER BY p.rowid",
        )
        sql.execute(
            "$NOTE SELECT '$RESUME', '$BACKFILL', $NOW, b.source_id, b.novel_url, NULL, NULL FROM books b " +
                "WHERE b.favorite = 1 AND ${synced("b.")} AND $HAS_HISTORY ORDER BY b.rowid",
        )
    }

    /**
     * Stops noting changes and forgets the notes. For a computer that leaves sync. Each category keeps its sync id: with a
     * new one, the same account would get it a second time at the next sign-in.
     */
    fun uninstall(sql: SyncSql) {
        // What had not gone yet has its say at the next sign-in, as what is read while signed out: noted before the notes
        // go. A reopening that waits keeps waiting.
        val state = sql.syncState()
        // Signed out already, or this sign-in never heard all the account has: what was kept at the sign-out before is still
        // what the account was known to have.
        val complete = state != null && !SignIns.unfinished(sql)
        if (complete) {
            SignIns.clear(sql)
            LastKnown.clear(sql)
            val now = state!!.time(clock, anchor())
            LastKnown.remember(sql, state.account, maxOf(now, state.floor?.let { it.wallMillis + 1 } ?: now))
        } else SignIns.giveUp(sql)
        if (state != null) LastKnown.rememberCategories(sql)
        if (state != null) LastKnown.rememberUnsent(sql) { at -> Hlc(state.time(at).coerceAtLeast(0), 0, state.deviceId) }
        SignIns.rememberUnsent(sql)
        Pending.clear(sql)
        BookChoices.clearPending(sql)
        triggers(sql).keys.forEach { sql.execute("DROP TRIGGER $it") }
        sql.execute("DELETE FROM sync_changes")
        sql.execute("DELETE FROM sync_read_requests")
        sql.execute("DELETE FROM sync_held_places")
        sql.execute("DELETE FROM kept_places")
        NumberWriters.forget(sql)
        // What History holds now was weighed while signed in. At the next sign-in only later openings have a say.
        if (complete) sql.execute(
            "INSERT OR REPLACE INTO settings (name, value) SELECT '$SIGNED_OUT_AT', CAST(COALESCE(MAX(opened_at), 0) AS TEXT) FROM opened_history",
        )
    }

    private fun triggers(sql: SyncSql): Map<String, String?> = sql.query(
        "SELECT name, sql FROM sqlite_master WHERE type = 'trigger' AND substr(name, 1, ${PREFIX.length}) = '$PREFIX'",
    ) { it.text(0)!! to it.text(1) }.toMap()

    /** Drain a large backlog in bounded transactions. Each step rereads membership and the
     * notes that still exist. The last step and the caller always share a transaction. */
    override fun collection() = SyncCollection { sql, sync, limit ->
        if (takeable(sql, settled(sync)) > limit && seed(sql, sync, limit)) {
            // seed already removed its own trigger notes. Leave all other work for the next step.
            before = lastNote(sql)
            true
        } else {
            collect(sql, sync)
            false
        }
    }

    override suspend fun recheckChapters(sql: SyncSql, sync: SyncTransaction, entries: List<QueuedEdit>): Boolean =
        guardChapterQueue(sql, sync, entries)

    override suspend fun collect(sql: SyncSql, sync: SyncTransaction) {
        forget()
        before = lastNote(sql)
        // Without a sync state nothing can be stamped: the notes wait.
        if (sync.state() == null) return
        releaseChapterEdits(sql, sync, exchanges)
        if (releaseHeldOnCollect && releaseHeldPlaces(sql, sync, open(), notes = false, guards = exchanges)) written = true
        privatePlaces.clear()
        val settled = settled(sync)
        val taken = if (before == 0L) emptyList() else booksFirst(notes(sql).filter { settled || !it.waits })
        // A chapter whose note waits is weighed with its novel now, and again once its note's turn comes.
        val notedResumes = taken.filter { it.kind == RESUME }.mapNotNullTo(HashSet()) { it.novel }
        val pass = Pass(sql, sync, taken.mapNotNull { note -> note.chapter?.let { it to note.fields } }.toMap(), notedResumes = notedResumes)
        for (note in taken) pass.take(note)
        // What waits for the account's own records stays until a pull has brought them.
        if (before != 0L) sql.execute("DELETE FROM sync_changes WHERE id <= ? AND NOT ${waitsOutside()} AND field != '$NUMBERS'${if (settled) "" else " AND field != '$BACKFILL'"}", listOf(before))
        // After the notes, whose edits now wait in the queue and so win over what sync holds.
        if (reconcileOnCollect && settled) pass.projectPending()
        if (reconcileOnCollect && !reconciled) {
            pass.reconcile()
            reconciling = true
        }
    }

    /** What was read of a book before it came in goes with its own times, and comes before what was done in it since: see [Pass.sayBefore]. */
    private fun booksFirst(notes: List<Note>): Collection<Note> {
        val entering = notes.filter { it.entersBook }.associateBy { it.novel }
        if (entering.isEmpty()) return notes
        val ordered = LinkedHashSet<Note>()
        for (note in notes) {
            if (note.chapter != null) entering[note.novel]?.let { ordered += it }
            ordered += note
        }
        return ordered
    }

    /** How many notes wait. */
    fun noted(sql: SyncSql): Int = sql.query("SELECT COUNT(*) FROM sync_changes") { it.long(0)!!.toInt() }.single()

    /**
     * How many notes a pass would take now: before sync is [settled], not those that only fill a gap. What is under old
     * numbers waits for the pull, and what was read of a book that left the library since waits for its return.
     */
    private fun takeable(sql: SyncSql, settled: Boolean): Int =
        sql.query("SELECT COUNT(*) FROM sync_changes WHERE NOT ${waitsOutside()} AND field != '$NUMBERS'${if (settled) "" else " AND field != '$BACKFILL'"}") { it.long(0)!!.toInt() }.single()

    /**
     * One step of `SqlSyncStore.seedInChunks`: does what [collect] does, for the rows whose last change
     * is the oldest, until about [limit] edits are queued. Returns whether notes are left that a pass
     * could take now: before sync is settled, not those that only fill a gap, which wait in the table.
     *
     * What the mirror has to say does not depend on where the chunks end. All notes of a row are read
     * together, as [collect] reads them. The chapters of a novel that enters can be thousands, so each
     * is noted here for a later chunk instead of being compared with its novel.
     */
    suspend fun seed(sql: SyncSql, sync: SyncTransaction, limit: Int): Boolean {
        forget()
        if (sync.state() == null) return false
        val before = lastNote(sql)
        val later = ArrayList<Triple<ChapterKey, Long, String>>()
        val pass = Pass(sql, sync, emptyMap(), later)
        val settled = pass.settled()
        // Before sync is settled, a row noted only to fill a gap waits, as in [collect].
        val waits = " AND NOT ${waitsOutside()} AND field != '$NUMBERS'" + if (settled) "" else " AND field != '$BACKFILL'"
        val rows = sql.query(
            "SELECT kind, source_id, novel_url, chapter_url, category_id, MAX(id) AS last FROM sync_changes WHERE id <= ?$waits " +
                "GROUP BY kind, source_id, novel_url, chapter_url, category_id ORDER BY last LIMIT ?",
            listOf(before, limit.toLong()),
        ) { listOf(it.text(0), it.long(1), it.text(2), it.text(3), it.long(4)) }
        val taken = HashSet<List<Any?>>()
        val entered = HashSet<ChapterKey>()
        var noted = 0
        for (row in rows) {
            if (row in taken) continue
            // A book that comes in goes before its chapters. What was read in them before is noted below, and goes with the
            // note that the chapter has already: in the next chunk.
            if (row[0] == CHAPTER) {
                val book = listOf(NOVEL, row[1], row[2], null, null)
                val entering = notes(sql, before, book).filter { it.entersBook }
                if (entering.isNotEmpty()) {
                    entering.forEach { pass.take(it) }
                    sql.execute("DELETE FROM sync_changes WHERE id <= ? AND $SAME_ROW$waits", listOf(before) + book)
                    taken += book
                }
                while (noted < later.size) entered += later[noted++].first
                if (ChapterKey(NovelKey(row[1] as Long, row[2] as String), row[3] as String) in entered) {
                    if (pass.queued + 3 > limit) break
                    continue
                }
            }
            notes(sql, before, row).forEach { pass.take(it) }
            sql.execute("DELETE FROM sync_changes WHERE id <= ? AND $SAME_ROW$waits", listOf(before) + row)
            // Keep the choices and removal together, even when a single novel takes the chunk over its target.
            if (pass.queued + 3 > limit) break
        }
        // What the pass itself wrote to the library is not a change, as in [settle].
        sql.execute("DELETE FROM sync_changes WHERE id > ? AND field NOT IN ('$BACKFILL', '$NUMBERS')", listOf(before))
        for ((chapter, at, field) in later) {
            val key = listOf(chapter.novel.sourceId, chapter.novel.url, chapter.url)
            // One that has a note of its own has its turn at the time of its own change.
            sql.execute(
                "INSERT INTO sync_changes (kind, field, at, source_id, novel_url, chapter_url) SELECT '$CHAPTER', ?, ?, ?, ?, ? " +
                    "WHERE NOT EXISTS (SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND source_id = ? AND novel_url = ? " +
                    // What was read before the book came in is told apart from what was done since.
                    "AND chapter_url = ? AND field ${if (field == ENTERED) "= '$ENTERED'" else "!= '$BACKFILL'"})",
                listOf<Any?>(field, at) + key + key,
            )
        }
        forget()
        return takeable(sql, settled) > 0
    }

    /**
     * Sync holds every record the account had when this computer last pulled all of them. Before that, a
     * record missing here may be on the service: what only fills a gap waits.
     */
    private suspend fun settled(sync: SyncTransaction): Boolean = sync.state()?.let { it.cursor != null && !it.fullResync && !it.scanDirty } == true

    /** The chapters of source EPUBs, with what records are theirs. For one transaction. */
    private var sourceChapters: SourceChapters? = null

    /** The source EPUBs of which this pull brought chapter records, by sync id. */
    private val pulledEditions = HashSet<String>()

    /** The books of which a pull brought the account's place, or that came into the library, by sync id: until a complete pull ([pulled]). */
    private val pulledResumes = HashSet<String>()

    private fun lastNote(sql: SyncSql): Long = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()

    override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) =
        stored(sql, sync, record, null)

    override suspend fun stored(sql: SyncSql, sync: SyncTransaction, record: SyncRecord, previous: SyncRecord.ChapterState?) {
        val pass = Pass(sql, sync, emptyMap())
        when (record) {
            is SyncRecord.Novel -> pass.show(record)
            is SyncRecord.Category -> pass.show(record)
            is SyncRecord.ChapterState -> {
                pass.libraryKey(record.novelId)?.let { if (!exchange(sql, it).incoming(record)) return }
                forgetRetraction(sql, record.novelId, record.chapterUrl)
                if (previous != null) pass.replaced(previous, record)
                pass.show(record, previous)
                pass.arrived(record)
                pass.settledRecord(record)
            }
            is SyncRecord.Resume -> {
                pass.libraryKey(record.novelId)?.let { if (!exchange(sql, it).incoming(record)) return }
                forgetRetraction(sql, record.novelId, "")
                resumes[record.novelId] = sync to record
                pulledResumes += record.novelId
                pass.arrived(record)
            }
            is SyncRecord.Deleted, is SyncRecord.Other, is SyncRecord.Repo, is SyncRecord.Source -> Unit
        }
    }

    /**
     * The service has the record no longer: a category was deleted, or a restore took the account
     * back to before the record was made. A novel leaves the library and a chapter is unread, and
     * both keep their rows.
     */
    override suspend fun removed(sql: SyncSql, sync: SyncTransaction, record: SyncRecord) {
        val pass = Pass(sql, sync, emptyMap())
        when (record) {
            is SyncRecord.Novel -> pass.show(record.copy(inLibrary = false), complete = true)
            is SyncRecord.Category -> pass.remove(record)
            is SyncRecord.ChapterState -> {
                pass.libraryKey(record.novelId)?.let { if (!exchange(sql, it).incoming(record, removed = true)) return }
                pass.retract(record.novelId, record.chapterUrl, record.chapterId)
                pass.forgetRequest(record)
                SourceChapters.forgetUnread(sql, record.chapterId)
                pass.show(record.copy(read = false, firstReadAt = null, progress = null), previous = null, removing = true)
                pass.takenBack(record)
            }
            is SyncRecord.Resume -> {
                pass.libraryKey(record.novelId)?.let { if (!exchange(sql, it).incoming(record, removed = true)) return }
                resumes.remove(record.novelId)
                pass.retract(record.novelId, "", record.chapterId)
                pass.remove(record)
            }
            is SyncRecord.Deleted, is SyncRecord.Other, is SyncRecord.Repo, is SyncRecord.Source -> Unit
        }
    }

    override suspend fun chapterAbsent(sql: SyncSql, sync: SyncTransaction, novelId: String, chapterId: String, chapterUrl: String) {
        val pass = Pass(sql, sync, emptyMap())
        pass.libraryKey(novelId)?.let {
            if (!exchange(sql, it).allows(chapterUrl) || SyncIds.chapterId(novelId, chapterUrl) != chapterId) return
        }
        pass.retract(novelId, chapterUrl, chapterId)
        if (settled(sync)) pass.projectPending()
    }

    override suspend fun reconcileChapter(sql: SyncSql, sync: SyncTransaction, record: SyncRecord.ChapterState) {
        Pass(sql, sync, emptyMap()).show(record, previous = record, replay = true)
    }

    /**
     * The service refused the file of a source book, and it left the queue in this transaction. A missing object
     * is sent once more; anything else waits for a person. The app can stop right after: nothing counts again.
     */
    override suspend fun fileRefused(
        sql: SyncSql, sync: SyncTransaction, refusal: io.grimoire.reading.sync.BookFileRefusal,
        features: io.grimoire.reading.sync.SyncFeatures,
    ) {
        val account = sync.state()?.account ?: return
        if (!refusal.source ||
            !features.sourceBookFiles && refusal.reason == io.grimoire.reading.sync.BookFileRefusal.Reason.INVALID_FILE) return
        if (refusal.reason == io.grimoire.reading.sync.BookFileRefusal.Reason.FILE_MISSING) {
            sql.execute(
                "INSERT OR IGNORE INTO source_file_requests(account,novelId,sha256,retries) VALUES(?,?,?,1)",
                listOf(account, refusal.novelId, refusal.file.sha256),
            )
            if (sql.query("SELECT changes()") { it.long(0) }.single() == 1L) return
        }
        sql.execute(
            "UPDATE novel_files SET autoUpload=0,manual=0 WHERE uploadAccount=? AND novelId=? AND sha256=?",
            listOf(account, refusal.novelId, refusal.file.sha256),
        )
    }

    override suspend fun accountReset(sql: SyncSql, sync: SyncTransaction) {
        sql.execute("DELETE FROM sync_read_requests")
        sql.execute("DELETE FROM sync_absent_marks")
        sql.execute("DELETE FROM chapter_holds WHERE kind='edit' AND request_epoch IS NOT NULL")
    }

    /** Reconciles waiting local resumes against pulled read marks and remote resumes before pushing. */
    override suspend fun pulled(sql: SyncSql, sync: SyncTransaction) {
        val pass = Pass(sql, sync, emptyMap())
        endPassed(sql)
        projectResumes(sql)
        // Before anything is weighed: what came under an old number is about a chapter here too.
        val numbered = if (settled(sync)) pass.readNumbers() else emptySet()
        pass.reconcileResumes()
        pass.completeEdits()
        pass.sendOvertaken(pulledEditions.toSet())
        pulledEditions.clear()
        if (settled(sync)) {
            pass.checkOpenMoves()
            pass.finishCategories()
            pass.projectPending(afterPull = true)
            pass.weighOutsideOpenings()
            // Last, after the rule above weighed what waits: Continue follows the account where nothing of this computer's does.
            pass.followAccount(pulledResumes + numbered)
            pulledResumes.clear()
        }
    }

    /**
     * What a chapter of a source EPUB says depends on what is at its address: another edition can have another chapter
     * there. The device looks at what is there before it sends.
     */
    override suspend fun looksFirst(sql: SyncSql, sync: SyncTransaction, edit: SyncEdit): Boolean {
        val (novelId, url) = when (edit) {
            is SyncEdit.PutChapterState -> edit.novelId to edit.chapterUrl
            is SyncEdit.PutChapterMarks -> edit.novelId to edit.chapters.first().chapterUrl
            // Signed in again: whether the account's category is hidden by now is not known yet ([Pass.checkOpenMoves]).
            is SyncEdit.PutNovel -> return edit.category != null && LastKnown.book(sql, edit.novelId) != null
            else -> return false
        }
        val key = Pass(sql, sync, emptyMap()).libraryKey(novelId) ?: return false
        // At a sign-in the two rules for openings made apart need what both devices finished: nothing is sent unseen.
        if (SignIns.has(sql, key.sourceId, key.url)) return true
        return sourceChapters(sql).has(key, url)
    }

    private fun sourceChapters(sql: SyncSql): SourceChapters = sourceChapters ?: SourceChapters(sql).also { sourceChapters = it }

    override suspend fun settle(sql: SyncSql) {
        projectResumes(sql)
        if (reconciling) reconciled = true
        forget()
        endPassed(sql)
        sql.execute("DELETE FROM sync_changes WHERE id > ? AND field NOT IN ('$ENTERED', '$BACKFILL', '$ASKED', '$NUMBERS')", listOf(before))
    }

    private data class AbsentMark(val url: String, val at: Long, val epoch: String?, val stamp: Hlc)

    /** One row that changed: what changed in it, and when it last did. */
    private class Note(val kind: String, val novel: NovelKey?, val chapter: ChapterKey?, val category: Long?) {
        val fields = HashSet<String>()
        val times = if (kind == NOVEL) mutableMapOf<String, Long>() else null
        var at = 0L

        /** When the reader last marked the chapter, and was last at a place in it, as far as these notes say. */
        var markedAt: Long? = null
        var placedAt: Long? = null

        /** The last note of a place. */
        var placedId = 0L

        /** The address of the chapter opened last, of a [RESUME] note that names one. */
        var opened: String? = null

        /** Latest `sync_changes.id` for an [OPENED] note on this novel. */
        var openedId = 0L

        /** Whether another chapter than [opened] was opened since the last collection. */
        var openedElsewhere = false

        /** The book comes into sync. */
        val entersBook get() = kind == NOVEL && (ENTERED in fields || MEMBERSHIP in fields)

        /** Only asks what sync lacks: it is weighed once sync holds what the account has. */
        val waits get() = fields == setOf(BACKFILL)
    }

    /**
     * The notes up to [upTo], one for each row, in the order of each row's last change. Only those of
     * [only], when it names a row by the columns of [SAME_ROW].
     */
    private fun notes(sql: SyncSql, upTo: Long = before, only: List<Any?>? = null): Collection<Note> {
        val notes = LinkedHashMap<Any, Note>()
        sql.query(
            "SELECT kind, field, at, source_id, novel_url, chapter_url, category_id, id FROM sync_changes WHERE id <= ? AND NOT ${waitsOutside()} AND field != '$NUMBERS'" +
                (if (only == null) "" else " AND $SAME_ROW") + " ORDER BY id",
            listOf<Any?>(upTo) + only.orEmpty(),
        ) { row ->
            val kind = row.text(0)!!
            val novel = row.long(3)?.takeIf { it >= 0 }?.let { source -> row.text(4)?.takeIf(String::isNotBlank)?.let { NovelKey(source, it) } }
            val chapter = if (kind == CHAPTER && novel != null) row.text(5)?.takeIf(String::isNotBlank)?.let { ChapterKey(novel, it) } else null
            val category = if (kind == CATEGORY) row.long(6) else null
            val key: Any = when (kind) {
                NOVEL -> novel ?: return@query
                CHAPTER -> chapter ?: return@query
                CATEGORY -> category ?: return@query
                RESUME -> RESUME to (novel ?: return@query)
                else -> return@query
            }
            val note = notes.remove(key) ?: Note(kind, novel, chapter, category)
            val field = row.text(1)!!
            note.fields += field
            note.times?.set(field, row.long(2)!!)
            if (kind == RESUME && field == OPENED) {
                if (note.opened != null && row.text(5) != null && note.opened != row.text(5)) note.openedElsewhere = true
                note.opened = row.text(5) ?: note.opened
                note.openedId = maxOf(note.openedId, row.long(7)!!)
            }
            // That its book came in is no time of anything done in the chapter.
            if (kind != CHAPTER || field != ENTERED) note.at = maxOf(note.at, row.long(2)!!)
            if (field == READ || field == ASKED) note.markedAt = maxOf(note.markedAt ?: 0L, row.long(2)!!)
            if (field == PROGRESS) {
                note.placedAt = maxOf(note.placedAt ?: 0L, row.long(2)!!)
                note.placedId = maxOf(note.placedId, row.long(7)!!)
            }
            notes[key] = note
        }
        return notes.values
    }

    private class NovelRow(
        val key: NovelKey,
        val inLibrary: Boolean,
        /** The address when there is no title. */
        val title: String,
        val author: String?,
        val cover: String?,
        /** Null in no category, and when the row names a category that is not there. */
        val category: Long?,
        /** Null when the row holds a value that is not a rating. */
        val rating: Int?,
        val overrides: SyncOverrides,
    )

    /** A category with an empty name has a space for one: the service takes no empty name. */
    private class CategoryRow(val localId: Long, val name: String, val order: Int, val hidden: Boolean)

    /**
     * A chapter's read state and non-incognito progress here, and its [label] in its book's chapter list.
     * A chapter with no `reading_states` row is unread with no first read.
     */
    private class ChapterRow(
        val key: ChapterKey,
        val read: Boolean,
        val firstReadAt: Long?,
        val label: Label = Label.NONE,
        val progress: Double? = null,
    ) {
        /** Unread and never read: as a chapter with no row, it takes what sync knows for read state. */
        val isUnread get() = !read && firstReadAt == null
    }

    /** What a chapter is called, as the service takes it. The source may give no title, no number, or neither. */
    internal data class Label(val title: String?, val number: Double?) {
        val isEmpty get() = title == null && number == null

        companion object {
            val NONE = Label(null, null)

            /**
             * A label from a chapter list. The app keeps the number as a Float: 12.1 is sent as 12.1, not as
             * the nearest Float written out in full. -1, what a source gives for no number, is none.
             */
            fun of(title: String?, number: Double?) =
                Label(SyncLimits.chapterTitle(title), SyncLimits.chapterNumber(number?.toFloat()?.toString()?.toDouble()))
        }
    }

    /** What sync knows of a novel: its record with the queued edits applied. */
    private class KnownNovel(record: SyncRecord.Novel?) {
        var inLibrary = record?.inLibrary ?: false
        val revision = record?.membershipRevision ?: 0
        var category = record?.categoryId
        var rating = record?.rating
        var overrides = record?.overrides ?: SyncOverrides()
        var snapshot = record?.snapshot
        val sourceName get() = snapshot?.sourceName?.takeIf { it.isNotBlank() }

        /** The fields a queued edit sets. */
        val waiting = HashSet<String>()

        /** The fields of edits the service refused, dropped now: the row is asked about them again. */
        val refused = HashSet<String>()
        var refusedMove: QueuedEdit? = null
    }

    private class KnownCategory(val name: String?, val order: Int?, val hidden: Boolean?)

    /**
     * [noted] are the chapters with a note of their own in this transaction. With [later], the chapters
     * a novel brings along are put there and not compared, each with the time of the novel's change.
     */
    private inner class Pass(
        private val sql: SyncSql, private val sync: SyncTransaction, private val noted: Map<ChapterKey, Set<String>>,
        private val later: MutableList<Triple<ChapterKey, Long, String>>? = null,
        private val notedResumes: Set<NovelKey> = emptySet(),
    ) {
        private val records = SyncRecords(sql)
        private var settledState: Boolean? = null

        /** The books that came in in this pass. */
        private val entered = HashSet<NovelKey>()

        /** See [DesktopLibraryMirror.settled]. */
        suspend fun settled(): Boolean = settledState ?: settled(sync).also { settledState = it }

        /** Weighs the row again once [settled]. */
        private fun later(kind: String, novel: NovelKey, chapter: String?) = sql.execute(
            "$NOTE SELECT ?, '$BACKFILL', $NOW, ?, ?, ?, NULL WHERE NOT EXISTS (SELECT 1 FROM sync_changes " +
                "WHERE kind = ? AND source_id = ? AND novel_url = ? AND chapter_url IS ? AND field = '$BACKFILL')",
            listOf(kind, novel.sourceId, novel.url, chapter, kind, novel.sourceId, novel.url, chapter),
        )

        /** How many edits this pass queued. */
        var queued = 0
            private set

        /** Queues [edit] for a change made at wall time [at]. */
        private suspend fun queue(edit: SyncEdit, at: Long) {
            val ago = (clock.wallMillis() - at).coerceAtLeast(0)
            sync.queue(edit, at, clock.monotonicMillis()?.let { it - ago }, clock.generation(), anchor())
            queued++
        }

        val sources: SourceChapters get() = sourceChapters(sql)

        fun libraryKey(novelId: String): NovelKey? = libraryRow(novelId)

        /** Whether the book with this sync id is a source EPUB of this library. */
        fun isSourceBook(novelId: String): Boolean = libraryRow(novelId)?.let { sources.hasNovel(it) } == true

        /** The place [stored] in the account as a chapter here ([SourceChapters.here]), with the name the chapter has here. */
        private fun here(key: NovelKey, stored: SyncRecord.Resume): SyncRecord.Resume = sources.here(key, stored).let { now ->
            if (now === stored) return stored
            val label = chapterList(key).entries.firstOrNull { SyncLimits.url(it.key) != null && SyncIds.chapterId(stored.novelId, it.key) == now.chapterId }?.value
            now.copy(chapterTitle = label?.title ?: now.chapterTitle, chapterNumber = label?.number)
        }

        /** Where the account resumes the book, as a chapter here. */
        private fun resumeOf(key: NovelKey, novelId: String): SyncRecord.Resume? = records.resume(novelId)?.let { here(key, it) }

        /** Notes what a pulled record asks for after the pull. */
        fun arrived(record: SyncRecord.ChapterState) {
            val key = libraryRow(record.novelId) ?: return
            if (sources.isEarlier(key, record.chapterUrl)) numbersToRead(sql, key)
            else if (sources.hasNovel(key) && !sources.hasMoved(key)) pulledEditions += record.novelId
        }

        /** Our own push at a lasting address settled: any pre-move decision belongs to this address now. */
        suspend fun settledRecord(record: SyncRecord.ChapterState) {
            if (!hasLastingAddress(record.chapterUrl)) return
            if (record.hlc.deviceId != sync.state()?.deviceId) return
            val key = libraryRow(record.novelId) ?: return
            sources.settledAt(key, record.chapterUrl)
        }

        /** A place under an old number asks for the same: it can be all that another device said of the book. */
        fun arrived(record: SyncRecord.Resume) {
            val key = libraryRow(record.novelId) ?: return
            if (sources.isEarlier(key, record)) numbersToRead(sql, key)
        }

        /** The account no longer has [record]. What it still has of the chapter under an old number counts again. */
        fun takenBack(record: SyncRecord.ChapterState) {
            val key = libraryRow(record.novelId)?.takeIf(sources::hasMoved) ?: return
            if (record.chapterUrl !in chapterList(key)) return
            sources.undecided(key, record.chapterUrl)
            numbersToRead(sql, key)
        }

        private val numbered = HashMap<NovelKey, Map<String, List<SyncRecord.ChapterState>>>()

        /** What the account holds about the chapter at [url] under its old numbers, from devices with an earlier version. */
        private fun saidByNumber(key: NovelKey, novelId: String, url: String): List<SyncRecord.ChapterState> =
            numbered.getOrPut(key) { numberedRecords(sql, key, novelId, sources) }[url].orEmpty()

        /** Another device's record that the chapter was finished, under an old number, when the chapter is read here now. */
        private fun finishedByNumber(key: NovelKey, novelId: String, url: String, deviceId: String): SyncRecord.ChapterState? =
            saidByNumber(key, novelId, url).firstOrNull { it.read && it.hlc.deviceId != deviceId }?.takeIf { chapterRow(ChapterKey(key, url)).read }

        /** Of the books with a note for it: see [readNumbers]. Answers them by sync id. */
        suspend fun readNumbers(): Set<String> {
            val books = sql.query("SELECT DISTINCT source_id, novel_url FROM sync_changes WHERE field = '$NUMBERS'") { NovelKey(it.long(0)!!, it.text(1)!!) }
            return books.filter { it !in entering }.mapNotNullTo(LinkedHashSet()) { key ->
                sql.execute("DELETE FROM sync_changes WHERE field = '$NUMBERS' AND source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url))
                if (!synced(key) || !sources.hasMoved(key) || novelRow(key)?.inLibrary != true) null
                else syncNovelId(key)!!.also { readNumbers(key, it) }
            }
        }

        /**
         * What the account holds of the book under old chapter numbers, from versions before the shared chapter list, goes to
         * the chapters it is about: each mark and place that is later than what is known here, and with the time it was made
         * to their addresses in the account too. What is in doubt changes nothing.
         */
        private suspend fun readNumbers(key: NovelKey, novelId: String) {
            val device = sync.state()?.deviceId ?: return
            val list = chapterList(key)
            // Where only the app that made it could say which chapter it is, the account is asked.
            records.resume(novelId)?.let { sources.certain(key, it) }
            val numbered = numberedRecords(sql, key, novelId, sources).filterKeys { it in list }
            // A device that moved earlier can have said something later at the lasting address.
            val here = records.chapterStatesByIds(numbered.keys.map { SyncIds.chapterId(novelId, it) })
            takeLater(key, novelId, device, numbered.mapValues { (url, all) -> all + listOfNotNull(here[SyncIds.chapterId(novelId, url)]) })
        }

        /** Of the [latest] records of each chapter, the last mark and the last place, where they are later than what is known here. */
        private suspend fun takeLater(key: NovelKey, novelId: String, device: String, latest: Map<String, List<SyncRecord.ChapterState>>) {
            if (latest.isEmpty()) return
            // The later notes are of what this pull itself wrote here.
            val known = SourceEdition.decisions(sql, key, novelId, latest.keys.toList(), sources, through = this@DesktopLibraryMirror.before) { _, _, _ -> false }
            for ((url, all) in latest) {
                val chapter = ChapterKey(key, url)
                val row = chapterRow(chapter)
                // Two old numbers of one document. The later of them is what the reader did last, of marks and of places.
                val mark = lastMark(sql, all)
                val placed = lastPlace(sql, all)
                val doubted = sources.isDoubted(key, url)
                val before = known[url]?.takeUnless { doubted }
                val marked = before?.mark ?: row.firstReadAt?.takeIf { row.read && !doubted }?.let { stampOf(it) }
                // A record already at the lasting address is settled by the service per field; only an old-numbered record needs carrying over.
                val newerMark = mark != null && mark.chapterUrl != url && (marked == null || mark.hlc > marked)
                val newerPlace = placed != null && placed.first.chapterUrl != url &&
                    (before?.place?.let { placed.first.hlc > it } ?: (doubted || placed.second > (row.progress ?: 0.0)))
                val id = SyncIds.chapterId(novelId, url)
                val own = records.chapterState(id)
                // A lasting-address record pulled before this book moved was skipped while unlisted or doubted.
                // Apply it first via normal show() (which respects waiting local edits and clears doubt without re-emitting)
                // so neither a skip nor a mixed old-numbered update drops its fields.
                val showOwn = own != null && (doubted || (mark?.chapterUrl == url && (marked == null || mark.hlc > marked)) ||
                    (placed?.first?.chapterUrl == url && (before?.place?.let { placed.first.hlc > it } ?: (placed.second > (row.progress ?: 0.0)))))
                if (showOwn) show(own, previous = own)
                if (!newerMark && !newerPlace) continue
                val current = if (showOwn) chapterRow(chapter) else row
                show(
                    checkNotNull(listOfNotNull(mark.takeIf { newerMark }, placed?.first.takeIf { newerPlace }).maxByOrNull { it.hlc }).copy(
                        chapterId = id, chapterUrl = url, chapterTitle = current.label.title, chapterNumber = current.label.number,
                        read = if (mark != null && newerMark) mark.read else current.read,
                        firstReadAt = if (newerMark) all.fold(current.firstReadAt) { first, record -> earliest(first, record.firstReadAt) } else current.firstReadAt,
                        progress = if (placed != null && newerPlace) placed.first.progress else current.progress?.let(::ChapterProgress),
                    ), previous = own, weighed = true,
                )
                sources.endDoubt(key, url)
                val said = SourceChapters.Decision(mark?.hlc.takeIf { newerMark } ?: marked, placed?.first?.hlc.takeIf { newerPlace }, url)
                sources.decided(key, url, said)
                val decision = before?.with(said) ?: said
                sayAll(novelId, chapterRow(chapter), (decision.mark ?: decision.place)!!.after(device), decision, replaces = false)
            }
        }

        /** Whether a record or an unsent edit with this [title] and stamp, at the address [url], is about another chapter. */
        private fun isOfAnother(key: NovelKey, url: String, title: String?, hlc: Hlc?): Boolean =
            sources.has(key, url) && sources.isOfAnother(key, url, chapterList(key)[url]?.title, title, hlc)

        /** Another edition's chapter took the place of [previous]. That one was the last to say when its chapter was read here. */
        fun replaced(previous: SyncRecord.ChapterState, record: SyncRecord.ChapterState) {
            val key = libraryRow(record.novelId) ?: return
            if (sources.hasNovel(key) && !isOfAnother(key, record.chapterUrl, previous.chapterTitle, previous.hlc) &&
                !isOfAnother(key, record.chapterUrl, record.chapterTitle, record.hlc)) SourceChapters.noteChange(sql, previous, record)
            if (!sources.has(key, record.chapterUrl)) return
            if (isOfAnother(key, record.chapterUrl, record.chapterTitle, record.hlc) &&
                !isOfAnother(key, record.chapterUrl, previous.chapterTitle, previous.hlc)) {
                sources.decided(key, record.chapterUrl, SourceChapters.Decision.of(sql, previous))
            }
        }

        /**
         * What waits here was written before the pull brought another chapter's record to its address. It is said
         * completely then, and after that record: no mark or place of that chapter may stay under the title of this one.
         */
        suspend fun completeEdits() {
            val seen = LinkedHashSet<Pair<String, String>>()
            var after = 0L
            while (true) {
                val page = sync.queued(after, 200)
                for (entry in page) {
                    if (entry.rejection != null || entry.batch != null) continue
                    when (val edit = entry.edit) {
                        is SyncEdit.PutChapterState -> seen += edit.novelId to edit.chapterUrl
                        is SyncEdit.PutChapterMarks -> edit.chapters.forEach { seen += edit.novelId to it.chapterUrl }
                        else -> Unit
                    }
                }
                if (page.size < 200) break
                after = page.last().position
            }
            for ((novelId, url) in seen) {
                val key = libraryRow(novelId) ?: continue
                if (!sources.has(key, url) || url !in chapterList(key)) continue
                val id = SyncIds.chapterId(novelId, url)
                if (hasLastingAddress(url)) {
                    // Only a pre-move replay queued from an old address can be superseded here; normal lasting-address
                    // edits carry per-field stamps resolved by the service and must never be overwritten or re-emitted.
                    reconcilePreMoveAtLastingAddress(key, novelId, id, url)
                    continue
                }
                val other = records.chapterState(id)?.takeIf { isOfAnother(key, url, it.chapterTitle, it.hlc) } ?: continue
                val mine = records.queuedChapters(novelId, setOf(url)).filter { (edit, hlc) -> !isOfAnother(key, url, edit.chapterTitle, hlc) }
                if (mine.isEmpty()) continue
                // One that already says all there is to say, after that record, stays.
                if (mine.any { (edit, hlc) -> edit.read != null && edit.progress != null && hlc > other.hlc }) continue
                val device = sync.state()?.deviceId ?: return
                sayAll(novelId, chapterRow(ChapterKey(key, url)), checkNotNull(Hlc.newest(mine.maxOf { it.second }, other.hlc)).after(device),
                    decision = null, replaces = true)
            }
        }

        /**
         * When a chapter moved from an old numbered address to its lasting address [url] and a device that moved earlier
         * already wrote a provably newer opposite mark or reset at [url], drops the superseded field(s) from the pre-move
         * edit and shows the service's record locally without re-emitting it at a bumped counter.
         */
        private suspend fun reconcilePreMoveAtLastingAddress(key: NovelKey, novelId: String, id: String, url: String) {
            val decision = sources.decision(key, url)?.takeIf { it.url != url } ?: return
            val own = records.chapterState(id) ?: return
            val device = sync.state()?.deviceId ?: return
            val preMoveStamp = Hlc.newest(decision.mark, decision.place)?.after(device) ?: return
            val preMove = sync.queuedFor(RecordRef(RecordKind.CHAPTER_STATE, id), 0)
                .filter { it.batch == null && it.rejection == null && it.hlc <= preMoveStamp }
            val queuedProgress = preMove.mapNotNull { (it.edit as? SyncEdit.PutChapterState)?.progress?.fraction }.lastOrNull()
            val ownMark = marked(sql, own)?.hlc
            val ownPlace = lastPlace(sql, listOf(own))
            val markProven = own.progress == null ||
                (!own.read && own.progress?.fraction == 0.0) ||
                own.progress?.let { queuedProgress != null && samePlace(it.fraction, queuedProgress) } == true
            val placeProven = ownMark == null || (!own.read && ownPlace?.second == 0.0)
            var changed = false
            for (entry in preMove) {
                val edit = entry.edit as? SyncEdit.PutChapterState ?: continue
                val dropRead = edit.read != null && markProven && own.read != edit.read!!.read && ownMark != null && ownMark > entry.hlc
                val dropPlace = edit.progress != null && placeProven && ownPlace != null &&
                    !samePlace(ownPlace.second, edit.progress!!.fraction) && ownPlace.first.hlc > entry.hlc
                if (!dropRead && !dropPlace) continue
                val keepFirstRead = edit.firstReadAt?.takeIf { own.firstReadAt == null || it < own.firstReadAt!! }
                val next = edit.copy(
                    read = edit.read.takeUnless { dropRead },
                    firstReadAt = if (dropRead) keepFirstRead else edit.firstReadAt,
                    progress = edit.progress.takeUnless { dropPlace },
                )
                if (next.read == null && next.firstReadAt == null && next.progress == null) sync.dequeue(listOf(entry.position))
                else sync.replace(entry.copy(edit = next))
                changed = true
            }
            sources.settledAt(key, url)
            if (changed) {
                sources.endDoubt(key, url)
                show(own, previous = own)
            }
        }

        /**
         * A device with another edition can have put its record in the place of one from here. Once that device has
         * this edition too, its chapter has a newer record at the address it has here. The old one says nothing any
         * more then, and what was read here of the chapter at its address goes out again, once for each edition.
         */
        suspend fun sendOvertaken(novelIds: Set<String>) {
            for (novelId in novelIds) {
                val key = libraryRow(novelId) ?: continue
                val urls = chapterList(key).keys.filter { syncedChapterUrl(it) != null && sources.has(key, it) }
                val held = records.chapterStatesByIds(urls.map { SyncIds.chapterId(novelId, it) })
                val (own, other) = urls.mapNotNull { url -> held[SyncIds.chapterId(novelId, url)]?.let { url to it } }
                    .partition { (url, record) -> !isOfAnother(key, url, record.chapterTitle, record.hlc) }
                val stamps = own.groupBy({ it.second.chapterTitle }, { it.second.hlc })
                for ((url, record) in other) {
                    val row = chapterRow(ChapterKey(key, url))
                    if (!row.read && (row.progress ?: 0.0) <= 0.0) continue
                    if (record.chapterTitle == null || stamps[record.chapterTitle]?.singleOrNull()?.let { it > record.hlc } != true) continue
                    if (sources.sendsAgain(key, url)) chapterChanged(novelId, row, setOf(NEW), clock.wallMillis())
                }
            }
        }

        /**
         * All there is to say of a chapter, taking the place of what waits: its mark, its place, its name and number. That
         * nobody read it, or was at a place in it, is part of that only when the reader did that, by the [decision], or when it
         * [replaces] what is there of another chapter. A lasting address never had one, and another device can have said
         * there or under an old number what this one has not heard yet.
         */
        private suspend fun sayAll(novelId: String, row: ChapterRow, stamp: Hlc?, decision: SourceChapters.Decision?, replaces: Boolean) {
            val url = row.key.url
            val id = SyncIds.chapterId(novelId, url)
            val private = isIncognitoMark(row.key)
            val all = replaces || !hasLastingAddress(url)
            val read = row.read && !private
            val fraction = row.progress ?: 0.0
            // Who only marked the chapter was not there then: the place is from when it was opened. The end of a finished one goes with its mark.
            val place = decision?.place ?: if (stamp != null && !all && fraction > 0.0 && !(read && fraction >= 1.0)) stampOrUnknown(placedAt(row.key, fraction)) else null
            val edit = SyncEdit.PutChapterState(
                id, novelId, url,
                read = ReadIntent(read, ReadCause.EXPLICIT).takeIf { all || read || decision?.mark != null },
                firstReadAt = knownFirstRead(row)?.takeIf { !private },
                progress = ChapterProgress(fraction).takeIf { all || fraction > 0.0 || place != null },
                chapterTitle = row.label.title, chapterNumber = row.label.number,
            )
            sync.dequeue(sync.queuedFor(RecordRef(RecordKind.CHAPTER_STATE, id), 0).filter { it.batch == null && it.rejection == null }.map { it.position })
            if (edit.read != null) {
                for (entry in sync.queuedChapterMarks(novelId)) {
                    if (entry.batch != null || entry.rejection != null) continue
                    if (stamp != null && entry.hlc > stamp) continue
                    val list = entry.edit as SyncEdit.PutChapterMarks
                    val replaced = list.chapters.indices.filterTo(HashSet()) { list.chapters[it].chapterUrl == url }
                    if (replaced.isEmpty()) continue
                    val rest = entry.splitChapterMarks(replaced) { _, _ -> }
                    if (rest == null) sync.dequeue(listOf(entry.position)) else sync.replace(rest)
                    pendingLists.remove(novelId)
                }
            }
            if (stamp != null) {
                val device = sync.state()?.deviceId
                val earlier = place != null && !all && decision?.mark != null && place < decision.mark && edit.progress != null && edit.read != null
                sync.queueAt(if (earlier) edit.copy(progress = null) else edit, stamp, clock.wallMillis())
                if (earlier && device != null) sync.queueAt(edit.copy(read = null, firstReadAt = null), place!!.after(device), clock.wallMillis())
                // Where the reader was later than they marked it, that place goes as of then.
                if (place != null && device != null && place > stamp) {
                    sync.queueAt(edit.copy(read = null, firstReadAt = null), place.after(device), clock.wallMillis())
                }
            } else queue(edit, clock.wallMillis())
            queued++
            forgetRequest(row.key)
        }

        private fun isIncognitoMark(key: ChapterKey): Boolean = sql.query(
            "SELECT 1 FROM incognito_read_marks WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(key.novel.sourceId, key.novel.url, key.url),
        ) { true }.isNotEmpty()

        suspend fun take(note: Note) = when {
            note.chapter != null -> chapterChanged(note.chapter, note.fields, note.at, note.markedAt, note.placedAt, note.placedId)
            note.kind == RESUME && note.novel != null -> resumed(note.novel, note.opened, note.at, note.openedId, note.openedElsewhere, signIn = SignIns.has(sql, note.novel.sourceId, note.novel.url))
            note.novel != null -> novelChanged(note.novel, note.fields, note.at, checkNotNull(note.times))
            note.category != null -> categoryChanged(note.category, note.at)
            else -> Unit
        }

        // ---- What the app's rows say ----

        private fun novelRow(key: NovelKey): NovelRow? = sql.query(
            "SELECT b.favorite, json_extract(b.metadata, '$.title'), json_extract(b.metadata, '$.author'), " +
                "json_extract(b.metadata, '$.thumbnailUrl'), (SELECT c.id FROM categories c WHERE c.id = b.category_id), " +
                "b.user_rating, b.override_title, b.override_author FROM books b WHERE b.source_id = ? AND b.novel_url = ?",
            listOf(key.sourceId, key.url),
        ) {
            NovelRow(
                key = key, inLibrary = it.long(0) == 1L,
                title = SyncLimits.text(it.text(1)) ?: SyncLimits.text(key.url).orEmpty(),
                author = SyncLimits.text(it.text(2)), cover = SyncLimits.url(it.text(3)),
                category = it.long(4), rating = it.long(5)?.takeIf { rating -> rating in 1..10 }?.toInt(),
                overrides = SyncOverrides(SyncLimits.text(it.text(6)), SyncLimits.text(it.text(7))),
            )
        }.firstOrNull()

        private fun categoryRow(localId: Long): CategoryRow? = sql.query(
            "SELECT id, name, sort_order, is_hidden FROM categories WHERE id = ?", listOf(localId),
        ) {
            CategoryRow(
                it.long(0)!!, SyncLimits.text(it.text(1)) ?: NO_NAME, it.long(2)!!.coerceIn(0, MAX_ORDER).toInt(), it.long(3) != 0L,
            )
        }.firstOrNull()

        /** The row of the category with this sync id, if it has one here. */
        private fun categoryRowOf(id: String?): Long? = if (id == null) null else sql.query(
            "SELECT m.local_id FROM sync_category_rows m JOIN categories c ON c.id = m.local_id WHERE m.id = ?", listOf(id),
        ) { it.long(0)!! }.firstOrNull()

        private fun categoryIdOf(localId: Long): String? =
            sql.query("SELECT id FROM sync_category_rows WHERE local_id = ?", listOf(localId)) { it.text(0)!! }.firstOrNull()

        /** The key of a book in the library here, by its sync id. */
        private fun libraryRow(novelId: String): NovelKey? {
            val rows = libraryRows ?: sql.query("SELECT source_id, novel_url FROM books WHERE favorite = 1 AND ${synced()}") {
                val key = NovelKey(it.long(0)!!, it.text(1)!!)
                syncNovelId(key)?.let { id -> id to key }
            }.filterNotNull().toMap().also { libraryRows = it }
            return rows[novelId]
        }

        /** The chapters of a book's list by URL, each with its label. The first of two with one URL counts. */
        private fun chapterList(key: NovelKey): Map<String, Label> = chapterLists.getOrPut(key) {
            val list = LinkedHashMap<String, Label>()
            sql.query(
                "SELECT json_extract(c.value, '$.url'), json_extract(c.value, '$.name'), json_extract(c.value, '$.number') " +
                    "FROM books b, json_each(b.metadata, '$.chapters') c WHERE b.source_id = ? AND b.novel_url = ? ORDER BY c.key",
                listOf(key.sourceId, key.url),
            ) { row -> row.text(0)?.let { url -> if (url !in list) list[url] = Label.of(row.text(1), row.double(2)) } }
            list
        }

        private fun chapterProgress(key: ChapterKey): Double? = sql.query(
            "SELECT fraction FROM chapter_progress WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(key.novel.sourceId, key.novel.url, key.url),
        ) { normalizeProgressFraction(it.double(0)) }.firstOrNull()

        private fun chapterProgressRows(key: NovelKey): Map<String, Double> = sql.query(
            "SELECT chapter_url, fraction FROM chapter_progress WHERE source_id = ? AND novel_url = ?",
            listOf(key.sourceId, key.url),
        ) { row -> normalizeProgressFraction(row.double(1))?.let { row.text(0)!! to it } }.filterNotNull().toMap()

        private fun chapterRow(key: ChapterKey): ChapterRow {
            val progress = chapterProgress(key)
            return sql.query(
                "SELECT r.state, ${markOf("r")} WHERE r.source_id = ? AND r.novel_url = ? AND r.chapter_url = ?",
                listOf(key.novel.sourceId, key.novel.url, key.url),
            ) { readState(key, it, progress) }.firstOrNull() ?: unread(key, progress)
        }

        /** A chapter with no read state here. */
        private fun unread(key: ChapterKey, progress: Double? = null) = ChapterRow(key, false, null, labelOf(key), progress)

        private fun labelOf(key: ChapterKey): Label = chapterList(key.novel)[key.url] ?: Label.NONE

        /** A chapter read in incognito only is, to sync, as it was before that ([CREATE_INCOGNITO_READ_MARKS]). */
        private fun readState(key: ChapterKey, row: SyncSqlRow, progress: Double?): ChapterRow =
            if (row.long(1) != null) ChapterRow(key, false, row.long(2), labelOf(key), progress) else runCatching { decodeReadingStateRecord(row.text(0)!!).value }.getOrNull()
                ?.let { ChapterRow(key, it.status == ReadStatus.READ, it.firstReadAt, labelOf(key), progress) }
                ?: unread(key, progress)

        /** The chapters of a book that have read state or progress here, by URL. */
        private fun chapterRows(key: NovelKey): Map<String, ChapterRow> {
            val progressByUrl = chapterProgressRows(key)
            val rows = sql.query(
                "SELECT r.state, ${markOf("r")} WHERE r.source_id = ? AND r.novel_url = ?", listOf(key.sourceId, key.url),
            ) { row -> row.text(3)!!.let { url -> url to readState(ChapterKey(key, url), row, progressByUrl[url]) } }.toMap(LinkedHashMap())
            progressByUrl.forEach { (url, fraction) ->
                if (url !in rows) rows[url] = unread(ChapterKey(key, url), fraction)
            }
            return rows
        }

        /** The chapters of a book the reader opened, the last first. None were recorded in incognito. */
        private fun opened(key: NovelKey): List<String> = openings(key).map { it.first }

        /** [opened], each with when it was opened last. */
        private fun openings(key: NovelKey): List<Pair<String, Long>> = sql.query(
            "SELECT chapter_url, opened_at FROM opened_history WHERE source_id = ? AND novel_url = ? ORDER BY opened_at DESC, id DESC",
            listOf(key.sourceId, key.url),
        ) { it.text(0)!! to it.long(1)!! }

        private fun latestOpenedAt(key: NovelKey): Long = sql.query(
            "SELECT COALESCE(MAX(opened_at), 0) FROM opened_history WHERE source_id = ? AND novel_url = ?",
            listOf(key.sourceId, key.url),
        ) { it.long(0)!! }.single()

        private fun writeReadState(key: ChapterKey, read: Boolean, firstReadAt: Long?) {
            writeReadState(sql, key, read, firstReadAt)
            written = true
        }

        private fun writeChapterProgress(key: ChapterKey, fraction: Double) {
            if (key == open()) {
                sql.execute("INSERT OR IGNORE INTO sync_held_places VALUES (?, ?, ?)", listOf(key.novel.sourceId, key.novel.url, key.url))
                return
            }
            writeChapterProgress(sql, key, fraction)
            // It can have taken the place of a private one.
            privatePlaces.remove(key.novel)?.let { if (key.url !in it) privatePlaces[key.novel] = it }
            written = true
        }

        /** Whether the user asked for [key] to be read or unread, and when, or null. Future-clock requests are forgotten. */
        private fun request(key: ChapterKey): Pair<Boolean, Long>? = sql.query(
            "SELECT read, at FROM sync_read_requests WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(key.novel.sourceId, key.novel.url, key.url),
        ) { (it.long(0) != 0L) to it.long(1)!! }.firstOrNull()?.takeIf { (_, at) ->
            val ago = clock.wallMillis() - at
            if (ago < -SAME_MOMENT) forgetRequest(key)
            ago in -SAME_MOMENT until PlaceRule.KEEP_MILLIS
        }

        private fun forgetRequest(key: ChapterKey) = sql.execute(
            "DELETE FROM sync_read_requests WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(key.novel.sourceId, key.novel.url, key.url),
        )

        /** The service took the chapter's record back: what was asked before that counts no longer. */
        fun forgetRequest(record: SyncRecord.ChapterState) {
            libraryRow(record.novelId)?.let { forgetRequest(ChapterKey(it, record.chapterUrl)) }
        }

        // The chapter clock may be a scroll. Only the service knows the clock of the opposing mark.
        private fun commandStands(key: ChapterKey, record: SyncRecord.ChapterState): Boolean {
            val (read, at) = request(key) ?: return false
            if (read == record.read) return false
            sql.execute("$NOTE VALUES ('$CHAPTER', '$ASKED', ?, ?, ?, ?, NULL)", listOf(at, key.novel.sourceId, key.novel.url, key.url))
            return true
        }

        // ---- What sync knows ----

        // During collection only single edits change. Index a pending list once per book in this
        // pass. Settlement, pull and replay must see the live outbox after each engine change.
        private val pendingLists = HashMap<String, Map<String, List<QueuedEdit>>>()

        private suspend fun waitingMarks(novelId: String, chapterId: String, weighing: Boolean): List<QueuedEdit> {
            if (weighing) pendingLists[novelId]?.let { return it[chapterId].orEmpty() }
            val index = HashMap<String, MutableList<QueuedEdit>>()
            for (entry in sync.queuedChapterMarks(novelId)) {
                if (entry.position == sync.settlingOutboxPosition() || entry.rejection != null) continue
                val list = entry.edit as SyncEdit.PutChapterMarks
                for (mark in list.chapters) {
                    val id = SyncIds.chapterId(novelId, mark.chapterUrl)
                    if (weighing || id == chapterId) {
                        index.getOrPut(id) { ArrayList() }.add(entry.copy(edit = list.asSingle(mark)))
                        if (!weighing) break
                    }
                }
            }
            if (weighing) pendingLists[novelId] = index
            return index[chapterId].orEmpty()
        }

        /**
         * The edits queued for a record: first those that wait for the service's answer, then those
         * it refused. A refused edit has its answer. With [weighing], the row is being compared with
         * sync, and what it says now takes the place of the refused edits: they leave the queue.
         */
        private suspend fun queued(ref: RecordRef, weighing: Boolean = false, novelId: String? = null): Pair<List<SyncEdit>, List<SyncEdit>> {
            val (refused, waiting) = sync.queuedFor(ref, 0).partition { it.rejection != null }
            if (weighing && refused.isNotEmpty()) sync.dequeue(refused.map { it.position })
            val marks = if (novelId == null) emptyList() else waitingMarks(novelId, ref.id, weighing)
            return (waiting + marks).sortedBy { it.position }.map { it.edit } to refused.map { it.edit }
        }

        private suspend fun waiting(ref: RecordRef, weighing: Boolean = false): List<SyncEdit> = queued(ref, weighing).first

        private suspend fun known(novelId: String, weighing: Boolean = false, retain: Boolean = false): KnownNovel {
            val known = KnownNovel(records.novel(novelId))
            val (refused, waiting) = sync.queuedFor(RecordRef(RecordKind.NOVEL, novelId), 0).partition { it.rejection != null }
            if (weighing && !retain && refused.isNotEmpty()) sync.dequeue(refused.map { it.position })
            for (entry in refused) {
                val edit = entry.edit as? SyncEdit.PutNovel ?: continue
                if (edit.category != null && categoryRowOf((edit.category as? Choice.Set)?.value)?.let(::categoryRow)?.hidden == true) {
                    known.waiting += IN_CATEGORY
                }
                if (edit.rating != null && (retain || !known.inLibrary)) known.waiting += RATING
                if (edit.overrides != null && (retain || !known.inLibrary)) known.waiting += OVERRIDES
                if (edit.membership?.inLibrary == true && known.revision == 0L) known.waiting += MEMBERSHIP
                if (weighing && !retain) {
                    if (edit.membership != null) known.refused += MEMBERSHIP
                    if (edit.category != null) {
                        known.refused += IN_CATEGORY
                        known.refusedMove = entry
                    }
                    if (edit.rating != null) known.refused += RATING
                    if (edit.overrides != null) known.refused += OVERRIDES
                }
            }
            for (entry in waiting) {
                val edit = entry.edit as? SyncEdit.PutNovel ?: continue
                edit.membership?.let { known.inLibrary = it.inLibrary; known.waiting += MEMBERSHIP }
                edit.snapshot?.let { known.snapshot = it }
                edit.category?.let { known.category = (it as? Choice.Set)?.value; known.waiting += IN_CATEGORY }
                edit.rating?.let { known.rating = (it as? Choice.Set)?.value; known.waiting += RATING }
                edit.overrides?.let { known.overrides = it; known.waiting += OVERRIDES }
            }
            return known
        }

        /** Null when neither the service nor the queue has the category, or the queue deletes it. */
        private suspend fun knownCategory(id: String): KnownCategory? {
            var known = records.category(id)?.let { KnownCategory(it.name, it.order, it.hidden) }
            for (edit in waiting(RecordRef(RecordKind.CATEGORY, id), weighing = true)) {
                known = when (edit) {
                    is SyncEdit.PutCategory ->
                        KnownCategory(edit.name ?: known?.name, edit.order ?: known?.order, edit.hidden ?: known?.hidden)
                    is SyncEdit.DeleteCategory -> null
                    else -> known
                }
            }
            return known
        }

        /**
         * Gives each listed chapter of the library that lacks local read state or progress what sync holds
         * for it, and applies a held resume where local reading is absent or older, as [show] would have
         * when its record came. A record that came before the chapter was listed here found no chapter to
         * show, and a list stored by an older version, or by a library update, is weighed only with the
         * note it left. What a queued edit says wins, as in [chapterChanged].
         */
        suspend fun reconcile() {
            sql.query("SELECT source_id, novel_url FROM books WHERE favorite = 1 AND ${synced()}") { NovelKey(it.long(0)!!, it.text(1)!!) }
                .filter { synced(it) && it !in entering && !returning(sql, it) }
                .forEach { key ->
                    val novelId = syncNovelId(key)!!
                    val list = chapterList(key)
                    if (list.isEmpty()) return@forEach
                    val held = sql.query(
                        "SELECT chapterUrl, (read != 0 OR firstReadAt IS NOT NULL), (progress IS NOT NULL) " +
                            "FROM sync_chapter_states WHERE novelId = ? AND (read != 0 OR firstReadAt IS NOT NULL OR progress IS NOT NULL)",
                        listOf(novelId),
                    ) { Triple(it.text(0)!!, it.long(1) != 0L, it.long(2) != 0L) }
                    if (held.isNotEmpty()) {
                        val here = chapterRows(key)
                        for ((url, hasRead, hasProgress) in held) {
                            val chapter = ChapterKey(key, url)
                            if (url !in list || chapter in noted) continue
                            if (records.chapterState(SyncIds.chapterId(novelId, url))?.let(exchange(sql, key)::accepts) != true) continue
                            val row = here[url] ?: unread(chapter)
                            if ((hasRead && row.isUnread) || (hasProgress && row.progress == null)) {
                                chapterChanged(novelId, row, emptySet(), clock.wallMillis())
                            }
                        }
                    }
                    if (key !in notedResumes) {
                        resumeOf(key, novelId)?.let { applyHeldResume(key, it, list, onlyIfUnsetOrNewer = true) }
                    }
                }
        }

        // ---- From the app to sync ----

        private fun installedSourceName(sourceId: Long): String? =
            if (sourceId == ANDROID_LOCAL_SOURCE_ID) null
            else SyncLimits.text(sourceName(sourceId)?.trim())?.trimEnd()?.takeIf { it.isNotEmpty() }

        // A later local choice can already match the account, so no outgoing edit would
        // supersede the opposite refused membership on retry. Keep independent fields.
        private suspend fun cancelSupersededMembership(id: String, inLibrary: Boolean) {
            for (entry in sync.queuedFor(RecordRef(RecordKind.NOVEL, id), 0)) {
                if (entry.rejection == null || entry.batch != null) continue
                val edit = entry.edit as? SyncEdit.PutNovel ?: continue
                val membership = edit.membership ?: continue
                if (membership.inLibrary == inLibrary) continue
                if (edit.category == null && edit.rating == null && edit.overrides == null) {
                    sync.dequeue(listOf(entry.position))
                } else {
                    sync.replace(entry.copy(edit = edit.copy(membership = null, snapshot = null)))
                }
            }
        }

        /** [fields] can say the book left: its row is gone, or no longer in the library. */
        suspend fun novelChanged(key: NovelKey, fields: Set<String>, at: Long, times: Map<String, Long>) {
            if (!synced(key)) return
            val id = syncNovelId(key)!!
            val row = novelRow(key)
            val record = records.novel(id)
            if (MEMBERSHIP in fields || LEFT in fields) cancelSupersededMembership(id, row?.inLibrary == true)
            val known = known(id, weighing = true, retain = record != null && (row?.inLibrary != true || returning(sql, key)))
            val nothing = SyncEdit.PutNovel(id, ImportedBookIdentity.wireSource(key)!!, key.url)
            // What the user changed here, and what the service refused: both are asked about.
            val asked = fields + known.refused
            if (row == null) {
                if (known.inLibrary) {
                    queue(nothing.copy(membership = Membership(false, known.revision)), at)
                }
                return
            }
            val last = if (ENTERED in fields || MEMBERSHIP in fields && row.inLibrary) LastKnown.book(sql, id) else null
            if (!row.inLibrary && !known.inLibrary && record == null && last == null) return
            val hidden = row.category?.let(::categoryRow)?.hidden == true
            // An actual re-add has only a membership choice. Its other retained columns are
            // snapshots of the old library, unlike independent values at first sign-in.
            val returning = returning(sql, key)
            val entering = row.inLibrary && !returning && (MEMBERSHIP in fields || ENTERED in fields)
            if (entering) entered += key
            // What the account has of it under old numbers was no reading of a book in the library until now.
            if ((MEMBERSHIP in fields || ENTERED in fields) && sources.hasMoved(key)) numbersToRead(sql, key)
            // Signed in again: what the account had at the sign-out. What is still so was not set here since, and is not
            // said: the account's own, which another device may have changed, is shown when it arrives.
            val categoryNow = row.category?.let(::categoryIdOf)
            val differs = if (last == null) emptySet() else setOfNotNull(
                IN_CATEGORY.takeIf { categoryNow != last.category || (row.category != null && categoryNow == null) },
                RATING.takeIf { row.rating != last.rating },
                OVERRIDES.takeIf { row.overrides != last.overrides },
            )
            // The user set it here: it changed, or the novel comes in with a value of its own.
            fun mine(field: String, unset: Boolean) = when {
                field in asked -> true
                last == null -> entering && !unset
                // Cached rows do not follow the account's rating or overrides. Only a book
                // removed while signed out can offer those changes when it comes back.
                !row.inLibrary && field != IN_CATEGORY -> last.removal == 0L && field in differs
                !row.inLibrary && !hidden -> false
                else -> field in differs
            }
            // Until the account's record is here, there is nothing to take from it, and what was unset here differs too.
            val unseen = last != null && records.novel(id) == null
            val takes = entering && !unseen
            var edit = nothing
            val installedSource = installedSourceName(key.sourceId)
            val sentCover = row.cover.takeUnless { key.sourceId == ANDROID_LOCAL_SOURCE_ID }
            // In the library here and not on the service: said with whatever else there is to say.
            if (row.inLibrary && !known.inLibrary) {
                edit = edit.copy(
                    // Put back while signed out, after a removal the account was known to have: that one does not count against it.
                    membership = Membership(true, if (unseen) last!!.removal else known.revision),
                    // An imported book's cover is kept in the book here: another device has its own from the file.
                    // Never overwrite a non-empty source name that sync already knows.
                    snapshot = NovelSnapshot(row.title, row.author, sentCover, known.sourceName ?: installedSource),
                )
            }
            val where = listOf(key.sourceId, key.url)
            val category = categoryRowOf(known.category)
            if (row.category != category || (unseen && IN_CATEGORY in differs)) {
                if (mine(IN_CATEGORY, row.category == null)) {
                    edit = edit.copy(category = row.category?.let { Choice.Set(categoryId(it, at)) } ?: Choice.Clear)
                } else if (takes) {
                    sql.execute("UPDATE books SET category_id = ? WHERE source_id = ? AND novel_url = ?", listOf(category) + where)
                    written = true
                }
            }
            if (row.rating != known.rating || (unseen && RATING in differs)) {
                if (mine(RATING, row.rating == null)) {
                    edit = edit.copy(rating = row.rating?.let { Choice.Set(it) } ?: Choice.Clear)
                } else if (takes) {
                    sql.execute("UPDATE books SET user_rating = ? WHERE source_id = ? AND novel_url = ?", listOf(known.rating?.toLong()) + where)
                    written = true
                }
            }
            if (row.overrides != known.overrides || (unseen && OVERRIDES in differs)) {
                if (mine(OVERRIDES, row.overrides == SyncOverrides())) {
                    edit = edit.copy(overrides = row.overrides)
                } else if (takes) {
                    sql.execute(
                        "UPDATE books SET override_title = ?, override_author = ? WHERE source_id = ? AND novel_url = ?",
                        listOf(known.overrides.title, known.overrides.author) + where,
                    )
                    written = true
                }
            }
            val now = clock.wallMillis()
            val moveTime = times[IN_CATEGORY]
            // A rating or title change can reweigh a refused open move. Retry the unchanged choice
            // at its original stamp, including its counter, before dating the new fields.
            val retry = known.refusedMove
            if (!hidden && moveTime == null && retry != null && edit.category != null &&
                edit.category == (retry.edit as SyncEdit.PutNovel).category) {
                if (sync.queueAt(nothing.copy(category = edit.category), retry.hlc, now) != null) queued++
                edit = edit.copy(category = null)
            }
            val undated = !hidden && (moveTime == null || moveTime > latestKnown())
            val open = edit.category?.takeIf { undated }
            if (open != null) edit = edit.copy(category = null)
            if (!row.inLibrary) {
                // Preserve every choice before the membership edit, even between two removals.
                val categoryAt = (moveTime ?: at).coerceAtMost(now)
                val ratingAt = times[RATING] ?: at
                val overridesAt = times[OVERRIDES] ?: at
                for (time in sortedSetOf(categoryAt, ratingAt, overridesAt)) {
                    val choice = nothing.copy(category = edit.category.takeIf { time == categoryAt },
                        rating = edit.rating.takeIf { time == ratingAt }, overrides = edit.overrides.takeIf { time == overridesAt })
                    if (choice == nothing) continue
                    val stamp = checkNotNull(stampOrUnknown(time))
                    val state = checkNotNull(sync.state())
                    val ordered = Hlc.stamp(stamp.wallMillis, stamp.deviceId,
                        state.lastQueued?.takeIf { it.wallMillis == stamp.wallMillis },
                        state.floor?.takeIf { it.wallMillis == stamp.wallMillis })
                    sync.queueAt(choice, ordered, now)
                    queued++
                }
                if (open != null) queueOpen(nothing.copy(category = open), last)
                if ((MEMBERSHIP in asked || LEFT in fields) && known.inLibrary) {
                    queue(nothing.copy(membership = Membership(false, known.revision)), minOf(times[MEMBERSHIP] ?: at, now))
                }
                return
            }
            if (edit != nothing) {
                // Fill in a missing source name when another edit is already going out, without
                // re-uploading untouched novels or overwriting a name sync already knows.
                if (edit.snapshot == null && known.sourceName == null && installedSource != null) {
                    edit = edit.copy(
                        snapshot = NovelSnapshot(
                            title = row.title,
                            author = row.author ?: known.snapshot?.author,
                            coverUrl = sentCover ?: known.snapshot?.coverUrl,
                            sourceName = installedSource,
                        ),
                    )
                }
                queue(edit, minOf(at, now))
            }
            if (open != null) queueOpen(nothing.copy(category = open), last)
            // A book that comes in, or back with Undo, follows the account's place at the next complete pull, unless it said otherwise.
            // Persist in Pending as well so an auxiliary mirror collecting before the pull does not lose it.
            if (entering || returning) {
                pulledResumes += id
                Pending.add(sql, id)
            }
            if (entering) {
                if (settled()) resume(id, key, null, at, signIn = SignIns.has(sql, key.sourceId, key.url)) else if (opened(key).isNotEmpty()) later(RESUME, key, null)
            }
            val relisted = CHAPTERS in fields || LISTED in fields
            if (returning) {
                if (settled()) project(key, repair = false)
                return
            }
            if (entering || relisted) {
                weighChapters(key, id, entering, relisted && !entering, at)
                if (key !in notedResumes) {
                    val list = chapterList(key)
                    if (list.isNotEmpty()) {
                        resumeOf(key, id)?.let {
                            applyHeldResume(key, it, list, onlyIfUnsetOrNewer = !entering, onlyIfUnset = entering)
                        }
                    }
                }
            }
        }

        private suspend fun queueOpen(edit: SyncEdit.PutNovel, saved: LastKnown.Book?) {
            val state = checkNotNull(sync.state())
            val since = saved?.let { LastKnown.signedOutAt(sql, state.account) }
            sync.queueAt(edit, Hlc(since ?: UNKNOWN_TIME, 0, state.deviceId), clock.wallMillis()) ?: return
            queued++
        }

        suspend fun finishCategories() {
            for (id in BookChoices.held(sql)) records.novel(id)?.let { show(it, complete = true) }
            BookChoices.clearPending(sql)
        }

        /**
         * Applies a stored [SyncRecord.Resume] to [key] when its chapter is listed and no local
         * `PutResume` edit is queued. With [onlyIfUnset], only fills a missing local resume; with
         * [onlyIfUnsetOrNewer], fills a missing local resume or replaces an older one.
         */
        private suspend fun applyHeldResume(
            key: NovelKey,
            record: SyncRecord.Resume,
            list: Map<String, Label>,
            onlyIfUnsetOrNewer: Boolean = false,
            onlyIfUnset: Boolean = false,
        ) {
            if (!exchange(sql, key).accepts(record) || waiting(record.ref).any { it is SyncEdit.PutResume }) return
            val url = resolveChapterUrl(sql, record.novelId, key, record.chapterId, list.keys, exchange(sql, key)) ?: return
            val state = currentResumeState(sql, key) ?: return
            SyncedHistory.project(sql, key, url, record, exchange(sql, key))
            if (onlyIfUnset && state.resumeUrl != null) return
            val isOwn = record.hlc.deviceId == sync.state()?.deviceId
            val localAt = maxOf(state.resumeOpenedAt ?: state.lastReadAt, latestOpenedAt(key))
            if (!isOwn && state.resumeUrl != null && !state.adopted && latestOpenedAt(key) > sql.deviceTime(record.hlc.wallMillis)) return
            if (isOwn && state.resumeUrl != null && sql.deviceTime(record.hlc.wallMillis) <= localAt) return
            if (onlyIfUnsetOrNewer && state.resumeUrl != null &&
                (state.serviceAt?.let { record.hlc.wallMillis <= it } ?: (sql.deviceTime(record.hlc.wallMillis) <= localAt))) return
            if (writeResumeChapter(sql, key, url, sql.deviceTime(record.hlc.wallMillis), serviceAt = record.hlc.wallMillis, adopted = state.adopted)) written = true
        }

        /**
         * Compares the chapters of a book with sync. A book that enters the library sends what is
         * read or in progress here and takes the rest; after its chapter list changed, a chapter with
         * no read state or progress here takes what sync knows. Only chapters that have state on either
         * side can differ. A chapter with a note of its own has its turn, at the time of its own change.
         *
         * With [relisted], the source may have renamed a chapter: one read or in progress here whose
         * label differs from the one sync has sends its label.
         */
        private suspend fun weighChapters(key: NovelKey, novelId: String, entering: Boolean, relisted: Boolean, at: Long) {
            val list = chapterList(key)
            val here = chapterRows(key)
            val synced = sql.query(
                "SELECT chapterUrl, chapterTitle, chapterNumber, progress FROM sync_chapter_states WHERE novelId = ?", listOf(novelId),
            ) { Triple(it.text(0)!!, Label(it.text(1), it.double(2)), normalizeProgressFraction(it.double(3))) }
            val urls = LinkedHashSet<String>()
            if (entering) urls += here.keys
            urls += synced.filter { (url, _, progress) ->
                entering || here[url]?.isUnread != false || (progress != null && here[url]?.progress == null)
            }.map { it.first }
            val renamed = if (!relisted) emptySet() else synced.filter { (url, label, _) ->
                here[url]?.let { (it.read || it.firstReadAt != null || (it.progress ?: 0.0) > 0.0) && !it.label.isEmpty && it.label != label } == true
            }.mapTo(HashSet()) { it.first }
            urls += renamed
            for (url in urls) {
                val chapter = ChapterKey(key, url)
                if (url !in list || chapter in noted && !entering) continue
                val field = if (url in renamed) LABEL else if (entering) ENTERED else NEW
                if (later != null) {
                    later += Triple(chapter, at, field)
                    continue
                }
                if (entering) {
                    sayBefore(novelId, chapter, noted[chapter].orEmpty())
                    continue
                }
                chapterChanged(novelId, here[url] ?: unread(chapter), if (url in renamed) setOf(LABEL) else emptySet(), at)
            }
        }

        suspend fun categoryChanged(localId: Long, at: Long) {
            val row = categoryRow(localId)
            val id = categoryIdOf(localId)
            if (row == null) {
                id ?: return
                sql.execute("DELETE FROM sync_category_rows WHERE local_id = ?", listOf(localId))
                if (knownCategory(id) != null) queue(SyncEdit.DeleteCategory(id), at)
                return
            }
            if (id == null) {
                create(row, at)
                return
            }
            // After a sign-out from this account only what differs from what it had is said: it can have another name there since.
            val known = knownCategory(id) ?: LastKnown.categories(sql)[id]?.let { KnownCategory(it.name, it.order, it.hidden) }
            val nothing = SyncEdit.PutCategory(id)
            val edit = nothing.copy(
                name = row.name.takeIf { it != known?.name },
                order = row.order.takeIf { it != known?.order },
                hidden = row.hidden.takeIf { it != known?.hidden },
            )
            if (edit != nothing) queue(edit, at)
        }

        /** The sync id of a category row. A category sync has not heard of is queued first. */
        private suspend fun categoryId(localId: Long, at: Long): String =
            categoryIdOf(localId) ?: create(checkNotNull(categoryRow(localId)), at)

        private suspend fun create(row: CategoryRow, at: Long): String {
            val id = SyncIds.newCategoryId(random)
            sql.execute("INSERT INTO sync_category_rows (local_id, id) VALUES (?, ?)", listOf(row.localId, id))
            queue(SyncEdit.PutCategory(id, row.name, row.order, row.hidden), at)
            return id
        }

        suspend fun chapterChanged(
            key: ChapterKey, fields: Set<String>, at: Long, markedAt: Long? = null, placedAt: Long? = null, placedId: Long = 0L,
        ) {
            if (!synced(key.novel)) return
            if (novelRow(key.novel)?.inLibrary != true || key.url !in chapterList(key.novel)) return
            // What the reader did since the chapter came to its address is later than what it came with.
            if (NEW in fields && (markedAt != null || placedAt != null) && sources.decision(key.novel, key.url) != null) {
                sources.decided(key.novel, key.url, SourceChapters.Decision(markedAt?.let { stampOf(it) }, placedAt?.let { stampOf(it) }, key.url))
            } else if (NEW !in fields && hasLastingAddress(key.url)) {
                sources.settledAt(key.novel, key.url)
            }
            val novelId = syncNovelId(key.novel)!!
            // A place from before the book was taken out, not collected until it came back, has the time it had then.
            val before = if (PROGRESS in fields) placesBefore(key, chapterProgress(key)).filter { placedId <= it.note } else emptyList()
            // Moved in since: also where that ends at the same place, it is a new one.
            if (PROGRESS in fields) {
                if (before.isEmpty()) forgetPlacesBefore(key)
                forgetPlacesUnsent(key, placedId)
            }
            if (before.isNotEmpty() && ENTERED !in fields && NEW !in fields) {
                val since = fields - PROGRESS - BACKFILL
                sayBefore(novelId, key, since)
                if (since.isNotEmpty()) chapterChanged(novelId, chapterRow(key), since, at, markedAt, exact = key.novel in entered)
                return
            }
            if (ENTERED in fields) {
                // That it came to another address since is no news of it either.
                val since = (fields - ENTERED - BACKFILL - NEW).let { if (before.isEmpty()) it else it - PROGRESS }
                sayBefore(novelId, key, since)
                if (since.isNotEmpty()) chapterChanged(novelId, chapterRow(key), since, at, markedAt, placedAt, exact = true)
                return
            }
            // Something read here that the account does not have, as an earlier version left it, goes with its own time too.
            if (BACKFILL in fields && settled() && records.chapterState(SyncIds.chapterId(novelId, key.url)) == null &&
                waiting(RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, key.url))).isEmpty()) {
                sayBefore(novelId, key, fields - BACKFILL)
            }
            chapterChanged(novelId, chapterRow(key), fields, at, markedAt, placedAt, exact = key.novel in entered)
        }

        private val openedAt = HashMap<NovelKey, Map<String, Long>>()

        /** When the chapter at [key] was opened last, or null when nobody knows. */
        private fun openedAt(key: ChapterKey): Long? = openedAt.getOrPut(key.novel) { openings(key.novel).toMap() }[key.url]?.takeIf { it <= latestKnown() }

        /** A time after this was noted while the clock ran ahead: nobody knows when that was. */
        private fun latestKnown(): Long = clock.wallMillis() + Hlc.MAX_AHEAD_MILLIS

        /** The first read of a chapter, as sync takes it. One dated ahead of the clock is not known: cut to now, it would be made up. */
        private fun knownFirstRead(row: ChapterRow): Long? = row.firstReadAt?.takeIf { it in EARLIEST_FIRST_READ..latestKnown() }

        private val placesBefore = HashMap<NovelKey, Map<String, List<KeptPlace>>>()

        /** The address here of the chapter that [kept] is a place in. */
        private fun urlOf(key: NovelKey, kept: KeptPlace): String? = urlOf(sources, key, kept)

        private val placesUnsent = HashMap<NovelKey, Map<String, List<KeptPlace>>>()

        /** The [place] in the chapter at [key] as it was when this computer signed out, or none when it had gone to the account or changed since. */
        private fun placesUnsent(key: ChapterKey, place: Double?): List<KeptPlace> = placesUnsent.getOrPut(key.novel) {
            UnsentPlaces.of(sql, key.novel).mapNotNull { kept -> urlOf(key.novel, kept)?.let { it to kept } }.groupBy({ it.first }, { it.second })
        }[key.url].orEmpty().filter { place != null && samePlace(it.fraction, place) }

        /** The reader moved in the chapter, as the note [placedId] says. */
        private fun forgetPlacesUnsent(key: ChapterKey, placedId: Long) {
            placesUnsent(key, null)
            val all = placesUnsent.getValue(key.novel)
            val gone = all[key.url]?.filter { it.note < placedId }?.ifEmpty { null } ?: return
            UnsentPlaces.forget(sql, key.novel, gone.mapTo(HashSet()) { it.url })
            placesUnsent[key.novel] = all + (key.url to all.getValue(key.url) - gone.toSet())
        }

        private fun forgetPlacesBefore(key: ChapterKey) {
            placesBefore(key, null)
            val all = placesBefore.getValue(key.novel)
            val gone = all[key.url] ?: return
            RetainedPlaces.forget(sql, key.novel, gone.mapTo(HashSet()) { it.url })
            placesBefore[key.novel] = all - key.url
        }

        /** Whether something shows that the chapter of [row], which is unread, was marked so. One that was only opened has a state too: it says nothing. */
        private fun isMarkedUnread(row: ChapterRow): Boolean = row.firstReadAt != null || sql.query(
            "SELECT 1 FROM reading_states WHERE source_id = ? AND novel_url = ? AND chapter_url = ? AND json_extract(state, '$.value.status') = 'UNREAD'",
            listOf(row.key.novel.sourceId, row.key.novel.url, row.key.url),
        ) { true }.isNotEmpty()

        /**
         * When the reader was last at the [place] in the chapter at [key]: as it was opened last. In a book that was taken out
         * of the library and came back, a place that is as it was then is from before that, however often it was opened since.
         * So is one that had not gone at a sign-out. Either has the time the reader came to it, if that is known.
         */
        private fun placedAt(key: ChapterKey, place: Double?): Long? {
            val before = placesBefore(key, place) + placesUnsent(key, place)
            return if (before.isEmpty()) openedAt(key) else before.minOf { movedAt(it) ?: it.openedAt ?: 0L }.takeIf { it in 1..latestKnown() }
        }

        private fun movedAt(kept: KeptPlace): Long? = kept.movedAt?.takeIf { it in 1..latestKnown() }

        /** The [place] in the chapter at [key] as it was when its book was last taken out of the library, or none when it changed since. */
        private fun placesBefore(key: ChapterKey, place: Double?): List<KeptPlace> = allBefore(key).filter { place != null && samePlace(it.fraction, place) }

        private fun allBefore(key: ChapterKey): List<KeptPlace> =
            placesBefore.getOrPut(key.novel) {
                RetainedPlaces.of(sql, key.novel).mapNotNull { kept ->
                    urlOf(key.novel, kept)?.let { it to kept }
                }.groupBy({ it.first }, { it.second })
            }[key.url].orEmpty()

        /** Whether the reader moved to the [place] after the book was taken out, and the account still has the one from then, [there]. */
        private fun movedOutside(key: ChapterKey, place: Double?, there: Double): Boolean = allBefore(key).let { before ->
            place != null && before.none { samePlace(it.fraction, place) } && before.any { samePlace(it.fraction, there) }
        }

        /** A stamp at this computer's wall time [at]. Without one what it stamps only fills gaps: every real time beats it. */
        private suspend fun stampOrUnknown(at: Long?): Hlc? = sync.state()?.let { state ->
            val unknown = Hlc(UNKNOWN_TIME, 0, state.deviceId)
            if (at == null) unknown else checkNotNull(stampOf(minOf(at, clock.wallMillis()))).let { if (it > unknown) it else unknown }
        }

        private val lastKnown = HashMap<String, Map<String, SyncRecord.ChapterState>>()

        /**
         * What the account was known to have of the book when this computer signed out of it, by the address of each chapter
         * here. Under no address: what it had of any other chapter.
         */
        private fun lastKnown(key: NovelKey, novelId: String): Map<String, SyncRecord.ChapterState> = lastKnown.getOrPut(novelId) {
            val all = LastKnown.chapters(sql, novelId) ?: return@getOrPut emptyMap()
            val named = byChapter(key, all)
            val known = named.mapValues { (_, all) ->
                val last = all.maxBy { it.hlc }
                last.copy(read = lastMark(sql, all)?.read ?: last.read, progress = lastPlace(sql, all)?.first?.progress ?: last.progress)
            }
            // Of any other chapter it knew nothing, unless one of its records names none here: nobody can say which that is.
            if (named.values.sumOf { it.size } < all.size) known else known + ("" to LastKnown.nothing(novelId))
        }

        private val unsentMarks = HashMap<String, Map<String, SyncRecord.ChapterState>>()

        /** The marks of the book that had not gone when this computer signed out, by the address of each chapter here. */
        private fun unsentMarks(key: NovelKey, novelId: String): Map<String, SyncRecord.ChapterState> = unsentMarks.getOrPut(novelId) {
            byChapter(key, LastKnown.unsent(sql, novelId)).mapValues { (_, all) -> all.maxBy { it.hlc } }
        }

        private fun byChapter(key: NovelKey, all: List<SyncRecord.ChapterState>): Map<String, List<SyncRecord.ChapterState>> = all.mapNotNull { record ->
            val url = if (sources.isEarlier(key, record.chapterUrl)) sources.chapterOf(key, record) else record.chapterUrl
            url?.takeUnless { isOfAnother(key, it, record.chapterTitle, record.hlc) }?.let { it to record }
        }.groupBy({ it.first }, { it.second })

        /**
         * Says what was read of the chapter at [key] before its book came into sync, at a sign-in among others, with the time
         * it was really done, as after a long time offline: the service keeps the newest. What has no known time only fills
         * gaps ([UNKNOWN_TIME]). [since] names what was noted of the chapter after that: it goes with its own note.
         *
         * - A place has the time of the chapter's last opening; the end of a finished chapter, that of its first finish.
         *   A place of 0 is one only against another that the account had at the sign-out, in a chapter opened since: any
         *   other chapter at its start may only have been opened, or never been read here.
         *   In a book that comes back, a place moved outside the library is later than the one the account had then.
         * - "Finished" has the time of the first finish. "Unread" has none, and is not said.
         * - After a sign-out from this same account only what differs from what it was known to have is said. It changed after
         *   the sign-out, so its time is not before that, and "unread" is said too, if the reader marked it: a chapter without
         *   a row of its own may only have come back with its book. What had not gone by then has its own time, and is what a
         *   later mark is told by. Of a chapter that is not certain here it is queued too, to be held: after this sign-in
         *   nobody knows any more what differs, or since when.
         */
        private suspend fun sayBefore(novelId: String, key: ChapterKey, since: Set<String>) {
            val url = key.url
            val book = key.novel
            if (SyncLimits.url(url) == null || !ImportedBookIdentity.syncsChapter(book, url) || sources.isDoubted(book, url)) return
            val guard = exchange(sql, book)
            val state = sync.state() ?: return
            val signedOutAt = LastKnown.signedOutAt(sql, state.account)
            val unsure = !guard.allows(url)
            if (unsure && (signedOutAt == null || !guard.waits(url))) return
            val id = SyncIds.chapterId(novelId, url)
            val row = chapterRow(key)
            val offered = records.chapterState(id)
            val record = offered?.takeIf(guard::accepts)
            if (offered != null && record == null && !unsure) return
            if (isOfAnother(book, url, record?.chapterTitle, record?.hlc)) return chapterChanged(novelId, row, emptySet(), clock.wallMillis())
            // A pull that stopped halfway can be hiding what the account says of this chapter.
            if (record == null && state.scanDirty) return later(CHAPTER, book, url)
            val (queued, _) = queued(RecordRef(RecordKind.CHAPTER_STATE, id), weighing = true, novelId = novelId)
            val waiting = queued.filterIsInstance<SyncEdit.PutChapterState>()
            val markSince = READ in since || ASKED in since || RESTART in since || waiting.any { it.read != null }
            val place = row.progress
            val placedAt = placedAt(key, place)
            val opened = stampOrUnknown(placedAt)
            // A place that waits in the queue from before this one, which was not collected before its book left, or was made outside.
            val queuedPlace = records.queuedChapters(novelId, setOf(url)).filter { it.first.progress != null }.maxByOrNull { it.second }
                ?.takeIf { (edit, _) -> !samePlace(edit.progress!!.fraction, place) }
            val changedOutside = place != null && allBefore(key).let { all -> all.isNotEmpty() && all.none { samePlace(it.fraction, place) } }
            val outrun = queuedPlace != null &&
                (changedOutside || placesBefore(key, place).any { movedAt(it) != null } && opened!! > queuedPlace.second)
            val afterQueued = queuedPlace?.second?.after(state.deviceId)?.takeIf { outrun }
            val placeSince = PROGRESS in since || !outrun && waiting.any { it.progress != null }
            val settled = settled()
            // Once all the account has is here, what it was known to have and has no more counts for nothing.
            val last = if (signedOutAt == null || settled && offered == null) null else lastKnown(book, novelId).let { it[url] ?: it[""]?.copy(chapterUrl = url) }
            val decision = sources.decision(book, url)
            val finishedAt = knownFirstRead(row)
            val finished = stampOrUnknown(finishedAt)
            val unsent = unsentMarks(book, novelId)[url]
            val signedOut = signedOutAt?.let { Hlc(it, 0, state.deviceId) }

            val mark = when {
                markSince || record?.read == row.read -> null
                unsent != null && unsent.read == row.read -> unsent.hlc
                unsent == null && last?.read == row.read -> null
                // It was marked the other way after the sign-out, also when the account never heard of the mark in between.
                unsent != null || last != null ->
                    if (row.read || isMarkedUnread(row)) listOfNotNull(unsent?.hlc, signedOut, finished.takeIf { row.read }).max() else null
                row.read -> Hlc.newest(finished, decision?.mark)
                else -> decision?.mark
            }
            val unsentPlace = placesUnsent(key, place).isNotEmpty()
            val reopened = if (unsentPlace) stampOrUnknown(openedAt(key)) else opened
            val backAtStart = place == 0.0 && (last?.progress?.fraction ?: 0.0) > 0.0 && signedOut != null && reopened!! > signedOut
            // The account still has the place from when the book was taken out: the reader moved on from that, whenever they opened the chapter.
            val movedOn = lastPlace(sql, listOfNotNull(record) + saidByNumber(book, novelId, url))
                ?.takeIf { (_, there) -> movedOutside(key, place, there) }?.first?.hlc?.after(state.deviceId)
            // So is it later than the place the reader had then, also when the account never heard of that one.
            val sinceKept = allBefore(key).takeIf { changedOutside }?.mapNotNull(::movedAt)?.maxOrNull()?.let { stampOrUnknown(it) }
            val placed = when {
                placeSince || !outrun && record != null && samePlace(record.progress?.fraction ?: 0.0, place) -> null
                last != null -> when {
                    place == null || samePlace(last.progress?.fraction ?: 0.0, place) -> null
                    place == 0.0 -> opened.takeIf { backAtStart }
                    // Marking it unread set the place too.
                    mark != null && !row.read -> Hlc.newest(mark, opened)
                    unsentPlace -> opened
                    else -> Hlc.newest(signedOut, opened)
                }
                place == null || place <= 0.0 -> decision?.place
                row.read && place >= 1.0 -> listOfNotNull(finished, decision?.place, movedOn, sinceKept, afterQueued).max()
                else -> listOfNotNull(opened, decision?.place, movedOn, sinceKept, afterQueued).max()
            }
            fun own(stamp: Hlc) = if (stamp.deviceId == state.deviceId) stamp else stamp.after(state.deviceId)
            suspend fun say(stamp: Hlc, marks: Boolean, places: Boolean) {
                sync.queueAt(
                    SyncEdit.PutChapterState(
                        id, novelId, url,
                        read = if (marks) ReadIntent(row.read, if (last != null || unsent != null) ReadCause.EXPLICIT else ReadCause.BULK) else null,
                        // The service keeps the earliest, and a place alone must not clear the one here.
                        firstReadAt = finishedAt?.takeIf { marks && row.read || finished!! <= stamp },
                        progress = if (places) ChapterProgress(place ?: 0.0) else null,
                        chapterTitle = row.label.title, chapterNumber = row.label.number,
                    ),
                    own(stamp), clock.wallMillis(),
                )
                this.queued++
            }
            when {
                mark != null && mark == placed -> say(mark, marks = true, places = true)
                mark != null || placed != null -> {
                    mark?.let { say(it, marks = true, places = false) }
                    placed?.let { say(it, marks = false, places = true) }
                }
                // Nothing of the mark is said, as it is the same or nobody knows when it became unread: only when it was finished first.
                finishedAt != null && !markSince && last?.read != true && last?.firstReadAt == null && earliest(finishedAt, record?.firstReadAt) != record?.firstReadAt ->
                    say(finished!!, marks = false, places = false)
            }
            // What arrives of the chapter under another address is weighed against these times.
            if ((mark != null || placed != null) && sources.has(book, url)) {
                fun dated(stamp: Hlc?) = stamp?.takeIf { it.wallMillis > UNKNOWN_TIME }
                sources.decided(book, url, SourceChapters.Decision(dated(mark), dated(placed), url))
            }
            // What the account has and nobody here has said anything against.
            if (record != null && mark == null && !markSince && (row.read != record.read || row.firstReadAt == null && record.firstReadAt != null)) {
                writeReadState(key, record.read, earliest(record.firstReadAt, finishedAt))
            }
            if (row.progress == null || row.progress == 0.0 && placed == null && mark == null && !markSince && !placeSince) {
                record?.progress?.let { if (!samePlace(it.fraction, row.progress)) writeChapterProgress(key, it.fraction) }
            }
            // Should the account have lost it, or lack the name of the chapter, the first complete pull tells.
            val read = row.read || row.firstReadAt != null || (place ?: 0.0) > 0.0
            if (!settled && last != null && read || record != null && record.chapterTitle == null && record.chapterNumber == null && !row.label.isEmpty) {
                later(CHAPTER, book, url)
            }
        }

        private fun samePlace(there: Double, here: Double?): Boolean = kotlin.math.abs((normalizeProgressFraction(there) ?: 0.0) - (here ?: 0.0)) < 1e-6

        /**
         * [fields] names nothing that changed for a chapter that only came into sync, with its book or
         * as a new chapter: one nobody has read here takes what sync knows. It was marked at [markedAt] and the reader
         * was there at [placedAt]: see [queueChapter], also for [exact].
         */
        private suspend fun chapterChanged(
            novelId: String, row: ChapterRow, fields: Set<String>, at: Long, markedAt: Long? = null, placedAt: Long? = null, exact: Boolean = false,
        ) {
            if (SyncLimits.url(row.key.url) == null || !ImportedBookIdentity.syncsChapter(row.key.novel, row.key.url)) return
            val id = SyncIds.chapterId(novelId, row.key.url)
            val bookKey = row.key.novel
            val url = row.key.url
            if (sources.isDoubted(bookKey, url)) return
            val guard = exchange(sql, bookKey)
            val eligibility = guard.decide(url, io.grimoire.reading.Direction.OUT)
            if (eligibility.outcome != io.grimoire.reading.Outcome.ALLOW) {
                // Keep an actual local operation with its own clock, never a synthesized backfill.
                if (eligibility.reason == io.grimoire.reading.Reason.VERIFY) {
                    val intent = if (READ in fields || ASKED in fields || RESTART in fields)
                        ReadIntent(row.read, ReadCause.EXPLICIT) else null
                    val place = row.progress?.takeIf { PROGRESS in fields }?.let(::ChapterProgress)
                    if (intent != null || place != null) {
                        queueChapter(SyncEdit.PutChapterState(id, novelId, url, intent,
                            knownFirstRead(row)?.takeIf { intent?.read == true },
                            place, row.label.title, row.label.number), at, markedAt, placedAt, exact, null)
                        if (intent != null) forgetRequest(row.key)
                    }
                }
                return
            }
            val offered = records.chapterState(id)
            val held = offered?.takeIf(guard::accepts)
            if (offered != null && held == null && (fields.isEmpty() || fields == setOf(LABEL))) return
            // The record of another edition's chapter says nothing about this one. What goes out then says all there is
            // to say, so that no mark or place of that chapter stays under the title of this one.
            val ofAnother = isOfAnother(bookKey, url, held?.chapterTitle, held?.hlc)
            val record = held?.takeUnless { ofAnother }
            var read = record?.read ?: false
            var firstReadAt = record?.firstReadAt
            var fraction = normalizeProgressFraction(record?.progress?.fraction)
            var label = Label(record?.chapterTitle, record?.chapterNumber)
            val (waitingAll, refused) = queued(RecordRef(RecordKind.CHAPTER_STATE, id), weighing = true, novelId = novelId)
            // What waits to be sent of a chapter that was at this address before is not about this one.
            val waiting = waitingAll.filterNot { it is SyncEdit.PutChapterState && isOfAnother(bookKey, url, it.chapterTitle, null) }
            // This chapter came here from another position of the file: what it says counts from when the reader did it.
            val decision = if (NEW in fields) sources.decision(bookKey, url) else null
            val came = decision != null && !ofAnother
            for (edit in waiting) {
                if (edit !is SyncEdit.PutChapterState) continue
                edit.read?.let { read = it.read }
                firstReadAt = earliest(firstReadAt, edit.firstReadAt)
                edit.progress?.let { fraction = normalizeProgressFraction(it.fraction) }
                Label(edit.chapterTitle, edit.chapterNumber).takeUnless { it.isEmpty }?.let { label = it }
            }
            // Mark unread on a directly opened chapter can leave both read and progress unchanged.
            // Send that one explicit command so other devices can compare its stamp to their opens.
            val restart = RESTART in fields && !row.read
            // What the service refused is asked about again, as for a novel.
            val changed = restart || READ in fields || ASKED in fields || (fields.any { it == PROGRESS || it == LABEL } &&
                refused.any { it is SyncEdit.PutChapterState && (it.read != null || it.firstReadAt != null) })
            val progressChanged = PROGRESS in fields || (fields.any { it == READ || it == LABEL } &&
                refused.any { it is SyncEdit.PutChapterState && it.progress != null })
            val settled = settled()
            if (!restart && !progressChanged && row.progress == null && fraction != null) {
                writeChapterProgress(row.key, fraction)
            }
            // Progress made here, or that of a chapter sync has none for. A gap in what sync holds
            // is filled only once sync has pulled all the account has: the service may have one.
            val gap = row.progress?.takeIf { it > 0.0 && fraction == null && !progressChanged }
            val wantsProgress = row.progress?.takeIf {
                (progressChanged && it != fraction) ||
                    (settled && gap != null)
            }
            // The label goes with whatever else there is to say. By itself it goes when the source renames
            // a chapter, and for a chapter sync knows without one, as an older version left it. A gap in
            // what sync holds is filled only once sync has pulled all the account has: the service may have one.
            val known = record != null || waiting.isNotEmpty()
            val unlabelled = !row.label.isEmpty && known && label.isEmpty
            val relabelled = !row.label.isEmpty && known && row.label != label && ((settled && label.isEmpty) || LABEL in fields)
            // A new account can seed its own library before obtaining a cursor. Only
            // an incomplete scan can be hiding the account's answer for this row.
            val deferRead = !settled && !known && !changed && (row.read || row.firstReadAt != null) &&
                sync.state()?.scanDirty == true
            if (!settled && (deferRead || gap != null || unlabelled)) later(CHAPTER, row.key.novel, row.key.url)
            // It came here as the reader left it, later than the account heard of it: unread though nobody knows when it was
            // read, or back at the start. Neither shows in its row.
            fun isLater(stamp: Hlc?) = came && stamp != null && (record == null || stamp > record.hlc)
            val takenBack = !row.read && row.firstReadAt == null && isLater(decision?.mark) && isMarkedUnread(row)
            val backAtStart = row.progress == 0.0 && isLater(decision?.place) &&
                ((fraction ?: 0.0) > 0.0 || saidByNumber(bookKey, novelId, url).any { (it.progress?.fraction ?: 0.0) > 0.0 })
            val shown = if (!changed && !row.read && row.firstReadAt == null) false
            else row.read || (NEW in fields && !changed && read)
            val readIntent = if (deferRead) null else if (!changed && !takenBack && !row.read && row.firstReadAt == null) {
                if (read || firstReadAt != null) writeReadState(row.key, read, firstReadAt)
                null
            } else {
                // A chapter that moved to a URL sync knows as read, from a device that has the new list, is read
                // here too. That it was unread under its old URL is no news about the new one.
                if (shown != row.read) writeReadState(row.key, true, row.firstReadAt)
                // Marked between a sign-in and the first look at the book: the account can have it otherwise, and has not said so yet.
                val unheard = !settled && changed && record == null
                ReadIntent(shown, if (changed) ReadCause.EXPLICIT else ReadCause.BULK).takeIf { restart || unheard || shown != read }
            }
            val earliest = firstReadAt
            val sendFirstReadAt = if (deferRead || !changed && !row.read && row.firstReadAt == null) null else {
                // The service keeps the earliest first read, and refuses one before the app existed.
                knownFirstRead(row)?.takeIf { earliest == null || it < earliest }
            }
            // A chapter that came here, or replaces another edition's record, says all there is to say.
            val mark = row.read || row.firstReadAt != null || (row.progress ?: 0.0) > 0.0 || takenBack || backAtStart
            if (ofAnother || came && mark) {
                val stamp = if (ofAnother) null else (decision?.mark ?: decision?.place)
                    ?.let { newest -> sync.state()?.let { newest.after(it.deviceId) } }
                sayAll(novelId, row, stamp, decision, replaces = ofAnother)
                return
            }
            val hasOtherChanges = readIntent != null || sendFirstReadAt != null || relabelled
            val sendProgress = when {
                restart && row.progress == null -> null
                wantsProgress != null -> wantsProgress
                else -> row.progress?.takeIf {
                    hasOtherChanges && progressChanged && it != fraction && (it > 0.0 || fraction != null)
                }
            }?.let(::ChapterProgress)
            if (hasOtherChanges || sendProgress != null) {
                // An answer without the mark (e.g. Mark read -> Mark unread before sync, carrying firstReadAt)
                // would stamp the record with this edit's time and seem newer than the unread request.
                val includeRead = readIntent == null && (READ in fields || ASKED in fields) && request(row.key)?.first == shown
                val effectiveRead = if (includeRead) ReadIntent(shown, ReadCause.EXPLICIT) else readIntent
                queueChapter(
                    SyncEdit.PutChapterState(
                        id, novelId, row.key.url,
                        read = effectiveRead,
                        firstReadAt = sendFirstReadAt,
                        progress = sendProgress,
                        chapterTitle = row.label.title,
                        chapterNumber = row.label.number,
                    ),
                    at, markedAt, placedAt, exact || ASKED in fields, offered?.hlc,
                )
                // The edit now carries the mark with its time to the service, where an older mark loses.
                if (effectiveRead != null) forgetRequest(row.key)
            }
        }

        /**
         * Queues what the reader did in a chapter: its mark with the time of that, and its place with the time of that. They go
         * together when they were one act: made at the same time, or the end of a chapter that was read to there.
         *
         * The queue never gives an earlier stamp than the last one it gave. Where that would make a time up it is given here
         * instead: for the earlier of the two, and, if [exact], for all that was done in a book before its own edit was queued.
         * It is later than [known], what the account had when the reader did it.
         */
        private suspend fun queueChapter(edit: SyncEdit.PutChapterState, at: Long, markedAt: Long?, placedAt: Long?, exact: Boolean, known: Hlc?) {
            val marks = edit.read != null || edit.firstReadAt != null
            val marked = (markedAt ?: at).takeIf { marks }
            val placed = (placedAt ?: at).takeIf { edit.progress != null }
            suspend fun put(part: SyncEdit.PutChapterState, time: Long, exactly: Boolean) {
                val stamp = if (exactly) stampOf(minOf(time, clock.wallMillis())) else null
                if (stamp == null) return queue(part, time)
                val prior = records.queuedChapters(edit.novelId, setOf(edit.chapterUrl))
                    .filter { part.read == null || it.first.read != null }.map { it.second }
                val before = (prior + listOfNotNull(known.takeUnless { exact })).maxOrNull()
                sync.queueAt(part, if (before != null && before >= stamp) before.after(stamp.deviceId) else stamp, clock.wallMillis())
                queued++
            }
            val atEnd = edit.read?.read == true && (edit.progress?.fraction ?: 0.0) >= 1.0
            if (marked == null || placed == null || kotlin.math.abs(marked - placed) <= (if (atEnd) ONE_ACT else 0L)) {
                return put(edit, listOfNotNull(marked, placed).maxOrNull() ?: at, exact)
            }
            val parts = listOf(marked to edit.copy(progress = null), placed to edit.copy(read = null, firstReadAt = null)).sortedBy { it.first }
            put(parts[0].second, parts[0].first, true)
            put(parts[1].second, parts[1].first, exact)
        }

        // Only a restore names a chapter in a Resume backfill. Use the original time while the
        // book still names that opening, without attributing it to any local chapter progress.
        private fun restoredOpening(key: NovelKey): Pair<String, Long>? = sql.query(
            """SELECT s.chapter_url, json_extract(b.metadata,'$.resumeOpenedAt')
                FROM sync_changes s JOIN books b USING(source_id,novel_url)
                WHERE s.source_id=? AND s.novel_url=? AND s.kind='$RESUME' AND s.field='$BACKFILL'
                AND s.chapter_url=json_extract(b.metadata,'$.resumeChapterUrl')
                AND json_extract(b.metadata,'$.resumeServiceAt') IS NULL LIMIT 1""",
            listOf(key.sourceId, key.url),
        ) { row -> row.long(1)?.let { row.text(0)!! to it } }.firstOrNull()

        /** The reader opened the chapter at [url] of the book at [key]. */
        private suspend fun resumed(
            key: NovelKey, url: String?, at: Long, openedId: Long = 0L, openedElsewhere: Boolean = false, signIn: Boolean = false,
        ) {
            // The book left before this was collected: weighed when it comes back, with its own time.
            if (url != null && returning(sql, key) && novelRow(key)?.inLibrary == false) return OutsideLibrary.unsent(sql, key, url)
            if (url != null && !exchange(sql, key).allows(url)) {
                if (exchange(sql, key).decide(url, io.grimoire.reading.Direction.OUT).reason == io.grimoire.reading.Reason.VERIFY &&
                    synced(key) && novelRow(key)?.inLibrary == true) {
                    val id = syncNovelId(key) ?: return
                    val label = chapterList(key)[url] ?: return
                    queue(SyncEdit.PutResume(id, SyncIds.chapterId(id, url),
                        chapterTitle = label.title, chapterNumber = label.number), at)
                }
                return
            }
            if (url != null) clearAdoptedResumeFlag(sql, key)
            if (!synced(key) || novelRow(key)?.inLibrary != true) return
            resume(syncNovelId(key)!!, key, url, at, openedId, openedElsewhere, signIn)
        }

        /**
         * Queues the chapter at [url], opened at [at], as where to resume the novel, when that is a new claim on the
         * account. Opening a chapter other than the account's place is one. Opening the account's own chapter is not:
         * Continue follows the account ([followAccount]), also to a newer place stamped earlier than this opening.
         * Except a reread, which only a claim can show: the chapter was finished after the account's place was made.
         * While a claim of this computer's still waits, or was refused, another opening replaces it.
         *
         * Without a [url] the novel enters sync, at sign-in among others. What was opened last while nothing was
         * noted is sent with its own time when the account knows of no place, or an older one of another chapter. Nobody
         * knows when an opening dated ahead of the clock was made: it only fills the gap ([UNKNOWN_TIME]).
         * [outside]: openings later than it were made while the book was out of the library ([OutsideLibrary]).
         */
        private suspend fun resume(
            novelId: String, key: NovelKey, url: String?, at: Long, openedId: Long = 0L, openedElsewhere: Boolean = false,
            signIn: Boolean = false, outside: Long? = null,
        ) {
            // A later opening in the library replaces those made while the book was out of it. One made before the book
            // left, and collected only now, does not: History's time of the opening says which, not the note's.
            if (url != null) OutsideLibrary.replacedBy(sql, key, url)
            val current = resumeOf(key, novelId)
            val confirmed = current?.takeIf(exchange(sql, key)::accepts)
            if (current != null && confirmed == null && url == null) return
            val resetAt = sql.query(
                "SELECT json_extract(metadata,'$.unreadResetAt') FROM books WHERE source_id=? AND novel_url=?",
                listOf(key.sourceId, key.url),
            ) { it.long(0) }.firstOrNull()
            // History survives Mark unread. A backfill or an unsent older open must not undo it.
            if (resetAt != null && latestOpenedAt(key) < resetAt) return
            val unreadAt = records.lastUnreadAt(novelId, exchange(sql, key)::accepts)
            val restart = unreadAt != null && confirmed != null && unreadAt > confirmed.hlc.wallMillis &&
                sql.query("""SELECT 1 FROM sync_chapter_states WHERE novelId=? AND
                    (read=1 OR (progress>0 AND progress<1)) LIMIT 1""", listOf(novelId)) { true }.isEmpty()
            val account = confirmed?.takeIf { !restart && (resetAt == null || sql.deviceTime(it.hlc.wallMillis) >= resetAt) }
            // Only a fresh opening replaces a refused claim: until then it stays, and is still this computer's say.
            val (held, refused) = queued(RecordRef(RecordKind.RESUME, novelId), weighing = url != null)
            val waiting = held.filterIsInstance<SyncEdit.PutResume>().lastOrNull()
            // A claim of this computer's that waits or was refused is still its say: only a fresh opening replaces it.
            if (url == null && (waiting != null || refused.any { it is SyncEdit.PutResume })) return
            val list = chapterList(key)
            var openedAt = at
            // Only what was read while signed out has a say at sign-in, and an opening that had not gone when this computer
            // signed out. So has, when the book comes in, what was opened while it was out of the library. A book put back
            // with nothing opened meanwhile has no say over the account's place.
            val signedOutAt = if (url == null && account != null) {
                if (!signIn) outside ?: return
                else {
                    val all = sql.query("SELECT value FROM settings WHERE name = '$SIGNED_OUT_AT'") { it.text(0)?.toLongOrNull() }.firstOrNull()
                    val unsent = SignIns.unsentAt(sql, key)
                    if (all == null) null else minOf(all, unsent?.minus(1) ?: all, outside ?: all)
                }
            } else null
            // The newest with a known time. One dated ahead of the clock counts only when there is no other, as made nobody knows when.
            val newest = if (url != null) null else (openings(key) + listOfNotNull(restoredOpening(key)))
                .filter { it.first in list }.sortedByDescending { it.second }
                .let { all -> all.firstOrNull { it.second <= latestKnown() } ?: all.firstOrNull() }
            val undated = newest != null && newest.second > latestKnown()
            val chapter = (url ?: newest?.takeIf { signedOutAt == null || it.second > signedOutAt }?.let { (opened, time) ->
                openedAt = if (undated) UNKNOWN_TIME else minOf(time, clock.wallMillis())
                opened
            })?.takeIf { SyncLimits.url(it) != null && ImportedBookIdentity.syncsChapter(key, it) } ?: return
            if (!exchange(sql, key).allows(chapter)) return
            val label = list[chapter] ?: return
            val id = SyncIds.chapterId(novelId, chapter)
            val accountAt = account?.let { sql.deviceTime(it.hlc.wallMillis) }
            val own = account != null && account.chapterId == id && Label(account.chapterTitle, account.chapterNumber) == label &&
                !isOfAnother(key, chapter, account.chapterTitle, account.hlc)
            if (url == null) {
                // An opening of the same chapter, made signed out or outside the library, has its time too: what yet another device says must not come between.
                if (accountAt != null && (undated || own && openedAt <= accountAt)) return
            } else if (waiting != null) {
                if (waiting.chapterId == id && Label(waiting.chapterTitle, waiting.chapterNumber) == label && !openedElsewhere) return
            }
            var knownRead = knownRead(key, novelId, chapter, openedId)
            if (url == null && account != null && !own) {
                // Read on another device, as this one learns only now: opening it was no reread, as when merely offline.
                val record = records.chapterState(id)?.takeIf(exchange(sql, key)::accepts)
                val device = sync.state()?.deviceId.orEmpty()
                val readElsewhere = record?.read == true && record.hlc.deviceId != device || finishedByNumber(key, novelId, chapter, device) != null
                if (readElsewhere && !openedKnownRead(key, chapter)) knownRead = false
                // The signed-out opening and the account's place were made without knowledge of each other.
                val deviceId = sync.state()?.deviceId ?: return
                val stamp = stampOf(openedAt) ?: return
                val decision = ResumeRule.resolve(conflict(key, novelId, orderedChapters(key), deviceId, id, stamp, knownRead, account))
                // The other device opened a chapter later that this one had finished, and could not know it: this one is further on.
                if (signIn && decision == ResumeDecision.KEEP_WAITING_FRESH) {
                    queue(SyncEdit.PutResume(novelId, id, chapterTitle = label.title, chapterNumber = label.number, knownRead = knownRead), clock.wallMillis())
                    return
                }
                if (decision == ResumeDecision.TAKE_ARRIVING || openedAt <= accountAt!!) return
            }
            if (url == null && own) {
                // A finished chapter is read again only by who knew that it was: here the account can say so for the first time.
                val row = chapterRow(ChapterKey(key, chapter))
                val finished = row.read || records.chapterState(id)?.takeIf(exchange(sql, key)::accepts)?.read == true
                val knew = openedKnownRead(key, chapter)
                if (finished && !(knew && isNewReread(row.read, row.firstReadAt, openedAt, accountAt!!))) {
                    Reopenings.note(sql, novelId, Reopenings.Reopening(chapter, openedAt, knew, sync.state()?.account))
                    return
                }
            }
            if (url != null && waiting == null && own && !openedElsewhere) {
                val row = chapterRow(ChapterKey(key, chapter))
                if (!isNewReread(row.read, row.firstReadAt, openedAt, accountAt!!)) {
                    // Nothing goes, but the reopening waits here against a place that was made before it ([followAccount]).
                    Reopenings.note(sql, novelId, Reopenings.Reopening(chapter, openedAt, knownRead, sync.state()?.account))
                    return
                }
            }
            Reopenings.settle(sql, novelId)
            val edit = SyncEdit.PutResume(
                novelId, id, chapterTitle = label.title, chapterNumber = label.number, knownRead = knownRead,
            )
            if (url == null) {
                // Its own time, not one raised above what arrived or was queued since: it was opened then.
                val stamp = stampOrUnknown(openedAt.takeUnless { undated }) ?: return
                sync.queueAt(edit, stamp, openedAt)
                if (account != null) WeighedClaims.keep(sql, novelId, stamp)
                queued++
            } else {
                queue(edit, openedAt)
            }
        }

        /** Whether History says [chapter] was read here already when it was opened last. */
        private fun openedKnownRead(key: NovelKey, chapter: String): Boolean = sql.query(
            "SELECT known_read FROM opened_history WHERE source_id = ? AND novel_url = ? AND chapter_url = ? ORDER BY opened_at DESC, id DESC LIMIT 1",
            listOf(key.sourceId, key.url, chapter),
        ) { it.long(0) }.firstOrNull() == 1L

        /** Whether [chapter] was read here already when it was opened: a reread, as [ResumeRule] reads it. */
        private suspend fun knownRead(key: NovelKey, novelId: String, chapter: String, openedId: Long): Boolean {
            val id = SyncIds.chapterId(novelId, chapter)
            val recordedKnownRead = sql.query(
                "SELECT known_read FROM opened_history WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
                listOf(key.sourceId, key.url, chapter),
            ) { it.long(0) }.firstOrNull()
            val knownRead = if (recordedKnownRead != null) {
                recordedKnownRead != 0L
            } else {
                val row = chapterRow(ChapterKey(key, chapter))
                val markedReadAfterOpen = row.read && records.chapterState(id)?.takeIf(exchange(sql, key)::accepts)?.read != true && openedId > 0L &&
                    sql.query(
                        "SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND source_id = ? AND novel_url = ? " +
                            "AND chapter_url = ? AND field = '$READ' AND id > ? LIMIT 1",
                        listOf(key.sourceId, key.url, chapter, openedId),
                    ) { true }.isNotEmpty()
                row.read && !markedReadAfterOpen
            }
            return knownRead
        }

        /** A stamp of this computer's at its wall time [at], as the service's clock reads it. */
        private suspend fun stampOf(at: Long): Hlc? = sync.state()?.let {
            val ago = (clock.wallMillis() - at).coerceAtLeast(0)
            Hlc(it.time(at, clock.monotonicMillis()?.let { now -> now - ago }, clock.generation(), anchor()).coerceAtLeast(0), 0, it.deviceId)
        }

        /**
         * What [ResumeRule] weighs when this computer's opening of [waitingChapterId], stamped [waitingStamp], and the
         * account's place [arriving] were made without knowledge of each other. [chapters] are in reading order.
         */
        private suspend fun conflict(
            key: NovelKey, novelId: String, chapters: List<Chapter>, deviceId: String,
            waitingChapterId: String, waitingStamp: Hlc, waitingKnownRead: Boolean, arriving: SyncRecord.Resume?,
        ): ResumeConflict {
            fun order(chapterId: String) = chapters.indexOfFirst {
                SyncLimits.url(it.url) != null && ImportedBookIdentity.syncsChapter(key, it.url) &&
                    SyncIds.chapterId(novelId, it.url) == chapterId
            }.takeIf { it >= 0 }
            suspend fun waitingRead(chapterId: String) = queued(RecordRef(RecordKind.CHAPTER_STATE, chapterId), novelId = novelId).first
                .filterIsInstance<SyncEdit.PutChapterState>().lastOrNull { it.read != null }?.read?.read
            val synced = records.chapterState(waitingChapterId)?.takeIf(exchange(sql, key)::accepts)
            // A mark made later takes back what came under an old number: the chapter itself says how it is now.
            val arrivedRead = (synced != null && synced.read && synced.hlc.deviceId != deviceId ||
                order(waitingChapterId)?.let { finishedByNumber(key, novelId, chapters[it].url, deviceId) } != null) && waitingRead(waitingChapterId) != false
            // The newest of what the account says of the other chapter, also under its old numbers.
            val said = arriving?.let { place ->
                order(place.chapterId)?.let { saidByNumber(key, novelId, chapters[it].url) }.orEmpty().mapNotNull { marked(sql, it) } +
                    listOfNotNull(records.chapterState(place.chapterId)?.takeIf(exchange(sql, key)::accepts))
            }.orEmpty().maxByOrNull { it.hlc }
            val finishWaitingHere = arriving != null && said?.read != true && waitingRead(arriving.chapterId) == true
            return ResumeConflict(
                waitingChapterId = waitingChapterId,
                waitingStamp = waitingStamp,
                waitingOrder = order(waitingChapterId),
                waitingKnownRead = waitingKnownRead,
                waitingArrivedRead = arrivedRead,
                arrivingChapterId = arriving?.chapterId,
                arrivingStamp = arriving?.hlc,
                arrivingOrder = arriving?.let { order(it.chapterId) },
                arrivingFinishWaitingHere = finishWaitingHere,
            )
        }

        /**
         * After a complete pull, before [followAccount]: in each book that came into the library, put back with Undo or
         * added, what was opened while it was out of it has its say against the account's place, once, as what was read
         * signed out does at sign-in ([OutsideLibrary]). Weighed only now, against the place the pull brought.
         */
        suspend fun weighOutsideOpenings() {
            for ((key, since) in OutsideLibrary.all(sql)) {
                if (!synced(key) || novelRow(key)?.inLibrary != true) continue
                val novelId = syncNovelId(key)!!
                // A claim of an opening made before the book left still waits: weighed against what it leaves, at a later pull.
                if (queued(RecordRef(RecordKind.RESUME, novelId)).first.any { it is SyncEdit.PutResume }) continue
                OutsideLibrary.settle(sql, key)
                resume(novelId, key, null, clock.wallMillis(), signIn = SignIns.has(sql, key.sourceId, key.url), outside = since)
            }
        }

        /**
         * After a complete pull: Continue follows the account's place in the books whose place this pull brought
         * ([novelIds]), and, once for each account, in every book of the library, so that one stuck on an older
         * chapter by an earlier version recovers. What was read here while signed out has its say first.
         */
        suspend fun followAccount(novelIds: Set<String>) {
            val state = sync.state() ?: return
            // The account had it at the sign-out and has it no more: it was deleted on another device meanwhile.
            for ((id, category) in LastKnown.categories(sql)) if (records.category(id) == null && waiting(category.ref).isEmpty()) remove(category)
            sql.query(
                "SELECT source_id, novel_url, at FROM sync_changes WHERE kind = '$RESUME' AND field = '$BACKFILL'",
            ) { Triple(it.long(0)!!, it.text(1)!!, it.long(2)!!) }.forEach { (source, url, at) ->
                val key = NovelKey(source, url)
                if (synced(key) && novelRow(key)?.inLibrary == true) resume(syncNovelId(key)!!, key, null, at, signIn = SignIns.has(sql, source, url))
                sql.execute(
                    "DELETE FROM sync_changes WHERE kind = '$RESUME' AND field = '$BACKFILL' " +
                        "AND source_id = ? AND novel_url = ?",
                    listOf(source, url),
                )
            }
            val repaired = "$FOLLOWS_ACCOUNT${state.account}"
            val repair = sql.query("SELECT 1 FROM settings WHERE name = ?", listOf(repaired)) { true }.isEmpty()
            val keys = if (repair) {
                sql.query("SELECT source_id, novel_url FROM books WHERE favorite = 1 AND ${synced()}") { NovelKey(it.long(0)!!, it.text(1)!!) }
            } else {
                val pending = Pending.all(sql)
                // A book that left the library waits no more.
                pending.filter { libraryRow(it) == null }.forEach { Pending.remove(sql, it) }
                (novelIds + pending).mapNotNull(::libraryRow)
            }
            for (key in keys) {
                // A place in a chapter not listed here yet is followed once a later pull finds it listed.
                val novelId = syncNovelId(key) ?: continue
                if (followAccount(key, state.deviceId, state.account, repairing = repair)) Pending.add(sql, novelId) else Pending.remove(sql, novelId)
            }
            if (repair) sql.execute("INSERT OR REPLACE INTO settings (name, value) VALUES (?, '1')", listOf(repaired))
            // Signed-out reading had its say once; from now on a book put back has none but what was opened while it was out.
            SignIns.clear(sql)
            LastKnown.clear(sql)
        }

        /**
         * Continue in the book at [key] follows the account's place, whatever the clocks say, when this computer has no
         * opening of it that the account has not taken ([hasUnsentOpening]) and the account's chapter is one chapter here
         * without doubt. A reopening of the account's own chapter ([Reopenings]) that is later than a place that arrived in
         * another chapter is weighed by [ResumeRule] first, as two openings made without knowledge of each other: when it
         * wins, it is sent now with its own time; when it loses, it is settled for good. Neither History nor an open page
         * changes. With [repairing], the one-time repair, only what an earlier version left behind is followed.
         * True when the account's chapter is not listed here yet: the book waits for a later pull.
         */
        suspend fun followAccount(key: NovelKey, deviceId: String, account: String, repairing: Boolean = false): Boolean {
            if (!synced(key) || novelRow(key)?.inLibrary != true) return false
            val novelId = syncNovelId(key) ?: return false
            val guard = exchange(sql, key)
            val place = resumeOf(key, novelId) ?: return false
            if (hasUnsentOpening(sql, key, novelId, guard)) return false
            val list = chapterList(key)
            if (list.keys.none { SyncIds.chapterId(novelId, it) == place.chapterId }) return true
            val record = place.takeIf(guard::accepts) ?: return false
            val at = sql.deviceTime(record.hlc.wallMillis)
            val reopened = Reopenings.of(sql, novelId, account)
            val reopenedId = reopened?.let { SyncIds.chapterId(novelId, it.url) }
            // A reopening of the account's own chapter still waits, for a place in another chapter made before it.
            if (reopened != null && !repairing && reopenedId != record.chapterId) {
                Reopenings.settle(sql, novelId)
                val label = list[reopened.url]
                if (reopenedId != null && at < reopened.at && label != null &&
                    SyncLimits.url(reopened.url) != null && ImportedBookIdentity.syncsChapter(key, reopened.url) && guard.allows(reopened.url)) {
                    val stamp = stampOf(reopened.at) ?: return false
                    val decision = ResumeRule.resolve(
                        conflict(key, novelId, orderedChapters(key), deviceId, reopenedId, stamp, reopened.knownRead, record),
                    )
                    if (decision != ResumeDecision.TAKE_ARRIVING) {
                        sync.queueAt(
                            SyncEdit.PutResume(novelId, reopenedId, chapterTitle = label.title, chapterNumber = label.number,
                                knownRead = reopened.knownRead),
                            stamp, reopened.at,
                        )
                        queued++
                        return false
                    }
                }
            }
            val url = resolveChapterUrl(sql, novelId, key, record.chapterId, list.keys, guard) ?: return false
            if (isOfAnother(key, url, record.chapterTitle, record.hlc)) return false
            val state = currentResumeState(sql, key) ?: return false
            // Within the same chapter a place only moves on: an earlier one says nothing a later opening here did not.
            if (state.resumeUrl == url && (state.resumeOpenedAt ?: state.lastReadAt) >= at) return false
            SyncedHistory.project(sql, key, url, record, guard, adopted = true)
            if (writeResumeChapter(sql, key, url, at, adopted = true, serviceAt = record.hlc.wallMillis)) written = true
            return false
        }

        /** Chapters of [key] in reading order (matching [SavedBook.continueChapter]). */
        private fun orderedChapters(key: NovelKey): List<Chapter> {
            val raw = sql.query(
                "SELECT json_extract(c.value, '$.url'), json_extract(c.value, '$.name'), " +
                    "json_extract(c.value, '$.number'), json_extract(c.value, '$.locked') " +
                    "FROM books b, json_each(b.metadata, '$.chapters') c " +
                    "WHERE b.source_id = ? AND b.novel_url = ? ORDER BY c.key",
                listOf(key.sourceId, key.url),
            ) { row ->
                val url = row.text(0) ?: return@query null
                Chapter(
                    url = url,
                    name = row.text(1).orEmpty(),
                    uploadDate = 0L,
                    chapterNumber = row.double(2)?.toFloat() ?: -1f,
                    locked = (row.long(3) ?: 0L) != 0L,
                )
            }.filterNotNull()
            return readingOrder(raw)
        }

        /**
         * Reconciles waiting unsent resumes against pulled read marks and remote resumes using
         * [ResumeRule.resolve], so two devices reading apart converge on the further chapter
         * without rolling Continue back onto an already-finished chapter or rewriting local history.
         */
        suspend fun reconcileResumes() {
            val state = sync.state() ?: return
            val deviceId = state.deviceId
            var after = 0L
            val waitingResumes = ArrayList<QueuedEdit>()
            while (true) {
                val page = sync.queued(after, 200)
                for (entry in page) {
                    if (entry.rejection == null && entry.batch == null && entry.edit is SyncEdit.PutResume) {
                        waitingResumes += entry
                    }
                }
                if (page.size < 200) break
                after = page.last().position
            }
            if (waitingResumes.isEmpty()) return WeighedClaims.clear(sql)
            for ((_, group) in waitingResumes.groupBy { (it.edit as SyncEdit.PutResume).novelId }) {
                val entry = group.last()
                val edit = entry.edit as SyncEdit.PutResume
                // Never treat this device's own older stored resume as an arriving remote resume.
                val key = libraryRow(edit.novelId) ?: continue
                // A resume of another edition's chapter says nothing about where this one is.
                val arriving = resumeOf(key, edit.novelId)?.takeIf(exchange(sql, key)::accepts)?.takeUnless { it.hlc.deviceId == deviceId }?.takeUnless { remote ->
                    resolveChapterUrl(sql, edit.novelId, key, remote.chapterId, chapterList(key).keys, exchange(sql, key))
                        ?.let { isOfAnother(key, it, remote.chapterTitle, remote.hlc) } == true
                }
                // It won against this device's own place already, and nothing of another device came since.
                if (arriving == null && WeighedClaims.has(sql, edit.novelId, entry.hlc)) continue
                val chapters = orderedChapters(key)
                val conflict = conflict(key, edit.novelId, chapters, deviceId, edit.chapterId, entry.hlc, edit.knownRead, arriving)
                val waitingIndex = conflict.waitingOrder
                val arrivingIndex = conflict.arrivingOrder
                val syncedWaitingChapter = records.chapterState(edit.chapterId)?.takeIf(exchange(sql, key)::accepts)
                when (ResumeRule.resolve(conflict)) {
                    ResumeDecision.NEWEST_WINS -> Unit
                    ResumeDecision.TAKE_ARRIVING -> {
                        sync.dequeue(group.map { it.position })
                        if (arriving != null) {
                            val arrivingUrl = arrivingIndex?.let { chapters[it].url }
                                ?: resolveChapterUrl(sql, edit.novelId, key, arriving.chapterId, chapters.map { it.url }, exchange(sql, key))
                            if (arrivingUrl != null) {
                                // History shows the adopted opening at its own time, under the later ones made here.
                                SyncedHistory.project(sql, key, arrivingUrl, arriving, exchange(sql, key), adopted = true)
                                if (writeResumeChapter(sql, key, arrivingUrl, sql.deviceTime(arriving.hlc.wallMillis), serviceAt = arriving.hlc.wallMillis, adopted = true)) {
                                    written = true
                                }
                            }
                        } else {
                            // Chapter was finished elsewhere with no remote resume further on:
                            // adopt a suppressed timestamp so local Continue does not treat it as a reread,
                            // without modifying local opened_history.
                            val waitingUrl = waitingIndex?.let { chapters[it].url }
                                ?: resolveChapterUrl(sql, edit.novelId, key, edit.chapterId, chapters.map { it.url }, exchange(sql, key))
                            if (waitingUrl != null) {
                                if (writeResumeChapter(sql, key, waitingUrl, (syncedWaitingChapter?.takeIf { it.read } ?: waitingIndex?.let { finishedByNumber(key, edit.novelId, chapters[it].url, deviceId) }
                                    ?: syncedWaitingChapter)?.firstReadAt?.let(sql::deviceTime) ?: 0L, adopted = true)) {
                                    written = true
                                }
                            }
                        }
                    }
                    ResumeDecision.KEEP_WAITING_FRESH -> {
                        sync.dequeue(group.map { it.position })
                        sync.queue(edit, clock, anchor())
                    }
                }
            }
        }

        /** A deletion is meaningful even when the book is absent or its list has not arrived.
         * A later put cancels the tombstone. Never infer a deletion from an incomplete pull. */
        fun retract(id: String, url: String, chapterId: String) {
            sql.execute("INSERT OR REPLACE INTO sync_retractions VALUES (?,?,?)", listOf(id, url, chapterId))
        }

        suspend fun projectPending(afterPull: Boolean = false) {
            sql.query(
                """SELECT r.source_id,r.novel_url,r.repair FROM sync_reentry r JOIN books b USING(source_id,novel_url)
                   WHERE b.favorite=1""",
            ) { NovelKey(it.long(0)!!, it.text(1)!!) to (it.long(2) == 1L) }.forEach { (key, repair) ->
                if (repair || afterPull) project(key, repair)
            }
            sql.query("""SELECT DISTINCT r.novel_id FROM sync_retractions r JOIN sync_novels n ON n.id=r.novel_id
                JOIN books b ON n.url=b.novel_url AND n.sourceId=CASE WHEN b.source_id=0 THEN -1 ELSE b.source_id END
                WHERE b.favorite=1""") { it.text(0)!! }.forEach { id ->
                libraryRow(id)?.let { applyRetractions(it, id) }
            }
        }

        private suspend fun applyRetractions(key: NovelKey, id: String) {
            val urls = sql.query("SELECT chapter_url,chapter_id FROM sync_retractions WHERE novel_id=?", listOf(id)) {
                it.text(0)!! to it.text(1)!!
            }
            for ((url, chapterId) in urls) {
                if (url.isEmpty()) {
                    if (waiting(RecordRef(RecordKind.RESUME, id)).isNotEmpty()) continue
                    val old = resolveChapterUrl(sql, id, key, chapterId, chapterList(key).keys, exchange(sql, key)) ?: continue
                    SyncedHistory.remove(sql, key)
                    if (clearResumeChapter(sql, key, old)) written = true
                } else {
                    val chapter = ChapterKey(key, url)
                    if (!exchange(sql, key).allows(url) || url !in chapterList(key) || open() == chapter) continue
                    val ref = RecordRef(RecordKind.CHAPTER_STATE, chapterId)
                    if (queued(ref, novelId = id).first.isNotEmpty() || hasUncollectedProgress(chapter)) continue
                    if (sql.query("SELECT 1 FROM incognito_read_marks WHERE source_id=? AND novel_url=? AND chapter_url=?",
                        listOf(key.sourceId, key.url, url)) { true }.isNotEmpty()) continue
                    val row = chapterRow(chapter)
                    if (!row.isUnread) writeReadState(chapter, false, null)
                    if (!hasPrivatePlace(chapter)) {
                        clearChapterProgress(sql, chapter)
                        written = true
                    }
                    keepPlace(sql, chapter, null)
                }
                forgetRetraction(sql, id, url)
            }
        }

        /** Apply only known fields, never manufacture edits from a retained snapshot. SQL24's
         * one-shot repair is deliberately narrower: it cannot prove the origin of metadata. */
        private suspend fun replayAbsentMarks(key: NovelKey, id: String, chapters: Set<String>) {
            sql.query("""SELECT chapter_url,at,epoch,wall,counter,device FROM sync_absent_marks
                WHERE novel_id=? ORDER BY at""", listOf(id)) {
                AbsentMark(it.text(0)!!, it.long(1)!!, it.text(2), Hlc(it.long(3)!!, it.long(4)!!.toInt(), it.text(5)!!))
            }.mapNotNull { mark ->
                // Made here, by a number of this app. In doubt it says nothing.
                if (!sources.isEarlier(key, mark.url)) mark
                else sources.chapterAt(key, mark.url, null, null, NumberingApp.COMPUTER)?.let { mark.copy(url = it) }
            }.distinctBy { it.url }.forEach { mark ->
                val chapter = SyncIds.chapterId(id, mark.url)
                if (mark.url !in chapters || !exchange(sql, key).allows(mark.url) || records.chapterState(chapter) != null ||
                    sql.query("SELECT 1 FROM sync_retractions WHERE novel_id=? AND chapter_url=?", listOf(id, mark.url)) { true }.isNotEmpty() ||
                    queued(RecordRef(RecordKind.CHAPTER_STATE, chapter), novelId = id).first.any { it is SyncEdit.PutChapterState && it.read != null }
                ) return@forEach
                sync.queueWithRequestOrigin(
                    SyncEdit.PutChapterState(chapter, id, mark.url, read = ReadIntent(false, ReadCause.EXPLICIT)),
                    wallNow = mark.at, requestEpoch = mark.epoch, unchangedIndices = "*", requestStamp = mark.stamp,
                )
            }
            sql.execute("DELETE FROM sync_absent_marks WHERE novel_id=?", listOf(id))
        }

        suspend fun project(key: NovelKey, repair: Boolean, immediate: Boolean = false) {
            val id = syncNovelId(key) ?: return
            val novel = records.novel(id) ?: return
            val args = listOf(key.sourceId, key.url)
            val pending = sql.query("SELECT field FROM sync_changes WHERE source_id=? AND novel_url=?", args) { it.text(0)!! }.toSet()
            if (!repair) {
                val protected = known(id).waiting + pending
                val row = novelRow(key) ?: return
                val category = categoryRowOf(novel.categoryId)
                val overrides = novel.overrides ?: SyncOverrides()
                // This replays the existing account snapshot on re-entry. An actual incoming
                // hide is applied immediately by show(), even with an open move in the queue.
                if (category != row.category && IN_CATEGORY !in protected && !BookChoices.queuedCategory(sql, id) &&
                    (category != null || novel.categoryId == null || id !in BookChoices.held(sql))) {
                    sql.execute("UPDATE books SET category_id=? WHERE source_id=? AND novel_url=?", listOf(category) + args)
                    written = true
                }
                if (RATING !in protected && row.rating != novel.rating) {
                    sql.execute("UPDATE books SET user_rating=? WHERE source_id=? AND novel_url=?", listOf(novel.rating?.toLong()) + args)
                    written = true
                }
                if (OVERRIDES !in protected && row.overrides != overrides) {
                    sql.execute("UPDATE books SET override_title=?,override_author=? WHERE source_id=? AND novel_url=?",
                        listOf(overrides.title, overrides.author) + args)
                    written = true
                }
            }
            val list = chapterList(key)
            // First-list materialization has its own projection path. A delayed list shouldn't
            // make an otherwise empty repair rescan this book on every sync transaction.
            if (list.isEmpty()) {
                if (repair) sql.execute("DELETE FROM sync_reentry WHERE source_id=? AND novel_url=?", args)
                return
            }
            // Wait for the final page. Only genuine gaps can be filled from retained local data.
            if (!settled()) return
            if (!repair && !immediate) {
                replayAbsentMarks(key, id, list.keys)
                for ((url, row) in chapterRows(key)) {
                    if (url !in list || row.key in noted || hasPrivatePlace(row.key)) continue
                    if (records.chapterState(SyncIds.chapterId(id, url)) == null &&
                        sql.query("SELECT 1 FROM sync_retractions WHERE novel_id=? AND chapter_url=?", listOf(id,url)) { true }.isEmpty()) {
                        sayBefore(id, row.key, emptySet())
                    }
                }
            }
            applyRetractions(key, id)
            val states = sql.query(
                """SELECT s.id,s.chapterUrl FROM sync_chapter_states s LEFT JOIN chapter_progress p
                   ON p.source_id=? AND p.novel_url=? AND p.chapter_url=s.chapterUrl WHERE s.novelId=?
                   AND (?=0 OR (s.progress IS NOT NULL AND s.progress IS NOT p.fraction))""",
                args + id + (if (repair) 1L else 0L),
            ) {
                it.text(0)!! to it.text(1)!!
            }
            for ((chapterId, url) in states) {
                if (url !in list) continue
                val chapter = ChapterKey(key, url)
                val record = records.chapterState(chapterId)?.takeIf(exchange(sql, key)::accepts) ?: continue
                if (repair) {
                    if (hasUncollectedProgress(chapter) || hasPrivatePlace(chapter)) continue
                    val fraction = normalizeProgressFraction(record.progress?.fraction) ?: continue
                    if (chapterProgress(chapter) != fraction && waiting(record.ref).none { it is SyncEdit.PutChapterState && it.progress != null }) {
                        writeChapterProgress(chapter, fraction)
                    }
                } else {
                    show(record, previous = record, replay = true)
                }
            }
            if (OPENED !in pending) resumeOf(key, id)?.let { applyHeldResume(key, it, list, onlyIfUnsetOrNewer = repair) }
            // Local membership is still to be collected. Leave the marker so that it cannot
            // be mistaken for a first merge (especially after an interrupted add).
            if (!immediate) sql.execute("DELETE FROM sync_reentry WHERE source_id=? AND novel_url=?", args)
        }

        // ---- From sync to the app ----

        /**
         * After the first complete pull, before anything is sent: a move made while signed out ([novelChanged]) does not bring
         * a book into the open out of a hidden category that another device put it in, or hid, meanwhile. Only out of the one
         * it was known to be hidden in. The same for a move into a category that was hidden then and is not any more. What
         * else the edit says still goes.
         */
        suspend fun checkOpenMoves() {
            val state = sync.state() ?: return
            val signedOut = LastKnown.signedOutAt(sql, state.account)?.let { Hlc(it, 0, state.deviceId) } ?: return
            val moved = sql.query(
                "SELECT DISTINCT n.id, n.categoryId FROM sync_outbox o JOIN sync_novels n ON n.id = o.record " +
                    "JOIN sync_categories c ON c.id = n.categoryId AND c.hidden = 1 WHERE o.kind = 'NOVEL'",
            ) { it.text(0)!! to it.text(1)!! }
            if (moved.isEmpty()) return
            val before = LastKnown.categories(sql)
            for ((novelId, category) in moved) {
                val last = LastKnown.book(sql, novelId) ?: continue
                if (last.category == category && before[category]?.hidden == true) continue
                // Shown again here, and the account has not heard yet.
                if (knownCategory(category)?.hidden != true) continue
                var withdrawn = false
                for (row in sync.queuedFor(RecordRef(RecordKind.NOVEL, novelId), 0)) {
                    val edit = row.edit as? SyncEdit.PutNovel ?: continue
                    val choice = edit.category ?: continue
                    if (row.batch != null || row.rejection != null) continue
                    val target = (choice as? Choice.Set)?.value
                    if (target != null && knownCategory(target)?.hidden == true) continue
                    if (row.hlc != signedOut && before[target]?.hidden != true) continue
                    val rest = edit.copy(category = null)
                    if (rest == SyncEdit.PutNovel(novelId, edit.sourceId, edit.novelUrl)) sync.dequeue(listOf(row.position))
                    else sync.replace(row.copy(edit = rest))
                    withdrawn = true
                }
                if (withdrawn) records.novel(novelId)?.let { show(it) }
            }
        }

        suspend fun show(record: SyncRecord.Novel, complete: Boolean = false) {
            // An imported book is under the local source here; one this version cannot key by its file is passed over.
            val source = ImportedBookIdentity.localSource(record.sourceId, record.novelUrl) ?: return
            if (record.novelUrl.isBlank()) return
            val key = NovelKey(source, record.novelUrl)
            val imported = source == ANDROID_LOCAL_SOURCE_ID
            val waiting = known(record.novelId).waiting
            val category = categoryRowOf(record.categoryId)
            if (!complete && record.categoryId != null && category == null) {
                BookChoices.hold(sql, record.novelId)
                return
            }
            BookChoices.release(sql, record.novelId)
            val overrides = record.overrides ?: SyncOverrides()
            val row = novelRow(key)
            val where = listOf(key.sourceId, key.url)
            if (row == null) {
                if (!record.inLibrary || MEMBERSHIP in waiting) return
                val now = System.currentTimeMillis()
                val snapshot = record.snapshot
                // What a novel added from another device holds until its source is opened here.
                val book = SavedBook(
                    key = key,
                    novel = Novel(key.url, snapshot?.title ?: key.url, Language.UNKNOWN, author = snapshot?.author,
                        thumbnailUrl = snapshot?.coverUrl.takeUnless { imported }, initialized = true),
                    chapters = emptyList(), favorite = true, categoryId = category, userRating = record.rating,
                    overrides = NovelOverrides(title = overrides.title, author = overrides.author),
                    // An imported book's chapters come from its file, never from a source: none to complete.
                    addedAt = now, chaptersIncomplete = !imported,
                )
                sql.execute(
                    "INSERT INTO books ($BOOK_COLUMNS) VALUES (?, ?, ?, 1, ?, ?, ?, ?)",
                    where + listOf(encodeBook(book).apply { remove("downloaded") }.toString(), category,
                        record.rating?.toLong(), overrides.title, overrides.author),
                )
                libraryRows = null
                return
            }
            // A book removed before first sign-in may have private History even without a membership edit.
            val privateAt = BookChoices.takePrivate(sql, record.novelId)
            val hiddenHere = row.category?.let(::categoryRow)?.hidden == true
            val hiddenThere = category?.let(::categoryRow)?.hidden == true
            if (privateAt != null && hiddenHere && !hiddenThere && IN_CATEGORY !in waiting) {
                queue(SyncEdit.PutNovel(record.novelId, record.sourceId, record.novelUrl,
                    category = Choice.Set(categoryId(checkNotNull(row.category), privateAt))), privateAt)
                waiting += IN_CATEGORY
            }
            val hideNow = !hiddenHere && hiddenThere
            val enteringHere = !row.inLibrary && record.inLibrary && !returning(sql, key)
            val takeCategory = hideNow || (IN_CATEGORY !in waiting && !enteringHere && key !in entering)
            if (row.category != category && takeCategory) {
                sql.execute("UPDATE books SET category_id = ? WHERE source_id = ? AND novel_url = ?", listOf(category) + where)
            }
            // A separate category may be accepted before the first add. Revision zero says nothing about membership.
            if (MEMBERSHIP !in waiting && row.inLibrary != record.inLibrary && record.membershipRevision > 0) {
                if (record.inLibrary) {
                    val addedAt = sql.query("SELECT json_extract(metadata, '$.addedAt') FROM books WHERE source_id = ? AND novel_url = ?", where) {
                        it.long(0)
                    }.firstOrNull()
                    OutsideLibrary.entered(sql, key, firstTime = (addedAt ?: 0L) <= 0L)
                    sql.execute(
                        "UPDATE books SET favorite = 1, metadata = CASE WHEN json_extract(metadata, '$.addedAt') > 0 THEN metadata " +
                            "ELSE json_set(metadata, '$.addedAt', ?) END WHERE source_id = ? AND novel_url = ?",
                        listOf(System.currentTimeMillis()) + where,
                    )
                    libraryRows = null
                    // Even a clean cursor can be the start of a multi-page delta. Only
                    // pulled() can tell whether this membership has all of its chapters.
                    if (returning(sql, key)) {
                        noteMovedOutside(sql, key)
                        return
                    }
                    // What the row holds of its own is weighed against sync in the next transaction.
                    sql.execute("$NOTE VALUES ('$NOVEL', '$ENTERED', $NOW, ?, ?, NULL, NULL)", where)
                    entering += key
                } else {
                    // The store may already have deleted the confirmed row during a full pull.
                    markReturning(sql, key)
                    OutsideLibrary.left(sql, key)
                    sql.execute("UPDATE books SET favorite = 0 WHERE source_id = ? AND novel_url = ?", where)
                }
                libraryRows = null
                return
            }
            if (!row.inLibrary || key in entering) return
            if (RATING !in waiting && row.rating != record.rating) {
                sql.execute("UPDATE books SET user_rating = ? WHERE source_id = ? AND novel_url = ?", listOf(record.rating?.toLong()) + where)
            }
            if (OVERRIDES !in waiting) {
                // Each by itself: the row can hold a longer text than [row] says, and only one that differs is replaced.
                if (row.overrides.title != overrides.title) {
                    sql.execute("UPDATE books SET override_title = ? WHERE source_id = ? AND novel_url = ?", listOf(overrides.title) + where)
                }
                if (row.overrides.author != overrides.author) {
                    sql.execute("UPDATE books SET override_author = ? WHERE source_id = ? AND novel_url = ?", listOf(overrides.author) + where)
                }
            }
        }

        suspend fun show(record: SyncRecord.Category) {
            val queued = waiting(record.ref)
            // Deleted here: the service has not heard yet.
            if (queued.any { it is SyncEdit.DeleteCategory }) return
            val row = categoryRowOf(record.categoryId)?.let(::categoryRow)
            if (row == null) {
                sql.execute(
                    "INSERT INTO categories (name, sort_order, is_default, is_hidden) VALUES (?, ?, 0, ?)",
                    listOf(record.name, record.order.toLong(), if (record.hidden) 1L else 0L),
                )
                val localId = sql.query("SELECT last_insert_rowid()") { it.long(0)!! }.single()
                sql.execute("INSERT OR REPLACE INTO sync_category_rows (local_id, id) VALUES (?, ?)", listOf(localId, record.categoryId))
                // Its novels may have been stored before it, with no category to show.
                for (novel in records.novelsIn(record.categoryId)) show(novel)
                return
            }
            val waiting = queued.filterIsInstance<SyncEdit.PutCategory>()
            // Null for what stays. The row can hold a longer name than [row] says, and only a name that differs replaces it.
            val name = record.name.takeIf { it != row.name && waiting.none { edit -> edit.name != null } }
            val order = record.order.takeIf { it != row.order && waiting.none { edit -> edit.order != null } }
            val hidden = record.hidden.takeIf { it != row.hidden && waiting.none { edit -> edit.hidden != null } }
            if (name != null || order != null || hidden != null) {
                val flag = hidden?.let { if (it) 1L else 0L }
                // A hidden shelf is never where new books go: hiding the default category here takes the mark off, as the app does.
                sql.execute(
                    "UPDATE categories SET name = COALESCE(?, name), sort_order = COALESCE(?, sort_order), " +
                        "is_hidden = COALESCE(?, is_hidden), is_default = CASE WHEN ? = 1 THEN 0 ELSE is_default END WHERE id = ?",
                    listOf(name, order?.toLong(), flag, flag, row.localId),
                )
                // Hiding an existing shelf sends only the category. A pending move to an open
                // shelf can leave these books on different rows here, with no novel page to follow.
                if (hidden == true) for (novel in records.novelsIn(record.categoryId)) {
                    val source = ImportedBookIdentity.localSource(novel.sourceId, novel.novelUrl) ?: continue
                    sql.execute(
                        "UPDATE books SET category_id=? WHERE source_id=? AND novel_url=? AND NOT EXISTS " +
                            "(SELECT 1 FROM categories WHERE id=books.category_id AND is_hidden=1)",
                        listOf(row.localId, source, novel.novelUrl),
                    )
                }
            }
        }

        fun remove(record: SyncRecord.Category) {
            val row = sql.query("SELECT local_id FROM sync_category_rows WHERE id = ?", listOf(record.categoryId)) { it.long(0)!! }
                .firstOrNull() ?: return
            // What the app does when the user deletes a category.
            sql.execute("UPDATE books SET category_id = NULL WHERE category_id = ?", listOf(row))
            sql.execute("DELETE FROM categories WHERE id = ?", listOf(row))
            sql.execute("DELETE FROM sync_category_rows WHERE local_id = ?", listOf(row))
        }

        private fun hasUncollectedProgress(key: ChapterKey): Boolean = sql.query(
            "SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND field IN ('$PROGRESS', '$ENTERED') " +
                "AND source_id = ? AND novel_url = ? AND chapter_url = ? LIMIT 1",
            listOf(key.novel.sourceId, key.novel.url, key.url),
        ) { true }.isNotEmpty()

        private fun isNoted(key: ChapterKey, field: String): Boolean = sql.query(
            "SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND field = ? AND source_id = ? AND novel_url = ? AND chapter_url = ? LIMIT 1",
            listOf(field, key.novel.sourceId, key.novel.url, key.url),
        ) { true }.isNotEmpty()

        private fun hasPrivatePlace(key: ChapterKey): Boolean = key.url in privatePlaces.getOrPut(key.novel) {
            sql.query(
                "SELECT p.key FROM books b, json_each(b.metadata, '$.portableProgress') p WHERE b.source_id = ? AND b.novel_url = ? " +
                    "AND json_extract(p.value, '$.privatePlace') = 1", listOf(key.novel.sourceId, key.novel.url),
            ) { it.text(0)!! }.toHashSet()
        }

        /** [weighed] says that the [record] is later than what waits here of the same, and has the rest as it is here. */
        suspend fun show(
            record: SyncRecord.ChapterState, previous: SyncRecord.ChapterState? = null,
            removing: Boolean = false, replay: Boolean = false, weighed: Boolean = false,
        ) {
            // Outside the library a novel's chapters are not sync's to write. They are weighed when it enters.
            val key = libraryRow(record.novelId)?.takeIf { it !in entering } ?: return
            if (!exchange(sql, key).accepts(record) || record.chapterUrl !in chapterList(key)) return
            // A chapter this computer never had at this address: the record is of another edition's.
            if (isOfAnother(key, record.chapterUrl, record.chapterTitle, record.hlc)) return
            val chapter = ChapterKey(key, record.chapterUrl)
            if (!removing) sources.endDoubt(key, record.chapterUrl)
            val row = chapterRow(chapter)
            val waiting = if (weighed) emptyList()
                else queued(record.ref, novelId = record.novelId).first.filterIsInstance<SyncEdit.PutChapterState>()
            val pendingRead = replay && sql.query(
                "SELECT 1 FROM sync_changes WHERE source_id=? AND novel_url=? AND chapter_url=? AND field IN ('$NEW','$READ','$ASKED','$ENTERED')",
                listOf(key.sourceId, key.url, chapter.url),
            ) { true }.isNotEmpty()
            val read = if (pendingRead || waiting.any { it.read != null } || commandStands(chapter, record)) row.read else record.read
            // As the service has it, also when that is later or not at all: a restore can clear a first read.
            val firstReadAt = if (pendingRead || waiting.any { it.firstReadAt != null }) row.firstReadAt else record.firstReadAt
            val incomingProgress = normalizeProgressFraction(record.progress?.fraction)
            val waitingProgress = waiting.any { it.progress != null }
            val localWaits = waitingProgress || hasUncollectedProgress(chapter)
            val isOpen = chapter == open()
            val incognitoPlace = hasPrivatePlace(chapter)
            val kept = keptPlace(sql, chapter)
            val offer = if (removing) null else if (replay && !read) kept else PlaceRule.arrived(
                kept,
                PlaceArrival(
                    local = row.progress,
                    localWaits = localWaits,
                    readBefore = row.read,
                    readAfter = read,
                    known = previous.stampedPlace(),
                    arriving = record.stampedPlace(),
                    device = sync.state()?.deviceId.orEmpty(),
                    open = isOpen,
                    incognito = incognitoPlace,
                ),
                clock.wallMillis(),
            )
            if (read != row.read || firstReadAt != row.firstReadAt) writeReadState(chapter, read, firstReadAt)
            if (incomingProgress != null && !waitingProgress && incomingProgress != row.progress &&
                !(replay && (localWaits || incognitoPlace)) && !isNoted(chapter, ENTERED)) {
                writeChapterProgress(chapter, incomingProgress)
            }
            if (offer != kept) {
                keepPlace(sql, chapter, offer)
                written = true
            }
        }

        suspend fun show(stored: SyncRecord.Resume) {
            val key = libraryRow(stored.novelId)?.takeIf { it !in entering } ?: return
            val record = here(key, stored)
            if (!exchange(sql, key).accepts(record) || waiting(record.ref).any { it is SyncEdit.PutResume }) return
            val url = resumeUrl(record, key) ?: return
            val state = currentResumeState(sql, key) ?: return
            val isOwn = record.hlc.deviceId == sync.state()?.deviceId
            SyncedHistory.project(sql, key, url, record, exchange(sql, key))
            val latestLocal = latestOpenedAt(key)
            val localAt = maxOf(state.resumeOpenedAt ?: state.lastReadAt, latestLocal)
            if (isOwn) {
                if (state.resumeUrl == url) return
                if (state.resumeUrl != null && sql.deviceTime(record.hlc.wallMillis) <= localAt) return
            } else if (state.resumeUrl != null && latestLocal > sql.deviceTime(record.hlc.wallMillis)) {
                if (state.adopted && (state.serviceAt?.let { record.hlc.wallMillis >= it } ?: (sql.deviceTime(record.hlc.wallMillis) >= (state.resumeOpenedAt ?: 0L)))) {
                    if (writeResumeChapter(sql, key, url, sql.deviceTime(record.hlc.wallMillis), serviceAt = record.hlc.wallMillis, adopted = true)) written = true
                }
                return
            }
            if (writeResumeChapter(sql, key, url, sql.deviceTime(record.hlc.wallMillis), serviceAt = record.hlc.wallMillis, adopted = false)) written = true
        }

        /**
         * The chapter a resume names here. One of another edition's is not that chapter: Continue follows the one chapter
         * here that has its title, when that is more than a number.
         */
        private fun resumeUrl(record: SyncRecord.Resume, key: NovelKey): String? {
            val list = chapterList(key)
            val at = resolveChapterUrl(sql, record.novelId, key, record.chapterId, list.keys, exchange(sql, key))
                ?.takeUnless { isOfAnother(key, it, record.chapterTitle, record.hlc) }
            return at ?: sources.named(key, list.mapValues { it.value.title.orEmpty() }, record.chapterTitle)
        }

        suspend fun remove(record: SyncRecord.Resume) {
            val key = libraryRow(record.novelId)?.takeIf { it !in entering } ?: return
            if (!exchange(sql, key).accepts(record) || waiting(record.ref).any { it is SyncEdit.PutResume }) return
            val url = resolveChapterUrl(sql, record.novelId, key, record.chapterId, chapterList(key).keys, exchange(sql, key)) ?: return
            SyncedHistory.remove(sql, key)
            if (clearResumeChapter(sql, key, url)) written = true
            forgetRetraction(sql, record.novelId, "")
        }
    }

    internal companion object {
        /**
         * The time of what nobody knows the time of: the earliest first read the service takes. Everything with a real time
         * beats it, whoever signs in first.
         */
        internal const val UNKNOWN_TIME = EARLIEST_FIRST_READ

        /** Of `settings`: Continue followed the account's place in every book once after a complete pull, for the account that follows. */
        private const val FOLLOWS_ACCOUNT = "continue_follows_account:"

        /** Of `settings`: the newest opening in History when this computer last left sync. Only later ones were read signed out. */
        internal const val SIGNED_OUT_AT = "sync_signed_out_at"

        /**
         * Whether this computer has an opening of the book at [key] that the account has not taken: Continue follows the
         * account's place only without one. A claim that waits in the queue, was refused, is in a push not answered yet or
         * is held back for its chapter's link while that chapter is still the newest opening; an opening, or the book's entry into sync at sign-in, not collected yet; or
         * a newest opening of a chapter sync cannot carry. Incognito records no opening, so it counts neither way.
         */
        internal fun hasUnsentOpening(sql: SyncSql, key: NovelKey, novelId: String, guard: ChapterExchange): Boolean {
            val book = listOf(key.sourceId, key.url)
            if (sql.query("SELECT 1 FROM sync_outbox WHERE kind = ? AND record = ? LIMIT 1", listOf(RecordKind.RESUME.name, novelId)) { true }
                    .isNotEmpty()) return true
            if (sql.query(
                    "SELECT 1 FROM sync_changes WHERE source_id = ? AND novel_url = ? " +
                        "AND (kind = '$RESUME' OR (kind = '$NOVEL' AND field = '$ENTERED')) LIMIT 1", book,
                ) { true }.isNotEmpty()) return true
            val newest = sql.query(
                "SELECT chapter_url FROM opened_history WHERE source_id = ? AND novel_url = ? ORDER BY opened_at DESC, id DESC LIMIT 1", book,
            ) { it.text(0)!! }.firstOrNull() ?: return false
            // A held claim is unsent only until a later opening of another chapter replaces it: a hold may never be released.
            if (sql.query(
                    "SELECT 1 FROM chapter_holds WHERE source_id = ? AND novel_url = ? AND kind = 'edit' AND field = 'resume' " +
                        "AND chapter_url = ? LIMIT 1", book + newest,
                ) { true }.isNotEmpty()) return true
            val listed = sql.query(
                "SELECT 1 FROM books b, json_each(b.metadata, '$.chapters') c WHERE b.source_id = ? AND b.novel_url = ? " +
                    "AND json_extract(c.value, '$.url') = ? LIMIT 1", book + newest,
            ) { true }.isNotEmpty()
            return !listed || SyncLimits.url(newest) == null || !ImportedBookIdentity.syncsChapter(key, newest) || !guard.allows(newest)
        }

        const val PREFIX = "sync_capture_"

        /** Has the chapter at [url] weighed again against what sync holds: its record may have been about another chapter. */
        internal fun noteNew(sql: SyncSql, key: NovelKey, url: String) = note(sql, key, url, NEW)

        /** The reader said again what the chapter is marked as, which nothing that changes in it shows. */
        internal fun noteMarkedAgain(sql: SyncSql, key: ChapterKey) {
            if (syncing(sql, key.novel)) note(sql, key.novel, key.url, READ)
        }

        private fun note(sql: SyncSql, key: NovelKey, url: String, field: String) = sql.execute(
            "$NOTE SELECT '$CHAPTER', '$field', $NOW, ?, ?, ?, NULL WHERE EXISTS (SELECT 1 FROM books WHERE source_id = ? AND novel_url = ? AND favorite = 1)",
            listOf(key.sourceId, key.url, url, key.sourceId, key.url),
        )

        /** Has what the account holds of the book under old chapter numbers read by the next sync, if it is one that syncs. */
        internal fun numbersToRead(sql: SyncSql, key: NovelKey) {
            if (!syncing(sql, key)) return
            sql.execute(
                "$NOTE SELECT '$NOVEL', '$NUMBERS', $NOW, ?, ?, NULL, NULL WHERE NOT EXISTS (SELECT 1 FROM sync_changes " +
                    "WHERE field = '$NUMBERS' AND source_id = ? AND novel_url = ?)", listOf(key.sourceId, key.url, key.sourceId, key.url),
            )
        }

        /** What the account holds of the book under old chapter numbers, by the address of the chapter each record is about. */
        private fun numberedRecords(sql: SyncSql, key: NovelKey, novelId: String, sources: SourceChapters): Map<String, List<SyncRecord.ChapterState>> {
            if (!sources.hasMoved(key)) return emptyMap()
            val ids = sql.query("SELECT id, chapterUrl FROM sync_chapter_states WHERE novelId = ?", listOf(novelId)) { it.text(0)!! to it.text(1)!! }
                .filter { sources.isEarlier(key, it.second) }.map { it.first }
            return SyncRecords(sql).chapterStatesByIds(ids).values
                .mapNotNull { record -> sources.chapterOf(key, record)?.let { it to record } }.groupBy({ it.first }, { it.second })
        }

        /** Of what the account has of one chapter under several old numbers, the record with the last mark, with the time of that. */
        private fun lastMark(sql: SyncSql, all: List<SyncRecord.ChapterState>) = all.mapNotNull { marked(sql, it) }.maxByOrNull { it.hlc }

        private fun marked(sql: SyncSql, record: SyncRecord.ChapterState) = SourceChapters.markedAt(sql, record)?.let { record.copy(hlc = it) }

        /** The same for the last place. "Unread" says that there is none. */
        private fun lastPlace(sql: SyncSql, all: List<SyncRecord.ChapterState>): Pair<SyncRecord.ChapterState, Double>? = all.mapNotNull { record ->
            normalizeProgressFraction(record.progress?.fraction)?.takeIf { SourceChapters.isPlaced(sql, record) }?.let { record to it }
        }.maxByOrNull { it.first.hlc }

        /**
         * The file of a source book came, and the account has what was read of it under old chapter numbers: chapters nobody
         * read here show that at once. The next sync weighs all of them ([Pass.readNumbers]).
         */
        internal fun takeNumbered(sql: SyncSql, key: NovelKey, automatic: Boolean = false) {
            if (!syncing(sql, key)) return
            val novelId = syncNovelId(key)!!
            val sources = SourceChapters(sql)
            val listed = sources.listed(key)
            val here = (listOf("reading_states", "chapter_progress").flatMap { table ->
                sql.query("SELECT chapter_url FROM $table WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) { it.text(0)!! }
            }).toHashSet()
            val before = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
            val taken = numberedRecords(sql, key, novelId, sources).mapNotNull { (url, all) ->
                if (url !in listed || url in here || sources.decision(key, url) != null) return@mapNotNull null
                val mark = lastMark(sql, all)
                val placed = lastPlace(sql, all)
                if (mark != null) writeReadState(sql, ChapterKey(key, url), mark.read, all.mapNotNull { it.firstReadAt }.minOrNull())
                placed?.second?.takeIf { it > 0.0 }?.let { writeChapterProgress(sql, ChapterKey(key, url), it) }
                sources.decided(key, url, SourceChapters.Decision(mark?.hlc, placed?.first?.hlc?.takeIf { placed.second > 0.0 }, url))
                url
            }
            sql.execute("DELETE FROM sync_changes WHERE id > ? AND kind = '$CHAPTER'", listOf(before))
            for (url in taken) noteNew(sql, key, url)
            takeSyncedResume(sql, key, listed, ChapterExchange(sql, key), automatic)
            if (!automatic) followAtOnce(sql, key)
        }

        /** The book has moved, and what the account's place in it means is known now: Continue does not wait for the next sync. */
        private fun followAtOnce(sql: SyncSql, key: NovelKey) {
            val mirror = DesktopLibraryMirror()
            val database = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = block(sql)
            }
            runBlocking {
                SqlSyncStore(database).transaction {
                    // An opening made outside the library, or while signed out, has its say first, at the next pull.
                    if (!mirror.settled(this) || OutsideLibrary.has(sql, key) || SignIns.has(sql, key.sourceId, key.url)) return@transaction
                    val state = state() ?: return@transaction
                    mirror.Pass(sql, this, emptyMap()).followAccount(key, state.deviceId, state.account)
                }
            }
        }

        internal fun rememberRemoval(sql: SyncSql, key: NovelKey) {
            val id = syncNovelId(key) ?: return
            if (sql.query("SELECT 1 FROM sync_novels WHERE id=?", listOf(id)) { true }.isNotEmpty()) markReturning(sql, key)
        }

        private fun markReturning(sql: SyncSql, key: NovelKey) {
            sql.execute("INSERT OR REPLACE INTO sync_reentry(source_id,novel_url) VALUES (?,?)", listOf(key.sourceId, key.url))
        }

        internal fun returning(sql: SyncSql, key: NovelKey): Boolean = sql.query(
            "SELECT 1 FROM sync_reentry WHERE source_id=? AND novel_url=? AND repair=0", listOf(key.sourceId, key.url),
        ) { true }.isNotEmpty()

        private fun forgetRetraction(sql: SyncSql, id: String, url: String) {
            sql.execute("DELETE FROM sync_retractions WHERE novel_id=? AND chapter_url=?", listOf(id, url))
        }

        /** Already under LocalLibrary's transaction. Use the store's own outbox decoder without
         * collecting unrelated edits or opening a second connection. */
        private fun urlOf(sources: SourceChapters, key: NovelKey, kept: KeptPlace): String? =
            if (sources.isEarlier(key, kept.url)) sources.chapterAt(key, kept.url, kept.title, null, NumberingApp.COMPUTER) else kept.url

        /**
         * The book at [key] came back. Where the reader moved while it was out of the library is weighed as what was read of
         * a book before it came in ([Pass.sayBefore]), and nothing the account has takes its place before that. So is what was
         * noted before the book left and has not gone yet ([waitsOutside]).
         */
        internal fun noteMovedOutside(sql: SyncSql, key: NovelKey) {
            if (!syncing(sql, key)) return
            val sources = SourceChapters(sql)
            val before = RetainedPlaces.of(sql, key).mapNotNull { kept -> urlOf(sources, key, kept)?.let { it to kept.fraction } }.groupBy({ it.first }, { it.second })
            val since = OutsideLibrary.since(sql, key)
            val moved = sql.query(
                """SELECT p.chapter_url, p.fraction, h.opened_at FROM chapter_progress p LEFT JOIN opened_history h
                   ON h.source_id = p.source_id AND h.novel_url = p.novel_url AND h.chapter_url = p.chapter_url
                   WHERE p.source_id = ? AND p.novel_url = ? AND p.fraction > 0""", listOf(key.sourceId, key.url),
            ) { Triple(it.text(0)!!, it.double(1)!!, it.long(2)) }.filter { (url, fraction, openedAt) ->
                before[url]?.none { kotlin.math.abs(it - fraction) < 1e-6 } ?: (since != null && openedAt != null && openedAt > since)
            }
            val unsent = sql.query(
                "SELECT DISTINCT chapter_url FROM sync_changes WHERE kind = '$CHAPTER' AND source_id = ? AND novel_url = ? AND chapter_url IS NOT NULL",
                listOf(key.sourceId, key.url),
            ) { it.text(0)!! }
            // What changed again meanwhile does not go with the time it had before: a place is dated as one made outside.
            // A mark was given its time as it was made ([markedOutside]).
            for ((url, _, _) in moved) sql.execute(
                "DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$PROGRESS' AND source_id = ? AND novel_url = ? AND chapter_url = ?",
                listOf(key.sourceId, key.url, url),
            )
            for (url in moved.map { it.first } + unsent) note(sql, key, url, ENTERED)
        }

        /** The reader marked the [chapter] at [at], with its book out of the library: a mark from before, which still waits, gives way. */
        internal fun markedOutside(sql: SyncSql, chapter: ChapterKey, read: Boolean, at: Long) {
            val of = listOf(chapter.novel.sourceId, chapter.novel.url, chapter.url)
            val waiting = "kind = '$CHAPTER' AND field IN ('$NEW', '$READ', '$ASKED') AND source_id = ? AND novel_url = ? AND chapter_url = ?"
            if (sql.query("SELECT 1 FROM sync_changes WHERE $waiting LIMIT 1", of) { true }.isEmpty()) return
            sql.execute("UPDATE sync_changes SET field = '$READ', at = ? WHERE $waiting", listOf(at) + of)
            sql.execute("INSERT OR REPLACE INTO sync_read_requests VALUES (?, ?, ?, ?, ?)", of + listOf(if (read) 1L else 0L, at))
        }

        /**
         * In SQL, whether a note (a row of `sync_changes`, under the name [row]) is of a chapter of a book that left the
         * library before the note was collected. Sync sends nothing of such a book: the note waits for its return.
         */
        internal fun waitsOutside(row: String = "sync_changes") = "($row.kind = '$CHAPTER' AND EXISTS (SELECT 1 FROM sync_reentry r " +
            "JOIN books b ON b.source_id = r.source_id AND b.novel_url = r.novel_url WHERE r.source_id = $row.source_id " +
            "AND r.novel_url = $row.novel_url AND r.repair = 0 AND b.favorite = 0))"

        internal fun restoreMembership(sql: SyncSql, key: NovelKey, active: ChapterKey?) {
            if (!returning(sql, key)) return
            val mirror = DesktopLibraryMirror(open = { active })
            val database = object : SyncSqlDatabase {
                override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = block(sql)
            }
            runBlocking {
                SqlSyncStore(database).transaction {
                    if (!mirror.settled(this)) return@transaction
                    val before = mirror.lastNote(sql)
                    mirror.Pass(sql, this, emptyMap()).project(key, repair = false, immediate = true)
                    sql.execute("DELETE FROM sync_changes WHERE id>? AND field!='$ASKED'", listOf(before))
                }
            }
        }

        private const val NOVEL = "novel"
        private const val CATEGORY = "category"
        private const val CHAPTER = "chapter"

        // What a note says of a book's row.
        private const val MEMBERSHIP = "membership"
        internal const val IN_CATEGORY = "category"
        private const val RATING = "rating"
        private const val OVERRIDES = "overrides"

        /** The book's chapter list changed. */
        private const val CHAPTERS = "chapters"

        /**
         * The book had no chapter list, and now has one: a novel from another device whose source was
         * opened here. Its chapters take what sync knows at once, not with the next reading session.
         */
        private const val LISTED = "listed"

        /** The novel is in the library and sync has not weighed its row yet. Of a chapter: what was read of it before that. */
        private const val ENTERED = "entered"

        /** A book in the library is gone from this key: deleted, or moved to another key. */
        private const val LEFT = "left"

        // Of a category's row: made, changed or deleted.
        private const val CHANGED = "changed"

        // Of a chapter's read state: it changed, or it is one sync has not seen.
        private const val READ = "read"

        /** Of a chapter's read state: a command of the user's stands against an older mark that came after it. */
        private const val ASKED = "asked"

        // A whole-book unread command on an unscrolled chapter may change no read flag.
        private const val RESTART = "restart"

        /** How long a command stands: a device that was away for longer than this can undo it. */
        private const val REQUEST_MILLIS = PlaceRule.KEEP_MILLIS

        /** A request from a clock further ahead than this is ignored and forgotten. */
        private const val SAME_MOMENT = 60_000L

        /** A chapter's end is reached and marked within this. */
        private const val ONE_ACT = 1_000L
        private const val NEW = "new"

        /** Of a chapter read here: the source may have renamed it. */
        private const val LABEL = "label"

        /** The reader's in-chapter progress changed meaningfully. */
        internal const val PROGRESS = "progress"

        /** The book has a chapter to resume it at. */
        private const val RESUME = "resume"

        /** Of a resume: the reader opened another chapter. */
        private const val OPENED = "opened"

        /**
         * Of a chapter or a resume: sync may lack its label or resume, as an older version or a novel that
         * entered left it. Weighed only once sync holds all the account has.
         */
        internal const val BACKFILL = "backfill"

        /** Of a novel: the account may hold something under the numbers that earlier versions gave its chapters. */
        private const val NUMBERS = "numbers"

        /** The book `b` has a chapter in this computer's history. */
        private const val HAS_HISTORY =
            "EXISTS (SELECT 1 FROM opened_history h WHERE h.source_id = b.source_id AND h.novel_url = b.novel_url)"

        /** What an empty category name is read as. */
        private const val NO_NAME = " "

        /** The highest order the service takes for a category. */
        private const val MAX_ORDER = 10_000L

        /** Epoch milliseconds, in SQL. */
        private const val NOW = "CAST((julianday('now') - 2440587.5) * 86400000.0 + 0.5 AS INTEGER)"

        private const val NOTE = "INSERT INTO sync_changes (kind, field, at, source_id, novel_url, chapter_url, category_id)"

        /** The notes of one row. `IS`, because what a row has no use for is NULL. */
        private const val SAME_ROW = "kind IS ? AND source_id IS ? AND novel_url IS ? AND chapter_url IS ? AND category_id IS ?"

        /**
         * A book row that syncs, in SQL: of a source, or an imported book keyed by its file.
         * [ImportedBookIdentity.wireSource] checks the URL in full; this only has to let no synced row through.
         */
        private fun synced(row: String = "") =
            "(${row}source_id != $ANDROID_LOCAL_SOURCE_ID OR ${row}novel_url GLOB 'epub:sha256:*' OR ${row}novel_url GLOB 'txt:sha256:*')"

        private fun note(kind: String, field: String, row: String, chapter: String = "NULL", category: String = "NULL", where: String = "") =
            if (row == "NULL") "$NOTE SELECT '$kind', '$field', $NOW, NULL, NULL, $chapter, $category$where;"
            else "$NOTE SELECT '$kind', '$field', $NOW, $row.source_id, $row.novel_url, $chapter, $category$where;"

        /** The columns 1 to 3 of a read state [row]: whether it has a mark of incognito, the first read before that, and its URL. */
        private fun markOf(row: String) = "m.source_id, m.first_read_at, $row.chapter_url FROM reading_states $row " +
            "LEFT JOIN incognito_read_marks m ON m.source_id = $row.source_id AND m.novel_url = $row.novel_url AND m.chapter_url = $row.chapter_url"

        /** The chapter of [row] was finished in incognito, and that is why it is read here. */
        private fun incognitoRead(row: String, more: String = "") = "EXISTS (SELECT 1 FROM incognito_read_marks m " +
            "WHERE m.source_id = $row.source_id AND m.novel_url = $row.novel_url AND m.chapter_url = $row.chapter_url$more)"

        /** The same of one never read before that either: there is nothing to say of it. */
        private fun unknownRead(row: String) = incognitoRead(row, " AND m.first_read_at IS NULL")

        /** Whether what the row says may have been meant for another chapter: that stays on this computer. */
        private fun doubted(row: String) = "EXISTS (SELECT 1 FROM numbered_marks d WHERE d.source_id = $row.source_id " +
            "AND d.novel_url = $row.novel_url AND d.chapter_url = $row.chapter_url AND d.app = '$DOUBTED')"

        private fun read(row: String) = "(json_extract($row.state, '$.value.status') = 'READ')"
        private fun firstRead(row: String) = "json_extract($row.state, '$.value.firstReadAt')"

        private val OF_LIBRARY_BOOK =
            "EXISTS (SELECT 1 FROM books b WHERE b.source_id = NEW.source_id AND b.novel_url = NEW.novel_url " +
                "AND b.favorite = 1 AND ${synced("b.")})"

        /**
         * Each trigger appends a note and does nothing else. A trigger fires on a statement that
         * names its column even when the value stays, so each one checks that something changed.
         */
        val TRIGGERS: Map<String, String> = mapOf(
            "novel_added" to "AFTER INSERT ON books WHEN NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, MEMBERSHIP, "NEW")} END",
            "novel_membership" to "AFTER UPDATE OF favorite ON books WHEN OLD.favorite != NEW.favorite AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, MEMBERSHIP, "NEW")} END",
            "novel_category" to "AFTER UPDATE OF category_id ON books " +
                "WHEN OLD.category_id IS NOT NEW.category_id AND NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, IN_CATEGORY, "NEW")} END",
            "novel_rating" to "AFTER UPDATE OF user_rating ON books " +
                "WHEN OLD.user_rating IS NOT NEW.user_rating AND NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, RATING, "NEW")} END",
            "novel_overrides" to "AFTER UPDATE OF override_title, override_author ON books " +
                "WHEN (OLD.override_title IS NOT NEW.override_title OR OLD.override_author IS NOT NEW.override_author) " +
                "AND NEW.favorite = 1 AND ${synced("NEW.")} " +
                "BEGIN ${note(NOVEL, OVERRIDES, "NEW")} END",
            // New chapters have no row of their own: the chapter list is compared instead.
            "novel_chapters" to "AFTER UPDATE OF metadata ON books WHEN NEW.favorite = 1 AND ${synced("NEW.")} " +
                "AND json_extract(OLD.metadata, '$.chapters') IS NOT json_extract(NEW.metadata, '$.chapters') " +
                "BEGIN $NOTE SELECT '$NOVEL', CASE WHEN IFNULL(json_array_length(OLD.metadata, '$.chapters'), 0) = 0 " +
                "THEN '$LISTED' ELSE '$CHAPTERS' END, $NOW, NEW.source_id, NEW.novel_url, NULL, NULL; END",
            // The row names another novel now: the one it was leaves, the one it is enters.
            "novel_moved" to "AFTER UPDATE OF source_id, novel_url ON books " +
                "WHEN OLD.source_id != NEW.source_id OR OLD.novel_url != NEW.novel_url BEGIN " +
                note(NOVEL, LEFT, "OLD", where = " WHERE OLD.favorite = 1 AND ${synced("OLD.")}") + " " +
                note(NOVEL, MEMBERSHIP, "NEW", where = " WHERE NEW.favorite = 1 AND ${synced("NEW.")}") + " END",
            "novel_removed" to "AFTER DELETE ON books WHEN OLD.favorite = 1 AND ${synced("OLD.")} " +
                "BEGIN ${note(NOVEL, LEFT, "OLD")} END",
            "category_added" to "AFTER INSERT ON categories BEGIN ${note(CATEGORY, CHANGED, "NULL", category = "NEW.id")} END",
            "category_changed" to "AFTER UPDATE OF name, sort_order, is_hidden ON categories " +
                "WHEN OLD.name != NEW.name OR OLD.sort_order != NEW.sort_order OR OLD.is_hidden != NEW.is_hidden " +
                "BEGIN ${note(CATEGORY, CHANGED, "NULL", category = "NEW.id")} END",
            "category_removed" to "AFTER DELETE ON categories BEGIN ${note(CATEGORY, CHANGED, "NULL", category = "OLD.id")} END",
            // A row made with read state already in it: a restore, or a reader's first command.
            "chapter_added" to "AFTER INSERT ON reading_states WHEN $OF_LIBRARY_BOOK " +
                "AND (${read("NEW")} OR ${firstRead("NEW")} IS NOT NULL) AND NOT ${unknownRead("NEW")} " +
                "BEGIN ${note(CHAPTER, NEW, "NEW", chapter = "NEW.chapter_url")} END",
            "chapter_read" to "AFTER UPDATE OF state ON reading_states " +
                "WHEN (${read("OLD")} != ${read("NEW")} OR ${firstRead("OLD")} IS NOT ${firstRead("NEW")}) AND $OF_LIBRARY_BOOK " +
                "AND NOT ${incognitoRead("NEW")} " +
                "BEGIN ${note(CHAPTER, READ, "NEW", chapter = "NEW.chapter_url")} END",
            // Under another URL or novel it is another chapter to sync.
            "chapter_moved" to "AFTER UPDATE OF source_id, novel_url, chapter_url ON reading_states " +
                "WHEN (OLD.source_id != NEW.source_id OR OLD.novel_url != NEW.novel_url OR OLD.chapter_url != NEW.chapter_url) " +
                "AND $OF_LIBRARY_BOOK AND NOT ${unknownRead("NEW")} BEGIN ${note(CHAPTER, NEW, "NEW", chapter = "NEW.chapter_url")} END",
            // In-chapter reading progress (non-incognito only): coalesced to one pending note per chapter.
            "chapter_progress_added" to "AFTER INSERT ON chapter_progress WHEN $OF_LIBRARY_BOOK " +
                "BEGIN DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$PROGRESS' " +
                "AND source_id = NEW.source_id AND novel_url = NEW.novel_url AND chapter_url = NEW.chapter_url; " +
                "${note(CHAPTER, PROGRESS, "NEW", chapter = "NEW.chapter_url")} END",
            "chapter_progress_changed" to "AFTER UPDATE OF fraction ON chapter_progress " +
                "WHEN OLD.fraction != NEW.fraction AND $OF_LIBRARY_BOOK " +
                "BEGIN DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$PROGRESS' " +
                "AND source_id = NEW.source_id AND novel_url = NEW.novel_url AND chapter_url = NEW.chapter_url; " +
                "${note(CHAPTER, PROGRESS, "NEW", chapter = "NEW.chapter_url")} END",
            "chapter_progress_moved" to "AFTER UPDATE OF source_id, novel_url, chapter_url ON chapter_progress " +
                "WHEN (OLD.source_id != NEW.source_id OR OLD.novel_url != NEW.novel_url OR OLD.chapter_url != NEW.chapter_url) " +
                "AND $OF_LIBRARY_BOOK BEGIN DELETE FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$PROGRESS' " +
                "AND source_id = NEW.source_id AND novel_url = NEW.novel_url AND chapter_url = NEW.chapter_url; " +
                "${note(CHAPTER, PROGRESS, "NEW", chapter = "NEW.chapter_url")} END",
            // The reader opened a chapter: the history takes it, first or again. It records nothing in incognito.
            "chapter_opened" to "AFTER INSERT ON opened_history WHEN $OF_LIBRARY_BOOK " +
                "BEGIN ${note(RESUME, OPENED, "NEW", chapter = "NEW.chapter_url")} END",
            "chapter_reopened" to "AFTER UPDATE OF opened_at ON opened_history WHEN OLD.opened_at IS NOT NEW.opened_at " +
                "AND $OF_LIBRARY_BOOK BEGIN ${note(RESUME, OPENED, "NEW", chapter = "NEW.chapter_url")} END",
        ).mapKeys { PREFIX + it.key }

        /**
         * Writes a chapter's read state as the app's reading-state protocol stores it, under a new
         * intent revision: a command or reader bound to the old one is stale and prepares again.
         *
         * A chapter read in incognito only stays read here when sync says it is not: that is no answer to a mark
         * sync never heard of. When sync says that it is read, it is read as any other.
         */
        private fun writeReadState(sql: SyncSql, key: ChapterKey, read: Boolean, firstReadAt: Long?) {
            val where = "WHERE source_id = ? AND novel_url = ? AND chapter_url = ?"
            val args = listOf(key.novel.sourceId, key.novel.url, key.url)
            if (sql.query("SELECT 1 FROM incognito_read_marks $where", args) { true }.isNotEmpty()) {
                if (!read) {
                    sql.execute("UPDATE incognito_read_marks SET first_read_at = ? $where", listOf(firstReadAt) + args)
                    return
                }
                sql.execute("DELETE FROM incognito_read_marks $where", args)
            }
            val old = sql.query("SELECT state FROM reading_states $where", args) {
                runCatching { decodeReadingStateRecord(it.text(0)!!) }.getOrNull()
            }.firstOrNull()
            val value = ReadingCompletionState(key, if (read) ReadStatus.READ else ReadStatus.UNREAD, firstReadAt)
            val record = old?.copy(intentRevision = old.intentRevision + 1, value = value, visual = null, audio = null)
                ?: ReadingStateRecord(UUID.randomUUID().toString(), 0, value)
            sql.execute(
                "INSERT INTO reading_states VALUES (?, ?, ?, ?) ON CONFLICT(source_id, novel_url, chapter_url) DO UPDATE SET state = excluded.state",
                args + encodeReadingStateRecord(record),
            )
        }

        /**
         * Writes a synced chapter progress fraction into `chapter_progress`, updates `books.metadata`
         * (`portableProgress` and fallback flag on any stale local `position` for the same chapter),
         * and clears any stale local `reading_checkpoints` anchor while keeping the session binding
         * intact so an active reader session is never revoked.
         */
        private fun writeChapterProgress(sql: SyncSql, key: ChapterKey, fraction: Double) {
            val args = listOf(key.novel.sourceId, key.novel.url, key.url)
            sql.execute(
                "INSERT INTO chapter_progress (source_id, novel_url, chapter_url, fraction) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT(source_id, novel_url, chapter_url) DO UPDATE SET fraction = excluded.fraction",
                args + fraction,
            )
            val raw = sql.query("SELECT metadata FROM books WHERE source_id = ? AND novel_url = ?", listOf(key.novel.sourceId, key.novel.url)) {
                it.text(0)
            }.firstOrNull() ?: return
            val root = JSONObject(raw)
            val incognitoOn = sql.query("SELECT value FROM settings WHERE name = 'record_opened_history'") { it.text(0) }.firstOrNull() == "0"
            val portable = root.optJSONObject("portableProgress") ?: JSONObject().also { root.put("portableProgress", it) }
            val existingPortable = portable.optJSONObject(key.url)
            // Keep an active incognito session's private place untouched on disk.
            if (!incognitoOn || existingPortable?.optBoolean("privatePlace", false) != true) {
                clearCheckpoint(sql, args)
                portable.put(key.url, JSONObject().put("fraction", fraction))
                root.optJSONObject("position")?.takeIf { it.optString("chapterUrl") == key.url }?.let { pos ->
                    pos.put("paragraph", 0).put("offset", 0).put("portableFallback", true)
                }
                sql.execute(
                    "UPDATE books SET metadata = ? WHERE source_id = ? AND novel_url = ?",
                    listOf(root.toString(), key.novel.sourceId, key.novel.url),
                )
            }
        }

        private fun clearCheckpoint(sql: SyncSql, args: List<Any>) {
            // Keep any active session binding intact; reset sequence and clear anchor (decodeReadingCheckpoint
            // requires sequence == 0 when anchor == null) so an active session can keep committing while the
            // next open restores cleanly to the synced fraction.
            sql.query("SELECT state FROM reading_checkpoints WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", args) {
                runCatching { decodeReadingCheckpoint(it.text(0)!!) }.getOrNull()
            }.firstOrNull()?.takeIf { it.anchor != null }?.let { checkpoint ->
                sql.execute(
                    "UPDATE reading_checkpoints SET state = ? WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
                    listOf(encodeReadingCheckpoint(checkpoint.copy(sequence = 0L, anchor = null))) + args,
                )
            }
        }

        private fun clearChapterProgress(sql: SyncSql, key: ChapterKey) {
            // Reset the public anchor through the normal binding-preserving writer.
            writeChapterProgress(sql, key, 0.0)
            val args = listOf(key.novel.sourceId, key.novel.url)
            sql.execute("DELETE FROM chapter_progress WHERE source_id=? AND novel_url=? AND chapter_url=?", args + key.url)
            val root = JSONObject(sql.query("SELECT metadata FROM books WHERE source_id=? AND novel_url=?", args) { it.text(0)!! }.single())
            root.optJSONObject("portableProgress")?.remove(key.url)
            if (root.optJSONObject("position")?.optString("chapterUrl") == key.url) root.remove("position")
            sql.execute("UPDATE books SET metadata=? WHERE source_id=? AND novel_url=?", listOf(root.toString()) + args)
        }

        private data class ResumeState(
            val resumeUrl: String?,
            val lastReadAt: Long,
            val resumeOpenedAt: Long?,
            val adopted: Boolean,
            val serviceAt: Long?,
        )

        private fun currentResumeState(sql: SyncSql, key: NovelKey): ResumeState? {
            val raw = sql.query("SELECT metadata FROM books WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
                it.text(0)
            }.firstOrNull() ?: return null
            val root = JSONObject(raw)
            val resume = if (root.isNull("resumeChapterUrl")) null else root.optString("resumeChapterUrl").takeIf(String::isNotEmpty)
            val resumeOpenedAt = if (root.has("resumeOpenedAt") && !root.isNull("resumeOpenedAt")) root.getLong("resumeOpenedAt") else null
            return ResumeState(
                resumeUrl = resume,
                lastReadAt = root.optLong("lastReadAt", 0L),
                resumeOpenedAt = resumeOpenedAt,
                adopted = root.optBoolean("resumeAdopted", false),
                serviceAt = if (root.isNull("resumeServiceAt")) null else root.getLong("resumeServiceAt"),
            )
        }

        private fun clearAdoptedResumeFlag(sql: SyncSql, key: NovelKey) {
            val raw = sql.query("SELECT metadata FROM books WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
                it.text(0)
            }.firstOrNull() ?: return
            val root = JSONObject(raw)
            if (!root.optBoolean("resumeAdopted", false)) return
            root.remove("resumeAdopted")
            sql.execute(
                "UPDATE books SET metadata = ? WHERE source_id = ? AND novel_url = ?",
                listOf(root.toString(), key.sourceId, key.url),
            )
        }

        internal fun noteUnreadRestart(sql: SyncSql, key: ChapterKey, at: Long) {
            if (!syncing(sql, key.novel)) return
            sql.execute("$NOTE VALUES ('$CHAPTER', '$RESTART', ?, ?, ?, ?, NULL)",
                listOf(at, key.novel.sourceId, key.novel.url, key.url))
        }

        /**
         * An unscrolled direct open is also all unread. Only a later unread stamp can retire it.
         * A local open can already be in History while Resume still points to an older opening.
         * Check both stored fractions and the finer viewport, since sync coalesces small changes.
         */
        internal fun canRestartUnread(sql: SyncSql, key: NovelKey, at: Long, resumeAt: Long): Boolean {
            if (at <= resumeAt) return false
            // Our own confirmed Resume has no sync_history row, and can be stamped slightly later.
            val confirmed = syncNovelId(key)?.let { SyncRecords(sql).resume(it) }?.takeIf(ChapterExchange(sql, key)::accepts)
            if (confirmed != null && at <= sql.deviceTime(confirmed.hlc.wallMillis)) return false
            val args = listOf(key.sourceId, key.url)
            return sql.query(
                """SELECT 1 WHERE
                    EXISTS (SELECT 1 FROM opened_history WHERE source_id=? AND novel_url=? AND opened_at>=?)
                    OR EXISTS (SELECT 1 FROM sync_history WHERE source_id=? AND novel_url=? AND opened_at>=?)
                    OR EXISTS (SELECT 1 FROM chapter_progress WHERE source_id=? AND novel_url=? AND fraction>0 AND fraction<1 AND chapter_url NOT GLOB 'absent:*')
                    OR EXISTS (SELECT 1 FROM books b, json_each(b.metadata,'$.portableProgress') p
                        WHERE b.source_id=? AND b.novel_url=? AND json_extract(p.value,'$.fraction')>0
                        AND json_extract(p.value,'$.fraction')<1 AND p.key NOT GLOB 'absent:*')""",
                args + at + args + at + args + args,
            ) { true }.isEmpty()
        }

        private fun writeResumeChapter(
            sql: SyncSql,
            key: NovelKey,
            chapterUrl: String,
            atMillis: Long,
            adopted: Boolean = false,
            serviceAt: Long? = null,
            preserveLastRead: Boolean = false,
        ): Boolean {
            val raw = sql.query("SELECT metadata FROM books WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
                it.text(0)
            }.firstOrNull() ?: return false
            val root = JSONObject(raw)
            val currentResume = if (root.isNull("resumeChapterUrl")) null else root.optString("resumeChapterUrl").takeIf(String::isNotEmpty)
            if (root.has("unreadResetAt") && atMillis < root.getLong("unreadResetAt")) return false
            val currentLastRead = root.optLong("lastReadAt", 0L)
            val currentResumeOpenedAt = if (root.has("resumeOpenedAt") && !root.isNull("resumeOpenedAt")) root.getLong("resumeOpenedAt") else null
            val currentAdopted = root.optBoolean("resumeAdopted", false)
            // Nobody knows when an opening of the account without a time was made: that is no reading to show.
            val nextLastRead = if (preserveLastRead || (serviceAt != null && serviceAt <= UNKNOWN_TIME)) currentLastRead
                else if (!root.isNull("resumeServiceAt") && currentResumeOpenedAt == currentLastRead)
                atMillis else maxOf(currentLastRead, atMillis)
            if (currentResume == chapterUrl && currentResumeOpenedAt == atMillis && currentAdopted == adopted && nextLastRead == currentLastRead) {
                return false
            }
            root.put("resumeChapterUrl", chapterUrl)
            root.put("resumeOpenedAt", atMillis)
            root.put("resumeServiceAt", serviceAt)
            if (adopted) root.put("resumeAdopted", true) else root.remove("resumeAdopted")
            root.put("lastReadAt", nextLastRead)
            sql.execute(
                "UPDATE books SET metadata = ? WHERE source_id = ? AND novel_url = ?",
                listOf(root.toString(), key.sourceId, key.url),
            )
            return true
        }

        private fun clearResumeChapter(sql: SyncSql, key: NovelKey, chapterUrl: String): Boolean {
            val raw = sql.query("SELECT metadata FROM books WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
                it.text(0)
            }.firstOrNull() ?: return false
            val root = JSONObject(raw)
            val currentResume = if (root.isNull("resumeChapterUrl")) null else root.optString("resumeChapterUrl").takeIf(String::isNotEmpty)
            if (currentResume != chapterUrl) return false
            root.remove("resumeChapterUrl")
            root.remove("resumeOpenedAt")
            root.remove("resumeServiceAt")
            root.remove("resumeAdopted")
            sql.execute(
                "UPDATE books SET metadata = ? WHERE source_id = ? AND novel_url = ?",
                listOf(root.toString(), key.sourceId, key.url),
            )
            return true
        }

        private fun resolveChapterUrl(
            sql: SyncSql,
            novelId: String,
            key: NovelKey,
            chapterId: String,
            listedUrls: Collection<String>,
            guard: ChapterExchange,
        ): String? {
            if (listedUrls.isEmpty()) return null
            val listed = if (listedUrls is Set<String>) listedUrls else listedUrls.toHashSet()
            val fromState = sql.query(
                "SELECT chapterUrl FROM sync_chapter_states WHERE id = ? AND novelId = ?",
                listOf(chapterId, novelId),
            ) { it.text(0) }.firstOrNull()
            if (fromState != null && fromState in listed && SyncIds.chapterId(novelId, fromState) == chapterId && guard.allows(fromState)) return fromState
            return listedUrls.firstOrNull { url ->
                SyncLimits.url(url) != null && ImportedBookIdentity.syncsChapter(key, url) && SyncIds.chapterId(novelId, url) == chapterId && guard.allows(url)
            }
        }

        private fun SyncRecord.ChapterState?.stampedPlace(): StampedPlace? =
            this?.progress?.fraction?.let(::normalizeProgressFraction)?.let { StampedPlace(it, hlc) }

        internal fun keptPlace(sql: SyncSql, key: ChapterKey): PlaceOffer? = sql.query(
            "SELECT fraction, kept_at FROM kept_places WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(key.novel.sourceId, key.novel.url, key.url),
        ) { row ->
            val fraction = row.double(0)
            if (fraction == null) PlaceOffer.Finished(row.long(1)!!) else PlaceOffer.Further(fraction, row.long(1)!!)
        }.firstOrNull()

        internal fun keepPlace(sql: SyncSql, key: ChapterKey, offer: PlaceOffer?) {
            val where = listOf(key.novel.sourceId, key.novel.url, key.url)
            if (offer == null) {
                sql.execute("DELETE FROM kept_places WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", where)
                return
            }
            val fraction = (offer as? PlaceOffer.Further)?.fraction
            sql.execute(
                "INSERT OR REPLACE INTO kept_places (source_id, novel_url, chapter_url, fraction, kept_at) VALUES (?, ?, ?, ?, ?)",
                where + listOf<Any?>(fraction, offer.keptAt),
            )
        }

        internal fun resolveResumeUrl(sql: SyncSql, key: NovelKey, record: SyncRecord.Resume,
            guard: ChapterExchange = ChapterExchange(sql, key)): String? {
            if (!guard.accepts(record)) return null
            val here = SourceChapters(sql).here(key, record)
            val urls = sql.query(
                "SELECT json_extract(c.value, '$.url') FROM books b, json_each(b.metadata, '$.chapters') c " +
                    "WHERE b.source_id = ? AND b.novel_url = ? ORDER BY c.key",
                listOf(key.sourceId, key.url),
            ) { it.text(0) }.filterNotNull()
            return resolveChapterUrl(sql, record.novelId, key, here.chapterId, urls, guard)
        }

        /**
         * Writes the places held back while their chapter was open ([Pass]), except for [open]. Reading that
         * went on here after one came is newer, waits to be sent and stays. Returns whether any was written.
         * With [notes], what that wrote is not left noted as a change made here.
         */
        internal suspend fun releaseHeldPlaces(sql: SyncSql, sync: SyncTransaction, open: ChapterKey?, notes: Boolean = true,
            guards: MutableMap<NovelKey, ChapterExchange> = hashMapOf()): Boolean {
            val held = sql.query("SELECT source_id, novel_url, chapter_url FROM sync_held_places") {
                ChapterKey(NovelKey(it.long(0)!!, it.text(1)!!), it.text(2)!!)
            }.filter { it != open }
            if (held.isEmpty()) return false
            val before = sql.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.long(0)!! }.single()
            var written = false
            val now = System.currentTimeMillis()
            for (key in held) {
                val guard = guards.getOrPut(key.novel) { ChapterExchange(sql, key.novel) }
                if (!guard.allows(key.url)) continue
                val where = listOf(key.novel.sourceId, key.novel.url, key.url)
                sql.execute("DELETE FROM sync_held_places WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", where)
                val kept = keptPlace(sql, key)
                // An unanswered "finished elsewhere" offer stays until the reader answers, dismisses, or finishes here.
                if (kept is PlaceOffer.Finished) continue
                val id = syncNovelId(key.novel)?.let { SyncIds.chapterId(it, key.url) } ?: continue
                val place = normalizeProgressFraction(SyncRecords(sql).chapterState(id)?.takeIf(guard::accepts)?.progress?.fraction) ?: continue
                val changed = sql.query(
                    "SELECT 1 FROM sync_changes WHERE kind = '$CHAPTER' AND field = '$PROGRESS' AND source_id = ? AND novel_url = ? AND chapter_url = ?",
                    where,
                ) { true }.isNotEmpty()
                val waits = sync.queuedFor(RecordRef(RecordKind.CHAPTER_STATE, id), 0)
                    .any { it.rejection == null && (it.edit as? SyncEdit.PutChapterState)?.progress != null }
                val here = sql.query("SELECT fraction FROM chapter_progress WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", where) {
                    it.double(0)
                }.firstOrNull()
                if (changed || waits || here == place) continue
                writeChapterProgress(sql, key, place)
                if (kept != null) {
                    val read = sql.query("SELECT state FROM reading_states WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", where) {
                        runCatching { decodeReadingStateRecord(it.text(0)!!).value.status == ReadStatus.READ }.getOrDefault(false)
                    }.firstOrNull() == true
                    val nextOffer = PlaceRule.moved(kept, place, read, now)
                    if (nextOffer != kept) keepPlace(sql, key, nextOffer)
                }
                written = true
            }
            if (notes) sql.execute("DELETE FROM sync_changes WHERE id > ? AND field = '$PROGRESS'", listOf(before))
            return written
        }

        /**
         * A library book from another device got its first chapter list here: each of [urls] with no
         * read state or progress here takes what sync holds for it now, and its resume pointer takes
         * sync's resume if unset locally, in the transaction that stores the list, so the book shows
         * what was read at once. The [LISTED] note the list leaves still weighs the chapters with the
         * next sync, which finds them equal and sends nothing new.
         *
         * Only while this computer syncs: records left from an account that signed out are not taken.
         */
        fun takeSyncedReadState(sql: SyncSql, key: NovelKey, urls: Collection<String>, automatic: Boolean = false) {
            if (urls.isEmpty() || !syncing(sql, key)) return
            val novelId = syncNovelId(key)!!
            val listed = urls.toHashSet()
            val guard = ChapterExchange(sql, key)
            // A row that is unread and was never read says no more than no row.
            val here = sql.query(
                "SELECT r.chapter_url, r.state FROM reading_states r WHERE r.source_id = ? AND r.novel_url = ? AND NOT ${unknownRead("r")}",
                listOf(key.sourceId, key.url),
            ) { row ->
                row.text(0)!!.takeIf {
                    runCatching { decodeReadingStateRecord(row.text(1)!!).value }.getOrNull()
                        ?.let { it.status == ReadStatus.READ || it.firstReadAt != null } == true
                }
            }.filterNotNullTo(HashSet())
            val hereProgress = sql.query(
                "SELECT chapter_url FROM chapter_progress WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url),
            ) { it.text(0)!! }.toHashSet()
            sql.query(
                "SELECT chapterUrl, read, firstReadAt, progress, id FROM sync_chapter_states WHERE novelId = ? " +
                    "AND (read != 0 OR firstReadAt IS NOT NULL OR progress IS NOT NULL)",
                listOf(novelId),
            ) { row ->
                val url = row.text(0)!!
                val read = row.long(1) != 0L
                val firstReadAt = row.long(2)
                val progress = normalizeProgressFraction(row.double(3))
                if (url in listed && SyncRecords(sql).chapterState(row.text(4)!!)?.let(guard::accepts) == true) {
                    if ((read || firstReadAt != null) && url !in here) {
                        writeReadState(sql, ChapterKey(key, url), read, firstReadAt)
                    }
                    if (progress != null && url !in hereProgress) {
                        writeChapterProgress(sql, ChapterKey(key, url), progress)
                    }
                }
            }
            takeSyncedResume(sql, key, urls, guard, automatic)
        }

        private fun takeSyncedResume(sql: SyncSql, key: NovelKey, urls: Collection<String>, guard: ChapterExchange, automatic: Boolean) {
            val novelId = syncNovelId(key)!!
            val queuedResume = sql.query(
                "SELECT 1 FROM sync_outbox WHERE kind = ? AND record = ? AND rejection IS NULL LIMIT 1",
                listOf(RecordKind.RESUME.name, novelId),
            ) { it.long(0) }.isNotEmpty()
            if (!queuedResume) {
                val resumeRecord = SyncRecords(sql).resume(novelId)?.let { SourceChapters(sql).here(key, it) }
                if (resumeRecord != null && guard.accepts(resumeRecord)) {
                    val raw = sql.query("SELECT metadata FROM books WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
                        it.text(0)
                    }.firstOrNull()
                    val root = raw?.let(::JSONObject)
                    val hasLocalResume = root != null && (
                        (!root.isNull("resumeChapterUrl") && root.optString("resumeChapterUrl").isNotEmpty()) ||
                            root.optJSONObject("position") != null
                        )
                    resolveChapterUrl(sql, novelId, key, resumeRecord.chapterId, urls, guard)?.let { resumeUrl ->
                        if (!automatic) SyncedHistory.project(sql, key, resumeUrl, resumeRecord, guard)
                        if (!hasLocalResume) {
                            writeResumeChapter(sql, key, resumeUrl, sql.deviceTime(resumeRecord.hlc.wallMillis),
                                serviceAt = resumeRecord.hlc.wallMillis, preserveLastRead = automatic)
                        }
                    }
                }
            }
        }

        /**
         * The source lists chapters of [key] under other URLs now, [moved] old to new, and their rows were
         * just moved. On the service a chapter is its URL, so each is another record from here on, on every
         * device: the triggers noted the rows, and the next sync sends them under the new URLs. [before] is
         * the last note there was before the move. What needs more than that:
         * - A change noted under an old URL and not sent yet is a change of the chapter under its new one.
         * - Progress only moved, it was not made now. Noted as made, it would replace what another device
         *   that already lists the new URL has read since. It fills a gap, as Android's does, and where
         *   sync holds more under the new URL, this computer takes that, unless the place here is known to be later ([placed]).
         * - Where to resume the novel is held by chapter id, which no list resolves after the move. It is
         *   said again under the new one, right after its own time, so a later one from elsewhere still wins.
         */
        internal fun chaptersMoved(sql: SyncSql, key: NovelKey, moved: Map<String, String>, before: Long,
            origin: ChapterExchange = ChapterExchange(sql, key), placed: Map<String, Hlc> = emptyMap()) {
            val book = listOf(key.sourceId, key.url)
            sql.execute(
                "UPDATE sync_changes SET field = '$NEW' WHERE id > ? AND kind = '$CHAPTER' AND field = '$PROGRESS' " +
                    "AND source_id = ? AND novel_url = ?",
                listOf(before) + book,
            )
            sql.query(
                "SELECT DISTINCT chapter_url FROM sync_changes WHERE id <= ? AND source_id = ? AND novel_url = ? AND chapter_url IS NOT NULL",
                listOf(before) + book,
            ) { it.text(0)!! }.forEach { url ->
                val now = moved[url] ?: return@forEach
                sql.execute(
                    "UPDATE sync_changes SET chapter_url = ? WHERE id <= ? AND source_id = ? AND novel_url = ? AND chapter_url = ?",
                    listOf(now, before) + book + url,
                )
            }
            val mirrored = sql.query("SELECT chapter_url FROM sync_history WHERE source_id=? AND novel_url=?", book) { it.text(0) }.firstOrNull()
            moved[mirrored]?.let { sql.execute("UPDATE sync_history SET chapter_url=? WHERE source_id=? AND novel_url=?", listOf(it) + book) }
            moveCommands(sql, key, moved)
            syncNovelId(key)?.let { addressesFollow(sql, it, moved) }
            if (!syncing(sql, key)) return
            val novelId = syncNovelId(key)!!
            val urls = moved.values.toHashSet()
            sql.query(
                "SELECT s.chapterUrl, s.progress, s.chapterTitle, s.hlc FROM sync_chapter_states s JOIN chapter_progress p " +
                    "ON p.source_id = ? AND p.novel_url = ? AND p.chapter_url = s.chapterUrl " +
                    "WHERE s.novelId = ? AND s.progress > p.fraction AND NOT EXISTS (SELECT 1 FROM sync_changes c " +
                    "WHERE c.kind = '$CHAPTER' AND c.field = '$PROGRESS' AND c.source_id = p.source_id " +
                    "AND c.novel_url = p.novel_url AND c.chapter_url = p.chapter_url)",
                book + novelId,
            ) { row -> listOf(row.text(0)!!, normalizeProgressFraction(row.double(1)), row.text(2), row.text(3)) }.forEach { (url, fraction, title, hlc) ->
                // A record at an address the chapter just took can be of the chapter that was there: no place of its own.
                val of = SourceChapters(sql).isOfAnother(key, url as String, null, title as String?, (hlc as String?)?.let(::decodeHlc))
                if (url in urls && fraction != null && !of && placed[url]?.let { it > decodeHlc(hlc as String) } != true &&
                    SyncRecords(sql).chapterState(SyncIds.chapterId(novelId, url))?.let(ChapterExchange(sql, key)::accepts) == true
                ) writeChapterProgress(sql, ChapterKey(key, url), fraction as Double)
            }
            val openedSince = sql.query(
                "SELECT 1 FROM sync_changes WHERE kind = '$RESUME' AND field = '$OPENED' AND source_id = ? AND novel_url = ? LIMIT 1", book,
            ) { true }.isNotEmpty()
            // Where the account resumes a book with lasting addresses is read by the lists of its old numbers ([SourceChapters.here]).
            if (openedSince || savedNumbers(sql, key) != null) return
            val held = SyncRecords(sql).resume(novelId)?.takeIf(origin::accepts)
            // What waits in the queue comes after what the service has. Its text names the chapter by id.
            val queued = sql.query(
                "SELECT edit FROM sync_outbox WHERE kind = ? AND record = ? AND rejection IS NULL ORDER BY position DESC LIMIT 1",
                listOf(RecordKind.RESUME.name, novelId),
            ) { it.text(0)!! }.firstOrNull()
            val resumed = moved.keys.firstOrNull { url ->
                val id = SyncIds.chapterId(novelId, url)
                if (queued != null) id in queued else id == held?.chapterId
            } ?: return
            // Another edition can have had another chapter there, and the account's place is in that one.
            if (queued == null && SourceChapters(sql).hasNovel(key)) {
                val name = sql.query(
                    "SELECT json_extract(c.value, '$.name') FROM books b, json_each(b.metadata, '$.chapters') c " +
                        "WHERE b.source_id = ? AND b.novel_url = ? AND json_extract(c.value, '$.url') = ? LIMIT 1", book + moved.getValue(resumed),
                ) { it.text(0) }.firstOrNull()
                val title = held?.chapterTitle
                if (title != null && name != null && !isTitleOf(listOf(name), title)) return
            }
            sql.execute(
                "INSERT INTO sync_changes (kind, field, at, source_id, novel_url, chapter_url) VALUES ('$RESUME', '$OPENED', ?, ?, ?, ?)",
                listOf<Any?>((held?.hlc?.wallMillis ?: 0L) + 1) + book + moved.getValue(resumed),
            )
        }

        /** What is kept by the address of a chapter for a book that left the library, and a reopening that waits. */
        private fun addressesFollow(sql: SyncSql, novelId: String, moved: Map<String, String>) {
            val marks = sql.query("SELECT chapter_url FROM sync_absent_marks WHERE novel_id = ?", listOf(novelId)) { it.text(0)!! }.filter { it in moved }
            // Through an address no chapter has: one can take the address another is leaving.
            for (url in marks) sql.execute("UPDATE sync_absent_marks SET chapter_url = ? WHERE novel_id = ? AND chapter_url = ?", listOf("\u0000$url", novelId, url))
            for (url in marks) sql.execute("UPDATE OR REPLACE sync_absent_marks SET chapter_url = ? WHERE novel_id = ? AND chapter_url = ?",
                listOf(moved.getValue(url), novelId, "\u0000$url"))
            Reopenings.follow(sql, novelId, moved)
        }

        /** What the user marked, and a place held back from the open chapter, follow the chapter to its new URL. */
        private fun moveCommands(sql: SyncSql, key: NovelKey, moved: Map<String, String>) {
            val book = listOf(key.sourceId, key.url)
            val asked = sql.query("SELECT chapter_url, read, at FROM sync_read_requests WHERE source_id = ? AND novel_url = ?", book) {
                Triple(it.text(0)!!, it.long(1)!!, it.long(2)!!)
            }.filter { it.first in moved }
            val held = sql.query("SELECT chapter_url FROM sync_held_places WHERE source_id = ? AND novel_url = ?", book) { it.text(0)!! }
                .filter { it in moved }
            // All leave before any arrives: one chapter can take the URL another is leaving.
            asked.forEach { sql.execute("DELETE FROM sync_read_requests WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", book + it.first) }
            held.forEach { sql.execute("DELETE FROM sync_held_places WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", book + it) }
            asked.forEach { (url, read, at) ->
                sql.execute(
                    "INSERT INTO sync_read_requests VALUES (?, ?, ?, ?, ?) ON CONFLICT(source_id, novel_url, chapter_url) DO UPDATE SET " +
                        "read = excluded.read, at = excluded.at WHERE excluded.at > at",
                    book + moved.getValue(url) + read + at,
                )
            }
            held.forEach { sql.execute("INSERT OR IGNORE INTO sync_held_places VALUES (?, ?, ?)", book + moved.getValue(it)) }
        }

        /** Whether this computer syncs and [key] is one of the library's books that do. */
        private fun syncing(sql: SyncSql, key: NovelKey): Boolean = synced(key) &&
            sql.query("SELECT 1 FROM sync_state WHERE id = 1") { true }.isNotEmpty() &&
            sql.query("SELECT 1 FROM books WHERE source_id = ? AND novel_url = ? AND favorite = 1", listOf(key.sourceId, key.url)) { true }
                .isNotEmpty()

        /**
         * An imported book with an older key stays on this computer, and so does a novel whose address the
         * service would refuse.
         */
        private fun synced(key: NovelKey) = ImportedBookIdentity.wireSource(key) != null && SyncLimits.url(key.url) != null

        /** The sync id of a book that [synced] says syncs, under its source on the service. */
        internal fun syncNovelId(key: NovelKey): String? = ImportedBookIdentity.wireSource(key)?.let { SyncIds.novelId(it, key.url) }

        private fun earliest(a: Long?, b: Long?): Long? = if (a == null || (b != null && b < a)) b else a
    }
}
