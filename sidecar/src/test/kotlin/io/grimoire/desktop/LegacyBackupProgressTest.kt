package io.grimoire.desktop

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.LegacyReaderViewport
import io.grimoire.reading.anchor.ProjectedPage
import io.grimoire.reading.anchor.ReadingProjection
import io.grimoire.reading.storage.CheckpointCommand
import io.grimoire.reading.storage.CheckpointCommit
import io.grimoire.reading.storage.DownloadRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

internal fun File.androidPlaces(
    key: NovelKey, code: Int? = 10006000, name: String = "1.0.6", time: Long = 100,
    chapters: String = """{"url":"/c/1","name":"Chapter 1","readProgress":0.45,"readAnchorItemIndex":3,"readAnchorItemOffset":22}""",
): BackupContents {
    val version = code?.let { """"appVersionCode":$it,""" }.orEmpty()
    writeText("""{"version":2,${version}"appVersionName":"$name","novels":[
        {"sourceId":${key.sourceId},"url":"${key.url}","title":"First","favorite":true,
         "resumeChapterUrl":"/c/1","lastReadAt":$time,"chapters":[$chapters]}]}""")
    return readBackup(toPath())
}

class LegacyBackupProgressTest {
    @get:Rule val temp = memoryFolder()
    private val key = NovelKey(LibraryRows.SOURCE, "/n/first")
    private val chapter = ChapterKey(key, "/c/1")
    private val pages = (0..4).map { NovelPage(it, PageContent.Text("Paragraph $it")) }

    @Test fun versionBoundariesAndLocalBuilds() {
        val file = temp.newFile()
        fun check(code: Int?, name: String, anchored: Double, bare: Double) {
            val entry = file.androidPlaces(key, code, name, chapters = """
                {"url":"index","readProgress":0.45,"readAnchorItemIndex":2},
                {"url":"offset","readProgress":0.45,"readAnchorItemOffset":5},
                {"url":"zero","readProgress":0.45,"readAnchorItemIndex":0,"readAnchorItemOffset":0},
                {"url":"missing","readProgress":0.45}
            """).novels.single()
            for (url in listOf("index", "offset", "zero", "missing")) {
                val expected = if (url == "index" || url == "offset") anchored else bare
                assertEquals("$code $name $url", expected, entry.progress[url]?.fraction ?: 0.0, 0.0)
            }
        }
        check(1, "", 0.0, 0.0)
        check(10005000, "1.0.5", 0.0, 0.0)
        check(10006000, "1.0.6", 0.0, 0.0)
        check(10006368, "1.0.6-beta.368", 0.0, 0.0)
        check(10006369, "1.0.6-beta.369", 0.0, 0.45)
        check(10006414, "1.0.6-beta.414", 0.0, 0.45)
        check(10006415, "1.0.6-beta.415", 0.45, 0.45)
        check(0, "desktop-1.0", 0.45, 0.45)
        check(null, "1.0.6", 0.45, 0.45)
        check(10006000, "1.0.6-beta.410", 0.0, 0.45)
        for (suffix in listOf("beta.420", "dev", "beta.0", "beta.-1", "beta.410x")) {
            check(10006000, "1.0.6-$suffix", 0.45, 0.45)
        }
    }

