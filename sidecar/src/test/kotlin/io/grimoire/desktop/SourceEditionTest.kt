package io.grimoire.desktop

import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/**
 * Another edition of the same EPUB from a source, without lasting addresses ([SourceBookMoveTest] has those). Its
 * chapters have the addresses `<novel>/<position>`; what the
 * reader has follows the chapter, and what is in doubt stays beside the list. Android's `SourceEditionTest`.
 */
class SourceEditionTest {
    @get:Rule val temp = TemporaryFolder()

    private val open = ArrayList<LocalLibrary>()

    @After fun close() = open.forEach { it.close() }

    private fun chapter(title: String, body: String, id: String = title) =
        ImportedChapter(title, listOf(PageContent.Text(body)), id)

    private fun names(vararg titles: String) = titles.map { chapter(it, "Text of $it, which is long enough to say something.") }

    private fun matched(
        previous: List<ImportedChapter>, next: List<ImportedChapter>, url: String = "/n/1",
        identities: List<SourceIdentity?> = previous.map { null },
    ): List<String?> {
        val rows = previous.mapIndexed { index, chapter ->
            val edition = EditionChapter(chapter)
            EditionRow("$url/$index", chapter.title, identities[index] ?: SourceIdentity.of(edition, edition.titles, ""))
        }
        return matchEdition(url, rows, next).map { it.row?.url }
    }

    // ---- Which chapter is which ----

    @Test fun aChapterWithTheSameTextIsTheSameWhereverItIsNow() {
        val before = names("Alpha", "Beta", "Gamma")
        val after = listOf(chapter("Prologue", "Another beginning, quite different.")) + before
        assertEquals(listOf(null, "/n/1/0", "/n/1/1", "/n/1/2"), matched(before, after))
    }

    @Test fun aCorrectedChapterIsKnownByItsTitleWhenThatIsAllThereIs() {
        val before = names("Alpha", "Beta", "Gamma")
        val after = listOf(
            chapter("Alpha", "Alpha was corrected here and says more now."),
            chapter("Beta", "Beta was corrected too, in another way."),
            chapter("Gamma", "And Gamma also differs."),
        )
        assertEquals(listOf("/n/1/0", "/n/1/1", "/n/1/2"), matched(before, after))
    }

    @Test fun titlesThatOnlyCountSayNothingOnceAChapterComesBefore() {
        val before = (1..3).map { chapter("Chapter $it", "Text number $it, long enough to be known by.") }
        // The text moved, the titles did not: by text, "Chapter 2" is where "Chapter 1" was.
        val after = listOf(chapter("Chapter 1", "A new first chapter says other things.")) +
            before.mapIndexed { index, c -> chapter("Chapter ${index + 2}", c.content.filterIsInstance<PageContent.Text>().single().text) }
        assertEquals(listOf(null, "/n/1/0", "/n/1/1", "/n/1/2"), matched(before, after))
    }

    @Test fun aCountingTitleNeverMatchesWithoutItsText() {
        val before = (1..3).map { chapter("Chapter $it", "Text number $it, long enough to be known by.") }
        val after = listOf(chapter("Prologue", "A new first chapter says other things.")) +
            (1..3).map { chapter("Chapter $it", "Rewritten body for $it, quite different.") }
        // Every title now stands where another one stood, and no text is the same: nothing is the same chapter.
        assertEquals(listOf<String?>(null, null, null, null), matched(before, after))
    }

    @Test fun aTitleOfTwoChaptersIsNoProof() {
        val before = listOf(chapter("Interlude", "First interlude, with its own words."),
            chapter("Interlude", "Second interlude, with other words."), chapter("Coda", "The end, as it was told once."))
        val after = listOf(chapter("Prologue", "How it begins, in other words."), chapter("Interlude", "A third one, with new words."),
            chapter("Interlude", "A fourth one, with newer words."), chapter("Coda", "The end, as it is told now."))
        // Only "Coda" is one chapter by its title.
        assertEquals(listOf<String?>(null, null, null, "/n/1/2"), matched(before, after))
    }

    @Test fun theListThatIsTheSameButCorrectedKeepsEveryChapterWhereItIs() {
        val before = (1..3).map { chapter("Chapter $it", "Old text of $it, long enough to count.") }
        val after = (1..4).map { chapter("Chapter $it", "New text of $it, corrected and quite different.") }
        assertEquals(listOf("/n/1/0", "/n/1/1", "/n/1/2", null), matched(before, after))
    }

