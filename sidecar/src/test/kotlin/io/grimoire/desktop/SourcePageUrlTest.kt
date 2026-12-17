package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.network.SourceHttpPlatform
import io.grimoire.api.network.SourceNetwork
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.http.HttpSource
import io.grimoire.reading.NovelKey
import okhttp3.CookieJar
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The absolute page behind a stored novel or chapter address, which is usually only a path. */
class SourcePageUrlTest {
    private fun web(baseUrl: String) = SourceWeb(baseUrl = baseUrl, site = "example.com")
    private val site = web("https://www.example.com/")

    @Test
    fun aPathGoesAfterTheBaseUrl() {
        assertEquals("https://www.example.com/novel/shadow", sourcePageUrl(7, "/novel/shadow", site))
        assertEquals("https://www.example.com/novel/shadow", sourcePageUrl(7, "novel/shadow", site))
        assertEquals("https://www.example.com/novel/shadow", sourcePageUrl(7, " /novel/shadow ", web("https://www.example.com")))
        assertEquals("https://www.example.com/?p=12", sourcePageUrl(7, "/?p=12", site))
        assertEquals("a base path stays, as HttpSource.resolveUrl keeps it",
            "https://example.com/en/novel/a", sourcePageUrl(7, "/novel/a", web("https://example.com/en")))
        assertEquals("https://cdn.example.com/a", sourcePageUrl(7, "//cdn.example.com/a", site))
        assertEquals("a colon further on is not a scheme",
            "https://www.example.com/novel/a:b", sourcePageUrl(7, "/novel/a:b", site))
    }

    @Test
    fun anAbsoluteAddressNeedsNoSource() {
        assertEquals("https://other.org/novel/a", sourcePageUrl(7, "https://other.org/novel/a", site))
        assertEquals("http://other.org/novel/a", sourcePageUrl(7, "HTTP://other.org/novel/a", null))
    }

    @Test
    fun whatHasNoPageGivesNull() {
        assertNull("the source is not installed", sourcePageUrl(7, "/novel/shadow", null))
        assertNull(sourcePageUrl(7, "  ", site))
        for (url in listOf("epub:abc", "txt:abc", "/novel/a", "https://example.com/a")) {
            assertNull("an imported book: $url", sourcePageUrl(ANDROID_LOCAL_SOURCE_ID, url, site))
        }
        for (url in listOf("epub:abc", "javascript:alert(1)", "file:///etc/passwd", "mailto:a@example.com")) {
            assertNull(url, sourcePageUrl(7, url, site))
        }
    }

    @Test
    fun theBaseUrlTheSourceRunsWithWinsOverTheDeclaredOne() {
        // An HttpSource builds its client from the host's platform. No other test installs one.
        SourceNetwork.install(object : SourceHttpPlatform {
            override val cookieJar = CookieJar.NO_COOKIES
            override val userAgent = "Test"
        })
        assertEquals("https://mirror.example.org/novel/a", sourcePageUrl(7, "/novel/a", sourceWeb(MirrorSource())))
    }

    @Test
    fun theWindowGetsThePageOfTheOpenNovelAndChapter() {
        val json = state("/novel/shadow", source(7)).toJson { false }
        assertEquals("https://www.example.com/novel/shadow", json.getJSONObject("book").getString("webUrl"))
        assertEquals("the stored address is untouched", "/novel/shadow", json.getJSONObject("book").getString("novelUrl"))
        assertEquals("https://www.example.com/novel/shadow/1", json.getJSONObject("chapter").getString("webUrl"))
    }

    @Test
    fun theWindowGetsNullWithoutAPage() {
        for (state in listOf(state("/novel/shadow", source(8)), state("epub:abc", null, sourceId = ANDROID_LOCAL_SOURCE_ID))) {
            val json: JSONObject = state.toJson { false }
            assertTrue(json.getJSONObject("book").isNull("webUrl"))
            assertTrue(json.getJSONObject("chapter").isNull("webUrl"))
        }
    }

    @Test
    fun aWholeBooksChapterOpensTheNovelsPage() {
        val json = state("/novel/shadow", source(7, epub = true)).toJson { false }
        assertEquals("https://www.example.com/novel/shadow", json.getJSONObject("chapter").getString("webUrl"))
    }

    @Test
    fun aWholeBooksChapterStillOpensTheNovelsPageOnceItsSourceIsGone() {
        val novel = "https://www.example.com/novel/shadow"
        assertEquals(novel, state(novel, null).chapterWebUrl())
        val other = state(novel, null).copy(chapter = Chapter("$novel/chapter-1", "One", 0L, 1f))
        assertEquals("an ordinary chapter keeps its own page", "$novel/chapter-1", other.chapterWebUrl())
    }

    private fun source(id: Long, epub: Boolean = false) =
        BrowseSource(id, "Source $id", "en", web = site, epub = epub)

    private fun state(novelUrl: String, source: BrowseSource?, sourceId: Long = 7): ReaderState {
        val chapter = Chapter("$novelUrl/1", "One", 0L, 1f)
        return ReaderState(
            book = SavedBook(NovelKey(sourceId, novelUrl), Novel(novelUrl, "Shadow", Language.EN), listOf(chapter)),
            chapter = chapter,
            sources = listOfNotNull(source),
        )
    }

    @SourceInfo(name = "Mirror Fixture", lang = Language.EN, baseUrl = "https://example.org")
    private class MirrorSource : HttpSource() {
        override val name = "Mirror Fixture"
        override val lang = Language.EN
        override val baseUrl = "https://mirror.example.org"
        override suspend fun getNovelDetails(novel: Novel) = novel
    }
}
