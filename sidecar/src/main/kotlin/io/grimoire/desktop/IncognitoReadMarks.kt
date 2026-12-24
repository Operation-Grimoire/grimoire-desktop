package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.storage.ReadingStateRecord
import java.sql.Connection

/**
 * SQL20: the chapters that are read here only because they were finished in incognito. Their row in
 * `reading_states` says read, and sync never hears of it, not even once incognito is off: to sync such a
 * chapter is unread, and was first read at `first_read_at`, as before incognito. The mark is written before
 * the read state it belongs to, in the same transaction, so that the sync triggers see it; it goes with
 * that row.
 */
internal const val CREATE_INCOGNITO_READ_MARKS = """CREATE TABLE IF NOT EXISTS incognito_read_marks(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL, first_read_at INTEGER,
    PRIMARY KEY(source_id,novel_url,chapter_url),
    FOREIGN KEY(source_id,novel_url,chapter_url) REFERENCES reading_states(source_id,novel_url,chapter_url)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED)"""

/** What sync may know of a chapter with a mark: that it is unread, and when it was first read before incognito. */
internal data class IncognitoReadMark(val firstReadAt: Long?)

private const val ONE_CHAPTER = "WHERE source_id=? AND novel_url=? AND chapter_url=?"

internal fun Connection.incognitoReadMark(key: ChapterKey): IncognitoReadMark? =
    query("SELECT first_read_at FROM incognito_read_marks $ONE_CHAPTER", key.novel.sourceId, key.novel.url, key.url) {
        IncognitoReadMark(it.getLong(1).takeUnless { _ -> it.wasNull() })
    }.singleOrNull()

/** The marks of a novel's chapters, by URL. */
internal fun Connection.incognitoReadMarks(key: NovelKey): Map<String, IncognitoReadMark> =
    query("SELECT first_read_at, chapter_url FROM incognito_read_marks WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
        val firstReadAt = it.getLong(1).takeUnless { _ -> it.wasNull() }
        it.getString(2) to IncognitoReadMark(firstReadAt)
    }.toMap()

internal fun Connection.putIncognitoReadMark(key: ChapterKey, mark: IncognitoReadMark) {
    execute("INSERT OR REPLACE INTO incognito_read_marks VALUES(?,?,?,?)", key.novel.sourceId, key.novel.url, key.url, mark.firstReadAt)
}

internal fun Connection.dropIncognitoReadMark(key: ChapterKey) {
    execute("DELETE FROM incognito_read_marks $ONE_CHAPTER", key.novel.sourceId, key.novel.url, key.url)
}

/** This record as sync may know it, when its chapter has [mark]. */
internal fun ReadingStateRecord.behind(mark: IncognitoReadMark?): ReadingStateRecord =
    if (mark == null) this else copy(value = value.copy(status = ReadStatus.UNREAD, firstReadAt = mark.firstReadAt))
