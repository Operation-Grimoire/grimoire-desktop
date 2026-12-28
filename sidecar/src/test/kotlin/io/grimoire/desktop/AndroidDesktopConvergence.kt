package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.sync.EARLIEST_FIRST_READ
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncReport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

/**
 * A desktop install and an Android install on one account, converging. The desktop install is the
 * app's own: its library on disk, [DesktopLibraryMirror], the SQL store and the engine. The Android
 * install has the Android app's tables and Android's own mirror ([AndroidLibraryMirror]) on the same
 * store and engine. Each scenario is written the way each app writes its rows, and checks that both
 * show the same synced library: the novels in it, their category, rating and the title and author the
 * user gave them, the categories, and each chapter's read flag and first read. Chapter labels and where
 * to resume a novel go one way on both apps: each keeps what the other sent in its sync records, which
 * [syncLabels] compares.
 *
 * [AndroidDesktopSyncTest] runs the scenarios through an in-memory service, and
 * [AndroidDesktopSyncServiceTest] through the service's local build.
 */
abstract class AndroidDesktopConvergence {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private var seed = 0L

    /** How the desktop app reaches the service. */
    internal abstract fun desktopClient(library: LocalLibrary, random: Random): SyncClient

    /** How the Android app reaches the service. */
    internal abstract fun androidRemote(): SyncRemote

    @After fun closeInstalls() {
        opened.asReversed().forEach { it.close() }
    }

    internal inner class Desktop : LibraryRows(LocalLibrary(temp.newFolder().toPath()).also { opened += it }) {
        private val client = desktopClient(library, Random(++seed)).also { opened += it }

        /** A sync in which the service took every edit. */
        fun synced(): SyncReport = runBlocking { client.sync() }.also { assertEquals(0, it.rejected) }

        fun categoryRow(name: String): Long = checkNotNull(long("SELECT id FROM categories WHERE name = ?", name)) { "No category $name" }

        fun assertQuiet() {
            assertEquals(emptyList<String>(), notes())
            assertEquals(0L, long("SELECT COUNT(*) FROM sync_outbox"))
        }

        /** The synced part of the library, in the form [AndroidInstall.view] gives. */
        fun view(): List<String> {
            val categories = library.categories().associateBy { it.id }
            val books = library.allBooks().filter { it.favorite && it.key.sourceId != ANDROID_LOCAL_SOURCE_ID }.sortedBy { it.key.url }
            return books.map {
                val category = it.categoryId?.let(categories::get)?.let { c -> "${c.name}@${c.sortOrder}" }
                "novel ${it.key.url}|$category|${it.userRating}|${it.overrides.title}|${it.overrides.author}|${it.novel.title}"
            } + categories.values.map { "category ${it.name}|${it.sortOrder}|${if (it.isHidden) 1 else 0}" }.sorted() +
                books.flatMap { book ->
                    book.chapters.map { chapter ->
                        val state = library.readReadingState(ChapterKey(book.key, chapter.url))
                        "chapter ${book.key.url}${chapter.url}|${if (state?.status == ReadStatus.READ) 1 else 0}|${state?.firstReadAt}"
                    }
                }.sorted()
        }

        /** What the app does when a sync has written to the library ([ReaderModel.publishSyncedLibrary]). */
        fun published() = library.foldBooks(library.respelledBooks())

        /** Its source gives a book its chapter list, as opening it or a library update does. */
        fun fetch(n: Int, chapters: IntRange) {
            for (c in chapters) chapter(n, c)
        }
    }

    internal fun android(): AndroidInstall = AndroidInstall(androidRemote(), Random(++seed), Random(++seed)).also { opened += it }

    private val installed = HashSet<AndroidInstall>()

    /** A sync in which the service took every edit. Sync is turned on by the first, as on the desktop. */
    internal fun AndroidInstall.synced(): SyncReport {
        if (installed.add(this)) install()
        return runBlocking { engine.sync() }.also { assertEquals(0, it.rejected) }
    }

