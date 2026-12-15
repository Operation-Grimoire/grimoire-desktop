package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.decodeReadingCheckpoint
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.storage.encodeReadingCheckpoint
import io.grimoire.reading.storage.encodeReadingStateRecord
import java.sql.Connection

/** Marks a chapter URL in the middle of a move. No real URL holds a NUL. */
private const val MOVING = "\u0000moving:"

/** Tables with one row per chapter of a book, keyed (source_id, novel_url, chapter_url). */
private val CHAPTER_TABLES = listOf("contents", "reading_checkpoints", "reading_states", "opened_history", "library_updates", "download_queue")

/**
 * Moves a stored book, and every row keyed by it, from [from] to [to], and renames each chapter
 * URL by [chapter]. [from] and [to] may be the same book, to rename only its chapters. A chapter
 * mapped to null loses its rows. Replay receipts of renamed chapters are dropped: no command made
 * under the old key can be replayed. Callers hold a transaction.
 */
internal fun Connection.rekeyBook(from: NovelKey, to: NovelKey, chapter: (String) -> String?) {
    // Parent and child rows move one statement at a time; the keys only agree again at the end.
    execute("PRAGMA defer_foreign_keys=ON")
    val book = query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?", from.sourceId, from.url) {
        readBookRow(it, emptyList())
    }.single()
    require(from == to || query("SELECT 1 FROM books WHERE source_id=? AND novel_url=?", to.sourceId, to.url) { true }.isEmpty()) {
        "A book is already stored under the new key"
    }
    putBook(book.copy(
        key = to,
        novel = book.novel.copy(url = to.url),
        chapters = book.chapters.mapNotNull { c -> chapter(c.url)?.let { c.copy(url = it) } },
        position = book.position?.let { p -> chapter(p.chapterUrl)?.let { p.copy(chapterUrl = it) } },
        resumeChapterUrl = book.resumeChapterUrl?.let(chapter),
        portableProgress = book.portableProgress.mapNotNull { (url, progress) -> chapter(url)?.let { it to progress } }.toMap(),
    ))
    val receipts = query("SELECT DISTINCT chapter_url FROM reading_state_receipts WHERE source_id=? AND novel_url=?",
        from.sourceId, from.url) { it.getString(1) }
    for (url in receipts) if (from != to || chapter(url) != url) {
        execute("DELETE FROM reading_state_receipts WHERE source_id=? AND novel_url=? AND chapter_url=?", from.sourceId, from.url, url)
    }
    val where = "WHERE source_id=? AND novel_url=? AND chapter_url=?"
    for (table in CHAPTER_TABLES) {
        val urls = query("SELECT chapter_url FROM $table WHERE source_id=? AND novel_url=?", from.sourceId, from.url) { it.getString(1) }
        val targets = urls.associateWith(chapter)
        for ((url, target) in targets) if (target == null) execute("DELETE FROM $table $where", from.sourceId, from.url, url)
        val kept = targets.mapNotNull { (url, target) -> target?.let { url to it } }
        require(kept.map { it.second }.toSet().size == kept.size) { "Two chapters of a book would share one URL" }
        val moving = kept.filter { (url, target) -> from != to || target != url }
        // Through a URL no chapter has, so one chapter can take the URL another is leaving.
        for ((url, target) in moving) {
            execute("UPDATE $table SET source_id=?, novel_url=?, chapter_url=? $where", to.sourceId, to.url, MOVING + target,
                from.sourceId, from.url, url)
        }
        for ((_, target) in moving) {
            execute("UPDATE $table SET chapter_url=? $where", target, to.sourceId, to.url, MOVING + target)
            val key = ChapterKey(to, target)
            // These two carry their key inside the stored state as well.
            when (table) {
                "reading_states" -> query("SELECT state FROM reading_states $where", to.sourceId, to.url, target) { it.getString(1) }
                    .single().let { decodeReadingStateRecord(it) }.let { record ->
                        execute("UPDATE reading_states SET state=? $where",
                            encodeReadingStateRecord(record.copy(value = record.value.copy(key = key))), to.sourceId, to.url, target)
                    }
                "reading_checkpoints" -> query("SELECT state FROM reading_checkpoints $where", to.sourceId, to.url, target) { it.getString(1) }
                    .single().let { decodeReadingCheckpoint(it) }.let { state ->
                        val binding = state.binding.copy(observation = state.binding.observation.copy(key = key))
                        execute("UPDATE reading_checkpoints SET state=? $where",
                            encodeReadingCheckpoint(state.copy(binding = binding, anchor = state.anchor?.copy(key = key))),
                            to.sourceId, to.url, target)
                    }
            }
        }
    }
    if (from != to) {
        execute("UPDATE update_issues SET source_id=?, novel_url=? WHERE source_id=? AND novel_url=?", to.sourceId, to.url, from.sourceId, from.url)
        execute("DELETE FROM books WHERE source_id=? AND novel_url=?", from.sourceId, from.url)
    }
}

/**
 * SQL10: imported books take the cloud's key, `epub:sha256:<hex>` or `txt:sha256:<hex>`. Desktop
 * has always keyed them by the SHA-256 of the original file, so only the spelling changes, and
 * chapter URLs keep their number (`<url>/<n>`). An EPUB imported before this version has no kept
 * original, so its chapters stay numbered until the same file is imported again.
 */
internal fun rekeyImportedBooks(db: Connection) {
    db.query("SELECT novel_url FROM books WHERE source_id=?", ANDROID_LOCAL_SOURCE_ID) { it.getString(1) }
        .filter(ImportedBookIdentity::isLegacy)
        .forEach { url ->
            db.rekeyBook(NovelKey(ANDROID_LOCAL_SOURCE_ID, url), NovelKey(ANDROID_LOCAL_SOURCE_ID, ImportedBookIdentity.canonical(url)),
                ImportedBookIdentity::canonical)
        }
}

/**
 * SQL12: an imported EPUB's chapters take the canonical, percent-encoded href ([ImportedBookIdentity]),
 * which Android derives from the same file. Only the spelling changes, so everything kept for a
 * chapter moves with it. Numbered chapters stay numbered until the same file is imported again.
 */
internal fun encodeImportedChapters(db: Connection) {
    db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url LIKE 'epub:sha256:%'", ANDROID_LOCAL_SOURCE_ID) {
        readBookRow(it, emptyList())
    }.forEach { book ->
        val encoded = book.chapters.associate { it.url to ImportedBookIdentity.encoded(book.key.url, it.url) }
        // Two names that become one could not both be kept. Only a file name with a `#` can do that.
        if (encoded.values.toSet().size < encoded.size || encoded.all { (from, to) -> from == to }) return@forEach
        db.rekeyBook(book.key, book.key) { url -> encoded[url] ?: ImportedBookIdentity.encoded(book.key.url, url) }
    }
}
