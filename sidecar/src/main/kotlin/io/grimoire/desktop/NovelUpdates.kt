package io.grimoire.desktop

import java.net.URLEncoder

/**
 * NovelUpdates data, ported from Android's `data/novelupdates`. NovelUpdates has no API: everything is read
 * from its web pages ([NovelUpdatesParser]) through the shared source HTTP stack ([NovelUpdatesClient]).
 */

/** One hit from a NovelUpdates search. */
data class NuSearchResult(
    val title: String,
    val slug: String,
    val url: String,
    val coverUrl: String? = null,
    val rating: Float? = null,
    val language: String? = null,
    val stats: String? = null,
)

/** A "recommendation" link on a series page. */
data class NuRecommendation(val title: String, val url: String, val coverUrl: String? = null)

/** One user review on a series page. */
data class NuReview(
    val id: String,
    val author: String,
    val authorUrl: String? = null,
    val avatarUrl: String? = null,
    /** Filled stars, 0..5, or null when the reviewer left no score. */
    val rating: Int? = null,
    val date: String? = null,
    /** The reviewer's reading progress, such as "c200". */
    val progress: String? = null,
    val body: String,
    val likes: Int? = null,
    val permalink: String? = null,
)

/** One row of a series' Latest Release table. */
data class NuRelease(val date: String, val group: String, val groupUrl: String? = null, val chapter: String)

/** Everything read from one series page. */
data class NuSeries(
    val slug: String,
    val url: String,
    val title: String,
    val type: String? = null,
    val language: String? = null,
    val authors: List<String> = emptyList(),
    val artists: List<String> = emptyList(),
    val associatedNames: List<String> = emptyList(),
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    /** Status in the country of origin, one entry per line. */
    val status: String? = null,
    val year: String? = null,
    val originalPublishers: List<String> = emptyList(),
    val englishPublishers: List<String> = emptyList(),
    val releaseFrequency: String? = null,
    val licensed: Boolean? = null,
    val completelyTranslated: Boolean? = null,
    val readingListCount: Int? = null,
    val rating: Float? = null,
    val ratingVotes: Int? = null,
    val coverUrl: String? = null,
    val recommendations: List<NuRecommendation> = emptyList(),
    val releases: List<NuRelease> = emptyList(),
    /** NovelUpdates' internal series id, read from review permalinks. */
    val sid: String? = null,
    val reviews: List<NuReview> = emptyList(),
    val reviewCount: Int? = null,
    val reviewPageCount: Int = 1,
)

/** NovelUpdates addresses, as Android's `NovelUpdatesEndpoints`. */
internal object NovelUpdatesUrls {
    const val BASE_URL = "https://www.novelupdates.com"
    const val SITE = "novelupdates.com"

    fun searchUrl(query: String): String = "$BASE_URL/series-finder/?sf=1&sh=${URLEncoder.encode(query, "UTF-8")}"

    /** The page of [slugOrUrl]: a bare slug, or a series address on NovelUpdates itself. */
    fun seriesUrl(slugOrUrl: String): String {
        val s = slugOrUrl.trim()
        if (s.startsWith("http")) {
            require(isSeriesUrl(s)) { "This is not a NovelUpdates series address" }
            return s
        }
        val slug = s.trim('/')
        require(SLUG.matches(slug)) { "This is not a NovelUpdates series" }
        return "$BASE_URL/series/$slug/"
    }

    /** True for an https address of a series page on novelupdates.com. */
    fun isSeriesUrl(url: String): Boolean {
        val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase() ?: return false
        return parsed.scheme.equals("https", true) && (host == SITE || host == "www.$SITE") &&
            parsed.path.orEmpty().startsWith("/series/") && SLUG.matches(slugFromUrl(url))
    }

    /** The `{slug}` of a `.../series/{slug}/` address, or the input without slashes. */
    fun slugFromUrl(url: String): String {
        val marker = "/series/"
        val idx = url.indexOf(marker)
        if (idx < 0) return url.trim('/')
        return url.substring(idx + marker.length).trim('/').substringBefore('/').substringBefore('?')
    }

    private val SLUG = Regex("""[A-Za-z0-9%._~-]+""")
}

private const val MAX_VARIANTS = 7
private val PAREN = Regex("""\(.*?\)""")
private val WS = Regex("""\s+""")
private val LEADING_ARTICLE = Regex("""^(the|a|an)\s+""", RegexOption.IGNORE_CASE)

/**
 * Search queries for a title, most specific first, as Android's `searchVariants`. NovelUpdates matches its
 * search text as one contiguous piece of the title, so simpler forms find titles a source spells differently.
 */
internal fun nuSearchVariants(raw: String): List<String> {
    val t = raw.trim()
    if (t.isEmpty()) return emptyList()
    val noParen = t.replace(PAREN, " ").replace(WS, " ").trim()
    val beforeColon = noParen.substringBefore(':').trim()
    val out = LinkedHashSet<String>()
    fun add(s: String) {
        val v = s.trim()
        if (v.length >= 3) out.add(v)
    }
    add(t)
    add(noParen)
    add(beforeColon)
    add(beforeColon.replace(LEADING_ARTICLE, ""))
    val words = noParen.replace(LEADING_ARTICLE, "").split(WS).filter { it.isNotBlank() }
    for (k in minOf(8, words.size) downTo 3) add(words.take(k).joinToString(" "))
    return out.toList().take(MAX_VARIANTS)
}

/** Title scoring of Android's `NovelUpdatesMatcher`. */
internal object NuMatching {
    const val VERY_STRONG = 0.97
    const val STRONG = 0.85
    const val GAP = 0.08
    const val WEAK = 0.45
    const val AMBIGUOUS_LIMIT = 8

    fun normalize(raw: String): String = raw
        .lowercase()
        .replace(Regex("""\(.*?\)"""), " ")
        .replace(Regex("""[^a-z0-9 ]"""), " ")
        .replace(Regex("""\b(the|a|an|novel|wn|ln|web|light)\b"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    /** Normalized Levenshtein similarity in 0.0..1.0. */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, curr.size)
        }
        return 1.0 - prev[b.length].toDouble() / maxOf(a.length, b.length)
    }
}
