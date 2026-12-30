package io.grimoire.desktop

import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** EPUBs whose files break lines in the middle of a paragraph, as Project Gutenberg's do at 70 columns. */
class EpubLineBreaksTest {
    @get:Rule val temp = TemporaryFolder()

    private fun epub(vararg bodies: String): Path = temp.newFolder().toPath().resolve("Wrapped.epub").also { path ->
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Wrapped</dc:title></metadata><manifest>""" +
                bodies.indices.joinToString("") { """<item id="c$it" href="c$it.xhtml"/>""" } + "</manifest><spine>" +
                bodies.indices.joinToString("") { """<itemref idref="c$it"/>""" } + "</spine></package>")
            bodies.forEachIndexed { at, body -> entry("c$at.xhtml", "<html><body>$body</body></html>") }
        }
    }

    private fun texts(body: String) = parseLocalBook(epub(body)).chapters.single().content.map { (it as PageContent.Text).text }

    @Test fun aLineBreakInTheFileIsASpaceInTheText() {
        assertEquals(listOf("It was the best of times, it was the worst of times.", "Next one."), texts("""
            <p>It was the best of times,
            it was the
              worst of times.</p>
            <p>
              Next one.
            </p>"""))
        assertEquals(listOf("A word in bold and one more."), texts("<p>A word\nin <b>\nbold\n</b>\nand <i>one</i>\r\n more.</p>"))
    }

    @Test fun whatTheAuthorBrokeStaysBroken() {
        assertEquals(listOf("Two roads diverged\nin a yellow wood"), texts("<p>Two roads diverged<br/>\n   in a yellow\n wood</p>"))
        assertEquals("one\n    more  room", texts("<pre>one\n    more  room</pre>").single())
        // A no-break space is not white space to HTML.
        assertEquals(listOf("a\u00a0\u00a0b"), texts("<p>a&#160;&#160;b</p>"))
    }

    private val chapters = arrayOf(
        "<p>First paragraph\nof one.</p><p>Second paragraph,\nwhere reading\nstopped.</p><p>Third.</p>",
        "<p>Another\nchapter.</p>",
    )

    private fun ImportedBook.with(content: (Int, ImportedChapter) -> List<PageContent>) = ImportedBook(
        novel, chapters.mapIndexed { at, it -> it.copy(content = content(at, it)) }, format, sha256, original, numbering)

    /** A library with the book as earlier versions stored it: with the line breaks of the file. */
    private fun earlier(library: LocalLibrary, path: Path): SavedBook {
        val book = parseLocalBook(path)
        val saved = library.importLocalBook(book.with { _, it -> it.oldContent ?: it.content }, 1L)
        library.extensionWrite { it.execute("DELETE FROM settings WHERE name='epub_text'") }
        return saved
    }

    private fun LocalLibrary.text(key: ChapterKey) = downloaded(key)!!.map { (it.content as PageContent.Text).text }

    private fun LocalLibrary.checkpoint(chapter: ChapterKey, page: Int) {
        val pages = checkNotNull(downloaded(chapter))
        val projection = ReadingProjection.create(chapter, pages, pages.mapIndexed(::ProjectedPage))
        val session = checkNotNull(registerReadingSession(checkNotNull(readObserved(chapter).observation), checkNotNull(projection.document)) {})
        assertTrue(commitReadingCheckpoint(CheckpointCommand(session, 1, checkNotNull(projection.capture(page)))) {} is CheckpointCommit.Committed)
    }

    @Test fun plainEpubGetsFormattingOnceWithoutMovingItsPlace() {
        val path = epub("<p>First.</p><p>Keep <strong>this</strong> place.</p><p>Third.</p>")
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val saved = earlier(library, path)
            val chapter = ChapterKey(saved.key, saved.chapters.first().url)
            library.extensionWrite {
                it.execute("INSERT OR REPLACE INTO settings(name,value) VALUES('epub_text','reading-core-0.8')")
            }
            library.position(chapter, 1, 0)
            library.flush()
            library.checkpoint(chapter, 1)
            val position = library.book(saved.key)!!.position
            val before = checkNotNull(library.readReadingCheckpoint(chapter))
            assertEquals(1, library.rewrapEpubBooks())
            assertEquals("Keep <strong>this</strong> place.", (library.downloaded(chapter)!![1].content as PageContent.Text).html)
            assertEquals(position, library.book(saved.key)!!.position)
            assertEquals(before.position, library.readReadingCheckpoint(chapter)?.position)
            assertEquals(0, library.rewrapEpubBooks())
        }
    }

    @Test fun aBookImportedEarlierIsPutRightOnceWithItsPlaceAndMarks() {
        val path = epub(*chapters)
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            val book = earlier(library, path)
            val (one, two) = book.chapters.map { ChapterKey(book.key, it.url) }
            assertEquals("Second paragraph,\nwhere reading\nstopped.", library.text(one)[1])
            library.position(one, 1, 0, portable = PortableChapterProgress(0.5, 2, 0))
            library.flush()
            library.checkpoint(one, 1)
            library.markChapters(listOf(two), true, 50L)
            val before = library.book(book.key)!!

            assertEquals(1, library.rewrapEpubBooks())
            assertEquals(listOf("First paragraph of one.", "Second paragraph, where reading stopped.", "Third."), library.text(one))
            assertEquals(listOf("Another chapter."), library.text(two))
            val after = library.book(book.key)!!
            assertEquals(before.chapters, after.chapters)
            assertEquals(before.readChapters, after.readChapters)
            assertEquals(before.firstReadAt, after.firstReadAt)
            assertEquals(before.position, after.position)
            assertEquals(before.portableProgress, after.portableProgress)
            assertEquals(before.downloaded, after.downloaded)
            // The place is the same paragraph of the new text.
            val pages = library.downloaded(one)!!
            val projection = ReadingProjection.create(one, pages, pages.mapIndexed(::ProjectedPage))
            assertEquals(projection.capture(1), library.readReadingCheckpoint(one))
        }
        LocalLibrary(dir).use { assertEquals("only once", 0, it.rewrapEpubBooks()) }
    }

    @Test fun theBookOpenInTheReaderWaitsForTheNextStart() {
        val path = epub(*chapters)
        val dir = temp.newFolder().toPath()
        val key = LocalLibrary(dir).use { library ->
            val book = earlier(library, path)
            assertEquals(0, library.rewrapEpubBooks { book.key })
            assertTrue('\n' in library.text(ChapterKey(book.key, book.chapters[0].url))[0])
            book.key
        }
        LocalLibrary(dir).use { library ->
            assertEquals(1, library.rewrapEpubBooks())
            assertEquals("First paragraph of one.", library.text(ChapterKey(key, library.book(key)!!.chapters[0].url))[0])
        }
    }

    @Test fun aFileThatCouldNotBeReadIsTriedAgainAndADamagedOneIsNot() {
        val path = epub(*chapters)
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            earlier(library, path)
            val logged = ArrayList<String>()
            assertEquals(0, library.rewrapEpubBooks(logged::add, parse = { throw IOException("secret") }))
            assertEquals(listOf("IOException"), logged)
            assertEquals("tried again", 1, library.rewrapEpubBooks())
        }
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            earlier(library, path)
            val logged = ArrayList<String>()
            assertEquals(0, library.rewrapEpubBooks(logged::add, parse = { throw IllegalArgumentException("secret") }))
            assertEquals(listOf("IllegalArgumentException"), logged)
            assertEquals("not again", 0, library.rewrapEpubBooks())
        }
    }

    @Test fun bookUpgradeUpdatesChaptersInPlaceAndCapsAtThreeAttempts() {
        val path = epub(*chapters)
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            earlier(library, path)
            val logged = ArrayList<String>()
            // Three consecutive transient failures stop retrying on the 4th start (3-attempt cap).
            repeat(3) {
                assertEquals(0, library.rewrapEpubBooks(logged::add, parse = { throw IOException("transient") }))
            }
            assertEquals(3, logged.size)
            assertEquals("4th start does not retry a book that failed 3 times", 0, library.rewrapEpubBooks())
        }
    }

    @Test fun importingTheFileAgainPutsItRightToo() {
        val path = epub(*chapters)
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val book = earlier(library, path)
            val one = ChapterKey(book.key, book.chapters[0].url)
            library.checkpoint(one, 1)
            library.importLocalBook(parseLocalBook(path), 2L)
            assertEquals("Second paragraph, where reading stopped.", library.text(one)[1])
            assertNotNull(library.readReadingCheckpoint(one))
        }
    }
}
