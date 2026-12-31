package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.reading.*
import io.grimoire.reading.sync.syncState
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.storage.decodeReadingStateRecord
import org.json.JSONArray
import org.json.JSONObject
import java.sql.Connection
import java.util.UUID

private const val BOOK = "WHERE source_id=? AND novel_url=?"
private const val SLOT = "$BOOK AND chapter_url=?"
private val savedTables = listOf("reading_checkpoints", "reading_states", "reading_state_receipts",
    "incognito_read_marks", "chapter_progress", "opened_history", "kept_places")

internal fun Connection.protectedListing(key: NovelKey, book: SavedBook?, chapters: List<Chapter>,
    readerHas: () -> Set<String>): ChapterRefreshPlan? {
    val old = book?.chapters.orEmpty()
    val listed = chapters.distinctBy { it.url }
    val priors = matchChapters(old, listed)
    val baseline = checkedRefresh(old, listed, priors, readerHas)
    val sql = JdbcSyncSql(this)
    if (key.sourceId == 0L || SourceChapters(sql).hasNovel(key)) return baseline
    val past = sql.ledger(key)
    val raw = (chapters as? ChapterListingResult)?.raw ?: chapters.rows()
    val links = checkLinks(old.rows(), raw, past)
    fun urls(table: String) = query("SELECT chapter_url FROM $table $BOOK", key.sourceId, key.url) { it.getString(1) }.toSet()
    val before = if (book == null || !links.proposed.protectedBook) old.rows() else {
        val places = urls("reading_checkpoints") + urls("chapter_progress") + urls("kept_places") +
            book.portableProgress.keys + listOfNotNull(book.position?.chapterUrl, book.resumeChapterUrl)
        val marks = urls("reading_states") + urls("sync_read_requests") + urls("sync_changes") +
            query("SELECT chapter_url FROM chapter_holds $BOOK AND kind='edit'", key.sourceId, key.url) { it.getString(1) }
        old.mapIndexed { i, c -> c.row(i).copy(body = c.url in book.downloaded, place = c.url in places, mark = c.url in marks) }
    }
    val proposal = when (baseline) {
        is ChapterRefreshPlan.Keep -> Merge(emptyList(), refusal = when (baseline.reason) {
            ISSUE_NO_CHAPTERS -> Reason.EMPTY
            ISSUE_CHAPTER_LIST_CHANGED -> Reason.TRUNCATED
            else -> Reason.UNRECOGNISED
        })
        is ChapterRefreshPlan.Apply -> {
            val indices = old.withIndex().associate { it.value.url to it.index }
            val news = baseline.found.mapTo(HashSet()) { it.chapter.url }
            Merge(priors.map { indices[it?.url] }, baseline.moved, listed.indices.filter { listed[it].url in news },
                incomplete = book?.chaptersIncomplete == true)
        }
    }
    val plan = planProtectedRefresh(before, listed.rows(), links, proposal)
    sql.saveLedger(key, plan.ledger, past)
    for ((url, fact) in plan.ledger.urls) {
        if (fact.permanent == null || past.urls[url]?.permanent != null) continue
        execute("DELETE FROM download_queue $SLOT", key.sourceId, key.url, url)
        execute("UPDATE contents SET active_attempt=NULL,active_owner=NULL,base_revision=NULL,revision=? $SLOT",
            UUID.randomUUID().toString(), key.sourceId, key.url, url)
        execute("DELETE FROM library_updates $SLOT", key.sourceId, key.url, url)
    }
    if (plan.action != Action.APPLY && plan.ledger.protectedBook) guardPending()
    when (plan.action) {
        Action.KEEP -> return null
        Action.REFUSE -> return baseline as? ChapterRefreshPlan.Keep ?: ChapterRefreshPlan.Keep(ISSUE_CHAPTERS_UNRECOGNISED)
        Action.APPLY -> Unit
    }
    if (book != null && plan.ledger.protectedBook) {
        val claimed = plan.result.priors.filterNotNull().toSet()
        val displaced = old.indices.filter { it !in claimed }.mapTo(mutableSetOf()) { old[it].url }
        // There can also be text from a chapter dropped by a previous, ordinary refresh.
        val occupied = (book.downloaded + urls("reading_checkpoints") + urls("chapter_progress") +
            book.portableProgress.keys + listOfNotNull(book.position?.chapterUrl, book.resumeChapterUrl)) -
            old.mapTo(HashSet()) { it.url }
        displaced += listed.map { it.url }.filter { it in occupied }
        if (displaced.isNotEmpty()) {
            val fresh = listed.mapTo(hashSetOf()) { it.url }
            val departed = displaced.filterTo(hashSetOf()) { it !in fresh && plan.ledger.uncontested(it) }
            detach(book, displaced, plan.archive.mapTo(mutableSetOf()) { old[it].url } + occupied, departed)
        }
    }
    val original = (baseline as ChapterRefreshPlan.Apply).found.associateBy { it.chapter.url }
    val found = plan.result.news.map { i -> original[listed[i].url] ?: FoundChapter(listed[i], false) }
    return ChapterRefreshPlan.Apply(found, plan.result.moves)
}

