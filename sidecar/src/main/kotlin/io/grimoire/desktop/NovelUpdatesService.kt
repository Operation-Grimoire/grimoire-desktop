package io.grimoire.desktop

import io.grimoire.api.network.defaultOkHttpClient
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException

/**
 * Reads NovelUpdates pages, one request at a time with a pause between them, as Android's `NovelUpdatesClient`:
 * the site has no API and blocks clients that hurry. [fetch] returns a page's HTML.
 */
class NovelUpdatesClient(
    private val fetch: (String) -> String,
    private val minIntervalMs: Long = MIN_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val gate = Mutex()
    /** When the previous request ended; null before the first one. */
    private var lastRequestAt: Long? = null

    /** Tries ever simpler forms of [query] ([nuSearchVariants]) and returns the first results found. */
    suspend fun search(query: String): List<NuSearchResult> {
        for (variant in nuSearchVariants(query)) {
            val results = NovelUpdatesParser.parseSearch(Jsoup.parse(get(NovelUpdatesUrls.searchUrl(variant)), NovelUpdatesUrls.BASE_URL))
            if (results.isNotEmpty()) return results
        }
        return emptyList()
    }

    suspend fun series(slugOrUrl: String): NuSeries {
        val url = NovelUpdatesUrls.seriesUrl(slugOrUrl)
        val series = NovelUpdatesParser.parseSeries(Jsoup.parse(get(url), url), url)
        if (series.title.isBlank()) throw IOException(SERIES_MISSING)
        return series
    }

    private suspend fun get(url: String): String {
        gate.withLock {
            val since = lastRequestAt?.let { clock() - it }
            if (since != null && since in 0 until minIntervalMs) delay(minIntervalMs - since)
            try { return runInterruptible(Dispatchers.IO) { fetch(url) } }
            finally { lastRequestAt = clock() }
        }
    }

    companion object {
        const val MIN_INTERVAL_MS = 1_200L

        /** Reads through the shared source HTTP stack: its cookies, browser checks and offline mode. */
        fun http(client: () -> OkHttpClient = ::defaultOkHttpClient): NovelUpdatesClient = NovelUpdatesClient(httpFetcher(client))

        internal fun httpFetcher(client: () -> OkHttpClient): (String) -> String = { url ->
            client().newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (!response.isSuccessful) throw NovelUpdatesHttpException(response.code)
                response.body?.string().orEmpty()
            }
        }
    }
}

/** NovelUpdates answered a request with an error status. */
class NovelUpdatesHttpException(val code: Int) : IOException("NovelUpdates answered HTTP $code")

/** What the window says about a failed NovelUpdates request, instead of exception names, hosts or bare codes. */
internal fun novelUpdatesFailureMessage(failure: Throwable): String {
    val chain = generateSequence(failure) { it.cause }.take(8).toList()
    // A browser check already explains itself and names "Verify in browser".
    chain.filterIsInstance<io.grimoire.api.network.CloudflareException>().firstOrNull()?.message?.let { return it }
    chain.filterIsInstance<NovelUpdatesHttpException>().firstOrNull()?.let {
        return when (it.code) {
            403, 429 -> "NovelUpdates is refusing requests right now. Try again later."
            404 -> "NovelUpdates has no page for this series."
            in 500..599 -> "NovelUpdates is having trouble right now. Try again later."
            else -> "NovelUpdates could not be loaded (error ${it.code})."
        }
    }
    return when {
        chain.any { it.message == "Offline mode is enabled" } -> "Go online to use NovelUpdates"
        chain.any { it is java.net.SocketTimeoutException || (it is java.io.InterruptedIOException && it.message == "timeout") } ->
            "NovelUpdates did not respond in time. Try again."
        chain.any { it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.NoRouteToHostException } ->
            "Could not reach NovelUpdates. Check your connection."
        chain.any { it.message == SERIES_MISSING } -> SERIES_MISSING
        else -> "NovelUpdates could not be loaded. Try again."
    }
}

private const val SERIES_MISSING = "NovelUpdates did not return this series"

enum class NuTab { SEARCH, BOOKMARKS }

