package io.grimoire.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

class ContentLanguagesTest {
    @Test
    fun matchesTheFrontendRule() {
        // Same cases as scripts/extensionFilters.test.mjs, so Browse and global search agree.
        val cases = listOf(
            Triple("en", emptyList<String>(), true),
            Triple("ja", listOf("en"), false),
            Triple(" EN ", listOf("en"), true),
            Triple("en", listOf(" EN"), true),
            Triple("all", listOf("en"), true),
            Triple("multi", listOf("en"), true),
            Triple("mul", listOf("en"), true),
            Triple("xx", listOf("ja"), true),
            Triple("", listOf("en"), true),
            Triple("und", listOf("ja"), true),
        )
        for ((code, languages, expected) in cases) {
            assertEquals("$code in $languages", expected, matchesContentLanguage(code, languages))
        }
    }
}
