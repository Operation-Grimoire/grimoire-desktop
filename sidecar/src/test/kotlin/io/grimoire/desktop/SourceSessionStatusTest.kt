package io.grimoire.desktop

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

/** Per-source signed-in marks and Clear cookies, without any cookie name or value leaving the store. */
class SourceSessionStatusTest {
    @get:Rule
    val temp = TemporaryFolder()

    private var now = 1_000_000L
    private val file: Path by lazy { temp.root.toPath().resolve(DesktopCookieStore.FILE_NAME) }

    private fun store() = DesktopCookieStore(file, clock = { now }, saveDelayMillis = 60_000)

    private fun cookie(name: String, value: String, domain: String, expiresAt: Long? = null) =
        checkNotNull(DesktopCookieStore.browserCookie(JSONObject(mapOf(
            "name" to name, "value" to value, "domain" to domain, "path" to "/", "expiresAt" to expiresAt,
        ))))

    private fun source(id: Long, site: String?) = BrowseSource(
        sourceId = id, name = "Source $id", lang = "en",
        web = site?.let { SourceWeb(baseUrl = "https://www.$it/", site = it) },
    )

    @Test
    fun liveCookiesOnTheSiteOrASubdomainCount() {
        store().use { store ->
            store.importBrowserCookies(listOf(cookie("sid", "secret-1", "www.example.com")), null)
            assertTrue(store.hasSessionCookies("example.com"))
            assertTrue("a leading dot or capitals mean the same site", store.hasSessionCookies(".Example.COM"))
            assertTrue(store.hasSessionCookies("www.example.com"))

            store.importBrowserCookies(listOf(cookie("auth", "secret-2", ".other.org")), null)
            assertTrue(store.hasSessionCookies("other.org"))
        }
    }

    @Test
    fun expiredOrUnrelatedCookiesDoNot() {
        store().use { store ->
            store.importBrowserCookies(listOf(
                cookie("sid", "secret-1", "example.com", expiresAt = now + 60_000),
                cookie("sid", "secret-2", "notexample.com"),
            ), null)
            assertTrue(store.hasSessionCookies("example.com"))
            assertFalse("a name ending the same way is another site", store.hasSessionCookies("ample.com"))
            assertFalse(store.hasSessionCookies("unrelated.net"))
            assertFalse(store.hasSessionCookies(""))
            assertFalse(store.hasSessionCookies("   "))

            now += 60_000
            assertFalse("the cookie ran out", store.hasSessionCookies("example.com"))
            assertTrue(store.hasSessionCookies("notexample.com"))
        }
    }

    @Test
    fun sessionDomainsFollowImportsAndClearing() {
        store().use { store ->
            assertEquals(emptySet<String>(), store.sessionDomains.value)
            store.importBrowserCookies(listOf(cookie("a", "1", "example.com"), cookie("b", "2", "www.example.com"),
                cookie("c", "3", "other.org")), null)
            assertEquals(setOf("example.com", "www.example.com", "other.org"), store.sessionDomains.value)
            store.clearSite("example.com")
            assertEquals(setOf("other.org"), store.sessionDomains.value)
            // A sign-out in the source browser drops the cookie and the mark.
            store.importBrowserCookies(emptyList(), null, removed = listOf(BrowserCookieKey("c", ".other.org", "/")))
            assertEquals(emptySet<String>(), store.sessionDomains.value)
        }
        // Read back from disk on the next start.
        store().use { it.importBrowserCookies(listOf(cookie("a", "1", "example.com")), null) }
        store().use { assertEquals(setOf("example.com"), it.sessionDomains.value) }
    }

    @Test
    fun theSourceListCarriesOnlyAFlag() {
        store().use { store ->
            store.importBrowserCookies(listOf(
                cookie("session_token", "very-secret-value", "www.example.com"),
                cookie("old_token", "expired-secret", "other.org", expiresAt = now - 1),
            ), "Mozilla/5.0 Test")
            val sources = listOf(source(1, "example.com"), source(2, "other.org"), source(3, null), source(4, "unrelated.net"))
            val json = sourcesJson(sources, store::hasSessionCookies)
            val flags = (0 until json.length()).associate { json.getJSONObject(it).getString("sourceId") to json.getJSONObject(it).getBoolean("hasSessionCookies") }
            assertEquals(mapOf("1" to true, "2" to false, "3" to false, "4" to false), flags)

            val text = json.toString()
            for (secret in listOf("session_token", "very-secret-value", "old_token", "expired-secret", "Mozilla/5.0 Test")) {
                assertFalse("$secret must not reach the window", text.contains(secret))
            }
            // The rest of a source's entry is unchanged.
            val first = json.getJSONObject(0)
            assertEquals(setOf("sourceId", "name", "lang", "adult", "web", "hasSessionCookies", "pkg", "configurable", "epub"), first.keySet())
            assertEquals("example.com", first.getJSONObject("web").getString("site"))
        }
    }

    @Test
    fun signOutIncludesRecognizedLoginMirrorsEvenWhenTheExtensionOmitsThem() {
        val sources = listOf(source(1, "z-lib.gd"), source(2, "example.com"))
        store().use { store ->
            store.importBrowserCookies(listOf(
                cookie("a", "1", "personal.1lib.sk"), cookie("b", "2", "z-library.sk"), cookie("c", "3", "example.com"),
            ), null)
            assertTrue(sourcesJson(sources, store::hasSessionCookies).getJSONObject(0).getBoolean("hasSessionCookies"))
            assertEquals(2, clearSourceCookies(sources, store, 1))
            assertFalse(sourcesJson(sources, store::hasSessionCookies).getJSONObject(0).getBoolean("hasSessionCookies"))
            assertTrue(store.hasSessionCookies("example.com"))
        }
    }

    @Test
    fun clearingASourceRemovesOnlyItsSitesCookies() {
        val sources = listOf(source(1, "example.com"), source(2, "other.org"), source(3, null))
        store().use { store ->
            store.importBrowserCookies(listOf(
                cookie("a", "1", "example.com"), cookie("b", "2", "www.example.com"), cookie("c", "3", ".example.com"),
                cookie("d", "4", "other.org"), cookie("e", "5", "notexample.com"),
            ), null)

            assertEquals(3, clearSourceCookies(sources, store, 1))
            assertFalse(store.hasSessionCookies("example.com"))
            assertTrue(store.hasSessionCookies("other.org"))
            assertTrue(store.hasSessionCookies("notexample.com"))
            assertEquals(setOf("other.org", "notexample.com"), store.sessionDomains.value)
            val flags = sourcesJson(sources, store::hasSessionCookies)
            assertFalse(flags.getJSONObject(0).getBoolean("hasSessionCookies"))
            assertTrue(flags.getJSONObject(1).getBoolean("hasSessionCookies"))

            assertEquals("clearing again finds nothing", 0, clearSourceCookies(sources, store, 1))
            assertEquals("This source has no website",
                assertThrows(IllegalStateException::class.java) { clearSourceCookies(sources, store, 3) }.message)
            assertEquals("Source not found",
                assertThrows(IllegalStateException::class.java) { clearSourceCookies(sources, store, 99) }.message)
            assertEquals(setOf("other.org", "notexample.com"), store.sessionDomains.value)
        }
        // The cleared store is what the next start reads.
        store().use { assertEquals(setOf("other.org", "notexample.com"), it.sessionDomains.value) }
    }
}
