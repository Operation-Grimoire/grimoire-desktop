package io.grimoire.desktop

import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** TXT files that break every line at a fixed width, as Project Gutenberg's do at 72 columns. */
class TxtLineBreaksTest {
    @get:Rule val temp = TemporaryFolder()

    /** From "Alice's Adventures in Wonderland", in the public domain. */
    private val prose = listOf(
        "Alice was beginning to get very tired of sitting by her sister on the bank, and of having nothing to do: once or twice she had " +
            "peeped into the book her sister was reading, but it had no pictures or conversations in it, \u201cand what is the use of a book,\u201d " +
            "thought Alice \u201cwithout pictures or conversations?\u201d",
        "So she was considering in her own mind (as well as she could, for the hot day made her feel very sleepy and stupid), whether the " +
            "pleasure of making a daisy-chain would be worth the trouble of getting up and picking the daisies, when suddenly a White Rabbit " +
            "with pink eyes ran close by her.",
        "There was nothing so very remarkable in that; nor did Alice think it so very much out of the way to hear the Rabbit say to itself, " +
            "\u201cOh dear! Oh dear! I shall be late!\u201d (when she thought it over afterwards, it occurred to her that she ought to have " +
            "wondered at this, but at the time it all seemed quite natural); but when the Rabbit actually took a watch out of its " +
            "waistcoat-pocket, and looked at it, and then hurried on, Alice started to her feet, for it flashed across her mind that she had " +
            "never before seen a rabbit with either a waistcoat-pocket, or a watch to take out of it, and burning with curiosity, she ran " +
            "across the field after it, and fortunately was just in time to see it pop down a large rabbit-hole under the hedge.",
        "In another moment down went Alice after it, never once considering how in the world she was to get out again.",
        "The rabbit-hole went straight on like a tunnel for some way, and then dipped suddenly down, so suddenly that Alice had not a moment " +
            "to think about stopping herself before she found herself falling down a very deep well.",
    )

    private fun wrap(text: String, width: Int = 72): String {
        val lines = mutableListOf(StringBuilder())
        for (word in text.split(' ')) {
            if (lines.last().isNotEmpty() && lines.last().length + 1 + word.length > width) lines += StringBuilder()
            if (lines.last().isNotEmpty()) lines.last().append(' ')
            lines.last().append(word)
        }
        return lines.joinToString("\n")
    }

    private fun file(text: String): Path = temp.newFolder().toPath().resolve("Wrapped.txt").also { Files.writeString(it, text) }
    private fun texts(text: String) = parseLocalBook(file(text)).chapters.flatMap { it.content }.map { (it as PageContent.Text).text }
    private fun letters(text: String) = text.filterNot(Char::isWhitespace)

    /** What becomes of [paragraph] in a book of wrapped prose. */
    private fun among(paragraph: String, width: Int = 72): String {
        val texts = texts((prose.map { wrap(it, width) } + paragraph + prose.map { wrap(it, width) }).joinToString("\n\n"))
        assertEquals(prose, texts.take(prose.size))
        assertEquals(prose, texts.takeLast(prose.size))
        return texts[prose.size].also { assertEquals(2 * prose.size + 1, texts.size) }
    }

    @Test fun wrappedProseFlowsAsOneLineAParagraph() {
        val book = prose + prose
        for (width in listOf(60, 65, 72, 80, 100)) {
            val text = book.joinToString("\n\n") { wrap(it, width) }
            assertEquals("at $width columns", book, texts(text))
            assertEquals("with Windows line ends, at $width columns", book, texts(text.replace("\n", "\r\n")))
        }
        // The first line set in, and white space left at the ends of lines.
        assertEquals(prose[1], among("  " + wrap(prose[1]).replace("\n", " \n")))
    }

    @Test fun noLetterIsEverAddedOrLost() {
        val text = listOf("Chapter 1", wrap(prose[0]), "Roses are red,\nviolets are blue.", "Chapter 2", wrap(prose[2]), "- one\n- two",
            wrap(prose[2].replace(" and ", "\u2014"), 40), wrap(prose[4]), "12 High Street\n    Oxford").joinToString("\n\n")
        val book = parseLocalBook(file(text))
        assertEquals(letters(text), letters(book.chapters.joinToString("") { chapter ->
            chapter.title + chapter.content.joinToString("") { (it as PageContent.Text).text }
        }))
    }

