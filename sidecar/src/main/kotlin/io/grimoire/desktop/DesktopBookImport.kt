package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.EpubBlock
import io.grimoire.reading.epub.EpubDocument
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.IdentityHashMap
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/** [inLibrary] when the same file is in the library already, so importing it only opens it. */
data class BookImportPreview(val title: String, val author: String?, val chapterCount: Int, val inLibrary: Boolean = false)

/** [id] names the chapter inside the book; its URL is `<novel URL>/<id>`. */
internal data class ImportedChapter(
    val title: String,
    val content: List<PageContent>,
    val id: String,
    /**
     * The content the parser before schema 10 stored, when it was not [content]. It left out the
     * heading that said its own title, which the table of contents may word differently.
     */
    val oldContent: List<PageContent>? = null,
    /** Its document in the archive of an EPUB, by the exact name there. */
    val file: String? = null,
)

/**
 * A parsed book file. [original] is the file as imported; the library keeps it, because the
 * novel is keyed by its hash and a later upload or re-parse needs the same bytes. [numbering] is
 * what each number named before schema 10, when chapters were `<url>/<n>`: that parser made a
 * chapter of each readable spine item, a document again each time the spine listed it, and
 * judged readability with its own titles.
 */
internal class ImportedBook(
    val novel: Novel,
    val chapters: List<ImportedChapter>,
    val format: String,
    val sha256: String,
    val original: Path,
    /** One entry per old number: the chapter id it names now, or null when that chapter has none now. */
    val numbering: List<String?>,
) {
    fun chapterList(): List<Chapter> = chapters.mapIndexed { index, chapter ->
        Chapter("${novel.url}/${chapter.id}", chapter.title, 0L, (index + 1).toFloat())
    }
}

/**
 * How an imported book is keyed: source 0 and `<format>:sha256:<hex>`, the SHA-256 of the original
 * file. An EPUB chapter's URL is `<novel URL>/<href>#<fragment>` of the table-of-contents entry that
 * opens it, not a position, so a change in how the parser groups entries keeps the ids. The href is
 * the archive path from the root of the EPUB in the canonical form of [SyncIds], the same on Android
 * (Operation-Grimoire/grimoire `docs/sync.md`, "Canonical EPUB IDs"): percent-encoded, as the
 * fragment is. A spine document no table-of-contents entry points to uses its own path. A TXT file
 * has no table of contents, so its chapters stay numbered from 1.
 *
 * Imported books keyed this way sync under [SYNC_SOURCE_ID] ([LocalBooks.SOURCE_ID]), as on Android, and
 * their files go to the Book Locker ([DesktopBookLocker]). [wireSource] and [localSource] map the source
 * between this library and the service; [syncNovelId] and [syncChapterId] are the ids they sync under.
 */
internal object ImportedBookIdentity {
    /** The source of an imported book in sync ids, on every platform. In the library here it is [ANDROID_LOCAL_SOURCE_ID]. */
    const val SYNC_SOURCE_ID = -1L

    /** Before schema 10: `epub:<hex>` or `txt:<hex>`, chapters `<url>/<index>`. */
    private val legacy = Regex("^(epub|txt):([0-9a-f]{64})(/.*)?$")

    fun novelUrl(format: String, sha256: String) = "$format:sha256:$sha256"

    /** An imported book's novel or chapter URL as this version writes it. Any other URL comes back unchanged. */
    fun canonical(url: String): String =
        legacy.matchEntire(url)?.groupValues?.let { (_, format, hash, rest) -> novelUrl(format, hash) + rest } ?: url

    fun isLegacy(url: String) = legacy.matches(url)

    /**
     * The source of a book on the service: [SYNC_SOURCE_ID] for an imported book keyed by its file, the
     * book's own for any other. Null for an imported book with an older key, which stays on this computer.
     */
    fun wireSource(key: NovelKey): Long? = when {
        key.sourceId != ANDROID_LOCAL_SOURCE_ID -> key.sourceId
        LocalBooks.parse(key.url) != null -> SYNC_SOURCE_ID
        else -> null
    }

    /**
     * The source here of a novel the service holds under [sourceId]: the local one for an imported book
     * keyed by its file. Null for one this library cannot hold: another negative source, the local source
     * itself on the wire, or an imported book under a key this version does not read.
     */
    fun localSource(sourceId: Long, novelUrl: String): Long? = when {
        sourceId == SYNC_SOURCE_ID -> ANDROID_LOCAL_SOURCE_ID.takeIf { LocalBooks.parse(novelUrl) != null }
        sourceId <= ANDROID_LOCAL_SOURCE_ID -> null
        else -> sourceId
    }

    /** The key an imported book keyed by its file has here, or null when [novelUrl] is not one. */
    fun localKey(novelUrl: String): NovelKey? = LocalBooks.parse(novelUrl)?.let { NovelKey(ANDROID_LOCAL_SOURCE_ID, novelUrl) }

    /** The sync id of an imported book keyed by its file (EPUB or TXT), or null for any other book. */
    fun syncNovelId(novel: NovelKey): String? =
        novel.takeIf { it.sourceId == ANDROID_LOCAL_SOURCE_ID }?.let { LocalBooks.parse(it.url) }?.novelId

    /**
     * The sync id of an imported book's chapter. An EPUB chapter is named by its place in the book; one
     * that has only a number has none: its book was imported before schema 10, and gets its chapters'
     * names when the same file is imported again. A TXT chapter is its number from 1.
     */
    fun syncChapterId(chapter: ChapterKey): String? {
        val book = chapter.novel.takeIf { it.sourceId == ANDROID_LOCAL_SOURCE_ID }?.let { LocalBooks.parse(it.url) } ?: return null
        val id = chapterId(chapter.novel.url, chapter.url) ?: return null
        return when (book.format) {
            LocalBookFormat.EPUB -> id.takeUnless(NUMBER::matches)?.let { SyncIds.epubChapterId(book.novelId, chapter.novel.url, "", it) }
            LocalBookFormat.TXT -> id.takeIf(NUMBER::matches)?.let { SyncIds.chapterId(book.novelId, chapter.url) }
        }
    }

    /** Whether the chapter at [chapterUrl] of [novel] syncs: any of a source that others know too, and an imported book's that has a sync id. */
    fun syncsChapter(novel: NovelKey, chapterUrl: String): Boolean = !isAbsentChapter(chapterUrl) && (
        novel.sourceId != ANDROID_LOCAL_SOURCE_ID || syncChapterId(ChapterKey(novel, chapterUrl)) != null)

    /** The part of a chapter's URL that names it inside the book, or null when the chapter is not [novelUrl]'s. */
    private fun chapterId(novelUrl: String, chapterUrl: String): String? =
        chapterUrl.takeIf { it.startsWith("$novelUrl/") }?.substring(novelUrl.length + 1)?.takeIf(String::isNotEmpty)

