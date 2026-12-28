package io.grimoire.desktop

import io.grimoire.reading.ChapterLoader
import io.grimoire.reading.storage.LibraryRepository
import io.grimoire.reading.storage.SavedChapterRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Extension ratings and scheduled catalog checks. Installing needs a signed artifact, so these tests write the
 * repository catalogs and installed records straight into the extension tables.
 */
class ExtensionRowsTest {
    @get:Rule val temp = TemporaryFolder()

    private val owner = RepositoryTrust("owner", "https://example.invalid/owner/index.json", "owner-key")
    private val other = RepositoryTrust("other", "https://example.invalid/other/index.json", "other-key")
    private val pkg = "io.grimoire.extension.en.sample"
    private val sha = "a".repeat(64)
    // An index states the API it needs as major.minor.
    private val api = HostRuntime.apiVersion.split('.').take(2).joinToString(".")

    private fun entry(pkg: String, versionCode: Int, rating: String, sha256: String = sha) = JSONObject()
        .put("pkg", pkg).put("name", pkg.substringAfterLast('.')).put("lang", "en")
        .put("sourceClass", "$pkg.Source").put("versionCode", versionCode).put("versionName", "1.$versionCode")
        .put("sourceVersionCode", 1).put("coreApi", api).put("hostLibraries", JSONArray())
        .put("file", "${pkg.substringAfterLast('.')}.jar").put("sha256", sha256).put("size", 10)
        .put("adultContent", rating)

    private fun catalog(repository: String, vararg entries: JSONObject) = JSONObject()
        .put("format", 1).put("repository", repository).put("sequence", 1)
        .put("libraries", JSONArray()).put("extensions", JSONArray(entries.toList()))
        .toString().toByteArray()

