package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.reading.ChapterLoader
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** When scheduled library updates run. The models here use virtual time that starts at [NOW]. */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryUpdateScheduleTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val zone = ZoneId.of("America/New_York")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private fun settings(hours: Int, preferred: String? = "03:00", scheduledAt: Long = 0L) = LibraryUpdateSettings(
        autoUpdate = true, intervalHours = hours, scheduledAt = scheduledAt,
        preferredMinutes = preferred?.let { it.take(2).toInt() * 60 + it.takeLast(2).toInt() },
    )
    private fun assertNext(expected: String, settings: LibraryUpdateSettings, lastRun: String) =
        assertEquals(LocalDateTime.parse(expected), java.time.Instant
            .ofEpochMilli(nextLibraryUpdateAt(settings, at(lastRun), zone)!!).atZone(zone).toLocalDateTime())

    @Test
    fun withoutAPreferredTimeTheIntervalCountsFromTheLastRun() {
        assertNull(nextLibraryUpdateAt(LibraryUpdateSettings(autoUpdate = false), 5L, zone))
        assertEquals(0L, nextLibraryUpdateAt(settings(12, null), 0L, zone))
        assertNext("2026-06-10T22:30", settings(12, null), lastRun = "2026-06-10T10:30")
    }

    @Test
    fun dailyAndLongerSchedulesLandOnThePreferredTime() {
        assertNext("2026-06-11T03:00", settings(24), lastRun = "2026-06-10T03:04")
        // A late run, such as one at launch, does not move the time of day.
        assertNext("2026-06-11T03:00", settings(24), lastRun = "2026-06-10T21:15")
        assertNext("2026-06-10T03:00", settings(24), lastRun = "2026-06-10T01:00")
        assertNext("2026-06-12T03:00", settings(48), lastRun = "2026-06-10T03:04")
        assertNext("2026-06-17T03:00", settings(168), lastRun = "2026-06-10T09:00")
    }

    @Test
    fun shorterSchedulesRepeatFromThePreferredTime() {
        assertNext("2026-06-10T09:00", settings(6), lastRun = "2026-06-10T03:04")
        assertNext("2026-06-10T15:00", settings(6), lastRun = "2026-06-10T13:40")
        assertNext("2026-06-11T03:00", settings(6), lastRun = "2026-06-10T21:01")
        assertNext("2026-06-10T03:00", settings(12), lastRun = "2026-06-10T02:59")
        // An interval that does not divide a day still runs at the preferred time.
        assertNext("2026-06-11T03:00", settings(5), lastRun = "2026-06-10T23:01")
    }

    @Test
    fun thePreferredTimeHoldsAcrossClockChanges() {
        // New York skips 02:00 on March 8 and repeats 01:00 on November 1.
        assertNext("2026-03-08T04:00", settings(24, "04:00"), lastRun = "2026-03-07T04:01")
        assertNext("2026-11-01T04:00", settings(24, "04:00"), lastRun = "2026-10-31T04:01")
        assertNext("2026-11-01T04:00", settings(12, "04:00"), lastRun = "2026-10-31T16:01")
        assertNext("2026-03-08T03:30", settings(24, "02:30"), lastRun = "2026-03-07T02:31")
        assertNext("2026-03-09T02:30", settings(24, "02:30"), lastRun = "2026-03-08T03:31")
    }

    @Test
    fun aChangedScheduleStartsAtTheNextPreferredTime() {
        val evening = settings(168, "21:00", scheduledAt = at("2026-06-10T14:00"))
        assertNext("2026-06-10T21:00", evening, lastRun = "2026-06-10T03:04")
        assertNext("2026-06-11T03:00", settings(168, "03:00", scheduledAt = at("2026-06-10T14:00")), lastRun = "2026-06-01T03:04")
        // After that run the interval counts from it again.
        assertNext("2026-06-17T21:00", evening, lastRun = "2026-06-10T21:02")
    }

    @Test
    fun preferredTimeRoundTripsAndDefaultsToAnyTime() {
        assertNull(LibraryUpdateSettings.decode("""{"autoUpdate":true,"intervalHours":24}""").preferredMinutes)
        val set = settings(24, "00:00", scheduledAt = 7L)
        assertEquals(set, LibraryUpdateSettings.decode(set.encode()))
        val any = settings(24, null)
        assertEquals(any, LibraryUpdateSettings.decode(any.encode()))
        assertEquals(1439, LibraryUpdateSettings.decode("""{"preferredMinutes":5000}""").preferredMinutes)
        assertNull(JSONObject("""{"preferredMinutes":null}""").optionalInt("preferredMinutes"))
    }

    private val key = NovelKey(7L, "/novel/7")

    /** A library with one novel. Its source is not installed, so an update only records that. */
    private fun library(settings: LibraryUpdateSettings, lastFull: Long?) = LocalLibrary(temp.newFolder().toPath()).also { lib ->
        lib.add(key)
        lib.setLibraryUpdateSettings(settings)
        lastFull?.let(lib::setLastFullLibraryUpdate)
    }

    private fun LocalLibrary.add(key: NovelKey) {
        remember(key, Novel(url = key.url, title = key.url, language = Language.EN, initialized = true),
            listOf(Chapter("/c/1", "Chapter 1", chapterNumber = 1f)))
        favorite(key, true)
    }

    private fun scheduled(lib: LocalLibrary, test: suspend TestScope.(ReaderModel) -> Unit) = runTest {
        val model = ReaderModel(lib, "test", AtomicBoolean(true),
            ChapterLoader(SavedChapterRepository(DesktopSavedChapterDao(lib))), LibraryRepository(DesktopLibraryDao(lib)),
            operationDispatcher = StandardTestDispatcher(testScheduler), startScheduler = true, clock = { NOW + currentTime })
        try {
            test(model)
        } finally {
            model.close()
        }
    }

    private fun ReaderModel.lastRun() = state.value.lastLibraryUpdate?.finishedAt

    private fun TestScope.after(ms: Long) { advanceTimeBy(ms); runCurrent() }

    @Test
    fun anUpdateThatCameDueWhileClosedRunsShortlyAfterLaunch() = library(settings(12, null), NOW - 13 * HOUR).let { lib ->
        scheduled(lib) { model ->
            after(LAUNCH - 1)
            assertNull(model.lastRun())
            after(1)
            assertEquals(NOW + LAUNCH, model.lastRun())
            assertEquals(NOW + LAUNCH, lib.lastFullLibraryUpdate())
            assertEquals(NOW + LAUNCH, lib.lastScheduledLibraryUpdate())
            after(11 * HOUR)
            assertEquals(NOW + LAUNCH, model.lastRun())
            after(HOUR + MINUTE)
            assertTrue(model.lastRun()!! >= NOW + LAUNCH + 12 * HOUR)
        }
    }

    @Test
    fun launchLeavesAnUpdateThatIsNotDueAlone() = library(settings(12, null), NOW - 11 * HOUR).let { lib ->
        scheduled(lib) { model ->
            after(30 * MINUTE)
            assertNull(model.lastRun())
            after(31 * MINUTE)
            assertNotNull(model.lastRun())
        }
    }

    @Test
    fun nothingIsDueWhileAutomaticUpdatesAreOff() =
        library(settings(1, null).copy(autoUpdate = false), NOW - 100 * HOUR).let { lib ->
            scheduled(lib) { model ->
                after(3 * HOUR)
                assertNull(model.lastRun())
            }
        }

    @Test
    fun anOverdueUpdateWaitsQuietlyForOfflineModeToEnd() = library(settings(12, null), NOW - 13 * HOUR).let { lib ->
        scheduled(lib) { model ->
            model.offline(true)
            after(2 * HOUR)
            assertNull(model.lastRun())
            assertNull(model.state.value.error)
            assertNull(lib.lastScheduledLibraryUpdate())
            model.offline(false)
            after(MINUTE)
            assertNotNull(model.lastRun())
        }
    }

    @Test
    fun aCancelledAutomaticUpdateWaitsForItsNextTurnAlsoAfterARestart() {
        // The stored attempt is newer than the last completed update.
        val lib = library(settings(12, null), NOW - 30 * HOUR)
        lib.setLastScheduledLibraryUpdate(NOW - HOUR)
        scheduled(lib) { model ->
            after(10 * HOUR)
            assertNull(model.lastRun())
            after(HOUR + MINUTE)
            assertNotNull(model.lastRun())
        }
    }

    @Test
    fun settingAPreferredTimeMovesTheNextRunThere() = library(settings(24, null), NOW - HOUR).let { lib ->
        scheduled(lib) { model ->
            val local = java.time.Instant.ofEpochMilli(NOW).atZone(ZoneId.systemDefault())
            val inTwoHours = local.plusHours(2)
            model.changeLibraryUpdateSettings { it.copy(preferredMinutes = inTwoHours.hour * 60 + inTwoHours.minute) }
            after(HOUR)
            assertNull(model.lastRun())
            after(HOUR + MINUTE)
            assertNotNull(model.lastRun())
            assertEquals(NOW, lib.libraryUpdateSettings().scheduledAt)
            // Other settings leave the schedule alone.
            model.changeLibraryUpdateSettings { it.copy(concurrency = 2) }
            assertEquals(NOW, model.state.value.libraryUpdateSettings.scheduledAt)
        }
    }

    @Test
    fun uncategorizedNovelsUpdateWithoutTheRestOfTheLibrary() = library(LibraryUpdateSettings(), null).let { lib ->
        val shelved = NovelKey(7L, "/novel/shelved")
        lib.add(shelved)
        val category = lib.ensureCategory("Shelf", hidden = false)
        lib.updateBookMetadata(shelved) { it.copy(categoryId = category) }
        scheduled(lib) { model ->
            model.updateLibrary(UNCATEGORIZED_ID)
            runCurrent()
            assertEquals(listOf(key), lib.updateIssues().map { it.key })
            assertEquals(UNCATEGORIZED_ID, model.state.value.lastLibraryUpdate?.categoryId)
            // Only a whole-library update moves the schedule.
            assertNull(lib.lastFullLibraryUpdate())
            model.updateLibrary(category)
            runCurrent()
            assertEquals(setOf(key, shelved), lib.updateIssues().mapTo(HashSet()) { it.key })
            assertEquals(1, model.state.value.lastLibraryUpdate?.checked)
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val LAUNCH = 8_000L
        const val NOW = 1_781_100_000_000L
    }
}