    @Test fun picturesTellChaptersWithNoWordsApart() {
        fun art(vararg urls: String) = ImportedChapter("Plate", urls.map { PageContent.Image(it) }, "plate-${urls.joinToString()}")
        val before = listOf(art("data:image/png;base64,AAAA"), art("data:image/png;base64,BBBB"))
        val after = listOf(art("data:image/png;base64,BBBB"), art("data:image/png;base64,AAAA"))
        assertEquals(listOf("/n/1/1", "/n/1/0"), matched(before, after))
    }

    @Test fun aRecordIsOfAChapterByItsTitleAndSyncCutsLongOnes() {
        assertTrue(isTitleOf(listOf("Beta"), "Beta"))
        assertFalse(isTitleOf(listOf("Beta"), "Gamma"))
        assertTrue(isTitleOf(listOf("x".repeat(400)), "x".repeat(400)))
        assertEquals(1, chapterNamed(listOf(listOf("Alpha"), listOf("Beta")), "Beta"))
        // Only a number: no chapter is meant by it.
        assertNull(chapterNamed(listOf(listOf("Chapter 1"), listOf("Chapter 2")), "Chapter 2"))
        assertTrue(isEarlierTitleOf("Part 1 · Beta", emptyList(), "Beta"))
        assertTrue(isEarlierTitleOf("Beta", listOf("Gamma", "Delta"), "Delta"))
        assertFalse(isEarlierTitleOf("Beta", listOf("Gamma"), "Delta"))
    }

    @Test fun anAbsentAddressIsNeverSynced() {
        val away = absentChapterAddress()
        assertTrue(isAbsentChapter(away))
        assertNull(syncedChapterUrl(away))
        assertEquals("/n/1/3", syncedChapterUrl("/n/1/3"))
        assertEquals(3, sourceChapterPlace("/n/1", "/n/1/3"))
        assertNull(sourceChapterPlace("/n/1", away))
    }

    // ---- What the library keeps ----

    private val key = NovelKey(SOURCE, "/n/1")

    private fun library(): LocalLibrary = LocalLibrary(temp.newFolder().toPath()).also { open += it }

    private fun LocalLibrary.store(chapters: List<ImportedChapter>, now: Long = 1L, account: String? = null): SavedBook {
        val file = temp.newFile().toPath()
        Files.write(file, EpubSourceTest.book(chapters.map { it.title to (it.content.single() as PageContent.Text).text }))
        if (book(key) == null) remember(key, io.grimoire.api.model.novel.Novel("/n/1", "Treasure Island", io.grimoire.api.model.lang.Language.EN), emptyList())
        favorite(key, true)
        // As versions before the lasting addresses took a file, and as one that cannot have them is taken now.
        val (novel, parsed) = parseSourceEpub(file, key.url, "Treasure Island")
        return checkNotNull(storeSourceEpub(key, novel, parsed, now, file, Files.newInputStream(file).use(LocalBooks::sha256), account))
    }

    @Test fun backupMarksAtReusedAndMissingAddressesStayBesideTheFileUntilTheirChaptersReturn() {
        val library = library()
        val titles = names("Alpha", "Beta", "Gamma", "Delta")
        val original = library.store(titles)
        val file = temp.newFile().toPath()
        val backup = original.copy(
            readChapters = setOf("/n/1/0", "/n/1/1", "/n/1/3"),
            firstReadAt = mapOf("/n/1/1" to 9L),
            incognitoRead = setOf("/n/1/3"),
            lastReadAt = 10L,
            resumeChapterUrl = "/n/1/2",
            portableProgress = mapOf("/n/1/2" to PortableChapterProgress(0.4, 1, 0)),
        )
        writeBackup(file, listOf(backup), emptyList(), emptyList(), "1", 11L)
        val contents = readBackup(file)
        library.store(names("Alpha", "Other", "Another"), 12L)
        assertEquals(3, library.restoreBackup(contents, 13L).marked)
        assertEquals(0, library.restoreBackup(contents, 14L).marked)
        val here = checkNotNull(library.book(key))
        assertEquals(listOf("Alpha", "Other", "Another"), here.chapters.map { it.name })
        assertEquals(setOf("/n/1/0"), here.readChapters)
        assertNull(here.resumeChapterUrl)
        assertNull(here.position)
        assertEquals(setOf("/n/1/0"), here.portableProgress.keys.filterNot(::isAbsentChapter).toSet())
        assertEquals(1.0, here.portableProgress.getValue("/n/1/0").fraction, 0.001)
        assertEquals(3, library.extensionRead { db ->
            db.query("SELECT chapter_url FROM source_chapter_identities WHERE listed=0") { it.getString(1) }
        }.count(::isAbsentChapter))

        val returned = library.store(titles, 15L)
        assertEquals(backup.readChapters, returned.readChapters)
        assertEquals(9L, returned.firstReadAt["/n/1/1"])
        assertEquals(backup.incognitoRead, returned.incognitoRead)
        assertEquals(0.4, returned.portableProgress.getValue("/n/1/2").fraction, 0.001)
    }

