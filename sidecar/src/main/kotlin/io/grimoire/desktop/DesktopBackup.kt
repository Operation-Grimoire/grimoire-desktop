package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.epub.newPagesRead
import io.grimoire.reading.anchor.LegacyReaderViewport
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.sql.Connection
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Android's backup file (`BackupFile`, version 2): gzipped JSON. Desktop writes the same shape,
 * so a backup moves between the two apps in either direction.
 */
internal const val BACKUP_VERSION = 2

internal data class BackupNovel(
    val key: NovelKey,
    val novel: Novel,
    /** Only chapters with reading state; the source supplies the rest on the next refresh. */
    val chapters: List<Chapter>,
    val readChapters: Set<String>,
    /** Read in incognito only (`privateMark > 0` or legacy `incognitoRead`). Restored as private regardless of toggle. */
    val incognitoRead: Set<String> = emptySet(),
    /** Private mark level per chapter URL: 1 = mark private, 2 = mark and firstReadAt private. */
    val privateMarks: Map<String, Int> = emptyMap(),
    /** First-read timestamp per chapter URL when recorded in the backup. */
    val firstReadAt: Map<String, Long> = emptyMap(),
    val favorite: Boolean,
    val categoryName: String?,
    val lastReadAt: Long,
    val lastUpdated: Long,
    val userRating: Int?,
    val readerTextAlign: ReaderTextAlign,
    val chapterSortOrder: ChapterSort,
    val overrides: NovelOverrides,
    val alerts: NewChapterAlerts = NewChapterAlerts(),
    val progress: Map<String, PortableChapterProgress> = emptyMap(),
    val resumeChapterUrl: String? = null,
    /** The backup opened a chapter that this edition cannot resume. */
    val resumeAbsent: Boolean = false,
    val occurrences: List<FileChapter> = emptyList(),
    val progressFormat: BackupProgressFormat = BackupProgressFormat.TOP,
)

/** Android's item index includes its chapter heading. Keep it separate from Desktop's block ordinal. */
data class PortableChapterProgress(
    val fraction: Double,
    val index: Int?,
    val offset: Int?,
    val anchorFraction: Double? = null,
    /** Written in Incognito: stays on this device and is never synced. */
    val privatePlace: Boolean = false,
) {
    internal fun withCompletionAtLeast(otherFraction: Double): PortableChapterProgress =
        if (otherFraction <= fraction) this
        else copy(fraction = otherFraction, anchorFraction = if (index == null) anchorFraction ?: fraction else null)
}

private fun isAndroidReaderPage(page: NovelPage): Boolean =
    (page.content as? PageContent.Text)?.text?.isNotBlank() ?: true

internal fun List<NovelPage>.androidItemIndex(ordinal: Int): Int =
    take(ordinal.coerceAtMost(size - 1) + 1).count(::isAndroidReaderPage)

internal fun PortableChapterProgress.toDesktopViewport(pages: List<NovelPage>): LegacyReaderViewport? {
    val body = pages.indices.filter { isAndroidReaderPage(pages[it]) }
    if (body.isEmpty()) return null
    // Android's heading is item zero and its pixel offset uses a different layout.
    val item = index?.takeIf { it > 0 || (offset ?: 0) > 0 }?.let { it - 1 } ?: ((anchorFraction ?: fraction) * (body.size - 1)).toInt()
    return LegacyReaderViewport(body[item.coerceIn(body.indices)], 0)
}

internal fun SavedBook.resumeViewport(chapterUrl: String, pages: List<NovelPage>): LegacyReaderViewport? {
    val legacy = position?.takeIf { it.chapterUrl == chapterUrl }
    val portable = portableProgress[chapterUrl]
    if (legacy?.portableFallback == false) return LegacyReaderViewport(legacy.paragraph, legacy.offset)
    return portable?.toDesktopViewport(pages) ?: legacy?.let { LegacyReaderViewport(it.paragraph, it.offset) }
}

internal data class BackupCategory(val name: String, val order: Int, val isDefault: Boolean, val isHidden: Boolean)

internal data class BackupRepository(val name: String, val indexUrl: String, val enabled: Boolean)

internal const val ANDROID_LOCAL_SOURCE_ID = 0L