    /** The synced part of the library: the default category is the device's own, and a local book is never synced. */
    internal fun AndroidInstall.view(): List<String> = database.sql.query(
        "SELECT n.url, c.name, c.`order`, n.userRating, n.overrideTitle, n.overrideAuthor, n.title FROM novels n " +
            "LEFT JOIN categories c ON c.id = n.categoryId AND c.isDefault = 0 " +
            "WHERE n.favorite = 1 AND n.sourceId != $ANDROID_LOCAL_SOURCE_ID ORDER BY n.url",
    ) {
        val category = it.text(1)?.let { name -> "$name@${it.long(2)}" }
        "novel ${it.text(0)}|$category|${it.long(3)}|${it.text(4)}|${it.text(5)}|${it.text(6)}"
    } + database.sql.query("SELECT name, `order`, isHidden FROM categories WHERE isDefault = 0") {
        "category ${it.text(0)}|${it.long(1)}|${it.long(2)}"
    }.sorted() + database.sql.query(
        "SELECT n.url, c.url, c.read, c.firstReadAt FROM chapters c JOIN novels n ON n.id = c.novelId " +
            "WHERE n.favorite = 1 AND n.sourceId != $ANDROID_LOCAL_SOURCE_ID",
    ) { "chapter ${it.text(0)}${it.text(1)}|${it.long(2)}|${it.long(3)}" }.sorted()

    internal fun AndroidInstall.assertQuietAfterSync() {
        assertEquals(SyncReport(completedPull = true), synced())
        assertQuiet()
    }

    internal fun novel(n: Int, favorite: Boolean = true, sourceId: Long = SOURCE) = AndroidNovel(
        sourceId = sourceId, url = "/n/$n", title = "Novel $n", author = "Author $n", thumbnailUrl = "https://covers.test/$n",
        favorite = favorite,
    )

    internal fun chapter(novel: Long, c: Int, read: Boolean = false, firstReadAt: Long? = null) =
        AndroidChapter(novelId = novel, url = "/c/$c", name = "Chapter $c", read = read, firstReadAt = firstReadAt)

    /**
     * Both show [expected]; each then has nothing left to send, and its next sync brings nothing.
     * [desktopText] reads the desktop's view as the service has it, where a row holds more than it takes.
     */
    internal fun assertConverged(
        desktop: Desktop, android: AndroidInstall, expected: List<String>, desktopText: (String) -> String = { it },
    ) {
        assertEquals(expected, desktop.view().map(desktopText))
        assertEquals(expected, android.view())
        assertEquals(SyncReport(completedPull = true), desktop.synced())
        desktop.assertQuiet()
        android.assertQuietAfterSync()
    }

    private val hourAgo = System.currentTimeMillis() - 3_600_000

    // ---- Added from Browse on both ----

    /**
     * A source whose listing gives `/n/1` and whose details give `https://site.test/n/1`, as NovelBuddy's do.
     * Android keys the novel by the listing. So does this desktop: added on both, it is one novel.
     */
    @Test fun aNovelAddedFromBrowseOnBothIsOneNovel() {
        val android = android()
        val desktop = Desktop()
        val listed = android.save(novel(1))
        for (c in 1..2) android.save(chapter(listed, c, read = c == 1, firstReadAt = if (c == 1) hourAgo else null))
        // What the desktop stores for the listing, keyed as Android keys it.
        desktop.library.remember(desktop.key(1), Novel("/n/1", "Novel 1", Language.EN, author = "Author 1",
            thumbnailUrl = "https://covers.test/1"), listOf(1, 2).map { Chapter("/c/$it", "Chapter $it", 0L, it.toFloat()) })
        desktop.library.favorite(desktop.key(1), true)
        desktop.setRead(1, 2, read = true, firstReadAt = hourAgo + 60_000)
        assertEquals(SyncIds.novelId(SOURCE, "/n/1"), SyncIds.novelId(desktop.key(1).sourceId, desktop.key(1).url))

        android.synced()
        desktop.synced()
        android.synced()
        assertConverged(desktop, android, listOf(
            "novel /n/1|null|null|null|null|Novel 1",
            "chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|1|${hourAgo + 60_000}",
        ))
    }