    @Test fun progressFromAnotherEditionDoesNotStartTheBookOrSendAPlace() {
        val library = library()
        val original = library.store(names("Alpha"))
        val file = temp.newFile().toPath()
        val backup = original.copy(
            lastReadAt = 1L,
            resumeChapterUrl = "/n/1/0",
            portableProgress = mapOf("/n/1/0" to PortableChapterProgress(0.6, 1, 0)),
        )
        writeBackup(file, listOf(backup), emptyList(), emptyList(), "1", 2L)
        library.store(names("Other"), 3L)
        val sync = Sync(library)
        sync.queue()
        library.restoreBackup(readBackup(file), 4L)
        val here = checkNotNull(library.book(key))
        assertFalse(here.isStarted())
        assertNull(here.resumeChapterUrl)
        assertTrue(isAbsentChapter(here.portableProgress.keys.single()))
        sync.queue()
        assertTrue(sync.states().none { it.progress != null })
    }

    private fun backup(book: SavedBook): BackupContents {
        val file = temp.newFile().toPath()
        writeBackup(file, listOf(book), emptyList(), emptyList(), "1", 1L)
        return readBackup(file)
    }

    @Test fun backupFollowsUniqueMovedTitlesButDoesNotGuessBetweenDuplicateOrCountingTitles() {
        val library = library()
        val original = library.store(names("Alpha", "Beta", "Interlude", "Chapter 1"))
        val contents = backup(original.copy(
            readChapters = original.chapters.mapTo(HashSet()) { it.url },
            incognitoRead = setOf("/n/1/1"),
            resumeChapterUrl = "/n/1/0", lastReadAt = 10L,
        ))
        library.store(names("Prologue", "Alpha", "Beta", "Interlude", "Interlude", "Chapter 1"), 2L)
        library.restoreBackup(contents, 11L)
        val here = checkNotNull(library.book(key))
        assertEquals(setOf("/n/1/1", "/n/1/2"), here.readChapters)
        assertEquals(setOf("/n/1/2"), here.incognitoRead)
        assertEquals("/n/1/1", here.resumeChapterUrl)
    }

    @Test fun aBackupReusesAnUnlistedChapterEvenWhenThePositionDiffers() {
        val library = library()
        val original = library.store(names("Alpha", "Beta"))
        val contents = backup(original.copy(readChapters = setOf("/n/1/1")))
        library.markChapters(listOf(ChapterKey(key, "/n/1/1")), read = true, now = 2L)
        library.store(names("Alpha"), 3L)
        assertEquals(0, library.restoreBackup(contents, 4L).marked)
        val entry = contents.novels.single()
        val moved = entry.copy(chapters = listOf(entry.chapters.single().copy(url = "/n/1/3")), readChapters = setOf("/n/1/3"))
        assertEquals(0, library.restoreBackup(contents.copy(novels = listOf(moved)), 5L).marked)
        assertEquals(1, library.extensionRead { db ->
            db.query("SELECT 1 FROM source_chapter_identities WHERE listed=0") { 1 }.size
        })
        val returned = library.store(names("Alpha") + chapter("Beta", "A completely revised text of this chapter."), 6L)
        assertEquals(setOf("/n/1/1"), returned.readChapters)
    }