internal data class RestoredLibrary(val keys: Set<NovelKey>, val added: Int, val marked: Int, val localBooks: Int, val reviewed: Int = 0)

data class BackupPreview(
    val fileName: String,
    val novels: Int,
    val hiddenShelves: Int,
    val localBooks: Int,
    val readerPreferences: Int,
)

internal data class BackupContents(
    val version: Int,
    val createdAt: Long,
    val novels: List<BackupNovel>,
    val categories: List<BackupCategory>,
    val repositories: List<BackupRepository>,
    val readerPreferences: List<BackupPreference> = emptyList(),
    /** Android's saved NovelUpdates series, as written ([restorableNuBookmarks]). */
    val nuBookmarks: List<JSONObject> = emptyList(),
    /** Android's manual NovelUpdates links ([ANDROID_NU_LINKS_PREFERENCE]). */
    val nuLinks: List<NuLink> = emptyList(),
    /** The app that wrote the backup, when it says so. The two numbered the chapters of an EPUB differently. */
    val app: NumberingApp? = null,
)

/**
 * The entries of a `nuBookmarks` list that Android can read back. Each entry is kept as it came, with fields a
 * newer Android may add. Android rejects a whole backup for one entry
 * without these fields, so an entry that lacks one is left out.
 */
internal fun restorableNuBookmarks(entries: JSONArray?): List<JSONObject> =
    (0 until (entries?.length() ?: 0)).mapNotNull { entries!!.optJSONObject(it) }.filter { b ->
        listOf("slug", "url", "title").all { b.opt(it) is String } &&
            (b.isNull("coverUrl") || b.opt("coverUrl") is String) &&
            b.opt("addedAt").let { it is Int || it is Long }
    }

/** One entry per slug, newest first. An [incoming] entry replaces a stored one, as Android's restore does. */
internal fun mergeNuBookmarks(stored: List<JSONObject>, incoming: List<JSONObject>): List<JSONObject> =
    (stored + incoming).associateBy { it.getString("slug") }.values.sortedByDescending { it.getLong("addedAt") }

internal enum class BackupProgressFormat {
    BOTTOM, BOTTOM_EXCEPT_SYNCED, TOP;

    companion object {
        private const val STABLE = 10_006_000L
        private val localBeta = Regex("""1\.0\.6-beta\.([0-9]+)""")

        fun from(root: JSONObject): BackupProgressFormat {
            var code = root.optLong("appVersionCode", 0)
            val name = root.optString("appVersionName")
            if (code == STABLE && name != "1.0.6") {
                val beta = localBeta.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: return TOP
                if (beta <= 0) return TOP
                code += beta
            }
            return when (code) {
                in 1L..10_006_368L -> BOTTOM
                in 10_006_369L..10_006_414L -> BOTTOM_EXCEPT_SYNCED
                else -> TOP
            }
        }
    }
}

internal fun readBackup(path: Path): BackupContents {
    val text = BufferedInputStream(Files.newInputStream(path)).use { raw ->
        raw.mark(2)
        val gzip = raw.read() == 0x1f && raw.read() == 0x8b
        raw.reset()
        (if (gzip) GZIPInputStream(raw) else raw).readBytes().toString(Charsets.UTF_8)
    }
    val root = try { JSONObject(text) } catch (failure: Exception) {
        throw IOException("This file is not a Grimoire backup", failure)
    }
    val version = root.optInt("version", 1)
    require(version <= BACKUP_VERSION) {
        "This backup was made by a newer Grimoire (format $version). Update Grimoire Desktop to restore it."
    }
    val preferences = root.objects("preferences").mapNotNull {
        val value = it.opt("value") as? String ?: return@mapNotNull null
        BackupPreference(it.optString("key"), it.optString("type"), value)
    }
    val format = BackupProgressFormat.from(root)
    val rawBooks = root.objects("novels")
    val counts = rawBooks.groupBy { it.getLong("sourceId") to it.getString("url") }.mapValues { (_, copies) ->
        copies.flatMap { it.objects("chapters") }.groupingBy { it.getString("url") }.eachCount()
    }
    return BackupContents(
        version = version,
        createdAt = root.optLong("createdAt", 0L),
        novels = rawBooks.map { raw ->
            val byUrl = counts.getValue(raw.getLong("sourceId") to raw.getString("url"))
            val occurrences = raw.objects("chapters").map { item ->
                FileChapter(item.toString(), byUrl.getValue(item.getString("url")) > 1)
            }
            decodeBackupNovel(raw, format).copy(occurrences = occurrences)
        },
        categories = root.objects("categories").map {
            BackupCategory(it.getString("name"), it.optInt("order"), it.optBoolean("isDefault"), it.optBoolean("isHidden"))
        },
        repositories = root.objects("repos").map {
            BackupRepository(it.optString("name"), it.getString("indexUrl"), it.optBoolean("enabled", true))
        },
        readerPreferences = preferences.filter { isPortableReaderPreference(it) },
        nuBookmarks = restorableNuBookmarks(root.optJSONArray("nuBookmarks")),
        nuLinks = preferences.lastOrNull { it.key == ANDROID_NU_LINKS_PREFERENCE && it.type == "s" }
            ?.let { decodeAndroidNuLinks(it.value) }.orEmpty(),
        app = NumberingApp.ofBackup(root.optNullableString("appVersionName")),
    )
}