    /**
     * The same novel, added on Android from Browse and on an older desktop, which keyed it by the URL the
     * source's details gave: two sync ids, so two novels on both apps. The desktop folds its copy into the
     * listing's once sync brings that one: one novel again on both, with what each had read.
     */
    @Test fun anOlderDesktopCopyFoldsIntoTheOneAndroidAddedFromBrowse() {
        val android = android()
        val desktop = Desktop()
        val listed = android.save(novel(1))
        for (c in 1..3) android.save(chapter(listed, c, read = c == 1, firstReadAt = if (c == 1) hourAgo else null))
        val shelf = desktop.category("Shelf", order = 3)
        val inFull = desktop.saveRaw("https://site.test/n/1", "Novel 1", "Author 1", "https://covers.test/1",
            category = shelf, rating = 7, chapters = listOf("/c/1", "/c/2", "/c/3"))
        desktop.markRead(inFull, "/c/3", hourAgo + 60_000)
        assertTrue(SyncIds.novelId(SOURCE, "/n/1") != SyncIds.novelId(inFull.sourceId, inFull.url))

        android.synced()
        desktop.synced()
        android.synced()
        // Before the fold: two novels on both.
        assertEquals(listOf("/n/1", "https://site.test/n/1"),
            android.database.sql.query("SELECT url FROM novels WHERE favorite = 1 ORDER BY url") { it.text(0) })

        desktop.published()
        desktop.synced()
        android.synced()
        desktop.synced()
        assertNull(desktop.library.book(inFull))
        assertConverged(desktop, android, listOf(
            "novel /n/1|Shelf@3|7|null|null|Novel 1",
            "category Shelf|3|0",
            "chapter /n/1/c/1|1|$hourAgo", "chapter /n/1/c/2|0|null", "chapter /n/1/c/3|1|${hourAgo + 60_000}",
        ))
        // The older copy left the library on Android too; nothing folds again.
        assertEquals(0L, android.long("SELECT favorite FROM novels WHERE url = 'https://site.test/n/1'"))
        assertTrue(desktop.library.respelledBooks().isEmpty())
    }

    // ---- First sync ----

    @Test fun theFirstSyncMergesBothLibrariesAndEachDefaultCategoryStaysOnItsDevice() {
        val android = android()
        val desktop = Desktop()
        // Android: a novel in its default category, and two of its own categories, one of them hidden.
        val fantasy = android.category("Fantasy", order = 1)
        val later = android.category("Later", order = 2, hidden = true)
        android.save(novel(1).copy(categoryId = android.defaultCategory, userRating = 7))
        val two = android.save(novel(2).copy(categoryId = fantasy))
        android.save(chapter(two, 1, read = true, firstReadAt = hourAgo))
        for (c in 2..3) android.save(chapter(two, c))
        android.save(novel(3).copy(categoryId = later))
        android.save(novel(6, favorite = false).copy(userRating = 2))
        // Desktop: a category with the same name, its own default category and a hidden shelf, and novel 2 as well.
        val desktopFantasy = desktop.category("Fantasy", order = 4)
        val inbox = desktop.category("Inbox", order = 0, isDefault = true)
        val vault = desktop.category("Vault", order = 5, hidden = true)
        desktop.save(Book(2, rating = 5, chapters = listOf(1, 2, 3)))
        desktop.setRead(2, 3, read = true, firstReadAt = hourAgo + 60_000)
        desktop.save(Book(4, category = desktopFantasy))
        desktop.save(Book(5, category = inbox))
        desktop.save(Book(7, category = vault))

        android.synced()
        desktop.synced()
        android.synced()
        assertConverged(
            desktop, android,
            listOf(
                "novel /n/1|null|7|null|null|Novel 1", "novel /n/2|Fantasy@1|5|null|null|Novel 2",
                "novel /n/3|Later@2|null|null|null|Novel 3", "novel /n/4|Fantasy@4|null|null|null|Novel 4",
                "novel /n/5|Inbox@0|null|null|null|Novel 5", "novel /n/7|Vault@5|null|null|null|Novel 7",
                // Two categories of one name stay two: a category is known by its sync id, never by its name.
                "category Fantasy|1|0", "category Fantasy|4|0", "category Inbox|0|0", "category Later|2|1", "category Vault|5|1",
                "chapter /n/2/c/1|1|$hourAgo", "chapter /n/2/c/2|0|null", "chapter /n/2/c/3|1|${hourAgo + 60_000}",
            ),
        )
        // Android's default category is its own: it has no sync id, and the desktop never sees it.
        assertEquals(listOf("Default"), android.database.sql.query("SELECT name FROM categories WHERE isDefault = 1") { it.text(0) })
        assertNull(android.text("SELECT id FROM sync_category_rows WHERE localId = ?", android.defaultCategory))
        assertTrue(desktop.library.categories().none { it.name == "Default" })
        // Where new books go on the desktop is the desktop's own: Android has the category, not the flag.
        assertEquals(listOf("Inbox"), desktop.library.categories().filter { it.isDefault }.map { it.name })
        assertEquals(0L, android.long("SELECT isDefault FROM categories WHERE name = 'Inbox'"))
        // A novel outside the library stays where it is.
        assertNull(desktop.library.book(desktop.key(6)))

        // A novel the desktop puts in a category goes there on Android; back in Android's default it is in none.
        desktop.library.updateBooksCategory(listOf(desktop.key(1)), desktopFantasy)
        desktop.synced()
        android.synced()
        assertEquals("novel /n/1|Fantasy@4|7|null|null|Novel 1", android.view().first())
        android.exec("UPDATE novels SET categoryId = ? WHERE url = '/n/1'", android.defaultCategory)
        android.synced()
        desktop.synced()
        assertEquals("novel /n/1|null|7|null|null|Novel 1", desktop.view().first())
        assertEquals(android.view(), desktop.view())
    }

