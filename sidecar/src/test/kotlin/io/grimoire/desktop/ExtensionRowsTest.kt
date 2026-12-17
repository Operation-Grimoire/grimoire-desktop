package io.grimoire.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The 18+ flag on extension rows. Installing needs a signed artifact, so these tests write the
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

    private fun ExtensionManager.storeInstalled(library: LocalLibrary, rating: String?, versionCode: Int = 1, sha256: String = sha) {
        val artifact = InstalledArtifact(
            ExtensionMetadata(pkg, "$pkg.Source", versionCode, "1.$versionCode", 1, HostRuntime.apiVersion, emptyList()),
            "sample", "en", sha256, null, null, rating,
        )
        library.extensionWrite { db ->
            db.execute("INSERT INTO installed_extensions VALUES(?,?,?,?,?,?,?,?,?)",
                pkg, owner.repository, owner.publicKey, encode(artifact).toString(), sha256, null, null, null, 0L)
        }
    }

    private fun ExtensionManager.adultByStatus() = rows(emptyMap()).associate { "${it.pkg}:${it.status}" to it.adult }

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
            assertEquals("sample.jar: digest does not match the index", failure.message)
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
}
