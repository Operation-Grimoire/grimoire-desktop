package io.grimoire.desktop

import io.grimoire.api.model.novel.Novel
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.sourceIdFor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean

class MirrorLoginTest {
    @get:Rule val temp = TemporaryFolder()
    private val pkg = "io.grimoire.extension.mirrorfixture"
    private val id = sourceIdFor(pkg)

    // Like MirroredEpubSource, this fixture retains cooldowns across preference changes.
    private fun fixture() = sourceFixtureManifest(temp.newFolder().toPath(), pkg, "Mirror", """
        package $pkg;
        import java.util.*;
        import io.grimoire.api.model.filter.Filter;
        import io.grimoire.api.model.lang.Language;
        import io.grimoire.api.model.novel.Novel;
        import io.grimoire.api.model.pref.*;
        import io.grimoire.api.source.SourceInfo;
        import io.grimoire.api.source.feature.*;
        import kotlin.coroutines.Continuation;

        @SourceInfo(name = "Mirror", lang = Language.EN, baseUrl = "https://z-lib.gd")
        public final class Mirror implements ConfigurableSource, MultiHostSource, WebViewLoginSource, SearchSource, FilterSource {
            private String active = "https://z-lib.gd";
            private boolean cooled;
            public String getName() { return "Mirror"; }
            public Language getLang() { return Language.EN; }
            public Object getNovelDetails(Novel novel, Continuation<? super Novel> c) { cooled = true; return novel; }
            public List<String> getHosts() { return List.of("https://z-lib.gd"); }
            public String getActiveHost() { return active; }
            public void setActiveHost(String host) {
                if (host.equals("https://refused.1lib.sk")) throw new IllegalArgumentException("Refused mirror");
                active = host;
            }
            public List<Filter<?>> getFilterList() { return List.of(new Filter.CheckBox(active, false)); }
            public Object searchNovels(String query, int page, List<? extends Filter<?>> filters, Continuation<? super List<Novel>> c) {
                return List.of(new Novel("/result", active, Language.EN));
            }
            public String getLoginUrl() { return active + "/login"; }
            public Object isLoggedIn(Continuation<? super Boolean> c) { return false; }
            public Object logout(Continuation<? super kotlin.Unit> c) { return kotlin.Unit.INSTANCE; }
            public List<SourcePreference> getPreferences() {
                return List.of(new SourcePreference.EditText("base_url", "Mirror", cooled ? "cooling" : "ready", "", false));
            }
            public void setPreferences(Map<String, ? extends PrefValue> values) {
                PrefValue.Str host = (PrefValue.Str) values.get("base_url");
                active = host == null ? "https://z-lib.gd" : host.getValue();
            }
        }
    """.trimIndent())

