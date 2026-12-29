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
