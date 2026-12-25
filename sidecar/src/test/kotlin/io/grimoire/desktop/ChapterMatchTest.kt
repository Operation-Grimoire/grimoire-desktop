package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chapter lists in which every URL changed, and more than the URLs. A stored chapter becomes the chapter it is,
 * or none: never another one, which would take its read mark. Android has the same cases.
 */
class ChapterMatchTest {
    private val first = listOf("Broken", "Silent", "Crimson", "Hollow", "Endless", "Burning", "Frozen", "Forgotten", "Golden", "Distant",
        "Hidden", "Sleeping", "Drowned", "Shattered", "Ancient", "Restless", "Pale", "Bitter", "Wandering", "Nameless", "Last", "First",
        "Waking", "Iron")
    private val second = listOf("Lighthouse", "Harbor", "Oath", "Garden", "Mirror", "Crown", "Bridge", "Lantern", "Storm", "Orchard", "Tower",
        "River", "Mask", "Feather", "Compass", "Winter", "Market", "Library", "Bell", "Desert", "Kingdom", "Letter", "Anchor", "Forest")
    private val third = listOf("", " of Ash", " at Dusk", " Beyond the Wall", " in the Rain", " and Bone")

    /** A title of its own for each chapter of a long novel. */
    private fun title(number: Int): String {
        val n = number - 1
        return first[n % first.size] + " " + second[n / first.size % second.size] + third[n / (first.size * second.size) % third.size]
    }

    private fun numbered(numbers: IntRange, name: (Int) -> String) = numbers.map { it.toFloat() to name(it) }
    private fun plain(numbers: IntRange) = numbered(numbers) { "Chapter $it: ${title(it)}" }
    private fun older(numbers: IntRange) = numbered(numbers) { "C.$it ${title(it)}" }
    private fun list(site: String, chapters: List<Pair<Float, String>>) =
        chapters.mapIndexed { at, (number, name) -> Chapter("/$site/$at", name, chapterNumber = number) }

    /** What each stored title became, or null when no chapter took over from it. */
    private fun follow(old: List<Pair<Float, String>>, new: List<Pair<Float, String>>): Map<String, String?> {
        val fetched = list("new", new)
        val moved = movedChapters(fetched, matchChapters(list("old", old), fetched))
        val names = fetched.associate { it.url to it.name }
        return list("old", old).associate { it.name to moved[it.url]?.let(names::getValue) }
    }

    private fun assertEachFollows(old: List<Pair<Float, String>>, new: List<Pair<Float, String>>) =
        assertEquals(old.zip(new) { a, b -> a.second to b.second }.toMap(), follow(old, new))

    /** Every chapter that is matched is matched to the number [now] gives it. */
    private fun assertNoneWrong(old: List<Pair<Float, String>>, new: List<Pair<Float, String>>, now: (Int) -> Int) {
        val follow = follow(old, new)
        val names = new.associate { it.first.toInt() to it.second }
        for ((number, name) in old) follow[name]?.let { assertEquals("Chapter $number took another's place", names[now(number.toInt())], it) }
    }

    // ---- Numbers ----

    @Test
    fun aNumberThatOccursTwiceNamesNothing() {
        val bare = numbered(1..10) { "C.$it" }
        val twice = numbered(1..10) { "Chapter $it" } + (5f to "Chapter 5 (2)")
        assertNull(follow(bare, twice)["C.5"])
        assertEquals("Chapter 6", follow(bare, twice)["C.6"])
        val follow = follow(twice, bare)
        assertNull(follow["Chapter 5"])
        assertNull(follow["Chapter 5 (2)"])
    }

    @Test
    fun chaptersWithoutANumberMatchByTitleOnly() {
        val old = plain(1..10) + listOf(-1f to "Extra Beach day", -1f to "Notice of a break")
        val follow = follow(old, older(1..10) + listOf(-1f to "Extra: Beach day!", -1f to "Notice: back on Monday"))
        assertEquals("Extra: Beach day!", follow["Extra Beach day"])
        assertNull(follow["Notice of a break"])
        assertEquals("C.10 ${title(10)}", follow["Chapter 10: ${title(10)}"])
        for (none in listOf(Float.NaN, Float.POSITIVE_INFINITY)) assertEquals(mapOf("Old" to null), follow(listOf(none to "Old"), listOf(none to "New")))
    }

