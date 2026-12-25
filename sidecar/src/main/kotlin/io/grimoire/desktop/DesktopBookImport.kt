package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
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
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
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
    val original: ByteArray,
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

    /** Whether the chapter at [chapterUrl] of [novel] syncs: any of a source, and an imported book's that has a sync id. */
    fun syncsChapter(novel: NovelKey, chapterUrl: String): Boolean =
        novel.sourceId != ANDROID_LOCAL_SOURCE_ID || syncChapterId(ChapterKey(novel, chapterUrl)) != null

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

private const val MAX_BOOK_BYTES = 32 * 1024 * 1024
private const val MAX_COVER_BYTES = 96 * 1024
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
internal fun parseLocalBook(path: Path, originalName: String? = null): ImportedBook {
    val fileName = path.fileName.toString()
    val extension = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    require(extension == "epub" || extension == "txt") { "Choose an EPUB or TXT file" }
    require(Files.isRegularFile(path) && Files.size(path) in 1L..MAX_BOOK_BYTES.toLong()) {
        "Book files must be between 1 byte and 32 MB"
    }
    val fallback = (originalName ?: fileName).substringAfterLast('/').substringAfterLast('\\')
        .substringBeforeLast('.').trim().ifBlank { "Imported book" }
    val bytes = Files.newInputStream(path).use { it.readLimited(MAX_BOOK_BYTES) }
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val url = ImportedBookIdentity.novelUrl(extension, hash)
    val (novel, chapters, numbering) = if (extension == "txt") {
        readTxt(bytes, url, fallback).let { (novel, chapters) -> Triple(novel, chapters, chapters.map<ImportedChapter, String?> { it.id }) }
    } else {
        val staged = Files.createTempFile("grimoire-import-", ".epub")
        try {
            Files.write(staged, bytes)
            try {
                readEpub(staged, url, fallback)
            } catch (damaged: IOException) {
                throw IllegalArgumentException("This EPUB file is damaged or not a valid archive", damaged)
            }
        } finally {
            Files.deleteIfExists(staged)
        }
    }
    require(chapters.isNotEmpty()) { "The book contains no readable chapters" }
    return ImportedBook(novel, chapters, extension, hash, bytes, numbering)
}

/**
 * The EPUB an [io.grimoire.api.source.epub.EpubSource] delivered for a novel, read with the same parser,
 * limits and temporary-file handling as an imported file. [url] is the novel's own URL at its source;
 * [fallback] names a book whose package gives no title. Fails on an empty, oversized, corrupt or
 * unreadable file, or one with no readable chapter.
 */
