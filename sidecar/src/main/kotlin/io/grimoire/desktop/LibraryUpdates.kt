package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.source.Source
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/** One chapter that a library refresh found, matching Android's `LibraryUpdateEntity`. */
data class DesktopUpdateEntry(
    val id: Long,
    val key: ChapterKey,
    val novelTitle: String,
    val chapterName: String,
    val chapterNumber: Float,
    val foundAt: Long,
    val locked: Boolean,
    /** The chapter existed before but was locked; now it can be read. */
    val unlocked: Boolean,
)

enum class UpdateIssueSeverity { WARNING, ERROR }

/** The latest refresh problem for one novel. A clean refresh clears it. */
data class DesktopUpdateIssue(
    val key: NovelKey,
    val novelTitle: String,
    val severity: UpdateIssueSeverity,
    val message: String,
    val occurredAt: Long,
)

/** The app only runs while open, so "scheduled" means while the window is open or in the system tray. */
data class LibraryUpdateSettings(
    val updateOnLaunch: Boolean = false,
    val autoUpdate: Boolean = false,
    val intervalHours: Int = 12,
    val concurrency: Int = 4,
    val skipCompleted: Boolean = true,
    /** Minutes since local midnight that scheduled updates line up with, as on Android; null runs them at any time. */
    val preferredMinutes: Int? = null,
    /** When the user last changed the schedule; the next run counts from here, as Android re-anchors its work. */
    val scheduledAt: Long = 0L,
    val skipUnread: Boolean = false,
    val skipStarted: Boolean = false,
    val updateCategories: Set<Long> = emptySet(),
) {
    /** Hidden categories are dormant until revealed again. Deleted ones can never match. */
    fun visibleScope(categories: List<DesktopCategory>): LibraryUpdateSettings {
        val visible = categories.filterNot { it.isHidden }.mapTo(HashSet()) { it.id }
        visible.add(UNCATEGORIZED_ID)
        return copy(updateCategories = updateCategories.intersect(visible))
    }

    fun editScope(categories: List<DesktopCategory>, selected: Set<Long>): LibraryUpdateSettings {
        val hidden = categories.filter { it.isHidden }.mapTo(HashSet()) { it.id }
        val retained = updateCategories.intersect(hidden)
        return copy(updateCategories = retained + copy(updateCategories = selected).visibleScope(categories).updateCategories)
    }

    fun includes(book: SavedBook, explicitCategory: Long?): Boolean {
        val id = book.categoryId ?: UNCATEGORIZED_ID
        if (explicitCategory != null && id != explicitCategory) return false
        if (explicitCategory == null && updateCategories.isNotEmpty() && id !in updateCategories) return false
        if (skipStarted && book.isStarted()) return false
        return !skipUnread || book.chapters.none { !it.locked && it.url !in book.readChapters }
    }

    fun normalized() = copy(
        intervalHours = intervalHours.coerceIn(1, MAX_INTERVAL_HOURS),
        concurrency = concurrency.coerceIn(1, MAX_CONCURRENCY),
        preferredMinutes = preferredMinutes?.coerceIn(0, MINUTES_PER_DAY - 1),
    )

    /** Whether [other] runs at the same times as this, whatever its other settings are. */
    fun sameSchedule(other: LibraryUpdateSettings) = autoUpdate == other.autoUpdate &&
        intervalHours == other.intervalHours && preferredMinutes == other.preferredMinutes

    fun encode(): String = JSONObject()
        .put("updateOnLaunch", updateOnLaunch).put("autoUpdate", autoUpdate)
        .put("intervalHours", intervalHours).put("concurrency", concurrency)
        .put("skipCompleted", skipCompleted).put("preferredMinutes", preferredMinutes ?: JSONObject.NULL)
        .put("skipUnread", skipUnread).put("skipStarted", skipStarted)
        .put("updateCategories", org.json.JSONArray(updateCategories))
        .put("scheduledAt", scheduledAt).toString()

    companion object {
        const val MAX_CONCURRENCY = 8
        const val MAX_INTERVAL_HOURS = 24 * 7
        const val MINUTES_PER_DAY = 24 * 60

        /** Unknown or broken values fall back to defaults, so a newer build's value never blocks startup. */
        fun decode(text: String?): LibraryUpdateSettings {
            val root = text?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return LibraryUpdateSettings()
            val d = LibraryUpdateSettings()
            return LibraryUpdateSettings(
                updateOnLaunch = root.optBoolean("updateOnLaunch", d.updateOnLaunch),
                autoUpdate = root.optBoolean("autoUpdate", d.autoUpdate),
                intervalHours = root.optInt("intervalHours", d.intervalHours),
                concurrency = root.optInt("concurrency", d.concurrency),
                skipCompleted = root.optBoolean("skipCompleted", d.skipCompleted),
                preferredMinutes = root.optionalInt("preferredMinutes"),
                skipUnread = root.optBoolean("skipUnread"),
                skipStarted = root.optBoolean("skipStarted"),
                updateCategories = root.categoryFilter(),
                scheduledAt = root.optLong("scheduledAt", d.scheduledAt),
            ).normalized()
        }
    }
}