    @Test fun onlyCompletionAndLocalAnchorsSurviveIncludingPrivateRereads() {
        val backup = temp.newFile().androidPlaces(key, chapters = """
            {"url":"/c/1","name":"One","readProgress":0.45,"readAnchorItemIndex":3,"readAnchorItemOffset":22},
            {"url":"done","name":"Done","read":true,"readProgress":1,"readAnchorItemIndex":5,"readAnchorItemOffset":9},
            {"url":"again","name":"Again","read":true,"firstReadAt":42,"readProgress":0.45,"readAnchorItemIndex":2},
            {"url":"private","name":"Private","read":true,"privateMark":2,"privatePlace":true,"readProgress":0.4,"readAnchorItemIndex":4},
            {"url":"bare","name":"Bare","readProgress":1}
        """)
        val out = temp.newFile().toPath()
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.restoreBackup(backup, 150)
            val book = lib.book(key)!!
            assertEquals(100L, book.lastReadAt)
            assertEquals(chapter.url, book.resumeChapterUrl)
            assertEquals(0, book.position!!.paragraph)
            assertEquals(LegacyReaderViewport(2, 0), book.resumeViewport(chapter.url, pages))
            assertNull(book.resumeViewport("bare", pages))
            assertEquals(PortableChapterProgress(0.0, 3, 22), book.portableProgress[chapter.url])
            assertEquals(PortableChapterProgress(1.0, 5, 9), book.portableProgress["done"])
            assertEquals(PortableChapterProgress(0.0, 2, null), book.portableProgress["again"])
            assertEquals(PortableChapterProgress(0.0, 4, null, privatePlace = true), book.portableProgress["private"])
            assertEquals(setOf("again", "done", "private"), book.readChapters)
            assertEquals(42L, book.firstReadAt["again"])
            assertTrue("private" in book.incognitoRead)
            assertNull(lib.chapterProgress(chapter))
            writeBackup(out, listOf(book), lib.categories(), emptyList(), "test", 200)
        }
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.restoreBackup(readBackup(out), 210)
            assertEquals(backup.novels.single().progress, lib.book(key)!!.portableProgress)
            assertNull(lib.chapterProgress(chapter))
        }
    }

    @Test fun existingReadingWinsEvenAgainstLaterSyncedExceptionsAndFinishedPlaces() = runBlocking {
        val file = temp.newFile()
        val initial = file.androidPlaces(key, code = 0, chapters = (1..5).joinToString {
            """{"url":"/c/$it","name":"Chapter $it"}"""
        })
        LocalLibrary(temp.newFolder().toPath()).use { lib ->
            lib.restoreBackup(initial, 120)
            val local = PortableChapterProgress(0.21, 1, 8, privatePlace = true)
            lib.updateBookMetadata(key) { it.copy(portableProgress = mapOf("/c/2" to local)) }
            lib.recordOpenedChapter(DesktopOpenedChapter(ChapterKey(key, "/c/3"), "First", "Chapter 3"), 130)
            lib.extensionWrite { db ->
                for (n in 4..5) db.execute("INSERT INTO chapter_progress VALUES(?,?,?,?)", key.sourceId, key.url, "/c/$n", 0.12)
            }
            val repo = DownloadRepository(DesktopDownloadDao(lib))
            repo.commit(checkNotNull(repo.claim(chapter)), pages)
            val projection = ReadingProjection.create(chapter, pages, pages.mapIndexed(::ProjectedPage))
            val session = lib.registerReadingSession(lib.readObserved(chapter).observation!!, projection.document!!) {}!!
            val anchor = projection.capture(1)!!
            assertTrue(lib.commitReadingCheckpoint(CheckpointCommand(session, 1, anchor)) {} is CheckpointCommit.Committed)
            lib.restoreBackup(file.androidPlaces(key, 10006414, time = 200, chapters = (1..5).joinToString {
                val place = if (it == 5) """"readProgress":0.9""" else """"read":true,"firstReadAt":88,"readProgress":1,"readAnchorItemIndex":3"""
                """{"url":"/c/$it","name":"Chapter $it",$place}"""
            }), 210)
            val book = lib.book(key)!!
            assertEquals(anchor, lib.readReadingCheckpoint(chapter))
            assertEquals(mapOf("/c/2" to local), book.portableProgress)
            for (n in 1..4) {
                assertTrue("/c/$n" in book.readChapters)
                assertEquals(88L, book.firstReadAt["/c/$n"])
            }
            for (n in 4..5) assertEquals(0.12, lib.chapterProgress(ChapterKey(key, "/c/$n"))!!, 0.0)
        }
    }
}
