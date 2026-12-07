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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean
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
            val opf = zip.getInputStream(zip.getEntry("OEBPS/book.opf")).bufferedReader().readText()
            val nav = zip.getInputStream(zip.getEntry("OEBPS/nav.xhtml")).bufferedReader().readText()
            assertTrue(html.contains("Hello World!<br/>Next\tline"))
            assertTrue(opf.contains("<dc:title>Arcane Archive</dc:title>"))
            assertTrue(nav.contains("Chapter 1"))
            val forbidden = setOf('\u0000', '\u0008', '\u000B', '\u000C')
            assertFalse((html + opf + nav).any { it in forbidden })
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
    fun onlineImageOnlyChapterCommitsToDownloadsAndOpensInReader() = runBlocking {
        val dir = temp.newFolder().toPath()
        val key = NovelKey(42L, "/novel/1")
        val imageChapter = Chapter("/ch/1", "Illustration", chapterNumber = 1f)
        val blankChapter = Chapter("/ch/2", "Blank Illustration", chapterNumber = 2f)
        val chapterKey = ChapterKey(key, imageChapter.url)

        LocalLibrary(dir).use { lib ->
            lib.remember(key, sampleNovel(), listOf(imageChapter, blankChapter))
            lib.favorite(key, true)

            // 1. Valid image-only online chapter commits and opens in ReaderModel.
            val attempt = lib.claim(chapterKey, beforeCommit = {})
            assertNotNull(attempt)
            val pages = listOf(NovelPage(0, PageContent.Image("https://example.test/art.png")))
            val stored = encodeChapterContent(pages)
            val prepared = PreparedDownload(stored, downloadDigest(stored), chapterWordCount(pages))
            val result = lib.commit(attempt!!, prepared, beforeCommit = {})
            assertTrue(result is DownloadCommit.Committed)
            assertTrue(imageChapter.url in lib.book(key)!!.downloaded)

            // 2. Blank image-only chapter is rejected on commit.
            val blankKey = ChapterKey(key, blankChapter.url)
            val blankAttempt = lib.claim(blankKey, beforeCommit = {})!!
            val blankPages = listOf(NovelPage(0, PageContent.Image("   ")))
            val blankStored = encodeChapterContent(blankPages)
            val blankPrepared = PreparedDownload(blankStored, downloadDigest(blankStored), chapterWordCount(blankPages))
            var rejectedBlank = false
            try {
                lib.commit(blankAttempt, blankPrepared, beforeCommit = {})
            } catch (_: IllegalArgumentException) {
                rejectedBlank = true
            }
            assertTrue(rejectedBlank)

            // 3. ReaderModel.read opens the saved online image-only chapter cleanly,
            //    and rejects a saved online chapter whose only image URL is blank.
            lib.extensionWrite { db ->
                db.execute(
                    """INSERT INTO contents(source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision,word_count)
                       VALUES(?,?,?,1,?,2,?,?,0)
                       ON CONFLICT(source_id,novel_url,chapter_url) DO UPDATE SET
                       has_content=1,content=excluded.content,content_version=2,digest=excluded.digest,revision=excluded.revision""",
                    key.sourceId,
                    key.url,
                    blankChapter.url,
                    blankStored.content,
                    downloadDigest(blankStored),
                    "rev-blank",
                )
            }
            val model = desktopReaderModel(lib, "1.6.0", AtomicBoolean(false))
            try {
                val book = lib.book(key)!!
                model.openSaved(book)
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }

                model.read(blankChapter)
                val failed = withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertEquals("The chapter has no readable content", failed.error)
                assertEquals(View.BOOK, failed.view)

                model.read(imageChapter)
                val reader = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
                assertNull(reader.error)
                assertEquals(1, reader.pages.size)
                assertTrue(reader.pages.single().content is PageContent.Image)
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun bookDownloadStatusesAreUnpaginatedAndKeyedByChapterUrl() {
        val dir = temp.newFolder().toPath()
        val bookA = NovelKey(42L, "/novel/a")
        val bookB = NovelKey(42L, "/novel/b")
        // Two books sharing the same title, and duplicate chapter names ("Chapter 1"), >40 chapters queued.
        val chaptersA = (1..55).map { i -> Chapter("/a/ch/$i", if (i <= 2) "Chapter 1" else "Chapter $i", chapterNumber = i.toFloat()) }
        val chaptersB = listOf(Chapter("/b/ch/1", "Chapter 1", chapterNumber = 1f))

        LocalLibrary(dir).use { lib ->
            lib.remember(bookA, sampleNovel("/novel/a"), chaptersA)
            lib.remember(bookB, sampleNovel("/novel/b"), chaptersB)
            lib.enqueueDownloads(mapOf(bookA to chaptersA.map { it.url }))

            val statusesA = lib.bookDownloadStatuses(bookA)
            assertEquals(55, statusesA.size)
            assertEquals(QueuedDownloadStatus.QUEUED, statusesA["/a/ch/55"])
            // Same-titled novel B must not inherit A's statuses.
            assertTrue(lib.bookDownloadStatuses(bookB).isEmpty())

            // Fail only the first "/a/ch/1"; duplicate-named "/a/ch/2" remains QUEUED.
            val firstId = lib.downloadQueue(0, null, includeHidden = true).items
                .first { it.key == ChapterKey(bookA, "/a/ch/1") }.id
            lib.failQueuedDownload(firstId, "Timed out")

            val updatedA = lib.bookDownloadStatuses(bookA)
            assertEquals(QueuedDownloadStatus.FAILED, updatedA["/a/ch/1"])
            assertEquals(QueuedDownloadStatus.QUEUED, updatedA["/a/ch/2"])
        }
    }

    @Test
    fun bulkDownloadQueueAndCategoryParityOperationsPersistCorrectly() {
        val dir = temp.newFolder().toPath()
        val bookA = NovelKey(42L, "/novel/a")
        val bookB = NovelKey(42L, "/novel/b")
        val chs = listOf(
            Chapter("/ch/1", "Chapter 1", chapterNumber = 1f),
            Chapter("/ch/2", "Chapter 2", chapterNumber = 2f),
        )

        LocalLibrary(dir).use { lib ->
            lib.remember(bookA, sampleNovel("/novel/a"), chs)
            lib.remember(bookB, sampleNovel("/novel/b"), chs)
            lib.favorite(bookA, true)
            lib.favorite(bookB, true)

            // Categories: reorder, default, hidden, and bulk book move
            val c1 = lib.createCategory("Reading").last()
            val c2 = lib.createCategory("Completed").last()
            val c3 = lib.createCategory("Vault").last()

            val reordered = lib.reorderCategories(listOf(c2.id, c1.id, c3.id))
            assertEquals(listOf(c2.id, c1.id, c3.id), reordered.map { it.id })

            val withDefault = lib.setDefaultCategory(c2.id)
            assertTrue(withDefault.first { it.id == c2.id }.isDefault)
            assertFalse(withDefault.first { it.id == c1.id }.isDefault)

            val withHidden = lib.setCategoryHidden(c2.id, true)
            assertTrue(withHidden.first { it.id == c2.id }.isHidden)
            assertFalse(withHidden.first { it.id == c2.id }.isDefault)

            lib.updateBooksCategory(listOf(bookA, bookB), c1.id)
            assertEquals(c1.id, lib.book(bookA)!!.categoryId)
            assertEquals(c1.id, lib.book(bookB)!!.categoryId)

            // Bulk download queue actions: retryAllFailed, clearFailed, cancelAll
            lib.enqueueDownloads(mapOf(bookA to listOf("/ch/1", "/ch/2")))
            val items = lib.downloadQueue(0, null, includeHidden = true).items
            lib.failQueuedDownload(items[0].id, "Network error")
            lib.failQueuedDownload(items[1].id, "Timeout")
            assertEquals(2, lib.downloadQueue(0, null, includeHidden = true).failed)

            assertEquals(2, lib.retryAllFailedDownloads(includeHidden = true))
            assertEquals(0, lib.downloadQueue(0, null, includeHidden = true).failed)
            assertEquals(2, lib.downloadQueue(0, null, includeHidden = true).queued)

            lib.failQueuedDownload(items[0].id, "Still failing")
            assertEquals(1, lib.clearFailedDownloads(includeHidden = true))
            assertEquals(1, lib.downloadQueue(0, null, includeHidden = true).queued)

            assertEquals(1, lib.cancelAllDownloads(includeHidden = true))
            assertEquals(0, lib.downloadQueue(0, null, includeHidden = true).queued)
        }
    }
}
