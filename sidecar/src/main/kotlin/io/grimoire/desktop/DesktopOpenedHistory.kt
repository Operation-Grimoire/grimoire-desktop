package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.OpenedHistoryDao
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection

data class DesktopOpenedChapter(
    val key: ChapterKey,
    val novelTitle: String,
    val chapterTitle: String,
    /** Whether the chapter was already known as read on this device at the moment it was opened (local-only). */
    val knownRead: Boolean? = null,
)
data class DesktopHistoryEntry(
    val id: Long,
    val chapter: DesktopOpenedChapter,
    val openedAtMillis: Long,
    /** The source's number; null when it gives none or no longer lists the chapter. */
    val chapterNumber: Float? = null,
)

internal class DesktopOpenedHistoryDao(private val library: LocalLibrary) : OpenedHistoryDao<DesktopOpenedChapter, Long> {
    override suspend fun record(snapshot: DesktopOpenedChapter, openedAtMillis: Long) = withContext(Dispatchers.IO) {
        library.recordOpenedChapter(snapshot, openedAtMillis)
    }

    override suspend fun delete(recordIds: List<Long>) = withContext(Dispatchers.IO) {
        library.deleteOpenedHistory(recordIds)
    }

    override suspend fun clear() = withContext(Dispatchers.IO) { library.clearOpenedHistory() }
}

/** Remote opens have negative UI ids. Replacing one allocates a new id, so a stale click
 * cannot dismiss a newer resume. Replaying the same version preserves its dismissal. */
internal fun SyncSql.deviceTime(serviceTime: Long): Long =
    serviceTime + (query("SELECT wallAtServerTime - serverTime FROM sync_state WHERE id=1") { it.long(0) }.firstOrNull() ?: 0L)

internal object SyncedHistory {
    /**
     * Shows the account's opening [resume] in History at its own time. A later opening here hides it and stays Continue,
     * unless Continue follows the account ([adopted], or adopted before and replayed now): then History shows the account's
     * opening under the later ones made here. sync_history is apart, and opened_history is never rewritten.
     */
    fun project(sql: SyncSql, key: NovelKey, url: String, resume: SyncRecord.Resume, guard: ChapterExchange, adopted: Boolean = false) {
        if (!guard.accepts(resume)) return
        if (sql.query("SELECT 1 FROM settings WHERE name='record_opened_history' AND value='0'") { true }.isNotEmpty()) return
        val device = sql.query("SELECT deviceId FROM sync_state WHERE id=1") { it.text(0) }.firstOrNull() ?: return
        val args = listOf(key.sourceId, key.url)
        val openedAt = sql.deviceTime(resume.hlc.wallMillis)
        // This computer's own opening is in its History already. One that nobody knows the time of is no line of it.
        if (device == resume.hlc.deviceId || resume.hlc.wallMillis <= DesktopLibraryMirror.UNKNOWN_TIME) {
            remove(sql, key)
            return
        }
        val latest = sql.query(
            "SELECT opened_at,chapter_url FROM opened_history WHERE source_id=? AND novel_url=? ORDER BY opened_at DESC,id DESC LIMIT 1",
            args,
        ) { it.long(0)!! to it.text(1) }.firstOrNull()
        val follows = adopted || sql.query(
            """SELECT 1 FROM books WHERE source_id=? AND novel_url=? AND json_extract(metadata,'$.resumeAdopted')=1
               AND json_extract(metadata,'$.resumeChapterUrl')=? AND json_extract(metadata,'$.resumeOpenedAt')=?""",
            args + listOf(url, openedAt),
        ) { true }.isNotEmpty()
        if (!follows && latest != null && latest.first > openedAt) {
            remove(sql, key)
            sql.execute(
                """UPDATE books SET metadata=json_remove(json_set(metadata,
                   '$.resumeChapterUrl',?, '$.resumeOpenedAt',?, '$.lastReadAt',?), '$.resumeServiceAt')
                   WHERE source_id=? AND novel_url=? AND json_extract(metadata,'$.resumeServiceAt') IS NOT NULL
                   AND COALESCE(json_extract(metadata,'$.resumeAdopted'),0)=0""",
                listOf(latest.second, latest.first, latest.first) + args,
            )
            return
        }
        // A restore may replace this version with an older one. Withdraw only our previous
        // contribution before the normal Continue writer takes the new timestamp.
        val version = listOf(url, openedAt, resume.seq, resume.hlc.wallMillis)
        val previous = sql.query(
            "SELECT chapter_url,service_at,seq FROM sync_history WHERE source_id=? AND novel_url=?", args,
        ) { listOf(it.text(0), it.long(1), it.long(2)) }.firstOrNull()
        if (previous == listOf(url, resume.hlc.wallMillis, resume.seq)) return
        if (previous != null) remove(sql, key)
        sql.execute(
            """INSERT INTO sync_history(source_id,novel_url,chapter_url,opened_at,seq,service_at,previous_last_read)
               SELECT source_id,novel_url,?,?,?,?,COALESCE(json_extract(metadata,'$.lastReadAt'),0)
               FROM books WHERE source_id=? AND novel_url=?""",
            version + args,
        )
    }

