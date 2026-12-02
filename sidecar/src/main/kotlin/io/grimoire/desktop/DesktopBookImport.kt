package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.PageContent
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult
import org.jsoup.select.NodeTraversor
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipFile

data class BookImportPreview(val title: String, val author: String?, val chapterCount: Int)

internal data class ImportedChapter(val title: String, val content: List<PageContent>)

internal data class ImportedBook(
    val novel: Novel,
    val chapters: List<ImportedChapter>,
) {
    fun chapterList(): List<Chapter> = chapters.mapIndexed { index, chapter ->
        Chapter("${novel.url}/${index + 1}", chapter.title, 0L, (index + 1).toFloat())
    }
}

private const val MAX_BOOK_BYTES = 32 * 1024 * 1024
private val chapterHeading = Regex(
    """^(?:Chapter[\t ]+(?:[0-9]+|[IVXLCDM]+)(?:\b.*)?|第[0-9零〇一二三四五六七八九十百千两]+[章节回卷話话].*)$""",
    RegexOption.IGNORE_CASE,
)

internal fun parseLocalBook(path: Path): ImportedBook {
    val fileName = path.fileName.toString()
    val extension = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    require(extension == "epub" || extension == "txt") { "Choose an EPUB or TXT file" }
    require(Files.isRegularFile(path) && Files.size(path) in 1L..MAX_BOOK_BYTES.toLong()) {
        "Book files must be between 1 byte and 32 MB"
    }
    val fallback = fileName.substringBeforeLast('.').ifBlank { "Imported book" }
    val bytes = Files.newInputStream(path).use { it.readLimited(MAX_BOOK_BYTES) }
    val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val url = "$extension:$id"
    val book = if (extension == "txt") readTxt(bytes, url, fallback) else {
        val staged = Files.createTempFile("grimoire-import-", ".epub")
        try {
            Files.write(staged, bytes)
            readEpub(staged, url, fallback)
        } finally {
            Files.deleteIfExists(staged)
        }
    }
    require(book.chapters.isNotEmpty()) { "The book contains no readable chapters" }
    return book
}

private fun localNovel(url: String, title: String, lang: String = "", author: String? = null, cover: String? = null) =
    Novel(url, title, languageOf(lang), author = author, thumbnailUrl = cover, status = NovelStatus.COMPLETED, initialized = true)

