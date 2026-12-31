package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.storage.encodeReadingStateRecord
import java.sql.Connection

/*
 * A novel opened from Browse is keyed by the URL its listing gave, as Android keys it
 * (`NovelDetailViewModel.novelUrl`): what the source's `getNovelDetails` returns may be spelled
 * otherwise, such as NovelBuddy's `https://novelbuddy.me/<slug>` for a listed `/<slug>`, and the
 * sync id is made from the key. Desktop before this version keyed such a novel by the details URL,
 * so the same novel added on both apps synced as two. What is here folds an old desktop key into
 * the listing's, with everything stored under it.
 */

/**
 * Whether [absolute] is [relative] written out in full: an http(s) URL whose path, query and
 * fragment are exactly [relative], a path from the root. Both then name one page of one site,
 * so one novel of a source.
 */
internal fun isAbsoluteSpellingOf(absolute: String, relative: String): Boolean =
    relative.startsWith("/") && !relative.startsWith("//") && rootRelative(absolute) == relative

private val HTTP_ORIGIN = Regex("^https?://[^/?#\\s]+", RegexOption.IGNORE_CASE)

/** What follows the origin of an http(s) [url] when that is a path from the root, or null. */
private fun rootRelative(url: String): String? =
    HTTP_ORIGIN.find(url)?.let { url.substring(it.range.last + 1) }?.takeIf { it.startsWith("/") && !it.startsWith("//") }

/**
 * The stored books of one source that name the same novel as another stored book, each with the
 * key it folds into: an absolute URL into the root-relative path it spells out
 * ([isAbsoluteSpellingOf]). Android, which keys by the listing, has the relative one.
 */
internal fun Connection.respelledBooks(): Map<NovelKey, NovelKey> {
    val keys = query("SELECT source_id, novel_url FROM books WHERE source_id != ?", ANDROID_LOCAL_SOURCE_ID) {
        NovelKey(it.getLong(1), it.getString(2))
    }.toSet()
    return keys.mapNotNull { key ->
        val into = rootRelative(key.url)?.let { NovelKey(key.sourceId, it) }
        if (into != null && into in keys) key to into else null
    }.toMap()
}

/**
 * SQL14, and again whenever sync may have brought the other spelling: folds each book of
 * [respelledBooks] into the book keyed as Android keys it.
 */
internal fun foldRespelledBooks(db: Connection): Map<NovelKey, NovelKey> {
    val pairs = db.respelledBooks()
    for ((from, into) in pairs) db.foldBook(from, into)
    return pairs
}

/**
 * Moves the book stored under [from] to [into], another spelling of the same novel of the same source,
 * and everything kept for it: chapter list, read states, downloads, positions, history, update feed
 * and issues, queued downloads and its NovelUpdates link. When [into] is stored as well the two become
 * one, and nothing either has is lost where the other has none:
 * - a chapter is read, and was first read, as either says (read wins, the earliest first read wins), and
 *   sync hears of it unless it was read in incognito only;
 * - a chapter's download and reading checkpoint come together from the side that downloaded it;
 * - history keeps the latest opening; the update feed, queue and issues keep [into]'s where both have one;
 * - the book is in the library if either was. Its category, rating and title and author come from
 *   [into] when [into] was in the library, else from [from]; its place in the book from the one read last.
 *
 * Sync sees [from] leave and [into] take what changed: the triggers note both. Callers hold a transaction.
 */
