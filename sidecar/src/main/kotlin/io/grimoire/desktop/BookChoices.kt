package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.SyncSql

/** Work that must survive a restart between pull pages. */
internal object BookChoices {
    private const val HELD = "book_waiting:"
    private const val PRIVATE = "book_private:"

    /** A cached book is only offered if the account already knows it. */
    fun outside(sql: SyncSql, at: Long, offer: (NovelKey) -> Unit) {
        sql.query("""SELECT b.source_id,b.novel_url,c.is_hidden FROM books b LEFT JOIN categories c ON c.id=b.category_id
            WHERE b.favorite=0""") {
            NovelKey(it.long(0)!!, it.text(1)!!) to (it.long(2) == 1L)
        }.forEach { (key, hidden) ->
            val id = DesktopLibraryMirror.syncNovelId(key) ?: return@forEach
            val before = LastKnown.book(sql, id)
            if (before != null) offer(key)
            if (hidden && (before == null || before.removal == 0L)) put(sql, PRIVATE + id, at.toString())
        }
    }

    fun takePrivate(sql: SyncSql, id: String): Long? {
        val at = sql.query("SELECT value FROM settings WHERE name=?", listOf(PRIVATE + id)) { it.long(0) }.firstOrNull()
        if (at != null) delete(sql, PRIVATE + id)
        return at
    }

    fun hold(sql: SyncSql, id: String) = put(sql, HELD + id, id)
    fun release(sql: SyncSql, id: String) = delete(sql, HELD + id)
    fun held(sql: SyncSql) = sql.query("SELECT value FROM settings WHERE name GLOB '$HELD*'") { it.text(0)!! }
    private fun put(sql: SyncSql, name: String, value: String) =
        sql.execute("INSERT OR REPLACE INTO settings(name,value) VALUES (?,?)", listOf(name, value))

    private fun delete(sql: SyncSql, name: String) = sql.execute("DELETE FROM settings WHERE name=?", listOf(name))
    fun clearPending(sql: SyncSql) =
        sql.execute("DELETE FROM settings WHERE name GLOB '$HELD*' OR name GLOB '$PRIVATE*'")

    /** Throw inside a write so the entire transaction rolls back before the caller releases the library lock. */
    class Pending : RuntimeException()

    // Collection transfers the choice from sync_changes to the outbox. A clear is an empty object.
    fun queuedCategory(sql: SyncSql, id: String): Boolean = sql.query(
        "SELECT 1 FROM sync_outbox WHERE kind='NOVEL' AND record=? AND json_type(edit, '$.category') IS NOT NULL LIMIT 1",
        listOf(id),
    ) { true }.isNotEmpty()

    fun hidden(sql: SyncSql, key: NovelKey, missing: Boolean, restoring: Boolean = false): Long? {
        val id = DesktopLibraryMirror.syncNovelId(key) ?: return null
        val category = sql.query("SELECT categoryId FROM sync_novels WHERE id=?", listOf(id)) { it.text(0) }
        val target = if (category.isEmpty() && (missing || restoring)) LastKnown.book(sql, id)?.category else category.firstOrNull()
        target ?: return null
        val row = sql.query("""SELECT c.id,c.is_hidden FROM sync_category_rows m JOIN categories c ON c.id=m.local_id
            WHERE m.id=?""", listOf(target)) { it.long(0)!! to (it.long(1) == 1L) }.firstOrNull()
        if (row == null && sql.query("SELECT 1 FROM settings WHERE name=?", listOf(HELD + id)) { true }.isNotEmpty()) throw Pending()
        if (!missing && !restoring) {
            if (queuedCategory(sql, id)) return null
            if (sql.query("""SELECT 1 FROM sync_changes WHERE kind='novel' AND field=?
                AND source_id=? AND novel_url=? LIMIT 1""", listOf(DesktopLibraryMirror.IN_CATEGORY, key.sourceId, key.url)) { true }.isNotEmpty()) return null
        }
        return row?.first?.takeIf { row.second }
    }
}
