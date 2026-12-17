package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.Source
import io.grimoire.api.source.web.ChapterListSource
import io.grimoire.api.source.web.CursorPaginatedSource
import io.grimoire.api.source.web.PaginatedSource
import io.grimoire.api.source.web.getAllChapters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/**
 * How many chapter-list pages one novel may have. A source whose pagination misbehaves (a stop page that
 * never comes, or chapter URLs that differ on every page) would otherwise walk until memory runs out.
 * Android's `MAX_CHAPTER_PAGES`; no real novel comes near it.
 */
internal const val MAX_CHAPTER_PAGES = 1_000

/** The pause before an empty page is asked again, so a site that throttles has a moment to recover. */
internal const val PAGE_RETRY_DELAY_MS = 1_000L

/** Pages fetched at once when the reader opens a novel; a library update asks for fewer ([UPDATE_PAGE_WINDOW]). */
internal const val OPEN_PAGE_WINDOW = 4
internal const val UPDATE_PAGE_WINDOW = 2

/**
 * A chapter-list page came back empty, or with nothing new, where the list provably goes on: inside the
 * page count the source declared, or before a page that has chapters. It is a passing failure of the
 * source (a throttle page, a hiccup), never the end of the list, so the stored chapters stay as they are.
 */
internal class TruncatedChapterListException(page: Int) :
    IllegalStateException("Chapter list page $page returned no chapters but the list continues past it")

/** Whether this app can read [source]'s chapter list: one of the three chapter-list capabilities. */
internal fun hasChapterList(source: Source?): Boolean =
    source is ChapterListSource || source is CursorPaginatedSource || source is PaginatedSource

/**
 * The whole chapter list of [novel], as Android's `fetchAllChapters` reads it. [window] is how many
 * [PaginatedSource] pages are fetched at once; a cursor walk is one page at a time by nature.
 */
internal suspend fun sourceChapters(source: Source, novel: Novel, window: Int = OPEN_PAGE_WINDOW): List<Chapter> = when (source) {
    is CursorPaginatedSource -> source.getAllChapters(novel, MAX_CHAPTER_PAGES)
    is PaginatedSource -> paginatedChapters(source, novel, window)
    is ChapterListSource -> source.getChapterList(novel)
    else -> error("This source's chapter list is unsupported")
}

/**
 * Walks a [PaginatedSource] from page 1, [window] pages at a time, keeping the first chapter for each URL.
 *
 * With a declared page count ([PaginatedSource.getPageCount]) exactly those pages are read, and an empty
 * page among them is asked once more and then fails. Without one the walk ends at the first page that is
 * still empty, or has nothing new, when asked again; if a later page of the same window has chapters the
 * walk fails instead of returning a shortened list. Either way it stops at [maxPages]. A count that throws
 * or is not positive is no count. Cancellation stops the walk between and inside pages.
 */
internal suspend fun paginatedChapters(
    source: PaginatedSource,
    novel: Novel,
    window: Int = OPEN_PAGE_WINDOW,
    maxPages: Int = MAX_CHAPTER_PAGES,
    retryDelayMs: Long = PAGE_RETRY_DELAY_MS,
): List<Chapter> {
    require(window > 0 && maxPages > 0)
    val declared = try {
        source.getPageCount(novel)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        null
    }?.takeIf { it > 0 }?.coerceAtMost(maxPages)
    val last = declared ?: maxPages
    val all = mutableListOf<Chapter>()
    val seen = HashSet<String>()
    fun fresh(page: List<Chapter>) = page.filter { it.url !in seen }.distinctBy { it.url }
    var start = 1
    while (start <= last) {
        val pages = (start..minOf(start + window - 1, last)).toList()
        val batches = coroutineScope { pages.map { page -> async { source.getChapterList(novel, page) } }.awaitAll() }
        for (i in batches.indices) {
            var found = fresh(batches[i])
            if (found.isEmpty()) {
                if (retryDelayMs > 0) delay(retryDelayMs)
                found = fresh(source.getChapterList(novel, pages[i]))
            }
            if (found.isEmpty()) {
                // The source said this page exists, so empty is a failure, never the end.
                if (declared != null) throw TruncatedChapterListException(pages[i])
                if ((i + 1 until batches.size).any { j -> batches[j].any { it.url !in seen } }) {
                    throw TruncatedChapterListException(pages[i])
                }
                return all
            }
            found.forEach { seen += it.url }
            all += found
        }
        start += window
    }
    return all
}
