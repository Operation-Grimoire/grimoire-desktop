package io.grimoire.desktop

import io.grimoire.desktop.NumberedBook.Companion.PERSUASION
import io.grimoire.desktop.NumberedBook.Companion.storeNumbered
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.NumberingApp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** Backups with the chapter numbers of earlier versions, of this app and of Android. As Android's `BackupNumbersTest`. */
class BackupNumbersTest {
    @get:Rule val temp = TemporaryFolder()
    private val open = ArrayList<LocalLibrary>()
    @After fun close() = open.forEach { it.close() }
    private fun library() = LocalLibrary(temp.newFolder().toPath()).also { open += it }
    private val key = NovelKey(LibraryRows.SOURCE, "/n/1")
    private fun numbered(pages: List<BookPage> = PERSUASION) = NumberedBook(pages, temp.newFile().toPath())

    /** The file an earlier version of [app] wrote; without [names] one that does not say which app it is from. */
    private fun backup(
        book: NumberedBook, app: NumberingApp, read: Set<Int>, place: Int? = null, resume: Int? = place, names: Boolean = true,
    ): BackupContents {
        val list = book.listOf(app)
        val root = JSONObject().put("version", 2).put("createdAt", 1L).put("novels", JSONArray().put(JSONObject()
            .put("sourceId", key.sourceId).put("url", key.url).put("title", "Book").put("favorite", true).put("lastReadAt", 1_700_000_000_000L)
            .put("resumeChapterUrl", resume?.let { "${key.url}/${list.indexOf(it)}" } ?: JSONObject.NULL)
            .put("chapters", JSONArray(list.mapIndexedNotNull { n, page ->
                if (page !in read && page != place) null else JSONObject().put("url", "${key.url}/$n").put("name", book.pages[page].title)
                    .put("chapterNumber", n + 1).put("read", page in read).put("readProgress", if (page == place) .4 else 0.0)
                    .apply { if (page in read) put("firstReadAt", 1_700_000_000_000L + n) }
            }))))
        if (names) root.put("appVersionName", if (app == NumberingApp.COMPUTER) "desktop-0.1.0-alpha.32" else "0.1.0-beta.425")
        return readBackup(Files.writeString(temp.newFile().toPath(), root.toString()))
    }

    private fun check(library: LocalLibrary, book: NumberedBook, read: Set<Int>, place: Int?, what: String) {
        val now = library.book(key)!!
        assertEquals(what, book.addresses, now.chapters.map { it.url })
        assertEquals(what, read.map(book.addresses::get).toSet(), now.readChapters - now.incognitoRead)
        assertEquals(what, listOfNotNull(place).map(book.addresses::get).toSet(), now.portableProgress.filterValues { it.fraction in .01..<1.0 }.keys)
        if (place != null) assertEquals(what, book.addresses[place], now.continueChapter()?.url)
        assertEquals("$what: nothing beside the list", 0, library.extensionRead { db ->
            db.query("SELECT 1 FROM source_chapter_identities WHERE listed = 0") { 1 }.size
        })
    }

    @Test fun itsMarksGoToTheirChaptersWheneverTheFileIsThere() {
        for (pages in listOf(PERSUASION, List(7) { BookPage("Northanger Abbey", text = it != 1) })) for (app in NumberingApp.entries) {
            val book = numbered(pages)
            val saved = backup(book, app, setOf(3, 6), place = 4)
            fun run(what: String, steps: (LocalLibrary) -> Unit) {
                val library = library()
                steps(library)
                check(library, book, setOf(3, 6), 4, "${pages[0].title} $app: $what")
                // The backup's name of the novel counts again, as for every book.
                fun reading() = library.book(key)!!.copy(novel = book.now.novel)
                val before = reading()
                assertEquals(0, library.restoreBackup(saved, 9L).marked)
                assertEquals("${pages[0].title} $app: $what, and once more", before, reading())
                library.close(); open -= library
            }
            fun LocalLibrary.fetch() = keepSourceEpub(key, book.path, "Book", 3L)
            run("the file is downloaded after it") { it.restoreBackup(saved, 2L); it.fetch() }
            run("the book has moved") { it.storeNumbered(key, book); it.moveSourceBook(key); it.restoreBackup(saved, 4L) }
            run("the book was downloaded by this version") {
                it.rememberSourceBook(key, book.now.novel.copy(url = key.url)); it.fetch(); it.restoreBackup(saved, 4L)
            }
        }
    }

    @Test fun theReadersOwnBackupBeforeTheMove() {
        for (pages in listOf(PERSUASION, List(7) { BookPage("Northanger Abbey", text = it != 1) })) {
            val book = numbered(pages)
            val library = library()
            library.storeNumbered(key, book)
            library.restoreBackup(backup(book, NumberingApp.COMPUTER, setOf(3, 6), place = 4), 2L)
            assertTrue(library.moveSourceBook(key))
            check(library, book, setOf(3, 6), 4, "The numbers are the same")
        }
    }

