package io.grimoire.desktop

import io.grimoire.api.model.novel.PageContent
import io.grimoire.desktop.NumberedBook.Companion.PERSUASION
import io.grimoire.desktop.NumberedBook.Companion.storeNumbered
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.SyncIds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Source EPUBs that an earlier version stored get their lasting addresses, or stay as they are. As Android's `SourceBookMoverTest`. */
class SourceBookMoveTest {
    @get:Rule val temp = TemporaryFolder()
    private val open = ArrayList<LocalLibrary>()
    @After fun close() = open.forEach { it.close() }

    private var folder: Path? = null
    private fun library(): LocalLibrary = LocalLibrary(temp.newFolder().toPath().also { folder = it }).also { open += it }
    private fun LocalLibrary.reopened(): LocalLibrary { close(); open -= this; return LocalLibrary(folder!!).also { open += it } }
    private fun book(pages: List<BookPage> = PERSUASION) = NumberedBook(pages, temp.newFile().toPath())
    private val key = NovelKey(LibraryRows.SOURCE, "/edition.php?id=1")
    private fun at(number: Int) = ChapterKey(key, "${key.url}/$number")
    private fun LocalLibrary.now(): SavedBook = checkNotNull(book(key))
    private fun SavedBook.read(): List<String> = chapters.filter { it.url in readChapters && it.url !in incognitoMarks }.map { it.name }
    private fun LocalLibrary.moveAll() = numberedSourceBooks().count { moveSourceBook(it) }
    private fun LocalLibrary.rows(sql: String): List<String> = extensionRead { db ->
        db.query(sql) { row -> (1..row.metaData.columnCount).joinToString("|") { row.getString(it).orEmpty() } }
    }
    /** All that is stored, without the count of attempts. */
    private fun LocalLibrary.dump(): List<String> = rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name != 'epub_moves'")
        .flatMap { table -> rows("SELECT * FROM $table").map { "$table: $it" } }.sorted()

    @Test fun everythingOfTheBookMovesByItsOwnFile() {
        val library = library()
        val book = book()
        library.storeNumbered(key, book)
        assertEquals(PERSUASION.filter { it.text }.map { it.title }, library.now().chapters.map { it.name })
        library.setHistoryRecording(true)
        library.markChapters(listOf(at(1), at(4)), true, 5L)
        library.recordOpenedChapter(DesktopOpenedChapter(at(3), "Persuasion", "Lyme"), 6L)
        // Not written yet: the move saves it first.
        library.position(at(3), 1, 4, portable = PortableChapterProgress(.4, 2, 0))
        assertEquals(1, library.moveAll())

        assertTrue(library.hasLastingChapters(key))
        val now = library.now()
        assertEquals(PERSUASION.map { it.title }, now.chapters.map { it.name })
        assertEquals(book.addresses, now.chapters.map { it.url })
        assertEquals(book.addresses.toSet(), now.downloaded)
        assertEquals(listOf("Kellynch", "Bath"), now.read())
        assertEquals("The headings before what was read", setOf(book.addresses[1], book.addresses[5]), now.incognitoRead)
        assertEquals(.4, library.chapterProgress(ChapterKey(key, book.addresses[4]))!!, 1e-6)
        assertEquals(ReadPosition(book.addresses[4], 1, 4), now.position)
        assertEquals(book.addresses[4], now.continueChapter()?.url)
        assertEquals(listOf(book.addresses[4]), library.openedHistory().map { it.chapter.key.url })
        assertEquals(book.now.chapters[4].content, library.downloaded(ChapterKey(key, book.addresses[4]))!!.map { it.content })
        // Once is enough, and a chapter that the window knows by its number is found.
        val moved = library.dump()
        assertEquals(0, library.moveAll())
        assertEquals(moved, library.dump())
        assertEquals(book.addresses[4], library.chapterNow(key, "${key.url}/3"))
        assertEquals(book.addresses[4], library.chapterNow(key, book.addresses[4]))
        val later = library.reopened()
        assertEquals("Also after a restart", book.addresses[4], later.chapterNow(key, "${key.url}/3"))
        assertNull(later.chapterNow(key, "${key.url}/99"))
    }

