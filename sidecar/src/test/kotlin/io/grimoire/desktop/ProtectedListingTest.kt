package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.*
import io.grimoire.reading.storage.*
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProtectedListingTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = NovelKey(7, "/book")
    private val novel = Novel(key.url, "One", Language.EN)
    private val dawn = Chapter("/p", "Dawn", 1, 2f)
    private val noon = Chapter("/p", "Noon", 2, 3f, locked = true)

    @Test fun rawPageBeforeFiltering() {
        LocalLibrary(folder.newFolder().toPath()).use { library ->
            library.remember(key, novel, listOf(dawn))
            library.markChapters(listOf(ChapterKey(key, dawn.url)), true, 42)
            val book = library.remember(key, novel, ChapterListingResult(listOf(listOf(noon, dawn))))
            assertEquals(listOf(noon), book.chapters)
            assertEquals(setOf("/p"), book.restricted)
            assertEquals("Dawn", book.recovery.single().title)
            assertEquals(true, book.recovery.single().read)
            assertTrue(library.backupSnapshot().review)
            assertEquals(0, library.backupSnapshot().omissions)
            assertTrue(book.readChapters.isEmpty())
            assertNull(book.continueChapter())
        }
    }

    @Test fun displacedBodyRefusesOnceThenDetaches() {
        LocalLibrary(folder.newFolder().toPath()).use { library ->
            library.remember(key, novel, listOf(dawn))
            val pages = listOf(NovelPage(0, PageContent.Text("Rain")))
            val body = encodeChapterContent(pages)
            val attempt = checkNotNull(library.claim(ChapterKey(key, dawn.url)) {})
            library.commit(attempt, PreparedDownload(body, downloadDigest(body), 1)) {}
            val changed = listOf(noon, dawn)
            var reason: String? = null
            val kept = library.remember(key, novel, changed) { reason = it }
            assertEquals(ISSUE_CHAPTERS_UNRECOGNISED, reason)
            assertEquals(listOf(dawn), kept.chapters)
            val book = library.remember(key, novel, changed)
            val held = book.recovery.single()
            assertTrue(held.hasCopy)
            assertEquals(pages, library.savedCopy(key, held.id))
            assertEquals(body.content.toByteArray().size.toLong(), library.recoveryBytes(key))
            library.deleteRecovery(key, held.id)
            assertEquals(0L, library.recoveryBytes(key))
        }
    }

    @Test fun spellingAndRekeyKeepEvidenceOnBothSides() {
        val target = NovelKey(key.sourceId, "/renamed")
        LocalLibrary(folder.newFolder().toPath()).use { lib ->
            lib.remember(key, novel, listOf(dawn, noon))
            lib.remember(target, novel.copy(url = target.url), listOf(dawn))
            lib.markChapters(listOf(ChapterKey(target, dawn.url)), true, 51)
            lib.extensionWrite { it.foldBook(key, target) }
            val folded = checkNotNull(lib.book(target))
            assertTrue(folded.readChapters.isEmpty())
            assertTrue(folded.recovery.any { it.title == dawn.name })
            assertTrue(dawn.url in folded.restricted)
            lib.extensionWrite { it.rekeyBook(target, key) { url -> url } }
            assertTrue(dawn.url in checkNotNull(lib.book(key)).restricted)
        }
    }

    @Test fun migrationDoesNotCarryMarksIntoSharedAddress() {
        val target = NovelKey(9, key.url)
        LocalLibrary(folder.newFolder().toPath()).use { lib ->
            lib.remember(key, novel, listOf(dawn))
            lib.favorite(key, true)
            lib.markChapters(listOf(ChapterKey(key, dawn.url)), true, 51)
            val move = BookMigration(key, target, novel, listOf(dawn, noon), mapOf(dawn.url to dawn.url),
                null, true, true, false, false)
            val result = lib.migrateBook(move, 55)
            assertTrue(result.readChapters.isEmpty())
            assertTrue(dawn.url in result.restricted)
        }
    }
}
