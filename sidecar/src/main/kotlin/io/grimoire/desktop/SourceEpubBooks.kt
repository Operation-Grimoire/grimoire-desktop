package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel

/**
 * The URL of chapter [index] (from 0, in reading order) of a book an
 * [io.grimoire.api.source.epub.EpubSource] delivered: `<novel URL>/<index>`, as Android stores it, so a
 * chapter read on one device is the same chapter on the other.
 */
internal fun sourceEpubChapterUrl(novelUrl: String, index: Int): String = "$novelUrl/$index"

/** The chapter list of the delivered book [chapters] make up. */
internal fun sourceEpubChapters(novelUrl: String, chapters: List<ImportedChapter>): List<Chapter> =
    chapters.mapIndexed { index, chapter ->
        Chapter(sourceEpubChapterUrl(novelUrl, index), chapter.title, 0L, (index + 1).toFloat())
    }

/** [novel] with what its file says: the title, author and language it has, and its cover where the source shows none. */
internal fun withEpubDetails(novel: Novel, epub: Novel): Novel = novel.copy(
    title = epub.title.ifBlank { novel.title },
    author = epub.author?.takeIf(String::isNotBlank) ?: novel.author,
    language = epub.language.takeIf { it != Language.UNKNOWN } ?: novel.language,
    thumbnailUrl = novel.thumbnailUrl?.takeIf(String::isNotBlank) ?: epub.thumbnailUrl,
)

/**
 * Android's `matchPreviousBookChapters`: for each chapter of a book downloaded again ([titles], in reading
 * order), the stored chapter it takes its state from, or null. Its URL is only its place, and a new edition
 * shifts places, so a title that is unique on both sides matches first; place matches only when the book has
 * as many chapters as before. Each stored chapter is taken at most once.
 */
internal fun matchPreviousBookChapters(previous: List<Chapter>, titles: List<String>): List<Chapter?> {
    if (previous.isEmpty()) return List(titles.size) { null }
    val ordered = previous.sortedBy { it.chapterNumber }
    val result = arrayOfNulls<Chapter>(titles.size)
    val claimed = BooleanArray(ordered.size)
    val byTitle = ordered.indices.filter { ordered[it].name.isNotBlank() }
        .groupBy { ordered[it].name.trim() }.filterValues { it.size == 1 }.mapValues { it.value.single() }
    val titleCounts = titles.groupingBy { it.trim() }.eachCount()
    titles.forEachIndexed { i, raw ->
        val title = raw.trim()
        if (title.isEmpty() || titleCounts[title] != 1) return@forEachIndexed
        val at = byTitle[title]?.takeUnless { claimed[it] } ?: return@forEachIndexed
        result[i] = ordered[at]
        claimed[at] = true
    }
    if (ordered.size == titles.size) {
        for (i in titles.indices) if (result[i] == null && !claimed[i]) {
            result[i] = ordered[i]
            claimed[i] = true
        }
    }
    return result.toList()
}