    // ---- Novels ----

    @Test fun membershipRatingsAndTheUsersTitleAndAuthorFollowEachOther() {
        val android = android()
        val desktop = Desktop()
        // Two `Char`s each, and more of them than the service takes in a title.
        val long = "𝔊".repeat(600)
        val cut = "𝔊".repeat(500)
        android.save(novel(1))
        android.save(novel(2))
        android.synced()
        desktop.synced()

        // The desktop rates one and gives the other a title longer than the service takes.
        desktop.exec("UPDATE books SET user_rating = 9 WHERE novel_url = '/n/1'")
        desktop.exec("UPDATE books SET override_title = ? WHERE novel_url = '/n/2'", long)
        desktop.synced()
        android.synced()
        assertEquals(listOf("novel /n/1|null|9|null|null|Novel 1", "novel /n/2|null|null|$cut|null|Novel 2"), android.view())

        // Android clears the rating and gives the second an author: the desktop keeps the whole of its own title.
        android.exec("UPDATE novels SET userRating = NULL WHERE url = '/n/1'")
        android.exec("UPDATE novels SET overrideAuthor = 'Me' WHERE url = '/n/2'")
        android.synced()
        desktop.synced()
        assertEquals(long, desktop.library.book(desktop.key(2))?.overrides?.title)
        assertEquals(listOf("novel /n/1|null|null|null|null|Novel 1", "novel /n/2|null|null|$cut|Me|Novel 2"), android.view())
        assertEquals(android.view(), desktop.view().map { it.replace(long, cut) })

        // The other way round. Android's mirror writes both texts when one of them changes, so its row
        // takes the start of its own long title: Android's `LibraryMirror.show` compares and writes the
        // two together, where the desktop writes each by itself.
        android.exec("UPDATE novels SET overrideTitle = ? WHERE url = '/n/1'", long)
        android.synced()
        desktop.synced()
        desktop.exec("UPDATE books SET override_author = 'You' WHERE novel_url = '/n/1'")
        desktop.synced()
        android.synced()
        assertEquals(cut, android.text("SELECT overrideTitle FROM novels WHERE url = '/n/1'"))
        assertEquals(cut, desktop.library.book(desktop.key(1))?.overrides?.title)

        // The desktop takes a novel out of the library, and Android keeps its row out of the library too.
        desktop.library.favorite(desktop.key(2), false)
        desktop.synced()
        android.synced()
        assertEquals(0L, android.long("SELECT favorite FROM novels WHERE url = '/n/2'"))
        // Android puts it back, with what it had.
        android.exec("UPDATE novels SET favorite = 1 WHERE url = '/n/2'")
        android.synced()
        desktop.synced()
        assertEquals(true, desktop.library.book(desktop.key(2))?.favorite)

        // Offline on both: Android takes the first out, and the desktop rates it after that.
        android.exec("UPDATE novels SET favorite = 0 WHERE url = '/n/1'")
        Thread.sleep(20)
        desktop.exec("UPDATE books SET user_rating = 4 WHERE novel_url = '/n/1'")
        android.synced()
        desktop.synced()
        android.synced()
        // The removal stands, and the desktop row still holds the whole of its title.
        assertConverged(desktop, android, listOf("novel /n/2|null|null|$cut|Me|Novel 2")) { it.replace(long, cut) }
    }

