package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal data class CloudIdentity(
    val email: String? = null,
    val name: String? = null,
    val signingIn: Boolean = false,
    val error: String? = null,
    val loading: Boolean = false,
)

/** Only called with a locally constructed connect URL. No shell or inherited output streams. */
private fun openBrowser(url: String) {
    val os = System.getProperty("os.name")
    val command = when {
        os.startsWith("Windows") -> listOf("rundll32.exe", "url.dll,FileProtocolHandler", url)
        os.startsWith("Mac") -> listOf("open", url)
        else -> listOf("xdg-open", url)
    }
    ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start().outputStream.close()
}

internal class CloudAuthService(
    private val scope: CoroutineScope,
    private val store: CloudSessionStore,
    private val client: CloudAuthClient,
    private val online: () -> Boolean,
    private val browser: (String) -> Unit = ::openBrowser,
    private val endpoint: String = CLOUD_API,
    private val expired: suspend (String) -> Unit = {},
) : SyncAccounts {
    private val lock = Mutex()
    private val signedIn = MutableStateFlow<SyncSession?>(null)
    override val session = signedIn.asStateFlow()
    private val shown = MutableStateFlow(CloudIdentity(loading = true))
    val identity = shown.asStateFlow()
    private var pending: Job? = null
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private fun nonce() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    suspend fun restore() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!shown.value.loading) return@withLock
            try {
                val saved = store.read()
                if (saved == null) shown.value = CloudIdentity() else install(CloudCredentials.decode(saved))
            } catch (_: Exception) {
                shown.value = CloudIdentity(error = "restore")
            }
        }
    }

    suspend fun start() = lock.withLock {
        if (shown.value.loading || signedIn.value != null || pending != null) return@withLock
        if (!online()) {
            shown.value = CloudIdentity(error = "offline")
            return@withLock
        }
        shown.value = CloudIdentity(signingIn = true)
        pending = scope.launch(Dispatchers.IO) {
            val result = try {
                authorize()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lock.withLock {
                    ensureActive()
                    pending = null
                    shown.value = CloudIdentity(error = (failure as? AuthFailure)?.reason ?: "browser")
                }
                return@launch
            }
            lock.withLock {
                ensureActive()
                pending = null
                try {
                    store.write(result.encode())
                    install(result)
                } catch (_: Exception) {
                    shown.value = CloudIdentity(error = "storage")
                }
            }
        }
    }

    private suspend fun authorize(): CloudCredentials {
        val verifier: String
        val redirect: String
        val code = LoopbackAuthServer.signIn().use { listener ->
            val state = nonce()
            listener.expect(state)
            verifier = nonce()
            redirect = listener.redirectUri
            val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
            currentCoroutineContext().ensureActive()
            browser("https://cloud.grimoireapp.org/connect?platform=desktop&redirect_uri=" +
                URLEncoder.encode(redirect, Charsets.UTF_8) + "&state=$state&code_challenge=$challenge&code_challenge_method=S256")
            val callback = listener.await() ?: throw AuthFailure("timeout")
            if (callback !is SignInCallback.Authorized || callback.state != state) throw AuthFailure("access_denied")
            callback.code
        }
        currentCoroutineContext().ensureActive()
        return client.exchange(code, verifier, redirect)
    }

    suspend fun cancel() {
        val job = lock.withLock {
            val attempt = pending ?: return
            attempt.cancel()
            pending = null
            shown.value = CloudIdentity()
            attempt
        }
        job.join()
    }

    private fun install(credentials: CloudCredentials) {
        signedIn.value = NativeSession(credentials)
        shown.value = CloudIdentity(credentials.email, credentials.name)
    }

    private inner class NativeSession(@Volatile var credentials: CloudCredentials) : SyncSession {
        override val accountId = credentials.sub
        override val email = credentials.email
        override val displayName = credentials.name
        override val endpoint = this@CloudAuthService.endpoint

        override suspend fun idToken(forceRefresh: Boolean): String? {
            val before = credentials
            return withContext(Dispatchers.IO) {
                lock.withLock {
                    if (signedIn.value !== this@NativeSession) return@withLock null
                    // A caller waiting behind a refresh can use its answer, even for a forced renewal.
                    if (before !== credentials || (!forceRefresh && before.expires > System.currentTimeMillis() / 1000 + 60)) {
                        return@withLock credentials.idToken
                    }
                    val renewed = try {
                        client.refresh(before)
                    } catch (failure: AuthFailure) {
                        if (failure.reason != "expired") throw failure
                        // Dropping this session cancels the very sync asking for a token.
                        withContext(NonCancellable) {
                            try {
                                expired(accountId)
                            } finally {
                                clear("expired")
                            }
                        }
                        return@withLock null
                    }
                    store.write(renewed.encode())
                    credentials = renewed
                    renewed.idToken
                }
            }
        }
    }

    private fun clear(reason: String?) {
        signedIn.value = null
        shown.value = try {
            store.clear()
            CloudIdentity(error = reason)
        } catch (_: Exception) {
            CloudIdentity(error = "clear")
        }
    }

    override suspend fun end(accountId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val active = signedIn.value as? NativeSession ?: return@withLock
            if (active.accountId != accountId) return@withLock
            clear(null)
            if (online()) try {
                client.revoke(active.credentials.refreshToken)
            } catch (_: AuthFailure) {
                // Local sign-out is complete even when Cognito cannot be reached.
            }
        }
    }
}
