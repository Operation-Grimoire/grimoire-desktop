package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.storage.OpenedHistoryDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DesktopOpenedChapter(
    val key: ChapterKey,
    val novelTitle: String,
    val chapterTitle: String,
    /** Whether the chapter was already known as read on this device at the moment it was opened (local-only). */
    val knownRead: Boolean? = null,
)
data class DesktopHistoryEntry(
    val id: Long,
    val chapter: DesktopOpenedChapter,
    val openedAtMillis: Long,
    /** The source's number; null when it gives none or no longer lists the chapter. */
    val chapterNumber: Float? = null,
)

internal class DesktopOpenedHistoryDao(private val library: LocalLibrary) : OpenedHistoryDao<DesktopOpenedChapter, Long> {
    override suspend fun record(snapshot: DesktopOpenedChapter, openedAtMillis: Long) = withContext(Dispatchers.IO) {
        library.recordOpenedChapter(snapshot, openedAtMillis)
    }

    override suspend fun delete(recordIds: List<Long>) = withContext(Dispatchers.IO) {
        library.deleteOpenedHistory(recordIds)
    }

    override suspend fun clear() = withContext(Dispatchers.IO) { library.clearOpenedHistory() }
}