    @Test fun aPlaceKeepsItsLetters() {
        val library = library()
        // The earlier version kept line breaks inside a paragraph as spaces of their own; what counts are the letters.
        val path = temp.newFile().toPath()
        Files.write(path, EpubSourceTest.book(listOf("One" to "<p>First   words\n of it.</p><div>Second words.<br/>Third words, which go on.</div>")))
        val hash = Files.newInputStream(path).use(io.grimoire.reading.sync.LocalBooks::sha256)
        val (novel, chapters) = parseSourceEpub(path, key.url, "Book")
        library.rememberSourceBook(key, novel.copy(url = key.url))
        library.storeSourceEpub(key, novel, chapters, 1L, path, hash)
        library.extensionWrite { it.execute("DELETE FROM epub_moves") }
        fun text() = library.downloaded(ChapterKey(key, library.now().chapters.single().url))!!.map { (it.content as PageContent.Text).text }
        val before = text()
        val paragraph = before.indexOfFirst { "Third" in it }
        library.setHistoryRecording(true)
        library.position(at(0), paragraph, before[paragraph].indexOf("which"), portable = PortableChapterProgress(.8, null, null))
        assertEquals(1, library.moveAll())
        val place = library.now().position!!
        assertTrue(text()[place.paragraph].substring(place.offset).startsWith("which go on"))
    }

    @Test fun aMoveThatStopsChangesNothingAndIsDoneAtTheNextStart() {
        var library = library()
        library.storeNumbered(key, book())
        library.markChapters(listOf(at(1)), true, 5L)
        val before = library.dump()
        for (point in listOf("UPDATE ON books", "INSERT ON epub_numbers", "INSERT ON source_chapter_identities")) {
            library.extensionWrite { it.execute("CREATE TRIGGER stop BEFORE $point BEGIN SELECT RAISE(ABORT, 'stopped'); END") }
            assertEquals(point, 0, library.moveAll())
            library.extensionWrite { it.execute("DROP TRIGGER stop") }
            assertEquals(point, before, library.dump())
            assertEquals("Not again in one run", 0, library.moveAll())
            library.extensionWrite { it.execute("DELETE FROM epub_moves") }
            library = library.reopened()
        }
        assertEquals(1, library.moveAll())
        assertEquals(listOf("Kellynch"), library.now().read())
    }

    @Test fun aDamagedFileIsTriedThreeTimesAndTheBookWorksAsBefore() {
        var library = library()
        val book = book()
        library.storeNumbered(key, book)
        library.markChapters(listOf(at(1)), true, 5L)
        val before = library.dump()
        var tried = 0
        repeat(5) {
            assertNull(library.readSourceMove(key) { _, _, _ -> tried++; throw java.util.zip.ZipException() })
            assertEquals(before, library.dump())
            library = library.reopened()
        }
        assertEquals(3, tried)
        assertTrue(library.numberedSourceBooks().isEmpty())
        // The book works by its numbers, and the next download brings the addresses.
        library.markChapters(listOf(at(4)), true, 6L)
        assertEquals(listOf("Kellynch", "Bath"), library.now().read())
        library.keepSourceEpub(key, book.path, "Book", 7L)
        assertTrue(library.hasLastingChapters(key))
        assertEquals(PERSUASION.map { it.title }, library.now().chapters.map { it.name })
        assertEquals(listOf("Kellynch", "Bath"), library.now().read())
    }

    /** What only the reader of earlier versions takes is a book with numbers, once and for all. */
    @Test fun aFileWithoutLastingAddressesKeepsItsNumbers() {
        val library = library()
        val book = book()
        library.storeNumbered(key, book)
        library.markChapters(listOf(at(1)), true, 5L)
        val before = library.dump()
        assertNull(library.readSourceMove(key) { path, _, _ -> parseSourceEpub(path, key.url, "Book").let { (novel, chapters) -> SourceBook(novel, chapters, null) } })
        assertEquals(before, library.dump())
        assertTrue(library.numberedSourceBooks().isEmpty())
        // Another such file replaces it as before.
        val (novel, chapters) = parseSourceEpub(book.path, key.url, "Book")
        library.storeSourceEpub(key, novel, chapters, 6L, book.path, book.hash)
        assertEquals((0..6).map { "${key.url}/$it" }, library.now().chapters.map { it.url })
        assertEquals(listOf("Kellynch"), library.now().read())
        assertTrue(library.numberedSourceBooks().isEmpty())
        // A book with lasting addresses never goes back to numbers.
        library.keepSourceEpub(key, book.path, "Book", 7L)
        val moved = library.dump()
        assertThrows(IllegalArgumentException::class.java) { library.storeSourceEpub(key, novel, chapters, 8L, book.path, book.hash) }
        val damaged = Files.write(temp.newFile().toPath(), byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) { library.keepSourceEpub(key, damaged, "Book", 8L) }
        assertEquals(moved, library.dump())
    }

