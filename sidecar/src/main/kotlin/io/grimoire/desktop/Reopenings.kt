package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.encodeHlc
import org.json.JSONArray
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

    /** The chapter that waits may have another address since: [moved], old to new. */
    fun follow(sql: SyncSql, novelId: String, moved: Map<String, String>) {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(PREFIX + novelId)) { it.text(0) }.firstOrNull() ?: return
        val value = runCatching { JSONObject(stored) }.getOrNull() ?: return
        val url = moved[value.optString("url")] ?: return
        sql.execute("UPDATE settings SET value = ? WHERE name = ?", listOf(value.put("url", url).toString(), PREFIX + novelId))
    }

    fun settle(sql: SyncSql, novelId: String) = sql.execute("DELETE FROM settings WHERE name = ?", listOf(PREFIX + novelId))
}

/**
 * The books in the library when this computer signed in. Only for these does what was read while signed out have its
 * say against the account's place, once, at the first complete pull. A book added later, or put back with Undo, has none:
 * only what was opened while it was out of the library ([OutsideLibrary]).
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

    /** Whether the last sign-in has not had its first complete pull yet: what was read before it still has to have its say. */
    fun unfinished(sql: SyncSql): Boolean =
        sql.query("SELECT 1 FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX' LIMIT 1") { true }.isNotEmpty()

    /** A sign-in ends before that pull. The next one starts over, and what had not gone keeps its say. */
    fun giveUp(sql: SyncSql) = sql.execute("DELETE FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX'")

    /** After the first complete pull, or when leaving sync. */
    fun clear(sql: SyncSql) {
        for (prefix in listOf(PREFIX, UNSENT)) {
            sql.execute("DELETE FROM settings WHERE substr(name, 1, ${prefix.length}) = '$prefix'")
        }
    }
}

/**
 * Openings made while a book was out of the library. Sync carries none of them, so when the book comes in, put back
 * with Undo or added for the first time, they have their say as if made signed out ([SignIns]): the newest of them is
 * weighed against the account's place by [ResumeRule][io.grimoire.reading.place.ResumeRule]. Each book that left the
 * library keeps the time of its newest opening then; only later ones were made outside it. A book that was never in
 * the library keeps 0: all of its openings were. Kept in `settings`, by the book's key here, until the first complete
 * pull after the book comes in weighs them, or a later opening in the library replaces them.
 */
internal object OutsideLibrary {
    private const val PREFIX = "continue_outside:"

    private fun name(key: NovelKey) = "$PREFIX${key.sourceId}:${key.url}"

