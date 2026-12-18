package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.api.source.http.HttpSource
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A mirrored source (Z-Library, LibGen) moves to a working mirror while it runs. The window's source list must follow it,
 * or the source browser opens the old mirror's login page and saves cookies for a site the source no longer reads.
 */
class LiveSourceWebTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun platform() {
        // An HttpSource builds its client from the host's platform.
        installTestSourceNetwork()
    }

    @SourceInfo(name = "Mirrored", lang = Language.EN, baseUrl = "https://z-library.sk")
    private class Mirrored : HttpSource(), MultiHostSource, WebViewLoginSource {
        override val name = "Mirrored"
        override val lang = Language.EN
        override val hosts = listOf("https://z-library.sk", "https://z-lib.gd", "https://1lib.sk")
        private var active = hosts.first()
        override val activeHost get() = active
        override fun setActiveHost(host: String) {
            active = host.ifBlank { hosts.first() }
        }
        override val baseUrl get() = activeHost
        override val loginUrl get() = "$baseUrl/login"
        override val loginSuccessUrl: String? = null
        override suspend fun isLoggedIn() = false
        override suspend fun logout() = Unit
        override suspend fun getNovelDetails(novel: Novel) = novel
    }

    private fun browse(source: Mirrored) = BrowseSource(7, source.name, "en", web = sourceWeb(source))

    @Test
    fun theWebsiteFollowsTheMirrorTheSourceRotatedTo() {
        val source = Mirrored()
        val listed = listOf(browse(source))
        assertEquals("https://z-library.sk/login", listed.single().web?.loginUrl)

        // onMirror moved the source to a working mirror after the list was built.
        source.setActiveHost("https://z-lib.gd")
        val live = refreshSourceWebs(listed, { id -> source.takeIf { id == 7L } }).single().web!!
        assertEquals("https://z-lib.gd/", live.baseUrl)
        assertEquals("z-lib.gd", live.site)
        assertEquals("https://z-lib.gd/login", live.loginUrl)
        assertEquals("the other mirrors stay the source's, the active one is not repeated",
            listOf("z-library.sk", "1lib.sk"), live.mirrorSites)
        assertEquals(listOf("z-lib.gd", "z-library.sk", "1lib.sk"), live.sites)
    }

    @Test
    fun aSourceNoLongerLoadedKeepsItsWebsiteAndAnUnchangedOneIsTheSameObject() {
        val source = Mirrored()
        val listed = listOf(browse(source))
        assertSame(listed.single(), refreshSourceWebs(listed, { null }).single())
        assertSame(listed.single(), refreshSourceWebs(listed, { source }).single())
    }

    @Test
    fun recentRedirectsAddTheirSiteButNeverASignInProvider() {
        val challenges = BrowserChallenges()
        challenges.answered("https://z-library.sk/s/a", "https://personal-mirror.1lib.sk/s/a")
        challenges.answered("https://z-library.sk/login", "https://accounts.google.com/o/oauth2/auth")
        challenges.answered("https://other.org/", "https://elsewhere.net/")
        assertEquals(listOf("1lib.sk"), challenges.redirectedSites("z-library.sk"))
        assertTrue(isIdentityProviderSite("accounts.google.com"))
        assertTrue(isIdentityProviderSite("login.microsoftonline.com"))
        assertTrue(isIdentityProviderSite("appleid.apple.com"))
        assertFalse(isIdentityProviderSite("z-library.sk"))
        assertFalse("a name ending the same way is another site", isIdentityProviderSite("notgoogle.com"))

        @SourceInfo(name = "Plain", lang = Language.EN, baseUrl = "https://z-library.sk")
        class Plain : HttpSource() {
            override val name = "Plain"
            override val lang = Language.EN
            override val baseUrl = "https://z-library.sk"
            override suspend fun getNovelDetails(novel: Novel) = novel
        }
        val web = sourceWeb(Plain(), challenges::redirectedSites)!!
        assertEquals(listOf("1lib.sk"), web.mirrorSites)
    }

    @Test
    fun sitesAreCappedAtTheSourceBrowsersLimitWithTheActiveMirrorFirst() {
        @SourceInfo(name = "Many", lang = Language.EN, baseUrl = "https://m0.org")
        class Many : HttpSource(), MultiHostSource {
            override val name = "Many"
            override val lang = Language.EN
            override val hosts = (0 until 10).map { "https://m$it.org" }
            override val activeHost get() = "https://m3.org"
            override fun setActiveHost(host: String) = Unit
            override val baseUrl get() = activeHost
            override suspend fun getNovelDetails(novel: Novel) = novel
        }
        val web = sourceWeb(Many()) { listOf("learned.net", "accounts.google.com") }!!
        assertEquals(MAX_SOURCE_SITES, web.sites.size)
        assertEquals("m3.org", web.sites.first())
        assertFalse("declared mirrors rank first, so a learned one is cut", "learned.net" in web.sites)

        val few = sourceWeb(Mirrored()) { listOf("learned.net", "accounts.google.com") }!!
        assertEquals("learned sites follow the declared ones; a sign-in provider never counts",
            listOf("z-lib.gd", "1lib.sk", "learned.net"), few.mirrorSites)
    }

    @Test
    fun theMirrorALoginEndedOnIsRememberedButNeverASignInProvider() {
        assertEquals(listOf("1lib.sk", "z-lib.gd"),
            learnedMirrorSites(listOf("z-lib.gd"), listOf("personal-mirror.1lib.sk", "accounts.google.com", "z-library.sk"), "z-library.sk"))
        assertEquals("already known: nothing changes", listOf("1lib.sk"), learnedMirrorSites(listOf("1lib.sk"), listOf("x.1lib.sk"), null))
        assertEquals("garbage is ignored", emptyList<String>(), learnedMirrorSites(emptyList(), listOf("", "bad host", "login.live.com"), null))
        val many = learnedMirrorSites((0 until 10).map { "k$it.org" }, listOf("new.org"), null)
        assertEquals(MAX_SOURCE_SITES, many.size)
        assertEquals("new.org", many.first())
    }

    @Test
    fun rememberedMirrorSitesOutliveARestart() {
        val folder = temp.newFolder().toPath()
        LocalLibrary(folder).use { it.setSourceMirrorSites(7, listOf("1lib.sk", "z-lib.gd")) }
        LocalLibrary(folder).use { library ->
            assertEquals(listOf("1lib.sk", "z-lib.gd"), library.sourceMirrorSites(7))
            assertEquals(emptyList<String>(), library.sourceMirrorSites(8))
        }
    }

    @Test
    fun clearCookiesForgetsTheMirrorsASignInTaughtAndUnknownSourcesLearnNothing() = kotlinx.coroutines.runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            library.setSourceMirrorSites(7, listOf("1lib.sk"))
            val model = desktopReaderModel(library, "1.6.0", java.util.concurrent.atomic.AtomicBoolean(true))
            try {
                model.rememberSourceSites(99, listOf("personal-mirror.1lib.sk"))
                assertEquals("a source that is not loaded learns nothing", emptyList<String>(), library.sourceMirrorSites(99))
                model.forgetSourceSites(7)
                assertEquals(emptyList<String>(), library.sourceMirrorSites(7))
                model.forgetSourceSites(7)
                assertEquals(emptyList<String>(), library.sourceMirrorSites(7))
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun theSignedInMarkAndClearCookiesCoverEveryMirror() {
        DesktopCookieStore(temp.root.toPath().resolve(DesktopCookieStore.FILE_NAME), saveDelayMillis = 60_000).use { store ->
            val cookie = checkNotNull(DesktopCookieStore.browserCookie(JSONObject(mapOf(
                "name" to "remix_userid", "value" to "secret", "domain" to "1lib.sk", "path" to "/",
            ))))
            store.importBrowserCookies(listOf(cookie), null)
            val source = Mirrored()
            val listed = listOf(browse(source))
            val json = sourcesJson(listed, store::hasSessionCookies).getJSONObject(0)
            assertTrue("signed in on another of its mirrors", json.getBoolean("hasSessionCookies"))
            assertEquals("1lib.sk", json.getJSONObject("web").getJSONArray("mirrorSites").getString(1))
            assertFalse("only the flag leaves the sidecar", json.toString().contains("secret"))

            assertEquals(1, clearSourceCookies(listed, store, 7))
            assertFalse(sourcesJson(listed, store::hasSessionCookies).getJSONObject(0).getBoolean("hasSessionCookies"))
        }
    }
}
