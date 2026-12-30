package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile
import javax.imageio.ImageIO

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
            library.favorite(imported.key, false)
            assertTrue(library.saved().isEmpty())
            val reimported = library.importLocalBook(parsed, 200L)
            assertEquals(imported.key, reimported.key)
            assertEquals(1, library.saved().size)
            assertEquals(imported.chapters.map { it.url }.toSet(), reimported.downloaded)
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
    fun epubUsesSpineOrderAndKeepsImagesInsideTheFile() = runBlocking {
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
                  <item id="three" href="illustration.xhtml"/>
                  <item id="art" href="images/cat.png" properties="cover-image"/></manifest>
                  <spine><itemref idref="one"/><itemref idref="two"/><itemref idref="three"/></spine>
                </package>
            """.trimIndent())
            entry("OPS/first.xhtml", """<h1>First</h1><p>The <strong>book</strong> opened.</p>
                <ul><li>Outer <em>text</em><ul><li>Inside</li></ul>Last</li></ul>""")
            entry("OPS/ch/second.xhtml", """<h1>Second</h1><p>A cat appeared.</p>
                <img src="../images/cat.png"/><img src="https://example.test/private.png"/>""")
            entry("OPS/illustration.xhtml", """<h1>Illustration</h1><img src="images/cat.png"/>""")
            zip.entry("OPS/images/cat.png", png(2, 2))
        }
        val book = parseLocalBook(path)
        assertEquals("Through the Gate", book.novel.title)
        assertEquals("Jules Reader", book.novel.author)
        assertEquals(listOf("First", "Second", "Illustration"), book.chapters.map { it.title })
        assertEquals(listOf("The book opened.", "Outer text", "Inside", "Last"),
            book.chapters.first().content.filterIsInstance<PageContent.Text>().map { it.text })
        val source = parseSourceEpub(path, "/story", "Story").second
        for (chapters in listOf(book.chapters, source)) {
            val opening = chapters.first().content.first() as PageContent.Text
            assertTrue(opening.html.orEmpty().contains("<strong>book</strong>"))
            assertEquals(1, chapters[1].content.filterIsInstance<PageContent.Image>().size)
            assertFalse(chapters[1].content.toString().contains("private.png"))
        }
        assertEquals(book.novel.thumbnailUrl, book.chapters.last().content.filterIsInstance<PageContent.Image>().single().url)
        assertTrue(book.novel.thumbnailUrl!!.startsWith("data:image/png;base64,"))
        val exported = path.resolveSibling("Exported.epub")
        LocalLibrary(path.resolveSibling("library")).use { library ->
            val saved = library.importLocalBook(book, 100L)
            val first = checkNotNull(library.downloaded(ChapterKey(saved.key, saved.chapters.first().url)))
            assertTrue((first.first().content as PageContent.Text).html.orEmpty().contains("<strong>book</strong>"))
            assertEquals(3, writeEpub(exported, saved, readPages = { chapter ->
                checkNotNull(library.downloaded(ChapterKey(saved.key, chapter)))
            }))
            val model = desktopReaderModel(library, "test", AtomicBoolean(false))
            try {
                model.openSaved(saved)
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                model.read(saved.chapters.last())
                val reader = withTimeout(5_000) { model.state.first { !it.busy } }
                assertEquals(reader.error, View.READER, reader.view)
                assertEquals(book.chapters.last().content, reader.pages.map { it.content })
            } finally {
                model.close()
            }
        }
        ZipFile(exported.toFile()).use { zip ->
            assertEquals("mimetype", zip.entries().nextElement().name)
            assertEquals(ZipEntry.STORED, zip.getEntry("mimetype").method)
        }
        val importedAgain = parseLocalBook(exported)
        assertEquals(book.novel.title, importedAgain.novel.title)
        assertEquals(book.novel.author, importedAgain.novel.author)
        assertEquals(book.novel.thumbnailUrl, importedAgain.novel.thumbnailUrl)
        assertEquals(listOf("First", "Second", "Illustration"), importedAgain.chapters.map { it.title })
        assertEquals(book.chapters.map { it.content }, importedAgain.chapters.map { it.content })
    }

    @Test
    fun exportedFormattingIsBoundToThePageTextAndHasNoPublisherAttributes() {
        val page = PageContent.Text("A & B", """<em onclick="test()">A &amp; B</em><script>ignore()</script>
            <img src="https://example.org/image"/>""")
        assertEquals("<div><em>A &amp; B</em></div>", page.epubMarkup())
        assertEquals("<p>Different</p>", page.copy(text = "Different").epubMarkup())
        for (tag in listOf("em", "h2", "strong")) {
            val fragment = "<$tag><br/>Title</$tag>"
            assertEquals("<div>$fragment</div>", PageContent.Text("Title", fragment).epubMarkup())
        }
    }

    @Test
    fun epubDetectsUtf16InContainerPackageNavigationAndChapter() {
        val path = temp.newFile("Unicode.epub").toPath()
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun utf16(name: String, markup: String) = zip.entry(name,
                ("<?xml version=\"1.0\" encoding=\"UTF-16\"?>\n" + markup).toByteArray(Charsets.UTF_16))
            utf16("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            utf16("book.opf", """
                <package><metadata><title>À l’aube</title></metadata>
                <manifest><item id="nav" href="nav.xhtml" properties="nav"/><item id="c" href="chapter.xhtml"/></manifest>
                <spine><itemref idref="c"/></spine></package>
            """.trimIndent())
            utf16("nav.xhtml", """<html><body><nav><a href="chapter.xhtml">Départ</a></nav></body></html>""")
            utf16("chapter.xhtml", "<html><body><p>Une étoile.</p></body></html>")
        }
        val book = parseLocalBook(path)
        assertEquals("À l’aube", book.novel.title)
        assertEquals("Départ", book.chapters.single().title)
        assertEquals(listOf(PageContent.Text("Une étoile.")), book.chapters.single().content)
    }

    @Test
    fun epubCoverIsBoundedWithoutDownsamplingChapterIllustration() {
        val file = temp.newFile("Large cover.epub").toPath()
        val original = png(640, 960)
        assertTrue(original.size > 96 * 1024)
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            zip.entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""".toByteArray())
            zip.entry("book.opf", """
                <package><manifest><item id="c" href="c.xhtml"/>
                <item id="art" href="cover.png" properties="cover-image"/></manifest><spine><itemref idref="c"/></spine></package>
            """.trimIndent().toByteArray())
            zip.entry("c.xhtml", """<img src="cover.png"/>""".toByteArray())
            zip.entry("cover.png", original)
        }
        val book = parseLocalBook(file)
        val cover = checkNotNull(book.novel.thumbnailUrl)
        assertTrue(cover.startsWith("data:image/jpeg;base64,"))
        val thumbnailBytes = Base64.getDecoder().decode(cover.substringAfter(','))
        assertTrue(thumbnailBytes.size <= 96 * 1024)
        val thumbnail = ImageIO.read(thumbnailBytes.inputStream())
        assertTrue(thumbnail.width <= 256 && thumbnail.height <= 384)
        val art = book.chapters.single().content.single() as PageContent.Image
        assertArrayEquals(original, Base64.getDecoder().decode(art.url.substringAfter(',')))
    }

    @Test
    fun reusedIllustrationIsChargedForEveryReferenceInBothParsers() {
        val file = temp.newFile("Repeated art.epub").toPath()
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            zip.entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""".toByteArray())
            zip.entry("book.opf", """
                <package><manifest><item id="one" href="one.xhtml"/><item id="two" href="two.xhtml"/></manifest>
                <spine><itemref idref="one"/><itemref idref="two"/></spine></package>
            """.trimIndent().toByteArray())
            val chapter = """<p>Text</p><img src="art.png"/>""".toByteArray()
            zip.entry("one.xhtml", chapter)
            zip.entry("two.xhtml", chapter)
            zip.entry("art.png", png(300, 300))
        }
        val imported = parseLocalBook(file)
        val source = parseSourceEpub(file, "/book", "Art").second
        for (chapters in listOf(imported.chapters, source)) {
            val images = chapters.flatMap { it.content }.filterIsInstance<PageContent.Image>()
            assertEquals(2, images.size)
            assertSame(images[0].url, images[1].url)
        }
        // Every reference stores a copy of the picture: room for one of them is not room for two.
        val one = (imported.chapters.flatMap { it.content }.filterIsInstance<PageContent.Image>().first().url).length
        val limits = EpubUnpackLimits(inlineImages = one + one / 2)
        for (parse in listOf<() -> Unit>({ parseLocalBook(file, limits = limits) }, { parseSourceEpub(file, "/book", "Art", limits = limits) })) {
            val failure = assertThrows(IllegalArgumentException::class.java) { parse() }
            assertEquals("EPUB illustrations exceed 32 MB", failure.message)
        }
        parseLocalBook(file, limits = EpubUnpackLimits(inlineImages = 2 * one))
    }

    private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun png(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val random = Random(8L)
        repeat(height) { y -> repeat(width) { x -> image.setRGB(x, y, random.nextInt()) } }
        return ByteArrayOutputStream().also { check(ImageIO.write(image, "png", it)) }.toByteArray()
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
            repeat(17) { zip.write(chunk) }
            zip.closeEntry()
        }
        assertTrue(Files.size(file) < 1024 * 1024)
        val failure = assertThrows(IllegalArgumentException::class.java) { parseLocalBook(file) }
        assertEquals("EPUB document exceeds 16 MB", failure.message)
    }

    private fun txtParagraphs(text: String): List<Pair<String, List<String>>> {
        val path = temp.newFolder().toPath().resolve("My story.txt")
        Files.writeString(path, text)
        return parseLocalBook(path).chapters.map { it.title to it.content.map { page -> (page as PageContent.Text).text } }
    }

    @Test
    fun txtLinesAreParagraphsWhenNoBlankLineSeparatesThem() {
        val expected = listOf(
            "Chapter 1" to listOf("The lantern flickered.", "Nobody spoke."),
            "Chapter 2" to listOf("The courtyard opened.", "Rain fell."),
        )
        assertEquals(expected, txtParagraphs("Chapter 1\nThe lantern flickered.\nNobody spoke.\nChapter 2\nThe courtyard opened.\nRain fell.\n"))
        // Blank lines only around the headings, Windows line ends and a byte-order mark.
        assertEquals(expected, txtParagraphs(
            "\uFEFFChapter 1\r\n\r\nThe lantern flickered.\r\nNobody spoke.\r\n\r\nChapter 2\r\n\r\nThe courtyard opened.\r\nRain fell.\r\n"))
        assertEquals(listOf("My story" to listOf("One.", "Two.")), txtParagraphs("One.\nTwo."))
    }

    @Test
    fun txtKeepsLineBreaksInsideParagraphsThatBlankLinesSeparate() {
        assertEquals(
            listOf("Chapter 1" to listOf("The lantern\nflickered.", "Nobody spoke."), "Chapter 2" to listOf("One hard-wrapped\nparagraph.")),
            txtParagraphs("Chapter 1\n\nThe lantern\nflickered.\n\nNobody spoke.\n\nChapter 2\n\nOne hard-wrapped\nparagraph.\n"),
        )
    }

    @Test
    fun aSceneBreakOrATitlePageDoesNotMergeTheLinesOfTheOtherChapters() {
        val book = txtParagraphs("My story\n\nby Someone\n\nChapter 1\nOne.\nTwo.\n\nThree.\nChapter 2\nFour.\nFive.\nChapter 3\nSix.\nSeven.\n")
        assertEquals(listOf(
            // Text before the first heading is named after the file, as on Android.
            "My story" to listOf("My story", "by Someone"),
            "Chapter 1" to listOf("One.", "Two.", "Three."),
            "Chapter 2" to listOf("Four.", "Five."),
            "Chapter 3" to listOf("Six.", "Seven."),
        ), book)
    }

    private fun epub(name: String, metadata: String) = temp.newFolder().toPath().resolve(name).also { path ->
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            zip.entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""".toByteArray())
            zip.entry("book.opf", """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Gate</dc:title>$metadata</metadata>
                <manifest><item id="c" href="c.xhtml"/></manifest><spine><itemref idref="c"/></spine></package>""".toByteArray())
            zip.entry("c.xhtml", "<p>Text</p>".toByteArray())
        }
    }

    @Test
    fun epubDescriptionBecomesThePlainTextSynopsis() {
        fun description(markup: String) = parseLocalBook(epub("Gate.epub", "<dc:description>$markup</dc:description>")).novel.description
        assertEquals("A door opens & a cat walks in.", description("\n   A door   opens &amp; a\n   cat walks in.  "))
        assertEquals("First.\n\nSecond.", description("First.\n\n   Second."))
        val html = "<div><p>A <b>door</b>&nbsp;opens.<br/>It creaks &amp;amp; groans.</p>\n<p>The end<br><br>Or not.</p><script>x()</script></div>"
        val plain = "A door opens.\nIt creaks & groans.\n\nThe end\n\nOr not."
        assertEquals("escaped HTML", plain, description(html.replace("&nbsp;", "&#160;").replace("&amp;amp;", "&amp;").replace("&", "&amp;").replace("<", "&lt;")))
        assertEquals("CDATA", plain, description("<![CDATA[${html.replace("&amp;amp;", "&amp;")}]]>"))
        assertEquals("elements", "A door opens.\n\nThe end.", description("<p>A <b>door</b> opens.</p><p>The end.</p>"))
        assertEquals("The skill <Appraisal> shows Rank <S> & x <y z.", description("The skill &lt;Appraisal&gt; shows Rank &lt;S&gt; &amp; x &lt;y z."))
        assertEquals("One <Status> window.\n\nTwo.",
            description("&lt;DIV class=\"a\"&gt;One &lt;Status&gt; &lt;a href='https://example.test'&gt;window&lt;/a&gt;.&lt;/DIV&gt;&lt;p&gt;Two.&lt;/p&gt;"))
        assertNull(description("&lt;p&gt; &lt;/p&gt;"))
        assertNull(parseLocalBook(epub("Plain.epub", "")).novel.description)
    }

    @Test
    fun importingAgainFillsInAMissingSynopsisOnly() {
        val parsed = parseLocalBook(epub("Gate.epub", "<dc:description>A door opens.</dc:description>"))
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            // As a version that did not read descriptions stored it.
            val old = library.importLocalBook(ImportedBook(parsed.novel.copy(description = null), parsed.chapters, parsed.format, parsed.sha256,
                parsed.original, parsed.numbering), 1L)
            assertNull(old.novel.description)
            val again = library.importLocalBook(parsed, 2L)
            assertEquals(old.copy(novel = old.novel.copy(description = "A door opens.")), again)

            // A removed book comes back with it too, and one it has already stays.
            fun reimported(description: String?): SavedBook {
                library.extensionWrite { db -> db.putBook(again.copy(favorite = false, novel = again.novel.copy(description = description))) }
                return library.importLocalBook(parsed, 3L)
            }
            assertEquals(true to "A door opens.", reimported(null).let { it.favorite to it.novel.description })
            assertEquals(true to "Another synopsis", reimported("Another synopsis").let { it.favorite to it.novel.description })
        }
    }

    @Test
    fun aDamagedEpubSaysSoInPlainWords() {
        val good = Files.readAllBytes(epub("Gate.epub", ""))
        val notAnEpub = ByteArrayOutputStream().also { bytes -> ZipOutputStream(bytes).use { it.entry("notes.txt", "Hi".toByteArray()) } }.toByteArray()
        val noPackage = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { it.entry("META-INF/container.xml", "<container><rootfiles><rootfile/></rootfiles></container>".toByteArray()) }
        }.toByteArray()
        val damaged = mapOf(
            "no package document" to noPackage,
            "text" to "This is not an archive".toByteArray(),
            "cut short" to good.copyOf(good.size / 2),
            "broken inside" to good.copyOf().also { it.fill(0x7F, 60, 110) },
            "another archive" to notAnEpub,
        )
        for ((case, bytes) in damaged) {
            val path = temp.newFolder().toPath().resolve("Broken.epub")
            Files.write(path, bytes)
            val failure = assertThrows(case, IllegalArgumentException::class.java) { parseLocalBook(path) }
            assertEquals(case, "This EPUB file is damaged or not a valid archive", failure.message)
        }
        // What the import shows is that message.
        runBlocking {
            val path = temp.newFolder().toPath().resolve("Broken.epub")
            Files.write(path, damaged.getValue("text"))
            LocalLibrary(temp.newFolder().toPath()).use { library ->
                val model = desktopReaderModel(library, "test", AtomicBoolean(false))
                try {
                    model.prepareBookImport(path)
                    val state = withTimeout(5_000) { model.state.first { !it.busy } }
                    assertEquals("This EPUB file is damaged or not a valid archive", state.error)
                    assertNull(state.bookImportPreview)
                } finally {
                    model.close()
                }
            }
        }
    }

    @Test
    fun theImportPreviewSaysWhenTheFileIsInTheLibrary() = runBlocking {
        val path = epub("Gate.epub", "")
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "test", AtomicBoolean(false))
            suspend fun preview(): JSONObject {
                model.prepareBookImport(path)
                return withTimeout(5_000) { model.state.first { !it.busy } }.toJson { false }.getJSONObject("bookImportPreview")
            }
            try {
                assertFalse(preview().getBoolean("inLibrary"))
                model.confirmBookImport()
                val book = withTimeout(5_000) { model.state.first { !it.busy } }.book!!
                assertTrue(preview().getBoolean("inLibrary"))
                library.favorite(book.key, false)
                assertFalse("a removed book is added again", preview().getBoolean("inLibrary"))
            } finally {
                model.close()
            }
        }
    }
}