internal fun JSONObject.categoryFilter(): Set<Long> = optJSONArray("updateCategories")?.let { ids ->
    (0 until ids.length()).mapNotNull { ids.optLong(it, Long.MIN_VALUE).takeIf { id -> id >= 1 || id == UNCATEGORIZED_ID } }.toSet()
}.orEmpty()

/** Null when [name] is missing, null or not a number. */
internal fun JSONObject.optionalInt(name: String): Int? = optNumber(name)?.toInt()

/**
 * Category scope of an update that covers only novels without a category. It is never a stored
 * category's id: SQLite numbers those from 1.
 */
internal const val UNCATEGORIZED_ID = -1L

/**
 * When the next scheduled library update is due, or null when automatic updates are off. A time in
 * the past means it is overdue, for example because the app was closed; it runs as soon as it can.
 *
 * [lastRun] is the later of the last completed whole-library update and the last automatic attempt,
 * 0 for none. Without a preferred time the next run is one interval after it. With one, runs line up
 * with that wall-clock time like Android's: intervals under a day repeat from it every day, longer
 * ones land on it, and a late run does not change the time of day. A changed schedule starts at the
 * next preferred time.
 */
internal fun nextLibraryUpdateAt(
    settings: LibraryUpdateSettings,
    lastRun: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Long? {
    if (!settings.autoUpdate) return null
    val hours = settings.intervalHours.toLong()
    val preferred = settings.preferredMinutes
        ?: return if (lastRun == 0L) 0L else lastRun + hours * HOUR_MS
    val changed = settings.scheduledAt > lastRun
    val from = Instant.ofEpochMilli(maxOf(lastRun, settings.scheduledAt)).atZone(zone)
    val time = LocalTime.of(preferred / 60, preferred % 60)
    val today = from.toLocalDate().atTime(time).atZone(zone)
    // The latest preferred time that is not after [from]. Local dates keep it there across clock changes.
    val anchorDate = if (today.isAfter(from)) from.toLocalDate().minusDays(1) else from.toLocalDate()
    fun preferredOn(days: Long) = anchorDate.plusDays(days).atTime(time).atZone(zone)
    val tomorrow = preferredOn(1)
    if (hours >= 24) {
        val due = if (changed) tomorrow else preferredOn(hours / 24).plusHours(hours % 24)
        return due.toInstant().toEpochMilli()
    }
    // Wall-clock steps from the preferred time, so a 23 or 25 hour day still ends at it.
    val slot = generateSequence(anchorDate.atTime(time)) { it.plusHours(hours) }.map { it.atZone(zone) }.first { it.isAfter(from) }
    return minOf(slot, tomorrow).toInstant().toEpochMilli()
}

private const val HOUR_MS = 3_600_000L

data class LibraryUpdateSummary(
    val finishedAt: Long,
    val checked: Int,
    val newChapters: Int,
    val warnings: Int,
    val errors: Int,
    val cancelled: Boolean = false,
    /** The run stopped on an unexpected error, as opposed to a user or shutdown cancel. */
    val failed: Boolean = false,
    /** Null for a whole-library run, [UNCATEGORIZED_ID] for the novels without a category. */
    val categoryId: Long? = null,
    /** Covered only chosen novels, such as those restored from a backup. */
    val targeted: Boolean = false,
) {
    fun encode(): String = JSONObject().put("finishedAt", finishedAt).put("checked", checked)
        .put("newChapters", newChapters).put("warnings", warnings).put("errors", errors)
        .put("cancelled", cancelled).put("failed", failed).put("categoryId", categoryId ?: JSONObject.NULL)
        .put("targeted", targeted).toString()

    companion object {
        fun decode(text: String?): LibraryUpdateSummary? = text?.let {
            runCatching {
                val r = JSONObject(it)
                LibraryUpdateSummary(r.getLong("finishedAt"), r.getInt("checked"), r.getInt("newChapters"),
                    r.getInt("warnings"), r.getInt("errors"), r.optBoolean("cancelled", false),
                    r.optBoolean("failed", false), if (r.isNull("categoryId")) null else r.getLong("categoryId"),
                    r.optBoolean("targeted", false))
            }.getOrNull()
        }
    }
}

/** Android's per-novel "New chapters" settings. */
data class NewChapterAlerts(
    /** Notify when a library update finds readable chapters. */
    val notify: Boolean = false,
    /** Notify about new chapters that are locked (paid or not yet released). */
    val notifyLocked: Boolean = false,
    /** Download new readable chapters after a library update. */
    val autoDownload: Boolean = false,
) {
    val any: Boolean get() = notify || notifyLocked || autoDownload

    infix fun or(other: NewChapterAlerts) = NewChapterAlerts(
        notify || other.notify, notifyLocked || other.notifyLocked, autoDownload || other.autoDownload,
    )
}

/** A notification waiting for the window to show it; [readable] and [locked] count only what the novel asked about. */
data class ChapterAlert(val id: Long, val key: NovelKey, val title: String, val readable: Int, val locked: Int)

/** What a library update found for one novel, by its [alerts]: what to announce, and what to download. */
internal data class NewChapterPlan(val readable: Int, val locked: Int, val download: List<String>)

internal fun planNewChapters(alerts: NewChapterAlerts, found: List<Chapter>): NewChapterPlan {
    val readable = found.filterNot { it.locked }
    return NewChapterPlan(
        readable = if (alerts.notify) readable.size else 0,
        locked = if (alerts.notifyLocked) found.size - readable.size else 0,
        download = if (alerts.autoDownload) readable.map { it.url } else emptyList(),
    )
}

/** Live progress of the running refresh; `null` in state when idle. */
data class LibraryUpdateProgress(
    val done: Int,
    val total: Int,
    /** The novel being checked, or downloaded when [downloading]. */
    val current: String?,
    val categoryId: Long?,
    /** After the refresh: [done] and [total] count chapters downloaded automatically. */
    val downloading: Boolean = false,
)

internal const val ISSUE_NO_CHAPTERS = "Source returned no chapters — kept the existing list"
internal const val ISSUE_CHAPTER_LIST_CHANGED = "Source's chapter list changed too much — kept the existing list"
internal const val ISSUE_CHAPTERS_UNRECOGNISED = "Source's chapters could not be matched — kept the existing list"
internal const val ISSUE_REGRESSION = "Source returned incomplete data — kept the previous title/cover"
internal const val ISSUE_SOURCE_MISSING = "Source not installed — skipped"
internal const val ISSUE_SOURCE_PAUSED = "Source not available"

/** Issues that say a refresh was refused: the novel still shows the chapters it had. */
internal val LIST_KEPT_ISSUES = setOf(ISSUE_NO_CHAPTERS, ISSUE_CHAPTER_LIST_CHANGED, ISSUE_CHAPTERS_UNRECOGNISED)

/** Lists at least this long are protected against a fetch that would delete most of them. */
internal const val SUSPECT_TRUNCATION_MIN_LIST = 20

/** More "new" chapters than this at once is a re-detection after a bad sync, not a release. */
internal const val MAX_LOGGED_NEW_CHAPTERS = 150

/** How a fetched chapter list applies to the stored one; [matchChapters] says which chapter is which. */
internal sealed interface ChapterRefreshPlan {
    /** The fetched list is not trusted; the stored list stays and the reason is reported. */
    data class Keep(val reason: String) : ChapterRefreshPlan

    /**
     * [found] are new or newly unlocked chapters; empty for a novel that had no list yet. [moved] are the
     * stored chapters the source now lists under another URL, old to new: what is kept for each moves along.
     */
    data class Apply(val found: List<FoundChapter>, val moved: Map<String, String> = emptyMap()) : ChapterRefreshPlan
}

internal data class FoundChapter(val chapter: Chapter, val unlocked: Boolean)

/**
 * Decides what [fetched], which lists each URL once, changes for a novel that lists [existing]. The fetched list
 * is refused when it is empty, and for an established novel in two more cases, as on Android:
 * - It is shorter and would delete more than half of the chapters: a throttled site can serve a partial list.
 * - Of any length, more than half of 20+ saved chapters would go and more than a tenth of those the reader has
 *   something on would be lost: another novel, another language, or an unrecognised rewrite.
 *
 * [readerHas] gives the URLs of the chapters the reader read, began, downloaded or queued. It is asked only if
 * it matters.
 */
internal fun planChapterRefresh(
    existing: List<Chapter>, fetched: List<Chapter>, readerHas: () -> Set<String> = { emptySet() },
): ChapterRefreshPlan = checkedRefresh(existing, fetched, matchChapters(existing, fetched), readerHas)

internal fun checkedRefresh(existing: List<Chapter>, fetched: List<Chapter>, priors: List<Chapter?>,
    readerHas: () -> Set<String>): ChapterRefreshPlan {
    if (fetched.isEmpty() && existing.isNotEmpty()) return ChapterRefreshPlan.Keep(ISSUE_NO_CHAPTERS)
    val stayed = priors.mapNotNullTo(HashSet()) { it?.url }
    if (existing.size >= SUSPECT_TRUNCATION_MIN_LIST) {
        val deleteCount = existing.size - stayed.size
        if (fetched.size < existing.size && deleteCount * 2 > existing.size) {
            return ChapterRefreshPlan.Keep(ISSUE_CHAPTER_LIST_CHANGED)
        }
        if (deleteCount * 2 > existing.size) {
            val has = readerHas()
            val ofReader = existing.count { it.url in has }
            val readerLoses = existing.count { it.url in has && it.url !in stayed }
            if (readerLoses * 10 > ofReader) {
                return ChapterRefreshPlan.Keep(ISSUE_CHAPTERS_UNRECOGNISED)
            }
        }
    }
    return ChapterRefreshPlan.Apply(newChapters(existing, fetched, priors), movedChapters(fetched, priors))
}

/** Keeps good metadata when a source returns blank fields. */
internal fun mergeNovelMetadata(old: Novel, fetched: Novel): Novel = old.copy(
    title = fetched.title.takeIf { it.isNotBlank() } ?: old.title,
    thumbnailUrl = fetched.thumbnailUrl?.takeIf { it.isNotBlank() } ?: old.thumbnailUrl,
    author = fetched.author?.takeIf { it.isNotBlank() } ?: old.author,
    description = fetched.description?.takeIf { it.isNotBlank() } ?: old.description,
    genres = fetched.genres.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() } ?: old.genres,
    status = if (fetched.status != NovelStatus.UNKNOWN) fetched.status else old.status,
    language = fetched.language.takeIf { it != Language.UNKNOWN && it != Language.MULTI } ?: old.language,
)

