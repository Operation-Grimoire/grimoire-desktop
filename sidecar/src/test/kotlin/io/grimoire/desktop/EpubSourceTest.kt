package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.listDirectoryEntries

/** Whole books an [EpubSource] delivers: downloaded on request, read with the importer, stored offline. */
class EpubSourceTest {
    @get:Rule val temp = TemporaryFolder()

    private val sourceId = sourceIdFor(PKG)
    private val stamp = Hlc(1_700_000_000_000L, 0, "dev_other")
    private var seq = 0L

    private fun calls() = (System.getProperties()[CALLS] as AtomicInteger).get()

    private fun serve(bytes: ByteArray) {
        System.getProperties()[BYTES] = bytes
    }

    private fun opened(source: (Path) -> Path = ::fixture, test: suspend (ReaderModel, LocalLibrary) -> Unit) = runBlocking {
        System.getProperties()[DETAILS] = AtomicInteger()
        System.getProperties()[CALLS] = AtomicInteger()
        serve(book())
        try {
            LocalLibrary(temp.newFolder().toPath()).use { library ->
                val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
                try {
                    model.load(source(temp.newFolder().toPath()))
                    model.await { !it.busy && it.sources.isNotEmpty() }
                    test(model, library)
                } finally {
                    model.close()
                }
            }
        } finally {
            System.getProperties().remove(DETAILS)
            System.getProperties().remove(LISTING)
            System.getProperties().remove(CALLS)
            System.getProperties().remove(BYTES)
            System.getProperties().remove(ASKED)
        }
    }

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(10_000) { state.first(condition) }

    /** Sync brings the novel from another device, with its first two chapters read there and the third not. */
    private suspend fun pulled(model: ReaderModel, library: LocalLibrary, url: String = "/book"): NovelKey {
        val key = NovelKey(sourceId, url)
        val novelId = SyncIds.novelId(key.sourceId, key.url)
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror()
        database.transaction { mirror.install(it) }
        SqlSyncStore(database, mirror).transaction {
            saveState(SyncState("owner", "dev_a"))
            put(SyncRecord.Novel(novelId, key.sourceId, key.url, true, 1, NovelSnapshot("Synced", "Them", null, "Book Fixture"),
                null, null, 9, ++seq, stamp), 1)
            for ((chapter, read) in listOf("$url/0" to true, "$url/1" to true, "$url/2" to false)) {
                put(SyncRecord.ChapterState(SyncIds.chapterId(novelId, chapter), novelId, chapter, read, 1_700_000_000_000L,
                    seq = ++seq, hlc = stamp), 1)
            }
        }
        val book = checkNotNull(library.book(key))
        assertTrue(book.favorite && book.chapters.isEmpty())
        model.openSaved(book)
        model.await { it.view == View.BOOK && !it.busy && it.book?.key == key }
        return key
    }

    private fun SavedBook.read() = chapters.filter { it.url in readChapters }.mapTo(HashSet()) { it.name }

    private fun stagedFiles(): Int = Paths.get(System.getProperty("java.io.tmpdir"))
        .listDirectoryEntries("grimoire-source-*.epub").size

    /** The library's EPUB badge and type filter cover whole-book sources, so the window is told which they are. */
    @Test
    fun theWindowLearnsThatTheSourceDeliversWholeBooks() = opened { model, _ ->
        val source = model.state.value.sources.single { it.sourceId == sourceId }
        assertTrue(source.epub)
        val json = sourcesJson(listOf(source, source.copy(sourceId = 7, epub = false))) { false }
        assertEquals(listOf(true, false), json.map { (it as org.json.JSONObject).getBoolean("epub") })
    }

