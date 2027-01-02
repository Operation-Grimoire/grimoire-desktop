package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc
import io.grimoire.reading.sync.encodeHlc

/**
 * An earlier version gave a chapter of a source EPUB only its position in the file for an address, and another device can
 * have another edition, with another chapter there. A record that names a chapter this computer never had there is about
 * that one: it is not applied here, and does not count for Continue.
 *
 * Once the chapters of a book have their lasting addresses, what comes under an old number is read by the lists that were
 * saved then ([chapterAt]). For one transaction. As Android's `SourceChapters`.
 */
internal class SourceChapters(private val sql: SyncSql) {
    /**
     * When the reader last marked a chapter read or unread, when they were last at a place in it, and the address it
     * had when sync last held that. A chapter that gets another address is not read or unread by that: what it says
     * there counts from these times. No [mark] where nobody ever read the chapter: that it is unread is no decision.
     */
    class Decision(val mark: Hlc?, val place: Hlc?, val url: String) {
        override fun toString() = "$DECIDED${mark?.let(::encodeHlc) ?: "-"} ${place?.let(::encodeHlc) ?: "-"} $url"

        fun with(later: Decision) = Decision(Hlc.newest(mark, later.mark), Hlc.newest(place, later.place), url)

        companion object {
            fun of(sql: SyncSql, record: SyncRecord.ChapterState) = Decision(
                markedAt(sql, record),
                record.hlc.takeIf { isPlaced(sql, record) }, record.chapterUrl,
            )
        }
    }

    private class Known(
        val url: String, val titles: List<String>, val others: Set<String>, val decision: Decision?,
        /** Stored by an earlier version, and nothing was noted of its text yet. */
        val earlier: Boolean, val listed: Boolean,
    ) {
        /** With what was just written of it. The other chapters of the book are not read again for that: there can be thousands. */
        fun with(titles: List<String> = this.titles, others: Collection<String> = this.others) =
            Known(url, titles, others.toSet(), decisionIn(others.toList()), earlier, listed)
    }

