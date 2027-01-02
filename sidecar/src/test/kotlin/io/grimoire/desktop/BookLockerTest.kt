package io.grimoire.desktop

import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.RemoteFailure

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.storage.decodeReadingStateRecord
import io.grimoire.reading.sync.BookFetchState
import io.grimoire.reading.sync.BookDownload
import io.grimoire.reading.sync.BookFileBlockedException
import io.grimoire.reading.sync.BookFileMismatchException
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookLockerUnavailableException
import io.grimoire.reading.sync.BookNotFoundException
import io.grimoire.reading.sync.BookStorageExceededException
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Imported books (EPUB and TXT) between the desktop and Android through sync and the Book Locker: one novel
 * for one file on both, its upload with the novel's record, a download from another device with what was
 * read there, deleting the cloud copy, and the cases where no file goes, none of which holds back the
 * library's sync. The Book Locker is [FakeLocker], in memory; [BookLockerHttpTest] has it over HTTP.
 */
class BookLockerTest {
    @get:Rule val temp = TemporaryFolder()

    private val service = FakeSyncService()
    private val locker = FakeLocker(service)
    private val opened = ArrayList<AutoCloseable>()
    private var seed = 0L

    @After fun close() = opened.asReversed().forEach { it.close() }

    private val hourAgo = System.currentTimeMillis() - 3_600_000L

