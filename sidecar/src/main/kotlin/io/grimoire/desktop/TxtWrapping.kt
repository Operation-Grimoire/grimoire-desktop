package io.grimoire.desktop

/**
 * Many TXT files break every line at a fixed width, as Project Gutenberg's do at 72 columns. The reader wraps
 * lines itself, so a break kept from such a file leaves a ragged edge in the middle of a sentence. These rules
 * tell such breaks from the ones the author made, and only white space is ever changed.
 */
internal class TxtWrapping private constructor(private val width: Int?) {
    /** The text of a paragraph: its [lines] as one where the file wrapped them, else with their breaks. */
    fun text(lines: List<String>): String {
        if (!isWrapped(lines)) return lines.joinToString("\n")
        val text = StringBuilder(lines.sumOf { it.length + 1 })
        // Whether the text so far ends in a hyphen that breaks a word, or in a dash set close: neither has a space
        // after it. Told from the last line alone, as a paragraph can be as long as the file.
        var close = false
        for (line in lines) {
            val own = line.trim()
            if (text.isNotEmpty() && !close) text.append(' ')
            text.append(own)
            val before = own.indexOfLast { it != '-' && it != '\u2014' }
            // A line of dashes only is set as the space before it says, and a rule above the text stands apart.
            if (before >= 0) close = before < own.lastIndex && !own[before].isWhitespace()
        }
        return text.toString()
    }

    /**
     * A wrapped line is full: the first word of the next one had no room left in it. A paragraph counts as
     * wrapped when that is so of nearly all its breaks, one in eight apart. Verse, lists, addresses and
     * dialogue break earlier, and a line set in from the margin is set so on purpose. Verse as wide as the
     * page is told by its capitals.
     */
    private fun isWrapped(lines: List<String>): Boolean {
        if (width == null || lines.size < 2 || lines.drop(1).any(::isIndented) || hasNoWordSpaces(lines)) return false
        if (lines.size > LINES_OF_VERSE && lines.drop(1).all(::startsWithCapital)) return false
        val lengths = lines.map { it.trimEnd().length }
        // Long verse is as wide as the page now and then, and most of its lines are not.
        val full = maxOf((lengths.max() - TOLERANCE).toDouble(), width * SHARE_OF_WIDTH)
        val breaks = lines.size - 1
        val early = (0 until breaks).count { lengths[it] + 1 + firstWordLength(lines[it + 1]) < full }
        return early * 8 <= breaks
    }

    companion object {
        /** Fewer broken lines than this say nothing about the width of a file. */
        private const val ENOUGH_LINES = 20
        private const val TOLERANCE = 3
        private const val SHARE_OF_WIDTH = 0.85

        /** This many lines in a row that follow another and all start with a capital are no chance. */
        private const val LINES_OF_VERSE = 4

        /**
         * The rules for a file with these [paragraphs]: the width it is wrapped at is what nine in ten of its
         * broken lines keep to. A file where most lines start with a capital is a book of verse, wrapped nowhere.
         */
        fun of(paragraphs: List<List<String>>): TxtWrapping {
            val lengths = paragraphs.flatMap { lines -> lines.dropLast(1).map { it.trimEnd().length } }.sorted()
            val capitals = paragraphs.sumOf { lines -> lines.drop(1).count(::startsWithCapital) }
            return TxtWrapping(if (lengths.size < ENOUGH_LINES || capitals * 2 > lengths.size) null else lengths[lengths.size * 9 / 10])
        }

        private fun startsWithCapital(line: String) = line.firstOrNull(Char::isLetter)?.isUpperCase() == true

        private fun isIndented(line: String): Boolean {
            val indent = line.takeWhile(Char::isWhitespace)
            return indent.length >= 2 || '\t' in indent
        }

        private fun firstWordLength(line: String) = line.trimStart().indexOfFirst(Char::isWhitespace).let { if (it < 0) line.trim().length else it }

        /** Whether the paragraph is in a script that puts no space between words: a space at each break would be one too many. */
        private fun hasNoWordSpaces(lines: List<String>): Boolean {
            var letters = 0
            var unspaced = 0
            for (line in lines) line.codePoints().filter(Character::isLetter).forEach {
                letters++
                if (Character.UnicodeScript.of(it) in NO_WORD_SPACES) unspaced++
            }
            return unspaced > 0 && unspaced * 4 >= letters
        }

        private val NO_WORD_SPACES = setOf(
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.BOPOMOFO, Character.UnicodeScript.THAI, Character.UnicodeScript.LAO,
            Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR, Character.UnicodeScript.TIBETAN,
        )
    }
}