    @Test
    fun theBookIsDownloadedWhenAskedAndReadsOfflineWithItsIllustrationAndSyncedReads() = opened { model, library ->
        val staged = stagedFiles()
        val key = pulled(model, library)
        // Opening it, the window asks by itself: a whole book is not downloaded until the user asks.
        model.listChapters(key)
        assertEquals(ChapterListing(sourceName = "Book Fixture"), model.state.value.chapterListing[key])
        delay(200)
        assertEquals(0, calls())

        model.listChapters(key, retry = true)
        val listed = model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }
        assertEquals(1, calls())
        val book = listed.book!!
        val original = library.sourceOriginal(key)!!
        assertTrue(Files.readAllBytes(original).contentEquals(System.getProperties()[BYTES] as ByteArray))
        assertTrue(book.sourceOriginal)
        // In reading order, each by the file and its document in it, as Android names them, so read state syncs.
        val file = "epub:sha256:" + Files.newInputStream(original).use(io.grimoire.reading.sync.LocalBooks::sha256)
        assertEquals((0..2).map { "$file/OPS/c$it.xhtml" }, book.chapters.map { it.url })
        assertEquals(listOf("Opening", "The Cat", "Closing"), book.chapters.map { it.name })
        assertEquals(listOf(1f, 2f, 3f), book.chapters.map { it.chapterNumber })
        // What was read on the other device is read here as soon as the chapters arrive.
        assertEquals(setOf("Opening", "The Cat"), book.read())
        assertEquals(book.chapters.map { it.url }.toSet(), book.downloaded)
        // The EPUB's title, author and cover fill in the novel, which sync knew only by name.
        assertEquals("Downloaded Book", book.novel.title)
        assertEquals("Ada Author", book.novel.author)
        assertTrue(book.novel.thumbnailUrl!!.startsWith("data:image/png;base64,"))
        assertEquals(staged, stagedFiles())

