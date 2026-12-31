package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel

/**
 * The URL that earlier versions gave chapter [index] (from 0, in reading order) of a book an
 * [io.grimoire.api.source.epub.EpubSource] delivered: `<novel URL>/<index>`. A book whose file cannot be read
 * by the shared rule keeps it ([readSourceBook]).
 */
internal fun sourceEpubChapterUrl(novelUrl: String, index: Int): String = "$novelUrl/$index"

/** The chapter list of the delivered book [chapters] make up. */
internal fun sourceEpubChapters(novelUrl: String, chapters: List<ImportedChapter>, addresses: SourceAddresses? = null): List<Chapter> =
    chapters.mapIndexed { index, chapter ->
        Chapter(addresses?.addresses?.get(index) ?: sourceEpubChapterUrl(novelUrl, index), chapter.title, 0L, (index + 1).toFloat())
    }

/** Whether [url] is the address of a chapter of a book that came as one file: by that file, or a number of an earlier version. */
internal fun isSourceEpubChapter(novelUrl: String, url: String): Boolean = hasLastingAddress(url) || sourceChapterPlace(novelUrl, url) != null || chapterPlaceOf(url) != null

/** [novel] with what its file says: the title, author and language it has, and its cover where the source shows none. */
internal fun withEpubDetails(novel: Novel, epub: Novel): Novel = novel.copy(
    title = epub.title.ifBlank { novel.title },
    author = epub.author?.takeIf(String::isNotBlank) ?: novel.author,
    language = epub.language.takeIf { it != Language.UNKNOWN } ?: novel.language,
    thumbnailUrl = novel.thumbnailUrl?.takeIf(String::isNotBlank) ?: epub.thumbnailUrl,
)
