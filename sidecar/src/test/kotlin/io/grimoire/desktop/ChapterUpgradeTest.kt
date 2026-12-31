package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.downloadDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.sql.DriverManager

class ChapterUpgradeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun upgradeRequiresVerifiedRecoveryAndRollsBack() {
        val dir = temp.newFolder().toPath()
        val key = NovelKey(7L, "/book")
        val recovery = recoveryFile(dir)
        LocalLibrary(dir).use {
            it.remember(key, Novel(key.url, "One", Language.EN), listOf(Chapter("/1", "Rain", 1L, 1f)))
            it.favorite(key, true)
            it.markChapters(listOf(ChapterKey(key, "/1")), true, 42)
        }
        assertFalse(Files.exists(recovery))
        fun connect() = DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}")
        connect().use {
            it.execute("DROP TABLE chapter_holds")
            it.execute("DROP TABLE chapter_addresses")
            it.execute("PRAGMA user_version=25")
        }
        fun unchanged() = connect().use {
            assertEquals(25, it.query("PRAGMA user_version") { r -> r.getInt(1) }.single())
            assertTrue(it.query("SELECT 1 FROM sqlite_master WHERE name='chapter_addresses'") { true }.isEmpty())
        }
        Files.createFile(recovery.parent)
        assertThrows(java.io.IOException::class.java) { LocalLibrary(dir) }
        unchanged()
        Files.delete(recovery.parent)
        assertThrows(IllegalStateException::class.java) {
            LocalLibrary(dir) { if (it == StorageCheckpoint.BEFORE_COMMIT) error("interrupt") }
        }
        unchanged()
        LocalLibrary(dir).use {
            val backup = readBackup(recovery)
            assertEquals(2, backup.version)
            assertEquals(setOf("/1"), backup.novels.single().readChapters + backup.novels.single().incognitoRead)
            assertTrue(it.extensionRead { db -> JdbcSyncSql(db).ledger(key).firstFiltered })
        }
    }

    @Test fun damagedRowsDoNotBlockTheUpgrade() {
        val dir = temp.newFolder().toPath()
        val key = NovelKey(7L, "/book")
        LocalLibrary(dir).use {
            it.remember(key, Novel(key.url, "One", Language.EN), listOf(Chapter("/1", "Rain", 1L, 1f), Chapter("/2", "Snow", 2L, 2f),
                Chapter("/3", "Hail", 3L, 3f)))
            it.favorite(key, true)
            it.markChapters(listOf(ChapterKey(key, "/1"), ChapterKey(key, "/3")), true, 42)
            val body = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Rain"))))
            it.commit(checkNotNull(it.claim(ChapterKey(key, "/2")) {}), PreparedDownload(body, downloadDigest(body), 1)) {}
            it.position(ChapterKey(key, "/2"), 0, 0, portable = PortableChapterProgress(0.5, null, null))
            it.flush()
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use {
            it.execute("DROP TABLE chapter_holds")
            it.execute("DROP TABLE chapter_addresses")
            assertEquals(1, it.execute("UPDATE reading_states SET state='damaged' WHERE chapter_url='/1'"))
            assertEquals(1, it.execute("UPDATE contents SET content='damaged' WHERE chapter_url='/2'"))
            it.execute("PRAGMA user_version=25")
        }
        LocalLibrary(dir).use {
            assertEquals(setOf("/3"), checkNotNull(it.book(key)).readChapters)
            val saved = readBackup(recoveryFile(dir)).novels.single()
            assertEquals(setOf("/3"), saved.readChapters + saved.incognitoRead)
            assertEquals(0.5, saved.progress.getValue("/2").fraction, 1e-6)
            // The unreadable row itself is kept.
            assertEquals("damaged", it.extensionRead { db ->
                db.query("SELECT state FROM reading_states WHERE chapter_url='/1'") { r -> r.getString(1) }.single() })
        }
    }
}
