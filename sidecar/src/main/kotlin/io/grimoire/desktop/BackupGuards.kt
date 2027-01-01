package io.grimoire.desktop

import io.grimoire.reading.*
import io.grimoire.reading.storage.decodeReadingStateRecord
import org.json.JSONObject
import org.json.JSONArray
import java.sql.Connection

/** A file occurrence stays distinct through both public and private restore passes. */
internal data class FileChapter(val raw: String, val repeated: Boolean)

/** Count equal occurrences in one restore, independently of file metadata and list order. */
internal class BackupBinding {
    private val occurrences = hashMapOf<Pair<NovelKey, String>, Int>()
    var reviewed = 0
        private set

    fun review(key: NovelKey, chapter: JSONObject, resume: Boolean): String {
        reviewed++
        val identity = sha256Hex("${canonical(chapter)}:$resume")
        val index = occurrences.merge(key to identity, 1, Int::plus)
        return "$identity:$index"
    }

    private fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keySet().sorted().joinToString(",", "{", "}") {
            "${JSONObject.quote(it)}:${canonical(value.get(it))}"
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        else -> JSONObject.valueToString(value)
    }
}

internal fun Connection.bindBackup(entry: BackupNovel, old: SavedBook?, now: Long, binding: BackupBinding = BackupBinding()): BackupNovel {
    val key = entry.key
    val sql = JdbcSyncSql(this)
    if (key.sourceId == 0L || SourceChapters(sql).hasNovel(key)) return entry
    val stored = old?.chapters.orEmpty().rows()
    val owners = stored.groupBy { it.url }
    val prior = sql.ledger(key)
    val classified = checkLinks(stored, emptyList(), prior).onRefusal
    val skipped = hashSetOf<String>()
    val offers = entry.chapters.associateBy { it.url }
    val rawRows = entry.occurrences.ifEmpty {
        entry.chapters.map { c ->
            val raw = JSONObject().put("name", c.name).put("url", c.url).put("read", c.url in entry.readChapters)
            FileChapter(raw.toString(), false)
        }
    }
    val rows = rawRows.toMutableList()
    // A v1 file may name a Resume without including a chapter row.
    entry.resumeChapterUrl?.takeUnless { it in offers }?.let { url ->
        val raw = JSONObject().put("url", url).toString()
        rows += FileChapter(raw, false)
    }
    for (occurrence in rows) {
        val value = JSONObject(occurrence.raw)
        val url = value.getString("url")
        if (isAbsentChapter(url)) continue
        val matches = owners[url].orEmpty()
        val private = value.optBoolean("incognitoRead") || value.optInt("privateMark", 0) > 0 || value.optBoolean("privatePlace")
        val decision = decideBackup(Direction.IN, Evidence(true, true, url, classified.urls[url] ?: Fact(),
            matches.size, occurrence.repeated, matches.singleOrNull(), offers[url]?.row()?.label, private))
        if (decision.outcome == Outcome.ALLOW || decision.outcome == Outcome.PRIVATE_BACKUP) continue
        skipped += url
        val snapshot = JSONObject().put("chapter", value).put("resume", entry.resumeChapterUrl == url).put("lastRead", entry.lastReadAt)
            .put("progressFormat", entry.progressFormat.name)
            .put("repeated", occurrence.repeated).put("local", localReading(old, url))
        execute("""INSERT OR IGNORE INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,private,snapshot,imported_at)
            VALUES(?,?,?,'file',?,?,?,?,?)""", key.sourceId, key.url, url, decision.reason.name,
            binding.review(key, value, entry.resumeChapterUrl == url), private, snapshot.toString(), now)
    }
    val accepted = entry.mapChapters { it.takeUnless(skipped::contains) }.copy(
        resumeAbsent = entry.resumeAbsent || entry.resumeChapterUrl in skipped)
    val new = accepted.chapters.filter { it.url !in owners }
    val after = checkLinks(stored + new.rows(), emptyList(), classified).onRefusal
    sql.saveLedger(key, after, prior)
    return accepted
}

internal data class BackupSelection(val books: List<SavedBook>, val omitted: Int, val review: Boolean)

