package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/**
 * [AndroidDesktopConvergence] through an in-memory service, in every test run. Here the test can also
 * see what each device sent, and write records no app this test runs would write.
 */
class AndroidDesktopSyncTest : AndroidDesktopConvergence() {
    private val service = FakeSyncService()

    override fun desktopClient(library: LocalLibrary, random: Random): SyncClient = engineClient(library, service.remote, random)
    override fun androidRemote(): SyncRemote = service.remote

    private val hourAgo = System.currentTimeMillis() - 3_600_000

    @Test fun olderReceiverHasThePrivateAccountRecordBeforeItCollectsTheReturn() {
        val desktop = Desktop()
        val phone = android()
        desktop.save(Book(1))
        desktop.synced()
        phone.synced()
        val shelf = desktop.category("Private", hidden = true)
        desktop.library.updateBooksCategory(listOf(desktop.key(1)), shelf)
        desktop.library.favorite(desktop.key(1), false)
        desktop.synced()
        phone.synced()
        assertEquals(desktop.categoryId(shelf), phone.text("SELECT categoryId FROM sync_novels WHERE url='/n/1'"))
        phone.exec("UPDATE novels SET favorite=1 WHERE url='/n/1'")
        // The old mirror projects the category only when it collects the add.
        assertNull(phone.long("SELECT categoryId FROM novels WHERE url='/n/1'"))
        phone.queue()
        assertEquals(phone.categoryRow("Private"), phone.long("SELECT categoryId FROM novels WHERE url='/n/1'"))
        phone.synced()
        desktop.synced()
        assertEquals(shelf, desktop.library.book(desktop.key(1))!!.categoryId)
    }

    @Test fun neitherDeviceSendsAnImportedBook() {
        val android = android()
        val desktop = Desktop()
        val local = android.save(novel(8, sourceId = ANDROID_LOCAL_SOURCE_ID).copy(url = "epub:android"))
        android.save(chapter(local, 1, read = true, firstReadAt = hourAgo))
        android.save(novel(1))
        desktop.save(Book(9, sourceId = ANDROID_LOCAL_SOURCE_ID, chapters = listOf(1)))
        desktop.setRead(9, 1, read = true, firstReadAt = hourAgo, sourceId = ANDROID_LOCAL_SOURCE_ID)
        android.synced()
        desktop.synced()
        android.exec("UPDATE chapters SET read = 0 WHERE id = ?", android.long("SELECT id FROM chapters WHERE novelId = ?", local))
        desktop.setRead(9, 1, read = false, sourceId = ANDROID_LOCAL_SOURCE_ID)
        android.synced()
        desktop.synced()
        val sent = service.pushed.map {
            when (it) {
                is SyncEdit.PutRepo, is SyncEdit.PutSource, is SyncEdit.PutChapterMarks -> error("Not advertised by this fixture")
                is SyncEdit.PutNovel -> "novel ${it.sourceId} ${it.novelUrl}"
                is SyncEdit.PutChapterState -> "chapter ${it.novelId} ${it.chapterUrl}"
                is SyncEdit.PutCategory, is SyncEdit.DeleteCategory -> "category"
                is SyncEdit.PutResume -> "resume ${it.novelId}"
            }
        }
        assertEquals(listOf("novel $SOURCE /n/1"), sent)
    }

    /**
     * A record of an imported book, or of a source id no extension has, can only come from a client
     * that breaks the rules. Neither app fails on one, and neither lets it touch its own imported book.
     */
    @Test fun aRecordOfAnImportedBookChangesNothingOnEither() {
        val android = android()
        val desktop = Desktop()
        val local = android.save(novel(8, sourceId = ANDROID_LOCAL_SOURCE_ID).copy(url = "epub:shared", userRating = 3))
        android.save(chapter(local, 1, read = true, firstReadAt = hourAgo))
        val imported = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:shared")
        desktop.library.extensionWrite { db ->
            db.putBook(SavedBook(
                key = imported, novel = Novel(imported.url, "Mine", Language.EN, initialized = true),
                chapters = listOf(Chapter("/c/1", "Chapter 1", 0L, 1f)), favorite = true, userRating = 2,
            ))
        }
        desktop.markRead(imported, "/c/1", hourAgo)
        android.synced()
        desktop.synced()

        val stamp = Hlc(System.currentTimeMillis(), 0, "other")
        fun novel(sourceId: Long, url: String, inLibrary: Boolean) = SyncRecord.Novel(
            SyncIds.novelId(sourceId, url), sourceId, url, inLibrary, 1, NovelSnapshot("Theirs"), rating = 9, seq = 0, hlc = stamp,
        )
        fun read(sourceId: Long, url: String) = SyncIds.novelId(sourceId, url).let {
            SyncRecord.ChapterState(SyncIds.chapterId(it, "/c/1"), it, "/c/1", false, null, seq = 0, hlc = stamp)
        }
        service.insert(novel(ANDROID_LOCAL_SOURCE_ID, "epub:shared", inLibrary = false))
        service.insert(read(ANDROID_LOCAL_SOURCE_ID, "epub:shared"))
        service.insert(novel(-5, "/n/negative", inLibrary = true))
        android.synced()
        desktop.synced()
        assertEquals("1|3|1", android.text(
            "SELECT n.favorite || '|' || n.userRating || '|' || c.read FROM novels n JOIN chapters c ON c.novelId = n.id WHERE n.id = ?", local,
        ))
        val book = desktop.library.book(imported)
        assertEquals(listOf(true, 2), listOf(book?.favorite, book?.userRating))
        assertEquals(1L, desktop.long("SELECT COUNT(*) FROM reading_states WHERE source_id = 0"))
        // No desktop key holds a negative source id, and the desktop leaves such a record alone. Android,
        // whose rows can hold one, adds it to its library: no extension's id is negative (`sourceIdFor`).
        assertNull(desktop.long("SELECT 1 FROM books WHERE source_id < 0"))
        assertEquals(1L, android.long("SELECT favorite FROM novels WHERE sourceId = -5"))
    }
}