    /**
     * The book at [key] leaves the library. Openings made outside it before, and not weighed yet, keep their earlier time.
     * So do those in the library that were made signed out and have not had their say.
     */
    fun left(sql: SyncSql, key: NovelKey) {
        val noting = DesktopLibraryMirror.PREFIX
        val signedOut = sql.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND substr(name, 1, ${noting.length}) = '$noting' LIMIT 1",
        ) { true }.isEmpty()
        if (signedOut || SignIns.has(sql, key.sourceId, key.url)) {
            val all = sql.query("SELECT value FROM settings WHERE name = ?", listOf(DesktopLibraryMirror.SIGNED_OUT_AT)) { it.text(0)?.toLongOrNull() }.firstOrNull()
            if (all != null) sql.execute(
                "INSERT OR IGNORE INTO settings (name, value) VALUES (?, ?)",
                listOf(name(key), minOf(all, SignIns.unsentAt(sql, key)?.minus(1) ?: all).toString()),
            )
        }
        sql.execute(
            "INSERT OR IGNORE INTO settings (name, value) SELECT ?, CAST(COALESCE(MAX(opened_at), 0) AS TEXT) FROM opened_history " +
                "WHERE source_id = ? AND novel_url = ?",
            listOf(name(key), key.sourceId, key.url),
        )
        RetainedPlaces.keep(sql, key)
    }

    /**
     * The book at [key] left before the opening of the chapter at [url] in the library was collected: the account has not
     * heard of it, so it has its say as those made outside do.
     */
    fun unsent(sql: SyncSql, key: NovelKey, url: String) = sql.execute(
        "UPDATE settings SET value = CAST(MIN(CAST(value AS INTEGER), COALESCE((SELECT MAX(opened_at) - 1 FROM opened_history " +
            "WHERE source_id = ? AND novel_url = ? AND chapter_url = ?), CAST(value AS INTEGER))) AS TEXT) WHERE name = ?",
        listOf(key.sourceId, key.url, url, name(key)),
    )

    /** The book at [key] comes into the library; [firstTime] when it was never in it. */
    fun entered(sql: SyncSql, key: NovelKey, firstTime: Boolean) {
        if (firstTime) sql.execute("INSERT OR IGNORE INTO settings (name, value) VALUES (?, '0')", listOf(name(key)))
    }

    /** Whether openings of the book at [key] made outside the library still wait to be weighed. */
    fun has(sql: SyncSql, key: NovelKey): Boolean =
        sql.query("SELECT 1 FROM settings WHERE name = ?", listOf(name(key))) { true }.isNotEmpty()

    /** Each book with openings made outside the library, with the time after which they were. */
    fun all(sql: SyncSql): List<Pair<NovelKey, Long>> = sql.query(
        "SELECT substr(name, ${PREFIX.length + 1}), value FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX'",
    ) { row ->
        val rest = row.text(0)!!
        val source = rest.substringBefore(':').toLongOrNull() ?: return@query null
        val since = row.text(1)?.toLongOrNull() ?: return@query null
        NovelKey(source, rest.substringAfter(':')) to since
    }.filterNotNull()

    /**
     * An opening in the library of the chapter at [url] replaces the openings made outside it, if History dates it after
     * the book left. A note is dated when History is written, a little after the opening: its own time cannot tell.
     */
    fun replacedBy(sql: SyncSql, key: NovelKey, url: String) = sql.execute(
        "DELETE FROM settings WHERE name = ? AND CAST(value AS INTEGER) < (SELECT MAX(opened_at) FROM opened_history " +
            "WHERE source_id = ? AND novel_url = ? AND chapter_url = ?)",
        listOf(name(key), key.sourceId, key.url, url),
    )

    fun settle(sql: SyncSql, key: NovelKey) = sql.execute("DELETE FROM settings WHERE name = ?", listOf(name(key)))

    /** After what time the openings of the book at [key] were made outside the library, or null when none of them wait. */
    fun since(sql: SyncSql, key: NovelKey): Long? =
        sql.query("SELECT value FROM settings WHERE name = ?", listOf(name(key))) { it.text(0)?.toLongOrNull() }.firstOrNull()

    /** For another account. It heard of no opening: one in the library goes as at a first sign-in, and so does any other once its book comes in. */
    fun forgetAccount(sql: SyncSql) {
        val inLibrary = "SELECT '$PREFIX' || source_id || ':' || novel_url FROM books WHERE favorite = 1"
        sql.execute("DELETE FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX' AND name IN ($inLibrary)")
        sql.execute("UPDATE settings SET value = '0' WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX'")
    }
}

/**
 * The claim of an opening made outside the library or signed out, once it won against the account's place. A pull can come
 * between that and its push, and must not take the account's place from before for no place at all. Kept in `settings`, by
 * the book's sync id, with the time of the claim, until no claim waits.
 */
internal object WeighedClaims {
    private const val PREFIX = "continue_weighed:"

    fun keep(sql: SyncSql, novelId: String, stamp: Hlc) =
        sql.execute("INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)", listOf(PREFIX + novelId, encodeHlc(stamp)))

    fun has(sql: SyncSql, novelId: String, stamp: Hlc): Boolean =
        sql.query("SELECT 1 FROM settings WHERE name = ? AND value = ?", listOf(PREFIX + novelId, encodeHlc(stamp))) { true }.isNotEmpty()

    fun clear(sql: SyncSql) = sql.execute("DELETE FROM settings WHERE substr(name, 1, ${PREFIX.length}) = '$PREFIX'")
}

/**
 * A place in the chapter at [url], with the last opening of the chapter when it was kept, and the last [note] of sync until
 * then. [movedAt]: when the reader came to it, if sync had not collected that yet. The chapter can have been open since long before.
 */
