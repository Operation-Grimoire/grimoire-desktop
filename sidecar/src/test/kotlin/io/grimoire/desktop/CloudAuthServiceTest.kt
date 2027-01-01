package io.grimoire.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncBootstrap
import io.grimoire.reading.sync.SyncRemoteException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.math.BigInteger
import java.net.ConnectException
import java.net.URI
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CloudAuthServiceTest {
    @get:Rule val server = MockWebServer()
    @get:Rule val temp = TemporaryFolder()
    private val base by lazy { server.url("/").toString() }
    private val online = AtomicBoolean(true)
    private val client by lazy { CloudAuthClient(base.dropLast(1), base, base + "jwks", online::get) }
    private val opened = CompletableDeferred<HttpUrl>()
    private val store = object : CloudSessionStore {
        @Volatile var saved: String? = null
        @Volatile var locked = false
        var writes = 0
        var timeoutAfterSave = false
        var failFirst = false
        override fun read() = saved
        override fun write(payload: String) {
            if (locked) throw CloudSessionStoreException.Locked("test")
            writes++
            if (failFirst && writes == 1) throw java.io.IOException(payload)
            saved = payload
            if (timeoutAfterSave) throw java.net.SocketTimeoutException(payload)
        }
        override fun clear() {
            if (locked) throw CloudSessionStoreException.Locked("test")
            saved = null
        }
    }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val pending by lazy { temp.root.toPath().resolve(CloudAuthService.SIGN_OUT_PENDING) }

    /** The test service's own address: what a cell on this computer answers. */
    private val here by lazy { SyncBootstrap("test-1", base, base.replaceFirst("http", "ws")) }

    /** Where `GET /v1/bootstrap` was asked, and with which token. */
    private val bootstraps = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
    @Volatile private var located: suspend () -> SyncBootstrap = { here }
    private val bootstrap: suspend (String, suspend (Boolean) -> String?) -> SyncBootstrap = { endpoint, token ->
        bootstraps += endpoint to token(false)
        located()
    }

    private suspend fun CoroutineScope.auth() = CloudAuthService(this, store, client, online::get,
        { opened.complete(it.toHttpUrl()) }, base.dropLast(1), pending, logged::add, bootstrap = bootstrap).also { it.restore() }

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun encode(text: String) = encode(text.toByteArray())
    private fun enqueue(body: String, status: Int = 200) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    private fun jwks(kid: String = "one", key: RSAPublicKey = first.public as RSAPublicKey) {
        fun unsigned(value: BigInteger) = encode(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
        enqueue("""{"keys":[{"kid":"$kid","kty":"RSA","alg":"RS256","use":"sig","n":"${unsigned(key.modulus)}","e":"${unsigned(key.publicExponent)}"}]}""")
    }

    private fun token(kid: String = "one", signing: java.security.KeyPair = first, change: JSONObject.() -> Unit = {}): String {
        val claims = JSONObject().put("iss", ISSUER).put("aud", NATIVE_CLIENT).put("sub", "reader")
            .put("token_use", "id").put("exp", System.currentTimeMillis() / 1000 + 3600).apply(change)
        val header = encode("""{"alg":"RS256","kid":"$kid"}""")
        val content = "$header.${encode(claims.toString())}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(signing.private)
            update(content.toByteArray())
        }
        return "$content.${encode(signature.sign())}"
    }

    private fun exchange(id: String) = enqueue("""{"idToken":"$id","accessToken":"unused","refreshToken":"refresh",
        "expiresIn":3600,"sub":"reader","email":"reader@example.org","name":null}""")

    private fun callback(url: HttpUrl) {
        val target = url.queryParameter("redirect_uri") + "?code=once&state=" + url.queryParameter("state")
        URI(target).toURL().openStream().use { it.readBytes() }
    }

    @Test fun browserThroughExchange() = runBlocking {
        val auth = auth()
        val id = token()
        exchange(id)
        jwks()
        auth.start()
        val url = withTimeout(5000) { opened.await() }
        assertTrue(auth.identity.value.signingIn)
        assertEquals("https://cloud.grimoireapp.org/connect", url.toString().substringBefore('?'))
        assertEquals("desktop", url.queryParameter("platform"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        val redirect = url.queryParameter("redirect_uri")!!
        assertTrue(redirect.matches(Regex("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}/callback")))
        assertTrue(url.toString().contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A"))
        callback(url)
        val identity = withTimeout(5000) { auth.identity.first { !it.signingIn } }
        assertEquals(CloudIdentity("reader@example.org"), identity)
        assertEquals(id, auth.current()!!.idToken(false))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/auth/exchange", request.path)
        assertEquals("application/json", request.getHeader("Content-Type"))
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals(3, body.length())
        assertEquals("once", body.getString("code"))
        assertEquals(redirect, body.getString("redirectUri"))
        val verifier = body.getString("codeVerifier")
        val state = url.queryParameter("state")!!
        assertNotEquals(state, verifier)
        for (value in listOf(state, verifier)) assertTrue(value.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertEquals(encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())), url.queryParameter("code_challenge"))
        assertEquals("/jwks", server.takeRequest().path)
        assertEquals(id, auth().current()!!.idToken(false))
        assertEquals(2, server.requestCount)
    }

    @Test fun cancelledAttemptCannotInstallSession() = runBlocking {
        val auth = auth()
        auth.start()
        val url = withTimeout(5000) { opened.await() }
        auth.cancel()
        // Refused, not answered with an error page: the listener is closed.
        assertThrows(ConnectException::class.java) { callback(url) }
        assertNull(store.saved)
        assertEquals(CloudIdentity(), auth.identity.value)
        assertEquals(0, server.requestCount)
    }

    @Test fun exchangeErrorsAreBoundedAndNeverRedirected() {
        for ((status, reason) in listOf(400 to "invalid_request", 400 to "invalid_grant", 403 to "access_denied",
            429 to "rate_limited", 503 to "unavailable")) {
            enqueue("""{"error":"$reason"}""", status)
            val failure = assertThrows(AuthFailure::class.java) { client.exchange("private", "secret", "local") }
            assertEquals(reason, failure.reason)
            assertNull(failure.cause)
        }
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", base + "other"))
        assertThrows(AuthFailure::class.java) { client.exchange("private", "secret", "local") }
        // Valid JSON, so that only the size limit refuses it.
        enqueue("""{"pad":"${"x".repeat(300_000)}"}""")
        assertEquals("unavailable", assertThrows(AuthFailure::class.java) { client.exchange("private", "secret", "local") }.reason)
        assertEquals(7, server.requestCount)
    }

    @Test fun onlySignedNativeIdentityForExpectedAccountIsAccepted() {
        exchange(token())
        jwks()
        val session = client.exchange("once", "verifier", "local")
        for (bad in listOf(token(signing = second), token { put("iss", "other") }, token { put("aud", "web") },
            token { put("token_use", "access") }, token { put("sub", "other") }, token { remove("sub") },
            token { put("exp", 1) })) {
            exchange(bad)
            assertThrows(AuthFailure::class.java) { client.exchange("once", "verifier", "local") }
        }
        assertEquals(9, server.requestCount)
        val swapped = token { put("sub", "other") }
        enqueue("""{"AuthenticationResult":{"IdToken":"$swapped"}}""")
        assertThrows(AuthFailure::class.java) { client.refresh(session) }
        val newId = token("two", second)
        enqueue("""{"AuthenticationResult":{"IdToken":"$newId"}}""")
        jwks("two", second.public as RSAPublicKey)
        assertEquals(newId, client.refresh(session).idToken)
        assertEquals(12, server.requestCount)
    }

    private fun seed(lifetime: Long = 20, cell: SyncBootstrap? = here) {
        store.saved = CloudCredentials("reader", "reader@example.org", "Reader", "refresh", token(), System.currentTimeMillis() / 1000 + lifetime, cell).encode()
    }

    private fun cognito(action: String): JSONObject {
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/", request.path)
        assertEquals("application/x-amz-json-1.1", request.getHeader("Content-Type"))
        assertEquals("AWSCognitoIdentityProviderService.$action", request.getHeader("X-Amz-Target"))
        return JSONObject(request.body.readUtf8()).also { assertEquals(NATIVE_CLIENT, it.getString("ClientId")) }
    }

    @Test fun concurrentRenewalAndRevokedRefreshToken() = runBlocking {
        seed()
        val auth = auth()
        val session = auth.current()!!
        val id = token { put("extra", "new") }
        server.enqueue(MockResponse().setBody("""{"AuthenticationResult":{"IdToken":"$id"}}""").setBodyDelay(100, TimeUnit.MILLISECONDS))
        jwks()
        val results = List(8) { async(start = CoroutineStart.UNDISPATCHED) { session.idToken(false) } }.awaitAll()
        assertEquals(List(8) { id }, results)
        assertEquals(2, server.requestCount)
        val body = cognito("InitiateAuth")
        assertEquals("REFRESH_TOKEN_AUTH", body.getString("AuthFlow"))
        assertEquals("refresh", body.getJSONObject("AuthParameters").getString("REFRESH_TOKEN"))
        assertEquals("/jwks", server.takeRequest().path)
        assertEquals("refresh", CloudCredentials.decode(store.saved!!).refreshToken)
        assertEquals(id, CloudCredentials.decode(store.saved!!).idToken)
        enqueue("""{"__type":"NotAuthorizedException"}""", 400)
        assertNull(session.idToken(true))
        assertNull(auth.current())
        assertNull(store.saved)
        assertEquals("disconnected", auth.identity.value.error)
    }

    @Test fun nearExpiryCredentialLossKeepsFrozenEditsAndOwnership() = runBlocking {
        seed()
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val auth = auth()
        try {
            rows.exec("INSERT INTO sync_state(id,account,deviceId,fullResync,generation) VALUES(1,'reader','dev_reader',0,1)")
            rows.exec("INSERT INTO settings VALUES('sync_endpoint',?)", base.dropLast(1))
            rows.exec("INSERT INTO sync_outbox(kind,record,edit,hlc,batch) VALUES('NOVEL','novel','edit','stamp','frozen')")
            rows.exec("INSERT INTO sync_extension_outbox(kind,record,edit,hlc,batch,automatic) VALUES('REPO','repo','edit','stamp','frozen',0)")
            enqueue("""{"__type":"NotAuthorizedException"}""", 400)
            assertNull(auth.current()!!.idToken(false))
            assertEquals("disconnected", auth.identity.value.error)
            assertEquals("dev_reader", rows.text("SELECT deviceId FROM sync_state WHERE account='reader'"))
            assertEquals(base.dropLast(1), rows.text("SELECT value FROM settings WHERE name='sync_endpoint'"))
            for (table in listOf("sync_outbox", "sync_extension_outbox")) {
                assertEquals("frozen", rows.text("SELECT batch FROM $table WHERE edit='edit'"))
            }
        } finally { rows.library.close() }
    }

    @Test fun disconnectedDeviceAfterSuccessfulRefreshCanSignInAgainWithoutLosingItsLibrary() = runBlocking {
        seed(lifetime = 3600)
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.save(Book(1, rating = 8, chapters = listOf(1)))
        val before = rows.library.saved()
        val model = desktopReaderModel(rows.library, "test", online)
        val auth = CloudAuthService(this, store, client, online::get, { opened.complete(it.toHttpUrl()) },
            base.dropLast(1), pending, logged::add, bootstrap = bootstrap)
        auth.restore()
        val refused = auth.current()!!
        val sync = DesktopSync(auth, rows.library, model, online, "test")
        val rpc = CloudAccountRpc(auth, sync)
        val denied = """{"__type":"AccessDeniedException","reason":"unauthenticated"}"""
        enqueue(denied, 403)
        enqueue("""{"AuthenticationResult":{"IdToken":"${token()}"}}""")
        jwks()
        enqueue(denied, 403)
        val job = launch(Dispatchers.Default) { sync.run() }
        try {
            val stopped = withTimeout(10_000) { rpc.state.first { it.optString("error") == "disconnected" } }
            assertFalse(stopped.has("email"))
            assertEquals("off", stopped.getString("syncStatus"))
            assertNull(store.saved)
            assertNull(auth.current())
            assertEquals(before, rows.library.saved())
            assertEquals(4, server.requestCount)
            job.cancelAndJoin()
            exchange(token())
            rpc.dispatch("startCloudSignIn", JSONObject())
            callback(withTimeout(5000) { opened.await() })
            withTimeout(5000) { auth.identity.first { it.email != null } }
            val fresh = auth.current()!!
            auth.disconnected(refused)
            assertTrue(auth.current() === fresh)
            assertNull(auth.identity.value.error)
        } finally {
            job.cancelAndJoin()
            model.close()
        }
    }

    @Test fun revokeAlwaysClearsLocalCredentials() = runBlocking {
        for (mode in listOf("online", "offline", "networkError")) {
            seed()
            online.set(mode != "offline")
            val auth = auth()
            val previous = auth.current()!!
            val count = server.requestCount
            if (mode == "networkError") server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            if (mode == "online") enqueue("{}")
            auth.end("reader")
            assertNull(store.saved)
            assertNull(auth.current())
            assertNull(previous.idToken(false))
            if (mode == "offline") assertEquals(count, server.requestCount)
            else assertEquals("refresh", cognito("RevokeToken").getString("Token"))
            if (mode == "networkError") {
                assertEquals(1, logged.size)
                assertTrue(logged.single().matches(Regex("Cloud sign-out could not revoke the session \\([a-z_]+\\)")))
            } else assertTrue(logged.isEmpty())
        }
    }

    @Test fun lateKeyringReplyIsConfirmedByReadingBack() = checkSave(true)

    @Test fun transientWriteIsRetriedOnce() = checkSave(false)

    private fun checkSave(late: Boolean) = runBlocking {
        store.timeoutAfterSave = late
        store.failFirst = !late
        val auth = auth()
        exchange(token())
        jwks()
        auth.start()
        callback(withTimeout(5000) { opened.await() })
        assertNull(withTimeout(5000) { auth.identity.first { !it.signingIn } }.error)
        assertNotNull(auth.current())
        assertEquals(if (late) 1 else 2, store.writes)
        assertFalse(logged.single().contains(checkNotNull(store.saved)))
    }

    @Test fun storageFailureKeepsOnlyATemporarySession() = runBlocking {
        val auth = auth()
        exchange(token())
        jwks()
        store.locked = true
        auth.start()
        callback(withTimeout(5000) { opened.await() })
        val identity = withTimeout(5000) { auth.identity.first { !it.signingIn } }
        assertEquals("temporary", identity.error)
        assertNotNull(auth.current())
        assertTrue(java.nio.file.Files.exists(pending))
        assertNull(store.saved)
        assertEquals(2, server.requestCount)
    }

    @Test fun transientRefreshFailureKeepsTheSession() = runBlocking {
        seed()
        val auth = auth()
        val session = auth.current()!!
        val saved = store.saved
        enqueue("""{"__type":"InternalErrorException"}""", 503)
        val failure = assertThrows(AuthFailure::class.java) { runBlocking { session.idToken(true) } }
        assertNotEquals("expired", failure.reason)
        assertSame(session, auth.current())
        assertEquals(saved, store.saved)
        assertEquals(CloudIdentity("reader@example.org", "Reader"), auth.identity.value)
        assertEquals("REFRESH_TOKEN_AUTH", cognito("InitiateAuth").getString("AuthFlow"))
    }

    @Test fun signOutWithLockedKeyringCanBeRetriedAndIsNeverRestored() = runBlocking {
        seed()
        online.set(false)
        val auth = auth()
        val saved = store.saved
        store.locked = true
        auth.end("reader")
        assertNull(auth.current())
        // Still shown, so that Sign out can be tried again.
        assertEquals(CloudIdentity("reader@example.org", "Reader", error = "clear"), auth.identity.value)
        assertEquals(saved, store.saved)
        assertTrue(java.nio.file.Files.exists(pending))

        // Starting again while the keyring stays locked restores nothing.
        val restarted = auth()
        assertNull(restarted.current())
        assertEquals("clear", restarted.identity.value.error)

        store.locked = false
        val library = LocalLibrary(temp.newFolder().toPath())
        val model = desktopReaderModel(library, "1.6.0", online)
        try {
            model.unlockHiddenShelves("1357", create = true)
            withTimeout(5_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            CloudAccountRpc(auth, DesktopSync(auth, library, model, online, "test")).dispatch("signOutCloud", JSONObject())
            assertFalse(model.state.value.hiddenShelvesUnlocked)
            assertTrue(model.state.value.accountEpoch > 0)
        } finally {
            model.close()
        }
        assertNull(store.saved)
        assertEquals(CloudIdentity(), auth.identity.value)
        assertFalse(java.nio.file.Files.exists(pending))
        assertNull(auth().current())
        assertEquals(0, server.requestCount)
    }

    @Test fun accountSwitchWaitsForTheRightDialogAndExpiryPreservesTriggers() = runBlocking {
        seed()
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.save(Book(1))
        rows.exec("INSERT INTO settings(name, value) VALUES ('last_synced_account', 'previous')")
        val model = desktopReaderModel(rows.library, "1.6.0", online)
        val auth = CloudAuthService(this, store, client, online::get, endpoint = base.dropLast(1),
            bootstrap = bootstrap)
        auth.restore()
        val sync = DesktopSync(auth, rows.library, model, online, "test")
        val rpc = CloudAccountRpc(auth, sync)
        val job = launch(Dispatchers.Default) { sync.run() }
        try {
            val state = withTimeout(5000) { rpc.state.first { it.has("accountMismatch") } }
            assertEquals("Reader", state.getString("name"))
            assertEquals("reader@example.org", state.getString("email"))
            assertEquals(setOf("name", "email", "syncStatus", "accountMismatch", "loading", "signingIn", "liveUpdatesOff"), state.keySet())
            val question = state.getJSONObject("accountMismatch")
            assertEquals(setOf("novels", "importedBooks", "id", "localExtensions"), question.keySet())
            assertEquals(1, question.getInt("novels"))
            val answer = JSONObject().put("id", "stale").put("choice", "REPLACE_LOCAL_LIBRARY")
            rpc.dispatch("resolveCloudAccountSwitch", answer)
            assertEquals(1, rows.novels().size)
            assertEquals(0, server.requestCount)
            enqueue("""{"__type":"NotAuthorizedException"}""", 400)
            answer.put("id", question.getString("id")).put("choice", "MERGE_INTO_NEW_ACCOUNT")
            rpc.dispatch("resolveCloudAccountSwitch", answer)
            withTimeout(5000) { auth.identity.first { it.error == "disconnected" } }
            assertNull(store.saved)
            assertEquals(1, rows.novels().size)
            assertEquals("reader", rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'"))
            assertTrue(rows.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%sync_changes%'")!! > 0)
            assertEquals(1, server.requestCount)
        } finally {
            job.cancelAndJoin()
            model.close()
        }
    }

    @Test fun emptyKeyringKeepsRealSchedulerAndLibraryIdle() = runBlocking {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val model = desktopReaderModel(rows.library, "1.6.0", online)
        val auth = auth()
        val sync = DesktopSync(auth, rows.library, model, online, "test")
        val job = launch(Dispatchers.Default) { sync.run() }
        try {
            val rpc = CloudAccountRpc(auth, sync)
            // Sync has seen that nobody is signed in.
            withTimeout(5000) { sync.signedOutPasses.first { it >= 1 } }
            val seen = sync.signedOutPasses.value
            rpc.dispatch("syncCloudNow", JSONObject())
            sync.focused()
            // A choice that is not open still pauses sync, which then looks again at who is signed in: after both requests.
            sync.choose(AccountSwitch("previous", "reader", 1, 0), AccountSwitchChoice.MERGE_INTO_NEW_ACCOUNT)
            withTimeout(5000) { sync.signedOutPasses.first { it > seen } }
            assertNull(auth.current())
            assertEquals("off", rpc.state.first().getString("syncStatus"))
            assertEquals(0, server.requestCount)
            assertEquals(0L, rows.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%sync_changes%'"))
        } finally {
            job.cancelAndJoin()
            model.close()
        }
    }

    @Test fun replacingNeedsConsentToWhatTheLibraryHoldsNow() = runBlocking {
        seed()
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.save(Book(1))
        rows.exec("INSERT INTO settings(name, value) VALUES ('last_synced_account', 'previous')")
        val model = desktopReaderModel(rows.library, "1.6.0", online)
        val auth = CloudAuthService(this, store, client, online::get, endpoint = base.dropLast(1),
            bootstrap = bootstrap)
        auth.restore()
        val sync = DesktopSync(auth, rows.library, model, online, "test")
        val rpc = CloudAccountRpc(auth, sync)
        val job = launch(Dispatchers.Default) { sync.run() }
        try {
            val first = withTimeout(5000) { rpc.state.first { it.has("accountMismatch") } }.getJSONObject("accountMismatch")
            assertEquals(1, first.getInt("novels"))
            // A book arrives after the user saw the question.
            rows.save(Book(2))
            rpc.dispatch("resolveCloudAccountSwitch", JSONObject().put("id", first.getString("id")).put("choice", "REPLACE_LOCAL_LIBRARY"))
            assertEquals(2, rows.novels().size)
            val asked = withTimeout(5000) {
                rpc.state.first { it.optJSONObject("accountMismatch")?.getString("id").let { id -> id != null && id != first.getString("id") } }
            }.getJSONObject("accountMismatch")
            assertEquals(2, asked.getInt("novels"))
            assertEquals(0, server.requestCount)

            // Sync now asks again too, with the counts of now.
            rows.save(Book(3))
            rpc.dispatch("syncCloudNow", JSONObject())
            val current = withTimeout(5000) {
                rpc.state.first { it.optJSONObject("accountMismatch")?.getInt("novels") == 3 }
            }.getJSONObject("accountMismatch")
            assertEquals(0, server.requestCount)

            // Confirmed for what it holds: the library goes before anything is synced.
            enqueue("""{"__type":"NotAuthorizedException"}""", 400)
            rpc.dispatch("resolveCloudAccountSwitch", JSONObject().put("id", current.getString("id")).put("choice", "REPLACE_LOCAL_LIBRARY"))
            assertTrue(rows.novels().isEmpty())
            withTimeout(5000) { auth.identity.first { it.error == "disconnected" } }
            assertEquals("reader", rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'"))
            assertEquals(1, server.requestCount)
            assertEquals("REFRESH_TOKEN_AUTH", cognito("InitiateAuth").getString("AuthFlow"))
        } finally {
            job.cancelAndJoin()
            model.close()
        }
    }

    @Test fun cloudAccountRpcProjectsPlanLimitQuotaCodeAndRecoversOnSyncNow() = runBlocking {
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        val model = desktopReaderModel(rows.library, "1.6.0", online)
        var limited = true
        val syncServer = MockWebServer()
        syncServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                limited && request.method == "PUT" && request.path.orEmpty().startsWith("/v1/devices/") ->
                    MockResponse().setResponseCode(402).setBody(
                        """{"__type":"PlanLimitException","reason":"device_limit","message":"Device limit reached."}""",
                    )
                request.method == "PUT" -> MockResponse().setBody("{}")
                request.method == "GET" && request.path == "/v1/account" -> MockResponse().setBody(
                    """{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":1},"bookLockerEnabled":true,"bookBytes":0,"bookStorageLimitBytes":5000000}}""",
                )
                request.method == "GET" -> MockResponse().setBody("""{"changes":[],"cursor":"c1","upToDate":true,"serverTime":"2026-12-01T00:00:00Z"}""")
                else -> MockResponse().setBody("""{"accepted":[],"rejected":[],"serverTime":"2026-12-01T00:00:00Z"}""")
            }
        }
        syncServer.start()
        val syncEndpoint = "http://localhost:${syncServer.port}"
        val cell = SyncBootstrap("test-1", syncEndpoint, syncEndpoint.replaceFirst("http", "ws"))
        located = { cell }
        seed(lifetime = 3600, cell = cell)
        val auth = CloudAuthService(
            this, store, client, online::get, endpoint = syncEndpoint,
            bootstrap = bootstrap,
        )
        auth.restore()
        val sync = DesktopSync(auth, rows.library, model, online, "test")
        val rpc = CloudAccountRpc(auth, sync)
        val job = launch(Dispatchers.Default) { sync.run() }
        try {
            val failed = withTimeout(5000) { rpc.state.first { it.optString("syncStatus") == "failed" } }
            assertEquals("QUOTA_EXCEEDED", failed.getString("syncError"))
            assertEquals("device_limit", failed.getString("syncQuotaCode"))
            // The refusal names the pause, so the screen never has to guess a device to remove.
            assertEquals("UNKNOWN", failed.getString("syncPause"))

            limited = false
            rpc.dispatch("syncCloudNow", JSONObject())
            val synced = withTimeout(5000) { rpc.state.first { it.optString("syncStatus") == "synced" } }
            assertFalse(synced.has("syncError"))
            assertFalse(synced.has("syncQuotaCode"))
            assertFalse(synced.has("syncPause"))
        } finally {
            job.cancelAndJoin()
            model.close()
            syncServer.shutdown()
        }
    }

    @Test fun signingOutUnregistersThisComputer() = runBlocking {
        seed(lifetime = 3600)
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.exec("INSERT INTO sync_state (id, account, deviceId, fullResync, generation) VALUES (1, 'reader', 'dev_here', 0, 0)")
        val model = desktopReaderModel(rows.library, "1.6.0", online)
        val auth = auth()
        try {
            server.enqueue(MockResponse().setResponseCode(204))
            enqueue("{}")
            CloudAccountRpc(auth, DesktopSync(auth, rows.library, model, online, "test")).dispatch("signOutCloud", JSONObject())
            val delete = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("DELETE /v1/devices/dev_here", "${delete.method} ${delete.path}")
            assertEquals("refresh", cognito("RevokeToken").getString("Token"))
            assertNull(auth.current())
            assertNull(store.saved)
            assertEquals(0L, rows.long("SELECT COUNT(*) FROM sync_state"))
        } finally {
            model.close()
        }
    }

    @Test fun accountCommandsAreBoundedAndSyncNowMerges() = runBlocking {
        val commands = CloudCommands(capacity = 2)
        val release = CompletableDeferred<Unit>()
        val ran = java.util.concurrent.CopyOnWriteArrayList<String>()
        val worker = launch(Dispatchers.Default) { commands.run() }
        try {
            val started = CompletableDeferred<Unit>()
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("signOutCloud") { started.complete(Unit); release.await(); ran += "signOut" })
            withTimeout(5000) { started.await() }
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("syncCloudNow") { ran += "sync" })
            assertEquals(CloudCommands.Submitted.MERGED, commands.submit("syncCloudNow") { ran += "sync" })
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("startCloudSignIn") { ran += "start" })
            assertEquals(CloudCommands.Submitted.BUSY, commands.submit("cancelCloudSignIn") { ran += "cancel" })
            assertEquals(CloudCommands.Submitted.MERGED, commands.submit("syncCloudNow") { ran += "sync" })
            release.complete(Unit)
            withTimeout(5000) { while (ran.size < 3) kotlinx.coroutines.yield() }
            assertEquals(listOf("signOut", "sync", "start"), ran)
            // Once the waiting one has started, another can wait behind whatever runs.
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("syncCloudNow") { ran += "sync" })
            withTimeout(5000) { while (ran.size < 4) kotlinx.coroutines.yield() }

            // A refused Sync now does not stay waiting: the next one is queued and runs.
            val blocked = CompletableDeferred<Unit>()
            val busy = CompletableDeferred<Unit>()
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("signOutCloud") { busy.complete(Unit); blocked.await() })
            withTimeout(5000) { busy.await() }
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("startCloudSignIn") { ran += "start" })
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("cancelCloudSignIn") { ran += "cancel" })
            assertEquals(CloudCommands.Submitted.BUSY, commands.submit("syncCloudNow") { ran += "lost" })
            blocked.complete(Unit)
            withTimeout(5000) { while (ran.size < 6) kotlinx.coroutines.yield() }
            assertEquals(CloudCommands.Submitted.QUEUED, commands.submit("syncCloudNow") { ran += "sync" })
            withTimeout(5000) { while (ran.size < 7) kotlinx.coroutines.yield() }
            assertEquals(listOf("signOut", "sync", "start", "sync", "start", "cancel", "sync"), ran)
        } finally {
            worker.cancelAndJoin()
        }
    }

    private val cell = SyncBootstrap("eu-west-1", "https://api.eu.example.org/", "wss://ws.eu.example.org")

    private suspend fun signIn(auth: CloudAuthService): String {
        val id = token()
        exchange(id)
        jwks()
        auth.start()
        callback(withTimeout(5000) { opened.await() })
        withTimeout(5000) { auth.identity.first { !it.signingIn } }
        return id
    }

    @Test fun signInAsksWhereTheAccountLivesAndSendsEverythingThere() = runBlocking {
        located = { cell }
        val auth = auth()
        val id = signIn(auth)
        // Asked at the default API, with the token just given.
        assertEquals(listOf(base.dropLast(1) to id), bootstraps)
        val session = auth.current()!!
        assertEquals("https://api.eu.example.org", session.endpoint)
        assertEquals("wss://ws.eu.example.org", session.wsUrl)
        // Kept with the session, so the next start goes there at once and asks nothing.
        assertEquals(cell, CloudCredentials.decode(store.saved!!).cell)
        val again = auth()
        assertEquals("https://api.eu.example.org", again.current()!!.endpoint)
        assertEquals("wss://ws.eu.example.org", again.current()!!.wsUrl)
        assertEquals(1, bootstraps.size)
        assertFalse(session.toString().contains(id))
    }

    @Test fun aBootstrapThatFailsLeavesTheDefaultApiAndIsAskedAgainLater() = runBlocking {
        located = { throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "private words") }
        val auth = auth()
        val id = signIn(auth)
        val first = auth.current()!!
        assertEquals(base.dropLast(1), first.endpoint)
        assertNull(first.wsUrl)
        assertNull(CloudCredentials.decode(store.saved!!).cell)
        assertEquals(listOf("Cloud sign-in could not find the account's cell (UNAVAILABLE)"), logged)
        // Offline asks nothing.
        online.set(false)
        auth.locate()
        assertEquals(1, bootstraps.size)
        online.set(true)
        located = { cell }
        auth.locate()
        val moved = auth.current()!!
        assertEquals("https://api.eu.example.org", moved.endpoint)
        assertEquals("wss://ws.eu.example.org", moved.wsUrl)
        assertEquals(cell, CloudCredentials.decode(store.saved!!).cell)
        // The session that sync held at the default API is over: sync starts again at the cell.
        assertNull(first.idToken(false))
        assertEquals(id, moved.idToken(false))
        assertTrue(auth.continuesEndpoint(moved, first.endpoint))
        assertFalse(auth.continuesEndpoint(moved, "https://other.example.org"))
        assertFalse(auth.continuesEndpoint(first, moved.endpoint))
        // Known now: nothing more is asked.
        auth.locate()
        assertEquals(2, bootstraps.size)
        for (line in logged) assertFalse(line.contains("private words") || line.contains(id))
    }

    @Test fun aSessionKeptBeforeCellsAsksOnceWhenItStarts() = runBlocking {
        seed(lifetime = 3600, cell = null)
        located = { cell }
        val auth = auth()
        withTimeout(5000) { auth.session.first { it?.wsUrl != null } }
        assertEquals("https://api.eu.example.org", auth.current()!!.endpoint)
        assertEquals(1, bootstraps.size)
        assertEquals(base.dropLast(1), bootstraps.single().first)
        assertEquals(cell, CloudCredentials.decode(store.saved!!).cell)
    }

    @Test fun aCellFoundAfterSignOutIsNeverInstalled() = runBlocking {
        seed(lifetime = 3600, cell = null)
        online.set(false)
        val auth = auth()
        online.set(true)
        val answer = CompletableDeferred<SyncBootstrap>()
        val asked = CompletableDeferred<Unit>()
        located = { asked.complete(Unit); answer.await() }
        val lookup = launch(Dispatchers.Default) { auth.locate() }
        withTimeout(5000) { asked.await() }
        // Signed out (offline, so no revocation is sent) while the bootstrap is in flight.
        online.set(false)
        auth.end("reader")
        answer.complete(cell)
        withTimeout(5000) { lookup.join() }
        assertNull(auth.current())
        assertNull(store.saved)
        assertTrue(logged.isEmpty())
    }

    @Test fun aCellThatCannotBeKeptIsUsedAllTheSame() = runBlocking {
        seed(lifetime = 3600, cell = null)
        online.set(false)
        val auth = auth()
        val saved = store.saved
        online.set(true)
        located = { cell }
        store.locked = true
        auth.locate()
        assertEquals("https://api.eu.example.org", auth.current()!!.endpoint)
        assertEquals("wss://ws.eu.example.org", auth.current()!!.wsUrl)
        assertEquals(saved, store.saved)
        assertEquals(listOf("Cloud sync could not keep the account's cell"), logged)
    }

    @Test fun aKeptCellThatIsNotSafeCountsAsNone() {
        val saved = JSONObject(CloudCredentials("reader", "r@example.org", null, "refresh", "id", 1, cell).encode())
        saved.getJSONObject("cell").put("apiUrl", "http://api.example.org")
        assertNull(CloudCredentials.decode(saved.toString()).cell)
        saved.remove("cell")
        assertNull(CloudCredentials.decode(saved.toString()).cell)
        assertEquals(cell, CloudCredentials.decode(CloudCredentials("reader", "r@example.org", null, "refresh", "id", 1, cell).encode()).cell)
    }

    @Test fun aRenewedTokenKeepsTheCell() = runBlocking {
        seed(cell = cell)
        val auth = auth()
        val session = auth.current()!!
        val id = token { put("extra", "new") }
        enqueue("""{"AuthenticationResult":{"IdToken":"$id"}}""")
        jwks()
        assertEquals(id, session.idToken(true))
        assertEquals(cell, CloudCredentials.decode(store.saved!!).cell)
        assertEquals("https://api.eu.example.org", session.endpoint)
        assertTrue(bootstraps.isEmpty())
    }

    @Test fun signingOutForgetsTheCellAndTheNextAccountAsksAgain() = runBlocking {
        seed(lifetime = 3600, cell = cell)
        online.set(false)
        val auth = auth()
        auth.end("reader")
        assertNull(store.saved)
        assertNull(auth.current())
        online.set(true)
        located = { here }
        signIn(auth)
        assertEquals(1, bootstraps.size)
        assertEquals(base.dropLast(1), auth.current()!!.endpoint)
        assertEquals(here, CloudCredentials.decode(store.saved!!).cell)
    }

    @Test fun bootstrapOverHttpSendsTheTokenAndRefusesAnUnsafeCell() = runBlocking {
        val ask = cellBootstrap(online::get)
        enqueue("""{"homeRegion":"us-east-1","apiUrl":"https://api.grimoireapp.org","wsUrl":"wss://ws.grimoireapp.org"}""")
        assertEquals(SyncBootstrap("us-east-1", "https://api.grimoireapp.org", "wss://ws.grimoireapp.org"), ask(base) { "id-token" })
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/v1/bootstrap", request.path)
        assertEquals("Bearer id-token", request.getHeader("Authorization"))
        enqueue("""{"homeRegion":"us-east-1","apiUrl":"http://api.example.org","wsUrl":"wss://ws.grimoireapp.org"}""")
        assertThrows(Exception::class.java) { runBlocking { ask(base) { "id-token" } } }
        online.set(false)
        val count = server.requestCount
        assertThrows(Exception::class.java) { runBlocking { ask(base) { "id-token" } } }
        assertEquals(count, server.requestCount)
    }

    companion object {
        private val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        private val first = generator.generateKeyPair()
        private val second = generator.generateKeyPair()
    }
}