    @Test
    fun aChapterBetweenTwoNumbersIsNeitherOfThem() {
        val old = plain(1..12) + (12.5f to "C.12.5 Side story") + plain(13..20)
        assertEachFollows(old, older(1..12) + (12.5f to "Chapter 12.5: Side story") + older(13..20))
        val gone = follow(old, older(1..20))
        assertNull(gone["C.12.5 Side story"])
        assertEquals("C.13 ${title(13)}", gone["Chapter 13: ${title(13)}"])
    }

    @Test
    fun aGapInEitherListMovesNothing() {
        val old = plain(1..30).filterNot { it.first == 7f }
        val new = older(1..30).filterNot { it.first == 19f }
        val follow = follow(old, new)
        for ((number, name) in old) assertEquals(new.firstOrNull { it.first == number }?.second, follow[name])
    }

    @Test
    fun volumesThatStartAgainMatchByTitleOnly() {
        fun volumes(prefix: String) = (1..2).flatMap { v -> (1..5).map { it.toFloat() to "$prefix$it ${title(v * 10 + it)}" } }
        assertEachFollows(volumes("C."), volumes("Chapter "))
        // Numbers 6 and 7 occur once in each list, and are of another volume in each.
        val old = numbered(1..5) { "C.$it" } + numbered(1..7) { "C.$it." }
        val new = numbered(1..7) { "Chapter $it - A" } + numbered(1..5) { "Chapter $it - B" }
        assertTrue(follow(old, new).values.all { it == null })
    }

    @Test
    fun theVolumeInTheTitleIsPartOfWhatAChapterIs() {
        val follow = follow(
            listOf(1f to "Vol. 1 Ch. 1 Dawn", 2f to "Vol. 1 Ch. 2 Dusk", 3f to "Vol. 2 Ch. 1 Dawn", 4f to "Vol. 2 Ch. 2 Dusk"),
            listOf(1f to "Volume 1 Chapter 1: Dawn", 2f to "Volume 1 Chapter 2: Dusk", 3f to "Volume 3 Chapter 1: Dawn", 4f to "Volume 3 Chapter 2: Dusk"),
        )
        assertNull(follow["Vol. 2 Ch. 1 Dawn"])
        assertNull(follow["Vol. 2 Ch. 2 Dusk"])
    }

    // ---- Lists that were numbered again ----

    @Test
    fun aPrologueThatTakesNumberOneMovesNoMarkUpByOne() {
        assertNoneWrong(plain(1..200), listOf(1f to "C.1 Prologue") + numbered(2..201) { "C.$it ${title(it - 1)}" }) { it + 1 }
    }

    @Test
    fun aChapterAddedOrTakenOutInTheMiddleStopsTheNumbersAfterIt() {
        val old = plain(1..200)
        assertNoneWrong(old, older(1..99) + numbered(100..199) { "C.$it ${title(it + 1)}" }) { if (it < 100) it else it - 1 }
        assertNoneWrong(old, older(1..99) + (100f to "C.100 Something else") + numbered(101..201) { "C.$it ${title(it - 1)}" }) {
            if (it < 100) it else it + 1
        }
    }

    @Test
    fun partsWithTitlesAlikeStayApartWhenTheNumbersMoved() {
        for (part in listOf<(Int) -> String>({ " ($it)" }, { "" })) {
            val old = plain(1..50) + numbered(51..60) { "Chapter $it: The Trial${part(it - 50)}" } + plain(61..80)
            val new = older(1..50) + (51f to "C.51 A letter") + numbered(52..61) { "C.$it The Trial${part(it - 51)}" } +
                numbered(62..81) { "C.$it ${title(it - 1)}" }
            assertNoneWrong(old, new) { if (it <= 50) it else it + 1 }
        }
    }

    // ---- Titles ----

    @Test
    fun aTitleThatOccursTwiceNamesNothing() {
        val follow = follow(plain(1..10) + listOf(11f to "C.11 Interlude", 12f to "C.12 Interlude"),
            older(1..10) + listOf(12f to "Chapter 12: Interlude", 13f to "Chapter 13: Interlude"))
        assertNull(follow["C.11 Interlude"])
        // In both lists under one number and one title.
        assertEquals("Chapter 12: Interlude", follow["C.12 Interlude"])
    }