    @Test fun aFileThatCannotBeReadNowOrAnOpenBookIsNoAttempt() {
        var library = library()
        library.storeNumbered(key, book())
        repeat(5) {
            assertNull(library.readSourceMove(key) { _, _, _ -> throw IOException("No space left on device") })
            library = library.reopened()
        }
        repeat(5) {
            assertFalse(library.applySourceMove(library.readSourceMove(key)!!) { true })
            assertFalse(library.hasLastingChapters(key))
        }
        assertTrue(library.moveSourceBook(key))
    }

    @Test fun aFileThatIsGoneLeavesTheBookAndBringsTheAddressesWhenItComesBack() {
        val other = PERSUASION.toMutableList().apply { add(3, BookPage("Winthrop")); removeAt(0) }
        for ((edition, pages) in listOf(PERSUASION, other).withIndex()) for (noted in listOf(true, false)) for (deleted in listOf(true, false)) {
            val what = "edition $edition, noted $noted, deleted $deleted"
            val library = library()
            library.storeNumbered(key, book(), noted = noted)
            library.setHistoryRecording(true)
            library.markChapters(listOf(at(1), at(4)), true, 5L)
            library.position(at(3), 1, 0, portable = PortableChapterProgress(.4, 2, 0))
            library.flush()
            if (deleted) library.deleteSourceDownload(key) else Files.delete(library.sourceOriginal(key)!!)
            val before = library.dump()
            assertEquals(what, 0, library.moveAll())
            assertEquals(what, before, library.dump())
            // The texts went with the download, so where the list differs only names are left to go by.
            val next = book(pages)
            library.keepSourceEpub(key, next.path, "Book", 6L)
            val now = library.now()
            assertEquals(what, pages.map { it.title }, now.chapters.map { it.name })
            assertEquals(what, next.addresses, now.chapters.map { it.url })
            assertEquals(what, listOf("Kellynch", "Bath"), now.read())
            assertEquals(what, listOf("Lyme"), now.chapters.filter { it.url in now.portableProgress }.map { it.name })
            library.close(); open -= library
        }
    }

    /** What the old numbers mean is known from the old file while it is here, also when the new one is another edition. */
    @Test fun anotherEditionComesBeforeTheMove() {
        val alike = List(6) { BookPage("Northanger Abbey") }
        val library = library()
        val first = book(alike)
        library.storeNumbered(key, first)
        library.markChapters(listOf(at(1), at(4)), true, 5L)
        // The same documents behind a new one. Their texts name their place, so they are told apart by that.
        val path = temp.newFile().toPath()
        Files.write(path, EpubSourceTest.book(listOf("Northanger Abbey" to "<p>A new preface.</p>") +
            alike.mapIndexed { i, page -> page.title to "<p>What page $i of ${page.title} tells, at some length.</p><p>And more of it.</p>" }))
        library.keepSourceEpub(key, path, "Book", 6L)
        val now = library.now()
        assertEquals(listOf(2, 5), now.chapters.indices.filter { now.chapters[it].url in now.readChapters })
        val reopened = library.reopened()
        assertNull("A number of two editions", reopened.chapterNow(key, "${key.url}/4"))
    }