    /**
     * A chapter URL of the EPUB [novelUrl] as schemas 10 and 11 wrote it, with its path and fragment
     * decoded, in the canonical form. Any other URL comes back unchanged. A `#` ends the path: a
     * document with one in its own name cannot be told from a fragment.
     */
    fun encoded(novelUrl: String, chapterUrl: String): String {
        val id = chapterId(novelUrl, chapterUrl)?.takeUnless(NUMBER::matches) ?: return chapterUrl
        val fragment = id.substringAfter('#', "").replace("%", "%25")
        return runCatching { SyncIds.epubChapterUrl(novelUrl, "", archiveHref(id.substringBefore('#')) + "#" + fragment) }.getOrDefault(chapterUrl)
    }

    /** The other way round: what schemas 10 and 11 called the chapter with this canonical URL. A backup of theirs names it so. */
    fun decoded(novelUrl: String, chapterUrl: String): String =
        chapterId(novelUrl, chapterUrl)?.let { "$novelUrl/${URLDecoder.decode(it, Charsets.UTF_8)}" } ?: chapterUrl

    /** `<n>`: a chapter of a TXT, or of an EPUB that schema 9 or older imported. */
    private val NUMBER = Regex("[1-9][0-9]*")

    /** The hash a novel URL names, or null when it is not an imported book's. */
    fun sha256(novelUrl: String): String? = Regex("^(?:epub|txt):sha256:([0-9a-f]{64})$").matchEntire(novelUrl)?.groupValues?.get(1)
}

private const val MAX_TXT_BYTES = 32 * 1024 * 1024
private const val MAX_COVER_BYTES = 96 * 1024
private const val MAX_INLINE_IMAGES_BYTES = 32 * 1024 * 1024

/**
 * Unpack caps matching Android's `EpubLimits` (16 MB per document, 64 MB per image, 1 GB per book),
 * counted by actual bytes read rather than ZIP headers.
 */
internal data class EpubUnpackLimits(
    val document: Long = 16L * 1024 * 1024,
    val image: Long = 64L * 1024 * 1024,
    val book: Long = 1024L * 1024 * 1024,
    val inlineImages: Int = MAX_INLINE_IMAGES_BYTES,
)

/**
 * Tiny 1x1 transparent PNG placeholder used for non-raster image files in an EPUB (e.g. SVG, AVIF, BMP)
 * so they remain an image block (500 letters in TextPlaces) without blowing the inline image budget.
 */
internal const val NON_RASTER_IMAGE_PLACEHOLDER =
    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII="
/**
 * A line that starts a chapter of a TXT file: Android's `TxtParser` rule, so a file imported on either
 * platform splits into the same chapters, `<novel URL>/<n>` from 1, and its read state syncs.
 */
private val englishHeading = Regex(
    "^Chapter[\\t ]+(?:[0-9]+|[IVXLCDM]+)(?:[\\t]*[:.\\-–—][\\t ]*.*|[\\t ]+.*)?$",
    RegexOption.IGNORE_CASE,
)
private val cjkHeading = Regex("^第[0-9零〇一二三四五六七八九十百千两]+[章节回卷話话].*$")
private const val MAX_HEADING_LENGTH = 120

internal fun isTxtChapterHeading(line: String) =
    line.length <= MAX_HEADING_LENGTH && (englishHeading.matches(line) || cjkHeading.matches(line))

/**
 * Reads the EPUB or TXT file at [path]. [originalName] is the name the file was imported under, when
 * [path] is not it, such as a copy a download from the Book Locker put among the originals: a book with
 * no title of its own takes its name.
 */
internal fun parseLocalBook(
    path: Path,
    originalName: String? = null,
    limits: EpubUnpackLimits = EpubUnpackLimits(),
    identified: (NovelKey) -> Unit = {},
): ImportedBook {
    val fileName = path.fileName.toString()
    val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    require(extension == "epub" || extension == "txt") { "Choose an EPUB or TXT file" }
    val limit = if (extension == "epub") LocalBooks.MAX_FILE_SIZE else MAX_TXT_BYTES.toLong()
    require(Files.isRegularFile(path) && Files.size(path) in 1L..limit) {
        if (extension == "epub") "EPUB files must be between 1 byte and 100 MB" else "Book files must be between 1 byte and 32 MB"
    }
    val fallback = (originalName ?: fileName).substringAfterLast('/').substringAfterLast('\\')
        .substringBeforeLast('.').trim().ifBlank { "Imported book" }
    val hash = Files.newInputStream(path).use(LocalBooks::sha256)
    val url = ImportedBookIdentity.novelUrl(extension, hash)
    identified(NovelKey(ANDROID_LOCAL_SOURCE_ID, url))
    val (novel, chapters, numbering) = if (extension == "txt") {
        readTxt(Files.newInputStream(path).use { it.readLimited(MAX_TXT_BYTES) }, url, fallback).let { (novel, chapters) -> Triple(novel, chapters, chapters.map<ImportedChapter, String?> { it.id }) }
    } else {
        try {
            readEpub(path, url, fallback, limits)
        } catch (damaged: IOException) {
            throw IllegalArgumentException("This EPUB file is damaged or not a valid archive", damaged)
        }
    }
    require(chapters.isNotEmpty()) { "The book contains no readable chapters" }
    return ImportedBook(novel, chapters, extension, hash, path, numbering)
}

/** The file of a source EPUB as this version stores it. Without [addresses] its chapters only have numbers. */
internal class SourceBook(val novel: Novel, val chapters: List<ImportedChapter>, val addresses: SourceAddresses?)

/**
 * Reads the EPUB an [io.grimoire.api.source.epub.EpubSource] delivered, whose SHA-256 is [sha256], as an imported one: with
 * the chapters both apps find in it, by their lasting addresses. A file that only the reader of earlier versions takes
 * keeps its chapter numbers, unless [lasting]: a book that has lasting addresses never gets numbers again.
 */
internal fun readSourceBook(
    path: Path, sha256: String, url: String, fallback: String, lasting: Boolean = false, limits: EpubUnpackLimits = EpubUnpackLimits(),
): SourceBook {
    var refusal: Exception? = null
    val shared = try {
        val (novel, chapters) = readEpub(path, url, fallback.ifBlank { "Untitled book" }, limits)
        if (chapters.isEmpty()) null else SourceAddresses.of(path.toFile(), sha256, chapters)?.let { SourceBook(novel, chapters, it) }
    } catch (limit: IllegalArgumentException) {
        null.also { refusal = limit }
    } catch (corrupt: ZipException) {
        null.also { refusal = corrupt }
    } catch (cut: EOFException) {
        null.also { refusal = cut }
    }
    if (shared != null) return shared
    if (lasting) throw IllegalArgumentException(refusal?.message ?: "The book contains no readable chapters", refusal)
    val (novel, chapters) = parseSourceEpub(path, url, fallback, limits)
    return SourceBook(novel, chapters, null)
}

/**
 * The EPUB an [io.grimoire.api.source.epub.EpubSource] delivered for a novel, as versions before the shared chapter list
 * read it: chapters `<novelUrl>/<index>`, with the same unpack safety caps. Only for a file [readSourceBook] cannot take.
 */
internal fun parseSourceEpub(bytes: ByteArray, url: String, fallback: String): Pair<Novel, List<ImportedChapter>> {
    return withSourceFile(bytes) { parseSourceEpub(it, url, fallback) }
}

