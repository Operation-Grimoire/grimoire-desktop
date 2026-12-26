package io.grimoire.desktop

import io.grimoire.reading.ChapterLoader
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.storage.*
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** SQL-backed adapters implement the shared contracts; source access stays in the host. */
class DesktopSavedChapterDao(private val library: LocalLibrary, private val readOnly: Boolean = false) : SavedChapterDao {
    override suspend fun readObserved(key: ChapterKey): ObservedSavedChapter = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        // A private open must not allocate a content revision or a checkpoint session.
        if (readOnly) ObservedSavedChapter(library.readSnapshot(key), null)
        else library.readObserved(key) { context.ensureActive() }
    }
    override suspend fun isObservationCurrent(observation: ChapterStorageObservation): Boolean = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.isObservationCurrent(observation) { context.ensureActive() }
    }
    override suspend fun readSnapshot(key: ChapterKey): SavedChapterSnapshot? = withContext(Dispatchers.IO) {
        library.readSnapshot(key)
    }
    override suspend fun read(key: ChapterKey): StoredChapterContent? = withContext(Dispatchers.IO) {
        library.readSavedContent(key)
    }
}

class DesktopLibraryDao(private val library: LocalLibrary) : LibraryDao {
    override suspend fun find(key: NovelKey): LibraryEntry? = withContext(Dispatchers.IO) {
        library.book(key)?.toLibraryEntry()
    }

    override suspend fun setMembership(key: NovelKey, inLibrary: Boolean): LibraryEntry? = withContext(Dispatchers.IO) {
        library.updateMembership(key, inLibrary)?.toLibraryEntry()
    }
}

private fun SavedBook.toLibraryEntry() = LibraryEntry(key, novel.title, favorite, novel.author, novel.description)

/** Desktop composition root: backend selection stays outside the reader workflow. */
fun desktopReaderModel(
    library: LocalLibrary,
    hostApi: String,
    networkEnabled: AtomicBoolean,
    extensions: ExtensionManager? = null,
    startScheduler: Boolean = false,
    cacheImages: suspend (List<io.grimoire.api.model.novel.NovelPage>) -> Unit = {},
    cachedImage: (String) -> EpubImage? = { null },
    removeImages: (Set<String>) -> Unit = {},
    challenges: BrowserChallenges? = null,
    novelUpdatesClient: NovelUpdatesClient = NovelUpdatesClient.http(),
): ReaderModel =
    ReaderModel(library, hostApi, networkEnabled, ChapterLoader(SavedChapterRepository(DesktopSavedChapterDao(library))),
        LibraryRepository(DesktopLibraryDao(library)), extensions = extensions,
        startScheduler = startScheduler, cacheImages = cacheImages, cachedImage = cachedImage, removeImages = removeImages,
        challenges = challenges, novelUpdatesClient = novelUpdatesClient).also { it.startDownloads() }

class DesktopDownloadDao(private val library: LocalLibrary, private val queueId: Long? = null) : DownloadDao {
    override suspend fun claim(key: ChapterKey): DownloadAttempt? = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.claim(key, queueId) { context.ensureActive() }
    }
    override suspend fun commit(attempt: DownloadAttempt, prepared: PreparedDownload): DownloadCommit = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.commit(attempt, prepared, queueId) { context.ensureActive() }
    }
    override suspend fun fail(attempt: DownloadAttempt, failure: DownloadFailure): Boolean = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.fail(attempt) { context.ensureActive() }
    }
    override suspend fun currentReceipt(key: ChapterKey): DownloadReceipt? = withContext(Dispatchers.IO) {
        library.currentReceipt(key)
    }
}

/** Additive durable checkpoint adapter; reader capture/restore adoption is a separate slice. */
class DesktopReadingCheckpointDao(private val library: LocalLibrary) : ReadingCheckpointDao {
    override suspend fun register(observation: ChapterStorageObservation,
        document: io.grimoire.reading.anchor.CanonicalDocument): ReadingSession? = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.registerReadingSession(observation, document) { context.ensureActive() }
    }
    override suspend fun commit(command: CheckpointCommand): CheckpointCommit = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.commitReadingCheckpoint(command) { context.ensureActive() }
    }
    override suspend fun read(key: ChapterKey): io.grimoire.reading.anchor.ReadingAnchor? = withContext(Dispatchers.IO) {
        library.readReadingCheckpoint(key)
    }
}

/** With [incognito], a chapter that a command finishes is read on this computer only ([CREATE_INCOGNITO_READ_MARKS]). */
class DesktopReadingStateDao(private val library: LocalLibrary, private val incognito: Boolean = false) : ReadingStateDao {
    override suspend fun retire(session: ReadingStateSession): Boolean = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.retireStateWriter(session) { context.ensureActive() }
    }
    override suspend fun prepare(key: ChapterKey): PreparedReadingState? = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.prepareReadingState(key) { context.ensureActive() }
    }
    override suspend fun register(binding: ReadingStateBinding, content: ChapterStorageObservation,
        document: io.grimoire.reading.anchor.CanonicalDocument, kind: ReadingStateWriterKind): ReadingStateSession? = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.registerStateWriter(binding, content, document, kind) { context.ensureActive() }
    }
    override suspend fun commit(command: ReadingStateCommand): ReadingStateCommit = withContext(Dispatchers.IO) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        library.commitReadingState(command, incognito) { context.ensureActive() }
    }
    override suspend fun read(key: ChapterKey): io.grimoire.reading.state.ReadingCompletionState? = withContext(Dispatchers.IO) { library.readReadingState(key) }
}
