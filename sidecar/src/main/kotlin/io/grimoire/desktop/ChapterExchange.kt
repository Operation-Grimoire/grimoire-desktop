package io.grimoire.desktop

import io.grimoire.reading.*
import io.grimoire.reading.sync.*
import org.json.JSONArray
import org.json.JSONObject
import java.sql.Connection
import kotlinx.coroutines.runBlocking

/** Transaction-scoped. Count owners before filtering, with the complete local label. */
internal class ChapterExchange(private val sql: SyncSql, val key: NovelKey) {
    private val bypass = key.sourceId == 0L || SourceChapters(sql).hasNovel(key)
    private val stored: List<Row>? = if (bypass) emptyList() else sql.query(
        "SELECT metadata FROM books WHERE source_id=? AND novel_url=?", listOf(key.sourceId, key.url),
    ) { decodeBook(JSONObject(it.text(0)!!).put("downloaded", JSONArray())).chapters.rows() }.singleOrNull()
    private val rows = stored.orEmpty()
    private val owners = rows.groupBy { it.url }
    private val ledger = if (bypass) Ledger() else checkLinks(rows, emptyList(), sql.ledger(key)).onRefusal
    private val previous by lazy {
        sql.query("""SELECT chapter_url,stamp FROM chapter_holds WHERE source_id=? AND novel_url=?
            AND kind='displaced'""", listOf(key.sourceId, key.url)) { it.text(0)!! to it.text(1)!! }.toSet()
    }
    private val ids by lazy {
        val novel = DesktopLibraryMirror.syncNovelId(key)
        val departed = if (ledger.protectedBook) sql.query(
            "SELECT chapter_url FROM chapter_holds WHERE source_id=? AND novel_url=? AND kind='departed'",
            listOf(key.sourceId, key.url),
        ) { it.text(0)!! } else emptyList()
        if (novel == null) emptyMap() else (owners.keys + ledger.urls.keys + departed).filter { SyncLimits.url(it) != null }
            .associateBy { SyncIds.chapterId(novel, it) }
    }

    fun url(id: String) = ids[id]

    fun decide(url: String, direction: Direction, label: Label? = null, stamp: Hlc? = null,
        repeated: Boolean = false, privateValue: Boolean = false, valid: Boolean = true): Decision {
        if (bypass || isAbsentChapter(url)) return Decision(Outcome.ALLOW, Reason.OK)
        val matches = owners[url].orEmpty()
        val original = stamp == null || (url to encodeHlc(stamp)) !in previous
        return decideSync(direction, Evidence(valid && original && SyncLimits.url(url) != null, true, url,
            ledger.urls[url] ?: Fact(), matches.size, repeated, matches.singleOrNull(), label, privateValue))
    }

    // The queue already established ownership. A routine list removal alone does not revoke it.
    fun queued(url: String, stamp: Hlc, resume: Boolean, valid: Boolean = true): Decision {
        val result = decide(url, Direction.OUT, stamp = stamp, valid = valid)
        if (!resume && result.reason == Reason.NO_OWNER && stored != null && ledger.urls[url]?.doubted != true)
            return Decision(Outcome.ALLOW, Reason.OK)
        return result
    }

    fun accepts(record: SyncRecord.ChapterState): Boolean =
        decide(record.chapterUrl, Direction.IN, Label(record.chapterTitle, record.chapterNumber), record.hlc,
            valid = record.novelId == DesktopLibraryMirror.syncNovelId(key) &&
                SyncIds.chapterId(record.novelId, record.chapterUrl) == record.chapterId).outcome == Outcome.ALLOW

    fun accepts(record: SyncRecord.Resume): Boolean {
        if (bypass) return true
        val url = url(record.chapterId) ?: return false
        return decide(url, Direction.IN, Label(record.chapterTitle, record.chapterNumber), record.hlc,
            valid = record.novelId == DesktopLibraryMirror.syncNovelId(key)).outcome == Outcome.ALLOW
    }