    /** An edition after the move: also chapters with lasting addresses follow what they say. */
    @Test fun anotherEditionAfterTheMove() {
        val library = library()
        val first = book()
        library.keepSourceEpub(key.also { library.rememberSourceBook(it, first.now.novel.copy(url = it.url)) }, first.path, "Book", 1L)
        library.markChapters(listOf(2, 6).map { ChapterKey(key, first.addresses[it]) }, true, 5L)
        val next = book(PERSUASION.toMutableList().apply { add(3, BookPage("Winthrop")); removeAt(6) })
        library.keepSourceEpub(key, next.path, "Book", 6L)
        assertEquals(listOf("Kellynch"), library.now().read().filter { it == "Kellynch" })
        assertEquals(next.addresses, library.now().chapters.map { it.url })
        assertEquals(next.addresses[2], library.chapterNow(key, first.addresses[2]))
        library.keepSourceEpub(key, first.path, "Book", 7L)
        assertEquals(first.addresses, library.now().chapters.map { it.url })
        assertEquals(listOf("Kellynch", "Bath"), library.now().read())
    }

    @Test fun deleteDownloadWorksWithoutTheSource() {
        val library = library()
        val book = book()
        library.storeNumbered(key, book)
        library.markChapters(listOf(at(1)), true, 5L)
        assertTrue(library.moveSourceBook(key))
        assertTrue(isWholeBook(library.now(), null))
        library.deleteSourceDownload(key)
        assertNull(library.sourceOriginal(key))
        assertTrue(library.now().downloaded.isEmpty())
        // What the old numbers mean stays, and the file coming back changes nothing else.
        assertEquals(book.addresses[2], library.reopened().also { assertTrue(it.hasLastingChapters(key)) }.chapterNow(key, "${key.url}/1"))
        val again = open.last()
        again.keepSourceEpub(key, book.path, "Book", 6L)
        assertEquals(book.addresses.toSet(), again.now().downloaded)
        assertEquals(listOf("Kellynch"), again.now().read())
    }

    /** The move happens by itself: it brings no download back that the reader deleted. A page that is new comes with its text. */
    @Test fun aChapterWhoseDownloadWasDeletedStaysDeleted() {
        val library = library()
        val book = book()
        library.storeNumbered(key, book)
        library.markChapters(listOf(at(1)), true, 5L)
        library.deleteDownloads(listOf(at(1), at(3)))
        assertTrue(library.moveSourceBook(key))
        val gone = setOf(book.addresses[2], book.addresses[4])
        assertEquals(book.addresses.toSet() - gone, library.now().downloaded)
        for (url in gone) assertNull(library.downloaded(ChapterKey(key, url)))
        assertEquals(listOf("Kellynch"), library.now().read())
        // Downloading the book is the reader's wish for all of it.
        library.keepSourceEpub(key, book.path, "Book", 6L)
        assertEquals(book.addresses.toSet(), library.now().downloaded)
        assertEquals(listOf("Kellynch"), library.now().read())
    }

    /** Two books of the same file become one, as when a source is listed by another address. */
    @Test fun twoMovedBooksOfOneFileBecomeOne() {
        for (bothMoved in listOf(true, false)) {
            val library = library()
            val book = book()
            val other = NovelKey(key.sourceId, "https://books.test${key.url}")
            fun chapter(key: NovelKey, page: Int) = ChapterKey(key, book.addresses[page])
            library.storeNumbered(other, book)
            assertTrue(library.moveSourceBook(other))
            if (bothMoved) {
                library.storeNumbered(key, book)
                assertTrue(library.moveSourceBook(key))
                library.markChapters(listOf(chapter(key, 2)), true, 5L)
            } else library.rememberSourceBook(key, book.now.novel.copy(url = key.url))
            library.markChapters(listOf(chapter(other, 6), chapter(other, 7)), true, 6L)
            library.extensionWrite { db ->
                if (bothMoved) putNumberedMark(JdbcSyncSql(db), chapter(key, 2), DOUBTED)
                for (page in listOf(2, 7)) putNumberedMark(JdbcSyncSql(db), chapter(other, page), DOUBTED)
            }
            library.foldBooks(mapOf(other to key))
            assertNull(library.book(other))
            assertTrue("What the old numbers mean stays", library.hasLastingChapters(key))
            assertEquals(book.addresses[2], library.chapterNow(key, "${key.url}/1"))
            assertEquals(book.addresses, library.now().chapters.map { it.url })
            assertEquals(book.addresses.toSet(), library.now().downloaded)
            assertEquals(listOfNotNull("Kellynch".takeIf { bothMoved }, "Bath", "The Letter"), library.now().read())
            assertEquals(mapOf(book.addresses[2] to DOUBTED, book.addresses[7] to DOUBTED), library.extensionRead { numberedMarks(JdbcSyncSql(it), key) })
            assertEquals(book.addresses.size, library.rows("SELECT chapter_url FROM source_chapter_identities").size)
        }
    }