    @Test
    fun mirrorChangesAndLoginDiscardOnlyTheOldInstancesCooldown() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val settings = SourceSettings(library)
            LocalExtension.open(fixture(), "1.6.0").use { extension ->
                fun summary() = settings.panel(id, pkg, "Mirror", extension.source).fields.single().summary
                val novel = Novel("/x", "X", extension.source.lang)
                extension.source.getNovelDetails(novel)
                assertEquals("cooling", summary())
                settings.edit(extension, "base_url") { settings.set(pkg, it, "base_url", "https://z-library.sk") }
                assertEquals("ready", summary())
                extension.source.getNovelDetails(novel)
                settings.refreshMirror(extension, "https://z-library.sk", listOf(cookie("z-library.sk")))
                assertEquals("ready", summary())
                assertEquals("https://z-library.sk", (extension.source as MultiHostSource).activeHost)
                extension.source.getNovelDetails(novel)
                settings.refreshMirror(extension)
                assertEquals("ready", summary())
                assertEquals("https://z-library.sk", (extension.source as MultiHostSource).activeHost)
            }
        }
    }

    private fun cookie(domain: String, value: String = "42") = DesktopCookieStore.browserCookie(
        JSONObject().put("domain", domain).put("name", "remix_userid").put("value", value).put("httpOnly", true)
    )!!

    @Test
    fun loginRequiresAKnownOriginAndASessionThatMatchesIt() {
        LocalExtension.open(fixture(), "1.6.0").use { extension ->
            val source = extension.source as MultiHostSource
            val origin = "https://reader.1lib.sk"
            val session = cookie(".1lib.sk")
            assertEquals(origin, SourceSettings.signedInMirror(source, origin, listOf(session)))
            val unrelated = object : MultiHostSource by source {
                override val hosts = listOf("https://other.test")
            }
            assertNull(SourceSettings.signedInMirror(unrelated, origin, listOf(session)))
            for (bad in listOf("https://singlelogin.re", "https://singlelogin.1lib.sk", "https://unrelated.test",
                "https://1lib.sk.example", "http://reader.1lib.sk", "$origin/login", "$origin/error", "$origin:8443")) {
                val domain = bad.substringAfter("://").substringBefore('/').substringBefore(':')
                assertNull(bad, SourceSettings.signedInMirror(source, bad, listOf(cookie(domain))))
            }
            for (wrong in listOf(cookie("1lib.sk"), cookie("other.1lib.sk"), session.copy(value = "0"),
                session.copy(name = "cf_clearance"), session.copy(path = "/login"))) {
                assertNull(SourceSettings.signedInMirror(source, origin, listOf(wrong)))
            }
        }
    }

    @Test
    fun browseFiltersFollowTheNewInstanceAfterEditingResettingOrSigningIn() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            try {
                model.load(fixture())
                withTimeout(5_000) { model.state.first { !it.busy && it.sources.isNotEmpty() } }
                model.selectSource(id, "initial")
                withTimeout(5_000) { model.state.first { !it.busy && it.browseFilters != null } }
                suspend fun search(expected: String) {
                    val panel = checkNotNull(model.state.value.browseFilters)
                    assertFalse(panel.applied)
                    assertEquals(expected, panel.entries.single().name)
                    model.applyFilters(defaultInputs(panel.entries), "")
                    val result = withTimeout(5_000) { model.state.first { !it.busy && (it.browseFilters?.applied == true || it.error != null) } }
                    assertNull(result.error)
                    assertEquals(expected, result.novels.single().title)
                }
                search("https://z-lib.gd")
                model.setSourcePreference(id, "base_url", "https://preferred.test")
                search("https://preferred.test")
                model.resetSourcePreferences(id, "base_url")
                search("https://z-lib.gd")
                model.finishSourceLogin(id, "https://reader.1lib.sk", listOf(cookie(".1lib.sk")))
                search("https://reader.1lib.sk")
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun importAdoptsTheLandedMirrorBeforeReplyingAndNeverUsesAStaleSession() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(true))
            try {
                model.load(fixture())
                withTimeout(5_000) { model.state.first { !it.busy && it.sources.isNotEmpty() } }
                model.openSourceSettings(id)
                val origin = "https://reader.1lib.sk"
                val custom = "https://preferred.test"
                model.setSourcePreference(id, "base_url", custom)
                DesktopCookieStore(temp.newFolder().toPath().resolve("store")).use { store ->
                    val cookie = JSONObject().put("domain", ".1lib.sk").put("name", "remix_userkey").put("value", "key")
                    val params = JSONObject().put("loginSourceId", id.toString()).put("loginOrigin", origin)
                    fun save() = importBrowserCookies(params.put("cookies", listOf(cookie)), store, model)
                    // A rejected host leaves the configured source intact and the cookie save successful.
                    val refused = "https://refused.1lib.sk"
                    params.put("loginOrigin", refused)
                    assertEquals(1, save())
                    assertEquals("remix_userkey=key", store.cookieHeader(refused.toHttpUrl()))
                    assertEquals(custom, library.sourcePreferences(pkg)["base_url"])
                    assertEquals("$custom/login", model.liveSources().single().web!!.loginUrl)
                    params.put("loginOrigin", origin)
                    assertEquals(1, save())
                    assertEquals(origin, model.state.value.sourceSettings!!.fields.single().value)
                    assertEquals("$origin/login", model.liveSources().single().web!!.loginUrl)
                    model.setSourcePreference(id, "base_url", custom)
                    cookie.put("name", "lang")
                    save()
                    assertEquals(custom, library.sourcePreferences(pkg)["base_url"])
                    cookie.put("name", "remix_userkey").put("expires", 1)
                    assertEquals(0, save())
                    assertEquals(custom, model.state.value.sourceSettings!!.fields.single().value)
                }
            } finally {
                model.close()
            }
        }
    }
}