    @Test
    fun anotherTitleCountsOnlyBetweenTwoChaptersThatStayed() {
        val old = plain(1..20)
        fun retitled(vararg numbers: Int) = older(1..20).map { if (it.first.toInt() in numbers) it.first to "C.${it.first.toInt()} Nothing alike ${it.first}" else it }
        assertEquals("C.10 Nothing alike 10.0", follow(old, retitled(10))["Chapter 10: ${title(10)}"])
        // At the end it can be a notice that gave way to the real chapter.
        assertNull(follow(old, retitled(20))["Chapter 20: ${title(20)}"])
        assertNull(follow(old, retitled(20) + older(21..22))["Chapter 20: ${title(20)}"])
        // Two in a row: another chapter may have come between.
        assertNull(follow(old, retitled(10, 11))["Chapter 10: ${title(10)}"])
    }

    @Test
    fun titlesAreTheSameButForACorrection() {
        assertTrue(alike("the grey wolf", "the gray wolf"))
        assertTrue(alike("return of the king", "the return of the king"))
        assertFalse(alike("the trial 1", "the trial 2"))
        assertFalse(alike("broken lighthouse", "silent harbor"))
        // One letter each: no pairs to compare; empty string vs non-empty also has no pairs.
        assertFalse(alike("剑", "梦"))
        assertTrue(alike("剑", "剑"))
        assertFalse(alike("", "a"))
        assertFalse(alike("a", ""))
        assertTrue(alike("", ""))
        assertNull(follow(listOf(5f to "第5章 剑"), listOf(5f to "第5章: 梦"))["第5章 剑"])
    }

    @Test
    fun shiftedUniqueWordsMatchWhenThreeOrMoreNeighboursMoveBySameOffset() {
        // 3 consecutive unique-titled chapters shifted by +1 all match.
        val old = plain(1..10)
        val shiftedByOne = listOf(1f to "C.1 Prologue") + numbered(2..11) { "C.$it ${title(it - 1)}" }
        val f = follow(old, shiftedByOne)
        for (n in 1..10) assertEquals("C.${n + 1} ${title(n)}", f["Chapter $n: ${title(n)}"])

        // Only 2 shifted neighbours do NOT match (threshold is 3).
        val twoOnly = listOf(11f to "C.11 ${title(1)}", 12f to "C.12 ${title(2)}") + older(3..10)
        val f2 = follow(old, twoOnly)
        assertNull(f2["Chapter 1: ${title(1)}"])
        assertNull(f2["Chapter 2: ${title(2)}"])

        // Lists whose numbers restart (volumes) do NOT apply shifted-run matching.
        val restartingOld = (1..2).flatMap { v -> (1..4).map { it.toFloat() to "C.$it ${title(v * 10 + it)}" } }
        val restartingNew = (1..2).flatMap { v -> (2..5).map { it.toFloat() to "Chapter $it ${title(v * 10 + it - 1)}" } }
        assertTrue(follow(restartingOld, restartingNew).values.all { it == null })
    }

    @Test
    fun theNumberAndTheWordsAreReadFromHowSitesWriteThem() {
        fun read(name: String, number: Float = -1f) = readChapterTitle(name, number)
        assertEquals(ChapterTitle(null, 12f, "the storm"), read("C.12 The Storm"))
        assertEquals(ChapterTitle(null, 12f, "the storm"), read("Chapter 12: The Storm"))
        assertEquals(ChapterTitle(null, 12.5f, "side story"), read("Ch. 12.5 - Side story"))
        assertEquals(ChapterTitle(null, 1234f, "the end"), read("Chapter 1,234: The end"))
        assertEquals(ChapterTitle(2f, 5f, "dawn"), read("Vol.2 Ch.5: Dawn"))
        assertEquals(ChapterTitle(null, 5f, "dawn"), read("5. Dawn", 5f))
        assertEquals(ChapterTitle(null, 5f, "黎明"), read("第5章 黎明", 5f))
        // A number that is not the chapter's is a part of the title.
        assertEquals(ChapterTitle(null, null, "100 days later"), read("100 Days Later", 7f))
        assertEquals(ChapterTitle(null, null, "cat 9 lives"), read("Cat 9 Lives", 3f))
    }

    // ---- What is refused ----

