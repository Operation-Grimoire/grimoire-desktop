package io.grimoire.desktop

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.random.Random

internal enum class Usage { APP_OPENED, EXTENSION_INSTALL_REQUESTED, READER_OPENED }

internal const val ERR_LIBRARY_LOCKED = "GRIMOIRE_ERR_LIBRARY_LOCKED"
internal const val ERR_UNSUPPORTED_DB_VERSION = "GRIMOIRE_ERR_UNSUPPORTED_DB_VERSION"
internal const val ERR_LIBRARY_CORRUPT = "GRIMOIRE_ERR_LIBRARY_CORRUPT"

/**
 * Classifies known user-actionable startup failures into fixed safe marker tokens for the Rust shell.
 * Never interpolates exception messages, filenames, or user data.
 */
internal fun startupErrorMarker(failure: Throwable): String? {
    val chain = generateSequence(failure) { it.cause }.take(16).toList()
    for (cause in chain) {
        if (cause is LibraryLockedException || cause is java.nio.channels.OverlappingFileLockException) {
            return ERR_LIBRARY_LOCKED
        }
        if (cause is UnsupportedDesktopDatabaseException) {
            return ERR_UNSUPPORTED_DB_VERSION
        }
        if (cause is CorruptLibraryException) {
            return ERR_LIBRARY_CORRUPT
        }
    }
    for (cause in chain) {
        val message = cause.message?.lowercase().orEmpty()
        if (message.contains(".library.lock") || message.contains("already open") || message.contains("another instance")) {
            return ERR_LIBRARY_LOCKED
        }
        if (message.contains("unsupported desktop database")) {
            return ERR_UNSUPPORTED_DB_VERSION
        }
        if (message.contains("unsupported desktop library format") ||
            message.contains("storage handoff changed") ||
            message.contains("invalid desktop migration phase") ||
            message.contains("sqlite_corrupt") ||
            message.contains("sqlite_notadb") ||
            message.contains("file is not a database") ||
            message.contains("database disk image is malformed")
        ) {
            return ERR_LIBRARY_CORRUPT
        }
    }
    return null
}

/** Formats a safe redacted JVM failure summary for stderr, never leaking raw exception messages or paths. */
internal fun formatRedactedJvmFailure(
    failure: Throwable,
    trace: String = runCatching { safeTrace(failure) }.getOrDefault(""),
): String {
    val type = failure.javaClass.name.takeIf { it.startsWith("java.") || it.startsWith("kotlin.") }
        ?: "Throwable"
    val marker = startupErrorMarker(failure)
    val head = if (marker != null) "$marker\nUncaught JVM failure ($type)" else "Uncaught JVM failure ($type)"
    return if (trace.isNotEmpty()) "$head\n$trace" else head
}

/** Keep only application frames. Never interpolate exception messages, filenames or user data. */
internal fun safeTrace(failure: Throwable): String = failure.stackTrace.asSequence()
    .filter { it.className.startsWith("io.grimoire.desktop.") }
    .take(32).joinToString("\n") { "at ${it.className}.${it.methodName}:${it.lineNumber}" }
    .take(4096)

internal fun uiTrace(stack: String): String =
    Regex("""(?:^|[:@])(\d{1,8}):(\d{1,8})\)?$""", RegexOption.MULTILINE)
        .findAll(stack.take(16384)).take(32).joinToString("\n") { "at UI:${it.groupValues[1]}:${it.groupValues[2]}" }

