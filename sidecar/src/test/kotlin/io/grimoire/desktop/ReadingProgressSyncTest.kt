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
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.ReadCause
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end tests for two-way in-chapter reading progress (`ChapterProgress.fraction`) and
 * incoming `SyncRecord.Resume` sync on Desktop, including coarse debouncing, incognito isolation,
 * deferred chapters, viewport restoration, and Android <-> Desktop interoperability.
 */
class ReadingProgressSyncTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private var seed = 0L
    private val hourAgo = System.currentTimeMillis() - 3_600_000L

    @After fun closeAll() {
        opened.asReversed().forEach { it.close() }
    }

    private inner class DesktopPeer(val service: FakeSyncService) {
        val dir = temp.newFolder().toPath()
        val rows = LibraryRows(LocalLibrary(dir).also { opened += it })
        val library get() = rows.library
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror(Random(++seed))
        val store = SqlSyncStore(database, mirror)
        val engine = SyncEngine("owner", syncDevice("1.0"), store, service.remote, random = Random(++seed))
        private var prepared = false

        fun sync(): SyncReport = runBlocking {
            if (!prepared) {
                database.transaction { mirror.install(it) }
                prepared = true
            }
            engine.sync().also { assertEquals(0, it.rejected) }
        }

        fun saveChapters(key: NovelKey, chapterRange: IntRange, pagesPerChapter: Int = 10) {
            val chapters = chapterRange.map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            library.remember(key, Novel(key.url, "Novel ${key.url}", Language.EN, initialized = true), chapters)
            library.favorite(key, true)
            for (c in chapterRange) {
                saveChapterContent(ChapterKey(key, "/c/$c"), pagesPerChapter)
            }
        }

        fun saveChapterContent(key: ChapterKey, paragraphs: Int = 10) {
            val pages = (0 until paragraphs).map { NovelPage(it, PageContent.Text("Paragraph $it of ${key.url}")) }
            val payload = encodeChapterContent(pages)
            val attempt = checkNotNull(library.claim(key) {})
            val preparedDownload = PreparedDownload(payload, downloadDigest(payload), paragraphs * 4)
            library.commit(attempt, preparedDownload) {}
        }

        fun open(key: NovelKey, chapterUrl: String, at: Long = System.currentTimeMillis()) {
            library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, chapterUrl), "Novel", chapterUrl), at)
        }

        fun scroll(key: NovelKey, chapterUrl: String, fraction: Double, paragraph: Int = 0) {
            library.position(
                ChapterKey(key, chapterUrl),
                paragraph = paragraph,
                offset = 0,
                portable = PortableChapterProgress(fraction, paragraph + 1, 0),
            )
            library.flush()
        }
    }

    private fun novelKey(n: Int = 1) = NovelKey(LibraryRows.SOURCE, "/n/$n")
    private fun novelId(key: NovelKey) = SyncIds.novelId(ImportedBookIdentity.wireSource(key)!!, key.url)
    private fun chapterId(key: NovelKey, url: String) = SyncIds.chapterId(novelId(key), url)

    // ---- Normalization & coarse threshold unit checks ----

    @Test fun normalizeProgressFractionClampsAndRejectsNonFinite() {
        assertNull(normalizeProgressFraction(null))
        assertNull(normalizeProgressFraction(Double.NaN))
        assertNull(normalizeProgressFraction(Double.POSITIVE_INFINITY))
        assertNull(normalizeProgressFraction(Double.NEGATIVE_INFINITY))
        assertEquals(0.0, normalizeProgressFraction(-0.0)!!, 0.0)
        assertEquals(0.0, normalizeProgressFraction(-0.5)!!, 0.0)
        assertEquals(0.0, normalizeProgressFraction(0.0)!!, 0.0)
        assertEquals(0.64, normalizeProgressFraction(0.64)!!, 1e-6)
        assertEquals(1.0, normalizeProgressFraction(1.0)!!, 0.0)
        assertEquals(1.0, normalizeProgressFraction(1.25)!!, 0.0)
    }

    @Test fun meaningfulProgressChangeEnforcesCoarseDeltaAndExactBoundaries() {
        assertFalse(isMeaningfulProgressChange(0.0, null))
        assertFalse(isMeaningfulProgressChange(0.005, null))
        assertTrue(isMeaningfulProgressChange(0.01, null))
        assertTrue(isMeaningfulProgressChange(1.0, null))

        assertFalse(isMeaningfulProgressChange(0.50, 0.50))
        assertFalse(isMeaningfulProgressChange(0.505, 0.50))
        assertTrue(isMeaningfulProgressChange(0.51, 0.50))
        assertTrue(isMeaningfulProgressChange(0.49, 0.50))
        // Three points further is not lost, and neither is one point where IEEE-754 falls just short of it.
        assertTrue(isMeaningfulProgressChange(0.66, 0.63))
        assertTrue(isMeaningfulProgressChange(0.15, 0.14))
        // Exact top and bottom boundaries always flush
        assertTrue(isMeaningfulProgressChange(1.0, 0.995))
        assertTrue(isMeaningfulProgressChange(0.0, 0.005))
        assertFalse(isMeaningfulProgressChange(1.0, 1.0))
        assertFalse(isMeaningfulProgressChange(0.0, 0.0))
    }

    // ---- Pushing ChapterProgress with coarse debouncing & incognito ----

    @Test fun pushesProgressWithCoarseDebouncingAndPreservesReadStateAndLabel() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..3)
        a.sync()
        service.pushed.clear()

        // Less than one point of a hundred does not trigger sync notes or mutations.
        a.scroll(key, "/c/1", 0.002)
        a.scroll(key, "/c/1", 0.006)
        a.scroll(key, "/c/1", 0.009)
        assertNull(a.library.chapterProgress(ChapterKey(key, "/c/1")))
        assertNull(a.library.localChange())
        assertEquals(SyncReport(), a.sync())
        assertTrue(service.pushed.isEmpty())

        // Multiple meaningful scrolls coalesce into ONE note and ONE PutChapterState mutation.
        a.open(key, "/c/1", hourAgo)
        a.scroll(key, "/c/1", 0.15)
        a.scroll(key, "/c/1", 0.30)
        a.scroll(key, "/c/1", 0.55)
        assertEquals(LocalChange.CHAPTERS, a.library.localChange())
        assertEquals(1L, a.rows.long("SELECT COUNT(*) FROM sync_changes WHERE kind = 'chapter' AND field = 'progress'"))

        val report = a.sync()
        assertEquals(2, report.pushed) // PutChapterState + PutResume
        val chapterEdit = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().single()
        assertEquals(ChapterProgress(0.55), chapterEdit.progress)
        assertEquals("Chapter 1", chapterEdit.chapterTitle)
        assertEquals(1.0, chapterEdit.chapterNumber!!, 0.0)
        val resumeEdit = service.pushed.filterIsInstance<SyncEdit.PutResume>().single()
        assertEquals(chapterId(key, "/c/1"), resumeEdit.chapterId)

        // Sub-threshold scroll after sync (0.55 -> 0.555) sends nothing.
        service.pushed.clear()
        a.scroll(key, "/c/1", 0.555)
        assertNull(a.library.localChange())
        assertEquals(SyncReport(), a.sync())
        assertTrue(service.pushed.isEmpty())

        // Reaching exact bottom (1.0) pushes even from 0.98, and combines cleanly with read state.
        a.scroll(key, "/c/1", 0.98)
        a.sync()
        service.pushed.clear()
        a.scroll(key, "/c/1", 1.0)
        a.library.markChapters(listOf(ChapterKey(key, "/c/1")), read = true, now = hourAgo + 1000)
        a.sync()
        val combined = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().single()
        assertEquals(ChapterProgress(1.0), combined.progress)
        assertEquals(true, combined.read?.read)
        assertEquals(hourAgo + 1000, combined.firstReadAt)
    }

    @Test fun aFewPointsFurtherReachTheOtherComputerWhenTheChapterIsLeft() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val b = DesktopPeer(service)
        val key = novelKey(1)
        for (peer in listOf(a, b)) {
            peer.library.setHistoryRecording(true)
            peer.saveChapters(key, 1..2)
            peer.sync()
        }
        a.scroll(key, "/c/1", 0.63)
        a.sync()
        b.sync()
        assertEquals(0.63, b.library.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
        // Read on to 66% and left: it is not dropped for being less than five points.
        a.scroll(key, "/c/1", 0.66)
        assertEquals(LocalChange.CHAPTERS, a.library.localChange())
        a.sync()
        b.sync()
        assertEquals(0.66, b.library.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
        assertEquals(0.66, b.library.book(key)!!.portableProgress["/c/1"]!!.fraction, 1e-6)
    }

    @Test fun incognitoNeverPushesProgressOrResume() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(false) // incognito ON
        a.saveChapters(key, 1..2)
        a.sync()
        service.pushed.clear()

        // Scrolling in incognito saves locally in portableProgress, but never touches chapter_progress or sync.
        a.scroll(key, "/c/2", 0.72)
        assertEquals(0.72, a.library.book(key)!!.portableProgress["/c/2"]!!.fraction, 1e-6)
        assertNull(a.library.chapterProgress(ChapterKey(key, "/c/2")))
        assertNull(a.library.localChange())
        assertEquals(SyncReport(), a.sync())
        assertTrue(service.pushed.isEmpty())

        // Turning incognito OFF allows subsequent reading to sync cleanly.
        a.library.setHistoryRecording(true)
        a.open(key, "/c/2", hourAgo)
        a.scroll(key, "/c/2", 0.80)
        val report = a.sync()
        assertEquals(2, report.pushed)
        assertEquals(ChapterProgress(0.8), service.pushed.filterIsInstance<SyncEdit.PutChapterState>().single().progress)
        assertEquals(chapterId(key, "/c/2"), service.pushed.filterIsInstance<SyncEdit.PutResume>().single().chapterId)
    }

    // ---- Applying incoming ChapterState.progress and Resume ----

    @Test fun incomingProgressAndResumeApplyCleanlyAndRestoreViewportWithoutRevokingActiveSession() = runBlocking {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..3, pagesPerChapter = 20)
        a.sync()

        // Establish a local reading checkpoint on /c/1 at paragraph 2.
        val model = desktopReaderModel(a.library, "1.6.0", AtomicBoolean(false))
        opened += AutoCloseable { runBlocking { model.close() } }
        val book = a.library.book(key)!!
        model.openSaved(book)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(book.chapters[0])
        withTimeout(5_000) { model.state.first { it.view == View.READER && it.chapter?.url == "/c/1" && !it.busy } }
        val projection = checkNotNull(model.state.value.projection)
        model.position(ChapterKey(key, "/c/1"), paragraph = 2, offset = 15, observed = projection, userInitiated = true, progress = 0.10)
        model.flushPosition()
        a.sync()

        // Another device pushes progress 0.65 on /c/1 and 0.42 on /c/2 plus Resume -> /c/2.
        val now = System.currentTimeMillis() + 5_000L
        val otherStamp = Hlc(now, 0, "dev_android")
        service.insert(SyncRecord.ChapterState(
            chapterId(key, "/c/1"), novelId(key), "/c/1", read = false, firstReadAt = null,
            progress = ChapterProgress(0.65), seq = 0, hlc = otherStamp,
        ))
        service.insert(SyncRecord.ChapterState(
            chapterId(key, "/c/2"), novelId(key), "/c/2", read = false, firstReadAt = null,
            progress = ChapterProgress(0.42), seq = 0, hlc = otherStamp,
        ))
        service.insert(SyncRecord.Resume(
            novelId(key), chapterId(key, "/c/2"), anchor = null, seq = 0, hlc = otherStamp,
            chapterTitle = "Chapter 2", chapterNumber = 2.0,
        ))

        val pullReport = a.sync()
        assertEquals(3, pullReport.pulled)
        assertTrue(a.mirror.takeWritten())

        // Even while /c/1 was open, clearing its checkpoint anchor kept its active session binding valid!
        model.position(ChapterKey(key, "/c/1"), paragraph = 3, offset = 0, observed = projection, userInitiated = true, progress = 0.25)
        model.flushPosition()
        assertNull("Active session must not be revoked by background sync", model.state.value.positionNotice)
        assertNull(model.state.value.error)
        assertNotNull(a.library.readReadingCheckpoint(ChapterKey(key, "/c/1")))

        // Publish synced library: BookDetail / Library state immediately reflects synced Resume -> /c/2.
        model.publishSyncedLibrary()
        assertEquals("/c/2", model.state.value.book?.resumeChapterUrl)
        assertEquals("/c/2", model.state.value.library.single().resumeChapterUrl)
        // The chapter list shows how far each chapter was read, and nothing for one never opened.
        val listed = model.state.value.toJson { false }.getJSONObject("book").getJSONArray("chapters")
        assertEquals(0.42, listed.getJSONObject(1).getDouble("progress"), 1e-6)
        assertTrue(listed.getJSONObject(2).isNull("progress"))

        // Resuming the novel opens /c/2 straight at its synced 42% fraction with no misleading LEGACY banner.
        model.resumeSaved(key)
        val readerState = withTimeout(5_000) {
            model.state.first { it.view == View.READER && it.chapter?.url == "/c/2" && !it.busy }
        }
        assertNull(readerState.positionNotice)
        val json = readerState.toJson { false }
        val vp = json.getJSONObject("restoreViewport")
        assertEquals(0.42, vp.getDouble("fraction"), 1e-6)
        assertFalse(vp.getBoolean("end"))

        // Push the active session's local edit first, then another device advances /c/1 to 0.77.
        a.sync()
        service.insert(SyncRecord.ChapterState(
            chapterId(key, "/c/1"), novelId(key), "/c/1", read = false, firstReadAt = null,
            progress = ChapterProgress(0.77), seq = 0, hlc = Hlc(now + 10_000L, 0, "dev_android"),
        ))
        a.sync()
        model.read(a.library.book(key)!!.chapters[0])
        val reopenedCh1 = withTimeout(5_000) {
            model.state.first { it.view == View.READER && it.chapter?.url == "/c/1" && !it.busy }
        }
        assertEquals(0.77, reopenedCh1.toJson { false }.getJSONObject("restoreViewport").getDouble("fraction"), 1e-6)
    }

    @Test fun newerQueuedLocalProgressAndResumeAreNotClobberedByPull() = runBlocking {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..3)
        a.sync()

        // Local edits queued in sync_outbox (not yet pushed to service).
        a.open(key, "/c/3", hourAgo + 5_000)
        a.scroll(key, "/c/3", 0.85)
        a.library.selectResumeChapter(ChapterKey(key, "/c/3"))
        // Collect into sync_outbox without pushing.
        val queued = a.store.transaction { queued(0, 100) }
        assertTrue(queued.any { it.edit is SyncEdit.PutChapterState && (it.edit as SyncEdit.PutChapterState).progress == ChapterProgress(0.85) })
        assertTrue(queued.any { it.edit is SyncEdit.PutResume && (it.edit as SyncEdit.PutResume).chapterId == chapterId(key, "/c/3") })

        // Pull older remote records while local edits wait in sync_outbox.
        val remoteStamp = Hlc(hourAgo, 0, "dev_other")
        a.store.transaction {
            put(SyncRecord.ChapterState(
                chapterId(key, "/c/3"), novelId(key), "/c/3", read = false, firstReadAt = null,
                progress = ChapterProgress(0.20), seq = 10, hlc = remoteStamp,
            ), 1)
            put(SyncRecord.Resume(
                novelId(key), chapterId(key, "/c/1"), anchor = null, seq = 11, hlc = remoteStamp,
                chapterTitle = "Chapter 1", chapterNumber = 1.0,
            ), 1)
        }

        // Local progress (0.85) and local resume (/c/3) remain intact!
        assertEquals(0.85, a.library.chapterProgress(ChapterKey(key, "/c/3"))!!, 1e-6)
        assertEquals(0.85, a.library.book(key)!!.portableProgress["/c/3"]!!.fraction, 1e-6)
        assertEquals("/c/3", a.library.book(key)!!.resumeChapterUrl)
    }

    @Test fun removedResumeClearsMatchingPointerUnlessQueuedOrChangedLocally() = runBlocking {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..3)
        a.sync()

        val resumeRec = SyncRecord.Resume(
            novelId(key), chapterId(key, "/c/2"), anchor = null, seq = 10,
            hlc = Hlc(hourAgo + 1_000, 0, "dev_other"), chapterTitle = "Chapter 2", chapterNumber = 2.0,
        )
        a.store.transaction { put(resumeRec, 1) }
        assertEquals("/c/2", a.library.book(key)!!.resumeChapterUrl)

        // Removing the same Resume record clears resumeChapterUrl.
        a.store.transaction { remove(resumeRec.ref) }
        assertNull(a.library.book(key)!!.resumeChapterUrl)

        // If the user locally switched to /c/3 (incognito or unsynced), removing an old /c/2 resume leaves /c/3 alone.
        a.store.transaction { put(resumeRec, 2) }
        a.library.selectResumeChapter(ChapterKey(key, "/c/3"))
        a.store.transaction { remove(resumeRec.ref) }
        assertEquals("/c/3", a.library.book(key)!!.resumeChapterUrl)
    }

    // ---- Deferred chapters: remote novel & imported book ----

    @Test fun deferredChaptersTakeSyncedProgressAndResumeAsSoonAsChapterListArrives() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        val stamp = Hlc(hourAgo + 10_000, 0, "dev_android")

        service.insert(SyncRecord.Novel(
            novelId(key), key.sourceId, key.url, inLibrary = true, membershipRevision = 1,
            snapshot = NovelSnapshot("Synced Novel"), seq = 0, hlc = stamp,
        ))
        service.insert(SyncRecord.ChapterState(
            chapterId(key, "/c/2"), novelId(key), "/c/2", read = false, firstReadAt = null,
            progress = ChapterProgress(0.58), seq = 0, hlc = stamp, chapterTitle = "Chapter 2", chapterNumber = 2.0,
        ))
        service.insert(SyncRecord.Resume(
            novelId(key), chapterId(key, "/c/2"), anchor = null, seq = 0, hlc = stamp,
            chapterTitle = "Chapter 2", chapterNumber = 2.0,
        ))

        // First sync: novel arrives with no chapter list yet.
        a.sync()
        val beforeList = a.library.book(key)!!
        assertTrue(beforeList.chapters.isEmpty())
        assertNull(beforeList.resumeChapterUrl)

        // Chapters arrive via refresh: immediately applies synced progress and resume in the same transaction!
        a.library.applyRefresh(
            key,
            Novel(key.url, "Synced Novel", Language.EN, initialized = true),
            (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) },
            requireFavorite = true,
            now = hourAgo + 20_000,
        )
        val afterList = a.library.book(key)!!
        assertEquals("/c/2", afterList.resumeChapterUrl)
        assertEquals(0.58, afterList.portableProgress["/c/2"]!!.fraction, 1e-6)
        assertEquals(0.58, a.library.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)

        // Subsequent sync sends nothing redundant.
        service.pushed.clear()
        assertEquals(SyncReport(), a.sync())
        assertTrue(service.pushed.isEmpty())

        // Later, another device reads a NEW chapter (/c/4) that Desktop hasn't listed yet.
        val laterStamp = Hlc(hourAgo + 50_000, 0, "dev_android")
        service.insert(SyncRecord.ChapterState(
            chapterId(key, "/c/4"), novelId(key), "/c/4", read = false, firstReadAt = null,
            progress = ChapterProgress(0.33), seq = 0, hlc = laterStamp,
        ))
        service.insert(SyncRecord.Resume(
            novelId(key), chapterId(key, "/c/4"), anchor = null, seq = 0, hlc = laterStamp,
        ))
        a.sync()
        assertEquals("/c/2", a.library.book(key)!!.resumeChapterUrl)

        // Refresh adds /c/4, and the next sync reconciles the newly listed chapter's progress + resume.
        a.library.applyRefresh(
            key,
            Novel(key.url, "Synced Novel", Language.EN, initialized = true),
            (1..4).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) },
            requireFavorite = true,
            now = hourAgo + 60_000,
        )
        a.sync()
        val updated = a.library.book(key)!!
        assertEquals("/c/4", updated.resumeChapterUrl)
        assertEquals(0.33, updated.portableProgress["/c/4"]!!.fraction, 1e-6)
        assertEquals(0.33, a.library.chapterProgress(ChapterKey(key, "/c/4"))!!, 1e-6)
    }

    @Test fun importedBookTakesSyncedProgressAndResumeWhenFileDownloads() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val file = temp.newFile("Story.txt").toPath().also {
            Files.writeString(it, "Chapter 1\n\nParagraph one.\n\nChapter 2\n\nParagraph two.")
        }
        val imported = parseLocalBook(file)
        val key = NovelKey(ANDROID_LOCAL_SOURCE_ID, imported.novel.url)
        val chapters = imported.chapterList()
        val ch2 = chapters[1].url
        val wireNovelId = novelId(key)
        val stamp = Hlc(hourAgo + 1_000, 0, "dev_android")

        service.insert(SyncRecord.Novel(
            wireNovelId, ImportedBookIdentity.SYNC_SOURCE_ID, key.url, inLibrary = true, membershipRevision = 1,
            snapshot = NovelSnapshot("Story"), seq = 0, hlc = stamp,
        ))
        service.insert(SyncRecord.ChapterState(
            SyncIds.chapterId(wireNovelId, ch2), wireNovelId, ch2, read = false, firstReadAt = null,
            progress = ChapterProgress(0.74), seq = 0, hlc = stamp,
        ))
        service.insert(SyncRecord.Resume(
            wireNovelId, SyncIds.chapterId(wireNovelId, ch2), anchor = null, seq = 0, hlc = stamp,
        ))

        a.sync()
        assertTrue(a.library.book(key)!!.chapters.isEmpty())

        val downloaded = a.library.importDownloadedBook(imported, hourAgo + 2_000)
        assertEquals(ch2, downloaded.resumeChapterUrl)
        assertEquals(0.74, downloaded.portableProgress[ch2]!!.fraction, 1e-6)
        assertEquals(0.74, a.library.chapterProgress(ChapterKey(key, ch2))!!, 1e-6)
    }

    // ---- Two-way round-trip (Desktop A <-> Desktop B and Android <-> Desktop) ----

    @Test fun twoWayRoundTripBetweenTwoDesktopsLandsOnNewChapterAndFraction() = runBlocking {
        val service = FakeSyncService()
        val deviceA = DesktopPeer(service)
        val deviceB = DesktopPeer(service)
        val key = novelKey(1)
        deviceA.library.setHistoryRecording(true)
        deviceB.library.setHistoryRecording(true)
        deviceA.saveChapters(key, 1..4)
        deviceB.saveChapters(key, 1..4)
        deviceA.sync()
        deviceB.sync()

        // Device A reads /c/2 to 45% and pushes.
        deviceA.open(key, "/c/2", hourAgo + 1_000)
        deviceA.scroll(key, "/c/2", 0.45, paragraph = 4)
        deviceA.sync()

        // Device B pulls and resumes -> lands on /c/2 at 45%.
        deviceB.sync()
        val modelB = desktopReaderModel(deviceB.library, "1.6.0", AtomicBoolean(false))
        opened += AutoCloseable { runBlocking { modelB.close() } }
        modelB.resumeSaved(key)
        val stateB = withTimeout(5_000) { modelB.state.first { it.view == View.READER && !it.busy } }
        assertEquals("/c/2", stateB.chapter?.url)
        assertEquals(0.45, stateB.toJson { false }.getJSONObject("restoreViewport").getDouble("fraction"), 1e-6)

        // Device B advances to /c/3 at 82% and pushes.
        deviceB.open(key, "/c/3", hourAgo + 10_000)
        deviceB.scroll(key, "/c/3", 0.82, paragraph = 8)
        deviceB.sync()

        // Device A pulls and resumes -> lands on /c/3 at 82%.
        deviceA.sync()
        val modelA = desktopReaderModel(deviceA.library, "1.6.0", AtomicBoolean(false))
        opened += AutoCloseable { runBlocking { modelA.close() } }
        modelA.resumeSaved(key)
        val stateA = withTimeout(5_000) { modelA.state.first { it.view == View.READER && !it.busy } }
        assertEquals("/c/3", stateA.chapter?.url)
        assertEquals(0.82, stateA.toJson { false }.getJSONObject("restoreViewport").getDouble("fraction"), 1e-6)
    }

    @Test fun androidAndDesktopInteroperateOnChapterProgressAndResume() = runBlocking {
        val service = FakeSyncService()
        val android = AndroidInstall(service.remote, Random(++seed), Random(++seed)).also { opened += it }
        android.install()
        val desktop = DesktopPeer(service)
        desktop.library.setHistoryRecording(true)
        val key = novelKey(1)

        // Android adds novel, reads /c/2 to 64% and opens /c/2.
        val novelRow = android.save(AndroidNovel(
            sourceId = key.sourceId, url = key.url, title = "Cross-Platform", author = "Author",
            thumbnailUrl = "https://covers.test/1", favorite = true,
        ))
        android.save(AndroidChapter(novelId = novelRow, url = "/c/1", name = "Chapter 1", chapterNumber = 1f, read = true, firstReadAt = hourAgo, readProgress = 1f))
        android.save(AndroidChapter(novelId = novelRow, url = "/c/2", name = "Chapter 2", chapterNumber = 2f, read = false, readProgress = 0.64f))
        android.save(AndroidChapter(novelId = novelRow, url = "/c/3", name = "Chapter 3", chapterNumber = 3f, read = false, readProgress = 0f))
        android.open(novelRow, "/c/2", hourAgo + 1_000)
        android.engine.sync()

        // Desktop has the same novel and pulls Android's progress + resume.
        desktop.saveChapters(key, 1..3)
        desktop.sync()
        // Wait for settled sync (backfill pass settles on first pull, then sync again if needed).
        desktop.sync()

        val desktopBook = desktop.library.book(key)!!
        assertEquals("/c/2", desktopBook.resumeChapterUrl)
        assertEquals(0.64, desktopBook.portableProgress["/c/2"]!!.fraction, 1e-6)

        val model = desktopReaderModel(desktop.library, "1.6.0", AtomicBoolean(false))
        opened += AutoCloseable { runBlocking { model.close() } }
        model.resumeSaved(key)
        val openedOnDesktop = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
        assertEquals("/c/2", openedOnDesktop.chapter?.url)
        assertEquals(0.64, openedOnDesktop.toJson { false }.getJSONObject("restoreViewport").getDouble("fraction"), 1e-6)

        // Desktop finishes /c/2, opens /c/3, reads to 85%, and pushes back to Android.
        // After the window's own note that /c/2 was opened, which it can still be writing.
        desktop.open(key, "/c/3", System.currentTimeMillis() + 1)
        desktop.scroll(key, "/c/3", 0.85, paragraph = 8)
        desktop.sync()
        android.engine.sync()

        // Android's sync store receives Desktop's ChapterProgress(0.85) and Resume(/c/3).
        val syncedCh3 = SyncRecords(android.database.sql).chapterState(chapterId(key, "/c/3"))
        assertEquals(ChapterProgress(0.85), syncedCh3?.progress)
        val syncedResume = SyncRecords(android.database.sql).resume(novelId(key))
        assertEquals(chapterId(key, "/c/3"), syncedResume?.chapterId)
    }

    // ---- A source that lists its chapters under other URLs ----

    private fun refresh(peer: DesktopPeer, key: NovelKey, urls: String, count: Int) = peer.library.applyRefresh(
        key, Novel(key.url, "Novel ${key.url}", Language.EN, initialized = true),
        (1..count).map { Chapter("$urls$it", "Chapter $it", 0L, it.toFloat()) }, requireFavorite = true, now = System.currentTimeMillis(),
    )

    @Test fun chaptersUnderNewUrlsReachEveryDeviceOnceWithTheirStateAndResume() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..30)
        a.library.markChapters((1..20).map { ChapterKey(key, "/c/$it") }, read = true, now = hourAgo)
        a.open(key, "/c/21", hourAgo)
        a.scroll(key, "/c/21", 0.4)
        a.sync()
        a.sync()
        // Read just before the refresh, and not sent yet.
        a.library.markChapters(listOf(ChapterKey(key, "/c/22")), read = true, now = hourAgo + 1_000)
        val resumedAt = (service.record(RecordRef(RecordKind.RESUME, novelId(key))) as SyncRecord.Resume).hlc
        service.pushed.clear()

        assertEquals(2, refresh(a, key, "/new/", 32).newChapters)
        a.sync()

        val states = service.pushed.filterIsInstance<SyncEdit.PutChapterState>()
        assertEquals((1..22).map { "/new/$it" }.toSet(), states.map { it.chapterUrl }.toSet())
        assertEquals(states.size, states.map { it.chapterId }.toSet().size)
        assertEquals(ReadCause.EXPLICIT, states.single { it.chapterUrl == "/new/22" }.read!!.cause)
        val resume = service.record(RecordRef(RecordKind.RESUME, novelId(key))) as SyncRecord.Resume
        assertEquals(chapterId(key, "/new/21"), resume.chapterId)
        assertTrue(resume.hlc > resumedAt)
        service.pushed.clear()
        assertEquals(SyncReport(), a.sync())
        assertTrue(service.pushed.isEmpty())

        // A computer that adds the novel now lists only the new URLs, and shows what was read once.
        val b = DesktopPeer(service)
        b.sync()
        refresh(b, key, "/new/", 32)
        b.sync()
        val there = b.library.book(key)!!
        assertEquals(32, there.chapters.size)
        assertEquals(a.library.book(key)!!.readChapters, there.readChapters)
        assertEquals("/new/21", there.resumeChapterUrl)
        assertEquals(0.4, there.portableProgress.getValue("/new/21").fraction, 1e-6)
        assertTrue(service.pushed.isEmpty())
    }

    @Test fun whatAnotherDeviceReadUnderTheNewUrlsFirstIsNotSetBack() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..5)
        a.open(key, "/c/2", hourAgo)
        a.scroll(key, "/c/2", 0.2)
        a.scroll(key, "/c/3", 0.6)
        // Read once, and marked unread again.
        for (read in listOf(true, false)) a.library.markChapters(listOf(ChapterKey(key, "/c/5")), read, now = hourAgo)
        a.sync()
        a.sync()

        // Android refreshed first: it read on under the new URLs, and stopped in another chapter.
        val later = Hlc(System.currentTimeMillis() + 1_000, 0, "dev_android")
        for ((chapter, fraction) in listOf(2 to 0.9, 3 to 0.5, 4 to 0.3, 5 to 1.0)) service.insert(SyncRecord.ChapterState(
            chapterId(key, "/new/$chapter"), novelId(key), "/new/$chapter", read = chapter == 5, firstReadAt = if (chapter == 5) hourAgo - 1_000 else null,
            progress = ChapterProgress(fraction), chapterTitle = "Chapter $chapter", chapterNumber = chapter.toDouble(), seq = 0, hlc = later,
        ))
        service.insert(SyncRecord.Resume(novelId(key), chapterId(key, "/new/4"), anchor = null, seq = 0, hlc = later))
        a.sync()
        assertEquals("/c/2", a.library.openedHistory().first().chapter.key.url)
        service.pushed.clear()

        refresh(a, key, "/new/", 5)
        a.sync()
        fun progress(n: Int) = a.library.chapterProgress(ChapterKey(key, "/new/$n"))!!
        assertEquals(0.9, progress(2), 1e-6)
        assertEquals(0.3, progress(4), 1e-6)
        // It read further in this one. That stays here, and is no news to the service.
        assertEquals(0.6, progress(3), 1e-6)
        assertEquals(setOf("/new/5"), a.library.book(key)!!.readChapters)
        assertEquals("/new/4", a.library.book(key)!!.resumeChapterUrl)
        assertEquals(emptyList<SyncEdit>(), service.pushed)
        assertEquals(chapterId(key, "/new/4"), (service.record(RecordRef(RecordKind.RESUME, novelId(key))) as SyncRecord.Resume).chapterId)
    }

    @Test fun aChapterOpenedBeforeTheUrlsChangedAndNotSentYetIsStillWhereToResume() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..5)
        a.open(key, "/c/2", hourAgo)
        a.sync()
        a.sync()
        a.open(key, "/c/3", hourAgo + 1_000)
        a.scroll(key, "/c/3", 0.7)
        service.pushed.clear()

        refresh(a, key, "/new/", 5)
        a.sync()
        assertEquals(listOf(chapterId(key, "/new/3")), service.pushed.filterIsInstance<SyncEdit.PutResume>().map { it.chapterId })
        val sent = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().single()
        assertEquals("/new/3" to ChapterProgress(0.7), sent.chapterUrl to sent.progress)
    }

    @Test fun aResumeWhosePushFailedFollowsItsChapterAndNotTheOneTheServiceHas() {
        val service = FakeSyncService()
        val a = DesktopPeer(service)
        val key = novelKey(1)
        a.library.setHistoryRecording(true)
        a.saveChapters(key, 1..5)
        a.open(key, "/c/2", hourAgo)
        a.sync()
        a.sync()
        a.open(key, "/c/3", hourAgo + 1_000)
        val unreachable = object : SyncRemote by service.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?): PushResponse =
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
        }
        runCatching { runBlocking { SyncEngine("owner", syncDevice("1.0"), a.store, unreachable, random = Random(++seed)).sync() } }
        fun count(from: String) = a.library.extensionRead { db -> db.query("SELECT COUNT(*) FROM $from") { it.getInt(1) }.single() }
        // It waits in the queue, no longer in the notes.
        assertEquals(1, count("sync_outbox WHERE kind = 'RESUME'"))
        assertEquals(0, count("sync_changes WHERE kind = 'resume'"))
        service.pushed.clear()

        refresh(a, key, "/new/", 5)
        a.sync()
        assertEquals(chapterId(key, "/new/3"), service.pushed.filterIsInstance<SyncEdit.PutResume>().last().chapterId)
        assertEquals(chapterId(key, "/new/3"), (service.record(RecordRef(RecordKind.RESUME, novelId(key))) as SyncRecord.Resume).chapterId)
        assertEquals("/new/3", a.library.book(key)!!.resumeChapterUrl)
    }
}