internal fun SavedBook.withoutSlots(urls: Set<String>): SavedBook {
    val resume = resumeChapterUrl in urls
    return copy(position = position?.takeUnless { it.chapterUrl in urls }, resumeChapterUrl = resumeChapterUrl?.takeUnless { resume },
        resumeOpenedAt = resumeOpenedAt?.takeUnless { resume }, resumeServiceAt = resumeServiceAt?.takeUnless { resume },
        resumeAdopted = resumeAdopted && !resume, portableProgress = portableProgress - urls)
}

private fun Ledger.uncontested(url: String): Boolean =
    urls[url]?.let { it.permanent == null && !it.doubted && !it.verifying } != false

private fun Connection.retireClaims(key: NovelKey, urls: Set<String>) {
    if (urls.isEmpty()) return
    rememberDisplaced(key, urls)
    for (url in urls) {
        execute("""UPDATE chapter_holds SET reason='DISPLACED' $SLOT AND kind IN ('edit','file','incoming')""", key.sourceId, key.url, url)
    }
}

private fun Chapter.claimLabel() = JSONArray().put(name).put(chapterNumber.toString()).toString()

/** An absence is not a change of owner. Match the original account's entire source label on return. */
internal fun Connection.returningChapters(key: NovelKey, chapters: List<Chapter>) {
    val notes = query("""SELECT chapter_url,payload FROM chapter_holds $BOOK AND kind='departed'""",
        key.sourceId, key.url) { it.getString(1) to it.getString(2) }.toMap()
    if (notes.isEmpty()) return
    val sql = JdbcSyncSql(this)
    val ledger = sql.ledger(key)
    val returning = chapters.filter { it.url in notes }
    val (same, changed) = returning.partition { ledger.uncontested(it.url) && it.claimLabel() == notes[it.url] }
    retireClaims(key, changed.mapTo(hashSetOf()) { it.url })
    for (chapter in returning) execute("DELETE FROM chapter_holds $SLOT AND kind='departed'", key.sourceId, key.url, chapter.url)
    if (same.isEmpty()) return
    val before = query("SELECT coalesce(max(id),0) FROM sync_changes") { it.getLong(1) }.single()
    DesktopLibraryMirror.takeSyncedReadState(sql, key, same.map { it.url })
    execute("DELETE FROM sync_changes WHERE id>? AND kind IN ('chapter','resume')", before)
}

internal fun Connection.detach(book: SavedBook, urls: Set<String>, archive: Set<String> = urls, departed: Set<String> = emptySet()) {
    val key = book.key
    retireClaims(key, urls - departed)
    val chapters = book.chapters.associateBy { it.url }
    if (departed.isNotEmpty()) JdbcSyncSql(this).syncState()?.account?.let { account ->
        for (url in departed) {
            val chapter = chapters[url] ?: continue
            execute("""INSERT OR REPLACE INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,account,payload)
                VALUES(?,?,?,'departed','NO_OWNER',?,?,?)""", key.sourceId, key.url, url, url, account, chapter.claimLabel())
        }
    }
    for (url in urls) {
        val args = arrayOf<Any>(key.sourceId, key.url, url)
        if (url in archive) {
            val chapter = chapters[url] ?: Chapter(url, url)
            val metadata = encodeBook(book.copy(chapters = listOf(chapter), downloaded = emptySet(),
                portableProgress = book.portableProgress.filterKeys { it == url },
                position = book.position?.takeIf { it.chapterUrl == url }, resumeChapterUrl = book.resumeChapterUrl?.takeIf { it == url }))
            val snapshot = JSONObject().put("chapter", metadata.getJSONArray("chapters").getJSONObject(0))
                .put("position", metadata.opt("position")).put("progress", metadata.opt("portableProgress"))
                .put("resume", metadata.opt("resumeChapterUrl")).put("resumeAt", book.resumeOpenedAt).put("lastRead", book.lastReadAt)
            for (table in savedTables) {
                val rows = query("SELECT * FROM $table $SLOT", *args) { row ->
                    JSONObject().apply {
                        for (i in 1..row.metaData.columnCount) {
                            val name = row.metaData.getColumnName(i)
                            if (name !in listOf("id", "source_id", "novel_url", "chapter_url")) put(name, row.getObject(i) ?: JSONObject.NULL)
                        }
                    }
                }
                if (rows.isNotEmpty()) snapshot.put(table, JSONArray(rows))
            }
            val body = query("SELECT content,content_version FROM contents $SLOT AND has_content=1", *args) {
                StoredChapterContent(it.getString(1), it.getInt(2))
            }.singleOrNull()
            val hash = body?.let { sha256Hex("${it.version}:${it.content}") }
            val bodyId = body?.let {
                execute("""INSERT OR IGNORE INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,content,content_version,digest)
                    VALUES(?,?,'','body','SAVED',?,?,?,?)""", key.sourceId, key.url, hash, it.content, it.version, hash)
                query("SELECT id FROM chapter_holds $BOOK AND kind='body' AND provenance=? AND content=? AND content_version=?",
                    key.sourceId, key.url, hash, it.content, it.version) { r -> r.getLong(1) }.single()
            }
            val saved = body != null || snapshot.has("position") || snapshot.has("progress") || snapshot.has("reading_checkpoints") ||
                snapshot.has("resume") || snapshot.has("chapter_progress") || snapshot.has("kept_places")
            val private = snapshot.has("incognito_read_marks") || book.portableProgress[url]?.privatePlace == true
            execute("""INSERT OR IGNORE INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,private,snapshot,body_id)
                VALUES(?,?,?,'local',?,?,?,?,?)""", *args, if (saved) "SAVED" else "MARK",
                sha256Hex("$snapshot:$hash"), private, snapshot.toString(), bodyId)
        }
        for (table in savedTables + listOf("contents", "library_updates", "download_queue", "sync_read_requests")) {
            execute("DELETE FROM $table $SLOT", *args)
        }
        execute("DELETE FROM sync_changes $SLOT AND kind IN ('chapter','resume')", *args)
        execute("DELETE FROM sync_held_places $SLOT", *args)
        execute("DELETE FROM sync_history $SLOT", *args)
        DesktopLibraryMirror.syncNovelId(key)?.let { novel ->
            execute("DELETE FROM sync_absent_marks WHERE novel_id=? AND chapter_url=?", novel, url)
            execute("DELETE FROM sync_retractions WHERE novel_id=? AND chapter_url=?", novel, url)
        }
        if (url in departed) continue
        execute("""INSERT INTO chapter_addresses(source_id,novel_url,chapter_url,owner,previous_owner) VALUES(?,?,?,?,?)
            ON CONFLICT DO UPDATE SET previous_owner=coalesce(owner,excluded.previous_owner),owner=excluded.owner""",
            *args, UUID.randomUUID().toString(), chapters[url]?.name)
    }
    putBook(book.withoutSlots(urls))
    guardPending()
}

