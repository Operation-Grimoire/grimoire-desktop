package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter

/**
 * Which stored chapter each chapter of [fetched] is, index for index, or null for a new one. The rules are
 * Android's (`ChapterMerge.kt`), so that both apps keep the same chapters when a source changes its list:
 *
 * 1. The same URL.
 * 2. The same name, trimmed. Only chapters the first pass left over take part, and the name must be the only
 *    one of its kind among the stored ones left over and in the whole of [fetched]. A blank name matches nothing.
 * 3. What is certain of the rest by the words of the title and the number ([matchByNumber]).
 *
 * A source that rewrites its URLs, its titles or both therefore keeps its chapters, and two chapters that
 * could be confused never swap state. A stored chapter is matched at most once.
 */
internal fun matchChapters(existing: List<Chapter>, fetched: List<Chapter>): List<Chapter?> {
    // Index of the stored chapter each fetched one is, or -1.
    val matched = IntArray(fetched.size) { -1 }
    val claimed = BooleanArray(existing.size)
    val byUrl = HashMap<String, Int>(existing.size * 2)
    existing.forEachIndexed { index, chapter -> byUrl.putIfAbsent(chapter.url, index) }
    fetched.forEachIndexed { at, chapter ->
        byUrl[chapter.url]?.takeUnless { claimed[it] }?.let {
            matched[at] = it
            claimed[it] = true
        }
    }

    val byName = existing.indices.filter { !claimed[it] && existing[it].name.isNotBlank() }.groupBy { existing[it].name.trim() }
        .filterValues { it.size == 1 }
    if (byName.isNotEmpty()) {
        val names = fetched.groupingBy { it.name.trim() }.eachCount()
        fetched.forEachIndexed { at, chapter ->
            val name = chapter.name.trim()
            if (matched[at] < 0 && names[name] == 1) byName[name]?.let { matched[at] = it.single() }
        }
    }
    matchByNumber(
        existing.map { NumberedChapter(it.name, it.chapterNumber) },
        fetched.map { NumberedChapter(it.name, it.chapterNumber) },
        matched,
    )
    return matched.map { existing.getOrNull(it) }
}

/** The new URL of each stored chapter that [matchChapters] found under another one, by its old URL. */
internal fun movedChapters(fetched: List<Chapter>, priors: List<Chapter?>): Map<String, String> {
    val moved = LinkedHashMap<String, String>()
    fetched.forEachIndexed { at, chapter -> priors[at]?.takeIf { it.url != chapter.url }?.let { moved[it.url] = chapter.url } }
    return moved
}

/**
 * The [fetched] chapters to tell the reader about: those nobody could read here before. That is a chapter that
 * was locked and no longer is, and one no stored chapter became, unless it took the place of a stored chapter
 * that is gone. Such a chapter was here under another URL and title, too different to be sure it is the same
 * one, so it starts unread, but it is not news.
 *
 * Both lists are read in reading order. Between two chapters that stayed, as many unmatched chapters as are
 * gone took their places, the earliest first. One lone chapter gone from the end takes none: that was a notice
 * or a teaser, and the real chapter is news. The rules are Android's, as in [matchChapters].
 */
internal fun newChapters(existing: List<Chapter>, fetched: List<Chapter>, priors: List<Chapter?>): List<FoundChapter> {
    // The first list of a novel is not news.
    if (existing.isEmpty()) return emptyList()
    val stayed = priors.mapNotNullTo(HashSet()) { it?.url }
    // How many are gone right after each chapter that stayed, by its URL.
    val gone = HashMap<String?, Int>()
    var after: String? = null
    for (chapter in existing.sortedBy { it.chapterNumber }) {
        if (chapter.url in stayed) after = chapter.url else gone.merge(after, 1, Int::plus)
    }
    if (gone[after] == 1) gone.remove(after)

    val new = arrayOfNulls<FoundChapter>(fetched.size)
    after = null
    for (at in fetched.indices.sortedBy { fetched[it].chapterNumber }) {
        val chapter = fetched[at]
        val prior = priors[at]
        if (prior != null) {
            after = prior.url
            if (prior.locked && !chapter.locked) new[at] = FoundChapter(chapter, unlocked = true)
            continue
        }
        val places = gone[after] ?: 0
        if (places > 0) gone[after] = places - 1 else new[at] = FoundChapter(chapter, unlocked = false)
    }
    return new.filterNotNull()
}
