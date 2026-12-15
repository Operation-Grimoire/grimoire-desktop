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

    private fun catalog(): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(jar).joinToString("") { "%02x".format(it) }
        val entry = JSONObject()
            .put("pkg", pkg).put("name", "Sample").put("lang", "en").put("sourceClass", "$pkg.Source")
            .put("versionCode", 1).put("versionName", "1.0").put("sourceVersionCode", 1).put("coreApi", api)
            .put("hostLibraries", JSONArray()).put("file", "sample.jar").put("sha256", digest).put("size", jar.size)
            .put("iconUrl", "https://example.invalid/repo/sample.png")
        return JSONObject().put("format", 1).put("repository", repo.repository).put("sequence", 1)
            .put("libraries", JSONArray()).put("extensions", JSONArray(listOf(entry))).toString().toByteArray()
    }

    private fun manager(library: LocalLibrary) =
        ExtensionManager(library, HostRuntime.apiVersion, { _, _ -> jar }, listOf(repo)).also {
            library.extensionWrite { db ->
                db.execute("UPDATE extension_repositories SET catalog=?, sequence=1, index_sha256=? WHERE repository=?",
                    catalog(), "a".repeat(64), repo.repository)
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
    fun aFailedInstallStaysOnItsRowNotTheApp() = runBlocking {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val model = desktopReaderModel(library, HostRuntime.apiVersion, AtomicBoolean(true), manager(library))
            try {
                model.showExtensions()
                val row = withTimeout(5_000) { model.state.first { !it.busy && it.extensionRows.isNotEmpty() } }
                    .extensionRows.single { it.pkg == pkg }
                assertEquals("https://example.invalid/repo/sample.png", row.iconUrl)
                model.installExtension(row)
                val state = withTimeout(5_000) { model.state.first { !it.busy && pkg in it.extensionInstalls } }
                assertNull(state.error)
                val progress = state.extensionInstalls.getValue(pkg)
                assertNotNull(progress.error)
            } finally {
                model.close()
            }
        }
    }
}
