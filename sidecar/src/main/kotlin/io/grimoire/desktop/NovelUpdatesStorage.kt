package io.grimoire.desktop

import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import org.json.JSONArray
import org.json.JSONObject

/**
 * A saved NovelUpdates series, Android's `NuBookmarkEntity`: a "read it later" pointer kept apart from the library.
 * [extra] holds fields a newer Android may have written, so they go back out in the next backup.
 */
data class NuBookmark(
    val slug: String,
    val url: String,
    val title: String,
    val coverUrl: String?,
    val addedAt: Long,
    internal val extra: JSONObject = JSONObject(),
)

/** A library novel pinned to a NovelUpdates series, Android's manual link. [pkg] names the source's extension. */
data class NuLink(
    val key: NovelKey,
    val slug: String,
    val title: String? = null,
    val pkg: String? = null,
    val linkedAt: Long = 0L,
)

internal fun NuBookmark.toJson(): JSONObject = JSONObject(extra.toMap())
    .put("slug", slug)
    .put("url", url)
    .put("title", title)
    .put("coverUrl", coverUrl ?: JSONObject.NULL)
    .put("addedAt", addedAt)

/** Reads a stored entry that [restorableNuBookmarks] accepted. */
internal fun nuBookmarkOf(json: JSONObject): NuBookmark = NuBookmark(
    json.getString("slug"),
    json.getString("url"),
    json.getString("title"),
    json.optString("coverUrl").takeUnless { json.isNull("coverUrl") || it.isEmpty() },
    json.getLong("addedAt"),
    JSONObject(json.toMap()).apply { listOf("slug", "url", "title", "coverUrl", "addedAt").forEach(::remove) },
)

/**
 * Saves [bookmark] in [stored], newest first. Saving a series that is already there refreshes its title, address
 * and cover and keeps when it was first saved and any fields Desktop does not know.
 */
internal fun upsertNuBookmark(stored: List<JSONObject>, bookmark: NuBookmark): List<JSONObject> {
    val previous = stored.firstOrNull { it.optString("slug") == bookmark.slug }?.let(::nuBookmarkOf)
    val saved = previous?.copy(url = bookmark.url, title = bookmark.title, coverUrl = bookmark.coverUrl ?: previous.coverUrl)
        ?: bookmark
    return mergeNuBookmarks(stored, listOf(saved.toJson()))
}

internal fun encodeNuLinks(links: Collection<NuLink>): String = JSONArray(links.map {
    JSONObject()
        .put("sourceId", it.key.sourceId)
        .put("url", it.key.url)
        .put("slug", it.slug)
        .put("title", it.title ?: JSONObject.NULL)
        .put("pkg", it.pkg ?: JSONObject.NULL)
        .put("linkedAt", it.linkedAt)
}).toString()

/** Stored links; an entry that cannot be read is left out instead of losing the rest. */
internal fun decodeNuLinks(text: String?): List<NuLink> {
    val array = text?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
    return (0 until array.length()).mapNotNull { i ->
        val o = array.optJSONObject(i) ?: return@mapNotNull null
        val url = o.opt("url") as? String ?: return@mapNotNull null
        val slug = (o.opt("slug") as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val sourceId = (o.opt("sourceId") as? Number)?.toLong() ?: return@mapNotNull null
        NuLink(NovelKey(sourceId, url), slug, o.optString("title").takeUnless { o.isNull("title") || it.isEmpty() },
            o.optString("pkg").takeUnless { o.isNull("pkg") || it.isEmpty() }, o.optLong("linkedAt"))
    }.associateBy { it.key }.values.toList()
}

/** One link per novel; an [incoming] link replaces a stored one, as Android's restore replaces the preference. */
internal fun mergeNuLinks(stored: List<NuLink>, incoming: List<NuLink>): List<NuLink> =
    (stored + incoming).associateBy { it.key }.values.toList()

/** Android's preference holding manual links (`NovelUpdatesPreferences.manualLinks`). */
internal const val ANDROID_NU_LINKS_PREFERENCE = "novelupdates_manual_links"
/** Android's package name for imported books, whose source id is [ANDROID_LOCAL_SOURCE_ID]. */
internal const val ANDROID_LOCAL_PKG = "local"
private const val PAIR_SEP = "\u0001"
private const val ENTRY_SEP = "\u0002"

/**
 * Reads Android's manual links, `pkg|novelUrl` to slug joined with control characters, into links of the novels
 * they name. A source's id is derived from its package, as Android and Desktop both do.
 */
internal fun decodeAndroidNuLinks(value: String): List<NuLink> {
    if (value.isBlank()) return emptyList()
    return value.split(ENTRY_SEP).mapNotNull { line ->
        val parts = line.split(PAIR_SEP)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return@mapNotNull null
        val pkg = parts[0].substringBefore('|', "")
        val url = parts[0].substringAfter('|', "")
        if (pkg.isEmpty() || url.isEmpty()) return@mapNotNull null
        val sourceId = if (pkg == ANDROID_LOCAL_PKG) ANDROID_LOCAL_SOURCE_ID else sourceIdFor(pkg)
        NuLink(NovelKey(sourceId, url), parts[1], pkg = pkg)
    }.associateBy { it.key }.values.toList()
}

/**
 * Writes links the way Android stores them. A link is written only when its extension package is known
 * ([pkgOf] for a link made before that was recorded), because Android keys links by package.
 */
internal fun encodeAndroidNuLinks(links: List<NuLink>, pkgOf: (Long) -> String? = { null }): String? {
    val entries = links.mapNotNull { link ->
        val pkg = link.pkg ?: if (link.key.sourceId == ANDROID_LOCAL_SOURCE_ID) ANDROID_LOCAL_PKG else pkgOf(link.key.sourceId)
        if (pkg == null || listOf(pkg, link.key.url, link.slug).any { PAIR_SEP in it || ENTRY_SEP in it }) return@mapNotNull null
        "$pkg|${link.key.url}$PAIR_SEP${link.slug}"
    }
    return entries.takeIf { it.isNotEmpty() }?.joinToString(ENTRY_SEP)
}
