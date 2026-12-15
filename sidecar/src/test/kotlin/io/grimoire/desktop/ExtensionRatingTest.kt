package io.grimoire.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtensionRatingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun partialAndFullRatingsAreAdult() {
        assertTrue(isAdultRating("PARTIAL"))
        assertTrue(isAdultRating("FULL"))
        assertTrue(isAdultRating(" full "))
    }

    @Test
    fun noneAndUnknownRatingsAreNotAdult() {
        assertFalse(isAdultRating("NONE"))
        assertFalse(isAdultRating(""))
        assertFalse(isAdultRating("SOMETIMES"))
    }

    @Test
    fun theInstalledRecordKeepsItsRating() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = ExtensionManager(library, "1", { _, _ -> error("offline") }, emptyList())
            val artifact = InstalledArtifact(
                ExtensionMetadata("io.example.en.source", "io.example.Source", 3, "1.3", 1, "1", emptyList()),
                "Example", "en", "abc", null, null, "FULL",
            )
            val stored = manager.encode(artifact)
            assertEquals(artifact, manager.decode(stored))
            // Installs made before the rating was kept read back without one.
            stored.remove("adultContent")
            assertNull(manager.decode(stored).adultContent)
        }
    }
}
