package io.grimoire.desktop

import io.grimoire.reading.*
import io.grimoire.reading.storage.downloadDigest
import io.grimoire.reading.sync.SyncSchema
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID

internal enum class StorageCheckpoint { BEFORE_COMMIT, AFTER_COMMIT, BEFORE_PUBLISH, BEFORE_BACKUP_PUBLISH, BEFORE_HANDOFF, AFTER_HANDOFF }

internal class LibraryLockedException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class UnsupportedDesktopDatabaseException(message: String) : IllegalArgumentException(message)

internal class CorruptLibraryException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** One local desktop process owns the store. Every caller is serialized by LocalLibrary. */
internal class DesktopDatabase(
    private val directory: Path,
    private val checkpoint: (StorageCheckpoint) -> Unit,
    /** How long to wait for a process that is closing to let go of the library, in milliseconds. */
    leaseWait: Long = 0,
) : Closeable {
    private val leaseChannel: FileChannel
    private val lease: java.nio.channels.FileLock
    val connection: Connection
    private val marker = directory.resolve("library.json")
    private val database = directory.resolve("library.sqlite")
    private val id: String
    private var closed = false

    init {
        Files.createDirectories(directory)
        leaseChannel = FileChannel.open(directory.resolve(".library.lock"), CREATE, WRITE)
        lease = try {
            leaseWithin(leaseWait) ?: throw LibraryLockedException("Desktop library is already open in another process")
        } catch (failure: Exception) {
            leaseChannel.close()
            if (failure is OverlappingFileLockException) throw LibraryLockedException("Desktop library is already open", failure)
            throw failure
        }
        var opened: Connection? = null
        try {
            Class.forName("org.sqlite.JDBC")
            if (!Files.exists(database)) importLegacy()
            opened = DriverManager.getConnection("jdbc:sqlite:$database")
            connection = opened
            val appId = connection.scalar("PRAGMA application_id")
            val userVersion = connection.scalar("PRAGMA user_version")
            if (appId == APPLICATION_ID.toLong() && userVersion > DESKTOP_SCHEMA_VERSION) {
                throw UnsupportedDesktopDatabaseException("Unsupported desktop database")
            }
            if (appId != APPLICATION_ID.toLong() || userVersion < 1L) {
                throw CorruptLibraryException("Unrecognized or empty desktop database")
            }
            id = connection.query("SELECT value FROM settings WHERE name='id'") { it.getString(1) }.single()
            val phase = connection.query("SELECT value FROM settings WHERE name='phase'") { it.getString(1) }.single()
            require(phase == "active" || phase == "imported") { "Invalid desktop migration phase" }
            if (phase == "imported") finishHandoff()
            verifyMarker()
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA foreign_keys=ON")
                statement.execute("PRAGMA busy_timeout=5000")
                statement.executeQuery("PRAGMA journal_mode=WAL").use { require(it.next() && it.getString(1) == "wal") }
                statement.execute("PRAGMA synchronous=FULL")
            }
            require(connection.scalar("PRAGMA foreign_keys") == 1L && connection.scalar("PRAGMA synchronous") == 2L)
            val oldVersion = connection.scalar("PRAGMA user_version")
            if (oldVersion < DESKTOP_SCHEMA_VERSION) transaction {
                // SQL20 & SQL21: incognito marks and kept offers from other devices. First, because some steps below move a book's chapters.
                connection.execute(CREATE_INCOGNITO_READ_MARKS)
                connection.execute(CREATE_KEPT_PLACES)
                if (oldVersion == 1L) connection.execute(CREATE_READING_CHECKPOINTS)
                if (oldVersion < 3L) createReadingStateTables(connection)
                if (oldVersion < 4L) connection.execute(CREATE_OPENED_HISTORY)
                if (oldVersion < 5L) createExtensionTables(connection)
                if (oldVersion < 6L) connection.execute(CREATE_CATEGORIES)
                if (oldVersion < 7L) createUpdateTables(connection)
                if (oldVersion < 8L) createDownloadQueue(connection)
                if (oldVersion < 9L) migrateToSyncSchema(connection)
                if (oldVersion < 10L) rekeyImportedBooks(connection)
                if (oldVersion < 11L) connection.execute(CREATE_SOURCE_PREFERENCES)
                if (oldVersion < 12L) {
                    DesktopSyncSchema.create(connection)
                    encodeImportedChapters(connection)
                }
                // SQL13: chapter labels and resumes in the sync store. A store that synced before pulls every record again.
                if (oldVersion < 13L) SyncSchema.upgrade(JdbcSyncSql(connection))
                // SQL14: a Browse-added novel is keyed by its listing URL, as on Android. An older desktop key
                // that spells out the same URL in full folds into it where both are stored (see NovelRespelling).
                if (oldVersion < 14L) foldRespelledBooks(connection)
                if (oldVersion < 15L && "name" !in connection.query("PRAGMA table_info(extension_repositories)") { it.getString(2) }) {
                    connection.execute("ALTER TABLE extension_repositories ADD COLUMN name TEXT")
                }
                // SQL16: the account's hidden-shelf lock in the sync store (reading-core 0.5.0). A store that synced
                // before pulls every record again, and the lock with them. A store upgraded above already has it.
                if (oldVersion < 16L) SyncSchema.upgrade(JdbcSyncSql(connection))
                // SQL17: Book Locker files on the sync store's novels (reading-core 0.6.0), and which imported books this
                // computer saw in the cloud. A store that synced before pulls every record again, with the files.
                // Imported books keyed by their file start to sync: the mirror notes them once when its triggers change.
                if (oldVersion < 17L) {
                    SyncSchema.upgrade(JdbcSyncSql(connection))
                    DesktopSyncSchema.create(connection)
                }
                // SQL18: per-chapter reading progress fraction for two-way sync. Backfills non-incognito progress
                // from stored portableProgress entries that have an opened_history row.
                if (oldVersion < 18L) migrateToChapterProgress(connection)
                // SQL19: what the user marked read or unread by a command, and places held back from an open chapter.
                if (oldVersion < 19L) DesktopSyncSchema.create(connection)
                // SQL22: new libraries start with Incognito off (history recording on). Existing libraries
                // without a record_opened_history row ran under the previous default (Incognito on);
                // preserve that choice on upgrade instead of silently turning recording and sync on.
                if (oldVersion < 22L) {
                    connection.execute("INSERT OR IGNORE INTO settings VALUES('record_opened_history','0')")
                }
                // SQL23: persist whether a chapter was already known as read on this device when opened (for ResumeRule).
                if (oldVersion < 23L && "known_read" !in connection.query("PRAGMA table_info(opened_history)") { it.getString(2) }) {
                    connection.execute("ALTER TABLE opened_history ADD COLUMN known_read INTEGER")
                }
                if (oldVersion < 24L) {
                    SyncSchema.upgrade(JdbcSyncSql(connection))
                    connection.execute("""INSERT OR IGNORE INTO settings(name,value)
                        SELECT 'extension_sync','ask' WHERE EXISTS (SELECT 1 FROM sync_state)
                        OR EXISTS (SELECT 1 FROM settings WHERE name='last_synced_account')""")
                    DesktopSyncSchema.create(connection)
                    // Only books already known to this account. Never seed an independent local draft.
                    connection.execute("""INSERT OR IGNORE INTO sync_reentry(source_id, novel_url, repair)
                        SELECT b.source_id, b.novel_url, b.favorite FROM books b JOIN sync_novels n
                        ON n.url=b.novel_url AND n.sourceId=CASE WHEN b.source_id=0 THEN -1 ELSE b.source_id END
                        WHERE EXISTS (SELECT 1 FROM sync_state)""")
                }
                // SQL25: reading-core 0.10.0 keeps when a chapter's mark or place was last changed (`readingAt`), so
                // that a label-only change cannot displace an opening. Creating missing tables cannot add a column,
                // so every existing database is upgraded here, before anything opens or queries the store.
                if (oldVersion < 25L) SyncSchema.upgrade(JdbcSyncSql(connection))
                if (oldVersion < 25L) {
                    val legacy = "url" in connection.query("PRAGMA table_info(book_locker_files)") { it.getString(2) }
                    if (legacy) connection.execute("ALTER TABLE book_locker_files RENAME TO imported_locker_files")
                    DesktopSyncSchema.create(connection)
                    if (legacy) {
                        connection.query("SELECT account,url,state FROM imported_locker_files") {
                            Triple(it.getString(1), it.getString(2), it.getString(3))
                        }.forEach { (account, url, state) ->
                            val id = io.grimoire.reading.sync.SyncIds.novelId(-1L, url)
                            connection.execute("INSERT INTO book_locker_files VALUES(?,?,?)", account, id, state)
                        }
                        connection.execute("DROP TABLE imported_locker_files")
                    }
                }
                // SQL27: what the old chapter numbers of source EPUBs mean, once their chapters have lasting addresses.
                // An older version must not open such a library: it would take the addresses for another edition.
                if (oldVersion < 27L) DesktopSyncSchema.create(connection)
                // The lease and this write transaction cover both publication and migration.
                val books = connection.prepareUpgrade(directory)
                createChapterProtection(connection)
                connection.seedChapterProtection(books)
                connection.execute("PRAGMA user_version=$DESKTOP_SCHEMA_VERSION")
            }
            if (connection.scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='locker_deleted'") == 0L) {
                transaction { LockerShelf.install(connection, update = true) }
            }
            // Also for a new library, which has all other tables from the start.
            NUMBERED_MARK_TRIGGERS.forEach(connection::execute)
            // Also support databases created by earlier local SQL24 builds.
            if (oldVersion == 24L) connection.execute(DesktopSyncSchema.ABSENT_MARKS)
            // The exclusive lease proves the previous process cannot still complete a callback.
            connection.execute("UPDATE contents SET active_attempt=NULL, active_owner=NULL, base_revision=NULL")
        } catch (failure: Throwable) {
            try { opened?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            lease.release()
            leaseChannel.close()
            throw failure
        }
    }

    private fun leaseWithin(wait: Long): java.nio.channels.FileLock? {
        val until = System.nanoTime() + wait * 1_000_000
        while (true) {
            val waited = System.nanoTime() >= until
            try {
                leaseChannel.tryLock()?.let { return it }
            } catch (here: OverlappingFileLockException) {
                if (waited) throw here
            }
            if (waited) return null
            Thread.sleep(LEASE_POLL_MS)
        }
    }

    fun verifyMarker() {
        check(!closed) { "Desktop library is closed" }
        // Old versions do not honor the lease. Refuse to overwrite their manifest if one is still running.
        val root = try {
            JSONObject(Files.readString(marker))
        } catch (failure: Exception) {
            throw CorruptLibraryException("Desktop library marker is unreadable", failure)
        }
        if (root.opt("schema") != 2 || root.optString("storage") != "sqlite" ||
            root.optString("database") != "library.sqlite" || root.optString("id") != id) {
            throw CorruptLibraryException("Desktop storage handoff changed; close older readers and restore a coherent store copy")
        }
    }

    /** A second library may still reference originals missing from the active index. Fail closed on inspection errors. */
    fun canSweepBookFiles(): Boolean = try {
        verifyMarker()
        val active = setOf("library.json", "library.json.before-sqlite", "library.sqlite",
            "library.sqlite-wal", "library.sqlite-shm", "library.sqlite-journal")
        Files.list(directory).use { entries ->
            entries.noneMatch { path ->
                val name = path.fileName.toString().lowercase()
                name !in active && (name.startsWith("library.") || ".sqlite" in name ||
                    name.endsWith(".db") || listOf("damaged", "corrupt", "broken", "quarantine").any { it in name })
            }
        }
    } catch (_: Exception) {
        false
    }

    fun <T> transaction(beforeCommit: () -> Unit = {}, action: () -> T): T {
        verifyMarker()
        connection.autoCommit = false
        var committed = false
        var primary: Throwable? = null
        try {
            val result = action()
            endPassed(JdbcSyncSql(connection))
            checkpoint(StorageCheckpoint.BEFORE_COMMIT)
            beforeCommit()
            connection.commit()
            committed = true
            checkpoint(StorageCheckpoint.AFTER_COMMIT)
            return result
        } catch (failure: Throwable) {
            primary = failure
            if (!committed) try { connection.rollback() } catch (rollback: Throwable) {
                failure.addSuppressed(rollback)
                // Never switch autoCommit on after a failed rollback: it could commit unknown state.
                try { close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            }
            throw failure
        } finally {
            if (!connection.isClosed) try { connection.autoCommit = true } catch (failure: Throwable) {
                if (primary != null) primary.addSuppressed(failure) else throw failure
            }
        }
    }

    private fun importLegacy() {
        val manifest = if (Files.exists(marker)) Files.readAllBytes(marker) else null
        val root = manifest?.let { JSONObject(String(it, Charsets.UTF_8)) }
        require(root == null || root.opt("schema") == 1) { "Unsupported desktop library format" }
        val records = root?.getJSONArray("books") ?: JSONArray()
        val books = (0 until records.length()).map { decodeBook(records.getJSONObject(it)) }
        require(books.map { it.key }.distinct().size == books.size) { "Duplicate desktop novel identity" }
        require(books.all { book -> book.chapters.map { it.url }.distinct().size == book.chapters.size }) { "Duplicate desktop chapter identity" }
        val fingerprints = JSONObject().put("library.json", manifest?.let(::sha256) ?: JSONObject.NULL)
        val staging = Files.createTempFile(directory, ".library-import-", ".sqlite")
        try {
            DriverManager.getConnection("jdbc:sqlite:$staging").use { db ->
                db.createStatement().use { s ->
                    s.execute("PRAGMA synchronous=FULL")
                    s.execute("PRAGMA application_id=$APPLICATION_ID")
                    s.execute("PRAGMA user_version=$DESKTOP_SCHEMA_VERSION")
                }
                db.autoCommit = false
                db.execute("CREATE TABLE settings(name TEXT PRIMARY KEY, value TEXT NOT NULL)")
                db.execute(CREATE_BOOKS)
                db.execute("""CREATE TABLE contents(
                    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL,
                    has_content INTEGER NOT NULL DEFAULT 0 CHECK(has_content IN (0,1)),
                    content TEXT, content_version INTEGER, digest TEXT, revision TEXT NOT NULL,
                    word_count INTEGER NOT NULL DEFAULT 0 CHECK(word_count>=0), receipt_attempt TEXT,
                    active_attempt TEXT, active_owner TEXT, base_revision TEXT,
                    PRIMARY KEY(source_id,novel_url,chapter_url),
                    FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)""")
                db.execute(CREATE_READING_CHECKPOINTS)
                createReadingStateTables(db)
                db.execute(CREATE_INCOGNITO_READ_MARKS)
                db.execute(CREATE_KEPT_PLACES)
                db.execute(CREATE_CHAPTER_PROGRESS)
                db.execute(CREATE_OPENED_HISTORY)
                createExtensionTables(db)
                db.execute(CREATE_CATEGORIES)
                createUpdateTables(db)
                createDownloadQueue(db)
                createSyncTables(db)
                createChapterProtection(db)
                db.execute(CREATE_SOURCE_PREFERENCES)
                db.execute("INSERT INTO settings VALUES('id',?),('phase','imported')", UUID.randomUUID().toString())
                if (manifest != null) {
                    db.execute("INSERT OR IGNORE INTO settings VALUES('record_opened_history','0')")
                }
                books.forEach { book -> db.putBook(book) }
                db.seedChapterProtection(books)
                // Keep only one chapter payload alive, even for libraries larger than the JVM heap.
                books.forEach { book -> book.downloaded.forEach { url ->
                    val key = ChapterKey(book.key, url)
                    val file = legacyContentFile(directory, key)
                    val bytes = Files.readAllBytes(file)
                    fingerprints.put(file.fileName.toString(), sha256(bytes))
                    val body = legacyContent(key, bytes)
                    db.execute("""INSERT INTO contents
                    (source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision,word_count)
                    VALUES(?,?,?,1,?,?,?,?,?)""", key.novel.sourceId, key.novel.url, key.url,
                    body.content, body.version, downloadDigest(body), UUID.randomUUID().toString(),
                    chapterWordCount(decodeChapterContent(body)))
                } }
                rekeyImportedBooks(db)
                LockerShelf.install(db, update = manifest != null)
                db.execute("INSERT INTO settings VALUES('legacy',?)", fingerprints.toString())
                db.commit()
            }
            verifyLegacy(fingerprints)
            checkpoint(StorageCheckpoint.BEFORE_PUBLISH)
            verifyLegacy(fingerprints)
            // There is no fallback to non-atomic replacement on unsupported filesystems.
            Files.move(staging, database, ATOMIC_MOVE)
        } finally { Files.deleteIfExists(staging) }
    }

    private fun finishHandoff() {
        val current = if (Files.exists(marker)) JSONObject(Files.readString(marker)) else null
        if (current?.opt("schema") == 2) {
            verifyMarker()
        } else {
            val expected = JSONObject(connection.query("SELECT value FROM settings WHERE name='legacy'") { it.getString(1) }.single())
            verifyLegacy(expected)
            val backup = directory.resolve("library.json.before-sqlite")
            if (!expected.isNull("library.json")) {
                if (Files.exists(backup)) require(sha256(Files.readAllBytes(backup)) == expected.getString("library.json")) { "Conflicting legacy backup" }
                else {
                    val temporary = Files.createTempFile(directory, ".library-backup-", ".tmp")
                    try {
                        Files.copy(marker, temporary, REPLACE_EXISTING)
                        FileChannel.open(temporary, WRITE).use { it.force(true) }
                        checkpoint(StorageCheckpoint.BEFORE_BACKUP_PUBLISH)
                        verifyLegacy(expected)
                        require(sha256(Files.readAllBytes(temporary)) == expected.getString("library.json")) { "Legacy backup copy changed" }
                        Files.move(temporary, backup, ATOMIC_MOVE)
                    } finally { Files.deleteIfExists(temporary) }
                }
            }
            checkpoint(StorageCheckpoint.BEFORE_HANDOFF)
            verifyLegacy(expected)
            val staging = Files.createTempFile(directory, ".library-handoff-", ".tmp")
            try {
                Files.writeString(staging, JSONObject().put("schema", 2).put("storage", "sqlite")
                    .put("database", "library.sqlite").put("id", id).toString())
                FileChannel.open(staging, WRITE).use { it.force(true) }
                Files.move(staging, marker, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { Files.deleteIfExists(staging) }
            checkpoint(StorageCheckpoint.AFTER_HANDOFF)
        }
        connection.execute("UPDATE settings SET value='active' WHERE name='phase'")
    }

    private fun verifyLegacy(expected: JSONObject) {
        for (name in expected.keySet()) {
            require(name == "library.json" || name.matches(Regex("chapter-[a-f0-9]{64}\\.json"))) { "Invalid legacy fingerprint identity" }
            require(!expected.isNull(name) || name == "library.json") { "Invalid legacy fingerprint" }
            val path = directory.resolve(name)
            if (expected.isNull(name)) require(!Files.exists(path)) { "Legacy library changed during migration" }
            else require(sha256(Files.readAllBytes(path)) == expected.getString(name)) { "Legacy library changed during migration" }
        }
    }

    override fun close() {
        if (closed) return
        try { connection.close() } finally {
            closed = true
            try { lease.release() } finally { leaseChannel.close() }
        }
    }

    companion object {
        private const val APPLICATION_ID = 0x4752494D
        private const val LEASE_POLL_MS = 100L
    }
}

internal fun Connection.execute(sql: String, vararg args: Any?): Int = prepareStatement(sql).use { s ->
    s.bind(args); s.executeUpdate()
}
internal fun <T> Connection.query(sql: String, vararg args: Any?, read: (ResultSet) -> T): List<T> = prepareStatement(sql).use { s ->
    s.bind(args)
    s.executeQuery().use { r -> buildList { while (r.next()) add(read(r)) } }
}
private fun PreparedStatement.bind(args: Array<out Any?>) { args.forEachIndexed { index, value -> setObject(index + 1, value) } }
private fun Connection.scalar(sql: String) = query(sql) { it.getLong(1) }.single()

internal fun legacyContentFile(directory: Path, key: ChapterKey): Path {
    val identity = JSONArray(listOf(key.novel.sourceId, key.novel.url, key.url)).toString()
    return directory.resolve("chapter-${sha256(identity.toByteArray(Charsets.UTF_8))}.json")
}

private fun legacyContent(key: ChapterKey, bytes: ByteArray): StoredChapterContent {
    val root = JSONObject(String(bytes, Charsets.UTF_8))
    val schema = root.opt("schema") as? Int ?: error("Invalid desktop chapter format")
    require(schema in 1..2) { "Unsupported desktop chapter format" }
    val version = if (schema == 1) 1 else root.opt("contentVersion") as? Int
        ?: throw IllegalArgumentException("Invalid desktop chapter content version")
    require(schema != 2 || version == 2) { "Unsupported desktop chapter content version" }
    require(schema != 1 || !root.has("contentVersion")) { "Legacy chapter cannot declare a different content format" }
    require(root.getLong("sourceId") == key.novel.sourceId && root.getString("novelUrl") == key.novel.url && root.getString("chapterUrl") == key.url) { "Downloaded chapter identity mismatch" }
    val content = root.getString("content")
    require(root.getString("sha256") == sha256(content.toByteArray(Charsets.UTF_8))) { "Downloaded chapter is corrupt" }
    return StoredChapterContent(content, version).also { decodeChapterContent(it) }
}

/** SQL2 expansion; SQL1 readers refuse the newer user_version before touching the store. */
private const val CREATE_READING_CHECKPOINTS = """CREATE TABLE reading_checkpoints(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL, state TEXT NOT NULL,
    PRIMARY KEY(source_id,novel_url,chapter_url),
    FOREIGN KEY(source_id,novel_url,chapter_url) REFERENCES contents(source_id,novel_url,chapter_url) ON DELETE CASCADE)"""

private fun createReadingStateTables(db: Connection) {
    db.execute("""CREATE TABLE reading_states(source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL, state TEXT NOT NULL,
        PRIMARY KEY(source_id,novel_url,chapter_url), FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)""")
    db.execute("""CREATE TABLE reading_state_receipts(source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL, command_id TEXT NOT NULL, receipt TEXT NOT NULL,
        PRIMARY KEY(source_id,novel_url,chapter_url,command_id), FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)""")
}

private const val CREATE_CHAPTER_PROGRESS = """CREATE TABLE IF NOT EXISTS chapter_progress(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL,
    fraction REAL NOT NULL CHECK(fraction >= 0.0 AND fraction <= 1.0),
    PRIMARY KEY(source_id,novel_url,chapter_url),
    FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)"""

/**
 * SQL18: creates `chapter_progress` and copies non-incognito fractions already recorded in
 * `books.metadata` (`portableProgress`) for chapters that appear in `opened_history`.
 */
private fun migrateToChapterProgress(db: Connection) {
    db.execute(CREATE_CHAPTER_PROGRESS)
    val opened = db.query("SELECT source_id, novel_url, chapter_url FROM opened_history") {
        ChapterKey(NovelKey(it.getLong(1), it.getString(2)), it.getString(3))
    }.toHashSet()
    if (opened.isEmpty()) return
    db.query("SELECT $BOOK_COLUMNS FROM books") { readBookRow(it, emptyList()) }.forEach { book ->
        book.portableProgress.forEach { (chapterUrl, progress) ->
            val key = ChapterKey(book.key, chapterUrl)
            val fraction = normalizeProgressFraction(progress.fraction)
            if (key in opened && fraction != null && fraction > 0.0) {
                db.execute(
                    """INSERT OR IGNORE INTO chapter_progress(source_id,novel_url,chapter_url,fraction)
                        VALUES(?,?,?,?)""",
                    book.key.sourceId, book.key.url, chapterUrl, fraction,
                )
            }
        }
    }
}

/** SQL21: offers kept on this device only (further place or finished elsewhere). Cleared on sign-out and never synced. */
internal const val CREATE_KEPT_PLACES = """CREATE TABLE IF NOT EXISTS kept_places(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL,
    fraction REAL, kept_at INTEGER NOT NULL,
    PRIMARY KEY(source_id,novel_url,chapter_url),
    FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)"""

internal const val DESKTOP_SCHEMA_VERSION = 27L

/**
 * SQL11: settings a ConfigurableSource declares, as the strings Android keeps under `source.<pkg>.<key>`.
 * Keyed by package so two sources never share a value; no row means the declared default.
 */
private const val CREATE_SOURCE_PREFERENCES = """CREATE TABLE IF NOT EXISTS source_preferences(
    pkg TEXT NOT NULL, pref_key TEXT NOT NULL, value TEXT NOT NULL,
    PRIMARY KEY(pkg,pref_key))"""

/**
 * SQL9. Synced fields (membership, category, rating, title and author overrides) are columns, so
 * sync can watch them with triggers as Android does. The rest of a book stays in `metadata`.
 */
private const val CREATE_BOOKS = """CREATE TABLE books(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, metadata TEXT NOT NULL,
    favorite INTEGER NOT NULL DEFAULT 0 CHECK(favorite IN (0,1)),
    category_id INTEGER,
    user_rating INTEGER CHECK(user_rating BETWEEN 1 AND 10),
    override_title TEXT, override_author TEXT,
    PRIMARY KEY(source_id,novel_url))"""

private fun createSyncTables(db: Connection) {
    db.execute("CREATE INDEX IF NOT EXISTS books_category ON books(category_id)")
    DesktopSyncSchema.create(db)
}

/**
 * SQL9, all sync columns in one migration: the synced fields move from `metadata` into columns of
 * `books`, `categories.name` is no longer unique (sync can bring two categories with one name),
 * and the sync tables are created. Safe to run again on a database that already has any of it.
 */
private fun migrateToSyncSchema(db: Connection) {
    val columns = db.query("PRAGMA table_info(books)") { it.getString(2) }.toSet()
    if ("favorite" !in columns) {
        db.execute("ALTER TABLE books ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0 CHECK(favorite IN (0,1))")
        db.execute("ALTER TABLE books ADD COLUMN category_id INTEGER")
        db.execute("ALTER TABLE books ADD COLUMN user_rating INTEGER CHECK(user_rating BETWEEN 1 AND 10)")
        db.execute("ALTER TABLE books ADD COLUMN override_title TEXT")
        db.execute("ALTER TABLE books ADD COLUMN override_author TEXT")
        // Decode with the same rules the app read them with, then write columns and the slimmer JSON.
        db.query("SELECT metadata FROM books") { decodeBook(JSONObject(it.getString(1)).put("downloaded", JSONArray())) }
            .forEach { db.putBook(it) }
    }
    val categories = db.query("SELECT sql FROM sqlite_master WHERE type='table' AND name='categories'") { it.getString(1) }.single()
    if (categories.contains("UNIQUE", ignoreCase = true)) {
        val sequence = db.query("SELECT seq FROM sqlite_sequence WHERE name='categories'") { it.getLong(1) }.singleOrNull()
        db.execute(CREATE_CATEGORIES.replace("categories(", "categories_v9("))
        db.execute("INSERT INTO categories_v9(id,name,sort_order,is_default,is_hidden) SELECT id,name,sort_order,is_default,is_hidden FROM categories")
        db.execute("DROP TABLE categories")
        db.execute("ALTER TABLE categories_v9 RENAME TO categories")
        // Never hand out the id of a deleted category again.
        if (sequence != null && db.execute("UPDATE sqlite_sequence SET seq=MAX(seq,?) WHERE name='categories'", sequence) == 0) {
            db.execute("INSERT INTO sqlite_sequence(name,seq) VALUES('categories',?)", sequence)
        }
    }
    createSyncTables(db)
}

private fun createDownloadQueue(db: Connection) {
    db.execute("""CREATE TABLE download_queue(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL,
        book_title TEXT NOT NULL, chapter_title TEXT NOT NULL,
        status TEXT NOT NULL DEFAULT 'QUEUED' CHECK(status IN ('QUEUED','FAILED','SAVED')),
        error TEXT, add_to_library INTEGER NOT NULL DEFAULT 0 CHECK(add_to_library IN (0,1)),
        UNIQUE(source_id,novel_url,chapter_url),
        FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)""")
    db.execute("CREATE INDEX download_queue_status_id ON download_queue(status,id)")
}

/** SQL7: new-chapter feed and the latest refresh problem per novel. */
private fun createUpdateTables(db: Connection) {
    db.execute("""CREATE TABLE library_updates(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL,
        novel_title TEXT NOT NULL, chapter_name TEXT NOT NULL, chapter_number REAL NOT NULL,
        found_at INTEGER NOT NULL,
        locked INTEGER NOT NULL DEFAULT 0 CHECK(locked IN (0,1)),
        unlocked INTEGER NOT NULL DEFAULT 0 CHECK(unlocked IN (0,1)),
        UNIQUE(source_id,novel_url,chapter_url),
        FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)""")
    db.execute("CREATE INDEX library_updates_found ON library_updates(found_at DESC)")
    db.execute("""CREATE TABLE update_issues(
        source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, novel_title TEXT NOT NULL,
        severity TEXT NOT NULL, message TEXT NOT NULL, occurred_at INTEGER NOT NULL,
        PRIMARY KEY(source_id,novel_url),
        FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON DELETE CASCADE)""")
}

/** Names are not unique (SQL9): the app refuses a duplicate name, but sync may bring two. */
private const val CREATE_CATEGORIES = """CREATE TABLE IF NOT EXISTS categories(
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    is_default INTEGER NOT NULL DEFAULT 0 CHECK(is_default IN (0,1)),
    is_hidden INTEGER NOT NULL DEFAULT 0 CHECK(is_hidden IN (0,1)))"""

// History snapshots survive library metadata changes and have no foreign key.
private const val CREATE_OPENED_HISTORY = """CREATE TABLE opened_history(
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL,
    novel_title TEXT NOT NULL, chapter_title TEXT NOT NULL, opened_at INTEGER NOT NULL,
    known_read INTEGER,
    UNIQUE(source_id,novel_url,chapter_url))"""

/** SQL5: trusted repositories and installed extension artifacts. */
private fun createExtensionTables(db: Connection) {
    db.execute("""CREATE TABLE extension_repositories(
        repository TEXT PRIMARY KEY, index_url TEXT NOT NULL, public_key TEXT NOT NULL, name TEXT,
        sequence INTEGER NOT NULL DEFAULT 0, index_sha256 TEXT, catalog BLOB,
        enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
        builtin INTEGER NOT NULL DEFAULT 0 CHECK(builtin IN (0,1)))""")
    db.execute("""CREATE TABLE installed_extensions(
        pkg TEXT PRIMARY KEY, repository TEXT NOT NULL, repository_key TEXT NOT NULL, metadata TEXT NOT NULL,
        sha256 TEXT NOT NULL, previous TEXT, library_coordinate TEXT, library_sha256 TEXT,
        installed_at INTEGER NOT NULL)""")
}
