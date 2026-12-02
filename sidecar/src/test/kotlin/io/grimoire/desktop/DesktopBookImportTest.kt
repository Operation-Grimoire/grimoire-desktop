package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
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
            val downloaded = library.downloaded(key)
            assertEquals("The lantern flickered.", (downloaded!!.single().content as PageContent.Text).text)
            val failure = assertThrows(IllegalStateException::class.java) { library.deleteDownload(key) }
            assertEquals("Imported book chapters must stay available offline", failure.message)
            assertEquals(downloaded, library.downloaded(key))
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
            entry("OPS/first.xhtml", """<h1>First</h1><p>The book opened.</p>
                <ul><li>Outer <em>text</em><ul><li>Inside</li></ul>Last</li></ul>""")
            entry("OPS/ch/second.xhtml", """<h1>Second</h1><p>A cat appeared.</p>
                <img src="../images/cat.png"/><img src="https://example.test/private.png"/>""")
            entry("OPS/images/cat.png", "fixture")
        }
        val book = parseLocalBook(path)
        assertEquals("Through the Gate", book.novel.title)
        assertEquals("Jules Reader", book.novel.author)
        assertEquals(listOf("First", "Second"), book.chapters.map { it.title })
        assertEquals(listOf("The book opened.", "Outer text", "Inside", "Last"),
            book.chapters.first().content.filterIsInstance<PageContent.Text>().map { it.text })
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

    @Test
    fun epubExportIncludesCachedWebIllustration() {
        val dir = temp.newFolder().toPath()
        val sample = dir.resolve("Book.txt")
        Files.writeString(sample, "A paragraph")
        val imported = parseLocalBook(sample)
        val chapter = imported.chapterList().single()
        val book = SavedBook(NovelKey(55, imported.novel.url), imported.novel, listOf(chapter), downloaded = setOf(chapter.url))
        val imageUrl = "https://example.test/illustration.png"
        val bytes = byteArrayOf(1, 2, 3, 4)
        val file = dir.resolve("Web book.epub")
        writeEpub(file, book, readPages = {
            listOf(NovelPage(0, PageContent.Text("A paragraph")), NovelPage(1, PageContent.Image(imageUrl)))
        }, cachedImage = { url -> if (url == imageUrl) EpubImage(bytes, "image/png") else null })
        ZipFile(file.toFile()).use { zip ->
            val image = zip.getEntry("OEBPS/images/image0.png")
            assertArrayEquals(bytes, zip.getInputStream(image).use { it.readBytes() })
            val html = zip.getInputStream(zip.getEntry("OEBPS/c1.xhtml")).use { it.readBytes().toString(Charsets.UTF_8) }
            assertTrue(html.contains("""src="images/image0.png""""))
        }
    }

    @Test
    fun oversizedUncompressedEpubChapterIsRejected() {
        val file = temp.newFile("Big.epub").toPath()
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", """<package><manifest><item id="c" href="c.xhtml"/></manifest><spine><itemref idref="c"/></spine></package>""")
            zip.putNextEntry(ZipEntry("c.xhtml"))
            val chunk = ByteArray(1024 * 1024) { 'x'.code.toByte() }
            repeat(33) { zip.write(chunk) }
            zip.closeEntry()
        }
        assertTrue(Files.size(file) < 1024 * 1024)
        val failure = assertThrows(IllegalArgumentException::class.java) { parseLocalBook(file) }
        assertEquals("Unpacked book content exceeds 32 MB", failure.message)
    }
}