    /** Older backups do not say which app they are from. The names do, where the two apps would mean two chapters. */
    @Test fun aBackupThatDoesNotSayWhoseItIs() {
        for (app in NumberingApp.entries) {
            val book = numbered()
            val library = library()
            library.storeNumbered(key, book)
            library.moveSourceBook(key)
            library.restoreBackup(backup(book, app, setOf(3, 6), place = 4, names = false), 2L)
            assertEquals("$app", setOf(3, 6).map(book.addresses::get).toSet(), library.book(key)!!.run { readChapters - incognitoRead })
        }
    }

    /** What the computer had finished is finished here too, but nobody else hears of the pages it never listed. */
    @Test fun aFinishedBookOfTheComputer() {
        for (before in listOf(true, false)) {
            val book = numbered()
            val library = library()
            library.setHistoryRecording(true)
            val saved = backup(book, NumberingApp.COMPUTER, book.listOf(NumberingApp.COMPUTER).toSet())
            if (before) library.restoreBackup(saved, 2L) else library.rememberSourceBook(key, book.now.novel.copy(url = key.url))
            library.keepSourceEpub(key, book.path, "Book", 3L)
            if (!before) library.restoreBackup(saved, 4L)
            val now = library.book(key)!!
            assertTrue("$before", now.chapters.all { it.url in now.readChapters })
            assertEquals(setOf(1, 5).map(book.addresses::get).toSet(), now.incognitoRead)
            val again = written(library)
            assertEquals("$before", book.listOf(NumberingApp.COMPUTER).map(book.addresses::get).toSet(), again.readChapters)
            assertTrue(again.incognitoRead.isEmpty() && again.privateMarks.isEmpty())
            assertEquals(7, again.chapters.size)
        }
    }

    private fun written(library: LocalLibrary): BackupNovel {
        val file = temp.newFile().toPath()
        val snapshot = library.backupSnapshot()
        assertEquals(0, snapshot.omissions)
        writeBackup(file, snapshot.books, emptyList(), emptyList(), "1", 5L)
        return readBackup(file).also { assertEquals(NumberingApp.COMPUTER, it.app) }.novels.single()
    }

    /** A new backup names the chapters by their lasting addresses, and leaves out what is in doubt. */
    @Test fun aNewBackup() {
        val book = numbered()
        val library = library()
        library.storeNumbered(key, book)
        library.moveSourceBook(key)
        library.setHistoryRecording(true)
        fun chapter(page: Int) = ChapterKey(key, book.addresses[page])
        library.markChapters(listOf(chapter(3), chapter(5)), true, 5L)
        library.position(chapter(5), 0, 0, portable = PortableChapterProgress(.4, 1, 0))
        library.flush()
        library.extensionWrite { putNumberedMark(JdbcSyncSql(it), chapter(5), DOUBTED) }
        val saved = written(library)
        assertEquals(listOf(book.addresses[3]), saved.chapters.map { it.url })
        assertNull(saved.resumeChapterUrl)
        // Before the file and after it.
        for (first in listOf(true, false)) {
            val there = library()
            val contents = BackupContents(2, 1L, listOf(saved), emptyList(), emptyList(), app = NumberingApp.COMPUTER)
            if (first) there.restoreBackup(contents, 6L) else there.rememberSourceBook(key, book.now.novel.copy(url = key.url))
            there.keepSourceEpub(key, book.path, "Book", 7L)
            if (!first) there.restoreBackup(contents, 8L)
            check(there, book, setOf(3), null, "first $first")
        }
        // The reader's own word makes it part of the next one.
        library.markChapters(listOf(chapter(5)), true, 9L)
        assertEquals(setOf(book.addresses[3], book.addresses[5]), written(library).readChapters)
    }

    /** An earlier version could list one document twice, and the backup has both. */
    @Test fun twoEntriesOfOneChapterCountOnce() {
        val book = numbered()
        val library = library()
        library.storeNumbered(key, book)
        library.moveSourceBook(key)
        library.extensionWrite { db ->
            val twice = savedNumbers(JdbcSyncSql(db), key)!!.encode().let(::JSONObject)
            val lists = twice.getJSONArray("lists")
            for (i in 0 until lists.length()) lists.getJSONObject(i).getJSONArray("numbers").let { it.put(JSONObject(it.getJSONObject(2).toString())) }
            db.execute("UPDATE epub_numbers SET numbers = ?", twice.toString())
        }
        val list = book.listOf(NumberingApp.COMPUTER)
        val saved = backup(book, NumberingApp.COMPUTER, setOf(list[2]))
        val entry = saved.novels.single()
        val copy = "${key.url}/${list.size}"
        val both = entry.copy(chapters = entry.chapters + entry.chapters.single().copy(url = copy),
            progress = mapOf(copy to PortableChapterProgress(.2, null, null)), occurrences = emptyList())
        library.restoreBackup(saved.copy(novels = listOf(both)), 2L)
        assertEquals(setOf(book.addresses[list[2]]), library.book(key)!!.run { readChapters - incognitoRead })
    }
}