data class NuSearchState(
    val query: String = "",
    val loading: Boolean = false,
    val results: List<NuSearchResult> = emptyList(),
    val error: String? = null,
    /** A search finished, so empty [results] mean nothing was found. */
    val searched: Boolean = false,
)

/** The open series page. */
data class NuSeriesPage(val slug: String, val loading: Boolean = true, val series: NuSeries? = null, val error: String? = null)

/** The NovelUpdates section of a novel's page, as Android's `NuInfoState`. */
enum class NuMatchStatus { LOADING, MATCHED, AMBIGUOUS, NOT_FOUND, ERROR }

data class NuBookInfo(
    val key: NovelKey,
    val status: NuMatchStatus,
    val series: NuSeries? = null,
    val candidates: List<NuSearchResult> = emptyList(),
    val error: String? = null,
)

data class NovelUpdatesState(
    val tab: NuTab = NuTab.SEARCH,
    val search: NuSearchState = NuSearchState(),
    val series: NuSeriesPage? = null,
    val bookmarks: List<NuBookmark> = emptyList(),
    val links: List<NuLink> = emptyList(),
    /** The section of the last novel whose NovelUpdates details were asked for. */
    val book: NuBookInfo? = null,
    /** The search of the "Link to NovelUpdates" dialog, kept apart from [search]. */
    val linkSearch: NuSearchState = NuSearchState(),
)

/**
 * NovelUpdates for the desktop: search, series pages, saved series and links between library novels and series.
 * Network work runs in the background and lands in [state]; the calls that start it fail at once when offline.
 * Saved series and links are stored in the library and also work offline.
 */
