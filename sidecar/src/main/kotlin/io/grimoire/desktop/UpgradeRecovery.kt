package io.grimoire.desktop

import io.grimoire.reading.*
import io.grimoire.reading.state.*
import io.grimoire.reading.storage.*
import org.json.JSONArray
import org.json.JSONObject
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.util.zip.GZIPInputStream

internal fun recoveryFile(directory: Path): Path = directory.resolve("recovery/before-upgrade.json.gz")

// Read the old tables directly. No mirror, refreshed metadata, URL folding or exchange filters.
private fun Connection.legacyBooks() = query("SELECT $BOOK_COLUMNS FROM books ORDER BY rowid") { row ->
    val book = readBookRow(row, emptyList())
    val key = book.key
    val states = query("SELECT chapter_url,state FROM reading_states WHERE source_id=? AND novel_url=?",
        key.sourceId, key.url) { row ->
        // An unreadable row stays in its table, and reads as absent here as it does in an open library.
        runCatching { row.getString(1) to decodeReadingStateRecord(row.getString(2)).value }.getOrNull()
    }.filterNotNull().toMap()
    val marks = incognitoReadMarks(key)
    book.copy(readChapters = states.filterValues { it.status == ReadStatus.READ }.keys,
        firstReadAt = states.mapNotNull { (url, value) -> value.firstReadAt?.let { url to it } }.toMap(),
        incognitoRead = marks.keys, incognitoMarks = marks.mapValues { it.value.firstReadAt })
}

internal fun Connection.prepareUpgrade(directory: Path): List<SavedBook> {
    val books = legacyBooks()
    val destination = recoveryFile(directory)
    val parent = Files.createDirectories(destination.parent)
    if (Files.getFileStore(parent).supportsFileAttributeView("posix")) {
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
    }
    val stage = Files.createTempFile(parent, "before-", ".tmp")
    try {
        fun setting(name: String) = query("SELECT value FROM settings WHERE name=?", name) { it.getString(1) }.singleOrNull()
        val categories = query("SELECT id,name,sort_order,is_default,is_hidden FROM categories") {
            DesktopCategory(it.getLong(1), it.getString(2), it.getInt(3), it.getBoolean(4), it.getBoolean(5))
        }
        val repos = query("SELECT repository,index_url,name,enabled FROM extension_repositories WHERE builtin=0") {
            RepositoryView(it.getString(1), it.getString(2), null, false, it.getString(3), false, it.getBoolean(4), false, 0)
        }
        writeBackup(stage, books, categories, repos, "before-upgrade", System.currentTimeMillis(),
            decodeReaderSettings(setting("reader")), restorableNuBookmarks(setting("nu_bookmarks")?.let(::JSONArray)),
            encodeAndroidNuLinks(decodeNuLinks(setting("nu_links"))), recovery = true) { key ->
            query("""SELECT content,content_version FROM contents WHERE source_id=? AND novel_url=?
                AND chapter_url=? AND has_content=1""", key.novel.sourceId, key.novel.url, key.url) {
                // The text only converts the place to an item. A damaged copy must not block the upgrade.
                runCatching { decodeChapterContent(StoredChapterContent(it.getString(1), it.getInt(2))) }.getOrNull()
            }.singleOrNull()
        }
        FileChannel.open(stage, WRITE).use { it.force(true) }
        val expected = books
        val decoded = readBackup(stage)
        check(decoded.version == 2 && decoded.novels.map { it.key } == expected.map { it.key })
        check(decoded.categories.size == categories.size && decoded.repositories.size == repos.size)
        // Normal restore may fold repeated addresses. Verify raw occurrence counts too.
        val raw = GZIPInputStream(Files.newInputStream(stage)).bufferedReader().use { JSONObject(it.readText()) }.getJSONArray("novels")
        expected.forEachIndexed { index, book ->
            val chapters = raw.getJSONObject(index).getJSONArray("chapters")
            val kept = book.backupChapters(true)
            check(chapters.length() == kept.size)
            kept.forEachIndexed { i, c -> check(chapters.getJSONObject(i).getString("url") == c.url) }
        }
        Files.move(stage, destination, ATOMIC_MOVE)
        if (java.io.File.separatorChar == '/') FileChannel.open(parent, READ).use { it.force(true) }
    } finally {
        Files.deleteIfExists(stage)
    }
    return books
}