    private val present by lazy { sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'source_chapter_identities'") { true }.isNotEmpty() }
    private val novels = HashMap<NovelKey, MutableMap<String, Known>>()

    private fun of(key: NovelKey): Map<String, Known> = if (!present) emptyMap() else novels.getOrPut(key) {
        sql.query(
            "SELECT chapter_url, titles, others, text = '' AND pictures = '', listed FROM source_chapter_identities " +
                "WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url),
        ) {
            val others = splitTitles(it.text(2)!!)
            Known(it.text(0)!!, splitTitles(it.text(1)!!), others.toSet(), decisionIn(others), it.long(3) == 1L, it.long(4) == 1L)
        }.associateByTo(HashMap()) { it.url }
    }

    private fun keep(key: NovelKey, known: Known) {
        novels[key]?.put(known.url, known)
    }

    /** Whether [url] is a chapter of a source EPUB of this library. */
    fun has(key: NovelKey, url: String): Boolean = url in of(key)

    /** The chapters of the book that the file has now. */
    fun listed(key: NovelKey): Set<String> = of(key).values.filter { it.listed }.mapTo(HashSet()) { it.url }

    fun decision(key: NovelKey, url: String): Decision? = of(key)[url]?.decision

    /** Keeps what is known of the last [decision] about this chapter: the later mark, and the later place. */
    fun decided(key: NovelKey, url: String, decision: Decision) {
        val known = of(key)[url] ?: return
        val line = (known.decision?.with(decision) ?: decision).toString()
        if (line in known.others || decision.mark == null && decision.place == null) return
        val lines = known.others.filterNot { it.startsWith(DECIDED) } + line
        sql.execute(
            "UPDATE source_chapter_identities SET others = ? WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(lines.joinToString("\n"), key.sourceId, key.url, url),
        )
        keep(key, known.with(others = lines))
    }

    /** Marks the chapter's last decision as belonging to its current address [url] now. */
    fun settledAt(key: NovelKey, url: String) {
        val known = of(key)[url] ?: return
        val decision = known.decision ?: return
        if (decision.url == url) return
        val line = Decision(decision.mark, decision.place, url).toString()
        val lines = known.others.filterNot { it.startsWith(DECIDED) } + line
        sql.execute(
            "UPDATE source_chapter_identities SET others = ? WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(lines.joinToString("\n"), key.sourceId, key.url, url),
        )
        keep(key, known.with(others = lines))
    }

    /** Whether a book is a source EPUB here. */
    fun hasNovel(key: NovelKey): Boolean = of(key).isNotEmpty()

    private val numbers = HashMap<NovelKey, EpubNumbers?>()
    private val marks = HashMap<NovelKey, HashMap<String, String>>()
    private val said = HashMap<SyncRecord.Resume, SyncRecord.Resume>()
    private val writers by lazy { NumberWriters(sql) }

    private fun numbersOf(key: NovelKey): EpubNumbers? = numbers.getOrPut(key) { savedNumbers(sql, key) }

    /** Whether the chapters of the book left the numbers of earlier versions. */
    fun hasMoved(key: NovelKey): Boolean = numbersOf(key) != null

    /** Whether [url] is an address that earlier versions gave a chapter of the book, and none has now. */
    fun isEarlier(key: NovelKey, url: String): Boolean = sourceChapterPlace(key.url, url) != null && hasMoved(key)

    /**
     * The address of the chapter here that something under such an [earlier address][isEarlier] is about, or null when that
     * is in doubt or in no list. The two apps numbered an EPUB differently: [hlc] says whose number it is, or [writer].
     */
    fun chapterAt(key: NovelKey, url: String, title: String?, hlc: Hlc?, writer: NumberingApp? = hlc?.let { writers.of(it.deviceId) }): String? =
        sourceChapterPlace(key.url, url)?.let { numbersOf(key)?.chapterAt(it, title, writer) }

    /** The same for a [record] of the account. When only the app that made it could say more, the account is asked which one that was. */
    fun chapterOf(key: NovelKey, record: SyncRecord.ChapterState): String? =
        chapterAt(key, record.chapterUrl, record.chapterTitle, record.hlc) ?: null.also { writers.ask(record.hlc.deviceId) }

    /**
     * Where the account resumes the book, as a chapter here: a device with an earlier version says it by an old number.
     * When it is in doubt which chapter that is, only a title that no other has says more. The record as it is otherwise.
     */
    fun here(key: NovelKey, resume: SyncRecord.Resume): SyncRecord.Resume = said.getOrPut(resume) {
        val url = earlierUrl(key, resume) ?: return@getOrPut resume
        val now = chapterAt(key, url, resume.chapterTitle, resume.hlc)
            ?: named(key, listed(key).associateWith { "" }, resume.chapterTitle) ?: return@getOrPut resume
        resume.copy(chapterId = SyncIds.chapterId(resume.novelId, now), anchor = null)
    }

    private fun earlierUrl(key: NovelKey, resume: SyncRecord.Resume): String? =
        numbersOf(key)?.numberOf(resume.chapterId, resume.novelId, key.url)?.let { "${key.url}/$it" }

    /** Whether the account resumes the book by an address that earlier versions gave a chapter, and none has now. */
    fun isEarlier(key: NovelKey, resume: SyncRecord.Resume): Boolean = earlierUrl(key, resume) != null

    /** The chapter here that [resume] names by an old number, without any doubt. Otherwise the account is asked as for [chapterOf]. */
    fun certain(key: NovelKey, resume: SyncRecord.Resume): String? = earlierUrl(key, resume)?.let { url ->
        chapterAt(key, url, resume.chapterTitle, resume.hlc) ?: null.also { writers.ask(resume.hlc.deviceId) }
    }

    private fun marksOf(key: NovelKey) = marks.getOrPut(key) { HashMap(numberedMarks(sql, key)) }

    /**
     * Whether the mark or place of the chapter came under an old number and may have been meant for another one. It stays
     * on this computer until the reader does something to the chapter.
     */
    fun isDoubted(key: NovelKey, url: String): Boolean = marksOf(key)[url] == DOUBTED

    /** Something that is about this very chapter came. */
    fun endDoubt(key: NovelKey, url: String) {
        if (!isDoubted(key, url)) return
        marksOf(key).remove(url)
        sql.execute("DELETE FROM numbered_marks WHERE source_id = ? AND novel_url = ? AND chapter_url = ?", listOf(key.sourceId, key.url, url))
    }

    /** Forgets what is known of the last decision about the chapter: the account took it back. */
    fun undecided(key: NovelKey, url: String) {
        val known = of(key)[url]?.takeIf { it.decision != null } ?: return
        val lines = known.others.filterNot { it.startsWith(DECIDED) }
        sql.execute(
            "UPDATE source_chapter_identities SET others = ? WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(lines.joinToString("\n"), key.sourceId, key.url, url),
        )
        keep(key, known.with(others = lines))
    }

    /**
     * Whether what has this [title] and stamp, at the address [url], is about another chapter than the one called
     * [name] here. [texts] are read only for a chapter an earlier version stored.
     */
    fun isOfAnother(key: NovelKey, url: String, name: String?, title: String?, hlc: Hlc?, texts: () -> List<String> = { emptyList() }): Boolean {
        // Such an address names the file too, and in it no other chapter.
        if (hasLastingAddress(url)) return false
        val known = of(key)[url] ?: return false
        if (hlc != null && known.others.isNotEmpty() && encodeHlc(hlc) in known.others) return true
        if (title == null || isTitleOf(known.titles + listOfNotNull(name), title)) return false
        if (!known.earlier || !isEarlierTitleOf(name.orEmpty(), texts(), title)) return true
        // Its text is not read again for the next record.
        sql.execute(
            "UPDATE source_chapter_identities SET titles = titles || char(10) || ? WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(title.replace('\n', ' '), key.sourceId, key.url, url),
        )
        keep(key, known.with(titles = known.titles + title.replace('\n', ' ')))
        return false
    }

    /** True once for a chapter and edition: what was read of it is sent another time then, and no more. */
    fun sendsAgain(key: NovelKey, url: String): Boolean {
        val first = sql.query(
            "SELECT 1 FROM source_chapter_identities WHERE source_id = ? AND novel_url = ? AND chapter_url = ? AND instr(others, '$SENT_AGAIN') = 0",
            listOf(key.sourceId, key.url, url),
        ) { true }
        if (first.isEmpty()) return false
        sql.execute(
            "UPDATE source_chapter_identities SET others = others || char(10) || '$SENT_AGAIN' WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
            listOf(key.sourceId, key.url, url),
        )
        of(key)[url]?.let { keep(key, it.with(others = it.others + SENT_AGAIN)) }
        return true
    }

    /**
     * The one chapter here that has this [title], when the title is more than a number. Continue may open it where a
     * record of another edition has it at another address. No mark or place goes by it. [names] are the listed
     * chapters with the names they have now.
     */
    fun named(key: NovelKey, names: Map<String, String>, title: String?): String? {
        val listed = of(key).values.filter { it.listed && it.url in names && syncedChapterUrl(it.url) != null }
        return title?.let { chapterNamed(listed.map { chapter -> chapter.titles + names.getValue(chapter.url) }, it) }?.let { listed[it].url }
    }

    companion object {
        /** A line among the stamps of a chapter's identity. */
        const val SENT_AGAIN = "sent again"
        private const val DECIDED = "decided "

        fun decisionIn(lines: List<String>): Decision? = lines.firstOrNull { it.startsWith(DECIDED) }?.removePrefix(DECIDED)
            ?.split(' ', limit = 3)?.let { (mark, place, url) -> Decision(stamp(mark), stamp(place), url) }

        /** Forgets every last decision, when the library goes to another account: that one never heard of them. */
        fun forgetDecisions(sql: SyncSql) {
            val rows = sql.query(
                "SELECT source_id, novel_url, chapter_url, others FROM source_chapter_identities WHERE instr(others, '$DECIDED') > 0",
            ) { listOf(it.long(0), it.text(1), it.text(2)) to splitTitles(it.text(3)!!) }
            for ((chapter, lines) in rows) sql.execute(
                "UPDATE source_chapter_identities SET others = ? WHERE source_id = ? AND novel_url = ? AND chapter_url = ?",
                listOf(lines.filterNot { it.startsWith(DECIDED) }.joinToString("\n")) + chapter,
            )
        }

        private fun stamp(text: String) = text.takeIf { it != "-" }?.let(::decodeHlc)

        /**
         * Whether somebody ever read the chapter. Without that, "unread" is no decision of theirs: the record is of a place.
         * One without a place either can only be of a mark, of a chapter that nobody knows the first read of.
         */
        private val SyncRecord.ChapterState.isMarked get() = read || firstReadAt != null || progress == null

        /**
         * When the mark that the [record] has was made, or null when it has none. An "unread" that the record does not show is
         * known by the change to it ([noteChange]), and stays one when only the place changes after that.
         */
        fun markedAt(sql: SyncSql, record: SyncRecord.ChapterState): Hlc? = if (record.isMarked) record.hlc else
            sql.query("SELECT value FROM settings WHERE name = ?", listOf(WENT_UNREAD + record.chapterId)) { it.text(0) }.firstOrNull()?.let(::decodeHlc)

        private const val WENT_BACK = "went_back:"
        private const val WENT_UNREAD = "went_unread:"

        /**
         * The account's [record] of a chapter of a source EPUB took the place of [previous], about the same chapter. That it is
         * at the start now, and was not, is a place: the reader went back there. That it is not finished any more is a mark.
         */
        fun noteChange(sql: SyncSql, previous: SyncRecord.ChapterState, record: SyncRecord.ChapterState) {
            if (record.read) forgetUnread(sql, record.chapterId)
            else if (previous.read) sql.execute(
                "INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)", listOf(WENT_UNREAD + record.chapterId, encodeHlc(record.hlc)),
            )
            // It showed until now, and a place hides it.
            else if (previous.isMarked && !record.isMarked) sql.execute(
                "INSERT OR IGNORE INTO settings (name, value) VALUES (?, ?)", listOf(WENT_UNREAD + record.chapterId, encodeHlc(previous.hlc)),
            )
            if (record.read || record.progress?.fraction != 0.0 || (previous.progress?.fraction ?: 0.0) <= 0.0) return
            sql.execute("INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)", listOf(WENT_BACK + record.chapterId, encodeHlc(record.hlc)))
        }

        /** The account took the record of the chapter back. */
        fun forgetUnread(sql: SyncSql, chapterId: String) = sql.execute("DELETE FROM settings WHERE name = ?", listOf(WENT_UNREAD + chapterId))

        /** For another account. */
        fun forgetChanges(sql: SyncSql) {
            for (prefix in listOf(WENT_BACK, WENT_UNREAD)) sql.execute("DELETE FROM settings WHERE substr(name, 1, ${prefix.length}) = '$prefix'")
        }

        /**
         * Whether the [record] says where the reader was. At the start of a chapter they were only if it says "unread" too, has
         * the chapter's lasting address, or changed to that ([noteChange]): under a number, a chapter that nobody was in says 0 as well.
         */
        fun isPlaced(sql: SyncSql, record: SyncRecord.ChapterState): Boolean {
            val fraction = record.progress?.fraction ?: return false
            return fraction > 0.0 || !record.read && (markedAt(sql, record) != null || hasLastingAddress(record.chapterUrl) ||
                sql.query("SELECT value FROM settings WHERE name = ?", listOf(WENT_BACK + record.chapterId)) { it.text(0) }.firstOrNull() == encodeHlc(record.hlc))
        }
    }
}
