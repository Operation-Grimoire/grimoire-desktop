package io.grimoire.desktop

import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.Source
import io.grimoire.api.source.feature.LatestSource
import io.grimoire.api.source.feature.PopularSource
import io.grimoire.api.source.feature.SearchSource
import java.io.IOException

enum class BrowseMode(val label: String) { POPULAR("Popular"), LATEST("Latest"), SEARCH("Search") }

/** What went wrong at a source, so the client can offer the fix: a browser check is verified, the rest are tried again. */
enum class SourceFailureKind { BROWSER_CHECK, TIMEOUT, UNREACHABLE, NO_CHAPTERS, UNREADABLE, FAILED }

/** A source delivered a book file that cannot be read. */
internal class UnreadableBookFile(cause: Throwable) : Exception(cause)

/** [url] is the page a browser check is on. [detail] is what the source itself says is wrong, such as a used-up quota. */
data class SourceFailure(val kind: SourceFailureKind, val url: String? = null, val detail: String? = null)

/** The message of an exception class the extension declares itself, which it words for the reader ("Sign in to …"). */
private fun sourceMessage(failure: Throwable): String? {
    val host = setOf(null, ClassLoader.getPlatformClassLoader(), SourceFailure::class.java.classLoader)
    return generateSequence(failure) { it.cause }.take(8).firstOrNull { it.javaClass.classLoader !in host }
        ?.let(SourceSettings::readableMessage)
}

/**
 * Whether the network failed, rather than a source refusing what a site answered (an HTTP error, a blocked mirror).
 * Both are IOExceptions, so what tells them apart is who threw the first one: the source's own code, which this
 * class loader cannot see, or the host and its HTTP client.
 */
private fun neverAnswered(failure: Throwable): Boolean {
    val first = generateSequence(failure) { it.cause }.take(8).filterIsInstance<IOException>().lastOrNull() ?: return false
    val thrower = first.stackTrace.firstOrNull()?.className ?: return true
    return runCatching { Class.forName(thrower, false, SourceFailure::class.java.classLoader) }.isSuccess
}

/** Classifies [failure], and takes a browser check over from [challenges]: whoever asked offers it in place. */
internal fun sourceFailure(failure: Throwable, challenges: BrowserChallenges?): SourceFailure {
    val check = browserCheckOf(failure)
    val detail = sourceMessage(failure)
    return when {
        check != null -> SourceFailure(SourceFailureKind.BROWSER_CHECK, challenges?.takeOver(check) ?: check.url)
        failure is UnreadableBookFile -> SourceFailure(SourceFailureKind.UNREADABLE)
        detail != null -> SourceFailure(SourceFailureKind.FAILED, detail = detail)
        neverAnswered(failure) -> SourceFailure(SourceFailureKind.UNREACHABLE)
        else -> SourceFailure(SourceFailureKind.FAILED)
    }
}

/** [failure] says why there is an [error], for a client that offers a fix. */
data class SourceSearchResult(
    val source: BrowseSource,
    val novels: List<Novel>,
    val error: String? = null,
    val failure: SourceFailure? = null,
)

data class GlobalSearch(
    val query: String = "",
    val results: List<SourceSearchResult> = emptyList(),
    val pending: Int = 0,
    /** Searchable sources left out because they are outside the saved content languages. */
    val skipped: Int = 0,
    /** The content languages this search ran with, so the client can rerun it when they change. */
    val languages: List<String> = emptyList(),
)

/** The catalog listings a source offers, in display order. */
internal fun browseModes(source: Source): List<BrowseMode> = listOfNotNull(
    BrowseMode.POPULAR.takeIf { source is PopularSource },
    BrowseMode.LATEST.takeIf { source is LatestSource },
    BrowseMode.SEARCH.takeIf { source is SearchSource },
)

/** One catalog page. A search with [filters] may have a blank query. */
internal suspend fun catalogPage(
    source: Source, mode: BrowseMode, query: String, page: Int, filters: List<Filter<*>> = emptyList(),
): List<Novel> = when (mode) {
    BrowseMode.POPULAR -> (source as? PopularSource ?: error("This source has no popular list")).getPopularNovels(page)
    BrowseMode.LATEST -> (source as? LatestSource ?: error("This source has no latest list")).getLatestUpdates(page)
    BrowseMode.SEARCH -> {
        require(query.isNotBlank() || filters.isNotEmpty()) { "Enter a title to search for" }
        (source as? SearchSource ?: error("This source cannot search")).searchNovels(query, page, filters)
    }
}

internal data class CatalogListing(val novels: List<Novel>, val hasMore: Boolean)

/**
 * Appends a page without duplicate URLs; a source may repeat titles within or across pages.
 * Paging stops when a page adds nothing new.
 */
internal fun mergeCatalog(existing: List<Novel>, page: List<Novel>): CatalogListing {
    val merged = (existing + page).distinctBy { it.url }
    return CatalogListing(merged, merged.size > existing.size)
}
