package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.*
import java.sql.Connection

/** Device state, deliberately outside the sync schema and portable preferences. */
internal object LockerShelf {
    fun install(db: Connection, update: Boolean) {
        db.execute("""CREATE TABLE locker_deleted(id TEXT PRIMARY KEY, local TEXT, cloud TEXT, pending INTEGER NOT NULL)""")
        db.execute("""CREATE TABLE locker_rest(id TEXT PRIMARY KEY, sha TEXT, reason TEXT, tries INTEGER, since INTEGER, seq INTEGER, detail TEXT)""")
        db.execute("""CREATE TABLE locker_queue(id INTEGER PRIMARY KEY, firstRun INTEGER, synced INTEGER, reason TEXT, tries INTEGER, since INTEGER, untilTime INTEGER)""")
        db.execute("INSERT INTO locker_queue(id,firstRun,synced) VALUES(1,?,0)", if (update) 1 else 0)
        if (!update) return
        val sql = JdbcSyncSql(db)
        db.query("""SELECT source_id,novel_url FROM books b WHERE source_id<>0 AND
            NOT EXISTS(SELECT 1 FROM novel_files f WHERE f.source_id=b.source_id AND f.novel_url=b.novel_url)
            AND NOT EXISTS(SELECT 1 FROM contents c WHERE c.source_id=b.source_id AND c.novel_url=b.novel_url AND c.has_content=1)""") {
            NovelKey(it.getLong(1), it.getString(2))
        }.forEach { key ->
            if (db.storedBook(key)?.let { isWholeBook(it, null) } == true) mark(sql, key, null, update = true)
        }
    }

    fun mark(sql: SyncSql, key: NovelKey, local: String?, update: Boolean = false) {
        val id = DesktopLibraryMirror.syncNovelId(key) ?: return
        val cloud = sql.query("SELECT fileSha256 FROM sync_novels WHERE id=?", listOf(id)) { it.text(0) }.firstOrNull()
        sql.execute("INSERT OR REPLACE INTO locker_deleted VALUES(?,?,?,?)",
            listOf(id, local ?: cloud, cloud, if (update || cloud == null) 1 else 0))
        sql.execute("DELETE FROM locker_rest WHERE id=?", listOf(id))
    }

    fun tapped(sql: SyncSql, id: String) {
        sql.execute("DELETE FROM locker_deleted WHERE id=?", listOf(id))
        sql.execute("DELETE FROM locker_rest WHERE id=?", listOf(id))
        sql.execute("UPDATE locker_queue SET reason=NULL WHERE reason<>'BEGINNING'")
    }

    fun complete(sql: SyncSql, time: Long) {
        sql.execute("""UPDATE locker_deleted AS d SET pending=0,cloud=s.fileSha256 FROM sync_novels s
            WHERE d.id=s.id AND d.pending=1 AND s.fileSha256 IS NOT NULL""")
        sql.execute("""DELETE FROM locker_deleted WHERE pending=0 AND EXISTS (SELECT 1 FROM sync_novels s
            WHERE s.id=locker_deleted.id AND s.fileSha256 IS NOT NULL AND s.fileSha256 IS NOT local AND s.fileSha256 IS NOT cloud)""")
        sql.execute("DELETE FROM locker_rest WHERE EXISTS(SELECT 1 FROM sync_novels s WHERE s.id=locker_rest.id AND s.fileSha256<>sha)")
        sql.execute("UPDATE locker_queue SET synced=?", listOf(time))
    }

    data class Missing(val key: NovelKey, val file: NovelFile, val book: WantedBook)

    fun missing(sql: SyncSql, library: LocalLibrary, id: String? = null): List<Missing> = sql.query(
        """SELECT b.source_id,b.novel_url,s.id,s.fileSha256,s.fileSize,s.fileFormat,s.fileMediaType,s.fileName,
            CASE WHEN json_extract(b.metadata,'$.lastReadAt')>0 THEN json_extract(b.metadata,'$.lastReadAt') +
            COALESCE((SELECT serverTime-wallAtServerTime FROM sync_state),0) ELSE 0 END,s.hlc,s.seq,r.hlc,w.reason,w.tries,w.since,w.seq,w.detail
            FROM sync_novels s JOIN books b ON b.source_id=CASE WHEN s.sourceId=-1 THEN 0 ELSE s.sourceId END AND b.novel_url=s.url
            LEFT JOIN sync_resumes r ON r.id=s.id LEFT JOIN locker_rest w ON w.id=s.id AND w.sha=s.fileSha256
            WHERE s.inLibrary=1 AND b.favorite=1 AND s.fileSha256 IS NOT NULL AND (b.source_id=0 OR s.fileFormat='epub')
            AND NOT EXISTS(SELECT 1 FROM novel_files f WHERE f.novelId=s.id)
            AND NOT EXISTS(SELECT 1 FROM contents c WHERE c.source_id=b.source_id AND c.novel_url=b.novel_url AND c.has_content=1)
            AND NOT EXISTS(SELECT 1 FROM locker_deleted d WHERE d.id=s.id AND (d.pending OR d.local=s.fileSha256 OR d.cloud=s.fileSha256))
            ${if (id == null) "" else "AND s.id=?"}""", listOfNotNull(id),
    ) {
        val key = NovelKey(it.long(0)!!, it.text(1)!!)
        val file = NovelFile(it.text(3)!!, it.long(4)!!, it.text(5)!!, it.text(6)!!, it.text(7))
        if (key.sourceId == 0L && (LocalBooks.parse(key.url)?.sha256 != file.sha256 || library.importedOriginal(key) != null))
            return@query null
        val rest = it.text(12)?.let { reason -> BookRest(BookRest.Reason.valueOf(reason), it.long(13)!!.toInt(), it.long(14)!!, it.long(15)!!, it.text(16)) }
        val read = maxOf(it.long(8) ?: 0, it.text(11)?.let(::decodeHlc)?.wallMillis ?: 0)
        Missing(key, file, WantedBook(it.text(2)!!, file.sha256, file.size, read, decodeHlc(it.text(9)!!).wallMillis, it.long(10)!!, rest))
    }.filterNotNull()
}
