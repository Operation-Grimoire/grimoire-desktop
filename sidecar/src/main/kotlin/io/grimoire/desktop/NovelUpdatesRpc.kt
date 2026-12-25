package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import org.json.JSONArray
import org.json.JSONObject

/** The NovelUpdates daemon methods. Returns false for any other method. */
internal fun dispatchNovelUpdates(method: String, params: JSONObject, model: ReaderModel): Boolean {
    val nu = model.novelUpdates
    // The service refuses novels on locked hidden shelves itself, so a later retry is checked too.
    fun novel(): NovelKey = NovelKey(params.getString("sourceId").toLong(), params.getString("novelUrl"))
    when (method) {
        "showNovelUpdates" -> {
            val tab = params.optString("tab").takeIf { it.isNotEmpty() }
            if (tab != null) nu.showTab(NuTab.valueOf(tab))
            else nu.closeSeries()
            model.showNovelUpdates()
        }
        "nuSearch" -> nu.search(params.getString("query"))
        "nuOpenSeries" -> model.showNovelUpdatesSeries(params.getString("slug"))
        "nuCloseSeries" -> nu.closeSeries()
        "nuSaveBookmark" -> nu.saveBookmark(params.getString("slug"), params.getString("url"), params.getString("title"),
            params.optString("coverUrl").takeIf { it.isNotEmpty() && !params.isNull("coverUrl") })
        "nuRemoveBookmark" -> nu.removeBookmark(params.getString("slug"))
        "nuLink" -> nu.link(novel(), params.getString("slug"), params.optString("title").takeUnless { params.isNull("title") })
        "nuUnlink" -> nu.unlink(novel())
        "nuLoadBook" -> nu.loadBook(novel(), params.optString("title"))
        "nuSearchForLink" -> nu.searchForLink(params.getString("query"))
        else -> return false
    }
    return true
}

/** The window's NovelUpdates state; links and sections of novels on locked hidden shelves are left out. */
internal fun NovelUpdatesState.toJson(locked: Set<NovelKey>): JSONObject = JSONObject()
    .put("tab", tab.name)
    .put("search", search.toJson())
    .put("linkSearch", linkSearch.toJson())
    .put("series", series?.let { page ->
        JSONObject().put("slug", page.slug).put("loading", page.loading).put("error", page.error ?: JSONObject.NULL)
            .put("series", page.series?.toJson() ?: JSONObject.NULL)
    } ?: JSONObject.NULL)
    .put("bookmarks", JSONArray(bookmarks.map {
        JSONObject().put("slug", it.slug).put("url", it.url).put("title", it.title)
            .put("coverUrl", it.coverUrl ?: JSONObject.NULL).put("addedAt", it.addedAt)
    }))
    .put("links", JSONArray(links.filter { it.key !in locked }.map {
        JSONObject().put("sourceId", it.key.sourceId.toString()).put("novelUrl", it.key.url).put("slug", it.slug)
            .put("title", it.title ?: JSONObject.NULL).put("linkedAt", it.linkedAt)
    }))
    .put("book", book?.takeIf { it.key !in locked }?.let { info ->
        JSONObject().put("sourceId", info.key.sourceId.toString()).put("novelUrl", info.key.url)
            .put("status", info.status.name).put("error", info.error ?: JSONObject.NULL)
            .put("series", info.series?.toJson() ?: JSONObject.NULL)
            .put("candidates", JSONArray(info.candidates.map { it.toJson() }))
    } ?: JSONObject.NULL)

private fun NuSearchState.toJson(): JSONObject = JSONObject()
    .put("query", query).put("loading", loading).put("searched", searched).put("error", error ?: JSONObject.NULL)
    .put("results", JSONArray(results.map { it.toJson() }))

private fun Any?.orNull(): Any = this ?: JSONObject.NULL

internal fun NuSearchResult.toJson(): JSONObject = JSONObject()
    .put("title", title).put("slug", slug).put("url", url).put("coverUrl", coverUrl.orNull())
    .put("rating", rating?.toDouble().orNull()).put("language", language.orNull()).put("stats", stats.orNull())

internal fun NuSeries.toJson(): JSONObject = JSONObject()
    .put("slug", slug).put("url", url).put("title", title)
    .put("type", type.orNull()).put("language", language.orNull())
    .put("authors", JSONArray(authors)).put("artists", JSONArray(artists))
    .put("associatedNames", JSONArray(associatedNames))
    .put("description", description.orNull())
    .put("genres", JSONArray(genres)).put("tags", JSONArray(tags))
    .put("status", status.orNull()).put("year", year.orNull())
    .put("originalPublishers", JSONArray(originalPublishers)).put("englishPublishers", JSONArray(englishPublishers))
    .put("releaseFrequency", releaseFrequency.orNull())
    .put("licensed", licensed.orNull()).put("completelyTranslated", completelyTranslated.orNull())
    .put("readingListCount", readingListCount.orNull())
    .put("rating", rating?.toDouble().orNull()).put("ratingVotes", ratingVotes.orNull())
    .put("coverUrl", coverUrl.orNull())
    .put("recommendations", JSONArray(recommendations.map {
        JSONObject().put("title", it.title).put("url", it.url).put("slug", NovelUpdatesUrls.slugFromUrl(it.url))
            .put("coverUrl", it.coverUrl.orNull())
    }))
    .put("releases", JSONArray(releases.map {
        JSONObject().put("date", it.date).put("group", it.group).put("groupUrl", it.groupUrl.orNull()).put("chapter", it.chapter)
    }))
    .put("reviews", JSONArray(reviews.map {
        JSONObject().put("id", it.id).put("author", it.author).put("rating", it.rating.orNull()).put("date", it.date.orNull())
            .put("progress", it.progress.orNull()).put("body", it.body).put("likes", it.likes.orNull())
            .put("permalink", it.permalink.orNull())
    }))
    .put("reviewCount", reviewCount.orNull())