class NovelUpdatesService(
    private val library: LocalLibrary,
    private val client: NovelUpdatesClient,
    private val online: () -> Boolean,
    private val challenges: BrowserChallenges? = null,
    /** The extension package of a source, recorded with a link because Android keys links by package. */
    private val pkgOf: (Long) -> String? = { null },
    /** Fails for a novel on a locked hidden shelf; checked on every call, including a retry after a browser check. */
    private val checkVisible: (NovelKey) -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long [closeAndJoin] waits for a request that ignores cancellation. */
    private val closeWaitMs: Long = CLOSE_WAIT_MS,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    /** Set under [lock] by [closeAndJoin]; afterwards no request publishes, stores a link or asks for a browser check. */
    private var closed = false
    private var searchJob: Job? = null
    private var seriesJob: Job? = null
    private var bookJob: Job? = null
    private var linkSearchJob: Job? = null
    private val mutable = MutableStateFlow(NovelUpdatesState(bookmarks = storedBookmarks(), links = library.nuLinks()))
    val state: StateFlow<NovelUpdatesState> = mutable.asStateFlow()

    private fun storedBookmarks() = library.nuBookmarks().map(::nuBookmarkOf)

    private fun requireOnline() = check(online()) { "Go online to use NovelUpdates" }

    /** Reads saved series and links again, after a restore changed them. */
    fun reload() = mutable.update { it.copy(bookmarks = storedBookmarks(), links = library.nuLinks()) }

    fun showTab(tab: NuTab) = mutable.update { it.copy(tab = tab, series = null) }

    fun search(query: String) {
        val term = query.trim()
        require(term.isNotEmpty()) { "Enter a title to search for" }
        requireOnline()
        synchronized(lock) {
            searchJob?.cancel()
            mutable.update { it.copy(tab = NuTab.SEARCH, series = null, search = NuSearchState(term, loading = true)) }
            searchJob = launch({ search(term) }, { client.search(term) }) { result ->
                mutable.update { current ->
                    if (current.search.query != term) return@update current
                    current.copy(search = result.fold(
                        { NuSearchState(term, results = it, searched = true) },
                        { NuSearchState(term, error = message(it), searched = true) },
                    ))
                }
            }
        }
    }

    /** Opens the page of [slugOrUrl], a slug or a series address on NovelUpdates. */
    fun openSeries(slugOrUrl: String) {
        val url = NovelUpdatesUrls.seriesUrl(slugOrUrl)
        val slug = NovelUpdatesUrls.slugFromUrl(url)
        requireOnline()
        synchronized(lock) {
            seriesJob?.cancel()
            mutable.update { it.copy(series = NuSeriesPage(slug)) }
            seriesJob = launch({ openSeries(slugOrUrl) }, { client.series(url) }) { result ->
                result.getOrNull()?.let(::remember)
                mutable.update { current ->
                    if (current.series?.slug != slug) return@update current
                    current.copy(series = result.fold(
                        { NuSeriesPage(slug, loading = false, series = it) },
                        { NuSeriesPage(slug, loading = false, error = message(it)) },
                    ))
                }
            }
        }
    }

    fun closeSeries() = synchronized(lock) {
        seriesJob?.cancel()
        mutable.update { it.copy(series = null) }
    }

    /** Saves a series, or refreshes the saved copy's title and cover. */
    fun saveBookmark(slug: String, url: String, title: String, coverUrl: String?) {
        require(NovelUpdatesUrls.isSeriesUrl(url) && NovelUpdatesUrls.slugFromUrl(url) == slug) { "This is not a NovelUpdates series" }
        require(title.isNotBlank()) { "This series has no title" }
        library.saveNuBookmark(NuBookmark(slug, url, title.trim(), coverUrl?.takeIf { it.startsWith("https://") }, clock()))
        reload()
    }

    fun removeBookmark(slug: String) {
        library.removeNuBookmark(slug)
        reload()
    }

    /** Pins [key] to a series; works offline and loads the series when online. */
    fun link(key: NovelKey, slug: String, title: String?) {
        checkVisible(key)
        val url = NovelUpdatesUrls.seriesUrl(slug)
        val clean = NovelUpdatesUrls.slugFromUrl(url)
        val pkg = if (key.sourceId == ANDROID_LOCAL_SOURCE_ID) ANDROID_LOCAL_PKG else pkgOf(key.sourceId)
        library.setNuLink(NuLink(key, clean, title?.trim()?.takeIf { it.isNotEmpty() }, pkg, clock()))
        reload()
        if (online()) loadBook(key, title.orEmpty()) else synchronized(lock) {
            bookJob?.cancel()
            mutable.update { it.copy(book = null) }
        }
    }

    fun unlink(key: NovelKey) {
        checkVisible(key)
        library.removeNuLink(key)
        synchronized(lock) {
            if (state.value.book?.key == key) {
                bookJob?.cancel()
                mutable.update { it.copy(book = null) }
            }
        }
        reload()
    }

    /**
     * Loads the NovelUpdates section of [key]: its linked series, or a match for [title] as Android's
     * `NovelUpdatesMatcher` finds one. A clear match is linked; several close ones are offered to choose from.
     */
    fun loadBook(key: NovelKey, title: String) {
        checkVisible(key)
        requireOnline()
        val linked = library.nuLink(key)
        require(linked != null || title.isNotBlank()) { "This novel has no title to look for" }
        synchronized(lock) {
            bookJob?.cancel()
            mutable.update { it.copy(book = NuBookInfo(key, NuMatchStatus.LOADING)) }
            val work: suspend () -> NuBookInfo = {
                if (linked != null) NuBookInfo(key, NuMatchStatus.MATCHED, series = client.series(linked.slug)) else match(key, title)
            }
            bookJob = launch({ loadBook(key, title) }, work) { result ->
                val info = result.getOrElse { NuBookInfo(key, NuMatchStatus.ERROR, error = message(it)) }
                info.series?.let(::remember)
                mutable.update { current -> if (current.book?.key == key) current.copy(book = info) else current }
            }
        }
    }

    /** The search of the link dialog. */
    fun searchForLink(query: String) {
        val term = query.trim()
        require(term.isNotEmpty()) { "Enter a title to search for" }
        requireOnline()
        synchronized(lock) {
            linkSearchJob?.cancel()
            mutable.update { it.copy(linkSearch = NuSearchState(term, loading = true)) }
            linkSearchJob = launch({ searchForLink(term) }, { client.search(term) }) { result ->
                mutable.update { current ->
                    if (current.linkSearch.query != term) return@update current
                    current.copy(linkSearch = result.fold(
                        { NuSearchState(term, results = it, searched = true) },
                        { NuSearchState(term, error = message(it), searched = true) },
                    ))
                }
            }
        }
    }

    private suspend fun match(key: NovelKey, title: String): NuBookInfo {
        val query = NuMatching.normalize(title)
        val scored = client.search(title).map { it to NuMatching.similarity(query, NuMatching.normalize(it.title)) }
            .sortedByDescending { it.second }
        val best = scored.firstOrNull() ?: return NuBookInfo(key, NuMatchStatus.NOT_FOUND)
        val runnerUp = scored.getOrNull(1)?.second ?: 0.0
        val candidates = scored.take(NuMatching.AMBIGUOUS_LIMIT).map { it.first }
        val ambiguous = NuBookInfo(key, NuMatchStatus.AMBIGUOUS, candidates = candidates)
        if (best.second >= NuMatching.STRONG && best.second - runnerUp >= NuMatching.GAP) {
            val series = try { client.series(best.first.slug) } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { return ambiguous }
            // Confirmed by the series' other names, NovelUpdates' best signal, before linking without asking.
            val named = (series.associatedNames + series.title).any { NuMatching.similarity(query, NuMatching.normalize(it)) >= NuMatching.STRONG }
            if (!named && best.second < NuMatching.VERY_STRONG) return ambiguous
            val pkg = if (key.sourceId == ANDROID_LOCAL_SOURCE_ID) ANDROID_LOCAL_PKG else pkgOf(key.sourceId)
            // Only while this lookup is still the novel's current one, and never over a link chosen meanwhile.
            val job = currentCoroutineContext()
            synchronized(lock) {
                job.ensureActive()
                if (library.nuLink(key) == null) library.setNuLink(NuLink(key, series.slug, series.title, pkg, clock()))
            }
            reload()
            return NuBookInfo(key, NuMatchStatus.MATCHED, series = series)
        }
        return if (best.second >= NuMatching.WEAK) ambiguous else NuBookInfo(key, NuMatchStatus.NOT_FOUND)
    }

    /** Keeps the saved copy and the link titles of a series that was just read up to date. */
    private fun remember(series: NuSeries) {
        val saved = state.value.bookmarks.firstOrNull { it.slug == series.slug }
        if (saved != null && (saved.title != series.title || (series.coverUrl != null && saved.coverUrl != series.coverUrl))) {
            runCatching { library.saveNuBookmark(saved.copy(title = series.title, coverUrl = series.coverUrl ?: saved.coverUrl)) }
        }
        library.nuLinks().filter { it.slug == series.slug && it.title != series.title }
            .forEach { runCatching { library.setNuLink(it.copy(title = series.title)) } }
        reload()
    }

    private fun <T> launch(retry: () -> Unit, work: suspend () -> T, publish: (Result<T>) -> Unit): Job = scope.launch {
        val result = try { Result.success(work()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // After Verify in browser, the same request runs again with the new cookies. Under the lock, so a
                // request failing as the service closes never raises a card whose retry points at a closed library.
                synchronized(lock) { if (!closed && isActive) challenges?.failed(failure) { runCatching(retry).isSuccess } }
                Result.failure(failure)
            }
        // A fetch that ignored cancellation can still return after close; it must not touch the closed library.
        synchronized(lock) { if (!closed && isActive) publish(result) }
    }

    private fun message(failure: Throwable): String = novelUpdatesFailureMessage(failure)

    /**
     * Cancels the requests in flight and waits for them to end, up to [closeWaitMs] for a fetch that ignores
     * cancellation. Once this returns nothing more is published or stored, so the library can be closed.
     */
    suspend fun closeAndJoin() {
        val job = scope.coroutineContext.job
        synchronized(lock) {
            closed = true
            job.cancel()
        }
        withTimeoutOrNull(closeWaitMs) { job.join() }
    }

    override fun close() = runBlocking { closeAndJoin() }

    private companion object {
        const val CLOSE_WAIT_MS = 1_000L
    }
}
