package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.NovelOverrides
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc
import io.grimoire.reading.sync.encodeHlc
import io.grimoire.reading.sync.syncState
import org.json.JSONArray
import org.json.JSONObject

/**
 * What this computer last knew of an account's chapters, kept at sign-out. When the same account signs in again, only what
 * differs from it was done while signed out, and only that is said. A chapter's mark can have changed without a time, but not
 * before the sign-out: until then both said the same. Another account knows nothing of it. Kept in `settings`, one row for
 * each book, until the first complete pull after the sign-in.
 *
 * The same for a book's category, rating and own title and author: one that is still as the account had it is not said
 * again, so that what another device set meanwhile stands. And for a removal the account had: a book that is in the library
 * again was put back after it.
 *
 * The same for its categories: each keeps its sync id while signed out, and what the account had of it is kept here.
 *
 * Beside it, the marks and places that had not gone to the account yet when this computer signed out. They were made before that, and
 * their time is known.
 */
internal object LastKnown {
    private const val SIGN_OUT = "account_known"
    private const val PREFIX = "$SIGN_OUT:"
    private const val BOOK = "account_book:"
    private const val UNSENT = "account_unsent:"
    private const val CATEGORIES = "account_categories"

    /** At sign-out from [account], at the service's time [at], before the records go. */
    fun remember(sql: SyncSql, account: String, at: Long) {
        forgetAccount(sql)
        sql.execute(
            "INSERT INTO settings (name, value) VALUES (?, ?)",
            listOf(SIGN_OUT, JSONObject().put("account", account).put("at", at).toString()),
        )
        sql.execute(
            """INSERT INTO settings (name, value) SELECT '$PREFIX' || novelId,
               json_group_array(json_array(chapterUrl, read, firstReadAt, progress, hlc, chapterTitle, chapterNumber))
               FROM sync_chapter_states WHERE novelId IN (SELECT id FROM sync_novels WHERE inLibrary = 1) GROUP BY novelId""",
        )
        sql.execute("INSERT OR IGNORE INTO settings (name, value) SELECT '$PREFIX' || id, '[]' FROM sync_novels WHERE inLibrary = 1")
        // A category that has no row here could not be shown: here the book was in none.
        sql.execute(
            """INSERT INTO settings (name, value) SELECT '$BOOK' || n.id, json_array(
               (SELECT m.id FROM sync_category_rows m JOIN categories c ON c.id = m.local_id WHERE m.id = n.categoryId),
               n.rating, n.overrideTitle, n.overrideAuthor, CASE WHEN n.inLibrary = 1 THEN 0 ELSE n.membershipRevision END) FROM sync_novels n""",
        )
    }

    /** What the account had of a book itself. With [removal], the revision of its removal, it was out of the library; else 0. */
    class Book(val category: String?, val rating: Int?, val overrides: NovelOverrides, val removal: Long)