    // The account mirror retains the actual value and cursor. This row identifies its
    // current offer for review without advancing an older offer when it is replaced.
    fun incoming(record: SyncRecord, removed: Boolean = false): Boolean {
        if (bypass) return true
        val url: String?
        val label: Label
        val field: String
        when (record) {
            is SyncRecord.ChapterState -> {
                url = record.chapterUrl
                label = Label(record.chapterTitle, record.chapterNumber)
                field = "chapter"
            }
            is SyncRecord.Resume -> {
                url = url(record.chapterId)
                label = Label(record.chapterTitle, record.chapterNumber)
                field = "resume"
            }
            else -> return true
        }
        val provenance = "$field:${record.ref.id}"
        val args = listOf(key.sourceId, key.url, provenance)
        sql.execute("""DELETE FROM chapter_holds WHERE source_id=? AND novel_url=?
            AND kind='incoming' AND provenance=?""", args)
        if (url == null) return false
        val decision = decide(url, Direction.IN, label, record.hlc)
        if (decision.outcome == Outcome.ALLOW) return when (record) {
            is SyncRecord.ChapterState -> accepts(record)
            is SyncRecord.Resume -> accepts(record)
            else -> false
        }
        if (!removed && decision.outcome == Outcome.HOLD && url in owners) {
            val payload = JSONObject().put("title", label.title).put("number", label.number)
            if (record is SyncRecord.ChapterState) payload.put("read", record.read).put("fraction", record.progress?.fraction)
            sql.execute("""INSERT INTO chapter_holds(source_id,novel_url,provenance,kind,chapter_url,reason,field,account,stamp,payload)
                VALUES(?,?,?,'incoming',?,?,?,?,?,?)""", args + listOf(url, decision.reason.name, field,
                sql.syncState()?.account ?: return false, encodeHlc(record.hlc), payload.toString()))
        }
        return false
    }

    fun allows(url: String) = decide(url, Direction.OUT).outcome == Outcome.ALLOW

    /** Whether what is said of the chapter is held until the chapter is certain, and goes then ([releaseChapterEdits]). */
    fun waits(url: String) = decide(url, Direction.OUT).reason.let { it == Reason.VERIFY || it == Reason.UNCLASSIFIED }
}

internal fun Connection.rememberDisplaced(key: NovelKey, urls: Set<String>) {
    val sql = JdbcSyncSql(this)
    val account = sql.syncState()?.account ?: return
    val novel = DesktopLibraryMirror.syncNovelId(key) ?: return
    val stamps = SyncRecords(sql).chapterStamps(novel, urls.filter { SyncLimits.url(it) != null }) { _, _ -> true }
    for ((url, values) in stamps) for (stamp in values) {
        execute("""INSERT OR IGNORE INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,account,stamp)
            VALUES(?,?,?,'displaced','INVALID',?,?,?)""", key.sourceId, key.url, url, sha256Hex("$url:$stamp"), account, stamp)
    }
}

private fun QueuedEdit.payload(): JSONObject {
    val value = JSONObject().put("encoded", encodeHeldChapter()).put("detail", rejectionDetail).put("quota", rejectionQuotaCode)
        .put("chapterId", (edit as? SyncEdit.PutResume)?.chapterId)
    fun label(title: String?, number: Double?) = value.put("title", title).put("number", number)
    when (val e = edit) {
        is SyncEdit.PutChapterMarks -> {
            val mark = e.chapters.single()
            label(mark.chapterTitle, mark.chapterNumber).put("read", e.read).put("cause", e.cause.name).put("first", e.firstReadAt)
        }
        is SyncEdit.PutChapterState -> label(e.chapterTitle, e.chapterNumber)
            .put("read", e.read?.read).put("cause", e.read?.cause?.name).put("first", e.firstReadAt)
            .put("fraction", e.progress?.fraction).put("anchor", e.progress?.anchor)
        is SyncEdit.PutResume -> label(e.chapterTitle, e.chapterNumber).put("known", e.knownRead).put("anchor", e.anchor)
        else -> error("Expected a chapter edit")
    }
    return value
}

