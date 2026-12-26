package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.AnchorBlock
import io.grimoire.reading.anchor.AnchorPosition
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.encodeChapterContent
import io.grimoire.reading.place.PlaceOffer
import io.grimoire.reading.place.TextPlaces
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.lettersBefore
import io.grimoire.reading.place.offsetOfLetter
import io.grimoire.reading.place.shownPercent
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.PreparedDownload
import io.grimoire.reading.storage.ReadingStateRecord
import io.grimoire.reading.chapterWordCount
import io.grimoire.reading.storage.downloadDigest
import io.grimoire.reading.storage.encodeReadingStateRecord
import io.grimoire.reading.sync.BookDownload
import io.grimoire.reading.sync.BookLockerRemote
import io.grimoire.reading.sync.BookLockerStatus
import io.grimoire.reading.sync.BookUpload
import io.grimoire.reading.sync.DeletedBookFile
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.NudgeRefusedException
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Comprehensive verification of `reading-core 0.7.0` adoption: TextPlaces, PlaceRule offers,
 * ContinueRule, EpubDocument text walk + unpack limits + in-place upgrades, SyncMirror accountReset
 * & read-request edge cases, SyncNudgeClient 429/deviceId, Incognito backup hardening, and Book Locker
 * re-upload from KEPT_LOCAL.
 */
