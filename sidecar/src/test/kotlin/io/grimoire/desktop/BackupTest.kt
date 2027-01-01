package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.DownloadCommit
import io.grimoire.reading.storage.DownloadRepository
import io.grimoire.reading.state.ReadingCompletionInput
import io.grimoire.reading.state.ReadingStateFacade
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

class BackupTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val key = NovelKey(2131674332640181973L, "https://example.com/novel/7")

    private fun chapters(count: Int) = (1..count).map {
        Chapter("/c/$it", "Chapter $it", uploadDate = it * 1000L, chapterNumber = it.toFloat())
    }

    private fun novel(title: String = "Seven Seas") = Novel(
        url = key.url, title = title, language = Language.EN, author = "A. Writer",
        thumbnailUrl = "https://example.com/c.jpg", status = NovelStatus.ONGOING,
        genres = listOf("Fantasy", "Action"), initialized = true,
    )

    /** The shape Android's BackupManager writes (BackupFile version 2), gzipped. */
    private fun androidBackup(dir: Path, version: Int = 2): Path {
        val json = """
        {"version":$version,"createdAt":1700000000000,"appVersionCode":10006415,"appVersionName":"1.0.6-beta.415",
         "categories":[{"name":"Default","order":0,"isDefault":true,"isHidden":false},
                       {"name":"Cultivation","order":1,"isDefault":false,"isHidden":false}],
         "repos":[{"name":"Community","indexUrl":"https://repo.example/index.json","enabled":true,"addedAt":1}],
         "preferences":[{"key":"reader_font_size","type":"i","value":"25"},
                        {"key":"reader_color_theme","type":"s","value":"SEPIA"},
                        {"key":"source.fixture.secret","type":"s","value":"keep-out"}],
         "nuBookmarks":[],
         "novels":[
          {"sourceId":${key.sourceId},"url":"${key.url}","title":"Seven Seas","thumbnailUrl":"https://example.com/c.jpg",
           "author":"天运老猫","description":"Line<br>two","genres":"Fantasy, Action","status":1,"favorite":true,
           "lastUpdated":1690000000000,"chapterSortOrder":1,"categoryName":"Cultivation","lastReadAt":1695000000000,
           "rating":4.5,"ratingCount":10,"userRating":8,"notifyOnNewChapters":true,"language":"English",
           "readerTextAlign":4,"overrideTitle":"My Title","overrideStatus":2,
           "chapters":[
             {"url":"/c/1","name":"Chapter 1","uploadDate":1000,"chapterNumber":1.0,"read":true,"readProgress":1.0},
             {"url":"/c/2","name":"Chapter 2","uploadDate":2000,"chapterNumber":2.0,"read":true,"readProgress":1.0,
              "readAnchorItemIndex":3,"readAnchorItemOffset":10,"firstReadAt":5},
             {"url":"/c/3","name":"Chapter 3","uploadDate":3000,"chapterNumber":3.0,"read":false,"readProgress":0.4,
              "readAnchorItemIndex":2,"readAnchorItemOffset":45}]},
          {"sourceId":0,"url":"local://book.epub","title":"Imported","favorite":true,"chapters":[]}
         ],
         "unknownFutureField":{"x":1}}
        """.trimIndent()
        val file = dir.resolve("android_backup.json.gz")
        GZIPOutputStream(Files.newOutputStream(file)).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return file
    }

    @Test
    fun readsAndroidBackup() {
        val contents = readBackup(androidBackup(temp.newFolder().toPath()))
        assertEquals(2, contents.version)
        assertEquals(2, contents.novels.size)
        val n = contents.novels.first()
        assertEquals(key, n.key)
        assertEquals("天运老猫", n.novel.author)
        assertEquals(listOf("Fantasy", "Action"), n.novel.genres)
        assertEquals(NovelStatus.entries[1], n.novel.status)
        assertEquals(Language.EN, n.novel.language)
        assertEquals(setOf("/c/1", "/c/2"), n.readChapters)
        assertEquals(3, n.chapters.size)
        assertEquals(ChapterSort.NUMBER_DESC, n.chapterSortOrder)
        assertEquals(ReaderTextAlign.JUSTIFY, n.readerTextAlign)
        assertEquals("My Title", n.overrides.title)
        assertEquals(NovelStatus.entries[2], n.overrides.status)
        assertEquals("Cultivation", n.categoryName)
        assertEquals(listOf("https://repo.example/index.json"), contents.repositories.map { it.indexUrl })
    }

    @Test
    fun refusesNewerBackupFormat() {
        val failure = runCatching { readBackup(androidBackup(temp.newFolder().toPath(), version = 3)) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("newer Grimoire"))
    }

    @Test
    fun restoreRoundTripsPartialProgressAndAndroidReaderSettings() {
        val dir = temp.newFolder().toPath()
        val contents = readBackup(androidBackup(dir))
        val output = dir.resolve("desktop_backup.json.gz")
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val result = lib.restoreBackup(contents, 1L)
            assertEquals(RestoredLibrary(setOf(key), 1, 2, 1), result)
            assertEquals(RestoredLibrary(setOf(key), 0, 0, 1), lib.restoreBackup(contents, 2L))
        }
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val book = lib.allBooks().single()
            assertEquals("/c/3", book.resumeChapter()?.url)
            assertEquals(PortableChapterProgress(0.4, 2, 45), book.portableProgress["/c/3"])
            assertEquals(setOf("/c/1", "/c/2"), book.readChapters)
            assertEquals(25, lib.readerSettings().fontSize)
            assertEquals(ReaderColorTheme.SEPIA, lib.readerSettings().colorTheme)
            writeBackup(output, listOf(book), lib.categories(), emptyList(), "test", 3L, lib.readerSettings())
        }
        val restored = readBackup(output)
        assertEquals(contents.novels.first().progress, restored.novels.single().progress)
        assertEquals("/c/3", restored.novels.single().resumeChapterUrl)
        assertTrue(restored.readerPreferences.contains(BackupPreference("reader_font_size", "i", "25")))
        assertTrue(restored.readerPreferences.none { it.key.startsWith("source.") })
    }

    @Test
    fun newerAndroidProgressResumesItsChapterWithoutReplacingTheLocalPosition() {
        val dir = temp.newFolder().toPath()
        val backup = readBackup(androidBackup(dir))
        val entry = backup.novels.first()
        LocalLibrary(dir.resolve("lib")).use { lib ->
            lib.remember(key, novel(), chapters(4))
            lib.updateBookMetadata(key) { it.copy(resumeChapterUrl = "/c/2", lastReadAt = entry.lastReadAt - 1) }
            lib.position(ChapterKey(key, "/c/2"), paragraph = 1, offset = 15)
            lib.flush()

            lib.restoreBackup(backup, entry.lastReadAt + 1)
            val restored = checkNotNull(lib.book(key))
            assertEquals("/c/3", restored.resumeChapter()?.url)
            assertEquals(ReadPosition("/c/2", 1, 15), restored.position)
            assertEquals(PortableChapterProgress(0.4, 2, 45), restored.portableProgress["/c/3"])

            val older = entry.copy(resumeChapterUrl = "/c/4", lastReadAt = entry.lastReadAt - 2)
            lib.restoreBackup(backup.copy(novels = listOf(older)), entry.lastReadAt + 2)
            assertEquals("/c/3", lib.book(key)?.resumeChapter()?.url)
        }
    }

    @Test
    fun restoreChoosesTheNewerAnchorIndependentlyOfCompletion() = runBlocking {
        val dir = temp.newFolder().toPath()
        val backup = readBackup(androidBackup(dir))
        val entry = backup.novels.first()
        val chapter = ChapterKey(key, "/c/3")
        val pages = listOf("Earlier", " ", "Later").mapIndexed { index, text -> NovelPage(index, PageContent.Text(text)) }
        val projection = ReadingProjection.create(chapter, pages, pages.mapIndexed(::ProjectedPage))
        LocalLibrary(dir.resolve("lib")).use { lib ->
            lib.remember(key, novel(), chapters(4))
            val downloads = DownloadRepository(DesktopDownloadDao(lib))
            assertTrue(downloads.commit(checkNotNull(downloads.claim(chapter)), pages) is DownloadCommit.Committed)
            lib.updateBookMetadata(key) { it.copy(resumeChapterUrl = chapter.url, lastReadAt = entry.lastReadAt - 1) }
            lib.position(chapter, paragraph = 0, offset = 15, portable = PortableChapterProgress(0.1, 1, 0))
            val observation = checkNotNull(lib.readObserved(chapter).observation)
            val session = checkNotNull(lib.registerReadingSession(observation, checkNotNull(projection.document)) {})
            val anchor = checkNotNull(projection.capture(0))
            assertTrue(lib.commitReadingCheckpoint(CheckpointCommand(session, 1, anchor)) {} is CheckpointCommit.Committed)
            assertEquals(anchor, lib.readReadingCheckpoint(chapter))

            val older = entry.copy(lastReadAt = entry.lastReadAt - 2,
                progress = mapOf(chapter.url to PortableChapterProgress(0.9, 2, 0)))
            lib.restoreBackup(backup.copy(novels = listOf(older)), entry.lastReadAt + 1)
            val kept = checkNotNull(lib.book(key))
            assertEquals(anchor, lib.readReadingCheckpoint(chapter))
            assertEquals(ReadPosition(chapter.url, 0, 15), kept.position)
            assertEquals(PortableChapterProgress(0.9, 1, 0), kept.portableProgress[chapter.url])
            assertEquals(LegacyReaderViewport(0, 15), kept.resumeViewport(chapter.url, pages))

            lib.restoreBackup(backup, entry.lastReadAt + 1)
            val restored = checkNotNull(lib.book(key))
            assertEquals(chapter.url, restored.resumeChapter()?.url)
            assertEquals(ReadPosition(chapter.url, 2, 0, portableFallback = true), restored.position)
            assertNull(lib.readReadingCheckpoint(chapter))
            assertEquals(0.9, checkNotNull(restored.portableProgress[chapter.url]).fraction, 0.0)
            assertEquals(LegacyReaderViewport(2, 0), restored.resumeViewport(chapter.url, pages))
        }
    }

    @Test
    fun legacyDesktopBackupCountsOnlyVisiblePagesInAndroidAnchor() {
        val dir = temp.newFolder().toPath()
        val output = dir.resolve("legacy.json.gz")
        val chapter = ChapterKey(key, "/c/1")
        val pages = listOf("A", " ", "B", "C").mapIndexed { index, text -> NovelPage(index, PageContent.Text(text)) }
        LocalLibrary(dir.resolve("lib")).use { lib ->
            lib.remember(key, novel(), chapters(1))
            lib.position(chapter, paragraph = 2, offset = 15)
            lib.flush()
            writeBackup(output, lib.allBooks(), lib.categories(), emptyList(), "test", 10L, readPages = { requested ->
                assertEquals(chapter, requested)
                pages
            })
        }
        val progress = checkNotNull(readBackup(output).novels.single().progress[chapter.url])
        assertEquals(2, progress.index)
        assertEquals(LegacyReaderViewport(2, 0), progress.toDesktopViewport(pages))
    }

    @Test
    fun androidViewportSkipsBlankBlocksAndDoesNotReuseAndroidPixels() {
        val content = listOf(PageContent.Text("Before"), PageContent.Text(" "),
            PageContent.Image("https://example.test/illustration.png"), PageContent.Text("After"))
        val pages = content.mapIndexed(::NovelPage)
        assertEquals(LegacyReaderViewport(2, 0), PortableChapterProgress(0.5, 2, 100).toDesktopViewport(pages))
        assertEquals(LegacyReaderViewport(3, 0), PortableChapterProgress(1.0, null, null).toDesktopViewport(pages))
        val merged = PortableChapterProgress(0.1, null, null).withCompletionAtLeast(1.0)
        assertEquals(1.0, merged.fraction, 0.0)
        assertEquals(LegacyReaderViewport(0, 0), merged.toDesktopViewport(pages))
    }

    @Test
    fun reassigningPrivateBookToDifferentPublicShelfKeepsItPrivate() {
        val dir = temp.newFolder().toPath()
        val contents = readBackup(androidBackup(dir))
        val novel = contents.novels.first()
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val privateShelf = BackupCategory("Private", 0, isDefault = false, isHidden = true)
            val publicShelf = BackupCategory("Public", 1, isDefault = false, isHidden = false)
            lib.restoreBackup(contents.copy(categories = listOf(privateShelf),
                novels = listOf(novel.copy(categoryName = "Private"))), 1L)
            val privateId = lib.categories().single().id
            lib.restoreBackup(contents.copy(categories = listOf(publicShelf),
                novels = listOf(novel.copy(categoryName = "Public"))), 2L)
            assertTrue(lib.categories().any { it.name == "Public" && !it.isHidden })
            assertEquals(privateId, lib.book(key)?.categoryId)
            assertEquals(setOf(key), lib.hiddenBookKeys())
        }
    }

    @Test
    fun backupIncludesAnOpenedBookBeforeScrollOrFavorite() {
        val dir = temp.newFolder().toPath()
        val file = dir.resolve("opened.json.gz")
        LocalLibrary(dir.resolve("a")).use { lib ->
            lib.remember(key, novel(), chapters(3))
            lib.selectResumeChapter(ChapterKey(key, "/c/2"))
            writeBackup(file, lib.allBooks(), lib.categories(), emptyList(), "test", 10L)
        }
        val contents = readBackup(file)
        assertFalse(contents.novels.single().favorite)
        assertEquals("/c/2", contents.novels.single().resumeChapterUrl)
        LocalLibrary(dir.resolve("b")).use { lib ->
            lib.restoreBackup(contents, 11L)
            assertEquals("/c/2", lib.book(key)?.resumeChapter()?.url)
        }
    }

    @Test
    fun failedRestoreRollsBackBooksCategoriesReadMarksAndSettings() {
        val dir = temp.newFolder().toPath()
        val contents = readBackup(androidBackup(dir))
        var fail = false
        LocalLibrary(dir.resolve("lib")) { boundary ->
            if (fail && boundary == StorageCheckpoint.BEFORE_COMMIT) error("injected restore failure")
        }.use { lib ->
            fail = true
            assertEquals("injected restore failure", runCatching { lib.restoreBackup(contents, 1L) }.exceptionOrNull()?.message)
            fail = false
            assertTrue(lib.categories().isEmpty())
            assertTrue(lib.allBooks().isEmpty())
            assertEquals(16, lib.readerSettings().fontSize)
            assertNull(lib.readReadingState(ChapterKey(key, "/c/1")))
        }
    }

    @Test
    fun hiddenCategoriesStayHiddenWhenTheyCollideWithExistingCategories() {
        val dir = temp.newFolder().toPath()
        val contents = readBackup(androidBackup(dir))
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val id = lib.ensureCategory("cultivation", hidden = false)
            val hidden = contents.copy(categories = contents.categories.map {
                if (it.name == "Cultivation") it.copy(isHidden = true) else it
            })
            lib.restoreBackup(hidden, 1L)
            lib.restoreBackup(contents, 2L)
            assertEquals(setOf(id), lib.hiddenCategoryIds())
            assertEquals(setOf(key), lib.hiddenBookKeys())
            val history = DesktopHistoryEntry(1, DesktopOpenedChapter(ChapterKey(key, "/c/3"), "Private", "Chapter 3"), 1)
            val visibleKey = NovelKey(55, "/public")
            val privateUpdate = DesktopUpdateEntry(1, ChapterKey(key, "/c/3"), "Private", "Chapter 3", 3f, 1, false, false)
            val publicUpdate = privateUpdate.copy(id = 2, key = ChapterKey(visibleKey, "/1"), novelTitle = "Public")
            val privateIssue = DesktopUpdateIssue(key, "Private", UpdateIssueSeverity.ERROR, "Failed", 1)
            val publicIssue = privateIssue.copy(key = visibleKey, novelTitle = "Public")
            val state = ReaderState(view = View.BOOK, book = lib.book(key), library = lib.saved(),
                categories = lib.categories(), history = listOf(history),
                chapterAlerts = listOf(ChapterAlert(1, key, "Private", 2, 0)),
                updates = listOf(privateUpdate, publicUpdate), updateIssues = listOf(privateIssue, publicIssue),
                libraryUpdate = LibraryUpdateProgress(1, 8, "Private", id),
                chapterDownload = ChapterDownloadProgress(key, "Private", "Chapter 3", 0, 1),
                lastLibraryUpdate = LibraryUpdateSummary(1, 8, 3, 2, 0, categoryId = id))
            val shown = state.hideShelves(lib.hiddenBookKeys(), lib.hiddenCategoryIds())
            assertEquals(View.LIBRARY, shown.view)
            assertNull(shown.book)
            assertTrue(shown.library.isEmpty())
            assertTrue(shown.history.isEmpty())
            assertTrue(shown.categories.isEmpty())
            assertTrue(shown.chapterAlerts.isEmpty())
            assertEquals(listOf(publicUpdate), shown.updates)
            assertEquals(listOf(publicIssue), shown.updateIssues)
            assertNull(shown.libraryUpdate)
            assertNull(shown.chapterDownload)
            assertNull(shown.lastLibraryUpdate)
            val publicDownload = ChapterDownloadProgress(visibleKey, "Public", "Chapter 1", 0, 1)
            assertEquals(publicDownload,
                state.copy(chapterDownload = publicDownload).hideShelves(lib.hiddenBookKeys(), lib.hiddenCategoryIds()).chapterDownload)
        }
    }

    @Test
    fun importMergesWithoutLosingLocalState() {
        val dir = temp.newFolder().toPath()
        val entry = readBackup(androidBackup(dir)).novels.first()
        LocalLibrary(dir.resolve("lib")).use { lib ->
            // This computer already has the novel with a full list, a rating and a custom author.
            lib.remember(key, novel(), chapters(10))
            lib.updateBookMetadata(key) { it.copy(userRating = 3, overrides = NovelOverrides(author = "Mine")) }
            val cat = lib.ensureCategory("Cultivation", hidden = false)
            val stored = lib.importBackupNovel(entry, cat, now = 1L)
            assertTrue(stored.favorite)
            assertEquals(10, stored.chapters.size)
            assertFalse(stored.chaptersIncomplete)
            assertEquals(8, stored.userRating)
            assertEquals("My Title", stored.overrides.title)
            assertEquals("Mine", stored.overrides.author)
            assertEquals(cat, stored.categoryId)
            assertEquals(1695000000000L, stored.lastReadAt)
            assertEquals(cat, lib.ensureCategory("cultivation", hidden = false))
        }
    }

    @Test
    fun newNovelIsIncompleteAndCompletesWithoutFeedEntries() {
        val dir = temp.newFolder().toPath()
        val entry = readBackup(androidBackup(dir)).novels.first()
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val stored = lib.importBackupNovel(entry, null, now = 1L)
            assertTrue(stored.chaptersIncomplete)
            assertEquals(3, stored.chapters.size)
            val outcome = lib.applyRefresh(key, novel(), chapters(400), requireFavorite = true, now = 2L)
            assertEquals(RefreshOutcome.Updated(0), outcome)
            val after = lib.book(key)!!
            assertFalse(after.chaptersIncomplete)
            assertEquals(400, after.chapters.size)
            assertTrue(lib.libraryUpdates().isEmpty())
            // The next refresh reports real news again.
            assertEquals(1, lib.applyRefresh(key, novel(), chapters(401), requireFavorite = true, now = 3L).newChapters)
        }
    }

    @Test
    fun truncatedFirstRefreshKeepsRestoredReadState() = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir.resolve("lib")).use { lib ->
            // 30 restored read chapters; the throttled source then returns only 5 of them.
            val restored = chapters(30)
            val entry = readBackup(androidBackup(dir)).novels.first().copy(
                chapters = restored, readChapters = restored.mapTo(HashSet()) { it.url })
            lib.importBackupNovel(entry, null, now = 1L)
            val facade = ReadingStateFacade(DesktopReadingStateDao(lib), backfill = null)
            entry.readChapters.forEach { url ->
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(key, url), 10L))?.let { facade.submit(it) }
            }
            val outcome = lib.applyRefresh(key, novel(), chapters(5), requireFavorite = true, now = 2L)
            assertEquals(RefreshOutcome.Updated(0, ISSUE_CHAPTER_LIST_CHANGED), outcome)
            val after = lib.book(key)!!
            assertEquals(30, after.readChapters.size)
            assertTrue("a later refresh must still complete the list", after.chaptersIncomplete)
        }
    }

    @Test
    fun desktopBackupRoundTripsReadStateAndMetadata() = runBlocking {
        val dir = temp.newFolder().toPath()
        val file = dir.resolve("out/grimoire_backup.json.gz")
        LocalLibrary(dir.resolve("a")).use { lib ->
            lib.remember(key, novel(), chapters(5))
            lib.favorite(key, true)
            val cat = lib.ensureCategory("Reading", hidden = true)
            lib.updateBookMetadata(key) {
                it.copy(categoryId = cat, userRating = 9, chapterSortOrder = ChapterSort.DATE_DESC,
                    overrides = NovelOverrides(title = "Renamed", genres = listOf("Sci-Fi")))
            }
            val facade = ReadingStateFacade(DesktopReadingStateDao(lib), backfill = null)
            listOf("/c/1", "/c/2").forEach { url ->
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(key, url), 10L))?.let { facade.submit(it) }
            }
            writeBackup(file, lib.allBooks(), lib.categories(), emptyList(), "test", 99L)
        }
        // Android-compatible shape.
        val root = JSONObject(String(java.util.zip.GZIPInputStream(Files.newInputStream(file)).readBytes()))
        assertEquals(2, root.getInt("version"))
        val n = root.getJSONArray("novels").getJSONObject(0)
        assertEquals(key.sourceId, n.getLong("sourceId"))
        assertEquals("Reading", n.getString("categoryName"))
        assertEquals(ChapterSort.DATE_DESC.ordinal, n.getInt("chapterSortOrder"))
        assertEquals(2, n.getJSONArray("chapters").length())

        val contents = readBackup(file)
        LocalLibrary(dir.resolve("b")).use { lib ->
            val cat = lib.ensureCategory("Reading", hidden = true)
            val entry = contents.novels.single()
            lib.importBackupNovel(entry, cat, now = 1L)
            val facade = ReadingStateFacade(DesktopReadingStateDao(lib), backfill = null)
            entry.readChapters.forEach { url ->
                facade.prepareExplicit(ReadingCompletionInput.MarkRead(ChapterKey(key, url), 10L))?.let { facade.submit(it) }
            }
            val restored = lib.book(key)!!
            assertEquals(setOf("/c/1", "/c/2"), restored.readChapters)
            assertEquals("Renamed", restored.effectiveNovel().title)
            assertEquals(listOf("Sci-Fi"), restored.effectiveNovel().genres)
            assertEquals(9, restored.userRating)
            assertEquals(cat, restored.categoryId)
            assertTrue(lib.categories().single().isHidden)
        }
    }

    @Test
    fun languageAcceptsDisplayNameCodeAndName() {
        assertEquals(Language.EN, languageOf("English"))
        assertEquals(Language.EN, languageOf("en"))
        assertEquals(Language.EN, languageOf("EN"))
        assertEquals(Language.UNKNOWN, languageOf(null))
    }

    /** The bookmarks as a backup file lists them, by slug. */
    private fun bookmarksIn(file: Path): Map<String, Map<String, Any?>> {
        val root = JSONObject(String(java.util.zip.GZIPInputStream(Files.newInputStream(file)).readBytes()))
        return root.getJSONArray("nuBookmarks").map { (it as JSONObject).toMap() }.associateBy { it["slug"] as String }
    }

    private fun bookmarkBackup(dir: Path, name: String, entries: String): Path = dir.resolve(name).also { file ->
        GZIPOutputStream(Files.newOutputStream(file)).use {
            it.write("""{"version":2,"createdAt":1,"novels":[],"nuBookmarks":[$entries]}""".toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun androidNuBookmarksSurviveRestoreRestartAndExport() {
        val dir = temp.newFolder().toPath()
        val first = bookmarkBackup(dir, "first.json.gz", """
            {"slug":"sea","url":"https://nu.example/series/sea/","title":"海 Sea","coverUrl":"https://nu.example/sea.jpg","addedAt":1700000000000},
            {"slug":"sky","url":"https://nu.example/series/sky/","title":"Sky","coverUrl":null,"addedAt":1700000000500,"laterField":{"x":1}}""")
        val second = bookmarkBackup(dir, "second.json.gz", """
            {"slug":"sky","url":"https://nu.example/series/sky/","title":"Sky, renamed","coverUrl":null,"addedAt":1700000000600},
            {"slug":"moon","url":"https://nu.example/series/moon/","title":"Moon","addedAt":1700000000700}""")
        LocalLibrary(dir.resolve("lib")).use { lib ->
            lib.restoreBackup(readBackup(first), 1L)
            lib.restoreBackup(readBackup(first), 2L)
        }
        val exported = dir.resolve("exported.json.gz")
        LocalLibrary(dir.resolve("lib")).use { lib ->
            writeBackup(exported, lib.allBooks(), lib.categories(), emptyList(), "test", 3L, nuBookmarks = lib.nuBookmarks())
            assertEquals(bookmarksIn(first), bookmarksIn(exported))
            assertEquals(listOf("sky", "sea"), lib.nuBookmarks().map { it.getString("slug") })

            // Android's merge: an entry in the backup replaces the one with its slug, and the rest stay.
            lib.restoreBackup(readBackup(second), 4L)
            assertEquals(listOf("moon", "sky", "sea"), lib.nuBookmarks().map { it.getString("slug") })
            assertEquals("Sky, renamed", lib.nuBookmarks()[1].getString("title"))
            // A backup without bookmarks removes none.
            lib.restoreBackup(readBackup(androidBackup(dir)), 5L)
            assertEquals(3, lib.nuBookmarks().size)
        }
    }

    @Test
    fun nuBookmarksAndroidCouldNotReadAreLeftOut() {
        val dir = temp.newFolder().toPath()
        val file = bookmarkBackup(dir, "bad.json.gz", """
            "text", {"slug":"no-date","url":"u","title":"t"}, {"slug":"bad-date","url":"u","title":"t","addedAt":"soon"},
            {"url":"u","title":"no slug","addedAt":1}, {"slug":"bad-cover","url":"u","title":"t","coverUrl":5,"addedAt":1},
            {"slug":"good","url":"u","title":"t","addedAt":1}""")
        assertEquals(listOf("good"), readBackup(file).nuBookmarks.map { it.getString("slug") })
    }

    @Test
    fun anAutomaticBackupRunsWhenBookmarksAreAllThereIsToSave() = runBlocking {
        val dir = temp.newFolder().toPath()
        val folder = temp.newFolder().toPath()
        val source = bookmarkBackup(dir, "source.json.gz",
            """{"slug":"sea","url":"https://nu.example/series/sea/","title":"Sea","coverUrl":null,"addedAt":1700000000000}""")
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                model.changeAutoBackupSettings { it.copy(folder = folder.toString()) }
                model.backUpNow()
                val empty = withTimeout(5_000) { model.state.first { it.lastAutoBackup != null && !it.autoBackupRunning } }
                assertTrue(checkNotNull(empty.lastAutoBackup).skipped)
                assertEquals(0, folder.toFile().list().orEmpty().size)

                model.restoreBackup(source)
                withTimeout(5_000) { model.state.first { !it.busy } }
                model.backUpNow()
                val state = withTimeout(5_000) { model.state.first { it.lastAutoBackup?.skipped == false && !it.autoBackupRunning } }
                val status = checkNotNull(state.lastAutoBackup)
                assertTrue(status.message, status.success)
                val file = folder.toFile().listFiles().orEmpty().single().toPath()
                assertEquals(bookmarksIn(source), bookmarksIn(file))
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun theAppsOwnBackupWritesRestoredNuBookmarks() = runBlocking {
        val dir = temp.newFolder().toPath()
        val source = bookmarkBackup(dir, "source.json.gz",
            """{"slug":"sea","url":"https://nu.example/series/sea/","title":"Sea","coverUrl":null,"addedAt":1700000000000}""")
        LocalLibrary(dir.resolve("lib")).use { lib ->
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                model.restoreBackup(source)
                withTimeout(5_000) { model.state.first { !it.busy } }
                val out = dir.resolve("out.json.gz")
                model.createBackup(out)
                assertNull(withTimeout(5_000) { model.state.first { !it.busy } }.error)
                assertEquals(bookmarksIn(source), bookmarksIn(out))
            } finally {
                model.close()
            }
        }
    }

    @Test fun backupCountsOnlyBooksRestorableWithoutOriginalFiles() = runBlocking {
        val dir = temp.newFolder().toPath()
        for (mixed in listOf(false, true)) {
            val lib = LocalLibrary(dir.resolve("lib-$mixed"))
            val local = key.copy(sourceId = ANDROID_LOCAL_SOURCE_ID)
            lib.remember(local, novel(), chapters(2))
            lib.favorite(local, true)
            if (mixed) {
                lib.remember(key, novel(), chapters(2))
                lib.favorite(key, true)
            }
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                val out = dir.resolve("out-$mixed.json.gz")
                model.createBackup(out)
                val state = withTimeout(5_000) { model.state.first { !it.busy } }
                assertNull(state.error)
                assertEquals(if (mixed) 1 else 0, state.backupMergeable)
                assertEquals(1, state.backupImports)
                assertEquals(if (mixed) 2 else 1, readBackup(out).novels.size)
            } finally {
                model.close()
            }
        }
    }
}