internal fun decodeBackupNovel(original: JSONObject, format: BackupProgressFormat = BackupProgressFormat.TOP): BackupNovel {
    val n = canonicalImportedNovel(original)
    val key = NovelKey(n.getLong("sourceId"), n.getString("url"))
    val rawChapters = n.objects("chapters")
    val chapters = rawChapters.map { c ->
        Chapter(c.getString("url"), c.optString("name"), c.optLong("uploadDate", 0L),
            c.optDouble("chapterNumber", -1.0).toFloat(), locked = c.optNullableBoolean("locked") ?: false)
    }.distinctBy { it.url }
    val read = LinkedHashSet<String>()
    val incognito = LinkedHashSet<String>()
    val privateMarks = LinkedHashMap<String, Int>()
    val firstReadAt = LinkedHashMap<String, Long>()
    for (c in rawChapters) {
        val url = c.getString("url")
        val pm = c.optInt("privateMark", 0)
        val legacyIncog = c.optBoolean("incognitoRead")
        val isRead = c.optBoolean("read")
        if (pm > 0) privateMarks[url] = pm
        if (legacyIncog || (pm > 0 && isRead)) {
            incognito += url
            privateMarks[url] = if (pm > 0) pm else 2
        } else if (isRead && pm == 0) {
            read += url
        }
        val first = c.optLong("firstReadAt", 0L)
        if (first > 0L) firstReadAt[url] = first
    }
    incognito -= read
    val novel = Novel(
        url = key.url,
        title = n.optString("title"),
        language = languageOf(n.optNullableString("language")),
        author = n.optNullableString("author"),
        description = n.optNullableString("description"),
        thumbnailUrl = n.optNullableString("thumbnailUrl"),
        genres = splitGenres(n.optString("genres")),
        status = statusOf(n.optInt("status", 0)),
        initialized = true,
    )
    return BackupNovel(
        key = key,
        novel = novel,
        chapters = chapters,
        readChapters = read,
        incognitoRead = incognito,
        privateMarks = privateMarks,
        firstReadAt = firstReadAt,
        progressFormat = format,
        progress = rawChapters.mapNotNull { c ->
            val raw = c.optDouble("readProgress", 0.0).takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 0.0
            val index = c.optInt("readAnchorItemIndex", -1).takeIf { it >= 0 }
            val offset = c.optInt("readAnchorItemOffset", -1).takeIf { it >= 0 }
            val privatePlace = c.optBoolean("privatePlace", false)
            val anchored = (index ?: 0) > 0 || (offset ?: 0) > 0
            val fraction = when {
                format == BackupProgressFormat.TOP -> raw
                c.optBoolean("read") && raw == 1.0 -> raw
                format == BackupProgressFormat.BOTTOM_EXCEPT_SYNCED && raw > 0 && !anchored -> raw
                else -> 0.0
            }
            if (fraction > 0 || anchored || privatePlace || (c.optBoolean("read") && c.has("readProgress"))) {
                c.getString("url") to PortableChapterProgress(fraction, index, offset, privatePlace = privatePlace)
            } else null
        }.toMap(),
        resumeChapterUrl = n.optNullableString("resumeChapterUrl"),
        favorite = n.optBoolean("favorite"),
        categoryName = n.optNullableString("categoryName"),
        lastReadAt = n.optLong("lastReadAt", 0L),
        lastUpdated = n.optLong("lastUpdated", 0L),
        userRating = n.optNullableInt("userRating")?.coerceIn(1, 10),
        alerts = NewChapterAlerts(
            notify = n.optBoolean("notifyOnNewChapters", false),
            notifyLocked = n.optBoolean("notifyOnNewLockedChapters", false),
            autoDownload = n.optBoolean("autoDownloadNewChapters", false),
        ),
        readerTextAlign = ReaderTextAlign.entries.getOrElse(n.optInt("readerTextAlign", 0)) { ReaderTextAlign.AUTO },
        chapterSortOrder = ChapterSort.entries.getOrElse(n.optInt("chapterSortOrder", 0)) { ChapterSort.NUMBER_ASC },
        overrides = NovelOverrides(
            title = n.optNullableString("overrideTitle"),
            author = n.optNullableString("overrideAuthor"),
            description = n.optNullableString("overrideDescription"),
            status = n.optNullableInt("overrideStatus")?.let(::statusOf),
            genres = n.optNullableString("overrideGenres")?.let(::splitGenres),
            customCoverUrl = n.optNullableString("customCoverUrl"),
        ),
    )
}