class ReadingCore070AdoptionTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private var seed = 0L

    @After fun closeAll() = opened.asReversed().forEach { it.close() }

    private fun newLibrary(): LocalLibrary = LocalLibrary(temp.newFolder().toPath()).also { opened += it }

    private fun ZipOutputStream.entry(name: String, body: String) = entry(name, body.toByteArray(Charsets.UTF_8))

    private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun buildEpub(name: String = "book.epub", build: ZipOutputStream.() -> Unit): Path =
        temp.newFolder().toPath().resolve(name).also { path ->
            ZipOutputStream(Files.newOutputStream(path)).use(build)
        }

    // ---- 1. TextPlaces worked examples ----

    @Test fun textPlacesMatchesWorkedExamplesAndUnicodeWhitespace() {
        val chapterA = TextPlaces(
            listOf(
                AnchorBlock.Text("a".repeat(100)),
                AnchorBlock.Text("b".repeat(300)),
                AnchorBlock.Image("https://example.test/img.png"),
                AnchorBlock.Separator,
                AnchorBlock.Text("c".repeat(100)),
            ),
        )
        assertEquals(1000L, chapterA.total)
        assertEquals(0.0, chapterA.placeAt(TopOfPage.Start), 0.0)
        assertEquals(0.0, chapterA.placeAt(TopOfPage.Text(0, 0)), 0.0)
        assertEquals(0.15, chapterA.placeAt(TopOfPage.Text(1, 50)), 1e-9)
        assertEquals(0.4, chapterA.placeAt(TopOfPage.Image(2, 0.0)), 1e-9)
        assertEquals(0.65, chapterA.placeAt(TopOfPage.Image(2, 0.5)), 1e-9)
        assertEquals(0.9, chapterA.placeAt(TopOfPage.Text(3, 0)), 1e-9)
        assertEquals(0.94, chapterA.placeAt(TopOfPage.Text(4, 40)), 1e-9)
        assertEquals(1.0, chapterA.placeAt(TopOfPage.End), 0.0)

        assertEquals(TopOfPage.Start, chapterA.topFor(0.0))
        assertEquals(TopOfPage.Text(1, 50), chapterA.topFor(0.15))
        assertEquals(TopOfPage.Text(1, 277), chapterA.topFor(0.377))
        assertEquals(TopOfPage.Image(2, 0.0), chapterA.topFor(0.4))
        assertEquals(TopOfPage.Image(2, 0.5), chapterA.topFor(0.65))
        assertEquals(TopOfPage.Text(4, 0), chapterA.topFor(0.9))
        assertEquals(TopOfPage.Text(4, 99), chapterA.topFor(0.99999))
        assertEquals(TopOfPage.End, chapterA.topFor(1.0))
        assertEquals(TopOfPage.Start, chapterA.topFor(-0.2))
        assertEquals(TopOfPage.End, chapterA.topFor(1.4))
        assertNull(chapterA.topFor(Double.NaN))

        assertEquals(10, lettersBefore("The cat sat.", 12))
        assertEquals(6, lettersBefore("The cat sat.", 8))
        assertEquals(6, lettersBefore("The cat\u00A0sat.", 8))
        assertEquals(7, lettersBefore("The cat\u200B sat.", 9))
        assertEquals(1, offsetOfLetter("A\uD83D\uDE00B", 2))

        assertEquals(0, shownPercent(0.0))
        assertEquals(29, shownPercent(0.29))
        assertEquals(99, shownPercent(0.99999))
        assertEquals(100, shownPercent(1.0))
    }

    // ---- 2. PlaceRule quiet offers, persistence, sign-out & open fetch ----

    @Test fun quietFurtherOfferPersistsAcrossRestartClearsOnAcceptDismissOrMoveAndSkipsSameDeviceStepBack() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/place")
        val ch1 = ChapterKey(key, "/c/1")

        fun setupDevice(dir: Path): Triple<LocalLibrary, DesktopSyncDatabase, SyncEngine> {
            val lib = LocalLibrary(dir).also { opened += it }
            val db = DesktopSyncDatabase(lib)
            val mirror = DesktopLibraryMirror(Random(++seed))
            val engine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(db, mirror), service.remote, random = Random(++seed))
            runBlocking { db.transaction { mirror.install(it) } }
            return Triple(lib, db, engine)
        }

        val dirA = temp.newFolder().toPath()
        val dirB = temp.newFolder().toPath()
        val (libA, _, engA) = setupDevice(dirA)
        val (libB, _, engB) = setupDevice(dirB)

        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        for (lib in listOf(libA, libB)) {
            lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
            for (ch in chapters) {
                val pages = (0..9).map { NovelPage(it, PageContent.Text("Paragraph $it of ${ch.name} " + "word ".repeat(20))) }
                val payload = encodeChapterContent(pages)
                lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
            }
            lib.favorite(key, true)
            lib.setHistoryRecording(true)
        }
        engA.sync(); engB.sync()

        // Device A reads to 80% and syncs.
        libA.position(ch1, 7, 0, portable = PortableChapterProgress(0.80, 8, 0), recording = true, forceSync = true)
        libA.flush()
        engA.sync()

        // Device B reads to 20% later (offline / without pulling first), then syncs -> newer lower place replaces A's 80%.
        Thread.sleep(10)
        libB.position(ch1, 2, 0, portable = PortableChapterProgress(0.20, 3, 0), recording = true, forceSync = true)
        libB.flush()
        engB.sync()
        // On device B, its later 20% overwrote A's arrived 80% -> B keeps 80% as a quiet offer!
        val offerOnB = libB.keptPlace(ch1) as? PlaceOffer.Further
        assertNotNull("Device B should keep A's clearly further 80% offer", offerOnB)
        assertEquals(0.80, offerOnB!!.fraction, 1e-6)

        // Device A syncs and receives B's newer 20% -> A also keeps its own clearly further 80% locally!
        engA.sync()
        val offerOnA = libA.keptPlace(ch1) as? PlaceOffer.Further
        assertNotNull("Device A should keep its clearly further 80% offer", offerOnA)
        assertEquals(0.80, offerOnA!!.fraction, 1e-6)

        // Restart A: kept offer persists across restarts and appears when opening the chapter in ReaderModel!
        libA.close()
        opened -= libA
        val libA2 = LocalLibrary(dirA).also { opened += it }
        val modelA = desktopReaderModel(libA2, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        modelA.openSaved(libA2.book(key)!!)
        withTimeout(5_000) { modelA.state.first { it.view == View.BOOK && !it.busy } }
        modelA.read(libA2.book(key)!!.chapters.first())
        val openState = withTimeout(5_000) { modelA.state.first { it.view == View.READER && !it.busy } }
        val viewOffer = openState.placeOffer as? PlaceOfferView.Further
        assertNotNull("Quiet further offer should appear in ReaderState", viewOffer)
        assertEquals(80, viewOffer!!.percent)

        // Accepting the offer jumps to 80% and clears kept_places!
        val prevSeq = openState.restoreTarget?.seq ?: 0L
        modelA.acceptPlaceOffer()
        val jumped = withTimeout(5_000) { modelA.state.first { it.placeOffer == null && (it.restoreTarget?.seq ?: 0L) > prevSeq } }
        assertEquals(0.80, jumped.restoreTarget!!.place, 1e-6)
        withTimeout(5_000) { while (libA2.keptPlace(ch1) != null) kotlinx.coroutines.delay(10) }
        assertNull(libA2.keptPlace(ch1))

        // Dismissing an offer also clears it cleanly.
        libB.dismissKeptPlace(ch1)
        assertNull(libB.keptPlace(ch1))

        // Same-device step back: B goes to 90% (ahead of A's 80%) and syncs to A, then B steps back to 20% ->
        // A receives 90% then 20% from the SAME device -> NO offer!
        val dbA2 = DesktopSyncDatabase(libA2)
        val engA2 = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(dbA2, DesktopLibraryMirror(Random(++seed))), service.remote, random = Random(++seed))
        engA2.sync()
        Thread.sleep(10)
        libB.position(ch1, 8, 0, portable = PortableChapterProgress(0.90, 9, 0), recording = true, forceSync = true)
        libB.flush()
        engB.sync()
        engA2.sync()
        assertNull(libA2.keptPlace(ch1))
        Thread.sleep(10)
        libB.position(ch1, 1, 0, portable = PortableChapterProgress(0.20, 2, 0), recording = true, forceSync = true)
        libB.flush()
        engB.sync()
        engA2.sync()
        assertNull("Same-device step-back must not create an offer", libA2.keptPlace(ch1))
    }

    @Test fun finishedElsewhereOfferHandlesLastChapterAndClearsOnSignOut() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/fin")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Short", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val payload = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Text of ${ch.name}"))))
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), 4)) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val ch1 = ChapterKey(key, "/c/1")
        val ch2 = ChapterKey(key, "/c/2")
        val now = System.currentTimeMillis()
        // Only ch1 is finished elsewhere (ch2 is still unread), so ch1 offers Next chapter (isImmediateNext = true).
        lib.markChapters(listOf(ch1), read = true, now = now)
        lib.putKeptPlace(ch1, PlaceOffer.Finished(now))

        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        val st1 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        assertEquals(PlaceOfferView.Finished(hasNext = true, isImmediateNext = true), st1.placeOffer)
        assertNotEquals("Must not jump to end when finished elsewhere", TopOfPage.End, st1.restoreTarget?.top)

        // Accepting Finished on ch1 opens ch2 (the last chapter); when ch2 is also finished elsewhere it has hasNext = false.
        model.acceptPlaceOffer()
        withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/2" } }
        lib.markChapters(listOf(ch2), read = true, now = now)
        lib.putKeptPlace(ch2, PlaceOffer.Finished(now))
        model.read(chapters[1])
        val st2 = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/2" && it.placeOffer != null } }
        assertEquals(PlaceOfferView.Finished(hasNext = false, isImmediateNext = false), st2.placeOffer)

        // Sign-out clears kept_places locally.
        lib.putKeptPlace(ch1, PlaceOffer.Further(0.75, now))
        val db = DesktopSyncDatabase(lib)
        db.transaction { sql ->
            LibraryAccount(sql).claim("acct")
            LibraryAccount(sql).leave()
        }
        assertNull(lib.keptPlace(ch1))
        assertNull(lib.keptPlace(ch2))
    }

    private fun assertNotEquals(message: String, unexpected: Any?, actual: Any?) {
        assertFalse("$message: unexpected $unexpected", unexpected == actual)
    }

    @Test fun openChapterOnlineFetchesNewerPlaceAndDelaysContinueRecordingUntilSettled() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/open")
        val chapters = (1..3).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Online", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = (0..4).map { NovelPage(it, PageContent.Text("Line $it " + "a".repeat(100))) }
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val fetched = AtomicInteger()
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(true)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.syncHook = object : ReaderSyncHook {
            override val canFetch = true
            override val sinceFetch: Long? = null
            override suspend fun latest(): Boolean {
                fetched.incrementAndGet()
                // Simulate another device's newer 60% place arriving during open fetch.
                lib.position(ChapterKey(key, "/c/1"), 2, 0, portable = PortableChapterProgress(0.60, 3, 0), recording = true, forceSync = true)
                lib.flush()
                return true
            }
            override suspend fun openedElsewhere(key: NovelKey): Pair<String, Long>? =
                "/c/2" to (System.currentTimeMillis() + 5_000L)
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0], fromContinue = true)
        val openedState = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
        assertEquals(1, fetched.get())
        assertEquals(0.60, openedState.restoreTarget!!.place, 1e-6)
        assertEquals(PlaceOfferView.Opened, openedState.placeOffer)
        // Because Continue saw another device opened /c/2 more recently, history/resume was NOT overwritten yet!
        assertTrue("Continue must hold history recording while OtherChapter offer is pending", lib.openedHistory().isEmpty())
    }

    // ---- 3. Shared EPUB text walk (12 spec cases + SVG + non-raster + paths + unpack limits + in-place upgrade) ----

    @Test fun epubDocumentWalkMatchesAllTwelveSpecCasesSvgImageNonRasterPlaceholderAndPaths() {
        val cases = listOf(
            "<div>one<p>two</p>three</div>" to listOf("one", "two", "three"),
            "<blockquote>a<p>b</p></blockquote>" to listOf("a", "b"),
            "<ul><li>a<ul><li>b</li></ul>c</li></ul>" to listOf("a", "b", "c"),
            "<table><tr><td>a</td><td>b</td></tr></table>" to listOf("a b"),
            "<dl><dt>a</dt><dd>b</dd></dl>" to listOf("a", "b"),
            "<h2>CHAPTER 1</h2><h3>The start</h3><p>a</p>" to listOf("a"),
            "<h2>Chapter 1</h2><p>a</p>" to listOf("Chapter 1", "a"),
            "<p>a</p><h2>Chapter 1: The Start</h2>" to listOf("a", "Chapter 1: The Start"),
            "<h2>Chapter 1: The Start</h2>" to listOf("Chapter 1: The Start"),
            """<p>a<span hidden="">b</span></p><nav><a>c</a></nav>""" to listOf("a"),
            "<nav><ol><li>c</li></ol></nav>" to listOf("c"),
            "<p>a<br/>b<br/><br/>c</p>" to listOf("a\nb", "c"),
        )
        for ((index, pair) in cases.withIndex()) {
            val (body, expected) = pair
            val file = buildEpub("case-$index.epub") {
                entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
                entry("book.opf", """<package><manifest>
                    <item id="nav" href="nav.xhtml" properties="nav"/>
                    <item id="c" href="c.xhtml"/>
                </manifest><spine><itemref idref="c"/></spine></package>""")
                entry("nav.xhtml", """<html><body><nav epub:type="toc"><a href="c.xhtml">Chapter 1: The Start</a></nav></body></html>""")
                entry("c.xhtml", "<html><body>$body</body></html>")
            }
            val parsed = parseLocalBook(file)
            assertEquals("Spec case #${index + 1}: $body", expected,
                parsed.chapters.single().content.filterIsInstance<PageContent.Text>().map { it.text })
        }

        // SVG <image>, non-raster (.svg) placeholder, case-insensitive entry, `?x=1`, `%20` with literal `+`, leading `/` & `\`
        val rich = buildEpub("rich.epub") {
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>""")
            entry("OPS/book.opf", """<package><manifest>
                <item id="cover" href="TitlePage.xhtml"/>
                <item id="ch" href="ch%20+1.xhtml"/>
            </manifest><spine><itemref idref="cover"/><itemref idref="ch"/></spine></package>""")
            entry("OPS/titlepage.xhtml", """<html><body><svg><image xlink:href="/OPS/art/vector.svg?v=1"/></svg></body></html>""")
            entry("OPS/ch +1.xhtml", """<html><body><p>Hello</p><img src="art\vector.svg#frag"/></body></html>""")
            entry("OPS/art/vector.svg", """<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"/>""")
        }
        val parsedRich = parseLocalBook(rich)
        assertEquals(2, parsedRich.chapters.size)
        val coverImg = parsedRich.chapters[0].content.single() as PageContent.Image
        assertEquals(NON_RASTER_IMAGE_PLACEHOLDER, coverImg.url)
        val ch2Img = parsedRich.chapters[1].content.filterIsInstance<PageContent.Image>().single()
        assertEquals(NON_RASTER_IMAGE_PLACEHOLDER, ch2Img.url)
    }

    @Test fun epubUnpackCapsCatchOversizedBookAndLyingImageHeaderWhileSourceEpubKeepsList() {
        val fakeSvg = buildEpub("caps.epub") {
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", """<package><manifest><item id="c" href="c.xhtml"/></manifest><spine><itemref idref="c"/></spine></package>""")
            entry("c.xhtml", """<html><body><p>A</p><img src="big.svg"/><img src="big.svg"/></body></html>""")
            entry("big.svg", ByteArray(4096) { 'a'.code.toByte() })
        }
        // Image cap = 2048 -> rejected by actual bytes read!
        assertThrows(IllegalArgumentException::class.java) {
            parseLocalBook(fakeSvg, limits = EpubUnpackLimits(image = 2048L))
        }
        // Book cap = 6000 -> two references to a 4096-byte image exceed 6000 bytes!
        assertThrows(IllegalArgumentException::class.java) {
            parseLocalBook(fakeSvg, limits = EpubUnpackLimits(image = 8192L, book = 6000L))
        }
        // Source-delivered EPUB keeps legacy chapter-list rules (does not emit an SVG-only cover page as chapter 0).
        val sourceBytes = Files.readAllBytes(buildEpub("source.epub") {
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", """<package><manifest><item id="cov" href="cover.xhtml"/><item id="c1" href="c1.xhtml"/></manifest>
                <spine><itemref idref="cov"/><itemref idref="c1"/></spine></package>""")
            entry("cover.xhtml", """<html><body><svg><image xlink:href="pic.svg"/></svg></body></html>""")
            entry("c1.xhtml", """<html><body><p>Real chapter.</p></body></html>""")
            entry("pic.svg", """<svg/>""")
        })
        val (_, sourceChapters) = parseSourceEpub(sourceBytes, "/source/book", "Book")
        assertEquals(1, sourceChapters.size)
        assertEquals("Real chapter.", (sourceChapters.single().content.single() as PageContent.Text).text)
    }

    @Test fun rewrapEpubBooksUpdatesContentsInPlaceCarriesPlaceByLettersAndNeverWritesChapterProgress() {
        val file = buildEpub("upgrade.epub") {
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
            entry("book.opf", """<package><manifest>
                <item id="cov" href="cover.xhtml"/>
                <item id="c1" href="c1.xhtml"/>
                <item id="hid" href="hid.xhtml"/>
                <item id="c2" href="c2.xhtml"/>
            </manifest><spine>
                <itemref idref="cov"/><itemref idref="c1"/><itemref idref="hid"/><itemref idref="c2"/>
            </spine></package>""")
            entry("cover.xhtml", """<html><body><svg><image xlink:href="cover.svg"/></svg></body></html>""")
            entry("c1.xhtml", """<html><body><div>First block<p>Second block</p>Third block</div></body></html>""")
            entry("hid.xhtml", """<html><body><p hidden="">Hidden only</p></body></html>""")
            entry("c2.xhtml", """<html><body><p>Final chapter</p></body></html>""")
            entry("cover.svg", """<svg/>""")
        }
        val lib = newLibrary()
        val full = parseLocalBook(file)
        // Simulate older import: lacked SVG cover chapter, had hid.xhtml as a chapter, and stored c1 as 1 merged paragraph.
        val legacyChapters = listOf(
            ImportedChapter("Chapter 2", listOf(PageContent.Text("First block\nSecond block\nThird block")), "c1.xhtml"),
            ImportedChapter("Chapter 3", listOf(PageContent.Text("Hidden only")), "hid.xhtml"),
            ImportedChapter("Chapter 4", listOf(PageContent.Text("Final chapter")), "c2.xhtml"),
        )
        val oldBook = ImportedBook(full.novel, legacyChapters, full.format, full.sha256, full.original, emptyList())
        val saved = lib.importLocalBook(oldBook, 100L)
        val c1Key = ChapterKey(saved.key, "${saved.key.url}/c1.xhtml")
        val hidKey = ChapterKey(saved.key, "${saved.key.url}/hid.xhtml")
        // Seed checkpoint at offset 12 ("Second block") inside the old single paragraph, plus a read mark on hid.xhtml.
        val oldPages = lib.downloaded(c1Key)!!
        val oldProj = ReadingProjection.create(c1Key, oldPages, oldPages.mapIndexed(::ProjectedPage))
        val session = checkNotNull(lib.registerReadingSession(checkNotNull(lib.readObserved(c1Key).observation), checkNotNull(oldProj.document)) {})
        val oldAnchor = oldProj.capture(0)!!.let { a ->
            a.copy(position = (a.position as AnchorPosition.Block).copy(textOffset = 12, precision = io.grimoire.reading.anchor.AnchorPrecision.TEXT_OFFSET))
        }
        assertTrue(lib.commitReadingCheckpoint(CheckpointCommand(session, 1, oldAnchor)) {} is CheckpointCommit.Committed)
        lib.markChapters(listOf(hidKey), true, 200L)
        lib.extensionWrite { it.execute("DELETE FROM settings WHERE name='epub_text'") }

        assertEquals(1, lib.rewrapEpubBooks())
        // chapter_progress must NOT have been written by the upgrade!
        assertNull(lib.chapterProgress(c1Key))
        // New chapter list has cover.xhtml, c1.xhtml, c2.xhtml (hid.xhtml disappeared from list).
        val after = lib.book(saved.key)!!
        assertEquals(listOf("cover.xhtml", "c1.xhtml", "c2.xhtml").map { "${saved.key.url}/$it" }, after.chapters.map { it.url })
        // Disappeared hid.xhtml kept its read state row intact, and Continue skips it!
        assertTrue(hidKey.url in after.readChapters)
        // Checkpoint moved by letter count from single paragraph offset 12 -> block ordinal 1 ("Second block")!
        val movedPos = lib.readReadingCheckpoint(c1Key)!!.position as AnchorPosition.Block
        assertEquals(1, movedPos.ordinal)
    }

    // ---- 4. SyncMirror accountReset, Mark read -> Mark unread before sync, future-clock requests ----

    @Test fun accountResetClearsReadRequestsAndMarkReadThenUnreadBeforeSyncWins() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/req")
        val ch1 = ChapterKey(key, "/c/1")

        fun peer(): Triple<LocalLibrary, DesktopSyncDatabase, SyncEngine> {
            val lib = newLibrary()
            val db = DesktopSyncDatabase(lib)
            val mirror = DesktopLibraryMirror(Random(++seed))
            val engine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(db, mirror), service.remote, random = Random(++seed))
            runBlocking { db.transaction { mirror.install(it) } }
            lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), listOf(Chapter("/c/1", "Ch 1", 0L, 1f)))
            lib.favorite(key, true)
            return Triple(lib, db, engine)
        }

        val (libA, dbA, engA) = peer()
        val (libB, _, engB) = peer()
        engA.sync(); engB.sync()

        // Device B marks read first.
        libB.markChapters(listOf(ch1), read = true, now = System.currentTimeMillis())
        Thread.sleep(10)
        // Device A marks read then immediately marks unread BEFORE syncing ("Mark read" -> "Mark unread" edge case!).
        val t1 = System.currentTimeMillis()
        libA.markChapters(listOf(ch1), read = true, now = t1)
        libA.markChapters(listOf(ch1), read = false, now = t1 + 5)

        engB.sync()
        engA.sync()
        engB.sync()
        assertFalse("Device A's Mark unread after Mark read must beat B's earlier Mark read", ch1.url in libA.book(key)!!.readChapters)
        assertFalse(ch1.url in libB.book(key)!!.readChapters)

        // Future-clock sync_read_requests are forgotten automatically.
        val futureTime = System.currentTimeMillis() + 3_600_000L
        libA.extensionWrite { db ->
            db.execute("INSERT OR REPLACE INTO sync_read_requests VALUES(?,?,?,?,?)", key.sourceId, key.url, ch1.url, 1, futureTime)
        }
        engA.sync()
        // Account reset clears sync_read_requests cleanly.
        libA.extensionWrite { db ->
            db.execute("INSERT OR REPLACE INTO sync_read_requests VALUES(?,?,?,?,?)", key.sourceId, key.url, ch1.url, 1, System.currentTimeMillis())
        }
        SqlSyncStore(dbA).seedInChunks { sql, sync, _ ->
            DesktopLibraryMirror(Random(++seed)).accountReset(sql, sync)
            false
        }
        val remaining = libA.extensionRead { db -> db.query("SELECT COUNT(*) FROM sync_read_requests") { it.getLong(1) }.single() }
        assertEquals(0L, remaining)
    }

    // ---- 5. Incognito & backup privacy hardening ----

    @Test fun incognitoBackupTagsPrivateMarkAndPrivatePlaceAndRestoresRegardlessOfToggle() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/incog")

        fun peer(): Pair<LocalLibrary, SyncEngine> {
            val lib = newLibrary()
            val db = DesktopSyncDatabase(lib)
            val mirror = DesktopLibraryMirror(Random(++seed))
            val engine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(db, mirror), service.remote, random = Random(++seed))
            runBlocking { db.transaction { mirror.install(it) } }
            val chapters = (1..4).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
            lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
            for (ch in chapters) {
                val payload = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Body of ${ch.name}"))))
                lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), 4)) {}
            }
            lib.favorite(key, true)
            lib.setHistoryRecording(true)
            runBlocking { engine.sync() }
            service.pushed.clear()
            return lib to engine
        }

        val (libA, _) = peer()
        val modelA = desktopReaderModel(libA, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        // Ch 1: public read; Ch 2: finished in Incognito (privateMark = 2); Ch 3: partial place in Incognito (privatePlace = true);
        // Ch 4: public partial place (privatePlace = false).
        libA.markChapters(listOf(ChapterKey(key, "/c/1")), true, 1000L)
        modelA.setHistoryRecording(false)
        modelA.openSaved(libA.book(key)!!)
        withTimeout(5_000) { modelA.state.first { it.view == View.BOOK && !it.busy } }
        modelA.read(libA.book(key)!!.chapters[1])
        withTimeout(5_000) { modelA.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/2" } }
        modelA.markCurrentChapterRead()
        withTimeout(5_000) { modelA.state.first { "/c/2" in it.book!!.readChapters } }
        libA.position(ChapterKey(key, "/c/3"), 0, 0, portable = PortableChapterProgress(0.65, 1, 0), recording = false, forceSync = true)
        libA.flush()
        libA.position(ChapterKey(key, "/c/4"), 0, 0, portable = PortableChapterProgress(0.45, 1, 0), recording = true, forceSync = true)
        libA.flush()

        val snapshot = libA.backupSnapshot()
        val backupFile = temp.newFolder().toPath().resolve("incog-backup.json.gz")
        writeBackup(backupFile, snapshot.books, snapshot.categories, emptyList(), "1.0", 2000L, snapshot.readerSettings)

        // Verify JSON tags directly!
        val json = JSONObject(GZIPInputStream(Files.newInputStream(backupFile)).use { it.readBytes().toString(Charsets.UTF_8) })
        val chJson = json.getJSONArray("novels").getJSONObject(0).getJSONArray("chapters")
        val byUrl = (0 until chJson.length()).map { chJson.getJSONObject(it) }.associateBy { it.getString("url") }
        assertEquals(0, byUrl.getValue("/c/1").optInt("privateMark", 0))
        assertEquals(2, byUrl.getValue("/c/2").optInt("privateMark", 0))
        assertTrue(byUrl.getValue("/c/2").getBoolean("read"))
        assertTrue(byUrl.getValue("/c/3").optBoolean("privatePlace", false))
        assertFalse(byUrl.getValue("/c/4").optBoolean("privatePlace", false))

        // Restore onto device B with Incognito OFF: privateMark & privatePlace MUST stay private and NEVER sync!
        val (libB, engB) = peer()
        libB.setHistoryRecording(true)
        libB.restoreBackup(readBackup(backupFile), 3000L)
        engB.sync()
        val pushedChapters = service.pushed.filterIsInstance<SyncEdit.PutChapterState>()
        assertTrue("Public /c/1 read must sync", pushedChapters.any { it.chapterUrl == "/c/1" && it.read?.read == true })
        assertTrue("Public /c/4 place must sync", pushedChapters.any { it.chapterUrl == "/c/4" && it.progress?.fraction == 0.45 })
        assertTrue("Incognito /c/2 must NEVER leak to sync", pushedChapters.none { it.chapterUrl == "/c/2" })
        assertTrue("Incognito /c/3 place must NEVER leak to sync", pushedChapters.none { it.chapterUrl == "/c/3" })
        assertEquals(setOf("/c/1", "/c/2"), libB.book(key)!!.readChapters)
        assertEquals(setOf("/c/2"), libB.book(key)!!.incognitoRead)
        assertTrue(libB.book(key)!!.portableProgress.getValue("/c/3").privatePlace)
        assertNull(libB.chapterProgress(ChapterKey(key, "/c/3")))

        // Restore onto device C with Incognito ON (fresh cloud account): public data in backup still restores as public!
        val serviceC = FakeSyncService()
        val libC = newLibrary()
        val dbC = DesktopSyncDatabase(libC)
        val mirrorC = DesktopLibraryMirror(Random(++seed))
        val engC = SyncEngine("ownerC", syncDevice("1.0"), SqlSyncStore(dbC, mirrorC), serviceC.remote, random = Random(++seed))
        dbC.transaction { mirrorC.install(it) }
        val chaptersC = (1..4).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        libC.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chaptersC)
        libC.favorite(key, true)
        engC.sync()
        serviceC.pushed.clear()
        libC.setHistoryRecording(false)
        libC.restoreBackup(readBackup(backupFile), 3000L)
        engC.sync()
        val pushedC = serviceC.pushed.filterIsInstance<SyncEdit.PutChapterState>()
        assertTrue(pushedC.any { it.chapterUrl == "/c/1" && it.read?.read == true })
        assertTrue(pushedC.any { it.chapterUrl == "/c/4" && it.progress?.fraction == 0.45 })
        assertTrue(pushedC.none { it.chapterUrl == "/c/2" || it.chapterUrl == "/c/3" })
    }

    @Test fun incognitoFirstReadAtNeverLeaksWhenAlreadyReadOrMarkedUnreadOutsideIncognito() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/firstread")
        val lib = newLibrary()
        val db = DesktopSyncDatabase(lib)
        val mirror = DesktopLibraryMirror(Random(++seed))
        val eng = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(db, mirror), service.remote, random = Random(++seed))
        db.transaction { mirror.install(it) }
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val payload = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Body"))))
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), 1)) {}
        }
        lib.favorite(key, true)
        // Seed ch1 as already READ with firstReadAt = null (e.g. older backup/sync).
        val ch1 = ChapterKey(key, "/c/1")
        lib.extensionWrite { conn ->
            val rec = ReadingStateRecord(UUID.randomUUID().toString(), 0, ReadingCompletionState(ch1, ReadStatus.READ, null))
            conn.execute("INSERT OR REPLACE INTO reading_states VALUES(?,?,?,?)", key.sourceId, key.url, ch1.url, encodeReadingStateRecord(rec))
        }
        eng.sync()
        service.pushed.clear()

        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        // Turn Incognito ON, finish ch1 (already read without firstReadAt) and finish ch2 (unread).
        model.setHistoryRecording(false)
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        model.markCurrentChapterRead()
        model.read(chapters[1])
        withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/2" } }
        model.markCurrentChapterRead()
        withTimeout(5_000) { model.state.first { "/c/2" in it.book!!.readChapters } }

        // Turn Incognito OFF and mark ch2 UNREAD outside Incognito -> inspect ALL pushed edits!
        model.setHistoryRecording(true)
        lib.markChapters(listOf(ChapterKey(key, "/c/2")), read = false, now = System.currentTimeMillis())
        eng.sync()
        val leakedFirstRead = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().filter { it.firstReadAt != null }
        assertEquals("Incognito firstReadAt must NEVER reach sync", emptyList<SyncEdit.PutChapterState>(), leakedFirstRead)
        assertNull(lib.book(key)!!.firstReadAt["/c/1"])
        assertNull(lib.book(key)!!.firstReadAt["/c/2"])
    }

    @Test fun switchingIncognitoOnImmediatelyClearsOfferAndBlocksSubsequentWrites() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/switch")
        val ch1 = ChapterKey(key, "/c/1")
        lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), listOf(Chapter("/c/1", "Ch 1", 0L, 1f)))
        val payload = encodeChapterContent((0..4).map { NovelPage(it, PageContent.Text("Paragraph $it")) })
        lib.commit(checkNotNull(lib.claim(ch1) {}), PreparedDownload(payload, downloadDigest(payload), 10)) {}
        lib.favorite(key, true)
        lib.setHistoryRecording(true)
        lib.putKeptPlace(ch1, PlaceOffer.Further(0.80, System.currentTimeMillis()))

        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(lib.book(key)!!.chapters.first())
        val before = withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy } }
        assertNotNull(before.placeOffer)

        // Flip Incognito ON and immediately record a position (even with stale recording=true from window!).
        model.setHistoryRecording(false)
        assertNull("Offer must clear immediately when switching Incognito ON", model.state.value.placeOffer)
        model.position(ch1, 2, 0, before.projection!!, progress = 0.5, recording = true, final = true)
        model.flushPosition()
        assertNull("Position after switching Incognito ON must not write chapter_progress", lib.chapterProgress(ch1))
    }

    // ---- 6. SyncNudgeClient 429 NudgeRefusedException + deviceId on ws-ticket ----

    @Test fun nudgeConnectorThrowsRefusedOn429AndSendsDeviceIdOnWsTicket() = runBlocking {
        val server = MockWebServer()
        server.start()
        val connector = OkHttpNudgeConnector()
        try {
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
            val url = server.url("/socket").toString().replace("http://", "ws://")
            assertThrows(NudgeRefusedException::class.java) {
                runBlocking { connector.connect(url) }
            }

            // Verify HttpCellRemote.wsTicket sends deviceId in JSON body.
            server.enqueue(MockResponse().setBody("""{"wsUrl":"$url","ticket":"t1","expiresAt":"2026-12-30T00:00:00Z"}"""))
            val session = object : SyncSession {
                override val accountId = "acct"
                override val endpoint = server.url("/").toString().removeSuffix("/")
                override suspend fun idToken(forceRefresh: Boolean) = "tok"
            }
            CloudConnection(session, online = { true }).use { conn ->
                io.grimoire.reading.sync.HttpCellRemote(conn.session, conn).wsTicket("dev_abc_123")
            }
            server.takeRequest() // consume 429 socket request
            val ticketReq = server.takeRequest()
            assertEquals("/v1/ws-ticket", ticketReq.requestUrl!!.encodedPath)
            assertEquals("dev_abc_123", JSONObject(ticketReq.body.readUtf8()).getString("deviceId"))
        } finally {
            connector.close()
            server.shutdown()
        }
    }

    // ---- 7. KEPT_LOCAL -> Upload to Book Locker ----

    @Test fun keptLocalImportedBookOffersReuploadAndUploadsOnNextSync() = runBlocking {
        val service = FakeSyncService()
        val locker = BookLockerTest.FakeLocker(service).apply { enabled = true }
        val lib = newLibrary()
        val db = DesktopSyncDatabase(lib)
        val mirror = DesktopLibraryMirror(Random(++seed))
        val engine = SyncEngine("acct", syncDevice("1.0"), SqlSyncStore(db, mirror), service.remote, random = Random(++seed))
        val session = object : SyncSession {
            override val accountId = "acct"
            override val endpoint = "https://sync.test"
            override suspend fun idToken(forceRefresh: Boolean) = "tok"
        }
        val books = DesktopBookLocker(
            db, lib,
            lockers = object : BookLockers {
                override suspend fun <T> use(session: SyncSession, block: suspend (BookLockerRemote) -> T): T = block(locker)
            },
            session = { session },
        )
        db.transaction { LibraryAccount(it).claim("acct"); mirror.install(it) }

        val txt = temp.newFolder().toPath().resolve("Kept.txt")
        Files.writeString(txt, "Chapter 1\n\nA short story.")
        val saved = lib.importLocalBook(parseLocalBook(txt), 100L)
        syncWithBookFiles(engine, "acct", books, locker)
        assertTrue(books.views("acct").getValue(saved.key.url).inCloud)

        // Delete from cloud -> enters KEPT_LOCAL state while local file stays on disk.
        assertTrue(books.deleteFromCloud(saved.key.url))
        val kept = books.views("acct").getValue(saved.key.url)
        assertTrue(kept.local)
        assertFalse(kept.inCloud)
        assertTrue(kept.keptLocal)

        // User chooses "Upload to Book Locker" -> uploadAgain clears KEPT_LOCAL and next sync uploads it!
        books.uploadAgain(saved.key.url)
        syncWithBookFiles(engine, "acct", books, locker)
        val after = books.views("acct").getValue(saved.key.url)
        assertTrue(after.inCloud)
        assertFalse(after.keptLocal)
    }

    // ---- 8. Review hardening regressions ----

    @Test fun percentDecodePathPreservesSupplementaryUnicodeCharactersAlongsidePercentEscapes() {
        assertEquals("𠮷 a.xhtml", DesktopEpubZip.percentDecodePath("𠮷%20a.xhtml"))
        assertEquals("c++ 1/📖 ch.xhtml", DesktopEpubZip.percentDecodePath("c++%201/%F0%9F%93%96%20ch.xhtml"))
    }

    @Test fun backupPrivateMarkLevelOnePreservesPublicFirstReadAtAcrossRestoreAndReexport() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/pm1")
        val chapters = listOf(Chapter("/c/1", "Chapter 1", 0L, 1f))
        val priorFirstRead = 1_700_000_123_000L

        // Device A: chapter 1 was previously read publicly (giving priorFirstRead), marked unread, then finished in Incognito -> privateMark = 1.
        val libA = newLibrary()
        libA.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
        val payload = encodeChapterContent(listOf(NovelPage(0, PageContent.Text("Body text"))))
        libA.commit(checkNotNull(libA.claim(ChapterKey(key, "/c/1")) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(listOf(NovelPage(0, PageContent.Text("Body text")))))) {}
        libA.favorite(key, true)
        libA.setHistoryRecording(true)
        libA.markChapters(listOf(ChapterKey(key, "/c/1")), read = true, now = priorFirstRead)
        libA.markChapters(listOf(ChapterKey(key, "/c/1")), read = false, now = priorFirstRead + 10)
        val modelA = desktopReaderModel(libA, "1.0", AtomicBoolean(false)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        modelA.setHistoryRecording(false)
        modelA.openSaved(libA.book(key)!!)
        withTimeout(5_000) { modelA.state.first { it.view == View.BOOK && !it.busy } }
        modelA.read(chapters[0])
        withTimeout(5_000) { modelA.state.first { it.view == View.READER && !it.busy } }
        modelA.markCurrentChapterRead()
        withTimeout(5_000) { modelA.state.first { "/c/1" in it.book!!.readChapters } }

        val snapA = libA.backupSnapshot()
        val backup1 = temp.newFolder().toPath().resolve("pm1.json.gz")
        writeBackup(backup1, snapA.books, snapA.categories, emptyList(), "1.0", priorFirstRead + 100)
        val json1 = JSONObject(GZIPInputStream(Files.newInputStream(backup1)).use { it.readBytes().toString(Charsets.UTF_8) })
        val ch1Json = json1.getJSONArray("novels").getJSONObject(0).getJSONArray("chapters").getJSONObject(0)
        assertEquals(1, ch1Json.getInt("privateMark"))
        assertEquals(priorFirstRead, ch1Json.getLong("firstReadAt"))

        // Restore onto fresh Device B: incognito mark keeps privateMark = 1, sync receives public firstReadAt WITHOUT read = true!
        val libB = newLibrary()
        val dbB = DesktopSyncDatabase(libB)
        val mirrorB = DesktopLibraryMirror(Random(++seed))
        val engB = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(dbB, mirrorB), service.remote, random = Random(++seed))
        dbB.transaction { mirrorB.install(it) }
        libB.setHistoryRecording(true)
        libB.restoreBackup(readBackup(backup1), priorFirstRead + 200)
        engB.sync()
        val pushed = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().filter { it.chapterUrl == "/c/1" }
        assertTrue("Public firstReadAt from privateMark=1 must sync", pushed.any { it.firstReadAt == priorFirstRead })
        assertTrue("Private read mark must NOT leak to sync", pushed.none { it.read?.read == true })

        // Re-exporting from Device B preserves privateMark = 1 (not degraded to 2).
        val snapB = libB.backupSnapshot()
        val backup2 = temp.newFolder().toPath().resolve("pm1-reexport.json.gz")
        writeBackup(backup2, snapB.books, snapB.categories, emptyList(), "1.0", priorFirstRead + 300)
        val json2 = JSONObject(GZIPInputStream(Files.newInputStream(backup2)).use { it.readBytes().toString(Charsets.UTF_8) })
        val ch1Json2 = json2.getJSONArray("novels").getJSONObject(0).getJSONArray("chapters").getJSONObject(0)
        assertEquals(1, ch1Json2.getInt("privateMark"))
        assertEquals(priorFirstRead, ch1Json2.getLong("firstReadAt"))
    }

    @Test fun localMarkReadDuringSlowOpenFetchDoesNotShowFinishedOnAnotherDeviceOffer() = runBlocking {
        val lib = newLibrary()
        val key = NovelKey(LibraryRows.SOURCE, "/n/slowfetch")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }
        lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
        for (ch in chapters) {
            val pages = listOf(NovelPage(0, PageContent.Text("Short chapter ${ch.name}")))
            val payload = encodeChapterContent(pages)
            lib.commit(checkNotNull(lib.claim(ChapterKey(key, ch.url)) {}), PreparedDownload(payload, downloadDigest(payload), chapterWordCount(pages))) {}
        }
        lib.favorite(key, true)
        lib.setHistoryRecording(true)

        val finishFetch = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val model = desktopReaderModel(lib, "1.0", AtomicBoolean(true)).also {
            opened += AutoCloseable { runBlocking { it.close() } }
        }
        model.syncHook = object : ReaderSyncHook {
            override val canFetch = true
            override val sinceFetch: Long? = null
            override suspend fun latest(): Boolean = finishFetch.await()
        }
        model.openSaved(lib.book(key)!!)
        withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
        model.read(chapters[0])
        // Open cap (~1.5s) expires and chapter opens while fetch is still in flight.
        withTimeout(5_000) { model.state.first { it.view == View.READER && !it.busy && it.chapter?.url == "/c/1" } }
        // Reader finishes the short chapter locally before the slow fetch completes!
        model.markCurrentChapterRead()
        withTimeout(5_000) { model.state.first { "/c/1" in it.book!!.readChapters } }
        // Slow fetch now completes with nothing new from remote.
        finishFetch.complete(true)
        kotlinx.coroutines.delay(150)
        assertNull("Local finish must not show 'finished on another device'", model.state.value.placeOffer)
        assertNull(lib.keptPlace(ChapterKey(key, "/c/1")))
    }

    @Test fun restoringOlderPublicBackupOverFurtherLocalIncognitoPlaceNeverLeaksIncognitoFraction() = runBlocking {
        val service = FakeSyncService()
        val key = NovelKey(LibraryRows.SOURCE, "/n/incog-merge")
        val chapters = (1..2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) }

        // Build a backup with an older public 0.20 place on /c/1 (also the resumeChapterUrl) and 0.25 on /c/2.
        val srcLib = newLibrary()
        srcLib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
        srcLib.favorite(key, true)
        srcLib.setHistoryRecording(true)
        srcLib.position(ChapterKey(key, "/c/1"), 1, 0, portable = PortableChapterProgress(0.20, 2, 0), recording = true, forceSync = true)
        srcLib.flush()
        srcLib.position(ChapterKey(key, "/c/2"), 1, 0, portable = PortableChapterProgress(0.25, 2, 0), recording = true, forceSync = true)
        srcLib.flush()
        srcLib.updateBookMetadata(key) { it.copy(resumeChapterUrl = "/c/1", lastReadAt = 2000L) }
        val backupFile = temp.newFolder().toPath().resolve("older-public.json.gz")
        val snap = srcLib.backupSnapshot()
        writeBackup(backupFile, snap.books, snap.categories, emptyList(), "1.0", 2500L)

        // Target device has local Incognito 0.90 on /c/1 and 0.85 on /c/2 (never synced).
        val lib = newLibrary()
        val db = DesktopSyncDatabase(lib)
        val mirror = DesktopLibraryMirror(Random(++seed))
        val eng = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(db, mirror), service.remote, random = Random(++seed))
        db.transaction { mirror.install(it) }
        lib.remember(key, Novel(key.url, "Story", Language.EN, initialized = true), chapters)
        lib.favorite(key, true)
        lib.setHistoryRecording(false)
        lib.position(ChapterKey(key, "/c/1"), 8, 0, portable = PortableChapterProgress(0.90, 9, 0), recording = false, forceSync = true)
        lib.flush()
        lib.position(ChapterKey(key, "/c/2"), 7, 0, portable = PortableChapterProgress(0.85, 8, 0), recording = false, forceSync = true)
        lib.flush()
        lib.setHistoryRecording(true)
        eng.sync()
        service.pushed.clear()

        // Restore the older public backup on top of the further local Incognito places.
        lib.restoreBackup(readBackup(backupFile), 3000L)
        val after = lib.book(key)!!
        // Locally the further 0.90 / 0.85 stay private so they are never promoted to public!
        assertEquals(0.90, after.portableProgress.getValue("/c/1").fraction, 1e-6)
        assertTrue(after.portableProgress.getValue("/c/1").privatePlace)
        assertEquals(0.85, after.portableProgress.getValue("/c/2").fraction, 1e-6)
        assertTrue(after.portableProgress.getValue("/c/2").privatePlace)
        // chapter_progress (and sync) receive ONLY the public backup fractions (0.20 / 0.25), NEVER 0.90 / 0.85!
        assertEquals(0.20, lib.chapterProgress(ChapterKey(key, "/c/1"))!!, 1e-6)
        assertEquals(0.25, lib.chapterProgress(ChapterKey(key, "/c/2"))!!, 1e-6)
        eng.sync()
        val pushedProgress = service.pushed.filterIsInstance<SyncEdit.PutChapterState>().mapNotNull { it.progress?.fraction }
        assertTrue("Incognito 0.90/0.85 must NEVER sync: $pushedProgress", pushedProgress.all { it <= 0.25 + 1e-6 })
    }
}
