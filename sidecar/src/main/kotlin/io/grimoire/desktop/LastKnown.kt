package io.grimoire.desktop

import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc
import org.json.JSONArray
import org.json.JSONObject

/**
 * What this computer last knew of an account's chapters, kept at sign-out. When the same account signs in again, only what
 * differs from it was done while signed out, and only that is said. A chapter's mark can have changed without a time, but not
 * before the sign-out: until then both said the same. Another account knows nothing of it. Kept in `settings`, one row for
 * each book, until the first complete pull after the sign-in.
 */
internal object LastKnown {
    private const val SIGN_OUT = "account_known"
    private const val PREFIX = "$SIGN_OUT:"

    /** At sign-out from [account], at the service's time [at], before the records go. */
    fun remember(sql: SyncSql, account: String, at: Long) {
        clear(sql)
        sql.execute(
            "INSERT INTO settings (name, value) VALUES (?, ?)",
            listOf(SIGN_OUT, JSONObject().put("account", account).put("at", at).toString()),
        )
        sql.execute(
            """INSERT INTO settings (name, value) SELECT '$PREFIX' || novelId,
               json_group_array(json_array(chapterUrl, read, firstReadAt, progress, hlc, chapterTitle, chapterNumber))
               FROM sync_chapter_states WHERE novelId IN (SELECT id FROM sync_novels WHERE inLibrary = 1) GROUP BY novelId""",
        )
    }

    /** When this computer signed out of [account], in the service's time, or null when it was not signed in to it last. */
    fun signedOutAt(sql: SyncSql, account: String): Long? =
        sql.query("SELECT value FROM settings WHERE name = ?", listOf(SIGN_OUT)) { it.text(0)!! }.firstOrNull()
            ?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.optString("account") == account }?.optLong("at")

    /** The chapters of the book [novelId] as the account had them. */
    fun chapters(sql: SyncSql, novelId: String): List<SyncRecord.ChapterState> {
        val stored = sql.query("SELECT value FROM settings WHERE name = ?", listOf(PREFIX + novelId)) { it.text(0)!! }.firstOrNull() ?: return emptyList()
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
        }.getOrDefault(emptyList())
    }

    fun clear(sql: SyncSql) = sql.execute("DELETE FROM settings WHERE name = '$SIGN_OUT' OR substr(name, 1, ${PREFIX.length}) = '$PREFIX'")
}
