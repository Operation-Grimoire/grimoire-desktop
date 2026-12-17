package io.grimoire.desktop

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class RepositoryEnrollmentTest {
    @get:Rule val temp = TemporaryFolder()
    private val url = "https://example.org/index.json"
    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val key = Base64.getEncoder().encodeToString(pair.public.encoded.takeLast(32).toByteArray())
    private fun index(id: String = "community", sequence: Int = 2) =
        """{"format":1,"repository":"$id","sequence":$sequence,"libraries":[],"extensions":[]}""".toByteArray()

    private var bytes = index()
    private var signed = true
    private val fetcher = ArtifactFetcher { path, _ ->
        if (path.endsWith(".sig")) {
            check(signed)
            Base64.getEncoder().encode(Signature.getInstance("Ed25519").run {
                initSign(pair.private)
                update(bytes)
                sign()
            })
        } else bytes
    }

    @Test fun signedRefreshFailsClosedAndCannotBeDowngraded() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
            val wrongKey = Base64.getEncoder().encodeToString(ByteArray(32))
            assertThrows(ExtensionIndexException::class.java) { manager.check(url, wrongKey) }
            val pending = manager.check(url, key, "  ")
            assertTrue(pending.verified)
            assertNull(pending.name)
            assertEquals(ExtensionIndex.fingerprint(key), pending.fingerprint)
            manager.enroll(pending)
            assertThrows(IllegalArgumentException::class.java) { manager.check(url) }
            bytes = index("other")
            assertThrows(IllegalArgumentException::class.java) { manager.check(url) }
            assertTrue(manager.refresh().single().contains("belongs"))
            bytes = index(sequence = 1)
            assertTrue(manager.refresh().single().contains("older"))
            signed = false
            bytes = index(sequence = 3)
            assertEquals(1, manager.refresh().size)
            assertEquals(2L, manager.repositories().single().accepted?.sequence)
            assertTrue(manager.repositoryViews().single().verified)
        }
    }

    @Test fun unsignedRequiresConfirmationAndKeepsNameAndBinding() {
        val dir = temp.newFolder().toPath()
        signed = false
        LocalLibrary(dir).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
            assertThrows(IllegalArgumentException::class.java) { manager.check(url, "bad") }
            val pending = manager.check("http://example.org/index.json", " ", "  My books ")
            assertNull(pending.fingerprint)
            assertFalse(pending.verified)
            assertThrows(IllegalArgumentException::class.java) { manager.enroll(pending) }
            assertTrue(manager.repositoryViews().isEmpty())
            manager.enroll(pending, acceptUnsigned = true)
        }
        LocalLibrary(dir).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
            val view = manager.repositoryViews().single()
            assertEquals("My books", view.name)
            assertFalse(view.verified)
            assertNull(view.fingerprint)
            assertTrue(manager.refresh().isEmpty())
            bytes = index("different")
            assertTrue(manager.refresh().single().contains("belongs"))
            bytes = index(sequence = 1)
            assertTrue(manager.refresh().single().contains("older"))
        }
    }

    @Test fun unsignedInstallBelongsOnlyToItsOriginalIndexUrl() {
        val pkg = "io.grimoire.extension.queuefixture"
        val manifest = queueFixtureManifest(temp.newFolder().toPath())
        val jar = Files.readAllBytes(manifest.resolveSibling("source.jar"))
        fun catalog(version: Int) = """
            {"format":1,"repository":"community","sequence":1,"libraries":[],"extensions":[{
                "pkg":"$pkg","name":"Queue Fixture","lang":"en","sourceClass":"$pkg.QueueSource",
                "versionCode":$version,"versionName":"$version.0","sourceVersionCode":1,"coreApi":"1.6","hostLibraries":[],
                "file":"source.jar","sha256":"${sha256(jar)}","size":${jar.size}
            }]}
        """.trimIndent().toByteArray()
        val other = "https://other.example.org/index.json"
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, { path, _ ->
                when (path) {
                    url -> catalog(1)
                    other -> catalog(2)
                    "https://example.org/source.jar" -> jar
                    else -> error("Unexpected download: $path")
                }
            }, emptyList())
            manager.enroll(manager.check(url), acceptUnsigned = true)
            manager.install("community", pkg).close()
            assertEquals("unsigned:$url", manager.installed().single().key)
            manager.removeRepository("community")

            val replacement = manager.check(other)
            assertNotNull(replacement.warning)
            manager.enroll(replacement, acceptUnsigned = true)
            val (loaded, failures) = manager.loadInstalled()
            loaded.values.forEach { it.close() }
            assertTrue(loaded.isEmpty())
            assertTrue(pkg in failures)
            assertEquals(ExtensionStatus.UNAVAILABLE, manager.rows(failures).single().status)
            assertThrows(IllegalArgumentException::class.java) { manager.install("community", pkg) }

            manager.removeRepository("community")
            val original = manager.check(url)
            assertNull(original.warning)
            manager.enroll(original, acceptUnsigned = true)
            val (restored, errors) = manager.loadInstalled()
            restored.values.forEach { it.close() }
            assertTrue(errors.isEmpty())
            assertEquals(setOf(pkg), restored.keys)
        }
    }

    @Test fun migrationPreservesSignedRows() {
        val dir = temp.newFolder().toPath()
        LocalLibrary(dir).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
            manager.enroll(manager.check(url, key))
            library.extensionWrite {
                it.execute("ALTER TABLE extension_repositories DROP COLUMN name")
                it.execute("PRAGMA user_version=14")
            }
        }
        LocalLibrary(dir).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
            val view = manager.repositoryViews().single()
            assertNull(view.name)
            assertTrue(view.verified && view.refreshed)
            assertEquals(ExtensionIndex.fingerprint(key), view.fingerprint)
        }
    }
}
