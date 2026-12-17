package io.grimoire.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val DEVICE_PAGE = "https://github.com/login/device"

internal class DevicePoll(private val expires: Long, var seconds: Long) {
    fun next(error: String, now: Long): String = when {
        now >= expires || error == "expired_token" -> "expired"
        error == "access_denied" -> "denied"
        error == "slow_down" -> { seconds += 5; "waiting" }
        error == "authorization_pending" -> "waiting"
        else -> "failed"
    }
}

internal fun extensionRequest(request: Request, token: String?): Request {
    val url = request.url
    val builder = request.newBuilder().removeHeader("Authorization")
    if (url.isHttps && url.port == 443 && url.host in setOf("github.com", "api.github.com")) {
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (url.encodedPath.contains("/releases/assets/") || url.encodedPath.contains("/releases/download/")) {
            builder.header("Accept", "application/octet-stream")
        }
    }
    return builder.build()
}

/** Credentials never enter the reader state, the RPC error channel, or source HTTP clients. */
internal class GitHubDevice(
    private val scope: CoroutineScope,
    private val store: CloudSessionStore,
    private val online: () -> Boolean,
    private val clientId: String = HostRuntime.githubClient,
    private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build(),
) : Interceptor {
    @Volatile private var token: String? = null
    @Volatile private var quota: String? = null
    private var username: String? = null
    private var code: String? = null
    private var job: Job? = null
    private var state = if (clientId.isBlank()) "disabled" else "loading"

    init {
        if (clientId.isNotBlank()) scope.launch {
            synchronized(this@GitHubDevice) {
                try {
                    store.read()?.let {
                        val saved = JSONObject(it)
                        username = saved.getString("login")
                        token = saved.getString("token")
                    }
                    state = if (token == null) "idle" else "connected"
                } catch (_: Exception) { state = "storage" }
            }
        }
    }

    // Network interceptor runs again for every redirect, including off-site release CDNs.
    override fun intercept(chain: Interceptor.Chain): Response {
        val current = token
        val request = extensionRequest(chain.request(), current)
        return chain.proceed(request).also {
            if (current != null && request.header("Authorization") != null &&
                request.url.host == "api.github.com" && token == current) {
                observeQuota(it)
                if (it.code == 401) scope.launch {
                    synchronized(this@GitHubDevice) { if (token == current) disconnect() }
                }
            }
        }
    }

    private fun observeQuota(response: Response) {
        val remaining = response.header("X-RateLimit-Remaining")?.toIntOrNull() ?: return
        val limit = response.header("X-RateLimit-Limit")?.toIntOrNull() ?: return
        quota = "$remaining / $limit"
    }

    private fun disconnect() {
        token = null
        username = null
        quota = null
        state = try { store.clear(); "idle" } catch (_: Exception) { "storage" }
    }

    @Synchronized fun dispatch(method: String): JSONObject {
        when (method) {
            "githubStart" -> if (state in setOf("idle", "expired", "failed", "denied")) {
                state = "starting"
                job = scope.launch {
                    try { authorize() }
                    catch (_: Exception) { update(coroutineContext[Job], "failed") }
                }
            }
            "githubCancel" -> if (state == "waiting" || state == "starting") {
                job?.cancel()
                job = null
                state = "idle"
            }
            "githubSignOut" -> if (state == "connected" || state == "storage") disconnect()
        }
        return JSONObject().put("status", state).apply {
            if (state == "waiting") put("userCode", code).put("verificationUri", DEVICE_PAGE)
            if (state == "connected") put("username", username).put("quota", quota)
        }
    }

    @Synchronized private fun update(owner: Job?, next: String, userCode: String? = null) {
        if (owner == job && owner?.isActive == true) {
            state = next
            code = userCode
        }
    }

    private fun request(path: String, deviceCode: String? = null, bearer: String? = null): JSONObject {
        if (!online()) throw IOException()
        val builder = Request.Builder().header("Accept", "application/json")
        if (bearer != null) {
            builder.url("https://api.github.com/user").header("Authorization", "Bearer $bearer")
        } else {
            // Public extension downloads need no private repository or write permissions.
            val form = FormBody.Builder().add("client_id", clientId)
            if (deviceCode == null) form.add("scope", "")
            else form.add("device_code", deviceCode)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
            builder.url("https://github.com/login/$path").post(form.build())
        }
        return client.newCall(builder.build()).execute().use {
            if (!it.isSuccessful) throw IOException()
            if (bearer != null) observeQuota(it)
            JSONObject(it.body!!.string())
        }
    }

    private suspend fun authorize() {
        val owner = kotlinx.coroutines.currentCoroutineContext()[Job]
        val challenge = request("device/code")
        require(challenge.getString("verification_uri") == DEVICE_PAGE)
        val secret = challenge.getString("device_code")
        val expires = System.nanoTime() + challenge.getLong("expires_in").coerceIn(1, 1800) * 1_000_000_000
        val poll = DevicePoll(expires, challenge.optLong("interval", 5).coerceIn(1, 1800))
        update(owner, "waiting", challenge.getString("user_code"))
        while (true) {
            delay(poll.seconds * 1000)
            if (System.nanoTime() >= expires) return update(owner, "expired")
            val result = try { request("oauth/access_token", secret) } catch (_: IOException) { continue }
            if (!result.has("access_token")) {
                val next = poll.next(result.optString("error"), System.nanoTime())
                if (next == "waiting") continue
                return update(owner, next)
            }
            val access = result.getString("access_token")
            val login = request("user", bearer = access).getString("login")
            synchronized(this) {
                if (owner != job || owner?.isActive != true) return
                try {
                    store.write(JSONObject().put("login", login).put("token", access).toString())
                    token = access
                    username = login
                    state = "connected"
                } catch (_: Exception) { state = "storage" }
            }
            return
        }
    }
}
