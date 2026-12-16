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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
        override fun read() = saved
        override fun write(payload: String) {
            if (locked) throw CloudSessionStoreException.Locked("test")
            saved = payload
        }
        override fun clear() {
            if (locked) throw CloudSessionStoreException.Locked("test")
            saved = null
        }
    }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val pending by lazy { temp.root.toPath().resolve(CloudAuthService.SIGN_OUT_PENDING) }
    private val expiredAccounts = java.util.concurrent.CopyOnWriteArrayList<String>()

    private suspend fun CoroutineScope.auth() = CloudAuthService(this, store, client, online::get,
        { opened.complete(it.toHttpUrl()) }, base.dropLast(1), { expiredAccounts += it }, pending, logged::add).also { it.restore() }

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

    private fun seed(lifetime: Long = 20) {
        store.saved = CloudCredentials("reader", "reader@example.org", "Reader", "refresh", token(), System.currentTimeMillis() / 1000 + lifetime).encode()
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
        assertEquals("expired", auth.identity.value.error)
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

    @Test fun storageFailureAfterVerifiedExchangeInstallsNothing() = runBlocking {
        val auth = auth()
        exchange(token())
        jwks()
        store.locked = true
        auth.start()
        callback(withTimeout(5000) { opened.await() })
        val identity = withTimeout(5000) { auth.identity.first { !it.signingIn } }
        assertEquals(CloudIdentity(error = "storage"), identity)
        assertNull(auth.current())
        assertNull(auth.session.value)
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
        assertTrue(expiredAccounts.isEmpty())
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
            CloudAccountRpc(auth, DesktopSync(auth, library, model, online, "test")).dispatch("signOutCloud", JSONObject())
        } finally {
            model.close()
        }
        assertNull(store.saved)
        assertEquals(CloudIdentity(), auth.identity.value)
        assertFalse(java.nio.file.Files.exists(pending))
        assertNull(auth().current())
        assertEquals(0, server.requestCount)
    }

    @Test fun accountSwitchWaitsForTheRightDialogAndExpiryRemovesTriggers() = runBlocking {
        seed()
        val rows = LibraryRows(LocalLibrary(temp.newFolder().toPath()))
        rows.save(Book(1))
        rows.exec("INSERT INTO settings(name, value) VALUES ('last_synced_account', 'previous')")
        val model = desktopReaderModel(rows.library, "1.6.0", online)
        val auth = CloudAuthService(this, store, client, online::get, endpoint = base.dropLast(1),
            expired = { DesktopSyncDatabase(rows.library).leaveAccount(it) })
        auth.restore()
        val sync = DesktopSync(auth, rows.library, model, online, "test")
        val rpc = CloudAccountRpc(auth, sync)
        val job = launch(Dispatchers.Default) { sync.run() }
        try {
            val state = withTimeout(5000) { rpc.state.first { it.has("accountMismatch") } }
            assertEquals("Reader", state.getString("name"))
            assertEquals("reader@example.org", state.getString("email"))
            assertEquals(setOf("name", "email", "syncStatus", "accountMismatch", "loading", "signingIn"), state.keySet())
            val question = state.getJSONObject("accountMismatch")
            assertEquals(setOf("novels", "importedBooks", "id"), question.keySet())
            assertEquals(1, question.getInt("novels"))
            val answer = JSONObject().put("id", "stale").put("choice", "REPLACE_LOCAL_LIBRARY")
            rpc.dispatch("resolveCloudAccountSwitch", answer)
            assertEquals(1, rows.novels().size)
            assertEquals(0, server.requestCount)
            enqueue("""{"__type":"NotAuthorizedException"}""", 400)
            answer.put("id", question.getString("id")).put("choice", "MERGE_INTO_NEW_ACCOUNT")
            rpc.dispatch("resolveCloudAccountSwitch", answer)
            withTimeout(5000) { auth.identity.first { it.error == "expired" } }
            assertNull(store.saved)
            assertEquals(1, rows.novels().size)
            assertEquals("reader", rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'"))
            assertEquals(0L, rows.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%sync_changes%'"))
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
            expired = { DesktopSyncDatabase(rows.library).leaveAccount(it) })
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
            withTimeout(5000) { auth.identity.first { it.error == "expired" } }
            assertEquals("reader", rows.text("SELECT value FROM settings WHERE name = 'last_synced_account'"))
            assertEquals(1, server.requestCount)
            assertEquals("REFRESH_TOKEN_AUTH", cognito("InitiateAuth").getString("AuthFlow"))
        } finally {
            job.cancelAndJoin()
            model.close()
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

    companion object {
        private val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        private val first = generator.generateKeyPair()
        private val second = generator.generateKeyPair()
    }
}