/**
 * What a stored novel's chapter list is asked for with: its details, under the URL the source's details
 * gave, as Android asks. The book stays keyed as it was stored.
 */
internal fun chapterListNovel(stored: Novel, fetched: Novel): Novel =
    mergeNovelMetadata(stored, fetched).copy(url = fetched.url.ifBlank { stored.url })

internal fun metadataRegressed(old: Novel, fetched: Novel): Boolean =
    (fetched.title.isBlank() && old.title.isNotBlank()) ||
        (!old.thumbnailUrl.isNullOrBlank() && fetched.thumbnailUrl.isNullOrBlank())

/** Outcome of applying one novel's refresh to the store. */
internal sealed interface RefreshOutcome {
    val newChapters: Int get() = 0

    /** [warning] is the issue recorded for a library novel, or what a manual refresh reports. */
    data class Updated(
        override val newChapters: Int,
        val warning: String? = null,
        /** The chapters behind [newChapters], for alerts and automatic downloads; empty when not logged. */
        val found: List<Chapter> = emptyList(),
        /** Chapters the source now lists under another URL, old to new: a reader open on one has to follow it. */
        val moved: Map<String, String> = emptyMap(),
    ) : RefreshOutcome {
        val warned: Boolean get() = warning != null
    }
    data object Failed : RefreshOutcome
    data object Skipped : RefreshOutcome
}

