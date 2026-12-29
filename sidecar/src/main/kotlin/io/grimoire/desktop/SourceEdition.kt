package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.syncState
import java.sql.Connection

/**
 * A source EPUB this computer takes. Another file can hold a chapter at another position: its rows take the address
 * of that position, here and once, and what names a chapter by its address follows. What the file does not have, or
 * what is in doubt, keeps what was read of it beside the list (an `absent:` address, [SourceIdentity.listed] false).
 * As Android's `SourceEdition`.
 */
internal class SourceEdition private constructor(
    private val key: NovelKey,
    /** What the file does to the rows. */
    val changes: List<EditionChange>,
    private val known: Map<String, SourceIdentity>,
    /** By address, the stamps of what sync holds of a chapter that is not there any more. */
    private val others: Map<String, Set<String>>,
    /** By new address, when the reader last did something to a chapter that is at another address now. */
    private val decisions: Map<String, SourceChapters.Decision>,
    /** Where each chapter that was here is now, by old address: its address, or null when it is gone. */
    val moved: Map<String, String?>,
) {
    /** Notes what each chapter is known by from now on. After the text is stored: that read the pictures. */
    fun note(db: Connection) {
        for (change in changes) {
            val old = change.row?.identity?.takeIf { change.row.url == change.url }
            val titles = change.chapter.titles + splitTitles(old?.titles.orEmpty())
            val lines = (others[change.url]?.toList() ?: splitTitles(old?.others.orEmpty()).filter { it != SourceChapters.SENT_AGAIN })
                .plus(listOfNotNull(decisions[change.url]?.toString()))
            put(db, change.url, SourceIdentity.of(change.chapter, titles, lines.joinToString("\n")))
        }
    }

    private fun put(db: Connection, url: String, identity: SourceIdentity) = db.execute(
        "INSERT OR REPLACE INTO source_chapter_identities (source_id, novel_url, chapter_url, text, pictures, titles, listed, others) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        key.sourceId, key.url, url, identity.text, identity.pictures, identity.titles, if (identity.listed) 1L else 0L, identity.others,
    )

    companion object {
        /** The chapters of [key] with what is known of each: those the book lists, and those kept beside the list. */
        fun rows(db: Connection, key: NovelKey, listed: List<Chapter>): List<EditionRow> {
            val identities = db.query(
                "SELECT chapter_url, text, pictures, titles, listed, others FROM source_chapter_identities WHERE source_id = ? AND novel_url = ?",
                key.sourceId, key.url,
            ) {
                it.getString(1) to SourceIdentity(it.getString(2), it.getString(3), it.getString(4), it.getLong(5) == 1L, it.getString(6))
            }.toMap()
            val names = listed.associate { it.url to it.name }
            return (listed.map { it.url } + identities.keys.filter { it !in names }).distinct().map { url ->
                EditionRow(url, names[url] ?: splitTitles(identities.getValue(url).titles).firstOrNull().orEmpty(), identities[url])
            }
        }

        /**
         * Another file for the book of [key], whose chapters are [listed] now. The rows take the addresses of the file
         * (not the text: that is for the caller to store), and what sync holds or waits to send follows.
         */
        fun take(db: Connection, key: NovelKey, listed: List<Chapter>, parsed: List<ImportedChapter>): SourceEdition {
            val sql = JdbcSyncSql(db)
            val rows = rows(db, key, listed)
            val found = matchEdition(key.url, rows, parsed)
            val holders = rows.filter { it.url in listed.mapTo(HashSet()) { chapter -> chapter.url } }.associateBy { it.url }
            val novelId = DesktopLibraryMirror.syncNovelId(key)?.takeIf { syncing(sql) }
            val sources = SourceChapters(sql)
            val records = SyncRecords(sql)
            val names = rows.associate { it.url to it.name }
            fun ofAnother(url: String, title: String?, hlc: Hlc?) = sources.isOfAnother(key, url, names[url], title, hlc)

            val target = found.filter { it.row != null }.associate { it.row!!.url to it.url }
            // Where each of the rows that are listed now goes: its new address, or none when it is not in the file.
            val moving = holders.keys.filter { target[it] != it }
            val vacated = found.filter { it.row?.url != it.url && it.url in holders }.map { it.url }
            val others = if (novelId == null || vacated.isEmpty()) emptyMap()
            else records.chapterStamps(novelId, vacated) { url, title -> !ofAnother(url, title, null) }

            val decisions = if (novelId == null) emptyMap() else decisions(sql, key, novelId, moving, sources, ::ofAnother)
            if (novelId != null && moving.isNotEmpty()) {
                val now = found.filter { it.row != null }.associate { it.row!!.url to ChapterMark(it.url, it.chapter.title, (it.index + 1).toDouble()) }
                records.withdraw(novelId, moving.toSet()) { url, title ->
                    now[url]?.let { if (ofAnother(url, title, null)) ChapterMark(it.chapterUrl, title) else it }
                }
            }

            // What was read of a chapter the file does not have, or that is in doubt, stays beside the list.
            val unmatched = holders.keys.filter { it !in target }
            val withReading = readingRows(db, key)
            val aside = unmatched.filter { it in withReading }.associateWith { absentChapterAddress() }
            val mapping = HashMap<String, String?>()
            mapping.putAll(target)
            mapping.putAll(aside)
            for (row in rows) if (row.url !in mapping && isAbsentChapter(row.url)) mapping[row.url] = row.url
            // An unlisted row that the file has again takes its place; the others stay as they are.
            val before = db.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.getLong(1) }.single()
            val rekeyed = HashMap(mapping)
            db.rekeyBook(key, key) { url -> if (url in rekeyed) rekeyed[url] else if (isAbsentChapter(url)) url else null }
            // A place where reading stopped in a chapter that is beside the list is not Continue.
            db.storedBook(key)?.let { stored ->
                if (stored.position?.chapterUrl?.let(::isAbsentChapter) == true || stored.resumeChapterUrl?.let(::isAbsentChapter) == true) {
                    db.putBook(stored.copy(
                        position = stored.position?.takeUnless { isAbsentChapter(it.chapterUrl) },
                        resumeChapterUrl = stored.resumeChapterUrl?.takeUnless(::isAbsentChapter),
                        portableProgress = stored.portableProgress.filterKeys { !isAbsentChapter(it) },
                    ))
                }
            }
            val shifted = target.filter { (old, new) -> old != new }
            if (shifted.isNotEmpty()) DesktopLibraryMirror.chaptersMoved(sql, key, shifted, before)
            if (novelId != null) {
                weighAgain(sql, key, novelId, shifted.values, records, ::ofAnother)
                // What the reader did to a chapter that moved is said at its new address, as of when they did it.
                for ((old, new) in shifted) if (old in decisions) DesktopLibraryMirror.noteNew(sql, key, new)
            }

            // Set aside: the text goes, and the chapter is not listed.
            for ((old, away) in aside) {
                db.execute("DELETE FROM contents WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", key.sourceId, key.url, away)
                val decision = decisions[old]?.toString().orEmpty()
                val identity = rows.first { it.url == old }.identity
                db.execute(
                    "INSERT OR REPLACE INTO source_chapter_identities (source_id, novel_url, chapter_url, text, pictures, titles, listed, others) " +
                        "VALUES (?, ?, ?, ?, ?, ?, 0, ?)",
                    key.sourceId, key.url, away, identity?.text.orEmpty(), identity?.pictures.orEmpty(),
                    identity?.titles ?: joinTitles(listOf(names.getValue(old))), decision,
                )
            }
            return SourceEdition(
                key, found, rows.mapNotNull { r -> r.identity?.let { r.url to it } }.toMap(), others,
                decisions.mapKeys { (old, _) -> target[old] ?: old }, mapping,
            )
        }

        private fun syncing(sql: SyncSql) = sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sync_state'") { true }.isNotEmpty() &&
            sql.query("SELECT 1 FROM sync_state WHERE id = 1") { true }.isNotEmpty()

        /** The chapters of the book that the reader read, began or opened. */
        private fun readingRows(db: Connection, key: NovelKey): Set<String> = listOf("reading_states", "chapter_progress", "opened_history")
            .flatMapTo(HashSet()) { table ->
                db.query("SELECT chapter_url FROM $table WHERE source_id = ? AND novel_url = ?", key.sourceId, key.url) { it.getString(1) }
            }

        /**
         * When the reader last did something to the chapters at [urls], before they get other addresses: as sync holds
         * it, as it waits to be sent, and as it is noted here. One nobody touched is left out. By old address.
         */
        private fun decisions(
            sql: SyncSql, key: NovelKey, novelId: String, urls: List<String>,
            sources: SourceChapters, ofAnother: (String, String?, Hlc?) -> Boolean,
        ): Map<String, SourceChapters.Decision> {
            if (urls.isEmpty()) return emptyMap()
            val state = sql.syncState()
            val records = SyncRecords(sql)
            val synced = urls.filter { syncedChapterUrl(it) != null }
            val waiting = records.queuedChapters(novelId, synced.toSet()).groupBy { it.first.chapterUrl }
            val here = HashMap<String, SourceChapters.Decision>()
            sql.query(
                "SELECT chapter_url, field = '${DesktopLibraryMirror.PROGRESS}', MAX(at) FROM sync_changes WHERE kind = 'chapter' " +
                    "AND field IN ('read', '${DesktopLibraryMirror.PROGRESS}') AND source_id = ? AND novel_url = ? AND chapter_url IS NOT NULL GROUP BY 1, 2",
                listOf(key.sourceId, key.url),
            ) { Triple(it.text(0)!!, it.long(1) == 1L, Hlc(state?.time(it.long(2)!!) ?: it.long(2)!!, 0, state?.deviceId.orEmpty())) }
                .forEach { (url, place, at) ->
                    val noted = SourceChapters.Decision(at.takeUnless { place }, at.takeIf { place }, "")
                    here[url] = here[url]?.with(noted) ?: noted
                }
            return urls.mapNotNull { url ->
                val before = sources.decision(key, url)
                val own = records.chapterState(SyncIds.chapterId(novelId, url))?.takeUnless { ofAnother(url, it.chapterTitle, it.hlc) }
                // Not sent from there yet: other devices still know it by the address before that.
                var known = SourceChapters.Decision(before?.mark, before?.place, if (own != null || before == null) url else before.url)
                own?.let { known = known.with(SourceChapters.Decision.of(it)) }
                here[url]?.let { known = known.with(it) }
                for ((edit, hlc) in waiting[url].orEmpty()) if (!ofAnother(url, edit.chapterTitle, hlc)) {
                    // One that says all there is to say has "unread" in it also for a chapter nobody read.
                    val marked = edit.read != null && (edit.read!!.read || edit.firstReadAt != null || edit.progress == null)
                    known = known.with(SourceChapters.Decision(hlc.takeIf { marked }, hlc.takeIf { edit.progress != null }, url))
                }
                if (known.mark == null && known.place == null) null else url to known
            }.toMap()
        }

        /** Has those of [urls] weighed again whose record was about another chapter until now. */
        private fun weighAgain(
            sql: SyncSql, key: NovelKey, novelId: String, urls: Collection<String>, records: SyncRecords,
            ofAnother: (String, String?, Hlc?) -> Boolean,
        ) {
            val ids = urls.filter { syncedChapterUrl(it) != null }.associateWith { SyncIds.chapterId(novelId, it) }
            val held = records.chapterStatesByIds(ids.values)
            for ((url, id) in ids) {
                val record = held[id] ?: continue
                if (!ofAnother(url, record.chapterTitle, record.hlc)) continue
                DesktopLibraryMirror.noteNew(sql, key, url)
            }
        }
    }
}
