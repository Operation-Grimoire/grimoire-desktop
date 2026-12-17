package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Sync with a service on this computer, for testing the app without cloud sign-in. It is off unless
 * [ENDPOINT] names the service; debug builds of the shell pass it on, and release builds never do.
 *
 * Only this computer's own address is taken: `127.0.0.1`, `localhost` or `[::1]`. The token is read
 * from the file [TOKEN_FILE] names, before each request, so that it never appears in a process's
 * arguments and a service started again with a new token needs no restart here. Nothing logs it.
 *
 * Such a session asks no `GET /v1/bootstrap`: every request goes to [ENDPOINT]. Its Sync Nudge WebSocket
 * is [WS_ENDPOINT], also on this computer, and without one it holds no socket.
 */
internal class LocalSyncAccount private constructor(endpoint: String, private val tokenFile: Path, wsUrl: String?) : SyncAccounts {
    // The file is read again for each request, so a forced refresh has nothing more to do.
    private val signedIn = MutableStateFlow<SyncSession?>(object : SyncSession {
        override val accountId = ACCOUNT
        override val endpoint = endpoint
        override val wsUrl = wsUrl
        override suspend fun idToken(forceRefresh: Boolean): String? = withContext(Dispatchers.IO) { readToken(tokenFile) }
        override fun toString() = "LocalSyncSession(endpoint=$endpoint, wsUrl=$wsUrl)"
    })
    override val session: StateFlow<SyncSession?> = signedIn.asStateFlow()

    /** Off until the app starts again: the variables still name the service. */
    override suspend fun end(accountId: String) = signedIn.update { it?.takeUnless { session -> session.accountId == accountId } }

    companion object {
        const val ENDPOINT = "GRIMOIRE_DEV_SYNC_ENDPOINT"
        const val TOKEN_FILE = "GRIMOIRE_DEV_SYNC_TOKEN_FILE"

        /** Optional: the local service's Sync Nudge WebSocket, `ws://` or `wss://` to this computer. */
        const val WS_ENDPOINT = "GRIMOIRE_DEV_SYNC_WS_ENDPOINT"

        /** The sync state in the library belongs to this name, whatever port the service has. */
        const val ACCOUNT = "local-dev"

        private val LOOPBACK = setOf("127.0.0.1", "localhost", "[::1]")
        private const val MAX_TOKEN = 4096L

        /**
         * [NoSyncAccount] when [ENDPOINT] is not set. Throws [IllegalArgumentException] when it is set to
         * anything but a loopback address, or the token file is missing or empty; the message never holds
         * the token.
         */
        fun from(environment: Map<String, String>): SyncAccounts {
            val endpoint = environment[ENDPOINT]?.trim().orEmpty()
            if (endpoint.isEmpty()) return NoSyncAccount
            val tokenPath = environment[TOKEN_FILE]?.trim().orEmpty()
            require(tokenPath.isNotEmpty()) { "$TOKEN_FILE is not set" }
            val tokenFile = Paths.get(tokenPath)
            try {
                readToken(tokenFile)
            } catch (failure: IOException) {
                throw IllegalArgumentException("$TOKEN_FILE: ${failure.message}")
            }
            val ws = environment[WS_ENDPOINT]?.trim().orEmpty().takeIf { it.isNotEmpty() }
            return LocalSyncAccount(loopback(endpoint), tokenFile, ws?.let { loopback(it, WS_ENDPOINT, "ws", "wss") })
        }

        /** The address without a trailing slash, when it is plain HTTP(S) to this computer and nothing more. */
        internal fun loopback(endpoint: String, name: String = ENDPOINT, plain: String = "http", secure: String = "https"): String {
            val uri = try {
                URI(endpoint)
            } catch (_: URISyntaxException) {
                throw IllegalArgumentException("$name is not an address")
            }
            require(uri.scheme == plain || uri.scheme == secure) { "$name must be $plain:// or $secure://" }
            require(uri.rawAuthority != null && uri.host?.lowercase() in LOOPBACK) {
                "$name must be 127.0.0.1, localhost or [::1]"
            }
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
                "$name must hold no user, query or fragment"
            }
            require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") { "$name must have no path" }
            return "${uri.scheme}://${uri.rawAuthority}"
        }

        private fun readToken(file: Path): String {
            if (!Files.isRegularFile(file)) throw IOException("no such file")
            if (Files.size(file) > MAX_TOKEN) throw IOException("the file is too long for a token")
            val token = String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim()
            if (token.isEmpty()) throw IOException("the file is empty")
            if (token.any { it.isWhitespace() || it.isISOControl() }) throw IOException("the file holds more than one token")
            return token
        }
    }
}
