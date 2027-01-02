package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.desktop.NumberedBook.Companion.PERSUASION
import io.grimoire.desktop.NumberedBook.Companion.storeNumbered
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.ChapterMarks
import io.grimoire.reading.sync.ChapterMarksApplied
import io.grimoire.reading.sync.ChapterMarksResult
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.ReadIntent
import io.grimoire.reading.sync.SeqRange
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncFeatures
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random

/**
 * Verifies that unsent local chapter and book edits on source EPUBs, imported books (EPUB/TXT),
 * and web novels survive when a newer partial remote update arrives before the local edit pushes.
 */
class SourceEpubUnsentEditsSyncTest {
    @get:Rule val temp = memoryFolder()

    private val opened = ArrayList<LocalLibrary>()
    private var now = System.currentTimeMillis()
    private val clock = SyncClock.wallOnly { now }
    private var seed = 100L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private fun tick(ms: Long = 10L): Long {
        Thread.sleep(ms)
        now = System.currentTimeMillis()
        return now
    }

    private fun epubFile(chapterCount: Int = 4, name: String = "sample.epub"): Path {
        val path = temp.newFile(name).toPath()
        Files.write(
            path,
            EpubSourceTest.book(
                (1..chapterCount).map { n ->
                    "Chapter $n" to "<p>Text of chapter $n, long enough for chapter identity matching.</p>"
                },
            ),
        )
        return path
    }

    private fun txtFile(name: String = "sample.txt"): Path {
        val path = temp.newFile(name).toPath()
        Files.writeString(
            path,
            (1..4).joinToString("\n\n") { n ->
                "Chapter $n\n\nText of plain text chapter $n, long enough to split cleanly."
            },
        )
        return path
    }

