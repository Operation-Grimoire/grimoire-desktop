package io.grimoire.desktop

import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.Source
import io.grimoire.api.source.feature.LatestSource
import io.grimoire.api.source.feature.PopularSource
import io.grimoire.api.source.feature.SearchSource

enum class BrowseMode(val label: String) { POPULAR("Popular"), LATEST("Latest"), SEARCH("Search") }

data class SourceSearchResult(val source: BrowseSource, val novels: List<Novel>, val error: String? = null)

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
