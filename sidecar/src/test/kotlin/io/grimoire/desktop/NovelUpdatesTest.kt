package io.grimoire.desktop

import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class NovelUpdatesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResource("/novelupdates/$name")) { "missing fixture $name" }.readText()

    private val seriesUrl = "https://www.novelupdates.com/series/the-death-mage-that-doesnt-want-a-fourth-time/"
    private val key = NovelKey(sourceIdFor("io.grimoire.extension.en.example"), "https://example.com/novel/7")

    /** Answers NovelUpdates addresses from [pages]; anything else fails like a missing page. */
    private class FakeSite(val pages: MutableMap<String, String> = mutableMapOf()) {
        val requested = CopyOnWriteArrayList<String>()
        var failure: Exception? = null
        fun fetch(url: String): String {
            requested += url
            failure?.let { throw it }
            return pages[url] ?: "<html><body></body></html>"
        }
    }

    private fun service(lib: LocalLibrary, site: FakeSite, online: AtomicBoolean = AtomicBoolean(true), clock: () -> Long = { 5_000L }) =
        NovelUpdatesService(lib, NovelUpdatesClient(site::fetch, minIntervalMs = 0), online::get,
            pkgOf = { if (it == key.sourceId) "io.grimoire.extension.en.example" else null }, clock = clock)

    private fun NovelUpdatesService.await(predicate: (NovelUpdatesState) -> Boolean): NovelUpdatesState =
        runBlocking { withTimeout(5_000) { state.first(predicate) } }

    // ---- Parsing ----

    @Test
    fun searchPageListsSeriesCardsOnly() {
        val results = NovelUpdatesParser.parseSearch(Jsoup.parse(fixture("search.html"), NovelUpdatesUrls.BASE_URL))
        assertEquals(2, results.size)
        val first = results[0]
        assertEquals("The Death Mage that doesn't want a fourth time", first.title)
        assertEquals("the-death-mage-that-doesnt-want-a-fourth-time", first.slug)
        assertEquals(seriesUrl, first.url)
        assertEquals("https://cdn.novelupdates.com/imgmid/series_8456.jpg", first.coverUrl)
        assertEquals(4.1f, first.rating!!, 0.001f)
        assertEquals("JP", first.language)
        assertTrue(first.stats!!.contains("412 Chapters"))
        assertEquals("death-march-kara-hajimaru-isekai-kyousoukyoku", results[1].slug)
    }

    @Test
    fun mobileSearchLayoutIsReadToo() {
        val html = """<div class="search_main_box_nu mb"><div class="search_title mb"><span id="sid61957"></span>
            <a href="https://www.novelupdates.com/series/circle-of-inevitability/">Circle of Inevitability</a></div>
            <div class="search_img_nu mb"><img src="https://cdn.test/c.jpg"></div></div>"""
        val results = NovelUpdatesParser.parseSearch(Jsoup.parse(html, NovelUpdatesUrls.BASE_URL))
        assertEquals(listOf("circle-of-inevitability"), results.map { it.slug })
        assertEquals("https://cdn.test/c.jpg", results[0].coverUrl)
        assertTrue(NovelUpdatesParser.parseSearch(Jsoup.parse("<p>nothing</p>")).isEmpty())
    }

    @Test
    fun seriesPageReadsEveryField() {
        val s = NovelUpdatesParser.parseSeries(Jsoup.parse(fixture("series.html"), seriesUrl), seriesUrl)
        assertEquals("the-death-mage-that-doesnt-want-a-fourth-time", s.slug)
        assertEquals("The Death Mage that doesn't want a fourth time", s.title)
        assertEquals("Web Novel (JP)", s.type)
        assertEquals("Japanese", s.language)
        assertEquals(listOf("Densuke"), s.authors)
        assertEquals(listOf("Ban!"), s.artists)
        assertEquals(listOf("Yondome wa Iya na Shi Zokusei Majutsushi", "四度目は嫌な死属性魔術師", "The Death Mage"), s.associatedNames)
        assertTrue(s.description!!.startsWith("Amamiya Hiroto was reincarnated"))
        assertEquals(listOf("Action", "Adventure", "Fantasy"), s.genres)
        assertEquals(listOf("Reincarnation", "Undead", "Necromancer"), s.tags)
        assertEquals("412 WN Chapters (Ongoing)\n14 LN Volumes (Ongoing)", s.status)
        assertEquals("2015", s.year)
        assertEquals(listOf("Syosetu"), s.originalPublishers)
        assertEquals(listOf("J-Novel Club"), s.englishPublishers)
        assertEquals("Every 18.2 Day(s)", s.releaseFrequency)
        assertEquals(true, s.licensed)
        assertEquals(false, s.completelyTranslated)
        assertEquals(30657, s.readingListCount)
        assertEquals(4.1f, s.rating!!, 0.001f)
        assertEquals(2345, s.ratingVotes)
        assertEquals("https://cdn.novelupdates.com/images/2016/04/death-mage.jpg", s.coverUrl)
        assertEquals(listOf("Deep Sea Embers"), s.recommendations.map { it.title })
        assertEquals("https://cdn.novelupdates.com/imgmid/series_56760.jpg", s.recommendations[0].coverUrl)
        assertEquals(351, s.reviewCount)
        assertEquals(2, s.releases.size)
        assertEquals(NuRelease("04/29/26", "Fenrir Realm", "https://www.novelupdates.com/group/fenrir-realm/", "c394"), s.releases[0])
        assertEquals("https://www.novelupdates.com/group/j-novel-club/", s.releases[1].groupUrl)
        assertEquals("v14c3", s.releases[1].chapter)
    }

    @Test
    fun seriesPageFallsBackToOpenGraphAndReadsReviews() {
        val html = """<html><head><meta property="og:title" content="OG Title" />
            <meta property="og:description" content="Fallback description." /></head><body>
            <div class="seriestitlenu"></div>
            <div class="w-comments-item" id="comment-115813">
              <div class="rev_left"><img alt='Donce' src='https://av.test/donce.jpg' class='avatar'></div>
              <div class="w-comments-item-meta-new"><table><tbody><tr>
                <td valign="top"><a href="https://www.novelupdates.com/user/207649/Donce/">Donce</a>
                  <i class="fa fa-star"></i><i class="fa fa-star"></i><i class="fa fa-star"></i><i class="fa fa-star-o"></i><i class="fa fa-star-o"></i></td>
                <td style="text-align: right;" valign="top"><div style="text-align: right;">Sep 01, 2019</div>
                  <div>Status: <span id="stat115813">c200</span></div></td></tr></tbody></table></div>
              <div class="w-comments-item-text">First.<span class="dots">... </span><span class="morelink">more&gt;&gt;</span>
                <span style="display:none"> Hidden.</span></div>
            </div>
            <div class="rev_b1"><span class="liked_115813">50</span>
              <a class="permrev" href="//www.novelupdates.com/fdrev/?comid=115813&sid=8456">Permalink</a></div>
            </body></html>"""
        val s = NovelUpdatesParser.parseSeries(Jsoup.parse(html, NovelUpdatesUrls.BASE_URL), "https://www.novelupdates.com/series/x/")
        assertEquals("OG Title", s.title)
        assertEquals("Fallback description.", s.description)
        assertEquals("8456", s.sid)
        val review = s.reviews.single()
        assertEquals(3, review.rating)
        assertEquals("c200", review.progress)
        assertEquals(50, review.likes)
        assertTrue(review.body.contains("Hidden."))
        assertFalse(review.body.contains("more>>"))
        assertEquals("https://www.novelupdates.com/fdrev/?comid=115813&sid=8456", review.permalink)
    }

    @Test
    fun onlyNovelUpdatesSeriesAddressesAreFetched() {
        assertEquals("https://www.novelupdates.com/series/lord-of-mysteries/", NovelUpdatesUrls.seriesUrl("lord-of-mysteries"))
        assertEquals("lord-of-mysteries", NovelUpdatesUrls.slugFromUrl("/series/lord-of-mysteries/"))
        assertTrue(NovelUpdatesUrls.isSeriesUrl("https://novelupdates.com/series/a-b/"))
        for (bad in listOf("https://evil.example/series/x/", "http://www.novelupdates.com/series/x/",
                "https://www.novelupdates.com.evil.example/series/x/", "https://www.novelupdates.com/group/x/", "../etc", "a/b c")) {
            assertThrows(bad, IllegalArgumentException::class.java) { NovelUpdatesUrls.seriesUrl(bad) }
        }
    }

    @Test
    fun searchVariantsAndMatchingFollowAndroid() {
        val v = nuSearchVariants("The Undetectable Strongest Job: Rule Breaker (LN)")
        assertEquals("The Undetectable Strongest Job: Rule Breaker (LN)", v.first())
        assertTrue(v.contains("The Undetectable Strongest Job"))
        assertTrue(v.contains("Undetectable Strongest Job"))
        assertTrue(v.size <= 7 && v.size == v.distinct().size)
        assertTrue(nuSearchVariants("  ").isEmpty())
        assertEquals("that time i got reincarnated as slime", NuMatching.normalize("That Time I Got Reincarnated as a Slime (WN)"))
        assertEquals(1.0, NuMatching.similarity("x", "x"), 0.0)
        assertTrue(NuMatching.similarity(NuMatching.normalize("Lord of the Mysteries"), NuMatching.normalize("Lord of Mysteries")) >= 0.85)
        assertTrue(NuMatching.similarity(NuMatching.normalize("Lord of the Mysteries"), NuMatching.normalize("Release That Witch")) < 0.45)
    }

    // ---- Client ----

    @Test
    fun clientTriesSimplerQueriesAndSpacesRequests() = runBlocking {
        val site = FakeSite()
        site.pages[NovelUpdatesUrls.searchUrl("Death Mage")] = fixture("search.html")
        var now = 0L
        val client = NovelUpdatesClient(site::fetch, minIntervalMs = 0, clock = { now++ })
        val results = client.search("Death Mage (WN)")
        assertEquals(2, results.size)
        assertEquals(listOf(NovelUpdatesUrls.searchUrl("Death Mage (WN)"), NovelUpdatesUrls.searchUrl("Death Mage")), site.requested)
        assertThrows(IOException::class.java) { runBlocking { client.series("missing") } }
        Unit
    }

    @Test
    fun requestsWaitForTheRestOfTheIntervalAfterThePreviousOne() = runTest {
        val fetchedAt = CopyOnWriteArrayList<Long>()
        val client = NovelUpdatesClient({ fetchedAt += testScheduler.currentTime; "<html></html>" },
            minIntervalMs = 1_200, clock = { testScheduler.currentTime })
        client.search("first title")
        delay(500)
        client.search("second title")
        delay(5_000)
        client.search("third title")
        // The first request goes at once, the second waits the remaining 700 ms, the third needs no wait.
        assertEquals(listOf(0L, 1_200L, 6_200L), fetchedAt)
    }

    @Test
    fun failuresAreToldInPlainWords() {
        assertEquals("NovelUpdates is refusing requests right now. Try again later.", novelUpdatesFailureMessage(NovelUpdatesHttpException(403)))
        assertEquals("NovelUpdates could not be loaded (error 418).", novelUpdatesFailureMessage(NovelUpdatesHttpException(418)))
        assertEquals("Could not reach NovelUpdates. Check your connection.",
            novelUpdatesFailureMessage(IOException("wrapped", java.net.UnknownHostException("www.novelupdates.com"))))
        assertEquals("NovelUpdates did not respond in time. Try again.", novelUpdatesFailureMessage(java.net.SocketTimeoutException("Read timed out")))
        assertEquals("NovelUpdates did not respond in time. Try again.", novelUpdatesFailureMessage(java.io.InterruptedIOException("timeout")))
        assertEquals("Go online to use NovelUpdates", novelUpdatesFailureMessage(IOException("Offline mode is enabled")))
        assertEquals("NovelUpdates could not be loaded. Try again.", novelUpdatesFailureMessage(IllegalStateException("JSONObject[x] not found")))
        val check = BrowserCheckRequired("https://www.novelupdates.com/series/x/")
        assertEquals(check.message, novelUpdatesFailureMessage(check))
    }

    @Test
    fun httpClientReportsRefusedPages() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("<html>ok</html>"))
            val fetch = NovelUpdatesClient.httpFetcher { OkHttpClient() }
            val refused = assertThrows(IOException::class.java) { fetch(server.url("/").toString()) }
            assertEquals(503, (refused as NovelUpdatesHttpException).code)
            assertEquals("<html>ok</html>", fetch(server.url("/").toString()))
        } finally {
            server.shutdown()
        }
    }

    // ---- Service ----

    @Test
    fun searchAndSeriesPagesLandInState() {
        val site = FakeSite()
        site.pages[NovelUpdatesUrls.searchUrl("Death Mage")] = fixture("search.html")
        site.pages[seriesUrl] = fixture("series.html")
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            val nu = service(lib, site)
            nu.search("  Death Mage ")
            val searched = nu.await { it.search.searched }
            assertEquals("Death Mage", searched.search.query)
            assertEquals(2, searched.search.results.size)

            // The link dialog's search is kept apart from the view's.
            nu.searchForLink("Death Mage")
            val picked = nu.await { it.linkSearch.searched }
            assertEquals(2, picked.linkSearch.results.size)
            assertEquals("Death Mage", picked.search.query)
            site.pages.remove(NovelUpdatesUrls.searchUrl("Death Mage"))
            nu.searchForLink("Death Mage")
            assertTrue(nu.await { it.linkSearch.searched }.linkSearch.results.isEmpty())
            assertEquals(2, nu.state.value.search.results.size)
            site.pages[NovelUpdatesUrls.searchUrl("Death Mage")] = fixture("search.html")

            nu.openSeries(seriesUrl)
            val page = nu.await { it.series?.loading == false }.series!!
            assertEquals("Densuke", page.series!!.authors.single())
            nu.closeSeries()
            assertNull(nu.state.value.series)

            site.failure = NovelUpdatesHttpException(500)
            nu.openSeries("other-series")
            assertEquals("NovelUpdates is having trouble right now. Try again later.", nu.await { it.series?.loading == false }.series!!.error)
            nu.close()
        }
    }

    @Test
    fun offlineModeRejectsNetworkWorkButKeepsBookmarksAndLinks() {
        val site = FakeSite()
        val online = AtomicBoolean(false)
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            val nu = service(lib, site, online)
            for (action in listOf({ nu.search("x y z") }, { nu.openSeries("abc") }, { nu.loadBook(key, "Title") }, { nu.searchForLink("abc") })) {
                assertEquals("Go online to use NovelUpdates", assertThrows(IllegalStateException::class.java) { action() }.message)
            }
            nu.saveBookmark("abc", "https://www.novelupdates.com/series/abc/", "ABC", null)
            nu.link(key, "abc", "ABC")
            assertEquals(listOf("abc"), nu.state.value.bookmarks.map { it.slug })
            assertEquals(NuLink(key, "abc", "ABC", "io.grimoire.extension.en.example", 5_000L), nu.state.value.links.single())
            assertNull(nu.state.value.book)
            assertTrue(site.requested.isEmpty())
            nu.close()
        }
    }

    @Test
    fun bookmarksAreSavedRefreshedAndRemovedInAndroidsFormat() {
        var now = 1_000L
        val site = FakeSite()
        site.pages[seriesUrl] = fixture("series.html")
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            val nu = service(lib, site, clock = { now })
            nu.saveBookmark("the-death-mage-that-doesnt-want-a-fourth-time", seriesUrl, "Old title", null)
            now = 2_000L
            nu.saveBookmark("abc", "https://www.novelupdates.com/series/abc/", "ABC", "https://cdn.novelupdates.com/a.jpg")
            assertEquals(listOf("abc", "the-death-mage-that-doesnt-want-a-fourth-time"), nu.state.value.bookmarks.map { it.slug })
            assertThrows(IllegalArgumentException::class.java) { nu.saveBookmark("x", "https://evil.example/series/x/", "X", null) }
            assertThrows(IllegalArgumentException::class.java) { nu.saveBookmark("x", "https://www.novelupdates.com/series/y/", "X", null) }

            // Opening a saved series refreshes its title and cover but keeps when it was saved.
            nu.openSeries("the-death-mage-that-doesnt-want-a-fourth-time")
            nu.await { it.bookmarks.any { b -> b.title.startsWith("The Death Mage") } }
            val refreshed = nu.state.value.bookmarks.first { it.slug.startsWith("the-death") }
            assertEquals(1_000L, refreshed.addedAt)
            assertEquals("https://cdn.novelupdates.com/images/2016/04/death-mage.jpg", refreshed.coverUrl)

            nu.removeBookmark("abc")
            nu.removeBookmark("abc")
            assertEquals(1, nu.state.value.bookmarks.size)
            // Stored exactly as Android's BackupNuBookmark serializes it.
            val stored = lib.nuBookmarks().single()
            assertEquals(setOf("slug", "url", "title", "coverUrl", "addedAt"), stored.keySet())
            assertTrue(stored.get("addedAt") is Long || stored.get("addedAt") is Int)
            nu.close()
        }
        LocalLibrary(dir).use { lib -> service(lib, site).use { assertEquals(1, it.state.value.bookmarks.size) } }
    }

    @Test
    fun savingAgainKeepsFieldsANewerAndroidWrote() {
        val saved = JSONObject("""{"slug":"s","url":"https://www.novelupdates.com/series/s/","title":"S","coverUrl":null,"addedAt":7,"note":"later"}""")
        val next = upsertNuBookmark(listOf(saved), NuBookmark("s", "https://www.novelupdates.com/series/s/", "S2", "https://c/x.jpg", 99))
        val entry = next.single()
        assertEquals("S2", entry.getString("title"))
        assertEquals(7L, entry.getLong("addedAt"))
        assertEquals("later", entry.getString("note"))
        assertEquals("https://c/x.jpg", nuBookmarkOf(entry).coverUrl)
    }

    @Test
    fun linkingLoadsTheSeriesAndUnlinkingForgetsIt() {
        val site = FakeSite()
        site.pages[seriesUrl] = fixture("series.html")
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            val nu = service(lib, site)
            nu.link(key, "the-death-mage-that-doesnt-want-a-fourth-time", "Death Mage")
            val linked = nu.await { it.book?.status == NuMatchStatus.MATCHED }
            assertEquals("Densuke", linked.book!!.series!!.authors.single())
            // The link takes the series' own title once read.
            assertEquals("The Death Mage that doesn't want a fourth time", nu.await { s -> s.links.single().title?.startsWith("The") == true }.links.single().title)

            // Loading again reads the linked series, without searching.
            site.requested.clear()
            nu.loadBook(key, "Anything")
            nu.await { it.book?.status == NuMatchStatus.MATCHED }
            assertEquals(listOf(seriesUrl), site.requested)

            // Unlinking another novel keeps this one's section; unlinking this one clears it.
            nu.unlink(NovelKey(key.sourceId, "https://example.com/other"))
            assertEquals(NuMatchStatus.MATCHED, nu.state.value.book?.status)
            nu.unlink(key)
            assertNull(nu.state.value.book)
            nu.link(key, "the-death-mage-that-doesnt-want-a-fourth-time", null)
            nu.close()
        }
        LocalLibrary(dir).use { lib ->
            val nu = service(lib, site, AtomicBoolean(false))
            assertEquals("the-death-mage-that-doesnt-want-a-fourth-time", nu.state.value.links.single().slug)
            nu.unlink(key)
            assertTrue(nu.state.value.links.isEmpty())
            assertTrue(lib.nuLinks().isEmpty())
            nu.close()
        }
    }

    @Test
    fun aClearMatchIsLinkedAndCloseOnesAreOffered() {
        val site = FakeSite()
        site.pages[NovelUpdatesUrls.searchUrl("The Death Mage that doesn't want a fourth time")] = fixture("search.html")
        site.pages[NovelUpdatesUrls.searchUrl("Lord of Mysteries")] = listOf("Lord of Mysteries 1", "Lord of Mysteries 2").joinToString("") {
            val slug = it.lowercase().replace(' ', '-')
            """<div class="search_main_box_nu"><div class="search_title"><a href="https://www.novelupdates.com/series/$slug/">$it</a></div></div>"""
        }
        site.pages[seriesUrl] = fixture("series.html")
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            val nu = service(lib, site)
            nu.loadBook(key, "The Death Mage that doesn't want a fourth time")
            val matched = nu.await { it.book?.status != null && it.book?.status != NuMatchStatus.LOADING }
            assertEquals(NuMatchStatus.MATCHED, matched.book!!.status)
            assertEquals("the-death-mage-that-doesnt-want-a-fourth-time", lib.nuLink(key)!!.slug)

            val other = NovelKey(key.sourceId, "https://example.com/novel/8")
            nu.loadBook(other, "Lord of Mysteries")
            val offered = nu.await { it.book?.key == other && it.book?.status != NuMatchStatus.LOADING }
            assertEquals(NuMatchStatus.AMBIGUOUS, offered.book!!.status)
            assertEquals(2, offered.book!!.candidates.size)
            assertNull(lib.nuLink(other))

            nu.loadBook(NovelKey(key.sourceId, "https://example.com/novel/9"), "Nothing like it")
            assertEquals(NuMatchStatus.NOT_FOUND, nu.await { it.book?.key?.url?.endsWith("/9") == true && it.book?.status != NuMatchStatus.LOADING }.book!!.status)
            nu.close()
        }
    }

    @Test
    fun anAutoMatchNeverReplacesALinkChosenWhileItRan() {
        val site = FakeSite()
        site.pages[NovelUpdatesUrls.searchUrl("The Death Mage that doesn't want a fourth time")] = fixture("search.html")
        site.pages[seriesUrl] = fixture("series.html")
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            // The user links another series by hand while the match reads the series page.
            val racing = FakeSite(site.pages)
            val nu = NovelUpdatesService(lib, NovelUpdatesClient({ url ->
                if (url == seriesUrl) lib.setNuLink(NuLink(key, "chosen-by-hand", "Chosen"))
                racing.fetch(url)
            }, minIntervalMs = 0), { true })
            nu.loadBook(key, "The Death Mage that doesn't want a fourth time")
            nu.await { it.book?.status != null && it.book?.status != NuMatchStatus.LOADING }
            assertEquals("chosen-by-hand", lib.nuLink(key)!!.slug)
            nu.close()
        }
    }

    @Test
    fun aCloseButUnconfirmedHitIsOfferedNotLinked() {
        val site = FakeSite()
        fun card(title: String, slug: String) =
            """<div class="search_main_box_nu"><div class="search_title"><a href="https://www.novelupdates.com/series/$slug/">$title</a></div></div>"""
        site.pages[NovelUpdatesUrls.searchUrl("Lord of Mysteries")] = card("Lord of Mysteries X", "lom-x")
        site.pages[NovelUpdatesUrls.seriesUrl("lom-x")] = """<div class="seriestitlenu">A Different Story</div>
            <div id="editassociated">Another Name<br>Yet Another</div>"""
        site.pages[NovelUpdatesUrls.searchUrl("Broken Page Story")] = card("Broken Page Story X", "broken")
        site.pages[NovelUpdatesUrls.searchUrl("Quiet Harbor Tales")] = card("Completely Unrelated Saga", "unrelated")
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            val nu = service(lib, site)
            fun settle(novel: NovelKey, title: String): NuBookInfo {
                nu.loadBook(novel, title)
                return nu.await { it.book?.key == novel && it.book?.status != NuMatchStatus.LOADING }.book!!
            }
            // Strong and clear, but neither the series title nor its other names confirm it.
            val unconfirmed = settle(key, "Lord of Mysteries")
            assertEquals(NuMatchStatus.AMBIGUOUS, unconfirmed.status)
            assertEquals(listOf("lom-x"), unconfirmed.candidates.map { it.slug })
            assertTrue(site.requested.contains(NovelUpdatesUrls.seriesUrl("lom-x")))
            // The series page of the best hit could not be read.
            val broken = NovelKey(key.sourceId, "https://example.com/novel/broken")
            val brokenInfo = settle(broken, "Broken Page Story")
            assertEquals(NuMatchStatus.AMBIGUOUS, brokenInfo.status)
            assertEquals(listOf("broken"), brokenInfo.candidates.map { it.slug })
            // Its series page was asked for and came back without a series, so the strong hit was not linked.
            assertTrue(site.requested.contains(NovelUpdatesUrls.seriesUrl("broken")))
            assertThrows(IOException::class.java) { runBlocking { NovelUpdatesClient(site::fetch, 0).series("broken") } }
            // Results, but none close enough.
            val far = NovelKey(key.sourceId, "https://example.com/novel/far")
            assertEquals(NuMatchStatus.NOT_FOUND, settle(far, "Quiet Harbor Tales").status)
            assertTrue(lib.nuLinks().isEmpty())
            nu.close()
        }
    }

    @Test
    fun actionsOnANovelOnALockedHiddenShelfAreRefused(): Unit = runBlocking {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            lib.remember(key, io.grimoire.api.model.novel.Novel(key.url, "Secret", io.grimoire.api.model.lang.Language.EN),
                listOf(io.grimoire.api.model.novel.Chapter("/c/1", "One")))
            lib.favorite(key, true)
            lib.updateBooksCategory(listOf(key), lib.ensureCategory("Private", hidden = true))
            val site = FakeSite()
            val model = desktopReaderModel(lib, "test", AtomicBoolean(true), novelUpdatesClient = NovelUpdatesClient(site::fetch, minIntervalMs = 0))
            fun call(method: String, vararg extra: Pair<String, Any>) = dispatchNovelUpdates(method,
                JSONObject(mapOf("sourceId" to key.sourceId.toString(), "novelUrl" to key.url, *extra)), model)
            try {
                withTimeout(5_000) { model.state.first { !it.busy } }
                for ((method, extra) in listOf("nuLink" to arrayOf("slug" to "abc"), "nuUnlink" to arrayOf(), "nuLoadBook" to arrayOf("title" to "Secret"))) {
                    val refused = assertThrows(method, IllegalStateException::class.java) { call(method, *extra) }
                    assertEquals("Unlock hidden categories to open this book", refused.message)
                }
                assertTrue(lib.nuLinks().isEmpty())
                assertTrue("nothing about the novel left this computer", site.requested.isEmpty())

                model.unlockHiddenShelves("123456", create = true)
                withTimeout(5_000) { model.state.first { it.hiddenShelvesUnlocked && !it.busy } }
                assertTrue(call("nuLink", "slug" to "abc", "title" to "ABC"))
                assertEquals("abc", lib.nuLink(key)!!.slug)

                // A novel opened from NovelUpdates returns there on Back.
                model.showNovelUpdates()
                assertEquals(View.NOVEL_UPDATES, withTimeout(5_000) { model.state.first { it.view == View.NOVEL_UPDATES && !it.busy } }.view)
                model.openSaved(checkNotNull(lib.book(key)), View.NOVEL_UPDATES)
                val opened = withTimeout(5_000) { model.state.first { it.view == View.BOOK && !it.busy } }
                assertEquals(View.NOVEL_UPDATES, opened.bookOrigin)
                model.back()
                assertEquals(View.NOVEL_UPDATES, withTimeout(5_000) { model.state.first { it.view == View.NOVEL_UPDATES && !it.busy } }.view)
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun aRetryAfterABrowserCheckIsRefusedOnceTheNovelIsHidden() {
        val hidden = AtomicBoolean(false)
        val site = FakeSite()
        site.failure = BrowserCheckRequired(seriesUrl)
        val challenges = BrowserChallenges()
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.setNuLink(NuLink(key, "the-death-mage-that-doesnt-want-a-fourth-time"))
            val nu = NovelUpdatesService(lib, NovelUpdatesClient(site::fetch, minIntervalMs = 0), { true }, challenges,
                checkVisible = { check(!hidden.get()) { "Unlock hidden shelves to open this book" } })
            nu.loadBook(key, "Death Mage")
            nu.await { it.book?.status == NuMatchStatus.ERROR }
            assertTrue(challenges.state.value!!.retryable)
            site.failure = null
            site.pages[seriesUrl] = fixture("series.html")
            site.requested.clear()
            hidden.set(true)
            // The retried action is refused at once, so the check card stays for later.
            assertFalse(challenges.retry())
            assertTrue(challenges.state.value!!.retryable)
            assertEquals(NuMatchStatus.ERROR, nu.state.value.book?.status)

            // Visible again: the same retry loads the series.
            hidden.set(false)
            assertTrue(challenges.retry())
            assertEquals(NuMatchStatus.MATCHED, nu.await { it.book?.status == NuMatchStatus.MATCHED }.book?.status)
            assertEquals(listOf(seriesUrl), site.requested)
            nu.close()
        }
    }

    /**
     * A fetch that ignores cancellation, as a blocking socket read can: it waits for the interrupt close() sends,
     * keeps going a little longer, then ends with [finish]. Nothing here depends on how long close() waits.
     */
    private class StubbornFetch(val finish: () -> String) {
        val started = CountDownLatch(1)
        val returned = AtomicBoolean(false)
        fun fetch(@Suppress("UNUSED_PARAMETER") url: String): String {
            started.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) {}
            Thread.sleep(200)
            returned.set(true)
            return finish()
        }
    }

    private fun stubbornService(lib: LocalLibrary, fetch: StubbornFetch, challenges: BrowserChallenges) =
        NovelUpdatesService(lib, NovelUpdatesClient(fetch::fetch, minIntervalMs = 0), { true }, challenges, closeWaitMs = 60_000)

    @Test
    fun closeWaitsForARequestInFlightAndNothingLandsAfterIt() {
        val fetch = StubbornFetch { fixture("series.html") }
        val challenges = BrowserChallenges()
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { lib ->
            lib.setNuLink(NuLink(key, "the-death-mage-that-doesnt-want-a-fourth-time", "Old title"))
            val nu = stubbornService(lib, fetch, challenges)
            nu.loadBook(key, "Death Mage")
            assertTrue(fetch.started.await(5, TimeUnit.SECONDS))
            nu.close()
            // close() returned only once the request had ended, so nothing of it outlives the library.
            assertTrue(fetch.returned.get())
            // The finished request published nothing and stored nothing.
            assertEquals(NuMatchStatus.LOADING, nu.state.value.book?.status)
            assertEquals("Old title", lib.nuLink(key)!!.title)
            assertNull(challenges.state.value)
            nu.close()
        }
        LocalLibrary(dir).use { assertEquals("Old title", it.nuLink(key)!!.title) }
    }

    @Test
    fun aRequestFailingAsTheServiceClosesRaisesNoBrowserCheck() {
        val fetch = StubbornFetch { throw BrowserCheckRequired(seriesUrl) }
        val challenges = BrowserChallenges()
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.setNuLink(NuLink(key, "the-death-mage-that-doesnt-want-a-fourth-time"))
            val nu = stubbornService(lib, fetch, challenges)
            nu.loadBook(key, "Death Mage")
            assertTrue(fetch.started.await(5, TimeUnit.SECONDS))
            nu.close()
            assertTrue(fetch.returned.get())
            assertNull("no card whose retry would reach a closed library", challenges.state.value)
            assertEquals(NuMatchStatus.LOADING, nu.state.value.book?.status)
        }
    }

    @Test
    fun closeGivesUpOnARequestThatNeverEndsAndItLandsNothingLater() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val challenges = BrowserChallenges()
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.setNuLink(NuLink(key, "the-death-mage-that-doesnt-want-a-fourth-time", "Old title"))
            // Ignores every interrupt until the test lets it go, long after close() stopped waiting.
            val nu = NovelUpdatesService(lib, NovelUpdatesClient({ _ ->
                started.countDown()
                while (true) {
                    try { release.await(); break } catch (_: InterruptedException) {}
                }
                fixture("series.html")
            }, minIntervalMs = 0), { true }, challenges, closeWaitMs = 100)
            nu.loadBook(key, "Death Mage")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val beganClose = System.nanoTime()
            nu.close()
            assertTrue("close() is bounded", System.nanoTime() - beganClose < TimeUnit.SECONDS.toNanos(5))

            // The request ends after close() returned; the closed flag still keeps it from landing.
            val watcher = CoroutineScope(Dispatchers.Default)
            try {
                nu.state.drop(1).onEach { finished.countDown() }.launchIn(watcher)
                release.countDown()
                assertFalse("nothing is published after close", finished.await(500, TimeUnit.MILLISECONDS))
            } finally {
                watcher.cancel()
            }
            assertEquals(NuMatchStatus.LOADING, nu.state.value.book?.status)
            assertEquals("Old title", lib.nuLink(key)!!.title)
            assertNull(challenges.state.value)
        }
    }

    @Test
    fun linksOfLockedNovelsAreLeftOutOfTheWindowsState() {
        val other = NovelKey(1L, "https://example.com/hidden")
        val state = NovelUpdatesState(
            links = listOf(NuLink(key, "a"), NuLink(other, "b")),
            book = NuBookInfo(other, NuMatchStatus.LOADING),
        )
        val json = state.toJson(setOf(other))
        assertEquals(listOf("a"), (0 until json.getJSONArray("links").length()).map { json.getJSONArray("links").getJSONObject(it).getString("slug") })
        assertTrue(json.isNull("book"))
        assertFalse(state.toJson(emptySet()).isNull("book"))
    }

    // ---- Backup ----

    private fun androidBackup(dir: Path, links: String?, bookmarks: String = "[]"): Path = dir.resolve("android.json.gz").also { file ->
        val prefs = JSONArray()
            .put(JSONObject().put("key", "reader_font_size").put("type", "i").put("value", "18"))
        links?.let { prefs.put(JSONObject().put("key", "novelupdates_manual_links").put("type", "s").put("value", it)) }
        val root = JSONObject().put("version", 2).put("createdAt", 1).put("novels", JSONArray())
            .put("preferences", prefs).put("nuBookmarks", JSONArray(bookmarks))
        GZIPOutputStream(Files.newOutputStream(file)).use { it.write(root.toString().toByteArray()) }
    }

    private fun backupJson(file: Path) = JSONObject(String(GZIPInputStream(Files.newInputStream(file)).readBytes()))

    private fun linksPreference(root: JSONObject): String? = root.getJSONArray("preferences").let { prefs ->
        (0 until prefs.length()).map(prefs::getJSONObject).firstOrNull { it.getString("key") == "novelupdates_manual_links" }
            ?.also { assertEquals("s", it.getString("type")) }?.getString("value")
    }

    @Test
    fun androidLinksAndBookmarksRoundTripThroughABackup() = runBlocking {
        val dir = temp.newFolder().toPath()
        val androidLinks = listOf(
            "io.grimoire.extension.en.example|https://example.com/novel/7\u0001lord-of-mysteries",
            "local|epub:abc\u0001local-book",
            "broken-entry",
        ).joinToString("\u0002")
        val bookmarks = """[{"slug":"sea","url":"https://www.novelupdates.com/series/sea/","title":"Sea","coverUrl":null,"addedAt":1700000000000}]"""
        val source = androidBackup(dir, androidLinks, bookmarks)
        val read = readBackup(source)
        assertEquals(listOf(NuLink(key, "lord-of-mysteries", pkg = "io.grimoire.extension.en.example"),
            NuLink(NovelKey(ANDROID_LOCAL_SOURCE_ID, "epub:abc"), "local-book", pkg = "local")), read.nuLinks)
        // Android's link preference is NovelUpdates data, not a reader preference.
        assertEquals(listOf("reader_font_size"), read.readerPreferences.map { it.key })

        LocalLibrary(dir.resolve("lib")).use { lib ->
            val model = desktopReaderModel(lib, "test", AtomicBoolean(false), novelUpdatesClient = NovelUpdatesClient({ error("offline") }))
            try {
                model.restoreBackup(source)
                withTimeout(5_000) { model.state.first { !it.busy } }
                assertEquals(2, model.novelUpdates.state.value.links.size)
                assertEquals(listOf("sea"), model.novelUpdates.state.value.bookmarks.map { it.slug })
                // A link made here is written too, keyed by its extension's package like Android's.
                model.novelUpdates.link(NovelKey(ANDROID_LOCAL_SOURCE_ID, "txt:def"), "other", "Other")
                val out = dir.resolve("out.json.gz")
                model.createBackup(out)
                assertNull(withTimeout(5_000) { model.state.first { !it.busy } }.error)
                val root = backupJson(out)
                val written = decodeAndroidNuLinks(checkNotNull(linksPreference(root)))
                assertEquals(setOf("lord-of-mysteries", "local-book", "other"), written.map { it.slug }.toSet())
                assertEquals(NuLink(NovelKey(ANDROID_LOCAL_SOURCE_ID, "txt:def"), "other", pkg = "local"), written.first { it.slug == "other" })
                assertEquals(JSONArray(bookmarks).getJSONObject(0).toMap(), root.getJSONArray("nuBookmarks").getJSONObject(0).toMap())
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun aBackupWithoutLinksKeepsTheOnesStoredAndALaterOneReplacesPerNovel() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir.resolve("lib")).use { lib ->
            lib.setNuLink(NuLink(key, "old", "Old", "io.grimoire.extension.en.example", 1))
            lib.setNuLink(NuLink(NovelKey(1, "u"), "kept", null, null, 2))
            lib.restoreBackup(readBackup(androidBackup(dir, null)), 3)
            assertEquals(2, lib.nuLinks().size)
            lib.restoreBackup(readBackup(androidBackup(dir, "io.grimoire.extension.en.example|https://example.com/novel/7\u0001new")), 4)
            assertEquals("new", lib.nuLink(key)!!.slug)
            assertEquals("kept", lib.nuLink(NovelKey(1, "u"))!!.slug)
            // Links whose extension package is unknown cannot be keyed the way Android reads them.
            assertEquals(listOf("new"), decodeAndroidNuLinks(encodeAndroidNuLinks(lib.nuLinks())!!).map { it.slug })
        }
        assertNull(encodeAndroidNuLinks(emptyList()))
        assertEquals(emptyList<NuLink>(), decodeNuLinks("not json"))
    }

    @Test
    fun aBackupWithoutNovelUpdatesDataWritesNoLinkPreference() {
        val dir = temp.newFolder().toPath()
        val out = dir.resolve("plain.json.gz")
        writeBackup(out, emptyList(), emptyList(), emptyList(), "test", 1L)
        val root = backupJson(out)
        assertNull(linksPreference(root))
        assertEquals(0, root.getJSONArray("nuBookmarks").length())
    }

    @Test
    fun showNovelUpdatesWithoutTabClosesOpenSeriesAndWithTabSelectsTab() = runBlocking {
        val site = FakeSite()
        site.pages[seriesUrl] = fixture("series.html")
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            val model = desktopReaderModel(lib, "test", AtomicBoolean(true), novelUpdatesClient = NovelUpdatesClient(site::fetch, minIntervalMs = 0))
            try {
                assertTrue(dispatchNovelUpdates("nuOpenSeries", JSONObject().put("slug", "the-death-mage-that-doesnt-want-a-fourth-time"), model))
                withTimeout(5_000) { model.novelUpdates.state.first { it.series?.loading == false } }
                assertNotNull(model.novelUpdates.state.value.series)

                // Clicking NovelUpdates in the sidebar (no tab param) closes the open series detail.
                assertTrue(dispatchNovelUpdates("showNovelUpdates", JSONObject(), model))
                withTimeout(5_000) { model.state.first { it.view == View.NOVEL_UPDATES && !it.busy } }
                assertNull(model.novelUpdates.state.value.series)

                // Passing an explicit tab switches tabs cleanly.
                assertTrue(dispatchNovelUpdates("showNovelUpdates", JSONObject().put("tab", "BOOKMARKS"), model))
                assertEquals(NuTab.BOOKMARKS, model.novelUpdates.state.value.tab)
            } finally {
                model.close()
            }
        }
    }
}