    // ---- Categories ----

    @Test fun categoriesAreRenamedReorderedHiddenAndADeleteBeatsARename() {
        val android = android()
        val desktop = Desktop()
        desktop.library.createCategory("Fantasy")
        desktop.library.createCategory("Later")
        desktop.library.createCategory("Sci-fi")
        desktop.library.createCategory("Inbox")
        desktop.library.setDefaultCategory(desktop.categoryRow("Inbox"))
        desktop.save(Book(1, category = desktop.categoryRow("Fantasy")))
        desktop.save(Book(2, category = desktop.categoryRow("Later")))
        desktop.save(Book(3, category = desktop.categoryRow("Sci-fi")))
        desktop.synced()
        android.synced()
        assertEquals(
            listOf("category Fantasy|0|0", "category Inbox|3|0", "category Later|1|0", "category Sci-fi|2|0"),
            android.view().filter { it.startsWith("category") },
        )

        // Android renames one; the desktop moves another to the top and hides a third.
        android.exec("UPDATE categories SET name = 'Fiction' WHERE id = ?", android.categoryRow("Fantasy"))
        desktop.library.reorderCategories(listOf("Sci-fi", "Fantasy", "Later", "Inbox").map(desktop::categoryRow))
        desktop.library.setCategoryHidden(desktop.categoryRow("Later"), true)
        // Android hides the desktop's default category. A hidden shelf is never where the desktop puts new
        // books, so the desktop has no default category after that, as when its user hides it there.
        android.exec("UPDATE categories SET isHidden = 1 WHERE id = ?", android.categoryRow("Inbox"))
        android.synced()
        desktop.synced()
        android.synced()
        assertEquals(emptyList<String>(), desktop.library.categories().filter { it.isDefault }.map { it.name })
        assertConverged(
            desktop, android,
            listOf(
                "novel /n/1|Fiction@1|null|null|null|Novel 1", "novel /n/2|Later@2|null|null|null|Novel 2",
                "novel /n/3|Sci-fi@0|null|null|null|Novel 3",
                "category Fiction|1|0", "category Inbox|3|1", "category Later|2|1", "category Sci-fi|0|0",
            ),
        )

        // The desktop renames one and syncs; Android, which has not heard, deletes it. The delete stands.
        desktop.library.renameCategory(desktop.categoryRow("Later"), "Someday")
        desktop.synced()
        val later = android.categoryRow("Later")
        android.exec("UPDATE novels SET categoryId = NULL WHERE categoryId = ?", later)
        android.exec("DELETE FROM categories WHERE id = ?", later)
        android.synced()
        desktop.synced()
        // Android deletes another and syncs; the desktop, which has not heard, renames it. The delete stands again.
        val sciFi = android.categoryRow("Sci-fi")
        android.exec("UPDATE novels SET categoryId = NULL WHERE categoryId = ?", sciFi)
        android.exec("DELETE FROM categories WHERE id = ?", sciFi)
        android.synced()
        desktop.library.renameCategory(desktop.categoryRow("Sci-fi"), "Space")
        desktop.synced()
        android.synced()
        assertConverged(
            desktop, android,
            listOf(
                "novel /n/1|Fiction@1|null|null|null|Novel 1", "novel /n/2|null|null|null|null|Novel 2",
                "novel /n/3|null|null|null|null|Novel 3", "category Fiction|1|0", "category Inbox|3|1",
            ),
        )
    }

    // ---- Chapters ----

