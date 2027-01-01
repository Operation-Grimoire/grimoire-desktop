package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** What was read offline in a book that is then removed is kept until the book comes back, however often the computer syncs in between. */
class UnsentReadingRemovalTest {
    @get:Rule val temp = memoryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private val now = AtomicLong(BASE)
    private var key = NovelKey(LibraryRows.SOURCE, "/n/away")
    private var prefix = ""
    private var count = 6
    private val novelId get() = checkNotNull(DesktopLibraryMirror.syncNovelId(key))
    private val service = FakeSyncService { now.get() }
    private var seed = 1L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private fun at(second: Int) = now.set(BASE + second * 1000L)
    private fun chapter(n: Int) = service.record(RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, "$prefix/c/$n"))) as? SyncRecord.ChapterState
    private fun place(n: Int) = chapter(n)?.progress?.fraction
    private fun resume() = (service.record(RecordRef(RecordKind.RESUME, novelId)) as? SyncRecord.Resume)?.chapterId
    private fun isMember() = (service.record(RecordRef(RecordKind.NOVEL, novelId)) as SyncRecord.Novel).inLibrary
    private fun id(n: Int) = SyncIds.chapterId(novelId, "$prefix/c/$n")

    private inner class Computer {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        private val clock = SyncClock.wallOnly { now.get() }
        private val database = DesktopSyncDatabase(library)
        private val mirror = DesktopLibraryMirror(Random(++seed), clock = clock)
        private val store = SqlSyncStore(database, mirror)
        private lateinit var engine: SyncEngine

        init {
            library.setHistoryRecording(true)
            library.remember(key, Novel(key.url, "Away", Language.EN, initialized = true), (1..count).map { Chapter("$prefix/c/$it", "Chapter $it", 0L, it.toFloat()) })
            signIn()
        }

        fun signIn() {
            runBlocking { database.transaction { LibraryAccount(it, clock).claim("one"); mirror.install(it) } }
            engine = SyncEngine("one", syncDevice("1.0"), store, service.remote, clock = clock, random = Random(++seed))
        }

        fun signOut() { runBlocking { database.transaction { LibraryAccount(it, clock).leave() } } }

        /** The triggers date notes by the real clock: each takes the time of the action just done. */
        private fun <T> dated(action: () -> T): T = action().also {
            library.extensionWrite { it.execute("UPDATE sync_changes SET at = ${now.get()} WHERE at > ${BASE + 1_000_000_000L}") }
        }

        fun member(value: Boolean) = dated { library.favorite(key, value) }
        fun collect() = runBlocking { engine.hasPending() }
        fun sync() = runBlocking { assertEquals(0, engine.sync().rejected) }
        fun open(n: Int) = dated {
            library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, "$prefix/c/$n"), "Away", "Chapter $n", knownRead = "$prefix/c/$n" in book().readChapters), now.get())
            library.selectResumeChapter(ChapterKey(key, "$prefix/c/$n"))
            library.updateBookMetadata(key) { it.copy(lastReadAt = now.get(), resumeOpenedAt = now.get()) }
        }
        fun scroll(n: Int, fraction: Double) = dated {
            library.position(ChapterKey(key, "$prefix/c/$n"), 0, 0, portable = PortableChapterProgress(fraction, 1, 0), recording = true, forceSync = true)
            library.flush()
        }
        fun mark(n: Int, read: Boolean) = markAll(n..n, read)
        fun markAll(all: IntRange, read: Boolean) = dated { library.markChapters(all.map { ChapterKey(key, "$prefix/c/$it") }, read, now.get()) }
        fun book() = library.book(key)!!
        fun place(n: Int) = library.extensionRead { db ->
            db.query("SELECT fraction FROM chapter_progress WHERE source_id=? AND novel_url=? AND chapter_url=?", key.sourceId, key.url, "$prefix/c/$n") { it.getDouble(1) }
        }.singleOrNull()
        fun reads(n: Int) = "$prefix/c/$n" in book().readChapters
        fun continues() = book().continueChapter()?.url
    }

    /** Two computers of one account, both at 75% of chapter 1. */
    private fun pair(): Pair<Computer, Computer> {
        val one = Computer(); val other = Computer()
        at(1); one.member(true); one.sync()
        at(10); one.open(1)
        at(12); one.scroll(1, 0.75); one.sync()
        at(13); other.sync(); other.sync()
        assertEquals(0.75, other.place(1)!!, 1e-6)
        return one to other
    }

    private fun Computer.removeAndReturn(between: () -> Unit = {}) {
        at(40); member(false)
        at(41); sync(); sync()
        assertFalse(isMember())
        between()
        at(60); member(true)
        at(61); sync(); sync()
    }

    private fun settle(vararg all: Computer) { at(90); repeat(2) { all.forEach { it.sync() } } }

    private fun assertEverywhere(n: Int, fraction: Double, continues: Int, vararg all: Computer) {
        settle(*all)
        assertEquals(fraction, place(n)!!, 1e-6)
        assertEquals(id(continues), resume())
        for (computer in all) {
            assertEquals(fraction, computer.place(n)!!, 1e-6)
            assertEquals("$prefix/c/$continues", computer.continues())
        }
    }

    @Test fun readingOnInAChapterSurvivesTheRemoval() {
        val (one, other) = pair()
        at(30); one.open(1)
        at(32); one.scroll(1, 0.85)
        one.removeAndReturn()
        assertEverywhere(1, 0.85, continues = 1, one, other)
    }

    @Test fun readingOnWithoutOpeningTheChapterAgainSurvivesTheRemoval() {
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85)
        one.removeAndReturn()
        assertEverywhere(1, 0.85, continues = 1, one, other)
    }

    @Test fun readingOnSurvivesWhenTheBookReturnsBeforeASync() {
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85)
        at(40); one.member(false)
        at(41); one.member(true)
        assertEverywhere(1, 0.85, continues = 1, one, other)
    }

    @Test fun aPlaceAfterOneThatWaitsInTheQueueSurvives() {
        val (one, other) = pair()
        at(30); one.scroll(1, 0.8); one.collect()
        at(32); one.scroll(1, 0.85)
        at(40); one.member(false); one.collect()
        at(41); one.member(true)
        assertEverywhere(1, 0.85, continues = 1, one, other)
    }

    @Test fun anImportedBookKeepsWhatWasRead() {
        key = NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:sha256:" + "a".repeat(64))
        prefix = key.url
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85)
        at(34); one.open(2); one.scroll(2, 0.4)
        one.removeAndReturn()
        assertEverywhere(1, 0.85, continues = 2, one, other)
        assertEverywhere(2, 0.4, continues = 2, one, other)
    }

    @Test fun aLongListOfMarksSurvivesWithItsTime() {
        count = 1500
        val (one, other) = pair()
        at(30); one.markAll(2..1500, true)
        at(36); other.markAll(1400..1500, true); other.markAll(1400..1500, false); other.sync()
        one.removeAndReturn()
        settle(one, other)
        for (computer in listOf(one, other)) assertEquals(1398, computer.book().readChapters.size)
    }

    @Test fun readingBackSurvivesTheRemoval() {
        val (one, other) = pair()
        at(30); one.open(1)
        at(32); one.scroll(1, 0.3)
        one.removeAndReturn()
        assertEverywhere(1, 0.3, continues = 1, one, other)
    }

    @Test fun continueStaysAtANewChapterReadBeforeTheRemoval() {
        val (one, other) = pair()
        at(30); one.open(2)
        at(32); one.scroll(2, 0.4)
        one.removeAndReturn()
        assertEverywhere(2, 0.4, continues = 2, one, other)
        assertEquals(0.75, place(1)!!, 1e-6)
    }

    @Test fun removingTwiceKeepsWhatWasRead() {
        val (one, other) = pair()
        at(30); one.open(2)
        at(32); one.scroll(2, 0.4)
        one.removeAndReturn { at(50); one.member(true); one.member(false); one.sync() }
        assertEverywhere(2, 0.4, continues = 2, one, other)
    }

    @Test fun marksMadeBeforeTheRemovalSurvive() {
        val (one, other) = pair()
        at(20); one.mark(3, true); one.sync(); other.sync()
        at(30); one.mark(2, true); one.mark(3, false)
        one.removeAndReturn()
        settle(one, other)
        for (computer in listOf(one, other)) { assertTrue(computer.reads(2)); assertFalse(computer.reads(3)) }
        assertTrue(chapter(2)!!.read)
        assertFalse(chapter(3)!!.read)
    }

    @Test fun nothingButTheRemovalIsSentOrWaitsWhileTheBookIsAway() {
        val (one, _) = pair()
        at(30); one.open(2); one.scroll(2, 0.4); one.mark(3, true)
        at(40); one.member(false)
        assertNotNull(one.library.localChange())
        at(41); one.sync()
        assertFalse(isMember())
        assertNull(chapter(2)); assertNull(chapter(3)); assertEquals(id(1), resume())
        assertNull(one.library.localChange())
        assertFalse(one.collect())
    }

    @Test fun whatAnotherDeviceReadLaterWins() {
        val (one, other) = pair()
        at(28); one.mark(4, true)
        at(30); one.open(1); one.scroll(1, 0.85)
        at(32); one.open(2)
        // The other device had not heard of the removal.
        at(36); other.open(1); other.scroll(1, 0.95); other.open(3); other.scroll(3, 0.2); other.mark(4, true); other.mark(4, false)
        other.sync()
        one.removeAndReturn()
        assertEverywhere(1, 0.95, continues = 3, one, other)
        for (computer in listOf(one, other)) assertFalse(computer.reads(4))
        assertFalse(chapter(4)!!.read)
    }

    @Test fun whatAnotherDeviceReadEarlierLoses() {
        val (one, other) = pair()
        at(20); other.open(1); other.scroll(1, 0.8); other.open(3); other.scroll(3, 0.2)
        at(30); one.open(1); one.scroll(1, 0.85)
        at(32); one.open(4); one.scroll(4, 0.1)
        other.sync()
        one.removeAndReturn()
        assertEverywhere(1, 0.85, continues = 4, one, other)
    }

    @Test fun readingOnWhileTheBookIsAwayHasItsOwnTime() {
        val (one, other) = pair()
        at(30); one.open(1)
        at(32); one.scroll(1, 0.85)
        one.removeAndReturn {
            at(45); other.scroll(1, 0.3)
            at(50); one.open(1); one.scroll(1, 0.9)
            at(51); other.sync()
        }
        assertEverywhere(1, 0.9, continues = 1, one, other)
    }

    @Test fun readingOnWhileTheBookIsAwayInAChapterThatStaysOpenSurvives() {
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85)
        one.removeAndReturn { at(50); one.scroll(1, 0.9) }
        assertEverywhere(1, 0.9, continues = 1, one, other)
    }

    @Test fun readingOnWhileTheBookIsAwayFollowsAPlaceThatWaitsInTheQueue() {
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85); one.collect()
        at(40); one.member(false); one.collect()
        at(50); one.scroll(1, 0.9)
        at(60); one.member(true)
        assertEverywhere(1, 0.9, continues = 1, one, other)
    }

    @Test fun readingOnWhileTheBookIsAwaySurvivesAnotherRemoval() {
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85)
        at(40); one.member(false)
        at(50); one.scroll(1, 0.9)
        at(51); one.member(true); one.member(false); one.member(true)
        assertEverywhere(1, 0.9, continues = 1, one, other)
    }

    @Test fun marksChangedAgainWhileTheBookIsAwayHaveTheirOwnTime() {
        val (one, other) = pair()
        at(20); one.mark(3, true); one.sync(); other.sync()
        at(30); one.mark(2, true); one.mark(3, false)
        one.removeAndReturn {
            at(45); other.mark(2, true); other.mark(3, false)
            at(50); one.mark(2, false); one.mark(3, true)
            at(51); other.sync()
        }
        settle(one, other)
        for (computer in listOf(one, other)) { assertFalse(computer.reads(2)); assertTrue(computer.reads(3)) }
    }

    @Test fun theBookPutBackByAnotherDeviceKeepsWhatWasReadHere() {
        val (one, other) = pair()
        at(30); one.open(2); one.scroll(2, 0.4)
        at(40); one.member(false)
        at(41); one.sync(); other.sync()
        at(50); other.member(true); other.sync()
        assertEverywhere(2, 0.4, continues = 2, one, other)
    }

    @Test fun signingOutWhileTheBookIsAwayKeepsWhatWasRead() {
        val (one, other) = pair()
        at(32); one.scroll(1, 0.85); one.mark(3, true)
        at(34); one.open(2); one.scroll(2, 0.4)
        at(40); one.member(false)
        at(41); one.sync()
        at(45); one.signOut()
        at(50); one.signIn(); one.sync()
        at(60); one.member(true); one.sync(); one.sync()
        assertEverywhere(2, 0.4, continues = 2, one, other)
        assertEverywhere(1, 0.85, continues = 2, one, other)
        assertTrue(other.reads(3))
    }

    @Test fun removingAndReturningWhileSignedOutKeepsWhatWasRead() {
        val (one, other) = pair()
        at(20); one.signOut()
        at(30); one.open(1); one.scroll(1, 0.85)
        at(32); one.open(2); one.scroll(2, 0.4)
        at(40); one.member(false)
        at(45); one.signIn(); one.sync()
        at(60); one.member(true); one.sync(); one.sync()
        assertEverywhere(2, 0.4, continues = 2, one, other)
        assertEverywhere(1, 0.85, continues = 2, one, other)
    }

    private companion object { const val BASE = 1_700_000_000_000L }
}