    @Test fun otherEditionPlacesSurviveRefreshAndDoNotRetimeOrPreventRestartOfTheListedBook() {
        val library = library()
        val original = library.store(names("Alpha", "Beta"))
        val contents = backup(original.copy(
            lastReadAt = 100L, resumeChapterUrl = "/n/1/0",
            portableProgress = mapOf("/n/1/0" to PortableChapterProgress(0.4, 1, 0),
                "/n/1/1" to PortableChapterProgress(0.6, 2, 0, privatePlace = true)),
        ))
        val current = library.store(names("Other"), 2L)
        library.extensionWrite { db ->
            db.putBook(current.copy(resumeChapterUrl = "/n/1/0", resumeOpenedAt = 10L, lastReadAt = 10L))
        }
        library.restoreBackup(contents, 101L)
        val here = library.rememberSourceBook(key, current.novel)
        assertEquals(10L, here.resumeOpenedAt)
        assertEquals(10L, here.lastReadAt)
        assertEquals("/n/1/0", here.resumeChapterUrl)
        assertEquals(2, here.portableProgress.size)
        library.store(names("Other"), 102L)
        library.markChapters(listOf(ChapterKey(key, "/n/1/0")), read = false, now = 103L)
        assertNull(library.book(key)!!.resumeChapterUrl)
        val restored = library.store(names("Alpha", "Beta"), 104L)
        assertEquals(0.4, restored.portableProgress.getValue("/n/1/0").fraction, 0.001)
        assertTrue(restored.portableProgress.getValue("/n/1/1").privatePlace)
        assertEquals(0.6, restored.portableProgress.getValue("/n/1/1").fraction, 0.001)
        assertNull(library.chapterProgress(ChapterKey(key, "/n/1/1")))
    }

    @Test fun backupRecognizesAnEarlierTitleAtTheSameAddress() {
        val library = library()
        val original = library.store(names("Alpha"))
        val file = temp.newFile().toPath()
        writeBackup(file, listOf(original.copy(readChapters = setOf("/n/1/0"))), emptyList(), emptyList(), "1", 2L)
        library.store(listOf(names("Alpha").single().copy(title = "New title")), 3L)
        library.restoreBackup(readBackup(file), 4L)
        val here = checkNotNull(library.book(key))
        assertEquals("New title", here.chapters.single().name)
        assertEquals(setOf("/n/1/0"), here.readChapters)
    }

    @Test fun aChapterThatMovedTakesWhatWasReadAlong() {
        val library = library()
        library.store(names("Alpha", "Beta", "Gamma"))
        library.markChapters(listOf(ChapterKey(key, "/n/1/1")), read = true, now = 5L)
        val moved = library.store(listOf(chapter("Prologue", "Something else entirely, to begin with.")) + names("Alpha", "Beta", "Gamma"), 6L)
        assertEquals(setOf("/n/1/2"), moved.readChapters)
        assertEquals(listOf("Prologue", "Alpha", "Beta", "Gamma"), moved.chapters.map { it.name })
    }

    @Test fun aReadChapterTheFileDoesNotHaveStaysBesideTheListAndComesBack() {
        val library = library()
        library.store(names("Alpha", "Beta", "Gamma"))
        library.markChapters(listOf(ChapterKey(key, "/n/1/1"), ChapterKey(key, "/n/1/2")), read = true, now = 5L)
        val without = library.store(names("Alpha", "Gamma"), 6L)
        // Gamma follows its text. Beta is read, and not in the file: it is kept, and is nothing the book counts.
        assertEquals(listOf("Alpha", "Gamma"), without.chapters.map { it.name })
        assertEquals(setOf("/n/1/1"), without.readChapters)
        val kept = library.extensionRead { db ->
            db.query("SELECT chapter_url, listed FROM source_chapter_identities WHERE listed = 0") { it.getString(1) to it.getLong(2) }
        }
        assertEquals(1, kept.size)
        assertTrue(isAbsentChapter(kept.single().first))
        assertEquals(1, library.extensionRead { db -> db.query("SELECT 1 FROM reading_states WHERE chapter_url GLOB 'absent:*'") { 1 } }.size)
        val back = library.store(names("Alpha", "Beta", "Gamma"), 7L)
        assertEquals(setOf("/n/1/1", "/n/1/2"), back.readChapters)
        assertEquals(0, library.extensionRead { db -> db.query("SELECT 1 FROM source_chapter_identities WHERE listed = 0") { 1 } }.size)
    }