private fun SyncSql.hold(key: NovelKey, url: String, entry: QueuedEdit, reason: Reason, account: String) {
    val payload = entry.payload()
    val field = when (entry.edit) {
        is SyncEdit.PutChapterMarks -> "marks"
        is SyncEdit.PutResume -> "resume"
        else -> "chapter"
    }
    val stamp = encodeHlc(entry.hlc)
    val owner = query("SELECT owner FROM chapter_addresses WHERE source_id=? AND novel_url=? AND header=0 AND chapter_url=?",
        listOf(key.sourceId, key.url, url)) { it.text(0) }.singleOrNull()
    execute("""INSERT OR IGNORE INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,owner,account,field,
        payload,cause,stamp,not_before,queued_at,rejection,fallback,request_epoch)
        VALUES(?,?,?,'edit',?,?,?,?,?,?,?,?,?,?,?,?,?)""", listOf(key.sourceId, key.url, url, reason.name,
        sha256Hex("$account:$field:$url:$stamp:$payload"), owner, account, field, payload.toString(),
        payload.optString("cause", null), stamp, entry.notBefore?.let(::encodeHlc), entry.queuedWallMillis,
        entry.rejection?.name, entry.fallback, entry.requestEpoch))
}

/** Returns true when the selector must restart. Frozen entries include their exact fallback slice. */
internal suspend fun guardChapterQueue(sql: SyncSql, sync: SyncTransaction, entries: List<QueuedEdit>): Boolean {
    val account = sync.state()?.account ?: return false
    val books by lazy {
        sql.query("""SELECT source_id,novel_url FROM books WHERE source_id<>0
            UNION SELECT source_id,novel_url FROM chapter_addresses WHERE header=1""") {
            NovelKey(it.long(0)!!, it.text(1)!!)
        }.associateBy(DesktopLibraryMirror::syncNovelId)
    }
    val guards = hashMapOf<NovelKey, ChapterExchange>()
    var changed = false
    for (entry in entries) {
        if (entry.batch != null) continue
        val novel = when (val edit = entry.edit) {
            is SyncEdit.PutChapterMarks -> edit.novelId
            is SyncEdit.PutChapterState -> edit.novelId
            is SyncEdit.PutResume -> edit.novelId
            else -> continue
        }
        val key = books[novel] ?: continue
        val guard = guards.getOrPut(key) { ChapterExchange(sql, key) }
        val list = entry.edit as? SyncEdit.PutChapterMarks
        val urls = when (val e = entry.edit) {
            is SyncEdit.PutChapterMarks -> e.chapters.map { it.chapterUrl }
            is SyncEdit.PutChapterState -> listOf(e.chapterUrl)
            is SyncEdit.PutResume -> listOf(guard.url(e.chapterId) ?: if (SourceChapters(sql).hasNovel(key)) continue else "")
            else -> continue
        }
        val blocked = mutableMapOf<Int, Reason>()
        for (index in urls.indices) {
            val url = urls[index]
            val decision = guard.queued(url, entry.hlc, entry.edit is SyncEdit.PutResume,
                valid = (entry.edit as? SyncEdit.PutChapterState)?.let {
                    SyncLimits.url(url) != null && it.chapterId == SyncIds.chapterId(novel, url)
                } != false)
            if (decision.outcome != Outcome.ALLOW) blocked[index] = decision.reason
        }
        if (blocked.isEmpty()) continue
        val remaining = if (list != null) entry.splitChapterMarks(blocked.keys) { index, member ->
            sql.hold(key, urls[index], member, blocked.getValue(index), account)
        } else {
            sql.hold(key, urls.single(), entry, blocked.getValue(0), account)
            null
        }
        if (remaining == null) sync.dequeue(listOf(entry.position)) else sync.replace(remaining)
        changed = true
    }
    return changed
}

