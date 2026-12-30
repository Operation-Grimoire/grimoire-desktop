package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import org.json.JSONObject

/** Reader display choices; same ranges and defaults as the Android reader. */
data class DesktopReaderSettings(
    val fontSize: Int = 16,
    val lineHeightTimes10: Int = 16,
    val paragraphSpacing: Int = 16,
    val font: ReaderFont = ReaderFont.DEFAULT,
    /** Null follows the app's light or dark theme. */
    val colorTheme: ReaderColorTheme? = null,
    val textAlign: ReaderTextAlign = ReaderTextAlign.AUTO,
    val showChapterPercent: Boolean = true,
    val showBookPercent: Boolean = true,
    val grimoireEasterEgg: Boolean = true,
    val markAsReadStrategy: MarkAsReadStrategy = MarkAsReadStrategy.PARAGRAPHS_FROM_END,
    val markAsReadThreshold: Int = 95,
    val markAsReadParagraphsFromEnd: Int = 3,
    val hideInlineImages: Boolean = false,
    // Desktop-only layout and speech preferences. Excluded from Android backups.
    val desktopOptions: String? = null,
) {
    /** Clamps to the ranges the settings sheet offers. */
    fun normalized() = copy(
        fontSize = fontSize.coerceIn(12, 32),
        lineHeightTimes10 = lineHeightTimes10.coerceIn(10, 30),
        paragraphSpacing = paragraphSpacing.coerceIn(0, 32),
        markAsReadThreshold = markAsReadThreshold.coerceIn(50, 100),
        markAsReadParagraphsFromEnd = markAsReadParagraphsFromEnd.coerceIn(0, 20),
    )
}

internal fun DesktopReaderSettings.encode(): String = JSONObject()
    .put("fontSize", fontSize).put("lineHeightTimes10", lineHeightTimes10).put("paragraphSpacing", paragraphSpacing)
    .put("font", font.name).put("colorTheme", colorTheme?.name ?: "").put("textAlign", textAlign.name)
    .put("showChapterPercent", showChapterPercent).put("showBookPercent", showBookPercent)
    .put("grimoireEasterEgg", grimoireEasterEgg)
    .put("markAsReadStrategy", markAsReadStrategy.name)
    .put("markAsReadThreshold", markAsReadThreshold)
    .put("markAsReadParagraphsFromEnd", markAsReadParagraphsFromEnd)
    .put("hideInlineImages", hideInlineImages)
    .put("desktopOptions", desktopOptions)
    .toString()

/** Missing, unknown or malformed values fall back to their defaults one by one. */
internal fun decodeReaderSettings(raw: String?): DesktopReaderSettings {
    val defaults = DesktopReaderSettings()
    val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return defaults
    fun <T : Enum<T>> enum(key: String, entries: List<T>, fallback: T?) =
        json.optString(key).let { name -> entries.firstOrNull { it.name == name } } ?: fallback
    return DesktopReaderSettings(
        fontSize = json.optInt("fontSize", defaults.fontSize),
        lineHeightTimes10 = json.optInt("lineHeightTimes10", defaults.lineHeightTimes10),
        paragraphSpacing = json.optInt("paragraphSpacing", defaults.paragraphSpacing),
        font = enum("font", ReaderFont.entries, defaults.font)!!,
        colorTheme = enum("colorTheme", ReaderColorTheme.entries, null),
        textAlign = enum("textAlign", ReaderTextAlign.entries, defaults.textAlign)!!,
        showChapterPercent = json.optBoolean("showChapterPercent", defaults.showChapterPercent),
        showBookPercent = json.optBoolean("showBookPercent", defaults.showBookPercent),
        grimoireEasterEgg = json.optBoolean("grimoireEasterEgg", defaults.grimoireEasterEgg),
        markAsReadStrategy = enum("markAsReadStrategy", MarkAsReadStrategy.entries, defaults.markAsReadStrategy)!!,
        markAsReadThreshold = json.optInt("markAsReadThreshold", defaults.markAsReadThreshold),
        markAsReadParagraphsFromEnd = json.optInt("markAsReadParagraphsFromEnd", defaults.markAsReadParagraphsFromEnd),
        desktopOptions = json.optString("desktopOptions").takeIf { it.isNotBlank() }?.let {
            runCatching { readerOptions(JSONObject(it)) }.getOrNull()
        },
        hideInlineImages = json.optBoolean("hideInlineImages", defaults.hideInlineImages),
    ).normalized()
}

internal data class BackupPreference(val key: String, val type: String, val value: String)