internal inline fun <T> withSourceFile(bytes: ByteArray, read: (Path) -> T): T {
    require(bytes.isNotEmpty()) { "The source returned an empty EPUB" }
    val staged = Files.createTempFile("grimoire-source-", ".epub")
    return try {
        Files.write(staged, bytes)
        read(staged)
    } finally {
        Files.deleteIfExists(staged)
    }
}

internal fun parseSourceEpub(
    path: Path, url: String, fallback: String, limits: EpubUnpackLimits = EpubUnpackLimits(),
): Pair<Novel, List<ImportedChapter>> {
    val (novel, chapters) = try {
        readLegacySourceEpub(path, url, fallback.ifBlank { "Untitled book" }, limits)
    } catch (corrupt: ZipException) {
        throw IllegalArgumentException("The source's file is not a valid EPUB", corrupt)
    }
    require(chapters.isNotEmpty()) { "The book contains no readable chapters" }
    return novel to chapters
}

private fun localNovel(url: String, title: String, lang: String = "", author: String? = null, cover: String? = null,
                       description: String? = null) =
    Novel(url, title, languageOf(lang), author = author, description = description, thumbnailUrl = cover, status = NovelStatus.COMPLETED, initialized = true)

/** The lines under one heading of a TXT file. */
private class TxtSection(val heading: String) {
    val lines = mutableListOf<String>()

    /** Whether a blank line stands between two lines of text, and not only next to the heading. */
    val hasBlankLines get() = lines.dropWhile(String::isBlank).dropLastWhile(String::isBlank).any(String::isBlank)
    val hasManyLines get() = lines.count(String::isNotBlank) > 1

    /** The lines of each paragraph. With [lineParagraphs] each line is one. */
    fun paragraphs(lineParagraphs: Boolean): List<List<String>> {
        val paragraphs = mutableListOf<MutableList<String>>()
        var open = false
        for (line in lines) {
            if (line.isBlank()) { open = false; continue }
            if (open && !lineParagraphs) paragraphs.last() += line else paragraphs += mutableListOf(line)
            open = true
        }
        return paragraphs
    }
}

/**
 * Splits into the chapters Android's `TxtParser` makes. Text before the first heading is a chapter named
 * after the file, as there, so its title and the numbers of the chapters after it agree on both platforms.
 *
 * A blank line ends a paragraph. Where most chapters have none between their lines, each line is a paragraph
 * of its own; otherwise a paragraph that the file wrapped at its width becomes one line again, and the breaks of
 * any other, such as verse, are kept ([TxtWrapping]).
 */
private fun readTxt(bytes: ByteArray, url: String, title: String): Pair<Novel, List<ImportedChapter>> {
    // As Android's TxtParser: the charset from a sample, a byte-order mark taken off the first line only.
    val text = String(bytes, txtCharset(bytes)).removePrefix("\uFEFF")
    val sections = mutableListOf(TxtSection(title))
    text.lineSequence().forEach { raw ->
        val line = raw.trim()
        if (isTxtChapterHeading(line)) sections += TxtSection(line) else sections.last().lines += raw
    }
    // A title page before the first heading says nothing about how the chapters are written.
    val chaptersOnly = sections.drop(1).ifEmpty { sections }
    val lineParagraphs = chaptersOnly.count { it.hasManyLines && !it.hasBlankLines } > chaptersOnly.count { it.hasBlankLines }
    val paragraphs = sections.map { it.paragraphs(lineParagraphs) }
    val wrapping = TxtWrapping.of(paragraphs.flatten())
    val chapters = mutableListOf<ImportedChapter>()
    sections.zip(paragraphs).forEach { (section, own) ->
        if (own.isNotEmpty()) chapters += ImportedChapter(section.heading, own.map { PageContent.Text(wrapping.text(it)) }, "${chapters.size + 1}")
    }
    return localNovel(url, title) to chapters
}

private const val TXT_SAMPLE_BYTES = 64 * 1024

/**
 * The charset of a TXT file, as Android's `TxtEncodingDetector` reckons it: a byte-order mark, else
 * UTF-8 when the sample decodes as such, else Shift_JIS, GB18030 or windows-1252 by what the sample
 * holds. The sample is up to 64 KiB from the first byte that is not ASCII (from the start, with a mark).
 */