/** One novel at a time per source; a failing source is paused for the rest of the run. */
internal class SourceSyncGate(private val failureLimit: Int = 3) {
    private val semaphore = Semaphore(1)
    private var consecutiveFailures = 0

    /** Returns null when the source is paused. */
    suspend fun run(block: suspend () -> RefreshOutcome): RefreshOutcome? = semaphore.withPermit {
        if (consecutiveFailures >= failureLimit) return@withPermit null
        val result = block()
        when (result) {
            RefreshOutcome.Failed -> consecutiveFailures++
            RefreshOutcome.Skipped -> Unit
            else -> consecutiveFailures = 0
        }
        result
    }
}

/**
 * Refreshes library novels from their sources. A source failure or a suspicious response
 * never replaces good data; the problem is recorded as an update issue instead.
 */
internal class LibraryUpdater(
    private val library: LocalLibrary,
    /** Stores what a source answered. The model puts a reader that is open on the novel aside meanwhile. */
    private val store: suspend (NovelKey, Novel, List<Chapter>, Boolean) -> RefreshOutcome = { key, fetched, chapters, requireFavorite ->
        library.applyRefresh(key, fetched, chapters, requireFavorite, System.currentTimeMillis())
    },
    private val sourceFor: (Long) -> Source?,
) {
    private val runLock = Mutex()

    suspend fun run(
        targets: List<SavedBook>,
        concurrency: Int,
        onProgress: (done: Int, total: Int, title: String?) -> Unit,
        onNovelDone: (NovelKey, RefreshOutcome) -> Unit,
        /** False for chosen novels outside the library, such as restored reading history. */
        requireFavorite: Boolean = true,
    ): LibraryUpdateSummary = runLock.withLock {
        val total = targets.size
        val queue = ArrayDeque(targets)
        val queueLock = Mutex()
        val gates = targets.map { it.key.sourceId }.distinct().associateWith { SourceSyncGate() }
        val done = AtomicInteger()
        val found = AtomicInteger()
        val warnings = AtomicInteger()
        val errors = AtomicInteger()
        onProgress(0, total, null)
        coroutineScope {
            repeat(concurrency.coerceIn(1, LibraryUpdateSettings.MAX_CONCURRENCY).coerceAtMost(total.coerceAtLeast(1))) {
                launch {
                    while (true) {
                        val book = queueLock.withLock { queue.removeFirstOrNull() } ?: break
                        val outcome = try {
                            onProgress(done.get(), total, book.effectiveNovel().title)
                            gates.getValue(book.key.sourceId).run { refresh(book, requireFavorite) }
                                ?: pausedOutcome(book)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            // A failed store write must not stop the whole library.
                            runCatching { library.setUpdateIssue(book.key, book.effectiveNovel().title, UpdateIssueSeverity.ERROR, describe(failure)) }
                            RefreshOutcome.Failed
                        }
                        when (outcome) {
                            is RefreshOutcome.Updated -> {
                                found.addAndGet(outcome.newChapters)
                                if (outcome.warned) warnings.incrementAndGet()
                            }
                            RefreshOutcome.Failed -> errors.incrementAndGet()
                            RefreshOutcome.Skipped -> Unit
                        }
                        onProgress(done.incrementAndGet(), total, null)
                        onNovelDone(book.key, outcome)
                    }
                }
            }
        }
        LibraryUpdateSummary(System.currentTimeMillis(), total, found.get(), warnings.get(), errors.get())
    }

    /** The retry action on the issues list: one novel, whether or not it is in the library. */
    suspend fun refreshOne(key: NovelKey): RefreshOutcome = refreshOne(key, onlyUnlisted = false)

    /**
     * With [onlyUnlisted], a novel that has chapters by the time no update runs is skipped: the library
     * update this waited for listed it, and the source is not asked twice.
     */
    suspend fun refreshOne(key: NovelKey, onlyUnlisted: Boolean): RefreshOutcome = runLock.withLock {
        val book = library.book(key) ?: return@withLock RefreshOutcome.Skipped
        if (onlyUnlisted && book.chapters.isNotEmpty()) return@withLock RefreshOutcome.Skipped
        refresh(book, requireFavorite = false)
    }

    private fun pausedOutcome(book: SavedBook): RefreshOutcome {
        val latest = library.book(book.key) ?: return RefreshOutcome.Skipped
        if (!latest.favorite) return RefreshOutcome.Skipped
        library.setUpdateIssue(book.key, latest.effectiveNovel().title, UpdateIssueSeverity.ERROR, ISSUE_SOURCE_PAUSED)
        return RefreshOutcome.Failed
    }

    private suspend fun refresh(book: SavedBook, requireFavorite: Boolean): RefreshOutcome {
        val title = book.effectiveNovel().title
        val source = sourceFor(book.key.sourceId)
        if (source == null) {
            library.setUpdateIssue(book.key, title, UpdateIssueSeverity.WARNING, ISSUE_SOURCE_MISSING)
            return RefreshOutcome.Updated(0, ISSUE_SOURCE_MISSING)
        }
        // A whole-book source (EpubSource) has no chapter list to refresh: its chapters come with the book,
        // downloaded when the reader asks, as on Android. Any other source without a list is skipped too.
        if (!hasChapterList(source)) {
            library.clearUpdateIssue(book.key)
            return RefreshOutcome.Skipped
        }
        val fetched = try {
            retrySourceCall { source.getNovelDetails(book.novel) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            library.setUpdateIssue(book.key, title, UpdateIssueSeverity.ERROR, describe(failure))
            return RefreshOutcome.Failed
        }
        val chapters = try {
            retrySourceCall { sourceChapters(source, chapterListNovel(book.novel, fetched), UPDATE_PAGE_WINDOW) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            library.setUpdateIssue(book.key, title, UpdateIssueSeverity.ERROR, describe(failure))
            return RefreshOutcome.Failed
        }
        (chapters as? ChapterListingResult)?.expected = book.chapters
        return store(book.key, fetched, chapters, requireFavorite)
    }
}

/** Retries transient failures once more after a short pause; extension code may throw any error. */
internal suspend fun <T> retrySourceCall(attempts: Int = 2, block: suspend () -> T): T {
    var last: Throwable? = null
    repeat(attempts) { attempt ->
        try {
            return block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            last = failure
            if (attempt < attempts - 1) kotlinx.coroutines.delay(750L * (attempt + 1))
        }
    }
    throw last!!
}

/** A 4xx/5xx status named in a source error, e.g. "HTTP 429" or "status code: 503". */
internal val HTTP_STATUS = Regex("""(?i)\b(?:http|status|code)\D{0,3}([45]\d\d)\b""")

/** Readable text for the issues list; the raw exception goes to the log. */
internal fun describe(failure: Throwable): String {
    System.getLogger("LibraryUpdate").log(System.Logger.Level.WARNING, "Refresh failed", failure)
    val detail = failure.message?.trim()?.takeIf { it.isNotEmpty() && it.length <= 160 }
    val http = detail?.let { HTTP_STATUS.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    return when {
        failure is java.net.SocketTimeoutException || failure is java.io.InterruptedIOException -> "The source took too long to respond"
        failure is java.net.UnknownHostException || failure is java.net.ConnectException -> "Could not reach the source"
        failure is javax.net.ssl.SSLException -> "Secure connection to the source failed"
        http == 403 || http == 429 -> "The source refused the request (HTTP $http) — it may be rate limiting or need a login"
        http == 404 -> "The source no longer has this novel (HTTP 404)"
        http != null && http >= 500 -> "The source is having problems (HTTP $http)"
        failure is java.io.IOException -> "Network error" + (detail?.let { ": $it" } ?: "")
        else -> "The source could not be read" + (detail?.let { ": $it" } ?: "")
    }
}
