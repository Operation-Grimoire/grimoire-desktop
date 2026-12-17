package io.grimoire.desktop

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