    @Test fun readStateAndTheEarliestFirstReadReachChaptersTheDesktopFetchesLater() {
        val android = android()
        val desktop = Desktop()
        val one = android.save(novel(1))
        android.save(chapter(one, 1, read = true, firstReadAt = hourAgo + 100_000))
        android.save(chapter(one, 2, read = true, firstReadAt = hourAgo + 200_000))
        android.save(chapter(one, 3))
        android.synced()
        desktop.synced()
        // The novel came from Android with no chapter list: there is nothing to write the read state on yet.
        assertEquals(listOf("novel /n/1|null|null|null|null|Novel 1"), desktop.view())
        assertEquals(0L, desktop.long("SELECT COUNT(*) FROM reading_states"))

        // Its source gives the desktop four chapters, one more than Android has; the next sync writes what Android read.
        desktop.fetch(1, 1..4)
        desktop.synced()
        assertEquals(
            listOf(
                "chapter /n/1/c/1|1|${hourAgo + 100_000}", "chapter /n/1/c/2|1|${hourAgo + 200_000}",
                "chapter /n/1/c/3|0|null", "chapter /n/1/c/4|0|null",
            ),
            desktop.view().filter { it.startsWith("chapter") },
        )

        // Offline on both. The earliest first read is kept, wherever it was.
        desktop.setRead(1, 3, read = true, firstReadAt = hourAgo + 50_000)
        desktop.setRead(1, 1, firstReadAt = hourAgo + 20_000)
        android.exec("UPDATE chapters SET read = 1, firstReadAt = ? WHERE novelId = ? AND url = '/c/3'", hourAgo + 300_000, one)
        android.exec("UPDATE chapters SET read = 0 WHERE novelId = ? AND url = '/c/2'", one)
        // A first read from before the app existed is not one the service takes: the read flag goes alone.
        android.save(chapter(one, 4, read = true, firstReadAt = EARLIEST_FIRST_READ - 1))
        android.synced()
        desktop.synced()
        android.synced()
        assertEquals(
            listOf(
                "novel /n/1|null|null|null|null|Novel 1",
                "chapter /n/1/c/1|1|${hourAgo + 20_000}", "chapter /n/1/c/2|0|${hourAgo + 200_000}",
                "chapter /n/1/c/3|1|${hourAgo + 50_000}", "chapter /n/1/c/4|1|null",
            ),
            desktop.view(),
        )
        // Android's own row takes the service's record too: the first read it would not take is gone there as well.
        assertConverged(desktop, android, desktop.view())
    }

    // ---- Imported books and source ids ----

    @Test fun importedBooksStayOnTheirDevice() {
        val android = android()
        val desktop = Desktop()
        val local = android.save(novel(8, sourceId = ANDROID_LOCAL_SOURCE_ID).copy(url = "epub:android", userRating = 3))
        android.save(chapter(local, 1, read = true, firstReadAt = hourAgo))
        desktop.saveRaw("/n/1", "Novel 1", null, null)
        desktop.save(Book(9, sourceId = ANDROID_LOCAL_SOURCE_ID, rating = 2, chapters = listOf(1)))
        desktop.setRead(9, 1, read = true, firstReadAt = hourAgo, sourceId = ANDROID_LOCAL_SOURCE_ID)
        // Each changes its imported book after the first sync, too.
        android.synced()
        desktop.synced()
        android.exec("UPDATE novels SET userRating = 4 WHERE id = ?", local)
        desktop.exec("UPDATE books SET user_rating = 5 WHERE source_id = ?", ANDROID_LOCAL_SOURCE_ID)
        android.synced()
        desktop.synced()
        android.synced()
        assertConverged(desktop, android, listOf("novel /n/1|null|null|null|null|Novel 1"))
        assertEquals(listOf("epub:android"), android.database.sql.query("SELECT url FROM novels WHERE sourceId = 0") { it.text(0) })
        assertEquals(listOf("/n/9"), desktop.library.allBooks().filter { it.key.sourceId == ANDROID_LOCAL_SOURCE_ID }.map { it.key.url })
        assertEquals(4L, android.long("SELECT userRating FROM novels WHERE id = ?", local))
        assertEquals(5, desktop.library.book(NovelKey(ANDROID_LOCAL_SOURCE_ID, "/n/9"))?.userRating)
    }

