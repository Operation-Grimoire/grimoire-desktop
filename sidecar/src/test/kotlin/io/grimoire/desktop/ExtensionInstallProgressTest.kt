package io.grimoire.desktop

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Install progress and per-row failures. The artifact is not a real extension, so every install fails at verification. */
class ExtensionInstallProgressTest {
    @get:Rule val temp = TemporaryFolder()

    // The repository list decodes the key, so it must be a real Ed25519 public key (the raw 32 bytes, base64).
    private val publicKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded.takeLast(32).toByteArray()
    private val repo = RepositoryTrust("repo", "https://example.invalid/repo/index.json", Base64.getEncoder().encodeToString(publicKey))
    private val pkg = "io.grimoire.extension.en.sample"
    private val jar = ByteArray(300_000) { (it % 251).toByte() }
    private val api = HostRuntime.apiVersion.split('.').take(2).joinToString(".")

    private fun catalog(versionCode: Int = 1): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(jar).joinToString("") { "%02x".format(it) }
        val entry = JSONObject()
            .put("pkg", pkg).put("name", "Sample").put("lang", "en").put("sourceClass", "$pkg.Source")
            .put("versionCode", versionCode).put("versionName", "$versionCode.0").put("sourceVersionCode", 1).put("coreApi", api)
            .put("hostLibraries", JSONArray()).put("file", "sample.jar").put("sha256", digest).put("size", jar.size)
            .put("iconUrl", "https://example.invalid/repo/sample.png")
        return JSONObject().put("format", 1).put("repository", repo.repository).put("sequence", 1)
            .put("libraries", JSONArray()).put("extensions", JSONArray(listOf(entry))).toString().toByteArray()
    }

    /** Streams the artifact in [chunk]-byte reads, as the HTTP fetcher does. */
    private class ChunkedFetcher(private val body: ByteArray, private val chunk: Int) : ArtifactFetcher {
        override fun fetch(url: String, limit: Long) = body
        override fun fetch(url: String, limit: Long, onProgress: (Long) -> Unit): ByteArray {
            var read = 0
            while (read < body.size) {
                read = minOf(body.size, read + chunk)
                onProgress(read.toLong())
            }
            return body
        }
    }

    private fun manager(library: LocalLibrary, fetcher: ArtifactFetcher = ArtifactFetcher { _, _ -> jar }, versionCode: Int = 1) =
        ExtensionManager(library, HostRuntime.apiVersion, fetcher, listOf(repo)).also {
            library.extensionWrite { db ->
                db.execute("UPDATE extension_repositories SET catalog=?, sequence=1, index_sha256=? WHERE repository=?",
                    catalog(versionCode), "a".repeat(64), repo.repository)
            }
        }

    @Test
    fun installReportsProgressAgainstTheIndexSize() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val events = CopyOnWriteArrayList<Pair<Long, Long>>()
            val failure = runCatching { manager(library).install(repo.repository, pkg) { read, total -> events += read to total } }
            assertTrue(failure.isFailure)
            assertEquals(listOf(0L to jar.size.toLong(), jar.size.toLong() to jar.size.toLong()), events.toList())
        }
    }

    @Test
    fun chunkedDownloadsReportEachRead() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val events = CopyOnWriteArrayList<Pair<Long, Long>>()
            val fetcher = ChunkedFetcher(jar, 100_000)
            runCatching { manager(library, fetcher).install(repo.repository, pkg) { read, total -> events += read to total } }
            val total = jar.size.toLong()
            assertEquals(listOf(0L, 100_000L, 200_000L, 300_000L).map { it to total }, events.toList())
        }
    }

    @Test
    fun aFailedInstallStaysOnItsRowNotTheApp() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, HostRuntime.apiVersion, AtomicBoolean(true), manager(library))
            try {
                model.showExtensions()
                val row = withTimeout(5_000) { model.state.first { !it.busy && it.extensionRows.isNotEmpty() } }
                    .extensionRows.single { it.pkg == pkg }
                assertEquals("https://example.invalid/repo/sample.png", row.iconUrl)
                model.installExtension(row)
                val state = withTimeout(5_000) { model.state.first { s -> !s.busy && s.extensionInstalls.any { it.isFor(row) } } }
                assertNull(state.error)
                val progress = state.extensionInstalls.single()
                assertEquals(repo.repository to pkg, progress.repository to progress.pkg)
                assertNotNull(progress.error)

                // Disabling the repository drops its row, and with it the failure and its Retry.
                model.setRepositoryEnabled(repo.repository, false)
                val revoked = withTimeout(5_000) { model.state.first { !it.busy && it.extensionInstalls.isEmpty() } }
                assertTrue(revoked.extensionInstalls.isEmpty())
            } finally {
                model.close()
            }
        }
    }

    @Test
    fun updateAllKeepsEachFailureOnItsRow() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = manager(library, versionCode = 2)
            // Version 1 is installed; the catalog offers 2, so the row is an UPDATE.
            val installed = InstalledArtifact(
                ExtensionMetadata(pkg, "$pkg.Source", 1, "1.0", 1, HostRuntime.apiVersion, emptyList()),
                "Sample", "en", "b".repeat(64), null, null,
            )
            library.extensionWrite { db ->
                db.execute("INSERT INTO installed_extensions VALUES(?,?,?,?,?,?,?,?,?)",
                    pkg, repo.repository, repo.publicKey, manager.encode(installed).toString(), "b".repeat(64), null, null, null, 0L)
            }
            val model = desktopReaderModel(library, HostRuntime.apiVersion, AtomicBoolean(true), manager)
            try {
                model.showExtensions()
                val row = withTimeout(5_000) { model.state.first { !it.busy && it.extensionRows.isNotEmpty() } }
                    .extensionRows.single { it.pkg == pkg }
                assertEquals(ExtensionStatus.UPDATE, row.status)
                model.updateAllExtensions()
                val state = withTimeout(5_000) {
                    model.state.first { s -> !s.busy && s.extensionInstalls.any { it.isFor(row) && it.error != null } }
                }
                assertNull(state.error)
                assertEquals("Could not update Sample", state.extensionNotice)
                assertEquals(1, state.extensionInstalls.size)
            } finally {
                model.close()
            }
        }
    }
}
