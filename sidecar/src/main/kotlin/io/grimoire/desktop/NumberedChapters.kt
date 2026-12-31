package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncSql
import java.sql.Connection

// SQL27: earlier versions gave the chapters of an EPUB from a source only their number in the file for an address. Now an
// address names the file and the document in it (reading-core's `docs/epub-chapters.md`). Older versions, accounts and
// backups go on using the numbers, so what each number means stays with the book.

/** What the old chapter numbers of a source EPUB mean ([EpubNumbers.encode]). A book with a row here has moved. */
internal const val CREATE_EPUB_NUMBERS = """CREATE TABLE IF NOT EXISTS epub_numbers(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, numbers TEXT NOT NULL,
    PRIMARY KEY(source_id,novel_url),
    FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON UPDATE CASCADE ON DELETE CASCADE)"""

/** How often a kept file was tried whose chapters could not take their lasting addresses, by its name on this computer. */
internal const val CREATE_EPUB_MOVES = "CREATE TABLE IF NOT EXISTS epub_moves(storedAs TEXT PRIMARY KEY NOT NULL, attempts INTEGER NOT NULL)"

/**
 * Chapters whose mark or place did not come from this computer's own numbers. Before the book moves: that a backup
 * of this app brought it ([FROM_COMPUTER]). After that: [DOUBTED], when another chapter may have been meant, or
 * [PASSED], for a page the old list did not have and the reader was past. It goes when the reader does something there.
 */
internal const val CREATE_NUMBERED_MARKS = """CREATE TABLE IF NOT EXISTS numbered_marks(
    source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL, app TEXT NOT NULL,
    PRIMARY KEY(source_id,novel_url,chapter_url),
    FOREIGN KEY(source_id,novel_url) REFERENCES books(source_id,novel_url) ON UPDATE CASCADE ON DELETE CASCADE)"""

/** Which app each device of the account has: the two numbered the chapters differently. */
internal const val CREATE_SYNC_DEVICES = "CREATE TABLE IF NOT EXISTS sync_devices(device_id TEXT PRIMARY KEY NOT NULL, app TEXT)"

internal const val FROM_COMPUTER = "computer"
internal const val DOUBTED = "doubted"
internal const val PASSED = "passed"

private const val END_MARK = "DELETE FROM numbered_marks WHERE source_id = NEW.source_id AND novel_url = NEW.novel_url AND chapter_url = NEW.chapter_url"

/** A place says nothing of a mark: somebody can be at a page that counts as read here only because the reader was past it. */
private const val KEEP_PASSED = " AND app != '$PASSED'"

/** The reader's own word ends what [CREATE_NUMBERED_MARKS] says of a chapter. */
internal val NUMBERED_MARK_TRIGGERS = listOf(
    // A damaged state cannot be read, and must not keep a new one from being written.
    "read AFTER UPDATE OF state ON reading_states WHEN CASE WHEN json_valid(OLD.state) AND json_valid(NEW.state) " +
        "THEN json_extract(OLD.state, '$.value.status') IS NOT json_extract(NEW.state, '$.value.status') ELSE 1 END",
    "asked AFTER INSERT ON sync_read_requests",
).map { "CREATE TRIGGER IF NOT EXISTS numbered_mark_$it BEGIN $END_MARK; END" } + listOf(
    "place AFTER UPDATE OF fraction ON chapter_progress WHEN OLD.fraction != NEW.fraction",
    "begun AFTER INSERT ON chapter_progress",
).map { "CREATE TRIGGER IF NOT EXISTS numbered_mark_$it BEGIN $END_MARK$KEEP_PASSED; END" } +
    // Only noted here: a whole book can become unread in one transaction. See [endPassed].
    ("CREATE TRIGGER IF NOT EXISTS numbered_mark_passed AFTER UPDATE OF state ON reading_states WHEN ${isRead("OLD")} AND NOT ${isRead("NEW")} " +
        "AND EXISTS (SELECT 1 FROM numbered_marks WHERE source_id = NEW.source_id AND novel_url = NEW.novel_url) " +
        // Not OR IGNORE: what the writing statement does on a conflict would stand instead.
        "BEGIN INSERT INTO settings (name, value) SELECT '$UNREAD' || NEW.source_id || ':' || NEW.novel_url, '1' " +
        "WHERE NOT EXISTS (SELECT 1 FROM settings WHERE name = '$UNREAD' || NEW.source_id || ':' || NEW.novel_url); END")

/** Of `settings`: a book in which a chapter became unread in this transaction. */
private const val UNREAD = "passed_unread:"

private fun isRead(row: String) = "(CASE WHEN json_valid($row.state) THEN json_extract($row.state, '$.value.status') END IS 'READ')"

/**
 * Pages that count as read only because the reader was past them ([PASSED]) do so no more once nothing else of the book is
 * read. Looks once at each book in which a chapter became unread, however many did. Nobody else hears of it.
 */