    private fun withManager(test: (LocalLibrary, ExtensionManager) -> Unit) =
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            test(library, ExtensionManager(library, HostRuntime.apiVersion, { _, _ -> error("offline") }, listOf(owner, other)))
        }

    private fun LocalLibrary.storeCatalog(repository: String, bytes: ByteArray?) = extensionWrite { db ->
        db.execute("UPDATE extension_repositories SET catalog=?, sequence=1, index_sha256=? WHERE repository=?", bytes, sha, repository)
    }

    private fun LocalLibrary.disable(repository: String) = extensionWrite { db ->
        db.execute("UPDATE extension_repositories SET enabled=0 WHERE repository=?", repository)
    }

    private fun ExtensionManager.storeInstalled(library: LocalLibrary, rating: String?, versionCode: Int = 1, sha256: String = sha, key: String = owner.publicKey) {
        val artifact = InstalledArtifact(
            ExtensionMetadata(pkg, "$pkg.Source", versionCode, "1.$versionCode", 1, HostRuntime.apiVersion, emptyList()),
            "sample", "en", sha256, null, null, rating,
        )
        library.extensionWrite { db ->
            db.execute("INSERT INTO installed_extensions VALUES(?,?,?,?,?,?,?,?,?)",
                pkg, owner.repository, key, encode(artifact).toString(), sha256, null, null, null, 0L)
        }
    }

    private fun ExtensionManager.adultByStatus() = rows(emptyMap()).associate { "${it.pkg}:${it.status}" to it.adult }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.scheduledModel(
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        fetch: () -> Unit,
    ): ReaderModel {
        val library = LocalLibrary(temp.newFolder().toPath())
        val trust = owner.copy(publicKey = "")
        val manager = ExtensionManager(library, HostRuntime.apiVersion, { _, _ ->
            fetch()
            catalog(owner.repository, entry(pkg, 2, "NONE"))
        }, emptyList())
        library.extensionWrite { db ->
            db.execute("INSERT INTO extension_repositories(repository,index_url,public_key,enabled,builtin) VALUES(?,?,?,1,0)",
                trust.repository, trust.indexUrl, trust.publicKey)
        }
        manager.storeInstalled(library, null, key = trust.ownerKey)
        return ReaderModel(library, HostRuntime.apiVersion, AtomicBoolean(true),
            ChapterLoader(SavedChapterRepository(DesktopSavedChapterDao(library))), LibraryRepository(DesktopLibraryDao(library)),
            operationDispatcher = dispatcher, extensions = manager, startScheduler = true,
            clock = { testScheduler.currentTime })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedLaunchRetriesOnlyAfterReconnectDebounce() = runTest {
        var calls = 0
        val model = scheduledModel { if (++calls == 1) error("temporary failure") }
        try {
            runCurrent()
            assertEquals(1, calls)
            for (wait in listOf(59_000L, 1_000L)) {
                model.offline(true)
                advanceTimeBy(wait)
                model.offline(false)
                runCurrent()
                assertEquals(if (wait == 59_000L) 1 else 2, calls)
            }
            assertEquals(ExtensionStatus.UPDATE, model.state.value.extensionRows.single().status)
        } finally { model.close() }
    }

    private suspend fun TestScope.overlapLaunch(firstVisit: Boolean, fail: Boolean) = withContext(Dispatchers.IO) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val model = scheduledModel(Dispatchers.IO) {
            calls.incrementAndGet()
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            if (fail) error("temporary failure")
        }
        try {
            assertEquals(true, started.await(5, TimeUnit.SECONDS))
            assertEquals(false, model.state.value.repositories.single().refreshed)
            if (firstVisit) {
                model.showExtensions()
                assertEquals(View.EXTENSIONS, model.state.value.view)
            } else model.refreshRepositories()
            release.countDown()
            val state = withTimeout(5_000) { model.state.first { !it.busy } }
            assertEquals(1, calls.get())
            if (fail) assertEquals("Could not refresh repository at example.invalid: temporary failure", state.extensionNotice)
            else assertEquals(ExtensionStatus.UPDATE, state.extensionRows.single().status)
        } finally {
            release.countDown()
            model.close()
        }
    }

    @Test
    fun firstVisitDuringLaunchShowsRowsAndSharesFailures() = runTest {
        overlapLaunch(firstVisit = true, fail = false)
        overlapLaunch(firstVisit = true, fail = true)
    }

    @Test
    fun manualRefreshDuringLaunchReusesTheFailure() = runTest {
        overlapLaunch(firstVisit = false, fail = true)
    }

    @Test
    fun closingInterruptsAnActiveLaunchCheck() = runTest {
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val model = scheduledModel(Dispatchers.IO) {
            started.countDown()
            try { CountDownLatch(1).await(10, TimeUnit.SECONDS) }
            finally { stopped.countDown() }
        }
        // Real time for the IO dispatcher and the model's bounded shutdown.
        withContext(Dispatchers.IO) {
            try {
                assertEquals(true, started.await(5, TimeUnit.SECONDS))
                assertEquals(false, model.state.value.busy)
            } finally { model.close() }
            assertEquals(0L, stopped.count)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun launchAndPeriodicChecksPublishQuietlyAndStopOnClose() = runTest {
        var calls = 0
        val model = scheduledModel { if (++calls > 1) error("temporary failure") }
        val period = 6 * 60 * 60_000L
        try {
            runCurrent()
            val initial = model.state.value
            assertEquals(View.LIBRARY, initial.view)
            assertEquals(ExtensionStatus.UPDATE, initial.extensionRows.single().status)
            assertEquals(false, initial.busy)
            advanceTimeBy(period)
            assertEquals(1, calls)
            runCurrent()
            assertEquals(2, calls)
            assertEquals(initial.extensionRows, model.state.value.extensionRows)
            assertEquals(null, model.state.value.error)
            assertEquals(null, model.state.value.extensionNotice)
            advanceTimeBy(10 * 60_000L)
            assertEquals(2, calls)
        } finally { model.close() }
        advanceTimeBy(period * 2)
        assertEquals(2, calls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun manualRefreshResetsTheScheduledInterval() = runTest {
        var calls = 0
        val model = scheduledModel { calls++ }
        val hour = 60 * 60_000L
        try {
            advanceTimeBy(hour)
            assertEquals(1, calls)
            model.refreshRepositories()
            runCurrent()
            assertEquals(2, calls)
            advanceTimeBy(6 * hour)
            assertEquals(2, calls)
            runCurrent()
            assertEquals(3, calls)
        } finally { model.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun offlineStartupAndReconnectOnlyCheckWhenDue() = runTest {
        var calls = 0
        val model = scheduledModel { calls++ }
        try {
            model.offline(true)
            runCurrent()
            assertEquals(0, calls)
            model.offline(false)
            runCurrent()
            assertEquals(1, calls)
            model.offline(true)
            runCurrent()
            model.offline(false)
            runCurrent()
            assertEquals(1, calls)
            model.offline(true)
            advanceTimeBy(7 * 60 * 60_000L)
            assertEquals(1, calls)
            model.offline(false)
            runCurrent()
            assertEquals(2, calls)
        } finally { model.close() }
    }

    @Test
    fun repositoryControlledErrorsNeverEchoAddresses() {
        val sentinel = "https://example.org/private-sentinel/index.json"
        val item = entry(pkg, 1, "NONE")
        val inputs = listOf(catalog(sentinel, item), catalog("community", item.put("pkg", sentinel)),
            catalog("community", entry(pkg, 1, "NONE").put("file", sentinel)),
            """{"format":1,"repository":"community","sequence":"$sentinel"}""".toByteArray())
        for (input in inputs) {
            val error = assertThrows(ExtensionIndexException::class.java) { ExtensionIndex.parse(input) }
            assertTrue("private-sentinel" !in error.stackTraceToString())
            assertTrue("private-sentinel" !in formatRedactedJvmFailure(error))
            assertTrue("private-sentinel" !in safeTrace(error))
        }
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, { _, _ -> error(sentinel) },
                listOf(owner.copy(indexUrl = sentinel)))
            assertEquals(listOf("Could not refresh repository at example.org"), manager.refresh())
        }
    }

    @Test
    fun unsignedCatalogRejectsTraversalAndArtifactSubstitution() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val item = entry(pkg, 1, "NONE")
            val manager = ExtensionManager(library, HostRuntime.apiVersion, { url, _ ->
                if (url.endsWith(".json")) catalog("community", item) else ByteArray(10)
            }, emptyList())
            item.put("file", "../sample.jar")
            assertThrows(ExtensionIndexException::class.java) { manager.check(owner.indexUrl) }
            item.put("file", "sample.jar")
            manager.enroll(manager.check(owner.indexUrl), acceptUnsigned = true)
            val failure = assertThrows(java.io.IOException::class.java) { manager.install("community", pkg) }
            assertEquals("Artifact digest does not match the index", failure.message)
            assertEquals(0, manager.installed().size)
        }
    }

    @Test
    fun theStoredRatingWinsOverTheCatalog() = withManager { library, manager ->
        library.storeCatalog(owner.repository, catalog(owner.repository, entry(pkg, 1, "FULL")))
        manager.storeInstalled(library, rating = "NONE")
        assertEquals(mapOf("$pkg:INSTALLED" to false), manager.adultByStatus())
    }

    @Test
    fun aLegacyInstallFallsBackToTheOwnersCatalog() = withManager { library, manager ->
        library.storeCatalog(owner.repository, catalog(owner.repository, entry(pkg, 1, "FULL")))
        manager.storeInstalled(library, rating = null)
        assertEquals(mapOf("$pkg:INSTALLED" to true), manager.adultByStatus())
    }

    @Test
    fun aLegacyInstallIgnoresOtherRepositories() = withManager { library, manager ->
        library.storeCatalog(owner.repository, catalog(owner.repository))
        library.storeCatalog(other.repository, catalog(other.repository, entry(pkg, 1, "FULL")))
        manager.storeInstalled(library, rating = null)
        assertEquals(false, manager.adultByStatus()["$pkg:INSTALLED"])
    }

    @Test
    fun theStoredRatingSurvivesADisabledOwner() = withManager { library, manager ->
        library.storeCatalog(owner.repository, catalog(owner.repository, entry(pkg, 1, "NONE")))
        library.disable(owner.repository)
        manager.storeInstalled(library, rating = "PARTIAL")
        assertEquals(mapOf("$pkg:INSTALLED" to true), manager.adultByStatus())
    }

    @Test
    fun availableAndConflictRowsTakeTheCatalogRating() = withManager { library, manager ->
        val available = "io.grimoire.extension.en.other"
        library.storeCatalog(owner.repository, catalog(owner.repository,
            entry(pkg, 1, "FULL", sha256 = "b".repeat(64)), entry(available, 1, "PARTIAL")))
        manager.storeInstalled(library, rating = "NONE")
        assertEquals(
            mapOf("$pkg:INSTALLED" to false, "$pkg:CONFLICT" to true, "$available:AVAILABLE" to true),
            manager.adultByStatus(),
        )
    }

    @Test
    fun sourceNameResolvesFromInstalledArtifactsAndEnabledRepositoryCatalogs() = withManager { library, manager ->
        val royalPkg = "io.grimoire.extension.en.royalroad"
        val disabledPkg = "io.grimoire.extension.en.disabledsource"
        val royalEntry = entry(royalPkg, 1, "NONE").put("name", "Royal Road")
        val disabledEntry = entry(disabledPkg, 1, "NONE").put("name", "Disabled Source")
        library.storeCatalog(owner.repository, catalog(owner.repository, royalEntry))
        library.storeCatalog(other.repository, catalog(other.repository, disabledEntry))
        library.disable(other.repository)
        manager.storeInstalled(library, rating = "NONE")

        val installedId = io.grimoire.api.source.sourceIdFor(pkg)
        val royalId = io.grimoire.api.source.sourceIdFor(royalPkg)
        val disabledId = io.grimoire.api.source.sourceIdFor(disabledPkg)

        assertEquals("sample", manager.sourceName(installedId))
        assertEquals("Royal Road", manager.sourceName(royalId))
        assertEquals(null, manager.sourceName(disabledId))
        assertEquals(null, manager.sourceName(999_999L))
        val names = manager.knownSourceNames()
        assertEquals("sample", names[installedId])
        assertEquals("Royal Road", names[royalId])
        assertEquals(null, names[disabledId])

        // Serialized extensionRows include sourceId matching sourceIdFor(pkg) so BookDetailView can offer direct Install.
        val jsonRows = ReaderState(extensionRows = manager.rows(emptyMap())).toJson { false }.getJSONArray("extensionRows")
        val byPkg = (0 until jsonRows.length()).associate { i ->
            val obj = jsonRows.getJSONObject(i)
            obj.getString("pkg") to obj.getString("sourceId")
        }
        assertEquals(installedId.toString(), byPkg[pkg])
        assertEquals(royalId.toString(), byPkg[royalPkg])
    }
}
