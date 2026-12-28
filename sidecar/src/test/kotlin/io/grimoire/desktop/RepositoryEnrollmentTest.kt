package io.grimoire.desktop

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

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

    @Test fun rejectsInvalidIndexUrlsBeforeFetching() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, { _, _ -> error("Unexpected download") }, emptyList())
            for (invalid in listOf("https://user@example.org/index.json", "https://example.org/index", "ftp://example.org/i.json")) {
                val failure = assertThrows(IllegalArgumentException::class.java) { manager.check(invalid) }
                assertEquals("Expected an HTTP(S) JSON index URL", failure.message)
            }
        }
    }

    @Test fun artifactDownloadsAllowHttpAndUpgradesButNeverDowngrade() {
        // MockWebServer URLs use the bound address's canonical hostname, which varies by OS.
        val loopback = InetAddress.getLoopbackAddress()
        val cert = HeldCertificate.Builder().apply {
            for (host in setOf(loopback.canonicalHostName, "localhost", "127.0.0.1", "::1")) {
                addSubjectAlternativeName(host)
            }
        }.build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val downloads = HttpArtifactFetcher(AtomicBoolean(true),
            builder = OkHttpClient.Builder().sslSocketFactory(client.sslSocketFactory(), client.trustManager))
        assertThrows(IllegalArgumentException::class.java) { downloads.fetch("ftp://example.org/i.json", 10) }
        MockWebServer().use { http ->
            MockWebServer().use { https ->
                https.useHttps(server.sslSocketFactory(), false)
                https.start(loopback, 0)
                val plain = http.url("/index.json")
                val secure = https.url("/index.json")
                fun redirect(to: okhttp3.HttpUrl) = MockResponse().setResponseCode(301).setHeader("Location", to)
                http.enqueue(MockResponse().setBody("plain"))
                assertEquals("plain", downloads.fetch(plain.toString(), 10).decodeToString())
                http.enqueue(redirect(secure))
                https.enqueue(MockResponse().setBody("secure"))
                assertEquals("secure", downloads.fetch(plain.toString(), 10).decodeToString())
                http.enqueue(MockResponse().setBody("unsafe"))
                https.enqueue(redirect(plain))
                assertThrows(java.net.ProtocolException::class.java) { downloads.fetch(secure.toString(), 10) }
                assertEquals(2, http.requestCount)
            }
        }
    }

    @Test fun rpcPreservesTrustFieldsDuringReviewAndAfterEnrollment() {
        for (verified in listOf(false, true)) {
            LocalLibrary(temp.newFolder().toPath()).use { library ->
                val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
                val pending = manager.check(url, if (verified) key else "", "My books")
                val review = ReaderState(pendingRepository = pending).toJson { false }.getJSONObject("pendingRepository")
                manager.enroll(pending, acceptUnsigned = !verified)
                val saved = ReaderState(repositories = manager.repositoryViews()).toJson { false }
                    .getJSONArray("repositories").getJSONObject(0)
                for (repo in listOf(review, saved)) {
                    assertEquals("My books", repo.getString("name"))
                    assertEquals(verified, repo.getBoolean("verified"))
                    if (verified) assertEquals(ExtensionIndex.fingerprint(key), repo.getString("fingerprint"))
                    else assertEquals(org.json.JSONObject.NULL, repo.get("fingerprint"))
                }
            }
        }
    }

    @Test fun unsignedBuiltinIsRejectedBeforeItIsStored() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val failure = assertThrows(IllegalArgumentException::class.java) {
                ExtensionManager(library, HostRuntime.apiVersion, fetcher, listOf(OFFICIAL_REPOSITORY.copy(publicKey = "")))
            }
            assertEquals("Built-in repositories require a key", failure.message)
            assertEquals(0L, library.extensionRead { it.query("SELECT COUNT(*) FROM extension_repositories") { row -> row.getLong(1) }.single() })
        }
    }

    @Test fun staleUnsignedConfirmationsCannotReplaceAnEnrolledIdOrUrl() {
        LocalLibrary(temp.newFolder().toPath()).use { library ->
            val manager = ExtensionManager(library, HostRuntime.apiVersion, fetcher, emptyList())
            val original = manager.check(url, key)
            val duplicateId = manager.check("https://other.example.org/index.json")
            bytes = index("other")
            val duplicateUrl = manager.check(url)
            manager.enroll(original)
            val idError = assertThrows(IllegalArgumentException::class.java) {
                manager.enroll(duplicateId, acceptUnsigned = true)
            }
            assertEquals("Repository is already added", idError.message)
            val urlError = assertThrows(IllegalArgumentException::class.java) {
                manager.enroll(duplicateUrl, acceptUnsigned = true)
            }
            assertEquals("This index URL is already used", urlError.message)
            assertEquals(original.trust, manager.repositories().single().trust)
        }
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
            fun assertDuplicate(id: String, indexUrl: String) {
                bytes = index(id)
                val failure = assertThrows(IllegalArgumentException::class.java) { manager.check(indexUrl) }
                assertEquals("Repository is already added", failure.message)
            }
            assertDuplicate("community", "https://other.example.org/index.json")
            assertDuplicate("community", url)
            bytes = index("other")
            val duplicate = assertThrows(IllegalArgumentException::class.java) { manager.check(url) }
            assertEquals("This index URL is already used", duplicate.message)
            assertEquals("Could not refresh repository at example.org: The index belongs to another repository",
                manager.refresh().single())
            bytes = index(sequence = 1)
            assertEquals("Could not refresh repository at example.org: The index is older than the one already accepted",
                manager.refresh().single())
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
            assertEquals("Could not refresh repository at example.org: The index belongs to another repository",
                manager.refresh().single())
            bytes = index(sequence = 1)
            assertEquals("Could not refresh repository at example.org: The index is older than the one already accepted",
                manager.refresh().single())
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
