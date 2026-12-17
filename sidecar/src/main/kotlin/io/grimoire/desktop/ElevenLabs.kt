package io.grimoire.desktop

import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A separate client keeps the account header away from extensions, cookies and redirects. */
internal class ElevenLabs(
    private val store: CloudSessionStore,
    private val online: () -> Boolean = { true },
    private val base: String = "https://api.elevenlabs.io",
) : AutoCloseable {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS).build()
    private val lock = Any()
    private var generation = 0L
    private var active: Call? = null
    private val cache = LinkedHashMap<String, ByteArray>(8, .75f, true)
    private class Failure(val code: String) : Exception()

    private var lastWrite = CompletableDeferred(Unit)

    /** Register in stdin order. Later requests wait for pending keyring changes without blocking IO threads. */
    fun prepare(method: String, params: JSONObject): suspend () -> JSONObject {
        val write = method == "elevenLabsSet" || method == "elevenLabsClear"
        val completion = if (write) CompletableDeferred<Unit>() else null
        val previous: CompletableDeferred<Unit>
        val ticket = synchronized(lock) {
            previous = lastWrite
            if (completion != null) lastWrite = completion
            if (write || method == "elevenLabsCancel" || method == "elevenLabsSynthesize") cancel()
            generation
        }
        return {
            try {
                if (method != "elevenLabsCancel") previous.await()
                dispatch(method, params, ticket)
            } catch (failure: Failure) {
                JSONObject().put("error", failure.code)
            } catch (_: CloudSessionStoreException) {
                JSONObject().put("error", "storage")
            } catch (_: Exception) {
                // Neither exception messages nor provider bodies belong on the wire or in logs.
                JSONObject().put("error", "request")
            } finally {
                completion?.complete(Unit)
            }
        }
    }

    private fun dispatch(method: String, params: JSONObject, ticket: Long): JSONObject {
        val result = JSONObject()
        when (method) {
            "elevenLabsCancel" -> return result
            "elevenLabsSet", "elevenLabsClear" -> {
                val save = method == "elevenLabsSet"
                if (save) {
                    val key = params.getString("key").trim()
                    if (key.length !in 1..512 || key.any { it !in '!'..'~' }) throw Failure("auth")
                    store.write(key)
                } else store.clear()
                synchronized(lock) { cache.clear() }
                return result.put("hasElevenLabsApiKey", save)
            }
            "elevenLabsStatus" -> return result.put("hasElevenLabsApiKey", store.read() != null)
        }
        val key = store.read() ?: throw Failure("missing")
        if (!online()) throw Failure("offline")
        val request = Request.Builder().header("xi-api-key", key)
        if (method == "elevenLabsVoices" || method == "elevenLabsTest") {
            return result.put("voices", listVoices(key))
        }
        require(method == "elevenLabsSynthesize")
        val voice = params.getString("voice")
        val model = params.getString("model")
        val text = params.getString("text")
        require(voice.matches(VOICE) && model in MODELS && text.isNotBlank() && text.length <= 3500)
        val settings = JSONObject().put("stability", 0.5).put("similarity_boost", 0.75)
            .put("speed", params.getDouble("rate").coerceIn(0.7, 1.2))
        val body = JSONObject().put("model_id", model).put("text", text).put("voice_settings", settings).toString()
        val cacheKey = "$voice:$body"
        val bytes = synchronized(lock) {
            if (generation != ticket) throw Failure("cancelled")
            cache[cacheKey]
        } ?: execute(
            request.url("$base/v1/text-to-speech/$voice").header("Accept", "audio/mpeg")
                .post(body.toRequestBody("application/json".toMediaType())).build(), ticket
        ).also {
            synchronized(lock) {
                if (generation != ticket) throw Failure("cancelled")
                cache[cacheKey] = it
                while (cache.size > 8 || cache.values.sumOf { audio -> audio.size } > 16 * 1024 * 1024) {
                    cache.remove(cache.keys.first())
                }
            }
        }
        return result.put("audio", Base64.getEncoder().encodeToString(bytes))
    }

    private fun listVoices(key: String): JSONArray {
        val categories = listOf("default", "personal", "workspace", "community")
        val voices = linkedMapOf<String, Pair<Int, JSONObject>>()
        val tokens = mutableSetOf<String>()
        var token: String? = null
        val endpoint = "$base/v2/voices?page_size=100".toHttpUrl()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
        do {
            if (!online()) throw Failure("offline")
            val url = endpoint.newBuilder().apply {
                token?.let { addQueryParameter("next_page_token", it) }
            }.build()
            val request = Request.Builder().header("xi-api-key", key).url(url).build()
            val page = JSONObject(execute(request, null, deadline).toString(Charsets.UTF_8))
            val items = page.getJSONArray("voices")
            for (i in 0 until items.length()) {
                val voice = items.getJSONObject(i)
                val id = voice.getString("voice_id")
                val name = voice.getString("name")
                if (!id.matches(VOICE) || key in id || key in name || name.length > 512) continue
                val type = voice.optString("voice_type")
                val rank = categories.indexOf(type).takeIf { it >= 0 } ?: categories.size
                voices[id] = rank to JSONObject().put("voiceURI", id).put("name", name).put("lang", "")
                    .put("default", type == "default").put("community", type == "community")
            }
            if (!page.optBoolean("has_more")) break
            token = page.getString("next_page_token")
            // Fail closed on malformed or runaway pagination instead of returning a partial catalog.
            require(token.isNotBlank() && token.length <= 4096 && tokens.add(token) && tokens.size < 100)
        } while (true)
        return JSONArray(voices.values.sortedBy { it.first }.map { it.second })
    }

    private fun execute(request: Request, ticket: Long?, deadline: Long? = null): ByteArray {
        val call = client.newCall(request)
        if (deadline != null) call.timeout().deadlineNanoTime(deadline)
        if (ticket != null) synchronized(lock) {
            if (generation != ticket) throw Failure("cancelled")
            active = call
        }
        try {
            call.execute().use { response ->
                val body = response.body ?: throw Failure("request")
                if (!response.isSuccessful) {
                    val detail = body.byteStream().readNBytes(8192).toString(Charsets.UTF_8)
                    throw Failure(when {
                        "quota" in detail.lowercase() || response.code == 429 -> "limit"
                        response.code == 401 -> "auth"
                        response.code in 402..403 -> "plan"
                        else -> "request"
                    })
                }
                if (ticket != null && body.contentType()?.type != "audio") throw Failure("request")
                val max = if (ticket == null) 2_097_152 else 8_388_608
                return body.byteStream().readNBytes(max + 1).also { require(it.size in 1..max) }
            }
        } finally {
            synchronized(lock) { if (active === call) active = null }
        }
    }

    private fun cancel() {
        generation++
        active?.cancel()
        active = null
    }

    override fun close() {
        synchronized(lock) {
            cancel()
            cache.clear()
        }
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    private companion object {
        val VOICE = Regex("[a-zA-Z0-9_-]{1,128}")
        val MODELS = setOf("eleven_multilingual_v2", "eleven_flash_v2_5", "eleven_turbo_v2_5")
    }
}
