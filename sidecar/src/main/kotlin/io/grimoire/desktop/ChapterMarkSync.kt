package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncState
import io.grimoire.reading.sync.syncState
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.queueChapterMarks
import kotlinx.coroutines.runBlocking
import java.sql.Connection

/** The request belongs to the account epoch and clock visible when the reader tapped. */
internal class ChapterMarkTap(val at: Long, val state: SyncState?) {
    val stamp = state?.let { Hlc.stamp(it.time(at), it.deviceId, it.floor, it.lastQueued) }
}

internal fun LocalLibrary.markTap(at: Long = System.currentTimeMillis()) =
    extensionRead { ChapterMarkTap(at, JdbcSyncSql(it).syncState()) }

/** Capture directly into the outbox inside the mark transaction. No later scan can
 * combine the command with a subsequent position, label or individual mark. */
internal fun Connection.queueMarks(book: SavedBook, asked: List<ChapterKey>, read: Boolean, tap: ChapterMarkTap): Boolean {
    val at = tap.at
    val novel = DesktopLibraryMirror.syncNovelId(book.key) ?: return false
    val sql = JdbcSyncSql(this)
    val store = SqlSyncStore(object : SyncSqlDatabase {
        override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = block(sql)
    })
    return runBlocking {
        store.transaction {
            val current = state() ?: return@transaction false
            val origin = tap.state
            check(origin != null && origin.account == current.account && origin.deviceId == current.deviceId) { "Account changed" }
            // Older services rely on the mirror's individual read requests.
            if (!current.features.chapterMarks) return@transaction false
            val urls = asked.mapTo(HashSet()) { it.url }
            val marks = book.chapters.filter { it.url in urls && ImportedBookIdentity.syncsChapter(book.key, it.url) }
                .map { ChapterMark(it.url, it.name, it.chapterNumber.toString().toDoubleOrNull()) }
            val unchanged = marks.mapNotNullTo(HashSet()) {
                it.chapterUrl.takeIf { url -> url !in book.incognitoRead && (url in book.readChapters) == read }
            }
            queueChapterMarks(novel, read, if (marks.size == 1) ReadCause.EXPLICIT else ReadCause.BULK,
                marks, firstReadAt = origin.time(at).takeIf { read }, wallNow = at,
                unchangedChapterUrls = unchanged, requestEpoch = origin.currentEpoch(), requestStamp = tap.stamp)
            for (mark in marks) {
                sql.execute("DELETE FROM sync_read_requests WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    listOf(book.key.sourceId, book.key.url, mark.chapterUrl))
            }
            true
        }
    }
}