internal class KeptPlace(val url: String, val fraction: Double, val openedAt: Long?, val title: String?, val note: Long, val movedAt: Long? = null)

/** Places of a book as they were once, in `settings` under [prefix]. */
internal sealed class KeptPlaces(private val prefix: String) {
    private fun name(key: NovelKey) = "$prefix${key.sourceId}:${key.url}"

    /** Keeps the places in the book at [key], or [only] those. One that is the same as when it was kept before keeps its time. */
    fun keep(sql: SyncSql, key: NovelKey, only: Set<String>? = null) {
        val before = of(sql, key).associateBy { it.url }
        // Counts on when notes are taken out.
        val note = sql.query("SELECT seq FROM sqlite_sequence WHERE name = 'sync_changes'") { it.long(0)!! }.firstOrNull() ?: 0L
        val now = sql.query(
            """SELECT p.chapter_url, p.fraction, h.opened_at, h.chapter_title, (SELECT MAX(c.at) FROM sync_changes c
               WHERE c.kind = 'chapter' AND c.field = 'progress' AND c.source_id = p.source_id AND c.novel_url = p.novel_url
               AND c.chapter_url = p.chapter_url) FROM chapter_progress p LEFT JOIN opened_history h
               ON h.source_id = p.source_id AND h.novel_url = p.novel_url AND h.chapter_url = p.chapter_url
               WHERE p.source_id = ? AND p.novel_url = ?""", listOf(key.sourceId, key.url),
        ) { KeptPlace(it.text(0)!!, it.double(1)!!, it.long(2), it.text(3), note, it.long(4)) }.filter { only == null || it.url in only }
            .map { place ->
                val last = before[place.url] ?: return@map place
                // Nobody noted when the reader moved on outside the library: not before the place that was kept until now.
                if (last.fraction == place.fraction) last
                else if (place.movedAt != null || last.movedAt == null) place
                else KeptPlace(place.url, place.fraction, place.openedAt, place.title, place.note, maxOf(last.movedAt, place.openedAt ?: 0L))
            }
        val urls = now.mapTo(HashSet()) { it.url }
        write(sql, key, now + before.values.filter { it.url !in urls })
    }

    /** The reader moved in the chapters at [urls] since. */
    fun forget(sql: SyncSql, key: NovelKey, urls: Set<String>) = write(sql, key, of(sql, key).filter { it.url !in urls })

    private fun write(sql: SyncSql, key: NovelKey, all: List<KeptPlace>) {
        if (all.isEmpty()) return sql.execute("DELETE FROM settings WHERE name = ?", listOf(name(key)))
        sql.execute(
            "INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)",
            listOf(
                name(key),
                JSONArray(all.map { JSONArray(listOf(it.url, it.fraction, it.openedAt ?: JSONObject.NULL, it.title ?: JSONObject.NULL, it.note, it.movedAt ?: JSONObject.NULL)) }).toString(),
            ),
        )
    }

    fun of(sql: SyncSql, key: NovelKey): List<KeptPlace> {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(name(key))) { it.text(0)!! }.firstOrNull() ?: return emptyList()
        return runCatching {
            JSONArray(stored).map { entry ->
                val row = entry as JSONArray
                KeptPlace(row.getString(0), row.getDouble(1), if (row.isNull(2)) null else row.getLong(2), if (row.isNull(3)) null else row.getString(3), row.optLong(4),
                    if (row.isNull(5)) null else row.getLong(5))
            }
        }.getOrDefault(emptyList())
    }

    fun clear(sql: SyncSql) = sql.execute("DELETE FROM settings WHERE substr(name, 1, ${prefix.length}) = '$prefix'")
}

/**
 * The places a book had when it was taken out of the library. When it comes back, a place that is still the same is from
 * before that: an opening alone makes it no later.
 */
internal object RetainedPlaces : KeptPlaces("places_at_removal:")

/** The places that had not gone to the account at a sign-out: the account did not have the same until then ([LastKnown]). */
internal object UnsentPlaces : KeptPlaces("account_unsent_places:")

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
