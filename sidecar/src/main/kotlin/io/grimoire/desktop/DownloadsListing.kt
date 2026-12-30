package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey

/** A chapter's place on the Downloads screen, in Android's order within a novel. */
enum class DownloadState { DOWNLOADING, QUEUED, DOWNLOADED, FAILED }

data class DownloadCounts(val downloading: Int = 0, val queued: Int = 0, val downloaded: Int = 0, val failed: Int = 0)

data class DownloadChapter(
    val url: String,
    val name: String,
    val state: DownloadState,
    val error: String? = null,
)

/** One novel of the Downloads screen. [chapters] is null until the screen opens the novel. */
data class NovelDownloads(val book: SavedBook, val counts: DownloadCounts, val chapters: List<DownloadChapter>?)

/** Where an entry of the queue stands, given the ids of the entries [running] now. */
internal fun QueuedDownload.stateAmong(running: Set<Long>): DownloadState = when {
    status == QueuedDownloadStatus.FAILED -> DownloadState.FAILED
    id in running -> DownloadState.DOWNLOADING
    else -> DownloadState.QUEUED
}

/** What the queue holds of one novel. [saved] entries have text already; [rank] orders novels by their next chapter. */
internal data class QueuedNovel(val queued: Int, val failed: Int, val saved: Int, val rank: Long?)

/** The chapters of one novel an action covers: [chapterUrls], or every one when null. */
data class DownloadTarget(val novel: NovelKey, val chapterUrls: Set<String>? = null) {
    operator fun contains(key: ChapterKey): Boolean = key.novel == novel && (chapterUrls == null || key.url in chapterUrls)
}

/**
 * Every novel of a source with a saved, running, waiting or failed chapter: novels in progress first, in the order
 * their chapters will download, then the rest as they were added. Imported books are not listed: their chapters
 * come from their file, so none was downloaded and none can be deleted. A chapter is listed once; its queue entry
 * wins over its saved text. Only [opened] novels carry their chapters, so a library with thousands of saved
 * chapters stays cheap to publish while downloads run.
 *
 * [known] are books already read from the store; a novel outside it, such as one removed from the library with its
 * downloads kept, is read here.
 */
internal fun LocalLibrary.novelDownloads(
    known: Map<NovelKey, SavedBook>,
    running: List<QueuedDownload>,
    opened: Set<NovelKey>,
    includeHidden: Boolean,
): List<NovelDownloads> {
    val queues = queuedNovels()
    val runningIds = running.mapTo(HashSet()) { it.id }
    val runningIn = running.groupingBy { it.key.novel }.eachCount()
    return novelsWithDownloads(includeHidden).mapNotNull { key ->
        val book = known[key] ?: book(key) ?: return@mapNotNull null
        val queue = queues[key]
        val listed = book.chapters.filter { it.url in book.downloaded }
        val downloading = minOf(runningIn[key] ?: 0, queue?.queued ?: 0)
        val counts = DownloadCounts(
            downloading = downloading,
            queued = (queue?.queued ?: 0) - downloading,
            downloaded = (listed.size - (queue?.saved ?: 0)).coerceAtLeast(0) + book.recovery.count { it.hasCopy },
            failed = queue?.failed ?: 0,
        )
        if (counts == DownloadCounts()) return@mapNotNull null
        val chapters = if (key !in opened) null else {
            val entries = novelQueue(key)
            val pending = entries.mapTo(HashSet()) { it.key.url }
            val rows = entries.map { DownloadChapter(it.key.url, it.chapterTitle, it.stateAmong(runningIds), it.error) } +
                readingOrder(listed).filterNot { it.url in pending }
                .map { DownloadChapter(it.url, it.name, DownloadState.DOWNLOADED) }
            rows.sortedBy { it.state }
        }
        NovelDownloads(book, counts, chapters)
    }.sortedWith(compareBy({ it.counts.downloading == 0 }, { queues[it.book.key]?.rank ?: Long.MAX_VALUE }))
}
