package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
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
}