// Android's short type codes mirror its DataStore types. Only these reader keys cross platforms.
internal fun DesktopReaderSettings.toBackupPreferences(): List<BackupPreference> = listOf(
    BackupPreference("reader_font_size", "i", fontSize.toString()),
    BackupPreference("reader_line_height_x10", "i", lineHeightTimes10.toString()),
    BackupPreference("reader_paragraph_spacing", "i", paragraphSpacing.toString()),
    BackupPreference("reader_font", "s", font.name),
    BackupPreference("reader_color_theme", "s", colorTheme?.name.orEmpty()),
    BackupPreference("reader_show_chapter_progress_percent", "b", showChapterPercent.toString()),
    BackupPreference("reader_show_novel_progress_percent", "b", showBookPercent.toString()),
    BackupPreference("reader_grimoire_easter_egg_enabled", "b", grimoireEasterEgg.toString()),
    BackupPreference("reader_mark_as_read_strategy", "s", markAsReadStrategy.name),
    BackupPreference("reader_mark_as_read_threshold", "i", markAsReadThreshold.toString()),
    BackupPreference("reader_mark_as_read_paragraphs_from_end", "i", markAsReadParagraphsFromEnd.toString()),
    BackupPreference("reader_hide_inline_images", "b", hideInlineImages.toString()),
)

private val portableReaderTypes = DesktopReaderSettings().toBackupPreferences().associate { it.key to it.type }

internal fun isPortableReaderPreference(pref: BackupPreference): Boolean = portableReaderTypes[pref.key] == pref.type

internal fun DesktopReaderSettings.withBackupPreferences(preferences: List<BackupPreference>): DesktopReaderSettings {
    val values = preferences.filter(::isPortableReaderPreference).associate { it.key to it.value }
    fun int(key: String, fallback: Int) = values[key]?.toIntOrNull() ?: fallback
    fun bool(key: String, fallback: Boolean) = values[key]?.toBooleanStrictOrNull() ?: fallback
    val theme = values["reader_color_theme"]
    return copy(
        fontSize = int("reader_font_size", fontSize),
        lineHeightTimes10 = int("reader_line_height_x10", lineHeightTimes10),
        paragraphSpacing = int("reader_paragraph_spacing", paragraphSpacing),
        font = ReaderFont.entries.firstOrNull { it.name == values["reader_font"] } ?: font,
        colorTheme = if (theme == "") null else ReaderColorTheme.entries.firstOrNull { it.name == theme } ?: colorTheme,
        showChapterPercent = bool("reader_show_chapter_progress_percent", showChapterPercent),
        showBookPercent = bool("reader_show_novel_progress_percent", showBookPercent),
        grimoireEasterEgg = bool("reader_grimoire_easter_egg_enabled", grimoireEasterEgg),
        markAsReadStrategy = MarkAsReadStrategy.entries.firstOrNull { it.name == values["reader_mark_as_read_strategy"] } ?: markAsReadStrategy,
        markAsReadThreshold = int("reader_mark_as_read_threshold", markAsReadThreshold),
        markAsReadParagraphsFromEnd = int("reader_mark_as_read_paragraphs_from_end", markAsReadParagraphsFromEnd),
        hideInlineImages = bool("reader_hide_inline_images", hideInlineImages),
    ).normalized()
}

/** Chapters in reading order: ascending [Chapter.chapterNumber] when all are numbered, or reversed when newest-first. */
internal fun readingOrder(chapters: List<Chapter>): List<Chapter> {
    if (chapters.size < 2) return chapters
    if (chapters.all { it.chapterNumber >= 0f }) return chapters.sortedBy { it.chapterNumber }
    val firstNumbered = chapters.firstOrNull { it.chapterNumber >= 0f } ?: return chapters
    val lastNumbered = chapters.last { it.chapterNumber >= 0f }
    return if (firstNumbered.chapterNumber > lastNumbered.chapterNumber) chapters.asReversed() else chapters
}

/** The nearest readable chapter before ([step] = -1) or after ([step] = 1) [current] in reading order. */
internal fun adjacentChapter(chapters: List<Chapter>, current: Chapter, step: Int): Chapter? {
    val ordered = readingOrder(chapters)
    val index = ordered.indexOfFirst { it.url == current.url }
    if (index < 0) return null
    return generateSequence(index + step) { it + step }
        .takeWhile { it in ordered.indices }
        .map { ordered[it] }
        .firstOrNull { !it.locked }
}

internal fun readerOptions(params: JSONObject): String {
    val result = JSONObject()
    for (key in listOf("readerWidth", "margins", "paginated", "readerRtl", "hideChrome", "customFont",
        "voice", "cloudSpeech", "cloudVoice", "cloudModel", "rate", "pitch", "autoAdvance")) {
        when (val value = params.opt(key)) {
            is Boolean, is Number -> result.put(key, value)
            is String -> result.put(key, value.take(512))
        }
    }
    return result.toString()
}