/**
 * A backup written before schema 10 names an imported book `epub:<hex>`; this version stores it
 * as `epub:sha256:<hex>`. Read it under the new name so a restore still finds the book.
 */
private fun canonicalImportedNovel(n: JSONObject): JSONObject {
    val url = n.optString("url")
    if (n.optLong("sourceId", -1) != ANDROID_LOCAL_SOURCE_ID || !ImportedBookIdentity.isLegacy(url)) return n
    val copy = JSONObject(n.toString()).put("url", ImportedBookIdentity.canonical(url))
    copy.optNullableString("resumeChapterUrl")?.let { copy.put("resumeChapterUrl", ImportedBookIdentity.canonical(it)) }
    copy.optJSONArray("chapters")?.let { chapters ->
        for (i in 0 until chapters.length()) chapters.optJSONObject(i)?.let { c ->
            c.optNullableString("url")?.let { c.put("url", ImportedBookIdentity.canonical(it)) }
        }
    }
    return copy
}

private fun BackupNovel.namedChapters() = chapters.map { it.url } + readChapters + incognitoRead + progress.keys + listOfNotNull(resumeChapterUrl)

private fun BackupNovel.numberedChapter(url: String): Int? =
    url.takeIf { it.startsWith("${key.url}/") }?.substring(key.url.length + 1)?.takeIf { Regex("[1-9][0-9]{0,8}").matches(it) }?.toInt()

/** Whether the entry names chapters, all as `<url>/<n>`: written by a version that numbered EPUB chapters, or a TXT's. */
internal fun BackupNovel.namesOnlyNumberedChapters(): Boolean =
    namedChapters().let { named -> named.isNotEmpty() && named.all { numberedChapter(it) != null } }

/**
 * A backup entry for an imported book that is stored here, in the chapters the book has here. The
 * file gives an imported book its chapters, so a backup never adds one.
 *
 * Before schema 10 an EPUB's chapters were `<url>/<n>`, numbered by the spine. A book whose
 * chapters are numbered still (a TXT, or an EPUB not imported again since) matches such a backup
 * as it is. A book whose chapters are keyed by the table of contents takes a backup that names
 * only numbered chapters by [numbering] ([ImportedBook.numbering] as URLs, from the kept file):
 * without it, those chapters cannot be placed and are left out. So are table-of-contents chapters
 * for a book still numbered here: only its file says which number each one is, and it has no kept
 * file. Importing the file again and restoring again places them.
 *
 * Schemas 10 and 11 wrote an EPUB chapter's path decoded, so such a backup is matched by that name too.
 */
