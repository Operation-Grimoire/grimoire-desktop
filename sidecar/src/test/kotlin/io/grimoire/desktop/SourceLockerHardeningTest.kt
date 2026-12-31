package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class SourceLockerHardeningTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir by lazy { temp.newFolder().toPath() }
    private val path by lazy { Files.write(temp.newFile("Book.epub").toPath(), EpubSourceTest.book()) }
    private val key = NovelKey(LibraryRows.SOURCE, "/n/1")
    private val id = SyncIds.novelId(key.sourceId, key.url)
    private val file by lazy { NovelFile(Files.newInputStream(path).use(LocalBooks::sha256),
        Files.size(path), "epub", "application/epub+zip", "Book.epub") }
    private val stamp = Hlc(1_770_000_000_000L, 0, "dev_a")
    private val features = SyncFeatures(sourceBookFiles = true)
    private fun record(held: NovelFile?) = SyncRecord.Novel(id, key.sourceId, key.url, true, 1,
        NovelSnapshot("Story", null, null, "Books"), seq = 1, hlc = stamp, file = held)

    private class Session(override val accountId: String) : SyncSession {
        override val endpoint = "https://sync.test"
        override suspend fun idToken(forceRefresh: Boolean) = "fixture"
    }

    private val accounts = object : SyncAccounts {
        override val session = MutableStateFlow<SyncSession?>(Session("A"))
        override suspend fun end(accountId: String) { session.value = null }
    }
    private val reached = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private var accountFailure: SyncRemoteException? = null
    private suspend fun hold() {
        accountFailure?.let { throw it }
        reached.complete(Unit)
        withTimeout(10_000) { release.await() }
    }
    private val fake = BookLockerTest.FakeLocker(FakeSyncService()).apply { enabled = true }
    private inner class Remote : BookLockerRemote by fake {
        override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
            assertEquals(file, expected)
            Files.copy(path, target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            hold()
            return file
        }
        override suspend fun deleteFile(novelId: String, expectedSha256: String): DeletedBookFile {
            assertEquals(file.sha256, expectedSha256)
            hold()
            return DeletedBookFile(record(null), 0)
        }
        override suspend fun upload(sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
            open: () -> InputStream): Boolean {
            hold()
            return true
        }
        var preparing: (suspend () -> BookDownload)? = null
        override suspend fun prepareDownload(novelId: String): BookDownload =
            preparing?.invoke() ?: BookDownload("https://store.test/$novelId", "2026-12-01T00:15:00Z", file)
        // As the real locker: the permission is asked directly before the request, and null says it was taken back.
        override suspend fun uploadIfAllowed(sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
            consent: suspend () -> SourceFileConsent, open: () -> InputStream): Boolean? {
            val answer = consent()
            if (!answer.holds() || SyncIds.novelId(sourceId, novelUrl) !in answer.novelIds) return null
            return upload(sourceId, novelUrl, file, features, open)
        }
    }
    private val remote = Remote()
    private val lockers = object : BookLockers {
        override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T = block(remote)
    }

    private inner class Device : LibraryRows(LocalLibrary(dir)), AutoCloseable {
        val db = DesktopSyncDatabase(library)
        // The mirror writes what a refused file leaves, in the transaction that drops the edit.
        val store = SqlSyncStore(db, DesktopLibraryMirror())
        val books = DesktopBookLocker(db, library, lockers, { accounts.session.value })
        suspend fun seed(held: NovelFile? = file, account: String = "A") {
            accounts.session.value = Session(account)
            save(Book(1))
            db.transaction { LibraryAccount(it).claim(account) }
            store.transaction {
                saveState(SyncState(account, "dev_a", features = features))
                put(record(held), 1)
            }
        }
        fun arm(account: String = "A") {
            books.automatic(true)
            library.keepSourceEpub(key, path, "Book", 5L, account)
        }
        fun armed() = long("SELECT manual OR autoUpload FROM novel_files WHERE novelId=?", id)
        suspend fun view() = books.views(accounts.current()!!.accountId).getValue("${key.sourceId}:${key.url}")
        override fun close() = library.close()
    }

    @Test fun replaceKeepsImportsSeparateFromBothSourceCopies() = runBlocking {
        val imported = Device().use { a ->
            a.seed()
            val imported = a.library.importLocalBook(parseLocalBook(path), 1L)
            a.db.transaction { LibraryAccount(it).replaceLibrary("B") }
            a.seed(account = "B")
            val other = a.save(Book(2, sourceId = key.sourceId + 1))
            a.library.keepSourceEpub(key, path, "Book", 2L)
            a.library.keepSourceEpub(other, path, "Book", 3L)
            a.books.deleteDownload(key)
            assertNotNull(a.library.sourceOriginal(other))
            a.books.deleteDownload(other)
            assertNotNull(a.library.importedOriginal(imported.key))
            imported
        }
        Device().use { a ->
            a.db.transaction { LibraryAccount(it).replaceLibrary("A") }
            a.seed()
            a.library.extensionWrite { it.putBook(imported.copy(chapters = emptyList())) }
            a.books.restoreKept()
            assertEquals(imported.chapters.size, a.library.book(imported.key)!!.downloaded.size)
            assertEquals(-1L, Files.mismatch(path, a.library.importedOriginal(imported.key)!!))
        }
    }

    @Test fun lateDeleteCannotClearAnotherAccountsCloudPointerOrConsent() = runBlocking {
        Device().use { d ->
            d.seed()
            val deleted = async { d.books.deleteFromCloud(key.url, key.sourceId, file.sha256) }
            withTimeout(5000) { reached.await() }
            d.books.reset()
            accounts.end("A")
            d.db.leaveAccount("A")
            d.seed(account = "B")
            d.arm("B")
            release.complete(Unit)
            assertFalse(deleted.await())
            assertEquals(1L, d.armed())
            assertEquals(file.sha256, d.view().cloudHash)
        }
    }

    @Test fun lateDownloadCannotReplaceNewLocalEditionOrCrossSessions() = runBlocking {
        Device().use { d ->
            d.seed()
            val pending = async { d.books.download(key.url, key.sourceId) }
            withTimeout(5000) { reached.await() }
            val other = Files.write(temp.newFile("new.epub").toPath(), EpubSourceTest.book(listOf("New" to "Here")))
            d.library.keepSourceEpub(key, other, "Book", 1L)
            release.complete(Unit)
            assertFalse(pending.await())
            assertEquals(-1L, Files.mismatch(other, d.library.sourceOriginal(key)!!))
            assertFalse(d.view().localMatchesCloud)
        }
    }

    @Test fun sameHashInAnotherSessionCannotCompleteDownload() = runBlocking {
        Device().use { d ->
            d.seed()
            val pending = async { d.books.download(key.url, key.sourceId) }
            withTimeout(5000) { reached.await() }
            d.books.reset()
            d.seed(account = "B")
            release.complete(Unit)
            assertFalse(pending.await())
            assertNull(d.library.sourceOriginal(key))
            assertTrue(d.library.book(key)!!.downloaded.isEmpty())
        }
    }

    @Test fun lateUploadCannotQueueAfterCloudRevisionChanges() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            val pending = async { d.books.upload("A", remote) { fail("Stale upload was queued") } }
            withTimeout(5000) { reached.await() }
            d.exec("UPDATE sync_novels SET seq=seq+1")
            release.complete(Unit)
            assertFalse(pending.await())
        }
    }

    @Test fun privacyChangeCancelsAutoOpenButKeepsExplicitDownload() = runBlocking {
        Device().use { d ->
            d.seed()
            val online = AtomicBoolean(true)
            val model = desktopReaderModel(d.library, "test", online)
            try {
                val sync = DesktopSync(accounts, d.library, model, online, "test", lockers = lockers)
                model.openSaved(d.library.book(key)!!)
                withTimeout(5000) { model.state.first { it.view == View.BOOK && !it.busy } }
                model.setHistoryRecording(false)
                withTimeout(5000) { model.state.first { !it.historyRecording } }
                val opening = async { sync.downloadAndRead(key) }
                withTimeout(5000) { reached.await() }
                model.setHistoryRecording(true)
                withTimeout(5000) { model.state.first { it.historyRecording } }
                release.complete(Unit)
                assertTrue(opening.await())
                assertEquals(View.BOOK, model.state.value.view)
                assertNotNull(d.library.sourceOriginal(key))
                assertEquals(0L, d.library.book(key)!!.lastReadAt)
                assertNull(d.library.book(key)!!.resumeChapterUrl)
                for (table in listOf("opened_history", "chapter_progress", "sync_outbox", "sync_resumes")) {
                    assertEquals(table, 0L, d.long("SELECT count(*) FROM $table"))
                }
            } finally { model.close() }
        }
    }

    @Test fun libraryResumeOpensDownloadedBookWithoutGoingToDetails() = runBlocking {
        Device().use { d ->
            d.seed()
            val online = AtomicBoolean(true)
            val model = desktopReaderModel(d.library, "test", online)
            try {
                val sync = DesktopSync(accounts, d.library, model, online, "test", lockers = lockers)
                assertEquals(View.LIBRARY, model.state.value.view)
                release.complete(Unit)
                assertTrue(sync.downloadAndRead(key))
                val reader = withTimeout(5000) { model.state.first { it.view == View.READER } }
                assertEquals(key, reader.book?.key)
                assertEquals(reader.book?.chapters?.first(), reader.chapter)
            } finally { model.close() }
        }
    }

    @Test fun legacyChaptersRemainReadableAndUnmappedStateBlocksReplacement() = runBlocking {
        Device().use { d ->
            d.seed()
            val (novel, chapters) = parseSourceEpub(path, key.url, "Book")
            d.library.storeSourceEpub(key, novel, chapters, 1L)
            val second = ChapterKey(key, "/n/1/1")
            d.library.markChapters(listOf(second), true, 2L)
            d.library.recordOpenedChapter(DesktopOpenedChapter(second, "Book", "Two"), 3L)
            val before = d.library.book(key)!!
            assertTrue(d.view().local && d.view().inCloud && !d.view().canUpload && !d.view().localMatchesCloud)
            assertFalse(d.books.download(key.url, key.sourceId))
            assertFalse(reached.isCompleted)
            // Another edition without the chapter that was read: what was read stays beside the list, not in it.
            val other = Files.write(temp.newFile("changed.epub").toPath(), EpubSourceTest.book(listOf("One" to "Here")))
            val replaced = d.library.keepSourceEpub(key, other, "Book", 4L)!!
            assertEquals(listOf("One"), replaced.chapters.map { it.name })
            assertTrue(replaced.chapters.all { hasLastingAddress(it.url) })
            assertTrue(replaced.readChapters.isEmpty())
            assertEquals(1L, d.long("SELECT count(*) FROM source_chapter_identities WHERE listed=0"))
            assertEquals(1L, d.long("SELECT count(*) FROM reading_states WHERE chapter_url GLOB 'absent:*'"))
            assertEquals(-1L, Files.mismatch(other, d.library.sourceOriginal(key)!!))
            // The file with that chapter again lists it, and what was read of it is its own again.
            val again = d.library.keepSourceEpub(key, path, "Book", 5L)!!
            assertEquals(setOf("/n/1/1"), before.readChapters)
            assertEquals(setOf(again.chapters[1].url), again.readChapters)
            assertEquals(0L, d.long("SELECT count(*) FROM source_chapter_identities WHERE listed=0"))
            assertTrue(d.view().localMatchesCloud)
        }
    }

    /** Commit the same frozen batch and answer as reading-core. Deliberately never deliver a SyncReport. */
    private suspend fun Device.commitAnswer(result: EditResult) {
        val bridge = LockerSettlement(store, object : SyncRemote by FakeSyncService().remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                PushResponse(listOf(result), stamp.wallMillis, features = features)
        })
        val edit = SyncEdit.PutNovel(id, key.sourceId, key.url, file = file)
        val pending = bridge.transaction {
            enqueue(edit, stamp, null).also { replace(it.copy(batch = "pending")) }
        }
        bridge.push("dev_a", "pending", listOf(StampedEdit(edit, stamp)))
        bridge.transaction {
            dequeue(listOf(pending.position))
            if (result is EditResult.Accepted) put(result.record, 1L)
            else if (result is EditResult.Rejected) BookFileRefusal.of(id, file, result)?.let { fileRefused(it, features) }
        }
    }

    @Test fun conflictWithNullWinnerSurvivesRestartBeforeReport() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            d.commitAnswer(EditResult.Accepted(EditResult.Outcome.APPLIED, record(null)))
        }
        Device().use { d ->
            assertEquals(0L, d.armed())
            assertFalse(d.books.upload("A", remote) { fail("Disarmed request queued") })
            assertEquals(-1L, Files.mismatch(path, d.library.sourceOriginal(key)!!))
        }
    }

    @Test fun fileMissingBudgetSurvivesRestarts() = runBlocking {
        val missing = EditResult.Rejected(Rejection.ID_MISMATCH, detail = "file_missing")
        Device().use { d ->
            d.seed(null)
            d.arm()
            d.commitAnswer(missing)
        }
        Device().use { d ->
            assertEquals(1L, d.armed())
            assertEquals(1L, d.long("SELECT retries FROM source_file_requests"))
            d.commitAnswer(missing)
        }
        Device().use { d ->
            assertEquals(0L, d.armed())
            assertFalse(d.books.upload("A", remote) { fail("Retried twice") })
            d.books.uploadAgain(key.url, key.sourceId)
            assertEquals(1L, d.armed())
            assertEquals(0L, d.long("SELECT count(*) FROM source_file_requests"))
        }
    }

    @Test fun reportsAreScopedToAccountAndRequestedHashEvenWithLegacyConflicts() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            d.seed(file, "B")
            d.books.synced(SyncReport(fileConflicts = listOf(BookFileConflict(id, file, null))), "B")
            assertEquals(1L, d.armed())
            d.seed(null)
            d.books.synced(SyncReport(fileConflicts = listOf(BookFileConflict(id, file.copy(sha256 = "0".repeat(64)), null))))
            assertEquals(1L, d.armed())
            val otherName = file.copy(fileName = "Other.epub")
            d.seed(otherName)
            d.books.synced(SyncReport(fileConflicts = listOf(BookFileConflict(id, file, otherName))))
            assertEquals(0L, d.armed())
            assertTrue(d.view().localMatchesCloud && d.view().inCloud)
            assertEquals(-1L, Files.mismatch(path, d.library.sourceOriginal(key)!!))
            assertFalse(d.books.upload("A", remote) { fail("Already saved") })
        }
    }

    @Test fun foldingEitherWithOrWithoutDestinationRetainsOriginalAndMovesQueuedConsent() = runBlocking {
        Device().use { d ->
            d.seed(null)
            for (n in 2..3) {
                val absolute = d.saveRaw("https://books.test/n/$n", "Story", null, null)
                val relative = d.key(n)
                if (n == 2) d.save(Book(n))
                val old = SyncIds.novelId(absolute.sourceId, absolute.url)
                val next = SyncIds.novelId(relative.sourceId, relative.url)
                d.books.automatic(true)
                d.library.keepSourceEpub(absolute, path, "Book", 1L, "A")
                val second = d.library.book(absolute)!!.chapters[1].url
                d.library.markChapters(listOf(ChapterKey(absolute, second)), true, 2L)
                d.store.transaction { enqueue(SyncEdit.PutNovel(old, absolute.sourceId, absolute.url, file = file), stamp, null) }
                d.exec("INSERT INTO book_locker_files VALUES('A',?,'local')", old)
                d.library.foldBooks(mapOf(absolute to relative))
                assertNull(d.library.book(absolute))
                assertEquals(-1L, Files.mismatch(path, d.library.sourceOriginal(relative)!!))
                assertTrue(second in d.library.book(relative)!!.readChapters)
                assertNotNull(d.library.downloaded(ChapterKey(relative, second)))
                assertEquals("A", d.text("SELECT uploadAccount FROM novel_files WHERE novelId=? AND autoUpload=1", next))
                assertEquals("local", d.text("SELECT state FROM book_locker_files WHERE novelId=?", next))
                assertEquals(0L, d.long("SELECT count(*) FROM sync_outbox WHERE record=?", old))
            }
        }
    }

    @Test fun oversizedSourceIsNeverArmedEvenAfterRestart() = runBlocking {
        // A self-extracting ZIP can have arbitrary leading data. A sparse prefix avoids a huge allocation.
        val large = temp.newFile("large.epub").toPath()
        java.io.RandomAccessFile(large.toFile(), "rw").use {
            it.seek(LocalBooks.MAX_FILE_SIZE + 1 - Files.size(path))
            it.write(Files.readAllBytes(path))
        }
        Device().use { d ->
            d.seed(null)
            d.books.automatic(true)
            d.library.keepSourceEpub(key, large, "Book", 1L, "A")
            assertEquals(0L, d.armed())
        }
        Device().use { d ->
            assertEquals(LocalBooks.MAX_FILE_SIZE + 1, Files.size(d.library.sourceOriginal(key)!!))
            d.books.uploadAgain(key.url, key.sourceId)
            assertEquals(0L, d.armed())
            d.books.refreshStatusIfNeeded("A", remote)
            val before = fake.statusCalls
            assertFalse(d.books.upload("A", remote) { fail("Oversized upload") })
            assertEquals(before, fake.statusCalls)
            assertFalse(reached.isCompleted)
        }
    }

    @Test fun sourceTransfersPropagateFinalAccountRefusals() = runBlocking {
        Device().use { d ->
            for (failure in listOf(SyncRemoteException(RemoteFailure.SIGNED_OUT),
                SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices"))) {
                accountFailure = failure
                d.seed()
                assertSame(failure, runCatching { d.books.download(key.url, key.sourceId) }.exceptionOrNull())
                assertSame(failure, runCatching { d.books.deleteFromCloud(key.url, key.sourceId, file.sha256) }.exceptionOrNull())
                d.seed(null)
                d.arm()
                assertSame(failure, runCatching { d.books.upload("A", remote) { fail("Queued") } }.exceptionOrNull())
                d.books.deleteDownload(key)
                assertTrue(d.books.transfers.value.isEmpty())
            }
        }
    }

    @Test fun staleDownloadReportsMissingAndRequestsRefresh() = runBlocking {
        Device().use { d ->
            d.seed(null)
            var refreshed = false
            val books = DesktopBookLocker(d.db, d.library, lockers, { accounts.session.value }, changed = { refreshed = true })
            assertFalse(books.download(key.url, key.sourceId))
            assertTrue(refreshed)
            assertEquals(BookTransfer.Failed(BookFileProblem.NOT_FOUND, false), books.transfers.value["${key.sourceId}:${key.url}"])
        }
    }

    @Test fun consentHoldsOnlyWhileTheBookIsStillAllowed() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            val ids = setOf(id)
            val kept = d.books.consent("A", ids)
            assertEquals(ids, kept.novelIds)
            assertTrue(kept.holds())
            // Taking the favorite back, the permission or the account away is seen at the request, not at the look.
            d.exec("UPDATE books SET favorite=0")
            assertFalse(kept.holds())
            d.exec("UPDATE books SET favorite=1")
            assertTrue(d.books.consent("A", ids).holds())
            d.exec("UPDATE novel_files SET autoUpload=0, manual=0")
            assertTrue(d.books.consent("A", ids).novelIds.isEmpty())
            d.exec("UPDATE novel_files SET autoUpload=1")
            val again = d.books.consent("A", ids)
            assertTrue(again.holds())
            d.books.reset()
            assertFalse(again.holds())
            assertTrue(d.books.consent("B", ids).novelIds.isEmpty())
        }
    }

    @Test fun anUploadWithdrawnAtTheRequestIsNotQueued() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            val consent = d.books.consent("A", setOf(id))
            d.exec("UPDATE novel_files SET autoUpload=0, manual=0")
            assertNull(remote.uploadIfAllowed(key.sourceId, key.url, file, features, { consent }) { fail("Sent a withdrawn file"); throw AssertionError() })
        }
    }

    @Test fun lastCopyTellsTheFourStatesAndNeverWaitsForever() = runBlocking {
        Device().use { d ->
            d.seed()
            d.arm()
            val local = d.library.sourceFileIdentity(key)!!
            remote.preparing = null
            // The cloud holds another file than the stored `file` constant: judge by what is kept here.
            remote.preparing = { BookDownload("https://store.test/x", "2026-12-01T00:15:00Z", file.copy(sha256 = local.first, size = local.second)) }
            assertEquals(DesktopBookLocker.LastCopy.SAME to local, d.books.lastCopy(key))
            remote.preparing = { BookDownload("https://store.test/x", "2026-12-01T00:15:00Z", file.copy(sha256 = "f".repeat(64))) }
            assertEquals(DesktopBookLocker.LastCopy.OTHER, d.books.lastCopy(key).first)
            remote.preparing = { throw BookNotFoundException(id, "None (HTTP 404)") }
            assertEquals(DesktopBookLocker.LastCopy.ONLY, d.books.lastCopy(key).first)
            remote.preparing = { throw java.io.IOException("offline") }
            assertEquals(DesktopBookLocker.LastCopy.UNKNOWN, d.books.lastCopy(key).first)
            remote.preparing = { awaitCancellation() }
            assertEquals(DesktopBookLocker.LastCopy.UNKNOWN, d.books.lastCopy(key).first)
        }
    }

    @Test fun deletingWhatWasWarnedAboutLeavesAnotherFileAlone() = runBlocking {
        Device().use { d ->
            d.seed()
            d.arm()
            val warned = d.library.sourceFileIdentity(key)!!
            val other = Files.write(temp.newFile("other.epub").toPath(), EpubSourceTest.book(listOf("New" to "Here")))
            d.library.keepSourceEpub(key, other, "Book", 7L)
            assertFalse(d.books.deleteDownload(key, warned))
            assertNotNull(d.library.sourceOriginal(key))
            assertTrue(d.books.deleteDownload(key, d.library.sourceFileIdentity(key)))
            assertNull(d.library.sourceOriginal(key))
        }
    }

    @Test fun savingAutomaticallyOffForgetsUnsentChoicesButNotRequestedOnes() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            assertEquals(1L, d.long("SELECT autoUpload FROM novel_files WHERE novelId=?", id))
            d.library.setAutoUploadSourceBooks(false)
            assertEquals(0L, d.long("SELECT autoUpload FROM novel_files WHERE novelId=?", id))
            d.exec("UPDATE novel_files SET manual=1")
            d.library.setAutoUploadSourceBooks(false)
            assertEquals(1L, d.long("SELECT manual FROM novel_files WHERE novelId=?", id))
        }
    }

    @Test fun aBookOnALockedHiddenShelfIsNeverSentOrShown() = runBlocking {
        Device().use { d ->
            d.seed(null)
            d.arm()
            val shelf = d.category("Private", hidden = true)
            d.save(Book(1, category = shelf))
            // The shelf is locked: nothing of the book leaves, and nothing of it is listed.
            assertTrue(d.books.consent("A", setOf(id)).novelIds.isEmpty())
            assertFalse(d.books.views("A").containsKey("${key.sourceId}:${key.url}"))
            val outside = d.category("Public")
            d.save(Book(1, category = outside))
            assertEquals(setOf(id), d.books.consent("A", setOf(id)).novelIds)
        }
    }
}
