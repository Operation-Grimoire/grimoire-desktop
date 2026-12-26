package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.sql.DriverManager

/**
 * An older desktop keyed a novel added from Browse by the URL its source's details gave, such as
 * NovelBuddy's `https://novelbuddy.me/<slug>` for the listed `/<slug>` Android keys it by. That copy
 * folds into the listing's key, with everything kept for it.
 */
class NovelRespellingTest {
    @get:Rule val temp = TemporaryFolder()

    private val source = 17L
    private val listing = NovelKey(source, "/n/1")
    private val inFull = NovelKey(source, "https://site.test/n/1")
    private val hourAgo = System.currentTimeMillis() - 3_600_000
    private fun chapters(vararg n: Int) = n.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }

    @Test
    fun anAbsoluteUrlSpellsOutOnlyItsOwnRootRelativePath() {
        assertTrue(isAbsoluteSpellingOf("https://novelbuddy.me/slug", "/slug"))
        assertTrue(isAbsoluteSpellingOf("http://site.test:8080/a/b?x=1#y", "/a/b?x=1#y"))
        assertTrue(isAbsoluteSpellingOf("HTTPS://Site.test/a", "/a"))
        // Not the same page, not a path from the root, or not an http(s) address.
        assertFalse(isAbsoluteSpellingOf("https://site.test/a/", "/a"))
        assertFalse(isAbsoluteSpellingOf("https://site.test/a", "a"))
        assertFalse(isAbsoluteSpellingOf("https://site.test//a", "//a"))
        assertFalse(isAbsoluteSpellingOf("https://site.test", ""))
        assertFalse(isAbsoluteSpellingOf("https://site.test?a", "?a"))
        assertFalse(isAbsoluteSpellingOf("ftp://site.test/a", "/a"))
        assertFalse(isAbsoluteSpellingOf("/a", "/a"))
        assertFalse(isAbsoluteSpellingOf("epub:sha256:ab/a", "/a"))
    }

    @Test
    fun onlyAnAbsoluteKeyWithItsRelativeTwinStoredIsRespelled() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        val other = NovelKey(source + 1, "/n/1")
        for (key in listOf(listing, inFull, NovelKey(source, "https://site.test/n/2"), NovelKey(source + 1, "https://site.test/n/1"),
            NovelKey(source, "http://site.test/n/1"), NovelKey(ANDROID_LOCAL_SOURCE_ID, "https://site.test/n/1"))) {
            library.remember(key, Novel(key.url, "Title", Language.EN), chapters(1))
        }
        assertNull(library.book(other))
        // Another source's novel, and a book with no twin, stay as they are.
        assertEquals(
            mapOf(inFull to listing, NovelKey(source, "http://site.test/n/1") to listing),
            library.respelledBooks(),
        )
    }

    @Test
    fun aBookAloneMovesWithEverythingKeptForIt() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        val rows = LibraryRows(library)
        library.remember(inFull, Novel(inFull.url, "Title", Language.EN), chapters(1, 2, 3))
        library.favorite(inFull, true)
        val shelf = library.createCategory("Shelf").single().id
        library.updateBookMetadata(inFull) { it.copy(categoryId = shelf, userRating = 8, overrides = it.overrides.copy(title = "Mine")) }
        rows.markRead(inFull, "/c/1", hourAgo)
        rows.exec("""INSERT INTO contents(source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision)
            VALUES(?,?,'/c/2',1,'text',1,'d','r')""", source, inFull.url)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(inFull, "/c/2"), "Title", "Chapter 2"), hourAgo)
        library.enqueueDownloads(mapOf(inFull to listOf("/c/3")))
        library.setUpdateIssue(inFull, "Title", UpdateIssueSeverity.WARNING, "Changed")
        library.setNuLink(NuLink(inFull, "slug", pkg = "pkg"))

        library.foldBooks(mapOf(inFull to listing))

        assertNull(library.book(inFull))
        val book = checkNotNull(library.book(listing))
        assertEquals(listing.url, book.novel.url)
        assertEquals(listOf(true, shelf, 8, "Mine"), listOf(book.favorite, book.categoryId, book.userRating, book.overrides.title))
        assertEquals(setOf("/c/1"), book.readChapters)
        assertEquals(hourAgo, library.readReadingState(ChapterKey(listing, "/c/1"))?.firstReadAt)
        assertEquals(setOf("/c/2"), book.downloaded)
        assertEquals(listOf(ChapterKey(listing, "/c/2")), library.openedHistory().map { it.chapter.key })
        assertEquals(listOf(ChapterKey(listing, "/c/3")), library.downloadQueue(0, null, includeHidden = true).items.map { it.key })
        assertEquals(listOf(listing), library.updateIssues().map { it.key })
        assertEquals(listOf(listing), library.nuLinks().map { it.key })
        assertEquals(0L, rows.long("SELECT COUNT(*) FROM reading_states WHERE novel_url=?", inFull.url))
    }

    @Test
    fun twoCopiesBecomeOneAndNeitherLosesWhatTheOtherLacks() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        val rows = LibraryRows(library)
        // The older desktop copy: in the library on a shelf, chapter 1 read, chapter 2 downloaded.
        library.remember(inFull, Novel(inFull.url, "Desktop title", Language.EN, description = "From the desktop"), chapters(1, 2, 3))
        library.favorite(inFull, true)
        val shelf = library.createCategory("Shelf").single().id
        library.updateBookMetadata(inFull) { it.copy(categoryId = shelf, userRating = 6, lastReadAt = 20) }
        rows.markRead(inFull, "/c/1", hourAgo + 1_000)
        rows.markRead(inFull, "/c/3", hourAgo + 3_000)
        rows.exec("""INSERT INTO contents(source_id,novel_url,chapter_url,has_content,content,content_version,digest,revision)
            VALUES(?,?,'/c/2',1,'text',1,'d','old')""", source, inFull.url)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(inFull, "/c/1"), "T", "One"), 300)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(inFull, "/c/3"), "T", "Three"), 100)
        library.setNuLink(NuLink(inFull, "desktop-slug"))
        // The copy sync brought from Android: in the library, unrated, chapter 1 read earlier, chapter 2 not downloaded.
        library.remember(listing, Novel(listing.url, "", Language.UNKNOWN), chapters(1, 2, 4))
        library.favorite(listing, true)
        rows.markRead(listing, "/c/1", hourAgo)
        rows.exec("""INSERT INTO contents(source_id,novel_url,chapter_url,has_content,revision) VALUES(?,?,'/c/2',0,'new')""", source, listing.url)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(listing, "/c/1"), "T", "One"), 200)
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(listing, "/c/3"), "T", "Three"), 400)

        library.foldBooks(mapOf(inFull to listing))

        assertNull(library.book(inFull))
        val book = checkNotNull(library.book(listing))
        // Library settings: the copy sync brought was in the library, and has no shelf or rating of its own.
        assertEquals(listOf(true, shelf, 6), listOf(book.favorite, book.categoryId, book.userRating))
        // The source's details fill what the bare copy lacks.
        assertEquals(listOf("Desktop title", "From the desktop", Language.EN), listOf(book.novel.title, book.novel.description, book.novel.language))
        assertEquals(listOf("/c/1", "/c/2", "/c/4", "/c/3"), book.chapters.map { it.url })
        // Read wins, with the earliest first read.
        assertEquals(setOf("/c/1", "/c/3"), book.readChapters)
        assertEquals(hourAgo, library.readReadingState(ChapterKey(listing, "/c/1"))?.firstReadAt)
        assertEquals(ReadStatus.READ, library.readReadingState(ChapterKey(listing, "/c/3"))?.status)
        // The download comes from the side that has the text.
        assertEquals(setOf("/c/2"), book.downloaded)
        assertEquals("old", rows.text("SELECT revision FROM contents WHERE novel_url=? AND chapter_url='/c/2'", listing.url))
        // History keeps each chapter's latest opening.
        assertEquals(mapOf("/c/1" to 300L, "/c/3" to 400L),
            library.openedHistory().associate { it.chapter.key.url to it.openedAtMillis })
        assertTrue(library.openedHistory().all { it.chapter.key.novel == listing })
        assertEquals(listOf(NuLink(listing, "desktop-slug")), library.nuLinks())
        assertEquals(0L, rows.long("SELECT COUNT(*) FROM contents WHERE novel_url=?", inFull.url))
        assertEquals(0L, rows.long("SELECT COUNT(*) FROM reading_states WHERE novel_url=?", inFull.url))
    }

    @Test
    fun aShelfAndRatingTheListingCopyHasWin() {
        val old = SavedBook(inFull, Novel(inFull.url, "T", Language.EN), chapters(1), favorite = true, categoryId = 1, userRating = 3,
            lastReadAt = 10, addedAt = 5)
        val kept = SavedBook(listing, Novel(listing.url, "T", Language.EN), emptyList(), favorite = true, categoryId = 2,
            lastReadAt = 20, addedAt = 0, position = ReadPosition("/c/1", 4, 0))
        val folded = foldedBook(old, kept)
        assertEquals(2L, folded.categoryId)
        assertEquals(3, folded.userRating)
        assertEquals(listOf(20L, 5L), listOf(folded.lastReadAt, folded.addedAt))
        assertEquals(old.chapters, folded.chapters)
        assertEquals(ReadPosition("/c/1", 4, 0), folded.position)
        // Out of the library, the listing copy gives way to the one that was in it.
        val browsed = foldedBook(old, kept.copy(favorite = false))
        assertEquals(listOf(true, 1L), listOf(browsed.favorite, browsed.categoryId))
    }

    @Test
    fun theUpgradeFoldsCopiesStoredBeforeIt() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            library.remember(inFull, Novel(inFull.url, "Title", Language.EN), chapters(1, 2))
            library.favorite(inFull, true)
            LibraryRows(library).markRead(inFull, "/c/2", hourAgo)
            library.remember(listing, Novel(listing.url, "Title", Language.EN), chapters(1, 2))
            library.favorite(listing, true)
            // Alone, a full spelling is left as it is: nothing says how its listing spelled it.
            library.remember(NovelKey(source, "https://site.test/n/9"), Novel("https://site.test/n/9", "Nine", Language.EN), chapters(1))
        }
        setVersion(dir, 13)
        LocalLibrary(dir).use { library ->
            assertEquals(DESKTOP_SCHEMA_VERSION, LibraryRows(library).long("PRAGMA user_version"))
            assertNull(library.book(inFull))
            assertEquals(setOf("/c/2"), library.book(listing)?.readChapters)
            assertNotNull(library.book(NovelKey(source, "https://site.test/n/9")))
        }
    }

    @Test
    fun anAndroidBackupFoldsTheOlderDesktopCopy() = LocalLibrary(temp.newFolder().toPath()).use { library ->
        library.remember(inFull, Novel(inFull.url, "Title", Language.EN), chapters(1, 2))
        library.favorite(inFull, true)
        LibraryRows(library).markRead(inFull, "/c/2", hourAgo)
        val backup = BackupContents(1, 0L, listOf(BackupNovel(
            key = listing, novel = Novel(listing.url, "Title", Language.EN), chapters = chapters(1, 2), readChapters = setOf("/c/1"),
            favorite = true, categoryName = null, lastReadAt = hourAgo, lastUpdated = 0L, userRating = null,
            readerTextAlign = ReaderTextAlign.AUTO, chapterSortOrder = ChapterSort.NUMBER_ASC, overrides = NovelOverrides(),
        )), emptyList(), emptyList())
        val restored = library.restoreBackup(backup, System.currentTimeMillis())
        assertEquals(setOf(listing), restored.keys)
        assertNull(library.book(inFull))
        assertEquals(setOf("/c/1", "/c/2"), library.book(listing)?.readChapters)
    }

    private fun setVersion(dir: Path, version: Int) =
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { it.execute("PRAGMA user_version=$version") }
}
