package io.grimoire.desktop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionRatingTest {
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
}