internal fun BackupNovel.onImportedBook(book: SavedBook, numbering: List<String?>?): BackupNovel {
    val urls = book.chapters.map { it.url }
    val known = urls.toHashSet()
    val bookNumbered = urls == urls.indices.map { "${book.key.url}/${it + 1}" }
    val byNumber = !bookNumbered && namesOnlyNumberedChapters()
    val decoded by lazy { if (byNumber) emptyMap() else urls.associateBy { ImportedBookIdentity.decoded(book.key.url, it) } }
    fun chapter(url: String): String? = if (!byNumber) url.takeIf { it in known } ?: decoded[url]
        else numberedChapter(url)?.let { numbering?.getOrNull(it - 1) }?.takeIf { it in known }
    return mapChapters(::chapter)
}

/**
 * A source EPUB numbers chapters by position. As for a synced mark, a title from another
 * edition at that position is no evidence about the chapter here. Keep its reading beside
 * the list so a later file can find it by title. A backup never extends the file's list.
 *
 * An old number says which chapter it is by the lists saved with the book, as [app] counted.
 */
internal fun BackupNovel.onSourceBook(db: Connection, book: SavedBook, app: NumberingApp? = null): BackupNovel {
    val sources = SourceChapters(JdbcSyncSql(db))
    if (!sources.hasNovel(key)) {
        // What a book without identities lists stays its list, and these are not in it.
        if (book.chapters.all { isAbsentChapter(it.url) } || chapters.none { waitsBeside(key.url, it.url) && book.chapters.none { c -> c.url == it.url } }) return this
    } else if (book.chapters.all { isAbsentChapter(it.url) } && !sources.hasMoved(key)) return this
    val listed = book.chapters.associateBy { it.url }
    val moved = sources.hasMoved(key)
    val targets = mutableMapOf<String, String>()
    for (chapter in chapters) {
        val url = chapter.url
        val here = listed[url]
        if (here == null) {
            sources.chapterAt(key, url, chapter.name, null, app)?.takeIf { it in listed }?.let { targets[url] = it }
        } else if ((sources.has(key, url) || !moved) && !sources.isOfAnother(key, url, here.name, chapter.name, null)) targets[url] = url
    }
    if (targets.size < chapters.size) {
        // Reserve exact matches first. A unique, non-counting title can also identify a moved chapter
        // or one already kept beside the list by an earlier download or restore.
        val rows = SourceEdition.rows(db, key, book.chapters)
        val byTitle = matchBackupTitles(key.url, rows, chapters.map { it.name })
        val claimed = targets.values.toMutableSet()
        val beside = rows.mapNotNullTo(HashSet()) { row -> row.url.takeIf { it !in listed } }
        for (chapter in chapters) if (chapter.url in beside && claimed.add(chapter.url)) targets[chapter.url] = chapter.url
        for ((index, chapter) in chapters.withIndex()) {
            val url = chapter.url
            if (url in targets) continue
            val match = byTitle[index]?.url
            if (match != null && claimed.add(match)) {
                targets[url] = match
            } else if (url in readChapters || url in incognitoRead || url in progress) {
                // Ambiguous titles still need a stable address across repeated restores.
                // One that says which chapter it is once the book has moved keeps its address.
                val aside = if (!moved && waitsBeside(key.url, url)) url else absentBackupAddress(url, chapter.name)
                db.execute(
                    "INSERT OR IGNORE INTO source_chapter_identities (source_id, novel_url, chapter_url, titles, listed) VALUES (?, ?, ?, ?, 0)",
                    key.sourceId, key.url, aside, joinTitles(listOf(chapter.name)),
                )
                targets[url] = aside
            }
        }
    }
    val resume = resumeChapterUrl?.let { targets[it] ?: sources.chapterAt(key, it, null, null, app) }?.takeIf { it in listed }
    // An earlier version could list one document twice. Of its two entries the one that was read further says how far that was.
    val said = targets.keys.groupBy(targets::getValue).values.mapTo(HashSet()) { same ->
        same.maxWith(compareBy<String> { it in readChapters || it in incognitoRead }
            .thenBy { it !in privateMarks && progress[it]?.privatePlace != true }.thenBy { progress[it]?.fraction ?: 0.0 })
    }
    return mapChapters { url -> targets[url]?.takeIf { url in said } }.copy(chapters = emptyList(), resumeChapterUrl = resume,
        resumeAbsent = resumeChapterUrl != null && resume == null)
}