internal fun parseSourceEpub(bytes: ByteArray, url: String, fallback: String): Pair<Novel, List<ImportedChapter>> {
    require(bytes.size in 1..MAX_BOOK_BYTES) { "The source's EPUB must be between 1 byte and 32 MB" }
    val staged = Files.createTempFile("grimoire-source-", ".epub")
    val (novel, chapters) = try {
        Files.write(staged, bytes)
        readEpub(staged, url, fallback.ifBlank { "Untitled book" })
    } catch (corrupt: ZipException) {
        throw IllegalArgumentException("The source's file is not a valid EPUB", corrupt)
    } finally {
        Files.deleteIfExists(staged)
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

private fun readEpub(path: Path, url: String, fallback: String): Triple<Novel, List<ImportedChapter>, List<String?>> = ZipFile(path.toFile()).use { zip ->
    var remaining = MAX_BOOK_BYTES
    fun readEntry(entry: String): ByteArray? {
        val member = zip.getEntry(entry) ?: return null
        if (member.isDirectory) return null
        return zip.getInputStream(member).use { it.readLimited(remaining) }.also { remaining -= it.size }
    }
    fun xml(entry: String) = parseEpubMarkup(readEntry(entry) ?: throw ZipException("EPUB is missing $entry"), Parser.xmlParser())
    // The nav document is read for the table of contents and for the old titles: unpacked once.
    val navBytes = HashMap<String, ByteArray?>()
    fun readNav(entry: String): ByteArray? = navBytes.getOrPut(entry) { readEntry(entry) }
    val rootFile = xml("META-INF/container.xml").localElements("rootfile").firstOrNull()
        ?.attr("full-path")?.takeIf(String::isNotBlank) ?: throw ZipException("EPUB has no package document")
    val book = xml(rootFile)
    val manifest = book.localElements("manifest").firstOrNull()?.localElements("item").orEmpty()
    val items = manifest.associateBy { it.attr("id") }
    val spine = book.localElements("spine").firstOrNull()?.localElements("itemref").orEmpty()
    val metadata = book.localElements("metadata").firstOrNull()
    fun metadataText(tag: String) = metadata?.localElements(tag)?.firstOrNull()?.text()?.takeIf(String::isNotBlank)
    // The first table-of-contents entry for each document gives its target, the canonical href, and the
    // first one with text (a link can hold only an image) gives its label.
    val toc = LinkedHashMap<String, TocEntry>()
    fun tocEntry(from: String, link: String, label: String) {
        // `#section` points into the document that holds the link.
        val href = link.trim().let { if (it.startsWith("#")) archiveHref(from.substringAfterLast('/')) + it else it }
        val page = archivePath(from, href) ?: return
        val first = toc.getOrPut(page) { TocEntry(label, SyncIds.normalizeEpubChapterHref(archiveHref(from), href)) }
        if (first.label.isEmpty()) toc[page] = TocEntry(label, first.target)
    }
    manifest.firstOrNull { "nav" in it.attr("properties").split(WHITESPACE) }?.let { item ->
        val entry = archivePath(rootFile, item.attr("href")) ?: return@let
        val html = readNav(entry) ?: return@let
        val nav = parseEpubMarkup(html)
        // The table of contents, not the landmarks or page list, when the document marks it.
        val tocNav = nav.select("nav").firstOrNull { "toc" in it.attr("epub:type").split(WHITESPACE) }
        // Every nav's links only when none is marked: an empty marked one leaves the NCX to try.
        val links = tocNav?.select("a[href]") ?: nav.select("nav a[href]")
        links.forEach { link -> tocEntry(entry, link.attr("href"), link.text().trim()) }
    }
    // The titles versions before schema 10 gave: the first label any nav link gives a document. A
    // chapter's title decides whether its heading is left out, and so whether it has any content.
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
        // EPUB 2: the NCX the spine names, or any NCX in the manifest.
        val ncx = items[book.localElements("spine").firstOrNull()?.attr("toc")]
            ?: manifest.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
        ncx?.let { archivePath(rootFile, it.attr("href")) }?.let { entry ->
            val document = readEntry(entry)?.let { parseEpubMarkup(it, Parser.xmlParser()) } ?: return@let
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
        val subtype = when (entry.substringAfterLast('.').lowercase(java.util.Locale.ROOT)) {
            "jpg", "jpeg" -> "jpeg"
            "png" -> "png"
            "gif" -> "gif"
            "webp" -> "webp"
            else -> null
        } ?: return@getOrPut null
        readEntry(entry)?.let { EpubImage(it, "image/$subtype") }
    }
    val inlineImages = mutableMapOf<String, String>()
    var imageBudget = MAX_BOOK_BYTES
    /**
     * A chapter's content: its first heading is left out when it says the title. [illustration]
     * turns an image path into content, or null when the archive has no image there.
     *
     * White space reads as in a browser: a run of it, line breaks of the file too, is one space, also
     * across tags. Only `<br>` breaks a line, `&nbsp;` stays, and `<pre>` keeps what it holds. Versions
     * before that kept every line break of the file, which [wrapped] still does, to know their content again.
     */
    fun pages(doc: org.jsoup.nodes.Document, heading: Element?, title: String, entry: String, wrapped: Boolean = false,
              illustration: (String) -> PageContent?): List<PageContent> {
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
    fun List<PageContent>.readable() = any { it is PageContent.Text || it is PageContent.Image }
    // The chapter each spine document became, and whether the old parser found it readable.
    val chapterOf = HashMap<String, String?>()
    val legacyReadable = HashMap<String, Boolean>()
    val numbering = ArrayList<String?>()
    val chapters = spine.mapIndexedNotNull { index, ref ->
        val item = items[ref.attr("idref")] ?: return@mapIndexedNotNull null
        val entry = archivePath(rootFile, item.attr("href")) ?: return@mapIndexedNotNull null
        // A document listed twice in the spine is one chapter: its id is its path.
        if (entry in chapterOf) {
            if (legacyReadable[entry] == true) numbering += chapterOf[entry]
            return@mapIndexedNotNull null
        }
        chapterOf[entry] = null
        val html = readEntry(entry) ?: return@mapIndexedNotNull null
        val doc = parseEpubMarkup(html)
        doc.select("script,style,noscript").remove()
        val heading = doc.selectFirst("h1,h2,h3")
        fun titleFrom(label: String?) = label ?: heading?.text()?.takeIf(String::isNotBlank)
            ?: doc.title().ifBlank { "Chapter ${index + 1}" }
        val title = titleFrom(toc[entry]?.label?.takeIf(String::isNotEmpty))
        val content = pages(doc, heading, title, entry) { imagePath ->
            val art = image(imagePath) ?: return@pages null
            imageBudget -= "data:${art.mime};base64,".length + (art.bytes.size + 2) / 3 * 4
            require(imageBudget >= 0) { "EPUB illustrations exceed 32 MB" }
            PageContent.Image(inlineImages.getOrPut(imagePath) { art.inlineUrl() })
        }
        val legacyTitle = titleFrom(legacyTitles[entry])
        // The same images, so each is already inlined and counted.
        val legacyContent = pages(doc, heading, legacyTitle, entry, wrapped = true) { path -> inlineImages[path]?.let { PageContent.Image(it) } }
        legacyReadable[entry] = legacyContent.readable()
        val chapter = content.takeIf { it.readable() }?.let {
            ImportedChapter(title, it, toc[entry]?.target ?: SyncIds.normalizeEpubChapterHref(archiveHref(rootFile), item.attr("href")), legacyContent.takeIf { old -> old != content })
        }
        chapterOf[entry] = chapter?.id
        if (legacyReadable[entry] == true) numbering += chapter?.id
        chapter
    }
    Triple(
        localNovel(url, metadataText("title") ?: fallback, metadataText("language").orEmpty(),
            metadataText("creator"), cover?.attr("href")?.let { archivePath(rootFile, it) }
                ?.let(::image)?.let(::coverThumbnail)?.inlineUrl(),
            metadata?.localElements("description")?.firstNotNullOfOrNull(::plainDescription)),
        chapters,
        numbering,
    )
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