    fun remove(sql: SyncSql, key: NovelKey) {
        val args = listOf(key.sourceId, key.url)
        val old = sql.query(
            "SELECT opened_at,previous_last_read FROM sync_history WHERE source_id=? AND novel_url=?", args,
        ) { it.long(0)!! to it.long(1)!! }.firstOrNull() ?: return
        sql.execute(
            """UPDATE books SET metadata=json_set(metadata,'$.lastReadAt',MAX(?,COALESCE((
               SELECT MAX(opened_at) FROM opened_history WHERE source_id=? AND novel_url=?),0)))
               WHERE source_id=? AND novel_url=? AND json_extract(metadata,'$.lastReadAt')=?""",
            listOf(old.second) + args + args + old.first,
        )
        sql.execute("DELETE FROM sync_history WHERE source_id=? AND novel_url=?", args)
    }

    /** Incognito never records an open. After it ends, take the current account's confirmed
     * resume only if a real local open is not waiting for its turn. */
    fun catchUp(sql: SyncSql) {
        val records = SyncRecords(sql)
        sql.query(
            """SELECT b.source_id,b.novel_url,n.id FROM sync_resumes r JOIN sync_novels n ON n.id=r.id
               JOIN books b ON b.novel_url=n.url AND n.sourceId=CASE WHEN b.source_id=0 THEN -1 ELSE b.source_id END
               WHERE b.favorite=1 AND NOT EXISTS (SELECT 1 FROM sync_outbox o WHERE o.kind='RESUME'
               AND o.record=r.id AND o.rejection IS NULL) AND NOT EXISTS (SELECT 1 FROM sync_changes c
               WHERE c.source_id=b.source_id AND c.novel_url=b.novel_url AND c.kind='resume')""",
        ) { NovelKey(it.long(0)!!, it.text(1)!!) to it.text(2)!! }.forEach { (key, id) ->
            val resume = records.resume(id) ?: return@forEach
            val guard = ChapterExchange(sql, key)
            val url = DesktopLibraryMirror.resolveResumeUrl(sql, key, resume, guard) ?: return@forEach
            project(sql, key, url, resume, guard)
        }
    }

    fun merge(db: Connection, local: List<DesktopHistoryEntry>, books: Map<NovelKey, SavedBook>): List<DesktopHistoryEntry> {
        val remote = db.query(
            """SELECT id,source_id,novel_url,chapter_url,opened_at FROM sync_history
               JOIN books USING(source_id,novel_url) WHERE dismissed=0 AND favorite=1 ORDER BY id DESC""",
        ) { row ->
            val novel = NovelKey(row.getLong(2), row.getString(3))
            val book = books[novel] ?: return@query null
            if (row.getString(4) in book.withheld) return@query null
            val chapter = book.chapters.firstOrNull { it.url == row.getString(4) } ?: return@query null
            DesktopHistoryEntry(-row.getLong(1), DesktopOpenedChapter(ChapterKey(novel, chapter.url),
                book.novel.title, chapter.name), row.getLong(5))
        }.filterNotNull()
        if (remote.isEmpty()) return local
        val newest = local.associateBy { it.chapter.key }
        val visible = remote.filter { (newest[it.chapter.key]?.openedAtMillis ?: Long.MIN_VALUE) <= it.openedAtMillis }
        val covered = visible.mapTo(HashSet()) { it.chapter.key }
        // Stable sorting gives an arriving chapter precedence over another opened in the same millisecond.
        return (visible + local.filterNot { it.chapter.key in covered }).sortedByDescending { it.openedAtMillis }
    }
}
