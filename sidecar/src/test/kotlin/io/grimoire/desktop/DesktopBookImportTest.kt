package io.grimoire.desktop

import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile

class DesktopBookImportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun txtImportsChaptersOfflineAndKeepsOneIdentityOnReimport() {
        val dir = temp.newFolder().toPath()
        val path = dir.resolve("Local story.txt")
        Files.writeString(path, "Chapter 1\n\nThe lantern flickered.\n\nChapter 2\n\nThe courtyard opened.")
        val parsed = parseLocalBook(path)
        val book = LocalLibrary(dir.resolve("library")).use { library ->
            val imported = library.importLocalBook(parsed, 100L)
            assertEquals(imported.key, library.importLocalBook(parsed, 200L).key)
            assertEquals(1, library.saved().size)
            assertEquals(setOf(imported.chapters[0].url, imported.chapters[1].url), imported.downloaded)
            assertEquals(listOf("Chapter 1", "Chapter 2"), imported.chapters.map { it.name })
            imported
        }
        LocalLibrary(dir.resolve("library")).use { library ->
            val key = ChapterKey(book.key, book.chapters.first().url)
            assertEquals("The lantern flickered.", (library.downloaded(key)!!.single().content as PageContent.Text).text)
            assertTrue(runCatching { library.deleteDownload(key) }.isFailure)
        }
    }

    @Test
    fun epubUsesSpineOrderAndKeepsImagesInsideTheFile() {
        val path = temp.newFile("Local story.epub").toPath()
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>""")
            entry("OPS/book.opf", """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <metadata><dc:title>Through the Gate</dc:title><dc:creator>Jules Reader</dc:creator></metadata>
                  <manifest><item id="two" href="ch/second.xhtml"/><item id="one" href="first.xhtml"/>
                  <item id="art" href="images/cat.png" properties="cover-image"/></manifest>
                  <spine><itemref idref="one"/><itemref idref="two"/></spine>
                </package>
            """.trimIndent())
            entry("OPS/first.xhtml", "<h1>First</h1><p>The book opened.</p>")
            entry("OPS/ch/second.xhtml", """<h1>Second</h1><p>A cat appeared.</p>
                <img src="../images/cat.png"/><img src="https://example.test/private.png"/>""")
            entry("OPS/images/cat.png", "fixture")
        }
        val book = parseLocalBook(path)
        assertEquals("Through the Gate", book.novel.title)
        assertEquals("Jules Reader", book.novel.author)
        assertEquals(listOf("First", "Second"), book.chapters.map { it.title })
        assertEquals(book.novel.thumbnailUrl, book.chapters.last().content.filterIsInstance<PageContent.Image>().single().url)
        assertTrue(book.novel.thumbnailUrl!!.startsWith("data:image/png;base64,"))
        val exported = path.resolveSibling("Exported.epub")
        LocalLibrary(path.resolveSibling("library")).use { library ->
            val saved = library.importLocalBook(book, 100L)
            assertEquals(2, writeEpub(exported, saved, readPages = { chapter ->
                checkNotNull(library.downloaded(ChapterKey(saved.key, chapter)))
            }))
        }
        ZipFile(exported.toFile()).use { zip ->
            assertEquals("mimetype", zip.entries().nextElement().name)
            assertEquals(ZipEntry.STORED, zip.getEntry("mimetype").method)
        }
        val importedAgain = parseLocalBook(exported)
        assertEquals(book.novel.title, importedAgain.novel.title)
        assertEquals(book.novel.author, importedAgain.novel.author)
        assertEquals(book.novel.thumbnailUrl, importedAgain.novel.thumbnailUrl)
        assertEquals(listOf("First", "Second"), importedAgain.chapters.map { it.title })
        assertEquals(book.chapters.map { it.content }, importedAgain.chapters.map { it.content })
    }
}