internal class Diagnostics(
    data: Path,
    private val key: String,
    private val version: String,
    private val clock: () -> Long = System::nanoTime,
    clientFactory: () -> OkHttpClient = {
        OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS).build()
    },
    private val online: () -> Boolean,
) {
    private val file = data.resolve("diagnostics.json")
    private val saved = runCatching { JSONObject(Files.readString(file)) }.getOrDefault(JSONObject())
    private val configured = key.matches(Regex("A-(EU|US)-[A-Za-z0-9]+"))
    private val reports = saved.optJSONArray("reports") ?: JSONArray()
    private val session = Instant.now().epochSecond.toString() + Random.nextInt(10000000, 100000000)
    private val client by lazy(clientFactory)
    private val recent = mutableMapOf<String, MutableMap<String, Long>>()

    private fun persist() {
        val temp = Files.createTempFile(file.parent, "diagnostics", ".tmp")
        try {
            Files.writeString(temp, saved.put("reports", reports).toString())
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temp) }
    }

    @Synchronized fun dispatch(method: String, params: JSONObject): JSONObject {
        when (method) {
            "privacySet" -> {
                val field = params.getString("field")
                require(field == "analytics" || field == "crashes")
                val enabled = params.getBoolean("enabled") && configured
                saved.put(field, enabled)
                if (!enabled && configured) {
                    (client.dispatcher.queuedCalls() + client.dispatcher.runningCalls())
                        .filter { it.request().tag() == field }.forEach { it.cancel() }
                }
                try { persist() } catch (e: IOException) { saved.put(field, false); throw e }
            }
            "clearReports" -> {
                while (reports.length() > 0) reports.remove(0)
                persist()
            }
            "uiCrash" -> uiTrace(params.optString("stack")).takeIf { it.isNotEmpty() }?.let { crash("UI", it) }
        }
        return JSONObject().put("configured", configured).put("analytics", enabled("analytics"))
            .put("crashes", enabled("crashes")).put("reports", JSONArray(reports.toString()))
    }

    private fun enabled(field: String) = configured && saved.optBoolean(field, false)

    fun install() {
        Thread.setDefaultUncaughtExceptionHandler(handler(Thread.getDefaultUncaughtExceptionHandler()))
    }

    internal fun recordJvmCrash(failure: Throwable): String {
        val trace = runCatching { safeTrace(failure) }.getOrDefault("")
        runCatching { crash("JVM", trace) }
        return trace
    }

    internal fun handler(previous: Thread.UncaughtExceptionHandler?, stderr: PrintStream = System.err) =
        Thread.UncaughtExceptionHandler { thread, failure ->
            val trace = recordJvmCrash(failure)
            if (previous != null) {
                previous.uncaughtException(thread, failure)
            } else {
                // The shell retains stderr. Never print a raw exception message or arbitrary thread name.
                stderr.println(formatRedactedJvmFailure(failure, trace))
                stderr.flush()
            }
        }

    @Synchronized private fun crash(source: String, trace: String) {
        // Reserve a separate budget for JVM crashes even during a UI error loop.
        val window = recent.getOrPut(source) { mutableMapOf() }
        val tick = clock()
        window.entries.removeIf { tick - it.value >= TimeUnit.MINUTES.toNanos(1) }
        if (trace in window || window.size >= 8) return
        window[trace] = tick
        val now = Instant.now().toString()
        while (reports.length() >= 8) reports.remove(0)
        reports.put("$now · $source\n$trace")
        persist()
        if (!enabled("crashes")) return
        val os = when {
            System.getProperty("os.name").startsWith("Windows") -> "Windows"
            System.getProperty("os.name").startsWith("Mac") -> "macOS"
            else -> "Linux"
        }
        send("crashes", "error", JSONObject().put("timestamp", now).put("errorType", source)
            .put("errorMessage", source).put("stackTrace", trace.ifBlank { source })
            .put("platform", "Desktop").put("osName", os).put("osVersion", "")
            .put("appVersion", version).put("isDebug", false).put("sdkVersion", "grimoire-desktop@1")
            .put("severity", "fatal").put("kind", "crash"))
    }

    @Synchronized fun track(event: Usage) {
        if (!enabled("analytics")) return
        send("analytics", "event", JSONObject().put("timestamp", Instant.now().toString())
            .put("eventName", event.name.lowercase()).put("systemProps", JSONObject()
                .put("appVersion", version).put("sdkVersion", "grimoire-desktop@1").put("isDebug", false)))
    }

    private fun send(field: String, type: String, payload: JSONObject) {
        if (!online()) return
        runCatching {
            val region = key.split('-')[1].lowercase()
            val body = payload.put("sessionId", session).toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url("https://$region.aptabase.com/api/v0/$type")
                .header("App-Key", key).tag(field).post(body).build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) = response.close()
            })
        }
    }
}
