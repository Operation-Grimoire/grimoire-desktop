package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncState
import io.grimoire.reading.sync.syncState
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.queueChapterMarks
import io.grimoire.reading.sync.splitChapterMarks
import kotlinx.coroutines.runBlocking
import java.sql.Connection

/** The request belongs to the account epoch and clock visible when the reader tapped. */
internal class ChapterMarkTap(
    val at: Long, val state: SyncState?, val books: Map<NovelKey, SavedBook>, val position: Long,
) {
    val stamp = state?.let { Hlc.stamp(it.time(at), it.deviceId, it.floor, it.lastQueued) }
}

internal fun LocalLibrary.markTap(keys: Collection<NovelKey>, at: Long? = null) = extensionRead { connection ->
    val sql = JdbcSyncSql(connection)
    ChapterMarkTap(at ?: System.currentTimeMillis(), sql.syncState(), keys.distinct().mapNotNull(::book).associateBy { it.key },
        sql.query("SELECT COALESCE(MAX(position),0) FROM sync_outbox") { it.long(0)!! }.single())
}

internal fun Connection.markStore() = SqlSyncStore(object : SyncSqlDatabase {
    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = block(JdbcSyncSql(this@markStore))
})

/** Only a later mark of the same chapter supersedes the command. Never promote an
 * unchanged request into a genuine change because a reset arrived during dispatch. */
internal fun Connection.targets(tap: ChapterMarkTap, live: SavedBook, keys: List<ChapterKey>, read: Boolean): List<ChapterKey> {
    val original = tap.books[live.key] ?: return emptyList()
    val current = JdbcSyncSql(this).syncState()
    check(tap.state?.account == current?.account && tap.state?.deviceId == current?.deviceId) { "Account changed" }
    val epochChanged = tap.state?.currentEpoch() != current?.currentEpoch()
    val later = HashSet<String>()
    val novel = DesktopLibraryMirror.syncNovelId(live.key)
    if (current != null && novel != null && current.lastQueued != tap.state?.lastQueued) {
        val store = markStore()
        runBlocking {
            store.transaction {
                var after = tap.position
                while (true) {
                    val batch = queued(after, 100)
                    if (batch.isEmpty()) break
                    for (entry in batch) when (val edit = entry.edit) {
                        is SyncEdit.PutChapterState -> if (edit.novelId == novel && edit.read != null) later.add(edit.chapterUrl)
                        is SyncEdit.PutChapterMarks -> if (edit.novelId == novel) edit.chapters.mapTo(later) { it.chapterUrl }
                        else -> Unit
                    }
                    after = batch.last().position
                }
            }
        }
    }
    val eligible = original.chapters.filter { !read || !it.locked }.mapTo(HashSet()) { it.url }
    eligible.removeAll(original.restricted)
    eligible.removeAll(live.restricted)
    val liveByUrl = live.chapters.associateBy { it.url }
    eligible.removeAll(original.chapters.filter { liveByUrl[it.url] != it }.map { it.url }.toSet())
    eligible.retainAll(live.chapters.mapTo(HashSet()) { it.url })
    return keys.filter { key ->
        val unchanged = key.url !in original.incognitoRead && (key.url in original.readChapters) == read
        key.url in eligible && key.url !in later &&
            !(unchanged && (epochChanged || (key.url in live.readChapters) != read))
    }
}

internal fun Connection.rememberAbsent(tap: ChapterMarkTap, key: NovelKey, keys: List<ChapterKey>, read: Boolean) {
    val sql = JdbcSyncSql(this)
    val novel = DesktopLibraryMirror.syncNovelId(key) ?: return
    val stamp = tap.stamp ?: return
    val removed = DesktopLibraryMirror.returning(sql, key)
    for (chapter in keys) {
        if (!ImportedBookIdentity.syncsChapter(key, chapter.url)) continue
        DesktopLibraryMirror.markedOutside(sql, chapter, read, tap.at)
        if (read || !removed) sql.execute("DELETE FROM sync_absent_marks WHERE novel_id=? AND chapter_url=?", listOf(novel, chapter.url))
        else sql.execute("INSERT OR REPLACE INTO sync_absent_marks VALUES(?,?,?,?,?,?,?)",
            listOf(novel, chapter.url, tap.at, tap.state?.currentEpoch(), stamp.wallMillis, stamp.counter.toLong(), stamp.deviceId))
    }
}

