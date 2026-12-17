package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.storage.ReadingStateRecord
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.storage.encodeReadingStateRecord
import java.util.UUID

/** One book as the app writes it: the whole row at once, as [putBook] does. */
internal data class Book(
    val n: Int, val favorite: Boolean = true, val sourceId: Long = LibraryRows.SOURCE, val category: Long? = null, val rating: Int? = null,
    val title: String? = null, val author: String? = null, val description: String? = null,
    val name: String = "Novel $n", val chapters: List<Int>? = null, val lastUpdated: Long = 0,
)

/** The rows of one install's library, written the way the app writes them and read back as text. */
internal open class LibraryRows(val library: LocalLibrary) {
    fun exec(sql: String, vararg args: Any?) = library.extensionWrite { it.execute(sql, *args) }
    fun long(sql: String, vararg args: Any?): Long? =
        library.extensionRead { db -> db.query(sql, *args) { r -> r.getLong(1).takeUnless { r.wasNull() } }.firstOrNull() }
    fun text(sql: String, vararg args: Any?): String? =
        library.extensionRead { db -> db.query(sql, *args) { it.getString(1) }.firstOrNull() }

    fun key(n: Int, sourceId: Long = SOURCE) = NovelKey(sourceId, "/n/$n")

    /** Writes the whole row of a book, keeping its chapter list unless [Book.chapters] gives one. */
    fun save(book: Book): NovelKey {
        val key = key(book.n, book.sourceId)
        library.extensionWrite { db ->
            val old = db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
                readBookRow(it, emptyList())
            }.firstOrNull()
            val chapters = book.chapters?.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) } ?: old?.chapters.orEmpty()
            db.putBook(SavedBook(
                key = key,
                novel = Novel(key.url, book.name, Language.EN, author = "Author ${book.n}", description = book.description,
                    thumbnailUrl = "https://covers.test/${book.n}", initialized = true),
                chapters = chapters, favorite = book.favorite, categoryId = book.category, userRating = book.rating,
                lastUpdated = book.lastUpdated,
                overrides = NovelOverrides(title = book.title, author = book.author, description = book.description?.let { "Mine" }),
            ))
        }
        return key
    }

    /** A library book with these exact texts and this address, written whole as the app writes it. */
    fun saveRaw(
        url: String, title: String, author: String?, cover: String?, overrides: NovelOverrides = NovelOverrides(),
        category: Long? = null, rating: Int? = null, chapters: List<String> = emptyList(),
    ): NovelKey {
        val key = NovelKey(SOURCE, url)
        library.extensionWrite { db ->
            db.putBook(SavedBook(
                key = key, novel = Novel(url, title, Language.EN, author = author, thumbnailUrl = cover, initialized = true),
                chapters = chapters.mapIndexed { at, it -> Chapter(it, "Chapter $at", 0L, at.toFloat()) },
                favorite = true, categoryId = category, userRating = rating, overrides = overrides,
            ))
        }
        return key
    }

    fun markRead(key: NovelKey, url: String, firstReadAt: Long) = library.extensionWrite { db ->
        val value = ReadingCompletionState(ChapterKey(key, url), ReadStatus.READ, firstReadAt)
        db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.sourceId, key.url, url,
            encodeReadingStateRecord(ReadingStateRecord(UUID.randomUUID().toString(), 0, value)))
    }

    /** Adds a chapter to a book's list, as a refresh does; [read] or [firstReadAt] give it state, as a restore does. */
    fun chapter(n: Int, c: Int, read: Boolean = false, firstReadAt: Long? = null, sourceId: Long = SOURCE) {
        val key = key(n, sourceId)
        library.extensionWrite { db ->
            val old = db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?", key.sourceId, key.url) {
                readBookRow(it, emptyList())
            }.single()
            if (old.chapters.none { it.url == "/c/$c" }) {
                db.putBook(old.copy(chapters = old.chapters + Chapter("/c/$c", "Chapter $c", 0L, c.toFloat())))
            }
            if (read || firstReadAt != null) {
                val value = ReadingCompletionState(ChapterKey(key, "/c/$c"), if (read) ReadStatus.READ else ReadStatus.UNREAD, firstReadAt)
                db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.sourceId, key.url, "/c/$c",
                    encodeReadingStateRecord(ReadingStateRecord(UUID.randomUUID().toString(), 0, value)))
            }
        }
    }

    /** What a reading-state command does: prepare the row, then change it. */
    fun setRead(n: Int, c: Int, read: Boolean? = null, firstReadAt: Long? = KEEP, sourceId: Long = SOURCE) {
        val key = ChapterKey(key(n, sourceId), "/c/$c")
        library.extensionWrite { db ->
            val where = "WHERE source_id=? AND novel_url=? AND chapter_url=?"
            val old = db.query("SELECT state FROM reading_states $where", key.novel.sourceId, key.novel.url, key.url) {
                decodeReadingStateRecord(it.getString(1))
            }.firstOrNull() ?: ReadingStateRecord(UUID.randomUUID().toString(), 0, ReadingCompletionState(key, ReadStatus.UNKNOWN, null)).also {
                db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.novel.sourceId, key.novel.url, key.url,
                    encodeReadingStateRecord(it))
            }
            val status = when (read) { null -> old.value.status; true -> ReadStatus.READ; false -> ReadStatus.UNREAD }
            val first = if (firstReadAt == KEEP) old.value.firstReadAt else firstReadAt
            db.execute("UPDATE reading_states SET state=? $where",
                encodeReadingStateRecord(old.copy(intentRevision = old.intentRevision + 1, value = old.value.copy(status = status, firstReadAt = first))),
                key.novel.sourceId, key.novel.url, key.url)
        }
    }

    fun category(name: String, order: Int = 0, hidden: Boolean = false, isDefault: Boolean = false): Long {
        exec("INSERT INTO categories(name,sort_order,is_default,is_hidden) VALUES(?,?,?,?)", name, order, if (isDefault) 1 else 0, if (hidden) 1 else 0)
        return long("SELECT MAX(id) FROM categories")!!
    }

    /** Every column of a category row, written at once. */
    fun category(id: Long, name: String, order: Int = 0, hidden: Boolean = false, isDefault: Boolean = false) =
        exec("UPDATE categories SET name=?, sort_order=?, is_default=?, is_hidden=? WHERE id=?",
            name, order, if (isDefault) 1 else 0, if (hidden) 1 else 0, id)

    /** `n|favorite|category|rating|overrideTitle|overrideAuthor` of each book. */
    fun novels(): List<String> = library.extensionRead { db ->
        db.query("SELECT novel_url, favorite, category_id, user_rating, override_title, override_author FROM books ORDER BY rowid") {
            "${it.getString(1).removePrefix("/n/")}|${it.getLong(2)}|${it.getObject(3)}|${it.getObject(4)}|${it.getString(5)}|${it.getString(6)}"
        }
    }

    /** `n/c|read|firstReadAt` of each chapter in each book's list, in list order. */
    fun chapters(): List<String> = library.allBooks().flatMap { book ->
        book.chapters.map { chapter ->
            val state = library.readReadingState(ChapterKey(book.key, chapter.url))
            "${book.key.url.removePrefix("/n/")}/${chapter.url.removePrefix("/c/")}|" +
                "${if (state?.status == ReadStatus.READ) 1 else 0}|${state?.firstReadAt}"
        }
    }

    /** `id|name|order|hidden` of each category. */
    fun categories(): List<String> = library.categories().sortedBy { it.id }
        .map { "${it.id}|${it.name}|${it.sortOrder}|${if (it.isHidden) 1 else 0}" }

    /** The synced part of the library, with nothing in it that differs between devices. */
    fun library(): List<String> {
        val categories = library.categories().associateBy { it.id }
        val books = library.allBooks().filter { it.favorite }.sortedBy { it.key.url }
        return books.map {
            "novel ${it.key.url}|${it.categoryId?.let(categories::get)?.name}|${it.userRating}|${it.overrides.title}|" +
                "${it.overrides.author}|${it.novel.title}"
        } + categories.values.sortedBy { it.name }.map { "category ${it.name}|${it.sortOrder}|${if (it.isHidden) 1 else 0}" } +
            books.flatMap { book ->
                book.chapters.sortedBy { it.url }.map { chapter ->
                    val state = library.readReadingState(ChapterKey(book.key, chapter.url))
                    "chapter ${book.key.url}${chapter.url}|${if (state?.status == ReadStatus.READ) 1 else 0}|${state?.firstReadAt}"
                }
            }
    }

    fun notes(): List<String> = library.extensionRead { db ->
        db.query("SELECT kind, field, novel_url, chapter_url, category_id FROM sync_changes ORDER BY id") {
            val row = when (it.getString(1)) {
                "novel", "resume" -> it.getString(3).removePrefix("/n/")
                "chapter" -> it.getString(3).removePrefix("/n/") + "/" + it.getString(4).removePrefix("/c/")
                else -> it.getLong(5).toString()
            }
            "${it.getString(1)} $row ${it.getString(2)}"
        }
    }

    fun categoryId(row: Long): String? = text("SELECT id FROM sync_category_rows WHERE local_id = ?", row)

    companion object {
        const val SOURCE = 17L

        /** A first read to leave as it is. */
        const val KEEP = Long.MIN_VALUE
    }
}
