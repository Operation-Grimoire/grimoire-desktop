package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.downloadDigest
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionInput
import io.grimoire.reading.state.ReadingStateFacade
import io.grimoire.reading.sync.SyncIds
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ImportedBookIdentityTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sha256(path: Path) =
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).joinToString("") { "%02x".format(it) }

    private fun epub(name: String, files: Map<String, String>): Path {
        val path = temp.root.toPath().resolve(name)
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            files.forEach { (entry, body) ->
                zip.putNextEntry(ZipEntry(entry))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return path
    }

    /** EPUB 3: a nav document whose table of contents points into each chapter, once with a fragment. */
    private fun navEpub(title: String = "Nav Book") = epub("$title.epub", mapOf(
        "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""",
        "OEBPS/content.opf" to """
            <package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>$title</dc:title></metadata>
              <manifest><item id="nav" href="nav.xhtml" properties="nav"/><item id="a" href="text/one.xhtml"/>
              <item id="b" href="text/two%20words.xhtml"/><item id="c" href="text/untitled.xhtml"/></manifest>
              <spine><itemref idref="a"/><itemref idref="b"/><itemref idref="a"/><itemref idref="c"/></spine>
            </package>""".trimIndent(),
        "OEBPS/nav.xhtml" to """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>
            <nav epub:type="landmarks"><a href="text/two%20words.xhtml#elsewhere">Landmark</a></nav>
            <nav epub:type="toc"><ol><li><a href="text/one.xhtml">Opening</a></li>
            <li><a href="text/two%20words.xhtml#start">Second Part</a></li>
            <li><a href="text/two%20words.xhtml#later">Second, later</a></li></ol></nav></body></html>""",
        "OEBPS/text/one.xhtml" to "<p>First page.</p>",
        "OEBPS/text/two words.xhtml" to "<p id=\"start\">Second page.</p>",
        "OEBPS/text/untitled.xhtml" to "<h2>Afterword</h2><p>Third page.</p>",
    ))

    @Test
    fun epubKeysFollowTheCloudSpecAndTheOriginalIsKept() {
        val path = navEpub()
        val hash = sha256(path)
        val book = parseLocalBook(path)
        val url = "epub:sha256:$hash"
        assertEquals(url, book.novel.url)
        assertEquals(listOf("Opening", "Second Part", "Afterword"), book.chapters.map { it.title })
        // TOC href from the archive root, percent-encoded, with the entry's fragment; the spine path otherwise.
        assertEquals(
            listOf("$url/OEBPS/text/one.xhtml", "$url/OEBPS/text/two%20words.xhtml#start", "$url/OEBPS/text/untitled.xhtml"),
            book.chapterList().map { it.url },
        )
        LocalLibrary(temp.root.toPath().resolve("library")).use { library ->
            val saved = library.importLocalBook(book, 1L)
            assertEquals(NovelKey(ANDROID_LOCAL_SOURCE_ID, url), saved.key)
            val kept = checkNotNull(library.importedOriginal(saved.key))
            assertEquals(temp.root.toPath().resolve("library/books/$hash.epub"), kept)
            assertArrayEquals(Files.readAllBytes(path), Files.readAllBytes(kept))
            // A second import of the same file reuses the copy.
            library.importLocalBook(parseLocalBook(path), 2L)
            assertEquals(1, Files.list(kept.parent).use { it.count() })
        }
    }

    /** The vectors of reading-core, in the form this app stores the same book and chapters. */
    @Test
    fun syncIdsOfAnEpubAreTheSharedVectors() {
        val hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val novel = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:$hash")
        assertEquals("nvl_gzyozwdbposdtd37cx6mhn3hth", ImportedBookIdentity.syncNovelId(novel))
        for ((href, stored, id) in listOf(
            Triple("Text/ch01.xhtml", "OEBPS/Text/ch01.xhtml", "chp_ibtsis5awhpasygpy46soypboz"),
            Triple("../Text/ch 01.xhtml#sec1", "Text/ch%2001.xhtml#sec1", "chp_s7irgbatuitvr4udlq2y4jqsxz"),
            Triple("Text/第1章.xhtml#", "OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml", "chp_njzj22g26gubqpcbanf6yxc3fr"),
            Triple("Text/第1章.xhtml#節 1", "OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml#%E7%AF%80%201", "chp_xu3xie7ip5thz4hpljmwcbbver"),
        )) {
            assertEquals(stored, SyncIds.normalizeEpubChapterHref("OEBPS/content.opf", href))
            assertEquals(id, ImportedBookIdentity.syncChapterId(ChapterKey(novel, "${novel.url}/$stored")))
            // A store of schema 10 or 11 reaches the same id.
            val old = ImportedBookIdentity.decoded(novel.url, "${novel.url}/$stored")
            assertEquals("${novel.url}/$stored", ImportedBookIdentity.encoded(novel.url, old))
        }
        // No id for what has none on another device: an EPUB chapter's number, a chapter of another book, a source's novel.
        assertNull(ImportedBookIdentity.syncChapterId(ChapterKey(novel, "${novel.url}/1")))
        assertNull(ImportedBookIdentity.syncChapterId(ChapterKey(novel, "epub:sha256:other/a.xhtml")))
        assertNull(ImportedBookIdentity.syncNovelId(NovelKey(7L, novel.url)))
        // A TXT file is keyed the same way (reading-core 0.6.0's LocalBooks), and its chapters are their numbers.
        val text = NovelKey(ANDROID_LOCAL_SOURCE_ID, "txt:sha256:$hash")
        val textId = SyncIds.novelId(-1L, text.url)
        assertEquals(textId, ImportedBookIdentity.syncNovelId(text))
        assertEquals(SyncIds.chapterId(textId, "${text.url}/2"), ImportedBookIdentity.syncChapterId(ChapterKey(text, "${text.url}/2")))
        assertNull(ImportedBookIdentity.syncChapterId(ChapterKey(text, "${text.url}/a.xhtml")))
    }

    /** Names that percent-encoding, a Unicode letter, a plus sign or `..` make look like another file. */
    private fun oddEpub() = epub("Odd.epub", mapOf(
        "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""",
        "OEBPS/content.opf" to """
            <package><metadata/><manifest><item id="nav" href="nav/nav.xhtml" properties="nav"/>
            <item id="a" href="Text/第1章.xhtml"/><item id="b" href="../Text/ch%2002.xhtml"/><item id="c" href="Text/100%25+a.xhtml"/>
            <item id="d" href="Text/plain.xhtml"/><item id="e" href="Text/What%3F.xhtml"/></manifest>
            <spine><itemref idref="a"/><itemref idref="b"/><itemref idref="c"/><itemref idref="d"/><itemref idref="e"/></spine></package>""".trimIndent(),
        "OEBPS/nav/nav.xhtml" to """<html xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc">
            <a href="../Text/%E7%AC%AC1%E7%AB%A0.xhtml#節 1">One</a><a href="../../Text/ch 02.xhtml#">Two</a>
            <a href="../Text/100%25+a.xhtml">Three</a><a href="https://example.test/Text/plain.xhtml">Elsewhere</a></nav></body></html>""",
        "OEBPS/Text/第1章.xhtml" to "<p>First page.</p>",
        "Text/ch 02.xhtml" to "<p>Second page.</p>",
        "OEBPS/Text/100%+a.xhtml" to "<p>Third page.</p>",
        "OEBPS/Text/plain.xhtml" to "<p>Fourth page.</p>",
        "OEBPS/Text/What?.xhtml" to "<p>Fifth page.</p>",
    ))

    private val oddChapters = listOf(
        "OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml#%E7%AF%80%201", "Text/ch%2002.xhtml", "OEBPS/Text/100%25%2Ba.xhtml", "OEBPS/Text/plain.xhtml",
        "OEBPS/Text/What%3F.xhtml",
    )

    @Test
    fun aChapterIsNamedByItsCanonicalHrefHoweverTheBookSpellsIt() {
        val book = parseLocalBook(oddEpub())
        assertEquals(oddChapters, book.chapters.map { it.id })
        assertEquals(listOf("One", "Two", "Three"), book.chapters.take(3).map { it.title })
        assertEquals(5, book.chapterList().map { ImportedBookIdentity.syncChapterId(ChapterKey(NovelKey(ANDROID_LOCAL_SOURCE_ID, book.novel.url), it.url)) }
            .filterNotNull().toSet().size)
    }

    /** Schemas 10 and 11 stored the href decoded. Everything kept for a chapter moves to its canonical URL. */
    @Test
    fun anEpubOfSchemaElevenTakesCanonicalChapterUrls() {
        val path = oddEpub()
        val dir = temp.root.toPath().resolve("library")
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:${sha256(path)}")
        val urls = oddChapters.map { "${key.url}/$it" }
        val old = urls.map { ImportedBookIdentity.decoded(key.url, it) }
        assertEquals("${key.url}/OEBPS/Text/第1章.xhtml#節 1", old[0])
        assertEquals("${key.url}/OEBPS/Text/100%+a.xhtml", old[2])
        assertEquals("${key.url}/OEBPS/Text/What?.xhtml", old[4])
        val text = temp.root.toPath().resolve("Plain.txt").also { Files.writeString(it, "Chapter 1\n\nOne.\n\nChapter 2\n\nTwo.") }
        val before = LocalLibrary(dir).use { library ->
            library.importLocalBook(parseLocalBook(text), 1L)
            library.importLocalBook(parseLocalBook(path), 1L)
            runBlocking {
                val facade = ReadingStateFacade(DesktopReadingStateDao(library), backfill = null)
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(key, urls[0]), 10L))?.let { facade.submit(it) }
            }
            library.selectResumeChapter(ChapterKey(key, urls[1]))
            commitCheckpoint(library, ChapterKey(key, urls[2]))
            library.allBooks().associateBy { it.key }
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.autoCommit = false
            db.rekeyBook(key, key) { url -> old[urls.indexOf(url)] }
            db.execute("DROP INDEX sync_changes_row")
            db.execute("PRAGMA user_version=11")
            db.commit()
        }
        LocalLibrary(dir).use { library ->
            assertEquals(before, library.allBooks().associateBy { it.key })
            val book = library.book(key)!!
            assertEquals(urls, book.chapters.map { it.url })
            assertEquals(urls.toSet(), book.downloaded)
            assertEquals(setOf(urls[0]), book.readChapters)
            assertEquals(urls[1], book.resumeChapterUrl)
            assertEquals(ReadStatus.READ, library.readReadingState(ChapterKey(key, urls[0]))!!.status)
            assertNotNull(library.readReadingCheckpoint(ChapterKey(key, urls[2])))
            assertNotNull(library.importedOriginal(key))
            assertEquals(1L, library.extensionRead { db -> db.query("SELECT COUNT(*) FROM sqlite_master WHERE name='sync_changes_row'") { it.getLong(1) }.single() })

            // Importing the file again finds the same chapters, and so does a backup those schemas wrote.
            assertEquals(urls, library.importLocalBook(parseLocalBook(path), 2L).chapters.map { it.url })
            val backup = temp.root.toPath().resolve("decoded.json.gz")
            writeBackup(backup, listOf(book.copy(
                chapters = book.chapters.mapIndexed { i, chapter -> chapter.copy(url = old[i]) },
                readChapters = setOf(old[1], old[2]), resumeChapterUrl = old[2],
            )), emptyList(), emptyList(), "test", 3L)
            library.restoreBackup(readBackup(backup), 4L)
            val restored = library.book(key)!!
            assertEquals(urls, restored.chapters.map { it.url })
            assertEquals(setOf(urls[0], urls[1], urls[2]), restored.readChapters)
        }
        // Opened again: nothing is left to do.
        LocalLibrary(dir).use { library -> assertEquals(urls, library.book(key)!!.chapters.map { it.url }) }
    }

    /** A file whose own name ends in `#` was stored like a chapter with an empty fragment. The two cannot be told apart. */
    @Test
    fun anEpubWhoseChaptersWouldBecomeOneKeepsItsUrls() {
        val path = navEpub()
        val dir = temp.root.toPath().resolve("library")
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:${sha256(path)}")
        val old = listOf("a.xhtml", "a.xhtml#", "two words.xhtml").map { "${key.url}/$it" }
        LocalLibrary(dir).use { library -> library.importLocalBook(parseLocalBook(path), 1L) }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.autoCommit = false
            val urls = parseLocalBook(path).chapterList().map { it.url }
            db.rekeyBook(key, key) { url -> old[urls.indexOf(url)] }
            db.execute("PRAGMA user_version=11")
            db.commit()
        }
        LocalLibrary(dir).use { library ->
            assertEquals(old, library.book(key)!!.chapters.map { it.url })
            for (url in old) assertNotNull(url, library.downloaded(ChapterKey(key, url)))
        }
    }

    @Test
    fun epubTwoReadsItsNcxForTitlesAndTargets() {
        val path = epub("Ncx.epub", mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """
                <package><metadata/><manifest><item id="ncx" href="toc/toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="a" href="a.html"/><item id="b" href="b.html"/></manifest>
                <spine toc="ncx"><itemref idref="a"/><itemref idref="b"/></spine></package>""".trimIndent(),
            "toc/toc.ncx" to """<ncx><navMap>
                <navPoint><navLabel><text>Alpha</text></navLabel><content src="../a.html#top"/>
                  <navPoint><navLabel><text>Alpha inner</text></navLabel><content src="../a.html#inner"/></navPoint></navPoint>
                <navPoint><navLabel><text>Beta</text></navLabel><content src="../b.html"/></navPoint></navMap></ncx>""",
            "a.html" to "<p>A</p>",
            "b.html" to "<p>B</p>",
        ))
        val book = parseLocalBook(path)
        assertEquals(listOf("Alpha", "Beta"), book.chapters.map { it.title })
        assertEquals(listOf("${book.novel.url}/a.html#top", "${book.novel.url}/b.html"), book.chapterList().map { it.url })
    }

    /**
     * An empty table of contents in the nav document leaves the NCX to say the entries, not the
     * landmarks. A document's first entry is its target; its label is the first one with text.
     */
    @Test
    fun anEmptyNavFallsBackToTheNcxAndAnEmptyLabelToTheNext() {
        val path = epub("Fallback.epub", mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """
                <package><metadata/><manifest><item id="nav" href="nav.xhtml" properties="nav"/>
                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="a" href="a.xhtml"/></manifest>
                <spine toc="ncx"><itemref idref="a"/></spine></package>""".trimIndent(),
            "nav.xhtml" to """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                <nav epub:type="landmarks"><a href="a.xhtml#mark">Landmark</a></nav><nav epub:type="toc"></nav></body></html>""",
            "toc.ncx" to """<ncx><navMap>
                <navPoint><navLabel><text></text></navLabel><content src="a.xhtml#top"/></navPoint>
                <navPoint><navLabel><text>Alpha</text></navLabel><content src="a.xhtml#later"/></navPoint></navMap></ncx>""",
            "a.xhtml" to "<p>A</p>",
        ))
        val book = parseLocalBook(path)
        assertEquals(listOf("Alpha"), book.chapters.map { it.title })
        assertEquals(listOf("${book.novel.url}/a.xhtml#top"), book.chapterList().map { it.url })
    }

    /**
     * The other way round from [anUpgradeMatchesContentStoredWithoutItsHeading]: the old title was
     * a landmark's, so the heading stayed in the content. The chapter takes its name from the
     * table of contents.
     */
    @Test
    fun anUpgradeMatchesContentStoredWithItsHeading() {
        val path = epub("Landmark.epub", mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """
                <package><metadata/><manifest><item id="nav" href="nav.xhtml" properties="nav"/><item id="a" href="a.xhtml"/></manifest>
                <spine><itemref idref="a"/></spine></package>""".trimIndent(),
            "nav.xhtml" to """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                <nav epub:type="landmarks"><a href="a.xhtml">Start</a></nav>
                <nav epub:type="toc"><a href="a.xhtml">Part One</a></nav></body></html>""",
            "a.xhtml" to "<h1>Part One</h1><p>A</p>",
        ))
        val book = parseLocalBook(path)
        val dir = temp.root.toPath().resolve("library")
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, book.novel.url)
        LocalLibrary(dir).use { library -> library.importLocalBook(book, 1L) }
        writeVersion9(dir, path, names = mapOf("a.xhtml" to "Start"))
        LocalLibrary(dir).use { library ->
            val chapter = library.importLocalBook(parseLocalBook(path), 2L).chapters.single()
            assertEquals("${key.url}/a.xhtml", chapter.url)
            assertEquals("Part One", chapter.name)
            assertEquals(listOf("Part One", "A"), library.downloaded(ChapterKey(key, chapter.url))!!
                .map { (it.content as io.grimoire.api.model.novel.PageContent.Text).text })
        }
    }

    /** `epub:type` is a list split by any whitespace, and `#id` points into the document that holds the link. */
    @Test
    fun navTokensAndFragmentOnlyLinksAreRead() {
        val path = epub("Tokens.epub", mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """
                <package><metadata/><manifest><item id="nav" href="nav.xhtml" properties="scripted
                nav"/><item id="a" href="a.xhtml"/></manifest>
                <spine><itemref idref="nav"/><itemref idref="a"/></spine></package>""".trimIndent(),
            "nav.xhtml" to """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                <nav epub:type="landmarks"><a href="a.xhtml#x">Landmark</a></nav>
                <nav epub:type="bodymatter${'\t'}toc"><a href="#intro">Introduction</a><a href="a.xhtml">Alpha</a></nav>
                <p id="intro">Intro.</p></body></html>""",
            "a.xhtml" to "<p>A</p>",
        ))
        val book = parseLocalBook(path)
        assertEquals(listOf("Introduction", "Alpha"), book.chapters.map { it.title })
        assertEquals(listOf("${book.novel.url}/nav.xhtml#intro", "${book.novel.url}/a.xhtml"), book.chapterList().map { it.url })
    }

    /** One chapter can take the URL another leaves in the same move. */
    @Test
    fun chaptersCanTradeUrls() {
        LocalLibrary(temp.root.toPath().resolve("library")).use { library ->
            val path = temp.root.toPath().resolve("Plain.txt")
            Files.writeString(path, "Chapter 1\n\nOne.\n\nChapter 2\n\nTwo.")
            val saved = library.importLocalBook(parseLocalBook(path), 1L)
            val (one, two) = saved.chapters.map { it.url }
            runBlocking {
                val facade = ReadingStateFacade(DesktopReadingStateDao(library), backfill = null)
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(saved.key, one), 10L))?.let { facade.submit(it) }
            }
            library.extensionWrite { db -> db.rekeyBook(saved.key, saved.key) { mapOf(one to two, two to one)[it] } }
            val moved = library.book(saved.key)!!
            assertEquals(listOf(two, one), moved.chapters.map { it.url })
            assertEquals(setOf(two), moved.readChapters)
            assertEquals(ReadStatus.READ, library.readReadingState(ChapterKey(saved.key, two))!!.status)
            assertEquals("One.", library.downloaded(ChapterKey(saved.key, two))!!.joinToString { (it.content as io.grimoire.api.model.novel.PageContent.Text).text })
        }
    }

    /** A move that would write over another book, or merge two chapters, fails and changes nothing. */
    @Test
    fun aMoveOntoStoredRowsIsRefused() {
        LocalLibrary(temp.root.toPath().resolve("library")).use { library ->
            val books = listOf("One", "Two").map { name ->
                val path = temp.root.toPath().resolve("$name.txt")
                Files.writeString(path, "Chapter 1\n\n$name.\n\nChapter 2\n\nMore.")
                library.importLocalBook(parseLocalBook(path), 1L)
            }
            assertThrows(IllegalArgumentException::class.java) {
                library.extensionWrite { db -> db.rekeyBook(books[0].key, books[1].key) { it } }
            }
            assertThrows(IllegalArgumentException::class.java) {
                library.extensionWrite { db -> db.rekeyBook(books[0].key, books[0].key) { books[0].chapters[0].url } }
            }
            assertEquals(books, books.map { library.book(it.key) })
        }
    }

    @Test
    fun txtKeepsNumberedChaptersUnderTheNewScheme() {
        val path = temp.root.toPath().resolve("Plain.txt")
        Files.writeString(path, "Chapter 1\n\nOne.\n\nChapter 2\n\nTwo.")
        val book = parseLocalBook(path)
        val url = "txt:sha256:${sha256(path)}"
        assertEquals(url, book.novel.url)
        assertEquals(listOf("$url/1", "$url/2"), book.chapterList().map { it.url })
    }

    /**
     * A store from before schema 10: the EPUB is keyed `epub:<hex>` with numbered chapters, and no
     * original was kept. That parser made a chapter of each spine listing, so navEpub was four
     * chapters, the third a second copy of the first. The migration renames the book with
     * everything attached; importing the same file again keeps the original and gives the
     * chapters their table-of-contents URLs, the two copies becoming one chapter.
     */
    @Test
    fun existingImportsAreRekeyedAndUpgradeWhenTheFileIsImportedAgain() {
        val path = navEpub()
        val hash = sha256(path)
        val dir = temp.root.toPath().resolve("library")
        val current = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:$hash")
        val legacy = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:$hash")
        val tocUrls = LocalLibrary(dir).use { library ->
            val saved = library.importLocalBook(parseLocalBook(path), 1L)
            runBlocking {
                val facade = ReadingStateFacade(DesktopReadingStateDao(library), backfill = null)
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(saved.key, saved.chapters[1].url), 10L))
                    ?.let { facade.submit(it) }
            }
            library.selectResumeChapter(ChapterKey(saved.key, saved.chapters[1].url))
            commitCheckpoint(library, ChapterKey(saved.key, saved.chapters[2].url))
            saved.chapters.map { it.url }
        }
        writeVersion9(dir, path)

        LocalLibrary(dir).use { library ->
            assertNull(library.book(legacy))
            val migrated = library.book(current)!!
            val numbered = (1..4).map { "${current.url}/$it" }
            assertEquals(numbered, migrated.chapters.map { it.url })
            assertEquals(numbered.toSet(), migrated.downloaded)
            assertEquals(setOf(numbered[1]), migrated.readChapters)
            assertEquals(numbered[1], migrated.resumeChapterUrl)
            assertEquals(ReadStatus.READ, library.readReadingState(ChapterKey(current, numbered[1]))!!.status)
            assertEquals(ChapterKey(current, numbered[3]), library.readReadingCheckpoint(ChapterKey(current, numbered[3]))!!.key)
            assertNull(library.importedOriginal(current))

            // Read at its second listing only: the one chapter it becomes is read. The first listing
            // was opened, so it has a state row, but not a read one.
            runBlocking {
                val facade = ReadingStateFacade(DesktopReadingStateDao(library), backfill = null)
                assertNotNull(library.prepareReadingState(ChapterKey(current, numbered[0])) {})
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(current, numbered[2]), 10L))?.let { facade.submit(it) }
            }
            // A reader's position not yet saved when the chapters are renamed follows them.
            library.setHistoryRecording(true) // Upgrades from version 9 default to Incognito.
            library.position(ChapterKey(current, numbered[0]), paragraph = 1, offset = 0)
            // Progress in a listing that does not keep its rows still follows the document.
            val progress = PortableChapterProgress(0.5, 1, 0)
            library.updateBookMetadata(current) { it.copy(portableProgress = mapOf(numbered[0] to progress)) }
            val upgraded = library.importLocalBook(parseLocalBook(path), 2L)
            assertEquals(mapOf(tocUrls[0] to progress), upgraded.portableProgress)
            assertEquals(tocUrls, upgraded.chapters.map { it.url })
            // The new parse's chapters, numbered in its order: not the old entry of whichever listing kept its rows.
            assertEquals(listOf("Opening", "Second Part", "Afterword"), upgraded.chapters.map { it.name })
            assertEquals(listOf(1f, 2f, 3f), upgraded.chapters.map { it.chapterNumber })
            assertEquals(tocUrls.toSet(), upgraded.downloaded)
            assertEquals(setOf(tocUrls[0], tocUrls[1]), upgraded.readChapters)
            assertEquals(tocUrls[1], upgraded.resumeChapterUrl)
            assertEquals(tocUrls[0], upgraded.position?.chapterUrl)
            assertEquals(ReadStatus.READ, library.readReadingState(ChapterKey(current, tocUrls[1]))!!.status)
            assertEquals(ChapterKey(current, tocUrls[2]), library.readReadingCheckpoint(ChapterKey(current, tocUrls[2]))!!.key)
            assertNotNull(library.importedOriginal(current))

            // A backup written before the upgrade names the numbered chapters: they are the same chapters.
            val backup = temp.root.toPath().resolve("numbered.json.gz")
            writeBackup(backup, listOf(migrated.copy(readChapters = setOf(numbered[1], numbered[3]), resumeChapterUrl = numbered[3])),
                emptyList(), emptyList(), "test", 3L)
            library.restoreBackup(readBackup(backup), 4L)
            val restored = library.book(current)!!
            assertEquals(tocUrls, restored.chapters.map { it.url })
            assertEquals(tocUrls.toSet(), restored.readChapters)
        }
    }

    /**
     * The old numbering counted a document once for each time the spine listed it: navEpub's spine
     * is one, two, one, untitled. A backup of that numbering restored onto the book imported now.
     */
    @Test
    fun aNumberedBackupFindsChaptersTheSpineRepeats() {
        val path = navEpub()
        LocalLibrary(temp.root.toPath().resolve("library")).use { library ->
            val saved = library.importLocalBook(parseLocalBook(path), 1L)
            val url = saved.key.url
            val toc = saved.chapters.map { it.url }
            val backup = temp.root.toPath().resolve("numbered.json.gz")
            writeBackup(backup, listOf(saved.copy(
                chapters = (1..4).map { io.grimoire.api.model.novel.Chapter("$url/$it", "Chapter $it", 0L, it.toFloat()) },
                readChapters = setOf("$url/3", "$url/4"),
            )), emptyList(), emptyList(), "test", 1L)
            library.restoreBackup(readBackup(backup), 2L)
            val restored = library.book(saved.key)!!
            assertEquals(toc, restored.chapters.map { it.url })
            assertEquals(setOf(toc[0], toc[2]), restored.readChapters)
        }
    }

    @Test
    fun anUnreadableOriginalDoesNotBlockNumberedMarksForOtherBooks() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val damaged = library.importLocalBook(parseLocalBook(navEpub("Damaged")), 1L)
            val healthy = library.importLocalBook(parseLocalBook(navEpub("Healthy")), 1L)
            val backup = temp.root.toPath().resolve("both.json.gz")
            val numbered = listOf(damaged, healthy).map { book ->
                val url = "${book.key.url}/3"
                book.copy(chapters = listOf(io.grimoire.api.model.novel.Chapter(url, "Third", 0L, 3f)),
                    readChapters = setOf(url))
            }
            writeBackup(backup, numbered, emptyList(), emptyList(), "test", 1L)
            Files.write(checkNotNull(library.importedOriginal(damaged.key)), byteArrayOf(1))
            library.restoreBackup(readBackup(backup), 2L)
            assertTrue(library.book(damaged.key)!!.readChapters.isEmpty())
            assertEquals(setOf(healthy.chapters.first().url), library.book(healthy.key)!!.readChapters)
        }
    }

    /** No listing of a repeated document is read: the one with a reading checkpoint keeps its rows. */
    @Test
    fun aRepeatedDocumentKeepsItsReadingCheckpoint() {
        val path = navEpub()
        val dir = temp.root.toPath().resolve("library")
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:${sha256(path)}")
        LocalLibrary(dir).use { library -> library.importLocalBook(parseLocalBook(path), 1L) }
        writeVersion9(dir, path)
        LocalLibrary(dir).use { library ->
            commitCheckpoint(library, ChapterKey(key, "${key.url}/3"))
            val upgraded = library.importLocalBook(parseLocalBook(path), 2L)
            assertNotNull(library.readReadingCheckpoint(ChapterKey(key, upgraded.chapters[0].url)))
        }
    }

    /**
     * EPUB 2 whose NCX words a heading differently: the old parser, which had no NCX, took the
     * heading as the title and left it out of the content. The stored content is still this file's.
     */
    @Test
    fun anUpgradeMatchesContentStoredWithoutItsHeading() {
        val path = epub("Heading.epub", mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """
                <package><metadata/><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="a" href="a.html"/><item id="b" href="b.html"/></manifest>
                <spine toc="ncx"><itemref idref="a"/><itemref idref="b"/></spine></package>""".trimIndent(),
            "toc.ncx" to """<ncx><navMap>
                <navPoint><navLabel><text>Chapter 1</text></navLabel><content src="a.html"/></navPoint>
                <navPoint><navLabel><text>Chapter 2</text></navLabel><content src="b.html"/></navPoint></navMap></ncx>""",
            "a.html" to "<h1>Chapter 1: Beginnings</h1><p>A</p>",
            "b.html" to "<p>B</p>",
        ))
        val book = parseLocalBook(path)
        val text = { value: String -> io.grimoire.api.model.novel.PageContent.Text(value) }
        assertEquals(listOf(text("Chapter 1: Beginnings").copy(html = "<h1>Chapter 1: Beginnings</h1>"), text("A")),
            book.chapters[0].content)
        assertEquals(listOf(text("A")), book.chapters[0].oldContent)
        assertNull(book.chapters[1].oldContent)

        val dir = temp.root.toPath().resolve("library")
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, book.novel.url)
        LocalLibrary(dir).use { library -> library.importLocalBook(book, 1L) }
        writeVersion9(dir, path, names = mapOf("a.html" to "Chapter 1: Beginnings"))
        LocalLibrary(dir).use { library ->
            commitCheckpoint(library, ChapterKey(key, "${key.url}/1"))
            val upgraded = library.importLocalBook(parseLocalBook(path), 2L)
            assertEquals(book.chapterList().map { it.url }, upgraded.chapters.map { it.url })
            // The heading is not in the stored content, so the chapter still says it.
            assertEquals(listOf("Chapter 1: Beginnings", "Chapter 2"), upgraded.chapters.map { it.name })
            assertEquals(listOf(text("A")), library.downloaded(ChapterKey(key, upgraded.chapters[0].url))!!.map { it.content })
            assertNotNull(library.readReadingCheckpoint(ChapterKey(key, upgraded.chapters[0].url)))
        }
    }

    /** A stored chapter whose content is not the new parse's: the chapters cannot be matched, and stay numbered. */
    @Test
    fun anImportWhoseChaptersDoNotMatchKeepsItsNumbers() {
        val path = navEpub()
        val hash = sha256(path)
        val dir = temp.root.toPath().resolve("library")
        val current = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:$hash")
        val legacy = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:$hash")
        LocalLibrary(dir).use { library -> library.importLocalBook(parseLocalBook(path), 1L) }
        writeVersion9(dir, path) { db -> db.execute("UPDATE contents SET digest='other' WHERE chapter_url=?", "${legacy.url}/2") }
        LocalLibrary(dir).use { library ->
            val numbered = (1..4).map { "${current.url}/$it" }
            assertEquals(numbered, library.importLocalBook(parseLocalBook(path), 2L).chapters.map { it.url })
            assertEquals(numbered, library.book(current)!!.chapters.map { it.url })
        }
    }

    /**
     * Rewrites the library at [dir], which holds [path] imported by this version, the way version 9
     * stored it: keyed `epub:<hex>`, a numbered chapter for each spine listing, no kept original.
     * [names] are the titles that version gave, by chapter id, where they differ.
     */
    private fun writeVersion9(dir: Path, path: Path, names: Map<String, String> = emptyMap(), change: (java.sql.Connection) -> Unit = {}) {
        val parsed = parseLocalBook(path)
        val current = NovelKey(ANDROID_LOCAL_SOURCE_ID, parsed.novel.url)
        val legacy = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:${parsed.sha256}")
        val numbering = parsed.numbering.map { checkNotNull(it) }
        Files.delete(dir.resolve("books/${parsed.sha256}.epub"))
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.autoCommit = false
            // Each chapter takes the first number that named it; a later listing is a copy.
            db.rekeyBook(current, legacy) { url ->
                numbering.indexOf(url.removePrefix("${current.url}/")).takeIf { it >= 0 }?.let { "${legacy.url}/${it + 1}" }
            }
            val book = db.query("SELECT $BOOK_COLUMNS FROM books WHERE source_id=? AND novel_url=?", legacy.sourceId, legacy.url) {
                readBookRow(it, emptyList())
            }.single()
            val chapters = numbering.mapIndexed { index, id ->
                val first = numbering.indexOf(id)
                book.chapters.single { it.url == "${legacy.url}/${first + 1}" }.copy(url = "${legacy.url}/${index + 1}", chapterNumber = index + 1f)
                    .let { chapter -> names[id]?.let { chapter.copy(name = it) } ?: chapter }
            }
            db.putBook(book.copy(chapters = chapters))
            for (chapter in parsed.chapters) {
                val stored = encodeChapterContent(chapter.oldContent?.mapIndexed(::NovelPage) ?: continue)
                db.execute("UPDATE contents SET content=?, digest=? WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    stored.content, downloadDigest(stored), legacy.sourceId, legacy.url, "${legacy.url}/${numbering.indexOf(chapter.id) + 1}")
            }
            numbering.forEachIndexed { index, id ->
                val first = numbering.indexOf(id)
                if (first == index) return@forEachIndexed
                db.execute("CREATE TEMP TABLE copied AS SELECT * FROM contents WHERE source_id=? AND novel_url=? AND chapter_url=?",
                    legacy.sourceId, legacy.url, "${legacy.url}/${first + 1}")
                db.execute("UPDATE copied SET chapter_url=?", "${legacy.url}/${index + 1}")
                db.execute("INSERT INTO contents SELECT * FROM copied")
                db.execute("DROP TABLE copied")
            }
            change(db)
            db.execute("PRAGMA user_version=9")
            db.commit()
        }
    }

    /** EPUB 2 whose divider page is only a heading its NCX names differently: the old parser found it empty. */
    @Test
    fun theOldNumberingJudgesChaptersByTheOldTitles() {
        val path = epub("Divider.epub", mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """
                <package><metadata/><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="d" href="divider.html"/><item id="a" href="a.html"/></manifest>
                <spine toc="ncx"><itemref idref="d"/><itemref idref="a"/><itemref idref="d"/></spine></package>""".trimIndent(),
            "toc.ncx" to """<ncx><navMap>
                <navPoint><navLabel><text>Part 1</text></navLabel><content src="divider.html"/></navPoint>
                <navPoint><navLabel><text>Alpha</text></navLabel><content src="a.html"/></navPoint></navMap></ncx>""",
            "divider.html" to "<h1>Part One</h1>",
            "a.html" to "<p>A</p>",
        ))
        val book = parseLocalBook(path)
        assertEquals(listOf("divider.html", "a.html"), book.chapters.map { it.id })
        assertEquals(listOf("a.html"), book.numbering)
        // navEpub: one, two, one again, untitled.
        val nav = parseLocalBook(navEpub())
        assertEquals(nav.chapters.map { it.id }.let { listOf(it[0], it[1], it[0], it[2]) }, nav.numbering)

        // Version 9 stored only the chapter it found readable. Imported again, the book gains the divider, readable.
        val dir = temp.root.toPath().resolve("library")
        LocalLibrary(dir).use { library -> library.importLocalBook(book, 1L) }
        writeVersion9(dir, path)
        LocalLibrary(dir).use { library ->
            val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, book.novel.url)
            assertEquals(listOf("${key.url}/1"), library.book(key)!!.chapters.map { it.url })
            val upgraded = library.importLocalBook(parseLocalBook(path), 2L)
            assertEquals(book.chapterList().map { it.url }, upgraded.chapters.map { it.url })
            assertEquals(upgraded.chapters.map { it.url }.toSet(), upgraded.downloaded)
            assertNotNull(library.downloaded(ChapterKey(key, upgraded.chapters[0].url)))
        }
    }

    private fun commitCheckpoint(library: LocalLibrary, chapter: ChapterKey) {
        val pages = checkNotNull(library.downloaded(chapter))
        val projection = ReadingProjection.create(chapter, pages, pages.mapIndexed(::ProjectedPage))
        val observation = checkNotNull(library.readObserved(chapter).observation)
        val session = checkNotNull(library.registerReadingSession(observation, checkNotNull(projection.document)) {})
        val anchor = checkNotNull(projection.capture(0))
        assertTrue(library.commitReadingCheckpoint(CheckpointCommand(session, 1, anchor)) {} is CheckpointCommit.Committed)
        assertEquals(anchor, library.readReadingCheckpoint(chapter))
    }

    @Test
    fun aBackupFromBeforeTheRekeyStillFindsTheBook() {
        val path = navEpub()
        val hash = sha256(path)
        LocalLibrary(temp.root.toPath().resolve("library")).use { library ->
            val saved = library.importLocalBook(parseLocalBook(path), 1L)
            val legacyUrl = "epub:$hash"
            val backup = temp.root.toPath().resolve("old.json.gz")
            writeBackup(backup, listOf(saved.copy(
                key = NovelKey(ANDROID_LOCAL_SOURCE_ID, legacyUrl),
                novel = saved.novel.copy(url = legacyUrl),
                chapters = saved.chapters.mapIndexed { i, c -> c.copy(url = "$legacyUrl/${i + 1}") },
                readChapters = setOf("$legacyUrl/1"),
                resumeChapterUrl = "$legacyUrl/2",
            )), emptyList(), emptyList(), "test", 1L)
            val contents = readBackup(backup)
            val novel = contents.novels.single()
            assertEquals(saved.key, novel.key)
            assertEquals(setOf("${saved.key.url}/1"), novel.readChapters)
            assertEquals("${saved.key.url}/2", novel.resumeChapterUrl)
            assertFalse(ImportedBookIdentity.isLegacy(novel.key.url))
            assertTrue(ImportedBookIdentity.isLegacy(legacyUrl))
        }
    }

    @Test fun storageCountsEachKeptEpubAndTxtOriginalOnceIncludingRemovedBooks() {
        val dir = temp.newFolder().toPath()
        val epub = navEpub()
        val txt = temp.newFile("Story.txt").toPath().also { Files.writeString(it, "Example text.") }
        LocalLibrary(dir).use { library ->
            val saved = library.importLocalBook(parseLocalBook(epub), 1L)
            library.importLocalBook(parseLocalBook(txt), 2L)
            library.importLocalBook(parseLocalBook(txt), 3L)
            library.removeFromLibrary(listOf(saved.key))
            val originals = Files.list(dir.resolve("books")).use { it.toList() }
            assertEquals(listOf("epub", "txt"), originals.map { it.fileName.toString().substringAfterLast('.') }.sorted())
            assertEquals(Files.size(epub) + Files.size(txt), originals.sumOf { Files.size(it) })
        }
    }
}