    @Test fun verseKeepsItsLines() {
        val verse = "Shall I compare thee to a summer\u2019s day?\nThou art more lovely and more temperate:\n" +
            "Rough winds do shake the darling buds of May,\nAnd summer\u2019s lease hath all too short a date."
        assertEquals(verse, among(verse))
        // Lines about as long as the file is wide.
        val long = "This is the forest primeval. The murmuring pines and the hemlocks,\n" +
            "Bearded with moss, and in garments green, indistinct in the twilight,\n" +
            "Stand like Druids of eld, with voices sad and prophetic,\n" +
            "Stand like harpers hoar, with beards that rest on their bosoms."
        assertEquals(long, among(long))
        // As wide as the page in every line.
        val full = "And so the sailors rowed the boat along the river to the distant sea\n" +
            "While all the birds that nested by the shore were singing in the trees\n" +
            "And no one on the water knew the hour or cared to ask the captain it\n" +
            "For evening came as slowly as the tide that carried them away from home\n" +
            "And morning was a story that the old men told each other in the dark"
        assertEquals(full, among(full))
        // Books of nothing else.
        for (poem in listOf(verse, long, full)) assertEquals(List(10) { poem }, texts(List(10) { poem }.joinToString("\n\n")))
    }

    @Test fun whatIsSetLineByLineStaysSo() {
        for (kept in listOf(
            "\u201cWho is there?\u201d\n\u201cIt is I.\u201d\n\u201cCome in, then, and shut the door.\u201d",
            "- apples\n- pears\n- plums and a pound of the best butter",
            "1. The shop, before it opens\n2. The street\n3. The shop again",
            "Mr. Charles Lutwidge\n12 High Street\nOxford\nEngland",
            "PART ONE\nDOWN THE RABBIT-HOLE",
            "Yours sincerely,\nAlice",
        )) assertEquals(kept, among(kept))
        // Set in from the margin on purpose, however long the lines are.
        val indented = wrap(prose[2]).lines().joinToString("\n") { "    $it" }
        assertEquals(indented, among(indented))
        val tabbed = wrap(prose[2]).replace("\n", "\n\t")
        assertEquals(tabbed, among(tabbed))
    }

    @Test fun aLineThatEndsInAHyphenOrADashTakesNoSpace() {
        val broken = "It was just in time to see the White Rabbit hurry by, in a waistcoat-\n" +
            "pocketed coat, and the Queen, who had been looking at it all this time\u2014\n" +
            "for she never forgave anyone\u2014turned away from him in a passion, crying--\n" +
            "off with his head."
        assertEquals("It was just in time to see the White Rabbit hurry by, in a waistcoat-pocketed coat, and the Queen, who had been " +
            "looking at it all this time\u2014for she never forgave anyone\u2014turned away from him in a passion, crying--off with his head.",
            among(broken))
    }

    @Test fun aDashSetOpenKeepsTheSpaceAfterIt() {
        for (dash in listOf("-", "--", "\u2014")) {
            val broken = "It was just in time to see the White Rabbit hurry by, and she waited $dash\n" +
                "for a while, and nobody came to tell her what all of this was about, so\nshe went home."
            assertEquals(broken.replace('\n', ' '), among(broken))
        }
    }

    @Test fun aLineOfDashesIsSetAsTheOneBeforeIt() {
        fun joined(vararg lines: String) = among(lines.joinToString("\n"))
        val dashes = "-".repeat(72)
        val open = "It was just in time to see the White Rabbit hurry by, and she had waited"
        val close = "It was just in time to see the White Rabbit hurry by, in his best waist-"
        assertEquals("$open $dashes $dashes for a while", joined(open, dashes, dashes, "for a while"))
        assertEquals("$close$dashes${dashes}coat", joined(close, dashes, dashes, "coat"))
        assertEquals("a rule above the text", "$dashes $open for a while", joined(dashes, open, "for a while"))
    }

    /** One blank line in the file is enough to make the rest of it one paragraph. */
    @Test(timeout = 20_000) fun aParagraphAsLongAsTheFileIsJoinedInOneGo() {
        for (line in listOf("it was just in time to see the White Rabbit hurry by, and she had waited", "-".repeat(72))) {
            val lines = List(200_000) { line }
            val joined = texts("Alice\n\n" + lines.joinToString("\n") + "\n")[1]
            assertFalse('\n' in joined)
            assertEquals(200_000 * letters(line).length, letters(joined).length)
        }
    }

    @Test fun aScriptWithoutWordSpacesIsLeftAlone() {
        val line = "\u543e\u8f29\u306f\u732b\u3067\u3042\u308b\u3002\u540d\u524d\u306f\u307e\u3060\u7121\u3044\u3002\u3069\u3053\u3067\u751f\u308c\u305f\u304b\u3068\u3093\u3068\u898b\u5f53\u304c\u3064\u304b\u306c\u3002"
        val paragraph = List(4) { line }.joinToString("\n")
        assertEquals(List(10) { paragraph }, texts(List(10) { paragraph }.joinToString("\n\n")))
        assertEquals(paragraph, among(paragraph))
        val thai = List(4) { "\u0e2a\u0e27\u0e31\u0e2a\u0e14\u0e35\u0e0a\u0e32\u0e27\u0e42\u0e25\u0e01".repeat(5) }.joinToString("\n")
        assertEquals(thai, among(thai))
        // A name in such a script does not make the text one.
        val named = "She asked the way to \u6771\u4eac of everyone she met on the road that day, and"
        assertEquals("$named " + "nobody knew.", among("$named\nnobody knew."))
    }