internal fun Connection.selectBackup(books: List<SavedBook>): BackupSelection {
    val sql = JdbcSyncSql(this)
    val editions = SourceChapters(sql)
    var omitted = 0
    val safe = books.map { book ->
        val key = book.key
        if (key.sourceId == 0L || editions.hasNovel(key)) return@map book.withoutNumberedMarks(numberedMarks(sql, key))
        val rows = book.chapters.rows()
        val owners = rows.groupBy { it.url }
        val prior = sql.ledger(key)
        val ledger = checkLinks(rows, emptyList(), prior).onRefusal
        sql.saveLedger(key, ledger, prior)
        val skipped = mutableSetOf<String>()
        val urls = book.backupChapters(recovery = false).mapTo(hashSetOf()) { it.url }
        // The book also carries Resume independently of its exported chapter list.
        (book.resumeChapterUrl ?: book.position?.chapterUrl)?.let(urls::add)
        for (url in urls) {
            if (isAbsentChapter(url)) continue
            val matches = owners[url].orEmpty()
            val decision = decideBackup(Direction.OUT, Evidence(true, true, url, ledger.urls[url] ?: Fact(), matches.size,
                false, matches.singleOrNull(), null, url in book.incognitoMarks || book.portableProgress[url]?.privatePlace == true))
            if (decision.outcome == Outcome.ALLOW || decision.outcome == Outcome.PRIVATE_BACKUP) continue
            skipped += url
            if (url in book.readChapters) omitted++
            if (url in book.portableProgress || book.position?.chapterUrl == url) omitted++
            if (url == book.resumeChapterUrl) omitted++
        }
        // Local snapshots and detached downloads are outside v2, even if the address is reused.
        // A held import, on the other hand, represents reading data that came from a backup.
        omitted += query("""SELECT snapshot FROM chapter_holds WHERE source_id=? AND novel_url=?
            AND kind='file'""", key.sourceId, key.url) { row ->
            val saved = JSONObject(row.getString(1))
            val chapter = saved.getJSONObject("chapter")
            listOf(chapter.optBoolean("read") || chapter.optBoolean("incognitoRead"),
                chapter.hasBackupPlace(), saved.optBoolean("resume")).count { it }
        }.sum()
        if (skipped.isEmpty()) book else book.withoutSlots(skipped).copy(
            readChapters = book.readChapters - skipped, incognitoRead = book.incognitoRead - skipped,
            incognitoMarks = book.incognitoMarks - skipped, firstReadAt = book.firstReadAt - skipped)
    }
    return BackupSelection(safe, omitted, books.any { it.recovery.isNotEmpty() })
}

/** What may have been meant for another chapter, or nobody read ([CREATE_NUMBERED_MARKS]), is not handed on. */
private fun SavedBook.withoutNumberedMarks(marks: Map<String, String>): SavedBook {
    val doubted = marks.filterValues { it == DOUBTED }.keys
    val unread = doubted + marks.filterValues { it == PASSED }.keys.filter { it in incognitoMarks }
    if (unread.isEmpty()) return this
    return withoutSlots(doubted).copy(readChapters = readChapters - unread, incognitoRead = incognitoRead - unread,
        incognitoMarks = incognitoMarks - unread, firstReadAt = firstReadAt - unread)
}

/** What this computer knew of a chapter, to tell later whether it was read or marked since. Null for nothing. */
internal fun Connection.localReading(book: SavedBook?, url: String): String? {
    if (book == null) return null
    val status = query("SELECT state FROM reading_states WHERE source_id=? AND novel_url=? AND chapter_url=?",
        book.key.sourceId, book.key.url, url) { row ->
        runCatching { decodeReadingStateRecord(row.getString(1)).value.status.name }.getOrDefault("")
    }.singleOrNull()
    val place = book.portableProgress[url]
    val position = book.position?.takeIf { it.chapterUrl == url }
    if (status == null && place == null && position == null) return null
    return JSONArray(listOf(status, place?.fraction, place?.privatePlace, position?.paragraph, position?.offset)).toString()
}

/** [local] is [localReading] when the backup was restored. */
internal data class PendingImport(val id: Long, val entry: BackupNovel, val at: Long, val local: String?)

internal fun Connection.pendingImports(book: SavedBook): List<PendingImport> {
    val key = book.key
    val rows = query("""SELECT id,snapshot,imported_at FROM chapter_holds WHERE source_id=? AND novel_url=?
        AND kind='file' AND reason IN ('VERIFY','LABEL') ORDER BY imported_at,id""", key.sourceId, key.url) {
        Triple(it.getLong(1), JSONObject(it.getString(2)), it.getLong(3))
    }
    if (rows.isEmpty()) return emptyList()
    val owners = book.chapters.rows().groupBy { it.url }
    val ledger = JdbcSyncSql(this).ledger(key)
    return rows.mapNotNull { (id, snapshot, at) ->
        if (snapshot.optBoolean("repeated")) return@mapNotNull null
        val c = snapshot.getJSONObject("chapter")
        val url = c.getString("url")
        val entry = decodeBackupNovel(JSONObject().put("sourceId", key.sourceId).put("url", key.url)
            .put("title", book.novel.title).put("chapters", JSONArray().put(c))
            .put("lastReadAt", snapshot.getLong("lastRead"))
            .put("resumeChapterUrl", url.takeIf { snapshot.getBoolean("resume") }),
            BackupProgressFormat.valueOf(snapshot.optString("progressFormat", "TOP")))
        val owner = owners[url]?.singleOrNull() ?: return@mapNotNull null
        val decision = decideBackup(Direction.IN, Evidence(true, true, url, ledger.urls[url] ?: Fact(), 1, false,
            owner, entry.chapters.single().row().label, url in entry.privateMarks || entry.progress[url]?.privatePlace == true))
        if (decision.outcome !in setOf(Outcome.ALLOW, Outcome.PRIVATE_BACKUP)) return@mapNotNull null
        PendingImport(id, entry.copy(novel = book.novel, chapterSortOrder = book.chapterSortOrder), at,
            snapshot.optString("local").ifEmpty { null })
    }
}