    @Test
    fun anotherNovelOrLanguageIsRefusedWhileTheReaderHasSomethingHere() {
        val saved = list("old", plain(1..600))
        val words = listOf("faro", "puerto", "juramento", "jardín", "espejo", "corona", "puente")
        val spanish = list("es", numbered(1..700) { n -> "Capítulo $n: El ${n.toString().map { words[it.digitToInt() % 7] }.joinToString(" ")}" })
        val other = list("other", numbered(1..700) { "Chapter $it: ${it * 7919 % 1009} tales of ${title(it + 900)}" })
        for (fetched in listOf(other, spanish)) {
            assertTrue(matchChapters(saved, fetched).all { it == null })
            assertEquals(ChapterRefreshPlan.Keep(ISSUE_CHAPTERS_UNRECOGNISED), planChapterRefresh(saved, fetched) { setOf("/old/3") })
            // With nothing read, begun or downloaded there is nothing to protect.
            assertTrue(planChapterRefresh(saved, fetched) is ChapterRefreshPlan.Apply)
        }
        // >50% of 20+ saved chapters would go, AND >10% of chapters with reader state would be lost -> refused with distinct message.
        val halfUnmatched = plain(1..200) + numbered(201..600) { "Chapter $it: ${it * 7919 % 1009} tales" }
        val readerSet10 = (0..9).map { "/old/$it" }.toSet() // all 10 stayed -> 0 lost -> applied
        assertTrue(planChapterRefresh(saved, list("new", halfUnmatched)) { readerSet10 } is ChapterRefreshPlan.Apply)
        // 1 of 10 reader chapters lost (exactly 10%, not >10%) -> applied; 2 of 10 (>10%) -> refused.
        val loseOneOfTen = (0..8).map { "/old/$it" }.toSet() + "/old/300"
        assertTrue(planChapterRefresh(saved, list("new", halfUnmatched)) { loseOneOfTen } is ChapterRefreshPlan.Apply)
        val loseTwoOfTen = (0..7).map { "/old/$it" }.toSet() + setOf("/old/300", "/old/301")
        assertEquals(
            ChapterRefreshPlan.Keep(ISSUE_CHAPTERS_UNRECOGNISED),
            planChapterRefresh(saved, list("new", halfUnmatched)) { loseTwoOfTen },
        )
        // Shorter list still triggers truncation refusal with ISSUE_CHAPTER_LIST_CHANGED.
        assertEquals(
            ChapterRefreshPlan.Keep(ISSUE_CHAPTER_LIST_CHANGED),
            planChapterRefresh(saved, list("short", plain(1..100))),
        )
        assertTrue(planChapterRefresh(saved.take(19), other) { setOf("/old/3") } is ChapterRefreshPlan.Apply)
    }

    // ---- What is news ----

    private fun news(saved: List<Pair<Float, String>>, fetched: List<Pair<Float, String>>) =
        (planChapterRefresh(list("old", saved), list("new", fetched)) as ChapterRefreshPlan.Apply).found.map { it.chapter.name }

    @Test
    fun onlyChaptersNobodyCouldReadBeforeAreNews() {
        assertEquals(older(3001..3278).map { it.second }, news(plain(1..3000), older(1..3278)))
        assertEquals(emptyList<String>(), news(emptyList(), plain(1..40)))
        assertEquals(listOf("Side story"), news(plain(1..40), older(1..40) + (20.5f to "Side story")))
        // The real chapter that takes the place of a notice.
        assertEquals(listOf("C.41 ${title(41)}"), news(plain(1..40) + (41f to "Notice: no chapter this week"), older(1..41)))
    }

    @Test
    fun aChapterInThePlaceOfOneThatIsGoneStartsUnreadAndIsNoNews() {
        val retitled = older(1..42).map { if (it.first in 10f..12f) it.first to "C.${it.first.toInt()} Wholly unlike ${it.first.toInt() * 37}" else it }
        assertEquals(older(41..42).map { it.second }, news(plain(1..40), retitled))
        val follow = follow(plain(1..40), retitled)
        for (number in 10..12) assertNull(follow["Chapter $number: ${title(number)}"])
    }

    @Test(timeout = 20_000)
    fun aListOfFiveThousandIsMatchedAtOnce() {
        val saved = list("old", older(1..5000))
        val fetched = list("new", plain(1..5200))
        val start = System.nanoTime()
        val plan = planChapterRefresh(saved, fetched) as ChapterRefreshPlan.Apply
        assertEquals(5000, plan.moved.size)
        assertEquals(200, plan.found.size)
        assertTrue(System.nanoTime() - start < 5_000_000_000)
    }
}