internal fun txtCharset(bytes: ByteArray): java.nio.charset.Charset {
    fun starts(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it].toByte() }
    require(!starts(0xFF, 0xFE, 0x00, 0x00) && !starts(0x00, 0x00, 0xFE, 0xFF)) { "UTF-32 TXT files are not supported" }
    when {
        starts(0xEF, 0xBB, 0xBF) -> return Charsets.UTF_8
        starts(0xFF, 0xFE) -> return Charsets.UTF_16LE
        starts(0xFE, 0xFF) -> return Charsets.UTF_16BE
    }
    val from = bytes.indexOfFirst { it.toInt() and 0x80 != 0 }
    if (from < 0) return Charsets.UTF_8
    val end = minOf(bytes.size, from + TXT_SAMPLE_BYTES)
    val sample = bytes.copyOfRange(from, end)
    val complete = end == bytes.size
    fun decode(charset: java.nio.charset.Charset): String? {
        val decoder = charset.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val out = java.nio.CharBuffer.allocate(sample.size.coerceAtLeast(1))
        return try {
            val result = decoder.decode(java.nio.ByteBuffer.wrap(sample), out, complete)
            if (result.isError) null else out.flip().toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }
    if (decode(Charsets.UTF_8) != null) return Charsets.UTF_8
    fun String.kana() = count { it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' }
    fun String.strongCjk(): Boolean {
        val cjk = count { it in '\u4E00'..'\u9FFF' }
        val latin = count { it in 'A'..'Z' || it in 'a'..'z' || it in '\u00C0'..'\u00FF' }
        return cjk >= 2 && cjk * 4 >= latin
    }
    val shiftJis = java.nio.charset.Charset.forName("Shift_JIS")
    val gb18030 = java.nio.charset.Charset.forName("GB18030")
    val asShiftJis = decode(shiftJis)
    if (asShiftJis != null && asShiftJis.kana() >= 2) return shiftJis
    if (decode(gb18030)?.strongCjk() == true) return gb18030
    if (asShiftJis?.strongCjk() == true) return shiftJis
    return java.nio.charset.Charset.forName("windows-1252")
}

/**
 * Safe ZIP reader for imported EPUBs: case-insensitive entry lookup indexed once per book,
 * `%XX` decoding (leaving `+` literal), `?`/`#` stripping, root-leading `/` and `\` handling,
 * and actual-bytes unpack caps (16 MB doc / 64 MB image / 1 GB book).
 */
internal class DesktopEpubZip(private val zip: ZipFile, val limits: EpubUnpackLimits) {
    private var unpacked = 0L
    private val ignoringCase: Map<String, ZipEntry> by lazy {
        HashMap<String, ZipEntry>().also { map ->
            zip.entries().asSequence().filterNot { it.isDirectory }.forEach {
                map.putIfAbsent(it.name.lowercase(Locale.ROOT), it)
            }
        }
    }
    private val imageByteSizes = HashMap<String, Long>()

    fun entry(name: String): ZipEntry? {
        if (name.isEmpty()) return null
        return zip.getEntry(name)?.takeUnless { it.isDirectory } ?: ignoringCase[name.lowercase(Locale.ROOT)]
    }

    /** Resolves [href] relative to [baseDir], matching Android's `EpubZip.path`. */
    fun resolvePath(baseDir: String, href: String): String? {
        val stripped = href.trim().substringBefore('#').substringBefore('?')
        if (stripped.isEmpty() || stripped.startsWith("//") || SCHEME.containsMatchIn(stripped)) return null
        val raw = percentDecodePath(stripped).replace('\\', '/')
        if (raw.isEmpty()) return null
        val fromHere = normalizeSegments(if (baseDir.isEmpty()) raw else "$baseDir/$raw")
        if (!raw.startsWith("/")) return fromHere.takeIf(String::isNotEmpty)
        val fromRoot = normalizeSegments(raw)
        val picked = fromRoot.takeIf { entry(it) != null || entry(fromHere) == null } ?: fromHere
        return picked.takeIf(String::isNotEmpty)
    }

    fun resolveEntry(baseDir: String, href: String): ZipEntry? = resolvePath(baseDir, href)?.let(::entry)

    fun readDocument(name: String): ByteArray? {
        val member = entry(name) ?: return null
        val bytes = readBounded(member, limits.document, "EPUB document exceeds ${limitLabel(limits.document)}")
        countBookBytes(bytes.size.toLong())
        return bytes
    }

    fun readImage(member: ZipEntry): ByteArray {
        val bytes = readBounded(member, limits.image, "EPUB image exceeds ${limitLabel(limits.image)}")
        imageByteSizes[member.name] = bytes.size.toLong()
        countBookBytes(bytes.size.toLong())
        return bytes
    }

    /** Counts a reference to an image entry (including non-raster images) by actual unpacked bytes. */
    fun countImageReference(member: ZipEntry): Long {
        val size = imageByteSizes[member.name] ?: measureBounded(member, limits.image, "EPUB image exceeds ${limitLabel(limits.image)}")
            .also { imageByteSizes[member.name] = it }
        countBookBytes(size)
        return size
    }

    fun countBookBytes(bytes: Long) {
        unpacked += bytes
        require(unpacked <= limits.book) { "Unpacked book content exceeds ${limitLabel(limits.book)}" }
    }

    private fun readBounded(member: ZipEntry, limit: Long, message: String): ByteArray = zip.getInputStream(member).use { input ->
        val out = ByteArrayOutputStream(member.size.coerceIn(0, minOf(limit, 1L shl 20)).toInt())
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= limit) { message }
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }

    private fun measureBounded(member: ZipEntry, limit: Long, message: String): Long = zip.getInputStream(member).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= limit) { message }
        }
        total
    }

    companion object {
        private fun limitLabel(bytes: Long): String = when {
            bytes % (1024L * 1024 * 1024) == 0L -> "${bytes / (1024L * 1024 * 1024)} GB"
            bytes % (1024L * 1024) == 0L -> "${bytes / (1024L * 1024)} MB"
            else -> "$bytes bytes"
        }

        private fun normalizeSegments(path: String): String {
            val stack = ArrayDeque<String>()
            for (part in path.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (stack.isNotEmpty()) stack.removeLast()
                    else -> stack.addLast(part)
                }
            }
            return stack.joinToString("/")
        }

        /** Percent-decodes UTF-8 `%XX` sequences while leaving `+` literal (unlike [URLDecoder]). */
        fun percentDecodePath(value: String): String {
            if ('%' !in value) return value
            val out = ByteArrayOutputStream(value.length)
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch == '%' && i + 2 < value.length) {
                    val hi = Character.digit(value[i + 1], 16)
                    val lo = Character.digit(value[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                val cp = value.codePointAt(i)
                val charCount = Character.charCount(cp)
                out.write(value.substring(i, i + charCount).toByteArray(Charsets.UTF_8))
                i += charCount
            }
            return out.toString(Charsets.UTF_8)
        }
    }
}

private fun rasterImageMime(entryName: String): String? = when (entryName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    else -> null
}

private fun canonicalEpubTarget(from: String, rawHref: String, fallbackEntry: String): String {
    val trimmed = rawHref.trim().replace('\\', '/')
    val hash = trimmed.indexOf('#')
    val pathPart = (if (hash >= 0) trimmed.substring(0, hash) else trimmed).substringBefore('?')
    val fragPart = if (hash >= 0) trimmed.substring(hash) else ""
    val href = if (pathPart.isEmpty() && fragPart.isNotEmpty()) {
        archiveHref(from.substringAfterLast('/')) + fragPart
    } else {
        pathPart + fragPart
    }
    return runCatching { SyncIds.normalizeEpubChapterHref(archiveHref(from), href) }
        .getOrElse { archiveHref(fallbackEntry) + fragPart }
}

/**
 * Imported EPUB parser wired through `reading-core`'s shared [EpubDocument] text walk so Android and
 * Desktop count identical letters and images. Preserves the legacy pre-schema-10 [ImportedChapter.oldContent]
 * and [ImportedBook.numbering] so `upgradeNumberedChapters` keeps recognising older imports.
 */