    @Test fun aShortFileSaysNothingOfItsWidth() {
        val text = wrap(prose[0])
        assertEquals(listOf(text), texts("$text\n\nThe end.").take(1))
    }

    @Test fun aFileWithALineForEachParagraphStaysSo() {
        val text = "Chapter 1\n" + prose.joinToString("\n") + "\nChapter 2\n" + prose.joinToString("\n")
        assertEquals(prose + prose, texts(text))
    }

    // ---- Books imported earlier ----

    private val book = "Chapter 1\n\n" + prose.joinToString("\n\n") { wrap(it) } + "\n\nChapter 2\n\n" + prose.reversed().joinToString("\n\n") { wrap(it) } + "\n"

    /** A library with the book as earlier versions stored it: with the line breaks of the file. */
    private fun earlier(library: LocalLibrary, text: String = book): SavedBook {
        val imported = parseLocalBook(file(text))
        val old = imported.chapters.map { chapter ->
            chapter.copy(content = chapter.content.map { PageContent.Text(wrap((it as PageContent.Text).text)) })
        }
        val saved = library.importLocalBook(ImportedBook(imported.novel, old, imported.format, imported.sha256, imported.original, imported.numbering), 1L)
        library.extensionWrite { it.execute("INSERT OR REPLACE INTO settings VALUES('txt_split','android-1')") }
        return saved
    }

    private fun LocalLibrary.text(key: ChapterKey) = downloaded(key)!!.map { (it.content as PageContent.Text).text }
    private fun LocalLibrary.projection(key: ChapterKey) = downloaded(key)!!.let { ReadingProjection.create(key, it, it.mapIndexed(::ProjectedPage)) }
    private fun LocalLibrary.count(table: String) = extensionRead { db -> db.query("SELECT COUNT(*) FROM $table") { it.getInt(1) }.single() }

    private fun LocalLibrary.checkpoint(chapter: ChapterKey, page: Int) {
        val projection = projection(chapter)
        val session = checkNotNull(registerReadingSession(checkNotNull(readObserved(chapter).observation), checkNotNull(projection.document)) {})
        assertTrue(commitReadingCheckpoint(CheckpointCommand(session, 1, checkNotNull(projection.capture(page)))) {} is CheckpointCommit.Committed)
    }

    @Test fun aBookImportedEarlierIsPutRightOnceWithItsPlacesAndMarks() {
        val dir = temp.newFolder().toPath()
        val key = LocalLibrary(dir).use { library ->
            val book = earlier(library)
            val (one, two) = book.chapters.map { ChapterKey(book.key, it.url) }
            assertEquals(prose.map { wrap(it) }, library.text(one))
            library.position(one, 2, 7, portable = PortableChapterProgress(0.5, 3, 0))
            library.flush()
            library.checkpoint(one, 2)
            library.checkpoint(two, 3)
            library.markChapters(listOf(two), true, 50L)
            book.key
        }
        LocalLibrary(dir).use { library ->
            val before = library.book(key)!!
            val (one, two) = before.chapters.map { ChapterKey(key, it.url) }
            assertEquals(1, library.resplitTxtBooks())
            assertEquals(prose, library.text(one))
            assertEquals(prose.reversed(), library.text(two))
            assertEquals("nothing else changed", before.copy(), library.book(key)!!)
            // The same paragraphs of the new text.
            assertEquals(2, library.count("reading_checkpoints"))
            assertEquals(library.projection(one).capture(2), library.readReadingCheckpoint(one))
            assertEquals(library.projection(two).capture(3), library.readReadingCheckpoint(two))
        }
        // The next start changes nothing, and does not look at the files again.
        LocalLibrary(dir).use { library ->
            fun rows() = library.extensionRead { db ->
                db.query("SELECT chapter_url || revision || content FROM contents ORDER BY chapter_url") { it.getString(1) } +
                    db.query("SELECT chapter_url || state FROM reading_checkpoints ORDER BY chapter_url") { it.getString(1) }
            }
            val rows = rows()
            assertEquals(0, library.resplitTxtBooks())
            // Nor would it if it did.
            library.extensionWrite { it.execute("DELETE FROM settings WHERE name='txt_split'") }
            assertEquals(0, library.resplitTxtBooks())
            assertEquals(rows, rows())
        }
    }