    @Test fun aChapterNobodyReadLeavesWithTheEditionItWasIn() {
        val library = library()
        library.store(names("Alpha", "Beta", "Gamma"))
        library.store(names("Alpha", "Gamma"), 2L)
        assertEquals(0, library.extensionRead { db -> db.query("SELECT 1 FROM source_chapter_identities WHERE listed = 0") { 1 } }.size)
        assertEquals(0, library.extensionRead { db -> db.query("SELECT 1 FROM contents WHERE chapter_url NOT GLOB '/n/1/[01]'") { 1 } }.size)
    }

    // ---- The file each book keeps ----

    @Test fun twoBooksWithTheSameBytesKeepAFileOfTheirOwn() {
        val library = library()
        val other = NovelKey(SOURCE + 1, "/n/2")
        library.remember(key, io.grimoire.api.model.novel.Novel("/n/1", "Treasure Island", io.grimoire.api.model.lang.Language.EN), emptyList())
        library.remember(other, io.grimoire.api.model.novel.Novel("/n/2", "Treasure Island", io.grimoire.api.model.lang.Language.EN), emptyList())
        val file = temp.newFile().toPath()
        Files.write(file, EpubSourceTest.book(listOf("Alpha" to "Text of Alpha, long enough.")))
        library.keepSourceEpub(key, file, "Treasure Island", 1L)
        library.keepSourceEpub(other, file, "Treasure Island", 1L)
        val first = checkNotNull(library.sourceOriginal(key))
        val second = checkNotNull(library.sourceOriginal(other))
        assertNotEquals(first, second)
        assertEquals(-1L, Files.mismatch(first, second))
        library.deleteSourceDownload(key)
        assertNull(library.sourceOriginal(key))
        assertTrue(Files.isRegularFile(second))
        assertNotNull(library.sourceOriginal(other))
    }

    @Test fun aFileThatIsKeptAgainReplacesTheOneBeforeAndLeavesNoOther() {
        val library = library()
        library.store(names("Alpha"))
        val first = checkNotNull(library.sourceOriginal(key))
        library.store(names("Alpha", "Beta"), 2L)
        val second = checkNotNull(library.sourceOriginal(key))
        assertNotEquals(first, second)
        assertFalse(Files.exists(first))
        assertEquals(1, Files.list(second.parent).use { it.filter { f -> f.fileName.toString().endsWith(".epub") }.count() }.toInt())
    }

    @Test fun theSameFileKeptAgainKeepsWhatWasAllowedForItButAnotherDoesNot() {
        val library = library()
        library.store(names("Alpha"))
        library.extensionWrite { it.execute("UPDATE novel_files SET manual=1, autoUpload=1, uploadAccount='A'") }
        fun row() = library.extensionRead { db ->
            db.query("SELECT manual, autoUpload, uploadAccount FROM novel_files") { Triple(it.getLong(1), it.getLong(2), it.getString(3)) }.single()
        }
        // The same bytes again, as after Download EPUB again while the upload could not go: still allowed, not sent yet.
        library.store(names("Alpha"), 2L)
        assertEquals(Triple(1L, 1L, "A"), row())
        // Other bytes are another file: nothing was allowed for it.
        library.store(names("Alpha", "Beta"), 3L)
        assertEquals(Triple(0L, 0L, null), row())
    }

    @Test fun aKeptDamagedLibraryProtectsOriginalsAndPartialsFromStartupCleanup() {
        val library = library()
        library.store(names("Alpha"))
        val sources = checkNotNull(library.sourceOriginal(key)).parent
        val orphan = Files.write(sources.resolve("${java.util.UUID.randomUUID()}.epub"), byteArrayOf(1))
        val partial = Files.createFile(sources.parent.resolve(".import-abandoned.tmp"))
        val damaged = Files.createFile(sources.parent.parent.resolve("library.sqlite.damaged"))
        assertEquals(0, library.sweepOriginals())
        assertEquals(0, library.sweepSourceOriginals())
        assertTrue(Files.exists(orphan))
        assertTrue(Files.exists(partial))
        Files.delete(damaged)
        assertEquals(1, library.sweepOriginals())
        assertEquals(1, library.sweepSourceOriginals())
    }

