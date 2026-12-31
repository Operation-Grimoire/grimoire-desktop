package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A claim held for a chapter link counts as unsent only until a later opening of another chapter replaces it. */
class UnsentOpeningTest {
    @get:Rule val temp = TemporaryFolder()

    private val library by lazy { LocalLibrary(temp.newFolder().toPath()) }
    private val key = NovelKey(LibraryRows.SOURCE, "/n/held")

    @After fun close() = library.close()

    private fun setUp() {
        val chapters = (1..12).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        library.remember(key, Novel(key.url, "Held", Language.EN, initialized = true), chapters)
        library.favorite(key, true)
        library.setHistoryRecording(true)
    }

    private fun open(n: Int, at: Long) =
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, "/c/$n"), "Held", "Chapter $n", knownRead = false), at)

    private fun hold(n: Int) = library.extensionWrite {
        it.execute(
            "INSERT INTO chapter_holds (source_id, novel_url, chapter_url, kind, reason, provenance, field) " +
                "VALUES (?, ?, ?, 'edit', 'link', 'test', 'resume')",
            key.sourceId, key.url, "/c/$n",
        )
    }

    private fun unsent(): Boolean = runBlocking {
        DesktopSyncDatabase(library).transaction { sql ->
            DesktopLibraryMirror.hasUnsentOpening(sql, key, "novel", ChapterExchange(sql, key))
        }
    }

    /** A book added offline has no novel record yet: its waiting claim is found by the book's sync id. */
    @Test fun aWaitingClaimOfABookAddedOfflineIsRememberedAtSignOut() = runBlocking {
        val db = DesktopSyncDatabase(library)
        db.transaction { DesktopLibraryMirror().install(it) }
        setUp()
        open(9, 1_000)
        val novelId = checkNotNull(DesktopLibraryMirror.syncNovelId(key))
        db.transaction {
            it.execute("DELETE FROM sync_changes")
            it.execute("INSERT INTO sync_outbox(kind, record, edit, hlc) VALUES('RESUME', ?, '{}', '0-0-d')", listOf(novelId))
            assertTrue(it.query("SELECT 1 FROM sync_novels") { true }.isEmpty())
            SignIns.rememberUnsent(it)
        }
        assertEquals(1_000L, db.transaction { SignIns.unsentAt(it, key) })
    }

    @Test fun aHeldClaimOfTheNewestOpeningIsUnsent() {
        setUp()
        open(9, 1_000)
        hold(9)
        assertTrue(unsent())
    }

    @Test fun aHeldClaimReplacedByALaterOpeningIsNotUnsent() {
        setUp()
        open(9, 1_000)
        hold(9)
        open(10, 2_000)
        assertFalse(unsent())
    }
}