internal suspend fun guardWaitingChapters(sql: SyncSql, sync: SyncTransaction) {
    releaseChapterEdits(sql, sync)
    var after = 0L
    while (true) {
        val entries = sync.queued(after, 200)
        if (entries.isEmpty()) return
        guardChapterQueue(sql, sync, entries)
        after = entries.last().position
    }
}

internal fun Connection.guardPending() {
    if (JdbcSyncSql(this).syncState() == null) return
    runBlocking { markStore().transactionWithSql { sql, sync -> guardWaitingChapters(sql, sync) } }
}

private data class HeldChapterEdit(
    val id: Long, val key: NovelKey, val url: String, val field: String, val payload: JSONObject, val hlc: Hlc,
    val floor: Hlc?, val queued: Long?, val rejection: Rejection?, val fallback: Boolean, val epoch: String?,
) {
    fun edit(novel: String, chapter: String): SyncEdit = with(payload) {
        if (has("encoded")) return when (val edit = decodeHeldChapter(getString("encoded")).edit) {
            is SyncEdit.PutChapterMarks -> edit.copy(novelId = novel, chapters = listOf(edit.chapters.single().copy(chapterUrl = url)))
            is SyncEdit.PutChapterState -> edit.copy(novelId = novel, chapterId = chapter, chapterUrl = url)
            is SyncEdit.PutResume -> edit.copy(novelId = novel, chapterId = chapter)
            else -> error("Expected a chapter edit")
        }
        // Older holds have the individual fields only.
        val title = optString("title", null)
        val number = optDouble("number").takeIf(Double::isFinite)
        val anchor = optString("anchor", null)
        val intent = if (has("read")) ReadIntent(getBoolean("read"), ReadCause.valueOf(getString("cause"))) else null
        val first = optLong("first").coerceAtMost(hlc.wallMillis).takeIf { it >= EARLIEST_FIRST_READ }
        when (field) {
            "resume" -> SyncEdit.PutResume(novel, chapter, anchor, title, number, getBoolean("known"))
            "marks" -> SyncEdit.PutChapterMarks(novel, checkNotNull(intent).read, intent.cause, first,
                listOf(ChapterMark(url, title, number)))
            else -> SyncEdit.PutChapterState(chapter, novel, url, intent, first,
                optDouble("fraction").takeIf(Double::isFinite)?.let { ChapterProgress(it, anchor) }, title, number)
        }
    }
}

/** The marks and places of [account] that are held until their chapter is certain, by book, each with the time it was made. */
internal fun heldChapterEdits(sql: SyncSql, account: String): Map<NovelKey, List<Pair<SyncEdit.PutChapterState, Hlc>>> = sql.query(
    """SELECT h.id,h.source_id,h.novel_url,h.chapter_url,h.field,h.payload,h.stamp FROM chapter_holds h
        LEFT JOIN chapter_addresses a ON a.source_id=h.source_id AND a.novel_url=h.novel_url
        AND a.header=0 AND a.chapter_url=h.chapter_url
        WHERE h.account=? AND h.kind='edit' AND h.field IN ('chapter','marks') AND h.reason IN ('VERIFY','NO_OWNER','UNCLASSIFIED')
        AND h.owner IS a.owner AND a.permanent IS NULL""", listOf(account),
) {
    val item = HeldChapterEdit(it.long(0)!!, NovelKey(it.long(1)!!, it.text(2)!!), it.text(3)!!, it.text(4)!!,
        JSONObject(it.text(5)!!), decodeHlc(it.text(6)!!), null, null, null, false, null)
    val novel = DesktopLibraryMirror.syncNovelId(item.key) ?: return@query null
    val chapter = SyncIds.chapterId(novel, item.url)
    val edit = when (val held = item.edit(novel, chapter)) {
        is SyncEdit.PutChapterState -> held
        is SyncEdit.PutChapterMarks -> held.chapters.single().let { mark ->
            SyncEdit.PutChapterState(chapter, novel, item.url, ReadIntent(held.read, held.cause), held.firstReadAt, null, mark.chapterTitle, mark.chapterNumber)
        }
        else -> return@query null
    }
    item.key to (edit to item.hlc)
}.filterNotNull().groupBy({ it.first }, { it.second })