private fun readEpub(
    path: Path,
    url: String,
    fallback: String,
    limits: EpubUnpackLimits = EpubUnpackLimits(),
): Triple<Novel, List<ImportedChapter>, List<String?>> = ZipFile(path.toFile()).use { archive ->
    val zip = DesktopEpubZip(archive, limits)
    fun xml(entry: String) = parseEpubMarkup(zip.readDocument(entry) ?: throw ZipException("EPUB is missing $entry"), Parser.xmlParser())
    val navBytes = HashMap<String, ByteArray?>()
    fun readNav(entry: String): ByteArray? = navBytes.getOrPut(entry) { zip.readDocument(entry) }

    val rawRootFile = xml("META-INF/container.xml").localElements("rootfile").firstOrNull()
        ?.attr("full-path")?.takeIf(String::isNotBlank) ?: throw ZipException("EPUB has no package document")
    val rootEntry = zip.resolveEntry("", rawRootFile) ?: throw ZipException("EPUB is missing $rawRootFile")
    val rootFile = rootEntry.name
    val rootDir = rootFile.substringBeforeLast('/', "")
    val book = xml(rootFile)
    val manifest = book.localElements("manifest").firstOrNull()?.localElements("item").orEmpty()
    val items = manifest.associateBy { it.attr("id") }
    val spine = book.localElements("spine").firstOrNull()?.localElements("itemref").orEmpty()
    val metadata = book.localElements("metadata").firstOrNull()
    fun metadataText(tag: String) = metadata?.localElements(tag)?.firstOrNull()?.text()?.takeIf(String::isNotBlank)

    val toc = LinkedHashMap<String, TocEntry>()
    val tocEntries = HashMap<String, MutableList<Pair<String, String?>>>()
    fun tocEntry(from: String, link: String, label: String) {
        val fromDir = from.substringBeforeLast('/', "")
        val trimmed = link.trim()
        val entryName = if (trimmed.startsWith("#")) from else zip.resolveEntry(fromDir, trimmed)?.name ?: return
        val target = canonicalEpubTarget(from, trimmed, entryName)
        val first = toc.getOrPut(entryName) { TocEntry(label, target) }
        if (first.label.isEmpty() && label.isNotEmpty()) toc[entryName] = TocEntry(label, first.target)
        if (label.isNotEmpty()) {
            val fragment = trimmed.substringAfter('#', "").takeIf(String::isNotEmpty)?.let(DesktopEpubZip::percentDecodePath)
            tocEntries.getOrPut(entryName) { ArrayList() } += label to fragment
        }
    }

    val navItem = manifest.firstOrNull { "nav" in it.attr("properties").split(WHITESPACE) }
    navItem?.let { item ->
        val navEntry = zip.resolveEntry(rootDir, item.attr("href")) ?: return@let
        val html = readNav(navEntry.name) ?: return@let
        val nav = parseEpubMarkup(html)
        val tocNav = nav.select("nav").firstOrNull { "toc" in it.attr("epub:type").split(WHITESPACE) }
        val links = tocNav?.select("a[href]") ?: nav.select("nav a[href]")
        links.forEach { link -> tocEntry(navEntry.name, link.attr("href"), link.text().trim()) }
    }

    // Legacy titles for pre-schema-10 `upgradeNumberedChapters` recognition.
    val legacyTitles = HashMap<String, String>()
    manifest.firstOrNull { "nav" in it.attr("properties").split(' ') }?.let { item ->
        val entry = archivePath(rootFile, item.attr("href")) ?: return@let
        val html = readNav(entry) ?: return@let
        parseEpubMarkup(html).select("nav a[href]").forEach { link ->
            val label = link.text().trim()
            val page = archivePath(entry, link.attr("href"))
            if (page != null && label.isNotEmpty()) legacyTitles.putIfAbsent(page, label)
        }
    }

    if (toc.isEmpty()) {
        val ncx = items[book.localElements("spine").firstOrNull()?.attr("toc")]
            ?: manifest.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
        ncx?.let { zip.resolveEntry(rootDir, it.attr("href")) }?.let { ncxEntry ->
            val document = zip.readDocument(ncxEntry.name)?.let { parseEpubMarkup(it, Parser.xmlParser()) } ?: return@let
            document.localElements("navPoint").forEach { point ->
                val src = point.children().firstOrNull { it.tagName().substringAfterLast(':').equals("content", true) }
                    ?.attr("src")?.takeIf(String::isNotBlank) ?: return@forEach
                val label = point.children().firstOrNull { it.tagName().substringAfterLast(':').equals("navLabel", true) }
                    ?.text()?.trim().orEmpty()
                tocEntry(ncxEntry.name, src, label)
            }
        }
    }

    val coverId = metadata?.localElements("meta")?.firstOrNull { it.attr("name") == "cover" }?.attr("content")
    val cover = manifest.firstOrNull { "cover-image" in it.attr("properties").split(WHITESPACE) }
        ?: items[coverId]
        ?: manifest.firstOrNull {
            it.attr("id").contains("cover", ignoreCase = true) && it.attr("media-type").startsWith("image/")
        }

    val rasterCache = HashMap<String, EpubImage>()
    val inlineImages = HashMap<String, String>()
    var imageBudget = limits.inlineImages

    fun loadRaster(entry: ZipEntry, mime: String): EpubImage {
        rasterCache[entry.name]?.let { existing ->
            zip.countBookBytes(existing.bytes.size.toLong())
            return existing
        }
        val bytes = zip.readImage(entry)
        return EpubImage(bytes, mime).also { rasterCache[entry.name] = it }
    }

    fun inlineForEntry(entry: ZipEntry): String {
        val mime = rasterImageMime(entry.name)
        if (mime == null) {
            // Non-raster image (SVG, AVIF, BMP, etc.): counts as 500 letters in TextPlaces without blowing inline budget.
            zip.countImageReference(entry)
            return NON_RASTER_IMAGE_PLACEHOLDER
        }
        inlineImages[entry.name]?.let { known ->
            // Each reference stores its own copy: the budget counts references, not only the pictures.
            imageBudget -= known.length
            require(imageBudget >= 0) { "EPUB illustrations exceed 32 MB" }
            return known
        }
        val art = loadRaster(entry, mime)
        imageBudget -= "data:${art.mime};base64,".length + (art.bytes.size + 2) / 3 * 4
        require(imageBudget >= 0) { "EPUB illustrations exceed 32 MB" }
        return inlineImages.getOrPut(entry.name) { art.inlineUrl() }
    }

    val chapterOf = HashMap<String, String?>()
    val legacyReadable = HashMap<String, Boolean>()
    val numbering = ArrayList<String?>()
    var previousContentsTitle: String? = null
    val chapters = spine.mapIndexedNotNull { index, ref ->
        val item = items[ref.attr("idref")] ?: return@mapIndexedNotNull null
        val spineEntry = zip.resolveEntry(rootDir, item.attr("href")) ?: return@mapIndexedNotNull null
        val entry = spineEntry.name
        if (entry in chapterOf) {
            if (legacyReadable[entry] == true) numbering += chapterOf[entry]
            return@mapIndexedNotNull null
        }
        chapterOf[entry] = null
        val html = zip.readDocument(entry) ?: return@mapIndexedNotNull null
        val entryDir = entry.substringBeforeLast('/', "")
        val epubDoc = EpubDocument(html)
        val entriesForPath = tocEntries[entry].orEmpty()
        val firstToc = entriesForPath.firstOrNull()
        val title = epubDoc.chapterTitle(firstToc?.first, firstToc?.second, previousContentsTitle, index + 1)
        val resolvedImages = IdentityHashMap<Element, ZipEntry>()
        fun resolveImage(img: Element): ZipEntry? = resolvedImages[img]
            ?: EpubDocument.imageAddress(img)?.let { zip.resolveEntry(entryDir, it) }?.also { resolvedImages[img] = it }

        val epubText = epubDoc.text(title, isContents = item === navItem) { resolveImage(it) != null }
        val content = epubText?.blocks?.map { block ->
            when (block) {
                is EpubBlock.Text -> PageContent.Text(block.text)
                is EpubBlock.Image -> PageContent.Image(inlineForEntry(resolveImage(block.element)!!))
                EpubBlock.Separator -> PageContent.Separator()
            }
        }.orEmpty().withEpubFormatting(epubDoc.body)

        // Legacy pre-schema-10 content for `upgradeNumberedChapters` recognition.
        val legacyDoc = parseEpubMarkup(html)
        legacyDoc.select("script,style,noscript").remove()
        val legacyHeading = legacyDoc.selectFirst("h1,h2,h3")
        val legacyTitle = legacyTitles[entry] ?: legacyHeading?.text()?.takeIf(String::isNotBlank)
            ?: legacyDoc.title().ifBlank { "Chapter ${index + 1}" }
        val legacyContent = legacyEpubPages(legacyDoc, legacyHeading, legacyTitle, entry, wrapped = true) { imgPath ->
            inlineImages[imgPath]?.let { PageContent.Image(it) }
        }
        legacyReadable[entry] = legacyContent.any { it is PageContent.Text || it is PageContent.Image }

        val chapter = if (epubText != null && content.any { it is PageContent.Text || it is PageContent.Image }) {
            epubDoc.continuationTitle(entriesForPath)?.let { previousContentsTitle = it }
            val chapterId = toc[entry]?.target ?: canonicalEpubTarget(rootFile, item.attr("href"), entry)
            ImportedChapter(title, content, chapterId, legacyContent.takeIf { old -> old != content }, entry)
        } else null
        chapterOf[entry] = chapter?.id
        if (legacyReadable[entry] == true) numbering += chapter?.id
        chapter
    }

    val coverUrl = cover?.attr("href")?.let { zip.resolveEntry(rootDir, it) }?.let { entry ->
        rasterImageMime(entry.name)?.let { mime ->
            val img = rasterCache[entry.name] ?: EpubImage(zip.readImage(entry), mime)
            coverThumbnail(img)?.inlineUrl()
        }
    }

    Triple(
        localNovel(
            url,
            metadataText("title") ?: fallback,
            metadataText("language").orEmpty(),
            metadataText("creator"),
            coverUrl,
            metadata?.localElements("description")?.firstNotNullOfOrNull(::plainDescription),
        ),
        chapters,
        numbering,
    )
}

