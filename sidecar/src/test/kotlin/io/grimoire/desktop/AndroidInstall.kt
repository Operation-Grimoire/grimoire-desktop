package io.grimoire.desktop

import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncSchema
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import io.grimoire.reading.sync.SyncTransaction
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Random

/**
 * The tables of the Android app (Operation-Grimoire/grimoire, database version 38) that its sync mirror
 * reads and writes, as Room makes them, and the ones sync adds. [AndroidSyncParityTest] checks them
 * against an Android checkout.
 */
internal object AndroidSchema {
    /** Room's `createAllTables` for `novels`, `chapters`, `categories` and `reading_history`, in `AppDatabase_Impl`. */
    val room: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `novels` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sourceId` INTEGER NOT NULL, " +
            "`url` TEXT NOT NULL, `title` TEXT NOT NULL, `thumbnailUrl` TEXT, `author` TEXT, `description` TEXT, " +
            "`genres` TEXT NOT NULL, `status` INTEGER NOT NULL, `favorite` INTEGER NOT NULL, `lastUpdated` INTEGER NOT NULL, " +
            "`chapterSortOrder` INTEGER NOT NULL, `categoryId` INTEGER, `lastReadAt` INTEGER NOT NULL, " +
            "`lastAccessedAt` INTEGER NOT NULL, `rating` REAL, `ratingCount` INTEGER, `userRating` INTEGER, `language` TEXT, " +
            "`readerTextAlign` INTEGER NOT NULL, `notifyOnNewChapters` INTEGER NOT NULL, `notifyOnNewLockedChapters` INTEGER NOT NULL, " +
            "`autoDownloadNewChapters` INTEGER NOT NULL, `customCoverPath` TEXT, `customCoverUrl` TEXT, `overrideTitle` TEXT, " +
            "`overrideAuthor` TEXT, `overrideDescription` TEXT, `overrideStatus` INTEGER, `overrideGenres` TEXT)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_novels_sourceId_url` ON `novels` (`sourceId`, `url`)",
        "CREATE INDEX IF NOT EXISTS `index_novels_favorite` ON `novels` (`favorite`)",
        "CREATE TABLE IF NOT EXISTS `chapters` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `novelId` INTEGER NOT NULL, " +
            "`url` TEXT NOT NULL, `name` TEXT NOT NULL, `uploadDate` INTEGER NOT NULL, `chapterNumber` REAL NOT NULL, " +
            "`translator` TEXT, `read` INTEGER NOT NULL, `readProgress` REAL NOT NULL, `readAnchorItemIndex` INTEGER NOT NULL, " +
            "`readAnchorItemOffset` INTEGER NOT NULL, `downloadStatus` INTEGER NOT NULL, `queueOrder` INTEGER NOT NULL, " +
            "`firstReadAt` INTEGER, `wordCount` INTEGER NOT NULL, `locked` INTEGER NOT NULL, " +
            "FOREIGN KEY(`novelId`) REFERENCES `novels`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_chapters_novelId` ON `chapters` (`novelId`)",
        "CREATE INDEX IF NOT EXISTS `index_chapters_downloadStatus` ON `chapters` (`downloadStatus`)",
        "CREATE INDEX IF NOT EXISTS `index_chapters_novelId_read_downloadStatus_locked` ON `chapters` " +
            "(`novelId`, `read`, `downloadStatus`, `locked`)",
        "CREATE TABLE IF NOT EXISTS `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, " +
            "`order` INTEGER NOT NULL, `isDefault` INTEGER NOT NULL, `isHidden` INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS `reading_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sourcePackage` TEXT NOT NULL, " +
            "`novelId` INTEGER, `novelUrl` TEXT NOT NULL, `novelTitle` TEXT NOT NULL, `novelThumbnailUrl` TEXT, `chapterUrl` TEXT NOT NULL, " +
            "`chapterName` TEXT NOT NULL, `chapterNumber` REAL NOT NULL, `openedAt` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_reading_history_sourcePackage_novelUrl_chapterUrl` ON `reading_history` " +
            "(`sourcePackage`, `novelUrl`, `chapterUrl`)",
    )

    /** `LibrarySyncSchema.statements`: reading-core's tables, and the two the Android mirror keeps. */
    val sync: List<String> = SyncSchema.statements + listOf(
        """
        CREATE TABLE IF NOT EXISTS sync_changes (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            kind TEXT NOT NULL,
            localId INTEGER NOT NULL,
            field TEXT NOT NULL,
            at INTEGER NOT NULL,
            sourceId INTEGER,
            url TEXT
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS sync_category_rows (
            localId INTEGER PRIMARY KEY NOT NULL,
            id TEXT NOT NULL UNIQUE
        )
        """,
    ).map { it.trimIndent() }
}

/** The Android app's database on SQLite through JDBC, as Android's own `LibraryDatabase` test fixture has it. */
internal class AndroidDatabase : SyncSqlDatabase, AutoCloseable {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val lock = Mutex()

