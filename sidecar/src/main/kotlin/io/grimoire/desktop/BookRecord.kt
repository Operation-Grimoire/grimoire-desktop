package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.*
import io.grimoire.reading.NovelKey
import org.json.JSONArray
import org.json.JSONObject
import java.sql.Connection
import java.sql.ResultSet

/**
 * The `metadata` JSON of a book. Fields that sync reads and writes (membership, category, rating,
 * title and author overrides) are columns of `books` since schema 9 and are not in it; see [putBook].
 */
internal fun encodeBook(book: SavedBook): JSONObject = JSONObject()
    .put("sourceId", book.key.sourceId).put("url", book.key.url).put("title", book.novel.title)
    .put("language", book.novel.language.name).put("author", book.novel.author)
    .put("description", book.novel.description)
    .put("thumbnailUrl", book.novel.thumbnailUrl).put("genres", JSONArray(book.novel.genres)).put("status", book.novel.status.name)
    .put("downloaded", JSONArray(book.downloaded.toList()))
    .put("chapters", JSONArray(book.chapters.map { chapter -> JSONObject()
        .put("url", chapter.url).put("name", chapter.name).put("locked", chapter.locked)
        .put("translator", chapter.translator).put("number", chapter.chapterNumber).put("uploadDate", chapter.uploadDate) }))
    .apply { book.position?.let { put("position", JSONObject().put("chapterUrl", it.chapterUrl)
        .put("paragraph", it.paragraph).put("offset", it.offset)
        .apply { if (it.portableFallback) put("portableFallback", true) }) } }
    .apply { book.resumeChapterUrl?.let { put("resumeChapterUrl", it) } }
    .apply { book.resumeServiceAt?.let { put("resumeServiceAt", it) } }
    .apply { book.resumeOpenedAt?.let { put("resumeOpenedAt", it) } }
    .apply { book.unreadResetAt?.let { put("unreadResetAt", it) } }
    .apply { if (book.resumeAdopted) put("resumeAdopted", true) }
    .apply {
        if (book.portableProgress.isNotEmpty()) put("portableProgress", JSONObject().apply {
            book.portableProgress.forEach { (url, progress) ->
                put(url, JSONObject().put("fraction", progress.fraction).put("index", progress.index)
                    .put("offset", progress.offset).put("anchorFraction", progress.anchorFraction)
                    .apply { if (progress.privatePlace) put("privatePlace", true) })
            }
        })
    }
    .put("lastReadAt", book.lastReadAt)
    .put("lastUpdated", book.lastUpdated)
    .put("addedAt", book.addedAt)
    .put("readerTextAlign", book.readerTextAlign.name)
    .put("chapterSortOrder", book.chapterSortOrder.name)
    .apply { if (book.chaptersIncomplete) put("chaptersIncomplete", true) }
    .apply {
        val a = book.alerts
        if (a.any) put("alerts", JSONObject().put("notify", a.notify).put("notifyLocked", a.notifyLocked).put("autoDownload", a.autoDownload))
    }
    .apply {
        val ov = JSONObject()
        book.overrides.description?.let { ov.put("description", it) }
        book.overrides.status?.let { ov.put("status", it.name) }
        book.overrides.genres?.let { ov.put("genres", JSONArray(it)) }
        book.overrides.customCoverUrl?.let { ov.put("customCoverUrl", it) }
        if (!ov.isEmpty) put("overrides", ov)
    }

