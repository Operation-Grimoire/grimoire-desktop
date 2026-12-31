package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.DesktopRepoTarget
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRepoUrls
import io.grimoire.reading.sync.SyncRepoUrl
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSchema
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean

class SyncSchemaMigrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val first = NovelKey(7L, "/novel/1")
    private val second = NovelKey(7L, "/novel/2")
    private val chapters = listOf(Chapter("/c/1", "One", 1L, 1f), Chapter("/c/2", "Two", 2L, 2f))

    @Test fun version24PreservesEveryAccountWithoutASyncMirror() {
        val dir = temp.newFolder().toPath()
        val url = "epub:sha256:" + "e".repeat(64)
        val before = LocalLibrary(dir).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN), chapters)
            library.favorite(first, true)
            library.markChapters(listOf(ChapterKey(first, chapters.first().url)), true, 42)
            library.book(first)
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE novel_files")
            db.execute("DROP TABLE source_file_requests")
            db.execute("DROP TABLE book_locker_files")
            db.execute("CREATE TABLE book_locker_files(account TEXT NOT NULL,url TEXT NOT NULL,state TEXT NOT NULL,PRIMARY KEY(account,url))")
            db.execute("INSERT INTO book_locker_files VALUES('a',?,'local'),('b',?,'cloud')", url, url)
            db.execute("PRAGMA user_version=24")
        }
        repeat(2) {
            LocalLibrary(dir).use { library ->
                assertEquals(before, library.book(first))
                assertFalse(library.autoUploadSourceBooks())
                library.extensionRead { db ->
                    assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                    assertEquals(0L, db.scalar("SELECT count(*) FROM novel_files"))
                    assertEquals(0L, db.scalar("SELECT count(*) FROM source_file_requests"))
                    assertTrue(db.query("PRAGMA foreign_key_check") { true }.isEmpty())
                    val id = SyncIds.novelId(-1L, url)
                    assertEquals(listOf("a:$id:local", "b:$id:cloud"),
                        db.query("SELECT account,novelId,state FROM book_locker_files ORDER BY account") {
                            "${it.getString(1)}:${it.getString(2)}:${it.getString(3)}"
                        })
                }
            }
        }
    }

    @Test
    fun versionEightMovesSyncedFieldsIntoColumnsAndKeepsEverythingElse() {
        val dir = temp.newFolder().toPath()
        val before = LocalLibrary(dir).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN, author = "A"), chapters)
            library.remember(second, Novel(second.url, "Second", Language.EN), chapters)
            val shelf = library.createCategory("Shelf").single().id
            library.deleteCategory(library.createCategory("Doomed").last().id)
            library.favorite(first, true)
            library.updateBookMetadata(first) {
                it.copy(categoryId = shelf, userRating = 8, overrides = it.overrides.copy(
                    title = "Mine", author = "Me", description = "Kept in JSON"))
            }
            library.allBooks().associateBy { it.key }
        }
        downgradeToVersionEight(dir)

        LocalLibrary(dir).use { library ->
            val after = library.allBooks().associateBy { it.key }
            assertEquals(before, after)
            val book = after.getValue(first)
            assertTrue(book.favorite)
            assertEquals(8, book.userRating)
            assertEquals("Mine", book.overrides.title)
            assertEquals("Me", book.overrides.author)
            assertEquals("Kept in JSON", book.overrides.description)
            assertFalse(after.getValue(second).favorite)

            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                val row = db.query("SELECT favorite,category_id,user_rating,override_title,override_author,metadata " +
                    "FROM books WHERE novel_url=?", first.url) { r ->
                    listOf(r.getLong(1), r.getLong(2), r.getLong(3), r.getString(4), r.getString(5), r.getString(6))
                }.single()
                assertEquals(listOf(1L, book.categoryId, 8L, "Mine", "Me"), row.take(5))
                // One home for each synced value: the JSON no longer carries them.
                val metadata = JSONObject(row[5] as String)
                for (field in listOf("favorite", "categoryId", "userRating")) assertFalse(field, metadata.has(field))
                val overrides = metadata.getJSONObject("overrides")
                assertFalse(overrides.has("title") || overrides.has("author"))
                assertEquals("Kept in JSON", overrides.getString("description"))
                assertSyncTables(db)
            }
            // The rebuilt table keeps its ids and never reuses a deleted one.
            val shelf = library.categories().single()
            assertEquals(book.categoryId, shelf.id)
            assertEquals(shelf.id + 2, library.createCategory("Fresh").last().id)
        }
    }

    @Test
    fun theUserCannotNameTwoCategoriesAlikeButSyncCan() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val shelf = library.createCategory("Shelf").single().id
            val other = library.createCategory("Other").last().id
            assertThrows(IllegalArgumentException::class.java) { library.createCategory(" shelf ") }
            assertThrows(IllegalArgumentException::class.java) { library.renameCategory(other, "SHELF") }
            assertEquals("SHELF", library.renameCategory(shelf, "SHELF").first { it.id == shelf }.name)
            // What sync does: a second category with the same name, from another device.
            library.extensionWrite { db ->
                db.execute("INSERT INTO categories(name,sort_order,is_default,is_hidden) VALUES('SHELF',5,0,0)")
            }
            assertEquals(2, library.categories().count { it.name == "SHELF" })
            // The user can still rename one of them, to anything not taken.
            assertEquals("Mine", library.renameCategory(shelf, "Mine").first { it.id == shelf }.name)
        }
    }

    /** The app's create and rename calls fail at once on a taken name, hidden shelves included, so the client hears the refusal. */
    @Test
    fun aTakenNameFailsTheCallItself() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val vault = library.createCategory("Vault").single().id
            library.setCategoryHidden(vault, true)
            val other = library.createCategory("Other").last().id
            val model = desktopReaderModel(library, "test", AtomicBoolean(false))
            try {
                assertThrows(IllegalArgumentException::class.java) { model.createCategory("vault") }
                assertThrows(IllegalArgumentException::class.java) { model.renameCategory(other, " VAULT ") }
                assertThrows(IllegalArgumentException::class.java) { model.createCategory("  ") }
                assertThrows(IllegalArgumentException::class.java) { model.renameCategory(other, "") }
                assertEquals(listOf("Vault", "Other"), library.categories().map { it.name })
            } finally {
                runBlocking { model.close() }
            }
        }
    }

    /** A call that returns has stored the category, also while another operation runs. */
    @Test
    fun aCategoryIsStoredWhileAnotherOperationRuns() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "test", AtomicBoolean(false))
            val finish = CompletableDeferred<Unit>()
            try {
                model.operate { finish.await() }
                assertTrue(model.state.value.busy)
                model.createCategory("Shelf")
                assertThrows(IllegalArgumentException::class.java) { model.createCategory("shelf") }
                model.renameCategory(library.categories().single().id, "Renamed")
                assertTrue(model.state.value.busy)
                assertEquals(listOf("Renamed"), library.categories().map { it.name })
                assertEquals(library.categories(), model.state.value.categories)
            } finally {
                finish.complete(Unit)
                model.close()
            }
            // A closing app refuses the call, so the client does not hear a false success.
            for (late in listOf({ model.createCategory("Late") }, { model.renameCategory(1L, "Late") })) {
                assertEquals("Grimoire is closing", assertThrows(IllegalStateException::class.java) { late() }.message)
            }
        }
    }

    @Test
    fun aNewLibraryStartsWithTheSyncSchema() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.extensionRead { db ->
                assertSyncTables(db)
                val books = db.query("PRAGMA table_info(books)") { it.getString(2) }
                assertTrue(books.containsAll(listOf("favorite", "category_id", "user_rating", "override_title", "override_author")))
            }
        }
    }

    /**
     * Version 13 adds chapter labels and resumes to the sync store and keeps every row. A store that synced
     * pulls every record again, since the version before passed over resumes and kept no labels.
     */
    @Test
    fun versionTwelveGainsLabelsAndResumesAndPullsEverythingAgain() {
        val dir = temp.newFolder().toPath()
        val record = SyncRecord.ChapterState(
            SyncIds.chapterId(SyncIds.novelId(7L, "/novel/1"), "/c/1"), SyncIds.novelId(7L, "/novel/1"), "/c/1", true, null,
            seq = 3, hlc = Hlc(1_700_000_000_000L, 0, "dev_a"),
        )
        LocalLibrary(dir).use { library ->
            val store = SqlSyncStore(DesktopSyncDatabase(library), DesktopLibraryMirror())
            runBlocking {
                store.transaction {
                    saveState(SyncState("owner", "dev_a", cursor = "c1.1.3"))
                    put(record, 1)
                }
            }
        }
        downgradeToVersionTwelve(dir)

        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertSyncTables(db)
                val columns = db.query("PRAGMA table_info(sync_chapter_states)") { it.getString(2) }
                assertTrue("$columns", columns.containsAll(listOf("chapterTitle", "chapterNumber")))
                assertEquals(listOf<Any?>(null, 1L), db.query("SELECT cursor, fullResync FROM sync_state") { listOf(it.getString(1), it.getLong(2)) }.single())
            }
            // The record stays, with no label yet.
            assertEquals(record, runBlocking { DesktopSyncDatabase(library).transaction { SyncRecords(it).chapterState(record.chapterId) } })
        }
        // A store that never synced has nothing to pull again: opening it changes nothing more.
        val fresh = temp.newFolder().toPath()
        LocalLibrary(fresh).use { }
        downgradeToVersionTwelve(fresh)
        LocalLibrary(fresh).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertEquals(0L, db.scalar("SELECT COUNT(*) FROM sync_state"))
            }
        }
    }

    @Test
    fun aDeletedCategoryDetachesItsBooksThroughTheColumn() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN), chapters)
            val shelf = library.createCategory("Shelf").single().id
            library.updateBooksCategory(listOf(first, NovelKey(9L, "/missing")), shelf)
            assertEquals(shelf, library.book(first)!!.categoryId)
            assertEquals(setOf(first), library.allBooks().filter { it.categoryId == shelf }.map { it.key }.toSet())
            library.deleteCategory(shelf)
            assertNull(library.book(first)!!.categoryId)
        }
    }

    private fun assertSyncTables(db: Connection) {
        val tables = db.query("SELECT name FROM sqlite_master WHERE type='table'") { it.getString(1) }.toSet()
        val expected = SyncSchema.statements.mapNotNull { Regex("CREATE TABLE IF NOT EXISTS (\\w+)").find(it)?.groupValues?.get(1) } +
            listOf("sync_changes", "sync_category_rows", "book_locker_files", "sync_read_requests", "sync_held_places",
                "sync_history", "sync_reentry", "sync_retractions", "epub_numbers", "epub_moves", "numbered_marks", "sync_devices")
        assertTrue("$tables", tables.containsAll(expected))
        val categories = db.query("SELECT sql FROM sqlite_master WHERE name='categories'") { it.getString(1) }.single()
        assertFalse(categories, categories.contains("UNIQUE"))
    }

    /**
     * Rewrites a store of this version into the version 8 layout: no sync tables, a unique category name,
     * and the synced fields back in the metadata JSON under the keys version 8 used.
     */
    private fun downgradeToVersionEight(dir: Path) {
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            val legacy = db.query("SELECT $BOOK_COLUMNS FROM books") { row ->
                val book = readBookRow(row, emptyList())
                val json = encodeBook(book).apply { remove("downloaded") }.put("favorite", book.favorite)
                book.categoryId?.let { json.put("categoryId", it) }
                book.userRating?.let { json.put("userRating", it) }
                val overrides = json.optJSONObject("overrides") ?: JSONObject()
                book.overrides.title?.let { overrides.put("title", it) }
                book.overrides.author?.let { overrides.put("author", it) }
                if (!overrides.isEmpty) json.put("overrides", overrides)
                book.key to json.toString()
            }
            db.execute("DROP INDEX books_category")
            for (column in listOf("favorite", "category_id", "user_rating", "override_title", "override_author")) {
                db.execute("ALTER TABLE books DROP COLUMN $column")
            }
            legacy.forEach { (key, json) ->
                db.execute("UPDATE books SET metadata=? WHERE source_id=? AND novel_url=?", json, key.sourceId, key.url)
            }
            val sequence = db.scalar("SELECT seq FROM sqlite_sequence WHERE name='categories'")
            db.execute("ALTER TABLE categories RENAME TO categories_v9")
            db.execute("""CREATE TABLE categories(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE,
                sort_order INTEGER NOT NULL DEFAULT 0, is_default INTEGER NOT NULL DEFAULT 0 CHECK(is_default IN (0,1)),
                is_hidden INTEGER NOT NULL DEFAULT 0 CHECK(is_hidden IN (0,1)))""")
            db.execute("INSERT INTO categories SELECT * FROM categories_v9")
            db.execute("DROP TABLE categories_v9")
            db.execute("UPDATE sqlite_sequence SET seq=? WHERE name='categories'", sequence)
            for (table in listOf("sync_state", "sync_outbox", "sync_novels", "sync_categories", "sync_chapter_states", "sync_resumes",
                "sync_changes", "sync_category_rows")) db.execute("DROP TABLE $table")
            db.execute("PRAGMA user_version=8")
        }
    }

    /** Rewrites a store of this version into the version 12 layout: no resumes and no chapter labels in the sync store. */
    /**
     * Version 16 adds the hidden-shelf lock to the sync store (reading-core 0.5.0) and keeps every row and the
     * PIN here. A store that synced pulls every record again, so the account's lock comes with them.
     */
    @Test
    fun versionFifteenGainsTheHiddenShelfLockAndPullsEverythingAgain() {
        val dir = temp.newFolder().toPath()
        val record = SyncRecord.Category("cat_0123456789abcdef01234567", "Shelf", 1, true, seq = 4, hlc = Hlc(1_700_000_000_000L, 0, "dev_a"))
        LocalLibrary(dir).use { library ->
            library.storeLegacyHiddenShelfPin("123456")
            val store = SqlSyncStore(DesktopSyncDatabase(library), DesktopLibraryMirror())
            runBlocking {
                store.transaction {
                    saveState(SyncState("owner", "dev_a", cursor = "c1.1.4"))
                    put(record, 1)
                }
            }
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE sync_hidden_lock")
            db.execute("DROP TABLE sync_hidden_lock_outbox")
            db.execute("PRAGMA user_version=15")
        }

        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertSyncTables(db)
                assertEquals(listOf<Any?>(null, 1L), db.query("SELECT cursor, fullResync FROM sync_state") { listOf(it.getString(1), it.getLong(2)) }.single())
                assertEquals(0L, db.scalar("SELECT COUNT(*) FROM sync_hidden_lock"))
            }
            assertEquals(record, runBlocking { DesktopSyncDatabase(library).transaction { SyncRecords(it).category(record.categoryId) } })
            // The PIN from before still unlocks.
            assertTrue(runBlocking { HiddenShelfLock(library).verify("123456") })
        }
    }

    /**
     * Version 17 adds Book Locker files to the sync store's novels (reading-core 0.6.0) and the table of files
     * this computer saw in the cloud. Every row stays; a store that synced pulls every record again, so the
     * files other devices kept come with them. An imported book keyed by its file stays where it was.
     */
    @Test
    fun versionSixteenGainsBookLockerFilesAndPullsEverythingAgain() {
        val dir = temp.newFolder().toPath()
        val record = SyncRecord.Novel("nvl_a", 7L, "/n/1", true, 1, seq = 4, hlc = Hlc(1_700_000_000_000L, 0, "dev_a"))
        val hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        LocalLibrary(dir).use { library ->
            library.remember(NovelKey(ANDROID_LOCAL_SOURCE_ID, "txt:sha256:$hash"),
                Novel("txt:sha256:$hash", "Notes", Language.EN), listOf(Chapter("txt:sha256:$hash/1", "Notes")))
            val store = SqlSyncStore(DesktopSyncDatabase(library), DesktopLibraryMirror())
            runBlocking {
                store.transaction {
                    saveState(SyncState("owner", "dev_a", cursor = "c1.1.4"))
                    put(record, 1)
                }
            }
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE book_locker_files")
            for (column in listOf("fileSha256", "fileSize", "fileFormat", "fileMediaType", "fileName")) {
                db.execute("ALTER TABLE sync_novels DROP COLUMN $column")
            }
            db.execute("PRAGMA user_version=16")
        }

        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertSyncTables(db)
                assertEquals(listOf<Any?>(null, 1L), db.query("SELECT cursor, fullResync FROM sync_state") { listOf(it.getString(1), it.getLong(2)) }.single())
                assertEquals(0L, db.scalar("SELECT COUNT(*) FROM book_locker_files"))
            }
            assertEquals(record, runBlocking { DesktopSyncDatabase(library).transaction { SyncRecords(it).novel(record.novelId) } })
            assertTrue(library.allBooks().any { it.key.url == "txt:sha256:$hash" && it.chapters.size == 1 })
        }
    }

    /**
     * Version 18 creates `chapter_progress` and backfills non-incognito progress from `portableProgress`
     * only for chapters recorded in `opened_history`, keeping incognito reading off the sync table.
     */
    @Test
    fun versionSeventeenGainsChapterProgressAndBackfillsOnlyOpenedHistoryChapters() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN), chapters)
            library.favorite(first, true)
            library.recordOpenedChapter(DesktopOpenedChapter(io.grimoire.reading.ChapterKey(first, "/c/1"), "First", "One"), 1000L)
            library.updateBookMetadata(first) {
                it.copy(portableProgress = mapOf(
                    "/c/1" to PortableChapterProgress(0.45, 3, 0),
                    "/c/2" to PortableChapterProgress(0.80, 7, 0),
                ))
            }
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE chapter_progress")
            db.execute("PRAGMA user_version=17")
        }

        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
            }
            assertEquals(0.45, library.chapterProgress(io.grimoire.reading.ChapterKey(first, "/c/1"))!!, 1e-6)
            assertNull(library.chapterProgress(io.grimoire.reading.ChapterKey(first, "/c/2")))
        }
    }

    /** Version 19 adds what the user marked by a command, and the places held back from an open chapter. */
    @Test
    fun versionEighteenGainsReadRequestsAndHeldPlaces() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN), chapters)
            library.favorite(first, true)
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE sync_read_requests")
            db.execute("DROP TABLE sync_held_places")
            db.execute("PRAGMA user_version=18")
        }
        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertSyncTables(db)
            }
            assertTrue(library.book(first)!!.favorite)
        }
    }

    /** Version 23 adds nullable `known_read` to `opened_history` while preserving existing history entries. */
    @Test
    fun versionTwentyTwoGainsOpenedHistoryKnownReadColumn() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN), chapters)
            library.favorite(first, true)
            library.recordOpenedChapter(
                DesktopOpenedChapter(io.grimoire.reading.ChapterKey(first, "/c/1"), "First", "One"),
                1_000L,
            )
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("ALTER TABLE opened_history DROP COLUMN known_read")
            db.execute("PRAGMA user_version=22")
        }
        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                val cols = db.query("PRAGMA table_info(opened_history)") { it.getString(2) }
                assertTrue("$cols", "known_read" in cols)
            }
            val entries = library.openedHistory()
            assertEquals(1, entries.size)
            assertEquals("/c/1", entries.single().chapter.key.url)
        }
    }

    @Test fun versionTwentyThreeRepairsOnlySettledPublicProgressOnceAndKeepsDismissals() = runBlocking {
        val dir = temp.newFolder().toPath()
        val id = SyncIds.novelId(first.sourceId, first.url)
        val chapter = ChapterKey(first, chapters.first().url)
        val cid = SyncIds.chapterId(id, chapter.url)
        val stamp = Hlc(1_700_000_000_000, 0, "dev_other")
        val resume = SyncRecord.Resume(id, cid, null, 3, stamp)
        LocalLibrary(dir).use { library ->
            library.remember(first, Novel(first.url, "First", Language.EN), chapters)
            library.favorite(first, true)
            library.position(chapter, 1, 0, portable = PortableChapterProgress(0.2, 2, 0))
            library.flush()
            val db = DesktopSyncDatabase(library)
            // The old app has a confirmed account record but missed its projection.
            SqlSyncStore(db).transaction {
                saveState(SyncState("owner", "dev_local", cursor = "c", fullResync = false))
                put(SyncRecord.Novel(id, first.sourceId, first.url, true, 3, rating = 7, seq = 1, hlc = stamp), 1)
                put(SyncRecord.ChapterState(cid, id, chapter.url, false, null,
                    progress = ChapterProgress(0.648), seq = 2, hlc = stamp), 1)
                put(resume, 1)
            }
            db.transaction { DesktopLibraryMirror().install(it); it.execute("DELETE FROM sync_changes") }
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            for (table in listOf("sync_reentry", "sync_retractions", "sync_history")) db.execute("DROP TABLE $table")
            db.execute("PRAGMA user_version=23")
        }
        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertSyncTables(db)
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertEquals(1L, db.scalar("SELECT COUNT(*) FROM sync_reentry WHERE repair=1"))
            }
            val store = SqlSyncStore(DesktopSyncDatabase(library), DesktopLibraryMirror())
            assertTrue(store.transaction { queued(0, 10) }.isEmpty())
            assertEquals(0.648, library.chapterProgress(chapter)!!, 1e-6)
            assertEquals(0.648, library.book(first)!!.portableProgress.getValue(chapter.url).fraction, 1e-6)
            assertNull(library.book(first)!!.userRating)
            assertEquals(0L, library.extensionRead { it.scalar("SELECT count(*) FROM sync_reentry") })
            library.deleteOpenedHistory(listOf(library.openedHistory().single().id))
        }
        LocalLibrary(dir).use { library ->
            val store = SqlSyncStore(DesktopSyncDatabase(library), DesktopLibraryMirror())
            store.transaction { put(resume, 1) }
            assertTrue(library.openedHistory().isEmpty())
            assertTrue(store.transaction { queued(0, 10) }.isEmpty())
            assertEquals(0L, library.extensionRead { it.scalar("SELECT count(*) FROM sync_reentry") })
        }
    }

    @Test fun version23PreservesEpochAndPendingEditAndAsksOnlyOnce() = runBlocking {
        val dir = temp.newFolder().toPath()
        val stamp = Hlc(1_700_000_000_000, 0, "dev_local")
        val novel = DesktopLibraryMirror.syncNovelId(first)!!
        val edit = SyncEdit.PutResume(novel, SyncIds.chapterId(novel, "/c/2"))
        val target = "https://catalog.example.org/jar-index.json"
        val id = (SyncRepoUrls.classify(target) as SyncRepoUrl.Eligible).repoId
        val repo = SyncRecord.Repo(id, true, "Books", desktop = DesktopRepoTarget(target), seq = 7, hlc = stamp)
        LocalLibrary(dir).use { library ->
            SqlSyncStore(DesktopSyncDatabase(library)).transaction {
                saveState(SyncState("owner", "dev_local", cursor = "c1.4.9", fullResync = false))
                enqueue(edit, stamp, null)
            }
        }
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            for (table in listOf("sync_reentry", "sync_retractions", "sync_history", "local_extension_dismissals",
                "extension_sibling_probes", "sync_repos", "sync_sources", "sync_pending_reconcile",
                "sync_extension_attempt", "sync_extension_answers", "sync_extension_outbox", "sync_extension_tombstones")) {
                db.execute("DROP TABLE $table")
            }
            for (column in listOf("features", "extensionsSeeded", "extensionsSeedInFlight", "extensionsAccepted",
                "extensionsSeedSuppressed", "previousCursor", "pullFirst", "scanDirty", "extensionsActive")) {
                db.execute("ALTER TABLE sync_state DROP COLUMN $column")
            }
            for (column in listOf("fallback", "batchStart", "batchSize", "rejectionDetail", "rejectionQuotaCode",
                "queuedWallMillis", "requestEpoch", "unchangedIndices")) db.execute("ALTER TABLE sync_outbox DROP COLUMN $column")
            db.execute("PRAGMA user_version=23")
        }
        LocalLibrary(dir).use { library ->
            SqlSyncStore(DesktopSyncDatabase(library)).transactionWithSql { sql, tx ->
                val upgraded = tx.state()!!
                assertTrue(upgraded.pullFirst && upgraded.fullResync)
                assertEquals("c1.4.9", upgraded.previousCursor)
                assertEquals(edit, tx.queued(0, 2).single().edit)
                assertEquals("ask", sql.setting("extension_sync"))
                sql.execute("UPDATE settings SET value='off' WHERE name='extension_sync'")
                sql.dismiss("repo", id)
                sql.execute("INSERT INTO extension_sibling_probes VALUES(?)", listOf(id))
                tx.put(repo, upgraded.generation)
            }
        }
        LocalLibrary(dir).use { library ->
            DesktopSyncDatabase(library).transaction { sql ->
                assertEquals(repo, SyncRecords(sql).repo(id))
                assertEquals("off", sql.setting("extension_sync"))
                assertEquals(listOf(id), sql.query("SELECT id FROM local_extension_dismissals") { it.text(0) })
                assertEquals(listOf(id), sql.query("SELECT repo_id FROM extension_sibling_probes") { it.text(0) })
                LibraryAccount(sql).leave()
                assertNull(sql.setting("extension_sync"))
                assertTrue(sql.query("SELECT id FROM local_extension_dismissals") { true }.isEmpty())
                assertTrue(sql.query("SELECT repo_id FROM extension_sibling_probes") { true }.isEmpty())
            }
        }
    }

    @Test fun version24GainsReadingAtAndKeepsEveryStoredChapterState() = runBlocking {
        val dir = temp.newFolder().toPath()
        val novel = DesktopLibraryMirror.syncNovelId(first)!!
        val id = SyncIds.chapterId(novel, "/c/1")
        LocalLibrary(dir).use { library ->
            DesktopSyncDatabase(library).transaction { sql ->
                sql.execute(
                    "INSERT INTO sync_chapter_states (id, novelId, chapterUrl, read, firstReadAt, progress, anchor, seq, hlc, generation, chapterTitle, chapterNumber) " +
                        "VALUES (?, ?, '/c/1', 0, 1700000000000, 0.5, NULL, 4, '1700000005000:0:dev_other', 1, 'One', 1)",
                    listOf(id, novel),
                )
            }
        }
        // The database the released 0.1.0-alpha.28 wrote: the same tables, with no `readingAt` yet.
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("ALTER TABLE sync_chapter_states DROP COLUMN readingAt")
            db.execute("PRAGMA user_version=24")
        }
        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                assertEquals(listOf("readingAt"), db.query("SELECT name FROM pragma_table_info('sync_chapter_states') WHERE name = 'readingAt'") { it.getString(1) })
                assertEquals(1L, db.scalar("SELECT COUNT(*) FROM sync_chapter_states"))
            }
            // Opened and read before anything else touches the store: an unread chapter with a place counts from its stamp.
            DesktopSyncDatabase(library).transaction { sql ->
                assertEquals(1_700_000_005_000L, SyncRecords(sql).lastUnreadAt(novel))
                assertEquals(1_700_000_005_000L, SyncRecords(sql).lastUnreadAt(novel) { true })
                sql.execute("UPDATE sync_chapter_states SET readingAt = 1700000009000 WHERE id = ?", listOf(id))
                assertEquals(1_700_000_009_000L, SyncRecords(sql).lastUnreadAt(novel))
                assertEquals(null, SyncRecords(sql).lastUnreadAt(novel) { false })
            }
        }
        // Once more: nothing is upgraded twice, and nothing is lost.
        LocalLibrary(dir).use { library ->
            library.extensionRead { db ->
                assertEquals(1L, db.scalar("SELECT COUNT(*) FROM sync_chapter_states WHERE readingAt = 1700000009000"))
            }
        }
    }

    @Test fun version24GainsSourceBookFilesAndChapterIdentities() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).close()
        // The database the released 0.1.0-alpha.28 wrote: none of the source book tables yet.
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            for (table in listOf("source_chapter_identities", "source_file_requests", "novel_files")) db.execute("DROP TABLE IF EXISTS $table")
            db.execute("PRAGMA user_version=24")
        }
        repeat(2) {
            LocalLibrary(dir).use { library ->
                library.extensionRead { db ->
                    assertEquals(DESKTOP_SCHEMA_VERSION, db.scalar("PRAGMA user_version"))
                    for (table in listOf("source_chapter_identities", "source_file_requests", "novel_files")) {
                        assertEquals(table, 1L, db.scalar("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$table'"))
                    }
                    assertEquals(1L, db.scalar("SELECT COUNT(*) FROM pragma_table_info('novel_files') WHERE name='storedAs'"))
                    assertEquals(0L, db.scalar("SELECT COUNT(*) FROM source_chapter_identities"))
                }
            }
        }
    }

    /** Version 27 keeps what the old chapter numbers of a source EPUB mean. It changes nothing in the library by itself. */
    @Test fun version26GainsTheOldChapterNumbers() {
        val dir = temp.newFolder().toPath()
        val key = NovelKey(17, "/n/1")
        val book = NumberedBook(NumberedBook.PERSUASION, temp.newFile().toPath())
        val before = LocalLibrary(dir).use { library ->
            with(NumberedBook) { library.storeNumbered(key, book) }
            library.markChapters(listOf(ChapterKey(key, "/n/1/1")), true, 5L)
            library.book(key)
        }
        // The database the released 0.1.0-alpha.32 wrote.
        val added = listOf("epub_numbers", "epub_moves", "numbered_marks", "sync_devices")
        val triggers = listOf("numbered_mark_read", "numbered_mark_place", "numbered_mark_begun", "numbered_mark_asked", "numbered_mark_passed")
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            triggers.forEach { db.execute("DROP TRIGGER $it") }
            added.forEach { db.execute("DROP TABLE $it") }
            db.execute("PRAGMA user_version=26")
        }
        repeat(2) {
            LocalLibrary(dir).use { library ->
                assertEquals(27L, DESKTOP_SCHEMA_VERSION)
                library.extensionRead { db ->
                    assertEquals(27L, db.scalar("PRAGMA user_version"))
                    for (table in added) assertEquals(table, 0L, db.scalar("SELECT COUNT(*) FROM $table"))
                    assertEquals(triggers.toSet(), db.query("SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'numbered_mark_*'") { it.getString(1) }.toSet())
                }
                assertEquals(before, library.book(key))
                assertFalse(library.hasLastingChapters(key))
            }
        }
        // The version before refuses a library whose chapters may have other addresses, as this one refuses a later one.
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { it.execute("PRAGMA user_version=28") }
        org.junit.Assert.assertThrows(UnsupportedDesktopDatabaseException::class.java) { LocalLibrary(dir) }
    }

    private fun downgradeToVersionTwelve(dir: Path) {
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("library.sqlite")}").use { db ->
            db.execute("DROP TABLE sync_resumes")
            db.execute("ALTER TABLE sync_chapter_states DROP COLUMN chapterTitle")
            db.execute("ALTER TABLE sync_chapter_states DROP COLUMN chapterNumber")
            db.execute("PRAGMA user_version=12")
        }
    }

    private fun Connection.scalar(sql: String): Long = query(sql) { it.getLong(1) }.single()
}
