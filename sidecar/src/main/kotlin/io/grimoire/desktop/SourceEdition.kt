package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.desktop.SourceChapters.Companion.isMarked
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.decodeChapterContent
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.epub.newPagesRead
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.syncState
import org.json.JSONObject
import java.io.File
import java.sql.Connection
import kotlin.math.abs

/** Where the chapters of a source EPUB are in its file: their [addresses] in their order, and what the old [numbers] mean. */
internal class SourceAddresses(val addresses: List<String>, val numbers: EpubNumbers) {
    companion object {
        /** Of the [file] with this [sha256] that [chapters] were read from. Null when two of them would share an address. */
        fun of(file: File, sha256: String, chapters: List<ImportedChapter>): SourceAddresses? {
            val book = SyncIds.epubNovelUrl(sha256)
            val addresses = chapters.map { "$book/${it.id}" }
            if (addresses.toSet().size < addresses.size || chapters.any { it.file == null } || addresses.any { SyncLimits.url(it) == null }) return null
            return SourceAddresses(addresses, EpubNumbers.of(file, chapters.indices.associate { chapters[it].file!! to addresses[it] }))
        }
    }
}

/**
 * A source EPUB this computer takes. Its rows take the addresses of the same chapters in the file, once: they have the
 * numbers of an earlier version, or the addresses of another edition. What names a chapter by its address follows. What the file does not have, or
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
    /** Whether the chapters have lasting addresses now. */
    private val lasting: Boolean,
    /** Addresses of chapters whose mark or place may have been meant for another one. */
    private val doubted: Set<String>,
    /** Addresses of pages that count as read, because the reader was past them before the list had them ([newPagesRead]). */
    val passed: Set<String>,
) {
    /** Notes what each chapter is known by from now on. After the text is stored: that read the pictures. */
    fun note(db: Connection) {
        val sql = JdbcSyncSql(db)
        for (change in changes) {
            val old = change.row?.identity?.takeIf { change.row.url == change.url }
            val titles = change.chapter.titles + splitTitles(old?.titles.orEmpty())
            val lines = (others[change.url]?.toList() ?: splitTitles(old?.others.orEmpty()).filter { it != SourceChapters.SENT_AGAIN })
                .plus(listOfNotNull(decisions[change.url]?.toString()))
            put(db, change.url, SourceIdentity.of(change.chapter, titles, lines.joinToString("\n")))
        }
        // After the last write to these rows: one that changes the mark is the reader's answer.
        for (url in doubted) putNumberedMark(sql, ChapterKey(key, url), DOUBTED)
        for (url in passed) putNumberedMark(sql, ChapterKey(key, url), PASSED)
        if (lasting) DesktopLibraryMirror.numbersToRead(sql, key)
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
            val places = listed.withIndex().associate { (at, chapter) -> chapter.url to at }
            return (listed.map { it.url } + identities.keys.filter { it !in names }).distinct().map { url ->
                EditionRow(url, names[url] ?: splitTitles(identities.getValue(url).titles).firstOrNull().orEmpty(), identities[url], places[url])
            }
        }

        /** What a chapter is known by that a version before these identities stored, from the text it has. */
        private fun ofText(db: Connection, key: NovelKey, row: EditionRow): SourceIdentity? = db.query(
            "SELECT content, content_version FROM contents WHERE source_id = ? AND novel_url = ? AND chapter_url = ? AND has_content = 1",
            key.sourceId, key.url, row.url,
        ) { runCatching { decodeChapterContent(StoredChapterContent(it.getString(1), it.getInt(2))) }.getOrNull() }.singleOrNull()?.let { pages ->
            val content = pages.map { it.content }
            SourceIdentity.of(EditionChapter(ImportedChapter(row.name, content, "")), listOf(row.name), "")
        }

        /**
         * Takes [parsed] for the book of [key], whose chapters are [listed] now. The rows take the addresses of the file
         * (not the text: that is for the caller to store), and what sync holds or waits to send follows. Without a [file]
         * the chapters keep the numbers of earlier versions: it cannot be read by the rule that both apps share.
         *
         * [same] says that the rows were made of this very file. Without that their titles and texts have to say so.
         */
        fun take(
            db: Connection, key: NovelKey, listed: List<Chapter>, parsed: List<ImportedChapter>,
            file: SourceAddresses? = null, same: Boolean = false,
        ): SourceEdition {
            val sql = JdbcSyncSql(db)
            val before = savedNumbers(sql, key)
            require(file != null || before == null) { "A book with lasting chapter addresses needs them for its new file" }
            val stored = rows(db, key, listed)
            val rows = if (file == null) stored else stored.map { row ->
                if (row.identity != null) row else EditionRow(row.url, row.name, ofText(db, key, row), row.at)
            }
            val sources = SourceChapters(sql)
            val brought = numberedMarks(sql, key)
            val place = file?.addresses.orEmpty().withIndex().associate { (at, url) -> url to at }
            val earlierTitles = file?.numbers?.of(NumberingApp.COMPUTER).orEmpty().filter { it.address in place }.groupBy { place.getValue(it.address!!) }
            val chapters = parsed.mapIndexed { at, chapter -> EditionChapter(chapter, earlierTitles[at].orEmpty().flatMap { it.titles }) }
            val addresses = file?.addresses ?: parsed.indices.map { "${key.url}/$it" }

            // Which chapter each row is: by its new address, by its old number, or by what it says.
            val chapterOf = HashMap<String, Int?>()
            for (row in rows) place[row.url]?.let { chapterOf[row.url] = it }
            val numbered = file?.let { Numbered(key.url, rows.filter { row -> row.url !in place }, brought, chapters, it, same, first = before == null) }
            numbered?.let { chapterOf += it.chapters() }
            fun byChapter() = rows.filter { chapterOf[it.url] != null }.groupBy { chapterOf.getValue(it.url)!! }
            matchEdition(key.url, rows.filter { it.url !in chapterOf }, chapters, byChapter().mapValues { it.value.first() })
                .forEach { (at, row) -> chapterOf[row.url] = at }
            val rowsOf = byChapter()

            val holders = listed.mapTo(LinkedHashSet()) { it.url }
            val novelId = DesktopLibraryMirror.syncNovelId(key)?.takeIf { syncing(sql) }
            val records = SyncRecords(sql)
            val names = rows.associate { it.url to it.name }
            fun ofAnother(url: String, title: String?, hlc: Hlc?) = sources.isOfAnother(key, url, names[url], title, hlc)

            val target = rows.mapNotNull { row -> chapterOf[row.url]?.let { row.url to addresses[it] } }.toMap()
            // Where each of the rows that are listed now goes: its new address, or none when it is not in the file.
            val moving = holders.filter { target[it] != it }
            val vacated = if (file != null) emptyList() else addresses.indices.filter { at ->
                addresses[at] in holders && rowsOf[at]?.first()?.url != addresses[at]
            }.map(addresses::get)
            val others = if (novelId == null || vacated.isEmpty()) emptyMap()
            else records.chapterStamps(novelId, vacated) { url, title -> !ofAnother(url, title, null) }

            val decisions = if (novelId == null) emptyMap() else decisions(sql, key, novelId, moving, sources, ofAnother = ::ofAnother)
            if (novelId != null && moving.isNotEmpty()) {
                records.withdraw(novelId, moving.toSet()) { url, title ->
                    chapterOf[url]?.let { at ->
                        val now = if (!ofAnother(url, title, null)) at
                            else if (file == null) return@let ChapterMark(addresses[at], title)
                            // What this computer opened under that number before is said by its title, or not at all.
                            else sourceChapterPlace(key.url, url)?.let { file.numbers.chapterAt(it, title, NumberingApp.COMPUTER) }?.let(place::get)
                        now?.let { ChapterMark(addresses[it], parsed[it].title, (it + 1).toDouble()) }
                    }
                }
            }

            val reading = readingRows(db, key) + db.storedBook(key)?.portableProgress.orEmpty().keys
            val doubted = HashSet<String>()
            var passed = emptySet<String>()
            if (file != null) {
                val read = db.query("SELECT chapter_url, state FROM reading_states WHERE source_id = ? AND novel_url = ?", key.sourceId, key.url) {
                    it.getString(1) to (decodeReadingStateRecord(it.getString(2)).value.status == ReadStatus.READ)
                }.filter { it.second }.mapTo(HashSet()) { it.first }
                val writers = NumberWriters(sql)
                val marks = db.incognitoReadMarks(key)
                for ((at, all) in rowsOf) {
                    // The row that says what the one left says.
                    val row = all.filter { it.url in reading }.maxWithOrNull(compareBy<EditionRow> { it.url in read }.thenBy { it.url !in marks }) ?: continue
                    if (numbered!!.isDoubted(row, decisions[row.url] ?: sources.decision(key, row.url), writers)) doubted += addresses[at]
                }
                passed = numbered!!.passed(rowsOf, read) + brought.filterValues { it == PASSED }.keys.mapNotNull { url ->
                    // Also in the next edition, unless the reader read the page since.
                    target[url]?.takeIf { url in marks }
                }
                // The numbers of the edition before mean chapters of this one. The same file again changes nothing.
                if (before == null) keepNumbers(sql, key, file.numbers)
                else if (rows.none { it.url in place }) keepNumbers(sql, key, before.followedBy(file.numbers, target::get))
            }

            // What an earlier version stored without an identity is one of a source book from here on.
            for (row in stored) if (file != null && row.identity == null) db.execute(
                "INSERT OR IGNORE INTO source_chapter_identities (source_id, novel_url, chapter_url, titles) VALUES (?, ?, ?, ?)",
                key.sourceId, key.url, row.url, joinTitles(listOf(row.name)),
            )
            // Several rows of one chapter become one, and what they said is said again as of the time of each.
            val gone = HashSet<String>()
            db.unnoticed {
                for (all in rowsOf.values) if (all.size > 1) {
                    val urls = all.map { it.url }
                    gone += urls - db.joinChapterRows(key, urls)
                }
            }

            // What was read of a chapter the file does not have, or that is in doubt, stays beside the list.
            val waiting = rows.map { it.url }.filter { it !in holders && hasLastingAddress(it) }
            val aside = (holders + waiting).filter { it !in target && it in reading }.associateWith { absentChapterAddress() }
            val mapping = HashMap<String, String?>()
            mapping.putAll(target)
            mapping.putAll(aside)
            for (row in rows) if (row.url !in mapping && isAbsentChapter(row.url)) mapping[row.url] = row.url
            // An unlisted row that the file has again takes its place; the others stay as they are.
            val last = db.query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.getLong(1) }.single()
            val rekeyed = HashMap(mapping)
            for (url in gone) rekeyed[url] = null
            db.rekeyBook(key, key) { url -> if (url in rekeyed) rekeyed[url] else if (isAbsentChapter(url)) url else null }
            // A place where reading stopped in a chapter that is beside the list is not Continue.
            db.storedBook(key)?.let { book ->
                if (book.position?.chapterUrl?.let(::isAbsentChapter) == true || book.resumeChapterUrl?.let(::isAbsentChapter) == true) {
                    db.putBook(book.copy(
                        position = book.position?.takeUnless { isAbsentChapter(it.chapterUrl) },
                        resumeChapterUrl = book.resumeChapterUrl?.takeUnless(::isAbsentChapter),
                    ))
                }
            }
            val shifted = target.filter { (old, new) -> old != new }
            // Two addresses of one chapter: the later mark and the later place count.
            val merged = HashMap<String, SourceChapters.Decision>()
            for ((old, decision) in decisions) (target[old] ?: old).let { new -> merged[new] = merged[new]?.with(decision) ?: decision }
            if (shifted.isNotEmpty()) DesktopLibraryMirror.chaptersMoved(
                sql, key, shifted, last, placed = merged.mapNotNull { (url, decision) -> decision.place?.let { url to it } }.toMap(),
            )
            if (file != null) db.holdsFollow(sql, key, shifted, rows)
            if (novelId != null) {
                // What a backup left beside the list was not sent from there.
                for (row in rows) if (row.url in reading && (row.url !in holders || isAbsentChapter(row.url))) target[row.url]?.let { DesktopLibraryMirror.noteNew(sql, key, it) }
                weighAgain(sql, key, novelId, shifted.values, records, ::ofAnother)
                // What the reader did to a chapter that moved is said at its new address, as of when they did it.
                for (url in shifted.values.toSet()) if (url in merged) DesktopLibraryMirror.noteNew(sql, key, url)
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
            // What is noted of the app that brought a mark was only for its number.
            if (file != null) for ((_, url) in target) sql.execute(
                "DELETE FROM numbered_marks WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", listOf(key.sourceId, key.url, url),
            )
            return SourceEdition(
                key, chapters.mapIndexed { at, chapter -> EditionChange(at, addresses[at], rowsOf[at]?.let { all -> all.firstOrNull { it.url == addresses[at] } ?: all.first() }, chapter) },
                rows.mapNotNull { r -> r.identity?.let { r.url to it } }.toMap(), others, merged, mapping, file != null, doubted, passed,
            )
        }

        /** What is held back for a chapter by its address: an edit, or a mark of a backup that waits. */
        private fun Connection.holdsFollow(sql: SyncSql, key: NovelKey, moved: Map<String, String>, rows: List<EditionRow>) {
            val held = query("SELECT id, chapter_url, kind, snapshot FROM chapter_holds WHERE source_id = ? AND novel_url = ?", key.sourceId, key.url) {
                Hold(it.getLong(1), it.getString(2), it.getString(3), it.getString(4))
            }
            if (held.isEmpty()) return
            val now = SourceChapters(sql)
            val names = rows.associate { it.url to it.name }
            for (hold in held) {
                // An offer of the account is read again from its record.
                if (hold.kind == "incoming") {
                    execute("DELETE FROM chapter_holds WHERE id = ?", hold.id)
                    continue
                }
                val chapter = hold.snapshot?.let { JSONObject(it).optJSONObject("chapter") }
                val url = (if (hold.kind == "file") now.chapterAt(key, hold.url, chapter?.optString("name") ?: names[hold.url], null, null) else null)
                    ?: moved[hold.url] ?: continue
                val snapshot = hold.snapshot?.let { text ->
                    JSONObject(text).apply { optJSONObject("chapter")?.takeIf { it.optString("url") == hold.url }?.put("url", url) }.toString()
                }
                // The checks of chapter links have no owner for an address that names the file.
                execute("UPDATE chapter_holds SET chapter_url = ?, snapshot = ?, owner = NULL WHERE id = ?", url, snapshot, hold.id)
            }
        }

        private class Hold(val id: Long, val url: String, val kind: String, val snapshot: String?)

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
         * What sync holds counts only where the book here says it too: it can be later than what waits here, or of a book
         * that was not in the library, and is weighed after the move then. Notes after [through] are of sync: no reader did it.
         */
        internal fun decisions(
            sql: SyncSql, key: NovelKey, novelId: String, urls: List<String>,
            sources: SourceChapters, through: Long = Long.MAX_VALUE, ofAnother: (String, String?, Hlc?) -> Boolean,
        ): Map<String, SourceChapters.Decision> {
            if (urls.isEmpty()) return emptyMap()
            val state = sql.syncState()
            val records = SyncRecords(sql)
            val synced = urls.filter { syncedChapterUrl(it) != null }
            val waiting = records.queuedChapters(novelId, synced.toSet()).groupBy { it.first.chapterUrl }
            val here = HashMap<String, SourceChapters.Decision>()
            sql.query(
                "SELECT chapter_url, field = '${DesktopLibraryMirror.PROGRESS}', MAX(at) FROM sync_changes WHERE kind = 'chapter' " +
                    "AND field IN ('read', '${DesktopLibraryMirror.PROGRESS}') AND source_id = ? AND novel_url = ? AND chapter_url IS NOT NULL AND id <= ? GROUP BY 1, 2",
                listOf(key.sourceId, key.url, through),
            ) { Triple(it.text(0)!!, it.long(1) == 1L, Hlc(state?.time(it.long(2)!!) ?: it.long(2)!!, 0, state?.deviceId.orEmpty())) }
                .forEach { (url, place, at) ->
                    val noted = SourceChapters.Decision(at.takeUnless { place }, at.takeIf { place }, "")
                    here[url] = here[url]?.with(noted) ?: noted
                }
            // A chapter read in incognito is unread to sync.
            val read = sql.query(
                "SELECT r.chapter_url FROM reading_states r WHERE r.source_id = ? AND r.novel_url = ? AND json_extract(r.state, '$.value.status') = 'READ' AND NOT EXISTS " +
                    "(SELECT 1 FROM incognito_read_marks m WHERE m.source_id = r.source_id AND m.novel_url = r.novel_url AND m.chapter_url = r.chapter_url)",
                listOf(key.sourceId, key.url),
            ) { it.text(0)!! }.toHashSet()
            val places = sql.query("SELECT chapter_url, fraction FROM chapter_progress WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
                it.text(0)!! to (it.double(1) ?: 0.0)
            }.toMap()
            return urls.mapNotNull { url ->
                val before = sources.decision(key, url)
                val own = records.chapterState(SyncIds.chapterId(novelId, url))?.takeUnless { ofAnother(url, it.chapterTitle, it.hlc) }
                // Not sent from there yet: other devices still know it by the address before that.
                var known = SourceChapters.Decision(before?.mark, before?.place, if (own != null || before == null) url else before.url)
                here[url]?.let { known = known.with(it) }
                for ((edit, hlc) in waiting[url].orEmpty()) if (!ofAnother(url, edit.chapterTitle, hlc)) {
                    // One that says all there is to say has "unread" in it also for a chapter nobody read.
                    val marked = edit.read != null && (edit.read!!.read || edit.firstReadAt != null || edit.progress == null || own?.isMarked == true)
                    known = known.with(SourceChapters.Decision(hlc.takeIf { marked }, hlc.takeIf { edit.progress != null }, url))
                }
                own?.let { record ->
                    val held = SourceChapters.Decision.of(sql, record)
                    val sameMark = record.read == (url in read)
                    val samePlace = abs((record.progress?.fraction ?: 0.0) - (places[url] ?: 0.0)) < 1e-6
                    if ((held.mark == null || sameMark) && (held.place == null || samePlace)) known = known.with(held)
                    // It says something else. What is here is later in one of the two, or this computer has yet to follow it.
                    else known = known.with(SourceChapters.Decision(
                        held.mark.takeIf { sameMark && known.place?.let { record.hlc < it } == true },
                        held.place.takeIf { samePlace && known.mark?.let { record.hlc < it } == true }, url,
                    ))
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

    /** Those of [rows] that have an old number, and what it means in the [file]. */
    private class Numbered(
        novelUrl: String, rows: List<EditionRow>, private val brought: Map<String, String>, private val parsed: List<EditionChapter>,
        private val file: SourceAddresses, same: Boolean, first: Boolean,
    ) {
        private val places = file.addresses.withIndex().associate { it.value to it.index }
        private val numbers = rows.mapNotNull { row -> sourceChapterPlace(novelUrl, row.url)?.let { row to it } }.toMap()
        private val computer = file.numbers.of(NumberingApp.COMPUTER)

        /** Those a backup of the phone brought. Its numbers are of the file the book has first, not of a later one. */
        private val byPhone = if (!first) emptyMap() else rows.mapNotNull { row -> chapterPlaceOf(row.url)?.let { row to it } }.toMap()

        /** The rows are the list this app made of the file. */
        private val own: Boolean = computer != null && numbers.isNotEmpty() && numbers.size == computer.size &&
            numbers.values.toSet() == computer.indices.toSet() && numbers.all { (row, n) ->
                val named = isTitleOf(computer[n].titles + chapter(computer[n])?.titles.orEmpty(), row.name) ||
                    splitTitles(row.identity?.titles.orEmpty()).any { isTitleOf(computer[n].titles, it) }
                named || isText(row, computer[n]) ?: same
            }

        private fun chapter(number: EpubNumbers.Number) = number.address?.let(places::get)?.let(parsed::get)

        /** Whether [row] has the text of the chapter at this number, or null when nothing says so. */
        private fun isText(row: EditionRow, number: EpubNumbers.Number): Boolean? {
            val text = row.identity?.text?.takeIf { it.isNotEmpty() } ?: return null
            return text in (chapter(number) ?: return null).textKeys
        }

        /** By row, the place of its chapter, or null for one that is no chapter now. Rows it says nothing of are not in it. */
        fun chapters(): Map<String, Int?> {
            val found = HashMap<String, Int?>()
            for ((row, n) in numbers) {
                val at = when {
                    own -> computer!![n].address
                    row.identity?.text.isNullOrEmpty() && row.identity?.pictures.isNullOrEmpty() ->
                        (if (computer?.getOrNull(n)?.let { isTitleOf(it.titles, row.name) } == true) computer[n].address
                        else file.numbers.chapterAt(n, row.name)) ?: continue
                    else -> continue
                }
                found[row.url] = at?.let(places::get)
            }
            for ((row, number) in byPhone) found[row.url] = places[file.numbers.chapterAt(number.second, row.name, number.first) ?: continue]
            return found
        }

        /** Whether what [row] says came from an app that may have meant another chapter by its number. */
        fun isDoubted(row: EditionRow, decision: SourceChapters.Decision?, writers: NumberWriters): Boolean {
            // Another edition says nothing more about it.
            if (brought[row.url] == DOUBTED) return true
            val n = numbers[row] ?: return false
            val said = Hlc.newest(decision?.mark, decision?.place)
            val writer = if (said != null) writers.of(said.deviceId) else when {
                // A row that never had a text, and nothing says which app the backup was from.
                brought[row.url] == null && row.identity == null -> null
                else -> NumberingApp.COMPUTER
            }
            return writer != NumberingApp.COMPUTER && file.numbers.isDoubtful(NumberingApp.COMPUTER, n)
        }

        /** See [newPagesRead]. Only where the list that was read by is known. */
        fun passed(chapters: Map<Int, List<EditionRow>>, read: Set<String>): Set<String> {
            val list = when {
                own -> computer
                numbers.isEmpty() -> byPhone.values.firstOrNull()?.let { file.numbers.of(it.first) }
                else -> computer.takeIf { numbers.keys.all { it.identity == null } }
            }
            val before = list?.mapNotNullTo(HashSet()) { it.address } ?: return emptySet()
            return file.addresses.indices.toList().newPagesRead { at ->
                if (file.addresses[at] !in before) null else chapters[at].orEmpty().any { it.url in read }
            }.filter { at -> chapters[at].isNullOrEmpty() }.mapTo(HashSet()) { file.addresses[it] }
        }
    }
}