    /** One desktop install: its library, its sync, and its Book Locker files over [locker]. */
    private inner class Desktop(private val clock: () -> Long = System::currentTimeMillis) {
        val dir: Path = temp.newFolder().toPath()
        val library = LocalLibrary(dir).also { opened += it }
        val rows = LibraryRows(library)
        private val database = DesktopSyncDatabase(library)
        private val mirror = DesktopLibraryMirror(Random(++seed))
        val engine = SyncEngine(ACCOUNT, syncDevice("1.0"), SqlSyncStore(database, mirror), service.remote, random = Random(++seed))
        private var prepared = false
        var activeSession: SyncSession = Session
        /** How often the person asked for an upload that the scheduler sends at once. */
        var uploadsAsked = 0
        val books = DesktopBookLocker(
            database, library,
            lockers = object : BookLockers {
                override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T = block(locker)
            },
            session = { activeSession },
            uploadAsked = { uploadsAsked++ },
            random = { 0.0 },
            space = { Long.MAX_VALUE },
            now = clock,
        )

        fun sync(): SyncReport = runBlocking {
            if (!prepared) {
                database.transaction { LibraryAccount(it).claim(ACCOUNT); mirror.install(it) }
                prepared = true
            }
            syncWithBookFiles(engine, ACCOUNT, books, locker)
        }

        fun fetch(): SyncReport = runBlocking {
            if (!prepared) {
                database.transaction { LibraryAccount(it).claim(ACCOUNT); mirror.install(it) }
                prepared = true
            }
            val report = checkNotNull(engine.fetch())
            applyPulledBookFiles(books, report, ACCOUNT, locker)
            report
        }

        /** The mirror's triggers as this version installs them, after an older version's. */
        fun reinstall() = runBlocking { database.transaction { mirror.install(it) } }

        fun import(path: Path): SavedBook = library.importLocalBook(parseLocalBook(path), System.currentTimeMillis())

        fun view(url: String): BookFileView? = runBlocking { books.views(ACCOUNT)[url] }

        fun read(key: NovelKey, url: String): Boolean = rows.text(
            "SELECT state FROM reading_states WHERE source_id=? AND novel_url=? AND chapter_url=?", key.sourceId, key.url, url,
        )?.let { decodeReadingStateRecord(it).value.status == ReadStatus.READ } == true

        fun markRead(key: NovelKey, url: String, at: Long) = library.extensionWrite { db ->
            val record = io.grimoire.reading.storage.ReadingStateRecord(
                java.util.UUID.randomUUID().toString(), 0,
                io.grimoire.reading.state.ReadingCompletionState(ChapterKey(key, url), ReadStatus.READ, at),
            )
            db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", key.sourceId, key.url, url,
                io.grimoire.reading.storage.encodeReadingStateRecord(record))
        }
    }

    private object Session : SyncSession {
        override val accountId = ACCOUNT
        override val endpoint = "https://sync.test"
        override suspend fun idToken(forceRefresh: Boolean): String = "t"
    }

    private fun android() = AndroidInstall(service.remote, Random(++seed), Random(++seed)).also {
        opened += it
        it.install()
    }

    private fun AndroidInstall.synced(): SyncReport = runBlocking { engine.sync() }

    private fun sha256(path: Path) = Files.newInputStream(path).use(LocalBooks::sha256)

    // ---- Files ----

    private fun epub(name: String = "Tale.epub"): Path {
        val path = temp.root.toPath().resolve(name)
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            mapOf(
                "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""",
                "OEBPS/content.opf" to """
                    <package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>A Tale</dc:title><dc:creator>Writer</dc:creator></metadata>
                      <manifest><item id="nav" href="nav.xhtml" properties="nav"/><item id="a" href="text/one.xhtml"/>
                      <item id="b" href="text/two words.xhtml"/></manifest>
                      <spine><itemref idref="a"/><itemref idref="b"/></spine>
                    </package>""".trimIndent(),
                "OEBPS/nav.xhtml" to """<html xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>
                    <li><a href="text/one.xhtml">Opening</a></li><li><a href="text/two%20words.xhtml#start">Second</a></li></ol></nav></body></html>""",
                "OEBPS/text/one.xhtml" to "<p>First page.</p>",
                "OEBPS/text/two words.xhtml" to "<p id=\"start\">Second page.</p>",
            ).forEach { (entry, body) ->
                // Without a fixed time, two copies written across a clock tick would not be the same file.
                zip.putNextEntry(ZipEntry(entry).apply { setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0)) })
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return path
    }

    private fun txt(name: String = "Notes.txt"): Path = temp.root.toPath().resolve(name).also {
        // A heading Android takes ("Chapter 2: …") and one it does not ("Chapter 3)"): the split is the same on both.
        Files.writeString(it, "﻿Prologue line.\n\nChapter 1\nOne.\n\nChapter 2: The Second\nTwo.\nChapter 3) not a heading\n")
    }

    /** The chapter URLs Android gives the same EPUB: `SyncIds.epubChapterUrl` of each href from the archive's root. */
    private fun androidEpubChapters(url: String) = listOf(
        SyncIds.epubChapterUrl(url, "", "OEBPS/text/one.xhtml"),
        SyncIds.epubChapterUrl(url, "", "OEBPS/text/two%20words.xhtml#start"),
    )

    // ---- Identity ----

    @Test fun anEpubAndATxtImportedOnBothAreOneNovelEachWithOneReadState() {
        val desktop = Desktop()
        val android = android()
        val epub = epub()
        val tale = desktop.import(epub)
        val notes = desktop.import(txt())
        assertEquals("epub:sha256:${sha256(epub)}", tale.key.url)
        assertEquals("txt:sha256:${sha256(txt())}", notes.key.url)
        // The same chapter URLs Android gives the same files.
        assertEquals(androidEpubChapters(tale.key.url), tale.chapters.map { it.url })
        assertEquals(listOf("Notes", "Chapter 1", "Chapter 2: The Second"), notes.chapters.map { it.name })
        assertEquals((1..3).map { "${notes.key.url}/$it" }, notes.chapters.map { it.url })

        // Android has the same two files under its local source, and read a chapter of each.
        val androidTale = android.save(AndroidNovel(sourceId = ANDROID_LOCAL_SOURCE_ID, url = tale.key.url, title = "A Tale", favorite = true))
        androidEpubChapters(tale.key.url).forEachIndexed { index, url ->
            android.save(AndroidChapter(novelId = androidTale, url = url, name = "Chapter ${index + 1}", read = index == 1, firstReadAt = hourAgo.takeIf { index == 1 }))
        }
        val androidNotes = android.save(AndroidNovel(sourceId = ANDROID_LOCAL_SOURCE_ID, url = notes.key.url, title = "Notes", favorite = true))
        (1..3).forEach { n ->
            android.save(AndroidChapter(novelId = androidNotes, url = "${notes.key.url}/$n", name = "Chapter $n", read = n == 3, firstReadAt = hourAgo.takeIf { n == 3 }))
        }
        desktop.markRead(tale.key, tale.chapters[0].url, hourAgo)

        android.synced()
        desktop.sync()
        android.synced()
        desktop.sync()

        // One record each, under the service's local source, with the shared ids; no stray rows on either side.
        val novels = service.live().values.filterIsInstance<SyncRecord.Novel>()
        assertEquals(
            setOf(LocalBooks.novelId(LocalBookFormat.EPUB, sha256(epub)), LocalBooks.novelId(LocalBookFormat.TXT, sha256(txt()))),
            novels.map { it.novelId }.toSet(),
        )
        assertTrue(novels.all { it.sourceId == LocalBooks.SOURCE_ID && it.inLibrary && it.snapshot?.coverUrl == null })
        assertEquals(setOf(tale.key, notes.key), desktop.library.allBooks().map { it.key }.toSet())
        assertEquals(2L, android.long("SELECT COUNT(*) FROM novels"))
        // What was read on each reaches the other.
        assertTrue(desktop.read(tale.key, tale.chapters[1].url))
        assertTrue(desktop.read(notes.key, "${notes.key.url}/3"))
        assertEquals(1L, android.long("SELECT read FROM chapters WHERE url = ?", tale.chapters[0].url))
        // Nothing went to the Book Locker: these records came from a library sync, and the locker is off.
        assertEquals(0, locker.uploads)
    }

    @Test fun anImportedBookFromBeforeKeysStaysOnThisComputer() {
        val desktop = Desktop()
        desktop.rows.save(Book(9, sourceId = ANDROID_LOCAL_SOURCE_ID, chapters = listOf(1)))
        desktop.sync()
        assertEquals(emptyMap<RecordRef, SyncRecord>(), service.live())
    }

    @Test fun booksImportedWhileAnOlderVersionRanEnterSyncWhenThisOneInstalls() {
        locker.enabled = false
        val desktop = Desktop()
        desktop.sync()
        // An older version noted no imported book: its triggers did not count them.
        desktop.rows.exec("DROP TRIGGER ${DesktopLibraryMirror.PREFIX}novel_added")
        desktop.rows.exec("DELETE FROM sync_changes")
        val tale = desktop.import(epub())
        desktop.rows.save(Book(9, sourceId = ANDROID_LOCAL_SOURCE_ID, chapters = listOf(1)))
        desktop.rows.exec("DELETE FROM sync_changes")
        desktop.reinstall()
        desktop.sync()
        val record = service.record(RecordRef(RecordKind.NOVEL, LocalBooks.parse(tale.key.url)!!.novelId)) as SyncRecord.Novel
        assertTrue(record.inLibrary)
        // A book keyed before files were: it stays here.
        assertEquals(1, service.live().values.count { it is SyncRecord.Novel })
    }

    // ---- Upload ----

    @Test fun anImportedFileGoesUpOnceAndTheNovelKeepsIt() {
        locker.enabled = true
        val desktop = Desktop()
        val path = epub()
        val tale = desktop.import(path)
        desktop.sync()

        val key = LocalBooks.parse(tale.key.url)!!
        val kept = NovelFile(key.sha256, Files.size(path), "epub", "application/epub+zip", "A Tale.epub")
        assertEquals(kept, (service.record(RecordRef(RecordKind.NOVEL, key.novelId)) as SyncRecord.Novel).file)
        assertEquals(Files.readAllBytes(path).toList(), locker.held[key.sha256]?.toList())
        assertEquals(1, locker.uploads)
        assertEquals(BookFileView(local = true, inCloud = true, localMatchesCloud = true, size = Files.size(path)), desktop.view(tale.key.url))
        assertEquals(BookLockerStatus(true, Files.size(path), locker.limit), desktop.books.status.value?.status)

        // Kept: nothing goes again, and nothing waits.
        desktop.sync()
        assertEquals(1, locker.uploads)
        assertEquals(1, service.pushed.count { it is SyncEdit.PutNovel && it.file != null })
    }

    @Test fun noFileGoesWhenTheLockerIsOffOrTheFileIsTooLargeAndTheLibrarySyncsAnyway() {
        val desktop = Desktop()
        val tale = desktop.import(epub())
        locker.enabled = false
        desktop.sync()
        val id = LocalBooks.parse(tale.key.url)!!.novelId
        assertNotNull(service.record(RecordRef(RecordKind.NOVEL, id)))
        assertEquals(0, locker.uploads)
        assertEquals(false, desktop.books.status.value?.status?.enabled)
        assertNull(desktop.view(tale.key.url)?.transfer)

        // On, with a file over 100 MB: it stays here, says why, and the next book still goes.
        locker.enabled = true
        val notes = desktop.import(txt())
        val original = desktop.library.importedOriginal(tale.key)!!.toFile()
        RandomAccessFile(original, "rw").use { it.setLength(LocalBooks.MAX_FILE_SIZE + 1) }
        desktop.markRead(notes.key, notes.chapters[0].url, hourAgo)
        val report = desktop.sync()
        assertEquals(0, report.rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.TOO_LARGE, upload = true), desktop.view(tale.key.url)?.transfer)
        assertEquals(1, locker.uploads)
        assertTrue(desktop.view(notes.key.url)!!.inCloud)
        assertNotNull(service.live().values.filterIsInstance<SyncRecord.ChapterState>().singleOrNull { it.read })
    }

    @Test fun aFullLockerOrABlockedFileHoldsBackNoReadingProgress() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        val notes = desktop.import(txt())

        // 402 before any byte goes: the library syncs, and the book says the locker is full.
        locker.limit = 10
        desktop.markRead(tale.key, tale.chapters[0].url, hourAgo)
        assertEquals(0, desktop.sync().rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), desktop.view(tale.key.url)?.transfer)
        assertEquals(10L, desktop.books.status.value?.status?.bookStorageLimitBytes)
        assertEquals(0, locker.uploads)
        val tid = SyncIds.chapterId(LocalBooks.parse(tale.key.url)!!.novelId, tale.chapters[0].url)
        assertEquals(true, (service.record(RecordRef(RecordKind.CHAPTER_STATE, tid)) as SyncRecord.ChapterState).read)

        // 403: a file taken down cannot go again. The other one still goes.
        locker.limit = 1_000_000_000
        locker.blocked += LocalBooks.parse(tale.key.url)!!.novelId
        runBlocking { desktop.books.uploadAgain(tale.key.url) }
        // Asked by hand, it does not wait for the next sync: the scheduler sends at once.
        assertEquals(1, desktop.uploadsAsked)
        desktop.sync()
        assertEquals(BookTransfer.Failed(BookFileProblem.BLOCKED, upload = true), desktop.view(tale.key.url)?.transfer)
        assertTrue(desktop.view(notes.key.url)!!.inCloud)

        // The service refuses the file of a push (here, over its storage): the rest of the edit went, and
        // reading progress made meanwhile goes too.
        val third = desktop.import(txt("Other.txt").also { Files.writeString(it, "Another book.\n") })
        service.refuseFile = { "book_storage" }
        desktop.markRead(notes.key, notes.chapters[1].url, hourAgo)
        val refused = desktop.sync()
        assertEquals(listOf(third.key.url), refused.fileRefusals.map { it.file.novelUrl })
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), desktop.view(third.key.url)?.transfer)
        val held = service.record(RecordRef(RecordKind.NOVEL, LocalBooks.parse(third.key.url)!!.novelId)) as SyncRecord.Novel
        assertTrue(held.inLibrary)
        assertNull(held.file)
        val nid = SyncIds.chapterId(LocalBooks.parse(notes.key.url)!!.novelId, notes.chapters[1].url)
        assertEquals(true, (service.record(RecordRef(RecordKind.CHAPTER_STATE, nid)) as SyncRecord.ChapterState).read)
        // Nothing is left queued: the file left the edit.
        assertEquals(0, runBlocking { desktop.engine.sync() }.pushed)
    }

    @Test fun accountRefusalsEscapeBothLockerStatusAndTransfers() {
        for (failure in listOf(SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, quotaCode = "devices"),
                SyncRemoteException(RemoteFailure.SIGNED_OUT))) {
            locker.enabled = true
            val desktop = Desktop()
            val book = desktop.import(epub())
            locker.refuseStatus = failure
            assertEquals(failure, runCatching { desktop.sync() }.exceptionOrNull())
            locker.refuseStatus = null
            locker.refuseUpload = failure
            assertEquals(failure, runCatching { desktop.sync() }.exceptionOrNull())
            assertNull(desktop.view(book.key.url)?.transfer)
            locker.refuseUpload = null
        }
    }

    @Test fun aLockerThatIsDownOrUnreachableFailsNoSync() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        locker.unavailable = true
        assertEquals(0, desktop.sync().rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.UNAVAILABLE, upload = true), desktop.view(tale.key.url)?.transfer)
        locker.unavailable = false
        locker.statusFails = true
        val notes = desktop.import(txt())
        desktop.sync()
        assertNull(desktop.view(notes.key.url)?.transfer)
        assertFalse(desktop.view(notes.key.url)!!.inCloud)
    }

    // ---- Download ----

    @Test fun aBookFromAndroidDownloadsVerifiedAndTakesWhatWasReadThere() {
        locker.enabled = true
        val path = epub()
        val url = "epub:sha256:${sha256(path)}"
        val id = LocalBooks.parse(url)!!.novelId
        // Android imported the file, read the first chapter, opened the second last, and kept the file in the locker.
        val android = android()
        val row = android.save(AndroidNovel(sourceId = ANDROID_LOCAL_SOURCE_ID, url = url, title = "A Tale (mine)", favorite = true))
        val chapters = androidEpubChapters(url)
        chapters.forEachIndexed { index, chapter ->
            android.save(AndroidChapter(novelId = row, url = chapter, name = "Chapter ${index + 1}", read = index == 0, firstReadAt = hourAgo.takeIf { index == 0 }))
        }
        android.open(row, chapters[1], hourAgo + 1_000)
        android.synced()
        val file = LocalBooks.file(url, Files.size(path), "A Tale.epub")!!
        locker.hold(id, file, Files.readAllBytes(path))
        runBlocking { android.engine.queue(SyncEdit.PutNovel(id, LocalBooks.SOURCE_ID, url, file = file)) }
        android.synced()

        // The desktop shows the book without its file, and can download it.
        val desktop = Desktop()
        desktop.sync()
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
        val stored = desktop.library.book(key)!!
        assertTrue(stored.favorite)
        assertEquals("A Tale (mine)", stored.novel.title)
        assertEquals(emptyList<Any>(), stored.chapters)
        assertFalse(stored.chaptersIncomplete)
        assertTrue(desktop.view(url)!!.cloudOnly)
        assertEquals(0, locker.uploads)

        // A file that is not the book's is not kept, and the book stays cloud-only to try again.
        locker.corrupt = true
        assertFalse(runBlocking { desktop.books.download(url) })
        assertEquals(BookTransfer.Failed(BookFileProblem.DAMAGED, upload = false), desktop.view(url)?.transfer)
        assertNull(desktop.library.importedOriginal(key))
        assertTrue(desktop.library.book(key)!!.chapters.isEmpty())

        locker.corrupt = false
        assertTrue(runBlocking { desktop.books.download(url) })
        val book = desktop.library.book(key)!!
        assertEquals(chapters, book.chapters.map { it.url })
        assertEquals(chapters.toSet(), book.downloaded)
        assertEquals("A Tale (mine)", book.novel.title)
        assertEquals(Files.readAllBytes(path).toList(), Files.readAllBytes(desktop.library.importedOriginal(key)!!).toList())
        assertTrue(desktop.read(key, chapters[0]))
        assertFalse(desktop.read(key, chapters[1]))
        assertEquals(chapters[1], book.resumeChapterUrl)
        assertEquals(BookFileView(local = true, inCloud = true, localMatchesCloud = true, size = Files.size(path)), desktop.view(url))
        // It is the same novel: syncing again sends no other novel, no file and nothing read.
        desktop.sync()
        assertEquals(1, service.live().values.count { it is SyncRecord.Novel })
        assertEquals(0, locker.uploads)
    }

    @Test fun aFileTheLockerNoLongerHasSaysSo() {
        locker.enabled = true
        val desktop = Desktop()
        val path = txt()
        val url = "txt:sha256:${sha256(path)}"
        val id = LocalBooks.parse(url)!!.novelId
        service.insert(SyncRecord.Novel(id, LocalBooks.SOURCE_ID, url, true, 1,
            io.grimoire.reading.sync.NovelSnapshot("Notes", null, null, null), seq = 0,
            hlc = io.grimoire.reading.sync.Hlc(hourAgo, 0, "dev_android"), file = LocalBooks.file(url, Files.size(path), "Notes.txt")))
        desktop.sync()
        assertFalse(runBlocking { desktop.books.download(url) })
        assertEquals(BookTransfer.Failed(BookFileProblem.NOT_FOUND, upload = false), desktop.view(url)?.transfer)
        assertTrue(desktop.view(url)!!.cloudOnly)
    }

    /** A record for the book at [path], with its file in the locker, as another device left it. */
    private fun inCloud(path: Path, format: String = "epub"): String {
        val url = "$format:sha256:${sha256(path)}"
        val id = LocalBooks.parse(url)!!.novelId
        val file = LocalBooks.file(url, Files.size(path), path.fileName.toString())!!
        service.insert(SyncRecord.Novel(id, LocalBooks.SOURCE_ID, url, true, 1,
            io.grimoire.reading.sync.NovelSnapshot("From elsewhere", null, null, null), seq = 0,
            hlc = io.grimoire.reading.sync.Hlc(hourAgo, 0, "dev_android"), file = file))
        locker.hold(id, file, Files.readAllBytes(path))
        return url
    }

    @Test fun anEndedPlanStopsThePullButExistingImportsStillDownload() = runBlocking {
        locker.enabled = true
        val url = inCloud(epub())
        val desktop = Desktop()
        desktop.sync()
        service.beforePull = { throw SyncRemoteException(RemoteFailure.QUOTA_EXCEEDED, "HTTP 402") }
        val failure = runCatching { desktop.sync() }.exceptionOrNull() as SyncRemoteException
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, failure.failure)
        desktop.books.downloads.drain()
        assertTrue(desktop.library.hasBookText(NovelKey(0L, url)))
    }

    @Test fun interruptionAroundImportCommitLeavesNoOriginalWithoutChapters() {
        val file = epub()
        val imported = parseLocalBook(file)
        val key = NovelKey(0, imported.novel.url)
        for (cut in listOf(StorageCheckpoint.BEFORE_COMMIT, StorageCheckpoint.AFTER_COMMIT)) {
            val folder = temp.newFolder().toPath()
            var armed = false
            LocalLibrary(folder) { point -> if (armed && point == cut) error("Power lost") }.use { library ->
                val stage = library.lockerStage("epub")
                Files.copy(file, stage, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                val parsed = parseLocalBook(stage)
                armed = true
                assertTrue(runCatching { library.importDownloadedBook(parsed, 1, automatic = true) }.isFailure)
                armed = false
            }
            LocalLibrary(folder).use { library ->
                library.sweepOriginals()
                assertNull(library.importedOriginal(key))
                assertEquals(cut == StorageCheckpoint.AFTER_COMMIT, library.hasBookText(key))
                library.importDownloadedBook(imported, 2)
                assertTrue(library.hasBookText(key))
                assertNotNull(library.importedOriginal(key))
            }
        }
    }

    @Test fun refuseDeletingAnImportWhenTheLockerCannotConfirmTheCopy() = runBlocking {
        locker.enabled = true
        val path = epub()
        val key = NovelKey(0, inCloud(path))
        val id = LocalBooks.parse(key.url)!!.novelId
        val desktop = Desktop()
        desktop.sync()
        assertTrue(desktop.books.download(key.url))
        suspend fun checkRetained() {
            assertFalse(desktop.books.deleteDownload(key))
            assertTrue(desktop.library.hasBookText(key))
            assertEquals(sha256(path), sha256(desktop.library.importedOriginal(key)!!))
            assertEquals(0L, desktop.rows.long("SELECT count(*) FROM locker_deleted"))
        }
        val original = locker.prepareDownload(id).file
        val other = txt()
        locker.hold(id, original.copy(sha256 = sha256(other)), Files.readAllBytes(other))
        checkRetained()
        locker.delete(id)
        checkRetained()
    }

    @Test fun continueWaitsForAnExistingManualImportDownload() = runBlocking {
        locker.enabled = true
        val url = inCloud(epub())
        val desktop = Desktop()
        desktop.sync()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        locker.beforeDownload = {
            requests++
            started.complete(Unit)
            release.await()
        }
        val download = async { desktop.books.download(url) }
        kotlinx.coroutines.withTimeout(5_000) { started.await() }
        val resume = async(start = CoroutineStart.UNDISPATCHED) { desktop.books.download(url) }
        assertFalse(resume.isCompleted)
        release.complete(Unit)
        assertTrue(download.await())
        assertTrue(resume.await())
        assertEquals(1, requests)
        assertTrue(desktop.library.hasBookText(NovelKey(0, url)))
    }

    @Test fun automaticImportIsReadableOfflineAndDeletingOnlyTheDownloadIsReversible() = runBlocking {
        locker.enabled = true
        val path = epub()
        val key = NovelKey(0, inCloud(path))
        val id = LocalBooks.parse(key.url)!!.novelId
        val next = androidEpubChapters(key.url)[1]
        service.insert(SyncRecord.Resume(id, SyncIds.chapterId(id, next), seq = 0,
            hlc = io.grimoire.reading.sync.Hlc(hourAgo + 1_000, 0, "dev_android")))
        val desktop = Desktop()
        desktop.sync()
        val before = desktop.library.book(key)!!
        val history = desktop.rows.long("SELECT count(*) FROM sync_history")
        assertEquals(BookFetchState.Done(null), desktop.books.downloads.drain())
        val ready = desktop.library.book(key)!!
        assertEquals(next, ready.resumeChapterUrl)
        assertEquals(history, desktop.rows.long("SELECT count(*) FROM sync_history"))
        assertEquals(before.lastUpdated, ready.lastUpdated)
        assertEquals(before.lastReadAt, ready.lastReadAt)
        assertEquals("From elsewhere", ready.novel.title)
        assertEquals(androidEpubChapters(key.url).toSet(), ready.downloaded)
        assertEquals(sha256(path), sha256(desktop.library.importedOriginal(key)!!))
        assertTrue(desktop.books.deleteDownload(key))
        assertTrue(desktop.library.book(key)!!.favorite)
        assertFalse(desktop.library.hasBookText(key))
        assertNull(desktop.library.importedOriginal(key))
        desktop.sync()
        desktop.books.downloads.drain()
        assertTrue(desktop.view(key.url)!!.cloudOnly)
        assertTrue(desktop.books.download(key.url))
        assertTrue(desktop.library.hasBookText(key))
        assertEquals(0L, desktop.rows.long("SELECT count(*) FROM locker_deleted"))
    }

    @Test fun bulkClearsMarksAtTapButLaterDeletionWinsAndReadableBooksStay() = runBlocking {
        locker.enabled = true
        val first = NovelKey(0, inCloud(epub()))
        val second = NovelKey(0, inCloud(txt(), "txt"))
        val desktop = Desktop()
        desktop.sync()
        assertTrue(desktop.books.download(first.url))
        assertTrue(desktop.books.deleteDownload(first))
        val selected = desktop.books.prepareBulk(listOf(first, second))
        assertEquals(0L, desktop.rows.long("SELECT count(*) FROM locker_deleted"))
        assertTrue(desktop.books.download(second.url))
        assertTrue(desktop.books.deleteDownload(second))
        desktop.books.bulk(selected)
        assertTrue(desktop.library.hasBookText(first))
        assertFalse(desktop.library.hasBookText(second))
        Files.delete(desktop.library.importedOriginal(first)!!)
        desktop.books.bulk(listOf(first))
        assertNull(desktop.library.importedOriginal(first))
        assertTrue(desktop.library.hasBookText(first))
        assertTrue(desktop.books.download(first.url))
        assertNotNull(desktop.library.importedOriginal(first))
    }

    @Test fun anUnreadableAutomaticImportWaitsForAManualAttempt() = runBlocking {
        locker.enabled = true
        val url = inCloud(Files.writeString(temp.newFile("bad.epub").toPath(), "not an epub"))
        val desktop = Desktop()
        desktop.sync()
        desktop.books.downloads.drain()
        desktop.books.downloads.drain()
        assertEquals(1L, desktop.rows.long("SELECT tries FROM locker_rest"))
        assertTrue(desktop.view(url)!!.cloudOnly)
        assertNull(desktop.library.importedOriginal(NovelKey(0, url)))
        assertFalse(desktop.books.download(url))
        assertEquals(0L, desktop.rows.long("SELECT count(*) FROM locker_rest"))
    }

    @Test fun aVerifiedFileThatDoesNotOpenIsNotKeptAndTheBookStaysInTheCloud() {
        locker.enabled = true
        val path = temp.root.toPath().resolve("Broken.epub").also { Files.writeString(it, "not an epub") }
        val url = inCloud(path)
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
        val desktop = Desktop()
        desktop.sync()
        assertFalse(runBlocking { desktop.books.download(url) })
        assertEquals(BookTransfer.Failed(BookFileProblem.UNREADABLE, upload = false), desktop.view(url)?.transfer)
        assertNull(desktop.library.importedOriginal(key))
        assertTrue(desktop.view(url)!!.cloudOnly)
        assertTrue(desktop.library.book(key)!!.chapters.isEmpty())
    }

    @Test fun aKeptOriginalWithoutTextIsOnlyOpenedOnRequest() {
        locker.enabled = true
        val path = epub()
        val url = inCloud(path)
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
        val desktop = Desktop()
        desktop.sync()
        assertTrue(desktop.library.book(key)!!.chapters.isEmpty())
        // The file stayed here, as an account switch leaves it.
        Files.createDirectories(desktop.library.originalPlace(key)!!.parent)
        Files.copy(path, desktop.library.originalPlace(key)!!)
        desktop.sync()
        runBlocking { desktop.books.downloads.drain() }
        assertTrue(desktop.library.book(key)!!.chapters.isEmpty())
        assertTrue(runBlocking { desktop.books.download(url) })
        assertEquals(androidEpubChapters(url), desktop.library.book(key)!!.chapters.map { it.url })
        assertEquals("From elsewhere", desktop.library.book(key)!!.novel.title)
        assertEquals(BookFileView(local = true, inCloud = true, localMatchesCloud = true, size = Files.size(path)), desktop.view(url))
    }

    @Test fun importingTheFileOfABookThatCameWithoutItGivesItItsChapters() {
        locker.enabled = false
        val path = txt()
        val url = inCloud(path, "txt")
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, url)
        val desktop = Desktop()
        desktop.sync()
        assertTrue(desktop.library.book(key)!!.chapters.isEmpty())
        desktop.import(path)
        val book = desktop.library.book(key)!!
        assertEquals(listOf("$url/1", "$url/2", "$url/3"), book.chapters.map { it.url })
        assertTrue(book.favorite)
        assertEquals("From elsewhere", book.novel.title)
    }

    // ---- Delete from cloud ----

    @Test fun deletingTheCloudCopyKeepsTheBookHereAndItDoesNotGoUpAgainUntilAsked() {
        locker.enabled = true
        val desktop = Desktop()
        val path = epub()
        val tale = desktop.import(path)
        desktop.markRead(tale.key, tale.chapters[0].url, hourAgo)
        desktop.sync()
        assertEquals(1, locker.uploads)

        assertTrue(runBlocking { desktop.books.deleteFromCloud(tale.key.url) })
        assertEquals(0L, desktop.books.status.value?.status?.bookBytes)
        assertEquals(BookFileView(local = true, inCloud = false, size = Files.size(path), keptLocal = true), desktop.view(tale.key.url))
        desktop.sync()
        desktop.sync()
        // Here as it was: in the library, its file, its chapters and what was read.
        val book = desktop.library.book(tale.key)!!
        assertTrue(book.favorite)
        assertEquals(tale.chapters, book.chapters)
        assertTrue(desktop.read(tale.key, tale.chapters[0].url))
        assertNotNull(desktop.library.importedOriginal(tale.key))
        assertEquals(1, locker.uploads)
        assertTrue(desktop.view(tale.key.url)!!.keptLocal)
        // And on the service: the novel stays, without its file.
        val record = service.record(RecordRef(RecordKind.NOVEL, LocalBooks.parse(tale.key.url)!!.novelId)) as SyncRecord.Novel
        assertTrue(record.inLibrary)
        assertNull(record.file)

        // A person asks: it goes up again.
        runBlocking { desktop.books.uploadAgain(tale.key.url) }
        desktop.sync()
        assertEquals(2, locker.uploads)
        assertTrue(desktop.view(tale.key.url)!!.inCloud)
    }

    @Test fun aDeleteThatFailsSaysSoAndOneTheLockerNoLongerNeedsIsDone() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        desktop.sync()

        locker.unavailable = true
        assertFalse(runBlocking { desktop.books.deleteFromCloud(tale.key.url) })
        val failed = desktop.view(tale.key.url)!!
        assertEquals(BookTransfer.Failed(BookFileProblem.UNAVAILABLE, upload = false, delete = true), failed.transfer)
        assertTrue(failed.inCloud)
        // The window offers the delete again, not an upload.
        val file = bookLockerJson(null, mapOf(tale.key.url to failed)).getJSONObject("files").getJSONObject(tale.key.url)
        assertEquals(true, file.get("delete"))
        assertEquals(false, file.get("upload"))
        assertEquals(BookFileProblem.UNAVAILABLE.wire, file.get("problem"))

        // Gone from the locker by another way: asking again is done, and the book stays here.
        locker.unavailable = false
        locker.lateRecord = true
        locker.delete(LocalBooks.parse(tale.key.url)!!.novelId)
        assertTrue(runBlocking { desktop.books.deleteFromCloud(tale.key.url) })
        val done = desktop.view(tale.key.url)!!
        assertNull(done.transfer)
        assertFalse(done.inCloud)
        assertTrue(done.keptLocal)
        assertNotNull(desktop.library.importedOriginal(tale.key))
        val after = bookLockerJson(null, mapOf(tale.key.url to done)).getJSONObject("files").getJSONObject(tale.key.url)
        assertFalse(after.has("delete"))
    }

        @Test fun aSyncBeforeTheServiceForgetsTheFileDoesNotBringItBack() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        desktop.sync()
        locker.lateRecord = true
        assertTrue(runBlocking { desktop.books.deleteFromCloud(tale.key.url) })
        // The record still names the file: the window still says it is gone, and nothing goes up.
        desktop.sync()
        assertFalse(desktop.view(tale.key.url)!!.inCloud)
        assertTrue(desktop.view(tale.key.url)!!.keptLocal)
        // Upload again before the service changed the record: it goes up, and is not undone when the record arrives.
        runBlocking { desktop.books.uploadAgain(tale.key.url) }
        desktop.sync()
        assertEquals(2, locker.uploads)
        assertTrue(desktop.view(tale.key.url)!!.inCloud)
        desktop.sync()
        assertTrue(desktop.view(tale.key.url)!!.inCloud)
        assertFalse(desktop.view(tale.key.url)!!.keptLocal)
    }

    @Test fun anotherDevicesDeletionKeepsTheFileHereToo() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        desktop.sync()
        desktop.sync()
        // Removed elsewhere: the record comes without its file.
        locker.delete(LocalBooks.parse(tale.key.url)!!.novelId)
        desktop.sync()
        desktop.sync()
        assertEquals(1, locker.uploads)
        assertTrue(desktop.view(tale.key.url)!!.keptLocal)
        assertNotNull(desktop.library.importedOriginal(tale.key))
    }

    // ---- Sign-out ----

    @Test fun signingOutForgetsWhatTheLockerSaid() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        locker.limit = 1
        desktop.sync()
        assertNotNull(desktop.books.status.value)
        assertNotNull(desktop.view(tale.key.url)?.transfer)
        desktop.books.reset()
        assertNull(desktop.books.status.value)
        assertEquals(emptyMap<String, BookTransfer>(), desktop.books.transfers.value)
    }

    @Test fun aRefusedUploadOnAnEndedPlanIsAPauseAndNeverAFullLocker() {
        locker.enabled = true
        val desktop = Desktop()
        val tale = desktop.import(epub())
        // A limit of zero is the plan or trial that ended: not a Book Locker that is full.
        locker.limit = 0
        assertEquals(0, desktop.sync().rejected)
        assertEquals(BookTransfer.Failed(BookFileProblem.PLAN_ENDED, upload = true), desktop.view(tale.key.url)?.transfer)
        assertEquals(0, locker.uploads)
        assertEquals("planEnded", BookFileProblem.PLAN_ENDED.wire)
        // The book waits, and after the plan is chosen again the next sync takes it without anyone asking again.
        locker.limit = 1_000_000_000L
        desktop.sync()
        assertTrue(desktop.view(tale.key.url)!!.inCloud)
        assertNull(desktop.view(tale.key.url)?.transfer)
        assertEquals(1, locker.uploads)
        // A positive limit is a full Book Locker, as before.
        val notes = desktop.import(txt())
        locker.limit = 10
        desktop.sync()
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), desktop.view(notes.key.url)?.transfer)
    }

    @Test fun storageFullLatchHoldsOnPushRefusalClearsOnDeleteFromCloudAndResetsOnAccountSwitch() {
        locker.enabled = true
        val desktop = Desktop()
        val firstPath = txt("First.txt").also { Files.writeString(it, "Chapter 1\nFirst.\n") }
        val secondPath = txt("Second.txt").also { Files.writeString(it, "Chapter 1\nSecond.\n") }
        val thirdPath = txt("Third.txt").also { Files.writeString(it, "Chapter 1\nThird.\n") }
        val first = desktop.import(firstPath)
        desktop.sync()
        assertEquals(1, locker.uploads)

        // Push file refusal STORAGE_EXCEEDED latches storageFull so a subsequent waiting book is not attempted while full.
        val second = desktop.import(secondPath)
        service.refuseFile = { "book_storage" }
        desktop.sync()
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), desktop.view(second.key.url)?.transfer)
        service.refuseFile = { null }

        val third = desktop.import(thirdPath)
        locker.limit = Files.size(firstPath)
        val uploadsBefore = locker.uploads
        desktop.sync()
        assertEquals(uploadsBefore, locker.uploads)
        assertNull(desktop.view(third.key.url)?.transfer)

        // Deleting a book from the cloud clears the latch and frees room so the waiting third book uploads on the next sync.
        locker.limit = Files.size(thirdPath) + 100
        assertTrue(runBlocking { desktop.books.deleteFromCloud(first.key.url) })
        desktop.sync()
        assertTrue(desktop.view(third.key.url)!!.inCloud)

        // Switching accounts inside upload() resets prior account's transfers, status, and storage-full latch.
        val fourthPath = txt("Fourth.txt").also { Files.writeString(it, "Chapter 1\nFourth.\n") }
        val fourth = desktop.import(fourthPath)
        locker.limit = 1
        desktop.sync()
        assertEquals(BookTransfer.Failed(BookFileProblem.STORAGE_FULL, upload = true), desktop.view(fourth.key.url)?.transfer)
        assertEquals(ACCOUNT, desktop.books.status.value?.account)

        locker.limit = 1_000_000_000L
        val queued = ArrayList<SyncEdit>()
        // A stale caller cannot switch the owner just by passing another account id.
        assertFalse(runBlocking { desktop.books.upload("other-account", locker) { queued += it } })
        desktop.activeSession = object : SyncSession by Session { override val accountId = "other-account" }
        desktop.rows.exec("UPDATE sync_state SET account='other-account'")
        assertTrue(runBlocking { desktop.books.upload("other-account", locker) { queued += it } })
        assertEquals("other-account", desktop.books.status.value?.account)
        assertTrue(queued.any { (it as? SyncEdit.PutNovel)?.novelUrl == fourth.key.url })
        assertNull(desktop.books.transfers.value[second.key.url])
    }

    @Test fun theUploadNameIsTheTitleAndNeverAFolder() {
        assertEquals("Fate-Zero.epub", DesktopBookLocker.uploadName(" Fate/Zero ", "epub:sha256:" + "a".repeat(64)))
        assertEquals("a-b.txt", DesktopBookLocker.uploadName("a\\b", "txt:sha256:" + "a".repeat(64)))
        assertNull(DesktopBookLocker.uploadName("", "txt:sha256:" + "a".repeat(64)))
        assertNull(DesktopBookLocker.uploadName("x", "/n/1"))
    }

    @Test fun lockerUsageRefreshesImmediatelyOnPulledFilesManualSyncAndDownloadWhileIdleSyncsStayThrottled() {
        locker.enabled = true
        var now = 1_000_000L
        val desktop = Desktop(clock = { now })

        // First sync warms locker status.
        val first = epub("First.epub")
        inCloud(first)
        desktop.sync()
        assertEquals(Files.size(first), desktop.books.status.value?.status?.bookBytes)
        val afterFirst = locker.statusCalls
        assertEquals(1, afterFirst)

        // Idle sync within < 15 min with no Book Locker file changes respects STATUS_EVERY throttle.
        now += 60_000L
        desktop.sync()
        assertEquals(afterFirst, locker.statusCalls)

        // Another device uploads a second book: pull-only fetch refreshes usage immediately (< 15 min).
        now += 60_000L
        val second = txt("Second.txt")
        inCloud(second, "txt")
        desktop.fetch()
        assertEquals(Files.size(first) + Files.size(second), desktop.books.status.value?.status?.bookBytes)
        assertEquals(afterFirst + 1, locker.statusCalls)

        // Manual "Sync now" invalidates status and refreshes immediately (< 15 min) even if locker changed out-of-band.
        now += 60_000L
        val third = txt("Third.txt").also { Files.writeString(it, "Chapter 1\nThird book.\n") }
        val thirdUrl = "txt:sha256:${sha256(third)}"
        val thirdFile = LocalBooks.file(thirdUrl, Files.size(third), "Third.txt")!!
        locker.hold(LocalBooks.parse(thirdUrl)!!.novelId, thirdFile, Files.readAllBytes(third))
        desktop.books.invalidateStatus()
        desktop.sync()
        assertEquals(Files.size(first) + Files.size(second) + Files.size(third), desktop.books.status.value?.status?.bookBytes)
        assertEquals(afterFirst + 2, locker.statusCalls)

        // Downloading a cloud book when status is invalidated refreshes usage immediately (< 15 min).
        now += 60_000L
        val fourth = txt("Fourth.txt").also { Files.writeString(it, "Chapter 1\nFourth book.\n") }
        val fourthUrl = inCloud(fourth, "txt")
        // Simulate a stale status where locker holds fourth, then invalidate and download.
        desktop.books.invalidateStatus()
        assertTrue(runBlocking { desktop.books.download(fourthUrl) })
        assertEquals(
            Files.size(first) + Files.size(second) + Files.size(third) + Files.size(fourth),
            desktop.books.status.value?.status?.bookBytes,
        )
        assertEquals(afterFirst + 3, locker.statusCalls)

        // After >= 15 min with no changes, an idle sync refreshes once again.
        now += 15 * 60_000L
        desktop.sync()
        assertEquals(afterFirst + 4, locker.statusCalls)
    }

    /**
     * The account's Book Locker in memory: it holds files by hash, as the store does, and tells the sync
     * service when one is deleted. What the service checks of a request, it checks.
     */
    internal class FakeLocker(private val service: FakeSyncService) : BookLockerRemote {
        var enabled = false
        var limit = 1_000_000_000L
        var unavailable = false
        var statusFails = false
        var corrupt = false
        var beforeDownload: suspend () -> Unit = {}
        val blocked = HashSet<String>()
        val held = HashMap<String, ByteArray>()
        private val files = HashMap<String, NovelFile>()
        var uploads = 0
        var statusCalls = 0
        /** The service changes the novel's record after the deletion's answer, not with it. */
        var lateRecord = false
        private val bytes get() = files.values.distinctBy { it.sha256 }.sumOf { it.size }

        fun hold(novelId: String, file: NovelFile, content: ByteArray) {
            files[novelId] = file
            held[file.sha256] = content
        }

        fun delete(novelId: String) {
            val file = files.remove(novelId) ?: return
            if (files.values.none { it.sha256 == file.sha256 }) held.remove(file.sha256)
            if (!lateRecord) service.clearFile(novelId)
        }

        var refuseStatus: SyncRemoteException? = null
        var refuseUpload: SyncRemoteException? = null
        override suspend fun status(): BookLockerStatus {
            refuseStatus?.let { throw it }
            statusCalls++
            if (statusFails) throw java.io.IOException("No answer")
            return BookLockerStatus(enabled, bytes, limit)
        }

        override suspend fun prepareUpload(file: NovelFile): BookUpload {
            if (!enabled || unavailable) throw BookLockerUnavailableException("No storage (HTTP 503)")
            val novelId = SyncIds.novelId(LocalBooks.SOURCE_ID, file.novelUrl)
            if (novelId in blocked) throw BookFileBlockedException(novelId, "Taken down (HTTP 403)")
            if (file.sha256 in held) return BookUpload.Exists
            if (bytes + file.size > limit) throw BookStorageExceededException(bytes, limit, "Full (HTTP 402)")
            return BookUpload.Required("https://store.test/${file.sha256}", null, emptyMap())
        }

        override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean {
            refuseUpload?.let { throw it }
            val upload = prepareUpload(file) as? BookUpload.Required
            val novelId = SyncIds.novelId(LocalBooks.SOURCE_ID, file.novelUrl)
            if (upload == null) {
                files[novelId] = file
                return false
            }
            val content = open().use { it.readBytes() }
            check(content.size.toLong() == file.size && LocalBooks.sha256(content.inputStream()) == file.sha256)
            uploads++
            hold(novelId, file, content)
            return true
        }

        override suspend fun prepareDownload(novelId: String): BookDownload =
            BookDownload("https://store.test/$novelId", "2026-12-01T00:15:00Z", files[novelId] ?: throw BookNotFoundException(novelId, "None (HTTP 404)"))

        override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile {
            beforeDownload()
            val file = prepareDownload(novelId).file
            if (expected != null && expected.sha256 != file.sha256) throw BookFileMismatchException("Another file")
            // HttpBookLocker checks size and hash before the file takes its place; BookLockerHttpTest has it.
            if (corrupt) throw BookFileMismatchException("The bytes are not the file: another SHA-256")
            target.parentFile.mkdirs()
            target.writeBytes(held.getValue(file.sha256))
            return file
        }

        override suspend fun deleteFile(novelId: String): DeletedBookFile {
            if (unavailable) throw BookLockerUnavailableException("No storage (HTTP 503)")
            files[novelId] ?: throw BookNotFoundException(novelId, "None (HTTP 404)")
            delete(novelId)
            return DeletedBookFile(service.record(RecordRef(RecordKind.NOVEL, novelId)) as SyncRecord.Novel, bytes)
        }
    }

    private companion object {
        const val ACCOUNT = "owner"
    }
}

