package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSql
import org.json.JSONObject

/**
 * Openings of the account's own chapter that sent nothing (Grimoire's shared Continue rule). One still waits here
 * against a place in another chapter that was made before it and arrives later: [ResumeRule][io.grimoire.reading.place.ResumeRule]
 * weighs the two as openings made without knowledge of each other ([DesktopLibraryMirror]). Once weighed, or replaced
 * by a claim, it is settled for good: neither a sign-in, a book put back nor a restart brings it back. One that still
 * waits keeps waiting through all three. Kept in `settings`, one row for each book with one waiting, so that the library's
 * tables stay as they are.
 */
internal object Reopenings {
    private const val PREFIX = "continue_reopened:"

    /**
     * The chapter at [url], reopened at [at], this computer's wall time; [knownRead] when it was read here already then.
     * [account] is the account whose place it reopened.
     */
    data class Reopening(val url: String, val at: Long, val knownRead: Boolean, val account: String?)

    /** The reopening that waits in the book [novelId] against [account]'s places. One made against another account goes. */
    fun of(sql: SyncSql, novelId: String, account: String): Reopening? {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(PREFIX + novelId)) { it.text(0) }.firstOrNull()
            ?: return null
        val reopening = runCatching {
            val value = JSONObject(stored)
            Reopening(value.getString("url"), value.getLong("at"), value.optBoolean("knownRead"), value.optString("account").ifEmpty { null })
        }.getOrNull()
        if (reopening?.account != account) {
            settle(sql, novelId)
            return null
        }
        return reopening
    }

    fun note(sql: SyncSql, novelId: String, reopening: Reopening) = sql.execute(
        "INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)",
        listOf(PREFIX + novelId, JSONObject().put("url", reopening.url).put("at", reopening.at)
            .put("knownRead", reopening.knownRead).put("account", reopening.account ?: "").toString()),
    )

    fun settle(sql: SyncSql, novelId: String) = sql.execute("DELETE FROM settings WHERE name = ?", listOf(PREFIX + novelId))
}

/**
 * The books in the library when this computer signed in. Only for these does what was read while signed out have its
 * say against the account's place, once, at the first complete pull. A book added later, or put back with Undo, has none.
 * With them, the openings that had not gone when this computer signed out: they have their say as if read signed out.
 */
internal object SignIns {
    private const val PREFIX = "continue_signin:"
    private const val UNSENT = "continue_unsent:"

    /** At sign-in, for the books of the library that [where] selects from `books`. */
    fun note(sql: SyncSql, where: String) = sql.execute(
        "INSERT OR REPLACE INTO settings (name, value) SELECT '$PREFIX' || source_id || ':' || novel_url, '1' FROM books WHERE $where",
    )

    fun has(sql: SyncSql, sourceId: Long, url: String): Boolean =
        sql.query("SELECT 1 FROM settings WHERE name = ?", listOf("$PREFIX$sourceId:$url")) { true }.isNotEmpty()

    /**
     * At sign-out, before the queue goes: each book whose last opening had not gone, waiting or refused in the outbox, held
     * for a chapter link (only while no later opening of another chapter replaced it), or still in a note, keeps the time
     * of that opening.
     */
    fun rememberUnsent(sql: SyncSql) = sql.execute(
        """INSERT OR REPLACE INTO settings (name, value)
           SELECT '$UNSENT' || b.source_id || ':' || b.novel_url, CAST(MAX(h.opened_at) AS TEXT)
           FROM books b JOIN opened_history h ON h.source_id = b.source_id AND h.novel_url = b.novel_url
           WHERE b.favorite = 1 AND (
             EXISTS (SELECT 1 FROM sync_changes c WHERE c.kind = 'resume' AND c.source_id = b.source_id AND c.novel_url = b.novel_url)
             OR EXISTS (SELECT 1 FROM chapter_holds k WHERE k.kind = 'edit' AND k.field = 'resume'
               AND k.source_id = b.source_id AND k.novel_url = b.novel_url
               AND k.chapter_url = (SELECT l.chapter_url FROM opened_history l WHERE l.source_id = b.source_id
                 AND l.novel_url = b.novel_url ORDER BY l.opened_at DESC, l.id DESC LIMIT 1))
             )
           GROUP BY b.source_id, b.novel_url""",
    ).also {
        // A claim in the outbox goes by the book's sync id: a book added offline has no novel record yet to join.
        val queued = sql.query("SELECT DISTINCT record FROM sync_outbox WHERE kind = 'RESUME'") { it.text(0)!! }.toSet()
        if (queued.isEmpty()) return@also
        val books = sql.query(
            """SELECT b.source_id, b.novel_url, MAX(h.opened_at) FROM books b
               JOIN opened_history h ON h.source_id = b.source_id AND h.novel_url = b.novel_url
               WHERE b.favorite = 1 GROUP BY b.source_id, b.novel_url""",
        ) { io.grimoire.reading.NovelKey(it.long(0)!!, it.text(1)!!) to it.long(2)!! }
        for ((key, at) in books) {
            if (DesktopLibraryMirror.syncNovelId(key) !in queued) continue
            sql.execute(
                "INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)", listOf("$UNSENT${key.sourceId}:${key.url}", at.toString()),
            )
        }
    }

    /** The time of the opening of the book at [key] that had not gone when this computer signed out. */
    fun unsentAt(sql: SyncSql, key: io.grimoire.reading.NovelKey): Long? = sql.query(
        "SELECT value FROM settings WHERE name = ?", listOf("$UNSENT${key.sourceId}:${key.url}"),
    ) { it.text(0)?.toLongOrNull() }.firstOrNull()

    /** After the first complete pull, or when leaving sync. */
    fun clear(sql: SyncSql) {
        for (prefix in listOf(PREFIX, UNSENT)) {
            sql.execute("DELETE FROM settings WHERE substr(name, 1, ${prefix.length}) = '$prefix'")
        }
    }
}

/** Books whose account place is in a chapter not listed here yet, by sync id: followed at a later complete pull. */
internal object Pending {
    private const val PREFIX = "continue_pending:"

    fun add(sql: SyncSql, novelId: String) =
        sql.execute("INSERT OR REPLACE INTO settings (name, value) VALUES (?, '1')", listOf(PREFIX + novelId))

    fun remove(sql: SyncSql, novelId: String) = sql.execute("DELETE FROM settings WHERE name = ?", listOf(PREFIX + novelId))

    fun all(sql: SyncSql): Set<String> = sql.query(
        "SELECT substr(name, ${PREFIX.length + 1}) FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX'",
    ) { it.text(0)!! }.toSet()

    fun clear(sql: SyncSql) = sql.execute("DELETE FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX'")
}