    @Test fun onlyAFileOfTheNameWeGiveWithNoBookIsSweptAtAStart() {
        val library = library()
        library.store(names("Alpha"))
        val kept = checkNotNull(library.sourceOriginal(key))
        val folder = kept.parent
        val orphan = Files.write(folder.resolve("${java.util.UUID.randomUUID()}.epub"), byteArrayOf(1))
        val users = Files.write(folder.resolve("Treasure Island.epub"), byteArrayOf(2))
        assertEquals(1, library.sweepSourceOriginals())
        assertFalse(Files.exists(orphan))
        assertTrue(Files.exists(users))
        assertTrue(Files.exists(kept))
    }

    // ---- What sync holds and waits to send ----

    private class Sync(val library: LocalLibrary) {
        val database = DesktopSyncDatabase(library)
        val mirror = DesktopLibraryMirror(java.util.Random(7))
        val store = SqlSyncStore(database, mirror)

        init {
            runBlocking {
                database.transaction { mirror.install(it) }
                store.transaction { saveState(SyncState("owner", "dev_a", cursor = "c", fullResync = false)) }
            }
        }

        fun <T> run(block: suspend io.grimoire.reading.sync.SyncTransaction.() -> T): T = runBlocking { store.transaction(block) }
        fun queue(): List<QueuedEdit> = run { queued(0, 10_000) }
        fun states(): List<SyncEdit.PutChapterState> = queue().mapNotNull { it.edit as? SyncEdit.PutChapterState }
        fun looksFirst(edit: SyncEdit): Boolean = runBlocking { store.transactionWithSql { sql, tx -> mirror.looksFirst(sql, tx, edit) } }
    }

    private val novelId = SyncIds.novelId(SOURCE, "/n/1")
    private fun id(index: Int) = SyncIds.chapterId(novelId, "/n/1/$index")

    @Test fun aChapterThatMovedIsSaidCompletelyAtItsNewAddressAndNeverAtTheOldOne() {
        val library = library()
        val sync = Sync(library)
        library.store(names("Alpha", "Beta", "Gamma"))
        library.markChapters(listOf(ChapterKey(key, "/n/1/1")), read = true, now = 5L)
        sync.queue()
        library.store(listOf(chapter("Prologue", "Something else entirely, to begin with.")) + names("Alpha", "Beta", "Gamma"), 6L)
        val said = sync.states().filter { it.chapterTitle == "Beta" }
        assertTrue(said.toString(), said.isNotEmpty())
        assertTrue(said.all { it.chapterUrl == "/n/1/2" && it.chapterId == id(2) })
        val last = said.last()
        assertEquals(true, last.read?.read)
        assertNotNull("a whole record says its place too", last.progress)
        // Nothing is said of the address the chapter left, under the title of the chapter that is there now.
        assertTrue(sync.states().none { it.chapterUrl == "/n/1/1" && it.chapterTitle == "Beta" })
    }

    @Test fun aRecordOfAnotherEditionsChapterIsNotApplied() {
        val library = library()
        val sync = Sync(library)
        library.store(names("Alpha", "Beta", "Gamma"))
        sync.queue()
        val other = SyncRecord.ChapterState(
            id(0), novelId, "/n/1/0", read = true, firstReadAt = 1_700_000_000_000L, seq = 1,
            hlc = Hlc(1_700_000_000_000L, 0, "dev_b"), chapterTitle = "Zeta", chapterNumber = 1.0,
        )
        sync.run { put(other, 1) }
        assertFalse(library.book(key)!!.readChapters.contains("/n/1/0"))
        val same = other.copy(chapterTitle = "Alpha", seq = 2, hlc = Hlc(1_700_000_000_001L, 0, "dev_b"))
        sync.run { put(same, 2) }
        assertTrue(library.book(key)!!.readChapters.contains("/n/1/0"))
    }

    @Test fun anEditSentOfAChapterOfASourceEpubLooksAtWhatIsThereFirst() {
        val library = library()
        val sync = Sync(library)
        library.store(names("Alpha", "Beta"))
        val edit = SyncEdit.PutChapterState(id(0), novelId, "/n/1/0", chapterTitle = "Alpha")
        assertTrue(sync.looksFirst(edit))
        val elsewhere = SyncEdit.PutChapterState(SyncIds.chapterId(novelId, "/x/0"), novelId, "/x/0")
        assertFalse(sync.looksFirst(elsewhere))
    }