/** Only reconsider temporary holds with the same owner. Retired and repeated claims never re-enter. */
/** Whether a later opening of another chapter replaced the held Resume claim [item], though it sent nothing itself. */
private suspend fun reopened(sql: SyncSql, item: HeldChapterEdit): Boolean = sql.query(
    "SELECT 1 FROM opened_history WHERE source_id = ? AND novel_url = ? AND chapter_url != ? AND opened_at > ? LIMIT 1",
    listOf(item.key.sourceId, item.key.url, item.url, item.queued ?: item.hlc.wallMillis),
) { true }.isNotEmpty()

internal suspend fun releaseChapterEdits(sql: SyncSql, sync: SyncTransaction,
    guards: MutableMap<NovelKey, ChapterExchange> = hashMapOf()) {
    val state = sync.state() ?: return
    val held = sql.query("""SELECT h.id,h.source_id,h.novel_url,h.chapter_url,h.field,h.payload,h.stamp,h.not_before,
        h.queued_at,h.rejection,h.fallback,h.request_epoch FROM chapter_holds h
        JOIN books b USING(source_id,novel_url)
        LEFT JOIN chapter_addresses a ON a.source_id=h.source_id AND a.novel_url=h.novel_url
        AND a.header=0 AND a.chapter_url=h.chapter_url
        WHERE h.account=? AND h.kind='edit' AND h.reason IN ('VERIFY','NO_OWNER','UNCLASSIFIED')
        AND h.owner IS a.owner AND coalesce(a.verifying,0)=0 AND a.permanent IS NULL ORDER BY h.id DESC""",
        listOf(state.account)) {
        HeldChapterEdit(it.long(0)!!, NovelKey(it.long(1)!!, it.text(2)!!), it.text(3)!!, it.text(4)!!,
            JSONObject(it.text(5)!!), decodeHlc(it.text(6)!!), it.text(7)?.let(::decodeHlc), it.long(8),
            it.text(9)?.let(Rejection::valueOf), it.long(10) == 1L, it.text(11))
    }
    if (held.isEmpty()) return
    val records = SyncRecords(sql)
    val lists = hashMapOf<String, List<QueuedEdit>>()
    val bySlot = held.groupBy { row -> row.key to row.url.takeUnless { row.field == "resume" } }
    for (item in held) {
        val novel = DesktopLibraryMirror.syncNovelId(item.key) ?: continue
        val guard = guards.getOrPut(item.key) { ChapterExchange(sql, item.key) }
        val url = item.url
        if (guard.queued(url, item.hlc, item.field == "resume").outcome != Outcome.ALLOW) continue
        val chapter = SyncIds.chapterId(novel, url)
        val edit = item.edit(novel, chapter)
        val resume = edit is SyncEdit.PutResume
        val confirmed = if (resume) records.resume(novel)?.takeIf(guard::accepts)?.hlc
            else records.chapterState(chapter)?.takeIf(guard::accepts)?.hlc
        val ref = if (resume) edit.target else RecordRef(RecordKind.CHAPTER_STATE, chapter)
        val later = sync.queuedFor(ref, 0).filter { it.hlc >= item.hlc }.map { it.edit }.toMutableList()
        val slot = item.key to url.takeUnless { resume }
        bySlot[slot].orEmpty().filter { it.hlc > item.hlc }.mapTo(later) { it.edit(novel, chapter) }
        val laterList = !resume && lists.getOrPut(novel) { sync.queuedChapterMarks(novel) }.any {
            it.hlc >= item.hlc && (it.edit as SyncEdit.PutChapterMarks).chapters.any { c -> c.chapterUrl == url }
        }
        val local = sql.query("""SELECT field FROM sync_changes WHERE source_id=? AND novel_url=? AND at>?
            AND (kind='resume' OR (kind='chapter' AND chapter_url=?))""",
            listOf(item.key.sourceId, item.key.url, item.queued ?: item.hlc.wallMillis, url)) { it.text(0) }.toSet()
        val laterRead = laterList || local.any { it in setOf("read", "asked", "restart") } ||
            later.any { it is SyncEdit.PutChapterMarks || (it as? SyncEdit.PutChapterState)?.read != null }
        val laterPlace = "progress" in local || later.any { (it as? SyncEdit.PutChapterState)?.progress != null }
        val remaining = when (edit) {
            is SyncEdit.PutChapterMarks -> edit.takeUnless { laterRead }
            is SyncEdit.PutResume -> edit.takeUnless { later.isNotEmpty() || "opened" in local || reopened(sql, item) }
            is SyncEdit.PutChapterState -> {
                val filtered = edit.copy(read = edit.read.takeUnless { laterRead },
                    progress = edit.progress.takeUnless { laterPlace },
                    firstReadAt = edit.firstReadAt.takeUnless { laterRead })
                filtered.takeIf { it.read != null || it.progress != null || it.firstReadAt != null ||
                    (edit.read == null && edit.progress == null && edit.firstReadAt == null && later.isEmpty()) }
            }
            else -> null
        }
        val expired = item.epoch != null && item.epoch != state.currentEpoch()
        if (remaining != null && !expired && (confirmed == null || confirmed < item.hlc)) {
            val base = sync.enqueue(remaining, item.hlc, item.floor, item.queued, item.epoch, item.epoch?.let { "*" })
            sync.replace(base.copy(rejection = item.rejection, fallback = item.fallback,
                rejectionDetail = item.payload.optString("detail", null), rejectionQuotaCode = item.payload.optString("quota", null)))
        }
        sql.execute("DELETE FROM chapter_holds WHERE id=?", listOf(item.id))
    }
}