internal fun endPassed(sql: SyncSql) {
    // By the range of names, which the key of `settings` finds at once.
    val books = sql.query("SELECT name FROM settings WHERE name >= '$UNREAD' AND name < '${UNREAD.dropLast(1)};'") { it.text(0)!! }
    for (name in books) {
        sql.execute("DELETE FROM settings WHERE name = ?", listOf(name))
        val book = name.removePrefix(UNREAD).let { listOf(it.substringBefore(':').toLong(), it.substringAfter(':')) }
        val ofBook = "source_id = ? AND novel_url = ?"
        val passed = "SELECT chapter_url FROM numbered_marks WHERE $ofBook AND app = '$PASSED'"
        if (sql.query("$passed LIMIT 1", book) { true }.isEmpty()) continue
        if (sql.query(
                "SELECT 1 FROM reading_states r WHERE $ofBook AND ${isRead("r")} AND chapter_url NOT LIKE 'absent:%' AND chapter_url NOT IN ($passed) LIMIT 1",
                book + book,
            ) { true }.isNotEmpty()) continue
        sql.execute(
            "DELETE FROM reading_states WHERE $ofBook AND chapter_url IN ($passed) " +
                "AND chapter_url IN (SELECT chapter_url FROM incognito_read_marks WHERE $ofBook)", book + book + book,
        )
        sql.execute("DELETE FROM numbered_marks WHERE $ofBook AND app = '$PASSED'", book)
    }
}

private fun SyncSql.has(table: String) =
    query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(table)) { true }.isNotEmpty()

/** What the old chapter numbers of the source EPUB at [key] mean, or null while its chapters still have them. */
internal fun savedNumbers(sql: SyncSql, key: NovelKey): EpubNumbers? = if (!sql.has("epub_numbers")) null else
    sql.query("SELECT numbers FROM epub_numbers WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) { it.text(0)!! }
        .firstOrNull()?.let(EpubNumbers::decode)

internal fun keepNumbers(sql: SyncSql, key: NovelKey, numbers: EpubNumbers) = sql.execute(
    "INSERT OR REPLACE INTO epub_numbers (source_id, novel_url, numbers) VALUES (?, ?, ?)", listOf(key.sourceId, key.url, numbers.encode()),
)

/** What [CREATE_NUMBERED_MARKS] says of the chapters of the book, by address. */
internal fun numberedMarks(sql: SyncSql, key: NovelKey): Map<String, String> = if (!sql.has("numbered_marks")) emptyMap() else
    sql.query("SELECT chapter_url, app FROM numbered_marks WHERE source_id = ? AND novel_url = ?", listOf(key.sourceId, key.url)) {
        it.text(0)!! to it.text(1)!!
    }.toMap()

internal fun putNumberedMark(sql: SyncSql, key: ChapterKey, mark: String) = sql.execute(
    "INSERT OR REPLACE INTO numbered_marks (source_id, novel_url, chapter_url, app) VALUES (?, ?, ?, ?)",
    listOf(key.novel.sourceId, key.novel.url, key.url, mark),
)

/** What [write] changes in chapters is no news for sync. */
internal fun Connection.unnoticed(write: () -> Unit) {
    val last = query("SELECT COALESCE(MAX(id), 0) FROM sync_changes") { it.getLong(1) }.single()
    write()
    execute("DELETE FROM sync_changes WHERE kind = 'chapter' AND id > ?", last)
}

/** The app of each device whose stamps this library has. For one transaction. */
internal class NumberWriters(private val sql: SyncSql) {
    private val own by lazy {
        if (!sql.has("sync_state")) null else sql.query("SELECT deviceId FROM sync_state") { it.text(0) }.firstOrNull()
    }
    private val others by lazy {
        if (!sql.has("sync_devices")) HashMap() else sql.query("SELECT device_id, app FROM sync_devices") { it.text(0)!! to it.text(1) }.toMap(HashMap())
    }

    /** The app of the device, or null when nobody has said it here. */
    fun of(deviceId: String): NumberingApp? = if (deviceId.isEmpty() || deviceId == own) NumberingApp.COMPUTER
        else others[deviceId]?.let { name -> NumberingApp.entries.firstOrNull { it.name == name } }

    /** Has the account asked for the app of the device after this sync, unless that was done before. */
    fun ask(deviceId: String) {
        if (deviceId.isEmpty() || deviceId == own || deviceId in others) return
        sql.execute("INSERT OR IGNORE INTO sync_devices (device_id, app) VALUES (?, '$ASKED')", listOf(deviceId))
        others[deviceId] = ASKED
    }

    companion object {
        /** Instead of the name of an app. */
        private const val ASKED = "?"

        /** Devices whose app somebody has to know. See [ask]. */
        fun asked(sql: SyncSql): Set<String> = sql.query("SELECT device_id FROM sync_devices WHERE app = '$ASKED'") { it.text(0)!! }.toHashSet()

        /** As the account lists its devices. One it does not list any more is noted without an app, so that nobody asks again. */
        fun remember(sql: SyncSql, devices: Map<String, SyncDevice.Platform?>) {
            for ((id, platform) in devices) {
                sql.execute("INSERT OR REPLACE INTO sync_devices (device_id, app) VALUES (?, ?)", listOf(id, NumberingApp.of(platform)?.name))
            }
        }

        fun forget(sql: SyncSql) = sql.execute("DELETE FROM sync_devices")
    }
}