data class RecoveryItem(
    val id: Long, val title: String, val url: String, val hasCopy: Boolean, val reason: String,
    val read: Boolean? = null, val place: Boolean = false,
)

internal fun JSONObject.hasBackupPlace(): Boolean =
    optBoolean("privatePlace") || optDouble("readProgress", 0.0) > 0 ||
        optInt("readAnchorItemIndex") > 0 || optInt("readAnchorItemOffset") > 0

private fun JSONObject.savedRead(): Boolean? {
    val state = optJSONArray("reading_states")?.optJSONObject(0)?.optString("state") ?: return null
    return when (decodeReadingStateRecord(state).value.status) {
        ReadStatus.READ -> true
        ReadStatus.UNREAD -> false
        ReadStatus.UNKNOWN -> null
    }
}

internal fun Connection.recoveryItems(key: NovelKey) =
    query("""SELECT id,chapter_url,body_id,reason,kind,field,snapshot,payload
        FROM chapter_holds $BOOK AND kind NOT IN ('body','displaced','departed') ORDER BY id""", key.sourceId, key.url) {
        val url = it.getString(2)
        val saved = it.getString(7)?.let(::JSONObject)
        val value = saved?.optJSONObject("chapter") ?: it.getString(8)?.let(::JSONObject) ?: JSONObject()
        val kind = it.getString(5)
        val place = when (kind) {
            "file" -> saved?.optBoolean("resume") == true || value.hasBackupPlace()
            "local" -> saved != null && listOf("position", "progress", "reading_checkpoints", "chapter_progress",
                "kept_places", "resume").any(saved::has)
            else -> it.getString(6) == "resume" || value.has("fraction")
        }
        val read = when (kind) {
            "file" -> when {
                value.optBoolean("read") || value.optBoolean("incognitoRead") -> true
                value.has("read") || value.optInt("privateMark") > 0 || value.optLong("firstReadAt") > 0 || !place -> false
                else -> null
            }
            "local" -> saved?.savedRead()
            else -> if (value.has("read")) value.getBoolean("read") else null
        }
        RecoveryItem(it.getLong(1), value.optString("name", value.optString("title", url)), url,
            it.getObject(3) != null, it.getString(4), read, place)
    }

internal fun Connection.removeRecovery(key: NovelKey, id: Long? = null) {
    if (id != null) {
        // Deleting a held remote offer is local. Its next replay must not restore it.
        execute("""UPDATE chapter_holds SET kind='displaced',payload=NULL,provenance='dismissed:'||id
            $BOOK AND id=? AND kind='incoming'""", key.sourceId, key.url, id)
        execute("DELETE FROM chapter_holds $BOOK AND id=? AND kind NOT IN ('body','displaced','departed')", key.sourceId, key.url, id)
    } else execute("UPDATE chapter_holds SET body_id=NULL $BOOK", key.sourceId, key.url)
    execute("""DELETE FROM chapter_holds $BOOK AND kind='body' AND id NOT IN
        (SELECT body_id FROM chapter_holds WHERE body_id IS NOT NULL)""", key.sourceId, key.url)
}
