package io.grimoire.desktop

import io.grimoire.reading.sync.SyncBootstrap
import io.grimoire.reading.sync.SyncRemoteException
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
import java.nio.file.Files
import java.nio.file.Path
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
    /**
     * Kept while a signed-out session is still in the secret store, a locked keyring say. While it is
     * there, starting the app removes that session again instead of restoring it. Null keeps it in memory.
     */
    private val signOutPending: Path? = null,
    /** Takes fixed texts and failure codes only, never a token. */
    private val log: (String) -> Unit = { System.getLogger("CloudAuth").log(System.Logger.Level.WARNING, it) },
    /** Account choice also gates cell discovery. */
    private val maySync: suspend (String) -> Boolean = { true },
    /**
     * Asks `GET /v1/bootstrap` at [endpoint], the default API, where the account lives. Its failures are
     * [io.grimoire.reading.sync.SyncRemoteException]s and network errors, which leave the cell unknown.
     */
    private val bootstrap: suspend (endpoint: String, token: suspend (Boolean) -> String?) -> SyncBootstrap = cellBootstrap(online),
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
    @Volatile private var pendingInMemory = false

    /** One `GET /v1/bootstrap` at a time for a session that has no cell yet. */
    private val locating = Mutex()

    private fun clearPending(): Boolean = pendingInMemory || signOutPending?.let(Files::exists) == true

    private fun markPending(pending: Boolean) {
        pendingInMemory = pending
        val file = signOutPending ?: return
        if (pending) Files.write(file, ByteArray(0)) else Files.deleteIfExists(file)
    }

    suspend fun restore() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!shown.value.loading) return@withLock
            try {
                // The user signed out, and only the secret store did not let go of it yet.
                if (clearPending()) return@withLock clear(null)
                val saved = store.read()
                if (saved == null) shown.value = CloudIdentity() else install(CloudCredentials.decode(saved))
                // A session kept before cells, or one whose bootstrap failed: sync goes to the default API until this works.
                if ((signedIn.value as? NativeSession)?.credentials?.cell == null && signedIn.value != null) scope.launch { locate() }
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
            // Where the account lives, with the token just given. Offline or failing, sync starts at the
            // default API and asks again after it next goes through (locate).
            val located = if (maySync(result.sub)) result.withCell(cellOf(result)) else result
            lock.withLock {
                ensureActive()
                pending = null
                val saved = saveSession(located.encode())
                // A stale sign-out marker would discard even a successful write on restart.
                val persistent = try {
                    markPending(!saved)
                    saved
                } catch (failure: Exception) {
                    log("Cloud sign-in could not update the sign-out marker (${failure.javaClass.simpleName})")
                    false
                }
                install(located, temporary = !persistent)
            }
        }
    }

    private suspend fun saveSession(payload: String): Boolean {
        repeat(2) { attempt ->
            try {
                store.write(payload)
                return true
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                log("Cloud sign-in could not confirm the session write (${failure.javaClass.simpleName})")
                // A keyring may have committed even though its reply missed the deadline.
                if (runCatching { store.read() }.getOrNull() == payload) return true
            }
            if (attempt == 0) kotlinx.coroutines.delay(250)
        }
        return false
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
            browser("$CLOUD_WEB/connect?platform=desktop&redirect_uri=" +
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

    private suspend fun cellOf(credentials: CloudCredentials): SyncBootstrap? = try {
        bootstrap(endpoint) { credentials.idToken }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        log("Cloud sign-in could not find the account's cell (${failureName(failure)})")
        null
    }

    /**
     * Asks where the signed-in account lives when its session has no cell yet: one kept before cells, or
     * one whose bootstrap failed, offline say. On success the session moves to the cell's addresses, and
     * sync starts over there. Does nothing in offline mode, or while another call is under way.
     */
    override suspend fun locate() {
        if (!online()) return
        if (!locating.tryLock()) return
        try {
            val session = signedIn.value as? NativeSession ?: return
            if (session.credentials.cell != null || !maySync(session.accountId)) return
            val cell = try {
                withContext(Dispatchers.IO) { bootstrap(endpoint, session::idToken) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log("Cloud sync could not find the account's cell (${failureName(failure)})")
                return
            }
            withContext(Dispatchers.IO) {
                lock.withLock {
                    // Signed out, or someone else signed in, meanwhile.
                    if (signedIn.value !== session) return@withLock
                    val located = session.credentials.withCell(cell)
                    if (!session.temporary) try {
                        store.write(located.encode())
                    } catch (_: Exception) {
                        // Used all the same; the next start asks again.
                        log("Cloud sync could not keep the account's cell")
                    }
                    install(located, discoveredFrom = session.endpoint, temporary = session.temporary)
                }
            }
        } finally {
            locating.unlock()
        }
    }

    override fun continuesEndpoint(current: SyncSession, previous: String): Boolean =
        current.endpoint == previous || (current === signedIn.value && current is NativeSession &&
            current.discoveredFrom == previous && previous == endpoint)

    private fun install(credentials: CloudCredentials, discoveredFrom: String? = null, temporary: Boolean = false) {
        signedIn.value = NativeSession(credentials, discoveredFrom, temporary)
        shown.value = CloudIdentity(credentials.email, credentials.name, error = if (temporary) "temporary" else null)
    }

    private inner class NativeSession(
        @Volatile var credentials: CloudCredentials,
        val discoveredFrom: String?,
        val temporary: Boolean,
    ) : SyncSession {
        override val accountId = credentials.sub
        override val email = credentials.email
        override val displayName = credentials.name

        /** The account's cell, or the default API until it is known. Never an address made from the region's name. */
        override val endpoint = credentials.cell?.apiUrl ?: this@CloudAuthService.endpoint
        override val wsUrl = credentials.cell?.wsUrl

        override fun toString() = "NativeSession(account=$accountId, endpoint=$endpoint, wsUrl=$wsUrl)"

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
                            // Losing credentials is not an explicit sign-out. Keep both
                            // outboxes and their owner until the user signs in again.
                            clear("disconnected")
                        }
                        return@withLock null
                    }
                    if (!temporary) store.write(renewed.encode())
                    credentials = renewed
                    renewed.idToken
                }
            }
        }
    }

    private fun clear(reason: String?) {
        val before = shown.value
        signedIn.value = null
        shown.value = try {
            store.clear()
            markPending(false)
            CloudIdentity(error = reason)
        } catch (_: Exception) {
            // Nothing syncs, and the account stays shown so that Sign out can be tried again.
            runCatching { markPending(true) }
            CloudIdentity(before.email, before.name, error = "clear")
        }
    }

    /** Tries again to remove a session that sign-out could not take out of the secret store. */
    suspend fun forget() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (signedIn.value == null && clearPending()) clear(null)
        }
    }

    /** The service disconnected this device despite a renewed token. Forget the refused
     * session locally. Never revoke or unregister a replacement login to the same account. */
    override suspend fun disconnected(refused: SyncSession) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (signedIn.value !== refused) return@withLock
            // Keep the owner's device id, frozen requests and local notes for reauthentication.
            clear("disconnected")
        }
    }

    override suspend fun end(accountId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val active = signedIn.value as? NativeSession ?: return@withLock
            if (active.accountId != accountId) return@withLock
            clear(null)
            if (online()) try {
                client.revoke(active.credentials.refreshToken)
            } catch (failure: AuthFailure) {
                // Local sign-out is complete all the same, but the refresh token may still work until it expires.
                log("Cloud sign-out could not revoke the session (${failure.reason})")
            }
        }
    }

    companion object {
        /** In the data folder: holds nothing but its own presence. */
        const val SIGN_OUT_PENDING = "cloud-sign-out-pending"
    }
}

/** The name of a failure, never its message: an answer of the service is not ours to log. */
private fun failureName(failure: Exception): String = (failure as? SyncRemoteException)?.failure?.name ?: failure.javaClass.simpleName