/**
 * Whether the numbers at the end of the chapter addresses can be those an app gave the chapters of an EPUB. Websites have
 * such addresses too. Where neither the book [here] nor its source ([hasEpubs]) says it, all chapters have to be as the apps
 * made them: the numbers from 0, the chapters from 1, and no date.
 */
internal fun BackupNovel.isNumberedEpub(db: Connection, here: SavedBook?, hasEpubs: Boolean?): Boolean {
    if (key.sourceId == ANDROID_LOCAL_SOURCE_ID) return false
    val sql = JdbcSyncSql(db)
    if (savedNumbers(sql, key) != null) return true
    hasEpubs?.let { return it }
    if (SourceChapters(sql).hasNovel(key)) return true
    return (here?.chapters.orEmpty() + chapters).all { chapter ->
        isAbsentChapter(chapter.url) || hasLastingAddress(chapter.url) ||
            chapter.uploadDate == 0L && sourceChapterPlace(key.url, chapter.url)?.let { it + 1f } == chapter.chapterNumber
    }
}

/**
 * A backup of the phone has the phone's numbers, and what those mean here only the file can say. Until the book has moved they
 * wait at addresses of their own ([chapterAddressOf]): they are no numbers of this app, and nothing is sent of them.
 */
internal fun BackupNovel.withOwnNumbers(db: Connection, app: NumberingApp?): BackupNovel {
    if (app != NumberingApp.PHONE || savedNumbers(JdbcSyncSql(db), key) != null) return this
    val places = chapters.mapNotNull { chapter -> sourceChapterPlace(key.url, chapter.url)?.let { chapter.url to it } }.toMap().ifEmpty { return this }
    val names = chapters.associate { it.url to it.name }
    return mapChapters { url -> places[url]?.let { chapterAddressOf(app, it, names.getValue(url)) } ?: url }.copy(occurrences = emptyList())
}

/**
 * What a restored backup with old chapter numbers leaves to be known: that this app counted them, for the day the file of the
 * novel comes, or with the file here already, the pages that app did not list and the reader was past. Those are returned,
 * to be noted as [PASSED]. [old] is the novel as it was before, and [stored] as it is now.
 */
internal fun BackupNovel.noteNumbers(db: Connection, old: SavedBook?, stored: SavedBook, app: NumberingApp?): List<ChapterKey> {
    val named = chapters.map { it.url } + readChapters + incognitoRead + progress.keys
    val numbered = named.filterTo(LinkedHashSet()) { sourceChapterPlace(key.url, it) != null }
    if (app == null || numbered.isEmpty()) return emptyList()
    val sql = JdbcSyncSql(db)
    val numbers = savedNumbers(sql, key)
    if (numbers == null) {
        val before = old?.let { it.readChapters + it.portableProgress.keys + listOfNotNull(it.position?.chapterUrl) }.orEmpty()
        val listed = stored.chapters.mapTo(HashSet()) { it.url }
        if (app == NumberingApp.COMPUTER) for (url in numbered) if (url in listed && url !in before) {
            putNumberedMark(sql, ChapterKey(key, url), FROM_COMPUTER)
        }
        return emptyList()
    }
    val counted = numbers.of(app)?.mapNotNullTo(HashSet()) { it.address } ?: return emptyList()
    val touched = stored.portableProgress.keys + stored.firstReadAt.keys + stored.readChapters
    return stored.chapters.newPagesRead { chapter -> if (chapter.url in counted) chapter.url in stored.readChapters else null }
        .filter { it.url !in touched }.map { ChapterKey(key, it.url) }
}

internal fun BackupNovel.mapChapters(chapter: (String) -> String?): BackupNovel {
    return copy(
        chapters = chapters.mapNotNull { c -> chapter(c.url)?.let { c.copy(url = it) } }.distinctBy { it.url },
        readChapters = readChapters.mapNotNullTo(LinkedHashSet(), chapter),
        incognitoRead = incognitoRead.mapNotNullTo(LinkedHashSet(), chapter),
        privateMarks = privateMarks.mapNotNull { (url, value) -> chapter(url)?.let { it to value } }.toMap(),
        firstReadAt = firstReadAt.mapNotNull { (url, value) -> chapter(url)?.let { it to value } }.toMap(),
        progress = progress.mapNotNull { (url, value) -> chapter(url)?.let { it to value } }.toMap(),
        resumeChapterUrl = resumeChapterUrl?.let(chapter),
    )
}