/** A TXT file reads in the charset Android's `TxtEncodingDetector` picks, so both split and name its chapters alike. */
class TxtParityTest {
    @Test fun theCharsetIsAndroidsChoice() {
        val japanese = "第1章 始まり\nこんにちは、ひらがなとカタカナ。\n".toByteArray(java.nio.charset.Charset.forName("Shift_JIS"))
        assertEquals("Shift_JIS", txtCharset(japanese).name())
        val chinese = "第一章 开始\n这是一个中文的故事。\n".toByteArray(java.nio.charset.Charset.forName("GB18030"))
        assertEquals("GB18030", txtCharset(chinese).name())
        assertEquals("windows-1252", txtCharset("Café crème\n".toByteArray(Charsets.ISO_8859_1)).name())
        assertEquals("UTF-8", txtCharset("Plain ASCII\n".toByteArray()).name())
        assertEquals("UTF-8", txtCharset("Café\n".toByteArray()).name())
        assertEquals("UTF-16LE", txtCharset(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 'a'.code.toByte(), 0)).name())
        assertTrue(runCatching { txtCharset(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0)) }.isFailure)
    }

    @Test fun headingsAreAndroids() {
        for (line in listOf("Chapter 1", "chapter IV", "Chapter 2: Title", "Chapter 3 - Title", "Chapter 12. End", "第十二章 名前")) {
            assertTrue(line, isTxtChapterHeading(line))
        }
        for (line in listOf("Chapter 1)", "Chapter 1,", "Chapters 1", "Chapter one", "Chapter 1" + "x".repeat(120))) {
            assertFalse(line, isTxtChapterHeading(line))
        }
    }
}

