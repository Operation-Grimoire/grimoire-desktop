package io.grimoire.desktop

import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** Browse's start page, the all-source search and moving between them and one source's catalog. */
class BrowseHomeTest {
    @get:Rule val temp = TemporaryFolder()

    private val publicKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded.takeLast(32).toByteArray()
    private val repo = RepositoryTrust("repo", "https://example.invalid/repo/index.json", Base64.getEncoder().encodeToString(publicKey))

    private val alpha = sourceIdFor(pkg("Alpha"))
    private val bravo = sourceIdFor(pkg("Bravo"))
    private val charlie = sourceIdFor(pkg("Charlie"))

    /** Every request a fixture source received, such as "Alpha popular 1". */
    private val requests = CopyOnWriteArrayList<String>()
    /** Requests that wait until their gate opens. */
    private val gates = ConcurrentHashMap<String, CountDownLatch>()
    /** Requests that fail. */
    private val failing: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Before fun shareWithTheFixtures() { System.getProperties()[CONTROL] = arrayOf(requests, gates, failing) }

    @After fun forgetTheFixtures() { System.getProperties().remove(CONTROL) }

    private fun gate(request: String) = CountDownLatch(1).also { gates[request] = it }

    /** A model with the three fixture sources installed, on Browse. */
    private fun browsing(test: suspend (ReaderModel, LocalLibrary) -> Unit) = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val jars = NAMES.associateWith { name ->
                val manifest = sourceFixtureManifest(temp.newFolder().toPath(), pkg(name), "FixtureSource", fixture(name))
                Files.readAllBytes(manifest.resolveSibling("source.jar"))
            }
            val manager = ExtensionManager(library, "1.6.0", { url, _ -> jars.getValue(url.substringAfterLast('/').removeSuffix(".jar")) }, listOf(repo))
            library.extensionWrite { db ->
                db.execute("UPDATE extension_repositories SET catalog=?, sequence=1, index_sha256=? WHERE repository=?",
                    catalog(jars), "a".repeat(64), repo.repository)
            }
            NAMES.forEach { manager.install(repo.repository, pkg(it)) }
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true), manager)
            try {
                model.showBrowse()
                model.await { !it.busy && it.view == View.BROWSE }
                test(model, library)
            } finally {
                // Closing waits for requests in flight.
                gates.values.forEach { it.countDown() }
                model.close()
            }
        }
    }

    private fun catalog(jars: Map<String, ByteArray>): ByteArray = JSONObject()
        .put("format", 1).put("repository", repo.repository).put("sequence", 1).put("libraries", JSONArray())
        .put("extensions", JSONArray(jars.map { (name, jar) ->
            JSONObject().put("pkg", pkg(name)).put("name", name).put("lang", "en").put("sourceClass", "${pkg(name)}.FixtureSource")
                .put("versionCode", 1).put("versionName", "1.0").put("sourceVersionCode", 1).put("coreApi", "1.6")
                .put("hostLibraries", JSONArray()).put("file", "$name.jar").put("sha256", sha256(jar)).put("size", jar.size)
                .put("iconUrl", "https://example.invalid/repo/$name.png")
        })).toString().toByteArray()

    private suspend fun ReaderModel.await(condition: (ReaderState) -> Boolean) = withTimeout(5_000) { state.first(condition) }

    /** A request changes no state, so it is looked for until it is there. */
    private suspend fun awaitRequest(request: String) = withTimeout(5_000) { while (request !in requests) delay(5) }

    private suspend fun ReaderModel.searchAll(query: String): ReaderState {
        searchAllSources(query)
        return await { it.globalSearch.query == query && it.globalSearch.pending == 0 }
    }

    private val ReaderState.found get() = globalSearch.results.map { it.source.name }

    @Test
    fun openingBrowseAsksNoSourceForAnything() = browsing { model, _ ->
        val home = model.state.value
        assertEquals(NAMES.sorted(), home.sources.map { it.name })
        assertNull(home.browseSource)
        assertNull(home.sourceName)
        assertNull(home.browseFilters)
        assertEquals(GlobalSearch(), home.globalSearch)
        assertTrue(home.novels.isEmpty())

        model.showLibrary()
        model.await { !it.busy && it.view == View.LIBRARY }
        model.showBrowse()
        assertNull(model.await { !it.busy && it.view == View.BROWSE }.error)
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    fun openingASourceLoadsItsFirstListing() = browsing { model, _ ->
        model.selectSource(alpha)
        val open = model.await { !it.busy && it.novels.isNotEmpty() }
        assertEquals(alpha, open.browseSource)
        assertEquals("Alpha", open.sourceName)
        assertEquals(BrowseMode.POPULAR, open.browseMode)
        assertEquals(listOf("Alpha popular 1"), requests)

        // Another section and back leaves the source open as it was.
        model.showLibrary()
        model.await { !it.busy && it.view == View.LIBRARY }
        model.showBrowse()
        val back = model.await { !it.busy && it.view == View.BROWSE }
        assertEquals(alpha, back.browseSource)
        assertEquals(open.novels, back.novels)
        assertEquals(1, requests.size)

        // Browse again goes to the start page, and so does a guided tour of Browse from another section.
        model.showLibrary()
        model.await { !it.busy && it.view == View.LIBRARY }
        model.showBrowse(home = true)
        assertNull(model.await { !it.busy && it.view == View.BROWSE }.browseSource)
        model.selectSource(alpha)
        model.await { !it.busy && it.novels.isNotEmpty() }
        requests.removeLast()
        model.showBrowse()
        val home = model.state.value
        assertNull(home.browseSource)
        assertTrue(home.novels.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test
    fun leavingASourceDoesNotWaitForItsCatalog() = browsing { model, _ ->
        val popular = gate("Alpha popular 1")
        model.selectSource(alpha)
        awaitRequest("Alpha popular 1")
        model.showGlobalSearch()
        assertNull(model.state.value.browseSource)
        // The source still has not answered, and another one opens at once.
        model.await { !it.busy }
        model.selectSource(bravo)
        val open = model.await { !it.busy && it.novels.isNotEmpty() }
        popular.countDown()
        assertEquals("Bravo", open.sourceName)
        assertNull(open.error)
        assertEquals(open.novels, model.state.value.novels)
    }

    @Test
    fun aCatalogThatFailsAfterItWasLeftReportsNothing() = browsing { model, _ ->
        val popular = gate("Alpha popular 1")
        failing += "Alpha popular 1"
        model.selectSource(alpha)
        awaitRequest("Alpha popular 1")
        model.showGlobalSearch()
        popular.countDown()
        assertNull(model.await { !it.busy }.error)
    }

    @Test
    fun resultsStayInTheOrderTheyArrive() = browsing { model, _ ->
        val gates = NAMES.associateWith { gate("$it search story 1") }
        model.searchAllSources("story")
        for ((index, name) in listOf("Charlie", "Alpha", "Bravo").withIndex()) {
            gates.getValue(name).countDown()
            val partial = model.await { it.globalSearch.results.size == index + 1 }
            assertEquals(listOf("Charlie", "Alpha", "Bravo").take(index + 1), partial.found)
            assertEquals(2 - index, partial.globalSearch.pending)
        }
    }

    @Test
    fun theSearchIsStillThereAfterASourceAndANovel() = browsing { model, _ ->
        val search = model.searchAll("story").globalSearch
        assertEquals(3, search.results.size)
        assertEquals(3, requests.size)

        model.selectSource(alpha)
        assertEquals(search, model.await { !it.busy && it.novels.isNotEmpty() }.globalSearch)
        model.showGlobalSearch()
        assertEquals(search, model.state.value.globalSearch)

        model.openSearchResult(bravo, "/story")
        val book = model.await { !it.busy && it.view == View.BOOK }
        assertEquals(View.BROWSE, book.bookOrigin)
        model.back()
        val back = model.await { !it.busy && it.view == View.BROWSE }
        assertNull(back.browseSource)
        assertEquals(search, back.globalSearch)
        assertEquals(3, requests.count { "search" in it })
    }

    @Test
    fun aSearchKeepsRunningWhileASourceIsOpen() = browsing { model, _ ->
        val slow = gate("Bravo search story 1")
        model.searchAllSources("story")
        model.await { it.globalSearch.pending == 1 }
        model.selectSource(alpha)
        model.await { !it.busy && it.novels.isNotEmpty() }
        slow.countDown()
        val finished = model.await { it.globalSearch.pending == 0 }
        assertEquals("Bravo", finished.found.last())
        assertEquals(alpha, finished.browseSource)
    }

    @Test
    fun aSourceOpenedFromResultsShowsItsWholeSearchWithoutPopularFirst() = browsing { model, _ ->
        val found = model.searchAll("story").globalSearch.results.first { it.source.sourceId == alpha }.novels
        model.selectSource(alpha, "story")
        val open = model.await { !it.busy && it.browseSource == alpha && it.novels.isNotEmpty() }
        assertEquals(BrowseMode.SEARCH, open.browseMode)
        assertEquals("story", open.browseQuery)
        assertEquals(found, open.novels)
        // The search already answered with this page, so nothing is asked for twice.
        assertEquals(3, requests.size)
        model.loadMore()
        model.await { !it.busy && it.browsePage == 2 }
        assertEquals("Alpha search story 2", requests.last())
        assertTrue(requests.none { "popular" in it })
    }

    @Test
    fun aSourceWithoutResultsForTheQueryIsSearchedOnce() = browsing { model, _ ->
        model.selectSource(alpha, "  story ")
        val open = model.await { !it.busy && it.novels.isNotEmpty() }
        assertEquals("story", open.browseQuery)
        assertEquals(listOf("Alpha search story 1"), requests)

        // Popular is a clean listing again; the typed words are gone.
        model.setBrowseMode(BrowseMode.POPULAR)
        val popular = model.await { !it.busy && it.browseMode == BrowseMode.POPULAR }
        assertEquals("", popular.browseQuery)
    }

    @Test
    fun onlyFailedSourcesAreTriedAgain() = browsing { model, _ ->
        failing += "Bravo search story 1"
        val first = model.searchAll("story").globalSearch
        assertEquals(listOf(bravo), first.results.filter { it.error != null }.map { it.source.sourceId })
        val answered = first.results.filter { it.error == null }

        failing.clear()
        requests.clear()
        model.retryGlobalSearch()
        val second = model.await { it.globalSearch.pending == 0 && it.globalSearch.results.size == 3 }.globalSearch
        assertEquals(listOf("Bravo search story 1"), requests)
        assertEquals(answered, second.results.take(2))
        assertNull(second.results.last().error)

        // Nothing failed, so there is nothing to ask for.
        model.retryGlobalSearch()
        assertEquals(0, model.state.value.globalSearch.pending)
        assertEquals(1, requests.size)
    }

    @Test
    fun clearingTheSearchDropsLateResults() = browsing { model, _ ->
        val slow = gate("Charlie search story 1")
        model.searchAllSources("story")
        model.await { it.globalSearch.results.size == 2 }
        val cleared = checkNotNull(model.globalSearchJob)
        model.clearGlobalSearch()
        assertEquals(GlobalSearch(), model.state.value.globalSearch)

        // The cleared search's last answer lands while the next search still waits for a source.
        val other = gate("Alpha search other 1")
        model.searchAllSources("other")
        val waiting = model.await { it.globalSearch.results.size == 2 }.globalSearch
        slow.countDown()
        withTimeout(5_000) { cleared.join() }
        assertEquals(waiting, model.state.value.globalSearch)
        other.countDown()
        val finished = model.await { it.globalSearch.pending == 0 }
        assertEquals(NAMES.toSet(), finished.found.toSet())
        assertEquals(listOf("/other"), finished.globalSearch.results.flatMap { it.novels }.map { it.url }.distinct())
    }

    @Test
    fun sourcesCutOffByGoingOfflineAreTriedAgain() = browsing { model, _ ->
        val slow = gate("Charlie search story 1")
        model.searchAllSources("story")
        val partial = model.await { it.globalSearch.results.size == 2 }.globalSearch
        model.offline(true)
        val stopped = model.state.value.globalSearch
        assertEquals(0, stopped.pending)
        assertEquals(partial.results, stopped.results.take(2))
        assertEquals("Charlie", stopped.results.last().source.name)
        assertNotNull(stopped.results.last().error)

        model.offline(false)
        slow.countDown()
        requests.clear()
        model.retryGlobalSearch()
        val whole = model.await { it.globalSearch.pending == 0 && it.globalSearch.results.size == 3 }.globalSearch
        assertEquals(listOf("Charlie search story 1"), requests)
        assertTrue(whole.results.none { it.error != null })
    }

    @Test
    fun anotherListingReplacesASearchStillLoading() = browsing { model, _ ->
        val slow = gate("Alpha search story 1")
        model.selectSource(alpha)
        model.await { !it.busy && it.novels.isNotEmpty() }
        model.search("story")
        awaitRequest("Alpha search story 1")
        // As when the search field is emptied before the source answers. The last request wins.
        model.search("other")
        model.setBrowseMode(BrowseMode.POPULAR)
        val popular = model.await { !it.busy && it.novels.isNotEmpty() }
        assertEquals(BrowseMode.POPULAR, popular.browseMode)
        assertEquals("", popular.browseQuery)
        assertNull(popular.error)
        slow.countDown()
        assertEquals("/popular/1", model.state.value.novels.single().url)
        assertTrue(requests.none { "other" in it })
    }

    @Test
    fun clearingFiltersWithoutATypedSearchGoesBackToTheFirstListing() = browsing { model, _ ->
        model.selectSource(alpha)
        val panel = checkNotNull(model.await { !it.busy && it.novels.isNotEmpty() }.browseFilters)
        val ticked = defaultInputs(panel.entries)
        model.applyFilters(ticked, "")
        val filtered = model.await { !it.busy && it.browseMode == BrowseMode.SEARCH && it.novels.isNotEmpty() }
        assertEquals(true, filtered.browseFilters?.applied)

        requests.clear()
        model.clearFilters()
        val cleared = model.await { !it.busy && it.browseMode == BrowseMode.POPULAR && it.novels.isNotEmpty() }
        assertEquals(false, cleared.browseFilters?.applied)
        assertEquals(listOf("Alpha popular 1"), requests)

        // Opening the open source again starts over without its filters.
        model.applyFilters(ticked, "")
        model.await { !it.busy && it.browseMode == BrowseMode.SEARCH && it.novels.isNotEmpty() }
        model.selectSource(alpha)
        assertEquals(false, model.await { !it.busy && it.browseMode == BrowseMode.POPULAR }.browseFilters?.applied)
    }

    @Test
    fun aRecentlyViewedNovelGoesBackToBrowse() = browsing { model, library ->
        model.selectSource(charlie)
        val listed = model.await { !it.busy && it.novels.isNotEmpty() }.novels.first()
        model.details(listed)
        model.await { !it.busy && it.view == View.BOOK }
        assertNotNull(library.book(NovelKey(charlie, listed.url)))
        model.back()
        model.await { !it.busy && it.view == View.BROWSE }
        model.showGlobalSearch()
        requests.clear()

        model.openBrowsedNovel(NovelKey(charlie, listed.url), listed.title)
        assertEquals(View.BROWSE, model.await { !it.busy && it.view == View.BOOK }.bookOrigin)
        model.back()
        assertNull(model.await { !it.busy && it.view == View.BROWSE }.browseSource)
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    fun searchingNeedsBrowseAndAConnection() = browsing { model, _ ->
        model.offline(true)
        assertThrows(IllegalStateException::class.java) { model.searchAllSources("story") }
        assertThrows(IllegalStateException::class.java) { model.retryGlobalSearch() }
        // A source still opens offline, without a request that can only fail.
        model.selectSource(alpha, "story")
        val open = model.await { !it.busy && it.browseSource == alpha }
        assertNull(open.error)
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    fun theClientAlwaysGetsASearchObject() = browsing { model, _ ->
        val search = model.state.value.toJson { false }.getJSONObject("globalSearch")
        assertEquals("", search.getString("query"))
        assertEquals(0, search.getJSONArray("results").length())
    }

    private companion object {
        const val CONTROL = "io.grimoire.desktop.test.browse-home"
        val NAMES = listOf("Bravo", "Charlie", "Alpha")

        fun pkg(name: String) = "io.grimoire.extension.en.${name.lowercase()}"

        fun fixture(name: String) = """
            package ${pkg(name)};
            import java.util.*;
            import java.util.concurrent.CountDownLatch;
            import io.grimoire.api.model.filter.Filter;
            import io.grimoire.api.model.lang.Language;
            import io.grimoire.api.model.novel.*;
            import io.grimoire.api.source.SourceInfo;
            import io.grimoire.api.source.feature.FilterSource;
            import io.grimoire.api.source.feature.PopularSource;
            import io.grimoire.api.source.feature.SearchSource;
            import io.grimoire.api.source.web.ChapterListSource;
            import kotlin.coroutines.Continuation;

            @SourceInfo(name = "$name", lang = Language.EN, baseUrl = "https://${name.lowercase()}.example.test")
            public final class FixtureSource implements PopularSource, SearchSource, FilterSource, ChapterListSource {
                public List<Filter<?>> getFilterList() { return List.of(new Filter.CheckBox("Completed", false)); }
                public String getName() { return "$name"; }
                public Language getLang() { return Language.EN; }
                @SuppressWarnings("unchecked")
                private static void answer(String request) {
                    Object[] control = (Object[]) System.getProperties().get("$CONTROL");
                    ((List<String>) control[0]).add(request);
                    CountDownLatch gate = ((Map<String, CountDownLatch>) control[1]).get(request);
                    if (gate != null) try { gate.await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
                    if (((Set<String>) control[2]).contains(request)) throw new IllegalStateException("Refused");
                }
                private static Novel novel(String url) {
                    return new Novel(url, "$name " + url, Language.EN, null, "Author", "About", List.of(), NovelStatus.ONGOING);
                }
                public Object getPopularNovels(int page, Continuation<? super List<Novel>> completion) {
                    answer("$name popular " + page);
                    return List.of(novel("/popular/" + page));
                }
                public Object searchNovels(String query, int page, List<? extends Filter<?>> filters, Continuation<? super List<Novel>> completion) {
                    answer("$name search " + query + " " + page);
                    return List.of(novel("/" + query + (page == 1 ? "" : "/" + page)));
                }
                public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel(novel.getUrl()); }
                public Object getChapterList(Novel novel, Continuation<? super List<Chapter>> completion) {
                    return List.of(new Chapter("/c/1", "One", 0L, 1f));
                }
            }
        """.trimIndent()
    }
}