/**
 * Writes a version-2 backup Android can restore: library novels plus any novel with read
 * chapters or progress. Written to a temporary file
 * first so an interrupted save never leaves a truncated backup behind.
 */
internal fun writeBackup(
    path: Path,
    books: List<SavedBook>,
    categories: List<DesktopCategory>,
    repositories: List<RepositoryView>,
    appVersion: String,
    now: Long,
    readerSettings: DesktopReaderSettings? = null,
    nuBookmarks: List<JSONObject> = emptyList(),
    /** Written as Android's manual links preference; [ANDROID_NU_LINKS_PREFERENCE]. */
    nuLinks: String? = null,
    recovery: Boolean = false,
    readPages: (ChapterKey) -> List<NovelPage>? = { null },
) {
    val categoryNames = categories.associate { it.id to it.name }
    val root = JSONObject()
        .put("version", BACKUP_VERSION)
        .put("createdAt", now)
        .put("appVersionCode", 0)
        .put("appVersionName", "desktop-$appVersion")
        .put("categories", JSONArray(categories.map {
            // Desktop shelves are real named categories; Android backups use isDefault=true only for the synthetic uncategorized bucket.
            JSONObject().put("name", it.name).put("order", it.sortOrder).put("isDefault", false).put("isHidden", it.isHidden)
        }))
        .put("repos", JSONArray(repositories.filterNot { it.builtin }.map {
            JSONObject().put("name", it.id).put("indexUrl", it.indexUrl).put("enabled", it.enabled).put("addedAt", 0)
        }))
        .put("preferences", JSONArray((readerSettings?.toBackupPreferences().orEmpty() +
            listOfNotNull(nuLinks?.let { BackupPreference(ANDROID_NU_LINKS_PREFERENCE, "s", it) })).map {
            JSONObject().put("key", it.key).put("type", it.type).put("value", it.value)
        }))
        .put("nuBookmarks", JSONArray(nuBookmarks))
        .put("novels", JSONArray(books.filter { recovery || it.hasBackupData() }.map { book ->
            encodeBackupNovel(book, book.categoryId?.let(categoryNames::get), readPages, recovery)
        }))
    val parent = path.toAbsolutePath().parent
    Files.createDirectories(parent)
    val staging = Files.createTempFile(parent, ".grimoire-backup-", ".tmp")
    try {
        GZIPOutputStream(Files.newOutputStream(staging)).use { it.write(root.toString().toByteArray(Charsets.UTF_8)) }
        try { Files.move(staging, path, ATOMIC_MOVE, REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(staging, path, REPLACE_EXISTING) }
    } finally {
        Files.deleteIfExists(staging)
    }
}

internal fun SavedBook.hasBackupData(): Boolean =
    favorite || readChapters.isNotEmpty() || portableProgress.isNotEmpty() || position != null || resumeChapterUrl != null

internal fun SavedBook.backupChapters(recovery: Boolean) = chapters.filter {
    it.url in readChapters || it.url in portableProgress || it.url == resumeChapterUrl || it.url == position?.chapterUrl ||
        recovery && (it.url in firstReadAt || it.url in incognitoMarks)
}

private fun encodeBackupNovel(
    book: SavedBook, categoryName: String?, readPages: (ChapterKey) -> List<NovelPage>?, recovery: Boolean,
): JSONObject {
    val n = book.novel
    val o = book.overrides
    val kept = book.backupChapters(recovery)
    return JSONObject()
        .put("sourceId", book.key.sourceId)
        .put("url", book.key.url)
        .put("title", n.title)
        .put("thumbnailUrl", n.thumbnailUrl?.takeUnless { it.startsWith("data:") } ?: JSONObject.NULL)
        .put("author", n.author ?: JSONObject.NULL)
        .put("description", n.description ?: JSONObject.NULL)
        .put("genres", n.genres.joinToString(","))
        .put("status", n.status.ordinal)
        .put("favorite", book.favorite)
        .put("lastUpdated", book.lastUpdated)
        .put("chapterSortOrder", book.chapterSortOrder.ordinal)
        .put("categoryName", categoryName ?: JSONObject.NULL)
        .put("lastReadAt", book.lastReadAt)
        .put("resumeChapterUrl", book.resumeChapterUrl ?: book.position?.chapterUrl)
        .put("userRating", book.userRating ?: JSONObject.NULL)
        .put("notifyOnNewChapters", book.alerts.notify)
        .put("notifyOnNewLockedChapters", book.alerts.notifyLocked)
        .put("autoDownloadNewChapters", book.alerts.autoDownload)
        .put("language", n.language.displayName)
        .put("readerTextAlign", book.readerTextAlign.ordinal)
        .put("customCoverUrl", o.customCoverUrl ?: JSONObject.NULL)
        .put("overrideTitle", o.title ?: JSONObject.NULL)
        .put("overrideAuthor", o.author ?: JSONObject.NULL)
        .put("overrideDescription", o.description ?: JSONObject.NULL)
        .put("overrideStatus", o.status?.ordinal ?: JSONObject.NULL)
        .put("overrideGenres", o.genres?.joinToString(",") ?: JSONObject.NULL)
        .put("chapters", JSONArray(kept.map { c ->
            val incognito = c.url in book.incognitoMarks || c.url in book.incognitoRead
            val priorFirstReadAt = if (incognito) book.incognitoMarks[c.url] else null
            // Matches Android's BackupChapter v2 wire format: read = true paired with privateMark (1: mark private,
            // 2: mark and firstReadAt private) and privatePlace. Older builds ignore privateMark/privatePlace.
            val privateMark = if (!incognito) 0 else if (priorFirstReadAt == null) 2 else 1
            val read = c.url in book.readChapters
            var progress = book.portableProgress[c.url]
            val privatePlace = progress?.privatePlace == true
            if (progress?.index == null) {
                val legacy = book.position?.takeIf { it.chapterUrl == c.url && !it.portableFallback }
                if (legacy != null || progress?.anchorFraction != null) {
                    val pages = if (c.locked) null else readPages(ChapterKey(book.key, c.url))
                    val ordinal = legacy?.paragraph ?: pages?.let { progress?.toDesktopViewport(it)?.index }
                    if (ordinal != null) {
                        val index = pages?.androidItemIndex(ordinal) ?: (ordinal.coerceAtMost(Int.MAX_VALUE - 1) + 1)
                        progress = PortableChapterProgress(progress?.fraction ?: 0.0, index, 0, privatePlace = privatePlace)
                    }
                }
            }
            JSONObject()
                .put("url", c.url)
                .put("name", c.name)
                .put("uploadDate", c.uploadDate)
                .put("chapterNumber", c.chapterNumber.toDouble())
                .put("read", read)
                .apply {
                    if (incognito && read) put("incognitoRead", true)
                    if (privateMark > 0) put("privateMark", privateMark)
                    if (privatePlace) put("privatePlace", true)
                    book.firstReadAt[c.url]?.let { put("firstReadAt", it) }
                }
                .put("readProgress", progress?.fraction ?: if (read && !incognito) 1.0 else 0.0)
                .put("readAnchorItemIndex", progress?.index)
                .put("readAnchorItemOffset", progress?.offset)
                .put("locked", c.locked)
        }))
}

/** Android writes the language's display name; codes and enum names are accepted too. */
internal fun languageOf(value: String?): Language {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return Language.UNKNOWN
    return Language.entries.firstOrNull { it.displayName.equals(text, true) || it.name.equals(text, true) }
        ?: Language.fromCode(text.substringBefore('-'))
}

private fun statusOf(ordinal: Int) = NovelStatus.entries.getOrElse(ordinal) { NovelStatus.UNKNOWN }

private fun splitGenres(text: String) = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

internal fun defaultBackupFileName(now: LocalDateTime = LocalDateTime.now()): String =
    "grimoire_backup_${now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss"))}.json.gz"

private fun JSONObject.objects(name: String): List<JSONObject> =
    optJSONArray(name)?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()

private fun JSONObject.optNullableString(name: String): String? =
    if (has(name) && !isNull(name)) getString(name).takeIf { it.isNotBlank() } else null

private fun JSONObject.optNullableInt(name: String): Int? = if (has(name) && !isNull(name)) getInt(name) else null

private fun JSONObject.optNullableBoolean(name: String): Boolean? = if (has(name) && !isNull(name)) getBoolean(name) else null