/** Leftovers and originals in the folder that holds imported books' files, and TXT books split by older rules. */
class ImportedOriginalsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun aStartSweepsOnlyHalfWrittenFiles() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            val books = Files.createDirectories(dir.resolve("books"))
            val sha = "a".repeat(64)
            listOf(".import-1.tmp", ".abc.part", "$sha.epub", "$sha.txt", "notes.part", "import-2.tmp").forEach {
                Files.writeString(books.resolve(it), it)
            }
            assertEquals(2, library.sweepOriginals())
            assertEquals(setOf("$sha.epub", "$sha.txt", "notes.part", "import-2.tmp"),
                Files.list(books).use { files -> files.map { it.fileName.toString() }.toList().toSet() })
        }
    }

    @Test fun aTxtBookSplitByOlderRulesTakesAndroidsSplitOnceAndKeepsWhatWasRead() {
        val dir = temp.newFolder().toPath()
        val path = temp.root.toPath().resolve("Notes.txt").also {
            Files.writeString(it, "Prologue line.\n\nChapter 1\nOne.\n\nChapter 2: The Second\nTwo.\nChapter 3) not a heading\n")
        }
        LocalLibrary(dir).use { library ->
            val now = System.currentTimeMillis()
            val stored = library.importLocalBook(parseLocalBook(path), now)
            val split = stored.chapters
            assertTrue(split.size >= 3)
            // As an older parser left it: no prologue, and one chapter too many.
            val old = (split.drop(1).map { it.name } + "Chapter 3) not a heading").mapIndexed { index, name ->
                io.grimoire.api.model.novel.Chapter("${stored.key.url}/${index + 1}", name, 0L, (index + 1).toFloat())
            }
            library.extensionWrite { db ->
                db.execute("DELETE FROM contents WHERE source_id=? AND novel_url=?", stored.key.sourceId, stored.key.url)
                db.putBook(library.book(stored.key)!!.copy(chapters = old))
            }
            library.extensionWrite { db ->
                val record = io.grimoire.reading.storage.ReadingStateRecord(
                    java.util.UUID.randomUUID().toString(), 0,
                    io.grimoire.reading.state.ReadingCompletionState(ChapterKey(stored.key, old[0].url), ReadStatus.READ, now),
                )
                db.execute("INSERT INTO reading_states VALUES(?,?,?,?)", stored.key.sourceId, stored.key.url, old[0].url,
                    io.grimoire.reading.storage.encodeReadingStateRecord(record))
            }
            assertEquals(1, library.resplitTxtBooks())
            val book = library.book(stored.key)!!
            assertEquals(split.map { it.url to it.name }, book.chapters.map { it.url to it.name })
            // "Chapter 1" was read: it still is, under the number Android gives it.
            assertEquals(setOf(split[1].url), book.readChapters)
            assertEquals(split.map { it.url }.toSet(), book.downloaded)
            // Once.
            assertEquals(0, library.resplitTxtBooks())
        }
    }
}
