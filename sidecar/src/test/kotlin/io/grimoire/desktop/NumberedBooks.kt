package io.grimoire.desktop

import io.grimoire.reading.NovelKey
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberedEpubLists
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.LocalBooks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** A document of a source EPUB: what it is called, and whether it has more than a heading. Only Android listed one without. */
internal class BookPage(val title: String, val text: Boolean = true, val words: String? = null)

/** A source EPUB on disk, with what each version of the two apps makes of it. */
internal class NumberedBook(val pages: List<BookPage>, val path: Path) {
    init {
        Files.write(path, EpubSourceTest.book(pages.mapIndexed { i, page ->
            page.title to if (page.words != null) "<p>${page.words}</p><p>And more of it.</p>" else if (page.text) "<p>What page $i of ${page.title} tells, at some length.</p><p>And more of it.</p>" else ""
        }))
    }

    val hash: String = Files.newInputStream(path).use(LocalBooks::sha256)
    val now: SourceBook = readSourceBook(path, hash, "/n/1", "Book")
    val addresses: List<String> = checkNotNull(now.addresses).addresses

    /** The pages in the list of a version before the lasting addresses. */
    fun listOf(app: NumberingApp): List<Int> = NumberedEpubLists.of(path.toFile(), app)!!.map { old -> now.chapters.indexOfFirst { it.file == old.file } }

    /** The address book as the other app has it: to the code here, its own list is always the one of the computer. */
    val ofPhone: SourceAddresses = SourceAddresses(addresses, checkNotNull(EpubNumbers.decode(now.addresses!!.numbers.encode()
        .replace("\"phone\"", "\"other\"").replace("\"computer\"", "\"phone\"").replace("\"other\"", "\"computer\""))))

    /** The file an earlier version of [app] wrote; without [names] one that does not say which app it is from. */
    fun backup(
        key: NovelKey, app: NumberingApp, file: Path, read: Set<Int>, place: Int? = null, resume: Int? = place, names: Boolean = true,
    ): BackupContents {
        val list = listOf(app)
        val root = JSONObject().put("version", 2).put("createdAt", 1L).put("novels", JSONArray().put(JSONObject()
            .put("sourceId", key.sourceId).put("url", key.url).put("title", "Book").put("favorite", true).put("lastReadAt", 1_700_000_000_000L)
            .put("resumeChapterUrl", resume?.let { "${key.url}/${list.indexOf(it)}" } ?: JSONObject.NULL)
            .put("chapters", JSONArray(list.mapIndexedNotNull { n, page ->
                if (page !in read && page != place) null else JSONObject().put("url", "${key.url}/$n").put("name", pages[page].title)
                    .put("chapterNumber", n + 1).put("read", page in read).put("readProgress", if (page == place) .4 else 0.0)
                    .apply { if (page in read) put("firstReadAt", 1_700_000_000_000L + n) }
            }))))
        if (names) root.put("appVersionName", if (app == NumberingApp.COMPUTER) "desktop-0.1.0-alpha.32" else "0.1.0-beta.425")
        return readBackup(Files.writeString(file, root.toString()))
    }

    companion object {
        /** The way of Persuasion: Desktop left the headings of the volumes out. */
        val PERSUASION = listOf(
            BookPage("Persuasion"), BookPage("Volume the First", text = false), BookPage("Kellynch"), BookPage("Uppercross"), BookPage("Lyme"),
            BookPage("Volume the Second", text = false), BookPage("Bath"), BookPage("The Letter"), BookPage("Finis"),
        )

        /** As versions before the lasting addresses stored [book]; without [noted], as one before chapter identities did. */
        fun LocalLibrary.storeNumbered(key: NovelKey, book: NumberedBook, app: NumberingApp = NumberingApp.COMPUTER, noted: Boolean = true) {
            val (novel, chapters) = parseSourceEpub(book.path, key.url, "Book")
            if (book(key) == null) rememberSourceBook(key, novel.copy(url = key.url))
            favorite(key, true)
            storeSourceEpub(key, novel, if (app == NumberingApp.COMPUTER) chapters else book.listOf(app).map { book.now.chapters[it] }, 1L, book.path, book.hash)
            extensionWrite {
                it.execute("DELETE FROM epub_moves")
                if (!noted) it.execute("DELETE FROM source_chapter_identities")
            }
        }
    }
}

/** In memory where there is such a place: a test with hundreds of short-lived databases would mostly wait for the disk. */
internal fun memoryFolder() = TemporaryFolder(File("/dev/shm").takeIf { it.isDirectory && it.canWrite() })