    @Test fun aNovelFromARealExtensionHasOneKeyOnBoth() {
        val android = android()
        val desktop = Desktop()
        val royalRoad = sourceIdFor("io.grimoire.extension.en.royalroad")
        val webnovel = sourceIdFor("io.grimoire.extension.en.webnovel")
        val one = android.save(novel(1, sourceId = royalRoad))
        android.save(chapter(one, 1, read = true, firstReadAt = hourAgo))
        desktop.save(Book(2, sourceId = webnovel, rating = 6, chapters = listOf(1)))
        desktop.setRead(2, 1, read = true, firstReadAt = hourAgo, sourceId = webnovel)
        android.synced()
        desktop.synced()
        android.synced()
        // The same novel, under the key each app gives a novel of that extension.
        assertEquals("Novel 1", desktop.library.book(NovelKey(royalRoad, "/n/1"))?.novel?.title)
        assertEquals(6L, android.long("SELECT userRating FROM novels WHERE sourceId = ? AND url = '/n/2'", webnovel))
        android.save(chapter(android.novelRow("/n/2", webnovel), 1))
        desktop.chapter(1, 1, sourceId = royalRoad)
        android.synced()
        desktop.synced()
        assertConverged(
            desktop, android,
            listOf(
                "novel /n/1|null|null|null|null|Novel 1", "novel /n/2|null|6|null|null|Novel 2",
                "chapter /n/1/c/1|1|$hourAgo", "chapter /n/2/c/1|1|$hourAgo",
            ),
        )
    }

    // ---- Chapter labels and where to resume ----

    /** The labels and resumes a device's sync records hold, the same on every device that pulled them all. */
    private fun labelRows(query: (String) -> List<String>) =
        query(
            "SELECT 'chapter ' || chapterUrl || '|' || IFNULL(chapterTitle, '-') || '|' || IFNULL(chapterNumber, '-') " +
                "FROM sync_chapter_states",
        ).sorted() + query(
            "SELECT 'resume ' || r.id || '|' || IFNULL(c.chapterUrl, r.chapterId) || '|' || IFNULL(r.chapterTitle, '-') || '|' || " +
                "IFNULL(r.chapterNumber, '-') FROM sync_resumes r LEFT JOIN sync_chapter_states c ON c.id = r.chapterId",
        ).sorted()

    internal fun Desktop.syncLabels(): List<String> =
        labelRows { sql -> library.extensionRead { db -> db.query(sql) { it.getString(1) } } }

    internal fun AndroidInstall.syncLabels(): List<String> = labelRows { sql -> database.sql.query(sql) { it.text(0)!! } }

    /** A desktop book in the library whose source names its chapters [names], numbered [numbers]. */
    private fun Desktop.book(n: Int, names: List<String>, numbers: List<Float>) =
        library.extensionWrite { db ->
            db.putBook(SavedBook(
                key = key(n), novel = Novel("/n/$n", "Novel $n", Language.EN, initialized = true),
                chapters = names.indices.map { Chapter("/c/${it + 1}", names[it], 0L, numbers[it]) },
                favorite = true, addedAt = 1,
            ))
        }