private fun readTxt(bytes: ByteArray, url: String, title: String): ImportedBook {
    val text = when {
        bytes.size >= 2 && (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ||
            bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) -> bytes.toString(Charsets.UTF_16)
        else -> runCatching {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { bytes.toString(Charsets.ISO_8859_1) }
    }.removePrefix("\uFEFF")
    val chapters = mutableListOf<ImportedChapter>()
    val pages = mutableListOf<PageContent>()
    val paragraph = StringBuilder()
    var heading = title
    fun flushParagraph() {
        if (paragraph.isNotEmpty()) pages += PageContent.Text(paragraph.toString())
        paragraph.clear()
    }
    fun finishChapter() {
        flushParagraph()
        if (pages.isNotEmpty()) chapters += ImportedChapter(heading, pages.toList())
        pages.clear()
    }
    text.lineSequence().forEach { raw ->
        val line = raw.trim()
        when {
            line.isEmpty() -> flushParagraph()
            line.length <= 120 && chapterHeading.matches(line) -> {
                finishChapter()
                heading = line
            }
            else -> {
                if (paragraph.isNotEmpty()) paragraph.append('\n')
                paragraph.append(raw)
            }
        }
    }
    finishChapter()
    return ImportedBook(localNovel(url, title), chapters)
}

private fun readEpub(path: Path, url: String, fallback: String): ImportedBook = ZipFile(path.toFile()).use { zip ->
    var remaining = MAX_BOOK_BYTES
    fun readEntry(entry: String): ByteArray? {
        val member = zip.getEntry(entry) ?: return null
        if (member.isDirectory) return null
        return zip.getInputStream(member).use { it.readLimited(remaining) }.also { remaining -= it.size }
    }
    fun xml(entry: String) = Jsoup.parse(readEntry(entry)?.toString(Charsets.UTF_8)
        ?: error("EPUB is missing $entry"), "", Parser.xmlParser())
    val rootFile = xml("META-INF/container.xml").localElements("rootfile").firstOrNull()
        ?.attr("full-path")?.takeIf(String::isNotBlank) ?: error("EPUB has no package document")
    val book = xml(rootFile)
    val manifest = book.localElements("manifest").firstOrNull()?.localElements("item").orEmpty()
    val items = manifest.associateBy { it.attr("id") }
    val spine = book.localElements("spine").firstOrNull()?.localElements("itemref").orEmpty()
    val metadata = book.localElements("metadata").firstOrNull()
    fun metadataText(tag: String) = metadata?.localElements(tag)?.firstOrNull()?.text()?.takeIf(String::isNotBlank)
    val toc = buildMap<String, String> {
        manifest.firstOrNull { "nav" in it.attr("properties").split(' ') }?.let { item ->
            val entry = archivePath(rootFile, item.attr("href")) ?: return@let
            val html = readEntry(entry)?.toString(Charsets.UTF_8) ?: return@let
            Jsoup.parse(html).select("nav a[href]").forEach { link ->
                val label = link.text().trim()
                val page = archivePath(entry, link.attr("href"))
                if (page != null && label.isNotEmpty()) putIfAbsent(page, label)
            }
        }
    }
    val coverId = metadata?.localElements("meta")?.firstOrNull { it.attr("name") == "cover" }?.attr("content")
    val cover = manifest.firstOrNull { "cover-image" in it.attr("properties").split(' ') }
        ?: items[coverId]
    val images = mutableMapOf<String, String?>()
    fun image(entry: String): String? = images.getOrPut(entry) {
        val subtype = when (entry.substringAfterLast('.').lowercase(java.util.Locale.ROOT)) {
            "jpg", "jpeg" -> "jpeg"
            "png" -> "png"
            "gif" -> "gif"
            "webp" -> "webp"
            else -> null
        } ?: return@getOrPut null
        readEntry(entry)?.let { "data:image/$subtype;base64,${Base64.getEncoder().encodeToString(it)}" }
    }
    var imageBudget = MAX_BOOK_BYTES
    val chapters = spine.mapIndexedNotNull { index, ref ->
        val item = items[ref.attr("idref")] ?: return@mapIndexedNotNull null
        val entry = archivePath(rootFile, item.attr("href")) ?: return@mapIndexedNotNull null
        val html = readEntry(entry)?.toString(Charsets.UTF_8) ?: return@mapIndexedNotNull null
        val doc = Jsoup.parse(html)
        doc.select("script,style,noscript").remove()
        val heading = doc.selectFirst("h1,h2,h3")
        val title = toc[entry] ?: heading?.text()?.takeIf(String::isNotBlank)
            ?: doc.title().ifBlank { "Chapter ${index + 1}" }
        val content = mutableListOf<PageContent>()
        val paragraph = StringBuilder()
        fun flushParagraph() {
            paragraph.toString().trim().takeIf(String::isNotBlank)?.let { content += PageContent.Text(it) }
            paragraph.clear()
        }
        NodeTraversor.filter(object : NodeFilter {
            override fun head(node: Node, depth: Int): FilterResult {
                if (node is TextNode) paragraph.append(node.wholeText)
                if (node !is Element) return FilterResult.CONTINUE
                if (node === heading && node.text() == title && content.isEmpty() && paragraph.isBlank()) {
                    return FilterResult.SKIP_ENTIRELY
                }
                if (node.isBlock) flushParagraph()
                when (node.normalName()) {
                    "br" -> paragraph.append('\n')
                    "img" -> archivePath(entry, node.attr("src"))?.let(::image)?.let {
                        flushParagraph()
                        imageBudget -= it.length
                        require(imageBudget >= 0) { "EPUB illustrations exceed 32 MB" }
                        content += PageContent.Image(it)
                    }
                    "hr" -> content += PageContent.Separator()
                }
                return FilterResult.CONTINUE
            }

            override fun tail(node: Node, depth: Int): FilterResult {
                if (node is Element && node.isBlock) flushParagraph()
                return FilterResult.CONTINUE
            }
        }, doc.body())
        flushParagraph()
        content.takeIf { list -> list.any { it is PageContent.Text } }?.let { ImportedChapter(title, it) }
    }
    ImportedBook(localNovel(url, metadataText("title") ?: fallback, metadataText("language").orEmpty(),
        metadataText("creator"), cover?.attr("href")?.let { archivePath(rootFile, it) }?.let(::image)), chapters)
}

private fun Element.localElements(name: String) =
    allElements.filter { it.tagName().substringAfterLast(':').equals(name, ignoreCase = true) }

private fun archivePath(from: String, href: String): String? = runCatching {
    val target = URI(href.replace(" ", "%20"))
    if (target.isAbsolute || target.rawAuthority != null || target.rawPath.isNullOrEmpty()) return null
    val resolved = URI(null, null, "/$from", null).resolve(target).normalize().path.removePrefix("/")
    resolved.takeUnless { it.isBlank() || it.contains('\\') || it.split('/').any { part -> part == ".." } }
}.getOrNull()

private fun InputStream.readLimited(max: Int): ByteArray =
    readNBytes(max + 1).also { require(it.size <= max) { "Unpacked book content exceeds 32 MB" } }