/**
 * Legacy EPUB parser kept intact for source-delivered whole books ([parseSourceEpub]) so their
 * stored `<novelUrl>/<index>` chapter lists stay unchanged across devices.
 */
private fun readLegacySourceEpub(
    path: Path,
    url: String,
    fallback: String,
    limits: EpubUnpackLimits = EpubUnpackLimits(),
): Triple<Novel, List<ImportedChapter>, List<String?>> = ZipFile(path.toFile()).use { archive ->
    val zip = DesktopEpubZip(archive, limits)
    fun xml(entry: String) = parseEpubMarkup(zip.readDocument(entry) ?: throw ZipException("EPUB is missing $entry"), Parser.xmlParser())
    val navBytes = HashMap<String, ByteArray?>()
    fun readNav(entry: String): ByteArray? = navBytes.getOrPut(entry) { zip.readDocument(entry) }
    val rootFile = xml("META-INF/container.xml").localElements("rootfile").firstOrNull()
        ?.attr("full-path")?.takeIf(String::isNotBlank) ?: throw ZipException("EPUB has no package document")
    val book = xml(rootFile)
    val manifest = book.localElements("manifest").firstOrNull()?.localElements("item").orEmpty()
    val items = manifest.associateBy { it.attr("id") }
    val spine = book.localElements("spine").firstOrNull()?.localElements("itemref").orEmpty()
    val metadata = book.localElements("metadata").firstOrNull()
    fun metadataText(tag: String) = metadata?.localElements(tag)?.firstOrNull()?.text()?.takeIf(String::isNotBlank)
    val toc = LinkedHashMap<String, TocEntry>()
    fun tocEntry(from: String, link: String, label: String) {
        val href = link.trim().let { if (it.startsWith("#")) archiveHref(from.substringAfterLast('/')) + it else it }
        val page = archivePath(from, href) ?: return
        val first = toc.getOrPut(page) { TocEntry(label, SyncIds.normalizeEpubChapterHref(archiveHref(from), href)) }
        if (first.label.isEmpty()) toc[page] = TocEntry(label, first.target)
    }
    manifest.firstOrNull { "nav" in it.attr("properties").split(WHITESPACE) }?.let { item ->
        val entry = archivePath(rootFile, item.attr("href")) ?: return@let
        val html = readNav(entry) ?: return@let
        val nav = parseEpubMarkup(html)
        val tocNav = nav.select("nav").firstOrNull { "toc" in it.attr("epub:type").split(WHITESPACE) }
        val links = tocNav?.select("a[href]") ?: nav.select("nav a[href]")
        links.forEach { link -> tocEntry(entry, link.attr("href"), link.text().trim()) }
    }
    if (toc.isEmpty()) {
        val ncx = items[book.localElements("spine").firstOrNull()?.attr("toc")]
            ?: manifest.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
        ncx?.let { archivePath(rootFile, it.attr("href")) }?.let { entry ->
            val document = zip.readDocument(entry)?.let { parseEpubMarkup(it, Parser.xmlParser()) } ?: return@let
            document.localElements("navPoint").forEach { point ->
                val src = point.children().firstOrNull { it.tagName().substringAfterLast(':').equals("content", true) }
                    ?.attr("src")?.takeIf(String::isNotBlank) ?: return@forEach
                val label = point.children().firstOrNull { it.tagName().substringAfterLast(':').equals("navLabel", true) }
                    ?.text()?.trim().orEmpty()
                tocEntry(entry, src, label)
            }
        }
    }
    val coverId = metadata?.localElements("meta")?.firstOrNull { it.attr("name") == "cover" }?.attr("content")
    val cover = manifest.firstOrNull { "cover-image" in it.attr("properties").split(WHITESPACE) }
        ?: items[coverId]
    val images = mutableMapOf<String, EpubImage?>()
    fun image(entry: String): EpubImage? = images.getOrPut(entry) {
        val mime = rasterImageMime(entry) ?: return@getOrPut null
        zip.entry(entry)?.let { EpubImage(zip.readImage(it), mime) }
    }
    val inlineImages = mutableMapOf<String, String>()
    var imageBudget = limits.inlineImages
    fun List<PageContent>.readable() = any { it is PageContent.Text || it is PageContent.Image }
    val chapterOf = HashMap<String, String?>()
    val chapters = spine.mapIndexedNotNull { index, ref ->
        val item = items[ref.attr("idref")] ?: return@mapIndexedNotNull null
        val entry = archivePath(rootFile, item.attr("href")) ?: return@mapIndexedNotNull null
        if (entry in chapterOf) return@mapIndexedNotNull null
        chapterOf[entry] = null
        val html = zip.readDocument(entry) ?: return@mapIndexedNotNull null
        val doc = parseEpubMarkup(html)
        doc.select("script,style,noscript").remove()
        val heading = doc.selectFirst("h1,h2,h3")
        val title = toc[entry]?.label?.takeIf(String::isNotEmpty) ?: heading?.text()?.takeIf(String::isNotBlank)
            ?: doc.title().ifBlank { "Chapter ${index + 1}" }
        val content = legacyEpubPages(doc, heading, title, entry) { imagePath ->
            inlineImages[imagePath]?.let { known ->
                imageBudget -= known.length
                require(imageBudget >= 0) { "EPUB illustrations exceed 32 MB" }
                return@legacyEpubPages PageContent.Image(known)
            }
            val art = image(imagePath) ?: return@legacyEpubPages null
            imageBudget -= "data:${art.mime};base64,".length + (art.bytes.size + 2) / 3 * 4
            require(imageBudget >= 0) { "EPUB illustrations exceed 32 MB" }
            PageContent.Image(inlineImages.getOrPut(imagePath) { art.inlineUrl() })
        }
        val chapter = content.withEpubFormatting(doc.body()).takeIf { it.readable() }?.let {
            ImportedChapter(title, it, toc[entry]?.target ?: SyncIds.normalizeEpubChapterHref(archiveHref(rootFile), item.attr("href")))
        }
        chapterOf[entry] = chapter?.id
        chapter
    }
    Triple(
        localNovel(url, metadataText("title") ?: fallback, metadataText("language").orEmpty(),
            metadataText("creator"), cover?.attr("href")?.let { archivePath(rootFile, it) }
                ?.let(::image)?.let(::coverThumbnail)?.inlineUrl(),
            metadata?.localElements("description")?.firstNotNullOfOrNull(::plainDescription)),
        chapters,
        emptyList(),
    )
}