/** Only hydrate held records that are still current under the original stamp. */
internal fun Connection.retryChapterOffers(key: NovelKey) {
    val sql = JdbcSyncSql(this)
    val novel = DesktopLibraryMirror.syncNovelId(key) ?: return
    val pending = query("""SELECT id,chapter_url,field,stamp FROM chapter_holds WHERE source_id=? AND novel_url=?
        AND kind='incoming' AND reason IN ('VERIFY','LABEL')""", key.sourceId, key.url) {
        Triple(it.getLong(1), it.getString(2), it.getString(3) to it.getString(4))
    }
    if (pending.isEmpty()) return
    val guard = ChapterExchange(sql, key)
    val records = SyncRecords(sql)
    val eligible = mutableSetOf<String>()
    for ((id, url, claim) in pending) {
        val (field, stamp) = claim
        val allowed = if (field == "resume") records.resume(novel)?.let {
            stamp == encodeHlc(it.hlc) && guard.accepts(it)
        } else records.chapterState(SyncIds.chapterId(novel, url))?.let {
            stamp == encodeHlc(it.hlc) && guard.accepts(it)
        }
        if (allowed != true) continue
        execute("DELETE FROM chapter_holds WHERE id=?", id)
        eligible += url
    }
    if (eligible.isEmpty()) return
    val before = query("SELECT coalesce(max(id),0) FROM sync_changes") { it.getLong(1) }.single()
    DesktopLibraryMirror.takeSyncedReadState(sql, key, eligible)
    execute("DELETE FROM sync_changes WHERE id>? AND kind IN ('chapter','resume')", before)
}
