package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class EpubImage(val bytes: ByteArray, val mime: String)

internal fun writeEpub(
    path: Path,
    book: SavedBook,
    readPages: (String) -> List<NovelPage>,
    cachedImage: (String) -> EpubImage? = { null },
): Int {
    val chapters = readingOrder(book.chapters).filter { it.url in book.downloaded && !it.locked }
    require(chapters.isNotEmpty()) { "Download a chapter before exporting this book" }
    val novel = book.effectiveNovel()
    val title = epubText(novel.title)
    val author = novel.author?.let(::epubText)
    val language = novel.language.code.ifBlank { "und" }
    val target = path.toAbsolutePath()
    target.parent?.let(Files::createDirectories)
    val staging = Files.createTempFile(target.parent, ".grimoire-book-", ".epub")
    try {
        ZipOutputStream(Files.newOutputStream(staging)).use { zip ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val heading = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            }
            zip.putNextEntry(heading)
            zip.write(mime)
            zip.closeEntry()
            zip.text("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""")
            val manifest = StringBuilder()
            val spine = StringBuilder()
            val nav = StringBuilder()
            val images = mutableMapOf<String, String?>()
            fun image(url: String, cover: Boolean = false): String? = images.getOrPut(url) {
                val contents = embeddedEpubImage(url) ?: cachedImage(url) ?: return@getOrPut null
                val mimeType = contents.mime.substringBefore(';')
                val extension = when (mimeType) {
                    "image/jpeg" -> "jpg"
                    "image/png" -> "png"
                    "image/gif" -> "gif"
                    "image/webp" -> "webp"
                    else -> return@getOrPut null
                }
                val id = "image${images.size}"
                val name = "images/$id.$extension"
                zip.entry("OEBPS/$name", contents.bytes)
                val props = if (cover) """ properties="cover-image"""" else ""
                manifest.append("""<item id="$id" href="$name" media-type="$mimeType"$props/>""")
                name
            }
            novel.thumbnailUrl?.let { image(it, cover = true) }
            chapters.forEachIndexed { index, chapter ->
                val id = "c${index + 1}"
                val chapterTitle = epubText(chapter.name)
                val body = buildString {
                    append("<h1>$chapterTitle</h1>")
                    readPages(chapter.url).forEach { page ->
                        when (val content = page.content) {
                            is PageContent.Text -> append("<p>${epubText(content.text).replace("\n", "<br/>")}</p>")
                            is PageContent.Image -> image(content.url)?.let { append("""<p><img src="$it" alt=""/></p>""") }
                            is PageContent.Separator -> append("<hr/>")
                        }
                    }
                }
                zip.text("OEBPS/$id.xhtml", xhtml(chapterTitle, body))
                manifest.append("""<item id="$id" href="$id.xhtml" media-type="application/xhtml+xml"/>""")
                spine.append("""<itemref idref="$id"/>""")
                nav.append("""<li><a href="$id.xhtml">$chapterTitle</a></li>""")
            }
            zip.text("OEBPS/nav.xhtml", xhtml("Contents", """<nav epub:type="toc"><ol>$nav</ol></nav>"""))
            val modified = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            zip.text("OEBPS/book.opf", """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book-id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="book-id">urn:uuid:${UUID.randomUUID()}</dc:identifier>
                    <dc:title>$title</dc:title><dc:language>$language</dc:language>
                    ${author?.let { "<dc:creator>$it</dc:creator>" }.orEmpty()}
                    <meta property="dcterms:modified">$modified</meta>
                  </metadata>
                  <manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>$manifest</manifest>
                  <spine>$spine</spine>
                </package>""")
        }
        try { Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(staging, target, REPLACE_EXISTING) }
    } finally {
        Files.deleteIfExists(staging)
    }
    return chapters.size
}

private fun xhtml(title: String, body: String): String =
    """<?xml version="1.0" encoding="UTF-8"?>
    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
      <head><title>$title</title></head><body>$body</body>
    </html>"""

private fun epubText(text: String): String {
    val clean = buildString(text.length) {
        text.codePoints().forEach { cp ->
            if (cp == 9 || cp == 10 || cp == 13 || cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF) {
                appendCodePoint(cp)
            }
        }
    }
    return clean.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** Saves a chapter illustration to [path] with its original bytes. [load] reads one that is not embedded in the chapter. */
internal fun saveImage(path: Path, url: String, load: (String) -> EpubImage) {
    val image = embeddedEpubImage(url) ?: try { load(url) } catch (failure: Exception) {
        throw java.io.IOException("Could not load this image", failure)
    }
    try {
        val target = path.toAbsolutePath()
        val staging = Files.createTempFile(target.parent, ".grimoire-image-", ".tmp")
        try {
            Files.write(staging, image.bytes)
            try { Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(staging, target, REPLACE_EXISTING) }
        } finally {
            Files.deleteIfExists(staging)
        }
    } catch (failure: java.io.IOException) {
        throw java.io.IOException("Could not save the image to ${path.fileName}", failure)
    }
}

private fun embeddedEpubImage(url: String): EpubImage? {
    val mime = url.substringBefore(";base64,", "").removePrefix("data:")
    if (!mime.startsWith("image/")) return null
    return runCatching { EpubImage(Base64.getDecoder().decode(url.substringAfter(";base64,")), mime) }.getOrNull()
}

private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
    putNextEntry(ZipEntry(name))
    write(bytes)
    closeEntry()
}

private fun ZipOutputStream.text(name: String, text: String) = entry(name, text.toByteArray(Charsets.UTF_8))