    /** A document the computer had listed twice becomes one chapter with all that was read of it. */
    @Test fun aDocumentThatWasListedTwiceIsOneChapter() {
        val path = temp.newFile().toPath()
        Files.write(path, EpubSourceTest.epub { entry ->
            entry("OPS/book.opf", """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Twice</dc:title></metadata>
                <manifest><item id="nav" href="nav.xhtml" properties="nav"/><item id="a" href="a.xhtml"/><item id="b" href="b.xhtml"/></manifest>
                <spine><itemref idref="a"/><itemref idref="b"/><itemref idref="a"/></spine></package>""".toByteArray())
            entry("OPS/nav.xhtml", """<html><body><nav epub:type="toc"><ol><li><a href="a.xhtml">One</a></li><li><a href="b.xhtml">Two</a></li></ol></nav></body></html>""".toByteArray())
            entry("OPS/a.xhtml", "<html><body><h1>One</h1><p>The first.</p></body></html>".toByteArray())
            entry("OPS/b.xhtml", "<html><body><h1>Two</h1><p>The second.</p></body></html>".toByteArray())
        })
        val hash = Files.newInputStream(path).use(io.grimoire.reading.sync.LocalBooks::sha256)
        val library = library()
        val (novel, chapters) = parseSourceEpub(path, key.url, "Book")
        library.rememberSourceBook(key, novel.copy(url = key.url))
        library.storeSourceEpub(key, novel, chapters, 1L, path, hash)
        library.extensionWrite { it.execute("DELETE FROM epub_moves") }
        val numbered = library.now().chapters
        library.markChapters(listOf(ChapterKey(key, numbered.last { it.name == "One" }.url)), true, 5L)
        assertTrue(library.moveSourceBook(key))
        assertEquals(listOf("One", "Two"), library.now().chapters.map { it.name })
        assertEquals(listOf("One"), library.now().read())
        assertNotNull(library.downloaded(ChapterKey(key, library.now().chapters[0].url)))
    }

