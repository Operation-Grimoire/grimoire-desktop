package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.NovelKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Continue opens the chapter Android's would: the cases of its own test. */
class ContinueChapterTest {
    private class Row(val n: Int, val read: Boolean, val progress: Double, val firstReadAt: Long?, val locked: Boolean)

    private fun chapter(n: Int, read: Boolean = false, progress: Double = 0.0, firstReadAt: Long? = null, locked: Boolean = false) =
        Row(n, read, progress, firstReadAt, locked)

    private fun next(vararg rows: Row, resume: Int?, openedAt: Long = 0): String? = SavedBook(
        key = NovelKey(17L, "/n/1"),
        novel = Novel("/n/1", "Novel", Language.EN),
        chapters = rows.map { Chapter("/c/${it.n}", "Chapter ${it.n}", 0L, it.n.toFloat(), locked = it.locked) },
        resumeChapterUrl = resume?.let { "/c/$it" },
        lastReadAt = openedAt,
        readChapters = rows.filter { it.read }.mapTo(HashSet()) { "/c/${it.n}" },
        firstReadAt = rows.filter { it.firstReadAt != null }.associate { "/c/${it.n}" to it.firstReadAt!! },
        portableProgress = rows.filter { it.progress > 0 }.associate { "/c/${it.n}" to PortableChapterProgress(it.progress, 1, 0) },
    ).continueChapter()?.url

    @Test fun anUnfinishedChapterGoesOnEvenWithAnEarlierOneUnread() = assertEquals("/c/3", next(
        chapter(1), chapter(2, read = true, firstReadAt = 1_000), chapter(3, progress = 0.65), chapter(4), resume = 3, openedAt = 2_000))

    @Test fun aFinishedChapterGivesWayToTheNextUnreadAfterIt() {
        val rows = arrayOf(chapter(1), chapter(2, read = true, progress = 1.0, firstReadAt = 1_000),
            chapter(3, read = true, progress = 1.0, firstReadAt = 2_000), chapter(4))
        assertEquals("/c/4", next(*rows, resume = 3, openedAt = 2_000))
    }

    @Test fun aChapterMarkedReadHalfwayIsFinishedToo() {
        val rows = arrayOf(chapter(1, read = true, progress = 1.0, firstReadAt = 5_000), chapter(2, read = true, progress = 1.0, firstReadAt = 8_000),
            chapter(3, read = true, progress = 0.6, firstReadAt = 10_000), chapter(4))
        assertEquals("/c/4", next(*rows, resume = 3, openedAt = 10_500))
        assertEquals("/c/4", next(*rows, resume = 3, openedAt = 9_000))
    }

    @Test fun oneBeingReadAgainGoesOn() = assertEquals("/c/2", next(
        chapter(1, read = true, progress = 1.0, firstReadAt = 5_000), chapter(2, read = true, progress = 0.45, firstReadAt = 10_000), chapter(3),
        resume = 2, openedAt = 50_000))

    @Test fun withoutAUsablePlaceItIsTheFirstUnreadChapter() {
        val rows = arrayOf(chapter(1, read = true, firstReadAt = 1_000), chapter(2), chapter(3, locked = true))
        for (resume in listOf(3, 999, null)) assertEquals("/c/2", next(*rows, resume = resume, openedAt = 2_000))
    }

    @Test fun aBookReadToItsEndOpensItsLastChapterAndAnEmptyOneNothing() {
        assertEquals("/c/2", next(chapter(1, read = true, firstReadAt = 1), chapter(2, read = true, progress = 1.0, firstReadAt = 2), resume = 2, openedAt = 2))
        assertNull(next(resume = 1, openedAt = 1_000))
    }
}