/** Capture directly into the outbox inside the mark transaction. No later scan can
 * combine the command with a subsequent position, label or individual mark. */
internal fun Connection.queueMarks(
    book: SavedBook,
    asked: List<ChapterKey>,
    read: Boolean,
    tap: ChapterMarkTap,
    anchor: () -> MonotonicAnchor? = { null },
    sourceName: (Long) -> String? = { null },
    alreadyWritten: Boolean = false,
    onMirrorWritten: () -> Unit = {},
): Boolean {
    val at = tap.at
    val novel = DesktopLibraryMirror.syncNovelId(book.key) ?: return false
    val sql = JdbcSyncSql(this)
    val store = markStore()
    return runBlocking {
        store.transaction {
            val current = state() ?: return@transaction false
            val origin = tap.state
            check(origin != null && origin.account == current.account && origin.deviceId == current.deviceId) { "Account changed" }
            // Older services rely on the mirror's individual read requests.
            if (!current.features.chapterMarks) return@transaction false
            val counts = asked.groupingBy { it.url }.eachCount()
            val urls = asked.filter { counts[it.url] == 1 }.mapTo(HashSet()) { it.url }
            if (urls.isEmpty()) return@transaction true
            val marks = book.chapters.filter { it.url in urls && ImportedBookIdentity.syncsChapter(book.key, it.url) }
                .map { ChapterMark(it.url, it.name, it.chapterNumber.toString().toDoubleOrNull()) }
            if (marks.isEmpty()) return@transaction true
            // Collect earlier library changes before queuing marks advances lastQueued.
            // Otherwise an older opening, read/unread mark or reading place takes this
            // mark's later time and can overrule newer reading on another device.
            var collectedWritten = false
            if (sql.query("SELECT 1 FROM sync_changes LIMIT 1") { true }.isNotEmpty()) {
                val mirrorClock = object : SyncClock {
                    override fun wallMillis(): Long = maxOf(System.currentTimeMillis(), at)
                    override fun monotonicMillis(): Long? =
                        if (at <= System.currentTimeMillis()) SyncClock.SYSTEM.monotonicMillis() else null
                }
                val mirror = DesktopLibraryMirror(
                    clock = mirrorClock,
                    anchor = anchor,
                    sourceName = sourceName,
                    reconcileOnCollect = false,
                    releaseHeldOnCollect = false,
                )
                mirror.collect(sql, this)
                mirror.settle(sql)
                if (mirror.takeWritten()) {
                    collectedWritten = true
                    onMirrorWritten()
                }
            }
            val readNow = if (alreadyWritten || collectedWritten) {
                sql.query(
                    "SELECT chapter_url FROM reading_states WHERE source_id=? AND novel_url=? AND json_extract(state, '$.value.status')='READ'",
                    listOf(book.key.sourceId, book.key.url),
                ) { it.text(0)!! }.toHashSet()
            } else book.readChapters
            val unchanged = marks.mapNotNullTo(HashSet()) {
                it.chapterUrl.takeIf { url -> url !in book.incognitoRead && (url in readNow) == read }
            }
            // A later read replaces an unsent bulk unread, including an unchanged request.
            // Keep frozen batches intact and preserve the request flags on the surviving chapters.
            if (read) {
                val changed = marks.mapTo(HashSet()) { it.chapterUrl } - unchanged
                for (entry in queuedChapterMarks(novel)) {
                    val list = entry.edit as SyncEdit.PutChapterMarks
                    if (entry.batch != null || entry.position > tap.position || list.read) continue
                    val replaced = list.chapters.indices.filterTo(HashSet()) { list.chapters[it].chapterUrl in changed }
                    if (replaced.isEmpty()) continue
                    val rest = entry.splitChapterMarks(replaced) { _, _ -> }
                    if (rest == null) dequeue(listOf(entry.position)) else replace(rest)
                }
            }
            queueChapterMarks(novel, read, if (marks.size == 1) ReadCause.EXPLICIT else ReadCause.BULK,
                marks, firstReadAt = origin.time(at).takeIf { read }, wallNow = at,
                unchangedChapterUrls = unchanged, requestEpoch = origin.currentEpoch(), requestStamp = tap.stamp)
            guardWaitingChapters(sql, this)
            for (mark in marks) {
                sql.execute("DELETE FROM sync_read_requests WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    listOf(book.key.sourceId, book.key.url, mark.chapterUrl))
            }
            true
        }
    }
}
