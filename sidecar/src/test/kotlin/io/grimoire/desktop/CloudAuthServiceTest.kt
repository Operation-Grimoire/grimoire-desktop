package io.grimoire.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
        override fun read() = saved
        override fun write(payload: String) { saved = payload }
        override fun clear() { saved = null }
    }

    private suspend fun CoroutineScope.auth() = CloudAuthService(this, store, client, online::get,
        { opened.complete(it.toHttpUrl()) }, base.dropLast(1)).also { it.restore() }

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
        assertTrue(runCatching { callback(url) }.isFailure)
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
        enqueue("x".repeat(300_000))
        assertThrows(AuthFailure::class.java) { client.exchange("private", "secret", "local") }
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

    private fun seed() {
        store.saved = CloudCredentials("reader", "reader@example.org", "Reader", "refresh", token(), System.currentTimeMillis() / 1000 + 20).encode()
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
        }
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
            rpc.dispatch("syncCloudNow", JSONObject())
            sync.focused()
            delay(150)
            assertNull(auth.current())
            assertEquals("off", rpc.state.first().getString("syncStatus"))
            assertEquals(0, server.requestCount)
            assertEquals(0L, rows.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%sync_changes%'"))
        } finally {
            job.cancelAndJoin()
            model.close()
        }
    }

    companion object {
        private val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        private val first = generator.generateKeyPair()
        private val second = generator.generateKeyPair()
    }
}