    /** A chapter can have two rows, as one by its number and one that a backup left at its lasting address. */
    @Test fun twoRowsOfOneChapterBecomeOneWithAllThatWasKept() {
        val file = book()
        /** [act] gets the two rows; answers what is known of the one that is left. */
        fun joined(act: LocalLibrary.(ChapterKey, ChapterKey) -> Unit): String {
            val library = library()
            library.storeNumbered(key, file)
            library.setHistoryRecording(true)
            library.act(at(1), at(4))
            library.flush()
            val left = library.extensionWrite { it.joinChapterRows(key, listOf(at(1).url, at(4).url)) }
            val gone = (setOf(at(1).url, at(4).url) - left).single()
            fun rows(what: String, table: String) = library.rows("SELECT $what FROM $table WHERE chapter_url = '$left'")
            for (table in listOf("contents", "reading_states", "chapter_progress", "opened_history", "incognito_read_marks")) {
                assertEquals("$table keeps no second row", emptyList<String>(), library.rows("SELECT 1 FROM $table WHERE chapter_url = '$gone'"))
            }
            val now = library.now()
            return "read ${left in now.readChapters} at ${rows("json_extract(state, '$.value.firstReadAt')", "reading_states").joinToString()}, " +
                "only here ${left in now.incognitoMarks}, place ${library.chapterProgress(ChapterKey(key, left))}, " +
                "opened ${rows("opened_at", "opened_history").joinToString()}, text ${library.downloaded(ChapterKey(key, left)) != null}"
        }
        fun LocalLibrary.opened(chapter: ChapterKey, at: Long) = recordOpenedChapter(DesktopOpenedChapter(chapter, "Persuasion", "Page"), at)
        fun LocalLibrary.place(chapter: ChapterKey, place: Double) = position(chapter, 0, 0, portable = PortableChapterProgress(place, null, null))
        fun LocalLibrary.onlyHere(chapter: ChapterKey) = extensionWrite { it.putIncognitoReadMark(chapter, IncognitoReadMark(null)) }
        for (turned in listOf(false, true)) {
            fun check(what: String, expected: String, act: LocalLibrary.(ChapterKey, ChapterKey) -> Unit) =
                assertEquals("$what, turned $turned", expected, joined { one, other -> if (turned) act(other, one) else act(one, other) })
            check("one is read", "read true at 5, only here false, place null, opened , text true") { a, _ -> markChapters(listOf(a), true, 5L) }
            check("the first reading, the furthest place, the last opening", "read true at 5, only here false, place 0.6, opened 8, text true") { a, b ->
                markChapters(listOf(a), true, 5L); markChapters(listOf(b), true, 7L)
                opened(a, 4L); opened(b, 8L); place(a, .6); flush(); place(b, .3)
            }
            check("one is read only here", "read true at 5, only here false, place null, opened , text true") { a, b ->
                markChapters(listOf(a), true, 5L); markChapters(listOf(b), true, 3L); onlyHere(b)
            }
            check("read only here", "read true at 5, only here true, place 0.4, opened , text true") { a, b ->
                markChapters(listOf(a), true, 5L); onlyHere(a); place(b, .4)
            }
            check("one download deleted", "read true at 5, only here false, place null, opened , text true") { a, _ ->
                markChapters(listOf(a), true, 5L); deleteDownloads(listOf(a))
            }
            check("both deleted", "read true at 5, only here false, place null, opened , text false") { a, b ->
                markChapters(listOf(a), true, 5L); deleteDownloads(listOf(a, b))
            }
        }
    }

    @Test fun whatIsHeldForAChapterFollowsIt() {
        val library = library()
        val book = book()
        library.storeNumbered(key, book)
        fun hold(number: Int, name: String, reason: String) = library.extensionWrite {
            val snapshot = """{"chapter":{"url":"${key.url}/$number","name":"$name","read":true},"resume":false,"lastRead":1,"repeated":${reason == "REPEATED"}}"""
            it.execute("""INSERT INTO chapter_holds(source_id,novel_url,chapter_url,kind,reason,provenance,private,snapshot,imported_at)
                VALUES(?,?,?,'file',?,?,0,?,1)""", key.sourceId, key.url, "${key.url}/$number", reason, name, snapshot)
        }
        hold(4, "Bath", "VERIFY")
        hold(5, "The Letter", "REPEATED")
        assertTrue(library.moveSourceBook(key))
        val held = library.rows("SELECT chapter_url FROM chapter_holds")
        assertEquals("The other mark waits for the reader", listOf(book.addresses[7]), held)
        assertEquals("A mark of a backup that only waited for the chapter to be sure", listOf("Bath"), library.now().read())
    }

    @Test fun aDamagedStateCanBeWrittenAgain() {
        val library = library()
        library.storeNumbered(key, book())
        library.markChapters(listOf(at(2)), true, 10L)
        library.extensionWrite { it.execute("UPDATE reading_states SET state = 'damaged' WHERE chapter_url = ?", at(2).url) }
        library.extensionWrite { it.execute("UPDATE reading_states SET state = 'other' WHERE chapter_url = ?", at(2).url) }
        assertEquals(listOf("other"), library.rows("SELECT state FROM reading_states"))
    }

    @Test fun theAddressesAreTheOnesOfAnImportedBook() {
        val library = library()
        val book = book()
        library.storeNumbered(key, book)
        library.moveSourceBook(key)
        val imported = library.importLocalBook(parseLocalBook(book.path.let { Files.copy(it, temp.root.toPath().resolve("copy.epub")) }), 1L)
        assertEquals(imported.chapters.map { it.url }, library.now().chapters.map { it.url })
        assertEquals(imported.key.url, SyncIds.epubNovelUrl(book.hash))
        assertEquals(PERSUASION.indices.toList(), book.listOf(NumberingApp.PHONE))
    }
}