    private inner class Peer(
        private val service: FakeSyncService,
        private val label: String,
        private val advertiseChapterMarks: Boolean = false,
    ) {
        val dir: Path = temp.newFolder().toPath()
        val library = LocalLibrary(dir).also { opened += it }
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror(Random(++seed), clock = clock)
        val store = SqlSyncStore(database, mirror)
        val pushed = ArrayList<StampedEdit>()
        val pushedMarks = ArrayList<ChapterMarks>()

        private val features = SyncFeatures(chapterMarks = advertiseChapterMarks)

        private val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = service.remote.register(deviceId, device)

            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                service.remote.pull(deviceId, cursor, limit).copy(features = features)

            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                push(deviceId, clientToken, edits, null, null, null)

            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
            ): PushResponse = push(deviceId, clientToken, edits, hiddenLock, null, null)

            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                if (chapterMarks != null) {
                    pushedMarks += chapterMarks
                    val singles = chapterMarks.chapters.map { mark ->
                        StampedEdit(
                            SyncEdit.PutChapterState(
                                chapterId = SyncIds.chapterId(chapterMarks.novelId, mark.chapterUrl),
                                novelId = chapterMarks.novelId,
                                chapterUrl = mark.chapterUrl,
                                read = ReadIntent(chapterMarks.read, chapterMarks.cause),
                                firstReadAt = chapterMarks.firstReadAt,
                                progress = null,
                                chapterTitle = mark.chapterTitle,
                                chapterNumber = mark.chapterNumber,
                            ),
                            chapterMarks.hlc,
                        )
                    }
                    val delegated = service.remote.push(deviceId, "$clientToken-marks", singles, null)
                    val records = delegated.results.mapNotNull { (it as? EditResult.Accepted)?.record as? SyncRecord.ChapterState }
                    val seqs = records.takeIf { it.isNotEmpty() }?.let { SeqRange(it.minOf { r -> r.seq }, it.maxOf { r -> r.seq }) }
                    return PushResponse(
                        results = emptyList(),
                        serverTime = delegated.serverTime,
                        chapterMarks = ChapterMarksResult.Applied(ChapterMarksApplied(seqs = seqs, records = records)),
                        features = features,
                    )
                }
                pushed += edits
                return service.remote.push(deviceId, clientToken, edits, hiddenLock).copy(features = features)
            }
        }

        val engine = SyncEngine("owner", syncDevice("1.0"), store, remote, clock = clock, random = Random(++seed))

        init {
            library.setHistoryRecording(true)
            runBlocking { database.transaction { mirror.install(it) } }
        }

        fun sync() {
            tick()
            assertEquals("$label rejected edits", 0, runBlocking { engine.sync() }.rejected)
        }

        fun installSourceEpub(key: NovelKey, file: Path): SavedBook {
            library.rememberSourceBook(key, Novel(key.url, "Source Book", Language.EN, initialized = true))
            library.favorite(key, true)
            return checkNotNull(library.keepSourceEpub(key, file, "Source Book", tick()))
        }

        fun installImportedBook(file: Path): SavedBook = library.importLocalBook(parseLocalBook(file), tick())

        fun installWebNovel(key: NovelKey, chapterCount: Int = 4): SavedBook {
            val chapters = (1..chapterCount).map { n -> Chapter("/web/$n", "Chapter $n", 0L, n.toFloat()) }
            library.remember(key, Novel(key.url, "Web Novel", Language.EN, initialized = true), chapters)
            library.favorite(key, true)
            return checkNotNull(library.book(key))
        }

        fun mark(chapter: ChapterKey, read: Boolean) = mark(listOf(chapter), read)

        fun mark(chapters: List<ChapterKey>, read: Boolean) {
            library.markChapters(chapters, read, tick())
        }

        fun scroll(chapter: ChapterKey, fraction: Double) {
            tick()
            library.position(chapter, 0, 0, portable = PortableChapterProgress(fraction, 1, 0))
            library.flush()
        }

        fun setRating(key: NovelKey, rating: Int?) {
            tick()
            checkNotNull(library.updateBookMetadata(key) { it.copy(userRating = rating) })
        }

        fun setOverrides(key: NovelKey, title: String?, author: String?) {
            tick()
            checkNotNull(library.updateBookMetadata(key) { it.copy(overrides = NovelOverrides(title = title, author = author)) })
        }

        fun createCategory(name: String): Long {
            tick()
            library.createCategory(name)
            return library.categories().first { it.name == name }.id
        }

        fun setCategory(key: NovelKey, categoryId: Long?) {
            tick()
            library.updateBooksCategory(listOf(key), categoryId)
        }

        fun categoryName(key: NovelKey): String? {
            val id = checkNotNull(library.book(key)).categoryId ?: return null
            return library.categories().firstOrNull { it.id == id }?.name
        }

        fun isRead(chapter: ChapterKey): Boolean = chapter.url in checkNotNull(library.book(chapter.novel)).readChapters
        fun progress(chapter: ChapterKey): Double = library.chapterProgress(chapter) ?: 0.0
    }

    private fun settle(vararg peers: Peer) = repeat(2) { peers.forEach { it.sync() } }

    // ---- Source EPUB chapter tests ----

    @Test
    fun sourceEpubUnsentUnreadSurvivesNewerRemoteProgress() {
        val service = FakeSyncService { now }
        val file = epubFile()
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/1")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installSourceEpub(key, file)
        desktop.installSourceEpub(key, file)
        val ch3 = ChapterKey(key, book.chapters[2].url)

        // Step 1-2: both signed in and synced; phone marks chapter 3 read; both sync.
        settle(phone, desktop)
        phone.mark(ch3, read = true)
        settle(phone, desktop)
        assertTrue(phone.isRead(ch3))
        assertTrue(desktop.isRead(ch3))

        // Step 3: desktop marks chapter 3 unread and does NOT sync yet.
        desktop.mark(ch3, read = false)
        assertFalse(desktop.isRead(ch3))

        // Step 4: phone (not knowing about desktop's unread) reads chapter 3 to 80% and syncs.
        phone.scroll(ch3, 0.80)
        phone.sync()

        // Step 5: desktop syncs, then phone syncs to converge.
        desktop.pushed.clear()
        desktop.sync()
        phone.sync()

        // Desktop must send its unread mark and must NOT emit an explicit read=true.
        val chapterEdits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>()
            .filter { it.chapterUrl == ch3.url }
        assertTrue("Desktop should push unread: $chapterEdits", chapterEdits.any { it.read?.read == false })
        assertTrue("Desktop must not emit read=true: $chapterEdits", chapterEdits.none { it.read?.read == true })

        // Both devices converge to unread + 80% progress.
        assertFalse("Desktop chapter 3 should stay unread", desktop.isRead(ch3))
        assertFalse("Phone chapter 3 should become unread", phone.isRead(ch3))
        assertEquals(0.80, desktop.progress(ch3), 1e-6)
        assertEquals(0.80, phone.progress(ch3), 1e-6)
    }

    @Test
    fun sourceEpubBulkUnsentUnreadViaChapterMarksSurvivesNewerRemoteProgress() {
        val service = FakeSyncService { now }
        val file = epubFile(chapterCount = 12, name = "bulk.epub")
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/bulk")
        val phone = Peer(service, "phone", advertiseChapterMarks = true)
        val desktop = Peer(service, "desktop", advertiseChapterMarks = true)

        val book = phone.installSourceEpub(key, file)
        desktop.installSourceEpub(key, file)
        val allChapters = book.chapters.map { ChapterKey(key, it.url) }
        val ch3 = allChapters[2]

        settle(phone, desktop)
        phone.mark(allChapters, read = true)
        settle(phone, desktop)
        assertTrue(desktop.isRead(ch3))

        // Bulk unread (12 >= MIN_LIST_SIZE) queues PutChapterMarks directly into sync_outbox.
        desktop.mark(allChapters, read = false)
        assertTrue(
            "Expected PutChapterMarks in outbox",
            runBlocking { desktop.store.transaction { queued(0, 100) } }.any { it.edit is SyncEdit.PutChapterMarks },
        )

        phone.scroll(ch3, 0.80)
        phone.sync()

        desktop.pushed.clear()
        desktop.pushedMarks.clear()
        desktop.sync()
        phone.sync()

        assertTrue("Desktop should push chapterMarks unread", desktop.pushedMarks.any { !it.read && it.chapters.any { c -> c.chapterUrl == ch3.url } })
        val stateEdits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == ch3.url }
        assertTrue("Desktop must not emit PutChapterState read=true: $stateEdits", stateEdits.none { it.read?.read == true })

        assertFalse(desktop.isRead(ch3))
        assertFalse(phone.isRead(ch3))
        assertEquals(0.80, desktop.progress(ch3), 1e-6)
        assertEquals(0.80, phone.progress(ch3), 1e-6)
    }

    @Test
    fun sourceEpubMigratedFromOldNumbersPreservesUnsentUnreadEvenWithOldNumberedRecords() {
        val service = FakeSyncService { now }
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/migrated")
        val numbered = NumberedBook(PERSUASION, temp.newFile("persuasion.epub").toPath())
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        // Start both on legacy numbered addresses and sync a read mark under the old number.
        phone.library.storeNumbered(key, numbered, NumberingApp.PHONE)
        desktop.library.storeNumbered(key, numbered, NumberingApp.COMPUTER)
        settle(phone, desktop)

        val oldChUrl = "${key.url}/${numbered.listOf(NumberingApp.PHONE).indexOf(4)}"
        phone.mark(ChapterKey(key, oldChUrl), read = true)
        settle(phone, desktop)

        // Both move to lasting addresses and settle.
        phone.library.storeSourceEpub(key, numbered.now.novel, numbered.now.chapters, tick(), numbered.path, numbered.hash, null, numbered.ofPhone)
        assertTrue(desktop.library.moveSourceBook(key))
        settle(phone, desktop)
        settle(phone, desktop)

        val ch = ChapterKey(key, numbered.addresses[4])
        assertTrue(phone.isRead(ch))
        assertTrue(desktop.isRead(ch))

        // Desktop marks unread locally (unsent).
        desktop.mark(ch, read = false)
        assertFalse(desktop.isRead(ch))

        // Phone scrolls to 80% and syncs.
        phone.scroll(ch, 0.80)
        phone.sync()

        // Also trigger readNumbers() on desktop so takeLater() sees both the old-numbered record and the lasting-address record.
        desktop.library.extensionWrite { DesktopLibraryMirror.numbersToRead(JdbcSyncSql(it), key) }

        desktop.pushed.clear()
        desktop.sync()
        phone.sync()

        val chapterEdits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>()
            .filter { it.chapterUrl == ch.url }
        assertTrue("Desktop should push unread: $chapterEdits", chapterEdits.any { it.read?.read == false })
        assertTrue("Desktop must not emit read=true: $chapterEdits", chapterEdits.none { it.read?.read == true })

        assertFalse(desktop.isRead(ch))
        assertFalse(phone.isRead(ch))
        assertEquals(0.80, desktop.progress(ch), 1e-6)
        assertEquals(0.80, phone.progress(ch), 1e-6)
    }

    @Test
    fun sourceEpubPreMoveSupersededReadPreservesEarlierFirstReadAt() {
        val service = FakeSyncService { now }
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/premove-first-read")
        val numbered = NumberedBook(PERSUASION, temp.newFile("persuasion-first.epub").toPath())
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        phone.library.storeNumbered(key, numbered, NumberingApp.PHONE)
        desktop.library.storeNumbered(key, numbered, NumberingApp.COMPUTER)
        settle(phone, desktop)

        // Phone moves first.
        phone.library.storeSourceEpub(key, numbered.now.novel, numbered.now.chapters, tick(), numbered.path, numbered.hash, null, numbered.ofPhone)
        phone.sync()

        // Desktop (still on old numbers) reads chapter 6 at T0 (unsent).
        val oldDesktopUrl = "${key.url}/${numbered.listOf(NumberingApp.COMPUTER).indexOf(6)}"
        val t0 = tick()
        desktop.library.markChapters(listOf(ChapterKey(key, oldDesktopUrl)), read = true, now = t0)

        // Phone (already moved) marks chapter 6 read at a later T1 then unread at T2 and syncs.
        val lastingCh = ChapterKey(key, numbered.addresses[6])
        phone.mark(lastingCh, read = true)
        phone.mark(lastingCh, read = false)
        phone.sync()

        // Desktop moves and syncs: its superseded pre-move read=true must not be pushed,
        // while its earlier firstReadAt (T0) must be preserved locally and on the service.
        assertTrue(desktop.library.moveSourceBook(key))
        desktop.pushed.clear()
        settle(desktop, phone)

        val chapterEdits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>()
            .filter { it.chapterUrl == lastingCh.url }
        assertTrue("Superseded pre-move read=true must not be pushed: $chapterEdits", chapterEdits.none { it.read?.read == true })
        assertFalse(desktop.isRead(lastingCh))
        assertFalse(phone.isRead(lastingCh))
        assertEquals(t0, desktop.library.book(key)!!.firstReadAt[lastingCh.url])
        assertEquals(t0, phone.library.book(key)!!.firstReadAt[lastingCh.url])
    }

    @Test
    fun sourceEpubDoubtedChapterAppliesPrePulledLastingRecordAfterMove() {
        val service = FakeSyncService { now }
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/doubted-prepulled")
        val alike = listOf(BookPage("Northanger Abbey"), BookPage("Northanger Abbey", text = false)) +
            List(5) { BookPage("Northanger Abbey") }
        val numbered = NumberedBook(alike, temp.newFile("northanger.epub").toPath())
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        phone.library.storeNumbered(key, numbered, NumberingApp.PHONE)
        desktop.library.storeNumbered(key, numbered, NumberingApp.COMPUTER)
        settle(phone, desktop)

        // Desktop knows phone is Android; phone marks page 3 (maps to desktop's old /3 -> page 4, doubted)
        // and page 4 (phone's old /4 -> maps to page 4 in readNumbers()).
        val phoneDeviceId = phone.library.extensionRead { db ->
            db.query("SELECT deviceId FROM sync_state") { it.getString(1) }.single()
        }
        desktop.library.extensionWrite { db ->
            NumberWriters.remember(JdbcSyncSql(db), mapOf(phoneDeviceId to SyncDevice.Platform.ANDROID))
        }
        val phoneOld3 = ChapterKey(key, "${key.url}/${numbered.listOf(NumberingApp.PHONE).indexOf(3)}")
        val phoneOld4 = ChapterKey(key, "${key.url}/${numbered.listOf(NumberingApp.PHONE).indexOf(4)}")
        phone.mark(phoneOld3, read = true)
        phone.mark(phoneOld4, read = true)
        settle(phone, desktop)

        // Phone moves and writes a newer lasting-address record for page 4 (progress 0.75, read = false).
        phone.library.storeSourceEpub(key, numbered.now.novel, numbered.now.chapters, tick(), numbered.path, numbered.hash, null, numbered.ofPhone)
        val lastingPage4 = ChapterKey(key, numbered.addresses[4])
        phone.mark(lastingPage4, read = false)
        phone.scroll(lastingPage4, 0.75)
        phone.sync()

        // Desktop pulls the lasting-address record BEFORE moving (skipped by show() because unlisted yet).
        desktop.sync()
        assertTrue(desktop.library.moveSourceBook(key))
        assertTrue(
            "Page 4 should be doubted immediately after move",
            desktop.library.extensionRead { numberedMarks(JdbcSyncSql(it), key)[lastingPage4.url] == DOUBTED },
        )

        // Next sync runs readNumbers() -> takeLater(): must show the lasting record and clear doubt without re-emitting.
        desktop.pushed.clear()
        desktop.sync()

        assertFalse(
            "Doubt on page 4 should be cleared by lasting-address record",
            desktop.library.extensionRead { numberedMarks(JdbcSyncSql(it), key)[lastingPage4.url] == DOUBTED },
        )
        assertFalse(desktop.isRead(lastingPage4))
        assertEquals(0.75, desktop.progress(lastingPage4), 1e-6)
        val reemitted = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>()
            .filter { it.chapterUrl == lastingPage4.url }
        assertTrue("Must not re-emit already-stored lasting-address record: $reemitted", reemitted.isEmpty())
    }

    @Test
    fun sourceEpubPostMoveBulkUnreadKeepsNewerStampOverMidwayRemoteRead() {
        val service = FakeSyncService { now }
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/postmove-bulk-unread")
        val pages = (1..12).map { n -> BookPage("Chapter $n") }
        val numbered = NumberedBook(pages, temp.newFile("twelve.epub").toPath())
        val phone = Peer(service, "phone", advertiseChapterMarks = true)
        val desktop = Peer(service, "desktop", advertiseChapterMarks = true)

        phone.library.storeNumbered(key, numbered, NumberingApp.PHONE)
        desktop.library.storeNumbered(key, numbered, NumberingApp.COMPUTER)
        settle(phone, desktop)

        // Phone moves first.
        phone.library.storeSourceEpub(key, numbered.now.novel, numbered.now.chapters, tick(), numbered.path, numbered.hash, null, numbered.ofPhone)
        phone.sync()

        // Desktop (on old numbers) reads chapter 3 at T1 and scrolls chapter 4 (no mark on chapter 4), then moves without syncing yet.
        val oldCh3 = ChapterKey(key, "${key.url}/${numbered.listOf(NumberingApp.COMPUTER).indexOf(2)}")
        val oldCh4 = ChapterKey(key, "${key.url}/${numbered.listOf(NumberingApp.COMPUTER).indexOf(3)}")
        desktop.mark(oldCh3, read = true)
        desktop.scroll(oldCh4, 0.40)
        assertTrue(desktop.library.moveSourceBook(key))

        // Meanwhile phone marks both chapters read at T2 > T1 and syncs.
        val ch3 = ChapterKey(key, numbered.addresses[2])
        val ch4 = ChapterKey(key, numbered.addresses[3])
        phone.mark(ch3, read = true)
        phone.mark(ch4, read = true)
        phone.sync()

        // Before desktop's next sync, the reader bulk-marks all 12 chapters unread at T3 > T2 (queued as PutChapterMarks).
        val allLasting = numbered.addresses.map { ChapterKey(key, it) }
        desktop.mark(allLasting, read = false)
        assertTrue(
            "Expected PutChapterMarks in outbox",
            runBlocking { desktop.store.transaction { queued(0, 100) } }.any { it.edit is SyncEdit.PutChapterMarks },
        )

        // Desktop syncs: sayAll() for the NEW move notes must NOT drop the newer T3 PutChapterMarks members.
        settle(desktop, phone)
        assertFalse("Chapter 3 must stay unread (T3 > T2)", desktop.isRead(ch3))
        assertFalse("Phone chapter 3 must become unread (T3 > T2)", phone.isRead(ch3))
        assertFalse("Chapter 4 must stay unread even though pre-move decision had only a place", desktop.isRead(ch4))
        assertFalse("Phone chapter 4 must become unread", phone.isRead(ch4))
    }

    @Test
    fun sourceEpubTakeLaterCombinesPrePulledLastingMarkWithOldNumberedPlace() {
        val service = FakeSyncService { now }
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/mixed-lasting-and-old")
        val numbered = NumberedBook(PERSUASION, temp.newFile("persuasion-mixed.epub").toPath())
        val movedPeer = Peer(service, "moved")
        val oldPeer = Peer(service, "old")
        val desktop = Peer(service, "desktop")

        movedPeer.library.storeNumbered(key, numbered, NumberingApp.PHONE)
        oldPeer.library.storeNumbered(key, numbered, NumberingApp.PHONE)
        desktop.library.storeNumbered(key, numbered, NumberingApp.COMPUTER)
        settle(movedPeer, oldPeer, desktop)

        // movedPeer moves to lasting addresses and marks chapter 4 read.
        movedPeer.library.storeSourceEpub(key, numbered.now.novel, numbered.now.chapters, tick(), numbered.path, numbered.hash, null, numbered.ofPhone)
        val lastingCh4 = ChapterKey(key, numbered.addresses[4])
        movedPeer.mark(lastingCh4, read = true)
        movedPeer.sync()

        // oldPeer (still on old numbers) scrolls chapter 4 to 0.60 with no read mark.
        val oldCh4 = ChapterKey(key, "${key.url}/${numbered.listOf(NumberingApp.PHONE).indexOf(4)}")
        oldPeer.scroll(oldCh4, 0.60)
        oldPeer.sync()

        // Desktop pulls both records BEFORE moving (lasting-address read mark is skipped while unlisted),
        // then moves and syncs: takeLater() must apply BOTH the pre-pulled lasting read mark and the old-numbered place.
        desktop.sync()
        assertTrue(desktop.library.moveSourceBook(key))
        desktop.sync()

        assertTrue("Pre-pulled lasting-address read mark must be applied", desktop.isRead(lastingCh4))
        assertEquals("Old-numbered progress must be applied", 0.60, desktop.progress(lastingCh4), 1e-6)
    }

    @Test
    fun sourceEpubUnsentReadSurvivesNewerRemoteProgressForFreshAndPreviouslyReadChapters() {
        val service = FakeSyncService { now }
        val file = epubFile()
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/2")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installSourceEpub(key, file)
        desktop.installSourceEpub(key, file)
        val freshCh = ChapterKey(key, book.chapters[1].url)
        val previouslyReadCh = ChapterKey(key, book.chapters[2].url)

        settle(phone, desktop)

        // Make previouslyReadCh have firstReadAt != null while currently unread.
        phone.mark(previouslyReadCh, read = true)
        settle(phone, desktop)
        phone.mark(previouslyReadCh, read = false)
        settle(phone, desktop)
        assertFalse(desktop.isRead(freshCh))
        assertFalse(desktop.isRead(previouslyReadCh))

        // Desktop marks both chapters read (unsent).
        desktop.mark(freshCh, read = true)
        desktop.mark(previouslyReadCh, read = true)

        // Phone scrolls both to 80% and syncs.
        phone.scroll(freshCh, 0.80)
        phone.scroll(previouslyReadCh, 0.80)
        phone.sync()

        desktop.pushed.clear()
        desktop.sync()
        phone.sync()

        for (ch in listOf(freshCh, previouslyReadCh)) {
            val edits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == ch.url }
            assertTrue("Desktop should push read=true for ${ch.url}: $edits", edits.any { it.read?.read == true })
            assertTrue("Desktop must not emit read=false for ${ch.url}: $edits", edits.none { it.read?.read == false })
            assertTrue("Desktop ${ch.url} should stay read", desktop.isRead(ch))
            assertTrue("Phone ${ch.url} should become read", phone.isRead(ch))
            assertEquals(0.80, desktop.progress(ch), 1e-6)
            assertEquals(0.80, phone.progress(ch), 1e-6)
        }
    }

    @Test
    fun sourceEpubUnsentProgressSurvivesNewerRemoteReadAndUnreadMarks() {
        val service = FakeSyncService { now }
        val file = epubFile()
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/3")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installSourceEpub(key, file)
        desktop.installSourceEpub(key, file)
        val chMarkRead = ChapterKey(key, book.chapters[1].url)
        val chMarkUnread = ChapterKey(key, book.chapters[2].url)

        settle(phone, desktop)

        // Initial synced state: both chapters have 20% progress; chMarkUnread is read.
        phone.scroll(chMarkRead, 0.20)
        phone.scroll(chMarkUnread, 0.20)
        phone.mark(chMarkUnread, read = true)
        settle(phone, desktop)

        // Desktop advances progress locally (unsent).
        desktop.scroll(chMarkRead, 0.55)
        desktop.scroll(chMarkUnread, 0.65)

        // Phone flips read marks at a newer timestamp without changing progress.
        phone.mark(chMarkRead, read = true)
        phone.mark(chMarkUnread, read = false)
        phone.sync()

        desktop.pushed.clear()
        desktop.sync()
        phone.sync()

        val editsRead = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == chMarkRead.url }
        assertTrue("Desktop should push 0.55: $editsRead", editsRead.any { (it.progress?.fraction ?: -1.0) > 0.50 })
        assertTrue("Desktop must not re-emit 0.20: $editsRead", editsRead.none { it.progress?.fraction != null && it.progress!!.fraction < 0.30 })

        assertTrue(desktop.isRead(chMarkRead))
        assertTrue(phone.isRead(chMarkRead))
        assertEquals(0.55, desktop.progress(chMarkRead), 1e-6)
        assertEquals(0.55, phone.progress(chMarkRead), 1e-6)

        assertFalse(desktop.isRead(chMarkUnread))
        assertFalse(phone.isRead(chMarkUnread))
        assertEquals(0.65, desktop.progress(chMarkUnread), 1e-6)
        assertEquals(0.65, phone.progress(chMarkUnread), 1e-6)
    }

    @Test
    fun sourceEpubGenuinelyNewerRemoteReadMarkStillWinsOverOlderUnsentUnread() {
        val service = FakeSyncService { now }
        val file = epubFile()
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/4")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installSourceEpub(key, file)
        desktop.installSourceEpub(key, file)
        val ch3 = ChapterKey(key, book.chapters[2].url)

        settle(phone, desktop)
        phone.mark(ch3, read = true)
        settle(phone, desktop)

        // Desktop marks unread at T1 (unsent).
        desktop.mark(ch3, read = false)

        // Phone explicitly marks unread then read at T2 > T1 and syncs.
        phone.mark(ch3, read = false)
        phone.mark(ch3, read = true)
        phone.sync()

        settle(desktop, phone)
        assertTrue("Newer remote read mark must win on desktop", desktop.isRead(ch3))
        assertTrue("Newer remote read mark must stay on phone", phone.isRead(ch3))
    }

    @Test
    fun sourceEpubUnsentBookLevelEditsSurviveRemoteChapterAndBookUpdates() {
        val service = FakeSyncService { now }
        val file = epubFile()
        val key = NovelKey(LibraryRows.SOURCE, "/source-epub/5")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installSourceEpub(key, file)
        desktop.installSourceEpub(key, file)
        val ch1 = ChapterKey(key, book.chapters[0].url)
        val catShelf = phone.createCategory("Favorites")
        settle(phone, desktop)

        // Desktop changes rating and title override locally (unsent).
        desktop.setRating(key, 9)
        desktop.setOverrides(key, title = "My Source Title", author = "My Author")

        // Phone changes category and scrolls chapter 1 at a newer timestamp and syncs.
        phone.setCategory(key, catShelf)
        phone.scroll(ch1, 0.70)
        phone.sync()

        settle(desktop, phone)

        assertEquals(9, desktop.library.book(key)!!.userRating)
        assertEquals(9, phone.library.book(key)!!.userRating)
        assertEquals("My Source Title", desktop.library.book(key)!!.overrides.title)
        assertEquals("My Source Title", phone.library.book(key)!!.overrides.title)
        assertEquals("Favorites", desktop.categoryName(key))
        assertEquals("Favorites", phone.categoryName(key))
        assertEquals(0.70, desktop.progress(ch1), 1e-6)
        assertEquals(0.70, phone.progress(ch1), 1e-6)

        // Unsent library removal survives a newer remote rating & chapter update.
        desktop.library.favorite(key, false)
        phone.setRating(key, 7)
        phone.mark(ch1, read = true)
        phone.sync()

        settle(desktop, phone)
        assertFalse("Desktop removal should hold", desktop.library.book(key)!!.favorite)
        assertFalse("Phone should observe removal", phone.library.book(key)!!.favorite)
    }

    // ---- Imported EPUB and TXT book tests ----

    @Test
    fun importedEpubUnsentEditsSurviveNewerRemoteUpdates() {
        val service = FakeSyncService { now }
        val file = epubFile(name = "imported.epub")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installImportedBook(file)
        desktop.installImportedBook(file)
        val key = book.key
        val chUnread = ChapterKey(key, book.chapters[0].url)
        val chRead = ChapterKey(key, book.chapters[1].url)
        val chProgress = ChapterKey(key, book.chapters[2].url)
        val catShelf = phone.createCategory("Imported Shelf")
        settle(phone, desktop)

        // Baseline: chUnread is read; chRead was read then unread (firstReadAt != null); chProgress is at 20%.
        phone.mark(chUnread, read = true)
        phone.mark(chRead, read = true)
        phone.scroll(chProgress, 0.20)
        settle(phone, desktop)
        phone.mark(chRead, read = false)
        settle(phone, desktop)

        // Desktop makes unsent local changes.
        desktop.mark(chUnread, read = false)
        desktop.mark(chRead, read = true)
        desktop.scroll(chProgress, 0.60)
        desktop.setRating(key, 8)

        // Phone pushes newer partial remote updates on the other fields.
        phone.scroll(chUnread, 0.80)
        phone.scroll(chRead, 0.75)
        phone.mark(chProgress, read = true)
        phone.setCategory(key, catShelf)
        phone.sync()

        desktop.pushed.clear()
        desktop.sync()
        phone.sync()

        val unreadEdits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == chUnread.url }
        assertTrue("Desktop should push unread for imported EPUB: $unreadEdits", unreadEdits.any { it.read?.read == false })
        assertTrue("Desktop must not emit read=true for imported EPUB: $unreadEdits", unreadEdits.none { it.read?.read == true })

        for (peer in listOf(desktop, phone)) {
            assertFalse(peer.isRead(chUnread))
            assertEquals(0.80, peer.progress(chUnread), 1e-6)
            assertTrue(peer.isRead(chRead))
            assertEquals(0.75, peer.progress(chRead), 1e-6)
            assertTrue(peer.isRead(chProgress))
            assertEquals(0.60, peer.progress(chProgress), 1e-6)
            assertEquals(8, peer.library.book(key)!!.userRating)
            assertEquals("Imported Shelf", peer.categoryName(key))
        }
    }

    @Test
    fun importedTxtUnsentEditsSurviveNewerRemoteUpdates() {
        val service = FakeSyncService { now }
        val file = txtFile()
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installImportedBook(file)
        desktop.installImportedBook(file)
        val key = book.key
        val chUnread = ChapterKey(key, book.chapters[0].url)
        val chRead = ChapterKey(key, book.chapters[1].url)
        val chProgress = ChapterKey(key, book.chapters[2].url)
        settle(phone, desktop)

        phone.mark(chUnread, read = true)
        phone.mark(chRead, read = true)
        phone.scroll(chProgress, 0.25)
        settle(phone, desktop)
        phone.mark(chRead, read = false)
        settle(phone, desktop)

        desktop.mark(chUnread, read = false)
        desktop.mark(chRead, read = true)
        desktop.scroll(chProgress, 0.50)
        desktop.setRating(key, 10)

        phone.scroll(chUnread, 0.80)
        phone.scroll(chRead, 0.70)
        phone.mark(chProgress, read = true)
        phone.setOverrides(key, title = "Renamed TXT", author = null)
        phone.sync()

        settle(desktop, phone)

        for (peer in listOf(desktop, phone)) {
            assertFalse(peer.isRead(chUnread))
            assertEquals(0.80, peer.progress(chUnread), 1e-6)
            assertTrue(peer.isRead(chRead))
            assertEquals(0.70, peer.progress(chRead), 1e-6)
            assertTrue(peer.isRead(chProgress))
            assertEquals(0.50, peer.progress(chProgress), 1e-6)
            assertEquals(10, peer.library.book(key)!!.userRating)
            assertEquals("Renamed TXT", peer.library.book(key)!!.overrides.title)
        }
    }

    // ---- Web novel control case ----

    @Test
    fun webNovelControlUnsentEditsSurviveNewerRemoteUpdates() {
        val service = FakeSyncService { now }
        val key = NovelKey(LibraryRows.SOURCE, "/web-novel/1")
        val phone = Peer(service, "phone")
        val desktop = Peer(service, "desktop")

        val book = phone.installWebNovel(key)
        desktop.installWebNovel(key)
        val chUnread = ChapterKey(key, book.chapters[2].url)
        val chRead = ChapterKey(key, book.chapters[1].url)
        val chProgress = ChapterKey(key, book.chapters[0].url)
        settle(phone, desktop)

        phone.mark(chUnread, read = true)
        phone.mark(chRead, read = true)
        phone.scroll(chProgress, 0.20)
        settle(phone, desktop)
        phone.mark(chRead, read = false)
        settle(phone, desktop)

        desktop.mark(chUnread, read = false)
        desktop.mark(chRead, read = true)
        desktop.scroll(chProgress, 0.55)
        desktop.setRating(key, 6)

        phone.scroll(chUnread, 0.80)
        phone.scroll(chRead, 0.65)
        phone.mark(chProgress, read = true)
        phone.setOverrides(key, title = "Web Override", author = null)
        phone.sync()

        desktop.pushed.clear()
        desktop.sync()
        phone.sync()

        val unreadEdits = desktop.pushed.map { it.edit }.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == chUnread.url }
        assertTrue("Desktop should push unread for web novel: $unreadEdits", unreadEdits.any { it.read?.read == false })
        assertTrue("Desktop must not emit read=true for web novel: $unreadEdits", unreadEdits.none { it.read?.read == true })

        for (peer in listOf(desktop, phone)) {
            assertFalse(peer.isRead(chUnread))
            assertEquals(0.80, peer.progress(chUnread), 1e-6)
            assertTrue(peer.isRead(chRead))
            assertEquals(0.65, peer.progress(chRead), 1e-6)
            assertTrue(peer.isRead(chProgress))
            assertEquals(0.55, peer.progress(chProgress), 1e-6)
            assertEquals(6, peer.library.book(key)!!.userRating)
            assertEquals("Web Override", peer.library.book(key)!!.overrides.title)
        }
    }
}