    private fun record(index: Int, title: String, at: Long, seq: Long, read: Boolean = true) = SyncRecord.ChapterState(
        id(index), novelId, "/n/1/$index", read = read, firstReadAt = 1_700_000_000_000L, seq = seq,
        hlc = Hlc(at, 0, "dev_b"), chapterTitle = title, chapterNumber = index + 1.0,
    )

    @Test fun whatWaitsAtAnAddressThatTakesAnotherChaptersRecordIsSaidCompletely() {
        val library = library()
        val sync = Sync(library)
        library.store(names("Alpha", "Beta", "Gamma"))
        library.markChapters(listOf(ChapterKey(key, "/n/1/0")), read = true, now = 5L)
        sync.queue()
        // Another device's chapter has its record at this address, newer than what waits here.
        sync.run { put(record(0, "Zeta", 1_800_000_000_000L, 1), 1); pulled() }
        val waiting = sync.states().filter { it.chapterUrl == "/n/1/0" }
        assertTrue(waiting.toString(), waiting.isNotEmpty())
        // No mark or place stays under the title of this chapter without all the rest.
        assertTrue(waiting.toString(), waiting.all { it.chapterTitle == "Alpha" && it.read != null && it.progress != null })
        assertTrue(waiting.any { it.read?.read == true })
    }

    /** What was seen of this chapter's mark is not changed by a record of the chapter that another edition has at its address. */
    @Test fun anotherEditionsRecordSaysNothingOfTheUnreadHere() {
        fun said(title: String, second: Int, read: Boolean) = record(0, title, 1_700_000_000_000L + second * 1000L, second.toLong(), read)
            .copy(firstReadAt = null, progress = ChapterProgress(0.5))
        fun marked(vararg records: SyncRecord.ChapterState): Pair<Hlc?, Hlc?> {
            val library = library()
            val sync = Sync(library)
            library.store(names("Alpha", "Beta", "Gamma"))
            sync.queue()
            for (record in records) sync.run { put(record, record.seq) }
            return library.extensionWrite { connection ->
                val sql = JdbcSyncSql(connection)
                SourceChapters(sql).decision(key, "/n/1/0")?.mark to SourceChapters.markedAt(sql, said("Alpha", 90, read = false))
            }
        }
        val unread = said("Alpha", 10, read = false)
        val taken = marked(said("Alpha", 5, read = true), unread, said("Zeta", 20, read = true))
        assertEquals("the unread is the last decision here", unread.hlc, taken.first)
        assertEquals(unread.hlc, taken.second)
        val finish = said("Alpha", 5, read = true)
        val beside = marked(finish, said("Zeta", 20, read = false))
        assertEquals("the finish is the last decision here", finish.hlc, beside.first)
        assertNull("nobody marked this one unread", beside.second)
    }

    @Test fun aChapterTakenByAnotherDeviceIsSentAgainOnceAndNoMore() {
        val library = library()
        val sync = Sync(library)
        library.store(names("Alpha", "Beta", "Gamma", "Zeta"))
        library.markChapters(listOf(ChapterKey(key, "/n/1/0")), read = true, now = 5L)
        // What waits is sent: only a new say of the chapter counts below.
        sync.run { dequeue(queued(0, 10_000).map { it.position }) }
        assertTrue(sync.states().isEmpty())
        // Another edition had "Zeta" at the first address. That device has this edition now: its Zeta has a newer record at
        // the address it has here, so the old one at the first address says nothing any more.
        sync.run {
            put(record(0, "Zeta", 1_800_000_000_000L, 1), 1)
            put(record(3, "Zeta", 1_800_000_000_500L, 2), 2)
            pulled()
        }
        val first = sync.states().count { it.chapterUrl == "/n/1/0" && it.chapterTitle == "Alpha" }
        assertTrue("sent after the pull", first >= 1)
        // What was said is sent: another say of the chapter after this would be a second send.
        sync.run { dequeue(queued(0, 10_000).map { it.position }) }
        sync.run { pulled() }
        sync.run { put(record(3, "Zeta", 1_800_000_000_900L, 3), 3); pulled() }
        assertTrue(sync.states().toString(), sync.states().none { it.chapterUrl == "/n/1/0" })
    }

    private companion object {
        const val SOURCE = 77L
    }
}