        // Read offline: the illustration is inside the chapter.
        model.offline(true)
        model.await { it.offline }
        model.read(book.chapters[1])
        val reader = model.await { it.view == View.READER && !it.busy }
        assertNull(reader.error)
        val image = reader.pages.map { it.content }.filterIsInstance<PageContent.Image>().single()
        assertTrue(image.url.startsWith("data:image/png;base64,"))
        assertEquals("A cat appeared.", reader.pages.map { it.content }.filterIsInstance<PageContent.Text>().first().text)
    }

    @Test
    fun refreshDownloadsTheBookAgainAndKeepsReadStateByTitle() = opened { model, library ->
        val key = pulled(model, library)
        model.listChapters(key, retry = true)
        model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }
        // A new edition adds a foreword: each chapter keeps its state by its title, not its place.
        serve(book(chapters = listOf("Foreword" to "Words first.") + CHAPTERS))
        model.refreshBook()
        val refreshed = model.await { !it.busy && it.book?.chapters?.size == 4 }
        assertNull(refreshed.error)
        assertEquals(2, calls())
        assertEquals(listOf("Foreword", "Opening", "The Cat", "Closing"), refreshed.book!!.chapters.map { it.name })
        assertEquals(setOf("Opening", "The Cat"), refreshed.book!!.read())
        assertEquals(4, refreshed.book!!.downloaded.size)
    }

    @Test
    fun aDeletedChapterAsksForTheBookAgainWhenRead() = opened { model, library ->
        val key = pulled(model, library)
        model.listChapters(key, retry = true)
        val listed = model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }
        val last = listed.book!!.chapters[2].url
        model.deleteDownloads(listOf(last))
        model.await { !it.busy && it.book?.downloaded?.contains(last) == false }
        model.read(listed.book!!.chapters[2])
        val failed = model.await { !it.busy && it.error != null }
        assertEquals("Refresh this book to download it again from its source", failed.error)
        // Offline, it says to go online for the book, not to download the chapter.
        model.clearError()
        model.offline(true)
        model.await { it.offline && !it.busy }
        model.read(listed.book!!.chapters[2])
        assertEquals("Go online and refresh this book to download it again", model.await { !it.busy && it.error != null }.error)
        model.offline(false)
        model.await { !it.offline }
        // Refresh downloads the book again.
        model.clearError()
        model.refreshBook()
        val back = model.await { !it.busy && it.book?.downloaded?.contains(last) == true }
        assertNull(back.error)
        assertEquals(2, calls())
    }

    @Test
    fun fileListingKeepsItsCoverAndDownloadsWithoutAnotherDetailsRequest() = opened { model, _ ->
        val url = "/edition.php?id=123&md5=0123456789abcdef0123456789abcdef"
        val key = NovelKey(sourceId, url)
        System.setProperty(LISTING, url)
        model.selectSource(sourceId)
        val listing = model.await { !it.busy && it.novels.isNotEmpty() }.novels.single()
        model.details(listing)
        val opened = model.await { it.view == View.BOOK && !it.busy && it.book?.key == key }
        assertEquals("https://example.test/cover.png", opened.book!!.novel.thumbnailUrl)
        model.listChapters(key, retry = true)
        model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }
        assertEquals(1, (System.getProperties()[DETAILS] as AtomicInteger).get())
        assertEquals(1, calls())
        assertEquals(url, System.getProperties()[ASKED])
    }

    @Test
    fun browsingPreviewsAndOpensWithoutDownloadingAndKeepsWhatTheBookGave() = opened { model, library ->
        val key = NovelKey(sourceId, "/book")
        model.selectSource(sourceId)
        model.await { !it.busy && it.novels.isNotEmpty() }
        // Quick View shows the details and no chapters: the book is not downloaded to preview it.
        model.openQuickView(sourceId, "/book")
        val preview = model.await { it.quickView?.loading == false }.quickView!!
        assertNull(preview.error)
        assertEquals(emptyList<io.grimoire.api.model.novel.Chapter>(), preview.chapters)
        model.openQuickViewDetails()
        val opened = model.await { it.view == View.BOOK && !it.busy && it.book?.key == key }
        assertTrue(opened.book!!.chapters.isEmpty())
        assertEquals(0, calls())

        model.listChapters(key, retry = true)
        val downloaded = model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }.book!!
        // Keyed by the listing URL, as Android keys it; the book is asked for with the URL the details give.
        assertEquals(key, downloaded.key)
        assertTrue(downloaded.chapters.all { hasLastingAddress(it.url) })
        assertEquals("https://example.test/book", System.getProperties()[ASKED])
        // Opened again from Browse, the source's details do not undo what the EPUB gave the stored book.
        model.showBrowse()
        val browsing = model.await { !it.busy && it.view == View.BROWSE && it.novels.isNotEmpty() }
        model.details(browsing.novels.single())
        val again = model.await { it.view == View.BOOK && !it.busy && it.book?.key == key }.book!!
        assertNull(model.state.value.error)
        assertEquals(3, again.chapters.size)
        assertEquals(3, again.downloaded.size)
        assertEquals("Downloaded Book", again.novel.title)
        assertEquals("Ada Author", again.novel.author)
        assertTrue(again.novel.thumbnailUrl!!.startsWith("data:image/png;base64,"))
        // The source's details still fill what the book did not give.
        assertEquals("About", again.novel.description)
        assertEquals(1, calls())
    }

    @Test
    fun aQueuedChapterOfAWholeBookFailsAndAsksForTheBookAgain() = opened { model, library ->
        val key = pulled(model, library)
        model.listChapters(key, retry = true)
        val last = model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }.book!!.chapters[2].url
        model.deleteDownloads(listOf(last))
        model.await { !it.busy && it.book?.downloaded?.contains(last) == false }
        model.downloadChapters(listOf(last))
        model.await { !it.busy }
        model.startDownloads()
        val entry = withTimeout(10_000) {
            while (library.downloadQueue(0, null, true).items.none { it.status == QueuedDownloadStatus.FAILED }) delay(50)
            library.downloadQueue(0, null, true).items.single { it.key == ChapterKey(key, last) }
        }
        assertEquals("Refresh this book to download it again from its source", entry.error)
        // The book is not downloaded once per chapter.
        assertEquals(1, calls())
        assertTrue(library.downloaded(ChapterKey(key, last)) == null)
    }

    // ---- A book that an earlier version numbered ----

    private suspend fun numbered(model: ReaderModel, library: LocalLibrary, titles: List<String> = listOf("One", "Two", "Three")): Pair<NovelKey, NumberedBook> {
        val key = NovelKey(sourceId, "/book")
        val pages = listOf(BookPage("Half title", text = false)) + titles.map { BookPage(it) }
        val book = NumberedBook(pages, temp.newFile().toPath())
        with(NumberedBook) { library.storeNumbered(key, book) }
        model.publishSyncedLibrary()
        model.await { state -> state.library.any { it.key == key } }
        return key to book
    }

    @Test
    fun openingABookFromAnEarlierVersionGivesItsChaptersTheirAddresses() = opened { model, library ->
        val (key, book) = numbered(model, library)
        library.markChapters(listOf(ChapterKey(key, "/book/0")), true, 5L)
        model.openSaved(library.book(key)!!)
        val opened = model.await { it.view == View.BOOK && !it.busy }
        assertNull(opened.error)
        assertEquals(book.addresses, opened.book!!.chapters.map { it.url })
        assertEquals("What was read, and the heading before it", setOf("One", "Half title"), opened.book!!.read())
        assertEquals(book.addresses, opened.library.single { it.key == key }.chapters.map { it.url })
        assertEquals(0, calls())
        model.read(opened.book!!.chapters[2])
        assertEquals(book.addresses[2], model.await { it.view == View.READER && !it.busy }.chapter?.url)
    }

    @Test
    fun whatTheWindowListsByAnOldNumberOpensItsChapter() = opened { model, library ->
        val (key, book) = numbered(model, library)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, "/book/1"), "Book", "Two"), 5L)
        model.showHistory()
        val entry = model.await { it.view == View.HISTORY && !it.busy && it.history.isNotEmpty() }.history.single()
        assertEquals("/book/1", entry.chapter.key.url)
        model.readHistory(entry)
        val reader = model.await { it.view == View.READER && !it.busy }
        assertNull(reader.error)
        assertEquals("Two", reader.chapter?.name)
        assertEquals(book.addresses[2], reader.chapter?.url)
    }

    @Test
    fun theBackgroundMovesABookOnItsPageButNotTheOneInTheReader() = opened { model, library ->
        val (key, book) = numbered(model, library)
        val other = NovelKey(sourceId, "/other")
        with(NumberedBook) { library.storeNumbered(other, book) }
        // As an earlier version left the window: the book's page, with the numbers.
        fun number() = library.readSourceMove(key).let { move -> library.applySourceMove(checkNotNull(move)) { true } }
        assertEquals(false, number())
        library.extensionWrite { it.execute("UPDATE epub_moves SET attempts = 3") }
        model.openSaved(library.book(key)!!)
        val page = model.await { it.view == View.BOOK && !it.busy }
        assertEquals("/book/1", page.book!!.chapters[1].url)
        model.read(page.book!!.chapters[1])
        val reader = model.await { it.view == View.READER && !it.busy }
        assertEquals("/book/1", reader.chapter?.url)
        library.extensionWrite { it.execute("DELETE FROM epub_moves") }
        model.moveSourceBooks()
        assertTrue(library.hasLastingChapters(other))
        assertEquals("The open book waits", false, library.hasLastingChapters(key))
        assertEquals("/book/1", model.state.value.chapter?.url)
        model.back()
        model.await { it.view == View.BOOK && !it.busy }
        model.moveSourceBooks()
        val moved = model.await { !it.busy }
        assertEquals(View.BOOK, moved.view)
        assertEquals(book.addresses, moved.book!!.chapters.map { it.url })
        // A list that has other addresses takes no command from before.
        assertTrue(moved.chapterRevision > page.chapterRevision)
    }

    @Test
    fun theOpenChapterFollowsTheFileThatIsDownloadedAgain() = opened { model, library ->
        val (key, book) = numbered(model, library)
        library.extensionWrite { it.execute("INSERT INTO epub_moves SELECT storedAs, 3 FROM novel_files") }
        model.openSaved(library.book(key)!!)
        val page = model.await { it.view == View.BOOK && !it.busy }
        model.read(page.book!!.chapters[1])
        val before = model.await { it.view == View.READER && !it.busy }
        assertEquals("/book/1", before.chapter?.url)
        serve(Files.readAllBytes(book.path))
        model.refreshBook()
        val after = model.await { !it.busy && it.chapter?.url == book.addresses[2] }
        assertNull(after.error)
        assertEquals(View.READER, after.view)
        assertEquals("Two", after.chapter?.name)
        assertEquals(before.pages.map { it.content }.filterIsInstance<PageContent.Text>().map { it.text },
            after.pages.map { it.content }.filterIsInstance<PageContent.Text>().map { it.text })
        assertEquals(1, calls())
    }

    @Test
    fun pausedEpubOffersDownloadsAndNeverClaimsToBeLoading() = opened { model, library ->
        val key = pulled(model, library)
        model.pauseDownloads(true)
        model.listChapters(key, retry = true)
        val listing = checkNotNull(model.clientState().chapterListing[key])
        assertEquals("queue.paused", listing.waiting)
        assertTrue(!listing.loading)
        assertEquals(0, calls())
        model.offline(true)
        model.await { it.offline }
        assertEquals("queue.offline", model.clientState().chapterListing[key]?.waiting)
        model.cancelAllDownloads()
        assertTrue(library.novelQueue(key).isEmpty())
    }

    @Test
    fun timedOutMirrorIsQueuedOutsideBusyAndCanBeRetriedOrCancelled() = opened { model, library ->
        val key = pulled(model, library)
        System.getProperties()[BYTES] = "timeout"
        model.refreshBook()
        model.await { !it.busy && it.error == "timeout" }
        val failed = withTimeout(5000) {
            while (library.novelQueue(key).singleOrNull()?.status != QueuedDownloadStatus.FAILED) delay(10)
            library.novelQueue(key).single()
        }
        assertEquals(SOURCE_EPUB, failed.key.url)
        assertEquals("timeout", failed.error)
        model.showDownloads()
        model.await { !it.busy && it.view == View.DOWNLOADS }
        model.openDownloadChapters(setOf(key))
        assertEquals(SOURCE_EPUB, model.clientState().downloads!!.single().chapters!!.single().name)
        model.pauseDownloads(true)
        model.retryQueuedDownload(failed.id)
        assertEquals(QueuedDownloadStatus.QUEUED, library.novelQueue(key).single().status)
        model.cancelQueuedDownload(failed.id)
        assertTrue(library.novelQueue(key).isEmpty())
        assertEquals(1, calls())
    }

    @Test
    fun aCorruptFileIsReportedAndStoresNothing() = opened { model, library ->
        val key = pulled(model, library)
        serve("not a zip at all".toByteArray())
        val staged = stagedFiles()
        model.listChapters(key, retry = true)
        val failed = model.await { it.chapterListing[key]?.let { l -> !l.loading && l.error != null } == true }
        assertEquals("invalid_epub", failed.chapterListing[key]!!.error)
        assertTrue(library.book(key)!!.chapters.isEmpty())
        assertEquals(staged, stagedFiles())
        // Try again, with a good file this time.
        serve(book())
        model.listChapters(key, retry = true)
        model.await { it.book?.chapters?.size == 3 && key !in it.chapterListing }
    }

    @Test fun epubAcceptsTheLockerLimitWhileTxtKeepsItsOwnLimit() {
        val data = book()
        val file = temp.newFile("large.epub")
        val limit = io.grimoire.reading.sync.LocalBooks.MAX_FILE_SIZE
        // Self-extracting ZIP layout with a sparse prefix. No large array in the fixture.
        java.io.RandomAccessFile(file, "rw").use {
            it.seek(limit - data.size)
            it.write(data)
            assertEquals(3, parseLocalBook(file.toPath()).chapters.size)
            it.setLength(limit + 1)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parseLocalBook(file.toPath()) }
        }
        val text = temp.newFile("large.txt")
        java.io.RandomAccessFile(text, "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parseLocalBook(text.toPath()) }
    }

    @Test fun sharedOriginalSurvivesDeletingOnlyTheSourceDownload() {
        val path = temp.newFile("shared.epub").toPath()
        Files.write(path, book())
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val imported = library.importLocalBook(parseLocalBook(path), 1L)
            val key = LibraryRows(library).save(Book(1))
            library.keepSourceEpub(key, path, "Book", 2L)
            val first = ChapterKey(key, library.book(key)!!.chapters.first().url)
            library.markChapters(listOf(first), true, 3L)
            assertTrue(library.importedOriginal(imported.key) != library.sourceOriginal(key))
            library.deleteSourceDownload(key)
            assertNotNull(library.importedOriginal(imported.key))
            assertNull(library.sourceOriginal(key))
            val kept = library.book(key)!!
            assertTrue(kept.downloaded.isEmpty())
            assertTrue(first.url in kept.readChapters)
            assertEquals(3, kept.chapters.size)
        }
    }

    @Test
    fun emptyDamagedAndChapterlessFilesAreRejectedBeforeStoring() {
        fun rejected(bytes: ByteArray): String = try {
            parseSourceEpub(bytes, "/book", "Book")
            fail("Expected a rejection")
            ""
        } catch (expected: IllegalArgumentException) {
            expected.message!!
        }
        assertTrue(rejected(ByteArray(0)).isNotEmpty())
        assertEquals("The source's file is not a valid EPUB", rejected(ByteArray(32 * 1024 * 1024 + 1)))
        assertEquals("The book contains no readable chapters", rejected(book(chapters = listOf("Blank" to ""))))
        val otherArchive = java.io.ByteArrayOutputStream().also { bytes ->
            java.util.zip.ZipOutputStream(bytes).use {
                it.putNextEntry(java.util.zip.ZipEntry("notes.txt"))
                it.closeEntry()
            }
        }.toByteArray()
        assertEquals("The source's file is not a valid EPUB", rejected(otherArchive))
        // A small file that unpacks past the limit (a zip bomb) is refused while it is read.
        val bomb = book(chapters = listOf("Big" to "<p>${"a".repeat(33 * 1024 * 1024)}</p>"))
        assertTrue(bomb.size < 1024 * 1024)
        assertEquals("EPUB document exceeds 16 MB", rejected(bomb))
    }

    /** The numbers of an EPUB are of the app that wrote the backup, and those of a website are its own. The installed source knows. */
    @Test
    fun aRestoredBackupAsksTheInstalledSourceWhetherItsBooksAreEpubs() {
        for (epub in listOf(true, false)) opened({ if (epub) fixture(it) else siteFixture(it) }) { model, library ->
            assertEquals(epub, model.state.value.sources.single { it.sourceId == sourceId }.epub)
            val key = NovelKey(sourceId, "/serial")
            // As the apps numbered an EPUB for the website, and with a date they never gave for the EPUB.
            val chapters = List(3) { org.json.JSONObject().put("url", "/serial/$it").put("name", "Part $it").put("chapterNumber", it + 1).put("uploadDate", if (epub) 9L else 0L).put("read", it == 1) }
            val file = temp.newFile().toPath()
            Files.writeString(file, org.json.JSONObject().put("version", 2).put("createdAt", 1L).put("appVersionName", "0.1.0-beta.425")
                .put("novels", org.json.JSONArray().put(org.json.JSONObject().put("sourceId", key.sourceId).put("url", key.url).put("title", "Serial")
                    .put("favorite", true).put("chapters", org.json.JSONArray(chapters)))).toString())
            model.restoreBackup(file)
            model.await { it.backupNotice?.startsWith("Restored") == true }
            val restored = library.book(key)!!
            assertEquals("$epub", if (epub) listOf(0, 1, 2) else listOf(null, null, null), restored.chapters.map { chapterPlaceOf(it.url)?.second })
            assertEquals(setOf("Part 1"), restored.read())
        }
    }

    @Test
    fun aLibraryUpdateLeavesTheBookAloneAndNeverDownloadsIt() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val downloads = AtomicInteger()
            val source = object : EpubSource {
                override val name = "Book"
                override val lang = Language.EN
                override suspend fun getNovelDetails(novel: Novel) = error("Not asked")
                override suspend fun getEpub(novel: Novel): ByteArray = book().also { downloads.incrementAndGet() }
            }
            val key = NovelKey(sourceId, "/book")
            library.remember(key, Novel("/book", "Book", Language.EN), emptyList())
            library.favorite(key, true)
            library.setUpdateIssue(key, "Book", UpdateIssueSeverity.WARNING, ISSUE_SOURCE_MISSING)
            val updater = LibraryUpdater(library) { source }
            val summary = updater.run(listOf(library.book(key)!!), 2, { _, _, _ -> }, { _, _ -> })
            assertEquals(0, summary.newChapters)
            assertEquals(0, summary.errors)
            assertEquals(RefreshOutcome.Skipped, updater.refreshOne(key))
            assertEquals(0, downloads.get())
            // A stale issue from before the source was installed is cleared.
            assertTrue(library.updateIssues().isEmpty())

            // Stored once, the book's chapters are not news either.
            val (epub, chapters) = parseSourceEpub(source.getEpub(library.book(key)!!.novel), key.url, "Book")
            val stored = library.storeSourceEpub(key, epub, chapters, 5_000L)!!
            assertEquals(3, stored.chapters.size)
            assertTrue(library.libraryUpdates().isEmpty())
            assertEquals(RefreshOutcome.Skipped, updater.refreshOne(key))
            assertEquals(3, library.book(key)!!.chapters.size)
            assertNotNull(library.downloaded(ChapterKey(key, "/book/0")))
        }
    }

    @Test
    fun aBookWithoutASourceCoverTakesTheEpubCover() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val key = NovelKey(sourceId, "/book")
            library.remember(key, Novel("/book", "Listed", Language.EN), emptyList())
            val (epub, chapters) = parseSourceEpub(book(), key.url, "Listed")
            val stored = library.storeSourceEpub(key, epub, chapters, 1L)!!
            assertTrue(stored.novel.thumbnailUrl!!.startsWith("data:image/png;base64,"))
            // A cover the source shows is kept.
            library.remember(key, stored.novel.copy(thumbnailUrl = "https://example.test/cover.jpg"), stored.chapters)
            val again = library.storeSourceEpub(key, epub, chapters, 2L)!!
            assertEquals("https://example.test/cover.jpg", again.novel.thumbnailUrl)
            // Not stored: nothing to fill in.
            assertNull(library.storeSourceEpub(NovelKey(sourceId, "/other"), epub, chapters, 3L))
        }
    }

    @Test
    fun theEpubLanguageReplacesTheStoredOneOnlyWhenItGivesOne() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val key = NovelKey(sourceId, "/book")
            library.remember(key, Novel("/book", "Listed", Language.EN), emptyList())
            val (french, frenchChapters) = parseSourceEpub(book(language = "fr"), key.url, "Listed")
            assertEquals(Language.FR, library.storeSourceEpub(key, french, frenchChapters, 1L)!!.novel.language)
            library.remember(key, library.book(key)!!.novel.copy(language = Language.EN), library.book(key)!!.chapters)
            val (unknown, chapters) = parseSourceEpub(book(language = null), key.url, "Listed")
            assertEquals(Language.UNKNOWN, unknown.language)
            assertEquals(Language.EN, library.storeSourceEpub(key, unknown, chapters, 2L)!!.novel.language)
        }
    }

    internal companion object {
        const val DETAILS = "epubsource.test.details"
        const val LISTING = "epubsource.test.listing"
        const val CALLS = "epubsource.test.calls"
        const val BYTES = "epubsource.test.bytes"
        const val ASKED = "epubsource.test.asked"
        const val PKG = "io.grimoire.extension.epubsourcefixture"
        val CHAPTERS = listOf("Opening" to "<p>It began.</p>", "The Cat" to """<p>A cat appeared.</p><img src="images/art.png"/>""",
            "Closing" to "<p>It ended.</p>")

        fun png(): ByteArray {
            val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, 0xFF0000) }
            return ByteArrayOutputStream().also { check(ImageIO.write(image, "png", it)) }.toByteArray()
        }

        /** An EPUB 3 with [chapters] (title to body), a nav document and a cover. */
        fun book(chapters: List<Pair<String, String>> = CHAPTERS, language: String? = "en"): ByteArray = epub { entry ->
            val items = chapters.indices.joinToString("") { """<item id="c$it" href="c$it.xhtml"/>""" }
            val spine = chapters.indices.joinToString("") { """<itemref idref="c$it"/>""" }
            entry("OPS/book.opf", """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <metadata><dc:title>Downloaded Book</dc:title><dc:creator>Ada Author</dc:creator>${language?.let { "<dc:language>$it</dc:language>" }.orEmpty()}</metadata>
                  <manifest><item id="nav" href="nav.xhtml" properties="nav"/>$items
                  <item id="art" href="images/art.png" properties="cover-image"/></manifest>
                  <spine>$spine</spine>
                </package>
            """.trimIndent().toByteArray())
            val links = chapters.withIndex().joinToString("") { (i, c) -> """<li><a href="c$i.xhtml">${c.first}</a></li>""" }
            entry("OPS/nav.xhtml", """<html><body><nav epub:type="toc"><ol>$links</ol></nav></body></html>""".toByteArray())
            chapters.forEachIndexed { i, (title, body) ->
                entry("OPS/c$i.xhtml", "<html><body><h1>$title</h1>$body</body></html>".toByteArray())
            }
            entry("OPS/images/art.png", png())
        }

        fun epub(entries: ((String, ByteArray) -> Unit) -> Unit): ByteArray = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                fun entry(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                    zip.write(bytes)
                    zip.closeEntry()
                }
                entry("META-INF/container.xml",
                    """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>""".toByteArray())
                entries(::entry)
            }
        }.toByteArray()

        /** A source of the same package that has chapters on a website. */
        fun siteFixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "SiteSource", """
            package $PKG;
            import java.util.List;
            import io.grimoire.api.model.lang.Language;
            import io.grimoire.api.model.novel.*;
            import io.grimoire.api.source.SourceInfo;
            import io.grimoire.api.source.feature.PopularSource;
            import kotlin.coroutines.Continuation;

            @SourceInfo(name = "Site Fixture", lang = Language.EN, baseUrl = "https://example.test")
            public final class SiteSource implements PopularSource {
                public String getName() { return "Site Fixture"; }
                public Language getLang() { return Language.EN; }
                public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) { return List.of(); }
                public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
            }
        """.trimIndent())

        /** Hands out the bytes the test put in [BYTES], counting each download in [CALLS]. */
        fun fixture(directory: Path): Path = sourceFixtureManifest(directory, PKG, "BookSource", """
            package $PKG;
            import java.util.List;
            import java.util.concurrent.atomic.AtomicInteger;
            import io.grimoire.api.model.lang.Language;
            import io.grimoire.api.model.novel.*;
            import io.grimoire.api.source.SourceInfo;
            import io.grimoire.api.source.epub.EpubSource;
            import io.grimoire.api.source.feature.PopularSource;
            import kotlin.coroutines.Continuation;

            @SourceInfo(name = "Book Fixture", lang = Language.EN, baseUrl = "https://example.test")
            public final class BookSource implements PopularSource, EpubSource {
                public String getName() { return "Book Fixture"; }
                public Language getLang() { return Language.EN; }
                public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) {
                    if (page == 1 && System.getProperty("$LISTING") != null)
                        return List.of(new Novel(System.getProperty("$LISTING"), "Listed", Language.EN, "https://example.test/cover.png", "Them", "About", List.of(), NovelStatus.COMPLETED));
                    return page == 1 ? List.of(new Novel("/book", "Listed", Language.EN)) : List.of();
                }
                public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) {
                    ((AtomicInteger) System.getProperties().get("$DETAILS")).incrementAndGet();
                    String url = novel.getUrl().startsWith("https://") ? novel.getUrl() : "https://example.test" + novel.getUrl();
                    return new Novel(url, "Listed", Language.EN, null, "Them", "About", List.of(), NovelStatus.COMPLETED);
                }
                public Object getEpub(Novel novel, Continuation<? super byte[]> completion) {
                    ((AtomicInteger) System.getProperties().get("$CALLS")).incrementAndGet();
                    System.getProperties().put("$ASKED", novel.getUrl());
                    if ("timeout".equals(System.getProperties().get("$BYTES")))
                        throw new RuntimeException(new java.net.SocketTimeoutException());
                    return (byte[]) System.getProperties().get("$BYTES");
                }
            }
        """.trimIndent())
    }
}
