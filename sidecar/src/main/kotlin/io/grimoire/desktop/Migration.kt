package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.Source
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.reading.NovelKey

/** The target of a migration as its source describes it, compared with the copy in the library. */
data class MigrationPreview(
    val sourceKey: NovelKey,
    val targetSourceId: Long,
    val targetSourceName: String,
    val targetNovel: Novel,
    val targetChapters: List<Chapter>,
    /** The current copy's chapters that this one also has, by URL ([matchMigratedChapters]). */
    val chapterMatches: Map<String, String>,
    val sourceReadCount: Int,
    val matchedReadCount: Int,
    val sourceUpdatedAt: Long? = null,
    val targetUpdatedAt: Long? = null,
    val sourceNextChapter: String? = null,
    val targetNextChapter: String? = null,
    /** Where reading starts when nothing is carried over. */
    val targetFirstChapter: String? = null,
    /** The chapter names have next to nothing in common, so this may be another novel. */
    val namesDiffer: Boolean = false,
    /** What to ask the source for the file with, when the target is a whole book whose chapters only its file tells. */
    val toDownload: Novel? = null,
    /** The target's file, downloaded to compare it. Migrating stores it, so it is not downloaded twice. */
    val file: SourceBookFile? = null,
)

/** A whole book as its source delivered it. Compared by identity: it holds the text of every chapter. */
class SourceBookFile internal constructor(
    internal val epub: Novel,
    internal val chapters: List<ImportedChapter>,
    internal val path: java.nio.file.Path,
    internal val account: String?,
    internal val addresses: SourceAddresses? = null,
) : AutoCloseable {
    internal val hash = java.nio.file.Files.newInputStream(path).use(io.grimoire.reading.sync.LocalBooks::sha256)
    override fun close() { java.nio.file.Files.deleteIfExists(path) }
}

data class MigrationState(
    val sourceKey: NovelKey,
    val query: String,
    /** The sources this novel can move to, whether or not they were asked. */
    val candidates: List<BrowseSource> = emptyList(),
    /** The [candidates] asked only when they are selected: whole-book sources, for a novel that is not a whole book. */
    val optional: Set<Long> = emptySet(),
    /** Asked and not answered yet, also when a source is tried again. */
    val searching: Set<Long> = emptySet(),
    /** In the order the sources answered, so no match moves while others still load. */
    val results: List<SourceSearchResult> = emptyList(),
    val previewLoading: Boolean = false,
    val preview: MigrationPreview? = null,
    /** Why the target could not be loaded. */
    val previewFailure: SourceFailure? = null,
) {
    val pending: Int get() = searching.size

    fun answered(result: SourceSearchResult) = copy(
        searching = searching - result.source.sourceId,
        results = results.filterNot { it.source.sourceId == result.source.sourceId } + result,
    )
}

/** Whether a novel can move to [source]: it can be searched, and it lists chapters or delivers whole books. */
internal fun canMigrateTo(source: Source?): Boolean = source is SearchSource && (hasChapterList(source) || source is EpubSource)

/**
 * Which of [candidates] are asked only when they are selected. A novel read chapter by chapter seldom has a whole-book
 * copy and their mirrors often fail, so they wait, unless there is nothing else to ask.
 */
internal fun optionalCandidates(candidates: List<BrowseSource>, wholeBook: Boolean): Set<Long> =
    if (wholeBook || candidates.all { it.epub }) emptySet() else candidates.filter { it.epub }.mapTo(HashSet()) { it.sourceId }

/** Whether [book] came as one file. Without its [source] installed, its chapter addresses tell. */
internal fun isWholeBook(book: SavedBook, source: Source?): Boolean =
    if (source != null) source is EpubSource
    else book.chapters.isNotEmpty() && (book.chapters.all { hasLastingAddress(it.url) || chapterPlaceOf(it.url) != null } ||
        book.chapters.withIndex().all { (i, chapter) -> chapter.url == sourceEpubChapterUrl(book.key.url, i) })

/** Whether a search result is the book being moved itself, also when an older desktop stored its address in full. */
internal fun isSameBook(book: NovelKey, sourceId: Long, url: String): Boolean = book.sourceId == sourceId &&
    (book.url == url || isAbsoluteSpellingOf(book.url, url) || isAbsoluteSpellingOf(url, book.url))

/** What [LocalLibrary.migrateBook] stores for the new copy, and what it takes over from the current one. */
internal data class BookMigration(
    val from: NovelKey,
    val to: NovelKey,
    val novel: Novel,
    val chapters: List<Chapter>,
    val chapterMatches: Map<String, String>,
    val targetPackage: String?,
    val carryProgress: Boolean,
    val carryShelf: Boolean,
    val carryDetails: Boolean,
    val removeOriginal: Boolean,
    /** The new copy's file, when it is a whole book that is not stored yet. */
    val file: SourceBookFile? = null,
)

