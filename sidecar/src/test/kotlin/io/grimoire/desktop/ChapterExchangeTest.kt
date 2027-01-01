package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.*
import io.grimoire.reading.sync.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class ChapterExchangeTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = NovelKey(17L, "/book")
    private val novel = checkNotNull(DesktopLibraryMirror.syncNovelId(key))
    private val chapters = listOf("/a", "/b", "/c").map { Chapter(it, "Chapter $it") }
    private val stamp = Hlc(1_700_000_000_000, 1, "device")

    private fun library(): LocalLibrary = LocalLibrary(temp.newFolder().toPath()).also {
        it.remember(key, Novel(key.url, "Book", Language.EN), chapters)
        it.favorite(key, true)
    }

    private fun SyncSql.verify(verify: Boolean) {
        saveLedger(key, Ledger(mapOf("/b" to Fact(doubted = true, verifying = verify)), protectedBook = true))
    }

    @Test fun splitAndReleaseWithoutTouchingFrozenReplay() {
        library().use { lib ->
            lib.extensionWrite { db -> runBlocking {
                db.markStore().transactionWithSql { sql, sync ->
                    sync.saveState(SyncState("test", "device"))
                    sql.verify(true)
                    val edit = SyncEdit.PutChapterMarks(novel, true, ReadCause.BULK, stamp.wallMillis,
                        chapters.map { ChapterMark(it.url, it.name, null) })
                    val frozen = sync.enqueue(edit, stamp, null).copy(batch = "token", fallback = true, batchStart = 1, batchSize = 1)
                    sync.replace(frozen)
                    val queued = sync.enqueue(edit, stamp, stamp, 77, "epoch", "2")
                    assertTrue(guardChapterQueue(sql, sync, listOf(frozen, queued)))
                    val (first, second) = sync.queued(0, 10)
                    assertEquals(frozen, first)
                    assertEquals(listOf("/a", "/c"), (second.edit as SyncEdit.PutChapterMarks).chapters.map { it.chapterUrl })
                    assertEquals("1", second.unchangedIndices)
                    assertEquals("epoch", second.requestEpoch)
                    assertNull(queued.splitChapterMarks(setOf(1, 2)) { _, _ -> }?.requestEpoch)
                    assertEquals("VERIFY", db.recoveryItems(key).single().reason)
                    sync.dequeue(listOf(frozen.position))
                    sql.verify(false)
                    guardWaitingChapters(sql, sync)
                    val released = sync.queued(second.position, 10).single()
                    assertEquals(edit.copy(chapters = listOf(edit.chapters[1])), released.edit)
                    assertEquals(stamp, released.hlc)
                    assertEquals(stamp, released.notBefore)
                    assertEquals(77L, released.queuedWallMillis)
                    assertTrue(db.recoveryItems(key).isEmpty())
                }
            } }
        }
    }

    @Test fun repeatedFileEntriesStaySeparateAcrossBothPassesAndRetries() {
        val file = temp.newFile().toPath()
        for (version in 1..2) {
            Files.writeString(file, """{"version":$version,"novels":[{"sourceId":17,"url":"/book","title":"Book",
                "favorite":true,"resumeChapterUrl":"/b","chapters":[{"url":"/a","name":"One","read":true},
                {"url":"/b","name":"Two","read":true},{"url":"/b","name":"Three","privateMark":2,"read":true}]}]}""")
            library().use { lib ->
                for (now in listOf(55L, 66L)) lib.restoreBackup(readBackup(file), now)
                val book = checkNotNull(lib.book(key))
                assertEquals(setOf("/a"), book.readChapters)
                assertNull(book.resumeChapterUrl)
                assertEquals(listOf("Two", "Three"), book.recovery.map { it.title })
                lib.extensionRead { db ->
                    assertEquals(listOf(55L, 55L), db.query("SELECT imported_at FROM chapter_holds") { it.getLong(1) })
                }
            }
        }
    }

    @Test fun overlappingFilesKeepOneCopyOfEachOccurrenceRegardlessOfOrder() {
        val read = """{"url":"/b","name":"Two","read":true}"""
        val unread = """{"url":"/b","name":"Two","read":false,"readProgress":0.4}"""
        val reordered = """{"read":true,"name":"Two","url":"/b"}"""
        library().use { lib ->
            fun restore(time: Long, vararg chapters: String): RestoredLibrary {
                val file = temp.newFile().toPath()
                Files.writeString(file, """{"version":2,"createdAt":$time,"novels":[{"sourceId":17,"url":"/book","title":"Book",
                    "favorite":true,"lastReadAt":$time,"chapters":[${chapters.joinToString()}]}]}""")
                return lib.restoreBackup(readBackup(file), time)
            }
            assertEquals(3, restore(10, read, read, unread).reviewed)
            assertEquals(3, restore(20, unread, reordered, read).reviewed)
            assertEquals(3, restore(30, read, unread, read).reviewed)
            val held = lib.book(key)!!.recovery
            assertEquals(listOf(true, true, false), held.map { it.read })
            assertEquals(listOf(false, false, true), held.map { it.place })
            assertEquals(3, lib.backupSnapshot().omissions)
            lib.extensionRead { db ->
                assertEquals(listOf(10L, 10L, 10L), db.query("SELECT imported_at FROM chapter_holds") { it.getLong(1) })
            }
            val moved = unread.replace("0.4", "0.5")
            val other = read.replace("Two", "Another")
            assertEquals(3, restore(40, moved, read, other).reviewed)
            assertEquals(5, lib.book(key)!!.recovery.size)
            assertEquals(0, restore(50, """{"url":"/a","name":"One","read":true}""").reviewed)
        }
    }

    @Test fun restoreReportsReviewedEntriesAndClearsTheCountForAnOrdinaryFile() = runBlocking {
        library().use { lib ->
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                suspend fun restore(rows: String, count: Int) {
                    val file = temp.newFile().toPath()
                    Files.writeString(file, """{"version":2,"novels":[{"sourceId":17,"url":"/book","title":"Book",
                        "favorite":true,"chapters":[$rows]}]}""")
                    model.restoreBackup(file)
                    withTimeout(5000) {
                        model.state.first { !it.busy && it.backupNotice?.startsWith("Restored") == true && it.reviewed == count }
                    }
                }
                val row = """{"url":"/b","name":"Two","read":true}"""
                restore("$row,$row", 2)
                restore("""{"url":"/a","name":"One","read":true}""", 0)
            } finally { model.close() }
        }
    }

    @Test fun departedCopyIsListedWithoutMakingEitherExportIncomplete() = runBlocking {
        library().use { lib ->
            val old = lib.book(key)!!
            val list = (1..10).map { Chapter("/n/$it", "Chapter $it", 0L, it.toFloat(), locked = it == 1) }
            lib.remember(key, old.novel, list)
            val last = ChapterKey(key, list.last().url)
            lib.markChapters(listOf(last), true, stamp.wallMillis)
            lib.position(last, 0, 0, portable = PortableChapterProgress(0.5, 1, 0))
            lib.flush()
            val book = lib.remember(key, old.novel, list.dropLast(1))
            assertEquals(9, book.chapters.size)
            assertEquals(true, book.recovery.single().read)
            assertTrue(book.recovery.single().place)
            assertEquals(0, lib.backupSnapshot().omissions)
            val folder = temp.newFolder().toPath()
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                model.changeAutoBackupSettings { it.copy(folder = folder.toString()) }
                model.backUpNow()
                val status = withTimeout(5000) { model.state.first { it.lastAutoBackup != null && !it.autoBackupRunning } }
                assertEquals(0, status.omissions)
                assertTrue(status.backupReview)
                assertFalse(status.omissionWarning)
                assertTrue(lib.lastAutoBackup()!!.review)
                assertFalse(folder.toFile().listFiles()!!.single().name.contains("incomplete"))
                val manual = folder.resolve("manual.json.gz")
                model.createBackup(manual)
                withTimeout(5000) { model.state.first { !it.busy && Files.exists(manual) } }
                assertFalse(model.state.value.partialExport)
                assertTrue(readBackup(manual).novels.single().readChapters.isEmpty())
            } finally { model.close() }
        }
    }

    @Test fun incompleteBackupKeepsPreviousFileAndRequiresConsent() = runBlocking {
        val folder = temp.newFolder().toPath()
        library().use { lib ->
            lib.markChapters(listOf(ChapterKey(key, "/b")), true, stamp.wallMillis)
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                model.changeAutoBackupSettings { it.copy(folder = folder.toString()) }
                model.backUpNow()
                withTimeout(5000) { model.state.first { it.lastAutoBackup != null && !it.autoBackupRunning } }
                val original = folder.toFile().listFiles()!!.single()
                val bytes = original.readBytes()
                lib.extensionWrite { db -> JdbcSyncSql(db).verify(true) }
                model.backUpNow()
                val result = withTimeout(5000) { model.state.first { it.omissions > 0 && !it.autoBackupRunning } }
                assertTrue(result.omissionWarning)
                assertTrue(result.keptComplete)
                assertEquals(1, result.omissions)
                model.acknowledgeOmissions()
                assertTrue(checkNotNull(lib.lastAutoBackup()).warned)
                assertArrayEquals(bytes, original.readBytes())
                val partial = folder.toFile().listFiles()!!.single { "incomplete" in it.name }
                assertTrue(readBackup(partial.toPath()).novels.single().readChapters.isEmpty())
                val manual = folder.resolve("manual.json.gz")
                model.createBackup(manual)
                withTimeout(5000) { model.state.first { it.partialExport && !it.busy } }
                assertEquals(1, model.state.value.partialOmissions)
                assertFalse(Files.exists(manual))
                model.answerPartial(true)
                withTimeout(5000) { model.state.first { !it.partialExport && !it.busy } }
                assertTrue(Files.exists(manual))
            } finally { model.close() }
        }
    }

    @Test fun deferredAndroidPlaceKeepsItsOriginalProgressFormat() {
        val backup = temp.newFile().androidPlaces(key, chapters = """
            {"url":"/b","name":"Chapter /b","readProgress":0.76,"readAnchorItemIndex":5,"readAnchorItemOffset":8}
        """)
        library().use { lib ->
            lib.extensionWrite { db -> JdbcSyncSql(db).verify(true) }
            lib.restoreBackup(backup, 120)
            val old = lib.book(key)!!
            assertEquals("VERIFY", old.recovery.single().reason)
            val confirmed = lib.remember(key, old.novel, chapters)
            assertEquals(PortableChapterProgress(0.0, 5, 8), confirmed.portableProgress["/b"])
            assertNull(lib.chapterProgress(ChapterKey(key, "/b")))
        }
    }

    @Test fun onlyTheUniqueTemporaryOfferIsRestoredAfterConfirmation() {
        val file = temp.newFile().toPath()
        Files.writeString(file, """{"version":2,"novels":[{"sourceId":17,"url":"/book","title":"Book",
            "favorite":true,"chapters":[{"url":"/b","name":"Chapter /b","privateMark":2,
            "firstReadAt":1234,"read":true}]}]}""")
        library().use { lib ->
            lib.extensionWrite { db -> JdbcSyncSql(db).verify(true) }
            lib.restoreBackup(readBackup(file), 98)
            val old = checkNotNull(lib.book(key))
            assertTrue(old.readChapters.isEmpty())
            assertEquals("VERIFY", old.recovery.single().reason)
            val confirmed = lib.remember(key, old.novel, chapters)
            assertTrue(confirmed.recovery.isEmpty())
            assertTrue("/b" in confirmed.incognitoRead)
            assertEquals(1234L, confirmed.firstReadAt["/b"])
        }
    }

    @Test fun laterOpposingActionDoesNotEraseEarlierPlace() {
        library().use { lib ->
            lib.extensionWrite { db -> runBlocking {
                db.markStore().transactionWithSql { sql, sync ->
                    sync.saveState(SyncState("test", "device"))
                    sql.verify(true)
                    val edit = SyncEdit.PutChapterState(SyncIds.chapterId(novel, "/b"), novel, "/b",
                        ReadIntent(true, ReadCause.EXPLICIT), progress = ChapterProgress(0.4))
                    sync.enqueue(edit, stamp, null)
                    guardWaitingChapters(sql, sync)
                    val newer = edit.copy(read = ReadIntent(false, ReadCause.EXPLICIT), progress = null)
                    sync.enqueue(newer, stamp.after("device"), stamp)
                    sql.verify(false)
                    guardWaitingChapters(sql, sync)
                    assertEquals(listOf(newer, edit.copy(read = null)), sync.queued(0, 10).map { it.edit })
                }
            } }
        }
    }

    @Test fun anOfferMergesWithOlderReadingButYieldsToALaterAction() {
        val file = temp.newFile().toPath()
        Files.writeString(file, """{"version":2,"novels":[{"sourceId":17,"url":"/book","title":"Book",
            "favorite":true,"chapters":[{"url":"/b","name":"Chapter /b","read":true}]}]}""")
        for (actsLater in listOf(false, true)) library().use { lib ->
            val b = ChapterKey(key, "/b")
            lib.position(b, 0, 0, portable = PortableChapterProgress(0.2, 1, 0))
            lib.flush()
            lib.extensionWrite { db -> JdbcSyncSql(db).verify(true) }
            lib.restoreBackup(readBackup(file), 98)
            val held = checkNotNull(lib.book(key))
            assertEquals("VERIFY", held.recovery.single().reason)
            if (actsLater) lib.markChapters(listOf(b), false, stamp.wallMillis)
            val confirmed = lib.remember(key, held.novel, chapters)
            assertTrue(confirmed.recovery.isEmpty())
            assertEquals(!actsLater, "/b" in confirmed.readChapters)
        }
    }

    @Test fun incompleteBackupsAreOwnedSoTheyRotate() = runBlocking {
        val folder = temp.newFolder().toPath()
        library().use { lib ->
            lib.markChapters(listOf(ChapterKey(key, "/b")), true, stamp.wallMillis)
            lib.extensionWrite { db -> JdbcSyncSql(db).verify(true) }
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false))
            try {
                model.changeAutoBackupSettings { it.copy(folder = folder.toString()) }
                var last: String? = null
                repeat(AUTO_BACKUP_RETENTION + 2) {
                    model.backUpNow()
                    last = withTimeout(5000) { model.state.first {
                        it.lastAutoBackup?.fileName.let { name -> name != null && name != last } && !it.autoBackupRunning
                    } }.lastAutoBackup?.fileName
                }
                val names = folder.toFile().list()!!.toSet()
                assertEquals(AUTO_BACKUP_RETENTION, names.size)
                assertTrue(last in names)
                assertEquals(names, lib.ownedAutoBackups())
            } finally { model.close() }
        }
    }
}