    val sql = object : SyncSql {
        override fun execute(sql: String, args: List<Any?>) {
            prepare(sql, args).use { it.execute() }
        }

        override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> =
            prepare(sql, args).use { statement ->
                statement.executeQuery().use { rows ->
                    val row = Row(rows)
                    buildList { while (rows.next()) add(read(row)) }
                }
            }
    }

    init {
        // A new install: Room's tables, the default category Room's callback adds, and sync's tables.
        sql.execute("PRAGMA foreign_keys = ON")
        AndroidSchema.room.forEach(sql::execute)
        sql.execute("INSERT INTO categories (name, `order`, isDefault, isHidden) VALUES ('Default', 0, 1, 0)")
        AndroidSchema.sync.forEach(sql::execute)
    }

    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = lock.withLock {
        connection.autoCommit = false
        try {
            block(sql).also { connection.commit() }
        } catch (failure: Throwable) {
            connection.rollback()
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    override fun close() = connection.close()

    private fun prepare(sql: String, args: List<Any?>): PreparedStatement {
        // The oldest SQLite the app runs on takes no more.
        require(args.size <= 999) { "More arguments than SQLite 3.18 takes in one statement" }
        return connection.prepareStatement(sql).also { args.forEachIndexed { at, arg -> it.setObject(at + 1, arg) } }
    }

    private class Row(private val rows: ResultSet) : SyncSqlRow {
        override fun text(column: Int): String? = rows.getString(column + 1)
        override fun long(column: Int): Long? = rows.getLong(column + 1).takeUnless { rows.wasNull() }
        override fun double(column: Int): Double? = rows.getDouble(column + 1).takeUnless { rows.wasNull() }
    }
}

/** Android's `NovelEntity`, with its defaults. */
internal data class AndroidNovel(
    val id: Long = 0, val sourceId: Long, val url: String, val title: String, val thumbnailUrl: String? = null,
    val author: String? = null, val description: String? = null, val genres: String = "", val status: Int = 0,
    val favorite: Boolean = false, val lastUpdated: Long = 0L, val chapterSortOrder: Int = 0, val categoryId: Long? = null,
    val lastReadAt: Long = 0L, val lastAccessedAt: Long = 0L, val rating: Float? = null, val ratingCount: Int? = null,
    val userRating: Int? = null, val language: String? = null, val readerTextAlign: Int = 0,
    val notifyOnNewChapters: Boolean = false, val notifyOnNewLockedChapters: Boolean = false,
    val autoDownloadNewChapters: Boolean = false, val customCoverPath: String? = null, val customCoverUrl: String? = null,
    val overrideTitle: String? = null, val overrideAuthor: String? = null, val overrideDescription: String? = null,
    val overrideStatus: Int? = null, val overrideGenres: String? = null,
)

/** Android's `ChapterEntity`, with its defaults. */
internal data class AndroidChapter(
    val id: Long = 0, val novelId: Long, val url: String, val name: String, val uploadDate: Long = 0L,
    val chapterNumber: Float = -1f, val translator: String? = null, val read: Boolean = false, val readProgress: Float = 0f,
    val readAnchorItemIndex: Int = 0, val readAnchorItemOffset: Int = 0, val downloadStatus: Int = 0, val queueOrder: Long = 0L,
    val firstReadAt: Long? = null, val wordCount: Int = 0, val locked: Boolean = false,
)

/**
 * One install of the Android app as sync sees it: its tables with the sync tables, Android's own mirror
 * ([AndroidLibraryMirror]), reading-core's SQL store and engine. Rows are written the way Room writes
 * them. This is Android's `LibraryInstall` test fixture (Operation-Grimoire/grimoire), on JDBC.
 */
internal class AndroidInstall(remote: SyncRemote, mirrorRandom: Random, engineRandom: Random) : AutoCloseable {
    val database = AndroidDatabase()
    val mirror = AndroidLibraryMirror(mirrorRandom)
    val store = SqlSyncStore(database, mirror)
    val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, random = engineRandom)

    /** What the app does when the user turns sync on, and at every start after that. */
    fun install() = runBlocking { database.transaction { mirror.install(it) } }

    override fun close() = database.close()

    fun exec(sql: String, vararg args: Any?) = database.sql.execute(sql, args.toList())
    fun long(sql: String, vararg args: Any?): Long? = database.sql.query(sql, args.toList()) { it.long(0) }.firstOrNull()
    fun text(sql: String, vararg args: Any?): String? = database.sql.query(sql, args.toList()) { it.text(0) }.firstOrNull()

    /** Room's `@Upsert`: an insert of every column, or an update of every column. */
    private fun save(table: String, id: Long, columns: List<String>, values: List<Any?>): Long {
        if (id != 0L && long("SELECT 1 FROM `$table` WHERE id = ?", id) != null) {
            exec("UPDATE OR ABORT `$table` SET ${columns.joinToString { "`$it` = ?" }} WHERE `id` = ?", *values.toTypedArray(), id)
            return id
        }
        val named = if (id == 0L) columns else listOf("id") + columns
        val given = if (id == 0L) values else listOf<Any?>(id) + values
        exec(
            "INSERT OR ABORT INTO `$table` (${named.joinToString { "`$it`" }}) VALUES (${named.joinToString { "?" }})",
            *given.toTypedArray(),
        )
        return long("SELECT last_insert_rowid()")!!
    }

    fun save(novel: AndroidNovel): Long = save(
        "novels", novel.id, NOVEL_COLUMNS,
        listOf(
            novel.sourceId, novel.url, novel.title, novel.thumbnailUrl, novel.author, novel.description, novel.genres,
            novel.status.toLong(), novel.favorite.flag(), novel.lastUpdated, novel.chapterSortOrder.toLong(), novel.categoryId,
            novel.lastReadAt, novel.lastAccessedAt, novel.rating?.toDouble(), novel.ratingCount?.toLong(),
            novel.userRating?.toLong(), novel.language, novel.readerTextAlign.toLong(), novel.notifyOnNewChapters.flag(),
            novel.notifyOnNewLockedChapters.flag(), novel.autoDownloadNewChapters.flag(), novel.customCoverPath,
            novel.customCoverUrl, novel.overrideTitle, novel.overrideAuthor, novel.overrideDescription,
            novel.overrideStatus?.toLong(), novel.overrideGenres,
        ),
    )

    fun save(chapter: AndroidChapter): Long = save(
        "chapters", chapter.id, CHAPTER_COLUMNS,
        listOf(
            chapter.novelId, chapter.url, chapter.name, chapter.uploadDate, chapter.chapterNumber.toDouble(), chapter.translator,
            chapter.read.flag(), chapter.readProgress.toDouble(), chapter.readAnchorItemIndex.toLong(),
            chapter.readAnchorItemOffset.toLong(), chapter.downloadStatus.toLong(), chapter.queueOrder, chapter.firstReadAt,
            chapter.wordCount.toLong(), chapter.locked.flag(),
        ),
    )

    /** A category the user makes, at the end of the list. */
    fun category(name: String, order: Int = 0, hidden: Boolean = false, isDefault: Boolean = false): Long = save(
        "categories", 0, listOf("name", "order", "isDefault", "isHidden"),
        listOf(name, order.toLong(), isDefault.flag(), hidden.flag()),
    )

    /** The default category Room's callback made: the device's own, never synced. */
    val defaultCategory: Long get() = checkNotNull(long("SELECT id FROM categories WHERE isDefault = 1"))

    fun novelRow(url: String, sourceId: Long = LibraryRows.SOURCE): Long =
        checkNotNull(long("SELECT id FROM novels WHERE sourceId = ? AND url = ?", sourceId, url)) { "No novel $url" }

    fun categoryRow(name: String): Long = checkNotNull(long("SELECT id FROM categories WHERE name = ?", name)) { "No category $name" }

    /** The reader opens a chapter: the app's history takes it. Android's `LibraryInstall.open`. */
    fun open(novel: Long, url: String, at: Long) = exec(
        "INSERT OR REPLACE INTO reading_history (id, sourcePackage, novelId, novelUrl, novelTitle, chapterUrl, chapterName, chapterNumber, " +
            "openedAt) SELECT (SELECT id FROM reading_history WHERE novelId = n.id AND chapterUrl = ?), 'source', n.id, n.url, n.title, " +
            "?, '', -1, ? FROM novels n WHERE n.id = ?",
        url, url, at, novel,
    )

    /** A full pull has ended: sync holds all the account has. */
    fun pulledAll() = sync { saveState(state()!!.copy(cursor = "c", fullResync = false)) }

    fun notes(): List<String> = database.sql.query("SELECT kind, localId, field FROM sync_changes ORDER BY id") {
        "${it.text(0)} ${it.long(1)} ${it.text(2)}"
    }

    fun <T> sync(block: suspend SyncTransaction.() -> T): T = runBlocking { store.transaction(block) }
    fun queue(): List<QueuedEdit> = sync { queued(0, 10_000) }
    fun edits(): List<SyncEdit> = queue().map { it.edit }

    /** Nothing waits to be collected or sent, and collecting again changes nothing. */
    fun assertQuiet() {
        assertEquals(emptyList<SyncEdit>(), edits())
        assertEquals(emptyList<String>(), notes())
    }

    private fun Boolean.flag(): Long = if (this) 1 else 0

    companion object {
        val NOVEL_COLUMNS = listOf(
            "sourceId", "url", "title", "thumbnailUrl", "author", "description", "genres", "status", "favorite", "lastUpdated",
            "chapterSortOrder", "categoryId", "lastReadAt", "lastAccessedAt", "rating", "ratingCount", "userRating", "language",
            "readerTextAlign", "notifyOnNewChapters", "notifyOnNewLockedChapters", "autoDownloadNewChapters", "customCoverPath",
            "customCoverUrl", "overrideTitle", "overrideAuthor", "overrideDescription", "overrideStatus", "overrideGenres",
        )
        val CHAPTER_COLUMNS = listOf(
            "novelId", "url", "name", "uploadDate", "chapterNumber", "translator", "read", "readProgress", "readAnchorItemIndex",
            "readAnchorItemOffset", "downloadStatus", "queueOrder", "firstReadAt", "wordCount", "locked",
        )
    }
}