    @Test fun aBookThatIsAlsoSplitAnewKeepsThePlaceInAChapterThatStays() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val book = earlier(library)
            val (one, two) = book.chapters.map { ChapterKey(book.key, it.url) }
            library.checkpoint(two, 1)
            library.checkpoint(one, 1)
            // An older parser found another chapter between the two.
            library.extensionWrite { db ->
                db.rekeyBook(book.key, book.key) { url -> if (url == two.url) "${book.key.url}/3" else url }
                val stored = library.book(book.key)!!
                db.putBook(stored.copy(chapters = listOf(stored.chapters[0], stored.chapters[0].copy(url = two.url, name = "Not a heading"), stored.chapters[1])))
            }
            assertEquals(1, library.resplitTxtBooks())
            assertEquals(book.chapters.map { it.url }, library.book(book.key)!!.chapters.map { it.url })
            assertEquals(prose.reversed(), library.text(two))
            assertEquals(library.projection(one).capture(1), library.readReadingCheckpoint(one))
            assertEquals(library.projection(two).capture(1), library.readReadingCheckpoint(two))
        }
    }

    /** A book from the Book Locker names the text before its first heading after the cloud's file, not after its title. */
    @Test fun aBookWhoseTextWasNamedAfterAnotherFileKeepsItsPlaces() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val book = earlier(library, prose.joinToString("\n\n") { wrap(it) } + "\n\n" + this.book)
            library.extensionWrite { db ->
                db.putBook(book.copy(chapters = listOf(book.chapters[0].copy(name = "Another file")) + book.chapters.drop(1)))
            }
            val before = ChapterKey(book.key, book.chapters[0].url)
            library.checkpoint(before, 2)
            library.markChapters(listOf(before), true, 50L)
            assertEquals(1, library.resplitTxtBooks())
            assertEquals(prose, library.text(before))
            assertEquals(library.projection(before).capture(2), library.readReadingCheckpoint(before))
            assertEquals(setOf(before.url), library.book(book.key)!!.readChapters)
            assertEquals("Another file", library.book(book.key)!!.chapters[0].name)
        }
    }

    @Test fun aDamagedChapterTakesItsTextFromTheFileAndHoldsUpNoOther() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val damaged = earlier(library)
            val other = earlier(library, this.book.replace("Chapter 2", "Chapter 3"))
            val (one, two) = damaged.chapters.map { ChapterKey(damaged.key, it.url) }
            library.checkpoint(one, 2)
            library.checkpoint(two, 2)
            library.extensionWrite { it.execute("UPDATE contents SET digest='bad' WHERE novel_url=? AND chapter_url=?", one.novel.url, one.url) }
            assertEquals(2, library.resplitTxtBooks())
            assertEquals(prose, library.text(one))
            assertEquals(prose.reversed(), library.text(two))
            assertEquals(library.projection(two).capture(2), library.readReadingCheckpoint(two))
            assertEquals(prose, library.text(ChapterKey(other.key, other.chapters[0].url)))
        }
    }

    @Test fun aFileThatCannotBeReadIsLoggedAndTriedAgainAndADamagedOneIsNot() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val book = earlier(library)
            val one = ChapterKey(book.key, book.chapters[0].url)
            val log = mutableListOf<String>()
            assertEquals(0, library.resplitTxtBooks(log::add) { _, _ -> throw java.io.IOException("a path") })
            assertEquals(listOf("IOException"), log)
            assertEquals(1, library.resplitTxtBooks(log::add))
            assertEquals(prose, library.text(one))
            assertEquals(1, log.size)

            library.extensionWrite { it.execute("DELETE FROM settings WHERE name='txt_split'") }
            assertEquals(0, library.resplitTxtBooks(log::add) { _, _ -> throw IllegalArgumentException("a title") })
            assertEquals(listOf("IOException", "IllegalArgumentException"), log)
            assertEquals(0, library.resplitTxtBooks(log::add) { _, _ -> error("asked again") })
            assertEquals("not asked again", 2, log.size)
        }
    }

    @Test fun aBookWhoseFileIsGoneStaysAsItIsAndImportingItAgainPutsItRight() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val book = earlier(library)
            val one = ChapterKey(book.key, book.chapters[0].url)
            library.checkpoint(one, 4)
            Files.delete(library.importedOriginal(book.key)!!)
            assertEquals(0, library.resplitTxtBooks())
            assertEquals(wrap(prose[0]), library.text(one)[0])
            assertNull(library.importedOriginal(book.key))

            library.importLocalBook(parseLocalBook(file(this.book)), 2L)
            assertEquals(prose, library.text(one))
            assertEquals(library.projection(one).capture(4), library.readReadingCheckpoint(one))
            assertFalse(library.importedOriginal(book.key) == null)
        }
    }
}
