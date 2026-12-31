package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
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

    private fun backup(
        book: NumberedBook, app: NumberingApp, read: Set<Int>, place: Int? = null, resume: Int? = place, names: Boolean = true,
    ) = book.backup(key, app, temp.newFile().toPath(), read, place, resume, names)

    private fun check(library: LocalLibrary, book: NumberedBook, read: Set<Int>, place: Int?, what: String, begun: Set<Int> = setOfNotNull(place)) {
        val now = library.book(key)!!
        assertEquals(what, book.addresses, now.chapters.map { it.url })
        assertEquals(what, read.map(book.addresses::get).toSet(), now.readChapters - now.incognitoRead)
        assertEquals(what, begun.map(book.addresses::get).toSet(), now.portableProgress.filterValues { it.fraction in .01..<1.0 }.keys)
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

    private val alike = List(6) { BookPage("Northanger Abbey", text = it != 1) }

    /** The phone's number 3 is another page than the computer's, and every page has the same title. */
    @Test fun thePhonesBackupWithEqualTitlesInABookAtItsOldNumbers() {
        for (noted in listOf(true, false)) for (own in listOf(true, false)) for (again in listOf(true, false)) {
            val what = "identities $noted, own mark $own, file downloaded again $again"
            val book = numbered(alike)
            val library = library()
            library.storeNumbered(key, book, noted = noted)
            if (own) library.markChapters(listOf(ChapterKey(key, "${key.url}/4")), true, 2L)
            val list = library.book(key)!!.chapters
            val saved = backup(book, NumberingApp.PHONE, setOf(3), place = 4)
            library.restoreBackup(saved, 3L)
            assertEquals("$what: the list stays as it was", list, library.book(key)!!.chapters)
            assertEquals(what, if (own) setOf("${key.url}/4") else emptySet<String>(), library.book(key)!!.readChapters)
            assertEquals(what, 0, library.restoreBackup(saved, 4L).marked)
            if (again) library.keepSourceEpub(key, book.path, "Book", 5L) else assertTrue(what, library.moveSourceBook(key))
            val now = library.book(key)!!
            assertEquals(what, book.addresses, now.chapters.map { it.url })
            assertEquals(what, listOfNotNull(3, 5.takeIf { own }).map(book.addresses::get).toSet(), now.readChapters - now.incognitoRead)
            assertEquals(what, setOf(book.addresses[4]), now.portableProgress.filterValues { it.fraction in .01..<1.0 }.keys)
            assertEquals("$what: nothing beside the list", 0L, library.extensionRead { db ->
                db.query("SELECT COUNT(*) FROM source_chapter_identities WHERE listed = 0") { it.getLong(1) }.single()
            })
        }
    }

    /** Before the file is here the phone's list is all there is of the book, and it can be used. */
    @Test fun thePhonesBackupWithoutTheFile() {
        val book = numbered(alike)
        val library = library()
        library.restoreBackup(backup(book, NumberingApp.PHONE, setOf(2, 3), place = 4), 2L)
        val before = library.book(key)!!
        assertEquals(listOf(true, true, false), before.chapters.map { it.url in before.readChapters })
        assertEquals(before.chapters[2], before.continueChapter())
        assertTrue(isWholeBook(before, null))
        library.markChapters(listOf(ChapterKey(key, before.chapters[0].url)), false, 3L)
        library.markChapters(listOf(ChapterKey(key, before.chapters[2].url)), true, 4L)
        // One of the computer comes after it, and has other pages at these numbers.
        library.restoreBackup(backup(book, NumberingApp.COMPUTER, setOf(5)), 5L)
        assertEquals(listOf("${key.url}/4"), library.book(key)!!.chapters.map { it.url })
        library.keepSourceEpub(key, book.path, "Book", 6L)
        val now = library.book(key)!!
        assertEquals(book.addresses, now.chapters.map { it.url })
        assertEquals(setOf(3, 4, 5).map(book.addresses::get).toSet(), now.readChapters - now.incognitoRead)
    }

    /** Chapters of a website can have such addresses too. They are what they are, whichever app read them. */
    @Test fun aNovelOfAWebsiteWithNumbersForAddresses() {
        for (there in listOf(true, false)) {
            val library = library()
            val chapters = (1..4).map { Chapter("${key.url}/$it", "Chapter $it", 0L, it.toFloat()) }
            if (there) library.remember(key, Novel(key.url, "Serial", Language.EN, initialized = true), chapters)
            val saved = JSONObject().put("version", 2).put("createdAt", 1L).put("appVersionName", "0.1.0-beta.425").put("novels", JSONArray().put(JSONObject()
                .put("sourceId", key.sourceId).put("url", key.url).put("title", "Serial").put("favorite", true)
                .put("chapters", JSONArray(chapters.map { JSONObject().put("url", it.url).put("name", it.name).put("chapterNumber", it.chapterNumber).put("read", it == chapters[1]) }))))
            library.restoreBackup(readBackup(Files.writeString(temp.newFile().toPath(), saved.toString())), 2L)
            assertEquals(chapters.map { it.url }, library.book(key)!!.chapters.map { it.url })
            assertEquals(setOf(chapters[1].url), library.book(key)!!.readChapters)
        }
    }

    /**
     * Whose numbers they are is asked only of an EPUB. The installed source says whether it is one. Without the source, its
     * chapters have to be as the apps made them: the numbers from 0, the chapters from 1, and no date.
     */
    @Test fun onlyTheChaptersOfAnEpubWereNumberedByAnApp() {
        class Case(val what: String, val epub: Boolean, val source: Boolean?, val from: Int = 0, val date: Long = 0L, val number: (Int) -> Float = { it + 1f })
        val dated = 1_600_000_000_000L
        val cases = listOf(
            Case("a website whose source is installed", false, source = false),
            Case("the same with dates", false, source = false, date = dated),
            Case("an EPUB source", true, source = true),
            Case("an EPUB source, whatever dates and numbers say", true, source = true, date = dated, number = { it + 5f }),
            Case("not installed, with dates", false, source = null, date = dated),
            Case("not installed, numbers from 1", false, source = null, from = 1),
            Case("not installed, chapters from 0", false, source = null, number = { it.toFloat() }),
            Case("not installed, as the apps did it", true, source = null),
        )
        for (case in cases) for (app in NumberingApp.entries) for (there in listOf(true, false)) {
            val what = "${case.what}, $app, already here $there"
            val library = library()
            val chapters = List(4) { Chapter("${key.url}/${it + case.from}", "Chapter ${it + 1}", case.date, case.number(it)) }
            if (there) library.remember(key, Novel(key.url, "Serial", Language.EN, initialized = true), chapters)
            val saved = JSONObject().put("version", 2).put("createdAt", 1L).put("appVersionName", if (app == NumberingApp.COMPUTER) "desktop-0.1.0-alpha.32" else "0.1.0-beta.425")
                .put("novels", JSONArray().put(JSONObject().put("sourceId", key.sourceId).put("url", key.url).put("title", "Serial").put("favorite", true)
                    .put("chapters", JSONArray(chapters.map { JSONObject().put("url", it.url).put("name", it.name).put("uploadDate", it.uploadDate)
                        .put("chapterNumber", it.chapterNumber).put("read", it == chapters[2]) }))))
            val contents = readBackup(Files.writeString(temp.newFile().toPath(), saved.toString()))
            repeat(2) { library.restoreBackup(contents, 2L) { case.source } }
            val now = library.book(key)!!
            val waits = case.epub && app == NumberingApp.PHONE
            fun waiting(chapter: Chapter) = chapterAddressOf(app, sourceChapterPlace(key.url, chapter.url)!!, chapter.name)
            assertEquals(what, chapters.map { if (waits && !there) waiting(it) else it.url }, now.chapters.map { it.url })
            assertEquals(what, if (!waits) setOf(chapters[2].url) else if (there) emptySet() else setOf(waiting(chapters[2])), now.readChapters)
            val noted = library.extensionRead { numberedMarks(JdbcSyncSql(it), key) }
            assertEquals(what, case.epub && app == NumberingApp.COMPUTER, noted.isNotEmpty())
            assertEquals(what, waits && there, library.extensionRead { db -> db.query("SELECT 1 FROM source_chapter_identities") { 1 }.isNotEmpty() })
            library.close(); open -= library
        }
    }

    /** Titles that only count say nothing, but a new backup has the address the chapter will have. */
    @Test fun aNewBackupInABookAtItsOldNumbers() {
        val book = numbered(List(4) { BookPage("Chapter ${it + 1}") })
        val from = library()
        from.storeNumbered(key, book)
        from.moveSourceBook(key)
        from.markChapters(listOf(ChapterKey(key, book.addresses[1])), true, 2L)
        from.position(ChapterKey(key, book.addresses[2]), 0, 0, portable = PortableChapterProgress(.4, 1, 0))
        from.flush()
        val saved = BackupContents(2, 1L, listOf(written(from)), emptyList(), emptyList(), app = NumberingApp.COMPUTER)
        for (noted in listOf(true, false)) for (again in listOf(true, false)) {
            val what = "identities $noted, file downloaded again $again"
            val library = library()
            library.storeNumbered(key, book, noted = noted)
            val list = library.book(key)!!.chapters
            library.restoreBackup(saved, 3L)
            assertEquals(what, list, library.book(key)!!.chapters)
            assertEquals("$what: what the list does not have is not counted", emptySet<String>(), library.book(key)!!.readChapters)
            assertEquals(what, 0, library.restoreBackup(saved, 4L).marked)
            if (again) library.keepSourceEpub(key, book.path, "Book", 5L) else assertTrue(what, library.moveSourceBook(key))
            check(library, book, setOf(1), null, what, begun = setOf(2))
        }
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