    /** The book [novelId] as the account had it, also one that was removed, or null when the account never heard of it. */
    fun book(sql: SyncSql, novelId: String): Book? {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(BOOK + novelId)) { it.text(0)!! }.firstOrNull() ?: return null
        return runCatching {
            val row = JSONArray(stored)
            fun text(at: Int) = if (row.isNull(at)) null else row.getString(at)
            Book(text(0), if (row.isNull(1)) null else row.getInt(1), NovelOverrides(text(2), text(3)), row.getLong(4))
        }.getOrNull()
    }

    /** When this computer signed out of [account], in the service's time, or null when it was not signed in to it last. */
    fun signedOutAt(sql: SyncSql, account: String): Long? =
        sql.query("SELECT value FROM settings WHERE name = ?", listOf(SIGN_OUT)) { it.text(0)!! }.firstOrNull()
            ?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.optString("account") == account }?.optLong("at")

    /** What the account has of a chapter of the book [novelId] that it never heard of. */
    fun nothing(novelId: String) = mark(novelId, "", read = false, Hlc(0, 0, ""), title = null)

    /** The chapters of the book [novelId] as the account had them, or null when the account did not have the book. */
    fun chapters(sql: SyncSql, novelId: String): List<SyncRecord.ChapterState>? {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(PREFIX + novelId)) { it.text(0)!! }.firstOrNull() ?: return null
        return runCatching {
            JSONArray(stored).map { entry ->
                val row = entry as JSONArray
                val url = row.getString(0)
                SyncRecord.ChapterState(
                    chapterId = io.grimoire.reading.sync.SyncIds.chapterId(novelId, url), novelId = novelId, chapterUrl = url,
                    read = row.getInt(1) != 0, firstReadAt = if (row.isNull(2)) null else row.getLong(2),
                    progress = if (row.isNull(3)) null else ChapterProgress(row.getDouble(3)), seq = 0, hlc = decodeHlc(row.getString(4)),
                    chapterTitle = if (row.isNull(5)) null else row.getString(5), chapterNumber = if (row.isNull(6)) null else row.getDouble(6),
                )
            }
        }.getOrNull()
    }

    /** At sign-out, before the records go: keeps what the account has of each category. What it is not known to have stays as it was kept. */
    fun rememberCategories(sql: SyncSql) {
        val records = SyncRecords(sql)
        val kept = categories(sql).toMutableMap()
        for (id in sql.query("SELECT id FROM sync_category_rows") { it.text(0)!! }) records.category(id)?.let { kept[id] = it }
        if (kept.isEmpty()) return
        sql.execute(
            "INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)",
            listOf(CATEGORIES, JSONArray(kept.values.map { JSONArray(listOf(it.categoryId, it.name, it.order, it.hidden, encodeHlc(it.hlc))) }).toString()),
        )
    }

    /** The categories as the account had them, by sync id. One that is not among them was never heard of there. */
    fun categories(sql: SyncSql): Map<String, SyncRecord.Category> {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(CATEGORIES)) { it.text(0)!! }.firstOrNull() ?: return emptyMap()
        return runCatching {
            JSONArray(stored).associate { entry ->
                val row = entry as JSONArray
                row.getString(0) to SyncRecord.Category(
                    categoryId = row.getString(0), name = row.getString(1), order = row.getInt(2), hidden = row.getBoolean(3), seq = 0, hlc = decodeHlc(row.getString(4)),
                )
            }
        }.getOrDefault(emptyMap())
    }

    /**
     * At sign-out, before the notes, the queue and what is held go: keeps each mark that waits in them, with its time by [stampOf]. One
     * that was kept at an earlier sign-out and is older gives way.
     */
    fun rememberUnsent(sql: SyncSql, stampOf: (Long) -> Hlc) {
        val records = SyncRecords(sql)
        val queued = sql.query("SELECT 1 FROM sync_outbox WHERE kind IN ('CHAPTER_STATE', 'CHAPTER_MARKS') LIMIT 1") { true }.isNotEmpty()
        val notes = HashMap<NovelKey, HashMap<String, Long>>()
        sql.query(
            "SELECT source_id, novel_url, chapter_url, MAX(at) FROM sync_changes WHERE kind = 'chapter' AND field IN ('read', 'asked') " +
                "AND chapter_url IS NOT NULL GROUP BY 1, 2, 3",
        ) { row -> notes.getOrPut(NovelKey(row.long(0)!!, row.text(1)!!)) { HashMap() }[row.text(2)!!] = row.long(3)!! }
        val places = sql.query("SELECT source_id, novel_url, chapter_url FROM sync_changes WHERE kind = 'chapter' AND field IN ('progress', 'new') AND chapter_url IS NOT NULL") {
            NovelKey(it.long(0)!!, it.text(1)!!) to it.text(2)!!
        }.groupBy({ it.first }, { it.second })
        val held = sql.syncState()?.let { heldChapterEdits(sql, it.account) }.orEmpty()
        if (!queued && notes.isEmpty() && places.isEmpty() && held.isEmpty()) return
        val books = sql.query("SELECT source_id, novel_url FROM books WHERE favorite = 1") { NovelKey(it.long(0)!!, it.text(1)!!) }
        for (key in books) {
            val noted = notes[key].orEmpty()
            val moved = places[key].orEmpty().toHashSet()
            if (!queued && noted.isEmpty() && moved.isEmpty() && key !in held) continue
            val novelId = DesktopLibraryMirror.syncNovelId(key) ?: continue
            // Read in incognito only is not read to sync.
            val read = sql.query(
                "SELECT r.chapter_url, json_extract(r.state, '$.value.status') = 'READ', m.source_id IS NOT NULL FROM reading_states r " +
                    "LEFT JOIN incognito_read_marks m ON m.source_id = r.source_id AND m.novel_url = r.novel_url AND m.chapter_url = r.chapter_url " +
                    "WHERE r.source_id = ? AND r.novel_url = ?",
                listOf(key.sourceId, key.url),
            ) { Triple(it.text(0)!!, it.long(1) == 1L, it.long(2) == 1L) }
            val rows = read.filterNot { it.third }.associate { it.first to it.second }
            val marks = unsent(sql, novelId).associateByTo(HashMap()) { it.chapterUrl }
            fun keep(url: String, isRead: Boolean, stamp: Hlc, title: String?) {
                if (marks[url]?.let { it.hlc >= stamp } != true) marks[url] = mark(novelId, url, isRead, stamp, title)
            }
            val urls = if (!queued) emptySet() else rows.keys + sql.query(
                "SELECT chapter_url FROM chapter_progress WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url),
            ) { it.text(0)!! }
            val edits = if (queued) records.queuedChapters(novelId, urls) else emptyList()
            for ((edit, stamp) in edits + held[key].orEmpty()) {
                if (edit.progress != null) moved += edit.chapterUrl
                val isRead = edit.read?.read ?: continue
                // One that says all there is to say has "unread" in it also for a chapter nobody read.
                if (isRead || edit.firstReadAt != null || edit.progress == null || records.chapterState(edit.chapterId)?.let { SourceChapters.markedAt(sql, it) } != null) {
                    keep(edit.chapterUrl, isRead, stamp, edit.chapterTitle)
                }
            }
            if (moved.isNotEmpty()) UnsentPlaces.keep(sql, key, moved)
            val titles by lazy {
                sql.query(
                    "SELECT json_extract(c.value, '$.url'), json_extract(c.value, '$.name') FROM books b, json_each(b.metadata, '$.chapters') c " +
                        "WHERE b.source_id = ? AND b.novel_url = ?",
                    listOf(key.sourceId, key.url),
                ) { it.text(0) to it.text(1) }.toMap()
            }
            for ((url, at) in noted) rows[url]?.let { keep(url, it, stampOf(at), titles[url]) }
            if (marks.isNotEmpty()) sql.execute(
                "INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)",
                listOf(UNSENT + novelId, JSONArray(marks.values.map { JSONArray(listOf(it.chapterUrl, it.read, encodeHlc(it.hlc), it.chapterTitle ?: JSONObject.NULL)) }).toString()),
            )
        }
    }

    /** The marks in the book [novelId] that had not gone when this computer signed out, each with the time it was made. */
    fun unsent(sql: SyncSql, novelId: String): List<SyncRecord.ChapterState> {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(UNSENT + novelId)) { it.text(0)!! }.firstOrNull() ?: return emptyList()
        return runCatching {
            JSONArray(stored).map { entry ->
                val row = entry as JSONArray
                mark(novelId, row.getString(0), row.getBoolean(1), decodeHlc(row.getString(2)), if (row.isNull(3)) null else row.getString(3))
            }
        }.getOrDefault(emptyList())
    }

    private fun mark(novelId: String, url: String, read: Boolean, stamp: Hlc, title: String?) = SyncRecord.ChapterState(
        chapterId = SyncIds.chapterId(novelId, url), novelId = novelId, chapterUrl = url, read = read, firstReadAt = null, progress = null,
        seq = 0, hlc = stamp, chapterTitle = title,
    )

    private fun forgetAccount(sql: SyncSql) =
        sql.execute(
            "DELETE FROM settings WHERE name = '$SIGN_OUT' OR substr(name, 1, ${PREFIX.length}) = '$PREFIX' OR substr(name, 1, ${BOOK.length}) = '$BOOK'",
        )

    fun clear(sql: SyncSql) {
        forgetAccount(sql)
        UnsentPlaces.clear(sql)
        sql.execute("DELETE FROM settings WHERE name = '$CATEGORIES' OR substr(name, 1, ${UNSENT.length}) = '$UNSENT'")
    }
}