internal fun Connection.foldBook(from: NovelKey, into: NovelKey) {
    require(from != into && from.sourceId == into.sourceId) { "Only two spellings of one novel fold together" }
    if (hasSourceFile(from)) {
        // Source chapter URLs include the spelling of the parent URL.
        rekeyBook(from, from) { url -> if (url.startsWith(from.url + "/")) into.url + url.removePrefix(from.url) else url }
    }
    if (storedBook(into) != null) guardRekey(from, into) { it }
    val old = storedBook(from) ?: return
    val kept = storedBook(into) ?: return rekeyBook(from, into) { it }
    execute("PRAGMA defer_foreign_keys=ON")
    val where = "WHERE source_id=? AND novel_url=? AND chapter_url=?"
    fun urls(table: String, key: NovelKey, filter: String = "") =
        query("SELECT chapter_url FROM $table WHERE source_id=? AND novel_url=?$filter", key.sourceId, key.url) { it.getString(1) }.toSet()
    fun drop(table: String, key: NovelKey, url: String) = execute("DELETE FROM $table $where", key.sourceId, key.url, url)

    // Downloads: a chapter's text and its checkpoint go together, from the side that has the text.
    val oldContents = urls("contents", from)
    val keptContents = urls("contents", into)
    val oldDownloaded = urls("contents", from, " AND has_content=1")
    val keptDownloaded = urls("contents", into, " AND has_content=1")
    val oldAnchored = urls("reading_checkpoints", from)
    val keptAnchored = urls("reading_checkpoints", into)
    for (url in oldContents intersect keptContents) {
        val takeOld = (url in oldDownloaded && url !in keptDownloaded) ||
            (url in oldDownloaded == url in keptDownloaded && url in oldAnchored && url !in keptAnchored)
        // The checkpoint goes with its contents row (ON DELETE CASCADE).
        drop("contents", if (takeOld) into else from, url)
    }

    // Read state: read wins, and the earliest first read.
    for (url in urls("reading_states", from) intersect urls("reading_states", into)) {
        val a = query("SELECT state FROM reading_states $where", from.sourceId, from.url, url) { decodeReadingStateRecord(it.getString(1)) }.single()
        val b = query("SELECT state FROM reading_states $where", into.sourceId, into.url, url) { decodeReadingStateRecord(it.getString(1)) }.single()
        val key = ChapterKey(into, url)
        fun merged(a: ReadingCompletionState, b: ReadingCompletionState) = b.copy(
            key = key,
            status = when {
                a.status == ReadStatus.READ || b.status == ReadStatus.READ -> ReadStatus.READ
                b.status != ReadStatus.UNREAD -> b.status
                else -> a.status
            },
            firstReadAt = listOfNotNull(a.firstReadAt, b.firstReadAt).minOrNull(),
        )
        // A new intent revision, as sync writes one: a reader bound to the old one prepares again.
        fun put(value: ReadingCompletionState) = execute("UPDATE reading_states SET state=? $where",
            encodeReadingStateRecord(b.copy(intentRevision = b.intentRevision + 1, value = value, visual = null, audio = null)),
            into.sourceId, into.url, url)
        val aMark = incognitoReadMark(ChapterKey(from, url))
        val bMark = incognitoReadMark(key)
        if (aMark == null && bMark == null) {
            val value = merged(a.value, b.value)
            if (value != b.value) put(value)
        } else {
            // Read in incognito in one of them, at least. Sync hears only what it may know of the two.
            val known = merged(a.behind(aMark).value, b.behind(bMark).value)
            if (known.status == ReadStatus.READ) {
                if (bMark != null) put(b.behind(bMark).value)
                dropIncognitoReadMark(key)
                if (bMark != null || known != b.value) put(known)
            } else {
                putIncognitoReadMark(key, IncognitoReadMark(known.firstReadAt))
                put(merged(a.value, b.value))
            }
        }
        drop("reading_states", from, url)
    }

    // History keeps the latest opening of each chapter.
    for (url in urls("opened_history", from) intersect urls("opened_history", into)) {
        val at = { key: NovelKey -> query("SELECT opened_at FROM opened_history $where", key.sourceId, key.url, url) { it.getLong(1) }.single() }
        drop("opened_history", if (at(from) > at(into)) into else from, url)
    }
    // Chapter progress follows the copy read last, matching `foldedBook`'s `portableProgress`.
    val takeOldProgress = old.lastReadAt > kept.lastReadAt
    for (url in urls("chapter_progress", from) intersect urls("chapter_progress", into)) {
        drop("chapter_progress", if (takeOldProgress) into else from, url)
    }
    val chapterNotes = listOf("source_chapter_identities", "numbered_marks").filter { table ->
        query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", table) { true }.isNotEmpty()
    }
    for (table in listOf("library_updates", "download_queue") + chapterNotes) {
        for (url in urls(table, from) intersect urls(table, into)) drop(table, from, url)
    }

    putBook(foldedBook(old, kept))
    moveChapterRows(from, into) { it }
    if (query("SELECT 1 FROM update_issues WHERE source_id=? AND novel_url=?", into.sourceId, into.url) { true }.isEmpty()) {
        execute("UPDATE update_issues SET source_id=?, novel_url=? WHERE source_id=? AND novel_url=?", into.sourceId, into.url, from.sourceId, from.url)
    }
    moveSourceFile(from, into)
    moveNumbers(from, into)
    execute("DELETE FROM books WHERE source_id=? AND novel_url=?", from.sourceId, from.url)
    moveNuLink(from, into)
}

/** The one book [old] and [kept] become, under [kept]'s key. See [foldBook]. */
internal fun foldedBook(old: SavedBook, kept: SavedBook): SavedBook {
    // Library settings follow the copy that was in the library; [kept] when both or neither were.
    val owner = if (kept.favorite || !old.favorite) kept else old
    val other = if (owner === kept) old else kept
    // The place in the book follows the copy read last.
    val reader = if (old.lastReadAt > kept.lastReadAt) old else kept
    val fallbackReader = if (reader === old) kept else old
    val resumeOwner = if (reader.resumeChapterUrl != null) reader else fallbackReader
    val chapters = if (kept.chapters.isEmpty()) old.chapters
        else kept.chapters + old.chapters.filter { c -> kept.chapters.none { it.url == c.url } }
    // The source's details of [kept] win; [old] fills what a copy sync brought lacks.
    val novel = mergeNovelMetadata(old.novel, kept.novel).copy(url = kept.key.url)
    return kept.copy(
        novel = novel,
        chapters = chapters,
        favorite = kept.favorite || old.favorite,
        categoryId = owner.categoryId ?: other.categoryId,
        userRating = owner.userRating ?: other.userRating,
        overrides = owner.overrides.let { o ->
            val f = other.overrides
            o.copy(title = o.title ?: f.title, author = o.author ?: f.author, description = o.description ?: f.description,
                status = o.status ?: f.status, genres = o.genres ?: f.genres, customCoverUrl = o.customCoverUrl ?: f.customCoverUrl)
        },
        alerts = owner.alerts,
        readerTextAlign = owner.readerTextAlign,
        chapterSortOrder = owner.chapterSortOrder,
        position = reader.position ?: fallbackReader.position,
        resumeChapterUrl = resumeOwner.resumeChapterUrl,
        resumeOpenedAt = resumeOwner.resumeOpenedAt,
        resumeAdopted = resumeOwner.resumeAdopted,
        resumeServiceAt = resumeOwner.resumeServiceAt,
        portableProgress = (if (reader === old) kept.portableProgress + old.portableProgress else old.portableProgress + kept.portableProgress),
        lastReadAt = maxOf(old.lastReadAt, kept.lastReadAt),
        lastUpdated = maxOf(old.lastUpdated, kept.lastUpdated),
        addedAt = listOf(old.addedAt, kept.addedAt).filter { it > 0 }.minOrNull() ?: 0L,
        chaptersIncomplete = if (kept.chapters.isEmpty()) old.chaptersIncomplete else kept.chaptersIncomplete,
    )
}
