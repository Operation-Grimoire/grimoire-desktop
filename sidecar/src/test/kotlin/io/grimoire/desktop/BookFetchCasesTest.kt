package io.grimoire.desktop

import io.grimoire.reading.sync.*
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BookFetchCasesTest {
    private val vectors = BookFetchRule::class.java.getResourceAsStream("book-fetch-cases.json")!!
        .bufferedReader().use { JSONObject(it.readText()) }

    private fun JSONObject.rest() = BookRest(BookRest.Reason.valueOf(getString("reason")), getInt("tries"),
        getLong("since"), getLong("seq"))

    private fun JSONObject.wanted() = WantedBook(optString("id", "book"), "hash", 1, optLong("read"),
        optLong("added"), optLong("seq", 1), optJSONObject("rest")?.rest())

    private fun each(name: String, check: (JSONObject) -> Unit) {
        val rows = vectors.getJSONArray(name)
        assertFalse(rows.isEmpty)
        for (row in rows) check(row as JSONObject)
    }

    @Test fun sharedVectors() {
        each("order") { c ->
            val books = c.getJSONArray("books").map { (it as JSONObject).wanted() }.toMutableList()
            val order = generateSequence { BookFetchRule.next(books, c.getLong("now"), c.getLong("synced"))?.also { books.remove(it) } }
            assertEquals(c.getString("name"), c.getJSONArray("order").toList(), order.map { it.novelId }.toList())
        }
        each("due") { c ->
            assertEquals(c.getString("name"), c.getBoolean("due"), BookFetchRule.isDue(c.wanted(), c.getLong("now"), c.getLong("synced")))
        }
        each("rest") { c ->
            val book = c.wanted().copy(rest = c.optJSONObject("before")?.rest())
            val reason = BookRest.Reason.valueOf(c.getString("reason"))
            assertEquals(c.getString("name"), BookRest(reason, c.getInt("tries"), 10, book.recordSeq), BookFetchRule.rest(book, reason, 10))
        }
        each("space") { c ->
            assertEquals(c.getString("name"), c.getBoolean("fits"), BookFetchRule.fits(c.getLong("size"), c.getLong("free")))
        }
        each("pause") { c ->
            val before = c.optJSONObject("before")?.let { FetchPause(FetchPause.Reason.valueOf(it.getString("reason")), it.getInt("tries"), 1, 2) }
            val reason = FetchPause.Reason.valueOf(c.getString("reason"))
            val answer = BookFetchRule.pause(before, reason, c.optLongObject("retryAfter", null), 10, c.getDouble("random"))
            assertEquals(c.getString("name"), FetchPause(reason, c.getInt("tries"), 10, c.optLongObject("wait", null)?.plus(10)), answer)
        }
        each("paused") { c ->
            val pause = FetchPause(FetchPause.Reason.BUSY, 1, c.getLong("since"), c.optLongObject("until", null))
            assertEquals(c.getString("name"), c.getBoolean("paused"), BookFetchRule.isPaused(pause, c.getLong("now"), c.getLong("synced")))
        }
        each("beginning") { c ->
            val first = BookFetchRule.beginning(c.getBoolean("update"), 10, c.getDouble("random"))
            assertEquals(c.getString("name"), c.getLong("wait") + 10, first.until)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun fiveHundredBooksReconsiderReadingOrderBetweenTransfers() = runTest {
        val waiting = (1..500).map { WantedBook("book$it", "hash", 5, 0, it.toLong(), 1) }.toMutableList()
        val seen = mutableListOf<String>()
        var transferring = false
        val shelf = object : BookFetchShelf {
            override suspend fun books() = waiting.toList()
            override suspend fun freeBytes() = Long.MAX_VALUE
            override fun syncedAt() = 1L
            override suspend fun mayGoOn() = true
            override suspend fun pause(): FetchPause? = null
            override suspend fun setPause(pause: FetchPause?) = fail()
            override suspend fun rest(book: WantedBook, rest: BookRest) = fail()
            override suspend fun fetch(book: WantedBook): BookFetchResult {
                assertFalse(transferring)
                transferring = true
                seen += book.novelId
                waiting.remove(book)
                if (seen.size == 1) waiting[0] = waiting[0].copy(lastReadAt = 1000)
                kotlinx.coroutines.yield()
                transferring = false
                return BookFetchResult.Fetched
            }
        }
        assertEquals(BookFetchState.Done(null), BookFetchQueue(shelf).run())
        assertEquals(500, seen.toSet().size)
        assertEquals(listOf("book500", "book1", "book499"), seen.take(3))
        assertEquals(125_000L, testScheduler.currentTime)
    }
}
