package io.grimoire.desktop

import io.grimoire.api.source.Source
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.api.source.http.HttpSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The website behind a source, for the source browser (login, Cloudflare) and Clear cookies. */
data class SourceWeb(
    val baseUrl: String,
    /** Registrable domain whose cookies belong to this source, e.g. `example.com`. */
    val site: String,
    /** Set when the source supports signing in ([WebViewLoginSource]). */
    val loginUrl: String? = null,
    /** Reaching a URL containing this ends the login; null means the user closes the browser. */
    val loginSuccessUrl: String? = null,
)

/** Reads [source]'s website. Extension getters can fail; such a source simply has no website here. */
fun sourceWeb(source: Source): SourceWeb? {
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
