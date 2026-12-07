package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipFile

class FoundationHardeningTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun sampleNovel(url: String = "/novel/1") = Novel(
        url = url,
        title = "The Arcane Archive",
        language = Language.EN,
        author = "Mira Vance",
        description = "Original synopsis",
        status = NovelStatus.ONGOING,
        genres = listOf("Fantasy"),
        initialized = true,
    )

    @Test
    fun hiddenShelfPinMatchesReturnsFalseOnMalformedRecords() {
        assertFalse(HiddenShelfPin.matches("123456", ""))
        assertFalse(HiddenShelfPin.matches("123456", "no-colon-separator"))
        assertFalse(HiddenShelfPin.matches("123456", "not-valid-base64:also-bad!"))
        val valid = HiddenShelfPin.hash("123456")
        assertTrue(HiddenShelfPin.matches("123456", valid))
        assertFalse(HiddenShelfPin.matches("654321", valid))
    }

    @Test
    fun epubExportCreatesMissingParentsAndSanitizesControlChars() {
        val dir = temp.newFolder().toPath()
        val target = dir.resolve("nested/exports/book.epub")
        val book = SavedBook(
            key = NovelKey(42L, "/novel/1"),
            novel = sampleNovel().copy(title = "Arcane\u0000 Archive\u000B"),
            chapters = listOf(Chapter("/ch/1", "Chapter\u000C 1", chapterNumber = 1f)),
            downloaded = setOf("/ch/1"),
        )
        val count = writeEpub(target, book, readPages = {
            listOf(NovelPage(0, PageContent.Text("Hello\u0000 World\u0008!\nNext\tline")))
        })
        assertEquals(1, count)
        ZipFile(target.toFile()).use { zip ->
            val html = zip.getInputStream(zip.getEntry("OEBPS/c1.xhtml")).bufferedReader().readText()
            assertTrue(html.contains("Hello World!<br/>Next\tline"))
            assertFalse(html.contains("\u0000"))
        }
    }

    @Test
    fun flushPersistsPendingPositionAndPortableProgressForTargetedBook() {
        val dir = temp.newFolder().toPath()
        val key1 = NovelKey(42L, "/novel/1")
        val key2 = NovelKey(42L, "/novel/2")
        val chapters = listOf(Chapter("/ch/1", "Chapter 1", chapterNumber = 1f))
        LocalLibrary(dir).use { lib ->
            lib.remember(key1, sampleNovel("/novel/1"), chapters)
            lib.remember(key2, sampleNovel("/novel/2"), chapters)
            lib.flush() // Empty fast-path should succeed cleanly.

            lib.position(
                ChapterKey(key1, "/ch/1"),
                paragraph = 4,
                offset = 12,
                portable = PortableChapterProgress(0.5, 5, 0),
            )
            lib.flush()
        }
        LocalLibrary(dir).use { reloaded ->
            val book1 = reloaded.book(key1)!!
            assertEquals(ReadPosition("/ch/1", 4, 12), book1.position)
            assertEquals(PortableChapterProgress(0.5, 5, 0), book1.portableProgress["/ch/1"])
            assertNull(reloaded.book(key2)!!.position)
        }
    }

    @Test
    fun onlineImageOnlyChapterCommitsToDownloads() {
        val dir = temp.newFolder().toPath()
        val key = NovelKey(42L, "/novel/1")
        val chapterKey = ChapterKey(key, "/ch/1")
        LocalLibrary(dir).use { lib ->
            lib.remember(key, sampleNovel(), listOf(Chapter("/ch/1", "Illustration", chapterNumber = 1f)))
            val attempt = lib.claim(chapterKey, beforeCommit = {})
            assertNotNull(attempt)
            val pages = listOf(NovelPage(0, PageContent.Image("https://example.test/art.png")))
            val stored = encodeChapterContent(pages)
            val prepared = PreparedDownload(stored, downloadDigest(stored), chapterWordCount(pages))
            val result = lib.commit(attempt!!, prepared, beforeCommit = {})
            assertTrue(result is DownloadCommit.Committed)
            assertTrue("/ch/1" in lib.book(key)!!.downloaded)
        }
    }
}
