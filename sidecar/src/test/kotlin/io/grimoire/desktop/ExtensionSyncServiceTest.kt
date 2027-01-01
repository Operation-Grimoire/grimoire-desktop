package io.grimoire.desktop

import io.grimoire.reading.ChapterKey
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Real SQLite stores and Cloud HTTP. Only the independent extension publisher is a fixture. */
class ExtensionSyncServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private val flags = "packing,chapterMarks,pushCursor,blocks,actions,extensions"
    private val url = "https://catalog.example.org/public/jar-index.json"
    private val repo = "io.grimoire.test"
    private val pkg = CONFIG_FIXTURE_PKG
    private val signing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val key = Base64.getEncoder().encodeToString(signing.public.encoded.takeLast(32).toByteArray())
    private val jar by lazy {
        val dir = temp.newFolder().toPath()
        configurableFixtureManifest(dir)
        Files.readAllBytes(dir.resolve("source.jar"))
    }
    private fun catalog(id: String = repo) = JSONObject().put("format", 1).put("repository", id)
        .put("sequence", 1).put("libraries", JSONArray()).put("extensions", JSONArray().put(JSONObject()
            .put("pkg", pkg).put("iconUrl", "https://catalog.example.org/icon.png")
            .put("name", "Config Fixture").put("lang", "en").put("sourceClass", "$pkg.ConfigSource")
            .put("versionCode", 1).put("versionName", "1.0").put("sourceVersionCode", 1).put("coreApi", "1.6")
            .put("hostLibraries", JSONArray()).put("file", "source.jar").put("sha256", sha256(jar)).put("size", jar.size)))
        .toString().toByteArray()

    private inner class Device(service: LocalSyncService? = null) : LibraryRows(LocalLibrary(temp.newFolder().toPath())), AutoCloseable {
        var requests = 0
        var refreshed = 0
        var disconnected = false
        var fetches = 0
        val downloads = mutableListOf<String>()
        private val session = object : SyncSession {
            override val accountId = "reader"
            override val endpoint = service?.endpoint ?: "https://sync.example.org"
            override suspend fun idToken(forceRefresh: Boolean): String {
                requests++
                if (forceRefresh) refreshed++
                return if (disconnected) "signed-out" else checkNotNull(service).token
            }
        }
        private val accounts = object : SyncAccounts {
            override val session = MutableStateFlow<SyncSession?>(this@Device.session)
            override suspend fun end(accountId: String) { session.value = null }
        }
        val manager = ExtensionManager(library, HostRuntime.apiVersion, ArtifactFetcher { address, _ ->
            fetches++
            downloads += address
            when (address) {
                url -> catalog()
                "$url.sig" -> Base64.getEncoder().encode(Signature.getInstance("Ed25519").run {
                    initSign(signing.private)
                    update(catalog())
                    sign()
                })
                else -> jar
            }
        }, listOf(OFFICIAL_REPOSITORY))
        val online = AtomicBoolean(true)
        val model = desktopReaderModel(library, HostRuntime.apiVersion, online, manager)
        val desktop = DesktopSync(accounts, library, model, online, "1.0")
        val ext = desktop.extensions
        val client = DesktopSyncClient(library, session, syncDevice("1.0"), online::get, extensions = ext)
        val store = SqlSyncStore(DesktopSyncDatabase(library))
        suspend fun sync() = client.sync().also { assertEquals(0, it.rejected) }
        suspend fun start() { client.start(); sync() }
        suspend fun reauthenticate() {
            disconnected = false
            val fresh = object : SyncSession by session {}
            accounts.session.value = fresh
            DesktopSyncClient(library, fresh, syncDevice("1.0"), online::get, extensions = ext).use { renewed ->
                try {
                    renewed.start()
                    renewed.sync()
                    renewed.sync()
                    assertEquals(url, renewed.account.listAllExtensions().repos.single().desktop?.indexUrl)
                } finally {
                    renewed.stop()
                }
            }
        }
        fun add() = manager.enroll(manager.check(url, key, "Example"))
        fun rows() = ext.offers.json()?.getJSONArray("offers")
        fun offer() = checkNotNull(rows()).getJSONObject(0)
        fun token() = offer().getString("token")
        override fun close() {
            runBlocking { client.stop(); client.close(); model.close() }
        }
    }

    private fun live(features: String = flags, database: java.io.File? = null, block: suspend CoroutineScope.(LocalSyncService) -> Unit) {
        assumeTrue(LocalSyncService.binary != null)
        LocalSyncService.start(features, database).use { service -> runBlocking { withTimeout(40_000) { block(service) } } }
    }

    @Test fun lockedLibraryStillShowsIncomingOfferAndReviewWithoutInstalling() = runBlocking {
        Device().use { device ->
            with(device) {
                client.start()
                library.storeLegacyHiddenShelfPin("123456")
                val shelf = category("Private shelf", hidden = true)
                save(Book(1, category = shelf, name = "Private title"))
                val id = (SyncRepoUrls.classify(url) as SyncRepoUrl.Eligible).repoId
                val stamp = Hlc(1_700_000_000_000, 0, "dev_remote")
                store.transaction {
                    val state = SyncState("reader", "dev_local", cursor = "c", fullResync = false,
                        features = SyncFeatures(extensions = true))
                    saveState(state)
                    put(SyncRecord.Repo(id, true, "Example", desktop = DesktopRepoTarget(url, key), seq = 1, hlc = stamp), state.generation)
                    put(SyncRecord.Source(checkNotNull(SyncRepoUrls.sourceIdForPackage(pkg)), pkg, true,
                        seq = 2, hlc = stamp, repoId = id, name = "Sample", lang = "en"), state.generation)
                }
                ext.afterPull(ext.active!!.engine, SyncReport(completedPull = true))
                fun checkPrivacy() {
                    val visible = model.clientState(model.state.value.copy(view = View.EXTENSIONS,
                        library = library.saved(), categories = library.categories(), hiddenShelfPinConfigured = true))
                    assertTrue(visible.hasHiddenShelves && visible.hiddenShelfPinConfigured && !visible.hiddenShelvesUnlocked)
                    assertTrue(visible.library.isEmpty() && visible.categories.isEmpty())
                    assertTrue(manager.installed().isEmpty())
                    assertTrue(manager.repositories().all { it.builtin })
                }
                checkPrivacy()
                val handle = token()
                assertEquals("Example", offer().getString("name"))
                assertEquals("Sample", offer().getJSONArray("extensions").getJSONObject(0).getString("name"))
                assertTrue(runCatching { ext.offers.accept(handle, setOf(pkg)) }.isFailure)
                assertEquals(0, fetches)
                ext.offers.review(handle)
                assertTrue(offer().getBoolean("reviewed"))
                checkPrivacy()
                ext.offers.dismiss(handle)
                val dismissed = checkNotNull(ext.offers.json())
                assertEquals(1, dismissed.getInt("hiddenCount"))
                ext.offers.restore(dismissed.getString("restoreToken"))
                assertFalse(offer().getBoolean("reviewed"))
                checkPrivacy()
            }
        }
    }

    @Test fun signedRepoReviewInstallDeclineAndNonDestructiveRemoval() = live { service ->
        Device(service).use { a -> Device(service).use { b ->
            a.start()
            b.start()
            a.add()
            a.sync()
            b.sync()
            assertFalse(b.offer().getBoolean("alreadyEnrolled"))
            assertEquals(0, b.fetches)
            val review = b.token()
            assertTrue(runCatching { b.ext.offers.accept(review, emptySet()) }.isFailure)
            b.ext.offers.review(review)
            assertEquals(desktopKeyFingerprint(key), b.offer().getString("fingerprint"))
            assertEquals(1, b.manager.repositories().size)
            b.ext.offers.accept(review, emptySet())
            assertEquals(2, b.manager.repositories().size)
            a.manager.install(repo, pkg).close()
            a.sync()
            b.sync()
            val alias = url.replace("public", "%70ublic")
            b.exec("UPDATE extension_repositories SET index_url=? WHERE repository=?", alias, repo)
            assertTrue(b.offer().getBoolean("alreadyEnrolled"))
            assertEquals("catalog.example.org", b.offer().getString("host"))
            b.ext.offers.accept(b.token(), setOf(pkg)).single().close()
            assertEquals(url.substringBeforeLast('/') + "/source.jar", b.downloads.last())
            assertEquals(alias, b.manager.repositories().single { !it.builtin }.trust.indexUrl)
            Device(service).use { c ->
                c.start()
                val incoming = c.token()
                c.library.storeLegacyHiddenShelfPin("135790")
                assertEquals(incoming, c.token())
                assertEquals(0, c.fetches)
                c.ext.offers.dismiss(c.token())
                c.sync()
                assertEquals(0, c.rows()!!.length())
                assertEquals(1L, c.long("SELECT COUNT(*) FROM local_extension_dismissals"))
                c.client.stop()
                val job = launch(Dispatchers.IO) { c.desktop.run() }
                try {
                    c.desktop.status.first { it is SyncStatus.Synced }
                    assertEquals(0, c.rows()!!.length())
                    c.ext.offers.restore(c.ext.offers.json()!!.getString("restoreToken"))
                    assertEquals(1, c.rows()!!.length())
                } finally { job.cancelAndJoin() }
            }
            Device(service).use { d ->
                d.start()
                d.exec("UPDATE extension_repositories SET catalog=? WHERE builtin=1", catalog(OFFICIAL_REPOSITORY.repository))
                assertTrue(d.offer().getBoolean("official"))
                assertEquals("https://catalog.example.org/icon.png", d.offer().getJSONArray("extensions").getJSONObject(0).getString("iconUrl"))
                d.ext.offers.dismiss(d.token())
                d.sync()
                assertFalse(d.offer().getBoolean("official"))
                a.manager.remove(pkg)
                a.sync()
                d.sync()
                assertEquals(0, d.offer().getJSONArray("extensions").length())
                b.sync()
                assertEquals(pkg, b.manager.installed().single().pkg)
            }
        } }
    }

    @Test fun removingAnExtensionSuppressesItEvenWhenExplicitDismissalsAreRestored() = live { service ->
        Device(service).use { a -> Device(service).use { b ->
            a.start()
            b.start()
            a.add()
            a.manager.install(repo, pkg).close()
            a.sync()
            b.add()
            b.sync()
            b.ext.offers.accept(b.token(), setOf(pkg)).single().close()
            b.manager.remove(pkg)
            // The other device still offers this package. Removing it here must be enough.
            assertNull(b.ext.offers.json())
            b.manager.removeRepository(repo)
            assertNull(b.ext.offers.json())
            b.library.extensionWrite { db ->
                // A single offer from an enrolled repository can list several packages.
                val sql = JdbcSyncSql(db)
                sql.dismiss("source", "another", "group")
                sql.dismiss("source", "third", "group")
            }
            val dismissed = checkNotNull(b.ext.offers.json())
            assertEquals(1, dismissed.getInt("hiddenCount"))
            b.ext.offers.restore(dismissed.getString("restoreToken"))
            assertNull(b.ext.offers.json())
            b.add()
            assertNull(b.ext.offers.json())
        } }
    }

    @Test fun unavailableExtensionOnlyShowsANoteAlongsideAnOffer() = live { service ->
        Device(service).use { a -> Device(service).use { b ->
            a.start()
            b.start()
            a.add()
            a.manager.install(repo, pkg).close()
            a.sync()
            b.add()
            b.sync()
            val missing = "io.grimoire.extension.missing"
            val id = (SyncRepoUrls.classify(url) as SyncRepoUrl.Eligible).repoId
            b.store.transaction {
                put(SyncRecord.Source(checkNotNull(SyncRepoUrls.sourceIdForPackage(missing)), missing, true,
                    seq = 3, hlc = Hlc(1_700_000_000_000, 0, "dev_remote"), repoId = id), state()!!.generation)
            }
            val note = checkNotNull(b.ext.offers.json())
            assertEquals(1, note.getJSONArray("offers").length())
            assertEquals(1, note.getInt("unavailableOnDesktopCount"))

            val empty = JSONObject(String(catalog())).put("extensions", JSONArray()).toString().toByteArray()
            b.exec("UPDATE extension_repositories SET catalog=? WHERE repository=?", empty, repo)
            assertNull(b.ext.offers.json())
            b.exec("UPDATE extension_repositories SET catalog=? WHERE repository=?", catalog(), repo)
            b.desktop.setExtensions(false, false)
            assertNull(b.ext.offers.json())
        } }
    }

    @Test fun bulkActionAndSubsequentSingleReachAnotherInstall() = live { service ->
        Device(service).use { a -> Device(service).use { b ->
            val novel = a.save(Book(1, chapters = (1..50).toList()))
            b.save(Book(1, chapters = (1..50).toList()))
            a.start()
            b.start()
            val keys = (1..50).map { ChapterKey(novel, "/c/$it") }
            a.library.markChapters(keys, true, System.currentTimeMillis())
            assertTrue(a.store.transaction { queued(0, 100) }.any { it.edit is SyncEdit.PutChapterMarks })
            a.library.markChapters(listOf(keys.last()), false, System.currentTimeMillis())
            a.sync()
            b.sync()
            assertEquals(keys.dropLast(1).map { it.url }.toSet(), b.library.book(novel)!!.readChapters)
            a.library.markChapters(keys.dropLast(1), false, System.currentTimeMillis(), asked = keys)
            val queued = a.store.transaction { queued(0,100) }.single { it.edit is SyncEdit.PutChapterMarks }
            assertNotNull(queued.requestEpoch)
            assertNotNull(queued.unchangedIndices)
            a.sync()
            b.sync()
            assertTrue(b.library.book(novel)!!.readChapters.isEmpty())
        } }
    }

    @Test fun upgradeWaitsForCurrentCapabilityAndCannotBeConsumedAfterWithdrawal() = live { service ->
        Device(service).use { a ->
            a.exec("INSERT INTO settings VALUES('extension_sync','ask')")
            a.client.start()
            suspend fun accountState() = JSONObject().also { a.ext.accountJson(it) }
            assertFalse(accountState().getBoolean("extensionSyncAvailable"))
            a.desktop.setExtensions(true, true)
            assertEquals("ask", a.ext.active!!.preference)
            a.sync()
            val prompt = accountState().getString("extensionPromptId")
            assertTrue(accountState().getBoolean("extensionSyncAvailable"))
            a.store.transaction { saveState(state()!!.let { it.copy(features = it.features.copy(extensions = false)) }) }
            a.ext.afterPull(a.ext.active!!.engine, SyncReport(completedPull = true))
            assertFalse(accountState().getBoolean("extensionSyncAvailable"))
            assertFalse(accountState().has("extensionSyncUpgradePrompt"))
            a.ext.promptVisible(prompt, true)
            a.ext.closePrompt()
            assertEquals("ask", a.ext.active!!.preference)
        }
    }

    @Test fun signingKeyPrefillSurvivesLockButIsBoundToCurrentOffer() = live { service ->
        Device(service).use { a -> Device(service).use { b ->
            a.start()
            b.start()
            a.add()
            a.sync()
            b.sync()
            val token = b.token()
            b.ext.offers.review(token)
            val preview = b.manager.check(url, key) { b.ext.offers.verifyPrefill(token, url) }.copy(offerToken = token)
            b.library.storeLegacyHiddenShelfPin("135790")
            b.ext.offers.verifyPrefill(token, url)
            assertEquals(token, b.token())
            a.manager.removeRepository(repo)
            a.sync()
            b.sync()
            assertTrue(runCatching { b.ext.offers.verifyPrefill(token, url) }.isFailure)
            assertTrue(runCatching { b.manager.enroll(preview) }.isFailure)
            b.add()
        } }
    }

    @Test fun delayedOffActionCannotGainATicketAndAliasesShareOneParent() = live { service ->
        Device(service).use { a ->
            a.start()
            assertTrue(runCatching { a.manager.check("\u00a0$url") }.isFailure)
            assertEquals(0, a.fetches)
            a.desktop.setExtensions(false, false)
            val ticket = a.ext.Action(1)
            val pending = a.manager.check(url, key)
            a.desktop.setExtensions(true, false)
            a.manager.enroll(pending, action = ticket)
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_extension_outbox"))
            a.sync()
            a.sync()
            val alias = pending.copy(trust = pending.trust.copy(repository = "alias", indexUrl = url.replace("public", "%70ublic")))
            assertEquals(pending.trust.syncId(), alias.trust.syncId())
            a.manager.enroll(alias)
            a.sync()
            a.manager.removeRepository(repo)
            a.sync()
            assertTrue(a.client.account.listAllExtensions().repos.single().added)
            a.manager.removeRepository("alias")
            a.sync()
            assertTrue(a.client.account.listAllExtensions().repos.none { it.added })
        }
    }

    @Test fun disabledServiceDoesNotSendOrOffer() = live("packing,chapterMarks,blocks") { service ->
        Device(service).use { a ->
            a.start()
            a.add()
            a.sync()
            assertTrue(a.client.account.listAllExtensions().repos.isEmpty())
            assertNull(a.rows())
            assertFalse(a.ext.actionable())
        }
    }

    @Test fun extensionOnlyMergeUploads() = choice(replace = false)
    @Test fun extensionOnlyReplaceSurvivesRestart() = choice(replace = true)

    private fun choice(replace: Boolean) = live { service ->
        Device(service).use { a ->
            a.add()
            a.exec("INSERT INTO settings VALUES('last_synced_account','prior')")
            val choice = runCatching { a.client.start() }.exceptionOrNull() as AccountChoiceRequiredException
            assertEquals(0, choice.switch.novels)
            assertEquals(0, a.requests)
            DesktopSyncDatabase(a.library).transaction {
                if (replace) LibraryAccount(it).replaceLibrary("reader") else LibraryAccount(it).claim("reader")
            }
            a.start()
            a.sync()
            assertEquals(2, a.manager.repositories().size)
            if (replace) {
                assertTrue(a.client.account.listAllExtensions().repos.isEmpty())
                a.client.stop()
                val job = launch(Dispatchers.IO) { a.desktop.run() }
                try {
                    a.desktop.status.first { it is SyncStatus.Synced }
                    assertTrue(a.client.account.listAllExtensions().repos.isEmpty())
                    a.desktop.setExtensions(false, false)
                    a.desktop.setExtensions(true, false)
                    a.desktop.syncNow()
                    while (a.client.account.listAllExtensions().repos.isEmpty()) delay(100)
                    a.manager.removeRepository(repo)
                    a.desktop.syncNow()
                    while (a.client.account.listAllExtensions().repos.any { it.added }) delay(100)
                } finally { job.cancelAndJoin() }
            } else {
                assertTrue(a.store.transaction { state()!!.extensionsSeeded })
                assertEquals(url, a.client.account.listAllExtensions().repos.single().desktop?.indexUrl)
            }
        }
    }

    @Test fun upgradeWaitsForAnAnswerAndKeepsOffAcrossRestart() = live { service ->
        Device(service).use { a ->
            a.exec("INSERT INTO settings VALUES('extension_sync','ask')")
            a.start()
            a.add()
            a.sync()
            assertFalse(a.ext.active!!.enabled)
            assertTrue(JSONObject().also { a.ext.accountJson(it) }.getBoolean("extensionSyncUpgradePrompt"))
            assertTrue(a.client.account.listAllExtensions().repos.isEmpty())
            val prompt = JSONObject().also { a.ext.accountJson(it) }.getString("extensionPromptId")
            a.ext.closePrompt()
            assertEquals("ask", a.ext.active!!.preference)
            a.ext.promptVisible("another account", true)
            a.ext.closePrompt()
            assertEquals("ask", a.ext.active!!.preference)
            a.ext.promptVisible(prompt, true)
            a.ext.closePrompt()
            assertEquals("off", a.ext.active!!.preference)
            a.client.stop()
            val job = launch(Dispatchers.IO) { a.desktop.run() }
            try {
                a.desktop.status.first { it is SyncStatus.Synced }
                assertFalse(JSONObject().also { a.ext.accountJson(it) }.getBoolean("extensionSyncUpgradePrompt"))
                assertTrue(a.client.account.listAllExtensions().repos.isEmpty())
                a.desktop.setExtensions(true, false)
                a.desktop.syncNow()
                while (a.client.account.listAllExtensions().repos.isEmpty()) delay(100)
            } finally { job.cancelAndJoin() }
        }
    }

    private suspend fun CoroutineScope.halt(device: Device, expected: RemoteFailure) {
        val job = launch(Dispatchers.IO) { device.desktop.run() }
        try {
            val status = device.desktop.status.first { it is SyncStatus.Failed || it == SyncStatus.Off && device.refreshed > 0 }
            if (expected == RemoteFailure.QUOTA_EXCEEDED) {
                assertEquals("devices", (status as SyncStatus.Failed).failure.quotaCode)
                assertNull(status.retryInMillis)
            } else {
                assertEquals(1, device.refreshed)
                while (device.desktop.currentAccount() != null) delay(10)
            }
            val requests = device.requests
            repeat(3) { device.desktop.finish() }
            device.desktop.focused()
            device.desktop.networkReturned()
            delay(350)
            // Coming back to the window of an account whose plan ended reads the account once, and sends nothing.
            if (expected == RemoteFailure.QUOTA_EXCEEDED) assertTrue(device.requests - requests <= 1) else assertEquals(requests, device.requests)
            assertTrue(device.long("SELECT COUNT(*) FROM sync_outbox")!! > 0)
            assertTrue(device.long("SELECT COUNT(*) FROM sync_extension_outbox")!! > 0)
        } finally { job.cancelAndJoin() }
    }

    @Test fun pausedAccountHaltsBothQueues() {
        val db = temp.newFile()
        live(database = db) { service ->
            Device(service).use { a ->
                a.start()
                // Even the local free plan starts with an active trial. Expire that
                // trial in this test's isolated Dynamo emulator before the next request.
                java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { cloud ->
                    assertEquals(1, cloud.createStatement().executeUpdate("""
                        UPDATE LocalAccounts SET item_json=json_set(item_json,'$.currentPeriodEnd.N','1',
                            '$.plan.S','free','$.billingStatus.S','canceled')
                    """))
                }
                a.add()
                a.save(Book(1))
                a.client.stop()
                halt(a, RemoteFailure.QUOTA_EXCEEDED)
            }
        }
    }

    @Test fun disconnectHaltsBothQueues() = live { service ->
        Device(service).use { a ->
            a.start()
            val deviceId = a.client.deviceId()!!
            a.client.account.deleteDevice(deviceId)
            // The local issuer omits auth_time, iat and origin_jti, so deleting the
            // device alone permits re-registration. Expire the fixture sign-in as
            // well to exercise the service's real 403 unauthenticated response.
            a.disconnected = true
            a.add()
            a.save(Book(1))
            a.client.stop()
            halt(a, RemoteFailure.SIGNED_OUT)
            a.reauthenticate()
            assertEquals(deviceId, a.client.deviceId())
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_outbox"))
            assertEquals(0L, a.long("SELECT COUNT(*) FROM sync_extension_outbox"))
            Device(service).use { peer ->
                peer.start()
                assertEquals(1, peer.library.saved().size)
                assertEquals(1, peer.rows()!!.length())
            }
        }
    }
}