private val CHAPTER_NUMBER = Regex("""\b(?:chapter|chap|ch|episode|ep|part)\.?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
private val VOLUME_NUMBER = Regex("""\b(?:volume|vol|book|v)\.?\s*(\d+)\b""", RegexOption.IGNORE_CASE)
private val SPACES = Regex("""\s+""")
private val WORD = Regex("""\p{L}{3,}""")
private val NUMBERING_WORDS = setOf("chapter", "chap", "episode", "part", "volume", "vol", "book", "the", "and")

private fun Chapter.effectiveNumber(): Float? =
    chapterNumber.takeIf { it > 0f } ?: CHAPTER_NUMBER.find(name)?.groupValues?.get(1)?.toFloatOrNull()

private fun Chapter.nameKey(): String = name.trim().lowercase().replace(SPACES, " ")

private fun Chapter.volume(): Int? = VOLUME_NUMBER.find(name)?.groupValues?.get(1)?.toIntOrNull()

/** Only keys a single chapter has: a number or name that repeats cannot say which chapter it means. */
private fun <K : Any> List<Chapter>.uniqueBy(key: (Chapter) -> K?): Map<K, Chapter> =
    groupBy(key).mapNotNull { (k, chapters) -> if (k == null) null else chapters.singleOrNull()?.let { k to it } }.toMap()

/**
 * Which chapter of [target] is which chapter of [source], from source URL to target URL: the same name first, then the
 * same number. As on Android, a name or number that repeats in either list, or a number in another volume, matches
 * nothing, so reading progress is never carried to a chapter that might be a different one.
 */
internal fun matchMigratedChapters(source: List<Chapter>, target: List<Chapter>): Map<String, String> {
    val matches = LinkedHashMap<String, String>()
    val taken = HashSet<String>()
    fun <K : Any> pair(key: (Chapter) -> K?, agrees: (Chapter, Chapter) -> Boolean) {
        val targets = target.uniqueBy(key)
        for ((k, from) in source.uniqueBy(key)) {
            val to = targets[k] ?: continue
            if (from.url in matches || to.url in taken || !agrees(from, to)) continue
            matches[from.url] = to.url
            taken += to.url
        }
    }
    pair({ it.nameKey().ifEmpty { null } }) { _, _ -> true }
    pair({ it.effectiveNumber() }) { from, to ->
        val a = from.volume()
        val b = to.volume()
        a == null || b == null || a == b
    }
    return matches
}

/**
 * [matchMigratedChapters] where either copy may be a whole book. A whole book numbers its chapters by their place in the
 * file, covers and forewords included, so only its chapter names count. Two books with as many chapters also match
 * by place what their names leave open, as a book downloaded again does ([matchEdition]).
 */
internal fun matchCopies(source: List<Chapter>, sourceIsBook: Boolean, target: List<Chapter>, targetIsBook: Boolean): Map<String, String> {
    fun List<Chapter>.numbered(book: Boolean) = if (book) map { it.copy(chapterNumber = -1f) } else this
    val matches = matchMigratedChapters(source.numbered(sourceIsBook), target.numbered(targetIsBook))
    if (!sourceIsBook || !targetIsBook || source.size != target.size) return matches
    val taken = matches.values.toHashSet()
    val byPlace = source.sortedBy { it.chapterNumber }.zip(target.sortedBy { it.chapterNumber })
        .filter { (from, to) -> from.url !in matches && to.url !in taken }
    return matches + byPlace.map { (from, to) -> from.url to to.url }
}

/** Fewer named chapters than this say nothing about whether two copies are the same novel. */
private const val NAMED_CHAPTERS = 5

/** The words that name a chapter, without its numbering. */
private fun Chapter.nameWords(): Set<String> =
    WORD.findAll(name.lowercase()).map { it.value }.filterTo(HashSet()) { it !in NUMBERING_WORDS }

/**
 * Whether two copies' chapter names have next to nothing in common. Translators name chapters differently but still
 * share words, so only chapters that share none count against it.
 */
internal fun chapterNamesDiffer(source: List<Chapter>, target: List<Chapter>, matches: Map<String, String>): Boolean {
    val targets = target.associateBy { it.url }
    val named = source.mapNotNull { from ->
        val to = targets[matches[from.url]] ?: return@mapNotNull null
        val pair = from.nameWords() to to.nameWords()
        pair.takeIf { (a, b) -> a.isNotEmpty() && b.isNotEmpty() }
    }
    if (named.size < NAMED_CHAPTERS) {
        return matches.isEmpty() && listOf(source, target).all { list -> list.count { it.nameWords().isNotEmpty() } >= NAMED_CHAPTERS }
    }
    return named.count { (a, b) -> a.any(b::contains) } * 5 < named.size
}

/** Compares [book] with the copy a source returned. [wholeBook] says whether [book] itself came as one file. */
internal fun migrationPreview(
    book: SavedBook, source: BrowseSource, novel: Novel, chapters: List<Chapter>, wholeBook: Boolean = false,
): MigrationPreview {
    val matches = matchCopies(book.chapters, wholeBook, chapters, source.epub)
    val read = book.chapters.filter { !it.locked && it.url in book.readChapters }
    val targetRead = book.readChapters.mapNotNullTo(HashSet(), matches::get)
    val resume = book.resumeChapter()
    val readable = readingOrder(chapters).filterNot { it.locked }
    val targetNext = resume?.let { matches[it.url] }?.let { url -> readable.find { it.url == url } }
        ?: readable.firstOrNull { it.url !in targetRead }
    return MigrationPreview(
        sourceKey = book.key,
        targetSourceId = source.sourceId,
        targetSourceName = source.name,
        targetNovel = novel,
        targetChapters = chapters,
        chapterMatches = matches,
        sourceReadCount = read.size,
        matchedReadCount = read.count { it.url in matches },
        sourceUpdatedAt = newestUpload(book.chapters),
        targetUpdatedAt = newestUpload(chapters),
        sourceNextChapter = resume?.name,
        targetNextChapter = targetNext?.name,
        targetFirstChapter = readable.firstOrNull()?.name,
        namesDiffer = book.novel.language == novel.language && chapterNamesDiffer(book.chapters, chapters, matches),
    )
}

private fun newestUpload(chapters: List<Chapter>): Long? = chapters.maxOfOrNull { it.uploadDate }?.takeIf { it > 0 }