internal fun decodeBook(root: JSONObject): SavedBook {
    val key = NovelKey(root.getLong("sourceId"), root.getString("url"))
    val novel = Novel(key.url, root.getString("title"), Language.valueOf(root.getString("language")),
        author = root.optString("author").takeIf(String::isNotEmpty),
        description = root.optString("description").takeIf(String::isNotEmpty),
        // Cover, genres and status were added later; older records read without them.
        thumbnailUrl = root.optString("thumbnailUrl").takeIf(String::isNotEmpty),
        genres = root.optJSONArray("genres")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty(),
        status = NovelStatus.entries.firstOrNull { it.name == root.optString("status") } ?: NovelStatus.UNKNOWN,
        initialized = true)
    val chapters = root.getJSONArray("chapters").let { array -> (0 until array.length()).map { index ->
        val c = array.getJSONObject(index)
        Chapter(c.getString("url"), c.getString("name"), c.getLong("uploadDate"), c.getFloat("number"), c.optString("translator", null), locked = c.getBoolean("locked"))
    } }
    val downloaded = root.getJSONArray("downloaded").let { array -> (0 until array.length()).map(array::getString).toSet() }
    val position = root.optJSONObject("position")?.let {
        ReadPosition(it.getString("chapterUrl"), it.getInt("paragraph"), it.getInt("offset"),
            it.optBoolean("portableFallback")).also { p ->
            require(p.paragraph >= 0 && p.offset >= 0)
        }
    }
    val overrides = root.optJSONObject("overrides")?.let { ov ->
        NovelOverrides(
            title = if (ov.has("title") && !ov.isNull("title")) ov.getString("title") else null,
            author = if (ov.has("author") && !ov.isNull("author")) ov.getString("author") else null,
            description = if (ov.has("description") && !ov.isNull("description")) ov.getString("description") else null,
            status = if (ov.has("status") && !ov.isNull("status")) NovelStatus.entries.firstOrNull { it.name == ov.getString("status") } else null,
            genres = if (ov.has("genres") && !ov.isNull("genres")) ov.getJSONArray("genres").let { arr -> (0 until arr.length()).map(arr::getString) } else null,
            customCoverUrl = if (ov.has("customCoverUrl") && !ov.isNull("customCoverUrl")) ov.getString("customCoverUrl") else null,
        )
    } ?: NovelOverrides()

    return SavedBook(
        key = key,
        novel = novel,
        chapters = chapters,
        // Before schema 9, and in the legacy library.json, these five fields were in the JSON.
        favorite = root.optBoolean("favorite", false),
        downloaded = downloaded,
        position = position,
        resumeChapterUrl = if (root.isNull("resumeChapterUrl")) null else root.getString("resumeChapterUrl"),
        resumeOpenedAt = if (root.has("resumeOpenedAt") && !root.isNull("resumeOpenedAt")) root.getLong("resumeOpenedAt") else null,
        unreadResetAt = if (root.isNull("unreadResetAt")) null else root.getLong("unreadResetAt"),
        resumeServiceAt = if (root.isNull("resumeServiceAt")) null else root.getLong("resumeServiceAt"),
        resumeAdopted = root.optBoolean("resumeAdopted", false),
        categoryId = if (root.has("categoryId") && !root.isNull("categoryId")) root.getLong("categoryId") else null,
        lastReadAt = root.optLong("lastReadAt", 0L),
        lastUpdated = root.optLong("lastUpdated", 0L),
        addedAt = root.optLong("addedAt", 0L),
        userRating = if (root.has("userRating") && !root.isNull("userRating")) root.getInt("userRating").coerceIn(1, 10) else null,
        readerTextAlign = ReaderTextAlign.entries.firstOrNull { it.name == root.optString("readerTextAlign") } ?: ReaderTextAlign.AUTO,
        chapterSortOrder = ChapterSort.entries.firstOrNull { it.name == root.optString("chapterSortOrder") } ?: ChapterSort.NUMBER_ASC,
        overrides = overrides,
        chaptersIncomplete = root.optBoolean("chaptersIncomplete", false),
        alerts = root.optJSONObject("alerts")?.let {
            NewChapterAlerts(it.optBoolean("notify"), it.optBoolean("notifyLocked"), it.optBoolean("autoDownload"))
        } ?: NewChapterAlerts(),
        portableProgress = root.optJSONObject("portableProgress")?.let { entries ->
            entries.keySet().associateWith { url ->
                val progress = entries.getJSONObject(url)
                PortableChapterProgress(progress.getDouble("fraction"),
                    progress.optInt("index", -1).takeIf { it >= 0 },
                    progress.optInt("offset", -1).takeIf { it >= 0 },
                    progress.optDouble("anchorFraction").takeIf { it.isFinite() && it in 0.0..1.0 },
                    progress.optBoolean("privatePlace", false))
            }
        }.orEmpty(),
    )
}

/** The columns [readBookRow] reads, in order. */
internal const val BOOK_COLUMNS = "source_id,novel_url,metadata,favorite,category_id,user_rating,override_title,override_author"

/**
 * Writes a whole book: its synced fields as columns, the rest as metadata JSON. Every write of a
 * whole book by the app goes through here. Moving books between categories updates `category_id`
 * alone, and sync writes the columns it owns; a novel sync adds is inserted by
 * `DesktopLibraryMirror` on its own connection, with the same columns.
 */
internal fun Connection.putBook(book: SavedBook) {
    execute(
        """INSERT INTO books($BOOK_COLUMNS) VALUES(?,?,?,?,?,?,?,?)
        ON CONFLICT(source_id,novel_url) DO UPDATE SET metadata=excluded.metadata, favorite=excluded.favorite,
        category_id=excluded.category_id, user_rating=excluded.user_rating,
        override_title=excluded.override_title, override_author=excluded.override_author""",
        book.key.sourceId, book.key.url, encodeBook(book).apply { remove("downloaded") }.toString(),
        if (book.favorite) 1 else 0, book.categoryId, book.userRating?.coerceIn(1, 10),
        book.overrides.title, book.overrides.author,
    )
}

/** A `books` row selected with [BOOK_COLUMNS]. */
internal fun readBookRow(row: ResultSet, downloaded: Collection<String>): SavedBook {
    val book = decodeBook(JSONObject(row.getString(3)).put("downloaded", JSONArray(downloaded)))
    require(book.key == NovelKey(row.getLong(1), row.getString(2))) { "Desktop novel identity mismatch" }
    return book.withColumns(row.getInt(4) == 1, row.getLong(5).takeUnless { row.wasNull() },
        row.getInt(6).takeUnless { row.wasNull() }, row.getString(7), row.getString(8))
}

private fun SavedBook.withColumns(favorite: Boolean, categoryId: Long?, userRating: Int?, title: String?, author: String?) =
    copy(favorite = favorite, categoryId = categoryId, userRating = userRating,
        overrides = overrides.copy(title = title, author = author))
