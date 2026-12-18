package io.grimoire.desktop

import io.grimoire.api.source.Source
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.api.source.http.HttpSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The website behind a source, for the source browser (login, Cloudflare) and Clear cookies. A mirrored source moves to
 * another mirror while it runs, so this is read from the live source each time the window's state is built (see
 * [refreshSourceWebs]), never kept from when the source loaded.
 */
data class SourceWeb(
    val baseUrl: String,
    /** Registrable domain whose cookies belong to this source, e.g. `example.com`. */
    val site: String,
    /** Set when the source supports signing in ([WebViewLoginSource]). */
    val loginUrl: String? = null,
    /** Reaching a URL containing this ends the login; null means the user closes the browser. */
    val loginSuccessUrl: String? = null,
    /**
     * Other registrable domains of the same source, most-preferred first and without [site]: the mirrors a
     * [MultiHostSource] declares, and a site the source's requests were recently redirected to. A sign-in or a
     * browser check on any of them belongs to this source.
     */
    val mirrorSites: List<String> = emptyList(),
) {
    /** [site] first, then [mirrorSites]: every site whose cookies belong to this source. */
    val sites: List<String> get() = listOf(site) + mirrorSites
}

/** At most this many sites per source, the source browser's own cap (`MAX_SITES` in `source_browser.rs`). */
internal const val MAX_SOURCE_SITES = 8

/**
 * Reads [source]'s website. Extension getters can fail; such a source simply has no website here. [extraSites] gives
 * the source's other known sites for its current site: where a sign-in ended and where its requests were recently
 * redirected (see [BrowserChallenges.redirectedSites]). Declared mirrors come first, then those, [MAX_SOURCE_SITES] in all.
 */
fun sourceWeb(source: Source, extraSites: (String) -> List<String> = { emptyList() }): SourceWeb? {
    val web = sourceWebOf(source) ?: return null
    val declared = (source as? MultiHostSource)?.let { multi -> guarded { multi.hosts }.orEmpty().mapNotNull { siteOf(it) } }.orEmpty()
    val known = extraSites(web.site).filterNot(::isIdentityProviderSite)
    val mirrors = (declared + known).filter { it != web.site }.distinct().take(MAX_SOURCE_SITES - 1)
    return if (mirrors.isEmpty()) web else web.copy(mirrorSites = mirrors)
}

/**
 * [sources] with each website read again from the live source ([lookup] finds it), so a mirrored source that rotated
 * to another mirror opens and signs in on that one. A source that is no longer loaded keeps what it had. [extraSites]
 * gives a source's other known sites by source id and current site.
 */
internal fun refreshSourceWebs(
    sources: List<BrowseSource>,
    lookup: (Long) -> Source?,
    extraSites: (Long, String) -> List<String> = { _, _ -> emptyList() },
): List<BrowseSource> = sources.map { browse ->
    val live = lookup(browse.sourceId) ?: return@map browse
    val web = sourceWeb(live) { site -> extraSites(browse.sourceId, site) }
    if (web == browse.web) browse else browse.copy(web = web)
}

private fun sourceWebOf(source: Source): SourceWeb? {
    val declared = guarded { (source as? HttpSource)?.baseUrl }
        ?: guarded { source.javaClass.getAnnotation(SourceInfo::class.java)?.baseUrl }
    val base = webUrl(declared) ?: return null
    val login = source as? WebViewLoginSource
    return SourceWeb(
        baseUrl = base,
        site = siteOf(base) ?: return null,
        loginUrl = login?.let { webUrl(guarded { it.loginUrl }) },
        loginSuccessUrl = login?.let { guarded { it.loginSuccessUrl } }?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 },
    )
}

/** A leading URL scheme, so `epub:` and `javascript:` addresses are never taken for a path on the source's site. */
private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

/**
 * The page on [web]'s site for a stored novel or chapter [url]. Most sources store a path, which belongs after the base
 * URL, exactly as `HttpSource.resolveUrl` joins them. Null for imported books, for addresses that are not http(s), and
 * for a path whose source is not installed.
 */
internal fun sourcePageUrl(sourceId: Long, url: String, web: SourceWeb?): String? {
    val path = url.trim()
    if (sourceId == ANDROID_LOCAL_SOURCE_ID || path.isEmpty()) return null
    if (SCHEME.containsMatchIn(path)) return webUrl(path)
    val base = web?.baseUrl ?: return null
    if (path.startsWith("//")) return webUrl("${base.substringBefore("//")}$path")
    return webUrl("${base.trimEnd('/')}/${path.trimStart('/')}")
}

/** The open novel's page. */
internal fun ReaderState.bookWebUrl(): String? = book?.let { sourcePageUrl(it.key.sourceId, it.key.url, sourceOf(it)?.web) }

/**
 * The open chapter's page. A whole-book source's chapters have no page of their own, so theirs is the novel's. Without
 * the source installed, a chapter address made as [sourceEpubChapterUrl] makes them is taken for such a chapter.
 */
internal fun ReaderState.chapterWebUrl(): String? {
    val book = book ?: return null
    val url = chapter?.url ?: return null
    val source = sourceOf(book)
    val wholeBook = source?.epub
        ?: url.substringAfterLast('/').toIntOrNull()?.let { url == sourceEpubChapterUrl(book.key.url, it) } ?: false
    return if (wholeBook) bookWebUrl() else sourcePageUrl(book.key.sourceId, url, source?.web)
}

private fun ReaderState.sourceOf(book: SavedBook): BrowseSource? = sources.firstOrNull { it.sourceId == book.key.sourceId }

private fun webUrl(value: String?): String? {
    val url = value?.trim()?.toHttpUrlOrNull() ?: return null
    return url.toString().takeIf { it.length <= 2048 }
}

private inline fun <T> guarded(read: () -> T?): T? = try {
    read()
} catch (fatal: VirtualMachineError) {
    throw fatal
} catch (_: Throwable) {
    null
}

/**
 * The sites to remember for a source whose requests to [site] were redirected to [hosts] (hosts or sites): each one's
 * registrable domain, never a sign-in provider's, newest first ahead of [known], at most [MAX_SOURCE_SITES].
 */
internal fun learnedMirrorSites(known: List<String>, hosts: List<String>, site: String?): List<String> {
    val learned = hosts.asSequence().take(MAX_SOURCE_SITES * 2).mapNotNull { host -> siteOf("https://${host.trim()}/") }
        .filter { it != site && !isIdentityProviderSite(it) }.toList()
    return (learned + known).distinct().take(MAX_SOURCE_SITES)
}