/**
 * Keep the canonical text and ordinals for progress and speech. Attach only
 * formatting whose text agrees with the importer. Never copy publisher URLs,
 * attributes or images: art has already gone through the bounded archive reader.
 */
private fun List<PageContent>.withEpubFormatting(body: Element): List<PageContent> {
    if (none { it is PageContent.Text }) return this
    val pages = toMutableList()
    // A repeated heading or a skipped image can change where the importer
    // splits text. Index each text page once, and match in document order.
    val positions = mutableMapOf<String, ArrayDeque<Int>>()
    forEachIndexed { i, page ->
        if (page is PageContent.Text) {
            positions.getOrPut(page.text.trim().replace(SPACES, " ")) { ArrayDeque() }.addLast(i)
        }
    }
    var index = 0
    val tags = ArrayList<String>()
    val allowed = setOf("b", "i", "em", "strong", "u", "s", "del", "sup", "sub", "small", "code",
        "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "pre", "ruby", "rt", "rp", "li")
    val plain = StringBuilder()
    val rich = StringBuilder()
    var styled = false
    fun open(tag: String) {
        if (tag == "li") rich.append("<ul>")
        rich.append("<").append(tag).append(">")
        styled = true
    }
    fun close(tag: String) {
        rich.append("</").append(tag).append(">")
        if (tag == "li") rich.append("</ul>")
    }
    fun flush() {
        if (plain.isNotBlank()) {
            val candidates = positions[plain.toString().trim().replace(SPACES, " ")]
            while (!candidates.isNullOrEmpty() && candidates.first() < index) candidates.removeFirst()
            if (!candidates.isNullOrEmpty()) {
                val at = candidates.removeFirst()
                if (styled) {
                    tags.asReversed().forEach(::close)
                    pages[at] = (pages[at] as PageContent.Text).copy(html = rich.toString())
                }
                index = at + 1
            }
        }
        plain.clear()
        rich.clear()
        styled = false
    }
    NodeTraversor.filter(object : NodeFilter {
        override fun head(node: Node, depth: Int): FilterResult {
            if (node is TextNode) {
                if (rich.isEmpty()) tags.forEach(::open)
                plain.append(node.wholeText)
                rich.append(epubText(node.wholeText))
            }
            if (node !is Element) return FilterResult.CONTINUE
            val tag = node.normalName()
            if (tag in setOf("script", "style", "noscript")) return FilterResult.SKIP_ENTIRELY
            if (node.isBlock || tag == "img" || tag == "image") flush()
            if (tag == "br") {
                if (rich.isEmpty()) tags.forEach(::open)
                plain.append('\n')
                rich.append("<br/>")
                styled = true
            }
            if (depth <= 32 && tag in allowed) {
                if (rich.isNotEmpty()) open(tag)
                tags.add(tag)
            }
            return FilterResult.CONTINUE
        }

        override fun tail(node: Node, depth: Int): FilterResult {
            if (node is Element) {
                if (node.isBlock) flush()
                if (depth <= 32 && node.normalName() in allowed) {
                    val tag = tags.removeAt(tags.lastIndex)
                    if (rich.isNotEmpty()) close(tag)
                }
            }
            return FilterResult.CONTINUE
        }
    }, body)
    flush()
    return pages
}

/** Export only markup rebuilt from the same attribute-free tags as an import.
 * Web pages may also carry HTML, so never write the original fragment to disk.
 */
internal fun PageContent.Text.epubMarkup(): String {
    val markup = html?.takeIf { it.isNotBlank() }?.let {
        val body = org.jsoup.Jsoup.parseBodyFragment(it).body()
        val safe = listOf(copy(html = null)).withEpubFormatting(body).single() as PageContent.Text
        safe.html?.trim()
    }
    return if (markup == null) "<p>${epubText(text).replace("\n", "<br/>")}</p>" else "<div>$markup</div>"
}

private fun legacyEpubPages(
    doc: org.jsoup.nodes.Document,
    heading: Element?,
    title: String,
    entry: String,
    wrapped: Boolean = false,
    illustration: (String) -> PageContent?,
): List<PageContent> {
    val content = mutableListOf<PageContent>()
    val paragraph = StringBuilder()
    var preformatted = 0
    fun append(text: String) {
        if (wrapped || preformatted > 0) {
            paragraph.append(text)
            return
        }
        for (char in text) {
            if (char !in HTML_SPACE) paragraph.append(char)
            else if (paragraph.isNotEmpty() && paragraph.last() != ' ' && paragraph.last() != '\n') paragraph.append(' ')
        }
    }
    fun flushParagraph() {
        paragraph.toString().trim().takeIf(String::isNotBlank)?.let { content += PageContent.Text(it) }
        paragraph.clear()
    }
    NodeTraversor.filter(object : NodeFilter {
        override fun head(node: Node, depth: Int): FilterResult {
            if (node is TextNode) append(node.wholeText)
            if (node !is Element) return FilterResult.CONTINUE
            if (node === heading && node.text() == title && content.isEmpty() && paragraph.isBlank() &&
                node.selectFirst("img") == null) {
                return FilterResult.SKIP_ENTIRELY
            }
            if (node.isBlock) flushParagraph()
            when (node.normalName()) {
                "pre" -> preformatted++
                "br" -> {
                    if (!wrapped && preformatted == 0 && paragraph.endsWith(' ')) paragraph.setLength(paragraph.length - 1)
                    paragraph.append('\n')
                }
                "img" -> archivePath(entry, node.attr("src"))?.let(illustration)?.let {
                    flushParagraph()
                    content += it
                }
                "hr" -> content += PageContent.Separator()
            }
            return FilterResult.CONTINUE
        }

        override fun tail(node: Node, depth: Int): FilterResult {
            if (node is Element && node.isBlock) flushParagraph()
            if (node is Element && node.normalName() == "pre") preformatted--
            return FilterResult.CONTINUE
        }
    }, doc.body())
    flushParagraph()
    return content
}

/** What HTML collapses. A no-break space is not among it. */
private const val HTML_SPACE = " \t\r\n\u000C"

private class TocEntry(val label: String, val target: String)

private fun parseEpubMarkup(bytes: ByteArray, parser: Parser = Parser.htmlParser()) =
    ByteArrayInputStream(bytes).use { Jsoup.parse(it, null, "", parser) }

private fun EpubImage.inlineUrl(): String = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"

private const val MAX_CUSTOM_COVER_FILE_BYTES = 20L * 1024 * 1024

/** The image formats a cover may use, by their leading bytes. The JDK cannot decode WebP, so it is not one. */
private fun imageMime(bytes: ByteArray): String? {
    fun starts(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it].toByte() }
    return when {
        starts(0xFF, 0xD8, 0xFF) -> "image/jpeg"
        starts(0x89, 0x50, 0x4E, 0x47) -> "image/png"
        starts(0x47, 0x49, 0x46, 0x38) -> "image/gif"
        else -> null
    }
}