    /** The desktop reader opens a chapter with history recording on: the history takes it. */
    private fun Desktop.open(n: Int, url: String, at: Long) =
        library.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key(n), url), "Novel $n", url), at)

    /**
     * Each app sends the labels its source gives, as the service takes them: a title trimmed and cut to
     * 500 characters, a number from 0 to 1e9, and nothing for a blank title or a number out of range,
     * such as the -1 of a chapter with none. One value the service refuses would cost the whole push.
     * Where to resume goes too: the chapter each opened last, from the history, which incognito leaves empty.
     */
    @Test fun chapterLabelsAndWhereToResumeReachTheOtherAppAsTheServiceTakesThem() {
        val android = android()
        val desktop = Desktop()
        val one = android.save(novel(1))
        android.save(chapter(one, 1, read = true, firstReadAt = hourAgo).copy(chapterNumber = 1f))
        android.save(chapter(one, 2, read = true, firstReadAt = hourAgo).copy(name = "   ", chapterNumber = -1f))
        android.save(chapter(one, 3, read = true, firstReadAt = hourAgo).copy(name = "a".repeat(600), chapterNumber = 2e9f))
        desktop.book(2, listOf("  Spaced  ", "b".repeat(501), "", "Last"), listOf(0f, 1e9f, -1f, 1.5e9f))
        desktop.open(2, "/c/2", hourAgo)
        for (c in 1..4) desktop.markRead(desktop.key(2), "/c/$c", hourAgo)
        android.synced()
        android.open(one, "/c/3", hourAgo)
        desktop.synced()
        android.synced()
        // What waited for the first full pull: the desktop's resume.
        desktop.synced()
        android.synced()

        val chapter = { n: Int, c: Int -> SyncIds.chapterId(SyncIds.novelId(SOURCE, "/n/$n"), "/c/$c") }
        val expected = listOf(
            "chapter /c/1|Chapter 1|1.0", "chapter /c/1|Spaced|0.0", "chapter /c/2|-|-", "chapter /c/2|${"b".repeat(500)}|1000000000.0",
            "chapter /c/3|-|-", "chapter /c/3|${"a".repeat(500)}|-", "chapter /c/4|Last|-",
        ).sorted() + listOf(
            "resume ${SyncIds.novelId(SOURCE, "/n/1")}|/c/3|${"a".repeat(500)}|-",
            "resume ${SyncIds.novelId(SOURCE, "/n/2")}|/c/2|${"b".repeat(500)}|1000000000.0",
        ).sorted()
        assertEquals(expected, desktop.syncLabels())
        assertEquals(expected, android.syncLabels())
        assertTrue(chapter(1, 1) != chapter(2, 1))

        // Each source renames a chapter read on it, and each reader opens another: the newest label wins everywhere.
        android.exec("UPDATE chapters SET name = 'Chapter One' WHERE novelId = ? AND url = '/c/1'", one)
        android.open(one, "/c/1", hourAgo + 1)
        desktop.library.extensionWrite { db ->
            val book = db.query("SELECT $BOOK_COLUMNS FROM books WHERE novel_url = '/n/2'") { readBookRow(it, emptyList()) }.single()
            db.putBook(book.copy(chapters = book.chapters.map { if (it.url == "/c/1") it.copy(name = "Prologue", chapterNumber = 0.5f) else it }))
        }
        desktop.open(2, "/c/1", hourAgo + 1)
        android.synced()
        desktop.synced()
        android.synced()
        val renamed = expected.map {
            when (it) {
                "chapter /c/1|Chapter 1|1.0" -> "chapter /c/1|Chapter One|1.0"
                "chapter /c/1|Spaced|0.0" -> "chapter /c/1|Prologue|0.5"
                "resume ${SyncIds.novelId(SOURCE, "/n/1")}|/c/3|${"a".repeat(500)}|-" -> "resume ${SyncIds.novelId(SOURCE, "/n/1")}|/c/1|Chapter One|1.0"
                "resume ${SyncIds.novelId(SOURCE, "/n/2")}|/c/2|${"b".repeat(500)}|1000000000.0" -> "resume ${SyncIds.novelId(SOURCE, "/n/2")}|/c/1|Prologue|0.5"
                else -> it
            }
        }.let { it.filter { row -> row.startsWith("chapter") }.sorted() + it.filter { row -> row.startsWith("resume") }.sorted() }
        assertEquals(renamed, desktop.syncLabels())
        assertEquals(renamed, android.syncLabels())
        assertEquals(SyncReport(completedPull = true), desktop.synced())
        desktop.assertQuiet()
        android.assertQuietAfterSync()
    }

    internal companion object {
        const val SOURCE = LibraryRows.SOURCE

        /** A desktop install that reaches [remote] with the app's own engine set-up, as [DesktopSyncClient] does. */
        internal fun engineClient(library: LocalLibrary, remote: SyncRemote, random: Random): SyncClient = object : SyncClient {
            private val database = DesktopSyncDatabase(library)
            private val mirror = DesktopLibraryMirror(random)
            private val engine = SyncEngine("owner", syncDevice("1.0"), SqlSyncStore(database, mirror), remote, random = random)
            private var prepared = false

            override suspend fun sync(): SyncReport {
                if (!prepared) {
                    engine.retryRejected()
                    database.transaction { mirror.install(it) }
                    prepared = true
                }
                return engine.sync()
            }

            override fun close() = Unit
        }
    }
}
