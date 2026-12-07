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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
    fun bulkDownloadQueueAndCategoryParityOperationsPersistCorrectly() = runBlocking {
        val dir = temp.newFolder().toPath()
        val bookA = NovelKey(42L, "/novel/a")
        val bookB = NovelKey(42L, "/novel/b")
        val bookC = NovelKey(42L, "/novel/c")
        val chs = listOf(
            Chapter("/ch/1", "Chapter 1", chapterNumber = 1f),
            Chapter("/ch/2", "Chapter 2", chapterNumber = 2f),
        )

        var c1Id = 0L
        var c2Id = 0L
        var c3Id = 0L
        LocalLibrary(dir).use { lib ->
            lib.remember(bookA, sampleNovel("/novel/a"), chs)
            lib.remember(bookB, sampleNovel("/novel/b"), chs)
            lib.remember(bookC, sampleNovel("/novel/c"), chs)

            // Categories: create, reorder, default auto-assignment, hidden shelf slot preservation
            c1Id = lib.createCategory("Reading").last().id
            c2Id = lib.createCategory("Secret").last().id
            c3Id = lib.createCategory("Completed").last().id

            // Default shelf automatically applies to newly favorited books with no category
            lib.setDefaultCategory(c1Id)
            lib.favorite(bookC, true)
            assertEquals(c1Id, lib.book(bookC)!!.categoryId)

            // Mark middle shelf c2 hidden; reordering visible [c3, c1] must preserve c2 at slot index 1
            val withHidden = lib.setCategoryHidden(c2Id, true)
            assertTrue(withHidden.first { it.id == c2Id }.isHidden)
            assertFalse(withHidden.first { it.id == c2Id }.isDefault)

            val reordered = lib.reorderCategories(listOf(c3Id, c1Id))
            assertEquals(listOf(c3Id, c2Id, c1Id), reordered.map { it.id })

            lib.favorite(bookA, true)
            lib.favorite(bookB, true)
            lib.updateBooksCategory(listOf(bookA), c1Id)
            lib.updateBooksCategory(listOf(bookB), c2Id) // bookB is on a hidden shelf

            // Hidden-shelf isolation on bulk download queue ops (includeHidden = false)
            lib.enqueueDownloads(mapOf(bookA to listOf("/ch/1"), bookB to listOf("/ch/1")))
            val allItems = lib.downloadQueue(0, null, includeHidden = true).items
            val visibleItem = allItems.first { it.key.novel == bookA }
            val hiddenItem = allItems.first { it.key.novel == bookB }
            lib.failQueuedDownload(visibleItem.id, "Network error")
            lib.failQueuedDownload(hiddenItem.id, "Hidden network error")

            // retryAllFailedDownloads(includeHidden = false) only retries visible bookA, leaving hidden bookB FAILED
            assertEquals(1, lib.retryAllFailedDownloads(includeHidden = false))
            assertEquals(1, lib.downloadQueue(0, null, includeHidden = true).failed)
            assertEquals(1, lib.downloadQueue(0, null, includeHidden = true).queued)

            // Re-fail visible item; clearFailedDownloads(includeHidden = false) only clears bookA
            lib.failQueuedDownload(visibleItem.id, "Still failing")
            assertEquals(1, lib.clearFailedDownloads(includeHidden = false))
            assertEquals(1, lib.downloadQueue(0, null, includeHidden = true).failed)

            // Re-enqueue visible item; cancelAllDownloads(includeHidden = false) leaves hidden bookB intact
            lib.enqueueDownloads(mapOf(bookA to listOf("/ch/2")))
            assertEquals(1, lib.cancelAllDownloads(includeHidden = false))
            val remaining = lib.downloadQueue(0, null, includeHidden = true).items
            assertEquals(1, remaining.size)
            assertEquals(bookB, remaining.single().key.novel)

            // ReaderModel PIN security & locked-shelf isolation across categories, bulk ops, and downloads
            lib.createHiddenShelfPin(HiddenShelfPin.hash("123456"))
            val model = desktopReaderModel(lib, "1.6.0", AtomicBoolean(false))
            try {
                // 1. Locked session MUST reject setCategoryHidden and MUST NOT unlock hidden shelves
                model.setCategoryHidden(c1Id, true)
                val rejected = withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertFalse(rejected.hiddenShelvesUnlocked)
                assertFalse(lib.categories().first { it.id == c1Id }.isHidden)
                model.clearError()

                // 2. Locked session passing hidden c2Id to reorderCategories must keep c2Id in its slot (index 1)
                model.reorderCategories(listOf(c2Id, c1Id, c3Id))
                withTimeout(5_000) { model.state.first { !it.busy && it.categories.first().id == c1Id } }
                assertEquals(listOf(c1Id, c2Id, c3Id), lib.categories().map { it.id })
                // Restore [c3Id, c2Id, c1Id] order for the reopen persistence check below
                model.reorderCategories(listOf(c3Id, c1Id))
                withTimeout(5_000) { model.state.first { !it.busy && it.categories.first().id == c3Id } }
                assertEquals(listOf(c3Id, c2Id, c1Id), lib.categories().map { it.id })

                // 3. Locked bulkSetBookCategory must reject hidden bookB and hidden target category c2Id
                model.bulkSetBookCategory(listOf(bookA, bookB), c3Id)
                withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertEquals(c2Id, lib.book(bookB)!!.categoryId)
                model.clearError()

                model.bulkSetBookCategory(listOf(bookA), c2Id)
                withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertEquals(c1Id, lib.book(bookA)!!.categoryId)
                model.clearError()

                // 4. Locked bulkRemoveFromLibrary must reject hidden bookB and leave it favorited
                model.bulkRemoveFromLibrary(listOf(bookB))
                withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertTrue(lib.book(bookB)!!.favorite)
                model.clearError()

                // 5. Model cancelAllDownloads while locked must preserve hidden bookB's failed item and remove visible bookA's queued item
                lib.enqueueDownloads(mapOf(bookA to listOf("/ch/1")))
                model.cancelAllDownloads()
                val afterCancel = lib.downloadQueue(0, null, includeHidden = true).items
                assertEquals(1, afterCancel.size)
                assertEquals(bookB, afterCancel.single().key.novel)
            } finally {
                model.close()
            }
        }

        // Reopen LocalLibrary to verify category order, default/hidden flags, book categories, and hidden queue persistence
        LocalLibrary(dir).use { reloaded ->
            val cats = reloaded.categories()
            assertEquals(listOf(c3Id, c2Id, c1Id), cats.map { it.id })
            assertTrue(cats.first { it.id == c1Id }.isDefault)
            assertTrue(cats.first { it.id == c2Id }.isHidden)
            assertEquals(c1Id, reloaded.book(bookA)!!.categoryId)
            assertEquals(c2Id, reloaded.book(bookB)!!.categoryId)

            // Also cover includeHidden = true branches of retryAllFailedDownloads, clearFailedDownloads, and cancelAllDownloads
            assertEquals(1, reloaded.retryAllFailedDownloads(includeHidden = true))
            assertEquals(1, reloaded.downloadQueue(0, null, includeHidden = true).queued)
            val retriedHidden = reloaded.downloadQueue(0, null, includeHidden = true).items.single()
            reloaded.failQueuedDownload(retriedHidden.id, "Hidden failed again")
            assertEquals(1, reloaded.clearFailedDownloads(includeHidden = true))
            assertEquals(0, reloaded.downloadQueue(0, null, includeHidden = true).failed)

            reloaded.enqueueDownloads(mapOf(bookB to listOf("/ch/2")))
            assertEquals(1, reloaded.cancelAllDownloads(includeHidden = true))
            assertEquals(0, reloaded.downloadQueue(0, null, includeHidden = true).queued)
        }
    }

    @Test
    fun clearCoverCachePreservesDownloadedChapterIllustrations() {
        val dir = temp.newFolder().toPath()
        val cacheDir = dir.resolve("cover-cache")
        java.nio.file.Files.createDirectories(cacheDir)
        val key = NovelKey(42L, "/novel/art")
        val ch = Chapter("/ch/1", "Illustration", chapterNumber = 1f)
        val artUrl = "https://example.test/chapter-illustration.png"
        val coverUrl = "https://example.test/novel-cover.jpg"

        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun hashOf(url: String) = md.digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val artHash = hashOf(artUrl)
        val coverHash = hashOf(coverUrl)

        java.nio.file.Files.write(cacheDir.resolve("$artHash.bin"), byteArrayOf(1, 2, 3))
        java.nio.file.Files.writeString(cacheDir.resolve("$artHash.mime"), "image/png")
        java.nio.file.Files.write(cacheDir.resolve("$coverHash.bin"), byteArrayOf(4, 5, 6))
        java.nio.file.Files.writeString(cacheDir.resolve("$coverHash.mime"), "image/jpeg")

        LocalLibrary(dir).use { lib ->
            lib.remember(key, sampleNovel("/novel/art"), listOf(ch))
            val attempt = lib.claim(ChapterKey(key, ch.url), beforeCommit = {})!!
            val pages = listOf(NovelPage(0, PageContent.Image(artUrl)))
            val stored = encodeChapterContent(pages)
            lib.commit(attempt, PreparedDownload(stored, downloadDigest(stored), chapterWordCount(pages)), beforeCommit = {})

            val protectedUrls = lib.protectedIllustrationUrls()
            assertTrue(artUrl in protectedUrls)
            assertFalse(coverUrl in protectedUrls)

            val proxy = CoverProxyServer(cacheDir, AtomicBoolean(false))
            proxy.clearCoverCache(protectedUrls)

            // Cover file removed; downloaded chapter illustration preserved!
            assertFalse(java.nio.file.Files.exists(cacheDir.resolve("$coverHash.bin")))
            assertFalse(java.nio.file.Files.exists(cacheDir.resolve("$coverHash.mime")))
            assertTrue(java.nio.file.Files.exists(cacheDir.resolve("$artHash.bin")))
            assertTrue(java.nio.file.Files.exists(cacheDir.resolve("$artHash.mime")))
        }
    }

    @Test
    fun clearCoverCacheRespectsModifiedCutoffAndInFlightIllustrations() = runBlocking {
        val dir = temp.newFolder().toPath()
        val cacheDir = dir.resolve("cover-cache")
        java.nio.file.Files.createDirectories(cacheDir)

        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun hashOf(url: String) = md.digest(url.toByteArray()).joinToString("") { "%02x".format(it) }

        // 1. notModifiedAfter cutoff keeps recent files while removing older files
        val oldHash = hashOf("https://example.test/old-cover.jpg")
        val freshHash = hashOf("https://example.test/fresh-cover.jpg")
        val oldBin = cacheDir.resolve("$oldHash.bin")
        val freshBin = cacheDir.resolve("$freshHash.bin")
        java.nio.file.Files.write(oldBin, byteArrayOf(1, 2, 3))
        java.nio.file.Files.write(freshBin, byteArrayOf(4, 5, 6))
        val now = java.time.Instant.now()
        java.nio.file.Files.setLastModifiedTime(oldBin, java.nio.file.attribute.FileTime.from(now.minusSeconds(120)))
        java.nio.file.Files.setLastModifiedTime(freshBin, java.nio.file.attribute.FileTime.from(now))

        val proxy = CoverProxyServer(cacheDir, AtomicBoolean(true))
        proxy.clearCoverCache(emptySet(), notModifiedAfter = now.minusSeconds(60))
        assertFalse(java.nio.file.Files.exists(oldBin))
        assertTrue(java.nio.file.Files.exists(freshBin))

        // 2. inFlightHashes keeps an illustration whose cacheChapterImages download is currently active
        val requestStarted = java.util.concurrent.CountDownLatch(1)
        val releaseResponse = java.util.concurrent.CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/slow.png") { ex ->
            requestStarted.countDown()
            releaseResponse.await(5, java.util.concurrent.TimeUnit.SECONDS)
            val body = byteArrayOf(9, 8, 7, 6)
            ex.responseHeaders.add("Content-Type", "image/png")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val inFlightUrl = "http://127.0.0.1:${server.address.port}/slow.png"
            val inFlightHash = hashOf(inFlightUrl)
            val inFlightBin = cacheDir.resolve("$inFlightHash.bin")

            val slowJob = async(Dispatchers.IO) {
                proxy.cacheChapterImages(listOf(NovelPage(0, PageContent.Image(inFlightUrl))))
            }
            assertTrue(requestStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Seed a matching file with an old mtime while slowJob holds inFlightHashes;
            // clearCoverCache must skip it via inFlightHashes even with a null cutoff.
            java.nio.file.Files.write(inFlightBin, byteArrayOf(5, 5, 5))
            java.nio.file.Files.setLastModifiedTime(inFlightBin, java.nio.file.attribute.FileTime.from(now.minusSeconds(300)))
            proxy.clearCoverCache(emptySet(), notModifiedAfter = null)
            assertTrue(java.nio.file.Files.exists(inFlightBin))
            releaseResponse.countDown()
            slowJob.await()
            assertTrue(java.nio.file.Files.exists(inFlightBin))
        } finally {
            releaseResponse.countDown()
            server.stop(0)
        }
    }

    @Test
    fun unlockHiddenShelvesCanAtomicallyToggleCategoryVisibility() = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            val shelfId = lib.createCategory("Private").last().id
            val model = desktopReaderModel(lib, "1.6.0", AtomicBoolean(false))
            try {
                // Missing category during PIN creation must fail BEFORE storing any PIN
                model.unlockHiddenShelves("654321", create = true, categoryId = 999_999L, categoryHidden = true)
                val missing = withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertFalse(missing.hiddenShelfPinConfigured)
                assertNull(lib.hiddenShelfPin())
                model.clearError()

                // Valid category creates PIN and hides the shelf atomically
                model.unlockHiddenShelves("654321", create = true, categoryId = shelfId, categoryHidden = true)
                val unlocked = withTimeout(5_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
                assertTrue(unlocked.hiddenShelfPinConfigured)
                assertTrue(unlocked.categories.first { it.id == shelfId }.isHidden)

                // Lock and attempt wrong PIN: must stay locked and hidden
                model.lockHiddenShelves()
                withTimeout(5_000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
                model.unlockHiddenShelves("000000", create = false, categoryId = shelfId, categoryHidden = false)
                val failed = withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertFalse(failed.hiddenShelvesUnlocked)
                assertTrue(lib.categories().first { it.id == shelfId }.isHidden)
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun matchMigratedReadChaptersPrefersChapterNumberThenTitleThenCountFallback() {
        val sourceBook = SavedBook(
            key = NovelKey(1L, "/src/novel"),
            novel = sampleNovel("/src/novel"),
            chapters = listOf(
                Chapter("/s/1", "Prologue", chapterNumber = 0f),
                Chapter("/s/2", "Chapter 1: Awakening", chapterNumber = 1f),
                Chapter("/s/3", "Chapter 2: Trial", chapterNumber = 2f),
                Chapter("/s/4", "Chapter 3: Locked", chapterNumber = 3f, locked = true),
            ),
            readChapters = setOf("/s/1", "/s/2", "/s/4"),
        )
        val targetChapters = listOf(
            Chapter("/t/p", "Prologue", chapterNumber = 0f),
            Chapter("/t/1", "Ch. 1 — Awakening", chapterNumber = 1f),
            Chapter("/t/2", "Ch. 2 — Trial", chapterNumber = 2f),
            Chapter("/t/3", "Ch. 3", chapterNumber = 3f),
        )
        // Prologue matched by title, Chapter 1 matched by number, locked /s/4 skipped.
        val matched = matchMigratedReadChapters(sourceBook, targetChapters)
        assertEquals(listOf("/t/p", "/t/1"), matched)

        // Fallback when neither numbers nor titles match across sources: marks first N readable chapters.
        val unnumberedTarget = listOf(
            Chapter("/u/a", "Episode Alpha", chapterNumber = 0f),
            Chapter("/u/b", "Episode Beta", chapterNumber = 0f),
            Chapter("/u/c", "Episode Gamma", chapterNumber = 0f),
        )
        val fallback = matchMigratedReadChapters(sourceBook, unnumberedTarget)
        assertEquals(listOf("/u/a", "/u/b"), fallback)
    }

    @Test
    fun confirmMigrationRespectsFlagsAndRejectsHiddenTargetWhenLocked() = runBlocking {
        val dir = temp.newFolder().toPath()
        val srcKey = NovelKey(10L, "/src/book")
        val targetKey = NovelKey(20L, "/dst/book")
        val hiddenTargetKey = NovelKey(30L, "/dst/hidden")
        val srcChapters = listOf(
            Chapter("/s/1", "Chapter 1", chapterNumber = 1f),
            Chapter("/s/2", "Chapter 2", chapterNumber = 2f),
        )
        val dstChapters = listOf(
            Chapter("/d/1", "Chapter 1", chapterNumber = 1f),
            Chapter("/d/2", "Chapter 2", chapterNumber = 2f),
        )

        LocalLibrary(dir).use { lib ->
            val shelfId = lib.createCategory("Favorites").last().id
            val hiddenShelfId = lib.createCategory("Secret").last().id
            lib.setCategoryHidden(hiddenShelfId, true)
            lib.createHiddenShelfPin(HiddenShelfPin.hash("123456"))

            lib.remember(srcKey, sampleNovel("/src/book"), srcChapters)
            lib.favorite(srcKey, true)
            lib.updateBookMetadata(srcKey) {
                it.copy(
                    categoryId = shelfId,
                    userRating = 9,
                    readerTextAlign = ReaderTextAlign.JUSTIFY,
                    chapterSortOrder = ChapterSort.DATE_DESC,
                )
            }
            // Existing hidden book on target source 30
            lib.remember(hiddenTargetKey, sampleNovel("/dst/hidden"), dstChapters)
            lib.favorite(hiddenTargetKey, true)
            lib.updateBookMetadata(hiddenTargetKey) { it.copy(categoryId = hiddenShelfId) }

            val model = desktopReaderModel(lib, "1.6.0", AtomicBoolean(false))
            try {
                // 1. Locked session MUST reject migrating onto an existing hidden-shelf target
                model.openSaved(lib.book(srcKey)!!)
                withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy && it.book?.key == srcKey } }
                model.seedMigrationPreviewForTest(
                    MigrationPreview(
                        sourceKey = srcKey,
                        targetSourceId = hiddenTargetKey.sourceId,
                        targetSourceName = "Hidden Source",
                        targetNovel = sampleNovel("/dst/hidden"),
                        targetChapters = dstChapters,
                        sourceReadCount = 1,
                        matchedReadUrls = listOf("/d/1"),
                    ),
                )
                model.confirmMigration(migrateChapters = true, migrateCategory = true, migrateRating = true, deleteOld = false)
                withTimeout(5_000) { model.state.first { !it.busy && it.error != null } }
                assertEquals(hiddenShelfId, lib.book(hiddenTargetKey)!!.categoryId)
                model.clearError()

                // 2. Migrate to visible target with migrateCategory=false, migrateRating=true, deleteOld=true
                model.seedMigrationPreviewForTest(
                    MigrationPreview(
                        sourceKey = srcKey,
                        targetSourceId = targetKey.sourceId,
                        targetSourceName = "Target Source",
                        targetNovel = sampleNovel("/dst/book"),
                        targetChapters = dstChapters,
                        sourceReadCount = 1,
                        matchedReadUrls = listOf("/d/1"),
                    ),
                )
                model.confirmMigration(migrateChapters = true, migrateCategory = false, migrateRating = true, deleteOld = true)
                val migratedState = withTimeout(5_000) { model.state.first { !it.busy && it.book?.key == targetKey } }
                val migrated = lib.book(targetKey)!!
                assertTrue(migrated.favorite)
                assertNull(migrated.categoryId)
                assertEquals(9, migrated.userRating)
                assertEquals(ReaderTextAlign.JUSTIFY, migrated.readerTextAlign)
                assertEquals(ChapterSort.DATE_DESC, migrated.chapterSortOrder)
                assertTrue("/d/1" in migrated.readChapters)
                assertFalse("/d/2" in migrated.readChapters)
                assertFalse(lib.book(srcKey)!!.favorite)
                assertNull(migratedState.migration)

                // 3. Migrate again with migrateRating=false, deleteOld=false -> original stays and preferences aren't overwritten
                val thirdKey = NovelKey(40L, "/dst/third")
                model.seedMigrationPreviewForTest(
                    MigrationPreview(
                        sourceKey = targetKey,
                        targetSourceId = thirdKey.sourceId,
                        targetSourceName = "Third Source",
                        targetNovel = sampleNovel("/dst/third"),
                        targetChapters = dstChapters,
                        sourceReadCount = 1,
                        matchedReadUrls = listOf("/d/1"),
                    ),
                )
                model.confirmMigration(migrateChapters = false, migrateCategory = false, migrateRating = false, deleteOld = false)
                withTimeout(5_000) { model.state.first { !it.busy && it.book?.key == thirdKey } }
                val third = lib.book(thirdKey)!!
                assertTrue(lib.book(targetKey)!!.favorite)
                assertNull(third.userRating)
                assertEquals(ReaderTextAlign.AUTO, third.readerTextAlign)
                assertTrue(third.readChapters.isEmpty())
            } finally {
                model.close()
            }
        }
    }
}