/**
 * A local image as an inline custom cover, like Android's cover-from-file. It is stored the way an
 * imported EPUB's cover is: shrunk to a thumbnail, because it travels with every library snapshot.
 */
internal fun customCoverDataUrl(path: Path): String {
    require(Files.isRegularFile(path)) { "Choose an image file" }
    require(Files.size(path) in 1..MAX_CUSTOM_COVER_FILE_BYTES) { "The image must be smaller than 20 MB" }
    val bytes = Files.readAllBytes(path)
    val mime = requireNotNull(imageMime(bytes)) { "Use a JPEG, PNG or GIF image" }
    // The size comes from the header, so an image that only claims huge dimensions is never decoded.
    val (width, height) = requireNotNull(imageSize(bytes)) { "This image could not be read" }
    require(width.toLong() * height <= MAX_COVER_SOURCE_PIXELS) { "The image is too large; use one under 64 megapixels" }
    val image = EpubImage(bytes, mime)
    if (bytes.size <= MAX_COVER_BYTES) {
        // A small file is kept as is, so decode it (shrunk) to catch truncated or corrupt data.
        requireNotNull(readShrunk(bytes)) { "This image could not be read" }
        return image.inlineUrl()
    }
    return requireNotNull(coverThumbnail(image)) { "This image could not be shrunk to a cover" }.inlineUrl()
}

private const val MAX_COVER_SOURCE_PIXELS = 64_000_000L

/** Width and height from the image header, without decoding pixels. */
private fun imageSize(bytes: ByteArray): Pair<Int, Int>? = withImageReader(bytes) { reader ->
    reader.getWidth(0) to reader.getHeight(0)
}

/**
 * Decodes at most about 256×384 pixels by subsampling, so memory stays small whatever the source size.
 * Null when the image is unreadable or over 64 megapixels.
 */
private fun readShrunk(bytes: ByteArray): BufferedImage? = withImageReader(bytes) { reader ->
    val width = reader.getWidth(0)
    val height = reader.getHeight(0)
    if (width.toLong() * height > MAX_COVER_SOURCE_PIXELS) return@withImageReader null
    val sample = maxOf((width + 255) / 256, (height + 383) / 384)
    reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) })
}

private fun <T> withImageReader(bytes: ByteArray, use: (javax.imageio.ImageReader) -> T?): T? {
    return try {
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) return null
            val reader = readers.next()
            try {
                reader.setInput(input, true, true)
                use(reader)
            } finally {
                reader.dispose()
            }
        }
    } catch (_: Exception) {
        null
    }
}

/** Keep full-resolution chapter art out of the metadata sent with every library snapshot. */
private fun coverThumbnail(image: EpubImage): EpubImage? {
    if (image.bytes.size <= MAX_COVER_BYTES) return image
    val source = readShrunk(image.bytes) ?: return null
    return try {
        val rgb = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
        val graphics = rgb.createGraphics()
        try {
            graphics.drawImage(source, 0, 0, java.awt.Color.WHITE, null)
        } finally {
            graphics.dispose()
        }
        val output = ByteArrayOutputStream()
        if (!ImageIO.write(rgb, "jpeg", output) || output.size() > MAX_COVER_BYTES) null
        else EpubImage(output.toByteArray(), "image/jpeg")
    } catch (_: Exception) {
        null
    }
}

/** Where [plainDescription] ends a paragraph and a line; no other white space becomes these. */
private const val PARAGRAPH_END = '\u2029'
private const val LINE_END = '\u2028'
private val BLANK_LINES = Regex("\\n[ \\t\\r]*\\n\\s*")
private val SPACES = Regex("[\\s\\u00A0]+")
private val LINE_ENDS = Regex(" *$LINE_END *")

/**
 * A `<` that opens no HTML tag, such as "the skill <Appraisal>" or "Rank <S>": the synopsis screen's rule
 * (`safeHtml.tsx`), where one-letter tags are lower case only.
 */
private val STRAY_OPEN = Regex(
    "<(?!!--|/?(?:[abpisuq]|(?i:br|hr|h[1-6]|div|span|em|strong|del|strike|sub|sup|small|big|code|pre|blockquote|" +
        "ul|ol|li|dl|dt|dd|table|thead|tbody|tr|td|th|center|font|section|article|img|script|style))" +
        "(?:\\s+[\\w:-]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s\"'<>=]+))*\\s*/?>)",
)

/**
 * The package's description as plain text: its paragraphs with a blank line between them, or null when it has
 * no text. Publishers write it as text, as escaped or CDATA HTML, or as HTML elements.
 */
private fun plainDescription(element: Element): String? {
    val markup = if (element.children().isEmpty()) element.wholeText().replace(STRAY_OPEN, "&lt;") else element.html()
    val body = Jsoup.parseBodyFragment(markup).body()
    body.select("script,style").remove()
    val text = StringBuilder()
    NodeTraversor.traverse(object : NodeVisitor {
        override fun head(node: Node, depth: Int) {
            when {
                node is TextNode -> text.append(node.wholeText.replace(BLANK_LINES, "$PARAGRAPH_END"))
                node.normalName() == "br" -> text.append(LINE_END)
                node is Element && node.isBlock -> text.append(PARAGRAPH_END)
            }
        }

        override fun tail(node: Node, depth: Int) {
            if (node is Element && node.isBlock) text.append(PARAGRAPH_END)
        }
    }, body)
    return text.replace(SPACES, " ").replace(LINE_ENDS, "$LINE_END").replace("$LINE_END$LINE_END", "$PARAGRAPH_END")
        .split(PARAGRAPH_END).map { it.trim(' ', LINE_END).replace(LINE_END, '\n') }.filter(String::isNotEmpty)
        .joinToString("\n\n").ifEmpty { null }
}

private fun Element.localElements(name: String) =
    allElements.filter { it.tagName().substringAfterLast(':').equals(name, ignoreCase = true) }

/** An archive path as an href that means exactly that path. */
private fun archiveHref(path: String) = path.replace("%", "%25").replace("#", "%23").replace("?", "%3F").replace(" ", "%20")

/** `https:`, `data:` and the like: the link leaves the archive. */
private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

/** The archive entry [href] names in the document [from], resolved as [SyncIds.normalizeEpubChapterHref] does, or null when it names none. */
private fun archivePath(from: String, href: String): String? {
    val path = href.trim().substringBefore('#').substringBefore('?')
    if (path.isEmpty() || path.startsWith("//") || SCHEME.containsMatchIn(path)) return null
    val canonical = runCatching { SyncIds.normalizeEpubChapterHref(archiveHref(from), path) }.getOrNull() ?: return null
    // The canonical form has every other byte percent-encoded, a plus sign too.
    return URLDecoder.decode(canonical, Charsets.UTF_8)
}

private fun InputStream.readLimited(max: Int): ByteArray =
    readNBytes(max + 1).also { require(it.size <= max) { "Unpacked book content exceeds 32 MB" } }

/** Attributes such as `epub:type` and `properties` hold tokens separated by any whitespace. */
private val WHITESPACE = Regex("\\s+")
